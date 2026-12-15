"""Formal HTTP replay, restored replica boundaries and isolated historical receipt evidence."""

from copy import deepcopy
from dataclasses import FrozenInstanceError
from datetime import UTC, datetime, timedelta
import hashlib
import json
from pathlib import Path
from uuid import uuid4

import pytest
from sqlalchemy import event, text
from sqlalchemy.ext.asyncio import async_sessionmaker

from src.auth.models import User
from src.v2.encoding import operation_hash, timer_command_hash
from src.v2.errors import DomainError
from src.v2.models import ServerInstance
from src.v2.protocol_admission import require_next_business, require_next_replica
from src.v2.replica_context import (
    EPOCH_HEADER,
    INSTANCE_HEADER,
    ReplicaIdentity,
    replica_from_headers,
    verify_replica_identity,
    replay_replica,
)
from src.v2.schemas import (
    DeviceRegisterRequest,
    SyncOperationRequest,
    SyncPushRequest,
    TimerCommandBatchRequest,
    TimerCommandRequest,
)
from src.v2.service import process_push
from src.v2.timer_service import process_timer_commands
from tests.test_http_commit_boundary import database_state, runtime_http as runtime_http
from tests.test_next_structural_sync import metric, node, operation
from tests.test_push_orchestration import hide_initial_operation_lookup
from tests.test_timer_sync import timer_command
from tests.round_http_fixtures import initial_push, initial_timers
from src.v2.challenge_sync_contract import (
    RoundSyncPushRequest,
    RoundTimerCommandBatchRequest,
)
from tests.runtime_auth_fixtures import relogin_runtime_headers


ROOT = Path(__file__).resolve().parents[2]
VECTOR = json.loads((ROOT / "contracts/next/replica.json").read_text())
UNKNOWN_ACTIVITY = "81000000-0000-4000-8000-000000000090"
REPLICA = ReplicaIdentity(VECTOR["server_instance_id"], VECTOR["sync_epoch"])


@pytest.mark.parametrize("field", ["instance", "epoch"])
@pytest.mark.parametrize("values", VECTOR["invalid_header_values"])
def test_raw_replica_header_vectors_reject_without_normalization(field, values):
    instance = tuple(values) if field == "instance" else (REPLICA.server_instance_id,)
    epoch = tuple(values) if field == "epoch" else (REPLICA.sync_epoch,)
    with pytest.raises(DomainError) as error:
        replica_from_headers(instance, epoch)
    assert error.value.code == "INVALID_SYNC_CONTEXT"
    assert "81000000" not in error.value.message


def test_captured_identity_is_strict_immutable_and_does_not_accept_a_joined_header():
    assert (
        replica_from_headers((REPLICA.server_instance_id,), (REPLICA.sync_epoch,))
        == REPLICA
    )
    with pytest.raises(FrozenInstanceError):
        setattr(REPLICA, "sync_epoch", str(uuid4()))
    for value in VECTOR["invalid_header_containers"]:
        with pytest.raises(DomainError):
            replica_from_headers(value, (REPLICA.sync_epoch,))


@pytest.mark.parametrize("kind", ["sync_operation", "timer_command"])
def test_namespace_wire_is_explicit_and_v4_hashes_keep_the_exact_old_algorithm(kind):
    wire = VECTOR["operation" if kind == "sync_operation" else "timer_command"]
    parsed = (
        SyncOperationRequest.model_validate(wire)
        if kind == "sync_operation"
        else TimerCommandRequest.model_validate(wire)
    )

    def hash_value(replica: ReplicaIdentity | None = None) -> str:
        if isinstance(parsed, SyncOperationRequest):
            return operation_hash(parsed, replica=replica)
        return timer_command_hash(parsed, replica=replica)

    assert parsed.model_dump(mode="json") == wire

    def independent_hash(value):
        return hashlib.sha256(
            json.dumps(
                value, ensure_ascii=False, sort_keys=True, separators=(",", ":")
            ).encode("utf-8")
        ).hexdigest()

    old = independent_hash(wire)
    assert hash_value() == old == VECTOR["digests"][kind]["v4"]
    expected = independent_hash(
        {
            "protocol_version": 5,
            "request_kind": kind,
            "server_instance_id": REPLICA.server_instance_id,
            "sync_epoch": REPLICA.sync_epoch,
            "payload": wire,
        }
    )
    assert hash_value(replica=REPLICA) == expected == VECTOR["digests"][kind]["v5"]
    assert expected != old
    for replica in (
        ReplicaIdentity(str(uuid4()), REPLICA.sync_epoch),
        ReplicaIdentity(REPLICA.server_instance_id, str(uuid4())),
    ):
        assert hash_value(replica=replica) not in {old, expected}
    assert wire == VECTOR["operation" if kind == "sync_operation" else "timer_command"]


@pytest.mark.parametrize("version", [None, 4, 6, True, "5", 5.0, 10**100])
def test_next_registration_requires_explicit_exact_integer(version):
    body = dict(
        installation_id="replica-register-test",
        platform="android",
        challenge_contract=1,
    )
    if version is not None:
        body["protocol_version"] = version
    with pytest.raises(ValueError):
        DeviceRegisterRequest.model_validate(body)


def test_valid_registration_does_not_default_or_change_device_shape():
    parsed = DeviceRegisterRequest.model_validate(
        dict(
            installation_id="replica-register-test",
            platform="android",
            protocol_version=5,
            challenge_contract=1,
        )
    )
    assert (
        parsed.protocol_version == 5 and "protocol_version" in parsed.model_fields_set
    )
    assert parsed.model_dump(mode="json")["installation_id"] == "replica-register-test"


@pytest.fixture
async def replica_http(runtime_http):
    production, engine, bearer, _, device = runtime_http
    factory = async_sessionmaker(engine, expire_on_commit=False)
    response = await production.get("/api/v2/system/identity")
    response.raise_for_status()
    identity = response.json()
    assert identity["protocol_version"] == 5
    replica = ReplicaIdentity(identity["server_instance_id"], identity["sync_epoch"])
    return production, engine, factory, bearer, device, replica


def metric_request(device):
    return dict(
        device_id=device,
        operations=[operation(metric(), identity=str(uuid4()), kind="metric")],
    )


async def historical_receipt(factory, body):
    """Seed and inspect pre-release hash semantics offline; no retired HTTP method is mounted."""
    async with factory.begin() as session:
        owner = await session.get(User, 1)
        assert owner is not None
        if "operations" in body:
            result = await process_push(
                owner, SyncPushRequest.model_validate(body), session
            )
            return result.model_dump(mode="json")["results"]
        timers = await process_timer_commands(
            owner, TimerCommandBatchRequest.model_validate(body), session
        )
        return timers.model_dump(mode="json")["results"]


@pytest.mark.parametrize("field", [INSTANCE_HEADER, EPOCH_HEADER])
@pytest.mark.parametrize(
    "case", ["missing", "duplicate", "comma", "whitespace", "changed"]
)
async def test_http_admission_rejects_context_before_any_receipt_or_business_mutation(
    replica_http, field, case
):
    client, engine, _, headers, device, _ = replica_http
    headers = list(headers.items())
    value = next(value for name, value in headers if name == field)
    headers = [(name, value) for name, value in headers if name != field]
    if case == "duplicate":
        headers.extend([(field, value), (field, value)])
    elif case != "missing":
        headers.append(
            (
                field,
                value + "," + value
                if case == "comma"
                else " " + value
                if case == "whitespace"
                else str(uuid4()),
            )
        )
    before = await database_state(engine)
    response = await client.post(
        "/api/v2/sync/rounds/push",
        headers=headers,
        json=initial_push(metric_request(device)),
    )
    assert response.status_code == (409 if case == "changed" else 400), response.text
    assert response.json()["detail"]["code"] == (
        "SERVER_IDENTITY_MISMATCH"
        if case == "changed" and field == INSTANCE_HEADER
        else "SYNC_EPOCH_MISMATCH"
        if case == "changed"
        else "INVALID_SYNC_CONTEXT"
    )
    assert await database_state(engine) == before


@pytest.mark.parametrize("kind", ["sync", "timer"])
async def test_discovery_then_restore_epoch_change_rejects_old_context_and_no_retarget(
    replica_http, kind
):
    client, engine, factory, headers, device, _ = replica_http
    body = (
        metric_request(device)
        if kind == "sync"
        else dict(device_id=device, commands=[VECTOR["timer_command"]])
    )
    frozen = deepcopy(body)
    async with engine.begin() as connection:
        await connection.execute(
            text("UPDATE server_instances SET sync_epoch=:epoch"),
            {"epoch": str(uuid4())},
        )
    before = await database_state(engine)
    response = await client.post(
        "/api/v2/sync/rounds/push"
        if kind == "sync"
        else "/api/v2/timers/rounds/commands",
        headers=headers,
        json=initial_push(body)
        if kind == "sync"
        else initial_timers(body, UNKNOWN_ACTIVITY),
    )
    assert response.status_code == 401
    assert await database_state(engine) == before and body == frozen
    authenticated = await relogin_runtime_headers(client, headers)
    response = await client.post(
        "/api/v2/sync/rounds/push"
        if kind == "sync"
        else "/api/v2/timers/rounds/commands",
        headers=authenticated,
        json=initial_push(body)
        if kind == "sync"
        else initial_timers(body, UNKNOWN_ACTIVITY),
    )
    assert (
        response.status_code == 409
        and response.json()["detail"]["code"] == "SYNC_EPOCH_MISMATCH"
    )
    assert await database_state(engine) == before and body == frozen


@pytest.mark.parametrize("race", [False, True])
async def test_v4_success_receipt_is_not_a_v5_metric_receipt_even_with_identical_body(
    replica_http, monkeypatch, race
):
    client, engine, factory, headers, device, replica = replica_http
    body = dict(device_id=device, operations=[VECTOR["operation"]])
    old = await historical_receipt(factory, body)
    assert old[0]["status"] == "applied"
    assert (
        await client.post("/api/v2/sync/push", headers=headers, json=body)
    ).status_code == 404
    # Full production snapshot validation rejects the historical account before issuing
    # any partial success. Independently retain the exact command-level namespace oracle.
    before = await database_state(engine)
    refused = await client.post(
        "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
    )
    assert (
        refused.status_code == 400
        and refused.json()["detail"]["code"] == "CHALLENGE_RECEIPT_INVALID"
    )
    assert await database_state(engine) == before
    async with factory() as session:
        hidden = (
            hide_initial_operation_lookup(
                monkeypatch, session, VECTOR["operation"]["operation_id"]
            )
            if race
            else None
        )
        user = await session.get(User, 1)
        assert user is not None
        inspected = await process_push(
            user,
            RoundSyncPushRequest.model_validate(initial_push(body)),
            session,
            next_protocol=True,
            replica=replica,
        )
        result = inspected.results[0].model_dump(mode="json")
        if race:
            assert hidden == [True]
        await session.rollback()
    assert (
        result["status"] == "rejected" and result["error_code"] == "OPERATION_ID_REUSED"
    )
    assert result["entity"] is None
    replay = await historical_receipt(factory, body)
    assert replay == [{**old[0], "status": "already_applied"}]
    async with engine.connect() as connection:
        assert (
            await connection.execute(text("SELECT COUNT(*) FROM tracked_metrics"))
        ).scalar_one() == 1
        assert (
            await connection.execute(text("SELECT COUNT(*) FROM sync_operations"))
        ).scalar_one() == 1
        assert (
            await connection.execute(text("SELECT COUNT(*) FROM metric_appearances"))
        ).scalar_one() == 0


async def test_archived_timer_receipt_cannot_be_relabelled_as_a_formal_round(
    replica_http,
):
    client, engine, factory, headers, device, replica = replica_http
    body = dict(device_id=device, commands=[VECTOR["timer_command"]])
    old = await historical_receipt(factory, body)
    assert old[0]["error_code"] == "TIMER_NOT_FOUND"
    assert (
        await client.post("/api/v2/timers/commands", headers=headers, json=body)
    ).status_code == 404
    formal = initial_timers(body, UNKNOWN_ACTIVITY)
    before = await database_state(engine)
    refused = await client.post(
        "/api/v2/timers/rounds/commands", headers=headers, json=formal
    )
    assert (
        refused.status_code == 400
        and refused.json()["detail"]["code"] == "CHALLENGE_RECEIPT_INVALID"
    )
    assert await database_state(engine) == before
    async with factory() as session:
        user = await session.get(User, 1)
        assert user is not None
        inspected = await process_timer_commands(
            user,
            RoundTimerCommandBatchRequest.model_validate(formal),
            session,
            next_protocol=True,
            replica=replica,
        )
        assert inspected.results[0].error_code == "COMMAND_ID_REUSED"
        await session.rollback()


async def test_formal_rejected_timer_receipt_replay_and_cross_epoch_reuse(replica_http):
    client, engine, _, headers, device, _ = replica_http
    body = dict(device_id=device, commands=[VECTOR["timer_command"]])
    body = deepcopy(body)
    body["commands"][0]["command_id"] = str(uuid4())
    first = await client.post(
        "/api/v2/timers/rounds/commands",
        headers=headers,
        json=initial_timers(body, UNKNOWN_ACTIVITY),
    )
    again = await client.post(
        "/api/v2/timers/rounds/commands",
        headers=headers,
        json=initial_timers(body, UNKNOWN_ACTIVITY),
    )
    assert first.status_code == again.status_code == 200
    assert first.json()["results"] == again.json()["results"]
    epoch = str(uuid4())
    async with engine.begin() as connection:
        await connection.execute(
            text("UPDATE server_instances SET sync_epoch=:epoch"), {"epoch": epoch}
        )
    headers = headers | {EPOCH_HEADER: epoch}
    before = await database_state(engine)
    stale = await client.post(
        "/api/v2/timers/rounds/commands",
        headers=headers,
        json=initial_timers(body, UNKNOWN_ACTIVITY),
    )
    assert stale.status_code == 401
    assert await database_state(engine) == before
    headers = await relogin_runtime_headers(client, headers)
    response = await client.post(
        "/api/v2/timers/rounds/commands",
        headers=headers,
        json=initial_timers(body, UNKNOWN_ACTIVITY),
    )
    assert response.status_code == 200, response.text
    assert response.json()["results"][0]["error_code"] == "COMMAND_ID_REUSED"


@pytest.mark.parametrize("failure", ["commit", "none"])
async def test_new_sync_exact_replay_commit_failure_and_epoch_namespace(
    replica_http, failure
):
    client, engine, factory, headers, device, _ = replica_http
    body = metric_request(device)
    if failure == "commit":
        async with engine.begin() as connection:
            await connection.execute(
                text(
                    "CREATE TABLE commit_fault (bad_user INTEGER REFERENCES users(id) DEFERRABLE INITIALLY DEFERRED)"
                )
            )
            await connection.execute(
                text(
                    "CREATE TRIGGER receipt_commit_fault AFTER INSERT ON sync_operations BEGIN INSERT INTO commit_fault VALUES (-999999); END"
                )
            )
        before = await database_state(engine)
        response = await client.post(
            "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
        )
        assert response.status_code == 500 and "FOREIGN KEY" not in response.text
        assert await database_state(engine) == before
        async with engine.begin() as connection:
            await connection.execute(text("DROP TRIGGER receipt_commit_fault"))
    first = await client.post(
        "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
    )
    again = await client.post(
        "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
    )
    assert first.status_code == again.status_code == 200
    assert first.json()["results"][0]["status"] == "applied"
    assert again.json()["results"] == [
        {**first.json()["results"][0], "status": "already_applied"}
    ]
    epoch = str(uuid4())
    async with engine.begin() as connection:
        await connection.execute(
            text("UPDATE server_instances SET sync_epoch=:epoch"), {"epoch": epoch}
        )
    headers = headers | {EPOCH_HEADER: epoch}
    before = await database_state(engine)
    stale = await client.post(
        "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
    )
    assert stale.status_code == 401
    assert await database_state(engine) == before
    headers = await relogin_runtime_headers(client, headers)
    response = await client.post(
        "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
    )
    assert response.json()["results"][0]["error_code"] == "OPERATION_ID_REUSED"


async def test_full_timer_state_machine_lost_response_replay_uses_new_namespace(
    replica_http,
):
    client, engine, factory, headers, device, _ = replica_http
    activity = str(uuid4())
    created = await client.post(
        "/api/v2/sync/rounds/push",
        headers=headers,
        json=initial_push(
            dict(
                device_id=device,
                operations=[operation(node(mode="duration"), identity=activity)],
            )
        ),
    )
    assert (
        created.status_code == 200
        and created.json()["results"][0]["status"] == "applied"
    )
    start = datetime.now(UTC) - timedelta(minutes=5)
    session_id = str(uuid4())
    commands = [
        timer_command("start", session_id, 1, start, activity_id=activity),
        timer_command(
            "pause",
            session_id,
            2,
            start + timedelta(seconds=30),
            revision=1,
            active_elapsed_ms=30000,
        ),
        timer_command(
            "resume", session_id, 3, start + timedelta(seconds=60), revision=2
        ),
        timer_command(
            "stop",
            session_id,
            4,
            start + timedelta(seconds=90),
            revision=3,
            active_elapsed_ms=60000,
        ),
    ]
    commands[0]["start_policy"] = dict(
        target_seconds=60, is_countdown=False, max_duration_seconds=180
    )
    body = dict(device_id=device, commands=commands)
    first = await client.post(
        "/api/v2/timers/rounds/commands",
        headers=headers,
        json=initial_timers(body, activity),
    )
    again = await client.post(
        "/api/v2/timers/rounds/commands",
        headers=headers,
        json=initial_timers(body, activity),
    )
    assert first.status_code == again.status_code == 200, first.text
    assert [item["status"] for item in first.json()["results"]] == ["applied"] * 4
    assert first.json()["results"][-1]["session"]["state"] == "completed"
    assert again.json()["results"] == [
        {**item, "status": "already_applied"} for item in first.json()["results"]
    ]
    # Retired callers cannot reach a live writer. Offline legacy namespace inspection
    # still refuses all four v5 receipt IDs.
    assert (
        await client.post("/api/v2/timers/commands", headers=headers, json=body)
    ).status_code == 404
    legacy = await historical_receipt(factory, body)
    assert [item["error_code"] for item in legacy] == ["COMMAND_ID_REUSED"] * 4
    async with engine.connect() as connection:
        assert (
            await connection.execute(text("SELECT COUNT(*) FROM activity_events"))
        ).scalar_one() == 1
        assert (
            await connection.execute(
                text("SELECT SUM(duration_ms) FROM duration_day_allocations")
            )
        ).scalar_one() == 60000


async def test_shared_gate_rechecks_cached_identity_without_flush_and_registration_needs_no_proof(
    runtime_http,
):
    _, engine, _, _, device = runtime_http
    factory = async_sessionmaker(engine, expire_on_commit=False)
    async with engine.begin() as connection:
        await connection.execute(text("UPDATE server_instances SET protocol_version=5"))
        await connection.execute(
            text("UPDATE client_devices SET registered_protocol_version=NULL")
        )
    async with factory() as session:
        user = await session.get(User, 1)
        identity = await session.get(ServerInstance, 1)
        assert user is not None and identity is not None
        replica = ReplicaIdentity(identity.instance_uuid, identity.sync_epoch)
        user.username = "must-not-flush"
        assert (
            await require_next_replica(
                session, ("5",), (replica.server_instance_id,), (replica.sync_epoch,)
            )
            == replica
        )
        with pytest.raises(DomainError) as rejected:
            await require_next_business(
                session,
                user,
                device,
                ("5",),
                (replica.server_instance_id,),
                (replica.sync_epoch,),
            )
        assert rejected.value.code == "CLIENT_UPGRADE_REQUIRED"
        async with engine.begin() as connection:
            await connection.execute(
                text("UPDATE server_instances SET sync_epoch=:epoch"),
                {"epoch": str(uuid4())},
            )
        # End only the read snapshot, keep the same session/ORM cache for the next one.
        await session.rollback()
        user = await session.get(User, 1)
        cached = await session.get(ServerInstance, 1)
        assert user is not None and cached is not None
        cached.sync_epoch = (
            replica.sync_epoch
        )  # Unsaved stale identity must not be admitted or flushed.
        user.username = "must-not-flush"
        statements = []

        def observe(_connection, _cursor, statement, _params, _context, _many):
            statements.append(statement)

        event.listen(engine.sync_engine, "before_cursor_execute", observe)
        try:
            with pytest.raises(DomainError) as rejected:
                await verify_replica_identity(session, replica)
            assert rejected.value.code == "SYNC_EPOCH_MISMATCH"
            assert all(statement.startswith("SELECT") for statement in statements)
        finally:
            event.remove(engine.sync_engine, "before_cursor_execute", observe)
    async with engine.connect() as connection:
        assert (
            await connection.execute(text("SELECT username FROM users WHERE id=1"))
        ).scalar_one() == "commit-owner"


@pytest.mark.parametrize(
    "case",
    [
        "version-missing",
        "version-old",
        "version-future",
        "version-duplicate",
        "context-missing",
        "context-invalid",
    ],
)
async def test_business_header_rejections_do_not_query_or_flush_pending_data(
    runtime_http, case
):
    _, engine, _, _, device = runtime_http
    factory = async_sessionmaker(engine, expire_on_commit=False)
    async with factory() as session:
        user = await session.get(User, 1)
        assert user is not None
        user.username = "never-flush"
        protocol = {
            "version-missing": (),
            "version-old": ("4",),
            "version-future": ("6",),
            "version-duplicate": ("5", "5"),
        }.get(case, ("5",))
        instance = (
            ()
            if case == "context-missing"
            else ("not-canonical",)
            if case == "context-invalid"
            else (REPLICA.server_instance_id,)
        )
        statements = []

        def observe(_connection, _cursor, statement, _params, _context, _many):
            statements.append(statement)

        event.listen(engine.sync_engine, "before_cursor_execute", observe)
        try:
            with pytest.raises(DomainError) as rejected:
                await require_next_business(
                    session, user, device, protocol, instance, (REPLICA.sync_epoch,)
                )
            assert rejected.value.code == (
                "CLIENT_UPGRADE_REQUIRED"
                if case.startswith("version")
                else "INVALID_SYNC_CONTEXT"
            )
            assert statements == []
        finally:
            event.remove(engine.sync_engine, "before_cursor_execute", observe)


async def test_orchestration_requires_original_scope_and_v4_cannot_use_new_namespace(
    runtime_http,
):
    _, engine, _, _, _ = runtime_http
    factory = async_sessionmaker(engine, expire_on_commit=False)
    before = await database_state(engine)
    async with factory() as session:
        with pytest.raises(DomainError) as rejected:
            await replay_replica(session, True, None)
        assert rejected.value.code == "INVALID_SYNC_CONTEXT"
        with pytest.raises(ValueError):
            await replay_replica(session, False, REPLICA)
        assert await replay_replica(session, False, None) is None
    assert await database_state(engine) == before

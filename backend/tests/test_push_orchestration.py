"""Push transaction, replay and facts-only task-finalization audit (#19)."""

from copy import deepcopy
from uuid import uuid4

import pytest
from sqlalchemy import text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import async_sessionmaker
from sqlmodel import select

from src.auth.models import User
from src.v2.encoding import operation_hash
from src.v2.errors import DomainError
from src.v2.models import (
    ClientDevice,
    EntityRevisionSnapshot,
    PlanNode,
    SyncChange,
    SyncCursor,
    SyncOperation,
)
from src.v2.challenge_sync_contract import RoundSyncPushRequest
from src.v2.challenge_receipts import receipt_context
from src.v2.replica_context import ReplicaIdentity, INSTANCE_HEADER, EPOCH_HEADER
from tests.runtime_auth_fixtures import scoped_headers
from tests.test_http_commit_boundary import database_state, runtime_http as runtime_http
from tests.round_http_fixtures import initial_push
from src.v2.service import process_push
from tests.test_event_link_mutations import event_operation
from tests.test_metric_mutations import deletion
from tests.test_sync_nested_policies import activity_with_rule
from tests.test_sync_v2 import (
    activity_operation,
    goal_operation,
    metric_operation,
    push,
    register_account,
    register_device,
)


def frozen_batch(token, device, operations):
    headers = scoped_headers(token)
    return (
        RoundSyncPushRequest.model_validate(
            initial_push({"device_id": device, "operations": operations})
        ),
        ReplicaIdentity(headers[INSTANCE_HEADER], headers[EPOCH_HEADER]),
    )


@pytest.fixture
async def push_context(test_client, async_session):
    owner = await register_account(test_client, async_session, "push_audit_owner")
    token = owner["access_token"]
    writer = await register_device(test_client, token, "push-audit-writer")
    secondary = await register_device(test_client, token, "push-audit-secondary")
    user = (
        await async_session.execute(
            select(User).where(User.username == "push_audit_owner")
        )
    ).scalar_one()
    await async_session.commit()
    return user.id, token, writer, secondary


def hide_initial_operation_lookup(monkeypatch, session, operation_id):
    """Model a race-window stale lookup; the subsequent insert hits real SQLite uniqueness."""
    execute = session.execute
    hidden: list[bool] = []

    async def wrapped(statement, *args, **kwargs):
        is_operation = any(
            d.get("entity") is SyncOperation
            for d in getattr(statement, "column_descriptions", [])
        )
        if (
            not hidden
            and is_operation
            and operation_id in statement.compile().params.values()
        ):
            hidden.append(True)
            return await execute(statement.where(False), *args, **kwargs)
        return await execute(statement, *args, **kwargs)

    monkeypatch.setattr(session, "execute", wrapped)
    return hidden


@pytest.mark.parametrize("status", ["applied", "conflict", "rejected"])
@pytest.mark.parametrize("different_hash", [False, True])
async def test_unique_insert_race_reuses_result_without_mutating_it(
    test_client, async_session, monkeypatch, push_context, status, different_hash
):
    _, token, writer, _ = push_context
    operation = goal_operation()
    if status == "conflict":
        assert (await push(test_client, token, writer, [operation])).json()["results"][
            0
        ]["status"] == "applied"
        operation["operation_id"] = str(uuid4())
    elif status == "rejected":
        operation["payload"] = {}
    first = (await push(test_client, token, writer, [operation])).json()["results"][0]
    assert first["status"] == status
    await async_session.commit()
    row = (
        await async_session.execute(
            select(SyncOperation).where(
                SyncOperation.operation_id == operation["operation_id"]
            )
        )
    ).scalar_one()
    stored = row.result_json
    candidate = deepcopy(operation)
    if different_hash:
        candidate["payload"]["description"] = "Different request with the same ID"
    hidden = hide_initial_operation_lookup(
        monkeypatch, async_session, operation["operation_id"]
    )
    following = goal_operation(title="Following race")
    response = await push(test_client, token, writer, [candidate, following])
    assert response.status_code == 200, response.text
    result, later = response.json()["results"]
    assert hidden == [True]
    if different_hash:
        assert (
            result["status"] == "rejected"
            and result["error_code"] == "OPERATION_ID_REUSED"
        )
    else:
        assert result == (
            {**first, "status": "already_applied"} if status == "applied" else first
        )
    assert later["status"] == "applied"
    await async_session.refresh(row)
    assert row.result_json == stored
    for model in (EntityRevisionSnapshot, SyncChange):
        rows = (await async_session.execute(select(model))).scalars().all()
        assert len(rows) == (1 if status == "rejected" else 2)


@pytest.mark.parametrize("raced", [False, True])
@pytest.mark.parametrize("incomplete", ["processing", "empty-result"])
async def test_incomplete_replay_aborts_entire_batch_and_allows_safe_retry(
    runtime_http,
    monkeypatch,
    raced,
    incomplete,
):
    client, engine, headers, _, writer = runtime_http
    token = headers["Authorization"].removeprefix("Bearer ")
    sessions = async_sessionmaker(engine, expire_on_commit=False)
    operation = goal_operation(title="Pending operation")
    material, replica = frozen_batch(token, writer, [operation])
    original = material.operations[0]
    async with sessions.begin() as seed:
        device = (
            await seed.execute(
                select(ClientDevice).where(ClientDevice.public_id == writer)
            )
        ).scalar_one()
        assert device.id is not None
        owner = device.user_id
        pending = SyncOperation(
            user_id=owner,
            device_id=device.id,
            operation_id=operation["operation_id"],
            request_hash=operation_hash(original, replica=replica),
            challenge_context_json=receipt_context(
                original, material.context_for(operation["operation_id"]), replica
            ),
            entity_type="plan_node",
            entity_uuid=operation["entity_uuid"],
            action="upsert",
            status="processing" if incomplete == "processing" else "applied",
            result_json="{}",
        )
        seed.add(pending)
        await seed.flush()
        pending_id = pending.id
    baseline = await database_state(engine)
    before = goal_operation(title="Must roll back before pending operation")
    after = goal_operation(title="Must not run after pending operation")
    with pytest.raises(DomainError) as failure:
        async with sessions.begin() as session:
            if raced:
                hidden = hide_initial_operation_lookup(
                    monkeypatch, session, operation["operation_id"]
                )
            user = await session.get(User, owner)
            assert user is not None
            request, scope = frozen_batch(token, writer, [before, operation, after])
            await process_push(
                user, request, session, next_protocol=True, replica=scope
            )
    assert failure.value.code == "OPERATION_IN_PROGRESS"
    if raced:
        assert hidden == [True]
    async with sessions() as session:
        for model in (PlanNode, EntityRevisionSnapshot, SyncChange, SyncCursor):
            assert (await session.execute(select(model))).scalars().all() == []
        rows = (await session.execute(select(SyncOperation))).scalars().all()
        assert len(rows) == 1 and rows[0].operation_id == operation["operation_id"]
    # An actually persisted incomplete result cannot be proven, even for
    # unrelated requests. The real dependency rolls back their tentative writes.
    unrelated = await push(client, token, writer, [before, after])
    assert unrelated.status_code == 400, unrelated.text
    assert unrelated.json()["detail"]["code"] == "CHALLENGE_RECEIPT_INVALID"
    assert await database_state(engine) == baseline
    # The harness staged an orphan. Clearing that synthetic reservation
    # models the competing transaction's rollback before an original-ID retry.
    async with sessions.begin() as repair:
        row = await repair.get(SyncOperation, pending_id)
        assert row is not None and row.operation_id == operation["operation_id"]
        await repair.delete(row)
    for expected in ("applied", "already_applied"):
        response = await push(client, token, writer, [before, operation, after])
        assert response.status_code == 200, response.text
        assert [r["status"] for r in response.json()["results"]] == [expected] * 3


async def test_operation_insert_constraint_isolated_from_following_item(
    test_client, async_session, push_context
):
    _, token, writer, _ = push_context
    blocked, later = (
        goal_operation(title="Blocked operation record"),
        goal_operation(title="After operation failure"),
    )
    await async_session.execute(
        text(
            "CREATE TRIGGER reject_operation BEFORE INSERT ON sync_operations "
            f"WHEN NEW.operation_id = '{blocked['operation_id']}' "
            "BEGIN SELECT RAISE(ABORT, 'injected operation constraint'); END"
        )
    )
    await async_session.commit()
    response = await push(test_client, token, writer, [blocked, later])
    rejected, applied = response.json()["results"]
    assert (
        rejected["error_code"] == "CONSTRAINT_VIOLATION"
        and rejected["status"] == "rejected"
    )
    assert applied["status"] == "applied"
    for model in (EntityRevisionSnapshot, SyncChange, SyncOperation):
        rows = (await async_session.execute(select(model))).scalars().all()
        assert len(rows) == 1 and rows[0].entity_uuid == later["entity_uuid"]


@pytest.mark.parametrize("failure_point", ["result", "cursor"])
async def test_final_persistence_failure_rolls_back_business_and_replay_state(
    async_session, async_engine, test_client, push_context, failure_point
):
    owner, token, writer, _ = push_context
    operation = goal_operation(title="Retry after final persistence failure")
    target = (
        "UPDATE ON sync_operations"
        if failure_point == "result"
        else "INSERT ON sync_cursors"
    )
    await async_session.execute(
        text(
            f"CREATE TRIGGER reject_final_write BEFORE {target} "
            "BEGIN SELECT RAISE(ABORT, 'injected final persistence failure'); END"
        )
    )
    await async_session.commit()
    sessions = async_sessionmaker(async_engine, expire_on_commit=False)
    with pytest.raises(IntegrityError, match="injected final persistence failure"):
        async with sessions.begin() as session:
            user = await session.get(User, owner)
            assert user is not None
            request, replica = frozen_batch(token, writer, [operation])
            await process_push(
                user, request, session, next_protocol=True, replica=replica
            )
    async with sessions.begin() as session:
        for model in (
            PlanNode,
            EntityRevisionSnapshot,
            SyncChange,
            SyncOperation,
            SyncCursor,
        ):
            assert (await session.execute(select(model))).scalars().all() == []
        await session.execute(text("DROP TRIGGER reject_final_write"))
    first = await push(test_client, token, writer, [operation])
    assert first.status_code == 200, first.text
    assert first.json()["results"][0]["status"] == "applied"
    retry = await push(test_client, token, writer, [operation])
    assert retry.json()["results"][0]["status"] == "already_applied"


def once_transition(activity, version=0, head=None, *, undo=False):
    operands = {"reverts_event_uuid": head, "event_type": "revert"} if undo else {}
    item = event_operation(activity, **operands)
    item["payload"]["one_time"] = {
        "event_uuid": item["entity_uuid"],
        "action": "undo" if undo else "complete",
        "expected_version": version,
        "expected_head_event_uuid": head,
        "reverts_event_uuid": head if undo else None,
    }
    return item


@pytest.mark.parametrize("reverted", [False, True])
async def test_secondary_completes_and_undoes_once_without_deleting_the_task(
    test_client, async_session, push_context, reverted
):
    _, token, writer, secondary = push_context
    task = activity_with_rule({"type": "once"})
    assert (await push(test_client, token, writer, [task])).json()["results"][0][
        "status"
    ] == "applied"
    event = once_transition(task["entity_uuid"])
    operations = [event]
    if reverted:
        operations.append(
            once_transition(task["entity_uuid"], 1, event["entity_uuid"], undo=True)
        )
    remove = deletion(task)
    operations.append(remove)
    response = await push(test_client, token, secondary, operations)
    assert response.status_code == 200, response.text
    results = response.json()["results"]
    assert all(r["status"] == "applied" for r in results[:-1])
    assert (
        results[-1]["status"] == "rejected"
        and results[-1]["error_code"] == "DEVICE_CAPABILITY_DENIED"
    )
    node = (await async_session.execute(select(PlanNode))).scalar_one()
    assert node.deleted_at is None
    retry = await push(test_client, token, secondary, operations)
    assert retry.json()["results"] == [
        {**r, "status": "already_applied"} if r["status"] == "applied" else r
        for r in results
    ]
    if reverted:
        completed_again = once_transition(
            task["entity_uuid"], 2, operations[1]["entity_uuid"]
        )
        checked = await push(
            test_client, token, secondary, [completed_again, remove, deletion(task)]
        )
        checked_results = checked.json()["results"]
        assert [r["status"] for r in checked_results] == [
            "applied",
            "rejected",
            "rejected",
        ]
        assert (
            checked_results[1] == results[-1]
            and checked_results[2]["error_code"] == "DEVICE_CAPABILITY_DENIED"
        )
    # A separately authorized primary edit can remove the structure.
    primary = await push(test_client, token, writer, [deletion(task)])
    assert primary.json()["results"][0]["status"] == "applied"
    await async_session.refresh(node)
    assert node.deleted_at is not None


@pytest.mark.parametrize(
    "kind", ["unfinished", "recurring", "goal", "metric", "missing", "rename"]
)
async def test_secondary_facts_capability_does_not_grant_structure_access(
    test_client, async_session, push_context, kind
):
    _, token, writer, secondary = push_context
    original = (
        metric_operation()
        if kind == "metric"
        else goal_operation()
        if kind == "goal"
        else activity_operation()
        if kind == "recurring"
        else activity_with_rule({"type": "once"})
    )
    assert (await push(test_client, token, writer, [original])).json()["results"][0][
        "status"
    ] == "applied"
    if kind in {"recurring", "rename"}:
        assert (
            await push(
                test_client,
                token,
                secondary,
                [
                    once_transition(original["entity_uuid"])
                    if kind == "rename"
                    else event_operation(original["entity_uuid"])
                ],
            )
        ).json()["results"][0]["status"] == "applied"
    candidate = deletion(original)
    if kind == "missing":
        candidate["entity_uuid"] = str(uuid4())
    elif kind == "rename":
        candidate = deepcopy(original)
        candidate.update(operation_id=str(uuid4()), base_revision=1)
        candidate["payload"]["title"] = "Unauthorized rename"
    response = await push(test_client, token, secondary, [candidate])
    denied = response.json()["results"][0]
    assert (
        denied["status"] == "rejected"
        and denied["error_code"] == "DEVICE_CAPABILITY_DENIED"
    )

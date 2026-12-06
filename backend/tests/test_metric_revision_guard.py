"""New operations must never endorse the ORM's rounded view of an old revision."""

import hashlib
import json
from uuid import uuid4

import pytest
from sqlalchemy import text

from src.v2.encoding import canonical_json, operation_hash
from src.v2.replica_context import EPOCH_HEADER, INSTANCE_HEADER, ReplicaIdentity
from src.v2.schemas import SyncOperationRequest
from src.v2.challenge_round import initial_round_head
from tests.test_challenge_profile import batch
from tests.test_http_commit_boundary import runtime_http as runtime_http
from tests.test_metric_mutations import observation_operation
from tests.test_next_structural_sync import metric, node, operation
from tests.test_v5_production_sync import production_v5 as production_v5


def sender(client, headers, device):
    async def send(*operations):
        heads = {
            op["operation_id"]: initial_round_head(op["entity_uuid"]).model_dump(
                mode="json"
            )
            for op in operations
            if op["payload"].get("node_kind") == "activity"
        }
        response = await client.post(
            "/api/v2/sync/rounds/push",
            headers=headers,
            json=batch(device, operations, heads),
        )
        assert response.status_code == 200, response.text
        return response.json()["results"]

    return send


def refused(result):
    assert (
        result["status"] == "rejected"
        and result["error_code"] == "METRIC_HISTORY_INVALID"
    ), result
    assert result["entity"] is None and result["revision"] is None


async def replace_snapshot(db, identity, revision, raw):
    await db.execute(
        text("""UPDATE entity_revision_snapshots SET payload_json=:raw,payload_hash=:digest
            WHERE entity_uuid=:id AND revision=:rev"""),
        dict(
            raw=raw,
            digest=hashlib.sha256(raw.encode()).hexdigest(),
            id=identity,
            rev=revision,
        ),
    )


async def test_old_target_replay_survives_but_new_noop_edit_and_delete_are_isolated(
    production_v5,
):
    client, engine, headers, device = production_v5
    send = sender(client, headers, device)
    mid = str(uuid4())
    first = operation(metric(), identity=mid, kind="metric")
    edit = operation(
        dict(metric(), target_value="70.123457"),
        identity=mid,
        kind="metric",
        revision=1,
    )
    created, original = await send(first, edit)
    assert created["revision"] == 1 and original["revision"] == 2

    # Reproduce a pre-upgrade revision. The request, receipt, change and snapshot
    # retain seven places. SQLite holds the unrounded REAL but Numeric reads six.
    edit["payload"]["target_value"] = "70.1234567"
    original["entity"]["target_value"] = 70.1234567
    raw = canonical_json(original["entity"])
    request = SyncOperationRequest.model_validate(edit)
    replica = ReplicaIdentity(headers[INSTANCE_HEADER], headers[EPOCH_HEADER])
    async with engine.begin() as db:
        await db.execute(text("UPDATE tracked_metrics SET target_value=70.1234567"))
        await replace_snapshot(db, mid, 2, raw)
        await db.execute(
            text("UPDATE sync_changes SET payload_json=:raw WHERE revision=2"),
            dict(raw=raw),
        )
        sidecar = json.loads(
            (
                await db.execute(
                    text(
                        "SELECT challenge_context_json FROM sync_operations WHERE base_revision=1"
                    )
                )
            ).scalar_one()
        )
        sidecar["original"] = request.model_dump(mode="json")
        await db.execute(
            text("""UPDATE sync_operations SET challenge_context_json=:sidecar,
            request_hash=:digest,result_json=:result WHERE base_revision=1"""),
            dict(
                sidecar=canonical_json(sidecar),
                digest=operation_hash(request, replica=replica),
                result=canonical_json(original),
            ),
        )

    stale = operation(metric(), identity=mid, kind="metric", revision=1)
    inherited = dict(
        stale,
        operation_id=str(uuid4()),
        payload=dict(metric(), description="rename only"),
    )
    direct = dict(inherited, operation_id=str(uuid4()), base_revision=2)
    delete = operation(identity=mid, kind="metric", revision=2, action="delete")
    following = observation_operation(mid)
    ops = [edit, stale, inherited, direct, delete, following]
    result = await send(*ops)
    assert result[0] == dict(original, status="already_applied")
    for denied in result[1:-1]:
        refused(denied)
    assert result[-1]["status"] == "applied"
    assert await send(*ops) == [
        *result[:-1],
        dict(result[-1], status="already_applied"),
    ]
    async with engine.connect() as db:
        assert (
            await db.execute(
                text("SELECT revision,target_value,deleted_at FROM tracked_metrics")
            )
        ).one() == (2, 70.1234567, None)
        assert (
            await db.execute(
                text(
                    "SELECT payload_json FROM sync_changes WHERE entity_type='metric' ORDER BY revision"
                )
            )
        ).scalars().all() == [canonical_json(created["entity"]), raw]
        assert (
            await db.execute(text("SELECT count(*) FROM entity_revision_snapshots"))
        ).scalar_one() == 3


@pytest.mark.parametrize("tombstone", [False, True])
async def test_raw_storage_drift_blocks_deletes_and_repeat_deletes(
    runtime_http, tombstone
):
    client, engine, headers, _, device = runtime_http
    send = sender(client, headers, device)
    plan = node()
    activity = operation(plan)
    mid = str(uuid4())
    definition = operation(
        dict(metric(), name="m", unit="kg", target_value_upper=1),
        identity=mid,
        kind="metric",
    )
    link = operation(
        dict(activity_uuid=activity["entity_uuid"], metric_uuid=mid),
        identity=str(uuid4()),
        kind="activity_metric_link",
    )
    observation = observation_operation(mid)
    observation["payload"]["value"] = "1"
    entities = [link, observation, definition]
    assert all(
        r["status"] == "applied"
        for r in await send(activity, definition, link, observation)
    )
    deletes = [
        operation(
            identity=op["entity_uuid"],
            kind=op["entity_type"],
            revision=1,
            action="delete",
        )
        for op in entities
    ]
    if tombstone:
        accepted = await send(*deletes)
        assert all(r["status"] == "applied" and r["revision"] == 2 for r in accepted)
        repeated = [dict(op, operation_id=str(uuid4())) for op in deletes]
        assert [r["revision"] for r in await send(*repeated)] == [2] * 3
    async with engine.begin() as db:
        # These all still read as 1.000000 through the ORM.
        await db.execute(
            text("UPDATE activity_metric_links_v2 SET coefficient=1.0000001")
        )
        await db.execute(text("UPDATE metric_observations SET value=1.0000001"))
        await db.execute(
            text("UPDATE tracked_metrics SET target_value_upper=1.0000001")
        )
    # Duplicate creates normally carry a conflict projection (including the
    # immutable observation). It must not repeat the rounded value either.
    candidates = [dict(op, operation_id=str(uuid4())) for op in deletes + entities]
    for result in await send(*candidates):
        refused(result)
    if tombstone:
        assert await send(*deletes) == [
            dict(r, status="already_applied") for r in accepted
        ]


@pytest.mark.parametrize(
    "damage",
    [
        "missing",
        "digest",
        "identity",
        "wrong_value",
        "alias",
        "duplicate",
        "stale_base",
    ],
)
async def test_require_exact_indexed_revision_before_merge(runtime_http, damage):
    client, engine, headers, _, device = runtime_http
    send = sender(client, headers, device)
    mid = str(uuid4())
    body = dict(metric(), name="m", unit="kg", target_value=1)
    first = operation(body, identity=mid, kind="metric")
    edit = operation(
        dict(body, description="server"), identity=mid, kind="metric", revision=1
    )
    results = await send(first, edit)
    rev = 1 if damage == "stale_base" else 2
    snapshot = results[rev - 1]["entity"]
    async with engine.begin() as db:
        if damage == "missing":
            await db.execute(
                text("DELETE FROM entity_revision_snapshots WHERE revision=2")
            )
        elif damage == "digest":
            await db.execute(
                text(
                    "UPDATE entity_revision_snapshots SET payload_hash='bad' WHERE revision=2"
                )
            )
        else:
            raw = canonical_json(snapshot)
            if damage == "identity":
                raw = canonical_json(dict(snapshot, public_id=str(uuid4())))
            elif damage == "wrong_value":
                raw = canonical_json(dict(snapshot, target_value=2))
            elif damage == "duplicate":
                raw = raw[:-1] + ',"target_value":1}'
            else:
                raw = raw.replace(
                    '"target_value":1.0', '"target_value":1.00000000000000001'
                )
            await replace_snapshot(db, mid, rev, raw)
    stale = dict(first, operation_id=str(uuid4()), base_revision=1)
    refused((await send(stale))[0])
    assert await send(edit) == [dict(results[1], status="already_applied")]


async def test_valid_snapshot_survives_transport_reset_and_equivalent_spelling(
    runtime_http,
):
    client, engine, headers, _, device = runtime_http
    send = sender(client, headers, device)
    mid = str(uuid4())
    first = operation(
        dict(metric(), name="m", unit="kg", target_value=1), identity=mid, kind="metric"
    )
    (created,) = await send(first)
    async with engine.begin() as db:
        await db.execute(text("DELETE FROM sync_changes"))
        await replace_snapshot(
            db, mid, 1, canonical_json(dict(created["entity"], target_value=1))
        )
    edit = dict(first, operation_id=str(uuid4()), base_revision=1)
    (result,) = await send(edit)
    assert result["status"] == "applied" and result["revision"] == 2

"""New-write validation, original receipts, and cold reads over migrated SQLite."""

from copy import deepcopy
from decimal import Decimal
import json
from pathlib import Path
from uuid import uuid4

import pytest
from sqlalchemy import text

from src.v2.encoding import canonical_json, operation_hash
from src.v2.schemas import SyncOperationRequest
from src.v2.write_validation import valid_contract_text, valid_metric_number
from tests.test_challenge_profile import batch, initial_round_head
from tests.test_http_commit_boundary import runtime_http as runtime_http
from tests.test_metric_mutations import observation_operation
from tests.test_next_structural_sync import metric, node, operation
from tests.test_v5_production_sync import production_v5 as production_v5


VECTORS = json.loads(
    (
        Path(__file__).resolve().parents[2] / "contracts/validation/metric-values.json"
    ).read_text()
)


def test_cross_platform_vectors():
    for key, expected in (("accepted", True), ("rejected", False)):
        for literal in VECTORS[key]:
            assert valid_metric_number(Decimal(literal)) == expected, literal
    for key, expected in (("valid_text", True), ("invalid_text", False)):
        for value in VECTORS[key]:
            assert valid_contract_text(value) == expected, value


async def _exercise(context, version, rounds):
    client, engine, headers, device = context
    path = "/api/v2/sync/" + ("rounds/" if rounds else "")

    def body(ops):
        if not rounds:
            return dict(device_id=device, operations=ops)
        return batch(
            device,
            ops,
            {
                op["operation_id"]: initial_round_head(op["entity_uuid"]).model_dump(
                    mode="json"
                )
                for op in ops
                if op["entity_type"] == "plan_node"
            },
        )

    async def push(*ops):
        response = await client.post(path + "push", headers=headers, json=body(ops))
        assert response.status_code == 200, response.text
        return response.json()["results"]

    plan, definition = (
        node(),
        dict(
            metric(),
            target_direction="range",
            target_value="-1.25",
            target_value_upper="70.123456",
        ),
    )
    if version == 4:
        plan.pop("appearance")
        definition.pop("appearance")
    activity = operation(plan, identity=str(uuid4()))
    tracked = operation(definition, identity=str(uuid4()), kind="metric")
    mid = tracked["entity_uuid"]
    link = operation(
        dict(
            activity_uuid=activity["entity_uuid"],
            metric_uuid=mid,
            coefficient="0.000001",
        ),
        identity=str(uuid4()),
        kind="activity_metric_link",
    )
    obs = observation_operation(mid)
    obs["payload"].update(
        source_type="automation", external_event_id="one", value=70.123456
    )
    ops = [activity, tracked, link, obs]
    ack = await push(*ops)
    assert [a["status"] for a in ack] == ["applied"] * 4, ack
    replay = await push(*ops)
    assert [a["status"] for a in replay] == ["already_applied"] * 4
    assert [a["entity"] for a in replay] == [a["entity"] for a in ack]
    for endpoint in ("changes", "bootstrap"):
        params = {"device_id": device}
        if rounds:
            params["challenge_contract"] = "1"
        response = await client.get(path + endpoint, headers=headers, params=params)
        assert response.status_code == 200, response.text
        changes = {c["entity_uuid"]: c for c in response.json()["changes"]}
        for a in ack[1:]:
            change = changes[a["entity_uuid"]]
            assert change["revision"] == a["revision"] == 1
            assert change["payload"] == a["entity"]

    # Ambiguous inbound JSON must not collide with an already successful receipt.
    raw = json.dumps(body([obs]))
    for replacement in (
        "70.1234560000000000001",
        "1e999",
        "NaN",
        '70, "value": 70.123456',
        r'"\ud800"',
    ):
        response = await client.post(
            path + "push",
            headers={**headers, "Content-Type": "application/json"},
            content=raw.replace("70.123456", replacement),
        )
        assert response.status_code == 422, response.text
        assert replacement not in response.text

    invalid = []
    for patch in [
        {"value": "70.1234567"},
        {"value": "1e309"},
        {"timezone": "localtime"},
        {"timezone": "posix/UTC"},
        {"timezone": "right/UTC"},
        {"timezone": "Factory"},
        {"value": "1e-7"},
        {"value": "100000000000.1"},
        {"unit": " "},
        {"source_type": "smart_device"},
        {"source_type": "automation", "external_event_id": "\u3000"},
    ]:
        item = observation_operation(mid)
        item["payload"].update(patch)
        invalid.append(item)
    for patch in [
        {"target_value": "-0.0000001"},
        {"target_value_upper": "100000000000.1"},
        {"unit": "\u007f"},
        {"name": "\u00a0"},
    ]:
        invalid.append(
            operation({**definition, **patch}, identity=mid, kind="metric", revision=1)
        )
    invalid.append(
        operation(
            dict(link["payload"], coefficient="0.1234567"),
            identity=link["entity_uuid"],
            kind="activity_metric_link",
            revision=1,
        )
    )
    for title, target in [("  ", 1), ("fraction", "1.5"), ("overflow", 2**31)]:
        invalid.append(
            operation(
                dict(
                    plan,
                    title=title,
                    activity=dict(plan["activity"], target_value=target),
                ),
                identity=str(uuid4()),
            )
        )
    rejected = await push(*invalid)
    assert {r["error_code"] for r in rejected} == {"INVALID_PAYLOAD"}, rejected
    assert all(r["status"] == "rejected" for r in rejected)
    assert await push(*invalid) == rejected
    copy_metric = operation(
        dict(definition, status="archived"), identity=str(uuid4()), kind="metric"
    )
    assert (await push(copy_metric))[0]["error_code"] == "DUPLICATE_TITLE"
    async with engine.connect() as c:
        assert (
            await c.execute(text("SELECT count(*) FROM sync_changes"))
        ).scalar_one() == 4
        assert (
            await c.execute(text("SELECT count(*) FROM metric_observations"))
        ).scalar_one() == 1

    # A stale invalid edit cannot survive by rebasing or becoming a no-op.
    edit = operation(
        dict(definition, description="new"), identity=mid, kind="metric", revision=1
    )
    assert (await push(edit))[0]["status"] == "applied"
    stale = deepcopy(edit)
    stale["operation_id"] = str(uuid4())
    stale["payload"]["target_value_upper"] = "70.1234560000000000001"
    assert (await push(stale))[0]["error_code"] == "INVALID_PAYLOAD"

    # Fault injection models an unexpected storage conversion. The operation's
    # savepoint must roll back before publishing a revision, change or success.
    async with engine.begin() as c:
        await c.execute(
            text(
                "CREATE TRIGGER shift AFTER INSERT ON metric_observations BEGIN UPDATE metric_observations SET value=value+1 WHERE id=NEW.id; END"
            )
        )
    assert (await push(observation_operation(mid)))[0][
        "error_code"
    ] == "INVALID_PAYLOAD"
    async with engine.connect() as c:
        assert (
            await c.execute(text("SELECT count(*) FROM metric_observations"))
        ).scalar_one() == 1
        assert (
            await c.execute(text("SELECT count(*) FROM sync_changes"))
        ).scalar_one() == 5


async def test_v4_metric_contract(runtime_http):
    client, engine, bearer, _, device = runtime_http
    await _exercise((client, engine, bearer, device), 4, False)


@pytest.mark.parametrize("rounds", [False, True])
async def test_v5_metric_contract(production_v5, rounds):
    await _exercise(production_v5, 5, rounds)


async def test_legacy_precision_receipt_replays_without_rewriting_or_fresh_acceptance(
    runtime_http,
):
    client, engine, headers, _, device = runtime_http

    async def push(op):
        response = await client.post(
            "/api/v2/sync/push",
            headers=headers,
            json=dict(device_id=device, operations=[op]),
        )
        assert response.status_code == 200
        return response.json()["results"][0]

    definition = operation(
        dict(name="Old", unit="kg"), kind="metric", identity=str(uuid4())
    )
    assert (await push(definition))["status"] == "applied"
    obs = observation_operation(definition["entity_uuid"])
    obs["payload"]["value"] = "70.123457"
    stored = await push(obs)
    assert stored["status"] == "applied"
    # Recreate the legacy mismatch: SQLite rounded the value, but the durable
    # receipt and original request hash retained seven fractional digits.
    obs["payload"]["value"] = "70.1234567"
    stored["entity"]["value"] = 70.1234567
    digest = operation_hash(SyncOperationRequest.model_validate(obs))
    original = canonical_json(stored)
    async with engine.begin() as c:
        await c.execute(
            text(
                "UPDATE sync_operations SET request_hash=:digest,result_json=:result WHERE operation_id=:op"
            ),
            dict(digest=digest, result=original, op=obs["operation_id"]),
        )
    assert await push(obs) == dict(stored, status="already_applied")
    new = dict(obs, operation_id=str(uuid4()), entity_uuid=str(uuid4()))
    assert (await push(new))["error_code"] == "INVALID_PAYLOAD"
    async with engine.connect() as c:
        assert (
            await c.execute(
                text(
                    "SELECT request_hash,result_json FROM sync_operations WHERE operation_id=:op"
                ),
                dict(op=obs["operation_id"]),
            )
        ).one() == (digest, original)
        assert (
            await c.execute(text("SELECT count(*) FROM metric_observations"))
        ).scalar_one() == 1

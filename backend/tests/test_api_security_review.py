"""Exercise real HTTP permissions, recovery evidence and immutable history triage."""

import json
from uuid import uuid4

import pytest
from sqlalchemy import text

from scripts.audit_metric_history import audit
from src.v2.replica_context import EPOCH_HEADER, INSTANCE_HEADER, PROTOCOL_HEADER
from tests.test_challenge_profile import batch
from tests.test_http_commit_boundary import database_state, runtime_http as runtime_http
from tests.test_next_structural_sync import metric, operation
from tests.test_v5_production_sync import production_v5 as production_v5


async def test_management_requires_current_replica_even_when_target_is_legacy(
    production_v5,
):
    client, engine, headers, device = production_v5
    base = f"/api/v2/devices/{device}"
    before = await database_state(engine)
    for method, path, body in [
        ("POST", base + "/make-primary", None),
        ("PATCH", base + "/editing", {"structural_edit_enabled": True}),
        ("DELETE", base, None),
    ]:
        for name, value, status, code in [
            (EPOCH_HEADER, "invalid", 400, "INVALID_SYNC_CONTEXT"),
            (EPOCH_HEADER, str(uuid4()), 409, "SYNC_EPOCH_MISMATCH"),
            (INSTANCE_HEADER, str(uuid4()), 409, "SERVER_IDENTITY_MISMATCH"),
            (PROTOCOL_HEADER, "4", 426, "CLIENT_UPGRADE_REQUIRED"),
        ]:
            result = await client.request(
                method, path, headers=headers | {name: value}, json=body
            )
            assert result.status_code == status
            assert result.json()["detail"]["code"] == code
        assert await database_state(engine) == before
    async with engine.begin() as db:
        await db.execute(
            text("UPDATE client_devices SET registered_protocol_version=NULL")
        )
    revoked = await client.delete(base, headers=headers)
    assert revoked.status_code == 204 and revoked.content == b""
    assert (await client.delete(base, headers=headers)).status_code == 404


async def test_history_triage_is_read_only_and_reports_divergent_evidence(
    production_v5,
):
    client, engine, headers, device = production_v5
    mid = str(uuid4())
    operations = [
        operation(metric(), identity=mid, kind="metric"),
        operation(
            dict(
                metric_uuid=mid,
                value="70.123456",
                unit="kg",
                occurred_at="2026-11-01T09:00:00Z",
                local_date="2026-11-01",
                timezone="UTC",
            ),
            identity=str(uuid4()),
            kind="metric_observation",
        ),
    ]
    result = await client.post(
        "/api/v2/sync/rounds/push",
        headers=headers,
        json=batch(device, operations),
    )
    assert [r["status"] for r in result.json()["results"]] == ["applied", "applied"]
    from pathlib import Path

    path = Path(engine.url.database)
    before = await database_state(engine)
    clean = audit(path)
    assert clean["issues"] == {}, clean
    assert clean["scanned"]["applied_receipts"] == 2
    assert await database_state(engine) == before
    async with engine.begin() as db:
        await db.execute(text("UPDATE metric_observations SET value=70.123457"))
        await db.execute(
            text(
                "UPDATE sync_operations SET result_json='{}' WHERE entity_type='metric'"
            )
        )
        await db.execute(
            text(
                "UPDATE entity_revision_snapshots SET payload_hash='bad' WHERE entity_type='metric'"
            )
        )
        await db.execute(text("DELETE FROM sync_changes WHERE entity_type='metric'"))
    before = await database_state(engine)
    result = audit(path)
    assert set(result["issues"]) == {
        "current_value_differs",
        "receipt_snapshot_disagreement",
        "snapshot_digest",
    }
    assert result["review_required"] == {"missing_change_check_restore_boundary": 1}
    assert "70.123" not in json.dumps(result)
    assert mid not in json.dumps(result)
    assert await database_state(engine) == before
    async with engine.begin() as db:
        await db.execute(
            text(
                "UPDATE metric_observations SET source_type='smart_device',external_event_id=NULL"
            )
        )
    assert audit(path)["issues"]["unrepresentable_or_invalid_current_pair"] == 1


def test_history_triage_does_not_create_a_missing_database(tmp_path):
    target = tmp_path / "absent.sqlite"
    with pytest.raises(FileNotFoundError):
        audit(target)
    assert not target.exists()

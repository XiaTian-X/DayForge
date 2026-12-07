"""Prove historical triage detects divergent versions without exposing personal data."""

from copy import deepcopy
import hashlib
import json
import sys
from pathlib import Path
from uuid import uuid4

import pytest
from sqlalchemy import text

from scripts.audit_metric_history import audit, main
from src.storage.release_marker import create_restore_asset_root
from src.storage.logical_archive import export_archive, import_archive
from src.v2.encoding import canonical_json
from tests.test_logical_archive import migrate
from tests.test_challenge_profile import batch
from tests.test_http_commit_boundary import database_state, runtime_http as runtime_http
from tests.test_metric_mutations import observation_operation
from tests.test_next_structural_sync import metric, operation
from tests.test_v5_production_sync import production_v5 as production_v5


@pytest.fixture
async def history(production_v5):
    client, engine, headers, device = production_v5
    mid = str(uuid4())

    async def write(op):
        response = await client.post(
            "/api/v2/sync/rounds/push", headers=headers, json=batch(device, [op])
        )
        assert response.status_code == 200, response.text
        result = response.json()["results"][0]
        assert result["status"] == "applied", result
        return result

    first = await write(operation(metric(), identity=mid, kind="metric"))
    edit = dict(metric(), name="private reading")
    second = await write(operation(edit, identity=mid, kind="metric", revision=1))
    # A stale but identical merge legitimately acknowledges the same revision.
    noop = await write(operation(edit, identity=mid, kind="metric", revision=1))
    assert noop["revision"] == second["revision"] == 2
    reading = observation_operation(mid)
    reading["payload"]["metadata"] = {"flags": [True], "decimal": 0.2}
    reading["payload"]["occurred_at"] = "2025-12-31T23:30:00.123456-08:00"
    observed = await write(reading)
    path = Path(engine.url.database)
    clean = audit(path)
    assert not clean["issues"], clean
    assert clean["scanned"]["snapshots"] == 3
    assert clean["scanned"]["applied_receipts"] == 4
    assert clean["scanned"]["direct_original_payloads_matched"] == 3
    assert clean["scanned"]["structural_merge_or_noop_not_replayed"] == 1
    assert clean["review_required"] == {}
    return engine, path, first, second, observed


@pytest.mark.parametrize(
    "damage", ["older_revision", "bool_revision", "metadata_type", "sidecar"]
)
async def test_receipt_binding_is_bidirectional_and_type_sensitive(history, damage):
    engine, path, first, second, observed = history
    result = deepcopy(second)
    if damage == "older_revision":
        result.update(revision=first["revision"], entity=first["entity"])
    elif damage == "bool_revision":
        result = dict(first, revision=True)
    elif damage == "metadata_type":
        result = deepcopy(observed)
        result["entity"]["metadata"]["flags"] = [1]
    async with engine.begin() as db:
        if damage == "sidecar":
            await db.execute(
                text(
                    "UPDATE sync_operations SET request_hash=:bad WHERE operation_id=:op"
                ),
                dict(bad="0" * 64, op=result["operation_id"]),
            )
        else:
            await db.execute(
                text(
                    "UPDATE sync_operations SET result_json=:bad WHERE operation_id=:op"
                ),
                dict(bad=json.dumps(result), op=result["operation_id"]),
            )
    before = await database_state(engine)
    report = audit(path)
    assert report["issues"] == {"receipt_snapshot_disagreement": 1}, report
    assert "private reading" not in json.dumps(report)
    assert await database_state(engine) == before


@pytest.mark.parametrize(
    "sql,issue",
    [
        ("UPDATE tracked_metrics SET aggregation_type='sum'", "current_value_differs"),
        ("UPDATE tracked_metrics SET deleted_at=updated_at", "current_value_differs"),
        (
            "UPDATE metric_observations SET source_device_public_id=NULL",
            "unrepresentable_or_invalid_current_pair",
        ),
        (
            "UPDATE metric_observations SET local_date='2001-01-01'",
            "unrepresentable_or_invalid_current_pair",
        ),
        ("UPDATE metric_observations SET payload_json='{}'", "current_value_differs"),
        (
            "DELETE FROM entity_revision_snapshots WHERE entity_type='metric' AND revision=1",
            "revision_gap",
        ),
    ],
)
async def test_current_projection_and_missing_revision(history, sql, issue):
    engine, path, *_ = history
    async with engine.begin() as db:
        await db.execute(text(sql))
    report = audit(path)
    assert report["issues"][issue] == 1, report


@pytest.mark.parametrize("field", ["value", "metadata"])
async def test_matching_derived_records_cannot_override_original_measurement(
    history, field
):
    engine, path, _, _, observed = history
    result = deepcopy(observed)
    # The original request and its verified fingerprint remain untouched.
    if field == "value":
        sql = "UPDATE metric_observations SET value=:replacement"
        replacement = "74"
        result["entity"]["value"] = 74
    else:
        sql = "UPDATE metric_observations SET payload_json=:replacement"
        result["entity"]["metadata"]["flags"] = [1]
        replacement = canonical_json(result["entity"]["metadata"])
    raw = canonical_json(result["entity"])
    async with engine.begin() as db:
        await db.execute(text(sql), dict(replacement=replacement))
        await db.execute(
            text(
                "UPDATE entity_revision_snapshots SET payload_json=:raw,payload_hash=:digest WHERE entity_type='metric_observation'"
            ),
            dict(raw=raw, digest=hashlib.sha256(raw.encode()).hexdigest()),
        )
        await db.execute(
            text(
                "UPDATE sync_changes SET payload_json=:raw WHERE entity_type='metric_observation'"
            ),
            dict(raw=raw),
        )
        await db.execute(
            text(
                "UPDATE sync_operations SET result_json=:raw WHERE entity_type='metric_observation'"
            ),
            dict(raw=canonical_json(result)),
        )
    before = await database_state(engine)
    report = audit(path)
    assert report["issues"] == {"original_payload_disagreement": 1}
    assert report["review_required"] == {}
    assert "60.123456" not in json.dumps(report)
    assert await database_state(engine) == before


async def test_logical_restore_and_unexplained_gaps_require_review(
    history, tmp_path, monkeypatch, capsys
):
    engine, path, *_ = history
    assets = tmp_path / "runtime-material"
    archive = export_archive(
        "sqlite:///" + str(path), tmp_path / "logical.zip", asset_root=assets
    )
    restored = tmp_path / "restored.sqlite"
    async with engine.connect() as db:
        instance = (
            await db.execute(text("SELECT instance_uuid FROM server_instances"))
        ).scalar_one()
    restored_root = tmp_path / "restored-material"
    create_restore_asset_root(restored_root, instance)
    import_archive(
        migrate(restored),
        archive,
        asset_root=restored_root,
        expected_instance_id=instance,
    )
    capsys.readouterr()
    monkeypatch.setattr(sys, "argv", ["audit_metric_history", str(restored)])
    assert main() == 1
    restored_report = json.loads(capsys.readouterr().out)
    assert restored_report["issues"] == {}
    assert restored_report["review_required"] == {
        "missing_change_check_restore_boundary": 3
    }
    assert restored_report["scanned"]["direct_original_payloads_matched"] == 3
    # A lost row on a non-restored database has no reliable local discriminator.
    async with engine.begin() as db:
        await db.execute(
            text("DELETE FROM sync_changes WHERE entity_type='metric_observation'")
        )
    missing = audit(path)
    assert missing["issues"] == {}
    assert missing["review_required"] == {"missing_change_check_restore_boundary": 1}
    async with engine.begin() as db:
        await db.execute(
            text("""INSERT INTO sync_changes
            (recipient_user_id,entity_type,entity_uuid,operation,revision,payload_json,
            origin_user_id,origin_device_id,origin_operation_id,changed_at)
            SELECT recipient_user_id,entity_type,entity_uuid,operation,revision,payload_json,
            origin_user_id,origin_device_id,origin_operation_id,changed_at FROM sync_changes
            WHERE entity_type='metric' AND revision=1""")
        )
    duplicate = audit(path)
    assert duplicate["issues"] == {"change_cardinality": 1}
    assert duplicate["review_required"] == missing["review_required"]


@pytest.mark.parametrize(
    "damage",
    [
        "DROP TABLE plan_nodes",
        "ALTER TABLE metric_observations RENAME COLUMN value TO unavailable",
    ],
)
def test_empty_incomplete_evidence_schema_is_not_clean(
    tmp_path, monkeypatch, capsys, damage
):
    import sqlite3
    from contextlib import closing

    path = tmp_path / "empty.sqlite"
    migrate(path)
    with closing(sqlite3.connect(path)) as db:
        db.execute(damage)
        db.commit()
    monkeypatch.setattr(sys, "argv", ["audit_metric_history", str(path)])
    assert main() == 2
    assert json.loads(capsys.readouterr().out) == {"error": "incomplete inspection"}


@pytest.mark.parametrize(
    "damage",
    [
        {"conflicting_fields": 42},
        {"conflicting_fields": ["value"]},
        {"error_code": "INVALID_PAYLOAD"},
        {"one_time_conflict": {}},
        {"unknown_receipt_field": True},
        {"message": "\ud800"},
    ],
)
async def test_receipt_envelope_must_support_replay_before_audit_can_pass(
    history, damage, monkeypatch, capsys
):
    engine, path, _, _, observed = history
    async with engine.begin() as db:
        await db.execute(
            text("UPDATE sync_operations SET result_json=:bad WHERE operation_id=:op"),
            dict(bad=json.dumps(observed | damage), op=observed["operation_id"]),
        )
    before = await database_state(engine)
    monkeypatch.setattr(sys, "argv", ["audit_metric_history", str(path)])
    assert main() == 1
    report = json.loads(capsys.readouterr().out)
    assert report["issues"] == {"receipt_snapshot_disagreement": 1}
    assert observed["operation_id"] not in json.dumps(report)
    assert await database_state(engine) == before


async def test_audit_rejects_unrecognized_receipt_fields_even_when_empty(runtime_http):
    client, engine, headers, _, device = runtime_http
    op = operation(metric(), identity=str(uuid4()), kind="metric")
    reply = await client.post(
        "/api/v2/sync/rounds/push", headers=headers, json=batch(device, [op])
    )
    result = reply.json()["results"][0]
    assert result["status"] == "applied"
    path = Path(engine.url.database)
    assert audit(path)["issues"] == {}
    async with engine.begin() as db:
        await db.execute(
            text("UPDATE sync_operations SET result_json=:bad WHERE operation_id=:op"),
            dict(
                bad=json.dumps(result | {"unrecognized_field": None}),
                op=op["operation_id"],
            ),
        )
    assert audit(path)["issues"] == {"receipt_snapshot_disagreement": 1}


async def test_unknown_replica_cannot_select_receipt_contract(
    history, monkeypatch, capsys
):
    engine, path, *_ = history
    async with engine.begin() as db:
        await db.execute(text("UPDATE server_instances SET protocol_version=6"))
    monkeypatch.setattr(sys, "argv", ["audit_metric_history", str(path)])
    assert main() == 2
    assert json.loads(capsys.readouterr().out) == {"error": "incomplete inspection"}

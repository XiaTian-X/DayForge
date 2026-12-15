"""Read-only triage on a consistent SQLite backup. Never rewrites or selects a winner."""

import argparse
from collections import Counter
from contextlib import closing
from datetime import date, datetime
from decimal import Decimal, DecimalException
import hashlib
import json
from pathlib import Path
import sqlite3
from typing import Any
from uuid import UUID

from src.v2.challenge_receipts import validate_receipt_context
from src.v2.errors import DomainError
from src.v2.models import TrackedMetric
from src.v2.next_sync_contract import NextSyncOperationResult
from src.v2.schemas import (
    ActivityMetricLinkPayload,
    ApiModel,
    MetricCore,
    MetricObservationPayload,
    SyncOperationRequest,
    SyncOperationResult,
    utc_iso,
)
from src.v2.write_validation import validate_new_payload

TABLES = {
    "metric": "tracked_metrics",
    "metric_observation": "metric_observations",
    "activity_metric_link": "activity_metric_links_v2",
}
FLAGS = ("show_in_activity_detail", "prompt_on_complete", "is_active")
BAD_DATA = (
    TypeError,
    ValueError,
    KeyError,
    DecimalException,
    RecursionError,
    OverflowError,
    DomainError,
)


def _invalid_constant(_: str) -> None:
    raise ValueError("non-finite JSON")


def _unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    if len(dict(pairs)) != len(pairs):
        raise ValueError("duplicate field")
    return dict(pairs)


def _object(raw: str) -> dict[str, Any]:
    value = json.loads(
        raw,
        parse_float=Decimal,
        parse_constant=_invalid_constant,
        object_pairs_hook=_unique,
    )
    if not isinstance(value, dict):
        raise ValueError("object required")
    return value


def _equal(a: Any, b: Any) -> bool:
    # Python treats true == 1. JSON flags, identities and metadata must not.
    if isinstance(a, dict):
        return (
            isinstance(b, dict)
            and a.keys() == b.keys()
            and all(_equal(v, b[k]) for k, v in a.items())
        )
    if isinstance(a, list):
        return (
            isinstance(b, list)
            and len(a) == len(b)
            and all(_equal(x, y) for x, y in zip(a, b))
        )
    if type(a) is bool or type(b) is bool:
        return a is b
    return bool(a == b)


def _projection(kind: str, row: dict[str, Any]) -> dict[str, Any]:
    # Compare the complete business projection. Appearance has separate stores
    # and differs by protocol. Keep it in receipt-vs-snapshot checks below.
    models: dict[str, type[ApiModel]] = {
        "metric": MetricCore,
        "metric_observation": MetricObservationPayload,
        "activity_metric_link": ActivityMetricLinkPayload,
    }
    model = models[kind]
    fields = {k: row[k] for k in model.model_fields}
    for key in ("value", "coefficient", "target_value", "target_value_upper"):
        if (
            key in fields
            and fields[key] is not None
            and type(fields[key]) not in (int, Decimal)
        ):
            raise ValueError("invalid numeric representation")
    if kind == "metric" and type(fields["decimal_places"]) is not int:
        raise ValueError("invalid display precision")
    if kind == "activity_metric_link" and any(
        type(fields[k]) is not bool for k in FLAGS
    ):
        raise ValueError("invalid flag")
    if kind == "metric_observation":
        if not isinstance(fields["source_device_id"], str):
            raise ValueError("invalid source")
        if not isinstance(fields["metadata"], dict):
            raise ValueError("invalid metadata")
    validate_new_payload(model.model_validate(fields))
    projection = {**fields, "public_id": row["public_id"], "revision": row["revision"]}
    if type(row["revision"]) is not int or row["revision"] < 1:
        raise ValueError("invalid revision")
    dates = ["created_at", "updated_at", "deleted_at"]
    if kind == "metric_observation":
        dates.extend(["occurred_at", "received_at"])
    for k in dates:
        value = row[k]
        if k == "deleted_at" and value is None:
            projection[k] = None
        else:
            instant = datetime.fromisoformat(value)
            if instant.tzinfo is None:
                raise ValueError("missing UTC offset")
            projection[k] = utc_iso(instant)
    return projection


def _current(db: sqlite3.Connection, kind: str, stored: sqlite3.Row) -> dict[str, Any]:
    row = dict(stored)
    owner = row["owner_user_id"]
    for k in ("created_at", "updated_at", "deleted_at", "occurred_at", "received_at"):
        if row.get(k) is not None:
            row[k] = utc_iso(datetime.fromisoformat(row[k]))
    for k in ("target_value", "target_value_upper", "value", "coefficient"):
        if type(row.get(k)) is float:
            row[k] = Decimal(str(row[k]))
    for key, table in (("metric", "tracked_metrics"), ("activity", "plan_nodes")):
        column = "metric_id" if key == "metric" else "activity_node_id"
        if column in row:
            ref = db.execute(
                f"SELECT public_id FROM {table} WHERE owner_user_id=? AND id=?",
                (owner, row[column]),
            ).fetchone()
            if not ref:
                raise ValueError("missing owned endpoint")
            row[key + "_uuid"] = ref[0]
    if kind == "metric_observation":
        row["source_device_id"] = row["source_device_public_id"]
        if (
            row["recorded_by_user_id"] != owner
            or not db.execute(
                "SELECT 1 FROM client_devices WHERE user_id=? AND public_id=?",
                (owner, row["source_device_id"]),
            ).fetchone()
        ):
            raise ValueError("missing owned source")
        row["metadata"] = _object(row["payload_json"])
    if kind == "metric" and row["created_by_user_id"] != owner:
        raise ValueError("wrong creator")
    if kind == "activity_metric_link":
        for key in FLAGS:
            if row[key] not in (0, 1):
                raise ValueError("invalid stored flag")
            row[key] = bool(row[key])
    return _projection(kind, row)


def _check_sidecar(op: sqlite3.Row) -> SyncOperationRequest | None:
    raw = op["challenge_context_json"]
    if raw is None:
        # Non-round receipts have no original request. A well-shaped digest
        # alone cannot prove the submitted input.
        if len(op["request_hash"]) != 64 or any(
            c not in "0123456789abcdef" for c in op["request_hash"]
        ):
            raise ValueError("invalid receipt digest")
        return None
    _, request = validate_receipt_context(raw, op["request_hash"])
    if not isinstance(request, SyncOperationRequest) or (
        str(request.operation_id),
        request.entity_type,
        str(request.entity_uuid),
        request.action,
        request.base_revision,
    ) != (
        op["operation_id"],
        op["entity_type"],
        op["entity_uuid"],
        op["action"],
        op["base_revision"],
    ):
        raise ValueError("wrong source binding")
    return request


def _check_original_content(op: sqlite3.Row, body: dict[str, Any], device: str) -> None:
    """Compare direct writes with the independently retained original input.

    Never compare a sparse rebased edit literally with the merged entity. Device
    and time defaults follow the original ingestion rules. Decode numeric tokens
    from the fingerprint-checked JSON text without a second float conversion.
    """
    raw = _object(op["challenge_context_json"])["original"]["payload"]
    kind = op["entity_type"]
    model: ApiModel
    if kind == "metric_observation":
        model = MetricObservationPayload.model_validate(raw)
    elif kind == "metric":
        # Icon representations are protocol-specific. Match the business fields.
        model = MetricCore.model_validate(
            {key: raw[key] for key in MetricCore.model_fields if key in raw}
        )
    else:
        model = ActivityMetricLinkPayload.model_validate(raw)
    validate_new_payload(model)
    expected = model.model_dump(mode="python")
    if kind == "metric_observation" and expected["source_device_id"] is None:
        expected["source_device_id"] = device
    actual = _projection(kind, body)
    for key, value in expected.items():
        if isinstance(value, datetime):
            value = utc_iso(value)
        elif isinstance(value, date):
            value = value.isoformat()
        elif isinstance(value, UUID):
            value = str(value)
        if not _equal(value, actual[key]):
            raise ValueError("original payload disagrees")


def _receipt_model(db: sqlite3.Connection) -> type[SyncOperationResult]:
    # Match the replay contract of the inspected replica. A damaged receipt
    # must not be able to select its own decoder by adding/removing fields.
    versions = [
        tuple(row)
        for row in db.execute(
            "SELECT id,protocol_version FROM server_instances LIMIT 2"
        )
    ]
    if versions == [(1, 4)]:
        return SyncOperationResult
    if versions == [(1, 5)]:
        return NextSyncOperationResult
    raise ValueError("unknown replica protocol")


def audit(path: Path) -> dict[str, Any]:
    issues: Counter[str] = Counter()
    review_required: Counter[str] = Counter()
    scanned: Counter[str] = Counter()
    examples: list[dict[str, Any]] = []

    def flag(reason: str, table: str, row_id: int, *, review: bool = False) -> None:
        bucket = review_required if review else issues
        bucket[reason] += 1
        if len(examples) < 100:
            examples.append(dict(reason=reason, table=table, row_id=row_id))

    with closing(
        sqlite3.connect(path.resolve(strict=True).as_uri() + "?mode=ro", uri=True)
    ) as db:
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("BEGIN")
        receipt_model = _receipt_model(db)
        # A missing column must be detected even when there are no rows.
        # Use the mapped schema rather than an independent list of columns.
        for name in (
            *TABLES.values(),
            "plan_nodes",
            "client_devices",
            "entity_revision_snapshots",
            "sync_changes",
            "sync_operations",
        ):
            if not db.execute(
                "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=?", (name,)
            ).fetchone():
                raise ValueError("missing evidence table")
            columns = {row[1] for row in db.execute(f"PRAGMA table_info({name})")}
            if not columns.issuperset(
                TrackedMetric.metadata.tables[name].columns.keys()
            ):
                raise ValueError("incomplete evidence schema")
        for (
            group
        ) in db.execute("""SELECT min(id) FROM tracked_metrics WHERE deleted_at IS NULL
            GROUP BY owner_user_id,name HAVING count(*)>1"""):
            flag("duplicate_live_name_group", "tracked_metrics", group[0])
        for kind, table in TABLES.items():
            # Only hard-coded identifiers are interpolated. Include tombstones.
            for row in db.execute(f"SELECT * FROM {table}"):
                scanned[table] += 1
                key = (row["owner_user_id"], kind, row["public_id"], row["revision"])
                snap = db.execute(
                    """SELECT payload_json FROM entity_revision_snapshots
                    WHERE owner_user_id=? AND entity_type=? AND entity_uuid=? AND revision=?""",
                    key,
                ).fetchone()
                if snap is None:
                    flag("missing_current_snapshot", table, row["id"])
                try:
                    values = _current(db, kind, row)
                    if snap and not _equal(values, _projection(kind, _object(snap[0]))):
                        flag("current_value_differs", table, row["id"])
                except BAD_DATA:
                    flag("unrepresentable_or_invalid_current_pair", table, row["id"])
            for group in db.execute(
                """SELECT min(id) FROM entity_revision_snapshots WHERE entity_type=?
                   GROUP BY owner_user_id,entity_uuid
                   HAVING min(revision)<>1 OR count(*)<>max(revision)""",
                (kind,),
            ):
                flag("revision_gap", "entity_revision_snapshots", group[0])
            for snap in db.execute(
                """SELECT * FROM entity_revision_snapshots WHERE entity_type=?""",
                (kind,),
            ):
                scanned["snapshots"] += 1
                raw = snap["payload_json"]

                def problem(code: str) -> None:
                    flag(code, "entity_revision_snapshots", snap["id"])

                if hashlib.sha256(raw.encode()).hexdigest() != snap["payload_hash"]:
                    problem("snapshot_digest")
                key = (
                    snap["owner_user_id"],
                    kind,
                    snap["entity_uuid"],
                    snap["revision"],
                )
                if (
                    db.execute(
                        f"SELECT 1 FROM {table} WHERE owner_user_id=? AND public_id=? AND revision>=?",
                        (key[0], key[2], key[3]),
                    ).fetchone()
                    is None
                ):
                    problem("missing_or_older_current_entity")
                try:
                    body = _object(raw)
                    _projection(kind, body)
                    if (body["deleted_at"] is not None) != (
                        snap["operation"] == "delete"
                    ):
                        problem("snapshot_tombstone")
                    if (body["public_id"], body["revision"]) != key[2:]:
                        problem("snapshot_identity")
                except BAD_DATA:
                    problem("invalid_historical_payload")
            # Scan each stream once. Snapshot lookups use its unique identity index.
            for event in db.execute(
                "SELECT * FROM sync_changes WHERE entity_type=?", (kind,)
            ):
                scanned["changes"] += 1
                source = db.execute(
                    """SELECT payload_json,operation,origin_device_id,origin_operation_id
                    FROM entity_revision_snapshots WHERE owner_user_id=? AND entity_type=? AND entity_uuid=? AND revision=?""",
                    (
                        event["recipient_user_id"],
                        kind,
                        event["entity_uuid"],
                        event["revision"],
                    ),
                ).fetchone()
                if (
                    source is None
                    or event["origin_user_id"] != event["recipient_user_id"]
                    or any(source[k] != event[k] for k in source.keys())
                ):
                    flag(
                        "change_snapshot_disagreement",
                        "sync_changes",
                        event["sequence"],
                    )
            invalid_receipts: set[int] = set()
            for op in db.execute(
                "SELECT * FROM sync_operations WHERE entity_type=? AND status='applied'",
                (kind,),
            ):
                scanned["applied_receipts"] += 1
                try:
                    if op["challenge_context_json"] is None:
                        scanned["receipts_without_original_request"] += 1
                    request = _check_sidecar(op)
                    result = _object(op["result_json"])
                    # Validate the entire envelope as replay would, but keep
                    # the uncoerced values for identity and decimal comparison.
                    # Reproduce the ordinary JSON decoding used on replay as
                    # well. It can turn an extreme exponent into infinity or
                    # leave an isolated surrogate that cannot be sent as UTF-8.
                    wire = json.loads(op["result_json"])
                    replay = receipt_model.model_validate(wire)
                    json.dumps(
                        replay.model_dump(mode="json"),
                        ensure_ascii=False,
                        allow_nan=False,
                    ).encode("utf-8")
                    if (
                        op["error_code"] is not None
                        or replay.error_code is not None
                        or replay.conflict_kind is not None
                        or replay.conflicting_fields
                        or replay.base_entity is not None
                        or replay.local_entity is not None
                    ):
                        raise ValueError("applied receipt contains rejection fields")
                    body = result["entity"]
                    if (
                        type(result["revision"]) is not int
                        or type(body["revision"]) is not int
                    ):
                        raise ValueError("invalid receipt revision")
                    snap = db.execute(
                        """SELECT payload_json,operation,origin_operation_id,origin_device_id FROM entity_revision_snapshots
                        WHERE owner_user_id=? AND entity_type=? AND entity_uuid=? AND revision=?""",
                        (op["user_id"], kind, op["entity_uuid"], result["revision"]),
                    ).fetchone()
                    device = db.execute(
                        "SELECT public_id FROM client_devices WHERE id=? AND user_id=?",
                        (op["device_id"], op["user_id"]),
                    ).fetchone()
                    if (
                        snap is None
                        or result["operation_id"] != op["operation_id"]
                        or result["status"] != "applied"
                        or result["entity_type"] != kind
                        or result["entity_uuid"] != op["entity_uuid"]
                        or op["action"] != snap["operation"]
                        or not _equal(body, _object(snap["payload_json"]))
                        or device is None
                    ):
                        raise ValueError("receipt mismatch")
                except BAD_DATA:
                    invalid_receipts.add(op["id"])
                    flag("receipt_snapshot_disagreement", "sync_operations", op["id"])
                    continue
                if request is None or request.action != "upsert":
                    continue
                if kind == "metric_observation":
                    if result["revision"] != 1 or request.base_revision not in (
                        None,
                        0,
                    ):
                        flag(
                            "original_payload_disagreement", "sync_operations", op["id"]
                        )
                        continue
                elif (
                    snap["origin_device_id"] != op["device_id"]
                    or snap["origin_operation_id"] != op["operation_id"]
                    or (request.base_revision or 0) != result["revision"] - 1
                ):
                    scanned["structural_merge_or_noop_not_replayed"] += 1
                    continue
                try:
                    _check_original_content(op, body, device["public_id"])
                    scanned["direct_original_payloads_matched"] += 1
                except BAD_DATA:
                    flag("original_payload_disagreement", "sync_operations", op["id"])
            for missing in db.execute(
                """SELECT s.id,count(c.sequence) FROM entity_revision_snapshots s
                LEFT JOIN sync_changes c ON c.recipient_user_id=s.owner_user_id AND c.entity_type=s.entity_type
                AND c.entity_uuid=s.entity_uuid AND c.revision=s.revision WHERE s.entity_type=?
                GROUP BY s.id HAVING count(c.sequence)<>1""",
                (kind,),
            ):
                if missing[1] == 0:
                    # Logical import intentionally resets the transport stream.
                    # An omitted row and accidental loss look identical in this
                    # database. Only independent restore evidence can distinguish them.
                    flag(
                        "missing_change_check_restore_boundary",
                        "entity_revision_snapshots",
                        missing[0],
                        review=True,
                    )
                else:
                    flag("change_cardinality", "entity_revision_snapshots", missing[0])
            # Extra no-op receipts may name this revision. Only the original
            # operation can prove that this particular snapshot was committed.
            for origin in db.execute(
                """SELECT s.id,s.revision,o.id receipt_id,o.result_json,d.public_id
                FROM entity_revision_snapshots s
                LEFT JOIN sync_operations o ON o.user_id=s.owner_user_id AND o.device_id=s.origin_device_id
                AND o.operation_id=s.origin_operation_id AND o.status='applied' AND o.entity_type=s.entity_type
                AND o.entity_uuid=s.entity_uuid AND o.action=s.operation
                LEFT JOIN client_devices d ON d.id=s.origin_device_id AND d.user_id=s.owner_user_id
                WHERE s.entity_type=?""",
                (kind,),
            ):
                if origin["receipt_id"] in invalid_receipts:
                    continue
                if origin["receipt_id"] is None:
                    flag(
                        "missing_origin_receipt",
                        "entity_revision_snapshots",
                        origin["id"],
                    )
                    continue
                try:
                    result = _object(origin["result_json"])
                    if (
                        type(result["revision"]) is not int
                        or result["revision"] != origin["revision"]
                    ):
                        raise ValueError("origin acknowledges a different revision")
                    if (
                        kind == "metric_observation"
                        and origin["revision"] == 1
                        and result["entity"]["source_device_id"] != origin["public_id"]
                    ):
                        raise ValueError("wrong observation source")
                except BAD_DATA:
                    flag(
                        "receipt_snapshot_disagreement",
                        "sync_operations",
                        origin["receipt_id"],
                    )
    return dict(
        scope="metric triage only",
        scanned=dict(scanned),
        issues=dict(issues),
        review_required=dict(review_required),
        examples=examples,
        examples_truncated=sum(issues.values()) + sum(review_required.values())
        > len(examples),
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("backup", type=Path)
    try:
        result = audit(parser.parse_args().backup)
    except (
        sqlite3.Error,
        OSError,
        ValueError,
        TypeError,
        AttributeError,
        OverflowError,
    ):
        print('{"error":"incomplete inspection"}')
        return 2
    print(json.dumps(result, sort_keys=True))
    return 1 if result["issues"] or result["review_required"] else 0


if __name__ == "__main__":
    raise SystemExit(main())

"""Protect new decisions from rounded legacy metric revisions.

Exact operation replay happens before this guard. A fresh merge, update or
delete can reuse an existing revision (including a tombstone) or carry its
values into a new revision. An ORM Numeric read alone cannot prove those values.
"""

from datetime import datetime
from decimal import Decimal, DecimalException
import hashlib
import json
from typing import Any

from sqlalchemy import Float, and_, select, type_coerce
from sqlalchemy.ext.asyncio import AsyncSession
from sqlmodel import col

from src.v2.errors import DomainError
from src.v2.models import (
    ActivityMetricLinkV2,
    EntityRevisionSnapshot,
    MetricObservation,
    TrackedMetric,
)
from src.v2.schemas import SyncOperationRequest, utc_iso
from src.v2.write_validation import valid_metric_number


_FIELDS = {
    "metric": ("target_value", "target_value_upper"),
    "activity_metric_link": ("coefficient",),
    "metric_observation": ("value",),
}


def _invalid() -> DomainError:
    return DomainError("METRIC_HISTORY_INVALID", "Metric revision needs reconciliation")


def _unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Duplicate snapshot member")
    return result


def _number(kind: str, value: Any) -> Decimal | None:
    if value is None and kind == "metric":
        return None
    if type(value) not in (int, Decimal, float):
        raise _invalid()
    number = Decimal(str(value))
    if not valid_metric_number(number):
        raise _invalid()
    return number


def snapshot_numbers(
    snapshot: EntityRevisionSnapshot, *, deleted_at: datetime | None
) -> tuple[Decimal | None, ...]:
    """Verify the indexed revision before ordinary JSON decoding can lose digits."""
    try:
        raw = snapshot.payload_json
        if (
            not isinstance(raw, str)
            or hashlib.sha256(raw.encode()).hexdigest() != snapshot.payload_hash
        ):
            raise _invalid()
        body = json.loads(raw, parse_float=Decimal, object_pairs_hook=_unique)
        if (
            body["public_id"] != snapshot.entity_uuid
            or type(body["revision"]) is not int
            or body["revision"] != snapshot.revision
            or body["deleted_at"]
            != (utc_iso(deleted_at) if deleted_at is not None else None)
            or snapshot.operation != ("delete" if deleted_at is not None else "upsert")
        ):
            raise _invalid()
        kind = snapshot.entity_type
        return tuple(_number(kind, body[key]) for key in _FIELDS[kind])
    except (KeyError, TypeError, ValueError, DecimalException, RecursionError) as exc:
        raise _invalid() from exc


async def require_current_metric_numbers(
    session: AsyncSession, owner: int, operation: SyncOperationRequest
) -> None:
    kind = operation.entity_type
    model: type[TrackedMetric | ActivityMetricLinkV2 | MetricObservation]
    if kind == "metric":
        model = TrackedMetric
    elif kind == "activity_metric_link":
        model = ActivityMetricLinkV2
    elif kind == "metric_observation":
        model = MetricObservation
    else:
        raise ValueError("Expected a metric revision")

    # Keep the stored binary64 untouched. type_coerce changes only SQLAlchemy's
    # reader, bypassing Numeric's six-place formatting without an SQL CAST.
    snapshot = EntityRevisionSnapshot
    row = (
        await session.execute(
            select(
                snapshot,
                col(model.deleted_at),
                *(type_coerce(getattr(model, key), Float) for key in _FIELDS[kind]),
            )
            .select_from(model)
            .outerjoin(
                snapshot,
                and_(
                    col(snapshot.owner_user_id) == col(model.owner_user_id),
                    col(snapshot.entity_type) == kind,
                    col(snapshot.entity_uuid) == col(model.public_id),
                    col(snapshot.revision) == col(model.revision),
                ),
            )
            .where(
                col(model.owner_user_id) == owner,
                col(model.public_id) == str(operation.entity_uuid),
            )
        )
    ).one_or_none()
    if row is None:
        return
    evidence, deleted_at, *stored = row
    if evidence is None or snapshot_numbers(evidence, deleted_at=deleted_at) != tuple(
        _number(kind, value) for value in stored
    ):
        raise _invalid()

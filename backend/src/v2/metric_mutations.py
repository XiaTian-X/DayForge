"""Metric configuration and immutable observation mutations for sync.

The caller supplies the authenticated owner, registered device and session.
Capability checks, merge preparation, savepoints and commits belong to the
sync orchestration layer; handlers write entities and history in its transaction.
"""

from __future__ import annotations

from typing import Any, Optional, cast

from pydantic import ValidationError
from sqlalchemy import update
from sqlalchemy.engine import CursorResult
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession
from sqlmodel import col, select

from src.v2.change_log import append_change
from src.v2.encoding import canonical_json
from src.v2.entity_snapshots import serialize_metric_snapshot, serialize_observation
from src.v2.metric_history import require_current_metric_numbers
from src.v2.write_validation import validate_new_payload
from src.v2.errors import DomainError
from src.v2.invariants import require_internal
from src.v2.models import ClientDevice, MetricObservation, TrackedMetric, utc_now
from src.v2.schemas import MetricObservationPayload, MetricPayload, SyncOperationRequest
from src.v2.next_sync_contract import NextMetricPayload
from src.v2.object_appearance import set_metric_appearance


async def get_metric(
    session: AsyncSession,
    owner_user_id: int,
    public_id: str,
    *,
    include_deleted: bool = True,
) -> Optional[TrackedMetric]:
    query = select(TrackedMetric).where(
        col(TrackedMetric.owner_user_id) == owner_user_id,
        col(TrackedMetric.public_id) == public_id,
    )
    if not include_deleted:
        query = query.where(col(TrackedMetric.deleted_at).is_(None))
    result = await session.execute(query)
    return result.scalar_one_or_none()


async def _require_available_name(
    session: AsyncSession, owner: int, identity: str, name: str
) -> None:
    # Archived metrics are still present on Android. The check and write share
    # the same SQLite transaction, including changes earlier in this batch.
    query = select(col(TrackedMetric.id)).where(
        col(TrackedMetric.owner_user_id) == owner,
        col(TrackedMetric.public_id) != identity,
        col(TrackedMetric.deleted_at).is_(None),
        col(TrackedMetric.name) == name,
    )
    if (await session.execute(query.limit(1))).scalar_one_or_none() is not None:
        raise DomainError("DUPLICATE_TITLE", "Metric name is already in use")


async def mutate_metric(
    session: AsyncSession,
    user_id: int,
    device: ClientDevice,
    operation: SyncOperationRequest,
    *,
    next_protocol: bool = False,
) -> tuple[int, dict[str, Any]]:
    existing = await get_metric(session, user_id, str(operation.entity_uuid))
    if operation.action == "delete":
        if existing is None:
            raise DomainError("ENTITY_NOT_FOUND", "Metric was not found")
        if existing.deleted_at is not None:
            return existing.revision, await serialize_metric_snapshot(
                session, existing, next_protocol=next_protocol
            )
        if operation.base_revision != existing.revision:
            entity = await serialize_metric_snapshot(
                session, existing, next_protocol=next_protocol
            )
            raise DomainError(
                "REVISION_CONFLICT",
                "Metric changed on another client",
                conflict=True,
                revision=existing.revision,
                entity=entity,
            )
        now = utc_now()
        result = await session.execute(
            update(TrackedMetric)
            .where(
                col(TrackedMetric.id) == existing.id,
                col(TrackedMetric.owner_user_id) == user_id,
                col(TrackedMetric.revision) == operation.base_revision,
                col(TrackedMetric.deleted_at).is_(None),
            )
            .values(
                revision=col(TrackedMetric.revision) + 1, updated_at=now, deleted_at=now
            )
        )
        # Single non-bulk UPDATE returns CursorResult, unlike generic execute.
        if cast(CursorResult, result).rowcount != 1:
            raise DomainError(
                "REVISION_CONFLICT", "Metric changed concurrently", conflict=True
            )
        await session.flush()
        existing = require_internal(
            await get_metric(session, user_id, str(operation.entity_uuid)),
            "updated TrackedMetric",
        )
        entity = await serialize_metric_snapshot(
            session, existing, next_protocol=next_protocol
        )
        await append_change(
            session,
            user_id=user_id,
            device_id=device.id,
            operation_id=str(operation.operation_id),
            entity_type="metric",
            entity_uuid=existing.public_id,
            operation="delete",
            revision=existing.revision,
            payload=entity,
        )
        return existing.revision, entity

    try:
        payload = (
            NextMetricPayload.model_validate(operation.payload)
            if next_protocol
            else MetricPayload.model_validate(operation.payload)
        )
    except ValidationError as exc:
        raise DomainError("INVALID_PAYLOAD", "Invalid operation payload") from exc
    validate_new_payload(payload)

    if existing is None:
        if operation.base_revision not in (None, 0):
            raise DomainError(
                "ENTITY_NOT_FOUND", "Cannot update a metric that does not exist"
            )
        await _require_available_name(
            session, user_id, str(operation.entity_uuid), payload.name
        )
        metric = TrackedMetric(
            public_id=str(operation.entity_uuid),
            owner_user_id=user_id,
            created_by_user_id=user_id,
            **payload.model_dump(exclude={"appearance"}),
        )
        session.add(metric)
        await session.flush()
    else:
        if existing.deleted_at is not None:
            raise DomainError(
                "ENTITY_DELETED",
                "Deleted metrics cannot be implicitly restored",
                conflict=True,
                revision=existing.revision,
                entity=await serialize_metric_snapshot(
                    session, existing, next_protocol=next_protocol
                ),
                conflict_kind="deleted_conflict",
            )
        if operation.base_revision != existing.revision:
            raise DomainError(
                "REVISION_CONFLICT",
                "Metric changed on another client",
                conflict=True,
                revision=existing.revision,
                entity=await serialize_metric_snapshot(
                    session, existing, next_protocol=next_protocol
                ),
            )
        now = utc_now()
        await _require_available_name(
            session, user_id, str(operation.entity_uuid), payload.name
        )
        values = payload.model_dump(exclude={"appearance"})
        values.update(revision=col(TrackedMetric.revision) + 1, updated_at=now)
        result = await session.execute(
            update(TrackedMetric)
            .where(
                col(TrackedMetric.id) == existing.id,
                col(TrackedMetric.owner_user_id) == user_id,
                col(TrackedMetric.revision) == operation.base_revision,
                col(TrackedMetric.deleted_at).is_(None),
            )
            .values(**values)
        )
        # Preserve affected-row conflict detection without introducing RETURNING.
        if cast(CursorResult, result).rowcount != 1:
            raise DomainError(
                "REVISION_CONFLICT", "Metric changed concurrently", conflict=True
            )
        await session.flush()
        metric = require_internal(
            await get_metric(session, user_id, str(operation.entity_uuid)),
            "updated TrackedMetric",
        )

    await session.refresh(metric)
    if (metric.target_value, metric.target_value_upper) != (
        payload.target_value,
        payload.target_value_upper,
    ):
        raise DomainError("INVALID_PAYLOAD", "Metric targets changed in storage")
    if isinstance(payload, NextMetricPayload):
        await set_metric_appearance(
            session,
            user_id,
            require_internal(metric.id, "TrackedMetric.id"),
            payload.appearance,
        )
    entity = await serialize_metric_snapshot(
        session, metric, next_protocol=next_protocol
    )
    await append_change(
        session,
        user_id=user_id,
        device_id=device.id,
        operation_id=str(operation.operation_id),
        entity_type="metric",
        entity_uuid=metric.public_id,
        operation="upsert",
        revision=metric.revision,
        payload=entity,
    )
    return metric.revision, entity


async def mutate_observation(
    session: AsyncSession,
    user_id: int,
    device: ClientDevice,
    operation: SyncOperationRequest,
) -> tuple[int, dict[str, Any]]:
    result = await session.execute(
        select(MetricObservation).where(
            col(MetricObservation.owner_user_id) == user_id,
            col(MetricObservation.public_id) == str(operation.entity_uuid),
        )
    )
    existing = result.scalar_one_or_none()
    if existing is not None:
        # Duplicate creates also publish the existing revision in a conflict.
        await require_current_metric_numbers(session, user_id, operation)
    if operation.action == "delete":
        if existing is None:
            raise DomainError("ENTITY_NOT_FOUND", "Metric observation was not found")
        if existing.deleted_at is not None:
            existing_metric = require_internal(
                await session.get(TrackedMetric, existing.metric_id), "TrackedMetric"
            )
            return existing.revision, serialize_observation(
                existing, existing_metric.public_id
            )
        if operation.base_revision != existing.revision:
            raise DomainError(
                "REVISION_CONFLICT",
                "Observation changed on another client",
                conflict=True,
                revision=existing.revision,
            )
        existing.revision += 1
        existing.updated_at = utc_now()
        existing.deleted_at = existing.updated_at
        existing_metric = require_internal(
            await session.get(TrackedMetric, existing.metric_id), "TrackedMetric"
        )
        entity = serialize_observation(existing, existing_metric.public_id)
        await append_change(
            session,
            user_id=user_id,
            device_id=device.id,
            operation_id=str(operation.operation_id),
            entity_type="metric_observation",
            entity_uuid=existing.public_id,
            operation="delete",
            revision=existing.revision,
            payload=entity,
        )
        return existing.revision, entity
    if existing is not None:
        existing_metric = require_internal(
            await session.get(TrackedMetric, existing.metric_id), "TrackedMetric"
        )
        raise DomainError(
            "ENTITY_ALREADY_EXISTS",
            "An observation with this UUID already exists",
            conflict=True,
            revision=existing.revision,
            entity=serialize_observation(existing, existing_metric.public_id),
        )
    if operation.base_revision not in (None, 0):
        raise DomainError(
            "INVALID_BASE_REVISION",
            "New observations must not have a positive base revision",
        )
    try:
        payload = MetricObservationPayload.model_validate(operation.payload)
    except ValidationError as exc:
        raise DomainError("INVALID_PAYLOAD", "Invalid operation payload") from exc
    validate_new_payload(payload)
    metric = await get_metric(
        session, user_id, str(payload.metric_uuid), include_deleted=False
    )
    if metric is None:
        raise DomainError("METRIC_NOT_FOUND", "Metric was not found")
    source_device_id = (
        str(payload.source_device_id) if payload.source_device_id else device.public_id
    )
    if source_device_id != device.public_id:
        raise DomainError(
            "SOURCE_DEVICE_MISMATCH", "A client may not impersonate another device"
        )
    observation = MetricObservation(
        public_id=str(operation.entity_uuid),
        owner_user_id=user_id,
        metric_id=require_internal(metric.id, "TrackedMetric.id"),
        value=payload.value,
        unit=payload.unit,
        occurred_at=payload.occurred_at,
        local_date=payload.local_date,
        timezone=payload.timezone,
        note=payload.note,
        source_type=payload.source_type,
        source_device_public_id=source_device_id,
        external_event_id=payload.external_event_id,
        recorded_by_user_id=user_id,
        payload_json=canonical_json(payload.metadata),
    )
    session.add(observation)
    try:
        await session.flush()
    except IntegrityError as exc:
        if payload.external_event_id:
            raise DomainError(
                "DUPLICATE_EXTERNAL_EVENT",
                "This source observation was already recorded",
            ) from exc
        raise DomainError(
            "CONSTRAINT_VIOLATION", "The observation violated a database constraint"
        ) from exc
    await session.refresh(observation)
    if observation.value != payload.value:
        raise DomainError("INVALID_PAYLOAD", "Observation changed in storage")
    entity = serialize_observation(observation, metric.public_id)
    await append_change(
        session,
        user_id=user_id,
        device_id=device.id,
        operation_id=str(operation.operation_id),
        entity_type="metric_observation",
        entity_uuid=observation.public_id,
        operation="upsert",
        revision=observation.revision,
        payload=entity,
    )
    return observation.revision, entity

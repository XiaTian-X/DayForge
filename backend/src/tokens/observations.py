"""One external event, one immutable observation and the ordinary v5 receipt."""

from uuid import UUID, uuid5

from fastapi import HTTPException
from pydantic import ValidationError
from sqlalchemy.ext.asyncio import AsyncSession

from src.time_utils import utc_now
from src.tokens.grants import authenticate_append
from src.tokens.schemas import ObservationAppend, ObservationReceipt
from src.v2.challenge_sync_contract import RoundSyncPushRequest
from src.v2.errors import DomainError
from src.v2.replica_context import ReplicaIdentity
from src.v2.service import process_push
from src.v2.schemas import MetricObservationPayload


async def append_observation(
    session: AsyncSession, headers: list[str], body: ObservationAppend
) -> ObservationReceipt:
    row, grant, user, metric = await authenticate_append(session, headers)
    # Device-scoped uniqueness matches the DB external ID key and survives
    # rotation of the credential. Different domains keep the UUIDs distinct.
    namespace = UUID(grant.device_id)
    op_id = uuid5(namespace, "dayforge.metric.operation.v1/" + body.external_event_id)
    entity_id = uuid5(
        namespace, "dayforge.metric.observation.v1/" + body.external_event_id
    )
    payload = dict(
        body.model_dump(),
        metric_uuid=grant.metric_uuid,
        source_type=grant.source_type,
        source_device_id=grant.device_id,
    )
    try:
        expected = MetricObservationPayload.model_validate(payload)
    except (ValidationError, OverflowError) as exc:
        raise HTTPException(422, detail={"code": "INVALID_PAYLOAD"}) from exc
    request = RoundSyncPushRequest.model_validate(
        {
            "device_id": grant.device_id,
            "challenge_contract": 1,
            "operations": [
                dict(
                    operation_id=op_id,
                    entity_uuid=entity_id,
                    entity_type="metric_observation",
                    action="upsert",
                    base_revision=None,
                    payload=payload,
                )
            ],
            "contexts": [dict(source_uuid=str(op_id), head=None)],
        }
    )
    try:
        result = (
            await process_push(
                user,
                request,
                session,
                next_protocol=True,
                replica=ReplicaIdentity(grant.instance, grant.epoch),
            )
        ).results[0]
    except DomainError as exc:
        raise HTTPException(409, detail={"code": exc.code}) from exc
    if result.status not in ("applied", "already_applied"):
        # Never return existing entity values or other operations' history.
        status = 422 if result.error_code == "INVALID_PAYLOAD" else 409
        raise HTTPException(
            status, detail={"code": result.error_code or "OBSERVATION_REJECTED"}
        )
    # Reject by rolling back the WHOLE request. Exact replay of an earlier
    # unit still acknowledges the original immutable event after a unit edit.
    if result.status == "applied" and body.unit != metric.unit:
        raise HTTPException(422, detail={"code": "METRIC_UNIT_MISMATCH"})
    entity = result.entity
    if (
        result.operation_id != op_id
        or result.entity_type != "metric_observation"
        or result.entity_uuid != entity_id
        or result.revision != 1
        or not isinstance(entity, dict)
        or entity.get("public_id") != str(entity_id)
        or entity.get("revision") != 1
        or "deleted_at" not in entity
        or entity["deleted_at"] is not None
    ):
        raise HTTPException(409, detail={"code": "INVALID_OBSERVATION_RECEIPT"})
    try:
        accepted = MetricObservationPayload.model_validate(
            {name: entity[name] for name in MetricObservationPayload.model_fields}
        )
    except (KeyError, ValidationError, OverflowError) as exc:
        raise HTTPException(
            409, detail={"code": "INVALID_OBSERVATION_RECEIPT"}
        ) from exc
    if accepted != expected:
        raise HTTPException(409, detail={"code": "INVALID_OBSERVATION_RECEIPT"})
    # All effects, including the use stamp, share get_session's real commit.
    # A competing SQLite write invalidates the earlier read snapshot.
    row.last_used_at = utc_now()
    await session.flush()
    final, checked, _, _ = await authenticate_append(session, headers)
    if final.id != row.id or checked != grant:
        raise HTTPException(401, detail={"code": "TOKEN_INVALID"})
    return ObservationReceipt(
        status=result.status, operation_id=op_id, entity_uuid=entity_id
    )

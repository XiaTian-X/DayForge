"""Owner-only choices for issuing a grant. Issuance revalidates both targets."""

from fastapi import APIRouter, Depends
from pydantic import BaseModel
from sqlalchemy.ext.asyncio import AsyncSession
from sqlmodel import col, select

from src.auth.http_privacy import AccountRoute
from src.auth.dependencies import get_current_user
from src.auth.models import User
from src.database import get_session
from src.v2.models import ClientDevice, ServerInstance, TrackedMetric
from src.v2.invariants import require_internal

router = APIRouter(
    route_class=AccountRoute, prefix="/auth/tokens", tags=["User Tokens"]
)


class SourceChoice(BaseModel):
    device_id: str
    name: str
    source_type: str


class MetricChoice(BaseModel):
    metric_uuid: str
    name: str
    unit: str


class GrantChoices(BaseModel):
    devices: list[SourceChoice]
    metrics: list[MetricChoice]


@router.get("/targets")
async def list_targets(
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_session, scope="function"),
) -> GrantChoices:
    identity = await session.get(ServerInstance, 1)
    if identity is None or identity.protocol_version != 5:
        return GrantChoices(devices=[], metrics=[])
    owner = require_internal(user.id, "User.id")
    devices = await session.execute(
        select(ClientDevice)
        .where(
            ClientDevice.user_id == owner,
            col(ClientDevice.revoked_at).is_(None),
            ClientDevice.registered_protocol_version == 5,
            col(ClientDevice.device_class).in_(("hardware", "automation")),
        )
        .order_by(col(ClientDevice.public_id))
    )
    metrics = await session.execute(
        select(TrackedMetric)
        .where(
            TrackedMetric.owner_user_id == owner,
            col(TrackedMetric.deleted_at).is_(None),
            TrackedMetric.status == "active",
        )
        .order_by(col(TrackedMetric.name), col(TrackedMetric.public_id))
    )
    return GrantChoices(
        devices=[
            SourceChoice(
                device_id=d.public_id,
                name=d.display_name or d.device_class,
                source_type="smart_device"
                if d.device_class == "hardware"
                else "automation",
            )
            for d in devices.scalars()
        ],
        metrics=[
            MetricChoice(metric_uuid=m.public_id, name=m.name, unit=m.unit)
            for m in metrics.scalars()
        ],
    )

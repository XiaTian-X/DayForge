"""Service-instance identity used to validate local/proxy endpoint failover."""

from fastapi import HTTPException
from sqlalchemy.ext.asyncio import AsyncSession

from src.v2.models import ServerInstance, utc_now
from src.v2.schemas import ServerIdentityResponse


CAPABILITIES = [
    "sync_v2",
    "timer_commands",
    "timer_takeover",
    "duration_day_allocations",
    "iana_timezones",
    "device_capabilities",
    "household_admin",
]


async def server_identity_response(session: AsyncSession) -> ServerIdentityResponse:
    # Only migrations initialize identity. A missing row may mean corruption.
    # Recreating it here would silently replace the replica and default to v4.
    identity = await session.get(ServerInstance, 1)
    if identity is None:
        raise HTTPException(status_code=503, detail="SERVER_IDENTITY_UNAVAILABLE")
    return ServerIdentityResponse.model_validate(
        {
            "server_instance_id": identity.instance_uuid,
            "sync_epoch": identity.sync_epoch,
            "protocol_version": identity.protocol_version,
            "capabilities": (
                [*CAPABILITIES, "appearance_default_pack_v1"]
                if identity.protocol_version == 5
                else CAPABILITIES
            ),
            "server_time": utc_now(),
        }
    )


__all__ = ["CAPABILITIES", "server_identity_response"]

"""Service-instance identity used to validate local/proxy endpoint failover."""

from fastapi import HTTPException
from sqlalchemy.ext.asyncio import AsyncSession

from src.storage.first_release import ReleaseIdentity
from src.storage.release_marker import CAPABILITY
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


async def server_identity_response(
    session: AsyncSession, release: ReleaseIdentity | None = None
) -> ServerIdentityResponse:
    # Only migrations initialize identity. A missing row may mean corruption.
    # A missing identity cannot be recreated from a public discovery request.
    identity = await session.get(ServerInstance, 1)
    if identity is None:
        raise HTTPException(status_code=503, detail="SERVER_IDENTITY_UNAVAILABLE")
    if release is not None and (
        identity.instance_uuid,
        identity.sync_epoch,
        identity.protocol_version,
    ) != (release.server_instance_id, release.sync_epoch, release.protocol_version):
        raise HTTPException(status_code=503, detail="SERVER_IDENTITY_UNAVAILABLE")
    return ServerIdentityResponse.model_validate(
        {
            "server_instance_id": identity.instance_uuid,
            "sync_epoch": identity.sync_epoch,
            "protocol_version": identity.protocol_version,
            "capabilities": (
                [
                    *CAPABILITIES,
                    "appearance_default_pack_v1",
                    *([CAPABILITY] if release is not None else []),
                ]
                if identity.protocol_version == 5
                else CAPABILITIES
            ),
            "server_time": utc_now(),
        }
    )


__all__ = ["CAPABILITIES", "server_identity_response"]

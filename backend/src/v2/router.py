"""HTTP endpoints for device management and the v2 sync protocol."""

from uuid import UUID


from fastapi import APIRouter, Depends, HTTPException, Request, status
from pydantic import ValidationError
from sqlalchemy.ext.asyncio import AsyncSession
from sqlmodel import col, select

from src.auth.dependencies import get_current_user
from src.auth.models import User
from src.database import get_session
from src.v2.models import ClientDevice
from src.v2.schemas import (
    DeviceRegisterRequest,
    DeviceEditingUpdate,
    DeviceResponse,
    ServerIdentityResponse,
    TimerHeartbeatRequest,
    TimerHeartbeatResponse,
)
from src.v2.write_validation import require_unambiguous_json
from src.v2.errors import DomainError
from src.v2.invariants import require_internal
from src.v2.device_service import (
    make_primary,
    register_device,
    revoke,
    set_structural_editing,
    to_device_response,
)
from src.v2.system_service import server_identity_response
from src.v2.protocol_admission import require_sync_protocol
from src.v2.replica_context import (
    EPOCH_HEADER,
    INSTANCE_HEADER,
    PROTOCOL_HEADER,
    ReplicaIdentity,
)
from src.v2.timer_service import (
    heartbeat_timer,
)


router = APIRouter(prefix="/api/v2", tags=["v2-sync"])


def _next_contract(request_model: str | None, response_model: str | None) -> dict:
    """Document guarded alternatives without a permissive response-model union."""
    return {
        "parameters": [
            {
                "in": "header",
                "name": name,
                "required": True,
                "schema": {
                    "type": "string",
                    **(
                        {"enum": ["5"]}
                        if name == PROTOCOL_HEADER
                        else {"format": "uuid"}
                    ),
                },
            }
            for name in (PROTOCOL_HEADER, INSTANCE_HEADER, EPOCH_HEADER)
        ],
        "x-dayforge-protocol-5": {
            "contract": "contracts/next/openapi.json",
            "request_model": request_model,
            "response_model": response_model,
            "required_headers": [PROTOCOL_HEADER, INSTANCE_HEADER, EPOCH_HEADER],
            "requires_actual_server_version": 5,
        },
    }


async def _request_replica(
    http: Request, user: User, session: AsyncSession, device_id: str | None
) -> ReplicaIdentity:
    return await require_sync_protocol(
        session,
        user,
        device_id,
        tuple(http.headers.getlist(PROTOCOL_HEADER)),
        tuple(http.headers.getlist(INSTANCE_HEADER)),
        tuple(http.headers.getlist(EPOCH_HEADER)),
    )


def _http_error(error: DomainError) -> HTTPException:
    code_to_status = {
        "DEVICE_NOT_FOUND": status.HTTP_404_NOT_FOUND,
        "DEVICE_REVOKED": status.HTTP_403_FORBIDDEN,
        "INVALID_CURSOR": status.HTTP_400_BAD_REQUEST,
        "OPERATION_IN_PROGRESS": status.HTTP_409_CONFLICT,
        "CLIENT_UPGRADE_REQUIRED": status.HTTP_426_UPGRADE_REQUIRED,
    }
    return HTTPException(
        status_code=code_to_status.get(
            error.code,
            status.HTTP_409_CONFLICT if error.conflict else status.HTTP_400_BAD_REQUEST,
        ),
        detail={"code": error.code, "message": error.message},
    )


@router.get("/system/identity", response_model=ServerIdentityResponse)
async def get_server_identity(
    http: Request,
    session: AsyncSession = Depends(get_session, scope="function"),
) -> ServerIdentityResponse:
    """Return the non-secret identity used to verify local/proxy failover."""
    return await server_identity_response(
        session, getattr(http.app.state, "release_identity", None)
    )


@router.post(
    "/devices/register",
    response_model=DeviceResponse,
    openapi_extra={
        **_next_contract("DeviceRegisterRequest", "DeviceResponse"),
        "requestBody": {
            "required": True,
            "content": {
                "application/json": {
                    "schema": DeviceRegisterRequest.model_json_schema()
                }
            },
        },
    },
)
async def register_client_device(
    http: Request,
    current_user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_session, scope="function"),
) -> DeviceResponse:
    try:
        await _request_replica(http, current_user, session, None)
        content_types = http.headers.getlist("content-type")
        media = (
            content_types[0].split(";", 1)[0].strip().lower()
            if len(content_types) == 1
            else ""
        )
        if media != "application/json" and not (
            media.startswith("application/") and media.endswith("+json")
        ):
            raise HTTPException(422, detail={"code": "INVALID_SYNC_INPUT"})
        raw = await http.body()
        require_unambiguous_json(raw)
        try:
            request = DeviceRegisterRequest.model_validate_json(raw)
        except ValidationError as error:
            raise HTTPException(422, detail={"code": "INVALID_SYNC_INPUT"}) from error
        return await register_device(current_user, request, session)
    except DomainError as error:
        raise _http_error(error) from error


@router.get("/devices", response_model=list[DeviceResponse])
async def list_client_devices(
    current_user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_session, scope="function"),
) -> list[DeviceResponse]:
    result = await session.execute(
        select(ClientDevice)
        .where(
            col(ClientDevice.user_id) == current_user.id,
            col(ClientDevice.revoked_at).is_(None),
        )
        .order_by(col(ClientDevice.last_seen_at).desc())
    )
    return [
        await to_device_response(session, device) for device in result.scalars().all()
    ]


async def _require_management_replica(
    http: Request, user: User, session: AsyncSession
) -> None:
    try:
        await _request_replica(http, user, session, None)
    except DomainError as error:
        raise _http_error(error) from error


async def _owned_active_device(
    session: AsyncSession,
    user_id: int,
    device_id: UUID,
) -> ClientDevice:
    result = await session.execute(
        select(ClientDevice).where(
            col(ClientDevice.user_id) == user_id,
            col(ClientDevice.public_id) == str(device_id),
            col(ClientDevice.revoked_at).is_(None),
        )
    )
    device = result.scalar_one_or_none()
    if device is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail={"code": "DEVICE_NOT_FOUND", "message": "Device was not found"},
        )
    return device


@router.post(
    "/devices/{device_id}/make-primary",
    response_model=DeviceResponse,
    openapi_extra=_next_contract(None, "DeviceResponse"),
)
async def make_device_primary(
    device_id: UUID,
    http: Request,
    current_user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_session, scope="function"),
) -> DeviceResponse:
    # The managed device can be an older registration, including one the
    # owner needs to revoke. Validate the server generation, not its capability.
    await _require_management_replica(http, current_user, session)
    device = await _owned_active_device(
        session, require_internal(current_user.id, "User.id"), device_id
    )
    try:
        await make_primary(session, device)
    except ValueError as error:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST, detail=str(error)
        ) from error
    return await to_device_response(session, device)


@router.patch(
    "/devices/{device_id}/editing",
    response_model=DeviceResponse,
    openapi_extra=_next_contract("DeviceEditingUpdate", "DeviceResponse"),
)
async def update_device_editing(
    device_id: UUID,
    http: Request,
    request: DeviceEditingUpdate,
    current_user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_session, scope="function"),
) -> DeviceResponse:
    require_unambiguous_json(await http.body())
    # The managed device can be an older registration, including one the
    # owner needs to revoke. Validate the server generation, not its capability.
    await _require_management_replica(http, current_user, session)
    device = await _owned_active_device(
        session, require_internal(current_user.id, "User.id"), device_id
    )
    try:
        await set_structural_editing(session, device, request.structural_edit_enabled)
    except ValueError as error:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST, detail=str(error)
        ) from error
    return await to_device_response(session, device)


@router.delete(
    "/devices/{device_id}",
    status_code=status.HTTP_204_NO_CONTENT,
    openapi_extra=_next_contract(None, None),
)
async def revoke_client_device(
    device_id: UUID,
    http: Request,
    current_user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_session, scope="function"),
) -> None:
    # The managed device can be an older registration, including one the
    # owner needs to revoke. Validate the server generation, not its capability.
    await _require_management_replica(http, current_user, session)
    device = await _owned_active_device(
        session, require_internal(current_user.id, "User.id"), device_id
    )
    await revoke(session, device)


@router.post(
    "/timers/{session_id}/heartbeat",
    response_model=TimerHeartbeatResponse,
    openapi_extra=_next_contract("TimerHeartbeatRequest", "TimerHeartbeatResponse"),
)
async def submit_timer_heartbeat(
    session_id: UUID,
    request: TimerHeartbeatRequest,
    http: Request,
    current_user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_session, scope="function"),
) -> TimerHeartbeatResponse:
    require_unambiguous_json(await http.body())
    try:
        await _request_replica(http, current_user, session, str(request.device_id))
        return await heartbeat_timer(
            current_user,
            str(request.device_id),
            str(session_id),
            request.control_generation,
            session,
        )
    except DomainError as error:
        raise _http_error(error) from error


__all__ = ["router"]

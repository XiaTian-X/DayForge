"""Interactive grant management and the sole programmatic write endpoint."""

from fastapi import (
    APIRouter,
    Depends,
    HTTPException,
    Request,
    Response,
    Security,
    status,
)
from fastapi.security import APIKeyHeader
from sqlalchemy.ext.asyncio import AsyncSession

from src.auth.http_privacy import AccountRoute
from src.auth.models import User
from src.auth.dependencies import get_current_user
from src.database import get_session
from src.tokens.grants import describe, revoke, revocation_precondition, issue
from src.tokens.observations import append_observation
from src.tokens.schemas import (
    TokenCreate,
    TokenListResponse,
    TokenResponse,
    ObservationAppend,
    ObservationReceipt,
)
from src.v2.invariants import require_internal
from src.v2.write_validation import require_unambiguous_json

router = APIRouter(
    route_class=AccountRoute, prefix="/auth/tokens", tags=["User Tokens"]
)


@router.post(
    "/grants", response_model=TokenResponse, status_code=status.HTTP_201_CREATED
)
async def create_token(
    token_data: TokenCreate,
    request: Request,
    response: Response,
    current_user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_session, scope="function"),
) -> TokenResponse:
    require_unambiguous_json(await request.body())
    response.headers["Cache-Control"] = "private, no-store"
    return await issue(session, current_user, token_data)


@router.post(
    "/observations",
    dependencies=[
        Security(
            APIKeyHeader(
                name="Authorization",
                scheme_name="ObservationToken",
                description="Token followed by the restricted append credential",
                auto_error=False,
            )
        )
    ],
)
async def append(
    body: ObservationAppend,
    request: Request,
    session: AsyncSession = Depends(get_session, scope="function"),
) -> ObservationReceipt:
    require_unambiguous_json(await request.body())
    if request.query_params:
        raise HTTPException(422, detail={"code": "INVALID_SYNC_INPUT"})
    return await append_observation(
        session, request.headers.getlist("authorization"), body
    )


@router.get("", response_model=list[TokenListResponse])
async def list_tokens(
    current_user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_session, scope="function"),
):
    return await describe(session, require_internal(current_user.id, "User.id"))


@router.delete("/grants/{token_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_token(
    token_id: int,
    current_user: User = Depends(get_current_user),
    expected: str = Depends(revocation_precondition),
    session: AsyncSession = Depends(get_session, scope="function"),
):
    await revoke(
        session, require_internal(current_user.id, "User.id"), token_id, expected
    )

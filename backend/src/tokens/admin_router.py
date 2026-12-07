"""Admin token management router."""

from uuid import UUID

from fastapi import APIRouter, Depends, HTTPException, status
from sqlalchemy.ext.asyncio import AsyncSession

from src.auth.http_privacy import AccountRoute
from src.admin.dependencies import get_admin_user, find_user_by_uuid
from src.auth.models import User
from src.database import get_session
from src.v2.invariants import require_internal
from src.tokens.schemas import TokenListResponse
from src.tokens.grants import describe, revoke, revocation_precondition

router = APIRouter(
    route_class=AccountRoute,
    prefix="/admin/users/{user_uuid}/grants",
    tags=["Admin Tokens"],
)


@router.get("", response_model=list[TokenListResponse])
async def list_user_tokens(
    user_uuid: UUID,
    admin: User = Depends(get_admin_user),
    session: AsyncSession = Depends(get_session, scope="function"),
):
    """List all API tokens for a specific user. Requires admin role."""
    owner = await find_user_by_uuid(session, user_uuid)
    if owner is None:
        return []
    return await describe(session, require_internal(owner.id, "User.id"))


@router.delete("/{token_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_user_token(
    user_uuid: UUID,
    token_id: int,
    admin: User = Depends(get_admin_user),
    expected: str = Depends(revocation_precondition),
    session: AsyncSession = Depends(get_session, scope="function"),
):
    """Delete an API token for a specific user. Requires admin role."""
    owner = await find_user_by_uuid(session, user_uuid)
    if owner is None:
        raise HTTPException(404, detail="Token not found")
    await revoke(session, require_internal(owner.id, "User.id"), token_id, expected)

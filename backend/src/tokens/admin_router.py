"""Admin token management router."""

from typing import List

from fastapi import APIRouter, Depends, status
from sqlalchemy.ext.asyncio import AsyncSession

from src.auth.http_privacy import AccountRoute
from src.admin.dependencies import get_admin_user
from src.auth.models import User
from src.database import get_session
from src.tokens.schemas import TokenListResponse
from src.tokens.grants import describe, revoke, revocation_precondition

router = APIRouter(
    route_class=AccountRoute,
    prefix="/admin/users/{user_id}/tokens",
    tags=["Admin Tokens"],
)


@router.get("", response_model=List[TokenListResponse])
async def list_user_tokens(
    user_id: int,
    admin: User = Depends(get_admin_user),
    session: AsyncSession = Depends(get_session, scope="function"),
):
    """List all API tokens for a specific user. Requires admin role."""
    return await describe(session, user_id)


@router.delete("/grants/{token_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_user_token(
    user_id: int,
    token_id: int,
    admin: User = Depends(get_admin_user),
    expected: str = Depends(revocation_precondition),
    session: AsyncSession = Depends(get_session, scope="function"),
):
    """Delete an API token for a specific user. Requires admin role."""
    await revoke(session, user_id, token_id, expected)

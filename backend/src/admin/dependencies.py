"""Admin dependencies for protected admin routes."""

from uuid import UUID

from sqlalchemy.ext.asyncio import AsyncSession
from sqlmodel import select
from fastapi import Depends, HTTPException, status

from src.auth.dependencies import get_current_user
from src.auth.models import User


async def get_admin_user(
    current_user: User = Depends(get_current_user),
) -> User:
    """Get current user and verify admin role.

    Use as dependency in admin routes:
    ```
    @router.get("/admin/users")
    async def list_users(
        admin: User = Depends(get_admin_user)
    ):
        # admin is verified as an admin user
    ```
    """
    if not current_user.is_admin:
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Admin access required",
        )
    return current_user


async def find_user_by_uuid(session: AsyncSession, user_uuid: UUID) -> User | None:
    result = await session.execute(select(User).where(User.public_id == str(user_uuid)))
    return result.scalar_one_or_none()


async def managed_user(session: AsyncSession, user_uuid: UUID) -> User:
    user = await find_user_by_uuid(session, user_uuid)
    if user is None:
        raise HTTPException(status_code=404, detail="User not found")
    return user

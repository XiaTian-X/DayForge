"""Authentication endpoints for administrator-managed local accounts."""

from fastapi import APIRouter, Depends, HTTPException, status
from typing import cast
from sqlalchemy.engine import CursorResult
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy import update
from sqlmodel import col, select

from src.auth.dependencies import get_current_user
from src.auth.models import User
from src.auth.http_privacy import AccountRoute, check_account_input
from src.auth.schemas import Token, TokenRefresh, UserLogin, UserResponse
from src.auth.service import (
    create_access_token,
    create_refresh_token,
    get_password_hash,
    password_hash_needs_upgrade,
    verify_password,
    verify_token,
    account_token_claims,
    resolve_token_account,
)
from src.database import get_session

router = APIRouter(
    route_class=AccountRoute,
    dependencies=[Depends(check_account_input)],
    prefix="/auth",
    tags=["Authentication"],
)


async def _token_response(user: User, session: AsyncSession) -> Token:
    claims = await account_token_claims(user, session)
    # Stored UUIDs are strings; validate at the response boundary as before.
    return Token.model_validate(
        {
            "access_token": create_access_token(claims),
            "refresh_token": create_refresh_token(claims),
            "user_id": user.public_id,
            "username": user.username,
            "is_admin": user.is_admin,
        }
    )


@router.post("/login", response_model=Token)
async def login(
    credentials: UserLogin,
    session: AsyncSession = Depends(get_session, scope="function"),
):
    """Log in to an account created by the local server administrator."""
    result = await session.execute(
        select(User).where(User.username == credentials.username)
    )
    user = result.scalar()

    if not user or not verify_password(credentials.password, user.password_hash):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Incorrect credentials",
        )
    if not user.is_active or user.status != "active":
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Account disabled",
        )
    if password_hash_needs_upgrade(user.password_hash):
        # Do not overwrite a password reset that won the race after the read.
        upgrade_result = await session.execute(
            update(User)
            .where(
                col(User.id) == user.id,
                col(User.password_hash) == user.password_hash,
                col(User.auth_version) == user.auth_version,
                col(User.is_active).is_(True),
                col(User.status) == "active",
            )
            .values(password_hash=get_password_hash(credentials.password))
            .execution_options(synchronize_session=False)
        )
        # Single UPDATE (not bulk/RETURNING) returns CursorResult; the async
        # execute annotation is the wider Result. Keep the same rowcount guard.
        if cast(CursorResult, upgrade_result).rowcount != 1:
            raise HTTPException(status_code=401, detail="Incorrect credentials")
    return await _token_response(user, session)


@router.post("/refresh", response_model=Token)
async def refresh_token(
    token_data: TokenRefresh,
    session: AsyncSession = Depends(get_session, scope="function"),
):
    """Issue a new pair for a valid refresh token. The old token is reusable until expiry or revocation."""
    payload = verify_token(token_data.refresh_token)
    if not payload or payload.get("type") != "refresh":
        raise HTTPException(status_code=401, detail="Invalid refresh token")

    user = await resolve_token_account(payload, session)
    if user is None:
        raise HTTPException(status_code=401, detail="Invalid refresh token")

    return await _token_response(user, session)


@router.get("/users/me", response_model=UserResponse)
async def get_current_user_info(current_user: User = Depends(get_current_user)):
    """Return the authenticated account."""
    return current_user

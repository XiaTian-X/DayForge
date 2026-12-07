"""Only interactive access JWTs grant account-wide authority."""

from fastapi import Depends, HTTPException, Request, status
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from sqlalchemy.ext.asyncio import AsyncSession

from src.database import get_session
from src.auth.models import User
from src.auth.service import resolve_token_account, verify_token

access_bearer = HTTPBearer(
    scheme_name="BearerAuth", bearerFormat="JWT", auto_error=False
)


async def get_current_user(
    request: Request,
    _credential: HTTPAuthorizationCredentials | None = Depends(access_bearer),
    session: AsyncSession = Depends(get_session, scope="function"),
) -> User:
    # Enforce the exact raw header, including duplicates, after declaring the wire scheme.
    headers = request.headers.getlist("authorization")
    return await authenticate_header(headers[0] if len(headers) == 1 else None, session)


async def authenticate_header(auth_header: str | None, session: AsyncSession) -> User:
    """Recheck the access credential in the caller's transaction, including after file I/O."""
    denied = HTTPException(
        status_code=status.HTTP_401_UNAUTHORIZED,
        detail="Could not validate credentials",
        headers={"WWW-Authenticate": "Bearer"},
    )
    if not auth_header or not auth_header.startswith("Bearer "):
        raise denied
    payload = verify_token(auth_header.removeprefix("Bearer "))
    if payload is None or payload.get("type") != "access":
        raise denied
    user = await resolve_token_account(payload, session)
    if user is None:
        raise denied
    return user

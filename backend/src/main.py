"""FastAPI application entry point."""

from contextlib import asynccontextmanager
from fastapi import Depends, FastAPI
from fastapi.middleware.cors import CORSMiddleware
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from sqlmodel import select
from sqlalchemy import text

from src.auth.router import router as auth_router
from src.auth.http_privacy import AccountResponsePrivacy, validation_failure
from src.admin.router import router as admin_router
from src.tokens.router import router as tokens_router
from src.tokens.targets import router as targets_router
from src.tokens.admin_router import router as admin_tokens_router
from src.v2.router import router as v2_router
from src.v2.challenge_router import router as challenge_router
from src.v2.asset_router import router as appearance_router, AppearanceNoRedirect
from src.v2.asset_lifecycle import AppearanceLifecycle
from src.v2 import asset_models as asset_models  # Register the full database model.
from src.v2 import object_appearance_models as object_appearance_models
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker
from src.database import dispose_engine, get_engine, get_session
from src.auth.models import User
from src.auth.service import get_password_hash
from src.config import get_settings
from src.storage.database_adapter import DatabaseBusyError


async def _create_admin_if_missing():
    """Create an admin only when explicit bootstrap credentials are configured."""
    settings = get_settings()
    if not settings.ADMIN_USERNAME or not settings.ADMIN_PASSWORD:
        return
    engine = get_engine()
    async with async_sessionmaker(
        bind=engine, class_=AsyncSession, expire_on_commit=False
    )() as session:
        result = await session.execute(select(User).where(User.is_admin == True))
        if result.scalars().first() is not None:
            return

        admin = User(
            username=settings.ADMIN_USERNAME,
            password_hash=get_password_hash(settings.ADMIN_PASSWORD),
            is_admin=True,
        )
        session.add(admin)
        await session.commit()


@asynccontextmanager
async def lifespan(app: FastAPI):
    """Lifespan context manager for startup/shutdown events."""
    # The schema is migrated explicitly before the application starts.
    appearance = None
    try:
        await _create_admin_if_missing()

        def appearance_session() -> AsyncSession:
            # Preserve lazy engine creation and retryable disposal. Resource
            # ownership alone must not create a previously unused database.
            return async_sessionmaker(get_engine(), expire_on_commit=False)()

        appearance = AppearanceLifecycle(
            appearance_session,
            get_settings().ASSET_ROOT,
        )
        app.state.appearance = appearance
        yield
    finally:
        try:
            if appearance is not None:
                await appearance.aclose()
        finally:
            await dispose_engine()


app = FastAPI(
    title="DayForge API",
    description="Backend API for DayForge application",
    version="0.1.0",
    lifespan=lifespan,
)


@app.exception_handler(DatabaseBusyError)
async def database_busy_handler(_request, _error: DatabaseBusyError):
    return JSONResponse(
        status_code=503,
        headers={"Retry-After": "1"},
        content={
            "detail": {
                "code": "DATABASE_BUSY",
                "message": "Database is temporarily busy; retry the original request",
            }
        },
    )


# CORS middleware
settings = get_settings()
app.add_middleware(
    CORSMiddleware,
    allow_origins=settings.CORS_ORIGINS,
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

# Account and grant routes use /api/v1. Business routers own their /api/v2
# paths. Replica protocol selection is independent of these URL namespaces.
app.include_router(auth_router, prefix="/api/v1")
app.include_router(admin_router, prefix="/api/v1")
app.include_router(targets_router, prefix="/api/v1")
app.include_router(tokens_router, prefix="/api/v1")
app.include_router(admin_tokens_router, prefix="/api/v1")
app.include_router(v2_router)
app.include_router(challenge_router)
app.include_router(appearance_router)
app.add_middleware(AppearanceNoRedirect)
app.add_middleware(AccountResponsePrivacy)
app.add_exception_handler(RequestValidationError, validation_failure)


@app.get("/health")
async def health_check(session: AsyncSession = Depends(get_session, scope="function")):
    """Report ready only when the SQLite database is reachable."""
    await session.execute(text("SELECT 1"))
    return {"status": "ok"}


@app.get("/")
async def root():
    """Root endpoint."""
    return {"message": "DayForge API", "status": "running"}

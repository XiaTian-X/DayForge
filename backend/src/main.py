"""FastAPI application entry point."""

import asyncio
from contextlib import ExitStack, asynccontextmanager
from fastapi import Depends, FastAPI
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse
from sqlalchemy import text

from src.auth.router import router as auth_router
from src.auth.http_privacy import ApiResponsePrivacy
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
from src.database import (
    DATABASE_ADAPTER,
    dispose_engine,
    get_engine,
    get_session,
    set_runtime_release,
)
from src.storage.first_release import (
    ReleaseIdentity,
    runtime_database_path,
    verify_startup,
)
from src.storage.release_marker import instance_lease
from src.storage.database_lease import database_lease
from src.storage.errors import StorageValidationError
from src.config import get_settings
from src.storage.database_adapter import DatabaseBusyError


async def _verify_runtime_storage(ownership: ExitStack) -> ReleaseIdentity:
    settings = get_settings()
    if (
        settings.ASSET_ROOT is None
        or settings.DAYFORGE_EXPECTED_INSTANCE_ID is None
        or settings.DAYFORGE_EXPECTED_SYNC_EPOCH is None
    ):
        raise StorageValidationError(
            "first release requires an expected instance, epoch and material root"
        )
    target = runtime_database_path(DATABASE_ADAPTER.async_url)
    ownership.enter_context(database_lease(target))
    ownership.enter_context(instance_lease(settings.ASSET_ROOT))
    identity = await asyncio.to_thread(
        verify_startup,
        target,
        settings.ASSET_ROOT,
        settings.DAYFORGE_EXPECTED_INSTANCE_ID,
        settings.DAYFORGE_EXPECTED_SYNC_EPOCH,
    )
    set_runtime_release((target, identity.server_instance_id, identity.sync_epoch))
    return identity


@asynccontextmanager
async def lifespan(app: FastAPI):
    """Lifespan context manager for startup/shutdown events."""
    # The schema is migrated explicitly before the application starts.
    appearance = None
    ownership = ExitStack()
    try:
        app.state.release_identity = await _verify_runtime_storage(ownership)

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
            app.state.release_identity = None
            set_runtime_release(None)
            try:
                await dispose_engine()
            finally:
                ownership.close()


settings = get_settings()
public_docs = settings.ENVIRONMENT.strip().lower() == "development"
app = FastAPI(
    title="DayForge API",
    description="Backend API for DayForge application",
    version="0.1.0",
    lifespan=lifespan,
    docs_url="/docs" if public_docs else None,
    redoc_url="/redoc" if public_docs else None,
    openapi_url="/openapi.json" if public_docs else None,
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
app.add_middleware(
    CORSMiddleware,
    allow_origins=settings.CORS_ORIGINS,
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

app.include_router(auth_router, prefix="/api/v2")
app.include_router(admin_router, prefix="/api/v2")
app.include_router(targets_router, prefix="/api/v2")
app.include_router(tokens_router, prefix="/api/v2")
app.include_router(admin_tokens_router, prefix="/api/v2")
app.include_router(v2_router)
app.include_router(challenge_router)
app.include_router(appearance_router)
app.add_middleware(AppearanceNoRedirect)
app.add_middleware(ApiResponsePrivacy)


@app.get("/health")
async def health_check(session: AsyncSession = Depends(get_session, scope="function")):
    """Report ready only when the SQLite database is reachable."""
    await session.execute(text("SELECT 1"))
    return {"status": "ok"}


@app.get("/")
async def root():
    """Root endpoint."""
    return {"message": "DayForge API", "status": "running"}

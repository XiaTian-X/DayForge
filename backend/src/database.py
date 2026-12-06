"""Database session management over the configured storage adapter."""

from pathlib import Path
from sqlalchemy import event
from sqlmodel import SQLModel
from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker
from sqlalchemy.exc import OperationalError
from typing import AsyncGenerator

from src.config import get_database_adapter
from src.storage.release_marker import APPLICATION_ID
from src.storage.errors import StorageValidationError
from src.storage.database_adapter import DatabaseBusyError, is_sqlite_busy


DATABASE_ADAPTER = get_database_adapter()
DATABASE_URL = DATABASE_ADAPTER.async_url


# Async engine for SQLModel - can be overridden for testing
_engine: AsyncEngine | None = None
# Set only by the validated ASGI lifespan. A --lifespan off launch cannot
# create/open a database just because an incoming endpoint requests a session.
_release: tuple[Path, str, str] | None = None


def set_runtime_release(target: tuple[Path, str, str] | None) -> None:
    global _release
    _release = target


def _open_existing_database(_dialect, _record, args, params):
    if _release is None:
        raise StorageValidationError("formal storage has not passed startup")
    args[:] = [_release[0].as_uri() + "?mode=rw"]
    params["uri"] = True


def _check_opened_identity(connection, _record):
    if _release is None:
        raise StorageValidationError("formal storage has not passed startup")
    cursor = connection.cursor()
    try:
        cursor.execute("PRAGMA application_id")
        if cursor.fetchone() != (APPLICATION_ID,):
            raise StorageValidationError("database replaced after startup")
        cursor.execute(
            "SELECT id,instance_uuid,sync_epoch,protocol_version FROM server_instances LIMIT 2"
        )
        if cursor.fetchall() != [(1, _release[1], _release[2], 5)]:
            raise StorageValidationError("database identity changed after startup")
    finally:
        cursor.close()


def get_engine() -> AsyncEngine:
    """Get the database engine, creating if necessary."""
    global _engine
    if _engine is None:
        _engine = DATABASE_ADAPTER.create_async_engine()
        event.listen(_engine.sync_engine, "do_connect", _open_existing_database)
        event.listen(
            _engine.sync_engine, "connect", _check_opened_identity, insert=True
        )
    return _engine


def set_engine(engine: AsyncEngine) -> None:
    """Set the engine (for testing)."""
    global _engine
    _engine = engine


async def dispose_engine() -> None:
    """Release an existing engine after requests drain, without creating one.

    Keep the reference on failure so cleanup can be retried. Do not clear an
    engine installed while the previous engine's disposal was awaiting I/O.
    """
    global _engine
    engine = _engine
    if engine is not None:
        await engine.dispose()
        if _engine is engine:
            _engine = None


async def get_session() -> AsyncGenerator[AsyncSession, None]:
    """Async database session dependency.

    Yields an AsyncSession that automatically commits on success
    or rolls back on error. HTTP consumers must use Depends(get_session,
    scope="function") so this boundary completes before the response is sent.
    Authentication and endpoint consumers must share that scope and session.
    """
    engine = get_engine()
    async with async_sessionmaker(
        bind=engine, class_=AsyncSession, expire_on_commit=False
    )() as session:
        try:
            yield session
            await session.commit()
        except OperationalError as error:
            await session.rollback()
            if is_sqlite_busy(error):
                # No retry inside a stale snapshot and no partial batch acknowledgement.
                raise DatabaseBusyError(
                    "Database transaction must be retried"
                ) from error
            raise
        except Exception:
            await session.rollback()
            raise
        finally:
            await session.close()


async def create_db_and_tables() -> None:
    """Create registered tables for isolated tests only.

    Runtime and deployment must use Alembic. This helper remains for existing
    unit-test fixtures and must not be called from application startup.
    """
    engine = get_engine()
    async with engine.begin() as conn:
        await conn.run_sync(SQLModel.metadata.create_all)


__all__ = [
    "get_session",
    "create_db_and_tables",
    "get_engine",
    "dispose_engine",
    "set_engine",
    "DATABASE_ADAPTER",
    "DATABASE_URL",
]

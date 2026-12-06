"""Create a new, offline first-release instance and verify an existing startup target."""

from __future__ import annotations

from contextlib import closing
from dataclasses import dataclass
import os
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory

from alembic import command
from alembic.config import Config
from sqlalchemy import URL, create_engine
from sqlalchemy.engine import make_url
from sqlmodel import Session

from src.auth.models import User
from src.auth.service import get_password_hash
from src.storage.asset_root import AssetRootLease
from src.storage.backup_files import publish_new, sync_directory
from src.storage.database_lease import (
    LOCK_DIRECTORY,
    DatabaseLease,
    database_lease,
    verify_database_pair,
)
from src.storage.errors import StorageValidationError
from src.storage.release_marker import (
    APPLICATION_ID,
    check_path,
    create_restore_asset_root,
    public_uuid,
    verify_root,
    instance_lease,
    check_schema,
    SCHEMA_QUERY,
)
from src.storage.v5_preflight import SUPPORTED_PREFLIGHT_HEAD, preflight_v5

BACKEND = Path(__file__).resolve().parents[2]


@dataclass(frozen=True)
class ReleaseIdentity:
    server_instance_id: str
    sync_epoch: str
    protocol_version: int = 5


def runtime_database_path(url: str) -> Path:
    target = make_url(url)
    if target.drivername != "sqlite+aiosqlite" or target.query or not target.database:
        raise StorageValidationError(
            "first-release runtime requires a local SQLite file"
        )
    path = Path(target.database)
    check_path(path)
    return path


def verify_content(
    database: Path, asset_root: Path, expected_instance_id: str, expected_epoch: str
) -> ReleaseIdentity:
    """Read one DB snapshot plus the root marker before starting any writers."""
    expected = public_uuid(expected_instance_id)
    epoch_expected = public_uuid(expected_epoch)
    check_path(database)
    check_path(asset_root)
    try:
        st = database.stat()
        if not database.is_file() or st.st_nlink != 1:
            raise StorageValidationError("invalid first-release database file")
        for ext in ("-wal", "-shm", "-journal"):
            side = database.with_name(database.name + ext)
            if os.path.lexists(side) and (
                side.is_symlink() or not side.is_file() or side.stat().st_nlink != 1
            ):
                raise StorageValidationError("invalid SQLite sidecar")
        verify_root(asset_root, expected)
        with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as db:
            db.execute("PRAGMA query_only=ON")
            db.execute("BEGIN")
            check_schema(db.execute(SCHEMA_QUERY))
            if db.execute("PRAGMA application_id").fetchone() != (
                APPLICATION_ID,
            ) or db.execute("SELECT version_num FROM alembic_version").fetchall() != [
                (SUPPORTED_PREFLIGHT_HEAD,)
            ]:
                raise StorageValidationError(
                    "first-release database format or schema mismatch"
                )
            rows = db.execute(
                "SELECT id,instance_uuid,sync_epoch,protocol_version,typeof(protocol_version) FROM server_instances LIMIT 2"
            ).fetchall()
            if len(rows) != 1:
                raise StorageValidationError(
                    "first-release database requires one identity"
                )
            index, instance, epoch, protocol, kind = rows[0]
            if (index, instance, protocol, kind) != (1, expected, 5, "integer"):
                raise StorageValidationError(
                    "first-release database identity or protocol mismatch"
                )
            if public_uuid(epoch) != epoch_expected:
                raise StorageValidationError("first-release recovery epoch mismatch")
            return ReleaseIdentity(expected, epoch_expected)
    except (OSError, sqlite3.Error) as error:
        raise StorageValidationError("cannot verify first-release storage") from error


def verify_startup(
    database: Path, asset_root: Path, expected_instance_id: str, expected_epoch: str
) -> ReleaseIdentity:
    verify_database_pair(database, asset_root, expected_instance_id)
    return verify_content(database, asset_root, expected_instance_id, expected_epoch)


def initialize_instance(
    database: Path,
    asset_root: Path,
    *,
    admin_username: str | None = None,
    admin_password: str | None = None,
) -> ReleaseIdentity:
    """Publish SQLite last, only to fresh paths. Partial installation stays offline."""
    check_path(database)
    check_path(asset_root)
    if (
        database.parent != asset_root.parent
        or LOCK_DIRECTORY in asset_root.parts
        or any(
            asset_root == database.with_name(database.name + ext)
            for ext in ("", "-wal", "-shm", "-journal")
        )
        or any(
            os.path.lexists(database.with_name(database.name + s))
            for s in ("", "-wal", "-shm", "-journal")
        )
        or os.path.lexists(asset_root)
    ):
        raise StorageValidationError(
            "first install requires absent sibling database and material root"
        )
    if (admin_username is None) != (admin_password is None) or (
        admin_password is not None
        and (
            len(admin_password) < 12
            or admin_password == "replace-with-a-strong-password"
            or not admin_username
            or not admin_username.strip()
        )
    ):
        raise StorageValidationError("invalid administrator bootstrap")
    with database_lease(database, allow_create=True, fresh=True) as lease:
        return _install_locked(
            database, asset_root, lease, admin_username, admin_password
        )


def _install_locked(
    database: Path,
    asset_root: Path,
    target: DatabaseLease,
    admin_username: str | None,
    admin_password: str | None,
) -> ReleaseIdentity:
    with TemporaryDirectory(dir=database.parent, prefix=".dayforge-first-") as tmp:
        stage = Path(tmp) / "instance.sqlite"
        assets = Path(tmp) / "empty-material"
        assets.mkdir(mode=0o700)
        url = URL.create("sqlite", database=str(stage))
        cfg = Config(str(BACKEND / "alembic.ini"))
        cfg.set_main_option("script_location", str(BACKEND / "alembic"))
        cfg.set_main_option(
            "sqlalchemy.url",
            url.render_as_string(hide_password=False).replace("%", "%%"),
        )
        command.upgrade(cfg, "head")
        report = preflight_v5(stage, asset_root=assets)
        if (
            not report.empty_baseline_candidate
            or not report.retained_row_counts
            or any(report.retained_row_counts.values())
            or report.protocol_version != 4
        ):
            raise StorageValidationError(
                "new Alembic schema is not an empty first-release baseline"
            )
        instance = public_uuid(report.server_instance_id)
        epoch = public_uuid(report.sync_epoch)
        with closing(sqlite3.connect(stage)) as db:
            check_schema(db.execute(SCHEMA_QUERY))
            db.execute("BEGIN IMMEDIATE")
            changed = db.execute(
                "UPDATE server_instances SET protocol_version=5 WHERE id=1 AND instance_uuid=? AND sync_epoch=? AND protocol_version=4",
                (instance, report.sync_epoch),
            )
            if changed.rowcount != 1:
                raise StorageValidationError(
                    "first-release identity changed during creation"
                )
            db.execute(f"PRAGMA application_id={APPLICATION_ID}")
            db.commit()
        if admin_username and admin_password:
            engine = create_engine(url)
            try:
                with Session(engine) as session:
                    session.add(
                        User(
                            username=admin_username,
                            password_hash=get_password_hash(admin_password),
                            is_admin=True,
                        )
                    )
                    session.commit()
            finally:
                engine.dispose()
        with closing(sqlite3.connect(stage)) as db:
            if db.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()[0]:
                raise StorageValidationError(
                    "could not checkpoint first-release database"
                )
        # An interrupted installation retains its reserved target and material evidence.
        create_restore_asset_root(asset_root, instance)
        with instance_lease(asset_root):
            material_lease = AssetRootLease(asset_root)
            material_lease.acquire()
            try:
                verify_content(stage, asset_root, instance, epoch)
                target.pair(asset_root, instance, initialize=True)
                if any(
                    os.path.lexists(database.with_name(database.name + ext))
                    for ext in ("-wal", "-shm", "-journal")
                ):
                    raise StorageValidationError("unexpected SQLite sidecar at publish")
                publish_new(stage, database)
                stage.unlink()
                sync_directory(stage.parent)
                return verify_startup(database, asset_root, instance, epoch)
            finally:
                material_lease.release()


__all__ = [
    "ReleaseIdentity",
    "initialize_instance",
    "verify_startup",
    "runtime_database_path",
    "create_restore_asset_root",
]

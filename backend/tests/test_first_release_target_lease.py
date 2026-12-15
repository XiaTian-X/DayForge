"""Cross-process target ownership and local material pairing during offline recovery."""

from contextlib import closing
import hashlib
import os
from pathlib import Path
import sqlite3

from httpx import Client
import pytest

from src.storage.database_lease import LOCK_DIRECTORY, database_lease
from src.storage.errors import StorageValidationError
from src.storage.first_release import initialize_instance, verify_startup
from src.storage.logical_archive import export_archive, import_archive
from src.storage.release_marker import create_restore_asset_root
from src.storage.sqlite_maintenance import (
    backfill_revision_snapshots,
    create_backup,
    restore_backup,
)
from tests.test_jwt_runtime_server import isolated_server


def contents(path: Path):
    if path.is_dir():
        return {
            str(child.relative_to(path)): contents(child) for child in path.iterdir()
        }
    if not path.exists():
        return None
    return hashlib.sha256(path.read_bytes()).hexdigest()


def test_live_target_cannot_be_restored_through_second_valid_material_root(tmp_path):
    root = tmp_path.resolve()
    db, assets, other_assets = root / "live.sqlite", root / "assets", root / "alternate"
    password = "isolated-lease-test-password"
    identity = initialize_instance(
        db, assets, admin_username="lease_admin", admin_password=password
    )
    expected, epoch = identity.server_instance_id, identity.sync_epoch
    create_restore_asset_root(other_assets, expected)
    backup, _ = create_backup(db, root / "backups", asset_root=assets)
    archive = export_archive(
        f"sqlite:///{db}", root / "portable.zip", asset_root=assets
    )
    wal = db.with_name(db.name + "-wal")
    lock_file = root / LOCK_DIRECTORY / db.name

    def snapshot():
        return (
            contents(db),
            contents(wal),
            contents(assets),
            contents(other_assets),
            contents(lock_file),
        )

    def recover(target_root):
        return restore_backup(
            backup, db, asset_root=target_root, expected_instance_id=expected
        )

    def import_source(target_root):
        return import_archive(
            f"sqlite:///{db}",
            archive,
            asset_root=target_root,
            expected_instance_id=expected,
        )

    # Uvicorn is a separate process with its own real SQLite/OS locks.
    with (
        isolated_server(
            root,
            database=db,
            asset_root=assets,
            expected_instance_id=expected,
            expected_epoch=epoch,
            credentials=("isolated-target-lease-key-material-00000000", password),
        ) as (server, _, _),
        Client(base_url=server.base_url) as client,
    ):
        pair = client.post(
            "/api/v2/auth/login", json={"username": "lease_admin", "password": password}
        )
        assert pair.status_code == 200
        headers = {"Authorization": "Bearer " + pair.json()["access_token"]}
        with closing(sqlite3.connect(db.as_uri() + "?mode=ro", uri=True)) as reader:
            reader.execute("BEGIN")
            assert reader.execute(
                "SELECT sync_epoch FROM server_instances"
            ).fetchone() == (epoch,)
            written = client.post(
                "/api/v2/admin/users",
                headers=headers,
                json={"username": "live_only", "password": password},
            )
            assert written.status_code == 201
            assert wal.is_file() and wal.stat().st_size > 32
            before = snapshot()
            for rejected in (recover, import_source):
                for candidate in (assets, other_assets):
                    with pytest.raises(
                        StorageValidationError,
                        match="database target is already in use",
                    ):
                        rejected(candidate)
                    assert snapshot() == before
            with pytest.raises(
                StorageValidationError, match="database target is already in use"
            ):
                backfill_revision_snapshots(db)
            assert snapshot() == before
            # An independent path does not inherit the original database lock.
            independent = root / "independent.sqlite"
            with pytest.raises(
                StorageValidationError, match="instance is already in use"
            ):
                restore_backup(
                    backup,
                    independent,
                    asset_root=assets,
                    expected_instance_id=expected,
                )
            assert not independent.exists()
            _, fresh_epoch = restore_backup(
                backup,
                independent,
                asset_root=other_assets,
                expected_instance_id=expected,
            )
            assert fresh_epoch != epoch
            assert (
                verify_startup(
                    independent, other_assets, expected, fresh_epoch
                ).sync_epoch
                == fresh_epoch
            )
            assert reader.execute(
                "SELECT sync_epoch FROM server_instances"
            ).fetchone() == (epoch,)
        users = client.get("/api/v2/admin/users", headers=headers)
        assert users.status_code == 200 and "live_only" in {
            item["username"] for item in users.json()
        }

    before = snapshot()
    for rejected in (recover, import_source):
        with pytest.raises(StorageValidationError, match="not paired"):
            rejected(other_assets)
        assert snapshot() == before
    with pytest.raises(StorageValidationError, match="legacy operation"):
        backfill_revision_snapshots(db)
    assert snapshot() == before
    assert verify_startup(db, assets, expected, epoch).sync_epoch == epoch


def test_replacing_sqlite_inode_does_not_release_target_ownership(tmp_path):
    root = tmp_path.resolve()
    db, other = root / "a.sqlite", root / "b.sqlite"
    db.write_bytes(b"before")
    replacement = root / "candidate"
    replacement.write_bytes(b"after")
    with database_lease(db, allow_create=True):
        replacement.replace(db)
        with pytest.raises(StorageValidationError, match="already in use"):
            with database_lease(db):
                pytest.fail("replacing SQLite must not replace its lease")
        with database_lease(other, allow_create=True):
            assert db.read_bytes() == b"after"
        # Case/Unicode aliases on a case-insensitive filesystem share the lock basename.
        alias = root / "A.sqlite"
        if alias.exists() and os.path.samefile(db, alias):
            with pytest.raises(StorageValidationError, match="already in use"):
                with database_lease(alias):
                    pytest.fail("filesystem spelling alias acquired a second lease")
    with database_lease(db):
        assert db.read_bytes() == b"after"

"""Formal installation, read-only admission, interrupted publication and recovery."""

from contextlib import closing
import os
import json
import subprocess
import sys
from pathlib import Path
import sqlite3
from uuid import uuid4

import pytest
from sqlalchemy import text
from sqlalchemy.exc import OperationalError

from src import database
from src.auth.models import User
from src.auth.service import account_token_claims, create_access_token
from src.storage.asset_files import AssetFiles
from src.storage.asset_io import AssetIoPool
from src.storage.database_lease import LOCK_DIRECTORY
from src.storage import first_release
from src.storage.database_adapter import build_database_adapter
from src.storage.errors import StorageValidationError
from src.storage.first_release import (
    initialize_instance,
    runtime_database_path,
    verify_startup,
)
from src.storage.logical_archive import export_archive, import_archive
from src.storage.release_marker import (
    MATERIAL_MARKER,
    create_restore_asset_root,
    instance_lease,
)
from src.storage.sqlite_maintenance import (
    create_backup,
    inspect_database,
    restore_backup,
)
from src.v2.asset_transfers import AssetTransfers
from tests.asset_file_fixtures import SVG, blob, directory
from tests.test_asset_declarations import ASSET, asset, setup, write_asset
from tests.test_logical_archive import migrate


@pytest.fixture
def release(tmp_path):
    root = tmp_path.resolve()
    db, assets = root / "one.sqlite", root / "material"
    return db, assets, initialize_instance(db, assets)


def _verify_cli(db: Path, root: Path | None = None) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [
            sys.executable,
            "-m",
            "src.storage.cli",
            "sqlite-verify",
            "--database",
            str(db),
            *(["--asset-root", str(root)] if root is not None else []),
        ],
        cwd=db.parent,
        env=dict(os.environ, PYTHONPATH=str(Path(__file__).resolve().parents[1])),
        capture_output=True,
        text=True,
        timeout=30,
    )


def test_verify_cli_requires_exact_pair_without_ready_assets(release):
    db, assets, identity = release
    foreign, alternate = db.with_name("foreign"), db.with_name("alternate")
    create_restore_asset_root(foreign, str(uuid4()))
    create_restore_asset_root(alternate, identity.server_instance_id)
    paths = [db, db.parent / LOCK_DIRECTORY / db.name]
    paths.extend(root / MATERIAL_MARKER for root in (assets, foreign, alternate))
    before = {path: path.read_bytes() for path in paths}
    # Standalone snapshot inspection is also used before restore publishes its target.
    inspection = inspect_database(db)
    assert inspection.valid and inspection.row_counts["account_icon_blobs"] == 0
    for root, reason in (
        (None, "--asset-root"),
        (foreign, "different instance"),
        (alternate, "not paired"),
    ):
        result = _verify_cli(db, root)
        assert result.returncode != 0 and reason in result.stderr
        assert not result.stdout
    accepted = _verify_cli(db, assets)
    assert accepted.returncode == 0, accepted.stderr
    assert accepted.stdout.strip() == str(inspection)
    assert {path: path.read_bytes() for path in paths} == before


async def test_verify_cli_checks_ready_bytes_even_with_the_paired_root(
    runtime_engine, tmp_path
):
    db, assets = tmp_path / "runtime.sqlite", tmp_path / "runtime-material"
    sessions, contexts = await setup(runtime_engine)
    await write_asset(sessions, asset(contexts[1], light=blob(), dark=blob()))
    async with sessions.begin() as session:
        user = await session.get(User, 1)
        assert user is not None
        owner = user.public_id
        header = "Bearer " + create_access_token(
            await account_token_claims(user, session)
        )
    async with AssetIoPool(1) as pool:
        service = AssetTransfers(sessions, AssetFiles(assets), pool)
        await service.install(header, contexts[1], ASSET, "light", SVG)
    ready = directory(assets, owner) / blob().sha256
    assert ready.read_bytes() == SVG
    accepted = _verify_cli(db, assets)
    assert accepted.returncode == 0, accepted.stderr
    damaged = SVG.replace(b"<rect ", b"<rect\t")
    assert damaged != SVG and len(damaged) == len(SVG)
    ready.write_bytes(damaged)
    result = _verify_cli(db, assets)
    assert result.returncode != 0 and "appearance bytes" in result.stderr
    assert ready.read_bytes() == damaged


@pytest.mark.parametrize(
    "occupied", ["database", "-wal", "-shm", "-journal", "material"]
)
def test_installer_preserves_occupied_target(tmp_path, occupied):
    root = tmp_path.resolve()
    db, assets = root / "one.sqlite", root / "material"
    evidence = {"database": db, "material": assets}.get(
        occupied, Path(str(db) + occupied)
    )
    evidence.write_bytes(b"pre-existing content")
    with pytest.raises(StorageValidationError):
        initialize_instance(db, assets)
    assert evidence.read_bytes() == b"pre-existing content"
    assert list(root.iterdir()) == [evidence]


def test_existing_test_v5_cannot_be_promoted_by_changing_protocol(tmp_path):
    root = tmp_path.resolve()
    db, assets = root / "existing.sqlite", root / "material"
    migrate(db)
    with closing(sqlite3.connect(db)) as conn:
        conn.execute("UPDATE server_instances SET protocol_version=5")
        conn.commit()
        instance, epoch = conn.execute(
            "SELECT instance_uuid,sync_epoch FROM server_instances"
        ).fetchone()
    # A v5 protocol field alone does not make a legacy database a paired target.
    verified = _verify_cli(db)
    assert verified.returncode == 0, verified.stderr
    create_restore_asset_root(assets, instance)
    with pytest.raises(StorageValidationError, match="binding"):
        verify_startup(db, assets, instance, epoch)
    with pytest.raises(StorageValidationError, match="format"):
        first_release.verify_content(db, assets, instance, epoch)
    with pytest.raises(StorageValidationError):
        initialize_instance(db, assets)


@pytest.mark.parametrize(
    "fault",
    [
        "wrong-root",
        "wrong-instance",
        "stale-epoch",
        "removed-db",
        "symlink-db",
        "hardlink-db",
        "symlink-wal",
        "changed-index",
        "changed-protocol",
        "changed-head",
        "missing-identity",
        "extra-identity",
        "hardlink-marker",
        "broken-marker",
    ],
)
def test_daily_admission_rejects_invalid_storage(release, fault):
    db, assets, identity = release
    instance, epoch = identity.server_instance_id, identity.sync_epoch
    other = db.with_name("other")
    marker = assets / MATERIAL_MARKER
    changes = {
        "changed-index": "CREATE INDEX unexpected ON users(password_hash)",
        "changed-protocol": "UPDATE server_instances SET protocol_version=4",
        "changed-head": "UPDATE alembic_version SET version_num='wrong'",
        "missing-identity": "DELETE FROM server_instances",
        "extra-identity": "INSERT INTO server_instances SELECT 2,'extra','extra',5,created_at FROM server_instances",
    }
    if fault in changes:
        with closing(sqlite3.connect(db)) as conn:
            conn.execute(changes[fault])
            conn.commit()
    elif fault == "wrong-root":
        create_restore_asset_root(other, str(uuid4()))
        assets = other
    elif fault == "wrong-instance":
        instance = str(uuid4())
    elif fault == "stale-epoch":
        epoch = str(uuid4())
    elif fault == "removed-db":
        db.unlink()
    elif fault == "symlink-db":
        other.symlink_to(db)
        db = other
    elif fault == "hardlink-db":
        os.link(db, other)
    elif fault == "symlink-wal":
        wal = Path(str(db) + "-wal")
        wal.unlink(missing_ok=True)
        wal.symlink_to(other)
    elif fault == "hardlink-marker":
        os.link(marker, other)
    else:
        marker.write_bytes(b"invalid marker")
    with pytest.raises(StorageValidationError):
        verify_startup(db, assets, instance, epoch)
    if fault == "removed-db":
        assert not db.exists()
    if fault == "symlink-wal":
        assert not other.exists()


def test_partial_install_refuses_to_adopt_residuals(tmp_path, monkeypatch):
    root = tmp_path.resolve()
    db, assets = root / "one.sqlite", root / "material"

    def fail(*_args):
        raise OSError("publication interrupted")

    monkeypatch.setattr(first_release, "publish_new", fail)
    with pytest.raises(OSError, match="interrupted"):
        initialize_instance(db, assets)
    assert not db.exists()
    retained = (assets / MATERIAL_MARKER).read_bytes()
    with pytest.raises(StorageValidationError):
        initialize_instance(db, assets)
    assert (assets / MATERIAL_MARKER).read_bytes() == retained


def test_runtime_uses_effective_db_url_and_refuses_ambiguous_paths(tmp_path):
    target = tmp_path.resolve() / "admitted"
    fallback = tmp_path.resolve() / "must-stay-absent"
    adapter = build_database_adapter(
        "sqlite", f"sqlite+aiosqlite:///{target}", str(fallback)
    )
    assert runtime_database_path(adapter.async_url) == target
    for url in (
        "sqlite+aiosqlite:///:memory:",
        "sqlite+aiosqlite:///relative",
        f"sqlite+aiosqlite:///{target}?mode=rwc",
    ):
        with pytest.raises(StorageValidationError):
            runtime_database_path(url)
    assert not fallback.exists()


async def test_late_open_cannot_create_or_adopt_replaced_storage(release, monkeypatch):
    db, assets, expected = release
    target, uuid, epoch = db, expected.server_instance_id, expected.sync_epoch
    adapter = build_database_adapter("sqlite", None, str(target))
    monkeypatch.setattr(database, "DATABASE_ADAPTER", adapter)
    monkeypatch.setattr(database, "_engine", None)
    monkeypatch.setattr(database, "_release", None)
    engine = database.get_engine()
    try:
        with pytest.raises(StorageValidationError):
            async with engine.connect():
                pytest.fail("request opened a database without lifespan admission")
        database.set_runtime_release((target, uuid, epoch))
        async with engine.connect() as conn:
            assert (
                await conn.execute(
                    text("SELECT protocol_version FROM server_instances")
                )
            ).scalar_one() == 5
        target.rename(target.with_name("original"))
        with pytest.raises(OperationalError, match="unable to open database file"):
            async with engine.connect():
                pytest.fail("the application recreated a missing database")
        assert not target.exists()
        substitute = target.with_name("substitute")
        initialize_instance(substitute, assets.with_name("other-assets"))
        substitute.replace(target)
        with pytest.raises(StorageValidationError, match="identity"):
            async with engine.connect():
                pytest.fail("the application opened another formal instance")
    finally:
        await database.dispose_engine()


@pytest.mark.parametrize("kind", ["physical", "logical"])
def test_formal_restore_rejects_wrong_instance_and_rotates_epoch(release, kind):
    source, assets, identity = release
    directory = source.parent
    target, root = directory / "restored", directory / "restored-assets"
    create_restore_asset_root(root, identity.server_instance_id)
    if kind == "physical":
        artifact, _ = create_backup(source, directory / "backups", asset_root=assets)

        def restore(expected):
            return restore_backup(
                artifact, target, asset_root=root, expected_instance_id=expected
            )[1]
    else:
        artifact = export_archive(
            f"sqlite:///{source}", directory / "archive.zip", asset_root=assets
        )
        url = migrate(target)

        def restore(expected):
            return import_archive(
                url, artifact, asset_root=root, expected_instance_id=expected
            )

    for wrong in (None, str(uuid4())):
        with pytest.raises(StorageValidationError):
            restore(wrong)
    with instance_lease(root):
        with pytest.raises(StorageValidationError, match="already in use"):
            restore(identity.server_instance_id)
    epoch = restore(identity.server_instance_id)
    assert epoch != identity.sync_epoch
    with pytest.raises(StorageValidationError):
        verify_startup(target, root, identity.server_instance_id, identity.sync_epoch)
    assert (
        verify_startup(target, root, identity.server_instance_id, epoch).sync_epoch
        == epoch
    )


@pytest.mark.parametrize("kind", ["physical", "logical"])
def test_legacy_archive_cannot_replace_formal_target(release, kind):
    target, root, expected = release
    legacy = target.with_name("legacy")
    url = migrate(legacy)
    if kind == "physical":
        artifact, _ = create_backup(legacy, target.parent / "backups")
        with pytest.raises(StorageValidationError):
            restore_backup(artifact, target, asset_root=root)
    else:
        artifact = export_archive(url, target.with_name("archive.zip"))
        with pytest.raises(StorageValidationError):
            import_archive(f"sqlite:///{target}", artifact, asset_root=root)
    assert (
        verify_startup(target, root, expected.server_instance_id, expected.sync_epoch)
        == expected
    )


def test_simultaneous_cli_publishes_one_identity_and_respects_effective_database_url(
    tmp_path,
):
    root = tmp_path.resolve()
    database_file, material = root / "new.db", root / "assets"
    other = root / "misconfigured.db"
    env = dict(
        os.environ,
        ENVIRONMENT="development",
        JWT_SECRET_KEY="test-only-cli-key",
        SQLITE_DB_PATH=str(other),
        DATABASE_URL=f"sqlite+aiosqlite:///{database_file}",
        ASSET_ROOT=str(material),
        ADMIN_USERNAME="",
        ADMIN_PASSWORD="",
    )
    # A private cwd avoids loading local operator settings from .env.
    env["PYTHONPATH"] = str(Path(__file__).resolve().parents[1])
    args = [
        sys.executable,
        "-m",
        "src.storage.cli",
        "sqlite-first-install",
        "--database",
        str(database_file),
        "--asset-root",
        str(material),
    ]
    production = dict(
        env,
        ENVIRONMENT="production",
        JWT_SECRET_KEY="generated-only-for-this-test-secret",
    )
    refused = subprocess.run(
        args, cwd=root, env=production, capture_output=True, timeout=30
    )
    assert refused.returncode and b"administrator credentials" in refused.stderr
    assert not any(root.iterdir())
    wrong = args.copy()
    wrong[wrong.index(str(database_file))] = str(other)
    refusal = subprocess.run(wrong, cwd=root, env=env, capture_output=True, timeout=30)
    assert refusal.returncode and not any(root.iterdir())
    processes = [
        subprocess.Popen(
            args, cwd=root, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE
        )
        for _ in range(2)
    ]
    try:
        results = [
            (process.communicate(timeout=30), process.returncode)
            for process in processes
        ]
    finally:
        for process in processes:
            if process.poll() is None:
                process.kill()
                process.wait()
    assert sorted(status for _, status in results)[0] == 0
    assert sum(status == 0 for _, status in results) == 1
    payload = next(json.loads(out) for (out, _), status in results if not status)
    assert (
        verify_startup(
            database_file,
            material,
            payload["server_instance_id"],
            payload["sync_epoch"],
        ).protocol_version
        == 5
    )
    assert not other.exists()

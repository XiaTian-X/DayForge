"""Public appearance preference on real Alembic, HTTP auth, file installs and COMMIT."""

from contextlib import closing
import sqlite3

from alembic import command
import pytest
from sqlalchemy import text

from src.storage.logical_archive import export_archive, import_archive
from src.storage.errors import StorageValidationError
from src.storage.sqlite_maintenance import (
    create_backup,
    inspect_database,
    restore_backup,
)
from src.v2.models import ClientDevice
from tests.asset_file_fixtures import SVG
from tests.test_alembic_migration import alembic_config
from tests.test_asset_declarations import PACK, pack
from tests.test_asset_production_http import (
    content_path,
    declare,
    production_assets as production_assets,
)
from tests.test_logical_archive import migrate
from tests.test_physical_asset_backup import seed_ready


PATH = "/api/v2/appearance/default-pack"
OTHER_PACK = "b1000000-0000-4000-8000-000000000009"
OTHER_DEVICE = "c1000000-0000-4000-8000-000000000009"


async def test_primary_default_ready_pack_and_exact_versioned_replay(production_assets):
    client, _, contexts, headers, _, _ = production_assets
    context = contexts[1].model_dump()

    def put(version, selection, *, owner=1):
        return client.put(
            PATH,
            headers=headers[owner],
            json={
                "context": contexts[owner].model_dump(),
                "expected_version": version,
                "pack": selection,
            },
        )

    first = {"pack_id": PACK, "revision": 1}
    second = {"pack_id": OTHER_PACK, "revision": 1}
    assert (await client.get(PATH, params=context, headers=headers[1])).json() == {
        "context": context,
        "version": 0,
        "pack": None,
        "is_primary_editor": True,
    }
    missing = await put(0, first)
    assert (missing.status_code, missing.json()["detail"]["code"]) == (
        404,
        "PACK_NOT_FOUND",
    )
    material = await declare(production_assets)
    declaration = pack(contexts[1], [material]).model_dump(mode="json")
    for pack_version in (first, second):
        declaration["pack"].update(pack_version)
        route = f"/api/v2/appearance/packs/{pack_version['pack_id']}/versions/1"
        assert (
            await client.put(route, headers=headers[1], json=declaration)
        ).status_code == 200
    pending = await put(0, first)
    assert (pending.status_code, pending.json()["detail"]["code"]) == (
        409,
        "ASSET_CONTENT_PENDING",
    )
    assert (
        await client.put(
            content_path(),
            params=context,
            headers=headers[1] | {"Content-Type": "application/octet-stream"},
            content=SVG,
        )
    ).status_code == 200
    for version, selection in enumerate((first, second, first, None), 1):
        expected = {
            "context": context,
            "version": version,
            "pack": selection,
            "is_primary_editor": True,
        }
        for _ in range(2):
            response = await put(version - 1, selection)
            assert response.status_code == 200 and response.json() == expected
        assert (
            await client.get(PATH, params=context, headers=headers[1])
        ).json() == expected
    stale = await put(0, first)
    assert (stale.status_code, stale.json()["detail"]["code"]) == (
        409,
        "DEFAULT_PACK_VERSION_CONFLICT",
    )
    assert (await client.get(PATH, params=context, headers=headers[1])).json()[
        "version"
    ] == 4
    foreign = await put(0, first, owner=2)
    assert (foreign.status_code, foreign.json()["detail"]["code"]) == (
        404,
        "PACK_NOT_FOUND",
    )
    untouched = await client.get(
        PATH, params=contexts[2].model_dump(), headers=headers[2]
    )
    assert untouched.json()["version"] == 0 and untouched.json()["pack"] is None


async def test_role_takeover_epoch_and_commit_boundary(production_assets):
    client, sessions, contexts, headers, _, _ = production_assets
    primary = contexts[1].model_dump()
    secondary = primary | {"device_id": OTHER_DEVICE}
    async with sessions.begin() as session:
        session.add(
            ClientDevice(
                id=3,
                user_id=1,
                public_id=OTHER_DEVICE,
                installation_id="second-device",
                platform="android",
                device_class="interactive",
                registered_protocol_version=5,
                structural_edit_enabled=True,
            )
        )

    async def write(scope, version):
        return await client.put(
            PATH,
            headers=headers[1],
            json={"context": scope, "expected_version": version, "pack": None},
        )

    read = await client.get(PATH, params=secondary, headers=headers[1])
    assert read.status_code == 200 and read.json()["is_primary_editor"] is False
    denied = await write(secondary, 0)
    assert (denied.status_code, denied.json()["detail"]["code"]) == (
        403,
        "DEVICE_CAPABILITY_DENIED",
    )
    wrong_epoch = primary | {"sync_epoch": OTHER_DEVICE}
    stale = await write(wrong_epoch, 0)
    assert (stale.status_code, stale.json()["detail"]["code"]) == (
        409,
        "SYNC_EPOCH_MISMATCH",
    )
    assert (await write(primary, 0)).json()["version"] == 1
    async with sessions.begin() as session:
        await session.execute(
            text(
                "UPDATE user_sync_policies SET primary_editor_device_id=3 WHERE user_id=1"
            )
        )
        await session.execute(
            text(
                "CREATE TRIGGER reject_default BEFORE UPDATE ON account_default_packs BEGIN SELECT RAISE(ABORT, 'test default failure'); END"
            )
        )
    assert (await write(primary, 0)).status_code == 403
    assert (await write(secondary, 1)).status_code == 500
    assert (await client.get(PATH, params=secondary, headers=headers[1])).json()[
        "version"
    ] == 1
    async with sessions.begin() as session:
        await session.execute(text("DROP TRIGGER reject_default"))
    assert (await write(secondary, 1)).json()["version"] == 2
    assert (await client.get(PATH, params=primary, headers=headers[1])).json()[
        "is_primary_editor"
    ] is False
    identity = (await client.get("/api/v2/system/identity")).json()
    assert "appearance_default_pack_v1" in identity["capabilities"]
    async with sessions.begin() as session:
        await session.execute(text("UPDATE server_instances SET protocol_version=4"))
    assert (
        "appearance_default_pack_v1"
        not in (await client.get("/api/v2/system/identity")).json()["capabilities"]
    )
    assert (
        await client.get(PATH, params=secondary, headers=headers[1])
    ).status_code == 426


@pytest.mark.parametrize("kind", ["physical", "logical"])
def test_saved_preference_round_trip_preserves_pack_and_version_with_new_epoch(
    tmp_path, kind
):
    source, root = tmp_path / "source.db", tmp_path / "root"
    seed_ready(source, root)
    query = (
        "SELECT u.public_id,d.version,p.pack_uuid,p.revision FROM account_default_packs d "
        "JOIN users u ON d.user_id=u.id LEFT JOIN account_icon_packs p ON d.pack_version_id=p.id ORDER BY u.public_id"
    )
    with closing(sqlite3.connect(source)) as connection:
        connection.execute(
            "INSERT INTO account_default_packs SELECT 101,7,min(id) FROM account_icon_packs WHERE owner_user_id=101"
        )
        connection.execute("INSERT INTO account_default_packs VALUES(205,3,NULL)")
        connection.commit()
        original = connection.execute(query).fetchall()
        assert len(original) == 2 and any(row[2] is not None for row in original)
    before = inspect_database(source, asset_root=root)
    target, dest = tmp_path / "target.db", tmp_path / "target-assets"
    dest.mkdir()
    if kind == "physical":
        backup, _ = create_backup(
            source, tmp_path / "backups", kind="manual", asset_root=root
        )
        _, epoch = restore_backup(
            backup, target, expected_alembic_head="000000000010", asset_root=dest
        )
    else:
        archive = export_archive(
            f"sqlite:///{source}", tmp_path / "logical.zip", asset_root=root
        )
        epoch = import_archive(migrate(target), archive, asset_root=dest)
    assert epoch != before.sync_epoch
    with closing(sqlite3.connect(target)) as connection:
        assert connection.execute(query).fetchall() == original
    assert inspect_database(target, asset_root=dest).valid
    with pytest.raises(RuntimeError, match="must not be discarded"):
        command.downgrade(alembic_config(str(target)), "000000000009")


def test_pending_pack_cannot_be_certified_as_an_account_default_in_backup(tmp_path):
    source, root = tmp_path / "source.db", tmp_path / "root"
    seed_ready(source, root, pending=True)
    with closing(sqlite3.connect(source)) as connection:
        connection.execute(
            "INSERT INTO account_default_packs SELECT 205,1,min(id) FROM account_icon_packs WHERE owner_user_id=205"
        )
        connection.commit()
    report = inspect_database(source, asset_root=root)
    assert not report.valid
    assert any(
        "account default pack content is pending" in error
        for error in report.domain_errors
    )


def test_preference_free_previous_revision_archive_restores_then_upgrades(tmp_path):
    source, root = tmp_path / "old.db", tmp_path / "assets"
    seed_ready(source, root)
    old_head = "000000000009"
    command.downgrade(alembic_config(str(source)), old_head)
    before = inspect_database(source, asset_root=root)
    assert before.valid and before.alembic_head == old_head
    archive = export_archive(
        f"sqlite:///{source}", tmp_path / "old.zip", asset_root=root
    )
    target, destination = tmp_path / "target.db", tmp_path / "target-assets"
    destination.mkdir()
    epoch = import_archive(
        migrate(target, revision=old_head), archive, asset_root=destination
    )
    assert epoch != before.sync_epoch
    command.upgrade(alembic_config(str(target)), "head")
    after = inspect_database(target, asset_root=destination)
    assert after.valid and after.sync_epoch == epoch
    assert (
        after.row_counts["account_icon_packs"]
        == before.row_counts["account_icon_packs"]
    )
    assert after.row_counts["account_default_packs"] == 0


def test_current_revision_cannot_export_a_database_with_the_preference_table_missing(
    tmp_path,
):
    path = tmp_path / "missing.db"
    database = migrate(path)
    with closing(sqlite3.connect(path)) as connection:
        connection.execute("DROP TABLE account_default_packs")
        connection.commit()
    assert "missing account default pack table" in inspect_database(path).domain_errors
    with pytest.raises(
        StorageValidationError, match="missing account default pack table"
    ):
        export_archive(database, tmp_path / "broken.zip")

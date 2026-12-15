"""A management selection remains bound to the same person after logical restore."""

from contextlib import closing
import secrets
import sqlite3

from httpx import Client
from sqlalchemy import create_engine
from sqlmodel import Session

from src.auth.models import User
from src.storage.first_release import initialize_instance
from src.storage.logical_archive import export_archive, import_archive
from src.storage.release_marker import create_restore_asset_root
from tests.account_fixtures import TEST_ACCOUNT_PASSWORD, account_password_hash
from tests.test_jwt_runtime_server import isolated_server
from tests.test_logical_archive import migrate


def test_restored_public_selection_and_old_credentials_at_real_http(tmp_path):
    root = tmp_path.resolve()
    source, assets = root / "source.db", root / "assets"
    identity = initialize_instance(source, assets)
    key = secrets.token_urlsafe(48)
    admin = "restored_admin"
    selected, other = "target_account", "other_account"
    # Sparse source rowids force a real identity remap on logical import.
    engine = create_engine(f"sqlite:///{source}")
    try:
        with Session(engine) as session:
            for name, rowid in ((admin, 44), (selected, 71), (other, 92)):
                session.add(
                    User(
                        id=rowid,
                        username=name,
                        password_hash=account_password_hash(),
                        is_admin=name == admin,
                    )
                )
            session.commit()
    finally:
        engine.dispose()

    def serve(database, material, epoch):
        return isolated_server(
            root,
            database=database,
            asset_root=material,
            expected_instance_id=identity.server_instance_id,
            expected_epoch=epoch,
            credentials=(key, TEST_ACCOUNT_PASSWORD),
        )

    def login(client):
        response = client.post(
            "/api/v2/auth/login",
            json={"username": admin, "password": TEST_ACCOUNT_PASSWORD},
        )
        assert response.status_code == 200
        return {"Authorization": "Bearer " + response.json()["access_token"]}

    with (
        serve(source, assets, identity.sync_epoch) as (source_server, _, _),
        Client(base_url=source_server.base_url) as client,
    ):
        before = login(client)
        listing = client.get("/api/v2/admin/users", headers=before)
        assert listing.status_code == 200
        ids = {user["username"]: user["public_id"] for user in listing.json()}
        action = f"/api/v2/admin/users/{ids[selected]}/status"
    archive = export_archive(
        f"sqlite:///{source}", root / "export.zip", asset_root=assets
    )
    restored, restored_assets = root / "restored.db", root / "restored-assets"
    create_restore_asset_root(restored_assets, identity.server_instance_id)
    epoch = import_archive(
        migrate(restored),
        archive,
        asset_root=restored_assets,
        expected_instance_id=identity.server_instance_id,
    )
    with closing(sqlite3.connect(restored)) as database:
        assert (
            database.execute(
                "SELECT id FROM users WHERE public_id=?", (ids[selected],)
            ).fetchone()[0]
            != 71
        )
    with (
        serve(restored, restored_assets, epoch) as (restored_server, _, _),
        Client(base_url=restored_server.base_url) as client,
    ):
        # Replay with the old authorization must fail even though the selected public URL survives.
        assert (
            client.put(action, headers=before, json={"is_active": False}).status_code
            == 401
        )
        current = login(client)
        assert (
            client.put(
                "/api/v2/admin/users/71/status",
                headers=current,
                json={"is_active": False},
            ).status_code
            == 422
        )
        changed = client.put(action, headers=current, json={"is_active": False})
        assert (
            changed.status_code == 200 and changed.json()["public_id"] == ids[selected]
        )
        after = client.get("/api/v2/admin/users", headers=current).json()
        assert {u["public_id"]: u["is_active"] for u in after} == {
            ids[selected]: False,
            ids[other]: True,
            ids[admin]: True,
        }

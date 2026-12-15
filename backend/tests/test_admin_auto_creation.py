"""The explicit installer is the only account bootstrap boundary."""

from contextlib import closing
import sqlite3

import pytest

from src.auth.service import verify_password
from src.storage.errors import StorageValidationError
from src.storage.first_release import initialize_instance, verify_startup


def test_no_default_admin_or_user(tmp_path):
    path, assets = tmp_path.resolve() / "first.db", tmp_path.resolve() / "assets"
    identity = initialize_instance(path, assets)
    verify_startup(path, assets, identity.server_instance_id, identity.sync_epoch)
    with closing(sqlite3.connect(path)) as db:
        assert db.execute("SELECT COUNT(*) FROM users").fetchone() == (0,)


def test_bootstrap_is_explicit_and_single_use(tmp_path):
    path, root = tmp_path.resolve() / "first.db", tmp_path.resolve() / "assets"
    identity = initialize_instance(
        path, root, admin_username="superadmin", admin_password="sample-password"
    )
    with pytest.raises(StorageValidationError):
        initialize_instance(
            path, root, admin_username="second", admin_password="another-password"
        )
    assert (
        verify_startup(path, root, identity.server_instance_id, identity.sync_epoch)
        == identity
    )
    with closing(sqlite3.connect(path)) as db:
        [(name, flag, digest)] = db.execute(
            "SELECT username,is_admin,password_hash FROM users"
        ).fetchall()
        assert (name, flag) == ("superadmin", 1)
        assert verify_password("sample-password", digest)
        assert not verify_password("another-password", digest)


@pytest.mark.parametrize(
    "name,password",
    [
        ("admin", None),
        (None, "sample-password"),
        ("admin", "short"),
        ("admin", "replace-with-a-strong-password"),
        ("  ", "sample-password"),
    ],
)
def test_invalid_bootstrap_does_not_consume_target(tmp_path, name, password):
    path, root = tmp_path.resolve() / "first.db", tmp_path.resolve() / "assets"
    with pytest.raises(StorageValidationError):
        initialize_instance(path, root, admin_username=name, admin_password=password)
    assert not path.exists() and not root.exists()

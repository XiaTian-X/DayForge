"""Run the image's HTTP oracle against real stopped+restored temporary services."""

from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path
import secrets
import shutil

import pytest

from scripts.sync_acceptance_fixture import AcceptanceClient, Replica
from src.storage.errors import StorageValidationError
from src.storage.first_release import initialize_instance, verify_startup
from src.storage.sqlite_maintenance import (
    create_backup,
    inspect_database,
    restore_backup,
)
from tests.account_fixtures import TEST_ACCOUNT_PASSWORD
from tests.test_jwt_runtime_server import isolated_server


def test_container_round_probe_matches_frozen_requests_and_actual_restored_database(
    tmp_path, monkeypatch
):
    root = Path(__file__).resolve().parents[2]
    monkeypatch.syspath_prepend(str(root / "backend/scripts"))
    spec = spec_from_file_location(
        "container_probe", root / "tools/verify_container.py"
    )
    assert spec is not None and spec.loader is not None
    oracle = module_from_spec(spec)
    spec.loader.exec_module(oracle)
    database, assets = tmp_path / "database.sqlite", tmp_path / "assets"
    account = "test_container_admin"
    password = TEST_ACCOUNT_PASSWORD
    identity = initialize_instance(
        database, assets, admin_username=account, admin_password=password
    )
    fixture = root / "contracts/next/first-release-journey.json"
    credentials = (secrets.token_urlsafe(48), password)
    scope = Replica(identity.server_instance_id, identity.sync_epoch)

    def serve(epoch):
        return isolated_server(
            tmp_path,
            asset_root=assets,
            database=database,
            credentials=credentials,
            expected_instance_id=scope.instance,
            expected_epoch=epoch,
        )

    with serve(scope.epoch) as (server, _, _):
        client = AcceptanceClient(server.base_url, replica=scope)
        captured = oracle.http_probe(
            "seed", client, account, password, fixture, database
        )
    original = oracle.database_snapshot(database)
    backup, _ = create_backup(
        database, tmp_path / "backups", kind="manual", asset_root=assets
    )
    with serve(scope.epoch) as (server, _, _):
        oracle.http_probe(
            "mutate",
            AcceptanceClient(server.base_url, replica=scope),
            account,
            password,
            fixture,
            database,
        )
    changed = oracle.database_snapshot(database)
    assert changed["tables"] != original["tables"]
    bad_dir = tmp_path / "bad-backup"
    shutil.copytree(backup.parent, bad_dir)
    bad = bad_dir / backup.name
    with bad.open("ab") as broken:
        broken.write(b"same checksum fault as the hosted rehearsal")
    with pytest.raises(StorageValidationError, match="backup checksum mismatch"):
        restore_backup(
            bad,
            database,
            expected_instance_id=scope.instance,
            asset_root=assets,
            safety_backup_directory=tmp_path / "backups",
        )
    assert oracle.database_snapshot(database) == changed
    _, epoch = restore_backup(
        backup,
        database,
        expected_instance_id=scope.instance,
        asset_root=assets,
        expected_alembic_head=inspect_database(
            database, asset_root=assets
        ).alembic_head,
        safety_backup_directory=tmp_path / "backups",
    )
    oracle.compare_restored(original, oracle.database_snapshot(database))
    with pytest.raises(StorageValidationError, match="recovery epoch mismatch"):
        verify_startup(database, assets, scope.instance, scope.epoch)
    with serve(epoch) as (server, _, _):
        result = oracle.http_probe(
            "verify",
            AcceptanceClient(server.base_url, replica=Replica(scope.instance, epoch)),
            account,
            password,
            fixture,
            database,
            captured,
        )
        assert result["epoch"] != captured["epoch"]
        assert result["body_sha256"] == captured["body_sha256"]


def test_external_acceptance_fixture_creates_full_v5_structures_and_exact_repeat(
    tmp_path,
):
    from argparse import Namespace
    from scripts import sync_acceptance_fixture as fixture

    account, password = "test_fixture_admin", TEST_ACCOUNT_PASSWORD
    assets, database = tmp_path / "assets", tmp_path / "fixture.sqlite"
    identity = initialize_instance(
        database, assets, admin_username=account, admin_password=password
    )
    with isolated_server(
        tmp_path,
        database=database,
        asset_root=assets,
        credentials=(secrets.token_urlsafe(48), password),
        expected_instance_id=identity.server_instance_id,
        expected_epoch=identity.sync_epoch,
    ) as (server, _, _):
        args = Namespace(
            base_url=server.base_url,
            expected_instance=identity.server_instance_id,
            expected_epoch=identity.sync_epoch,
            admin_username=account,
            admin_password=password,
            member_username="test_fixture_member",
            member_password=password,
        )
        fixture.create_empty_member(args)
        fixture.seed(args)
        fixture.seed(args)
        args.member_username = "test_remote_member"
        fixture.create_empty_member(args)
        fixture.seed_remote_mutations(args)
        fixture.apply_remote_mutations(args)
        fixture.apply_remote_mutations(args)
        args.member_username = "test_matrix_member"
        fixture.seed_feature_matrix(args)
        fixture.seed_feature_matrix(args)
        fixture.verify_feature_matrix(args)
        fixture.enable_feature_metric_prompt(args)
        fixture.enable_feature_metric_prompt(args)

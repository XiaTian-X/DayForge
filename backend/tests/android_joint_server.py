"""Owned real backend for physical testbed integration; never a deployment tool."""

import argparse
from contextlib import closing
import json
from pathlib import Path
import secrets
import signal
import sqlite3
import time

from sqlalchemy import create_engine
from sqlmodel import Session

from src.auth.models import User
from src.storage.sqlite_maintenance import inspect_database
from tests.account_fixtures import TEST_ACCOUNT_PASSWORD, account_password_hash
from tests.test_jwt_runtime_server import isolated_server
from src.storage.first_release import initialize_instance


def serve(directory: Path, tls_directory: Path) -> None:
    # The gate creates this unique ignored output directory. No existing DB,
    # project .env, formal deployment path or externally supplied credentials.
    directory.mkdir(exist_ok=False)
    database = directory / "joint.sqlite"
    assets = directory / "assets"
    instance = initialize_instance(
        database,
        assets,
        admin_username="jwt_acceptance_admin",
        admin_password=TEST_ACCOUNT_PASSWORD,
    )
    engine = create_engine(f"sqlite:///{database}")
    try:
        with Session(engine) as session:
            for name in (
                "joint-forward",
                "joint-countdown",
                "joint-core",
                "joint-once",
                "joint-count-command",
                "joint-material",
                "joint-config",
                "joint-config-phases",
                "joint-scheduler",
                "joint-scheduler-replace",
                "joint-scheduler-coalesced",
            ):
                session.add(User(username=name, password_hash=account_password_hash()))
            session.commit()
    finally:
        engine.dispose()
    # Group and direct stop signals may arrive together. A handler
    # must not take Event/Condition locks while interrupting that same thread.
    stopping = False

    def request_stop(_signal, _frame):
        nonlocal stopping
        stopping = True

    # This is an owned CLI process, not an in-process fixture. Keep its handlers
    # through interpreter exit: a late signal after serve() returns must not
    # restore KeyboardInterrupt/SIGTERM between the terminal proof and exit(0).
    for kind in (signal.SIGTERM, signal.SIGINT):
        signal.signal(kind, request_stop)
    with isolated_server(
        directory,
        tls_directory=tls_directory,
        database=database,
        asset_root=assets,
        expected_instance_id=instance.server_instance_id,
        expected_epoch=instance.sync_epoch,
        credentials=(secrets.token_urlsafe(48), TEST_ACCOUNT_PASSWORD),
    ) as (client, _, _):
        ready = directory / "ready.tmp"
        ready.write_text(
            json.dumps(
                {
                    "url": client.base_url,
                    "server_instance_id": instance.server_instance_id,
                    "sync_epoch": instance.sync_epoch,
                }
            )
            + "\n"
        )
        ready.rename(directory / "ready.json")
        while not stopping:
            time.sleep(0.05)
    inspected = inspect_database(database, asset_root=assets)
    if (
        not inspected.valid
        or inspected.active_timer_count
        or inspected.protocol_version != 5
        or inspected.server_instance_id != instance.server_instance_id
        or inspected.sync_epoch != instance.sync_epoch
    ):
        raise ValueError("Joint backend did not finish with valid terminal data")
    with closing(
        sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)
    ) as connection:
        connection.row_factory = sqlite3.Row
        config_receipts = [
            dict(row)
            for row in connection.execute(
                "SELECT o.operation_id, o.entity_type, o.entity_uuid, o.action, o.status "
                "FROM sync_operations o JOIN users u ON u.id=o.user_id "
                "WHERE u.username=? ORDER BY o.id",
                ("joint-config-phases",),
            )
        ]
    (directory / "complete.json").write_text(
        json.dumps(
            {
                "valid": inspected.valid,
                "active_timer_count": inspected.active_timer_count,
                "protocol_version": inspected.protocol_version,
                "server_instance_id": inspected.server_instance_id,
                "sync_epoch": inspected.sync_epoch,
                "alembic_head": inspected.alembic_head,
                "row_counts": inspected.row_counts,
                "config_phase_receipts": config_receipts,
            },
            indent=2,
        )
        + "\n"
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", required=True, type=Path)
    parser.add_argument("--tls-directory", required=True, type=Path)
    args = parser.parse_args()
    serve(args.directory, args.tls_directory)

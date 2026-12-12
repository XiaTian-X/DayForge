"""Administrative storage command line entry point."""

from __future__ import annotations

import argparse
from dataclasses import asdict
import json
from pathlib import Path
from alembic.config import Config
from alembic.script import ScriptDirectory

from src.storage.sqlite_maintenance import (
    StorageValidationError,
    backfill_revision_snapshots,
    create_backup,
    inspect_database,
    restore_backup,
)
from src.storage.logical_archive import export_archive, import_archive
from src.storage.physical_backup import _formal
from src.storage.release_marker import public_uuid
from src.storage.v5_preflight import preflight_v5


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="python -m src.storage.cli")
    commands = parser.add_subparsers(dest="command", required=True)

    for name, help_text in [
        (
            "sqlite-first-install",
            "explicitly create a new protocol 5 database and material root",
        ),
        ("sqlite-verify-startup", "verify existing first-release identity and schema"),
    ]:
        setup = commands.add_parser(name, help=help_text)
        setup.add_argument("--database", type=Path, required=True)
        setup.add_argument("--asset-root", type=Path, required=True)
        if name == "sqlite-verify-startup":
            setup.add_argument("--expected-instance", required=True)
            setup.add_argument("--expected-epoch", required=True)

    root = commands.add_parser(
        "sqlite-prepare-restore-root",
        help="prepare an absent material directory for a verified restore",
    )
    root.add_argument("--asset-root", type=Path, required=True)
    root.add_argument("--expected-instance", required=True)

    backup = commands.add_parser(
        "sqlite-backup", help="create a verified SQLite backup"
    )
    backup.add_argument("--database", type=Path, required=True)
    backup.add_argument("--backup-dir", type=Path, required=True)
    backup.add_argument("--kind", choices=("scheduled", "manual"), default="scheduled")
    backup.add_argument("--asset-root", type=Path)

    restore = commands.add_parser(
        "sqlite-restore", help="restore a verified SQLite backup"
    )
    restore.add_argument("--database", type=Path, required=True)
    restore.add_argument("--backup-file", type=Path, required=True)
    restore.add_argument("--cancel-active-timers", action="store_true")
    restore.add_argument("--asset-root", type=Path)

    restore.add_argument("--expected-instance")
    restore.add_argument("--safety-backup-dir", type=Path)

    verify = commands.add_parser("sqlite-verify", help="verify a live SQLite database")
    verify.add_argument("--database", type=Path, required=True)
    verify.add_argument(
        "--asset-root",
        type=Path,
        help="paired material root, required for first-release databases",
    )

    preflight = commands.add_parser(
        "sqlite-v5-preflight",
        help="read-only empty-baseline inventory; never activates v5",
    )
    preflight.add_argument("--database", type=Path, required=True)
    preflight.add_argument("--asset-root", type=Path)

    snapshots = commands.add_parser(
        "snapshot-backfill",
        help="backfill revision snapshots from retained sync changes",
    )
    snapshots.add_argument("--database", type=Path, required=True)

    logical_export = commands.add_parser(
        "logical-export", help="create a versioned portable database archive"
    )
    logical_export.add_argument("--database-url", required=True)
    logical_export.add_argument("--output", type=Path, required=True)
    logical_export.add_argument("--asset-root", type=Path)

    logical_import = commands.add_parser(
        "logical-import",
        help="import a portable archive into an empty migrated database",
    )
    logical_import.add_argument("--database-url", required=True)
    logical_import.add_argument("--archive", type=Path, required=True)
    logical_import.add_argument("--asset-root", type=Path)
    logical_import.add_argument("--expected-instance")
    return parser


def _current_alembic_head() -> str | None:
    return ScriptDirectory.from_config(Config("alembic.ini")).get_current_head()


def main() -> int:
    args = _parser().parse_args()
    try:
        if args.command == "sqlite-prepare-restore-root":
            from src.storage.release_marker import create_restore_asset_root

            create_restore_asset_root(args.asset_root, args.expected_instance)
            return 0
        if args.command in {"sqlite-first-install", "sqlite-verify-startup"}:
            from src.storage.first_release import initialize_instance, verify_startup

            if args.command == "sqlite-first-install":
                from src.config import get_database_adapter, get_settings
                from src.storage.first_release import runtime_database_path

                settings = get_settings()
                configured = settings.model_fields_set
                if (
                    configured & {"DATABASE_URL", "SQLITE_DB_PATH"}
                    and runtime_database_path(get_database_adapter().async_url)
                    != args.database
                ):
                    raise StorageValidationError(
                        "first-install target differs from configured runtime database"
                    )
                if (
                    settings.ASSET_ROOT is not None
                    and settings.ASSET_ROOT != args.asset_root
                ):
                    raise StorageValidationError(
                        "first-install material root differs from configured runtime root"
                    )
                if settings.ENVIRONMENT.strip().lower() != "development" and not (
                    settings.ADMIN_USERNAME and settings.ADMIN_PASSWORD
                ):
                    raise StorageValidationError(
                        "production first install requires explicit administrator credentials"
                    )
                result = initialize_instance(
                    args.database,
                    args.asset_root,
                    admin_username=settings.ADMIN_USERNAME or None,
                    admin_password=settings.ADMIN_PASSWORD or None,
                )
            else:
                result = verify_startup(
                    args.database,
                    args.asset_root,
                    args.expected_instance,
                    args.expected_epoch,
                )
            print(json.dumps(asdict(result), sort_keys=True))
            return 0
        if args.command == "sqlite-v5-preflight":
            report = preflight_v5(args.database, asset_root=args.asset_root)
            print(
                json.dumps(
                    {
                        **asdict(report),
                        "empty_baseline_candidate": report.empty_baseline_candidate,
                    },
                    sort_keys=True,
                )
            )
            return 0 if report.empty_baseline_candidate else 2
        elif args.command == "sqlite-backup":
            database, manifest = create_backup(
                args.database,
                args.backup_dir,
                kind=args.kind,
                asset_root=args.asset_root,
            )
            print(f"backup={database}")
            print(f"manifest={manifest}")
        elif args.command == "sqlite-restore":
            safety, epoch = restore_backup(
                args.backup_file,
                args.database,
                cancel_active_timers=args.cancel_active_timers,
                expected_alembic_head=_current_alembic_head(),
                expected_instance_id=args.expected_instance,
                safety_backup_directory=args.safety_backup_dir,
                asset_root=args.asset_root,
            )
            print(f"pre_restore_backup={safety or ''}")
            print(f"sync_epoch={epoch}")
        elif args.command == "sqlite-verify":
            inspection = inspect_database(args.database, asset_root=args.asset_root)
            if not inspection.valid:
                raise StorageValidationError(str(inspection))
            # Only a live target has a persistent binding. Restore snapshots do not.
            if _formal(args.database.absolute()):
                from src.storage.first_release import verify_startup

                if args.asset_root is None:
                    raise StorageValidationError(
                        "first-release verification requires --asset-root"
                    )
                verify_startup(
                    args.database.absolute(),
                    args.asset_root,
                    public_uuid(inspection.server_instance_id),
                    public_uuid(inspection.sync_epoch),
                )
            print(inspection)
        elif args.command == "snapshot-backfill":
            print(f"inserted={backfill_revision_snapshots(args.database)}")
        elif args.command == "logical-export":
            print(
                f"archive={export_archive(args.database_url, args.output, asset_root=args.asset_root)}"
            )
        elif args.command == "logical-import":
            print(
                f"sync_epoch={import_archive(args.database_url, args.archive, asset_root=args.asset_root, expected_instance_id=args.expected_instance)}"
            )
    except StorageValidationError as error:
        raise SystemExit(f"storage validation failed: {error}") from error
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

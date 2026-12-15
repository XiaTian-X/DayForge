"""Versioned, database-independent logical archive using public identities."""

from __future__ import annotations

import hashlib
import json
import os
import tempfile
import zipfile
from collections.abc import Callable
from contextlib import ExitStack, contextmanager
from datetime import UTC, date, datetime, time
from decimal import Decimal
from pathlib import Path
from typing import Any
from uuid import uuid4

from sqlalchemy import (
    Boolean,
    Column,
    Date,
    DateTime,
    ForeignKey,
    MetaData,
    Numeric,
    Time,
    create_engine,
    or_,
    select,
    text,
)
from sqlalchemy.engine import Connection, Engine, make_url
from sqlalchemy.exc import SQLAlchemyError

from src.storage.release_marker import (
    APPLICATION_ID,
    MATERIAL_MARKER,
    SCHEMA_QUERY,
    check_schema,
    instance_lease,
    verify_root,
    public_uuid,
)
from src.storage.database_lease import database_lease, verify_database_pair
from src.storage.errors import StorageValidationError
from src.storage.asset_archive import ArchiveBlob, AssetArchive
from src.storage.asset_files import AssetFiles
from src.storage.asset_root import AssetRootLease, AssetRootBusy, scan_installations
from src.storage.backup_files import regular_file, publish_new
from src.storage.backup_zip import BackupZip, ZipLimits
from src.storage import logical_io
from src.storage.database_adapter import configure_sqlite_transactions
from src.v2.one_time_recovery import OneTimeRecoveryError, read_connection_history
from src.v2.count_recovery import CountRecoveryError, read_connection_count_history
from src.v2.count_policy import CountDayPolicy
from src.v2.challenge_recovery import ChallengeRecoveryError, read_connection_challenges
from src.v2.challenge_receipt_recovery import read_connection_challenge_receipts
from src.v2.errors import DomainError
from src.v2.challenge_round import Generation
from pydantic import TypeAdapter
from src.v2.asset_recovery import AssetRecoveryError, ReadyBlob, read_asset_metadata
from src.v2.object_appearance_recovery import (
    ObjectAppearanceRecoveryError,
    read_object_appearances,
)


LOGICAL_FORMAT_VERSION = 4
TABLE_ORDER = (
    "users",
    "user_profiles",
    "appearance_accounts",
    "account_icon_blobs",
    "account_icon_assets",
    "account_icon_packs",
    "account_default_packs",
    "appearance_catalog",
    "api_tokens",
    "households",
    "household_memberships",
    "client_devices",
    "user_sync_policies",
    "plan_nodes",
    "goal_details",
    "activity_details",
    "activity_challenge_rounds",
    "activity_challenge_heads",
    "plan_node_appearances",
    "tracked_metrics",
    "metric_appearances",
    "activity_metric_links_v2",
    "activity_events",
    "activity_count_days",
    "activity_challenge_event_bindings",
    "metric_observations",
    "timer_sessions",
    "activity_challenge_timer_bindings",
    "timer_segments",
    "timer_commands",
    "duration_day_allocations",
    "sync_operations",
    "entity_revision_snapshots",
)
TRANSPORT_TABLES = ("sync_changes", "sync_cursors")


@contextmanager
def _archive_errors():
    try:
        yield
    except (ValueError, OSError, SQLAlchemyError) as error:
        raise StorageValidationError(
            "logical archive validation or I/O failed"
        ) from error


def _canonical(value: Any) -> Any:
    if isinstance(value, datetime):
        normalized = value if value.tzinfo else value.replace(tzinfo=UTC)
        return normalized.astimezone(UTC).isoformat().replace("+00:00", "Z")
    if isinstance(value, (date, time)):
        return value.isoformat()
    if isinstance(value, Decimal):
        return format(value, "f")
    if isinstance(value, bytes):
        raise StorageValidationError(
            "binary database values are not supported by logical archives"
        )
    return value


def _json_line(value: dict[str, Any]) -> bytes:
    return (
        json.dumps(
            value,
            ensure_ascii=False,
            separators=(",", ":"),
            sort_keys=True,
            allow_nan=False,
        )
        + "\n"
    ).encode("utf-8")


def _digest(content: bytes) -> str:
    return hashlib.sha256(content).hexdigest()


def _reflect(engine: Engine) -> MetaData:
    metadata = MetaData()
    metadata.reflect(bind=engine)
    missing = {"server_instances", "users"} - set(metadata.tables)
    if missing:
        raise StorageValidationError(
            f"database is missing required tables: {sorted(missing)}"
        )
    return metadata


def _source_rows(
    connection: Connection, metadata: MetaData
) -> dict[str, list[dict[str, Any]]]:
    names = ["server_instances", *TABLE_ORDER]
    result = {}
    budget = logical_io.Budget()
    for name in names:
        if name not in metadata.tables:
            continue
        records = []
        for row in connection.execute(select(metadata.tables[name])):
            value = dict(row._mapping)
            encoded = _json_line({key: _canonical(item) for key, item in value.items()})
            logical_io.json_object(encoded, limit=logical_io.RECORD_LIMIT)
            budget.consume(len(encoded), 1)
            records.append(value)
        result[name] = records
    return result


def _identity_key(
    table: str,
    row: dict[str, Any],
    primary_keys: dict[tuple[str, Any], str],
    *,
    format_version: int = LOGICAL_FORMAT_VERSION,
) -> str:
    if table == "server_instances":
        return "singleton"
    if row.get("public_id") is not None:
        # Public domain UUIDs are unique within an owner, not across accounts.
        # v1 is retained only to verify/import existing unambiguous archives.
        if format_version >= 2 and "owner_user_id" in row:
            try:
                owner = primary_keys[("users", row["owner_user_id"])]
            except KeyError as error:
                raise StorageValidationError(
                    f"unresolved source owner reference in {table}"
                ) from error
            return f"owner:{owner}:{row['public_id']}"
        return str(row["public_id"])
    if table == "api_tokens":
        return str(row["token_hash"])
    if table in {
        "user_profiles",
        "user_sync_policies",
        "appearance_accounts",
        "account_default_packs",
    }:
        return f"user:{primary_keys[('users', row['user_id'])]}"
    if table in {"account_icon_blobs", "account_icon_packs", "appearance_catalog"}:
        owner = primary_keys[("users", row["owner_user_id"])]
        if table == "account_icon_blobs":
            return f"owner:{owner}:sha256:{row['sha256']}"
        if table == "account_icon_packs":
            return f"owner:{owner}:pack:{row['pack_uuid']}:{row['revision']}"
        return f"owner:{owner}:sequence:{row['sequence']}"
    if table in {"goal_details", "activity_details", "plan_node_appearances"}:
        return f"node:{primary_keys[('plan_nodes', row['node_id'])]}"
    if table == "metric_appearances":
        return f"metric:{primary_keys[('tracked_metrics', row['metric_id'])]}"
    if table == "timer_segments":
        return (
            f"{primary_keys[('timer_sessions', row['session_id'])]}:{row['sequence']}"
        )
    if table == "timer_commands":
        return (
            f"{primary_keys[('client_devices', row['device_id'])]}:{row['command_id']}"
        )
    if table == "duration_day_allocations":
        return f"{primary_keys[('activity_events', row['activity_event_id'])]}:{row['local_date']}"
    if table == "activity_count_days":
        return f"{primary_keys[('plan_nodes', row['activity_node_id'])]}:count-day:{row['local_date']}"
    if table == "activity_challenge_heads":
        return f"{primary_keys[('plan_nodes', row['activity_node_id'])]}:challenge-head"
    if table == "activity_challenge_event_bindings":
        return f"{primary_keys[('activity_events', row['event_id'])]}:challenge-birth"
    if table == "activity_challenge_timer_bindings":
        return f"{primary_keys[('timer_sessions', row['session_id'])]}:challenge-birth"
    if table == "sync_operations":
        return f"{primary_keys[('client_devices', row['device_id'])]}:{row['operation_id']}"
    if table == "entity_revision_snapshots":
        owner = primary_keys[("users", row["owner_user_id"])]
        return f"{owner}:{row['entity_type']}:{row['entity_uuid']}:{row['revision']}"
    raise StorageValidationError(f"archive has no logical key for table {table}")


def _build_primary_keys(
    metadata: MetaData,
    rows: dict[str, list[dict[str, Any]]],
    *,
    format_version: int = LOGICAL_FORMAT_VERSION,
) -> dict[tuple[str, Any], str]:
    identities: dict[tuple[str, Any], str] = {}
    for table_name in ("server_instances", *TABLE_ORDER):
        table = metadata.tables.get(table_name)
        if table is None:
            continue
        primary_columns = list(table.primary_key.columns)
        seen: set[str] = set()
        for row in rows.get(table_name, []):
            key = _identity_key(
                table_name, row, identities, format_version=format_version
            )
            if key in seen:
                raise StorageValidationError(f"duplicate logical key in {table_name}")
            seen.add(key)
            if len(primary_columns) == 1:
                identities[(table_name, row[primary_columns[0].name])] = key
    return identities


def _archive_reference(column: Column) -> ForeignKey | None:
    """Resolve a logical identity, not an arbitrary member of ownership FKs.

    An owner column may reference users.id and also participate in composite
    ownership constraints. Only the scalar primary identity can be represented
    by the archive's single $ref. Reject genuinely ambiguous/unsupported shapes
    instead of relying on set iteration order.
    """
    candidates = {
        (foreign.column.table.name, foreign.column.name): foreign
        for foreign in column.foreign_keys
        if foreign.column.primary_key
        and len(foreign.column.table.primary_key.columns) == 1
    }
    if len(candidates) == 1:
        return next(iter(candidates.values()))
    if column.foreign_keys:
        raise StorageValidationError(
            f"unsupported or ambiguous identity reference: {column.table.name}.{column.name}"
        )
    return None


def _portable_collections(
    connection: Connection,
    metadata: MetaData,
    *,
    format_version: int = LOGICAL_FORMAT_VERSION,
) -> tuple[dict[str, bytes], dict[str, Any]]:
    rows = _source_rows(connection, metadata)
    identities = _build_primary_keys(metadata, rows, format_version=format_version)
    collections: dict[str, bytes] = {}
    budget = logical_io.Budget()
    identity_row = rows["server_instances"]
    if len(identity_row) != 1:
        raise StorageValidationError("logical archive requires one server identity")
    for table_name in ("server_instances", *TABLE_ORDER):
        table = metadata.tables.get(table_name)
        if table is None:
            continue
        records: list[dict[str, Any]] = []
        for row in rows.get(table_name, []):
            key = _identity_key(
                table_name, row, identities, format_version=format_version
            )
            data: dict[str, Any] = {}
            for column in table.columns:
                if column.name == "id" and column.primary_key:
                    continue
                if table_name == "server_instances" and column.name == "sync_epoch":
                    continue
                value = row[column.name]
                foreign_key = _archive_reference(column)
                if value is not None and foreign_key is not None:
                    referenced_table = foreign_key.column.table.name
                    try:
                        referenced_key = identities[(referenced_table, value)]
                    except KeyError as error:
                        raise StorageValidationError(
                            f"unresolved source reference {table_name}.{column.name}={value}"
                        ) from error
                    data[column.name] = {
                        "$ref": referenced_table,
                        "key": referenced_key,
                    }
                else:
                    data[column.name] = _canonical(value)
            records.append({"key": key, "data": data})
        records.sort(key=lambda item: item["key"])
        pieces = []
        size = 0
        for record in records:
            line = _json_line(record)
            logical_io.json_object(line, limit=logical_io.RECORD_LIMIT)
            size += len(line)
            if size > logical_io.COLLECTION_LIMIT:
                raise StorageValidationError("logical collection exceeds byte budget")
            budget.consume(len(line), 1)
            pieces.append(line)
        collections[table_name] = b"".join(pieces)
    return collections, identity_row[0]


def _sqlite_target(database_url: str) -> Path | None:
    url = make_url(database_url)
    if url.get_backend_name() != "sqlite":
        return None
    if (
        not url.database
        or url.database == ":memory:"
        or url.database.startswith("file:")
        or url.query
    ):
        raise StorageValidationError(
            "maintenance requires an explicit local SQLite filename"
        )
    target = Path(url.database).absolute()
    return target


def _archive_engine(database_url: str) -> Engine:
    engine = create_engine(database_url, future=True)
    if engine.dialect.name == "sqlite":
        configure_sqlite_transactions(engine)
    return engine


def _validate_one_time_history(connection: Connection, metadata: MetaData) -> None:
    details = metadata.tables.get("activity_details")
    if details is None or "one_time_version" not in details.c:
        return  # Matching pre-v5 schema has no projection to recover or infer.
    try:
        read_connection_history(connection)
    except OneTimeRecoveryError as error:
        raise StorageValidationError(f"invalid one-time history: {error}") from error


def _validate_count_history(connection: Connection, metadata: MetaData) -> None:
    if "activity_count_days" not in metadata.tables:
        return  # Matching older schema has no captured counting evidence.
    try:
        read_connection_count_history(connection)
    except CountRecoveryError as error:
        raise StorageValidationError(f"invalid count history: {error}") from error


def _validate_challenges(
    connection: Connection, metadata: MetaData, *, formal: bool
) -> None:
    if "activity_challenge_rounds" not in metadata.tables:
        return  # Older matching schema cannot contain a non-baseline round.
    try:
        read_connection_challenges(connection)
        read_connection_challenge_receipts(connection, require_complete=formal)
    except ChallengeRecoveryError as error:
        raise StorageValidationError(f"invalid challenge history: {error}") from error
    except DomainError as error:
        raise StorageValidationError(
            f"invalid challenge receipt: {error.code}"
        ) from error


def _validate_hierarchy(connection: Connection, metadata: MetaData) -> None:
    nodes = metadata.tables.get("plan_nodes")
    if nodes is None:
        return
    parent = nodes.alias("parent")
    invalid = connection.execute(
        select(nodes.c.id)
        .join(parent, nodes.c.parent_node_id == parent.c.id)
        .where(
            or_(
                nodes.c.node_kind != "activity",
                parent.c.node_kind != "goal",
                parent.c.parent_node_id.is_not(None),
                nodes.c.owner_user_id != parent.c.owner_user_id,
            )
        )
        .limit(1)
    ).first()
    if invalid is not None:
        raise StorageValidationError(
            "logical archive violates the single-parent hierarchy"
        )


def _validate_appearance(
    connection: Connection,
    metadata: MetaData,
    *,
    verify_assets: Callable[[tuple[ArchiveBlob, ...]], None] | None = None,
) -> None:
    if "appearance_accounts" not in metadata.tables:
        return
    try:

        def verify(values: tuple[ReadyBlob, ...]) -> None:
            users = metadata.tables["users"]
            owners = {
                user_id: public_id
                for user_id, public_id in connection.execute(
                    select(users.c.id, users.c.public_id)
                )
            }
            try:
                entries = tuple(
                    ArchiveBlob(owners[item.owner_user_id], item.blob, item.profile)
                    for item in values
                )
            except (KeyError, ValueError) as error:
                raise AssetRecoveryError(
                    "invalid appearance public ownership"
                ) from error
            if verify_assets is not None:
                verify_assets(entries)

        read_asset_metadata(
            lambda statement: [
                dict(row) for row in connection.execute(text(statement)).mappings()
            ],
            verify_ready=verify if verify_assets is not None else None,
            include_default_packs="account_default_packs" in metadata.tables,
        )
    except AssetRecoveryError as error:
        raise StorageValidationError(f"invalid appearance metadata: {error}") from error
    if "plan_node_appearances" in metadata.tables:
        try:
            read_object_appearances(
                lambda statement: [
                    dict(row) for row in connection.execute(text(statement)).mappings()
                ]
            )
        except ObjectAppearanceRecoveryError as error:
            raise StorageValidationError(
                f"invalid object appearance: {error}"
            ) from error


@_archive_errors()
def export_archive(
    database_url: str, archive_path: Path, *, asset_root: Path | None = None
) -> Path:
    engine = _archive_engine(database_url)
    try:
        metadata = _reflect(engine)
        with engine.connect() as connection:
            has_active_timers = False
            if "timer_sessions" in metadata.tables:
                timer = metadata.tables["timer_sessions"]
                has_active_timers = bool(
                    connection.execute(
                        select(timer.c.id).where(
                            timer.c.state.in_(("running", "paused"))
                        )
                    ).first()
                )
            if has_active_timers:
                raise StorageValidationError(
                    "logical export requires a maintenance window without active timers"
                )
            # Bound source collections before the complete graph validators
            # materialize their own views of this same read snapshot.
            collections, identity = _portable_collections(connection, metadata)
            _validate_hierarchy(connection, metadata)
            _validate_one_time_history(connection, metadata)
            _validate_count_history(connection, metadata)
            formal = (
                connection.dialect.name == "sqlite"
                and connection.exec_driver_sql("PRAGMA application_id").scalar_one()
                == APPLICATION_ID
            )
            _validate_challenges(connection, metadata, formal=formal)
            entries: list[ArchiveBlob] = []
            _validate_appearance(
                connection,
                metadata,
                verify_assets=entries.extend if asset_root is not None else None,
            )
            if formal:
                check_schema(connection.exec_driver_sql(SCHEMA_QUERY))
                target = _sqlite_target(database_url)
                if target is None or asset_root is None:
                    raise StorageValidationError(
                        "paired first-release export target required"
                    )
                verify_database_pair(target, asset_root, identity["instance_uuid"])
                if identity["protocol_version"] != 5:
                    raise StorageValidationError(
                        "first-release archive protocol mismatch"
                    )
            alembic_head = (
                connection.execute(
                    select(metadata.tables["alembic_version"].c.version_num)
                ).scalar_one()
                if "alembic_version" in metadata.tables
                else None
            )
            if (
                alembic_head == "000000000010"
                and "account_default_packs" not in collections
            ):
                raise StorageValidationError("missing account default pack table")
    finally:
        engine.dispose()

    manifest = {
        "format_version": 5 if formal else LOGICAL_FORMAT_VERSION,
        "created_at": datetime.now(UTC).isoformat().replace("+00:00", "Z"),
        "alembic_head": alembic_head,
        "server_instance_id": identity["instance_uuid"],
        "source_sync_epoch": identity["sync_epoch"],
        "collections": {
            name: {
                "file": f"collections/{name}.jsonl",
                "rows": content.count(b"\n"),
                "sha256": _digest(content),
            }
            for name, content in collections.items()
        },
    }
    manifest_data = (
        json.dumps(
            manifest, ensure_ascii=False, indent=2, sort_keys=True, allow_nan=False
        )
        + "\n"
    ).encode("utf-8")
    logical_io.json_object(manifest_data, limit=logical_io.MANIFEST_LIMIT)
    if len(entries) + len(collections) + 1 > ZipLimits().entries:
        raise StorageValidationError("logical archive exceeds entry budget")
    archive_path = archive_path.absolute()
    archive_path.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary_name = tempfile.mkstemp(
        prefix=f".{archive_path.name}.", suffix=".incomplete", dir=archive_path.parent
    )
    os.close(descriptor)
    temporary = Path(temporary_name)
    try:
        with zipfile.ZipFile(
            temporary, "w", compression=zipfile.ZIP_DEFLATED
        ) as archive:
            archive.writestr("manifest.json", manifest_data)
            for name, content in collections.items():
                archive.writestr(f"collections/{name}.jsonl", content)
            if entries:
                assert asset_root is not None
                files = AssetFiles(asset_root)
                for entry in entries:
                    archive.writestr(
                        entry.name,
                        files.read(entry.owner_public_id, entry.blob, entry.profile),
                    )
        with _open_archive(temporary) as (
            _,
            saved_manifest,
            saved_collections,
            saved_names,
            source,
        ):
            if saved_manifest != manifest or set(saved_collections) != set(collections):
                raise StorageValidationError("logical archive readback mismatch")
            AssetArchive(source, entries, additional_names=saved_names).verify()
        publish_new(temporary, archive_path)
    finally:
        temporary.unlink(missing_ok=True)
    return archive_path


@contextmanager
def _open_archive(archive_path: Path):
    try:
        with regular_file(archive_path) as source:
            archive = BackupZip(source)
            manifest, collections, names = logical_io.read_collections(
                archive, frozenset(("server_instances", *TABLE_ORDER))
            )
            yield archive, manifest, collections, names, source
    except (ValueError, OSError) as error:
        raise StorageValidationError(
            "logical archive validation or I/O failed"
        ) from error


def _coerce(column, value: Any) -> Any:
    if value is None:
        return None
    if isinstance(column.type, DateTime):
        return datetime.fromisoformat(str(value).replace("Z", "+00:00"))
    if isinstance(column.type, Date) and not isinstance(column.type, DateTime):
        return date.fromisoformat(str(value))
    if isinstance(column.type, Time):
        return time.fromisoformat(str(value))
    if isinstance(column.type, Numeric):
        return Decimal(str(value))
    if isinstance(column.type, Boolean):
        return bool(value)
    return value


def _insert_collection(
    connection: Connection,
    table,
    records: list[dict[str, Any]],
    target_keys: dict[tuple[str, str], Any],
) -> None:
    pending = list(records)
    while pending:
        deferred: list[dict[str, Any]] = []
        progressed = False
        for record in pending:
            if table.name == "activity_challenge_rounds":
                try:
                    TypeAdapter(Generation).validate_python(
                        record["data"]["generation"]
                    )
                except (ValueError, KeyError, TypeError) as error:
                    raise StorageValidationError(
                        "invalid challenge history in logical archive"
                    ) from error
            if table.name == "activity_count_days":
                # Validate before generic SQL coercion: bool("false") would otherwise
                # turn a malformed archive into a different, apparently valid rule.
                try:
                    CountDayPolicy.model_validate(
                        {
                            "target_value": record["data"]["target_value"],
                            "is_countdown": record["data"]["is_countdown"],
                        }
                    )
                except (ValueError, KeyError, TypeError) as error:
                    raise StorageValidationError(
                        "invalid count history in logical archive"
                    ) from error
            values: dict[str, Any] = {}
            unresolved = False
            for name, value in record["data"].items():
                if name not in table.c:
                    raise StorageValidationError(
                        f"unknown logical column in {table.name}"
                    )
                if isinstance(value, dict) and set(value) == {"$ref", "key"}:
                    if type(value["$ref"]) is not str or type(value["key"]) is not str:
                        raise StorageValidationError(
                            "invalid logical identity reference"
                        )
                    reference = (value["$ref"], value["key"])
                    if reference not in target_keys:
                        unresolved = True
                        break
                    value = target_keys[reference]
                values[name] = _coerce(table.c[name], value)
            if unresolved:
                deferred.append(record)
                continue
            result = connection.execute(table.insert().values(**values))
            primary_columns = list(table.primary_key.columns)
            if len(primary_columns) != 1:
                raise StorageValidationError(
                    f"unsupported composite primary key in {table.name}"
                )
            primary_name = primary_columns[0].name
            primary_value = values.get(primary_name)
            if primary_value is None:
                inserted_key = result.inserted_primary_key
                if inserted_key is None or inserted_key[0] is None:
                    raise StorageValidationError(
                        f"missing inserted primary key in {table.name}"
                    )
                primary_value = inserted_key[0]
            target_keys[(table.name, record["key"])] = primary_value
            progressed = True
        if not progressed and deferred:
            sample = deferred[0]
            raise StorageValidationError(
                f"unresolved target reference while importing {table.name}/{sample['key']}"
            )
        pending = deferred


def _check_head(
    connection: Connection, metadata: MetaData, manifest: dict[str, Any]
) -> None:
    if manifest.get("alembic_head") is None or "alembic_version" not in metadata.tables:
        raise StorageValidationError("logical archive requires a matching Alembic head")
    target_head = connection.execute(
        select(metadata.tables["alembic_version"].c.version_num)
    ).scalar_one()
    if target_head != manifest["alembic_head"]:
        raise StorageValidationError("target Alembic head differs from the archive")


def _import_records(
    connection: Connection,
    metadata: MetaData,
    manifest: dict[str, Any],
    collections: dict[str, list[dict[str, Any]]],
    new_epoch: str,
    *,
    verify_assets: Callable[[tuple[ArchiveBlob, ...]], None] | None = None,
) -> None:
    _check_head(connection, metadata, manifest)
    if (
        manifest["alembic_head"] == "000000000010"
        and "account_default_packs" not in metadata.tables
    ):
        raise StorageValidationError("missing account default pack table")
    expected = {"server_instances"} | (set(TABLE_ORDER) & metadata.tables.keys())
    if collections.keys() != expected:
        raise StorageValidationError(
            "logical collection set differs from target schema"
        )
    for name in (*TABLE_ORDER, *TRANSPORT_TABLES):
        if name in metadata.tables:
            count = connection.execute(select(metadata.tables[name])).first()
            if count is not None:
                raise StorageValidationError(f"target table is not empty: {name}")

    server_records = collections.get("server_instances", [])
    if len(server_records) != 1:
        raise StorageValidationError("archive must contain one server identity")
    server = metadata.tables["server_instances"]
    if not server_records[0]["data"].keys() <= set(server.c.keys()):
        raise StorageValidationError("unknown logical server column")
    server_values = {
        name: _coerce(server.c[name], value)
        for name, value in server_records[0]["data"].items()
    }
    server_values["sync_epoch"] = new_epoch
    existing = connection.execute(select(server.c.id).where(server.c.id == 1)).first()
    if existing:
        connection.execute(
            server.update().where(server.c.id == 1).values(**server_values)
        )
    else:
        connection.execute(server.insert().values(id=1, **server_values))

    target_keys: dict[tuple[str, str], Any] = {("server_instances", "singleton"): 1}
    for name in TABLE_ORDER:
        if name in collections:
            if name not in metadata.tables:
                raise StorageValidationError(
                    f"target schema has no collection table {name}"
                )
            _insert_collection(
                connection,
                metadata.tables[name],
                collections[name],
                target_keys,
            )
    _validate_one_time_history(connection, metadata)
    _validate_count_history(connection, metadata)
    _validate_challenges(connection, metadata, formal=manifest["format_version"] == 5)
    _validate_hierarchy(connection, metadata)
    _validate_appearance(connection, metadata, verify_assets=verify_assets)
    for name in TRANSPORT_TABLES:
        if name in metadata.tables:
            connection.execute(metadata.tables[name].delete())
    if connection.dialect.name == "sqlite":
        connection.exec_driver_sql(
            "DELETE FROM sqlite_sequence WHERE name IN ('sync_changes','sync_cursors')"
        )
    rebuilt, _ = _portable_collections(
        connection, metadata, format_version=manifest["format_version"]
    )
    for name, specification in manifest["collections"].items():
        content = rebuilt.get(name)
        if content is None or _digest(content) != specification["sha256"]:
            raise StorageValidationError(
                f"post-import logical verification failed: {name}"
            )

    if collections["server_instances"][0]["data"].get("instance_uuid") != manifest.get(
        "server_instance_id"
    ):
        raise StorageValidationError("logical server identity mismatch")
    if "timer_sessions" in metadata.tables:
        timer = metadata.tables["timer_sessions"]
        if (
            connection.execute(
                select(timer.c.id).where(timer.c.state.in_(("running", "paused")))
            ).first()
            is not None
        ):
            raise StorageValidationError("logical import cannot resume active timers")


def _install_archive(
    assets: AssetArchive, entries: list[ArchiveBlob], files: AssetFiles
) -> None:
    from io import BytesIO

    expected = {entry.name: entry for entry in entries}
    receipts = scan_installations(files)
    for receipt in receipts:
        entry = ArchiveBlob(receipt.owner_public_id, receipt.blob, receipt.profile)
        if expected.get(entry.name) != entry:
            raise StorageValidationError(
                "unrelated appearance installation requires recovery first"
            )
    for receipt in receipts:
        files.finish(receipt)
    for entry in entries:
        with BytesIO(assets.read(entry.name)) as source:
            receipt = files.publish(entry.owner_public_id, source, entry.blob)
        files.finish(receipt)


@_archive_errors()
def import_archive(
    database_url: str,
    archive_path: Path,
    *,
    asset_root: Path | None = None,
    expected_instance_id: str | None = None,
) -> str:
    with (
        _open_archive(archive_path.absolute()) as (
            _,
            manifest,
            collections,
            names,
            source,
        ),
        ExitStack() as stack,
    ):
        target = _sqlite_target(database_url)
        lock = None
        formal = manifest["format_version"] == 5
        paired_root = asset_root is not None and os.path.lexists(
            asset_root / MATERIAL_MARKER
        )
        if formal or paired_root or expected_instance_id is not None:
            if not formal or public_uuid(expected_instance_id) != manifest.get(
                "server_instance_id"
            ):
                raise StorageValidationError(
                    "logical restore requires the retained first-release identity"
                )
            if asset_root is None:
                raise StorageValidationError("a paired formal restore root is required")
            if target is None or not target.is_file() or target.stat().st_nlink != 1:
                raise StorageValidationError(
                    "formal logical restore requires an existing regular migrated SQLite target"
                )
            verify_root(asset_root, public_uuid(expected_instance_id))
            lock = stack.enter_context(database_lease(target, allow_create=True))
            stack.enter_context(instance_lease(asset_root))
            if lock.bound:
                lock.pair(asset_root, public_uuid(expected_instance_id))
            verify_root(asset_root, public_uuid(expected_instance_id))
            public_uuid(manifest.get("source_sync_epoch"))
            records = collections.get("server_instances", [])
            if (
                len(records) != 1
                or records[0]["data"].get("protocol_version") != 5
                or records[0]["data"].get("instance_uuid") != expected_instance_id
            ):
                raise StorageValidationError("first-release archive identity mismatch")

        elif target is not None:
            lock = stack.enter_context(database_lease(target, allow_create=True))
            lock.require_legacy()
        engine = _archive_engine(database_url)
        stack.callback(engine.dispose)
        metadata = _reflect(engine)

        def guard_target(connection: Connection) -> None:
            if connection.dialect.name != "sqlite":
                if formal:
                    raise StorageValidationError("formal restore requires SQLite")
                return
            current = connection.exec_driver_sql("PRAGMA application_id").scalar_one()
            if formal:
                if current != 0:
                    raise StorageValidationError(
                        "formal logical restore requires a fresh migrated destination"
                    )
                check_schema(connection.exec_driver_sql(SCHEMA_QUERY))
            elif current == APPLICATION_ID:
                raise StorageValidationError(
                    "legacy archives cannot replace a first-release instance"
                )

        new_epoch = str(uuid4())
        entries: list[ArchiveBlob] = []
        verifier = entries.extend if manifest["format_version"] >= 3 else None
        # Validate the full graph with the real target schema, always rollback.
        # No file I/O or root cleanup is allowed while this transaction is open.
        with engine.connect() as connection:
            with connection.begin() as transaction:
                guard_target(connection)
                _import_records(
                    connection,
                    metadata,
                    manifest,
                    collections,
                    new_epoch,
                    verify_assets=verifier,
                )
                transaction.rollback()
        assets = AssetArchive(source, entries, additional_names=names)
        assets.verify()
        if formal:
            assert lock is not None and asset_root is not None
            lock.pair(asset_root, public_uuid(expected_instance_id), initialize=True)
        if entries and asset_root is None:
            raise StorageValidationError("appearance restore requires an asset root")
        if asset_root is not None:
            lease = AssetRootLease(asset_root)
            try:
                lease.acquire()
            except AssetRootBusy as error:
                raise StorageValidationError(
                    "appearance root is in use; stop the service before import"
                ) from error
            stack.callback(lease.release)
            _install_archive(assets, entries, AssetFiles(asset_root))

        def same_entries(values: tuple[ArchiveBlob, ...]) -> None:
            if {item.name: item for item in values} != {
                item.name: item for item in entries
            }:
                raise StorageValidationError(
                    "appearance snapshot changed during import"
                )

        # The empty target/schema checks and all graph/hash validation run again.
        # Already durable immutable files survive a failed DB commit for retry.
        with engine.begin() as connection:
            guard_target(connection)
            _import_records(
                connection,
                metadata,
                manifest,
                collections,
                new_epoch,
                verify_assets=same_entries if verifier is not None else None,
            )
            if formal:
                connection.exec_driver_sql(f"PRAGMA application_id={APPLICATION_ID}")
        return new_epoch

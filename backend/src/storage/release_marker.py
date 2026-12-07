"""On-disk identity for first-release SQLite and its paired material root."""

from __future__ import annotations

from contextlib import contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path
import stat
from uuid import UUID, uuid4

from src.storage.errors import StorageValidationError
from src.storage.asset_files import _root_directory
from src.storage.backup_files import sync_directory

APPLICATION_ID = 0x44464735  # SQLite header application_id, ASCII DFG5.
MATERIAL_MARKER = ".dayforge-instance-v1"
CAPABILITY = "dayforge_first_release_v1"


# Exact SQLite DDL (tables, constraints, indexes, triggers) at pinned Alembic head.
# An intentional schema change must review and update both pins.
SCHEMA_SHA256 = "01ceeb6e1c69d816742f98b69f942bab72dc8c5e3e95d170367bf43d225a247c"
SCHEMA_QUERY = (
    "SELECT type,name,tbl_name,sql FROM sqlite_schema "
    "WHERE name NOT GLOB 'sqlite_*' ORDER BY type,name"
)


def check_schema(rows) -> None:
    contents = json.dumps([tuple(row) for row in rows], separators=(",", ":")).encode(
        "ascii"
    )
    if hashlib.sha256(contents).hexdigest() != SCHEMA_SHA256:
        raise StorageValidationError("first-release schema mismatch")


def verified_root_binding(root: Path, expected_instance_id: str) -> bytes:
    check_path(root)
    with _root_directory(root) as directory:
        binding = read_root_binding(directory)
    if binding[:36].decode("ascii") != public_uuid(expected_instance_id):
        raise StorageValidationError("material root belongs to a different instance")
    return binding


def verify_root(root: Path | None, expected_instance_id: str) -> None:
    if root is None:
        raise StorageValidationError("a paired first-release material root is required")
    verified_root_binding(root, expected_instance_id)


@contextmanager
def instance_lease(root: Path):
    """Exclude service/restore overlap even if the separate material worker is unavailable."""
    check_path(root)
    with _root_directory(root) as directory:
        fd = os.open(
            MATERIAL_MARKER, os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory
        )
        try:
            st = os.fstat(fd)
            if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1 or st.st_size != 74:
                raise StorageValidationError("invalid first-release material identity")
            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError as error:
                raise StorageValidationError(
                    "first-release instance is already in use"
                ) from error
            yield
        finally:
            os.close(fd)


def public_uuid(value: object) -> str:
    if not isinstance(value, str):
        raise StorageValidationError("expected a canonical public UUID")
    try:
        if str(UUID(value)) == value:
            return value
    except ValueError:
        pass
    raise StorageValidationError("expected a canonical public UUID")


def read_root_binding(directory: int) -> bytes:
    fd = os.open(
        MATERIAL_MARKER, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory
    )
    with os.fdopen(fd, "rb") as stream:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1 or st.st_size != 74:
            raise StorageValidationError("invalid first-release material identity")
        data = stream.read(75)
        if (
            not data.isascii()
            or len(data) != 74
            or data[36:37] != b"\n"
            or data[-1:] != b"\n"
        ):
            raise StorageValidationError("invalid first-release material identity")
        public_uuid(data[:36].decode("ascii"))
        public_uuid(data[37:73].decode("ascii"))
        return data


def read_root_identity(directory: int) -> str:
    return read_root_binding(directory)[:36].decode("ascii")


def check_path(path: Path) -> None:
    if not path.is_absolute() or path == Path("/") or path.resolve() != path:
        raise StorageValidationError("an absolute, unlinked storage path is required")


def create_restore_asset_root(asset_root: Path, expected_instance_id: str) -> None:
    """Create an absent material root using the independently retained source UUID."""
    payload = f"{public_uuid(expected_instance_id)}\n{uuid4()}\n".encode("ascii")
    check_path(asset_root)
    try:
        asset_root.mkdir(mode=0o700)
    except FileExistsError as error:
        raise StorageValidationError("material root already exists") from error
    with _root_directory(asset_root) as root:
        descriptor = os.open(
            MATERIAL_MARKER,
            os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
            mode=0o600,
            dir_fd=root,
        )
        with os.fdopen(descriptor, "wb") as stream:
            stream.write(payload)
            stream.flush()
            os.fsync(stream.fileno())
        os.fsync(root)
    sync_directory(asset_root.parent)

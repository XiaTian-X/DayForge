"""Persistent per-target exclusion across replacement of the SQLite file.

The filename mirrors the SQLite basename on the same filesystem so filesystem
case and Unicode aliases resolve to the same lock. Never unlink these files.
"""

from contextlib import ExitStack, contextmanager
from dataclasses import dataclass
import fcntl
import os
from pathlib import Path
import stat

from src.storage.asset_files import _root_directory
from src.storage.errors import StorageValidationError
from src.storage.release_marker import check_path, verified_root_binding


LOCK_DIRECTORY = ".dayforge-db-targets"


@contextmanager
def _directory(database: Path, create: bool):
    check_path(database)
    if LOCK_DIRECTORY in database.parts or database.name.endswith(
        ("-wal", "-shm", "-journal")
    ):
        raise StorageValidationError("reserved database lease directory")
    with _root_directory(database.parent) as parent:
        if create:
            try:
                os.mkdir(LOCK_DIRECTORY, mode=0o700, dir_fd=parent)
            except FileExistsError:
                pass
            # Also persist a directory another interrupted creator may have left.
            os.fsync(parent)
        directory = os.open(
            LOCK_DIRECTORY, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=parent
        )
        try:
            yield directory
        finally:
            os.close(directory)


def _check_regular(fd: int) -> None:
    info = os.fstat(fd)
    if (
        not stat.S_ISREG(info.st_mode)
        or info.st_nlink != 1
        or info.st_size not in {0, 74}
    ):
        raise StorageValidationError("invalid database target lease")


@dataclass(frozen=True)
class DatabaseLease:
    fd: int

    def pair(
        self, root: Path, expected_instance: str, *, initialize: bool = False
    ) -> None:
        binding = verified_root_binding(root, expected_instance)
        raw = os.pread(self.fd, 75, 0)
        if raw == binding:
            if initialize:
                os.fsync(self.fd)
            return
        if raw or not initialize:
            raise StorageValidationError(
                "database target and material root are not paired"
            )
        if os.pwrite(self.fd, binding, 0) != len(binding):
            raise StorageValidationError("incomplete database target binding")
        os.fsync(self.fd)

    @property
    def bound(self) -> bool:
        return bool(os.fstat(self.fd).st_size)

    def require_legacy(self) -> None:
        if os.fstat(self.fd).st_size:
            raise StorageValidationError(
                "legacy operation cannot replace a first-release target"
            )


@contextmanager
def database_lease(database: Path, *, allow_create: bool = False, fresh: bool = False):
    with ExitStack() as stack:
        try:
            directory = stack.enter_context(_directory(database, allow_create))
            flags = os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK
            created = False
            if allow_create:
                try:
                    fd = os.open(
                        database.name,
                        flags | os.O_CREAT | os.O_EXCL,
                        0o600,
                        dir_fd=directory,
                    )
                except FileExistsError:
                    if fresh:
                        raise StorageValidationError(
                            "database target is already reserved"
                        )
                    fd = os.open(database.name, flags, dir_fd=directory)
                else:
                    created = True
            else:
                fd = os.open(database.name, flags, dir_fd=directory)
            stack.callback(os.close, fd)
            _check_regular(fd)
            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError as error:
                raise StorageValidationError(
                    "database target is already in use"
                ) from error
            if created:
                os.fsync(fd)
                os.fsync(directory)
        except OSError as error:
            raise StorageValidationError(
                "cannot acquire the database target lease"
            ) from error
        yield DatabaseLease(fd)


def has_target_lease(database: Path) -> bool:
    return os.path.lexists(database.parent / LOCK_DIRECTORY / database.name)


def verify_database_pair(database: Path, root: Path, expected_instance: str) -> None:
    try:
        with _directory(database, False) as directory:
            fd = os.open(
                database.name,
                os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
                dir_fd=directory,
            )
            try:
                _check_regular(fd)
                DatabaseLease(fd).pair(root, expected_instance)
            finally:
                os.close(fd)
    except OSError as error:
        raise StorageValidationError("cannot verify database target binding") from error

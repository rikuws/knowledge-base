from __future__ import annotations

import asyncio
import datetime
import os
import pathlib
import stat
from dataclasses import dataclass

from cocoindex.connectors.localfs import FilePath
from cocoindex.resources.file import FileLike, FileMetadata, FilePathMatcher

from .models import (
    DEFAULT_MAXIMUM_DIRECTORY_COUNT,
    DEFAULT_MAXIMUM_FILE_BYTES,
    DEFAULT_MAXIMUM_FILE_COUNT,
    DEFAULT_MAXIMUM_TOTAL_BYTES,
    DEFAULT_MAXIMUM_TRAVERSAL_DEPTH,
    DEFAULT_MAXIMUM_VISITED_ENTRY_COUNT,
    MAXIMUM_ALLOWED_DIRECTORY_COUNT,
    MAXIMUM_ALLOWED_FILE_BYTES,
    MAXIMUM_ALLOWED_FILE_COUNT,
    MAXIMUM_ALLOWED_TOTAL_BYTES,
    MAXIMUM_ALLOWED_TRAVERSAL_DEPTH,
    MAXIMUM_ALLOWED_VISITED_ENTRY_COUNT,
)


class UnsafeRepositoryPathError(RuntimeError):
    """Raised when a repository file cannot be opened without following links."""


class RepositoryBoundsExceededError(RuntimeError):
    """Raised when a repository exceeds an explicit code-ingestion bound."""


class RepositoryVisitedEntryLimitError(RepositoryBoundsExceededError):
    """Raised when traversal visits more entries than the configured limit."""

    safe_failure_type = "RepositoryVisitedEntryLimitError"


class RepositoryTraversalDepthLimitError(RepositoryBoundsExceededError):
    """Raised when traversal descends beyond the configured depth limit."""

    safe_failure_type = "RepositoryTraversalDepthLimitError"


class RepositoryDirectoryCountLimitError(RepositoryBoundsExceededError):
    """Raised when traversal enters more directories than the configured limit."""

    safe_failure_type = "RepositoryDirectoryCountLimitError"


class RepositoryFileCountLimitError(RepositoryBoundsExceededError):
    """Raised when more matching files exist than the configured limit."""

    safe_failure_type = "RepositoryFileCountLimitError"


class RepositoryTotalBytesLimitError(RepositoryBoundsExceededError):
    """Raised when matching files exceed the configured aggregate byte limit."""

    safe_failure_type = "RepositoryTotalBytesLimitError"


@dataclass(frozen=True, slots=True)
class _Identity:
    device: int
    inode: int
    size: int
    modified_ns: int

    @classmethod
    def from_stat(cls, value: os.stat_result) -> "_Identity":
        return cls(value.st_dev, value.st_ino, value.st_size, value.st_mtime_ns)


@dataclass(slots=True)
class _DirectoryFrame:
    relative: pathlib.PurePosixPath
    descriptor: int
    iterator: os.ScandirIterator[str]
    depth: int

    def close(self) -> None:
        try:
            self.iterator.close()
        finally:
            os.close(self.descriptor)


def _metadata(identity: _Identity) -> FileMetadata:
    seconds, microseconds = divmod(identity.modified_ns // 1_000, 1_000_000)
    modified = datetime.datetime.fromtimestamp(seconds).replace(microsecond=microseconds)
    return FileMetadata(size=identity.size, modified_time=modified)


def _safe_flags(*, directory: bool) -> int:
    required = ("O_NOFOLLOW", "O_DIRECTORY")
    if any(not hasattr(os, name) for name in required) or os.open not in os.supports_dir_fd:
        raise UnsafeRepositoryPathError(
            "This platform cannot prove no-symlink repository traversal"
        )
    flags = os.O_RDONLY | os.O_CLOEXEC | os.O_NOFOLLOW
    if directory:
        flags |= os.O_DIRECTORY
    return flags


def _validate_relative(relative: pathlib.PurePosixPath) -> None:
    if relative.is_absolute() or not relative.parts or any(
        part in ("", ".", "..") for part in relative.parts
    ):
        raise UnsafeRepositoryPathError(f"Unsafe repository path: {relative!s}")


def _open_root(root: pathlib.Path, expected: _Identity | None = None) -> tuple[int, _Identity]:
    try:
        descriptor = os.open(root, _safe_flags(directory=True))
    except OSError as error:
        raise UnsafeRepositoryPathError("Repository root cannot be opened safely") from error
    identity = _Identity.from_stat(os.fstat(descriptor))
    if expected is not None and identity != expected:
        os.close(descriptor)
        raise UnsafeRepositoryPathError("Repository root changed during indexing")
    return descriptor, identity


def _secure_read(
    root: pathlib.Path,
    root_identity: _Identity,
    relative: pathlib.PurePosixPath,
    expected: _Identity,
    size: int,
    maximum_file_bytes: int,
) -> bytes:
    _validate_relative(relative)
    directory_fd, _ = _open_root(root, root_identity)
    file_fd: int | None = None
    try:
        for component in relative.parts[:-1]:
            try:
                next_fd = os.open(
                    component,
                    _safe_flags(directory=True),
                    dir_fd=directory_fd,
                )
            except OSError as error:
                raise UnsafeRepositoryPathError(
                    f"Repository directory changed or became a symlink: {relative!s}"
                ) from error
            os.close(directory_fd)
            directory_fd = next_fd

        try:
            file_fd = os.open(
                relative.parts[-1],
                _safe_flags(directory=False),
                dir_fd=directory_fd,
            )
        except OSError as error:
            raise UnsafeRepositoryPathError(
                f"Repository file changed or became a symlink: {relative!s}"
            ) from error
        opened = os.fstat(file_fd)
        if not stat.S_ISREG(opened.st_mode) or _Identity.from_stat(opened) != expected:
            raise UnsafeRepositoryPathError(f"Repository file changed during indexing: {relative!s}")

        chunks: list[bytes] = []
        remaining = expected.size if size < 0 else min(size, expected.size)
        remaining = min(remaining, maximum_file_bytes)
        while remaining != 0:
            block_size = 1_048_576 if remaining < 0 else min(1_048_576, remaining)
            block = os.read(file_fd, block_size)
            if not block:
                break
            chunks.append(block)
            if remaining > 0:
                remaining -= len(block)
        if _Identity.from_stat(os.fstat(file_fd)) != expected:
            raise UnsafeRepositoryPathError(f"Repository file changed while being read: {relative!s}")
        return b"".join(chunks)
    finally:
        if file_fd is not None:
            os.close(file_fd)
        os.close(directory_fd)


def validate_repository_file(
    root: pathlib.Path,
    relative: pathlib.PurePosixPath,
) -> None:
    """Prove that a current repository path is a regular file with no symlink component."""

    _validate_relative(relative)
    directory_fd, _ = _open_root(root)
    file_fd: int | None = None
    try:
        for component in relative.parts[:-1]:
            try:
                next_fd = os.open(
                    component,
                    _safe_flags(directory=True),
                    dir_fd=directory_fd,
                )
            except OSError as error:
                raise UnsafeRepositoryPathError(
                    f"Repository path is missing or contains a symlink: {relative!s}"
                ) from error
            os.close(directory_fd)
            directory_fd = next_fd

        try:
            file_fd = os.open(
                relative.parts[-1],
                _safe_flags(directory=False),
                dir_fd=directory_fd,
            )
        except OSError as error:
            raise UnsafeRepositoryPathError(
                f"Repository path is missing or contains a symlink: {relative!s}"
            ) from error
        if not stat.S_ISREG(os.fstat(file_fd).st_mode):
            raise UnsafeRepositoryPathError(
                f"Repository path is not a regular file: {relative!s}"
            )
    finally:
        if file_fd is not None:
            os.close(file_fd)
        os.close(directory_fd)


class SafeRepositoryFile(FileLike[pathlib.Path]):
    def __init__(
        self,
        root: pathlib.Path,
        root_identity: _Identity,
        relative: pathlib.PurePosixPath,
        identity: _Identity,
        maximum_file_bytes: int,
    ) -> None:
        _validate_relative(relative)
        self._root = root
        self._root_identity = root_identity
        self._relative = relative
        self._identity = identity
        self._maximum_file_bytes = maximum_file_bytes
        # The logical FilePath is intentionally relative. It is the stable CocoIndex
        # memo key and the only filename allowed into target tables.
        super().__init__(FilePath(relative), _metadata=_metadata(identity))

    async def _fetch_metadata(self) -> FileMetadata:
        return _metadata(self._identity)

    async def _read_impl(self, size: int = -1) -> bytes:
        return await asyncio.to_thread(
            _secure_read,
            self._root,
            self._root_identity,
            self._relative,
            self._identity,
            size,
            self._maximum_file_bytes,
        )


@dataclass(frozen=True, slots=True)
class RepositoryDiscovery:
    """Accepted files and content-free telemetry from one bounded traversal."""

    files: tuple[tuple[str, SafeRepositoryFile], ...]
    oversized_file_skip_count: int


def discover_repository_files(
    root: pathlib.Path,
    matcher: FilePathMatcher,
    maximum_file_bytes: int = DEFAULT_MAXIMUM_FILE_BYTES,
    maximum_file_count: int = DEFAULT_MAXIMUM_FILE_COUNT,
    maximum_total_bytes: int = DEFAULT_MAXIMUM_TOTAL_BYTES,
    maximum_directory_count: int = DEFAULT_MAXIMUM_DIRECTORY_COUNT,
    maximum_traversal_depth: int = DEFAULT_MAXIMUM_TRAVERSAL_DEPTH,
    maximum_visited_entry_count: int = DEFAULT_MAXIMUM_VISITED_ENTRY_COUNT,
) -> RepositoryDiscovery:
    """Enumerate regular files without retaining details about oversized matches."""

    if not 1 <= maximum_file_bytes <= MAXIMUM_ALLOWED_FILE_BYTES:
        raise ValueError("maximum_file_bytes must be between 1 byte and 16 MiB")
    if not 1 <= maximum_file_count <= MAXIMUM_ALLOWED_FILE_COUNT:
        raise ValueError("maximum_file_count must be between 1 and 1,000,000")
    if not 1 <= maximum_total_bytes <= MAXIMUM_ALLOWED_TOTAL_BYTES:
        raise ValueError("maximum_total_bytes must be between 1 byte and 16 GiB")
    if not 1 <= maximum_directory_count <= MAXIMUM_ALLOWED_DIRECTORY_COUNT:
        raise ValueError("maximum_directory_count must be between 1 and 1,000,000")
    if not 1 <= maximum_traversal_depth <= MAXIMUM_ALLOWED_TRAVERSAL_DEPTH:
        raise ValueError("maximum_traversal_depth must be between 1 and 512")
    if not 1 <= maximum_visited_entry_count <= MAXIMUM_ALLOWED_VISITED_ENTRY_COUNT:
        raise ValueError("maximum_visited_entry_count must be between 1 and 2,000,000")

    canonical_root = root.resolve(strict=True)
    root_fd, root_identity = _open_root(canonical_root)
    try:
        root_iterator = os.scandir(root_fd)
    except Exception:
        os.close(root_fd)
        raise
    stack = [
        _DirectoryFrame(
            relative=pathlib.PurePosixPath(),
            descriptor=root_fd,
            iterator=root_iterator,
            depth=0,
        )
    ]
    discovered: list[tuple[str, SafeRepositoryFile]] = []
    matching_file_count = 0
    matching_file_bytes = 0
    oversized_file_skip_count = 0
    directory_count = 1
    visited_entry_count = 0

    try:
        while stack:
            frame = stack[-1]
            try:
                entry = next(frame.iterator)
            except StopIteration:
                stack.pop().close()
                continue

            visited_entry_count += 1
            if visited_entry_count > maximum_visited_entry_count:
                raise RepositoryVisitedEntryLimitError(
                    "Repository traversal exceeds maximumVisitedEntryCount"
                )
            relative = frame.relative / entry.name
            try:
                entry_stat = entry.stat(follow_symlinks=False)
            except OSError:
                continue
            if stat.S_ISLNK(entry_stat.st_mode):
                continue
            if stat.S_ISDIR(entry_stat.st_mode):
                if not matcher.is_dir_included(relative):
                    continue
                child_depth = frame.depth + 1
                if child_depth > maximum_traversal_depth:
                    raise RepositoryTraversalDepthLimitError(
                        "Repository traversal exceeds maximumTraversalDepth"
                    )
                if directory_count >= maximum_directory_count:
                    raise RepositoryDirectoryCountLimitError(
                        "Repository traversal exceeds maximumDirectoryCount"
                    )
                try:
                    child_fd = os.open(
                        entry.name,
                        _safe_flags(directory=True),
                        dir_fd=frame.descriptor,
                    )
                except OSError as error:
                    raise UnsafeRepositoryPathError(
                        f"Repository directory changed during discovery: {relative!s}"
                    ) from error
                try:
                    if _Identity.from_stat(os.fstat(child_fd)) != _Identity.from_stat(entry_stat):
                        raise UnsafeRepositoryPathError(
                            f"Repository directory changed during discovery: {relative!s}"
                        )
                    child_iterator = os.scandir(child_fd)
                except Exception:
                    os.close(child_fd)
                    raise
                directory_count += 1
                stack.append(
                    _DirectoryFrame(
                        relative=relative,
                        descriptor=child_fd,
                        iterator=child_iterator,
                        depth=child_depth,
                    )
                )
            elif stat.S_ISREG(entry_stat.st_mode) and matcher.is_file_included(relative):
                if matching_file_count >= maximum_file_count:
                    raise RepositoryFileCountLimitError(
                        "Matching code files exceed maximumFileCount"
                    )
                matching_file_count += 1
                if matching_file_bytes + entry_stat.st_size > maximum_total_bytes:
                    raise RepositoryTotalBytesLimitError(
                        "Matching code files exceed maximumTotalBytes"
                    )
                matching_file_bytes += entry_stat.st_size
                if entry_stat.st_size > maximum_file_bytes:
                    oversized_file_skip_count += 1
                    continue
                identity = _Identity.from_stat(entry_stat)
                file = SafeRepositoryFile(
                    canonical_root,
                    root_identity,
                    relative,
                    identity,
                    maximum_file_bytes,
                )
                discovered.append((relative.as_posix(), file))
    finally:
        while stack:
            stack.pop().close()
    # Filesystem iteration order is not stable, so sort before CocoIndex sees the source.
    return RepositoryDiscovery(
        files=tuple(sorted(discovered, key=lambda item: item[0])),
        oversized_file_skip_count=oversized_file_skip_count,
    )

import asyncio
import os
import pathlib

import pytest
from cocoindex.resources.file import PatternFilePathMatcher

from knowledge_indexer.safe_files import (
    RepositoryBoundsExceededError,
    RepositoryDirectoryCountLimitError,
    RepositoryFileCountLimitError,
    RepositoryTotalBytesLimitError,
    RepositoryTraversalDepthLimitError,
    RepositoryVisitedEntryLimitError,
    discover_repository_files,
)


def test_discovery_never_selects_symlink_file_or_directory(tmp_path: pathlib.Path) -> None:
    repository = tmp_path / "repository"
    source = repository / "src" / "inside.py"
    source.parent.mkdir(parents=True)
    source.write_text("INSIDE = True\n")

    outside_file = tmp_path / "outside.py"
    outside_file.write_text("OUTSIDE_FILE_SECRET = True\n")
    outside_directory = tmp_path / "outside-directory"
    outside_directory.mkdir()
    (outside_directory / "nested.py").write_text("OUTSIDE_DIRECTORY_SECRET = True\n")
    try:
        (repository / "src" / "linked.py").symlink_to(outside_file)
        (repository / "src" / "linked-inside.py").symlink_to(source)
        (repository / "linked-directory").symlink_to(outside_directory, target_is_directory=True)
    except OSError as error:
        pytest.skip(f"symlinks are unavailable: {error}")

    matcher = PatternFilePathMatcher(
        included_patterns=["**/*.py"],
        excluded_patterns=[],
    )
    discovery = discover_repository_files(repository, matcher)

    assert [filename for filename, _ in discovery.files] == ["src/inside.py"]
    assert asyncio.run(discovery.files[0][1].read_text(errors="strict")) == source.read_text()
    assert discovery.oversized_file_skip_count == 0


def test_discovery_skips_oversize_files_and_keeps_only_an_aggregate_count(
    tmp_path: pathlib.Path,
) -> None:
    repository = tmp_path / "repository"
    repository.mkdir()
    (repository / "boundary.py").write_bytes(b"1234")
    (repository / "confidential-customer-name.py").write_bytes(b"12345")
    (repository / "another-private-file.py").write_bytes(b"123456")
    matcher = PatternFilePathMatcher(
        included_patterns=["**/*.py"],
        excluded_patterns=[],
    )

    discovery = discover_repository_files(
        repository,
        matcher,
        maximum_file_bytes=4,
        maximum_total_bytes=32,
    )

    assert [filename for filename, _ in discovery.files] == ["boundary.py"]
    assert asyncio.run(discovery.files[0][1].read()) == b"1234"
    assert discovery.oversized_file_skip_count == 2
    assert "confidential-customer-name.py" not in repr(discovery)
    assert "another-private-file.py" not in repr(discovery)


def test_oversize_files_still_count_toward_repository_wide_file_limit(
    tmp_path: pathlib.Path,
) -> None:
    (tmp_path / "first-private.py").write_bytes(b"12345")
    (tmp_path / "second-private.py").write_bytes(b"67890")
    matcher = PatternFilePathMatcher(included_patterns=["**/*.py"], excluded_patterns=[])

    with pytest.raises(RepositoryFileCountLimitError, match="maximumFileCount") as failure:
        discover_repository_files(
            tmp_path,
            matcher,
            maximum_file_bytes=1,
            maximum_file_count=1,
        )

    assert "private.py" not in str(failure.value)


def test_oversize_files_still_count_toward_repository_wide_total_bytes(
    tmp_path: pathlib.Path,
) -> None:
    (tmp_path / "first-private.py").write_bytes(b"12345")
    (tmp_path / "second-private.py").write_bytes(b"67890")
    matcher = PatternFilePathMatcher(included_patterns=["**/*.py"], excluded_patterns=[])

    with pytest.raises(RepositoryTotalBytesLimitError, match="maximumTotalBytes") as failure:
        discover_repository_files(
            tmp_path,
            matcher,
            maximum_file_bytes=1,
            maximum_total_bytes=9,
        )

    assert "private.py" not in str(failure.value)


def test_discovery_fails_instead_of_returning_partial_file_count(tmp_path: pathlib.Path) -> None:
    for filename in ("one.py", "two.py", "three.py"):
        (tmp_path / filename).write_text(filename)
    matcher = PatternFilePathMatcher(included_patterns=["**/*.py"], excluded_patterns=[])

    assert len(discover_repository_files(tmp_path, matcher, maximum_file_count=3).files) == 3
    with pytest.raises(RepositoryFileCountLimitError, match="maximumFileCount"):
        discover_repository_files(tmp_path, matcher, maximum_file_count=2)


def test_discovery_fails_instead_of_returning_partial_total_bytes(tmp_path: pathlib.Path) -> None:
    (tmp_path / "one.py").write_bytes(b"1234")
    (tmp_path / "two.py").write_bytes(b"5678")
    matcher = PatternFilePathMatcher(included_patterns=["**/*.py"], excluded_patterns=[])

    assert len(discover_repository_files(tmp_path, matcher, maximum_total_bytes=8).files) == 2
    with pytest.raises(RepositoryTotalBytesLimitError, match="maximumTotalBytes"):
        discover_repository_files(tmp_path, matcher, maximum_total_bytes=7)


def test_discovery_bounds_wide_directory_trees(tmp_path: pathlib.Path) -> None:
    for index in range(3):
        directory = tmp_path / f"directory-{index}"
        directory.mkdir()
        (directory / "code.py").write_text("value = True\n")
    matcher = PatternFilePathMatcher(included_patterns=["**/*.py"], excluded_patterns=[])

    assert len(discover_repository_files(tmp_path, matcher, maximum_directory_count=4).files) == 3
    with pytest.raises(RepositoryDirectoryCountLimitError, match="maximumDirectoryCount") as failure:
        discover_repository_files(tmp_path, matcher, maximum_directory_count=3)
    assert str(tmp_path) not in str(failure.value)


def test_discovery_bounds_deep_directory_trees(tmp_path: pathlib.Path) -> None:
    deepest = tmp_path / "one" / "two" / "three"
    deepest.mkdir(parents=True)
    (deepest / "code.py").write_text("value = True\n")
    matcher = PatternFilePathMatcher(included_patterns=["**/*.py"], excluded_patterns=[])

    assert len(discover_repository_files(tmp_path, matcher, maximum_traversal_depth=3).files) == 1
    with pytest.raises(RepositoryTraversalDepthLimitError, match="maximumTraversalDepth") as failure:
        discover_repository_files(tmp_path, matcher, maximum_traversal_depth=2)
    assert str(tmp_path) not in str(failure.value)


def test_discovery_bounds_nonmatching_visited_entries(tmp_path: pathlib.Path) -> None:
    for index in range(3):
        (tmp_path / f"ignored-{index}.txt").write_text("not code\n")
    matcher = PatternFilePathMatcher(included_patterns=["**/*.py"], excluded_patterns=[])

    discovery = discover_repository_files(tmp_path, matcher, maximum_visited_entry_count=3)
    assert discovery.files == ()
    assert discovery.oversized_file_skip_count == 0
    with pytest.raises(RepositoryVisitedEntryLimitError, match="maximumVisitedEntryCount") as failure:
        discover_repository_files(tmp_path, matcher, maximum_visited_entry_count=2)
    assert str(tmp_path) not in str(failure.value)


def test_failed_nested_traversal_does_not_leak_directory_descriptors(
    tmp_path: pathlib.Path,
) -> None:
    descriptor_directory = next(
        (candidate for candidate in (pathlib.Path("/dev/fd"), pathlib.Path("/proc/self/fd")) if candidate.is_dir()),
        None,
    )
    if descriptor_directory is None:
        pytest.skip("process descriptor inventory is unavailable")
    (tmp_path / "first" / "second").mkdir(parents=True)
    matcher = PatternFilePathMatcher(included_patterns=["**/*.py"], excluded_patterns=[])
    before = len(os.listdir(descriptor_directory))

    for _ in range(10):
        with pytest.raises(RepositoryBoundsExceededError, match="maximumDirectoryCount"):
            discover_repository_files(tmp_path, matcher, maximum_directory_count=2)

    after = len(os.listdir(descriptor_directory))
    assert after <= before + 1


@pytest.mark.parametrize(
    ("keyword", "value", "message"),
    [
        ("maximum_file_bytes", 0, "between 1 byte and 16 MiB"),
        ("maximum_file_bytes", 16 * 1024 * 1024 + 1, "between 1 byte and 16 MiB"),
        ("maximum_file_count", 0, "between 1 and 1,000,000"),
        ("maximum_file_count", 1_000_001, "between 1 and 1,000,000"),
        ("maximum_total_bytes", 0, "between 1 byte and 16 GiB"),
        ("maximum_total_bytes", 16 * 1024 * 1024 * 1024 + 1, "between 1 byte and 16 GiB"),
        ("maximum_directory_count", 0, "between 1 and 1,000,000"),
        ("maximum_directory_count", 1_000_001, "between 1 and 1,000,000"),
        ("maximum_traversal_depth", 0, "between 1 and 512"),
        ("maximum_traversal_depth", 513, "between 1 and 512"),
        ("maximum_visited_entry_count", 0, "between 1 and 2,000,000"),
        ("maximum_visited_entry_count", 2_000_001, "between 1 and 2,000,000"),
    ],
)
def test_discovery_rejects_limits_outside_contract(
    tmp_path: pathlib.Path,
    keyword: str,
    value: int,
    message: str,
) -> None:
    matcher = PatternFilePathMatcher(included_patterns=["**/*.py"], excluded_patterns=[])

    with pytest.raises(ValueError, match=message):
        discover_repository_files(tmp_path, matcher, **{keyword: value})

import json
import pathlib

import pytest
from cocoindex.resources.file import PatternFilePathMatcher
from pydantic import ValidationError

from knowledge_indexer.models import (
    DEFAULT_ALLOW_GLOBS,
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
    IndexRequest,
    SearchRequest,
)


def valid_request(tmp_path: pathlib.Path, **overrides: object) -> dict[str, object]:
    request: dict[str, object] = {
        "operationId": "sync-one",
        "sourceId": "repo-one",
        "sourceName": "Repository one",
        "canonicalRoot": str(tmp_path),
        "allowGlobs": ["**/*.kt"],
        "denyGlobs": ["**/build/**"],
    }
    request.update(overrides)
    return request


def test_builds_stable_names_and_resolves_root(tmp_path: pathlib.Path) -> None:
    request = IndexRequest.model_validate(valid_request(tmp_path))

    assert request.canonical_root == tmp_path.resolve()
    assert request.target_table.startswith("coco_code_")
    assert request.target_table == IndexRequest.model_validate(valid_request(tmp_path)).target_table
    assert request.document_target_table.startswith("coco_document_")
    assert request.document_target_table == IndexRequest.model_validate(
        valid_request(tmp_path)
    ).document_target_table


def test_code_file_limit_has_bounded_camel_case_json_contract(tmp_path: pathlib.Path) -> None:
    request = IndexRequest.model_validate(valid_request(tmp_path))

    assert request.maximum_file_bytes == DEFAULT_MAXIMUM_FILE_BYTES
    assert request.maximum_file_count == DEFAULT_MAXIMUM_FILE_COUNT
    assert request.maximum_total_bytes == DEFAULT_MAXIMUM_TOTAL_BYTES
    assert request.maximum_directory_count == DEFAULT_MAXIMUM_DIRECTORY_COUNT
    assert request.maximum_traversal_depth == DEFAULT_MAXIMUM_TRAVERSAL_DEPTH
    assert request.maximum_visited_entry_count == DEFAULT_MAXIMUM_VISITED_ENTRY_COUNT
    encoded = json.loads(request.model_dump_json(by_alias=True))
    assert encoded["maximumFileBytes"] == 2 * 1024 * 1024
    assert encoded["maximumFileCount"] == 100_000
    assert encoded["maximumTotalBytes"] == 1024 * 1024 * 1024
    assert encoded["maximumDirectoryCount"] == 100_000
    assert encoded["maximumTraversalDepth"] == 128
    assert encoded["maximumVisitedEntryCount"] == 250_000
    assert "maximum_file_bytes" not in encoded
    assert "maximum_file_count" not in encoded
    assert "maximum_total_bytes" not in encoded
    assert "maximum_directory_count" not in encoded
    assert "maximum_traversal_depth" not in encoded
    assert "maximum_visited_entry_count" not in encoded

    boundary = IndexRequest.model_validate(
        valid_request(tmp_path, maximumFileBytes=MAXIMUM_ALLOWED_FILE_BYTES)
    )
    assert boundary.maximum_file_bytes == 16 * 1024 * 1024

    with pytest.raises(ValidationError):
        IndexRequest.model_validate(valid_request(tmp_path, maximumFileBytes=0))
    with pytest.raises(ValidationError):
        IndexRequest.model_validate(
            valid_request(tmp_path, maximumFileBytes=MAXIMUM_ALLOWED_FILE_BYTES + 1)
        )

    count_boundary = IndexRequest.model_validate(
        valid_request(tmp_path, maximumFileCount=MAXIMUM_ALLOWED_FILE_COUNT)
    )
    assert count_boundary.maximum_file_count == 1_000_000
    with pytest.raises(ValidationError):
        IndexRequest.model_validate(
            valid_request(tmp_path, maximumFileCount=MAXIMUM_ALLOWED_FILE_COUNT + 1)
        )

    total_boundary = IndexRequest.model_validate(
        valid_request(tmp_path, maximumTotalBytes=MAXIMUM_ALLOWED_TOTAL_BYTES)
    )
    assert total_boundary.maximum_total_bytes == 16 * 1024 * 1024 * 1024
    with pytest.raises(ValidationError):
        IndexRequest.model_validate(
            valid_request(tmp_path, maximumTotalBytes=MAXIMUM_ALLOWED_TOTAL_BYTES + 1)
        )

    directory_boundary = IndexRequest.model_validate(
        valid_request(tmp_path, maximumDirectoryCount=MAXIMUM_ALLOWED_DIRECTORY_COUNT)
    )
    assert directory_boundary.maximum_directory_count == 1_000_000
    with pytest.raises(ValidationError):
        IndexRequest.model_validate(
            valid_request(
                tmp_path,
                maximumDirectoryCount=MAXIMUM_ALLOWED_DIRECTORY_COUNT + 1,
            )
        )

    depth_boundary = IndexRequest.model_validate(
        valid_request(tmp_path, maximumTraversalDepth=MAXIMUM_ALLOWED_TRAVERSAL_DEPTH)
    )
    assert depth_boundary.maximum_traversal_depth == 512
    with pytest.raises(ValidationError):
        IndexRequest.model_validate(
            valid_request(
                tmp_path,
                maximumTraversalDepth=MAXIMUM_ALLOWED_TRAVERSAL_DEPTH + 1,
            )
        )

    entry_boundary = IndexRequest.model_validate(
        valid_request(tmp_path, maximumVisitedEntryCount=MAXIMUM_ALLOWED_VISITED_ENTRY_COUNT)
    )
    assert entry_boundary.maximum_visited_entry_count == 2_000_000
    with pytest.raises(ValidationError):
        IndexRequest.model_validate(
            valid_request(
                tmp_path,
                maximumVisitedEntryCount=MAXIMUM_ALLOWED_VISITED_ENTRY_COUNT + 1,
            )
        )


def test_code_glob_defaults_and_custom_patterns_are_bounded(tmp_path: pathlib.Path) -> None:
    default_request = valid_request(tmp_path)
    default_request.pop("allowGlobs")
    request = IndexRequest.model_validate(default_request)

    assert "**/*.graphql" in request.allow_globs
    assert request.allow_globs == DEFAULT_ALLOW_GLOBS
    assert len(request.allow_globs) <= 128

    accepted = IndexRequest.model_validate(
        valid_request(tmp_path, allowGlobs=[f"src/{index}/**/*.kt" for index in range(128)])
    )
    assert len(accepted.allow_globs) == 128

    rejected_patterns = (
        [f"src/{index}/**/*.kt" for index in range(129)],
        ["a" * 513],
        ["   "],
        ["/absolute/**/*.kt"],
        [r"C:\absolute\**\*.kt"],
        ["../outside/**/*.kt"],
    )
    for patterns in rejected_patterns:
        with pytest.raises(ValidationError):
            IndexRequest.model_validate(valid_request(tmp_path, allowGlobs=patterns))

    with pytest.raises(ValidationError):
        IndexRequest.model_validate(
            valid_request(tmp_path, denyGlobs=[f"private/{index}/**" for index in range(126)])
        )


def test_rejects_parent_traversal_in_patterns(tmp_path: pathlib.Path) -> None:
    with pytest.raises(ValidationError):
        IndexRequest.model_validate(valid_request(tmp_path, allowGlobs=["../**/*.kt"]))


def test_code_index_always_excludes_markdown(tmp_path: pathlib.Path) -> None:
    request = IndexRequest.model_validate(valid_request(tmp_path))

    assert "**/*.md" in request.deny_globs
    assert "**/*.markdown" in request.deny_globs
    assert "**/*.mdx" in request.deny_globs


def test_code_index_prunes_generated_directories_before_descent(tmp_path: pathlib.Path) -> None:
    request = IndexRequest.model_validate(valid_request(tmp_path))
    matcher = PatternFilePathMatcher(
        included_patterns=request.allow_globs,
        excluded_patterns=request.deny_globs,
    )

    for directory in (
        "Pods",
        "nested/Pods",
        "Carthage",
        "nested/Carthage",
        "DerivedData",
        "nested/DerivedData",
        "__pycache__",
        "nested/__pycache__",
        "venv",
        "nested/venv",
        "buck-out",
        "nested/buck-out",
        "cmake-build-debug",
        "nested/cmake-build-release",
        "cdk.out",
        "nested/cdk.out",
        "node_modules",
        "nested/node_modules",
        "build",
        "nested/build",
        ".git",
        "nested/.git",
    ):
        assert not matcher.is_dir_included(pathlib.PurePosixPath(directory))

    for generated_file in ("package-lock.json", "apps/web/pnpm-lock.yaml"):
        assert not matcher.is_file_included(pathlib.PurePosixPath(generated_file))


def test_rejects_source_ids_that_cannot_form_private_relative_locators(
    tmp_path: pathlib.Path,
) -> None:
    with pytest.raises(ValidationError):
        IndexRequest.model_validate(valid_request(tmp_path, sourceId="file:///private/repo"))


def test_environment_contract_accepts_references_not_values(tmp_path: pathlib.Path) -> None:
    request = IndexRequest.model_validate(
        valid_request(tmp_path, environmentRefs={"OPENAI_API_KEY": "secret:openai"})
    )
    assert request.environment_refs["OPENAI_API_KEY"] == "secret:openai"

    with pytest.raises(ValidationError):
        IndexRequest.model_validate(
            valid_request(tmp_path, environmentRefs={"OPENAI_API_KEY": "sk-a-value"})
        )


def test_rejects_ambiguous_project_mappings(tmp_path: pathlib.Path) -> None:
    with pytest.raises(ValidationError):
        IndexRequest.model_validate(
            valid_request(tmp_path, projectIds=["project-one", "project-one"])
        )

    with pytest.raises(ValidationError):
        IndexRequest.model_validate(valid_request(tmp_path, projectIds=[""]))

    with pytest.raises(ValidationError):
        IndexRequest.model_validate(
            valid_request(tmp_path, projectIds=[f"project-{index}" for index in range(101)])
        )


def test_code_search_accepts_bounded_filters_before_vector_limit() -> None:
    request = SearchRequest.model_validate(
        {
            "query": "permission filtered retrieval",
            "sourceIds": ["repo-one"],
            "principalIds": ["*", "user:reader-one", "group:engineering"],
            "projectIds": ["project-one"],
            "documentIds": ["document-one"],
            "languages": ["kotlin"],
            "modifiedAfter": "2026-07-01T00:00:00Z",
            "modifiedBefore": "2026-07-18T00:00:00Z",
            "topK": 1000,
        }
    )

    assert request.project_ids == ["project-one"]
    assert request.principal_ids == ["*", "user:reader-one", "group:engineering"]
    assert request.document_ids == ["document-one"]
    assert request.languages == ["kotlin"]
    assert request.top_k == 1000

    with pytest.raises(ValidationError):
        SearchRequest.model_validate(
            {
                "query": "invalid range",
                "sourceIds": ["repo-one"],
                "principalIds": ["user:reader-one"],
                "modifiedAfter": "2026-07-18T00:00:00Z",
                "modifiedBefore": "2026-07-01T00:00:00Z",
            }
        )

    with pytest.raises(ValidationError):
        SearchRequest.model_validate(
            {
                "query": "forged principal encoding",
                "sourceIds": ["repo-one"],
                "principalIds": ["knowledge-admin"],
            }
        )

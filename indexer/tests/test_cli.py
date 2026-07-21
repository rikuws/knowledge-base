from __future__ import annotations

import io
import json

import pytest

from knowledge_indexer import cli
from knowledge_indexer.embeddings import (
    GRANITE_CODE_DIMENSIONS,
    GRANITE_DOCUMENT_INPUT_CONTRACT,
    GraniteEmbeddingSettings,
)
from knowledge_indexer.flow import IndexRunResult
from knowledge_indexer.safe_files import (
    RepositoryDirectoryCountLimitError,
    RepositoryFileCountLimitError,
    RepositoryTotalBytesLimitError,
    RepositoryTraversalDepthLimitError,
    RepositoryVisitedEntryLimitError,
)


def test_sync_failure_emits_only_exception_class(monkeypatch, capsys) -> None:
    sensitive_message = "/private/confidential/Secret.kt contains customer source"

    def fail_validation(_payload: str) -> None:
        raise RuntimeError(sensitive_message)

    monkeypatch.setattr(cli.IndexRequest, "model_validate_json", fail_validation)
    monkeypatch.setattr(cli.sys, "stdin", io.StringIO("{}"))

    assert cli._sync_from_stdin() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert json.loads(captured.err) == {"error": "RuntimeError"}
    assert sensitive_message not in captured.err


def test_sync_success_reserves_stdout_for_one_receipt(monkeypatch, capsys) -> None:
    sensitive_nested_output = "/private/confidential/Secret.kt"

    async def fake_run_index(_request: object) -> IndexRunResult:
        print(sensitive_nested_output)
        return IndexRunResult(2, 5, 1, "a" * 64, 0)

    monkeypatch.setattr(cli.IndexRequest, "model_validate_json", lambda _payload: object())
    monkeypatch.setattr(cli, "run_index", fake_run_index)
    monkeypatch.setattr(cli.sys, "stdin", io.StringIO("{}"))

    assert cli._sync_from_stdin() == 0

    captured = capsys.readouterr()
    receipt = json.loads(captured.out)
    assert receipt["indexedDocumentCount"] == 2
    assert receipt["indexedChunkCount"] == 5
    settings = GraniteEmbeddingSettings()
    assert receipt["embeddingModel"] == settings.model
    assert receipt["embeddingRevision"] == settings.revision
    assert receipt["embeddingGeneration"] == settings.code_generation
    assert receipt["embeddingRole"] == "document"
    assert receipt["embeddingDimensions"] == GRANITE_CODE_DIMENSIONS
    assert receipt["embeddingInputContract"] == GRANITE_DOCUMENT_INPUT_CONTRACT
    assert receipt["warnings"] == []
    assert sensitive_nested_output not in captured.out
    assert captured.err == ""


def test_sync_reports_only_aggregate_oversized_file_skip_count(monkeypatch, capsys) -> None:
    sensitive_path = "/private/confidential/CustomerSecret.kt"

    async def fake_run_index(_request: object) -> IndexRunResult:
        print(sensitive_path)
        return IndexRunResult(1, 3, 0, "b" * 64, 7)

    monkeypatch.setattr(cli.IndexRequest, "model_validate_json", lambda _payload: object())
    monkeypatch.setattr(cli, "run_index", fake_run_index)
    monkeypatch.setattr(cli.sys, "stdin", io.StringIO("{}"))

    assert cli._sync_from_stdin() == 0

    captured = capsys.readouterr()
    receipt = json.loads(captured.out)
    assert receipt["warnings"] == [
        f"{cli.OVERSIZED_FILE_SKIP_WARNING_PREFIX}7"
    ]
    assert sensitive_path not in captured.out
    assert "2097152" not in receipt["warnings"][0]
    assert captured.err == ""


def test_failure_type_uses_deepest_bounded_exception_class() -> None:
    nested = OSError("sensitive nested message")
    wrapped = ValueError("sensitive wrapper")
    wrapped.__cause__ = nested

    assert cli._safe_failure_type(wrapped) == "OSError"


def test_failure_type_prefers_controlled_recovery_code() -> None:
    from knowledge_indexer.flow import StagingRecoveryExhaustedError

    assert (
        cli._safe_failure_type(StagingRecoveryExhaustedError())
        == "StagingRecoveryExhaustedError"
    )


@pytest.mark.parametrize(
    "failure_type",
    [
        RepositoryVisitedEntryLimitError,
        RepositoryTraversalDepthLimitError,
        RepositoryDirectoryCountLimitError,
        RepositoryFileCountLimitError,
        RepositoryTotalBytesLimitError,
    ],
)
def test_failure_type_exposes_content_free_repository_bound_subtypes(
    failure_type: type[Exception],
) -> None:
    failure = failure_type("sensitive message")

    assert cli._safe_failure_type(failure) == failure_type.__name__


def test_controlled_repository_bound_precedes_an_inner_os_error() -> None:
    filesystem_failure = OSError("sensitive filesystem message")
    bound_failure = RepositoryFileCountLimitError("sensitive bound message")
    bound_failure.__cause__ = filesystem_failure
    wrapper = ValueError("sensitive wrapper")
    wrapper.__cause__ = bound_failure

    assert cli._safe_failure_type(wrapper) == "RepositoryFileCountLimitError"


def test_cli_exposes_content_free_worker_build(monkeypatch, capsys) -> None:
    monkeypatch.setattr(cli.sys, "argv", ["knowledge-code-indexer", "--version"])

    try:
        cli.main()
    except SystemExit as exit_status:
        assert exit_status.code == 0
    else:
        raise AssertionError("--version must terminate without starting the worker")

    assert capsys.readouterr().out.strip() == cli.WORKER_BUILD

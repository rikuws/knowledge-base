from __future__ import annotations

import argparse
import asyncio
import contextlib
import io
import json
import os
import re
import sys
import time

import uvicorn

from .embeddings import (
    GRANITE_CODE_DIMENSIONS,
    GRANITE_DOCUMENT_INPUT_CONTRACT,
    embedding_settings,
)
from .flow import run_index
from .models import IndexRequest, IndexResult

WORKER_BUILD = "knowledge-code-indexer 0.1.0 granite-r2-v1"
OVERSIZED_FILE_SKIP_WARNING_PREFIX = "oversized_code_files_skipped:"


def _sync_from_stdin() -> int:
    try:
        request = IndexRequest.model_validate_json(sys.stdin.read())
        started = time.monotonic()
        # CocoIndex and native dependencies may write progress directly to stdout.
        # The process protocol reserves stdout for exactly one JSON receipt, so
        # discard all nested output at both Python and file-descriptor levels.
        with _discard_nested_stdout():
            run_result = asyncio.run(run_index(request))
        settings = embedding_settings()
        warnings = []
        if run_result.oversized_file_skip_count:
            warnings.append(
                f"{OVERSIZED_FILE_SKIP_WARNING_PREFIX}"
                f"{run_result.oversized_file_skip_count}"
            )
        result = IndexResult(
            cursor=f"cocoindex:{run_result.revision}",
            targetRevision=run_result.revision,
            contentFingerprint=run_result.revision,
            discoveredDocumentCount=run_result.document_count,
            indexedDocumentCount=run_result.document_count,
            indexedChunkCount=run_result.chunk_count,
            tombstoneCount=run_result.tombstone_count,
            durationMillis=int((time.monotonic() - started) * 1000),
            embeddingModel=settings.model,
            embeddingRevision=settings.revision,
            embeddingGeneration=settings.code_generation,
            embeddingRole="document",
            embeddingDimensions=GRANITE_CODE_DIMENSIONS,
            embeddingInputContract=GRANITE_DOCUMENT_INPUT_CONTRACT,
            warnings=warnings,
        )
        print(result.model_dump_json(by_alias=True))
        return 0
    except Exception as error:  # CLI boundary: return one content-free structured error.
        print(json.dumps({"error": _safe_failure_type(error)}), file=sys.stderr)
        return 1


@contextlib.contextmanager
def _discard_nested_stdout():
    redirected = io.StringIO()
    try:
        descriptor = sys.stdout.fileno()
    except (AttributeError, io.UnsupportedOperation):
        with contextlib.redirect_stdout(redirected):
            yield
        return

    sys.stdout.flush()
    saved_descriptor = os.dup(descriptor)
    null_descriptor = os.open(os.devnull, os.O_WRONLY)
    try:
        os.dup2(null_descriptor, descriptor)
        with contextlib.redirect_stdout(redirected):
            yield
    finally:
        sys.stdout.flush()
        os.dup2(saved_descriptor, descriptor)
        os.close(saved_descriptor)
        os.close(null_descriptor)


def _safe_failure_type(failure: BaseException) -> str:
    current: BaseException | None = failure
    seen: set[int] = set()
    selected = "Exception"
    for _ in range(16):
        if current is None or id(current) in seen:
            break
        seen.add(id(current))
        controlled = getattr(current, "safe_failure_type", None)
        if isinstance(controlled, str) and re.fullmatch(
            r"[A-Za-z_][A-Za-z0-9_]{0,127}", controlled
        ):
            return controlled
        candidate = type(current).__name__
        if re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]{0,127}", candidate):
            selected = candidate
        current = current.__cause__ or current.__context__
    return selected


def main() -> None:
    parser = argparse.ArgumentParser(prog="knowledge-code-indexer")
    parser.add_argument("--version", action="version", version=WORKER_BUILD)
    subparsers = parser.add_subparsers(dest="command", required=True)
    subparsers.add_parser("sync", help="Read one IndexRequest as JSON from stdin")
    serve = subparsers.add_parser("serve", help="Run the internal indexing/search service")
    serve.add_argument("--host", default="127.0.0.1")
    serve.add_argument("--port", default=8091, type=int)
    args = parser.parse_args()

    if args.command == "sync":
        raise SystemExit(_sync_from_stdin())
    if args.host not in {"127.0.0.1", "localhost", "::1"} and not os.getenv(
        "KNOWLEDGE_COCOINDEX_TOKEN", ""
    ).strip():
        parser.error("non-loopback serving requires KNOWLEDGE_COCOINDEX_TOKEN")
    uvicorn.run("knowledge_indexer.service:app", host=args.host, port=args.port)


if __name__ == "__main__":
    main()

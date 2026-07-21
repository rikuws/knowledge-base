from __future__ import annotations

import asyncio
import contextlib
import hashlib
import os
import pathlib
from collections.abc import AsyncIterator
from dataclasses import dataclass
from typing import Annotated, NamedTuple

import asyncpg
import cocoindex as coco
from cocoindex.connectors import postgres
from cocoindex.ops.text import RecursiveSplitter, detect_code_language
from cocoindex.resources.chunk import Chunk
from cocoindex.resources.file import FileLike, PatternFilePathMatcher
from cocoindex.resources.id import IdGenerator
from numpy.typing import NDArray

from .database import inspect_target, postgres_url
from .embeddings import (
    GRANITE_CODE_DIMENSIONS,
    GRANITE_DOCUMENT_INPUT_CONTRACT,
    GraniteCocoIndexEmbedder,
    embedding_settings,
)
from .models import IndexRequest
from .safe_files import SafeRepositoryFile, discover_repository_files


PG_DB = coco.ContextKey[asyncpg.Pool]("knowledge_code_db")
EMBEDDER = coco.ContextKey[GraniteCocoIndexEmbedder](
    "knowledge_code_embedder", detect_change=True
)

_splitter = RecursiveSplitter()


def cocoindex_db_path() -> pathlib.Path:
    """Resolve durable CocoIndex processing state outside the source checkout."""
    configured = os.getenv("COCOINDEX_DB", "").strip()
    if configured:
        path = pathlib.Path(configured).expanduser()
    else:
        state_home = os.getenv("XDG_STATE_HOME", "").strip()
        state_root = (
            pathlib.Path(state_home).expanduser()
            if state_home
            else pathlib.Path.home() / ".local" / "state"
        )
        path = state_root / "knowledge-base" / "cocoindex.db"
    if not path.is_absolute():
        path = pathlib.Path.cwd() / path
    path = path.resolve(strict=False)
    path.parent.mkdir(parents=True, exist_ok=True)
    return path


@dataclass
class CodeEmbedding:
    id: int
    filename: str
    language: str
    code: str
    embedding: Annotated[NDArray, EMBEDDER]
    embedding_model: str
    embedding_revision: str
    embedding_generation: str
    embedding_role: str
    embedding_dimensions: int
    embedding_input_contract: str
    start_line: int
    end_line: int


@dataclass
class CodeDocument:
    filename: str
    language: str
    content: str
    content_hash: str


class IndexRunResult(NamedTuple):
    document_count: int
    chunk_count: int
    tombstone_count: int
    revision: str
    oversized_file_skip_count: int


@coco.lifespan
async def coco_lifespan(builder: coco.EnvironmentBuilder) -> AsyncIterator[None]:
    builder.settings.db_path = cocoindex_db_path()
    settings = embedding_settings()
    async with asyncpg.create_pool(postgres_url()) as pool:
        builder.provide(PG_DB, pool)
        builder.provide(
            EMBEDDER,
            GraniteCocoIndexEmbedder(settings, dimensions=GRANITE_CODE_DIMENSIONS),
        )
        yield


@coco.fn
async def process_chunk(
    chunk: Chunk,
    filename: pathlib.PurePath,
    language: str,
    id_gen: IdGenerator,
    table: postgres.TableTarget[CodeEmbedding],
    embedding_model: str,
    embedding_revision: str,
    embedding_generation: str,
    embedding_role: str,
    embedding_dimensions: int,
    embedding_input_contract: str,
) -> None:
    embedding = await coco.use_context(EMBEDDER).embed_document(chunk.text)
    table.declare_row(
        row=CodeEmbedding(
            id=await id_gen.next_id(f"{filename}\0{chunk.text}"),
            filename=str(filename),
            language=language,
            code=chunk.text,
            embedding=embedding,
            embedding_model=embedding_model,
            embedding_revision=embedding_revision,
            embedding_generation=embedding_generation,
            embedding_role=embedding_role,
            embedding_dimensions=embedding_dimensions,
            embedding_input_contract=embedding_input_contract,
            start_line=chunk.start.line,
            end_line=chunk.end.line,
        )
    )


@coco.fn(memo=True)
async def process_file(
    file: FileLike,
    table: postgres.TableTarget[CodeEmbedding],
    document_table: postgres.TableTarget[CodeDocument],
    embedding_model: str,
    embedding_revision: str,
    embedding_generation: str,
    embedding_role: str,
    embedding_dimensions: int,
    embedding_input_contract: str,
) -> None:
    raw_content = await file.read()
    text = raw_content.decode("utf-8", errors="strict")
    if not text or "\x00" in text:
        return
    language_value = detect_code_language(filename=str(file.file_path.path.name))
    language = str(language_value or "text")
    document_table.declare_row(
        row=CodeDocument(
            filename=file.file_path.path.as_posix(),
            language=language,
            content=text,
            content_hash=hashlib.sha256(raw_content).hexdigest(),
        )
    )
    chunks = _splitter.split(
        text,
        chunk_size=1_200,
        min_chunk_size=250,
        chunk_overlap=250,
        language=language_value,
    )
    await coco.map(
        process_chunk,
        chunks,
        file.file_path.path,
        language,
        IdGenerator(),
        table,
        embedding_model,
        embedding_revision,
        embedding_generation,
        embedding_role,
        embedding_dimensions,
        embedding_input_contract,
    )


async def repository_items(
    files: tuple[tuple[str, SafeRepositoryFile], ...],
) -> AsyncIterator[tuple[str, SafeRepositoryFile]]:
    for item in files:
        yield item


@coco.fn
async def app_main(
    sourcedir: pathlib.Path,
    target_table_name: str,
    document_target_table_name: str,
    included_patterns: list[str],
    excluded_patterns: list[str],
    maximum_file_bytes: int,
    maximum_file_count: int,
    maximum_total_bytes: int,
    maximum_directory_count: int,
    maximum_traversal_depth: int,
    maximum_visited_entry_count: int,
    embedding_model: str,
    embedding_revision: str,
    embedding_generation: str,
    embedding_role: str,
    embedding_dimensions: int,
    embedding_input_contract: str,
) -> int:
    target_table = await postgres.mount_table_target(
        PG_DB,
        table_name=target_table_name,
        table_schema=await postgres.TableSchema.from_class(CodeEmbedding, primary_key=["id"]),
    )
    target_table.declare_vector_index(column="embedding")
    document_table = await postgres.mount_table_target(
        PG_DB,
        table_name=document_target_table_name,
        table_schema=await postgres.TableSchema.from_class(CodeDocument, primary_key=["filename"]),
    )
    matcher = PatternFilePathMatcher(
        included_patterns=included_patterns,
        excluded_patterns=excluded_patterns,
    )
    discovery = await asyncio.to_thread(
        discover_repository_files,
        sourcedir,
        matcher,
        maximum_file_bytes,
        maximum_file_count,
        maximum_total_bytes,
        maximum_directory_count,
        maximum_traversal_depth,
        maximum_visited_entry_count,
    )
    await coco.mount_each(
        process_file,
        repository_items(discovery.files),
        target_table,
        document_table,
        embedding_model,
        embedding_revision,
        embedding_generation,
        embedding_role,
        embedding_dimensions,
        embedding_input_contract,
    )
    return discovery.oversized_file_skip_count


def build_app(request: IndexRequest) -> coco.App:
    settings = embedding_settings()
    return coco.App(
        coco.AppConfig(name=request.app_name),
        app_main,
        sourcedir=request.canonical_root,
        target_table_name=request.target_table,
        document_target_table_name=request.document_target_table,
        included_patterns=request.allow_globs,
        excluded_patterns=request.deny_globs,
        maximum_file_bytes=request.maximum_file_bytes,
        maximum_file_count=request.maximum_file_count,
        maximum_total_bytes=request.maximum_total_bytes,
        maximum_directory_count=request.maximum_directory_count,
        maximum_traversal_depth=request.maximum_traversal_depth,
        maximum_visited_entry_count=request.maximum_visited_entry_count,
        embedding_model=settings.model,
        embedding_revision=settings.revision,
        embedding_generation=settings.code_generation,
        embedding_role="document",
        embedding_dimensions=GRANITE_CODE_DIMENSIONS,
        embedding_input_contract=GRANITE_DOCUMENT_INPUT_CONTRACT,
    )


async def run_index(request: IndexRequest) -> IndexRunResult:
    if request.mode == "live":
        raise ValueError(
            "live mode is intentionally started by the worker supervisor, not a bounded sync request"
        )
    async with source_index_lock(request):
        app = build_app(request)
        try:
            return await update_and_inspect(
                app,
                request,
                full_reprocess=request.mode == "full",
            )
        except Exception as failure:
            mismatch = relation_state_mismatch(failure)
            if mismatch is None:
                raise
            # CocoIndex tracks target lifecycle in its LMDB state. If that local state
            # is intentionally relocated or lost while a prior failed run left its
            # deterministic staging tables behind, the first update attempts CREATE
            # TABLE again. The inverse mismatch happens if PostgreSQL is reset while
            # LMDB still records the targets. These tables are worker-owned and are
            # never reader-facing, so reset only this app and source pair, then rebuild
            # it completely. Stable documents/code_chunks remain owned by Kotlin.
            await reset_stale_staging_targets(
                app,
                request,
                tolerate_missing_app_state=mismatch == "duplicate",
            )
            try:
                return await update_and_inspect(app, request, full_reprocess=False)
            except Exception as retry_failure:
                if relation_state_mismatch(retry_failure) is not None:
                    raise StagingRecoveryExhaustedError() from None
                raise


class StagingRecoveryExhaustedError(RuntimeError):
    safe_failure_type = "StagingRecoveryExhaustedError"

    def __init__(self) -> None:
        super().__init__("CocoIndex staging recovery failed")


@contextlib.asynccontextmanager
async def source_index_lock(request: IndexRequest):
    connection = await asyncpg.connect(postgres_url())
    try:
        await connection.execute("SELECT pg_advisory_lock($1)", source_lock_key(request))
        yield
    finally:
        # PostgreSQL releases session-level advisory locks when the connection
        # closes, including process-failure and cancellation paths.
        await connection.close()


def source_lock_key(request: IndexRequest) -> int:
    unsigned = int(request.source_key, 16)
    return unsigned if unsigned < 2**63 else unsigned - 2**64


async def update_and_inspect(
    app: coco.App,
    request: IndexRequest,
    *,
    full_reprocess: bool,
) -> IndexRunResult:
    oversized_file_skip_count = await asyncio.to_thread(
        app.update_blocking,
        full_reprocess=full_reprocess,
    )
    if type(oversized_file_skip_count) is not int or oversized_file_skip_count < 0:
        raise TypeError("CocoIndex returned an invalid oversized-file skip count")
    document_count, chunk_count, tombstone_count, revision = await inspect_target(request)
    return IndexRunResult(
        document_count=document_count,
        chunk_count=chunk_count,
        tombstone_count=tombstone_count,
        revision=revision,
        oversized_file_skip_count=oversized_file_skip_count,
    )


async def reset_stale_staging_targets(
    app: coco.App,
    request: IndexRequest,
    *,
    tolerate_missing_app_state: bool,
) -> None:
    # Use CocoIndex's own source-app drop first so its local tracking state is
    # cleared when present. A missing tracking record makes this a no-op, so the
    # explicit, deterministic table drop below closes the opposite mismatch too.
    try:
        await asyncio.to_thread(app.drop_blocking)
    except ValueError:
        if not tolerate_missing_app_state:
            raise
    connection = await asyncpg.connect(postgres_url())
    try:
        async with connection.transaction():
            await connection.execute(
                f'DROP TABLE IF EXISTS "{request.target_table}", '
                f'"{request.document_target_table}"'
            )
    finally:
        await connection.close()


def relation_state_mismatch(failure: BaseException) -> str | None:
    current: BaseException | None = failure
    seen: set[int] = set()
    for _ in range(16):
        if current is None or id(current) in seen:
            return None
        seen.add(id(current))
        if isinstance(current, asyncpg.DuplicateTableError):
            return "duplicate"
        if isinstance(current, asyncpg.UndefinedTableError):
            return "missing"
        current = current.__cause__ or current.__context__
    return None

from __future__ import annotations

import hashlib
import math
import os
import pathlib
from collections.abc import Iterable, Mapping, Sized
from typing import Any

import asyncpg
from pgvector.asyncpg import register_vector

from .embeddings import (
    GRANITE_CODE_DIMENSIONS,
    GRANITE_DOCUMENT_INPUT_CONTRACT,
    GraniteEmbeddingSettings,
    embedding_settings,
)
from .models import CodeSearchHit, IndexRequest, SearchRequest
from .safe_files import UnsafeRepositoryPathError, validate_repository_file


CODE_EMBEDDING_DIMENSIONS = GRANITE_CODE_DIMENSIONS

CODE_SEMANTIC_SEARCH_SQL = """
    SELECT code.id, code.source_id, code.document_id, code.filename,
           code.language, code.content, code.start_line, code.end_line,
           1.0 - (code_embedding.embedding <=> $1::vector) AS score
    FROM code_chunks AS code
    JOIN code_chunk_embeddings AS code_embedding
      ON code_embedding.code_chunk_id = code.id
     AND code_embedding.generation_id = $10
    JOIN embedding_generations AS embedding_generation
      ON embedding_generation.id = code_embedding.generation_id
     AND embedding_generation.id = $10
     AND embedding_generation.corpus = 'code'
     AND embedding_generation.dimensions = 384
     AND embedding_generation.status = 'active'
    JOIN documents AS document ON document.id = code.document_id
    JOIN sources AS source ON source.id = document.source_id
    WHERE code.source_id = ANY($2::text[])
      AND document.deleted_at IS NULL
      AND EXISTS (
          SELECT 1 FROM source_acl AS source_allow
          WHERE source_allow.source_id = source.id
            AND source_allow.permission = 'read'
            AND source_allow.effect = 'allow'
            AND source_allow.principal_id = ANY($6::text[])
      )
      AND NOT EXISTS (
          SELECT 1 FROM source_acl AS source_deny
          WHERE source_deny.source_id = source.id
            AND source_deny.permission = 'read'
            AND source_deny.effect = 'deny'
            AND source_deny.principal_id = ANY($6::text[])
      )
      AND EXISTS (
          SELECT 1 FROM document_acl AS document_allow
          WHERE document_allow.document_id = document.id
            AND document_allow.permission = 'read'
            AND document_allow.effect = 'allow'
            AND document_allow.principal_id = ANY($6::text[])
      )
      AND NOT EXISTS (
          SELECT 1 FROM document_acl AS document_deny
          WHERE document_deny.document_id = document.id
            AND document_deny.permission = 'read'
            AND document_deny.effect = 'deny'
            AND document_deny.principal_id = ANY($6::text[])
      )
      AND (
          cardinality($3::text[]) = 0
          OR code.document_id = ANY($3::text[])
      )
      AND (
          cardinality($4::text[]) = 0
          OR lower(coalesce(code.language, '')) = ANY($4::text[])
      )
      AND (
          cardinality($5::text[]) = 0
          OR (
              NOT EXISTS (
                  SELECT 1
                  FROM unnest($5::text[]) AS requested_project(project_id)
                  WHERE NOT (
                      EXISTS (
                          SELECT 1 FROM project_acl AS project_allow
                          WHERE project_allow.project_id = requested_project.project_id
                            AND project_allow.permission = 'read'
                            AND project_allow.effect = 'allow'
                            AND project_allow.principal_id = ANY($6::text[])
                      )
                      AND NOT EXISTS (
                          SELECT 1 FROM project_acl AS project_deny
                          WHERE project_deny.project_id = requested_project.project_id
                            AND project_deny.permission = 'read'
                            AND project_deny.effect = 'deny'
                            AND project_deny.principal_id = ANY($6::text[])
                      )
                  )
              )
              AND EXISTS (
                  SELECT 1
                  FROM document_projects AS mapping
                  WHERE mapping.document_id = code.document_id
                    AND mapping.project_id = ANY($5::text[])
              )
          )
      )
      AND (
          $7::timestamptz IS NULL
          OR document.source_updated_at >= $7
      )
      AND (
          $8::timestamptz IS NULL
          OR document.source_updated_at <= $8
      )
    ORDER BY code_embedding.embedding <=> $1::vector
    LIMIT $9
"""


def postgres_url() -> str:
    value = os.getenv("POSTGRES_URL") or os.getenv("KNOWLEDGE_INDEXER_DATABASE_URL")
    if not value:
        raise RuntimeError("POSTGRES_URL is required by the CocoIndex worker")
    if value.startswith("jdbc:"):
        value = value.removeprefix("jdbc:")
    return value


async def _register_vector(connection: asyncpg.Connection) -> None:
    await register_vector(connection)


async def create_pool() -> asyncpg.Pool:
    return await asyncpg.create_pool(postgres_url(), init=_register_vector)


def _digest_value(digest: Any, value: Any) -> None:
    encoded = str(value if value is not None else "").encode("utf-8")
    digest.update(len(encoded).to_bytes(8, byteorder="big", signed=False))
    digest.update(encoded)


def _stable_chunk_id(request: IndexRequest, row: Mapping[str, Any]) -> str:
    return f"code_{request.source_key}_{row['id']}"


def _tombstone_count(previous_ids: Iterable[str], current_ids: Iterable[str]) -> int:
    return len(set(previous_ids) - set(current_ids))


def _validate_embedding_dimensions(rows: Iterable[Mapping[str, Any]]) -> None:
    invalid = {
        int(row["embedding_dimensions"] or 0)
        for row in rows
        if int(row["embedding_dimensions"] or 0) != CODE_EMBEDDING_DIMENSIONS
    }
    if invalid:
        widths = ", ".join(str(width) for width in sorted(invalid))
        raise RuntimeError(
            "CocoIndex produced incompatible code embedding dimensions "
            f"({widths}); the stable schema requires {CODE_EMBEDDING_DIMENSIONS}"
        )


def _validate_embedding_identity(
    rows: Iterable[Mapping[str, Any]],
    settings: GraniteEmbeddingSettings,
) -> None:
    for row in rows:
        if (
            row["embedding_model"] != settings.model
            or row["embedding_revision"] != settings.revision
            or row["embedding_generation"] != settings.code_generation
            or row["embedding_role"] != "document"
            or int(row["declared_embedding_dimensions"] or 0) != CODE_EMBEDDING_DIMENSIONS
            or row["embedding_input_contract"] != GRANITE_DOCUMENT_INPUT_CONTRACT
        ):
            raise RuntimeError("CocoIndex produced incompatible code embedding identity")


def _validated_repository_filename(request: IndexRequest, raw: Any) -> str:
    if not isinstance(raw, str) or not raw or "\\" in raw or "\x00" in raw:
        raise RuntimeError("CocoIndex produced an unsafe repository filename")
    relative = pathlib.PurePosixPath(raw)
    if (
        relative.is_absolute()
        or not relative.parts
        or any(part in ("", ".", "..") for part in relative.parts)
        or relative.as_posix() != raw
    ):
        raise RuntimeError(f"CocoIndex produced an unsafe repository filename: {raw!r}")
    try:
        validate_repository_file(request.canonical_root, relative)
    except UnsafeRepositoryPathError as error:
        raise RuntimeError(
            f"CocoIndex filename is not a link-free repository file: {raw!r}"
        ) from error
    return relative.as_posix()


def _validated_document_rows(
    request: IndexRequest,
    rows: Iterable[Mapping[str, Any]],
) -> dict[str, Mapping[str, Any]]:
    documents: dict[str, Mapping[str, Any]] = {}
    for row in rows:
        filename = _validated_repository_filename(request, row["filename"])
        content = row["content"]
        if not isinstance(content, str) or not content:
            raise RuntimeError(f"CocoIndex produced an empty code document: {filename!r}")
        expected_hash = hashlib.sha256(content.encode("utf-8")).hexdigest()
        if row["content_hash"] != expected_hash:
            raise RuntimeError(f"CocoIndex code document hash mismatch: {filename!r}")
        if filename in documents:
            raise RuntimeError(f"CocoIndex produced a duplicate code document: {filename!r}")
        documents[filename] = row
    return documents


async def inspect_target(request: IndexRequest) -> tuple[int, int, int, str]:
    """Validate staged CocoIndex state without publishing it to reader tables.

    The Kotlin repository promotes these deterministic target tables inside the
    same transaction as source, prose-document, and tombstone updates. A worker
    failure therefore cannot independently mutate reader-visible evidence.
    """

    pool = await create_pool()
    try:
        async with pool.acquire() as connection:
            rows = await connection.fetch(
                f'''SELECT id, filename, language, code, embedding::text AS embedding,
                           vector_dims(embedding) AS embedding_dimensions,
                           embedding_model, embedding_revision, embedding_generation,
                           embedding_role,
                           embedding_dimensions AS declared_embedding_dimensions,
                           embedding_input_contract,
                           start_line, end_line
                    FROM "{request.target_table}"
                    ORDER BY filename, start_line, id'''
            )
            document_rows = await connection.fetch(
                f'''SELECT filename, language, content, content_hash
                    FROM "{request.document_target_table}"
                    ORDER BY filename'''
            )
            _validate_embedding_dimensions(rows)
            _validate_embedding_identity(rows, embedding_settings())
            documents = _validated_document_rows(request, document_rows)
            for row in rows:
                filename = _validated_repository_filename(request, row["filename"])
                if filename not in documents:
                    raise RuntimeError(
                        f"CocoIndex chunk has no safely captured source document: {filename!r}"
                    )
            revision = _target_revision(rows, document_rows)
            previous_chunk_ids = {
                row["id"]
                for row in await connection.fetch(
                    "SELECT id FROM code_chunks WHERE source_id = $1", request.source_id
                )
            }
            new_chunk_ids = {_stable_chunk_id(request, row) for row in rows}
            tombstones = _tombstone_count(previous_chunk_ids, new_chunk_ids)
            return len(documents), len(rows), tombstones, revision
    finally:
        await pool.close()


def _target_revision(
    rows: Iterable[Mapping[str, Any]],
    document_rows: Iterable[Mapping[str, Any]] = (),
) -> str:
    digest = hashlib.sha256()
    _digest_value(digest, "code-chunks-v2-granite-generation")
    for row in rows:
        for field in (
            "id",
            "filename",
            "language",
            "code",
            "embedding",
            "embedding_model",
            "embedding_revision",
            "embedding_generation",
            "embedding_role",
            "declared_embedding_dimensions",
            "embedding_input_contract",
            "start_line",
            "end_line",
        ):
            _digest_value(digest, row[field])
    _digest_value(digest, "code-documents-v1")
    for row in document_rows:
        for field in ("filename", "language", "content_hash"):
            _digest_value(digest, row[field])
    return digest.hexdigest()


async def semantic_search(
    request: SearchRequest,
    query_embedding: Any,
    pool: asyncpg.Pool | None = None,
    *,
    generation_id: str | None = None,
) -> list[CodeSearchHit]:
    # The caller must provide an already-authorized, non-empty source list. The sidecar
    # deliberately has no "search everything" mode that could bypass Kotlin ACL checks.
    if not isinstance(query_embedding, Sized) or len(query_embedding) != CODE_EMBEDDING_DIMENSIONS:
        raise RuntimeError(
            f"Query embedding has incompatible dimensions; expected {CODE_EMBEDDING_DIMENSIONS}"
        )
    if any(not math.isfinite(float(value)) for value in query_embedding):
        raise RuntimeError("Query embedding contains a non-finite value")

    owns_pool = pool is None
    active_pool = pool or await create_pool()
    active_generation_id = generation_id or embedding_settings().code_generation
    try:
        async with active_pool.acquire() as connection:
            async with connection.transaction():
                # Filtered HNSW scans can otherwise stop before enough ACL-safe rows
                # survive. Strict iterative scan expands only this generation-local
                # graph while retaining exact distance order.
                await connection.execute("SET LOCAL hnsw.iterative_scan = strict_order")
                rows = await connection.fetch(
                    CODE_SEMANTIC_SEARCH_SQL,
                    query_embedding,
                    request.source_ids,
                    request.document_ids,
                    request.languages,
                    request.project_ids,
                    request.principal_ids,
                    request.modified_after,
                    request.modified_before,
                    request.top_k,
                    active_generation_id,
                )
        return [
            CodeSearchHit(
                id=row["id"],
                sourceId=row["source_id"],
                documentId=row["document_id"],
                filename=row["filename"],
                language=row["language"],
                content=row["content"],
                startLine=row["start_line"],
                endLine=row["end_line"],
                score=float(row["score"]),
            )
            for row in rows
        ]
    finally:
        if owns_pool:
            await active_pool.close()

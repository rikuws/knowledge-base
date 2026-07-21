import hashlib
import pathlib

import pytest

from knowledge_indexer.database import (
    CODE_EMBEDDING_DIMENSIONS,
    CODE_SEMANTIC_SEARCH_SQL,
    _stable_chunk_id,
    _target_revision,
    _tombstone_count,
    _validated_document_rows,
    _validated_repository_filename,
    _validate_embedding_dimensions,
    _validate_embedding_identity,
    semantic_search,
)
from knowledge_indexer.embeddings import (
    GRANITE_DOCUMENT_INPUT_CONTRACT,
    GraniteEmbeddingSettings,
)
from knowledge_indexer.models import IndexRequest, SearchRequest


def request(tmp_path: pathlib.Path) -> IndexRequest:
    return IndexRequest.model_validate(
        {
            "operationId": "sync-one",
            "sourceId": "repo-one",
            "canonicalRoot": str(tmp_path),
            "allowGlobs": ["**/*.kt"],
            "denyGlobs": ["**/build/**"],
        }
    )


def row(**overrides: object) -> dict[str, object]:
    settings = GraniteEmbeddingSettings()
    value: dict[str, object] = {
        "id": 7,
        "filename": "src/Main.kt",
        "language": "kotlin",
        "code": "fun main() = Unit",
        "embedding": "[0.1,0.2]",
        "embedding_dimensions": CODE_EMBEDDING_DIMENSIONS,
        "embedding_model": settings.model,
        "embedding_revision": settings.revision,
        "embedding_generation": settings.code_generation,
        "embedding_role": "document",
        "declared_embedding_dimensions": CODE_EMBEDDING_DIMENSIONS,
        "embedding_input_contract": GRANITE_DOCUMENT_INPUT_CONTRACT,
        "start_line": 1,
        "end_line": 1,
    }
    value.update(overrides)
    return value


def test_target_revision_covers_locator_and_embedding_state() -> None:
    baseline = _target_revision([row()])

    assert _target_revision([row(start_line=2, end_line=2)]) != baseline
    assert _target_revision([row(language="java")]) != baseline
    assert _target_revision([row(embedding="[0.2,0.1]")]) != baseline


def document_row(**overrides: object) -> dict[str, object]:
    content = "fun main() = Unit\n"
    value: dict[str, object] = {
        "filename": "src/Main.kt",
        "language": "kotlin",
        "content": content,
        "content_hash": hashlib.sha256(content.encode()).hexdigest(),
    }
    value.update(overrides)
    return value


def test_target_revision_covers_full_document_state() -> None:
    baseline = _target_revision([row()], [document_row()])

    changed = document_row(content="fun main() = println(\"changed\")\n")
    changed["content_hash"] = hashlib.sha256(str(changed["content"]).encode()).hexdigest()
    assert _target_revision([row()], [changed]) != baseline


def test_stable_chunk_id_is_source_scoped(tmp_path: pathlib.Path) -> None:
    first = request(tmp_path)
    second = first.model_copy(update={"source_id": "repo-two"})

    assert _stable_chunk_id(first, row()) == _stable_chunk_id(first, row())
    assert _stable_chunk_id(first, row()) != _stable_chunk_id(second, row())


def test_rejects_target_embedding_width_mismatch() -> None:
    _validate_embedding_dimensions([row()])

    with pytest.raises(RuntimeError, match="requires 384"):
        _validate_embedding_dimensions([row(embedding_dimensions=768)])


def test_rejects_target_embedding_generation_mismatch() -> None:
    settings = GraniteEmbeddingSettings()
    _validate_embedding_identity([row()], settings)

    with pytest.raises(RuntimeError, match="embedding identity"):
        _validate_embedding_identity([row(embedding_generation="wrong")], settings)


def test_tombstones_count_replaced_ids_even_when_cardinality_is_unchanged() -> None:
    assert _tombstone_count({"old-a", "old-b"}, {"old-b", "new-c"}) == 1


def test_promoted_document_keeps_complete_non_empty_source(tmp_path: pathlib.Path) -> None:
    source = "package sample\n\nfun answer() = 42\n"
    source_path = tmp_path / "src" / "Main.kt"
    source_path.parent.mkdir()
    source_path.write_text(source)
    captured = document_row(content=source)
    captured["content_hash"] = hashlib.sha256(source.encode()).hexdigest()

    documents = _validated_document_rows(request(tmp_path), [captured])

    assert documents["src/Main.kt"]["content"] == source_path.read_text()
    with pytest.raises(RuntimeError, match="empty code document"):
        _validated_document_rows(request(tmp_path), [document_row(content="", content_hash="")])


def test_promotion_rejects_unsafe_and_any_symlinked_path(tmp_path: pathlib.Path) -> None:
    repository = tmp_path / "repository"
    repository.mkdir()
    inside = repository / "inside.py"
    inside.write_text("INSIDE = True\n")
    outside = tmp_path / "outside.py"
    outside.write_text("SECRET = True\n")
    outside_directory = tmp_path / "outside-directory"
    outside_directory.mkdir()
    (outside_directory / "nested.py").write_text("SECRET = True\n")
    try:
        (repository / "escape.py").symlink_to(outside)
        (repository / "inside-link.py").symlink_to(inside)
        (repository / "escape-directory").symlink_to(
            outside_directory,
            target_is_directory=True,
        )
    except OSError as error:
        pytest.skip(f"symlinks are unavailable: {error}")
    index_request = request(repository)

    assert _validated_repository_filename(index_request, "inside.py") == "inside.py"
    for unsafe in (
        str(outside),
        "../outside.py",
        "./src/Main.kt",
        "escape.py",
        "inside-link.py",
        "escape-directory/nested.py",
    ):
        with pytest.raises(RuntimeError, match="unsafe|link-free"):
            _validated_repository_filename(index_request, unsafe)


@pytest.mark.asyncio
async def test_semantic_search_binds_acl_subjects_before_vector_ranking() -> None:
    class FakeConnection:
        call: tuple[object, ...] | None = None
        executed: list[str]

        def __init__(self) -> None:
            self.executed = []

        async def fetch(self, *values: object) -> list[object]:
            self.call = values
            return []

        async def execute(self, statement: str) -> None:
            self.executed.append(statement)

        def transaction(self) -> "Transaction":
            return Transaction()

    class Transaction:
        async def __aenter__(self) -> None:
            return None

        async def __aexit__(self, *_: object) -> None:
            return None

    class Acquisition:
        def __init__(self, connection: FakeConnection) -> None:
            self.connection = connection

        async def __aenter__(self) -> FakeConnection:
            return self.connection

        async def __aexit__(self, *_: object) -> None:
            return None

    class FakePool:
        def __init__(self) -> None:
            self.connection = FakeConnection()

        def acquire(self) -> Acquisition:
            return Acquisition(self.connection)

    pool = FakePool()
    search_request = SearchRequest.model_validate(
        {
            "query": "guarded rollback",
            "sourceIds": ["repo-one"],
            "projectIds": ["project-one"],
            "principalIds": ["*", "user:reader-one", "group:engineering"],
            "topK": 20,
        }
    )

    assert await semantic_search(
        search_request,
        [0.01] * CODE_EMBEDDING_DIMENSIONS,
        pool=pool,  # type: ignore[arg-type]
    ) == []
    assert pool.connection.call is not None
    assert pool.connection.call[0] == CODE_SEMANTIC_SEARCH_SQL
    assert pool.connection.call[6] == search_request.principal_ids
    assert pool.connection.call[10] == GraniteEmbeddingSettings().code_generation
    assert pool.connection.executed == ["SET LOCAL hnsw.iterative_scan = strict_order"]
    for acl_table in ("source_acl", "document_acl", "project_acl"):
        assert CODE_SEMANTIC_SEARCH_SQL.index(f"FROM {acl_table}") < (
            CODE_SEMANTIC_SEARCH_SQL.index("ORDER BY code_embedding.embedding")
        )

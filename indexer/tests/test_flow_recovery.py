from __future__ import annotations

import contextlib
import pathlib

import asyncpg
import pytest

from knowledge_indexer import flow
from knowledge_indexer.models import IndexRequest


@contextlib.asynccontextmanager
async def unlocked(_request: IndexRequest):
    yield


def request(tmp_path: pathlib.Path, *, mode: str = "incremental") -> IndexRequest:
    return IndexRequest.model_validate(
        {
            "operationId": "sync-one",
            "sourceId": "repo-one",
            "canonicalRoot": str(tmp_path),
            "allowGlobs": ["**/*.kt"],
            "denyGlobs": ["**/build/**"],
            "mode": mode,
        }
    )


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "failure_type",
    [asyncpg.DuplicateTableError, asyncpg.UndefinedTableError],
)
async def test_relation_mismatch_reuses_app_and_rebuilds_once(
    tmp_path: pathlib.Path,
    monkeypatch: pytest.MonkeyPatch,
    failure_type: type[asyncpg.PostgresError],
) -> None:
    index_request = request(tmp_path)
    update_modes: list[bool] = []
    reset_requests: list[tuple[object, IndexRequest, bool]] = []

    class FakeApp:
        first_update = True

        def update_blocking(self, *, full_reprocess: bool = False) -> int:
            update_modes.append(full_reprocess)
            if self.first_update:
                self.first_update = False
                raise failure_type("synthetic relation mismatch")
            return 4

    app = FakeApp()

    async def fake_reset(
        reset_app: object,
        reset_request: IndexRequest,
        *,
        tolerate_missing_app_state: bool,
    ) -> None:
        reset_requests.append((reset_app, reset_request, tolerate_missing_app_state))

    async def fake_inspect(_request: IndexRequest) -> tuple[int, int, int, str]:
        return (2, 5, 0, "revision")

    monkeypatch.setattr(flow, "build_app", lambda _request: app)
    monkeypatch.setattr(flow, "source_index_lock", unlocked)
    monkeypatch.setattr(flow, "reset_stale_staging_targets", fake_reset)
    monkeypatch.setattr(flow, "inspect_target", fake_inspect)

    assert await flow.run_index(index_request) == flow.IndexRunResult(
        document_count=2,
        chunk_count=5,
        tombstone_count=0,
        revision="revision",
        oversized_file_skip_count=4,
    )
    assert update_modes == [False, False]
    assert reset_requests == [
        (app, index_request, failure_type is asyncpg.DuplicateTableError),
    ]


@pytest.mark.asyncio
async def test_full_mode_requests_full_reprocessing_without_recovery(
    tmp_path: pathlib.Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    index_request = request(tmp_path, mode="full")
    update_modes: list[bool] = []

    class FakeApp:
        def update_blocking(self, *, full_reprocess: bool = False) -> int:
            update_modes.append(full_reprocess)
            return 0

    async def fake_inspect(_request: IndexRequest) -> tuple[int, int, int, str]:
        return (1, 1, 0, "revision")

    monkeypatch.setattr(flow, "build_app", lambda _request: FakeApp())
    monkeypatch.setattr(flow, "source_index_lock", unlocked)
    monkeypatch.setattr(flow, "inspect_target", fake_inspect)

    assert await flow.run_index(index_request) == flow.IndexRunResult(
        document_count=1,
        chunk_count=1,
        tombstone_count=0,
        revision="revision",
        oversized_file_skip_count=0,
    )
    assert update_modes == [True]


@pytest.mark.asyncio
async def test_stale_target_reset_uses_only_hashed_worker_tables(
    tmp_path: pathlib.Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    index_request = request(tmp_path)
    statements: list[str] = []
    app_drop_count = 0

    class FakeApp:
        def drop_blocking(self) -> None:
            nonlocal app_drop_count
            app_drop_count += 1

    class FakeTransaction:
        async def __aenter__(self) -> None:
            return None

        async def __aexit__(self, *_args: object) -> None:
            return None

    class FakeConnection:
        closed = False

        def transaction(self) -> FakeTransaction:
            return FakeTransaction()

        async def execute(self, statement: str) -> None:
            statements.append(statement)

        async def close(self) -> None:
            self.closed = True

    connection = FakeConnection()

    async def fake_connect(_dsn: str) -> FakeConnection:
        return connection

    monkeypatch.setattr(flow.asyncpg, "connect", fake_connect)
    monkeypatch.setattr(flow, "postgres_url", lambda: "postgresql://synthetic")

    await flow.reset_stale_staging_targets(
        FakeApp(),
        index_request,
        tolerate_missing_app_state=False,
    )

    assert statements == [
        f'DROP TABLE IF EXISTS "{index_request.target_table}", '
        f'"{index_request.document_target_table}"'
    ]
    assert app_drop_count == 1
    assert connection.closed
    assert '"documents"' not in statements[0]
    assert '"code_chunks"' not in statements[0]


@pytest.mark.asyncio
async def test_duplicate_recovery_tolerates_app_drop_without_state(
    tmp_path: pathlib.Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    index_request = request(tmp_path)
    statements: list[str] = []

    class MissingStateApp:
        def drop_blocking(self) -> None:
            raise ValueError("synthetic missing app state")

    class FakeTransaction:
        async def __aenter__(self) -> None:
            return None

        async def __aexit__(self, *_args: object) -> None:
            return None

    class FakeConnection:
        def transaction(self) -> FakeTransaction:
            return FakeTransaction()

        async def execute(self, statement: str) -> None:
            statements.append(statement)

        async def close(self) -> None:
            return None

    async def fake_connect(_dsn: str) -> FakeConnection:
        return FakeConnection()

    monkeypatch.setattr(flow.asyncpg, "connect", fake_connect)
    monkeypatch.setattr(flow, "postgres_url", lambda: "postgresql://synthetic")

    await flow.reset_stale_staging_targets(
        MissingStateApp(),
        index_request,
        tolerate_missing_app_state=True,
    )

    assert len(statements) == 1


def test_relation_mismatch_finds_nested_typed_error_without_messages() -> None:
    duplicate = asyncpg.DuplicateTableError("sensitive relation name")
    wrapped = ValueError("sensitive wrapper")
    wrapped.__cause__ = duplicate

    assert flow.relation_state_mismatch(wrapped) == "duplicate"
    assert flow.relation_state_mismatch(RuntimeError("unrelated")) is None


def test_source_lock_key_is_stable_signed_bigint(tmp_path: pathlib.Path) -> None:
    index_request = request(tmp_path)

    assert flow.source_lock_key(index_request) == flow.source_lock_key(index_request)
    assert -(2**63) <= flow.source_lock_key(index_request) < 2**63

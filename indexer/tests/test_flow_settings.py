from __future__ import annotations

import pathlib

import pytest

from knowledge_indexer.flow import cocoindex_db_path


def test_cocoindex_db_path_prefers_explicit_override(
    tmp_path: pathlib.Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    configured = tmp_path / "configured" / "index-state.db"
    monkeypatch.setenv("COCOINDEX_DB", str(configured))
    monkeypatch.setenv("XDG_STATE_HOME", str(tmp_path / "ignored"))

    assert cocoindex_db_path() == configured
    assert configured.parent.is_dir()


def test_cocoindex_db_path_uses_xdg_state_home(
    tmp_path: pathlib.Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    state_home = tmp_path / "state"
    monkeypatch.delenv("COCOINDEX_DB", raising=False)
    monkeypatch.setenv("XDG_STATE_HOME", str(state_home))

    expected = state_home / "knowledge-base" / "cocoindex.db"
    assert cocoindex_db_path() == expected
    assert expected.parent.is_dir()

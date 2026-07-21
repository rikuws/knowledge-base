from __future__ import annotations

from typing import Any

import numpy as np
import pytest
from cocoindex.ops.sentence_transformers import SentenceTransformerEmbedder

from knowledge_indexer.embeddings import (
    DEFAULT_GRANITE_EMBED_MODEL,
    DEFAULT_GRANITE_EMBED_REVISION,
    GRANITE_CODE_DIMENSIONS,
    GRANITE_DOCUMENT_INPUT_CONTRACT,
    GRANITE_PROSE_DIMENSIONS,
    GRANITE_QUERY_INPUT_CONTRACT,
    MAX_EMBEDDING_BATCH_SIZE,
    GraniteCocoIndexEmbedder,
    GraniteEmbeddingRuntime,
    GraniteEmbeddingSettings,
    _validate_text_batch,
    input_contract,
)


class FakeGraniteModel:
    def __init__(self, *, truncate_dim: int | None = None) -> None:
        self.truncate_dim = truncate_dim
        self.device = "cpu"
        self.prompts = {"query": "", "document": ""}
        self.calls: list[tuple[str, dict[str, Any]]] = []

    def get_embedding_dimension(self) -> int:
        return min(768, self.truncate_dim) if self.truncate_dim is not None else 768

    def encode_document(self, texts: list[str], **kwargs: Any) -> np.ndarray:
        self.calls.append(("document", kwargs))
        return self._vectors(texts, int(kwargs["truncate_dim"]))

    def encode_query(self, texts: list[str], **kwargs: Any) -> np.ndarray:
        self.calls.append(("query", kwargs))
        return self._vectors(texts, int(kwargs["truncate_dim"]))

    def tokenize(self, texts: list[str]) -> dict[str, np.ndarray]:
        return {"attention_mask": np.ones((len(texts), 3), dtype=np.int64)}

    @staticmethod
    def _vectors(texts: list[str], dimensions: int) -> np.ndarray:
        values = np.zeros((len(texts), dimensions), dtype=np.float32)
        values[:, 0] = 3.0
        values[:, 1] = 4.0
        if dimensions > GRANITE_CODE_DIMENSIONS:
            values[:, GRANITE_CODE_DIMENSIONS] = 12.0
        return values


def test_default_settings_are_pinned_and_generation_scoped() -> None:
    settings = GraniteEmbeddingSettings()

    assert settings.model == DEFAULT_GRANITE_EMBED_MODEL
    assert settings.revision == DEFAULT_GRANITE_EMBED_REVISION
    assert settings.code_generation == (
        f"{DEFAULT_GRANITE_EMBED_MODEL}@{DEFAULT_GRANITE_EMBED_REVISION}:code:384"
    )
    assert settings.prose_generation == (
        f"{DEFAULT_GRANITE_EMBED_MODEL}@{DEFAULT_GRANITE_EMBED_REVISION}:prose:768"
    )
    assert input_contract("document") == GRANITE_DOCUMENT_INPUT_CONTRACT
    assert input_contract("query") == GRANITE_QUERY_INPUT_CONTRACT


def test_settings_reject_mutable_revision_and_invalid_device() -> None:
    with pytest.raises(RuntimeError, match="pinned 40-character"):
        GraniteEmbeddingSettings(revision="main")
    with pytest.raises(RuntimeError, match="DEVICE"):
        GraniteEmbeddingSettings(device="mps; unsafe")


def test_runtime_routes_roles_and_normalizes_after_mrl_truncation() -> None:
    model = FakeGraniteModel()
    captured: dict[str, Any] = {}

    def factory(model_id: str, **kwargs: Any) -> FakeGraniteModel:
        captured.update(model_id=model_id, **kwargs)
        return model

    runtime = GraniteEmbeddingRuntime(GraniteEmbeddingSettings(), model_factory=factory)

    code = runtime.embed(["fun main() = Unit"], input_type="document", dimensions=384)
    prose = runtime.embed(["Miten palvelu toimii?"], input_type="query", dimensions=768)

    assert captured["revision"] == DEFAULT_GRANITE_EMBED_REVISION
    assert captured["truncate_dim"] is None
    assert [call[0] for call in model.calls] == ["document", "query"]
    assert model.calls[0][1]["normalize_embeddings"] is False
    assert code.vectors.shape == (1, GRANITE_CODE_DIMENSIONS)
    assert prose.vectors.shape == (1, GRANITE_PROSE_DIMENSIONS)
    assert np.linalg.norm(code.vectors[0]) == pytest.approx(1.0)
    assert np.linalg.norm(prose.vectors[0]) == pytest.approx(1.0)
    assert code.prompt_tokens == 3


@pytest.mark.asyncio
async def test_coco_embedder_uses_document_role_then_truncates_and_normalizes(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    calls: list[tuple[str, bool]] = []

    async def fake_embed(
        _self: object,
        _text: str,
        prompt_name: str | None = None,
        normalize_embeddings: bool = True,
    ) -> np.ndarray:
        calls.append((str(prompt_name), normalize_embeddings))
        vector = np.zeros(768, dtype=np.float32)
        vector[0] = 3.0
        vector[1] = 4.0
        vector[500] = 12.0
        return vector

    monkeypatch.setattr(SentenceTransformerEmbedder, "embed", fake_embed)
    embedder = GraniteCocoIndexEmbedder(GraniteEmbeddingSettings())

    vector = await embedder.embed_document("private code")

    assert calls == [("document", False)]
    assert vector.shape == (GRANITE_CODE_DIMENSIONS,)
    assert np.linalg.norm(vector) == pytest.approx(1.0)


def test_embedding_batches_have_explicit_item_and_character_bounds() -> None:
    _validate_text_batch(["bounded"] * MAX_EMBEDDING_BATCH_SIZE)

    with pytest.raises(ValueError, match="1-64"):
        _validate_text_batch([])
    with pytest.raises(ValueError, match="1-64"):
        _validate_text_batch(["x"] * (MAX_EMBEDDING_BATCH_SIZE + 1))
    with pytest.raises(ValueError, match="non-blank"):
        _validate_text_batch(["   "])

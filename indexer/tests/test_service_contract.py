from __future__ import annotations

from types import SimpleNamespace

import numpy as np
import pytest
from fastapi import HTTPException, Request

from knowledge_indexer.embeddings import (
    GRANITE_DOCUMENT_INPUT_CONTRACT,
    GRANITE_QUERY_INPUT_CONTRACT,
    EmbeddingBatch,
    GraniteEmbeddingSettings,
)
from knowledge_indexer.models import EmbeddingRequest
from knowledge_indexer.service import (
    _has_valid_service_token,
    _require_service_token,
    embeddings,
    health,
    reject_oversized_requests,
)


def test_semantic_service_token_is_exact_and_constant_time_compared() -> None:
    assert _has_valid_service_token("anything", "")
    assert _has_valid_service_token("Bearer internal-secret", "internal-secret")
    assert not _has_valid_service_token("Bearer wrong", "internal-secret")
    assert not _has_valid_service_token("internal-secret", "internal-secret")


def http_request(
    state: object,
    *,
    authorization: str = "",
    content_length: str | None = None,
) -> Request:
    headers = []
    if authorization:
        headers.append((b"authorization", authorization.encode()))
    if content_length is not None:
        headers.append((b"content-length", content_length.encode()))
    return Request(
        {
            "type": "http",
            "method": "POST",
            "path": "/v1/embeddings",
            "headers": headers,
            "app": SimpleNamespace(state=state),
        }
    )


@pytest.mark.asyncio
async def test_embedding_endpoint_returns_openai_shape_and_pinned_identity() -> None:
    settings = GraniteEmbeddingSettings()

    class FakeRuntime:
        loaded = True
        resolved_device = "cpu"

        def embed(self, texts: list[str], **_: object) -> EmbeddingBatch:
            return EmbeddingBatch(
                vectors=np.ones((len(texts), 768), dtype=np.float32),
                prompt_tokens=7,
            )

    state = SimpleNamespace(embedding_settings=settings, embedding_runtime=FakeRuntime())
    response = await embeddings(
        EmbeddingRequest.model_validate(
            {
                "model": settings.model,
                "input": ["first", "second"],
                "dimensions": 768,
                "input_type": "query",
                "encoding_format": "float",
            }
        ),
        http_request(state),
    )
    payload = response.model_dump(by_alias=True)

    assert payload["object"] == "list"
    assert [item["index"] for item in payload["data"]] == [0, 1]
    assert payload["revision"] == settings.revision
    assert payload["generation"] == settings.prose_generation
    assert payload["inputContract"] == GRANITE_QUERY_INPUT_CONTRACT
    assert payload["generationInputContract"] == GRANITE_DOCUMENT_INPUT_CONTRACT
    assert payload["usage"] == {"prompt_tokens": 7, "total_tokens": 7}


@pytest.mark.asyncio
async def test_health_proves_model_is_warm_and_exposes_both_generations() -> None:
    settings = GraniteEmbeddingSettings()
    runtime = SimpleNamespace(loaded=True, resolved_device="mps")
    payload = await health(
        http_request(
            SimpleNamespace(embedding_settings=settings, embedding_runtime=runtime)
        )
    )

    assert payload["ready"] is True
    assert payload["warm"] is True
    assert payload["revision"] == settings.revision
    assert payload["generations"] == {
        "prose": settings.prose_generation,
        "code": settings.code_generation,
    }
    assert payload["generationInputContract"] == GRANITE_DOCUMENT_INPUT_CONTRACT


def test_configured_token_is_required_for_every_post(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("KNOWLEDGE_COCOINDEX_TOKEN", "internal-secret")

    with pytest.raises(HTTPException) as failure:
        _require_service_token(http_request(SimpleNamespace()))

    assert failure.value.status_code == 401


@pytest.mark.asyncio
async def test_post_body_bound_rejects_missing_or_oversized_content_length() -> None:
    async def must_not_continue(_request: Request) -> None:
        raise AssertionError("bounded middleware must reject before request parsing")

    missing = await reject_oversized_requests(
        http_request(SimpleNamespace()),
        must_not_continue,
    )
    oversized = await reject_oversized_requests(
        http_request(SimpleNamespace(), content_length=str(2 * 1024 * 1024 + 1)),
        must_not_continue,
    )

    assert missing.status_code == 411
    assert oversized.status_code == 413

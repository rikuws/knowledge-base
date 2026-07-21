from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
import hmac
import os
from typing import Any

from fastapi import FastAPI, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from .database import create_pool, semantic_search
from .embeddings import (
    GRANITE_CODE_DIMENSIONS,
    GRANITE_DOCUMENT_INPUT_CONTRACT,
    GRANITE_NATIVE_DIMENSIONS,
    GRANITE_PROSE_DIMENSIONS,
    GRANITE_QUERY_INPUT_CONTRACT,
    GRANITE_SUPPORTED_DIMENSIONS,
    MAX_EMBEDDING_BATCH_SIZE,
    MAX_EMBEDDING_REQUEST_BYTES,
    GraniteEmbeddingRuntime,
    embedding_settings,
    input_contract,
)
from .models import (
    EmbeddingData,
    EmbeddingRequest,
    EmbeddingResponse,
    EmbeddingUsage,
    SearchRequest,
    SearchResponse,
)


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncIterator[None]:
    settings = embedding_settings()
    runtime = GraniteEmbeddingRuntime(settings)
    # Loading and dimension validation are part of startup readiness. A process
    # that cannot fetch or initialize the pinned model never reports healthy.
    await asyncio.to_thread(runtime.load)
    pool = await create_pool()
    app.state.database_pool = pool
    app.state.embedding_runtime = runtime
    app.state.embedding_settings = settings
    try:
        yield
    finally:
        await pool.close()


app = FastAPI(
    title="Knowledge Base CocoIndex Worker",
    version="0.1.0",
    docs_url=None,
    redoc_url=None,
    lifespan=lifespan,
)


@app.middleware("http")
async def reject_oversized_requests(request: Request, call_next: Any) -> Any:
    content_length = request.headers.get("content-length")
    if request.method in {"POST", "PUT", "PATCH"}:
        if content_length is None:
            # Reject chunked/missing-length bodies before FastAPI can buffer an
            # attacker-controlled amount. Internal clients always send JSON with
            # a concrete Content-Length.
            return JSONResponse(
                status_code=411,
                content={"detail": "Content-Length required"},
            )
        try:
            length = int(content_length)
        except ValueError:
            return JSONResponse(status_code=400, content={"detail": "Invalid request"})
        if length < 0 or length > MAX_EMBEDDING_REQUEST_BYTES:
            return JSONResponse(status_code=413, content={"detail": "Request too large"})
    return await call_next(request)


@app.exception_handler(RequestValidationError)
async def invalid_request(_request: Request, _error: RequestValidationError) -> JSONResponse:
    # FastAPI's default validation payload includes the rejected input. Evidence
    # text is untrusted and sensitive, so return a content-free validation error.
    return JSONResponse(status_code=422, content={"detail": "Invalid request"})


def _has_valid_service_token(authorization: str, expected_token: str) -> bool:
    if not expected_token:
        return True
    supplied_token = (
        authorization.removeprefix("Bearer ")
        if authorization.startswith("Bearer ")
        else ""
    )
    return hmac.compare_digest(supplied_token, expected_token)


@app.get("/health")
async def health(request: Request) -> dict[str, Any]:
    runtime: GraniteEmbeddingRuntime = request.app.state.embedding_runtime
    settings = request.app.state.embedding_settings
    return {
        "status": "ok",
        "ready": True,
        "warm": runtime.loaded,
        "indexer": "cocoindex",
        "embeddingModel": settings.model,
        "model": settings.model,
        "revision": settings.revision,
        "revisionPinned": True,
        "backend": "sentence-transformers",
        "nativeDimensions": GRANITE_NATIVE_DIMENSIONS,
        "supportedDimensions": list(GRANITE_SUPPORTED_DIMENSIONS),
        "outputDimensions": {
            "prose": GRANITE_PROSE_DIMENSIONS,
            "code": GRANITE_CODE_DIMENSIONS,
        },
        "device": runtime.resolved_device,
        "generations": {
            "prose": settings.prose_generation,
            "code": settings.code_generation,
        },
        "proseGeneration": settings.prose_generation,
        "codeGeneration": settings.code_generation,
        "generationInputContract": GRANITE_DOCUMENT_INPUT_CONTRACT,
        "documentInputContract": GRANITE_DOCUMENT_INPUT_CONTRACT,
        "queryInputContract": GRANITE_QUERY_INPUT_CONTRACT,
        "maxBatchSize": MAX_EMBEDDING_BATCH_SIZE,
    }


def _require_service_token(http_request: Request) -> None:
    expected_token = os.getenv("KNOWLEDGE_COCOINDEX_TOKEN", "").strip()
    if not _has_valid_service_token(
        http_request.headers.get("authorization", ""),
        expected_token,
    ):
        raise HTTPException(status_code=401, detail="Unauthorized")


@app.post("/v1/embeddings", response_model=EmbeddingResponse)
async def embeddings(
    request: EmbeddingRequest,
    http_request: Request,
) -> EmbeddingResponse:
    _require_service_token(http_request)
    settings = http_request.app.state.embedding_settings
    if request.model != settings.model:
        raise HTTPException(status_code=400, detail="Unsupported embedding model")
    runtime: GraniteEmbeddingRuntime = http_request.app.state.embedding_runtime
    try:
        result = await asyncio.to_thread(
            runtime.embed,
            request.texts,
            input_type=request.input_type,
            dimensions=request.dimensions,
        )
    except ValueError:
        raise HTTPException(status_code=422, detail="Invalid embedding request") from None
    except Exception:
        raise HTTPException(status_code=503, detail="Embedding unavailable") from None

    return EmbeddingResponse(
        data=[
            EmbeddingData(index=index, embedding=vector.tolist())
            for index, vector in enumerate(result.vectors)
        ],
        model=settings.model,
        revision=settings.revision,
        generation=settings.generation(request.dimensions),
        dimensions=request.dimensions,
        input_type=request.input_type,
        input_contract=input_contract(request.input_type),
        generation_input_contract=GRANITE_DOCUMENT_INPUT_CONTRACT,
        usage=EmbeddingUsage(
            prompt_tokens=result.prompt_tokens,
            total_tokens=result.prompt_tokens,
        ),
    )


@app.post("/v1/search", response_model=SearchResponse, response_model_by_alias=True)
async def search(request: SearchRequest, http_request: Request) -> SearchResponse:
    _require_service_token(http_request)
    runtime: GraniteEmbeddingRuntime = http_request.app.state.embedding_runtime
    settings = http_request.app.state.embedding_settings
    try:
        result = await asyncio.to_thread(
            runtime.embed,
            [request.query],
            input_type="query",
            dimensions=GRANITE_CODE_DIMENSIONS,
        )
        hits = await semantic_search(
            request,
            result.vectors[0],
            pool=http_request.app.state.database_pool,
            generation_id=settings.code_generation,
        )
    except Exception:
        raise HTTPException(status_code=503, detail="Semantic search unavailable") from None
    return SearchResponse(hits=hits)

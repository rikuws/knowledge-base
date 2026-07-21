from __future__ import annotations

import os
import re
import threading
from dataclasses import dataclass
from functools import lru_cache
from typing import Any, Callable, Literal

import numpy as np
from cocoindex.ops.sentence_transformers import SentenceTransformerEmbedder
from cocoindex.resources import schema as coco_schema


DEFAULT_GRANITE_EMBED_MODEL = "ibm-granite/granite-embedding-311m-multilingual-r2"
DEFAULT_GRANITE_EMBED_REVISION = "44399559930365213510b1ee2eb15ded83374f0e"
GRANITE_NATIVE_DIMENSIONS = 768
GRANITE_CODE_DIMENSIONS = 384
GRANITE_PROSE_DIMENSIONS = 768
GRANITE_SUPPORTED_DIMENSIONS = (GRANITE_CODE_DIMENSIONS, GRANITE_PROSE_DIMENSIONS)
GRANITE_DOCUMENT_INPUT_CONTRACT = "granite-retrieval-document-v1"
GRANITE_QUERY_INPUT_CONTRACT = "granite-retrieval-query-v1"

MAX_EMBEDDING_BATCH_SIZE = 64
DEFAULT_INFERENCE_BATCH_SIZE = 8
MAX_EMBEDDING_TEXT_CHARACTERS = 131_072
MAX_EMBEDDING_BATCH_CHARACTERS = 262_144
MAX_EMBEDDING_REQUEST_BYTES = 2 * 1024 * 1024

EmbeddingInputType = Literal["document", "query"]


def input_contract(input_type: EmbeddingInputType) -> str:
    if input_type == "document":
        return GRANITE_DOCUMENT_INPUT_CONTRACT
    if input_type == "query":
        return GRANITE_QUERY_INPUT_CONTRACT
    raise ValueError("Unsupported Granite embedding input type")


@dataclass(frozen=True, slots=True)
class GraniteEmbeddingSettings:
    model: str = DEFAULT_GRANITE_EMBED_MODEL
    revision: str = DEFAULT_GRANITE_EMBED_REVISION
    device: str | None = None
    inference_batch_size: int = DEFAULT_INFERENCE_BATCH_SIZE

    def __post_init__(self) -> None:
        if (
            not self.model
            or len(self.model) > 256
            or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._/-]*", self.model)
        ):
            raise RuntimeError("GRANITE_EMBED_MODEL must be a bounded Hugging Face model id")
        if not re.fullmatch(r"[0-9a-f]{40}", self.revision):
            raise RuntimeError("GRANITE_EMBED_REVISION must be a pinned 40-character commit hash")
        if self.device is not None and (
            len(self.device) > 64 or not re.fullmatch(r"[A-Za-z0-9_.:-]+", self.device)
        ):
            raise RuntimeError("GRANITE_EMBED_DEVICE is invalid")
        if not 1 <= self.inference_batch_size <= MAX_EMBEDDING_BATCH_SIZE:
            raise RuntimeError(
                f"GRANITE_EMBED_BATCH_SIZE must be between 1 and {MAX_EMBEDDING_BATCH_SIZE}"
            )

    @classmethod
    def from_environment(cls) -> "GraniteEmbeddingSettings":
        raw_batch_size = os.getenv(
            "GRANITE_EMBED_BATCH_SIZE", str(DEFAULT_INFERENCE_BATCH_SIZE)
        ).strip()
        try:
            batch_size = int(raw_batch_size)
        except ValueError as error:
            raise RuntimeError("GRANITE_EMBED_BATCH_SIZE must be an integer") from error
        raw_device = os.getenv("GRANITE_EMBED_DEVICE", "").strip()
        return cls(
            model=os.getenv("GRANITE_EMBED_MODEL", DEFAULT_GRANITE_EMBED_MODEL).strip(),
            revision=os.getenv(
                "GRANITE_EMBED_REVISION", DEFAULT_GRANITE_EMBED_REVISION
            ).strip(),
            device=None if raw_device in {"", "auto"} else raw_device,
            inference_batch_size=batch_size,
        )

    def generation(self, dimensions: int) -> str:
        if dimensions == GRANITE_CODE_DIMENSIONS:
            corpus = "code"
        elif dimensions == GRANITE_PROSE_DIMENSIONS:
            corpus = "prose"
        else:
            raise ValueError("Unsupported Granite embedding dimensions")
        return f"{self.model}@{self.revision}:{corpus}:{dimensions}"

    @property
    def code_generation(self) -> str:
        return self.generation(GRANITE_CODE_DIMENSIONS)

    @property
    def prose_generation(self) -> str:
        return self.generation(GRANITE_PROSE_DIMENSIONS)


@lru_cache(maxsize=1)
def embedding_settings() -> GraniteEmbeddingSettings:
    return GraniteEmbeddingSettings.from_environment()


def _sentence_transformer_factory(
    model: str,
    *,
    revision: str,
    device: str | None,
    truncate_dim: int | None,
) -> Any:
    from sentence_transformers import SentenceTransformer

    return SentenceTransformer(
        model,
        revision=revision,
        device=device,
        trust_remote_code=False,
        truncate_dim=truncate_dim,
    )


def _native_dimensions(model: Any) -> int:
    configured_truncation = getattr(model, "truncate_dim", None)
    try:
        if configured_truncation is not None:
            model.truncate_dim = None
        dimensions = model.get_embedding_dimension()
    finally:
        if configured_truncation is not None:
            model.truncate_dim = configured_truncation
    if type(dimensions) is not int:
        raise RuntimeError("Granite did not report a native embedding dimension")
    return dimensions


def _validate_native_dimensions(model: Any) -> None:
    dimensions = _native_dimensions(model)
    if dimensions != GRANITE_NATIVE_DIMENSIONS:
        raise RuntimeError(
            "Configured Granite model has incompatible native dimensions; "
            f"expected {GRANITE_NATIVE_DIMENSIONS}"
        )


@dataclass(frozen=True, slots=True)
class EmbeddingBatch:
    vectors: np.ndarray
    prompt_tokens: int


class GraniteEmbeddingRuntime:
    """One warm, pinned SentenceTransformer shared by the HTTP service routes."""

    def __init__(
        self,
        settings: GraniteEmbeddingSettings,
        *,
        model_factory: Callable[..., Any] = _sentence_transformer_factory,
    ) -> None:
        self.settings = settings
        self._model_factory = model_factory
        self._model: Any | None = None
        self._resolved_device: str | None = None
        self._lock = threading.RLock()

    def load(self) -> None:
        with self._lock:
            if self._model is not None:
                return
            model = self._model_factory(
                self.settings.model,
                revision=self.settings.revision,
                device=self.settings.device,
                truncate_dim=None,
            )
            _validate_native_dimensions(model)
            self._resolved_device = str(getattr(model, "device", self.settings.device or "auto"))
            self._model = model

    @property
    def loaded(self) -> bool:
        return self._model is not None

    @property
    def resolved_device(self) -> str:
        if not self.loaded:
            raise RuntimeError("Granite embedding model has not been loaded")
        return self._resolved_device or "unknown"

    def embed(
        self,
        texts: list[str],
        *,
        input_type: EmbeddingInputType,
        dimensions: int,
    ) -> EmbeddingBatch:
        if dimensions not in GRANITE_SUPPORTED_DIMENSIONS:
            raise ValueError("Unsupported Granite embedding dimensions")
        if input_type not in ("document", "query"):
            raise ValueError("Unsupported Granite embedding input type")
        _validate_text_batch(texts)
        self.load()

        with self._lock:
            model = self._model
            if model is None:  # Defensive: load() must initialize it under this same lock.
                raise RuntimeError("Granite embedding model is unavailable")
            encode = model.encode_document if input_type == "document" else model.encode_query
            encoded = encode(
                texts,
                batch_size=self.settings.inference_batch_size,
                show_progress_bar=False,
                convert_to_numpy=True,
                normalize_embeddings=False,
                truncate_dim=dimensions,
            )
            prompt_tokens = _prompt_token_count(model, texts, input_type)

        vectors = np.asarray(encoded, dtype=np.float32)
        if vectors.ndim == 1 and len(texts) == 1:
            vectors = vectors.reshape(1, -1)
        if vectors.shape != (len(texts), dimensions):
            raise RuntimeError("Granite returned incompatible embedding dimensions")
        if not np.isfinite(vectors).all():
            raise RuntimeError("Granite returned a non-finite embedding")

        # MRL vectors must be normalized after truncation. Doing this explicitly
        # keeps cosine semantics identical across the 768-d prose and 384-d code spaces.
        norms = np.linalg.norm(vectors, axis=1, keepdims=True)
        if not np.isfinite(norms).all() or np.any(norms <= 0):
            raise RuntimeError("Granite returned an empty embedding")
        vectors = (vectors / norms).astype(np.float32, copy=False)
        return EmbeddingBatch(vectors=vectors, prompt_tokens=prompt_tokens)


class GraniteCocoIndexEmbedder(SentenceTransformerEmbedder):
    """Pinned Granite adapter that gives CocoIndex a 384-d MRL vector schema."""

    def __init__(
        self,
        settings: GraniteEmbeddingSettings,
        *,
        dimensions: int = GRANITE_CODE_DIMENSIONS,
    ) -> None:
        if dimensions not in GRANITE_SUPPORTED_DIMENSIONS:
            raise ValueError("Unsupported Granite embedding dimensions")
        super().__init__(settings.model, device=settings.device, trust_remote_code=False)
        self._revision = settings.revision
        self._output_dimensions = dimensions

    def _get_model(self) -> Any:
        if self._model is None:
            with self._lock:
                if self._model is None:
                    model = _sentence_transformer_factory(
                        self._model_name_or_path,
                        revision=self._revision,
                        device=self._device,
                        truncate_dim=self._output_dimensions,
                    )
                    _validate_native_dimensions(model)
                    self._model = model
        return self._model

    def __getstate__(self) -> dict[str, Any]:
        return {
            "model_name_or_path": self._model_name_or_path,
            "revision": self._revision,
            "device": self._device,
            "output_dimensions": self._output_dimensions,
        }

    def __setstate__(self, state: dict[str, Any]) -> None:
        settings = GraniteEmbeddingSettings(
            model=state["model_name_or_path"],
            revision=state["revision"],
            device=state["device"],
        )
        self.__init__(settings, dimensions=state["output_dimensions"])

    def __coco_memo_key__(self) -> object:
        return (
            self._model_name_or_path,
            self._revision,
            self._device,
            self._output_dimensions,
            "document",
        )

    async def __coco_vector_schema__(self) -> coco_schema.VectorSchema:
        return coco_schema.VectorSchema(
            dtype=np.dtype(np.float32),
            size=self._output_dimensions,
        )

    async def embed_document(self, text: str) -> np.ndarray:
        vector = np.asarray(
            await super().embed(
                text,
                prompt_name="document",
                normalize_embeddings=False,
            ),
            dtype=np.float32,
        )
        if vector.ndim != 1 or len(vector) < self._output_dimensions:
            raise RuntimeError("Granite returned incompatible code embedding dimensions")
        vector = vector[: self._output_dimensions]
        norm = float(np.linalg.norm(vector))
        if not np.isfinite(vector).all() or not np.isfinite(norm) or norm <= 0:
            raise RuntimeError("Granite returned an invalid code embedding")
        return (vector / norm).astype(np.float32, copy=False)


def _prompt_token_count(model: Any, texts: list[str], input_type: EmbeddingInputType) -> int:
    prompt = str(getattr(model, "prompts", {}).get(input_type, ""))
    preprocess = getattr(model, "preprocess", None)
    if callable(preprocess):
        tokenized = preprocess(texts, prompt=prompt)
    else:  # Compatibility for lightweight test doubles and older ST releases.
        tokenized = model.tokenize([f"{prompt}{text}" for text in texts])
    attention_mask = tokenized.get("attention_mask")
    if attention_mask is None:
        raise RuntimeError("Granite tokenizer did not return an attention mask")
    total = attention_mask.sum()
    return int(total.item() if hasattr(total, "item") else total)


def _validate_text_batch(texts: list[str]) -> None:
    if not 1 <= len(texts) <= MAX_EMBEDDING_BATCH_SIZE:
        raise ValueError(f"Embedding batch must contain 1-{MAX_EMBEDDING_BATCH_SIZE} inputs")
    total_characters = 0
    for text in texts:
        if not isinstance(text, str) or not text.strip():
            raise ValueError("Embedding inputs must be non-blank strings")
        if len(text) > MAX_EMBEDDING_TEXT_CHARACTERS:
            raise ValueError("Embedding input exceeds the character limit")
        total_characters += len(text)
    if total_characters > MAX_EMBEDDING_BATCH_CHARACTERS:
        raise ValueError("Embedding batch exceeds the aggregate character limit")

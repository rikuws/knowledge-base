from __future__ import annotations

import hashlib
import pathlib
import re
from datetime import datetime
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from .embeddings import (
    MAX_EMBEDDING_BATCH_CHARACTERS,
    MAX_EMBEDDING_BATCH_SIZE,
    MAX_EMBEDDING_TEXT_CHARACTERS,
)


DEFAULT_ALLOW_GLOBS = [
    "**/*.c",
    "**/*.cc",
    "**/*.cpp",
    "**/*.cs",
    "**/*.css",
    "**/*.go",
    "**/*.graphql",
    "**/*.h",
    "**/*.hpp",
    "**/*.html",
    "**/*.java",
    "**/*.json",
    "**/*.js",
    "**/*.jsx",
    "**/*.kt",
    "**/*.kts",
    "**/*.php",
    "**/*.py",
    "**/*.rb",
    "**/*.rs",
    "**/*.scala",
    "**/*.sh",
    "**/*.sql",
    "**/*.svelte",
    "**/*.swift",
    "**/*.toml",
    "**/*.ts",
    "**/*.tsx",
    "**/*.vue",
    "**/*.xml",
    "**/*.yaml",
    "**/*.yml",
]

MARKDOWN_CODE_DENY_GLOBS = [
    "**/*.markdown",
    "**/*.md",
    "**/*.mdx",
]

MANDATORY_DIRECTORY_DENY_GLOBS = [
    "**/Carthage",
    "**/Carthage/**",
    "**/DerivedData",
    "**/DerivedData/**",
    "**/Pods",
    "**/Pods/**",
    "**/__pycache__",
    "**/__pycache__/**",
    "**/.git",
    "**/.git/**",
    "**/.idea",
    "**/.idea/**",
    "**/.next",
    "**/.next/**",
    "**/.venv",
    "**/.venv/**",
    "**/build",
    "**/build/**",
    "**/buck-out",
    "**/buck-out/**",
    "**/cdk.out",
    "**/cdk.out/**",
    "**/cmake-build-*",
    "**/cmake-build-*/**",
    "**/coverage",
    "**/coverage/**",
    "**/dist",
    "**/dist/**",
    "**/node_modules",
    "**/node_modules/**",
    "**/target",
    "**/target/**",
    "**/venv",
    "**/venv/**",
    "**/vendor",
    "**/vendor/**",
]

GENERATED_FILE_DENY_GLOBS = [
    "**/package-lock.json",
    "**/pnpm-lock.yaml",
]

DEFAULT_DENY_GLOBS = [
    "**/.*",
    "**/.*/**",
    *MANDATORY_DIRECTORY_DENY_GLOBS,
    "**/*.map",
    *MARKDOWN_CODE_DENY_GLOBS,
    "**/*.min.js",
    *GENERATED_FILE_DENY_GLOBS,
]

DEFAULT_MAXIMUM_FILE_BYTES = 2 * 1024 * 1024
MAXIMUM_ALLOWED_FILE_BYTES = 16 * 1024 * 1024
DEFAULT_MAXIMUM_FILE_COUNT = 100_000
MAXIMUM_ALLOWED_FILE_COUNT = 1_000_000
DEFAULT_MAXIMUM_TOTAL_BYTES = 1024 * 1024 * 1024
MAXIMUM_ALLOWED_TOTAL_BYTES = 16 * 1024 * 1024 * 1024
DEFAULT_MAXIMUM_DIRECTORY_COUNT = 100_000
MAXIMUM_ALLOWED_DIRECTORY_COUNT = 1_000_000
DEFAULT_MAXIMUM_TRAVERSAL_DEPTH = 128
MAXIMUM_ALLOWED_TRAVERSAL_DEPTH = 512
DEFAULT_MAXIMUM_VISITED_ENTRY_COUNT = 250_000
MAXIMUM_ALLOWED_VISITED_ENTRY_COUNT = 2_000_000
MAXIMUM_GLOB_PATTERNS = 128
MAXIMUM_GLOB_PATTERN_LENGTH = 512


class IndexRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", populate_by_name=True)

    operation_id: str = Field(alias="operationId", min_length=1, max_length=200)
    source_id: str = Field(alias="sourceId", min_length=1, max_length=200)
    source_name: str = Field(alias="sourceName", default="Repository", min_length=1, max_length=300)
    project_ids: list[str] = Field(alias="projectIds", default_factory=list, max_length=100)
    canonical_root: pathlib.Path = Field(alias="canonicalRoot")
    allow_globs: list[str] = Field(
        alias="allowGlobs", default_factory=lambda: DEFAULT_ALLOW_GLOBS.copy()
    )
    deny_globs: list[str] = Field(
        alias="denyGlobs", default_factory=lambda: DEFAULT_DENY_GLOBS.copy()
    )
    maximum_file_bytes: int = Field(
        alias="maximumFileBytes",
        default=DEFAULT_MAXIMUM_FILE_BYTES,
        ge=1,
        le=MAXIMUM_ALLOWED_FILE_BYTES,
    )
    maximum_file_count: int = Field(
        alias="maximumFileCount",
        default=DEFAULT_MAXIMUM_FILE_COUNT,
        ge=1,
        le=MAXIMUM_ALLOWED_FILE_COUNT,
    )
    maximum_total_bytes: int = Field(
        alias="maximumTotalBytes",
        default=DEFAULT_MAXIMUM_TOTAL_BYTES,
        ge=1,
        le=MAXIMUM_ALLOWED_TOTAL_BYTES,
    )
    maximum_directory_count: int = Field(
        alias="maximumDirectoryCount",
        default=DEFAULT_MAXIMUM_DIRECTORY_COUNT,
        ge=1,
        le=MAXIMUM_ALLOWED_DIRECTORY_COUNT,
    )
    maximum_traversal_depth: int = Field(
        alias="maximumTraversalDepth",
        default=DEFAULT_MAXIMUM_TRAVERSAL_DEPTH,
        ge=1,
        le=MAXIMUM_ALLOWED_TRAVERSAL_DEPTH,
    )
    maximum_visited_entry_count: int = Field(
        alias="maximumVisitedEntryCount",
        default=DEFAULT_MAXIMUM_VISITED_ENTRY_COUNT,
        ge=1,
        le=MAXIMUM_ALLOWED_VISITED_ENTRY_COUNT,
    )
    previous_cursor: str | None = Field(alias="previousCursor", default=None)
    target_revision: str | None = Field(alias="targetRevision", default=None)
    mode: Literal["incremental", "full", "live"] = "incremental"
    environment_refs: dict[str, str] = Field(alias="environmentRefs", default_factory=dict)

    @field_validator("canonical_root")
    @classmethod
    def root_must_be_an_existing_absolute_directory(cls, value: pathlib.Path) -> pathlib.Path:
        resolved = value.expanduser().resolve(strict=True)
        if not resolved.is_dir():
            raise ValueError("canonicalRoot must be a directory")
        if not resolved.is_absolute():
            raise ValueError("canonicalRoot must resolve to an absolute path")
        return resolved

    @field_validator("source_id")
    @classmethod
    def source_id_must_be_a_safe_locator_segment(cls, value: str) -> str:
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,200}", value):
            raise ValueError("sourceId must be a safe stable locator segment")
        return value

    @field_validator("allow_globs", "deny_globs")
    @classmethod
    def patterns_must_be_relative(cls, values: list[str]) -> list[str]:
        if not values:
            raise ValueError("at least one pattern is required")
        if len(values) > MAXIMUM_GLOB_PATTERNS:
            raise ValueError(f"at most {MAXIMUM_GLOB_PATTERNS} patterns are allowed")
        for value in values:
            if (
                not value.strip()
                or len(value) > MAXIMUM_GLOB_PATTERN_LENGTH
                or "\x00" in value
                or value.startswith(("/", "~"))
                or re.match(r"^[A-Za-z]:[\\/]", value)
                or ".." in pathlib.PurePosixPath(value).parts
            ):
                raise ValueError(f"unsafe repository pattern: {value!r}")
        return values

    @field_validator("project_ids")
    @classmethod
    def project_ids_must_be_unique_and_non_blank(cls, values: list[str]) -> list[str]:
        if any(not value.strip() or len(value) > 200 for value in values):
            raise ValueError("projectIds must contain non-blank ids of at most 200 characters")
        if len(values) != len(set(values)):
            raise ValueError("projectIds must not contain duplicates")
        return values

    @field_validator("environment_refs")
    @classmethod
    def environment_refs_cannot_contain_values(cls, value: dict[str, str]) -> dict[str, str]:
        name = re.compile(r"^[A-Z][A-Z0-9_]*$")
        for key, reference in value.items():
            if not name.fullmatch(key):
                raise ValueError(f"invalid environment variable name: {key!r}")
            if not reference.startswith(("env:", "secret:")):
                raise ValueError("environmentRefs may only contain env: or secret: references")
        return value

    @model_validator(mode="after")
    def live_mode_is_service_owned(self) -> "IndexRequest":
        # A JSON-on-stdin run is intentionally bounded. The service may use live mode later,
        # but accepting it here preserves the orchestration contract without silently hanging.
        # Markdown belongs to the Kotlin prose pipeline, even when a direct CLI caller supplies
        # custom deny patterns.
        self.deny_globs = list(
            dict.fromkeys(
                [
                    *self.deny_globs,
                    *MANDATORY_DIRECTORY_DENY_GLOBS,
                    *MARKDOWN_CODE_DENY_GLOBS,
                    *GENERATED_FILE_DENY_GLOBS,
                ]
            )
        )
        if len(self.deny_globs) > MAXIMUM_GLOB_PATTERNS:
            raise ValueError(f"at most {MAXIMUM_GLOB_PATTERNS} deny patterns are allowed")
        return self

    @property
    def source_key(self) -> str:
        return hashlib.sha256(self.source_id.encode("utf-8")).hexdigest()[:16]

    @property
    def target_table(self) -> str:
        return f"coco_code_{self.source_key}"

    @property
    def document_target_table(self) -> str:
        return f"coco_document_{self.source_key}"

    @property
    def app_name(self) -> str:
        return f"KnowledgeCode_{self.source_key}"


class IndexResult(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    cursor: str
    target_revision: str | None = Field(alias="targetRevision")
    content_fingerprint: str = Field(alias="contentFingerprint")
    discovered_document_count: int = Field(alias="discoveredDocumentCount")
    indexed_document_count: int = Field(alias="indexedDocumentCount")
    indexed_chunk_count: int = Field(alias="indexedChunkCount")
    tombstone_count: int = Field(alias="tombstoneCount")
    duration_millis: int = Field(alias="durationMillis")
    embedding_model: str = Field(alias="embeddingModel")
    embedding_revision: str = Field(alias="embeddingRevision")
    embedding_generation: str = Field(alias="embeddingGeneration")
    embedding_role: Literal["document"] = Field(alias="embeddingRole")
    embedding_dimensions: int = Field(alias="embeddingDimensions")
    embedding_input_contract: str = Field(alias="embeddingInputContract")
    warnings: list[str] = Field(default_factory=list)


class EmbeddingRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    model: str = Field(min_length=1, max_length=256)
    input: str | list[str]
    dimensions: Literal[384, 768]
    input_type: Literal["document", "query"]
    encoding_format: Literal["float"] = "float"

    @model_validator(mode="after")
    def inputs_are_bounded(self) -> "EmbeddingRequest":
        texts = self.texts
        if not 1 <= len(texts) <= MAX_EMBEDDING_BATCH_SIZE:
            raise ValueError(
                f"input must contain between 1 and {MAX_EMBEDDING_BATCH_SIZE} texts"
            )
        if any(not text.strip() or len(text) > MAX_EMBEDDING_TEXT_CHARACTERS for text in texts):
            raise ValueError("input contains an invalid or oversized text")
        if sum(len(text) for text in texts) > MAX_EMBEDDING_BATCH_CHARACTERS:
            raise ValueError("input exceeds the aggregate character limit")
        return self

    @property
    def texts(self) -> list[str]:
        return [self.input] if isinstance(self.input, str) else self.input


class EmbeddingData(BaseModel):
    object: Literal["embedding"] = "embedding"
    index: int
    embedding: list[float]


class EmbeddingUsage(BaseModel):
    prompt_tokens: int
    total_tokens: int


class EmbeddingResponse(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    object: Literal["list"] = "list"
    data: list[EmbeddingData]
    model: str
    revision: str
    generation: str
    dimensions: int
    input_type: Literal["document", "query"]
    input_contract: str = Field(alias="inputContract")
    generation_input_contract: str = Field(alias="generationInputContract")
    usage: EmbeddingUsage


class SearchRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", populate_by_name=True)

    query: str = Field(min_length=1, max_length=4_000)
    source_ids: list[str] = Field(alias="sourceIds", min_length=1)
    principal_ids: list[str] = Field(alias="principalIds", min_length=1)
    project_ids: list[str] = Field(alias="projectIds", default_factory=list)
    document_ids: list[str] = Field(alias="documentIds", default_factory=list)
    languages: list[str] = Field(default_factory=list)
    modified_after: datetime | None = Field(alias="modifiedAfter", default=None)
    modified_before: datetime | None = Field(alias="modifiedBefore", default=None)
    top_k: int = Field(alias="topK", default=20, ge=1, le=1_000)

    @field_validator("source_ids", "project_ids", "document_ids", "languages")
    @classmethod
    def filters_must_be_unique_and_non_blank(cls, values: list[str]) -> list[str]:
        if any(not value.strip() or len(value) > 200 for value in values):
            raise ValueError("search filters must contain non-blank values of at most 200 characters")
        if len(values) != len(set(values)):
            raise ValueError("search filters must not contain duplicates")
        return values

    @field_validator("languages")
    @classmethod
    def languages_are_case_normalized(cls, values: list[str]) -> list[str]:
        normalized = [value.lower() for value in values]
        if len(normalized) != len(set(normalized)):
            raise ValueError("languages must not contain case-insensitive duplicates")
        return normalized

    @field_validator("principal_ids")
    @classmethod
    def principal_ids_must_be_encoded_acl_subjects(cls, values: list[str]) -> list[str]:
        subject = re.compile(r"^(?:user|group|role|service):[^\x00-\x1f\x7f]{1,200}$")
        if any(value != "*" and not subject.fullmatch(value) for value in values):
            raise ValueError("principalIds must contain encoded ACL subjects")
        if len(values) != len(set(values)):
            raise ValueError("principalIds must not contain duplicates")
        return values

    @field_validator("modified_after", "modified_before")
    @classmethod
    def modified_bounds_must_include_timezone(cls, value: datetime | None) -> datetime | None:
        if value is not None and value.utcoffset() is None:
            raise ValueError("modified bounds must include a timezone")
        return value

    @model_validator(mode="after")
    def modified_range_must_be_ordered(self) -> "SearchRequest":
        if (
            self.modified_after is not None
            and self.modified_before is not None
            and self.modified_after > self.modified_before
        ):
            raise ValueError("modifiedAfter must not be after modifiedBefore")
        return self


class CodeSearchHit(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    id: str
    source_id: str = Field(alias="sourceId")
    document_id: str = Field(alias="documentId")
    filename: str
    language: str | None
    content: str
    start_line: int = Field(alias="startLine")
    end_line: int = Field(alias="endLine")
    score: float


class SearchResponse(BaseModel):
    hits: list[CodeSearchHit]

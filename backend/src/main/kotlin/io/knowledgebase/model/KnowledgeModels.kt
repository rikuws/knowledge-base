package io.knowledgebase.model

import io.knowledgebase.security.AccessPolicy
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

const val SEMANTIC_INDEXABLE_METADATA_KEY = "semanticIndexable"
const val CONTENT_REPRESENTATION_METADATA_KEY = "contentRepresentation"
const val CONTENT_REPRESENTATION_NORMALIZED = "normalized"
const val CONTENT_REPRESENTATION_RAW = "raw"
const val SOURCE_RANGE_METADATA_KEY = "sourceRange"
const val SOURCE_RANGE_DERIVED = "derived"
const val SOURCE_RANGE_SOURCE = "source"
const val EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY = "evidenceAnchorChunkId"

val RESERVED_EVIDENCE_METADATA_KEYS: Set<String> = setOf(
    SEMANTIC_INDEXABLE_METADATA_KEY,
    CONTENT_REPRESENTATION_METADATA_KEY,
    SOURCE_RANGE_METADATA_KEY,
    EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY,
)

/** Missing metadata preserves the historical contract: ordinary chunks are semantic-indexable. */
fun KnowledgeChunk.isSemanticIndexable(): Boolean =
    metadata[SEMANTIC_INDEXABLE_METADATA_KEY] != false.toString()

/** Derived text may influence ranking, but only source-backed chunks may leave retrieval. */
fun KnowledgeChunk.isSourceBackedEvidence(): Boolean =
    metadata[SOURCE_RANGE_METADATA_KEY] != SOURCE_RANGE_DERIVED

fun KnowledgeChunk.evidenceAnchorChunkId(): String? =
    metadata[EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY]
        ?.trim()
        ?.takeIf(String::isNotEmpty)

/**
 * Ensures every search-only projection resolves to immutable evidence in the
 * same document. Repositories call this before publishing a document batch.
 */
fun validateEvidenceProjectionAnchors(chunks: List<KnowledgeChunk>) {
    val chunksById = chunks.associateBy(KnowledgeChunk::id)
    chunks.forEach { chunk ->
        if (chunk.isSourceBackedEvidence()) {
            require(chunk.evidenceAnchorChunkId() == null) {
                "Source-backed chunks may not declare an evidence anchor"
            }
            return@forEach
        }

        require(chunk.isSemanticIndexable()) {
            "Derived retrieval projections must be semantic-indexable"
        }
        val anchorId = requireNotNull(chunk.evidenceAnchorChunkId()) {
            "Derived retrieval projections require an evidence anchor"
        }
        val anchor = requireNotNull(chunksById[anchorId]) {
            "Derived retrieval projection anchor was not present in its document batch"
        }
        require(anchor.isSourceBackedEvidence()) {
            "Derived retrieval projections must anchor to source-backed evidence"
        }
        require(anchor.documentId == chunk.documentId && anchor.sourceId == chunk.sourceId) {
            "Derived retrieval projection anchors must belong to the same document and source"
        }
        require(anchor.projectIds == chunk.projectIds && anchor.accessPolicy == chunk.accessPolicy) {
            "Derived retrieval projections may not change the evidence security scope"
        }
    }
}

@Serializable
enum class SourceType {
    REPOSITORY,
    SLACK,
    CONFLUENCE,
    JIRA,
}

@Serializable
enum class SourceStatus {
    ACTIVE,
    SYNCING,
    PAUSED,
    DEGRADED,
    DISCONNECTED,
}

/** Evidence quality supplied by a connector or curated by an administrator. */
@Serializable
enum class Authority(val weight: Double) {
    UNVERIFIED(0.35),
    COMMUNITY(0.55),
    OFFICIAL(0.80),
    AUTHORITATIVE(1.00),
}

@Serializable
enum class DocumentKind {
    MARKDOWN,
    CODE,
    PLAIN_TEXT,
    CONVERSATION,
    ISSUE,
    PAGE,
    OTHER,
}

@Serializable
data class KnowledgeProject(
    val id: String,
    val slug: String,
    val name: String,
    val description: String? = null,
    val sourceIds: Set<String> = emptySet(),
    val tags: Set<String> = emptySet(),
    val accessPolicy: AccessPolicy = AccessPolicy.public(),
    @Serializable(with = InstantIso8601Serializer::class)
    val createdAt: Instant = Instant.now(),
    @Serializable(with = InstantIso8601Serializer::class)
    val updatedAt: Instant = createdAt,
) {
    init {
        require(id.isNotBlank()) { "Project id must not be blank" }
        require(slug.matches(SLUG_PATTERN)) { "Project slug must be lowercase kebab-case" }
        require(name.isNotBlank()) { "Project name must not be blank" }
        require(!updatedAt.isBefore(createdAt)) { "Project updatedAt must not precede createdAt" }
    }

    companion object {
        private val SLUG_PATTERN = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    }
}

/** A configured upstream system. Credentials intentionally never enter this contract. */
@Serializable
data class KnowledgeSource(
    val id: String,
    val name: String,
    val type: SourceType,
    val description: String? = null,
    val baseUrl: String? = null,
    val projectIds: Set<String> = emptySet(),
    val authority: Authority = Authority.OFFICIAL,
    val status: SourceStatus = SourceStatus.ACTIVE,
    val accessPolicy: AccessPolicy = AccessPolicy.public(),
    val metadata: Map<String, String> = emptyMap(),
    @Serializable(with = InstantIso8601Serializer::class)
    val createdAt: Instant = Instant.now(),
    @Serializable(with = InstantIso8601Serializer::class)
    val updatedAt: Instant = createdAt,
    @Serializable(with = InstantIso8601Serializer::class)
    val lastSyncedAt: Instant? = null,
) {
    init {
        require(id.isNotBlank()) { "Source id must not be blank" }
        require(name.isNotBlank()) { "Source name must not be blank" }
        require(!updatedAt.isBefore(createdAt)) { "Source updatedAt must not precede createdAt" }
    }
}

/** Normalized source record before chunking. */
@Serializable
data class KnowledgeDocument(
    val id: String,
    val sourceId: String,
    val externalId: String,
    val projectIds: Set<String> = emptySet(),
    val title: String,
    val content: String,
    /** Derived retrieval text consumed during chunking and intentionally omitted from persistence/API JSON. */
    @Transient
    val semanticContent: String? = null,
    val kind: DocumentKind = DocumentKind.PLAIN_TEXT,
    val mimeType: String? = null,
    val language: String? = null,
    val url: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val authority: Authority = Authority.OFFICIAL,
    val accessPolicy: AccessPolicy = AccessPolicy.public(),
    @Serializable(with = InstantIso8601Serializer::class)
    val sourceCreatedAt: Instant? = null,
    @Serializable(with = InstantIso8601Serializer::class)
    val sourceModifiedAt: Instant? = null,
    @Serializable(with = InstantIso8601Serializer::class)
    val indexedAt: Instant = Instant.now(),
    val contentHash: String,
    val version: String? = null,
) {
    init {
        require(id.isNotBlank()) { "Document id must not be blank" }
        require(sourceId.isNotBlank()) { "Document source id must not be blank" }
        require(externalId.isNotBlank()) { "Document external id must not be blank" }
        require(title.isNotBlank()) { "Document title must not be blank" }
        require(contentHash.isNotBlank()) { "Document content hash must not be blank" }
    }
}

/** Retrieval unit with both verbatim and contextualized text. */
@Serializable
data class KnowledgeChunk(
    val id: String,
    val documentId: String,
    val sourceId: String,
    val projectIds: Set<String> = emptySet(),
    val ordinal: Int,
    val content: String,
    val contextualText: String,
    val headingPath: List<String> = emptyList(),
    val lineStart: Int? = null,
    val lineEnd: Int? = null,
    val charStart: Int,
    val charEnd: Int,
    val tokenCount: Int,
    val metadata: Map<String, String> = emptyMap(),
    val authority: Authority = Authority.OFFICIAL,
    val accessPolicy: AccessPolicy = AccessPolicy.public(),
    @Serializable(with = InstantIso8601Serializer::class)
    val sourceModifiedAt: Instant? = null,
    @Serializable(with = InstantIso8601Serializer::class)
    val indexedAt: Instant = Instant.now(),
    val embedding: List<Float>? = null,
) {
    init {
        require(id.isNotBlank()) { "Chunk id must not be blank" }
        require(documentId.isNotBlank()) { "Chunk document id must not be blank" }
        require(sourceId.isNotBlank()) { "Chunk source id must not be blank" }
        require(ordinal >= 0) { "Chunk ordinal must be non-negative" }
        require(content.isNotBlank()) { "Chunk content must not be blank" }
        require(contextualText.isNotBlank()) { "Chunk contextual text must not be blank" }
        require(charStart >= 0 && charEnd >= charStart) { "Invalid chunk character range" }
        require(tokenCount > 0) { "Chunk token count must be positive" }
        require(lineStart == null || lineStart > 0) { "Chunk lineStart must be one-based" }
        require(lineEnd == null || lineStart == null || lineEnd >= lineStart) { "Invalid chunk line range" }
    }
}

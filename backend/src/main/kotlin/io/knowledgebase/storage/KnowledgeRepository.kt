package io.knowledgebase.storage

import io.knowledgebase.connectors.DelegatedIndexReceipt
import io.knowledgebase.ai.EmbeddingSpace
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SearchFilters
import io.knowledgebase.security.RequestPrincipal

data class EvidenceRecord(
    val source: KnowledgeSource,
    val document: KnowledgeDocument,
    val chunk: KnowledgeChunk,
)

data class ScoredEvidenceRecord(
    val evidence: EvidenceRecord,
    /** Native channel score; larger values are more relevant. */
    val score: Double,
) {
    init {
        require(score.isFinite()) { "Evidence score must be finite" }
    }
}

enum class EmbeddingGenerationStatus {
    BUILDING,
    ACTIVE,
    RETIRED,
    FAILED,
}

data class EmbeddingGenerationIdentity(
    val space: EmbeddingSpace,
    val inputContract: String,
    val corpus: String,
    val provider: String,
    val storageProjection: String,
    val status: EmbeddingGenerationStatus,
) {
    init {
        require(inputContract.isNotBlank()) { "Embedding input contract must not be blank" }
        require(corpus in setOf("prose", "code")) { "Unsupported embedding corpus" }
        require(provider.isNotBlank()) { "Embedding provider must not be blank" }
        require(storageProjection.isNotBlank()) { "Embedding storage projection must not be blank" }
    }
}

data class EmbeddingGenerationState(
    val space: EmbeddingSpace,
    val inputContract: String,
    val corpus: String,
    val provider: String,
    val storageProjection: String,
    val status: EmbeddingGenerationStatus,
    val eligibleChunks: Long,
    val embeddedChunks: Long,
    val missingChunks: Long,
    val ready: Boolean,
) {
    init {
        require(corpus in setOf("prose", "code")) { "Unsupported embedding corpus" }
        require(inputContract.isNotBlank()) { "Embedding input contract must not be blank" }
        require(provider.isNotBlank()) { "Embedding provider must not be blank" }
        require(storageProjection.isNotBlank()) { "Embedding storage projection must not be blank" }
        require(eligibleChunks >= 0 && embeddedChunks >= 0 && missingChunks >= 0) {
            "Embedding coverage counts must be non-negative"
        }
        require(embeddedChunks + missingChunks == eligibleChunks) {
            "Embedding coverage counts must reconcile"
        }
        require(ready == (missingChunks == 0L)) {
            "Embedding readiness must match coverage"
        }
    }
}

data class ProseEmbeddingBackfillInput(
    val chunkId: String,
    val contextualText: String,
    val inputHash: String,
) {
    init {
        require(chunkId.isNotBlank()) { "Backfill chunk id must not be blank" }
        require(contextualText.isNotBlank()) { "Backfill input must not be blank" }
        require(inputHash.matches(Regex("[a-f0-9]{64}"))) { "Backfill input hash must be SHA-256" }
    }
}

data class ProseEmbeddingWrite(
    val chunkId: String,
    val inputHash: String,
    val embedding: List<Float>,
) {
    init {
        require(chunkId.isNotBlank()) { "Embedding chunk id must not be blank" }
        require(inputHash.matches(Regex("[a-f0-9]{64}"))) { "Embedding input hash must be SHA-256" }
        require(embedding.isNotEmpty() && embedding.all(Float::isFinite)) {
            "Embedding values must be non-empty and finite"
        }
    }
}

enum class ScopeType {
    WORKSPACE,
    PROJECT,
    SOURCE,
    DOCUMENT,
}

data class KnowledgeScope(
    val type: ScopeType = ScopeType.WORKSPACE,
    val id: String? = null,
) {
    init {
        require(type == ScopeType.WORKSPACE || !id.isNullOrBlank()) {
            "Scoped requests require an id"
        }
    }
}

data class DocumentQuery(
    val text: String? = null,
    val kind: DocumentKind? = null,
    val scope: KnowledgeScope = KnowledgeScope(),
    val limit: Int = 100,
    val offset: Int = 0,
) {
    init {
        require(limit in 1..500) { "Document query limit must be between 1 and 500" }
        require(offset >= 0) { "Document query offset must be non-negative" }
    }
}

/**
 * Persistence boundary for normalized, permission-bearing knowledge.
 * Implementations must filter by principal before returning retrieval candidates.
 */
interface KnowledgeRepository : AutoCloseable {
    suspend fun initialize()

    suspend fun listProjects(principal: RequestPrincipal): List<KnowledgeProject>

    suspend fun getProject(id: String, principal: RequestPrincipal): KnowledgeProject?

    suspend fun listSources(principal: RequestPrincipal): List<KnowledgeSource>

    suspend fun getSource(id: String, principal: RequestPrincipal): KnowledgeSource?

    suspend fun listDocuments(
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): List<KnowledgeDocument>

    /** Counts every readable document matching the query, ignoring its pagination fields. */
    suspend fun countDocuments(
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): Int

    /**
     * Counts every readable, non-tombstoned document once and groups the result by source.
     * Implementations should avoid issuing one document query per source.
     */
    suspend fun documentCountsBySource(principal: RequestPrincipal): Map<String, Int>

    suspend fun getDocument(id: String, principal: RequestPrincipal): KnowledgeDocument?

    /**
     * Runs a bounded lexical query in the persistence engine. Authorization and
     * filters must be applied before ranking and limiting candidates.
     */
    suspend fun lexicalEvidence(
        query: String,
        filters: SearchFilters,
        limit: Int,
        principal: RequestPrincipal,
    ): List<ScoredEvidenceRecord>

    /**
     * Runs a bounded prose-vector query in the persistence engine. Code vectors
     * live in CocoIndex's separate vector space and are never compared here.
     */
    suspend fun semanticEvidence(
        queryEmbedding: List<Float>,
        filters: SearchFilters,
        limit: Int,
        principal: RequestPrincipal,
        generation: String? = null,
    ): List<ScoredEvidenceRecord>

    /** Resolves immutable generation identity and current safe coverage. */
    suspend fun embeddingGeneration(id: String): EmbeddingGenerationState? = null

    /** Lightweight identity/status lookup; it must not scan corpus coverage. */
    suspend fun embeddingGenerationIdentity(id: String): EmbeddingGenerationIdentity? = null

    /** Missing rows are resumable progress; returned text must never be logged. */
    suspend fun proseEmbeddingBackfillBatch(
        generation: String,
        limit: Int,
    ): List<ProseEmbeddingBackfillInput> = emptyList()

    /** Writes only if the chunk's current contextual text still matches inputHash. */
    suspend fun upsertProseEmbeddingGeneration(
        generation: String,
        writes: List<ProseEmbeddingWrite>,
    ): Int = 0

    /** Atomically activates only a fully covered generation. */
    suspend fun tryActivateEmbeddingGeneration(id: String): Boolean = false

    /**
     * Rehydrates only the requested chunk identities, applying current ACLs and
     * filters again. The input order is preserved for identities that remain
     * readable.
     */
    suspend fun evidenceByChunkIds(
        chunkIds: List<String>,
        filters: SearchFilters,
        principal: RequestPrincipal,
    ): List<EvidenceRecord>

    suspend fun neighbors(
        documentId: String,
        ordinal: Int,
        radius: Int,
        principal: RequestPrincipal,
    ): List<EvidenceRecord>

    suspend fun upsertProject(project: KnowledgeProject)

    suspend fun upsertSource(source: KnowledgeSource)

    suspend fun upsertDocuments(
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
        proseEmbeddingGeneration: String? = null,
    )

    suspend fun tombstoneDocuments(sourceId: String, documentIds: Set<String>)

    /**
     * Atomically publishes one validated connector batch. Implementations must
     * make the source, changed documents/chunks, and tombstones visible together.
     */
    suspend fun commitIngestion(
        source: KnowledgeSource,
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
        tombstonedDocumentIds: Set<String>,
        delegatedIndexReceipts: List<DelegatedIndexReceipt> = emptyList(),
        proseEmbeddingGeneration: String? = null,
    )

    override fun close() = Unit
}

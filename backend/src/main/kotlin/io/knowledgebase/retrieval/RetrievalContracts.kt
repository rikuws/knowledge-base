package io.knowledgebase.retrieval

import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.ScoreBreakdown
import io.knowledgebase.model.SearchRequest
import io.knowledgebase.model.SearchResponse
import io.knowledgebase.model.isSourceBackedEvidence
import io.knowledgebase.security.RequestPrincipal

/** Evidence plus its parent records, kept together to avoid title/URL denormalization leaks. */
data class EvidenceRecord(
    val chunk: KnowledgeChunk,
    val document: KnowledgeDocument,
    val source: KnowledgeSource? = null,
) {
    init {
        require(chunk.documentId == document.id) { "Chunk and document ids do not match" }
        require(chunk.sourceId == document.sourceId) { "Chunk and document source ids do not match" }
        require(source == null || source.id == document.sourceId) { "Document and source ids do not match" }
    }
}

enum class RetrievalChannelKind {
    LEXICAL,
    SEMANTIC,
}

data class RankedEvidence(
    val evidence: EvidenceRecord,
    /** Native relevance where larger means better. Channels should prefer a 0..1 scale. */
    val nativeScore: Double,
) {
    init {
        require(nativeScore.isFinite()) { "Retrieval channel scores must be finite" }
    }
}

data class RetrievalChannelResult(
    val channel: String,
    val kind: RetrievalChannelKind,
    val candidates: List<RankedEvidence>,
    val warning: String? = null,
) {
    init {
        require(channel.isNotBlank()) { "Retrieval channel name must not be blank" }
    }
}

/**
 * A channel owns its native retrieval implementation. This permits Postgres
 * prose search and a separate code-search worker to participate in one fusion.
 */
interface RetrievalChannel {
    val name: String
    val kind: RetrievalChannelKind

    suspend fun search(
        request: SearchRequest,
        principal: RequestPrincipal,
    ): RetrievalChannelResult
}

data class ScoredEvidence(
    val evidence: EvidenceRecord,
    val scores: ScoreBreakdown,
    val channelRanks: Map<String, Int> = emptyMap(),
    val channelScores: Map<String, Double> = emptyMap(),
)

data class ExpandedEvidence(
    val scored: ScoredEvidence,
    val chunks: List<KnowledgeChunk>,
    val contextualText: String,
) {
    init {
        require(chunks.isNotEmpty()) { "Expanded evidence must contain its primary chunk" }
        require(chunks.any { it.id == scored.evidence.chunk.id }) {
            "Expanded evidence must contain its primary chunk"
        }
        require(scored.evidence.chunk.isSourceBackedEvidence() && chunks.all(KnowledgeChunk::isSourceBackedEvidence)) {
            "Expanded evidence may contain only source-backed chunks"
        }
        require(contextualText.isNotBlank()) { "Expanded context must not be blank" }
    }
}

fun interface NeighborChunkProvider {
    suspend fun neighboringChunks(
        documentId: String,
        ordinal: Int,
        radius: Int,
        principal: RequestPrincipal,
    ): List<KnowledgeChunk>
}

data class RetrievalOutcome(
    val response: SearchResponse,
    val evidence: List<ExpandedEvidence>,
)

interface KnowledgeSearchEngine {
    suspend fun search(
        request: SearchRequest,
        principal: RequestPrincipal,
    ): RetrievalOutcome
}

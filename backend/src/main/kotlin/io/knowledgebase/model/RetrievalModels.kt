package io.knowledgebase.model

import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class SearchMode {
    HYBRID,
    LEXICAL,
    SEMANTIC,
}

@Serializable
data class SearchFilters(
    val projectIds: Set<String> = emptySet(),
    val sourceIds: Set<String> = emptySet(),
    val documentIds: Set<String> = emptySet(),
    val documentKinds: Set<DocumentKind> = emptySet(),
    val tags: Set<String> = emptySet(),
    val languages: Set<String> = emptySet(),
    @Serializable(with = InstantIso8601Serializer::class)
    val modifiedAfter: Instant? = null,
    @Serializable(with = InstantIso8601Serializer::class)
    val modifiedBefore: Instant? = null,
) {
    init {
        requireBoundedFilterIds(projectIds, "Project ids")
        requireBoundedFilterIds(sourceIds, "Source ids")
        requireBoundedFilterIds(documentIds, "Document ids")
        require(documentKinds.size <= MAX_FILTER_VALUES) {
            "Document kinds must contain at most $MAX_FILTER_VALUES entries"
        }
        requireBoundedFilterValues(tags, "Tags")
        requireBoundedFilterValues(languages, "Languages")
        require(
            modifiedAfter == null || modifiedBefore == null || !modifiedAfter.isAfter(modifiedBefore),
        ) { "modifiedAfter must not be after modifiedBefore" }
    }
}

@Serializable
data class SearchRequest(
    val query: String,
    val filters: SearchFilters = SearchFilters(),
    val mode: SearchMode = SearchMode.HYBRID,
    val limit: Int = 12,
    val candidateLimit: Int = 80,
    val includeNeighborContext: Boolean = true,
    val neighborRadius: Int = 1,
) {
    init {
        require(query.isNotBlank()) { "Search query must not be blank" }
        require(query.length <= MAX_SEARCH_QUERY_LENGTH) {
            "Search query must contain at most $MAX_SEARCH_QUERY_LENGTH characters"
        }
        require(limit in 1..100) { "Search limit must be between 1 and 100" }
        require(candidateLimit in limit..1_000) { "Candidate limit must be between limit and 1000" }
        require(neighborRadius in 0..5) { "Neighbor radius must be between 0 and 5" }
    }
}

private fun requireBoundedFilterIds(values: Set<String>, label: String) {
    require(values.size <= MAX_FILTER_VALUES) {
        "$label must contain at most $MAX_FILTER_VALUES entries"
    }
    require(values.all { it.isNotBlank() && it.length <= MAX_FILTER_ID_LENGTH }) {
        "$label must be between 1 and $MAX_FILTER_ID_LENGTH characters"
    }
}

private fun requireBoundedFilterValues(values: Set<String>, label: String) {
    require(values.size <= MAX_FILTER_VALUES) {
        "$label must contain at most $MAX_FILTER_VALUES entries"
    }
    require(values.all { it.isNotBlank() && it.length <= MAX_FILTER_VALUE_LENGTH }) {
        "$label must be between 1 and $MAX_FILTER_VALUE_LENGTH characters"
    }
}

private const val MAX_SEARCH_QUERY_LENGTH = 4_000
private const val MAX_FILTER_VALUES = 100
private const val MAX_FILTER_ID_LENGTH = 256
private const val MAX_FILTER_VALUE_LENGTH = 128

@Serializable
data class ScoreBreakdown(
    val lexical: Double = 0.0,
    val semantic: Double = 0.0,
    val reciprocalRankFusion: Double = 0.0,
    val recency: Double = 0.0,
    val authority: Double = 0.0,
    val reranker: Double = 0.0,
    val final: Double = 0.0,
) {
    init {
        listOf(lexical, semantic, reciprocalRankFusion, recency, authority, reranker, final).forEach {
            require(it.isFinite()) { "Search scores must be finite" }
        }
    }
}

/** Safe API projection of a matching chunk; embeddings and ACL internals are omitted. */
@Serializable
data class SearchHit(
    val chunkId: String,
    val documentId: String,
    val sourceId: String,
    val projectIds: Set<String> = emptySet(),
    val title: String,
    val excerpt: String,
    val contextualText: String,
    val headingPath: List<String> = emptyList(),
    val url: String? = null,
    val ordinal: Int,
    val lineStart: Int? = null,
    val lineEnd: Int? = null,
    val scores: ScoreBreakdown,
    val neighboringChunkIds: List<String> = emptyList(),
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(chunkId.isNotBlank()) { "Search hit chunk id must not be blank" }
        require(documentId.isNotBlank()) { "Search hit document id must not be blank" }
        require(sourceId.isNotBlank()) { "Search hit source id must not be blank" }
        require(title.isNotBlank()) { "Search hit title must not be blank" }
        require(excerpt.isNotBlank()) { "Search hit excerpt must not be blank" }
        require(ordinal >= 0) { "Search hit ordinal must be non-negative" }
    }
}

@Serializable
data class SearchResponse(
    val query: String,
    val hits: List<SearchHit>,
    val totalCandidates: Int,
    val tookMillis: Long,
    @Serializable(with = InstantIso8601Serializer::class)
    val generatedAt: Instant = Instant.now(),
    val warnings: List<String> = emptyList(),
) {
    init {
        require(query.isNotBlank()) { "Search response query must not be blank" }
        require(totalCandidates >= hits.size) { "Candidate count cannot be smaller than hit count" }
        require(tookMillis >= 0) { "Search duration must be non-negative" }
    }
}

@Serializable
enum class AnswerDetail {
    @SerialName("brief")
    BRIEF,

    @SerialName("balanced")
    BALANCED,

    @SerialName("detailed")
    DETAILED,

    @SerialName("page")
    PAGE,
}

@Serializable
data class AnswerRequest(
    val question: String,
    val filters: SearchFilters = SearchFilters(),
    val maximumCitations: Int = 8,
    val includeSearchHits: Boolean = true,
    val detail: AnswerDetail = AnswerDetail.BALANCED,
) {
    init {
        require(question.isNotBlank()) { "Answer question must not be blank" }
        require(maximumCitations in 1..20) { "maximumCitations must be between 1 and 20" }
    }
}

@Serializable
enum class AnswerStatus {
    ANSWERED,
    INSUFFICIENT_EVIDENCE,
}

@Serializable
data class Citation(
    val index: Int,
    val chunkId: String,
    val documentId: String,
    val sourceId: String,
    val title: String,
    val excerpt: String,
    val url: String? = null,
    val headingPath: List<String> = emptyList(),
    val lineStart: Int? = null,
    val lineEnd: Int? = null,
) {
    init {
        require(index > 0) { "Citation indices are one-based" }
        require(chunkId.isNotBlank() && documentId.isNotBlank() && sourceId.isNotBlank()) {
            "Citation evidence ids must not be blank"
        }
        require(title.isNotBlank()) { "Citation title must not be blank" }
        require(excerpt.isNotBlank()) { "Citation excerpt must not be blank" }
    }
}

@Serializable
data class AnswerResponse(
    val question: String,
    val status: AnswerStatus,
    val answer: String,
    val citations: List<Citation>,
    val confidence: Double,
    val searchHits: List<SearchHit> = emptyList(),
    @Serializable(with = InstantIso8601Serializer::class)
    val generatedAt: Instant = Instant.now(),
    val warnings: List<String> = emptyList(),
) {
    init {
        require(question.isNotBlank()) { "Answer question must not be blank" }
        require(answer.isNotBlank()) { "Answer text must not be blank" }
        require(confidence in 0.0..1.0) { "Answer confidence must be between zero and one" }
        require(citations.map(Citation::index).distinct().size == citations.size) {
            "Citation indices must be unique"
        }
        if (status == AnswerStatus.INSUFFICIENT_EVIDENCE) {
            require(citations.isEmpty()) { "Insufficient-evidence answers must not claim citations" }
        }
    }
}

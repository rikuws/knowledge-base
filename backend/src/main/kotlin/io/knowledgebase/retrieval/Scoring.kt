package io.knowledgebase.retrieval

import io.knowledgebase.ai.EmbeddingVector
import io.knowledgebase.model.Authority
import io.knowledgebase.model.KnowledgeChunk
import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

fun interface LexicalScorer {
    fun score(query: String, chunk: KnowledgeChunk): Double
}

/** Corpus-free BM25-like scorer used for reranking, not as a search index replacement. */
class TokenLexicalScorer : LexicalScorer {
    override fun score(query: String, chunk: KnowledgeChunk): Double {
        val queryTerms = terms(query)
        if (queryTerms.isEmpty()) return 0.0
        val candidateTerms = terms(chunk.contextualText)
        if (candidateTerms.isEmpty()) return 0.0
        val frequencies = candidateTerms.groupingBy { it.lowercaseRoot() }.eachCount()
        val saturation = queryTerms.distinct().sumOf { term ->
            val frequency = frequencies[term.lowercaseRoot()] ?: 0
            if (frequency == 0) 0.0 else frequency / (frequency + 1.2)
        } / queryTerms.distinct().size
        val coverage = queryTerms.distinct().count { it.lowercaseRoot() in frequencies }.toDouble() /
            queryTerms.distinct().size
        val exactPhrase = if (chunk.contextualText.contains(query.trim(), ignoreCase = true)) 1.0 else 0.0
        val headingText = chunk.headingPath.joinToString(" ")
        val headingCoverage = queryTerms.distinct().count { headingText.contains(it, ignoreCase = true) }.toDouble() /
            queryTerms.distinct().size
        return (0.45 * saturation + 0.30 * coverage + 0.15 * exactPhrase + 0.10 * headingCoverage)
            .coerceIn(0.0, 1.0)
    }

    private fun terms(text: String): List<String> = TERM.findAll(text).map(MatchResult::value).toList()

    private fun String.lowercaseRoot(): String = lowercase(Locale.ROOT)

    companion object {
        private val TERM = Regex("[\\p{L}\\p{N}_]+")
    }
}

fun interface SemanticScorer {
    fun score(query: EmbeddingVector, chunk: KnowledgeChunk): Double
}

class CosineSemanticScorer : SemanticScorer {
    override fun score(query: EmbeddingVector, chunk: KnowledgeChunk): Double {
        val values = chunk.embedding ?: return 0.0
        if (values.size != query.dimensions || values.isEmpty()) return 0.0
        val similarity = query.cosineSimilarity(EmbeddingVector(values, query.model))
        return ((similarity + 1.0) / 2.0).coerceIn(0.0, 1.0)
    }
}

fun interface RecencyScorer {
    fun score(modifiedAt: Instant?, indexedAt: Instant, now: Instant): Double
}

class ExponentialRecencyScorer(
    private val halfLife: Duration = Duration.ofDays(180),
    private val floor: Double = 0.10,
) : RecencyScorer {
    init {
        require(!halfLife.isZero && !halfLife.isNegative) { "Recency half-life must be positive" }
        require(floor in 0.0..1.0) { "Recency floor must be between zero and one" }
    }

    override fun score(modifiedAt: Instant?, indexedAt: Instant, now: Instant): Double {
        val timestamp = modifiedAt ?: indexedAt
        if (!timestamp.isBefore(now)) return 1.0
        val ageMillis = Duration.between(timestamp, now).toMillis().toDouble()
        val decay = exp(-ln(2.0) * ageMillis / halfLife.toMillis())
        return (floor + (1.0 - floor) * decay).coerceIn(floor, 1.0)
    }
}

fun interface AuthorityScorer {
    fun score(authority: Authority): Double
}

class DefaultAuthorityScorer : AuthorityScorer {
    override fun score(authority: Authority): Double = authority.weight
}

data class HybridScoreWeights(
    val reciprocalRankFusion: Double = 0.55,
    val lexical: Double = 0.10,
    val semantic: Double = 0.10,
    val recency: Double = 0.08,
    val authority: Double = 0.07,
    val reranker: Double = 0.10,
) {
    init {
        val values = listOf(reciprocalRankFusion, lexical, semantic, recency, authority, reranker)
        require(values.all { it >= 0.0 && it.isFinite() }) { "Hybrid score weights must be finite and non-negative" }
        require(values.sum() > 0.0) { "At least one hybrid score weight must be positive" }
    }

    val total: Double =
        reciprocalRankFusion + lexical + semantic + recency + authority + reranker
}

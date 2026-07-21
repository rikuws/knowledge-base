package io.knowledgebase.retrieval

import java.util.Locale
import kotlin.math.pow

/** Removes copied content and greedily favors distinct sources and documents. */
class EvidenceDiversifier(
    private val duplicateThreshold: Double = 0.92,
    private val sourceRepeatPenalty: Double = 0.82,
    private val documentRepeatPenalty: Double = 0.58,
) {
    init {
        require(duplicateThreshold in 0.5..1.0) { "Duplicate threshold must be between .5 and 1" }
        require(sourceRepeatPenalty in 0.0..1.0) { "Source penalty must be between zero and one" }
        require(documentRepeatPenalty in 0.0..1.0) { "Document penalty must be between zero and one" }
    }

    fun deduplicate(candidates: List<ScoredEvidence>): List<ScoredEvidence> {
        val selected = mutableListOf<ScoredEvidence>()
        val fingerprints = mutableListOf<Fingerprint>()
        candidates.sortedByDescending { it.scores.final }.forEach { candidate ->
            val fingerprint = fingerprint(candidate.evidence.chunk.content)
            val duplicate = fingerprints.any { existing ->
                existing.normalized == fingerprint.normalized ||
                    (existing.shingles.isNotEmpty() && fingerprint.shingles.isNotEmpty() &&
                        jaccard(existing.shingles, fingerprint.shingles) >= duplicateThreshold)
            }
            if (!duplicate) {
                selected += candidate
                fingerprints += fingerprint
            }
        }
        return selected
    }

    fun diversify(candidates: List<ScoredEvidence>, limit: Int): List<ScoredEvidence> {
        require(limit > 0) { "Diversity limit must be positive" }
        val remaining = deduplicate(candidates).toMutableList()
        val selected = mutableListOf<ScoredEvidence>()
        val sourceCounts = mutableMapOf<String, Int>()
        val documentCounts = mutableMapOf<String, Int>()

        while (remaining.isNotEmpty() && selected.size < limit) {
            val next = remaining.maxWithOrNull(
                compareBy<ScoredEvidence> { candidate ->
                    val sourceRepeats = sourceCounts[candidate.evidence.chunk.sourceId] ?: 0
                    val documentRepeats = documentCounts[candidate.evidence.chunk.documentId] ?: 0
                    candidate.scores.final *
                        sourceRepeatPenalty.pow(sourceRepeats) *
                        documentRepeatPenalty.pow(documentRepeats)
                }.thenBy { it.evidence.chunk.id },
            ) ?: break
            remaining.remove(next)
            selected += next
            sourceCounts.merge(next.evidence.chunk.sourceId, 1, Int::plus)
            documentCounts.merge(next.evidence.chunk.documentId, 1, Int::plus)
        }
        return selected
    }

    private fun fingerprint(content: String): Fingerprint {
        val tokens = TOKEN.findAll(content.lowercase(Locale.ROOT)).map(MatchResult::value).toList()
        val normalized = tokens.joinToString(" ").ifEmpty {
            content.trim().lowercase(Locale.ROOT)
        }
        val shingles = when {
            tokens.size < SHINGLE_SIZE -> emptySet()
            else -> tokens.windowed(SHINGLE_SIZE).map { it.joinToString("\u0000") }.toSet()
        }
        return Fingerprint(normalized, shingles)
    }

    private fun jaccard(left: Set<String>, right: Set<String>): Double {
        val union = left union right
        if (union.isEmpty()) return 0.0
        return (left intersect right).size.toDouble() / union.size
    }

    private data class Fingerprint(val normalized: String, val shingles: Set<String>)

    companion object {
        private const val SHINGLE_SIZE = 5
        private val TOKEN = Regex("[\\p{L}\\p{N}_]+")
    }
}

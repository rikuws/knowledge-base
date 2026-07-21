package io.knowledgebase.retrieval

data class FusedEvidence(
    val evidence: EvidenceRecord,
    val fusedScore: Double,
    val channelRanks: Map<String, Int>,
    val channelScores: Map<String, Double>,
    val channelKinds: Map<String, RetrievalChannelKind>,
)

/** Rank fusion from the Cerebras design, using the conventional k=60. */
class ReciprocalRankFusion(
    private val k: Int = DEFAULT_K,
    private val channelWeights: Map<String, Double> = emptyMap(),
) {
    init {
        require(k > 0) { "RRF k must be positive" }
        require(channelWeights.values.all { it > 0.0 && it.isFinite() }) {
            "RRF channel weights must be finite and positive"
        }
    }

    fun fuse(results: List<RetrievalChannelResult>): List<FusedEvidence> {
        data class Accumulator(
            var evidence: EvidenceRecord,
            var score: Double = 0.0,
            val ranks: MutableMap<String, Int> = linkedMapOf(),
            val scores: MutableMap<String, Double> = linkedMapOf(),
            val kinds: MutableMap<String, RetrievalChannelKind> = linkedMapOf(),
        )

        val accumulated = linkedMapOf<String, Accumulator>()
        results.forEach { result ->
            val ranked = result.candidates
                .sortedWith(compareByDescending<RankedEvidence> { it.nativeScore }.thenBy { it.evidence.chunk.id })
                .distinctBy { it.evidence.chunk.id }
            ranked.forEachIndexed { index, candidate ->
                val rank = index + 1
                val weight = channelWeights[result.channel] ?: 1.0
                val accumulator = accumulated.getOrPut(candidate.evidence.chunk.id) {
                    Accumulator(candidate.evidence)
                }
                accumulator.score += weight / (k + rank).toDouble()
                accumulator.ranks[result.channel] = rank
                accumulator.scores[result.channel] = candidate.nativeScore
                accumulator.kinds[result.channel] = result.kind
            }
        }
        return accumulated.values
            .map { value ->
                FusedEvidence(
                    evidence = value.evidence,
                    fusedScore = value.score,
                    channelRanks = value.ranks.toMap(),
                    channelScores = value.scores.toMap(),
                    channelKinds = value.kinds.toMap(),
                )
            }
            .sortedWith(compareByDescending<FusedEvidence> { it.fusedScore }.thenBy { it.evidence.chunk.id })
    }

    companion object {
        const val DEFAULT_K: Int = 60
    }
}

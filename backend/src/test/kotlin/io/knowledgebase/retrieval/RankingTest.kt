package io.knowledgebase.retrieval

import io.knowledgebase.ai.ChatModel
import io.knowledgebase.ai.ChatRequest
import io.knowledgebase.ai.ChatResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class RankingTest {
    @Test
    fun `RRF with k 60 rewards evidence found by multiple channels`() {
        val a = evidence("a")
        val b = evidence("b")
        val c = evidence("c")
        val lexical = RetrievalChannelResult(
            "lexical",
            RetrievalChannelKind.LEXICAL,
            listOf(RankedEvidence(a, 0.9), RankedEvidence(b, 0.8)),
        )
        val semantic = RetrievalChannelResult(
            "semantic",
            RetrievalChannelKind.SEMANTIC,
            listOf(RankedEvidence(b, 0.95), RankedEvidence(c, 0.7)),
        )

        val fused = ReciprocalRankFusion().fuse(listOf(lexical, semantic))

        assertEquals("chunk-b", fused.first().evidence.chunk.id)
        assertEquals(mapOf("lexical" to 2, "semantic" to 1), fused.first().channelRanks)
        assertEquals(1.0 / 62.0 + 1.0 / 61.0, fused.first().fusedScore, 0.0000001)
    }

    @Test
    fun `dedupe removes copied evidence and diversity favors another source`() {
        val first = scored(evidence("a", "The gateway routes all incoming traffic.", "source-1", "doc-1"), 0.90)
        val copy = scored(evidence("copy", "The gateway routes all incoming traffic.", "source-2", "doc-copy"), 0.88)
        val sameSource = scored(evidence("b", "Authentication uses signed service tokens.", "source-1", "doc-2"), 0.85)
        val otherSource = scored(evidence("c", "PostgreSQL stores normalized knowledge documents.", "source-3", "doc-3"), 0.80)
        val diversifier = EvidenceDiversifier()

        val deduplicated = diversifier.deduplicate(listOf(first, copy, sameSource, otherSource))
        val selected = diversifier.diversify(deduplicated, 2)

        assertEquals(3, deduplicated.size)
        assertEquals(listOf("chunk-a", "chunk-c"), selected.map { it.evidence.chunk.id })
        assertTrue(selected.map { it.evidence.chunk.sourceId }.distinct().size == 2)
    }

    @Test
    fun `model reranker validates ids and keeps heuristic fallback scores`() = runBlocking {
        val candidates = listOf(
            scored(evidence("a", "Gateway token validation"), 0.8),
            scored(evidence("b", "Catering invoice workflow"), 0.7),
        )
        val model = object : ChatModel {
            override val name = "reranker-test"
            override suspend fun complete(request: ChatRequest): ChatResponse = ChatResponse(
                """{"scores":[{"chunkId":"chunk-a","score":0.95},{"chunkId":"chunk-b","score":0.05}]}""",
                name,
            )
        }

        val result = ModelCandidateReranker(model).rerank("gateway authentication", candidates)

        assertEquals(0.95, result.scores["chunk-a"])
        assertEquals(0.05, result.scores["chunk-b"])
        assertEquals(null, result.warning)
    }
}

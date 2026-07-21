package io.knowledgebase.retrieval

import io.knowledgebase.model.SearchRequest
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.RequestPrincipal
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class HybridKnowledgeSearchEngineTest {
    @Test
    fun `hybrid search fuses channels enforces ACLs and expands neighbors`() = runBlocking {
        val public = evidence(
            id = "gateway",
            content = "The gateway validates tokens before routing incoming requests.",
            sourceId = "repository",
            documentId = "gateway-doc",
        )
        val restricted = evidence(
            id = "restricted",
            content = "The private acquisition plan mentions the gateway.",
            sourceId = "confluence",
            policy = AccessPolicy.restricted(groups = setOf("leadership")),
        )
        val lexical = channel(
            "lexical",
            RetrievalChannelKind.LEXICAL,
            listOf(RankedEvidence(public, 0.9), RankedEvidence(restricted, 0.8)),
        )
        val semantic = channel(
            "prose-semantic",
            RetrievalChannelKind.SEMANTIC,
            listOf(RankedEvidence(public, 0.95)),
        )
        val broken = object : RetrievalChannel {
            override val name = "code-semantic"
            override val kind = RetrievalChannelKind.SEMANTIC
            override suspend fun search(request: SearchRequest, principal: RequestPrincipal): RetrievalChannelResult {
                error("worker connection details must not leak")
            }
        }
        val neighborContent = "It forwards authenticated traffic to the selected service."
        val neighbor = public.chunk.copy(
            id = "chunk-gateway-neighbor",
            ordinal = 1,
            content = neighborContent,
            contextualText = "Document: Gateway\n\n$neighborContent",
            charStart = public.chunk.charEnd + 1,
            charEnd = public.chunk.charEnd + 1 + neighborContent.length,
            tokenCount = 9,
        )
        val engine = HybridKnowledgeSearchEngine(
            channels = listOf(lexical, semantic, broken),
            contextExpander = NeighborContextExpander(
                NeighborChunkProvider { _, _, _, _ -> listOf(public.chunk, neighbor) },
            ),
            clock = { Instant.parse("2026-07-18T12:00:00Z") },
        )

        val result = engine.search(
            SearchRequest(query = "How does the gateway route authenticated traffic?", limit = 5, candidateLimit = 20),
            RequestPrincipal.Anonymous,
        )

        assertEquals(listOf("chunk-gateway"), result.response.hits.map { it.chunkId })
        assertEquals(listOf("chunk-gateway-neighbor"), result.response.hits.single().neighboringChunkIds)
        assertTrue(result.response.hits.single().contextualText.contains("forwards authenticated traffic"))
        assertFalse(result.response.hits.any { it.chunkId == "chunk-restricted" })
        assertTrue(result.response.warnings.single().contains("code-semantic"))
        assertFalse(result.response.warnings.single().contains("connection details"))
    }

    @Test
    fun `retrieval channel cancellation is propagated instead of degraded`() = runBlocking {
        val cancelled = object : RetrievalChannel {
            override val name = "cancelled-semantic"
            override val kind = RetrievalChannelKind.SEMANTIC

            override suspend fun search(
                request: SearchRequest,
                principal: RequestPrincipal,
            ): RetrievalChannelResult = throw CancellationException("request disconnected")
        }
        val engine = HybridKnowledgeSearchEngine(channels = listOf(cancelled))

        assertFailsWith<CancellationException> {
            engine.search(
                SearchRequest(query = "cancelled request"),
                RequestPrincipal.Anonymous,
            )
        }
    }

    private fun channel(
        name: String,
        kind: RetrievalChannelKind,
        candidates: List<RankedEvidence>,
    ): RetrievalChannel = object : RetrievalChannel {
        override val name: String = name
        override val kind: RetrievalChannelKind = kind

        override suspend fun search(
            request: SearchRequest,
            principal: RequestPrincipal,
        ): RetrievalChannelResult = RetrievalChannelResult(name, kind, candidates)
    }
}

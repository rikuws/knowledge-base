package io.knowledgebase.retrieval

import io.knowledgebase.ai.ChatModel
import io.knowledgebase.ai.ChatRequest
import io.knowledgebase.ai.ChatResponse
import io.knowledgebase.ai.ChatResponseFormat
import io.knowledgebase.ai.ChatRole
import io.knowledgebase.model.AnswerRequest
import io.knowledgebase.model.AnswerStatus
import io.knowledgebase.model.ScoreBreakdown
import io.knowledgebase.model.SearchResponse
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class AnswerSynthesisTest {
    @Test
    fun `extractive synthesis produces grounded statements and citations`() = runBlocking {
        val retrieval = retrieval(
            scored(
                evidence(
                    "gateway",
                    "The gateway validates signed tokens. It routes authenticated requests to an owning service.",
                ),
                0.86,
            ),
        )

        val response = ExtractiveAnswerSynthesizer().synthesize(
            AnswerRequest("How does the gateway authenticate and route requests?"),
            retrieval,
        )

        assertEquals(AnswerStatus.ANSWERED, response.status)
        assertEquals(1, response.citations.size)
        assertTrue(response.answer.contains("[1]"))
        assertEquals("chunk-gateway", response.citations.single().chunkId)
    }

    @Test
    fun `synthesis explicitly reports insufficient evidence`() = runBlocking {
        val record = evidence("gateway", "The gateway validates signed tokens.")
        val unsupported = ScoredEvidence(
            record,
            ScoreBreakdown(
                reciprocalRankFusion = 0.8,
                recency = 0.9,
                authority = 0.8,
                final = 0.7,
            ),
        )

        val response = ExtractiveAnswerSynthesizer().synthesize(
            AnswerRequest("What is the annual vacation policy?"),
            retrieval(unsupported),
        )

        assertEquals(AnswerStatus.INSUFFICIENT_EVIDENCE, response.status)
        assertTrue(response.citations.isEmpty())
        assertEquals(0.0, response.confidence)
    }

    @Test
    fun `model synthesis accepts only citations from supplied evidence`() = runBlocking {
        val retrieval = retrieval(
            scored(evidence("gateway", "The gateway validates signed tokens before routing requests."), 0.9),
        )
        val validModel = fixedChatModel(
            """{"status":"answered","answer":"The gateway validates signed tokens [1].","citationIndices":[1]}""",
        )

        val valid = ModelAnswerSynthesizer(validModel).synthesize(
            AnswerRequest("How does the gateway validate requests?"),
            retrieval,
        )

        assertEquals(AnswerStatus.ANSWERED, valid.status)
        assertEquals(listOf(1), valid.citations.map { it.index })

        val invalidModel = fixedChatModel(
            """{"status":"answered","answer":"Unsupported claim [99].","citationIndices":[99]}""",
        )
        val fallback = ModelAnswerSynthesizer(invalidModel).synthesize(
            AnswerRequest("How does the gateway validate requests?"),
            retrieval,
        )
        assertTrue(fallback.answer.contains("[1]"))
        assertTrue(fallback.warnings.any { it.contains("invalid citations") })
    }

    @Test
    fun `model synthesis requests brief ASD STE100 answers`() = runBlocking {
        val retrieval = retrieval(
            scored(evidence("gateway", "The gateway validates signed tokens before routing requests."), 0.9),
        )
        var capturedRequest: ChatRequest? = null
        val capturingModel = object : ChatModel {
            override val name = "capturing-test"

            override suspend fun complete(request: ChatRequest): ChatResponse {
                capturedRequest = request
                return ChatResponse(
                    """{"status":"answered","answer":"The gateway validates signed tokens [1].","citationIndices":[1]}""",
                    name,
                )
            }
        }

        ModelAnswerSynthesizer(capturingModel).synthesize(
            AnswerRequest("How does the gateway validate requests?"),
            retrieval,
        )

        val request = requireNotNull(capturedRequest)
        val systemPrompt = request.messages.single { it.role == ChatRole.SYSTEM }.content
        val userPrompt = request.messages.single { it.role == ChatRole.USER }.content
        assertEquals(500, request.maximumTokens)
        assertEquals(ChatResponseFormat.JSON_OBJECT, request.responseFormat)
        assertTrue(systemPrompt.contains("ASD-STE100 Simplified Technical English"))
        assertTrue(systemPrompt.contains("Use active voice"))
        assertTrue(systemPrompt.contains("Limit instruction sentences to 20 words"))
        assertTrue(systemPrompt.contains("descriptive sentences to 25 words"))
        assertTrue(userPrompt.contains("three short paragraphs or fewer"))
        assertTrue(userPrompt.contains("Cite every factual paragraph"))
        assertTrue(userPrompt.contains("Return only JSON shaped as:"))
        assertTrue(userPrompt.contains("citationIndices"))
    }

    @Test
    fun `model synthesis does not swallow request cancellation`() = runBlocking {
        val retrieval = retrieval(
            scored(evidence("gateway", "The gateway validates signed tokens before routing requests."), 0.9),
        )
        val cancelledModel = object : ChatModel {
            override val name = "cancelled-test"

            override suspend fun complete(request: ChatRequest): ChatResponse {
                throw CancellationException("request disconnected")
            }
        }

        assertFailsWith<CancellationException> {
            ModelAnswerSynthesizer(cancelledModel).synthesize(
                AnswerRequest("How does the gateway validate requests?"),
                retrieval,
            )
        }
    }

    private fun retrieval(scored: ScoredEvidence): RetrievalOutcome {
        val expanded = ExpandedEvidence(scored, listOf(scored.evidence.chunk), scored.evidence.chunk.contextualText)
        return RetrievalOutcome(
            SearchResponse(
                query = "test query",
                hits = emptyList(),
                totalCandidates = 1,
                tookMillis = 1,
                generatedAt = Instant.parse("2026-07-18T12:00:00Z"),
            ),
            listOf(expanded),
        )
    }

    private fun fixedChatModel(content: String): ChatModel = object : ChatModel {
        override val name: String = "test-chat"

        override suspend fun complete(request: ChatRequest): ChatResponse =
            ChatResponse(content, name)
    }
}

package io.knowledgebase.ai

import kotlin.math.abs
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class AiModelsTest {
    @Test
    fun `AI provider transport requires TLS except exact loopback hosts`() {
        val transport = AiHttpTransport { AiHttpResponse(200, "{}") }

        assertFailsWith<IllegalArgumentException> {
            OpenAiCompatibleChatModel(
                baseUrl = "http://models.internal.example/v1",
                apiKeyProvider = { "secret" },
                name = "unsafe",
                transport = transport,
            )
        }
        OpenAiCompatibleChatModel(
            baseUrl = "http://127.0.0.1:9000/v1",
            apiKeyProvider = { null },
            name = "local",
            transport = transport,
        )
    }

    @Test
    fun `hash embeddings are deterministic normalized and 3072 dimensional`() = runBlocking {
        val model = HashEmbeddingModel()
        val first = model.embed("Kotlin gateway authentication")
        val again = model.embed("Kotlin gateway authentication")
        val related = model.embed("authentication for the Kotlin gateway")
        val unrelated = model.embed("quarterly catering invoice")

        assertEquals(3_072, first.dimensions)
        assertEquals(first, again)
        val squaredNorm = first.values.sumOf { value -> value.toDouble() * value.toDouble() }
        val norm = kotlin.math.sqrt(squaredNorm)
        assertTrue(abs(norm - 1.0) < 0.0001)
        assertTrue(first.cosineSimilarity(related) > first.cosineSimilarity(unrelated))
    }

    @Test
    fun `OpenAI compatible embedding adapter delegates through abstract transport`() = runBlocking {
        var captured: AiHttpRequest? = null
        val transport = AiHttpTransport { request ->
            captured = request
            AiHttpResponse(
                status = 200,
                body = """{"data":[{"index":0,"embedding":[0.1,0.2,0.3]}],"model":"embed-test"}""",
            )
        }
        val model = OpenAiCompatibleEmbeddingModel(
            baseUrl = "https://provider.test/v1",
            apiKeyProvider = { "secret-key" },
            name = "embed-test",
            dimensions = 3,
            transport = transport,
        )

        val result = model.embed("hello")
        val sent = requireNotNull(captured)

        assertEquals(listOf(0.1f, 0.2f, 0.3f), result.values)
        assertEquals("https://provider.test/v1/embeddings", sent.url)
        assertEquals("Bearer secret-key", sent.headers["Authorization"])
        assertTrue(sent.body.contains("\"dimensions\":3"))
        assertFalse(sent.body.contains("input_type"))
        assertFalse(sent.body.contains("secret-key"))
        assertEquals(120_000, sent.timeoutMillis)
    }

    @Test
    fun `strict embedding adapter separates document and query encoders and verifies identity`() = runBlocking {
        val revision = "44399559930365213510b1ee2eb15ded83374f0e"
        val generation = "ibm-granite/granite-embedding-311m-multilingual-r2@$revision:prose:3"
        val requests = mutableListOf<AiHttpRequest>()
        val model = OpenAiCompatibleEmbeddingModel(
            baseUrl = "http://127.0.0.1:8091/v1",
            apiKeyProvider = { null },
            name = "ibm-granite/granite-embedding-311m-multilingual-r2",
            dimensions = 3,
            generation = generation,
            revision = revision,
            sendInputType = true,
            requireProviderIdentity = true,
            transport = AiHttpTransport { request ->
                requests += request
                if (request.method == "GET") {
                    AiHttpResponse(
                        200,
                        """{"status":"ok","model":"ibm-granite/granite-embedding-311m-multilingual-r2","revision":"$revision","nativeDimensions":768,"supportedDimensions":[384,768,3],"generations":{"prose":"$generation"},"generationInputContracts":{"$generation":"embedding-document-v1"},"queryInputContract":"embedding-query-v1"}""",
                    )
                } else {
                    AiHttpResponse(
                        200,
                        """{"data":[{"index":0,"embedding":[0.1,0.2,0.3]}],"model":"ibm-granite/granite-embedding-311m-multilingual-r2","generation":"$generation","revision":"$revision","dimensions":3,"inputContract":"${if (request.body.contains("query")) "embedding-query-v1" else "embedding-document-v1"}","generationInputContract":"embedding-document-v1"}""",
                    )
                }
            },
        )

        val document = model.embedDocuments(listOf("document evidence")).single()
        val query = model.embedQueries(listOf("retrieval question")).single()
        model.checkReady()

        assertEquals(generation, document.generation)
        assertEquals(revision, query.revision)
        assertTrue(requests[0].body.contains("\"input_type\":\"document\""))
        assertTrue(requests[1].body.contains("\"input_type\":\"query\""))
        assertEquals("http://127.0.0.1:8091/health", requests[2].url)
        assertEquals("GET", requests[2].method)
        assertFalse(requests[2].headers.containsKey("Authorization"))
        assertEquals(120_000, requests[0].timeoutMillis)
        assertEquals(30_000, requests[1].timeoutMillis)
        assertEquals(10_000, requests[2].timeoutMillis)
    }

    @Test
    fun `embedding transport failures are wrapped without input or transport details`() = runBlocking {
        val model = OpenAiCompatibleEmbeddingModel(
            baseUrl = "http://localhost:8091/v1",
            apiKeyProvider = { null },
            dimensions = 3,
            transport = AiHttpTransport {
                throw IOException("socket failed while sending confidential question")
            },
        )

        val failure = assertFailsWith<AiProviderException> {
            model.embedQuery("confidential question")
        }

        assertEquals("AI embedding request could not reach the provider", failure.message)
        assertFalse(failure.message.orEmpty().contains("confidential"))
        assertFalse(failure.message.orEmpty().contains("socket"))
    }

    @Test
    fun `strict embedding adapter fails closed on generation mismatch`() = runBlocking {
        val revision = "44399559930365213510b1ee2eb15ded83374f0e"
        val expected = "ibm-granite/granite-embedding-311m-multilingual-r2@$revision:prose:3"
        val model = OpenAiCompatibleEmbeddingModel(
            baseUrl = "http://localhost:8091/v1",
            apiKeyProvider = { null },
            name = "ibm-granite/granite-embedding-311m-multilingual-r2",
            dimensions = 3,
            generation = expected,
            revision = revision,
            sendInputType = true,
            requireProviderIdentity = true,
            transport = AiHttpTransport {
                AiHttpResponse(
                    200,
                    """{"data":[{"index":0,"embedding":[0.1,0.2,0.3]}],"model":"ibm-granite/granite-embedding-311m-multilingual-r2","generation":"wrong-generation","revision":"$revision","dimensions":3,"inputContract":"embedding-query-v1","generationInputContract":"embedding-document-v1"}""",
                )
            },
        )

        val failure = assertFailsWith<IllegalArgumentException> {
            model.embedQuery("question")
        }
        assertNotNull(failure.message)
        assertFalse(failure.message.orEmpty().contains("question"))
    }

    @Test
    fun `OpenAI compatible chat adapter supports JSON mode`() = runBlocking {
        var captured: AiHttpRequest? = null
        val model = OpenAiCompatibleChatModel(
            baseUrl = "http://localhost:9000/v1",
            apiKeyProvider = { null },
            name = "local-chat",
            transport = AiHttpTransport { request ->
                captured = request
                AiHttpResponse(
                    200,
                    """{"choices":[{"message":{"content":"{\"answer\":\"ok\"}"}}],"model":"local-chat","usage":{"prompt_tokens":4,"completion_tokens":3}}""",
                )
            },
        )

        val response = model.complete(
            ChatRequest(
                messages = listOf(ChatMessage(ChatRole.USER, "Respond in JSON")),
                responseFormat = ChatResponseFormat.JSON_OBJECT,
            ),
        )
        val sent = requireNotNull(captured)

        assertEquals("{\"answer\":\"ok\"}", response.content)
        assertEquals(4, response.inputTokens)
        assertTrue(sent.body.contains("\"response_format\":{\"type\":\"json_object\"}"))
        assertFalse(sent.headers.containsKey("Authorization"))
    }
}

package io.knowledgebase.ai

import java.net.URI
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class OpenAiCompatibleEmbeddingModel(
    baseUrl: String,
    private val apiKeyProvider: () -> String?,
    override val name: String = "text-embedding-3-large",
    override val dimensions: Int = HashEmbeddingModel.DEFAULT_DIMENSIONS,
    private val transport: AiHttpTransport,
    private val organization: String? = null,
    private val sendDimensions: Boolean = true,
    override val generation: String = name,
    override val revision: String? = null,
    override val documentInputContract: String = "embedding-document-v1",
    override val queryInputContract: String = "embedding-query-v1",
    private val sendInputType: Boolean = false,
    private val requireProviderIdentity: Boolean = false,
    private val documentRequestTimeoutMillis: Long = 120_000,
    private val queryRequestTimeoutMillis: Long = 30_000,
    private val healthRequestTimeoutMillis: Long = 10_000,
    private val json: Json = providerJson(),
) : EmbeddingModel {
    private val endpoint = endpoint(baseUrl, "embeddings")
    private val healthEndpoint = providerHealthEndpoint(baseUrl)

    init {
        require(name.isNotBlank()) { "Embedding model name must not be blank" }
        require(dimensions > 0) { "Embedding dimensions must be positive" }
        require(generation.isNotBlank()) { "Embedding generation must not be blank" }
        require(revision == null || revision.isNotBlank()) {
            "Embedding revision must be null or non-blank"
        }
        require(documentInputContract.isNotBlank() && queryInputContract.isNotBlank()) {
            "Embedding input contracts must not be blank"
        }
        require(!requireProviderIdentity || revision != null) {
            "Strict embedding identity validation requires an immutable revision"
        }
        listOf(documentRequestTimeoutMillis, queryRequestTimeoutMillis, healthRequestTimeoutMillis)
            .forEach { timeout ->
                require(timeout in 1_000..600_000) {
                    "Embedding request timeouts must be between one second and ten minutes"
                }
            }
    }

    override suspend fun embed(inputs: List<String>): List<EmbeddingVector> =
        embed(inputs, EmbeddingInputType.DOCUMENT)

    override suspend fun embedDocuments(inputs: List<String>): List<EmbeddingVector> =
        embed(inputs, EmbeddingInputType.DOCUMENT)

    override suspend fun embedQueries(inputs: List<String>): List<EmbeddingVector> =
        embed(inputs, EmbeddingInputType.QUERY)

    override suspend fun checkReady() {
        if (!requireProviderIdentity) return
        val response = executeProviderRequest(
            AiHttpRequest(
                url = healthEndpoint,
                method = "GET",
                headers = requestHeaders(apiKeyProvider(), organization),
                body = "",
                timeoutMillis = healthRequestTimeoutMillis,
            ),
            "embedding health",
        )
        ensureSuccess(response, "embedding health")
        val decoded = decode<EmbeddingHealthResponse>(json, response.body, "embedding health")
        require(decoded.status in setOf("ok", "ready")) {
            "Embedding provider is not ready"
        }
        require(decoded.model == name && decoded.revision == revision) {
            "Embedding provider health reported an incompatible model revision"
        }
        require(
            decoded.nativeDimensions == dimensions || dimensions in decoded.supportedDimensions,
        ) {
            "Embedding provider health reported incompatible dimensions"
        }
        require(decoded.generations.isEmpty() || generation in decoded.generations.values) {
            "Embedding provider health reported an incompatible generation"
        }
        val generationContract = decoded.generationInputContracts[generation]
            ?: decoded.generationInputContract
        require(generationContract == documentInputContract) {
            "Embedding provider health reported an incompatible generation input contract"
        }
        require(decoded.queryInputContract == queryInputContract) {
            "Embedding provider health reported an incompatible query input contract"
        }
    }

    private suspend fun embed(
        inputs: List<String>,
        inputType: EmbeddingInputType,
    ): List<EmbeddingVector> {
        if (inputs.isEmpty()) return emptyList()
        require(inputs.none(String::isBlank)) { "Embedding inputs must not be blank" }

        val body = json.encodeToString(
            EmbeddingApiRequest(
                model = name,
                input = inputs,
                dimensions = dimensions.takeIf { sendDimensions },
                inputType = inputType.name.lowercase(Locale.ROOT).takeIf { sendInputType },
            ),
        )
        require(body.toByteArray(Charsets.UTF_8).size <= MAX_EMBEDDING_REQUEST_BYTES) {
            "Embedding request exceeds the provider payload limit"
        }
        val response = executeProviderRequest(
            AiHttpRequest(
                url = endpoint,
                headers = requestHeaders(apiKeyProvider(), organization),
                body = body,
                timeoutMillis = when (inputType) {
                    EmbeddingInputType.DOCUMENT -> documentRequestTimeoutMillis
                    EmbeddingInputType.QUERY -> queryRequestTimeoutMillis
                },
            ),
            "embedding",
        )
        ensureSuccess(response, "embedding")
        val decoded = decode<EmbeddingApiResponse>(json, response.body, "embedding")
        if (requireProviderIdentity) {
            require(decoded.model == name) {
                "Embedding provider returned an incompatible model identity"
            }
            require(decoded.generation == generation) {
                "Embedding provider returned an incompatible generation"
            }
            require(decoded.revision == revision) {
                "Embedding provider returned an incompatible model revision"
            }
            require(decoded.dimensions == dimensions) {
                "Embedding provider returned incompatible declared dimensions"
            }
            val expectedInputContract = when (inputType) {
                EmbeddingInputType.DOCUMENT -> documentInputContract
                EmbeddingInputType.QUERY -> queryInputContract
            }
            require(decoded.inputContract == expectedInputContract) {
                "Embedding provider returned an incompatible input contract"
            }
            require(decoded.generationInputContract == documentInputContract) {
                "Embedding provider returned an incompatible generation input contract"
            }
        }
        require(decoded.data.size == inputs.size) {
            "Embedding provider returned ${decoded.data.size} vectors for ${inputs.size} inputs"
        }
        val ordered = decoded.data.sortedBy(EmbeddingDatum::index)
        require(ordered.map(EmbeddingDatum::index) == inputs.indices.toList()) {
            "Embedding provider returned invalid or duplicate indices"
        }
        return ordered.map { datum ->
            require(datum.embedding.size == dimensions) {
                "Embedding provider returned ${datum.embedding.size} dimensions; expected $dimensions"
            }
            EmbeddingVector(
                values = datum.embedding.map(Double::toFloat),
                model = decoded.model.ifBlank { name },
                generation = generation,
                revision = revision,
            )
        }
    }

    private suspend fun executeProviderRequest(
        request: AiHttpRequest,
        operation: String,
    ): AiHttpResponse = try {
        transport.execute(request)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw AiProviderException("AI $operation request could not reach the provider", failure)
    }

    private companion object {
        const val MAX_EMBEDDING_REQUEST_BYTES = 2 * 1024 * 1024
    }
}

class OpenAiCompatibleChatModel(
    baseUrl: String,
    private val apiKeyProvider: () -> String?,
    override val name: String,
    private val transport: AiHttpTransport,
    private val organization: String? = null,
    private val requestTimeoutMillis: Long = 120_000,
    private val json: Json = providerJson(),
) : ChatModel {
    private val endpoint = endpoint(baseUrl, "chat/completions")

    init {
        require(name.isNotBlank()) { "Chat model name must not be blank" }
        require(requestTimeoutMillis in 1_000..600_000) {
            "Chat request timeout must be between one second and ten minutes"
        }
    }

    override suspend fun complete(request: ChatRequest): ChatResponse {
        val apiRequest = ChatApiRequest(
            model = name,
            messages = request.messages.map { message ->
                ChatApiMessage(message.role.name.lowercase(Locale.ROOT), message.content)
            },
            temperature = request.temperature,
            maximumTokens = request.maximumTokens,
            responseFormat = when (request.responseFormat) {
                ChatResponseFormat.TEXT -> null
                ChatResponseFormat.JSON_OBJECT -> ResponseFormat("json_object")
            },
        )
        val response = transport.execute(
            AiHttpRequest(
                url = endpoint,
                headers = requestHeaders(apiKeyProvider(), organization),
                body = json.encodeToString(apiRequest),
                timeoutMillis = requestTimeoutMillis,
            ),
        )
        ensureSuccess(response, "chat completion")
        val decoded = decode<ChatApiResponse>(json, response.body, "chat completion")
        val content = decoded.choices.firstOrNull()?.message?.content?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: throw AiProviderException("Chat provider returned no textual completion")
        return ChatResponse(
            content = content,
            model = decoded.model.ifBlank { name },
            inputTokens = decoded.usage?.promptTokens,
            outputTokens = decoded.usage?.completionTokens,
        )
    }
}

@PublishedApi
internal inline fun <reified T> decode(json: Json, body: String, operation: String): T = try {
    json.decodeFromString(body)
} catch (error: SerializationException) {
    throw AiProviderException("Unable to decode $operation provider response", error)
}

private fun ensureSuccess(response: AiHttpResponse, operation: String) {
    if (response.status !in 200..299) {
        throw AiProviderException("AI $operation request failed with HTTP ${response.status}")
    }
}

private fun requestHeaders(apiKey: String?, organization: String?): Map<String, String> = buildMap {
    put("Content-Type", "application/json")
    apiKey?.trim()?.takeIf(String::isNotEmpty)?.let { put("Authorization", "Bearer $it") }
    organization?.trim()?.takeIf(String::isNotEmpty)?.let { put("OpenAI-Organization", it) }
}

private fun endpoint(baseUrl: String, path: String): String {
    val trimmed = baseUrl.trim().trimEnd('/')
    val uri = runCatching { URI(trimmed) }.getOrElse {
        throw IllegalArgumentException("AI provider base URL must be an absolute URI", it)
    }
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("[")?.removeSuffix("]")
    require(
        scheme == "https" ||
            (scheme == "http" && host in LOOPBACK_AI_HOSTS),
    ) {
        "AI provider base URL must use HTTPS; HTTP is allowed only for exact loopback hosts"
    }
    require(
        !host.isNullOrBlank() &&
            uri.userInfo == null &&
            uri.query == null &&
            uri.fragment == null,
    ) {
        "AI provider base URL must not contain credentials, a query, or a fragment"
    }
    return if (trimmed.endsWith("/$path")) trimmed else "$trimmed/$path"
}

private fun providerHealthEndpoint(baseUrl: String): String {
    val trimmed = baseUrl.trim().trimEnd('/')
    val withoutApiVersion = trimmed.removeSuffix("/v1")
    return "$withoutApiVersion/health"
}

private val LOOPBACK_AI_HOSTS = setOf("localhost", "127.0.0.1", "::1")

private fun providerJson(): Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

@Serializable
private data class EmbeddingApiRequest(
    val model: String,
    val input: List<String>,
    val dimensions: Int? = null,
    @SerialName("input_type") val inputType: String? = null,
    @SerialName("encoding_format") val encodingFormat: String = "float",
)

@Serializable
private data class EmbeddingApiResponse(
    val data: List<EmbeddingDatum>,
    val model: String = "",
    val generation: String? = null,
    val revision: String? = null,
    val dimensions: Int? = null,
    val inputContract: String? = null,
    val generationInputContract: String? = null,
)

@Serializable
private data class EmbeddingHealthResponse(
    val status: String,
    val model: String,
    val revision: String,
    val nativeDimensions: Int,
    val supportedDimensions: List<Int> = emptyList(),
    val generations: Map<String, String> = emptyMap(),
    val generationInputContract: String? = null,
    val generationInputContracts: Map<String, String> = emptyMap(),
    val queryInputContract: String? = null,
)

@Serializable
private data class EmbeddingDatum(
    val index: Int,
    val embedding: List<Double>,
)

@Serializable
private data class ChatApiRequest(
    val model: String,
    val messages: List<ChatApiMessage>,
    val temperature: Double,
    @SerialName("max_tokens") val maximumTokens: Int,
    @SerialName("response_format") val responseFormat: ResponseFormat? = null,
)

@Serializable
private data class ChatApiMessage(
    val role: String,
    val content: String,
)

@Serializable
private data class ResponseFormat(val type: String)

@Serializable
private data class ChatApiResponse(
    val choices: List<ChatChoice>,
    val model: String = "",
    val usage: ChatUsage? = null,
)

@Serializable
private data class ChatChoice(val message: ChatResponseMessage)

@Serializable
private data class ChatResponseMessage(val content: String? = null)

@Serializable
private data class ChatUsage(
    @SerialName("prompt_tokens") val promptTokens: Int? = null,
    @SerialName("completion_tokens") val completionTokens: Int? = null,
)

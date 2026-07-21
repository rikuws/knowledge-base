package io.knowledgebase.ai

import kotlin.math.sqrt
import kotlinx.serialization.Serializable

@Serializable
data class EmbeddingVector(
    val values: List<Float>,
    val model: String,
    /** Immutable identifier for the vector space that produced these values. */
    val generation: String = model,
    /** Immutable upstream model revision when the provider exposes one. */
    val revision: String? = null,
) {
    val dimensions: Int
        get() = values.size

    init {
        require(values.isNotEmpty()) { "Embedding vectors must not be empty" }
        require(model.isNotBlank()) { "Embedding model must not be blank" }
        require(generation.isNotBlank()) { "Embedding generation must not be blank" }
        require(revision == null || revision.isNotBlank()) {
            "Embedding revision must be null or non-blank"
        }
        require(values.all(Float::isFinite)) { "Embedding values must be finite" }
    }

    fun cosineSimilarity(other: EmbeddingVector): Double {
        require(dimensions == other.dimensions) { "Embedding dimensions must match" }
        var dot = 0.0
        var leftNorm = 0.0
        var rightNorm = 0.0
        values.indices.forEach { index ->
            val left = values[index].toDouble()
            val right = other.values[index].toDouble()
            dot += left * right
            leftNorm += left * left
            rightNorm += right * right
        }
        if (leftNorm == 0.0 || rightNorm == 0.0) return 0.0
        return (dot / (sqrt(leftNorm) * sqrt(rightNorm))).coerceIn(-1.0, 1.0)
    }
}

@Serializable
enum class EmbeddingInputType {
    DOCUMENT,
    QUERY,
}

@Serializable
data class EmbeddingSpace(
    val generation: String,
    val model: String,
    val revision: String,
    val dimensions: Int,
) {
    init {
        require(generation.isNotBlank()) { "Embedding generation must not be blank" }
        require(model.isNotBlank()) { "Embedding model must not be blank" }
        require(revision.isNotBlank()) { "Embedding revision must not be blank" }
        require(dimensions > 0) { "Embedding dimensions must be positive" }
    }
}

interface EmbeddingModel {
    val name: String
    val dimensions: Int
    /**
     * Immutable vector-space identity. Changing this value requires a complete
     * rebuild into a separate generation; equal dimensions alone are not safe.
     */
    val generation: String
        get() = name
    val revision: String?
        get() = null
    val documentInputContract: String
        get() = "embedding-document-v1"
    val queryInputContract: String
        get() = "embedding-query-v1"
    val space: EmbeddingSpace
        get() = EmbeddingSpace(
            generation = generation,
            model = name,
            revision = requireNotNull(revision) {
                "Embedding model '$name' does not expose an immutable revision"
            },
            dimensions = dimensions,
        )

    suspend fun embed(inputs: List<String>): List<EmbeddingVector>

    suspend fun embed(input: String): EmbeddingVector = embed(listOf(input)).single()

    /** Providers with asymmetric retrieval encoders may specialize this path. */
    suspend fun embedDocuments(inputs: List<String>): List<EmbeddingVector> = embed(inputs)

    /** Providers with asymmetric retrieval encoders may specialize this path. */
    suspend fun embedQueries(inputs: List<String>): List<EmbeddingVector> = embed(inputs)

    suspend fun embedQuery(input: String): EmbeddingVector = embedQueries(listOf(input)).single()

    /** Validates configured provider identity without embedding user content. */
    suspend fun checkReady() = Unit
}

@Serializable
enum class ChatRole {
    SYSTEM,
    USER,
    ASSISTANT,
}

@Serializable
data class ChatMessage(
    val role: ChatRole,
    val content: String,
) {
    init {
        require(content.isNotBlank()) { "Chat message content must not be blank" }
    }
}

@Serializable
data class ChatRequest(
    val messages: List<ChatMessage>,
    val temperature: Double = 0.0,
    val maximumTokens: Int = 1_200,
    val responseFormat: ChatResponseFormat = ChatResponseFormat.TEXT,
) {
    init {
        require(messages.isNotEmpty()) { "Chat requests need at least one message" }
        require(temperature in 0.0..2.0) { "Chat temperature must be between 0 and 2" }
        require(maximumTokens in 1..32_768) { "maximumTokens must be between 1 and 32768" }
    }
}

@Serializable
enum class ChatResponseFormat {
    TEXT,
    JSON_OBJECT,
}

@Serializable
data class ChatResponse(
    val content: String,
    val model: String,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
) {
    init {
        require(content.isNotBlank()) { "Chat response content must not be blank" }
        require(model.isNotBlank()) { "Chat response model must not be blank" }
    }
}

interface ChatModel {
    val name: String
    suspend fun complete(request: ChatRequest): ChatResponse
}

/** Minimal HTTP boundary implemented by Ktor, java.net.http, or a test fake. */
fun interface AiHttpTransport {
    suspend fun execute(request: AiHttpRequest): AiHttpResponse
}

@Serializable
data class AiHttpRequest(
    val url: String,
    val method: String = "POST",
    val headers: Map<String, String> = emptyMap(),
    val body: String,
    val timeoutMillis: Long? = null,
) {
    init {
        require(url.isNotBlank()) { "AI HTTP URL must not be blank" }
        require(method.isNotBlank()) { "AI HTTP method must not be blank" }
        require(timeoutMillis == null || timeoutMillis in 1_000..600_000) {
            "AI HTTP timeout must be between one second and ten minutes"
        }
    }
}

@Serializable
data class AiHttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
) {
    init {
        require(status in 100..599) { "Invalid HTTP response status" }
    }
}

class AiProviderException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

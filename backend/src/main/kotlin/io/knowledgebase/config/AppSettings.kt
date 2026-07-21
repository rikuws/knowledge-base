package io.knowledgebase.config

import io.knowledgebase.connectors.SecretReference
import io.ktor.server.application.ApplicationEnvironment
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.util.Locale

enum class StorageMode {
    MEMORY,
    POSTGRES,
}

data class AiSettings(
    val baseUrl: String?,
    val apiKey: String?,
    val chatModel: String,
) {
    /** Chat/reranking configuration only. Embeddings use [EmbeddingSettings]. */
    val configured: Boolean
        get() = !baseUrl.isNullOrBlank() && !apiKey.isNullOrBlank()
}

/**
 * Dedicated prose-embedding provider. Its immutable generation is deliberately
 * independent from chat so enabling a chat model cannot disclose ingested text.
 */
data class EmbeddingSettings(
    val baseUrl: String? = null,
    val apiKey: String? = null,
    val model: String = DEFAULT_MODEL,
    val dimensions: Int = DEFAULT_DIMENSIONS,
    val revision: String = DEFAULT_REVISION,
    val generation: String = DEFAULT_GENERATION,
    val documentInputContract: String = DEFAULT_DOCUMENT_INPUT_CONTRACT,
    val queryInputContract: String = DEFAULT_QUERY_INPUT_CONTRACT,
    val documentTimeout: Duration = DEFAULT_DOCUMENT_TIMEOUT,
    val queryTimeout: Duration = DEFAULT_QUERY_TIMEOUT,
    val healthTimeout: Duration = DEFAULT_HEALTH_TIMEOUT,
) {
    val configured: Boolean
        get() = baseUrl != null

    init {
        require(model.matches(MODEL_IDENTIFIER)) {
            "Embedding model must be a bounded model identifier"
        }
        require(dimensions in 64..4_096) {
            "Embedding dimensions must be between 64 and 4096"
        }
        require(revision.matches(PINNED_REVISION)) {
            "Embedding revision must be a pinned 40-character lowercase commit hash"
        }
        require(generation.matches(GENERATION_IDENTIFIER) && revision in generation) {
            "Embedding generation must be bounded and include the pinned revision"
        }
        require(documentInputContract.matches(INPUT_CONTRACT_IDENTIFIER)) {
            "Document embedding input contract must be a bounded identifier"
        }
        require(queryInputContract.matches(INPUT_CONTRACT_IDENTIFIER)) {
            "Query embedding input contract must be a bounded identifier"
        }
        listOf(documentTimeout, queryTimeout, healthTimeout).forEach { timeout ->
            require(timeout in Duration.ofSeconds(1)..Duration.ofMinutes(10)) {
                "Embedding timeouts must be between one second and ten minutes"
            }
        }
        require(baseUrl != null || apiKey == null) {
            "Embedding API key requires KNOWLEDGE_EMBEDDING_BASE_URL"
        }
        baseUrl?.let { url ->
            val loopback = validateEmbeddingProviderUrl(url)
            require(loopback || !apiKey.isNullOrBlank()) {
                "A non-loopback embedding provider requires KNOWLEDGE_EMBEDDING_API_KEY"
            }
        }
    }

    companion object {
        const val DEFAULT_MODEL = "ibm-granite/granite-embedding-311m-multilingual-r2"
        const val DEFAULT_DIMENSIONS = 768
        const val DEFAULT_REVISION = "44399559930365213510b1ee2eb15ded83374f0e"
        const val DEFAULT_GENERATION =
            "$DEFAULT_MODEL@$DEFAULT_REVISION:prose:$DEFAULT_DIMENSIONS"
        const val DEFAULT_DOCUMENT_INPUT_CONTRACT = "granite-retrieval-document-v1"
        const val DEFAULT_QUERY_INPUT_CONTRACT = "granite-retrieval-query-v1"
        val DEFAULT_DOCUMENT_TIMEOUT: Duration = Duration.ofSeconds(120)
        val DEFAULT_QUERY_TIMEOUT: Duration = Duration.ofSeconds(30)
        val DEFAULT_HEALTH_TIMEOUT: Duration = Duration.ofSeconds(10)
        private val MODEL_IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._/-]{0,255}")
        private val PINNED_REVISION = Regex("[a-f0-9]{40}")
        private val GENERATION_IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._/@:-]{0,511}")
        private val INPUT_CONTRACT_IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    }
}

/**
 * Temporary, single-user answer-synthesis provider for local demos.
 *
 * The executable is deliberately modeled separately from [AiSettings]: Copilot
 * supplies chat completion only, while embeddings remain on their independent
 * local provider and reranking stays deterministic.
 */
data class CopilotCliSettings(
    val enabled: Boolean = false,
    val executable: String = "copilot",
    val model: String = "gpt-5.5",
    val reasoningEffort: String = "xhigh",
    val timeout: Duration = Duration.ofMinutes(5),
) {
    init {
        require(executable.isNotBlank() && '\u0000' !in executable) {
            "Copilot CLI executable must be a safe, non-blank path or command"
        }
        require(model.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) {
            "Copilot model must be a bounded model identifier"
        }
        require(reasoningEffort in SUPPORTED_REASONING_EFFORTS) {
            "Copilot reasoning effort must be one of ${SUPPORTED_REASONING_EFFORTS.sorted().joinToString()}"
        }
        require(timeout >= Duration.ofSeconds(10) && timeout <= Duration.ofMinutes(30)) {
            "Copilot timeout must be between 10 seconds and 30 minutes"
        }
    }

    companion object {
        val SUPPORTED_REASONING_EFFORTS = setOf("none", "minimal", "low", "medium", "high", "xhigh", "max")
    }
}

data class ConnectorSecuritySettings(
    val allowedSecretReferences: Set<String> = emptySet(),
    val allowedConfluenceHosts: Set<String> = emptySet(),
    val allowedJiraHosts: Set<String> = emptySet(),
    val allowedSlackWorkspaceHosts: Set<String> = emptySet(),
    val allowedSlackApiHosts: Set<String> = setOf("slack.com"),
) {
    init {
        allowedSecretReferences.forEach(::SecretReference)
        (allowedConfluenceHosts + allowedJiraHosts + allowedSlackWorkspaceHosts + allowedSlackApiHosts)
            .forEach { host ->
                require(host == normalizeConnectorHost(host)) {
                    "Connector host allowlists must contain lowercase hostnames without schemes, ports, or paths"
                }
            }
    }
}

data class AppSettings(
    val storageMode: StorageMode,
    val databaseUrl: String?,
    val databaseUser: String,
    val databasePassword: String,
    val requirePrincipalHeader: Boolean,
    val allowedRepositoryRoots: List<Path>,
    val cocoIndexCommand: List<String>,
    val cocoIndexBaseUrl: String?,
    val ai: AiSettings,
    val embedding: EmbeddingSettings = EmbeddingSettings(),
    val connectorSecurity: ConnectorSecuritySettings = ConnectorSecuritySettings(),
    val cocoIndexToken: String? = null,
    val cocoIndexWorkingDirectory: Path? = null,
    val copilotCli: CopilotCliSettings = CopilotCliSettings(),
    val bindHost: String = "127.0.0.1",
    val syncConcurrency: Int = DEFAULT_SYNC_CONCURRENCY,
    val syncRunTimeout: Duration = DEFAULT_SYNC_RUN_TIMEOUT,
    val cocoIndexProcessTimeout: Duration = DEFAULT_COCOINDEX_PROCESS_TIMEOUT,
) {
    init {
        require(storageMode != StorageMode.POSTGRES || embedding.configured) {
            "PostgreSQL mode requires a dedicated generation-aware embedding provider"
        }
        require(!copilotCli.enabled || !requirePrincipalHeader) {
            "Copilot CLI synthesis is restricted to the single-user local demo mode"
        }
        require(!copilotCli.enabled || bindHost == COPILOT_DEMO_BIND_HOST) {
            "Copilot CLI synthesis requires KNOWLEDGE_BIND_HOST=127.0.0.1"
        }
        require(!copilotCli.enabled || !ai.configured) {
            "Copilot CLI demo cannot be combined with the hosted chat provider"
        }
        require(syncConcurrency in 1..MAX_SYNC_CONCURRENCY) {
            "Sync concurrency must be between 1 and $MAX_SYNC_CONCURRENCY"
        }
        require(syncRunTimeout in MIN_SYNC_RUN_TIMEOUT..MAX_SYNC_RUN_TIMEOUT) {
            "Sync run timeout must be between ${MIN_SYNC_RUN_TIMEOUT.toSeconds()} seconds and " +
                "${MAX_SYNC_RUN_TIMEOUT.toHours()} hours"
        }
        require(cocoIndexProcessTimeout in MIN_COCOINDEX_PROCESS_TIMEOUT..MAX_COCOINDEX_PROCESS_TIMEOUT) {
            "CocoIndex process timeout must be between ${MIN_COCOINDEX_PROCESS_TIMEOUT.toSeconds()} seconds and " +
                "${MAX_COCOINDEX_PROCESS_TIMEOUT.toHours()} hours"
        }
        require(cocoIndexProcessTimeout < syncRunTimeout) {
            "CocoIndex process timeout must be shorter than the sync run timeout"
        }
        require(allowedRepositoryRoots.all { it.isAbsolute }) {
            "Allowed repository roots must be absolute"
        }
    }

    companion object {
        fun from(environment: ApplicationEnvironment): AppSettings {
            val config = environment.config
            val storage = config.propertyOrNull("knowledge.storage")?.getString().orEmpty()
                .ifBlank { "memory" }
                .uppercase()
                .let(StorageMode::valueOf)
            val configuredRoots = System.getenv("KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS")
                ?.split(System.getProperty("path.separator"))
                ?.filter(String::isNotBlank)
                ?.map { Path.of(it).normalize() }
                .orEmpty()
            val allowedRoots = configuredRoots.distinct()
            val command = System.getenv("KNOWLEDGE_COCOINDEX_COMMAND")
                ?.split(Regex("\\s+"))
                ?.filter(String::isNotBlank)
                .orEmpty()
                .ifEmpty { listOf("knowledge-code-indexer", "sync") }
            return AppSettings(
                storageMode = storage,
                databaseUrl = config.propertyOrNull("knowledge.databaseUrl")?.getString()
                    ?.takeIf(String::isNotBlank),
                databaseUser = config.propertyOrNull("knowledge.databaseUser")?.getString()
                    ?: "knowledge",
                databasePassword = config.propertyOrNull("knowledge.databasePassword")?.getString()
                    ?: "knowledge",
                requirePrincipalHeader = config.propertyOrNull("knowledge.requirePrincipalHeader")
                    ?.getString()?.toBooleanStrictOrNull() ?: false,
                allowedRepositoryRoots = allowedRoots,
                cocoIndexCommand = command,
                cocoIndexBaseUrl = System.getenv("KNOWLEDGE_COCOINDEX_URL")
                    ?.takeIf(String::isNotBlank),
                ai = AiSettings(
                    baseUrl = System.getenv("KNOWLEDGE_AI_BASE_URL")?.takeIf(String::isNotBlank),
                    apiKey = System.getenv("KNOWLEDGE_AI_API_KEY")?.takeIf(String::isNotBlank),
                    chatModel = System.getenv("KNOWLEDGE_CHAT_MODEL") ?: "gpt-5-mini",
                ),
                embedding = embeddingSettingsFrom(System.getenv()),
                connectorSecurity = ConnectorSecuritySettings(
                    allowedSecretReferences = config.csv("knowledge.allowedConnectorSecretReferences"),
                    allowedConfluenceHosts = config.hosts("knowledge.allowedConfluenceHosts"),
                    allowedJiraHosts = config.hosts("knowledge.allowedJiraHosts"),
                    allowedSlackWorkspaceHosts = config.hosts("knowledge.allowedSlackWorkspaceHosts"),
                    allowedSlackApiHosts = config.hosts(
                        "knowledge.allowedSlackApiHosts",
                        default = setOf("slack.com"),
                    ),
                ),
                cocoIndexToken = System.getenv("KNOWLEDGE_COCOINDEX_TOKEN")
                    ?.trim()
                    ?.takeIf(String::isNotEmpty),
                cocoIndexWorkingDirectory = System.getenv("KNOWLEDGE_INDEXER_DIRECTORY")
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?.let { Path.of(it).toAbsolutePath().normalize() },
                copilotCli = copilotCliSettingsFrom(System.getenv()),
                bindHost = config.propertyOrNull("ktor.deployment.host")
                    ?.getString()
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: "127.0.0.1",
                syncConcurrency = syncConcurrencyFrom(
                    config.propertyOrNull("knowledge.syncConcurrency")?.getString(),
                ),
                syncRunTimeout = syncRunTimeoutFrom(
                    config.propertyOrNull("knowledge.syncRunTimeoutSeconds")?.getString(),
                ),
                cocoIndexProcessTimeout = cocoIndexProcessTimeoutFrom(
                    config.propertyOrNull("knowledge.cocoIndexProcessTimeoutSeconds")?.getString(),
                ),
            )
        }

        private const val COPILOT_DEMO_BIND_HOST = "127.0.0.1"
        const val DEFAULT_SYNC_CONCURRENCY = 2
        const val MAX_SYNC_CONCURRENCY = 32
        val DEFAULT_SYNC_RUN_TIMEOUT: Duration = Duration.ofHours(1)
        val MIN_SYNC_RUN_TIMEOUT: Duration = Duration.ofMinutes(1)
        val MAX_SYNC_RUN_TIMEOUT: Duration = Duration.ofHours(24)
        val DEFAULT_COCOINDEX_PROCESS_TIMEOUT: Duration = Duration.ofMinutes(45)
        val MIN_COCOINDEX_PROCESS_TIMEOUT: Duration = Duration.ofMinutes(1)
        val MAX_COCOINDEX_PROCESS_TIMEOUT: Duration = Duration.ofHours(24)

        private fun io.ktor.server.config.ApplicationConfig.csv(path: String): Set<String> =
            propertyOrNull(path)?.getString()
                ?.split(',')
                ?.map(String::trim)
                ?.filter(String::isNotBlank)
                ?.toSet()
                .orEmpty()

        private fun io.ktor.server.config.ApplicationConfig.hosts(
            path: String,
            default: Set<String> = emptySet(),
        ): Set<String> = csv(path)
            .mapTo(mutableSetOf(), ::normalizeConnectorHost)
            .ifEmpty { default }
    }
}

internal fun embeddingSettingsFrom(environment: Map<String, String>): EmbeddingSettings {
    val baseUrl = environment["KNOWLEDGE_EMBEDDING_BASE_URL"]
        ?.trim()
        ?.takeIf(String::isNotEmpty)
    val explicitApiKey = environment["KNOWLEDGE_EMBEDDING_API_KEY"]
        ?.trim()
        ?.takeIf(String::isNotEmpty)
    val cocoIndexToken = environment["KNOWLEDGE_COCOINDEX_TOKEN"]
        ?.trim()
        ?.takeIf(String::isNotEmpty)
    val usesCocoIndexSidecar = baseUrl != null &&
        environment["KNOWLEDGE_COCOINDEX_URL"]
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { sameProviderOrigin(baseUrl, it) } == true
    if (usesCocoIndexSidecar && explicitApiKey != null && cocoIndexToken != null) {
        require(explicitApiKey == cocoIndexToken) {
            "Embedding and CocoIndex tokens must match when they address the same sidecar"
        }
    }
    val model = environment["KNOWLEDGE_EMBEDDING_MODEL"]
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?: EmbeddingSettings.DEFAULT_MODEL
    val dimensions = environment["KNOWLEDGE_EMBEDDING_DIMENSIONS"]
        ?.trim()
        ?.let { value ->
            value.toIntOrNull()
                ?: throw IllegalArgumentException(
                    "KNOWLEDGE_EMBEDDING_DIMENSIONS must be an integer",
                )
        }
        ?: EmbeddingSettings.DEFAULT_DIMENSIONS
    val revision = environment["KNOWLEDGE_EMBEDDING_REVISION"]
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?: EmbeddingSettings.DEFAULT_REVISION
    val generation = environment["KNOWLEDGE_EMBEDDING_GENERATION"]
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?: "$model@$revision:prose:$dimensions"
    return EmbeddingSettings(
        baseUrl = baseUrl,
        apiKey = explicitApiKey ?: cocoIndexToken.takeIf { usesCocoIndexSidecar },
        model = model,
        dimensions = dimensions,
        revision = revision,
        generation = generation,
        documentInputContract = environment["KNOWLEDGE_EMBEDDING_DOCUMENT_INPUT_CONTRACT"]
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: EmbeddingSettings.DEFAULT_DOCUMENT_INPUT_CONTRACT,
        queryInputContract = environment["KNOWLEDGE_EMBEDDING_QUERY_INPUT_CONTRACT"]
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: EmbeddingSettings.DEFAULT_QUERY_INPUT_CONTRACT,
        documentTimeout = embeddingTimeout(
            environment,
            "KNOWLEDGE_EMBEDDING_DOCUMENT_TIMEOUT_SECONDS",
            EmbeddingSettings.DEFAULT_DOCUMENT_TIMEOUT,
        ),
        queryTimeout = embeddingTimeout(
            environment,
            "KNOWLEDGE_EMBEDDING_QUERY_TIMEOUT_SECONDS",
            EmbeddingSettings.DEFAULT_QUERY_TIMEOUT,
        ),
        healthTimeout = embeddingTimeout(
            environment,
            "KNOWLEDGE_EMBEDDING_HEALTH_TIMEOUT_SECONDS",
            EmbeddingSettings.DEFAULT_HEALTH_TIMEOUT,
        ),
    )
}

private fun embeddingTimeout(
    environment: Map<String, String>,
    name: String,
    default: Duration,
): Duration = environment[name]
    ?.trim()
    ?.let { value ->
        val seconds = value.toLongOrNull()
            ?: throw IllegalArgumentException("$name must be an integer")
        runCatching { Duration.ofSeconds(seconds) }
            .getOrElse { throw IllegalArgumentException("$name is out of range") }
    }
    ?: default

private fun sameProviderOrigin(left: String, right: String): Boolean {
    val leftUri = runCatching { URI(left) }.getOrNull() ?: return false
    val rightUri = runCatching { URI(right) }.getOrNull() ?: return false
    fun URI.effectivePort(): Int = if (port >= 0) port else if (scheme.equals("https", true)) 443 else 80
    return leftUri.scheme.equals(rightUri.scheme, true) &&
        leftUri.host.equals(rightUri.host, true) &&
        leftUri.effectivePort() == rightUri.effectivePort()
}

/** Returns true only for an exact loopback host after validating the provider URL. */
internal fun validateEmbeddingProviderUrl(value: String): Boolean {
    val uri = runCatching { URI(value.trim().trimEnd('/')) }.getOrElse {
        throw IllegalArgumentException("Embedding provider base URL must be an absolute URI", it)
    }
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("[")?.removeSuffix("]")
    val loopback = host in setOf("localhost", "127.0.0.1", "::1")
    require(scheme == "https" || (scheme == "http" && loopback)) {
        "Embedding provider base URL must use HTTPS; HTTP is allowed only for exact loopback hosts"
    }
    require(
        !host.isNullOrBlank() &&
            uri.userInfo == null &&
            uri.query == null &&
            uri.fragment == null,
    ) {
        "Embedding provider base URL must not contain credentials, a query, or a fragment"
    }
    return loopback
}

internal fun syncConcurrencyFrom(value: String?): Int = value
    ?.trim()
    ?.toIntOrNull()
    ?: if (value == null) {
        AppSettings.DEFAULT_SYNC_CONCURRENCY
    } else {
        throw IllegalArgumentException("KNOWLEDGE_SYNC_CONCURRENCY must be an integer")
    }

internal fun syncRunTimeoutFrom(value: String?): Duration {
    val seconds = value
        ?.trim()
        ?.toLongOrNull()
        ?: if (value == null) {
            return AppSettings.DEFAULT_SYNC_RUN_TIMEOUT
        } else {
            throw IllegalArgumentException("KNOWLEDGE_SYNC_RUN_TIMEOUT_SECONDS must be an integer")
        }
    return runCatching { Duration.ofSeconds(seconds) }
        .getOrElse {
            throw IllegalArgumentException("KNOWLEDGE_SYNC_RUN_TIMEOUT_SECONDS is out of range")
        }
}

internal fun cocoIndexProcessTimeoutFrom(value: String?): Duration {
    val seconds = value
        ?.trim()
        ?.toLongOrNull()
        ?: if (value == null) {
            return AppSettings.DEFAULT_COCOINDEX_PROCESS_TIMEOUT
        } else {
            throw IllegalArgumentException("KNOWLEDGE_COCOINDEX_PROCESS_TIMEOUT_SECONDS must be an integer")
        }
    return runCatching { Duration.ofSeconds(seconds) }
        .getOrElse {
            throw IllegalArgumentException("KNOWLEDGE_COCOINDEX_PROCESS_TIMEOUT_SECONDS is out of range")
        }
}

internal fun copilotCliSettingsFrom(environment: Map<String, String>): CopilotCliSettings {
    val enabled = environment["KNOWLEDGE_COPILOT_CLI_ENABLED"]
        ?.trim()
        ?.let { value ->
            value.toBooleanStrictOrNull()
                ?: throw IllegalArgumentException(
                    "KNOWLEDGE_COPILOT_CLI_ENABLED must be true or false",
                )
        }
        ?: false
    val timeoutSeconds = environment["KNOWLEDGE_COPILOT_TIMEOUT_SECONDS"]
        ?.trim()
        ?.let { value ->
            value.toLongOrNull()
                ?: throw IllegalArgumentException(
                    "KNOWLEDGE_COPILOT_TIMEOUT_SECONDS must be an integer",
                )
        }
        ?: 300L
    return CopilotCliSettings(
        enabled = enabled,
        executable = environment["KNOWLEDGE_COPILOT_COMMAND"]
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: "copilot",
        model = environment["KNOWLEDGE_COPILOT_MODEL"]
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: "gpt-5.5",
        reasoningEffort = environment["KNOWLEDGE_COPILOT_REASONING_EFFORT"]
            ?.trim()
            ?.lowercase()
            ?.takeIf(String::isNotEmpty)
            ?: "xhigh",
        timeout = Duration.ofSeconds(timeoutSeconds),
    )
}

fun normalizeConnectorHost(value: String): String {
    val normalized = value.trim().lowercase().trimEnd('.')
    require(normalized.isNotBlank() && normalized.length <= 253) {
        "Connector hosts must be between 1 and 253 characters"
    }
    require(normalized.matches(Regex("[a-z0-9]+(?:[.-][a-z0-9]+)*"))) {
        "Connector hosts must be hostnames or IPv4 addresses without schemes, ports, or paths"
    }
    return normalized
}

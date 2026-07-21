package io.knowledgebase.ingestion

import io.knowledgebase.connectors.DelegatedIndexReceipt
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.sync.SafeSyncFailureCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit

@Serializable
enum class CocoIndexMode {
    @SerialName("incremental")
    INCREMENTAL,

    @SerialName("full")
    FULL,

    @SerialName("live")
    LIVE,
}

object CocoIndexDefaults {
    const val maximumFileBytes: Long = 2L * 1024 * 1024
    const val maximumAllowedFileBytes: Long = 16L * 1024 * 1024
    const val maximumFileCount: Int = 100_000
    const val maximumAllowedFileCount: Int = 1_000_000
    const val maximumTotalBytes: Long = 1024L * 1024 * 1024
    const val maximumAllowedTotalBytes: Long = 16L * 1024 * 1024 * 1024
    const val maximumDirectoryCount: Int = 100_000
    const val maximumAllowedDirectoryCount: Int = 1_000_000
    const val maximumTraversalDepth: Int = 128
    const val maximumAllowedTraversalDepth: Int = 512
    const val maximumVisitedEntryCount: Int = 250_000
    const val maximumAllowedVisitedEntryCount: Int = 2_000_000
    const val maximumGlobPatterns: Int = 128
    const val maximumGlobPatternLength: Int = 512
    const val maximumProjectIds: Int = 100
    const val maximumProjectIdLength: Int = 200

    val allowGlobs: List<String> = listOf(
        "**/*.c",
        "**/*.cc",
        "**/*.cpp",
        "**/*.cs",
        "**/*.css",
        "**/*.go",
        "**/*.graphql",
        "**/*.h",
        "**/*.hpp",
        "**/*.html",
        "**/*.java",
        "**/*.json",
        "**/*.js",
        "**/*.jsx",
        "**/*.kt",
        "**/*.kts",
        "**/*.php",
        "**/*.py",
        "**/*.rb",
        "**/*.rs",
        "**/*.scala",
        "**/*.sh",
        "**/*.sql",
        "**/*.svelte",
        "**/*.swift",
        "**/*.toml",
        "**/*.ts",
        "**/*.tsx",
        "**/*.vue",
        "**/*.xml",
        "**/*.yaml",
        "**/*.yml",
    )

    val denyGlobs: List<String> = listOf(
        "**/.*",
        "**/.*/**",
        "**/Carthage",
        "**/Carthage/**",
        "**/DerivedData",
        "**/DerivedData/**",
        "**/Pods",
        "**/Pods/**",
        "**/__pycache__",
        "**/__pycache__/**",
        "**/.git",
        "**/.git/**",
        "**/.idea",
        "**/.idea/**",
        "**/.next",
        "**/.next/**",
        "**/.venv",
        "**/.venv/**",
        "**/build",
        "**/build/**",
        "**/buck-out",
        "**/buck-out/**",
        "**/cdk.out",
        "**/cdk.out/**",
        "**/cmake-build-*",
        "**/cmake-build-*/**",
        "**/coverage",
        "**/coverage/**",
        "**/dist",
        "**/dist/**",
        "**/*.map",
        "**/*.markdown",
        "**/*.md",
        "**/*.mdx",
        "**/*.min.js",
        "**/package-lock.json",
        "**/pnpm-lock.yaml",
        "**/node_modules",
        "**/node_modules/**",
        "**/target",
        "**/target/**",
        "**/venv",
        "**/venv/**",
        "**/vendor",
        "**/vendor/**",
    )
}

/** Everything the Python worker receives is serialized as JSON on stdin. */
@Serializable
data class CocoIndexRequest(
    val operationId: String,
    val sourceId: String,
    val projectIds: Set<String>,
    val canonicalRoot: String,
    val mode: CocoIndexMode = CocoIndexMode.INCREMENTAL,
    val allowGlobs: List<String> = CocoIndexDefaults.allowGlobs,
    val denyGlobs: List<String> = CocoIndexDefaults.denyGlobs,
    val maximumFileBytes: Long = CocoIndexDefaults.maximumFileBytes,
    val maximumFileCount: Int = CocoIndexDefaults.maximumFileCount,
    val maximumTotalBytes: Long = CocoIndexDefaults.maximumTotalBytes,
    val maximumDirectoryCount: Int = CocoIndexDefaults.maximumDirectoryCount,
    val maximumTraversalDepth: Int = CocoIndexDefaults.maximumTraversalDepth,
    val maximumVisitedEntryCount: Int = CocoIndexDefaults.maximumVisitedEntryCount,
    val previousCursor: String? = null,
    val targetRevision: String? = null,
) {
    init {
        require(operationId.isNotBlank()) { "CocoIndex operation id must not be blank" }
        require(sourceId.isNotBlank()) { "CocoIndex source id must not be blank" }
        require(Path.of(canonicalRoot).isAbsolute) { "CocoIndex canonical root must be absolute" }
        require(projectIds.size <= CocoIndexDefaults.maximumProjectIds) {
            "CocoIndex project ids must contain at most ${CocoIndexDefaults.maximumProjectIds} entries"
        }
        require(projectIds.all { it.isNotBlank() && it.length <= CocoIndexDefaults.maximumProjectIdLength }) {
            "CocoIndex project ids must be between 1 and ${CocoIndexDefaults.maximumProjectIdLength} characters"
        }
        requireCocoIndexGlobs("CocoIndex allow globs", allowGlobs)
        requireCocoIndexGlobs("CocoIndex deny globs", denyGlobs)
        require(maximumFileBytes in 1..CocoIndexDefaults.maximumAllowedFileBytes) {
            "CocoIndex maximum file size must be between 1 byte and 16 MiB"
        }
        require(maximumFileCount in 1..CocoIndexDefaults.maximumAllowedFileCount) {
            "CocoIndex maximum file count must be between 1 and 1,000,000"
        }
        require(maximumTotalBytes in 1..CocoIndexDefaults.maximumAllowedTotalBytes) {
            "CocoIndex maximum total size must be between 1 byte and 16 GiB"
        }
        require(maximumDirectoryCount in 1..CocoIndexDefaults.maximumAllowedDirectoryCount) {
            "CocoIndex maximum directory count must be between 1 and 1,000,000"
        }
        require(maximumTraversalDepth in 1..CocoIndexDefaults.maximumAllowedTraversalDepth) {
            "CocoIndex maximum traversal depth must be between 1 and 512"
        }
        require(maximumVisitedEntryCount in 1..CocoIndexDefaults.maximumAllowedVisitedEntryCount) {
            "CocoIndex maximum visited entry count must be between 1 and 2,000,000"
        }
    }
}

internal fun requireCocoIndexGlobs(
    label: String,
    patterns: List<String>,
    allowEmpty: Boolean = false,
) {
    require(allowEmpty || patterns.isNotEmpty()) { "$label must not be empty" }
    require(patterns.size <= CocoIndexDefaults.maximumGlobPatterns) {
        "$label must contain at most ${CocoIndexDefaults.maximumGlobPatterns} patterns"
    }
    patterns.forEach { pattern ->
        require(pattern.isNotBlank() && pattern.length <= CocoIndexDefaults.maximumGlobPatternLength) {
            "$label patterns must be between 1 and ${CocoIndexDefaults.maximumGlobPatternLength} characters"
        }
        require('\u0000' !in pattern) { "$label patterns must not contain NUL" }
        val normalized = pattern.replace('\\', '/')
        require(
            !normalized.startsWith('/') &&
                !normalized.startsWith('~') &&
                !WINDOWS_ABSOLUTE_PATTERN.matches(normalized),
        ) { "$label patterns must be relative" }
        require(".." !in normalized.split('/')) { "$label patterns must not traverse parent directories" }
    }
}

private val WINDOWS_ABSOLUTE_PATTERN = Regex("^[A-Za-z]:/.*")

@Serializable
data class CocoIndexResult(
    val cursor: String,
    val targetRevision: String? = null,
    val contentFingerprint: String,
    val discoveredDocumentCount: Int,
    val indexedDocumentCount: Int,
    val indexedChunkCount: Int,
    val tombstoneCount: Int,
    val durationMillis: Long,
    val warnings: List<String> = emptyList(),
    val embeddingModel: String,
    val embeddingRevision: String,
    val embeddingGeneration: String,
    val embeddingRole: String,
    val embeddingDimensions: Int,
    val embeddingInputContract: String,
) {
    init {
        require(cursor.isNotBlank()) { "CocoIndex cursor must not be blank" }
        require(contentFingerprint.isNotBlank()) { "CocoIndex content fingerprint must not be blank" }
        require(discoveredDocumentCount >= 0) { "CocoIndex discovered count must be non-negative" }
        require(indexedDocumentCount >= 0) { "CocoIndex indexed document count must be non-negative" }
        require(indexedChunkCount >= 0) { "CocoIndex indexed chunk count must be non-negative" }
        require(tombstoneCount >= 0) { "CocoIndex tombstone count must be non-negative" }
        require(durationMillis >= 0) { "CocoIndex duration must be non-negative" }
        require(warnings.size <= 1 && warnings.all(COCOINDEX_SAFE_WARNING::matches)) {
            "CocoIndex warnings must use a bounded content-free code"
        }
        require(embeddingModel.matches(Regex("[A-Za-z0-9][A-Za-z0-9._/-]{0,255}"))) {
            "CocoIndex embedding model must be bounded"
        }
        require(embeddingRevision.matches(Regex("[a-f0-9]{40}"))) {
            "CocoIndex embedding revision must be pinned"
        }
        require(embeddingRevision in embeddingGeneration && embeddingGeneration.length <= 512) {
            "CocoIndex embedding generation must include its pinned revision"
        }
        require(embeddingRole == "document" && embeddingDimensions == CODE_EMBEDDING_DIMENSIONS) {
            "CocoIndex must emit 384-dimensional document embeddings"
        }
        require(embeddingInputContract.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))) {
            "CocoIndex embedding input contract must be bounded"
        }
    }

    fun toReceipt(request: CocoIndexRequest): DelegatedIndexReceipt {
        val sourceKey = ConnectorDigests.sha256(request.sourceId).take(16)
        return DelegatedIndexReceipt(
            indexer = "cocoindex",
            cursor = cursor,
            targetRevision = targetRevision,
            targetTable = "coco_code_$sourceKey",
            documentTargetTable = "coco_document_$sourceKey",
            contentFingerprint = contentFingerprint,
            discoveredDocumentCount = discoveredDocumentCount,
            indexedDocumentCount = indexedDocumentCount,
            indexedChunkCount = indexedChunkCount,
            tombstoneCount = tombstoneCount,
            durationMillis = durationMillis,
            warnings = warnings,
            embeddingModel = embeddingModel,
            embeddingRevision = embeddingRevision,
            embeddingGeneration = embeddingGeneration,
            embeddingRole = embeddingRole,
            embeddingDimensions = embeddingDimensions,
            embeddingInputContract = embeddingInputContract,
        )
    }
}

private const val CODE_EMBEDDING_DIMENSIONS = 384

private val COCOINDEX_SAFE_WARNING = Regex("^oversized_code_files_skipped:[1-9][0-9]{0,9}$")

fun interface CocoIndexRunner {
    suspend fun run(request: CocoIndexRequest): CocoIndexResult
}

/**
 * Process configuration contains only executable tokens and environment variable
 * names. The child receives only explicitly allowlisted values; unrelated backend
 * connector and model credentials never enter its environment.
 */
data class CocoIndexProcessConfig(
    val command: List<String>,
    val workingDirectory: Path? = null,
    val requiredInheritedEnvironment: Set<String> = setOf("POSTGRES_URL"),
    val allowedInheritedEnvironment: Set<String> = DEFAULT_ALLOWED_ENVIRONMENT,
    val timeout: Duration = Duration.ofMinutes(30),
    val maximumOutputBytes: Int = 1_048_576,
) {
    init {
        require(command.isNotEmpty() && command.all { it.isNotBlank() && '\u0000' !in it }) {
            "CocoIndex command must contain safe, non-blank tokens"
        }
        require(requiredInheritedEnvironment.all { it.matches(Regex("[A-Z][A-Z0-9_]*")) }) {
            "Inherited environment entries must be variable names, not values"
        }
        require(allowedInheritedEnvironment.all { it.matches(Regex("[A-Z][A-Z0-9_]*")) }) {
            "Allowed environment entries must be variable names, not values"
        }
        require(allowedInheritedEnvironment.containsAll(requiredInheritedEnvironment)) {
            "Every required inherited environment entry must also be explicitly allowed"
        }
        require(!timeout.isNegative && !timeout.isZero) { "CocoIndex timeout must be positive" }
        require(maximumOutputBytes in 1..16_777_216) { "Maximum output must be between 1 byte and 16 MiB" }
    }

    companion object {
        val DEFAULT_ALLOWED_ENVIRONMENT: Set<String> = setOf(
            "POSTGRES_URL",
            "PATH",
            "HOME",
            "TMPDIR",
            "LANG",
            "LC_ALL",
            "TZ",
            "SSL_CERT_FILE",
            "SSL_CERT_DIR",
            "REQUESTS_CA_BUNDLE",
            "COCOINDEX_DISABLE_USAGE_TRACKING",
            "COCOINDEX_DB",
            "COCOINDEX_LMDB_MAX_DBS",
            "COCOINDEX_LMDB_MAP_SIZE",
            "DO_NOT_TRACK",
            "GRANITE_EMBED_MODEL",
            "GRANITE_EMBED_REVISION",
            "GRANITE_EMBED_DEVICE",
            "GRANITE_EMBED_BATCH_SIZE",
            "HF_HOME",
            "HF_HUB_CACHE",
            "HF_HUB_DISABLE_TELEMETRY",
            "HF_HUB_OFFLINE",
            "HF_TOKEN",
            "HUGGING_FACE_HUB_TOKEN",
            "TRANSFORMERS_CACHE",
            "TRANSFORMERS_OFFLINE",
            "SENTENCE_TRANSFORMERS_HOME",
            "TORCH_HOME",
            "XDG_CACHE_HOME",
            "XDG_STATE_HOME",
        )
    }
}

data class CocoIndexProcessInvocation(
    val command: List<String>,
    val workingDirectory: Path?,
    val standardInput: String,
    val requiredInheritedEnvironment: Set<String>,
    val allowedInheritedEnvironment: Set<String>,
    val timeout: Duration,
    val maximumOutputBytes: Int,
)

data class CocoIndexProcessResult(
    val exitCode: Int,
    val standardOutput: String,
    val standardError: String,
    val durationMillis: Long,
)

fun interface CocoIndexProcessTransport {
    suspend fun execute(invocation: CocoIndexProcessInvocation): CocoIndexProcessResult
}

class JsonStdinCocoIndexRunner(
    private val config: CocoIndexProcessConfig,
    private val process: CocoIndexProcessTransport = JvmCocoIndexProcessTransport(),
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    },
) : CocoIndexRunner {
    override suspend fun run(request: CocoIndexRequest): CocoIndexResult {
        require(Path.of(request.canonicalRoot).isAbsolute) { "CocoIndex repository root must be absolute" }
        val invocation =
            CocoIndexProcessInvocation(
                command = config.command,
                workingDirectory = config.workingDirectory,
                standardInput = json.encodeToString(request),
                requiredInheritedEnvironment = config.requiredInheritedEnvironment,
                allowedInheritedEnvironment = config.allowedInheritedEnvironment,
                timeout = config.timeout,
                maximumOutputBytes = config.maximumOutputBytes,
            )
        val response = process.execute(invocation)
        if (response.exitCode != 0) {
            // Only the CLI-controlled exception class is retained. Its message and
            // all other stderr may contain source data and are discarded.
            throw CocoIndexWorkerException(safeWorkerFailureType(response.standardError, json))
        }
        return try {
            json.decodeFromString<CocoIndexResult>(response.standardOutput)
        } catch (failure: Exception) {
            throw CocoIndexResponseException(failure)
        }
    }
}

open class CocoIndexException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class CocoIndexWorkerException(
    val workerFailureType: String,
) : CocoIndexException("CocoIndex worker failed"), SafeSyncFailureCode {
    override val safeSyncFailureCode: String = workerFailureType
}

class CocoIndexResponseException(cause: Throwable) :
    CocoIndexException("CocoIndex worker returned an invalid response", cause), SafeSyncFailureCode {
    override val safeSyncFailureCode: String = "worker_invalid_response"
}

/**
 * Content-free launch classification. The underlying IOException may contain an
 * executable or working-directory path, so callers log only this exception's
 * type and never its cause or message.
 */
class CocoIndexLaunchException(cause: IOException) :
    CocoIndexException("CocoIndex worker could not be started", cause), SafeSyncFailureCode {
    override val safeSyncFailureCode: String = "worker_launch"
}

private fun safeWorkerFailureType(stderr: String, json: Json): String {
    // The controlled CLI writes its error envelope last. Do not accept an
    // identifier-shaped field from an unrelated earlier diagnostic line.
    val envelope = stderr
        .lineSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .lastOrNull()
        ?: return "worker_unclassified"
    return runCatching { json.decodeFromString<CocoIndexWorkerError>(envelope).error }
        .getOrNull()
        ?.takeIf(SAFE_WORKER_FAILURE_TYPE::matches)
        ?: "worker_unclassified"
}

@Serializable
private data class CocoIndexWorkerError(val error: String)

class JvmCocoIndexProcessTransport(
    private val parentEnvironment: Map<String, String> = System.getenv(),
    private val processStarted: (ProcessHandle) -> Unit = {},
) : CocoIndexProcessTransport {
    override suspend fun execute(invocation: CocoIndexProcessInvocation): CocoIndexProcessResult =
        withContext(Dispatchers.IO) {
            val missing = invocation.requiredInheritedEnvironment.filter { parentEnvironment[it].isNullOrBlank() }
            require(missing.isEmpty()) {
                "Missing required inherited environment variables: ${missing.sorted().joinToString()}"
            }

            val startedAt = System.nanoTime()
            val deadline = startedAt + invocation.timeout.toNanos()
            val builder = ProcessBuilder(invocation.command)
            invocation.workingDirectory?.let { builder.directory(it.toFile()) }
            builder.environment().apply {
                clear()
                invocation.allowedInheritedEnvironment.sorted().forEach { name ->
                    parentEnvironment[name]?.takeIf(String::isNotBlank)?.let { put(name, it) }
                }
            }
            val child = try {
                builder.start()
            } catch (failure: IOException) {
                throw CocoIndexLaunchException(failure)
            }
            val descendants = mutableSetOf<ProcessHandle>()
            captureDescendants(child, descendants)
            try {
                processStarted(child.toHandle())
            } catch (_: Exception) {
                terminate(child, descendants)
                closeProcessStreams(child)
                throw CocoIndexLaunchException(IOException("CocoIndex process tracking failed"))
            }

            val stdout = readDraining(child.inputStream, invocation.maximumOutputBytes)
            val stderr = readDraining(child.errorStream, invocation.maximumOutputBytes)
            val stdin = CompletableFuture.runAsync {
                if (invocation.standardInput.isEmpty()) {
                    child.outputStream.close()
                } else {
                    child.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                        writer.write(invocation.standardInput)
                        writer.newLine()
                    }
                }
            }

            try {
                val exitCode = waitForExit(child, descendants, deadline)
                await(stdin, deadline)
                CocoIndexProcessResult(
                    exitCode = exitCode,
                    standardOutput = await(stdout, deadline),
                    standardError = await(stderr, deadline),
                    durationMillis = (System.nanoTime() - startedAt) / 1_000_000,
                )
            } catch (_: TimeoutException) {
                throw CocoIndexTimeoutException()
            } finally {
                captureDescendants(child, descendants)
                terminate(child, descendants)
                closeProcessStreams(child)
                listOf(stdin, stdout, stderr).forEach { future -> future.cancel(true) }
            }
        }

    private suspend fun waitForExit(
        process: Process,
        descendants: MutableSet<ProcessHandle>,
        deadline: Long,
    ): Int {
        while (true) {
            captureDescendants(process, descendants)
            val remaining = remainingNanos(deadline)
            if (remaining <= 0) throw TimeoutException()
            val waitMillis = TimeUnit.NANOSECONDS.toMillis(minOf(remaining, DESCENDANT_POLL_NANOS))
                .coerceAtLeast(1)
            val completed = runInterruptible {
                process.waitFor(waitMillis, TimeUnit.MILLISECONDS)
            }
            captureDescendants(process, descendants)
            if (completed) return process.exitValue()
        }
    }

    private suspend fun <T> await(
        future: CompletableFuture<T>,
        deadline: Long,
    ): T {
        val remaining = remainingNanos(deadline)
        if (remaining <= 0) throw TimeoutException()
        return runInterruptible { future.get(remaining, TimeUnit.NANOSECONDS) }
    }

    private fun readDraining(
        stream: java.io.InputStream,
        maximumBytes: Int,
    ): CompletableFuture<String> =
        CompletableFuture.supplyAsync {
            stream.use { input ->
                val kept = ByteArrayOutputStream(minOf(maximumBytes, 8192))
                val buffer = ByteArray(8192)
                var read = input.read(buffer)
                while (read >= 0) {
                    val remaining = maximumBytes - kept.size()
                    if (remaining > 0) kept.write(buffer, 0, minOf(read, remaining))
                    read = input.read(buffer)
                }
                kept.toString(Charsets.UTF_8)
            }
        }

    private fun captureDescendants(
        process: Process,
        descendants: MutableSet<ProcessHandle>,
    ) {
        runCatching { process.toHandle().descendants().forEach(descendants::add) }
    }

    private fun terminate(
        process: Process,
        descendants: MutableSet<ProcessHandle>,
    ) {
        captureDescendants(process, descendants)
        descendants.filter(ProcessHandle::isAlive)
            .forEach { handle -> runCatching { handle.destroy() } }
        runCatching { process.destroy() }
        awaitTermination(process, descendants, GRACEFUL_SHUTDOWN)
        captureDescendants(process, descendants)
        descendants.filter(ProcessHandle::isAlive)
            .forEach { handle -> runCatching { handle.destroyForcibly() } }
        if (process.isAlive) runCatching { process.destroyForcibly() }
        awaitTermination(process, descendants, FORCED_SHUTDOWN)
        descendants.filter(ProcessHandle::isAlive)
            .forEach { handle -> runCatching { handle.destroyForcibly() } }
        if (process.isAlive) runCatching { process.destroyForcibly() }
    }

    private fun awaitTermination(
        process: Process,
        descendants: Set<ProcessHandle>,
        maximumWait: Duration,
    ) {
        val deadline = System.nanoTime() + maximumWait.toNanos()
        if (process.isAlive) {
            val remaining = remainingNanos(deadline)
            if (remaining > 0) {
                runCatching { process.waitFor(remaining, TimeUnit.NANOSECONDS) }
            }
        }
        descendants.filter(ProcessHandle::isAlive).forEach { handle ->
            val remaining = remainingNanos(deadline)
            if (remaining > 0) {
                runCatching { handle.onExit().get(remaining, TimeUnit.NANOSECONDS) }
            }
        }
    }

    private fun closeProcessStreams(process: Process) {
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    private fun remainingNanos(deadline: Long): Long = deadline - System.nanoTime()

    companion object {
        private val DESCENDANT_POLL_NANOS = Duration.ofMillis(25).toNanos()
        private val GRACEFUL_SHUTDOWN = Duration.ofMillis(200)
        private val FORCED_SHUTDOWN = Duration.ofMillis(800)
    }
}

class CocoIndexTimeoutException :
    CocoIndexException("CocoIndex worker timed out"), SafeSyncFailureCode {
    override val safeSyncFailureCode: String = "worker_timeout"
}

private val SAFE_WORKER_FAILURE_TYPE = Regex("[A-Za-z_][A-Za-z0-9_.]{0,127}")

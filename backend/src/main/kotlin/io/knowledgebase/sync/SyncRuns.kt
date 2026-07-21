package io.knowledgebase.sync

import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.storage.Database
import io.knowledgebase.storage.withConnection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

enum class SyncRunStatus(val storageValue: String) {
    QUEUED("queued"),
    RUNNING("running"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    CANCELLED("cancelled"),
    ;

    val terminal: Boolean
        get() = this in setOf(SUCCEEDED, FAILED, CANCELLED)

    companion object {
        fun fromStorage(value: String): SyncRunStatus = entries.firstOrNull { it.storageValue == value }
            ?: error("Unsupported sync run status")
    }
}

enum class SyncMode(val storageValue: String) {
    INCREMENTAL("incremental"),
    FULL("full"),
    LIVE("live"),
}

data class SyncRun(
    val id: String = "sync_${UUID.randomUUID()}",
    val sourceId: String,
    val status: SyncRunStatus = SyncRunStatus.QUEUED,
    val mode: SyncMode = SyncMode.INCREMENTAL,
    val createdAt: Instant = Instant.now(),
    val startedAt: Instant? = null,
    val finishedAt: Instant? = null,
    val documentsSeen: Int = 0,
    val chunksWritten: Int = 0,
    val warnings: List<String> = emptyList(),
    val error: String? = null,
    val failureStage: String? = null,
    val failureCode: String? = null,
) {
    init {
        require(id.isNotBlank() && sourceId.isNotBlank()) { "Sync run identity must not be blank" }
        require(documentsSeen >= 0 && chunksWritten >= 0) { "Sync run counts must not be negative" }
        require(warnings.size <= 100 && warnings.all { it.length <= 256 }) {
            "Sync run warnings must be bounded"
        }
        require(error == null || error.length <= 512) { "Sync run error must be bounded" }
        require(failureStage == null || SAFE_FAILURE_CODE.matches(failureStage)) {
            "Sync run failure stage must be a safe bounded identifier"
        }
        require(failureCode == null || SAFE_FAILURE_CODE.matches(failureCode)) {
            "Sync run failure code must be a safe bounded identifier"
        }
        require(startedAt == null || !startedAt.isBefore(createdAt)) {
            "Sync run start cannot precede creation"
        }
        require(finishedAt == null || startedAt == null || !finishedAt.isBefore(startedAt)) {
            "Sync run finish cannot precede its start"
        }
        require(!status.terminal || finishedAt != null) { "Terminal sync runs require a finish time" }
    }
}

data class SyncCompletion(
    val documentsSeen: Int,
    val chunksWritten: Int,
    val warnings: List<String> = emptyList(),
) {
    init {
        require(documentsSeen >= 0 && chunksWritten >= 0) { "Sync completion counts must not be negative" }
    }
}

data class SyncFailure(
    val stage: String,
    val code: String,
) {
    init {
        require(SAFE_FAILURE_CODE.matches(stage) && SAFE_FAILURE_CODE.matches(code)) {
            "Sync failure classification must use safe bounded identifiers"
        }
    }
}

interface SyncRunStore {
    suspend fun put(run: SyncRun)

    suspend fun get(id: String): SyncRun?

    suspend fun listForSource(sourceId: String, limit: Int = 25): List<SyncRun>

    suspend fun interruptedSourceIds(): Set<String>

    suspend fun failInterrupted(finishedAt: Instant): Int
}

class InMemorySyncRunStore : SyncRunStore {
    private val mutex = Mutex()
    private val values = linkedMapOf<String, SyncRun>()

    override suspend fun put(run: SyncRun) {
        mutex.withLock { values[run.id] = run }
    }

    override suspend fun get(id: String): SyncRun? = mutex.withLock { values[id] }

    override suspend fun listForSource(sourceId: String, limit: Int): List<SyncRun> {
        require(limit in 1..100) { "Sync run list limit must be between 1 and 100" }
        return mutex.withLock {
            values.values
                .asSequence()
                .filter { it.sourceId == sourceId }
                .sortedByDescending(SyncRun::createdAt)
                .take(limit)
                .toList()
        }
    }

    override suspend fun interruptedSourceIds(): Set<String> = mutex.withLock {
        values.values
            .filter { it.status == SyncRunStatus.QUEUED || it.status == SyncRunStatus.RUNNING }
            .mapTo(mutableSetOf(), SyncRun::sourceId)
    }

    override suspend fun failInterrupted(finishedAt: Instant): Int = mutex.withLock {
        val interrupted = values.values.filter { it.status in setOf(SyncRunStatus.QUEUED, SyncRunStatus.RUNNING) }
        interrupted.forEach { run ->
            values[run.id] = run.copy(
                status = SyncRunStatus.FAILED,
                startedAt = run.startedAt ?: run.createdAt,
                finishedAt = finishedAt.coerceAtLeast(run.startedAt ?: run.createdAt),
                error = INTERRUPTED_ERROR,
                failureStage = SYNC_RUNNER_STAGE,
                failureCode = INTERRUPTED_FAILURE_CODE,
            )
        }
        interrupted.size
    }
}

class PostgresSyncRunStore(
    private val database: Database,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : SyncRunStore {
    override suspend fun put(run: SyncRun) {
        database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                """
                INSERT INTO sync_runs (
                    id, source_id, status, mode, started_at, finished_at,
                    documents_seen, chunks_written, error, metadata, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (id) DO UPDATE SET
                    status = EXCLUDED.status,
                    started_at = EXCLUDED.started_at,
                    finished_at = EXCLUDED.finished_at,
                    documents_seen = EXCLUDED.documents_seen,
                    chunks_written = EXCLUDED.chunks_written,
                    error = EXCLUDED.error,
                    metadata = EXCLUDED.metadata
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, run.id)
                statement.setString(2, run.sourceId)
                statement.setString(3, run.status.storageValue)
                statement.setString(4, run.mode.storageValue)
                statement.setTimestamp(5, run.startedAt?.let(Timestamp::from))
                statement.setTimestamp(6, run.finishedAt?.let(Timestamp::from))
                statement.setInt(7, run.documentsSeen)
                statement.setInt(8, run.chunksWritten)
                statement.setString(9, run.error)
                statement.setString(
                    10,
                    json.encodeToString(
                        SyncRunMetadata(
                            warnings = run.warnings,
                            failureStage = run.failureStage,
                            failureCode = run.failureCode,
                        ),
                    ),
                )
                statement.setTimestamp(11, Timestamp.from(run.createdAt))
                statement.executeUpdate()
            }
        }
    }

    override suspend fun get(id: String): SyncRun? = database.dataSource.withConnection { connection ->
        connection.prepareStatement("SELECT * FROM sync_runs WHERE id = ?").use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { rows -> if (rows.next()) rows.toSyncRun() else null }
        }
    }

    override suspend fun listForSource(sourceId: String, limit: Int): List<SyncRun> {
        require(limit in 1..100) { "Sync run list limit must be between 1 and 100" }
        return database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                "SELECT * FROM sync_runs WHERE source_id = ? ORDER BY created_at DESC LIMIT ?",
            ).use { statement ->
                statement.setString(1, sourceId)
                statement.setInt(2, limit)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toSyncRun()) } }
            }
        }
    }

    override suspend fun interruptedSourceIds(): Set<String> =
        database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                "SELECT DISTINCT source_id FROM sync_runs WHERE status IN ('queued', 'running')",
            ).use { statement ->
                statement.executeQuery().use { rows ->
                    buildSet { while (rows.next()) add(rows.getString("source_id")) }
                }
            }
        }

    override suspend fun failInterrupted(finishedAt: Instant): Int =
        database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                """
                UPDATE sync_runs
                SET status = 'failed',
                    started_at = COALESCE(started_at, created_at),
                    finished_at = GREATEST(?, COALESCE(started_at, created_at)),
                    error = ?,
                    metadata = COALESCE(metadata, '{}'::jsonb) ||
                        '{"failureStage":"sync_runner","failureCode":"sync.interrupted"}'::jsonb
                WHERE status IN ('queued', 'running')
                """.trimIndent(),
            ).use { statement ->
                statement.setTimestamp(1, Timestamp.from(finishedAt))
                statement.setString(2, INTERRUPTED_ERROR)
                statement.executeUpdate()
            }
        }

    private fun ResultSet.toSyncRun(): SyncRun {
        val metadata = runCatching {
            json.decodeFromString<SyncRunMetadata>(getString("metadata"))
        }.getOrDefault(SyncRunMetadata())
        return SyncRun(
            id = getString("id"),
            sourceId = getString("source_id"),
            status = SyncRunStatus.fromStorage(getString("status")),
            mode = SyncMode.entries.firstOrNull { it.storageValue == getString("mode") }
                ?: error("Unsupported sync mode"),
            createdAt = getTimestamp("created_at").toInstant(),
            startedAt = getTimestamp("started_at")?.toInstant(),
            finishedAt = getTimestamp("finished_at")?.toInstant(),
            documentsSeen = getInt("documents_seen"),
            chunksWritten = getInt("chunks_written"),
            warnings = metadata.warnings,
            error = getString("error"),
            failureStage = metadata.failureStage,
            failureCode = metadata.failureCode,
        )
    }

    @Serializable
    private data class SyncRunMetadata(
        val warnings: List<String> = emptyList(),
        val failureStage: String? = null,
        val failureCode: String? = null,
    )
}

class BackgroundSyncRunner(
    private val store: SyncRunStore,
    private val clock: Clock = Clock.systemUTC(),
    private val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineName("knowledge-source-sync"),
    ),
    maxConcurrentRuns: Int = DEFAULT_MAX_CONCURRENT_RUNS,
    private val maxRunDuration: Duration = DEFAULT_MAX_RUN_DURATION,
) : AutoCloseable {
    init {
        require(maxConcurrentRuns in 1..MAX_CONCURRENT_RUNS) {
            "Sync concurrency must be between 1 and $MAX_CONCURRENT_RUNS"
        }
        require(!maxRunDuration.isZero && !maxRunDuration.isNegative && maxRunDuration <= MAX_RUN_DURATION) {
            "Sync run timeout must be positive and no greater than ${MAX_RUN_DURATION.toHours()} hours"
        }
    }

    private val enqueueMutex = Mutex()
    private val concurrency = Semaphore(maxConcurrentRuns)
    private val activeRuns = ConcurrentHashMap<String, String>()
    private var closed = false

    suspend fun recoverInterrupted(): Int = store.failInterrupted(clock.instant())

    suspend fun enqueue(
        sourceId: String,
        mode: SyncMode = SyncMode.INCREMENTAL,
        onQueued: suspend () -> Unit = {},
        onFailure: suspend (SyncFailure) -> Unit = {},
        work: suspend () -> SyncCompletion,
    ): SyncRun = enqueueMutex.withLock {
        check(!closed) { "Background sync runner is closed" }
        activeRuns[sourceId]?.let { activeRunId ->
            store.get(activeRunId)?.takeUnless { it.status.terminal }?.let { return@withLock it }
            activeRuns.remove(sourceId, activeRunId)
        }

        val queued = SyncRun(sourceId = sourceId, mode = mode, createdAt = clock.instant())
        onQueued()
        store.put(queued)
        activeRuns[sourceId] = queued.id
        scope.launch { runQueued(queued, onFailure, work) }
        queued
    }

    suspend fun get(id: String): SyncRun? = store.get(id)

    suspend fun listForSource(sourceId: String, limit: Int = 25): List<SyncRun> =
        store.listForSource(sourceId, limit)

    internal fun trackedSourceCount(): Int = activeRuns.size

    private suspend fun runQueued(
        queued: SyncRun,
        onFailure: suspend (SyncFailure) -> Unit,
        work: suspend () -> SyncCompletion,
    ) {
        try {
            concurrency.withPermit {
                execute(queued, onFailure, work)
            }
        } catch (cancelled: CancellationException) {
            cancelIfStillQueued(queued, onFailure, cancelled)
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                enqueueMutex.withLock {
                    activeRuns.remove(queued.sourceId, queued.id)
                }
            }
        }
    }

    private suspend fun cancelIfStillQueued(
        queued: SyncRun,
        onFailure: suspend (SyncFailure) -> Unit,
        failure: CancellationException,
    ) = withContext(NonCancellable) {
        val current = store.get(queued.id)
        if (current?.status == SyncRunStatus.QUEUED) {
            val safeFailure = safeSyncFailure(failure)
            notifyFailure(onFailure, queued, failure, safeFailure)
            store.put(
                queued.copy(
                    status = SyncRunStatus.CANCELLED,
                    finishedAt = clock.instant().coerceAtLeast(queued.createdAt),
                    error = CANCELLED_ERROR,
                    failureStage = safeFailure.stage,
                    failureCode = safeFailure.code,
                ),
            )
        }
    }

    private suspend fun execute(
        queued: SyncRun,
        onFailure: suspend (SyncFailure) -> Unit,
        work: suspend () -> SyncCompletion,
    ) {
        val started = clock.instant().coerceAtLeast(queued.createdAt)
        store.put(queued.copy(status = SyncRunStatus.RUNNING, startedAt = started))
        try {
            val completion = withTimeoutOrNull(maxRunDuration.toMillis()) { work() }
                ?: throw SyncRunTimeoutException()
            val finished = clock.instant().coerceAtLeast(started)
            store.put(
                queued.copy(
                    status = SyncRunStatus.SUCCEEDED,
                    startedAt = started,
                    finishedAt = finished,
                    documentsSeen = completion.documentsSeen,
                    chunksWritten = completion.chunksWritten,
                    warnings = completion.warnings.distinct().take(100).map { it.take(256) },
                ),
            )
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                val safeFailure = safeSyncFailure(cancelled)
                notifyFailure(onFailure, queued, cancelled, safeFailure)
                store.put(
                    queued.copy(
                        status = SyncRunStatus.CANCELLED,
                        startedAt = started,
                        finishedAt = clock.instant().coerceAtLeast(started),
                        error = CANCELLED_ERROR,
                        failureStage = safeFailure.stage,
                        failureCode = safeFailure.code,
                    ),
                )
            }
            throw cancelled
        } catch (failure: Exception) {
            val safeFailure = safeSyncFailure(failure)
            notifyFailure(onFailure, queued, failure, safeFailure)
            store.put(
                queued.copy(
                    status = SyncRunStatus.FAILED,
                    startedAt = started,
                    finishedAt = clock.instant().coerceAtLeast(started),
                    error = FAILED_ERROR,
                    failureStage = safeFailure.stage,
                    failureCode = safeFailure.code,
                ),
            )
            logger.warn(
                "Source synchronization failed runId={} failureType={} failureStage={} failureCode={}",
                queued.id,
                failure::class.simpleName,
                safeFailure.stage,
                safeFailure.code,
            )
        }
    }

    override fun close() {
        val job = scope.coroutineContext[Job]
        runBlocking {
            enqueueMutex.withLock { closed = true }
            if (job != null) {
                job.cancelAndJoin()
            } else {
                scope.cancel("Knowledge runtime is stopping")
            }
            store.failInterrupted(clock.instant())
            enqueueMutex.withLock { activeRuns.clear() }
        }
    }

    private suspend fun notifyFailure(
        onFailure: suspend (SyncFailure) -> Unit,
        run: SyncRun,
        failure: Throwable,
        safeFailure: SyncFailure,
    ) {
        runCatching { onFailure(safeFailure) }
            .onFailure { callbackFailure ->
                logger.warn(
                    "Source sync failure callback failed runId={} failureType={} callbackFailureType={}",
                    run.id,
                    failure::class.simpleName,
                    callbackFailure::class.simpleName,
                )
            }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(BackgroundSyncRunner::class.java)
        const val DEFAULT_MAX_CONCURRENT_RUNS = 2
        const val MAX_CONCURRENT_RUNS = 32
        val DEFAULT_MAX_RUN_DURATION: Duration = Duration.ofHours(1)
        val MAX_RUN_DURATION: Duration = Duration.ofDays(7)
        const val FAILED_ERROR = "Synchronization failed; inspect operator logs"
        const val CANCELLED_ERROR = "Synchronization was cancelled"
    }
}

internal class SyncRunTimeoutException : RuntimeException("Synchronization exceeded its configured deadline"),
    SafeSyncFailureCode {
    override val safeSyncFailureCode: String = RUN_TIMEOUT_FAILURE_CODE
}

internal interface SafeSyncFailureCode {
    val safeSyncFailureCode: String
}

/**
 * Classifies failures from stack-frame ownership only. Exception messages,
 * filesystem paths, source locators, filenames, and connector payloads are
 * deliberately excluded from the result and from operator logs.
 */
internal fun safeSyncFailureStage(failure: Throwable): String {
    val failures = safeFailureChain(failure)
    val failureClasses = failures.mapTo(mutableSetOf()) { it.javaClass.name }
    val stackClasses = failures
        .flatMapTo(mutableSetOf()) { throwable -> throwable.stackTrace.map(StackTraceElement::getClassName) }
    return when {
        failureClasses.contains(SyncRunTimeoutException::class.java.name) ->
            SYNC_RUNNER_STAGE
        "io.knowledgebase.ingestion.CocoIndexLaunchException" in failureClasses ->
            "cocoindex_process"
        stackClasses.any { it.startsWith("io.knowledgebase.ingestion.JvmCocoIndexProcessTransport") } ->
            "cocoindex_process"
        stackClasses.any { it.startsWith("io.knowledgebase.ingestion.JsonStdinCocoIndexRunner") } ->
            "cocoindex_worker"
        stackClasses.any { it.startsWith("io.knowledgebase.connectors.repository.LocalRepositoryConnector") } ->
            "repository_connector"
        stackClasses.any { it.startsWith("io.knowledgebase.connectors.confluence.") } ->
            "confluence_connector"
        stackClasses.any { it.startsWith("io.knowledgebase.connectors.jira.") } ->
            "jira_connector"
        stackClasses.any { it.startsWith("io.knowledgebase.connectors.slack.") } ->
            "slack_connector"
        stackClasses.any { it.startsWith("io.knowledgebase.ingestion.KnowledgeIngestionSink") } ->
            "evidence_publication"
        stackClasses.any { it.startsWith("io.knowledgebase.ingestion.PostgresConnectorCheckpointStore") } ->
            "checkpoint_storage"
        stackClasses.any { it.startsWith("io.knowledgebase.storage.") } ->
            "knowledge_storage"
        stackClasses.any { it.startsWith("io.knowledgebase.ingestion.DefaultIngestionCoordinator") } ->
            "ingestion_orchestration"
        else -> "unclassified"
    }
}

internal fun safeSyncFailureCode(failure: Throwable): String {
    val failures = safeFailureChain(failure)
    val connectorCode = failures
        .filterIsInstance<ConnectorException>()
        .firstNotNullOfOrNull { it.failureCode?.safeValue }
    return connectorCode
        ?: failures.filterIsInstance<SafeSyncFailureCode>()
            .firstOrNull()
            ?.safeSyncFailureCode
            ?.takeIf(SAFE_FAILURE_CODE::matches)
        ?: "unclassified"
}

internal fun safeSyncFailure(failure: Throwable): SyncFailure = when (failure) {
    is CancellationException -> SyncFailure(SYNC_RUNNER_STAGE, CANCELLED_FAILURE_CODE)
    else -> SyncFailure(safeSyncFailureStage(failure), safeSyncFailureCode(failure))
}

private fun safeFailureChain(failure: Throwable): List<Throwable> {
    val failures = mutableListOf<Throwable>()
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = failure
    while (current != null && failures.size < MAX_FAILURE_CAUSE_DEPTH && seen.add(current)) {
        failures += current
        current = current.cause
    }
    return failures
}

private fun Instant.coerceAtLeast(minimum: Instant): Instant = if (isBefore(minimum)) minimum else this

private const val INTERRUPTED_ERROR = "Synchronization was interrupted by a service restart"
private const val SYNC_RUNNER_STAGE = "sync_runner"
private const val RUN_TIMEOUT_FAILURE_CODE = "sync.run.timeout"
private const val CANCELLED_FAILURE_CODE = "sync.cancelled"
private const val INTERRUPTED_FAILURE_CODE = "sync.interrupted"
private const val MAX_FAILURE_CAUSE_DEPTH = 16
private val SAFE_FAILURE_CODE = Regex("[A-Za-z_][A-Za-z0-9_.]{0,127}")

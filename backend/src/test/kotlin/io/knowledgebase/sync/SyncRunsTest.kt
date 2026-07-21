package io.knowledgebase.sync

import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.ConnectorFailureCode
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.channels.Channel

class SyncRunsTest {
    @Test
    fun `a nonterminal run is reused for the same source and a later run can start`() = runBlocking {
        val store = InMemorySyncRunStore()
        val runner = BackgroundSyncRunner(store)
        try {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val duplicateWorkCalls = AtomicInteger()

            val first = runner.enqueue("source-one") {
                firstStarted.complete(Unit)
                releaseFirst.await()
                SyncCompletion(documentsSeen = 1, chunksWritten = 2)
            }
            firstStarted.await()
            val duplicate = runner.enqueue("source-one") {
                duplicateWorkCalls.incrementAndGet()
                SyncCompletion(documentsSeen = 3, chunksWritten = 4)
            }

            assertEquals(first.id, duplicate.id)
            assertEquals(0, duplicateWorkCalls.get())
            assertEquals(1, store.listForSource("source-one").size)
            releaseFirst.complete(Unit)
            assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runner, first.id).status)

            val later = runner.enqueue("source-one") {
                SyncCompletion(documentsSeen = 3, chunksWritten = 4)
            }
            assertNotEquals(first.id, later.id)
            assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runner, later.id).status)
            assertEquals(2, store.listForSource("source-one").size)
            withTimeout(2_000) {
                while (runner.trackedSourceCount() != 0) delay(10)
            }
            assertEquals(0, runner.trackedSourceCount())
        } finally {
            runner.close()
        }
    }

    @Test
    fun `concurrent duplicate enqueues persist and launch one run`() = runBlocking {
        val store = InMemorySyncRunStore()
        val runner = BackgroundSyncRunner(store)
        val startEnqueues = CompletableDeferred<Unit>()
        val workStarted = CompletableDeferred<Unit>()
        val releaseWork = CompletableDeferred<Unit>()
        val workCalls = AtomicInteger()
        val queuedCallbacks = AtomicInteger()
        try {
            val requests = (1..40).map {
                async(Dispatchers.Default) {
                    startEnqueues.await()
                    runner.enqueue(
                        sourceId = "source-race",
                        onQueued = { queuedCallbacks.incrementAndGet() },
                    ) {
                        workCalls.incrementAndGet()
                        workStarted.complete(Unit)
                        releaseWork.await()
                        SyncCompletion(documentsSeen = 1, chunksWritten = 1)
                    }
                }
            }

            startEnqueues.complete(Unit)
            val returned = requests.awaitAll()
            workStarted.await()

            assertEquals(1, returned.map(SyncRun::id).distinct().size)
            assertEquals(1, queuedCallbacks.get())
            assertEquals(1, workCalls.get())
            assertEquals(1, store.listForSource("source-race").size)
            releaseWork.complete(Unit)
            assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runner, returned.first().id).status)
        } finally {
            runner.close()
        }
    }

    @Test
    fun `process concurrency limit leaves excess sources queued`() = runBlocking {
        val store = InMemorySyncRunStore()
        val runner = BackgroundSyncRunner(store, maxConcurrentRuns = 2)
        val started = Channel<Unit>(Channel.UNLIMITED)
        val releaseWork = CompletableDeferred<Unit>()
        val concurrent = AtomicInteger()
        val peakConcurrent = AtomicInteger()
        try {
            val runs = (1..3).map { index ->
                runner.enqueue("source-$index") {
                    val active = concurrent.incrementAndGet()
                    peakConcurrent.updateAndGet { peak -> maxOf(peak, active) }
                    started.send(Unit)
                    try {
                        releaseWork.await()
                        SyncCompletion(documentsSeen = 1, chunksWritten = 1)
                    } finally {
                        concurrent.decrementAndGet()
                    }
                }
            }

            withTimeout(2_000) {
                started.receive()
                started.receive()
            }
            delay(100)
            val statuses = runs.map { requireNotNull(runner.get(it.id)).status }
            assertEquals(2, statuses.count { it == SyncRunStatus.RUNNING })
            assertEquals(1, statuses.count { it == SyncRunStatus.QUEUED })
            assertEquals(2, peakConcurrent.get())

            releaseWork.complete(Unit)
            runs.forEach { assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runner, it.id).status) }
            assertEquals(2, peakConcurrent.get())
        } finally {
            runner.close()
        }
    }

    @Test
    fun `failure details are sanitized before persistence`() = runBlocking {
        val store = InMemorySyncRunStore()
        val runner = BackgroundSyncRunner(store)
        val failureCallback = CompletableDeferred<Unit>()
        try {
            val queued = runner.enqueue(
                sourceId = "source-secret",
                onFailure = { failureCallback.complete(Unit) },
            ) {
                error("raw-token-and-upstream-payload")
            }

            val failed = awaitTerminal(runner, queued.id)
            assertEquals(SyncRunStatus.FAILED, failed.status)
            assertEquals("Synchronization failed; inspect operator logs", failed.error)
            assertEquals("unclassified", failed.failureStage)
            assertEquals("unclassified", failed.failureCode)
            assertFalse(failed.error.orEmpty().contains("raw-token"))
            assertTrue(failureCallback.isCompleted)
        } finally {
            runner.close()
        }
    }

    @Test
    fun `connector failures retain only allowlisted diagnostics`() = runBlocking {
        val store = InMemorySyncRunStore()
        val runner = BackgroundSyncRunner(store)
        try {
            val queued = runner.enqueue("source-confluence") {
                val failure = ConnectorException(
                    message = "raw upstream detail",
                    failureCode = ConnectorFailureCode.HTTP_RATE_LIMIT,
                )
                failure.stackTrace = arrayOf(
                    StackTraceElement(
                        "io.knowledgebase.connectors.confluence.ConfluenceApiTransport",
                        "execute",
                        "ConfluenceApiTransport.kt",
                        200,
                    ),
                )
                throw failure
            }

            val failed = awaitTerminal(runner, queued.id)
            assertEquals("confluence_connector", failed.failureStage)
            assertEquals("connector.http.rate_limit", failed.failureCode)
            assertFalse(failed.error.orEmpty().contains("raw upstream detail"))
        } finally {
            runner.close()
        }
    }

    @Test
    fun `run deadline fails stalled work and preserves a safe timeout code`() = runBlocking {
        val store = InMemorySyncRunStore()
        val failureCallback = CompletableDeferred<SyncFailure>()
        val runner = BackgroundSyncRunner(
            store = store,
            maxRunDuration = Duration.ofMillis(50),
        )
        try {
            val queued = runner.enqueue(
                sourceId = "source-timeout",
                onFailure = { failureCallback.complete(it) },
            ) {
                awaitCancellation()
            }

            val failed = awaitTerminal(runner, queued.id)
            assertEquals(SyncRunStatus.FAILED, failed.status)
            assertEquals("sync_runner", failed.failureStage)
            assertEquals("sync.run.timeout", failed.failureCode)
            assertEquals(SyncFailure("sync_runner", "sync.run.timeout"), failureCallback.await())
        } finally {
            runner.close()
        }
    }

    @Test
    fun `failure stage uses code ownership without exposing exception details`() {
        val failure = IOException("/private/confidential/repository/Secret.kt")
        failure.stackTrace = arrayOf(
            StackTraceElement(
                "io.knowledgebase.ingestion.JvmCocoIndexProcessTransport",
                "execute",
                "CocoIndex.kt",
                356,
            ),
        )

        val stage = safeSyncFailureStage(failure)

        assertEquals("cocoindex_process", stage)
        assertFalse(stage.contains("confidential"))
        assertFalse(stage.contains("Secret.kt"))
    }

    @Test
    fun `startup recovery fails only interrupted runs with a bounded message`() = runBlocking {
        val now = Instant.parse("2026-07-18T10:00:00Z")
        val store = InMemorySyncRunStore()
        store.put(SyncRun(id = "queued", sourceId = "s1", createdAt = now.minusSeconds(20)))
        store.put(
            SyncRun(
                id = "running",
                sourceId = "s2",
                status = SyncRunStatus.RUNNING,
                createdAt = now.minusSeconds(20),
                startedAt = now.minusSeconds(10),
            ),
        )
        store.put(
            SyncRun(
                id = "complete",
                sourceId = "s3",
                status = SyncRunStatus.SUCCEEDED,
                createdAt = now.minusSeconds(20),
                startedAt = now.minusSeconds(10),
                finishedAt = now.minusSeconds(5),
            ),
        )
        val runner = BackgroundSyncRunner(store, Clock.fixed(now, ZoneOffset.UTC))
        try {
            assertEquals(setOf("s1", "s2"), store.interruptedSourceIds())
            assertEquals(2, runner.recoverInterrupted())
            assertTrue(store.interruptedSourceIds().isEmpty())
            listOf("queued", "running").forEach { id ->
                val recovered = requireNotNull(store.get(id))
                assertEquals(SyncRunStatus.FAILED, recovered.status)
                assertEquals("Synchronization was interrupted by a service restart", recovered.error)
                assertEquals("sync_runner", recovered.failureStage)
                assertEquals("sync.interrupted", recovered.failureCode)
                assertEquals(now, recovered.finishedAt)
            }
            assertEquals(SyncRunStatus.SUCCEEDED, requireNotNull(store.get("complete")).status)
        } finally {
            runner.close()
        }
    }

    @Test
    fun `close waits for cancellation state and failure callback persistence`() = runBlocking {
        val store = InMemorySyncRunStore()
        val runner = BackgroundSyncRunner(store)
        val started = CompletableDeferred<Unit>()
        val callback = CompletableDeferred<Unit>()
        val queued = runner.enqueue(
            sourceId = "source-shutdown",
            onFailure = { callback.complete(Unit) },
        ) {
            started.complete(Unit)
            awaitCancellation()
        }
        started.await()

        runner.close()

        val cancelled = requireNotNull(store.get(queued.id))
        assertEquals(SyncRunStatus.CANCELLED, cancelled.status)
        assertEquals("Synchronization was cancelled", cancelled.error)
        assertEquals("sync_runner", cancelled.failureStage)
        assertEquals("sync.cancelled", cancelled.failureCode)
        assertTrue(callback.isCompleted)
        assertEquals(0, runner.trackedSourceCount())
    }

    private suspend fun awaitTerminal(runner: BackgroundSyncRunner, id: String): SyncRun =
        withTimeout(5_000) {
            while (true) {
                val run = runner.get(id)
                if (run != null && run.status.terminal) return@withTimeout run
                delay(10)
            }
            error("unreachable")
        }
}

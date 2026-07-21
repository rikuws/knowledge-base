package io.knowledgebase.ingestion

import io.knowledgebase.ai.EmbeddingModel
import io.knowledgebase.ai.EmbeddingVector
import io.knowledgebase.storage.EmbeddingGenerationStatus
import io.knowledgebase.storage.KnowledgeRepository
import io.knowledgebase.storage.ProseEmbeddingWrite
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory

enum class ProseEmbeddingBackfillPhase {
    STARTING,
    RUNNING,
    WAITING_RETRY,
    ACTIVATING,
    COMPLETE,
    STOPPED,
}

data class ProseEmbeddingBackfillStatus(
    val generation: String,
    val phase: ProseEmbeddingBackfillPhase,
    val eligibleChunks: Long = 0,
    val embeddedChunks: Long = 0,
    val missingChunks: Long = 0,
    val batchesCompleted: Long = 0,
    val raceDiscardedChunks: Long = 0,
    val consecutiveFailures: Int = 0,
    val lastFailureCode: String? = null,
)

/**
 * Resumable, content-race-safe backfill for a registered prose generation.
 * Progress lives in PostgreSQL shadow rows; this object owns no durable cursor.
 */
class ProseEmbeddingBackfillRunner(
    private val repository: KnowledgeRepository,
    private val embeddingModel: EmbeddingModel,
    private val batchSize: Int = 64,
    private val initialRetryDelay: Duration = Duration.ofSeconds(1),
    private val maximumRetryDelay: Duration = Duration.ofSeconds(30),
    private val closeTimeout: Duration = Duration.ofSeconds(5),
    private val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineName("prose-embedding-backfill"),
    ),
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(ProseEmbeddingBackfillRunner::class.java)
    private val status = AtomicReference(
        ProseEmbeddingBackfillStatus(
            generation = embeddingModel.generation,
            phase = ProseEmbeddingBackfillPhase.STARTING,
        ),
    )
    private var job: Job? = null

    init {
        require(batchSize in 1..256) { "Embedding backfill batch size must be between 1 and 256" }
        require(!initialRetryDelay.isNegative && !initialRetryDelay.isZero) {
            "Embedding backfill retry delay must be positive"
        }
        require(maximumRetryDelay >= initialRetryDelay) {
            "Maximum embedding retry delay must not be shorter than its initial delay"
        }
        require(!closeTimeout.isNegative && !closeTimeout.isZero) {
            "Embedding backfill close timeout must be positive"
        }
    }

    fun start() {
        check(job == null) { "Prose embedding backfill has already been started" }
        job = scope.launch { runBackfill() }
    }

    fun snapshot(): ProseEmbeddingBackfillStatus = status.get()

    private suspend fun runBackfill() {
        var retryDelay = initialRetryDelay
        try {
            while (scope.isActive) {
                try {
                    if (status.get().phase == ProseEmbeddingBackfillPhase.STARTING) {
                        val initial = refreshCoverage(ProseEmbeddingBackfillPhase.RUNNING)
                        if (initial.phase == ProseEmbeddingBackfillPhase.COMPLETE) return
                    }
                    val batch = repository.proseEmbeddingBackfillBatch(
                        generation = embeddingModel.generation,
                        limit = batchSize,
                    )
                    if (batch.isEmpty()) {
                        update { it.copy(phase = ProseEmbeddingBackfillPhase.ACTIVATING) }
                        val activated = repository.tryActivateEmbeddingGeneration(embeddingModel.generation)
                        val current = refreshCoverage(
                            if (activated) ProseEmbeddingBackfillPhase.COMPLETE else ProseEmbeddingBackfillPhase.RUNNING,
                        )
                        if (activated ||
                            (current.phase == ProseEmbeddingBackfillPhase.COMPLETE && current.missingChunks == 0L)
                        ) return
                        delay(RECHECK_DELAY_MILLIS)
                        continue
                    }

                    update { it.copy(phase = ProseEmbeddingBackfillPhase.RUNNING) }
                    val vectors = embeddingModel.embedDocuments(batch.map { it.contextualText })
                    validateVectors(vectors, batch.size)
                    val written = repository.upsertProseEmbeddingGeneration(
                        generation = embeddingModel.generation,
                        writes = batch.zip(vectors) { input, vector ->
                            ProseEmbeddingWrite(input.chunkId, input.inputHash, vector.values)
                        },
                    )
                    update { current ->
                        val embedded = current.embeddedChunks + written
                        val eligible = current.eligibleChunks.coerceAtLeast(embedded)
                        current.copy(
                            phase = ProseEmbeddingBackfillPhase.RUNNING,
                            eligibleChunks = eligible,
                            embeddedChunks = embedded,
                            missingChunks = (eligible - embedded).coerceAtLeast(0),
                            batchesCompleted = current.batchesCompleted + 1,
                            raceDiscardedChunks = current.raceDiscardedChunks + (batch.size - written),
                            consecutiveFailures = 0,
                            lastFailureCode = null,
                        )
                    }
                    retryDelay = initialRetryDelay
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val code = safeFailureCode(failure)
                    update { current ->
                        current.copy(
                            phase = ProseEmbeddingBackfillPhase.WAITING_RETRY,
                            consecutiveFailures = current.consecutiveFailures + 1,
                            lastFailureCode = code,
                        )
                    }
                    // Deliberately omit the exception, content, and all chunk/source ids.
                    logger.warn("Prose embedding backfill retry scheduled; failureCode={}", code)
                    delay(retryDelay.toMillis())
                    retryDelay = retryDelay.multipliedBy(2).coerceAtMost(maximumRetryDelay)
                }
            }
        } finally {
            if (status.get().phase != ProseEmbeddingBackfillPhase.COMPLETE) {
                update { it.copy(phase = ProseEmbeddingBackfillPhase.STOPPED) }
            }
        }
    }

    private suspend fun refreshCoverage(phase: ProseEmbeddingBackfillPhase): ProseEmbeddingBackfillStatus {
        val generation = repository.embeddingGeneration(embeddingModel.generation)
            ?: throw IllegalStateException("Configured embedding generation is not registered")
        check(
            generation.space == embeddingModel.space &&
                generation.inputContract == embeddingModel.documentInputContract &&
                generation.corpus == "prose",
        ) {
            "Configured embedding generation is incompatible with the provider"
        }
        check(generation.status !in setOf(EmbeddingGenerationStatus.FAILED, EmbeddingGenerationStatus.RETIRED)) {
            "Configured embedding generation cannot be backfilled"
        }
        val effectivePhase = if (
            generation.status == EmbeddingGenerationStatus.ACTIVE && generation.ready
        ) {
            ProseEmbeddingBackfillPhase.COMPLETE
        } else {
            phase
        }
        return update {
            it.copy(
                phase = effectivePhase,
                eligibleChunks = generation.eligibleChunks,
                embeddedChunks = generation.embeddedChunks,
                missingChunks = generation.missingChunks,
                consecutiveFailures = 0,
                lastFailureCode = null,
            )
        }
    }

    private fun validateVectors(vectors: List<EmbeddingVector>, expectedCount: Int) {
        check(vectors.size == expectedCount) {
            "Embedding provider returned an incompatible vector count"
        }
        check(vectors.all { vector ->
            vector.model == embeddingModel.name &&
                vector.generation == embeddingModel.generation &&
                vector.revision == embeddingModel.revision &&
                vector.dimensions == embeddingModel.dimensions
        }) {
            "Embedding provider returned vectors from an incompatible embedding space"
        }
    }

    private fun safeFailureCode(failure: Exception): String = when (failure) {
        is SQLException -> "database_error"
        is io.knowledgebase.ai.AiProviderException -> "embedding_provider_error"
        is IllegalArgumentException, is IllegalStateException -> "embedding_contract_error"
        else -> "unexpected_error"
    }

    private fun update(
        transform: (ProseEmbeddingBackfillStatus) -> ProseEmbeddingBackfillStatus,
    ): ProseEmbeddingBackfillStatus = status.updateAndGet(transform)

    override fun close() {
        val activeJob = job
        if (activeJob != null) {
            runBlocking {
                withTimeoutOrNull(closeTimeout.toMillis()) {
                    activeJob.cancelAndJoin()
                }
            }
        }
        scope.cancel("Prose embedding backfill stopped")
    }

    private companion object {
        const val RECHECK_DELAY_MILLIS = 250L
    }
}

private fun Duration.coerceAtMost(maximum: Duration): Duration =
    if (this > maximum) maximum else this

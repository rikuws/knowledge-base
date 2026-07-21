package io.knowledgebase.ingestion

import io.knowledgebase.ai.AiProviderException
import io.knowledgebase.ai.EmbeddingModel
import io.knowledgebase.ai.EmbeddingSpace
import io.knowledgebase.ai.EmbeddingVector
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.storage.EmbeddingGenerationIdentity
import io.knowledgebase.storage.EmbeddingGenerationState
import io.knowledgebase.storage.EmbeddingGenerationStatus
import io.knowledgebase.storage.InMemoryKnowledgeRepository
import io.knowledgebase.storage.KnowledgeRepository
import io.knowledgebase.storage.ProseEmbeddingBackfillInput
import io.knowledgebase.storage.ProseEmbeddingWrite
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ProseEmbeddingBackfillRunnerTest {
    @Test
    fun `resumes persisted progress and activates only after complete coverage`() = runBlocking {
        val repository = FakeBackfillRepository(
            linkedMapOf("one" to "first", "two" to "second", "three" to "third"),
        ).apply { markEmbedded("one") }
        val model = RecordingEmbeddingModel()
        val runner = runner(repository, model)

        runner.start()
        val complete = awaitPhase(runner, ProseEmbeddingBackfillPhase.COMPLETE)

        assertEquals(3, complete.embeddedChunks)
        assertEquals(0, complete.missingChunks)
        assertEquals(1, complete.batchesCompleted)
        assertEquals(listOf("second", "third"), model.documentInputs.flatten())
        assertEquals(EmbeddingGenerationStatus.ACTIVE, repository.status)
        runner.close()
    }

    @Test
    fun `content races are discarded and transient provider failures retry safely`() = runBlocking {
        val repository = FakeBackfillRepository(linkedMapOf("one" to "initial"), raceFirstWrite = true)
        val model = RecordingEmbeddingModel(failuresBeforeSuccess = 1)
        val runner = runner(
            repository,
            model,
            initialRetryDelay = Duration.ofMillis(100),
        )

        runner.start()
        val waiting = awaitPhase(runner, ProseEmbeddingBackfillPhase.WAITING_RETRY)
        assertEquals("embedding_provider_error", waiting.lastFailureCode)
        val complete = awaitPhase(runner, ProseEmbeddingBackfillPhase.COMPLETE)

        assertTrue(model.attempts.get() >= 3)
        assertEquals(1, complete.raceDiscardedChunks)
        assertEquals(EmbeddingGenerationStatus.ACTIVE, repository.status)
        runner.close()
    }

    @Test
    fun `close cancels an in-flight provider call and records stopped state`() = runBlocking {
        val repository = FakeBackfillRepository(linkedMapOf("one" to "content"))
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val model = RecordingEmbeddingModel(
            onDocuments = {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        )
        val runner = runner(repository, model)

        runner.start()
        withTimeout(2_000) { entered.await() }
        runner.close()
        withTimeout(2_000) { cancelled.await() }

        assertEquals(ProseEmbeddingBackfillPhase.STOPPED, runner.snapshot().phase)
        assertEquals(EmbeddingGenerationStatus.BUILDING, repository.status)
    }

    private fun runner(
        repository: KnowledgeRepository,
        model: EmbeddingModel,
        initialRetryDelay: Duration = Duration.ofMillis(5),
    ) = ProseEmbeddingBackfillRunner(
        repository = repository,
        embeddingModel = model,
        batchSize = 64,
        initialRetryDelay = initialRetryDelay,
        maximumRetryDelay = Duration.ofMillis(100),
        closeTimeout = Duration.ofSeconds(2),
    )

    private suspend fun awaitPhase(
        runner: ProseEmbeddingBackfillRunner,
        phase: ProseEmbeddingBackfillPhase,
    ): ProseEmbeddingBackfillStatus = withTimeout(5_000) {
        while (runner.snapshot().phase != phase) delay(5)
        runner.snapshot()
    }

    private class RecordingEmbeddingModel(
        private val failuresBeforeSuccess: Int = 0,
        private val onDocuments: (suspend (List<String>) -> List<EmbeddingVector>)? = null,
    ) : EmbeddingModel {
        override val name = MODEL
        override val dimensions = 3
        override val revision = REVISION
        override val generation = GENERATION
        override val documentInputContract = DOCUMENT_CONTRACT
        override val queryInputContract = "granite-retrieval-query-v1"
        val attempts = AtomicInteger()
        val documentInputs = mutableListOf<List<String>>()

        override suspend fun embed(inputs: List<String>): List<EmbeddingVector> =
            error("Backfill must use the document embedding contract")

        override suspend fun embedDocuments(inputs: List<String>): List<EmbeddingVector> {
            val attempt = attempts.incrementAndGet()
            if (attempt <= failuresBeforeSuccess) throw AiProviderException("synthetic provider failure")
            documentInputs += inputs
            onDocuments?.let { return it(inputs) }
            return inputs.map {
                EmbeddingVector(listOf(1.0f, 0.0f, 0.0f), name, generation, revision)
            }
        }
    }

    private class FakeBackfillRepository(
        private val inputs: LinkedHashMap<String, String>,
        private val raceFirstWrite: Boolean = false,
    ) : KnowledgeRepository by InMemoryKnowledgeRepository() {
        private val embeddings = linkedMapOf<String, Pair<String, List<Float>>>()
        private val raced = AtomicBoolean(false)
        @Volatile
        var status: EmbeddingGenerationStatus = EmbeddingGenerationStatus.BUILDING
            private set

        @Synchronized
        fun markEmbedded(id: String) {
            val text = inputs.getValue(id)
            embeddings[id] = ConnectorDigests.sha256(text) to listOf(1.0f, 0.0f, 0.0f)
        }

        override suspend fun embeddingGenerationIdentity(id: String): EmbeddingGenerationIdentity? =
            generationIdentity().takeIf { id == GENERATION }

        override suspend fun embeddingGeneration(id: String): EmbeddingGenerationState? {
            if (id != GENERATION) return null
            val missing = inputs.count { (chunkId, text) ->
                embeddings[chunkId]?.first != ConnectorDigests.sha256(text)
            }.toLong()
            return EmbeddingGenerationState(
                space = EmbeddingSpace(GENERATION, MODEL, REVISION, 3),
                inputContract = DOCUMENT_CONTRACT,
                corpus = "prose",
                provider = "test",
                storageProjection = "prose_chunk_embeddings",
                status = status,
                eligibleChunks = inputs.size.toLong(),
                embeddedChunks = inputs.size - missing,
                missingChunks = missing,
                ready = missing == 0L,
            )
        }

        override suspend fun proseEmbeddingBackfillBatch(
            generation: String,
            limit: Int,
        ): List<ProseEmbeddingBackfillInput> {
            check(generation == GENERATION)
            return inputs.entries.asSequence()
                .filter { (id, text) -> embeddings[id]?.first != ConnectorDigests.sha256(text) }
                .take(limit)
                .map { (id, text) -> ProseEmbeddingBackfillInput(id, text, ConnectorDigests.sha256(text)) }
                .toList()
        }

        override suspend fun upsertProseEmbeddingGeneration(
            generation: String,
            writes: List<ProseEmbeddingWrite>,
        ): Int {
            check(generation == GENERATION)
            if (raceFirstWrite && raced.compareAndSet(false, true)) {
                val racedId = writes.first().chunkId
                inputs[racedId] = inputs.getValue(racedId) + " updated"
            }
            var written = 0
            writes.forEach { write ->
                val current = inputs[write.chunkId] ?: return@forEach
                if (ConnectorDigests.sha256(current) == write.inputHash) {
                    embeddings[write.chunkId] = write.inputHash to write.embedding
                    written += 1
                }
            }
            return written
        }

        override suspend fun tryActivateEmbeddingGeneration(id: String): Boolean {
            if (id != GENERATION) return false
            val complete = inputs.all { (chunkId, text) ->
                embeddings[chunkId]?.first == ConnectorDigests.sha256(text)
            }
            if (complete) status = EmbeddingGenerationStatus.ACTIVE
            return complete
        }

        private fun generationIdentity() = EmbeddingGenerationIdentity(
            space = EmbeddingSpace(GENERATION, MODEL, REVISION, 3),
            inputContract = DOCUMENT_CONTRACT,
            corpus = "prose",
            provider = "test",
            storageProjection = "prose_chunk_embeddings",
            status = status,
        )
    }

    private companion object {
        const val MODEL = "ibm-granite/granite-embedding-311m-multilingual-r2"
        const val REVISION = "44399559930365213510b1ee2eb15ded83374f0e"
        const val GENERATION = "$MODEL@$REVISION:prose:3"
        const val DOCUMENT_CONTRACT = "granite-retrieval-document-v1"
    }
}

package io.knowledgebase.ingestion

import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.DelegatedIndexReceipt
import io.knowledgebase.connectors.DocumentTombstone
import io.knowledgebase.connectors.NormalizedDocument
import io.knowledgebase.connectors.NormalizedDocumentKind
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.SourceDescriptor
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class IngestionCoordinatorTest {
    @Test
    fun `persists a checkpoint only after its batch commits`() = runBlocking {
        val source = SourceDescriptor("source-1", "fake", "Fake")
        val next = ConnectorCheckpoint(cursor = "next")
        val connector = FakeConnector(source, next)
        val checkpoints = InMemoryCheckpointStore()
        var shouldFail = true
        val coordinator = DefaultIngestionCoordinator(
            checkpointStore = checkpoints,
            sink = ConnectorBatchSink {
                if (shouldFail) error("storage unavailable")
                IngestionCommitSummary()
            },
        )

        assertFailsWith<IllegalStateException> { coordinator.synchronize(connector) }
        assertNull(checkpoints.get(source.id))

        shouldFail = false
        val report = coordinator.synchronize(connector)
        assertEquals("next", checkpoints.get(source.id)?.cursor)
        assertEquals(listOf("source-1"), report.sources.map { it.sourceId })
    }

    @Test
    fun `reports normalized commits and delegated index receipts without conflating them`() = runBlocking {
        val source = SourceDescriptor("source-metrics", "fake", "Metrics")
        val documents = (1..2).map { index ->
            NormalizedDocument(
                id = "document-$index",
                sourceId = source.id,
                externalId = "file-$index.md",
                title = "File $index",
                content = "Changed content $index",
                kind = NormalizedDocumentKind.MARKDOWN,
                contentHash = index.toString().repeat(64),
            )
        }
        val receipt = DelegatedIndexReceipt(
            indexer = "test-indexer",
            cursor = "delegated-next",
            contentFingerprint = "delegated-fingerprint",
            discoveredDocumentCount = 5,
            indexedDocumentCount = 4,
            indexedChunkCount = 10,
            tombstoneCount = 2,
            durationMillis = 25,
            warnings = listOf("delegated warning"),
        )
        val batch = ConnectorBatch(
            source = source,
            documents = documents,
            tombstones = listOf(
                DocumentTombstone("deleted-document", source.id, "deleted.md", "2026-07-18T00:00:00Z"),
            ),
            checkpoint = ConnectorCheckpoint(
                cursor = "next",
                documentHashes = mapOf(
                    "document-1" to "1".repeat(64),
                    "document-2" to "2".repeat(64),
                    "unchanged-document" to "3".repeat(64),
                ),
            ),
            fullSnapshot = true,
            delegatedIndexReceipts = listOf(receipt),
            warnings = listOf("connector warning"),
        )
        val connector = object : SourceConnector {
            override val connectorType: String = "fake"
            override suspend fun discoverSources(): List<SourceDescriptor> = listOf(source)
            override suspend fun ingest(
                source: SourceDescriptor,
                checkpoint: ConnectorCheckpoint,
            ): ConnectorBatch = batch
        }
        val report = DefaultIngestionCoordinator(
            checkpointStore = InMemoryCheckpointStore(),
            sink = ConnectorBatchSink { IngestionCommitSummary(2, 3) },
        ).synchronize(connector).sources.single()

        assertEquals(8, report.discoveredDocumentCount)
        assertEquals(2, report.changedDocumentCount)
        assertEquals(6, report.indexedDocumentCount)
        assertEquals(13, report.indexedChunkCount)
        assertEquals(3, report.tombstoneCount)
        assertEquals(1, report.delegatedReceiptCount)
        assertEquals(listOf("connector warning", "delegated warning"), report.warnings)
    }

    private class FakeConnector(
        private val source: SourceDescriptor,
        private val next: ConnectorCheckpoint,
    ) : SourceConnector {
        override val connectorType: String = "fake"

        override suspend fun discoverSources(): List<SourceDescriptor> = listOf(source)

        override suspend fun ingest(source: SourceDescriptor, checkpoint: ConnectorCheckpoint): ConnectorBatch =
            ConnectorBatch(source, emptyList(), emptyList(), next, fullSnapshot = false)
    }

    private class InMemoryCheckpointStore : ConnectorCheckpointStore {
        private val values = mutableMapOf<String, ConnectorCheckpoint>()

        override suspend fun get(sourceId: String): ConnectorCheckpoint? = values[sourceId]

        override suspend fun put(sourceId: String, checkpoint: ConnectorCheckpoint) {
            values[sourceId] = checkpoint
        }
    }
}

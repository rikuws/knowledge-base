package io.knowledgebase.ingestion

import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.SourceConnector

interface ConnectorCheckpointStore {
    suspend fun get(sourceId: String): ConnectorCheckpoint?

    suspend fun put(sourceId: String, checkpoint: ConnectorCheckpoint)
}

fun interface ConnectorBatchSink {
    /** Must publish the normalized source, documents, and tombstones atomically. */
    suspend fun commit(batch: ConnectorBatch): IngestionCommitSummary
}

data class IngestionCommitSummary(
    val indexedDocumentCount: Int = 0,
    val indexedChunkCount: Int = 0,
) {
    init {
        require(indexedDocumentCount >= 0 && indexedChunkCount >= 0) {
            "Ingestion commit counts must not be negative"
        }
    }
}

interface IngestionCoordinator {
    suspend fun synchronize(
        connector: SourceConnector,
        sourceIds: Set<String>? = null,
    ): IngestionReport
}

data class SourceIngestionReport(
    val sourceId: String,
    val discoveredDocumentCount: Int,
    val changedDocumentCount: Int,
    val indexedDocumentCount: Int,
    val indexedChunkCount: Int,
    val tombstoneCount: Int,
    val delegatedReceiptCount: Int,
    val warnings: List<String>,
)

data class IngestionReport(
    val connectorType: String,
    val sources: List<SourceIngestionReport>,
)

class DefaultIngestionCoordinator(
    private val checkpointStore: ConnectorCheckpointStore,
    private val sink: ConnectorBatchSink,
) : IngestionCoordinator {
    override suspend fun synchronize(
        connector: SourceConnector,
        sourceIds: Set<String>?,
    ): IngestionReport {
        val discovered = connector.discoverSources()
        val duplicateIds = discovered.groupBy { it.id }.filterValues { it.size > 1 }.keys
        require(duplicateIds.isEmpty()) {
            "Connector ${connector.connectorType} returned duplicate source ids: ${duplicateIds.sorted().joinToString()}"
        }

        val selected = discovered.filter { sourceIds == null || it.id in sourceIds }.sortedBy { it.id }
        if (sourceIds != null) {
            val missing = sourceIds - selected.mapTo(mutableSetOf()) { it.id }
            require(missing.isEmpty()) { "Unknown source ids: ${missing.sorted().joinToString()}" }
        }

        val reports = selected.map { source ->
            val previous = checkpointStore.get(source.id) ?: ConnectorCheckpoint()
            val batch = connector.ingest(source, previous)
            require(batch.source.id == source.id) {
                "Connector ${connector.connectorType} returned a batch for ${batch.source.id} while ingesting ${source.id}"
            }
            val committed = sink.commit(batch)
            // Advancing the cursor after commit makes retries safe.
            checkpointStore.put(source.id, batch.checkpoint)
            val delegatedDiscovered = batch.delegatedIndexReceipts.sumOf { it.discoveredDocumentCount }
            val delegatedIndexedDocuments = batch.delegatedIndexReceipts.sumOf { it.indexedDocumentCount }
            val delegatedIndexedChunks = batch.delegatedIndexReceipts.sumOf { it.indexedChunkCount }
            val delegatedTombstones = batch.delegatedIndexReceipts.sumOf { it.tombstoneCount }
            val normalizedDiscovered = batch.checkpoint.documentHashes.size
                .takeIf { it > 0 }
                ?: batch.documents.size
            SourceIngestionReport(
                sourceId = source.id,
                discoveredDocumentCount = normalizedDiscovered + delegatedDiscovered,
                changedDocumentCount = batch.documents.size,
                indexedDocumentCount = committed.indexedDocumentCount + delegatedIndexedDocuments,
                indexedChunkCount = committed.indexedChunkCount + delegatedIndexedChunks,
                tombstoneCount = batch.tombstones.size + delegatedTombstones,
                delegatedReceiptCount = batch.delegatedIndexReceipts.size,
                warnings = batch.warnings + batch.delegatedIndexReceipts.flatMap { it.warnings },
            )
        }
        return IngestionReport(connector.connectorType, reports)
    }
}

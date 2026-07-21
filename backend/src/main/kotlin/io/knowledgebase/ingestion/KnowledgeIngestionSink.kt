package io.knowledgebase.ingestion

import io.knowledgebase.ai.EmbeddingModel
import io.knowledgebase.chunking.ChunkingOptions
import io.knowledgebase.chunking.DocumentChunker
import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.connectors.toKnowledgeDocument
import io.knowledgebase.ingestion.ConnectorBatchSink
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SourceStatus
import io.knowledgebase.model.SourceType
import io.knowledgebase.model.isSemanticIndexable
import io.knowledgebase.model.validateEvidenceProjectionAnchors
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.systemMaintenancePrincipal
import io.knowledgebase.storage.KnowledgeRepository
import java.time.Instant

class KnowledgeIngestionSink(
    private val repository: KnowledgeRepository,
    private val chunker: DocumentChunker,
    private val embeddingModel: EmbeddingModel,
    private val chunkingOptions: ChunkingOptions = ChunkingOptions(),
    private val defaultSourcePolicy: (String) -> AccessPolicy = { AccessPolicy.denyAll() },
) : ConnectorBatchSink {
    private val maintenancePrincipal = systemMaintenancePrincipal("ingestion")

    override suspend fun commit(batch: ConnectorBatch): IngestionCommitSummary {
        val existing = repository.getSource(batch.source.id, maintenancePrincipal)
        val now = Instant.now()
        val source = (existing ?: KnowledgeSource(
            id = batch.source.id,
            name = batch.source.displayName,
            type = batch.source.connectorType.toSourceType(),
            baseUrl = batch.source.location,
            projectIds = batch.source.projectIds,
            accessPolicy = defaultSourcePolicy(batch.source.id),
            metadata = batch.source.metadata,
            createdAt = now,
            updatedAt = now,
        )).copy(
            name = batch.source.displayName,
            baseUrl = batch.source.location ?: existing?.baseUrl,
            projectIds = batch.source.projectIds.ifEmpty { existing?.projectIds.orEmpty() },
            status = SourceStatus.ACTIVE,
            metadata = (existing?.metadata.orEmpty() - "lastError") + batch.source.metadata,
            updatedAt = now,
            lastSyncedAt = now,
        )
        validateBatch(batch, source)
        val documents = batch.documents.map { it.toKnowledgeDocument(source) }
        val unembeddedChunks = documents.flatMap { document -> chunker.chunk(document, chunkingOptions) }
        validateEvidenceProjectionAnchors(unembeddedChunks)
        val semanticChunks = unembeddedChunks.filter { it.isSemanticIndexable() }
        val embeddings = semanticChunks
            .chunked(EMBEDDING_BATCH_SIZE)
            .flatMap { batch -> embeddingModel.embedDocuments(batch.map { it.contextualText }) }
        check(embeddings.size == semanticChunks.size) {
            "Embedding model returned ${embeddings.size} vectors for ${semanticChunks.size} semantic chunks"
        }
        val embeddingIterator = embeddings.iterator()
        val chunks = unembeddedChunks.map { chunk ->
            if (!chunk.isSemanticIndexable()) {
                return@map chunk.copy(
                    embedding = null,
                    metadata = chunk.metadata - EMBEDDING_METADATA_KEYS,
                )
            }
            val embedding = embeddingIterator.next()
            check(
                embedding.model == embeddingModel.name &&
                    embedding.generation == embeddingModel.generation &&
                    embedding.revision == embeddingModel.revision &&
                    embedding.dimensions == embeddingModel.dimensions,
            ) {
                "Embedding provider returned a vector from an incompatible embedding space"
            }
            chunk.copy(
                embedding = embedding.values,
                metadata = chunk.metadata + mapOf(
                    EMBEDDING_MODEL_METADATA to embedding.model,
                    EMBEDDING_GENERATION_METADATA to embedding.generation,
                    EMBEDDING_DIMENSIONS_METADATA to embedding.dimensions.toString(),
                    EMBEDDING_INPUT_TYPE_METADATA to "document",
                    EMBEDDING_INPUT_CONTRACT_METADATA to embeddingModel.documentInputContract,
                ) + listOfNotNull(
                    embedding.revision?.let { EMBEDDING_REVISION_METADATA to it },
                ).toMap(),
            )
        }

        // Validation, chunking, and embedding all complete before the first write. A
        // malformed connector batch therefore cannot partially update source state.
        repository.commitIngestion(
            source = source,
            documents = documents,
            chunks = chunks,
            tombstonedDocumentIds = batch.tombstones.mapTo(mutableSetOf()) { it.documentId },
            delegatedIndexReceipts = batch.delegatedIndexReceipts,
            proseEmbeddingGeneration = embeddingModel.generation,
        )
        return IngestionCommitSummary(
            indexedDocumentCount = documents.size,
            indexedChunkCount = chunks.size,
        )
    }

    private suspend fun validateBatch(batch: ConnectorBatch, source: KnowledgeSource) {
        val documentIds = batch.documents.map { it.id }
        val tombstoneIds = batch.tombstones.map { it.documentId }
        require(documentIds.distinct().size == documentIds.size) {
            "A connector batch may not contain duplicate document ids"
        }
        require(tombstoneIds.distinct().size == tombstoneIds.size) {
            "A connector batch may not contain duplicate tombstones"
        }
        require(documentIds.toSet().intersect(tombstoneIds.toSet()).isEmpty()) {
            "A connector batch may not update and tombstone the same document"
        }

        batch.documents.forEach { document ->
            require(document.sourceId == source.id) {
                "Normalized document source does not match the connector batch source"
            }
            require(document.id == ConnectorDigests.stableDocumentId(source.id, document.externalId)) {
                "Normalized document id does not match its source and external id"
            }
            val existingDocument = repository.getDocument(document.id, maintenancePrincipal)
            require(existingDocument == null || existingDocument.sourceId == source.id) {
                "A connector batch cannot replace a document owned by another source"
            }
        }
        batch.tombstones.forEach { tombstone ->
            require(tombstone.sourceId == source.id) {
                "Document tombstone source does not match the connector batch source"
            }
            require(
                tombstone.documentId == ConnectorDigests.stableDocumentId(source.id, tombstone.externalId),
            ) {
                "Document tombstone id does not match its source and external id"
            }
            val existingDocument = repository.getDocument(tombstone.documentId, maintenancePrincipal)
            require(existingDocument == null || existingDocument.sourceId == source.id) {
                "A connector batch cannot tombstone a document owned by another source"
            }
        }
    }

    private fun String.toSourceType(): SourceType = when (lowercase()) {
        "repository", "local-repository" -> SourceType.REPOSITORY
        "slack" -> SourceType.SLACK
        "confluence" -> SourceType.CONFLUENCE
        "jira" -> SourceType.JIRA
        else -> throw IllegalArgumentException("Unsupported connector type")
    }

    private companion object {
        const val EMBEDDING_BATCH_SIZE = 64
        const val EMBEDDING_MODEL_METADATA = "embeddingModel"
        const val EMBEDDING_REVISION_METADATA = "embeddingRevision"
        const val EMBEDDING_GENERATION_METADATA = "embeddingGeneration"
        const val EMBEDDING_DIMENSIONS_METADATA = "embeddingDimensions"
        const val EMBEDDING_INPUT_TYPE_METADATA = "embeddingInputType"
        const val EMBEDDING_INPUT_CONTRACT_METADATA = "embeddingInputContract"
        val EMBEDDING_METADATA_KEYS = setOf(
            EMBEDDING_MODEL_METADATA,
            EMBEDDING_REVISION_METADATA,
            EMBEDDING_GENERATION_METADATA,
            EMBEDDING_DIMENSIONS_METADATA,
            EMBEDDING_INPUT_TYPE_METADATA,
            EMBEDDING_INPUT_CONTRACT_METADATA,
        )
    }
}

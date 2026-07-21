package io.knowledgebase.ingestion

import io.knowledgebase.ai.HashEmbeddingModel
import io.knowledgebase.chunking.ContextualDocumentChunker
import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.connectors.DocumentTombstone
import io.knowledgebase.connectors.NormalizedDocument
import io.knowledgebase.connectors.NormalizedDocumentKind
import io.knowledgebase.connectors.SourceDescriptor
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.security.systemMaintenancePrincipal
import io.knowledgebase.storage.InMemoryKnowledgeRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class KnowledgeIngestionSinkSecurityTest {
    private val maintenance = systemMaintenancePrincipal("ingestion-test")

    @Test
    fun `document from another source is rejected before source or evidence changes`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        val sink = sink(repository)
        val sourceA = source("source-a", "Source A")
        val sourceB = source("source-b", "Source B")
        sink.commit(batch(sourceA, listOf(document(sourceA.id, "a.md", "Original A"))))
        sink.commit(batch(sourceB, listOf(document(sourceB.id, "b.md", "Original B"))))

        val crossSource = document(sourceB.id, "replacement.md", "Stolen by A")
        val malicious = batch(
            sourceA.copy(displayName = "Mutated source A"),
            documents = listOf(crossSource),
        )

        assertFailsWith<IllegalArgumentException> { sink.commit(malicious) }
        assertEquals("Source A", repository.getSource(sourceA.id, maintenance)?.name)
        assertEquals("Original A", repository.getDocument(documentId(sourceA.id, "a.md"), maintenance)?.content)
        assertEquals("Original B", repository.getDocument(documentId(sourceB.id, "b.md"), maintenance)?.content)

        repository.tombstoneDocuments(sourceA.id, setOf(documentId(sourceB.id, "b.md")))
        assertEquals("Original B", repository.getDocument(documentId(sourceB.id, "b.md"), maintenance)?.content)
    }

    @Test
    fun `cross-source tombstone makes the whole mixed batch fail before writes`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        val sink = sink(repository)
        val sourceA = source("source-a", "Source A")
        val sourceB = source("source-b", "Source B")
        sink.commit(batch(sourceA, listOf(document(sourceA.id, "a.md", "Original A"))))
        sink.commit(batch(sourceB, listOf(document(sourceB.id, "b.md", "Original B"))))

        val malicious = batch(
            sourceA.copy(displayName = "Mutated source A"),
            documents = listOf(document(sourceA.id, "a.md", "Partially updated A")),
            tombstones = listOf(
                DocumentTombstone(
                    documentId = documentId(sourceB.id, "b.md"),
                    sourceId = sourceA.id,
                    externalId = "b.md",
                    deletedAt = "2026-07-18T12:00:00Z",
                ),
            ),
        )

        assertFailsWith<IllegalArgumentException> { sink.commit(malicious) }
        assertEquals("Source A", repository.getSource(sourceA.id, maintenance)?.name)
        assertEquals("Original A", repository.getDocument(documentId(sourceA.id, "a.md"), maintenance)?.content)
        assertEquals(
            "Original B",
            assertNotNull(repository.getDocument(documentId(sourceB.id, "b.md"), maintenance)).content,
        )
    }

    @Test
    fun `sink can refresh deny by default source without granting administrator evidence read`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        val sink = KnowledgeIngestionSink(
            repository = repository,
            chunker = ContextualDocumentChunker(),
            embeddingModel = HashEmbeddingModel(),
        )
        val source = source("source-deny-default", "Deny by default")
        sink.commit(batch(source, listOf(document(source.id, "private.md", "Version one"))))
        sink.commit(batch(source, listOf(document(source.id, "private.md", "Version two"))))

        val externalAdministrator = RequestPrincipal(
            userId = "administrator",
            roleIds = setOf("knowledge-admin"),
        )
        assertNull(repository.getSource(source.id, externalAdministrator))
        assertNull(repository.getDocument(documentId(source.id, "private.md"), externalAdministrator))
        assertEquals(
            "Version two",
            repository.getDocument(documentId(source.id, "private.md"), maintenance)?.content,
        )
    }

    @Test
    fun `sink records the exact document embedding space on every chunk`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        val sink = sink(repository)
        val source = source("source-generation", "Generation")
        val normalized = document(source.id, "evidence.md", "Pinned embedding evidence")

        sink.commit(batch(source, listOf(normalized)))

        val chunk = repository.neighbors(
            documentId = normalized.id,
            ordinal = 0,
            radius = 0,
            principal = maintenance,
        ).single().chunk
        assertEquals("knowledge-hash-v1-3072", chunk.metadata["embeddingModel"])
        assertEquals(
            "knowledge-hash-v1-3072@builtin-v1:prose:3072",
            chunk.metadata["embeddingGeneration"],
        )
        assertEquals("3072", chunk.metadata["embeddingDimensions"])
        assertEquals("document", chunk.metadata["embeddingInputType"])
        assertEquals("knowledge-hash-document-v1", chunk.metadata["embeddingInputContract"])
    }

    private fun sink(repository: InMemoryKnowledgeRepository) = KnowledgeIngestionSink(
        repository = repository,
        chunker = ContextualDocumentChunker(),
        embeddingModel = HashEmbeddingModel(),
        defaultSourcePolicy = { AccessPolicy.public() },
    )

    private fun source(id: String, name: String) = SourceDescriptor(
        id = id,
        connectorType = "repository",
        displayName = name,
    )

    private fun document(sourceId: String, externalId: String, content: String) = NormalizedDocument(
        id = documentId(sourceId, externalId),
        sourceId = sourceId,
        externalId = externalId,
        title = externalId,
        content = content,
        kind = NormalizedDocumentKind.MARKDOWN,
        contentHash = ConnectorDigests.sha256(content),
    )

    private fun documentId(sourceId: String, externalId: String) =
        ConnectorDigests.stableDocumentId(sourceId, externalId)

    private fun batch(
        source: SourceDescriptor,
        documents: List<NormalizedDocument>,
        tombstones: List<DocumentTombstone> = emptyList(),
    ) = ConnectorBatch(
        source = source,
        documents = documents,
        tombstones = tombstones,
        checkpoint = ConnectorCheckpoint(),
        fullSnapshot = false,
    )
}

package io.knowledgebase.storage

import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SearchFilters
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.RequestPrincipal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class BoundedRetrievalContractTest {
    @Test
    fun `retrieval queries are bounded filtered and preserve hydration order`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        repository.upsertProject(KnowledgeProject("project", "project", "Project"))
        repository.upsertSource(
            KnowledgeSource(
                id = "source",
                name = "Source",
                type = SourceType.REPOSITORY,
                projectIds = setOf("project"),
            ),
        )
        val first = document("first", "Kotlin", "Alpha rollback guidance", setOf("ops", "Critical"))
        val second = document("second", "kotlin", "Beta rollback guidance", setOf("platform"))
        val third = document("third", "python", "Unrelated material", setOf("ops"))
        val chunks = listOf(
            chunk("chunk-first", first, listOf(1.0f, 0.0f)),
            chunk("chunk-second", second, listOf(0.8f, 0.2f)),
            chunk("chunk-third", third, listOf(0.0f, 1.0f)),
        )
        repository.upsertDocuments(listOf(first, second, third), chunks)

        val filters = SearchFilters(
            projectIds = setOf("project"),
            languages = setOf("KOTLIN"),
            tags = setOf("OPS"),
        )
        val principal = RequestPrincipal.Anonymous
        assertEquals(
            listOf("chunk-first"),
            repository.lexicalEvidence("rollback", filters, 1, principal).map { it.evidence.chunk.id },
        )
        assertEquals(
            listOf("chunk-first"),
            repository.semanticEvidence(listOf(1.0f, 0.0f), filters, 1, principal)
                .map { it.evidence.chunk.id },
        )
        assertEquals(
            listOf("chunk-second", "chunk-first"),
            repository.evidenceByChunkIds(
                listOf("chunk-second", "missing", "chunk-first", "chunk-second"),
                SearchFilters(documentIds = setOf(first.id, second.id)),
                principal,
            ).map { it.chunk.id },
        )
        assertTrue(
            repository.evidenceByChunkIds(
                listOf("chunk-first"),
                SearchFilters(documentIds = setOf(second.id)),
                principal,
            ).isEmpty(),
        )
        assertFailsWith<IllegalArgumentException> {
            repository.lexicalEvidence("rollback", SearchFilters(), 1_001, principal)
        }
        assertFailsWith<IllegalArgumentException> {
            repository.evidenceByChunkIds(List(1_001) { "chunk-$it" }, SearchFilters(), principal)
        }
    }

    private fun document(
        id: String,
        language: String,
        content: String,
        tags: Set<String>,
    ) = KnowledgeDocument(
        id = id,
        sourceId = "source",
        externalId = "$id.md",
        projectIds = setOf("project"),
        title = id,
        content = content,
        language = language,
        metadata = mapOf("tags" to tags.joinToString(";")),
        contentHash = id,
    )

    private fun chunk(id: String, document: KnowledgeDocument, embedding: List<Float>) = KnowledgeChunk(
        id = id,
        documentId = document.id,
        sourceId = document.sourceId,
        projectIds = document.projectIds,
        ordinal = 0,
        content = document.content,
        contextualText = "${document.title}\n\n${document.content}",
        charStart = 0,
        charEnd = document.content.length,
        tokenCount = 4,
        embedding = embedding,
    )
}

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
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class KnowledgeRepositoryProjectScopeTest {
    @Test
    fun `document project narrowing is not widened by source membership`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        repository.upsertProject(KnowledgeProject("project-one", "project-one", "Project one"))
        repository.upsertProject(KnowledgeProject("project-two", "project-two", "Project two"))
        repository.upsertSource(
            KnowledgeSource(
                id = "source-one",
                name = "Repository",
                type = SourceType.REPOSITORY,
                projectIds = setOf("project-one", "project-two"),
            ),
        )
        val document = KnowledgeDocument(
            id = "document-one",
            sourceId = "source-one",
            externalId = "README.md",
            projectIds = setOf("project-one"),
            title = "Readme",
            content = "Project one deployment guidance.",
            contentHash = "a".repeat(64),
        )
        val chunk = KnowledgeChunk(
            id = "chunk-one",
            documentId = document.id,
            sourceId = document.sourceId,
            projectIds = document.projectIds,
            ordinal = 0,
            content = document.content,
            contextualText = "Document: Readme\n\n${document.content}",
            charStart = 0,
            charEnd = document.content.length,
            tokenCount = 4,
        )
        repository.upsertDocuments(listOf(document), listOf(chunk))

        assertEquals(
            listOf("chunk-one"),
            repository.evidenceByChunkIds(
                listOf(chunk.id),
                SearchFilters(projectIds = setOf("project-one")),
                RequestPrincipal.Anonymous,
            ).map { it.chunk.id },
        )
        assertTrue(
            repository.evidenceByChunkIds(
                listOf(chunk.id),
                SearchFilters(projectIds = setOf("project-two")),
                RequestPrincipal.Anonymous,
            ).isEmpty(),
        )
        assertEquals(
            listOf("chunk-one"),
            repository.evidenceByChunkIds(
                listOf(chunk.id),
                SearchFilters(documentIds = setOf(document.id)),
                RequestPrincipal.Anonymous,
            ).map { it.chunk.id },
        )
        assertTrue(
            repository.evidenceByChunkIds(
                listOf(chunk.id),
                SearchFilters(documentIds = setOf("another-document")),
                RequestPrincipal.Anonymous,
            ).isEmpty(),
        )
        assertEquals(
            listOf(document.id),
            repository.listDocuments(
                DocumentQuery(scope = KnowledgeScope(ScopeType.DOCUMENT, document.id)),
                RequestPrincipal.Anonymous,
            ).map { it.id },
        )
        assertEquals(
            1,
            repository.countDocuments(
                DocumentQuery(scope = KnowledgeScope(ScopeType.PROJECT, "project-one")),
                RequestPrincipal.Anonymous,
            ),
        )
        assertEquals(
            0,
            repository.countDocuments(
                DocumentQuery(scope = KnowledgeScope(ScopeType.PROJECT, "project-two")),
                RequestPrincipal.Anonymous,
            ),
        )
    }
}

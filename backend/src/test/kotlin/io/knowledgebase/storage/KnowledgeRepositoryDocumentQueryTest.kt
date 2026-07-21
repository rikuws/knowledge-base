package io.knowledgebase.storage

import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.RequestPrincipal
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class KnowledgeRepositoryDocumentQueryTest {
    @Test
    fun `filtered count ignores pagination while listing honors offset`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        val projectId = "document-query-project"
        val sourceId = "document-query-source"
        repository.upsertProject(KnowledgeProject(projectId, projectId, "Document query project"))
        repository.upsertSource(
            KnowledgeSource(
                id = sourceId,
                name = "Document query source",
                type = SourceType.REPOSITORY,
                projectIds = setOf(projectId),
            ),
        )
        repository.upsertSource(
            KnowledgeSource(
                id = "other-source",
                name = "Other source",
                type = SourceType.REPOSITORY,
            ),
        )
        repository.upsertDocuments(
            listOf(
                document(
                    id = "newer-markdown",
                    sourceId = sourceId,
                    projectIds = setOf(projectId),
                    kind = DocumentKind.MARKDOWN,
                    modifiedAt = "2026-07-19T10:00:00Z",
                ),
                document(
                    id = "older-markdown",
                    sourceId = sourceId,
                    projectIds = setOf(projectId),
                    kind = DocumentKind.MARKDOWN,
                    modifiedAt = "2026-07-19T09:00:00Z",
                ),
                document(
                    id = "matching-code",
                    sourceId = sourceId,
                    projectIds = setOf(projectId),
                    kind = DocumentKind.CODE,
                    modifiedAt = "2026-07-19T08:00:00Z",
                ),
                document(
                    id = "other-source-markdown",
                    sourceId = "other-source",
                    projectIds = emptySet(),
                    kind = DocumentKind.MARKDOWN,
                    modifiedAt = "2026-07-19T07:00:00Z",
                ),
            ),
            emptyList(),
        )
        val query = DocumentQuery(
            text = "deployment needle",
            kind = DocumentKind.MARKDOWN,
            scope = KnowledgeScope(ScopeType.SOURCE, sourceId),
            limit = 1,
            offset = 1,
        )

        assertEquals(2, repository.countDocuments(query, RequestPrincipal.Anonymous))
        assertEquals(
            listOf("older-markdown"),
            repository.listDocuments(query, RequestPrincipal.Anonymous).map { it.id },
        )
        assertEquals(
            2,
            repository.countDocuments(
                query.copy(scope = KnowledgeScope(ScopeType.PROJECT, projectId)),
                RequestPrincipal.Anonymous,
            ),
        )
        assertEquals(
            1,
            repository.countDocuments(
                query.copy(scope = KnowledgeScope(ScopeType.DOCUMENT, "newer-markdown")),
                RequestPrincipal.Anonymous,
            ),
        )
    }

    @Test
    fun `unicode matching stable ties and tombstones retain repository semantics`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        val sourceId = "unicode-order-source"
        val indexedAt = Instant.parse("2026-07-20T10:00:00Z")
        repository.upsertSource(
            KnowledgeSource(
                id = sourceId,
                name = "Unicode ordering",
                type = SourceType.REPOSITORY,
            ),
        )
        repository.upsertDocuments(
            listOf("document-b", "document-a").map { id ->
                KnowledgeDocument(
                    id = id,
                    sourceId = sourceId,
                    externalId = "$id.md",
                    title = "FILE guide",
                    content = "Stable ordering evidence",
                    indexedAt = indexedAt,
                    contentHash = "hash-$id",
                )
            },
            emptyList(),
        )
        val query = DocumentQuery(text = "f\u0131le")

        assertEquals(2, repository.countDocuments(query, RequestPrincipal.Anonymous))
        assertEquals(
            listOf("document-a", "document-b"),
            repository.listDocuments(query, RequestPrincipal.Anonymous).map { it.id },
        )

        repository.tombstoneDocuments(sourceId, setOf("document-a"))

        assertEquals(1, repository.countDocuments(query, RequestPrincipal.Anonymous))
        assertEquals(
            listOf("document-b"),
            repository.listDocuments(query, RequestPrincipal.Anonymous).map { it.id },
        )
    }

    private fun document(
        id: String,
        sourceId: String,
        projectIds: Set<String>,
        kind: DocumentKind,
        modifiedAt: String,
    ) = KnowledgeDocument(
        id = id,
        sourceId = sourceId,
        externalId = "$id.md",
        projectIds = projectIds,
        title = id,
        content = "Deployment needle guidance for $id.",
        kind = kind,
        sourceModifiedAt = Instant.parse(modifiedAt),
        contentHash = "hash-$id",
    )
}

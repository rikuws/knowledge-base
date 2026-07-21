package io.knowledgebase.api

import io.knowledgebase.ForbiddenException
import io.knowledgebase.KnowledgeRuntime
import io.knowledgebase.ai.HashEmbeddingModel
import io.knowledgebase.config.AiSettings
import io.knowledgebase.config.AppSettings
import io.knowledgebase.config.StorageMode
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.storage.DocumentQuery
import io.knowledgebase.storage.KnowledgeRepository
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class ApiHardeningTest {
    @Test
    fun `knowledge scope view rejects unknown and mismatched scopes`() {
        assertEquals("workspace", KnowledgeScopeView().type)
        assertEquals("project-1", KnowledgeScopeView("project", "project-1").id)

        listOf(
            { KnowledgeScopeView(type = "unknown") },
            { KnowledgeScopeView(type = "") },
            { KnowledgeScopeView(type = "workspace", id = "project-1") },
            { KnowledgeScopeView(type = "project") },
            { KnowledgeScopeView(type = "source", id = " ") },
            { KnowledgeScopeView(type = "document", id = "x".repeat(257)) },
        ).forEach { invalidScope ->
            assertFailsWith<IllegalArgumentException> { invalidScope() }
        }
    }

    @Test
    fun `document listing rejects scope combinations that would broaden to workspace`() = withRuntime { runtime ->
        val facade = KnowledgeFacade(runtime)
        val principal = RequestPrincipal(userId = "reader")
        facade.listDocuments(null, null, null, null, 100, principal)
        facade.listDocuments(null, null, "workspace", null, 100, principal)
        facade.listDocuments(null, null, "project", KnowledgeRuntime.DEFAULT_PROJECT_ID, 100, principal)

        listOf(
            null to "unexpected-id",
            "workspace" to "unexpected-id",
            "project" to null,
            "project" to " ",
            "source" to "",
            "document" to "x".repeat(257),
            "unknown" to null,
            "" to null,
        ).forEach { (scopeType, scopeId) ->
            assertFailsWith<IllegalArgumentException> {
                facade.listDocuments(null, null, scopeType, scopeId, 100, principal)
            }
        }
    }

    @Test
    fun `feedback and project creation fields are bounded`() {
        assertEquals(2_000, FeedbackRequest("helpful", "n".repeat(2_000)).note?.length)
        assertFailsWith<IllegalArgumentException> {
            FeedbackRequest("helpful", "n".repeat(2_001))
        }

        assertEquals(200, CreateProjectRequest("n".repeat(200)).name.length)
        assertEquals(4_000, CreateProjectRequest("Project", "d".repeat(4_000)).description.length)
        assertFailsWith<IllegalArgumentException> { CreateProjectRequest(" ") }
        assertFailsWith<IllegalArgumentException> { CreateProjectRequest("n".repeat(201)) }
        assertFailsWith<IllegalArgumentException> {
            CreateProjectRequest("Project", "d".repeat(4_001))
        }
    }

    @Test
    fun `unsupported document kind is rejected instead of broadening the query`() = withRuntime { runtime ->
        assertFailsWith<IllegalArgumentException> {
            KnowledgeFacade(runtime).listDocuments(
                q = null,
                kind = "application",
                scopeType = null,
                scopeId = null,
                limit = 100,
                principal = RequestPrincipal(userId = "reader"),
            )
        }
    }

    @Test
    fun `document listing returns the filtered total while applying offset`() = withRuntime { runtime ->
        val source = KnowledgeSource(
            id = "source-pagination",
            name = "Pagination source",
            type = SourceType.REPOSITORY,
            accessPolicy = AccessPolicy.public(),
        )
        val documents = listOf(
            KnowledgeDocument(
                id = "document-newer",
                sourceId = source.id,
                externalId = "newer.md",
                title = "Newer",
                content = "Pagination needle one",
                kind = DocumentKind.MARKDOWN,
                sourceModifiedAt = Instant.parse("2026-07-19T10:00:00Z"),
                contentHash = "newer-content",
            ),
            KnowledgeDocument(
                id = "document-older",
                sourceId = source.id,
                externalId = "older.md",
                title = "Older",
                content = "Pagination needle two",
                kind = DocumentKind.MARKDOWN,
                sourceModifiedAt = Instant.parse("2026-07-19T09:00:00Z"),
                contentHash = "older-content",
            ),
            KnowledgeDocument(
                id = "document-code",
                sourceId = source.id,
                externalId = "Code.kt",
                title = "Code",
                content = "Pagination needle code",
                kind = DocumentKind.CODE,
                sourceModifiedAt = Instant.parse("2026-07-19T08:00:00Z"),
                contentHash = "code-content",
            ),
        )
        runtime.repository.upsertSource(source)
        runtime.repository.upsertDocuments(documents, emptyList())

        val response = KnowledgeFacade(runtime).listDocuments(
            q = "pagination needle",
            kind = "markdown",
            scopeType = "source",
            scopeId = source.id,
            limit = 1,
            principal = RequestPrincipal.Anonymous,
            offset = 1,
        )

        assertEquals(2, response.total)
        assertEquals(listOf("document-older"), response.items.map { it.id })
        assertFailsWith<IllegalArgumentException> {
            KnowledgeFacade(runtime).listDocuments(
                q = null,
                kind = null,
                scopeType = null,
                scopeId = null,
                limit = 100,
                principal = RequestPrincipal.Anonymous,
                offset = -1,
            )
        }
    }

    @Test
    fun `bootstrap and source coverage retain exact counts beyond the document page cap`() = withRuntime { runtime ->
        val source = KnowledgeSource(
            id = "source-large",
            name = "Large source",
            type = SourceType.REPOSITORY,
            projectIds = setOf(KnowledgeRuntime.DEFAULT_PROJECT_ID),
            accessPolicy = AccessPolicy.public(),
        )
        val documents = (0..500).map { ordinal ->
            KnowledgeDocument(
                id = "large-document-$ordinal",
                sourceId = source.id,
                externalId = "document-$ordinal.md",
                projectIds = source.projectIds,
                title = "Document $ordinal",
                content = "Large source document $ordinal",
                kind = DocumentKind.MARKDOWN,
                contentHash = "large-content-$ordinal",
            )
        }
        runtime.repository.upsertSource(source)
        runtime.repository.upsertDocuments(documents, emptyList())

        val repository = BootstrapCountingRepository(runtime.repository)
        val facade = KnowledgeFacade(
            runtime = runtime,
            repository = repository,
            sources = SourceService(runtime, repository = repository),
        )
        val bootstrap = facade.bootstrap(RequestPrincipal.Anonymous)

        assertEquals(501, bootstrap.stats.documentCount)
        assertEquals(500, bootstrap.documents.size)
        assertEquals(501, bootstrap.sources.single { it.id == source.id }.documentCount)
        assertEquals(1, repository.documentCountsBySourceCalls)
        assertEquals(0, repository.countDocumentsCalls)
    }

    @Test
    fun `projects with the same display name receive unique slugs`() = withRuntime { runtime ->
        val principal = RequestPrincipal(userId = "project-owner")
        val facade = KnowledgeFacade(runtime)

        val first = facade.createProject(CreateProjectRequest("Platform & Runtime"), principal)
        val second = facade.createProject(CreateProjectRequest("Platform & Runtime"), principal)
        val firstModel = assertNotNull(runtime.repository.getProject(first.id, principal))
        val secondModel = assertNotNull(runtime.repository.getProject(second.id, principal))

        assertNotEquals(firstModel.slug, secondModel.slug)
        val slugPattern = Regex("platform-runtime-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        assertTrue(firstModel.slug.matches(slugPattern))
        assertTrue(secondModel.slug.matches(slugPattern))
    }

    @Test
    fun `readable source without manage permission is forbidden from sync`() = withRuntime { runtime ->
        val source = KnowledgeSource(
            id = "source-readable",
            name = "Readable source",
            type = SourceType.REPOSITORY,
            accessPolicy = AccessPolicy.public(),
        )
        runtime.repository.upsertSource(source)

        assertFailsWith<ForbiddenException> {
            SourceService(runtime).sync(source.id, RequestPrincipal(userId = "reader"))
        }
    }

    @Test
    fun `saved answer is fully redacted when citation access is revoked`() = withRuntime { runtime ->
        val principal = RequestPrincipal(userId = "answer-owner")
        val source = KnowledgeSource(
            id = "source-sensitive",
            name = "Sensitive source",
            type = SourceType.REPOSITORY,
            accessPolicy = AccessPolicy.public(),
        )
        val document = KnowledgeDocument(
            id = "document-sensitive",
            sourceId = source.id,
            externalId = "sensitive.md",
            title = "Sensitive evidence",
            content = "Internal acquisition evidence",
            kind = DocumentKind.MARKDOWN,
            accessPolicy = AccessPolicy.public(),
            contentHash = "content-hash",
        )
        runtime.repository.upsertSource(source)
        runtime.repository.upsertDocuments(listOf(document), emptyList())
        runtime.answerStore.save(
            AnswerView(
                id = "answer-sensitive",
                question = "What is the acquisition plan?",
                answerMarkdown = "The secret acquisition answer.",
                insufficientEvidence = false,
                scope = KnowledgeScopeView("source", source.id, "Sensitive source"),
                citations = listOf(
                    CitationView(
                        id = "chunk-sensitive",
                        number = 1,
                        title = "Sensitive evidence",
                        excerpt = "Internal acquisition evidence",
                        locator = "knowledge://source-sensitive/document-sensitive",
                        documentId = document.id,
                        sourceId = source.id,
                        authority = "official",
                        freshness = FreshnessView("current", "Current"),
                    ),
                ),
                followUps = listOf("Tell me more about the acquisition"),
                createdAt = "2026-07-18T12:00:00Z",
                confidence = 0.95,
                warnings = listOf("old-warning"),
            ),
            principal,
        )
        val facade = KnowledgeFacade(runtime)
        assertEquals("The secret acquisition answer.", facade.answer("answer-sensitive", principal)?.answerMarkdown)

        runtime.repository.upsertSource(source.copy(accessPolicy = AccessPolicy.denyAll()))

        val redacted = assertNotNull(facade.answer("answer-sensitive", principal))
        assertEquals("What is the acquisition plan?", redacted.question)
        assertTrue(redacted.insufficientEvidence)
        assertTrue(redacted.citations.isEmpty())
        assertEquals(0.0, redacted.confidence)
        assertEquals(listOf("permissions_changed"), redacted.warnings)
        assertFalse(redacted.answerMarkdown.contains("secret", ignoreCase = true))
        assertFalse(redacted.toString().contains("Internal acquisition evidence"))
        assertFalse(redacted.toString().contains("Sensitive source"))
    }

    @Test
    fun `document scoped ask cannot cite evidence from another document`() = withRuntime { runtime ->
        val principal = RequestPrincipal(userId = "document-reader")
        val source = KnowledgeSource(
            id = "source-document-scope",
            name = "Scoped source",
            type = SourceType.REPOSITORY,
            projectIds = setOf(KnowledgeRuntime.DEFAULT_PROJECT_ID),
            accessPolicy = AccessPolicy.public(),
        )
        val first = KnowledgeDocument(
            id = "document-blue",
            sourceId = source.id,
            externalId = "blue.md",
            projectIds = source.projectIds,
            title = "Blue launch protocol",
            content = "The launch protocol uses the blue beacon after the readiness review.",
            kind = DocumentKind.MARKDOWN,
            accessPolicy = AccessPolicy.public(),
            contentHash = "blue-scope-content",
        )
        val second = KnowledgeDocument(
            id = "document-crimson",
            sourceId = source.id,
            externalId = "crimson.md",
            projectIds = source.projectIds,
            title = "Crimson launch protocol",
            content = "The launch protocol uses the crimson vault after the readiness review.",
            kind = DocumentKind.MARKDOWN,
            accessPolicy = AccessPolicy.public(),
            contentHash = "crimson-scope-content",
        )
        val embeddingModel = HashEmbeddingModel()
        val chunks = listOf(first, second).map { document ->
            val contextual = "Document: ${document.title}\n\n${document.content}"
            KnowledgeChunk(
                id = "chunk-${document.id}",
                documentId = document.id,
                sourceId = source.id,
                projectIds = source.projectIds,
                ordinal = 0,
                content = document.content,
                contextualText = contextual,
                charStart = 0,
                charEnd = document.content.length,
                tokenCount = 12,
                accessPolicy = AccessPolicy.public(),
                embedding = embeddingModel.embedDeterministically(contextual).values,
            )
        }
        runtime.repository.upsertSource(source)
        runtime.repository.upsertDocuments(listOf(first, second), chunks)

        val answer = KnowledgeFacade(runtime).ask(
            AskApiRequest(
                question = "Which beacon does the launch protocol use?",
                scope = KnowledgeScopeView("document", first.id, first.title),
            ),
            principal,
        )

        assertFalse(answer.insufficientEvidence)
        assertTrue(answer.citations.isNotEmpty())
        assertTrue(answer.citations.all { it.documentId == first.id })
        assertFalse(answer.answerMarkdown.contains("crimson", ignoreCase = true))
        assertEquals("document", answer.scope.type)
        assertEquals(first.id, answer.scope.id)
    }

    private fun withRuntime(block: suspend (KnowledgeRuntime) -> Unit) = runBlocking {
        val runtime = KnowledgeRuntime(testSettings())
        try {
            block(runtime)
        } finally {
            runtime.close()
        }
    }

    private class BootstrapCountingRepository(
        private val delegate: KnowledgeRepository,
    ) : KnowledgeRepository by delegate {
        var countDocumentsCalls: Int = 0
            private set
        var documentCountsBySourceCalls: Int = 0
            private set

        override suspend fun countDocuments(query: DocumentQuery, principal: RequestPrincipal): Int {
            countDocumentsCalls += 1
            return delegate.countDocuments(query, principal)
        }

        override suspend fun documentCountsBySource(principal: RequestPrincipal): Map<String, Int> {
            documentCountsBySourceCalls += 1
            return delegate.documentCountsBySource(principal)
        }
    }

    private fun testSettings() = AppSettings(
        storageMode = StorageMode.MEMORY,
        databaseUrl = null,
        databaseUser = "knowledge",
        databasePassword = "knowledge",
        requirePrincipalHeader = false,
        allowedRepositoryRoots = emptyList(),
        cocoIndexCommand = listOf("knowledge-code-indexer", "sync"),
        cocoIndexBaseUrl = null,
        ai = AiSettings(
            baseUrl = null,
            apiKey = null,
            chatModel = "unused",
        ),
    )
}

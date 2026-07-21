package io.knowledgebase.api

import io.knowledgebase.KnowledgeRuntime
import io.knowledgebase.ai.HashEmbeddingModel
import io.knowledgebase.config.AiSettings
import io.knowledgebase.config.AppSettings
import io.knowledgebase.config.StorageMode
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.storage.KnowledgeRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class AnswerPermissionRaceTest {
    @Test
    fun `ask redacts the whole answer when citation access changes before delivery`() = runBlocking {
        val runtime = KnowledgeRuntime(testSettings())
        try {
            val principal = RequestPrincipal(userId = "race-reader")
            val source = KnowledgeSource(
                id = "source-race",
                name = "Access race source",
                type = SourceType.REPOSITORY,
                projectIds = setOf(KnowledgeRuntime.DEFAULT_PROJECT_ID),
                accessPolicy = AccessPolicy.public(),
            )
            val content = "Project Falcon launches on Tuesday after the reviewed readiness check."
            val document = KnowledgeDocument(
                id = "document-race",
                sourceId = source.id,
                externalId = "falcon.md",
                projectIds = source.projectIds,
                title = "Project Falcon launch runbook",
                content = content,
                kind = DocumentKind.MARKDOWN,
                accessPolicy = AccessPolicy.public(),
                contentHash = "race-content",
            )
            val contextual = "Document: ${document.title}\n\n$content"
            val chunk = KnowledgeChunk(
                id = "chunk-race",
                documentId = document.id,
                sourceId = source.id,
                projectIds = source.projectIds,
                ordinal = 0,
                content = content,
                contextualText = contextual,
                charStart = 0,
                charEnd = content.length,
                tokenCount = 10,
                accessPolicy = AccessPolicy.public(),
                embedding = HashEmbeddingModel().embedDeterministically(contextual).values,
            )
            runtime.repository.upsertSource(source)
            runtime.repository.upsertDocuments(listOf(document), listOf(chunk))

            val projectionRepository = RevokingDocumentRepository(runtime.repository, document.id)
            val facade = KnowledgeFacade(runtime, repository = projectionRepository)
            val answer = facade.ask(
                AskApiRequest("When does Project Falcon launch?"),
                principal,
            )

            assertTrue(answer.insufficientEvidence)
            assertTrue(answer.citations.isEmpty())
            assertEquals(0.0, answer.confidence)
            assertTrue("permissions_changed_during_answer" in answer.warnings)
            assertFalse(answer.answerMarkdown.contains("Tuesday", ignoreCase = true))
            assertFalse(answer.toString().contains(content))

            val saved = assertNotNull(facade.answer(answer.id, principal))
            assertEquals(answer, saved)
        } finally {
            runtime.close()
        }
    }

    private class RevokingDocumentRepository(
        private val delegate: KnowledgeRepository,
        private val revokedDocumentId: String,
    ) : KnowledgeRepository by delegate {
        override suspend fun getDocument(id: String, principal: RequestPrincipal): KnowledgeDocument? =
            if (id == revokedDocumentId) null else delegate.getDocument(id, principal)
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
        ai = AiSettings(null, null, "unused"),
    )
}

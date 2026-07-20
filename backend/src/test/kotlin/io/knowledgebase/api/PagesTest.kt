package io.knowledgebase.api

import io.knowledgebase.KnowledgeRuntime
import io.knowledgebase.ai.HashEmbeddingModel
import io.knowledgebase.config.AiSettings
import io.knowledgebase.config.AppSettings
import io.knowledgebase.config.StorageMode
import io.knowledgebase.installKnowledgeApplication
import io.knowledgebase.model.AnswerDetail
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.storage.DocumentQuery
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class PagesTest {
    @Test
    fun `creating a page saves a grounded answer without adding retrieval evidence`() = withRuntime { runtime ->
        val principal = RequestPrincipal(userId = "page-owner")
        val fixture = seedEvidence(runtime)
        val facade = KnowledgeFacade(runtime)
        val documentsBefore = runtime.repository.countDocuments(DocumentQuery(), principal)

        val created = facade.createPage(
            CreatePageRequest(
                question = "Which beacon does the launch protocol use?",
                scope = KnowledgeScopeView("document", fixture.document.id, fixture.document.title),
                detail = AnswerDetail.DETAILED,
            ),
            principal,
        )

        assertEquals("Which beacon does the launch protocol use", created.title)
        assertFalse(created.insufficientEvidence)
        assertTrue(created.citations.isNotEmpty())
        assertTrue(created.bodyMarkdown.contains("blue beacon", ignoreCase = true))
        assertEquals(AnswerDetail.DETAILED, created.detail)
        assertEquals(documentsBefore, runtime.repository.countDocuments(DocumentQuery(), principal))

        val listed = facade.listPages(principal)
        assertEquals(1, listed.total)
        assertEquals(created.id, listed.items.single().id)
        assertEquals(created.question, listed.items.single().question)
        assertEquals(created, facade.page(created.id, principal))

        val administrator = RequestPrincipal(
            userId = "administrator",
            roleIds = setOf("knowledge-admin"),
        )
        assertTrue(facade.listPages(administrator).items.isEmpty())
        assertNull(facade.page(created.id, administrator))

        runtime.repository.upsertSource(fixture.source.copy(accessPolicy = AccessPolicy.denyAll()))
        val redacted = assertNotNull(facade.page(created.id, principal))
        assertTrue(redacted.insufficientEvidence)
        assertTrue(redacted.citations.isEmpty())
        assertEquals(0.0, redacted.confidence)
        assertEquals(listOf("permissions_changed"), redacted.warnings)
        assertFalse(redacted.bodyMarkdown.contains("blue beacon", ignoreCase = true))
        assertFalse(redacted.toString().contains(fixture.document.content))
        assertFalse(redacted.scope.label.contains(fixture.source.name))
        assertEquals("Access changed", facade.listPages(principal).items.single().scope.label)
    }

    @Test
    fun `insufficient evidence refuses page creation without a page record`() = withRuntime { runtime ->
        val principal = RequestPrincipal(userId = "page-owner")
        val facade = KnowledgeFacade(runtime)

        assertFailsWith<InsufficientPageEvidenceException> {
            facade.createPage(CreatePageRequest("How do we deploy?"), principal)
        }

        assertTrue(facade.listPages(principal).items.isEmpty())
    }

    @Test
    fun `page routes create list and read while refusing an unsupported page`() {
        val runtime = KnowledgeRuntime(testSettings())
        val principalId = "page-api-owner"
        val fixture = runBlocking { seedEvidence(runtime) }
        try {
            testApplication {
                application { installKnowledgeApplication(runtime) }

                val emptyList = client.get("/api/pages") {
                    header("X-Knowledge-Principal", principalId)
                }
                assertEquals(HttpStatusCode.OK, emptyList.status)
                assertTrue(
                    Json.parseToJsonElement(emptyList.bodyAsText()).jsonObject
                        .getValue("items").jsonArray.isEmpty(),
                )
                assertEquals(
                    HttpStatusCode.NotFound,
                    client.get("/api/pages/missing") {
                        header("X-Knowledge-Principal", principalId)
                    }.status,
                )

                listOf(
                    """{"question":""}""",
                    """{"question":"Where?","scope":{"type":"workspace","id":"unexpected"}}""",
                    """{"question":"Where?","obsoleteField":true}""",
                ).forEach { payload ->
                    val invalid = client.post("/api/pages") {
                        header(HttpHeaders.ContentType, ContentType.Application.Json)
                        header("X-Knowledge-Principal", principalId)
                        setBody(payload)
                    }
                    assertEquals(HttpStatusCode.BadRequest, invalid.status)
                }

                val oversized = client.post("/api/pages") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json)
                    header("X-Knowledge-Principal", principalId)
                    setBody("""{"question":"${"q".repeat(4_001)}"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, oversized.status)

                val createdResponse = client.post("/api/pages") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json)
                    header("X-Knowledge-Principal", principalId)
                    setBody(
                        """{
                            "question":"Which beacon does the launch protocol use?",
                    "scope":{
                        "type":"document",
                        "id":"${fixture.document.id}",
                        "label":"${fixture.document.title}"
                    },
                    "detail":"detailed"
                        }""".trimIndent(),
                    )
                }
                assertEquals(HttpStatusCode.Created, createdResponse.status)
                val created = Json.parseToJsonElement(createdResponse.bodyAsText()).jsonObject
                val pageId = created.getValue("id").jsonPrimitive.content
                assertEquals("Which beacon does the launch protocol use", created.getValue("title").jsonPrimitive.content)
                assertFalse(created.getValue("insufficientEvidence").jsonPrimitive.content.toBoolean())
                assertEquals("detailed", created.getValue("detail").jsonPrimitive.content)

                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/pages/$pageId") {
                        header("X-Knowledge-Principal", principalId)
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NotFound,
                    client.get("/api/pages/$pageId") {
                        header("X-Knowledge-Principal", "other-owner")
                        header("X-Knowledge-Roles", "knowledge-admin")
                    }.status,
                )

                val unsupported = client.post("/api/pages") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json)
                    header("X-Knowledge-Principal", principalId)
                    setBody("""{"question":"What does an unrelated absent system do?"}""")
                }
                assertEquals(HttpStatusCode.UnprocessableEntity, unsupported.status)
                val error = Json.parseToJsonElement(unsupported.bodyAsText()).jsonObject
                assertEquals("insufficient_evidence", error.getValue("error").jsonPrimitive.content)
                assertFalse(unsupported.bodyAsText().contains("unrelated absent system"))

                val afterRejection = client.get("/api/pages") {
                    header("X-Knowledge-Principal", principalId)
                }
                val items = Json.parseToJsonElement(afterRejection.bodyAsText()).jsonObject
                    .getValue("items").jsonArray
                assertEquals(1, items.size)
            }
        } finally {
            runtime.close()
        }
    }

    private fun withRuntime(block: suspend (KnowledgeRuntime) -> Unit) = runBlocking {
        val runtime = KnowledgeRuntime(testSettings())
        try {
            block(runtime)
        } finally {
            runtime.close()
        }
    }

    private suspend fun seedEvidence(runtime: KnowledgeRuntime): Fixture {
        val source = KnowledgeSource(
            id = "source-pages",
            name = "Page evidence source",
            type = SourceType.REPOSITORY,
            projectIds = setOf(KnowledgeRuntime.DEFAULT_PROJECT_ID),
            accessPolicy = AccessPolicy.public(),
        )
        val content = "The launch protocol uses the blue beacon after the reviewed readiness check."
        val document = KnowledgeDocument(
            id = "document-pages",
            sourceId = source.id,
            externalId = "launch.md",
            projectIds = source.projectIds,
            title = "Blue launch protocol",
            content = content,
            kind = DocumentKind.MARKDOWN,
            accessPolicy = AccessPolicy.public(),
            contentHash = "page-content",
        )
        val contextual = "Document: ${document.title}\n\n$content"
        val chunk = KnowledgeChunk(
            id = "chunk-pages",
            documentId = document.id,
            sourceId = source.id,
            projectIds = source.projectIds,
            ordinal = 0,
            content = content,
            contextualText = contextual,
            charStart = 0,
            charEnd = content.length,
            tokenCount = 12,
            accessPolicy = AccessPolicy.public(),
            embedding = HashEmbeddingModel().embedDeterministically(contextual).values,
        )
        runtime.repository.upsertSource(source)
        runtime.repository.upsertDocuments(listOf(document), listOf(chunk))
        return Fixture(source, document)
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

    private data class Fixture(
        val source: KnowledgeSource,
        val document: KnowledgeDocument,
    )
}

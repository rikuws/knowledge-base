package io.knowledgebase.search

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.knowledgebase.connectors.ConnectorHttpClient
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SearchFilters
import io.knowledgebase.model.SearchRequest
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.AclEffect
import io.knowledgebase.security.AclEntry
import io.knowledgebase.security.Permission
import io.knowledgebase.security.PrincipalKind
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.storage.InMemoryKnowledgeRepository
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class CocoIndexSearchChannelTest {
    @Test
    fun `forwards expanded ACL subjects and rechecks document denies after sidecar ranking`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        val project = KnowledgeProject("project", "project", "Project")
        val source = KnowledgeSource(
            id = "source",
            name = "Repository",
            type = SourceType.REPOSITORY,
            projectIds = setOf(project.id),
            accessPolicy = AccessPolicy.restricted(users = setOf("alice")),
        )
        val allowedDocument = codeDocument("allowed-document", source.id, project.id, AccessPolicy.public())
        val deniedDocument = codeDocument(
            "denied-document",
            source.id,
            project.id,
            AccessPolicy(
                entries = listOf(
                    AclEntry(AclEffect.ALLOW, PrincipalKind.EVERYONE, "*", Permission.READ),
                    AclEntry(AclEffect.DENY, PrincipalKind.GROUP, "restricted", Permission.READ),
                ),
            ),
        )
        val allowedChunk = codeChunk("allowed-chunk", allowedDocument)
        val deniedChunk = codeChunk("denied-chunk", deniedDocument)
        repository.upsertProject(project)
        repository.upsertSource(source)
        repository.upsertSource(
            KnowledgeSource(
                id = "confluence-source",
                name = "Confluence",
                type = SourceType.CONFLUENCE,
                projectIds = setOf(project.id),
            ),
        )
        repository.upsertDocuments(
            listOf(allowedDocument, deniedDocument),
            listOf(allowedChunk, deniedChunk),
        )

        val capturedBody = AtomicReference<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/search") { exchange ->
            capturedBody.set(exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
            exchange.respond(
                """
                {"hits":[
                  {"id":"denied-chunk","sourceId":"source","documentId":"denied-document","filename":"Denied.kt","language":"kotlin","content":"denied","startLine":1,"endLine":1,"score":0.99},
                  {"id":"allowed-chunk","sourceId":"source","documentId":"allowed-document","filename":"Allowed.kt","language":"kotlin","content":"allowed","startLine":1,"endLine":1,"score":0.75}
                ]}
                """.trimIndent(),
            )
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val principal = RequestPrincipal(
                userId = "alice",
                groupIds = setOf("restricted", "engineering"),
                roleIds = setOf("developer"),
                serviceId = "automation",
            )
            val result = CocoIndexSearchChannel(
                repository,
                client,
                "http://127.0.0.1:${server.address.port}",
            ).search(
                SearchRequest(
                    query = "guarded rollback",
                    filters = SearchFilters(
                        projectIds = setOf(project.id),
                        documentKinds = setOf(DocumentKind.CODE),
                        languages = setOf("KOTLIN"),
                        modifiedAfter = Instant.parse("2026-07-01T00:00:00Z"),
                    ),
                    limit = 1,
                    candidateLimit = 17,
                    includeNeighborContext = false,
                ),
                principal,
            )

            assertEquals(listOf(allowedChunk.id), result.candidates.map { it.evidence.chunk.id })
            val request = Json.parseToJsonElement(assertNotNull(capturedBody.get())).jsonObject
            assertEquals(
                listOf(
                    "*",
                    "group:engineering",
                    "group:restricted",
                    "role:developer",
                    "service:automation",
                    "user:alice",
                ),
                request.getValue("principalIds").jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals(listOf("source"), request.getValue("sourceIds").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(listOf("project"), request.getValue("projectIds").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(17, request.getValue("topK").jsonPrimitive.content.toInt())
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `does not call code sidecar when filters select only non-repository sources`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        repository.upsertSource(
            KnowledgeSource(
                id = "jira-source",
                name = "Jira",
                type = SourceType.JIRA,
            ),
        )
        val requestCount = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/search") { exchange ->
            requestCount.incrementAndGet()
            exchange.respond("""{"hits":[]}""")
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val result = CocoIndexSearchChannel(
                repository,
                client,
                "http://127.0.0.1:${server.address.port}",
            ).search(
                SearchRequest(
                    query = "incident",
                    filters = SearchFilters(sourceIds = setOf("jira-source")),
                ),
                RequestPrincipal.Anonymous,
            )

            assertEquals(emptyList(), result.candidates)
            assertEquals(0, requestCount.get())
        } finally {
            client.close()
            server.stop(0)
        }
    }

    private fun codeDocument(
        id: String,
        sourceId: String,
        projectId: String,
        accessPolicy: AccessPolicy,
    ) = KnowledgeDocument(
        id = id,
        sourceId = sourceId,
        externalId = "$id.kt",
        projectIds = setOf(projectId),
        title = "$id.kt",
        content = "fun $id() = Unit",
        kind = DocumentKind.CODE,
        language = "kotlin",
        accessPolicy = accessPolicy,
        sourceModifiedAt = Instant.parse("2026-07-18T00:00:00Z"),
        contentHash = id,
    )

    private fun codeChunk(id: String, document: KnowledgeDocument) = KnowledgeChunk(
        id = id,
        documentId = document.id,
        sourceId = document.sourceId,
        projectIds = document.projectIds,
        ordinal = 0,
        content = document.content,
        contextualText = "File: ${document.externalId}\n\n${document.content}",
        charStart = 0,
        charEnd = document.content.length,
        tokenCount = 4,
        accessPolicy = document.accessPolicy,
    )

    private fun HttpExchange.respond(body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}

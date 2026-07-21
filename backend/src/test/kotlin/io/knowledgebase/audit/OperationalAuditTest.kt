package io.knowledgebase.audit

import io.knowledgebase.api.AnswerView
import io.knowledgebase.api.CitationView
import io.knowledgebase.api.FreshnessView
import io.knowledgebase.api.KnowledgeScopeView
import io.knowledgebase.api.ItemsResponse
import io.knowledgebase.api.PageSummaryView
import io.knowledgebase.api.PageView
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class OperationalAuditTest {
    @Test
    fun `answer operation records safe counts and generated resource id without content`() = testApplication {
        val store = InMemoryAuditStore()
        application {
            install(OperationalAudit) { recorder = AuditRecorder(store) }
            install(ContentNegotiation) { json() }
            routing {
                post("/api/ask") {
                    call.respond(
                        AnswerView(
                            id = "answer-1",
                            question = "sensitive acquisition question",
                            answerMarkdown = "sensitive evidence-backed answer",
                            insufficientEvidence = false,
                            scope = KnowledgeScopeView("project", "project-1", "Secret project"),
                            citations = listOf(
                                CitationView(
                                    id = "chunk-1",
                                    number = 1,
                                    title = "Sensitive title",
                                    excerpt = "sensitive excerpt",
                                    locator = "knowledge://source/document",
                                    documentId = "document-1",
                                    sourceId = "source-1",
                                    authority = "official",
                                    freshness = FreshnessView("current", "Current"),
                                ),
                            ),
                            followUps = emptyList(),
                            createdAt = "2026-07-18T12:00:00Z",
                            confidence = 0.9,
                        ),
                    )
                }
            }
        }

        val response = client.post("/api/ask") {
            header("X-Knowledge-Principal", "alice")
            header("X-Request-ID", "request-ask-1")
        }
        assertEquals(HttpStatusCode.OK, response.status)

        val event = store.snapshot().single()
        assertEquals("user:alice", event.principalId)
        assertEquals("answer.create", event.action)
        assertEquals("answer-1", event.resourceId)
        assertEquals(AuditOutcome.SUCCESS, event.outcome)
        assertEquals("1", event.metadata["citation_count"])
        assertEquals("project", event.metadata["scope_type"])
        assertEquals("project-1", event.metadata["scope_id"])
        val persisted = event.toString()
        assertFalse(persisted.contains("acquisition"))
        assertFalse(persisted.contains("sensitive excerpt"))
    }

    @Test
    fun `hidden document miss is audited as denied and invalid request id is replaced`() = testApplication {
        val store = InMemoryAuditStore()
        application {
            install(OperationalAudit) { recorder = AuditRecorder(store) }
            routing {
                get("/api/documents/{id}") {
                    call.respond(HttpStatusCode.NotFound)
                }
            }
        }

        val response = client.get("/api/documents/restricted-document") {
            header("X-Request-ID", "unsafe request id")
        }
        assertEquals(HttpStatusCode.NotFound, response.status)

        val event = store.snapshot().single()
        assertEquals("restricted-document", event.resourceId)
        assertEquals(AuditOutcome.DENIED, event.outcome)
        assertNotEquals("unsafe request id", event.requestId)
        assertEquals(event.requestId, response.headers["X-Request-ID"])
    }

    @Test
    fun `source access updates have a dedicated content-free audit action`() = testApplication {
        val store = InMemoryAuditStore()
        application {
            install(OperationalAudit) { recorder = AuditRecorder(store) }
            routing {
                post("/api/sources/{id}/access") {
                    call.respond(HttpStatusCode.OK)
                }
            }
        }

        val response = client.post("/api/sources/source-one/access") {
            header("X-Knowledge-Principal", "source-admin")
        }
        assertEquals(HttpStatusCode.OK, response.status)

        val event = store.snapshot().single()
        assertEquals("source.access.update", event.action)
        assertEquals("source", event.resourceType)
        assertEquals("source-one", event.resourceId)
        assertEquals(AuditOutcome.SUCCESS, event.outcome)
        assertEquals(setOf("http_method", "http_status", "endpoint"), event.metadata.keys)
    }

    @Test
    fun `page creation audit records only the generated page identity`() = testApplication {
        val store = InMemoryAuditStore()
        application {
            install(OperationalAudit) { recorder = AuditRecorder(store) }
            install(ContentNegotiation) { json() }
            routing {
                post("/api/pages") {
                    call.respond(
                        HttpStatusCode.Created,
                        PageView(
                            id = "page-1",
                            title = "Sensitive title",
                            question = "Sensitive page question",
                            bodyMarkdown = "Sensitive cited page body [1]",
                            scope = KnowledgeScopeView("project", "project-1", "Sensitive project"),
                            citations = emptyList(),
                            createdAt = "2026-07-19T12:00:00Z",
                            confidence = 0.9,
                        ),
                    )
                }
            }
        }

        assertEquals(HttpStatusCode.Created, client.post("/api/pages").status)

        val event = store.snapshot().single()
        assertEquals("page.create", event.action)
        assertEquals("page", event.resourceType)
        assertEquals("page-1", event.resourceId)
        assertEquals(AuditOutcome.SUCCESS, event.outcome)
        assertEquals(setOf("http_method", "http_status", "endpoint"), event.metadata.keys)
        assertFalse(event.toString().contains("Sensitive"))
    }

    @Test
    fun `unsupported page creation is audited as a content-free failure`() = testApplication {
        val store = InMemoryAuditStore()
        application {
            install(OperationalAudit) { recorder = AuditRecorder(store) }
            routing {
                post("/api/pages") {
                    call.respond(HttpStatusCode.UnprocessableEntity)
                }
            }
        }

        assertEquals(HttpStatusCode.UnprocessableEntity, client.post("/api/pages").status)

        val event = store.snapshot().single()
        assertEquals("page.create", event.action)
        assertEquals("page", event.resourceType)
        assertEquals(AuditOutcome.FAILURE, event.outcome)
        assertEquals(setOf("http_method", "http_status", "endpoint"), event.metadata.keys)
    }

    @Test
    fun `page listing audit records only a result count`() = testApplication {
        val store = InMemoryAuditStore()
        application {
            install(OperationalAudit) { recorder = AuditRecorder(store) }
            install(ContentNegotiation) { json() }
            routing {
                get("/api/pages") {
                    call.respond(
                        ItemsResponse(
                            listOf(
                                PageSummaryView(
                                    id = "page-1",
                                    title = "Sensitive title",
                                    question = "Sensitive question",
                                    scope = KnowledgeScopeView(),
                                    createdAt = "2026-07-19T12:00:00Z",
                                ),
                            ),
                        ),
                    )
                }
            }
        }

        assertEquals(HttpStatusCode.OK, client.get("/api/pages").status)

        val event = store.snapshot().single()
        assertEquals("page.list", event.action)
        assertEquals("page", event.resourceType)
        assertEquals("1", event.metadata["result_count"])
        assertEquals(setOf("http_method", "http_status", "endpoint", "result_count"), event.metadata.keys)
        assertFalse(event.toString().contains("Sensitive"))
    }

    @Test
    fun `hidden page miss is audited as denied`() = testApplication {
        val store = InMemoryAuditStore()
        application {
            install(OperationalAudit) { recorder = AuditRecorder(store) }
            routing {
                get("/api/pages/{id}") {
                    call.respond(HttpStatusCode.NotFound)
                }
            }
        }

        assertEquals(HttpStatusCode.NotFound, client.get("/api/pages/private-page").status)

        val event = store.snapshot().single()
        assertEquals("page.read", event.action)
        assertEquals("page", event.resourceType)
        assertEquals("private-page", event.resourceId)
        assertEquals(AuditOutcome.DENIED, event.outcome)
        assertEquals(setOf("http_method", "http_status", "endpoint"), event.metadata.keys)
    }
}

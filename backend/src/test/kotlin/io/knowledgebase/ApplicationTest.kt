package io.knowledgebase

import io.knowledgebase.api.CreateRepositorySourceRequest
import io.knowledgebase.api.KnowledgeFacade
import io.knowledgebase.api.ManagedConfluenceConnectorConfig
import io.knowledgebase.api.ManagedConnectorFactory
import io.knowledgebase.api.ManagedJiraConnectorConfig
import io.knowledgebase.api.ManagedSlackConnectorConfig
import io.knowledgebase.api.SourceService
import io.knowledgebase.config.AiSettings
import io.knowledgebase.config.AppSettings
import io.knowledgebase.config.ConnectorSecuritySettings
import io.knowledgebase.config.CopilotCliSettings
import io.knowledgebase.config.StorageMode
import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.SourceDescriptor
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SourceStatus
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.AclEffect
import io.knowledgebase.security.AclEntry
import io.knowledgebase.security.Permission
import io.knowledgebase.security.PrincipalKind
import io.knowledgebase.security.RequestPrincipal
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ApplicationTest {
    @Test
    fun `API rejects malformed scopes and oversized bounded fields`() = testApplication {
        application { module() }

        listOf(
            "/api/documents?scopeType=unknown",
            "/api/documents?scopeType=project",
            "/api/documents?scopeType=project&scopeId=",
            "/api/documents?scopeType=workspace&scopeId=unexpected",
            "/api/documents?scopeId=unexpected",
        ).forEach { path ->
            assertEquals(HttpStatusCode.BadRequest, client.get(path).status)
        }
        val documents = client.get("/api/documents")
        assertEquals(HttpStatusCode.OK, documents.status)
        val documentListing = Json.parseToJsonElement(documents.bodyAsText()).jsonObject
        assertEquals(0, documentListing.getValue("total").jsonPrimitive.content.toInt())
        assertTrue(documentListing.getValue("items").jsonArray.isEmpty())
        assertEquals(HttpStatusCode.OK, client.get("/api/documents?scopeType=workspace").status)
        assertEquals(HttpStatusCode.OK, client.get("/api/documents?offset=0").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/documents?offset=-1").status)

        listOf(
            """{"question":"Where?","scope":{"type":"unknown"}}""",
            """{"question":"Where?","scope":{"type":"workspace","id":"unexpected"}}""",
            """{"question":"Where?","scope":{"type":"project"}}""",
            """{"question":"Where?","scope":{"type":"source","id":""}}""",
            """{"question":"Where?","detail":"verbose"}""",
        ).forEach { payload ->
            val response = client.post("/api/ask") {
                header(HttpHeaders.ContentType, ContentType.Application.Json)
                setBody(payload)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

        val longSearch = client.post("/api/search") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody("""{"query":"${"q".repeat(4_001)}"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, longSearch.status)

        val longFeedback = client.post("/api/answers/missing/feedback") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody("""{"rating":"helpful","note":"${"n".repeat(2_001)}"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, longFeedback.status)

        val longProject = client.post("/api/projects") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody("""{"name":"${"n".repeat(201)}"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, longProject.status)
    }

    @Test
    fun `API requests reject obsolete unknown fields`() = testApplication {
        application { module() }

        val response = client.post("/api/ask") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody(
                """{"question":"How do we deploy?","obsoleteField":true}""",
            )
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `empty workspace supports bootstrap abstaining answer persistence and feedback`() = testApplication {
        application { module() }

        val bootstrap = client.get("/api/bootstrap")
        assertEquals(HttpStatusCode.OK, bootstrap.status)
        assertTrue(bootstrap.bodyAsText().contains("\"documentCount\":0"))
        assertTrue(bootstrap.bodyAsText().contains("\"sourceManagement\":\"allowed\""))
        assertPermissionResponsePrivate(bootstrap)

        val asked = client.post("/api/ask") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody(
                """{"question":"How do we deploy?","scope":{"type":"workspace","label":"All knowledge"},"detail":"detailed"}""",
            )
        }
        assertEquals(HttpStatusCode.OK, asked.status)
        val answer = Json.parseToJsonElement(asked.bodyAsText()).jsonObject
        assertTrue(answer.getValue("insufficientEvidence").jsonPrimitive.content.toBoolean())
        assertEquals("detailed", answer.getValue("detail").jsonPrimitive.content)
        val answerId = answer.getValue("id").jsonPrimitive.content

        val persisted = client.get("/api/answers/$answerId")
        assertEquals(HttpStatusCode.OK, persisted.status)
        assertEquals(
            "detailed",
            Json.parseToJsonElement(persisted.bodyAsText()).jsonObject.getValue("detail").jsonPrimitive.content,
        )
        val feedback = client.post("/api/answers/$answerId/feedback") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody("""{"rating":"helpful"}""")
        }
        assertEquals(HttpStatusCode.OK, feedback.status)
    }

    @Test
    fun `principal header can be required`() = testApplication {
        environment {
            config = MapApplicationConfig(
                "knowledge.storage" to "memory",
                "knowledge.requirePrincipalHeader" to "true",
            )
        }
        application { module() }

        assertEquals(HttpStatusCode.OK, client.get("/health/ready").status)
        val denied = client.get("/api/bootstrap")
        assertEquals(HttpStatusCode.Unauthorized, denied.status)
        assertPermissionResponsePrivate(denied)
        val authenticated = client.get("/api/bootstrap") {
            header("X-Knowledge-Principal", "user-123")
        }
        assertEquals(HttpStatusCode.OK, authenticated.status)
        assertFalse(authenticated.bodyAsText().contains("internal_error"))
        assertTrue(authenticated.bodyAsText().contains("\"sourceManagement\":\"denied\""))
        assertPermissionResponsePrivate(authenticated)

        val orderedMemberships = client.get("/api/bootstrap") {
            header("X-Knowledge-Principal", "user-123")
            header("X-Knowledge-Groups", "engineering,platform")
            header("X-Knowledge-Roles", "reader,reviewer")
        }
        val reorderedMemberships = client.get("/api/bootstrap") {
            header("X-Knowledge-Principal", "user-123")
            header("X-Knowledge-Groups", "platform,engineering")
            header("X-Knowledge-Roles", "reviewer,reader")
        }
        val changedMemberships = client.get("/api/bootstrap") {
            header("X-Knowledge-Principal", "user-123")
            header("X-Knowledge-Groups", "engineering,security")
            header("X-Knowledge-Roles", "reader,reviewer")
        }
        suspend fun principalRevision(response: HttpResponse): String = Json.parseToJsonElement(
            response.bodyAsText(),
        ).jsonObject.getValue("runtime").jsonObject
            .getValue("principalContextRevision").jsonPrimitive.content
        val orderedRevision = principalRevision(orderedMemberships)
        assertTrue(orderedRevision.matches(Regex("[a-f0-9]{64}")))
        assertEquals(orderedRevision, principalRevision(reorderedMemberships))
        assertFalse(orderedRevision == principalRevision(changedMemberships))
        assertFalse(orderedMemberships.bodyAsText().contains("user-123"))

        val administrator = client.get("/api/bootstrap") {
            header("X-Knowledge-Principal", "admin-123")
            header("X-Knowledge-Roles", "knowledge-admin")
        }
        assertEquals(HttpStatusCode.OK, administrator.status)
        assertTrue(administrator.bodyAsText().contains("\"sourceManagement\":\"allowed\""))

        val ambiguous = client.get("/api/bootstrap") {
            header("X-Knowledge-Principal", "user-123")
            header("X-Knowledge-Service", "service-123")
        }
        assertEquals(HttpStatusCode.BadRequest, ambiguous.status)
        assertFalse(ambiguous.bodyAsText().contains("user-123"))
        assertFalse(ambiguous.bodyAsText().contains("service-123"))
        assertPermissionResponsePrivate(ambiguous)
    }

    @Test
    fun `Copilot demo accepts only the fixed local user identity over HTTP`() = testApplication {
        val runtime = KnowledgeRuntime(
            syncApiSettings().copy(copilotCli = CopilotCliSettings(enabled = true)),
        )
        application { installKnowledgeApplication(runtime, closeRuntimeOnStop = true) }

        val implicit = client.get("/api/bootstrap")
        val explicit = client.get("/api/bootstrap") {
            header("X-Knowledge-Principal", "local-user")
        }
        val selectedUser = client.get("/api/bootstrap") {
            header("X-Knowledge-Principal", "selected-user")
        }
        val selectedRole = client.get("/api/bootstrap") {
            header("X-Knowledge-Principal", "local-user")
            header("X-Knowledge-Roles", "knowledge-admin")
        }

        assertEquals(HttpStatusCode.OK, implicit.status)
        assertEquals(HttpStatusCode.OK, explicit.status)
        val implicitRevision = Json.parseToJsonElement(implicit.bodyAsText()).jsonObject
            .getValue("runtime").jsonObject
            .getValue("principalContextRevision").jsonPrimitive.content
        val explicitRevision = Json.parseToJsonElement(explicit.bodyAsText()).jsonObject
            .getValue("runtime").jsonObject
            .getValue("principalContextRevision").jsonPrimitive.content
        assertEquals(implicitRevision, explicitRevision)
        assertEquals(HttpStatusCode.BadRequest, selectedUser.status)
        assertEquals(HttpStatusCode.BadRequest, selectedRole.status)
    }

    @Test
    fun `cors accepts service identity header`() = testApplication {
        application { module() }

        val response = client.options("/api/bootstrap") {
            header(HttpHeaders.Origin, "http://localhost:5173")
            header(HttpHeaders.AccessControlRequestMethod, HttpMethod.Get.value)
            header(HttpHeaders.AccessControlRequestHeaders, "X-Knowledge-Service")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(
            response.headers[HttpHeaders.AccessControlAllowHeaders]
                .orEmpty()
                .lowercase()
                .contains("x-knowledge-service"),
        )
        assertPermissionResponsePrivate(response)
        assertTrue(
            response.headers.getAll(HttpHeaders.Vary)
                .orEmpty()
                .flatMap { it.split(',') }
                .map(String::trim)
                .contains(HttpHeaders.Origin),
        )
    }

    @Test
    fun `managed source routes reject unsafe configuration before transport access`() = testApplication {
        environment {
            config = MapApplicationConfig(
                "knowledge.storage" to "memory",
                "knowledge.allowedConnectorSecretReferences" to
                    "KNOWLEDGE_TEST_MISSING_SLACK_SECRET_7C91A2",
            )
        }
        application { module() }

        val slack = client.post("/api/sources/slack") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody(
                """{
                    "workspaceId":"W1",
                    "workspaceName":"Acme",
                    "channelIds":[],
                    "tokenSecretReference":"SLACK_TOKEN"
                }""".trimIndent(),
            )
        }
        assertEquals(HttpStatusCode.BadRequest, slack.status)

        val confluence = client.post("/api/sources/confluence") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody(
                """{
                    "siteId":"site-1",
                    "siteName":"Acme",
                    "baseUrl":"http://acme.atlassian.net",
                    "spaceKeys":["ENG"],
                    "usernameSecretReference":"ATLASSIAN_USER",
                    "apiTokenSecretReference":"ATLASSIAN_TOKEN"
                }""".trimIndent(),
            )
        }
        assertEquals(HttpStatusCode.BadRequest, confluence.status)

        val jira = client.post("/api/sources/jira") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody(
                """{
                    "siteId":"site-1",
                    "siteName":"Acme",
                    "baseUrl":"http://acme.atlassian.net",
                    "projectKeys":["ENG"],
                    "usernameSecretReference":"ATLASSIAN_USER",
                    "apiTokenSecretReference":"ATLASSIAN_TOKEN"
                }""".trimIndent(),
            )
        }
        assertEquals(HttpStatusCode.BadRequest, jira.status)

        val missingSlackSecret = client.post("/api/sources/slack") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody(
                """{
                    "workspaceId":"W1",
                    "workspaceName":"Acme",
                    "channelIds":["C1"],
                    "tokenSecretReference":"KNOWLEDGE_TEST_MISSING_SLACK_SECRET_7C91A2"
                }""".trimIndent(),
            )
        }
        assertEquals(HttpStatusCode.BadGateway, missingSlackSecret.status)
        assertTrue(missingSlackSecret.bodyAsText().contains("connector_error"))
        assertFalse(missingSlackSecret.bodyAsText().contains("7C91A2"))
    }

    @Test
    fun `repository path errors are invalid requests while connector failures remain bad gateways`() {
        val allowedRoot = Files.createTempDirectory("knowledge-api-repository-root")
        val missingSecret = "KNOWLEDGE_TEST_PATH_VALIDATION_MISSING_SECRET_4F21C9"
        val runtime = KnowledgeRuntime(
            syncApiSettings(
                allowedRepositoryRoots = listOf(allowedRoot),
                connectorSecurity = ConnectorSecuritySettings(
                    allowedSecretReferences = setOf(missingSecret),
                ),
            ),
        )
        try {
            testApplication {
                application { installKnowledgeApplication(runtime) }

                val relative = client.post("/api/sources/repository") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json)
                    setBody(
                        Json.encodeToString(
                            CreateRepositorySourceRequest(
                                name = "Relative repository",
                                root = "relative/repository",
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, relative.status)
                val relativeError = Json.parseToJsonElement(relative.bodyAsText()).jsonObject
                assertEquals("invalid_request", relativeError.getValue("error").jsonPrimitive.content)
                assertEquals(
                    "Repository root must be absolute",
                    relativeError.getValue("message").jsonPrimitive.content,
                )

                val missingRoot = allowedRoot.resolve("missing-repository")
                val missing = client.post("/api/sources/repository") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json)
                    setBody(
                        Json.encodeToString(
                            CreateRepositorySourceRequest(
                                name = "Missing repository",
                                root = missingRoot.toString(),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, missing.status)
                val missingBody = missing.bodyAsText()
                val missingError = Json.parseToJsonElement(missingBody).jsonObject
                assertEquals("invalid_request", missingError.getValue("error").jsonPrimitive.content)
                assertEquals(
                    "Repository root is not accessible",
                    missingError.getValue("message").jsonPrimitive.content,
                )
                assertFalse(missingBody.contains(missingRoot.toString()))

                val connectorFailure = client.post("/api/sources/slack") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json)
                    setBody(
                        """{
                            "workspaceId":"W1",
                            "workspaceName":"Acme",
                            "channelIds":["C1"],
                            "tokenSecretReference":"$missingSecret"
                        }""".trimIndent(),
                    )
                }
                assertEquals(HttpStatusCode.BadGateway, connectorFailure.status)
                assertTrue(connectorFailure.bodyAsText().contains("connector_error"))
                assertFalse(connectorFailure.bodyAsText().contains(missingSecret))
            }
        } finally {
            runtime.close()
            allowedRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `source management is local-only in development and role-gated in shared mode`() {
        testApplication {
            application { module() }

            val localOperator = client.post("/api/sources/slack") {
                header(HttpHeaders.ContentType, ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.BadRequest, localOperator.status)
        }

        testApplication {
            environment {
                config = MapApplicationConfig(
                    "knowledge.storage" to "memory",
                    "knowledge.requirePrincipalHeader" to "true",
                )
            }
            application { module() }

            val ordinaryUser = client.post("/api/sources/slack") {
                header(HttpHeaders.ContentType, ContentType.Application.Json)
                header("X-Knowledge-Principal", "local-user")
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Forbidden, ordinaryUser.status)

            listOf("confluence", "jira").forEach { connectorType ->
                val deniedBeforeDecode = client.post("/api/sources/$connectorType") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json)
                    header("X-Knowledge-Principal", "local-user")
                    setBody("{}")
                }
                assertEquals(HttpStatusCode.Forbidden, deniedBeforeDecode.status)
            }

            val ordinaryAccessChange = client.post("/api/sources/not-visible/access") {
                header(HttpHeaders.ContentType, ContentType.Application.Json)
                header("X-Knowledge-Principal", "local-user")
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Forbidden, ordinaryAccessChange.status)

            val administrator = client.post("/api/sources/slack") {
                header(HttpHeaders.ContentType, ContentType.Application.Json)
                header("X-Knowledge-Principal", "source-admin")
                header("X-Knowledge-Roles", "knowledge-admin")
                setBody("{}")
            }
            assertEquals(HttpStatusCode.BadRequest, administrator.status)

            val administratorAccessChange = client.post("/api/sources/missing/access") {
                header(HttpHeaders.ContentType, ContentType.Application.Json)
                header("X-Knowledge-Principal", "source-admin")
                header("X-Knowledge-Roles", "knowledge-admin")
                setBody("{}")
            }
            assertEquals(HttpStatusCode.NotFound, administratorAccessChange.status)
        }
    }

    @Test
    fun `mcp success and denial responses are private across identities`() = testApplication {
        environment {
            config = MapApplicationConfig(
                "knowledge.storage" to "memory",
                "knowledge.requirePrincipalHeader" to "true",
            )
        }
        application { module() }

        val denied = client.post("/mcp") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, denied.status)
        assertPermissionResponsePrivate(denied)

        val initialized = client.post("/mcp") {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
            header("X-Knowledge-Principal", "mcp-user")
            setBody(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""",
            )
        }
        assertEquals(HttpStatusCode.OK, initialized.status)
        assertPermissionResponsePrivate(initialized)
    }

    @Test
    fun `sync API accepts background work and protects run status endpoints`() {
        val runtime = KnowledgeRuntime(syncApiSettings())
        val ingestGate = CompletableDeferred<Unit>()
        val sourceId = "slack:W1:channel:C1"
        val factory = object : ManagedConnectorFactory {
            override fun slack(config: ManagedSlackConnectorConfig): SourceConnector = object : SourceConnector {
                override val connectorType = "slack"

                override suspend fun discoverSources(): List<SourceDescriptor> = listOf(
                    SourceDescriptor(
                        id = sourceId,
                        connectorType = connectorType,
                        displayName = "Acme #engineering",
                        projectIds = config.connector.projectIds,
                        metadata = mapOf(
                            "workspaceId" to "W1",
                            "workspaceName" to "Acme",
                            "channelId" to "C1",
                            "channelName" to "engineering",
                        ),
                    ),
                )

                override suspend fun ingest(
                    source: SourceDescriptor,
                    checkpoint: ConnectorCheckpoint,
                ): ConnectorBatch {
                    ingestGate.await()
                    return ConnectorBatch(
                        source = source,
                        documents = emptyList(),
                        tombstones = emptyList(),
                        checkpoint = ConnectorCheckpoint(cursor = "complete"),
                        fullSnapshot = false,
                    )
                }
            }

            override fun confluence(config: ManagedConfluenceConnectorConfig): SourceConnector =
                error("Confluence is not used by this test")

            override fun jira(config: ManagedJiraConnectorConfig): SourceConnector =
                error("Jira is not used by this test")
        }
        val owner = RequestPrincipal(userId = "source-owner")
        runBlocking {
            runtime.repository.upsertSource(
                KnowledgeSource(
                    id = sourceId,
                    name = "Acme #engineering",
                    type = SourceType.SLACK,
                    status = SourceStatus.ACTIVE,
                    accessPolicy = AccessPolicy(
                        KnowledgeRuntime.managedPolicy(owner).entries + AclEntry(
                            AclEffect.ALLOW,
                            PrincipalKind.USER,
                            "read-only-user",
                            Permission.READ,
                        ),
                    ),
                    metadata = mapOf(
                        "workspaceId" to "W1",
                        "workspaceName" to "Acme",
                        "channelId" to "C1",
                        "slack.tokenSecretReference" to "SLACK_TOKEN",
                        "slack.apiBaseUrl" to "https://slack.com/api",
                    ),
                ),
            )
        }
        val facade = KnowledgeFacade(
            runtime = runtime,
            sources = SourceService(runtime, connectorFactory = factory),
        )

        try {
            testApplication {
                application { installKnowledgeApplication(runtime, facade) }

                val queuedResponse = client.post("/api/sources/$sourceId/sync") {
                    header("X-Knowledge-Principal", "source-owner")
                }
                assertEquals(HttpStatusCode.Accepted, queuedResponse.status)
                val queued = Json.parseToJsonElement(queuedResponse.bodyAsText()).jsonObject
                val run = queued.getValue("syncRun").jsonObject
                val runId = run.getValue("id").jsonPrimitive.content
                assertEquals("queued", run.getValue("status").jsonPrimitive.content)
                assertNotNull(run["createdAt"])
                assertEquals("syncing", queued.getValue("source").jsonObject.getValue("status").jsonPrimitive.content)

                val ownerStatus = client.get("/api/sync-runs/$runId") {
                    header("X-Knowledge-Principal", "source-owner")
                }
                assertEquals(HttpStatusCode.OK, ownerStatus.status)

                val administratorStatus = client.get("/api/sync-runs/$runId") {
                    header("X-Knowledge-Principal", "different-admin")
                    header("X-Knowledge-Roles", "knowledge-admin")
                }
                assertEquals(HttpStatusCode.OK, administratorStatus.status)

                val denied = client.get("/api/sync-runs/$runId") {
                    header("X-Knowledge-Principal", "read-only-user")
                }
                assertEquals(HttpStatusCode.Forbidden, denied.status)

                val history = client.get("/api/sources/$sourceId/sync-runs") {
                    header("X-Knowledge-Principal", "source-owner")
                }
                assertEquals(HttpStatusCode.OK, history.status)
                assertTrue(history.bodyAsText().contains(runId))

                val createdWhileIngestionBlocked = client.post("/api/sources/slack") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json)
                    header("X-Knowledge-Principal", "source-owner")
                    header("X-Knowledge-Roles", "knowledge-admin")
                    setBody(
                        """{
                            "workspaceId":"W1",
                            "workspaceName":"Acme",
                            "channelIds":["C1"],
                            "tokenSecretReference":"SLACK_TOKEN"
                        }""".trimIndent(),
                    )
                }
                assertEquals(HttpStatusCode.Accepted, createdWhileIngestionBlocked.status)
                val createdRun = Json.parseToJsonElement(createdWhileIngestionBlocked.bodyAsText())
                    .jsonObject.getValue("sources").jsonArray.single().jsonObject
                    .getValue("syncRun").jsonObject
                assertTrue(createdRun.getValue("status").jsonPrimitive.content in setOf("queued", "running"))
                val createdRunId = createdRun.getValue("id").jsonPrimitive.content
                assertEquals(runId, createdRunId)

                ingestGate.complete(Unit)
                val completed = withTimeout(5_000) {
                    while (true) {
                        val response = client.get("/api/sync-runs/$runId") {
                            header("X-Knowledge-Principal", "source-owner")
                        }
                        val status = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                            .getValue("status").jsonPrimitive.content
                        if (status == "succeeded") return@withTimeout response
                        delay(10)
                    }
                    error("unreachable")
                }
                assertEquals(HttpStatusCode.OK, completed.status)
                withTimeout(5_000) {
                    while (runtime.backgroundSyncRunner.get(createdRunId)?.status?.terminal != true) delay(10)
                }
                assertEquals(
                    "succeeded",
                    runtime.backgroundSyncRunner.get(createdRunId)?.status?.storageValue,
                )
                val source = runtime.repository.getSource(sourceId, owner)
                assertEquals(SourceStatus.ACTIVE, source?.status)
            }
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `web ui serves index assets and spa routes`() {
        val webDist = Files.createTempDirectory("knowledge-web-test")
        try {
            Files.createDirectories(webDist.resolve("assets"))
            Files.writeString(webDist.resolve("index.html"), "<html><div id=\"knowledge-spa\"></div></html>")
            Files.writeString(webDist.resolve("assets/app.js"), "window.knowledge = true")

            testApplication {
                application {
                    install(PermissionFilteredResponsePrivacy)
                    routing { installWebUi(webDist.toFile()) }
                }

                val root = client.get("/")
                assertEquals(HttpStatusCode.OK, root.status)
                assertTrue(root.bodyAsText().contains("knowledge-spa"))
                assertNotPermissionResponsePrivate(root)

                val asset = client.get("/assets/app.js")
                assertEquals(HttpStatusCode.OK, asset.status)
                assertTrue(asset.bodyAsText().contains("window.knowledge"))
                assertNotPermissionResponsePrivate(asset)

                val spaRoute = client.get("/ask/example")
                assertEquals(HttpStatusCode.OK, spaRoute.status)
                assertTrue(spaRoute.bodyAsText().contains("knowledge-spa"))
            }
        } finally {
            webDist.toFile().deleteRecursively()
        }
    }

    private fun assertPermissionResponsePrivate(response: HttpResponse) {
        assertEquals("private, no-store", response.headers[HttpHeaders.CacheControl])
        val vary = response.headers.getAll(HttpHeaders.Vary)
            .orEmpty()
            .flatMap { it.split(',') }
            .map(String::trim)
            .toSet()
        assertTrue(IDENTITY_VARY_HEADERS.all(vary::contains))
    }

    private fun assertNotPermissionResponsePrivate(response: HttpResponse) {
        assertFalse(response.headers[HttpHeaders.CacheControl].orEmpty().contains("no-store"))
        val vary = response.headers.getAll(HttpHeaders.Vary)
            .orEmpty()
            .flatMap { it.split(',') }
            .map(String::trim)
            .toSet()
        assertTrue(IDENTITY_VARY_HEADERS.none(vary::contains))
    }

    private fun syncApiSettings(
        allowedRepositoryRoots: List<Path> = emptyList(),
        connectorSecurity: ConnectorSecuritySettings = ConnectorSecuritySettings(
            allowedSecretReferences = setOf("SLACK_TOKEN"),
        ),
    ) = AppSettings(
        storageMode = StorageMode.MEMORY,
        databaseUrl = null,
        databaseUser = "knowledge",
        databasePassword = "knowledge",
        requirePrincipalHeader = false,
        allowedRepositoryRoots = allowedRepositoryRoots,
        cocoIndexCommand = listOf("knowledge-code-indexer", "sync"),
        cocoIndexBaseUrl = null,
        ai = AiSettings(null, null, "unused"),
        connectorSecurity = connectorSecurity,
    )
}

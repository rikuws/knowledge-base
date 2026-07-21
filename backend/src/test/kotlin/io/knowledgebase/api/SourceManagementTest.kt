package io.knowledgebase.api

import io.knowledgebase.ForbiddenException
import io.knowledgebase.KnowledgeRuntime
import io.knowledgebase.config.AiSettings
import io.knowledgebase.config.AppSettings
import io.knowledgebase.config.ConnectorSecuritySettings
import io.knowledgebase.config.StorageMode
import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.SourceDescriptor
import io.knowledgebase.connectors.confluence.ConfluenceConnectorConfig
import io.knowledgebase.connectors.jira.JiraConnectorConfig
import io.knowledgebase.connectors.slack.SlackApiTransportConfig
import io.knowledgebase.connectors.slack.SlackConnectorConfig
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.SourceStatus
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.AclEffect
import io.knowledgebase.security.AclEntry
import io.knowledgebase.security.Permission
import io.knowledgebase.security.PrincipalKind
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.sync.SyncRun
import io.knowledgebase.sync.SyncRunStatus
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class SourceManagementTest {
    @Test
    fun `repository re-registration requires manage and preserves ownership`() {
        val repositoryRoot = Files.createTempDirectory("knowledge-repository-source")
        try {
            withRuntime(allowedRepositoryRoots = listOf(repositoryRoot)) { runtime ->
                val service = SourceService(runtime)
                val owner = admin("repository-owner")
                val request = CreateRepositorySourceRequest(
                    name = "Platform repository",
                    root = repositoryRoot.toString(),
                    codeAllowGlobs = listOf("**/*.kt"),
                    codeDenyGlobs = listOf("private/**"),
                )

                val created = service.createRepository(request, owner)
                assertEquals("queued", created.syncRun.status)
                assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, created.syncRun.id).status)
                val source = assertNotNull(runtime.repository.getSource(created.source.id, owner))
                val augmentedPolicy = AccessPolicy(
                    source.accessPolicy.entries + AclEntry(
                        effect = AclEffect.ALLOW,
                        principalKind = PrincipalKind.GROUP,
                        principalId = "repository-operators",
                        permission = Permission.MANAGE,
                    ),
                )
                runtime.repository.upsertSource(source.copy(accessPolicy = augmentedPolicy))

                assertFailsWith<ForbiddenException> {
                    service.createRepository(request, RequestPrincipal(userId = "different-user"))
                }

                val reregisteredRun = service.createRepository(
                    request.copy(name = "Renamed platform repository", codeAllowGlobs = listOf("src/**")),
                    owner,
                )
                assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, reregisteredRun.syncRun.id).status)
                val reregistered = assertNotNull(runtime.repository.getSource(source.id, owner))
                assertEquals("Renamed platform repository", reregistered.name)
                assertEquals(source.createdAt, reregistered.createdAt)
                assertEquals(augmentedPolicy, reregistered.accessPolicy)
                assertEquals("src/**", reregistered.metadata["codeAllowGlobs"])
                assertEquals("private/**", reregistered.metadata["codeDenyGlobs"])
            }
        } finally {
            repositoryRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `repository outside an allowed root is rejected before source persistence`() {
        val container = Files.createTempDirectory("knowledge-repository-boundary")
        try {
            val allowed = Files.createDirectories(container.resolve("allowed"))
            val outside = Files.createDirectories(container.resolve("outside"))
            withRuntime(allowedRepositoryRoots = listOf(allowed)) { runtime ->
                val owner = admin("repository-owner")

                val failure = assertFailsWith<IllegalArgumentException> {
                    SourceService(runtime).createRepository(
                        CreateRepositorySourceRequest(
                            name = "Outside repository",
                            root = outside.toString(),
                        ),
                        owner,
                    )
                }

                assertEquals("Repository root is outside the configured allowed roots", failure.message)
                assertTrue(runtime.repository.listSources(owner).isEmpty())
            }
        } finally {
            container.toFile().deleteRecursively()
        }
    }

    @Test
    fun `repository registration requires an accessible absolute root before persistence`() {
        val allowed = Files.createTempDirectory("knowledge-repository-validation")
        try {
            withRuntime(allowedRepositoryRoots = listOf(allowed)) { runtime ->
                val owner = admin("repository-owner")
                val service = SourceService(runtime)

                val relativeFailure = assertFailsWith<IllegalArgumentException> {
                    service.createRepository(
                        CreateRepositorySourceRequest(
                            name = "Relative repository",
                            root = "relative/repository",
                        ),
                        owner,
                    )
                }
                assertEquals("Repository root must be absolute", relativeFailure.message)

                val missingRoot = allowed.resolve("missing-repository")
                val missingFailure = assertFailsWith<IllegalArgumentException> {
                    service.createRepository(
                        CreateRepositorySourceRequest(
                            name = "Missing repository",
                            root = missingRoot.toString(),
                        ),
                        owner,
                    )
                }
                assertEquals("Repository root is not accessible", missingFailure.message)
                assertFalse(missingFailure.message.orEmpty().contains(missingRoot.toString()))
                assertTrue(runtime.repository.listSources(owner).isEmpty())
            }
        } finally {
            allowed.toFile().deleteRecursively()
        }
    }

    @Test
    fun `repository registration input is bounded before persistence`() {
        val valid = CreateRepositorySourceRequest(
            name = "R".repeat(300),
            root = "/repository",
            projectIds = (1..100).map { "project-$it" }.toSet(),
            codeAllowGlobs = List(128) { "src/$it/**/*.kt" },
            codeDenyGlobs = listOf("private/**"),
        )

        assertEquals(300, valid.name.length)
        assertFailsWith<IllegalArgumentException> { valid.copy(name = "R".repeat(301)) }
        assertFailsWith<IllegalArgumentException> { valid.copy(root = "r".repeat(4_097)) }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(projectIds = (1..101).map { "project-$it" }.toSet())
        }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(projectIds = setOf("p".repeat(201)))
        }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(codeAllowGlobs = List(129) { "src/$it/**/*.kt" })
        }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(codeDenyGlobs = listOf("a".repeat(513)))
        }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(codeAllowGlobs = listOf("/absolute/**/*.kt"))
        }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(codeDenyGlobs = listOf("../outside/**"))
        }
    }

    @Test
    fun `Slack onboarding creates bounded managed sources and reconstructs resync config`() = withRuntime { runtime ->
        val factory = RecordingConnectorFactory()
        val service = SourceService(runtime, connectorFactory = factory)
        val owner = admin("slack-owner")
        val request = CreateSlackSourcesRequest(
            workspaceId = "W1",
            workspaceName = "Acme",
            channelIds = setOf("C1", "C2"),
            tokenSecretReference = "ACME_SLACK_BOT_TOKEN",
            workspaceBaseUrl = "https://acme.slack.com",
        )

        val response = service.createSlack(request, owner)

        assertEquals(2, response.sources.size)
        assertTrue(response.sources.all { it.syncRun.status == "queued" && it.syncRun.startedAt == null })
        response.sources.forEach {
            assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, it.syncRun.id).status)
        }
        assertTrue(Json.encodeToString(response).contains("ACME_SLACK_BOT_TOKEN").not())
        val source = assertNotNull(runtime.repository.getSource("slack:W1:channel:C1", owner))
        assertEquals(SourceType.SLACK, source.type)
        assertEquals(SourceStatus.ACTIVE, source.status)
        assertEquals("ACME_SLACK_BOT_TOKEN", source.metadata["slack.tokenSecretReference"])
        assertFalse(source.metadata.values.any { it == "secret-token-value" })
        assertTrue(source.accessPolicy.entries.any { it.permission == Permission.MANAGE && it.principalId == "slack-owner" })
        assertTrue(source.accessPolicy.entries.none { it.principalKind == PrincipalKind.EVERYONE })
        assertNull(runtime.repository.getSource(source.id, RequestPrincipal(userId = "someone-else")))

        val resync = service.sync(source.id, owner)
        assertEquals("queued", resync.syncRun.status)
        assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, resync.syncRun.id).status)
        assertEquals(2, factory.slackConfigs.size)
        val reconstructed = factory.slackConfigs.last()
        assertEquals(setOf("C1"), reconstructed.connector.channelIds)
        assertEquals(setOf(KnowledgeRuntime.DEFAULT_PROJECT_ID), reconstructed.connector.projectIds)
        assertEquals("ACME_SLACK_BOT_TOKEN", reconstructed.tokenSecretReference.name)
        assertEquals("https://acme.slack.com", reconstructed.connector.workspaceBaseUrl)

        val augmentedPolicy = AccessPolicy(
            source.accessPolicy.entries + AclEntry(
                effect = AclEffect.ALLOW,
                principalKind = PrincipalKind.GROUP,
                principalId = "knowledge-operators",
                permission = Permission.MANAGE,
            ),
        )
        runtime.repository.upsertSource(source.copy(accessPolicy = augmentedPolicy))
        val reregisteredRuns = service.createSlack(request, owner)
        reregisteredRuns.sources.forEach { awaitTerminal(runtime, it.syncRun.id) }
        val reregistered = assertNotNull(runtime.repository.getSource(source.id, owner))
        assertEquals(source.createdAt, reregistered.createdAt)
        assertEquals(augmentedPolicy, reregistered.accessPolicy)
    }

    @Test
    fun `Confluence onboarding persists only secret references and reconstructs basic auth config`() = withRuntime { runtime ->
        val factory = RecordingConnectorFactory()
        val service = SourceService(runtime, connectorFactory = factory)
        val owner = admin("wiki-owner")

        val response = service.createConfluence(
            CreateConfluenceSourcesRequest(
                siteId = "site-1",
                siteName = "Acme Wiki",
                baseUrl = "https://acme.atlassian.net/",
                spaceKeys = setOf("ENG", "OPS"),
                usernameSecretReference = "ATLASSIAN_USER_EMAIL",
                apiTokenSecretReference = "ATLASSIAN_API_TOKEN",
            ),
            owner,
        )

        assertEquals(2, response.sources.size)
        assertTrue(response.sources.all { it.syncRun.status == "queued" })
        assertFalse(Json.encodeToString(response).contains("ATLASSIAN_API_TOKEN"))
        assertFalse(Json.encodeToString(response).contains("ATLASSIAN_USER_EMAIL"))
        response.sources.forEach {
            assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, it.syncRun.id).status)
        }
        assertEquals("type = page", factory.confluenceConfigs.single().connector.additionalCql)
        val source = assertNotNull(runtime.repository.getSource("confluence:site-1:space:ENG", owner))
        assertEquals(SourceType.CONFLUENCE, source.type)
        assertEquals("https://acme.atlassian.net", source.metadata["confluence.baseUrl"])
        assertEquals("ATLASSIAN_USER_EMAIL", source.metadata["confluence.usernameSecretReference"])
        assertEquals("ATLASSIAN_API_TOKEN", source.metadata["confluence.apiTokenSecretReference"])

        val resync = service.sync(source.id, owner)
        assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, resync.syncRun.id).status)
        assertEquals(2, factory.confluenceConfigs.size)
        val reconstructed = factory.confluenceConfigs.last()
        assertEquals(setOf("ENG"), reconstructed.connector.spaceKeys)
        assertEquals("https://acme.atlassian.net", reconstructed.connector.baseUrl)
        assertEquals("type = page", reconstructed.connector.additionalCql)
        assertEquals("ATLASSIAN_USER_EMAIL", reconstructed.usernameSecretReference.name)
        assertEquals("ATLASSIAN_API_TOKEN", reconstructed.apiTokenSecretReference.name)
    }

    @Test
    fun `Jira onboarding uses immutable project ids and reconstructs bounded resync config`() = withRuntime { runtime ->
        val factory = RecordingConnectorFactory()
        val service = SourceService(runtime, connectorFactory = factory)
        val owner = admin("jira-owner")

        val response = service.createJira(
            CreateJiraSourcesRequest(
                siteId = "site-1",
                siteName = "Acme Jira",
                baseUrl = "https://acme.atlassian.net/",
                projectKeys = setOf("ENG", "OPS"),
                usernameSecretReference = "ATLASSIAN_USER_EMAIL",
                apiTokenSecretReference = "ATLASSIAN_API_TOKEN",
            ),
            owner,
        )

        assertEquals(2, response.sources.size)
        assertTrue(response.sources.all { it.syncRun.status == "queued" })
        assertFalse(Json.encodeToString(response).contains("ATLASSIAN_API_TOKEN"))
        assertFalse(Json.encodeToString(response).contains("ATLASSIAN_USER_EMAIL"))
        response.sources.forEach {
            assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, it.syncRun.id).status)
        }
        val source = assertNotNull(runtime.repository.getSource("jira:site-1:project:10001", owner))
        assertEquals(SourceType.JIRA, source.type)
        assertEquals("ENG", source.metadata["projectKey"])
        assertEquals("10001", source.metadata["projectId"])
        assertEquals("https://acme.atlassian.net", source.metadata["jira.baseUrl"])
        assertEquals("ATLASSIAN_USER_EMAIL", source.metadata["jira.usernameSecretReference"])
        assertEquals("ATLASSIAN_API_TOKEN", source.metadata["jira.apiTokenSecretReference"])

        val resync = service.sync(source.id, owner)
        assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, resync.syncRun.id).status)
        assertEquals(2, factory.jiraConfigs.size)
        val reconstructed = factory.jiraConfigs.last()
        assertTrue(reconstructed.connector.projectKeys.isEmpty())
        assertEquals(setOf("10001"), reconstructed.connector.jiraProjectIds)
        assertEquals("https://acme.atlassian.net", reconstructed.connector.baseUrl)
        assertEquals("ATLASSIAN_USER_EMAIL", reconstructed.usernameSecretReference.name)
        assertEquals("ATLASSIAN_API_TOKEN", reconstructed.apiTokenSecretReference.name)
    }

    @Test
    fun `source requests reject empty unbounded or insecure scopes before discovery`() = withRuntime { runtime ->
        val factory = RecordingConnectorFactory()
        val service = SourceService(runtime, connectorFactory = factory)
        val caller = admin("caller")
        runtime.repository.upsertProject(
            KnowledgeProject(
                id = "private-project",
                slug = "private-project",
                name = "Private project",
                accessPolicy = KnowledgeRuntime.managedPolicy(RequestPrincipal(userId = "different-owner")),
            ),
        )

        assertFailsWith<IllegalArgumentException> {
            CreateSlackSourcesRequest("W1", "Acme", emptySet(), "SLACK_TOKEN")
        }
        assertFailsWith<IllegalArgumentException> {
            CreateConfluenceSourcesRequest(
                "site-1",
                "Acme",
                "http://acme.atlassian.net",
                setOf("ENG"),
                "ATLASSIAN_USER",
                "ATLASSIAN_TOKEN",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CreateJiraSourcesRequest(
                "site-1",
                "Acme",
                "https://acme.atlassian.net",
                emptySet(),
                "ATLASSIAN_USER",
                "ATLASSIAN_TOKEN",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CreateJiraSourcesRequest(
                "site-1",
                "Acme",
                "http://acme.atlassian.net",
                setOf("ENG"),
                "ATLASSIAN_USER",
                "ATLASSIAN_TOKEN",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SlackApiTransportConfig("http://127.0.0.1.evil.example/api")
        }
        assertFailsWith<IllegalArgumentException> {
            service.createSlack(
                CreateSlackSourcesRequest(
                    "W1",
                    "Acme",
                    setOf("C1"),
                    "SLACK_TOKEN",
                    projectIds = setOf("missing-project"),
                ),
                caller,
            )
        }
        assertTrue(factory.slackConfigs.isEmpty())
    }

    @Test
    fun `cancelled background sync is sanitized and marks its source degraded`() = withRuntime { runtime ->
        val factory = RecordingConnectorFactory(cancelOnIngest = true)
        val service = SourceService(runtime, connectorFactory = factory)
        val owner = admin("owner")

        val response = service.createSlack(
            CreateSlackSourcesRequest("W1", "Acme", setOf("C1"), "SLACK_TOKEN"),
            owner,
        )
        val run = awaitTerminal(runtime, response.sources.single().syncRun.id)

        val source = assertNotNull(runtime.repository.getSource("slack:W1:channel:C1", owner))
        assertEquals(SyncRunStatus.CANCELLED, run.status)
        assertEquals("Synchronization was cancelled", run.error)
        assertEquals("sync_runner", run.failureStage)
        assertEquals("sync.cancelled", run.failureCode)
        assertEquals(SourceStatus.DEGRADED, source.status)
        assertEquals("Synchronization failed; inspect operator logs", source.metadata["lastError"])
        assertEquals("sync_runner", source.metadata["lastErrorStage"])
        assertEquals("sync.cancelled", source.metadata["lastErrorCode"])
    }

    @Test
    fun `failed background sync never persists raw connector errors`() = withRuntime { runtime ->
        val factory = RecordingConnectorFactory(failOnIngest = true)
        val service = SourceService(runtime, connectorFactory = factory)
        val owner = admin("failure-owner")

        val response = service.createSlack(
            CreateSlackSourcesRequest("W1", "Acme", setOf("C1"), "SLACK_TOKEN"),
            owner,
        )
        val run = awaitTerminal(runtime, response.sources.single().syncRun.id)
        val source = assertNotNull(runtime.repository.getSource("slack:W1:channel:C1", owner))

        assertEquals(SyncRunStatus.FAILED, run.status)
        assertEquals("Synchronization failed; inspect operator logs", run.error)
        assertEquals("ingestion_orchestration", run.failureStage)
        assertEquals("unclassified", run.failureCode)
        assertFalse(run.error.orEmpty().contains("raw-connector-secret"))
        assertEquals("Synchronization failed; inspect operator logs", source.metadata["lastError"])
        assertEquals("ingestion_orchestration", source.metadata["lastErrorStage"])
        assertEquals("unclassified", source.metadata["lastErrorCode"])
        assertFalse(source.metadata.values.any { it.contains("raw-connector-secret") })
    }

    @Test
    fun `overlapping source sync requests reuse the active run`() = withRuntime { runtime ->
        val ingestStarted = CompletableDeferred<Unit>()
        val releaseIngest = CompletableDeferred<Unit>()
        val factory = RecordingConnectorFactory(
            ingestStarted = ingestStarted,
            releaseIngest = releaseIngest,
        )
        val service = SourceService(runtime, connectorFactory = factory)
        val owner = admin("coalescing-owner")

        val created = service.createSlack(
            CreateSlackSourcesRequest("W1", "Acme", setOf("C1"), "SLACK_TOKEN"),
            owner,
        ).sources.single()
        ingestStarted.await()

        val duplicate = service.sync(created.source.id, owner)

        assertEquals(created.syncRun.id, duplicate.syncRun.id)
        assertEquals("running", duplicate.syncRun.status)
        assertEquals(
            1,
            runtime.backgroundSyncRunner.listForSource(created.source.id).size,
        )
        assertEquals("syncing", duplicate.source.status)

        releaseIngest.complete(Unit)
        assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, created.syncRun.id).status)
        assertEquals(
            SourceStatus.ACTIVE,
            assertNotNull(runtime.repository.getSource(created.source.id, owner)).status,
        )
    }

    @Test
    fun `source readers can be shared revoked and denied without losing installer management`() = withRuntime { runtime ->
        val factory = RecordingConnectorFactory()
        val service = SourceService(runtime, connectorFactory = factory)
        val installer = admin("source-installer")
        val creation = service.createSlack(
            CreateSlackSourcesRequest(
                workspaceId = "W1",
                workspaceName = "Acme",
                channelIds = setOf("C1"),
                tokenSecretReference = "SLACK_TOKEN",
                access = SourceReadAccessRequest(groups = setOf("team-one")),
            ),
            installer,
        ).sources.single()
        assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, creation.syncRun.id).status)
        val sourceId = creation.source.id

        val configuredSource = assertNotNull(runtime.repository.getSource(sourceId, installer))
        assertTrue(
            configuredSource.accessPolicy.entries.any {
                it.principalKind == PrincipalKind.ROLE &&
                    it.principalId == "knowledge-admin" &&
                    it.permission == Permission.MANAGE
            },
        )
        assertTrue(
            configuredSource.accessPolicy.entries.none {
                it.principalKind == PrincipalKind.ROLE &&
                    it.principalId == "knowledge-admin" &&
                    it.permission == Permission.READ
            },
        )
        assertNotNull(runtime.repository.getSource(sourceId, RequestPrincipal(groupIds = setOf("team-one"))))
        assertNull(runtime.repository.getSource(sourceId, RequestPrincipal(groupIds = setOf("team-two"))))

        val configurationAdmin = admin("different-source-admin")
        assertNull(runtime.repository.getSource(sourceId, configurationAdmin))
        runtime.repository.upsertDocuments(
            listOf(
                KnowledgeDocument(
                    id = "document-for-admin-isolation",
                    sourceId = sourceId,
                    externalId = "document-for-admin-isolation",
                    title = "Restricted evidence",
                    content = "Only explicitly mapped readers can see this.",
                    accessPolicy = AccessPolicy.public(),
                    contentHash = "admin-isolation-hash",
                ),
            ),
            emptyList(),
        )
        assertNull(runtime.repository.getDocument("document-for-admin-isolation", configurationAdmin))
        service.updateAccess(
            sourceId,
            SourceReadAccessRequest(
                users = setOf("named-reader"),
                groups = setOf("team-two", "blocked-team"),
                services = setOf("answer-bot"),
            ),
            configurationAdmin,
        )
        assertNull(runtime.repository.getSource(sourceId, configurationAdmin))
        assertNull(runtime.repository.getDocument("document-for-admin-isolation", configurationAdmin))
        val adminSync = service.sync(sourceId, configurationAdmin)
        assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, adminSync.syncRun.id).status)

        val beforeManageDeny = assertNotNull(runtime.repository.getSource(sourceId, installer))
        runtime.repository.upsertSource(
            beforeManageDeny.copy(
                accessPolicy = AccessPolicy(
                    beforeManageDeny.accessPolicy.entries + AclEntry(
                        effect = AclEffect.DENY,
                        principalKind = PrincipalKind.USER,
                        principalId = "different-source-admin",
                        permission = Permission.MANAGE,
                    ),
                ),
            ),
        )
        assertFailsWith<ForbiddenException> {
            service.updateAccess(sourceId, SourceReadAccessRequest(), configurationAdmin)
        }
        assertFailsWith<ForbiddenException> {
            service.sync(sourceId, configurationAdmin)
        }
        runtime.repository.upsertSource(beforeManageDeny)
        assertNull(runtime.repository.getSource(sourceId, RequestPrincipal(groupIds = setOf("team-one"))))
        assertNotNull(runtime.repository.getSource(sourceId, RequestPrincipal(groupIds = setOf("team-two"))))
        assertNotNull(runtime.repository.getSource(sourceId, RequestPrincipal(userId = "named-reader")))
        assertNotNull(runtime.repository.getSource(sourceId, RequestPrincipal(serviceId = "answer-bot")))

        val shared = assertNotNull(runtime.repository.getSource(sourceId, installer))
        runtime.repository.upsertSource(
            shared.copy(
                accessPolicy = AccessPolicy(
                    shared.accessPolicy.entries + AclEntry(
                        effect = AclEffect.DENY,
                        principalKind = PrincipalKind.GROUP,
                        principalId = "blocked-team",
                        permission = Permission.READ,
                    ),
                ),
            ),
        )
        service.updateAccess(
            sourceId,
            SourceReadAccessRequest(groups = setOf("team-two", "blocked-team")),
            installer,
        )
        assertNull(runtime.repository.getSource(sourceId, RequestPrincipal(groupIds = setOf("blocked-team"))))

        val beforeUnauthorizedChange = assertNotNull(runtime.repository.getSource(sourceId, installer)).accessPolicy
        assertFailsWith<ForbiddenException> {
            service.updateAccess(
                sourceId,
                SourceReadAccessRequest(groups = setOf("unauthorized-team")),
                RequestPrincipal(userId = "ordinary-user"),
            )
        }
        assertEquals(
            beforeUnauthorizedChange,
            assertNotNull(runtime.repository.getSource(sourceId, installer)).accessPolicy,
        )
        assertNull(runtime.repository.getSource(sourceId, RequestPrincipal(groupIds = setOf("unauthorized-team"))))

        service.updateAccess(sourceId, SourceReadAccessRequest(), installer)
        assertNull(runtime.repository.getSource(sourceId, RequestPrincipal(groupIds = setOf("team-two"))))
        assertNull(runtime.repository.getSource(sourceId, RequestPrincipal(userId = "named-reader")))
        assertNotNull(runtime.repository.getSource(sourceId, RequestPrincipal(userId = "source-installer")))
        val installerSync = service.sync(sourceId, RequestPrincipal(userId = "source-installer"))
        assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(runtime, installerSync.syncRun.id).status)
    }

    @Test
    fun `connector allowlists reject onboarding and persisted resync metadata generically`() = runBlocking {
        val deniedFactory = RecordingConnectorFactory()
        val deniedRuntime = KnowledgeRuntime(
            testSettings(connectorSecurity = ConnectorSecuritySettings()),
        )
        try {
            val failure = assertFailsWith<ForbiddenException> {
                SourceService(deniedRuntime, connectorFactory = deniedFactory).createSlack(
                    CreateSlackSourcesRequest("W1", "Acme", setOf("C1"), "UNKNOWN_SECRET"),
                    admin("source-admin"),
                )
            }
            assertEquals("Connector configuration is not permitted", failure.message)
            assertTrue(deniedFactory.slackConfigs.isEmpty())
        } finally {
            deniedRuntime.close()
        }

        val allowedRuntime = KnowledgeRuntime(testSettings())
        try {
            val factory = RecordingConnectorFactory()
            val service = SourceService(allowedRuntime, connectorFactory = factory)
            val principal = admin("source-admin")
            val created = service.createSlack(
                CreateSlackSourcesRequest("W1", "Acme", setOf("C1"), "SLACK_TOKEN"),
                principal,
            ).sources.single()
            assertEquals(SyncRunStatus.SUCCEEDED, awaitTerminal(allowedRuntime, created.syncRun.id).status)
            val sourceId = created.source.id
            val source = assertNotNull(allowedRuntime.repository.getSource(sourceId, principal))
            allowedRuntime.repository.upsertSource(
                source.copy(metadata = source.metadata + ("slack.apiBaseUrl" to "https://evil.example/api")),
            )
            val callsBeforeResync = factory.slackConfigs.size
            val failure = assertFailsWith<ForbiddenException> { service.sync(sourceId, principal) }
            assertEquals("Connector configuration is not permitted", failure.message)
            assertEquals(callsBeforeResync, factory.slackConfigs.size)

            val jiraCreated = service.createJira(
                CreateJiraSourcesRequest(
                    siteId = "site-1",
                    siteName = "Acme",
                    baseUrl = "https://acme.atlassian.net",
                    projectKeys = setOf("ENG"),
                    usernameSecretReference = "ATLASSIAN_USER_EMAIL",
                    apiTokenSecretReference = "ATLASSIAN_API_TOKEN",
                ),
                principal,
            ).sources.single()
            assertEquals(
                SyncRunStatus.SUCCEEDED,
                awaitTerminal(allowedRuntime, jiraCreated.syncRun.id).status,
            )
            val jiraSource = assertNotNull(allowedRuntime.repository.getSource(jiraCreated.source.id, principal))
            allowedRuntime.repository.upsertSource(
                jiraSource.copy(metadata = jiraSource.metadata + ("jira.baseUrl" to "https://evil.example")),
            )
            val jiraCallsBeforeResync = factory.jiraConfigs.size
            val jiraFailure = assertFailsWith<ForbiddenException> { service.sync(jiraSource.id, principal) }
            assertEquals("Connector configuration is not permitted", jiraFailure.message)
            assertEquals(jiraCallsBeforeResync, factory.jiraConfigs.size)
        } finally {
            allowedRuntime.close()
        }
    }

    @Test
    fun `source access request is bounded`() {
        assertFailsWith<IllegalArgumentException> {
            SourceReadAccessRequest(users = (1..101).map { "user-$it" }.toSet())
        }
        assertFailsWith<IllegalArgumentException> {
            SourceReadAccessRequest(groups = setOf(" "))
        }
    }

    private fun withRuntime(
        allowedRepositoryRoots: List<Path> = emptyList(),
        connectorSecurity: ConnectorSecuritySettings = TEST_CONNECTOR_SECURITY,
        block: suspend (KnowledgeRuntime) -> Unit,
    ) = runBlocking {
        val runtime = KnowledgeRuntime(testSettings(allowedRepositoryRoots, connectorSecurity))
        try {
            block(runtime)
        } finally {
            runtime.close()
        }
    }

    private fun testSettings(
        allowedRepositoryRoots: List<Path> = emptyList(),
        connectorSecurity: ConnectorSecuritySettings = TEST_CONNECTOR_SECURITY,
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

    private suspend fun awaitTerminal(runtime: KnowledgeRuntime, runId: String): SyncRun =
        withTimeout(5_000) {
            while (true) {
                val run = runtime.backgroundSyncRunner.get(runId)
                if (run != null && run.status.terminal) return@withTimeout run
                delay(10)
            }
            error("unreachable")
        }

    private class RecordingConnectorFactory(
        private val cancelOnIngest: Boolean = false,
        private val failOnIngest: Boolean = false,
        private val ingestStarted: CompletableDeferred<Unit>? = null,
        private val releaseIngest: CompletableDeferred<Unit>? = null,
    ) : ManagedConnectorFactory {
        val slackConfigs = mutableListOf<ManagedSlackConnectorConfig>()
        val confluenceConfigs = mutableListOf<ManagedConfluenceConnectorConfig>()
        val jiraConfigs = mutableListOf<ManagedJiraConnectorConfig>()

        override fun slack(config: ManagedSlackConnectorConfig): SourceConnector {
            slackConfigs += config
            return FakeSlackConnector(
                config.connector,
                cancelOnIngest,
                failOnIngest,
                ingestStarted,
                releaseIngest,
            )
        }

        override fun confluence(config: ManagedConfluenceConnectorConfig): SourceConnector {
            confluenceConfigs += config
            return FakeConfluenceConnector(config.connector)
        }

        override fun jira(config: ManagedJiraConnectorConfig): SourceConnector {
            jiraConfigs += config
            return FakeJiraConnector(config.connector)
        }
    }

    private class FakeSlackConnector(
        private val config: SlackConnectorConfig,
        private val cancelOnIngest: Boolean,
        private val failOnIngest: Boolean,
        private val ingestStarted: CompletableDeferred<Unit>?,
        private val releaseIngest: CompletableDeferred<Unit>?,
    ) : SourceConnector {
        override val connectorType = "slack"

        override suspend fun discoverSources(): List<SourceDescriptor> = config.channelIds.sorted().map { channelId ->
            SourceDescriptor(
                id = "slack:${config.workspaceId}:channel:$channelId",
                connectorType = connectorType,
                displayName = "${config.workspaceName} #${channelId.lowercase()}",
                projectIds = config.projectIds,
                location = config.workspaceBaseUrl?.let { "$it/archives/$channelId" },
                metadata = mapOf(
                    "workspaceId" to config.workspaceId,
                    "workspaceName" to config.workspaceName,
                    "channelId" to channelId,
                    "channelName" to channelId.lowercase(),
                ),
            )
        }

        override suspend fun ingest(
            source: SourceDescriptor,
            checkpoint: ConnectorCheckpoint,
        ): ConnectorBatch {
            if (cancelOnIngest) throw CancellationException("request disconnected")
            if (failOnIngest) error("raw-connector-secret-and-upstream-payload")
            ingestStarted?.complete(Unit)
            releaseIngest?.await()
            return emptyBatch(source, fullSnapshot = false)
        }
    }

    private class FakeConfluenceConnector(
        private val config: ConfluenceConnectorConfig,
    ) : SourceConnector {
        override val connectorType = "confluence"

        override suspend fun discoverSources(): List<SourceDescriptor> = config.spaceKeys.sorted().map { spaceKey ->
            SourceDescriptor(
                id = "confluence:${config.siteId}:space:$spaceKey",
                connectorType = connectorType,
                displayName = "${config.siteName} / $spaceKey",
                projectIds = config.projectIds,
                location = config.baseUrl?.let { "$it/wiki/spaces/$spaceKey" },
                metadata = mapOf(
                    "siteId" to config.siteId,
                    "siteName" to config.siteName,
                    "spaceId" to "space-$spaceKey",
                    "spaceKey" to spaceKey,
                    "spaceName" to spaceKey,
                ),
            )
        }

        override suspend fun ingest(
            source: SourceDescriptor,
            checkpoint: ConnectorCheckpoint,
        ): ConnectorBatch = emptyBatch(source, fullSnapshot = true)
    }

    private class FakeJiraConnector(
        private val config: JiraConnectorConfig,
    ) : SourceConnector {
        override val connectorType = "jira"

        override suspend fun discoverSources(): List<SourceDescriptor> = JIRA_PROJECTS
            .filter { (key, id) ->
                (config.projectKeys.isEmpty() || key in config.projectKeys) &&
                    (config.jiraProjectIds.isEmpty() || id in config.jiraProjectIds)
            }
            .map { (key, id) ->
                SourceDescriptor(
                    id = "jira:${config.siteId}:project:$id",
                    connectorType = connectorType,
                    displayName = "${config.siteName} / $key",
                    projectIds = config.projectIds,
                    location = config.baseUrl?.let { "$it/browse/$key" },
                    metadata = mapOf(
                        "siteId" to config.siteId,
                        "siteName" to config.siteName,
                        "projectId" to id,
                        "projectKey" to key,
                        "projectName" to key,
                    ),
                )
            }

        override suspend fun ingest(
            source: SourceDescriptor,
            checkpoint: ConnectorCheckpoint,
        ): ConnectorBatch = emptyBatch(source, fullSnapshot = true)
    }

    private companion object {
        val TEST_CONNECTOR_SECURITY = ConnectorSecuritySettings(
            allowedSecretReferences = setOf(
                "ACME_SLACK_BOT_TOKEN",
                "ATLASSIAN_API_TOKEN",
                "ATLASSIAN_TOKEN",
                "ATLASSIAN_USER",
                "ATLASSIAN_USER_EMAIL",
                "SLACK_TOKEN",
            ),
            allowedConfluenceHosts = setOf("acme.atlassian.net"),
            allowedJiraHosts = setOf("acme.atlassian.net"),
            allowedSlackWorkspaceHosts = setOf("acme.slack.com"),
        )

        val JIRA_PROJECTS = linkedMapOf(
            "ENG" to "10001",
            "OPS" to "10002",
        )

        fun admin(userId: String) = RequestPrincipal(
            userId = userId,
            roleIds = setOf("knowledge-admin"),
        )

        fun emptyBatch(source: SourceDescriptor, fullSnapshot: Boolean) = ConnectorBatch(
            source = source,
            documents = emptyList(),
            tombstones = emptyList(),
            checkpoint = ConnectorCheckpoint(cursor = "synced"),
            fullSnapshot = fullSnapshot,
        )
    }
}

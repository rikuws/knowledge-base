package io.knowledgebase.connectors.jira

import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.NormalizedDocumentKind
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JiraConnectorTest {
    @Test
    fun `discovers immutable project source and reconciles unrestricted issues and comments`() = runBlocking {
        val transport = FakeJiraTransport()
        val connector = JiraConnector(
            config = JiraConnectorConfig(
                siteId = "site-1",
                siteName = "Acme Jira",
                projectIds = setOf("knowledge-project"),
                projectKeys = setOf("ENG"),
                baseUrl = "https://acme.atlassian.net",
                pageSize = 2,
            ),
            transport = transport,
            clock = Clock.fixed(Instant.parse("2026-07-20T10:00:00Z"), ZoneOffset.UTC),
        )

        val source = connector.discoverSources().single()
        assertEquals("jira:site-1:project:10000", source.id)
        assertEquals("10000", source.metadata["projectId"])
        assertEquals("ENG", source.metadata["projectKey"])
        assertEquals(setOf("knowledge-project"), source.projectIds)

        val first = connector.ingest(source)

        assertTrue(first.fullSnapshot)
        assertEquals(listOf("project = 10000 ORDER BY id ASC", "project = 10000 ORDER BY id ASC"), transport.jqls)
        assertEquals(2, first.documents.size)
        assertEquals(listOf("jira_restricted_issues_skipped:1", "jira_restricted_comments_skipped:1"), first.warnings)
        val incident = first.documents.single { it.externalId == "issue:20001" }
        assertEquals(NormalizedDocumentKind.ISSUE, incident.kind)
        assertEquals("ENG-7: Login fails", incident.title)
        assertEquals("text/markdown", incident.mimeType)
        assertEquals("https://acme.atlassian.net/browse/ENG-7", incident.uri)
        assertEquals("2026-07-20T08:00:00Z", incident.sourceModifiedAt)
        assertEquals("Ada", incident.metadata["assigneeName"])
        assertEquals("bug,identity", incident.metadata["tags"])
        assertTrue(incident.content.contains("## Description"))
        assertTrue(incident.content.contains("Session cookie is rejected."))
        assertTrue(incident.content.contains("Visible diagnosis."))
        assertFalse(incident.content.contains("Restricted note"))

        transport.secondSnapshot = true
        transport.jqls.clear()
        val second = connector.ingest(source, first.checkpoint)

        assertTrue(second.documents.isEmpty())
        assertEquals(listOf("issue:20003"), second.tombstones.map { it.externalId })
        assertFalse(second.checkpoint.documentExternalIds.values.contains("issue:20003"))
    }

    @Test
    fun `persisted project discovery follows immutable id across key rename`() = runBlocking {
        val transport = FakeJiraTransport(projectKey = "PLATFORM")
        val connector = JiraConnector(
            JiraConnectorConfig(
                siteId = "site-1",
                siteName = "Acme Jira",
                jiraProjectIds = setOf("10000"),
            ),
            transport,
        )

        val source = connector.discoverSources().single()

        assertEquals("jira:site-1:project:10000", source.id)
        assertEquals("PLATFORM", source.metadata["projectKey"])
    }

    @Test
    fun `unavailable persisted project fails discovery before ingest can publish an empty snapshot`() = runBlocking {
        val transport = FakeJiraTransport(includeConfiguredProject = false)
        val connector = JiraConnector(
            JiraConnectorConfig(
                siteId = "site-1",
                siteName = "Acme Jira",
                jiraProjectIds = setOf("10000"),
            ),
            transport,
        )

        assertFailsWith<ConnectorException> { connector.discoverSources() }
        assertEquals(0, transport.issueSearchCalls)
        assertEquals(0, transport.commentCalls)
    }

    @Test
    fun `missing tombstone external id fails a malformed checkpoint closed`() = runBlocking {
        val transport = FakeJiraTransport()
        val connector = JiraConnector(
            JiraConnectorConfig(
                siteId = "site-1",
                siteName = "Acme Jira",
                projectKeys = setOf("ENG"),
            ),
            transport,
        )
        val source = connector.discoverSources().single()
        val first = connector.ingest(source)
        transport.emptySnapshot = true
        val malformed = ConnectorCheckpoint(
            cursor = first.checkpoint.cursor,
            documentHashes = first.checkpoint.documentHashes,
            documentExternalIds = emptyMap(),
        )

        assertFailsWith<ConnectorException> { connector.ingest(source, malformed) }
    }

    @Test
    fun `repeated opaque pagination cursor fails without an unbounded loop`() = runBlocking {
        val transport = object : JiraTransport {
            override suspend fun listProjects(pageCursor: String?, limit: Int): JiraPage<JiraProject> =
                JiraPage(emptyList(), "same-cursor")

            override suspend fun searchIssues(jql: String, pageCursor: String?, limit: Int) = JiraPage<JiraIssue>(emptyList())

            override suspend fun listComments(issueId: String, pageCursor: String?, limit: Int) =
                JiraPage<JiraComment>(emptyList())
        }
        val connector = JiraConnector(
            JiraConnectorConfig("site-1", "Acme Jira", projectKeys = setOf("ENG")),
            transport,
        )

        assertFailsWith<ConnectorException> { connector.discoverSources() }
    }

    private class FakeJiraTransport(
        private val projectKey: String = "ENG",
        private val includeConfiguredProject: Boolean = true,
    ) : JiraTransport {
        val jqls = mutableListOf<String>()
        var issueSearchCalls = 0
        var commentCalls = 0
        var secondSnapshot = false
        var emptySnapshot = false

        override suspend fun listProjects(pageCursor: String?, limit: Int): JiraPage<JiraProject> {
            if (!includeConfiguredProject) return JiraPage(listOf(JiraProject("99999", "OTHER", "Other")))
            return JiraPage(
                listOf(JiraProject("10000", projectKey, "Engineering", "Engineering delivery")),
            )
        }

        override suspend fun searchIssues(jql: String, pageCursor: String?, limit: Int): JiraPage<JiraIssue> {
            issueSearchCalls++
            jqls += jql
            if (emptySnapshot) return JiraPage(emptyList())
            val incident = issue(
                id = "20001",
                key = "ENG-7",
                summary = "Login fails",
                description = "Session cookie is rejected.",
                updatedAt = "2026-07-20T10:00:00+02:00",
            )
            if (secondSnapshot) return JiraPage(listOf(incident))
            return when (pageCursor) {
                null -> JiraPage(
                    listOf(
                        incident,
                        issue(
                            id = "20002",
                            key = "ENG-8",
                            summary = "Restricted investigation",
                            securityRestricted = true,
                        ),
                    ),
                    "issues-next",
                )
                "issues-next" -> JiraPage(
                    listOf(issue(id = "20003", key = "ENG-9", summary = "Refresh documentation")),
                )
                else -> error("Unexpected issue cursor")
            }
        }

        override suspend fun listComments(issueId: String, pageCursor: String?, limit: Int): JiraPage<JiraComment> {
            commentCalls++
            if (issueId == "20003") return JiraPage(emptyList())
            return when (pageCursor) {
                null -> JiraPage(
                    listOf(
                        JiraComment(
                            id = "30001",
                            body = "Visible diagnosis.",
                            author = JiraPerson("user-1", "Grace"),
                            createdAt = "2026-07-20T07:30:00Z",
                            updatedAt = "2026-07-20T08:00:00Z",
                        ),
                        JiraComment(
                            id = "30002",
                            body = "Restricted note",
                            visibilityRestricted = true,
                            createdAt = "2026-07-20T07:35:00Z",
                        ),
                    ),
                    "comments-next",
                )
                "comments-next" -> JiraPage(emptyList())
                else -> error("Unexpected comment cursor")
            }
        }

        private fun issue(
            id: String,
            key: String,
            summary: String,
            description: String = "Description",
            updatedAt: String = "2026-07-19T12:00:00Z",
            securityRestricted: Boolean = false,
        ) = JiraIssue(
            id = id,
            key = key,
            projectId = "10000",
            projectKey = projectKey,
            summary = summary,
            description = description,
            issueType = JiraNamedValue("10001", "Bug"),
            status = JiraNamedValue("1", "Open"),
            priority = JiraNamedValue("2", "High"),
            labels = setOf("identity"),
            components = setOf("bug"),
            assignee = JiraPerson("user-2", "Ada"),
            reporter = JiraPerson("user-3", "Linus"),
            createdAt = "2026-07-18T12:00:00Z",
            updatedAt = updatedAt,
            securityRestricted = securityRestricted,
        )
    }
}

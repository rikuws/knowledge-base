package io.knowledgebase.connectors.jira

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.knowledgebase.connectors.BasicSecretAuthorization
import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.ConnectorFailureCode
import io.knowledgebase.connectors.ConnectorFailureStatusClass
import io.knowledgebase.connectors.ConnectorHttpClient
import io.knowledgebase.connectors.ConnectorHttpClientConfig
import io.knowledgebase.connectors.EnvironmentSecretProvider
import io.knowledgebase.connectors.SecretReference
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JiraApiTransportTest {
    @Test
    fun `maps Jira v3 projects issues ADF and paginated comments with secret-provider auth`() = runBlocking {
        val authorizations = mutableListOf<String?>()
        val issueBodies = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rest/api/3/project/search") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val startAt = exchange.queryParameters()["startAt"]?.toIntOrNull() ?: 0
            if (startAt == 0) {
                exchange.respond(
                    """{
                        "values":[{"id":"10000","key":"ENG","name":"Engineering","description":"Delivery"}],
                        "startAt":0,"maxResults":1,"total":2,"isLast":false,
                        "nextPage":"/rest/api/3/project/search?startAt=1&maxResults=1"
                    }""".trimIndent(),
                )
            } else {
                exchange.respond(
                    """{
                        "values":[{"id":"10001","key":"OPS","name":"Operations"}],
                        "startAt":1,"maxResults":1,"total":2,"isLast":true
                    }""".trimIndent(),
                )
            }
        }
        server.createContext("/rest/api/3/search/jql") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val body = exchange.requestBody.bufferedReader().use { it.readText() }
            issueBodies += body
            if (body.contains("issue-page-2")) {
                exchange.respond("""{"issues":[],"isLast":true}""")
            } else {
                exchange.respond(
                    """{
                        "issues":[{
                            "id":"20001","key":"ENG-7",
                            "fields":{
                                "project":{"id":"10000","key":"ENG"},
                                "summary":"Login *fails*",
                                "description":{"type":"doc","version":1,"content":[
                                    {"type":"heading","attrs":{"level":2},"content":[{"type":"text","text":"Diagnosis"}]},
                                    {"type":"paragraph","content":[
                                        {"type":"text","text":"Cookie ","marks":[]},
                                        {"type":"text","text":"broken","marks":[{"type":"strong"}]},
                                        {"type":"text","text":" unsafe","marks":[{"type":"link","attrs":{"href":"javascript:alert(1)"}}]}
                                    ]},
                                    {"type":"mediaSingle","content":[{"type":"media","attrs":{"id":"secret-media"}}]}
                                ]},
                                "issuetype":{"id":"1","name":"Bug"},
                                "status":{"id":"2","name":"Open","statusCategory":{"name":"To Do"}},
                                "priority":{"id":"3","name":"High"},
                                "labels":["identity"],
                                "components":[{"id":"4","name":"Gateway"}],
                                "fixVersions":[{"id":"5","name":"2026.8"}],
                                "assignee":{"accountId":"U1","displayName":"Ada"},
                                "reporter":{"accountId":"U2","displayName":"Grace"},
                                "creator":{"accountId":"U3","displayName":"Linus"},
                                "parent":{"id":"20000","key":"ENG-1"},
                                "created":"2026-07-19T10:00:00.000+0300",
                                "updated":"2026-07-20T10:30:00.000+0300",
                                "resolutiondate":null,
                                "security":null
                            }
                        }],
                        "nextPageToken":"issue-page-2","isLast":false
                    }""".trimIndent(),
                )
            }
        }
        server.createContext("/rest/api/3/issue/20001/comment") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val startAt = exchange.queryParameters()["startAt"]?.toIntOrNull() ?: 0
            if (startAt == 0) {
                exchange.respond(
                    """{
                        "comments":[{
                            "id":"30001","author":{"accountId":"U4","displayName":"Margaret"},
                            "created":"2026-07-20T08:00:00Z","updated":"2026-07-20T08:01:00Z",
                            "jsdPublic":true,
                            "body":{"type":"doc","version":1,"content":[{"type":"orderedList","content":[
                                {"type":"listItem","content":[{"type":"paragraph","content":[{"type":"text","text":"Check logs"}]}]}
                            ]}]}
                        }],
                        "startAt":0,"maxResults":1,"total":3
                    }""".trimIndent(),
                )
            } else if (startAt == 1) {
                exchange.respond(
                    """{
                        "comments":[{
                            "id":"30002","body":{"type":"doc","version":1,"content":[
                                {"type":"paragraph","content":[{"type":"text","text":"Internal service note"}]}
                            ]},
                            "jsdPublic":false
                        }],
                        "startAt":1,"maxResults":1,"total":3
                    }""".trimIndent(),
                )
            } else {
                exchange.respond(
                    """{
                        "comments":[{
                            "id":"30003","body":{"type":"doc","version":1,"content":[
                                {"type":"paragraph","content":[{"type":"text","text":"Role note"}]}
                            ]},
                            "visibility":{"type":"role","value":"Administrators"}
                        }],
                        "startAt":2,"maxResults":1,"total":3
                    }""".trimIndent(),
                )
            }
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = transport(client, server)

            val projectsOne = transport.listProjects(null, 1)
            val projectsTwo = transport.listProjects(assertNotNull(projectsOne.nextPageCursor), 1)
            val issuesOne = transport.searchIssues("project = 10000 ORDER BY id ASC", null, 1)
            val issuesTwo = transport.searchIssues(
                "project = 10000 ORDER BY id ASC",
                assertNotNull(issuesOne.nextPageCursor),
                1,
            )
            val commentsOne = transport.listComments("20001", null, 1)
            val commentsTwo = transport.listComments("20001", assertNotNull(commentsOne.nextPageCursor), 1)
            val commentsThree = transport.listComments("20001", assertNotNull(commentsTwo.nextPageCursor), 1)

            assertEquals("Engineering", projectsOne.items.single().name)
            assertEquals("Operations", projectsTwo.items.single().name)
            val issue = issuesOne.items.single()
            assertEquals("2026-07-20T07:30:00Z", issue.updatedAt)
            assertEquals("To Do", issue.statusCategory)
            assertEquals("Ada", issue.assignee?.displayName)
            assertTrue(issue.description.contains("## Diagnosis"))
            assertTrue(issue.description.contains("**broken**"))
            assertTrue(issue.description.contains("unsafe"))
            assertFalse(issue.description.contains("javascript:"))
            assertTrue(issue.description.contains("[Media omitted]"))
            assertTrue(issuesTwo.items.isEmpty())
            assertTrue(issueBodies.first().contains("project = 10000 ORDER BY id ASC"))
            assertTrue(issueBodies.first().contains("\"security\""))
            assertTrue(issueBodies.last().contains("\"nextPageToken\":\"issue-page-2\""))
            assertTrue(commentsOne.items.single().body.contains("1. Check logs"))
            assertFalse(commentsOne.items.single().visibilityRestricted)
            assertTrue(commentsTwo.items.single().visibilityRestricted)
            assertTrue(commentsThree.items.single().visibilityRestricted)
            val expected = "Basic " + Base64.getEncoder()
                .encodeToString("agent@example.com:test-token".toByteArray())
            assertTrue(authorizations.isNotEmpty())
            assertTrue(authorizations.all { it == expected })

            assertFailsWith<IllegalArgumentException> {
                transport.searchIssues("project = 10000", projectsOne.nextPageCursor, 1)
            }
            assertFailsWith<IllegalArgumentException> {
                transport.listComments("not-an-id", null, 1)
            }
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `retries bounded rate limits and transient failures without exposing response content`() = runBlocking {
        val attempts = AtomicInteger()
        val delays = mutableListOf<Long>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rest/api/3/project/search") { exchange ->
            when (attempts.incrementAndGet()) {
                1 -> {
                    exchange.responseHeaders.add("Retry-After", "0")
                    exchange.respond("raw-secret-error", status = 429, contentType = "text/plain")
                }
                2 -> exchange.respond("transient-secret-error", status = 500, contentType = "text/plain")
                else -> exchange.respond("""{"values":[],"startAt":0,"maxResults":1,"total":0,"isLast":true}""")
            }
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = JiraApiTransport(
                client,
                { "Basic test" },
                JiraApiTransportConfig(
                    "http://127.0.0.1:${server.address.port}",
                    maximumRetries = 2,
                    initialRetryDelayMillis = 1,
                ),
                retryDelay = { delays += it },
            )

            assertTrue(transport.listProjects(null, 1).items.isEmpty())
            assertEquals(3, attempts.get())
            assertEquals(listOf(0L, 2L), delays)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `honors and clamps Retry-After HTTP dates using the injected clock`() = runBlocking {
        val attempts = AtomicInteger()
        val delays = mutableListOf<Long>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rest/api/3/project/search") { exchange ->
            if (attempts.incrementAndGet() == 1) {
                exchange.responseHeaders.add("Retry-After", "Mon, 20 Jul 2026 00:02:00 GMT")
                exchange.respond("sensitive-server-body", status = 599, contentType = "text/plain")
            } else {
                exchange.respond("""{"values":[],"startAt":0,"maxResults":1,"total":0,"isLast":true}""")
            }
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = JiraApiTransport(
                client = client,
                authorization = { "Basic test" },
                config = JiraApiTransportConfig(
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    maximumRetries = 1,
                    initialRetryDelayMillis = 1,
                    maximumRetryAfterSeconds = 3,
                ),
                clock = Clock.fixed(Instant.parse("2026-07-20T00:00:00Z"), ZoneOffset.UTC),
                retryDelay = { delays += it },
            )

            assertTrue(transport.listProjects(null, 1).items.isEmpty())
            assertEquals(listOf(3_000L), delays)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `classifies HTTP status families without response data`() = runBlocking {
        val status = AtomicInteger(401)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rest/api/3/project/search") { exchange ->
            exchange.respond("sensitive-upstream-response", status = status.get(), contentType = "text/plain")
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = transport(client, server)
            val cases = listOf(
                401 to ConnectorFailureCode.HTTP_AUTHENTICATION,
                403 to ConnectorFailureCode.HTTP_AUTHORIZATION,
                429 to ConnectorFailureCode.HTTP_RATE_LIMIT,
                302 to ConnectorFailureCode.HTTP_REDIRECT,
                400 to ConnectorFailureCode.HTTP_CLIENT_ERROR,
                503 to ConnectorFailureCode.HTTP_SERVER_ERROR,
                600 to ConnectorFailureCode.HTTP_PROTOCOL_ERROR,
            )
            cases.forEach { (httpStatus, expectedCode) ->
                status.set(httpStatus)
                val failure = assertFailsWith<ConnectorException> { transport.listProjects(null, 1) }
                assertEquals(expectedCode, failure.failureCode)
                assertEquals(expectedCode.statusClass, failure.failureStatusClass)
                assertFalse(failure.message.orEmpty().contains("sensitive-upstream-response"))
                assertFalse(failure.message.orEmpty().contains(server.address.port.toString()))
                assertNull(failure.cause)
            }
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `rejects HTTP errors malformed bodies and missing enhanced-search cursors`() = runBlocking {
        val mode = AtomicInteger(0)
        val searchMode = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rest/api/3/project/search") { exchange ->
            when (mode.get()) {
                0 -> exchange.respond("upstream-secret", status = 401, contentType = "text/plain")
                else -> exchange.respond("""{"values":[{"id":"not-numeric","key":"ENG","name":"Engineering"}],"total":1,"isLast":true}""")
            }
        }
        server.createContext("/rest/api/3/search/jql") { exchange ->
            when (searchMode.get()) {
                0 -> exchange.respond("""{"issues":[],"isLast":false}""")
                1 -> exchange.respond(
                    """{"issues":[],"isLast":true,"warningMessages":["sensitive truncation detail"]}""",
                )
                else -> exchange.respond(
                    """{"issues":[],"isLast":true,"warnings":[{"message":"alternate sensitive warning"}]}""",
                )
            }
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = transport(client, server)
            val unauthorized = assertFailsWith<ConnectorException> { transport.listProjects(null, 1) }
            assertEquals(ConnectorFailureCode.HTTP_AUTHENTICATION, unauthorized.failureCode)
            assertEquals(ConnectorFailureStatusClass.AUTHENTICATION, unauthorized.failureStatusClass)
            assertFalse(unauthorized.message.orEmpty().contains("upstream-secret"))

            mode.set(1)
            val malformedProject = assertFailsWith<ConnectorException> { transport.listProjects(null, 1) }
            assertEquals(ConnectorFailureCode.RESPONSE_INVALID, malformedProject.failureCode)
            val missingCursor = assertFailsWith<ConnectorException> {
                transport.searchIssues("project = 10000", null, 1)
            }
            assertEquals(ConnectorFailureCode.RESPONSE_INVALID, missingCursor.failureCode)
            searchMode.set(1)
            val warningMessages = assertFailsWith<ConnectorException> {
                transport.searchIssues("project = 10000", null, 1)
            }
            assertEquals(ConnectorFailureCode.RESPONSE_INVALID, warningMessages.failureCode)
            assertFalse(warningMessages.message.orEmpty().contains("sensitive truncation detail"))
            searchMode.set(2)
            val warnings = assertFailsWith<ConnectorException> {
                transport.searchIssues("project = 10000", null, 1)
            }
            assertEquals(ConnectorFailureCode.RESPONSE_INVALID, warnings.failureCode)
            assertFalse(warnings.message.orEmpty().contains("alternate sensitive warning"))
            assertFailsWith<IllegalArgumentException> {
                transport.searchIssues("project = 10000", "token:not-base64!!", 1)
            }
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `classifies unavailable and timed out transports and preserves cancellation`() = runBlocking {
        val unavailablePort = ServerSocket(0).use { it.localPort }
        val client = ConnectorHttpClient.create(
            ConnectorHttpClientConfig(
                connectTimeoutMillis = 25,
                requestTimeoutMillis = 25,
                socketTimeoutMillis = 25,
            ),
        )
        try {
            val unavailableDelays = mutableListOf<Long>()
            val unavailable = JiraApiTransport(
                client = client,
                authorization = { "Basic test" },
                config = JiraApiTransportConfig(
                    baseUrl = "http://127.0.0.1:$unavailablePort",
                    maximumRetries = 1,
                    initialRetryDelayMillis = 1,
                    connectTimeoutMillis = 25,
                    requestTimeoutMillis = 25,
                    socketTimeoutMillis = 25,
                ),
                retryDelay = { unavailableDelays += it },
            )
            val unavailableFailure = assertFailsWith<ConnectorException> { unavailable.listProjects(null, 1) }
            assertEquals(listOf(1L), unavailableDelays)
            assertEquals(ConnectorFailureCode.TRANSPORT_UNAVAILABLE, unavailableFailure.failureCode)
            assertNull(unavailableFailure.cause)

            val executor = Executors.newCachedThreadPool()
            val timeoutAttempts = AtomicInteger()
            val timeoutServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            timeoutServer.executor = executor
            timeoutServer.createContext("/rest/api/3/project/search") { exchange ->
                timeoutAttempts.incrementAndGet()
                Thread.sleep(200)
                runCatching {
                    exchange.respond("""{"values":[],"startAt":0,"maxResults":1,"total":0,"isLast":true}""")
                }
                exchange.close()
            }
            timeoutServer.start()
            try {
                val timeoutDelays = mutableListOf<Long>()
                val timedOut = JiraApiTransport(
                    client = client,
                    authorization = { "Basic test" },
                    config = JiraApiTransportConfig(
                        baseUrl = "http://127.0.0.1:${timeoutServer.address.port}",
                        maximumRetries = 1,
                        initialRetryDelayMillis = 1,
                        connectTimeoutMillis = 25,
                        requestTimeoutMillis = 25,
                        socketTimeoutMillis = 25,
                    ),
                    retryDelay = { timeoutDelays += it },
                )
                val timeoutFailure = assertFailsWith<ConnectorException> { timedOut.listProjects(null, 1) }
                assertEquals(2, timeoutAttempts.get())
                assertEquals(listOf(1L), timeoutDelays)
                assertEquals(ConnectorFailureCode.TRANSPORT_TIMEOUT, timeoutFailure.failureCode)
                assertNull(timeoutFailure.cause)
            } finally {
                timeoutServer.stop(0)
                executor.shutdownNow()
            }

            val cancellationAttempts = AtomicInteger()
            val cancellationServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            cancellationServer.createContext("/rest/api/3/project/search") { exchange ->
                cancellationAttempts.incrementAndGet()
                exchange.respond("temporary", status = 503, contentType = "text/plain")
            }
            cancellationServer.start()
            try {
                val cancelled = JiraApiTransport(
                    client = client,
                    authorization = { "Basic test" },
                    config = JiraApiTransportConfig(
                        baseUrl = "http://127.0.0.1:${cancellationServer.address.port}",
                        maximumRetries = 1,
                        initialRetryDelayMillis = 1,
                        connectTimeoutMillis = 25,
                        requestTimeoutMillis = 25,
                        socketTimeoutMillis = 25,
                    ),
                    retryDelay = { throw CancellationException("test cancellation") },
                )
                assertFailsWith<CancellationException> { cancelled.listProjects(null, 1) }
                assertEquals(1, cancellationAttempts.get())
            } finally {
                cancellationServer.stop(0)
            }
        } finally {
            client.close()
        }
    }

    private fun transport(client: io.ktor.client.HttpClient, server: HttpServer): JiraApiTransport {
        val secrets = EnvironmentSecretProvider { name ->
            when (name) {
                "ATLASSIAN_USER" -> "agent@example.com"
                "ATLASSIAN_TOKEN" -> "test-token"
                else -> null
            }
        }
        return JiraApiTransport(
            client,
            BasicSecretAuthorization(
                secrets,
                SecretReference("ATLASSIAN_USER"),
                SecretReference("ATLASSIAN_TOKEN"),
            ),
            JiraApiTransportConfig(
                "http://127.0.0.1:${server.address.port}",
                maximumRetries = 0,
            ),
        )
    }

    private fun HttpExchange.queryParameters(): Map<String, String> =
        requestURI.rawQuery.orEmpty().split('&').filter(String::isNotBlank).associate { component ->
            val parts = component.split('=', limit = 2)
            URLDecoder.decode(parts[0], StandardCharsets.UTF_8) to
                URLDecoder.decode(parts.getOrElse(1) { "" }, StandardCharsets.UTF_8)
        }

    private fun HttpExchange.respond(
        body: String,
        status: Int = 200,
        contentType: String = "application/json",
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        responseHeaders.add("Content-Type", contentType)
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}

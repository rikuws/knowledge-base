package io.knowledgebase.connectors.confluence

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.knowledgebase.connectors.BasicSecretAuthorization
import io.knowledgebase.connectors.ConnectorHttpClient
import io.knowledgebase.connectors.ConnectorHttpClientConfig
import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.ConnectorFailureCode
import io.knowledgebase.connectors.ConnectorFailureStatusClass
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

class ConfluenceApiTransportTest {
    @Test
    fun `maps spaces and CQL pages with opaque pagination and secret-provider auth`() = runBlocking {
        val queries = mutableListOf<Map<String, String>>()
        val paths = mutableListOf<String>()
        val authorizations = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/wiki/api/v2/spaces") { exchange ->
            paths += exchange.requestURI.path
            val query = exchange.queryParameters()
            queries += query
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val next = if (query["cursor"] == null) ",\"_links\":{\"next\":\"/wiki/api/v2/spaces?cursor=space-next\"}" else ""
            exchange.respond("""{
                "results":[{"id":"1","key":"ENG","name":"Engineering","status":"current","_links":{"webui":"/wiki/spaces/ENG"}}]
                $next
            }""".trimIndent())
        }
        server.createContext("/wiki/rest/api/content/search") { exchange ->
            paths += exchange.requestURI.path
            val query = exchange.queryParameters()
            queries += query
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val next = if (query["start"] == null) ",\"_links\":{\"next\":\"/wiki/rest/api/content/search?start=25\"}" else ""
            exchange.respond("""{
                "results":[{
                    "id":"100","type":"page","status":"current","title":"Architecture",
                    "space":{"key":"ENG"},
                    "ancestors":[{"id":"10"}],
                    "body":{"storage":{"value":"<p>Current</p>","representation":"storage"}},
                    "version":{"number":3,"when":"2026-07-18T08:00:00Z","by":{"accountId":"U1"}},
                    "history":{"createdDate":"2026-01-01T00:00:00Z"},
                    "metadata":{"labels":{"results":[{"name":"architecture"}]}},
                    "_links":{"webui":"/wiki/pages/100"}
                }]
                $next
            }""".trimIndent())
        }
        server.createContext("/wiki/rest/api/content/") { exchange ->
            paths += exchange.requestURI.path
            val query = exchange.queryParameters()
            queries += query
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val restricted = exchange.requestURI.path.contains("/content/100/")
            val groupResults = if (restricted) """[{"id":"restricted-group"}]""" else "[]"
            val groupSize = if (restricted) 1 else 0
            exchange.respond("""{
                "operation":"read",
                "restrictions":{
                    "user":{"results":[],"size":0,"totalSize":0},
                    "group":{"results":$groupResults,"size":$groupSize}
                }
            }""".trimIndent())
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val secrets = EnvironmentSecretProvider { name ->
                when (name) {
                    "ATLASSIAN_USER" -> "agent@example.com"
                    "ATLASSIAN_TOKEN" -> "test-token"
                    else -> null
                }
            }
            val transport = ConfluenceApiTransport(
                client,
                BasicSecretAuthorization(
                    secrets,
                    SecretReference("ATLASSIAN_USER"),
                    SecretReference("ATLASSIAN_TOKEN"),
                ),
                ConfluenceApiTransportConfig("http://127.0.0.1:${server.address.port}"),
            )

            val spacesOne = transport.listSpaces(null, 10)
            transport.listSpaces(assertNotNull(spacesOne.nextPageCursor), 10)
            val contentOne = transport.searchContent("space = \"ENG\"", null, 250)
            transport.searchContent("space = \"ENG\"", assertNotNull(contentOne.nextPageCursor), 250)
            assertTrue(transport.hasReadRestrictions("100"))
            assertFalse(transport.hasReadRestrictions("101"))

            assertEquals("Engineering", spacesOne.items.single().name)
            val page = contentOne.items.single()
            assertEquals(3, page.version.number)
            assertEquals("U1", page.version.authorId)
            assertEquals(setOf("architecture"), page.labels)
            assertEquals(listOf("10"), page.ancestorIds)
            assertTrue(queries.any { it["cursor"] == "space-next" })
            assertTrue(queries.any { it["start"] == "25" })
            assertTrue(queries.any { it["cql"] == "space = \"ENG\"" })
            assertTrue(queries.filter { it["cql"] != null }.all { it["limit"] == "50" })
            assertTrue(queries.filter { it["cql"] != null }.all {
                it["expand"] == "space,ancestors,body.storage,version,history,metadata.labels"
            })
            assertTrue(queries.filter { it["expand"]?.startsWith("restrictions.") == true }.all {
                it["expand"] == "restrictions.user,restrictions.group" && it["limit"] == "1"
            })
            assertTrue(paths.contains("/wiki/rest/api/content/100/restriction/byOperation/read"))
            assertTrue(paths.contains("/wiki/rest/api/content/101/restriction/byOperation/read"))
            val expected = "Basic " + Base64.getEncoder().encodeToString("agent@example.com:test-token".toByteArray())
            assertTrue(authorizations.all { it == expected })
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `retries rate limits and transient server failures with bounded delays`() = runBlocking {
        val attempts = AtomicInteger()
        val delays = mutableListOf<Long>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/wiki/api/v2/spaces") { exchange ->
            when (attempts.incrementAndGet()) {
                1 -> {
                    exchange.responseHeaders.add("Retry-After", "2")
                    exchange.respond("sensitive-rate-limit-body", status = 429, contentType = "text/plain")
                }
                2 -> exchange.respond("sensitive-server-body", status = 502, contentType = "text/plain")
                else -> exchange.respond("""{"results":[]}""")
            }
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = ConfluenceApiTransport(
                client = client,
                authorization = { "Basic test" },
                config = ConfluenceApiTransportConfig(
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    maximumRetries = 2,
                    initialRetryDelayMillis = 25,
                ),
                retryDelay = { delays += it },
            )

            assertTrue(transport.listSpaces(null, 1).items.isEmpty())
            assertEquals(3, attempts.get())
            assertEquals(listOf(2_000L, 50L), delays)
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
        server.createContext("/wiki/api/v2/spaces") { exchange ->
            if (attempts.incrementAndGet() == 1) {
                exchange.responseHeaders.add("Retry-After", "Mon, 20 Jul 2026 00:02:00 GMT")
                exchange.respond("sensitive-server-body", status = 503, contentType = "text/plain")
            } else {
                exchange.respond("""{"results":[]}""")
            }
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = ConfluenceApiTransport(
                client = client,
                authorization = { "Basic test" },
                config = ConfluenceApiTransportConfig(
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    maximumRetries = 1,
                    initialRetryDelayMillis = 1,
                    maximumRetryAfterSeconds = 3,
                ),
                clock = Clock.fixed(Instant.parse("2026-07-20T00:00:00Z"), ZoneOffset.UTC),
                retryDelay = { delays += it },
            )

            assertTrue(transport.listSpaces(null, 1).items.isEmpty())
            assertEquals(listOf(3_000L), delays)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `exhausts retries with content-free HTTP classification`() = runBlocking {
        val attempts = AtomicInteger()
        val delays = mutableListOf<Long>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/wiki/api/v2/spaces") { exchange ->
            attempts.incrementAndGet()
            exchange.respond("sensitive-upstream-response", status = 503, contentType = "text/plain")
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = ConfluenceApiTransport(
                client = client,
                authorization = { "Basic test" },
                config = ConfluenceApiTransportConfig(
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    maximumRetries = 2,
                    initialRetryDelayMillis = 1,
                ),
                retryDelay = { delays += it },
            )

            val failure = assertFailsWith<ConnectorException> { transport.listSpaces(null, 1) }
            assertEquals(3, attempts.get())
            assertEquals(listOf(1L, 2L), delays)
            assertEquals(ConnectorFailureCode.HTTP_SERVER_ERROR, failure.failureCode)
            assertEquals(ConnectorFailureStatusClass.SERVER_ERROR, failure.failureStatusClass)
            assertFalse(failure.message.orEmpty().contains("sensitive-upstream-response"))
            assertFalse(failure.message.orEmpty().contains(server.address.port.toString()))
            assertNull(failure.cause)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `retries transport failures and preserves cancellation during backoff`() = runBlocking {
        val unavailablePort = ServerSocket(0).use { it.localPort }
        val transportDelays = mutableListOf<Long>()
        val client = ConnectorHttpClient.create(
            ConnectorHttpClientConfig(
                connectTimeoutMillis = 100,
                requestTimeoutMillis = 250,
                socketTimeoutMillis = 250,
            ),
        )
        try {
            val unavailable = ConfluenceApiTransport(
                client = client,
                authorization = { "Basic test" },
                config = ConfluenceApiTransportConfig(
                    baseUrl = "http://127.0.0.1:$unavailablePort",
                    maximumRetries = 2,
                    initialRetryDelayMillis = 1,
                    connectTimeoutMillis = 100,
                    requestTimeoutMillis = 250,
                    socketTimeoutMillis = 250,
                ),
                retryDelay = { transportDelays += it },
            )
            val unavailableFailure = assertFailsWith<ConnectorException> { unavailable.listSpaces(null, 1) }
            assertEquals(listOf(1L, 2L), transportDelays)
            assertEquals(ConnectorFailureCode.TRANSPORT_UNAVAILABLE, unavailableFailure.failureCode)
            assertNull(unavailableFailure.cause)

            val cancellationServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val attempts = AtomicInteger()
            cancellationServer.createContext("/wiki/api/v2/spaces") { exchange ->
                attempts.incrementAndGet()
                exchange.respond("temporary", status = 503, contentType = "text/plain")
            }
            cancellationServer.start()
            try {
                val cancelled = ConfluenceApiTransport(
                    client = client,
                    authorization = { "Basic test" },
                    config = ConfluenceApiTransportConfig(
                        baseUrl = "http://127.0.0.1:${cancellationServer.address.port}",
                        maximumRetries = 2,
                        initialRetryDelayMillis = 1,
                    ),
                    retryDelay = { throw CancellationException("test cancellation") },
                )
                assertFailsWith<CancellationException> { cancelled.listSpaces(null, 1) }
                assertEquals(1, attempts.get())
            } finally {
                cancellationServer.stop(0)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `times out stalled responses and retries within the configured bound`() = runBlocking {
        val attempts = AtomicInteger()
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/wiki/api/v2/spaces") { exchange ->
            attempts.incrementAndGet()
            Thread.sleep(200)
            runCatching { exchange.respond("""{"results":[]}""") }
            exchange.close()
        }
        server.start()
        val client = ConnectorHttpClient.create(
            ConnectorHttpClientConfig(
                connectTimeoutMillis = 25,
                requestTimeoutMillis = 25,
                socketTimeoutMillis = 25,
            ),
        )
        try {
            val delays = mutableListOf<Long>()
            val transport = ConfluenceApiTransport(
                client = client,
                authorization = { "Basic test" },
                config = ConfluenceApiTransportConfig(
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    maximumRetries = 1,
                    initialRetryDelayMillis = 1,
                    connectTimeoutMillis = 25,
                    requestTimeoutMillis = 25,
                    socketTimeoutMillis = 25,
                ),
                retryDelay = { delays += it },
            )

            val failure = assertFailsWith<ConnectorException> { transport.listSpaces(null, 1) }
            assertEquals(2, attempts.get())
            assertEquals(listOf(1L), delays)
            assertEquals(ConnectorFailureCode.TRANSPORT_TIMEOUT, failure.failureCode)
            assertNull(failure.cause)
        } finally {
            client.close()
            server.stop(0)
            executor.shutdownNow()
        }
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

package io.knowledgebase.connectors.slack

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.knowledgebase.connectors.BearerSecretAuthorization
import io.knowledgebase.connectors.ConnectorHttpClient
import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.ConnectorFailureCode
import io.knowledgebase.connectors.EnvironmentSecretProvider
import io.knowledgebase.connectors.SecretReference
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackApiTransportTest {
    @Test
    fun `maps Slack Web API responses without putting credentials in configuration`() = runBlocking {
        val authorizations = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/auth.test") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            exchange.respond("""{"ok":true,"team_id":"W1","bot_id":"B1"}""")
        }
        server.createContext("/api/conversations.list") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            exchange.respond("""{
                "ok":true,
                "channels":[{
                    "id":"C1",
                    "name":"engineering",
                    "topic":{"value":"Build things"},
                    "is_member":true,
                    "is_private":true
                }],
                "response_metadata":{"next_cursor":"channels-next"}
            }""".trimIndent())
        }
        server.createContext("/api/conversations.info") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            exchange.respond("""{
                "ok":true,
                "channel":{
                    "id":"C1",
                    "name":"engineering",
                    "topic":{"value":"Build things"},
                    "is_member":true,
                    "is_private":true,
                    "is_shared":false,
                    "is_ext_shared":false
                }
            }""".trimIndent())
        }
        server.createContext("/api/conversations.history") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            exchange.respond("""{
                "ok":true,
                "messages":[{"ts":"1700000000.000001","user":"U1","text":"Root"}],
                "response_metadata":{"next_cursor":""}
            }""".trimIndent())
        }
        server.createContext("/api/conversations.replies") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            exchange.respond("""{
                "ok":true,
                "messages":[
                    {"ts":"1700000000.000001","user":"U1","text":"Root"},
                    {
                        "ts":"1700000001.000001",
                        "thread_ts":"1700000000.000001",
                        "user":"U2",
                        "text":"Reply",
                        "reactions":[{"name":"thumbsup","count":2}]
                    }
                ],
                "response_metadata":{"next_cursor":""}
            }""".trimIndent())
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = SlackApiTransport(
                client = client,
                authorization = BearerSecretAuthorization(
                    EnvironmentSecretProvider { name -> if (name == "SLACK_TOKEN") "test-token" else null },
                    SecretReference("SLACK_TOKEN"),
                ),
                config = SlackApiTransportConfig("http://127.0.0.1:${server.address.port}/api"),
            )

            transport.verifyWorkspace("W1")
            val channels = transport.listChannels(null, 100)
            val channel = transport.getChannel("C1")
            val events = transport.listChannelEvents("C1", null, null, 100)
            val thread = transport.fetchThread("C1", "1700000000.000001")

            assertEquals("engineering", channels.items.single().name)
            assertTrue(channels.items.single().isMember)
            assertTrue(channels.items.single().isPrivate)
            assertEquals(channels.items.single(), channel)
            assertEquals("channels-next", channels.nextPageCursor)
            assertEquals("1700000000.000001", events.resumeCursor)
            assertEquals(listOf("Root", "Reply"), thread.map { it.text })
            assertEquals(2, thread.last().reactionCount)
            assertTrue(authorizations.isNotEmpty())
            assertTrue(authorizations.all { it == "Bearer test-token" })
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `retries a rate limit with a bounded Retry-After delay`() = runBlocking {
        val attempts = AtomicInteger()
        val delays = mutableListOf<Long>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/conversations.list") { exchange ->
            if (attempts.incrementAndGet() == 1) {
                exchange.responseHeaders.add("Retry-After", "5")
                exchange.respond("rate limited", status = 429)
            } else {
                exchange.respond("""{"ok":true,"channels":[]}""")
            }
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = SlackApiTransport(
                client = client,
                authorization = BearerSecretAuthorization(
                    EnvironmentSecretProvider { "test-token" },
                    SecretReference("SLACK_TOKEN"),
                ),
                config = SlackApiTransportConfig(
                    apiBaseUrl = "http://127.0.0.1:${server.address.port}/api",
                    maximumRetries = 1,
                    maximumRetryAfterSeconds = 1,
                ),
                retryDelay = delays::add,
            )

            assertTrue(transport.listChannels(null, 100).items.isEmpty())
            assertEquals(2, attempts.get())
            assertEquals(listOf(1_000L), delays)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `retries a transient Slack error envelope returned with HTTP 200`() = runBlocking {
        val attempts = AtomicInteger()
        val delays = mutableListOf<Long>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/conversations.list") { exchange ->
            if (attempts.incrementAndGet() == 1) {
                exchange.respond("""{"ok":false,"error":"ratelimited"}""")
            } else {
                exchange.respond("""{"ok":true,"channels":[]}""")
            }
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = SlackApiTransport(
                client = client,
                authorization = BearerSecretAuthorization(
                    EnvironmentSecretProvider { "test-token" },
                    SecretReference("SLACK_TOKEN"),
                ),
                config = SlackApiTransportConfig(
                    apiBaseUrl = "http://127.0.0.1:${server.address.port}/api",
                    maximumRetries = 1,
                    initialRetryDelayMillis = 17,
                ),
                retryDelay = delays::add,
            )

            assertTrue(transport.listChannels(null, 100).items.isEmpty())
            assertEquals(2, attempts.get())
            assertEquals(listOf(17L), delays)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `rejects credentials for a different workspace without echoing identities`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/auth.test") { exchange ->
            exchange.respond("""{"ok":true,"team_id":"OTHER_WORKSPACE"}""")
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = SlackApiTransport(
                client = client,
                authorization = BearerSecretAuthorization(
                    EnvironmentSecretProvider { "test-token" },
                    SecretReference("SLACK_TOKEN"),
                ),
                config = SlackApiTransportConfig("http://127.0.0.1:${server.address.port}/api"),
            )

            val failure = assertFailsWith<ConnectorException> {
                transport.verifyWorkspace("EXPECTED_WORKSPACE")
            }
            assertEquals(ConnectorFailureCode.HTTP_AUTHORIZATION, failure.failureCode)
            assertFalse("EXPECTED_WORKSPACE" in failure.message.orEmpty())
            assertFalse("OTHER_WORKSPACE" in failure.message.orEmpty())
            assertFalse("test-token" in failure.message.orEmpty())
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `rejects a personal user credential even when it belongs to the workspace`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/auth.test") { exchange ->
            exchange.respond("""{"ok":true,"team_id":"W1","user_id":"U_PERSONAL"}""")
        }
        server.start()
        val client = ConnectorHttpClient.create()
        try {
            val transport = SlackApiTransport(
                client = client,
                authorization = BearerSecretAuthorization(
                    EnvironmentSecretProvider { "personal-token-value" },
                    SecretReference("SLACK_TOKEN"),
                ),
                config = SlackApiTransportConfig("http://127.0.0.1:${server.address.port}/api"),
            )

            val failure = assertFailsWith<ConnectorException> { transport.verifyWorkspace("W1") }

            assertEquals(ConnectorFailureCode.HTTP_AUTHORIZATION, failure.failureCode)
            assertFalse("U_PERSONAL" in failure.message.orEmpty())
            assertFalse("personal-token-value" in failure.message.orEmpty())
        } finally {
            client.close()
            server.stop(0)
        }
    }

    private fun HttpExchange.respond(body: String, status: Int = 200) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}

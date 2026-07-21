package io.knowledgebase.connectors.slack

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.knowledgebase.connectors.BearerSecretAuthorization
import io.knowledgebase.connectors.ConnectorHttpClient
import io.knowledgebase.connectors.EnvironmentSecretProvider
import io.knowledgebase.connectors.SecretReference
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SlackApiTransportTest {
    @Test
    fun `maps Slack Web API responses without putting credentials in configuration`() = runBlocking {
        val authorizations = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/conversations.list") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            exchange.respond("""{
                "ok":true,
                "channels":[{"id":"C1","name":"engineering","topic":{"value":"Build things"}}],
                "response_metadata":{"next_cursor":"channels-next"}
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
                    {"ts":"1700000001.000001","thread_ts":"1700000000.000001","user":"U2","text":"Reply"}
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

            val channels = transport.listChannels(null, 100)
            val events = transport.listChannelEvents("C1", null, null, 100)
            val thread = transport.fetchThread("C1", "1700000000.000001")

            assertEquals("engineering", channels.items.single().name)
            assertEquals("channels-next", channels.nextPageCursor)
            assertEquals("1700000000.000001", events.resumeCursor)
            assertEquals(listOf("Root", "Reply"), thread.map { it.text })
            assertTrue(authorizations.isNotEmpty())
            assertTrue(authorizations.all { it == "Bearer test-token" })
        } finally {
            client.close()
            server.stop(0)
        }
    }

    private fun HttpExchange.respond(body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}

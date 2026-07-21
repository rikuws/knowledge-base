package io.knowledgebase.connectors.slack

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackConnectorTest {
    @Test
    fun `uses per-channel sources deduplicates events and refreshes full threads`() = runBlocking {
        val transport = FakeSlackTransport()
        val connector = SlackConnector(
            config = SlackConnectorConfig(
                workspaceId = "W1",
                workspaceName = "Acme",
                projectIds = setOf("project:chat"),
                workspaceBaseUrl = "https://acme.slack.com",
                pageSize = 2,
            ),
            transport = transport,
            clock = Clock.fixed(Instant.parse("2026-07-18T10:00:00Z"), ZoneOffset.UTC),
        )

        val sources = connector.discoverSources()
        assertEquals(listOf("slack:W1:channel:C1"), sources.map { it.id })
        assertEquals(listOf(null, "channels-next"), transport.channelPageCursors)

        val first = connector.ingest(sources.single())
        assertTrue(first.fullSnapshot)
        assertEquals(3, first.documents.size)
        assertEquals(setOf(ROOT_THREAD, BURST_ONE, BURST_TWO), transport.fetchedThreads.toSet())
        assertEquals(3, transport.fetchedThreads.size)
        val rootThread = first.documents.single { it.metadata["threadTimestamp"] == ROOT_THREAD }
        assertTrue("root message" in rootThread.content)
        assertTrue("reply message" in rootThread.content)
        assertEquals("2", rootThread.metadata["messageCount"])
        assertEquals("slack-resume-2", first.checkpoint.cursor)
        transport.deletedRoot = BURST_ONE
        transport.fetchedThreads.clear()
        val second = connector.ingest(sources.single(), first.checkpoint)
        assertEquals(listOf(ROOT_THREAD, BURST_TWO), transport.fetchedThreads)
        assertTrue(second.fullSnapshot)
        assertEquals(1, second.tombstones.size)
        assertTrue(second.tombstones.single().externalId.endsWith(BURST_ONE))
        assertFalse(second.checkpoint.documentHashes.containsKey(second.tombstones.single().documentId))
        assertEquals(2, second.checkpoint.documentHashes.size)
    }

    private class FakeSlackTransport : SlackTransport {
        val channelPageCursors = mutableListOf<String?>()
        val fetchedThreads = mutableListOf<String>()
        var deletedRoot: String? = null

        override suspend fun listChannels(pageCursor: String?, limit: Int): SlackPage<SlackChannel> {
            channelPageCursors += pageCursor
            return when (pageCursor) {
                null -> SlackPage(listOf(SlackChannel("C1", "engineering")), "channels-next")
                "channels-next" -> SlackPage(listOf(SlackChannel("C2", "archive", isArchived = true)))
                else -> error("Unexpected channel cursor")
            }
        }

        override suspend fun listChannelEvents(
            channelId: String,
            afterCursor: String?,
            pageCursor: String?,
            limit: Int,
        ): SlackEventPage {
            if (deletedRoot != null) {
                assertEquals(null, afterCursor)
                return SlackEventPage(
                    events = listOf(
                        SlackMessageEvent("event-root-current", channelId, ROOT_THREAD, authorId = "U1"),
                        SlackMessageEvent("event-burst-2-current", channelId, BURST_TWO, authorId = "U2"),
                    ),
                    resumeCursor = "slack-resume-3",
                )
            }
            return when (pageCursor) {
                null -> SlackEventPage(
                    events = listOf(
                        SlackMessageEvent("event-root", channelId, ROOT_THREAD, authorId = "U1"),
                        SlackMessageEvent("event-root", channelId, ROOT_THREAD, authorId = "U1"),
                        SlackMessageEvent("event-reply", channelId, REPLY, threadTimestamp = ROOT_THREAD, authorId = "U3"),
                    ),
                    nextPageCursor = "events-next",
                    resumeCursor = "slack-resume-1",
                )
                "events-next" -> SlackEventPage(
                    events = listOf(
                        SlackMessageEvent("event-burst-1", channelId, BURST_ONE, authorId = "U2"),
                        SlackMessageEvent("event-burst-2", channelId, BURST_TWO, authorId = "U2"),
                        SlackMessageEvent("event-reply", channelId, REPLY, threadTimestamp = ROOT_THREAD, authorId = "U3"),
                    ),
                    resumeCursor = "slack-resume-2",
                )
                else -> error("Unexpected event cursor")
            }
        }

        override suspend fun fetchThread(channelId: String, threadTimestamp: String): List<SlackMessage> {
            fetchedThreads += threadTimestamp
            if (threadTimestamp == deletedRoot) return emptyList()
            return when (threadTimestamp) {
                ROOT_THREAD -> listOf(
                    SlackMessage(ROOT_THREAD, "U1", "root message", permalink = "https://acme.slack.com/root"),
                    SlackMessage(REPLY, "U3", "reply message", threadTimestamp = ROOT_THREAD),
                    SlackMessage(REPLY, "U3", "reply message", threadTimestamp = ROOT_THREAD),
                )
                BURST_ONE -> listOf(SlackMessage(BURST_ONE, "U2", "first burst message"))
                BURST_TWO -> listOf(SlackMessage(BURST_TWO, "U2", "second burst message"))
                else -> error("Unexpected thread")
            }
        }
    }

    companion object {
        private const val ROOT_THREAD = "1700000000.000001"
        private const val REPLY = "1700000001.000001"
        private const val BURST_ONE = "1700000100.000001"
        private const val BURST_TWO = "1700000200.000001"
    }
}

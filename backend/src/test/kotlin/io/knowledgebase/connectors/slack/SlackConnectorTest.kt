package io.knowledgebase.connectors.slack

import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.ConnectorFailureCode
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackConnectorTest {
    @Test
    fun `uses per-channel sources deduplicates events and refreshes full threads`() = runBlocking {
        val transport = FakeSlackTransport()
        val distiller = CountingDistiller()
        val connector = SlackConnector(
            config = SlackConnectorConfig(
                workspaceId = "W1",
                workspaceName = "Acme",
                projectIds = setOf("project:chat"),
                channelIds = setOf("C1"),
                workspaceBaseUrl = "https://acme.slack.com",
                pageSize = 2,
            ),
            transport = transport,
            threadDistiller = distiller,
            distillationGeneration = "test-v1",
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
        assertContains(requireNotNull(rootThread.semanticContent), "# Question")
        assertEquals("2", rootThread.metadata["messageCount"])
        assertEquals("thread", rootThread.metadata["recordType"])
        assertEquals(3, distiller.contexts.size)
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
        assertTrue(second.documents.isEmpty())
        assertEquals(3, distiller.contexts.size, "unchanged threads must not be sent to the distiller again")
    }

    @Test
    fun `uses history snapshot for an unthreaded message without fetching replies`() = runBlocking {
        val root = SlackMessage(ROOT_THREAD, "U1", "A standalone answer")
        var fetchCount = 0
        val transport = SingleChannelTransport(
            events = listOf(
                SlackMessageEvent(
                    eventId = "history:C1:$ROOT_THREAD",
                    channelId = "C1",
                    timestamp = ROOT_THREAD,
                    authorId = "U1",
                    snapshot = root,
                    replyCount = 0,
                ),
            ),
            thread = { _, _ ->
                fetchCount++
                error("A standalone snapshot must not fetch conversations.replies")
            },
        )
        val connector = connector(transport)
        val source = connector.discoverSources().single()

        val batch = connector.ingest(source)

        assertEquals(0, fetchCount)
        assertEquals(1, batch.documents.size)
        assertContains(batch.documents.single().content, "A standalone answer")
    }

    @Test
    fun `embeds only qualifying consecutive-author bursts with thread topic context`() = runBlocking {
        val longAnswer = "Set the restore manifest timeout to sixty seconds. ".repeat(6)
        val transport = SingleChannelTransport(
            events = listOf(SlackMessageEvent("root", "C1", ROOT_THREAD, authorId = "U1", replyCount = 2)),
            thread = { _, _ ->
                listOf(
                    SlackMessage(ROOT_THREAD, "U1", "Why does restore stall?"),
                    SlackMessage(REPLY, "U2", longAnswer, ROOT_THREAD, reactionCount = 1),
                    SlackMessage("1700000002.000001", "U2", "Use `--manifest-timeout=60`.", ROOT_THREAD),
                )
            },
        )
        val connector = connector(transport)

        val batch = connector.ingest(connector.discoverSources().single())

        assertEquals(2, batch.documents.size)
        val thread = batch.documents.single { it.metadata["recordType"] == "thread" }
        val burst = batch.documents.single { it.metadata["recordType"] == "burst" }
        assertTrue(thread.semanticContent != null)
        assertNull(burst.semanticContent)
        assertEquals(thread.id, burst.parentId)
        assertEquals("U2", burst.metadata["burstAuthorId"])
        assertEquals("2", burst.metadata["burstMessageCount"])
        assertContains(burst.content, "Thread topic: Why does restore stall?")
        assertContains(burst.content, "--manifest-timeout=60")
    }

    @Test
    fun `fails at the document bound while building burst records`() = runBlocking {
        val longAnswer = "Use the signed restore checklist before releasing the service. ".repeat(6)
        val transport = SingleChannelTransport(
            events = listOf(SlackMessageEvent("root", "C1", ROOT_THREAD, authorId = "U1", replyCount = 1)),
            thread = { _, _ ->
                listOf(
                    SlackMessage(ROOT_THREAD, "U1", "Why does restore stall?"),
                    SlackMessage(REPLY, "U2", longAnswer, ROOT_THREAD, reactionCount = 1),
                )
            },
        )
        val distiller = CountingDistiller()
        val connector = SlackConnector(
            config = SlackConnectorConfig(
                workspaceId = "W1",
                workspaceName = "Acme",
                channelIds = setOf("C1"),
                maximumDocuments = 1,
            ),
            transport = transport,
            threadDistiller = distiller,
        )

        val failure = assertFailsWith<IllegalArgumentException> {
            connector.ingest(connector.discoverSources().single())
        }

        assertEquals("Slack channel exceeded the configured document limit", failure.message)
        assertTrue(distiller.contexts.isEmpty())
    }

    @Test
    fun `rejects a reply returned from another thread`() = runBlocking {
        val transport = SingleChannelTransport(
            events = listOf(SlackMessageEvent("root", "C1", ROOT_THREAD, authorId = "U1", replyCount = 1)),
            thread = { _, _ ->
                listOf(
                    SlackMessage(ROOT_THREAD, "U1", "Root"),
                    SlackMessage(REPLY, "U2", "Wrong sibling", BURST_ONE),
                )
            },
        )
        val connector = connector(transport)

        val failure = assertFailsWith<IllegalArgumentException> {
            connector.ingest(connector.discoverSources().single())
        }

        assertEquals("Slack response contained a message from another thread", failure.message)
    }

    @Test
    fun `fails closed when a current history root has no current thread messages`() = runBlocking {
        var currentThread = listOf(
            SlackMessage(ROOT_THREAD, "U1", "Current root"),
            SlackMessage(REPLY, "U2", "Current reply", ROOT_THREAD),
        )
        val transport = SingleChannelTransport(
            events = listOf(SlackMessageEvent("root", "C1", ROOT_THREAD, authorId = "U1", replyCount = 1)),
            thread = { _, _ -> currentThread },
        )
        val connector = connector(transport)
        val source = connector.discoverSources().single()
        val initial = connector.ingest(source)

        listOf(
            emptyList(),
            listOf(SlackMessage(ROOT_THREAD, "U1", "Removed root", deleted = true)),
        ).forEach { inconsistentThread ->
            currentThread = inconsistentThread

            val failure = assertFailsWith<ConnectorException> {
                connector.ingest(source, initial.checkpoint)
            }

            assertEquals(ConnectorFailureCode.RESPONSE_INVALID, failure.failureCode)
            assertEquals("Slack thread response did not contain any current messages", failure.message)
        }
    }

    @Test
    fun `rechecks current channel flags and fails closed for Slack Connect`() = runBlocking {
        var historyCalls = 0
        val transport = SingleChannelTransport(
            currentChannel = SlackChannel("C1", "engineering", isShared = true),
            events = emptyList(),
            thread = { _, _ -> emptyList() },
            onHistory = { historyCalls++ },
        )
        val connector = connector(transport)
        val staleSource = io.knowledgebase.connectors.SourceDescriptor(
            id = "slack:W1:channel:C1",
            connectorType = "slack",
            displayName = "Acme #engineering",
            metadata = mapOf("workspaceId" to "W1", "channelId" to "C1", "channelName" to "engineering"),
        )

        val failure = assertFailsWith<ConnectorException> { connector.ingest(staleSource) }

        assertEquals(ConnectorFailureCode.HTTP_AUTHORIZATION, failure.failureCode)
        assertEquals(0, historyCalls)
    }

    @Test
    fun `distillation generation change deterministically refreshes semantic chunks`() = runBlocking {
        val message = SlackMessage(ROOT_THREAD, "U1", "How do we restore the cache?")
        val transport = SingleChannelTransport(
            events = listOf(
                SlackMessageEvent("root", "C1", ROOT_THREAD, authorId = "U1", snapshot = message),
            ),
            thread = { _, _ -> error("snapshot should be sufficient") },
        )
        val firstConnector = connector(transport, generation = "test-v1")
        val source = firstConnector.discoverSources().single()
        val first = firstConnector.ingest(source)
        val secondConnector = connector(transport, generation = "test-v2")

        val refreshed = secondConnector.ingest(source, first.checkpoint)

        assertEquals(1, refreshed.documents.size)
        assertFalse(first.documents.single().contentHash == refreshed.documents.single().contentHash)
    }

    @Test
    fun `Copilot fallback projection is retried until a validated distillation succeeds`() = runBlocking {
        val message = SlackMessage(ROOT_THREAD, "U1", "How do we restore the cache?")
        val transport = SingleChannelTransport(
            events = listOf(SlackMessageEvent("root", "C1", ROOT_THREAD, authorId = "U1", snapshot = message)),
            thread = { _, _ -> error("snapshot should be sufficient") },
        )
        var calls = 0
        val distiller = SlackThreadDistiller { context ->
            calls++
            SlackThreadDistillationResult(
                SlackThreadDistillation(
                    question = context.messages.single().text,
                    summary = if (calls == 1) "Extractive fallback." else "Validated model projection.",
                    resolution = null,
                    systems = emptyList(),
                    codeRefs = emptyList(),
                ),
                usedFallback = calls == 1,
            )
        }
        val connector = connector(transport, distiller = distiller, retryFallback = true)
        val source = connector.discoverSources().single()

        val first = connector.ingest(source)
        val second = connector.ingest(source, first.checkpoint)
        val third = connector.ingest(source, second.checkpoint)

        assertEquals(listOf("slack_thread_distillation_fallback:1"), first.warnings)
        assertEquals(1, second.documents.size)
        assertTrue(second.warnings.isEmpty())
        assertTrue(third.documents.isEmpty())
        assertEquals(2, calls)
        assertFalse(first.documents.single().contentHash == second.documents.single().contentHash)
    }

    private fun connector(
        transport: SlackTransport,
        generation: String = "test-v1",
        distiller: SlackThreadDistiller = CountingDistiller(),
        retryFallback: Boolean = false,
    ): SlackConnector = SlackConnector(
        config = SlackConnectorConfig(
            workspaceId = "W1",
            workspaceName = "Acme",
            channelIds = setOf("C1"),
            workspaceBaseUrl = "https://acme.slack.com",
        ),
        transport = transport,
        threadDistiller = distiller,
        distillationGeneration = generation,
        retryFallbackDistillation = retryFallback,
    )

    private class CountingDistiller : SlackThreadDistiller {
        val contexts = mutableListOf<SlackThreadContext>()

        override suspend fun distill(context: SlackThreadContext): SlackThreadDistillationResult {
            contexts += context
            return SlackThreadDistillationResult(
                distillation = SlackThreadDistillation(
                    question = context.messages.first().text.take(300).ifBlank { "What was discussed?" },
                    summary = "A deterministic test summary.",
                    resolution = null,
                    systems = emptyList(),
                    codeRefs = emptyList(),
                ),
                usedFallback = false,
            )
        }
    }

    private class SingleChannelTransport(
        private val currentChannel: SlackChannel = SlackChannel("C1", "engineering"),
        private val events: List<SlackMessageEvent>,
        private val thread: suspend (String, String) -> List<SlackMessage>,
        private val onHistory: () -> Unit = {},
    ) : SlackTransport {
        override suspend fun getChannel(channelId: String): SlackChannel = currentChannel

        override suspend fun listChannels(pageCursor: String?, limit: Int): SlackPage<SlackChannel> =
            SlackPage(listOf(currentChannel))

        override suspend fun listChannelEvents(
            channelId: String,
            afterCursor: String?,
            pageCursor: String?,
            limit: Int,
        ): SlackEventPage {
            onHistory()
            return SlackEventPage(events, resumeCursor = events.maxByOrNull { it.timestamp }?.timestamp)
        }

        override suspend fun fetchThread(channelId: String, threadTimestamp: String): List<SlackMessage> =
            thread(channelId, threadTimestamp)
    }

    private class FakeSlackTransport : SlackTransport {
        val channelPageCursors = mutableListOf<String?>()
        val fetchedThreads = mutableListOf<String>()
        var deletedRoot: String? = null

        override suspend fun getChannel(channelId: String): SlackChannel = SlackChannel(channelId, "engineering")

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
            if (threadTimestamp == deletedRoot) error("A root absent from current history must not be fetched")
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

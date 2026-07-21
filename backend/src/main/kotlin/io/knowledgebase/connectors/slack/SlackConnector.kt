package io.knowledgebase.connectors.slack

import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.connectors.DocumentTombstone
import io.knowledgebase.connectors.NormalizedDocument
import io.knowledgebase.connectors.NormalizedDocumentKind
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.SourceDescriptor
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant

@Serializable
data class SlackChannel(
    val id: String,
    val name: String,
    val topic: String? = null,
    val isArchived: Boolean = false,
)

@Serializable
data class SlackMessageEvent(
    /** Stable Slack event envelope id, used to deduplicate retries. */
    val eventId: String,
    val channelId: String,
    val timestamp: String,
    val threadTimestamp: String? = null,
    val authorId: String? = null,
    val deleted: Boolean = false,
)

@Serializable
data class SlackMessage(
    val timestamp: String,
    val authorId: String,
    val text: String,
    val threadTimestamp: String? = null,
    val editedAt: String? = null,
    val deleted: Boolean = false,
    val permalink: String? = null,
    val metadata: Map<String, String> = emptyMap(),
)

data class SlackPage<T>(
    val items: List<T>,
    val nextPageCursor: String? = null,
)

data class SlackEventPage(
    val events: List<SlackMessageEvent>,
    val nextPageCursor: String? = null,
    /** Opaque high-water mark for the next incremental refresh. */
    val resumeCursor: String? = null,
)

/** Authentication, rate limiting, and Slack SDK details live behind this boundary. */
interface SlackTransport {
    suspend fun listChannels(
        pageCursor: String?,
        limit: Int,
    ): SlackPage<SlackChannel>

    suspend fun listChannelEvents(
        channelId: String,
        afterCursor: String?,
        pageCursor: String?,
        limit: Int,
    ): SlackEventPage

    /** Always returns the current complete thread, including its root message. */
    suspend fun fetchThread(
        channelId: String,
        threadTimestamp: String,
    ): List<SlackMessage>
}

data class SlackConnectorConfig(
    val workspaceId: String,
    val workspaceName: String,
    val projectIds: Set<String> = emptySet(),
    val channelIds: Set<String> = emptySet(),
    val workspaceBaseUrl: String? = null,
    val pageSize: Int = 200,
    val maximumPages: Int = 1_000,
) {
    init {
        require(workspaceId.isNotBlank()) { "Slack workspace id must not be blank" }
        require(workspaceName.isNotBlank()) { "Slack workspace name must not be blank" }
        require(pageSize in 1..1_000) { "Slack page size must be between 1 and 1000" }
        require(maximumPages in 1..10_000) { "Slack maximum pages must be between 1 and 10000" }
    }
}

class SlackConnector(
    private val config: SlackConnectorConfig,
    private val transport: SlackTransport,
    private val clock: Clock = Clock.systemUTC(),
) : SourceConnector {
    override val connectorType: String = "slack"

    override suspend fun discoverSources(): List<SourceDescriptor> =
        allChannels()
            .filterNot(SlackChannel::isArchived)
            .filter { config.channelIds.isEmpty() || it.id in config.channelIds }
            .sortedBy { it.id }
            .map(::sourceFor)

    override suspend fun ingest(
        source: SourceDescriptor,
        checkpoint: ConnectorCheckpoint,
    ): ConnectorBatch {
        require(source.connectorType == connectorType) { "Source ${source.id} is not a Slack source" }
        val channelId = source.metadata["channelId"]
            ?: throw IllegalArgumentException("Slack source ${source.id} has no channel id")
        require(source.id == sourceId(channelId)) { "Slack source id does not match its channel id" }

        // Slack's pull history endpoint is a snapshot, not a deletion event stream.
        // Reconcile the bounded allowlisted channel from the beginning so roots that
        // disappeared upstream become explicit tombstones instead of living forever.
        val eventCollection = allChannelEvents(channelId, afterCursor = null)
        val uniqueEvents = eventCollection.events
            .groupBy(SlackMessageEvent::eventId)
            .map { (_, deliveries) -> deliveries.maxBy { sortableTimestamp(it.timestamp) } }
        val roots = uniqueEvents.map { it.threadTimestamp ?: it.timestamp }
            .distinct()
            .sortedWith { left, right -> compareTimestamps(left, right) }

        val normalizedDocuments = roots.mapNotNull { rootTimestamp ->
            normalizeThread(source, channelId, rootTimestamp, transport.fetchThread(channelId, rootTimestamp))
        }
        val changedDocuments = normalizedDocuments
            .filter { checkpoint.documentHashes[it.id] != it.contentHash }
            .sortedBy { it.externalId }

        val refreshedDocumentIds = normalizedDocuments.mapTo(mutableSetOf(), NormalizedDocument::id)
        val missingRefreshed = checkpoint.documentHashes.keys
            .filter { documentId -> documentId !in refreshedDocumentIds }
            .map { documentId ->
                checkpoint.documentExternalIds[documentId]
                    ?.let { externalId -> externalId to documentId }
                    ?: throw IllegalArgumentException("Slack checkpoint has no external id for $documentId")
            }
        val deletedAt = clock.instant().toString()
        val tombstones = missingRefreshed.map { (externalId, documentId) ->
            DocumentTombstone(
                documentId = documentId,
                sourceId = source.id,
                externalId = checkpoint.documentExternalIds[documentId] ?: externalId,
                deletedAt = deletedAt,
                previousContentHash = checkpoint.documentHashes[documentId],
            )
        }.sortedBy { it.externalId }

        val nextHashes = mutableMapOf<String, String>()
        val nextExternalIds = mutableMapOf<String, String>()
        normalizedDocuments.forEach { document ->
            nextHashes[document.id] = document.contentHash
            nextExternalIds[document.id] = document.externalId
        }
        tombstones.forEach { tombstone ->
            nextHashes.remove(tombstone.documentId)
            nextExternalIds.remove(tombstone.documentId)
        }

        return ConnectorBatch(
            source = source,
            documents = changedDocuments,
            tombstones = tombstones,
            checkpoint = ConnectorCheckpoint(
                cursor = eventCollection.resumeCursor ?: checkpoint.cursor,
                documentHashes = nextHashes,
                documentExternalIds = nextExternalIds,
                delegatedCursors = checkpoint.delegatedCursors,
            ),
            fullSnapshot = true,
        )
    }

    private suspend fun allChannels(): List<SlackChannel> {
        val channels = mutableListOf<SlackChannel>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0
        do {
            require(pages++ < config.maximumPages) { "Slack channel pagination exceeded the configured limit" }
            cursor?.let { require(seenCursors.add(it)) { "Slack channel pagination cursor repeated" } }
            val page = transport.listChannels(cursor, config.pageSize)
            channels += page.items
            cursor = page.nextPageCursor?.takeIf(String::isNotBlank)
        } while (cursor != null)
        return channels.distinctBy(SlackChannel::id)
    }

    private data class EventCollection(
        val events: List<SlackMessageEvent>,
        val resumeCursor: String?,
    )

    private suspend fun allChannelEvents(
        channelId: String,
        afterCursor: String?,
    ): EventCollection {
        val events = mutableListOf<SlackMessageEvent>()
        val seenPageCursors = mutableSetOf<String>()
        var pageCursor: String? = null
        var resumeCursor: String? = afterCursor
        var pages = 0
        do {
            require(pages++ < config.maximumPages) { "Slack event pagination exceeded the configured limit" }
            pageCursor?.let { require(seenPageCursors.add(it)) { "Slack event pagination cursor repeated" } }
            val page = transport.listChannelEvents(channelId, afterCursor, pageCursor, config.pageSize)
            events += page.events.filter { it.channelId == channelId }
            resumeCursor = page.resumeCursor ?: resumeCursor
            pageCursor = page.nextPageCursor?.takeIf(String::isNotBlank)
        } while (pageCursor != null)
        return EventCollection(events, resumeCursor)
    }

    private fun normalizeThread(
        source: SourceDescriptor,
        channelId: String,
        rootTimestamp: String,
        deliveries: List<SlackMessage>,
    ): NormalizedDocument? {
        val messages = deliveries
            .groupBy { "${it.timestamp}\u0000${it.authorId}" }
            .map { (_, versions) ->
                versions.maxWith(compareBy<SlackMessage> { sortableTimestamp(it.editedAt ?: it.timestamp) }.thenBy { it.text })
            }
            .filterNot(SlackMessage::deleted)
            .sortedWith { left, right -> compareTimestamps(left.timestamp, right.timestamp) }
        if (messages.isEmpty()) return null
        val root = messages.firstOrNull { it.timestamp == rootTimestamp } ?: messages.first()
        val channelName = source.metadata["channelName"] ?: channelId
        val transcript = buildString {
            append("# #").append(channelName).append(" thread\n\n")
            messages.forEach { message ->
                append("- [").append(slackInstant(message.timestamp)).append("] ")
                append(message.authorId).append(": ").append(message.text.trim()).append('\n')
            }
        }
        val externalId = externalId(channelId, rootTimestamp)
        val hash = ConnectorDigests.sha256(transcript)
        val titleText = root.text.lineSequence().firstOrNull().orEmpty().trim().replace(Regex("\\s+"), " ")
        val title = if (titleText.isBlank()) "#$channelName thread" else titleText.take(120)
        val permalink = root.permalink ?: config.workspaceBaseUrl?.trimEnd('/')?.let {
            "$it/archives/$channelId/p${rootTimestamp.replace(".", "")}"
        }
        val modified = messages.maxOf { sortableTimestamp(it.editedAt ?: it.timestamp) }.toPlainString()
        return NormalizedDocument(
            id = ConnectorDigests.stableDocumentId(source.id, externalId),
            sourceId = source.id,
            externalId = externalId,
            projectIds = source.projectIds,
            title = title,
            content = transcript,
            kind = NormalizedDocumentKind.CHAT_THREAD,
            mimeType = "text/markdown",
            uri = permalink,
            authorIds = messages.mapTo(sortedSetOf(), SlackMessage::authorId),
            sourceCreatedAt = slackInstant(rootTimestamp).toString(),
            sourceModifiedAt = slackInstant(modified).toString(),
            version = modified,
            contentHash = hash,
            metadata = mapOf(
                "workspaceId" to config.workspaceId,
                "channelId" to channelId,
                "channelName" to channelName,
                "threadTimestamp" to rootTimestamp,
                "messageCount" to messages.size.toString(),
            ),
        )
    }

    private fun sourceFor(channel: SlackChannel): SourceDescriptor =
        SourceDescriptor(
            id = sourceId(channel.id),
            connectorType = connectorType,
            displayName = "${config.workspaceName} #${channel.name}",
            projectIds = config.projectIds,
            location = config.workspaceBaseUrl?.trimEnd('/')?.let { "$it/archives/${channel.id}" },
            metadata = buildMap {
                put("workspaceId", config.workspaceId)
                put("workspaceName", config.workspaceName)
                put("channelId", channel.id)
                put("channelName", channel.name)
                channel.topic?.let { put("topic", it) }
            },
        )

    private fun sourceId(channelId: String): String = "slack:${config.workspaceId}:channel:$channelId"

    private fun externalId(channelId: String, rootTimestamp: String): String =
        "channel:$channelId:thread:$rootTimestamp"

    private fun sortableTimestamp(timestamp: String): BigDecimal =
        timestamp.toBigDecimalOrNull() ?: throw IllegalArgumentException("Invalid Slack timestamp")

    private fun compareTimestamps(left: String, right: String): Int =
        sortableTimestamp(left).compareTo(sortableTimestamp(right))

    private fun slackEpochMillis(timestamp: String): Long =
        sortableTimestamp(timestamp).movePointRight(3).toLong()

    private fun slackInstant(timestamp: String): Instant = Instant.ofEpochMilli(slackEpochMillis(timestamp))
}

package io.knowledgebase.connectors.slack

import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.ConnectorFailureCode
import io.knowledgebase.connectors.DocumentTombstone
import io.knowledgebase.connectors.NormalizedDocument
import io.knowledgebase.connectors.NormalizedDocumentKind
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.SourceDescriptor
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import kotlin.math.ln

@Serializable
data class SlackChannel(
    val id: String,
    val name: String,
    val topic: String? = null,
    val isArchived: Boolean = false,
    val isMember: Boolean = true,
    val isPrivate: Boolean = false,
    val isShared: Boolean = false,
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
    /** History snapshot used to avoid a replies call for an unthreaded root. */
    val snapshot: SlackMessage? = null,
    val replyCount: Int = 0,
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
    val reactionCount: Int = 0,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(reactionCount >= 0) { "Slack reaction count must not be negative" }
    }
}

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
    /** Fails closed when the resolved credential belongs to another workspace. */
    suspend fun verifyWorkspace(expectedWorkspaceId: String) = Unit

    /** Returns the current channel flags so a sync cannot rely on stale onboarding metadata. */
    suspend fun getChannel(channelId: String): SlackChannel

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
    val channelIds: Set<String>,
    val workspaceBaseUrl: String? = null,
    val pageSize: Int = 200,
    val maximumPages: Int = 1_000,
    val maximumChannelEvents: Int = 100_000,
    val maximumThreads: Int = 50_000,
    val maximumMessagesPerThread: Int = 10_000,
    val maximumMessageCharacters: Int = 50_000,
    val maximumThreadCharacters: Int = 16_000_000,
    val maximumChannelCharacters: Int = 256_000_000,
    val maximumDocuments: Int = 250_000,
    val maximumBurstsPerThread: Int = 100,
) {
    init {
        require(workspaceId.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,255}"))) {
            "Slack workspace id is invalid"
        }
        require(workspaceName.isNotBlank() && workspaceName.length <= 200 && '\u0000' !in workspaceName) {
            "Slack workspace name is invalid"
        }
        require(channelIds.isNotEmpty() && channelIds.size <= 100) {
            "Slack connector requires between 1 and 100 explicit channel ids"
        }
        require(channelIds.all { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,255}")) }) {
            "Slack channel ids are invalid"
        }
        require(pageSize in 1..1_000) { "Slack page size must be between 1 and 1000" }
        require(maximumPages in 1..10_000) { "Slack maximum pages must be between 1 and 10000" }
        require(maximumChannelEvents in 1..1_000_000) { "Slack maximum channel events is invalid" }
        require(maximumThreads in 1..100_000) { "Slack maximum threads is invalid" }
        require(maximumMessagesPerThread in 1..100_000) { "Slack maximum messages per thread is invalid" }
        require(maximumMessageCharacters in 1..100_000) { "Slack maximum message size is invalid" }
        require(maximumThreadCharacters in maximumMessageCharacters..64_000_000) {
            "Slack maximum thread size is invalid"
        }
        require(maximumChannelCharacters in maximumThreadCharacters..512_000_000) {
            "Slack maximum channel size is invalid"
        }
        require(maximumDocuments in 1..1_000_000) { "Slack maximum documents is invalid" }
        require(maximumBurstsPerThread in 0..1_000) { "Slack maximum bursts per thread is invalid" }
    }
}

class SlackConnector(
    private val config: SlackConnectorConfig,
    private val transport: SlackTransport,
    private val threadDistiller: SlackThreadDistiller = ExtractiveSlackThreadDistiller(),
    private val distillationGeneration: String = "extractive-v1",
    private val retryFallbackDistillation: Boolean = false,
    private val clock: Clock = Clock.systemUTC(),
) : SourceConnector {
    init {
        require(distillationGeneration.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))) {
            "Slack distillation generation is invalid"
        }
    }

    override val connectorType: String = "slack"

    override suspend fun discoverSources(): List<SourceDescriptor> {
        transport.verifyWorkspace(config.workspaceId)
        return allChannels()
            .filterNot(SlackChannel::isArchived)
            .filter(SlackChannel::isMember)
            .filterNot(SlackChannel::isShared)
            .filter { it.id in config.channelIds }
            .sortedBy { it.id }
            .map(::sourceFor)
    }

    override suspend fun ingest(
        source: SourceDescriptor,
        checkpoint: ConnectorCheckpoint,
    ): ConnectorBatch {
        transport.verifyWorkspace(config.workspaceId)
        require(source.connectorType == connectorType) { "Source ${source.id} is not a Slack source" }
        val channelId = source.metadata["channelId"]
            ?: throw IllegalArgumentException("Slack source ${source.id} has no channel id")
        require(source.id == sourceId(channelId)) { "Slack source id does not match its channel id" }
        require(channelId in config.channelIds) { "Slack source channel is outside the configured allowlist" }
        require(source.metadata["workspaceId"] == config.workspaceId) {
            "Slack source workspace does not match the configured workspace"
        }
        requireIngestibleChannel(channelId, transport.getChannel(channelId))

        // Slack's pull history endpoint is a snapshot, not a deletion event stream.
        // Reconcile the bounded allowlisted channel from the beginning so roots that
        // disappeared upstream become explicit tombstones instead of living forever.
        val eventCollection = allChannelEvents(channelId, afterCursor = null)
        val uniqueEvents = eventCollection.events
            .groupBy(SlackMessageEvent::eventId)
            .map { (_, deliveries) -> deliveries.maxBy { sortableTimestamp(it.timestamp) } }
        val eventsByRoot = uniqueEvents.groupBy { it.threadTimestamp ?: it.timestamp }
        val roots = eventsByRoot.keys
            .sortedWith { left, right -> compareTimestamps(left, right) }
        require(roots.size <= config.maximumThreads) { "Slack channel exceeded the configured thread limit" }

        var channelCharacters = 0L
        val threads = roots.map { rootTimestamp ->
            val rootEvents = eventsByRoot.getValue(rootTimestamp)
            val rootEvent = rootEvents.firstOrNull { it.timestamp == rootTimestamp && it.threadTimestamp == null }
            val deliveries = if (
                rootEvent?.snapshot != null &&
                rootEvent.replyCount == 0 &&
                rootEvents.none { it.threadTimestamp == rootTimestamp && it.timestamp != rootTimestamp }
            ) {
                listOf(rootEvent.snapshot)
            } else {
                transport.fetchThread(channelId, rootTimestamp)
            }
            normalizeThread(source, channelId, rootTimestamp, deliveries).also { thread ->
                channelCharacters += thread.transcript.length
                require(channelCharacters <= config.maximumChannelCharacters.toLong()) {
                    "Slack channel exceeded the configured content limit"
                }
            }
        }
        require(threads.size <= config.maximumDocuments) {
            "Slack channel exceeded the configured document limit"
        }
        val bursts = createBursts(
            threads = threads,
            maximumBurstDocuments = config.maximumDocuments - threads.size,
        )

        var fallbackCount = 0
        var truncatedContextCount = 0
        val effectiveThreadHashes = threads.associate { it.documentId to it.contentHash }.toMutableMap()
        val changedThreadDocuments = mutableListOf<NormalizedDocument>()
        for (thread in threads) {
            if (checkpoint.documentHashes[thread.documentId] == thread.contentHash) continue
            val contextMessages = messagesForDistillation(thread.messages)
            if (contextMessages.size < thread.messages.size) truncatedContextCount++
            val result = threadDistiller.distill(
                SlackThreadContext(
                    channelId = channelId,
                    channelName = thread.channelName,
                    rootTimestamp = thread.rootTimestamp,
                    messages = contextMessages,
                ),
            )
            if (result.usedFallback) fallbackCount++
            val effectiveContentHash = if (result.usedFallback && retryFallbackDistillation) {
                ConnectorDigests.sha256("${thread.contentHash}\u0000retry-fallback")
            } else {
                thread.contentHash
            }
            effectiveThreadHashes[thread.documentId] = effectiveContentHash
            if (checkpoint.documentHashes[thread.documentId] != effectiveContentHash) {
                changedThreadDocuments += thread.toDocument(result, effectiveContentHash)
            }
        }
        val changedBurstDocuments = bursts
            .filter { checkpoint.documentHashes[it.document.id] != it.document.contentHash }
            .map(BurstDocument::document)
        val changedDocuments = (changedThreadDocuments + changedBurstDocuments).sortedBy { it.externalId }

        val refreshedRecords = buildList {
            threads.forEach {
                add(RefreshedRecord(it.documentId, it.externalId, effectiveThreadHashes.getValue(it.documentId)))
            }
            bursts.forEach { burst ->
                add(RefreshedRecord(burst.document.id, burst.document.externalId, burst.document.contentHash))
            }
        }
        require(refreshedRecords.distinctBy(RefreshedRecord::documentId).size == refreshedRecords.size) {
            "Slack normalization produced duplicate document ids"
        }
        val refreshedDocumentIds = refreshedRecords.mapTo(mutableSetOf(), RefreshedRecord::documentId)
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
        refreshedRecords.forEach { record ->
            nextHashes[record.documentId] = record.contentHash
            nextExternalIds[record.documentId] = record.externalId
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
            warnings = buildList {
                if (fallbackCount > 0) add("slack_thread_distillation_fallback:$fallbackCount")
                if (truncatedContextCount > 0) {
                    add("slack_thread_distillation_context_truncated:$truncatedContextCount")
                }
            },
        )
    }

    private fun requireIngestibleChannel(expectedChannelId: String, channel: SlackChannel) {
        if (
            channel.id != expectedChannelId ||
            channel.id !in config.channelIds ||
            channel.isArchived ||
            !channel.isMember ||
            channel.isShared
        ) {
            throw ConnectorException(
                "Slack channel is not available to this connector",
                failureCode = ConnectorFailureCode.HTTP_AUTHORIZATION,
            )
        }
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
            require(page.events.all { it.channelId == channelId }) {
                "Slack returned an event for an unexpected channel"
            }
            events += page.events
            require(events.size <= config.maximumChannelEvents) {
                "Slack channel exceeded the configured event limit"
            }
            resumeCursor = newerCursor(resumeCursor, page.resumeCursor)
            pageCursor = page.nextPageCursor?.takeIf(String::isNotBlank)
        } while (pageCursor != null)
        return EventCollection(events, resumeCursor)
    }

    private fun normalizeThread(
        source: SourceDescriptor,
        channelId: String,
        rootTimestamp: String,
        deliveries: List<SlackMessage>,
    ): ThreadDocument {
        require(deliveries.size <= config.maximumMessagesPerThread) {
            "Slack thread exceeded the configured message limit"
        }
        sortableTimestamp(rootTimestamp)
        deliveries.forEach { message ->
            sortableTimestamp(message.timestamp)
            message.editedAt?.let(::sortableTimestamp)
            require(message.authorId.isNotBlank() && message.authorId.length <= MAXIMUM_AUTHOR_ID_CHARACTERS) {
                "Slack message author is invalid"
            }
            require(message.text.length <= config.maximumMessageCharacters) {
                "Slack message exceeded the configured size limit"
            }
            require('\u0000' !in message.text) { "Slack message contained an invalid control character" }
            require(
                if (message.timestamp == rootTimestamp) {
                    message.threadTimestamp == null || message.threadTimestamp == rootTimestamp
                } else {
                    message.threadTimestamp == rootTimestamp
                },
            ) { "Slack response contained a message from another thread" }
        }
        val messages = deliveries
            .groupBy(SlackMessage::timestamp)
            .map { (_, versions) ->
                versions.maxWith(
                    compareBy<SlackMessage> { sortableTimestamp(it.editedAt ?: it.timestamp) }
                        .thenBy(SlackMessage::deleted)
                        .thenBy(SlackMessage::text),
                )
            }
            .filterNot(SlackMessage::deleted)
            .sortedWith { left, right -> compareTimestamps(left.timestamp, right.timestamp) }
        if (messages.isEmpty()) {
            throw ConnectorException(
                "Slack thread response did not contain any current messages",
                failureCode = ConnectorFailureCode.RESPONSE_INVALID,
            )
        }
        val root = messages.firstOrNull { it.timestamp == rootTimestamp }
            ?: throw IllegalArgumentException("Slack thread response did not contain its root")
        val channelName = source.metadata["channelName"] ?: channelId
        require(channelName.isNotBlank() && channelName.length <= MAXIMUM_CHANNEL_NAME_CHARACTERS) {
            "Slack channel name is invalid"
        }
        val transcript = buildString {
            append("# #").append(channelName).append(" thread\n\n")
            messages.forEach { message ->
                append("- [").append(slackInstant(message.timestamp)).append("] ")
                append("<@").append(message.authorId).append(">")
                if (message.reactionCount > 0) append(" (reactions: ").append(message.reactionCount).append(')')
                append(":\n")
                normalizedMessageText(message.text).lineSequence().forEach { line ->
                    append("  ").append(line).append('\n')
                }
            }
        }
        require(transcript.length <= config.maximumThreadCharacters) {
            "Slack thread exceeded the configured content limit"
        }
        val externalId = externalId(channelId, rootTimestamp)
        val hash = ConnectorDigests.sha256("$THREAD_NORMALIZATION_VERSION\u0000$distillationGeneration\u0000$transcript")
        val titleText = compactInline(root.text.lineSequence().firstOrNull().orEmpty())
        val title = if (titleText.isBlank()) "#$channelName thread" else titleText.take(120)
        val permalink = root.permalink ?: config.workspaceBaseUrl?.trimEnd('/')?.let {
            "$it/archives/$channelId/p${rootTimestamp.replace(".", "")}"
        }
        val modified = messages.maxOf { sortableTimestamp(it.editedAt ?: it.timestamp) }.toPlainString()
        return ThreadDocument(
            source = source,
            channelId = channelId,
            channelName = channelName,
            rootTimestamp = rootTimestamp,
            messages = messages,
            documentId = ConnectorDigests.stableDocumentId(source.id, externalId),
            externalId = externalId,
            title = title,
            transcript = transcript,
            permalink = permalink,
            modifiedTimestamp = modified,
            contentHash = hash,
        )
    }

    private fun ThreadDocument.toDocument(
        result: SlackThreadDistillationResult,
        effectiveContentHash: String,
    ): NormalizedDocument =
        NormalizedDocument(
            id = documentId,
            sourceId = source.id,
            externalId = externalId,
            projectIds = source.projectIds,
            title = title,
            content = transcript,
            semanticContent = renderDistillation(result.distillation),
            kind = NormalizedDocumentKind.CHAT_THREAD,
            mimeType = "text/markdown",
            uri = permalink,
            authorIds = messages.mapTo(sortedSetOf(), SlackMessage::authorId),
            sourceCreatedAt = slackInstant(rootTimestamp).toString(),
            sourceModifiedAt = slackInstant(modifiedTimestamp).toString(),
            version = modifiedTimestamp,
            contentHash = effectiveContentHash,
            metadata = mapOf(
                "workspaceId" to config.workspaceId,
                "channelId" to channelId,
                "channelName" to channelName,
                "threadTimestamp" to rootTimestamp,
                "messageCount" to messages.size.toString(),
                "recordType" to "thread",
                "semanticRepresentation" to THREAD_NORMALIZATION_VERSION,
                "distillationGeneration" to distillationGeneration,
                "distillationFallback" to result.usedFallback.toString(),
            ),
        )

    private fun renderDistillation(distillation: SlackThreadDistillation): String = buildString {
        append("# Question\n\n").append(distillation.question).append("\n\n")
        append("# Summary\n\n").append(distillation.summary).append("\n\n")
        distillation.resolution?.let { append("# Resolution\n\n").append(it).append("\n\n") }
        if (distillation.systems.isNotEmpty()) {
            append("# Systems\n\n")
            distillation.systems.forEach { append("- ").append(it).append('\n') }
            append('\n')
        }
        if (distillation.codeRefs.isNotEmpty()) {
            append("# Code references\n\n")
            distillation.codeRefs.forEach { append("- ").append(it).append('\n') }
        }
    }.trim()

    private fun messagesForDistillation(messages: List<SlackMessage>): List<SlackMessage> {
        if (messages.size <= SlackThreadContext.MAXIMUM_MESSAGES) return messages
        return buildList {
            add(messages.first())
            addAll(messages.takeLast(SlackThreadContext.MAXIMUM_MESSAGES - 1))
        }.distinctBy(SlackMessage::timestamp)
    }

    private fun createBursts(
        threads: List<ThreadDocument>,
        maximumBurstDocuments: Int,
    ): List<BurstDocument> {
        require(maximumBurstDocuments >= 0) { "Slack channel exceeded the configured document limit" }
        if (config.maximumBurstsPerThread == 0 || threads.isEmpty()) return emptyList()
        val documentFrequency = mutableMapOf<String, Int>()
        threads.forEach { thread ->
            tokenize(thread.messages.joinToString("\n", transform = SlackMessage::text)).toSet().forEach { token ->
                documentFrequency[token] = documentFrequency.getOrDefault(token, 0) + 1
            }
        }
        val corpusSize = threads.size.toDouble()
        val result = ArrayList<BurstDocument>(minOf(maximumBurstDocuments, threads.size))
        threads.forEach { thread ->
            val selected = consecutiveAuthorBursts(thread.messages)
                .mapNotNull { messages ->
                    val tokens = tokenize(messages.joinToString("\n", transform = SlackMessage::text)).toSet()
                    val containsRareToken = tokens.any { token ->
                        val frequency = documentFrequency[token] ?: return@any false
                        ln(corpusSize / frequency.toDouble()) >= RARE_TOKEN_IDF_THRESHOLD
                    }
                    val characterCount = messages.sumOf { normalizedMessageText(it.text).length }
                    val reactionCount = messages.sumOf(SlackMessage::reactionCount)
                    val score =
                        (if (containsRareToken) RARE_TOKEN_WEIGHT else 0.0) +
                            (if (characterCount >= MINIMUM_BURST_CHARACTERS) LENGTH_WEIGHT else 0.0) +
                            (if (reactionCount > 0) REACTION_WEIGHT else 0.0)
                    if (score + SCORE_EPSILON < MINIMUM_BURST_SCORE) return@mapNotNull null
                    toBurstDocument(thread, messages, containsRareToken, characterCount, reactionCount, score)
                }
                .sortedWith(
                    compareByDescending<BurstDocument> { it.score }
                        .thenByDescending { it.characterCount }
                        .thenBy { it.document.externalId },
                )
                .take(config.maximumBurstsPerThread)
                .sortedBy { it.document.externalId }
            require(result.size + selected.size <= maximumBurstDocuments) {
                "Slack channel exceeded the configured document limit"
            }
            result += selected
        }
        return result
    }

    private fun consecutiveAuthorBursts(messages: List<SlackMessage>): List<List<SlackMessage>> {
        val bursts = mutableListOf<MutableList<SlackMessage>>()
        messages.forEach { message ->
            val current = bursts.lastOrNull()
            if (current == null || current.last().authorId != message.authorId) {
                bursts += mutableListOf(message)
            } else {
                current += message
            }
        }
        return bursts
    }

    private fun toBurstDocument(
        thread: ThreadDocument,
        messages: List<SlackMessage>,
        containsRareToken: Boolean,
        characterCount: Int,
        reactionCount: Int,
        score: Double,
    ): BurstDocument {
        val first = messages.first()
        val lastModified = messages.maxOf { sortableTimestamp(it.editedAt ?: it.timestamp) }.toPlainString()
        val externalId = "${thread.externalId}:burst:${first.timestamp}"
        val content = buildString {
            append("# ").append(thread.title).append("\n\n")
            append("Channel: #").append(thread.channelName).append("\n")
            append("Thread topic: ").append(thread.title).append("\n\n")
            messages.forEach { message ->
                append("- [").append(slackInstant(message.timestamp)).append("] ")
                append("<@").append(message.authorId).append(">")
                if (message.reactionCount > 0) append(" (reactions: ").append(message.reactionCount).append(')')
                append(": ").append(normalizedMessageText(message.text)).append('\n')
            }
        }
        val document = NormalizedDocument(
            id = ConnectorDigests.stableDocumentId(thread.source.id, externalId),
            sourceId = thread.source.id,
            externalId = externalId,
            projectIds = thread.source.projectIds,
            title = "${thread.title.take(96)} — ${first.authorId}".take(140),
            content = content,
            kind = NormalizedDocumentKind.CHAT_THREAD,
            mimeType = "text/markdown",
            uri = thread.permalink,
            parentId = thread.documentId,
            authorIds = setOf(first.authorId),
            sourceCreatedAt = slackInstant(first.timestamp).toString(),
            sourceModifiedAt = slackInstant(lastModified).toString(),
            version = lastModified,
            contentHash = ConnectorDigests.sha256(
                "$BURST_NORMALIZATION_VERSION\u0000$containsRareToken\u0000$characterCount\u0000" +
                    "$reactionCount\u0000$score\u0000$content",
            ),
            metadata = mapOf(
                "workspaceId" to config.workspaceId,
                "channelId" to thread.channelId,
                "channelName" to thread.channelName,
                "threadTimestamp" to thread.rootTimestamp,
                "recordType" to "burst",
                "burstAuthorId" to first.authorId,
                "burstMessageCount" to messages.size.toString(),
                "burstContainsRareToken" to containsRareToken.toString(),
                "burstCharacterCount" to characterCount.toString(),
                "burstReactionCount" to reactionCount.toString(),
                "burstSignalScore" to score.toString(),
            ),
        )
        return BurstDocument(document, score, characterCount)
    }

    private fun sourceFor(channel: SlackChannel): SourceDescriptor =
        SourceDescriptor(
            id = sourceId(channel.id),
            connectorType = connectorType,
            displayName = "${config.workspaceName} #${channel.name}",
            projectIds = config.projectIds,
            location = config.workspaceBaseUrl?.trimEnd('/')?.let { "$it/archives/${channel.id}" },
            metadata = buildMap {
                require(channel.name.isNotBlank() && channel.name.length <= MAXIMUM_CHANNEL_NAME_CHARACTERS) {
                    "Slack channel name is invalid"
                }
                require('\u0000' !in channel.name && channel.topic?.contains('\u0000') != true) {
                    "Slack channel metadata contained an invalid control character"
                }
                put("workspaceId", config.workspaceId)
                put("workspaceName", config.workspaceName)
                put("channelId", channel.id)
                put("channelName", channel.name)
                put("isPrivate", channel.isPrivate.toString())
                put("isShared", channel.isShared.toString())
                channel.topic?.let { put("topic", it) }
            },
        )

    private fun sourceId(channelId: String): String = "slack:${config.workspaceId}:channel:$channelId"

    private fun externalId(channelId: String, rootTimestamp: String): String =
        "channel:$channelId:thread:$rootTimestamp"

    private fun sortableTimestamp(timestamp: String): BigDecimal =
        timestamp.takeIf { it.matches(SLACK_TIMESTAMP) }
            ?.toBigDecimalOrNull()
            ?: throw IllegalArgumentException("Invalid Slack timestamp")

    private fun newerCursor(current: String?, proposed: String?): String? = when {
        proposed.isNullOrBlank() -> current
        current.isNullOrBlank() -> proposed
        current.toBigDecimalOrNull() != null && proposed.toBigDecimalOrNull() != null ->
            if (compareTimestamps(current, proposed) >= 0) current else proposed
        else -> proposed
    }

    private fun compareTimestamps(left: String, right: String): Int =
        sortableTimestamp(left).compareTo(sortableTimestamp(right))

    private fun slackEpochMillis(timestamp: String): Long =
        sortableTimestamp(timestamp).movePointRight(3).toLong()

    private fun slackInstant(timestamp: String): Instant = Instant.ofEpochMilli(slackEpochMillis(timestamp))

    private fun normalizedMessageText(value: String): String =
        value.replace("\r\n", "\n").replace('\r', '\n').trim()

    private fun compactInline(value: String): String = INLINE_WHITESPACE.replace(value.trim(), " ")

    private fun tokenize(value: String): List<String> = TOKEN.findAll(value.lowercase())
        .map(MatchResult::value)
        .toList()

    private data class ThreadDocument(
        val source: SourceDescriptor,
        val channelId: String,
        val channelName: String,
        val rootTimestamp: String,
        val messages: List<SlackMessage>,
        val documentId: String,
        val externalId: String,
        val title: String,
        val transcript: String,
        val permalink: String?,
        val modifiedTimestamp: String,
        val contentHash: String,
    )

    private data class BurstDocument(
        val document: NormalizedDocument,
        val score: Double,
        val characterCount: Int,
    )

    private data class RefreshedRecord(
        val documentId: String,
        val externalId: String,
        val contentHash: String,
    )

    private companion object {
        const val MAXIMUM_AUTHOR_ID_CHARACTERS = 256
        const val MAXIMUM_CHANNEL_NAME_CHARACTERS = 200
        const val THREAD_NORMALIZATION_VERSION = "slack-thread-distillation-v1"
        const val BURST_NORMALIZATION_VERSION = "slack-author-burst-v1"
        const val RARE_TOKEN_IDF_THRESHOLD = 4.0
        const val MINIMUM_BURST_CHARACTERS = 200
        const val RARE_TOKEN_WEIGHT = 0.5
        const val LENGTH_WEIGHT = 0.3
        const val REACTION_WEIGHT = 0.2
        const val MINIMUM_BURST_SCORE = 0.5
        const val SCORE_EPSILON = 0.000_000_1
        val INLINE_WHITESPACE = Regex("[\\s\\p{Cc}\\p{Z}]+")
        val TOKEN = Regex("[a-z0-9][a-z0-9_.:/-]{2,}")
        val SLACK_TIMESTAMP = Regex("[0-9]{1,12}\\.[0-9]{1,9}")
    }
}

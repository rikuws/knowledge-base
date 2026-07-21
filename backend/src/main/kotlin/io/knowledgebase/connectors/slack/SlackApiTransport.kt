package io.knowledgebase.connectors.slack

import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.HttpAuthorizationProvider
import io.knowledgebase.connectors.requireSecureConnectorUrl
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import java.math.BigDecimal
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

data class SlackApiTransportConfig(
    val apiBaseUrl: String = "https://slack.com/api",
    /** Re-read a bounded overlap so late edits and delayed events are refreshed. */
    val incrementalLookbackSeconds: Long = 60 * 60,
    val maximumThreadPages: Int = 1_000,
) {
    init {
        requireSecureConnectorUrl(apiBaseUrl, "Slack API base URL")
        require(incrementalLookbackSeconds in 0..7 * 24 * 60 * 60) {
            "Slack polling lookback must be between zero and seven days"
        }
        require(maximumThreadPages in 1..10_000) { "Slack maximum thread pages is invalid" }
    }
}

/** Pull-based Slack Web API transport; webhook/live transports can implement the same interface. */
class SlackApiTransport(
    private val client: HttpClient,
    private val authorization: HttpAuthorizationProvider,
    private val config: SlackApiTransportConfig = SlackApiTransportConfig(),
) : SlackTransport {
    override suspend fun listChannels(pageCursor: String?, limit: Int): SlackPage<SlackChannel> {
        val authorizationHeader = authorization.authorizationHeader()
        val response = client.get("${config.apiBaseUrl.trimEnd('/')}/conversations.list") {
            authorized(authorizationHeader)
            parameter("limit", limit)
            parameter("exclude_archived", false)
            parameter("types", "public_channel,private_channel")
            pageCursor?.takeIf(String::isNotBlank)?.let { parameter("cursor", it) }
        }
        if (!response.status.isSuccess()) throw ConnectorException("Slack channel request failed with HTTP ${response.status.value}")
        val payload = response.body<SlackChannelsResponse>().checked()
        return SlackPage(
            items = payload.channels.map { channel ->
                SlackChannel(
                    id = channel.id,
                    name = channel.name,
                    topic = channel.topic?.value,
                    isArchived = channel.isArchived,
                )
            },
            nextPageCursor = payload.responseMetadata?.nextCursor?.takeIf(String::isNotBlank),
        )
    }

    override suspend fun listChannelEvents(
        channelId: String,
        afterCursor: String?,
        pageCursor: String?,
        limit: Int,
    ): SlackEventPage {
        val authorizationHeader = authorization.authorizationHeader()
        val response = client.get("${config.apiBaseUrl.trimEnd('/')}/conversations.history") {
            authorized(authorizationHeader)
            parameter("channel", channelId)
            parameter("limit", limit)
            pageCursor?.takeIf(String::isNotBlank)?.let { parameter("cursor", it) }
            pollingOldest(afterCursor)?.let {
                parameter("oldest", it)
                parameter("inclusive", true)
            }
        }
        if (!response.status.isSuccess()) throw ConnectorException("Slack history request failed with HTTP ${response.status.value}")
        val payload = response.body<SlackMessagesResponse>().checked()
        val messages = payload.messages.map { it.effective() }
        val resumeCursor = (messages.map(SlackApiMessage::timestamp) + listOfNotNull(afterCursor))
            .maxWithOrNull { left, right -> compareSlackTimestamps(left, right) }
        return SlackEventPage(
            events = messages.map { message -> message.toEvent(channelId) },
            nextPageCursor = payload.responseMetadata?.nextCursor?.takeIf(String::isNotBlank),
            resumeCursor = resumeCursor,
        )
    }

    override suspend fun fetchThread(channelId: String, threadTimestamp: String): List<SlackMessage> {
        val messages = mutableListOf<SlackMessage>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0
        val authorizationHeader = authorization.authorizationHeader()
        do {
            require(pages++ < config.maximumThreadPages) { "Slack thread pagination exceeded the configured limit" }
            cursor?.let { require(seenCursors.add(it)) { "Slack thread pagination cursor repeated" } }
            val response = client.get("${config.apiBaseUrl.trimEnd('/')}/conversations.replies") {
                authorized(authorizationHeader)
                parameter("channel", channelId)
                parameter("ts", threadTimestamp)
                parameter("limit", 200)
                cursor?.let { parameter("cursor", it) }
            }
            if (!response.status.isSuccess()) throw ConnectorException("Slack thread request failed with HTTP ${response.status.value}")
            val payload = response.body<SlackMessagesResponse>().checked()
            messages += payload.messages.map { it.effective().toMessage() }
            cursor = payload.responseMetadata?.nextCursor?.takeIf(String::isNotBlank)
        } while (cursor != null)
        return messages
    }

    private fun io.ktor.client.request.HttpRequestBuilder.authorized(authorizationHeader: String) {
        header(HttpHeaders.Authorization, authorizationHeader)
        header(HttpHeaders.Accept, "application/json")
    }

    private fun pollingOldest(cursor: String?): String? {
        val timestamp = cursor?.toBigDecimalOrNull() ?: return null
        return timestamp.subtract(BigDecimal.valueOf(config.incrementalLookbackSeconds)).max(BigDecimal.ZERO).toPlainString()
    }

    private fun compareSlackTimestamps(left: String, right: String): Int =
        (left.toBigDecimalOrNull() ?: BigDecimal.ZERO).compareTo(right.toBigDecimalOrNull() ?: BigDecimal.ZERO)

    private fun SlackApiMessage.toEvent(channelId: String): SlackMessageEvent {
        val timestamp = deletedTimestamp ?: timestamp
        val eventKey = clientMessageId
            ?: "history:$channelId:$timestamp:${edited?.timestamp.orEmpty()}:${subtype.orEmpty()}"
        return SlackMessageEvent(
            eventId = eventKey,
            channelId = channelId,
            timestamp = timestamp,
            threadTimestamp = threadTimestamp,
            authorId = authorId,
            deleted = deletedTimestamp != null || subtype == "message_deleted",
        )
    }

    private fun SlackApiMessage.toMessage(): SlackMessage =
        SlackMessage(
            timestamp = deletedTimestamp ?: timestamp,
            authorId = authorId ?: botId ?: "unknown",
            text = text,
            threadTimestamp = threadTimestamp,
            editedAt = edited?.timestamp,
            deleted = deletedTimestamp != null || subtype == "message_deleted",
        )

    private fun SlackApiMessage.effective(): SlackApiMessage =
        previousMessage?.copy(deletedTimestamp = deletedTimestamp ?: timestamp, subtype = subtype) ?: this

    private fun <T : SlackApiEnvelope> T.checked(): T {
        if (!ok) throw ConnectorException("Slack API rejected the request: ${error?.take(80) ?: "unknown_error"}")
        return this
    }
}

private interface SlackApiEnvelope {
    val ok: Boolean
    val error: String?
}

@Serializable
private data class SlackChannelsResponse(
    override val ok: Boolean,
    override val error: String? = null,
    val channels: List<SlackApiChannel> = emptyList(),
    @SerialName("response_metadata")
    val responseMetadata: SlackResponseMetadata? = null,
) : SlackApiEnvelope

@Serializable
private data class SlackMessagesResponse(
    override val ok: Boolean,
    override val error: String? = null,
    val messages: List<SlackApiMessage> = emptyList(),
    @SerialName("response_metadata")
    val responseMetadata: SlackResponseMetadata? = null,
) : SlackApiEnvelope

@Serializable
private data class SlackApiChannel(
    val id: String,
    val name: String,
    val topic: SlackTopic? = null,
    @SerialName("is_archived")
    val isArchived: Boolean = false,
)

@Serializable
private data class SlackTopic(val value: String = "")

@Serializable
private data class SlackResponseMetadata(
    @SerialName("next_cursor")
    val nextCursor: String? = null,
)

@Serializable
private data class SlackApiMessage(
    @SerialName("ts")
    val timestamp: String,
    val text: String = "",
    @SerialName("user")
    val authorId: String? = null,
    @SerialName("bot_id")
    val botId: String? = null,
    @SerialName("thread_ts")
    val threadTimestamp: String? = null,
    val subtype: String? = null,
    @SerialName("client_msg_id")
    val clientMessageId: String? = null,
    val edited: SlackEdited? = null,
    @SerialName("deleted_ts")
    val deletedTimestamp: String? = null,
    @SerialName("previous_message")
    val previousMessage: SlackApiMessage? = null,
)

@Serializable
private data class SlackEdited(
    @SerialName("ts")
    val timestamp: String,
)

package io.knowledgebase.connectors.slack

import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.ConnectorFailureCode
import io.knowledgebase.connectors.HttpAuthorizationProvider
import io.knowledgebase.connectors.requireSecureConnectorUrl
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import java.io.IOException
import java.math.BigDecimal
import java.net.SocketTimeoutException
import java.time.Clock
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

data class SlackApiTransportConfig(
    val apiBaseUrl: String = "https://slack.com/api",
    /** Re-read a bounded overlap so late edits and delayed events are refreshed. */
    val incrementalLookbackSeconds: Long = 60 * 60,
    val maximumThreadPages: Int = 1_000,
    val maximumThreadMessages: Int = 10_000,
    val maximumRetries: Int = 3,
    val initialRetryDelayMillis: Long = 250,
    val maximumRetryDelayMillis: Long = 30_000,
    val maximumRetryAfterSeconds: Long = 60,
    val connectTimeoutMillis: Long = 10_000,
    val requestTimeoutMillis: Long = 30_000,
    val socketTimeoutMillis: Long = 30_000,
) {
    init {
        requireSecureConnectorUrl(apiBaseUrl, "Slack API base URL")
        require(incrementalLookbackSeconds in 0..7 * 24 * 60 * 60) {
            "Slack polling lookback must be between zero and seven days"
        }
        require(maximumThreadPages in 1..10_000) { "Slack maximum thread pages is invalid" }
        require(maximumThreadMessages in 1..100_000) { "Slack maximum thread messages is invalid" }
        require(maximumRetries in 0..5) { "Slack maximum retries must be between 0 and 5" }
        require(initialRetryDelayMillis in 1..10_000) {
            "Slack initial retry delay must be between 1 and 10000 milliseconds"
        }
        require(maximumRetryDelayMillis in initialRetryDelayMillis..60_000) {
            "Slack maximum retry delay must be between the initial delay and 60000 milliseconds"
        }
        require(maximumRetryAfterSeconds in 1..300) {
            "Slack maximum Retry-After must be between 1 and 300 seconds"
        }
        require(connectTimeoutMillis in 10..300_000) {
            "Slack connect timeout must be between 10 and 300000 milliseconds"
        }
        require(requestTimeoutMillis in 10..300_000) {
            "Slack request timeout must be between 10 and 300000 milliseconds"
        }
        require(socketTimeoutMillis in 10..300_000) {
            "Slack socket timeout must be between 10 and 300000 milliseconds"
        }
    }
}

/** Pull-based Slack Web API transport; webhook/live transports can implement the same interface. */
class SlackApiTransport(
    private val client: HttpClient,
    private val authorization: HttpAuthorizationProvider,
    private val config: SlackApiTransportConfig = SlackApiTransportConfig(),
    private val clock: Clock = Clock.systemUTC(),
    private val retryDelay: suspend (Long) -> Unit = { delay(it) },
) : SlackTransport {
    override suspend fun verifyWorkspace(expectedWorkspaceId: String) {
        require(expectedWorkspaceId.isNotBlank()) { "Expected Slack workspace id must not be blank" }
        val authorizationHeader = authorization.authorizationHeader()
        val payload = executeJson<SlackAuthTestResponse> {
            client.get("${config.apiBaseUrl.trimEnd('/')}/auth.test") {
                authorized(authorizationHeader)
            }
        }.checked()
        if (payload.teamId != expectedWorkspaceId || payload.botId.isNullOrBlank()) {
            throw ConnectorException(
                "Slack credentials are not an approved bot for the configured workspace",
                failureCode = ConnectorFailureCode.HTTP_AUTHORIZATION,
            )
        }
    }

    override suspend fun listChannels(pageCursor: String?, limit: Int): SlackPage<SlackChannel> {
        val authorizationHeader = authorization.authorizationHeader()
        val payload = executeJson<SlackChannelsResponse> {
            client.get("${config.apiBaseUrl.trimEnd('/')}/conversations.list") {
                authorized(authorizationHeader)
                parameter("limit", limit)
                parameter("exclude_archived", false)
                parameter("types", "public_channel,private_channel")
                pageCursor?.takeIf(String::isNotBlank)?.let { parameter("cursor", it) }
            }
        }.checked()
        return mapPayload {
            SlackPage(
                items = payload.channels.map { channel ->
                    SlackChannel(
                        id = channel.id,
                        name = channel.name,
                        topic = channel.topic?.value,
                        isArchived = channel.isArchived,
                        isMember = channel.isMember,
                        isPrivate = channel.isPrivate,
                        isShared = channel.isShared || channel.isExternallyShared,
                    )
                },
                nextPageCursor = payload.responseMetadata?.nextCursor?.takeIf(String::isNotBlank),
            )
        }
    }

    override suspend fun getChannel(channelId: String): SlackChannel {
        val authorizationHeader = authorization.authorizationHeader()
        val payload = executeJson<SlackChannelInfoResponse> {
            client.get("${config.apiBaseUrl.trimEnd('/')}/conversations.info") {
                authorized(authorizationHeader)
                parameter("channel", channelId)
                parameter("include_num_members", false)
            }
        }.checked()
        return mapPayload {
            val channel = requireNotNull(payload.channel) { "Slack channel response was incomplete" }
            channel.toChannel()
        }
    }

    override suspend fun listChannelEvents(
        channelId: String,
        afterCursor: String?,
        pageCursor: String?,
        limit: Int,
    ): SlackEventPage {
        val authorizationHeader = authorization.authorizationHeader()
        val payload = executeJson<SlackMessagesResponse> {
            client.get("${config.apiBaseUrl.trimEnd('/')}/conversations.history") {
                authorized(authorizationHeader)
                parameter("channel", channelId)
                parameter("limit", limit)
                pageCursor?.takeIf(String::isNotBlank)?.let { parameter("cursor", it) }
                pollingOldest(afterCursor)?.let {
                    parameter("oldest", it)
                    parameter("inclusive", true)
                }
            }
        }.checked()
        val messages = payload.messages.map { it.effective() }
            .filterNot { it.isNonEvidenceSystemMessage() }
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
            val payload = executeJson<SlackMessagesResponse> {
                client.get("${config.apiBaseUrl.trimEnd('/')}/conversations.replies") {
                    authorized(authorizationHeader)
                    parameter("channel", channelId)
                    parameter("ts", threadTimestamp)
                    parameter("limit", 200)
                    cursor?.let { parameter("cursor", it) }
                }
            }.checked()
            messages += payload.messages.map { it.effective().toMessage() }
            require(messages.size <= config.maximumThreadMessages) {
                "Slack thread exceeded the configured transport limit"
            }
            cursor = payload.responseMetadata?.nextCursor?.takeIf(String::isNotBlank)
        } while (cursor != null)
        return messages
    }

    private fun io.ktor.client.request.HttpRequestBuilder.authorized(authorizationHeader: String) {
        header(HttpHeaders.Authorization, authorizationHeader)
        header(HttpHeaders.Accept, "application/json")
        timeout {
            connectTimeoutMillis = config.connectTimeoutMillis
            requestTimeoutMillis = config.requestTimeoutMillis
            socketTimeoutMillis = config.socketTimeoutMillis
        }
    }

    private suspend inline fun <reified T> executeJson(
        noinline request: suspend () -> HttpResponse,
    ): T = execute(request) { response -> response.body<T>() }

    private suspend fun <T> execute(
        request: suspend () -> HttpResponse,
        decode: suspend (HttpResponse) -> T,
    ): T {
        var attempt = 0
        while (true) {
            val outcome = withTimeoutOrNull(config.requestTimeoutMillis) {
                executeAttempt(request, decode)
            } ?: RequestOutcome.TimedOut
            when (outcome) {
                is RequestOutcome.Success -> {
                    val apiFailure = (outcome.value as? SlackApiEnvelope)?.failure()
                    if (apiFailure == null) return outcome.value
                    if (!apiFailure.retryable || attempt >= config.maximumRetries) {
                        throw apiFailure.exception
                    }
                    retryDelay(exponentialDelayMillis(attempt++))
                }
                RequestOutcome.InvalidResponse -> throw invalidResponse()
                RequestOutcome.TimedOut -> {
                    if (attempt >= config.maximumRetries) {
                        throw ConnectorException(
                            "Slack request timed out",
                            failureCode = ConnectorFailureCode.TRANSPORT_TIMEOUT,
                        )
                    }
                    retryDelay(exponentialDelayMillis(attempt++))
                }
                RequestOutcome.TransportFailure -> {
                    if (attempt >= config.maximumRetries) {
                        throw ConnectorException(
                            "Slack transport was unavailable",
                            failureCode = ConnectorFailureCode.TRANSPORT_UNAVAILABLE,
                        )
                    }
                    retryDelay(exponentialDelayMillis(attempt++))
                }
                is RequestOutcome.HttpFailure -> {
                    if (!isRetryableStatus(outcome.status) || attempt >= config.maximumRetries) {
                        throw httpFailure(outcome.status)
                    }
                    retryDelay(retryAfterDelayMillis(outcome.retryAfter) ?: exponentialDelayMillis(attempt))
                    attempt++
                }
            }
        }
    }

    private suspend fun <T> executeAttempt(
        request: suspend () -> HttpResponse,
        decode: suspend (HttpResponse) -> T,
    ): RequestOutcome<T> = try {
        val response = request()
        if (!response.status.isSuccess()) {
            val outcome = RequestOutcome.HttpFailure(
                status = response.status.value,
                retryAfter = response.headers[HttpHeaders.RetryAfter],
            )
            response.bodyAsChannel().cancel(CancellationException("Discarding failed Slack response"))
            outcome
        } else {
            try {
                RequestOutcome.Success(decode(response))
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: HttpRequestTimeoutException) {
                RequestOutcome.TimedOut
            } catch (_: ConnectTimeoutException) {
                RequestOutcome.TimedOut
            } catch (_: SocketTimeoutException) {
                RequestOutcome.TimedOut
            } catch (_: IOException) {
                RequestOutcome.TransportFailure
            } catch (_: Exception) {
                RequestOutcome.InvalidResponse
            }
        }
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: HttpRequestTimeoutException) {
        RequestOutcome.TimedOut
    } catch (_: ConnectTimeoutException) {
        RequestOutcome.TimedOut
    } catch (_: SocketTimeoutException) {
        RequestOutcome.TimedOut
    } catch (_: IOException) {
        RequestOutcome.TransportFailure
    } catch (_: Exception) {
        RequestOutcome.TransportFailure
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
            snapshot = takeUnless { deletedTimestamp != null || subtype == "message_deleted" }?.toMessage(),
            replyCount = replyCount.coerceAtLeast(0),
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
            reactionCount = reactions.sumOf(SlackReaction::count),
        )

    private fun SlackApiChannel.toChannel(): SlackChannel = SlackChannel(
        id = id,
        name = name,
        topic = topic?.value,
        isArchived = isArchived,
        isMember = isMember,
        isPrivate = isPrivate,
        isShared = isShared || isExternallyShared,
    )

    private fun SlackApiMessage.effective(): SlackApiMessage =
        previousMessage?.copy(deletedTimestamp = deletedTimestamp ?: timestamp, subtype = subtype) ?: this

    private fun SlackApiMessage.isNonEvidenceSystemMessage(): Boolean = subtype in NON_EVIDENCE_SUBTYPES

    private fun retryAfterDelayMillis(value: String?): Long? {
        val header = value?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_RETRY_AFTER_LENGTH } ?: return null
        val maximumMillis = config.maximumRetryAfterSeconds * 1_000
        header.toLongOrNull()?.takeIf { it >= 0 }?.let { seconds ->
            return seconds.coerceAtMost(config.maximumRetryAfterSeconds) * 1_000
        }
        val retryAt = runCatching {
            ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        }.getOrNull() ?: return null
        return runCatching {
            Duration.between(clock.instant(), retryAt).toMillis().coerceAtLeast(0).coerceAtMost(maximumMillis)
        }.getOrNull()
    }

    private fun exponentialDelayMillis(attempt: Int): Long =
        (config.initialRetryDelayMillis * (1L shl attempt)).coerceAtMost(config.maximumRetryDelayMillis)

    private fun isRetryableStatus(status: Int): Boolean = status == 429 || status in 500..599

    private fun httpFailure(status: Int): ConnectorException {
        val failureCode = when (status) {
            401 -> ConnectorFailureCode.HTTP_AUTHENTICATION
            403 -> ConnectorFailureCode.HTTP_AUTHORIZATION
            429 -> ConnectorFailureCode.HTTP_RATE_LIMIT
            in 300..399 -> ConnectorFailureCode.HTTP_REDIRECT
            in 400..499 -> ConnectorFailureCode.HTTP_CLIENT_ERROR
            in 500..599 -> ConnectorFailureCode.HTTP_SERVER_ERROR
            else -> ConnectorFailureCode.HTTP_PROTOCOL_ERROR
        }
        return ConnectorException("Slack request failed", failureCode = failureCode)
    }

    private fun invalidResponse(): ConnectorException = ConnectorException(
        "Slack response was invalid",
        failureCode = ConnectorFailureCode.RESPONSE_INVALID,
    )

    private inline fun <T> mapPayload(block: () -> T): T = try {
        block()
    } catch (failure: ConnectorException) {
        throw failure
    } catch (_: Exception) {
        throw invalidResponse()
    }

    private fun <T : SlackApiEnvelope> T.checked(): T {
        failure()?.let { throw it.exception }
        return this
    }

    private fun SlackApiEnvelope.failure(): SlackApiFailure? {
        if (ok) return null
        val failureCode = when (error) {
            "invalid_auth", "not_authed", "token_expired", "token_revoked", "account_inactive" ->
                ConnectorFailureCode.HTTP_AUTHENTICATION
            "missing_scope", "not_allowed_token_type", "no_permission", "team_access_not_granted" ->
                ConnectorFailureCode.HTTP_AUTHORIZATION
            "ratelimited" -> ConnectorFailureCode.HTTP_RATE_LIMIT
            "service_unavailable", "internal_error", "fatal_error" -> ConnectorFailureCode.HTTP_SERVER_ERROR
            "request_timeout" -> ConnectorFailureCode.TRANSPORT_TIMEOUT
            else -> ConnectorFailureCode.HTTP_CLIENT_ERROR
        }
        return SlackApiFailure(
            exception = ConnectorException("Slack API rejected the request", failureCode = failureCode),
            retryable = error in RETRYABLE_API_ERRORS,
        )
    }

    private sealed interface RequestOutcome<out T> {
        data class Success<T>(val value: T) : RequestOutcome<T>
        data class HttpFailure(val status: Int, val retryAfter: String?) : RequestOutcome<Nothing>
        data object TimedOut : RequestOutcome<Nothing>
        data object TransportFailure : RequestOutcome<Nothing>
        data object InvalidResponse : RequestOutcome<Nothing>
    }

    private data class SlackApiFailure(
        val exception: ConnectorException,
        val retryable: Boolean,
    )

    private companion object {
        const val MAX_RETRY_AFTER_LENGTH = 128
        val RETRYABLE_API_ERRORS = setOf(
            "ratelimited",
            "service_unavailable",
            "internal_error",
            "fatal_error",
            "request_timeout",
        )
        val NON_EVIDENCE_SUBTYPES = setOf(
            "channel_archive",
            "channel_join",
            "channel_leave",
            "channel_name",
            "channel_purpose",
            "channel_topic",
            "channel_unarchive",
            "group_archive",
            "group_join",
            "group_leave",
            "group_name",
            "group_purpose",
            "group_topic",
            "group_unarchive",
        )
    }
}

@Serializable
private data class SlackAuthTestResponse(
    override val ok: Boolean,
    override val error: String? = null,
    @SerialName("team_id")
    val teamId: String? = null,
    @SerialName("bot_id")
    val botId: String? = null,
) : SlackApiEnvelope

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
private data class SlackChannelInfoResponse(
    override val ok: Boolean,
    override val error: String? = null,
    val channel: SlackApiChannel? = null,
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
    @SerialName("is_member")
    val isMember: Boolean = false,
    @SerialName("is_private")
    val isPrivate: Boolean = false,
    @SerialName("is_shared")
    val isShared: Boolean = false,
    @SerialName("is_ext_shared")
    val isExternallyShared: Boolean = false,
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
    val reactions: List<SlackReaction> = emptyList(),
    @SerialName("reply_count")
    val replyCount: Int = 0,
)

@Serializable
private data class SlackEdited(
    @SerialName("ts")
    val timestamp: String,
)

@Serializable
private data class SlackReaction(
    val name: String = "",
    val count: Int = 0,
)

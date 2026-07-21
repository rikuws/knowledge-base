package io.knowledgebase.connectors.confluence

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
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import java.io.IOException
import java.net.URI
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

data class ConfluenceApiTransportConfig(
    val baseUrl: String,
    val maximumRetries: Int = 3,
    val initialRetryDelayMillis: Long = 250,
    val maximumRetryDelayMillis: Long = 30_000,
    val maximumRetryAfterSeconds: Long = 60,
    val connectTimeoutMillis: Long = 10_000,
    val requestTimeoutMillis: Long = 30_000,
    val socketTimeoutMillis: Long = 30_000,
) {
    init {
        requireSecureConnectorUrl(baseUrl, "Confluence base URL")
        require(maximumRetries in 0..5) { "Confluence maximum retries must be between 0 and 5" }
        require(initialRetryDelayMillis in 1..10_000) {
            "Confluence initial retry delay must be between 1 and 10000 milliseconds"
        }
        require(maximumRetryDelayMillis in initialRetryDelayMillis..60_000) {
            "Confluence maximum retry delay must be between the initial delay and 60000 milliseconds"
        }
        require(maximumRetryAfterSeconds in 1..300) {
            "Confluence maximum Retry-After must be between 1 and 300 seconds"
        }
        require(connectTimeoutMillis in 10..300_000) {
            "Confluence connect timeout must be between 10 and 300000 milliseconds"
        }
        require(requestTimeoutMillis in 10..300_000) {
            "Confluence request timeout must be between 10 and 300000 milliseconds"
        }
        require(socketTimeoutMillis in 10..300_000) {
            "Confluence socket timeout must be between 10 and 300000 milliseconds"
        }
    }
}

/** Atlassian Cloud REST transport. Credentials stay behind [HttpAuthorizationProvider]. */
class ConfluenceApiTransport(
    private val client: HttpClient,
    private val authorization: HttpAuthorizationProvider,
    private val config: ConfluenceApiTransportConfig,
    private val clock: Clock = Clock.systemUTC(),
    private val retryDelay: suspend (Long) -> Unit = { delay(it) },
) : ConfluenceTransport {
    override suspend fun listSpaces(pageCursor: String?, limit: Int): ConfluencePage<ConfluenceSpace> {
        val authorizationHeader = authorization.authorizationHeader()
        val payload = executeJson<ConfluenceSpacesResponse> {
            client.get("${config.baseUrl.trimEnd('/')}/wiki/api/v2/spaces") {
                authorized(authorizationHeader)
                parameter("limit", limit)
                pageCursor?.let { applyPageCursor(it) }
            }
        }
        return mapPayload {
            ConfluencePage(
                items = payload.results.map { space ->
                    ConfluenceSpace(
                        id = space.id,
                        key = space.key,
                        name = space.name,
                        description = space.description?.plain?.value ?: space.description?.view?.value,
                        webUrl = resolveWebLink(space.links?.webUi),
                        archived = space.status.equals("archived", ignoreCase = true),
                    )
                },
                nextPageCursor = pageToken(payload.links?.next),
            )
        }
    }

    override suspend fun searchContent(
        cql: String,
        pageCursor: String?,
        limit: Int,
    ): ConfluencePage<ConfluenceContent> {
        require(cql.isNotBlank()) { "Confluence CQL must not be blank" }
        require(limit > 0) { "Confluence content search limit must be positive" }
        val authorizationHeader = authorization.authorizationHeader()
        val payload = executeJson<ConfluenceSearchResponse> {
            client.get("${config.baseUrl.trimEnd('/')}/wiki/rest/api/content/search") {
                authorized(authorizationHeader)
                parameter("cql", cql)
                parameter("limit", minOf(limit, CONFLUENCE_SEARCH_PAGE_SIZE_LIMIT))
                parameter("expand", "space,ancestors,body.storage,version,history,metadata.labels")
                pageCursor?.let { applyPageCursor(it) }
            }
        }
        return mapPayload {
            ConfluencePage(
                items = payload.results.map { content ->
                    val body = content.body?.storage
                    ConfluenceContent(
                        id = content.id,
                        spaceKey = content.space?.key.orEmpty(),
                        title = content.title,
                        content = body?.value.orEmpty(),
                        contentFormat = body?.representation ?: "storage",
                        type = content.type,
                        webUrl = resolveWebLink(content.links?.webUi),
                        createdAt = content.history?.createdDate,
                        version = ConfluenceVersion(
                            number = content.version?.number ?: 0,
                            createdAt = content.version?.createdAt ?: content.history?.createdDate ?: Instant.EPOCH.toString(),
                            authorId = content.version?.author?.accountId,
                            message = content.version?.message,
                            minorEdit = content.version?.minorEdit ?: false,
                        ),
                        labels = content.metadata?.labels?.results?.mapTo(sortedSetOf()) { it.name }.orEmpty(),
                        deleted = content.status.equals("trashed", true) || content.status.equals("deleted", true),
                        ancestorIds = content.ancestors.map(ConfluenceApiAncestor::id),
                    )
                },
                nextPageCursor = pageToken(payload.links?.next),
            )
        }
    }

    override suspend fun hasReadRestrictions(contentId: String): Boolean {
        require(contentId.isNotBlank()) { "Confluence content id must not be blank" }
        val authorizationHeader = authorization.authorizationHeader()
        val encodedContentId = contentId.encodeURLPathPart()
        val payload = executeJson<ConfluenceContentRestrictionResponse> {
            client.get(
                "${config.baseUrl.trimEnd('/')}/wiki/rest/api/content/$encodedContentId/restriction/byOperation/read",
            ) {
                authorized(authorizationHeader)
                parameter("expand", "restrictions.user,restrictions.group")
                parameter("limit", 1)
            }
        }
        if (!payload.operation.equals("read", ignoreCase = true)) {
            throw invalidResponse()
        }
        val hasUserRestrictions = payload.restrictions.user.hasEntries()
        val hasGroupRestrictions = payload.restrictions.group.hasEntries()
        return hasUserRestrictions || hasGroupRestrictions
    }

    private fun io.ktor.client.request.HttpRequestBuilder.authorized(value: String) {
        header(HttpHeaders.Authorization, value)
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
                is RequestOutcome.Success -> return outcome.value
                RequestOutcome.InvalidResponse -> throw invalidResponse()
                RequestOutcome.TimedOut -> {
                    if (attempt >= config.maximumRetries) {
                        throw ConnectorException(
                            "Confluence request timed out",
                            failureCode = ConnectorFailureCode.TRANSPORT_TIMEOUT,
                        )
                    }
                    retryDelay(exponentialDelayMillis(attempt))
                    attempt++
                }
                RequestOutcome.TransportFailure -> {
                    if (attempt >= config.maximumRetries) {
                        throw ConnectorException(
                            "Confluence transport was unavailable",
                            failureCode = ConnectorFailureCode.TRANSPORT_UNAVAILABLE,
                        )
                    }
                    retryDelay(exponentialDelayMillis(attempt))
                    attempt++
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
            response.bodyAsChannel().cancel(CancellationException("Discarding failed Confluence response"))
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
    } catch (_: Exception) {
        RequestOutcome.TransportFailure
    }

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
        return ConnectorException("Confluence request failed", failureCode = failureCode)
    }

    private fun invalidResponse(): ConnectorException = ConnectorException(
        "Confluence response was invalid",
        failureCode = ConnectorFailureCode.RESPONSE_INVALID,
    )

    private inline fun <T> mapPayload(block: () -> T): T = try {
        block()
    } catch (failure: ConnectorException) {
        throw failure
    } catch (_: Exception) {
        throw invalidResponse()
    }

    private fun io.ktor.client.request.HttpRequestBuilder.applyPageCursor(serialized: String) {
        val cursor = ApiPageCursor.decode(serialized)
        parameter(cursor.parameter, cursor.value)
    }

    private fun pageToken(nextLink: String?): String? {
        if (nextLink.isNullOrBlank()) return null
        val query = try {
            URI(nextLink).rawQuery
        } catch (_: Exception) {
            null
        } ?: nextLink.substringAfter('?', missingDelimiterValue = "")
        val values = query.split('&').mapNotNull { component ->
            val pieces = component.split('=', limit = 2)
            if (pieces.size != 2) null else {
                URLDecoder.decode(pieces[0], StandardCharsets.UTF_8) to
                    URLDecoder.decode(pieces[1], StandardCharsets.UTF_8)
            }
        }.toMap()
        val parameter = when {
            !values["cursor"].isNullOrBlank() -> "cursor"
            !values["start"].isNullOrBlank() -> "start"
            else -> return null
        }
        return ApiPageCursor(parameter, values.getValue(parameter)).encode()
    }

    private fun resolveWebLink(webLink: String?): String? =
        webLink?.takeIf(String::isNotBlank)?.let {
            if (it.startsWith("https://") || it.startsWith("http://")) it
            else "${config.baseUrl.trimEnd('/')}/${it.trimStart('/')}"
        }

    private data class ApiPageCursor(val parameter: String, val value: String) {
        fun encode(): String {
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
            return "$parameter:$encoded"
        }

        companion object {
            fun decode(serialized: String): ApiPageCursor {
                val parts = serialized.split(':', limit = 2)
                require(parts.size == 2 && parts[0] in setOf("cursor", "start")) {
                    "Invalid Confluence pagination cursor"
                }
                val value = try {
                    Base64.getUrlDecoder().decode(parts[1]).toString(Charsets.UTF_8)
                } catch (failure: Exception) {
                    throw IllegalArgumentException("Invalid Confluence pagination cursor", failure)
                }
                require(value.isNotBlank()) { "Invalid Confluence pagination cursor" }
                return ApiPageCursor(parts[0], value)
            }
        }
    }

    private sealed interface RequestOutcome<out T> {
        data class Success<T>(val value: T) : RequestOutcome<T>
        data class HttpFailure(val status: Int, val retryAfter: String?) : RequestOutcome<Nothing>
        data object TimedOut : RequestOutcome<Nothing>
        data object TransportFailure : RequestOutcome<Nothing>
        data object InvalidResponse : RequestOutcome<Nothing>
    }

    private companion object {
        const val MAX_RETRY_AFTER_LENGTH = 128
    }
}

@Serializable
private data class ConfluenceSpacesResponse(
    val results: List<ConfluenceApiSpace> = emptyList(),
    @SerialName("_links")
    val links: ConfluenceLinks? = null,
)

@Serializable
private data class ConfluenceApiSpace(
    val id: String,
    val key: String,
    val name: String,
    val status: String? = null,
    val description: ConfluenceDescription? = null,
    @SerialName("_links")
    val links: ConfluenceLinks? = null,
)

@Serializable
private data class ConfluenceDescription(
    val plain: ConfluenceBodyValue? = null,
    val view: ConfluenceBodyValue? = null,
)

@Serializable
private data class ConfluenceSearchResponse(
    val results: List<ConfluenceApiContent> = emptyList(),
    @SerialName("_links")
    val links: ConfluenceLinks? = null,
)

@Serializable
private data class ConfluenceApiContent(
    val id: String,
    val type: String = "page",
    val status: String? = null,
    val title: String,
    val space: ConfluenceApiContentSpace? = null,
    val ancestors: List<ConfluenceApiAncestor>,
    val body: ConfluenceBody? = null,
    val version: ConfluenceApiVersion? = null,
    val history: ConfluenceHistory? = null,
    val metadata: ConfluenceMetadata? = null,
    @SerialName("_links")
    val links: ConfluenceLinks? = null,
)

@Serializable
private data class ConfluenceApiContentSpace(val key: String)

@Serializable
private data class ConfluenceApiAncestor(val id: String)

@Serializable
private data class ConfluenceBody(val storage: ConfluenceBodyValue? = null)

@Serializable
private data class ConfluenceBodyValue(
    val value: String = "",
    val representation: String = "storage",
)

@Serializable
private data class ConfluenceApiVersion(
    val number: Long = 0,
    @SerialName("when")
    val createdAt: String? = null,
    @SerialName("by")
    val author: ConfluencePerson? = null,
    val message: String? = null,
    val minorEdit: Boolean = false,
)

@Serializable
private data class ConfluencePerson(val accountId: String? = null)

@Serializable
private data class ConfluenceHistory(val createdDate: String? = null)

@Serializable
private data class ConfluenceMetadata(val labels: ConfluenceLabels? = null)

@Serializable
private data class ConfluenceLabels(val results: List<ConfluenceLabel> = emptyList())

@Serializable
private data class ConfluenceLabel(val name: String)

@Serializable
private data class ConfluenceContentRestrictionResponse(
    val operation: String,
    val restrictions: ConfluenceRestrictionSubjects,
)

@Serializable
private data class ConfluenceRestrictionSubjects(
    val user: ConfluenceRestrictionEntries,
    val group: ConfluenceRestrictionEntries,
)

@Serializable
private data class ConfluenceRestrictionEntries(
    val results: List<JsonElement>,
    val size: Int,
    val totalSize: Int? = null,
) {
    fun hasEntries(): Boolean {
        if (size < 0 || (totalSize != null && totalSize < 0)) {
            throw ConnectorException(
                "Confluence response was invalid",
                failureCode = ConnectorFailureCode.RESPONSE_INVALID,
            )
        }
        return results.isNotEmpty() || size > 0 || (totalSize ?: 0) > 0
    }
}

@Serializable
private data class ConfluenceLinks(
    val next: String? = null,
    @SerialName("webui")
    val webUi: String? = null,
)

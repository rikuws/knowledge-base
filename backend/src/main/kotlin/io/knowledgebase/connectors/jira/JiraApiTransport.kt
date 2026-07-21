package io.knowledgebase.connectors.jira

import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.ConnectorFailureCode
import io.knowledgebase.connectors.HttpAuthorizationProvider
import io.knowledgebase.connectors.requireSecureConnectorUrl
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import java.io.IOException
import java.net.URI
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

data class JiraApiTransportConfig(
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
        requireSecureConnectorUrl(baseUrl, "Jira base URL")
        require(maximumRetries in 0..5) { "Jira maximum retries must be between 0 and 5" }
        require(initialRetryDelayMillis in 1..10_000) {
            "Jira initial retry delay must be between 1 and 10000 milliseconds"
        }
        require(maximumRetryDelayMillis in initialRetryDelayMillis..60_000) {
            "Jira maximum retry delay must be between the initial delay and 60000 milliseconds"
        }
        require(maximumRetryAfterSeconds in 1..300) {
            "Jira maximum Retry-After must be between 1 and 300 seconds"
        }
        require(connectTimeoutMillis in 10..300_000) {
            "Jira connect timeout must be between 10 and 300000 milliseconds"
        }
        require(requestTimeoutMillis in 10..300_000) {
            "Jira request timeout must be between 10 and 300000 milliseconds"
        }
        require(socketTimeoutMillis in 10..300_000) {
            "Jira socket timeout must be between 10 and 300000 milliseconds"
        }
    }
}

/** Jira Cloud REST v3 transport. Credentials stay behind [HttpAuthorizationProvider]. */
class JiraApiTransport(
    private val client: HttpClient,
    private val authorization: HttpAuthorizationProvider,
    private val config: JiraApiTransportConfig,
    private val clock: Clock = Clock.systemUTC(),
    private val retryDelay: suspend (Long) -> Unit = { delay(it) },
) : JiraTransport {
    override suspend fun listProjects(pageCursor: String?, limit: Int): JiraPage<JiraProject> {
        require(limit in 1..100) { "Jira project page size must be between 1 and 100" }
        val startAt = pageCursor?.let { JiraApiPageCursor.decode(it, CursorKind.OFFSET).numericOffset() } ?: 0
        val authorizationHeader = authorization.authorizationHeader()
        val payload = executeJson<JiraProjectsResponse> {
            client.get("${config.baseUrl.trimEnd('/')}/rest/api/3/project/search") {
                authorized(authorizationHeader)
                parameter("startAt", startAt)
                parameter("maxResults", limit)
                parameter("orderBy", "key")
            }
        }
        return mapPayload {
            val items = payload.values.map { project ->
                JiraProject(
                    id = project.id,
                    key = project.key,
                    name = project.name,
                    description = project.description,
                    webUrl = "${config.baseUrl.trimEnd('/')}/browse/${project.key}",
                    archived = project.archived,
                )
            }
            JiraPage(
                items = items,
                nextPageCursor = offsetNextCursor(
                    currentStart = payload.startAt,
                    itemCount = payload.values.size,
                    total = payload.total,
                    isLast = payload.isLast,
                    nextPage = payload.nextPage,
                ),
            )
        }
    }

    override suspend fun searchIssues(
        jql: String,
        pageCursor: String?,
        limit: Int,
    ): JiraPage<JiraIssue> {
        require(jql.isNotBlank() && jql.length <= MAX_JQL_LENGTH) { "Jira JQL must be bounded and non-blank" }
        require(limit in 1..100) { "Jira issue page size must be between 1 and 100" }
        val nextPageToken = pageCursor?.let { JiraApiPageCursor.decode(it, CursorKind.TOKEN).value }
        val authorizationHeader = authorization.authorizationHeader()
        val payload = executeJson<JiraIssueSearchResponse> {
            client.post("${config.baseUrl.trimEnd('/')}/rest/api/3/search/jql") {
                authorized(authorizationHeader)
                contentType(ContentType.Application.Json)
                setBody(
                    JiraIssueSearchRequest(
                        jql = jql,
                        maxResults = limit,
                        nextPageToken = nextPageToken,
                        fields = ISSUE_FIELDS,
                    ),
                )
            }
        }
        if (payload.warningMessages.isNotEmpty() || payload.warnings.isNotEmpty()) {
            // Search warnings can mean Jira returned only a partial result set. A partial
            // page must never be allowed to drive full-snapshot tombstones downstream.
            throw invalidResponse()
        }
        return mapPayload {
            val items = payload.issues.map(::mapIssue)
            val nextCursor = when {
                payload.isLast -> null
                payload.nextPageToken.isNullOrBlank() -> throw invalidResponse()
                payload.nextPageToken.length > MAX_PAGE_TOKEN_LENGTH || '\u0000' in payload.nextPageToken -> {
                    throw invalidResponse()
                }
                else -> JiraApiPageCursor(CursorKind.TOKEN, payload.nextPageToken).encode()
            }
            JiraPage(items, nextCursor)
        }
    }

    override suspend fun listComments(
        issueId: String,
        pageCursor: String?,
        limit: Int,
    ): JiraPage<JiraComment> {
        require(issueId.matches(JIRA_NUMERIC_ID)) { "Jira comment request requires a numeric issue id" }
        require(limit in 1..100) { "Jira comment page size must be between 1 and 100" }
        val startAt = pageCursor?.let { JiraApiPageCursor.decode(it, CursorKind.OFFSET).numericOffset() } ?: 0
        val authorizationHeader = authorization.authorizationHeader()
        val payload = executeJson<JiraCommentsResponse> {
            client.get("${config.baseUrl.trimEnd('/')}/rest/api/3/issue/$issueId/comment") {
                authorized(authorizationHeader)
                parameter("startAt", startAt)
                parameter("maxResults", limit)
                parameter("orderBy", "created")
            }
        }
        return mapPayload {
            val items = payload.comments.map { comment ->
                JiraComment(
                    id = comment.id,
                    body = JiraAdfRenderer.render(comment.body),
                    author = comment.author?.toPerson(),
                    createdAt = normalizeJiraTimestamp(comment.created),
                    updatedAt = normalizeJiraTimestamp(comment.updated),
                    visibilityRestricted =
                        (comment.visibility != null && comment.visibility !is JsonNull) || comment.jsdPublic == false,
                )
            }
            JiraPage(
                items = items,
                nextPageCursor = offsetNextCursor(
                    currentStart = payload.startAt,
                    itemCount = payload.comments.size,
                    total = payload.total,
                    isLast = payload.startAt.toLong() + payload.comments.size.toLong() >= payload.total.toLong(),
                    nextPage = null,
                ),
            )
        }
    }

    private fun mapIssue(issue: JiraApiIssue): JiraIssue {
        val fields = issue.fields
        return JiraIssue(
            id = issue.id,
            key = issue.key,
            projectId = fields.project.id,
            projectKey = fields.project.key,
            summary = fields.summary,
            description = JiraAdfRenderer.render(fields.description),
            issueType = fields.issueType?.toNamedValue(),
            status = fields.status?.toNamedValue(),
            statusCategory = fields.status?.statusCategory?.name,
            priority = fields.priority?.toNamedValue(),
            resolution = fields.resolution?.toNamedValue(),
            labels = fields.labels.toSortedSet(),
            components = fields.components.mapTo(sortedSetOf()) { it.name },
            fixVersions = fields.fixVersions.mapTo(sortedSetOf()) { it.name },
            assignee = fields.assignee?.toPerson(),
            reporter = fields.reporter?.toPerson(),
            creator = fields.creator?.toPerson(),
            parent = fields.parent?.let { JiraIssueParent(it.id, it.key) },
            createdAt = normalizeJiraTimestamp(fields.created),
            updatedAt = normalizeJiraTimestamp(fields.updated)
                ?: throw invalidResponse(),
            resolutionDate = normalizeJiraTimestamp(fields.resolutionDate),
            securityRestricted = fields.security != null && fields.security !is JsonNull,
        )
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
                            "Jira request timed out",
                            failureCode = ConnectorFailureCode.TRANSPORT_TIMEOUT,
                        )
                    }
                    retryDelay(exponentialDelayMillis(attempt))
                    attempt++
                }
                RequestOutcome.TransportFailure -> {
                    if (attempt >= config.maximumRetries) {
                        throw ConnectorException(
                            "Jira transport was unavailable",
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
            response.bodyAsChannel().cancel(CancellationException("Discarding failed Jira response"))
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
        return ConnectorException("Jira request failed", failureCode = failureCode)
    }

    private fun invalidResponse(): ConnectorException = ConnectorException(
        "Jira response was invalid",
        failureCode = ConnectorFailureCode.RESPONSE_INVALID,
    )

    private inline fun <T> mapPayload(block: () -> T): T = try {
        block()
    } catch (failure: ConnectorException) {
        if (failure.failureCode == ConnectorFailureCode.RESPONSE_INVALID) throw failure
        throw invalidResponse()
    } catch (_: Exception) {
        throw invalidResponse()
    }

    private fun io.ktor.client.request.HttpRequestBuilder.authorized(value: String) {
        header(HttpHeaders.Authorization, value)
        accept(ContentType.Application.Json)
        timeout {
            connectTimeoutMillis = config.connectTimeoutMillis
            requestTimeoutMillis = config.requestTimeoutMillis
            socketTimeoutMillis = config.socketTimeoutMillis
        }
    }

    private fun offsetNextCursor(
        currentStart: Int,
        itemCount: Int,
        total: Int,
        isLast: Boolean,
        nextPage: String?,
    ): String? {
        if (currentStart < 0 || itemCount < 0 || total < 0 || currentStart > total) {
            throw invalidResponse()
        }
        val endExclusive = currentStart.toLong() + itemCount.toLong()
        if (endExclusive > Int.MAX_VALUE) throw invalidResponse()
        if (isLast || endExclusive >= total.toLong()) return null
        if (itemCount == 0) throw invalidResponse()
        val nextStart = nextPage?.let(::startAtFromNextPage) ?: endExclusive.toInt()
        if (nextStart <= currentStart || nextStart > total) {
            throw invalidResponse()
        }
        return JiraApiPageCursor(CursorKind.OFFSET, nextStart.toString()).encode()
    }

    private fun startAtFromNextPage(nextPage: String): Int {
        if (nextPage.isBlank() || nextPage.length > MAX_NEXT_PAGE_LENGTH) {
            throw invalidResponse()
        }
        val query = runCatching { URI(nextPage).rawQuery }
            .getOrNull()
            ?: nextPage.substringAfter('?', missingDelimiterValue = "")
        val startAt = try {
            query.split('&').mapNotNull { component ->
                val pieces = component.split('=', limit = 2)
                if (pieces.size != 2) null else {
                    URLDecoder.decode(pieces[0], StandardCharsets.UTF_8) to
                        URLDecoder.decode(pieces[1], StandardCharsets.UTF_8)
                }
            }.firstOrNull { it.first == "startAt" }?.second?.toIntOrNull()
        } catch (_: Exception) {
            throw invalidResponse()
        }
        return startAt?.takeIf { it >= 0 }
            ?: throw invalidResponse()
    }

    private fun JiraApiPerson.toPerson(): JiraPerson = JiraPerson(accountId, displayName)

    private fun JiraApiNamedValue.toNamedValue(): JiraNamedValue = JiraNamedValue(id, name)

    private data class JiraApiPageCursor(
        val kind: CursorKind,
        val value: String,
    ) {
        fun encode(): String {
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
            return "${kind.serialized}:$encoded"
        }

        fun numericOffset(): Int = value.toIntOrNull()?.takeIf { it >= 0 }
            ?: throw IllegalArgumentException("Invalid Jira pagination cursor")

        companion object {
            fun decode(serialized: String, expected: CursorKind): JiraApiPageCursor {
                require(serialized.length in 3..MAX_SERIALIZED_CURSOR_LENGTH && '\u0000' !in serialized) {
                    "Invalid Jira pagination cursor"
                }
                val parts = serialized.split(':', limit = 2)
                require(parts.size == 2 && parts[0] == expected.serialized) {
                    "Invalid Jira pagination cursor"
                }
                val value = try {
                    Base64.getUrlDecoder().decode(parts[1]).toString(Charsets.UTF_8)
                } catch (failure: Exception) {
                    throw IllegalArgumentException("Invalid Jira pagination cursor", failure)
                }
                require(value.isNotBlank() && value.length <= MAX_PAGE_TOKEN_LENGTH && '\u0000' !in value) {
                    "Invalid Jira pagination cursor"
                }
                return JiraApiPageCursor(expected, value)
            }
        }
    }

    private enum class CursorKind(val serialized: String) {
        OFFSET("offset"),
        TOKEN("token"),
    }

    private sealed interface RequestOutcome<out T> {
        data class Success<T>(val value: T) : RequestOutcome<T>
        data class HttpFailure(val status: Int, val retryAfter: String?) : RequestOutcome<Nothing>
        data object TimedOut : RequestOutcome<Nothing>
        data object TransportFailure : RequestOutcome<Nothing>
        data object InvalidResponse : RequestOutcome<Nothing>
    }

    private companion object {
        const val MAX_JQL_LENGTH = 4_096
        const val MAX_PAGE_TOKEN_LENGTH = 4_096
        const val MAX_SERIALIZED_CURSOR_LENGTH = 8_192
        const val MAX_NEXT_PAGE_LENGTH = 8_192
        const val MAX_RETRY_AFTER_LENGTH = 128
        val JIRA_NUMERIC_ID = Regex("[0-9]{1,128}")
        val ISSUE_FIELDS = listOf(
            "summary",
            "description",
            "issuetype",
            "status",
            "priority",
            "resolution",
            "labels",
            "components",
            "fixVersions",
            "assignee",
            "reporter",
            "creator",
            "parent",
            "created",
            "updated",
            "resolutiondate",
            "project",
            "security",
        )
    }
}

@Serializable
private data class JiraProjectsResponse(
    val values: List<JiraApiProject> = emptyList(),
    val startAt: Int = 0,
    val maxResults: Int = 0,
    val total: Int = 0,
    val isLast: Boolean = false,
    val nextPage: String? = null,
)

@Serializable
private data class JiraApiProject(
    val id: String,
    val key: String,
    val name: String,
    val description: String? = null,
    val archived: Boolean = false,
)

@Serializable
private data class JiraIssueSearchRequest(
    val jql: String,
    val maxResults: Int,
    val nextPageToken: String? = null,
    val fields: List<String>,
    val fieldsByKeys: Boolean = true,
)

@Serializable
private data class JiraIssueSearchResponse(
    val issues: List<JiraApiIssue> = emptyList(),
    val nextPageToken: String? = null,
    val isLast: Boolean = false,
    val warningMessages: List<String> = emptyList(),
    /** Enhanced search warnings are structured objects in current Jira Cloud responses. */
    val warnings: List<JsonElement> = emptyList(),
)

@Serializable
private data class JiraApiIssue(
    val id: String,
    val key: String,
    val fields: JiraApiIssueFields,
)

@Serializable
private data class JiraApiIssueFields(
    val project: JiraApiProjectReference,
    val summary: String,
    val description: JsonElement? = null,
    val issuetype: JiraApiNamedValue? = null,
    val status: JiraApiStatus? = null,
    val priority: JiraApiNamedValue? = null,
    val resolution: JiraApiNamedValue? = null,
    val labels: List<String> = emptyList(),
    val components: List<JiraApiNamedValue> = emptyList(),
    val fixVersions: List<JiraApiNamedValue> = emptyList(),
    val assignee: JiraApiPerson? = null,
    val reporter: JiraApiPerson? = null,
    val creator: JiraApiPerson? = null,
    val parent: JiraApiIssueParent? = null,
    val created: String? = null,
    val updated: String,
    val resolutiondate: String? = null,
    val security: JsonElement? = null,
) {
    val issueType: JiraApiNamedValue?
        get() = issuetype
    val resolutionDate: String?
        get() = resolutiondate
}

@Serializable
private data class JiraApiProjectReference(
    val id: String,
    val key: String,
)

@Serializable
private data class JiraApiNamedValue(
    val id: String? = null,
    val name: String,
)

@Serializable
private data class JiraApiStatus(
    val id: String? = null,
    val name: String,
    val statusCategory: JiraApiStatusCategory? = null,
) {
    fun toNamedValue(): JiraNamedValue = JiraNamedValue(id, name)
}

@Serializable
private data class JiraApiStatusCategory(
    val name: String,
)

@Serializable
private data class JiraApiPerson(
    val accountId: String? = null,
    val displayName: String? = null,
)

@Serializable
private data class JiraApiIssueParent(
    val id: String,
    val key: String? = null,
)

@Serializable
private data class JiraCommentsResponse(
    val comments: List<JiraApiComment> = emptyList(),
    val startAt: Int = 0,
    val maxResults: Int = 0,
    val total: Int = 0,
)

@Serializable
private data class JiraApiComment(
    val id: String,
    val body: JsonElement? = null,
    val author: JiraApiPerson? = null,
    val created: String? = null,
    val updated: String? = null,
    val visibility: JsonElement? = null,
    /** Jira Service Management marks internal agent notes as non-public. */
    val jsdPublic: Boolean? = null,
)

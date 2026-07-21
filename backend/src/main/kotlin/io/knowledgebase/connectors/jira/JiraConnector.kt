package io.knowledgebase.connectors.jira

import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.DocumentTombstone
import io.knowledgebase.connectors.NormalizedDocument
import io.knowledgebase.connectors.NormalizedDocumentKind
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.SourceDescriptor
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import kotlinx.serialization.Serializable

@Serializable
data class JiraProject(
    val id: String,
    val key: String,
    val name: String,
    val description: String? = null,
    val webUrl: String? = null,
    val archived: Boolean = false,
) {
    init {
        require(id.matches(JIRA_NUMERIC_ID)) { "Jira project id must be numeric" }
        require(key.matches(JIRA_KEY)) { "Jira project key must be a bounded identifier" }
        require(name.isNotBlank()) { "Jira project name must not be blank" }
    }
}

@Serializable
data class JiraPerson(
    val accountId: String? = null,
    val displayName: String? = null,
)

@Serializable
data class JiraNamedValue(
    val id: String? = null,
    val name: String,
)

@Serializable
data class JiraIssueParent(
    val id: String,
    val key: String? = null,
)

@Serializable
data class JiraIssue(
    val id: String,
    val key: String,
    val projectId: String,
    val projectKey: String,
    val summary: String,
    /** Safe Markdown rendered from Jira's Atlassian Document Format. */
    val description: String = "",
    val issueType: JiraNamedValue? = null,
    val status: JiraNamedValue? = null,
    val statusCategory: String? = null,
    val priority: JiraNamedValue? = null,
    val resolution: JiraNamedValue? = null,
    val labels: Set<String> = emptySet(),
    val components: Set<String> = emptySet(),
    val fixVersions: Set<String> = emptySet(),
    val assignee: JiraPerson? = null,
    val reporter: JiraPerson? = null,
    val creator: JiraPerson? = null,
    val parent: JiraIssueParent? = null,
    val createdAt: String? = null,
    val updatedAt: String,
    val resolutionDate: String? = null,
    /** A non-null Jira issue-security level is conservatively treated as restricted. */
    val securityRestricted: Boolean = false,
) {
    init {
        require(id.matches(JIRA_NUMERIC_ID)) { "Jira issue id must be numeric" }
        require(key.matches(JIRA_ISSUE_KEY)) { "Jira issue key must be a bounded identifier" }
        require(projectId.matches(JIRA_NUMERIC_ID)) { "Jira issue project id must be numeric" }
        require(projectKey.matches(JIRA_KEY)) { "Jira issue project key must be a bounded identifier" }
        require(summary.isNotBlank()) { "Jira issue summary must not be blank" }
        require(updatedAt.isNotBlank()) { "Jira issue updated timestamp must not be blank" }
    }
}

@Serializable
data class JiraComment(
    val id: String,
    /** Safe Markdown rendered from Jira's Atlassian Document Format. */
    val body: String,
    val author: JiraPerson? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    /** Jira role/group visibility makes a comment unsafe for a source-wide ACL. */
    val visibilityRestricted: Boolean = false,
) {
    init {
        require(id.matches(JIRA_NUMERIC_ID)) { "Jira comment id must be numeric" }
    }
}

data class JiraPage<T>(
    val items: List<T>,
    val nextPageCursor: String? = null,
)

/** Authentication and Jira Cloud client details remain transport-owned. */
interface JiraTransport {
    suspend fun listProjects(
        pageCursor: String?,
        limit: Int,
    ): JiraPage<JiraProject>

    suspend fun searchIssues(
        jql: String,
        pageCursor: String?,
        limit: Int,
    ): JiraPage<JiraIssue>

    suspend fun listComments(
        issueId: String,
        pageCursor: String?,
        limit: Int,
    ): JiraPage<JiraComment>
}

data class JiraConnectorConfig(
    val siteId: String,
    val siteName: String,
    /** Local Knowledge project scopes, not Jira project ids. */
    val projectIds: Set<String> = emptySet(),
    /** Human-facing Jira keys accepted only during initial discovery. */
    val projectKeys: Set<String> = emptySet(),
    /** Immutable upstream Jira ids used to reconstruct persisted sources. */
    val jiraProjectIds: Set<String> = emptySet(),
    val baseUrl: String? = null,
    val pageSize: Int = 100,
    val maximumPages: Int = 1_000,
    val maximumProjects: Int = 10_000,
    val maximumIssues: Int = 100_000,
    val maximumCommentsPerIssue: Int = 10_000,
) {
    init {
        require(siteId.matches(JIRA_KEY)) { "Jira site id must be a bounded identifier" }
        require(siteName.isNotBlank() && siteName.length <= 200) {
            "Jira site name must be between 1 and 200 characters"
        }
        require(projectKeys.isNotEmpty() || jiraProjectIds.isNotEmpty()) {
            "Jira connector requires project keys or immutable project ids"
        }
        require(projectKeys.size + jiraProjectIds.size <= MAX_CONFIGURED_PROJECTS) {
            "Jira connector must contain at most $MAX_CONFIGURED_PROJECTS project selectors"
        }
        require(projectKeys.all { it.matches(JIRA_KEY) }) {
            "Jira project keys must be bounded identifiers"
        }
        require(jiraProjectIds.all { it.matches(JIRA_NUMERIC_ID) }) {
            "Jira project ids must be numeric"
        }
        require(projectIds.size <= 100 && projectIds.all { it.isNotBlank() && it.length <= 256 }) {
            "Knowledge project ids must be between 1 and 256 characters"
        }
        require(pageSize in 1..100) { "Jira page size must be between 1 and 100" }
        require(maximumPages in 1..10_000) { "Jira maximum pages must be between 1 and 10000" }
        require(maximumProjects in 1..100_000) { "Jira maximum projects must be between 1 and 100000" }
        require(maximumIssues in 1..1_000_000) { "Jira maximum issues must be between 1 and 1000000" }
        require(maximumCommentsPerIssue in 1..100_000) {
            "Jira maximum comments per issue must be between 1 and 100000"
        }
    }

    private companion object {
        const val MAX_CONFIGURED_PROJECTS = 100
    }
}

class JiraConnector(
    private val config: JiraConnectorConfig,
    private val transport: JiraTransport,
    private val clock: Clock = Clock.systemUTC(),
) : SourceConnector {
    override val connectorType: String = "jira"

    override suspend fun discoverSources(): List<SourceDescriptor> {
        val projects = paginate(
            label = "Jira project",
            maximumItems = config.maximumProjects,
        ) { cursor -> transport.listProjects(cursor, config.pageSize) }
            .distinctBy(JiraProject::id)
            .filterNot(JiraProject::archived)
        val selected = projects.filter { project ->
            project.key in config.projectKeys || project.id in config.jiraProjectIds
        }
        val unavailablePersistedIds = config.jiraProjectIds - selected.mapTo(mutableSetOf(), JiraProject::id)
        if (unavailablePersistedIds.isNotEmpty()) {
            throw ConnectorException("A configured Jira project is unavailable")
        }
        return selected.map(::sourceFor).distinctBy(SourceDescriptor::id).sortedBy(SourceDescriptor::id)
    }

    override suspend fun ingest(
        source: SourceDescriptor,
        checkpoint: ConnectorCheckpoint,
    ): ConnectorBatch {
        require(source.connectorType == connectorType) { "Source is not a Jira source" }
        val jiraProjectId = source.metadata[JIRA_PROJECT_ID]
            ?: throw IllegalArgumentException("Jira source has no immutable project id")
        require(jiraProjectId.matches(JIRA_NUMERIC_ID)) { "Jira source project id is invalid" }
        require(source.id == sourceId(jiraProjectId)) { "Jira source id does not match its project id" }

        val issues = paginate(
            label = "Jira issue",
            maximumItems = config.maximumIssues,
        ) { cursor ->
            transport.searchIssues(projectJql(jiraProjectId), cursor, config.pageSize)
        }
        if (issues.any { it.projectId != jiraProjectId }) {
            throw ConnectorException("Jira issue search crossed its configured project boundary")
        }
        val latestIssues = issues
            .groupBy(JiraIssue::id)
            .map { (_, versions) ->
                versions.maxWith(compareBy<JiraIssue> { normalizedInstant(it.updatedAt) }.thenBy(JiraIssue::key))
            }
            .sortedBy(JiraIssue::id)
        val restrictedIssueCount = latestIssues.count(JiraIssue::securityRestricted)
        var restrictedCommentCount = 0L
        val currentDocuments = latestIssues
            .filterNot(JiraIssue::securityRestricted)
            .map { issue ->
                val comments = paginate(
                    label = "Jira comment",
                    maximumItems = config.maximumCommentsPerIssue,
                ) { cursor -> transport.listComments(issue.id, cursor, config.pageSize) }
                    .groupBy(JiraComment::id)
                    .map { (_, versions) ->
                        versions.maxWith(compareBy<JiraComment> { normalizedInstant(it.updatedAt ?: it.createdAt) })
                    }
                    .sortedWith(compareBy<JiraComment> { normalizedInstant(it.createdAt ?: it.updatedAt) }.thenBy(JiraComment::id))
                restrictedCommentCount += comments.count(JiraComment::visibilityRestricted).toLong()
                normalize(source, issue, comments.filterNot(JiraComment::visibilityRestricted))
            }

        val currentHashes = currentDocuments.associate { it.id to it.contentHash }
        val currentExternalIds = currentDocuments.associate { it.id to it.externalId }
        val changed = currentDocuments.filter { checkpoint.documentHashes[it.id] != it.contentHash }
        val deletedAt = clock.instant().toString()
        val tombstones = (checkpoint.documentHashes.keys - currentHashes.keys).sorted().map { documentId ->
            DocumentTombstone(
                documentId = documentId,
                sourceId = source.id,
                externalId = checkpoint.documentExternalIds[documentId]
                    ?: throw ConnectorException("Jira checkpoint is missing a document external id"),
                deletedAt = deletedAt,
                previousContentHash = checkpoint.documentHashes[documentId],
            )
        }
        val cursorMaterial = currentDocuments.joinToString(separator = "\n") { document ->
            "${document.externalId}\u0000${document.version.orEmpty()}\u0000${document.contentHash}"
        }
        val warnings = buildList {
            if (restrictedIssueCount > 0) add("jira_restricted_issues_skipped:$restrictedIssueCount")
            if (restrictedCommentCount > 0) add("jira_restricted_comments_skipped:$restrictedCommentCount")
        }
        return ConnectorBatch(
            source = source,
            documents = changed,
            tombstones = tombstones,
            checkpoint = ConnectorCheckpoint(
                cursor = "jira-v1:${ConnectorDigests.sha256(projectJql(jiraProjectId) + "\u0000" + cursorMaterial)}",
                documentHashes = currentHashes,
                documentExternalIds = currentExternalIds,
                delegatedCursors = checkpoint.delegatedCursors,
            ),
            fullSnapshot = true,
            warnings = warnings,
        )
    }

    private suspend fun <T> paginate(
        label: String,
        maximumItems: Int,
        fetch: suspend (String?) -> JiraPage<T>,
    ): List<T> {
        val items = mutableListOf<T>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pageCount = 0
        do {
            if (pageCount++ >= config.maximumPages) {
                throw ConnectorException("$label pagination exceeded the configured page limit")
            }
            cursor?.let {
                if (!seenCursors.add(it)) throw ConnectorException("$label pagination cursor repeated")
            }
            val page = fetch(cursor)
            if (items.size + page.items.size > maximumItems) {
                throw ConnectorException("$label pagination exceeded the configured item limit")
            }
            items += page.items
            cursor = page.nextPageCursor?.takeIf(String::isNotBlank)
        } while (cursor != null)
        return items
    }

    private fun normalize(
        source: SourceDescriptor,
        issue: JiraIssue,
        comments: List<JiraComment>,
    ): NormalizedDocument {
        val externalId = externalId(issue.id)
        val createdAt = normalizeJiraTimestamp(issue.createdAt)
        val issueUpdatedAt = normalizeJiraTimestamp(issue.updatedAt)
            ?: throw ConnectorException("Jira issue updated timestamp was unavailable")
        val commentUpdatedAt = comments.mapNotNull { normalizeJiraTimestamp(it.updatedAt ?: it.createdAt) }.maxOrNull()
        val modifiedAt = listOfNotNull(issueUpdatedAt, commentUpdatedAt).maxOrNull()
        val authorIds = buildSet {
            issue.reporter?.accountId?.let(::add)
            issue.creator?.accountId?.let(::add)
            comments.mapNotNullTo(this) { it.author?.accountId }
        }
        val metadata = buildMap {
            put("siteId", config.siteId)
            put(JIRA_PROJECT_ID, issue.projectId)
            put(JIRA_PROJECT_KEY, issue.projectKey)
            put("issueId", issue.id)
            put("issueKey", issue.key)
            put("summary", issue.summary)
            put("commentCount", comments.size.toString())
            put("updatedAt", issueUpdatedAt)
            createdAt?.let { put("createdAt", it) }
            normalizeJiraTimestamp(issue.resolutionDate)?.let { put("resolutionDate", it) }
            issue.issueType?.let { put("issueType", it.name) }
            issue.status?.let { put("status", it.name) }
            issue.statusCategory?.let { put("statusCategory", it) }
            issue.priority?.let { put("priority", it.name) }
            issue.resolution?.let { put("resolution", it.name) }
            issue.assignee?.accountId?.let { put("assigneeId", it) }
            issue.assignee?.displayName?.let { put("assigneeName", it) }
            issue.reporter?.accountId?.let { put("reporterId", it) }
            issue.reporter?.displayName?.let { put("reporterName", it) }
            issue.creator?.accountId?.let { put("creatorId", it) }
            issue.creator?.displayName?.let { put("creatorName", it) }
            issue.parent?.id?.let { put("parentIssueId", it) }
            issue.parent?.key?.let { put("parentIssueKey", it) }
            if (authorIds.isNotEmpty()) put("authorIds", authorIds.sorted().joinToString(","))
            if (issue.labels.isNotEmpty()) put("labels", issue.labels.sorted().joinToString(","))
            if (issue.components.isNotEmpty()) put("components", issue.components.sorted().joinToString(","))
            if (issue.fixVersions.isNotEmpty()) put("fixVersions", issue.fixVersions.sorted().joinToString(","))
            val tags = (issue.labels + issue.components).sorted()
            if (tags.isNotEmpty()) put("tags", tags.joinToString(","))
            issue.assignee?.accountId?.let { put("ownerId", it) }
            issue.assignee?.displayName?.let { put("ownerName", it) }
            issue.parent?.id?.let {
                put("relatedIds", ConnectorDigests.stableDocumentId(source.id, externalId(it)))
            }
        }
        val content = issueMarkdown(issue, issueUpdatedAt, comments)
        val hashMaterial = buildString {
            append(content)
            metadata.toSortedMap().forEach { (key, value) ->
                append('\u0000').append(key).append('\u0000').append(value)
            }
        }
        return NormalizedDocument(
            id = ConnectorDigests.stableDocumentId(source.id, externalId),
            sourceId = source.id,
            externalId = externalId,
            projectIds = source.projectIds,
            title = "${issue.key}: ${issue.summary}",
            content = content,
            kind = NormalizedDocumentKind.ISSUE,
            mimeType = "text/markdown",
            uri = config.baseUrl?.trimEnd('/')?.let { "$it/browse/${issue.key}" },
            parentId = issue.parent?.id?.let { ConnectorDigests.stableDocumentId(source.id, externalId(it)) },
            authorIds = authorIds,
            sourceCreatedAt = createdAt,
            sourceModifiedAt = modifiedAt,
            version = issueUpdatedAt,
            contentHash = ConnectorDigests.sha256(hashMaterial),
            metadata = metadata,
        )
    }

    private fun issueMarkdown(
        issue: JiraIssue,
        issueUpdatedAt: String,
        comments: List<JiraComment>,
    ): String = buildString {
        append("# ").append(markdownInline(issue.key)).append(": ").append(markdownInline(issue.summary)).append("\n\n")
        issue.status?.name?.let { append("- Status: ").append(markdownInline(it)).append('\n') }
        issue.issueType?.name?.let { append("- Type: ").append(markdownInline(it)).append('\n') }
        issue.priority?.name?.let { append("- Priority: ").append(markdownInline(it)).append('\n') }
        issue.assignee?.displayName?.let { append("- Assignee: ").append(markdownInline(it)).append('\n') }
        issue.reporter?.displayName?.let { append("- Reporter: ").append(markdownInline(it)).append('\n') }
        append("- Updated: ").append(issueUpdatedAt).append("\n\n")
        append("## Description\n\n")
        append(issue.description.trim().ifBlank { "No description provided." }).append('\n')
        if (comments.isNotEmpty()) {
            append("\n## Comments\n")
            comments.forEach { comment ->
                val author = comment.author?.displayName?.takeIf(String::isNotBlank) ?: "Unknown author"
                val timestamp = normalizeJiraTimestamp(comment.updatedAt ?: comment.createdAt)
                append("\n### ").append(markdownInline(author))
                timestamp?.let { append(" — ").append(it) }
                append("\n\n")
                append(comment.body.trim().ifBlank { "No comment body." }).append('\n')
            }
        }
    }.trimEnd()

    private fun sourceFor(project: JiraProject): SourceDescriptor = SourceDescriptor(
        id = sourceId(project.id),
        connectorType = connectorType,
        displayName = "${config.siteName} / ${project.name}",
        projectIds = config.projectIds,
        location = project.webUrl ?: config.baseUrl,
        metadata = buildMap {
            put("siteId", config.siteId)
            put("siteName", config.siteName)
            put(JIRA_PROJECT_ID, project.id)
            put(JIRA_PROJECT_KEY, project.key)
            put("projectName", project.name)
            project.description?.let { put("description", it) }
        },
    )

    private fun sourceId(jiraProjectId: String): String = "jira:${config.siteId}:project:$jiraProjectId"

    private fun externalId(issueId: String): String = "issue:$issueId"

    private fun projectJql(jiraProjectId: String): String = "project = $jiraProjectId ORDER BY id ASC"

    private companion object {
        const val JIRA_PROJECT_ID = "projectId"
        const val JIRA_PROJECT_KEY = "projectKey"
    }
}

internal fun normalizeJiraTimestamp(value: String?): String? {
    val candidate = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val instant = runCatching { Instant.parse(candidate) }
        .recoverCatching { OffsetDateTime.parse(candidate, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant() }
        .recoverCatching { OffsetDateTime.parse(candidate, JIRA_COMPACT_OFFSET_TIME).toInstant() }
        .getOrElse { throw ConnectorException("Jira timestamp was invalid", it) }
    return instant.toString()
}

private fun normalizedInstant(value: String?): Instant =
    normalizeJiraTimestamp(value)?.let(Instant::parse) ?: Instant.EPOCH

private fun markdownInline(value: String): String = value
    .lineSequence()
    .joinToString(" ", transform = String::trim)
    .replace(Regex("\\s+"), " ")
    .trim()
    .replace("\\", "\\\\")
    .replace(Regex("([`*_{}\\[\\]<>#])"), "\\\\$1")

private val JIRA_COMPACT_OFFSET_TIME = DateTimeFormatterBuilder()
    .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
    .appendOffset("+HHMM", "Z")
    .toFormatter()
private val JIRA_NUMERIC_ID = Regex("[0-9]{1,128}")
private val JIRA_KEY = Regex("[A-Za-z0-9_-]{1,128}")
private val JIRA_ISSUE_KEY = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")

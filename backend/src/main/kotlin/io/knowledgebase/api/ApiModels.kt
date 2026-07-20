package io.knowledgebase.api

import io.knowledgebase.connectors.SecretReference
import io.knowledgebase.connectors.requireSecureConnectorUrl
import io.knowledgebase.ingestion.CocoIndexDefaults
import io.knowledgebase.ingestion.requireCocoIndexGlobs
import io.knowledgebase.model.AnswerDetail
import kotlinx.serialization.Serializable

@Serializable
data class WorkspaceView(
    val id: String = "knowledge-workspace",
    val name: String = "Company knowledge",
    val description: String = "Permission-aware answers grounded in organizational evidence.",
    val productName: String = "Knowledge",
    val generatedAt: String,
)

@Serializable
data class WorkspaceStatsView(
    val documentCount: Int,
    val sourceCount: Int,
    val projectCount: Int,
    val authoritativeCount: Int,
    val reviewCount: Int,
)

@Serializable
data class FreshnessView(
    val status: String,
    val label: String,
    val checkedAt: String? = null,
    val reviewAfter: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class OwnerView(val id: String? = null, val name: String)

@Serializable
data class DocumentView(
    val id: String,
    val title: String,
    val kind: String,
    val summary: String,
    val bodyMarkdown: String,
    val authority: String,
    val freshness: FreshnessView,
    val sourceId: String,
    val sourceLocator: String? = null,
    val owner: OwnerView? = null,
    val tags: List<String> = emptyList(),
    val relatedIds: List<String> = emptyList(),
    val updatedAt: String? = null,
)

@Serializable
data class SourceView(
    val id: String,
    val name: String,
    val kind: String,
    val description: String,
    val status: String,
    val health: String,
    val permission: String,
    val documentCount: Int,
    val lastSyncAt: String? = null,
    val lastError: String? = null,
    val lastErrorStage: String? = null,
    val lastErrorCode: String? = null,
    val authority: String,
)

@Serializable
data class ProjectView(
    val id: String,
    val name: String,
    val summary: String,
    val status: String = "active",
    val ownerName: String? = null,
    val targetDate: String? = null,
    val documentIds: List<String>,
    val sourceIds: List<String>,
    val documents: List<DocumentView> = emptyList(),
)

@Serializable
data class BootstrapResponse(
    val workspace: WorkspaceView,
    val stats: WorkspaceStatsView,
    val documents: List<DocumentView>,
    val recentDocuments: List<DocumentView>,
    val featuredDocuments: List<DocumentView>,
    val projects: List<ProjectView>,
    val sources: List<SourceView>,
    val suggestedQuestions: List<String>,
    val runtime: Map<String, String>,
)

@Serializable
data class ItemsResponse<T>(
    val items: List<T>,
    val total: Int = items.size,
)

@Serializable
data class DocumentResponse(
    val document: DocumentView,
    val related: List<DocumentView>,
)

@Serializable
data class KnowledgeScopeView(
    val type: String = "workspace",
    val id: String? = null,
    val label: String = "All knowledge",
) {
    init {
        require(type in KNOWLEDGE_SCOPE_TYPES) {
            "Knowledge scope type must be workspace, project, source, or document"
        }
        if (type == "workspace") {
            require(id == null) { "Workspace scope must not contain an id" }
        } else {
            require(!id.isNullOrBlank() && id.length <= MAX_SCOPE_ID_LENGTH) {
                "Scoped knowledge requests require an id between 1 and $MAX_SCOPE_ID_LENGTH characters"
            }
        }
    }
}

@Serializable
data class AskApiRequest(
    val question: String,
    val scope: KnowledgeScopeView = KnowledgeScopeView(),
    val detail: AnswerDetail = AnswerDetail.BALANCED,
)

@Serializable
data class CreatePageRequest(
    val question: String,
    val scope: KnowledgeScopeView = KnowledgeScopeView(),
    val detail: AnswerDetail = AnswerDetail.BALANCED,
)

@Serializable
data class CitationView(
    val id: String,
    val number: Int,
    val title: String,
    val excerpt: String,
    val locator: String,
    val documentId: String,
    val sourceId: String,
    val authority: String,
    val freshness: FreshnessView,
    val url: String? = null,
)

@Serializable
data class AnswerView(
    val id: String,
    val question: String,
    val answerMarkdown: String,
    val insufficientEvidence: Boolean,
    val scope: KnowledgeScopeView,
    val citations: List<CitationView>,
    val followUps: List<String>,
    val createdAt: String,
    val confidence: Double,
    val warnings: List<String> = emptyList(),
    val detail: AnswerDetail = AnswerDetail.BALANCED,
)

@Serializable
data class PageSummaryView(
    val id: String,
    val title: String,
    val question: String,
    val scope: KnowledgeScopeView,
    val createdAt: String,
)

@Serializable
data class PageView(
    val id: String,
    val title: String,
    val question: String,
    val bodyMarkdown: String,
    val scope: KnowledgeScopeView,
    val citations: List<CitationView>,
    val createdAt: String,
    val confidence: Double,
    val warnings: List<String> = emptyList(),
    val insufficientEvidence: Boolean = false,
    val detail: AnswerDetail = AnswerDetail.BALANCED,
)

@Serializable
data class FeedbackRequest(
    val rating: String,
    val note: String? = null,
) {
    init {
        require(rating in setOf("helpful", "not_helpful")) {
            "Feedback rating must be helpful or not_helpful"
        }
        require(note == null || note.length <= MAX_FEEDBACK_NOTE_LENGTH) {
            "Feedback note must contain at most $MAX_FEEDBACK_NOTE_LENGTH characters"
        }
    }
}

@Serializable
data class FeedbackResponse(val accepted: Boolean = true)

@Serializable
data class SyncRunView(
    val id: String,
    val sourceId: String,
    val status: String,
    val mode: String,
    val createdAt: String,
    val startedAt: String? = null,
    val finishedAt: String? = null,
    val documentsSeen: Int = 0,
    val chunksWritten: Int = 0,
    val warnings: List<String> = emptyList(),
    val error: String? = null,
    val failureStage: String? = null,
    val failureCode: String? = null,
)

@Serializable
data class SourceSyncResponse(
    val source: SourceView,
    val syncRun: SyncRunView,
)

@Serializable
data class MultiSourceSyncResponse(
    val sources: List<SourceSyncResponse>,
)

@Serializable
data class CreateRepositorySourceRequest(
    val name: String,
    val root: String,
    val projectIds: Set<String> = emptySet(),
    /** Optional CocoIndex code-discovery patterns. Markdown is owned by the Kotlin prose path. */
    val codeAllowGlobs: List<String> = emptyList(),
    val codeDenyGlobs: List<String> = emptyList(),
    val access: SourceReadAccessRequest = SourceReadAccessRequest(),
) {
    init {
        require(name.isNotBlank() && name.length <= MAX_REPOSITORY_NAME_LENGTH) {
            "Repository name must be between 1 and $MAX_REPOSITORY_NAME_LENGTH characters"
        }
        require(root.isNotBlank() && root.length <= MAX_REPOSITORY_ROOT_LENGTH && '\u0000' !in root) {
            "Repository root must be between 1 and $MAX_REPOSITORY_ROOT_LENGTH safe characters"
        }
        require(projectIds.size <= CocoIndexDefaults.maximumProjectIds) {
            "Repository source must contain at most ${CocoIndexDefaults.maximumProjectIds} projects"
        }
        require(projectIds.all { it.isNotBlank() && it.length <= CocoIndexDefaults.maximumProjectIdLength }) {
            "Repository project ids must be between 1 and ${CocoIndexDefaults.maximumProjectIdLength} characters"
        }
        requireCocoIndexGlobs("Repository code allow globs", codeAllowGlobs, allowEmpty = true)
        requireCocoIndexGlobs("Repository code deny globs", codeDenyGlobs, allowEmpty = true)
        requireCocoIndexGlobs(
            "Repository effective code deny globs",
            (CocoIndexDefaults.denyGlobs + codeDenyGlobs).distinct(),
        )
    }
}

/** Explicit source readers. An empty request keeps evidence private to its installer. */
@Serializable
data class SourceReadAccessRequest(
    val users: Set<String> = emptySet(),
    val groups: Set<String> = emptySet(),
    val roles: Set<String> = emptySet(),
    val services: Set<String> = emptySet(),
) {
    init {
        val principals = users + groups + roles + services
        require(principals.size <= MAX_SOURCE_READ_PRINCIPALS) {
            "Source access must contain at most $MAX_SOURCE_READ_PRINCIPALS distinct principals"
        }
        listOf(
            "Source access users" to users,
            "Source access groups" to groups,
            "Source access roles" to roles,
            "Source access services" to services,
        ).forEach { (label, values) ->
            require(values.size <= MAX_SOURCE_READ_PRINCIPALS_PER_KIND) {
                "$label must contain at most $MAX_SOURCE_READ_PRINCIPALS_PER_KIND entries"
            }
            require(values.all { it.isNotBlank() && it.length <= 256 }) {
                "$label must be between 1 and 256 characters"
            }
        }
    }
}

@Serializable
data class CreateSlackSourcesRequest(
    val workspaceId: String,
    val workspaceName: String,
    val channelIds: Set<String>,
    val tokenSecretReference: String,
    val projectIds: Set<String> = emptySet(),
    val workspaceBaseUrl: String? = null,
    val access: SourceReadAccessRequest = SourceReadAccessRequest(),
) {
    init {
        requireBoundedIdentifier(workspaceId, "Slack workspace id")
        require(workspaceName.isNotBlank() && workspaceName.length <= 200) {
            "Slack workspace name must be between 1 and 200 characters"
        }
        requireBoundedAllowlist(channelIds, "Slack channel ids")
        SecretReference(tokenSecretReference)
        requireBoundedProjectIds(projectIds)
        workspaceBaseUrl?.let { requireSecureConnectorUrl(it, "Slack workspace base URL") }
    }
}

@Serializable
data class CreateConfluenceSourcesRequest(
    val siteId: String,
    val siteName: String,
    val baseUrl: String,
    val spaceKeys: Set<String>,
    val usernameSecretReference: String,
    val apiTokenSecretReference: String,
    val projectIds: Set<String> = emptySet(),
    val access: SourceReadAccessRequest = SourceReadAccessRequest(),
) {
    init {
        requireBoundedIdentifier(siteId, "Confluence site id")
        require(siteName.isNotBlank() && siteName.length <= 200) {
            "Confluence site name must be between 1 and 200 characters"
        }
        requireBoundedAllowlist(spaceKeys, "Confluence space keys")
        SecretReference(usernameSecretReference)
        SecretReference(apiTokenSecretReference)
        requireBoundedProjectIds(projectIds)
        requireSecureConnectorUrl(baseUrl, "Confluence base URL")
    }
}

@Serializable
data class CreateJiraSourcesRequest(
    val siteId: String,
    val siteName: String,
    val baseUrl: String,
    val projectKeys: Set<String>,
    val usernameSecretReference: String,
    val apiTokenSecretReference: String,
    val projectIds: Set<String> = emptySet(),
    val access: SourceReadAccessRequest = SourceReadAccessRequest(),
) {
    init {
        requireBoundedIdentifier(siteId, "Jira site id")
        require(siteName.isNotBlank() && siteName.length <= 200) {
            "Jira site name must be between 1 and 200 characters"
        }
        requireBoundedAllowlist(projectKeys, "Jira project keys")
        SecretReference(usernameSecretReference)
        SecretReference(apiTokenSecretReference)
        requireBoundedProjectIds(projectIds)
        requireSecureConnectorUrl(baseUrl, "Jira base URL")
    }
}

@Serializable
data class CreateProjectRequest(
    val name: String,
    val description: String = "",
) {
    init {
        require(name.isNotBlank() && name.length <= MAX_PROJECT_NAME_LENGTH) {
            "Project name must be between 1 and $MAX_PROJECT_NAME_LENGTH characters"
        }
        require(description.length <= MAX_PROJECT_DESCRIPTION_LENGTH) {
            "Project description must contain at most $MAX_PROJECT_DESCRIPTION_LENGTH characters"
        }
    }
}

@Serializable
data class ApiError(val error: String, val message: String)

private fun requireBoundedAllowlist(values: Set<String>, label: String) {
    require(values.size in 1..100) { "$label must contain between 1 and 100 entries" }
    values.forEach { requireBoundedIdentifier(it, label.removeSuffix("s")) }
}

private fun requireBoundedIdentifier(value: String, label: String) {
    require(value.matches(Regex("[A-Za-z0-9_-]{1,128}"))) {
        "$label must be 1 to 128 letters, numbers, underscores, or hyphens"
    }
}

private fun requireBoundedProjectIds(projectIds: Set<String>) {
    require(projectIds.size <= 100) { "Project ids must contain at most 100 entries" }
    require(projectIds.all { it.isNotBlank() && it.length <= 256 }) {
        "Project ids must be between 1 and 256 characters"
    }
}

private const val MAX_SOURCE_READ_PRINCIPALS = 400
private const val MAX_SOURCE_READ_PRINCIPALS_PER_KIND = 100
private const val MAX_SCOPE_ID_LENGTH = 256
private const val MAX_FEEDBACK_NOTE_LENGTH = 2_000
private const val MAX_PROJECT_NAME_LENGTH = 200
private const val MAX_PROJECT_DESCRIPTION_LENGTH = 4_000
private val KNOWLEDGE_SCOPE_TYPES = setOf("workspace", "project", "source", "document")
private const val MAX_REPOSITORY_NAME_LENGTH = 300
private const val MAX_REPOSITORY_ROOT_LENGTH = 4_096

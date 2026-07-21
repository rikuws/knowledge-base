package io.knowledgebase.audit

import io.knowledgebase.api.AnswerView
import io.knowledgebase.api.DocumentResponse
import io.knowledgebase.api.ItemsResponse
import io.knowledgebase.api.MultiSourceSyncResponse
import io.knowledgebase.api.PageView
import io.knowledgebase.api.ProjectView
import io.knowledgebase.api.SourceSyncResponse
import io.knowledgebase.api.SourceView
import io.knowledgebase.api.SyncRunView
import io.knowledgebase.model.SearchResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.CallSetup
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.util.AttributeKey
import java.util.UUID

class OperationalAuditConfiguration {
    lateinit var recorder: AuditRecorder
}

/**
 * Records one allowlisted operational event for every API/MCP response. Bodies
 * are never serialized for audit; only typed IDs, states, and counts are read.
 */
val OperationalAudit = createApplicationPlugin(
    name = "OperationalAudit",
    createConfiguration = ::OperationalAuditConfiguration,
) {
    val recorder = pluginConfig.recorder

    on(CallSetup) { call ->
        classify(call)?.let { operation ->
            val requestId = call.request.headers[REQUEST_ID_HEADER]
                ?.takeIf(SAFE_REQUEST_ID::matches)
                ?: UUID.randomUUID().toString()
            call.response.header(REQUEST_ID_HEADER, requestId)
            call.attributes.put(
                AUDIT_STATE,
                AuditCallState(
                    operation = operation,
                    principalId = call.auditPrincipalId(),
                    requestId = requestId,
                ),
            )
        }
    }

    onCallRespond { call, body ->
        val state = call.attributes.getOrNull(AUDIT_STATE) ?: return@onCallRespond
        if (state.recorded) return@onCallRespond
        state.recorded = true

        val status = (body as? HttpStatusCode) ?: call.response.status() ?: HttpStatusCode.OK
        val details = responseDetails(body)
        recorder.record(
            principalId = state.principalId,
            action = state.operation.action,
            resourceType = state.operation.resourceType,
            resourceId = details.resourceId ?: state.operation.resourceId,
            outcome = details.outcome ?: outcomeFor(status, state.operation),
            requestId = state.requestId,
            metadata = buildMap {
                put("http_method", call.request.local.method.value)
                put("http_status", status.value.toString())
                put("endpoint", state.operation.endpoint)
                putAll(state.operation.metadata)
                putAll(details.metadata)
            },
        )
    }
}

private data class AuditOperation(
    val action: String,
    val resourceType: String,
    val endpoint: String,
    val resourceId: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val hideNotFound: Boolean = false,
)

private data class AuditCallState(
    val operation: AuditOperation,
    val principalId: String,
    val requestId: String,
    var recorded: Boolean = false,
)

private data class ResponseDetails(
    val resourceId: String? = null,
    val outcome: AuditOutcome? = null,
    val metadata: Map<String, String> = emptyMap(),
)

private fun classify(call: ApplicationCall): AuditOperation? {
    val method = call.request.local.method.value
    if (method != "GET" && method != "POST") return null
    val segments = call.request.path().trim('/').split('/').filter(String::isNotBlank)
    if (segments == listOf("mcp") && method == "POST") {
        return AuditOperation("mcp.request", "mcp", "/mcp")
    }
    if (segments.firstOrNull() != "api") return null

    return when {
        method == "GET" && segments == listOf("api", "bootstrap") ->
            AuditOperation("workspace.read", "workspace", "/api/bootstrap", "knowledge-workspace")
        method == "GET" && segments == listOf("api", "documents") ->
            AuditOperation("document.list", "document", "/api/documents")
        method == "GET" && segments.size == 3 && segments[1] == "documents" ->
            AuditOperation(
                "document.read",
                "document",
                "/api/documents/{id}",
                segments[2],
                hideNotFound = true,
            )
        method == "GET" && segments == listOf("api", "projects") ->
            AuditOperation("project.list", "project", "/api/projects")
        method == "POST" && segments == listOf("api", "projects") ->
            AuditOperation("project.create", "project", "/api/projects")
        method == "GET" && segments.size == 3 && segments[1] == "projects" ->
            AuditOperation(
                "project.read",
                "project",
                "/api/projects/{id}",
                segments[2],
                hideNotFound = true,
            )
        method == "POST" && segments == listOf("api", "ask") ->
            AuditOperation("answer.create", "answer", "/api/ask")
        method == "GET" && segments == listOf("api", "pages") ->
            AuditOperation("page.list", "page", "/api/pages")
        method == "POST" && segments == listOf("api", "pages") ->
            AuditOperation("page.create", "page", "/api/pages")
        method == "GET" && segments.size == 3 && segments[1] == "pages" ->
            AuditOperation(
                "page.read",
                "page",
                "/api/pages/{id}",
                segments[2],
                hideNotFound = true,
            )
        method == "POST" && segments == listOf("api", "search") ->
            AuditOperation("search.execute", "search", "/api/search")
        method == "GET" && segments.size == 3 && segments[1] == "answers" ->
            AuditOperation(
                "answer.read",
                "answer",
                "/api/answers/{id}",
                segments[2],
                hideNotFound = true,
            )
        method == "POST" && segments.size == 4 && segments[1] == "answers" && segments[3] == "feedback" ->
            AuditOperation(
                "answer.feedback",
                "answer",
                "/api/answers/{id}/feedback",
                segments[2],
                hideNotFound = true,
            )
        method == "POST" && segments.size == 3 && segments[1] == "sources" ->
            AuditOperation(
                "source.create",
                "source",
                "/api/sources/{kind}",
                metadata = mapOf(
                    "source_kind" to segments[2].takeIf(SUPPORTED_SOURCE_KINDS::contains).orEmpty().ifBlank { "unknown" },
                ),
            )
        method == "POST" && segments.size == 4 && segments[1] == "sources" && segments[3] == "sync" ->
            AuditOperation(
                "source.sync",
                "source",
                "/api/sources/{id}/sync",
                segments[2],
                hideNotFound = true,
            )
        method == "POST" && segments.size == 4 && segments[1] == "sources" && segments[3] == "access" ->
            AuditOperation(
                "source.access.update",
                "source",
                "/api/sources/{id}/access",
                segments[2],
                hideNotFound = true,
            )
        method == "GET" && segments.size == 3 && segments[1] == "sync-runs" ->
            AuditOperation(
                "source.sync.read",
                "sync_run",
                "/api/sync-runs/{id}",
                segments[2],
                hideNotFound = true,
            )
        method == "GET" && segments.size == 4 && segments[1] == "sources" && segments[3] == "sync-runs" ->
            AuditOperation(
                "source.sync.list",
                "source",
                "/api/sources/{id}/sync-runs",
                segments[2],
                hideNotFound = true,
            )
        else -> AuditOperation("api.request", "api", "/api/unknown")
    }
}

private fun responseDetails(body: Any): ResponseDetails = when (body) {
    is AnswerView -> ResponseDetails(
        resourceId = body.id,
        metadata = mapOf(
            "citation_count" to body.citations.size.toString(),
            "insufficient_evidence" to body.insufficientEvidence.toString(),
            "scope_type" to body.scope.type,
        ) + body.scope.id?.let { mapOf("scope_id" to it) }.orEmpty(),
    )
    is PageView -> ResponseDetails(resourceId = body.id)
    is DocumentResponse -> ResponseDetails(resourceId = body.document.id)
    is ProjectView -> ResponseDetails(
        resourceId = body.id,
        metadata = mapOf(
            "document_count" to body.documentIds.size.toString(),
            "source_count" to body.sourceIds.size.toString(),
        ),
    )
    is SourceView -> ResponseDetails(resourceId = body.id, metadata = mapOf("source_kind" to body.kind))
    is SourceSyncResponse -> ResponseDetails(
        resourceId = body.source.id,
        outcome = body.syncRun.status.toAuditOutcome(),
        metadata = mapOf(
            "document_count" to body.syncRun.documentsSeen.toString(),
            "source_kind" to body.source.kind,
            "sync_status" to body.syncRun.status,
        ),
    )
    is SyncRunView -> ResponseDetails(
        resourceId = body.id,
        outcome = body.status.toAuditOutcome(),
        metadata = mapOf(
            "document_count" to body.documentsSeen.toString(),
            "sync_status" to body.status,
        ) + body.failureStage?.let { mapOf("failure_stage" to it) }.orEmpty() +
            body.failureCode?.let { mapOf("failure_code" to it) }.orEmpty(),
    )
    is MultiSourceSyncResponse -> {
        val statuses = body.sources.mapTo(linkedSetOf()) { it.syncRun.status }
        val failed = statuses.any { it == "failed" || it == "cancelled" }
        ResponseDetails(
            outcome = if (failed) AuditOutcome.FAILURE else AuditOutcome.SUCCESS,
            metadata = mapOf(
                "source_count" to body.sources.size.toString(),
                "sync_status" to statuses.singleOrNull().orEmpty().ifBlank { "mixed" },
            ),
        )
    }
    is SearchResponse -> ResponseDetails(metadata = mapOf("result_count" to body.hits.size.toString()))
    is ItemsResponse<*> -> ResponseDetails(metadata = mapOf("result_count" to body.items.size.toString()))
    else -> ResponseDetails()
}

private fun String.toAuditOutcome(): AuditOutcome = when (this) {
    "queued", "running", "succeeded", "success" -> AuditOutcome.SUCCESS
    "denied" -> AuditOutcome.DENIED
    else -> AuditOutcome.FAILURE
}

private fun outcomeFor(status: HttpStatusCode, operation: AuditOperation): AuditOutcome = when {
    status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden -> AuditOutcome.DENIED
    status == HttpStatusCode.NotFound && operation.hideNotFound -> AuditOutcome.DENIED
    status.value >= 400 -> AuditOutcome.FAILURE
    else -> AuditOutcome.SUCCESS
}

private fun ApplicationCall.auditPrincipalId(): String {
    val user = request.headers["X-Knowledge-Principal"]?.trim()?.takeIf(String::isNotEmpty)
    val service = request.headers["X-Knowledge-Service"]?.trim()?.takeIf(String::isNotEmpty)
    return user?.let { "user:$it" } ?: service?.let { "service:$it" } ?: "anonymous:*"
}

private const val REQUEST_ID_HEADER = "X-Request-ID"
private val SAFE_REQUEST_ID = Regex("[A-Za-z0-9._:-]{1,128}")
private val AUDIT_STATE = AttributeKey<AuditCallState>("knowledge-operational-audit")
private val SUPPORTED_SOURCE_KINDS = setOf("repository", "slack", "confluence", "jira")

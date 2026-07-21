package io.knowledgebase.audit

import io.knowledgebase.mcp.McpAuditObserver
import io.knowledgebase.mcp.McpOperationEvent
import io.knowledgebase.mcp.McpOperationOutcome

class AuditMcpObserver(
    private val recorder: AuditRecorder,
) : McpAuditObserver {
    override suspend fun observe(event: McpOperationEvent) {
        val principalPrefix = if (event.principalKind == "service") "service" else "user"
        recorder.record(
            principalId = "$principalPrefix:${event.principalId}",
            action = event.action,
            resourceType = event.resourceType,
            resourceId = event.resourceId,
            outcome = when (event.outcome) {
                McpOperationOutcome.SUCCESS -> AuditOutcome.SUCCESS
                McpOperationOutcome.DENIED -> AuditOutcome.DENIED
                McpOperationOutcome.FAILURE -> AuditOutcome.FAILURE
            },
            requestId = event.requestId,
            metadata = event.metadata,
        )
    }
}

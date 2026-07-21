package io.knowledgebase.mcp

enum class McpOperationOutcome {
    SUCCESS,
    DENIED,
    FAILURE,
}

/** Safe, content-free description of one JSON-RPC or MCP tool operation. */
data class McpOperationEvent(
    val principalId: String,
    val principalKind: String,
    val action: String,
    val resourceType: String,
    val resourceId: String? = null,
    val outcome: McpOperationOutcome,
    val requestId: String? = null,
    val metadata: Map<String, String> = emptyMap(),
)

fun interface McpAuditObserver {
    suspend fun observe(event: McpOperationEvent)

    companion object {
        val NONE: McpAuditObserver = McpAuditObserver { }
    }
}

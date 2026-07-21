package io.knowledgebase.mcp

import kotlinx.serialization.Serializable

data class McpCallContext(
    val principalId: String,
    val groups: Set<String> = emptySet(),
    val attributes: Map<String, String> = emptyMap(),
)

@Serializable
data class SearchToolRequest(
    val query: String,
    val projectIds: Set<String> = emptySet(),
    val sourceIds: Set<String> = emptySet(),
    val limit: Int = 10,
)

@Serializable
data class SearchCodeToolRequest(
    val query: String,
    val projectIds: Set<String> = emptySet(),
    val sourceIds: Set<String> = emptySet(),
    val languages: Set<String> = emptySet(),
    val pathGlobs: List<String> = emptyList(),
    val limit: Int = 10,
)

@Serializable
data class SearchToolHit(
    val documentId: String,
    val chunkId: String? = null,
    val sourceId: String,
    val title: String,
    val excerpt: String,
    val score: Double,
    val uri: String? = null,
    val projectIds: Set<String> = emptySet(),
    val metadata: Map<String, String> = emptyMap(),
)

@Serializable
data class SearchToolResult(
    val query: String,
    val hits: List<SearchToolHit>,
    val total: Int = hits.size,
)

@Serializable
data class GetDocumentToolRequest(
    val documentId: String,
)

@Serializable
data class DocumentToolResult(
    val documentId: String,
    val sourceId: String,
    val title: String,
    val content: String,
    val kind: String,
    val uri: String? = null,
    val version: String? = null,
    val sourceModifiedAt: String? = null,
    val projectIds: Set<String> = emptySet(),
    val metadata: Map<String, String> = emptyMap(),
)

@Serializable
data class WhoKnowsToolRequest(
    val query: String,
    val projectIds: Set<String> = emptySet(),
    val limit: Int = 10,
)

@Serializable
data class ExpertiseHit(
    val personId: String,
    val displayName: String,
    val score: Double,
    val reasons: List<String>,
    val documentIds: List<String> = emptyList(),
    val metadata: Map<String, String> = emptyMap(),
)

@Serializable
data class WhoKnowsToolResult(
    val query: String,
    val experts: List<ExpertiseHit>,
)

interface KnowledgeSearchToolService {
    suspend fun search(
        request: SearchToolRequest,
        context: McpCallContext,
    ): SearchToolResult

    suspend fun searchCode(
        request: SearchCodeToolRequest,
        context: McpCallContext,
    ): SearchToolResult
}

fun interface KnowledgeDocumentToolService {
    suspend fun getDocument(
        request: GetDocumentToolRequest,
        context: McpCallContext,
    ): DocumentToolResult?
}

fun interface KnowledgeExpertiseToolService {
    suspend fun whoKnows(
        request: WhoKnowsToolRequest,
        context: McpCallContext,
    ): WhoKnowsToolResult
}

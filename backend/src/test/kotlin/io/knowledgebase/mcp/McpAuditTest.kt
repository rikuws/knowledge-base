package io.knowledgebase.mcp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking

class McpAuditTest {
    @Test
    fun `search audit records scope and result count but not query or excerpts`() = runBlocking {
        val observed = mutableListOf<McpOperationEvent>()
        val handler = handler(
            observer = McpAuditObserver { observed += it },
            searchResult = SearchToolResult(
                query = "sensitive merger query",
                hits = listOf(
                    SearchToolHit(
                        documentId = "document-1",
                        chunkId = "chunk-1",
                        sourceId = "source-1",
                        title = "Sensitive title",
                        excerpt = "sensitive evidence excerpt",
                        score = 0.9,
                    ),
                ),
            ),
        )

        handler.handle(
            """{
                "jsonrpc":"2.0",
                "id":"rpc-1",
                "method":"tools/call",
                "params":{
                    "name":"search",
                    "arguments":{
                        "query":"sensitive merger query",
                        "projectIds":["project-1"],
                        "sourceIds":["source-1"]
                    }
                }
            }""".trimIndent(),
            McpCallContext("alice"),
        )

        val event = observed.single()
        assertEquals("mcp.tool.search", event.action)
        assertEquals(McpOperationOutcome.SUCCESS, event.outcome)
        assertEquals("rpc-1", event.requestId)
        assertEquals("1", event.metadata["project_count"])
        assertEquals("1", event.metadata["source_count"])
        assertEquals("1", event.metadata["result_count"])
        assertFalse(event.toString().contains("merger"))
        assertFalse(event.toString().contains("evidence excerpt"))
    }

    @Test
    fun `inaccessible document tool call is audited as denied with document id`() = runBlocking {
        val observed = mutableListOf<McpOperationEvent>()
        val handler = handler(observer = McpAuditObserver { observed += it })

        handler.handle(
            """{
                "jsonrpc":"2.0",
                "id":2,
                "method":"tools/call",
                "params":{"name":"get_document","arguments":{"documentId":"document-restricted"}}
            }""".trimIndent(),
            McpCallContext("build-bot", attributes = mapOf("principal_kind" to "service")),
        )

        val event = observed.single()
        assertEquals("service", event.principalKind)
        assertEquals("mcp.tool.get_document", event.action)
        assertEquals("document-restricted", event.resourceId)
        assertEquals(McpOperationOutcome.DENIED, event.outcome)
    }

    @Test
    fun `invalid tool arguments are audited as failure without argument content`() = runBlocking {
        val observed = mutableListOf<McpOperationEvent>()
        val handler = handler(observer = McpAuditObserver { observed += it })

        handler.handle(
            """{
                "jsonrpc":"2.0",
                "id":"rpc-invalid",
                "method":"tools/call",
                "params":{"name":"search","arguments":{"query":""}}
            }""".trimIndent(),
            McpCallContext("alice"),
        )

        val event = observed.single()
        assertEquals("mcp.tool.search", event.action)
        assertEquals(McpOperationOutcome.FAILURE, event.outcome)
        assertEquals("InvalidToolArguments", event.metadata["failure_type"])
        assertFalse(event.metadata.containsKey("query"))
    }

    private fun handler(
        observer: McpAuditObserver,
        searchResult: SearchToolResult = SearchToolResult("unused", emptyList()),
    ): JsonRpcMcpHandler {
        val search = object : KnowledgeSearchToolService {
            override suspend fun search(request: SearchToolRequest, context: McpCallContext): SearchToolResult =
                searchResult

            override suspend fun searchCode(
                request: SearchCodeToolRequest,
                context: McpCallContext,
            ): SearchToolResult = searchResult
        }
        val document = KnowledgeDocumentToolService { _, _ -> null }
        val expertise = KnowledgeExpertiseToolService { request, _ -> WhoKnowsToolResult(request.query, emptyList()) }
        return JsonRpcMcpHandler(
            search,
            document,
            expertise,
            auditObserver = observer,
        )
    }
}

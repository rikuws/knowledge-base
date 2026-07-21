package io.knowledgebase.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JsonRpcMcpHandlerTest {
    private val json = Json
    private val search = RecordingSearchService()
    private val handler = JsonRpcMcpHandler(
        searchService = search,
        documentService = KnowledgeDocumentToolService { request, _ ->
            if (request.documentId == "missing") null
            else DocumentToolResult(request.documentId, "source-1", "Document", "Body", "MARKDOWN")
        },
        expertiseService = KnowledgeExpertiseToolService { request, _ ->
            WhoKnowsToolResult(
                request.query,
                listOf(ExpertiseHit("person-1", "Ada", 0.9, listOf("Authored matching documents"))),
            )
        },
    )
    private val context = McpCallContext("user-1", groups = setOf("engineering"))

    @Test
    fun `initializes and advertises all transport-neutral tools`() = runBlocking {
        val initialization = handler.handle(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""",
            context,
        )
        val initialized = json.parseToJsonElement(requireNotNull(initialization)).jsonObject
        assertEquals("2025-06-18", initialized["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals("knowledge-base", initialized["result"]!!.jsonObject["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)

        val listing = handler.handle(
            """{"jsonrpc":"2.0","id":"tools","method":"tools/list"}""",
            context,
        )
        val tools = json.parseToJsonElement(requireNotNull(listing)).jsonObject["result"]!!
            .jsonObject["tools"]!!.jsonArray
        assertEquals(setOf("search", "search_code", "get_document", "who_knows"), tools.map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }.toSet())
    }

    @Test
    fun `calls search with authenticated context and returns structured content`() = runBlocking {
        val response = handler.handle(
            """{
                "jsonrpc":"2.0",
                "id":2,
                "method":"tools/call",
                "params":{"name":"search","arguments":{"query":"deploy","projectIds":["p1"],"limit":4}}
            }""".trimIndent(),
            context,
        )
        val result = json.parseToJsonElement(requireNotNull(response)).jsonObject["result"]!!.jsonObject
        assertEquals("false", result["isError"]!!.jsonPrimitive.content)
        val structured = result["structuredContent"]!!.jsonObject
        assertEquals("deploy", structured["query"]!!.jsonPrimitive.content)
        assertEquals("doc-1", structured["hits"]!!.jsonArray.single().jsonObject["documentId"]!!.jsonPrimitive.content)
        assertEquals("user-1", search.lastContext?.principalId)
        assertEquals(4, search.lastSearch?.limit)
        assertEquals(setOf("p1"), search.lastSearch?.projectIds)
    }

    @Test
    fun `reports invalid arguments without invoking services`() = runBlocking {
        val response = handler.handle(
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"search","arguments":{"query":"","limit":500}}}""",
            context,
        )
        val error = json.parseToJsonElement(requireNotNull(response)).jsonObject["error"]!!.jsonObject
        assertEquals("-32602", error["code"]!!.jsonPrimitive.content)
        assertNull(search.lastSearch)
    }

    @Test
    fun `does not respond to notifications and keeps batch responses ordered`() = runBlocking {
        assertNull(handler.handle(
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
            context,
        ))
        val batch = handler.handle(
            """[
                {"jsonrpc":"2.0","method":"notifications/initialized"},
                {"jsonrpc":"2.0","id":"a","method":"tools/call","params":{"name":"get_document","arguments":{"documentId":"missing"}}},
                {"jsonrpc":"2.0","id":"b","method":"tools/call","params":{"name":"who_knows","arguments":{"query":"indexing"}}}
            ]""".trimIndent(),
            context,
        )
        val responses = json.parseToJsonElement(requireNotNull(batch)).jsonArray
        assertEquals(listOf("a", "b"), responses.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertTrue(responses.first().jsonObject["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content.toBoolean())
    }

    private class RecordingSearchService : KnowledgeSearchToolService {
        var lastSearch: SearchToolRequest? = null
        var lastContext: McpCallContext? = null

        override suspend fun search(request: SearchToolRequest, context: McpCallContext): SearchToolResult {
            lastSearch = request
            lastContext = context
            return SearchToolResult(
                request.query,
                listOf(SearchToolHit("doc-1", "chunk-1", "source-1", "Deploy", "Deploy safely", 0.8)),
            )
        }

        override suspend fun searchCode(request: SearchCodeToolRequest, context: McpCallContext): SearchToolResult =
            SearchToolResult(request.query, emptyList())
    }
}

package io.knowledgebase.mcp

import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/** A transport-neutral MCP server core. HTTP, SSE, or stdio adapters only move strings. */
class JsonRpcMcpHandler(
    private val searchService: KnowledgeSearchToolService,
    private val documentService: KnowledgeDocumentToolService,
    private val expertiseService: KnowledgeExpertiseToolService,
    private val serverName: String = "knowledge-base",
    private val serverVersion: String = "0.1.0",
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val auditObserver: McpAuditObserver = McpAuditObserver.NONE,
) {
    suspend fun handle(
        payload: String,
        context: McpCallContext,
    ): String? {
        val request = try {
            json.parseToJsonElement(payload)
        } catch (failure: SerializationException) {
            observeFailure(context, "mcp.parse", "mcp", failure = failure)
            return json.encodeToString(error(JsonNull, PARSE_ERROR, "Parse error"))
        } catch (failure: IllegalArgumentException) {
            observeFailure(context, "mcp.parse", "mcp", failure = failure)
            return json.encodeToString(error(JsonNull, PARSE_ERROR, "Parse error"))
        }

        val responses = when (request) {
            is JsonArray -> {
                if (request.isEmpty()) {
                    observeFailure(context, "mcp.request", "mcp")
                    listOf(error(JsonNull, INVALID_REQUEST, "Invalid request"))
                } else {
                    request.mapNotNull { dispatch(it, context) }
                }
            }
            else -> listOfNotNull(dispatch(request, context))
        }
        if (responses.isEmpty()) return null
        return if (request is JsonArray) {
            json.encodeToString(JsonArray(responses))
        } else {
            json.encodeToString(responses.single())
        }
    }

    private suspend fun dispatch(
        element: JsonElement,
        context: McpCallContext,
    ): JsonObject? {
        val request = element as? JsonObject ?: run {
            observeFailure(context, "mcp.request", "mcp")
            return error(JsonNull, INVALID_REQUEST, "Invalid request")
        }
        val idPresent = request.containsKey("id")
        val id = request["id"] ?: JsonNull
        val validId = id is JsonNull ||
            id is JsonPrimitive && (id.isString || id.booleanOrNull == null)
        val jsonRpcVersion = (request["jsonrpc"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull
        if (!validId || jsonRpcVersion != JSON_RPC_VERSION) {
            observeFailure(context, "mcp.request", "mcp", auditRequestId(id))
            return if (idPresent) error(JsonNull, INVALID_REQUEST, "Invalid request") else null
        }
        val method = (request["method"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull
            ?: run {
                observeFailure(context, "mcp.request", "mcp", auditRequestId(id))
                return if (idPresent) error(id, INVALID_REQUEST, "Invalid request") else null
            }
        val params = request["params"]
        val operation = auditOperation(method, params)

        val result = try {
            when (method) {
                "initialize" -> initialize(params)
                "tools/list" -> toolsList()
                "tools/call" -> toolsCall(params, context)
                "notifications/initialized" -> {
                    observe(context, operation, auditRequestId(id), McpOperationOutcome.SUCCESS, params = params)
                    return null
                }
                else -> {
                    observeFailure(context, "mcp.unknown", "mcp", auditRequestId(id))
                    return if (idPresent) error(id, METHOD_NOT_FOUND, "Method not found") else null
                }
            }
        } catch (failure: InvalidToolArguments) {
            observe(
                context,
                operation,
                auditRequestId(id),
                McpOperationOutcome.FAILURE,
                params = params,
                failure = failure,
            )
            return if (idPresent) error(id, INVALID_PARAMS, failure.message ?: "Invalid params") else null
        } catch (failure: Exception) {
            observe(
                context,
                operation,
                auditRequestId(id),
                McpOperationOutcome.FAILURE,
                params = params,
                failure = failure,
            )
            return if (idPresent) error(id, INTERNAL_ERROR, "Internal error") else null
        }
        val toolError = (result["isError"] as? JsonPrimitive)?.booleanOrNull == true
        observe(
            context,
            operation,
            auditRequestId(id),
            when {
                toolError && operation.action == "mcp.tool.get_document" -> McpOperationOutcome.DENIED
                toolError -> McpOperationOutcome.FAILURE
                else -> McpOperationOutcome.SUCCESS
            },
            params = params,
            result = result,
        )
        return if (idPresent) success(id, result) else null
    }

    private suspend fun observeFailure(
        context: McpCallContext,
        action: String,
        resourceType: String,
        requestId: String? = null,
        failure: Exception? = null,
    ) {
        observe(
            context = context,
            operation = AuditOperation(action, resourceType),
            requestId = requestId,
            outcome = McpOperationOutcome.FAILURE,
            failure = failure,
        )
    }

    private suspend fun observe(
        context: McpCallContext,
        operation: AuditOperation,
        requestId: String?,
        outcome: McpOperationOutcome,
        params: JsonElement? = null,
        result: JsonObject? = null,
        failure: Exception? = null,
    ) {
        val metadata = buildMap {
            operation.method?.let { put("mcp_method", it) }
            operation.tool?.let { put("mcp_tool", it) }
            if (operation.notification) put("notification", "true")
            val arguments = (params as? JsonObject)?.get("arguments") as? JsonObject
            arguments?.arraySize("projectIds")?.let { put("project_count", it.toString()) }
            arguments?.arraySize("sourceIds")?.let { put("source_count", it.toString()) }
            auditResultCount(result)?.let { put("result_count", it.toString()) }
            failure?.let { put("failure_type", it::class.simpleName ?: "Exception") }
        }
        try {
            auditObserver.observe(
                McpOperationEvent(
                    principalId = context.principalId,
                    principalKind = context.attributes[PRINCIPAL_KIND] ?: "user",
                    action = operation.action,
                    resourceType = operation.resourceType,
                    resourceId = operation.resourceId,
                    outcome = outcome,
                    requestId = requestId,
                    metadata = metadata,
                ),
            )
        } catch (_: Exception) {
            // Audit implementations must not change MCP protocol behavior.
        }
    }

    private fun auditOperation(method: String, params: JsonElement?): AuditOperation = when (method) {
        "initialize" -> AuditOperation("mcp.initialize", "mcp", method = "initialize")
        "tools/list" -> AuditOperation("mcp.tools.list", "mcp", method = "tools/list")
        "notifications/initialized" -> AuditOperation(
            "mcp.initialized",
            "mcp",
            method = "notifications/initialized",
            notification = true,
        )
        "tools/call" -> {
            val objectParams = params as? JsonObject
            val rawTool = (objectParams?.get("name") as? JsonPrimitive)
                ?.takeIf(JsonPrimitive::isString)
                ?.contentOrNull
            val tool = rawTool?.takeIf(SUPPORTED_TOOLS::contains) ?: "unknown"
            val arguments = objectParams?.get("arguments") as? JsonObject
            val documentId = if (tool == "get_document") {
                (arguments?.get("documentId") as? JsonPrimitive)
                    ?.takeIf(JsonPrimitive::isString)
                    ?.contentOrNull
                    ?.take(MAX_AUDIT_IDENTIFIER_LENGTH)
            } else {
                null
            }
            AuditOperation(
                action = "mcp.tool.$tool",
                resourceType = if (tool == "get_document") "document" else "mcp_tool",
                resourceId = documentId,
                method = "tools/call",
                tool = tool,
            )
        }
        else -> AuditOperation("mcp.unknown", "mcp")
    }

    private fun auditRequestId(id: JsonElement): String? = (id as? JsonPrimitive)
        ?.contentOrNull
        ?.takeIf(SAFE_AUDIT_REQUEST_ID::matches)

    private fun JsonObject.arraySize(name: String): Int? = (get(name) as? JsonArray)?.size

    private fun auditResultCount(result: JsonObject?): Int? {
        val structured = result?.get("structuredContent") as? JsonObject ?: result
        return sequenceOf("hits", "experts", "tools")
            .mapNotNull { key -> (structured?.get(key) as? JsonArray)?.size }
            .firstOrNull()
    }

    private data class AuditOperation(
        val action: String,
        val resourceType: String,
        val resourceId: String? = null,
        val method: String? = null,
        val tool: String? = null,
        val notification: Boolean = false,
    )

    private fun initialize(params: JsonElement?): JsonObject {
        val requestedVersion = (params as? JsonObject)
            ?.get("protocolVersion")
            ?.let { it as? JsonPrimitive }
            ?.takeIf(JsonPrimitive::isString)
            ?.contentOrNull
        val protocolVersion = requestedVersion
            ?.takeIf { it in SUPPORTED_PROTOCOL_VERSIONS }
            ?: SUPPORTED_PROTOCOL_VERSIONS.first()
        return buildJsonObject {
            put("protocolVersion", protocolVersion)
            put("capabilities", buildJsonObject {
                put("tools", buildJsonObject { put("listChanged", false) })
            })
            put("serverInfo", buildJsonObject {
                put("name", serverName)
                put("version", serverVersion)
            })
        }
    }

    private fun toolsList(): JsonObject = buildJsonObject {
        put("tools", buildJsonArray {
            add(toolDefinition(
                name = "search",
                description = "Search authorized knowledge sources and return cited passages.",
                properties = commonSearchProperties(),
                required = listOf("query"),
            ))
            add(toolDefinition(
                name = "search_code",
                description = "Search authorized, CocoIndex-backed code passages.",
                properties = commonSearchProperties() + mapOf(
                    "languages" to stringArraySchema("Programming languages to include."),
                    "pathGlobs" to stringArraySchema("Repository path globs to include."),
                ),
                required = listOf("query"),
            ))
            add(toolDefinition(
                name = "get_document",
                description = "Read one authorized source document by stable document id.",
                properties = mapOf("documentId" to stringSchema("Stable document id.")),
                required = listOf("documentId"),
            ))
            add(toolDefinition(
                name = "who_knows",
                description = "Find people with evidence-backed expertise for a topic.",
                properties = mapOf(
                    "query" to stringSchema("Topic or question."),
                    "projectIds" to stringArraySchema("Optional project scope."),
                    "limit" to limitSchema(),
                ),
                required = listOf("query"),
            ))
        })
    }

    private suspend fun toolsCall(
        params: JsonElement?,
        context: McpCallContext,
    ): JsonObject {
        val objectParams = params as? JsonObject ?: throw InvalidToolArguments("tools/call params must be an object")
        val name = (objectParams["name"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull
            ?: throw InvalidToolArguments("Tool name is required")
        val arguments = objectParams["arguments"] ?: JsonObject(emptyMap())
        if (arguments !is JsonObject) throw InvalidToolArguments("Tool arguments must be an object")

        val structured = try {
            when (name) {
                "search" -> {
                    val request = decode<SearchToolRequest>(arguments).validated()
                    json.encodeToJsonElement(searchService.search(request, context))
                }
                "search_code" -> {
                    val request = decode<SearchCodeToolRequest>(arguments).validated()
                    json.encodeToJsonElement(searchService.searchCode(request, context))
                }
                "get_document" -> {
                    val request = decode<GetDocumentToolRequest>(arguments).validated()
                    val document = documentService.getDocument(request, context)
                        ?: return toolError("Document was not found or is not accessible")
                    json.encodeToJsonElement(document)
                }
                "who_knows" -> {
                    val request = decode<WhoKnowsToolRequest>(arguments).validated()
                    json.encodeToJsonElement(expertiseService.whoKnows(request, context))
                }
                else -> throw InvalidToolArguments("Unknown tool: $name")
            }
        } catch (failure: InvalidToolArguments) {
            throw failure
        } catch (_: Exception) {
            return toolError("Tool execution failed")
        }
        return toolResult(structured)
    }

    private inline fun <reified T> decode(arguments: JsonObject): T =
        try {
            json.decodeFromJsonElement(arguments)
        } catch (_: SerializationException) {
            throw InvalidToolArguments("Invalid tool arguments")
        } catch (_: IllegalArgumentException) {
            throw InvalidToolArguments("Invalid tool arguments")
        }

    private fun SearchToolRequest.validated(): SearchToolRequest {
        if (query.isBlank()) throw InvalidToolArguments("query must not be blank")
        if (limit !in 1..100) throw InvalidToolArguments("limit must be between 1 and 100")
        return this
    }

    private fun SearchCodeToolRequest.validated(): SearchCodeToolRequest {
        if (query.isBlank()) throw InvalidToolArguments("query must not be blank")
        if (limit !in 1..100) throw InvalidToolArguments("limit must be between 1 and 100")
        return this
    }

    private fun GetDocumentToolRequest.validated(): GetDocumentToolRequest {
        if (documentId.isBlank()) throw InvalidToolArguments("documentId must not be blank")
        return this
    }

    private fun WhoKnowsToolRequest.validated(): WhoKnowsToolRequest {
        if (query.isBlank()) throw InvalidToolArguments("query must not be blank")
        if (limit !in 1..100) throw InvalidToolArguments("limit must be between 1 and 100")
        return this
    }

    private fun toolResult(structured: JsonElement): JsonObject = buildJsonObject {
        put("content", buildJsonArray {
            add(buildJsonObject {
                put("type", "text")
                put("text", structured.toString())
            })
        })
        put("structuredContent", structured)
        put("isError", false)
    }

    private fun toolError(message: String): JsonObject = buildJsonObject {
        put("content", buildJsonArray {
            add(buildJsonObject {
                put("type", "text")
                put("text", message)
            })
        })
        put("isError", true)
    }

    private fun toolDefinition(
        name: String,
        description: String,
        properties: Map<String, JsonObject>,
        required: List<String>,
    ): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        put("inputSchema", buildJsonObject {
            put("type", "object")
            put("properties", JsonObject(properties))
            put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
            put("additionalProperties", false)
        })
    }

    private fun commonSearchProperties(): Map<String, JsonObject> = mapOf(
        "query" to stringSchema("Natural-language or keyword query."),
        "projectIds" to stringArraySchema("Optional project scope."),
        "sourceIds" to stringArraySchema("Optional source scope."),
        "limit" to limitSchema(),
    )

    private fun stringSchema(description: String): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun stringArraySchema(description: String): JsonObject = buildJsonObject {
        put("type", "array")
        put("description", description)
        put("items", buildJsonObject { put("type", "string") })
        put("uniqueItems", true)
    }

    private fun limitSchema(): JsonObject = buildJsonObject {
        put("type", "integer")
        put("minimum", 1)
        put("maximum", 100)
        put("default", 10)
    }

    private fun success(id: JsonElement, result: JsonElement): JsonObject = buildJsonObject {
        put("jsonrpc", JSON_RPC_VERSION)
        put("id", id)
        put("result", result)
    }

    private fun error(
        id: JsonElement,
        code: Int,
        message: String,
    ): JsonObject = buildJsonObject {
        put("jsonrpc", JSON_RPC_VERSION)
        put("id", id)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
        })
    }

    private class InvalidToolArguments(message: String) : IllegalArgumentException(message)

    companion object {
        const val JSON_RPC_VERSION = "2.0"
        const val SUPPORTED_PROTOCOL_VERSION = "2025-06-18"
        val SUPPORTED_PROTOCOL_VERSIONS: List<String> = listOf(SUPPORTED_PROTOCOL_VERSION, "2025-03-26", "2024-11-05")

        private const val PARSE_ERROR = -32700
        private const val INVALID_REQUEST = -32600
        private const val METHOD_NOT_FOUND = -32601
        private const val INVALID_PARAMS = -32602
        private const val INTERNAL_ERROR = -32603
        private const val PRINCIPAL_KIND = "principal_kind"
        private const val MAX_AUDIT_IDENTIFIER_LENGTH = 512
        private val SAFE_AUDIT_REQUEST_ID = Regex("[A-Za-z0-9._:-]{1,128}")
        private val SUPPORTED_TOOLS = setOf("search", "search_code", "get_document", "who_knows")
    }
}

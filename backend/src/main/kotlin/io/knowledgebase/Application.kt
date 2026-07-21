package io.knowledgebase

import io.knowledgebase.api.ApiError
import io.knowledgebase.api.AskApiRequest
import io.knowledgebase.api.CreateProjectRequest
import io.knowledgebase.api.CreatePageRequest
import io.knowledgebase.api.CreateConfluenceSourcesRequest
import io.knowledgebase.api.CreateJiraSourcesRequest
import io.knowledgebase.api.CreateRepositorySourceRequest
import io.knowledgebase.api.CreateSlackSourcesRequest
import io.knowledgebase.api.FeedbackRequest
import io.knowledgebase.api.FeedbackResponse
import io.knowledgebase.api.ItemsResponse
import io.knowledgebase.api.InsufficientPageEvidenceException
import io.knowledgebase.api.KnowledgeFacade
import io.knowledgebase.api.SourceReadAccessRequest
import io.knowledgebase.audit.OperationalAudit
import io.knowledgebase.audit.AuditMcpObserver
import io.knowledgebase.config.AppSettings
import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.mcp.JsonRpcMcpHandler
import io.knowledgebase.mcp.McpCallContext
import io.knowledgebase.mcp.RepositoryMcpServices
import io.knowledgebase.model.SearchRequest
import io.knowledgebase.security.RequestPrincipal
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.http.content.staticFiles
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.netty.EngineMain
import java.io.File
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.slf4j.event.Level

fun main(args: Array<String>) = EngineMain.main(args)

fun Application.module() {
    val runtime = KnowledgeRuntime(AppSettings.from(environment))
    installKnowledgeApplication(runtime, closeRuntimeOnStop = true)
}

internal fun Application.installKnowledgeApplication(
    runtime: KnowledgeRuntime,
    facade: KnowledgeFacade = KnowledgeFacade(runtime),
    closeRuntimeOnStop: Boolean = false,
) {
    val settings = runtime.settings
    val mcpServices = RepositoryMcpServices(runtime.searchEngine, runtime.repository)
    val mcp = JsonRpcMcpHandler(
        mcpServices,
        mcpServices,
        mcpServices,
        json = runtime.json,
        auditObserver = AuditMcpObserver(runtime.auditRecorder),
    )

    if (closeRuntimeOnStop) {
        monitor.subscribe(ApplicationStopped) { runtime.close() }
    }

    install(OperationalAudit) { recorder = runtime.auditRecorder }
    install(PermissionFilteredResponsePrivacy)
    val apiJson = Json(runtime.json) { ignoreUnknownKeys = false }
    install(ContentNegotiation) { json(apiJson) }
    install(Compression) { gzip() }
    install(CallLogging) { level = Level.INFO }
    install(CORS) {
        allowHost("localhost:5173", schemes = listOf("http"))
        allowHost("127.0.0.1:5173", schemes = listOf("http"))
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowHeader(HttpHeaders.ContentType)
        allowHeader("X-Knowledge-Principal")
        allowHeader("X-Knowledge-Service")
        allowHeader("X-Knowledge-Groups")
        allowHeader("X-Knowledge-Roles")
        allowHeader("X-Request-ID")
        exposeHeader("X-Request-ID")
        allowCredentials = true
    }
    install(StatusPages) {
        exception<MissingPrincipalException> { call, failure ->
            call.respond(HttpStatusCode.Unauthorized, ApiError("unauthorized", failure.message ?: "Authentication required"))
        }
        exception<ForbiddenException> { call, failure ->
            call.respond(HttpStatusCode.Forbidden, ApiError("forbidden", failure.message ?: "Access denied"))
        }
        exception<NoSuchElementException> { call, failure ->
            call.respond(HttpStatusCode.NotFound, ApiError("not_found", failure.message ?: "Not found"))
        }
        exception<SerializationException> { call, failure ->
            call.respond(HttpStatusCode.BadRequest, ApiError("invalid_json", failure.message ?: "Invalid JSON"))
        }
        exception<IllegalArgumentException> { call, failure ->
            call.respond(HttpStatusCode.BadRequest, ApiError("invalid_request", failure.message ?: "Invalid request"))
        }
        exception<InsufficientPageEvidenceException> { call, failure ->
            call.respond(
                HttpStatusCode.UnprocessableEntity,
                ApiError("insufficient_evidence", failure.message ?: "The available evidence was not strong enough to create a page"),
            )
        }
        exception<ConnectorException> { call, _ ->
            call.respond(
                HttpStatusCode.BadGateway,
                ApiError("connector_error", "The upstream connector could not complete the request"),
            )
        }
        exception<Throwable> { call, failure ->
            val invalidPayload = generateSequence(failure as Throwable?) { it.cause }
                .any { it is BadRequestException || it is SerializationException || it is IllegalArgumentException }
            if (invalidPayload) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_request", "Invalid request"))
            } else {
                call.respond(HttpStatusCode.InternalServerError, ApiError("internal_error", "The request could not be completed"))
            }
        }
    }
    routing {
        get("/health/live") { call.respond(mapOf("status" to "ok")) }
        get("/health/ready") {
            try {
                runtime.checkReady()
                call.respond(
                    buildMap {
                        put("status", "ready")
                        put("proseEmbedding", "ready")
                        put("proseEmbeddingGeneration", runtime.embeddingModel.generation)
                        runtime.proseEmbeddingBackfillStatus()?.let { backfill ->
                            put("proseEmbeddingState", backfill.phase.name.lowercase())
                        }
                        runtime.codeEmbeddingGeneration?.let { put("codeEmbeddingGeneration", it) }
                        put("codeEmbeddingState", runtime.codeEmbeddingStatus())
                    },
                )
            } catch (_: Exception) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    mapOf(
                        "status" to "not_ready",
                        "proseEmbedding" to "unavailable_or_incompatible",
                    ),
                )
            }
        }

        route("/api") {
            get("/bootstrap") {
                call.respond(facade.bootstrap(call.principal(settings)))
            }
            get("/documents") {
                call.respond(
                    facade.listDocuments(
                        q = call.request.queryParameters["q"],
                        kind = call.request.queryParameters["kind"],
                        scopeType = call.request.queryParameters["scopeType"],
                        scopeId = call.request.queryParameters["scopeId"],
                        limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100,
                        principal = call.principal(settings),
                        offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0,
                    ),
                )
            }
            get("/documents/{id}") {
                val id = requireNotNull(call.parameters["id"])
                val response = facade.document(id, call.principal(settings))
                    ?: throw NoSuchElementException("Document not found")
                call.respond(response)
            }
            get("/projects") {
                call.respond(facade.listProjects(call.principal(settings)))
            }
            post("/projects") {
                call.respond(
                    HttpStatusCode.Created,
                    facade.createProject(call.receive<CreateProjectRequest>(), call.principal(settings)),
                )
            }
            get("/projects/{id}") {
                val response = facade.project(
                    requireNotNull(call.parameters["id"]),
                    call.principal(settings),
                ) ?: throw NoSuchElementException("Project not found")
                call.respond(response)
            }
            post("/ask") {
                call.respond(facade.ask(call.receive<AskApiRequest>(), call.principal(settings)))
            }
            get("/pages") {
                call.respond(facade.listPages(call.principal(settings)))
            }
            post("/pages") {
                call.respond(
                    HttpStatusCode.Created,
                    facade.createPage(call.receive<CreatePageRequest>(), call.principal(settings)),
                )
            }
            get("/pages/{id}") {
                val page = facade.page(
                    requireNotNull(call.parameters["id"]),
                    call.principal(settings),
                ) ?: throw NoSuchElementException("Page not found")
                call.respond(page)
            }
            post("/search") {
                call.respond(facade.search(call.receive<SearchRequest>(), call.principal(settings)))
            }
            get("/answers/{id}") {
                val answer = facade.answer(
                    requireNotNull(call.parameters["id"]),
                    call.principal(settings),
                ) ?: throw NoSuchElementException("Answer not found")
                call.respond(answer)
            }
            post("/answers/{id}/feedback") {
                val accepted = facade.feedback(
                    requireNotNull(call.parameters["id"]),
                    call.receive<FeedbackRequest>(),
                    call.principal(settings),
                )
                if (!accepted) throw NoSuchElementException("Answer not found")
                call.respond(FeedbackResponse())
            }
            post("/sources/repository") {
                val principal = call.principal(settings)
                facade.sources.requireCreationAccess(principal)
                call.respond(
                    HttpStatusCode.Accepted,
                    facade.sources.createRepository(
                        call.receive<CreateRepositorySourceRequest>(),
                        principal,
                    ),
                )
            }
            post("/sources/slack") {
                val principal = call.principal(settings)
                facade.sources.requireCreationAccess(principal)
                call.respond(
                    HttpStatusCode.Accepted,
                    facade.sources.createSlack(
                        call.receive<CreateSlackSourcesRequest>(),
                        principal,
                    ),
                )
            }
            post("/sources/confluence") {
                val principal = call.principal(settings)
                facade.sources.requireCreationAccess(principal)
                call.respond(
                    HttpStatusCode.Accepted,
                    facade.sources.createConfluence(
                        call.receive<CreateConfluenceSourcesRequest>(),
                        principal,
                    ),
                )
            }
            post("/sources/jira") {
                val principal = call.principal(settings)
                facade.sources.requireCreationAccess(principal)
                call.respond(
                    HttpStatusCode.Accepted,
                    facade.sources.createJira(
                        call.receive<CreateJiraSourcesRequest>(),
                        principal,
                    ),
                )
            }
            post("/sources/{id}/access") {
                val principal = call.principal(settings)
                facade.sources.requireCreationAccess(principal)
                call.respond(
                    facade.sources.updateAccess(
                        requireNotNull(call.parameters["id"]),
                        call.receive<SourceReadAccessRequest>(),
                        principal,
                    ),
                )
            }
            post("/sources/{id}/sync") {
                call.respond(
                    HttpStatusCode.Accepted,
                    facade.sources.sync(
                        requireNotNull(call.parameters["id"]),
                        call.principal(settings),
                    ),
                )
            }
            get("/sync-runs/{id}") {
                call.respond(
                    facade.sources.syncRun(
                        requireNotNull(call.parameters["id"]),
                        call.principal(settings),
                    ),
                )
            }
            get("/sources/{id}/sync-runs") {
                call.respond(
                    facade.sources.listSyncRuns(
                        sourceId = requireNotNull(call.parameters["id"]),
                        limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 25,
                        principal = call.principal(settings),
                    ),
                )
            }
        }

        post("/mcp") {
            val principal = call.principal(settings)
            val response = mcp.handle(
                call.receiveText(),
                McpCallContext(
                    principalId = principal.userId ?: principal.serviceId ?: "anonymous",
                    groups = principal.groupIds,
                    attributes = mapOf(
                        "roles" to principal.roleIds.joinToString(","),
                        "principal_kind" to if (principal.userId == null && principal.serviceId != null) {
                            "service"
                        } else {
                            "user"
                        },
                    ),
                ),
            )
            if (response == null) {
                call.respond(HttpStatusCode.NoContent)
            } else {
                call.respondText(response, io.ktor.http.ContentType.Application.Json)
            }
        }

        val webDist = System.getenv("KNOWLEDGE_WEB_DIST")
            ?.let(::File)
            ?: listOf(File("apps/web/dist"), File("../apps/web/dist"))
                .firstOrNull(File::isDirectory)
            ?: File("apps/web/dist")
        installWebUi(webDist)
    }
}

internal fun Route.installWebUi(webDist: File) {
    val index = File(webDist, "index.html")
    if (!webDist.isDirectory || !index.isFile) return

    staticFiles("/", webDist, index = "index.html") {
        fallback { requestedPath, call ->
            val topLevelPath = requestedPath.trimStart('/').substringBefore('/')
            if (topLevelPath in RESERVED_SERVER_PATHS) {
                call.respondText(
                    "{\"error\":\"not_found\",\"message\":\"Route not found\"}",
                    io.ktor.http.ContentType.Application.Json,
                    HttpStatusCode.NotFound,
                )
            } else {
                call.respondFile(index)
            }
        }
    }
}

private fun ApplicationCall.principal(settings: AppSettings): RequestPrincipal {
    val userId = request.headers["X-Knowledge-Principal"]?.trim()?.takeIf(String::isNotEmpty)
    val serviceId = request.headers["X-Knowledge-Service"]?.trim()?.takeIf(String::isNotEmpty)
    return resolveRequestPrincipal(
        settings = settings,
        userId = userId,
        serviceId = serviceId,
        groupIds = request.headers["X-Knowledge-Groups"].csv(),
        roleIds = request.headers["X-Knowledge-Roles"].csv(),
    )
}

internal fun resolveRequestPrincipal(
    settings: AppSettings,
    userId: String?,
    serviceId: String?,
    groupIds: Set<String>,
    roleIds: Set<String>,
): RequestPrincipal {
    if (settings.copilotCli.enabled) {
        require(
            (userId == null || userId == "local-user") &&
                serviceId == null && groupIds.isEmpty() && roleIds.isEmpty(),
        ) {
            "Only the fixed local-user identity is available in the Copilot CLI demo mode"
        }
        return RequestPrincipal(userId = "local-user")
    }
    require(userId == null || serviceId == null) {
        "User and service identity headers are mutually exclusive"
    }
    if (settings.requirePrincipalHeader && userId == null && serviceId == null) {
        throw MissingPrincipalException("X-Knowledge-Principal is required")
    }
    return RequestPrincipal(
        userId = userId ?: if (serviceId == null) "local-user" else null,
        groupIds = groupIds,
        roleIds = roleIds,
        serviceId = serviceId,
    )
}

private fun String?.csv(): Set<String> = this
    ?.split(',')
    ?.map(String::trim)
    ?.filter(String::isNotBlank)
    ?.toSet()
    .orEmpty()

class MissingPrincipalException(message: String) : RuntimeException(message)
class ForbiddenException(message: String) : RuntimeException(message)


private val RESERVED_SERVER_PATHS = setOf("api", "health", "mcp")

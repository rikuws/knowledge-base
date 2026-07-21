package io.knowledgebase.search

import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.SearchRequest
import io.knowledgebase.model.SourceType
import io.knowledgebase.retrieval.EvidenceRecord
import io.knowledgebase.retrieval.RankedEvidence
import io.knowledgebase.retrieval.RetrievalChannel
import io.knowledgebase.retrieval.RetrievalChannelKind
import io.knowledgebase.retrieval.RetrievalChannelResult
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.storage.KnowledgeRepository
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.client.request.header
import java.net.URI
import kotlinx.serialization.Serializable

@Serializable
private data class CocoSearchRequest(
    val query: String,
    val sourceIds: List<String>,
    val principalIds: List<String>,
    val documentIds: List<String> = emptyList(),
    val projectIds: List<String> = emptyList(),
    val languages: List<String> = emptyList(),
    val modifiedAfter: String? = null,
    val modifiedBefore: String? = null,
    val topK: Int,
)

@Serializable
private data class CocoSearchHit(
    val id: String,
    val sourceId: String,
    val documentId: String,
    val filename: String,
    val language: String? = null,
    val content: String,
    val startLine: Int,
    val endLine: Int,
    val score: Double,
)

@Serializable
private data class CocoSearchResponse(val hits: List<CocoSearchHit>)

/**
 * Semantic code retrieval stays in the CocoIndex sidecar so query and index
 * embeddings always use the same model. Source ids are ACL-filtered before the
 * request crosses the process boundary.
 */
class CocoIndexSearchChannel(
    private val repository: KnowledgeRepository,
    private val client: HttpClient,
    baseUrl: String,
    private val bearerToken: String? = null,
) : RetrievalChannel {
    override val name: String = "cocoindex-code-semantic"
    override val kind: RetrievalChannelKind = RetrievalChannelKind.SEMANTIC
    private val endpoint = requireSafeIndexerBaseUrl(baseUrl, bearerToken)

    override suspend fun search(
        request: SearchRequest,
        principal: RequestPrincipal,
    ): RetrievalChannelResult {
        if (request.filters.documentKinds.isNotEmpty() && DocumentKind.CODE !in request.filters.documentKinds) {
            return RetrievalChannelResult(name, kind, emptyList())
        }
        val readableSourceIds = repository.listSources(principal)
            .asSequence()
            .filter { it.type == SourceType.REPOSITORY }
            .filter { source ->
                request.filters.projectIds.isEmpty() ||
                    source.projectIds.intersect(request.filters.projectIds).isNotEmpty()
            }
            .map { it.id }
            .filter { request.filters.sourceIds.isEmpty() || it in request.filters.sourceIds }
            .toList()
        if (readableSourceIds.isEmpty()) return RetrievalChannelResult(name, kind, emptyList())

        val response = client.post(endpoint) {
            contentType(ContentType.Application.Json)
            bearerToken?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(
                CocoSearchRequest(
                    query = request.query,
                    sourceIds = readableSourceIds,
                    principalIds = principal.cocoIndexSubjects(),
                    documentIds = request.filters.documentIds.sorted(),
                    projectIds = request.filters.projectIds.sorted(),
                    languages = request.filters.languages.sorted(),
                    modifiedAfter = request.filters.modifiedAfter?.toString(),
                    modifiedBefore = request.filters.modifiedBefore?.toString(),
                    topK = request.candidateLimit,
                ),
            )
            timeout { requestTimeoutMillis = 15_000 }
        }.body<CocoSearchResponse>()

        val records = repository.evidenceByChunkIds(
            chunkIds = response.hits.map(CocoSearchHit::id),
            filters = request.filters.copy(documentKinds = setOf(DocumentKind.CODE)),
            principal = principal,
        ).associateBy { it.chunk.id }
        val candidates = response.hits.mapNotNull { hit ->
            val record = records[hit.id] ?: return@mapNotNull null
            RankedEvidence(
                EvidenceRecord(record.chunk, record.document, record.source),
                hit.score,
            )
        }
        return RetrievalChannelResult(name, kind, candidates)
    }
}

private fun RequestPrincipal.cocoIndexSubjects(): List<String> = buildSet {
    add("*")
    userId?.let { add("user:$it") }
    groupIds.forEach { add("group:$it") }
    roleIds.forEach { add("role:$it") }
    serviceId?.let { add("service:$it") }
}.sorted()

private fun requireSafeIndexerBaseUrl(baseUrl: String, bearerToken: String?): String {
    val trimmed = baseUrl.trim().trimEnd('/')
    val uri = runCatching { URI(trimmed) }.getOrElse {
        throw IllegalArgumentException("CocoIndex URL must be an absolute URI", it)
    }
    val host = uri.host?.lowercase()?.removePrefix("[")?.removeSuffix("]")
    val loopbackHttp = uri.scheme.equals("http", ignoreCase = true) &&
        host in setOf("localhost", "127.0.0.1", "::1")
    require(loopbackHttp || uri.scheme.equals("https", ignoreCase = true)) {
        "CocoIndex URL must use HTTPS or exact loopback HTTP"
    }
    require(uri.userInfo == null && uri.query == null && uri.fragment == null) {
        "CocoIndex URL must not contain credentials, a query, or a fragment"
    }
    require(loopbackHttp || !bearerToken.isNullOrBlank()) {
        "A CocoIndex bearer token is required for non-loopback service URLs"
    }
    return "$trimmed/v1/search"
}

package io.knowledgebase.mcp

import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.SearchFilters
import io.knowledgebase.model.SearchRequest
import io.knowledgebase.model.publicEvidenceMetadata
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.storage.KnowledgeRepository
import io.knowledgebase.retrieval.KnowledgeSearchEngine

class RepositoryMcpServices(
    private val searchEngine: KnowledgeSearchEngine,
    private val repository: KnowledgeRepository,
) : KnowledgeSearchToolService, KnowledgeDocumentToolService, KnowledgeExpertiseToolService {
    override suspend fun search(
        request: SearchToolRequest,
        context: McpCallContext,
    ): SearchToolResult = searchInternal(
        query = request.query,
        filters = SearchFilters(projectIds = request.projectIds, sourceIds = request.sourceIds),
        limit = request.limit,
        context = context,
    )

    override suspend fun searchCode(
        request: SearchCodeToolRequest,
        context: McpCallContext,
    ): SearchToolResult {
        val result = searchInternal(
            query = request.query,
            filters = SearchFilters(
                projectIds = request.projectIds,
                sourceIds = request.sourceIds,
                documentKinds = setOf(DocumentKind.CODE),
                languages = request.languages,
            ),
            limit = request.limit.coerceAtMost(100),
            context = context,
        )
        if (request.pathGlobs.isEmpty()) return result
        val matchers = request.pathGlobs.map(::globRegex)
        return result.copy(
            hits = result.hits.filter { hit ->
                val path = hit.metadata["relativePath"] ?: hit.metadata["filename"] ?: return@filter false
                matchers.any { it.matches(path) }
            }.take(request.limit),
        )
    }

    override suspend fun getDocument(
        request: GetDocumentToolRequest,
        context: McpCallContext,
    ): DocumentToolResult? {
        val document = repository.getDocument(request.documentId, context.toPrincipal()) ?: return null
        return DocumentToolResult(
            documentId = document.id,
            sourceId = document.sourceId,
            title = document.title,
            content = document.content,
            kind = document.kind.name.lowercase(),
            uri = document.url,
            version = document.version,
            sourceModifiedAt = document.sourceModifiedAt?.toString(),
            projectIds = document.projectIds,
            metadata = document.metadata.publicEvidenceMetadata(),
        )
    }

    override suspend fun whoKnows(
        request: WhoKnowsToolRequest,
        context: McpCallContext,
    ): WhoKnowsToolResult {
        val search = searchEngine.search(
            SearchRequest(
                query = request.query,
                filters = SearchFilters(projectIds = request.projectIds),
                limit = (request.limit * 5).coerceAtMost(100),
                candidateLimit = (request.limit * 20).coerceIn(80, 500),
            ),
            context.toPrincipal(),
        )
        data class Accumulator(
            var score: Double = 0.0,
            val reasons: MutableSet<String> = linkedSetOf(),
            val documents: MutableSet<String> = linkedSetOf(),
        )
        val people = linkedMapOf<String, Accumulator>()
        search.response.hits.forEach { hit ->
            val ids = sequenceOf(
                hit.metadata["authorIds"],
                hit.metadata["ownerId"],
                hit.metadata["rootAuthorId"],
            ).filterNotNull().flatMap { it.split(',').asSequence() }.map(String::trim).filter(String::isNotBlank)
            ids.forEach { personId ->
                val accumulator = people.getOrPut(personId) { Accumulator() }
                accumulator.score += hit.scores.final
                accumulator.reasons += "Contributed to ${hit.title}"
                accumulator.documents += hit.documentId
            }
        }
        return WhoKnowsToolResult(
            query = request.query,
            experts = people.entries
                .sortedByDescending { it.value.score }
                .take(request.limit)
                .map { (id, value) ->
                    ExpertiseHit(
                        personId = id,
                        displayName = id,
                        score = value.score.coerceIn(0.0, 1.0),
                        reasons = value.reasons.take(3),
                        documentIds = value.documents.take(10),
                    )
                },
        )
    }

    private suspend fun searchInternal(
        query: String,
        filters: SearchFilters,
        limit: Int,
        context: McpCallContext,
    ): SearchToolResult {
        val result = searchEngine.search(
            SearchRequest(
                query = query,
                filters = filters,
                limit = limit,
                candidateLimit = (limit * 12).coerceIn(80, 500),
            ),
            context.toPrincipal(),
        )
        return SearchToolResult(
            query = query,
            hits = result.response.hits.map { hit ->
                SearchToolHit(
                    documentId = hit.documentId,
                    chunkId = hit.chunkId,
                    sourceId = hit.sourceId,
                    title = hit.title,
                    excerpt = hit.excerpt,
                    score = hit.scores.final,
                    uri = hit.url,
                    projectIds = hit.projectIds,
                    metadata = hit.metadata,
                )
            },
            total = result.response.totalCandidates,
        )
    }

    private fun McpCallContext.toPrincipal(): RequestPrincipal = RequestPrincipal(
        userId = principalId.takeUnless { attributes["principal_kind"] == "service" },
        serviceId = principalId.takeIf { attributes["principal_kind"] == "service" },
        groupIds = groups,
        roleIds = attributes["roles"]?.split(',')?.map(String::trim)?.filter(String::isNotBlank)?.toSet().orEmpty(),
    )

    private fun globRegex(glob: String): Regex {
        val regex = buildString {
            append('^')
            var index = 0
            while (index < glob.length) {
                when (val character = glob[index]) {
                    '*' -> if (index + 1 < glob.length && glob[index + 1] == '*') {
                        append(".*")
                        index++
                    } else append("[^/]*")
                    '?' -> append("[^/]")
                    '.', '(', ')', '+', '|', '^', '$', '@', '%' -> append('\\').append(character)
                    else -> append(character)
                }
                index++
            }
            append('$')
        }
        return Regex(regex)
    }
}

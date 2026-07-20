package io.knowledgebase.api

import io.knowledgebase.KnowledgeRuntime
import io.knowledgebase.model.AnswerRequest
import io.knowledgebase.model.AnswerStatus
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.SearchFilters
import io.knowledgebase.model.SearchRequest
import io.knowledgebase.model.SearchResponse
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.security.contextRevision
import io.knowledgebase.storage.DocumentQuery
import io.knowledgebase.storage.KnowledgeRepository
import io.knowledgebase.storage.KnowledgeScope
import io.knowledgebase.storage.ScopeType
import java.time.Instant
import java.util.Locale
import java.util.UUID

class KnowledgeFacade(
    private val runtime: KnowledgeRuntime,
    private val repository: KnowledgeRepository = runtime.repository,
    private val answers: AnswerStore = runtime.answerStore,
    private val pages: PageStore = runtime.pageStore,
    val sources: SourceService = SourceService(runtime),
) {
    suspend fun bootstrap(principal: RequestPrincipal): BootstrapResponse {
        val documentQuery = DocumentQuery(limit = 500)
        val documents = repository.listDocuments(documentQuery, principal)
        val documentCountsBySource = repository.documentCountsBySource(principal)
        val documentCount = documentCountsBySource.values.sum()
        val documentViews = documents.map { it.toView() }
        val sourceModels = repository.listSources(principal)
        val readableSourceIds = sourceModels.mapTo(mutableSetOf()) { it.id }
        val projects = repository.listProjects(principal).map { project ->
            val scoped = documents.filter { project.id in it.projectIds }.map { it.toView() }
            project.toView(scoped, readableSourceIds)
        }
        val sourceViews = sourceModels.map { source ->
            source.toView(documentCountsBySource[source.id] ?: 0)
        }
        val recent = documents
            .sortedByDescending { it.sourceModifiedAt ?: it.indexedAt }
            .take(5)
            .map { it.toView() }
        return BootstrapResponse(
            workspace = WorkspaceView(generatedAt = Instant.now().toString()),
            stats = WorkspaceStatsView(
                documentCount = documentCount,
                sourceCount = sourceModels.size,
                projectCount = projects.size,
                authoritativeCount = documentViews.count { it.authority == "authoritative" },
                reviewCount = documentViews.count {
                    it.authority == "needs-review" || it.freshness.status == "stale"
                },
            ),
            documents = documentViews,
            recentDocuments = recent,
            featuredDocuments = documentViews
                .sortedWith(compareBy<DocumentView> { it.authority != "authoritative" }.thenBy { it.title })
                .take(5),
            projects = projects,
            sources = sourceViews,
            suggestedQuestions = suggestedQuestions(documents.isEmpty()),
            runtime = buildMap {
                put("mode", "live")
                put("storage", runtime.settings.storageMode.name.lowercase())
                put("answerSynthesis", runtime.answerSynthesisDescription)
                put("proseEmbedding", runtime.embeddingProviderDescription)
                put("proseEmbeddingModel", runtime.embeddingModel.name)
                put("proseEmbeddingGeneration", runtime.embeddingModel.generation)
                put("proseEmbeddingRevision", runtime.embeddingModel.revision ?: "unversioned")
                put("proseEmbeddingDimensions", runtime.embeddingModel.dimensions.toString())
                runtime.proseEmbeddingBackfillStatus()?.let { backfill ->
                    put("proseEmbeddingState", backfill.phase.name.lowercase())
                }
                put("codeIndexer", "cocoindex")
                runtime.codeEmbeddingGeneration?.let { put("codeEmbeddingGeneration", it) }
                put("codeEmbeddingState", runtime.codeEmbeddingStatus())
                put("sourceManagement", if (sources.canManageSources(principal)) "allowed" else "denied")
                put("principalContextRevision", principal.contextRevision())
            },
        )
    }

    suspend fun listDocuments(
        q: String?,
        kind: String?,
        scopeType: String?,
        scopeId: String?,
        limit: Int,
        principal: RequestPrincipal,
        offset: Int = 0,
    ): ItemsResponse<DocumentView> {
        val query = DocumentQuery(
            text = q,
            kind = parseDocumentKind(kind),
            scope = scope(scopeType, scopeId),
            limit = limit.coerceIn(1, 500),
            offset = offset,
        )
        val documents = repository.listDocuments(query, principal).map { it.toView() }
        return ItemsResponse(
            items = documents,
            total = repository.countDocuments(query, principal),
        )
    }

    suspend fun document(id: String, principal: RequestPrincipal): DocumentResponse? {
        val document = repository.getDocument(id, principal) ?: return null
        val relatedIds = document.metadata["relatedIds"]
            ?.split(',')
            ?.map(String::trim)
            ?.filter(String::isNotBlank)
            .orEmpty()
        val related = relatedIds.mapNotNull { repository.getDocument(it, principal) }.map { it.toView() }
        return DocumentResponse(document.toView(), related)
    }

    suspend fun listProjects(principal: RequestPrincipal): ItemsResponse<ProjectView> {
        val documents = repository.listDocuments(DocumentQuery(limit = 500), principal)
        val readableSourceIds = repository.listSources(principal).mapTo(mutableSetOf()) { it.id }
        return ItemsResponse(
            repository.listProjects(principal).map { project ->
                project.toView(
                    documents.filter { project.id in it.projectIds }.map { it.toView() },
                    readableSourceIds,
                )
            },
        )
    }

    suspend fun project(id: String, principal: RequestPrincipal): ProjectView? {
        val project = repository.getProject(id, principal) ?: return null
        val documents = repository.listDocuments(
            DocumentQuery(
                scope = KnowledgeScope(ScopeType.PROJECT, id),
                limit = 500,
            ),
            principal,
        ).map { it.toView() }
        val readableSourceIds = repository.listSources(principal).mapTo(mutableSetOf()) { it.id }
        return project.toView(documents, readableSourceIds)
    }

    suspend fun createProject(request: CreateProjectRequest, principal: RequestPrincipal): ProjectView {
        require(request.name.isNotBlank()) { "Project name is required" }
        val projectUuid = UUID.randomUUID()
        val slug = "${request.name.slug()}-$projectUuid"
        val project = KnowledgeProject(
            id = "project_$projectUuid",
            slug = slug,
            name = request.name.trim(),
            description = request.description.trim(),
            accessPolicy = KnowledgeRuntime.managedPolicy(principal),
        )
        repository.upsertProject(project)
        return project.toView(emptyList(), emptySet())
    }

    suspend fun ask(request: AskApiRequest, principal: RequestPrincipal): AnswerView {
        val answer = generateAnswer(request, principal)
        answers.save(answer, principal)
        return answer
    }

    suspend fun createPage(request: CreatePageRequest, principal: RequestPrincipal): PageView {
        val answer = generateAnswer(
            AskApiRequest(question = request.question, scope = request.scope, detail = request.detail),
            principal,
        )
        if (answer.insufficientEvidence || answer.citations.isEmpty()) {
            throw InsufficientPageEvidenceException()
        }

        answers.save(answer, principal)
        val page = SavedPage(
            id = "page_${UUID.randomUUID()}",
            answerId = answer.id,
            title = pageTitle(answer.question),
            createdAt = Instant.now(),
        )
        check(pages.save(page, principal)) { "The generated page could not be persisted" }
        return page.toView(checkNotNull(this.answer(page.answerId, principal)))
    }

    suspend fun listPages(principal: RequestPrincipal): ItemsResponse<PageSummaryView> {
        val pageViews = pages.list(principal).mapNotNull { page ->
            this.answer(page.answerId, principal)?.let { answer -> page.toSummaryView(answer) }
        }
        return ItemsResponse(pageViews)
    }

    suspend fun page(id: String, principal: RequestPrincipal): PageView? {
        val page = pages.get(id, principal) ?: return null
        val answer = answer(page.answerId, principal) ?: return null
        return page.toView(answer)
    }

    private suspend fun generateAnswer(request: AskApiRequest, principal: RequestPrincipal): AnswerView {
        require(request.question.isNotBlank()) { "Question is required" }
        require(request.question.length <= 4_000) { "Question is too long" }
        val filters = request.scope.toFilters()
        val response = runtime.answerService.answer(
            AnswerRequest(
                question = request.question.trim(),
                filters = filters,
                maximumCitations = 8,
                includeSearchHits = false,
                detail = request.detail,
            ),
            principal,
        )
        val projectedCitations = response.citations.map { citation ->
            val document = repository.getDocument(citation.documentId, principal) ?: return@map null
            val updated = document.sourceModifiedAt ?: document.indexedAt
            val locator = buildString {
                append(citation.url ?: "knowledge://${citation.sourceId}/${citation.documentId}")
                citation.lineStart?.let { start ->
                    append("#L").append(start)
                    citation.lineEnd?.takeIf { it != start }?.let { append("-L").append(it) }
                }
            }
            CitationView(
                id = citation.chunkId,
                number = citation.index,
                title = citation.title,
                excerpt = citation.excerpt,
                locator = locator,
                documentId = citation.documentId,
                sourceId = citation.sourceId,
                authority = document.authority.toView(),
                freshness = freshness(updated),
                url = citation.url,
            )
        }
        val permissionsChanged = projectedCitations.any { it == null }
        val citations = projectedCitations.filterNotNull()
        val answer = AnswerView(
            id = "answer_${UUID.randomUUID()}",
            question = response.question,
            answerMarkdown = if (permissionsChanged) {
                "I can't provide a grounded answer because access to supporting evidence changed while the answer was being prepared."
            } else {
                response.answer
            },
            insufficientEvidence = permissionsChanged || response.status == AnswerStatus.INSUFFICIENT_EVIDENCE,
            scope = if (permissionsChanged) KnowledgeScopeView(label = "Access changed") else request.scope.normalized(),
            citations = if (permissionsChanged) emptyList() else citations,
            followUps = if (permissionsChanged) {
                listOf("Ask the question again using knowledge you can currently access.")
            } else {
                followUps(response.status == AnswerStatus.INSUFFICIENT_EVIDENCE)
            },
            createdAt = response.generatedAt.toString(),
            confidence = if (permissionsChanged) 0.0 else response.confidence,
            warnings = if (permissionsChanged) {
                (response.warnings + "permissions_changed_during_answer").distinct()
            } else {
                response.warnings
            },
            detail = request.detail,
        )
        return answer
    }

    suspend fun answer(id: String, principal: RequestPrincipal): AnswerView? {
        val saved = answers.get(id, principal) ?: return null
        if (saved.citations.isEmpty()) {
            return if (saved.insufficientEvidence) saved else saved.redactedForChangedAccess()
        }

        val citationsRemainAccessible = saved.citations
            .map(CitationView::documentId)
            .distinct()
            .all { documentId -> repository.getDocument(documentId, principal) != null }
        if (citationsRemainAccessible) return saved

        return saved.redactedForChangedAccess()
    }

    suspend fun feedback(
        id: String,
        request: FeedbackRequest,
        principal: RequestPrincipal,
    ): Boolean = answers.feedback(id, request, principal)

    suspend fun search(request: SearchRequest, principal: RequestPrincipal): SearchResponse =
        runtime.searchEngine.search(request, principal).response

    private fun KnowledgeScopeView.toFilters(): SearchFilters = when (type) {
        "workspace" -> SearchFilters()
        "project" -> SearchFilters(projectIds = setOf(requireNotNull(id)))
        "source" -> SearchFilters(sourceIds = setOf(requireNotNull(id)))
        "document" -> SearchFilters(documentIds = setOf(requireNotNull(id)))
        else -> throw IllegalArgumentException("Unsupported knowledge scope type: $type")
    }

    private fun KnowledgeScopeView.normalized(): KnowledgeScopeView = when (type) {
        "workspace" -> KnowledgeScopeView()
        "project", "source", "document" -> copy(
            label = label.ifBlank { "Selected knowledge" },
        )
        else -> throw IllegalArgumentException("Unsupported knowledge scope type: $type")
    }

    private fun scope(type: String?, id: String?): KnowledgeScope {
        if (type == null || type == "workspace") {
            require(id == null) { "Workspace document scope must not contain an id" }
            return KnowledgeScope()
        }
        require(type in setOf("project", "source", "document")) {
            "Document scope type must be workspace, project, source, or document"
        }
        require(!id.isNullOrBlank() && id.length <= 256) {
            "Scoped document requests require an id between 1 and 256 characters"
        }
        return when (type) {
            "project" -> KnowledgeScope(ScopeType.PROJECT, id)
            "source" -> KnowledgeScope(ScopeType.SOURCE, id)
            "document" -> KnowledgeScope(ScopeType.DOCUMENT, id)
            else -> throw IllegalArgumentException("Unsupported document scope type: $type")
        }
    }

    private fun parseDocumentKind(value: String?): DocumentKind? {
        val raw = value?.trim() ?: return null
        if (raw.equals("all", ignoreCase = true)) return null
        require(raw.isNotEmpty()) { "Document kind must not be blank" }
        return runCatching {
            DocumentKind.valueOf(raw.replace('-', '_').uppercase(Locale.ROOT))
        }.getOrElse {
            throw IllegalArgumentException("Unsupported document kind: $raw")
        }
    }

    private fun suggestedQuestions(empty: Boolean): List<String> = if (empty) {
        listOf(
            "How do I connect our first repository?",
            "Which Slack channels should become knowledge sources?",
            "How are source permissions enforced?",
        )
    } else {
        listOf(
            "What are the most important current decisions?",
            "Which systems are involved in our critical workflows?",
            "Which knowledge is stale or weakly supported?",
        )
    }

    private fun followUps(insufficient: Boolean): List<String> = if (insufficient) {
        listOf("What knowledge is available in this scope?", "Which source should we connect next?")
    } else {
        listOf("What evidence most strongly supports this?", "What related knowledge should I review?")
    }

    private fun String.slug(): String = lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .ifBlank { "project" }

    private fun pageTitle(question: String): String {
        val normalized = question
            .trim()
            .replace(Regex("\\s+"), " ")
            .trimEnd { it.isWhitespace() || it in "?!.:;" }
            .ifBlank { "Generated page" }
            .replaceFirstChar { it.titlecase(Locale.ROOT) }
        return if (normalized.length <= MAX_PAGE_TITLE_LENGTH) {
            normalized
        } else {
            "${normalized.take(MAX_PAGE_TITLE_LENGTH - 1).trimEnd()}…"
        }
    }

    private fun SavedPage.toSummaryView(answer: AnswerView): PageSummaryView = PageSummaryView(
        id = id,
        title = title,
        question = answer.question,
        scope = answer.scope,
        createdAt = createdAt.toString(),
    )

    private fun SavedPage.toView(answer: AnswerView): PageView = PageView(
        id = id,
        title = title,
        question = answer.question,
        bodyMarkdown = answer.answerMarkdown,
        scope = answer.scope,
        citations = answer.citations,
        createdAt = createdAt.toString(),
        confidence = answer.confidence,
        warnings = answer.warnings,
        insufficientEvidence = answer.insufficientEvidence,
        detail = answer.detail,
    )

    private fun AnswerView.redactedForChangedAccess(): AnswerView = copy(
        answerMarkdown = "This saved answer is no longer available because access to its supporting evidence changed.",
        insufficientEvidence = true,
        scope = KnowledgeScopeView(label = "Access changed"),
        citations = emptyList(),
        followUps = listOf("Ask the question again using knowledge you can currently access."),
        confidence = 0.0,
        warnings = listOf("permissions_changed"),
    )

    private companion object {
        const val MAX_PAGE_TITLE_LENGTH = 120
    }
}

class InsufficientPageEvidenceException : RuntimeException(
    "The available evidence was not strong enough to create a page",
)

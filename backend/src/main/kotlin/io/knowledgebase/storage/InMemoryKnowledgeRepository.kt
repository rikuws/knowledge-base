package io.knowledgebase.storage

import io.knowledgebase.connectors.DelegatedIndexReceipt
import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SearchFilters
import io.knowledgebase.model.evidenceAnchorChunkId
import io.knowledgebase.model.isSemanticIndexable
import io.knowledgebase.model.isSourceBackedEvidence
import io.knowledgebase.model.validateEvidenceProjectionAnchors
import io.knowledgebase.security.DefaultAccessControl
import io.knowledgebase.security.Permission
import io.knowledgebase.security.RequestPrincipal
import java.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class InMemoryKnowledgeRepository(
    private val accessControl: DefaultAccessControl = DefaultAccessControl(),
) : KnowledgeRepository {
    private val mutex = Mutex()
    private val projects = linkedMapOf<String, KnowledgeProject>()
    private val sources = linkedMapOf<String, KnowledgeSource>()
    private val documents = linkedMapOf<String, KnowledgeDocument>()
    private val chunks = linkedMapOf<String, KnowledgeChunk>()
    private val tombstones = mutableSetOf<String>()

    override suspend fun initialize() = Unit

    override suspend fun listProjects(principal: RequestPrincipal): List<KnowledgeProject> =
        mutex.withLock {
            projects.values
                .filter { accessControl.isAllowed(principal, it.accessPolicy, Permission.READ) }
                .sortedBy { it.name.lowercase() }
        }

    override suspend fun getProject(id: String, principal: RequestPrincipal): KnowledgeProject? =
        mutex.withLock {
            projects[id]?.takeIf {
                accessControl.isAllowed(principal, it.accessPolicy, Permission.READ)
            }
        }

    override suspend fun listSources(principal: RequestPrincipal): List<KnowledgeSource> =
        mutex.withLock {
            sources.values
                .filter { accessControl.isAllowed(principal, it.accessPolicy, Permission.READ) }
                .sortedBy { it.name.lowercase() }
        }

    override suspend fun getSource(id: String, principal: RequestPrincipal): KnowledgeSource? =
        mutex.withLock {
            sources[id]?.takeIf {
                accessControl.isAllowed(principal, it.accessPolicy, Permission.READ)
            }
        }

    override suspend fun listDocuments(
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): List<KnowledgeDocument> = mutex.withLock {
        matchingDocuments(query, principal)
            .sortedWith(
                compareByDescending<KnowledgeDocument> { it.sourceModifiedAt ?: it.indexedAt }
                    .thenBy { it.title.lowercase() }
                    .thenBy(KnowledgeDocument::id),
            )
            .drop(query.offset)
            .take(query.limit)
            .toList()
    }

    override suspend fun countDocuments(
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): Int = mutex.withLock {
        matchingDocuments(query, principal).count()
    }

    override suspend fun documentCountsBySource(principal: RequestPrincipal): Map<String, Int> =
        mutex.withLock {
            documents.values.asSequence()
                .filterNot { it.id in tombstones }
                .filter { isReadable(it, principal) }
                .groupingBy(KnowledgeDocument::sourceId)
                .eachCount()
        }

    override suspend fun getDocument(id: String, principal: RequestPrincipal): KnowledgeDocument? =
        mutex.withLock {
            documents[id]
                ?.takeIf { it.id !in tombstones }
                ?.takeIf { isReadable(it, principal) }
        }

    override suspend fun lexicalEvidence(
        query: String,
        filters: SearchFilters,
        limit: Int,
        principal: RequestPrincipal,
    ): List<ScoredEvidenceRecord> {
        require(query.isNotBlank()) { "Lexical query must not be blank" }
        require(limit in 1..MAX_RETRIEVAL_CANDIDATES) { "Retrieval limit is out of range" }
        return mutex.withLock {
            filteredEvidence(filters, principal)
                .filter { evidence -> evidence.chunk.isSourceBackedEvidence() }
                .mapNotNull { evidence ->
                    lexicalScore(query, evidence.chunk)
                        .takeIf { it > 0.0 }
                        ?.let { ScoredEvidenceRecord(evidence, it) }
                }
                .sortedByDescending(ScoredEvidenceRecord::score)
                .take(limit)
                .toList()
        }
    }

    override suspend fun semanticEvidence(
        queryEmbedding: List<Float>,
        filters: SearchFilters,
        limit: Int,
        principal: RequestPrincipal,
        generation: String?,
    ): List<ScoredEvidenceRecord> {
        require(queryEmbedding.isNotEmpty() && queryEmbedding.all(Float::isFinite)) {
            "Query embedding must be non-empty and finite"
        }
        require(limit in 1..MAX_RETRIEVAL_CANDIDATES) { "Retrieval limit is out of range" }
        return mutex.withLock {
            val readableEvidence = filteredEvidence(filters, principal).toList()
            val readableById = readableEvidence.associateBy { it.chunk.id }
            readableEvidence.asSequence()
                .filter { evidence -> evidence.chunk.isSemanticIndexable() }
                .filter { evidence ->
                    generation == null || evidence.chunk.metadata["embeddingGeneration"] == generation
                }
                .mapNotNull { evidence ->
                    evidence.chunk.embedding
                        ?.takeIf { it.size == queryEmbedding.size }
                        ?.let { embedding ->
                            val anchoredEvidence = evidence.sourceBackedAnchor(readableById)
                                ?: return@mapNotNull null
                            ScoredEvidenceRecord(
                                anchoredEvidence,
                                cosineSimilarity(queryEmbedding, embedding),
                            )
                        }
                }
                .sortedByDescending(ScoredEvidenceRecord::score)
                .distinctBy { it.evidence.chunk.id }
                .take(limit)
                .toList()
        }
    }

    override suspend fun evidenceByChunkIds(
        chunkIds: List<String>,
        filters: SearchFilters,
        principal: RequestPrincipal,
    ): List<EvidenceRecord> {
        require(chunkIds.size <= MAX_RETRIEVAL_CANDIDATES) { "Too many chunk ids requested" }
        require(chunkIds.all(String::isNotBlank)) { "Chunk ids must not be blank" }
        if (chunkIds.isEmpty()) return emptyList()
        return mutex.withLock {
            val requested = chunkIds.toSet()
            val byId = filteredEvidence(filters, principal)
                .filter { it.chunk.isSourceBackedEvidence() }
                .filter { it.chunk.id in requested }
                .associateBy { it.chunk.id }
            chunkIds.distinct().mapNotNull(byId::get)
        }
    }

    override suspend fun neighbors(
        documentId: String,
        ordinal: Int,
        radius: Int,
        principal: RequestPrincipal,
    ): List<EvidenceRecord> {
        require(radius in 0..5) { "Neighbor radius must be between zero and five" }
        return mutex.withLock {
            val document = documents[documentId] ?: return@withLock emptyList()
            val source = sources[document.sourceId] ?: return@withLock emptyList()
            if (document.id in tombstones || !isReadable(document, principal)) return@withLock emptyList()
            chunks.values.asSequence()
                .filter { it.documentId == documentId && it.ordinal in (ordinal - radius)..(ordinal + radius) }
                .filter(KnowledgeChunk::isSourceBackedEvidence)
                .filter { isReadable(source, document, it, principal) }
                .sortedBy { it.ordinal }
                .map { EvidenceRecord(source, document, it) }
                .toList()
        }
    }

    override suspend fun upsertProject(project: KnowledgeProject) {
        mutex.withLock { projects[project.id] = project.copy(updatedAt = Instant.now()) }
    }

    override suspend fun upsertSource(source: KnowledgeSource) {
        mutex.withLock { upsertSourceLocked(source) }
    }

    override suspend fun upsertDocuments(
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
        proseEmbeddingGeneration: String?,
    ) {
        validateBatchShape(documents, chunks)
        validateEmbeddingGeneration(chunks, proseEmbeddingGeneration)
        mutex.withLock { upsertDocumentsLocked(documents, chunks) }
    }

    override suspend fun tombstoneDocuments(sourceId: String, documentIds: Set<String>) {
        mutex.withLock { tombstoneDocumentsLocked(sourceId, documentIds) }
    }

    override suspend fun commitIngestion(
        source: KnowledgeSource,
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
        tombstonedDocumentIds: Set<String>,
        delegatedIndexReceipts: List<DelegatedIndexReceipt>,
        proseEmbeddingGeneration: String?,
    ) {
        require(delegatedIndexReceipts.isEmpty()) {
            "Delegated index targets require PostgreSQL storage"
        }
        validateBatchShape(documents, chunks)
        validateEmbeddingGeneration(chunks, proseEmbeddingGeneration)
        require(documents.all { it.sourceId == source.id }) {
            "An ingestion batch may only publish documents owned by its source"
        }
        require(chunks.all { it.sourceId == source.id }) {
            "An ingestion batch may only publish chunks owned by its source"
        }
        mutex.withLock {
            // Perform every fallible invariant check before mutating the maps.
            validateDocumentsLocked(documents, chunks, source)
            require(tombstonedDocumentIds.all { documentId ->
                val existing = this.documents[documentId]
                existing == null || existing.sourceId == source.id
            }) {
                "An ingestion batch cannot tombstone another source's document"
            }
            upsertSourceLocked(source)
            publishDocumentsLocked(documents, chunks)
            tombstoneDocumentsLocked(source.id, tombstonedDocumentIds)
        }
    }

    private fun upsertSourceLocked(source: KnowledgeSource) {
        require(projects.keys.containsAll(source.projectIds)) {
            "Sources may only reference existing projects"
        }
        val now = Instant.now()
        sources[source.id] = source.copy(updatedAt = now)
        projects.toMap().forEach { (projectId, project) ->
            val sourceIds = if (projectId in source.projectIds) {
                project.sourceIds + source.id
            } else {
                project.sourceIds - source.id
            }
            if (sourceIds != project.sourceIds) {
                projects[projectId] = project.copy(sourceIds = sourceIds, updatedAt = now)
            }
        }
    }

    private fun upsertDocumentsLocked(
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
    ) {
        validateDocumentsLocked(documents, chunks)
        publishDocumentsLocked(documents, chunks)
    }

    private fun validateDocumentsLocked(
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
        proposedSource: KnowledgeSource? = null,
    ) {
        val documentsById = documents.associateBy { it.id }
        require(documents.all { document ->
            val existing = this.documents[document.id]
            existing == null || existing.sourceId == document.sourceId
        }) {
            "A document batch cannot replace a document owned by another source"
        }
        require(documents.all { document ->
            val source = proposedSource?.takeIf { it.id == document.sourceId } ?: sources[document.sourceId]
            source?.projectIds?.containsAll(document.projectIds) == true
        }) {
            "Documents must reference an existing source without widening its project scope"
        }
        require(chunks.all { chunk ->
            val document = documentsById[chunk.documentId] ?: this.documents[chunk.documentId]
            document != null &&
                chunk.sourceId == document.sourceId &&
                document.projectIds.containsAll(chunk.projectIds)
        }) {
            "Every chunk must reference a document without changing its source or widening its project scope"
        }
    }

    private fun publishDocumentsLocked(
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
    ) {
        val documentIds = documents.mapTo(mutableSetOf()) { it.id }
        documents.forEach {
            this.documents[it.id] = it
            tombstones.remove(it.id)
        }
        if (documentIds.isNotEmpty()) {
            this.chunks.entries.removeIf { (_, chunk) -> chunk.documentId in documentIds }
        }
        chunks.forEach { chunk ->
            this.chunks[chunk.id] = if (chunk.isSemanticIndexable()) {
                chunk
            } else {
                chunk.copy(embedding = null)
            }
        }
    }

    private fun tombstoneDocumentsLocked(sourceId: String, documentIds: Set<String>) {
        val ownedDocumentIds = documentIds.filterTo(mutableSetOf()) { documentId ->
            documents[documentId]?.sourceId == sourceId
        }
        tombstones += ownedDocumentIds
        chunks.entries.removeIf { (_, chunk) -> chunk.documentId in ownedDocumentIds }
    }

    private fun validateBatchShape(
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
    ) {
        require(documents.map { it.id }.distinct().size == documents.size) {
            "A document batch may not contain duplicate ids"
        }
        require(chunks.map { it.id }.distinct().size == chunks.size) {
            "A chunk batch may not contain duplicate ids"
        }
        require(chunks.map { it.documentId to it.ordinal }.distinct().size == chunks.size) {
            "A chunk batch may not contain duplicate document ordinals"
        }
        validateEvidenceProjectionAnchors(chunks)
    }

    private fun validateEmbeddingGeneration(
        chunks: List<KnowledgeChunk>,
        generation: String?,
    ) {
        if (generation == null) return
        val semanticChunks = chunks.filter(KnowledgeChunk::isSemanticIndexable)
        require(semanticChunks.all { it.embedding != null }) {
            "Configured prose ingestion requires an embedding for every semantic-indexable chunk"
        }
        require(semanticChunks.all { it.metadata["embeddingGeneration"] == generation }) {
            "Chunk embedding metadata does not match the requested generation"
        }
    }

    private fun isReadable(document: KnowledgeDocument, principal: RequestPrincipal): Boolean {
        val source = sources[document.sourceId] ?: return false
        return accessControl.isAllowed(
            principal,
            listOf(source.accessPolicy, document.accessPolicy),
            Permission.READ,
        )
    }

    private fun matchingDocuments(
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): Sequence<KnowledgeDocument> {
        if (query.scope.type == ScopeType.PROJECT) {
            val project = projects[query.scope.id] ?: return emptySequence()
            if (!accessControl.isAllowed(principal, project.accessPolicy, Permission.READ)) {
                return emptySequence()
            }
        }
        return documents.values.asSequence()
            .filterNot { it.id in tombstones }
            .filter { document -> isReadable(document, principal) }
            .filter { document -> query.kind == null || document.kind == query.kind }
            .filter { document -> query.text.isNullOrBlank() || document.matches(query.text) }
            .filter { document -> document.inScope(query.scope) }
    }

    private fun isReadable(
        source: KnowledgeSource,
        document: KnowledgeDocument,
        chunk: KnowledgeChunk,
        principal: RequestPrincipal,
    ): Boolean = accessControl.isAllowed(
        principal,
        listOf(source.accessPolicy, document.accessPolicy, chunk.accessPolicy),
        Permission.READ,
    )

    private fun KnowledgeDocument.matches(text: String?): Boolean {
        if (text.isNullOrBlank()) return true
        val query = text.trim()
        return title.contains(query, ignoreCase = true) ||
            content.contains(query, ignoreCase = true) ||
            metadata.any { (key, value) ->
                key.contains(query, ignoreCase = true) || value.contains(query, ignoreCase = true)
            }
    }

    private fun KnowledgeDocument.inScope(scope: KnowledgeScope): Boolean = when (scope.type) {
        ScopeType.WORKSPACE -> true
        ScopeType.PROJECT -> scope.id in projectIds
        ScopeType.SOURCE -> sourceId == scope.id
        ScopeType.DOCUMENT -> id == scope.id
    }

    private fun EvidenceRecord.matches(filters: SearchFilters): Boolean {
        if (filters.projectIds.isNotEmpty() && projectIds().intersect(filters.projectIds).isEmpty()) return false
        if (filters.sourceIds.isNotEmpty() && source.id !in filters.sourceIds) return false
        if (filters.documentIds.isNotEmpty() && document.id !in filters.documentIds) return false
        if (filters.documentKinds.isNotEmpty() && document.kind !in filters.documentKinds) return false
        if (filters.languages.isNotEmpty() &&
            document.language?.lowercase() !in filters.languages.map(String::lowercase)
        ) return false
        if (filters.tags.isNotEmpty()) {
            val tags = document.metadata["tags"]
                ?.split(',', ';')
                ?.map { it.trim().lowercase() }
                ?.toSet()
                .orEmpty()
            if (tags.intersect(filters.tags.map(String::lowercase).toSet()).isEmpty()) return false
        }
        val modified = document.sourceModifiedAt
        if (filters.modifiedAfter != null && (modified == null || modified.isBefore(filters.modifiedAfter))) return false
        if (filters.modifiedBefore != null && (modified == null || modified.isAfter(filters.modifiedBefore))) return false
        return true
    }

    private fun EvidenceRecord.projectIds(): Set<String> = when {
        chunk.projectIds.isNotEmpty() -> chunk.projectIds
        document.projectIds.isNotEmpty() -> document.projectIds
        else -> source.projectIds
    }

    private fun filteredEvidence(
        filters: SearchFilters,
        principal: RequestPrincipal,
    ): Sequence<EvidenceRecord> {
        if (filters.projectIds.isNotEmpty() && filters.projectIds.any { projectId ->
                val project = projects[projectId]
                project == null || !accessControl.isAllowed(principal, project.accessPolicy, Permission.READ)
            }
        ) return emptySequence()
        return chunks.values.asSequence()
            .mapNotNull { chunk ->
                val document = documents[chunk.documentId] ?: return@mapNotNull null
                val source = sources[chunk.sourceId] ?: return@mapNotNull null
                if (document.id in tombstones || !isReadable(source, document, chunk, principal)) {
                    return@mapNotNull null
                }
                EvidenceRecord(source, document, chunk)
            }
            .filter { it.matches(filters) }
    }

    private fun EvidenceRecord.sourceBackedAnchor(
        readableById: Map<String, EvidenceRecord>,
    ): EvidenceRecord? {
        if (chunk.isSourceBackedEvidence()) return this
        val anchor = chunk.evidenceAnchorChunkId()?.let(readableById::get) ?: return null
        return anchor.takeIf {
            it.chunk.isSourceBackedEvidence() &&
                it.chunk.documentId == chunk.documentId &&
                it.chunk.sourceId == chunk.sourceId
        }
    }

    private fun lexicalScore(query: String, chunk: KnowledgeChunk): Double {
        val terms = TERM.findAll(query.lowercase()).map(MatchResult::value).distinct().toList()
        if (terms.isEmpty()) return 0.0
        val searchable = buildString {
            append(chunk.headingPath.joinToString(" ")).append('\n')
            append(chunk.contextualText).append('\n').append(chunk.content)
        }.lowercase()
        val matched = terms.count(searchable::contains)
        return matched.toDouble() / terms.size
    }

    private fun cosineSimilarity(left: List<Float>, right: List<Float>): Double {
        var dot = 0.0
        var leftNorm = 0.0
        var rightNorm = 0.0
        left.indices.forEach { index ->
            val leftValue = left[index].toDouble()
            val rightValue = right[index].toDouble()
            dot += leftValue * rightValue
            leftNorm += leftValue * leftValue
            rightNorm += rightValue * rightValue
        }
        if (leftNorm == 0.0 || rightNorm == 0.0) return 0.0
        return dot / kotlin.math.sqrt(leftNorm * rightNorm)
    }

    private companion object {
        const val MAX_RETRIEVAL_CANDIDATES = 1_000
        val TERM = Regex("[\\p{L}\\p{N}_]+")
    }
}

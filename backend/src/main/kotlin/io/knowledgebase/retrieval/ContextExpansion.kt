package io.knowledgebase.retrieval

import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.isSourceBackedEvidence
import io.knowledgebase.security.AccessControl
import io.knowledgebase.security.DefaultAccessControl
import io.knowledgebase.security.Permission
import io.knowledgebase.security.RequestPrincipal
import kotlin.math.abs

interface ContextExpander {
    suspend fun expand(
        candidate: ScoredEvidence,
        radius: Int,
        principal: RequestPrincipal,
    ): ExpandedEvidence
}

class NeighborContextExpander(
    private val provider: NeighborChunkProvider?,
    private val accessControl: AccessControl = DefaultAccessControl(),
    private val maximumCharacters: Int = 12_000,
) : ContextExpander {
    init {
        require(maximumCharacters >= 1_000) { "maximumCharacters must be at least 1000" }
    }

    override suspend fun expand(
        candidate: ScoredEvidence,
        radius: Int,
        principal: RequestPrincipal,
    ): ExpandedEvidence {
        require(radius in 0..5) { "Context expansion radius must be between zero and five" }
        val record = candidate.evidence
        val primary = record.chunk
        require(primary.isSourceBackedEvidence()) {
            "Context expansion requires source-backed primary evidence"
        }
        val neighbors = if (provider == null || radius == 0) {
            emptyList()
        } else {
            provider.neighboringChunks(primary.documentId, primary.ordinal, radius, principal)
                .asSequence()
                .filter { it.documentId == primary.documentId }
                .filter { abs(it.ordinal - primary.ordinal) <= radius }
                .filter(KnowledgeChunk::isSourceBackedEvidence)
                .filter { canRead(it, candidate, principal) }
                .distinctBy(KnowledgeChunk::id)
                .toList()
        }
        val closestFirst = (neighbors + primary)
            .distinctBy(KnowledgeChunk::id)
            .sortedWith(compareBy<KnowledgeChunk> { abs(it.ordinal - primary.ordinal) }.thenBy { it.ordinal })

        val included = mutableListOf<KnowledgeChunk>()
        var usedCharacters = 0
        closestFirst.forEach { chunk ->
            val cost = chunk.content.length + 80
            if (chunk.id == primary.id || usedCharacters + cost <= maximumCharacters) {
                included += chunk
                usedCharacters += cost
            }
        }
        val ordered = included.sortedBy(KnowledgeChunk::ordinal)
        val context = buildString {
            append("Document: ").append(record.document.title).append('\n')
            record.document.url?.let { append("URL: ").append(it).append('\n') }
            ordered.forEach { chunk ->
                append("\n[Chunk ").append(chunk.ordinal)
                if (chunk.lineStart != null) {
                    append(", lines ").append(chunk.lineStart)
                    if (chunk.lineEnd != chunk.lineStart) append('-').append(chunk.lineEnd)
                }
                append("]\n")
                append(chunk.content)
            }
        }.take(maximumCharacters)

        return ExpandedEvidence(candidate, ordered, context)
    }

    private fun canRead(
        neighbor: KnowledgeChunk,
        candidate: ScoredEvidence,
        principal: RequestPrincipal,
    ): Boolean {
        val record = candidate.evidence
        if (!accessControl.isAllowed(principal, neighbor.accessPolicy, Permission.READ)) return false
        if (!accessControl.isAllowed(principal, record.document.accessPolicy, Permission.READ)) return false
        val sourcePolicy = record.source?.accessPolicy
        val inheritsSource = neighbor.accessPolicy.inheritFromSource ||
            record.document.accessPolicy.inheritFromSource
        return sourcePolicy == null || !inheritsSource ||
            accessControl.isAllowed(principal, sourcePolicy, Permission.READ)
    }
}

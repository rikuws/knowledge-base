package io.knowledgebase.retrieval

import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.ScoreBreakdown
import io.knowledgebase.model.SearchHit
import io.knowledgebase.model.SearchMode
import io.knowledgebase.model.SearchRequest
import io.knowledgebase.model.SearchResponse
import io.knowledgebase.model.isSourceBackedEvidence
import io.knowledgebase.model.publicEvidenceMetadata
import io.knowledgebase.security.AccessControl
import io.knowledgebase.security.DefaultAccessControl
import io.knowledgebase.security.Permission
import io.knowledgebase.security.RequestPrincipal
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope

class HybridKnowledgeSearchEngine(
    private val channels: List<RetrievalChannel>,
    private val reranker: CandidateReranker = HeuristicCandidateReranker(),
    private val contextExpander: ContextExpander = NeighborContextExpander(null),
    private val fusion: ReciprocalRankFusion = ReciprocalRankFusion(),
    private val diversifier: EvidenceDiversifier = EvidenceDiversifier(),
    private val recencyScorer: RecencyScorer = ExponentialRecencyScorer(),
    private val authorityScorer: AuthorityScorer = DefaultAuthorityScorer(),
    private val accessControl: AccessControl = DefaultAccessControl(),
    private val weights: HybridScoreWeights = HybridScoreWeights(),
    private val clock: () -> Instant = Instant::now,
) : KnowledgeSearchEngine {
    init {
        require(channels.map(RetrievalChannel::name).distinct().size == channels.size) {
            "Retrieval channel names must be unique"
        }
        require(channels.all { it.name.isNotBlank() }) { "Retrieval channel names must not be blank" }
    }

    override suspend fun search(
        request: SearchRequest,
        principal: RequestPrincipal,
    ): RetrievalOutcome {
        val started = System.nanoTime()
        val selectedChannels = channels.filter { channel ->
            when (request.mode) {
                SearchMode.HYBRID -> true
                SearchMode.LEXICAL -> channel.kind == RetrievalChannelKind.LEXICAL
                SearchMode.SEMANTIC -> channel.kind == RetrievalChannelKind.SEMANTIC
            }
        }
        val channelWarnings = mutableListOf<String>()
        if (selectedChannels.isEmpty()) {
            channelWarnings += "No ${request.mode.name.lowercase()} retrieval channel is configured"
        }
        val results = supervisorScope {
            selectedChannels.map { channel ->
                async {
                    try {
                        val result = channel.search(request, principal)
                        result.copy(
                            channel = channel.name,
                            kind = channel.kind,
                            candidates = result.candidates
                                .asSequence()
                                .filter { it.evidence.chunk.isSourceBackedEvidence() }
                                .filter { matchesFilters(it.evidence, request) }
                                .filter { canRead(it.evidence, principal) }
                                .take(request.candidateLimit)
                                .toList(),
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        RetrievalChannelResult(
                            channel = channel.name,
                            kind = channel.kind,
                            candidates = emptyList(),
                            warning = "Retrieval channel '${channel.name}' was unavailable",
                        )
                    }
                }
            }.awaitAll()
        }
        channelWarnings += results.mapNotNull(RetrievalChannelResult::warning)

        val fused = fusion.fuse(results)
        val now = clock()
        val maximumFused = fused.maxOfOrNull(FusedEvidence::fusedScore)?.takeIf { it > 0.0 } ?: 1.0
        val normalizedNativeScores = normalizeChannelScores(results)
        val preliminary = fused.map { candidate ->
            val lexical = candidate.channelScores.keys
                .filter { candidate.channelKinds[it] == RetrievalChannelKind.LEXICAL }
                .maxOfOrNull { normalizedNativeScores[it to candidate.evidence.chunk.id] ?: 0.0 }
                ?: 0.0
            val semantic = candidate.channelScores.keys
                .filter { candidate.channelKinds[it] == RetrievalChannelKind.SEMANTIC }
                .maxOfOrNull { normalizedNativeScores[it to candidate.evidence.chunk.id] ?: 0.0 }
                ?: 0.0
            val rrf = (candidate.fusedScore / maximumFused).coerceIn(0.0, 1.0)
            val recency = recencyScorer.score(
                candidate.evidence.chunk.sourceModifiedAt,
                candidate.evidence.chunk.indexedAt,
                now,
            )
            val authority = authorityScorer.score(candidate.evidence.chunk.authority).coerceIn(0.0, 1.0)
            val baseWeight = weights.total - weights.reranker
            val baseScore = if (baseWeight == 0.0) 0.0 else (
                weights.reciprocalRankFusion * rrf +
                    weights.lexical * lexical +
                    weights.semantic * semantic +
                    weights.recency * recency +
                    weights.authority * authority
                ) / baseWeight
            ScoredEvidence(
                evidence = candidate.evidence,
                scores = ScoreBreakdown(
                    lexical = lexical,
                    semantic = semantic,
                    reciprocalRankFusion = rrf,
                    recency = recency,
                    authority = authority,
                    final = baseScore.coerceIn(0.0, 1.0),
                ),
                channelRanks = candidate.channelRanks,
                channelScores = candidate.channelScores,
            )
        }.sortedByDescending { it.scores.final }

        val deduplicated = diversifier.deduplicate(preliminary).take(request.candidateLimit)
        val reranked = reranker.rerank(request.query, deduplicated)
        reranked.warning?.let(channelWarnings::add)
        val fullyScored = deduplicated.map { candidate ->
            val rerankerScore = reranked.scores[candidate.evidence.chunk.id] ?: 0.0
            val score = candidate.scores
            val finalScore = (
                weights.reciprocalRankFusion * score.reciprocalRankFusion +
                    weights.lexical * score.lexical +
                    weights.semantic * score.semantic +
                    weights.recency * score.recency +
                    weights.authority * score.authority +
                    weights.reranker * rerankerScore
                ) / weights.total
            candidate.copy(
                scores = score.copy(
                    reranker = rerankerScore.coerceIn(0.0, 1.0),
                    final = finalScore.coerceIn(0.0, 1.0),
                ),
            )
        }.sortedByDescending { it.scores.final }
        val selected = diversifier.diversify(fullyScored, request.limit)
        val expanded = coroutineScope {
            selected.map { candidate ->
                async {
                    val radius = if (request.includeNeighborContext) request.neighborRadius else 0
                    contextExpander.expand(candidate, radius, principal)
                }
            }.awaitAll()
        }
        val hits = expanded.map { evidence -> evidence.toSearchHit(request.query) }
        val elapsed = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0)
        val response = SearchResponse(
            query = request.query,
            hits = hits,
            totalCandidates = deduplicated.size,
            tookMillis = elapsed,
            generatedAt = now,
            warnings = channelWarnings.distinct(),
        )
        return RetrievalOutcome(response, expanded)
    }

    private fun normalizeChannelScores(
        results: List<RetrievalChannelResult>,
    ): Map<Pair<String, String>, Double> = buildMap {
        results.forEach { result ->
            if (result.candidates.isEmpty()) return@forEach
            val minimum = result.candidates.minOf(RankedEvidence::nativeScore)
            val maximum = result.candidates.maxOf(RankedEvidence::nativeScore)
            result.candidates.forEach { candidate ->
                val normalized = if (minimum >= 0.0 && maximum <= 1.0) {
                    candidate.nativeScore
                } else if (maximum == minimum) {
                    1.0
                } else {
                    ((candidate.nativeScore - minimum) / (maximum - minimum)).coerceIn(0.0, 1.0)
                }
                put(result.channel to candidate.evidence.chunk.id, normalized)
            }
        }
    }

    private fun canRead(evidence: EvidenceRecord, principal: RequestPrincipal): Boolean {
        if (!accessControl.isAllowed(principal, evidence.chunk.accessPolicy, Permission.READ)) return false
        if (!accessControl.isAllowed(principal, evidence.document.accessPolicy, Permission.READ)) return false
        val sourcePolicy = evidence.source?.accessPolicy ?: return true
        val inherits = evidence.chunk.accessPolicy.inheritFromSource ||
            evidence.document.accessPolicy.inheritFromSource
        return !inherits || accessControl.isAllowed(principal, sourcePolicy, Permission.READ)
    }

    private fun matchesFilters(evidence: EvidenceRecord, request: SearchRequest): Boolean {
        val filters = request.filters
        if (filters.sourceIds.isNotEmpty() && evidence.chunk.sourceId !in filters.sourceIds) return false
        if (filters.documentIds.isNotEmpty() && evidence.document.id !in filters.documentIds) return false
        val projects = evidence.chunk.projectIds + evidence.document.projectIds
        if (filters.projectIds.isNotEmpty() && projects.intersect(filters.projectIds).isEmpty()) return false
        if (filters.documentKinds.isNotEmpty() && evidence.document.kind !in filters.documentKinds) return false
        if (filters.languages.isNotEmpty()) {
            val language = evidence.document.language?.lowercase(Locale.ROOT) ?: return false
            if (filters.languages.none { it.lowercase(Locale.ROOT) == language }) return false
        }
        val modifiedAt = evidence.chunk.sourceModifiedAt ?: evidence.document.sourceModifiedAt
        if (filters.modifiedAfter != null && (modifiedAt == null || modifiedAt.isBefore(filters.modifiedAfter))) {
            return false
        }
        if (filters.modifiedBefore != null && (modifiedAt == null || modifiedAt.isAfter(filters.modifiedBefore))) {
            return false
        }
        if (filters.tags.isNotEmpty()) {
            val tags = evidence.document.metadata["tags"]
                ?.split(',', ';')
                ?.map { it.trim().lowercase(Locale.ROOT) }
                ?.filter(String::isNotEmpty)
                ?.toSet()
                .orEmpty()
            if (tags.intersect(filters.tags.map { it.lowercase(Locale.ROOT) }.toSet()).isEmpty()) return false
        }
        return true
    }

    private fun ExpandedEvidence.toSearchHit(query: String): SearchHit {
        val record = scored.evidence
        return SearchHit(
            chunkId = record.chunk.id,
            documentId = record.document.id,
            sourceId = record.source?.id ?: record.chunk.sourceId,
            projectIds = record.chunk.projectIds + record.document.projectIds,
            title = record.document.title,
            excerpt = bestExcerpt(record.chunk.content, query),
            contextualText = contextualText,
            headingPath = record.chunk.headingPath,
            url = record.document.url,
            ordinal = record.chunk.ordinal,
            lineStart = record.chunk.lineStart,
            lineEnd = record.chunk.lineEnd,
            scores = scored.scores,
            neighboringChunkIds = chunks.map { it.id }.filterNot { it == record.chunk.id },
            metadata = buildMap {
                putAll(record.document.metadata.publicEvidenceMetadata())
                putAll(record.chunk.metadata.publicEvidenceMetadata())
                put("authority", record.chunk.authority.name)
                put("documentKind", record.document.kind.name)
                record.document.language?.let { put("language", it) }
            },
        )
    }

    private fun bestExcerpt(content: String, query: String, maximumCharacters: Int = 700): String {
        if (content.length <= maximumCharacters) return content.trim()
        val terms = TERM.findAll(query).map(MatchResult::value).filter { it.length >= 3 }.toList()
        val match = terms.minOfOrNull { term ->
            content.indexOf(term, ignoreCase = true).takeIf { it >= 0 } ?: Int.MAX_VALUE
        }?.takeIf { it != Int.MAX_VALUE } ?: 0
        val start = (match - maximumCharacters / 3).coerceIn(0, content.length - maximumCharacters)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (start + maximumCharacters < content.length) "…" else ""
        return prefix + content.substring(start, start + maximumCharacters).trim() + suffix
    }

    companion object {
        private val TERM = Regex("[\\p{L}\\p{N}_]+")
    }
}

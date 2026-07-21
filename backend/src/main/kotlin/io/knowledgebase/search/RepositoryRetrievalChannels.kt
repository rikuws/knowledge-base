package io.knowledgebase.search

import io.knowledgebase.ai.EmbeddingModel
import io.knowledgebase.model.SearchRequest
import io.knowledgebase.retrieval.EvidenceRecord
import io.knowledgebase.retrieval.RankedEvidence
import io.knowledgebase.retrieval.RetrievalChannel
import io.knowledgebase.retrieval.RetrievalChannelKind
import io.knowledgebase.retrieval.RetrievalChannelResult
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.storage.KnowledgeRepository
import io.knowledgebase.storage.EmbeddingGenerationStatus

class RepositoryLexicalChannel(
    private val repository: KnowledgeRepository,
) : RetrievalChannel {
    override val name: String = "postgres-lexical"
    override val kind: RetrievalChannelKind = RetrievalChannelKind.LEXICAL

    override suspend fun search(
        request: SearchRequest,
        principal: RequestPrincipal,
    ): RetrievalChannelResult {
        val candidates = repository.lexicalEvidence(
            query = request.query,
            filters = request.filters,
            limit = request.candidateLimit,
            principal = principal,
        ).map { scored ->
                RankedEvidence(
                    evidence = EvidenceRecord(
                        scored.evidence.chunk,
                        scored.evidence.document,
                        scored.evidence.source,
                    ),
                    nativeScore = scored.score,
                )
            }
        return RetrievalChannelResult(name, kind, candidates)
    }
}

class RepositorySemanticChannel(
    private val repository: KnowledgeRepository,
    private val embeddingModel: EmbeddingModel,
) : RetrievalChannel {
    override val name: String = "postgres-prose-semantic"
    override val kind: RetrievalChannelKind = RetrievalChannelKind.SEMANTIC

    override suspend fun search(
        request: SearchRequest,
        principal: RequestPrincipal,
    ): RetrievalChannelResult {
        val generation = repository.embeddingGenerationIdentity(embeddingModel.generation)
        if (generation != null) {
            check(
                generation.space == embeddingModel.space &&
                    generation.inputContract == embeddingModel.documentInputContract &&
                    generation.corpus == "prose",
            ) {
                "Configured prose embedding generation is incompatible with repository storage"
            }
            if (generation.status != EmbeddingGenerationStatus.ACTIVE) {
                return RetrievalChannelResult(
                    channel = name,
                    kind = kind,
                    candidates = emptyList(),
                    warning = "Prose semantic retrieval is rebuilding its embedding generation",
                )
            }
        }
        val queryEmbedding = embeddingModel.embedQuery(request.query)
        check(
            queryEmbedding.model == embeddingModel.name &&
                queryEmbedding.generation == embeddingModel.generation &&
                queryEmbedding.revision == embeddingModel.revision &&
                queryEmbedding.dimensions == embeddingModel.dimensions,
        ) {
            "Embedding provider returned a query vector from an incompatible embedding space"
        }
        val candidates = repository.semanticEvidence(
            queryEmbedding = queryEmbedding.values,
            filters = request.filters,
            limit = request.candidateLimit,
            principal = principal,
            generation = embeddingModel.generation,
        ).map { scored ->
                RankedEvidence(
                    evidence = EvidenceRecord(
                        scored.evidence.chunk,
                        scored.evidence.document,
                        scored.evidence.source,
                    ),
                    nativeScore = scored.score,
                )
            }
        return RetrievalChannelResult(name, kind, candidates)
    }
}

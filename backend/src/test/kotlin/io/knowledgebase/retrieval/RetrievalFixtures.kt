package io.knowledgebase.retrieval

import io.knowledgebase.model.Authority
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.ScoreBreakdown
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.AccessPolicy
import java.time.Instant

internal fun evidence(
    id: String,
    content: String = "Evidence about $id",
    sourceId: String = "source-$id",
    documentId: String = "document-$id",
    ordinal: Int = 0,
    policy: AccessPolicy = AccessPolicy.public(),
    authority: Authority = Authority.OFFICIAL,
    modifiedAt: Instant = Instant.parse("2026-07-01T00:00:00Z"),
): EvidenceRecord {
    val document = KnowledgeDocument(
        id = documentId,
        sourceId = sourceId,
        externalId = "$documentId.md",
        projectIds = setOf("platform"),
        title = "Document $id",
        content = content,
        kind = DocumentKind.MARKDOWN,
        url = "https://example.test/$documentId",
        authority = authority,
        accessPolicy = policy,
        sourceModifiedAt = modifiedAt,
        indexedAt = Instant.parse("2026-07-18T00:00:00Z"),
        contentHash = "sha256:$id",
    )
    val chunk = KnowledgeChunk(
        id = "chunk-$id",
        documentId = documentId,
        sourceId = sourceId,
        projectIds = setOf("platform"),
        ordinal = ordinal,
        content = content,
        contextualText = "Document: Document $id\n\n$content",
        charStart = 0,
        charEnd = content.length,
        lineStart = 1,
        lineEnd = 1,
        tokenCount = content.split(Regex("\\s+")).size,
        authority = authority,
        accessPolicy = policy,
        sourceModifiedAt = modifiedAt,
        indexedAt = Instant.parse("2026-07-18T00:00:00Z"),
    )
    val source = KnowledgeSource(
        id = sourceId,
        name = "Source $sourceId",
        type = SourceType.REPOSITORY,
        accessPolicy = policy,
        createdAt = Instant.parse("2026-01-01T00:00:00Z"),
        updatedAt = Instant.parse("2026-07-01T00:00:00Z"),
    )
    return EvidenceRecord(chunk, document, source)
}

internal fun scored(record: EvidenceRecord, score: Double): ScoredEvidence = ScoredEvidence(
    record,
    ScoreBreakdown(
        lexical = score,
        semantic = score,
        reciprocalRankFusion = score,
        recency = score,
        authority = score,
        reranker = score,
        final = score,
    ),
)

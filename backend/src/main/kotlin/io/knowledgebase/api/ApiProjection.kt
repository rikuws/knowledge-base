package io.knowledgebase.api

import io.knowledgebase.model.Authority
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SourceStatus
import java.time.Duration
import java.time.Instant

internal fun KnowledgeDocument.toView(now: Instant = Instant.now()): DocumentView {
    val updated = sourceModifiedAt ?: indexedAt
    val freshness = freshness(updated, now)
    return DocumentView(
        id = id,
        title = title,
        kind = kind.name.lowercase().replace('_', '-'),
        summary = metadata["summary"]?.takeIf(String::isNotBlank) ?: summarize(content),
        bodyMarkdown = content,
        authority = authority.toView(),
        freshness = freshness,
        sourceId = sourceId,
        sourceLocator = url,
        owner = metadata["ownerName"]?.let { OwnerView(metadata["ownerId"], it) },
        tags = metadata["tags"]?.split(',', ';')?.map(String::trim)?.filter(String::isNotBlank).orEmpty(),
        relatedIds = metadata["relatedIds"]?.split(',')?.map(String::trim)?.filter(String::isNotBlank).orEmpty(),
        updatedAt = updated.toString(),
    )
}

internal fun KnowledgeSource.toView(documentCount: Int): SourceView {
    val health = when (status) {
        SourceStatus.ACTIVE -> "healthy"
        SourceStatus.SYNCING -> "syncing"
        SourceStatus.PAUSED -> "paused"
        SourceStatus.DEGRADED -> "degraded"
        SourceStatus.DISCONNECTED -> "disconnected"
    }
    return SourceView(
        id = id,
        name = name,
        kind = type.name.lowercase().replace('_', '-'),
        description = description ?: "Connected ${type.name.lowercase().replace('_', ' ')} source.",
        status = health,
        health = health,
        permission = if (accessPolicy.entries.any { it.principalId == "*" }) {
            "Readable by everyone"
        } else {
            "Source permissions enforced"
        },
        documentCount = documentCount,
        lastSyncAt = lastSyncedAt?.toString(),
        lastError = metadata["lastError"],
        lastErrorStage = metadata["lastErrorStage"]?.takeIf(SAFE_SYNC_CLASSIFICATION::matches),
        lastErrorCode = metadata["lastErrorCode"]?.takeIf(SAFE_SYNC_CLASSIFICATION::matches),
        authority = authority.toView(),
    )
}

internal fun KnowledgeProject.toView(
    documents: List<DocumentView>,
    readableSourceIds: Set<String>,
): ProjectView = ProjectView(
    id = id,
    name = name,
    summary = description ?: "A scoped collection of knowledge sources.",
    ownerName = tags.firstOrNull { it.startsWith("owner:") }?.substringAfter("owner:"),
    targetDate = tags.firstOrNull { it.startsWith("target:") }?.substringAfter("target:"),
    documentIds = documents.map(DocumentView::id),
    sourceIds = sourceIds.intersect(readableSourceIds).sorted(),
    documents = documents,
)

internal fun Authority.toView(): String = when (this) {
    Authority.AUTHORITATIVE, Authority.OFFICIAL -> "authoritative"
    Authority.COMMUNITY -> "observed"
    Authority.UNVERIFIED -> "needs-review"
}

private val SAFE_SYNC_CLASSIFICATION = Regex("[A-Za-z_][A-Za-z0-9_.]{0,127}")

internal fun freshness(updatedAt: Instant, now: Instant = Instant.now()): FreshnessView {
    val reviewAfter = updatedAt.plus(Duration.ofDays(180))
    val current = reviewAfter.isAfter(now)
    return FreshnessView(
        status = if (current) "current" else "stale",
        label = if (current) "Current" else "Review due",
        checkedAt = updatedAt.toString(),
        reviewAfter = reviewAfter.toString(),
        updatedAt = updatedAt.toString(),
    )
}

private fun summarize(markdown: String, maximum: Int = 240): String {
    val plain = markdown
        .lineSequence()
        .map(String::trim)
        .filter { it.isNotBlank() && !it.startsWith('#') && !it.startsWith("```") }
        .joinToString(" ")
        .replace(Regex("[`*_>|]"), "")
        .replace(Regex("\\s+"), " ")
        .trim()
    if (plain.isBlank()) return "No summary has been recorded."
    return if (plain.length <= maximum) plain else plain.take(maximum - 1).trimEnd() + "…"
}

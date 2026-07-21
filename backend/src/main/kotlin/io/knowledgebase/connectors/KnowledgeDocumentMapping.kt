package io.knowledgebase.connectors

import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeSource
import java.time.Clock
import java.time.Instant

/** The single boundary from connector DTOs into the core storage model. */
fun NormalizedDocument.toKnowledgeDocument(
    source: KnowledgeSource,
    clock: Clock = Clock.systemUTC(),
): KnowledgeDocument {
    require(sourceId == source.id) { "Normalized document source does not match the configured source" }
    val effectiveProjectIds = if (projectIds.isEmpty()) source.projectIds else projectIds
    require(source.projectIds.containsAll(effectiveProjectIds)) {
        "A normalized document cannot widen its source project scope"
    }
    val enrichedMetadata = buildMap {
        putAll(metadata)
        parentId?.let { put("parentId", it) }
        if (authorIds.isNotEmpty()) put("authorIds", authorIds.sorted().joinToString(","))
    }
    return KnowledgeDocument(
        id = id,
        sourceId = sourceId,
        externalId = externalId,
        projectIds = effectiveProjectIds,
        title = title,
        content = content,
        semanticContent = semanticContent,
        kind = kind.toCoreKind(),
        mimeType = mimeType,
        language = language,
        url = uri,
        metadata = enrichedMetadata,
        authority = source.authority,
        accessPolicy = source.accessPolicy,
        sourceCreatedAt = sourceCreatedAt?.let(::parseConnectorInstant),
        sourceModifiedAt = sourceModifiedAt?.let(::parseConnectorInstant),
        indexedAt = clock.instant(),
        contentHash = contentHash.ifBlank { ConnectorDigests.sha256(content) },
        version = version,
    )
}

private fun NormalizedDocumentKind.toCoreKind(): DocumentKind =
    when (this) {
        NormalizedDocumentKind.MARKDOWN -> DocumentKind.MARKDOWN
        NormalizedDocumentKind.CODE -> DocumentKind.CODE
        NormalizedDocumentKind.CHAT_THREAD -> DocumentKind.CONVERSATION
        NormalizedDocumentKind.WIKI_PAGE -> DocumentKind.PAGE
        NormalizedDocumentKind.ISSUE -> DocumentKind.ISSUE
        NormalizedDocumentKind.OTHER -> DocumentKind.OTHER
    }

private fun parseConnectorInstant(value: String): Instant =
    try {
        Instant.parse(value)
    } catch (failure: Exception) {
        throw ConnectorException("Connector timestamp must use ISO-8601 UTC format", failure)
    }

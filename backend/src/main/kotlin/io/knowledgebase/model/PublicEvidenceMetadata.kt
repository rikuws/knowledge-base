package io.knowledgebase.model

/**
 * Evidence metadata can contain connector bookkeeping and arbitrary upstream
 * extension fields. Only this bounded, product-facing subset may cross HTTP or
 * MCP response boundaries.
 */
fun Map<String, String>.publicEvidenceMetadata(): Map<String, String> = entries
    .asSequence()
    .filter { (key) -> key in PUBLIC_EVIDENCE_METADATA_KEYS }
    .sortedBy(Map.Entry<String, String>::key)
    .take(MAX_PUBLIC_METADATA_FIELDS)
    .associate { (key, value) -> key to value.take(MAX_PUBLIC_METADATA_VALUE_LENGTH) }

private val PUBLIC_EVIDENCE_METADATA_KEYS = setOf(
    "authorIds",
    "channelId",
    "channelName",
    "contentFormat",
    "contentId",
    "contentType",
    "documentKind",
    "filename",
    "labels",
    "language",
    "messageCount",
    "ownerId",
    "ownerName",
    "parentId",
    "relatedIds",
    "relativePath",
    "retrievalChannel",
    "rootAuthorId",
    "siteId",
    "spaceKey",
    "summary",
    "tags",
    "threadTimestamp",
    "versionAuthorId",
    "versionCreatedAt",
    "versionMinorEdit",
    "versionNumber",
    "workspaceId",
)

private const val MAX_PUBLIC_METADATA_FIELDS = 40
private const val MAX_PUBLIC_METADATA_VALUE_LENGTH = 1_024

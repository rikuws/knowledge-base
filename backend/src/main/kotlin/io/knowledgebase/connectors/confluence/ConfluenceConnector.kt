package io.knowledgebase.connectors.confluence

import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.DocumentTombstone
import io.knowledgebase.connectors.NormalizedDocument
import io.knowledgebase.connectors.NormalizedDocumentKind
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.SourceDescriptor
import kotlinx.serialization.Serializable
import java.time.Clock

@Serializable
data class ConfluenceSpace(
    val id: String,
    val key: String,
    val name: String,
    val description: String? = null,
    val webUrl: String? = null,
    val archived: Boolean = false,
)

@Serializable
data class ConfluenceVersion(
    val number: Long,
    val createdAt: String,
    val authorId: String? = null,
    val message: String? = null,
    val minorEdit: Boolean = false,
)

@Serializable
data class ConfluenceContent(
    val id: String,
    val spaceKey: String,
    val title: String,
    /** Body in the representation named by [contentFormat]. */
    val content: String,
    val contentFormat: String = "plain",
    val type: String = "page",
    val webUrl: String? = null,
    val createdAt: String? = null,
    val version: ConfluenceVersion,
    val labels: Set<String> = emptySet(),
    val deleted: Boolean = false,
    val metadata: Map<String, String> = emptyMap(),
    /** Ancestors are used only to enforce inherited read restrictions. */
    val ancestorIds: List<String> = emptyList(),
)

data class ConfluencePage<T>(
    val items: List<T>,
    val nextPageCursor: String? = null,
)

internal const val CONFLUENCE_SEARCH_PAGE_SIZE_LIMIT = 50

/** Authentication and Atlassian client details are intentionally transport-owned. */
interface ConfluenceTransport {
    suspend fun listSpaces(
        pageCursor: String?,
        limit: Int,
    ): ConfluencePage<ConfluenceSpace>

    suspend fun searchContent(
        cql: String,
        pageCursor: String?,
        limit: Int,
    ): ConfluencePage<ConfluenceContent>

    suspend fun hasReadRestrictions(contentId: String): Boolean
}

data class ConfluenceConnectorConfig(
    val siteId: String,
    val siteName: String,
    val projectIds: Set<String> = emptySet(),
    val spaceKeys: Set<String> = emptySet(),
    val baseUrl: String? = null,
    /** Optional reviewed CQL clause added to the mandatory space boundary. */
    val additionalCql: String? = null,
    val pageSize: Int = 100,
    val maximumPages: Int = 1_000,
) {
    init {
        require(siteId.isNotBlank()) { "Confluence site id must not be blank" }
        require(siteName.isNotBlank()) { "Confluence site name must not be blank" }
        require(pageSize in 1..250) { "Confluence page size must be between 1 and 250" }
        require(maximumPages in 1..10_000) { "Confluence maximum pages must be between 1 and 10000" }
        require(spaceKeys.all { it.isNotBlank() }) { "Confluence space keys must not be blank" }
    }
}

class ConfluenceConnector(
    private val config: ConfluenceConnectorConfig,
    private val transport: ConfluenceTransport,
    private val clock: Clock = Clock.systemUTC(),
) : SourceConnector {
    override val connectorType: String = "confluence"

    override suspend fun discoverSources(): List<SourceDescriptor> =
        allSpaces()
            .filterNot(ConfluenceSpace::archived)
            .filter { config.spaceKeys.isEmpty() || it.key in config.spaceKeys }
            .distinctBy(ConfluenceSpace::key)
            .sortedBy { it.key }
            .map(::sourceFor)

    override suspend fun ingest(
        source: SourceDescriptor,
        checkpoint: ConnectorCheckpoint,
    ): ConnectorBatch {
        require(source.connectorType == connectorType) { "Source ${source.id} is not a Confluence source" }
        val spaceKey = source.metadata["spaceKey"]
            ?: throw IllegalArgumentException("Confluence source ${source.id} has no space key")
        require(source.id == sourceId(spaceKey)) { "Confluence source id does not match its space key" }

        val cql = spaceCql(spaceKey)
        val content = allContent(cql)
        if (content.any { it.spaceKey != spaceKey }) {
            throw ConnectorException("Confluence content search crossed its configured space boundary")
        }
        val latestContent = content
            .groupBy(ConfluenceContent::id)
            .map { (_, versions) ->
                versions.maxWith(compareBy<ConfluenceContent> { it.version.number }.thenBy { it.version.createdAt })
            }
            .filterNot(ConfluenceContent::deleted)
            .sortedBy(ConfluenceContent::id)
        val restrictionIds = latestContent
            .flatMap { page -> page.ancestorIds + page.id }
            .distinct()
        val readRestrictions = mutableMapOf<String, Boolean>()
        restrictionIds.forEach { contentId ->
            readRestrictions[contentId] = transport.hasReadRestrictions(contentId)
        }
        val unrestrictedContent = latestContent.filterNot { page ->
            (page.ancestorIds + page.id).any { readRestrictions.getValue(it) }
        }
        val restrictedPageCount = latestContent.size - unrestrictedContent.size
        val currentContent = unrestrictedContent.filter { page ->
            page.type.equals("page", ignoreCase = true) && !page.content.isBlank()
        }
        val currentDocuments = currentContent.map { normalize(source, it) }
        val currentHashes = currentDocuments.associate { it.id to it.contentHash }
        val currentExternalIds = currentDocuments.associate { it.id to it.externalId }
        val changed = currentDocuments.filter { checkpoint.documentHashes[it.id] != it.contentHash }

        val deletedAt = clock.instant().toString()
        val tombstones = (checkpoint.documentHashes.keys - currentHashes.keys).sorted().map { documentId ->
            DocumentTombstone(
                documentId = documentId,
                sourceId = source.id,
                externalId = checkpoint.documentExternalIds[documentId]
                    ?: throw ConnectorException("Confluence checkpoint is missing a document external id"),
                deletedAt = deletedAt,
                previousContentHash = checkpoint.documentHashes[documentId],
            )
        }
        val cursorMaterial = currentContent.joinToString(separator = "\n") { page ->
            "${page.id}\u0000${page.version.number}\u0000${currentHashes[ConnectorDigests.stableDocumentId(source.id, externalId(page.id))]}"
        }
        return ConnectorBatch(
            source = source,
            documents = changed,
            tombstones = tombstones,
            checkpoint = ConnectorCheckpoint(
                cursor = "confluence-v1:${ConnectorDigests.sha256(cql + "\u0000" + cursorMaterial)}",
                documentHashes = currentHashes,
                documentExternalIds = currentExternalIds,
                delegatedCursors = checkpoint.delegatedCursors,
            ),
            fullSnapshot = true,
            warnings = if (restrictedPageCount == 0) {
                emptyList()
            } else {
                listOf("confluence_restricted_pages_skipped:$restrictedPageCount")
            },
        )
    }

    private suspend fun allSpaces(): List<ConfluenceSpace> {
        val spaces = mutableListOf<ConfluenceSpace>()
        paginate { cursor -> transport.listSpaces(cursor, config.pageSize) }
            .forEach { spaces += it }
        return spaces.distinctBy(ConfluenceSpace::id)
    }

    private suspend fun allContent(cql: String): List<ConfluenceContent> {
        val content = mutableListOf<ConfluenceContent>()
        val searchPageSize = minOf(config.pageSize, CONFLUENCE_SEARCH_PAGE_SIZE_LIMIT)
        paginate { cursor -> transport.searchContent(cql, cursor, searchPageSize) }
            .forEach { content += it }
        return content
    }

    private suspend fun <T> paginate(fetch: suspend (String?) -> ConfluencePage<T>): List<List<T>> {
        val pages = mutableListOf<List<T>>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pageCount = 0
        do {
            require(pageCount++ < config.maximumPages) { "Confluence pagination exceeded the configured limit" }
            cursor?.let { require(seenCursors.add(it)) { "Confluence pagination cursor repeated" } }
            val page = fetch(cursor)
            pages += page.items
            cursor = page.nextPageCursor?.takeIf(String::isNotBlank)
        } while (cursor != null)
        return pages
    }

    private fun normalize(
        source: SourceDescriptor,
        page: ConfluenceContent,
    ): NormalizedDocument {
        val externalId = externalId(page.id)
        val contentHash = ConnectorDigests.sha256(
            page.title + "\u0000" + page.contentFormat + "\u0000" + page.content,
        )
        return NormalizedDocument(
            id = ConnectorDigests.stableDocumentId(source.id, externalId),
            sourceId = source.id,
            externalId = externalId,
            projectIds = source.projectIds,
            title = page.title,
            content = page.content,
            kind = NormalizedDocumentKind.WIKI_PAGE,
            mimeType = mimeType(page.contentFormat),
            uri = page.webUrl ?: config.baseUrl?.trimEnd('/')?.let { "$it/wiki/pages/${page.id}" },
            authorIds = page.version.authorId?.let(::setOf).orEmpty(),
            sourceCreatedAt = page.createdAt,
            sourceModifiedAt = page.version.createdAt,
            version = page.version.number.toString(),
            contentHash = contentHash,
            metadata = buildMap {
                putAll(page.metadata)
                put("siteId", config.siteId)
                put("spaceKey", page.spaceKey)
                put("contentId", page.id)
                put("contentType", page.type)
                put("contentFormat", page.contentFormat)
                put("versionNumber", page.version.number.toString())
                put("versionCreatedAt", page.version.createdAt)
                put("versionMinorEdit", page.version.minorEdit.toString())
                page.version.authorId?.let { put("versionAuthorId", it) }
                page.version.message?.let { put("versionMessage", it) }
                if (page.labels.isNotEmpty()) put("labels", page.labels.sorted().joinToString(","))
            },
        )
    }

    private fun sourceFor(space: ConfluenceSpace): SourceDescriptor =
        SourceDescriptor(
            id = sourceId(space.key),
            connectorType = connectorType,
            displayName = "${config.siteName} / ${space.name}",
            projectIds = config.projectIds,
            location = space.webUrl ?: config.baseUrl?.trimEnd('/')?.let { "$it/wiki/spaces/${space.key}" },
            metadata = buildMap {
                put("siteId", config.siteId)
                put("siteName", config.siteName)
                put("spaceId", space.id)
                put("spaceKey", space.key)
                put("spaceName", space.name)
                space.description?.let { put("description", it) }
            },
        )

    private fun spaceCql(spaceKey: String): String {
        val escaped = spaceKey.replace("\\", "\\\\").replace("\"", "\\\"")
        val boundary = "space = \"$escaped\""
        return config.additionalCql?.trim()?.takeIf(String::isNotEmpty)?.let { "$boundary AND ($it)" } ?: boundary
    }

    private fun sourceId(spaceKey: String): String = "confluence:${config.siteId}:space:$spaceKey"

    private fun externalId(contentId: String): String = "content:$contentId"

    private fun mimeType(format: String): String =
        when (format.lowercase()) {
            "storage", "view", "html" -> "text/html"
            "markdown" -> "text/markdown"
            else -> "text/plain"
        }
}

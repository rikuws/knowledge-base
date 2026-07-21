package io.knowledgebase.connectors

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.security.MessageDigest

/** A logical source that can be synchronized independently. */
@Serializable
data class SourceDescriptor(
    val id: String,
    val connectorType: String,
    val displayName: String,
    val projectIds: Set<String> = emptySet(),
    val location: String? = null,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(id.isNotBlank()) { "Source id must not be blank" }
        require(connectorType.isNotBlank()) { "Connector type must not be blank" }
        require(displayName.isNotBlank()) { "Source display name must not be blank" }
    }
}

@Serializable
enum class NormalizedDocumentKind {
    MARKDOWN,
    CODE,
    CHAT_THREAD,
    WIKI_PAGE,
    ISSUE,
    OTHER,
}

/**
 * Connector-neutral source material. Indexing and storage layers may enrich this
 * with ACL, authority, chunk, and embedding data without connector knowledge.
 */
@Serializable
data class NormalizedDocument(
    val id: String,
    val sourceId: String,
    val externalId: String,
    val projectIds: Set<String> = emptySet(),
    val title: String,
    val content: String,
    /** Derived retrieval text used only while chunking; raw source content remains authoritative. */
    @Transient
    val semanticContent: String? = null,
    val kind: NormalizedDocumentKind,
    val mimeType: String? = null,
    val language: String? = null,
    val uri: String? = null,
    val parentId: String? = null,
    val authorIds: Set<String> = emptySet(),
    val sourceCreatedAt: String? = null,
    val sourceModifiedAt: String? = null,
    val version: String? = null,
    val contentHash: String,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(id.isNotBlank()) { "Document id must not be blank" }
        require(sourceId.isNotBlank()) { "Document source id must not be blank" }
        require(externalId.isNotBlank()) { "Document external id must not be blank" }
        require(title.isNotBlank()) { "Document title must not be blank" }
        require(contentHash.matches(Regex("[a-f0-9]{64}"))) { "Document content hash must be SHA-256 hex" }
    }
}

@Serializable
data class DocumentTombstone(
    val documentId: String,
    val sourceId: String,
    val externalId: String,
    val deletedAt: String,
    val previousContentHash: String? = null,
)

@Serializable
data class ConnectorCheckpoint(
    /** Opaque connector-owned cursor. */
    val cursor: String? = null,
    /** Full known state when the connector can provide snapshot semantics. */
    val documentHashes: Map<String, String> = emptyMap(),
    /** Stable external ids retained so deletions remain explainable. */
    val documentExternalIds: Map<String, String> = emptyMap(),
    /** Cursors owned by delegated indexers such as CocoIndex. */
    val delegatedCursors: Map<String, String> = emptyMap(),
)

@Serializable
data class DelegatedIndexReceipt(
    val indexer: String,
    val cursor: String,
    val targetRevision: String? = null,
    val targetTable: String? = null,
    val documentTargetTable: String? = null,
    val contentFingerprint: String,
    val discoveredDocumentCount: Int,
    val indexedDocumentCount: Int,
    val indexedChunkCount: Int,
    val tombstoneCount: Int,
    val durationMillis: Long,
    val warnings: List<String> = emptyList(),
    val embeddingModel: String? = null,
    val embeddingRevision: String? = null,
    val embeddingGeneration: String? = null,
    val embeddingRole: String? = null,
    val embeddingDimensions: Int? = null,
    val embeddingInputContract: String? = null,
) {
    init {
        require(indexer.isNotBlank() && cursor.isNotBlank() && contentFingerprint.isNotBlank()) {
            "Delegated index receipts require a stable identity and fingerprint"
        }
        require(
            listOf(
                discoveredDocumentCount,
                indexedDocumentCount,
                indexedChunkCount,
                tombstoneCount,
            ).all { it >= 0 } && durationMillis >= 0,
        ) { "Delegated index receipt counts must not be negative" }
        if (indexer == "cocoindex") {
            require(targetTable?.matches(Regex("coco_code_[a-f0-9]{16}")) == true) {
                "CocoIndex receipts require a deterministic code target table"
            }
            require(documentTargetTable?.matches(Regex("coco_document_[a-f0-9]{16}")) == true) {
                "CocoIndex receipts require a deterministic document target table"
            }
            require(embeddingModel?.matches(Regex("[A-Za-z0-9][A-Za-z0-9._/-]{0,255}")) == true) {
                "CocoIndex receipts require a bounded embedding model"
            }
            require(embeddingRevision?.matches(Regex("[a-f0-9]{40}")) == true) {
                "CocoIndex receipts require a pinned embedding revision"
            }
            require(
                embeddingGeneration?.let { generation ->
                    generation.length <= 512 && embeddingRevision in generation
                } == true,
            ) {
                "CocoIndex receipts require an immutable embedding generation"
            }
            require(embeddingRole == "document" && embeddingDimensions == 384) {
                "CocoIndex receipts require the 384-dimensional document embedding role"
            }
            require(
                embeddingInputContract?.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) == true,
            ) {
                "CocoIndex receipts require a bounded embedding input contract"
            }
        }
    }
}

@Serializable
data class ConnectorBatch(
    val source: SourceDescriptor,
    /** Only new or changed documents. */
    val documents: List<NormalizedDocument>,
    /** Explicit deletions relative to the supplied checkpoint. */
    val tombstones: List<DocumentTombstone>,
    /** The complete checkpoint to persist only after the batch is committed. */
    val checkpoint: ConnectorCheckpoint,
    val fullSnapshot: Boolean,
    val delegatedIndexReceipts: List<DelegatedIndexReceipt> = emptyList(),
    val warnings: List<String> = emptyList(),
)

internal object ConnectorDigests {
    fun sha256(value: String): String = sha256(value.toByteArray(Charsets.UTF_8))

    fun sha256(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value)
            .joinToString(separator = "") { byte -> "%02x".format(byte) }

    fun stableDocumentId(sourceId: String, externalId: String): String =
        "doc_${sha256("$sourceId\u0000$externalId").take(32)}"
}

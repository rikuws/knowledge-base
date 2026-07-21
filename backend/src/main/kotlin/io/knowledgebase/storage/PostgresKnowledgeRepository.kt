package io.knowledgebase.storage

import io.knowledgebase.ai.EmbeddingSpace
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.connectors.DelegatedIndexReceipt
import io.knowledgebase.model.Authority
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY
import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SOURCE_RANGE_DERIVED
import io.knowledgebase.model.SOURCE_RANGE_METADATA_KEY
import io.knowledgebase.model.SearchFilters
import io.knowledgebase.model.SourceStatus
import io.knowledgebase.model.SourceType
import io.knowledgebase.model.isSemanticIndexable
import io.knowledgebase.model.validateEvidenceProjectionAnchors
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.AclEffect
import io.knowledgebase.security.AclEntry
import io.knowledgebase.security.DefaultAccessControl
import io.knowledgebase.security.Permission
import io.knowledgebase.security.PrincipalKind
import io.knowledgebase.security.RequestPrincipal
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import javax.sql.DataSource
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.postgresql.util.PGobject

class PostgresKnowledgeRepository(
    private val database: Database,
    private val accessControl: DefaultAccessControl = DefaultAccessControl(),
    private val json: Json = Json { ignoreUnknownKeys = true },
) : KnowledgeRepository {
    private val dataSource: DataSource = database.dataSource

    override suspend fun initialize() = database.migrate()

    override suspend fun listProjects(principal: RequestPrincipal): List<KnowledgeProject> =
        dataSource.withConnection { connection ->
            connection.prepareStatement("SELECT * FROM projects ORDER BY lower(name)").use { statement ->
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            val project = connection.project(rows)
                            if (accessControl.isAllowed(principal, project.accessPolicy, Permission.READ)) {
                                add(project)
                            }
                        }
                    }
                }
            }
        }

    override suspend fun getProject(id: String, principal: RequestPrincipal): KnowledgeProject? =
        dataSource.withConnection { connection ->
            connection.prepareStatement("SELECT * FROM projects WHERE id = ?").use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { rows ->
                    if (!rows.next()) return@withConnection null
                    connection.project(rows).takeIf {
                        accessControl.isAllowed(principal, it.accessPolicy, Permission.READ)
                    }
                }
            }
        }

    override suspend fun listSources(principal: RequestPrincipal): List<KnowledgeSource> =
        dataSource.withConnection { connection ->
            connection.prepareStatement("SELECT * FROM sources ORDER BY lower(name)").use { statement ->
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            val source = connection.source(rows)
                            if (accessControl.isAllowed(principal, source.accessPolicy, Permission.READ)) {
                                add(source)
                            }
                        }
                    }
                }
            }
        }

    override suspend fun getSource(id: String, principal: RequestPrincipal): KnowledgeSource? =
        dataSource.withConnection { connection ->
            connection.prepareStatement("SELECT * FROM sources WHERE id = ?").use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { rows ->
                    if (!rows.next()) return@withConnection null
                    connection.source(rows).takeIf {
                        accessControl.isAllowed(principal, it.accessPolicy, Permission.READ)
                    }
                }
            }
        }

    override suspend fun listDocuments(
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): List<KnowledgeDocument> = dataSource.withConnection { connection ->
        if (!connection.canReadDocumentQueryScope(query, principal)) return@withConnection emptyList()
        val queryText = query.normalizedText()
        val selectedIds = if (queryText == null) {
            connection.pageDocumentIds(query, principal)
        } else {
            connection.pageMatchingDocumentIds(query, queryText, principal)
        }
        connection.hydrateAndRecheckDocuments(selectedIds, query, principal)
    }

    override suspend fun countDocuments(
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): Int = dataSource.withConnection { connection ->
        if (!connection.canReadDocumentQueryScope(query, principal)) return@withConnection 0
        val queryText = query.normalizedText()
        if (queryText == null) {
            connection.prepareStatement(COUNT_DOCUMENTS_SQL).use { statement ->
                statement.bindDocumentQuery(connection, query, principal)
                statement.executeQuery().use { rows ->
                    check(rows.next()) { "Document count query returned no row" }
                    rows.getInt("document_count")
                }
            }
        } else {
            connection.countMatchingDocuments(query, queryText, principal)
        }
    }

    override suspend fun documentCountsBySource(principal: RequestPrincipal): Map<String, Int> =
        dataSource.withConnection { connection ->
            connection.prepareStatement(DOCUMENT_COUNTS_BY_SOURCE_SQL).use { statement ->
                statement.bindRetrievalContext(connection, SearchFilters(), principal)
                statement.executeQuery().use { rows ->
                    buildMap {
                        while (rows.next()) {
                            put(rows.getString("source_id"), rows.getInt("document_count"))
                        }
                    }
                }
            }
        }

    override suspend fun getDocument(id: String, principal: RequestPrincipal): KnowledgeDocument? =
        dataSource.withConnection { connection ->
            connection.prepareStatement("SELECT * FROM documents WHERE id = ? AND deleted_at IS NULL").use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { rows ->
                    if (!rows.next()) return@withConnection null
                    val document = connection.document(rows)
                    val source = connection.sourceById(document.sourceId) ?: return@withConnection null
                    document.takeIf { connection.isReadable(source, it, principal) }
                }
            }
        }

    override suspend fun lexicalEvidence(
        query: String,
        filters: SearchFilters,
        limit: Int,
        principal: RequestPrincipal,
    ): List<ScoredEvidenceRecord> {
        require(query.isNotBlank()) { "Lexical query must not be blank" }
        require(limit in 1..MAX_RETRIEVAL_CANDIDATES) { "Retrieval limit is out of range" }
        return dataSource.withConnection { connection ->
            val scoredIds = connection.prepareStatement(LEXICAL_EVIDENCE_SQL).use { statement ->
                var index = statement.bindRetrievalContext(connection, filters, principal)
                statement.setString(index++, query)
                statement.setString(index++, query)
                statement.setString(index++, query)
                statement.setString(index++, query)
                statement.setInt(index, limit)
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(rows.getString("chunk_id") to rows.getDouble("native_score"))
                        }
                    }
                }
            }
            connection.scoredEvidence(scoredIds, filters, principal)
        }
    }

    override suspend fun semanticEvidence(
        queryEmbedding: List<Float>,
        filters: SearchFilters,
        limit: Int,
        principal: RequestPrincipal,
        generation: String?,
    ): List<ScoredEvidenceRecord> {
        require(limit in 1..MAX_RETRIEVAL_CANDIDATES) { "Retrieval limit is out of range" }
        return dataSource.withConnection { connection ->
            val generationId = generation ?: LEGACY_PROSE_GENERATION
            val definition = connection.embeddingGenerationDefinition(generationId)
                ?: throw IllegalStateException("Configured prose embedding generation is not registered")
            require(definition.corpus == "prose") {
                "Configured embedding generation is not a prose vector space"
            }
            require(
                queryEmbedding.size == definition.dimensions && queryEmbedding.all(Float::isFinite),
            ) {
                "Prose query embedding dimensions do not match the configured generation"
            }
            if (definition.status != EmbeddingGenerationStatus.ACTIVE || queryEmbedding.all { it == 0.0f }) {
                return@withConnection emptyList()
            }
            val vector = queryEmbedding.joinToString(prefix = "[", postfix = "]")
            val sql = when (definition.storageProjection) {
                "chunks.embedding" -> LEGACY_SEMANTIC_EVIDENCE_SQL
                "prose_chunk_embeddings" -> GENERATION_SEMANTIC_EVIDENCE_SQL
                else -> throw IllegalStateException("Unsupported prose embedding storage projection")
            }
            connection.transaction {
                createStatement().use { statement ->
                    // pgvector applies filters while walking the HNSW graph. Iterative
                    // strict-order scans avoid under-filling ACL-filtered candidate sets.
                    statement.execute("SET LOCAL hnsw.iterative_scan = strict_order")
                }
                val scoredIds = prepareStatement(sql).use { statement ->
                    var index = statement.bindRetrievalContext(this, filters, principal)
                    statement.setString(index++, generationId)
                    statement.setString(index++, vector)
                    statement.setInt(index, limit)
                    statement.executeQuery().use { rows ->
                        buildList {
                            while (rows.next()) {
                                add(rows.getString("chunk_id") to rows.getDouble("native_score"))
                            }
                        }
                    }
                }
                scoredEvidence(scoredIds, filters, principal)
            }
        }
    }

    override suspend fun embeddingGeneration(id: String): EmbeddingGenerationState? {
        require(id.isNotBlank()) { "Embedding generation id must not be blank" }
        return dataSource.withConnection { connection -> connection.embeddingGenerationState(id) }
    }

    override suspend fun embeddingGenerationIdentity(id: String): EmbeddingGenerationIdentity? {
        require(id.isNotBlank()) { "Embedding generation id must not be blank" }
        return dataSource.withConnection { connection ->
            connection.embeddingGenerationDefinition(id)?.identity
        }
    }

    override suspend fun proseEmbeddingBackfillBatch(
        generation: String,
        limit: Int,
    ): List<ProseEmbeddingBackfillInput> {
        require(limit in 1..MAX_EMBEDDING_BACKFILL_BATCH) {
            "Embedding backfill limit is out of range"
        }
        return dataSource.withConnection { connection ->
            val definition = connection.requireWritableProseGeneration(generation)
            require(definition.storageProjection == "prose_chunk_embeddings") {
                "Only generation-scoped prose embeddings can be backfilled"
            }
            connection.prepareStatement(PROSE_EMBEDDING_BACKFILL_SQL).use { statement ->
                statement.setString(1, generation)
                statement.setInt(2, limit)
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(
                                ProseEmbeddingBackfillInput(
                                    chunkId = rows.getString("chunk_id"),
                                    contextualText = rows.getString("contextual_content"),
                                    inputHash = rows.getString("input_hash"),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    override suspend fun upsertProseEmbeddingGeneration(
        generation: String,
        writes: List<ProseEmbeddingWrite>,
    ): Int {
        if (writes.isEmpty()) return 0
        require(writes.size <= MAX_EMBEDDING_BACKFILL_BATCH) {
            "Too many prose embeddings in one backfill write"
        }
        require(writes.map(ProseEmbeddingWrite::chunkId).distinct().size == writes.size) {
            "A prose embedding batch may not contain duplicate chunks"
        }
        return dataSource.withConnection { connection ->
            connection.transaction {
                val definition = requireWritableProseGeneration(generation)
                require(definition.storageProjection == "prose_chunk_embeddings") {
                    "Only generation-scoped prose embeddings can be backfilled"
                }
                require(writes.all { it.embedding.size == definition.dimensions }) {
                    "Prose embedding width does not match its generation"
                }
                prepareStatement(UPSERT_PROSE_GENERATION_EMBEDDING_SQL).use { statement ->
                    writes.sumOf { write ->
                        statement.setString(1, generation)
                        statement.setString(2, write.inputHash)
                        statement.setString(3, write.embedding.toPgVector())
                        statement.setString(4, write.chunkId)
                        statement.setString(5, write.inputHash)
                        statement.executeUpdate()
                    }
                }
            }
        }
    }

    override suspend fun tryActivateEmbeddingGeneration(id: String): Boolean {
        require(id.isNotBlank()) { "Embedding generation id must not be blank" }
        return dataSource.withConnection { connection ->
            connection.prepareStatement("SELECT try_activate_embedding_generation(?)").use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { rows ->
                    check(rows.next()) { "Embedding activation returned no result" }
                    rows.getBoolean(1)
                }
            }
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
        return dataSource.withConnection { connection ->
            connection.hydrateEvidence(chunkIds.distinct(), filters, principal)
        }
    }

    override suspend fun neighbors(
        documentId: String,
        ordinal: Int,
        radius: Int,
        principal: RequestPrincipal,
    ): List<EvidenceRecord> {
        require(radius in 0..5) { "Neighbor radius must be between zero and five" }
        require(ordinal >= 0) { "Neighbor ordinal must be non-negative" }
        val firstOrdinal = (ordinal - radius).coerceAtLeast(0)
        val count = radius * 2 + 1
        return dataSource.withConnection { connection ->
            val proseIds = connection.prepareStatement(PROSE_NEIGHBOR_IDS_SQL).use { statement ->
                var index = statement.bindRetrievalContext(
                    connection,
                    SearchFilters(documentIds = setOf(documentId)),
                    principal,
                )
                statement.setString(index++, documentId)
                statement.setInt(index++, firstOrdinal)
                statement.setInt(index, ordinal + radius)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
            val codeIds = connection.prepareStatement(CODE_NEIGHBOR_IDS_SQL).use { statement ->
                var index = statement.bindRetrievalContext(
                    connection,
                    SearchFilters(documentIds = setOf(documentId)),
                    principal,
                )
                statement.setString(index++, documentId)
                statement.setInt(index++, firstOrdinal)
                statement.setInt(index, count)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
            connection.hydrateEvidence(
                chunkIds = proseIds + codeIds,
                filters = SearchFilters(documentIds = setOf(documentId)),
                principal = principal,
            ).sortedBy { it.chunk.ordinal }
        }
    }

    override suspend fun upsertProject(project: KnowledgeProject) {
        dataSource.withConnection { connection ->
            connection.transaction {
                prepareStatement(
                    """
                    INSERT INTO projects (id, slug, name, description, metadata, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?::jsonb, ?, ?)
                    ON CONFLICT (id) DO UPDATE SET
                        slug = EXCLUDED.slug, name = EXCLUDED.name,
                        description = EXCLUDED.description, metadata = EXCLUDED.metadata,
                        updated_at = GREATEST(
                            EXCLUDED.updated_at,
                            projects.created_at,
                            projects.updated_at
                        )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, project.id)
                    statement.setString(2, project.slug)
                    statement.setString(3, project.name)
                    statement.setString(4, project.description ?: "")
                    statement.setString(5, json.encodeToString(project.tags.associateWith { "true" }))
                    statement.setTimestamp(6, Timestamp.from(project.createdAt))
                    statement.setTimestamp(7, Timestamp.from(project.updatedAt))
                    statement.executeUpdate()
                }
                replacePolicy("project_acl", "project_id", project.id, project.accessPolicy)
            }
        }
    }

    override suspend fun upsertSource(source: KnowledgeSource) {
        dataSource.withConnection { connection ->
            connection.transaction { upsertSourceRecord(source) }
        }
    }

    override suspend fun upsertDocuments(
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
        proseEmbeddingGeneration: String?,
    ) {
        validateDocumentBatch(documents, chunks)
        dataSource.withConnection { connection ->
            connection.transaction {
                upsertDocumentRecords(documents, chunks, proseEmbeddingGeneration)
            }
        }
    }

    override suspend fun tombstoneDocuments(sourceId: String, documentIds: Set<String>) {
        if (documentIds.isEmpty()) return
        dataSource.withConnection { connection ->
            connection.transaction {
                tombstoneDocumentRecords(sourceId, documentIds)
            }
        }
    }

    override suspend fun commitIngestion(
        source: KnowledgeSource,
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
        tombstonedDocumentIds: Set<String>,
        delegatedIndexReceipts: List<DelegatedIndexReceipt>,
        proseEmbeddingGeneration: String?,
    ) {
        validateDocumentBatch(documents, chunks)
        require(documents.all { it.sourceId == source.id }) {
            "An ingestion batch may only publish documents owned by its source"
        }
        require(chunks.all { it.sourceId == source.id }) {
            "An ingestion batch may only publish chunks owned by its source"
        }
        dataSource.withConnection { connection ->
            connection.transaction {
                upsertSourceRecord(source)
                upsertDocumentRecords(documents, chunks, proseEmbeddingGeneration)
                tombstoneDocumentRecords(source.id, tombstonedDocumentIds)
                promoteDelegatedIndexes(source, delegatedIndexReceipts)
            }
        }
    }

    private fun Connection.upsertSourceRecord(source: KnowledgeSource) {
        val config = buildJsonObject {
            source.baseUrl?.let { put("baseUrl", it) }
            put("metadata", json.encodeToString(source.metadata))
        }.toString()
        prepareStatement(
            """
            INSERT INTO sources (
                id, kind, name, description, authority, status, config,
                last_sync_at, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE SET
                kind = EXCLUDED.kind, name = EXCLUDED.name,
                description = EXCLUDED.description, authority = EXCLUDED.authority,
                status = EXCLUDED.status, config = EXCLUDED.config,
                last_sync_at = EXCLUDED.last_sync_at,
                updated_at = GREATEST(
                    EXCLUDED.updated_at,
                    sources.created_at,
                    sources.updated_at
                )
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, source.id)
            statement.setString(2, source.type.toDatabase())
            statement.setString(3, source.name)
            statement.setString(4, source.description ?: "")
            statement.setString(5, source.authority.toDatabase())
            statement.setString(6, source.status.toDatabase())
            statement.setString(7, config)
            statement.setInstantOrNull(8, source.lastSyncedAt)
            statement.setTimestamp(9, Timestamp.from(source.createdAt))
            statement.setTimestamp(10, Timestamp.from(source.updatedAt))
            statement.executeUpdate()
        }
        replacePolicy("source_acl", "source_id", source.id, source.accessPolicy)
        prepareStatement("DELETE FROM project_sources WHERE source_id = ?").use { statement ->
            statement.setString(1, source.id)
            statement.executeUpdate()
        }
        source.projectIds.forEach { projectId ->
            prepareStatement(
                "INSERT INTO project_sources (project_id, source_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
            ).use { statement ->
                statement.setString(1, projectId)
                statement.setString(2, source.id)
                statement.executeUpdate()
            }
        }
        // A document may narrow its source's project scope, but it may never
        // remain attached to a project that no longer contains the source.
        prepareStatement(
            """
            DELETE FROM document_projects AS mapping
            USING documents AS document
            WHERE mapping.document_id = document.id
              AND document.source_id = ?
              AND NOT (mapping.project_id = ANY (?::text[]))
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, source.id)
            statement.setArray(2, createArrayOf("text", source.projectIds.toTypedArray()))
            statement.executeUpdate()
        }
    }

    private fun Connection.upsertDocumentRecords(
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
        proseEmbeddingGeneration: String?,
    ) {
        documents.forEach { document ->
            val sourceProjectIds = prepareStatement(
                "SELECT project_id FROM project_sources WHERE source_id = ?",
            ).use { statement ->
                statement.setString(1, document.sourceId)
                statement.executeQuery().use { rows ->
                    buildSet { while (rows.next()) add(rows.getString(1)) }
                }
            }
            require(sourceProjectIds.containsAll(document.projectIds)) {
                "Documents may not widen their source project scope"
            }
            prepareStatement(
                """
                INSERT INTO documents (
                    id, source_id, external_id, kind, title, locator, mime_type,
                    language, authority, raw_content, content_hash, source_created_at,
                    source_updated_at, captured_at, version, metadata, deleted_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, NULL)
                ON CONFLICT (id) DO UPDATE SET
                    source_id = EXCLUDED.source_id, external_id = EXCLUDED.external_id,
                    kind = EXCLUDED.kind, title = EXCLUDED.title, locator = EXCLUDED.locator,
                    mime_type = EXCLUDED.mime_type, language = EXCLUDED.language,
                    authority = EXCLUDED.authority, raw_content = EXCLUDED.raw_content,
                    content_hash = EXCLUDED.content_hash,
                    source_created_at = EXCLUDED.source_created_at,
                    source_updated_at = EXCLUDED.source_updated_at,
                    captured_at = EXCLUDED.captured_at, version = EXCLUDED.version,
                    metadata = EXCLUDED.metadata,
                    deleted_at = NULL
                WHERE documents.source_id = EXCLUDED.source_id
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, document.id)
                statement.setString(2, document.sourceId)
                statement.setString(3, document.externalId)
                statement.setString(4, document.kind.name.lowercase())
                statement.setString(5, document.title)
                statement.setString(6, document.url ?: "knowledge://${document.sourceId}/${document.externalId}")
                statement.setString(7, document.mimeType)
                statement.setString(8, document.language)
                statement.setString(9, document.authority.name.lowercase())
                statement.setString(10, document.content)
                statement.setString(11, document.contentHash)
                statement.setInstantOrNull(12, document.sourceCreatedAt)
                statement.setInstantOrNull(13, document.sourceModifiedAt)
                statement.setTimestamp(14, Timestamp.from(document.indexedAt))
                statement.setString(15, document.version)
                statement.setString(16, json.encodeToString(document.metadata))
                require(statement.executeUpdate() == 1) {
                    "A document batch cannot replace a document owned by another source"
                }
            }
            replacePolicy("document_acl", "document_id", document.id, document.accessPolicy)
            prepareStatement("DELETE FROM document_projects WHERE document_id = ?").use { statement ->
                statement.setString(1, document.id)
                statement.executeUpdate()
            }
            document.projectIds.forEach { projectId ->
                prepareStatement(
                    "INSERT INTO document_projects (document_id, project_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                ).use { statement ->
                    statement.setString(1, document.id)
                    statement.setString(2, projectId)
                    statement.executeUpdate()
                }
            }
        }
        val documentIds = documents.mapTo(mutableSetOf()) { it.id }
        if (documentIds.isNotEmpty()) {
            prepareStatement("DELETE FROM chunks WHERE document_id = ANY (?::text[])").use { statement ->
                statement.setArray(1, createArrayOf("text", documentIds.toTypedArray()))
                statement.executeUpdate()
            }
        }
        if (chunks.isNotEmpty()) {
            val semanticChunks = chunks.filter(KnowledgeChunk::isSemanticIndexable)
            val generationId = proseEmbeddingGeneration
                ?: semanticChunks.asSequence()
                    .firstNotNullOfOrNull { it.metadata["embeddingGeneration"] }
                ?: LEGACY_PROSE_GENERATION.takeIf { semanticChunks.isNotEmpty() }
            val definition = generationId?.let { requireWritableProseGeneration(it) }
            chunks.forEach { chunk -> insertChunk(chunk, definition, proseEmbeddingGeneration != null) }
        }
    }

    private fun Connection.tombstoneDocumentRecords(sourceId: String, documentIds: Set<String>) {
        if (documentIds.isEmpty()) return
        prepareStatement(
            "UPDATE documents SET deleted_at = now() WHERE source_id = ? AND id = ANY (?::text[])",
        ).use { statement ->
            statement.setString(1, sourceId)
            statement.setArray(2, createArrayOf("text", documentIds.toTypedArray()))
            statement.executeUpdate()
        }
        listOf("chunks", "code_chunks").forEach { table ->
            prepareStatement(
                """
                DELETE FROM $table AS chunk
                USING documents AS document
                WHERE chunk.document_id = document.id
                  AND document.source_id = ?
                  AND document.deleted_at IS NOT NULL
                  AND document.id = ANY (?::text[])
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, sourceId)
                statement.setArray(2, createArrayOf("text", documentIds.toTypedArray()))
                statement.executeUpdate()
            }
        }
    }

    private fun Connection.promoteDelegatedIndexes(
        source: KnowledgeSource,
        receipts: List<DelegatedIndexReceipt>,
    ) {
        require(receipts.map { it.indexer }.distinct().size == receipts.size) {
            "An ingestion batch may contain at most one receipt per delegated indexer"
        }
        receipts.forEach { receipt ->
            require(receipt.indexer == COCOINDEX) {
                "Unsupported delegated indexer: ${receipt.indexer}"
            }
            promoteCocoIndexTarget(source, receipt)
        }
    }

    private fun Connection.promoteCocoIndexTarget(
        source: KnowledgeSource,
        receipt: DelegatedIndexReceipt,
    ) {
        val embeddingGeneration = requireWritableCodeGeneration(
            requireNotNull(receipt.embeddingGeneration) {
                "CocoIndex receipt omitted its embedding generation"
            },
        )
        require(
            receipt.embeddingModel == embeddingGeneration.model &&
                receipt.embeddingRevision == embeddingGeneration.revision &&
                receipt.embeddingDimensions == embeddingGeneration.dimensions &&
                receipt.embeddingInputContract == embeddingGeneration.inputContract &&
                receipt.embeddingRole == "document",
        ) {
            "CocoIndex receipt embedding identity is incompatible with repository storage"
        }
        val sourceKey = ConnectorDigests.sha256(source.id).take(16)
        val targetTable = requireNotNull(receipt.targetTable)
        val documentTargetTable = requireNotNull(receipt.documentTargetTable)
        require(targetTable == "coco_code_$sourceKey") {
            "CocoIndex code target does not belong to the source"
        }
        require(documentTargetTable == "coco_document_$sourceKey") {
            "CocoIndex document target does not belong to the source"
        }

        // Exact deterministic identifiers are verified above before interpolation.
        createStatement().use { statement ->
            statement.execute("LOCK TABLE \"$targetTable\" IN SHARE MODE")
            statement.execute("LOCK TABLE \"$documentTargetTable\" IN SHARE MODE")
        }
        val stagedDocuments = prepareStatement(
            """
            SELECT filename, language, content, content_hash
            FROM "$documentTargetTable"
            ORDER BY filename
            """.trimIndent(),
        ).use { statement ->
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val filename = requireSafeRepositoryPath(rows.getString("filename"))
                        val content = rows.getString("content")
                        require(content.isNotEmpty()) { "CocoIndex staged an empty code document" }
                        val contentHash = rows.getString("content_hash")
                        require(contentHash == ConnectorDigests.sha256(content)) {
                            "CocoIndex staged a code document with a mismatched hash"
                        }
                        add(
                            StagedCodeDocument(
                                filename = filename,
                                language = rows.getString("language") ?: "text",
                                content = content,
                                contentHash = contentHash,
                            ),
                        )
                    }
                }
            }
        }
        require(stagedDocuments.map { it.filename }.distinct().size == stagedDocuments.size) {
            "CocoIndex staged duplicate code documents"
        }
        val documentsByFilename = stagedDocuments.associateBy { it.filename }
        val stagedChunks = prepareStatement(
            """
            SELECT id::text AS coco_id, filename, language, code,
                   embedding::text AS embedding, vector_dims(embedding) AS vector_dimensions,
                   embedding_model, embedding_revision, embedding_generation, embedding_role,
                   embedding_dimensions, embedding_input_contract, start_line, end_line
            FROM "$targetTable"
            ORDER BY filename, start_line, id
            """.trimIndent(),
        ).use { statement ->
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val filename = requireSafeRepositoryPath(rows.getString("filename"))
                        require(filename in documentsByFilename) {
                            "CocoIndex staged a chunk without its source document"
                        }
                        val cocoId = rows.getString("coco_id")
                        require(cocoId.matches(Regex("-?[0-9]+"))) {
                            "CocoIndex staged an invalid chunk identity"
                        }
                        val code = rows.getString("code")
                        val lineStart = rows.getInt("start_line")
                        val lineEnd = rows.getInt("end_line")
                        require(code.isNotBlank() && lineStart > 0 && lineEnd >= lineStart) {
                            "CocoIndex staged an invalid code chunk"
                        }
                        require(
                            rows.getInt("vector_dimensions") == embeddingGeneration.dimensions &&
                                rows.getInt("embedding_dimensions") == embeddingGeneration.dimensions,
                        ) {
                            "CocoIndex staged an incompatible embedding width"
                        }
                        require(
                            rows.getString("embedding_model") == embeddingGeneration.model &&
                                rows.getString("embedding_revision") == embeddingGeneration.revision &&
                                rows.getString("embedding_generation") == embeddingGeneration.id &&
                                rows.getString("embedding_role") == "document" &&
                                rows.getString("embedding_input_contract") == embeddingGeneration.inputContract,
                        ) {
                            "CocoIndex staged a mixed or incompatible embedding generation"
                        }
                        add(
                            StagedCodeChunk(
                                cocoId = cocoId,
                                filename = filename,
                                language = rows.getString("language") ?: "text",
                                code = code,
                                embedding = rows.getString("embedding"),
                                lineStart = lineStart,
                                lineEnd = lineEnd,
                            ),
                        )
                    }
                }
            }
        }

        require(receipt.indexedDocumentCount == stagedDocuments.size) {
            "CocoIndex document count changed before promotion"
        }
        require(receipt.indexedChunkCount == stagedChunks.size) {
            "CocoIndex chunk count changed before promotion"
        }
        val stagedRevision = stagedTargetRevision(
            stagedChunks,
            stagedDocuments,
            embeddingGeneration,
        )
        require(
            receipt.targetRevision == stagedRevision &&
                receipt.contentFingerprint == stagedRevision &&
                receipt.cursor == "cocoindex:$stagedRevision",
        ) {
            "CocoIndex target revision changed before promotion"
        }

        val previousChunkIds = prepareStatement(
            "SELECT id FROM code_chunks WHERE source_id = ?",
        ).use { statement ->
            statement.setString(1, source.id)
            statement.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
        val currentChunkIds = stagedChunks.mapTo(mutableSetOf()) { "code_${sourceKey}_${it.cocoId}" }
        require((previousChunkIds - currentChunkIds).size == receipt.tombstoneCount) {
            "CocoIndex tombstone count changed before promotion"
        }

        prepareStatement("DELETE FROM code_chunks WHERE source_id = ?").use { statement ->
            statement.setString(1, source.id)
            statement.executeUpdate()
        }
        prepareStatement(
            "UPDATE documents SET deleted_at = now() WHERE source_id = ? AND kind = 'code' AND deleted_at IS NULL",
        ).use { statement ->
            statement.setString(1, source.id)
            statement.executeUpdate()
        }
        prepareStatement(
            """
            DELETE FROM document_projects
            WHERE document_id IN (
                SELECT id FROM documents WHERE source_id = ? AND kind = 'code'
            )
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, source.id)
            statement.executeUpdate()
        }

        val persistedDocumentIds = stagedDocuments.associate { staged ->
            val documentId = ConnectorDigests.stableDocumentId(source.id, staged.filename)
            val persistedId = prepareStatement(
                """
                INSERT INTO documents (
                    id, source_id, external_id, kind, title, locator, mime_type,
                    language, authority, raw_content, content_hash, version, metadata,
                    captured_at, deleted_at
                ) VALUES (
                    ?, ?, ?, 'code', ?, ?, 'text/plain', ?, ?, ?, ?, ?, ?::jsonb,
                    now(), NULL
                )
                ON CONFLICT (source_id, external_id) DO UPDATE SET
                    kind = EXCLUDED.kind,
                    title = EXCLUDED.title,
                    locator = EXCLUDED.locator,
                    mime_type = EXCLUDED.mime_type,
                    language = EXCLUDED.language,
                    authority = EXCLUDED.authority,
                    raw_content = EXCLUDED.raw_content,
                    content_hash = EXCLUDED.content_hash,
                    version = EXCLUDED.version,
                    metadata = EXCLUDED.metadata,
                    captured_at = now(),
                    deleted_at = NULL
                RETURNING id
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, documentId)
                statement.setString(2, source.id)
                statement.setString(3, staged.filename)
                statement.setString(4, staged.filename)
                statement.setString(5, "${source.id}/${staged.filename}")
                statement.setString(6, staged.language)
                statement.setString(7, source.authority.name.lowercase())
                statement.setString(8, staged.content)
                statement.setString(9, staged.contentHash)
                statement.setString(10, staged.contentHash)
                statement.setString(
                    11,
                    json.encodeToString(
                        mapOf(
                            "filename" to staged.filename,
                            "indexedBy" to COCOINDEX,
                            "language" to staged.language,
                            "relativePath" to staged.filename,
                        ),
                    ),
                )
                statement.executeQuery().use { rows ->
                    check(rows.next()) { "CocoIndex document promotion returned no identity" }
                    rows.getString(1)
                }
            }
            replacePolicy("document_acl", "document_id", persistedId, AccessPolicy.public())
            source.projectIds.forEach { projectId ->
                prepareStatement(
                    "INSERT INTO document_projects (document_id, project_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                ).use { statement ->
                    statement.setString(1, persistedId)
                    statement.setString(2, projectId)
                    statement.executeUpdate()
                }
            }
            staged.filename to persistedId
        }

        stagedChunks.forEach { staged ->
            prepareStatement(
                """
                INSERT INTO code_chunks (
                    id, source_id, document_id, filename, language, content,
                    start_line, end_line, content_hash, embedding, metadata
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?::jsonb)
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, "code_${sourceKey}_${staged.cocoId}")
                statement.setString(2, source.id)
                statement.setString(3, persistedDocumentIds.getValue(staged.filename))
                statement.setString(4, staged.filename)
                statement.setString(5, staged.language)
                statement.setString(6, staged.code)
                statement.setInt(7, staged.lineStart)
                statement.setInt(8, staged.lineEnd)
                statement.setString(9, ConnectorDigests.sha256(staged.code))
                statement.setString(
                    10,
                    json.encodeToString(
                        mapOf(
                            "cocoIndexId" to staged.cocoId,
                            "targetRevision" to stagedRevision,
                            "embeddingModel" to embeddingGeneration.model,
                            "embeddingRevision" to embeddingGeneration.revision,
                            "embeddingGeneration" to embeddingGeneration.id,
                            "embeddingInputContract" to embeddingGeneration.inputContract,
                            "embeddingInputType" to "document",
                        ),
                    ),
                )
                statement.executeUpdate()
            }
            prepareStatement(
                """
                INSERT INTO code_chunk_embeddings (
                    generation_id, code_chunk_id, input_hash, embedding
                ) VALUES (?, ?, ?, ?::vector)
                ON CONFLICT (generation_id, code_chunk_id) DO UPDATE SET
                    input_hash = EXCLUDED.input_hash,
                    embedding = EXCLUDED.embedding,
                    embedded_at = now()
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, embeddingGeneration.id)
                statement.setString(2, "code_${sourceKey}_${staged.cocoId}")
                statement.setString(3, ConnectorDigests.sha256(staged.code))
                statement.setString(4, staged.embedding)
                statement.executeUpdate()
            }
        }
        prepareStatement("SELECT try_activate_embedding_generation(?)").use { statement ->
            statement.setString(1, embeddingGeneration.id)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "Code embedding activation returned no result" }
            }
        }
    }

    private fun stagedTargetRevision(
        chunks: List<StagedCodeChunk>,
        documents: List<StagedCodeDocument>,
        embeddingGeneration: EmbeddingGenerationDefinition,
    ): String {
        val digest = TargetRevisionDigest()
        digest.add("code-chunks-v2-granite-generation")
        chunks.forEach { chunk ->
            listOf(
                chunk.cocoId,
                chunk.filename,
                chunk.language,
                chunk.code,
                chunk.embedding,
                embeddingGeneration.model,
                embeddingGeneration.revision,
                embeddingGeneration.id,
                "document",
                embeddingGeneration.dimensions,
                embeddingGeneration.inputContract,
                chunk.lineStart,
                chunk.lineEnd,
            ).forEach(digest::add)
        }
        digest.add("code-documents-v1")
        documents.forEach { document ->
            listOf(document.filename, document.language, document.contentHash).forEach(digest::add)
        }
        return digest.finish()
    }

    private fun requireSafeRepositoryPath(value: String): String {
        require(
            value.isNotBlank() &&
                !value.startsWith('/') &&
                '\\' !in value &&
                '\u0000' !in value &&
                value.split('/').none { it.isBlank() || it == "." || it == ".." },
        ) { "CocoIndex staged an unsafe repository filename" }
        return value
    }

    private fun validateDocumentBatch(
        documents: List<KnowledgeDocument>,
        chunks: List<KnowledgeChunk>,
    ) {
        val documentsById = documents.associateBy { it.id }
        require(documentsById.size == documents.size) {
            "A document batch may not contain duplicate ids"
        }
        require(chunks.map { it.id }.distinct().size == chunks.size) {
            "A chunk batch may not contain duplicate ids"
        }
        require(chunks.map { it.documentId to it.ordinal }.distinct().size == chunks.size) {
            "A chunk batch may not contain duplicate document ordinals"
        }
        require(chunks.all { it.documentId in documentsById }) {
            "Postgres document batches must include the documents for every chunk"
        }
        require(chunks.all { chunk ->
            val document = documentsById.getValue(chunk.documentId)
            chunk.sourceId == document.sourceId && document.projectIds.containsAll(chunk.projectIds)
        }) {
            "Chunks may not change their document source or widen its project scope"
        }
        validateEvidenceProjectionAnchors(chunks)
    }

    override fun close() = database.close()

    private fun Connection.scoredEvidence(
        scoredIds: List<Pair<String, Double>>,
        filters: SearchFilters,
        principal: RequestPrincipal,
    ): List<ScoredEvidenceRecord> {
        if (scoredIds.isEmpty()) return emptyList()
        // Several search-only projections may resolve to the same source chunk.
        // Keep that anchor's strongest native score and hydrate it only once.
        val collapsedScores = scoredIds
            .groupBy(Pair<String, Double>::first, Pair<String, Double>::second)
            .map { (chunkId, scores) -> chunkId to scores.max() }
            .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
        val evidenceById = hydrateEvidence(collapsedScores.map(Pair<String, Double>::first), filters, principal)
            .associateBy { it.chunk.id }
        return collapsedScores.mapNotNull { (chunkId, score) ->
            evidenceById[chunkId]?.let { ScoredEvidenceRecord(it, score) }
        }
    }

    private fun Connection.hydrateEvidence(
        chunkIds: List<String>,
        filters: SearchFilters,
        principal: RequestPrincipal,
    ): List<EvidenceRecord> {
        if (chunkIds.isEmpty()) return emptyList()
        val requestedIds = chunkIds.distinct()
        val rawChunks = buildList {
            prepareStatement(PROSE_HYDRATION_SQL).use { statement ->
                val index = statement.bindRetrievalContext(this@hydrateEvidence, filters, principal)
                statement.setArray(index, createArrayOf("text", requestedIds.toTypedArray()))
                statement.executeQuery().use { rows ->
                    while (rows.next()) add(rows.toRawProseChunk())
                }
            }
            prepareStatement(CODE_HYDRATION_SQL).use { statement ->
                val index = statement.bindRetrievalContext(this@hydrateEvidence, filters, principal)
                statement.setArray(index, createArrayOf("text", requestedIds.toTypedArray()))
                statement.executeQuery().use { rows ->
                    while (rows.next()) add(rows.toRawCodeChunk())
                }
            }
        }
        if (rawChunks.isEmpty()) return emptyList()

        val documents = evidenceDocuments(rawChunks.mapTo(mutableSetOf(), RawEvidenceChunk::documentId))
        val sources = evidenceSources(documents.values.mapTo(mutableSetOf(), KnowledgeDocument::sourceId))
        val records = rawChunks.mapNotNull { raw ->
            val document = documents[raw.documentId] ?: return@mapNotNull null
            val source = sources[document.sourceId] ?: return@mapNotNull null
            val chunk = raw.toKnowledgeChunk(document)
            EvidenceRecord(source, document, chunk)
                .takeIf { isReadable(source, document, chunk, principal) && it.matches(filters) }
        }.associateBy { it.chunk.id }
        return requestedIds.mapNotNull(records::get)
    }

    private fun PreparedStatement.bindRetrievalContext(
        connection: Connection,
        filters: SearchFilters,
        principal: RequestPrincipal,
        startIndex: Int = 1,
    ): Int {
        var index = startIndex
        setArray(index++, connection.createArrayOf("text", retrievalSubjects(principal).toTypedArray()))
        setBoolean(index++, principal.hasSystemMaintenanceAccess)
        setArray(index++, connection.createArrayOf("text", filters.projectIds.toTypedArray()))
        setArray(index++, connection.createArrayOf("text", filters.sourceIds.toTypedArray()))
        setArray(index++, connection.createArrayOf("text", filters.documentIds.toTypedArray()))
        setArray(
            index++,
            connection.createArrayOf("text", filters.documentKinds.map { it.name.lowercase() }.toTypedArray()),
        )
        setArray(index++, connection.createArrayOf("text", filters.tags.map(String::lowercase).toTypedArray()))
        setArray(index++, connection.createArrayOf("text", filters.languages.map(String::lowercase).toTypedArray()))
        setInstantOrNull(index++, filters.modifiedAfter)
        setInstantOrNull(index++, filters.modifiedBefore)
        return index
    }

    private fun PreparedStatement.bindDocumentQuery(
        connection: Connection,
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): Int {
        val filters = SearchFilters(
            sourceIds = query.scope.id
                ?.takeIf { query.scope.type == ScopeType.SOURCE }
                ?.let(::setOf)
                .orEmpty(),
            documentIds = query.scope.id
                ?.takeIf { query.scope.type == ScopeType.DOCUMENT }
                ?.let(::setOf)
                .orEmpty(),
            documentKinds = query.kind?.let(::setOf).orEmpty(),
        )
        var index = bindRetrievalContext(connection, filters, principal)
        setStringOrNull(
            index++,
            query.scope.id?.takeIf { query.scope.type == ScopeType.PROJECT },
        )
        return index
    }

    private fun Connection.canReadDocumentQueryScope(
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): Boolean = query.scope.type != ScopeType.PROJECT ||
        canReadProject(requireNotNull(query.scope.id), principal)

    private fun Connection.pageDocumentIds(
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): List<String> = prepareStatement(LIST_DOCUMENT_IDS_SQL).use { statement ->
        var index = statement.bindDocumentQuery(this, query, principal)
        statement.setInt(index++, query.offset)
        statement.setInt(index, query.limit)
        statement.executeQuery().use { rows ->
            buildList { while (rows.next()) add(rows.getString("id")) }
        }
    }

    private fun Connection.pageMatchingDocumentIds(
        query: DocumentQuery,
        queryText: String,
        principal: RequestPrincipal,
    ): List<String> = prepareStatement(SEARCH_DOCUMENT_CANDIDATES_SQL).use { statement ->
        statement.bindDocumentQuery(this, query, principal)
        statement.executeQuery().use { rows ->
            buildList {
                var matched = 0
                while (rows.next() && size < query.limit) {
                    val candidate = rows.toDocumentSearchCandidate()
                    if (!candidate.matches(queryText)) continue
                    if (matched++ < query.offset) continue
                    add(candidate.id)
                }
            }
        }
    }

    private fun Connection.countMatchingDocuments(
        query: DocumentQuery,
        queryText: String,
        principal: RequestPrincipal,
    ): Int = prepareStatement(SEARCH_DOCUMENT_CANDIDATES_SQL).use { statement ->
        statement.bindDocumentQuery(this, query, principal)
        statement.executeQuery().use { rows ->
            var count = 0
            while (rows.next()) {
                if (rows.toDocumentSearchCandidate().matches(queryText)) count += 1
            }
            count
        }
    }

    private fun Connection.hydrateAndRecheckDocuments(
        selectedIds: List<String>,
        query: DocumentQuery,
        principal: RequestPrincipal,
    ): List<KnowledgeDocument> {
        if (selectedIds.isEmpty() || !canReadDocumentQueryScope(query, principal)) return emptyList()
        val hydrated = prepareStatement(HYDRATE_CURRENT_DOCUMENTS_SQL).use { statement ->
            val index = statement.bindDocumentQuery(this, query, principal)
            statement.setArray(index, createArrayOf("text", selectedIds.distinct().toTypedArray()))
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            CurrentAuthorizedDocument(
                                document = documentWithoutRelationships(rows).copy(
                                    projectIds = rows.getTextArray("document_project_ids").toSet(),
                                    accessPolicy = rows.getAccessPolicy("document_acl"),
                                ),
                                sourcePolicy = rows.getAccessPolicy("source_acl"),
                            ),
                        )
                    }
                }
            }
        }
        if (hydrated.isEmpty()) return emptyList()
        if (!canReadDocumentQueryScope(query, principal)) return emptyList()
        val rechecked = hydrated.mapNotNull { current ->
            current.document.takeIf { document ->
                accessControl.isAllowed(
                    principal,
                    listOf(current.sourcePolicy, document.accessPolicy),
                    Permission.READ,
                ) &&
                    (query.kind == null || document.kind == query.kind) &&
                    document.matches(query.text) &&
                    document.inScope(query.scope)
            }
        }
            .associateBy(KnowledgeDocument::id)
        return selectedIds.mapNotNull(rechecked::get)
    }

    private fun retrievalSubjects(principal: RequestPrincipal): Set<String> = buildSet {
        add("*")
        principal.userId?.let { add("user:$it") }
        principal.groupIds.forEach { add("group:$it") }
        principal.roleIds.forEach { add("role:$it") }
        principal.serviceId?.let { add("service:$it") }
    }

    private fun Connection.evidenceDocuments(ids: Set<String>): Map<String, KnowledgeDocument> {
        if (ids.isEmpty()) return emptyMap()
        val projectIds = relatedIds("document_projects", "document_id", "project_id", ids)
        val policies = policies("document_acl", "document_id", ids)
        return prepareStatement(EVIDENCE_DOCUMENTS_SQL).use { statement ->
            statement.setArray(1, createArrayOf("text", ids.toTypedArray()))
            statement.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        val id = rows.getString("id")
                        put(
                            id,
                            KnowledgeDocument(
                                id = id,
                                sourceId = rows.getString("source_id"),
                                externalId = rows.getString("external_id"),
                                projectIds = projectIds[id].orEmpty(),
                                title = rows.getString("title"),
                                // Retrieval hydrates passages, not full document bodies.
                                content = "",
                                kind = rows.getString("kind").toDocumentKind(),
                                mimeType = rows.getString("mime_type"),
                                language = rows.getString("language"),
                                url = rows.getString("locator"),
                                metadata = decodeMetadata(rows.getString("metadata")),
                                authority = rows.getString("authority").toDocumentAuthority(),
                                accessPolicy = policies[id] ?: AccessPolicy.denyAll(),
                                sourceCreatedAt = rows.getTimestamp("source_created_at")?.toInstant(),
                                sourceModifiedAt = rows.getTimestamp("source_updated_at")?.toInstant(),
                                indexedAt = rows.getTimestamp("captured_at").toInstant(),
                                contentHash = rows.getString("content_hash"),
                                version = rows.getString("version"),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun Connection.evidenceSources(ids: Set<String>): Map<String, KnowledgeSource> {
        if (ids.isEmpty()) return emptyMap()
        val projectIds = relatedIds("project_sources", "source_id", "project_id", ids)
        val policies = policies("source_acl", "source_id", ids)
        return prepareStatement("SELECT * FROM sources WHERE id = ANY (?::text[])").use { statement ->
            statement.setArray(1, createArrayOf("text", ids.toTypedArray()))
            statement.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        val id = rows.getString("id")
                        val config = runCatching {
                            json.parseToJsonElement(rows.getString("config")).jsonObject
                        }.getOrNull()
                        val metadata = config?.get("metadata")?.jsonPrimitive?.content
                            ?.let(::decodeMetadata)
                            .orEmpty()
                        put(
                            id,
                            KnowledgeSource(
                                id = id,
                                name = rows.getString("name"),
                                type = rows.getString("kind").toSourceType(),
                                description = rows.getString("description").ifBlank { null },
                                baseUrl = config?.get("baseUrl")?.jsonPrimitive?.content,
                                projectIds = projectIds[id].orEmpty(),
                                authority = rows.getString("authority").toAuthority(),
                                status = rows.getString("status").toSourceStatus(),
                                accessPolicy = policies[id] ?: AccessPolicy.denyAll(),
                                metadata = metadata,
                                createdAt = rows.getTimestamp("created_at").toInstant(),
                                updatedAt = rows.getTimestamp("updated_at").toInstant(),
                                lastSyncedAt = rows.getTimestamp("last_sync_at")?.toInstant(),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun Connection.relatedIds(
        table: String,
        ownerColumn: String,
        relatedColumn: String,
        ownerIds: Set<String>,
    ): Map<String, Set<String>> {
        require(
            Triple(table, ownerColumn, relatedColumn) in setOf(
                Triple("document_projects", "document_id", "project_id"),
                Triple("project_sources", "source_id", "project_id"),
            ),
        ) { "Unsupported relationship query" }
        return prepareStatement(
            "SELECT $ownerColumn, $relatedColumn FROM $table WHERE $ownerColumn = ANY (?::text[])",
        ).use { statement ->
            statement.setArray(1, createArrayOf("text", ownerIds.toTypedArray()))
            statement.executeQuery().use { rows ->
                val values = mutableMapOf<String, MutableSet<String>>()
                while (rows.next()) {
                    values.getOrPut(rows.getString(1), ::mutableSetOf).add(rows.getString(2))
                }
                values
            }
        }
    }

    private fun Connection.policies(
        table: String,
        idColumn: String,
        ids: Set<String>,
    ): Map<String, AccessPolicy> {
        require(
            table to idColumn in setOf(
                "source_acl" to "source_id",
                "document_acl" to "document_id",
            ),
        ) { "Unsupported policy query" }
        val entries = mutableMapOf<String, MutableList<AclEntry>>()
        prepareStatement(
            "SELECT $idColumn, principal_id, permission, effect FROM $table WHERE $idColumn = ANY (?::text[])",
        ).use { statement ->
            statement.setArray(1, createArrayOf("text", ids.toTypedArray()))
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val (kind, principalId) = decodePrincipal(rows.getString("principal_id"))
                    entries.getOrPut(rows.getString(idColumn), ::mutableListOf).add(
                        AclEntry(
                            effect = AclEffect.valueOf(rows.getString("effect").uppercase()),
                            principalKind = kind,
                            principalId = principalId,
                            permission = Permission.valueOf(rows.getString("permission").uppercase()),
                        ),
                    )
                }
            }
        }
        return ids.associateWith { id ->
            entries[id]?.takeIf(List<AclEntry>::isNotEmpty)?.let(::AccessPolicy) ?: AccessPolicy.denyAll()
        }
    }

    private fun ResultSet.toRawProseChunk(): RawEvidenceChunk = RawEvidenceChunk(
        id = getString("id"),
        documentId = getString("document_id"),
        ordinal = getInt("ordinal"),
        content = getString("content"),
        contextualText = getString("contextual_content"),
        headingPath = getArray("heading_path")?.let { array ->
            @Suppress("UNCHECKED_CAST")
            (array.array as Array<String>).toList()
        }.orEmpty(),
        lineStart = getIntOrNull("line_start"),
        lineEnd = getIntOrNull("line_end"),
        charStart = getInt("char_start"),
        charEnd = getInt("char_end"),
        tokenCount = getInt("token_count").coerceAtLeast(1),
        metadata = decodeMetadata(getString("metadata")),
        sourceModifiedAt = getTimestamp("source_updated_at")?.toInstant(),
    )

    private fun ResultSet.toRawCodeChunk(): RawEvidenceChunk {
        val content = getString("content")
        val filename = getString("filename")
        val lineStart = getInt("start_line").coerceAtLeast(1)
        val lineEnd = getInt("end_line").coerceAtLeast(lineStart)
        return RawEvidenceChunk(
            id = getString("id"),
            documentId = getString("document_id"),
            ordinal = getInt("ordinal").coerceAtLeast(0),
            content = content,
            contextualText = "File: $filename\nLines: $lineStart-$lineEnd\n\n$content",
            headingPath = listOf(filename),
            lineStart = lineStart,
            lineEnd = lineEnd,
            charStart = 0,
            charEnd = content.length,
            tokenCount = tokenCount(content),
            metadata = decodeMetadata(getString("metadata")) + mapOf(
                "language" to (getString("language") ?: "text"),
                "documentKind" to DocumentKind.CODE.name,
                "retrievalChannel" to "cocoindex-code",
            ),
            sourceModifiedAt = null,
        )
    }

    private fun RawEvidenceChunk.toKnowledgeChunk(document: KnowledgeDocument): KnowledgeChunk = KnowledgeChunk(
        id = id,
        documentId = document.id,
        sourceId = document.sourceId,
        projectIds = document.projectIds,
        ordinal = ordinal,
        content = content,
        contextualText = contextualText,
        headingPath = headingPath,
        lineStart = lineStart,
        lineEnd = lineEnd,
        charStart = charStart,
        charEnd = charEnd,
        tokenCount = tokenCount,
        metadata = metadata,
        authority = document.authority,
        accessPolicy = document.accessPolicy,
        sourceModifiedAt = sourceModifiedAt ?: document.sourceModifiedAt,
        indexedAt = document.indexedAt,
        // Candidate ranking already happened in PostgreSQL/CocoIndex. Avoid
        // returning thousands of vector components with every hydrated passage.
        embedding = null,
    )

    private fun Connection.insertChunk(
        chunk: KnowledgeChunk,
        generation: EmbeddingGenerationDefinition?,
        requireEmbedding: Boolean,
    ) {
        val semanticIndexable = chunk.isSemanticIndexable()
        val embeddingGeneration = if (semanticIndexable) generation else null
        require(embeddingGeneration != null || !semanticIndexable) {
            "Semantic-indexable chunks require a registered prose embedding generation"
        }
        require(
            embeddingGeneration == null ||
                chunk.embedding == null ||
                chunk.embedding.size == embeddingGeneration.dimensions,
        ) {
            "Prose embedding width does not match its generation"
        }
        require(!semanticIndexable || chunk.embedding == null || chunk.embedding.all(Float::isFinite)) {
            "Prose embeddings must contain only finite values"
        }
        require(!requireEmbedding || !semanticIndexable || chunk.embedding != null) {
            "Configured prose ingestion requires an embedding for every semantic-indexable chunk"
        }
        if (semanticIndexable) {
            val requiredGeneration = requireNotNull(embeddingGeneration)
            chunk.metadata["embeddingGeneration"]?.let { embeddedGeneration ->
                require(embeddedGeneration == requiredGeneration.id) {
                    "Chunk embedding generation metadata is incompatible with storage"
                }
            }
            chunk.metadata["embeddingModel"]?.let { embeddedModel ->
                require(embeddedModel == requiredGeneration.model) {
                    "Chunk embedding model metadata is incompatible with storage"
                }
            }
            chunk.metadata["embeddingRevision"]?.let { embeddedRevision ->
                require(embeddedRevision == requiredGeneration.revision) {
                    "Chunk embedding revision metadata is incompatible with storage"
                }
            }
            chunk.metadata["embeddingInputContract"]?.let { inputContract ->
                require(inputContract == requiredGeneration.inputContract) {
                    "Chunk embedding input contract metadata is incompatible with storage"
                }
            }
        }
        prepareStatement(
            """
            INSERT INTO chunks (
                id, document_id, ordinal, heading, heading_path, content,
                contextual_content, line_start, line_end, char_start, char_end,
                token_count, embedding, source_updated_at, metadata
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, chunk.id)
            statement.setString(2, chunk.documentId)
            statement.setInt(3, chunk.ordinal)
            statement.setString(4, chunk.headingPath.lastOrNull())
            statement.setArray(5, createArrayOf("text", chunk.headingPath.toTypedArray()))
            statement.setString(6, chunk.content)
            statement.setString(7, chunk.contextualText)
            statement.setNullableInt(8, chunk.lineStart)
            statement.setNullableInt(9, chunk.lineEnd)
            statement.setInt(10, chunk.charStart)
            statement.setInt(11, chunk.charEnd)
            statement.setInt(12, chunk.tokenCount)
            if (embeddingGeneration == null ||
                chunk.embedding == null ||
                embeddingGeneration.storageProjection != "chunks.embedding"
            ) {
                statement.setNull(13, Types.OTHER)
            } else {
                statement.setObject(13, PGobject().apply {
                    type = "halfvec"
                    value = chunk.embedding.joinToString(prefix = "[", postfix = "]")
                })
            }
            statement.setInstantOrNull(14, chunk.sourceModifiedAt)
            statement.setString(15, json.encodeToString(chunk.metadata))
            statement.executeUpdate()
        }
        if (embeddingGeneration?.storageProjection == "prose_chunk_embeddings") {
            val embedding = requireNotNull(chunk.embedding) {
                "Generation-scoped prose ingestion requires an embedding"
            }
            prepareStatement(
                """
                INSERT INTO prose_chunk_embeddings (
                    generation_id, chunk_id, input_hash, embedding
                ) VALUES (?, ?, ?, ?::vector)
                ON CONFLICT (generation_id, chunk_id) DO UPDATE SET
                    input_hash = EXCLUDED.input_hash,
                    embedding = EXCLUDED.embedding,
                    embedded_at = now()
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, embeddingGeneration.id)
                statement.setString(2, chunk.id)
                statement.setString(3, ConnectorDigests.sha256(chunk.contextualText))
                statement.setString(4, embedding.toPgVector())
                statement.executeUpdate()
            }
        }
    }

    private fun Connection.project(rows: ResultSet): KnowledgeProject {
        val id = rows.getString("id")
        val sourceIds = prepareStatement("SELECT source_id FROM project_sources WHERE project_id = ?").use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { related -> buildSet { while (related.next()) add(related.getString(1)) } }
        }
        return KnowledgeProject(
            id = id,
            slug = rows.getString("slug"),
            name = rows.getString("name"),
            description = rows.getString("description").ifBlank { null },
            sourceIds = sourceIds,
            tags = decodeMetadata(rows.getString("metadata")).keys,
            accessPolicy = policy("project_acl", "project_id", id),
            createdAt = rows.getTimestamp("created_at").toInstant(),
            updatedAt = rows.getTimestamp("updated_at").toInstant(),
        )
    }

    private fun Connection.source(rows: ResultSet): KnowledgeSource {
        val id = rows.getString("id")
        val config = runCatching { json.parseToJsonElement(rows.getString("config")).jsonObject }.getOrNull()
        val metadata = config?.get("metadata")?.jsonPrimitive?.content
            ?.let(::decodeMetadata)
            .orEmpty()
        return KnowledgeSource(
            id = id,
            name = rows.getString("name"),
            type = rows.getString("kind").toSourceType(),
            description = rows.getString("description").ifBlank { null },
            baseUrl = config?.get("baseUrl")?.jsonPrimitive?.content,
            projectIds = prepareStatement("SELECT project_id FROM project_sources WHERE source_id = ?").use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { related -> buildSet { while (related.next()) add(related.getString(1)) } }
            },
            authority = rows.getString("authority").toAuthority(),
            status = rows.getString("status").toSourceStatus(),
            accessPolicy = policy("source_acl", "source_id", id),
            metadata = metadata,
            createdAt = rows.getTimestamp("created_at").toInstant(),
            updatedAt = rows.getTimestamp("updated_at").toInstant(),
            lastSyncedAt = rows.getTimestamp("last_sync_at")?.toInstant(),
        )
    }

    private fun Connection.document(rows: ResultSet): KnowledgeDocument {
        val id = rows.getString("id")
        return documentWithoutRelationships(rows).copy(
            projectIds = prepareStatement("SELECT project_id FROM document_projects WHERE document_id = ?").use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { related -> buildSet { while (related.next()) add(related.getString(1)) } }
            },
            // Empty ACL storage is fail-closed. Public documents always carry
            // an explicit EVERYONE allow row, including CocoIndex projections.
            accessPolicy = policy("document_acl", "document_id", id),
        )
    }

    private fun Connection.documentWithoutRelationships(rows: ResultSet): KnowledgeDocument =
        KnowledgeDocument(
            id = rows.getString("id"),
            sourceId = rows.getString("source_id"),
            externalId = rows.getString("external_id"),
            projectIds = emptySet(),
            title = rows.getString("title"),
            content = rows.getString("raw_content"),
            kind = rows.getString("kind").toDocumentKind(),
            mimeType = rows.getString("mime_type"),
            language = rows.getString("language"),
            url = rows.getString("locator"),
            metadata = decodeMetadata(rows.getString("metadata")),
            authority = rows.getString("authority").toDocumentAuthority(),
            accessPolicy = AccessPolicy.denyAll(),
            sourceCreatedAt = rows.getTimestamp("source_created_at")?.toInstant(),
            sourceModifiedAt = rows.getTimestamp("source_updated_at")?.toInstant(),
            indexedAt = rows.getTimestamp("captured_at").toInstant(),
            contentHash = rows.getString("content_hash"),
            version = rows.getString("version"),
        )

    private fun Connection.chunk(rows: ResultSet, document: KnowledgeDocument): KnowledgeChunk =
        KnowledgeChunk(
            id = rows.getString("id"),
            documentId = document.id,
            sourceId = document.sourceId,
            projectIds = document.projectIds,
            ordinal = rows.getInt("ordinal"),
            content = rows.getString("content"),
            contextualText = rows.getString("contextual_content"),
            headingPath = rows.getArray("heading_path")?.let { array ->
                @Suppress("UNCHECKED_CAST")
                (array.array as Array<String>).toList()
            }.orEmpty(),
            lineStart = rows.getIntOrNull("line_start"),
            lineEnd = rows.getIntOrNull("line_end"),
            charStart = rows.getInt("char_start"),
            charEnd = rows.getInt("char_end"),
            tokenCount = rows.getInt("token_count").coerceAtLeast(1),
            metadata = decodeMetadata(rows.getString("metadata")),
            authority = document.authority,
            accessPolicy = document.accessPolicy,
            sourceModifiedAt = rows.getTimestamp("source_updated_at")?.toInstant(),
            indexedAt = document.indexedAt,
            embedding = parseVector(rows.getString("embedding")),
        )

    private fun Connection.sourceById(id: String): KnowledgeSource? =
        prepareStatement("SELECT * FROM sources WHERE id = ?").use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { rows -> if (rows.next()) source(rows) else null }
        }

    private fun Connection.canReadProject(id: String, principal: RequestPrincipal): Boolean =
        prepareStatement("SELECT * FROM projects WHERE id = ?").use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { rows ->
                rows.next() && accessControl.isAllowed(
                    principal,
                    policy("project_acl", "project_id", id),
                    Permission.READ,
                )
            }
        }

    private fun Connection.policy(
        table: String,
        idColumn: String,
        id: String,
    ): AccessPolicy {
        require(table in setOf("project_acl", "source_acl", "document_acl"))
        require(idColumn in setOf("project_id", "source_id", "document_id"))
        val entries = prepareStatement(
            "SELECT principal_id, permission, effect FROM $table WHERE $idColumn = ?",
        ).use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val (kind, principalId) = decodePrincipal(rows.getString("principal_id"))
                        add(
                            AclEntry(
                                effect = AclEffect.valueOf(rows.getString("effect").uppercase()),
                                principalKind = kind,
                                principalId = principalId,
                                permission = Permission.valueOf(rows.getString("permission").uppercase()),
                            ),
                        )
                    }
                }
            }
        }
        return if (entries.isNotEmpty()) AccessPolicy(entries) else AccessPolicy.denyAll()
    }

    private fun Connection.replacePolicy(
        table: String,
        idColumn: String,
        id: String,
        policy: AccessPolicy,
    ) {
        require(table in setOf("project_acl", "source_acl", "document_acl"))
        require(idColumn in setOf("project_id", "source_id", "document_id"))
        prepareStatement("DELETE FROM $table WHERE $idColumn = ?").use { statement ->
            statement.setString(1, id)
            statement.executeUpdate()
        }
        policy.entries.distinct().forEach { entry ->
            prepareStatement(
                "INSERT INTO $table ($idColumn, principal_id, permission, effect) VALUES (?, ?, ?, ?)",
            ).use { statement ->
                statement.setString(1, id)
                statement.setString(2, encodePrincipal(entry))
                statement.setString(3, entry.permission.name.lowercase())
                statement.setString(4, entry.effect.name.lowercase())
                statement.executeUpdate()
            }
        }
    }

    private fun Connection.isReadable(
        source: KnowledgeSource,
        document: KnowledgeDocument,
        principal: RequestPrincipal,
    ): Boolean = accessControl.isAllowed(
        principal,
        listOf(source.accessPolicy, document.accessPolicy),
        Permission.READ,
    )

    private fun Connection.isReadable(
        source: KnowledgeSource,
        document: KnowledgeDocument,
        chunk: KnowledgeChunk,
        principal: RequestPrincipal,
    ): Boolean = accessControl.isAllowed(
        principal,
        listOf(source.accessPolicy, document.accessPolicy, chunk.accessPolicy),
        Permission.READ,
    )

    private fun decodeMetadata(value: String?): Map<String, String> =
        if (value.isNullOrBlank()) emptyMap() else runCatching {
            json.decodeFromString<Map<String, String>>(value)
        }.getOrDefault(emptyMap())

    private fun parseVector(value: String?): List<Float>? = value
        ?.removePrefix("[")
        ?.removeSuffix("]")
        ?.takeIf { it.isNotBlank() }
        ?.split(',')
        ?.map(String::toFloat)

    private fun encodePrincipal(entry: AclEntry): String = when (entry.principalKind) {
        PrincipalKind.EVERYONE -> "*"
        PrincipalKind.USER -> "user:${entry.principalId}"
        PrincipalKind.GROUP -> "group:${entry.principalId}"
        PrincipalKind.ROLE -> "role:${entry.principalId}"
        PrincipalKind.SERVICE -> "service:${entry.principalId}"
    }

    private fun decodePrincipal(value: String): Pair<PrincipalKind, String> = when {
        value == "*" -> PrincipalKind.EVERYONE to "*"
        ':' in value -> {
            val prefix = value.substringBefore(':')
            val id = value.substringAfter(':')
            when (prefix) {
                "user" -> PrincipalKind.USER
                "group" -> PrincipalKind.GROUP
                "role" -> PrincipalKind.ROLE
                "service" -> PrincipalKind.SERVICE
                else -> PrincipalKind.USER
            } to id
        }
        else -> PrincipalKind.USER to value
    }

    private fun java.sql.PreparedStatement.setInstantOrNull(index: Int, value: Instant?) {
        if (value == null) setNull(index, Types.TIMESTAMP_WITH_TIMEZONE) else setTimestamp(index, Timestamp.from(value))
    }

    private fun java.sql.PreparedStatement.setStringOrNull(index: Int, value: String?) {
        if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
    }

    private fun java.sql.PreparedStatement.setNullableInt(index: Int, value: Int?) {
        if (value == null) setNull(index, Types.INTEGER) else setInt(index, value)
    }

    private fun ResultSet.getIntOrNull(column: String): Int? {
        val value = getInt(column)
        return if (wasNull()) null else value
    }

    private fun KnowledgeDocument.matches(text: String?): Boolean {
        if (text.isNullOrBlank()) return true
        val query = text.trim()
        return title.contains(query, ignoreCase = true) ||
            content.contains(query, ignoreCase = true) ||
            metadata.any { (key, value) ->
                key.contains(query, ignoreCase = true) || value.contains(query, ignoreCase = true)
            }
    }

    private fun DocumentQuery.normalizedText(): String? = text?.trim()?.takeIf(String::isNotBlank)

    private fun ResultSet.toDocumentSearchCandidate(): DocumentSearchCandidate =
        DocumentSearchCandidate(
            id = getString("id"),
            title = getString("title"),
            content = getString("raw_content"),
            metadata = decodeMetadata(getString("metadata")),
        )

    private fun ResultSet.getTextArray(column: String): List<String> =
        getArray(column)?.let { value ->
            @Suppress("UNCHECKED_CAST")
            (value.array as Array<String>).toList()
        }.orEmpty()

    private fun ResultSet.getAccessPolicy(prefix: String): AccessPolicy {
        val principalIds = getTextArray("${prefix}_principals")
        val permissions = getTextArray("${prefix}_permissions")
        val effects = getTextArray("${prefix}_effects")
        if (principalIds.isEmpty() || permissions.size != principalIds.size || effects.size != principalIds.size) {
            return AccessPolicy.denyAll()
        }
        return AccessPolicy(
            entries = principalIds.indices.map { index ->
                val (kind, principalId) = decodePrincipal(principalIds[index])
                AclEntry(
                    effect = AclEffect.valueOf(effects[index].uppercase()),
                    principalKind = kind,
                    principalId = principalId,
                    permission = Permission.valueOf(permissions[index].uppercase()),
                )
            },
        )
    }

    private fun DocumentSearchCandidate.matches(query: String): Boolean =
        title.contains(query, ignoreCase = true) ||
            content.contains(query, ignoreCase = true) ||
            metadata.any { (key, value) ->
                key.contains(query, ignoreCase = true) || value.contains(query, ignoreCase = true)
            }

    private fun KnowledgeDocument.inScope(scope: KnowledgeScope): Boolean = when (scope.type) {
        ScopeType.WORKSPACE -> true
        ScopeType.PROJECT -> scope.id in projectIds
        ScopeType.SOURCE -> scope.id == sourceId
        ScopeType.DOCUMENT -> scope.id == id
    }

    private fun EvidenceRecord.matches(filters: SearchFilters): Boolean {
        if (filters.projectIds.isNotEmpty() &&
            effectiveProjectIds().intersect(filters.projectIds).isEmpty()
        ) return false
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

    private fun EvidenceRecord.effectiveProjectIds(): Set<String> = when {
        chunk.projectIds.isNotEmpty() -> chunk.projectIds
        document.projectIds.isNotEmpty() -> document.projectIds
        else -> source.projectIds
    }

    private fun SourceType.toDatabase(): String = name.lowercase()

    private fun String.toSourceType(): SourceType = runCatching {
        SourceType.valueOf(uppercase())
    }.getOrElse { error("Unsupported source type: $this") }

    private fun SourceStatus.toDatabase(): String = when (this) {
        SourceStatus.ACTIVE -> "ready"
        SourceStatus.SYNCING -> "syncing"
        SourceStatus.PAUSED -> "disabled"
        SourceStatus.DEGRADED -> "degraded"
        SourceStatus.DISCONNECTED -> "pending"
    }

    private fun String.toSourceStatus(): SourceStatus = when (this) {
        "ready" -> SourceStatus.ACTIVE
        "syncing" -> SourceStatus.SYNCING
        "degraded" -> SourceStatus.DEGRADED
        "disabled" -> SourceStatus.PAUSED
        else -> SourceStatus.DISCONNECTED
    }

    private fun Authority.toDatabase(): String = name.lowercase()

    private fun String.toAuthority(): Authority = runCatching {
        Authority.valueOf(uppercase())
    }.getOrElse { error("Unsupported authority: $this") }

    private fun String.toDocumentAuthority(): Authority = toAuthority()

    private fun String.toDocumentKind(): DocumentKind = runCatching {
        DocumentKind.valueOf(uppercase())
    }.getOrDefault(DocumentKind.OTHER)

    private fun Connection.embeddingGenerationDefinition(id: String): EmbeddingGenerationDefinition? =
        prepareStatement(
            """
            SELECT id, corpus, provider, model, revision, dimensions, input_contract,
                   storage_projection, status
            FROM embedding_generations
            WHERE id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { rows ->
                if (rows.next()) rows.toEmbeddingGenerationDefinition() else null
            }
        }

    private fun Connection.embeddingGenerationState(id: String): EmbeddingGenerationState? =
        prepareStatement(
            """
            SELECT generation.id, generation.corpus, generation.provider, generation.model,
                   generation.revision, generation.dimensions, generation.input_contract,
                   generation.storage_projection, generation.status, coverage.eligible_chunks,
                   coverage.embedded_chunks, coverage.missing_chunks, coverage.ready
            FROM embedding_generations AS generation
            JOIN embedding_generation_coverage AS coverage
              ON coverage.generation_id = generation.id
            WHERE generation.id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { rows ->
                if (!rows.next()) return@use null
                val definition = rows.toEmbeddingGenerationDefinition()
                EmbeddingGenerationState(
                    space = definition.space,
                    inputContract = definition.inputContract,
                    corpus = definition.corpus,
                    provider = definition.provider,
                    storageProjection = definition.storageProjection,
                    status = definition.status,
                    eligibleChunks = rows.getLong("eligible_chunks"),
                    embeddedChunks = rows.getLong("embedded_chunks"),
                    missingChunks = rows.getLong("missing_chunks"),
                    ready = rows.getBoolean("ready"),
                )
            }
        }

    private fun Connection.requireWritableProseGeneration(id: String): EmbeddingGenerationDefinition {
        val definition = embeddingGenerationDefinition(id)
            ?: throw IllegalStateException("Configured prose embedding generation is not registered")
        require(definition.corpus == "prose") {
            "Configured embedding generation is not a prose vector space"
        }
        require(definition.status in setOf(EmbeddingGenerationStatus.BUILDING, EmbeddingGenerationStatus.ACTIVE)) {
            "Configured prose embedding generation does not accept writes"
        }
        return definition
    }

    private fun Connection.requireWritableCodeGeneration(id: String): EmbeddingGenerationDefinition {
        val definition = embeddingGenerationDefinition(id)
            ?: throw IllegalStateException("Configured code embedding generation is not registered")
        require(definition.corpus == "code") {
            "Configured embedding generation is not a code vector space"
        }
        require(definition.storageProjection == "code_chunk_embeddings") {
            "Configured code generation does not use generation-scoped storage"
        }
        require(definition.status in setOf(EmbeddingGenerationStatus.BUILDING, EmbeddingGenerationStatus.ACTIVE)) {
            "Configured code embedding generation does not accept writes"
        }
        return definition
    }

    private fun ResultSet.toEmbeddingGenerationDefinition() = EmbeddingGenerationDefinition(
        id = getString("id"),
        corpus = getString("corpus"),
        provider = getString("provider"),
        model = getString("model"),
        revision = getString("revision"),
        dimensions = getInt("dimensions"),
        inputContract = getString("input_contract"),
        storageProjection = getString("storage_projection"),
        status = EmbeddingGenerationStatus.valueOf(getString("status").uppercase()),
    )

    private fun List<Float>.toPgVector(): String = joinToString(prefix = "[", postfix = "]")

    private fun tokenCount(value: String): Int =
        Regex("[\\p{L}\\p{N}_]+|[^\\s]").findAll(value).count().coerceAtLeast(1)

    private data class RawEvidenceChunk(
        val id: String,
        val documentId: String,
        val ordinal: Int,
        val content: String,
        val contextualText: String,
        val headingPath: List<String>,
        val lineStart: Int?,
        val lineEnd: Int?,
        val charStart: Int,
        val charEnd: Int,
        val tokenCount: Int,
        val metadata: Map<String, String>,
        val sourceModifiedAt: Instant?,
    )

    private data class DocumentSearchCandidate(
        val id: String,
        val title: String,
        val content: String,
        val metadata: Map<String, String>,
    )

    private data class CurrentAuthorizedDocument(
        val document: KnowledgeDocument,
        val sourcePolicy: AccessPolicy,
    )

    private data class EmbeddingGenerationDefinition(
        val id: String,
        val corpus: String,
        val provider: String,
        val model: String,
        val revision: String,
        val dimensions: Int,
        val inputContract: String,
        val storageProjection: String,
        val status: EmbeddingGenerationStatus,
    ) {
        val space = EmbeddingSpace(id, model, revision, dimensions)
        val identity = EmbeddingGenerationIdentity(
            space = space,
            inputContract = inputContract,
            corpus = corpus,
            provider = provider,
            storageProjection = storageProjection,
            status = status,
        )
    }

    private data class StagedCodeDocument(
        val filename: String,
        val language: String,
        val content: String,
        val contentHash: String,
    )

    private data class StagedCodeChunk(
        val cocoId: String,
        val filename: String,
        val language: String,
        val code: String,
        val embedding: String,
        val lineStart: Int,
        val lineEnd: Int,
    )

    private class TargetRevisionDigest {
        private val digest = MessageDigest.getInstance("SHA-256")

        fun add(value: Any?) {
            val encoded = (value?.toString() ?: "").toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(encoded.size.toLong()).array())
            digest.update(encoded)
        }

        fun finish(): String = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private companion object {
        const val COCOINDEX: String = "cocoindex"
        const val MAX_RETRIEVAL_CANDIDATES: Int = 1_000
        const val MAX_EMBEDDING_BACKFILL_BATCH: Int = 256
        const val LEGACY_PROSE_GENERATION: String =
            "legacy-prose-untracked@legacy-unpinned:prose:3072"

        val RETRIEVAL_CONTEXT_CTE =
            """
            WITH request_context AS (
                SELECT ?::text[] AS principals,
                       ?::boolean AS maintenance,
                       ?::text[] AS project_ids,
                       ?::text[] AS source_ids,
                       ?::text[] AS document_ids,
                       ?::text[] AS document_kinds,
                       ?::text[] AS tags,
                       ?::text[] AS languages,
                       ?::timestamptz AS modified_after,
                       ?::timestamptz AS modified_before
            )
            """.trimIndent()

        val AUTHORIZED_DOCUMENT_WHERE =
            """
            d.deleted_at IS NULL
            AND (
                rc.maintenance
                OR (
                    EXISTS (
                        SELECT 1 FROM source_acl AS source_allow
                        WHERE source_allow.source_id = s.id
                          AND source_allow.permission = 'read'
                          AND source_allow.effect = 'allow'
                          AND source_allow.principal_id = ANY (rc.principals)
                    )
                    AND NOT EXISTS (
                        SELECT 1 FROM source_acl AS source_deny
                        WHERE source_deny.source_id = s.id
                          AND source_deny.permission = 'read'
                          AND source_deny.effect = 'deny'
                          AND source_deny.principal_id = ANY (rc.principals)
                    )
                    AND EXISTS (
                        SELECT 1 FROM document_acl AS document_allow
                        WHERE document_allow.document_id = d.id
                          AND document_allow.permission = 'read'
                          AND document_allow.effect = 'allow'
                          AND document_allow.principal_id = ANY (rc.principals)
                    )
                    AND NOT EXISTS (
                        SELECT 1 FROM document_acl AS document_deny
                        WHERE document_deny.document_id = d.id
                          AND document_deny.permission = 'read'
                          AND document_deny.effect = 'deny'
                          AND document_deny.principal_id = ANY (rc.principals)
                    )
                )
            )
            AND (
                cardinality(rc.project_ids) = 0
                OR (
                    (
                        rc.maintenance
                        OR NOT EXISTS (
                            SELECT 1
                            FROM unnest(rc.project_ids) AS requested_project(project_id)
                            WHERE NOT (
                                EXISTS (
                                    SELECT 1 FROM project_acl AS project_allow
                                    WHERE project_allow.project_id = requested_project.project_id
                                      AND project_allow.permission = 'read'
                                      AND project_allow.effect = 'allow'
                                      AND project_allow.principal_id = ANY (rc.principals)
                                )
                                AND NOT EXISTS (
                                    SELECT 1 FROM project_acl AS project_deny
                                    WHERE project_deny.project_id = requested_project.project_id
                                      AND project_deny.permission = 'read'
                                      AND project_deny.effect = 'deny'
                                      AND project_deny.principal_id = ANY (rc.principals)
                                )
                            )
                        )
                    )
                    AND (
                        EXISTS (
                            SELECT 1 FROM document_projects AS document_project
                            WHERE document_project.document_id = d.id
                              AND document_project.project_id = ANY (rc.project_ids)
                        )
                        OR (
                            NOT EXISTS (
                                SELECT 1 FROM document_projects AS any_document_project
                                WHERE any_document_project.document_id = d.id
                            )
                            AND EXISTS (
                                SELECT 1 FROM project_sources AS source_project
                                WHERE source_project.source_id = s.id
                                  AND source_project.project_id = ANY (rc.project_ids)
                            )
                        )
                    )
                )
            )
            AND (cardinality(rc.source_ids) = 0 OR d.source_id = ANY (rc.source_ids))
            AND (cardinality(rc.document_ids) = 0 OR d.id = ANY (rc.document_ids))
            AND (cardinality(rc.document_kinds) = 0 OR d.kind = ANY (rc.document_kinds))
            AND (cardinality(rc.languages) = 0 OR lower(coalesce(d.language, '')) = ANY (rc.languages))
            AND (
                cardinality(rc.tags) = 0
                OR regexp_split_to_array(lower(coalesce(d.metadata ->> 'tags', '')), '\s*[,;]\s*') && rc.tags
            )
            AND (rc.modified_after IS NULL OR d.source_updated_at >= rc.modified_after)
            AND (rc.modified_before IS NULL OR d.source_updated_at <= rc.modified_before)
            """.trimIndent()

        val DOCUMENT_COUNTS_BY_SOURCE_SQL =
            """
            $RETRIEVAL_CONTEXT_CTE
            SELECT d.source_id, count(*)::integer AS document_count
            FROM documents AS d
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            WHERE $AUTHORIZED_DOCUMENT_WHERE
            GROUP BY d.source_id
            """.trimIndent()

        val DOCUMENT_QUERY_CONTEXT_CTE =
            """
            $RETRIEVAL_CONTEXT_CTE,
            document_query AS (
                SELECT ?::text AS project_id
            )
            """.trimIndent()

        val DOCUMENT_QUERY_WHERE =
            """
            $AUTHORIZED_DOCUMENT_WHERE
            AND (
                dq.project_id IS NULL
                OR (
                    (
                        rc.maintenance
                        OR (
                            EXISTS (
                                SELECT 1 FROM project_acl AS project_allow
                                WHERE project_allow.project_id = dq.project_id
                                  AND project_allow.permission = 'read'
                                  AND project_allow.effect = 'allow'
                                  AND project_allow.principal_id = ANY (rc.principals)
                            )
                            AND NOT EXISTS (
                                SELECT 1 FROM project_acl AS project_deny
                                WHERE project_deny.project_id = dq.project_id
                                  AND project_deny.permission = 'read'
                                  AND project_deny.effect = 'deny'
                                  AND project_deny.principal_id = ANY (rc.principals)
                            )
                        )
                    )
                    AND EXISTS (
                        SELECT 1 FROM document_projects AS requested_document_project
                        WHERE requested_document_project.document_id = d.id
                          AND requested_document_project.project_id = dq.project_id
                    )
                )
            )
            """.trimIndent()

        val LIST_DOCUMENT_IDS_SQL =
            """
            $DOCUMENT_QUERY_CONTEXT_CTE
            SELECT d.id
            FROM documents AS d
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            CROSS JOIN document_query AS dq
            WHERE $DOCUMENT_QUERY_WHERE
            ORDER BY coalesce(d.source_updated_at, d.captured_at) DESC, lower(d.title), d.id
            OFFSET ? LIMIT ?
            """.trimIndent()

        val SEARCH_DOCUMENT_CANDIDATES_SQL =
            """
            $DOCUMENT_QUERY_CONTEXT_CTE
            SELECT d.id, d.title, d.raw_content, d.metadata
            FROM documents AS d
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            CROSS JOIN document_query AS dq
            WHERE $DOCUMENT_QUERY_WHERE
            ORDER BY coalesce(d.source_updated_at, d.captured_at) DESC, lower(d.title), d.id
            """.trimIndent()

        val HYDRATE_CURRENT_DOCUMENTS_SQL =
            """
            $DOCUMENT_QUERY_CONTEXT_CTE
            SELECT d.*,
                   ARRAY(
                       SELECT document_project.project_id
                       FROM document_projects AS document_project
                       WHERE document_project.document_id = d.id
                       ORDER BY document_project.project_id
                   ) AS document_project_ids,
                   ARRAY(
                       SELECT document_entry.principal_id
                       FROM document_acl AS document_entry
                       WHERE document_entry.document_id = d.id
                       ORDER BY document_entry.principal_id, document_entry.permission, document_entry.effect
                   ) AS document_acl_principals,
                   ARRAY(
                       SELECT document_entry.permission
                       FROM document_acl AS document_entry
                       WHERE document_entry.document_id = d.id
                       ORDER BY document_entry.principal_id, document_entry.permission, document_entry.effect
                   ) AS document_acl_permissions,
                   ARRAY(
                       SELECT document_entry.effect
                       FROM document_acl AS document_entry
                       WHERE document_entry.document_id = d.id
                       ORDER BY document_entry.principal_id, document_entry.permission, document_entry.effect
                   ) AS document_acl_effects,
                   ARRAY(
                       SELECT source_entry.principal_id
                       FROM source_acl AS source_entry
                       WHERE source_entry.source_id = s.id
                       ORDER BY source_entry.principal_id, source_entry.permission, source_entry.effect
                   ) AS source_acl_principals,
                   ARRAY(
                       SELECT source_entry.permission
                       FROM source_acl AS source_entry
                       WHERE source_entry.source_id = s.id
                       ORDER BY source_entry.principal_id, source_entry.permission, source_entry.effect
                   ) AS source_acl_permissions,
                   ARRAY(
                       SELECT source_entry.effect
                       FROM source_acl AS source_entry
                       WHERE source_entry.source_id = s.id
                       ORDER BY source_entry.principal_id, source_entry.permission, source_entry.effect
                   ) AS source_acl_effects
            FROM documents AS d
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            CROSS JOIN document_query AS dq
            WHERE $DOCUMENT_QUERY_WHERE
              AND d.id = ANY (?::text[])
            """.trimIndent()

        val COUNT_DOCUMENTS_SQL =
            """
            $DOCUMENT_QUERY_CONTEXT_CTE
            SELECT count(*)::integer AS document_count
            FROM documents AS d
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            CROSS JOIN document_query AS dq
            WHERE $DOCUMENT_QUERY_WHERE
            """.trimIndent()

        val LEXICAL_EVIDENCE_SQL =
            """
            $RETRIEVAL_CONTEXT_CTE,
            ranked AS (
                SELECT chunk.id AS chunk_id,
                       ts_rank_cd(chunk.search_vector, websearch_to_tsquery('english', ?))::double precision
                           AS native_score
                FROM chunks AS chunk
                JOIN documents AS d ON d.id = chunk.document_id
                JOIN sources AS s ON s.id = d.source_id
                CROSS JOIN request_context AS rc
                WHERE $AUTHORIZED_DOCUMENT_WHERE
                  AND (chunk.metadata ->> '$SOURCE_RANGE_METADATA_KEY') IS DISTINCT FROM '$SOURCE_RANGE_DERIVED'
                  AND chunk.search_vector @@ websearch_to_tsquery('english', ?)

                UNION ALL

                SELECT code_chunk.id AS chunk_id,
                       ts_rank_cd(code_chunk.search_vector, websearch_to_tsquery('simple', ?))::double precision
                           AS native_score
                FROM code_chunks AS code_chunk
                JOIN documents AS d ON d.id = code_chunk.document_id
                JOIN sources AS s ON s.id = d.source_id
                CROSS JOIN request_context AS rc
                WHERE $AUTHORIZED_DOCUMENT_WHERE
                  AND code_chunk.search_vector @@ websearch_to_tsquery('simple', ?)
            )
            SELECT chunk_id, native_score
            FROM ranked
            ORDER BY native_score DESC, chunk_id
            LIMIT ?
            """.trimIndent()

        val LEGACY_SEMANTIC_EVIDENCE_SQL =
            """
            $RETRIEVAL_CONTEXT_CTE,
            embedding_query AS (
                SELECT ?::text AS generation_id, ?::halfvec AS embedding
            )
            SELECT evidence_chunk.id AS chunk_id,
                   (1.0 - (chunk.embedding <=> embedding_query.embedding))::double precision
                       AS native_score
            FROM chunks AS chunk
            CROSS JOIN embedding_query
            JOIN embedding_generations AS generation
              ON generation.id = embedding_query.generation_id
             AND generation.corpus = 'prose'
             AND generation.status = 'active'
             AND generation.storage_projection = 'chunks.embedding'
            JOIN chunks AS evidence_chunk
              ON evidence_chunk.document_id = chunk.document_id
             AND evidence_chunk.id = CASE
                    WHEN chunk.metadata ->> '$SOURCE_RANGE_METADATA_KEY' = '$SOURCE_RANGE_DERIVED'
                        THEN NULLIF(chunk.metadata ->> '$EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY', '')
                    ELSE chunk.id
                 END
             AND (evidence_chunk.metadata ->> '$SOURCE_RANGE_METADATA_KEY')
                    IS DISTINCT FROM '$SOURCE_RANGE_DERIVED'
            JOIN documents AS d ON d.id = chunk.document_id
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            WHERE $AUTHORIZED_DOCUMENT_WHERE
              AND chunk.semantic_indexable
              AND chunk.embedding IS NOT NULL
            ORDER BY chunk.embedding <=> embedding_query.embedding
            LIMIT ?
            """.trimIndent()

        val GENERATION_SEMANTIC_EVIDENCE_SQL =
            """
            $RETRIEVAL_CONTEXT_CTE,
            embedding_query AS (
                SELECT ?::text AS generation_id, ?::vector AS embedding
            )
            SELECT evidence_chunk.id AS chunk_id,
                   (1.0 - (embedding.embedding <=> embedding_query.embedding))::double precision
                       AS native_score
            FROM prose_chunk_embeddings AS embedding
            CROSS JOIN embedding_query
            JOIN embedding_generations AS generation
              ON generation.id = embedding.generation_id
             AND generation.id = embedding_query.generation_id
             AND generation.corpus = 'prose'
             AND generation.status = 'active'
             AND generation.storage_projection = 'prose_chunk_embeddings'
            JOIN chunks AS chunk ON chunk.id = embedding.chunk_id
            JOIN chunks AS evidence_chunk
              ON evidence_chunk.document_id = chunk.document_id
             AND evidence_chunk.id = CASE
                    WHEN chunk.metadata ->> '$SOURCE_RANGE_METADATA_KEY' = '$SOURCE_RANGE_DERIVED'
                        THEN NULLIF(chunk.metadata ->> '$EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY', '')
                    ELSE chunk.id
                 END
             AND (evidence_chunk.metadata ->> '$SOURCE_RANGE_METADATA_KEY')
                    IS DISTINCT FROM '$SOURCE_RANGE_DERIVED'
            JOIN documents AS d ON d.id = chunk.document_id
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            WHERE $AUTHORIZED_DOCUMENT_WHERE
              AND embedding.generation_id = embedding_query.generation_id
              AND chunk.semantic_indexable
            ORDER BY embedding.embedding <=> embedding_query.embedding
            LIMIT ?
            """.trimIndent()

        const val PROSE_EMBEDDING_BACKFILL_SQL =
            """
            SELECT chunk.id AS chunk_id,
                   chunk.contextual_content,
                   encode(digest(chunk.contextual_content, 'sha256'), 'hex') AS input_hash
            FROM chunks AS chunk
            LEFT JOIN prose_chunk_embeddings AS embedding
              ON embedding.chunk_id = chunk.id
             AND embedding.generation_id = ?
            WHERE chunk.semantic_indexable
              AND (
                  embedding.chunk_id IS NULL
                  OR embedding.input_hash <> encode(digest(chunk.contextual_content, 'sha256'), 'hex')
              )
            ORDER BY chunk.id
            LIMIT ?
            """

        const val UPSERT_PROSE_GENERATION_EMBEDDING_SQL =
            """
            INSERT INTO prose_chunk_embeddings (
                generation_id, chunk_id, input_hash, embedding
            )
            SELECT ?, chunk.id, ?, ?::vector
            FROM chunks AS chunk
            WHERE chunk.id = ?
              AND chunk.semantic_indexable
              AND encode(digest(chunk.contextual_content, 'sha256'), 'hex') = ?
            ON CONFLICT (generation_id, chunk_id) DO UPDATE SET
                input_hash = EXCLUDED.input_hash,
                embedding = EXCLUDED.embedding,
                embedded_at = now()
            """

        val PROSE_HYDRATION_SQL =
            """
            $RETRIEVAL_CONTEXT_CTE
            SELECT chunk.id, chunk.document_id, chunk.ordinal, chunk.heading_path,
                   chunk.content, chunk.contextual_content, chunk.line_start, chunk.line_end,
                   chunk.char_start, chunk.char_end, chunk.token_count, chunk.metadata,
                   chunk.source_updated_at
            FROM chunks AS chunk
            JOIN documents AS d ON d.id = chunk.document_id
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            WHERE $AUTHORIZED_DOCUMENT_WHERE
              AND (chunk.metadata ->> '$SOURCE_RANGE_METADATA_KEY') IS DISTINCT FROM '$SOURCE_RANGE_DERIVED'
              AND chunk.id = ANY (?::text[])
            """.trimIndent()

        val CODE_HYDRATION_SQL =
            """
            $RETRIEVAL_CONTEXT_CTE
            SELECT code_chunk.id, code_chunk.document_id, code_chunk.filename, code_chunk.language,
                   code_chunk.content, code_chunk.start_line, code_chunk.end_line, code_chunk.metadata,
                   (
                       SELECT count(*)::integer
                       FROM code_chunks AS earlier
                       WHERE earlier.document_id = code_chunk.document_id
                         AND (
                             earlier.start_line < code_chunk.start_line
                             OR (earlier.start_line = code_chunk.start_line AND earlier.id < code_chunk.id)
                         )
                   ) AS ordinal
            FROM code_chunks AS code_chunk
            JOIN documents AS d ON d.id = code_chunk.document_id
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            WHERE $AUTHORIZED_DOCUMENT_WHERE
              AND code_chunk.id = ANY (?::text[])
            """.trimIndent()

        val PROSE_NEIGHBOR_IDS_SQL =
            """
            $RETRIEVAL_CONTEXT_CTE
            SELECT chunk.id
            FROM chunks AS chunk
            JOIN documents AS d ON d.id = chunk.document_id
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            WHERE $AUTHORIZED_DOCUMENT_WHERE
              AND (chunk.metadata ->> '$SOURCE_RANGE_METADATA_KEY') IS DISTINCT FROM '$SOURCE_RANGE_DERIVED'
              AND chunk.document_id = ?
              AND chunk.ordinal BETWEEN ? AND ?
            ORDER BY chunk.ordinal
            """.trimIndent()

        val CODE_NEIGHBOR_IDS_SQL =
            """
            $RETRIEVAL_CONTEXT_CTE
            SELECT code_chunk.id
            FROM code_chunks AS code_chunk
            JOIN documents AS d ON d.id = code_chunk.document_id
            JOIN sources AS s ON s.id = d.source_id
            CROSS JOIN request_context AS rc
            WHERE $AUTHORIZED_DOCUMENT_WHERE
              AND code_chunk.document_id = ?
            ORDER BY code_chunk.start_line, code_chunk.id
            OFFSET ? LIMIT ?
            """.trimIndent()

        const val EVIDENCE_DOCUMENTS_SQL =
            """
            SELECT id, source_id, external_id, kind, title, locator, mime_type, language,
                   authority, content_hash, source_created_at, source_updated_at, captured_at,
                   version, metadata
            FROM documents
            WHERE deleted_at IS NULL AND id = ANY (?::text[])
            """
    }
}

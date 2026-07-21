package io.knowledgebase.storage

import io.knowledgebase.ai.HashEmbeddingModel
import io.knowledgebase.ai.EmbeddingModel
import io.knowledgebase.ai.EmbeddingVector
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
import io.knowledgebase.model.SearchRequest
import io.knowledgebase.model.SourceType
import io.knowledgebase.search.RepositoryLexicalChannel
import io.knowledgebase.search.RepositorySemanticChannel
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.AclEffect
import io.knowledgebase.security.AclEntry
import io.knowledgebase.security.DefaultAccessControl
import io.knowledgebase.security.Permission
import io.knowledgebase.security.PrincipalKind
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.security.systemMaintenancePrincipal
import io.knowledgebase.sync.PostgresSyncRunStore
import io.knowledgebase.sync.SyncRun
import io.knowledgebase.sync.SyncRunStatus
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(
    named = "KNOWLEDGE_POSTGRES_INTEGRATION",
    matches = "(?i)true|1|yes",
)
class PostgresIntegrationTest {
    @Test
    fun `Flyway schema persists permission filtered prose and code vector evidence`() = runBlocking<Unit> {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val projectId = "integration-project-$suffix"
        val sourceId = "integration-source-$suffix"
        val proseDocumentId = "integration-prose-$suffix"
        val codeDocumentId = "integration-code-$suffix"
        val proseChunkId = "integration-chunk-$suffix"
        val proseNeighborChunkId = "integration-neighbor-$suffix"
        val proseProjectionChunkId = "integration-projection-$suffix"
        val codeChunkId = "code_integration_$suffix"
        val ownerId = "integration-owner-$suffix"
        val database = Database(testDatabaseSettings())
        val repository = PostgresKnowledgeRepository(
            database,
            DefaultAccessControl(),
        )

        try {
            // The production initialization path owns Flyway and is intentionally idempotent.
            repository.initialize()
            repository.initialize()
            assertMigrationAndVectorSchema(database.dataSource.connection)

            val owner = RequestPrincipal(userId = ownerId)
            val blockedOwner = RequestPrincipal(userId = ownerId, groupIds = setOf("suspended"))
            val codeDeniedOwner = RequestPrincipal(userId = ownerId, groupIds = setOf("code-denied"))
            val projectDeniedOwner = RequestPrincipal(userId = ownerId, groupIds = setOf("project-denied"))
            val outsider = RequestPrincipal(userId = "outsider-$suffix")
            val administrator = RequestPrincipal(
                userId = "administrator-$suffix",
                roleIds = setOf("knowledge-admin"),
            )
            val maintenance = systemMaintenancePrincipal("postgres-test")
            val spoofedMaintenance = RequestPrincipal(serviceId = maintenance.serviceId)
            val sourcePolicy = AccessPolicy(
                entries = listOf(
                    AclEntry(AclEffect.ALLOW, PrincipalKind.USER, ownerId, Permission.READ),
                    AclEntry(AclEffect.ALLOW, PrincipalKind.USER, ownerId, Permission.MANAGE),
                    AclEntry(AclEffect.DENY, PrincipalKind.GROUP, "suspended", Permission.READ),
                ),
            )
            repository.upsertProject(
                KnowledgeProject(
                    id = projectId,
                    slug = "integration-$suffix",
                    name = "PostgreSQL integration $suffix",
                    accessPolicy = AccessPolicy(
                        entries = listOf(
                            AclEntry(AclEffect.ALLOW, PrincipalKind.USER, ownerId, Permission.READ),
                            AclEntry(AclEffect.DENY, PrincipalKind.GROUP, "project-denied", Permission.READ),
                        ),
                    ),
                ),
            )
            val integrationSource = KnowledgeSource(
                id = sourceId,
                name = "Integration source",
                type = SourceType.REPOSITORY,
                projectIds = setOf(projectId),
                authority = Authority.OFFICIAL,
                accessPolicy = sourcePolicy,
                createdAt = Instant.parse("2026-07-18T09:00:00.123456789Z"),
                updatedAt = Instant.parse("2026-07-18T09:00:00.123456789Z"),
            )
            var previousSourceUpdatedAt = integrationSource.createdAt
            Authority.entries.forEach { authority ->
                repository.upsertSource(integrationSource.copy(authority = authority))
                val persistedSource = assertNotNull(repository.getSource(sourceId, owner))
                assertEquals(authority, persistedSource.authority)
                assertTrue(!persistedSource.updatedAt.isBefore(persistedSource.createdAt))
                assertTrue(!persistedSource.updatedAt.isBefore(previousSourceUpdatedAt))
                previousSourceUpdatedAt = persistedSource.updatedAt
            }
            repository.upsertSource(integrationSource)
            val syncRuns = PostgresSyncRunStore(database)
            val queuedRun = SyncRun(id = "integration-sync-$suffix", sourceId = sourceId)
            syncRuns.put(queuedRun)
            assertEquals(SyncRunStatus.QUEUED, syncRuns.get(queuedRun.id)?.status)
            assertEquals(listOf(queuedRun.id), syncRuns.listForSource(sourceId).map { it.id })
            assertEquals(1, syncRuns.failInterrupted(Instant.parse("2026-07-18T09:30:00Z")))
            val recoveredRun = assertNotNull(syncRuns.get(queuedRun.id))
            assertEquals(SyncRunStatus.FAILED, recoveredRun.status)
            assertEquals(
                "Synchronization was interrupted by a service restart",
                recoveredRun.error,
            )
            assertEquals("sync_runner", recoveredRun.failureStage)
            assertEquals("sync.interrupted", recoveredRun.failureCode)

            val prose = "Deployment rollback requires the reviewed operations checklist."
            val contextualProse = "Operations handbook\n\n$prose"
            // V5 deliberately records pre-Granite prose as an untracked legacy
            // space. PostgreSQL production never maps the deterministic hash
            // model into that space; this adapter makes the migration fixture's
            // legacy identity explicit instead of relying on an unsafe fallback.
            val embeddingModel = LegacyUntrackedEmbeddingModel()
            val tiedIndexedAt = Instant.parse("2026-07-18T09:00:00Z")
            val proseDocument = KnowledgeDocument(
                id = proseDocumentId,
                sourceId = sourceId,
                externalId = "handbook-$suffix.md",
                projectIds = setOf(projectId),
                title = "FILE rollback guide",
                content = prose,
                kind = DocumentKind.MARKDOWN,
                mimeType = "text/markdown",
                authority = Authority.AUTHORITATIVE,
                accessPolicy = AccessPolicy.public(),
                metadata = mapOf("RunbookCode" to "Blue%Gate"),
                indexedAt = tiedIndexedAt,
                contentHash = "prose-$suffix",
            )
            val code = "// deployment rollback\nfun rollbackDeployment() = Unit"
            val codeDocument = KnowledgeDocument(
                id = codeDocumentId,
                sourceId = sourceId,
                externalId = "src/Rollback.kt",
                // Deliberately source-scoped only: document listings must not
                // broaden a project scope through the source's project link.
                projectIds = emptySet(),
                title = "FILE rollback guide",
                content = code,
                kind = DocumentKind.CODE,
                mimeType = "text/x-kotlin",
                language = "kotlin",
                authority = Authority.AUTHORITATIVE,
                accessPolicy = AccessPolicy(
                    entries = listOf(
                        AclEntry(AclEffect.ALLOW, PrincipalKind.USER, ownerId, Permission.READ),
                        AclEntry(AclEffect.DENY, PrincipalKind.GROUP, "code-denied", Permission.READ),
                    ),
                ),
                indexedAt = tiedIndexedAt,
                contentHash = "code-$suffix",
            )
            val proseChunk = KnowledgeChunk(
                id = proseChunkId,
                documentId = proseDocumentId,
                sourceId = sourceId,
                projectIds = setOf(projectId),
                ordinal = 0,
                content = prose,
                contextualText = contextualProse,
                headingPath = listOf("Operations", "Rollback"),
                lineStart = 1,
                lineEnd = 1,
                charStart = 0,
                charEnd = prose.length,
                tokenCount = 8,
                authority = Authority.AUTHORITATIVE,
                accessPolicy = AccessPolicy.public(),
                embedding = embeddingModel.embedDeterministically(contextualProse).values,
            )
            val neighborProse = "The verification owner signs the completed change record."
            val proseNeighborChunk = KnowledgeChunk(
                id = proseNeighborChunkId,
                documentId = proseDocumentId,
                sourceId = sourceId,
                projectIds = setOf(projectId),
                ordinal = 1,
                content = neighborProse,
                contextualText = "Operations handbook\n\n$neighborProse",
                headingPath = listOf("Operations", "Verification"),
                lineStart = 2,
                lineEnd = 2,
                charStart = prose.length + 1,
                charEnd = prose.length + 1 + neighborProse.length,
                tokenCount = 8,
                authority = Authority.AUTHORITATIVE,
                accessPolicy = AccessPolicy.public(),
                embedding = embeddingModel.embedDeterministically(neighborProse).values,
            )
            val projectionText = "NormalizedProjectionSentinel distilled deployment rollback summary."
            val proseProjectionChunk = KnowledgeChunk(
                id = proseProjectionChunkId,
                documentId = proseDocumentId,
                sourceId = sourceId,
                projectIds = setOf(projectId),
                ordinal = 2,
                content = projectionText,
                contextualText = projectionText,
                charStart = 0,
                charEnd = projectionText.length,
                tokenCount = 6,
                metadata = mapOf(
                    SOURCE_RANGE_METADATA_KEY to SOURCE_RANGE_DERIVED,
                    EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY to proseChunkId,
                ),
                authority = Authority.AUTHORITATIVE,
                accessPolicy = AccessPolicy.public(),
                // Match the anchor vector exactly so the semantic result proves
                // duplicate projections collapse to one source-backed score.
                embedding = embeddingModel.embedDeterministically(contextualProse).values,
            )
            repository.upsertDocuments(
                listOf(proseDocument, codeDocument),
                listOf(proseChunk, proseNeighborChunk, proseProjectionChunk),
            )
            insertCodeChunk(database.dataSource.connection, codeChunkId, sourceId, codeDocumentId, code)

            val documentQuery = DocumentQuery(
                text = "deployment rollback",
                limit = 1,
                offset = 1,
            )
            assertEquals(2, repository.countDocuments(documentQuery, owner))
            assertEquals(
                listOf(proseDocumentId),
                repository.listDocuments(documentQuery, owner).map { it.id },
            )
            assertEquals(
                1,
                repository.countDocuments(documentQuery.copy(kind = DocumentKind.MARKDOWN), owner),
            )
            assertEquals(0, repository.countDocuments(documentQuery, outsider))
            assertEquals(0, repository.countDocuments(documentQuery, blockedOwner))
            assertTrue(repository.listDocuments(documentQuery.copy(offset = 0), blockedOwner).isEmpty())
            assertEquals(1, repository.countDocuments(documentQuery, codeDeniedOwner))
            assertEquals(
                listOf(proseDocumentId),
                repository.listDocuments(documentQuery.copy(offset = 0), codeDeniedOwner).map { it.id },
            )
            assertEquals(2, repository.countDocuments(documentQuery, maintenance))
            assertEquals(
                listOf(codeDocumentId, proseDocumentId),
                repository.listDocuments(documentQuery.copy(offset = 0, limit = 2), maintenance).map { it.id },
            )
            assertEquals(0, repository.countDocuments(documentQuery, spoofedMaintenance))
            assertTrue(repository.listDocuments(documentQuery.copy(offset = 0), spoofedMaintenance).isEmpty())
            val projectDocumentQuery = documentQuery.copy(
                scope = KnowledgeScope(ScopeType.PROJECT, projectId),
                offset = 0,
            )
            assertEquals(1, repository.countDocuments(projectDocumentQuery, owner))
            assertEquals(
                listOf(proseDocumentId),
                repository.listDocuments(projectDocumentQuery, owner).map { it.id },
            )
            assertEquals(0, repository.countDocuments(projectDocumentQuery, projectDeniedOwner))
            assertTrue(repository.listDocuments(projectDocumentQuery, projectDeniedOwner).isEmpty())
            assertEquals(1, repository.countDocuments(projectDocumentQuery, maintenance))
            assertEquals(0, repository.countDocuments(projectDocumentQuery, spoofedMaintenance))
            assertEquals(
                2,
                repository.countDocuments(
                    documentQuery.copy(scope = KnowledgeScope(ScopeType.SOURCE, sourceId)),
                    owner,
                ),
            )
            assertEquals(
                1,
                repository.countDocuments(
                    documentQuery.copy(scope = KnowledgeScope(ScopeType.DOCUMENT, proseDocumentId)),
                    owner,
                ),
            )
            assertEquals(1, repository.countDocuments(documentQuery.copy(text = "  runbookcode  "), owner))
            assertEquals(1, repository.countDocuments(documentQuery.copy(text = "%"), owner))
            assertEquals(0, repository.countDocuments(documentQuery.copy(text = "_"), owner))
            val unicodeQuery = documentQuery.copy(text = "f\u0131le", offset = 0, limit = 2)
            assertEquals(2, repository.countDocuments(unicodeQuery, owner))
            assertEquals(
                listOf(codeDocumentId, proseDocumentId),
                repository.listDocuments(unicodeQuery, owner).map { it.id },
            )
            assertEquals(mapOf(sourceId to 2), repository.documentCountsBySource(owner))
            assertEquals(mapOf(sourceId to 1), repository.documentCountsBySource(codeDeniedOwner))
            assertEquals(emptyMap(), repository.documentCountsBySource(outsider))
            assertEquals(emptyMap(), repository.documentCountsBySource(administrator))
            assertEquals(emptyMap(), repository.documentCountsBySource(blockedOwner))
            assertEquals(emptyMap(), repository.documentCountsBySource(spoofedMaintenance))
            assertEquals(mapOf(sourceId to 2), repository.documentCountsBySource(maintenance))

            val filters = SearchFilters(projectIds = setOf(projectId))
            val evidence = repository.evidenceByChunkIds(listOf(codeChunkId, proseChunkId), filters, owner)
            assertEquals(listOf(codeChunkId, proseChunkId), evidence.map { it.chunk.id })
            assertTrue(repository.evidenceByChunkIds(listOf(proseChunkId, codeChunkId), filters, outsider).isEmpty())
            assertTrue(repository.evidenceByChunkIds(listOf(proseChunkId, codeChunkId), filters, administrator).isEmpty())
            assertTrue(repository.evidenceByChunkIds(listOf(proseChunkId, codeChunkId), filters, blockedOwner).isEmpty())
            assertEquals(
                listOf(proseChunkId),
                repository.evidenceByChunkIds(
                    listOf(proseChunkId, codeChunkId),
                    filters,
                    codeDeniedOwner,
                ).map { it.chunk.id },
            )
            assertEquals(
                listOf(proseChunkId),
                repository.evidenceByChunkIds(
                    listOf(proseChunkId, codeChunkId),
                    filters.copy(documentIds = setOf(proseDocumentId)),
                    owner,
                ).map { it.chunk.id },
            )
            assertNull(repository.getSource(sourceId, outsider))
            assertEquals(Authority.OFFICIAL, assertNotNull(repository.getSource(sourceId, owner)).authority)
            assertEquals(
                setOf(proseChunkId, codeChunkId),
                repository.evidenceByChunkIds(
                    listOf(proseChunkId, codeChunkId),
                    filters,
                    maintenance,
                ).mapTo(mutableSetOf()) { it.chunk.id },
            )

            val search = SearchRequest(
                query = "deployment rollback",
                filters = filters,
                limit = 5,
                candidateLimit = 10,
                includeNeighborContext = false,
            )
            val lexical = RepositoryLexicalChannel(repository).search(search, owner)
            assertEquals(setOf(proseChunkId, codeChunkId), lexical.candidates.mapTo(mutableSetOf()) { it.evidence.chunk.id })
            assertTrue(RepositoryLexicalChannel(repository).search(search, outsider).candidates.isEmpty())
            assertEquals(
                listOf(proseChunkId),
                RepositoryLexicalChannel(repository).search(search, codeDeniedOwner)
                    .candidates.map { it.evidence.chunk.id },
            )
            assertEquals(
                listOf(codeChunkId),
                repository.lexicalEvidence(
                    query = "deployment rollback",
                    filters = filters.copy(
                        documentIds = setOf(codeDocumentId),
                        documentKinds = setOf(DocumentKind.CODE),
                        languages = setOf("KOTLIN"),
                    ),
                    limit = 1,
                    principal = owner,
                ).map { it.evidence.chunk.id },
            )
            assertEquals(1, repository.lexicalEvidence("deployment rollback", filters, 1, owner).size)
            assertTrue(
                repository.lexicalEvidence("NormalizedProjectionSentinel", filters, 10, owner).isEmpty(),
            )
            assertTrue(
                repository.evidenceByChunkIds(listOf(proseProjectionChunkId), filters, owner).isEmpty(),
            )

            val semantic = RepositorySemanticChannel(repository, embeddingModel).search(search, owner)
            assertEquals(proseChunkId, semantic.candidates.first().evidence.chunk.id)
            val expectedSemanticScore = embeddingModel.embedDeterministically(search.query)
                .cosineSimilarity(embeddingModel.embedDeterministically(contextualProse))
            assertEquals(expectedSemanticScore, semantic.candidates.first().nativeScore, absoluteTolerance = 0.001)
            assertTrue(semantic.candidates.first().nativeScore > 0.0)
            val anchoredSemantic = repository.semanticEvidence(
                queryEmbedding = embeddingModel.embedDeterministically(contextualProse).values,
                filters = filters,
                limit = 10,
                principal = owner,
            ).filter { it.evidence.chunk.id == proseChunkId }
            assertEquals(1, anchoredSemantic.size)
            assertEquals(prose, anchoredSemantic.single().evidence.chunk.content)
            assertEquals(1.0, anchoredSemantic.single().score, absoluteTolerance = 0.001)
            assertEquals(
                listOf(proseChunkId, proseNeighborChunkId),
                repository.neighbors(proseDocumentId, ordinal = 0, radius = 1, principal = owner)
                    .map { it.chunk.id },
            )
            assertEquals(
                listOf(proseChunkId, proseNeighborChunkId),
                repository.neighbors(proseDocumentId, ordinal = 0, radius = 5, principal = owner)
                    .map { it.chunk.id },
            )

            assertStoredVectorDimensions(database.dataSource.connection, proseChunkId, codeChunkId)

            val duplicateExternalId = "atomic-duplicate-$suffix.md"
            val firstAtomicDocument = proseDocument.copy(
                id = "atomic-first-$suffix",
                externalId = duplicateExternalId,
                title = "Atomic first",
            )
            val secondAtomicDocument = proseDocument.copy(
                id = "atomic-second-$suffix",
                externalId = duplicateExternalId,
                title = "Atomic second",
            )
            val persistedSource = assertNotNull(repository.getSource(sourceId, maintenance))
            assertFailsWith<Exception> {
                repository.commitIngestion(
                    source = persistedSource.copy(name = "Partial source update must roll back"),
                    documents = listOf(firstAtomicDocument, secondAtomicDocument),
                    chunks = emptyList(),
                    tombstonedDocumentIds = setOf(proseDocumentId),
                    delegatedIndexReceipts = emptyList(),
                )
            }
            assertEquals("Integration source", repository.getSource(sourceId, maintenance)?.name)
            assertNull(repository.getDocument(firstAtomicDocument.id, maintenance))
            assertNotNull(repository.getDocument(proseDocumentId, maintenance))

            repository.tombstoneDocuments(sourceId, setOf(proseDocumentId, codeDocumentId))
            assertNull(repository.getDocument(proseDocumentId, maintenance))
            assertNull(repository.getDocument(codeDocumentId, maintenance))
            assertEquals(0, repository.countDocuments(DocumentQuery(), maintenance))
            assertTrue(repository.listDocuments(DocumentQuery(), maintenance).isEmpty())
            assertEquals(emptyMap(), repository.documentCountsBySource(maintenance))
            assertEquals(0, countChunks(database.dataSource.connection, "chunks", proseDocumentId))
            assertEquals(0, countChunks(database.dataSource.connection, "code_chunks", codeDocumentId))
        } finally {
            runCatching { deleteFixtures(database.dataSource.connection, sourceId, projectId) }
            database.close()
        }
    }

    private fun testDatabaseSettings() = DatabaseSettings(
        jdbcUrl = requireNotNull(System.getenv("KNOWLEDGE_TEST_DATABASE_URL")) {
            "KNOWLEDGE_TEST_DATABASE_URL is required when PostgreSQL integration tests are enabled"
        },
        username = System.getenv("KNOWLEDGE_TEST_DATABASE_USER") ?: "knowledge",
        password = System.getenv("KNOWLEDGE_TEST_DATABASE_PASSWORD") ?: "knowledge",
        maximumPoolSize = 3,
    )

    private class LegacyUntrackedEmbeddingModel(
        private val delegate: HashEmbeddingModel = HashEmbeddingModel(),
    ) : EmbeddingModel {
        override val name = "legacy-prose-untracked"
        override val dimensions = delegate.dimensions
        override val revision = "legacy-unpinned"
        override val generation = "legacy-prose-untracked@legacy-unpinned:prose:3072"
        override val documentInputContract = "legacy-untracked-document-v1"
        override val queryInputContract = "legacy-untracked-query-v1"

        override suspend fun embed(inputs: List<String>): List<EmbeddingVector> =
            inputs.map(::embedDeterministically)

        fun embedDeterministically(input: String): EmbeddingVector {
            val values = delegate.embedDeterministically(input).values
            return EmbeddingVector(values, name, generation, revision)
        }
    }

    private fun assertMigrationAndVectorSchema(connection: Connection) = connection.use {
        val migrationCount = it.createStatement().use { statement ->
            statement.executeQuery("SELECT count(*) FROM flyway_schema_history WHERE success").use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
        assertTrue(migrationCount >= 1)
        assertEquals("halfvec(3072)", columnType(it, "chunks"))
        assertEquals("vector(384)", columnType(it, "code_chunks"))
        val vectorVersion = it.createStatement().use { statement ->
            statement.executeQuery("SELECT extversion FROM pg_extension WHERE extname = 'vector'").use { rows ->
                assertTrue(rows.next())
                rows.getString(1)
            }
        }
        assertTrue(vectorVersion.isNotBlank())
    }

    private fun columnType(connection: Connection, table: String): String =
        connection.prepareStatement(
            """
            SELECT format_type(attribute.atttypid, attribute.atttypmod)
            FROM pg_attribute AS attribute
            WHERE attribute.attrelid = ?::regclass
              AND attribute.attname = 'embedding'
              AND NOT attribute.attisdropped
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, table)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                rows.getString(1)
            }
        }

    private fun countChunks(connection: Connection, table: String, documentId: String): Int =
        connection.use {
            it.prepareStatement("SELECT count(*) FROM $table WHERE document_id = ?").use { statement ->
                statement.setString(1, documentId)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    rows.getInt(1)
                }
            }
        }

    private fun insertCodeChunk(
        connection: Connection,
        chunkId: String,
        sourceId: String,
        documentId: String,
        content: String,
    ) = connection.use {
        val vector = List(384) { index -> if (index == 0) 1.0f else 0.0f }
            .joinToString(prefix = "[", postfix = "]")
        it.prepareStatement(
            """
            INSERT INTO code_chunks (
                id, source_id, document_id, filename, language, content,
                start_line, end_line, content_hash, embedding, metadata
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::vector, '{}'::jsonb)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, chunkId)
            statement.setString(2, sourceId)
            statement.setString(3, documentId)
            statement.setString(4, "src/Rollback.kt")
            statement.setString(5, "kotlin")
            statement.setString(6, content)
            statement.setInt(7, 1)
            statement.setInt(8, 2)
            statement.setString(9, "code-vector-smoke")
            statement.setString(10, vector)
            statement.executeUpdate()
        }
    }

    private fun assertStoredVectorDimensions(
        connection: Connection,
        proseChunkId: String,
        codeChunkId: String,
    ) = connection.use {
        it.prepareStatement(
            """
            SELECT
                (SELECT vector_dims(embedding) FROM chunks WHERE id = ?) AS prose_dimensions,
                (SELECT vector_dims(embedding) FROM code_chunks WHERE id = ?) AS code_dimensions,
                (SELECT embedding <=> embedding FROM chunks WHERE id = ?) AS prose_self_distance,
                (SELECT embedding <=> embedding FROM code_chunks WHERE id = ?) AS code_self_distance
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, proseChunkId)
            statement.setString(2, codeChunkId)
            statement.setString(3, proseChunkId)
            statement.setString(4, codeChunkId)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                assertEquals(3_072, rows.getInt("prose_dimensions"))
                assertEquals(384, rows.getInt("code_dimensions"))
                assertTrue(rows.getDouble("prose_self_distance") <= 0.000_001)
                assertTrue(rows.getDouble("code_self_distance") <= 0.000_001)
            }
        }
    }

    private fun deleteFixtures(connection: Connection, sourceId: String, projectId: String) = connection.use {
        it.prepareStatement("DELETE FROM sources WHERE id = ?").use { statement ->
            statement.setString(1, sourceId)
            statement.executeUpdate()
        }
        it.prepareStatement("DELETE FROM projects WHERE id = ?").use { statement ->
            statement.setString(1, projectId)
            statement.executeUpdate()
        }
    }
}

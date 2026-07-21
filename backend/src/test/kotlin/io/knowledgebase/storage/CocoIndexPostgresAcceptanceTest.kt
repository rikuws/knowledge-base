package io.knowledgebase.storage

import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.ingestion.CocoIndexProcessConfig
import io.knowledgebase.ingestion.CocoIndexRequest
import io.knowledgebase.ingestion.JsonStdinCocoIndexRunner
import io.knowledgebase.ingestion.JvmCocoIndexProcessTransport
import io.knowledgebase.ingestion.CocoIndexWorkerException
import io.knowledgebase.model.Authority
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SearchFilters
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.AclEffect
import io.knowledgebase.security.AclEntry
import io.knowledgebase.security.DefaultAccessControl
import io.knowledgebase.security.Permission
import io.knowledgebase.security.PrincipalKind
import io.knowledgebase.security.RequestPrincipal
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir

/**
 * Cross-language acceptance test for the production repository-code path:
 * Kotlin request -> CocoIndex incremental stage -> Kotlin atomic promotion ->
 * PostgreSQL/pgvector -> permission-filtered retrieval.
 */
@EnabledIfEnvironmentVariable(
    named = "KNOWLEDGE_COCOINDEX_ACCEPTANCE",
    matches = "(?i)true|1|yes",
)
class CocoIndexPostgresAcceptanceTest {
    @TempDir
    lateinit var repositoryRoot: Path

    @TempDir
    lateinit var cocoIndexStateRoot: Path

    @Test
    fun `CocoIndex stages code that Kotlin promotes and protects`() = runBlocking<Unit> {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(16)
        val projectId = "coco-project-$suffix"
        val sourceId = "coco_source_$suffix"
        val ownerId = "coco-owner-$suffix"
        val sourceKey = ConnectorDigests.sha256(sourceId).take(16)
        val codeTarget = "coco_code_$sourceKey"
        val documentTarget = "coco_document_$sourceKey"
        val database = Database(testDatabaseSettings())
        val repository = PostgresKnowledgeRepository(database, DefaultAccessControl())

        try {
            repository.initialize()
            val owner = RequestPrincipal(userId = ownerId)
            val outsider = RequestPrincipal(userId = "coco-outsider-$suffix")
            val sourcePolicy = AccessPolicy(
                entries = listOf(
                    AclEntry(AclEffect.ALLOW, PrincipalKind.USER, ownerId, Permission.READ),
                    AclEntry(AclEffect.ALLOW, PrincipalKind.USER, ownerId, Permission.MANAGE),
                ),
            )
            repository.upsertProject(
                KnowledgeProject(
                    id = projectId,
                    slug = "coco-$suffix",
                    name = "CocoIndex acceptance $suffix",
                    accessPolicy = AccessPolicy.public(),
                ),
            )
            val source = KnowledgeSource(
                id = sourceId,
                name = "CocoIndex acceptance repository",
                type = SourceType.REPOSITORY,
                projectIds = setOf(projectId),
                authority = Authority.AUTHORITATIVE,
                accessPolicy = sourcePolicy,
            )
            repository.upsertSource(source)

            val sourceDirectory = Files.createDirectories(repositoryRoot.resolve("src"))
            val code = buildString {
                appendLine("package acceptance")
                appendLine("// The deliberately unique term is used by bounded lexical retrieval.")
                repeat(40) { index ->
                    appendLine("fun guardedRollbackSequence$index(): String = \"rollback-sequence-$index\"")
                }
            }
            Files.writeString(sourceDirectory.resolve("Rollback.kt"), code)
            Files.write(
                sourceDirectory.resolve("OversizedGenerated.kt"),
                ByteArray(2 * 1024 * 1024 + 1) { 'x'.code.toByte() },
            )

            val request = CocoIndexRequest(
                operationId = "acceptance_$suffix",
                sourceId = sourceId,
                projectIds = setOf(projectId),
                canonicalRoot = repositoryRoot.toRealPath().toString(),
            )
            val initialResult = runWithSafeDiagnostic(
                runner(cocoIndexStateRoot.resolve("initial.db")),
                request,
                "initial",
            )
            assertEquals(1, initialResult.indexedDocumentCount)
            assertTrue(initialResult.indexedChunkCount > 0)
            assertEquals(listOf("oversized_code_files_skipped:1"), initialResult.warnings)

            // Relocating or restoring local CocoIndex state must recover the
            // worker-owned staging pair without touching reader-facing tables.
            val relocatedState = cocoIndexStateRoot.resolve("relocated.db")
            val relocatedResult = runWithSafeDiagnostic(
                runner(relocatedState),
                request,
                "relocated",
            )
            assertEquals(1, relocatedResult.indexedDocumentCount)
            assertTrue(relocatedResult.indexedChunkCount > 0)
            assertEquals(listOf("oversized_code_files_skipped:1"), relocatedResult.warnings)

            database.dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DROP TABLE IF EXISTS \"$codeTarget\", \"$documentTarget\"")
                }
            }
            val result = runWithSafeDiagnostic(
                runner(relocatedState),
                request,
                "missing-targets",
            )
            assertEquals(1, result.indexedDocumentCount)
            assertTrue(result.indexedChunkCount > 0)
            assertEquals(listOf("oversized_code_files_skipped:1"), result.warnings)
            assertTrue(result.targetRevision?.matches(Regex("[a-f0-9]{64}")) == true)
            assertEquals(GRANITE_MODEL, result.embeddingModel)
            assertEquals(GRANITE_REVISION, result.embeddingRevision)
            assertEquals(GRANITE_CODE_GENERATION, result.embeddingGeneration)
            assertEquals("document", result.embeddingRole)
            assertEquals(384, result.embeddingDimensions)
            assertEquals("granite-retrieval-document-v1", result.embeddingInputContract)

            repository.commitIngestion(
                source = source,
                documents = emptyList(),
                chunks = emptyList(),
                tombstonedDocumentIds = emptySet(),
                delegatedIndexReceipts = listOf(result.toReceipt(request)),
            )

            val filters = SearchFilters(
                projectIds = setOf(projectId),
                sourceIds = setOf(sourceId),
                documentKinds = setOf(DocumentKind.CODE),
            )
            val ownerHits = repository.lexicalEvidence(
                query = "guardedRollbackSequence0",
                filters = filters,
                limit = 20,
                principal = owner,
            )
            assertTrue(ownerHits.isNotEmpty())
            assertTrue(ownerHits.all { it.evidence.source.id == sourceId })
            assertTrue(ownerHits.all { it.evidence.document.kind == DocumentKind.CODE })
            database.dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """
                    SELECT vector_dims(granite.embedding) AS granite_dimensions,
                           legacy.embedding IS NULL AS legacy_is_null,
                           generation.status AS generation_status
                    FROM code_chunks AS legacy
                    JOIN code_chunk_embeddings AS granite
                      ON granite.code_chunk_id = legacy.id
                     AND granite.generation_id = ?
                    JOIN embedding_generations AS generation
                      ON generation.id = granite.generation_id
                    WHERE legacy.source_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, GRANITE_CODE_GENERATION)
                    statement.setString(2, sourceId)
                    statement.executeQuery().use { rows ->
                        assertTrue(rows.next())
                        assertEquals(384, rows.getInt("granite_dimensions"))
                        assertTrue(rows.getBoolean("legacy_is_null"))
                        assertEquals("active", rows.getString("generation_status"))
                    }
                }
            }
            assertTrue(
                repository.lexicalEvidence(
                    query = "guardedRollbackSequence0",
                    filters = filters,
                    limit = 20,
                    principal = outsider,
                ).isEmpty(),
            )
            assertNotNull(repository.getDocument(ownerHits.first().evidence.document.id, owner))
        } finally {
            runCatching {
                database.dataSource.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute("DROP TABLE IF EXISTS \"$codeTarget\"")
                        statement.execute("DROP TABLE IF EXISTS \"$documentTarget\"")
                    }
                    connection.prepareStatement("DELETE FROM sources WHERE id = ?").use { statement ->
                        statement.setString(1, sourceId)
                        statement.executeUpdate()
                    }
                    connection.prepareStatement("DELETE FROM projects WHERE id = ?").use { statement ->
                        statement.setString(1, projectId)
                        statement.executeUpdate()
                    }
                }
            }
            database.close()
        }
    }

    private fun testDatabaseSettings() = DatabaseSettings(
        jdbcUrl = requireNotNull(System.getenv("KNOWLEDGE_TEST_DATABASE_URL")) {
            "KNOWLEDGE_TEST_DATABASE_URL is required for CocoIndex acceptance"
        },
        username = System.getenv("KNOWLEDGE_TEST_DATABASE_USER") ?: "knowledge",
        password = System.getenv("KNOWLEDGE_TEST_DATABASE_PASSWORD") ?: "knowledge",
        maximumPoolSize = 3,
    )

    private fun runner(stateDatabase: Path) = JsonStdinCocoIndexRunner(
        CocoIndexProcessConfig(
            command = listOf(
                System.getenv("KNOWLEDGE_COCOINDEX_TEST_EXECUTABLE")
                    ?: "knowledge-code-indexer",
                "sync",
            ),
            workingDirectory = indexerDirectory(),
        ),
        process = JvmCocoIndexProcessTransport(
            parentEnvironment = System.getenv() +
                ("COCOINDEX_DB" to stateDatabase.toAbsolutePath().normalize().toString()),
        ),
    )

    private suspend fun runWithSafeDiagnostic(
        runner: JsonStdinCocoIndexRunner,
        request: CocoIndexRequest,
        phase: String,
    ) = try {
        runner.run(request)
    } catch (failure: CocoIndexWorkerException) {
        throw AssertionError(
            "CocoIndex acceptance failed phase=$phase failureCode=${failure.workerFailureType}",
            failure,
        )
    }

    private fun indexerDirectory(): Path {
        val configured = System.getenv("KNOWLEDGE_INDEXER_DIRECTORY")
        val candidate = configured?.let(Path::of)
            ?: Path.of(System.getProperty("user.dir")).resolve("../indexer")
        return candidate.toAbsolutePath().normalize().also {
            require(Files.isDirectory(it)) { "CocoIndex worker directory does not exist: $it" }
        }
    }

    private companion object {
        const val GRANITE_MODEL = "ibm-granite/granite-embedding-311m-multilingual-r2"
        const val GRANITE_REVISION = "44399559930365213510b1ee2eb15ded83374f0e"
        const val GRANITE_CODE_GENERATION = "$GRANITE_MODEL@$GRANITE_REVISION:code:384"
    }
}

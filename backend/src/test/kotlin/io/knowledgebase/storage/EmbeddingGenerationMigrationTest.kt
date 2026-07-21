package io.knowledgebase.storage

import java.sql.Connection
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(
    named = "KNOWLEDGE_POSTGRES_INTEGRATION",
    matches = "(?i)true|1|yes",
)
class EmbeddingGenerationMigrationTest {
    @Test
    fun `Flyway installs isolated pinned Granite vector spaces without replacing legacy vectors`() = runBlocking<Unit> {
        val database = Database(testDatabaseSettings())
        try {
            database.migrate()
            database.dataSource.connection.use { connection ->
                assertEquals("halfvec(3072)", columnType(connection, "chunks", "embedding"))
                assertEquals("boolean", columnType(connection, "chunks", "semantic_indexable"))
                assertTrue(isStoredGenerated(connection, "chunks", "semantic_indexable"))
                assertEquals("vector(384)", columnType(connection, "code_chunks", "embedding"))
                assertEquals("vector(768)", columnType(connection, "prose_chunk_embeddings", "embedding"))
                assertEquals("vector(384)", columnType(connection, "code_chunk_embeddings", "embedding"))

                assertGeneration(
                    connection = connection,
                    generationId = PROSE_GENERATION,
                    corpus = "prose",
                    dimensions = 768,
                    provider = "hugging-face",
                    model = MODEL,
                    revision = REVISION,
                    revisionPinned = true,
                    inputContract = "granite-retrieval-document-v1",
                    storageProjection = "prose_chunk_embeddings",
                    status = "building",
                )
                assertGeneration(
                    connection = connection,
                    generationId = CODE_GENERATION,
                    corpus = "code",
                    dimensions = 384,
                    provider = "hugging-face",
                    model = MODEL,
                    revision = REVISION,
                    revisionPinned = true,
                    inputContract = "granite-retrieval-document-v1",
                    storageProjection = "code_chunk_embeddings",
                    status = "building",
                )
                assertGeneration(
                    connection = connection,
                    generationId = LEGACY_PROSE_GENERATION,
                    corpus = "prose",
                    dimensions = 3_072,
                    provider = "legacy-untracked",
                    model = "legacy-prose-untracked",
                    revision = "legacy-unpinned",
                    revisionPinned = false,
                    inputContract = "legacy-untracked-document-v1",
                    storageProjection = "chunks.embedding",
                    status = "active",
                )
                assertGeneration(
                    connection = connection,
                    generationId = LEGACY_CODE_GENERATION,
                    corpus = "code",
                    dimensions = 384,
                    provider = "legacy-hugging-face",
                    model = "sentence-transformers/all-MiniLM-L6-v2",
                    revision = "legacy-unpinned",
                    revisionPinned = false,
                    inputContract = "sentence-transformers-document-v1",
                    storageProjection = "code_chunks.embedding",
                    status = "active",
                )
                assertEquals(
                    setOf("code", "prose"),
                    connection.createStatement().use { statement ->
                        statement.executeQuery(
                            "SELECT corpus FROM embedding_generation_coverage ORDER BY corpus",
                        ).use { rows ->
                            buildSet { while (rows.next()) add(rows.getString("corpus")) }
                        }
                    },
                )

                assertTrue(isPartitionedByGeneration(connection, "prose_chunk_embeddings"))
                assertTrue(isPartitionedByGeneration(connection, "code_chunk_embeddings"))
                listOf(
                    "require_active_prose_chunk_embedding()",
                    "prevent_active_prose_embedding_removal()",
                    "embedding_generation_eligible_chunks(text)",
                    "embedding_generation_missing_chunks(text)",
                ).forEach { signature ->
                    assertTrue(
                        "semantic_indexable" in functionDefinition(connection, signature),
                        "$signature must exclude lexical-only chunks",
                    )
                }
                assertHnswIndexIsGenerationLocal(connection, "prose_chunk_embeddings_granite_r2_v1")
                assertHnswIndexIsGenerationLocal(connection, "code_chunk_embeddings_granite_r2_v1")
                assertEquals(
                    "activate_embedding_generation(text)",
                    connection.createStatement().use { statement ->
                        statement.executeQuery(
                            "SELECT 'activate_embedding_generation(text)'::regprocedure::text",
                        ).use { rows ->
                            assertTrue(rows.next())
                            rows.getString(1)
                        }
                    },
                )

                connection.autoCommit = false
                try {
                    assertFailsWith<SQLException> {
                        connection.prepareStatement(
                            "UPDATE embedding_generations SET revision = ? WHERE id = ?",
                        ).use { statement ->
                            statement.setString(1, "0000000000000000000000000000000000000000")
                            statement.setString(2, PROSE_GENERATION)
                            statement.executeUpdate()
                        }
                    }
                } finally {
                    connection.rollback()
                    connection.autoCommit = true
                }
            }
        } finally {
            database.close()
        }
    }

    private fun testDatabaseSettings() = DatabaseSettings(
        jdbcUrl = requireNotNull(System.getenv("KNOWLEDGE_TEST_DATABASE_URL")) {
            "KNOWLEDGE_TEST_DATABASE_URL is required when PostgreSQL integration tests are enabled"
        },
        username = System.getenv("KNOWLEDGE_TEST_DATABASE_USER") ?: "knowledge",
        password = System.getenv("KNOWLEDGE_TEST_DATABASE_PASSWORD") ?: "knowledge",
        maximumPoolSize = 2,
    )

    private fun columnType(connection: Connection, table: String, column: String): String =
        connection.prepareStatement(
            """
            SELECT format_type(attribute.atttypid, attribute.atttypmod)
            FROM pg_attribute AS attribute
            WHERE attribute.attrelid = ?::regclass
              AND attribute.attname = ?
              AND NOT attribute.attisdropped
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, table)
            statement.setString(2, column)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                rows.getString(1)
            }
        }

    private fun isStoredGenerated(connection: Connection, table: String, column: String): Boolean =
        connection.prepareStatement(
            """
            SELECT attribute.attgenerated = 's'
            FROM pg_attribute AS attribute
            WHERE attribute.attrelid = ?::regclass
              AND attribute.attname = ?
              AND NOT attribute.attisdropped
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, table)
            statement.setString(2, column)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                rows.getBoolean(1)
            }
        }

    private fun functionDefinition(connection: Connection, signature: String): String =
        connection.prepareStatement("SELECT pg_get_functiondef(?::regprocedure)").use { statement ->
            statement.setString(1, signature)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                rows.getString(1)
            }
        }

    private fun assertGeneration(
        connection: Connection,
        generationId: String,
        corpus: String,
        dimensions: Int,
        provider: String,
        model: String,
        revision: String,
        revisionPinned: Boolean,
        inputContract: String,
        storageProjection: String,
        status: String,
    ) {
        connection.prepareStatement(
            """
            SELECT corpus, provider, model, revision, revision_pinned, dimensions,
                   distance_metric, input_contract, storage_projection, status
            FROM embedding_generations
            WHERE id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, generationId)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                assertEquals(corpus, rows.getString("corpus"))
                assertEquals(provider, rows.getString("provider"))
                assertEquals(model, rows.getString("model"))
                assertEquals(revision, rows.getString("revision"))
                assertEquals(revisionPinned, rows.getBoolean("revision_pinned"))
                assertEquals(dimensions, rows.getInt("dimensions"))
                assertEquals("cosine", rows.getString("distance_metric"))
                assertEquals(inputContract, rows.getString("input_contract"))
                assertEquals(storageProjection, rows.getString("storage_projection"))
                assertEquals(status, rows.getString("status"))
            }
        }
    }

    private fun isPartitionedByGeneration(connection: Connection, table: String): Boolean =
        connection.prepareStatement(
            """
            SELECT partitioned_attribute.attname
            FROM pg_partitioned_table AS partitioned
            JOIN pg_attribute AS partitioned_attribute
              ON partitioned_attribute.attrelid = partitioned.partrelid
             AND partitioned_attribute.attnum = ANY (partitioned.partattrs)
            WHERE partitioned.partrelid = ?::regclass
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, table)
            statement.executeQuery().use { rows ->
                rows.next() && rows.getString("attname") == "generation_id"
            }
        }

    private fun assertHnswIndexIsGenerationLocal(connection: Connection, partition: String) {
        val indexDefinitions = connection.prepareStatement(
            "SELECT indexdef FROM pg_indexes WHERE tablename = ?",
        ).use { statement ->
            statement.setString(1, partition)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.getString("indexdef")) }
            }
        }
        assertTrue(indexDefinitions.any { "USING hnsw" in it && "vector_cosine_ops" in it })
    }

    private companion object {
        const val MODEL = "ibm-granite/granite-embedding-311m-multilingual-r2"
        const val REVISION = "44399559930365213510b1ee2eb15ded83374f0e"
        const val PROSE_GENERATION = "$MODEL@$REVISION:prose:768"
        const val CODE_GENERATION = "$MODEL@$REVISION:code:384"
        const val LEGACY_PROSE_GENERATION =
            "legacy-prose-untracked@legacy-unpinned:prose:3072"
        const val LEGACY_CODE_GENERATION =
            "sentence-transformers/all-MiniLM-L6-v2@legacy-unpinned:code:384"
    }
}

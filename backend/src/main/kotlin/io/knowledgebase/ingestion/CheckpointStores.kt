package io.knowledgebase.ingestion

import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.storage.Database
import io.knowledgebase.storage.withConnection
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class InMemoryConnectorCheckpointStore : ConnectorCheckpointStore {
    private val values = ConcurrentHashMap<String, ConnectorCheckpoint>()

    override suspend fun get(sourceId: String): ConnectorCheckpoint? = values[sourceId]

    override suspend fun put(sourceId: String, checkpoint: ConnectorCheckpoint) {
        values[sourceId] = checkpoint
    }
}

class PostgresConnectorCheckpointStore(
    private val database: Database,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : ConnectorCheckpointStore {
    override suspend fun get(sourceId: String): ConnectorCheckpoint? =
        database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                "SELECT checkpoint::text FROM connector_checkpoints WHERE source_id = ?",
            ).use { statement ->
                statement.setString(1, sourceId)
                statement.executeQuery().use { rows ->
                    if (rows.next()) json.decodeFromString<ConnectorCheckpoint>(rows.getString(1)) else null
                }
            }
        }

    override suspend fun put(sourceId: String, checkpoint: ConnectorCheckpoint) {
        database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                """
                INSERT INTO connector_checkpoints (source_id, checkpoint)
                VALUES (?, ?::jsonb)
                ON CONFLICT (source_id) DO UPDATE SET
                    checkpoint = EXCLUDED.checkpoint, updated_at = now()
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, sourceId)
                statement.setString(2, json.encodeToString(checkpoint))
                statement.executeUpdate()
            }
        }
    }
}


package io.knowledgebase.audit

import io.knowledgebase.storage.Database
import io.knowledgebase.storage.withConnection
import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class AuditOutcome(val storageValue: String) {
    SUCCESS("success"),
    DENIED("denied"),
    FAILURE("failure"),
}

/**
 * Security-relevant operational metadata. Content, queries, evidence, and
 * credentials do not belong here; callers may use only the bounded keys below.
 */
data class AuditEvent(
    val occurredAt: Instant = Instant.now(),
    val principalId: String,
    val action: String,
    val resourceType: String,
    val resourceId: String? = null,
    val outcome: AuditOutcome,
    val requestId: String? = null,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(principalId.isNotBlank()) { "Audit principal id must not be blank" }
        require(action.matches(SAFE_NAME)) { "Invalid audit action" }
        require(resourceType.matches(SAFE_NAME)) { "Invalid audit resource type" }
        require(resourceId == null || resourceId.length <= MAX_IDENTIFIER_LENGTH) {
            "Audit resource id is too long"
        }
        require(requestId == null || requestId.matches(SAFE_REQUEST_ID)) { "Invalid audit request id" }
        require(metadata.keys.all(SAFE_METADATA_KEYS::contains)) { "Unsupported audit metadata key" }
        require(metadata.values.all { it.length <= MAX_METADATA_VALUE_LENGTH }) {
            "Audit metadata value is too long"
        }
    }

    companion object {
        private val SAFE_NAME = Regex("[a-z][a-z0-9_.-]{0,127}")
        private val SAFE_REQUEST_ID = Regex("[A-Za-z0-9._:-]{1,128}")
        private const val MAX_IDENTIFIER_LENGTH = 512
        private const val MAX_METADATA_VALUE_LENGTH = 256

        val SAFE_METADATA_KEYS: Set<String> = setOf(
            "citation_count",
            "document_count",
            "endpoint",
            "failure_type",
            "http_method",
            "http_status",
            "insufficient_evidence",
            "json_rpc_batch_size",
            "mcp_method",
            "mcp_tool",
            "notification",
            "project_count",
            "rating",
            "result_count",
            "scope_id",
            "scope_type",
            "source_count",
            "source_kind",
            "storage_mode",
            "sync_status",
        )
    }
}

fun interface AuditStore {
    suspend fun append(event: AuditEvent)
}

class InMemoryAuditStore : AuditStore {
    private val values = CopyOnWriteArrayList<AuditEvent>()

    override suspend fun append(event: AuditEvent) {
        values += event
    }

    fun snapshot(): List<AuditEvent> = values.toList()
}

class PostgresAuditStore(
    private val database: Database,
    private val json: Json = Json,
) : AuditStore {
    override suspend fun append(event: AuditEvent) {
        database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                """
                INSERT INTO audit_events (
                    occurred_at, principal_id, action, resource_type,
                    resource_id, outcome, request_id, metadata
                ) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """.trimIndent(),
            ).use { statement ->
                statement.setTimestamp(1, Timestamp.from(event.occurredAt))
                statement.setString(2, event.principalId)
                statement.setString(3, event.action)
                statement.setString(4, event.resourceType)
                statement.setString(5, event.resourceId)
                statement.setString(6, event.outcome.storageValue)
                statement.setString(7, event.requestId)
                statement.setString(8, json.encodeToString(event.metadata))
                statement.executeUpdate()
            }
        }
    }
}

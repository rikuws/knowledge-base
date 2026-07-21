package io.knowledgebase.audit

import java.time.Clock
import org.slf4j.LoggerFactory

/** Audit failures are surfaced to operators without leaking request content. */
class AuditRecorder(
    private val store: AuditStore,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun record(
        principalId: String,
        action: String,
        resourceType: String,
        resourceId: String? = null,
        outcome: AuditOutcome,
        requestId: String? = null,
        metadata: Map<String, String> = emptyMap(),
    ) {
        val safeRequestId = requestId?.takeIf(SAFE_REQUEST_ID::matches)
        try {
            val event = AuditEvent(
                occurredAt = clock.instant(),
                principalId = principalId.auditIdentifier("anonymous:*"),
                action = action,
                resourceType = resourceType,
                resourceId = resourceId?.auditIdentifier(null),
                outcome = outcome,
                requestId = safeRequestId,
                metadata = metadata.mapValues { (_, value) -> value.take(MAX_METADATA_VALUE_LENGTH) },
            )
            store.append(event)
        } catch (failure: Exception) {
            logger.warn(
                "Could not persist audit event action={} outcome={} requestId={} failureType={}",
                action.take(MAX_ACTION_LENGTH).replace(UNSAFE_LOG_VALUE, "_"),
                outcome.storageValue,
                safeRequestId,
                failure::class.simpleName,
            )
        }
    }

    private fun String.auditIdentifier(fallback: String?): String = trim()
        .take(MAX_IDENTIFIER_LENGTH)
        .ifBlank { fallback.orEmpty() }
        .ifBlank { "unknown" }

    companion object {
        private val logger = LoggerFactory.getLogger(AuditRecorder::class.java)
        private val SAFE_REQUEST_ID = Regex("[A-Za-z0-9._:-]{1,128}")
        private val UNSAFE_LOG_VALUE = Regex("[^a-zA-Z0-9_.-]")
        private const val MAX_IDENTIFIER_LENGTH = 512
        private const val MAX_METADATA_VALUE_LENGTH = 256
        private const val MAX_ACTION_LENGTH = 128
    }
}

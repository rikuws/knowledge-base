package io.knowledgebase.audit

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class AuditStoreTest {
    @Test
    fun `recorder persists bounded content-free event`() = runBlocking {
        val store = InMemoryAuditStore()
        val clock = Clock.fixed(Instant.parse("2026-07-18T12:00:00Z"), ZoneOffset.UTC)
        val recorder = AuditRecorder(store, clock)

        recorder.record(
            principalId = "user:alice",
            action = "search.execute",
            resourceType = "search",
            outcome = AuditOutcome.SUCCESS,
            requestId = "request-123",
            metadata = mapOf("result_count" to "7", "scope_type" to "project"),
        )

        val event = store.snapshot().single()
        assertEquals(Instant.parse("2026-07-18T12:00:00Z"), event.occurredAt)
        assertEquals("user:alice", event.principalId)
        assertEquals("search.execute", event.action)
        assertEquals("request-123", event.requestId)
        assertEquals(mapOf("result_count" to "7", "scope_type" to "project"), event.metadata)
    }

    @Test
    fun `unsafe request ids are discarded`() = runBlocking {
        val store = InMemoryAuditStore()

        AuditRecorder(store).record(
            principalId = "user:alice",
            action = "document.read",
            resourceType = "document",
            outcome = AuditOutcome.SUCCESS,
            requestId = "not safe because it contains spaces",
        )

        assertNull(store.snapshot().single().requestId)
    }

    @Test
    fun `event rejects metadata fields that could invite raw content`() {
        assertFailsWith<IllegalArgumentException> {
            AuditEvent(
                principalId = "user:alice",
                action = "answer.create",
                resourceType = "answer",
                outcome = AuditOutcome.SUCCESS,
                metadata = mapOf("question" to "sensitive question"),
            )
        }
    }
}

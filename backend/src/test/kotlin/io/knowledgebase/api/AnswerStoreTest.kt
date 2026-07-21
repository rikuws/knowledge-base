package io.knowledgebase.api

import io.knowledgebase.security.RequestPrincipal
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class AnswerStoreTest {
    @Test
    fun `persisted answer owner ids are principal-kind scoped`() {
        val user = RequestPrincipal(userId = "service:build-bot")
        val service = RequestPrincipal(serviceId = "build-bot")
        val anonymous = RequestPrincipal.Anonymous

        assertNotEquals(user.stableId(), service.stableId())
        assertNotEquals(user.stableId(), anonymous.stableId())
        assertNotEquals(service.stableId(), anonymous.stableId())
    }

    @Test
    fun `repository administrator cannot read or rate another principals answer`() = runBlocking {
        val store = InMemoryAnswerStore()
        val owner = RequestPrincipal(userId = "answer-owner")
        val administrator = RequestPrincipal(
            userId = "administrator",
            roleIds = setOf("knowledge-admin"),
        )
        val answer = AnswerView(
            id = "answer-owned",
            question = "What is private?",
            answerMarkdown = "Private answer content.",
            insufficientEvidence = false,
            scope = KnowledgeScopeView(),
            citations = emptyList(),
            followUps = emptyList(),
            createdAt = "2026-07-18T12:00:00Z",
            confidence = 0.8,
        )
        store.save(answer, owner)

        assertNotNull(store.get(answer.id, owner))
        assertNull(store.get(answer.id, administrator))
        assertFalse(store.feedback(answer.id, FeedbackRequest("helpful"), administrator))
    }
}

package io.knowledgebase.api

import io.knowledgebase.security.RequestPrincipal
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class PageStoreTest {
    @Test
    fun `pages are owner scoped and require an answer owned by the same principal`() = runBlocking {
        val answers = InMemoryAnswerStore()
        val pages = InMemoryPageStore(answers)
        val owner = RequestPrincipal(userId = "page-owner")
        val administrator = RequestPrincipal(
            userId = "administrator",
            roleIds = setOf("knowledge-admin"),
        )
        val answer = answer("answer-owned")
        val page = SavedPage(
            id = "page-owned",
            answerId = answer.id,
            title = "Owned page",
            createdAt = Instant.parse("2026-07-19T12:00:00Z"),
        )

        assertFalse(pages.save(page, owner))
        answers.save(answer, owner)
        assertFalse(pages.save(page, administrator))
        assertTrue(pages.save(page, owner))

        assertNotNull(pages.get(page.id, owner))
        assertNull(pages.get(page.id, administrator))
        assertEquals(listOf(page), pages.list(owner))
        assertTrue(pages.list(administrator).isEmpty())
    }

    private fun answer(id: String) = AnswerView(
        id = id,
        question = "What is private?",
        answerMarkdown = "Private grounded answer. [1]",
        insufficientEvidence = false,
        scope = KnowledgeScopeView(),
        citations = emptyList(),
        followUps = emptyList(),
        createdAt = "2026-07-19T12:00:00Z",
        confidence = 0.8,
    )
}

package io.knowledgebase.api

import io.knowledgebase.model.AnswerDetail
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.storage.Database
import io.knowledgebase.storage.DatabaseSettings
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(
    named = "KNOWLEDGE_POSTGRES_INTEGRATION",
    matches = "(?i)true|1|yes",
)
class PostgresPageStoreIntegrationTest {
    @Test
    fun `migration persists owner scoped page links to saved answers`() = runBlocking {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val answerId = "answer-page-$suffix"
        val pageId = "page-$suffix"
        val owner = RequestPrincipal(userId = "page-owner-$suffix")
        val outsider = RequestPrincipal(
            userId = "page-admin-$suffix",
            roleIds = setOf("knowledge-admin"),
        )
        val database = Database(testDatabaseSettings())
        try {
            database.migrate()
            val answers = PostgresAnswerStore(database)
            val pages = PostgresPageStore(database)
            answers.save(answer(answerId), owner)
            assertEquals(AnswerDetail.DETAILED, answers.get(answerId, owner)?.detail)
            val page = SavedPage(
                id = pageId,
                answerId = answerId,
                title = "Persisted page",
                createdAt = Instant.parse("2026-07-19T12:00:00Z"),
            )

            assertFalse(pages.save(page, outsider))
            assertTrue(pages.save(page, owner))
            assertNotNull(pages.get(pageId, owner))
            assertNull(pages.get(pageId, outsider))
            assertEquals(listOf(page), pages.list(owner))
            assertTrue(pages.list(outsider).isEmpty())
        } finally {
            runCatching {
                database.dataSource.connection.use { connection ->
                    connection.prepareStatement("DELETE FROM answers WHERE id = ?").use { statement ->
                        statement.setString(1, answerId)
                        statement.executeUpdate()
                    }
                }
            }
            database.close()
        }
    }

    private fun answer(id: String) = AnswerView(
        id = id,
        question = "What should be preserved?",
        answerMarkdown = "A grounded saved answer.",
        insufficientEvidence = false,
        scope = KnowledgeScopeView(),
        citations = emptyList(),
        followUps = emptyList(),
        createdAt = "2026-07-19T12:00:00Z",
        confidence = 0.8,
        detail = AnswerDetail.DETAILED,
    )

    private fun testDatabaseSettings() = DatabaseSettings(
        jdbcUrl = requireNotNull(System.getenv("KNOWLEDGE_TEST_DATABASE_URL")) {
            "KNOWLEDGE_TEST_DATABASE_URL is required when PostgreSQL integration tests are enabled"
        },
        username = System.getenv("KNOWLEDGE_TEST_DATABASE_USER") ?: "knowledge",
        password = System.getenv("KNOWLEDGE_TEST_DATABASE_PASSWORD") ?: "knowledge",
        maximumPoolSize = 2,
    )
}

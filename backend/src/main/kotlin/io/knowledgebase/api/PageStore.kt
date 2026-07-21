package io.knowledgebase.api

import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.storage.Database
import io.knowledgebase.storage.withConnection
import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable page metadata. The rendered body remains the associated saved answer;
 * pages never enter the document or chunk stores and therefore cannot become
 * retrieval evidence.
 */
data class SavedPage(
    val id: String,
    val answerId: String,
    val title: String,
    val createdAt: Instant,
)

interface PageStore {
    /** Returns false when the referenced answer does not belong to [principal]. */
    suspend fun save(page: SavedPage, principal: RequestPrincipal): Boolean

    suspend fun get(id: String, principal: RequestPrincipal): SavedPage?

    suspend fun list(principal: RequestPrincipal): List<SavedPage>
}

class InMemoryPageStore(
    private val answers: AnswerStore,
) : PageStore {
    private data class OwnedPage(val principalId: String, val page: SavedPage)

    private val pages = ConcurrentHashMap<String, OwnedPage>()

    override suspend fun save(page: SavedPage, principal: RequestPrincipal): Boolean {
        if (answers.get(page.answerId, principal) == null) return false
        pages.putIfAbsent(page.id, OwnedPage(principal.stableId(), page))
        return pages[page.id]?.let { it.principalId == principal.stableId() && it.page == page } == true
    }

    override suspend fun get(id: String, principal: RequestPrincipal): SavedPage? {
        val owned = pages[id] ?: return null
        return owned.page.takeIf { owned.principalId == principal.stableId() }
    }

    override suspend fun list(principal: RequestPrincipal): List<SavedPage> = pages.values
        .asSequence()
        .filter { it.principalId == principal.stableId() }
        .map(OwnedPage::page)
        .sortedWith(compareByDescending<SavedPage> { it.createdAt }.thenByDescending { it.id })
        .toList()
}

class PostgresPageStore(
    private val database: Database,
) : PageStore {
    override suspend fun save(page: SavedPage, principal: RequestPrincipal): Boolean =
        database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                """
                INSERT INTO pages (id, answer_id, principal_id, title, created_at)
                SELECT ?, answer.id, answer.principal_id, ?, ?
                FROM answers AS answer
                WHERE answer.id = ? AND answer.principal_id = ?
                ON CONFLICT (id) DO NOTHING
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, page.id)
                statement.setString(2, page.title)
                statement.setTimestamp(3, Timestamp.from(page.createdAt))
                statement.setString(4, page.answerId)
                statement.setString(5, principal.stableId())
                statement.executeUpdate() > 0
            }
        }

    override suspend fun get(id: String, principal: RequestPrincipal): SavedPage? =
        database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                """
                SELECT id, answer_id, title, created_at
                FROM pages
                WHERE id = ? AND principal_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, id)
                statement.setString(2, principal.stableId())
                statement.executeQuery().use { rows ->
                    if (!rows.next()) return@withConnection null
                    SavedPage(
                        id = rows.getString("id"),
                        answerId = rows.getString("answer_id"),
                        title = rows.getString("title"),
                        createdAt = rows.getTimestamp("created_at").toInstant(),
                    )
                }
            }
        }

    override suspend fun list(principal: RequestPrincipal): List<SavedPage> =
        database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                """
                SELECT id, answer_id, title, created_at
                FROM pages
                WHERE principal_id = ?
                ORDER BY created_at DESC, id DESC
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, principal.stableId())
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(
                                SavedPage(
                                    id = rows.getString("id"),
                                    answerId = rows.getString("answer_id"),
                                    title = rows.getString("title"),
                                    createdAt = rows.getTimestamp("created_at").toInstant(),
                                ),
                            )
                        }
                    }
                }
            }
        }
}

package io.knowledgebase.api

import io.knowledgebase.model.AnswerDetail
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.storage.Database
import io.knowledgebase.storage.transaction
import io.knowledgebase.storage.withConnection
import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

interface AnswerStore {
    suspend fun save(answer: AnswerView, principal: RequestPrincipal)

    suspend fun get(id: String, principal: RequestPrincipal): AnswerView?

    suspend fun feedback(
        id: String,
        feedback: FeedbackRequest,
        principal: RequestPrincipal,
    ): Boolean
}

class InMemoryAnswerStore : AnswerStore {
    private data class OwnedAnswer(val principalId: String, val answer: AnswerView)

    private val answers = ConcurrentHashMap<String, OwnedAnswer>()
    private val feedback = ConcurrentHashMap<Pair<String, String>, FeedbackRequest>()

    override suspend fun save(answer: AnswerView, principal: RequestPrincipal) {
        answers[answer.id] = OwnedAnswer(principal.stableId(), answer)
    }

    override suspend fun get(id: String, principal: RequestPrincipal): AnswerView? {
        val owned = answers[id] ?: return null
        return owned.answer.takeIf { owned.principalId == principal.stableId() }
    }

    override suspend fun feedback(
        id: String,
        feedback: FeedbackRequest,
        principal: RequestPrincipal,
    ): Boolean {
        if (get(id, principal) == null) return false
        this.feedback[id to principal.stableId()] = feedback
        return true
    }
}

class PostgresAnswerStore(
    private val database: Database,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : AnswerStore {
    override suspend fun save(answer: AnswerView, principal: RequestPrincipal) {
        database.dataSource.withConnection { connection ->
            connection.transaction {
                prepareStatement(
                    """
                    INSERT INTO answers (
                        id, principal_id, question, answer_markdown, insufficient_evidence,
                        scope_type, scope_id, scope_label, follow_ups, retrieval_trace, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                    ON CONFLICT (id) DO NOTHING
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, answer.id)
                    statement.setString(2, principal.stableId())
                    statement.setString(3, answer.question)
                    statement.setString(4, answer.answerMarkdown)
                    statement.setBoolean(5, answer.insufficientEvidence)
                    statement.setString(6, answer.scope.type)
                    statement.setString(7, answer.scope.id)
                    statement.setString(8, answer.scope.label)
                    statement.setArray(9, createArrayOf("text", answer.followUps.toTypedArray()))
                    statement.setString(
                        10,
                        json.encodeToString(
                            mapOf(
                                "confidence" to answer.confidence.toString(),
                                "warnings" to answer.warnings.joinToString("\n"),
                                "detail" to answer.detail.name.lowercase(),
                            ),
                        ),
                    )
                    statement.setTimestamp(11, Timestamp.from(Instant.parse(answer.createdAt)))
                    statement.executeUpdate()
                }
                answer.citations.forEach { citation ->
                    val metadata = json.encodeToString(
                        mapOf(
                            "authority" to citation.authority,
                            "freshnessStatus" to citation.freshness.status,
                            "freshnessLabel" to citation.freshness.label,
                            "freshnessCheckedAt" to citation.freshness.checkedAt.orEmpty(),
                            "url" to citation.url.orEmpty(),
                        ),
                    )
                    prepareStatement(
                        """
                        INSERT INTO answer_citations (
                            answer_id, ordinal, chunk_id, code_chunk_id, document_id,
                            source_id, title, excerpt, locator, metadata
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                        ON CONFLICT (answer_id, ordinal) DO NOTHING
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, answer.id)
                        statement.setInt(2, citation.number)
                        statement.setString(3, citation.id.takeUnless { it.startsWith("code_") })
                        statement.setString(4, citation.id.takeIf { it.startsWith("code_") })
                        statement.setString(5, citation.documentId)
                        statement.setString(6, citation.sourceId)
                        statement.setString(7, citation.title)
                        statement.setString(8, citation.excerpt)
                        statement.setString(9, citation.locator)
                        statement.setString(10, metadata)
                        statement.executeUpdate()
                    }
                }
            }
        }
    }

    override suspend fun get(id: String, principal: RequestPrincipal): AnswerView? =
        database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                "SELECT * FROM answers WHERE id = ?",
            ).use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { rows ->
                    if (!rows.next()) return@withConnection null
                    val owner = rows.getString("principal_id")
                    if (owner != principal.stableId()) {
                        return@withConnection null
                    }
                    val trace = runCatching {
                        json.decodeFromString<Map<String, String>>(rows.getString("retrieval_trace"))
                    }.getOrDefault(emptyMap())
                    val citations = connection.prepareStatement(
                        "SELECT * FROM answer_citations WHERE answer_id = ? ORDER BY ordinal",
                    ).use { citationStatement ->
                        citationStatement.setString(1, id)
                        citationStatement.executeQuery().use { citationRows ->
                            buildList {
                                while (citationRows.next()) {
                                    val metadata = runCatching {
                                        json.decodeFromString<Map<String, String>>(citationRows.getString("metadata"))
                                    }.getOrDefault(emptyMap())
                                    val chunkId = citationRows.getString("chunk_id")
                                        ?: citationRows.getString("code_chunk_id")
                                    add(
                                        CitationView(
                                            id = chunkId,
                                            number = citationRows.getInt("ordinal"),
                                            title = citationRows.getString("title"),
                                            excerpt = citationRows.getString("excerpt"),
                                            locator = citationRows.getString("locator"),
                                            documentId = citationRows.getString("document_id"),
                                            sourceId = citationRows.getString("source_id"),
                                            authority = metadata["authority"] ?: "unknown",
                                            freshness = FreshnessView(
                                                status = metadata["freshnessStatus"] ?: "unknown",
                                                label = metadata["freshnessLabel"] ?: "Not recorded",
                                                checkedAt = metadata["freshnessCheckedAt"]?.takeIf(String::isNotBlank),
                                            ),
                                            url = metadata["url"]?.takeIf(String::isNotBlank),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    AnswerView(
                        id = rows.getString("id"),
                        question = rows.getString("question"),
                        answerMarkdown = rows.getString("answer_markdown"),
                        insufficientEvidence = rows.getBoolean("insufficient_evidence"),
                        scope = KnowledgeScopeView(
                            type = rows.getString("scope_type"),
                            id = rows.getString("scope_id"),
                            label = rows.getString("scope_label"),
                        ),
                        citations = citations,
                        followUps = rows.getArray("follow_ups")?.let {
                            @Suppress("UNCHECKED_CAST")
                            (it.array as Array<String>).toList()
                        }.orEmpty(),
                        createdAt = rows.getTimestamp("created_at").toInstant().toString(),
                        confidence = trace["confidence"]?.toDoubleOrNull() ?: 0.0,
                        warnings = trace["warnings"]?.split('\n')?.filter(String::isNotBlank).orEmpty(),
                        detail = trace["detail"]
                            ?.let { stored ->
                                AnswerDetail.entries.firstOrNull { it.name.equals(stored, ignoreCase = true) }
                            }
                            ?: AnswerDetail.BALANCED,
                    )
                }
            }
        }

    override suspend fun feedback(
        id: String,
        feedback: FeedbackRequest,
        principal: RequestPrincipal,
    ): Boolean {
        if (get(id, principal) == null) return false
        return database.dataSource.withConnection { connection ->
            connection.prepareStatement(
                """
                INSERT INTO answer_feedback (answer_id, principal_id, rating, note)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (answer_id, principal_id) DO UPDATE SET
                    rating = EXCLUDED.rating, note = EXCLUDED.note, created_at = now()
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, id)
                statement.setString(2, principal.stableId())
                statement.setString(3, feedback.rating)
                statement.setString(4, feedback.note)
                statement.executeUpdate() > 0
            }
        }
    }
}

internal fun RequestPrincipal.stableId(): String =
    userId?.let { "user:$it" } ?: serviceId?.let { "service:$it" } ?: "anonymous:*"

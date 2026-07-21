package io.knowledgebase.chunking

import io.knowledgebase.model.Authority
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeDocument
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ContextualDocumentChunkerTest {
    private val chunker = ContextualDocumentChunker()
    private val options = ChunkingOptions(
        targetTokens = 32,
        maximumTokens = 48,
        overlapTokens = 4,
        minimumTokens = 4,
    )

    @Test
    fun `markdown chunks carry nested heading context and exact source locations`() {
        val content = """
            # Architecture

            The gateway owns incoming HTTP traffic and validates identity.

            ## Storage

            PostgreSQL stores documents while vector indexes store embeddings.

            ## Operations

            Operators can pause a source without deleting indexed evidence.
        """.trimIndent()
        val document = document("architecture.md", content, DocumentKind.MARKDOWN)

        val chunks = chunker.chunk(document, options)

        assertEquals(3, chunks.size)
        assertEquals(listOf("Architecture"), chunks[0].headingPath)
        assertEquals(listOf("Architecture", "Storage"), chunks[1].headingPath)
        assertTrue(chunks[1].contextualText.startsWith("Document: architecture.md\nSection: Architecture > Storage"))
        chunks.forEach { chunk ->
            assertEquals(chunk.content, content.substring(chunk.charStart, chunk.charEnd))
            assertTrue(chunk.lineStart!! <= chunk.lineEnd!!)
        }
        assertEquals(chunks.map { it.id }, chunker.chunk(document, options).map { it.id })
    }

    @Test
    fun `Jira issue chunks preserve markdown section context`() {
        val content = """
            # OPS-42: Queue retries stall

            ## Description

            The worker stops after a rate-limit response.

            ## Comments

            The retry cursor must remain unchanged until a complete scan succeeds.
        """.trimIndent()

        val chunks = chunker.chunk(document("OPS-42", content, DocumentKind.ISSUE), options)

        assertTrue(chunks.any { it.headingPath == listOf("OPS-42: Queue retries stall", "Description") })
        assertTrue(chunks.any { it.headingPath == listOf("OPS-42: Queue retries stall", "Comments") })
    }

    @Test
    fun `code chunks carry declaration symbols`() {
        val content = """
            package example

            class Gateway {
                fun route(path: String) = path
            }

            fun health(): String = "ok"
        """.trimIndent()

        val chunks = chunker.chunk(document("Gateway.kt", content, DocumentKind.CODE, "kotlin"), options)

        assertTrue(chunks.any { "Symbol: Gateway" in it.headingPath })
        assertTrue(chunks.any { "Symbol: health" in it.headingPath })
        assertTrue(chunks.all { it.metadata["language"] == "kotlin" })
    }

    @Test
    fun `oversized plain text is split with bounded deterministic overlap`() {
        val content = (1..150).joinToString(" ") { "token$it" }
        val chunks = chunker.chunk(document("notes.txt", content, DocumentKind.PLAIN_TEXT), options)

        assertTrue(chunks.size > 2)
        assertTrue(chunks.all { it.tokenCount <= options.maximumTokens })
        assertTrue(chunks.zipWithNext().all { (left, right) -> right.charStart < left.charEnd })
    }

    private fun document(
        title: String,
        content: String,
        kind: DocumentKind,
        language: String? = null,
    ) = KnowledgeDocument(
        id = "doc-$title",
        sourceId = "repo",
        externalId = title,
        title = title,
        content = content,
        kind = kind,
        language = language,
        authority = Authority.AUTHORITATIVE,
        indexedAt = Instant.parse("2026-07-18T09:00:00Z"),
        contentHash = "sha256:${content.hashCode()}",
    )
}

package io.knowledgebase.chunking

import io.knowledgebase.model.Authority
import io.knowledgebase.model.EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY
import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.SEMANTIC_INDEXABLE_METADATA_KEY
import io.knowledgebase.model.isSemanticIndexable
import io.knowledgebase.model.isSourceBackedEvidence
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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

    @Test
    fun `derived semantic content is embedded separately from lexical raw content`() {
        val rawContent = "09:00 U123: Zephyr ships Friday after the release checklist is signed."
        val semanticContent = "Decision: Zephyr ships Friday. Requirement: sign the release checklist."
        val document = document("zephyr-thread", rawContent, DocumentKind.CONVERSATION)
            .copy(semanticContent = semanticContent)

        val chunks = chunker.chunk(document, options)
        val semanticChunks = chunks.filter { it.isSemanticIndexable() }
        val rawChunks = chunks.filterNot { it.isSemanticIndexable() }

        assertEquals(1, semanticChunks.size)
        assertEquals(semanticContent, semanticChunks.single().content)
        assertEquals("normalized", semanticChunks.single().metadata["contentRepresentation"])
        assertEquals("derived", semanticChunks.single().metadata["sourceRange"])
        assertEquals(
            rawChunks.single().id,
            semanticChunks.single().metadata[EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY],
        )
        assertTrue(!semanticChunks.single().isSourceBackedEvidence())
        assertNull(semanticChunks.single().lineStart)
        assertNull(semanticChunks.single().lineEnd)
        assertEquals(0, semanticChunks.single().charStart)
        assertEquals(0, semanticChunks.single().charEnd)
        assertEquals(1, rawChunks.size)
        assertEquals(rawContent, rawChunks.single().content)
        assertEquals("false", rawChunks.single().metadata[SEMANTIC_INDEXABLE_METADATA_KEY])
        assertEquals("raw", rawChunks.single().metadata["contentRepresentation"])
        assertEquals("source", rawChunks.single().metadata["sourceRange"])
        assertTrue(rawChunks.single().isSourceBackedEvidence())
        assertEquals(rawContent, rawContent.substring(rawChunks.single().charStart, rawChunks.single().charEnd))
        assertEquals(chunks.indices.toList(), chunks.map { it.ordinal })
        assertEquals(chunks.size, chunks.map { it.id }.distinct().size)
        assertEquals(chunks.map { it.id }, chunker.chunk(document, options).map { it.id })

        val reDistilled = document.copy(
            semanticContent = (1..120).joinToString(" ") { "normalized$it" },
        )
        val reDistilledRaw = chunker.chunk(reDistilled, options).single { !it.isSemanticIndexable() }
        assertEquals(rawChunks.single().ordinal, reDistilledRaw.ordinal)
        assertEquals(rawChunks.single().id, reDistilledRaw.id)
    }

    @Test
    fun `raw evidence ordinals remain contiguous and connector metadata cannot spoof provenance`() {
        val rawContent = (1..120).joinToString(" ") { "evidence$it" }
        val semanticContent = "evidence5 evidence70 evidence110"
        val document = document("long-thread", rawContent, DocumentKind.CONVERSATION).copy(
            semanticContent = semanticContent,
            metadata = mapOf(
                "sourceRange" to "derived",
                "evidenceAnchorChunkId" to "spoofed",
                "contentRepresentation" to "normalized",
                SEMANTIC_INDEXABLE_METADATA_KEY to true.toString(),
            ),
        )

        val chunks = chunker.chunk(document, options)
        val rawChunks = chunks.filter(KnowledgeChunk::isSourceBackedEvidence)
        val projections = chunks.filterNot(KnowledgeChunk::isSourceBackedEvidence)

        assertTrue(rawChunks.size > 1)
        assertEquals(rawChunks.indices.toList(), rawChunks.map { it.ordinal })
        assertTrue(rawChunks.all { it.metadata[EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY] == null })
        assertTrue(projections.isNotEmpty())
        assertTrue(projections.all { projection ->
            projection.metadata[EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY] in rawChunks.map { it.id }.toSet()
        })
    }

    @Test
    fun `unsupported semantic projection is omitted instead of receiving an arbitrary citation anchor`() {
        val document = document(
            "unsupported-projection",
            "The raw transcript discusses Zephyr and a Friday launch.",
            DocumentKind.CONVERSATION,
        ).copy(semanticContent = "Orchid retention policy was approved on Monday.")

        val chunks = chunker.chunk(document, options)

        assertEquals(1, chunks.size)
        assertTrue(chunks.single().isSourceBackedEvidence())
        assertEquals(document.content, chunks.single().content)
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

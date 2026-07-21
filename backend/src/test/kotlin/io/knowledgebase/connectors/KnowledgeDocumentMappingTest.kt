package io.knowledgebase.connectors

import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SourceType
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class KnowledgeDocumentMappingTest {
    private val source = KnowledgeSource(
        id = "source-1",
        name = "Repository",
        type = SourceType.REPOSITORY,
        projectIds = setOf("one", "two"),
    )

    @Test
    fun `inherits trust and access while allowing project scope narrowing`() {
        val normalized = NormalizedDocument(
            id = "document-1",
            sourceId = source.id,
            externalId = "README.md",
            projectIds = setOf("one"),
            title = "Readme",
            content = "# Readme",
            semanticContent = "A normalized summary for retrieval.",
            kind = NormalizedDocumentKind.MARKDOWN,
            mimeType = "text/markdown",
            uri = "file:///repository/README.md",
            authorIds = setOf("person-1"),
            sourceModifiedAt = "2026-07-18T10:00:00Z",
            contentHash = "a".repeat(64),
        )
        val document = normalized.toKnowledgeDocument(
            source,
            Clock.fixed(Instant.parse("2026-07-18T11:00:00Z"), ZoneOffset.UTC),
        )

        assertEquals(DocumentKind.MARKDOWN, document.kind)
        assertEquals(setOf("one"), document.projectIds)
        assertEquals(source.authority, document.authority)
        assertEquals(source.accessPolicy, document.accessPolicy)
        assertEquals(normalized.semanticContent, document.semanticContent)
        assertEquals("person-1", document.metadata["authorIds"])
        assertEquals(Instant.parse("2026-07-18T10:00:00Z"), document.sourceModifiedAt)
        assertFalse("semanticContent" in Json.encodeToString(normalized))
        assertFalse("semanticContent" in Json.encodeToString(document))
    }

    @Test
    fun `does not allow a connector to widen source project scope`() {
        val normalized = NormalizedDocument(
            id = "document-1",
            sourceId = source.id,
            externalId = "README.md",
            projectIds = setOf("three"),
            title = "Readme",
            content = "# Readme",
            kind = NormalizedDocumentKind.MARKDOWN,
            contentHash = "a".repeat(64),
        )

        assertFailsWith<IllegalArgumentException> { normalized.toKnowledgeDocument(source) }
    }
}

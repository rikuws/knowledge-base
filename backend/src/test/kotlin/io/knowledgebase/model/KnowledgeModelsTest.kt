package io.knowledgebase.model

import io.knowledgebase.security.AccessPolicy
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class KnowledgeModelsTest {
    private val json = Json { encodeDefaults = true }

    @Test
    fun `document contract round-trips timestamps and ACLs`() {
        val document = KnowledgeDocument(
            id = "doc-1",
            sourceId = "repo-1",
            externalId = "README.md",
            projectIds = setOf("platform"),
            title = "Architecture",
            content = "# Architecture\nThe gateway owns ingress.",
            kind = DocumentKind.MARKDOWN,
            language = "markdown",
            url = "https://example.test/repo/README.md",
            authority = Authority.AUTHORITATIVE,
            accessPolicy = AccessPolicy.restricted(groups = setOf("engineering")),
            sourceModifiedAt = Instant.parse("2026-07-18T08:15:30Z"),
            indexedAt = Instant.parse("2026-07-18T09:00:00Z"),
            contentHash = "sha256:abc",
        )

        val encoded = json.encodeToString(document)
        val decoded = json.decodeFromString<KnowledgeDocument>(encoded)

        assertEquals(document, decoded)
        assertTrue(encoded.contains("2026-07-18T08:15:30Z"))
        assertTrue(encoded.contains("engineering"))
    }

    @Test
    fun `search requests reject unsafe limits`() {
        assertFailsWith<IllegalArgumentException> {
            SearchRequest(query = "gateway", limit = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            SearchRequest(query = "gateway", limit = 10, candidateLimit = 5)
        }
    }

    @Test
    fun `search requests and filters enforce bounded input contracts`() {
        assertEquals(4_000, SearchRequest(query = "q".repeat(4_000)).query.length)
        assertFailsWith<IllegalArgumentException> {
            SearchRequest(query = "q".repeat(4_001))
        }

        val oneHundredIds = (1..100).mapTo(mutableSetOf()) { "id-$it" }
        assertEquals(oneHundredIds, SearchFilters(projectIds = oneHundredIds).projectIds)
        listOf<(Set<String>) -> SearchFilters>(
            { SearchFilters(projectIds = it) },
            { SearchFilters(sourceIds = it) },
            { SearchFilters(documentIds = it) },
        ).forEach { createFilters ->
            assertFailsWith<IllegalArgumentException> {
                createFilters((1..101).mapTo(mutableSetOf()) { "id-$it" })
            }
            assertFailsWith<IllegalArgumentException> {
                createFilters(setOf("x".repeat(257)))
            }
            assertFailsWith<IllegalArgumentException> {
                createFilters(setOf(" "))
            }
        }

        listOf<(Set<String>) -> SearchFilters>(
            { SearchFilters(tags = it) },
            { SearchFilters(languages = it) },
        ).forEach { createFilters ->
            assertFailsWith<IllegalArgumentException> {
                createFilters((1..101).mapTo(mutableSetOf()) { "value-$it" })
            }
            assertFailsWith<IllegalArgumentException> {
                createFilters(setOf("x".repeat(129)))
            }
            assertFailsWith<IllegalArgumentException> {
                createFilters(setOf(""))
            }
        }
    }
}

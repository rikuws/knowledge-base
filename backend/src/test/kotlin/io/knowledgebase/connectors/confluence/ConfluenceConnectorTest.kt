package io.knowledgebase.connectors.confluence

import io.knowledgebase.connectors.ConnectorException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfluenceConnectorTest {
    @Test
    fun `paginates spaces and bounded CQL while retaining newest version metadata`() = runBlocking {
        val transport = FakeConfluenceTransport()
        val connector = ConfluenceConnector(
            config = ConfluenceConnectorConfig(
                siteId = "site-1",
                siteName = "Acme",
                projectIds = setOf("project:docs"),
                spaceKeys = setOf("ENG"),
                baseUrl = "https://acme.atlassian.net",
                additionalCql = "type = page",
                pageSize = 2,
            ),
            transport = transport,
            clock = Clock.fixed(Instant.parse("2026-07-18T11:00:00Z"), ZoneOffset.UTC),
        )

        val source = connector.discoverSources().single()
        assertEquals("confluence:site-1:space:ENG", source.id)
        assertEquals(listOf(null, "spaces-next"), transport.spaceCursors)

        val first = connector.ingest(source)
        assertTrue(first.fullSnapshot)
        assertEquals(2, first.documents.size)
        assertEquals(listOf(null, "content-next"), transport.contentCursors)
        assertTrue(transport.cqls.all { it == "space = \"ENG\" AND (type = page)" })
        assertEquals(listOf("10", "100", "200"), transport.restrictionLookups)
        val architecture = first.documents.single { it.externalId == "content:100" }
        assertEquals("2", architecture.version)
        assertEquals("2", architecture.metadata["versionNumber"])
        assertEquals("U2", architecture.metadata["versionAuthorId"])
        assertEquals("text/html", architecture.mimeType)
        assertTrue("current" in architecture.content)

        transport.secondSnapshot = true
        transport.contentCursors.clear()
        val second = connector.ingest(source, first.checkpoint)
        assertEquals(0, second.documents.size)
        assertEquals(listOf("content:200"), second.tombstones.map { it.externalId })
        assertFalse(second.checkpoint.documentExternalIds.values.contains("content:200"))
    }

    @Test
    fun `restricted pages are skipped with an aggregate warning and tombstoned from a full snapshot`() = runBlocking {
        val transport = FakeConfluenceTransport()
        val connector = connector(transport, pageSize = 250)
        val source = connector.discoverSources().single()

        val first = connector.ingest(source)
        assertEquals(2, first.documents.size)
        assertTrue(transport.contentLimits.all { it == CONFLUENCE_SEARCH_PAGE_SIZE_LIMIT })

        transport.restrictedContentIds += "10"
        transport.contentCursors.clear()
        transport.restrictionLookups.clear()
        val second = connector.ingest(source, first.checkpoint)

        assertTrue(second.fullSnapshot)
        assertTrue(second.documents.isEmpty())
        assertEquals(listOf("content:100"), second.tombstones.map { it.externalId })
        assertEquals(listOf("confluence_restricted_pages_skipped:1"), second.warnings)
        assertFalse(second.checkpoint.documentExternalIds.values.contains("content:100"))
        assertEquals(listOf("10", "100", "200"), transport.restrictionLookups)
    }

    @Test
    fun `blank pages are omitted from the checkpoint and tombstoned when previously indexed`() = runBlocking {
        val transport = FakeConfluenceTransport()
        val connector = connector(transport)
        val source = connector.discoverSources().single()
        val first = connector.ingest(source)
        val blankedDocument = first.documents.single { it.externalId == "content:200" }

        transport.blankContentIds += "200"
        transport.contentCursors.clear()
        transport.restrictionLookups.clear()
        val second = connector.ingest(source, first.checkpoint)

        assertTrue(second.documents.isEmpty())
        assertEquals(listOf("content:200"), second.tombstones.map { it.externalId })
        assertEquals(blankedDocument.id, second.tombstones.single().documentId)
        assertFalse(second.checkpoint.documentHashes.containsKey(blankedDocument.id))
        assertFalse(second.checkpoint.documentExternalIds.containsKey(blankedDocument.id))
        assertEquals(listOf("10", "100", "200"), transport.restrictionLookups)

        val replay = connector.ingest(source, second.checkpoint)
        assertTrue(replay.documents.isEmpty())
        assertTrue(replay.tombstones.isEmpty())
        assertEquals(second.checkpoint, replay.checkpoint)
    }

    @Test
    fun `non-page results are omitted from the checkpoint and tombstoned when previously indexed`() = runBlocking {
        val transport = FakeConfluenceTransport()
        val connector = connector(transport)
        val source = connector.discoverSources().single()
        val first = connector.ingest(source)
        val replacedDocument = first.documents.single { it.externalId == "content:200" }

        transport.nonPageContentIds += "200"
        transport.contentCursors.clear()
        transport.restrictionLookups.clear()
        val second = connector.ingest(source, first.checkpoint)

        assertTrue(second.documents.isEmpty())
        assertEquals(listOf("content:200"), second.tombstones.map { it.externalId })
        assertEquals(replacedDocument.id, second.tombstones.single().documentId)
        assertFalse(second.checkpoint.documentHashes.containsKey(replacedDocument.id))
        assertFalse(second.checkpoint.documentExternalIds.containsKey(replacedDocument.id))
        assertEquals(listOf("10", "100", "200"), transport.restrictionLookups)

        val replay = connector.ingest(source, second.checkpoint)
        assertTrue(replay.documents.isEmpty())
        assertTrue(replay.tombstones.isEmpty())
        assertEquals(second.checkpoint, replay.checkpoint)
    }

    @Test
    fun `restriction lookup failure aborts ingestion without returning a batch`() = runBlocking {
        val transport = FakeConfluenceTransport().apply {
            restrictionFailure = ConnectorException("Confluence restriction lookup failed")
        }
        val connector = connector(transport)
        val source = connector.discoverSources().single()

        assertFailsWith<ConnectorException> {
            connector.ingest(source)
        }
        assertEquals(listOf("10"), transport.restrictionLookups)
    }

    @Test
    fun `foreign space result fails closed without advancing or tombstoning the committed checkpoint`() = runBlocking {
        val transport = FakeConfluenceTransport()
        val connector = connector(transport)
        val source = connector.discoverSources().single()
        val first = connector.ingest(source)
        val committedCheckpoint = first.checkpoint
        assertEquals(2, committedCheckpoint.documentHashes.size)

        transport.foreignSpaceResult = true
        transport.contentCursors.clear()
        transport.restrictionLookups.clear()

        val failure = assertFailsWith<ConnectorException> {
            connector.ingest(source, committedCheckpoint)
        }
        assertEquals(
            "Confluence content search crossed its configured space boundary",
            failure.message,
        )
        assertTrue(transport.restrictionLookups.isEmpty())
        assertEquals(2, committedCheckpoint.documentHashes.size)
        assertEquals(2, committedCheckpoint.documentExternalIds.size)

        transport.foreignSpaceResult = false
        transport.contentCursors.clear()
        val replay = connector.ingest(source, committedCheckpoint)
        assertTrue(replay.documents.isEmpty())
        assertTrue(replay.tombstones.isEmpty())
        assertEquals(committedCheckpoint, replay.checkpoint)
    }

    @Test
    fun `missing checkpoint external id aborts instead of emitting an invalid tombstone`() = runBlocking {
        val transport = FakeConfluenceTransport()
        val connector = connector(transport)
        val source = connector.discoverSources().single()
        val first = connector.ingest(source)
        val removedDocumentId = first.documents.single { it.externalId == "content:200" }.id
        val malformedCheckpoint = first.checkpoint.copy(
            documentExternalIds = first.checkpoint.documentExternalIds - removedDocumentId,
        )
        transport.secondSnapshot = true

        val failure = assertFailsWith<ConnectorException> {
            connector.ingest(source, malformedCheckpoint)
        }
        assertEquals("Confluence checkpoint is missing a document external id", failure.message)
    }

    private fun connector(
        transport: ConfluenceTransport,
        pageSize: Int = 100,
    ): ConfluenceConnector = ConfluenceConnector(
        config = ConfluenceConnectorConfig(
            siteId = "site-1",
            siteName = "Acme",
            projectIds = setOf("project:docs"),
            spaceKeys = setOf("ENG"),
            baseUrl = "https://acme.atlassian.net",
            pageSize = pageSize,
        ),
        transport = transport,
        clock = Clock.fixed(Instant.parse("2026-07-18T11:00:00Z"), ZoneOffset.UTC),
    )

    private class FakeConfluenceTransport : ConfluenceTransport {
        val spaceCursors = mutableListOf<String?>()
        val contentCursors = mutableListOf<String?>()
        val contentLimits = mutableListOf<Int>()
        val cqls = mutableListOf<String>()
        val restrictionLookups = mutableListOf<String>()
        val restrictedContentIds = mutableSetOf<String>()
        val blankContentIds = mutableSetOf<String>()
        val nonPageContentIds = mutableSetOf<String>()
        var secondSnapshot = false
        var foreignSpaceResult = false
        var restrictionFailure: ConnectorException? = null

        override suspend fun listSpaces(pageCursor: String?, limit: Int): ConfluencePage<ConfluenceSpace> {
            spaceCursors += pageCursor
            return when (pageCursor) {
                null -> ConfluencePage(listOf(ConfluenceSpace("1", "ENG", "Engineering")), "spaces-next")
                "spaces-next" -> ConfluencePage(listOf(ConfluenceSpace("2", "OLD", "Archive", archived = true)))
                else -> error("Unexpected space cursor")
            }
        }

        override suspend fun searchContent(
            cql: String,
            pageCursor: String?,
            limit: Int,
        ): ConfluencePage<ConfluenceContent> {
            cqls += cql
            contentCursors += pageCursor
            contentLimits += limit
            val versionTwo = ConfluenceContent(
                id = "100",
                spaceKey = "ENG",
                title = "Architecture",
                content = "<p>current</p>",
                contentFormat = "storage",
                type = "PaGe",
                webUrl = "https://acme.atlassian.net/wiki/pages/100",
                createdAt = "2026-01-01T00:00:00Z",
                version = ConfluenceVersion(2, "2026-07-01T00:00:00Z", authorId = "U2"),
                ancestorIds = listOf("10"),
            )
            if (foreignSpaceResult) {
                return ConfluencePage(listOf(versionTwo.copy(spaceKey = "OPS")))
            }
            if (secondSnapshot) return ConfluencePage(listOf(versionTwo))
            return when (pageCursor) {
                null -> ConfluencePage(
                    listOf(
                        versionTwo.copy(
                            content = "<p>old</p>",
                            version = ConfluenceVersion(1, "2026-06-01T00:00:00Z", authorId = "U1"),
                        ),
                        ConfluenceContent(
                            id = "200",
                            spaceKey = "ENG",
                            title = "Runbook",
                            content = if ("200" in blankContentIds) " \n\t" else "Restart safely.",
                            type = if ("200" in nonPageContentIds) "AtTaChMeNt" else "page",
                            version = ConfluenceVersion(1, "2026-06-10T00:00:00Z", authorId = "U3"),
                        ),
                    ),
                    "content-next",
                )
                "content-next" -> ConfluencePage(listOf(versionTwo))
                else -> error("Unexpected content cursor")
            }
        }

        override suspend fun hasReadRestrictions(contentId: String): Boolean {
            restrictionLookups += contentId
            restrictionFailure?.let { throw it }
            return contentId in restrictedContentIds
        }
    }
}

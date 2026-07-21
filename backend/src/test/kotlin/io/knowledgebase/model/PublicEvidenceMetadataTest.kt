package io.knowledgebase.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PublicEvidenceMetadataTest {
    @Test
    fun `only bounded product metadata crosses response boundaries`() {
        val public = mapOf(
            "relativePath" to "src/Main.kt",
            "authorIds" to "alice,bob",
            "repositoryRoot" to "/srv/company/private-checkout",
            "connectorPayload" to "untrusted upstream extension",
            "summary" to "x".repeat(2_000),
        ).publicEvidenceMetadata()

        assertEquals("src/Main.kt", public["relativePath"])
        assertEquals("alice,bob", public["authorIds"])
        assertEquals(1_024, public.getValue("summary").length)
        assertFalse("repositoryRoot" in public)
        assertFalse("connectorPayload" in public)
    }
}

package io.knowledgebase.storage

import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SearchFilters
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.AclEffect
import io.knowledgebase.security.AclEntry
import io.knowledgebase.security.Permission
import io.knowledgebase.security.PrincipalKind
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.security.systemMaintenancePrincipal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class KnowledgeRepositoryAccessControlTest {
    @Test
    fun `external administrator cannot bypass evidence deny while maintenance can reconcile it`() = runBlocking {
        val repository = InMemoryKnowledgeRepository()
        val project = KnowledgeProject("project-acl", "project-acl", "ACL project")
        val sourcePolicy = AccessPolicy(
            entries = listOf(
                AclEntry(AclEffect.ALLOW, PrincipalKind.ROLE, "knowledge-admin", Permission.READ),
                AclEntry(AclEffect.DENY, PrincipalKind.USER, "administrator", Permission.READ),
            ),
        )
        val source = KnowledgeSource(
            id = "source-acl",
            name = "Restricted source",
            type = SourceType.REPOSITORY,
            projectIds = setOf(project.id),
            accessPolicy = sourcePolicy,
        )
        val document = KnowledgeDocument(
            id = "document-acl",
            sourceId = source.id,
            externalId = "restricted.md",
            projectIds = setOf(project.id),
            title = "Restricted evidence",
            content = "Evidence only maintenance may reconcile after denial.",
            contentHash = "restricted-content",
        )
        val chunk = KnowledgeChunk(
            id = "chunk-acl",
            documentId = document.id,
            sourceId = source.id,
            projectIds = document.projectIds,
            ordinal = 0,
            content = document.content,
            contextualText = "Restricted evidence\n\n${document.content}",
            charStart = 0,
            charEnd = document.content.length,
            tokenCount = 7,
        )
        repository.upsertProject(project)
        repository.upsertSource(source)
        repository.upsertDocuments(listOf(document), listOf(chunk))

        val administrator = RequestPrincipal(
            userId = "administrator",
            roleIds = setOf("knowledge-admin"),
        )
        val maintenance = systemMaintenancePrincipal("repository-test")
        val spoofedMaintenance = RequestPrincipal(serviceId = maintenance.serviceId)

        assertNull(repository.getSource(source.id, administrator))
        assertNull(repository.getDocument(document.id, administrator))
        assertEquals(0, repository.countDocuments(DocumentQuery(), administrator))
        assertEquals(emptyMap(), repository.documentCountsBySource(administrator))
        assertTrue(repository.evidenceByChunkIds(listOf(chunk.id), SearchFilters(), administrator).isEmpty())
        assertTrue(repository.evidenceByChunkIds(listOf(chunk.id), SearchFilters(), spoofedMaintenance).isEmpty())
        assertEquals(emptyMap(), repository.documentCountsBySource(spoofedMaintenance))

        assertNotNull(repository.getSource(source.id, maintenance))
        assertNotNull(repository.getDocument(document.id, maintenance))
        assertEquals(1, repository.countDocuments(DocumentQuery(), maintenance))
        assertEquals(mapOf(source.id to 1), repository.documentCountsBySource(maintenance))
        assertEquals(
            listOf(chunk.id),
            repository.evidenceByChunkIds(listOf(chunk.id), SearchFilters(), maintenance).map { it.chunk.id },
        )

        repository.upsertSource(
            source.copy(accessPolicy = AccessPolicy.restricted(users = setOf("evidence-owner"))),
        )
        assertNull(repository.getSource(source.id, administrator))
        assertNotNull(repository.getSource(source.id, maintenance))
    }
}

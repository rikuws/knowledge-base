package io.knowledgebase.api

import io.knowledgebase.model.KnowledgeProject
import kotlin.test.Test
import kotlin.test.assertEquals

class ProjectProjectionSecurityTest {
    @Test
    fun `project projection exposes only sources readable by the caller`() {
        val project = KnowledgeProject(
            id = "project-public",
            slug = "public-project",
            name = "Public project",
            sourceIds = setOf(
                "repo_public",
                "slack_secret-workspace_secret-channel",
                "confluence_secret-site_secret-space",
            ),
        )

        val view = project.toView(
            documents = emptyList(),
            readableSourceIds = setOf("repo_public"),
        )

        assertEquals(listOf("repo_public"), view.sourceIds)
    }
}

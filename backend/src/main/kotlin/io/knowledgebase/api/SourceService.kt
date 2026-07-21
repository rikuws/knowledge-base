package io.knowledgebase.api

import io.knowledgebase.ForbiddenException
import io.knowledgebase.KnowledgeRuntime
import io.knowledgebase.config.normalizeConnectorHost
import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.SecretReference
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.SourceDescriptor
import io.knowledgebase.connectors.confluence.ConfluenceConnectorConfig
import io.knowledgebase.connectors.jira.JiraConnectorConfig
import io.knowledgebase.connectors.requireSecureConnectorUrl
import io.knowledgebase.connectors.repository.requireAllowedRepositoryRoot
import io.knowledgebase.connectors.slack.SlackApiTransportConfig
import io.knowledgebase.connectors.slack.ChatModelSlackThreadDistiller
import io.knowledgebase.connectors.slack.ExtractiveSlackThreadDistiller
import io.knowledgebase.connectors.slack.ResilientSlackThreadDistiller
import io.knowledgebase.connectors.slack.SlackConnectorConfig
import io.knowledgebase.model.Authority
import io.knowledgebase.model.KnowledgeSource
import io.knowledgebase.model.SourceStatus
import io.knowledgebase.model.SourceType
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.AclEffect
import io.knowledgebase.security.AclEntry
import io.knowledgebase.security.DefaultAccessControl
import io.knowledgebase.security.Permission
import io.knowledgebase.security.PrincipalKind
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.security.systemMaintenancePrincipal
import io.knowledgebase.storage.DocumentQuery
import io.knowledgebase.storage.KnowledgeRepository
import io.knowledgebase.sync.SyncCompletion
import io.knowledgebase.sync.SyncRun
import java.net.URI
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant

private fun defaultManagedConnectorFactory(runtime: KnowledgeRuntime): ManagedConnectorFactory {
    if (!runtime.settings.copilotCli.enabled) {
        return EnvironmentManagedConnectorFactory(runtime.connectorHttpClient)
    }
    val model = requireNotNull(runtime.synthesisModel) {
        "Copilot CLI must provide the Slack distillation model when enabled"
    }
    val identity = MessageDigest.getInstance("SHA-256")
        .digest(
            "${runtime.settings.copilotCli.model}\u0000${runtime.settings.copilotCli.reasoningEffort}"
                .toByteArray(Charsets.UTF_8),
        )
        .joinToString("") { byte -> "%02x".format(byte) }
        .take(20)
    return EnvironmentManagedConnectorFactory(
        client = runtime.connectorHttpClient,
        slackThreadDistiller = ResilientSlackThreadDistiller(ChatModelSlackThreadDistiller(model)),
        slackDistillationGeneration = "copilot-cli-$identity-v1",
        slackRetryFallbackDistillation = true,
    )
}

class SourceService(
    private val runtime: KnowledgeRuntime,
    private val repository: KnowledgeRepository = runtime.repository,
    private val accessControl: DefaultAccessControl = DefaultAccessControl(),
    private val connectorFactory: ManagedConnectorFactory = defaultManagedConnectorFactory(runtime),
) {
    private val maintenancePrincipal = systemMaintenancePrincipal("source-service")

    fun requireCreationAccess(principal: RequestPrincipal) {
        if (!canManageSources(principal)) {
            throw ForbiddenException("Source management requires the knowledge-admin role")
        }
    }

    fun canManageSources(principal: RequestPrincipal): Boolean =
        SOURCE_ADMIN_ROLE in principal.roleIds ||
            (!runtime.settings.requirePrincipalHeader &&
                principal.userId == LOCAL_DEVELOPMENT_OPERATOR &&
                principal.serviceId == null)

    suspend fun createRepository(
        request: CreateRepositorySourceRequest,
        principal: RequestPrincipal,
    ): SourceSyncResponse {
        requireCreationAccess(principal)
        require(request.name.isNotBlank()) { "Repository name is required" }
        require(runtime.settings.allowedRepositoryRoots.isNotEmpty()) {
            "No repository roots are allowed; configure KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS"
        }
        val root = requireAllowedRepositoryRoot(
            Path.of(request.root).normalize(),
            runtime.settings.allowedRepositoryRoots,
        )
        val sourceId = "repo_${sha256(root.toString()).take(24)}"
        val projectIds = accessibleProjectIds(request.projectIds, principal)
        val existing = existingSourceIfManageable(sourceId, principal)
        val source = KnowledgeSource(
            id = sourceId,
            name = request.name.trim(),
            type = SourceType.REPOSITORY,
            description = "Repository evidence from ${root.fileName}",
            baseUrl = root.toUri().toString(),
            projectIds = projectIds,
            authority = Authority.AUTHORITATIVE,
            status = existing?.status ?: SourceStatus.DISCONNECTED,
            accessPolicy = existing?.accessPolicy ?: sourceAccessPolicy(principal, request.access),
            metadata = buildMap {
                put("canonicalRoot", root.toString())
                if (request.codeAllowGlobs.isNotEmpty()) {
                    put("codeAllowGlobs", request.codeAllowGlobs.joinToString("\n"))
                }
                if (request.codeDenyGlobs.isNotEmpty()) {
                    put("codeDenyGlobs", request.codeDenyGlobs.joinToString("\n"))
                }
                put("codeIndexer", "cocoindex")
            },
            createdAt = existing?.createdAt ?: Instant.now(),
            updatedAt = Instant.now(),
            lastSyncedAt = existing?.lastSyncedAt,
        )
        repository.upsertSource(source)
        return sync(sourceId, principal)
    }

    suspend fun createSlack(
        request: CreateSlackSourcesRequest,
        principal: RequestPrincipal,
    ): MultiSourceSyncResponse {
        requireCreationAccess(principal)
        val tokenReference = SecretReference(request.tokenSecretReference)
        requireApprovedSecretReference(tokenReference)
        val apiBaseUrl = SlackApiTransportConfig().apiBaseUrl
        requireApprovedConnectorUrl(
            apiBaseUrl,
            runtime.settings.connectorSecurity.allowedSlackApiHosts,
        )
        val workspaceBaseUrl = request.workspaceBaseUrl?.let {
            requireApprovedConnectorUrl(
                it,
                runtime.settings.connectorSecurity.allowedSlackWorkspaceHosts,
            )
        }
        val projectIds = accessibleProjectIds(request.projectIds, principal)
        val managedConfig = ManagedSlackConnectorConfig(
            connector = SlackConnectorConfig(
                workspaceId = request.workspaceId,
                workspaceName = request.workspaceName.trim(),
                projectIds = projectIds,
                channelIds = request.channelIds,
                workspaceBaseUrl = workspaceBaseUrl,
            ),
            tokenSecretReference = tokenReference,
            apiBaseUrl = apiBaseUrl,
        )
        return discoverCreateAndSync(
            connector = connectorFactory.slack(managedConfig),
            requestedKeys = request.channelIds,
            descriptorKey = SLACK_CHANNEL_ID,
            sourceType = SourceType.SLACK,
            authority = Authority.COMMUNITY,
            principal = principal,
            requestedAccess = request.access,
            connectionMetadata = buildMap {
                put(SLACK_TOKEN_SECRET_REFERENCE, tokenReference.name)
                put(SLACK_API_BASE_URL, apiBaseUrl)
                workspaceBaseUrl?.let { put(SLACK_WORKSPACE_BASE_URL, it) }
            },
        ) { descriptor ->
            descriptor.metadata["topic"]?.takeIf(String::isNotBlank)
                ?: "Slack channel ${descriptor.metadata["channelName"] ?: descriptor.displayName}"
        }
    }

    suspend fun createConfluence(
        request: CreateConfluenceSourcesRequest,
        principal: RequestPrincipal,
    ): MultiSourceSyncResponse {
        requireCreationAccess(principal)
        val usernameReference = SecretReference(request.usernameSecretReference)
        val apiTokenReference = SecretReference(request.apiTokenSecretReference)
        requireApprovedSecretReference(usernameReference)
        requireApprovedSecretReference(apiTokenReference)
        val baseUrl = requireApprovedConnectorUrl(
            request.baseUrl,
            runtime.settings.connectorSecurity.allowedConfluenceHosts,
        )
        val projectIds = accessibleProjectIds(request.projectIds, principal)
        val managedConfig = ManagedConfluenceConnectorConfig(
            connector = ConfluenceConnectorConfig(
                siteId = request.siteId,
                siteName = request.siteName.trim(),
                projectIds = projectIds,
                spaceKeys = request.spaceKeys,
                baseUrl = baseUrl,
                additionalCql = CONFLUENCE_MANAGED_CONTENT_CQL,
            ),
            usernameSecretReference = usernameReference,
            apiTokenSecretReference = apiTokenReference,
        )
        return discoverCreateAndSync(
            connector = connectorFactory.confluence(managedConfig),
            requestedKeys = request.spaceKeys,
            descriptorKey = CONFLUENCE_SPACE_KEY,
            sourceType = SourceType.CONFLUENCE,
            authority = Authority.OFFICIAL,
            principal = principal,
            requestedAccess = request.access,
            connectionMetadata = mapOf(
                CONFLUENCE_BASE_URL to baseUrl,
                CONFLUENCE_USERNAME_SECRET_REFERENCE to usernameReference.name,
                CONFLUENCE_API_TOKEN_SECRET_REFERENCE to apiTokenReference.name,
            ),
        ) { descriptor ->
            descriptor.metadata["description"]?.takeIf(String::isNotBlank)
                ?: "Confluence space ${descriptor.metadata["spaceName"] ?: descriptor.displayName}"
        }
    }

    suspend fun createJira(
        request: CreateJiraSourcesRequest,
        principal: RequestPrincipal,
    ): MultiSourceSyncResponse {
        requireCreationAccess(principal)
        val usernameReference = SecretReference(request.usernameSecretReference)
        val apiTokenReference = SecretReference(request.apiTokenSecretReference)
        requireApprovedSecretReference(usernameReference)
        requireApprovedSecretReference(apiTokenReference)
        val baseUrl = requireApprovedConnectorUrl(
            request.baseUrl,
            runtime.settings.connectorSecurity.allowedJiraHosts,
        )
        val projectIds = accessibleProjectIds(request.projectIds, principal)
        val managedConfig = ManagedJiraConnectorConfig(
            connector = JiraConnectorConfig(
                siteId = request.siteId,
                siteName = request.siteName.trim(),
                projectIds = projectIds,
                projectKeys = request.projectKeys,
                baseUrl = baseUrl,
            ),
            usernameSecretReference = usernameReference,
            apiTokenSecretReference = apiTokenReference,
        )
        return discoverCreateAndSync(
            connector = connectorFactory.jira(managedConfig),
            requestedKeys = request.projectKeys,
            descriptorKey = JIRA_PROJECT_KEY,
            sourceType = SourceType.JIRA,
            authority = Authority.OFFICIAL,
            principal = principal,
            requestedAccess = request.access,
            connectionMetadata = mapOf(
                JIRA_BASE_URL to baseUrl,
                JIRA_USERNAME_SECRET_REFERENCE to usernameReference.name,
                JIRA_API_TOKEN_SECRET_REFERENCE to apiTokenReference.name,
            ),
        ) { descriptor ->
            descriptor.metadata["description"]?.takeIf(String::isNotBlank)
                ?: "Jira project ${descriptor.metadata["projectName"] ?: descriptor.displayName}"
        }
    }

    suspend fun sync(sourceId: String, principal: RequestPrincipal): SourceSyncResponse {
        val source = repository.getSource(sourceId, maintenancePrincipal)
            ?: throw NoSuchElementException("Source not found")
        requireManage(source, principal)
        return enqueueSourceSync(source, principal, connectorFor(source))
    }

    suspend fun syncRun(runId: String, principal: RequestPrincipal): SyncRunView {
        val run = runtime.backgroundSyncRunner.get(runId)
            ?: throw NoSuchElementException("Sync run not found")
        val source = repository.getSource(run.sourceId, maintenancePrincipal)
            ?: throw NoSuchElementException("Sync run not found")
        requireManage(source, principal)
        return run.toView()
    }

    suspend fun listSyncRuns(
        sourceId: String,
        limit: Int,
        principal: RequestPrincipal,
    ): ItemsResponse<SyncRunView> {
        val source = repository.getSource(sourceId, maintenancePrincipal)
            ?: throw NoSuchElementException("Source not found")
        requireManage(source, principal)
        return ItemsResponse(
            runtime.backgroundSyncRunner.listForSource(sourceId, limit).map { it.toView() },
        )
    }

    suspend fun sourceView(source: KnowledgeSource, principal: RequestPrincipal): SourceView =
        source.toView(documentCount(source.id, principal))

    suspend fun updateAccess(
        sourceId: String,
        request: SourceReadAccessRequest,
        principal: RequestPrincipal,
    ): SourceView {
        requireCreationAccess(principal)
        val source = repository.getSource(sourceId, maintenancePrincipal)
            ?: throw NoSuchElementException("Source not found")
        requireManage(source, principal)

        val retainedEntries = source.accessPolicy.entries.filter { entry ->
            entry.permission == Permission.MANAGE || entry.effect == AclEffect.DENY
        }
        val readableManagerSubjects = retainedEntries
            .filter { it.effect == AclEffect.ALLOW && it.permission == Permission.MANAGE }
            .filterNot(::isSourceAdministratorEntry)
            .mapTo(mutableSetOf()) { it.principalKind to it.principalId }
        val managerReadEntries = source.accessPolicy.entries.filter { entry ->
            entry.effect == AclEffect.ALLOW &&
                entry.permission == Permission.READ &&
                (entry.principalKind to entry.principalId) in readableManagerSubjects
        }
        val policy = AccessPolicy(
            entries = stableEntries(
                retainedEntries +
                    managerReadEntries +
                    administratorEntries() +
                    requestedReadEntries(request),
            ),
            inheritFromSource = source.accessPolicy.inheritFromSource,
        )
        val updated = source.copy(accessPolicy = policy, updatedAt = Instant.now())
        repository.upsertSource(updated)
        return sourceView(updated, principal)
    }

    private suspend fun discoverCreateAndSync(
        connector: SourceConnector,
        requestedKeys: Set<String>,
        descriptorKey: String,
        sourceType: SourceType,
        authority: Authority,
        principal: RequestPrincipal,
        requestedAccess: SourceReadAccessRequest,
        connectionMetadata: Map<String, String>,
        description: (SourceDescriptor) -> String,
    ): MultiSourceSyncResponse {
        require(requestedKeys.isNotEmpty()) { "At least one source must be selected" }
        val discovered = connector.discoverSources()
        val duplicateIds = discovered.groupBy(SourceDescriptor::id).filterValues { it.size > 1 }.keys
        require(duplicateIds.isEmpty()) {
            "Connector returned duplicate source ids: ${duplicateIds.sorted().joinToString()}"
        }
        val selectedByKey = discovered
            .filter { it.metadata[descriptorKey] in requestedKeys }
            .associateBy { requireNotNull(it.metadata[descriptorKey]) }
        val missing = requestedKeys - selectedByKey.keys
        require(missing.isEmpty()) {
            "Selected sources are unavailable or inaccessible: ${missing.sorted().joinToString()}"
        }

        val selected = requestedKeys.sorted().map(selectedByKey::getValue)
        val sources = selected.map { descriptor ->
            val existing = existingSourceIfManageable(descriptor.id, principal)
            KnowledgeSource(
                id = descriptor.id,
                name = descriptor.displayName,
                type = sourceType,
                description = description(descriptor),
                baseUrl = descriptor.location,
                projectIds = descriptor.projectIds,
                authority = authority,
                status = existing?.status ?: SourceStatus.DISCONNECTED,
                accessPolicy = existing?.accessPolicy ?: sourceAccessPolicy(principal, requestedAccess),
                metadata = descriptor.metadata + connectionMetadata,
                createdAt = existing?.createdAt ?: Instant.now(),
                updatedAt = Instant.now(),
                lastSyncedAt = existing?.lastSyncedAt,
            ).also { repository.upsertSource(it) }
        }

        val responses = sources.zip(selected).map { (source, descriptor) ->
            enqueueSourceSync(
                source = source,
                principal = principal,
                connector = FixedDiscoveryConnector(connector, descriptor),
            )
        }
        return MultiSourceSyncResponse(responses)
    }

    private suspend fun enqueueSourceSync(
        source: KnowledgeSource,
        principal: RequestPrincipal,
        connector: SourceConnector,
    ): SourceSyncResponse {
        var syncing: KnowledgeSource? = null
        return try {
            val queued = runtime.backgroundSyncRunner.enqueue(
                sourceId = source.id,
                onQueued = { syncing = updateSourceStatus(source.id, SourceStatus.SYNCING) },
                onFailure = { safeFailure ->
                    updateSourceStatus(
                        sourceId = source.id,
                        status = SourceStatus.DEGRADED,
                        error = SYNC_FAILURE_MESSAGE,
                        errorStage = safeFailure.stage,
                        errorCode = safeFailure.code,
                    )
                },
            ) {
                updateSourceStatus(source.id, SourceStatus.SYNCING)
                val report = runtime.synchronize(connector, setOf(source.id))
                val item = report.sources.singleOrNull()
                    ?: error("Connector did not return one sync result")
                updateSourceStatus(source.id, SourceStatus.ACTIVE)
                SyncCompletion(
                    documentsSeen = item.discoveredDocumentCount,
                    chunksWritten = item.indexedChunkCount,
                    warnings = item.warnings,
                )
            }
            SourceSyncResponse(
                source = (syncing ?: requireNotNull(repository.getSource(source.id, maintenancePrincipal)))
                    .toView(documentCount(source.id, principal)),
                syncRun = queued.toView(),
            )
        } catch (failure: Exception) {
            updateSourceStatus(
                sourceId = source.id,
                status = SourceStatus.DEGRADED,
                error = SYNC_FAILURE_MESSAGE,
                errorStage = "sync_runner",
                errorCode = "sync.enqueue_failed",
            )
            throw failure
        }
    }

    private suspend fun updateSourceStatus(
        sourceId: String,
        status: SourceStatus,
        error: String? = null,
        errorStage: String? = null,
        errorCode: String? = null,
    ): KnowledgeSource {
        val current = repository.getSource(sourceId, maintenancePrincipal)
            ?: throw NoSuchElementException("Source not found")
        val clearedMetadata = current.metadata - setOf("lastError", "lastErrorStage", "lastErrorCode")
        val updated = current.copy(
            status = status,
            metadata = if (error == null) {
                clearedMetadata
            } else {
                clearedMetadata + buildMap {
                    put("lastError", error)
                    errorStage?.let { put("lastErrorStage", it) }
                    errorCode?.let { put("lastErrorCode", it) }
                }
            },
            updatedAt = Instant.now(),
        )
        repository.upsertSource(updated)
        return updated
    }

    private fun SyncRun.toView(): SyncRunView = SyncRunView(
        id = id,
        sourceId = sourceId,
        status = status.storageValue,
        mode = mode.storageValue,
        createdAt = createdAt.toString(),
        startedAt = startedAt?.toString(),
        finishedAt = finishedAt?.toString(),
        documentsSeen = documentsSeen,
        chunksWritten = chunksWritten,
        warnings = warnings,
        error = error,
        failureStage = failureStage,
        failureCode = failureCode,
    )

    private fun connectorFor(source: KnowledgeSource): SourceConnector = when (source.type) {
        SourceType.REPOSITORY -> runtime.repositoryConnector(
            sourceId = source.id,
            name = source.name,
            root = Path.of(
                source.metadata["canonicalRoot"]
                    ?: throw IllegalStateException("Repository source has no canonical root"),
            ),
            projectIds = source.projectIds,
            codeAllowGlobs = source.metadata["codeAllowGlobs"]?.lines()?.filter(String::isNotBlank).orEmpty(),
            codeDenyGlobs = source.metadata["codeDenyGlobs"]?.lines()?.filter(String::isNotBlank).orEmpty(),
        )

        SourceType.SLACK -> {
            val tokenReference = approvedSecretReference(
                source.requiredMetadata(SLACK_TOKEN_SECRET_REFERENCE),
            )
            val apiBaseUrl = source.metadata[SLACK_API_BASE_URL] ?: SlackApiTransportConfig().apiBaseUrl
            val workspaceBaseUrl = source.metadata[SLACK_WORKSPACE_BASE_URL]
            requireApprovedConnectorUrl(
                apiBaseUrl,
                runtime.settings.connectorSecurity.allowedSlackApiHosts,
            )
            workspaceBaseUrl?.let {
                requireApprovedConnectorUrl(
                    it,
                    runtime.settings.connectorSecurity.allowedSlackWorkspaceHosts,
                )
            }
            connectorFactory.slack(
                ManagedSlackConnectorConfig(
                    connector = SlackConnectorConfig(
                        workspaceId = source.requiredMetadata("workspaceId"),
                        workspaceName = source.requiredMetadata("workspaceName"),
                        projectIds = source.projectIds,
                        channelIds = setOf(source.requiredMetadata(SLACK_CHANNEL_ID)),
                        workspaceBaseUrl = workspaceBaseUrl,
                    ),
                    tokenSecretReference = tokenReference,
                    apiBaseUrl = apiBaseUrl,
                ),
            )
        }

        SourceType.CONFLUENCE -> {
            val baseUrl = source.requiredMetadata(CONFLUENCE_BASE_URL)
            val usernameReference = approvedSecretReference(
                source.requiredMetadata(CONFLUENCE_USERNAME_SECRET_REFERENCE),
            )
            val apiTokenReference = approvedSecretReference(
                source.requiredMetadata(CONFLUENCE_API_TOKEN_SECRET_REFERENCE),
            )
            requireApprovedConnectorUrl(
                baseUrl,
                runtime.settings.connectorSecurity.allowedConfluenceHosts,
            )
            connectorFactory.confluence(
                ManagedConfluenceConnectorConfig(
                    connector = ConfluenceConnectorConfig(
                        siteId = source.requiredMetadata("siteId"),
                        siteName = source.requiredMetadata("siteName"),
                        projectIds = source.projectIds,
                        spaceKeys = setOf(source.requiredMetadata(CONFLUENCE_SPACE_KEY)),
                        baseUrl = baseUrl,
                        additionalCql = CONFLUENCE_MANAGED_CONTENT_CQL,
                    ),
                    usernameSecretReference = usernameReference,
                    apiTokenSecretReference = apiTokenReference,
                ),
            )
        }

        SourceType.JIRA -> {
            val baseUrl = source.requiredMetadata(JIRA_BASE_URL)
            val usernameReference = approvedSecretReference(
                source.requiredMetadata(JIRA_USERNAME_SECRET_REFERENCE),
            )
            val apiTokenReference = approvedSecretReference(
                source.requiredMetadata(JIRA_API_TOKEN_SECRET_REFERENCE),
            )
            requireApprovedConnectorUrl(
                baseUrl,
                runtime.settings.connectorSecurity.allowedJiraHosts,
            )
            connectorFactory.jira(
                ManagedJiraConnectorConfig(
                    connector = JiraConnectorConfig(
                        siteId = source.requiredMetadata("siteId"),
                        siteName = source.requiredMetadata("siteName"),
                        projectIds = source.projectIds,
                        jiraProjectIds = setOf(source.requiredMetadata(JIRA_PROJECT_ID)),
                        baseUrl = baseUrl,
                    ),
                    usernameSecretReference = usernameReference,
                    apiTokenSecretReference = apiTokenReference,
                ),
            )
        }

    }

    private suspend fun accessibleProjectIds(
        requestedProjectIds: Set<String>,
        principal: RequestPrincipal,
    ): Set<String> {
        val projectIds = requestedProjectIds.ifEmpty { setOf(KnowledgeRuntime.DEFAULT_PROJECT_ID) }
        projectIds.forEach { projectId ->
            require(repository.getProject(projectId, principal) != null) {
                "Unknown or inaccessible project: $projectId"
            }
        }
        return projectIds
    }

    private suspend fun existingSourceIfManageable(
        sourceId: String,
        principal: RequestPrincipal,
    ): KnowledgeSource? {
        val existing = repository.getSource(sourceId, maintenancePrincipal) ?: return null
        requireManage(existing, principal)
        return existing
    }

    private fun requireManage(source: KnowledgeSource, principal: RequestPrincipal) {
        val denied = accessControl.isExplicitlyDenied(principal, source.accessPolicy, Permission.MANAGE)
        val allowed = accessControl.isAllowed(principal, source.accessPolicy, Permission.MANAGE)
        if (denied || (!allowed && !canManageSources(principal))) {
            throw ForbiddenException("You do not have permission to manage this source")
        }
    }

    private fun isSourceAdministratorEntry(entry: AclEntry): Boolean =
        entry.principalKind == PrincipalKind.ROLE && entry.principalId == SOURCE_ADMIN_ROLE

    private fun requireApprovedSecretReference(reference: SecretReference) {
        if (reference.name !in runtime.settings.connectorSecurity.allowedSecretReferences) {
            throw ForbiddenException(CONNECTOR_CONFIGURATION_DENIED)
        }
    }

    private fun approvedSecretReference(value: String): SecretReference {
        val reference = runCatching { SecretReference(value) }
            .getOrElse { throw ForbiddenException(CONNECTOR_CONFIGURATION_DENIED) }
        requireApprovedSecretReference(reference)
        return reference
    }

    private fun requireApprovedConnectorUrl(value: String, allowedHosts: Set<String>): String {
        val normalizedUrl = runCatching { requireSecureConnectorUrl(value, "Connector base URL") }
            .getOrElse { throw ForbiddenException(CONNECTOR_CONFIGURATION_DENIED) }
        val host = runCatching { URI(normalizedUrl).host?.let(::normalizeConnectorHost) }.getOrNull()
        if (host == null || host !in allowedHosts) {
            throw ForbiddenException(CONNECTOR_CONFIGURATION_DENIED)
        }
        return normalizedUrl
    }

    private fun sourceAccessPolicy(
        principal: RequestPrincipal,
        request: SourceReadAccessRequest,
    ): AccessPolicy = AccessPolicy(
        entries = stableEntries(
            buildList {
                principal.userId?.let { id ->
                    add(AclEntry(AclEffect.ALLOW, PrincipalKind.USER, id, Permission.READ))
                    add(AclEntry(AclEffect.ALLOW, PrincipalKind.USER, id, Permission.MANAGE))
                }
                principal.serviceId?.let { id ->
                    add(AclEntry(AclEffect.ALLOW, PrincipalKind.SERVICE, id, Permission.READ))
                    add(AclEntry(AclEffect.ALLOW, PrincipalKind.SERVICE, id, Permission.MANAGE))
                }
                addAll(administratorEntries())
                addAll(requestedReadEntries(request))
            },
        ),
    )

    private fun administratorEntries(): List<AclEntry> = listOf(
        AclEntry(AclEffect.ALLOW, PrincipalKind.ROLE, SOURCE_ADMIN_ROLE, Permission.MANAGE),
    )

    private fun requestedReadEntries(request: SourceReadAccessRequest): List<AclEntry> = buildList {
        request.users.sorted().forEach { add(AclEntry(AclEffect.ALLOW, PrincipalKind.USER, it)) }
        request.groups.sorted().forEach { add(AclEntry(AclEffect.ALLOW, PrincipalKind.GROUP, it)) }
        request.roles.sorted().forEach { add(AclEntry(AclEffect.ALLOW, PrincipalKind.ROLE, it)) }
        request.services.sorted().forEach { add(AclEntry(AclEffect.ALLOW, PrincipalKind.SERVICE, it)) }
    }

    private fun stableEntries(entries: List<AclEntry>): List<AclEntry> = entries
        .distinct()
        .sortedWith(
            compareBy<AclEntry>(
                { it.principalKind.ordinal },
                AclEntry::principalId,
                { it.permission.ordinal },
                { it.effect.ordinal },
            ),
        )

    private suspend fun documentCount(sourceId: String, principal: RequestPrincipal): Int =
        repository.countDocuments(
            DocumentQuery(
                scope = io.knowledgebase.storage.KnowledgeScope(
                    io.knowledgebase.storage.ScopeType.SOURCE,
                    sourceId,
                ),
            ),
            principal,
        )

    private fun KnowledgeSource.requiredMetadata(key: String): String =
        metadata[key]?.takeIf(String::isNotBlank)
            ?: throw IllegalStateException("${type.name.lowercase()} source $id has no $key metadata")

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private class FixedDiscoveryConnector(
        private val delegate: SourceConnector,
        private val source: SourceDescriptor,
    ) : SourceConnector {
        override val connectorType: String = delegate.connectorType

        override suspend fun discoverSources(): List<SourceDescriptor> = listOf(source)

        override suspend fun ingest(
            source: SourceDescriptor,
            checkpoint: ConnectorCheckpoint,
        ): ConnectorBatch = delegate.ingest(source, checkpoint)
    }

    private companion object {
        const val SOURCE_ADMIN_ROLE = "knowledge-admin"
        const val LOCAL_DEVELOPMENT_OPERATOR = "local-user"
        const val CONNECTOR_CONFIGURATION_DENIED = "Connector configuration is not permitted"
        const val SYNC_FAILURE_MESSAGE = "Synchronization failed; inspect operator logs"

        const val SLACK_CHANNEL_ID = "channelId"
        const val SLACK_TOKEN_SECRET_REFERENCE = "slack.tokenSecretReference"
        const val SLACK_API_BASE_URL = "slack.apiBaseUrl"
        const val SLACK_WORKSPACE_BASE_URL = "slack.workspaceBaseUrl"

        const val CONFLUENCE_SPACE_KEY = "spaceKey"
        const val CONFLUENCE_MANAGED_CONTENT_CQL = "type = page"
        const val CONFLUENCE_BASE_URL = "confluence.baseUrl"
        const val CONFLUENCE_USERNAME_SECRET_REFERENCE = "confluence.usernameSecretReference"
        const val CONFLUENCE_API_TOKEN_SECRET_REFERENCE = "confluence.apiTokenSecretReference"

        const val JIRA_PROJECT_ID = "projectId"
        const val JIRA_PROJECT_KEY = "projectKey"
        const val JIRA_BASE_URL = "jira.baseUrl"
        const val JIRA_USERNAME_SECRET_REFERENCE = "jira.usernameSecretReference"
        const val JIRA_API_TOKEN_SECRET_REFERENCE = "jira.apiTokenSecretReference"
    }
}

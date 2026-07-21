package io.knowledgebase

import io.knowledgebase.ai.ChatModel
import io.knowledgebase.ai.CopilotCliChatModel
import io.knowledgebase.ai.EmbeddingModel
import io.knowledgebase.ai.HashEmbeddingModel
import io.knowledgebase.ai.KtorAiHttpTransport
import io.knowledgebase.ai.OpenAiCompatibleChatModel
import io.knowledgebase.ai.OpenAiCompatibleEmbeddingModel
import io.knowledgebase.api.AnswerStore
import io.knowledgebase.api.InMemoryAnswerStore
import io.knowledgebase.api.InMemoryPageStore
import io.knowledgebase.api.PageStore
import io.knowledgebase.api.PostgresAnswerStore
import io.knowledgebase.api.PostgresPageStore
import io.knowledgebase.audit.AuditRecorder
import io.knowledgebase.audit.AuditStore
import io.knowledgebase.audit.InMemoryAuditStore
import io.knowledgebase.audit.PostgresAuditStore
import io.knowledgebase.chunking.ContextualDocumentChunker
import io.knowledgebase.config.AppSettings
import io.knowledgebase.config.StorageMode
import io.knowledgebase.connectors.ConnectorHttpClient
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.repository.LocalRepositoryConnector
import io.knowledgebase.connectors.repository.LocalRepositoryConnectorConfig
import io.knowledgebase.ingestion.CocoIndexDefaults
import io.knowledgebase.ingestion.CocoIndexProcessConfig
import io.knowledgebase.ingestion.CocoIndexRunner
import io.knowledgebase.ingestion.ConnectorCheckpointStore
import io.knowledgebase.ingestion.DefaultIngestionCoordinator
import io.knowledgebase.ingestion.InMemoryConnectorCheckpointStore
import io.knowledgebase.ingestion.IngestionCoordinator
import io.knowledgebase.ingestion.JsonStdinCocoIndexRunner
import io.knowledgebase.ingestion.KnowledgeIngestionSink
import io.knowledgebase.ingestion.PostgresConnectorCheckpointStore
import io.knowledgebase.ingestion.ProseEmbeddingBackfillRunner
import io.knowledgebase.ingestion.ProseEmbeddingBackfillStatus
import io.knowledgebase.model.KnowledgeProject
import io.knowledgebase.retrieval.ExtractiveAnswerSynthesizer
import io.knowledgebase.retrieval.HeuristicCandidateReranker
import io.knowledgebase.retrieval.HybridKnowledgeSearchEngine
import io.knowledgebase.retrieval.KnowledgeAnswerService
import io.knowledgebase.retrieval.KnowledgeSearchEngine
import io.knowledgebase.retrieval.ModelAnswerSynthesizer
import io.knowledgebase.retrieval.ModelCandidateReranker
import io.knowledgebase.retrieval.NeighborChunkProvider
import io.knowledgebase.retrieval.NeighborContextExpander
import io.knowledgebase.search.CocoIndexSearchChannel
import io.knowledgebase.search.RepositoryLexicalChannel
import io.knowledgebase.search.RepositorySemanticChannel
import io.knowledgebase.security.AccessPolicy
import io.knowledgebase.security.DefaultAccessControl
import io.knowledgebase.security.AclEffect
import io.knowledgebase.security.AclEntry
import io.knowledgebase.security.Permission
import io.knowledgebase.security.PrincipalKind
import io.knowledgebase.security.RequestPrincipal
import io.knowledgebase.security.systemMaintenancePrincipal
import io.knowledgebase.storage.Database
import io.knowledgebase.storage.DatabaseSettings
import io.knowledgebase.storage.InMemoryKnowledgeRepository
import io.knowledgebase.storage.KnowledgeRepository
import io.knowledgebase.storage.PostgresKnowledgeRepository
import io.knowledgebase.storage.EmbeddingGenerationStatus
import io.knowledgebase.sync.BackgroundSyncRunner
import io.knowledgebase.sync.InMemorySyncRunStore
import io.knowledgebase.sync.PostgresSyncRunStore
import io.knowledgebase.sync.SyncRunStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.HttpTimeout
import io.ktor.serialization.kotlinx.json.json
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

class KnowledgeRuntime(
    val settings: AppSettings,
) : AutoCloseable {
    val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }
    val httpClient: HttpClient = HttpClient(CIO) {
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout)
        expectSuccess = true
    }
    val connectorHttpClient: HttpClient = ConnectorHttpClient.create()
    private val database: Database? = when (settings.storageMode) {
        StorageMode.MEMORY -> null
        StorageMode.POSTGRES -> Database(
            DatabaseSettings(
                jdbcUrl = requireNotNull(settings.databaseUrl) {
                    "knowledge.databaseUrl is required in postgres mode"
                },
                username = settings.databaseUser,
                password = settings.databasePassword,
            ),
        )
    }
    private val repositoryAccessControl = DefaultAccessControl()
    val repository: KnowledgeRepository = database
        ?.let { PostgresKnowledgeRepository(it, repositoryAccessControl) }
        ?: InMemoryKnowledgeRepository(repositoryAccessControl)
    val answerStore: AnswerStore = database
        ?.let(::PostgresAnswerStore)
        ?: InMemoryAnswerStore()
    val pageStore: PageStore = database
        ?.let(::PostgresPageStore)
        ?: InMemoryPageStore(answerStore)
    val auditStore: AuditStore = database
        ?.let { PostgresAuditStore(it, json) }
        ?: InMemoryAuditStore()
    val auditRecorder: AuditRecorder = AuditRecorder(auditStore)
    val syncRunStore: SyncRunStore = database
        ?.let { PostgresSyncRunStore(it, json) }
        ?: InMemorySyncRunStore()
    val backgroundSyncRunner = BackgroundSyncRunner(
        store = syncRunStore,
        maxConcurrentRuns = settings.syncConcurrency,
        maxRunDuration = settings.syncRunTimeout,
    )
    private val checkpointStore: ConnectorCheckpointStore = database
        ?.let(::PostgresConnectorCheckpointStore)
        ?: InMemoryConnectorCheckpointStore()
    private val copilotWorkingDirectory: Path? = if (settings.copilotCli.enabled) {
        createCopilotWorkingDirectory()
    } else {
        null
    }
    val embeddingModel: EmbeddingModel
    val chatModel: ChatModel?
    val synthesisModel: ChatModel?
    val embeddingProviderDescription: String
    val codeEmbeddingGeneration: String?
    val answerSynthesisDescription: String
    val answerService: KnowledgeAnswerService
    val searchEngine: KnowledgeSearchEngine
    val proseEmbeddingBackfill: ProseEmbeddingBackfillRunner?
    private val cocoIndexRunner: CocoIndexRunner?
    private val ingestionCoordinator: IngestionCoordinator

    init {
        runBlocking {
            repository.initialize()
            val interruptedSourceIds = syncRunStore.interruptedSourceIds()
            backgroundSyncRunner.recoverInterrupted()
            markInterruptedSourcesDegraded(interruptedSourceIds)
        }
        val transport = KtorAiHttpTransport(httpClient)
        embeddingModel = if (settings.embedding.configured) {
            OpenAiCompatibleEmbeddingModel(
                baseUrl = requireNotNull(settings.embedding.baseUrl),
                apiKeyProvider = { settings.embedding.apiKey },
                name = settings.embedding.model,
                dimensions = settings.embedding.dimensions,
                transport = transport,
                generation = settings.embedding.generation,
                revision = settings.embedding.revision,
                documentInputContract = settings.embedding.documentInputContract,
                queryInputContract = settings.embedding.queryInputContract,
                documentRequestTimeoutMillis = settings.embedding.documentTimeout.toMillis(),
                queryRequestTimeoutMillis = settings.embedding.queryTimeout.toMillis(),
                healthRequestTimeoutMillis = settings.embedding.healthTimeout.toMillis(),
                sendInputType = true,
                requireProviderIdentity = true,
            )
        } else {
            HashEmbeddingModel()
        }
        chatModel = if (settings.ai.configured) {
            OpenAiCompatibleChatModel(
                baseUrl = requireNotNull(settings.ai.baseUrl),
                apiKeyProvider = { settings.ai.apiKey },
                name = settings.ai.chatModel,
                transport = transport,
            )
        } else {
            null
        }
        embeddingProviderDescription = if (settings.embedding.configured) {
            "neural:${embeddingModel.name}:${embeddingModel.generation}:${embeddingModel.dimensions}"
        } else {
            "deterministic:${embeddingModel.name}:${embeddingModel.dimensions}"
        }
        codeEmbeddingGeneration = embeddingModel.revision?.let { revision ->
            "${embeddingModel.name}@$revision:code:384"
        }.takeIf { settings.embedding.configured }
        runBlocking {
            validateConfiguredEmbeddingGeneration()
            validateConfiguredCodeEmbeddingGeneration()
        }
        synthesisModel = if (settings.copilotCli.enabled) {
            CopilotCliChatModel(
                executable = settings.copilotCli.executable,
                name = settings.copilotCli.model,
                reasoningEffort = settings.copilotCli.reasoningEffort,
                timeout = settings.copilotCli.timeout,
                workingDirectory = requireNotNull(copilotWorkingDirectory),
            )
        } else {
            chatModel
        }
        answerSynthesisDescription = when {
            settings.copilotCli.enabled ->
                "copilot-cli:${settings.copilotCli.model}:${settings.copilotCli.reasoningEffort}"
            synthesisModel != null -> "model:${synthesisModel.name}"
            else -> "extractive"
        }

        cocoIndexRunner = if (settings.storageMode == StorageMode.POSTGRES) {
            JsonStdinCocoIndexRunner(
                CocoIndexProcessConfig(
                    command = settings.cocoIndexCommand,
                    workingDirectory = resolveCocoIndexWorkingDirectory(settings.cocoIndexWorkingDirectory),
                    requiredInheritedEnvironment = setOf("POSTGRES_URL"),
                    timeout = settings.cocoIndexProcessTimeout,
                ),
                json = json,
            )
        } else {
            null
        }

        val sink = KnowledgeIngestionSink(
            repository = repository,
            chunker = ContextualDocumentChunker(),
            embeddingModel = embeddingModel,
        )
        ingestionCoordinator = DefaultIngestionCoordinator(checkpointStore, sink)

        val channels = buildList {
            add(RepositoryLexicalChannel(repository))
            add(RepositorySemanticChannel(repository, embeddingModel))
            settings.cocoIndexBaseUrl?.let {
                add(CocoIndexSearchChannel(repository, httpClient, it, settings.cocoIndexToken))
            }
        }
        val reranker = chatModel
            ?.let { ModelCandidateReranker(it, HeuristicCandidateReranker(), maximumModelCandidates = 20) }
            ?: HeuristicCandidateReranker()
        val neighborProvider = NeighborChunkProvider { documentId, ordinal, radius, principal ->
            repository.neighbors(documentId, ordinal, radius, principal).map { it.chunk }
        }
        searchEngine = HybridKnowledgeSearchEngine(
            channels = channels,
            reranker = reranker,
            contextExpander = NeighborContextExpander(neighborProvider),
        )
        val extractive = ExtractiveAnswerSynthesizer()
        val synthesizer = synthesisModel?.let { ModelAnswerSynthesizer(it, extractive) } ?: extractive
        answerService = KnowledgeAnswerService(searchEngine, synthesizer)

        runBlocking {
            ensureDefaultProject()
        }
        proseEmbeddingBackfill = if (
            settings.storageMode == StorageMode.POSTGRES && settings.embedding.configured
        ) {
            ProseEmbeddingBackfillRunner(repository, embeddingModel).also { it.start() }
        } else {
            null
        }
    }

    suspend fun synchronize(
        connector: SourceConnector,
        sourceIds: Set<String>? = null,
    ) = ingestionCoordinator.synchronize(connector, sourceIds)

    suspend fun checkReady() {
        repository.listProjects(systemMaintenancePrincipal("readiness"))
        validateConfiguredEmbeddingGeneration()
        validateConfiguredCodeEmbeddingGeneration()
        embeddingModel.checkReady()
    }

    fun proseEmbeddingBackfillStatus(): ProseEmbeddingBackfillStatus? =
        proseEmbeddingBackfill?.snapshot()

    suspend fun codeEmbeddingStatus(): String = codeEmbeddingGeneration
        ?.let { repository.embeddingGenerationIdentity(it)?.status?.name?.lowercase() }
        ?: "not_configured"

    fun repositoryConnector(
        sourceId: String,
        name: String,
        root: Path,
        projectIds: Set<String>,
        codeAllowGlobs: List<String> = emptyList(),
        codeDenyGlobs: List<String> = emptyList(),
    ): LocalRepositoryConnector {
        val indexCode = cocoIndexRunner != null
        val config = LocalRepositoryConnectorConfig(
            sourceId = sourceId,
            displayName = name,
            repositoryRoot = root.toAbsolutePath().normalize(),
            allowedRoots = settings.allowedRepositoryRoots,
            projectIds = projectIds.ifEmpty { setOf(DEFAULT_PROJECT_ID) },
            codeAllowGlobs = codeAllowGlobs.ifEmpty { CocoIndexDefaults.allowGlobs },
            codeDenyGlobs = (
                CocoIndexDefaults.denyGlobs + codeDenyGlobs
            ).distinct(),
            indexCode = indexCode,
        )
        return LocalRepositoryConnector(config, cocoIndexRunner)
    }

    override fun close() {
        try {
            proseEmbeddingBackfill?.close()
        } finally {
            try {
                backgroundSyncRunner.close()
            } finally {
                try {
                    runBlocking { markInterruptedSourcesDegraded() }
                } finally {
                    try {
                        connectorHttpClient.close()
                    } finally {
                        try {
                            httpClient.close()
                        } finally {
                            try {
                                repository.close()
                            } finally {
                                copilotWorkingDirectory?.let { directory ->
                                    deleteCopilotWorkingDirectory(directory)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun validateConfiguredEmbeddingGeneration() {
        if (settings.storageMode != StorageMode.POSTGRES) return
        val generation = repository.embeddingGenerationIdentity(embeddingModel.generation)
            ?: throw IllegalStateException("Configured prose embedding generation is not registered")
        check(
            generation.space == embeddingModel.space &&
                generation.inputContract == embeddingModel.documentInputContract &&
                generation.corpus == "prose" &&
                generation.storageProjection == "prose_chunk_embeddings",
        ) {
            "Configured prose embedding generation is incompatible with repository storage"
        }
        check(generation.status in setOf(EmbeddingGenerationStatus.BUILDING, EmbeddingGenerationStatus.ACTIVE)) {
            "Configured prose embedding generation is not usable"
        }
    }

    private suspend fun validateConfiguredCodeEmbeddingGeneration() {
        if (settings.storageMode != StorageMode.POSTGRES) return
        val generationId = requireNotNull(codeEmbeddingGeneration) {
            "PostgreSQL mode requires a configured code embedding generation"
        }
        val generation = repository.embeddingGenerationIdentity(generationId)
            ?: throw IllegalStateException("Configured code embedding generation is not registered")
        check(
            generation.space.model == embeddingModel.name &&
                generation.space.revision == embeddingModel.revision &&
                generation.space.dimensions == 384 &&
                generation.inputContract == embeddingModel.documentInputContract &&
                generation.corpus == "code" &&
                generation.storageProjection == "code_chunk_embeddings",
        ) {
            "Configured code embedding generation is incompatible with repository storage"
        }
        check(generation.status in setOf(EmbeddingGenerationStatus.BUILDING, EmbeddingGenerationStatus.ACTIVE)) {
            "Configured code embedding generation is not usable"
        }
    }

    private suspend fun markInterruptedSourcesDegraded(
        interruptedSourceIds: Set<String> = emptySet(),
    ) {
        val maintenance = systemMaintenancePrincipal("sync-recovery")
        repository.listSources(maintenance)
            .filter {
                it.id in interruptedSourceIds || it.status == io.knowledgebase.model.SourceStatus.SYNCING
            }
            .forEach { source ->
                repository.upsertSource(
                    source.copy(
                        status = io.knowledgebase.model.SourceStatus.DEGRADED,
                        metadata = source.metadata + mapOf(
                            "lastError" to INTERRUPTED_SOURCE_ERROR,
                            "lastErrorStage" to "sync_runner",
                            "lastErrorCode" to "sync.interrupted",
                        ),
                        updatedAt = java.time.Instant.now(),
                    ),
                )
            }
    }

    private suspend fun ensureDefaultProject() {
        val maintenance = systemMaintenancePrincipal("runtime")
        if (repository.getProject(DEFAULT_PROJECT_ID, maintenance) == null) {
            repository.upsertProject(
                KnowledgeProject(
                    id = DEFAULT_PROJECT_ID,
                    slug = "all-knowledge",
                    name = "All knowledge",
                    description = "The default scope for approved organizational sources.",
                    accessPolicy = AccessPolicy.public(),
                ),
            )
        }
    }

    companion object {
        const val DEFAULT_PROJECT_ID = "all-knowledge"
        const val INTERRUPTED_SOURCE_ERROR = "Synchronization was interrupted; inspect operator logs"

        fun managedPolicy(principal: RequestPrincipal): AccessPolicy {
            val entries = buildList {
                principal.userId?.let { userId ->
                    add(AclEntry(AclEffect.ALLOW, PrincipalKind.USER, userId, Permission.READ))
                    add(AclEntry(AclEffect.ALLOW, PrincipalKind.USER, userId, Permission.MANAGE))
                }
                principal.serviceId?.let { serviceId ->
                    add(AclEntry(AclEffect.ALLOW, PrincipalKind.SERVICE, serviceId, Permission.READ))
                    add(AclEntry(AclEffect.ALLOW, PrincipalKind.SERVICE, serviceId, Permission.MANAGE))
                }
            }
            return if (entries.isEmpty()) AccessPolicy.denyAll() else AccessPolicy(entries)
        }
    }
}

internal fun createCopilotWorkingDirectory(
    temporaryRoot: Path = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize(),
): Path {
    require(temporaryRoot.isAbsolute && Files.isDirectory(temporaryRoot)) {
        "Copilot temporary root is unavailable"
    }
    val permissions = PosixFilePermissions.asFileAttribute(
        PosixFilePermissions.fromString("rwx------"),
    )
    return if ("posix" in temporaryRoot.fileSystem.supportedFileAttributeViews()) {
        Files.createTempDirectory(temporaryRoot, "knowledge-copilot-", permissions)
    } else {
        Files.createTempDirectory(temporaryRoot, "knowledge-copilot-")
    }.toAbsolutePath().normalize()
}

internal fun deleteCopilotWorkingDirectory(directory: Path) {
    val target = directory.toAbsolutePath().normalize()
    require(target.fileName?.toString()?.startsWith("knowledge-copilot-") == true) {
        "Refusing to clean an unexpected Copilot working directory"
    }
    if (!Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(
        target,
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(directory: Path, failure: IOException?): FileVisitResult {
                if (failure != null) throw failure
                Files.delete(directory)
                return FileVisitResult.CONTINUE
            }
        },
    )
}

internal fun resolveCocoIndexWorkingDirectory(
    configured: Path?,
    launchDirectory: Path = Path.of("").toAbsolutePath().normalize(),
): Path? {
    configured?.toAbsolutePath()?.normalize()?.let { directory ->
        require(Files.isDirectory(directory)) {
            "Configured CocoIndex working directory is unavailable"
        }
        return directory
    }
    return listOf(
        launchDirectory.resolve("indexer"),
        launchDirectory.resolve("../indexer").normalize(),
    ).firstOrNull(Files::isDirectory)
}

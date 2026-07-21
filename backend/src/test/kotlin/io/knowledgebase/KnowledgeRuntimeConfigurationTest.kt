package io.knowledgebase

import io.knowledgebase.ai.CopilotCliChatModel
import io.knowledgebase.ai.HashEmbeddingModel
import io.knowledgebase.ai.OpenAiCompatibleEmbeddingModel
import io.knowledgebase.config.AiSettings
import io.knowledgebase.config.AppSettings
import io.knowledgebase.config.CopilotCliSettings
import io.knowledgebase.config.EmbeddingSettings
import io.knowledgebase.config.StorageMode
import io.knowledgebase.config.cocoIndexProcessTimeoutFrom
import io.knowledgebase.config.copilotCliSettingsFrom
import io.knowledgebase.config.embeddingSettingsFrom
import io.knowledgebase.config.syncConcurrencyFrom
import io.knowledgebase.config.syncRunTimeoutFrom
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class KnowledgeRuntimeConfigurationTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `explicit CocoIndex directory wins over launch directory discovery`() {
        val configured = temporaryDirectory.resolve("configured").createDirectory()
        temporaryDirectory.resolve("indexer").createDirectory()

        assertEquals(
            configured,
            resolveCocoIndexWorkingDirectory(configured, temporaryDirectory),
        )
    }

    @Test
    fun `missing explicit CocoIndex directory fails without exposing its path`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            resolveCocoIndexWorkingDirectory(
                temporaryDirectory.resolve("confidential-location"),
                temporaryDirectory,
            )
        }

        assertEquals("Configured CocoIndex working directory is unavailable", failure.message)
    }

    @Test
    fun `discovery returns null instead of an invented missing directory`() {
        val launchDirectory = temporaryDirectory.resolve("isolated").createDirectory()

        assertNull(resolveCocoIndexWorkingDirectory(null, launchDirectory))
        assertEquals(false, Files.exists(launchDirectory.resolve("indexer")))
    }

    @Test
    fun `example quotes the multi-token CocoIndex command for shell export`() {
        val repositoryRoot = generateSequence(Path.of("").toAbsolutePath().normalize()) { it.parent }
            .firstOrNull { Files.isRegularFile(it.resolve(".env.example")) }
        val assignment = assertNotNull(repositoryRoot)
            .resolve(".env.example")
            .toFile()
            .readLines()
            .single { it.startsWith("KNOWLEDGE_COCOINDEX_COMMAND=") }

        assertEquals(
            "KNOWLEDGE_COCOINDEX_COMMAND=\"../.venv-indexer/bin/knowledge-code-indexer sync\"",
            assignment,
        )
    }

    @Test
    fun `Copilot CLI demo defaults to GPT 5_5 with xhigh reasoning`() {
        val settings = CopilotCliSettings()

        assertEquals(false, settings.enabled)
        assertEquals("copilot", settings.executable)
        assertEquals("gpt-5.5", settings.model)
        assertEquals("xhigh", settings.reasoningEffort)
        assertEquals(Duration.ofMinutes(5), settings.timeout)
    }

    @Test
    fun `malformed Copilot CLI environment fails closed`() {
        val enabled = assertFailsWith<IllegalArgumentException> {
            copilotCliSettingsFrom(mapOf("KNOWLEDGE_COPILOT_CLI_ENABLED" to "yes"))
        }
        val timeout = assertFailsWith<IllegalArgumentException> {
            copilotCliSettingsFrom(mapOf("KNOWLEDGE_COPILOT_TIMEOUT_SECONDS" to "five minutes"))
        }

        assertEquals("KNOWLEDGE_COPILOT_CLI_ENABLED must be true or false", enabled.message)
        assertEquals("KNOWLEDGE_COPILOT_TIMEOUT_SECONDS must be an integer", timeout.message)
    }

    @Test
    fun `sync concurrency defaults to two and is strictly bounded`() {
        assertEquals(2, syncConcurrencyFrom(null))
        assertEquals(7, syncConcurrencyFrom("7"))
        assertEquals(
            "KNOWLEDGE_SYNC_CONCURRENCY must be an integer",
            assertFailsWith<IllegalArgumentException> { syncConcurrencyFrom("many") }.message,
        )
        assertEquals(
            "Sync concurrency must be between 1 and 32",
            assertFailsWith<IllegalArgumentException> {
                localSettings().copy(syncConcurrency = 0)
            }.message,
        )
        assertEquals(
            "Sync concurrency must be between 1 and 32",
            assertFailsWith<IllegalArgumentException> {
                localSettings().copy(syncConcurrency = 33)
            }.message,
        )
    }

    @Test
    fun `sync run timeout defaults to one hour and is strictly bounded`() {
        assertEquals(Duration.ofHours(1), syncRunTimeoutFrom(null))
        assertEquals(Duration.ofMinutes(15), syncRunTimeoutFrom("900"))
        assertEquals(
            "KNOWLEDGE_SYNC_RUN_TIMEOUT_SECONDS must be an integer",
            assertFailsWith<IllegalArgumentException> { syncRunTimeoutFrom("later") }.message,
        )
        assertEquals(
            "Sync run timeout must be between 60 seconds and 24 hours",
            assertFailsWith<IllegalArgumentException> {
                localSettings().copy(syncRunTimeout = Duration.ofSeconds(59))
            }.message,
        )
        assertEquals(
            "Sync run timeout must be between 60 seconds and 24 hours",
            assertFailsWith<IllegalArgumentException> {
                localSettings().copy(syncRunTimeout = Duration.ofHours(25))
            }.message,
        )
    }

    @Test
    fun `CocoIndex process timeout is bounded and shorter than the source run`() {
        assertEquals(Duration.ofMinutes(45), cocoIndexProcessTimeoutFrom(null))
        assertEquals(Duration.ofMinutes(50), cocoIndexProcessTimeoutFrom("3000"))
        assertEquals(
            "KNOWLEDGE_COCOINDEX_PROCESS_TIMEOUT_SECONDS must be an integer",
            assertFailsWith<IllegalArgumentException> {
                cocoIndexProcessTimeoutFrom("eventually")
            }.message,
        )
        assertEquals(
            "CocoIndex process timeout must be between 60 seconds and 24 hours",
            assertFailsWith<IllegalArgumentException> {
                localSettings().copy(cocoIndexProcessTimeout = Duration.ofSeconds(59))
            }.message,
        )
        assertEquals(
            "CocoIndex process timeout must be between 60 seconds and 24 hours",
            assertFailsWith<IllegalArgumentException> {
                localSettings().copy(cocoIndexProcessTimeout = Duration.ofHours(24).plusSeconds(1))
            }.message,
        )
        assertEquals(
            "CocoIndex process timeout must be shorter than the sync run timeout",
            assertFailsWith<IllegalArgumentException> {
                localSettings().copy(
                    syncRunTimeout = Duration.ofMinutes(45),
                    cocoIndexProcessTimeout = Duration.ofMinutes(45),
                )
            }.message,
        )
        assertEquals(
            "CocoIndex process timeout must be shorter than the sync run timeout",
            assertFailsWith<IllegalArgumentException> {
                localSettings().copy(
                    syncRunTimeout = Duration.ofMinutes(45),
                    cocoIndexProcessTimeout = Duration.ofMinutes(46),
                )
            }.message,
        )
        assertEquals(
            Duration.ofMinutes(50),
            localSettings().copy(cocoIndexProcessTimeout = Duration.ofMinutes(50)).cocoIndexProcessTimeout,
        )
    }

    @Test
    fun `Copilot CLI demo cannot share the backend operating-system account across principals`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            localSettings(
                requirePrincipalHeader = true,
                copilotCli = CopilotCliSettings(enabled = true),
            )
        }

        assertEquals(
            "Copilot CLI synthesis is restricted to the single-user local demo mode",
            failure.message,
        )
    }

    @Test
    fun `Copilot CLI demo requires loopback and rejects caller-selected identities`() {
        val nonLoopback = assertFailsWith<IllegalArgumentException> {
            localSettings(
                copilotCli = CopilotCliSettings(enabled = true),
                bindHost = "0.0.0.0",
            )
        }
        assertEquals(
            "Copilot CLI synthesis requires KNOWLEDGE_BIND_HOST=127.0.0.1",
            nonLoopback.message,
        )

        val settings = localSettings(copilotCli = CopilotCliSettings(enabled = true))
        val local = resolveRequestPrincipal(settings, null, null, emptySet(), emptySet())
        assertEquals("local-user", local.userId)
        assertTrue(local.groupIds.isEmpty())
        assertTrue(local.roleIds.isEmpty())
        assertEquals(
            local,
            resolveRequestPrincipal(settings, "local-user", null, emptySet(), emptySet()),
        )
        assertFailsWith<IllegalArgumentException> {
            resolveRequestPrincipal(
                settings,
                userId = "selected-user",
                serviceId = null,
                groupIds = setOf("selected-group"),
                roleIds = setOf("knowledge-admin"),
            )
        }
    }

    @Test
    fun `Copilot CLI demo excludes the generic hosted chat provider`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            localSettings(
                copilotCli = CopilotCliSettings(enabled = true),
                ai = AiSettings(
                    baseUrl = "https://model.example.test/v1",
                    apiKey = "configured-secret",
                    chatModel = "hosted-model",
                ),
            )
        }

        assertEquals(
            "Copilot CLI demo cannot be combined with the hosted chat provider",
            failure.message,
        )
    }

    @Test
    fun `Copilot CLI changes synthesis only while local retrieval models remain deterministic`() {
        var workingDirectory: Path? = null
        KnowledgeRuntime(
            localSettings(copilotCli = CopilotCliSettings(enabled = true)),
        ).use { runtime ->
            assertIs<HashEmbeddingModel>(runtime.embeddingModel)
            assertNull(runtime.chatModel)
            val model = assertIs<CopilotCliChatModel>(runtime.synthesisModel)
            workingDirectory = model.workingDirectory
            assertTrue(Files.isDirectory(model.workingDirectory))
            assertTrue(model.workingDirectory.fileName.toString().startsWith("knowledge-copilot-"))
            Files.list(model.workingDirectory).use { entries -> assertEquals(0, entries.count()) }
            if ("posix" in model.workingDirectory.fileSystem.supportedFileAttributeViews()) {
                assertEquals(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"),
                    Files.getPosixFilePermissions(model.workingDirectory),
                )
            }
            val nested = Files.createDirectory(model.workingDirectory.resolve("nested"))
            Files.writeString(nested.resolve("session-state"), "synthetic state")
            assertEquals("copilot-cli:gpt-5.5:xhigh", runtime.answerSynthesisDescription)
        }
        assertFalse(Files.exists(requireNotNull(workingDirectory)))
    }

    @Test
    fun `Granite embedding settings are pinned and allow tokenless exact loopback only`() {
        val local = embeddingSettingsFrom(
            mapOf("KNOWLEDGE_EMBEDDING_BASE_URL" to "http://127.0.0.1:8091/v1"),
        )

        assertTrue(local.configured)
        assertEquals(EmbeddingSettings.DEFAULT_MODEL, local.model)
        assertEquals(EmbeddingSettings.DEFAULT_REVISION, local.revision)
        assertEquals(EmbeddingSettings.DEFAULT_GENERATION, local.generation)
        assertEquals(768, local.dimensions)
        assertNull(local.apiKey)
        assertEquals("granite-retrieval-document-v1", local.documentInputContract)
        assertEquals(Duration.ofSeconds(120), local.documentTimeout)

        assertFailsWith<IllegalArgumentException> {
            embeddingSettingsFrom(
                mapOf("KNOWLEDGE_EMBEDDING_BASE_URL" to "https://embeddings.example.test/v1"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            embeddingSettingsFrom(
                mapOf("KNOWLEDGE_EMBEDDING_BASE_URL" to "http://127.0.0.1.example.test/v1"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            embeddingSettingsFrom(
                mapOf(
                    "KNOWLEDGE_EMBEDDING_BASE_URL" to "http://localhost:8091/v1",
                    "KNOWLEDGE_EMBEDDING_REVISION" to "main",
                ),
            )
        }
    }

    @Test
    fun `embedding sidecar reuses the CocoIndex token only for the same origin`() {
        val shared = embeddingSettingsFrom(
            mapOf(
                "KNOWLEDGE_EMBEDDING_BASE_URL" to "https://models.internal.test:9443/v1",
                "KNOWLEDGE_COCOINDEX_URL" to "https://models.internal.test:9443",
                "KNOWLEDGE_COCOINDEX_TOKEN" to "shared-token",
            ),
        )
        assertEquals("shared-token", shared.apiKey)

        assertFailsWith<IllegalArgumentException> {
            embeddingSettingsFrom(
                mapOf(
                    "KNOWLEDGE_EMBEDDING_BASE_URL" to "https://models.internal.test:9443/v1",
                    "KNOWLEDGE_COCOINDEX_URL" to "https://models.internal.test:9443",
                    "KNOWLEDGE_COCOINDEX_TOKEN" to "sidecar-token",
                    "KNOWLEDGE_EMBEDDING_API_KEY" to "drifting-token",
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            embeddingSettingsFrom(
                mapOf(
                    "KNOWLEDGE_EMBEDDING_BASE_URL" to "https://external.example.test/v1",
                    "KNOWLEDGE_COCOINDEX_URL" to "https://models.internal.test:9443",
                    "KNOWLEDGE_COCOINDEX_TOKEN" to "must-not-leak",
                ),
            )
        }
    }

    @Test
    fun `embedding timeouts and postgres provider requirements fail closed`() {
        assertFailsWith<IllegalArgumentException> {
            embeddingSettingsFrom(
                mapOf(
                    "KNOWLEDGE_EMBEDDING_BASE_URL" to "http://localhost:8091/v1",
                    "KNOWLEDGE_EMBEDDING_DOCUMENT_TIMEOUT_SECONDS" to "forever",
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            embeddingSettingsFrom(
                mapOf(
                    "KNOWLEDGE_EMBEDDING_BASE_URL" to "http://localhost:8091/v1",
                    "KNOWLEDGE_EMBEDDING_HEALTH_TIMEOUT_SECONDS" to "0",
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            localSettings().copy(
                storageMode = StorageMode.POSTGRES,
                databaseUrl = "jdbc:postgresql://localhost/knowledge",
            )
        }
    }

    @Test
    fun `chat and dedicated embedding providers are configured independently`() {
        KnowledgeRuntime(
            localSettings(
                ai = AiSettings("https://chat.example.test/v1", "chat-secret", "chat-test"),
            ),
        ).use { runtime ->
            assertIs<HashEmbeddingModel>(runtime.embeddingModel)
            assertNotNull(runtime.chatModel)
        }

        KnowledgeRuntime(
            localSettings(
                embedding = EmbeddingSettings(baseUrl = "http://127.0.0.1:8091/v1"),
            ),
        ).use { runtime ->
            val embedding = assertIs<OpenAiCompatibleEmbeddingModel>(runtime.embeddingModel)
            assertEquals(EmbeddingSettings.DEFAULT_GENERATION, embedding.generation)
            assertEquals(EmbeddingSettings.DEFAULT_REVISION, embedding.revision)
            assertEquals(768, embedding.dimensions)
            assertNull(runtime.chatModel)
        }
    }

    @Test
    fun `repository allowlist requires absolute roots`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            localSettings().copy(allowedRepositoryRoots = listOf(Path.of("relative-repository-root")))
        }

        assertEquals("Allowed repository roots must be absolute", failure.message)
    }

    private fun localSettings(
        requirePrincipalHeader: Boolean = false,
        copilotCli: CopilotCliSettings = CopilotCliSettings(),
        bindHost: String = "127.0.0.1",
        ai: AiSettings = AiSettings(null, null, "unused"),
        embedding: EmbeddingSettings = EmbeddingSettings(),
    ) = AppSettings(
        storageMode = StorageMode.MEMORY,
        databaseUrl = null,
        databaseUser = "knowledge",
        databasePassword = "knowledge",
        requirePrincipalHeader = requirePrincipalHeader,
        allowedRepositoryRoots = emptyList(),
        cocoIndexCommand = listOf("unused"),
        cocoIndexBaseUrl = null,
        ai = ai,
        embedding = embedding,
        copilotCli = copilotCli,
        bindHost = bindHost,
    )
}

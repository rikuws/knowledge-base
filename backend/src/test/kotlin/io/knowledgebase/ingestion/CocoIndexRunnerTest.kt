package io.knowledgebase.ingestion

import io.knowledgebase.sync.safeSyncFailureStage
import io.knowledgebase.sync.safeSyncFailureCode
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CocoIndexRunnerTest {
    @Test
    fun `default worker environment permits durable CocoIndex state configuration`() {
        val config = CocoIndexProcessConfig(command = listOf("knowledge-code-indexer", "sync"))

        assertTrue("COCOINDEX_DB" in config.allowedInheritedEnvironment)
        assertTrue("COCOINDEX_LMDB_MAX_DBS" in config.allowedInheritedEnvironment)
        assertTrue("COCOINDEX_LMDB_MAP_SIZE" in config.allowedInheritedEnvironment)
        assertTrue("HF_TOKEN" in config.allowedInheritedEnvironment)
        assertTrue("HUGGING_FACE_HUB_TOKEN" in config.allowedInheritedEnvironment)
        assertTrue("XDG_STATE_HOME" in config.allowedInheritedEnvironment)
        assertTrue("GRANITE_EMBED_MODEL" in config.allowedInheritedEnvironment)
        assertTrue("GRANITE_EMBED_REVISION" in config.allowedInheritedEnvironment)
        assertTrue("GRANITE_EMBED_DEVICE" in config.allowedInheritedEnvironment)
        assertTrue("GRANITE_EMBED_BATCH_SIZE" in config.allowedInheritedEnvironment)
        assertFalse("COCOINDEX_EMBED_MODEL" in config.allowedInheritedEnvironment)
    }

    @Test
    fun `sends lowercase mode and repository configuration through JSON stdin only`() = runBlocking {
        var captured: CocoIndexProcessInvocation? = null
        val transport = CocoIndexProcessTransport { invocation ->
            captured = invocation
            CocoIndexProcessResult(
                exitCode = 0,
                standardOutput = """{
                    "cursor":"next",
                    "targetRevision":"abc",
                    "contentFingerprint":"sha256:one",
                    "discoveredDocumentCount":4,
                    "indexedDocumentCount":2,
                    "indexedChunkCount":8,
                    "tombstoneCount":1,
                    "durationMillis":25,
                    "embeddingModel":"ibm-granite/granite-embedding-311m-multilingual-r2",
                    "embeddingRevision":"44399559930365213510b1ee2eb15ded83374f0e",
                    "embeddingGeneration":"ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:code:384",
                    "embeddingRole":"document",
                    "embeddingDimensions":384,
                    "embeddingInputContract":"granite-retrieval-document-v1"
                }""".trimIndent(),
                standardError = "",
                durationMillis = 30,
            )
        }
        val runner = JsonStdinCocoIndexRunner(
            config = CocoIndexProcessConfig(
                command = listOf("python", "-m", "knowledge_indexer.worker"),
                requiredInheritedEnvironment = setOf("POSTGRES_URL", "EMBEDDING_API_KEY"),
                allowedInheritedEnvironment = setOf("POSTGRES_URL", "EMBEDDING_API_KEY", "PATH"),
                timeout = Duration.ofSeconds(10),
            ),
            process = transport,
        )
        val request = CocoIndexRequest(
                operationId = "operation-1",
                sourceId = "source-1",
                projectIds = setOf("project-1"),
                canonicalRoot = Path.of("/workspace/repository").toString(),
                mode = CocoIndexMode.INCREMENTAL,
                previousCursor = "previous",
            )
        val result = runner.run(request)

        assertEquals("next", result.cursor)
        val receipt = result.toReceipt(request)
        assertTrue(receipt.targetTable?.matches(Regex("coco_code_[a-f0-9]{16}")) == true)
        assertTrue(receipt.documentTargetTable?.matches(Regex("coco_document_[a-f0-9]{16}")) == true)
        val invocation = requireNotNull(captured)
        assertEquals(listOf("python", "-m", "knowledge_indexer.worker"), invocation.command)
        assertFalse(invocation.command.any { "workspace" in it || "POSTGRES" in it })
        assertTrue("\"mode\":\"incremental\"" in invocation.standardInput)
        assertTrue("\"canonicalRoot\":\"/workspace/repository\"" in invocation.standardInput)
        assertTrue("\"maximumFileBytes\":2097152" in invocation.standardInput)
        assertTrue("\"maximumFileCount\":100000" in invocation.standardInput)
        assertTrue("\"maximumTotalBytes\":1073741824" in invocation.standardInput)
        assertTrue("\"maximumDirectoryCount\":100000" in invocation.standardInput)
        assertTrue("\"maximumTraversalDepth\":128" in invocation.standardInput)
        assertTrue("\"maximumVisitedEntryCount\":250000" in invocation.standardInput)
        assertFalse("EMBEDDING_API_KEY" in invocation.standardInput)
        assertEquals(setOf("POSTGRES_URL", "EMBEDDING_API_KEY"), invocation.requiredInheritedEnvironment)
        assertEquals(
            setOf("POSTGRES_URL", "EMBEDDING_API_KEY", "PATH"),
            invocation.allowedInheritedEnvironment,
        )
    }

    @Test
    fun `bounds code files and repository patterns before invoking worker`() {
        val base = CocoIndexRequest(
            operationId = "operation-1",
            sourceId = "source-1",
            projectIds = setOf("project-1"),
            canonicalRoot = "/workspace/repository",
        )

        assertEquals(2L * 1024 * 1024, base.maximumFileBytes)
        assertEquals(100_000, base.maximumFileCount)
        assertEquals(1024L * 1024 * 1024, base.maximumTotalBytes)
        assertEquals(100_000, base.maximumDirectoryCount)
        assertEquals(128, base.maximumTraversalDepth)
        assertEquals(250_000, base.maximumVisitedEntryCount)
        assertEquals(
            16L * 1024 * 1024,
            base.copy(maximumFileBytes = 16L * 1024 * 1024).maximumFileBytes,
        )
        assertFailsWith<IllegalArgumentException> {
            base.copy(maximumFileBytes = 16L * 1024 * 1024 + 1)
        }
        assertEquals(
            1_000_000,
            base.copy(maximumFileCount = 1_000_000).maximumFileCount,
        )
        assertFailsWith<IllegalArgumentException> {
            base.copy(maximumFileCount = 1_000_001)
        }
        assertEquals(
            16L * 1024 * 1024 * 1024,
            base.copy(maximumTotalBytes = 16L * 1024 * 1024 * 1024).maximumTotalBytes,
        )
        assertFailsWith<IllegalArgumentException> {
            base.copy(maximumTotalBytes = 16L * 1024 * 1024 * 1024 + 1)
        }
        assertEquals(
            1_000_000,
            base.copy(maximumDirectoryCount = 1_000_000).maximumDirectoryCount,
        )
        assertFailsWith<IllegalArgumentException> {
            base.copy(maximumDirectoryCount = 1_000_001)
        }
        assertEquals(512, base.copy(maximumTraversalDepth = 512).maximumTraversalDepth)
        assertFailsWith<IllegalArgumentException> {
            base.copy(maximumTraversalDepth = 513)
        }
        assertEquals(
            2_000_000,
            base.copy(maximumVisitedEntryCount = 2_000_000).maximumVisitedEntryCount,
        )
        assertFailsWith<IllegalArgumentException> {
            base.copy(maximumVisitedEntryCount = 2_000_001)
        }
        assertFailsWith<IllegalArgumentException> {
            base.copy(allowGlobs = List(129) { "src/$it/**/*.kt" })
        }
        assertFailsWith<IllegalArgumentException> {
            base.copy(allowGlobs = listOf("a".repeat(513)))
        }
        assertFailsWith<IllegalArgumentException> {
            base.copy(allowGlobs = listOf("/absolute/**/*.kt"))
        }
        assertFailsWith<IllegalArgumentException> {
            base.copy(allowGlobs = listOf("../outside/**/*.kt"))
        }
    }

    @Test
    fun `accepts only the bounded content-free worker warning`() {
        fun result(warnings: List<String>) = CocoIndexResult(
            cursor = "cursor",
            contentFingerprint = "fingerprint",
            discoveredDocumentCount = 1,
            indexedDocumentCount = 1,
            indexedChunkCount = 1,
            tombstoneCount = 0,
            durationMillis = 1,
            warnings = warnings,
            embeddingModel = "ibm-granite/granite-embedding-311m-multilingual-r2",
            embeddingRevision = "44399559930365213510b1ee2eb15ded83374f0e",
            embeddingGeneration = "ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:code:384",
            embeddingRole = "document",
            embeddingDimensions = 384,
            embeddingInputContract = "granite-retrieval-document-v1",
        )

        assertEquals(
            listOf("oversized_code_files_skipped:7"),
            result(listOf("oversized_code_files_skipped:7")).warnings,
        )
        assertFailsWith<IllegalArgumentException> {
            result(listOf("/private/confidential/Secret.kt"))
        }
        assertFailsWith<IllegalArgumentException> {
            result(listOf("oversized_code_files_skipped:0"))
        }
        assertFailsWith<IllegalArgumentException> {
            result(listOf("oversized_code_files_skipped:1", "another_warning"))
        }
    }

    @Test
    fun `worker process receives allowlisted environment only`() = runBlocking {
        val transport = JvmCocoIndexProcessTransport(
            parentEnvironment = mapOf(
                "REQUIRED_SENTINEL" to "required-value",
                "PATH" to "/usr/bin:/bin",
                "UNRELATED_SECRET_SENTINEL" to "must-not-leak",
            ),
        )
        val result = transport.execute(
            CocoIndexProcessInvocation(
                command = listOf("/usr/bin/env"),
                workingDirectory = null,
                standardInput = "",
                requiredInheritedEnvironment = setOf("REQUIRED_SENTINEL"),
                allowedInheritedEnvironment = setOf("REQUIRED_SENTINEL", "PATH"),
                timeout = Duration.ofSeconds(10),
                maximumOutputBytes = 16_384,
            ),
        )

        assertEquals(0, result.exitCode)
        assertTrue("REQUIRED_SENTINEL=required-value" in result.standardOutput)
        assertTrue("PATH=/usr/bin:/bin" in result.standardOutput)
        assertFalse("UNRELATED_SECRET_SENTINEL" in result.standardOutput)
    }

    @Test
    fun `worker launch failure is classified without exposing its path`() = runBlocking {
        val transport = JvmCocoIndexProcessTransport(parentEnvironment = emptyMap())
        val failure = assertFailsWith<CocoIndexLaunchException> {
            transport.execute(
                CocoIndexProcessInvocation(
                    command = listOf("/private/nonexistent-sensitive-path/knowledge-code-indexer"),
                    workingDirectory = null,
                    standardInput = "",
                    requiredInheritedEnvironment = emptySet(),
                    allowedInheritedEnvironment = emptySet(),
                    timeout = Duration.ofSeconds(1),
                    maximumOutputBytes = 1_024,
                ),
            )
        }

        assertEquals("CocoIndex worker could not be started", failure.message)
        assertFalse(failure.message.orEmpty().contains("sensitive-path"))
        assertEquals("cocoindex_process", safeSyncFailureStage(failure))
        assertFalse(safeSyncFailureStage(failure).contains("sensitive-path"))
        assertEquals("worker_launch", safeSyncFailureCode(failure))
    }

    @Test
    fun `worker timeout terminates its process`() = runBlocking {
        val startedProcess = AtomicReference<ProcessHandle>()
        val transport = JvmCocoIndexProcessTransport(
            parentEnvironment = emptyMap(),
            processStarted = startedProcess::set,
        )

        val failure = assertFailsWith<CocoIndexTimeoutException> {
            transport.execute(
                CocoIndexProcessInvocation(
                    command = listOf("/bin/sleep", "5"),
                    workingDirectory = null,
                    standardInput = "",
                    requiredInheritedEnvironment = emptySet(),
                    allowedInheritedEnvironment = emptySet(),
                    timeout = Duration.ofMillis(25),
                    maximumOutputBytes = 1_024,
                ),
            )
        }

        assertEquals("CocoIndex worker timed out", failure.message)
        assertFalse(requireNotNull(startedProcess.get()).isAlive)
    }

    @Test
    fun `caller cancellation promptly terminates worker and descendants`() = runBlocking {
        val startedProcess = AtomicReference<ProcessHandle>()
        val transport = JvmCocoIndexProcessTransport(
            parentEnvironment = emptyMap(),
            processStarted = startedProcess::set,
        )
        val invocation = CocoIndexProcessInvocation(
            command = listOf("/bin/sh", "-c", "/bin/sleep 5 & wait"),
            workingDirectory = null,
            standardInput = "",
            requiredInheritedEnvironment = emptySet(),
            allowedInheritedEnvironment = emptySet(),
            timeout = Duration.ofSeconds(10),
            maximumOutputBytes = 1_024,
        )

        withTimeout(2_000) {
            val execution = async { transport.execute(invocation) }
            val root = awaitStartedProcess(startedProcess)
            val descendants = withTimeout(500) {
                var found = root.descendants().toList()
                while (found.isEmpty()) {
                    delay(2)
                    found = root.descendants().toList()
                }
                found
            }
            execution.cancelAndJoin()
            assertFalse(root.isAlive)
            assertTrue(descendants.none(ProcessHandle::isAlive))
        }
    }

    @Test
    fun `worker failure retains only a validated exception class`() = runBlocking {
        val safeFailureTypes = listOf(
            "RepositoryVisitedEntryLimitError",
            "RepositoryTraversalDepthLimitError",
            "RepositoryDirectoryCountLimitError",
            "RepositoryFileSizeLimitError",
            "RepositoryFileCountLimitError",
            "RepositoryTotalBytesLimitError",
        )

        safeFailureTypes.forEachIndexed { index, safeFailureType ->
            val runner = JsonStdinCocoIndexRunner(
                config = CocoIndexProcessConfig(command = listOf("worker")),
                process = CocoIndexProcessTransport {
                    CocoIndexProcessResult(
                        exitCode = 1,
                        standardOutput = "",
                        standardError =
                            """{"error":"$safeFailureType","message":"/private/confidential/Secret.kt"}""",
                        durationMillis = 5,
                    )
                },
            )
            val failure = assertFailsWith<CocoIndexWorkerException> {
                runner.run(
                    CocoIndexRequest(
                        operationId = "operation-$index",
                        sourceId = "source-$index",
                        projectIds = setOf("project-1"),
                        canonicalRoot = "/workspace/repository",
                    ),
                )
            }

            assertEquals(safeFailureType, failure.workerFailureType)
            assertEquals(safeFailureType, safeSyncFailureCode(failure))
            assertEquals("cocoindex_worker", safeSyncFailureStage(failure))
            assertEquals("CocoIndex worker failed", failure.message)
            assertFalse(failure.message.orEmpty().contains("confidential"))
            assertFalse(failure.message.orEmpty().contains("Secret.kt"))
        }
    }

    @Test
    fun `untrusted worker error fields cannot enter failure logs`() = runBlocking {
        val runner = JsonStdinCocoIndexRunner(
            config = CocoIndexProcessConfig(command = listOf("worker")),
            process = CocoIndexProcessTransport {
                CocoIndexProcessResult(
                    exitCode = 1,
                    standardOutput = "",
                    standardError =
                        """{"error":"bad value /private/confidential","message":"source text"}""",
                    durationMillis = 5,
                )
            },
        )

        val failure = assertFailsWith<CocoIndexWorkerException> {
            runner.run(
                CocoIndexRequest(
                    operationId = "operation-1",
                    sourceId = "source-1",
                    projectIds = setOf("project-1"),
                    canonicalRoot = "/workspace/repository",
                ),
            )
        }

        assertEquals("worker_unclassified", failure.workerFailureType)
        assertEquals("worker_unclassified", safeSyncFailureCode(failure))
    }

    @Test
    fun `worker failure trusts only the final structured line`() = runBlocking {
        val runner = JsonStdinCocoIndexRunner(
            config = CocoIndexProcessConfig(command = listOf("worker")),
            process = CocoIndexProcessTransport {
                CocoIndexProcessResult(
                    exitCode = 1,
                    standardOutput = "",
                    standardError = """
                        {"error":"MisleadingEarlierError"}
                        final unstructured diagnostic
                    """.trimIndent(),
                    durationMillis = 5,
                )
            },
        )

        val failure = assertFailsWith<CocoIndexWorkerException> {
            runner.run(
                CocoIndexRequest(
                    operationId = "operation-1",
                    sourceId = "source-1",
                    projectIds = setOf("project-1"),
                    canonicalRoot = "/workspace/repository",
                ),
            )
        }

        assertEquals("worker_unclassified", failure.workerFailureType)
        assertEquals("worker_unclassified", safeSyncFailureCode(failure))
    }

    private suspend fun awaitStartedProcess(reference: AtomicReference<ProcessHandle>): ProcessHandle =
        withTimeout(500) {
            var process = reference.get()
            while (process == null) {
                delay(2)
                process = reference.get()
            }
            process
        }
}

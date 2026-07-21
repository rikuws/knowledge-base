package io.knowledgebase.ai

import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir

class CopilotCliChatModelTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `uses stdin with the fixed GPT 5_5 xhigh tool-less invocation`() = runBlocking {
        var captured: CopilotCliProcessInvocation? = null
        val model = CopilotCliChatModel(
            workingDirectory = temporaryDirectory,
            process = CopilotCliProcessTransport { invocation ->
                captured = invocation
                CopilotCliProcessResult(
                    exitCode = 0,
                    standardOutput = """```json
                        {"status":"answered"}
                        ```""".trimIndent(),
                )
            },
        )

        val response = model.complete(
            ChatRequest(
                messages = listOf(
                    ChatMessage(ChatRole.SYSTEM, "Use only supplied evidence."),
                    ChatMessage(ChatRole.USER, "private evidence sentinel"),
                ),
                responseFormat = ChatResponseFormat.JSON_OBJECT,
            ),
        )

        assertEquals("gpt-5.5", response.model)
        assertEquals("""{"status":"answered"}""", response.content)
        val invocation = requireNotNull(captured)
        assertEquals("copilot", invocation.command.first())
        assertTrue(invocation.command.windowed(2).any { it == listOf("--model", "gpt-5.5") })
        assertTrue(invocation.command.windowed(2).any { it == listOf("--reasoning-effort", "xhigh") })
        assertTrue("--available-tools=" in invocation.command)
        assertTrue("--disable-builtin-mcps" in invocation.command)
        assertTrue("--no-custom-instructions" in invocation.command)
        assertTrue("--no-auto-update" in invocation.command)
        assertTrue("--no-remote-export" in invocation.command)
        assertTrue("--no-ask-user" in invocation.command)
        assertFalse("--allow-all" in invocation.command)
        assertFalse("--allow-all-tools" in invocation.command)
        assertFalse("--prompt" in invocation.command)
        assertFalse("-p" in invocation.command)
        assertFalse(invocation.command.windowed(2).any { it == listOf("--stream", "off") })
        assertFalse(invocation.command.any { "private evidence sentinel" in it })
        assertTrue("private evidence sentinel" in invocation.standardInput)
        assertTrue("\"role\":\"SYSTEM\"" in invocation.standardInput)
        assertTrue("Return only one valid JSON object" in invocation.standardInput)
    }

    @Test
    fun `provider failures are content-free and oversized output is rejected`() = runBlocking {
        val evidence = "confidential evidence sentinel"

        suspend fun failureFor(result: CopilotCliProcessResult): AiProviderException {
            val model = CopilotCliChatModel(
                workingDirectory = temporaryDirectory,
                process = CopilotCliProcessTransport { result },
            )
            return assertFailsWith {
                model.complete(ChatRequest(listOf(ChatMessage(ChatRole.USER, evidence))))
            }
        }

        val exitFailure = failureFor(CopilotCliProcessResult(23, "remote diagnostic $evidence"))
        val truncatedFailure = failureFor(CopilotCliProcessResult(0, "partial $evidence", outputTruncated = true))
        val blankFailure = failureFor(CopilotCliProcessResult(0, "   "))

        listOf(exitFailure, truncatedFailure, blankFailure).forEach { failure ->
            assertFalse(evidence in failure.message.orEmpty())
            assertFalse("remote diagnostic" in failure.message.orEmpty())
        }
    }

    @Test
    fun `a concurrent demo completion fails fast instead of queuing`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val model = CopilotCliChatModel(
            workingDirectory = temporaryDirectory,
            process = CopilotCliProcessTransport {
                calls += 1
                started.complete(Unit)
                release.await()
                CopilotCliProcessResult(0, "first completion")
            },
        )
        val request = ChatRequest(listOf(ChatMessage(ChatRole.USER, "question")))
        val first = async { model.complete(request) }
        started.await()

        val busy = assertFailsWith<AiProviderException> { model.complete(request) }
        assertEquals("Copilot CLI is busy with another completion", busy.message)
        assertEquals(1, calls)

        release.complete(Unit)
        assertEquals("first completion", first.await().content)
    }

    @Test
    fun `JVM transport writes stdin and inherits only allowlisted environment`() = runBlocking {
        val transport = JvmCopilotCliProcessTransport(
            parentEnvironment = mapOf(
                "PATH" to "/usr/bin:/bin",
                "ALLOWED_SENTINEL" to "allowed-value",
                "SLACK_BOT_TOKEN" to "must-not-leak",
                "OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT" to "true",
            ),
        )
        val stdin = transport.execute(
            CopilotCliProcessInvocation(
                command = listOf("/bin/cat"),
                workingDirectory = temporaryDirectory,
                standardInput = "stdin prompt sentinel",
                allowedInheritedEnvironment = setOf("PATH"),
                timeout = Duration.ofSeconds(5),
                maximumOutputBytes = 16_384,
            ),
        )
        val environment = transport.execute(
            CopilotCliProcessInvocation(
                command = listOf("/usr/bin/env"),
                workingDirectory = temporaryDirectory,
                standardInput = "",
                allowedInheritedEnvironment = setOf("PATH", "ALLOWED_SENTINEL"),
                timeout = Duration.ofSeconds(5),
                maximumOutputBytes = 16_384,
            ),
        )

        assertEquals(0, stdin.exitCode)
        assertEquals("stdin prompt sentinel", stdin.standardOutput.trim())
        assertTrue("ALLOWED_SENTINEL=allowed-value" in environment.standardOutput)
        assertFalse("SLACK_BOT_TOKEN" in environment.standardOutput)
        assertFalse("OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT" in environment.standardOutput)
        assertFalse("COPILOT_GITHUB_TOKEN" in CopilotCliProcessInvocation.DEFAULT_ALLOWED_ENVIRONMENT)
        assertFalse("GH_TOKEN" in CopilotCliProcessInvocation.DEFAULT_ALLOWED_ENVIRONMENT)
        assertFalse("GITHUB_TOKEN" in CopilotCliProcessInvocation.DEFAULT_ALLOWED_ENVIRONMENT)
    }

    @Test
    fun `JVM transport times out without surfacing process details`() = runBlocking {
        val startedProcess = AtomicReference<ProcessHandle>()
        val transport = JvmCopilotCliProcessTransport(
            parentEnvironment = emptyMap(),
            processStarted = startedProcess::set,
        )

        val failure = assertFailsWith<AiProviderException> {
            transport.execute(
                CopilotCliProcessInvocation(
                    command = listOf("/bin/sleep", "5"),
                    workingDirectory = temporaryDirectory,
                    standardInput = "private timeout sentinel",
                    allowedInheritedEnvironment = emptySet(),
                    timeout = Duration.ofMillis(25),
                    maximumOutputBytes = 1_024,
                ),
            )
        }

        assertEquals("Copilot CLI completion timed out", failure.message)
        assertFalse("private timeout sentinel" in failure.message.orEmpty())
        assertFalse("/bin/sleep" in failure.message.orEmpty())
        assertFalse(requireNotNull(startedProcess.get()).isAlive)
    }

    @Test
    fun `JVM transport timeout also bounds inherited output pipes`() = runBlocking {
        val startedProcess = AtomicReference<ProcessHandle>()
        val transport = JvmCopilotCliProcessTransport(
            parentEnvironment = emptyMap(),
            processStarted = startedProcess::set,
        )
        var observedProcesses = emptyList<ProcessHandle>()

        val elapsed = measureTime {
            val execution = async {
                runCatching {
                    transport.execute(
                        CopilotCliProcessInvocation(
                            command = listOf(
                                "/bin/sh",
                                "-c",
                                "/bin/sleep 5 & /bin/sleep 0.08",
                            ),
                            workingDirectory = temporaryDirectory,
                            standardInput = "",
                            allowedInheritedEnvironment = emptySet(),
                            timeout = Duration.ofMillis(200),
                            maximumOutputBytes = 1_024,
                        ),
                    )
                }
            }
            val root = awaitStartedProcess(startedProcess)
            val descendants = withTimeout(500) {
                var found = root.descendants().toList()
                while (found.isEmpty()) {
                    delay(2)
                    found = root.descendants().toList()
                }
                found
            }
            observedProcesses = listOf(root) + descendants
            val failure = execution.await().exceptionOrNull()
            assertTrue(failure is AiProviderException)
            assertEquals("Copilot CLI completion timed out", failure.message)
        }

        assertTrue(elapsed.inWholeMilliseconds < 2_000)
        assertTrue(observedProcesses.isNotEmpty())
        assertTrue(observedProcesses.none(ProcessHandle::isAlive))
    }

    @Test
    fun `JVM transport promptly terminates the child when the caller is cancelled`() = runBlocking {
        val startedProcess = AtomicReference<ProcessHandle>()
        val transport = JvmCopilotCliProcessTransport(
            parentEnvironment = emptyMap(),
            processStarted = startedProcess::set,
        )
        val invocation = CopilotCliProcessInvocation(
            command = listOf("/bin/sh", "-c", "/bin/sleep 5 & wait"),
            workingDirectory = temporaryDirectory,
            standardInput = "private cancellation sentinel",
            allowedInheritedEnvironment = emptySet(),
            timeout = Duration.ofSeconds(10),
            maximumOutputBytes = 1_024,
        )

        withTimeout(Duration.ofSeconds(2).toMillis()) {
            val completion = async { transport.execute(invocation) }
            val root = awaitStartedProcess(startedProcess)
            val descendants = withTimeout(500) {
                var found = root.descendants().toList()
                while (found.isEmpty()) {
                    delay(2)
                    found = root.descendants().toList()
                }
                found
            }
            completion.cancelAndJoin()
            assertFalse(root.isAlive)
            assertTrue(descendants.none(ProcessHandle::isAlive))
        }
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

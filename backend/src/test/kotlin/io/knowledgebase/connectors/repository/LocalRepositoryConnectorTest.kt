package io.knowledgebase.connectors.repository

import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.ingestion.CocoIndexMode
import io.knowledgebase.ingestion.CocoIndexRequest
import io.knowledgebase.ingestion.CocoIndexResult
import io.knowledgebase.ingestion.CocoIndexRunner
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LocalRepositoryConnectorTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `imports Markdown incrementally and delegates code to CocoIndex`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("repository"))
        assertSecureDirectoryStreams(repository)
        Files.writeString(repository.resolve("README.md"), "# Service\n\nCurrent architecture.")
        val docs = Files.createDirectories(repository.resolve("docs"))
        Files.writeString(docs.resolve("guide.mdx"), "# Guide\n\nDeployment notes.")
        val sources = Files.createDirectories(repository.resolve("src"))
        Files.writeString(sources.resolve("Service.kt"), "class Service")
        val dependencies = Files.createDirectories(repository.resolve("node_modules"))
        Files.writeString(dependencies.resolve("ignored.md"), "# Dependency")
        listOf(
            "Pods",
            "Carthage",
            "DerivedData",
            "__pycache__",
            "venv",
            "buck-out",
            "cmake-build-debug",
            "cdk.out",
        ).forEach { generatedDirectory ->
            val generated = Files.createDirectories(repository.resolve(generatedDirectory))
            Files.writeString(generated.resolve("ignored.md"), "# Generated")
        }

        val runner = RecordingCocoIndexRunner()
        val connector = LocalRepositoryConnector(
            config = LocalRepositoryConnectorConfig(
                sourceId = "source-repository",
                displayName = "Repository",
                repositoryRoot = repository,
                allowedRoots = listOf(temporaryDirectory),
                projectIds = setOf("project:one"),
                targetRevision = "abc123",
                maximumCodeFileBytes = 4_096,
                maximumCodeFileCount = 321,
                maximumCodeTotalBytes = 65_536,
                maximumCodeDirectoryCount = 123,
                maximumCodeTraversalDepth = 42,
                maximumCodeVisitedEntryCount = 456,
            ),
            cocoIndex = runner,
            clock = Clock.fixed(Instant.parse("2026-07-18T09:00:00Z"), ZoneOffset.UTC),
        )
        val source = connector.discoverSources().single()
        val first = connector.ingest(source)

        assertEquals(listOf("README.md", "docs/guide.mdx"), first.documents.map { it.externalId })
        assertEquals(
            listOf("source-repository/README.md", "source-repository/docs/guide.mdx"),
            first.documents.map { it.uri },
        )
        assertTrue(first.documents.none { it.metadata.values.any { value -> repository.toString() in value } })
        assertFalse(first.documents.any { it.externalId.endsWith(".kt") })
        assertTrue(first.fullSnapshot)
        assertEquals(1, first.delegatedIndexReceipts.size)
        assertEquals(repository.toRealPath().toString(), runner.requests.single().canonicalRoot)
        assertEquals(CocoIndexMode.INCREMENTAL, runner.requests.single().mode)
        assertEquals("abc123", runner.requests.single().targetRevision)
        assertEquals(4_096L, runner.requests.single().maximumFileBytes)
        assertEquals(321, runner.requests.single().maximumFileCount)
        assertEquals(65_536L, runner.requests.single().maximumTotalBytes)
        assertEquals(123, runner.requests.single().maximumDirectoryCount)
        assertEquals(42, runner.requests.single().maximumTraversalDepth)
        assertEquals(456, runner.requests.single().maximumVisitedEntryCount)
        assertTrue(runner.requests.single().allowGlobs.any { it.endsWith("*.kt") })
        assertTrue(runner.requests.single().allowGlobs.any { it.endsWith("*.css") })
        assertTrue(runner.requests.single().allowGlobs.any { it.endsWith("*.svelte") })
        assertTrue(runner.requests.single().allowGlobs.any { it.endsWith("*.vue") })
        assertTrue(runner.requests.single().denyGlobs.any { "node_modules" in it })
        assertTrue(runner.requests.single().denyGlobs.any { "Pods" in it })
        assertTrue(runner.requests.single().denyGlobs.any { "Carthage" in it })
        assertTrue(runner.requests.single().denyGlobs.any { "DerivedData" in it })
        assertTrue(runner.requests.single().denyGlobs.contains("**/*.md"))
        assertTrue(runner.requests.single().denyGlobs.contains("**/*.markdown"))
        assertTrue(runner.requests.single().denyGlobs.contains("**/*.mdx"))

        Files.writeString(repository.resolve("README.md"), "# Service\n\nUpdated architecture.")
        Files.delete(docs.resolve("guide.mdx"))
        val second = connector.ingest(source, first.checkpoint)

        assertEquals(listOf("README.md"), second.documents.map { it.externalId })
        assertEquals(listOf("docs/guide.mdx"), second.tombstones.map { it.externalId })
        assertEquals("coco-cursor-1", runner.requests.last().previousCursor)
        assertEquals("coco-cursor-2", second.checkpoint.delegatedCursors["cocoindex"])
        assertNotNull(second.checkpoint.cursor)
        Unit
    }

    @Test
    fun `rejects roots outside configured containment boundary`() {
        val allowed = Files.createDirectories(temporaryDirectory.resolve("allowed"))
        val outside = Files.createDirectories(temporaryDirectory.resolve("outside"))
        val connector = LocalRepositoryConnector(
            LocalRepositoryConnectorConfig(
                sourceId = "outside",
                displayName = "Outside",
                repositoryRoot = outside,
                allowedRoots = listOf(allowed),
                indexCode = false,
            ),
        )

        assertFailsWith<IllegalArgumentException> {
            runBlocking { connector.discoverSources() }
        }
    }

    @Test
    fun `does not follow symbolic links while discovering Markdown`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("safe-repository"))
        assertSecureDirectoryStreams(repository)
        val outside = Files.writeString(temporaryDirectory.resolve("secret.md"), "# Secret")
        Files.writeString(repository.resolve("visible.md"), "# Visible")
        val symbolicLinkCreated = runCatching {
            Files.createSymbolicLink(repository.resolve("linked.md"), outside)
        }.isSuccess
        assumeTrue(symbolicLinkCreated, "Symbolic links are unavailable on this platform")
        val connector = LocalRepositoryConnector(
            LocalRepositoryConnectorConfig(
                sourceId = "safe",
                displayName = "Safe",
                repositoryRoot = repository,
                allowedRoots = listOf(temporaryDirectory),
                indexCode = false,
            ),
        )

        val batch = connector.ingest(connector.discoverSources().single())
        assertEquals(listOf("visible.md"), batch.documents.map { it.externalId })
        assertFalse(batch.documents.any { it.externalId == "linked.md" })
    }

    @Test
    fun `does not traverse a symbolic link used as an intermediate directory`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("intermediate-repository"))
        assertSecureDirectoryStreams(repository)
        val outside = Files.createDirectories(temporaryDirectory.resolve("outside-directory"))
        Files.writeString(outside.resolve("secret.md"), "# Outside secret")
        Files.writeString(repository.resolve("visible.md"), "# Visible")
        val symbolicLinkCreated = runCatching {
            Files.createSymbolicLink(repository.resolve("linked-directory"), outside)
        }.isSuccess
        assumeTrue(symbolicLinkCreated, "Symbolic links are unavailable on this platform")
        val connector = markdownOnlyConnector("intermediate", repository)

        val batch = connector.ingest(connector.discoverSources().single())

        assertEquals(listOf("visible.md"), batch.documents.map { it.externalId })
        assertFalse(batch.documents.any { "secret" in it.content.lowercase() })
    }

    @Test
    fun `fails closed when a Markdown file is atomically replaced before descriptor open`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("replacement-repository"))
        assertSecureDirectoryStreams(repository)
        val markdown = Files.writeString(repository.resolve("README.md"), "# Safe\n\nOriginal content.")
        val replacement = Files.writeString(repository.resolve("replacement.tmp"), "# Replaced\n\nDifferent content.")
        val connector = markdownOnlyConnector("replacement", repository)
        connector.beforeMarkdownOpenForTest = { relative ->
            if (relative == "README.md") {
                runCatching {
                    Files.move(
                        replacement,
                        markdown,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }.getOrElse {
                    Files.move(replacement, markdown, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }

        val failure = assertFailsWith<ConnectorException> {
            connector.ingest(connector.discoverSources().single())
        }

        assertTrue("changed" in failure.message.orEmpty())
    }

    @Test
    fun `fails closed when a Markdown file becomes a symbolic link before descriptor open`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("symlink-race-repository"))
        assertSecureDirectoryStreams(repository)
        val markdown = Files.writeString(repository.resolve("README.md"), "# Safe")
        val outside = Files.writeString(temporaryDirectory.resolve("race-secret.md"), "# Race secret")
        val symlinkSupported = runCatching {
            val probe = repository.resolve("symlink-probe")
            Files.createSymbolicLink(probe, outside)
            Files.delete(probe)
        }.isSuccess
        assumeTrue(symlinkSupported, "Symbolic links are unavailable on this platform")
        val connector = markdownOnlyConnector("symlink-race", repository)
        connector.beforeMarkdownOpenForTest = { relative ->
            if (relative == "README.md") {
                Files.delete(markdown)
                Files.createSymbolicLink(markdown, outside)
            }
        }

        assertFailsWith<ConnectorException> {
            connector.ingest(connector.discoverSources().single())
        }
        Unit
    }

    @Test
    fun `preserves Markdown size binary and strict UTF-8 checks`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("content-check-repository"))
        assertSecureDirectoryStreams(repository)
        Files.writeString(repository.resolve("visible.md"), "# Visible")
        Files.write(repository.resolve("invalid.md"), byteArrayOf(0xC3.toByte(), 0x28))
        Files.write(repository.resolve("binary.md"), byteArrayOf('#'.code.toByte(), 0, 'x'.code.toByte()))
        Files.writeString(repository.resolve("oversized.md"), "x".repeat(17))
        val connector = LocalRepositoryConnector(
            LocalRepositoryConnectorConfig(
                sourceId = "content-checks",
                displayName = "Content checks",
                repositoryRoot = repository,
                allowedRoots = listOf(temporaryDirectory),
                maximumMarkdownBytes = 16,
                indexCode = false,
            ),
        )

        val batch = connector.ingest(connector.discoverSources().single())

        assertEquals(listOf("visible.md"), batch.documents.map { it.externalId })
    }

    @Test
    fun `bounds wide Markdown directory traversal without leaking repository paths`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("wide-repository"))
        assertSecureDirectoryStreams(repository)
        repeat(3) { index ->
            val directory = Files.createDirectories(repository.resolve("directory-$index"))
            Files.writeString(directory.resolve("README.md"), "# Directory $index")
        }
        val runner = RecordingCocoIndexRunner()
        val connector = LocalRepositoryConnector(
            LocalRepositoryConnectorConfig(
                sourceId = "wide",
                displayName = "Wide",
                repositoryRoot = repository,
                allowedRoots = listOf(temporaryDirectory),
                maximumMarkdownDirectoryCount = 3,
            ),
            cocoIndex = runner,
        )
        val previousDocumentId = ConnectorDigests.stableDocumentId("wide", "previous.md")
        val previous = ConnectorCheckpoint(
            cursor = "previous",
            documentHashes = mapOf(previousDocumentId to "a".repeat(64)),
            documentExternalIds = mapOf(previousDocumentId to "previous.md"),
        )

        val failure = assertFailsWith<ConnectorException> {
            connector.ingest(connector.discoverSources().single(), previous)
        }

        assertTrue("directory limit" in failure.message.orEmpty())
        assertFalse(temporaryDirectory.toString() in failure.message.orEmpty())
        assertTrue(runner.requests.isEmpty(), "A bounded Markdown failure must stop before code staging")
    }

    @Test
    fun `bounds deeply nested Markdown traversal iteratively`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("deep-repository"))
        assertSecureDirectoryStreams(repository)
        val deepest = Files.createDirectories(repository.resolve("one/two/three"))
        Files.writeString(deepest.resolve("README.md"), "# Deep")
        val connector = LocalRepositoryConnector(
            LocalRepositoryConnectorConfig(
                sourceId = "deep",
                displayName = "Deep",
                repositoryRoot = repository,
                allowedRoots = listOf(temporaryDirectory),
                maximumMarkdownTraversalDepth = 2,
                indexCode = false,
            ),
        )

        val failure = assertFailsWith<ConnectorException> {
            connector.ingest(connector.discoverSources().single())
        }

        assertTrue("depth limit" in failure.message.orEmpty())
        assertFalse(temporaryDirectory.toString() in failure.message.orEmpty())
    }

    @Test
    fun `counts nonmatching entries against the visited-entry bound`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("nonmatching-repository"))
        assertSecureDirectoryStreams(repository)
        repeat(3) { index -> Files.writeString(repository.resolve("ignored-$index.txt"), "ignored") }
        val connector = LocalRepositoryConnector(
            LocalRepositoryConnectorConfig(
                sourceId = "nonmatching",
                displayName = "Nonmatching",
                repositoryRoot = repository,
                allowedRoots = listOf(temporaryDirectory),
                maximumMarkdownVisitedEntryCount = 2,
                indexCode = false,
            ),
        )

        val failure = assertFailsWith<ConnectorException> {
            connector.ingest(connector.discoverSources().single())
        }

        assertTrue("visited-entry limit" in failure.message.orEmpty())
        assertFalse(temporaryDirectory.toString() in failure.message.orEmpty())
    }

    @Test
    fun `applies visited-entry bound before consuming another directory item`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("lazy-wide-repository"))
        assertSecureDirectoryStreams(repository)
        Files.writeString(repository.resolve("visible.md"), "# Visible")
        var nextCalls = 0
        val entries = listOf(Path.of("visible.md"), Path.of("must-not-be-consumed.txt"))
        val connector = LocalRepositoryConnector(
            LocalRepositoryConnectorConfig(
                sourceId = "lazy-wide",
                displayName = "Lazy wide",
                repositoryRoot = repository,
                allowedRoots = listOf(temporaryDirectory),
                maximumMarkdownVisitedEntryCount = 1,
                indexCode = false,
            ),
        )
        connector.markdownDirectoryIteratorForTest = {
            object : Iterator<Path> {
                private var index = 0

                override fun hasNext(): Boolean = index < entries.size

                override fun next(): Path {
                    nextCalls += 1
                    check(nextCalls == 1) { "Traversal consumed an entry past its bound" }
                    return entries[index++]
                }
            }
        }

        val failure = assertFailsWith<ConnectorException> {
            connector.ingest(connector.discoverSources().single())
        }

        assertEquals(1, nextCalls)
        assertTrue("visited-entry limit" in failure.message.orEmpty())
    }

    @Test
    fun `counts skipped matching files toward file and aggregate bounds`() = runBlocking {
        val repository = Files.createDirectories(temporaryDirectory.resolve("matching-bounds-repository"))
        assertSecureDirectoryStreams(repository)
        Files.write(repository.resolve("binary.md"), byteArrayOf('#'.code.toByte(), 0, 'x'.code.toByte()))
        Files.write(repository.resolve("invalid.md"), byteArrayOf(0xC3.toByte(), 0x28))
        Files.writeString(repository.resolve("valid.md"), "1234")
        Files.writeString(repository.resolve("oversized.md"), "12345")

        fun connector(maximumFiles: Int, maximumTotalBytes: Long) = LocalRepositoryConnector(
            LocalRepositoryConnectorConfig(
                sourceId = "matching-bounds",
                displayName = "Matching bounds",
                repositoryRoot = repository,
                allowedRoots = listOf(temporaryDirectory),
                maximumMarkdownBytes = 4,
                maximumMarkdownFileCount = maximumFiles,
                maximumMarkdownTotalBytes = maximumTotalBytes,
                indexCode = false,
            ),
        )

        val fileCountFailure = assertFailsWith<ConnectorException> {
            val bounded = connector(maximumFiles = 3, maximumTotalBytes = 14)
            bounded.ingest(bounded.discoverSources().single())
        }
        assertTrue("file-count limit" in fileCountFailure.message.orEmpty())

        val aggregateFailure = assertFailsWith<ConnectorException> {
            val bounded = connector(maximumFiles = 4, maximumTotalBytes = 13)
            bounded.ingest(bounded.discoverSources().single())
        }
        assertTrue("aggregate-byte limit" in aggregateFailure.message.orEmpty())

        val accepted = connector(maximumFiles = 4, maximumTotalBytes = 14)
            .let { it.ingest(it.discoverSources().single()) }
        assertEquals(listOf("valid.md"), accepted.documents.map { it.externalId })
    }

    @Test
    fun `closes every active Markdown directory descriptor after a bounded failure`() = runBlocking {
        val descriptorDirectoryCandidate = listOf(Path.of("/dev/fd"), Path.of("/proc/self/fd"))
            .firstOrNull { Files.isDirectory(it) }
        assumeTrue(descriptorDirectoryCandidate != null, "Process descriptor inventory is unavailable")
        val descriptorDirectory = requireNotNull(descriptorDirectoryCandidate)
        val repository = Files.createDirectories(temporaryDirectory.resolve("descriptor-repository"))
        assertSecureDirectoryStreams(repository)
        val deepest = Files.createDirectories(repository.resolve("first/second/third"))
        Files.writeString(deepest.resolve("ignored.txt"), "ignored")
        val connector = LocalRepositoryConnector(
            LocalRepositoryConnectorConfig(
                sourceId = "descriptor-bounds",
                displayName = "Descriptor bounds",
                repositoryRoot = repository,
                allowedRoots = listOf(temporaryDirectory),
                maximumMarkdownVisitedEntryCount = 3,
                indexCode = false,
            ),
        )
        val before = descriptorCount(descriptorDirectory)

        repeat(20) {
            assertFailsWith<ConnectorException> {
                connector.ingest(connector.discoverSources().single())
            }
        }

        val after = descriptorCount(descriptorDirectory)
        assertTrue(after <= before + 2, "Repository traversal leaked file descriptors: before=$before after=$after")
    }

    @Test
    fun `validates hard caps for every Markdown traversal bound`() {
        val repository = Files.createDirectories(temporaryDirectory.resolve("bound-validation-repository"))
        val base = LocalRepositoryConnectorConfig(
            sourceId = "bound-validation",
            displayName = "Bound validation",
            repositoryRoot = repository,
            allowedRoots = listOf(temporaryDirectory),
            indexCode = false,
        )

        assertFailsWith<IllegalArgumentException> {
            base.copy(maximumMarkdownBytes = RepositoryConnectorDefaults.maximumAllowedMarkdownBytes + 1)
        }
        assertFailsWith<IllegalArgumentException> {
            base.copy(maximumMarkdownFileCount = RepositoryConnectorDefaults.maximumAllowedMarkdownFileCount + 1)
        }
        assertFailsWith<IllegalArgumentException> {
            base.copy(maximumMarkdownTotalBytes = RepositoryConnectorDefaults.maximumAllowedMarkdownTotalBytes + 1)
        }
        assertFailsWith<IllegalArgumentException> {
            base.copy(
                maximumMarkdownDirectoryCount = RepositoryConnectorDefaults.maximumAllowedMarkdownDirectoryCount + 1,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            base.copy(
                maximumMarkdownTraversalDepth = RepositoryConnectorDefaults.maximumAllowedMarkdownTraversalDepth + 1,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            base.copy(
                maximumMarkdownVisitedEntryCount =
                    RepositoryConnectorDefaults.maximumAllowedMarkdownVisitedEntryCount + 1,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            base.copy(maximumMarkdownVisitedEntryCount = 0)
        }
    }

    @Test
    fun `preserves Markdown state and continues code staging when provider has no secure directory streams`() =
        runBlocking {
            val archive = temporaryDirectory.resolve("repository.zip")
            FileSystems.newFileSystem(
                URI.create("jar:${archive.toUri()}"),
                mapOf("create" to "true"),
            ).use { fileSystem ->
                val repository = Files.createDirectories(fileSystem.getPath("/repository"))
                Files.writeString(repository.resolve("README.md"), "# Unsafe provider")
                val connector = LocalRepositoryConnector(
                    LocalRepositoryConnectorConfig(
                        sourceId = "unsupported-provider",
                        displayName = "Unsupported provider",
                        repositoryRoot = repository,
                        allowedRoots = listOf(repository),
                    ),
                    cocoIndex = RecordingCocoIndexRunner(),
                )
                val documentId = ConnectorDigests.stableDocumentId("unsupported-provider", "previous.md")
                val previous = ConnectorCheckpoint(
                    cursor = "previous",
                    documentHashes = mapOf(documentId to "a".repeat(64)),
                    documentExternalIds = mapOf(documentId to "previous.md"),
                    delegatedCursors = mapOf("cocoindex" to "previous-code-cursor"),
                )

                val batch = connector.ingest(connector.discoverSources().single(), previous)

                assertTrue(batch.documents.isEmpty())
                assertTrue(batch.tombstones.isEmpty())
                assertEquals(previous.documentHashes, batch.checkpoint.documentHashes)
                assertEquals(previous.documentExternalIds, batch.checkpoint.documentExternalIds)
                assertFalse(batch.fullSnapshot)
                assertEquals(1, batch.delegatedIndexReceipts.size)
                assertTrue(batch.warnings.single().contains("Markdown indexing skipped"))
                assertTrue(batch.warnings.single().contains("checkpoint was preserved"))
            }
        }

    private fun markdownOnlyConnector(sourceId: String, repository: Path) =
        LocalRepositoryConnector(
            LocalRepositoryConnectorConfig(
                sourceId = sourceId,
                displayName = "Repository",
                repositoryRoot = repository,
                allowedRoots = listOf(temporaryDirectory),
                indexCode = false,
            ),
        )

    private fun assertSecureDirectoryStreams(path: Path) {
        val supported = Files.newDirectoryStream(requireNotNull(path.root)).use {
            it is SecureDirectoryStream<*>
        }
        assertTrue(supported, "The JDK 25 default filesystem provider must support SecureDirectoryStream")
    }

    private fun descriptorCount(path: Path): Long = Files.list(path).use { entries -> entries.count() }

    private class RecordingCocoIndexRunner : CocoIndexRunner {
        val requests = mutableListOf<CocoIndexRequest>()

        override suspend fun run(request: CocoIndexRequest): CocoIndexResult {
            requests += request
            val sequence = requests.size
            return CocoIndexResult(
                cursor = "coco-cursor-$sequence",
                targetRevision = request.targetRevision,
                contentFingerprint = "fingerprint-$sequence",
                discoveredDocumentCount = 1,
                indexedDocumentCount = 1,
                indexedChunkCount = 1,
                tombstoneCount = 0,
                durationMillis = 12,
                embeddingModel = "ibm-granite/granite-embedding-311m-multilingual-r2",
                embeddingRevision = "44399559930365213510b1ee2eb15ded83374f0e",
                embeddingGeneration = "ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:code:384",
                embeddingRole = "document",
                embeddingDimensions = 384,
                embeddingInputContract = "granite-retrieval-document-v1",
            )
        }
    }
}

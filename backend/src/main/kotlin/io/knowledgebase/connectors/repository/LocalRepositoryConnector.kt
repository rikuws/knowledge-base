package io.knowledgebase.connectors.repository

import io.knowledgebase.connectors.ConnectorBatch
import io.knowledgebase.connectors.ConnectorCheckpoint
import io.knowledgebase.connectors.ConnectorDigests
import io.knowledgebase.connectors.ConnectorException
import io.knowledgebase.connectors.DocumentTombstone
import io.knowledgebase.connectors.NormalizedDocument
import io.knowledgebase.connectors.NormalizedDocumentKind
import io.knowledgebase.connectors.SourceConnector
import io.knowledgebase.connectors.SourceDescriptor
import io.knowledgebase.ingestion.CocoIndexDefaults
import io.knowledgebase.ingestion.CocoIndexMode
import io.knowledgebase.ingestion.CocoIndexRequest
import io.knowledgebase.ingestion.CocoIndexRunner
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.util.ArrayDeque

object RepositoryConnectorDefaults {
    const val maximumMarkdownBytes: Long = 2L * 1024 * 1024
    const val maximumAllowedMarkdownBytes: Long = 16L * 1024 * 1024
    const val maximumMarkdownFileCount: Int = 100_000
    const val maximumAllowedMarkdownFileCount: Int = 1_000_000
    const val maximumMarkdownTotalBytes: Long = 1024L * 1024 * 1024
    const val maximumAllowedMarkdownTotalBytes: Long = 16L * 1024 * 1024 * 1024
    const val maximumMarkdownDirectoryCount: Int = 100_000
    const val maximumAllowedMarkdownDirectoryCount: Int = 1_000_000
    const val maximumMarkdownTraversalDepth: Int = 128
    const val maximumAllowedMarkdownTraversalDepth: Int = 512
    const val maximumMarkdownVisitedEntryCount: Int = 250_000
    const val maximumAllowedMarkdownVisitedEntryCount: Int = 2_000_000

    val markdownAllowGlobs: List<String> = listOf(
        "**/*.md",
        "**/*.markdown",
        "**/*.mdx",
    )

    /** Repository-wide exclusions for the Kotlin Markdown path. */
    val markdownDenyGlobs: List<String> = listOf(
        "**/.*",
        "**/.*/**",
        "**/.DS_Store",
        "**/Carthage/**",
        "**/DerivedData/**",
        "**/Pods/**",
        "**/__pycache__/**",
        "**/.git/**",
        "**/.idea/**",
        "**/.next/**",
        "**/.venv/**",
        "**/build/**",
        "**/buck-out/**",
        "**/cdk.out/**",
        "**/cmake-build-*/**",
        "**/coverage/**",
        "**/dist/**",
        "**/node_modules/**",
        "**/target/**",
        "**/venv/**",
        "**/vendor/**",
    )
}

/** Resolves and validates a repository root before any source configuration is persisted. */
internal fun requireAllowedRepositoryRoot(
    repositoryRoot: Path,
    allowedRoots: List<Path>,
): Path {
    require(repositoryRoot.isAbsolute) { "Repository root must be absolute" }
    require(allowedRoots.isNotEmpty() && allowedRoots.all { it.isAbsolute }) {
        "At least one absolute allowed repository root is required"
    }
    val root = try {
        repositoryRoot.toRealPath()
    } catch (_: IOException) {
        throw IllegalArgumentException("Repository root is not accessible")
    } catch (_: SecurityException) {
        throw IllegalArgumentException("Repository root is not accessible")
    }
    require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { "Repository root must be a directory" }

    val allowed = allowedRoots.map { allowedRoot ->
        val canonical = allowedRoot.toRealPath()
        require(canonical.nameCount > 0) { "Filesystem root cannot be used as an allowed repository root" }
        canonical
    }
    require(allowed.any(root::startsWith)) {
        "Repository root is outside the configured allowed roots"
    }
    return root
}

data class LocalRepositoryConnectorConfig(
    val sourceId: String,
    val displayName: String,
    val repositoryRoot: Path,
    /** Canonical root must be contained by at least one of these configured roots. */
    val allowedRoots: List<Path>,
    val projectIds: Set<String> = emptySet(),
    val markdownAllowGlobs: List<String> = RepositoryConnectorDefaults.markdownAllowGlobs,
    val markdownDenyGlobs: List<String> = RepositoryConnectorDefaults.markdownDenyGlobs,
    val codeAllowGlobs: List<String> = CocoIndexDefaults.allowGlobs,
    val codeDenyGlobs: List<String> = CocoIndexDefaults.denyGlobs,
    val cocoIndexMode: CocoIndexMode = CocoIndexMode.INCREMENTAL,
    val targetRevision: String? = null,
    val indexCode: Boolean = true,
    val maximumMarkdownBytes: Long = RepositoryConnectorDefaults.maximumMarkdownBytes,
    val maximumMarkdownFileCount: Int = RepositoryConnectorDefaults.maximumMarkdownFileCount,
    val maximumMarkdownTotalBytes: Long = RepositoryConnectorDefaults.maximumMarkdownTotalBytes,
    val maximumMarkdownDirectoryCount: Int = RepositoryConnectorDefaults.maximumMarkdownDirectoryCount,
    val maximumMarkdownTraversalDepth: Int = RepositoryConnectorDefaults.maximumMarkdownTraversalDepth,
    val maximumMarkdownVisitedEntryCount: Int = RepositoryConnectorDefaults.maximumMarkdownVisitedEntryCount,
    val maximumCodeFileBytes: Long = CocoIndexDefaults.maximumFileBytes,
    val maximumCodeFileCount: Int = CocoIndexDefaults.maximumFileCount,
    val maximumCodeTotalBytes: Long = CocoIndexDefaults.maximumTotalBytes,
    val maximumCodeDirectoryCount: Int = CocoIndexDefaults.maximumDirectoryCount,
    val maximumCodeTraversalDepth: Int = CocoIndexDefaults.maximumTraversalDepth,
    val maximumCodeVisitedEntryCount: Int = CocoIndexDefaults.maximumVisitedEntryCount,
) {
    init {
        require(sourceId.matches(Regex("[A-Za-z0-9_-]{1,200}"))) {
            "Repository source id must be a safe stable locator segment"
        }
        require(displayName.isNotBlank()) { "Repository display name must not be blank" }
        require(repositoryRoot.isAbsolute) { "Repository root must be absolute" }
        require(allowedRoots.isNotEmpty() && allowedRoots.all { it.isAbsolute }) {
            "At least one absolute allowed repository root is required"
        }
        require(markdownAllowGlobs.isNotEmpty()) { "At least one Markdown allow glob is required" }
        require(codeAllowGlobs.isNotEmpty() || !indexCode) { "At least one code allow glob is required" }
        require(maximumMarkdownBytes in 1..RepositoryConnectorDefaults.maximumAllowedMarkdownBytes) {
            "Maximum Markdown size must be between 1 byte and 16 MiB"
        }
        require(maximumMarkdownFileCount in 1..RepositoryConnectorDefaults.maximumAllowedMarkdownFileCount) {
            "Maximum Markdown file count must be between 1 and 1,000,000"
        }
        require(maximumMarkdownTotalBytes in 1..RepositoryConnectorDefaults.maximumAllowedMarkdownTotalBytes) {
            "Maximum total Markdown size must be between 1 byte and 16 GiB"
        }
        require(maximumMarkdownDirectoryCount in 1..RepositoryConnectorDefaults.maximumAllowedMarkdownDirectoryCount) {
            "Maximum Markdown directory count must be between 1 and 1,000,000"
        }
        require(
            maximumMarkdownTraversalDepth in 1..RepositoryConnectorDefaults.maximumAllowedMarkdownTraversalDepth,
        ) {
            "Maximum Markdown traversal depth must be between 1 and 512"
        }
        require(
            maximumMarkdownVisitedEntryCount in 1..RepositoryConnectorDefaults.maximumAllowedMarkdownVisitedEntryCount,
        ) {
            "Maximum visited Markdown entry count must be between 1 and 2,000,000"
        }
        require(maximumCodeFileBytes in 1..CocoIndexDefaults.maximumAllowedFileBytes) {
            "Maximum code file size must be between 1 byte and 16 MiB"
        }
        require(maximumCodeFileCount in 1..CocoIndexDefaults.maximumAllowedFileCount) {
            "Maximum code file count must be between 1 and 1,000,000"
        }
        require(maximumCodeTotalBytes in 1..CocoIndexDefaults.maximumAllowedTotalBytes) {
            "Maximum total code size must be between 1 byte and 16 GiB"
        }
        require(maximumCodeDirectoryCount in 1..CocoIndexDefaults.maximumAllowedDirectoryCount) {
            "Maximum code directory count must be between 1 and 1,000,000"
        }
        require(maximumCodeTraversalDepth in 1..CocoIndexDefaults.maximumAllowedTraversalDepth) {
            "Maximum code traversal depth must be between 1 and 512"
        }
        require(maximumCodeVisitedEntryCount in 1..CocoIndexDefaults.maximumAllowedVisitedEntryCount) {
            "Maximum visited code entry count must be between 1 and 2,000,000"
        }
    }
}

/**
 * Imports authored Markdown itself and delegates all code discovery, chunking,
 * incremental indexing, and Postgres export to CocoIndex.
 */
class LocalRepositoryConnector(
    private val config: LocalRepositoryConnectorConfig,
    private val cocoIndex: CocoIndexRunner? = null,
    private val clock: Clock = Clock.systemUTC(),
) : SourceConnector {
    override val connectorType: String = "repository"

    /** Deterministic race seam used only by same-module security tests. */
    internal var beforeMarkdownOpenForTest: ((String) -> Unit)? = null

    /** Iterator seam used to prove traversal applies bounds before consuming entries. */
    internal var markdownDirectoryIteratorForTest:
        ((SecureDirectoryStream<Path>) -> Iterator<Path>)? = null

    init {
        require(!config.indexCode || cocoIndex != null) {
            "A CocoIndex runner is required when repository code indexing is enabled"
        }
        // Compile at construction time so invalid patterns fail before any source access.
        RepositoryGlobMatcher(config.markdownAllowGlobs)
        RepositoryGlobMatcher(config.markdownDenyGlobs)
        RepositoryGlobMatcher(config.codeAllowGlobs)
        RepositoryGlobMatcher(config.codeDenyGlobs)
    }

    override suspend fun discoverSources(): List<SourceDescriptor> {
        val root = canonicalRepositoryRoot()
        return listOf(
            SourceDescriptor(
                id = config.sourceId,
                connectorType = connectorType,
                displayName = config.displayName,
                projectIds = config.projectIds,
                location = root.toUri().toString(),
                metadata = mapOf(
                    "canonicalRoot" to root.toString(),
                    "codeIndexer" to if (config.indexCode) "cocoindex" else "disabled",
                ),
            ),
        )
    }

    override suspend fun ingest(
        source: SourceDescriptor,
        checkpoint: ConnectorCheckpoint,
    ): ConnectorBatch {
        require(source.id == config.sourceId) { "Repository connector cannot ingest source ${source.id}" }
        val root = canonicalRepositoryRoot()
        val markdownSnapshot = try {
            MarkdownSnapshot(discoverMarkdown(root))
        } catch (_: SecureTraversalUnavailableException) {
            MarkdownSnapshot(
                discoveries = emptyList(),
                preserveCheckpoint = true,
                warnings = listOf(UNSUPPORTED_MARKDOWN_TRAVERSAL_WARNING),
            )
        }
        val markdown = markdownSnapshot.discoveries
        val currentHashes = if (markdownSnapshot.preserveCheckpoint) {
            checkpoint.documentHashes
        } else {
            markdown.associate { it.document.id to it.document.contentHash }
        }
        val currentExternalIds = if (markdownSnapshot.preserveCheckpoint) {
            checkpoint.documentExternalIds
        } else {
            markdown.associate { it.document.id to it.document.externalId }
        }
        val changed = if (markdownSnapshot.preserveCheckpoint) {
            emptyList()
        } else {
            markdown.map { it.document }.filter { checkpoint.documentHashes[it.id] != it.contentHash }
        }
        val deletedIds = if (markdownSnapshot.preserveCheckpoint) {
            emptySet()
        } else {
            checkpoint.documentHashes.keys - currentHashes.keys
        }
        val deletedAt = clock.instant().toString()
        val tombstones = deletedIds.sorted().map { documentId ->
            DocumentTombstone(
                documentId = documentId,
                sourceId = source.id,
                externalId = checkpoint.documentExternalIds[documentId] ?: documentId,
                deletedAt = deletedAt,
                previousContentHash = checkpoint.documentHashes[documentId],
            )
        }

        var delegatedRequest: CocoIndexRequest? = null
        val delegatedResult = if (config.indexCode) {
            val operationFingerprint = listOf(
                source.id,
                checkpoint.delegatedCursors[COCO_INDEX_CURSOR].orEmpty(),
                config.targetRevision.orEmpty(),
                config.cocoIndexMode.name,
            ).joinToString("\u0000")
            val request = CocoIndexRequest(
                    operationId = "repo_${ConnectorDigests.sha256(operationFingerprint).take(24)}",
                    sourceId = source.id,
                    projectIds = source.projectIds,
                    canonicalRoot = root.toString(),
                    mode = config.cocoIndexMode,
                    allowGlobs = config.codeAllowGlobs,
                    denyGlobs = config.codeDenyGlobs,
                    maximumFileBytes = config.maximumCodeFileBytes,
                    maximumFileCount = config.maximumCodeFileCount,
                    maximumTotalBytes = config.maximumCodeTotalBytes,
                    maximumDirectoryCount = config.maximumCodeDirectoryCount,
                    maximumTraversalDepth = config.maximumCodeTraversalDepth,
                    maximumVisitedEntryCount = config.maximumCodeVisitedEntryCount,
                    previousCursor = checkpoint.delegatedCursors[COCO_INDEX_CURSOR],
                    targetRevision = config.targetRevision,
                )
            delegatedRequest = request
            cocoIndex!!.run(request)
        } else {
            null
        }

        val snapshotFingerprint = buildString {
            currentHashes.toSortedMap().forEach { (id, hash) -> append(id).append('\u0000').append(hash).append('\n') }
            append("cocoindex\u0000").append(delegatedResult?.cursor.orEmpty())
        }
        val delegatedCursors = checkpoint.delegatedCursors.toMutableMap().apply {
            delegatedResult?.let { put(COCO_INDEX_CURSOR, it.cursor) }
        }
        return ConnectorBatch(
            source = source,
            documents = changed.sortedBy { it.externalId },
            tombstones = tombstones,
            checkpoint = ConnectorCheckpoint(
                cursor = "repository-v1:${ConnectorDigests.sha256(snapshotFingerprint)}",
                documentHashes = currentHashes,
                documentExternalIds = currentExternalIds,
                delegatedCursors = delegatedCursors,
            ),
            fullSnapshot = !markdownSnapshot.preserveCheckpoint,
            delegatedIndexReceipts = delegatedResult?.let {
                listOf(it.toReceipt(requireNotNull(delegatedRequest)))
            }.orEmpty(),
            warnings = (markdown.flatMap { it.warnings } + markdownSnapshot.warnings).distinct().sorted(),
        )
    }

    private fun canonicalRepositoryRoot(): Path {
        return requireAllowedRepositoryRoot(config.repositoryRoot, config.allowedRoots)
    }

    private data class MarkdownDiscovery(
        val document: NormalizedDocument,
        val warnings: List<String> = emptyList(),
    )

    private data class MarkdownSnapshot(
        val discoveries: List<MarkdownDiscovery>,
        val preserveCheckpoint: Boolean = false,
        val warnings: List<String> = emptyList(),
    )

    private class SecureTraversalUnavailableException(
        message: String,
        cause: Throwable? = null,
    ) : RuntimeException(message, cause)

    private data class FileIdentity(
        val key: Any,
        val size: Long,
        val modifiedAt: FileTime,
        val regularFile: Boolean,
        val directory: Boolean,
    )

    private data class DirectoryFrame(
        val directory: SecureDirectoryStream<Path>,
        val parentComponents: List<String>,
        val entries: Iterator<Path>,
        val depth: Int,
        val expected: FileIdentity,
    )

    private fun discoverMarkdown(root: Path): List<MarkdownDiscovery> {
        val allow = RepositoryGlobMatcher(config.markdownAllowGlobs)
        val deny = RepositoryGlobMatcher(config.markdownDenyGlobs)
        val results = mutableListOf<MarkdownDiscovery>()
        val stack = ArrayDeque<DirectoryFrame>()
        var visitedEntryCount = 0
        var directoryCount = 1
        var matchingFileCount = 0
        var matchingBytes = 0L

        val rootDirectory = openRepositoryRoot(root)
        var rootOwnedByStack = false
        try {
            val rootFrame = directoryFrame(rootDirectory, emptyList(), depth = 0)
            stack.addLast(rootFrame)
            rootOwnedByStack = true
            while (stack.isNotEmpty()) {
                val frame = stack.peekLast()
                val hasNext = try {
                    frame.entries.hasNext()
                } catch (failure: Exception) {
                    throw unsafeTraversal("Repository directory changed during discovery", failure)
                }
                if (!hasNext) {
                    if (identity(descriptorAttributes(frame.directory)) != frame.expected) {
                        throw unsafeTraversal("Repository directory changed during discovery")
                    }
                    stack.removeLast().directory.close()
                    continue
                }
                if (visitedEntryCount >= config.maximumMarkdownVisitedEntryCount) {
                    throw markdownBoundsExceeded("Repository Markdown traversal exceeds the visited-entry limit")
                }
                val name = try {
                    secureEntryName(frame.entries.next())
                } catch (failure: ConnectorException) {
                    throw failure
                } catch (failure: Exception) {
                    throw unsafeTraversal("Repository directory changed during discovery", failure)
                }
                visitedEntryCount += 1
                val attributes = descriptorAttributes(frame.directory, name)
                if (attributes.isSymbolicLink) continue
                val components = frame.parentComponents + name.toString()
                val relative = components.joinToString("/")
                when {
                    attributes.isDirectory -> {
                        if (deny.matchesDirectory(relative)) continue
                        val childDepth = frame.depth + 1
                        if (childDepth > config.maximumMarkdownTraversalDepth) {
                            throw markdownBoundsExceeded("Repository Markdown traversal exceeds the depth limit")
                        }
                        if (directoryCount >= config.maximumMarkdownDirectoryCount) {
                            throw markdownBoundsExceeded("Repository Markdown traversal exceeds the directory limit")
                        }
                        val expected = identity(attributes)
                        val child = openChildDirectory(frame.directory, name, expected)
                        var childOwnedByStack = false
                        try {
                            val childFrame = directoryFrame(child, components, childDepth, expected)
                            stack.addLast(childFrame)
                            childOwnedByStack = true
                            directoryCount += 1
                        } finally {
                            if (!childOwnedByStack) runCatching { child.close() }
                        }
                    }

                    attributes.isRegularFile &&
                        !deny.matches(relative) &&
                        allow.matches(relative) &&
                        isMarkdown(relative) -> {
                        matchingFileCount += 1
                        if (matchingFileCount > config.maximumMarkdownFileCount) {
                            throw markdownBoundsExceeded("Repository Markdown traversal exceeds the file-count limit")
                        }
                        if (attributes.size() > config.maximumMarkdownTotalBytes - matchingBytes) {
                            throw markdownBoundsExceeded("Repository Markdown traversal exceeds the aggregate-byte limit")
                        }
                        matchingBytes += attributes.size()
                        readMarkdown(
                            directory = frame.directory,
                            name = name,
                            relative = relative,
                            expected = identity(attributes),
                        )?.let(results::add)
                    }
                }
            }
        } finally {
            if (!rootOwnedByStack) runCatching { rootDirectory.close() }
            while (stack.isNotEmpty()) {
                runCatching { stack.removeLast().directory.close() }
            }
        }
        return results.sortedBy { it.document.externalId }
    }

    private fun directoryFrame(
        directory: SecureDirectoryStream<Path>,
        parentComponents: List<String>,
        depth: Int,
        expected: FileIdentity = identity(descriptorAttributes(directory)),
    ): DirectoryFrame = DirectoryFrame(
        directory = directory,
        parentComponents = parentComponents,
        entries = directoryIterator(directory),
        depth = depth,
        expected = expected,
    )

    private fun directoryIterator(directory: SecureDirectoryStream<Path>): Iterator<Path> = try {
        markdownDirectoryIteratorForTest?.invoke(directory) ?: directory.iterator()
    } catch (failure: SecureTraversalUnavailableException) {
        throw failure
    } catch (failure: UnsupportedOperationException) {
        throw traversalUnavailable("Filesystem provider cannot enumerate repository entries safely", failure)
    } catch (failure: ConnectorException) {
        throw failure
    } catch (failure: Exception) {
        throw unsafeTraversal("Repository directory changed during discovery", failure)
    }

    private fun openChildDirectory(
        directory: SecureDirectoryStream<Path>,
        name: Path,
        expected: FileIdentity,
    ): SecureDirectoryStream<Path> {
        val child = try {
            directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)
        } catch (failure: UnsupportedOperationException) {
            throw traversalUnavailable(
                "Filesystem provider cannot open repository directories without following links",
                failure,
            )
        } catch (failure: Exception) {
            throw unsafeTraversal("Repository directory changed or became a symbolic link", failure)
        }
        try {
            val opened = identity(descriptorAttributes(child))
            if (!opened.directory || opened != expected) {
                throw unsafeTraversal("Repository directory changed during discovery")
            }
            return child
        } catch (failure: Throwable) {
            runCatching { child.close() }
            throw failure
        }
    }

    private fun readMarkdown(
        directory: SecureDirectoryStream<Path>,
        name: Path,
        relative: String,
        expected: FileIdentity,
    ): MarkdownDiscovery? {
        if (expected.size > config.maximumMarkdownBytes) return null
        beforeMarkdownOpenForTest?.invoke(relative)
        val bytes = secureMarkdownRead(directory, name, expected)
        if (bytes.size > config.maximumMarkdownBytes) return null
        if (bytes.any { it == 0.toByte() }) return null
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val content = try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            return null
        }
        val hash = ConnectorDigests.sha256(bytes)
        val externalId = relative
        val documentId = ConnectorDigests.stableDocumentId(config.sourceId, externalId)
        val title = content.lineSequence()
            .map(String::trim)
            .firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?: name.toString().substringBeforeLast('.')
        return MarkdownDiscovery(
            NormalizedDocument(
                id = documentId,
                sourceId = config.sourceId,
                externalId = externalId,
                projectIds = config.projectIds,
                title = title,
                content = content,
                kind = NormalizedDocumentKind.MARKDOWN,
                mimeType = "text/markdown",
                language = "markdown",
                // The canonical checkout root is management-only configuration.
                // Readers receive a stable relative locator, never a server path.
                uri = "${config.sourceId}/$relative",
                sourceModifiedAt = expected.modifiedAt.toInstant().toString(),
                version = hash,
                contentHash = hash,
                metadata = mapOf(
                    "relativePath" to relative,
                ),
            ),
        )
    }

    private fun secureMarkdownRead(
        directory: SecureDirectoryStream<Path>,
        name: Path,
        expected: FileIdentity,
    ): ByteArray {
        val channel = try {
            directory.newByteChannel(name, SECURE_READ_OPTIONS)
        } catch (failure: UnsupportedOperationException) {
            throw traversalUnavailable(
                "Filesystem provider cannot open repository files without following links",
                failure,
            )
        } catch (failure: Exception) {
            throw unsafeTraversal("Repository file changed or became a symbolic link", failure)
        }
        return try {
            channel.use { opened ->
                val beforeRead = identity(descriptorAttributes(directory, name))
                if (!beforeRead.regularFile || beforeRead != expected || opened.size() != expected.size) {
                    throw unsafeTraversal("Repository file changed before it could be read")
                }
                val target = ByteBuffer.allocate(expected.size.toInt() + 1)
                while (target.hasRemaining()) {
                    val read = opened.read(target)
                    if (read < 0) break
                    if (read == 0) {
                        throw unsafeTraversal("Repository file could not be read deterministically")
                    }
                }
                val sizeAfterRead = opened.size()
                val afterRead = identity(descriptorAttributes(directory, name))
                if (sizeAfterRead != expected.size ||
                    afterRead != expected ||
                    target.position() != expected.size.toInt()
                ) {
                    throw unsafeTraversal("Repository file changed while it was being read")
                }
                target.array().copyOf(target.position())
            }
        } catch (failure: SecureTraversalUnavailableException) {
            throw failure
        } catch (failure: UnsupportedOperationException) {
            throw traversalUnavailable("Filesystem provider cannot prove a stable repository file read", failure)
        } catch (failure: ConnectorException) {
            throw failure
        } catch (failure: Exception) {
            throw unsafeTraversal("Repository file changed while it was being read", failure)
        }
    }

    private fun openRepositoryRoot(root: Path): SecureDirectoryStream<Path> {
        val fileSystemRoot = root.root
            ?: throw unsafeTraversal("Repository root has no filesystem root")
        val rootStream = try {
            Files.newDirectoryStream(fileSystemRoot)
        } catch (failure: UnsupportedOperationException) {
            throw traversalUnavailable("Filesystem provider cannot open its root safely", failure)
        } catch (failure: Exception) {
            throw unsafeTraversal("Filesystem root cannot be opened safely", failure)
        }
        var directory = secureDirectoryStream(rootStream)
        try {
            val filesystemIdentity = identity(descriptorAttributes(directory))
            if (!filesystemIdentity.directory) {
                throw unsafeTraversal("Filesystem root is not a directory")
            }
            root.forEach { rawComponent ->
                val component = secureEntryName(rawComponent)
                val expected = identity(descriptorAttributes(directory, component))
                if (!expected.directory) {
                    throw unsafeTraversal("Repository path contains a non-directory component")
                }
                val child = try {
                    directory.newDirectoryStream(component, LinkOption.NOFOLLOW_LINKS)
                } catch (failure: UnsupportedOperationException) {
                    throw traversalUnavailable(
                        "Filesystem provider cannot traverse repository roots without following links",
                        failure,
                    )
                } catch (failure: Exception) {
                    throw unsafeTraversal("Repository path changed or contains a symbolic link", failure)
                }
                try {
                    val opened = identity(descriptorAttributes(child))
                    if (!opened.directory || opened != expected) {
                        throw unsafeTraversal("Repository path changed during secure traversal")
                    }
                } catch (failure: Throwable) {
                    runCatching { child.close() }
                    throw failure
                }
                try {
                    directory.close()
                } catch (failure: Throwable) {
                    runCatching { child.close() }
                    throw failure
                }
                directory = child
            }
            return directory
        } catch (failure: Throwable) {
            runCatching { directory.close() }
            if (failure is SecureTraversalUnavailableException) throw failure
            if (failure is ConnectorException) throw failure
            if (failure !is Exception) throw failure
            throw unsafeTraversal("Repository root cannot be traversed safely", failure)
        }
    }

    private fun secureDirectoryStream(stream: DirectoryStream<Path>): SecureDirectoryStream<Path> =
        (stream as? SecureDirectoryStream<Path>) ?: run {
            runCatching { stream.close() }
            throw traversalUnavailable("Filesystem provider cannot prove no-symlink repository traversal")
        }

    private fun secureEntryName(path: Path): Path {
        val name = path.fileName
            ?: throw unsafeTraversal("Repository entry has no safe relative name")
        if (name.isAbsolute || name.nameCount != 1 || name.toString() in setOf("", ".", "..")) {
            throw unsafeTraversal("Repository entry has an unsafe relative name")
        }
        return name
    }

    private fun descriptorAttributes(
        directory: SecureDirectoryStream<Path>,
        name: Path,
    ): BasicFileAttributes = try {
        directory.getFileAttributeView(
            name,
            BasicFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )?.readAttributes()
            ?: throw traversalUnavailable("Filesystem provider cannot inspect repository entries safely")
    } catch (failure: SecureTraversalUnavailableException) {
        throw failure
    } catch (failure: UnsupportedOperationException) {
        throw traversalUnavailable("Filesystem provider cannot inspect repository entries safely", failure)
    } catch (failure: ConnectorException) {
        throw failure
    } catch (failure: Exception) {
        throw unsafeTraversal("Repository entry changed during secure traversal", failure)
    }

    private fun descriptorAttributes(
        directory: SecureDirectoryStream<Path>,
    ): BasicFileAttributes = try {
        directory.getFileAttributeView(BasicFileAttributeView::class.java)
            ?.readAttributes()
            ?: throw traversalUnavailable("Filesystem provider cannot inspect open repository directories")
    } catch (failure: SecureTraversalUnavailableException) {
        throw failure
    } catch (failure: UnsupportedOperationException) {
        throw traversalUnavailable("Filesystem provider cannot inspect open repository directories", failure)
    } catch (failure: ConnectorException) {
        throw failure
    } catch (failure: Exception) {
        throw unsafeTraversal("Open repository directory changed during secure traversal", failure)
    }

    private fun identity(attributes: BasicFileAttributes): FileIdentity = FileIdentity(
        key = attributes.fileKey()
            ?: throw traversalUnavailable("Filesystem provider does not expose stable repository file identities"),
        size = attributes.size(),
        modifiedAt = attributes.lastModifiedTime(),
        regularFile = attributes.isRegularFile,
        directory = attributes.isDirectory,
    )

    private fun unsafeTraversal(message: String, cause: Throwable? = null): ConnectorException =
        ConnectorException(message, cause)

    private fun markdownBoundsExceeded(message: String): ConnectorException =
        ConnectorException(message)

    private fun traversalUnavailable(
        message: String,
        cause: Throwable? = null,
    ): SecureTraversalUnavailableException = SecureTraversalUnavailableException(message, cause)

    private fun isMarkdown(path: String): Boolean =
        path.substringAfterLast('.', missingDelimiterValue = "").lowercase() in MARKDOWN_EXTENSIONS

    companion object {
        private const val COCO_INDEX_CURSOR = "cocoindex"
        private const val UNSUPPORTED_MARKDOWN_TRAVERSAL_WARNING =
            "Markdown indexing skipped because this filesystem cannot prove no-symlink traversal; " +
                "the previous Markdown checkpoint was preserved"
        private val MARKDOWN_EXTENSIONS = setOf("md", "markdown", "mdx")
        private val SECURE_READ_OPTIONS: Set<OpenOption> = setOf(
            StandardOpenOption.READ,
            LinkOption.NOFOLLOW_LINKS,
        )
    }
}

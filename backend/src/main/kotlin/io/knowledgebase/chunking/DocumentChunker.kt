package io.knowledgebase.chunking

import io.knowledgebase.model.DocumentKind
import io.knowledgebase.model.CONTENT_REPRESENTATION_METADATA_KEY
import io.knowledgebase.model.CONTENT_REPRESENTATION_NORMALIZED
import io.knowledgebase.model.CONTENT_REPRESENTATION_RAW
import io.knowledgebase.model.EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY
import io.knowledgebase.model.KnowledgeChunk
import io.knowledgebase.model.KnowledgeDocument
import io.knowledgebase.model.RESERVED_EVIDENCE_METADATA_KEYS
import io.knowledgebase.model.SEMANTIC_INDEXABLE_METADATA_KEY
import io.knowledgebase.model.SOURCE_RANGE_DERIVED
import io.knowledgebase.model.SOURCE_RANGE_METADATA_KEY
import io.knowledgebase.model.SOURCE_RANGE_SOURCE
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.max
import kotlinx.serialization.Serializable

@Serializable
data class ChunkingOptions(
    val targetTokens: Int = 420,
    val maximumTokens: Int = 640,
    val overlapTokens: Int = 50,
    val minimumTokens: Int = 20,
) {
    init {
        require(targetTokens in 32..4_096) { "targetTokens must be between 32 and 4096" }
        require(maximumTokens >= targetTokens) { "maximumTokens must be at least targetTokens" }
        require(overlapTokens in 0 until targetTokens) { "overlapTokens must be smaller than targetTokens" }
        require(minimumTokens in 1..targetTokens) { "minimumTokens must be between 1 and targetTokens" }
    }
}

fun interface DocumentChunker {
    fun chunk(document: KnowledgeDocument, options: ChunkingOptions): List<KnowledgeChunk>
}

/** Chooses a structure-aware chunker while preserving deterministic chunk ids. */
class ContextualDocumentChunker : DocumentChunker {
    override fun chunk(document: KnowledgeDocument, options: ChunkingOptions): List<KnowledgeChunk> {
        if (document.content.isBlank()) return emptyList()

        val semanticContent = document.semanticContent?.takeIf(String::isNotBlank)
            ?: return chunkContent(document, document.content, options)
        val rawChunks = chunkContent(
            document = document,
            content = document.content,
            options = options,
            metadata = mapOf(
                CONTENT_REPRESENTATION_METADATA_KEY to CONTENT_REPRESENTATION_RAW,
                SOURCE_RANGE_METADATA_KEY to SOURCE_RANGE_SOURCE,
                SEMANTIC_INDEXABLE_METADATA_KEY to false.toString(),
            ),
        )
        val semanticChunks = chunkContent(
            document = document,
            content = semanticContent,
            options = options,
            firstOrdinal = rawChunks.size,
            sourceBacked = false,
            metadata = mapOf(
                CONTENT_REPRESENTATION_METADATA_KEY to CONTENT_REPRESENTATION_NORMALIZED,
                SOURCE_RANGE_METADATA_KEY to SOURCE_RANGE_DERIVED,
                SEMANTIC_INDEXABLE_METADATA_KEY to true.toString(),
            ),
        ).mapNotNull { projection ->
            evidenceAnchor(projection, rawChunks)?.let { anchor ->
                projection.copy(
                    metadata = projection.metadata +
                        (EVIDENCE_ANCHOR_CHUNK_ID_METADATA_KEY to anchor.id),
                )
            }
        }
        return rawChunks + semanticChunks
    }

    private fun chunkContent(
        document: KnowledgeDocument,
        content: String,
        options: ChunkingOptions,
        firstOrdinal: Int = 0,
        sourceBacked: Boolean = true,
        metadata: Map<String, String> = emptyMap(),
    ): List<KnowledgeChunk> {
        val blocks = when (document.kind) {
            DocumentKind.MARKDOWN,
            DocumentKind.PAGE,
            DocumentKind.ISSUE,
            -> markdownBlocks(content)

            DocumentKind.CODE -> codeBlocks(content, document.language)
            else -> plainTextBlocks(content)
        }

        return assemble(content, blocks, options).mapIndexed { index, segment ->
            segment.toKnowledgeChunk(
                document = document,
                source = content,
                ordinal = firstOrdinal + index,
                sourceBacked = sourceBacked,
                additionalMetadata = metadata,
            )
        }
    }

    private fun evidenceAnchor(
        projection: KnowledgeChunk,
        rawChunks: List<KnowledgeChunk>,
    ): KnowledgeChunk? {
        val projectionTokens = anchorTokens(projection.content)
        if (projectionTokens.isEmpty()) return null
        return rawChunks.asSequence()
            .map { raw -> raw to projectionTokens.intersect(anchorTokens(raw.content)).size }
            .filter { (_, overlap) -> overlap > 0 }
            .sortedWith(
                compareByDescending<Pair<KnowledgeChunk, Int>> { it.second }
                    .thenBy { it.first.ordinal },
            )
            .map(Pair<KnowledgeChunk, Int>::first)
            .firstOrNull()
    }

    private fun anchorTokens(content: String): Set<String> = ANCHOR_TOKEN.findAll(content)
        .map { it.value.lowercase(Locale.ROOT) }
        .filter { token -> token.length >= 3 && token !in ANCHOR_STOP_WORDS }
        .toSet()

    private fun markdownBlocks(content: String): List<TextBlock> {
        val lines = indexedLines(content)
        val result = mutableListOf<TextBlock>()
        val headingPath = mutableListOf<String>()
        var blockStart: Int? = null
        var blockStartLine: Int? = null
        var blockHeadings: List<String> = emptyList()
        var blockEnd = 0
        var blockEndLine = 0
        var inFence = false

        fun flush() {
            val start = blockStart ?: return
            addTrimmedBlock(
                target = result,
                source = content,
                start = start,
                end = blockEnd,
                startLine = blockStartLine ?: 1,
                endLine = blockEndLine,
                headings = blockHeadings,
            )
            blockStart = null
            blockStartLine = null
        }

        for (line in lines) {
            val heading = if (!inFence) MARKDOWN_HEADING.matchEntire(line.text) else null
            if (heading != null) {
                flush()
                val level = heading.groupValues[1].length
                val label = heading.groupValues[2].trim().trimEnd('#').trim()
                while (headingPath.size >= level) headingPath.removeLast()
                while (headingPath.size < level - 1) headingPath.add("Untitled section")
                headingPath.add(label)
                continue
            }

            val fenceLine = FENCE.matchEntire(line.text.trim()) != null
            if (line.text.isBlank() && !inFence) {
                flush()
                continue
            }

            if (blockStart == null) {
                blockStart = line.start
                blockStartLine = line.number
                blockHeadings = headingPath.toList()
            }
            blockEnd = line.end
            blockEndLine = line.number
            if (fenceLine) inFence = !inFence
        }
        flush()
        return result
    }

    private fun plainTextBlocks(content: String): List<TextBlock> {
        val lines = indexedLines(content)
        val result = mutableListOf<TextBlock>()
        var start: IndexedLine? = null
        var end: IndexedLine? = null

        fun flush() {
            val first = start ?: return
            val last = end ?: first
            addTrimmedBlock(result, content, first.start, last.end, first.number, last.number, emptyList())
            start = null
            end = null
        }

        for (line in lines) {
            if (line.text.isBlank()) {
                flush()
            } else {
                if (start == null) start = line
                end = line
            }
        }
        flush()
        return result
    }

    private fun codeBlocks(content: String, language: String?): List<TextBlock> {
        val lines = indexedLines(content)
        if (lines.isEmpty()) return emptyList()
        val declaration = declarationPattern(language)
        val declarationLines = lines.mapIndexedNotNull { index, line ->
            declaration.find(line.text)?.let { match -> index to declarationName(match, line.text) }
        }
        if (declarationLines.isEmpty()) {
            return listOf(TextBlock(0, content.length, 1, lines.last().number, emptyList()))
        }

        val result = mutableListOf<TextBlock>()
        declarationLines.forEachIndexed { declarationIndex, (lineIndex, symbol) ->
            val startLineIndex = if (declarationIndex == 0) 0 else lineIndex
            val nextLineIndex = declarationLines.getOrNull(declarationIndex + 1)?.first ?: lines.size
            val first = lines[startLineIndex]
            val last = lines[nextLineIndex - 1]
            addTrimmedBlock(
                result,
                content,
                first.start,
                last.end,
                first.number,
                last.number,
                listOf("Symbol: $symbol"),
            )
        }
        return result
    }

    private fun assemble(
        source: String,
        initialBlocks: List<TextBlock>,
        options: ChunkingOptions,
    ): List<ChunkSegment> {
        val blocks = initialBlocks.flatMap { splitOversizeBlock(source, it, options) }
        if (blocks.isEmpty()) return emptyList()

        val result = mutableListOf<ChunkSegment>()
        var pending = mutableListOf<TextBlock>()

        fun pendingTokens(): Int = pending.sumOf { tokenCount(source.substring(it.start, it.end)) }

        fun emit() {
            if (pending.isEmpty()) return
            result += segment(source, pending)

            if (options.overlapTokens == 0) {
                pending = mutableListOf()
                return
            }
            val overlap = mutableListOf<TextBlock>()
            var count = 0
            for (block in pending.asReversed()) {
                val blockTokens = tokenCount(source.substring(block.start, block.end))
                if (overlap.isNotEmpty() && count + blockTokens > options.overlapTokens) break
                if (blockTokens > options.overlapTokens) break
                overlap.add(0, block)
                count += blockTokens
            }
            pending = overlap
        }

        for (block in blocks) {
            val blockTokens = tokenCount(source.substring(block.start, block.end))
            val changesContext = pending.isNotEmpty() && pending.last().headings != block.headings
            if (changesContext || (pending.isNotEmpty() && pendingTokens() + blockTokens > options.targetTokens)) {
                emit()
            }
            if (pending.isNotEmpty() && pending.last().headings != block.headings) pending.clear()
            pending += block
            if (pendingTokens() >= options.maximumTokens) emit()
        }
        if (pending.isNotEmpty()) {
            val tail = segment(source, pending)
            if (result.isNotEmpty() && tail.tokenCount < options.minimumTokens &&
                result.last().headings == tail.headings
            ) {
                val previous = result.removeLast()
                val joined = segment(
                    source,
                    listOf(
                        TextBlock(
                            previous.start,
                            tail.end,
                            previous.startLine,
                            tail.endLine,
                            previous.headings,
                        ),
                    ),
                )
                result += joined
            } else if (result.none { it.start == tail.start && it.end == tail.end }) {
                result += tail
            }
        }
        return result.distinctBy { it.start to it.end }
    }

    private fun splitOversizeBlock(
        source: String,
        block: TextBlock,
        options: ChunkingOptions,
    ): List<TextBlock> {
        val text = source.substring(block.start, block.end)
        val matches = TOKEN.findAll(text).toList()
        if (matches.size <= options.maximumTokens) return listOf(block)

        val result = mutableListOf<TextBlock>()
        var tokenStart = 0
        while (tokenStart < matches.size) {
            val tokenEnd = minOf(tokenStart + options.targetTokens, matches.size)
            val localStart = matches[tokenStart].range.first
            val localEnd = matches[tokenEnd - 1].range.last + 1
            val absoluteStart = block.start + localStart
            val absoluteEnd = block.start + localEnd
            val startLine = lineNumberAt(source, absoluteStart)
            val endLine = lineNumberAt(source, max(absoluteStart, absoluteEnd - 1))
            result += TextBlock(absoluteStart, absoluteEnd, startLine, endLine, block.headings)
            if (tokenEnd == matches.size) break
            tokenStart = max(tokenStart + 1, tokenEnd - options.overlapTokens)
        }
        return result
    }

    private fun segment(source: String, blocks: List<TextBlock>): ChunkSegment {
        val first = blocks.first()
        val last = blocks.last()
        var start = first.start
        var end = last.end
        while (start < end && source[start].isWhitespace()) start++
        while (end > start && source[end - 1].isWhitespace()) end--
        val count = tokenCount(source.substring(start, end)).coerceAtLeast(1)
        return ChunkSegment(start, end, lineNumberAt(source, start), lineNumberAt(source, end - 1), first.headings, count)
    }

    private fun ChunkSegment.toKnowledgeChunk(
        document: KnowledgeDocument,
        source: String,
        ordinal: Int,
        sourceBacked: Boolean,
        additionalMetadata: Map<String, String>,
    ): KnowledgeChunk {
        val content = source.substring(start, end)
        val prefix = buildList {
            add("Document: ${document.title}")
            if (headings.isNotEmpty()) add("Section: ${headings.joinToString(" > ")}")
            document.language?.takeIf(String::isNotBlank)?.let { add("Language: $it") }
        }.joinToString("\n")
        val contextual = "$prefix\n\n$content"
        val id = deterministicId(document.id, ordinal, start, end, contextual)
        return KnowledgeChunk(
            id = id,
            documentId = document.id,
            sourceId = document.sourceId,
            projectIds = document.projectIds,
            ordinal = ordinal,
            content = content,
            contextualText = contextual,
            headingPath = headings,
            lineStart = startLine.takeIf { sourceBacked },
            lineEnd = endLine.takeIf { sourceBacked },
            charStart = start.takeIf { sourceBacked } ?: 0,
            charEnd = end.takeIf { sourceBacked } ?: 0,
            tokenCount = tokenCount,
            metadata = buildMap {
                putAll(document.metadata - RESERVED_EVIDENCE_METADATA_KEYS)
                put("documentTitle", document.title)
                document.url?.let { put("documentUrl", it) }
                document.language?.let { put("language", it) }
                put("documentKind", document.kind.name)
                put("contentHash", document.contentHash)
                putAll(additionalMetadata)
            },
            authority = document.authority,
            accessPolicy = document.accessPolicy,
            sourceModifiedAt = document.sourceModifiedAt,
            indexedAt = document.indexedAt,
        )
    }

    private fun addTrimmedBlock(
        target: MutableList<TextBlock>,
        source: String,
        start: Int,
        end: Int,
        startLine: Int,
        endLine: Int,
        headings: List<String>,
    ) {
        var trimmedStart = start
        var trimmedEnd = end
        while (trimmedStart < trimmedEnd && source[trimmedStart].isWhitespace()) trimmedStart++
        while (trimmedEnd > trimmedStart && source[trimmedEnd - 1].isWhitespace()) trimmedEnd--
        if (trimmedStart < trimmedEnd) {
            target += TextBlock(
                trimmedStart,
                trimmedEnd,
                max(startLine, lineNumberAt(source, trimmedStart)),
                minOf(endLine, lineNumberAt(source, trimmedEnd - 1)),
                headings,
            )
        }
    }

    private fun indexedLines(source: String): List<IndexedLine> {
        if (source.isEmpty()) return emptyList()
        val result = mutableListOf<IndexedLine>()
        var start = 0
        var number = 1
        source.forEachIndexed { index, char ->
            if (char == '\n') {
                val textEnd = if (index > start && source[index - 1] == '\r') index - 1 else index
                result += IndexedLine(number++, start, textEnd, source.substring(start, textEnd))
                start = index + 1
            }
        }
        if (start <= source.length) {
            result += IndexedLine(number, start, source.length, source.substring(start))
        }
        return result
    }

    private fun lineNumberAt(source: String, position: Int): Int {
        if (position <= 0) return 1
        var lines = 1
        for (index in 0 until minOf(position, source.length)) if (source[index] == '\n') lines++
        return lines
    }

    private fun declarationPattern(language: String?): Regex = when (language?.lowercase()) {
        "python", "py" -> PYTHON_DECLARATION
        "javascript", "typescript", "js", "ts", "tsx", "jsx" -> JAVASCRIPT_DECLARATION
        else -> JVM_DECLARATION
    }

    private fun declarationName(match: MatchResult, line: String): String =
        match.groupValues.drop(1).firstOrNull { it.isNotBlank() }
            ?: line.trim().take(80)

    private fun deterministicId(
        documentId: String,
        ordinal: Int,
        start: Int,
        end: Int,
        contextualText: String,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$documentId\u0000$ordinal\u0000$start\u0000$end\u0000$contextualText".toByteArray())
            .take(16)
            .joinToString("") { "%02x".format(it) }
        return "chunk_$digest"
    }

    private data class IndexedLine(val number: Int, val start: Int, val end: Int, val text: String)
    private data class TextBlock(
        val start: Int,
        val end: Int,
        val startLine: Int,
        val endLine: Int,
        val headings: List<String>,
    )

    private data class ChunkSegment(
        val start: Int,
        val end: Int,
        val startLine: Int,
        val endLine: Int,
        val headings: List<String>,
        val tokenCount: Int,
    )

    companion object {
        private val TOKEN = Regex("[\\p{L}\\p{N}_]+|[^\\s]")
        private val ANCHOR_TOKEN = Regex("[\\p{L}\\p{N}_./:-]+")
        private val ANCHOR_STOP_WORDS = setOf(
            "and", "are", "code", "decision", "for", "from", "how", "question", "resolution", "summary",
            "systems", "that", "the", "this", "thread", "was", "were", "what", "when", "where", "which",
            "with", "you", "your",
        )
        private val MARKDOWN_HEADING = Regex("^(#{1,6})\\s+(.+?)\\s*$")
        private val FENCE = Regex("^(?:```|~~~).*$")
        private val PYTHON_DECLARATION = Regex("^\\s*(?:async\\s+)?(?:def|class)\\s+([A-Za-z_][A-Za-z0-9_]*)")
        private val JAVASCRIPT_DECLARATION = Regex(
            "^\\s*(?:export\\s+)?(?:default\\s+)?(?:async\\s+)?(?:class|function|interface|type|enum)\\s+([A-Za-z_$][A-Za-z0-9_$]*)|" +
                "^\\s*(?:export\\s+)?(?:const|let|var)\\s+([A-Za-z_$][A-Za-z0-9_$]*)",
        )
        private val JVM_DECLARATION = Regex(
            "^\\s*(?:(?:public|private|protected|internal|open|abstract|final|sealed|data|value|suspend|inline|static)\\s+)*" +
                "(?:class|interface|object|enum\\s+class|fun|record)\\s+([A-Za-z_][A-Za-z0-9_]*)",
        )

        fun tokenCount(text: String): Int = TOKEN.findAll(text).count()
    }
}

package io.knowledgebase.connectors.jira

import java.net.URI
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Deterministic, non-HTML rendering for the Jira REST v3 Atlassian Document Format.
 * Unknown nodes retain their text-bearing children; remote media is never fetched or embedded.
 */
internal object JiraAdfRenderer {
    fun render(value: JsonElement?): String {
        if (value == null || value is JsonNull) return ""
        if (value is JsonPrimitive) return escapeText(value.contentOrNull.orEmpty())
        return normalizeBlocks(renderElement(value, listDepth = 0))
    }

    private fun renderElement(value: JsonElement, listDepth: Int): String = when (value) {
        JsonNull -> ""
        is JsonPrimitive -> escapeText(value.contentOrNull.orEmpty())
        is JsonArray -> value.joinToString(separator = "") { renderElement(it, listDepth) }
        is JsonObject -> renderNode(value, listDepth)
    }

    private fun renderNode(node: JsonObject, listDepth: Int): String {
        val type = node.string("type")
        val children = node.array("content")
        return when (type) {
            "doc" -> children.joinToString(separator = "") { renderElement(it, listDepth) }
            "paragraph" -> renderInline(children, listDepth).trimEnd() + "\n\n"
            "heading" -> {
                val level = node.objectValue("attrs")?.int("level")?.coerceIn(1, 6) ?: 1
                "${"#".repeat(level)} ${renderInline(children, listDepth).trim()}\n\n"
            }
            "text" -> applyMarks(node.string("text"), node.array("marks"))
            "hardBreak" -> "  \n"
            "rule" -> "---\n\n"
            "blockquote" -> quote(children.joinToString(separator = "") { renderElement(it, listDepth) })
            "codeBlock" -> codeBlock(
                rawText(children),
                node.objectValue("attrs")?.string("language"),
            )
            "bulletList" -> renderList(children, ordered = false, listDepth = listDepth)
            "orderedList" -> renderList(children, ordered = true, listDepth = listDepth)
            "listItem" -> children.joinToString(separator = "") { renderElement(it, listDepth + 1) }
            "table" -> renderTable(children, listDepth)
            "tableRow" -> renderTableRow(children, listDepth)
            "tableCell", "tableHeader" -> renderInline(children, listDepth).trim()
            "mention" -> {
                val attrs = node.objectValue("attrs")
                val label = attrs?.string("text").orEmpty().ifBlank { attrs?.string("id").orEmpty() }
                if (label.isBlank()) "@unknown" else escapeText(if (label.startsWith('@')) label else "@$label")
            }
            "emoji" -> {
                val attrs = node.objectValue("attrs")
                escapeText(attrs?.string("text").orEmpty().ifBlank { attrs?.string("shortName").orEmpty() })
            }
            "status" -> escapeText(node.objectValue("attrs")?.string("text").orEmpty())
            "date" -> escapeText(node.objectValue("attrs")?.string("timestamp").orEmpty())
            "inlineCard", "blockCard", "embedCard" -> card(node.objectValue("attrs"))
            "media", "mediaSingle", "mediaGroup" -> "[Media omitted]"
            else -> {
                val renderedChildren = children.joinToString(separator = "") { renderElement(it, listDepth) }
                renderedChildren.ifBlank { escapeText(node.objectValue("attrs")?.string("text").orEmpty()) }
            }
        }
    }

    private fun renderInline(children: JsonArray, listDepth: Int): String =
        children.joinToString(separator = "") { renderElement(it, listDepth) }

    private fun renderList(children: JsonArray, ordered: Boolean, listDepth: Int): String {
        val indent = "  ".repeat(listDepth)
        return children.mapIndexed { index, item ->
            val body = renderElement(item, listDepth).trim()
            val marker = if (ordered) "${index + 1}. " else "- "
            body.lineSequence().mapIndexed { lineIndex, line ->
                if (lineIndex == 0) "$indent$marker$line" else "$indent  $line"
            }.joinToString("\n")
        }.joinToString(separator = "\n", postfix = "\n\n")
    }

    private fun renderTable(rows: JsonArray, listDepth: Int): String {
        val rendered = rows.mapNotNull { row ->
            val cells = (row as? JsonObject)?.array("content")?.map { cell ->
                renderElement(cell, listDepth).trim().replace("|", "\\|").replace(Regex("\\s+"), " ")
            }.orEmpty()
            cells.takeIf(List<String>::isNotEmpty)
        }
        if (rendered.isEmpty()) return ""
        val width = rendered.maxOf(List<String>::size)
        val normalized = rendered.map { row -> row + List(width - row.size) { "" } }
        return buildString {
            append(normalized.first().joinToString(prefix = "| ", separator = " | ", postfix = " |\n"))
            append(List(width) { "---" }.joinToString(prefix = "| ", separator = " | ", postfix = " |\n"))
            normalized.drop(1).forEach { row ->
                append(row.joinToString(prefix = "| ", separator = " | ", postfix = " |\n"))
            }
            append('\n')
        }
    }

    private fun renderTableRow(cells: JsonArray, listDepth: Int): String = cells
        .joinToString(prefix = "| ", separator = " | ", postfix = " |\n") {
            renderElement(it, listDepth).trim().replace("|", "\\|").replace(Regex("\\s+"), " ")
        }

    private fun quote(value: String): String = value.trim()
        .lineSequence()
        .joinToString(separator = "\n", postfix = "\n\n") { "> $it" }

    private fun codeBlock(value: String, language: String?): String {
        val fenceLength = maxOf(3, BACKTICK_RUN.findAll(value).maxOfOrNull { it.value.length + 1 } ?: 3)
        val fence = "`".repeat(fenceLength)
        val safeLanguage = language?.takeIf { it.matches(SAFE_CODE_LANGUAGE) }.orEmpty()
        return "$fence$safeLanguage\n${value.trimEnd()}\n$fence\n\n"
    }

    private fun rawText(children: JsonArray): String = buildString {
        fun appendRaw(value: JsonElement) {
            when (value) {
                JsonNull -> Unit
                is JsonPrimitive -> append(value.contentOrNull.orEmpty())
                is JsonArray -> value.forEach(::appendRaw)
                is JsonObject -> {
                    if (value.string("type") == "hardBreak") append('\n')
                    value["text"]?.jsonPrimitive?.contentOrNull?.let(::append)
                    value.array("content").forEach(::appendRaw)
                }
            }
        }
        children.forEach(::appendRaw)
    }

    private fun applyMarks(raw: String, marks: JsonArray): String {
        val hasCode = marks.any { (it as? JsonObject)?.string("type") == "code" }
        var value = if (hasCode) codeSpan(raw) else escapeText(raw)
        marks.mapNotNull { it as? JsonObject }.forEach { mark ->
            when (mark.string("type")) {
                "strong" -> value = "**$value**"
                "em" -> value = "*$value*"
                "strike" -> value = "~~$value~~"
                "link" -> if (!hasCode) {
                    safeLink(mark.objectValue("attrs")?.string("href"))?.let { href ->
                        value = "[$value](<$href>)"
                    }
                }
            }
        }
        return value
    }

    private fun codeSpan(value: String): String {
        val fenceLength = maxOf(1, BACKTICK_RUN.findAll(value).maxOfOrNull { it.value.length + 1 } ?: 1)
        val fence = "`".repeat(fenceLength)
        return "$fence$value$fence"
    }

    private fun card(attrs: JsonObject?): String {
        val url = safeLink(attrs?.string("url")) ?: return "[Link omitted]"
        return "<$url>"
    }

    private fun safeLink(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.length in 1..2_048 } ?: return null
        if (value.any { it.isWhitespace() || it == '<' || it == '>' || it.isISOControl() }) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.isAbsolute || !uri.scheme.equals("https", true) || uri.host.isNullOrBlank() || uri.userInfo != null) return null
        return value
    }

    private fun escapeText(value: String): String = value
        .replace("\\", "\\\\")
        .replace(Regex("([`*_{}\\[\\]<>#])"), "\\\\$1")

    private fun normalizeBlocks(value: String): String = value
        .replace(Regex("[ \\t]+\\n"), "\n")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    private fun JsonObject.string(name: String): String =
        (this[name] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.int(name: String): Int? =
        (this[name] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.array(name: String): JsonArray =
        (this[name] as? JsonArray) ?: JsonArray(emptyList())

    private fun JsonObject.objectValue(name: String): JsonObject? =
        this[name]?.let { it as? JsonObject }

    private val SAFE_CODE_LANGUAGE = Regex("[A-Za-z0-9_+.-]{1,64}")
    private val BACKTICK_RUN = Regex("`+")
}

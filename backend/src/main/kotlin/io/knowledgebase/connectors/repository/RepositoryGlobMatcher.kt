package io.knowledgebase.connectors.repository

internal class RepositoryGlobMatcher(patterns: List<String>) {
    private val expressions = patterns.map(::compile)

    fun matches(relativePath: String): Boolean {
        val normalized = relativePath.replace('\\', '/').removePrefix("./").trimStart('/')
        return expressions.any { it.matches(normalized) }
    }

    fun matchesDirectory(relativePath: String): Boolean =
        matches(relativePath) || matches("${relativePath.trimEnd('/')}/__knowledge_directory_probe__")

    private fun compile(rawPattern: String): Regex {
        require(rawPattern.isNotBlank()) { "Repository glob must not be blank" }
        require('\u0000' !in rawPattern) { "Repository glob must not contain NUL" }
        val pattern = rawPattern.replace('\\', '/').removePrefix("./").trimStart('/')
        require(!pattern.split('/').contains("..")) { "Repository glob must not traverse parent directories" }

        val result = StringBuilder("^")
        var index = 0
        while (index < pattern.length) {
            val character = pattern[index]
            when {
                character == '*' && index + 1 < pattern.length && pattern[index + 1] == '*' -> {
                    index += 2
                    if (index < pattern.length && pattern[index] == '/') {
                        result.append("(?:.*/)?")
                        index += 1
                    } else {
                        result.append(".*")
                    }
                }
                character == '*' -> {
                    result.append("[^/]*")
                    index += 1
                }
                character == '?' -> {
                    result.append("[^/]")
                    index += 1
                }
                character in ".+()^$|{}[]" -> {
                    result.append('\\').append(character)
                    index += 1
                }
                else -> {
                    result.append(character)
                    index += 1
                }
            }
        }
        return Regex(result.append('$').toString())
    }
}

package me.rerere.rikkihub.data.ocr

import java.io.File

object OcrDictParser {
    fun parse(file: File): List<String> = parse(file.readText(Charsets.UTF_8))

    fun parse(yamlContent: String): List<String> {
        val lines = yamlContent.replace("\r\n", "\n").replace('\r', '\n').lines()
        val postProcessLine = lines.indexOfFirst { it.trim() == "PostProcess:" }
        require(postProcessLine >= 0) { "Missing PostProcess section in OCR dictionary YAML" }

        val postProcessIndent = leadingSpaces(lines[postProcessLine])
        val characterDictLine = findCharacterDictLine(lines, postProcessLine + 1, postProcessIndent)
        require(characterDictLine >= 0) { "Missing character_dict in PostProcess section" }

        val characterDictIndent = leadingSpaces(lines[characterDictLine])
        val characters = mutableListOf<String>()
        var lineIndex = characterDictLine + 1
        while (lineIndex < lines.size) {
            val line = lines[lineIndex]
            val indent = leadingSpaces(line)
            val content = line.substring(indent)
            val trimmed = content.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                lineIndex++
                continue
            }

            if (!content.startsWith("-")) {
                if (indent <= characterDictIndent) break
                lineIndex++
                continue
            }

            characters.add(parseYamlListScalar(content.substring(1)))
            lineIndex++
        }

        require(characters.isNotEmpty()) { "Empty character_dict in OCR dictionary YAML" }
        if (characters.last() != " ") {
            characters.add(" ")
        }
        return characters
    }

    private fun findCharacterDictLine(
        lines: List<String>,
        startLine: Int,
        postProcessIndent: Int,
    ): Int {
        var lineIndex = startLine
        while (lineIndex < lines.size) {
            val line = lines[lineIndex]
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                lineIndex++
                continue
            }
            val indent = leadingSpaces(line)
            if (indent <= postProcessIndent) break
            if (trimmed == "character_dict:") return lineIndex
            lineIndex++
        }
        return -1
    }

    private fun leadingSpaces(line: String): Int {
        val firstNonSpace = line.indexOfFirst { it != ' ' }
        return if (firstNonSpace < 0) line.length else firstNonSpace
    }

    private fun parseYamlListScalar(rawValue: String): String {
        val value = rawValue.dropWhile { it == ' ' }
        if (value.length >= 2 && value.first() == '\'' && value.last() == '\'') {
            return value.substring(1, value.length - 1).replace("''", "'")
        }
        if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            return unescapeDoubleQuoted(value.substring(1, value.length - 1))
        }
        return value
    }

    private fun unescapeDoubleQuoted(raw: String): String {
        if ('\\' !in raw) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> {
                        sb.append('\\')
                        sb.append(next)
                    }
                }
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }
}

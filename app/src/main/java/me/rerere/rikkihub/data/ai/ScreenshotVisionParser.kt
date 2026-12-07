package me.rerere.rikkihub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.classifyProviderFinishReason
import java.util.Locale

data class ScreenshotVisionProgress(
    val sourceText: String,
    val translatedText: String,
)

sealed interface ScreenshotVisionParsed {
    data object EmptyScreen : ScreenshotVisionParsed
    data class Complete(val sourceText: String, val translatedText: String) : ScreenshotVisionParsed
    data class Truncated(val partialSource: String, val partialTranslation: String) : ScreenshotVisionParsed
    data class ProtocolError(val rawPreviewLength: Int) : ScreenshotVisionParsed
}

object ScreenshotVisionParser {

    private val EMPTY_TAG_REGEX = Regex("""^<empty\s*(?:/>|>\s*</empty>)$""", RegexOption.IGNORE_CASE)
    private val SOURCE_OPEN_REGEX = Regex("""<source\s*>""", RegexOption.IGNORE_CASE)
    private val SOURCE_CLOSE_REGEX = Regex("""</source\s*>""", RegexOption.IGNORE_CASE)
    private val TRANSLATION_OPEN_REGEX = Regex("""<translation\s*>""", RegexOption.IGNORE_CASE)
    private val TRANSLATION_CLOSE_REGEX = Regex("""</translation\s*>""", RegexOption.IGNORE_CASE)
    private val ANY_PROTOCOL_TAG_REGEX = Regex(
        """</?(?:source|translation|empty)(?:\s|/|>|$)""",
        RegexOption.IGNORE_CASE,
    )

    private val REFUSAL_PATTERNS = listOf(
        "i'm sorry",
        "i am sorry",
        "sorry, i can't",
        "sorry, i cannot",
        "i cannot assist",
        "i can't assist",
        "i cannot fulfill",
        "i can't fulfill",
        "i cannot help",
        "i can't help",
        "i cannot view",
        "i can't view",
        "i cannot see the image",
        "i can't see the image",
        "i cannot read the image",
        "i can't read the image",
        "i cannot process",
        "i can't process",
        "i'm unable to",
        "i am unable to",
        "unable to process the image",
        "unable to read the image",
        "as an ai",
        "no image provided",
        "please provide an image",
        "抱歉，我无法",
        "抱歉,我无法",
        "对不起，我无法",
        "对不起,我无法",
        "作为一个ai",
        "作为人工智能",
        "我无法查看",
        "我无法处理",
        "我无法识别",
        "我无法协助",
        "请提供图片",
    )

    fun buildPrompt(targetLanguage: Locale): String {
        val displayName = targetLanguage.getDisplayName(Locale.ENGLISH).trim()
        val tag = targetLanguage.toLanguageTag().trim()
        val targetDesc = when {
            displayName.isNotEmpty() && tag.isNotEmpty() -> "$displayName ($tag)"
            tag.isNotEmpty() -> tag
            else -> targetLanguage.toString()
        }
        return """
            Read all visible text in this screenshot and translate it accurately and naturally into $targetDesc.
            Respond with ONLY a single raw JSON object (no markdown fences, no extra text):
            {"empty":false,"source":"<all visible text in the image>","translation":"<translated text in $targetDesc>"}
            If there is no readable text in the image, respond with ONLY:
            {"empty":true,"source":"","translation":""}
            Preserve line breaks using \n inside JSON strings.
        """.trimIndent()
    }

    fun parseStreaming(accumulated: String): ScreenshotVisionProgress? {
        if (accumulated.isBlank()) return null
        val (stripped, _) = stripOuterCodeFence(accumulated, allowUnclosed = true)
        if (stripped.isEmpty()) return null

        if (stripped.startsWith("{")) {
            val scan = scanPartialJsonObject(stripped)
            if (scan.emptyFlag == true && scan.source.isNullOrBlank() && scan.translation.isNullOrBlank()) {
                return null
            }
            val src = scan.source.orEmpty()
            val dst = scan.translation.orEmpty()
            return if (src.isNotEmpty() || dst.isNotEmpty()) {
                ScreenshotVisionProgress(sourceText = src, translatedText = dst)
            } else {
                null
            }
        }

        if (SOURCE_OPEN_REGEX.containsMatchIn(stripped) || TRANSLATION_OPEN_REGEX.containsMatchIn(stripped)) {
            val (src, dst) = extractStreamingTags(stripped)
            return if (src.isNotEmpty() || dst.isNotEmpty()) {
                ScreenshotVisionProgress(sourceText = src, translatedText = dst)
            } else {
                null
            }
        }

        return null
    }

    fun parseFinal(accumulated: String, finishReason: String?): ScreenshotVisionParsed {
        val rawLength = accumulated.length
        if (accumulated.isBlank()) return ScreenshotVisionParsed.ProtocolError(rawLength)

        val stopReason = classifyProviderFinishReason(finishReason)
        if (stopReason == MessageStopReason.CONTENT_FILTER) {
            return ScreenshotVisionParsed.ProtocolError(rawLength)
        }
        val isTruncated = stopReason == MessageStopReason.MAX_TOKENS ||
            stopReason == MessageStopReason.INCOMPLETE

        val (stripped, hadUnclosedFence) = stripOuterCodeFence(accumulated, allowUnclosed = false)
        if (stripped.isBlank()) return ScreenshotVisionParsed.ProtocolError(rawLength)

        if (EMPTY_TAG_REGEX.matches(stripped)) {
            return ScreenshotVisionParsed.EmptyScreen
        }

        if (stripped.startsWith("{")) {
            return parseFinalJson(stripped, isTruncated, rawLength)
        }

        if (stripped.startsWith("[")) {
            return if (isTruncated) {
                ScreenshotVisionParsed.Truncated(partialSource = "", partialTranslation = "")
            } else {
                ScreenshotVisionParsed.ProtocolError(rawLength)
            }
        }

        if (ANY_PROTOCOL_TAG_REGEX.containsMatchIn(stripped)) {
            return parseFinalTags(stripped, isTruncated, rawLength)
        }

        if (isTruncated) {
            return ScreenshotVisionParsed.Truncated(partialSource = "", partialTranslation = stripped)
        }
        if (hadUnclosedFence || looksLikeRefusalOrGarbage(stripped)) {
            return ScreenshotVisionParsed.ProtocolError(rawLength)
        }

        return ScreenshotVisionParsed.Complete(sourceText = "", translatedText = stripped)
    }

    private fun parseFinalJson(
        stripped: String,
        isTruncated: Boolean,
        rawLength: Int,
    ): ScreenshotVisionParsed {
        val parsedObject = runCatching { Json.parseToJsonElement(stripped) as? JsonObject }.getOrNull()
        if (parsedObject == null) {
            if (isTruncated) {
                val partial = scanPartialJsonObject(stripped)
                return ScreenshotVisionParsed.Truncated(
                    partialSource = partial.source.orEmpty().trim(),
                    partialTranslation = partial.translation.orEmpty().trim(),
                )
            }
            return ScreenshotVisionParsed.ProtocolError(rawLength)
        }

        val hasKnownKey = "empty" in parsedObject || "source" in parsedObject || "translation" in parsedObject
        if (!hasKnownKey) return ScreenshotVisionParsed.ProtocolError(rawLength)

        val emptyElem = parsedObject["empty"]
        val emptyFlag = when (emptyElem) {
            null, JsonNull -> null
            is JsonPrimitive -> emptyElem.booleanOrNull ?: return ScreenshotVisionParsed.ProtocolError(rawLength)
            else -> return ScreenshotVisionParsed.ProtocolError(rawLength)
        }

        val sourceElem = parsedObject["source"]
        val source = when (sourceElem) {
            null, JsonNull -> ""
            is JsonPrimitive -> {
                if (!sourceElem.isString) return ScreenshotVisionParsed.ProtocolError(rawLength)
                sourceElem.content.trim()
            }
            else -> return ScreenshotVisionParsed.ProtocolError(rawLength)
        }

        val translationElem = parsedObject["translation"]
        val translation = when (translationElem) {
            null, JsonNull -> ""
            is JsonPrimitive -> {
                if (!translationElem.isString) return ScreenshotVisionParsed.ProtocolError(rawLength)
                translationElem.content.trim()
            }
            else -> return ScreenshotVisionParsed.ProtocolError(rawLength)
        }

        if (emptyFlag == true && translation.isEmpty()) {
            return ScreenshotVisionParsed.EmptyScreen
        }
        if (source.isEmpty() && translation.isEmpty()) {
            return ScreenshotVisionParsed.EmptyScreen
        }
        if (translation.isNotEmpty()) {
            return ScreenshotVisionParsed.Complete(sourceText = source, translatedText = translation)
        }
        return if (isTruncated) {
            ScreenshotVisionParsed.Truncated(partialSource = source, partialTranslation = "")
        } else {
            ScreenshotVisionParsed.ProtocolError(rawLength)
        }
    }

    private fun parseFinalTags(
        stripped: String,
        isTruncated: Boolean,
        rawLength: Int,
    ): ScreenshotVisionParsed {
        val srcOpen = SOURCE_OPEN_REGEX.find(stripped)
        val dstOpen = TRANSLATION_OPEN_REGEX.find(stripped)

        if (srcOpen != null && dstOpen != null && dstOpen.range.first >= srcOpen.range.last) {
            val srcOpenEnd = srcOpen.range.last + 1
            val dstOpenStart = dstOpen.range.first
            val dstOpenEnd = dstOpen.range.last + 1

            val srcClose = SOURCE_CLOSE_REGEX.findAll(stripped.substring(srcOpenEnd, dstOpenStart)).lastOrNull()
            val dstClose = TRANSLATION_CLOSE_REGEX.findAll(stripped.substring(dstOpenEnd)).lastOrNull()

            if (srcClose != null && dstClose != null) {
                val src = stripped.substring(srcOpenEnd, srcOpenEnd + srcClose.range.first).trim()
                val dst = stripped.substring(dstOpenEnd, dstOpenEnd + dstClose.range.first).trim()
                return when {
                    src.isEmpty() && dst.isEmpty() -> ScreenshotVisionParsed.EmptyScreen
                    dst.isNotEmpty() -> ScreenshotVisionParsed.Complete(sourceText = src, translatedText = dst)
                    isTruncated -> ScreenshotVisionParsed.Truncated(partialSource = src, partialTranslation = "")
                    else -> ScreenshotVisionParsed.ProtocolError(rawLength)
                }
            }

            val (partialSrc, partialDst) = extractStreamingTags(stripped)
            return if (isTruncated) {
                ScreenshotVisionParsed.Truncated(partialSource = partialSrc, partialTranslation = partialDst)
            } else {
                ScreenshotVisionParsed.ProtocolError(rawLength)
            }
        }

        if (srcOpen == null && dstOpen != null) {
            val dstOpenEnd = dstOpen.range.last + 1
            val dstClose = TRANSLATION_CLOSE_REGEX.findAll(stripped.substring(dstOpenEnd)).lastOrNull()
            if (dstClose != null) {
                val dst = stripped.substring(dstOpenEnd, dstOpenEnd + dstClose.range.first).trim()
                return if (dst.isEmpty()) {
                    ScreenshotVisionParsed.EmptyScreen
                } else {
                    ScreenshotVisionParsed.Complete(sourceText = "", translatedText = dst)
                }
            }
            val partialDst = stripTrailingPartialTag(stripped.substring(dstOpenEnd), "</translation>").trim()
            return if (isTruncated) {
                ScreenshotVisionParsed.Truncated(partialSource = "", partialTranslation = partialDst)
            } else {
                ScreenshotVisionParsed.ProtocolError(rawLength)
            }
        }

        if (srcOpen != null) {
            val (partialSrc, _) = extractStreamingTags(stripped)
            return if (isTruncated) {
                ScreenshotVisionParsed.Truncated(partialSource = partialSrc, partialTranslation = "")
            } else {
                ScreenshotVisionParsed.ProtocolError(rawLength)
            }
        }

        return if (isTruncated) {
            ScreenshotVisionParsed.Truncated(partialSource = "", partialTranslation = "")
        } else {
            ScreenshotVisionParsed.ProtocolError(rawLength)
        }
    }

    private fun extractStreamingTags(stripped: String): Pair<String, String> {
        val srcOpen = SOURCE_OPEN_REGEX.find(stripped)
        val dstOpen = TRANSLATION_OPEN_REGEX.find(stripped)

        val src = if (srcOpen != null) {
            val srcOpenEnd = srcOpen.range.last + 1
            val limit = if (dstOpen != null && dstOpen.range.first >= srcOpenEnd) {
                dstOpen.range.first
            } else {
                stripped.length
            }
            val region = stripped.substring(srcOpenEnd, limit)
            val close = SOURCE_CLOSE_REGEX.findAll(region).lastOrNull()
            val rawSrc = if (close != null) {
                region.substring(0, close.range.first)
            } else {
                stripTrailingPartialTag(region, "</source>")
            }
            rawSrc.trim()
        } else {
            ""
        }

        val dst = if (dstOpen != null) {
            val dstOpenEnd = dstOpen.range.last + 1
            val region = stripped.substring(dstOpenEnd)
            val close = TRANSLATION_CLOSE_REGEX.findAll(region).lastOrNull()
            val rawDst = if (close != null) {
                region.substring(0, close.range.first)
            } else {
                stripTrailingPartialTag(region, "</translation>")
            }
            rawDst.trim()
        } else {
            ""
        }

        return src to dst
    }

    private fun stripTrailingPartialTag(text: String, closingTag: String): String {
        val maxCheck = minOf(text.length, closingTag.length - 1)
        for (len in maxCheck downTo 1) {
            if (text.regionMatches(text.length - len, closingTag, 0, len, ignoreCase = true)) {
                return text.substring(0, text.length - len)
            }
        }
        return text
    }

    private fun stripOuterCodeFence(raw: String, allowUnclosed: Boolean): Pair<String, Boolean> {
        val trimmed = raw.trim().removePrefix("\uFEFF").trim()
        if (!trimmed.startsWith("```")) return trimmed to false

        val firstNewline = trimmed.indexOf('\n')
        if (firstNewline < 0) {
            return (if (allowUnclosed) "" else trimmed) to true
        }

        val header = trimmed.substring(3, firstNewline).trim()
        val isValidFenceHeader = header.isEmpty() || header.all {
            it.isLetterOrDigit() || it == '_' || it == '-' || it == '+'
        }
        if (!isValidFenceHeader) return trimmed to false

        val afterOpen = trimmed.substring(firstNewline + 1)
        val trimmedEnd = afterOpen.trimEnd()
        if (trimmedEnd.endsWith("```")) {
            val beforeClose = trimmedEnd.dropLast(3)
            if (beforeClose.isEmpty() || beforeClose.endsWith('\n') || beforeClose.endsWith('\r')) {
                return beforeClose.trim() to false
            }
        }

        val cleaned = if (allowUnclosed) {
            afterOpen.trimStart().replace(Regex("""(?:\r?\n)`{1,2}$"""), "")
        } else {
            afterOpen.trim()
        }
        return cleaned to true
    }

    private fun looksLikeRefusalOrGarbage(text: String): Boolean {
        if (text.none { it.isLetterOrDigit() }) return true
        val normalized = text.trim().lowercase(Locale.ROOT)
        return REFUSAL_PATTERNS.any { pattern -> normalized.contains(pattern) }
    }

    private data class PartialJsonScan(
        val emptyFlag: Boolean? = null,
        val source: String? = null,
        val translation: String? = null,
    )

    private data class JsonStringScan(
        val value: String,
        val nextIndex: Int,
        val closed: Boolean,
    )

    /**
     * Incrementally scans top-level `"empty"`, `"source"`, and `"translation"` fields from a
     * partial or complete JSON object without being confused by escaped quotes, literal tags,
     * nested objects, or incomplete trailing escape sequences.
     */
    private fun scanPartialJsonObject(s: String): PartialJsonScan {
        var i = 0
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length || s[i] != '{') return PartialJsonScan()
        i++

        var emptyFlag: Boolean? = null
        var source: String? = null
        var translation: String? = null

        while (i < s.length) {
            i = skipWs(s, i)
            if (i >= s.length || s[i] == '}') break
            if (s[i] == ',') {
                i++
                continue
            }
            if (s[i] != '"') break

            val keyScan = scanJsonString(s, i + 1)
            if (!keyScan.closed) break
            val key = keyScan.value
            i = skipWs(s, keyScan.nextIndex)
            if (i >= s.length || s[i] != ':') break
            i = skipWs(s, i + 1)
            if (i >= s.length) break

            when (s[i]) {
                '"' -> {
                    val valueScan = scanJsonString(s, i + 1)
                    when (key) {
                        "source" -> source = valueScan.value
                        "translation" -> translation = valueScan.value
                    }
                    i = valueScan.nextIndex
                    if (!valueScan.closed) break
                }

                '{', '[' -> {
                    val next = skipJsonComposite(s, i) ?: break
                    i = next
                }

                else -> {
                    val start = i
                    while (i < s.length && s[i] != ',' && s[i] != '}' && !s[i].isWhitespace()) {
                        i++
                    }
                    val token = s.substring(start, i)
                    if (key == "empty") {
                        when (token) {
                            "true" -> emptyFlag = true
                            "false" -> emptyFlag = false
                        }
                    }
                }
            }
        }

        return PartialJsonScan(emptyFlag = emptyFlag, source = source, translation = translation)
    }

    private fun skipWs(s: String, start: Int): Int {
        var i = start
        while (i < s.length && s[i].isWhitespace()) i++
        return i
    }

    private fun scanJsonString(s: String, start: Int): JsonStringScan {
        val sb = StringBuilder()
        var i = start
        while (i < s.length) {
            val c = s[i]
            if (c == '"') {
                return JsonStringScan(value = sb.toString(), nextIndex = i + 1, closed = true)
            }
            if (c == '\\') {
                if (i + 1 >= s.length) {
                    return JsonStringScan(value = sb.toString(), nextIndex = s.length, closed = false)
                }
                when (val esc = s[i + 1]) {
                    '"' -> {
                        sb.append('"')
                        i += 2
                    }
                    '\\' -> {
                        sb.append('\\')
                        i += 2
                    }
                    '/' -> {
                        sb.append('/')
                        i += 2
                    }
                    'b' -> {
                        sb.append('\b')
                        i += 2
                    }
                    'f' -> {
                        sb.append('\u000C')
                        i += 2
                    }
                    'n' -> {
                        sb.append('\n')
                        i += 2
                    }
                    'r' -> {
                        sb.append('\r')
                        i += 2
                    }
                    't' -> {
                        sb.append('\t')
                        i += 2
                    }
                    'u' -> {
                        if (i + 6 > s.length) {
                            return JsonStringScan(value = sb.toString(), nextIndex = s.length, closed = false)
                        }
                        val code = s.substring(i + 2, i + 6).toIntOrNull(16)
                        if (code != null) {
                            sb.append(code.toChar())
                            i += 6
                        } else {
                            sb.append(esc)
                            i += 2
                        }
                    }
                    else -> {
                        sb.append(esc)
                        i += 2
                    }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return JsonStringScan(value = sb.toString(), nextIndex = s.length, closed = false)
    }

    private fun skipJsonComposite(s: String, start: Int): Int? {
        var depth = 0
        var i = start
        while (i < s.length) {
            when (s[i]) {
                '"' -> {
                    val str = scanJsonString(s, i + 1)
                    if (!str.closed) return null
                    i = str.nextIndex
                }
                '{', '[' -> {
                    depth++
                    i++
                }
                '}', ']' -> {
                    depth--
                    i++
                    if (depth == 0) return i
                }
                else -> i++
            }
        }
        return null
    }
}

package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest

class CodemodeSourceException(message: String) : IllegalArgumentException(message)

data class CodemodeParsedSource(
    val executableCode: String,
    val maxOutputTokens: Int,
    val timeoutMs: Long,
    val scriptSha256: String,
    val fenceStripped: Boolean,
)

object CodemodeSourceParser {
    const val DEFAULT_MAX_OUTPUT_TOKENS = 10_000
    const val MIN_MAX_OUTPUT_TOKENS = 500
    const val MAX_MAX_OUTPUT_TOKENS = 20_000

    const val LOCAL_DEFAULT_TIMEOUT_MS = 120_000L
    const val LOCAL_MAX_TIMEOUT_MS = 180_000L
    const val REMOTE_DEFAULT_TIMEOUT_MS = 240_000L
    const val REMOTE_MAX_TIMEOUT_MS = 300_000L
    const val MIN_TIMEOUT_MS = 1_000L

    private val optionsJson = Json { ignoreUnknownKeys = false }
    private val openFenceRegex = Regex("""^\s*```[a-zA-Z0-9_-]*\s*$""")
    private val closeFenceRegex = Regex("""^\s*```\s*$""")
    private val optionsPrefixRegex = Regex("""^\s*//\s*@options\s*:(.*)$""")
    private val allowedOptionKeys = setOf("max_output_tokens", "timeout_ms")

    fun sha256Hex(rawCode: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(rawCode.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                val i = b.toInt() and 0xFF
                append("0123456789abcdef"[i ushr 4])
                append("0123456789abcdef"[i and 0x0F])
            }
        }
    }

    fun parse(
        rawCode: String,
        isRemoteWorkspace: Boolean = false,
        defaultTimeoutOverrideMs: Long? = null,
        maxTimeoutOverrideMs: Long? = null,
    ): CodemodeParsedSource {
        val normalized = rawCode.replace("\r\n", "\n").replace('\r', '\n')
        val defaultTimeoutMs = defaultTimeoutOverrideMs
            ?: if (isRemoteWorkspace) REMOTE_DEFAULT_TIMEOUT_MS else LOCAL_DEFAULT_TIMEOUT_MS
        val maxTimeoutMs = maxTimeoutOverrideMs
            ?: if (isRemoteWorkspace) REMOTE_MAX_TIMEOUT_MS else LOCAL_MAX_TIMEOUT_MS

        val (unwrapped, fenceStripped) = stripOuterMarkdownFence(normalized)
        val lines = unwrapped.split('\n').toMutableList()

        // Reject @options directives placed after line 1 so models get clear diagnostics.
        for (idx in 1 until lines.size) {
            if (optionsPrefixRegex.matches(lines[idx])) {
                throw CodemodeSourceException(
                    "// @options: directive is only allowed on the first line (found on line ${idx + 1})"
                )
            }
        }

        var maxOutputTokens = DEFAULT_MAX_OUTPUT_TOKENS
        var timeoutMs = defaultTimeoutMs.coerceIn(MIN_TIMEOUT_MS, maxTimeoutMs)

        val firstLineMatch = lines.firstOrNull()?.let { optionsPrefixRegex.matchEntire(it) }
        if (firstLineMatch != null) {
            val payload = firstLineMatch.groupValues[1].trim()
            val obj = try {
                optionsJson.parseToJsonElement(payload).jsonObject
            } catch (e: Exception) {
                throw CodemodeSourceException("Invalid // @options: JSON on line 1: ${e.message}")
            }
            parseOptions(obj, maxTimeoutMs).let { (tokens, timeout) ->
                if (tokens != null) maxOutputTokens = tokens
                if (timeout != null) timeoutMs = timeout
            }
            // Replace line 1 with a blank line so JS stack trace line numbers match user source 1:1.
            lines[0] = ""
        }

        val executable = lines.joinToString("\n")
        return CodemodeParsedSource(
            executableCode = executable,
            maxOutputTokens = maxOutputTokens,
            timeoutMs = timeoutMs,
            scriptSha256 = sha256Hex(rawCode),
            fenceStripped = fenceStripped,
        )
    }

    private fun parseOptions(obj: JsonObject, maxTimeoutMs: Long): Pair<Int?, Long?> {
        val unknown = obj.keys - allowedOptionKeys
        if (unknown.isNotEmpty()) {
            throw CodemodeSourceException(
                "Unknown // @options: key(s): ${unknown.sorted().joinToString(", ")}. " +
                    "Allowed keys: max_output_tokens, timeout_ms"
            )
        }
        val tokens = obj["max_output_tokens"]?.let { elem ->
            val v = (elem as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                ?: throw CodemodeSourceException("// @options: max_output_tokens must be an integer")
            if (v !in MIN_MAX_OUTPUT_TOKENS..MAX_MAX_OUTPUT_TOKENS) {
                throw CodemodeSourceException(
                    "// @options: max_output_tokens must be between $MIN_MAX_OUTPUT_TOKENS and $MAX_MAX_OUTPUT_TOKENS"
                )
            }
            v
        }
        val timeout = obj["timeout_ms"]?.let { elem ->
            val v = (elem as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
                ?: throw CodemodeSourceException("// @options: timeout_ms must be an integer")
            if (v !in MIN_TIMEOUT_MS..maxTimeoutMs) {
                throw CodemodeSourceException(
                    "// @options: timeout_ms must be between $MIN_TIMEOUT_MS and $maxTimeoutMs"
                )
            }
            v
        }
        return tokens to timeout
    }

    private fun stripOuterMarkdownFence(code: String): Pair<String, Boolean> {
        val lines = code.split('\n')
        if (lines.size < 2) return code to false
        val firstNonBlank = lines.indexOfFirst { it.isNotBlank() }
        val lastNonBlank = lines.indexOfLast { it.isNotBlank() }
        if (firstNonBlank < 0 || lastNonBlank <= firstNonBlank) return code to false
        if (!openFenceRegex.matches(lines[firstNonBlank]) || !closeFenceRegex.matches(lines[lastNonBlank])) {
            return code to false
        }
        // Only strip when the fence encloses the entire snippet (no stray inner closing fence).
        val inner = lines.subList(firstNonBlank + 1, lastNonBlank)
        if (inner.any { closeFenceRegex.matches(it) }) return code to false
        return inner.joinToString("\n") to true
    }
}

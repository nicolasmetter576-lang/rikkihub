package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.json
import me.rerere.ai.util.parseRetryAfterMillis
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.Response

private const val MAX_GOOGLE_ERROR_BODY_BYTES = 4096L

/** Sentinel stored in sticky thinking-level fallback caches to indicate omitting the field. */
internal const val OMIT_THINKING_LEVEL = ""
internal const val MAX_GOOGLE_THINKING_LEVEL_FALLBACKS = 2

internal enum class GoogleHttpErrorKind {
    STREAMED_TOOL_ARGUMENTS_UNSUPPORTED,
    THINKING_LEVEL_UNSUPPORTED,
    API_KEY_INVALID,
    CONTEXT_LENGTH_EXCEEDED,
    HISTORY_INVALID,
    TOOL_SCHEMA_INVALID,
    UNKNOWN,
}

internal data class GoogleHttpErrorClassification(
    val kind: GoogleHttpErrorKind,
    /**
     * Controlled constant summary string (never echoes raw upstream error body text) so callers
     * and error matchers (`isContextLengthError`, `isFreehandHistoryError`) work without risking
     * credential echoes in logs or UI.
     */
    val safeDetail: String?,
)

internal class PreFirstEventHttp400(
    val kind: GoogleHttpErrorKind,
    val httpException: HttpException,
) : Exception()

internal fun readBoundedGoogleErrorBody(response: Response?): String? {
    if (response == null) return null
    return runCatching { response.peekBody(MAX_GOOGLE_ERROR_BODY_BYTES).string() }.getOrNull()
}

internal fun classifyGoogleHttpError(response: Response): GoogleHttpErrorClassification {
    val raw = readBoundedGoogleErrorBody(response)
    return classifyGoogleErrorBody(response.code, raw)
}

internal fun classifyGoogleErrorBody(statusCode: Int, rawBody: String?): GoogleHttpErrorClassification {
    if (rawBody.isNullOrBlank()) return GoogleHttpErrorClassification(GoogleHttpErrorKind.UNKNOWN, null)

    val parsedError = runCatching {
        when (val elem = json.parseToJsonElement(rawBody)) {
            is JsonObject -> elem["error"]?.jsonObjectOrNull ?: elem
            is JsonArray -> elem.firstOrNull()?.jsonObjectOrNull?.let { it["error"]?.jsonObjectOrNull ?: it }
            else -> null
        }
    }.getOrNull()

    val reasonsUpper = buildSet {
        val details = parsedError?.get("details") as? JsonArray ?: return@buildSet
        for (detail in details) {
            detail.jsonObjectOrNull?.get("reason")?.jsonPrimitiveOrNull?.contentOrNull
                ?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    val haystack = if (parsedError != null) {
        buildString {
            parsedError["message"]?.jsonPrimitiveOrNull?.contentOrNull?.let { append(it).append(' ') }
            parsedError["status"]?.jsonPrimitiveOrNull?.contentOrNull?.let { append(it).append(' ') }
            val details = parsedError["details"] as? JsonArray
            details?.forEach { detail ->
                val obj = detail.jsonObjectOrNull ?: return@forEach
                obj["reason"]?.jsonPrimitiveOrNull?.contentOrNull?.let { append(it).append(' ') }
                (obj["fieldViolations"] as? JsonArray)?.forEach { violation ->
                    val vObj = violation.jsonObjectOrNull ?: return@forEach
                    vObj["field"]?.jsonPrimitiveOrNull?.contentOrNull?.let { append(it).append(' ') }
                    vObj["description"]?.jsonPrimitiveOrNull?.contentOrNull?.let { append(it).append(' ') }
                }
            }
        }.lowercase()
    } else {
        rawBody.lowercase()
    }

    if ((statusCode == 400 || statusCode == 403) && (
            "API_KEY_INVALID" in reasonsUpper ||
                "api_key_invalid" in haystack ||
                "api key not valid" in haystack ||
                "invalid api key" in haystack
            )
    ) {
        return GoogleHttpErrorClassification(GoogleHttpErrorKind.API_KEY_INVALID, "API key invalid")
    }

    if (statusCode != 400) {
        return GoogleHttpErrorClassification(GoogleHttpErrorKind.UNKNOWN, null)
    }

    if ("streamfunctioncallarguments" in haystack ||
        "stream_function_call_arguments" in haystack ||
        "streaming function call" in haystack ||
        "partial_args" in haystack ||
        "partialargs" in haystack
    ) {
        return GoogleHttpErrorClassification(
            GoogleHttpErrorKind.STREAMED_TOOL_ARGUMENTS_UNSUPPORTED,
            "streamed tool arguments unsupported",
        )
    }

    val mentionsThinkingLevel = "thinkinglevel" in haystack ||
        "thinking_level" in haystack ||
        "thinking level" in haystack
    val mentionsThinkingConfig = "thinkingconfig" in haystack ||
        "thinking_config" in haystack ||
        "thinking mode" in haystack
    val mentionsThinkingRejection = listOf(
        "invalid",
        "unsupported",
        "not supported",
        "not available",
        "unknown",
        "unrecognized",
        "enum",
        "cannot",
        "does not support",
        "is not allowed",
        "must be one of",
        "valid values",
        "allowed values",
        "xhigh",
        "minimal",
    ).any { it in haystack }

    if ((mentionsThinkingLevel && mentionsThinkingRejection) ||
        (mentionsThinkingConfig && ("xhigh" in haystack || "minimal" in haystack || ("level" in haystack && mentionsThinkingRejection)))
    ) {
        return GoogleHttpErrorClassification(
            GoogleHttpErrorKind.THINKING_LEVEL_UNSUPPORTED,
            "thinkingLevel unsupported",
        )
    }

    if (listOf(
            "exceeds the maximum number of tokens",
            "input token count exceeds",
            "token count exceeds",
            "too many tokens",
            "context length",
            "context_length",
            "context window",
            "maximum context",
            "prompt is too long",
            "input is too long",
        ).any { it in haystack }
    ) {
        return GoogleHttpErrorClassification(
            GoogleHttpErrorKind.CONTEXT_LENGTH_EXCEEDED,
            "input exceeds the maximum number of tokens",
        )
    }

    if ("thought_signature" in haystack ||
        "thought signature" in haystack ||
        "thoughtsignature" in haystack
    ) {
        return GoogleHttpErrorClassification(
            GoogleHttpErrorKind.HISTORY_INVALID,
            "invalid history (thought_signature)",
        )
    }

    if (("function response" in haystack || "functionresponse" in haystack || "function_response" in haystack) &&
        listOf("turn", "function call", "function_call", "number", "after", "before", "match", "missing", "must").any { it in haystack }
    ) {
        return GoogleHttpErrorClassification(
            GoogleHttpErrorKind.HISTORY_INVALID,
            "invalid history (function response turn)",
        )
    }

    if ("please ensure that multiturn" in haystack ||
        "roles must" in haystack ||
        ("alternate" in haystack && ("role" in haystack || "user" in haystack || "model" in haystack))
    ) {
        return GoogleHttpErrorClassification(
            GoogleHttpErrorKind.HISTORY_INVALID,
            "invalid history (roles must alternate)",
        )
    }

    if (("function_declarations" in haystack || "functiondeclarations" in haystack || "parameters" in haystack || "schema" in haystack) &&
        listOf("properties", "should be non-empty", "unknown name", "invalid", "missing", "type", "not supported").any { it in haystack }
    ) {
        return GoogleHttpErrorClassification(
            GoogleHttpErrorKind.TOOL_SCHEMA_INVALID,
            "invalid tool schema",
        )
    }

    return GoogleHttpErrorClassification(GoogleHttpErrorKind.UNKNOWN, null)
}

internal fun googleHttpException(
    response: Response,
    classification: GoogleHttpErrorClassification?,
    defaultPrefix: String?,
): HttpException {
    val base = if (defaultPrefix.isNullOrBlank()) {
        "HTTP ${response.code}"
    } else {
        "$defaultPrefix HTTP ${response.code}"
    }
    val detail = classification?.safeDetail
    val message = if (detail != null) "$base: $detail" else base
    return HttpException(
        message = message,
        statusCode = response.code,
        retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
    )
}

internal fun nextThinkingLevelFallback(current: String): String? = when (current.trim().lowercase()) {
    "xhigh" -> "high"
    "minimal" -> "low"
    "medium" -> "high"
    "low", "high" -> OMIT_THINKING_LEVEL
    else -> null
}

internal fun nextThinkingLevelFallbackForError(
    currentLevel: String?,
    kind: GoogleHttpErrorKind,
    thinkingFallbacks: Int,
    triedOpaqueXhighFallback: Boolean,
): String? {
    if (currentLevel == null) return null
    val canDowngrade = when {
        kind == GoogleHttpErrorKind.THINKING_LEVEL_UNSUPPORTED &&
            thinkingFallbacks < MAX_GOOGLE_THINKING_LEVEL_FALLBACKS -> true
        kind == GoogleHttpErrorKind.UNKNOWN &&
            currentLevel == "xhigh" &&
            !triedOpaqueXhighFallback -> true
        else -> false
    }
    if (!canDowngrade) return null
    return nextThinkingLevelFallback(currentLevel)
}

internal fun currentGoogleThinkingLevel(body: JsonObject): String? =
    (body["generationConfig"] as? JsonObject)
        ?.get("thinkingConfig")?.let { it as? JsonObject }
        ?.get("thinkingLevel")?.jsonPrimitiveOrNull?.contentOrNull
        ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

internal fun withGoogleThinkingLevel(body: JsonObject, level: String?): JsonObject {
    val generationConfig = body["generationConfig"] as? JsonObject ?: return body
    val thinkingConfig = generationConfig["thinkingConfig"] as? JsonObject ?: return body
    val updatedThinking = if (level != null) {
        JsonObject(thinkingConfig + ("thinkingLevel" to JsonPrimitive(level)))
    } else {
        if ("thinkingLevel" !in thinkingConfig) return body
        JsonObject(thinkingConfig - "thinkingLevel")
    }
    return JsonObject(
        body + ("generationConfig" to JsonObject(generationConfig + ("thinkingConfig" to updatedThinking)))
    )
}

internal fun currentInteractionsThinkingLevel(body: JsonObject): String? =
    (body["generation_config"] as? JsonObject)
        ?.get("thinking_level")?.jsonPrimitiveOrNull?.contentOrNull
        ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

internal fun withInteractionsThinkingLevel(body: JsonObject, level: String?): JsonObject {
    val generationConfig = body["generation_config"] as? JsonObject ?: return body
    val updatedConfig = if (level != null) {
        JsonObject(generationConfig + ("thinking_level" to JsonPrimitive(level)))
    } else {
        if ("thinking_level" !in generationConfig) return body
        JsonObject(generationConfig - "thinking_level")
    }
    return if (updatedConfig.isEmpty()) {
        JsonObject(body - "generation_config")
    } else {
        JsonObject(body + ("generation_config" to updatedConfig))
    }
}

package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import me.rerere.ai.provider.stream.ToolStreamProtocolException
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.classifyProviderFinishReason

/** A null array can arrive even after STOP. Keep evidence for this request only, without buffering the stream. */
internal class GoogleArrayRecovery {
    private var path: String? = null
    private var hasClientTool = false
    private var hasOutput = false
    private var abnormalReason: String? = null
    private var unknownReason = false

    val active: Boolean get() = path != null

    fun observeFinish(reason: String) {
        when (reason) {
            "STOP", "FINISH_REASON_UNSPECIFIED" -> return
            "MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL" -> {
                hasClientTool = true
                checkToolConflict()
            }
            else -> when (classifyProviderFinishReason(reason)) {
                null -> unknownReason = true
                MessageStopReason.CONTENT_FILTER -> abnormalReason = reason
                else -> if (abnormalReason == null) abnormalReason = reason
            }
        }
    }

    fun readParts(content: JsonObject, grounding: JsonObject?): JsonArray? {
        val raw = content["parts"]
        val parts = raw?.takeUnless { it is JsonNull }?.jsonArray
        if (!active) {
            path = when {
                raw is JsonNull -> "candidates[0].content.parts"
                grounding?.get("groundingChunks") is JsonNull -> "candidates[0].groundingMetadata.groundingChunks"
                else -> null
            }
        }
        for (element in parts.orEmpty()) {
            val part = element as? JsonObject ?: continue
            if ("functionCall" in part) hasClientTool = true
            if (hasOutput || (part["thought"] as? JsonPrimitive)?.booleanOrNull == true) continue
            val value = when {
                "text" in part -> part["text"]
                "functionCall" in part || "toolCall" in part || "toolResponse" in part -> null
                else -> (part["inlineData"] as? JsonObject)?.get("data")
            }
            hasOutput = value is JsonPrimitive && value.isString && value.content.isNotBlank()
        }
        checkToolConflict()
        return parts
    }

    private fun checkToolConflict() {
        if (active && hasClientTool) {
            throw ToolStreamProtocolException(
                "google_null_array_tool_conflict",
                "Google $path is null in a response with a client tool call",
            )
        }
    }

    fun finish(reason: String?): String? {
        if (!active) return reason
        val result = abnormalReason ?: reason
        if (unknownReason || (!hasOutput && classifyProviderFinishReason(result) != MessageStopReason.CONTENT_FILTER)) {
            throw ToolStreamProtocolException(
                "google_null_array_invalid_output",
                "Google $path is null and the response has no usable result",
            )
        }
        return result
    }
}

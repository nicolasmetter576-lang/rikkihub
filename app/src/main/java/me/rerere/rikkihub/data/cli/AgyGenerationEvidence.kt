package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Only the newest generation normally retains the full prompt in agy 1.5.29. */
internal object AgyGenerationEvidence {
    private val textFields = setOf(2, 3, 4, 18, 21)
    private val toolFields = setOf(1, 2, 3)

    fun extract(sessionId: String, stepIndex: Int, data: ByteArray): JsonObject? {
        val row = AgyProto(data)
        if (row.numbers(2).firstOrNull() != stepIndex.toLong()) return null
        val generation = row.message(1) ?: return null
        val system = generation.text(1) ?: return null
        val identity = system.lineSequence().filter { it.startsWith("Conversation ID: ") }.singleOrNull()
        if (identity != "Conversation ID: $sessionId") return null

        // The enclosing config can also contain server addresses, headers and environment variables.
        val config = row.message(3) ?: return null
        val model = config.text(28)?.takeIf { it.isNotBlank() } ?: return null
        val modelId = generation.number(3) ?: return null
        if (config.number(1) != modelId) return null
        val messages = generation.messages(2)
        val response = messages.lastOrNull() ?: return null
        if (response.number(18) != stepIndex.toLong() || response.number(2) != 2L) return null

        val metadata = generation.message(4)
        val modelSession = metadata?.messages(8)?.singleOrNull { it.text(1) == "sessionId" }?.text(2)
        val threshold = generation.message(9)?.message(10)?.number(4)
        val output = config.number(6)
        return buildJsonObject {
            put("model", model)
            if (modelSession != null && modelSession.toLongOrNull()?.toString() == modelSession) {
                put("sessionId", modelSession)
            }
            if (threshold != null && threshold in 1L..Int.MAX_VALUE) put("compressionThreshold", threshold)
            if (output != null && output in 1L..Int.MAX_VALUE) put("maxOutputTokens", output)
            putJsonObject("systemInstruction") {
                putJsonArray("parts") { addJsonObject { put("text", system) } }
                put("role", "user")
            }
            tools(generation)?.let { put("tools", it) }
            // Do not include the selected step's reply in its own input.
            textInputs(messages.dropLast(1), stepIndex)?.let { (contents, indices) ->
                put("contents", contents)
                put("contentSteps", indices)
            }
        }
    }

    private fun tools(generation: AgyProto): JsonArray? {
        val declarations = generation.messages(8)
        if (declarations.isEmpty()) return null
        val tools = declarations.map { tool ->
            if (tool.fields() != toolFields) return null
            val name = tool.text(1) ?: return null
            val description = tool.text(2) ?: return null
            val schema = tool.text(3) ?: return null
            val parameters = try {
                Json.parseToJsonElement(schema) as? JsonObject ?: return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            buildJsonObject {
                put("description", description)
                put("name", name)
                put("parametersJsonSchema", parameters)
            }
        }
        return buildJsonArray {
            addJsonObject { put("functionDeclarations", JsonArray(tools)) }
        }
    }

    private fun textInputs(messages: List<AgyProto>, stepIndex: Int): Pair<JsonArray, JsonArray>? {
        if (messages.isEmpty()) return null
        var previous = -1L
        val indices = mutableListOf<JsonPrimitive>()
        val contents = messages.map { message ->
            // Media entries contain references, not bytes. Preserve the step-based reconstruction
            // for those entries, tools, signatures and unfamiliar part formats.
            if (!textFields.containsAll(message.fields())) return null
            val index = message.number(18) ?: 0L
            if (index <= previous || index >= stepIndex) return null
            val role = when (message.number(2)) {
                1L -> "user"
                2L -> "model"
                else -> return null
            }
            val text = message.text(3) ?: return null
            indices += JsonPrimitive(index)
            previous = index
            buildJsonObject {
                putJsonArray("parts") { addJsonObject { put("text", text) } }
                put("role", role)
            }
        }
        return JsonArray(contents) to JsonArray(indices)
    }
}

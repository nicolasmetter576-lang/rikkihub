package me.rerere.ai.registry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelPricing
import kotlinx.serialization.json.doubleOrNull
import java.io.InputStream

class ModelInfo(
    val inputModalities: Set<Modality>,
    val outputModalities: Set<Modality>,
    val abilities: Set<ModelAbility>,
    val contextLength: Int?,
    /** models.dev 上的参考价（美元 / 百万 token），只在用户点「填入参考价」时用 */
    val referencePrice: ModelPricing? = null,
)

/**
 * What https://models.dev knows about each model: image input/output, tool calls, reasoning and the
 * context window. The bundled snapshot and downloaded updates share the same compact format,
 * with one entry per model id after merging providers.
 *
 * It only fills in what the hand-written rules in [ModelRegistry] do not cover; text is always assumed.
 */
class ModelsDevCatalog private constructor(
    private val entries: Map<String, ModelInfo>,
) {
    val size: Int get() = entries.size

    fun find(modelId: String): ModelInfo? {
        val id = modelId.trim().lowercase()
        if (id.isEmpty()) return null
        val name = id.substringAfterLast('/')
        // OpenRouter and friends use `:free`, `:thinking` and similar to tell channels of one model apart
        return entries[id]
            ?: entries[id.substringBefore(':')]
            ?: entries[name]
            ?: entries[name.substringBefore(':')]
    }

    companion object {
        const val FORMAT_VERSION = 1

        private const val IMAGE_INPUT = 1
        private const val IMAGE_OUTPUT = 2
        private const val TOOL_CALL = 4
        private const val REASONING = 8

        private val textOnly = setOf(Modality.TEXT)
        private val textAndImage = buildSet {
            add(Modality.TEXT)
            add(Modality.IMAGE)
        }
        private val noAbilities = emptySet<ModelAbility>()
        private val toolOnly = setOf(ModelAbility.TOOL)
        private val reasoningOnly = setOf(ModelAbility.REASONING)
        private val toolAndReasoning = buildSet {
            add(ModelAbility.TOOL)
            add(ModelAbility.REASONING)
        }

        fun decode(input: InputStream): ModelsDevCatalog = decode(input.bufferedReader(Charsets.UTF_8).readText())

        fun decode(text: String): ModelsDevCatalog {
            val root = Json.parseToJsonElement(text).jsonObject
            val version = root["version"]?.jsonPrimitive?.int
            require(version == FORMAT_VERSION) { "Unsupported models.dev snapshot version: $version" }
            val entries = (root["entries"] as? JsonObject).orEmpty()
            val parsed = HashMap<String, ModelInfo>(entries.size * 2)
            for ((id, value) in entries) {
                val info = (value as? JsonArray)?.let(::decodeEntry) ?: continue
                parsed[id] = info
            }
            return ModelsDevCatalog(parsed)
        }

        private fun JsonPrimitive.entryInt(): Int {
            // Avoid a JSON lexer per field for plain decimals that cannot overflow Int.
            val digits = content
            if (!isString && digits.length in 1..9 && (digits.length == 1 || digits[0] != '0') &&
                digits.all { it in '0'..'9' }
            ) {
                return digits.toInt()
            }
            return int
        }

        private fun decodeEntry(entry: JsonArray): ModelInfo? {
            if (entry.size < 2) return null
            val flags = runCatching { entry[0].jsonPrimitive.entryInt() }.getOrNull() ?: return null
            val context = runCatching { entry[1].jsonPrimitive.entryInt() }.getOrNull() ?: 0
            return ModelInfo(
                inputModalities = if (flags and IMAGE_INPUT != 0) textAndImage else textOnly,
                outputModalities = if (flags and IMAGE_OUTPUT != 0) textAndImage else textOnly,
                abilities = when (flags and (TOOL_CALL or REASONING)) {
                    TOOL_CALL -> toolOnly
                    REASONING -> reasoningOnly
                    TOOL_CALL or REASONING -> toolAndReasoning
                    else -> noAbilities
                },
                contextLength = context.takeIf { it > 0 },
                referencePrice = decodePrice(entry),
            )
        }

        private fun decodePrice(entry: JsonArray): ModelPricing? {
            if (entry.size < 4) return null
            fun at(index: Int): Double? = (entry.getOrNull(index) as? JsonPrimitive)
                ?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() && it in 0.0..1_000_000.0 }
            val input = at(2) ?: return null
            val output = at(3) ?: return null
            return ModelPricing(input = input, output = output, cachedInput = at(4))
        }
    }
}

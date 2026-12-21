package me.rerere.rikkihub.data.character

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.encodeToStream
import java.io.OutputStream
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.rerere.rikkihub.data.ai.SENSITIVE_HEADER_NAMES
import me.rerere.rikkihub.data.ai.SENSITIVE_QUERY_PARAMS
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.utils.JsonInstant
import java.security.MessageDigest
import kotlin.uuid.Uuid
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.regexScripts
import me.rerere.tavern.prompt.PromptMarkers
import me.rerere.tavern.prompt.PromptOrderEntry
import me.rerere.tavern.prompt.PromptOrderList
import me.rerere.tavern.prompt.PromptPreset
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

class PresetFormatException(message: String) : Exception(message)

/** 导入报告：导入了什么、什么没导入。 */
data class PresetImportReport(
    val promptCount: Int,
    /** 源预设中已关闭的正则脚本数。 */
    val regexScriptsDisabled: Int,
    /** 导入成助手类型化字段的采样参数键。 */
    val samplingImported: List<String>,
    /** 未导入的敏感连接字段。 */
    val connectionKeysSkipped: List<String>,
)

class PresetImport(val assistant: Assistant, val report: PresetImportReport)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
private fun Assistant.importStamp(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    JsonInstant.encodeToStream(Assistant.serializer(), copy(presetImportReceipt = null), object : OutputStream() {
        override fun write(value: Int) = digest.update(value.toByte())
        override fun write(bytes: ByteArray, offset: Int, length: Int) = digest.update(bytes, offset, length)
    })
    return digest.digest().toHexString()
}

internal suspend fun SettingsStore.savePresetImport(imported: Assistant, operation: Uuid): Assistant {
    val fresh = imported.copy(id = operation, presetImportReceipt = null)
    val tagged = fresh.copy(presetImportReceipt = fresh.importStamp())
    mutate(operationId = "preset-import:$operation", requestFingerprint = "preset-import") { current ->
        check(operation !in current.deletedAssistantIds) { "This import was undone" }
        val prior = current.assistants.firstOrNull { it.id == operation }
        if (prior == null) current.copy(assistants = current.assistants + tagged)
        else {
            check(prior.presetImportReceipt != null) { "Assistant identifier already in use" }
            current
        }
    }
    return checkNotNull(settingsFlow.value.assistants.firstOrNull { it.id == operation }) { "This import was undone" }
}

internal suspend fun SettingsStore.undoPresetImport(operation: Uuid, repository: ConversationRepository): Boolean {
    return repository.ifUnusedAssistant(operation) {
        var undone = false
        update { current ->
            val assistant = current.assistants.firstOrNull { it.id == operation }
            if (assistant == null) {
                undone = operation in current.deletedAssistantIds
                return@update current
            }
            if (assistant.presetImportReceipt != assistant.importStamp() || current.assistantId == operation) return@update current
            undone = true
            current.copy(assistants = current.assistants - assistant)
        }
        undone
    }
}

/**
 * 酒馆（OpenAI / Chat Completion）预设与助手的互转。预设 JSON 本身就是助手的提示词（`promptPreset`），
 * 采样参数提到助手字段，保留正则开关。非敏感连接参数只随预设往返，不改变当前提供商。
 */
object PresetPorting {
    private const val MODEL_MAX_OUTPUT_TOKENS = 32_768

    // Only connection fields have transport semantics. Names in the user's preset
    // and extension objects (including a dictionary's "key") are ordinary data.
    private val connectionKeys = setOf("api_key", "apikey", "proxy_password", "password", "access_token", "token", "secret")
    private val privateNames = connectionKeys + SENSITIVE_HEADER_NAMES

    private fun publicConnectionValue(key: String, value: JsonElement): JsonElement? {
        val field = key.lowercase()
        if (field in connectionKeys) return null
        if (field == "custom_include_headers" || field == "custom_include_body") {
            return publicInclude(value)
        }
        if (field != "reverse_proxy" && field != "api_url_scale" && !field.endsWith("_url")) return value
        val address = (value as? JsonPrimitive)?.contentOrNull ?: return value
        val url = address.toHttpUrlOrNull()
        val privateUrl = if (url != null) {
            url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.queryParameterNames.any { it.lowercase() in SENSITIVE_QUERY_PARAMS }
        } else {
            val query = address.substringAfter('?', "").substringBefore('#')
            '@' in address.substringAfter("://", "").substringBefore('/') ||
                query.split('&').any { it.substringBefore('=').lowercase() in SENSITIVE_QUERY_PARAMS }
        }
        return value.takeUnless { privateUrl }
    }

    private val schemaMaps = setOf("properties", "patternProperties", "\$defs", "definitions")
    private val schemaKeys = setOf("type", "required", "additionalProperties", "\$schema")
    private fun schemaNames(key: Any?, parent: Map<*, *>): Boolean =
        key in schemaMaps &&
            (parent.keys.any { it in schemaKeys } ||
                (parent[key] as? Map<*, *>)?.values?.all { it is Map<*, *> || it is Boolean ||
                    it is JsonPrimitive && it.booleanOrNull != null } == true)

    private fun publicParameters(value: JsonElement, fieldNames: Boolean = false): JsonElement? = when (value) {
        is JsonObject -> {
            val name = (value["name"] as? JsonPrimitive)?.contentOrNull
            if (name?.lowercase() in privateNames && "value" in value) null
            else JsonObject(buildMap {
                for ((key, child) in value) {
                    if (fieldNames || key.lowercase() !in privateNames) {
                        publicParameters(child, schemaNames(key, value))?.let { put(key, it) }
                    }
                }
            })
        }
        is JsonArray -> JsonArray(value.mapNotNull { publicParameters(it) })
        is JsonPrimitive -> value
    }

    private fun publicInclude(value: JsonElement): JsonElement? {
        if (value !is JsonPrimitive || !value.isString) return publicParameters(value)
        val text = value.content
        val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull()
        if (parsed != null) {
            val safe = publicParameters(parsed)
            return if (safe == parsed) value else safe?.let { JsonPrimitive(it.toString()) }
        }
        // SillyTavern also accepts YAML flow and block mappings in these fields.
        val yaml = Yaml(SafeConstructor(LoaderOptions()))
        val tree = runCatching { yaml.load<Any?>(text) }.getOrElse { return null }
        val visited = java.util.IdentityHashMap<Any, Any>()
        val fieldMaps = java.util.IdentityHashMap<Any, Any>()
        var changed = false
        fun project(node: Any?, fieldNames: Boolean = false): Any? {
            if (node !is Map<*, *> && node !is List<*>) return node
            val seen = if (fieldNames) fieldMaps else visited
            seen[node]?.let { return it }
            if (node is List<*>) {
                val projected = mutableListOf<Any?>()
                seen[node] = projected
                node.mapTo(projected) { project(it) }
                return projected
            }
            val values = node as Map<*, *>
            val projected = linkedMapOf<Any?, Any?>()
            seen[node] = projected
            val sensitivePair = (values["name"] as? String)?.lowercase() in privateNames
            for ((key, item) in values) {
                if (!fieldNames && ((key as? String)?.lowercase() in privateNames || sensitivePair && key == "value")) {
                    changed = true
                } else projected[key] = project(item, schemaNames(key, values))
            }
            return projected
        }
        val safe = project(tree)
        return if (changed) JsonPrimitive(yaml.dump(safe)) else value
    }

    fun isPreset(json: JsonObject): Boolean = json["prompts"] is JsonArray && json["prompt_order"] is JsonArray

    fun import(json: JsonObject, fileName: String): PresetImport {
        if (!isPreset(json)) throw PresetFormatException("This file is not a SillyTavern chat completion preset (it needs prompts and prompt_order)")
        val local = linkedMapOf<String, JsonElement>()
        val kept = JsonObject(buildMap {
            for ((key, value) in json) {
                val projected = publicConnectionValue(key, value)
                if (projected != value) local[key] = value
                if (projected != null) put(key, projected)
            }
        })
        val decoded = PromptPreset.fromJson(kept)
        if (decoded.prompts.isEmpty()) throw PresetFormatException("The preset has no prompts")

        val preset = AssistantPresets.withCardMarkers(AssistantPresets.withContextMarker(ensureGlobalOrder(decoded)))

        fun number(key: String): Double? = (json[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
        val imported = ArrayList<String>()
        fun f(key: String, active: (Double) -> Boolean): Float? = number(key)?.takeIf(active)?.also { imported += key }?.toFloat()
        val temperature = f("temperature") { true }
        val topP = f("top_p") { true }
        val topK = number("top_k")?.takeIf { it >= 1 }?.also { imported += "top_k" }?.toInt()
        val frequency = f("frequency_penalty") { it != 0.0 }
        val presence = f("presence_penalty") { it != 0.0 }
        val repetition = f("repetition_penalty") { it != 1.0 && it > 0 }
        val minP = f("min_p") { it > 0.0 }
        val topA = f("top_a") { it > 0.0 }
        val seed = number("seed")?.takeIf { it >= 0 }?.also { imported += "seed" }?.toLong()
        // 填满的输出上限（≥32768）在酒馆里是「用模型的最大输出」的写法，照搬会让上限更小的模型（Claude 64k 等）报 400：
        // 留空跟随模型。预设里的原值还在（openai_max_tokens 随预设保存），导出时原样写回
        val maxTokens = number("openai_max_tokens")?.takeIf { it >= 1 && it < MODEL_MAX_OUTPUT_TOKENS }
            ?.also { imported += "openai_max_tokens" }?.toInt()
        val stream = (json["stream_openai"] as? JsonPrimitive)?.booleanOrNull?.also { imported += "stream_openai" }

        val name = ((json["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: fileName.substringBeforeLast('.').trim().ifEmpty { "Imported preset" })
        val assistant = Assistant(
            name = name,
            promptPreset = preset,
            localPresetFields = JsonObject(local),
            temperature = temperature, topP = topP, maxTokens = maxTokens,
            topK = topK, frequencyPenalty = frequency, presencePenalty = presence, repetitionPenalty = repetition,
            minP = minP, topA = topA, seed = seed,
            streamOutput = stream ?: true,
            // 酒馆预设本来就是给完整组装用的
            tavernMode = true,
            tavernScriptsEnabled = true,
        )
        return PresetImport(
            assistant,
            PresetImportReport(
                promptCount = preset.prompts.size,
                regexScriptsDisabled = preset.regexScripts.count { it.disabled },
                samplingImported = imported,
                connectionKeysSkipped = local.keys.toList(),
            ),
        )
    }

    /** 全局顺序在 `character_id` 100001 那一份：没有就拿 100000（老版本预设），再没有就拿第一份，复制成 100001。 */
    private fun ensureGlobalOrder(preset: PromptPreset): PromptPreset {
        val globalId = PromptPreset.GLOBAL_ORDER_ID.toString()
        if (preset.promptOrder.any { it.characterIdString == globalId && it.order.isNotEmpty() }) return preset
        val source = preset.promptOrder.firstOrNull { it.characterIdString == "100000" && it.order.isNotEmpty() }
            ?: preset.promptOrder.firstOrNull { it.order.isNotEmpty() }
            ?: return preset.copy(promptOrder = preset.promptOrder.filter { it.characterIdString != globalId } + PromptOrderList(
                JsonPrimitive(PromptPreset.GLOBAL_ORDER_ID), PromptPreset.defaultOrder,
            ))
        val copy = PromptOrderList(JsonPrimitive(PromptPreset.GLOBAL_ORDER_ID), source.order.map { PromptOrderEntry(it.identifier, it.enabled, it.extra, it.keyOrder) })
        return preset.copy(promptOrder = preset.promptOrder.filter { it.characterIdString != globalId } + copy)
    }

    private fun shareConnection(api: JsonObject): JsonObject {
        val url = (api["apiurl"] as? JsonPrimitive)?.contentOrNull
        val proxy = (api["proxy_preset"] as? JsonPrimitive)?.contentOrNull
        val explicit = !url.isNullOrBlank() || !proxy.isNullOrBlank()
        var output: MutableMap<String, JsonElement>? = null
        for ((name, value) in api) {
            val safe = when (name) {
                "key" -> if (explicit && value is JsonPrimitive && value.isString && value.content.isNotBlank()) null else value
                "apiurl" -> publicConnectionValue("custom_url", value)
                "custom_include_headers", "custom_include_body" -> publicInclude(value)
                else -> value
            }
            if (safe != value) {
                if (output == null) output = api.toMutableMap()
                if (safe == null) output.remove(name) else output[name] = safe
            }
        }
        return output?.let(::JsonObject) ?: api
    }

    // Project a copy only at the file boundary. A script can store a connection
    // anywhere in its data, alongside e.g. a dictionary with an ordinary "key".
    fun forSharing(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> {
            var output: MutableMap<String, JsonElement>? = null
            for ((name, child) in value) {
                var next = forSharing(child)
                if (name == "custom_api" && next is JsonObject) next = shareConnection(next)
                if (child !== next) {
                    if (output == null) output = value.toMutableMap()
                    output[name] = next
                }
            }
            output?.let(::JsonObject) ?: value
        }
        is JsonArray -> {
            var output: MutableList<JsonElement>? = null
            value.forEachIndexed { index, child ->
                val next = forSharing(child)
                if (child !== next) {
                    if (output == null) output = value.toMutableList()
                    output[index] = next
                }
            }
            output?.let(::JsonArray) ?: value
        }
        is JsonPrimitive -> value
    }

    fun export(assistant: Assistant, onConnectionRemoved: () -> Unit = {}): JsonObject {
        val view = scriptView(assistant)
        val shared = forSharing(view) as JsonObject
        if (shared !== view || assistant.localPresetFields.isNotEmpty()) onConnectionRemoved()
        return shared
    }

    fun personalCopy(assistant: Assistant) = JsonObject(scriptView(assistant) + assistant.localPresetFields)

    /** 去掉应用的上下文标记，采样参数放回预设键，保留本机脚本所需的配置。 */
    fun scriptView(assistant: Assistant): JsonObject {
        val preset = assistant.promptPreset
        val stripped = preset.copy(
            prompts = preset.prompts.filter { it.identifier != PromptMarkers.RIKKIHUB_CONTEXT },
            promptOrder = preset.promptOrder.map { list -> list.copy(order = list.order.filter { it.identifier != PromptMarkers.RIKKIHUB_CONTEXT }) },
        )
        val out = LinkedHashMap<String, JsonElement>(stripped.toJson())
        fun put(key: String, value: Number?) { if (value != null) out[key] = JsonPrimitive(value) }
        put("temperature", assistant.temperature)
        put("top_p", assistant.topP)
        put("top_k", assistant.topK)
        put("frequency_penalty", assistant.frequencyPenalty)
        put("presence_penalty", assistant.presencePenalty)
        put("repetition_penalty", assistant.repetitionPenalty)
        put("min_p", assistant.minP)
        put("top_a", assistant.topA)
        put("seed", assistant.seed)
        if (assistant.maxTokens != null) out["openai_max_tokens"] = JsonPrimitive(assistant.maxTokens)
        out["stream_openai"] = JsonPrimitive(assistant.streamOutput)
        return JsonObject(out)
    }
}

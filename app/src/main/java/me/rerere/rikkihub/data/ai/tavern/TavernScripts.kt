package me.rerere.rikkihub.data.ai.tavern

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.character.PresetPorting
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.rikkihub.data.model.withEntryEnabled
import me.rerere.rikkihub.data.model.withEntryUpdated
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.PromptPreset
import me.rerere.tavern.worldinfo.WorldInfoCodec
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.model.CharacterRecord
import java.io.OutputStream
import java.security.MessageDigest
import me.rerere.tavern.core.writeTavernJson
import kotlin.uuid.Uuid

internal const val HELPER_KEY = "tavern_helper"
internal val emptyScripts = JsonArray(emptyList())

private fun legacyTree(items: JsonArray): JsonArray = JsonArray(items.map { raw ->
    val element = raw as? JsonObject ?: return@map raw
    if ("type" in element && element["type"] !is JsonPrimitive) return@map raw
    when ((element["type"] as? JsonPrimitive)?.contentOrNull) {
        "folder" -> {
            if ("scripts" in element) return@map raw
            val children = element["value"] as? JsonArray ?: return@map raw
            JsonObject(element + mapOf("scripts" to legacyTree(children), "enabled" to (element["enabled"] ?: JsonPrimitive(true))))
        }
        "script", null -> {
            val data = (element["value"] as? JsonObject)?.takeIf { "content" !in element } ?: element
            if (data === element && "button" in element && element["type"] == JsonPrimitive("script")) return@map raw
            val button = data["button"] ?: element["button"] ?: buildJsonObject {
                put("enabled", true)
                put("buttons", data["buttons"] as? JsonArray ?: emptyScripts)
            }
            JsonObject(element + data + mapOf("type" to JsonPrimitive("script"), "button" to button))
        }
        else -> raw
    }
})

internal fun JsonObject.helperData(): JsonObject {
    return when (val helper = this[HELPER_KEY]) {
        is JsonObject -> helper
        is JsonArray -> buildJsonObject {
            for (element in helper) {
                val pair = element as? JsonArray ?: continue
                val key = (pair.firstOrNull() as? JsonPrimitive)?.contentOrNull ?: continue
                pair.getOrNull(1)?.let { put(key, it) }
            }
        }
        else -> buildJsonObject {
            (this@helperData["TavernHelper_scripts"] as? JsonArray)?.let { put("scripts", legacyTree(it)) }
            this@helperData["TavernHelper_characterScriptVariables"]?.let { put("variables", it) }
        }
    }
}

internal val PromptPreset.helperScripts: JsonArray
    get() = (extra["extensions"] as? JsonObject)?.helperData()?.get("scripts") as? JsonArray ?: emptyScripts

internal fun JsonObject.withHelperField(field: String, value: JsonElement): JsonObject {
    val current = this[HELPER_KEY]
    if (current is JsonArray) {
        val pairs = current.toMutableList()
        val index = pairs.indexOfLast { (it as? JsonArray)?.firstOrNull() == JsonPrimitive(field) }
        val pair = JsonArray(listOf(JsonPrimitive(field), value))
        if (index < 0) pairs.add(pair) else pairs[index] = pair
        return JsonObject(this + (HELPER_KEY to JsonArray(pairs)))
    }
    return JsonObject(this + (HELPER_KEY to JsonObject(helperData() + (field to value))))
}

internal fun JsonObject.withHelperScripts(scripts: JsonArray) = withHelperField("scripts", scripts)

internal fun PromptPreset.withHelperScripts(scripts: JsonArray): PromptPreset {
    val extensions = (extra["extensions"] as? JsonObject) ?: JsonObject(emptyMap())
    return copy(extra = JsonObject(extra + ("extensions" to extensions.withHelperScripts(scripts))))
}

internal data class ScriptItem(
    val path: List<Int>,
    val raw: JsonObject,
    val enabled: Boolean,
    val identity: String,
    val location: String,
    val folderPath: String,
) {
    val version by lazy { scriptFingerprint(raw.getValue("content").jsonPrimitive.content) }
    val name get() = (raw["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val folder get() = raw["type"] == JsonPrimitive("folder") && raw["scripts"] is JsonArray
    val runnable get() = enabled && raw["type"] == JsonPrimitive("script") && (raw["content"] as? JsonPrimitive)?.isString == true
    val id get() = (raw["id"] as? JsonPrimitive)?.contentOrNull
    val definedButtons get() = (raw["button"] as? JsonObject)?.get("buttons") as? JsonArray
    val visibleButtons: List<String> get() {
        val button = raw["button"] as? JsonObject ?: return emptyList()
        if (button["enabled"] == JsonPrimitive(false)) return emptyList()
        return definedButtons?.mapNotNull {
            val item = it as? JsonObject ?: return@mapNotNull null
            if (item["visible"] == JsonPrimitive(false)) null else (item["name"] as? JsonPrimitive)?.contentOrNull
        }.orEmpty()
    }
}

internal fun JsonArray.scriptItems(): List<ScriptItem> = buildList {
    fun walk(items: JsonArray, ancestors: List<Int>, parent: String, enabled: Boolean, folders: List<String>) {
        val groups = items.filterIsInstance<JsonObject>().groupBy { it["id"] }
        val occurrences = mutableMapOf<String, Int>()
        items.forEachIndexed { i, value ->
            val row = value as? JsonObject ?: return@forEachIndexed
            val peers = groups.getValue(row["id"])
            val sameName = peers.filter { it["name"] == row["name"] }
            val identity = when {
                peers.size == 1 && row["id"] != null -> row.getValue("id")
                sameName.size == 1 -> JsonArray(listOfNotNull(row["id"], row["name"]))
                else -> JsonObject(row - "enabled" - "scripts" - "data")
            }
            val digest = scriptFingerprint("$parent/$identity")
            val occurrence = occurrences.getOrDefault(digest, 0)
            occurrences[digest] = occurrence + 1
            val key = if (occurrence == 0) digest else "$digest-$occurrence"
            val known = row["type"] == JsonPrimitive("script") || row["type"] == JsonPrimitive("folder")
            val path = ancestors + i
            val location = (folders + path.joinToString(".") { (it + 1).toString() }).joinToString(" / ")
            val item = ScriptItem(path, row, known && enabled && row["enabled"] == JsonPrimitive(true), key, location, parent)
            add(item)
            if (item.folder) walk(row.getValue("scripts").jsonArray, item.path, key, item.enabled, folders + item.name)
        }
    }
    walk(this@scriptItems, emptyList(), "", true, emptyList())
}

internal fun scriptFingerprint(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString()

internal fun scriptFingerprint(value: JsonElement): String {
    val digest = MessageDigest.getInstance("SHA-256")
    value.writeTavernJson(object : OutputStream() {
        override fun write(value: Int) = digest.update(value.toByte())
        override fun write(bytes: ByteArray, offset: Int, length: Int) = digest.update(bytes, offset, length)
    })
    return digest.digest().toHexString()
}

internal fun JsonArray.selectedScripts(keys: Set<String>): JsonElement {
    require(keys.isNotEmpty()) { "Select a script or folder" }
    val rows = scriptItems().filter { it.identity in keys }
    check(rows.size == keys.size) { "The script selection changed" }
    val roots = rows.filter { row ->
        rows.none { it.folder && row.path.size > it.path.size && row.path.take(it.path.size) == it.path }
    }
    return if (roots.size == 1) roots.single().raw else JsonArray(roots.map { it.raw })
}

internal fun JsonArray.duplicateScripts(keys: Set<String>): JsonArray {
    val selection = selectedScripts(keys)
    val roots = if (selection is JsonArray) selection else listOf(selection)
    fun duplicate(item: JsonElement, root: Boolean): JsonElement {
        val row = item as? JsonObject ?: return item
        if (row["type"] !in setOf(JsonPrimitive("folder"), JsonPrimitive("script"))) return item
        val copy = row.toMutableMap()
        copy["id"] = JsonPrimitive(Uuid.random().toString())
        if (root) copy["enabled"] = JsonPrimitive(false)
        if (row["type"] == JsonPrimitive("folder")) (row["scripts"] as? JsonArray)?.let { children ->
            copy["scripts"] = JsonArray(children.map { duplicate(it, false) })
        }
        return JsonObject(copy)
    }
    return JsonArray(this + roots.map { duplicate(it, true) })
}

internal val CharacterRecord.helperScripts: JsonArray
    get() = card.extensions.helperData()["scripts"] as? JsonArray ?: emptyScripts

internal class ScriptSource(val assistantId: Uuid?, val name: String) {
    private val target = when (name) {
        "global", "preset" -> null
        else -> {
            require(name.startsWith("character:") || name.startsWith("worldbook:"))
            Uuid.parse(name.substringAfter(':'))
        }
    }

    suspend fun read(settings: Settings, characters: CharacterRepository?): JsonArray = when (name) {
        "preset" -> settings.assistants.first { it.id == assistantId }.promptPreset.helperScripts
        "global" -> settings.tavern.globalScripts
        else -> if (name.startsWith("character:")) {
            checkNotNull(characters?.get(checkNotNull(target))).helperScripts
        } else settings.lorebooks.first { it.id == target }.bindingScripts()
    }

    suspend fun setEnabled(store: SettingsStore, enabled: Boolean) {
        store.update { settings ->
            if (name == "preset") settings.copy(assistants = settings.assistants.map {
                if (it.id != assistantId) it else it.copy(tavernScriptsEnabled = enabled)
            }) else {
                val sources = settings.tavern.scriptSources
                settings.copy(tavern = settings.tavern.copy(scriptSources = if (enabled) sources + name else sources - name))
            }
        }
    }

    suspend fun edit(
        store: SettingsStore,
        characters: CharacterRepository?,
        operation: Uuid = Uuid.random(),
        fingerprint: String = "",
        change: (JsonArray) -> JsonArray,
    ) {
        if (name.startsWith("character:")) {
            checkNotNull(characters).update(checkNotNull(target)) { record ->
                val token = operation.toString()
                if (fingerprint.isNotEmpty() && token in record.local.scriptReceipts) return@update record
                val ext = record.card.extensions.withHelperScripts(change(record.helperScripts))
                val receipts = if (fingerprint.isEmpty()) record.local.scriptReceipts
                    else (record.local.scriptReceipts + token).takeLast(256)
                record.copy(card = record.card.withData("extensions", ext), local = record.local.copy(scriptReceipts = receipts))
            }
            return
        }
        store.mutate(operationId = "script:$assistantId:$name:$operation", requestFingerprint = fingerprint) { s ->
            check(name == "global" || s.assistants.any { it.id == assistantId }) { "Assistant no longer available" }
            when (name) {
                "global" -> s.copy(tavern = s.tavern.copy(globalScripts = change(s.tavern.globalScripts)))
                "preset" -> s.copy(assistants = s.assistants.map { a ->
                    if (a.id != assistantId) a else {
                        val items = a.promptPreset.helperScripts
                        a.copy(promptPreset = a.promptPreset.withHelperScripts(change(items)),
                            tavernScriptsEnabled = a.tavernScriptsEnabled || items.isEmpty())
                    }
                })
                else -> {
                    val book = s.lorebooks.first { it.id == target }
                    val before = book.bindingScripts()
                    val edited = book.withBindingScripts(before, change(before))
                    s.copy(lorebooks = s.lorebooks.map { if (it.id == target) edited else it })
                }
            }
        }
    }
}

internal fun JsonArray.changeScript(item: ScriptItem, field: String, value: JsonElement): JsonArray {
    fun change(nodes: JsonArray, offset: Int): JsonArray {
        val index = item.path[offset]
        val row = nodes[index].jsonObject
        val next = if (offset == item.path.lastIndex) {
            check(row["id"] == item.raw["id"] && (row[field] == item.raw[field] || row[field] == value)) {
                "Script changed: " + item.name
            }
            JsonObject(row + (field to value))
        } else JsonObject(row + ("scripts" to change(row.getValue("scripts").jsonArray, offset + 1)))
        return JsonArray(nodes.toMutableList().apply { set(index, next) })
    }
    return change(this, 0)
}

internal class PresetFieldConflict(val index: Int, val actual: JsonElement) :
    IllegalStateException("Preset changed while editing")

internal fun Assistant.applyPresetChanges(
    changes: JsonArray,
    currentOnly: Boolean = false,
    onMissing: ((JsonObject) -> Unit)? = null,
    originals: MutableMap<Int, JsonElement?>? = null,
    restore: Map<Int, JsonElement?> = emptyMap(),
): Assistant {
    var result = this
    var preset = promptPreset
    val targetIndices = mutableMapOf<JsonObject, Int>()
    fun target(row: JsonObject) = JsonObject(row - "field" - "was" - "value")
    for ((patchIndex, element) in changes.withIndex()) {
        val change = element.jsonObject
        val value = change.getValue("value")
        val was = change["was"] ?: JsonNull
        val setting = change["setting"]?.jsonPrimitive?.content
        fun verify(actual: JsonElement?) {
            val stored = actual ?: JsonNull
            fun equivalent(candidate: JsonElement): Boolean {
                if (stored == candidate) return true
                if (setting != "temperature" && setting != "top_p") return false
                if (stored !is JsonPrimitive || candidate !is JsonPrimitive || stored.isString || candidate.isString) return false
                val number = stored.content.toBigDecimalOrNull() ?: return false
                return candidate.content.toBigDecimalOrNull()?.compareTo(number) == 0
            }
            if (!currentOnly && !equivalent(was) && !equivalent(value)) throw PresetFieldConflict(patchIndex, stored)
        }
        if (setting != null) {
            when (setting) {
                "temperature" -> {
                    verify(result.temperature?.let(::JsonPrimitive))
                    result = result.copy(temperature = value.jsonPrimitive.doubleOrNull?.toFloat())
                }
                "top_p" -> {
                    verify(result.topP?.let(::JsonPrimitive))
                    result = result.copy(topP = value.jsonPrimitive.doubleOrNull?.toFloat())
                }
                "should_stream" -> {
                    verify(JsonPrimitive(result.streamOutput))
                    result = result.copy(streamOutput = value.jsonPrimitive.boolean)
                }
                "max_context" -> {
                    verify(JsonPrimitive(preset.options.contextSize))
                    preset = preset.copy(options = preset.options.copy(contextSize = value.jsonPrimitive.int))
                }
                "max_completion_tokens" -> {
                    verify(JsonPrimitive(preset.options.responseTokens))
                    val count = value.jsonPrimitive.int
                    preset = preset.copy(options = preset.options.copy(responseTokens = count))
                    result = result.copy(maxTokens = count)
                }
                else -> error("Unsupported setting: $setting")
            }
            continue
        }
        val field = change.getValue("field").jsonPrimitive.content
        val regex = change["regex"]?.jsonPrimitive?.intOrNull
        if (regex != null) {
            val extensions = preset.extra["extensions"] as? JsonObject ?: JsonObject(emptyMap())
            val rows = (extensions["regex_scripts"] as? JsonArray).orEmpty().toMutableList()
            val key = when (field) {
                "enabled" -> "disabled"
                "script_name" -> "scriptName"
                "find_regex" -> "findRegex"
                "replace_string" -> "replaceString"
                "trim_strings" -> "trimStrings"
                "min_depth" -> "minDepth"
                "max_depth" -> "maxDepth"
                else -> error("Unsupported regex field: $field")
            }
            val identity = target(change)
            // Resolve a batch once, before any of its own edits change the match.
            val index = targetIndices.getOrPut(identity) {
                val candidates = rows.indices.filter { i ->
                    val row = rows[i] as? JsonObject ?: return@filter false
                    row["id"] == change["id"]
                }
                if (candidates.size == 1 && change["duplicate"] != JsonPrimitive(true)) {
                    return@getOrPut candidates.single()
                }
                val anchor = change["anchor"] as? JsonObject
                if (anchor.isNullOrEmpty()) return@getOrPut -1
                val fields = changes.map { it.jsonObject }.filter { target(it) == identity }
                fun matching(side: String): List<Int> {
                    val expected = anchor.toMutableMap()
                    for (edit in fields) {
                        val name = when (edit["field"]?.jsonPrimitive?.content) {
                            "script_name" -> "scriptName"
                            "find_regex" -> "findRegex"
                            "replace_string" -> "replaceString"
                            else -> continue
                        }
                        edit[side]?.let { expected[name] = it }
                    }
                    return candidates.filter { i -> expected.all { (name, value) -> rows[i].jsonObject[name] == value } }
                }
                matching("was").ifEmpty { matching("value") }.singleOrNull() ?: -1
            }
            if (index < 0) {
                if (!currentOnly && onMissing == null) error("Regex changed while editing")
                onMissing?.invoke(change)
                continue
            }
            val row = rows[index].jsonObject
            originals?.put(patchIndex, row[key])
            verify(when (key) {
                "disabled" -> JsonPrimitive(row[key] != JsonPrimitive(true))
                "trimStrings" -> row[key]?.takeUnless { it == JsonNull } ?: JsonArray(emptyList())
                else -> row[key]
            })
            val replacement = when {
                patchIndex in restore -> restore[patchIndex]
                key == "disabled" -> JsonPrimitive(!value.jsonPrimitive.boolean)
                else -> value
            }
            rows[index] = if (replacement == null) JsonObject(row - key) else JsonObject(row + (key to replacement))
            val next = JsonObject(extensions + ("regex_scripts" to JsonArray(rows)))
            preset = preset.copy(extra = JsonObject(preset.extra + ("extensions" to next)))
            continue
        }
        val id = change.getValue("id").jsonPrimitive.content
        if (field == "enabled") {
            verify(preset.layout().entries.find { it.identifier == id }?.let { JsonPrimitive(it.enabled) })
            preset = preset.withEntryEnabled(id, value.jsonPrimitive.boolean)
        } else {
            preset = preset.withEntryUpdated(id) { row ->
                when (field) {
                    "content" -> {
                        verify(row.content?.let(::JsonPrimitive))
                        row.copy(content = value.jsonPrimitive.contentOrNull)
                    }
                    "name" -> {
                        originals?.put(patchIndex, row.name?.let(::JsonPrimitive))
                        verify(JsonPrimitive(row.name.orEmpty()))
                        row.copy(name = if (patchIndex in restore) restore[patchIndex]?.jsonPrimitive?.contentOrNull else value.jsonPrimitive.content)
                    }
                    "role" -> {
                        originals?.put(patchIndex, row.role?.wire?.let(::JsonPrimitive))
                        verify(JsonPrimitive(row.role?.wire ?: "system"))
                        row.copy(role = if (patchIndex in restore && restore[patchIndex] == null) null else PromptRole.fromWire(value.jsonPrimitive.content))
                    }
                    "position" -> {
                        verify(buildJsonObject {
                            if (row.injectionPosition == 1) {
                                put("type", "in_chat")
                                put("depth", row.injectionDepth ?: 4)
                                put("order", row.injectionOrder ?: 100)
                            } else put("type", "relative")
                        })
                        val position = value.jsonObject
                        row.copy(injectionPosition = if (position["type"] == JsonPrimitive("in_chat")) 1 else 0,
                            injectionDepth = position["depth"]?.jsonPrimitive?.intOrNull ?: row.injectionDepth,
                            injectionOrder = position["order"]?.jsonPrimitive?.intOrNull ?: row.injectionOrder)
                    }
                    else -> error("Unsupported prompt field: $field")
                }
            }
        }
    }
    return result.copy(promptPreset = preset)
}

internal fun Conversation.linkedTavernSources(assistant: Assistant, settings: Settings, character: ActiveCharacter?) =
    buildList {
        characterId?.let { add("character:$it") }
        for (book in settings.lorebooks) {
            if (book.enabled && (book.id in assistant.lorebookIds || book.id in lorebookIds ||
                    character?.books?.any { it.id == book.id } == true)) add("worldbook:${book.id}")
        }
    }

internal class TavernScriptInput(
    val assistant: Assistant,
    val settings: Settings,
    val character: ActiveCharacter?,
    val conversation: Conversation,
) {
    val user = RikkihubMacros.userName(settings)
    val char = RikkihubMacros.charName(assistant, character)
    val books = (settings.lorebooks.filter { it.enabled &&
        (it.id in assistant.lorebookIds || it.id in conversation.lorebookIds) } + character?.books.orEmpty()).distinctBy { it.id }
    private val card = character?.record?.card
    val trees = buildJsonObject {
        if (!assistant.tavernMode) return@buildJsonObject
        if (settings.tavern.globalScripts.isNotEmpty()) put("global",settings.tavern.globalScripts)
        if (assistant.tavernScriptsEnabled && assistant.promptPreset.helperScripts.isNotEmpty()) {
            put("preset",assistant.promptPreset.helperScripts)
        }
        if (character != null && "character:${character.id}" in settings.tavern.scriptSources) {
            (card?.extensions?.helperData()?.get("scripts") as? JsonArray)?.let { put("character",it) }
        }
        for (book in books) {
            val key = "worldbook:${book.id}"
            if (key !in settings.tavern.scriptSources) continue
            val scripts = book.bindingScripts()
            if (scripts.isNotEmpty()) put(key,scripts)
        }
    }

    private val scriptRows by lazy { trees.mapValues { it.value.jsonArray.scriptItems() } }

    val activeScripts by lazy {
        buildMap<String, Pair<String, ScriptItem>> {
            for ((source, rows) in scriptRows) {
                var index = 0
                for (item in rows) {
                    if (!item.runnable) continue
                    val id = item.id?.ifEmpty { null } ?: "$source-$index"
                    var key = "$source/$id"
                    while (containsKey(key)) key += "/"
                    put(key, source to item)
                    index++
                }
            }
        }
    }

    // A shortcut can refer to a position in the active list. Persistent state
    // must still belong to the same entry when a sibling is moved or disabled.
    val scriptKeys by lazy {
        val used = mutableSetOf<String>()
        activeScripts.mapValues { (_, binding) ->
            val (source, item) = binding
            val owner = JsonArray(listOf(JsonPrimitive(item.folderPath), JsonPrimitive(item.id),
                JsonPrimitive(item.name), JsonPrimitive(item.version)))
            var slot = "@$source/" + scriptFingerprint(owner)
            while (!used.add(slot)) slot += "/"
            slot
        }
    }

    fun variables() = buildJsonObject {
        put("variables", conversation.tavernMetadata["variables"] ?: JsonObject(emptyMap()))
        val state = (conversation.tavernMetadata[HELPER_KEY] as? JsonObject).orEmpty().toMutableMap()
        val extensions = assistant.promptPreset.extra["extensions"] as? JsonObject
        val shared = settings.tavern.scriptState
        state["global"] = settings.tavern.globalVariables
        state["preset"] = extensions?.helperData()?.get("variables") as? JsonObject ?: JsonObject(emptyMap())
        state["character"] = card?.extensions?.helperData()?.get("variables") as? JsonObject ?: JsonObject(emptyMap())
        state["storage"] = shared["storage:${assistant.id}"] ?: state["storage"] ?: JsonObject(emptyMap())
        state["extensions"] = shared["extensions"] ?: state["extensions"] ?: JsonObject(emptyMap())
        val prior = state["scripts"] as? JsonObject
        state["scripts"] = buildJsonObject {
            for ((key, binding) in activeScripts) {
                val slot = scriptKeys.getValue(key)
                put(slot, binding.second.raw["data"] as? JsonObject ?: prior?.get(slot) ?: prior?.get(key) ?: JsonObject(emptyMap()))
            }
        }
        put("state", JsonObject(state))
    }

    fun chat(messages: List<UIMessage>): JsonArray {
        val byId = conversation.messageNodes.associateBy { it.currentMessage.id }
        return JsonArray(messages.mapNotNull { message ->
            if (message.isSynthetic || message.role == MessageRole.SYSTEM &&
                message.id.toString() !in conversation.tavernMetadata.messageAttributes) return@mapNotNull null
            val node = byId[message.id]
            row(message, node?.messages ?: listOf(message), node?.selectIndex ?: 0, node?.id ?: message.id)
        })
    }

    fun row(message: UIMessage, choices: List<UIMessage> = listOf(message), index: Int = 0, nodeId: Uuid = message.id) = buildJsonObject {
        put("id",nodeId.toString())
        put("ids",JsonArray(choices.map { JsonPrimitive(it.id.toString()) }))
        put("is_user",message.role == MessageRole.USER)
        val attributes = conversation.tavernMetadata.messageAttributes[message.id.toString()] as? JsonObject
        put("is_system", attributes?.get("hidden") == JsonPrimitive(true))
        put("narrator", message.role == MessageRole.SYSTEM)
        attributes?.get("editedFrom")?.let { put("edited_from", it) }
        put("name", attributes?.get("name")?.jsonPrimitive?.contentOrNull ?: if (message.role == MessageRole.USER) user else char)
        put("mes",message.textForScript())
        put("swipe_id",index)
        put("swipes",JsonArray(choices.map { JsonPrimitive(it.textForScript()) }))
    }

    fun scriptSnapshot() = buildJsonObject {
        put("trees", trees)
        put("scriptCharacter", character?.id?.toString()?.let(::JsonPrimitive) ?: JsonNull)
        put("scriptKeys", JsonObject(scriptKeys.mapValues { JsonPrimitive(it.value) }))
        put("identities", JsonObject(activeScripts.mapValues { JsonPrimitive(it.value.second.identity) }))
        put("buttonLocations", JsonObject(activeScripts.mapValues { JsonPrimitive(it.value.second.location) }))
        put("versions", JsonObject(activeScripts.mapValues {
            JsonPrimitive(it.value.second.version)
        }))
    }

    fun snapshot() = buildJsonObject {
        put("name",assistant.name)
        put("id",conversation.id.toString())
        put("user",user)
        put("char",char)
        card?.let { put("character",it.toJson()) }
        for ((key, value) in scriptSnapshot()) put(key, value)
        put("preset",PresetPorting.scriptView(assistant))
        put("chat",chat(conversation.currentMessages))
        put("books",JsonArray(books.map(::bookJson)))
        put("characterBooks",JsonArray(character?.books.orEmpty().map { JsonPrimitive(it.name) }))
        for ((key, value) in variables()) put(key, value)
    }

    private fun bookJson(book: Lorebook) = buildJsonObject {
        put("id",book.id.toString())
        put("name",book.name)
        put("entries",JsonArray(book.entries.filter { it.scriptBinding == null }.map { WorldInfoCodec.encodeEntry(it) }))
    }
}

internal fun UIMessage.textForScript() = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

// The browser only edits a projection: preserve untouched values from the latest
// native JSON, including numbers that lost precision on their way into JavaScript.
internal fun mergeScriptEdit(before: JsonElement?, next: JsonElement?, latest: JsonElement?): JsonElement? =
    mergeFields(before, next, latest, ::mergeScriptRows)

internal fun mergeVariableEdit(before: JsonElement?, next: JsonElement?, latest: JsonElement?): JsonElement? =
    mergeFields(before, next, latest, ::mergeOrderedValues)

private fun mergeFields(
    before: JsonElement?, next: JsonElement?, latest: JsonElement?,
    mergeArray: (JsonArray, JsonArray, JsonArray) -> JsonArray,
): JsonElement? {
    if (before == next || next == latest) return latest
    if (latest == before) return next
    if (before is JsonObject && next is JsonObject && latest is JsonObject) {
        val merged = latest.toMutableMap()
        for (key in before.keys + next.keys) {
            if (before[key] == next[key]) continue
            val changed = if (key == "scripts" && before["type"] == JsonPrimitive("folder")) {
                mergeFields(before[key], next[key], latest[key], mergeArray)
            } else mergeVariableEdit(before[key], next[key], latest[key])
            if (changed == null) merged.remove(key) else merged[key] = changed
        }
        return JsonObject(merged)
    }
    if (before is JsonArray && next is JsonArray && latest is JsonArray) return mergeArray(before, next, latest)
    error("The same value changed in another editor")
}

// Ordinary lists use positions. Identifiable records follow the record across a
// reorder. A retry can encounter an already appended record after a lost reply.
private fun mergeOrderedValues(before: JsonArray, next: JsonArray, latest: JsonArray): JsonArray {
    fun id(item: JsonElement): JsonPrimitive? {
        val row = item as? JsonObject ?: return null
        return ((row["id"] ?: row["uid"]) as? JsonPrimitive)?.takeIf { !it.contentOrNull.isNullOrBlank() }
    }
    if (before.any { id(it) != null } || (before.isEmpty() && next.any { id(it) != null })) {
        val original = before.map(::id).toSet()
        val requested = next.associateBy(::id)
        val current = latest.associateBy(::id)
        check(null !in original && null !in requested && null !in current &&
            original.size == before.size && requested.size == next.size && current.size == latest.size
        ) { "Variable records are ambiguous" }
        val changes = next.filter { value ->
            val key = id(value)
            if (key in original || key !in current) true else {
                check(value == current[key]) { "The same record was added differently" }
                false
            }
        }
        return mergeScriptRows(before, JsonArray(changes), latest)
    }
    val size = before.size
    if (next.size == size && latest.size == size) {
        return JsonArray(before.indices.map { i ->
            checkNotNull(mergeVariableEdit(before[i], next[i], latest[i]))
        })
    }
    if (next.size == size && latest.size > size) {
        if (latest.take(size) == next) return latest
        if (latest.take(size) == before) return JsonArray(next + latest.drop(size))
    }
    if (next.size > size && next.take(size) == before && latest.size >= size) {
        val additions = next.drop(size)
        if (java.util.Collections.indexOfSubList(latest.drop(size), additions) >= 0) return latest
        if (latest.size == size || latest.take(size) == before) return JsonArray(latest + additions)
    }
    error("The variable array changed in both editors")
}

private fun mergeScriptRows(before: JsonArray, next: JsonArray, latest: JsonArray): JsonArray {
    val requested = matchScriptRows(before,next)
    val current = matchScriptRows(before,latest)
    val merged = mutableMapOf<Int,JsonElement>()
    for (i in before.indices) {
        val changed = mergeScriptEdit(before[i],requested[i],current[i])
        if (changed != null) merged[i] = changed
    }
    val editedOrder = requested.keys.filter { it in merged }
    val latestOrder = current.keys.filter { it in merged }
    val originalOrder = merged.keys.sorted()
    val order = when {
        editedOrder == originalOrder -> latestOrder
        latestOrder == originalOrder || latestOrder == editedOrder -> editedOrder
        else -> error("Script order changed in both editors")
    }
    // Insert additions next to their surviving neighbour, never inside another row.
    val additions = mutableMapOf<Int?,MutableList<JsonElement>>()
    for (changes in listOf(current,requested)) {
        var anchor: Int? = null
        for ((index,row) in changes) {
            if (index in merged) anchor = index
            else if (index < 0) additions.getOrPut(anchor) { mutableListOf() }.add(row)
        }
    }
    return JsonArray(buildList {
        addAll(additions[null].orEmpty())
        for (index in order) {
            add(merged.getValue(index))
            addAll(additions[index].orEmpty())
        }
    })
}

private fun matchScriptRows(base: JsonArray, rows: JsonArray): Map<Int,JsonElement> {
    fun key(value:JsonElement):JsonElement? {
        val obj=value as? JsonObject ?: return value
        return obj["id"] ?: obj["uid"]
    }
    val available=base.indices.groupBy { key(base[it]) }.mapValues { it.value.toMutableSet() }
    val matched=IntArray(rows.size) { -it-1 }
    // Match exact records before changed ones, so a move across a duplicate id
    // cannot turn the other occurrence into a different object.
    for(i in rows.indices){
        val candidates=available[key(rows[i])] ?: continue
        val exact=candidates.firstOrNull { base[it]==rows[i] } ?: continue
        matched[i]=exact
        candidates.remove(exact)
    }
    for(i in rows.indices){
        if(matched[i]>=0) continue
        val candidates=available[key(rows[i])] ?: continue
        if(candidates.isEmpty())continue
        val row=rows[i] as? JsonObject ?: continue
        val name=row["name"] ?: row["scriptName"] ?: row["comment"]
        val named=candidates.singleOrNull { j ->
            val other=base[j] as? JsonObject
            name!=null && name==(other?.get("name") ?: other?.get("scriptName") ?: other?.get("comment"))
        }
        val index=named ?: candidates.singleOrNull() ?: error("Two edited rows have the same identifier")
        matched[i]=index
        candidates.remove(index)
    }
    return rows.indices.associate { matched[it] to rows[it] }
}

internal data class ImportedFolder(val id: Uuid, val name: String? = null)

internal fun JsonArray.inScriptFolder(
    path: List<ImportedFolder>,
    edit: (JsonArray) -> JsonArray,
): JsonArray {
    fun descend(rows: JsonArray, level: Int): JsonArray {
        if (level == path.size) return edit(rows)
        val folder = path[level]
        val id = JsonPrimitive(folder.id.toString())
        val existing = rows.indices.filter { (rows[it] as? JsonObject)?.get("id") == id }
        check(existing.size <= 1) { "Folder identifier is ambiguous" }
        val index = existing.singleOrNull()
        val group = if (index == null) buildJsonObject {
            put("type", "folder")
            put("id", id)
            put("name", checkNotNull(folder.name) { "Folder was removed" })
            put("enabled", true)
            put("scripts", emptyScripts)
        } else rows[index].jsonObject
        check(group["type"] == JsonPrimitive("folder")) { "Folder changed" }
        val nested = descend(group.getValue("scripts").jsonArray, level + 1)
        return JsonArray(rows.toMutableList().apply {
            val updated = JsonObject(group + ("scripts" to nested))
            if (index == null) add(updated)
            else if (nested.isEmpty()) removeAt(index)
            else set(index, updated)
        })
    }
    return descend(this, 0)
}

internal fun readScriptFile(text:String, name:String): JsonArray {
    val input=text.removePrefix("\uFEFF")
    if(name.endsWith(".js",ignoreCase=true) || name.endsWith(".mjs",ignoreCase=true)){
        return JsonArray(listOf(buildJsonObject {
            put("type","script")
            put("id",Uuid.random().toString())
            put("enabled",false)
            put("name",name.substringBeforeLast('.'))
            put("content",input)
        }))
    }
    val raw = kotlinx.serialization.json.Json.parseToJsonElement(input)
    val entries = when (raw) {
        is JsonArray -> {
            val pairs = raw.filterIsInstance<JsonArray>()
            if (pairs.size == raw.size && pairs.any { it.firstOrNull() == JsonPrimitive("scripts") }) {
                JsonObject(mapOf(HELPER_KEY to raw)).helperData()["scripts"] as? JsonArray ?: error("Missing scripts")
            } else raw
        }
        is JsonObject -> when {
            "type" in raw -> JsonArray(listOf(raw))
            raw["scripts"] is JsonArray -> raw.getValue("scripts").jsonArray
            raw["content"] is JsonPrimitive -> JsonArray(listOf(JsonObject(raw + ("type" to JsonPrimitive("script")))))
            raw["scriptsRepository"] is JsonArray -> legacyTree(raw.getValue("scriptsRepository").jsonArray)
            (raw["script"] as? JsonObject)?.get("scriptsRepository") is JsonArray ->
                legacyTree(raw.getValue("script").jsonObject.getValue("scriptsRepository").jsonArray)
            else -> raw.helperData()["scripts"] as? JsonArray ?: error("No scripts in this file")
        }
        else -> error("Expected a script or folder")
    }
    fun normalize(row: JsonElement): JsonElement {
        if (row !is JsonObject) return row
        if (row["type"] == JsonPrimitive("folder") && row["scripts"] is JsonArray) {
            val children = row.getValue("scripts").jsonArray
            val nested = children.map(::normalize)
            return if (nested == children) row else JsonObject(row + ("scripts" to JsonArray(nested)))
        }
        if (row["type"] == JsonPrimitive("script") && row["value"] is JsonObject && "content" !in row ||
            row["type"] == JsonPrimitive("folder") && row["value"] is JsonArray) {
            return legacyTree(JsonArray(listOf(row))).single()
        }
        return row
    }
    return JsonArray(entries.map(::normalize))
}

internal fun Lorebook.bindingScripts():JsonArray {
    val ids=mutableSetOf<String>()
    val entries = entries.sortedBy { (entryOrigins[it.uid]?.uid ?: it.uid) != 1_000_001 }
    return JsonArray(entries.flatMap { (it.scriptBinding?.get("scripts") as? JsonArray).orEmpty() }
        .filter { ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull?.let(ids::add) != false })
}

internal fun Lorebook.withBindingScripts(before:JsonArray,next:JsonArray):Lorebook {
    val bound = entries.filter { it.scriptBinding != null }.sortedBy { (entryOrigins[it.uid]?.uid ?: it.uid) != 1_000_001 }
    val merged = mergeScriptEdit(before,next,bindingScripts())!!.jsonArray
    if(bound.isEmpty()){
        var number = 1_000_001
        val used=entries.mapTo(hashSetOf()) { it.uid }
        while(number in used)number++
        val payload = buildJsonObject { put(HELPER_KEY,buildJsonObject { put("scripts",merged) }) }
        val row = me.rerere.tavern.worldinfo.WorldInfoEntry(uid=number, disable=true, probability=0, vectorized=true,
            extra=buildJsonObject { put("extra",payload) })
        return copy(entries=entries + row)
    }
    val owner = mutableMapOf<JsonElement,Int>()
    for(entry in bound)for(item in (entry.scriptBinding?.get("scripts") as? JsonArray).orEmpty()){
        owner.putIfAbsent((item as? JsonObject)?.get("id") ?: item,entry.uid)
    }
    val groups = merged.groupBy { owner[(it as? JsonObject)?.get("id") ?: it] ?: bound.first().uid }
    return copy(entries=entries.map { row ->
        val binding = row.scriptBinding ?: return@map row
        val original = (binding["scripts"] as? JsonArray).orEmpty()
        val shadowed = original.filter { owner[(it as? JsonObject)?.get("id") ?: it]!=row.uid }
        val scripts=JsonArray(groups[row.uid].orEmpty() + shadowed)
        if(scripts==original) return@map row
        val payload=row.extra.getValue("extra").jsonObject
        val updated=JsonObject(payload + (HELPER_KEY to JsonObject(binding+("scripts" to scripts))))
        row.copy(extra=JsonObject(row.extra+("extra" to updated)))
    })
}

internal fun Conversation.forkScriptMetadata(nodes: List<me.rerere.rikkihub.data.model.MessageNode>): JsonObject {
    val state = tavernMetadata[HELPER_KEY] as? JsonObject ?: return JsonObject(emptyMap())
    val kept = nodes.flatMap { it.messages }.mapTo(mutableSetOf()) { it.id.toString() }
    val helper = JsonObject(state.filterKeys { it != "omissions" }.mapValues { (key, value) ->
        if (key in setOf("messages", "info", "attributes") && value is JsonObject) {
            JsonObject(value.filterKeys { it in kept })
        } else value
    })
    return buildJsonObject {
        put(HELPER_KEY, helper)
        tavernMetadata["variables"]?.let { put("variables", it) }
    }
}

internal fun Conversation.inheritScriptState(original: Uuid, edited: Uuid): Conversation {
    if (original == edited) return this
    val helper = tavernMetadata[HELPER_KEY] as? JsonObject ?: return this
    val state = helper.toMutableMap()
    val from = original.toString()
    val to = edited.toString()
    for (key in listOf("messages", "info")) {
        val old = helper[key] as? JsonObject ?: continue
        val value = old[from] ?: continue
        state[key] = JsonObject(old + (to to value))
    }
    val fields = tavernMetadata.messageAttributes
    val inherited = (fields[from] as? JsonObject).orEmpty() + ("editedFrom" to JsonPrimitive(from))
    state["attributes"] = JsonObject(fields + (to to JsonObject(inherited)))
    return copy(tavernMetadata = JsonObject(tavernMetadata + (HELPER_KEY to JsonObject(state))))
}

internal val JsonObject.messageAttributes: JsonObject
    get() = ((this[HELPER_KEY] as? JsonObject)?.get("attributes") as? JsonObject) ?: JsonObject(emptyMap())

internal fun JsonObject.visibleHistory(messages: List<UIMessage>): List<UIMessage> =
    if (isEmpty()) messages else messages.filterNot { message ->
        (this[message.id.toString()] as? JsonObject)?.get("hidden") == JsonPrimitive(true)
    }

internal fun Conversation.withScriptChanges(changes: JsonArray, removed: MutableSet<Uuid>): Conversation {
    val nodes = messageNodes.toMutableList()
    val attributes = tavernMetadata.messageAttributes.toMutableMap()
    for (element in changes) {
        val change = element.jsonObject
        val nodeId = Uuid.parse(change.getValue("node").jsonPrimitive.content)
        val index = nodes.indexOfFirst { it.id == nodeId }
        check(index >= 0) { "The original message was removed" }
        val node = nodes[index]
        val ids = change.getValue("ids").jsonArray.map { Uuid.parse(it.jsonPrimitive.content) }
        val original = node.messages.associateBy { it.id }
        if (change["delete"] == JsonPrimitive(true)) {
            check(original.keys == ids.toSet()) { "The message alternatives have changed" }
            nodes.removeAt(index)
            removed += original.keys
            continue
        }
        val role = change["role"]?.jsonPrimitive?.content?.let {
            when (it) {
                "user" -> MessageRole.USER
                "assistant" -> MessageRole.ASSISTANT
                "system" -> MessageRole.SYSTEM
                else -> error("Unknown message role")
            }
        }
        val versions = change["versions"] as? JsonArray
        val selected = node.currentMessage.id
        val versionIds = versions?.map { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull?.let { raw -> Uuid.parse(raw) } }
        val reshaping = versionIds != null && versionIds != ids
        if (reshaping) check(node.messages.map { it.id } == ids) { "The message alternatives have changed" }
        val edits = mutableMapOf<Uuid, UIMessage>()
        val requested = versions?.mapIndexed { offset, item ->
            val version = item.jsonObject
            val target = versionIds!![offset]
            val text = version.getValue("text").jsonPrimitive.content
            val before = version["before"]?.jsonPrimitive?.content
            if (target == null) {
                UIMessage(role = role ?: node.role, parts = listOf(me.rerere.ai.ui.UIMessagePart.Text(text)))
            } else if (text == before) {
                original[target]
            } else {
                val previous = checkNotNull(original[target]) { "The original reply was removed" }
                check(previous.textForScript() == before || previous.textForScript() == text) { "The same reply changed elsewhere" }
                previous.withScriptText(text).also { edits[target] = it }
            }
        }
        // A content-only edit follows its stable id. A newer reply or selection
        // from another device remains in place even if absent from the old list.
        val updated = if (reshaping) requested!!.map { checkNotNull(it) }
            else node.messages.map { edits[it.id] ?: it }
        val messages = updated.map { message ->
            val key = message.id.toString()
            val old = (attributes[key] ?: attributes[selected.toString()]) as? JsonObject
            val fields = old.orEmpty().toMutableMap()
            change["name"]?.let { fields["name"] = it }
            change["is_hidden"]?.let { fields["hidden"] = it }
            if (role != null) fields["narrator"] = JsonPrimitive(role == MessageRole.SYSTEM)
            if (fields.isNotEmpty()) attributes[key] = JsonObject(fields)
            if (role == null) message else message.copy(role = role)
        }
        require(messages.isNotEmpty() && messages.distinctBy { it.id }.size == messages.size)
        removed += original.keys - messages.map { it.id }.toSet()
        val selection = change["swipe_id"]?.jsonPrimitive?.intOrNull
        val next = when {
            selection == null -> messages.indexOfFirst { it.id == selected }.takeIf { it >= 0 } ?: node.selectIndex
            reshaping -> selection
            else -> {
                val target = ids[selection.coerceIn(ids.indices)]
                messages.indexOfFirst { it.id == target }.also { check(it >= 0) { "The selected reply was removed" } }
            }
        }
        nodes[index] = node.copy(messages = messages, selectIndex = next.coerceIn(messages.indices))
    }
    removed.forEach { attributes.remove(it.toString()) }
    val helper = (tavernMetadata[HELPER_KEY] as? JsonObject).orEmpty().toMutableMap()
    helper["attributes"] = JsonObject(attributes)
    if (removed.isNotEmpty()) for (key in listOf("messages", "info")) {
        val bucket = helper[key] as? JsonObject ?: continue
        helper[key] = JsonObject(bucket - removed.map { it.toString() }.toSet())
    }
    return copy(messageNodes = nodes, tavernMetadata = JsonObject(tavernMetadata + (HELPER_KEY to JsonObject(helper))))
}

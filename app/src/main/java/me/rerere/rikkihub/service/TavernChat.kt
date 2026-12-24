package me.rerere.rikkihub.service

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.data.character.PresetPorting
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.tavern.*
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.*
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.tavern.token.TokenCounter
import me.rerere.tavern.core.GenerationType
import me.rerere.tavern.worldinfo.WorldInfoCodec
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal class TavernChat(
    context: Context,
    private val scope: CoroutineScope,
    private val service: ChatService,
    private val session: ConversationSession,
    private val settings: SettingsStore,
    private val loop: GenerationLoop,
    val assistantId: Uuid,
    private val characters: CharacterRepository?,
    private val providers: ProviderManager,
) : AutoCloseable {
    private var books = emptySet<Uuid>()
    private var characterId: Uuid? = null
    @Volatile private var bindings = emptyMap<String, Pair<String, ScriptItem>>()

    suspend fun sync(input:TavernScriptInput) {
        bind(input)
        page.sync(input)
    }

    private fun bind(input: TavernScriptInput) {
        books = input.books.mapTo(mutableSetOf()) { it.id }
        characterId = input.character?.id
        bindings = input.activeScripts.mapKeys { input.scriptKeys.getValue(it.key) }
    }

    suspend fun historyChanged(name: String, target: Uuid) {
        val conversation = session.state.value
        val assistant = settings.settingsFlow.value.getAssistantById(assistantId) ?: return
        if (!assistant.tavernMode || conversation.assistantId != assistantId || page.view == null) return
        val input = TavernScriptInput(assistant, settings.settingsFlow.value, null, conversation)
        val rows = input.chat(conversation.currentMessages)
        val index = rows.indexOfFirst { row ->
            row.jsonObject["id"] == JsonPrimitive(target.toString()) ||
                JsonPrimitive(target.toString()) in row.jsonObject.getValue("ids").jsonArray
        }
        if (index < 0) return
        page.notice.value = null
        try {
            page.call("change", buildJsonObject {
                put("chat", rows)
                put("name", name)
                put("index", index)
            })
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            page.problem.value = e.message
        }
    }

    private val tasks = ConcurrentHashMap<String, Job>()
    private class WebGeneration(val panel: Uuid, val source: String, val label: String, val response: Deferred<JsonElement>) {
        @Volatile var partial = ""
        val applied = CompletableDeferred<Unit>()
    }
    private val delivering = ConcurrentHashMap<String, WebGeneration>()
    private val webGenerations = ConcurrentHashMap<String, WebGeneration>()

    // Losing the HTTP response must not replay the generation or discard its result.
    suspend fun startWebGeneration(panel: Uuid, spec: JsonObject): JsonElement {
        val key = spec.getValue("requestId").jsonPrimitive.content
        val stored = checkNotNull(service.webGenerationResults(session.id, assistantId))
        stored.heldEdits.value["$key.txt"]?.let { entry ->
            val receipt = Json.parseToJsonElement(entry).jsonObject
            if (receipt["cancelled"] == JsonPrimitive(true)) throw CancellationException("Script request cancelled")
            check(receipt["failed"] != JsonPrimitive(true)) { "Script request interrupted" }
            return receipt.getValue("data")
        }
        val label = spec["script"]?.jsonPrimitive?.contentOrNull.orEmpty()
        suspend fun rememberResult(text: String, failure: Exception? = null) {
            val receipt = buildJsonObject {
                put("label", label)
                put("data", text)
                when (failure) {
                    null -> Unit
                    is CancellationException -> put("cancelled", true)
                    else -> put("failed", true)
                }
            }
            stored.keepEdit(receipt.toString(), key)
        }
        val task = webGenerations.computeIfAbsent(key) {
            val response = scope.async(start = CoroutineStart.LAZY) {
                session.acquire()
                try {
                    val result = action("generate", spec)
                    rememberResult(result.jsonPrimitive.content)
                    return@async result
                } catch (error: Exception) {
                    webGenerations[key]?.partial?.takeIf(String::isNotEmpty)?.let {
                        rememberResult(it, error)
                    }
                    throw error
                } finally {
                    session.release()
                }
            }
            WebGeneration(panel, spec["source"]?.jsonPrimitive?.contentOrNull.orEmpty(), label, response)
        }
        return task.response.await()
    }

    suspend fun webGenerationResult(key: String): JsonObject {
        val task = webGenerations[key] ?: return buildJsonObject { put("missing", true) }
        return try {
            val text = task.response.await()
            buildJsonObject { put("data", text) }
        } catch (cancel: CancellationException) {
            currentCoroutineContext().ensureActive()
            buildJsonObject { put("cancelled", true); put("data", task.partial) }
        } catch (error: Exception) {
            buildJsonObject { put("failed", true); put("data", task.partial) }
        }
    }

    fun webGenerationStatus() = buildJsonObject {
        for ((key, task) in webGenerations) {
            put(key, buildJsonObject {
                put("label", task.label)
                put("done", task.response.isCompleted)
                if (!task.response.isCompleted && task.partial.isNotEmpty()) put("text", task.partial)
            })
        }
    }

    // Only order the short result handoff for the same script. Requests still
    // run concurrently. A disconnected recipient cannot hold up later answers.
    suspend fun webResultVariables(key: String): JsonElement? {
        val task = webGenerations[key] ?: return null
        val previous = delivering.put(task.source, task)
        // A handler may itself start and await another generation in its own panel.
        if (previous != null && previous.panel != task.panel) {
            withTimeoutOrNull(1_500L) { previous.applied.await() }
        }
        return session.state.value.tavernMetadata["variables"] ?: JsonObject(emptyMap())
    }

    fun acknowledgeGeneration(key: String) {
        val task = webGenerations[key]?.takeIf { it.response.isCompleted } ?: return
        task.applied.complete(Unit)
        delivering.remove(task.source, task)
        webGenerations.remove(key, task)
    }

    private val cancelledBeforeStart = mutableSetOf<String>()
    @Volatile private var currentFields = emptyMap<JsonObject, JsonObject>()
    private fun JsonObject.presetKey(): JsonObject {
        val identity = this - "was" - "value" - "regex" - "duplicate"
        return JsonObject(if (this["duplicate"] == JsonPrimitive(true)) identity else identity - "anchor")
    }

    private fun retainUnapplied(field: JsonObject) {
        val label = (field["anchor"] as? JsonObject)?.get("scriptName") ?: field["id"]
        val value = field["value"] ?: JsonNull
        val text = listOfNotNull(label, field["field"], value).joinToString(" · ") {
            (it as? JsonPrimitive)?.content ?: it.toString()
        }
        scope.launch { page.edits.keepEdit(text, scriptFingerprint(field)) }
    }
    private val presetWrites = Mutex()
    private data class PresetEdit(
        val id: String,
        val changes: JsonArray,
        val saved: Boolean,
        val current: Boolean,
        val prior: Map<JsonObject, JsonObject>,
        val originals: Map<Int, JsonElement?>,
        val conflicts: Map<Int, JsonElement> = emptyMap(),
    ) {
        fun receipt() = buildJsonObject {
            put("id", id)
            put("saved", saved)
            put("conflict", conflicts.isNotEmpty())
            val row = changes.singleOrNull()?.jsonObject ?: return@buildJsonObject
            val before = (row["was"] as? JsonPrimitive)?.contentOrNull ?: return@buildJsonObject
            val after = (row["value"] as? JsonPrimitive)?.contentOrNull ?: return@buildJsonObject
            val prefix = before.commonPrefixWith(after).length
            val suffix = before.drop(prefix).commonSuffixWith(after.drop(prefix)).length
            // Show a changed number without putting the surrounding prompt in the receipt.
            val start = before.take(prefix).indexOfLast { !it.isDigit() } + 1
            val tail = before.takeLast(suffix).dropWhile { it.isDigit() }
            fun number(text: String) = text.drop(start).dropLast(tail.length)
                .takeIf { it.length in 1..12 && it.all(Char::isDigit) }
            val old = number(before) ?: return@buildJsonObject
            val next = number(after) ?: return@buildJsonObject
            put("before", old)
            put("after", next)
            val latest = (conflicts[0] as? JsonPrimitive)?.contentOrNull
            if (latest != null && latest.startsWith(before.take(start)) && latest.endsWith(tail)) {
                number(latest)?.let { put("now", it) }
            }
        }
    }
    private var lastPresetEdit: PresetEdit? = null
    val presetReceipt = MutableStateFlow<JsonObject?>(null)

    private suspend fun storePreset(patch: JsonArray, restore: Map<Int, JsonElement?>? = null): Map<Int, JsonElement?> {
        val originals = mutableMapOf<Int, JsonElement?>()
        settings.update { state ->
            val latest = checkNotNull(state.getAssistantById(assistantId))
            val changed = if (restore == null) latest.applyPresetChanges(patch, originals = originals)
                else latest.applyPresetChanges(patch, onMissing = ::retainUnapplied, restore = restore)
            state.copy(assistants = state.assistants.map { if (it.id == assistantId) changed else it })
        }
        return originals
    }

    private suspend fun editPreset(data: JsonObject) = presetWrites.withLock {
        val changes = data.getValue("changes").jsonArray
        if (changes.isEmpty()) return@withLock
        val temporary = data["scope"] == JsonPrimitive("current")
        val other = lastPresetEdit?.takeIf { it.changes == changes && it.conflicts.isEmpty() }
        val fields = changes.associate { it.jsonObject.presetKey() to it.jsonObject }
        val prior = other?.prior ?: currentFields.filterKeys { it in fields }
        var originals = other?.originals.orEmpty()
        if (temporary) {
            current(assistant()).applyPresetChanges(changes)
            currentFields = if (other?.saved == true) currentFields - fields.keys else currentFields + fields
        } else {
            originals = storePreset(changes)
            if (other?.current == true) currentFields = currentFields - fields.keys
        }
        val edit = PresetEdit(other?.id ?: Uuid.random().toString(), changes,
            saved = !temporary || other?.saved == true, current = temporary || other?.current == true, prior = prior, originals = originals)
        lastPresetEdit = edit
        presetReceipt.value = edit.receipt()
    }

    suspend fun handlePresetReceipt(id: String, choice: String) {
        val refresh = presetWrites.withLock {
            val edit = lastPresetEdit?.takeIf { it.id == id } ?: return
            if (choice != "keep-preset") {
                val inverse = JsonArray(edit.changes.mapIndexed { index, row ->
                    val field = row.jsonObject
                    val expected = if (choice == "restore-preset") edit.conflicts[index] else null
                    JsonObject(field + mapOf("was" to (expected ?: field.getValue("value")),
                        "value" to (field["was"] ?: JsonNull)))
                })
                try {
                    if (edit.saved) storePreset(inverse, edit.originals)
                    if (edit.current) currentFields = (currentFields - inverse.map { it.jsonObject.presetKey() }.toSet()) + edit.prior
                } catch (conflict: PresetFieldConflict) {
                    val updated = edit.copy(id = Uuid.random().toString(),
                        conflicts = edit.conflicts + (conflict.index to conflict.actual))
                    lastPresetEdit = updated
                    presetReceipt.value = updated.receipt()
                    return
                }
            }
            lastPresetEdit = null
            presetReceipt.value = null
            choice != "keep-preset" || edit.conflicts.isNotEmpty()
        }
        if (refresh) page.call("presetChanged", presetViews())
    }

    fun presetViews(): JsonObject {
        val saved = assistant()
        return buildJsonObject {
            put("saved", PresetPorting.scriptView(saved))
            put("current", PresetPorting.scriptView(current(saved)))
        }
    }
    val page = TavernScriptPage(context, scope, ::action, ::saveState,
        "$assistantId-${session.id}-${session.state.value.generation}", session.leftScriptVisits)
    val textToInsert = MutableStateFlow<String?>(null)
    val extraGenerations = MutableStateFlow(emptyMap<String, String>())

    private fun assistant(): Assistant {
        check(session.state.value.assistantId == assistantId) { "The active assistant changed" }
        return checkNotNull(settings.settingsFlow.value.getAssistantById(assistantId)).also {
            check(it.tavernMode) { "Tavern mode is off" }
        }
    }

    fun current(assistant: Assistant): Assistant {
        val overrides = currentFields
        if (overrides.isEmpty()) return assistant
        val missing = mutableListOf<JsonObject>()
        val result = assistant.applyPresetChanges(JsonArray(overrides.values.toList()), currentOnly = true, onMissing = missing::add)
        if (missing.isNotEmpty()) {
            missing.forEach(::retainUnapplied)
            if (currentFields === overrides) currentFields = overrides - missing.map { it.presetKey() }.toSet()
        }
        return result
    }

    internal suspend fun saveState(data: JsonObject) {
        val previous = data.getValue("before").jsonObject
        val updated = data.getValue("next").jsonObject
        val oldState = previous.getValue("state").jsonObject
        val newState = updated.getValue("state").jsonObject
        val empty = JsonObject(emptyMap())
        fun changed(key: String) = oldState[key] != newState[key]
        fun merge(key: String, latest: JsonElement?) =
            checkNotNull(mergeVariableEdit(oldState[key] ?: empty, newState[key] ?: empty, latest ?: empty)).jsonObject
        if (changed("global") || changed("preset") || changed("storage") || changed("extensions")) {
            settings.update { s ->
                val shared = s.tavern.scriptState.toMutableMap()
                for (key in listOf("storage", "extensions")) {
                    if (!changed(key)) continue
                    val slot = if (key == "storage") "storage:$assistantId" else key
                    shared[slot] = merge(key, shared[slot] ?: oldState[key])
                }
                val owners = if (!changed("preset")) s.assistants else s.assistants.map { a ->
                    if (a.id != assistantId) return@map a
                    val extra = a.promptPreset.extra
                    val ext = extra["extensions"] as? JsonObject ?: empty
                    val next = ext.withHelperField("variables", merge("preset", ext.helperData()["variables"]))
                    a.copy(promptPreset = a.promptPreset.copy(extra = JsonObject(extra + ("extensions" to next))))
                }
                s.copy(assistants = owners, tavern = s.tavern.copy(
                    globalVariables = merge("global", s.tavern.globalVariables), scriptState = JsonObject(shared)))
            }
        }
        if (changed("character")) {
            val id = checkNotNull(characterId) { "No character is attached to this conversation" }
            check(session.state.value.characterId == id) { "The active character changed" }
            checkNotNull(characters).update(id) { record ->
                val ext = record.card.extensions
                val next = ext.withHelperField("variables", merge("character", ext.helperData()["variables"]))
                record.copy(card = record.card.withData("extensions", next))
            }
        }
        if (changed("scripts")) {
            val previousData = oldState["scripts"] as? JsonObject ?: empty
            val dataByScript = newState["scripts"] as? JsonObject ?: empty
            val targets = bindings
            for ((key, value) in dataByScript) {
                val before = previousData[key] ?: empty
                if (value == before) continue
                val (source, item) = checkNotNull(targets[key]) { "The script is no longer active" }
                val origin = if (source == "character") "character:${checkNotNull(characterId)}" else source
                ScriptSource(assistantId, origin).edit(settings, characters) { latest ->
                    val row = latest.scriptItems().single { it.identity == item.identity }
                    check(row.raw["content"] == item.raw["content"]) { "The script changed during this operation" }
                    val merged = checkNotNull(mergeVariableEdit(before, value, row.raw["data"] ?: empty))
                    latest.changeScript(row, "data", merged)
                }
            }
        }
        service.updateTavernMetadata(session.id) { metadata ->
            val latest = metadata[HELPER_KEY] as? JsonObject ?: empty
            val payload = latest.toMutableMap()
            for ((key,value) in newState) {
                if (key in setOf("global", "preset", "character", "storage", "extensions", "scripts") || oldState[key] == value) continue
                val changed = mergeVariableEdit(oldState[key] ?: empty,value,latest[key] ?: empty)
                if(changed==null)payload.remove(key) else payload[key]=changed
            }
            val variables = mergeVariableEdit(previous["variables"],updated["variables"], metadata["variables"] ?: empty)!!.jsonObject
            TavernConversationState.writeVariables(JsonObject(metadata+(HELPER_KEY to JsonObject(payload))),variables)
        }
    }

    internal suspend fun action(action:String,data:JsonElement,token: String? = null):JsonElement {
        val owner = assistant()
        val id = session.id
        when (action) {
            "preset" -> editPreset(data.jsonObject)
            "scripts" -> {
                val change = data.jsonObject
                val previous = change.getValue("previous").jsonArray
                val next = change.getValue("next").jsonArray
                fun merged(latest: JsonArray) = mergeScriptEdit(previous,next,latest)!!.jsonArray
                val source = change.getValue("type").jsonPrimitive.content
                val origin = when (source) {
                    "global", "preset" -> source
                    "character" -> {
                        check(session.state.value.characterId == checkNotNull(characterId))
                        "character:$characterId"
                    }
                    else -> {
                        check(Uuid.parse(source.removePrefix("worldbook:")) in books)
                        source
                    }
                }
                ScriptSource(assistantId, origin).edit(settings, characters, change = ::merged)
                val latest = settings.settingsFlow.value
                val conversation = session.state.value
                val card = characters?.let { ActiveCharacter.resolve(it, latest, conversation.characterId) }
                val input = TavernScriptInput(assistant(), latest, card, conversation)
                bind(input)
                return input.scriptSnapshot()
            }
            "book" -> return updateBook(data.jsonObject)
            "restart" -> return page.call("restart", data)
            "review" -> return page.requestReview(data.jsonObject)
            "count" -> return JsonPrimitive(TokenCounter.count(data.jsonPrimitive.content))
            "stop" -> {
                val target = data.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                val requestId = data.jsonObject["requestId"]?.jsonPrimitive?.contentOrNull
                when {
                    target == null -> service.stopGeneration(id)
                    requestId == null -> stopExtra(target)
                    else -> synchronized(tasks) {
                        // A stop from the web panel can arrive before the corresponding HTTP call.
                        tasks[requestId]?.cancel() ?: cancelledBeforeStart.add(requestId)
                    }
                }
            }
            "continue", "reply" -> service.continueTavern(id, action == "continue", page, token)
            "input" -> textToInsert.value=data.jsonPrimitive.content
            "models" -> {
                val api = data.jsonObject
                val provider = ProviderSetting.OpenAI(
                    baseUrl = api.getValue("apiurl").jsonPrimitive.content.trimEnd('/').removeSuffix("/chat/completions"),
                    apiKey = api["key"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )
                val models = providers.getProviderByType(provider).listModels(provider)
                return JsonArray(models.map { JsonPrimitive(it.modelId) })
            }
            "generate" -> return coroutineScope { generate(current(owner), data.jsonObject, token) }
            "rows" -> {
                service.applyTavernChanges(id, data.jsonArray, page, token)
                val current = session.state.value
                val rows = TavernScriptInput(owner, settings.settingsFlow.value, null, current).chat(current.currentMessages)
                return rows
            }
            "edit" -> {
                for (row in data.jsonArray) {
                    val target = Uuid.parse(row.jsonObject.getValue("id").jsonPrimitive.content)
                    val message = session.state.value.getMessageNodeByMessageId(target)?.messages?.firstOrNull { it.id==target }
                        ?: error("The original reply is no longer available")
                    val text = row.jsonObject.getValue("text").jsonPrimitive.content
                    service.editMessage(id,target,message.withScriptText(text).parts,failIfMissing=true)
                }
            }
            "append" -> {
                val options = data as? JsonObject
                val fields = (options?.get("messages") ?: data).jsonArray.map { it.jsonObject }
                val messages = fields.map { row ->
                    val text = row.getValue("message").jsonPrimitive.content
                    when (row["role"]?.jsonPrimitive?.content) {
                        "assistant" -> UIMessage.assistant(text)
                        "system" -> UIMessage.system(text)
                        else -> UIMessage.user(text)
                    }
                }
                service.appendTavernMessages(id, messages, fields, options?.get("before")?.jsonPrimitive?.contentOrNull?.let { Uuid.parse(it) }, page, token)
                return TavernScriptInput(owner,settings.settingsFlow.value,null,session.state.value).chat(session.state.value.currentMessages)
            }
            else -> error("Unknown script operation")
        }
        return JsonNull
    }

    private suspend fun updateBook(change: JsonObject): JsonArray {
        val id=Uuid.parse(change.getValue("id").jsonPrimitive.content)
        val previous=change.getValue("previous").jsonArray
        val next=change.getValue("next").jsonArray
        check(id in books)
        lateinit var saved: JsonArray
        settings.update { s ->
            val book = s.lorebooks.first { it.id==id }
            val active = book.entries.filter { it.scriptBinding==null }
            val latest = JsonArray(active.map { WorldInfoCodec.encodeEntry(it) })
            val merged = mergeScriptEdit(previous,next,latest)!!.jsonArray
            val existing = active.associateBy { it.uid }
            val used = book.entries.filter { it.scriptBinding!=null }.mapTo(hashSetOf()) { it.uid }
            var candidate = book.nextEntryUid()
            val rows = merged.map { element ->
                val row = element.jsonObject
                val requested = row["uid"]?.jsonPrimitive?.intOrNull
                val uid = if (requested!=null && used.add(requested)) requested else {
                    while(!used.add(candidate)) candidate++
                    candidate++
                }
                val old=existing[uid]
                if(old!=null && row==WorldInfoCodec.encodeEntry(old))old
                else WorldInfoCodec.decodeEntry(row,uid).copy(uid=uid)
            }
            saved = JsonArray(rows.map(WorldInfoCodec::encodeEntry))
            val updated=book.copy(entries=rows + book.entries.filter { it.scriptBinding!=null },
                entryOrigins=book.entryOrigins.filterKeys { it in used })
            s.copy(lorebooks=s.lorebooks.map { if(it.id==id) updated else it })
        }
        return saved
    }

    private suspend fun generate(owner: Assistant, spec: JsonObject, token: String?): JsonPrimitive {
        val options = spec.getValue("options").jsonObject
        val key = (spec["requestId"] ?: options.getValue("generation_id")).jsonPrimitive.content
        val job = currentCoroutineContext()[Job]!!
        synchronized(tasks) {
            if (cancelledBeforeStart.remove(key)) throw CancellationException("Script request cancelled")
            check(tasks.putIfAbsent(key, job) == null) { "Generation already in progress" }
        }
        try {
            val label = spec["script"]?.jsonPrimitive?.contentOrNull.orEmpty()
            return runGeneration(owner, spec, token, key, label)
        } finally {
            tasks.remove(key, job)
            extraGenerations.update { it - key }
        }
    }

    private suspend fun runGeneration(
        owner: Assistant,
        spec: JsonObject,
        token: String?,
        key: String,
        label: String,
    ): JsonPrimitive {
        val options = spec.getValue("options").jsonObject
        val settings = settings.settingsFlow.value
        val api = options["custom_api"] as? JsonObject ?: JsonObject(emptyMap())
        fun field(name: String) = (api[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val endpoint = field("apiurl")?.trim()?.trimEnd('/')?.removeSuffix("/chat/completions")
        val named = field("proxy_preset")
        val requestedModel = field("model")
        val primary = settings.findModelById(owner.chatModelId, settings.chatModelId)
        val independent = endpoint != null || named != null
        val provider = when {
            endpoint != null -> {
                val apiKey = field("key").orEmpty()
                when (field("source")?.lowercase()) {
                    null, "custom", "openai", "openrouter" -> ProviderSetting.OpenAI(baseUrl = endpoint, apiKey = apiKey)
                    "claude", "anthropic" -> ProviderSetting.Claude(baseUrl = endpoint, apiKey = apiKey)
                    "google", "makersuite" -> ProviderSetting.Google(baseUrl = endpoint, apiKey = apiKey)
                    else -> error("This generation source is not available")
                }
            }
            named != null -> settings.providers.singleOrNull { it.id.toString() == named || it.name == named }
                ?: error("The selected generation connection is unavailable")
            else -> primary?.findProvider(settings.providers) ?: error("Choose a model")
        }
        val modelId = requestedModel ?: provider.models.firstOrNull()?.takeIf { named != null }?.modelId
            ?: primary?.modelId ?: error("Choose a model")
        val model = when {
            !independent && primary?.modelId == modelId -> primary
            else -> provider.models.firstOrNull { it.modelId == modelId } ?: Model(modelId = modelId, displayName = modelId)
        }
        val current = if (primary == model && !independent) settings else
            settings.copy(providers = listOf(provider.copyProvider(models = listOf(model))) + settings.providers)
        val excluded = (api["custom_exclude_body"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
        fun sample(name: String, fallback: Float?): Float? = when (val value = field(name)) {
            "unset" -> null
            null, "same_as_preset" -> fallback
            else -> value.toFloat()
        }?.takeUnless { name in excluded }
        val extraHeaders = (api["custom_include_headers"] as? JsonObject).orEmpty().map { (name, value) ->
            CustomHeader(name, value.jsonPrimitive.content)
        }
        val extras = (api["custom_include_body"] as? JsonObject).orEmpty().map { (name, value) -> CustomBody(name, value) }
        val raw = spec["raw"] == JsonPrimitive(true)
        val scriptAssistant = owner.copy(
            promptPreset = if (raw) AssistantPresets.withSystemPrompt("") else owner.promptPreset,
            temperature = sample("temperature", owner.temperature),
            maxTokens = sample("max_tokens", owner.maxTokens?.toFloat())?.toInt(),
            topP = sample("top_p", owner.topP),
            topK = sample("top_k", owner.topK?.toFloat())?.toInt(),
            frequencyPenalty = sample("frequency_penalty", owner.frequencyPenalty),
            presencePenalty = sample("presence_penalty", owner.presencePenalty),
            streamOutput = options["should_stream"]?.jsonPrimitive?.booleanOrNull ?: false,
            customHeaders = if (independent) extraHeaders else owner.customHeaders + extraHeaders,
            customBodies = ((if (independent) emptyList() else owner.customBodies) + extras).filterNot { it.key in excluded },
        )
        val prompt = options["user_input"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val overrides = options["overrides"] as? JsonObject
        fun rolePrompt(row: JsonObject): UIMessage {
            val text = row["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            return when (row["role"]?.jsonPrimitive?.content) {
                "assistant" -> UIMessage.assistant(text)
                "user" -> UIMessage.user(text)
                else -> UIMessage.system(text)
            }
        }
        val conversation = session.state.value
        val overrideHistory = (overrides?.get("chat_history") as? JsonObject)?.get("prompts") as? JsonArray
        val history = overrideHistory?.map { rolePrompt(it.jsonObject) } ?: conversation.tavernMetadata.messageAttributes.visibleHistory(
            conversation.currentMessages.filterNot { it.isCancelledUnsent })
        val maxHistory = options["max_chat_history"]?.jsonPrimitive?.intOrNull
        val selected = maxHistory?.let { history.takeLast(it.coerceAtLeast(0)) } ?: history
        val ordered = options["ordered_prompts"] as? JsonArray
        val order = ordered ?: JsonArray(listOf(
            "world_info_before", "persona_description", "char_description", "char_personality", "scenario",
            "world_info_after", "dialogue_examples", "chat_history", "user_input",
        ).map(::JsonPrimitive))
        val requestHistory = selected + listOfNotNull(prompt.takeIf { it.isNotEmpty() }?.let { UIMessage.user(it) })
        val styled = !raw && ordered == null
        val needsContext = styled || order.any { it is JsonPrimitive && it.content !in setOf("chat_history", "user_input") }
        extraGenerations.update { it + (key to listOf(label, model.modelId).filter(String::isNotBlank).joinToString(" · ")) }
        currentCoroutineContext().ensureActive()
        val turn = if (needsContext) service.prepareTurn(
            conversation, owner, model, requestHistory, GenerationType.QUIET,
            commit = false, preparedSettings = current,
        ) else null
        val base = turn?.base
        val messages = (if (styled) requestHistory else buildList {
            var usedInput = false
            for (item in order) {
                if (item is JsonObject) {
                    add(rolePrompt(item))
                    continue
                }
                val tag = item.jsonPrimitive.content.lowercase()
                when (tag) {
                    "chat_history" -> addAll(selected)
                    "user_input" -> {
                        if (prompt.isNotEmpty()) add(UIMessage.user(prompt))
                        usedInput = true
                    }
                    else -> {
                        val text = (overrides?.get(tag) as? JsonPrimitive)?.contentOrNull ?: when (tag) {
                            "world_info_before" -> base?.worldInfo?.worldInfoBefore
                            "world_info_after" -> base?.worldInfo?.worldInfoAfter
                            "persona_description" -> base?.persona
                            "char_description" -> base?.description
                            "char_personality" -> base?.personality
                            "scenario" -> base?.scenario
                            "dialogue_examples" -> base?.mesExamples
                            else -> null
                        }
                        if (!text.isNullOrBlank()) add(UIMessage.system(text))
                    }
                }
            }
            if (!usedInput && prompt.isNotEmpty()) add(UIMessage.user(prompt))
        }).toMutableList()
        for (injection in (options["injects"] as? JsonArray).orEmpty()) {
            val row = injection.jsonObject
            val depth = row["depth"]?.jsonPrimitive?.intOrNull ?: 0
            messages.add((messages.size - depth).coerceIn(0, messages.size), rolePrompt(row))
        }
        check(messages.isNotEmpty()) { "The script supplied no prompt" }
        var result = ""
        page.requireCurrent(token)
        currentCoroutineContext().ensureActive()
        loop.generateText(current, model, messages, assistant = scriptAssistant, tools = emptyList(),
            maxSteps = 1, turn = turn.takeIf { styled }).collect { chunk ->
            if (chunk is GenerationChunk.Messages) {
                val next = chunk.messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.textForScript() ?: return@collect
                val web = webGenerations[key]
                if (web != null) web.partial = next
                else if (next != result && scriptAssistant.streamOutput) page.signal("generationProgress", buildJsonObject {
                    put("id", options.getValue("generation_id"))
                    put("requestId", key)
                    put("text", next)
                })
                result = next
            }
        }
        return JsonPrimitive(result)
    }

    suspend fun pauseReviewedScript(id: String, pause: Boolean) {
        val request = checkNotNull(page.review.value?.takeIf { it["id"] == JsonPrimitive(id) })
        val source = when (val name = request.getValue("source").jsonPrimitive.content) {
            "global", "preset" -> name
            "character" -> "character:${checkNotNull(characterId)}"
            else -> {
                check(Uuid.parse(name.removePrefix("worldbook:")) in books)
                name
            }
        }
        ScriptSource(assistantId, source).edit(settings, characters) { latest ->
            val item = latest.scriptItems().single { JsonPrimitive(it.identity) == request["identity"] }
            check(JsonPrimitive(scriptFingerprint(item.raw.getValue("content").jsonPrimitive.content)) == request["version"])
            latest.changeScript(item, "enabled", JsonPrimitive(!pause))
        }
        page.review.compareAndSet(request, JsonObject(request + ("paused" to JsonPrimitive(pause))))
    }

    fun stopExtra(key:String) { tasks[key]?.cancel() }

    override fun close() {
        tasks.values.forEach { it.cancel() }
        webGenerations.values.forEach { it.response.cancel(); it.applied.complete(Unit) }
        delivering.clear()
        page.close()
    }
}

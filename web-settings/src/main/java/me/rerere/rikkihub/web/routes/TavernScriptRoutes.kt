package me.rerere.rikkihub.web.routes

import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.request.receiveMultipart
import io.ktor.http.content.PartData
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.ktor.http.ContentType
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import me.rerere.tavern.core.writeTavernJson
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import me.rerere.rikkihub.data.ai.tavern.*
import me.rerere.rikkihub.data.character.PresetPorting
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.NotFoundException
import kotlin.uuid.Uuid

internal fun Route.tavernScriptRoutes(
    store: SettingsStore,
    service: ChatService,
    conversations: ConversationRepository,
    characters: CharacterRepository?,
) {
    get("/tavern/script-runtime") {
        call.respond(buildJsonObject { put("source",service.webScriptSource()) })
    }
    val recentAdditions = object : LinkedHashMap<Triple<Uuid?, String, Uuid>, List<String>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<Uuid?, String, Uuid>, List<String>>?) = size > 64
    }
    // Each selection commits as one operation, including nested directories.
    // An unconfirmed batch keeps its undo tokens independently of later imports.
    val unconfirmed = java.util.concurrent.ConcurrentHashMap<Triple<Uuid?, String, Uuid>, List<String>>()
    suspend fun append(
        source: ScriptSource,
        operation: Uuid,
        fingerprint: String,
        groups: Map<List<ImportedFolder>, List<JsonElement>>? = null,
        transform: (JsonArray) -> JsonArray,
    ): JsonObject {
        val key = Triple(source.assistantId, source.name, operation)
        if (groups != null) unconfirmed[key]?.let { return scriptSettings(store, characters, source, it) }
        var added: List<String>? = null
        source.edit(store, characters, operation, fingerprint) { before ->
            val tokens = mutableListOf<String>()
            val updated = if (groups == null) {
                transform(before).also { tokens.addAll(it.rowTokens().drop(before.size)) }
            } else groups.entries.fold(before) { tree, (folders, items) ->
                val prefix = if (folders.isEmpty()) "" else folders.joinToString("/", postfix = ":") { it.id.toString() }
                tree.inScriptFolder(folders) { target ->
                    JsonArray(target + items).also { next ->
                        tokens.addAll(next.rowTokens().drop(target.size).map { prefix + it })
                    }
                }
            }
            added = tokens
            updated
        }
        val tokens = synchronized(recentAdditions) {
            added?.let { recentAdditions[key] = it }
            recentAdditions[key].orEmpty()
        }
        if (groups != null) unconfirmed.putIfAbsent(key, tokens)
        return scriptSettings(store, characters, source, tokens)
    }

    fun Route.scriptLibrary() {
        fun sourceFor(id: String?, requested: String?): ScriptSource {
            if (id != null) return ScriptSource(id.toUuid("assistantId"), requested ?: "preset")
            if (requested != null && requested != "global") throw BadRequestException("Expected global scripts")
            return ScriptSource(null, "global")
        }
        get {
            val id = call.parameters["id"]
            val source = sourceFor(id, call.request.queryParameters["source"])
            val result = scriptSettings(store, characters, source)
            call.respondOutputStream(ContentType.Application.Json) { result.writeTavernJson(this) }
        }
        post("/import") {
            val id = call.parameters["id"]
            val query = call.request.queryParameters
            val source = sourceFor(id, query["source"])
            val file = query["name"].orEmpty()
            val operation = query["operation"].toUuid("operation")
            val text = call.receiveText()
            val items = try {
                readScriptFile(text, file)
            } catch (e: IllegalArgumentException) {
                throw BadRequestException("Invalid script file")
            } catch (e: IllegalStateException) {
                throw BadRequestException("Invalid script file")
            }
            val result = append(source, operation, scriptFingerprint("$file\n$text")) { rows ->
                JsonArray(rows + items)
            }
            call.respondOutputStream(ContentType.Application.Json) { result.writeTavernJson(this) }
        }
        post("/batch/received") {
            val body = call.receive<JsonObject>()
            val source = sourceFor(call.parameters["id"], body["source"]?.jsonPrimitive?.content)
            val operation = body["operation"]?.jsonPrimitive?.content.toUuid("operation")
            unconfirmed.remove(Triple(source.assistantId, source.name, operation))
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/batch") {
            val source = sourceFor(call.parameters["id"], call.request.queryParameters["source"])
            val operation = call.request.queryParameters["operation"].toUuid("operation")
            val parts = call.receiveMultipart(formFieldLimit = Long.MAX_VALUE)
            val failed = mutableListOf<Int>()
            val groups = linkedMapOf<List<ImportedFolder>, MutableList<JsonElement>>()
            val hashes = mutableListOf<String>()
            var description: JsonObject? = null
            while (true) {
                val part = parts.readPart() ?: break
                try {
                    when (part) {
                        is PartData.FormItem -> description = Json.parseToJsonElement(part.value).jsonObject
                        is PartData.FileItem -> {
                            val entry = description ?: throw BadRequestException("Missing file description")
                            description = null
                            val name = entry.getValue("name").jsonPrimitive.content
                            val folders = (entry["folders"] as? JsonArray).orEmpty().map {
                                ImportedFolder(it.jsonObject["id"]?.jsonPrimitive?.content.toUuid("folder"),
                                    it.jsonObject.getValue("name").jsonPrimitive.content)
                            }
                            val text = withContext(Dispatchers.IO) {
                                part.provider().toInputStream().bufferedReader().use { it.readText() }
                            }
                            hashes.add(scriptFingerprint(entry) + scriptFingerprint(text))
                            val rows = try {
                                readScriptFile(text, name)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                failed.add(hashes.lastIndex)
                                continue
                            }
                            groups.getOrPut(folders) { mutableListOf() }.addAll(rows)
                        }
                        else -> throw BadRequestException("Expected a script file")
                    }
                } finally {
                    part.dispose()
                }
            }
            if (description != null || hashes.size != call.request.queryParameters["count"]?.toIntOrNull()) {
                throw BadRequestException("Incomplete script selection")
            }
            val result = if (groups.isEmpty()) scriptSettings(store, characters, source)
                else append(source, operation, scriptFingerprint(hashes.joinToString()), groups) { it }
            val response = JsonObject(result + ("failed" to JsonArray(failed.map(::JsonPrimitive))))
            call.respondOutputStream(ContentType.Application.Json) { response.writeTavernJson(this) }
        }
        put {
            val id = call.parameters["id"]
            val body = call.receive<JsonObject>()
            val source = sourceFor(id, body["source"]?.jsonPrimitive?.content)
            val enabled = (body["enabled"] as? JsonPrimitive)?.booleanOrNull
            if (enabled != null) {
                if (source.name != "global") source.setEnabled(store, enabled)
            } else {
                val operation = body["operation"]?.jsonPrimitive?.content.toUuid("operation")
                val undo = (body["undoAdditions"] as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet()
                source.edit(store, characters, operation, scriptFingerprint(body)) { rows ->
                    try {
                        if (undo != null) {
                            check(undo.isNotEmpty())
                            undo.groupBy { it.substringBefore(':', "") }.entries.fold(rows) { tree, (prefix, added) ->
                                val path = if (prefix.isEmpty()) emptyList() else prefix.split('/').map { ImportedFolder(Uuid.parse(it)) }
                                tree.inScriptFolder(path) { target ->
                                    val keys = added.mapTo(hashSetOf()) { it.substringAfter(':') }
                                    val tokens = target.rowTokens()
                                    check(tokens.containsAll(keys))
                                    JsonArray(target.filterIndexed { index, _ -> tokens[index] !in keys })
                                }
                            }
                        } else {
                            val before = body["previous"] as? JsonArray ?: throw BadRequestException("Missing prior scripts")
                            val next = body["next"] as? JsonArray ?: throw BadRequestException("Missing scripts")
                            checkNotNull(mergeScriptEdit(before, next, rows)).jsonArray
                        }
                    } catch (e: IllegalStateException) {
                        throw ConflictException("The same script field changed in another editor")
                    }
                }
            }
            val result = scriptSettings(store, characters, source)
            call.respondOutputStream(ContentType.Application.Json) { result.writeTavernJson(this) }
        }
        post("/duplicate") {
            val id = call.parameters["id"]
            val body = call.receive<JsonObject>()
            val operation = body["operation"]?.jsonPrimitive?.content.toUuid("operation")
            val source = sourceFor(id, body.getValue("source").jsonPrimitive.content)
            val keys = (body["selection"] as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
            if (keys.isEmpty()) throw BadRequestException("Select a script or folder")
            val result = append(source, operation, scriptFingerprint(body)) { rows ->
                try {
                    rows.duplicateScripts(keys)
                } catch (e: IllegalStateException) {
                    throw ConflictException("Script selection changed")
                }
            }
            call.respondOutputStream(ContentType.Application.Json) { result.writeTavernJson(this) }
        }
        post("/export") {
            val id = call.parameters["id"]
            val body = call.receive<JsonObject>()
            val source = sourceFor(id, body.getValue("source").jsonPrimitive.content)
            val rows = source.read(store.settingsFlow.value, characters)
            val output = if (body["all"] == JsonPrimitive(true)) rows else {
                val keys = (body["selection"] as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
                if (keys.isEmpty()) throw BadRequestException("Select a script or folder")
                try {
                    rows.selectedScripts(keys)
                } catch (e: IllegalStateException) {
                    throw ConflictException("Script selection changed")
                }
            }
            // Keep the selected JSON as text all the way to the downloaded file.
            val shared = PresetPorting.forSharing(output)
            call.respond(buildJsonObject {
                put("content", shared.toString())
                put("removedConnection", shared !== output)
            })
        }
    }
    route("/tavern/scripts") { scriptLibrary() }
    route("/assistants/{id}/scripts") {
        scriptLibrary()
        get("/buttons") {
            val id = call.parameters["id"].toUuid("assistantId")
            val chat = call.request.queryParameters["chat"].toUuid("conversationId")
            val settings = store.settingsFlow.value
            val owner = settings.getAssistantById(id) ?: throw NotFoundException("Assistant not found")
            val conversation = conversations.getConversationById(chat, seedBaseline = false)
                ?.takeIf { it.assistantId == id } ?: throw NotFoundException("Conversation not found")
            val card = characters?.let { ActiveCharacter.resolve(it, settings, conversation.characterId) }
            val input = TavernScriptInput(owner, settings, card, conversation)
            val actions = input.activeScripts.flatMap { (key, binding) ->
                binding.second.visibleButtons.map { name -> input.scriptKeys.getValue(key).trimEnd('/') to name }
            }.groupingBy { it }.eachCount()
            val buttons = buildJsonArray {
                for ((key, binding) in input.activeScripts) {
                    val (source, item) = binding
                    val names = item.visibleButtons
                    if (names.isEmpty()) continue
                    val version = item.version
                    for (name in names) add(buildJsonObject {
                        put("script_key", key)
                        put("identity", item.identity)
                        put("location", item.location)
                        if (actions.getValue(input.scriptKeys.getValue(key).trimEnd('/') to name) > 1) put("unpinnable", true)
                        put("version", version)
                        put("button_name", name)
                        put("button_id", JsonArray(listOf(JsonPrimitive(key), JsonPrimitive(name))).toString())
                        put("script_name", item.name)
                        put("source", source)
                    })
                }
            }
            call.respond(buttons)
        }
        get("/result") {
            val owner = call.parameters["id"].toUuid("assistantId")
            val chat = call.request.queryParameters["chat"].toUuid("conversationId")
            val key = call.request.queryParameters["requestId"] ?: throw BadRequestException("Missing requestId")
            val runtime = service.currentTavernChat(chat, owner)
            val live = runtime?.webGenerationResult(key)
            val text = if (live == null || live["missing"] != null)
                service.webGenerationResults(chat, owner)?.heldEdits?.value?.get("$key.txt") else null
            val result = when {
                text != null -> Json.parseToJsonElement(text).jsonObject
                live != null -> live
                else -> buildJsonObject { put("missing", true) }
            }
            val variables = if (call.request.queryParameters["deliver"] == "true" &&
                "data" in result && "failed" !in result && "cancelled" !in result
            ) runtime?.webResultVariables(key) else null
            call.respond(if (variables == null) result else JsonObject(result + ("variables" to variables)))
        }
        get("/running") {
            val id = call.parameters["id"].toUuid("assistantId")
            val chat = call.request.queryParameters["chat"].toUuid("conversationId")
            val visit = call.request.queryParameters["visit"]
            if (visit != null) {
                call.respond(buildJsonObject {
                    put("left", service.hasLeftScriptVisit(chat, id, visit.toUuid("script visit")))
                })
                return@get
            }
            val runtime = service.currentTavernChat(chat, id)
            val saved = service.webGenerationResults(chat, id)?.heldEdits?.value.orEmpty()
            call.respond(buildJsonObject {
                put("review", runtime?.page?.review?.value ?: JsonNull)
                put("presetEdit", runtime?.presetReceipt?.value ?: JsonNull)
                runtime?.page?.followups?.value?.let { put("followups", it) }
                put("completion", runtime?.page?.lastUsage?.value ?: JsonNull)
                put("generations", buildJsonObject {
                    for ((file, record) in saved) put(file.removeSuffix(".txt"), buildJsonObject {
                        put("done", true)
                        put("label", (runCatching { Json.parseToJsonElement(record).jsonObject["label"] }.getOrNull() ?: JsonPrimitive("")))
                    })
                    runtime?.webGenerationStatus()?.forEach { (key, value) -> put(key, value) }
                })
                put("jobs", buildJsonObject {
                    runtime?.extraGenerations?.value?.forEach { (key, label) -> put(key, label) }
                })
            })
        }
        post("/running") {
            val id = call.parameters["id"].toUuid("assistantId")
            val message = call.receive<JsonObject>()
            val chat = message["chat"]?.jsonPrimitive?.content.toUuid("conversationId")
            val key = message.getValue("id").jsonPrimitive.content
            val choice = message.getValue("choice").jsonPrimitive.content
            if (choice == "leave") {
                service.leaveScriptVisit(chat, id, key.toUuid("script visit"))
                call.respond(buildJsonObject { put("ok", true) })
                return@post
            }
            if (choice == "received") {
                service.webGenerationResults(chat, id)?.removeEdit("$key.txt")
                service.currentTavernChat(chat, id)?.acknowledgeGeneration(key)
                call.respond(buildJsonObject { put("ok", true) })
                return@post
            }
            val runtime = service.currentTavernChat(chat, id) ?: throw ConflictException("Script task ended")
            if (choice == "undo-preset" || choice == "restore-preset" || choice == "keep-preset") {
                runtime.handlePresetReceipt(key, choice)
                call.respond(buildJsonObject {
                    put("presetEdit", runtime.presetReceipt.value ?: JsonNull)
                    if (choice != "keep-preset" && runtime.presetReceipt.value == null) put("presetViews",runtime.presetViews())
                })
                return@post
            }
            if (choice == "stop") runtime.stopExtra(key)
            else if (choice == "no-followups") runtime.page.preventFollowups(key)
            else if (choice == "pause" || choice == "restore") runtime.pauseReviewedScript(key, choice == "pause")
            else if (!runtime.page.answerReview(key, choice, message["edits"] as? JsonObject)) {
                throw ConflictException("This review is already closed")
            }
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/recover-variables") {
            val owner = call.parameters["id"].toUuid("assistantId")
            val body = call.receive<JsonObject>()
            val chat = (body["chat"] as? JsonPrimitive)?.contentOrNull.toUuid("conversationId")
            val generation = (body["generation"] as? JsonPrimitive)?.longOrNull
                ?: throw BadRequestException("Missing conversation generation")
            val before = body["before"] as? JsonObject ?: throw BadRequestException("Missing prior variables")
            val next = body["next"] as? JsonObject ?: throw BadRequestException("Missing edited variables")
            service.recoverScriptVariables(chat, owner, generation, before, next)
            call.respond(JsonPrimitive(true))
        }

        post("/call") {
            val id=call.parameters["id"].toUuid("assistantId")
            val message=call.receive<JsonObject>()
            val chat=(message["chat"] as? JsonPrimitive)?.contentOrNull?.toUuid("conversationId")
            val action=message["action"]?.jsonPrimitive?.contentOrNull ?: throw BadRequestException("Missing action")
            val data=message["data"] ?: JsonNull
            val draft = message["draft"] == JsonPrimitive(true)
            val target = chat ?: throw BadRequestException("Missing conversation")
            val panel = (message["panel"] as? JsonPrimitive)?.contentOrNull.toUuid("panel")
            if (action == "snapshot" && !draft && !conversations.existsConversationById(target)) {
                throw NotFoundException("Conversation not found")
            }
            val result = try {
                val value = service.webScriptAction(target, id, panel, action, data)
                val requestId = if (action == "generate") data.jsonObject["requestId"]?.jsonPrimitive?.contentOrNull else null
                val variables = requestId?.let { service.currentTavernChat(target, id)?.webResultVariables(it) }
                buildJsonObject {
                    put("data", value)
                    if (variables != null) put("variables", variables)
                }
            } catch (cancel: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (action != "generate") throw cancel
                buildJsonObject { put("cancelled", true) }
            }
            call.respond(result)
        }
    }
}

// Undo only this operation's additions. JavaScript cannot reproduce every
// number in the original file, so compare exact rows on the host.
private fun JsonArray.rowTokens(): List<String> {
    val seen = mutableMapOf<String, Int>()
    return map { row ->
        val digest = scriptFingerprint(row)
        val occurrence = seen.getOrDefault(digest, 0)
        seen[digest] = occurrence + 1
        "$digest/$occurrence"
    }
}

private suspend fun scriptSettings(
    store: SettingsStore,
    characters: CharacterRepository?,
    source: ScriptSource,
    added: List<String> = emptyList(),
): JsonObject {
    val settings = store.settingsFlow.value
    val owner = source.assistantId?.let { settings.getAssistantById(it) ?: throw NotFoundException("Assistant not found") }
    val rows = source.read(settings, characters)
    val cards = if (owner == null) emptyList() else characters?.summaries().orEmpty()
    return buildJsonObject {
        put("source", source.name)
        if (added.isNotEmpty()) put("added", JsonArray(added.map(::JsonPrimitive)))
        put("rows", rows)
        put("identities", buildJsonObject {
            for (item in rows.scriptItems()) put(item.path.joinToString("."), item.identity)
        })
        put("enabled", when (source.name) {
            "preset" -> checkNotNull(owner).tavernScriptsEnabled
            "global" -> true
            else -> source.name in settings.tavern.scriptSources
        })
        put("origins", buildJsonObject {
            for (card in cards) put("character:${card.id}", card.name)
            if (owner != null) for (book in settings.lorebooks) put("worldbook:${book.id}", book.name)
        })
    }
}

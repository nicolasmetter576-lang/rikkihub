package me.rerere.rikkihub.data.creator.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.displayLabel
import me.rerere.ai.provider.effectiveApiKeyEntries
import me.rerere.ai.provider.effectiveServiceAccounts
import me.rerere.ai.provider.resolvedLocation
import me.rerere.ai.provider.rotationStrategyOrDefault
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.creator.definition.AssistantRegistry
import me.rerere.rikkihub.data.creator.session.CreatorCanonicalizer
import me.rerere.rikkihub.data.creator.session.CreatorListObjectsInput
import me.rerere.rikkihub.data.creator.session.CreatorListObjectsOutput
import me.rerere.rikkihub.data.creator.session.CreatorObjectKind
import me.rerere.rikkihub.data.creator.session.CreatorObjectSummary
import me.rerere.rikkihub.data.creator.session.CreatorReadObjectOutput
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.regexScripts
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.specialistDispatch
import me.rerere.rikkihub.data.model.genericSubagentPreference
import me.rerere.rikkihub.data.model.newChatGenericSubagentEnabled
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.decodeSettings
import me.rerere.rikkihub.data.management.adapters.NativeCollections
import me.rerere.rikkihub.data.management.adapters.NativeViews
import me.rerere.rikkihub.data.management.adapters.SettingsCollectionInterpreter
import me.rerere.rikkihub.data.management.adapters.character.CharacterCollections
import me.rerere.rikkihub.data.management.adapters.conversation.ConversationCollections
import me.rerere.rikkihub.data.management.adapters.skills.SkillCollections
import me.rerere.rikkihub.data.management.adapters.subagent.SubagentCollections
import me.rerere.rikkihub.data.management.ports.BoardAssetCollections
import me.rerere.rikkihub.data.management.ports.BoardAssetKind
import me.rerere.rikkihub.data.management.ports.BoardAssetManagementPort
import me.rerere.rikkihub.data.management.ports.ManagementReadPort
import kotlin.uuid.Uuid
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One ordinary conversation row for `creator_list_objects kind=CONVERSATION` (newest first). */
data class CreatorConversationRow(
    val id: String,
    val assistantId: String,
    val title: String,
    val updateAtMillis: Long,
    val pinned: Boolean,
    val deleted: Boolean,
)

/**
 * 创造工具的读取面：十二类可写对象 + 两类只读引用目录（MCP 服务器、工作区）。
 *
 * - **读写同形**：read 的 `contentJson` 只含该对象可写字段，形状与 `creator_preview_change`
 *   的 Patch `fields` 完全一致（同一份 `SettingsCollectionInterpreter.collectionJson` 投影）；
 *   不可写但有用的上下文放在 `readOnly`，引用的 id 在 `refs` 里给出名称；
 * - Settings 域直接读设置快照；子代理预设、技能、会话、工作区经管理链读口
 *   [managementRead]（与提案规划同一份数据）；会话列表经 [conversationLister]；
 * - 秘密不出现在任何投影里（API Key、服务账号私钥、自定义请求头的值/请求体、MCP 地址与认证、provider 覆盖）；
 *   提供商的 Key 只写不读，读到的只有「是否已设置」；
 *   创造助手自身和它的会话不可见；单次读取上限 [MAX_READ_CHARS]。
 */
class CreatorReadDomain(
    private val json: Json,
    private val settingsProvider: suspend () -> Settings,
    private val assistantRegistry: AssistantRegistry,
    /** 管理链读口；null（测试）时子代理预设/技能/会话/工作区不可用。 */
    private val managementRead: (suspend () -> ManagementReadPort)? = null,
    /** 普通会话分页（不含创造助手的会话），按更新时间倒序；null 时会话列表不可用。 */
    private val conversationLister: (suspend (filter: String, offset: Int, limit: Int) -> List<CreatorConversationRow>)? = null,
    /** 看板预置/皮肤/蓝图读口；null 时回退到 managementRead 或返回不可用。 */
    private val boardAssetPort: BoardAssetManagementPort? = null,
    private val boards: BoardRepository? = null,
) {
    companion object {
        const val MAX_PAGE_SIZE = 100
        const val MAX_READ_CHARS = 160 * 1024
        const val MAX_PROPOSAL_CHARS = 256 * 1024
        const val MAX_PROPOSAL_STEPS = 64
        const val MAX_PROPOSAL_TARGETS = 256
        private const val MAX_MESSAGE_CHARS = 2000
        private const val MAX_OTHER_CANDIDATE_CHARS = 200

        val MODEL_SLOTS = listOf("CHAT", "FAST", "TRANSLATE", "IMAGE_GENERATION", "OCR")
        val PROMPT_SLOTS = listOf("TITLE", "TRANSLATE", "SUGGESTION", "OCR")

        private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        private val SUB_OBJECT_KINDS = setOf(CreatorObjectKind.LOREBOOK_ENTRY, CreatorObjectKind.PRESET_ENTRY, CreatorObjectKind.REGEX_SCRIPT)
    }

    sealed interface ReadResult {
        data class Ok(val output: CreatorListObjectsOutput) : ReadResult
        data class Denied(val reason: String) : ReadResult
    }

    sealed interface DetailResult {
        data class Ok(val output: CreatorReadObjectOutput) : DetailResult
        data class Missing(val code: String, val detail: String) : DetailResult
    }

    /** [scope] is the parent id of a sub-object (book, assistant, or "global"); [searchText] extends what a text filter matches. */
    private data class Row(val id: String, val title: String, val digestSource: JsonElement,
        val scope: String? = null, val searchText: String = "")

    // ------------------------------------------------------------------ list

    /** `creator_list_objects`：摘要分页（id、标题、digest），不发正文。 */
    suspend fun list(input: CreatorListObjectsInput): ReadResult {
        val kind = CreatorObjectKind.parse(input.kind)
            ?: return ReadResult.Denied("unknown kind '${input.kind}'; kinds: ${CreatorObjectKind.names}")
        if (input.pageSize <= 0) return ReadResult.Denied("pageSize must be 1..$MAX_PAGE_SIZE")
        val pageSize = minOf(input.pageSize, MAX_PAGE_SIZE)
        val start = input.pageToken?.toIntOrNull()?.coerceAtLeast(0) ?: 0

        if (kind == CreatorObjectKind.CONVERSATION) {
            val lister = conversationLister ?: return ReadResult.Denied("conversations are not available")
            val settings = settingsProvider()
            val names = settings.assistants.associate { it.id.toString() to it.name }
            val rows = lister(input.filter, start, pageSize + 1)
            val page = rows.take(pageSize).map { row ->
                val title = buildString {
                    append(row.title.ifBlank { "(untitled)" })
                    append(" · ").append(names[row.assistantId] ?: "unknown assistant")
                    append(" · ").append(DATE.format(Instant.ofEpochMilli(row.updateAtMillis).atZone(ZoneId.systemDefault())))
                    if (row.pinned) append(" · pinned")
                    if (row.deleted) append(" · DELETED (can be restored)")
                }
                CreatorObjectSummary(kind.name, row.id, title,
                    CreatorCanonicalizer.canonicalDigest(JsonPrimitive("${row.id}:${row.updateAtMillis}:${row.deleted}")))
            }
            return ReadResult.Ok(CreatorListObjectsOutput(
                items = page,
                nextPageToken = if (rows.size > pageSize) (start + pageSize).toString() else null,
            ))
        }

        val rows = try {
            rowsOf(kind)
        } catch (e: UnavailableDomain) {
            return ReadResult.Denied(e.message.orEmpty())
        }
        val (scope, text) = if (kind in SUB_OBJECT_KINDS) splitScope(input.filter) else null to input.filter.trim()
        val filtered = rows.filter { row ->
            (scope == null || row.scope == scope) &&
                (text.isBlank() || row.title.contains(text, ignoreCase = true) || row.searchText.contains(text, ignoreCase = true))
        }
        val from = start.coerceAtMost(filtered.size)
        val page = filtered.subList(from, minOf(from + pageSize, filtered.size))
        return ReadResult.Ok(CreatorListObjectsOutput(
            items = page.map { CreatorObjectSummary(kind.name, it.id, it.title, CreatorCanonicalizer.canonicalDigest(it.digestSource)) },
            nextPageToken = if (from + pageSize < filtered.size) (from + pageSize).toString() else null,
            omittedCount = filtered.size - from - page.size,
            note = noteFor(kind, filtered.isEmpty()),
        ))
    }

    /** A sub-object filter may start with the parent id (a lorebook, an assistant, or `global` for regex scripts): `<id> dragon`. */
    private fun splitScope(filter: String): Pair<String?, String> {
        val trimmed = filter.trim()
        val first = trimmed.substringBefore(' ')
        val isScope = first == "global" || runCatching { Uuid.parse(first) }.isSuccess
        return if (isScope) first to trimmed.removePrefix(first).trim() else null to trimmed
    }

    private fun noteFor(kind: CreatorObjectKind, empty: Boolean): String? = when {
        kind in SUB_OBJECT_KINDS && !empty -> "Ids are <parentId>/<childId>. Start the filter with a parent id (a lorebook / assistant id, or global for " +
            "regex scripts) to list only its objects, then add text to search titles, keywords and content."
        kind == CreatorObjectKind.ASSISTANT -> "For this assistant use the current assistant ID supplied by RikkiHub."
        kind == CreatorObjectKind.SKILL -> "Built-in skills are read-only; change one with SKILL CreateBuiltinOverride."
        kind == CreatorObjectKind.BOARD_PRESET || kind == CreatorObjectKind.BOARD_SKIN || kind == CreatorObjectKind.BOARD_BLUEPRINT ->
            "Built-in items are read-only: Patch on a built-in id creates a new user copy by default (or pass overrideBuiltin:true to override); Delete removes user items only."
        kind == CreatorObjectKind.SUBAGENT_PRESET ->
            "Titles show the scope: [library] = shared library preset, [workspace: X] = local preset of workspace X."
        empty -> "There are no ${kind.name} objects yet."
        else -> null
    }

    private class UnavailableDomain(message: String) : IllegalStateException(message)

    private suspend fun port(): ManagementReadPort =
        managementRead?.invoke() ?: throw UnavailableDomain("this kind is not available right now")

    private suspend fun rowsOf(kind: CreatorObjectKind): List<Row> {
        val settings = settingsProvider()
        return when (kind) {
            CreatorObjectKind.ASSISTANT -> assistantRegistry.sanitizeOrdinaryAssistants(settings.assistants)
                .map { Row(it.id.toString(), it.name, writable(settings, "settings.assistants", it.id.toString()) ?: JsonNull) }
            CreatorObjectKind.ASSISTANT_TAG -> settings.assistantTags
                .map { Row(it.id.toString(), it.name, JsonPrimitive(it.name)) }
            CreatorObjectKind.QUICK_MESSAGE -> collectionRows(settings, "settings.quickMessages", "title")
            CreatorObjectKind.MODE_INJECTION -> collectionRows(settings, "settings.modeInjections", "name")
            CreatorObjectKind.LOREBOOK -> collectionRows(settings, "settings.lorebooks", "name")
            CreatorObjectKind.DICE -> collectionRows(settings, "settings.dice", "name")
            CreatorObjectKind.LOREBOOK_ENTRY -> settings.lorebooks.flatMap { book ->
                SettingsCollectionInterpreter.collectionJson(settings, "settings.lorebooks.${book.id}.entries").map { entry ->
                    fun list(key: String) = (entry[key] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
                    val label = entry["comment"]?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: list("key").firstOrNull() ?: "(no title)"
                    val flags = (if (entry["disable"]?.jsonPrimitive?.booleanOrNull == true) " (disabled)" else "") +
                        (if (entry["constant"]?.jsonPrimitive?.booleanOrNull == true) " (always on)" else "")
                    Row("${book.id}/${entry.getValue("id").jsonPrimitive.content}",
                        "[${book.name.ifBlank { "(unnamed book)" }}] #${entry.getValue("id").jsonPrimitive.content} $label$flags",
                        entry, scope = book.id.toString(),
                        searchText = (list("key") + list("keysecondary")).joinToString(" ") + " " + entry["content"]?.jsonPrimitive?.contentOrNull.orEmpty())
                }
            }
            CreatorObjectKind.PRESET_ENTRY -> assistantRegistry.sanitizeOrdinaryAssistants(settings.assistants).flatMap { assistant ->
                SettingsCollectionInterpreter.collectionJson(settings, "settings.assistants.${assistant.id}.presetEntries").mapIndexed { index, entry ->
                    val id = entry.getValue("id").jsonPrimitive.content
                    val name = entry["name"]?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: id
                    val flags = (if (entry["enabled"]?.jsonPrimitive?.booleanOrNull == false) " (disabled)" else "") +
                        (if (entry["marker"]?.jsonPrimitive?.booleanOrNull == true) " [marker]" else "")
                    Row("${assistant.id}/$id", "[${assistant.name}] ${index + 1}. $name$flags", entry, scope = assistant.id.toString(),
                        searchText = id + " " + entry["content"]?.jsonPrimitive?.contentOrNull.orEmpty())
                }
            }
            CreatorObjectKind.REGEX_SCRIPT -> {
                fun rows(collection: String, scope: String, owner: String) =
                    SettingsCollectionInterpreter.collectionJson(settings, collection).map { script ->
                        val id = script.getValue("id").jsonPrimitive.content
                        val off = if (script["disabled"]?.jsonPrimitive?.booleanOrNull == true) " (disabled)" else ""
                        Row("$scope/$id", "[$owner] ${script["scriptName"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { id }}$off", script,
                            scope = scope, searchText = script["findRegex"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    }
                rows(NativeCollections.GLOBAL_REGEX, "global", "global") + assistantRegistry.sanitizeOrdinaryAssistants(settings.assistants).flatMap {
                    rows("settings.assistants.${it.id}.regexScripts", it.id.toString(), it.name)
                }
            }
            CreatorObjectKind.TAVERN_SETTINGS -> listOf(Row("tavern", "Global tavern settings (world info, author's note defaults, global variables)",
                NativeViews.tavernJson(settings.tavern), scope = "global"))
            CreatorObjectKind.MODEL_DEFINITION -> settings.providers.flatMap { provider ->
                SettingsCollectionInterpreter.collectionJson(settings, "settings.providers.${provider.id}.models").map { model ->
                    val name = model["displayName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val modelId = model["modelId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val type = model["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    Row(model.getValue("id").jsonPrimitive.content,
                        "${provider.name} › ${name.ifBlank { modelId }} ($modelId, $type)", model)
                }
            }
            CreatorObjectKind.DEFAULT_SLOT -> MODEL_SLOTS.map { slot ->
                val id = slotModelId(settings, slot)
                Row(slot, "$slot → ${modelLabel(settings, id) ?: "(not set)"}", JsonPrimitive(id?.toString() ?: ""))
            }
            CreatorObjectKind.PROMPT -> PROMPT_SLOTS.map { slot ->
                val text = promptText(settings, slot)
                val preview = text.lineSequence().firstOrNull().orEmpty().take(40)
                Row(slot, "$slot${if (text == defaultPrompt(slot)) " (default)" else " (customized)"}: $preview", JsonPrimitive(text))
            }
            CreatorObjectKind.SUBAGENT_PRESET -> subagentRows()
            CreatorObjectKind.SKILL -> {
                val port = port()
                port.snapshotIds(SkillCollections.CATALOG).mapNotNull { name ->
                    val manifest = port.readObjectJson(SkillCollections.CATALOG, name) ?: return@mapNotNull null
                    val origin = manifest["origin"]?.jsonPrimitive?.contentOrNull ?: "user"
                    Row(name, "$name ($origin)", manifest["revision"] ?: JsonPrimitive(name))
                }
            }
            CreatorObjectKind.PROVIDER -> settings.providers.map { provider ->
                val type = SettingsCollectionInterpreter.providerType(provider)
                val hasKey = provider.effectiveApiKeyEntries().any { it.enabled && it.key.isNotBlank() } ||
                    (provider is ProviderSetting.Google &&
                        provider.effectiveServiceAccounts().any { it.enabled && it.privateKey.isNotBlank() })
                val credential = when {
                    type !in SettingsCollectionInterpreter.creatableProviderTypes -> "signs in from the app"
                    hasKey -> "key set"
                    else -> "no key"
                }
                Row(provider.id.toString(),
                    "${provider.name} ($type, ${provider.models.size} models, $credential${if (provider.enabled) "" else ", disabled"})",
                    JsonArray(listOf(writable(settings, SettingsCollectionInterpreter.PROVIDERS, provider.id.toString()) ?: JsonNull,
                        JsonPrimitive(provider.models.size), JsonPrimitive(credential))))
            }
            CreatorObjectKind.MCP_SERVER -> settings.mcpServers.map { server ->
                val options = server.commonOptions
                Row(server.id.toString(), "${options.name.ifBlank { "(unnamed)" }}${if (options.enable) "" else " (disabled)"}",
                    JsonPrimitive("${options.name}:${options.enable}"))
            }
            CreatorObjectKind.WORKSPACE -> {
                val port = port()
                port.snapshotIds("room.workspaces").mapNotNull { id ->
                    port.readObjectJson("room.workspaces", id)?.let { Row(id, it["name"]?.jsonPrimitive?.contentOrNull.orEmpty(), JsonPrimitive(id)) }
                }
            }
            CreatorObjectKind.CHARACTER -> {
                val port = port()
                port.snapshotIds(CharacterCollections.CARDS).mapNotNull { id ->
                    port.readObjectJson(CharacterCollections.CARDS, id)?.let { view ->
                        val name = view["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val tags = (view["tags"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
                        val revision = (view["readOnly"] as? JsonObject)?.get("revision") ?: JsonNull
                        Row(id, name.ifBlank { "(unnamed)" } + (if (tags.isEmpty()) "" else " · " + tags.take(4).joinToString(", ")) +
                            (if (view["fav"]?.jsonPrimitive?.booleanOrNull == true) " ★" else ""),
                            JsonArray(listOf(JsonPrimitive(id), revision)),
                            searchText = view["creator"]?.jsonPrimitive?.contentOrNull.orEmpty() + " " +
                                view["description"]?.jsonPrimitive?.contentOrNull.orEmpty().take(300))
                    }
                }
            }
            CreatorObjectKind.BOARD_PRESET -> boardAssetRows(BoardAssetKind.PRESET)
            CreatorObjectKind.BOARD_SKIN -> boardAssetRows(BoardAssetKind.SKIN)
            CreatorObjectKind.BOARD_BLUEPRINT -> boardAssetRows(BoardAssetKind.BLUEPRINT)
            CreatorObjectKind.CONVERSATION -> emptyList()
        }
    }

    private fun collectionRows(settings: Settings, collection: String, titleKey: String): List<Row> =
        SettingsCollectionInterpreter.collectionJson(settings, collection).map {
            Row(it.getValue("id").jsonPrimitive.content, it[titleKey]?.jsonPrimitive?.contentOrNull.orEmpty(), it)
        }

    private suspend fun subagentRows(): List<Row> {
        val port = port()
        val library = port.snapshotIds(SubagentCollections.LIBRARY).mapNotNull { id ->
            port.readObjectJson("room.subagentLibrary", id)?.let { preset ->
                Row(id, "[library] ${preset["name"]?.jsonPrimitive?.contentOrNull.orEmpty()} (key ${preset["key"]?.jsonPrimitive?.contentOrNull})", preset)
            }
        }
        val local = workspacePresets(port).filter { it.second.libraryPresetId == null }.map { (workspace, preset) ->
            Row(preset.id, "[workspace: ${workspace.second}] ${preset.name} (key ${preset.key})",
                JsonPrimitive("${preset.id}:${preset.version}"))
        }
        return library + local
    }

    /** (workspace id, workspace name) to each preset stored in that workspace (local and library copies). */
    private suspend fun workspacePresets(port: ManagementReadPort): List<Pair<Pair<String, String>, WorkspaceSubagentPreset>> =
        port.snapshotIds("room.workspaces").flatMap { id ->
            val row = port.readObjectJson("room.workspaces", id) ?: return@flatMap emptyList()
            val name = row["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val presets = row["subagentPresets"]?.jsonPrimitive?.contentOrNull
                ?.let { WorkspaceSubagentPresets.tryParse(it) }.orEmpty()
            presets.map { (id to name) to it }
        }

    // ------------------------------------------------------------------ read

    /** `creator_read_object`。 */
    suspend fun read(
        kind: CreatorObjectKind,
        id: String,
        fields: Set<String>? = null,
        lastMessages: Int? = null,
    ): DetailResult {
        val detail = readDetail(kind, id, lastMessages)
        if (detail !is DetailResult.Ok) return detail
        val raw = detail.output
        val content = if (fields == null || fields.isEmpty() || raw.contentJson !is JsonObject) raw.contentJson
            else JsonObject(raw.contentJson.filterKeys { it in fields })
        val readOnly = if (fields == null) raw.readOnly else raw.readOnly?.let { data ->
            JsonObject(data.filterKeys { it in fields && it != "nodes" || it == "nodes" && (lastMessages ?: 0) > 0 })
        }
        val text = content.toString()
        val truncated = fields == null && text.length > MAX_READ_CHARS
        return DetailResult.Ok(raw.copy(
            digest = CreatorCanonicalizer.canonicalDigest(content),
            contentJson = if (truncated) JsonPrimitive(text.take(MAX_READ_CHARS)) else content,
            truncated = truncated,
            readOnly = readOnly?.takeIf { it.isNotEmpty() },
            refs = raw.refs?.takeIf { fields == null || "refs" in fields },
            hint = if (truncated) "Requested fields exceed $MAX_READ_CHARS characters. Request fewer fields." else raw.hint,
        ))
    }

    private suspend fun readDetail(kind: CreatorObjectKind, id: String, lastMessages: Int?): DetailResult {
        val settings = settingsProvider()
        return try {
            when (kind) {
                CreatorObjectKind.ASSISTANT -> readAssistant(settings, id)
                CreatorObjectKind.ASSISTANT_TAG -> settings.assistantTags.firstOrNull { it.id.toString() == id }?.let { tag ->
                    ok(kind, id, JsonObject(mapOf("name" to JsonPrimitive(tag.name))),
                        readOnly = JsonObject(mapOf("usedBy" to names(settings.assistants.filter { tag.id in it.tags }.map { it.name }))))
                } ?: missing(kind, id)
                CreatorObjectKind.QUICK_MESSAGE -> readBindable(settings, kind, id, "settings.quickMessages") { it.quickMessageIds.map(Any::toString) }
                CreatorObjectKind.MODE_INJECTION -> readBindable(settings, kind, id, "settings.modeInjections") { it.libraryEntryIds.map(Any::toString) }
                CreatorObjectKind.DICE -> readBindable(settings, kind, id, "settings.dice") { it.diceIds.map(Any::toString) }
                CreatorObjectKind.LOREBOOK -> readBindable(settings, kind, id, "settings.lorebooks",
                    extraReadOnly = settings.lorebooks.firstOrNull { it.id.toString() == id }?.let {
                        mapOf("entryCount" to JsonPrimitive(it.entries.size))
                    }.orEmpty()) { it.lorebookIds.map(Any::toString) }
                CreatorObjectKind.LOREBOOK_ENTRY, CreatorObjectKind.PRESET_ENTRY, CreatorObjectKind.REGEX_SCRIPT -> readSubObject(settings, kind, id)
                CreatorObjectKind.TAVERN_SETTINGS -> {
                    if (id != "tavern") return missing(kind, id)
                    ok(kind, id, JsonObject(NativeViews.tavernJson(settings.tavern) - "id"),
                        hint = "Patch with only the keys you change; worldInfo and authorsNote merge key by key, globalVariables and regexAllowed are replaced as a whole. " +
                            "The global regex scripts are REGEX_SCRIPT objects with scope global.")
                }
                CreatorObjectKind.MODEL_DEFINITION -> readModel(settings, id)
                CreatorObjectKind.DEFAULT_SLOT -> readSlot(settings, id.uppercase())
                CreatorObjectKind.PROMPT -> readPrompt(settings, id.uppercase())
                CreatorObjectKind.SUBAGENT_PRESET -> readSubagent(id)
                CreatorObjectKind.SKILL -> readSkill(id)
                CreatorObjectKind.CONVERSATION -> readConversation(settings, id, lastMessages)
                CreatorObjectKind.CHARACTER -> readCharacter(settings, id)
                CreatorObjectKind.BOARD_PRESET -> readBoardAsset(kind, BoardAssetKind.PRESET, id)
                CreatorObjectKind.BOARD_SKIN -> readBoardAsset(kind, BoardAssetKind.SKIN, id)
                CreatorObjectKind.BOARD_BLUEPRINT -> readBoardAsset(kind, BoardAssetKind.BLUEPRINT, id)
                CreatorObjectKind.PROVIDER -> readProvider(settings, id)
                CreatorObjectKind.MCP_SERVER -> settings.mcpServers.firstOrNull { it.id.toString() == id }?.let { server ->
                    ok(kind, id, JsonObject(mapOf(
                        "name" to JsonPrimitive(server.commonOptions.name),
                        "enabled" to JsonPrimitive(server.commonOptions.enable),
                        "tools" to JsonArray(server.commonOptions.tools.map { JsonPrimitive(it.name) }),
                    )), hint = "MCP servers are read-only here. Put this id in an assistant's mcpServers to enable it for that assistant.")
                } ?: missing(kind, id)
                CreatorObjectKind.WORKSPACE -> {
                    val port = port()
                    val row = port.readObjectJson("room.workspaces", id) ?: return missing(kind, id)
                    val presets = workspacePresets(port).filter { it.first.first == id }.map { it.second }
                    ok(kind, id, JsonObject(mapOf(
                        "name" to (row["name"] ?: JsonNull),
                        "subagentPresets" to JsonArray(presets.map {
                            JsonObject(mapOf("id" to JsonPrimitive(it.id), "name" to JsonPrimitive(it.name),
                                "fromLibrary" to JsonPrimitive(it.libraryPresetId != null)))
                        }),
                    )), hint = "Workspaces are read-only here. Use this id in SUBAGENT_PRESET workspaceIds / workspaceId.")
                }
            }
        } catch (e: UnavailableDomain) {
            DetailResult.Missing("UNAVAILABLE", e.message.orEmpty())
        }
    }

    private fun missing(kind: CreatorObjectKind, id: String) = DetailResult.Missing("NOT_FOUND",
        "no ${kind.name} with id '$id'; call creator_list_objects kind=${kind.name} for valid ids")

    private fun ok(
        kind: CreatorObjectKind, id: String, content: JsonElement,
        readOnly: JsonObject? = null, refs: Map<String, String>? = null, hint: String? = null,
    ): DetailResult {
        return DetailResult.Ok(CreatorReadObjectOutput(
            kind = kind.name, id = id, digest = "", contentJson = content,
            readOnly = readOnly, refs = refs?.takeIf { it.isNotEmpty() }, hint = hint,
        ))
    }

    private fun writable(settings: Settings, collection: String, id: String): JsonObject? =
        SettingsCollectionInterpreter.collectionJson(settings, collection)
            .firstOrNull { it["id"]?.jsonPrimitive?.content == id }
            ?.let { JsonObject(it - "id") }

    private fun names(values: List<String>) = JsonArray(values.map(::JsonPrimitive))

    private suspend fun collaborationDetails(
        owner: Assistant,
        id: String?,
        value: JsonElement? = null,
        policy: SubagentPolicy = SubagentPolicy(),
    ): JsonObject {
        val individual = value?.takeUnless { it is JsonNull }?.let {
            json.decodeFromJsonElement(CollaborationConfig.serializer(), it)
        }
        val explicit = if (id == null) owner.collaboration else individual
        val settings = boards?.effectiveBoardId(id.orEmpty(), owner.id.toString())?.let { boards?.getBoard(it)?.decodeSettings() }
        val scope = Conversation(assistantId = owner.id, messageNodes = emptyList(), collaborationOverride = individual, subagents = policy)
        val effective = scope.resolveCollaboration(owner, settings)
        val format = SettingsCollectionInterpreter.strictJson
        return buildJsonObject {
            put("collaboration", explicit?.let { format.encodeToJsonElement(CollaborationConfig.serializer(), it) } ?: JsonNull)
            val actual = format.encodeToJsonElement(CollaborationConfig.serializer(), effective).jsonObject
            put("effectiveCollaboration", JsonObject(actual - setOf("mainAware", "activeWake", "autoWake", "peerMessaging", "overrideFields")))
            put("subagentsEnabled", JsonPrimitive(scope.specialistDispatch(owner)))
            val generic = if (id == null) owner.newChatGenericSubagentEnabled() else scope.genericSubagentPreference(owner)
            put("genericSubagentEnabled", JsonPrimitive(generic))
        }
    }

    private suspend fun readAssistant(settings: Settings, id: String): DetailResult {
        if (AssistantRegistry.isReservedAssistantId(id)) return DetailResult.Missing("RESERVED",
            "This legacy assistant no longer exists.")
        val content = writable(settings, "settings.assistants", id) ?: return missing(CreatorObjectKind.ASSISTANT, id)
        val assistant = settings.assistants.first { it.id.toString() == id }
        val refs = buildMap {
            assistant.tags.forEach { tag -> put(tag.toString(), settings.assistantTags.firstOrNull { it.id == tag }?.name ?: "?") }
            assistant.lorebookIds.forEach { book -> put(book.toString(), settings.lorebooks.firstOrNull { it.id == book }?.name ?: "?") }
            assistant.libraryEntryIds.forEach { mode -> put(mode.toString(), settings.promptLibrary.firstOrNull { it.identifier == mode.toString() }?.name ?: "?") }
            assistant.diceIds.forEach { die -> put(die.toString(), settings.dice.firstOrNull { it.id == die }?.name ?: "?") }
            assistant.quickMessageIds.forEach { qm -> put(qm.toString(), settings.quickMessages.firstOrNull { it.id == qm }?.title ?: "?") }
            assistant.mcpServers.forEach { mcp -> put(mcp.toString(), settings.mcpServers.firstOrNull { it.id == mcp }?.commonOptions?.name ?: "?") }
            assistant.chatModelId?.let { put(it.toString(), modelLabel(settings, it) ?: "?") }
            assistant.workspaceId?.let { put(it.toString(), "workspace") }
        }
        val layout = assistant.promptPreset.layout().entries
        val collaboration = collaborationDetails(assistant, null)
        return ok(CreatorObjectKind.ASSISTANT, id, content, refs = refs,
            readOnly = JsonObject(buildMap {
                putAll(collaboration)
                put("presetEntryCount", JsonPrimitive(layout.size))
                put("regexScriptCount", JsonPrimitive(assistant.promptPreset.regexScripts.size))
                put("cliActive", JsonPrimitive(assistant.defaultCliAgentId != null))
                assistant.defaultCliAgentId?.let { put("defaultCliAgentId", JsonPrimitive(it)) }
            }),
            hint = "Use SetCollaboration with a complete copy of effectiveCollaboration or config=null to inherit. " +
                "For other changes send only the changed fields: Patch {targetId:\"$id\", params:{fields:{...}}}. " +
                "List fields (tags, lorebookIds, ...) are replaced as a whole. The prompt text and layout are PRESET_ENTRY objects " +
                "(ids \"$id/<identifier>\", e.g. \"$id/main\"), its regex scripts are REGEX_SCRIPT objects; promptOptions are merged key by key.")
    }

    private fun readBindable(
        settings: Settings, kind: CreatorObjectKind, id: String, collection: String,
        extraReadOnly: Map<String, JsonElement> = emptyMap(),
        bound: (me.rerere.rikkihub.data.model.Assistant) -> List<String>,
    ): DetailResult {
        val content = writable(settings, collection, id) ?: return missing(kind, id)
        val users = settings.assistants.filter { id in bound(it) }
            .map { it.name }
        return ok(kind, id, content, readOnly = JsonObject(mapOf("boundToAssistants" to names(users)) + extraReadOnly),
            hint = if (kind == CreatorObjectKind.LOREBOOK) "The entries are LOREBOOK_ENTRY objects (ids \"$id/<uid>\"): " +
                "list kind=LOREBOOK_ENTRY with filter \"$id <text>\" to search them." else null)
    }

    /** `<parentId>/<childId>` objects: lorebook entries, an assistant's prompt entries and regex scripts. */
    private fun readSubObject(settings: Settings, kind: CreatorObjectKind, id: String): DetailResult {
        val parent = id.substringBefore('/', "")
        val child = id.substringAfter('/', "")
        if (parent.isEmpty() || child.isEmpty()) return DetailResult.Missing("NOT_FOUND",
            "ids of ${kind.name} are <parentId>/<id>; call creator_list_objects kind=${kind.name} for valid ids")
        val collection = when (kind) {
            CreatorObjectKind.LOREBOOK_ENTRY -> "settings.lorebooks.$parent.entries"
            CreatorObjectKind.PRESET_ENTRY -> "settings.assistants.$parent.presetEntries"
            else -> if (parent == "global") NativeCollections.GLOBAL_REGEX else "settings.assistants.$parent.regexScripts"
        }
        if (parent != "global" && runCatching { Uuid.parse(parent) }.isFailure) return missing(kind, id)
        val views = try {
            SettingsCollectionInterpreter.collectionJson(settings, collection)
        } catch (e: Exception) {
            return if (AssistantRegistry.isReservedAssistantId(parent)) DetailResult.Missing("RESERVED",
                "This legacy assistant no longer exists.")
            else missing(kind, id)
        }
        val index = views.indexOfFirst { it["id"]?.jsonPrimitive?.contentOrNull == child }
        if (index < 0) return missing(kind, id)
        val owner = when (kind) {
            CreatorObjectKind.LOREBOOK_ENTRY -> "bookName" to settings.lorebooks.firstOrNull { it.id.toString() == parent }?.name
            else -> "ownerName" to if (parent == "global") "global" else settings.assistants.firstOrNull { it.id.toString() == parent }?.name
        }
        val readOnly = buildMap<String, JsonElement> {
            put(if (kind == CreatorObjectKind.LOREBOOK_ENTRY) "bookId" else "ownerId", JsonPrimitive(parent))
            put(owner.first, JsonPrimitive(owner.second.orEmpty()))
            if (kind == CreatorObjectKind.PRESET_ENTRY) { put("position", JsonPrimitive(index + 1)); put("of", JsonPrimitive(views.size)) }
        }
        val hint = when (kind) {
            CreatorObjectKind.LOREBOOK_ENTRY -> "Patch {targetId:\"$id\", params:{fields:{...}}} with only the changed fields; " +
                "keyword lists (key, keysecondary, triggers) are replaced as a whole."
            CreatorObjectKind.PRESET_ENTRY -> "The position in the list is the order the entries are sent in; Reorder takes every id of this assistant's entries."
            else -> "Patch {targetId:\"$id\", params:{fields:{...}}} with only the changed fields."
        }
        return ok(kind, id, JsonObject(views[index] - "id"), readOnly = JsonObject(readOnly), hint = hint)
    }

    private fun readProvider(settings: Settings, id: String): DetailResult {
        val provider = settings.providers.firstOrNull { it.id.toString() == id } ?: return missing(CreatorObjectKind.PROVIDER, id)
        val projection = writable(settings, SettingsCollectionInterpreter.PROVIDERS, id) ?: return missing(CreatorObjectKind.PROVIDER, id)
        val type = SettingsCollectionInterpreter.providerType(provider)
        val loginBased = type !in SettingsCollectionInterpreter.creatableProviderTypes
        val readOnly = buildMap {
            put("type", JsonPrimitive(type))
            if (loginBased) {
                put("signIn", JsonPrimitive("signs in with an account in the app; only name and enabled can be changed here"))
            } else {
                val apiEntries = provider.effectiveApiKeyEntries()
                put("apiKeyConfigured", JsonPrimitive(apiEntries.any { it.key.isNotBlank() }))
                put("apiKeyCount", JsonPrimitive(apiEntries.size))
                put("rotationStrategy", JsonPrimitive(provider.rotationStrategyOrDefault().name))
            }
            if (provider is ProviderSetting.Google) {
                val accounts = provider.effectiveServiceAccounts()
                put("privateKeyConfigured", JsonPrimitive(accounts.any { it.privateKey.isNotBlank() }))
                put("serviceAccountCount", JsonPrimitive(accounts.size))
                put("serviceAccountsSummary", JsonArray(accounts.mapIndexed { idx, acc ->
                    buildJsonObject {
                        put("label", acc.displayLabel(idx))
                        put("projectId", acc.projectId)
                        put("serviceAccountEmail", acc.serviceAccountEmail)
                        put("location", acc.resolvedLocation(provider.location))
                        put("enabled", acc.enabled)
                    }
                }))
            }
            put("models", JsonArray(provider.models.map { model ->
                JsonObject(mapOf("id" to JsonPrimitive(model.id.toString()), "modelId" to JsonPrimitive(model.modelId),
                    "displayName" to JsonPrimitive(model.displayName), "type" to JsonPrimitive(model.type.name)))
            }))
        }
        return ok(CreatorObjectKind.PROVIDER, id, JsonObject(projection - "type"), readOnly = JsonObject(readOnly),
            hint = (if (loginBased) "A built-in provider that signs in from the app. " else
                "apiKey, apiKeys${if (provider is ProviderSetting.Google) ", privateKey, serviceAccounts" else ""} and header values are write-only: send a " +
                    "new value to replace one, never ask to see it. customHeaders entries without value keep their stored value. ") +
                "Use this id as params.providerId when creating a MODEL_DEFINITION; " +
                "use creator_test_provider only if the user asks for a test.")
    }

    private fun readModel(settings: Settings, id: String): DetailResult {
        val provider = settings.providers.firstOrNull { p -> p.models.any { it.id.toString() == id } }
            ?: return missing(CreatorObjectKind.MODEL_DEFINITION, id)
        val content = writable(settings, "settings.providers.${provider.id}.models", id)
            ?: return missing(CreatorObjectKind.MODEL_DEFINITION, id)
        val uuid = provider.models.first { it.id.toString() == id }.id
        val slots = MODEL_SLOTS.filter { slotModelId(settings, it) == uuid }
        return ok(CreatorObjectKind.MODEL_DEFINITION, id, content, readOnly = JsonObject(mapOf(
            "providerId" to JsonPrimitive(provider.id.toString()),
            "providerName" to JsonPrimitive(provider.name),
            "defaultSlots" to names(slots),
            "usedByAssistants" to names(settings.assistants.filter { it.chatModelId == uuid }.map { it.name }),
        )))
    }

    private fun readSlot(settings: Settings, slot: String): DetailResult {
        if (slot !in MODEL_SLOTS) return DetailResult.Missing("NOT_FOUND", "slot must be one of $MODEL_SLOTS")
        val id = slotModelId(settings, slot)
        return ok(CreatorObjectKind.DEFAULT_SLOT, slot, JsonObject(mapOf("modelId" to (id?.let { JsonPrimitive(it.toString()) } ?: JsonNull))),
            readOnly = JsonObject(mapOf(
                "modelName" to (modelLabel(settings, id)?.let(::JsonPrimitive) ?: JsonNull),
                "requiredModelType" to JsonPrimitive(if (slot == "IMAGE_GENERATION") ModelType.IMAGE.name else ModelType.CHAT.name),
                "requiresImageInput" to JsonPrimitive(slot == "OCR"),
            )),
            hint = "Change it with DEFAULT_SLOT SetSlot {targetId:\"$slot\", params:{modelId:<MODEL_DEFINITION id>}}.")
    }

    private fun readPrompt(settings: Settings, slot: String): DetailResult {
        if (slot !in PROMPT_SLOTS) return DetailResult.Missing("NOT_FOUND", "slot must be one of $PROMPT_SLOTS")
        val text = promptText(settings, slot)
        return ok(CreatorObjectKind.PROMPT, slot, JsonObject(mapOf("text" to JsonPrimitive(text))),
            readOnly = JsonObject(mapOf("isDefault" to JsonPrimitive(text == defaultPrompt(slot)))))
    }

    private suspend fun readSubagent(id: String): DetailResult {
        val port = port()
        val placements = workspacePresets(port)
        val library = port.readObjectJson("room.subagentLibrary", id)
        if (library != null) {
            val preset = json.decodeFromJsonElement(WorkspaceSubagentPreset.serializer(), library)
            val bound = placements.filter { it.second.libraryPresetId == id }.map { it.first }
            return ok(CreatorObjectKind.SUBAGENT_PRESET, id, draftJson(preset), readOnly = JsonObject(mapOf(
                "scope" to JsonPrimitive("library"),
                "boundWorkspaceIds" to names(bound.map { it.first }),
                "boundWorkspaceNames" to names(bound.map { it.second }),
                "version" to JsonPrimitive(preset.version),
                "builtinKind" to (preset.builtinKind?.let { JsonPrimitive(it.name) } ?: JsonNull),
            )), hint = if (preset.builtinKind != null) {
                "Use PatchLibraryPreset to adjust the board maintainer's prompt, model or enabled state. Workspace binding is unavailable."
            } else {
                "Use PatchLibraryPreset {targetId:\"$id\", params:{patch:{...}}} to edit this specialist. " +
                    "Use SetPresetScope for workspace bindings. Omit capabilities to retain existing permissions."
            })
        }
        val local = placements.firstOrNull { it.second.id == id && it.second.libraryPresetId == null }
            ?: return missing(CreatorObjectKind.SUBAGENT_PRESET, id)
        return ok(CreatorObjectKind.SUBAGENT_PRESET, id, draftJson(local.second), readOnly = JsonObject(mapOf(
            "scope" to JsonPrimitive("workspace"),
            "workspaceId" to JsonPrimitive(local.first.first),
            "workspaceName" to JsonPrimitive(local.first.second),
            "version" to JsonPrimitive(local.second.version),
        )), hint = "Workspace-local preset: change with PatchLocalPreset {targetId:\"$id\", params:{patch:{...}}} " +
            "(workspaceId is filled in for you). key cannot change.")
    }

    /** The writable part of a preset, in the shape of `SubagentPresetDraft`. */
    private fun draftJson(preset: WorkspaceSubagentPreset): JsonObject {
        val full = json.encodeToJsonElement(WorkspaceSubagentPreset.serializer(), preset).jsonObject
        return JsonObject(full.filterKeys { it in setOf("key", "name", "description", "systemPrompt", "enabled",
            "modelSelection", "modelId", "generationConfig", "acceptContext", "maxSteps", "category", "capabilities") })
    }

    private suspend fun readSkill(id: String): DetailResult {
        val port = port()
        val names = port.snapshotIds(SkillCollections.CATALOG)
        val skillName = names.firstOrNull { it == id } ?: names.filter { id.startsWith("$it/") }.maxByOrNull { it.length }
            ?: return missing(CreatorObjectKind.SKILL, id)
        val manifest = port.readObjectJson(SkillCollections.CATALOG, skillName) ?: return missing(CreatorObjectKind.SKILL, id)
        val dirName = manifest["dirName"]?.jsonPrimitive?.contentOrNull ?: skillName
        val origin = manifest["origin"]?.jsonPrimitive?.contentOrNull ?: "user"
        val path = if (id == skillName) "SKILL.md" else id.removePrefix("$skillName/")
        val file = port.readObjectJson(SkillCollections.CATALOG, "file:$dirName/$path")
            ?: return DetailResult.Missing("NOT_FOUND", "skill '$skillName' has no file '$path'; files: " +
                manifest["files"]?.jsonArray?.mapNotNull { it.jsonObject["path"]?.jsonPrimitive?.contentOrNull })
        val files = manifest["files"]?.jsonArray.orEmpty().map { entry ->
            val o = entry.jsonObject
            JsonObject(mapOf("path" to (o["path"] ?: JsonNull), "isDirectory" to (o["isDirectory"] ?: JsonNull),
                "sizeBytes" to (o["sizeBytes"] ?: JsonNull)))
        }
        return ok(CreatorObjectKind.SKILL, id,
            JsonObject(mapOf("path" to JsonPrimitive(path), "content" to (file["content"] ?: JsonPrimitive("")))),
            readOnly = JsonObject(mapOf("skillName" to JsonPrimitive(skillName), "dirName" to JsonPrimitive(dirName),
                "origin" to JsonPrimitive(origin), "files" to JsonArray(files))),
            hint = if (origin == "builtin") "Built-in skill: read-only. To customize it, CreateBuiltinOverride {skillName, skillMd}."
                else "Read another file with id \"$skillName/<path>\". Change this file with PatchTextFile " +
                    "{targetId:\"$skillName\", params:{path:\"$path\", newContent:<whole new file>}}.")
    }

    private suspend fun readCharacter(settings: Settings, id: String): DetailResult {
        val view = port().readObjectJson(CharacterCollections.CARDS, id) ?: return missing(CreatorObjectKind.CHARACTER, id)
        val content = JsonObject(view.filterKeys { it != "id" && it != "readOnly" })
        val books = buildList {
            (view["embeddedBookId"] as? JsonPrimitive)?.contentOrNull?.let { add(it) }
            (view["extraBookIds"] as? JsonArray).orEmpty().forEach { add(it.jsonPrimitive.content) }
        }
        val refs = books.mapNotNull { bookId ->
            settings.lorebooks.firstOrNull { it.id.toString() == bookId }?.let { bookId to it.name }
        }.toMap()
        return ok(CreatorObjectKind.CHARACTER, id, content, readOnly = view["readOnly"] as? JsonObject, refs = refs.ifEmpty { null },
            hint = "Edit with Patch {fields: only what you change}. The card's own regex scripts (readOnly.cardRegexScripts) run only after " +
                "TAVERN_SETTINGS regexAllowed lists readOnly.regexSource. Characters are removed by the user in Settings › Characters.")
    }

    private suspend fun readConversation(settings: Settings, id: String, lastMessages: Int?): DetailResult {
        val port = port()
        val view = port.readObjectJson(ConversationCollections.TREE, id) ?: return missing(CreatorObjectKind.CONVERSATION, id)
        val assistantId = view["assistantId"]?.jsonPrimitive?.contentOrNull
        if (AssistantRegistry.isReservedAssistantId(assistantId.orEmpty())) return DetailResult.Missing("RESERVED",
            "creator conversations cannot be read or managed")
        val content = JsonObject(view.filterKeys { it in setOf("title", "isPinned", "folderId", "customSystemPrompt",
            "workspaceCwd", "modeInjectionIds", "lorebookIds", "diceIds", "tavernMetadata", "characterId") })
        val all = view["nodes"]?.jsonArray.orEmpty()
        val nodes = (lastMessages?.let { all.takeLast(it) } ?: all).map { it.jsonObject }.map { node ->
            val select = node["selectIndex"]?.jsonPrimitive?.intOrNull ?: 0
            val candidates = node["candidates"]?.jsonArray.orEmpty().map { it.jsonObject }
            if (lastMessages != null) return@map JsonObject(mapOf(
                "nodeId" to (node["id"] ?: node["nodeId"] ?: JsonNull),
                "selectIndex" to JsonPrimitive(select),
                "selected" to (candidates.getOrNull(select) ?: JsonNull),
            ))
            JsonObject(mapOf(
                "nodeId" to (node["id"] ?: JsonNull),
                "selectIndex" to JsonPrimitive(select),
                "candidates" to JsonArray(candidates.mapIndexed { index, c ->
                    val text = c["text"]?.jsonPrimitive?.contentOrNull
                    val limit = if (index == select) MAX_MESSAGE_CHARS else MAX_OTHER_CANDIDATE_CHARS
                    JsonObject(mapOf(
                        "messageId" to (c["messageId"] ?: JsonNull),
                        "role" to (c["role"] ?: JsonNull),
                        "text" to (text?.let { JsonPrimitive(if (it.length > limit) it.take(limit) + "…[cut]" else it) }
                            ?: JsonPrimitive("[non-text content: tools, images or files]")),
                    ))
                }),
            ))
        }
        // Keep the newest nodes within budget; older ones are counted, not sent.
        var kept = nodes
        while (lastMessages == null && kept.isNotEmpty() && JsonArray(kept).toString().length > MAX_READ_CHARS - 4096) kept = kept.drop(maxOf(1, kept.size / 8))
        val readOnly = JsonObject(mapOf(
            "assistantId" to JsonPrimitive(assistantId),
            "assistantName" to JsonPrimitive(settings.assistants.firstOrNull { it.id.toString() == assistantId }?.name ?: "?"),
            "deleted" to (view["deleted"] ?: JsonPrimitive(false)),
            "busy" to (view["busy"] ?: JsonNull),
            "cliActive" to JsonPrimitive(view["cliSession"] != null && view["cliSession"] != JsonNull),
            "omittedOlderNodes" to JsonPrimitive(nodes.size - kept.size),
            "nodes" to JsonArray(kept),
        ) + settings.assistants.firstOrNull { it.id.toString() == assistantId }?.let {
            val policy = view["subagents"]?.let { value ->
                json.decodeFromJsonElement(SubagentPolicy.serializer(), value)
            } ?: SubagentPolicy()
            collaborationDetails(it, id, view["collaborationOverride"], policy)
        }.orEmpty())
        val deleted = view["deleted"]?.jsonPrimitive?.booleanOrNull == true
        return ok(CreatorObjectKind.CONVERSATION, id, content, readOnly = readOnly,
            hint = if (deleted) "This conversation is deleted; CONVERSATION Restore {targetId:\"$id\"} brings it back."
                else "Use SetCollaboration with a complete copy of effectiveCollaboration or config=null to inherit. " +
                    "Edit metadata with PatchMetadata; messages via AppendPlainMessage / EditPlainTextAsNewCandidate " +
                    "(use nodeId) / SelectCandidate / DeleteCandidate / PruneNode.")
    }

    private suspend fun boardAssetRows(assetKind: BoardAssetKind): List<Row> {
        boardAssetPort?.let { direct ->
            return direct.listItems(assetKind).map { item ->
                val origin = if (item.builtIn) "built-in" else "user"
                val categoryPart = item.category?.let { " [$it]" }.orEmpty()
                val scriptPart = if (item.containsCustomScript) ", custom script" else ""
                val tagsPart = if (item.tags.isEmpty()) "" else " · ${item.tags.take(4).joinToString(", ")}"
                Row(
                    id = item.id,
                    title = "${item.name.ifBlank { item.id }}$categoryPart ($origin$scriptPart)$tagsPart",
                    digestSource = JsonPrimitive("${item.id}:${item.builtIn}:${item.contentDigest}"),
                    searchText = "${item.id} ${item.category.orEmpty()} ${item.tags.joinToString(" ")} ${item.description}",
                )
            }
        }
        val port = port()
        val collectionId = BoardAssetCollections.forKind(assetKind)
        val ids = try {
            port.snapshotIds(collectionId)
        } catch (e: IllegalStateException) {
            throw UnavailableDomain(e.message ?: "board assets are not available right now")
        }
        return ids.mapNotNull { id ->
            val view = port.readObjectJson(collectionId, id) ?: return@mapNotNull null
            val name = view["name"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { id }
            val category = view["category"]?.jsonPrimitive?.contentOrNull
            val builtIn = view["builtIn"]?.jsonPrimitive?.booleanOrNull == true
            val hasScript = view["containsCustomScript"]?.jsonPrimitive?.booleanOrNull == true
            val tags = (view["tags"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
            val desc = view["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val digest = view["contentDigest"]?.jsonPrimitive?.contentOrNull ?: id
            val origin = if (builtIn) "built-in" else "user"
            val categoryPart = category?.let { " [$it]" }.orEmpty()
            val scriptPart = if (hasScript) ", custom script" else ""
            val tagsPart = if (tags.isEmpty()) "" else " · ${tags.take(4).joinToString(", ")}"
            Row(
                id = id,
                title = "$name$categoryPart ($origin$scriptPart)$tagsPart",
                digestSource = JsonPrimitive("$id:$builtIn:$digest"),
                searchText = "$id ${category.orEmpty()} ${tags.joinToString(" ")} $desc",
            )
        }
    }

    private suspend fun readBoardAsset(
        kind: CreatorObjectKind,
        assetKind: BoardAssetKind,
        id: String,
    ): DetailResult {
        val direct = boardAssetPort
        if (direct != null) {
            val item = direct.readItem(assetKind, id) ?: return missing(kind, id)
            val content = runCatching { json.parseToJsonElement(item.rawJson) }.getOrElse { JsonPrimitive(item.rawJson) }
            val readOnly = buildJsonObject {
                put("builtIn", item.builtIn)
                put("containsCustomScript", item.containsCustomScript)
                put("contentDigest", item.contentDigest)
                item.category?.let { put("category", it) }
                put("description", item.description)
                put("tags", JsonArray(item.tags.map(::JsonPrimitive)))
            }
            return ok(
                kind = kind,
                id = item.id,
                content = content,
                readOnly = readOnly,
                hint = boardAssetReadHint(assetKind, item.id, item.builtIn),
            )
        }
        val port = port()
        val view = try {
            port.readObjectJson(BoardAssetCollections.forKind(assetKind), id)
        } catch (e: IllegalStateException) {
            throw UnavailableDomain(e.message ?: "board assets are not available right now")
        } ?: return missing(kind, id)
        val builtIn = view["builtIn"]?.jsonPrimitive?.booleanOrNull == true
        val content = view["spec"] ?: view["rawJson"] ?: JsonNull
        val readOnly = buildJsonObject {
            put("builtIn", builtIn)
            put("containsCustomScript", view["containsCustomScript"]?.jsonPrimitive?.booleanOrNull == true)
            view["contentDigest"]?.jsonPrimitive?.contentOrNull?.let { put("contentDigest", it) }
            view["category"]?.jsonPrimitive?.contentOrNull?.let { put("category", it) }
            view["description"]?.jsonPrimitive?.contentOrNull?.let { put("description", it) }
            (view["tags"] as? JsonArray)?.let { put("tags", it) }
        }
        return ok(
            kind = kind,
            id = id,
            content = content,
            readOnly = readOnly,
            hint = boardAssetReadHint(assetKind, id, builtIn),
        )
    }

    private fun boardAssetReadHint(assetKind: BoardAssetKind, id: String, builtIn: Boolean): String =
        if (builtIn) {
            "Built-in ${assetKind.wire} (read-only). Patch {targetId:\"$id\", params:{patch:{...}}} creates a new user copy by default " +
                "(pass newId to name the copy, or overrideBuiltin:true to shadow this built-in id)."
        } else {
            "User ${assetKind.wire}. Patch {targetId:\"$id\", params:{patch:{...}}} applies an RFC 7396 merge patch (or pass replace:true with the full spec). " +
                "Delete {targetId:\"$id\"} removes this user ${assetKind.wire}."
        }

    // ------------------------------------------------------------------ helpers

    private fun slotModelId(settings: Settings, slot: String) = when (slot) {
        "CHAT" -> settings.chatModelId
        "FAST" -> settings.fastModelId
        "TRANSLATE" -> settings.translateModeId
        "IMAGE_GENERATION" -> settings.imageGenerationModelId
        "OCR" -> settings.ocrModelId
        else -> null
    }

    private fun modelLabel(settings: Settings, id: kotlin.uuid.Uuid?): String? {
        if (id == null) return null
        settings.providers.forEach { provider ->
            provider.models.firstOrNull { it.id == id }?.let { return "${provider.name} › ${it.displayName.ifBlank { it.modelId }}" }
        }
        return null
    }

    private fun promptText(settings: Settings, slot: String) = when (slot) {
        "TITLE" -> settings.titlePrompt
        "TRANSLATE" -> settings.translatePrompt
        "SUGGESTION" -> settings.suggestionPrompt
        "OCR" -> settings.ocrPrompt
        else -> ""
    }

    private fun defaultPrompt(slot: String) = when (slot) {
        "TITLE" -> DEFAULT_TITLE_PROMPT
        "TRANSLATE" -> DEFAULT_TRANSLATION_PROMPT
        "SUGGESTION" -> DEFAULT_SUGGESTION_PROMPT
        "OCR" -> DEFAULT_OCR_PROMPT
        else -> ""
    }
}

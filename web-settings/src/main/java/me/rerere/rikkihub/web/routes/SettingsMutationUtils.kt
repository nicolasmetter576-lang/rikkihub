package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import me.rerere.rikkihub.data.model.DistillLiteralConflict
import me.rerere.rikkihub.data.model.DistillLiteralUpdate
import me.rerere.rikkihub.data.model.applyDistillLiteralUpdates
import me.rerere.rikkihub.data.model.detachDistillLinks
import me.rerere.rikkihub.data.model.defaultPromptInsertBeforeIdentifier
import me.rerere.rikkihub.data.model.preservingDistillMetadataFrom
import me.rerere.rikkihub.data.model.promptLibraryIds
import me.rerere.rikkihub.data.model.recordingDistillEntriesRemoved
import me.rerere.rikkihub.data.model.regexScripts
import me.rerere.rikkihub.data.model.withRegexScripts
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.prompt.PromptOrderEntry
import me.rerere.tavern.prompt.PromptOrderList
import me.rerere.tavern.prompt.PromptPreset
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.provider.ApiKeyEntry
import me.rerere.ai.provider.CredentialRotationStrategy
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.util.toHeaders
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.VertexServiceAccount
import me.rerere.ai.provider.effectiveApiKeyEntries
import me.rerere.ai.provider.effectiveServiceAccounts
import me.rerere.ai.provider.MAX_MODEL_CONTEXT_LENGTH
import me.rerere.rikkihub.data.ai.mcp.McpServerConfig
import me.rerere.rikkihub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkihub.data.datastore.DEFAULT_ASSISTANTS_IDS
import me.rerere.rikkihub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.withWorkspaceIds
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.data.ai.mcp.serverUrl
import kotlin.uuid.Uuid

internal val BUILTIN_PROVIDER_IDS: Set<Uuid> = DEFAULT_PROVIDERS.map { it.id }.toSet()

internal fun isDefaultAssistant(id: Uuid): Boolean = id in DEFAULT_ASSISTANTS_IDS

internal fun isBuiltInProvider(id: Uuid): Boolean = id in BUILTIN_PROVIDER_IDS

/**
 * Hard cap on the raw `localTools` array size. Only [LOCAL_TOOL_OPTIONS].size
 * distinct values exist, so anything larger is either a duplicate-heavy or
 * malformed payload — reject it rather than silently truncating.
 */
private const val LOCAL_TOOL_MAX_ITEMS = 10

private val LOCAL_TOOL_OPTIONS: Map<String, LocalToolOption> = mapOf(
    "javascript_engine" to LocalToolOption.JavascriptEngine,
    "manage_context" to LocalToolOption.ManageContext,
    "time_info" to LocalToolOption.TimeInfo,
    "clipboard" to LocalToolOption.Clipboard,
    "tts" to LocalToolOption.Tts,
    "ask_user" to LocalToolOption.AskUser,
    "screen_time" to LocalToolOption.ScreenTime,
    "calendar" to LocalToolOption.Calendar,
    "chart_display" to LocalToolOption.ChartDisplay,
    "pseudo_io" to LocalToolOption.PseudoIo,
)

/**
 * Extract `localTools` from the raw PUT body by field presence.
 *
 * Returns null when the key is absent so the caller keeps `existing.localTools`
 * instead of letting the Kotlin default (empty list) clobber the existing tools
 * of older clients that don't serialize the field. When the key is
 * present the value must be a JSON array of sealed-object entries
 * (`{"type": "<serialName>"}`); unknown types, non-array values, explicit
 * null and oversized arrays are all rejected with [BadRequestException].
 * Duplicate types are deduped preserving first-seen order.
 */
internal fun parseLocalToolsField(rawBody: JsonObject?): List<LocalToolOption>? {
    if (rawBody == null || !rawBody.containsKey("localTools")) return null
    val raw = rawBody["localTools"] as? JsonArray
        ?: throw BadRequestException("localTools must be an array")
    if (raw.size > LOCAL_TOOL_MAX_ITEMS) {
        throw BadRequestException("localTools must contain at most $LOCAL_TOOL_MAX_ITEMS items")
    }
    return raw.map { element ->
        val type = (element as? JsonObject)?.get("type")
            ?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.contentOrNull
            ?: throw BadRequestException("localTools entries must be objects with a string type field")
        LOCAL_TOOL_OPTIONS[type]
            ?: throw BadRequestException("Unknown localTools type: $type")
    }.distinct()
}

private const val ENABLED_SKILLS_MAX_ITEMS = 512
private const val SKILL_NAME_MAX_CHARS = 256

/**
 * `enabledSkills` by field presence: absent → null (keep the stored set), `[]` clears.
 * Must be an array of non-blank strings; names that no longer exist are dropped by the caller.
 */
internal fun parseEnabledSkillsField(rawBody: JsonObject?): Set<String>? {
    if (rawBody == null || !rawBody.containsKey("enabledSkills")) return null
    val raw = rawBody["enabledSkills"] as? JsonArray
        ?: throw BadRequestException("enabledSkills must be an array")
    if (raw.size > ENABLED_SKILLS_MAX_ITEMS) {
        throw BadRequestException("enabledSkills must contain at most $ENABLED_SKILLS_MAX_ITEMS items")
    }
    return raw.mapTo(LinkedHashSet()) { element ->
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() && it.length <= SKILL_NAME_MAX_CHARS }
            ?: throw BadRequestException("enabledSkills entries must be non-empty strings")
    }
}

internal val PROMPT_COORDINATION_KEYS: Set<String> = setOf(
    "promptBaseEntries",
    "promptBaseOrderIds",
    "deletedPromptEntryIds",
    "promptBaseEnabled",
    "distillLiteralUpdates",
)

private val ASSISTANT_PROTECTED_KEYS: Set<String> = setOf(
    "collaboration",
    "subagents",
    "defaultGenericSubagentEnabled",
    "distillEntrySources",
    "distillDeletedSources",
    "distillLiterals",
    "distillFollowing",
) + PROMPT_COORDINATION_KEYS

internal data class PromptPresetSyncOptions(
    /** Frozen entry snapshots at first edit (`null` value = newly created locally; `null` map = legacy whole-payload mode). */
    val baseEntries: Map<String, PromptEntry?>? = null,
    /** Frozen global `prompt_order` identifier list at first explicit reorder/insertion. */
    val baseOrderIds: List<String>? = null,
    /** Entry identifiers explicitly deleted by the user. */
    val deletedEntryIds: Set<String> = emptySet(),
    /** Optional frozen enabled flags in global order (`entryId -> Boolean?`). */
    val baseEnabled: Map<String, Boolean?>? = null,
) {
    val hasCoordination: Boolean
        get() = baseEntries != null || baseOrderIds != null || deletedEntryIds.isNotEmpty() || baseEnabled != null
}

internal enum class PromptConflictKind(val wire: String) {
    MODIFIED_ELSEWHERE("modified_elsewhere"),
    DELETED_ELSEWHERE("deleted_elsewhere"),
    MODIFIED_BEFORE_DELETE("modified_before_delete"),
    STALE_OVERWRITE("stale_overwrite"),
}

internal data class PromptEntryConflictInfo(
    val entryId: String,
    val kind: PromptConflictKind,
    val entryName: String,
    val isDistillEntry: Boolean,
    val baseEntry: PromptEntry? = null,
    val baseEnabled: Boolean? = null,
    val currentEntry: PromptEntry? = null,
    val currentEnabled: Boolean? = null,
    val incomingEntry: PromptEntry? = null,
    val incomingEnabled: Boolean? = null,
)

internal data class PromptPresetMergeResult(
    val preset: PromptPreset,
    val explicitlyDeletedIds: Set<String>,
    val conflicts: List<PromptEntryConflictInfo>,
)

internal data class AssistantMergeResult(
    val assistant: Assistant,
    val explicitlyDeletedIds: Set<String>,
    val promptConflicts: List<PromptEntryConflictInfo>,
    val literalConflicts: List<DistillLiteralConflict>,
)

internal fun parsePromptPresetSyncOptions(
    request: JsonObject,
    changes: JsonObject = request,
): PromptPresetSyncOptions {
    fun rawField(key: String): JsonElement? = request[key] ?: changes[key]

    val baseEntries: Map<String, PromptEntry?>? = rawField("promptBaseEntries")?.takeUnless { it is JsonNull }?.let { raw ->
        val obj = raw as? JsonObject ?: throw BadRequestException("promptBaseEntries must be an object")
        val map = LinkedHashMap<String, PromptEntry?>(obj.size)
        for ((key, value) in obj) {
            if (key.isBlank()) throw BadRequestException("promptBaseEntries keys must not be blank")
            map[key] = when (value) {
                JsonNull -> null
                is JsonObject -> {
                    val decoded = PromptEntry.fromJson(value)
                    when {
                        decoded.identifier.isBlank() -> decoded.copy(identifier = key)
                        decoded.identifier != key -> throw BadRequestException("promptBaseEntries[$key].identifier mismatch")
                        else -> decoded
                    }
                }
                else -> throw BadRequestException("promptBaseEntries values must be objects or null")
            }
        }
        map
    }

    val baseOrderIds: List<String>? = rawField("promptBaseOrderIds")?.takeUnless { it is JsonNull }?.let { raw ->
        val arr = raw as? JsonArray ?: throw BadRequestException("promptBaseOrderIds must be an array")
        arr.map { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw BadRequestException("promptBaseOrderIds entries must be strings")
        }
    }

    val deletedEntryIds: Set<String> = rawField("deletedPromptEntryIds")?.takeUnless { it is JsonNull }?.let { raw ->
        val arr = raw as? JsonArray ?: throw BadRequestException("deletedPromptEntryIds must be an array")
        arr.mapTo(LinkedHashSet()) { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                ?: throw BadRequestException("deletedPromptEntryIds entries must be non-empty strings")
        }
    } ?: emptySet()

    val baseEnabled: Map<String, Boolean?>? = rawField("promptBaseEnabled")?.takeUnless { it is JsonNull }?.let { raw ->
        val obj = raw as? JsonObject ?: throw BadRequestException("promptBaseEnabled must be an object")
        val map = LinkedHashMap<String, Boolean?>(obj.size)
        for ((key, value) in obj) {
            if (key.isBlank()) throw BadRequestException("promptBaseEnabled keys must not be blank")
            map[key] = when (value) {
                JsonNull -> null
                is JsonPrimitive -> value.takeIf { !it.isString }?.booleanOrNull
                    ?: throw BadRequestException("promptBaseEnabled values must be booleans or null")
                else -> throw BadRequestException("promptBaseEnabled values must be booleans or null")
            }
        }
        map
    }

    return PromptPresetSyncOptions(
        baseEntries = baseEntries,
        baseOrderIds = baseOrderIds,
        deletedEntryIds = deletedEntryIds,
        baseEnabled = baseEnabled,
    )
}

internal fun parseDistillLiteralUpdates(
    request: JsonObject,
    changes: JsonObject = request,
): List<DistillLiteralUpdate> {
    val raw = (request["distillLiteralUpdates"] ?: changes["distillLiteralUpdates"])
        ?.takeUnless { it is JsonNull }
        ?: return emptyList()
    val arr = raw as? JsonArray ?: throw BadRequestException("distillLiteralUpdates must be an array")
    val seen = HashSet<String>(arr.size)
    return arr.map { element ->
        val obj = element as? JsonObject ?: throw BadRequestException("distillLiteralUpdates entries must be objects")
        val entryId = (obj["entryId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
            ?: throw BadRequestException("distillLiteralUpdates[].entryId must be a non-empty string")
        if (!seen.add(entryId)) {
            throw BadRequestException("Duplicate entryId in distillLiteralUpdates: $entryId")
        }
        val expectedLiteral = (obj["expectedLiteral"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
            ?: throw BadRequestException("distillLiteralUpdates[].expectedLiteral must be a boolean")
        val literal = (obj["literal"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
            ?: throw BadRequestException("distillLiteralUpdates[].literal must be a boolean")
        DistillLiteralUpdate(
            entryId = entryId,
            expectedLiteral = expectedLiteral,
            literal = literal,
        )
    }
}

internal fun buildAssistantConflictResponse(
    projectedAssistant: JsonObject,
    committed: Boolean,
    promptConflicts: List<PromptEntryConflictInfo>,
    literalConflicts: List<DistillLiteralConflict>,
): JsonObject {
    val errorCode = if (promptConflicts.isNotEmpty()) "PROMPT_CONFLICT" else "DISTILL_LITERAL_CONFLICT"
    val message = if (promptConflicts.isNotEmpty()) {
        "Prompt entries changed concurrently"
    } else {
        "Distill literal flags changed concurrently"
    }
    return buildJsonObject {
        put("error", message)
        put("code", HttpStatusCode.Conflict.value)
        put("errorCode", errorCode)
        put("committed", committed)
        put("assistant", projectedAssistant)
        if (promptConflicts.isNotEmpty()) {
            put(
                "promptConflicts",
                JsonArray(
                    promptConflicts.map { conflict ->
                        buildJsonObject {
                            put("entryId", conflict.entryId)
                            put("kind", conflict.kind.wire)
                            put("entryName", conflict.entryName)
                            put("isDistillEntry", conflict.isDistillEntry)
                            put("baseEntry", conflict.baseEntry?.toJson() ?: JsonNull)
                            put("baseEnabled", conflict.baseEnabled?.let(::JsonPrimitive) ?: JsonNull)
                            put("currentEntry", conflict.currentEntry?.toJson() ?: JsonNull)
                            put("currentEnabled", conflict.currentEnabled?.let(::JsonPrimitive) ?: JsonNull)
                            put("incomingEntry", conflict.incomingEntry?.toJson() ?: JsonNull)
                            put("incomingEnabled", conflict.incomingEnabled?.let(::JsonPrimitive) ?: JsonNull)
                        }
                    },
                ),
            )
        }
        if (literalConflicts.isNotEmpty()) {
            put(
                "literalConflicts",
                JsonArray(
                    literalConflicts.map { conflict ->
                        buildJsonObject {
                            put("entryId", conflict.entryId)
                            put("expectedLiteral", conflict.expectedLiteral)
                            put("actualLiteral", conflict.actualLiteral?.let(::JsonPrimitive) ?: JsonNull)
                            put("entryExists", conflict.entryExists)
                            put("isDistillEntry", conflict.isDistillEntry)
                        }
                    },
                ),
            )
        }
    }
}

/**
 * Shared PUT /assistants/{id} body decoding: presence-aware `localTools`
 * extraction plus the Assistant decode, with every decode/validation failure
 * mapped to [BadRequestException] (400) so malformed payloads never reach the
 * generic 500 handler.
 *
 * `kotlinx.serialization.SerializationException` extends
 * `IllegalArgumentException` (verified on kotlinx-serialization 1.11.0), so
 * JsonDecodingException / MissingFieldException thrown by
 * `decodeFromJsonElement` are already covered — do NOT widen this catch to
 * Throwable, and keep CancellationException-style control flow untouched
 * upstream.
 *
 * @return the decoded incoming Assistant and the parsed localTools override
 *         (null when the key was absent → caller keeps `existing.localTools`).
 */
internal fun parseAssistantUpdate(
    rawBody: JsonObject,
): Pair<Assistant, List<LocalToolOption>?> {
    val localTools = parseLocalToolsField(rawBody)
    val incoming = try {
        // Collaboration, file grants and distill provenance/literal maps have their own dedicated boundaries.
        JsonInstant.decodeFromJsonElement(
            Assistant.serializer(),
            JsonObject(rawBody.filterKeys { it !in ASSISTANT_PROTECTED_KEYS }),
        )
    } catch (e: IllegalArgumentException) {
        throw BadRequestException("Invalid assistant payload")
    }
    return incoming to localTools
}

/**
 * @param presentKeys top-level keys of the raw PUT body; `systemPromptMode` /
 *        `promptSections` absent from it keep the stored value (older clients
 *        must not reset the prompt mode or drop sections). null = all present.
 */
/** [assistants] with [id]'s enabled skills replaced; null when the assistant is gone. */
internal fun withEnabledSkills(assistants: List<Assistant>, id: kotlin.uuid.Uuid, skills: Set<String>): List<Assistant>? {
    if (assistants.none { it.id == id }) return null
    return assistants.map { if (it.id == id) it.copy(enabledSkills = skills) else it }
}

/** `{"workspaceId": "<uuid>" | null}`; the key is required so a typo cannot silently unbind. */
internal fun parseAssistantWorkspaceId(body: kotlinx.serialization.json.JsonObject): Uuid? {
    if ("workspaceId" !in body) throw BadRequestException("Missing workspaceId")
    return when (val raw = body["workspaceId"]) {
        kotlinx.serialization.json.JsonNull -> null
        is kotlinx.serialization.json.JsonPrimitive -> {
            if (!raw.isString) throw BadRequestException("workspaceId must be a string or null")
            runCatching { Uuid.parse(raw.content) }.getOrElse { throw BadRequestException("Invalid workspaceId") }
        }
        else -> throw BadRequestException("workspaceId must be a string or null")
    }
}

/** Parses a JSON array of workspace UUID strings (e.g. `workspaceIds`, `extraWorkspaceIds`, `expectedExtraWorkspaceIds`). */
internal fun parseAssistantWorkspaceUuidList(element: JsonElement?, fieldName: String): List<Uuid> {
    val array = element as? JsonArray ?: throw BadRequestException("$fieldName must be an array")
    return array.map { item ->
        val prim = item as? JsonPrimitive ?: throw BadRequestException("Invalid $fieldName entry")
        if (!prim.isString) throw BadRequestException("Invalid $fieldName entry")
        runCatching { Uuid.parse(prim.content) }.getOrElse { throw BadRequestException("Invalid $fieldName entry") }
    }.distinct()
}

internal fun withWorkspaceId(assistants: List<Assistant>, id: Uuid, workspaceId: Uuid?): List<Assistant>? {
    if (assistants.none { it.id == id }) return null
    return assistants.map { if (it.id == id) it.withWorkspace(workspaceId) else it }
}

private fun PromptEntry.sameContentAndMeta(other: PromptEntry): Boolean =
    identifier == other.identifier &&
        name == other.name &&
        role == other.role &&
        content == other.content &&
        systemPrompt == other.systemPrompt &&
        marker == other.marker &&
        injectionPosition == other.injectionPosition &&
        injectionDepth == other.injectionDepth &&
        injectionOrder == other.injectionOrder &&
        injectionTrigger == other.injectionTrigger &&
        forbidOverrides == other.forbidOverrides &&
        extra == other.extra

private fun PromptEntry.displayNameFallback(other: PromptEntry?): String =
    name?.trim()?.takeIf { it.isNotEmpty() }
        ?: other?.name?.trim()?.takeIf { it.isNotEmpty() }
        ?: identifier

private fun PromptPreset.effectiveGlobalOrder(): List<PromptOrderEntry> {
    val globalId = PromptPreset.GLOBAL_ORDER_ID.toString()
    val explicit = promptOrder.firstOrNull { it.characterIdString == globalId }?.order
    if (!explicit.isNullOrEmpty()) return explicit
    return layout().entries.map { PromptOrderEntry(it.identifier, it.enabled) }
}

private fun reconcileOrderWithNeighbors(
    primaryOrder: List<String>,
    anchorOrder: List<String>,
    survivingIds: Set<String>,
    baseOrderIds: Set<String>,
): List<String> {
    val result = primaryOrder.filter { it in survivingIds }.distinct().toMutableList()
    val seen = result.toHashSet()
    for (i in anchorOrder.indices) {
        val id = anchorOrder[i]
        if (id !in survivingIds || id in seen) continue
        if (id in baseOrderIds) {
            result.add(id)
            seen += id
            continue
        }
        var inserted = false
        for (nextIdx in (i + 1) until anchorOrder.size) {
            val pos = result.indexOf(anchorOrder[nextIdx])
            if (pos >= 0) {
                result.add(pos, id)
                inserted = true
                break
            }
        }
        if (!inserted) {
            for (prevIdx in (i - 1) downTo 0) {
                val pos = result.indexOf(anchorOrder[prevIdx])
                if (pos >= 0) {
                    result.add(pos + 1, id)
                    inserted = true
                    break
                }
            }
        }
        if (!inserted) result.add(id)
        seen += id
    }
    return result
}

private fun insertUsingAnchorOrder(
    result: MutableList<String>,
    id: String,
    anchorOrder: List<String>,
    fallbackPreset: PromptPreset,
) {
    val idx = anchorOrder.indexOf(id)
    if (idx >= 0) {
        for (nextIdx in (idx + 1) until anchorOrder.size) {
            val pos = result.indexOf(anchorOrder[nextIdx])
            if (pos >= 0) {
                result.add(pos, id)
                return
            }
        }
        for (prevIdx in (idx - 1) downTo 0) {
            val pos = result.indexOf(anchorOrder[prevIdx])
            if (pos >= 0) {
                result.add(pos + 1, id)
                return
            }
        }
    }
    val defaultAnchor = fallbackPreset.defaultPromptInsertBeforeIdentifier()
    val pos = if (defaultAnchor != null) result.indexOf(defaultAnchor) else -1
    if (pos >= 0) result.add(pos, id) else result.add(id)
}

/**
 * 提示词预设按「提示词、顺序、选项、助手作用域正则」四块合并，预设里其余的字段（导入时带进来的采样参数等）保留最新值。
 * 无文风条目且未携带并发基线时沿用整块替换；存在文风条目或增量基线时，逐项保留未涉及的最新文风条目及顺序，
 * 旧整包缺项不算删除，过期覆盖或并发冲突保留最新条目并回传双方供对照，普通条目原有语义不变。
 */
internal fun mergePromptPreset(existing: PromptPreset, incoming: PromptPreset): PromptPreset =
    mergePromptPreset(existing, incoming, distillEntryIds = emptySet()).preset

internal fun mergePromptPreset(
    existing: PromptPreset,
    incoming: PromptPreset,
    distillEntryIds: Set<String>,
    sync: PromptPresetSyncOptions = PromptPresetSyncOptions(),
    deletedDistillEntryIds: Set<String> = emptySet(),
): PromptPresetMergeResult {
    if (distillEntryIds.isEmpty() && !sync.hasCoordination) {
        return PromptPresetMergeResult(
            preset = existing.copy(
                prompts = incoming.prompts,
                promptOrder = incoming.promptOrder,
                options = incoming.options,
            ).withRegexScripts(incoming.regexScripts),
            explicitlyDeletedIds = emptySet(),
            conflicts = emptyList(),
        )
    }

    val globalId = PromptPreset.GLOBAL_ORDER_ID.toString()
    val existingPrompts = LinkedHashMap<String, PromptEntry>()
    for (entry in existing.prompts) existingPrompts.putIfAbsent(entry.identifier, entry)
    val incomingPrompts = LinkedHashMap<String, PromptEntry>()
    for (entry in incoming.prompts) incomingPrompts.putIfAbsent(entry.identifier, entry)

    val existingGlobalOrder = existing.effectiveGlobalOrder()
    val incomingGlobalOrder = incoming.effectiveGlobalOrder()
    val existingOrderById = LinkedHashMap<String, PromptOrderEntry>()
    for (item in existingGlobalOrder) existingOrderById.putIfAbsent(item.identifier, item)
    val incomingOrderById = LinkedHashMap<String, PromptOrderEntry>()
    for (item in incomingGlobalOrder) incomingOrderById.putIfAbsent(item.identifier, item)

    val existingEnabledById = existingOrderById.mapValues { it.value.enabled == true }
    val incomingEnabledById = incomingOrderById.mapValues { it.value.enabled == true }

    val conflicts = ArrayList<PromptEntryConflictInfo>()
    val explicitlyDeletedIds = LinkedHashSet<String>()
    val finalPromptsById = LinkedHashMap<String, PromptEntry>()
    val finalEnabledById = LinkedHashMap<String, Boolean>()
    val addedIds = LinkedHashSet<String>()

    // Order-only saves from incremental editors omit promptBaseEntries when no entry body changed.
    val incrementalEntries = sync.baseEntries != null || (sync.baseOrderIds != null && sync.deletedEntryIds.isEmpty())

    if (incrementalEntries) {
        val baseEntries = sync.baseEntries ?: emptyMap()
        val baseEnabledMap = sync.baseEnabled ?: emptyMap()

        for ((id, currentEntry) in existingPrompts) {
            val currentEnabled = existingEnabledById[id] ?: true
            val isDistill = id in distillEntryIds

            if (id in sync.deletedEntryIds) {
                if (currentEntry.marker == true) {
                    finalPromptsById[id] = currentEntry
                    finalEnabledById[id] = currentEnabled
                    continue
                }
                val baseEntry = baseEntries[id]
                val baseEnabled = baseEnabledMap[id]
                val entryModified = baseEntry != null && !currentEntry.sameContentAndMeta(baseEntry)
                val enabledModified = baseEnabled != null && currentEnabled != baseEnabled
                if (entryModified || enabledModified) {
                    finalPromptsById[id] = currentEntry
                    finalEnabledById[id] = currentEnabled
                    conflicts += PromptEntryConflictInfo(
                        entryId = id,
                        kind = PromptConflictKind.MODIFIED_BEFORE_DELETE,
                        entryName = currentEntry.displayNameFallback(baseEntry),
                        isDistillEntry = isDistill,
                        baseEntry = baseEntry,
                        baseEnabled = baseEnabled,
                        currentEntry = currentEntry,
                        currentEnabled = currentEnabled,
                        incomingEntry = null,
                        incomingEnabled = null,
                    )
                } else {
                    explicitlyDeletedIds += id
                }
                continue
            }

            if (id !in baseEntries) {
                finalPromptsById[id] = currentEntry
                finalEnabledById[id] = currentEnabled
                continue
            }

            val baseEntry = baseEntries[id]
            val incomingEntry = incomingPrompts[id]
            val incomingEnabled = incomingEnabledById[id] ?: currentEnabled
            if (incomingEntry == null) {
                finalPromptsById[id] = currentEntry
                finalEnabledById[id] = currentEnabled
                continue
            }

            if (currentEntry.sameContentAndMeta(incomingEntry) && currentEnabled == incomingEnabled) {
                finalPromptsById[id] = currentEntry
                finalEnabledById[id] = currentEnabled
                continue
            }

            if (baseEntry == null) {
                finalPromptsById[id] = currentEntry
                finalEnabledById[id] = currentEnabled
                conflicts += PromptEntryConflictInfo(
                    entryId = id,
                    kind = PromptConflictKind.MODIFIED_ELSEWHERE,
                    entryName = currentEntry.displayNameFallback(incomingEntry),
                    isDistillEntry = isDistill,
                    baseEntry = null,
                    baseEnabled = null,
                    currentEntry = currentEntry,
                    currentEnabled = currentEnabled,
                    incomingEntry = incomingEntry,
                    incomingEnabled = incomingEnabled,
                )
                continue
            }

            val baseEnabled = baseEnabledMap[id]
            val entryMatchesBase = currentEntry.sameContentAndMeta(baseEntry)
            val enabledMatchesBase = baseEnabled == null || currentEnabled == baseEnabled
            if (entryMatchesBase && enabledMatchesBase) {
                finalPromptsById[id] = incomingEntry
                finalEnabledById[id] = incomingEnabled
            } else {
                finalPromptsById[id] = currentEntry
                finalEnabledById[id] = currentEnabled
                conflicts += PromptEntryConflictInfo(
                    entryId = id,
                    kind = PromptConflictKind.MODIFIED_ELSEWHERE,
                    entryName = currentEntry.displayNameFallback(incomingEntry),
                    isDistillEntry = isDistill,
                    baseEntry = baseEntry,
                    baseEnabled = baseEnabled,
                    currentEntry = currentEntry,
                    currentEnabled = currentEnabled,
                    incomingEntry = incomingEntry,
                    incomingEnabled = incomingEnabled,
                )
            }
        }

        for ((id, baseEntry) in baseEntries) {
            if (id in existingPrompts || id in sync.deletedEntryIds) continue
            val incomingEntry = incomingPrompts[id] ?: continue
            val incomingEnabled = incomingEnabledById[id] ?: true
            if (baseEntry == null) {
                finalPromptsById[id] = incomingEntry
                finalEnabledById[id] = incomingEnabled
                addedIds += id
            } else {
                conflicts += PromptEntryConflictInfo(
                    entryId = id,
                    kind = PromptConflictKind.DELETED_ELSEWHERE,
                    entryName = incomingEntry.displayNameFallback(baseEntry),
                    isDistillEntry = id in distillEntryIds || id in deletedDistillEntryIds,
                    baseEntry = baseEntry,
                    baseEnabled = baseEnabledMap[id],
                    currentEntry = null,
                    currentEnabled = null,
                    incomingEntry = incomingEntry,
                    incomingEnabled = incomingEnabled,
                )
            }
        }
    } else {
        for ((id, incomingEntry) in incomingPrompts) {
            val currentEntry = existingPrompts[id]
            if (id in sync.deletedEntryIds) {
                if (currentEntry?.marker == true) {
                    finalPromptsById[id] = currentEntry
                    finalEnabledById[id] = existingEnabledById[id] ?: true
                } else if (currentEntry != null) {
                    explicitlyDeletedIds += id
                }
                continue
            }
            val incomingEnabled = incomingEnabledById[id] ?: (existingEnabledById[id] ?: true)
            if (id in distillEntryIds && currentEntry != null) {
                val currentEnabled = existingEnabledById[id] ?: true
                if (currentEntry.sameContentAndMeta(incomingEntry) && currentEnabled == incomingEnabled) {
                    finalPromptsById[id] = currentEntry
                    finalEnabledById[id] = currentEnabled
                } else {
                    finalPromptsById[id] = currentEntry
                    finalEnabledById[id] = currentEnabled
                    conflicts += PromptEntryConflictInfo(
                        entryId = id,
                        kind = PromptConflictKind.STALE_OVERWRITE,
                        entryName = currentEntry.displayNameFallback(incomingEntry),
                        isDistillEntry = true,
                        baseEntry = null,
                        baseEnabled = null,
                        currentEntry = currentEntry,
                        currentEnabled = currentEnabled,
                        incomingEntry = incomingEntry,
                        incomingEnabled = incomingEnabled,
                    )
                }
            } else {
                finalPromptsById[id] = incomingEntry
                finalEnabledById[id] = incomingEnabled
                if (currentEntry == null) addedIds += id
            }
        }

        for ((id, currentEntry) in existingPrompts) {
            if (id in finalPromptsById) continue
            if (id in sync.deletedEntryIds) {
                if (currentEntry.marker == true) {
                    finalPromptsById[id] = currentEntry
                    finalEnabledById[id] = existingEnabledById[id] ?: true
                } else {
                    explicitlyDeletedIds += id
                }
                continue
            }
            if (id in distillEntryIds) {
                finalPromptsById[id] = currentEntry
                finalEnabledById[id] = existingEnabledById[id] ?: true
            }
        }
    }

    val survivingIds = finalPromptsById.keys
    val existingOrderIds = existingGlobalOrder.map { it.identifier }
    val incomingOrderIds = incomingGlobalOrder.map { it.identifier }

    val mergedOrderIds: List<String> = when {
        sync.baseOrderIds != null -> reconcileOrderWithNeighbors(
            primaryOrder = incomingOrderIds,
            anchorOrder = existingOrderIds,
            survivingIds = survivingIds,
            baseOrderIds = sync.baseOrderIds.toSet(),
        )
        incrementalEntries -> {
            val result = existingOrderIds.filter { it in survivingIds }.distinct().toMutableList()
            val seen = result.toHashSet()
            val toInsert = incomingOrderIds.filter { it in addedIds && it in survivingIds && it !in seen }.distinct() +
                addedIds.filter { it in survivingIds && it !in seen && it !in incomingOrderIds }
            for (id in toInsert) {
                if (id in seen) continue
                insertUsingAnchorOrder(result, id, incomingOrderIds, existing)
                seen += id
            }
            result
        }
        else -> reconcileOrderWithNeighbors(
            primaryOrder = incomingOrderIds,
            anchorOrder = existingOrderIds,
            survivingIds = survivingIds,
            baseOrderIds = emptySet(),
        )
    }

    val mergedGlobalOrderEntries = mergedOrderIds.map { id ->
        val template = existingOrderById[id] ?: incomingOrderById[id]
        val enabled = finalEnabledById[id] ?: true
        template?.copy(identifier = id, enabled = enabled) ?: PromptOrderEntry(id, enabled)
    }

    val baseOrderSource = if (incrementalEntries) existing.promptOrder else incoming.promptOrder
    val strayOrderEntries = baseOrderSource
        .firstOrNull { it.characterIdString == globalId }
        ?.order
        .orEmpty()
        .filter { it.identifier !in existingPrompts && it.identifier !in incomingPrompts && it.identifier !in explicitlyDeletedIds }
    val finalGlobalOrder = mergedGlobalOrderEntries + strayOrderEntries
    val hasGlobalList = baseOrderSource.any { it.characterIdString == globalId }
    val mergedPromptOrder = if (hasGlobalList) {
        baseOrderSource.map { list ->
            if (list.characterIdString == globalId) {
                list.copy(order = finalGlobalOrder)
            } else {
                list.copy(order = list.order.filter { it.identifier !in explicitlyDeletedIds })
            }
        }
    } else {
        baseOrderSource.map { list ->
            list.copy(order = list.order.filter { it.identifier !in explicitlyDeletedIds })
        } + PromptOrderList(JsonPrimitive(PromptPreset.GLOBAL_ORDER_ID), finalGlobalOrder)
    }

    return PromptPresetMergeResult(
        preset = existing.copy(
            prompts = finalPromptsById.values.toList(),
            promptOrder = mergedPromptOrder,
            options = incoming.options,
        ).withRegexScripts(incoming.regexScripts),
        explicitlyDeletedIds = explicitlyDeletedIds,
        conflicts = conflicts,
    )
}

/**
 * 全量保存时模板选择按请求里有没有这个键决定：带了键就用请求的值（显式 null = 跟随全局），
 * 没带就保留 [latest]（事务里的当前值），不盖掉期间单字段接口写入的选择。
 */
internal fun withPromptTemplateChoice(merged: Assistant, incoming: Assistant, latest: Assistant, presentKeys: Set<String>): Assistant =
    merged.copy(promptTemplateId = if ("promptTemplateId" in presentKeys) incoming.promptTemplateId else latest.promptTemplateId)

internal fun mergeAssistant(
    existing: Assistant,
    incoming: Assistant,
    localTools: List<LocalToolOption>? = null,
    presentKeys: Set<String>? = null,
    enabledSkills: Set<String>? = null,
    // PATCH lists only additions in incoming. A null removed means the original full PUT contract.
    removed: Assistant? = null,
): Assistant = mergeAssistantWithCoordination(
    existing = existing,
    incoming = incoming,
    localTools = localTools,
    presentKeys = presentKeys,
    enabledSkills = enabledSkills,
    removed = removed,
).assistant

internal fun mergeAssistantWithCoordination(
    existing: Assistant,
    incoming: Assistant,
    localTools: List<LocalToolOption>? = null,
    presentKeys: Set<String>? = null,
    enabledSkills: Set<String>? = null,
    // PATCH lists only additions in incoming. A null removed means the original full PUT contract.
    removed: Assistant? = null,
    promptSync: PromptPresetSyncOptions = PromptPresetSyncOptions(),
    distillLiteralUpdates: List<DistillLiteralUpdate> = emptyList(),
): AssistantMergeResult {
    fun present(key: String) = presentKeys == null || key in presentKeys
    fun update(key: String) = removed == null || present(key)
    fun <T> selection(current: Set<T>, added: Set<T>, deleted: Set<T>): Set<T> =
        if (added.isEmpty() && deleted.isEmpty()) current else (current - deleted) + added
    fun <T> listSelection(current: List<T>, added: List<T>, deleted: List<T>): List<T> =
        if (added.isEmpty() && deleted.isEmpty()) current else (current - deleted.toSet()) + (added - current.toSet())

    val deletedDistillIds = existing.distillDeletedSources.values.mapNotNullTo(HashSet()) { it.entryId }
    val promptMerge = when {
        present("promptPreset") -> mergePromptPreset(
            existing = existing.promptPreset,
            incoming = incoming.promptPreset,
            distillEntryIds = existing.distillEntrySources.keys,
            sync = promptSync,
            deletedDistillEntryIds = deletedDistillIds,
        )
        promptSync.deletedEntryIds.isNotEmpty() -> mergePromptPreset(
            existing = existing.promptPreset,
            incoming = existing.promptPreset,
            distillEntryIds = existing.distillEntrySources.keys,
            sync = promptSync,
            deletedDistillEntryIds = deletedDistillIds,
        )
        else -> PromptPresetMergeResult(existing.promptPreset, emptySet(), emptyList())
    }

    val withWorkspaces = when {
        present("extraWorkspaceIds") -> {
            val primary = if (present("workspaceId")) incoming.workspaceId else existing.workspaceId
            val extras = if (removed == null) incoming.extraWorkspaceIds
                else listSelection(existing.extraWorkspaceIds, incoming.extraWorkspaceIds, removed.extraWorkspaceIds)
            existing.withWorkspaceIds(listOfNotNull(primary) + extras)
        }
        present("workspaceId") -> existing.withWorkspace(incoming.workspaceId)
        else -> existing
    }
    var merged = withWorkspaces.copy(
        localTools = if (removed == null) localTools ?: existing.localTools
            else listSelection(existing.localTools, localTools.orEmpty(), removed.localTools),
        followContextEdits = if (present("followContextEdits")) incoming.followContextEdits else existing.followContextEdits,
        enabledSkills = if (removed == null) enabledSkills ?: existing.enabledSkills
            else selection(existing.enabledSkills, enabledSkills.orEmpty(), removed.enabledSkills),
        name = if (update("name")) incoming.name else existing.name,
        // 旧版网页不带这个键时保持原样
        enabled = if (present("enabled")) incoming.enabled else existing.enabled,
        tags = if (removed == null) incoming.tags
            else listSelection(existing.tags, incoming.tags, removed.tags),
        chatModelId = if (present("chatModelId")) incoming.chatModelId else existing.chatModelId,
        chatCliEffort = when {
            present("chatCliEffort") -> incoming.chatCliEffort
            present("chatModelId") && incoming.chatModelId != existing.chatModelId -> null
            else -> existing.chatCliEffort
        },
        temperature = if (update("temperature")) incoming.temperature else existing.temperature,
        topP = if (update("topP")) incoming.topP else existing.topP,
        contextMessageLimit = if (update("contextMessageLimit")) incoming.contextMessageLimit else existing.contextMessageLimit,
        streamOutput = if (update("streamOutput")) incoming.streamOutput else existing.streamOutput,
        reasoningLevel = if (update("reasoningLevel")) incoming.reasoningLevel else existing.reasoningLevel,
        maxTokens = if (update("maxTokens")) incoming.maxTokens else existing.maxTokens,
        messageTemplate = if (update("messageTemplate")) incoming.messageTemplate else existing.messageTemplate,
        allowConversationSystemPrompt = if (update("allowConversationSystemPrompt")) incoming.allowConversationSystemPrompt else existing.allowConversationSystemPrompt,
        allowConversationPromptInjection = if (update("allowConversationPromptInjection")) incoming.allowConversationPromptInjection else existing.allowConversationPromptInjection,
        // 旧版网页不带这个键，不能拿默认值（关）盖掉
        tavernMode = if (present("tavernMode")) incoming.tavernMode else existing.tavernMode,
        tavernScriptsEnabled = if (present("tavernScriptsEnabled")) incoming.tavernScriptsEnabled else existing.tavernScriptsEnabled,
        enableMessageTitle = if (present("enableMessageTitle")) incoming.enableMessageTitle else existing.enableMessageTitle,
        mcpServers = if (removed == null) incoming.mcpServers
            else selection(existing.mcpServers, incoming.mcpServers, removed.mcpServers),
        lorebookIds = if (removed == null) incoming.lorebookIds
            else selection(existing.lorebookIds, incoming.lorebookIds, removed.lorebookIds),
        // 旧版网页不带这个键，不能拿默认值清掉选好的骰子
        diceIds = when {
            removed != null -> selection(existing.diceIds, incoming.diceIds, removed.diceIds)
            present("diceIds") -> incoming.diceIds
            else -> existing.diceIds
        },
        quickMessageIds = if (removed == null) incoming.quickMessageIds
            else selection(existing.quickMessageIds, incoming.quickMessageIds, removed.quickMessageIds),
        enableWebSearch = if (update("enableWebSearch")) incoming.enableWebSearch else existing.enableWebSearch,
        useAssistantAvatar = if (update("useAssistantAvatar")) incoming.useAssistantAvatar else existing.useAssistantAvatar,
        enableMemory = if (update("enableMemory")) incoming.enableMemory else existing.enableMemory,
        useGlobalMemory = if (update("useGlobalMemory")) incoming.useGlobalMemory else existing.useGlobalMemory,
        // 旧版网页不带这个键，不能拿默认值覆盖用户关掉的设置
        autoConsolidateMemory = if (present("autoConsolidateMemory")) incoming.autoConsolidateMemory else existing.autoConsolidateMemory,
        enableRecentChatsReference = if (update("enableRecentChatsReference")) incoming.enableRecentChatsReference else existing.enableRecentChatsReference,
        enableTimeReminder = if (update("enableTimeReminder")) incoming.enableTimeReminder else existing.enableTimeReminder,
        timeReminderIntervalMinutes = if (update("timeReminderIntervalMinutes")) incoming.timeReminderIntervalMinutes else existing.timeReminderIntervalMinutes,
        // 提示词预设和提示词库引用：请求里没有这两个键（旧页面）就保持原样，不拿默认值盖掉
        libraryEntryIds = when {
            removed != null -> selection(existing.libraryEntryIds, incoming.libraryEntryIds, removed.libraryEntryIds)
            present("libraryEntryIds") -> incoming.libraryEntryIds
            else -> existing.libraryEntryIds
        },
        promptPreset = promptMerge.preset,
        // 采样参数：键不在请求里就保持原样（旧页面不带），在则按请求（null = 不发送）
        topK = if (present("topK")) incoming.topK else existing.topK,
        frequencyPenalty = if (present("frequencyPenalty")) incoming.frequencyPenalty else existing.frequencyPenalty,
        presencePenalty = if (present("presencePenalty")) incoming.presencePenalty else existing.presencePenalty,
        repetitionPenalty = if (present("repetitionPenalty")) incoming.repetitionPenalty else existing.repetitionPenalty,
        minP = if (present("minP")) incoming.minP else existing.minP,
        topA = if (present("topA")) incoming.topA else existing.topA,
        seed = if (present("seed")) incoming.seed else existing.seed,
        // 双栏卡片展示字段：网页端不带这两个键时保留 App 原值
        cardNote = if (present("cardNote")) incoming.cardNote else existing.cardNote,
        cardWide = if (present("cardWide")) incoming.cardWide else existing.cardWide,
    ).preservingDistillMetadataFrom(existing)

    if (promptMerge.explicitlyDeletedIds.isNotEmpty()) {
        merged = merged.recordingDistillEntriesRemoved(promptMerge.explicitlyDeletedIds)
    }

    val literalResult = merged.applyDistillLiteralUpdates(distillLiteralUpdates)
    merged = literalResult.assistant.detachDistillLinks()

    return AssistantMergeResult(
        assistant = merged,
        explicitlyDeletedIds = promptMerge.explicitlyDeletedIds,
        promptConflicts = promptMerge.conflicts,
        literalConflicts = literalResult.conflicts,
    )
}

internal fun validateAssistantWritable(assistant: Assistant, settings: Settings) {
    val tagIds = settings.assistantTags.map { it.id }.toSet()
    if (!tagIds.containsAll(assistant.tags)) {
        throw BadRequestException("tags contains unknown tag id")
    }

    assistant.chatModelId?.let { modelId ->
        if (settings.findModelById(modelId) == null) {
            throw BadRequestException("Unknown chatModelId")
        }
    }

    val mcpIds = settings.mcpServers.map { it.id }.toSet()
    if (!mcpIds.containsAll(assistant.mcpServers)) {
        throw BadRequestException("mcpServers contains unknown server id")
    }

    if (!settings.promptLibraryIds().containsAll(assistant.libraryEntryIds)) {
        throw BadRequestException("libraryEntryIds contains unknown prompt entry id")
    }

    val lorebookIds = settings.lorebooks.map { it.id }.toSet()
    if (!lorebookIds.containsAll(assistant.lorebookIds)) {
        throw BadRequestException("lorebookIds contains unknown lorebook id")
    }

    if (!settings.dice.map { it.id }.toSet().containsAll(assistant.diceIds)) {
        throw BadRequestException("diceIds contains unknown dice id")
    }

    val quickMessageIds = settings.quickMessages.map { it.id }.toSet()
    if (!quickMessageIds.containsAll(assistant.quickMessageIds)) {
        throw BadRequestException("quickMessageIds contains unknown quick message id")
    }

    assistant.temperature?.let { temperature ->
        if (temperature !in 0f..2f) {
            throw BadRequestException("temperature must be 0-2")
        }
    }
    assistant.topP?.let { topP ->
        if (topP !in 0f..1f) {
            throw BadRequestException("topP must be 0-1")
        }
    }
    assistant.topK?.let { if (it !in 1..100_000) throw BadRequestException("topK must be 1-100000") }
    assistant.frequencyPenalty?.let { if (it !in -2f..2f) throw BadRequestException("frequencyPenalty must be -2 to 2") }
    assistant.presencePenalty?.let { if (it !in -2f..2f) throw BadRequestException("presencePenalty must be -2 to 2") }
    assistant.repetitionPenalty?.let { if (it !in 0.01f..3f) throw BadRequestException("repetitionPenalty must be 0.01-3") }
    assistant.minP?.let { if (it !in 0f..1f) throw BadRequestException("minP must be 0-1") }
    assistant.topA?.let { if (it !in 0f..1f) throw BadRequestException("topA must be 0-1") }
    assistant.seed?.let { if (it < 0) throw BadRequestException("seed must be >= 0") }
    if (assistant.contextMessageLimit < 0) {
        throw BadRequestException("contextMessageLimit must be >= 0")
    }
    assistant.maxTokens?.let { maxTokens ->
        if (maxTokens <= 0) {
            throw BadRequestException("maxTokens must be > 0")
        }
    }
    if (assistant.timeReminderIntervalMinutes < 1) {
        throw BadRequestException("timeReminderIntervalMinutes must be >= 1")
    }
    validatePromptPreset(assistant.promptPreset)
}

/** 预设里条目标识符不能为空或重复（顺序按标识符引用条目），正则脚本 id 同理。 */
internal fun validatePromptPreset(preset: PromptPreset) {
    val ids = preset.prompts.map { it.identifier }
    if (ids.any { it.isBlank() }) throw BadRequestException("promptPreset.prompts[].identifier must not be blank")
    if (ids.distinct().size != ids.size) throw BadRequestException("promptPreset.prompts[].identifier must be unique")
    val scriptIds = preset.regexScripts.map { it.id }
    if (scriptIds.any { it.isBlank() }) throw BadRequestException("regex script id must not be blank")
    if (scriptIds.distinct().size != scriptIds.size) throw BadRequestException("regex script id must be unique")
}

/** One `{name,value}` header slot; null newValue preserves the stored value for that name. */
internal data class HeaderValueDraft(val name: String, val newValue: String?)

/** One `{key,value}` body slot; null newValue preserves the stored value for that key. */
internal data class BodyValueDraft(val key: String, val newValue: JsonElement?)

/** One API key slot in `apiKeys[]`; null [newKey] preserves the stored key for [id]. */
internal data class ApiKeyEntryDraft(
    val id: String,
    val label: String,
    val enabled: Boolean,
    val newKey: String?,
)

/** One Vertex SA slot in `serviceAccounts[]`; null [newPrivateKey] preserves stored privateKey for [id]. */
internal data class VertexServiceAccountDraft(
    val id: String,
    val label: String,
    val projectId: String,
    val serviceAccountEmail: String,
    val location: String,
    val enabled: Boolean,
    val newPrivateKey: String?,
)

/**
 * Presence-aware provider write draft: every credential slot is independently
 * tracked so a projected (secret-free) client round-trip can never clobber a
 * stored apiKey/privateKey/customHeaders value it never saw.
 */
internal data class ProviderUpdateDraft(
    val incoming: ProviderSetting,
    /** null when the key was absent → keep the stored list unchanged. */
    val customHeaders: List<HeaderValueDraft>?,
    /** null when absent → preserve stored apiKey. */
    val apiKey: String?,
    /** null when absent → preserve stored privateKey (Google SA only). */
    val privateKey: String?,
    /** Google switches: null when absent → keep the stored value (see [parseGoogleFlag]). */
    val useInteractionsApi: Boolean?,
    val streamFunctionCallArguments: Boolean?,
    /** null when absent → preserve stored apiKeys list. */
    val apiKeys: List<ApiKeyEntryDraft>? = null,
    /** null when absent (or non-Google) → preserve stored serviceAccounts list. */
    val serviceAccounts: List<VertexServiceAccountDraft>? = null,
    /** null when absent → preserve stored rotationStrategy. */
    val rotationStrategy: CredentialRotationStrategy? = null,
    val namePresent: Boolean = true,
    val enabledPresent: Boolean = true,
)

/** Read a credential slot: absent → preserve; null or ""+valueConfigured → preserve; else literal. */
private fun parseSecretStringField(obj: JsonObject, field: String): String? {
    if (!obj.containsKey(field)) return null
    val raw = obj[field] ?: return null
    if (raw is JsonNull) return null
    val primitive = raw as? JsonPrimitive
        ?: throw BadRequestException("$field must be a string")
    if (!primitive.isString) throw BadRequestException("$field must be a string")
    val configuredFlag = (obj[field + "Configured"] as? JsonPrimitive)?.booleanOrNull == true
    if (configuredFlag && primitive.content.isEmpty()) return null // masked echo → preserve
    return primitive.content
}

/**
 * Read a `{name, value}` credential-pair list.
 * - key absent → null (preserve whole list)
 * - per entry: `value` absent/null or ""+`valueConfigured:true` → preserve that
 *   entry's stored value (matched by name); literal otherwise.
 */
internal fun parseHeaderDraftList(obj: JsonObject, field: String): List<HeaderValueDraft>? {
    if (!obj.containsKey(field)) return null
    val headers = obj[field] as? JsonArray
        ?: throw BadRequestException("$field must be an array")
    return headers.map { element ->
        val entry = element as? JsonObject
            ?: throw BadRequestException("$field entries must be objects")
        val namePrimitive = entry["name"] as? JsonPrimitive
        if (namePrimitive?.isString != true) {
            throw BadRequestException("Header name must be a string")
        }
        val name = namePrimitive.content
        if (name.any { it == '\r' || it == '\n' } ||
            (name.isNotBlank() && !HTTP_HEADER_NAME.matches(name))
        ) {
            throw BadRequestException("Invalid custom header name")
        }
        // Missing value key is malformed (400); explicit null or the
        // `""`+`valueConfigured:true` masked echo means "preserve stored".
        if (!entry.containsKey("value")) {
            throw BadRequestException("Header entries must include a value")
        }
        val valueElement = entry["value"]
        val configuredFlag = (entry["valueConfigured"] as? JsonPrimitive)?.booleanOrNull == true
        val newValue: String? = when {
            valueElement is JsonNull -> null
            else -> {
                val primitive = valueElement as? JsonPrimitive
                if (primitive?.isString != true) {
                    throw BadRequestException("Header value must be a string")
                }
                if (configuredFlag && primitive.content.isEmpty()) null else primitive.content
            }
        }
        if (newValue != null) {
            try {
                // Validate values even for an ignored blank-name draft row. Never
                // echo the exception text: it can contain a credential value.
                okhttp3.Headers.Builder().add("X-Validation", newValue).build()
            } catch (_: IllegalArgumentException) {
                throw BadRequestException("Invalid custom header value")
            }
        }
        HeaderValueDraft(name = name, newValue = newValue)
    }
}

/** Read a `{key, value}` body-override list with the same preserve semantics. */
internal fun parseBodyDraftList(obj: JsonObject, field: String): List<BodyValueDraft>? {
    if (!obj.containsKey(field)) return null
    val entries = obj[field] as? JsonArray
        ?: throw BadRequestException("$field must be an array")
    return entries.map { element ->
        val entry = element as? JsonObject
            ?: throw BadRequestException("$field entries must be objects")
        val keyPrimitive = entry["key"] as? JsonPrimitive
        if (keyPrimitive?.isString != true) {
            throw BadRequestException("$field entries need a string key")
        }
        if (!entry.containsKey("value")) {
            throw BadRequestException("$field entries must include a value")
        }
        val valueElement = entry["value"]
        val newValue: JsonElement? = when {
            valueElement is JsonNull -> null
            else -> valueElement
        }
        BodyValueDraft(key = keyPrimitive.content, newValue = newValue)
    }
}

/**
 * Normalize credential slots so the raw body decodes into the typed entity:
 * masked/preserved `value`/`second` entries become `""`, null secret strings
 * become `""` (the draft slots carry the real semantics — the decode result
 * is only used for non-secret fields). Recurses into `providerOverwrite`.
 */
internal fun sanitizeCredentialPayloadForDecode(obj: JsonObject): JsonObject {
    val out = LinkedHashMap<String, JsonElement>(obj.size)
    for ((key, value) in obj) {
        when {
            key == "customHeaders" && value is JsonArray -> out[key] = JsonArray(
                value.mapNotNull { element ->
                    val entry = element as? JsonObject ?: return@mapNotNull null
                    kotlinx.serialization.json.buildJsonObject {
                        put("name", entry["name"] ?: JsonPrimitive(""))
                        val v = entry["value"]
                        put("value", if (v is JsonPrimitive && v.isString) v else JsonPrimitive(""))
                    }
                }
            )

            key == "headers" && value is JsonArray -> out[key] = JsonArray(
                value.mapNotNull { element ->
                    when {
                        element is JsonObject -> kotlinx.serialization.json.buildJsonObject {
                            put("first", element["first"] ?: JsonPrimitive(""))
                            val v = element["second"]
                            put("second", if (v is JsonPrimitive && v.isString) v else JsonPrimitive(""))
                        }
                        element is JsonArray && element.size == 2 -> element
                        else -> null
                    }
                }
            )

            key == "customBodies" && value is JsonArray -> out[key] = JsonArray(
                value.mapNotNull { element ->
                    val entry = element as? JsonObject ?: return@mapNotNull null
                    kotlinx.serialization.json.buildJsonObject {
                        put("key", entry["key"] ?: JsonPrimitive(""))
                        put("value", entry["value"] ?: JsonNull)
                    }
                }
            )

            (key == "apiKey" || key == "privateKey") && value is JsonNull -> {
                out[key] = JsonPrimitive("")
            }

            (key == "apiKeys" || key == "serviceAccounts") && value is JsonArray -> {
                out[key] = JsonArray(emptyList())
            }

            key == "providerOverwrite" && value is JsonObject -> {
                out[key] = sanitizeCredentialPayloadForDecode(value)
            }

            else -> out[key] = value
        }
    }
    return JsonObject(out)
}

private const val MAX_CREDENTIAL_POOL_SIZE = 200

internal fun parseRotationStrategy(raw: JsonObject): CredentialRotationStrategy? {
    if (!raw.containsKey("rotationStrategy")) return null
    val value = raw["rotationStrategy"] as? JsonPrimitive
    if (value?.isString != true) throw BadRequestException("rotationStrategy must be a string")
    return when (value.content.lowercase()) {
        "round_robin" -> CredentialRotationStrategy.ROUND_ROBIN
        "failover" -> CredentialRotationStrategy.FAILOVER
        else -> throw BadRequestException("Invalid rotationStrategy")
    }
}

internal fun parseApiKeyDraftList(obj: JsonObject, field: String): List<ApiKeyEntryDraft>? {
    if (!obj.containsKey(field)) return null
    val arr = obj[field] as? JsonArray ?: throw BadRequestException("$field must be an array")
    if (arr.size > MAX_CREDENTIAL_POOL_SIZE) {
        throw BadRequestException("$field cannot exceed $MAX_CREDENTIAL_POOL_SIZE entries")
    }
    return arr.map { element ->
        val entry = element as? JsonObject ?: throw BadRequestException("$field entries must be objects")
        val id = ((entry["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim())
            ?.takeIf { it.isNotEmpty() } ?: Uuid.random().toString()
        val labelPrim = entry["label"]
        val label = when {
            labelPrim == null || labelPrim is JsonNull -> ""
            labelPrim is JsonPrimitive && labelPrim.isString -> labelPrim.content.trim()
            else -> throw BadRequestException("$field[].label must be a string")
        }
        if (label.length > 256) throw BadRequestException("$field[].label too long")
        val enabledEl = entry["enabled"]
        val enabled = when {
            enabledEl == null || enabledEl is JsonNull -> true
            enabledEl is JsonPrimitive && !enabledEl.isString -> enabledEl.booleanOrNull
                ?: throw BadRequestException("$field[].enabled must be a boolean")
            else -> throw BadRequestException("$field[].enabled must be a boolean")
        }
        val configuredFlag = (entry["keyConfigured"] as? JsonPrimitive)?.booleanOrNull == true
        val newKey: String? = when (val keyEl = entry["key"]) {
            null, JsonNull -> null
            else -> {
                val p = keyEl as? JsonPrimitive ?: throw BadRequestException("$field[].key must be a string")
                if (!p.isString) throw BadRequestException("$field[].key must be a string")
                if (configuredFlag && p.content.isEmpty()) null else p.content.trim()
            }
        }
        if (newKey != null && newKey.length > 64 * 1024) {
            throw BadRequestException("$field[].key too long")
        }
        ApiKeyEntryDraft(id = id, label = label, enabled = enabled, newKey = newKey)
    }
}

internal fun parseServiceAccountDraftList(raw: JsonObject, field: String): List<VertexServiceAccountDraft>? {
    if (raw["type"] != JsonPrimitive("google") || !raw.containsKey(field)) return null
    val arr = raw[field] as? JsonArray ?: throw BadRequestException("$field must be an array")
    if (arr.size > MAX_CREDENTIAL_POOL_SIZE) {
        throw BadRequestException("$field cannot exceed $MAX_CREDENTIAL_POOL_SIZE entries")
    }
    fun optStr(entry: JsonObject, k: String, maxLen: Int): String {
        val el = entry[k] ?: return ""
        if (el is JsonNull) return ""
        val p = el as? JsonPrimitive ?: throw BadRequestException("$field[].$k must be a string")
        if (!p.isString) throw BadRequestException("$field[].$k must be a string")
        return p.content.trim().also {
            if (it.length > maxLen) throw BadRequestException("$field[].$k too long")
        }
    }
    return arr.map { element ->
        val entry = element as? JsonObject ?: throw BadRequestException("$field entries must be objects")
        val id = optStr(entry, "id", 256).ifEmpty { Uuid.random().toString() }
        val label = optStr(entry, "label", 256)
        val projectId = optStr(entry, "projectId", 1024)
        val email = optStr(entry, "serviceAccountEmail", 1024)
        val location = optStr(entry, "location", 256)
        val enabledEl = entry["enabled"]
        val enabled = when {
            enabledEl == null || enabledEl is JsonNull -> true
            enabledEl is JsonPrimitive && !enabledEl.isString -> enabledEl.booleanOrNull
                ?: throw BadRequestException("$field[].enabled must be a boolean")
            else -> throw BadRequestException("$field[].enabled must be a boolean")
        }
        val configuredFlag = (entry["privateKeyConfigured"] as? JsonPrimitive)?.booleanOrNull == true
        val newPrivateKey: String? = when (val pkEl = entry["privateKey"]) {
            null, JsonNull -> null
            else -> {
                val p = pkEl as? JsonPrimitive ?: throw BadRequestException("$field[].privateKey must be a string")
                if (!p.isString) throw BadRequestException("$field[].privateKey must be a string")
                if (configuredFlag && p.content.isEmpty()) null else p.content.trim()
            }
        }
        if (newPrivateKey != null && newPrivateKey.length > 64 * 1024) {
            throw BadRequestException("$field[].privateKey too long")
        }
        VertexServiceAccountDraft(
            id = id,
            label = label,
            projectId = projectId,
            serviceAccountEmail = email,
            location = location,
            enabled = enabled,
            newPrivateKey = newPrivateKey,
        )
    }
}

/** Provider PUT is presence-aware; invalid literal types/HTTP headers are always 400. */
internal fun parseProviderUpdate(raw: JsonObject): ProviderUpdateDraft {
    val customHeaders = parseHeaderDraftList(raw, "customHeaders")
    val apiKey = parseSecretStringField(raw, "apiKey")
    val privateKey = parseSecretStringField(raw, "privateKey")
    val apiKeys = parseApiKeyDraftList(raw, "apiKeys")
    val serviceAccounts = parseServiceAccountDraftList(raw, "serviceAccounts")
    val rotationStrategy = parseRotationStrategy(raw)
    val incoming = try {
        JsonInstant.decodeFromJsonElement(
            ProviderSetting.serializer(),
            sanitizeCredentialPayloadForDecode(raw),
        )
    } catch (_: IllegalArgumentException) {
        throw BadRequestException("Invalid provider payload")
    }
    val google = incoming is ProviderSetting.Google
    return ProviderUpdateDraft(
        incoming = incoming,
        customHeaders = customHeaders,
        apiKey = apiKey,
        privateKey = privateKey,
        useInteractionsApi = if (google) parseGoogleFlag(raw, "useInteractionsApi") else null,
        streamFunctionCallArguments = if (google) parseGoogleFlag(raw, "streamFunctionCallArguments") else null,
        apiKeys = apiKeys,
        serviceAccounts = serviceAccounts,
        rotationStrategy = rotationStrategy,
        namePresent = "name" in raw,
        enabledPresent = "enabled" in raw,
    )
}

/** Apply a header draft list onto the stored list, preserving by name. */
internal fun mergeHeaderDrafts(
    existing: List<CustomHeader>,
    drafts: List<HeaderValueDraft>,
): List<CustomHeader> = drafts.map { draft ->
    val preserved = draft.newValue ?: existing.firstOrNull { it.name == draft.name }?.value.orEmpty()
    CustomHeader(name = draft.name, value = draft.newValue ?: preserved)
}

/** Apply a body draft list onto the stored list, preserving by key. */
internal fun mergeBodyDrafts(
    existing: List<CustomBody>,
    drafts: List<BodyValueDraft>,
): List<CustomBody> = drafts.map { draft ->
    val preserved = draft.newValue ?: existing.firstOrNull { it.key == draft.key }?.value
    CustomBody(key = draft.key, value = preserved ?: JsonNull)
}

/** Merge a nested `providerOverwrite` object (its own credential slots are presence-aware). */
internal fun mergeProviderOverwrite(
    existing: ProviderSetting?,
    overwriteElement: JsonElement?,
): ProviderSetting? = when (overwriteElement) {
    null -> existing?.copyProvider(avatar = null)
    JsonNull -> null
    is JsonObject -> {
        val draft = parseProviderUpdate(overwriteElement)
        if (draft.incoming is ProviderSetting.AntigravityCli) throw BadRequestException("CLI is a local provider")
        val base = existing ?: draft.incoming
        mergeProvider(base, draft).copyProvider(avatar = null)
    }
    else -> throw BadRequestException("providerOverwrite must be an object or null")
}

/** A Google switch: missing means preserve the latest lock-held setting, not the decoder default. */
internal fun parseGoogleFlag(raw: JsonObject, field: String): Boolean? {
    // Unknown fields on other provider types do not expand their writable allowlist.
    if (raw["type"] != JsonPrimitive("google") || !raw.containsKey(field)) return null
    val value = raw[field] as? JsonPrimitive
    if (value == null || value.isString || value.content !in setOf("true", "false")) {
        throw BadRequestException("$field must be a boolean")
    }
    return value.content == "true"
}

private val HTTP_HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

internal fun mergeProvider(
    existing: ProviderSetting,
    draft: ProviderUpdateDraft,
): ProviderSetting {
    val incoming = draft.incoming
    if (existing::class != incoming::class) {
        throw BadRequestException("Cannot change provider type")
    }
    val mergedHeaders = draft.customHeaders?.let { mergeHeaderDrafts(existing.customHeaders, it) }
        ?: existing.customHeaders

    fun mergeApiKeys(
        currentProvider: ProviderSetting,
        currentApiKey: String,
        currentApiKeys: List<ApiKeyEntry>,
    ): Pair<String, List<ApiKeyEntry>> {
        val drafts = draft.apiKeys ?: return (draft.apiKey ?: currentApiKey) to currentApiKeys
        if (drafts.isEmpty() && currentApiKeys.isEmpty()) {
            return (draft.apiKey ?: currentApiKey) to emptyList()
        }
        val existingById = currentProvider.effectiveApiKeyEntries().associateBy { it.id }
        val mergedList = drafts.map { item ->
            val preserved = existingById[item.id]?.key.orEmpty()
            ApiKeyEntry(
                id = item.id,
                key = item.newKey ?: preserved,
                label = item.label,
                enabled = item.enabled,
            )
        }
        val nextLegacyKey = if (mergedList.isEmpty()) {
            draft.apiKey?.takeIf { it.isNotEmpty() } ?: ""
        } else {
            ""
        }
        return nextLegacyKey to mergedList
    }

    return when (existing) {
        is ProviderSetting.OpenAI -> {
            val next = incoming as ProviderSetting.OpenAI
            val (nextApiKey, nextApiKeys) = mergeApiKeys(existing, existing.apiKey, existing.apiKeys)
            existing.copy(
                enabled = next.enabled,
                name = next.name,
                customHeaders = mergedHeaders,
                apiKey = nextApiKey,
                apiKeys = nextApiKeys,
                rotationStrategy = draft.rotationStrategy ?: existing.rotationStrategy,
                baseUrl = next.baseUrl,
                chatCompletionsPath = next.chatCompletionsPath,
                useResponseApi = next.useResponseApi,
                includeHistoryReasoning = next.includeHistoryReasoning,
                responsesPath = next.responsesPath,
                models = existing.models,
                builtIn = existing.builtIn,
                balanceOption = existing.balanceOption,
                quotaQuery = existing.quotaQuery,
            )
        }

        is ProviderSetting.Google -> {
            val next = incoming as ProviderSetting.Google
            val (nextApiKey, nextApiKeys) = mergeApiKeys(existing, existing.apiKey, existing.apiKeys)
            val saDrafts = draft.serviceAccounts
            val (nextPriv, nextEmail, nextProj, nextServiceAccounts) = when {
                saDrafts == null -> arrayOf<Any>(
                    draft.privateKey ?: existing.privateKey,
                    next.serviceAccountEmail,
                    next.projectId,
                    existing.serviceAccounts,
                )
                saDrafts.isEmpty() && existing.serviceAccounts.isEmpty() -> arrayOf<Any>(
                    draft.privateKey ?: existing.privateKey,
                    next.serviceAccountEmail,
                    next.projectId,
                    emptyList<VertexServiceAccount>(),
                )
                else -> {
                    val existingById = existing.effectiveServiceAccounts().associateBy { it.id }
                    val mergedSas = saDrafts.map { item ->
                        val preserved = existingById[item.id]?.privateKey.orEmpty()
                        VertexServiceAccount(
                            id = item.id,
                            label = item.label,
                            projectId = item.projectId,
                            serviceAccountEmail = item.serviceAccountEmail,
                            privateKey = item.newPrivateKey ?: preserved,
                            location = item.location,
                            enabled = item.enabled,
                        )
                    }
                    if (mergedSas.isEmpty()) {
                        arrayOf<Any>(
                            draft.privateKey ?: "",
                            "",
                            "",
                            emptyList<VertexServiceAccount>(),
                        )
                    } else {
                        arrayOf<Any>("", "", "", mergedSas)
                    }
                }
            }
            @Suppress("UNCHECKED_CAST")
            existing.copy(
                enabled = next.enabled,
                name = next.name,
                customHeaders = mergedHeaders,
                apiKey = nextApiKey,
                apiKeys = nextApiKeys,
                rotationStrategy = draft.rotationStrategy ?: existing.rotationStrategy,
                baseUrl = next.baseUrl,
                vertexAI = next.vertexAI,
                useInteractionsApi = draft.useInteractionsApi ?: existing.useInteractionsApi,
                streamFunctionCallArguments = draft.streamFunctionCallArguments ?: existing.streamFunctionCallArguments,
                useServiceAccount = next.useServiceAccount,
                privateKey = nextPriv as String,
                serviceAccountEmail = nextEmail as String,
                location = next.location,
                projectId = nextProj as String,
                serviceAccounts = nextServiceAccounts as List<VertexServiceAccount>,
                models = existing.models,
                builtIn = existing.builtIn,
                balanceOption = existing.balanceOption,
                quotaQuery = existing.quotaQuery,
            )
        }

        is ProviderSetting.Claude -> {
            val next = incoming as ProviderSetting.Claude
            val (nextApiKey, nextApiKeys) = mergeApiKeys(existing, existing.apiKey, existing.apiKeys)
            existing.copy(
                enabled = next.enabled,
                name = next.name,
                customHeaders = mergedHeaders,
                apiKey = nextApiKey,
                apiKeys = nextApiKeys,
                rotationStrategy = draft.rotationStrategy ?: existing.rotationStrategy,
                baseUrl = next.baseUrl,
                promptCaching = next.promptCaching,
                promptCacheTtl = next.promptCacheTtl,
                models = existing.models,
                builtIn = existing.builtIn,
                balanceOption = existing.balanceOption,
                quotaQuery = existing.quotaQuery,
            )
        }

        is ProviderSetting.AntigravityCli -> existing.copy(
            enabled = if (draft.enabledPresent) incoming.enabled else existing.enabled,
            name = if (draft.namePresent) incoming.name else existing.name,
        )
        is ProviderSetting.Siwc -> existing.copy(enabled = incoming.enabled, name = incoming.name)

        is ProviderSetting.Codex -> {
            val next = incoming as ProviderSetting.Codex
            existing.copy(
                enabled = next.enabled,
                name = next.name,
                customHeaders = mergedHeaders,
                models = existing.models,
                builtIn = existing.builtIn,
                balanceOption = existing.balanceOption,
            )
        }

        is ProviderSetting.Devin -> {
            val next = incoming as ProviderSetting.Devin
            existing.copy(
                enabled = next.enabled,
                name = next.name,
                customHeaders = mergedHeaders,
                clientVersion = next.clientVersion,
                models = existing.models,
                builtIn = existing.builtIn,
                balanceOption = existing.balanceOption,
            )
        }

        is ProviderSetting.Antigravity -> {
            val next = incoming as ProviderSetting.Antigravity
            existing.copy(
                enabled = next.enabled,
                name = next.name,
                customHeaders = mergedHeaders,
                clientVersion = next.clientVersion,
                models = existing.models,
                builtIn = existing.builtIn,
                balanceOption = existing.balanceOption,
            )
        }
    }
}

/**
 * Presence-aware Model update draft for `PUT /providers/{id}/models/{modelId}`.
 * The model PUT used to be a whole-object replace, which would wipe
 * customHeaders/customBodies/providerOverwrite secrets projected out of the
 * client's copy — every credential slot is now presence-tracked.
 */
internal data class ModelUpdateDraft(
    val incoming: Model,
    val customHeaders: List<HeaderValueDraft>?,
    val customBodies: List<BodyValueDraft>?,
    val providerOverwrite: JsonElement?,
    /** 请求里带了 contextLength 才改；旧版客户端不带时保留原值，不回落成默认 1M */
    val contextLengthPresent: Boolean = true,
    /** 同上：旧版客户端不带 pricing 时保留原来的价格 */
    val pricingPresent: Boolean = true,
)

internal fun parseModelUpdate(raw: JsonObject): ModelUpdateDraft {
    val customHeaders = parseHeaderDraftList(raw, "customHeaders")
    val customBodies = parseBodyDraftList(raw, "customBodies")
    val providerOverwrite = if (raw.containsKey("providerOverwrite")) raw["providerOverwrite"] else null
    if ((providerOverwrite as? JsonObject)?.get("type") == JsonPrimitive("antigravity_cli")) {
        throw BadRequestException("CLI is a local provider")
    }
    // Credential slots are reconstructed by the merge, not the incoming decode —
    // masked entries are sanitized to decode-legal placeholders first.
    val incoming = try {
        JsonInstant.decodeFromJsonElement(Model.serializer(), sanitizeCredentialPayloadForDecode(raw))
    } catch (_: IllegalArgumentException) {
        throw BadRequestException("Invalid model payload")
    }
    if (incoming.contextLength !in 1..MAX_MODEL_CONTEXT_LENGTH) {
        throw BadRequestException("contextLength must be 1..$MAX_MODEL_CONTEXT_LENGTH")
    }
    incoming.pricing?.let { p ->
        if (!listOfNotNull(p.input, p.output, p.cachedInput).all { it.isFinite() && it in 0.0..1_000_000.0 }) {
            throw BadRequestException("pricing values are per million tokens and must be 0..1000000")
        }
    }
    return ModelUpdateDraft(
        incoming = incoming,
        customHeaders = customHeaders,
        customBodies = customBodies,
        providerOverwrite = providerOverwrite,
        contextLengthPresent = raw.containsKey("contextLength"),
        pricingPresent = raw.containsKey("pricing"),
    )
}

internal fun mergeModel(existing: Model, draft: ModelUpdateDraft): Model {
    val incoming = draft.incoming
    return incoming.copy(
        id = existing.id,
        avatar = existing.avatar,
        contextLength = if (draft.contextLengthPresent) incoming.contextLength else existing.contextLength,
        codexManualContext = incoming.codexManualContext ?: existing.codexManualContext,
        pricing = if (draft.pricingPresent) incoming.pricing?.takeUnless { it.isEmpty } else existing.pricing,
        customHeaders = draft.customHeaders?.let { mergeHeaderDrafts(existing.customHeaders, it) }
            ?: existing.customHeaders,
        customBodies = draft.customBodies?.let { mergeBodyDrafts(existing.customBodies, it) }
            ?: existing.customBodies,
        providerOverwrite = mergeProviderOverwrite(existing.providerOverwrite, draft.providerOverwrite),
    )
}

internal fun createProvider(type: String, name: String?): ProviderSetting {
    val trimmedName = name?.trim().orEmpty()
    return when (type.trim().lowercase()) {
        "openai" -> ProviderSetting.OpenAI(name = trimmedName.ifEmpty { "OpenAI" })
        "google" -> ProviderSetting.Google(name = trimmedName.ifEmpty { "Google" })
        "claude" -> ProviderSetting.Claude(name = trimmedName.ifEmpty { "Claude" })
        else -> throw BadRequestException("Unsupported provider type")
    }
}

/**
 * Presence-aware MCP server update draft. `commonOptions.headers` are
 * `{first,second}` credential pairs on the wire — the projection masks them,
 * so a save from a projected client must preserve each stored value by name.
 */
internal data class McpUpdateDraft(
    val incoming: McpServerConfig,
    /** null when `commonOptions.headers` key absent → keep stored list. */
    val headers: List<McpHeaderDraft>?,
    val original: McpServerConfig? = null,
)

internal data class McpHeaderDraft(
    val name: String,
    val newValue: String?,
    val originalIndex: Int? = null,
    val originalName: String? = null,
)

internal fun parseMcpUpdate(raw: JsonObject): McpUpdateDraft {
    val common = raw["commonOptions"] as? JsonObject
    val headers: List<McpHeaderDraft>? = if (common != null && common.containsKey("headers")) {
        val array = common["headers"] as? JsonArray
            ?: throw BadRequestException("headers must be an array")
        array.map { element ->
            val namePrimitive: JsonPrimitive?
            val valueElement: JsonElement?
            var configuredFlag = false
            when (element) {
                is JsonObject -> {
                    namePrimitive = element["first"] as? JsonPrimitive
                    valueElement = element["second"]
                    configuredFlag = (element["valueConfigured"] as? JsonPrimitive)?.booleanOrNull == true
                }

                is JsonArray -> {
                    if (element.size != 2) throw BadRequestException("header pairs must have 2 items")
                    namePrimitive = element[0] as? JsonPrimitive
                    valueElement = element[1]
                }

                else -> throw BadRequestException("headers entries must be pairs")
            }
            if (namePrimitive?.isString != true) {
                throw BadRequestException("header name must be a string")
            }
            val name = namePrimitive.content
            if (name.any { it == '\r' || it == '\n' } ||
                (name.isNotBlank() && !HTTP_HEADER_NAME.matches(name))
            ) {
                throw BadRequestException("Invalid custom header name")
            }
            if (element is JsonObject && !element.containsKey("second")) {
                throw BadRequestException("header entries must include a value")
            }
            val newValue: String? = when {
                valueElement == null || valueElement is JsonNull -> null
                else -> {
                    val primitive = valueElement as? JsonPrimitive
                    if (primitive?.isString != true) {
                        throw BadRequestException("header value must be a string")
                    }
                    if (configuredFlag && primitive.content.isEmpty()) null else primitive.content
                }
            }
            if (newValue != null) {
                try {
                    okhttp3.Headers.Builder().add("X-Validation", newValue).build()
                } catch (_: IllegalArgumentException) {
                    throw BadRequestException("Invalid custom header value")
                }
            }
            val source = element as? JsonObject
            val index = source?.get("originalIndex")?.let {
                (it as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                    ?: throw BadRequestException("Invalid original header index")
            }
            McpHeaderDraft(name, newValue, index, (source?.get("originalName") as? JsonPrimitive)?.contentOrNull)
        }
    } else {
        null
    }
    fun decode(payload: JsonObject) = try {
        JsonInstant.decodeFromJsonElement(McpServerConfig.serializer(), sanitizeCredentialPayloadForDecode(payload))
    } catch (_: IllegalArgumentException) {
        throw BadRequestException("Invalid MCP server payload")
    }
    val original = raw["webMcpEditBase"] as? JsonObject
    return McpUpdateDraft(decode(JsonObject(raw - "webMcpEditBase")), headers, original?.let(::decode))
}

internal fun mergeMcpServer(existing: McpServerConfig, draft: McpUpdateDraft): McpServerConfig {
    val incoming = draft.incoming
    val original = draft.original
    fun <T> merge(before: T, current: T, next: T): T = when {
        original == null || before == current || current == next -> next
        before == next -> current
        else -> throw ConflictException("MCP server changed")
    }
    if (original != null && (original.id != existing.id ||
        (draft.headers != null && (original.serverUrl != existing.serverUrl ||
            original.commonOptions.headers.map { it.first } != existing.commonOptions.headers.map { it.first }))
    )) throw ConflictException("MCP server or headers changed")
    val base = original ?: existing
    val url = merge(base.serverUrl, existing.serverUrl, incoming.serverUrl)
    val transport = if (original != null && base::class == incoming::class) existing else incoming
    val mergedHeaders = draft.headers?.map { header ->
        val preserved = header.newValue ?: if (header.originalIndex != null) {
            existing.commonOptions.headers.getOrNull(header.originalIndex)
                ?.takeIf { it.first == header.originalName }?.second
                ?: throw ConflictException("MCP header ${header.originalIndex + 1} changed")
        } else {
            existing.commonOptions.headers.firstOrNull { it.first == header.name }?.second.orEmpty()
        }
        header.name to preserved
    } ?: existing.commonOptions.headers
    val mergedOptions = incoming.commonOptions.copy(
        name = merge(base.commonOptions.name, existing.commonOptions.name, incoming.commonOptions.name),
        enable = merge(base.commonOptions.enable, existing.commonOptions.enable, incoming.commonOptions.enable),
        headers = mergedHeaders,
        tools = existing.commonOptions.tools,
        oauth = existing.commonOptions.oauth,
    )
    return when (transport) {
        is McpServerConfig.SseTransportServer -> transport.copy(
            url = url,
            id = existing.id,
            commonOptions = mergedOptions,
        )

        is McpServerConfig.StreamableHTTPServer -> transport.copy(
            url = url,
            id = existing.id,
            commonOptions = mergedOptions,
        )
    }
}

internal fun <T> reorderByIds(
    existing: List<T>,
    ids: List<Uuid>,
    getId: (T) -> Uuid,
): List<T> {
    val existingIds = existing.map(getId)
    if (ids.size != existingIds.size || ids.toSet() != existingIds.toSet()) {
        throw BadRequestException("ids must be a permutation of existing ids")
    }
    val byId = existing.associateBy(getId)
    return ids.map { byId.getValue(it) }
}

internal fun parseUuidList(ids: List<String>, name: String = "ids"): List<Uuid> {
    return ids.map { it.toUuid(name) }
}

internal fun requireModel(provider: ProviderSetting, modelId: Uuid): Model {
    return provider.models.find { it.id == modelId }
        ?: throw me.rerere.rikkihub.web.NotFoundException("Model not found")
}

internal fun JsonObject.optionalChatModel(key: String, settings: Settings, previous: Uuid?): Uuid? {
    val value = get(key) ?: return previous
    if (value == JsonNull) return null
    val id = (value as? JsonPrimitive)?.takeIf { it.isString }?.content.toUuid(key)
    if (id != previous && settings.findModelById(id)?.type != me.rerere.ai.provider.ModelType.CHAT) {
        throw BadRequestException("Unknown chat model")
    }
    return id
}

internal fun JsonObject.effortFor(
    settings: Settings, modelId: Uuid?, previousId: Uuid?, previousEffort: String?, field: String = "cliEffort",
): String? {
    val value = get(field) ?: return previousEffort.takeIf { modelId == previousId }
    if (value == JsonNull) return null
    val effort = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw BadRequestException("Invalid $field")
    if (modelId == previousId && effort == previousEffort) return effort
    val provider = settings.providers.filterIsInstance<ProviderSetting.AntigravityCli>().firstOrNull()
    val native = provider?.models?.find { it.id == modelId }?.modelId
    if (native == null || effort.isBlank()) {
        throw BadRequestException("Invalid $field")
    }
    return effort
}

internal fun Settings.withCliSlot(slot: String, id: String?, body: JsonObject, reset: Boolean = false): Settings {
    fun change(old: Uuid?, oldEffort: String?, save: (Uuid?, String?) -> Settings): Settings {
        if (reset) {
            val provider = providers.filterIsInstance<ProviderSetting.AntigravityCli>().firstOrNull()
            val model = provider?.models?.firstOrNull { it.id == old } ?: throw BadRequestException("请选择本机 CLI 型号")
            return save(old, provider.resetUnavailableEffort(model.modelId, oldEffort))
        }
        val model = body.optionalChatModel("modelId", this, old)
        return save(model, body.effortFor(this, model, old, oldEffort))
    }
    fun required(model: Uuid?) = model ?: throw BadRequestException("Missing modelId")
    return when (slot) {
        "chat" -> change(chatModelId, chatCliEffort) { model, effort -> copy(chatModelId = required(model), chatCliEffort = effort) }
        "fast" -> change(fastModelId, fastCliEffort) { model, effort -> copy(fastModelId = required(model), fastCliEffort = effort) }
        "title" -> change(titleModelId, titleCliEffort) { model, effort -> copy(titleModelId = model, titleCliEffort = effort) }
        "translate" -> change(translateModeId, translateCliEffort) { model, effort ->
            copy(translateModeId = required(model), translateCliEffort = effort)
        }
        "translateVision" -> change(translateVisionModelId, translateVisionCliEffort) { model, effort ->
            copy(translateVisionModelId = model, translateVisionCliEffort = effort)
        }
        "ocr" -> change(ocrModelId, ocrCliEffort) { model, effort -> copy(ocrModelId = required(model), ocrCliEffort = effort) }
        "tuiqiao" -> change(tuiqiao.defaultModelId, tuiqiao.defaultCliEffort) { model, effort ->
            copy(tuiqiao = tuiqiao.copy(defaultModelId = model, defaultCliEffort = effort))
        }
        "role" -> {
            val role = tuiqiao.roles.firstOrNull { it.id.toString() == id } ?: throw BadRequestException("Unknown role")
            change(role.modelId, role.cliEffort) { model, effort ->
                copy(tuiqiao = tuiqiao.copy(roles = tuiqiao.roles.map {
                    if (it.id == role.id) it.copy(modelId = model, cliEffort = effort) else it
                }))
            }
        }
        "assistant" -> {
            val assistant = assistants.firstOrNull { it.id.toString() == id } ?: throw BadRequestException("Unknown assistant")
            change(assistant.chatModelId, assistant.chatCliEffort) { model, effort ->
                copy(assistants = assistants.map { if (it.id == assistant.id) it.copy(chatModelId = model, chatCliEffort = effort) else it })
            }
        }
        "qubagu" -> change(qubagu.refineModelId, qubagu.refineCliEffort) { model, effort ->
            copy(qubagu = qubagu.copy(refineModelId = model, refineCliEffort = effort))
        }
        "zaizao" -> change(zaizao.modelId, zaizao.cliEffort) { model, effort ->
            copy(zaizao = zaizao.copy(modelId = model, cliEffort = effort))
        }
        "promptPolish" -> change(promptPolish.modelId, promptPolish.cliEffort) { model, effort ->
            copy(promptPolish = promptPolish.copy(modelId = model, cliEffort = effort))
        }
        "memoryDream" -> change(memoryDream.modelId, memoryDream.cliEffort) { model, effort ->
            copy(memoryDream = memoryDream.copy(modelId = model, cliEffort = effort))
        }
        "compression" -> change(compression.modelId, compression.cliEffort) { model, effort ->
            copy(compression = compression.copy(modelId = model, cliEffort = effort))
        }
        else -> throw BadRequestException("Unknown model slot")
    }
}

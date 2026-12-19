package me.rerere.rikkihub.data.assistive

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

@Serializable
enum class AssistiveNotePasteMode {
    @SerialName("ask_every_time") ASK_EVERY_TIME,
    @SerialName("as_text") AS_TEXT,
    @SerialName("as_file") AS_FILE,
}

@Serializable
enum class AssistiveAutoHidePage {
    @SerialName("editor") EDITOR,
    @SerialName("reader") READER,
    @SerialName("terminal") TERMINAL,
}

@Serializable
enum class AssistiveBuiltInAction(val inAppOnly: Boolean = false, val available: Boolean = true) {
    @SerialName("chat_panel") CHAT_PANEL,
    @SerialName("new_chat") NEW_CHAT,
    @SerialName("previous_chat") PREVIOUS_CHAT,
    @SerialName("history") HISTORY,
    @SerialName("switch_assistant") SWITCH_ASSISTANT,
    @SerialName("nav_back") NAV_BACK(inAppOnly = true),
    @SerialName("scroll_to_bottom") SCROLL_TO_BOTTOM(inAppOnly = true),
    @SerialName("stop_generation") STOP_GENERATION,
    @SerialName("regenerate") REGENERATE,
    @SerialName("voice_input") VOICE_INPUT,
    @SerialName("camera_send") CAMERA_SEND,
    @SerialName("translator") TRANSLATOR,
    @SerialName("screenshot_translate") SCREENSHOT_TRANSLATE,
    @SerialName("auto_screen_translate") AUTO_SCREEN_TRANSLATE,
    @SerialName("media_creation") MEDIA_CREATION,
    @SerialName("capture_app_screen") CAPTURE_APP_SCREEN(inAppOnly = true),
    @SerialName("toggle_theme") TOGGLE_THEME,
    @SerialName("toggle_web_server") TOGGLE_WEB_SERVER,
    @SerialName("open_settings") OPEN_SETTINGS,
    @SerialName("note_new") NOTE_NEW(available = false),
    @SerialName("note_list") NOTE_LIST,
}

internal const val MAX_ASSISTIVE_TEMPLATE_LENGTH = 32_000

@Serializable
enum class AssistivePostAction {
    @SerialName("none") NONE,
    @SerialName("copy_result") COPY_RESULT,
    @SerialName("save_as_note") SAVE_AS_NOTE,
}

@Serializable
data class AssistiveQuickInstruction(
    val id: String,
    val name: String,
    val template: String,
    val assistantId: String? = null,
    val modelId: String? = null,
    val postAction: AssistivePostAction = AssistivePostAction.NONE,
    val cliEffort: String? = null,
)

@Serializable
sealed interface AssistiveActionRef {
    @Serializable
    @SerialName("builtin")
    data class BuiltIn(val action: AssistiveBuiltInAction) : AssistiveActionRef

    @Serializable
    @SerialName("instruction")
    data class Instruction(val id: String) : AssistiveActionRef
}

@Serializable
sealed interface AssistiveMenuEntry {
    @Serializable
    @SerialName("action")
    data class Action(val action: AssistiveActionRef) : AssistiveMenuEntry

    @Serializable
    @SerialName("folder")
    data class Folder(val title: String, val items: List<AssistiveActionRef>) : AssistiveMenuEntry {
        init { require(items.size in 1..8) }
    }
}

@Serializable
data class AssistiveGestureBindings(
    val longPress: AssistiveActionRef? = AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.CHAT_PANEL),
    val doubleTap: AssistiveActionRef? = null,
)

private fun slots(vararg actions: AssistiveBuiltInAction) =
    actions.map { AssistiveMenuEntry.Action(AssistiveActionRef.BuiltIn(it)) }

internal val minimumAssistiveSlots = slots(AssistiveBuiltInAction.CHAT_PANEL)
private val noteListRef = AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.NOTE_LIST)
private val noteListSlot = AssistiveMenuEntry.Action(noteListRef)
private val noteSlots = listOf(noteListSlot)

private fun AssistiveActionRef.migratedNoteRef(): AssistiveActionRef =
    if (this is AssistiveActionRef.BuiltIn && action == AssistiveBuiltInAction.NOTE_NEW) noteListRef else this

private fun List<AssistiveActionRef>.dedupNoteList(): List<AssistiveActionRef> {
    var seen = false
    return filter { ref ->
        if (ref == noteListRef) {
            if (seen) false else { seen = true; true }
        } else true
    }
}

private fun List<AssistiveMenuEntry>.migratedNoteEntries(): List<AssistiveMenuEntry> {
    var seenTopNote = false
    return mapNotNull { slot ->
        when (slot) {
            is AssistiveMenuEntry.Action -> {
                val migrated = slot.action.migratedNoteRef()
                if (migrated == noteListRef) {
                    if (seenTopNote) null else { seenTopNote = true; noteListSlot }
                } else if (migrated === slot.action) slot else AssistiveMenuEntry.Action(migrated)
            }
            is AssistiveMenuEntry.Folder -> {
                val migratedItems = slot.items.map { it.migratedNoteRef() }.dedupNoteList()
                if (migratedItems == slot.items) slot else slot.copy(items = migratedItems)
            }
        }
    }
}

@Serializable
data class AssistiveProfile(
    val slots: List<AssistiveMenuEntry> = minimumAssistiveSlots,
    val gestures: AssistiveGestureBindings = AssistiveGestureBindings(),
    val customizedByUser: Boolean = false,
) {
    init { require(slots.size in 1..8) }

    internal fun withDefaultNoteSlots(): AssistiveProfile {
        val migratedSlots = slots.migratedNoteEntries()
        val migratedGestures = gestures.copy(
            longPress = gestures.longPress?.migratedNoteRef(),
            doubleTap = gestures.doubleTap?.migratedNoteRef(),
        )
        val changed = migratedSlots != slots || migratedGestures != gestures
        if (customizedByUser) {
            return if (!changed) this else copy(slots = migratedSlots, gestures = migratedGestures)
        }
        val missing = noteSlots - migratedSlots.toSet()
        if (missing.isEmpty()) {
            return if (!changed) this else copy(slots = migratedSlots, gestures = migratedGestures)
        }
        val retained = migratedSlots.toMutableList()
        repeat((migratedSlots.size + missing.size - 8).coerceAtLeast(0)) {
            retained.removeAt(retained.indexOfLast { it !in noteSlots })
        }
        return copy(slots = retained + missing, gestures = migratedGestures)
    }

    internal fun availableIn(inApp: Boolean, instructionIds: Set<String> = emptySet()): AssistiveProfile {
        fun allowed(ref: AssistiveActionRef?): AssistiveActionRef? =
            ref?.migratedNoteRef()?.takeIf { it.isAvailable(inApp, instructionIds) }

        var seenTopNote = false
        return copy(
            slots = slots.mapNotNull { slot ->
                when (slot) {
                    is AssistiveMenuEntry.Action -> {
                        val ref = allowed(slot.action) ?: return@mapNotNull null
                        if (ref == noteListRef) {
                            if (seenTopNote) null else { seenTopNote = true; noteListSlot }
                        } else if (ref == slot.action) slot else AssistiveMenuEntry.Action(ref)
                    }
                    is AssistiveMenuEntry.Folder -> {
                        val items = slot.items.mapNotNull(::allowed).dedupNoteList()
                        if (items.isEmpty()) null else slot.copy(items = items)
                    }
                }
            }.ifEmpty { minimumAssistiveSlots },
            gestures = AssistiveGestureBindings(
                longPress = allowed(gestures.longPress),
                doubleTap = allowed(gestures.doubleTap),
            ),
        )
    }
}

@Serializable
data class AssistiveBallConfig(
    val enabled: Boolean = false,
    val showOnBoot: Boolean = true,
    val opacity: Float = 0.8f,
    val autoHide: Boolean = true,
    val stripWhileGenerating: Boolean = true,
    val autoHidePages: Set<AssistiveAutoHidePage> = AssistiveAutoHidePage.entries.toSet(),
    val inAppProfile: AssistiveProfile = AssistiveProfile(slots(
        AssistiveBuiltInAction.CHAT_PANEL, AssistiveBuiltInAction.NEW_CHAT,
        AssistiveBuiltInAction.SWITCH_ASSISTANT, AssistiveBuiltInAction.HISTORY,
        AssistiveBuiltInAction.TRANSLATOR, AssistiveBuiltInAction.OPEN_SETTINGS,
    ) + noteSlots),
    val externalProfile: AssistiveProfile = AssistiveProfile(slots(
        AssistiveBuiltInAction.CHAT_PANEL, AssistiveBuiltInAction.NEW_CHAT,
        AssistiveBuiltInAction.PREVIOUS_CHAT, AssistiveBuiltInAction.SWITCH_ASSISTANT,
        AssistiveBuiltInAction.TRANSLATOR, AssistiveBuiltInAction.MEDIA_CREATION,
    ) + noteSlots),
    val notePasteMode: AssistiveNotePasteMode = AssistiveNotePasteMode.ASK_EVERY_TIME,
    val quickInstructions: List<AssistiveQuickInstruction> = emptyList(),
    /** 聊天面板锁定：常驻，只能点 ✕ 关，面板外的点击都交给底下的 App。 */
    val panelLocked: Boolean = false,
    /** 解锁时面板外盖透明遮罩：底下的 App 点不到，双击遮罩关闭；不盖时外面照常能点，双击外面关闭。 */
    val panelOutsideScrim: Boolean = false,
) {
    internal fun profileFor(inApp: Boolean): AssistiveProfile =
        (if (inApp) inAppProfile else externalProfile).availableIn(inApp, quickInstructions.mapTo(hashSetOf()) { it.id })

    internal fun normalized(): AssistiveBallConfig {
        val instructions = quickInstructions.filter { it.template.length <= MAX_ASSISTIVE_TEMPLATE_LENGTH }
        val ids = instructions.mapTo(hashSetOf()) { it.id }
        return copy(
            quickInstructions = instructions,
            inAppProfile = inAppProfile.availableIn(true, ids),
            externalProfile = externalProfile.availableIn(false, ids),
        )
    }

    internal fun withDefaultNoteSlots(): AssistiveBallConfig {
        val inApp = inAppProfile.withDefaultNoteSlots()
        val external = externalProfile.withDefaultNoteSlots()
        if (inApp === inAppProfile && external === externalProfile) return this
        return copy(inAppProfile = inApp, externalProfile = external)
    }
}

private fun AssistiveActionRef.isAvailable(inApp: Boolean, instructionIds: Set<String>): Boolean = when (this) {
    is AssistiveActionRef.BuiltIn -> action.available && (inApp || !action.inAppOnly)
    is AssistiveActionRef.Instruction -> id in instructionIds
}

@Serializable
data class AssistiveBallExportBundle(val version: Int = 2, val config: AssistiveBallConfig) {
    companion object {
        const val MAX_BYTES = 256 * 1024
        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            encodeDefaults = true
            prettyPrint = true
        }

        fun encode(config: AssistiveBallConfig): ByteArray {
            require(config.quickInstructions.all { it.template.length <= MAX_ASSISTIVE_TEMPLATE_LENGTH })
            return json.encodeToString(AssistiveBallExportBundle(config = config.withDefaultNoteSlots().normalized()))
                .encodeToByteArray().also { require(it.size <= MAX_BYTES) }
        }

        fun decode(bytes: ByteArray): AssistiveBallImport {
            require(bytes.size <= MAX_BYTES)
            val root = json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as JsonObject
            val legacy = root["version"] == JsonPrimitive(1)
            require(legacy || root["version"] == JsonPrimitive(2))
            val config = (root.getValue("config") as JsonObject).toMutableMap()
            var skipped = 0
            var clipped = 0
            var restored = 0

            val instructionIds = hashSetOf<String>()
            val instructions = config["quickInstructions"]?.let { it as JsonArray }.orEmpty().mapNotNull { element ->
                val instruction = runCatching {
                    json.decodeFromJsonElement(AssistiveQuickInstruction.serializer(), element)
                }.getOrNull()
                if (instruction == null || instruction.id.isBlank() || instruction.name.isBlank() ||
                    instruction.template.isBlank() || instruction.template.length > MAX_ASSISTIVE_TEMPLATE_LENGTH ||
                    !instructionIds.add(instruction.id)
                ) {
                    skipped++
                    null
                } else element
            }
            config["quickInstructions"] = JsonArray(instructions)

            fun action(element: JsonElement?, inApp: Boolean): JsonElement? {
                if (element == null || element == JsonNull) return null
                val ref = runCatching { json.decodeFromJsonElement(AssistiveActionRef.serializer(), element) }.getOrNull()
                val migrated = ref?.migratedNoteRef()
                return if (migrated?.isAvailable(inApp, instructionIds) == true) {
                    if (migrated == ref) element else json.encodeToJsonElement(AssistiveActionRef.serializer(), migrated)
                } else { skipped++; null }
            }

            fun limit(elements: JsonArray): List<JsonElement> {
                clipped += (elements.size - 8).coerceAtLeast(0)
                return elements.take(8)
            }

            fun isNoteListAction(element: JsonElement?): Boolean =
                element is JsonObject &&
                    element["type"] == JsonPrimitive("builtin") &&
                    element["action"] == JsonPrimitive("note_list")

            fun profile(key: String, inApp: Boolean) {
                val profile = (config[key] as? JsonObject)?.toMutableMap() ?: return
                var seenTopNote = false
                val entries = (profile["slots"] as? JsonArray)?.let(::limit)?.mapNotNull { slot ->
                    val entry = slot as? JsonObject ?: run {
                        skipped++
                        return@mapNotNull null
                    }
                    when (entry["type"]) {
                        JsonPrimitive("action") -> if (entry["action"] == null) {
                            skipped++
                            null
                        } else action(entry["action"], inApp)?.let { migratedAction ->
                            if (isNoteListAction(migratedAction)) {
                                if (seenTopNote) null else {
                                    seenTopNote = true
                                    JsonObject(entry + ("action" to migratedAction))
                                }
                            } else if (migratedAction == entry["action"]) entry else JsonObject(entry + ("action" to migratedAction))
                        }
                        JsonPrimitive("folder") -> {
                            var seenFolderNote = false
                            val items = (entry["items"] as? JsonArray)?.let(::limit).orEmpty()
                                .mapNotNull { action(it, inApp) }
                                .filter { item ->
                                    if (isNoteListAction(item)) {
                                        if (seenFolderNote) false else { seenFolderNote = true; true }
                                    } else true
                                }
                            if (items.isEmpty() || (entry["title"] as? JsonPrimitive)?.isString != true) {
                                skipped++
                                null
                            } else JsonObject(entry + ("items" to JsonArray(items)))
                        }
                        else -> { skipped++; null }
                    }
                }.orEmpty()
                profile["slots"] = if (entries.isEmpty()) {
                    restored++
                    if (!legacy) profile["customizedByUser"] = JsonPrimitive(true)
                    json.encodeToJsonElement(AssistiveProfile.serializer(), AssistiveProfile())
                        .let { (it as JsonObject).getValue("slots") }
                } else JsonArray(entries)
                (profile["gestures"] as? JsonObject)?.let { bindings ->
                    val rebuilt = buildMap<String, JsonElement> {
                        if ("longPress" in bindings) put("longPress", action(bindings["longPress"], inApp) ?: JsonNull)
                        if ("doubleTap" in bindings) put("doubleTap", action(bindings["doubleTap"], inApp) ?: JsonNull)
                    }
                    profile["gestures"] = JsonObject(rebuilt)
                }
                config[key] = JsonObject(profile)
            }

            profile("inAppProfile", true)
            profile("externalProfile", false)
            val decoded = json.decodeFromJsonElement(AssistiveBallConfig.serializer(), JsonObject(config))
            require(decoded.opacity.isFinite())
            val clamped = decoded.copy(opacity = decoded.opacity.coerceIn(0.3f, 1f))
            val normalized = (if (legacy) clamped.withDefaultNoteSlots() else clamped).normalized()
            return AssistiveBallImport(normalized, skipped, clipped, restored)
        }
    }
}

data class AssistiveBallImport(val config: AssistiveBallConfig, val skipped: Int, val clipped: Int, val restoredMenus: Int)

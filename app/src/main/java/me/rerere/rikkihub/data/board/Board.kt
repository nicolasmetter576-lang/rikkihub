package me.rerere.rikkihub.data.board

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkihub.utils.JsonInstant
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A board is one shared state object plus an ordered list of panels. Panel bodies are stored
 * by content hash so a revision that touches one panel shares the others with its parent.
 */
@Serializable
data class BoardPanel(
    val id: String,
    val title: String,
    val type: BoardPanelType,
    val contentHash: String,
    /** Compact view shown when the panel is pinned to the dock; free panels only. */
    val dockHash: String? = null,
    /** Model defaults; the user's own layout ([BoardLayout]) wins when set. */
    val pinned: Boolean = false,
    val collapsed: Boolean = false,
    /** Shown full-bleed behind the chat in ambient mode. At most one panel has it. */
    val background: Boolean = false,
    /** Draw the panel without the card chrome (a full-page free canvas). */
    val bare: Boolean = false,
    /** Shown only in the chat status bar (dock), hidden from the full focus panel stack when other panels exist. */
    val dockOnly: Boolean = false,
    /** Dedicated pull-up mini canvas shown first when dragging up from the status bar. */
    val tray: Boolean = false,
    /** Optional preset ID this panel was instantiated from. */
    val presetId: String? = null,
    /** When true, the board agent cannot modify, replace, move, or remove this panel's structure. */
    val userLocked: Boolean = false,
)

@Serializable
enum class BoardPanelType { COMPONENT, FREE }

@Serializable
data class BoardSnapshot(
    val panels: List<BoardPanel> = emptyList(),
    val theme: JsonObject = JsonObject(emptyMap()),
    val state: JsonObject = JsonObject(emptyMap()),
)

/** The user's own arrangement; it does not follow branches. */
@Serializable
data class BoardLayout(
    val order: List<String> = emptyList(),
    val collapsed: Map<String, Boolean> = emptyMap(),
    val pinned: Map<String, Boolean> = emptyMap(),
    /** Per-panel UI state a panel script keeps through `board.setLocal` (selected tab, etc.). */
    val local: Map<String, JsonObject> = emptyMap(),
    /** The user rests the board as the thin handle instead of the status bar. */
    val dockCollapsed: Boolean = false,
    /** The mini canvas tab the user picked last: "tray" (its own canvas) or "all"; null = the canvas when there is one. */
    val trayView: String? = null,
)

@Serializable
enum class BoardBackgroundMode { HIDDEN, AMBIENT }

@Serializable
data class BoardSettings(
    /** null = the conversation's own model (or a fresh agy session in managed agy chats). */
    val writerModelId: String? = null,
    /** The board steward's model; null = the assistant's chat model for API chats, the board process for `agy` chats. */
    val stewardModelId: String? = null,
    /** The main chat knows the board: it has `board_request` and receives the steward's letters. */
    val mainAware: Boolean = true,
    val backgroundMode: BoardBackgroundMode = BoardBackgroundMode.HIDDEN,
    val backgroundOpacity: Float = 0.35f,
    val dockEnabled: Boolean = true,
    /** 0 = auto / model-controlled; 1..3 = legacy auto-extracted dock row cap. */
    val dockMaxLines: Int = 1,
    /** User guardrail cap for model-sized / custom dock height in dp (26..220). */
    val dockMaxHeightDp: Int = 220,
    val dockCollapseWithIme: Boolean = true,
    /** GM view: the writer may show information the protagonist does not know. */
    val revealHidden: Boolean = false,
    val reportInteractions: Boolean = false,
    val allowSend: Boolean = false,
    /** The user's standing instructions for the steward ("给总管的要求"). */
    val instructions: String = "",
    /** The [BoardTemplate] the board started from; its design notes go to the maintainer. */
    val templateId: String? = null,
    /** Whether declarative ambient effects (rain/snow/embers/scanline/dust/vignette) are enabled. */
    val ambientEnabled: Boolean = true,
    /** Optional `:mediagen` provider UUID string for board image generation; null = auto. */
    val imageGenProviderId: String? = null,
    /** Optional `:mediagen` modelId string for board image generation; null = auto. */
    val imageGenModelId: String? = null,
    val writerCliEffort: String? = null,
    val stewardCliEffort: String? = null,
)

@Serializable
enum class BoardKind { PERSISTENT, CONVERSATION }

@Serializable
enum class BoardRevisionSource { AGENT, USER, MAIN }

object BoardLimits {
    const val PANEL_BYTES = 64 * 1024
    const val BOARD_BYTES = 512 * 1024
    const val STATE_BYTES = 64 * 1024
    const val MAX_PANELS = 32
}

fun boardContentHash(content: String): String =
    MessageDigest.getInstance("SHA-256").digest(content.toByteArray()).joinToString("") { "%02x".format(it) }

class BoardOpException(message: String) : Exception(message)

/** One write to a board. Every writer (agent, user, panel scripts) produces these. */
sealed interface BoardOp {
    data class StateMerge(val patch: JsonObject) : BoardOp
    data class StateSet(val state: JsonObject) : BoardOp
    data class PanelAdd(
        val id: String,
        val title: String,
        val type: BoardPanelType,
        val content: String,
        val dock: String?,
        val index: Int?,
        val pinned: Boolean,
        val collapsed: Boolean,
        val background: Boolean,
        val bare: Boolean,
        val dockOnly: Boolean = false,
        val tray: Boolean = false,
        val presetId: String? = null,
        val userLocked: Boolean = false,
    ) : BoardOp

    data class PanelRemove(val id: String) : BoardOp
    data class PanelMove(val id: String, val index: Int) : BoardOp

    /** Changes only the fields that are given. */
    data class PanelSet(
        val id: String,
        val title: String? = null,
        val type: BoardPanelType? = null,
        val content: String? = null,
        val dock: String? = null,
        val pinned: Boolean? = null,
        val collapsed: Boolean? = null,
        val background: Boolean? = null,
        val bare: Boolean? = null,
        val dockOnly: Boolean? = null,
        val tray: Boolean? = null,
        val presetId: String? = null,
        val userLocked: Boolean? = null,
    ) : BoardOp

    /** Replaces one exact, unique occurrence inside a panel body (or its dock view). */
    data class PanelReplace(val id: String, val old: String, val new: String, val dock: Boolean) : BoardOp
    data class ThemeSet(val theme: JsonObject) : BoardOp
    data class ThemeMerge(val patch: JsonObject) : BoardOp
    data class Note(val text: String) : BoardOp

    companion object {
        /** Parses ops written by a model or a panel script; messages are meant to be shown back to the writer. */
        fun parseList(element: JsonElement): List<BoardOp> {
            val array = element as? JsonArray ?: throw BoardOpException("expected a JSON array of ops")
            return array.mapIndexed { index, item ->
                val obj = item as? JsonObject ?: throw BoardOpException("op #$index is not an object")
                try {
                    parse(obj)
                } catch (e: BoardOpException) {
                    throw BoardOpException("op #$index: ${e.message}")
                }
            }
        }

        fun parse(obj: JsonObject): BoardOp {
            fun str(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun requireStr(key: String) = str(key) ?: throw BoardOpException("missing string \"$key\"")
            // Panel bodies: component trees may come as JSON instead of JSON-in-a-string.
            fun body(key: String) = when (val value = obj[key]) {
                null, JsonNull -> null
                is JsonPrimitive -> value.takeIf { it.isString }?.content
                    ?: throw BoardOpException("\"$key\" must be a string or JSON")
                else -> value.toString()
            }
            fun bool(key: String) = (obj[key] as? JsonPrimitive)?.booleanOrNull
            fun type(key: String) = str(key)?.let { value ->
                when (value.lowercase()) {
                    "component" -> BoardPanelType.COMPONENT
                    "free" -> BoardPanelType.FREE
                    else -> throw BoardOpException("unknown panel type \"$value\" (component or free)")
                }
            }
            fun obj(key: String) = obj[key] as? JsonObject ?: throw BoardOpException("missing object \"$key\"")

            return when (val op = requireStr("op")) {
                "state.merge" -> StateMerge(obj("value"))
                "state.set" -> StateSet(obj("value"))
                "panel.add" -> PanelAdd(
                    id = requireStr("id"),
                    title = str("title").orEmpty(),
                    type = type("type") ?: throw BoardOpException("missing \"type\""),
                    content = body("content") ?: throw BoardOpException("missing \"content\""),
                    dock = body("dock"),
                    index = (obj["index"] as? JsonPrimitive)?.intOrNull,
                    pinned = bool("pinned") ?: false,
                    collapsed = bool("collapsed") ?: false,
                    background = bool("background") ?: false,
                    bare = bool("bare") ?: false,
                    dockOnly = bool("dockOnly") ?: false,
                    tray = bool("tray") ?: false,
                    presetId = str("presetId"),
                    userLocked = bool("userLocked") ?: false,
                )

                "panel.remove" -> PanelRemove(requireStr("id"))
                "panel.move" -> PanelMove(
                    requireStr("id"),
                    (obj["index"] as? JsonPrimitive)?.intOrNull ?: throw BoardOpException("missing integer \"index\""),
                )

                "panel.set" -> PanelSet(
                    id = requireStr("id"),
                    title = str("title"),
                    type = type("type"),
                    content = body("content"),
                    dock = body("dock"),
                    pinned = bool("pinned"),
                    collapsed = bool("collapsed"),
                    background = bool("background"),
                    bare = bool("bare"),
                    dockOnly = bool("dockOnly"),
                    tray = bool("tray"),
                    presetId = str("presetId"),
                    userLocked = bool("userLocked"),
                )

                "panel.replace" -> PanelReplace(
                    id = requireStr("id"),
                    old = requireStr("old"),
                    new = str("new") ?: throw BoardOpException("missing string \"new\""),
                    dock = bool("dock") ?: false,
                )

                "theme.set" -> ThemeSet(obj("value"))
                "theme.merge" -> ThemeMerge(obj("value"))
                "note" -> Note(requireStr("text"))
                else -> throw BoardOpException("unknown op \"$op\"")
            }
        }
    }
}

/** The outcome of applying a batch of ops: the new snapshot plus panel bodies it introduced. */
data class BoardEdit(
    val snapshot: BoardSnapshot,
    val newBlobs: Map<String, String>,
    val notes: List<String>,
)

/**
 * Applies [ops] atomically: any failing op throws [BoardOpException] and nothing changes.
 * [blob] looks up a panel body by hash.
 */
fun BoardSnapshot.apply(ops: List<BoardOp>, blob: (String) -> String): BoardEdit {
    var state = state
    var theme = theme
    val panels = panels.toMutableList()
    val blobs = mutableMapOf<String, String>()
    val notes = mutableListOf<String>()

    fun put(content: String): String {
        if (content.toByteArray().size > BoardLimits.PANEL_BYTES) {
            throw BoardOpException("panel body exceeds ${BoardLimits.PANEL_BYTES / 1024} KB")
        }
        return boardContentHash(content).also { blobs[it] = content }
    }

    fun body(hash: String) = blobs[hash] ?: blob(hash)
    fun indexOf(id: String) = panels.indexOfFirst { it.id == id }.takeIf { it >= 0 }
        ?: throw BoardOpException("no panel \"$id\"")

    for (op in ops) {
        when (op) {
            is BoardOp.StateMerge -> state = state.mergePatch(op.patch)
            is BoardOp.StateSet -> state = op.state
            is BoardOp.ThemeSet -> theme = op.theme
            is BoardOp.ThemeMerge -> theme = theme.mergePatch(op.patch)
            is BoardOp.Note -> notes += op.text
            is BoardOp.PanelAdd -> {
                if (panels.any { it.id == op.id }) throw BoardOpException("panel \"${op.id}\" already exists")
                if (op.id.isBlank()) throw BoardOpException("panel id is blank")
                if (op.id in BoardIdentifiers.RESERVED_JS_KEYS) throw BoardOpException("panel id \"${op.id}\" is reserved")
                val panel = BoardPanel(
                    id = op.id,
                    title = op.title,
                    type = op.type,
                    contentHash = put(op.content),
                    dockHash = op.dock?.takeIf { it.isNotBlank() }?.let(::put),
                    pinned = op.pinned,
                    collapsed = op.collapsed,
                    background = op.background,
                    bare = op.bare,
                    dockOnly = op.dockOnly,
                    tray = op.tray,
                    presetId = op.presetId,
                    userLocked = op.userLocked,
                )
                panels.add(op.index?.coerceIn(0, panels.size) ?: panels.size, panel)
            }

            is BoardOp.PanelRemove -> panels.removeAt(indexOf(op.id))
            is BoardOp.PanelMove -> {
                val panel = panels.removeAt(indexOf(op.id))
                panels.add(op.index.coerceIn(0, panels.size), panel)
            }

            is BoardOp.PanelSet -> {
                val i = indexOf(op.id)
                val old = panels[i]
                panels[i] = old.copy(
                    title = op.title ?: old.title,
                    type = op.type ?: old.type,
                    contentHash = op.content?.let(::put) ?: old.contentHash,
                    dockHash = when {
                        op.dock == null -> old.dockHash
                        op.dock.isBlank() -> null
                        else -> put(op.dock)
                    },
                    pinned = op.pinned ?: old.pinned,
                    collapsed = op.collapsed ?: old.collapsed,
                    background = op.background ?: old.background,
                    bare = op.bare ?: old.bare,
                    dockOnly = op.dockOnly ?: old.dockOnly,
                    tray = op.tray ?: old.tray,
                    presetId = op.presetId ?: old.presetId,
                    userLocked = op.userLocked ?: old.userLocked,
                )
            }

            is BoardOp.PanelReplace -> {
                val i = indexOf(op.id)
                val old = panels[i]
                val hash = if (op.dock) {
                    old.dockHash ?: throw BoardOpException("panel \"${op.id}\" has no dock view")
                } else {
                    old.contentHash
                }
                val text = body(hash)
                val first = text.indexOf(op.old)
                if (op.old.isEmpty() || first < 0) throw BoardOpException("text to replace not found in panel \"${op.id}\"")
                if (text.indexOf(op.old, first + 1) >= 0) {
                    throw BoardOpException("text to replace occurs more than once in panel \"${op.id}\"; include more context")
                }
                val replaced = put(text.replaceRange(first, first + op.old.length, op.new))
                panels[i] = if (op.dock) old.copy(dockHash = replaced) else old.copy(contentHash = replaced)
            }
        }
    }

    // The last panel that claimed the background keeps it.
    val backgroundId = panels.lastOrNull { it.background }?.id
    val normalized = panels.map { if (it.background && it.id != backgroundId) it.copy(background = false) else it }
    if (normalized.size > BoardLimits.MAX_PANELS) throw BoardOpException("a board holds at most ${BoardLimits.MAX_PANELS} panels")
    val stateBytes = JsonInstant.encodeToString(JsonObject.serializer(), state).toByteArray().size
    if (stateBytes > BoardLimits.STATE_BYTES) throw BoardOpException("state exceeds ${BoardLimits.STATE_BYTES / 1024} KB")
    val total = normalized.sumOf { panel ->
        body(panel.contentHash).toByteArray().size + (panel.dockHash?.let { body(it).toByteArray().size } ?: 0)
    } + stateBytes
    if (total > BoardLimits.BOARD_BYTES) throw BoardOpException("board exceeds ${BoardLimits.BOARD_BYTES / 1024} KB")

    val referenced = normalized.flatMap { listOfNotNull(it.contentHash, it.dockHash) }.toSet()
    return BoardEdit(
        snapshot = BoardSnapshot(panels = normalized, theme = theme, state = state),
        newBlobs = blobs.filterKeys { it in referenced },
        notes = notes,
    )
}

/** RFC 7386 JSON merge patch: objects merge recursively, null deletes, anything else replaces. */
fun JsonObject.mergePatch(patch: JsonObject): JsonObject {
    val result = toMutableMap()
    for ((key, value) in patch) {
        when {
            value is JsonNull -> result.remove(key)
            value is JsonObject -> result[key] = (result[key] as? JsonObject ?: JsonObject(emptyMap())).mergePatch(value)
            else -> result[key] = value
        }
    }
    return JsonObject(result)
}

/** Top-level keys whose value differs between two states; removed keys map to null. */
fun JsonObject.changedFrom(old: JsonObject): JsonObject {
    val changed = mutableMapOf<String, JsonElement>()
    for ((key, value) in this) if (old[key] != value) changed[key] = value
    for (key in old.keys) if (key !in this) changed[key] = JsonNull
    return JsonObject(changed)
}



data class BoardRevisionRef(
    val id: String,
    val conversationId: String?,
    val anchorMessageId: String?,
    val createdAt: Long,
)

/**
 * The revision a conversation shows: the newest revision anchored on the conversation's current
 * path, searching from the end, or [baseRevisionId] (the head when the conversation started using
 * the board) when nothing on the path wrote to it. Regenerating a reply therefore rolls the board
 * back until the new reply gets its own revision, and switching back to an old reply restores its.
 */
fun resolveBoardRevision(
    revisions: List<BoardRevisionRef>,
    conversationId: String,
    pathMessageIds: List<String>,
    baseRevisionId: String?,
): String? {
    val byAnchor = revisions
        .filter { it.conversationId == conversationId && it.anchorMessageId != null }
        .groupBy { it.anchorMessageId!! }
        .mapValues { (_, list) ->
            list.reduce { best, cur -> if (cur.createdAt >= best.createdAt) cur else best }.id
        }
    for (messageId in pathMessageIds.asReversed()) {
        byAnchor[messageId]?.let { return it }
    }
    return baseRevisionId
}

enum class BoardDockStyle { CARD, PILL, GLASS, BARE }

/** The heights the board sheet rests at, lowest first. HANDLE and DOCK are where it stays; TRAY and FULL are opened. */
enum class BoardDetent {
    HANDLE, DOCK, TRAY, FULL;

    val isRest: Boolean get() = this == HANDLE || this == DOCK
}

sealed interface BoardDockHeightSpec {
    data object Default : BoardDockHeightSpec
    data object Auto : BoardDockHeightSpec
    data class Fixed(val dp: Int) : BoardDockHeightSpec
}

object BoardDockLayout {
    const val MIN_HEIGHT_DP = 26
    const val MAX_HEIGHT_DP = 220
    const val MAX_SCREEN_RATIO = 0.30f
    const val MIN_TRAY_SCREEN_RATIO = 0.28f
    const val DEFAULT_TRAY_SCREEN_RATIO = 0.48f
    const val MAX_TRAY_SCREEN_RATIO = 0.72f

    fun parseDockHeightSpec(theme: JsonObject): BoardDockHeightSpec {
        val raw = theme["dockHeight"] as? JsonPrimitive ?: return BoardDockHeightSpec.Default
        if (!raw.isString) {
            val number = raw.doubleOrNull ?: return BoardDockHeightSpec.Default
            return if (number > 0.0 && number.isFinite()) BoardDockHeightSpec.Fixed(number.roundToInt()) else BoardDockHeightSpec.Default
        }
        val text = raw.content.trim().lowercase()
        if (text == "auto") return BoardDockHeightSpec.Auto
        val parsed = text.removeSuffix("dp").removeSuffix("px").trim().toDoubleOrNull()
        return if (parsed != null && parsed > 0.0 && parsed.isFinite()) BoardDockHeightSpec.Fixed(parsed.roundToInt()) else BoardDockHeightSpec.Default
    }

    fun parseDockStyle(theme: JsonObject): BoardDockStyle {
        val raw = (theme["dockStyle"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase()
        return when (raw) {
            "pill" -> BoardDockStyle.PILL
            "glass" -> BoardDockStyle.GLASS
            "bare" -> BoardDockStyle.BARE
            else -> BoardDockStyle.CARD
        }
    }

    fun parseDockInteractive(theme: JsonObject): Boolean =
        (theme["dockInteractive"] as? JsonPrimitive)?.booleanOrNull ?: true

    fun resolveDockCapDp(settings: BoardSettings, availableHeightDp: Float): Int {
        if (!availableHeightDp.isFinite() || availableHeightDp <= 0f) return 0
        val screenCap = (availableHeightDp * MAX_SCREEN_RATIO).toInt()
        val userCap = settings.dockMaxHeightDp.coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)
        return minOf(userCap, MAX_HEIGHT_DP, screenCap)
    }

    /**
     * Resolves the rendered status-bar height in dp, or null when the bar should fall back to the
     * collapsed handle (empty content with no pending frames, or available height cap below 26dp).
     */
    fun resolveDockHeightDp(
        settings: BoardSettings,
        theme: JsonObject,
        availableHeightDp: Float,
        measuredHeightDp: Int,
        requestedHeightDp: Int?,
        hasContent: Boolean,
        pendingFrames: Int,
        hasCustomDockContent: Boolean,
    ): Int? {
        val hardMax = resolveDockCapDp(settings, availableHeightDp)
        if (hardMax < MIN_HEIGHT_DP) return null
        if (!hasContent && pendingFrames <= 0) return null

        val spec = parseDockHeightSpec(theme)
        if (spec is BoardDockHeightSpec.Fixed) {
            return spec.dp.coerceIn(MIN_HEIGHT_DP, hardMax)
        }
        if (requestedHeightDp != null && requestedHeightDp > 0) {
            return requestedHeightDp.coerceIn(MIN_HEIGHT_DP, hardMax)
        }
        if (spec is BoardDockHeightSpec.Auto || hasCustomDockContent || settings.dockMaxLines <= 0) {
            val natural = if (measuredHeightDp > 0) measuredHeightDp else 36
            return natural.coerceIn(MIN_HEIGHT_DP, hardMax)
        }
        val legacyCap = (settings.dockMaxLines.coerceIn(1, 3) * 22 + 4).coerceAtMost(hardMax)
        if (legacyCap < MIN_HEIGHT_DP) return null
        val natural = if (measuredHeightDp > 0) measuredHeightDp else MIN_HEIGHT_DP
        return natural.coerceIn(MIN_HEIGHT_DP, legacyCap)
    }

    /**
     * The sheet's detent heights, lowest first, in one unit. [dock] is null when the status bar has no content; TRAY is
     * left out when it cannot stay [minGap] away from its neighbours, and [capAtDock] (the keyboard is up) leaves out
     * everything above DOCK.
     */
    fun sheetDetents(
        handle: Float,
        dock: Float?,
        tray: Float,
        full: Float,
        minGap: Float,
        capAtDock: Boolean,
    ): List<Pair<BoardDetent, Float>> = buildList {
        add(BoardDetent.HANDLE to handle)
        if (dock != null && dock > handle) add(BoardDetent.DOCK to dock)
        if (capAtDock) return@buildList
        val lower = last().second
        val top = maxOf(full, lower + 1f)
        val trayHeight = maxOf(tray, lower + minGap)
        if (trayHeight <= top - minGap) add(BoardDetent.TRAY to trayHeight)
        add(BoardDetent.FULL to top)
    }

    /**
     * Where a sheet released at [height] goes after a drag that began at [start]; [velocity] is positive upwards.
     * A fling goes to the next detent past [height] in its direction, so one fling moves one detent. A slow release
     * within the first gap commits to the neighbour once it is [minCommit] away (30% of the gap, at most half of it),
     * else returns to [start]; past the first gap the nearest detent wins, ties going the way the drag went.
     */
    fun settleDetent(
        detents: List<Pair<BoardDetent, Float>>,
        start: BoardDetent,
        height: Float,
        velocity: Float,
        flingVelocity: Float,
        minCommit: Float,
    ): BoardDetent {
        if (abs(velocity) >= flingVelocity) {
            return if (velocity > 0f) {
                detents.firstOrNull { it.second > height + 0.5f }?.first ?: detents.last().first
            } else {
                detents.lastOrNull { it.second < height - 0.5f }?.first ?: detents.first().first
            }
        }
        val startHeight = detents.firstOrNull { it.first == start }?.second
            ?: return detents.minBy { abs(it.second - height) }.first
        val delta = height - startHeight
        if (abs(delta) < 0.5f) return start
        val neighbour = if (delta > 0f) {
            detents.firstOrNull { it.second > startHeight }
        } else {
            detents.lastOrNull { it.second < startHeight }
        } ?: return start
        val gap = abs(neighbour.second - startHeight)
        if (abs(delta) <= gap) {
            val threshold = (gap * 0.3f).coerceIn(minOf(minCommit, gap * 0.5f), gap * 0.5f)
            return if (abs(delta) >= threshold) neighbour.first else start
        }
        return detents.minWith(compareBy({ abs(it.second - height) }, { if (delta > 0f) -it.second else it.second })).first
    }

    /** Maximum width of the status bar and mini canvas on tablets / landscape screens. */
    const val WIDE_SHEET_MAX_WIDTH_DP = 640f

    /**
     * Resolves the horizontal sheet width in pixels: narrow screens stay full-width, while screens
     * wider than [maxSheetWidthPx] stay centered at [maxSheetWidthPx] across handle/dock/tray and
     * expand smoothly to [containerWidthPx] as [fullProgress] moves from 0 to 1.
     */
    fun resolveSheetWidthPx(
        containerWidthPx: Float,
        maxSheetWidthPx: Float,
        fullProgress: Float,
    ): Float {
        if (!containerWidthPx.isFinite() || containerWidthPx <= 0f) return 0f
        if (!maxSheetWidthPx.isFinite() || maxSheetWidthPx <= 0f || containerWidthPx <= maxSheetWidthPx) {
            return containerWidthPx
        }
        val t = fullProgress.coerceIn(0f, 1f)
        return maxSheetWidthPx + (containerWidthPx - maxSheetWidthPx) * t
    }

    /** Resolves target pull-up tray height in dp clamped to [28%..72%] of [availableHeightDp]. */
    fun resolveTrayHeightDp(theme: JsonObject, availableHeightDp: Float): Float {
        if (!availableHeightDp.isFinite() || availableHeightDp <= 0f) return 0f
        val minDp = availableHeightDp * MIN_TRAY_SCREEN_RATIO
        val maxDp = availableHeightDp * MAX_TRAY_SCREEN_RATIO
        val raw = theme["trayHeight"] as? JsonPrimitive
        val desired = when {
            raw == null -> availableHeightDp * DEFAULT_TRAY_SCREEN_RATIO
            !raw.isString -> {
                val n = raw.doubleOrNull
                when {
                    n == null || !n.isFinite() || n <= 0.0 -> availableHeightDp * DEFAULT_TRAY_SCREEN_RATIO
                    n <= 1.0 -> availableHeightDp * n.toFloat()
                    else -> n.toFloat()
                }
            }
            else -> {
                val text = raw.content.trim().lowercase()
                when {
                    text.endsWith("%") -> text.removeSuffix("%").trim().toFloatOrNull()?.let { availableHeightDp * (it / 100f) }
                    else -> text.removeSuffix("dp").removeSuffix("px").trim().toFloatOrNull()?.let { if (it <= 1f) availableHeightDp * it else it }
                } ?: (availableHeightDp * DEFAULT_TRAY_SCREEN_RATIO)
            }
        }
        return desired.coerceIn(minDp, maxDp)
    }
}

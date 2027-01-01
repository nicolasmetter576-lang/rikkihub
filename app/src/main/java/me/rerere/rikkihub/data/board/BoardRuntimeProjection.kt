package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.utils.JsonInstant

enum class BoardMode(val wire: String) {
    FOCUS("focus"),
    FLOAT("float"),
    DOCK("dock"),
    TRAY("tray"),
    BACKGROUND("background"),
}

data class BoardMapTarget(
    val panelId: String?,
    val layerId: String,
)

data class EntityMapActions(
    val showLocate: Boolean,
    val childMapTarget: BoardMapTarget?,
    val childMapLayerId: String? = null,
    val childMapPanelExplicit: Boolean = false,
)

/** A panel with the user's own arrangement applied. */
data class DisplayPanel(
    val id: String,
    val title: String,
    val type: BoardPanelType,
    val content: String,
    val dock: String?,
    val pinned: Boolean,
    val collapsed: Boolean,
    val background: Boolean,
    val bare: Boolean,
    val dockOnly: Boolean = false,
    val tray: Boolean = false,
    val presetId: String? = null,
    val userLocked: Boolean = false,
)

fun BoardView.displayPanels(): List<DisplayPanel> {
    val byId = snapshot.panels.associateBy { it.id }
    val ordered = layout.order.mapNotNull { byId[it] } + snapshot.panels.filter { it.id !in layout.order }
    return ordered.map { panel ->
        DisplayPanel(
            id = panel.id,
            title = panel.title,
            type = panel.type,
            content = blobs[panel.contentHash].orEmpty(),
            dock = panel.dockHash?.let { blobs[it] }?.takeIf { it.isNotBlank() },
            pinned = layout.pinned[panel.id] ?: (panel.pinned || panel.dockOnly),
            collapsed = layout.collapsed[panel.id] ?: panel.collapsed,
            background = panel.background,
            bare = panel.bare,
            dockOnly = panel.dockOnly,
            tray = panel.tray,
            presetId = panel.presetId,
            userLocked = panel.userLocked,
        )
    }
}

/** Panels eligible to render in the status bar (dock). */
fun List<DisplayPanel>.dockEligiblePanels(): List<DisplayPanel> = filter { panel ->
    panel.pinned && (
        panel.type == BoardPanelType.COMPONENT ||
            !panel.dock.isNullOrBlank() ||
            (panel.dockOnly && panel.content.isNotBlank())
        )
}

fun List<DisplayPanel>.hasCustomDockContent(): Boolean =
    any { !it.dock.isNullOrBlank() || it.dockOnly }

/**
 * Appends explicit `_map_units` orphan cleanup ops when user-initiated [ops] delete or structurally edit a panel.
 */
internal fun expandUserOpsWithOrphanCleanup(
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
    ops: List<BoardOp>,
): List<BoardOp> {
    val mayOrphanUnits = ops.any { op ->
        op is BoardOp.PanelRemove ||
            op is BoardOp.PanelReplace ||
            (op is BoardOp.PanelSet && (op.content != null || op.type != null || op.dock != null))
    }
    if (!mayOrphanUnits) return ops
    val edit = snapshot.apply(ops) { hash -> blobs[hash] ?: error("missing blob $hash") }
    val afterBlobs = blobs + edit.newBlobs
    val cleanup = BoardMap.appendOrphanUnitCleanupOps(snapshot, edit.snapshot, blobs, afterBlobs)
    return if (cleanup.isEmpty()) ops else ops + cleanup
}

private val FORBIDDEN_PLAYER_KEYS = setOf("hiddenEntity", "hiddenItem", "hiddenOnly", "_redacted")

private fun splitSafeStatePath(path: String): List<String>? {
    val parts = path.trim().split('.')
    if (parts.isEmpty() || parts.size > 8) return null
    if (parts.any {
            it.isBlank() || it in BoardIdentifiers.RESERVED_JS_KEYS ||
                BoardStateFilter.isSecretKey(it) || it in FORBIDDEN_PLAYER_KEYS
        }
    ) return null
    return parts
}

private fun readJsonAtPath(root: JsonObject, parts: List<String>, rejectHiddenAncestors: Boolean = false): JsonElement? {
    var cur: JsonElement = root
    for (seg in parts) {
        val obj = cur as? JsonObject ?: return null
        if (rejectHiddenAncestors && cur !== root && BoardStateFilter.isHiddenObject(obj)) return null
        cur = obj[seg] ?: return null
    }
    return cur
}

private fun wrapJsonPatch(parts: List<String>, leaf: JsonElement): JsonObject {
    var cur: JsonElement = leaf
    for (i in parts.indices.reversed()) {
        cur = JsonObject(mapOf(parts[i] to cur))
    }
    return cur as JsonObject
}

/**
 * Builds a single-field patch for one row identified by unique string `id` inside an authoritative state array.
 * Rejects missing/duplicate IDs, reserved/secret keys, and (in player view) hidden ancestor objects or hidden rows.
 */
internal fun compilePatchItemOp(
    state: JsonObject,
    arrayPath: String,
    rowId: String,
    field: String,
    value: JsonElement,
    revealHidden: Boolean = true,
): BoardOp.StateMerge? {
    val parts = splitSafeStatePath(arrayPath) ?: return null
    if (!revealHidden && parts.any { it.startsWith("_") }) return null
    val cleanField = field.trim()
    if (cleanField.isEmpty() || cleanField == "id" || cleanField.startsWith("_") ||
        cleanField in BoardIdentifiers.RESERVED_JS_KEYS ||
        BoardStateFilter.isSecretKey(cleanField) ||
        cleanField in FORBIDDEN_PLAYER_KEYS
    ) return null
    val arr = readJsonAtPath(state, parts, rejectHiddenAncestors = !revealHidden) as? JsonArray ?: return null
    val matches = arr.indices.filter { idx ->
        val obj = arr[idx] as? JsonObject ?: return@filter false
        (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content == rowId
    }
    if (matches.size != 1) return null
    val targetIdx = matches[0]
    val oldRow = arr[targetIdx] as JsonObject
    if (!revealHidden && BoardStateFilter.isHiddenObject(oldRow)) return null
    if (!revealHidden) {
        val shown = BoardStateFilter.filterForViewer(oldRow, revealHidden = false).state
        if (shown[cleanField] != oldRow[cleanField] || containsForbiddenPlayerKey(value)) return null
    }
    if (oldRow[cleanField] == value) return null
    val updatedRow = JsonObject(oldRow + (cleanField to value))
    val updatedArr = JsonArray(arr.mapIndexed { idx, el -> if (idx == targetIdx) updatedRow else el })
    return BoardOp.StateMerge(wrapJsonPatch(parts, updatedArr))
}

/**
 * Atomically advances an initiative active pointer (numeric index or string row ID) and optionally increments/decrements
 * a round counter on wrap-around, skipping hidden rows in non-GM view.
 */
internal fun compileAdvanceTurnOp(
    state: JsonObject,
    entriesPath: String,
    activePath: String,
    roundPath: String?,
    delta: Int,
    revealHidden: Boolean,
): BoardOp.StateMerge? {
    if (delta == 0) return null
    val step = if (delta > 0) 1 else -1
    val entryParts = splitSafeStatePath(entriesPath) ?: return null
    val activeParts = splitSafeStatePath(activePath) ?: return null
    val roundParts = roundPath?.takeIf { it.isNotBlank() }?.let { splitSafeStatePath(it) ?: return null }
    if (!revealHidden && (entryParts.any { it.startsWith("_") } || activeParts.any { it.startsWith("_") } ||
            roundParts?.any { it.startsWith("_") } == true)
    ) return null
    val entries = readJsonAtPath(state, entryParts, rejectHiddenAncestors = !revealHidden) as? JsonArray ?: return null
    if (entries.isEmpty()) return null
    val visibleIndices = if (revealHidden) {
        entries.indices.toList()
    } else {
        entries.indices.filter { idx ->
            val obj = entries[idx] as? JsonObject
            obj == null || !BoardStateFilter.isHiddenObject(obj)
        }
    }
    if (visibleIndices.isEmpty()) return null

    val activeValue = readJsonAtPath(state, activeParts)
    if (!revealHidden && activeValue != null &&
        (activeValue !is JsonPrimitive || readJsonAtPath(state, activeParts, true) == null)
    ) return null
    val curActive = activeValue as? JsonPrimitive
    val byId = curActive != null && curActive.isString && curActive.content.isNotBlank()
    val curVisiblePos = if (byId) {
        val wantedId = curActive.content
        visibleIndices.indexOfFirst { idx ->
            ((entries[idx] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull == wantedId
        }.let { if (it >= 0) it else 0 }
    } else {
        val curIndex = curActive?.intOrNull ?: 0
        visibleIndices.indexOf(curIndex).let { if (it >= 0) it else 0 }
    }
    val rawNextPos = curVisiblePos + step
    val wrappedForward = rawNextPos >= visibleIndices.size
    val wrappedBackward = rawNextPos < 0
    val nextPos = ((rawNextPos % visibleIndices.size) + visibleIndices.size) % visibleIndices.size
    val nextEntryIdx = visibleIndices[nextPos]
    val nextActiveValue: JsonPrimitive = if (byId) {
        val nextId = ((entries[nextEntryIdx] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
            ?: nextEntryIdx.toString()
        JsonPrimitive(nextId)
    } else {
        JsonPrimitive(nextEntryIdx)
    }

    var patch = wrapJsonPatch(activeParts, nextActiveValue)
    if (roundParts != null && (wrappedForward || wrappedBackward)) {
        val roundValue = readJsonAtPath(state, roundParts)
        if (!revealHidden && roundValue != null &&
            (roundValue !is JsonPrimitive || readJsonAtPath(state, roundParts, true) == null)
        ) return null
        val curRound = (roundValue as? JsonPrimitive)?.intOrNull ?: 1
        val nextRound = (curRound + if (wrappedForward) 1 else -1).coerceAtLeast(1)
        patch = patch.mergePatch(wrapJsonPatch(roundParts, JsonPrimitive(nextRound)))
    }
    return BoardOp.StateMerge(patch)
}

private fun containsForbiddenPlayerKey(element: JsonElement): Boolean = when (element) {
    is JsonObject -> element.entries.any { (k, v) ->
        k in BoardIdentifiers.RESERVED_JS_KEYS ||
            BoardStateFilter.isSecretKey(k) ||
            k in FORBIDDEN_PLAYER_KEYS ||
            containsForbiddenPlayerKey(v)
    }
    is JsonArray -> element.any(::containsForbiddenPlayerKey)
    is JsonPrimitive, JsonNull -> false
}

private fun hiddenStateDiff(full: JsonElement, visible: JsonElement?): JsonElement? {
    if (full == visible) return null
    if (full !is JsonObject || visible !is JsonObject) return full
    return JsonObject(buildMap {
        full.forEach { (key, value) -> hiddenStateDiff(value, visible[key])?.let { put(key, it) } }
    })
}

/**
 * Validates that a player-submitted `setState` (`StateMerge`) patch never reads, probes, modifies,
 * deletes, or reveals hidden/fogged state while still allowing writes to visible keys and genuinely new
 * non-secret keys (e.g. an uninitialized interactive toggle).
 */
internal fun validatePlayerStatePatch(
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
    patch: JsonObject,
) {
    val beforeFiltered = BoardStateFilter.filterForViewer(snapshot.state, revealHidden = false, emitRedactedFlags = false)
    val fogHidden = BoardMap.collectFogOnlyHiddenEntityIds(
        snapshot = snapshot,
        blobs = blobs,
        state = snapshot.state,
        revealHidden = false,
        omittedEntityIds = beforeFiltered.omittedEntityIds,
    )
    val excludedEntities = beforeFiltered.omittedEntityIds + fogHidden
    val visibleBefore = BoardMap.fogFilterState(
        snapshot = snapshot,
        blobs = blobs,
        state = beforeFiltered.state,
        revealHidden = false,
        omittedEntityIds = excludedEntities,
    )

    fun reject(): Nothing = throw BoardOpException(BoardPlayerView.UNAVAILABLE)

    fun checkObject(full: JsonObject, visible: JsonObject, p: JsonObject, parentKey: String?) {
        for ((key, value) in p) {
            if (key in BoardIdentifiers.RESERVED_JS_KEYS ||
                BoardStateFilter.isSecretKey(key) ||
                key in FORBIDDEN_PLAYER_KEYS ||
                key.startsWith("_")
            ) reject()
            if (parentKey == "_entities" && key in excludedEntities) reject()
            val old = full[key]
            val shown = visible[key]
            when {
                old != null && shown == null -> reject() // key exists in full state but is hidden from player
                old == null && shown == null -> {
                    if (value == JsonNull || containsForbiddenPlayerKey(value)) reject()
                }
                value is JsonObject && old is JsonObject && shown is JsonObject -> {
                    checkObject(old, shown, value, key)
                }
                old != shown -> reject() // mixed array or partially redacted subtree
                containsForbiddenPlayerKey(value) -> reject()
            }
        }
    }

    checkObject(snapshot.state, visibleBefore, patch, null)

    val mergedState = snapshot.state.mergePatch(patch)
    val nextSnapshot = snapshot.copy(state = mergedState)
    val afterFiltered = BoardStateFilter.filterForViewer(mergedState, revealHidden = false, emitRedactedFlags = false)
    val afterFogHidden = BoardMap.collectFogOnlyHiddenEntityIds(
        snapshot = nextSnapshot,
        blobs = blobs,
        state = mergedState,
        revealHidden = false,
        omittedEntityIds = afterFiltered.omittedEntityIds,
    )
    val afterExcluded = afterFiltered.omittedEntityIds + afterFogHidden
    val visibleAfter = BoardMap.fogFilterState(
        snapshot = nextSnapshot,
        blobs = blobs,
        state = afterFiltered.state,
        revealHidden = false,
        omittedEntityIds = afterExcluded,
    )
    if (hiddenStateDiff(snapshot.state, visibleBefore) != hiddenStateDiff(mergedState, visibleAfter) ||
        excludedEntities != afterExcluded
    ) reject()
}

/**
 * Read-only projection that maps any crashed/orphaned `"generating"` media slot whose `requestId` is
 * no longer in [activeRequestIds] back to `"idle"` without writing to the database.
 */
internal fun projectStaleGeneratingSlots(
    state: JsonObject,
    activeRequestIds: Set<String>,
): JsonObject {
    if ("mediaSlots" !in state && "_mediaGen" !in state) return state

    fun projectContainer(obj: JsonObject, depth: Int): JsonObject {
        if (depth > 6) return obj
        var changed = false
        val out = LinkedHashMap<String, JsonElement>(obj.size)
        val status = (obj["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val stale = status == "generating" && run {
            val reqId = (obj["requestId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            reqId == null || reqId !in activeRequestIds
        }
        for ((k, v) in obj) {
            when {
                stale && k == "status" -> {
                    out[k] = JsonPrimitive("idle")
                    changed = true
                }
                stale && k == "requestId" -> {
                    changed = true
                }
                v is JsonObject -> {
                    val projected = projectContainer(v, depth + 1)
                    if (projected !== v) changed = true
                    out[k] = projected
                }
                else -> out[k] = v
            }
        }
        return if (changed) JsonObject(out) else obj
    }

    var changed = false
    val next = LinkedHashMap<String, JsonElement>(state.size)
    for ((k, v) in state) {
        if ((k == "mediaSlots" || k == "_mediaGen") && v is JsonObject) {
            val projected = projectContainer(v, 0)
            if (projected !== v) changed = true
            next[k] = projected
        } else {
            next[k] = v
        }
    }
    return if (changed) JsonObject(next) else state
}

/** Filters namespaced corkboard position keys (`cb:<path>:<noteId>`) so hidden/omitted note IDs never leak to player WebView. */
internal fun filterLocalForViewer(
    local: Map<String, JsonObject>,
    viewerState: JsonObject,
    revealHidden: Boolean,
    omittedEntityIds: Set<String>,
): JsonObject {
    if (revealHidden || local.isEmpty()) return JsonObject(local)
    val visibleIds = HashSet<String>()
    fun collectIds(el: JsonElement) {
        when (el) {
            is JsonArray -> el.forEach(::collectIds)
            is JsonObject -> {
                (el["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(visibleIds::add)
                (el["entityId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(visibleIds::add)
                el.forEach { (k, v) ->
                    if (k == "_entities" && v is JsonObject) visibleIds.addAll(v.keys)
                    collectIds(v)
                }
            }
            else -> Unit
        }
    }
    collectIds(viewerState)
    val filtered = local.mapValues { (_, panelObj) ->
        JsonObject(
            panelObj.filterKeys { key ->
                if (!key.startsWith("cb:")) return@filterKeys true
                val noteId = key.removePrefix("cb:").substringAfter(':', "")
                noteId.isNotEmpty() && noteId !in omittedEntityIds && noteId in visibleIds
            }
        )
    }
    return JsonObject(filtered)
}

private class ViewerProjectionEntry(
    val snapshot: BoardSnapshot,
    val blobs: Map<String, String>,
    val revealHidden: Boolean,
    val blobsSize: Int,
    val omittedEntityIds: Set<String>,
    val fogFilteredState: JsonObject,
    val projectedComponentBlobs: Map<String, String>,
    @Volatile var liveReachableAssets: Set<String>? = null,
)

private const val VIEWER_PROJECTION_CACHE_MAX = 8
private val viewerProjectionCache = ArrayDeque<ViewerProjectionEntry>(VIEWER_PROJECTION_CACHE_MAX)

private fun getOrComputeViewerProjection(
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
    revealHidden: Boolean,
): ViewerProjectionEntry {
    val size = blobs.size
    synchronized(viewerProjectionCache) {
        for (i in viewerProjectionCache.indices) {
            val entry = viewerProjectionCache[i]
            if (entry.snapshot === snapshot &&
                entry.blobs === blobs &&
                entry.revealHidden == revealHidden &&
                entry.blobsSize == size
            ) {
                if (i != viewerProjectionCache.lastIndex) {
                    viewerProjectionCache.removeAt(i)
                    viewerProjectionCache.addLast(entry)
                }
                return entry
            }
        }
    }
    val filtered = BoardStateFilter.filterForViewer(
        state = snapshot.state,
        revealHidden = revealHidden,
        emitRedactedFlags = true,
    )
    val fogFiltered = BoardMap.fogFilterState(
        snapshot = snapshot,
        blobs = blobs,
        state = filtered.state,
        revealHidden = revealHidden,
        omittedEntityIds = filtered.omittedEntityIds,
    )
    val projectedBlobs = if (revealHidden) {
        emptyMap()
    } else {
        buildMap {
            for (panel in snapshot.panels) {
                if (panel.type != BoardPanelType.COMPONENT) continue
                val contentHash = panel.contentHash
                if (contentHash !in this) {
                    blobs[contentHash]?.let { put(contentHash, BoardMap.projectMapForViewer(it, revealHidden = false)) }
                }
                val dockHash = panel.dockHash
                if (dockHash != null && dockHash !in this) {
                    blobs[dockHash]?.let { put(dockHash, BoardMap.projectMapForViewer(it, revealHidden = false)) }
                }
            }
        }
    }
    val created = ViewerProjectionEntry(
        snapshot = snapshot,
        blobs = blobs,
        revealHidden = revealHidden,
        blobsSize = size,
        omittedEntityIds = filtered.omittedEntityIds,
        fogFilteredState = fogFiltered,
        projectedComponentBlobs = projectedBlobs,
    )
    synchronized(viewerProjectionCache) {
        for (i in viewerProjectionCache.indices) {
            val existing = viewerProjectionCache[i]
            if (existing.snapshot === snapshot &&
                existing.blobs === blobs &&
                existing.revealHidden == revealHidden &&
                existing.blobsSize == size
            ) {
                return existing
            }
        }
        if (viewerProjectionCache.size >= VIEWER_PROJECTION_CACHE_MAX) {
            viewerProjectionCache.removeFirst()
        }
        viewerProjectionCache.addLast(created)
    }
    return created
}

fun boardPayload(
    view: BoardView,
    mode: BoardMode,
    vars: Map<String, String>,
    labels: Map<String, String>,
    panelId: String? = null,
    trayView: String = "auto",
    recentDice: JsonArray = JsonArray(emptyList()),
    powerSaveMode: Boolean = false,
    activeMediaGenRequestIds: Set<String>? = null,
): JsonObject {
    val revealHidden = view.settings.revealHidden
    val projection = getOrComputeViewerProjection(view.snapshot, view.blobs, revealHidden)
    val viewerState = if (activeMediaGenRequestIds != null) {
        projectStaleGeneratingSlots(projection.fogFilteredState, activeMediaGenRequestIds)
    } else {
        projection.fogFilteredState
    }
    val viewerLocal = filterLocalForViewer(
        local = view.layout.local,
        viewerState = viewerState,
        revealHidden = revealHidden,
        omittedEntityIds = projection.omittedEntityIds,
    )
    val panelRecordsById = if (!revealHidden) view.snapshot.panels.associateBy { it.id } else emptyMap()
    return JsonObject(
        mapOf(
            "mode" to JsonPrimitive(mode.wire),
            "boardId" to JsonPrimitive(view.board.id),
            "panelId" to (panelId?.let(::JsonPrimitive) ?: JsonNull),
            "revisionId" to (view.revision?.id?.let(::JsonPrimitive) ?: JsonNull),
            "parentRevisionId" to (view.revision?.parentRevisionId?.let(::JsonPrimitive) ?: JsonNull),
            "revisionSource" to (view.revision?.source?.let(::JsonPrimitive) ?: JsonNull),
            "trayView" to JsonPrimitive(trayView),
            "revealHidden" to JsonPrimitive(revealHidden),
            "ambientEnabled" to JsonPrimitive(view.settings.ambientEnabled && !powerSaveMode),
            "dice" to recentDice,
            "panels" to JsonArray(view.displayPanels().map { p ->
                val panelRecord = panelRecordsById[p.id]
                val projectedContent = if (!revealHidden && p.type == BoardPanelType.COMPONENT && panelRecord != null) {
                    projection.projectedComponentBlobs[panelRecord.contentHash].orEmpty()
                } else {
                    p.content
                }
                val projectedDock = if (!revealHidden && p.type == BoardPanelType.COMPONENT && p.dock != null && panelRecord?.dockHash != null) {
                    projection.projectedComponentBlobs[panelRecord.dockHash] ?: p.dock
                } else {
                    p.dock
                }
                JsonObject(
                    mapOf(
                        "id" to JsonPrimitive(p.id),
                        "title" to JsonPrimitive(p.title),
                        "type" to JsonPrimitive(p.type.name),
                        "content" to JsonPrimitive(projectedContent),
                        "dock" to (projectedDock?.let(::JsonPrimitive) ?: JsonNull),
                        "pinned" to JsonPrimitive(p.pinned),
                        "collapsed" to JsonPrimitive(p.collapsed),
                        "background" to JsonPrimitive(p.background),
                        "bare" to JsonPrimitive(p.bare),
                        "dockOnly" to JsonPrimitive(p.dockOnly),
                        "tray" to JsonPrimitive(p.tray),
                        "presetId" to (p.presetId?.let(::JsonPrimitive) ?: JsonNull),
                        "userLocked" to JsonPrimitive(p.userLocked),
                    )
                )
            }),
            "state" to viewerState,
            "theme" to view.snapshot.theme,
            "vars" to JsonObject(vars.mapValues { JsonPrimitive(it.value) }),
            "labels" to JsonObject(labels.mapValues { JsonPrimitive(it.value) }),
            "local" to viewerLocal,
        )
    )
}

private fun JsonObject.str(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()

internal fun collectBodyMapLayersByPanel(
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
): Map<String, List<String>> {
    val bodyMapLayersByPanel = linkedMapOf<String, LinkedHashSet<String>>()
    for (panel in snapshot.panels) {
        if (panel.type != BoardPanelType.COMPONENT) continue
        for (loc in BoardMap.walkPanelV2Maps(panel, blobs::get)) {
            if (!loc.inDock) {
                val ids = bodyMapLayersByPanel.getOrPut(panel.id) { linkedSetOf() }
                BoardMap.layers(loc.node).mapNotNullTo(ids) { layer ->
                    (layer["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                }
            }
        }
    }
    return bodyMapLayersByPanel.mapValues { it.value.toList() }
}

internal fun resolveEntityMapActions(
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
    fogFilteredState: JsonObject,
    revealHidden: Boolean,
    entityId: String,
    entity: JsonObject,
    fromPanelId: String?,
): EntityMapActions {
    var hasRawV2Marker = false
    var hasVisibleV2Marker = false
    val bodyMapLayersByPanel = linkedMapOf<String, LinkedHashSet<String>>()

    for (panel in snapshot.panels) {
        if (panel.type != BoardPanelType.COMPONENT) continue
        for (loc in BoardMap.walkPanelV2Maps(panel, blobs::get)) {
            if (!hasRawV2Marker) {
                hasRawV2Marker = BoardMap.markers(loc.node, panel.id, snapshot.state).any { m ->
                    m.str("entityId") == entityId || m.str("id") == entityId
                }
            }
            if (!hasVisibleV2Marker) {
                hasVisibleV2Marker = BoardMap.markers(loc.node, panel.id, fogFilteredState).any { m ->
                    m.str("entityId") == entityId || m.str("id") == entityId
                }
            }
            if (!loc.inDock) {
                val ids = bodyMapLayersByPanel.getOrPut(panel.id) { linkedSetOf() }
                BoardMap.layers(loc.node).mapNotNullTo(ids) { layer ->
                    (layer["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                }
            }
        }
    }

    val allMarkersFogged = !revealHidden && hasRawV2Marker && !hasVisibleV2Marker
    val showLocate = !allMarkersFogged

    var childTarget: BoardMapTarget? = null
    var childMapLayerId: String? = null
    var childMapPanelExplicit = false
    if (!allMarkersFogged) {
        val rawChild = entity["childMap"]
        val declaredPanelId: String?
        val declaredLayerId: String?
        when (rawChild) {
            is JsonPrimitive -> {
                declaredPanelId = null
                declaredLayerId = rawChild.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
            is JsonObject -> {
                declaredPanelId = (rawChild["panelId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                declaredLayerId = (rawChild["layerId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
            else -> {
                declaredPanelId = null
                declaredLayerId = null
            }
        }
        if (declaredPanelId != null) {
            childMapPanelExplicit = true
            val panelLayers = bodyMapLayersByPanel[declaredPanelId]
            if (panelLayers != null && panelLayers.isNotEmpty()) {
                val resolvedLayer = when {
                    declaredLayerId == null -> panelLayers.first()
                    declaredLayerId in panelLayers -> declaredLayerId
                    else -> null
                }
                if (resolvedLayer != null) {
                    childTarget = BoardMapTarget(declaredPanelId, resolvedLayer)
                    childMapLayerId = resolvedLayer
                }
            }
        } else if (declaredLayerId != null) {
            childMapLayerId = declaredLayerId
            val preferred = fromPanelId?.takeIf { bodyMapLayersByPanel[it]?.contains(declaredLayerId) == true }
            val resolvedPanel = preferred ?: bodyMapLayersByPanel.entries.firstOrNull { declaredLayerId in it.value }?.key
            if (resolvedPanel != null) {
                childTarget = BoardMapTarget(resolvedPanel, declaredLayerId)
            }
        }
    }
    return EntityMapActions(
        showLocate = showLocate,
        childMapTarget = childTarget,
        childMapLayerId = childMapLayerId,
        childMapPanelExplicit = childMapPanelExplicit,
    )
}

private val LIVE_ASSET_REF_REGEX = Regex("(?<![A-Za-z0-9_])asset:([\\w-][\\w.-]{0,79})")
private val LIVE_FREE_ASSET_CALL_REGEX = Regex("""board\.asset\(\s*["']([\w-][\w.-]{0,79})["']\s*\)""")

private fun collectAssetMatches(text: String, regex: Regex, out: MutableSet<String>) {
    if (text.isEmpty()) return
    regex.findAll(text).forEach { match ->
        val name = match.groupValues[1]
        if (BoardReachableAssets.isValidAssetName(name)) out.add(name)
    }
}

private fun collectFreeExplicitAssetRefs(snapshot: BoardSnapshot, blobs: Map<String, String>): Set<String> {
    val out = LinkedHashSet<String>()
    for (panel in snapshot.panels) {
        if (panel.type != BoardPanelType.FREE) continue
        blobs[panel.contentHash]?.let {
            collectAssetMatches(it, LIVE_ASSET_REF_REGEX, out)
            collectAssetMatches(it, LIVE_FREE_ASSET_CALL_REGEX, out)
        }
        panel.dockHash?.let(blobs::get)?.let {
            collectAssetMatches(it, LIVE_ASSET_REF_REGEX, out)
            collectAssetMatches(it, LIVE_FREE_ASSET_CALL_REGEX, out)
        }
    }
    return out
}

private fun collectAssetsFromJson(element: JsonElement, out: MutableSet<String>) {
    when (element) {
        is JsonPrimitive -> if (element.isString) collectAssetMatches(element.content, LIVE_ASSET_REF_REGEX, out)
        is JsonArray -> element.forEach { collectAssetsFromJson(it, out) }
        is JsonObject -> element.values.forEach { collectAssetsFromJson(it, out) }
    }
}

private fun collectAssetsFromJsonOrText(raw: String, out: MutableSet<String>) {
    val parsed = runCatching { JsonInstant.parseToJsonElement(raw) }.getOrNull()
    if (parsed != null) {
        collectAssetsFromJson(parsed, out)
    } else {
        collectAssetMatches(raw, LIVE_ASSET_REF_REGEX, out)
    }
}

private fun collectReferencedAssetNamesFromProjection(
    snapshot: BoardSnapshot,
    projection: ViewerProjectionEntry,
): Set<String> {
    val out = LinkedHashSet<String>()
    collectAssetsFromJson(projection.fogFilteredState, out)
    for (panel in snapshot.panels) {
        if (panel.type != BoardPanelType.COMPONENT) continue
        projection.projectedComponentBlobs[panel.contentHash]?.let { collectAssetsFromJsonOrText(it, out) }
        panel.dockHash?.let(projection.projectedComponentBlobs::get)?.let { collectAssetsFromJsonOrText(it, out) }
    }
    return out
}

/**
 * Computes viewer-reachable board assets for a LIVE web view (where FREE panels are rendered in
 * sandboxed iframes). Uses set algebra so assets shared between a visible panel and a hidden entity
 * are never wrongly stripped, while assets referenced ONLY inside hidden entities or unrevealed fog
 * zones are blocked in player mode (`!revealHidden`).
 */
internal fun collectLiveReachableAssetNames(
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
    revealHidden: Boolean,
): Set<String> {
    if (revealHidden) {
        return BoardReachableAssets.collectReferencedAssetNames(snapshot, blobs, revealHidden = true)
    }
    val projection = getOrComputeViewerProjection(snapshot, blobs, revealHidden = false)
    projection.liveReachableAssets?.let { return it }
    val visibleBase = collectReferencedAssetNamesFromProjection(snapshot, projection)
    val freeExplicit = collectFreeExplicitAssetRefs(snapshot, blobs)
    val result = if (freeExplicit.isEmpty()) {
        visibleBase
    } else {
        // Collect assets referenced anywhere in non-FREE state/component sources (including hidden/fogged)
        val componentAndStateAll = BoardReachableAssets.collectReferencedAssetNames(
            snapshot = snapshot.copy(panels = snapshot.panels.filter { it.type != BoardPanelType.FREE }),
            blobs = blobs,
            revealHidden = true,
        )
        val hiddenOnlyStrict = componentAndStateAll - visibleBase
        LinkedHashSet<String>(visibleBase.size + freeExplicit.size).apply {
            addAll(visibleBase)
            for (name in freeExplicit) {
                if (name !in hiddenOnlyStrict) add(name)
            }
        }
    }
    projection.liveReachableAssets = result
    return result
}

internal data class StateField(
    val id: String,
    val path: List<String>,
    val label: String,
    val value: JsonPrimitive,
    val max: String?,
    val array: String?,
) {
    fun replace(state: JsonObject, newValue: JsonPrimitive): JsonObject {
        fun at(node: JsonElement, i: Int): JsonElement {
            if (i == path.size) return newValue
            val key = path[i]
            return when (node) {
                is JsonObject -> JsonObject(node + (key to at(node.getValue(key), i + 1)))
                is JsonArray -> JsonArray(node.toMutableList().also { it[key.toInt()] = at(node[key.toInt()], i + 1) })
                is JsonPrimitive -> error("Not a container")
            }
        }
        return at(state, 0) as JsonObject
    }
}

internal fun BoardView.editableFields(): List<StateField> {
    val visible = if (settings.revealHidden) snapshot.state else BoardPlayerView(snapshot, blobs).snapshot.state
    val fields = mutableListOf<StateField>()
    fun visit(
        full: JsonElement,
        shown: JsonElement,
        path: List<String>,
        keys: List<String>,
        label: String = "",
        max: String? = null,
        array: String? = null,
    ) {
        when (shown) {
            is JsonPrimitive -> if (shown == full && shown !is JsonNull) {
                val id = JsonArray(keys.map { JsonPrimitive(it) }).toString()
                fields.add(StateField(id, path, label, shown, max, array))
            }
            is JsonObject -> {
                val rowTitle = listOf("label", "name", "title").firstNotNullOfOrNull {
                    (shown[it] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                }
                for ((k, item) in shown) {
                    if (k == "id") continue
                    val original = (full as JsonObject)[k] ?: continue
                    val value = k == "value" && rowTitle != null
                    visit(
                        original, item, path + k, keys + k,
                        if (rowTitle == null) k else if (value) rowTitle else "$rowTitle · $k",
                        if (value) (shown["max"] as? JsonPrimitive)?.contentOrNull else null, array,
                    )
                }
            }
            is JsonArray -> {
                val rows = full as JsonArray
                val byId = rows.withIndex().groupBy { (it.value as? JsonObject)?.get("id") as? JsonPrimitive }
                val fingerprint by lazy { boardContentHash(rows.toString()) }
                shown.forEachIndexed { i, row ->
                    val rowId = ((row as? JsonObject)?.get("id") as? JsonPrimitive)?.takeIf { !it.contentOrNull.isNullOrBlank() }
                    val stable = rowId?.let { byId[it]?.singleOrNull() }
                    // Filtering can shift offsets. Without an unambiguous id only an unchanged array can be addressed.
                    if (stable == null && rows.size != shown.size) return@forEachIndexed
                    val index = stable?.index ?: i
                    visit(
                        rows[index], row, path + index.toString(), keys + if (stable == null) "#$index" else "@$rowId",
                        "$label · ${i + 1}", array = if (stable != null) array else fingerprint,
                    )
                }
            }
        }
    }
    visit(snapshot.state, visible, emptyList(), emptyList())
    return fields.sortedBy { if (it.path.first() == "meters" && it.path.last() == "value") 0 else 1 }
}

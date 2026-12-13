package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.utils.JsonInstant

/** A Fusion turn can plan edits only against this player view. The draft retains every unprojected value. */
internal class BoardPlayerView(private val source: BoardSnapshot, sourceBlobs: Map<String, String>) {
    private val protectedPanels = mutableMapOf<String, BoardPanel>()
    private val visibleBlobs = mutableMapOf<String, String>()
    val blobs: Map<String, String> get() = visibleBlobs
    val snapshot: BoardSnapshot

    init {
        val filtered = BoardStateFilter.filterForViewer(source.state, revealHidden = false)
        val fogged = BoardMap.collectFogOnlyHiddenEntityIds(
            source, sourceBlobs, source.state, revealHidden = false, omittedEntityIds = filtered.omittedEntityIds,
        )
        val excluded = filtered.omittedEntityIds + fogged
        val withoutFog = BoardMap.fogFilterState(source, sourceBlobs, source.state, false, excluded)
        fun project(value: JsonObject): JsonObject {
            val state = BoardStateFilter.filterForViewer(value, false, excludedEntityIds = excluded).state
            return publicValues(state, excluded) as JsonObject
        }

        val panels = source.panels.mapNotNull { panel ->
            if (panel.id in excluded || containsPrivateMedia(panel.id)) {
                protectedPanels[panel.id] = panel
                return@mapNotNull null
            }
            var restricted = panel.type == BoardPanelType.FREE
            fun projectBody(hash: String): String {
                val raw = sourceBlobs[hash]
                if (panel.type == BoardPanelType.FREE || raw == null) {
                    restricted = true
                    return ""
                }
                val projected = BoardMap.projectMapForViewer(raw, revealHidden = false)
                val parsed = runCatching { JsonInstant.parseToJsonElement(projected) }.getOrNull()
                if (parsed == null || parsed is JsonPrimitive) {
                    restricted = true
                    return ""
                }
                for (map in BoardMap.walkV2Maps(parsed)) {
                    for (layer in BoardMap.layers(map.node)) {
                        if (!BoardMap.isFogEnabled(layer)) continue
                        restricted = true
                        // A partially visible vector may still encode coordinates behind the fog.
                        if (BoardMap.parseGrid(layer).free) return ""
                    }
                }
                val visible = project(JsonObject(mapOf("content" to parsed)))["content"] ?: JsonNull
                if (projected != raw || visible != parsed) restricted = true
                val body = if (visible == parsed) projected else visible.toString()
                return boardContentHash(body).also { visibleBlobs[it] = body }
            }

            val content = projectBody(panel.contentHash)
            val dock = panel.dockHash?.let(::projectBody)
            val title = panel.title.takeUnless { it in excluded || containsPrivateMedia(it) }.orEmpty()
            val preset = panel.presetId?.takeUnless { it in excluded || containsPrivateMedia(it) }
            if (restricted || title != panel.title || preset != panel.presetId) protectedPanels[panel.id] = panel
            panel.copy(title = title, presetId = preset, contentHash = content, dockHash = dock)
        }
        snapshot = BoardSnapshot(panels = panels, theme = project(source.theme), state = project(withoutFog))
    }

    fun checkTargets(ops: List<BoardOp>) {
        for (op in ops) {
            when (op) {
                is BoardOp.StateMerge -> checkPatch(source.state, snapshot.state, op.patch)
                is BoardOp.StateSet -> if (source.state != snapshot.state) reject()
                is BoardOp.ThemeMerge -> checkPatch(source.theme, snapshot.theme, op.patch)
                is BoardOp.ThemeSet -> if (source.theme != snapshot.theme) reject()
                is BoardOp.PanelAdd -> if (op.type == BoardPanelType.FREE || op.userLocked ||
                    op.id in protectedPanels || !BoardIdentifiers.isSafeAssetId(op.id)
                ) reject()
                is BoardOp.PanelSet -> if (op.type == BoardPanelType.FREE || op.userLocked != null || op.id in protectedPanels) reject()
                is BoardOp.PanelRemove -> if (op.id in protectedPanels) reject()
                is BoardOp.PanelMove -> if (op.id in protectedPanels) reject()
                is BoardOp.PanelReplace -> if (op.id in protectedPanels) reject()
                is BoardOp.Note -> Unit
            }
        }
    }

    /** Arrays are replaced as a whole by merge patch. A mixed array cannot be safely rebuilt from its visible rows. */
    private fun checkPatch(full: JsonObject, visible: JsonObject, patch: JsonObject) {
        for ((key, value) in patch) {
            val old = full[key]
            val shown = visible[key]
            if (shown == null && (full.keys != visible.keys || value == JsonNull)) reject()
            if (value is JsonObject && old is JsonObject && shown is JsonObject) {
                checkPatch(old, shown, value)
            } else if (old != shown) reject()
        }
    }

    fun checkResult(next: BoardPlayerView) {
        if (protectedPanels != next.protectedPanels ||
            hidden(source.state, snapshot.state) != hidden(next.source.state, next.snapshot.state) ||
            hidden(source.theme, snapshot.theme) != hidden(next.source.theme, next.snapshot.theme)
        ) reject()
    }

    /** Include the full path in the comparison so changing map bindings or removing a parent cannot reveal a child. */
    private fun hidden(full: JsonElement, visible: JsonElement?): JsonElement? {
        if (full == visible) return null
        if (full !is JsonObject || visible !is JsonObject) return full
        return JsonObject(buildMap {
            full.forEach { (key, value) -> hidden(value, visible[key])?.let { put(key, it) } }
        })
    }

    private fun publicValues(value: JsonElement, excluded: Set<String>): JsonElement = when (value) {
        is JsonObject -> JsonObject(buildMap {
            value.forEach { (key, child) ->
                if (key !in excluded && !containsPrivateMedia(key)) put(key, publicValues(child, excluded))
            }
        })
        is JsonArray -> JsonArray(value.map { publicValues(it, excluded) })
        is JsonPrimitive -> if (value.isString && (value.content in excluded || containsPrivateMedia(value.content))) JsonNull else value
    }

    private fun reject(): Nothing = throw BoardOpException(UNAVAILABLE)

    companion object {
        const val UNAVAILABLE = "该操作不可用，请只修改玩家可见的内容。"

        fun containsPrivateMedia(text: String): Boolean =
            text.contains("data:", ignoreCase = true) || text.contains(";base64", ignoreCase = true) ||
                text.contains("<script", ignoreCase = true) || text.contains("javascript:", ignoreCase = true)
    }
}

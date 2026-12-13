package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File

data class BoardSnapshotCaptureRequest(
    val boardId: String,
    val snapshot: BoardSnapshot,
    val blobs: Map<String, String>,
    val stagedAssets: Map<String, ByteArray> = emptyMap(),
    val mode: String = "focus",
    val panelIds: List<String>? = null,
    val revealHidden: Boolean = false,
    val widthPx: Int = 360,
    val maxHeightPx: Int = 640,
    val themeMode: BoardThemeMode = BoardThemeMode.LIGHT,
    val baseVars: Map<String, String>? = null,
)

/**
 * Builds the player-view capture request for a persistent board's current head revision.
 * Returns null when the board has no rendered panels yet so callers can show an empty placeholder
 * without spinning up an offscreen WebView.
 */
fun buildPersistentBoardPreviewRequest(
    boardId: String,
    headRevisionId: String?,
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
    mode: String = "focus",
    widthPx: Int = 360,
    maxHeightPx: Int = 640,
    themeMode: BoardThemeMode = BoardThemeMode.LIGHT,
    baseVars: Map<String, String>? = null,
): BoardSnapshotCaptureRequest? {
    if (headRevisionId.isNullOrBlank() || snapshot.panels.isEmpty()) return null
    return BoardSnapshotCaptureRequest(
        boardId = boardId,
        snapshot = snapshot,
        blobs = blobs,
        mode = mode,
        revealHidden = false,
        widthPx = widthPx,
        maxHeightPx = maxHeightPx,
        themeMode = themeMode,
        baseVars = baseVars,
    )
}

fun persistentBoardPreviewCacheKey(
    boardId: String,
    headRevisionId: String?,
    updatedAt: Long,
    themeMode: BoardThemeMode,
    mode: String,
    widthPx: Int,
    maxHeightPx: Int,
    baseBgHex: String? = null,
): String = "$boardId:${headRevisionId ?: "empty"}:$updatedAt:${themeMode.name}:$mode:${widthPx}x$maxHeightPx:${baseBgHex.orEmpty()}"

data class BoardSnapshotCaptureResult(
    val jpegBytes: ByteArray,
    val widthPx: Int,
    val heightPx: Int,
    val truncated: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BoardSnapshotCaptureResult) return false
        return jpegBytes.contentEquals(other.jpegBytes) &&
            widthPx == other.widthPx &&
            heightPx == other.heightPx &&
            truncated == other.truncated
    }

    override fun hashCode(): Int {
        var result = jpegBytes.contentHashCode()
        result = 31 * result + widthPx
        result = 31 * result + heightPx
        result = 31 * result + truncated.hashCode()
        return result
    }
}

data class BoardLongPngResult(
    val file: File,
    val widthPx: Int,
    val heightPx: Int,
    val truncated: Boolean,
    val missingAssets: List<String> = emptyList(),
)

/**
 * Offscreen board snapshot renderer shared by E1 (multimodal agent visual self-check)
 * and E6 (long PNG export), keeping `data/board` decoupled from Android WebView APIs.
 */
interface BoardSnapshotRenderer {
    suspend fun renderDraftThumbnail(request: BoardSnapshotCaptureRequest): BoardSnapshotCaptureResult?

    suspend fun renderLongPng(
        payload: JsonObject,
        boardId: String,
        cacheFile: File,
        allowedAssets: Set<String>?,
        widthPx: Int = 720,
        maxPixels: Int = 6_000_000,
    ): BoardLongPngResult?
}

/**
 * Computes the exact set of viewer-reachable `asset:<name>` filenames for a board snapshot
 * after full anti-spoiler state filtering and map fog projection (P0-1).
 *
 * Ensures E1 visual self-check, E3 player-facing exports, and E6 offline HTML/PNG exports
 * never leak deleted, historical, hidden-entity, or fogged-map images.
 */
object BoardReachableAssets {
    val ASSET_NAME_REGEX = Regex("[\\w-][\\w.-]{0,79}")
    private val ASSET_REF_REGEX = Regex("(?<![A-Za-z0-9_])asset:([\\w-][\\w.-]{0,79})")
    private val FREE_ASSET_CALL_REGEX = Regex("""board\.asset\(\s*["']([\w-][\w.-]{0,79})["']\s*\)""")

    fun isValidAssetName(name: String): Boolean = ASSET_NAME_REGEX.matches(name)

    fun collectReferencedAssetNames(
        snapshot: BoardSnapshot,
        blobs: Map<String, String>,
        revealHidden: Boolean,
    ): Set<String> {
        val filtered = BoardStateFilter.filterForViewer(
            state = snapshot.state,
            revealHidden = revealHidden,
            emitRedactedFlags = false,
        )
        val viewerState = BoardMap.fogFilterState(
            snapshot = snapshot,
            blobs = blobs,
            state = filtered.state,
            revealHidden = revealHidden,
            omittedEntityIds = filtered.omittedEntityIds,
        )
        val out = LinkedHashSet<String>()
        collectFromJson(viewerState, out)
        for (panel in snapshot.panels) {
            val rawContent = blobs[panel.contentHash]
            val rawDock = panel.dockHash?.let(blobs::get)
            when (panel.type) {
                BoardPanelType.COMPONENT -> {
                    if (rawContent != null) {
                        val projected = if (!revealHidden) BoardMap.projectMapForViewer(rawContent, revealHidden = false) else rawContent
                        collectFromJsonOrText(projected, out)
                    }
                    if (rawDock != null) {
                        val projected = if (!revealHidden) BoardMap.projectMapForViewer(rawDock, revealHidden = false) else rawDock
                        collectFromJsonOrText(projected, out)
                    }
                }
                BoardPanelType.FREE -> {
                    if (revealHidden) {
                        if (rawContent != null) collectFromFreeText(rawContent, out)
                        if (rawDock != null) collectFromFreeText(rawDock, out)
                    }
                }
            }
        }
        return out
    }

    fun collectReferencedAssetNamesFromPayload(
        payload: JsonObject,
        revealHidden: Boolean,
    ): Set<String> {
        val out = LinkedHashSet<String>()
        (payload["state"] as? JsonObject)?.let { collectFromJson(it, out) }
        val panels = payload["panels"] as? JsonArray ?: return out
        for (el in panels) {
            val panel = el as? JsonObject ?: continue
            val type = (panel["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val content = (panel["content"] as? JsonPrimitive)?.contentOrNull
            val dock = (panel["dock"] as? JsonPrimitive)?.contentOrNull
            when {
                type.equals("COMPONENT", ignoreCase = true) -> {
                    if (content != null) collectFromJsonOrText(content, out)
                    if (dock != null) collectFromJsonOrText(dock, out)
                }
                type.equals("FREE", ignoreCase = true) -> {
                    if (revealHidden) {
                        if (content != null) collectFromFreeText(content, out)
                        if (dock != null) collectFromFreeText(dock, out)
                    }
                }
            }
        }
        return out
    }

    private fun collectFromJsonOrText(raw: String, out: MutableSet<String>) {
        val parsed = runCatching { JsonInstant.parseToJsonElement(raw) }.getOrNull()
        if (parsed != null) {
            collectFromJson(parsed, out)
        } else {
            collectMatches(raw, ASSET_REF_REGEX, out)
        }
    }

    private fun collectFromJson(element: JsonElement, out: MutableSet<String>) {
        when (element) {
            is JsonPrimitive -> {
                if (element.isString) {
                    collectMatches(element.content, ASSET_REF_REGEX, out)
                }
            }
            is JsonArray -> element.forEach { collectFromJson(it, out) }
            is JsonObject -> element.values.forEach { collectFromJson(it, out) }
        }
    }

    private fun collectFromFreeText(raw: String, out: MutableSet<String>) {
        collectMatches(raw, ASSET_REF_REGEX, out)
        collectMatches(raw, FREE_ASSET_CALL_REGEX, out)
    }

    private fun collectMatches(text: String, regex: Regex, out: MutableSet<String>) {
        if (text.isEmpty()) return
        regex.findAll(text).forEach { match ->
            val name = match.groupValues[1]
            if (ASSET_NAME_REGEX.matches(name)) out.add(name)
        }
    }
}

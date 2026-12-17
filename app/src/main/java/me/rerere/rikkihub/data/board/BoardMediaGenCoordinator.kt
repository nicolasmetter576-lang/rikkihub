package me.rerere.rikkihub.data.board

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ImageGenSize
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.common.http.await
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaGenerationTask
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationCapabilities
import me.rerere.mediagen.provider.MediaGenerationManager
import me.rerere.mediagen.provider.MediaGenerationParameter
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.capabilities
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.decodeSettings
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.search.SsrfBlockedException
import me.rerere.search.SsrfGuard
import me.rerere.search.SsrfPolicy
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private const val TAG = "BoardMediaGen"
internal const val MAX_RAW_IMAGE_DOWNLOAD_BYTES = 16 * 1024 * 1024
internal const val MAX_BOARD_IMAGE_EDGE_PX = 1280
internal const val MAX_RAW_IMAGE_DIMENSION = 16_384
internal const val MAX_MEDIA_GEN_REDIRECTS = 5
internal const val DEFAULT_MEDIA_GEN_TIMEOUT_MS = 120_000L

private val SAFE_SLOT_ID_REGEX = Regex("^[a-zA-Z0-9._-]{1,64}$")
private val SAFE_PATH_SEGMENT_REGEX = Regex("^[a-zA-Z0-9_:-]{1,64}$")
private val ASPECT_RATIO_REGEX = Regex("^\\d{1,2}:\\d{1,2}$")
private val MUSTACHE_SINGLE_PATH_REGEX = Regex("^\\{\\{\\s*([a-zA-Z0-9_.:-]+)\\s*\\}\\}$")
private val DATA_URI_BASE64_REGEX = Regex("^data:image/[a-zA-Z0-9.+-]+;base64,([A-Za-z0-9+/=\\r\\n]+)$", RegexOption.IGNORE_CASE)
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
private val MEDIA_NODE_TYPES = setOf("media_frame", "image", "pending_slot")
private val HIDDEN_STATE_KEYS = setOf("hiddenEntity", "hiddenItem", "hiddenOnly", "_redacted")
private val FORBIDDEN_ROOT_KEYS = setOf("_map_units", "_relations", "_mediaGen")
private val WEBP_QUALITIES = intArrayOf(86, 76, 66, 56, 46)

data class BoardMediaGenRequest(
    val slotId: String = "",
    val aspect: String = "16:9",
    val prompt: String = "",
    val styleHint: String = "",
    val targetStatePath: String = "",
    val entityId: String = "",
)

data class MediaGenModelOption(
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val displayName: String,
)

sealed interface MediaGenTargetResolution {
    data class MediaGen(
        val provider: MediaGenerationProviderSetting,
        val model: MediaGenerationModel,
        val capabilities: MediaGenerationCapabilities,
    ) : MediaGenTargetResolution

    data class AiLegacy(
        val provider: ProviderSetting,
        val model: Model,
    ) : MediaGenTargetResolution

    data class ConfiguredModelMissing(
        val providerId: String,
        val modelId: String,
        val reason: String,
    ) : MediaGenTargetResolution

    data class NotConfigured(val reason: String) : MediaGenTargetResolution
}

data class ValidatedMediaDestination(
    val slotId: String?,
    val targetPathParts: List<String>,
    val destinationPath: String,
    val tracksMediaSlot: Boolean,
)

data class NormalizedAsset(
    val fileName: String,
    val bytes: ByteArray,
    val mimeType: String,
    val width: Int? = null,
    val height: Int? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NormalizedAsset) return false
        return fileName == other.fileName &&
            bytes.contentEquals(other.bytes) &&
            mimeType == other.mimeType &&
            width == other.width &&
            height == other.height
    }

    override fun hashCode(): Int {
        var result = fileName.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + (width ?: 0)
        result = 31 * result + (height ?: 0)
        return result
    }
}

data class BoardMediaGenDedupeKey(
    val boardId: String,
    val conversationId: String,
    val anchorMessageId: String,
    val destinationPath: String,
)

data class BoardMediaGenNotice(
    val id: String = Uuid.random().toString(),
    val boardId: String,
    val slotId: String,
    val destinationPath: String,
    val kind: Kind,
    val message: String,
) {
    enum class Kind {
        STARTED,
        SUCCEEDED,
        FAILED,
        NOT_CONFIGURED,
        CONFIGURED_MODEL_MISSING,
        REJECTED,
        DUPLICATE,
    }
}

sealed interface BoardMediaGenEnqueueResult {
    data class Started(
        val requestId: String,
        val destination: ValidatedMediaDestination,
        val dedupeKey: BoardMediaGenDedupeKey,
    ) : BoardMediaGenEnqueueResult

    data class AlreadyInFlight(val dedupeKey: BoardMediaGenDedupeKey) : BoardMediaGenEnqueueResult

    data class NotConfigured(val reason: String) : BoardMediaGenEnqueueResult

    data class ConfiguredModelMissing(
        val providerId: String,
        val modelId: String,
        val reason: String,
    ) : BoardMediaGenEnqueueResult

    data class Rejected(val reason: String) : BoardMediaGenEnqueueResult
}

/** Lists all configured `:mediagen` image models whose provider supports [MediaKind.IMAGE]. */
fun listAvailableBoardImageGenModels(appSettings: Settings): List<MediaGenModelOption> = buildList {
    for (provider in appSettings.mediaGenerationProviders) {
        if (provider.capabilities(MediaKind.IMAGE) == null) continue
        for (model in provider.models) {
            if (model.kind != MediaKind.IMAGE || model.modelId.isBlank()) continue
            add(
                MediaGenModelOption(
                    providerId = provider.id.toString(),
                    providerName = provider.name,
                    modelId = model.modelId,
                    displayName = model.displayName.ifBlank { model.modelId },
                )
            )
        }
    }
}

/**
 * Resolves the image generation backend for a board (Phase 4B P1-6).
 *
 * When the board pins an explicit `(imageGenProviderId, imageGenModelId)`, that exact pair must exist
 * and support [MediaKind.IMAGE]; otherwise returns [MediaGenTargetResolution.ConfiguredModelMissing]
 * and never silently bills a different provider.
 */
fun resolveImageGenTarget(
    boardSettings: BoardSettings,
    appSettings: Settings,
): MediaGenTargetResolution {
    val pinnedProviderId = boardSettings.imageGenProviderId?.trim()?.takeIf { it.isNotEmpty() }
    val pinnedModelId = boardSettings.imageGenModelId?.trim()?.takeIf { it.isNotEmpty() }

    if (pinnedProviderId != null || pinnedModelId != null) {
        if (pinnedProviderId == null || pinnedModelId == null) {
            return MediaGenTargetResolution.ConfiguredModelMissing(
                providerId = pinnedProviderId.orEmpty(),
                modelId = pinnedModelId.orEmpty(),
                reason = "看板指定的生图模型配置不完整，请在看板设置中重新选择",
            )
        }
        val provider = appSettings.mediaGenerationProviders.firstOrNull { it.id.toString() == pinnedProviderId }
        val caps = provider?.capabilities(MediaKind.IMAGE)
        val model = provider?.models?.firstOrNull {
            it.kind == MediaKind.IMAGE && it.modelId.isNotBlank() &&
                (it.modelId == pinnedModelId || it.id.toString() == pinnedModelId)
        }
        if (provider == null || caps == null || model == null) {
            return MediaGenTargetResolution.ConfiguredModelMissing(
                providerId = pinnedProviderId,
                modelId = pinnedModelId,
                reason = "看板指定的生图模型已失效或不可用，请在看板设置中重新选择",
            )
        }
        return MediaGenTargetResolution.MediaGen(provider = provider, model = model, capabilities = caps)
    }

    for (provider in appSettings.mediaGenerationProviders) {
        val caps = provider.capabilities(MediaKind.IMAGE) ?: continue
        val model = provider.models.firstOrNull { it.kind == MediaKind.IMAGE && it.modelId.isNotBlank() }
        if (model != null) {
            return MediaGenTargetResolution.MediaGen(provider = provider, model = model, capabilities = caps)
        }
    }

    val legacyModel = appSettings.findModelById(appSettings.imageGenerationModelId)
    val legacyProvider = legacyModel?.findProvider(appSettings.providers)?.takeIf { it.enabled }
    if (legacyModel != null && legacyProvider != null) {
        return MediaGenTargetResolution.AiLegacy(provider = legacyProvider, model = legacyModel)
    }

    return MediaGenTargetResolution.NotConfigured(
        reason = "尚未配置图像生成模型，请先在「设置 › 媒体生成」中配置图像模型",
    )
}

internal fun isSafeMediaSlotId(slotId: String): Boolean {
    if (!SAFE_SLOT_ID_REGEX.matches(slotId)) return false
    if (slotId.startsWith('.') || slotId.endsWith('.') || slotId.contains("..")) return false
    if (slotId in BoardIdentifiers.RESERVED_JS_KEYS || BoardStateFilter.isSecretKey(slotId) || slotId in HIDDEN_STATE_KEYS) {
        return false
    }
    val segments = slotId.split('.')
    if (segments.size > 6) return false // mediaSlots.<segments>.src must stay <= 8 total segments
    return segments.none {
        it.isEmpty() ||
            !SAFE_PATH_SEGMENT_REGEX.matches(it) ||
            it in BoardIdentifiers.RESERVED_JS_KEYS ||
            BoardStateFilter.isSecretKey(it) ||
            it in HIDDEN_STATE_KEYS
    }
}

private fun splitSafeMediaStatePath(path: String): List<String>? {
    val trimmed = path.trim()
    if (trimmed.isEmpty()) return null
    val parts = trimmed.split('.')
    if (parts.size < 2 || parts.size > 8) return null
    for (seg in parts) {
        if (seg.isBlank()) return null
        if (seg == "." || seg == ".." || seg.contains("..")) return null
        if (!SAFE_PATH_SEGMENT_REGEX.matches(seg)) return null
        if (seg in BoardIdentifiers.RESERVED_JS_KEYS || BoardStateFilter.isSecretKey(seg) || seg in HIDDEN_STATE_KEYS) {
            return null
        }
    }
    return parts
}

private fun isHiddenStateObject(obj: JsonObject): Boolean {
    if ((obj["hiddenEntity"] as? JsonPrimitive)?.booleanOrNull == true) return true
    if ((obj["hiddenItem"] as? JsonPrimitive)?.booleanOrNull == true) return true
    if ((obj["hiddenOnly"] as? JsonPrimitive)?.booleanOrNull == true) return true
    val hidden = obj["hidden"] as? JsonPrimitive
    return hidden != null && !hidden.isString && hidden.booleanOrNull == true
}

private fun readJsonAtPath(root: JsonObject, parts: List<String>): JsonElement? {
    var cur: JsonElement = root
    for (seg in parts) {
        val obj = cur as? JsonObject ?: return null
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

private fun hasValidAncestorChainAndLeaf(
    state: JsonObject,
    parts: List<String>,
    revealHidden: Boolean,
): Boolean {
    var cur: JsonElement? = state
    for (i in 0 until parts.lastIndex) {
        val obj = cur as? JsonObject ?: return false
        val next = obj[parts[i]] ?: return true
        if (next is JsonNull) return true
        val nextObj = next as? JsonObject ?: return false
        if (!revealHidden && isHiddenStateObject(nextObj)) return false
        cur = nextObj
    }
    val parent = cur as? JsonObject ?: return false
    val existingLeaf = parent[parts.last()] ?: return true
    // Reject whole-object / array overwrites: image destinations must be scalar/null/absent.
    return existingLeaf is JsonNull || (existingLeaf is JsonPrimitive && existingLeaf.isString)
}

private fun isTruthyElement(el: JsonElement?): Boolean = when (el) {
    null, JsonNull -> false
    is JsonPrimitive -> when {
        el.isString -> el.content.isNotBlank()
        else -> el.booleanOrNull ?: (el.content != "0" && el.content != "0.0")
    }
    is JsonArray -> el.isNotEmpty()
    is JsonObject -> el.isNotEmpty()
}

private fun isConditionSatisfied(
    cond: JsonElement?,
    viewerState: JsonObject,
    revealHidden: Boolean,
): Boolean {
    if (cond == null || cond is JsonNull) return true
    val prim = cond as? JsonPrimitive ?: return true
    if (!prim.isString) return prim.booleanOrNull != false
    val expr = prim.content.trim()
    if (expr.isEmpty()) return false
    if (expr == "revealHidden") return revealHidden
    val parts = expr.split('.')
    if (parts.any { it.isBlank() || it in BoardIdentifiers.RESERVED_JS_KEYS }) return false
    if (!revealHidden && parts.any { BoardStateFilter.isSecretKey(it) || it in HIDDEN_STATE_KEYS }) return false
    return isTruthyElement(readJsonAtPath(viewerState, parts))
}

private fun isNodeHiddenInViewer(
    obj: JsonObject,
    viewerState: JsonObject,
    omittedEntityIds: Set<String>,
    revealHidden: Boolean,
): Boolean {
    if (revealHidden) return false
    val type = (obj["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
    if (type == "secret_box") return true
    if (isHiddenStateObject(obj)) return true
    val entityId = (obj["entityId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    if (entityId.isNotEmpty() && entityId in omittedEntityIds) return true
    if ("if" in obj && !isConditionSatisfied(obj["if"], viewerState, revealHidden = false)) return true
    if ("unless" in obj && isConditionSatisfied(obj["unless"], viewerState, revealHidden = false)) return true
    return false
}

private fun extractMustacheLeafPath(raw: String?): String? {
    val match = MUSTACHE_SINGLE_PATH_REGEX.matchEntire(raw?.trim().orEmpty()) ?: return null
    val candidate = match.groupValues[1]
    return if (splitSafeMediaStatePath(candidate) != null) candidate else null
}

private data class PanelDeclaredMediaPaths(
    val visible: Set<String>,
    val hiddenOnly: Set<String>,
)

private fun collectDeclaredMediaPaths(
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
    viewerState: JsonObject,
    omittedEntityIds: Set<String>,
    revealHidden: Boolean,
): PanelDeclaredMediaPaths {
    val visible = linkedSetOf<String>()
    val hidden = linkedSetOf<String>()

    fun record(path: String?, nodeHidden: Boolean) {
        val clean = path?.trim()?.takeIf { splitSafeMediaStatePath(it) != null } ?: return
        if (nodeHidden) hidden += clean else visible += clean
    }

    fun walk(element: JsonElement, ancestorHidden: Boolean) {
        when (element) {
            is JsonArray -> element.forEach { walk(it, ancestorHidden) }
            is JsonObject -> {
                val nodeHidden = ancestorHidden || isNodeHiddenInViewer(element, viewerState, omittedEntityIds, revealHidden)
                val nodeType = (element["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                if (nodeType in MEDIA_NODE_TYPES) {
                    record(extractMustacheLeafPath((element["src"] as? JsonPrimitive)?.contentOrNull), nodeHidden)
                    record((element["targetStatePath"] as? JsonPrimitive)?.contentOrNull, nodeHidden)
                    val ph = element["placeholder"] as? JsonObject
                    if (ph != null) {
                        val phHidden = nodeHidden || isNodeHiddenInViewer(ph, viewerState, omittedEntityIds, revealHidden)
                        record((ph["targetStatePath"] as? JsonPrimitive)?.contentOrNull, phHidden)
                        val phSlot = (ph["slotId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        if (isSafeMediaSlotId(phSlot)) {
                            record("mediaSlots.$phSlot.src", phHidden)
                        }
                        val genAction = ph["generateAction"] as? JsonObject
                        val reqGen = genAction?.get("requestMediaGen") as? JsonObject
                        record((reqGen?.get("targetStatePath") as? JsonPrimitive)?.contentOrNull, phHidden)
                    }
                }
                for ((key, value) in element) {
                    if (key == "placeholder" || key == "generateAction" || key == "fallbackAction" || key == "requestMediaGen") {
                        continue
                    }
                    if (value is JsonObject || value is JsonArray) {
                        walk(value, nodeHidden)
                    }
                }
            }
            else -> Unit
        }
    }

    for (panel in snapshot.panels) {
        if (panel.type != BoardPanelType.COMPONENT) continue
        val bodies = listOfNotNull(blobs[panel.contentHash], panel.dockHash?.let(blobs::get))
        for (raw in bodies) {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) continue
            val parsed = runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull() ?: continue
            walk(parsed, ancestorHidden = false)
        }
    }

    return PanelDeclaredMediaPaths(
        visible = visible,
        hiddenOnly = hidden - visible,
    )
}

/**
 * Authorizes a media generation destination against the current board snapshot and viewer visibility
 * (Phase 4B P0-6).
 *
 * Allowed leaf destinations:
 * 1. `mediaSlots.<slotId>.src` (default for `image.pending_slot`, never auto-overwriting entity avatars)
 * 2. `_entities.<entityId>.avatar` (only when explicitly targeted and the entity is player-visible)
 * 3. A `src` / `targetStatePath` leaf declared on a visible `media_frame` / `image` / `pending_slot` node
 */
fun validateMediaGenDestination(
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
    revealHidden: Boolean,
    request: BoardMediaGenRequest,
): ValidatedMediaDestination? {
    val rawSlotId = request.slotId.trim()
    val validSlotId: String? = if (rawSlotId.isEmpty()) {
        null
    } else {
        if (!isSafeMediaSlotId(rawSlotId)) return null
        rawSlotId
    }

    val rawTarget = request.targetStatePath.trim().ifEmpty {
        validSlotId?.let { "mediaSlots.$it.src" } ?: return null
    }
    val parts = splitSafeMediaStatePath(rawTarget) ?: return null
    if (parts[0] in FORBIDDEN_ROOT_KEYS) return null
    val destinationPath = parts.joinToString(".")

    // Reject hidden ancestors or whole-object/array leaf writes in authoritative state.
    if (!hasValidAncestorChainAndLeaf(snapshot.state, parts, revealHidden)) return null

    // If a slotId is also supplied for tracking, ensure mediaSlots.<slotId> is not a hidden/non-object node.
    if (validSlotId != null) {
        val slotTrackParts = listOf("mediaSlots") + validSlotId.split('.') + "status"
        if (!hasValidAncestorChainAndLeaf(snapshot.state, slotTrackParts, revealHidden)) return null
    }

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

    val reqEntityId = request.entityId.trim()
    if (!revealHidden && reqEntityId.isNotEmpty() && reqEntityId in filtered.omittedEntityIds) {
        return null
    }

    val declared = collectDeclaredMediaPaths(
        snapshot = snapshot,
        blobs = blobs,
        viewerState = viewerState,
        omittedEntityIds = filtered.omittedEntityIds,
        revealHidden = revealHidden,
    )
    if (!revealHidden && destinationPath in declared.hiddenOnly) {
        return null
    }

    // Rule 1: mediaSlots.<slotId>.src (supports single-segment or dotted safe slotId within 8 total segments)
    if (parts.size >= 3 && parts[0] == "mediaSlots" && parts.last() == "src") {
        val targetSlotId = parts.subList(1, parts.lastIndex).joinToString(".")
        if (!isSafeMediaSlotId(targetSlotId)) return null
        if (validSlotId != null && validSlotId != targetSlotId) return null
        return ValidatedMediaDestination(
            slotId = targetSlotId,
            targetPathParts = parts,
            destinationPath = destinationPath,
            tracksMediaSlot = true,
        )
    }

    // Rule 2: _entities.<entityId>.avatar (only for existing, viewer-visible entities)
    if (parts.size == 3 && parts[0] == "_entities" && parts[2] == "avatar") {
        val entityId = parts[1]
        if (!BoardIdentifiers.isSafeEntityId(entityId)) return null
        val authEntities = snapshot.state["_entities"] as? JsonObject ?: return null
        if (authEntities[entityId] !is JsonObject) return null
        if (!revealHidden) {
            if (entityId in filtered.omittedEntityIds) return null
            val viewerEntities = viewerState["_entities"] as? JsonObject ?: return null
            if (viewerEntities[entityId] !is JsonObject) return null
        }
        return ValidatedMediaDestination(
            slotId = validSlotId,
            targetPathParts = parts,
            destinationPath = destinationPath,
            tracksMediaSlot = validSlotId != null,
        )
    }

    // Rule 3: explicit `src` leaf declared on a visible media_frame / image / pending_slot node
    if (destinationPath in declared.visible) {
        if (parts[0] == "_entities") {
            if (parts.size != 3 || !BoardIdentifiers.isSafeEntityId(parts[1])) return null
            val authEntities = snapshot.state["_entities"] as? JsonObject ?: return null
            if (authEntities[parts[1]] !is JsonObject) return null
            if (!revealHidden) {
                if (parts[1] in filtered.omittedEntityIds) return null
                val viewerEntities = viewerState["_entities"] as? JsonObject ?: return null
                if (viewerEntities[parts[1]] !is JsonObject) return null
            }
        }
        return ValidatedMediaDestination(
            slotId = validSlotId,
            targetPathParts = parts,
            destinationPath = destinationPath,
            tracksMediaSlot = validSlotId != null,
        )
    }

    return null
}

private fun HttpUrl.sameOriginAs(other: HttpUrl): Boolean =
    scheme.equals(other.scheme, ignoreCase = true) &&
        host.equals(other.host, ignoreCase = true) &&
        port == other.port

/**
 * Controlled image downloader with per-hop SSRF validation, manual redirect handling (max 5 hops),
 * per-origin auth header recalculation, and hard byte cap (Phase 4B P0-6).
 *
 * Allows the exact `(scheme, host, port)` of the user's configured [providerBaseUrl] (preserving local/LAN
 * gateways) while applying [SsrfGuard] host and DNS address validation to every other origin.
 */
suspend fun downloadImageBytesControlled(
    url: String,
    providerBaseUrl: String?,
    authHeadersForOrigin: (String) -> Map<String, String>,
    client: OkHttpClient,
    maxBytes: Int = MAX_RAW_IMAGE_DOWNLOAD_BYTES,
): ByteArray = withContext(Dispatchers.IO) {
    require(maxBytes > 0) { "maxBytes must be positive" }
    val providerOrigin = providerBaseUrl?.trim()?.takeIf { it.isNotEmpty() }?.toHttpUrlOrNull()

    val sameOriginClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    val baseDns = client.dns
    val publicGuardedClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .dns(
            Dns { hostname ->
                val resolved = baseDns.lookup(hostname)
                if (resolved.isEmpty()) throw UnknownHostException("No addresses for $hostname")
                for (addr in resolved) {
                    SsrfGuard.validateAddress(addr, SsrfPolicy.FULL_PUBLIC_ONLY)
                }
                resolved
            }
        )
        .build()

    var currentUrl = url.trim().toHttpUrlOrNull()
        ?: throw SsrfBlockedException("Invalid or non-HTTP(S) image URL")

    var redirects = 0
    while (redirects <= MAX_MEDIA_GEN_REDIRECTS) {
        currentCoroutineContext().ensureActive()
        val scheme = currentUrl.scheme.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw SsrfBlockedException("Blocked non-HTTP(S) scheme: $scheme")
        }

        val isSameProviderOrigin = providerOrigin != null && currentUrl.sameOriginAs(providerOrigin)
        val hopClient = if (isSameProviderOrigin) {
            sameOriginClient
        } else {
            SsrfGuard.validateUrlHost(currentUrl, SsrfPolicy.FULL_PUBLIC_ONLY)
            publicGuardedClient
        }

        val reqBuilder = Request.Builder().url(currentUrl).get()
        if (isSameProviderOrigin) {
            for ((name, value) in authHeadersForOrigin(currentUrl.toString())) {
                reqBuilder.header(name, value)
            }
        }

        val call = hopClient.newCall(reqBuilder.build())
        var downloadedBytes: ByteArray? = null
        var redirectUrl: HttpUrl? = null
        coroutineScope {
            val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
            try {
                call.await().use { response ->
                    if (response.code in REDIRECT_CODES) {
                        val location = response.header("Location")
                            ?: throw IOException("Redirect HTTP ${response.code} missing Location header")
                        if (redirects >= MAX_MEDIA_GEN_REDIRECTS) {
                            throw SsrfBlockedException("Too many redirects (>$MAX_MEDIA_GEN_REDIRECTS)")
                        }
                        redirectUrl = currentUrl.resolve(location)
                            ?: throw SsrfBlockedException("Invalid redirect target: $location")
                        return@use
                    }
                    if (!response.isSuccessful) {
                        throw IOException("Image download failed: HTTP ${response.code}")
                    }
                    val body = response.body
                    val declaredLength = body.contentLength()
                    if (declaredLength > maxBytes) {
                        throw IOException("Image exceeds ${maxBytes / (1024 * 1024)} MiB limit")
                    }
                    val out = ByteArrayOutputStream(
                        if (declaredLength in 1L..maxBytes.toLong()) declaredLength.toInt() else 32 * 1024
                    )
                    body.byteStream().use { input ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > maxBytes) {
                                throw IOException("Image exceeds ${maxBytes / (1024 * 1024)} MiB limit")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                    val bytes = out.toByteArray()
                    if (bytes.isEmpty()) {
                        throw IOException("Downloaded image is empty")
                    }
                    downloadedBytes = bytes
                }
            } finally {
                canceller.cancel()
            }
        }
        downloadedBytes?.let { return@withContext it }
        currentUrl = redirectUrl ?: throw IOException("Unexpected null redirect target")
        redirects++
    }
    throw SsrfBlockedException("Too many redirects (>$MAX_MEDIA_GEN_REDIRECTS)")
}

internal fun computeInSampleSize(
    srcWidth: Int,
    srcHeight: Int,
    maxEdgePx: Int = MAX_BOARD_IMAGE_EDGE_PX,
): Int {
    if (srcWidth <= 0 || srcHeight <= 0 || maxEdgePx <= 0) return 1
    var sample = 1
    val maxDim = max(srcWidth, srcHeight)
    while (maxDim / sample > maxEdgePx) {
        sample *= 2
    }
    return sample
}

internal fun buildGeneratedAssetFileName(bytes: ByteArray, ext: String): String {
    val hash16 = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .take(8)
        .joinToString("") { "%02x".format(it) }
    val safeExt = ext.lowercase().trimStart('.').takeIf { it in setOf("webp", "jpg", "jpeg", "png") } ?: "webp"
    return "gen-$hash16.$safeExt"
}

/**
 * Downsamples and re-encodes raw image bytes to fit within [maxBytes] (default 256 KB) and
 * [MAX_BOARD_IMAGE_EDGE_PX] without decoding full-resolution bitmaps into memory (Phase 4B P1-6).
 */
fun normalizeToBoardAsset(
    rawBytes: ByteArray,
    maxBytes: Int = BoardPackCodec.MAX_SINGLE_ASSET_BYTES,
): NormalizedAsset {
    require(rawBytes.isNotEmpty()) { "Empty image data" }
    require(rawBytes.size <= MAX_RAW_IMAGE_DOWNLOAD_BYTES) {
        "Raw image exceeds ${MAX_RAW_IMAGE_DOWNLOAD_BYTES / (1024 * 1024)} MiB limit"
    }
    require(maxBytes > 0) { "maxBytes must be positive" }

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
    val srcWidth = bounds.outWidth
    val srcHeight = bounds.outHeight
    if (srcWidth <= 0 || srcHeight <= 0) {
        throw IllegalArgumentException("Unsupported or corrupted image data")
    }
    if (srcWidth > MAX_RAW_IMAGE_DIMENSION || srcHeight > MAX_RAW_IMAGE_DIMENSION) {
        throw IllegalArgumentException("Image dimensions ${srcWidth}x${srcHeight} exceed limit")
    }

    val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = computeInSampleSize(srcWidth, srcHeight, MAX_BOARD_IMAGE_EDGE_PX)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    var current = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
        ?: throw IllegalArgumentException("Failed to decode image")

    try {
        val currentMaxEdge = max(current.width, current.height)
        if (currentMaxEdge > MAX_BOARD_IMAGE_EDGE_PX) {
            val scale = MAX_BOARD_IMAGE_EDGE_PX.toFloat() / currentMaxEdge.toFloat()
            val targetW = (current.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (current.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(current, targetW, targetH, true)
            if (scaled !== current) {
                current.recycle()
                current = scaled
            }
        }

        val webpFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }

        fun tryEncode(bmp: Bitmap): Pair<ByteArray, Pair<String, String>>? {
            val out = ByteArrayOutputStream()
            for (quality in WEBP_QUALITIES) {
                out.reset()
                if (bmp.compress(webpFormat, quality, out)) {
                    val bytes = out.toByteArray()
                    if (bytes.isNotEmpty() && bytes.size <= maxBytes) {
                        return bytes to ("webp" to "image/webp")
                    }
                }
            }
            for (quality in WEBP_QUALITIES) {
                out.reset()
                if (bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    val bytes = out.toByteArray()
                    if (bytes.isNotEmpty() && bytes.size <= maxBytes) {
                        return bytes to ("jpg" to "image/jpeg")
                    }
                }
            }
            return null
        }

        for (step in 0..4) {
            tryEncode(current)?.let { (encoded, fmt) ->
                val (ext, mime) = fmt
                return NormalizedAsset(
                    fileName = buildGeneratedAssetFileName(encoded, ext),
                    bytes = encoded,
                    mimeType = mime,
                    width = current.width,
                    height = current.height,
                )
            }
            if (max(current.width, current.height) <= 128) break
            val nextW = (current.width * 0.75f).roundToInt().coerceAtLeast(64)
            val nextH = (current.height * 0.75f).roundToInt().coerceAtLeast(64)
            val scaled = Bitmap.createScaledBitmap(current, nextW, nextH, true)
            if (scaled !== current) {
                current.recycle()
                current = scaled
            }
        }

        throw IllegalStateException("Image could not be compressed within ${maxBytes / 1024} KB limit")
    } finally {
        if (!current.isRecycled) {
            current.recycle()
        }
    }
}

internal fun normalizeAspectRatio(raw: String?): String? {
    val clean = raw?.trim().orEmpty()
    return clean.takeIf { ASPECT_RATIO_REGEX.matches(it) }
}

internal fun buildMediaGenRequest(
    prompt: String,
    aspect: String,
    capabilities: MediaGenerationCapabilities,
): MediaGenerationRequest {
    val count = if (MediaGenerationParameter.COUNT in capabilities.parameters) 1 else null
    val aspectRatio = if (MediaGenerationParameter.ASPECT_RATIO in capabilities.parameters) {
        normalizeAspectRatio(aspect)
    } else {
        null
    }
    return MediaGenerationRequest(
        prompt = prompt,
        count = count,
        aspectRatio = aspectRatio,
    )
}

internal fun resolvedMediaGenBaseUrl(provider: MediaGenerationProviderSetting): String = when (provider) {
    is MediaGenerationProviderSetting.Aliyun -> {
        val placeholder = MediaGenerationProviderSetting.Aliyun.WORKSPACE_PLACEHOLDER
        val base = provider.baseUrl.trimEnd('/')
        if (placeholder in base && provider.workspaceId.isNotBlank()) {
            base.replace(placeholder, provider.workspaceId.trim())
        } else {
            base
        }
    }
    is MediaGenerationProviderSetting.OpenAI,
    is MediaGenerationProviderSetting.Volcengine,
    is MediaGenerationProviderSetting.MiniMax,
    is MediaGenerationProviderSetting.OpenRouter,
    -> provider.baseUrl.trimEnd('/')
}

private fun aiProviderBaseUrl(provider: ProviderSetting): String? = when (provider) {
    is ProviderSetting.OpenAI -> provider.baseUrl
    is ProviderSetting.Google -> provider.baseUrl
    is ProviderSetting.Claude -> provider.baseUrl
    is ProviderSetting.Siwc, is ProviderSetting.Codex,
    is ProviderSetting.Devin,
    is ProviderSetting.Antigravity,
    -> null
}

private fun decodeBoundedBase64Image(raw: String, maxBytes: Int = MAX_RAW_IMAGE_DOWNLOAD_BYTES): ByteArray {
    val trimmed = raw.trim()
    val payload = DATA_URI_BASE64_REGEX.matchEntire(trimmed)?.groupValues?.get(1) ?: trimmed
    val clean = payload.replace(Regex("\\s+"), "")
    if (clean.isEmpty()) throw IllegalArgumentException("Empty base64 image payload")
    val estimated = (clean.length.toLong() * 3L) / 4L
    if (estimated > maxBytes.toLong() + 4L) {
        throw IOException("Decoded image exceeds ${maxBytes / (1024 * 1024)} MiB limit")
    }
    val decoded = Base64.getDecoder().decode(clean)
    if (decoded.size > maxBytes) {
        throw IOException("Decoded image exceeds ${maxBytes / (1024 * 1024)} MiB limit")
    }
    if (decoded.isEmpty()) throw IllegalArgumentException("Empty decoded image")
    return decoded
}

private fun buildMergedPrompt(prompt: String, styleHint: String): String {
    val cleanPrompt = prompt.trim()
    val cleanStyle = styleHint.trim()
    return when {
        cleanPrompt.isEmpty() -> ""
        cleanStyle.isEmpty() -> cleanPrompt
        else -> "$cleanPrompt\nStyle: $cleanStyle"
    }
}

private fun trackingPathParts(dest: ValidatedMediaDestination): List<String> =
    if (dest.tracksMediaSlot && dest.slotId != null) {
        listOf("mediaSlots") + dest.slotId.split('.')
    } else {
        val hash12 = MessageDigest.getInstance("SHA-256")
            .digest(dest.destinationPath.toByteArray(Charsets.UTF_8))
            .take(6)
            .joinToString("") { "%02x".format(it) }
        listOf("_mediaGen", "t_$hash12")
    }

private fun buildTrackingPatch(
    dest: ValidatedMediaDestination,
    status: String,
    requestId: String?,
    error: String?,
): JsonObject {
    val fields = linkedMapOf<String, JsonElement>(
        "status" to JsonPrimitive(status),
        "requestId" to (requestId?.let(::JsonPrimitive) ?: JsonNull),
        "error" to (error?.let(::JsonPrimitive) ?: JsonNull),
    )
    return wrapJsonPatch(trackingPathParts(dest), JsonObject(fields))
}

private fun stillOwnsSlot(
    state: JsonObject,
    dest: ValidatedMediaDestination,
    expectedRequestId: String,
    expectedTargetValue: JsonElement?,
): Boolean {
    val tracker = readJsonAtPath(state, trackingPathParts(dest)) as? JsonObject ?: return false
    val currentRequestId = (tracker["requestId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (currentRequestId != expectedRequestId) return false
    val currentTargetValue = readJsonAtPath(state, dest.targetPathParts)
    return currentTargetValue == expectedTargetValue
}

private fun conciseErrorMessage(error: Throwable): String {
    val raw = error.message?.trim().orEmpty()
    if (raw.isEmpty()) return error::class.simpleName ?: "生成失败"
    val firstLine = raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    return firstLine.take(140).ifEmpty { "生成失败" }
}

/**
 * Coordinates asynchronous AI image generation for board slots on [AppScope] (Phase 4B E5).
 *
 * Guarantees branch-anchored commits, deduplication per `(boardId, conversationId, anchor, destinationPath)`,
 * P0-6 destination authorization & controlled SSRF-safe downloads, P1-5 requestId ownership verification,
 * and P1-6 provider capability filtering & bounded asset normalization.
 */
class BoardMediaGenCoordinator internal constructor(
    private val repository: BoardRepository,
    private val scope: CoroutineScope,
    private val loadSettings: suspend () -> Settings,
    private val generateWithMediaGen: (
        MediaGenerationProviderSetting,
        MediaGenerationModel,
        MediaGenerationRequest,
    ) -> Flow<MediaGenerationTask>,
    private val generateWithAi: suspend (ProviderSetting, ImageGenerationParams) -> Flow<ImageGenerationItem>,
    private val downloadBytes: suspend (
        url: String,
        providerBaseUrl: String?,
        authHeadersForOrigin: (String) -> Map<String, String>,
    ) -> ByteArray,
    private val normalizeImage: (ByteArray, Int) -> NormalizedAsset,
    private val timeoutMs: Long = DEFAULT_MEDIA_GEN_TIMEOUT_MS,
    private val requestIdGenerator: () -> String = { Uuid.random().toString() },
) {
    constructor(
        repository: BoardRepository,
        settingsStore: SettingsStore,
        mediaGenerationManager: MediaGenerationManager,
        providerManager: ProviderManager,
        okHttpClient: OkHttpClient,
        appScope: AppScope,
    ) : this(
        repository = repository,
        scope = appScope,
        loadSettings = { settingsStore.settingsFlow.first { !it.init } },
        generateWithMediaGen = { provider, model, req ->
            mediaGenerationManager.generate(provider, model, req)
        },
        generateWithAi = { provider, params ->
            providerManager.getProviderByType(provider).generateImage(provider, params)
        },
        downloadBytes = { url, baseUrl, authHeaders ->
            downloadImageBytesControlled(
                url = url,
                providerBaseUrl = baseUrl,
                authHeadersForOrigin = authHeaders,
                client = okHttpClient,
            )
        },
        normalizeImage = ::normalizeToBoardAsset,
    )

    private class InFlightEntry(
        val requestId: String,
        @Volatile var job: Job? = null,
    )

    private val inFlight = ConcurrentHashMap<BoardMediaGenDedupeKey, InFlightEntry>()

    private val _inFlightKeys = MutableStateFlow<Set<BoardMediaGenDedupeKey>>(emptySet())
    val inFlightKeys: StateFlow<Set<BoardMediaGenDedupeKey>> = _inFlightKeys.asStateFlow()

    private val _latestNotice = MutableStateFlow<BoardMediaGenNotice?>(null)
    val latestNotice: StateFlow<BoardMediaGenNotice?> = _latestNotice.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    fun clearNotice(id: String? = null) {
        val cur = _latestNotice.value ?: return
        if (id == null || cur.id == id) {
            _latestNotice.value = null
            _statusMessage.value = null
        }
    }

    fun isInFlight(
        boardId: String,
        conversationId: String,
        anchorMessageId: String?,
        destinationPath: String,
    ): Boolean = inFlight.containsKey(
        BoardMediaGenDedupeKey(boardId, conversationId, anchorMessageId.orEmpty(), destinationPath)
    )

    /** Cancels an active in-flight generation job for [dedupeKey], if any. */
    fun cancel(dedupeKey: BoardMediaGenDedupeKey): Boolean {
        val entry = inFlight[dedupeKey] ?: return false
        entry.job?.cancel()
        return true
    }

    fun activeRequestIds(): Set<String> = inFlight.values.mapTo(HashSet()) { it.requestId }

    internal fun activeJobFor(dedupeKey: BoardMediaGenDedupeKey): Job? = inFlight[dedupeKey]?.job

    /** Fire-and-forget entry point for UI callers such as `ChatBoard.handle`. */
    fun submit(
        boardId: String,
        conversationId: String,
        pathMessageIds: List<String>,
        anchorMessageId: String?,
        request: BoardMediaGenRequest,
        boardSettings: BoardSettings? = null,
        ensureSaved: (suspend () -> Unit)? = null,
        onNotice: ((BoardMediaGenNotice) -> Unit)? = null,
    ): Job = scope.launch {
        enqueue(
            boardId = boardId,
            conversationId = conversationId,
            pathMessageIds = pathMessageIds,
            anchorMessageId = anchorMessageId,
            request = request,
            boardSettings = boardSettings,
            ensureSaved = ensureSaved,
            onNotice = onNotice,
        )
    }

    /**
     * Validates target & destination, commits Step 1 (`generating` + `requestId`) on the captured branch,
     * and only after Step 1 succeeds launches Step 2 (remote generation) + Step 3 (ownership-verified writeback).
     */
    suspend fun enqueue(
        boardId: String,
        conversationId: String,
        pathMessageIds: List<String>,
        anchorMessageId: String?,
        request: BoardMediaGenRequest,
        boardSettings: BoardSettings? = null,
        ensureSaved: (suspend () -> Unit)? = null,
        onNotice: ((BoardMediaGenNotice) -> Unit)? = null,
    ): BoardMediaGenEnqueueResult {
        val capturedPath = pathMessageIds.toList()
        val effectiveSettings = boardSettings
            ?: repository.getBoard(boardId)?.decodeSettings()
            ?: BoardSettings()
        val appSettings = loadSettings()

        val target = when (val resolved = resolveImageGenTarget(effectiveSettings, appSettings)) {
            is MediaGenTargetResolution.ConfiguredModelMissing -> {
                emitNotice(
                    BoardMediaGenNotice(
                        boardId = boardId,
                        slotId = request.slotId.trim(),
                        destinationPath = request.targetStatePath.trim(),
                        kind = BoardMediaGenNotice.Kind.CONFIGURED_MODEL_MISSING,
                        message = resolved.reason,
                    ),
                    onNotice,
                )
                return BoardMediaGenEnqueueResult.ConfiguredModelMissing(
                    providerId = resolved.providerId,
                    modelId = resolved.modelId,
                    reason = resolved.reason,
                )
            }
            is MediaGenTargetResolution.NotConfigured -> {
                emitNotice(
                    BoardMediaGenNotice(
                        boardId = boardId,
                        slotId = request.slotId.trim(),
                        destinationPath = request.targetStatePath.trim(),
                        kind = BoardMediaGenNotice.Kind.NOT_CONFIGURED,
                        message = resolved.reason,
                    ),
                    onNotice,
                )
                return BoardMediaGenEnqueueResult.NotConfigured(resolved.reason)
            }
            is MediaGenTargetResolution.MediaGen,
            is MediaGenTargetResolution.AiLegacy,
            -> resolved
        }

        val cleanSlotId = request.slotId.trim()
        val candidateDestination = request.targetStatePath.trim().ifEmpty {
            cleanSlotId.takeIf { it.isNotEmpty() }?.let { "mediaSlots.$it.src" }.orEmpty()
        }
        if (candidateDestination.isEmpty()) {
            val reason = "缺少有效的生图目标路径或槽位标识"
            emitNotice(
                BoardMediaGenNotice(
                    boardId = boardId,
                    slotId = cleanSlotId,
                    destinationPath = "",
                    kind = BoardMediaGenNotice.Kind.REJECTED,
                    message = reason,
                ),
                onNotice,
            )
            return BoardMediaGenEnqueueResult.Rejected(reason)
        }

        val dedupeKey = BoardMediaGenDedupeKey(
            boardId = boardId,
            conversationId = conversationId,
            anchorMessageId = anchorMessageId.orEmpty(),
            destinationPath = candidateDestination,
        )
        val requestId = requestIdGenerator()
        val entry = InFlightEntry(requestId = requestId)
        if (inFlight.putIfAbsent(dedupeKey, entry) != null) {
            emitNotice(
                BoardMediaGenNotice(
                    boardId = boardId,
                    slotId = cleanSlotId,
                    destinationPath = candidateDestination,
                    kind = BoardMediaGenNotice.Kind.DUPLICATE,
                    message = "该图像槽位正在生成中，请稍候",
                ),
                onNotice,
            )
            return BoardMediaGenEnqueueResult.AlreadyInFlight(dedupeKey)
        }
        refreshInFlightKeys()

        var launched = false
        try {
            ensureSaved?.invoke()

            var validated: ValidatedMediaDestination? = null
            var mergedPrompt: String? = null
            var previousTargetValue: JsonElement? = null
            var rejectionReason: String? = null

            val step1Revision = repository.tryCommitOnBranch(
                boardId = boardId,
                conversationId = conversationId,
                pathMessageIds = capturedPath,
                anchorMessageId = anchorMessageId,
                source = BoardRevisionSource.USER,
            ) { _, latestSnapshot, latestBlobs ->
                val dest = validateMediaGenDestination(
                    snapshot = latestSnapshot,
                    blobs = latestBlobs,
                    revealHidden = effectiveSettings.revealHidden,
                    request = request,
                )
                if (dest == null) {
                    rejectionReason = "生图目标路径不受支持或处于隐藏状态"
                    return@tryCommitOnBranch null
                }
                val promptFromRequest = request.prompt.trim()
                val promptFromSlot = if (promptFromRequest.isEmpty() && dest.slotId != null) {
                    (readJsonAtPath(latestSnapshot.state, listOf("mediaSlots") + dest.slotId.split('.') + "prompt") as? JsonPrimitive)
                        ?.takeIf { it.isString }?.content?.trim().orEmpty()
                } else {
                    ""
                }
                val merged = buildMergedPrompt(promptFromRequest.ifEmpty { promptFromSlot }, request.styleHint)
                if (merged.isEmpty()) {
                    rejectionReason = "请先提供图像描述（prompt）"
                    return@tryCommitOnBranch null
                }
                validated = dest
                mergedPrompt = merged
                previousTargetValue = readJsonAtPath(latestSnapshot.state, dest.targetPathParts)
                listOf(
                    BoardOp.StateMerge(
                        buildTrackingPatch(
                            dest = dest,
                            status = "generating",
                            requestId = requestId,
                            error = null,
                        )
                    )
                )
            }

            val dest = validated
            val promptToRun = mergedPrompt
            if (step1Revision == null || dest == null || promptToRun == null) {
                val reason = rejectionReason ?: "无法启动生图任务"
                emitNotice(
                    BoardMediaGenNotice(
                        boardId = boardId,
                        slotId = cleanSlotId,
                        destinationPath = candidateDestination,
                        kind = BoardMediaGenNotice.Kind.REJECTED,
                        message = reason,
                    ),
                    onNotice,
                )
                return BoardMediaGenEnqueueResult.Rejected(reason)
            }

            val job = scope.launch(start = CoroutineStart.LAZY) {
                executeGeneration(
                    dedupeKey = dedupeKey,
                    entry = entry,
                    boardId = boardId,
                    conversationId = conversationId,
                    capturedPath = capturedPath,
                    anchorMessageId = anchorMessageId,
                    request = request,
                    dest = dest,
                    requestId = requestId,
                    previousTargetValue = previousTargetValue,
                    initialBoardSettings = effectiveSettings,
                    target = target,
                    prompt = promptToRun,
                    onNotice = onNotice,
                )
            }
            entry.job = job
            launched = true
            job.start()

            emitNotice(
                BoardMediaGenNotice(
                    boardId = boardId,
                    slotId = dest.slotId.orEmpty(),
                    destinationPath = dest.destinationPath,
                    kind = BoardMediaGenNotice.Kind.STARTED,
                    message = "正在生成看板图像…",
                ),
                onNotice,
            )
            return BoardMediaGenEnqueueResult.Started(
                requestId = requestId,
                destination = dest,
                dedupeKey = dedupeKey,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = conciseErrorMessage(e)
            emitNotice(
                BoardMediaGenNotice(
                    boardId = boardId,
                    slotId = cleanSlotId,
                    destinationPath = candidateDestination,
                    kind = BoardMediaGenNotice.Kind.REJECTED,
                    message = reason,
                ),
                onNotice,
            )
            return BoardMediaGenEnqueueResult.Rejected(reason)
        } finally {
            if (!launched) {
                releaseInFlight(dedupeKey, entry)
            }
        }
    }

    /**
     * Resets stale `generating` slots left over from a previous process/crash (whose `requestId` has no
     * live in-flight job) back to `idle`, allowing the user to tap and retry without auto-recharging.
     */
    suspend fun recoverStaleGeneratingSlots(
        boardId: String,
        conversationId: String,
        pathMessageIds: List<String>,
        anchorMessageId: String?,
    ): Int {
        var recovered = 0
        val activeRequestIds = inFlight.values.mapTo(HashSet()) { it.requestId }
        repository.tryCommitOnBranch(
            boardId = boardId,
            conversationId = conversationId,
            pathMessageIds = pathMessageIds.toList(),
            anchorMessageId = anchorMessageId,
            source = BoardRevisionSource.USER,
        ) { _, latestSnapshot, _ ->
            val rootPatches = linkedMapOf<String, JsonElement>()

            fun collectStaleContainer(obj: JsonObject, depth: Int): JsonObject? {
                if (depth > 6) return null
                val status = (obj["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val childPatches = linkedMapOf<String, JsonElement>()
                if (status == "generating") {
                    val storedRequestId = (obj["requestId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (storedRequestId == null || storedRequestId !in activeRequestIds) {
                        childPatches["status"] = JsonPrimitive("idle")
                        childPatches["requestId"] = JsonNull
                        recovered++
                    }
                }
                for ((key, rawChild) in obj) {
                    val childObj = rawChild as? JsonObject ?: continue
                    collectStaleContainer(childObj, depth + 1)?.let { childPatches[key] = it }
                }
                return childPatches.takeIf { it.isNotEmpty() }?.let(::JsonObject)
            }

            (latestSnapshot.state["mediaSlots"] as? JsonObject)?.let { container ->
                collectStaleContainer(container, depth = 0)?.let { rootPatches["mediaSlots"] = it }
            }
            (latestSnapshot.state["_mediaGen"] as? JsonObject)?.let { container ->
                collectStaleContainer(container, depth = 0)?.let { rootPatches["_mediaGen"] = it }
            }
            if (rootPatches.isEmpty()) null else listOf(BoardOp.StateMerge(JsonObject(rootPatches)))
        }
        return recovered
    }

    private suspend fun executeGeneration(
        dedupeKey: BoardMediaGenDedupeKey,
        entry: InFlightEntry,
        boardId: String,
        conversationId: String,
        capturedPath: List<String>,
        anchorMessageId: String?,
        request: BoardMediaGenRequest,
        dest: ValidatedMediaDestination,
        requestId: String,
        previousTargetValue: JsonElement?,
        initialBoardSettings: BoardSettings,
        target: MediaGenTargetResolution,
        prompt: String,
        onNotice: ((BoardMediaGenNotice) -> Unit)?,
    ) {
        try {
            val rawBytes = withTimeout(timeoutMs) {
                when (target) {
                    is MediaGenTargetResolution.MediaGen -> fetchViaMediaGen(target, prompt, request.aspect)
                    is MediaGenTargetResolution.AiLegacy -> fetchViaAiLegacy(target, prompt)
                    is MediaGenTargetResolution.ConfiguredModelMissing,
                    is MediaGenTargetResolution.NotConfigured,
                    -> error("Unresolved target")
                }
            }

            val normalized = withContext(Dispatchers.Default) {
                normalizeImage(rawBytes, BoardPackCodec.MAX_SINGLE_ASSET_BYTES)
            }
            require(normalized.bytes.size <= BoardPackCodec.MAX_SINGLE_ASSET_BYTES) {
                "Normalized image exceeds ${BoardPackCodec.MAX_SINGLE_ASSET_BYTES / 1024} KB"
            }

            repository.putAsset(boardId, normalized.fileName, normalized.bytes)

            val latestSettings = repository.getBoard(boardId)?.decodeSettings() ?: initialBoardSettings
            var committed = false
            repository.tryCommitOnBranch(
                boardId = boardId,
                conversationId = conversationId,
                pathMessageIds = capturedPath,
                anchorMessageId = anchorMessageId,
                source = BoardRevisionSource.USER,
            ) { _, latestSnapshot, latestBlobs ->
                if (!stillOwnsSlot(latestSnapshot.state, dest, requestId, previousTargetValue)) {
                    return@tryCommitOnBranch null
                }
                val revalidated = validateMediaGenDestination(
                    snapshot = latestSnapshot,
                    blobs = latestBlobs,
                    revealHidden = latestSettings.revealHidden,
                    request = request,
                )
                if (revalidated == null || revalidated.destinationPath != dest.destinationPath) {
                    return@tryCommitOnBranch null
                }
                val valuePatch = wrapJsonPatch(dest.targetPathParts, JsonPrimitive("asset:${normalized.fileName}"))
                val statusPatch = buildTrackingPatch(
                    dest = dest,
                    status = "ready",
                    requestId = null,
                    error = null,
                )
                committed = true
                listOf(BoardOp.StateMerge(valuePatch.mergePatch(statusPatch)))
            }

            if (committed) {
                emitNotice(
                    BoardMediaGenNotice(
                        boardId = boardId,
                        slotId = dest.slotId.orEmpty(),
                        destinationPath = dest.destinationPath,
                        kind = BoardMediaGenNotice.Kind.SUCCEEDED,
                        message = "看板图像已生成",
                    ),
                    onNotice,
                )
            }
        } catch (e: TimeoutCancellationException) {
            val msg = "生图超时（超过 ${timeoutMs / 1000} 秒），可重试"
            commitFailureIfStillOwner(
                boardId = boardId,
                conversationId = conversationId,
                capturedPath = capturedPath,
                anchorMessageId = anchorMessageId,
                dest = dest,
                requestId = requestId,
                previousTargetValue = previousTargetValue,
                errorMessage = msg,
            )
            emitNotice(
                BoardMediaGenNotice(
                    boardId = boardId,
                    slotId = dest.slotId.orEmpty(),
                    destinationPath = dest.destinationPath,
                    kind = BoardMediaGenNotice.Kind.FAILED,
                    message = msg,
                ),
                onNotice,
            )
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                repository.tryCommitOnBranch(
                    boardId = boardId,
                    conversationId = conversationId,
                    pathMessageIds = capturedPath,
                    anchorMessageId = anchorMessageId,
                    source = BoardRevisionSource.USER,
                ) { _, latestSnapshot, _ ->
                    if (!stillOwnsSlot(latestSnapshot.state, dest, requestId, previousTargetValue)) {
                        return@tryCommitOnBranch null
                    }
                    listOf(
                        BoardOp.StateMerge(
                            buildTrackingPatch(
                                dest = dest,
                                status = "idle",
                                requestId = null,
                                error = null,
                            )
                        )
                    )
                }
            }
            throw e
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Board image generation failed for ${dest.destinationPath}", e) }
            val msg = conciseErrorMessage(e)
            commitFailureIfStillOwner(
                boardId = boardId,
                conversationId = conversationId,
                capturedPath = capturedPath,
                anchorMessageId = anchorMessageId,
                dest = dest,
                requestId = requestId,
                previousTargetValue = previousTargetValue,
                errorMessage = msg,
            )
            emitNotice(
                BoardMediaGenNotice(
                    boardId = boardId,
                    slotId = dest.slotId.orEmpty(),
                    destinationPath = dest.destinationPath,
                    kind = BoardMediaGenNotice.Kind.FAILED,
                    message = msg,
                ),
                onNotice,
            )
        } finally {
            releaseInFlight(dedupeKey, entry)
        }
    }

    private suspend fun fetchViaMediaGen(
        target: MediaGenTargetResolution.MediaGen,
        prompt: String,
        aspect: String,
    ): ByteArray {
        val req = buildMediaGenRequest(prompt = prompt, aspect = aspect, capabilities = target.capabilities)
        var terminalTask: MediaGenerationTask? = null
        // Collect cold flow ONCE; MediaGenerationManager.generate creates a remote task on each collection.
        generateWithMediaGen(target.provider, target.model, req).collect { task ->
            if (task.isTerminal) {
                terminalTask = task
            }
        }
        val task = terminalTask ?: throw IllegalStateException("生图任务未返回终态结果")
        if (task.status != MediaGenerationStatus.SUCCEEDED) {
            val detail = task.error?.message?.trim()?.takeIf { it.isNotEmpty() }
            throw IllegalStateException(detail ?: "生图失败（${task.status.name}）")
        }
        val output = task.outputs.firstOrNull {
            !it.mimeType.startsWith("video/", ignoreCase = true) && (it.data != null || !it.url.isNullOrBlank())
        } ?: throw IllegalStateException("生图未返回可用图像")

        val inlineData = output.data
        if (inlineData != null) {
            if (inlineData.isEmpty()) throw IllegalStateException("生图返回了空图像数据")
            if (inlineData.size > MAX_RAW_IMAGE_DOWNLOAD_BYTES) {
                throw IOException("Image exceeds ${MAX_RAW_IMAGE_DOWNLOAD_BYTES / (1024 * 1024)} MiB limit")
            }
            return inlineData
        }
        val outputUrl = output.url?.trim().orEmpty()
        return downloadBytes(
            outputUrl,
            resolvedMediaGenBaseUrl(target.provider),
        ) { hopUrl -> target.provider.downloadHeaders(hopUrl) }
    }

    private suspend fun fetchViaAiLegacy(
        target: MediaGenTargetResolution.AiLegacy,
        prompt: String,
    ): ByteArray {
        val params = ImageGenerationParams(
            model = target.model,
            prompt = prompt,
            numOfImages = 1,
            size = ImageGenSize.AUTO.value,
            customHeaders = target.model.customHeaders,
            customBody = target.model.customBodies,
        )
        var finalItem: ImageGenerationItem? = null
        generateWithAi(target.provider, params).collect { item ->
            if (!item.partial && finalItem == null) {
                finalItem = item
            }
        }
        val item = finalItem ?: throw IllegalStateException("生图未返回图像结果")
        val payload = item.data.trim()
        return if (payload.startsWith("http://", ignoreCase = true) || payload.startsWith("https://", ignoreCase = true)) {
            downloadBytes(payload, aiProviderBaseUrl(target.provider)) { emptyMap() }
        } else {
            decodeBoundedBase64Image(payload)
        }
    }

    private suspend fun commitFailureIfStillOwner(
        boardId: String,
        conversationId: String,
        capturedPath: List<String>,
        anchorMessageId: String?,
        dest: ValidatedMediaDestination,
        requestId: String,
        previousTargetValue: JsonElement?,
        errorMessage: String,
    ) {
        withContext(NonCancellable) {
            runCatching {
                repository.tryCommitOnBranch(
                    boardId = boardId,
                    conversationId = conversationId,
                    pathMessageIds = capturedPath,
                    anchorMessageId = anchorMessageId,
                    source = BoardRevisionSource.USER,
                ) { _, latestSnapshot, _ ->
                    if (!stillOwnsSlot(latestSnapshot.state, dest, requestId, previousTargetValue)) {
                        return@tryCommitOnBranch null
                    }
                    // Never erase or overwrite existing image at targetStatePath on failure.
                    listOf(
                        BoardOp.StateMerge(
                            buildTrackingPatch(
                                dest = dest,
                                status = "error",
                                requestId = null,
                                error = errorMessage,
                            )
                        )
                    )
                }
            }
        }
    }

    private fun releaseInFlight(key: BoardMediaGenDedupeKey, entry: InFlightEntry) {
        if (inFlight.remove(key, entry)) {
            refreshInFlightKeys()
        }
    }

    private fun refreshInFlightKeys() {
        _inFlightKeys.value = inFlight.keys.toSet()
    }

    private fun emitNotice(notice: BoardMediaGenNotice, onNotice: ((BoardMediaGenNotice) -> Unit)?) {
        _latestNotice.value = notice
        _statusMessage.value = notice.message
        onNotice?.invoke(notice)
    }
}

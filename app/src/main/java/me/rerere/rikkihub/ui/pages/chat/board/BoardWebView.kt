package me.rerere.rikkihub.ui.pages.chat.board

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.MapEditSaveRequest
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.ui.components.webview.WebViewLocalAssets
import me.rerere.rikkihub.utils.JsonInstant
import org.koin.compose.koinInject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private const val BOARD_URL = "https://rikkihub.local/assets/board/board.html"
internal const val PREVIEW_BOARD_ID = "__preview__"
private const val USER_ACTIVATION_WINDOW_MS = 1_200L
private const val EDITOR_ACTIVATION_WINDOW_MS = 5_000L
internal const val MAX_BRIDGE_MESSAGE_BYTES = 160 * 1024
internal const val MAX_BRIDGE_MESSAGE_DEPTH = 32

/** Native vertical-drag callbacks used by the status-bar (dock) touch host. */
interface DockGestureCallbacks {
    fun onVerticalDragStart(downRawY: Float)
    fun onVerticalDragDelta(deltaYPx: Float)
    fun onVerticalDragEnd(velocityYPxPerSec: Float, cancelled: Boolean)
}

/** A message from the board runtime. Panel scripts can only reach the host through the runtime. */
sealed interface BoardMessage {
    data class Fill(val text: String) : BoardMessage
    data class Send(val text: String) : BoardMessage
    data class Report(val text: String) : BoardMessage
    data class SetState(val patch: JsonObject) : BoardMessage
    data class Copy(val text: String) : BoardMessage
    data class OpenLink(val url: String) : BoardMessage
    data class Local(val panelId: String, val key: String, val value: JsonElement?) : BoardMessage
    data class PanelError(val panelId: String, val message: String) : BoardMessage
    data class Pin(val panelId: String, val pinned: Boolean) : BoardMessage
    data class Collapse(val panelId: String, val collapsed: Boolean) : BoardMessage
    data class Expand(val panelId: String) : BoardMessage
    data class Height(val px: Int) : BoardMessage
    data class DockMetrics(val heightDp: Int, val hasContent: Boolean, val pendingFrames: Int) : BoardMessage
    data class RequestHeight(val dp: Int) : BoardMessage
    data class OpenEntity(val entityId: String, val fromPanelId: String? = null) : BoardMessage
    data class LocateEntity(val entityId: String) : BoardMessage
    data class OpenLightbox(
        val src: String,
        val caption: String = "",
        val meta: String = "",
        val entityId: String = "",
    ) : BoardMessage
    data class RequestMediaGen(
        val slotId: String = "",
        val aspect: String = "16:9",
        val prompt: String = "",
        val styleHint: String = "",
        val targetStatePath: String = "",
        val entityId: String = "",
    ) : BoardMessage
    data class CommitOps(val ops: List<BoardOp>) : BoardMessage
    data class PatchItem(
        val arrayPath: String,
        val rowId: String,
        val field: String,
        val value: JsonElement,
    ) : BoardMessage
    data class AdvanceTurn(
        val entriesPath: String,
        val activePath: String,
        val roundPath: String? = null,
        val delta: Int = 1,
    ) : BoardMessage
    data class MapEditSave(val request: MapEditSaveRequest, val editorSessionId: String) : BoardMessage
    data class ExportMap(val panelId: String, val title: String, val content: String, val editorSessionId: String) : BoardMessage
    data class MapEditorState(val editing: Boolean, val dirty: Boolean, val panelId: String) : BoardMessage
    data class OpenFocusEdit(val panelId: String, val nodePath: String, val layerId: String) : BoardMessage
    data class EnableGm(val panelId: String) : BoardMessage
    data object OpenFocus : BoardMessage
    data object OpenTray : BoardMessage
    data object CloseTray : BoardMessage
    data object Ready : BoardMessage
    data object Close : BoardMessage

    companion object {
        internal fun withinRawLimits(json: String): Boolean {
            if (json.toByteArray(Charsets.UTF_8).size > MAX_BRIDGE_MESSAGE_BYTES) return false
            return runCatching {
                BoardPackCodec.checkRawLimits(json, MAX_BRIDGE_MESSAGE_BYTES, MAX_BRIDGE_MESSAGE_DEPTH)
            }.isSuccess
        }

        fun parse(json: String): BoardMessage? {
            if (!withinRawLimits(json)) return null
            val obj = runCatching { JsonInstant.parseToJsonElement(json).jsonObject }.getOrNull() ?: return null
            fun str(key: String) = (obj[key] as? JsonPrimitive)?.contentOrNull
            fun bool(key: String) = (obj[key] as? JsonPrimitive)?.booleanOrNull
            val panelId = str("panelId").orEmpty()
            return when (str("type")) {
                // A blank text would wipe the user's draft (fill) or send nothing (send).
                "fill" -> str("text")?.takeIf { it.isNotBlank() }?.let(::Fill)
                "send" -> str("text")?.takeIf { it.isNotBlank() }?.let(::Send)
                "report" -> str("text")?.let(::Report)
                "copy" -> str("text")?.let(::Copy)
                "openLink" -> str("url")?.let(::OpenLink)
                "setState" -> (obj["patch"] as? JsonObject)?.let(::SetState)
                "local" -> str("key")?.let { Local(panelId, it, obj["value"]) }
                "panelError" -> PanelError(panelId, str("message").orEmpty())
                "pin" -> Pin(panelId, bool("pinned") ?: false)
                "collapse" -> Collapse(panelId, bool("collapsed") ?: false)
                "expand" -> Expand(panelId)
                "height" -> (obj["height"] as? JsonPrimitive)?.doubleOrNull?.let { Height(it.roundToInt()) }
                "dockMetrics" -> {
                    val heightDp = (obj["height"] as? JsonPrimitive)?.doubleOrNull?.roundToInt() ?: 0
                    val hasContent = bool("hasContent") ?: true
                    val pendingFrames = (obj["pendingFrames"] as? JsonPrimitive)?.intOrNull ?: 0
                    DockMetrics(heightDp.coerceAtLeast(0), hasContent, pendingFrames.coerceAtLeast(0))
                }
                "requestHeight" -> (obj["height"] as? JsonPrimitive)?.doubleOrNull?.let {
                    if (it.isFinite() && it > 0.0) RequestHeight(it.roundToInt()) else null
                }
                "openEntity" -> str("entityId")?.trim()?.takeIf { it.isNotEmpty() }?.let { entityId ->
                    OpenEntity(entityId, str("fromPanelId")?.trim()?.takeIf { it.isNotEmpty() })
                }
                "locateEntity" -> str("entityId")?.trim()?.takeIf { it.isNotEmpty() }?.let(::LocateEntity)
                "openLightbox" -> str("src")?.trim()?.takeIf { it.isNotEmpty() }?.let { src ->
                    OpenLightbox(
                        src = src,
                        caption = str("caption").orEmpty(),
                        meta = str("meta").orEmpty(),
                        entityId = str("entityId").orEmpty(),
                    )
                }
                "requestMediaGen" -> RequestMediaGen(
                    slotId = str("slotId").orEmpty(),
                    aspect = str("aspect").orEmpty().ifBlank { "16:9" },
                    prompt = str("prompt").orEmpty(),
                    styleHint = str("styleHint").orEmpty(),
                    targetStatePath = str("targetStatePath").orEmpty(),
                    entityId = str("entityId").orEmpty(),
                )
                "commitOps" -> obj["ops"]?.let { el ->
                    runCatching { BoardOp.parseList(el) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(::CommitOps)
                }
                "patchItem" -> {
                    val arrayPath = str("arrayPath")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val rowId = str("rowId")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val field = str("field")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val value = obj["value"] ?: return null
                    PatchItem(arrayPath = arrayPath, rowId = rowId, field = field, value = value)
                }
                "advanceTurn" -> {
                    val entriesPath = str("entriesPath")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val activePath = str("activePath")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val roundPath = str("roundPath")?.trim()?.takeIf { it.isNotEmpty() }
                    val delta = ((obj["delta"] as? JsonPrimitive)?.intOrNull ?: 1).coerceIn(-1, 1)
                    if (delta == 0) return null
                    AdvanceTurn(entriesPath = entriesPath, activePath = activePath, roundPath = roundPath, delta = delta)
                }
                "mapEditSave" -> {
                    val requestId = str("requestId")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val sessionId = str("editorSessionId")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val boardId = str("boardId")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val pid = panelId.trim().takeIf { it.isNotEmpty() } ?: return null
                    val nodePath = str("nodePath")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val layerId = str("layerId")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val req = MapEditSaveRequest(
                        requestId = requestId,
                        boardId = boardId,
                        baseRevisionId = str("baseRevisionId")?.trim()?.takeIf { it.isNotEmpty() },
                        panelId = pid,
                        nodePath = nodePath,
                        layerId = layerId,
                        terrainChanged = bool("terrainChanged") ?: false,
                        fogChanged = bool("fogChanged") ?: false,
                        terrainLockedChanged = bool("terrainLockedChanged") ?: false,
                        unitsChanged = bool("unitsChanged") ?: false,
                        forceOverwrite = bool("forceOverwrite") ?: false,
                        terrainLocked = bool("terrainLocked"),
                        layer = obj["layer"] as? JsonObject,
                        unitPatches = (obj["unitPatches"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty(),
                        unitCreates = (obj["unitCreates"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty(),
                        unitRemoves = (obj["unitRemoves"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.orEmpty(),
                        currentChanged = bool("currentChanged") ?: false,
                        current = str("current"),
                        conversionGrid = obj["conversionGrid"] as? JsonObject,
                    )
                    MapEditSave(req, sessionId)
                }
                "exportMap" -> {
                    val pid = panelId.trim().takeIf { it.isNotEmpty() } ?: return null
                    val sessionId = str("editorSessionId")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    val content = str("content")?.takeIf { it.isNotBlank() } ?: return null
                    ExportMap(
                        panelId = pid,
                        title = str("title").orEmpty(),
                        content = content,
                        editorSessionId = sessionId,
                    )
                }
                "mapEditorState" -> MapEditorState(
                    editing = bool("editing") ?: false,
                    dirty = bool("dirty") ?: false,
                    panelId = panelId,
                )
                "openFocusEdit" -> panelId.trim().takeIf { it.isNotEmpty() }?.let { pid ->
                    OpenFocusEdit(
                        panelId = pid,
                        nodePath = str("nodePath").orEmpty(),
                        layerId = str("layerId").orEmpty(),
                    )
                }
                "enableGm" -> EnableGm(panelId)
                "openFocus" -> OpenFocus
                "openTray" -> OpenTray
                "closeTray" -> CloseTray
                "ready" -> Ready
                "close" -> Close
                else -> null
            }
        }
    }
}

private fun BoardMessage.requiresUserActivation(): Boolean = when (this) {
    BoardMessage.OpenFocus,
    BoardMessage.OpenTray,
    BoardMessage.CloseTray,
    BoardMessage.Close,
    is BoardMessage.OpenEntity,
    is BoardMessage.LocateEntity,
    is BoardMessage.OpenLightbox,
    is BoardMessage.RequestMediaGen,
    is BoardMessage.OpenFocusEdit,
    is BoardMessage.EnableGm,
    is BoardMessage.PatchItem,
    is BoardMessage.AdvanceTurn,
    -> true
    else -> false
}

/**
 * Hosts the board runtime. [payload] is the render payload without the token; it is pushed with
 * evaluateJavascript, which only reaches the main frame, so panel frames never see the token that
 * [BoardMessage]s must carry. Every request other than the runtime's own assets is refused.
 *
 * When [dockGestureCallbacks] is supplied (dock mode), a dedicated native [BoardTouchHost] wraps
 * the [WebView] so sub-slop taps and horizontal scrolling pass untouched to the WebView (including
 * sandboxed iframes), while vertical drags send one clean `ACTION_CANCEL` to the WebView and drive
 * the pull-up tray / collapse physics with zero Compose pointer-pass contention.
 *
 * When [sheetPullDownCallbacks] is supplied (tray / focus mode), [BoardTouchHost] runs in content-top
 * pull-down handoff mode: normal scrolls, maps, canvases, inputs, iframes, multi-touch pinches,
 * long-press selections, and active map editing stay with the WebView, while a downward drag starting
 * on eligible content at the very top smoothly hands off to the board sheet.
 */
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun BoardWebView(
    payload: JsonObject,
    paused: Boolean,
    onMessage: (BoardMessage) -> Unit,
    modifier: Modifier = Modifier,
    updating: Boolean = false,
    dockGestureCallbacks: DockGestureCallbacks? = null,
    sheetPullDownCallbacks: DockGestureCallbacks? = null,
    pendingFocusEntityId: String? = null,
    onFocusEntityHandled: () -> Unit = {},
    pendingMapTarget: BoardMapTarget? = null,
    onMapTargetHandled: () -> Unit = {},
    pendingEditMap: BoardMapEditTarget? = null,
    onEditMapHandled: () -> Unit = {},
    mapSaveAck: BoardMapSaveAck? = null,
    onMapSaveAckHandled: (BoardMapSaveAck) -> Unit = {},
    mapBackTrigger: Int = 0,
    onMapBackResult: (Boolean) -> Unit = {},
    previewMode: Boolean = false,
    previewAssets: Map<String, ByteArray> = emptyMap(),
) {
    var generation by remember { mutableIntStateOf(0) }
    val presetRegistry: BoardPresetRegistry = koinInject()
    val catalog by presetRegistry.catalog.collectAsState()
    LaunchedEffect(presetRegistry) { presetRegistry.ensureLoaded() }
    key(generation, previewMode) {
        val token = remember { Uuid.random().toString() }
        var ready by remember { mutableStateOf(false) }
        var pushedIconRevision by remember { mutableIntStateOf(-1) }
        var handledBackTrigger by remember { mutableIntStateOf(mapBackTrigger) }
        var webView by remember { mutableStateOf<WebView?>(null) }
        val latestOnMessage by rememberUpdatedState(onMessage)
        val latestPayload by rememberUpdatedState(payload)
        val latestPreviewAssets by rememberUpdatedState(previewAssets)
        val latestDockCallbacks by rememberUpdatedState(dockGestureCallbacks)
        val latestSheetPullDownCallbacks by rememberUpdatedState(sheetPullDownCallbacks)
        val latestOnFocusHandled by rememberUpdatedState(onFocusEntityHandled)
        val latestOnMapTargetHandled by rememberUpdatedState(onMapTargetHandled)
        val latestOnEditMapHandled by rememberUpdatedState(onEditMapHandled)
        val latestOnMapSaveAckHandled by rememberUpdatedState(onMapSaveAckHandled)
        val latestOnMapBackResult by rememberUpdatedState(onMapBackResult)
        val repository: BoardRepository = koinInject()
        val userActivationUptimeMs = remember { AtomicLong(0L) }
        val lastTouchOrKeyUptimeMs = remember { AtomicLong(0L) }
        val reportedEditing = remember { AtomicBoolean(false) }
        val readyFlag = remember { AtomicBoolean(false) }
        val disposed = remember { AtomicBoolean(false) }

        fun markUserActivated() {
            val now = SystemClock.uptimeMillis()
            userActivationUptimeMs.set(now)
            lastTouchOrKeyUptimeMs.set(now)
        }

        fun clearUserActivation() {
            userActivationUptimeMs.set(0L)
        }

        fun consumeFreshUserActivation(): Boolean {
            val stamped = userActivationUptimeMs.get()
            if (stamped <= 0L) return false
            val age = SystemClock.uptimeMillis() - stamped
            if (age !in 0L..USER_ACTIVATION_WINDOW_MS) {
                userActivationUptimeMs.compareAndSet(stamped, 0L)
                return false
            }
            return userActivationUptimeMs.compareAndSet(stamped, 0L)
        }

        fun hasFreshEditorActivation(): Boolean {
            val stamped = lastTouchOrKeyUptimeMs.get()
            if (stamped <= 0L) return false
            return (SystemClock.uptimeMillis() - stamped) in 0L..EDITOR_ACTIVATION_WINDOW_MS
        }

        AndroidView(
            modifier = modifier,
            factory = { context ->
                val touchHostMode = when {
                    dockGestureCallbacks != null -> BoardTouchHostMode.DOCK
                    sheetPullDownCallbacks != null -> BoardTouchHostMode.PULL_DOWN_HANDOFF
                    else -> null
                }
                val wv = WebView(context).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                    isVerticalScrollBarEnabled = false
                    isHorizontalScrollBarEnabled = false
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mediaPlaybackRequiresUserGesture = true
                    settings.setSupportZoom(false)
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.setSupportMultipleWindows(false)
                    if (touchHostMode == null) {
                        // Float/Background WebViews own their own scrolling and panning. Without this
                        // an ancestor horizontal gesture can steal a slightly angled vertical drag.
                        setOnTouchListener { view, event ->
                            when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> {
                                    view.parent?.requestDisallowInterceptTouchEvent(true)
                                    markUserActivated()
                                }
                                MotionEvent.ACTION_POINTER_DOWN,
                                MotionEvent.ACTION_POINTER_UP,
                                MotionEvent.ACTION_UP,
                                -> markUserActivated()
                                MotionEvent.ACTION_CANCEL -> clearUserActivation()
                            }
                            false
                        }
                    }
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action == KeyEvent.ACTION_UP &&
                            (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_SPACE)
                        ) {
                            markUserActivated()
                        }
                        false
                    }
                    val main = Handler(Looper.getMainLooper())
                    if (!previewMode) {
                        addJavascriptInterface(
                            object {
                                @JavascriptInterface
                                fun post(messageToken: String, json: String): Boolean {
                                    if (disposed.get() || messageToken != token) return false
                                    val message = BoardMessage.parse(json) ?: return false
                                    if (message is BoardMessage.MapEditorState) {
                                        reportedEditing.set(message.editing)
                                    }
                                    return main.post {
                                        if (disposed.get()) return@post
                                        when (message) {
                                            is BoardMessage.MapEditSave -> {
                                                if (!hasFreshEditorActivation()) {
                                                    val ack = JsonObject(
                                                        mapOf(
                                                            "requestId" to JsonPrimitive(message.request.requestId),
                                                            "status" to JsonPrimitive("rejected"),
                                                            "message" to JsonPrimitive(context.getString(R.string.board_map_save_activation_expired)),
                                                        )
                                                    )
                                                    webView?.evaluateJavascript(
                                                        "window.rkBoard&&rkBoard.onMapSaveResult(${JsonInstant.encodeToString(JsonObject.serializer(), ack)})",
                                                        null,
                                                    )
                                                    return@post
                                                }
                                                latestOnMessage(message)
                                            }
                                            is BoardMessage.ExportMap -> {
                                                if (!hasFreshEditorActivation()) return@post
                                                latestOnMessage(message)
                                            }
                                            is BoardMessage.MapEditorState -> {
                                                reportedEditing.set(message.editing)
                                                latestOnMessage(message)
                                            }
                                            else -> {
                                                if (message.requiresUserActivation() && !consumeFreshUserActivation()) return@post
                                                latestOnMessage(message)
                                            }
                                        }
                                    }
                                }
                            },
                            "RkBoardHost",
                        )
                    }
                    webViewClient = BoardWebViewClient(
                        context = context,
                        previewMode = previewMode,
                        previewAssetBytes = { name -> latestPreviewAssets[name] },
                        assetFile = { boardId, name ->
                            // Only the shown board's own images; never called in previewMode.
                            if (!previewMode && boardId == latestPayload["boardId"]?.jsonPrimitive?.contentOrNull) {
                                repository.assetFile(boardId, name)
                            } else {
                                null
                            }
                        },
                        onReady = {
                            if (!disposed.get()) {
                                readyFlag.set(true)
                                ready = true
                            }
                        },
                        onCrashed = {
                            disposed.set(true)
                            readyFlag.set(false)
                            main.post {
                                if (reportedEditing.getAndSet(false)) {
                                    latestOnMessage(BoardMessage.MapEditorState(editing = false, dirty = false, panelId = ""))
                                }
                                generation++
                            }
                        },
                    )
                    loadUrl(BOARD_URL)
                    webView = this
                }
                if (touchHostMode != null) {
                    BoardTouchHost(
                        context = context,
                        childWebView = wv,
                        mode = touchHostMode,
                        callbacksProvider = {
                            if (touchHostMode == BoardTouchHostMode.DOCK) latestDockCallbacks else latestSheetPullDownCallbacks
                        },
                        isEditing = { reportedEditing.get() },
                        isReady = { readyFlag.get() },
                        onUserActivated = ::markUserActivated,
                        onUserActivationCancelled = ::clearUserActivation,
                    )
                } else {
                    wv
                }
            },
        )

        LaunchedEffect(ready, catalog.loaded, catalog.revision, payload) {
            val view = webView ?: return@LaunchedEffect
            if (!ready || !catalog.loaded || disposed.get()) return@LaunchedEffect
            if (pushedIconRevision != catalog.revision) {
                pushedIconRevision = catalog.revision
                view.evaluateJavascript("window.rkBoardIcons&&rkBoardIcons.loadPacks(${catalog.runtimeIconPacksJson})", null)
            }
            val renderObj = if (previewMode) {
                JsonObject(payload - "token")
            } else {
                JsonObject(payload + ("token" to JsonPrimitive(token)))
            }
            view.evaluateJavascript("window.rkBoard&&rkBoard.render(${JsonInstant.encodeToString(JsonObject.serializer(), renderObj)})", null)
        }
        LaunchedEffect(ready, catalog.loaded, pendingFocusEntityId) {
            val view = webView ?: return@LaunchedEffect
            val targetId = pendingFocusEntityId?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
            if (!ready || !catalog.loaded || disposed.get()) return@LaunchedEffect
            val encoded = JsonInstant.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(targetId))
            view.evaluateJavascript("window.rkBoard&&rkBoard.focusEntity($encoded)", null)
            latestOnFocusHandled()
        }
        LaunchedEffect(ready, catalog.loaded, pendingMapTarget) {
            val view = webView ?: return@LaunchedEffect
            val target = pendingMapTarget ?: return@LaunchedEffect
            if (!ready || !catalog.loaded || disposed.get()) return@LaunchedEffect
            val panelArg = target.panelId?.let { JsonInstant.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(it)) } ?: "null"
            val layerArg = JsonInstant.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(target.layerId))
            view.evaluateJavascript("window.rkBoard&&rkBoard.openMapTarget($panelArg,$layerArg)", null)
            latestOnMapTargetHandled()
        }
        LaunchedEffect(ready, catalog.loaded, pendingEditMap) {
            val view = webView ?: return@LaunchedEffect
            val target = pendingEditMap ?: return@LaunchedEffect
            if (!ready || !catalog.loaded || disposed.get()) return@LaunchedEffect
            val panelArg = JsonInstant.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(target.panelId))
            val pathArg = JsonInstant.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(target.nodePath))
            val layerArg = JsonInstant.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(target.layerId))
            view.evaluateJavascript("window.rkBoard&&rkBoard.startMapEdit($panelArg,$pathArg,$layerArg)", null)
            latestOnEditMapHandled()
        }
        LaunchedEffect(ready, mapSaveAck) {
            val view = webView ?: return@LaunchedEffect
            val ack = mapSaveAck ?: return@LaunchedEffect
            if (!ready || disposed.get()) return@LaunchedEffect
            val obj = JsonObject(
                buildMap {
                    put("requestId", JsonPrimitive(ack.requestId))
                    put("status", JsonPrimitive(ack.status))
                    put("message", JsonPrimitive(ack.message))
                    if (ack.createdIds.isNotEmpty()) {
                        put("createdIds", JsonObject(ack.createdIds.mapValues { JsonPrimitive(it.value) }))
                    }
                }
            )
            val encoded = JsonInstant.encodeToString(JsonObject.serializer(), obj)
            view.evaluateJavascript("window.rkBoard&&rkBoard.onMapSaveResult($encoded)", null)
            latestOnMapSaveAckHandled(ack)
        }
        LaunchedEffect(mapBackTrigger) {
            if (mapBackTrigger <= handledBackTrigger) return@LaunchedEffect
            handledBackTrigger = mapBackTrigger
            val view = webView
            if (view == null || !ready || disposed.get()) {
                latestOnMapBackResult(false)
                return@LaunchedEffect
            }
            view.evaluateJavascript("!!(window.rkBoard&&rkBoard.handleMapEditorBack())") { raw ->
                latestOnMapBackResult(raw == "true")
            }
        }
        LaunchedEffect(ready, paused) {
            if (ready && !disposed.get()) webView?.evaluateJavascript("window.rkBoard&&rkBoard.setPaused($paused)", null)
        }
        LaunchedEffect(ready, updating) {
            if (ready && !disposed.get()) webView?.evaluateJavascript("window.rkBoard&&rkBoard.setUpdating($updating)", null)
        }
        DisposableEffect(Unit) {
            onDispose {
                disposed.set(true)
                clearUserActivation()
                lastTouchOrKeyUptimeMs.set(0L)
                if (reportedEditing.getAndSet(false)) {
                    latestOnMessage(BoardMessage.MapEditorState(editing = false, dirty = false, panelId = ""))
                }
                webView?.apply {
                    stopLoading()
                    if (!previewMode) removeJavascriptInterface("RkBoardHost")
                    destroy()
                }
            }
        }
    }
}

private enum class BoardTouchHostMode { DOCK, PULL_DOWN_HANDOFF }

/**
 * Native touch arbiter wrapping a board [WebView].
 *
 * - [BoardTouchHostMode.DOCK]: sub-slop touches and horizontal drags pass to [childWebView]; any
 *   vertical drag exceeding `touchSlop` with `|dy| > |dx|` sends one `ACTION_CANCEL` and streams
 *   raw screen deltas + fling velocity to [DockGestureCallbacks].
 * - [BoardTouchHostMode.PULL_DOWN_HANDOFF]: used by the mini canvas (tray) and full board. On
 *   `ACTION_DOWN` at scroll top, queries `rkBoard.canPullDownAt(cssX, cssY)` bound to the exact
 *   gesture ID. Only a single-finger downward drag (`dy > 0`, `|dy| > |dx|`, before long-press
 *   timeout) whose gesture ID received `true` hands off to the sheet; all other gestures (upward
 *   scrolls, maps, canvases, inputs, iframes, `[data-rk-nodrag]`, pinches, long-press selection,
 *   active editing, or late verdicts) stay with [childWebView] for the entire gesture.
 */
@SuppressLint("ViewConstructor")
private class BoardTouchHost(
    context: Context,
    private val childWebView: WebView,
    private val mode: BoardTouchHostMode,
    private val callbacksProvider: () -> DockGestureCallbacks?,
    private val isEditing: () -> Boolean,
    private val isReady: () -> Boolean,
    private val onUserActivated: () -> Unit,
    private val onUserActivationCancelled: () -> Unit,
) : FrameLayout(context) {
    private enum class AxisLock { NONE, PASSTHROUGH, VERTICAL }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()
    private val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong()

    private var axisLock = AxisLock.NONE
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawY = 0f
    private var downEventTimeMs = 0L
    private var gestureSeq = 0L
    private var pullAllowedForSeq = -1L
    private var velocityTracker: VelocityTracker? = null

    init {
        addView(childWebView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun rawXOf(ev: MotionEvent, pointerIndex: Int): Float =
        ev.getX(pointerIndex) + (ev.rawX - ev.x)

    private fun rawYOf(ev: MotionEvent, pointerIndex: Int): Float =
        ev.getY(pointerIndex) + (ev.rawY - ev.y)

    private fun trackRawMotion(ev: MotionEvent) {
        val tracker = velocityTracker ?: return
        val copy = MotionEvent.obtain(ev)
        copy.offsetLocation(ev.rawX - ev.x, ev.rawY - ev.y)
        tracker.addMovement(copy)
        copy.recycle()
    }

    private fun recycleTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun finishVerticalDrag(cancelled: Boolean) {
        val vy = if (!cancelled && activePointerId != MotionEvent.INVALID_POINTER_ID) {
            velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocity)
            velocityTracker?.getYVelocity(activePointerId) ?: 0f
        } else {
            0f
        }
        recycleTracker()
        axisLock = AxisLock.NONE
        activePointerId = MotionEvent.INVALID_POINTER_ID
        gestureSeq++
        pullAllowedForSeq = -1L
        callbacksProvider()?.onVerticalDragEnd(vy, cancelled)
    }

    override fun performClick(): Boolean {
        onUserActivated()
        return super.performClick()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (axisLock == AxisLock.VERTICAL) finishVerticalDrag(cancelled = true)
                axisLock = AxisLock.NONE
                activePointerId = ev.getPointerId(0)
                downRawX = ev.rawX
                downRawY = ev.rawY
                lastRawY = ev.rawY
                downEventTimeMs = ev.eventTime
                val seq = ++gestureSeq
                pullAllowedForSeq = -1L
                recycleTracker()
                velocityTracker = VelocityTracker.obtain()
                trackRawMotion(ev)
                parent?.requestDisallowInterceptTouchEvent(true)
                onUserActivated()
                if (mode == BoardTouchHostMode.PULL_DOWN_HANDOFF &&
                    isReady() &&
                    !isEditing() &&
                    childWebView.scrollY <= 1 &&
                    callbacksProvider() != null
                ) {
                    val density = resources.displayMetrics.density.coerceAtLeast(1f)
                    val cssX = (ev.x / density).roundToInt()
                    val cssY = (ev.y / density).roundToInt()
                    childWebView.evaluateJavascript("!!(window.rkBoard&&rkBoard.canPullDownAt($cssX,$cssY))") { raw ->
                        if (seq == gestureSeq && axisLock == AxisLock.NONE && raw == "true" && !isEditing()) {
                            pullAllowedForSeq = seq
                        }
                    }
                }
                super.dispatchTouchEvent(ev)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (axisLock == AxisLock.VERTICAL) {
                    trackRawMotion(ev)
                    return true
                }
                if (mode == BoardTouchHostMode.PULL_DOWN_HANDOFF) {
                    if (axisLock == AxisLock.NONE) {
                        axisLock = AxisLock.PASSTHROUGH
                        pullAllowedForSeq = -1L
                        recycleTracker()
                    }
                    onUserActivated()
                }
                super.dispatchTouchEvent(ev)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (axisLock == AxisLock.PASSTHROUGH) {
                    super.dispatchTouchEvent(ev)
                    return true
                }
                val ptrIndex = ev.findPointerIndex(activePointerId)
                if (ptrIndex < 0) {
                    if (axisLock == AxisLock.NONE) {
                        axisLock = AxisLock.PASSTHROUGH
                        pullAllowedForSeq = -1L
                        recycleTracker()
                        super.dispatchTouchEvent(ev)
                    }
                    return true
                }
                val curRawX = rawXOf(ev, ptrIndex)
                val curRawY = rawYOf(ev, ptrIndex)
                trackRawMotion(ev)

                when (axisLock) {
                    AxisLock.NONE -> {
                        if (mode == BoardTouchHostMode.PULL_DOWN_HANDOFF &&
                            (ev.eventTime - downEventTimeMs) >= longPressTimeoutMs
                        ) {
                            axisLock = AxisLock.PASSTHROUGH
                            pullAllowedForSeq = -1L
                            recycleTracker()
                            super.dispatchTouchEvent(ev)
                            return true
                        }
                        val dx = curRawX - downRawX
                        val dy = curRawY - downRawY
                        if (hypot(dx, dy) <= touchSlop) {
                            lastRawY = curRawY
                            super.dispatchTouchEvent(ev)
                            return true
                        }
                        val claimVertical = when (mode) {
                            BoardTouchHostMode.DOCK -> abs(dy) > abs(dx) && callbacksProvider() != null
                            BoardTouchHostMode.PULL_DOWN_HANDOFF ->
                                abs(dy) > abs(dx) &&
                                    dy > 0f &&
                                    pullAllowedForSeq == gestureSeq &&
                                    childWebView.scrollY <= 1 &&
                                    !isEditing() &&
                                    callbacksProvider() != null
                        }
                        if (claimVertical) {
                            axisLock = AxisLock.VERTICAL
                            onUserActivationCancelled()
                            val cancel = MotionEvent.obtain(
                                ev.downTime,
                                ev.eventTime,
                                MotionEvent.ACTION_CANCEL,
                                ev.x,
                                ev.y,
                                0,
                            )
                            super.dispatchTouchEvent(cancel)
                            cancel.recycle()
                            callbacksProvider()?.onVerticalDragStart(downRawY)
                            callbacksProvider()?.onVerticalDragDelta(curRawY - downRawY)
                            lastRawY = curRawY
                            return true
                        } else {
                            axisLock = AxisLock.PASSTHROUGH
                            pullAllowedForSeq = -1L
                            recycleTracker()
                            if (mode == BoardTouchHostMode.DOCK) onUserActivationCancelled()
                            super.dispatchTouchEvent(ev)
                            return true
                        }
                    }

                    AxisLock.VERTICAL -> {
                        val deltaY = curRawY - lastRawY
                        lastRawY = curRawY
                        callbacksProvider()?.onVerticalDragDelta(deltaY)
                        return true
                    }

                    AxisLock.PASSTHROUGH -> {
                        super.dispatchTouchEvent(ev)
                        return true
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (axisLock == AxisLock.VERTICAL) {
                    val liftedIndex = ev.actionIndex
                    if (ev.getPointerId(liftedIndex) == activePointerId) {
                        val nextIndex = if (liftedIndex == 0) 1 else 0
                        if (nextIndex < ev.pointerCount) {
                            activePointerId = ev.getPointerId(nextIndex)
                            lastRawY = rawYOf(ev, nextIndex)
                        }
                    }
                    trackRawMotion(ev)
                    return true
                }
                if (mode == BoardTouchHostMode.PULL_DOWN_HANDOFF) onUserActivated()
                super.dispatchTouchEvent(ev)
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (axisLock == AxisLock.VERTICAL) {
                    trackRawMotion(ev)
                    finishVerticalDrag(cancelled = false)
                    return true
                }
                if (mode == BoardTouchHostMode.PULL_DOWN_HANDOFF || axisLock == AxisLock.NONE) onUserActivated()
                recycleTracker()
                axisLock = AxisLock.NONE
                activePointerId = MotionEvent.INVALID_POINTER_ID
                gestureSeq++
                pullAllowedForSeq = -1L
                super.dispatchTouchEvent(ev)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (axisLock == AxisLock.VERTICAL) {
                    finishVerticalDrag(cancelled = true)
                    return true
                }
                onUserActivationCancelled()
                recycleTracker()
                axisLock = AxisLock.NONE
                activePointerId = MotionEvent.INVALID_POINTER_ID
                gestureSeq++
                pullAllowedForSeq = -1L
                super.dispatchTouchEvent(ev)
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        if (axisLock == AxisLock.VERTICAL) finishVerticalDrag(cancelled = true)
        else recycleTracker()
        gestureSeq++
        pullAllowedForSeq = -1L
        super.onDetachedFromWindow()
    }
}

private class BoardWebViewClient(
    private val context: Context,
    private val previewMode: Boolean = false,
    private val previewAssetBytes: (name: String) -> ByteArray? = { null },
    private val assetFile: (boardId: String, name: String) -> File?,
    private val onReady: () -> Unit,
    private val onCrashed: () -> Unit,
) : WebViewClient() {
    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
        val uri = request.url
        if (uri.host.equals("rikkihub.local", ignoreCase = true) && uri.path.orEmpty().startsWith("/assets/board/")) {
            WebViewLocalAssets.intercept(context, uri)?.let { return it }
        }
        val segments = uri.pathSegments
        if (uri.host.equals("rikkihub.local", ignoreCase = true) && segments.size == 3 && segments[0] == "board-asset") {
            if (previewMode) {
                if (segments[1] == PREVIEW_BOARD_ID) {
                    previewAssetBytes(segments[2])?.let { bytes ->
                        val ext = segments[2].substringAfterLast('.', "").lowercase()
                        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                        return WebResourceResponse(mime, null, ByteArrayInputStream(bytes))
                    }
                }
                return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
            assetFile(segments[1], segments[2])?.let { file ->
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
                return WebResourceResponse(mime, null, file.inputStream())
            }
        }
        return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        request.url != BOARD_URL.toUri()

    override fun onPageFinished(view: WebView, url: String) {
        if (url == BOARD_URL) onReady()
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        onCrashed()
        return true
    }
}

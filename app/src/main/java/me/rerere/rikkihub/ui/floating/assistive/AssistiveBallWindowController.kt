package me.rerere.rikkihub.ui.floating.assistive

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.ai.supportsScreenshotVision
import me.rerere.rikkihub.data.ai.tools.decisionId
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.data.cli.CliToolsUnavailableException
import me.rerere.rikkihub.service.ChatRequestRecovery
import me.rerere.rikkihub.ui.pages.chat.CliQueueStatus
import me.rerere.rikkihub.ui.pages.chat.recoverableCause
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.components.ai.cliRuntime
import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.ui.components.ai.issue
import me.rerere.rikkihub.ui.components.ai.selectionLabel
import me.rerere.rikkihub.ui.components.ai.CliEfforts
import me.rerere.rikkihub.data.ai.supportsTextTranslation
import me.rerere.rikkihub.ui.pages.notes.NoteListState
import me.rerere.rikkihub.data.ai.translationModel
import android.app.Activity
import android.app.AppOpsManager
import android.app.Application
import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.Display
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.OnBackPressedCallback
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.unit.sp
import me.rerere.ai.ui.metadataAs
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.petterp.floatingx.app.AppAttachTarget
import com.petterp.floatingx.app.appHost
import com.petterp.floatingx.compose.compose
import com.petterp.floatingx.core.FloatingX
import com.petterp.floatingx.core.FxControl
import com.petterp.floatingx.core.feature.FxFeature
import com.petterp.floatingx.core.feature.FxFeatureScope
import com.petterp.floatingx.core.gesture.FxDrag
import com.petterp.floatingx.core.gesture.FxGesture
import com.petterp.floatingx.core.layout.FxAdsorb
import com.petterp.floatingx.core.layout.FxGravity
import com.petterp.floatingx.system.container.FxWindowContainer
import com.petterp.floatingx.system.permission.FxPermissionStrategy
import com.petterp.floatingx.system.systemHost
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.datastore.ScreenshotOcrMode
import me.rerere.rikkihub.data.ocr.OfflineOcrNotInstalledException
import me.rerere.rikkihub.data.ocr.PaddleOcrRuntime
import me.rerere.rikkihub.service.autotranslate.AutoScreenTranslateController
import me.rerere.rikkihub.service.autotranslate.AutoTranslateGuidanceChoice
import me.rerere.rikkihub.service.autotranslate.AutoTranslateHostBridge
import me.rerere.rikkihub.service.autotranslate.AutoTranslatePrivacyChoice
import me.rerere.rikkihub.service.autotranslate.AutoWatchPhase
import me.rerere.rikkihub.service.autotranslate.HostDisplayInfo
import me.rerere.rikkihub.service.autotranslate.RegionRect
import me.rerere.rikkihub.service.capture.MediaProjectionHub
import me.rerere.rikkihub.service.capture.ProjectionMode
import me.rerere.rikkihub.service.capture.ScreenCaptureManager
import me.rerere.rikkihub.service.capture.ScreenCaptureResult
import me.rerere.rikkihub.ui.floating.ScreenshotGuidance
import me.rerere.rikkihub.ui.floating.autotranslate.AutoTranslateFullTextPanel
import me.rerere.rikkihub.ui.floating.autotranslate.AutoTranslateGuidanceDialog
import me.rerere.rikkihub.ui.floating.autotranslate.AutoTranslateGuidanceKind
import me.rerere.rikkihub.ui.floating.autotranslate.AutoTranslateMiniControlBar
import me.rerere.rikkihub.ui.floating.autotranslate.AutoTranslateRegionSelector
import kotlin.coroutines.resume
import me.rerere.rikkihub.data.assistive.AssistiveAutoHidePage
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.assistive.AssistiveMenuEntry
import me.rerere.rikkihub.data.assistive.AssistiveProfile
import me.rerere.rikkihub.data.assistive.assistiveChatModel
import me.rerere.rikkihub.ui.floating.FloatingPanelPickers
import me.rerere.rikkihub.ui.floating.FloatingInputGate
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.withAssistantModel
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.ui.components.ai.TranslationLanguages
import me.rerere.rikkihub.ui.components.ai.selectableFor
import me.rerere.rikkihub.ui.components.ai.translationLanguageName
import me.rerere.ai.provider.ModelType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.data.repository.NoteRepository
import me.rerere.rikkihub.data.repository.NoteTitle
import me.rerere.rikkihub.ui.pages.notes.NoteEditorState
import me.rerere.rikkihub.ui.pages.notes.NotePanel
import me.rerere.rikkihub.ui.pages.notes.NotePaste
import me.rerere.rikkihub.service.AssistiveBindingException
import me.rerere.rikkihub.service.WorkspaceTarget
import me.rerere.rikkihub.service.workspaceTarget
import me.rerere.rikkihub.ui.hooks.WorkspaceSelection
import me.rerere.rikkihub.service.AssistiveChatActivity
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.CompressStatus
import me.rerere.rikkihub.service.CompressOrigin
import me.rerere.rikkihub.service.CompressErrorCodes
import me.rerere.rikkihub.service.CompressRejectedException
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.floating.ChatFloatingPanel
import me.rerere.rikkihub.ui.floating.ChatFloatingStrip
import me.rerere.rikkihub.ui.floating.ChatFullTextPanel
import me.rerere.rikkihub.ui.floating.FloatingChatUiState
import me.rerere.rikkihub.ui.floating.FloatingTranslateSession
import me.rerere.rikkihub.ui.floating.LauncherIcon
import me.rerere.rikkihub.ui.floating.TranslateFloatingPanel
import me.rerere.rikkihub.ui.floating.TranslateOrigin
import me.rerere.rikkihub.ui.floating.buildFloatingChatUiState
import me.rerere.rikkihub.ui.floating.resolveSendBlockedReason
import me.rerere.rikkihub.ui.floating.turnError
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.rikkihub.ui.theme.amoledOutline
import java.util.Locale
import kotlin.uuid.Uuid

internal const val ASSISTIVE_BALL_TAG = "assistive_ball"
internal const val ASSISTIVE_STRIP_TAG = "assistive_strip"
internal const val ASSISTIVE_OVERLAY_TAG = "assistive_overlay"
internal const val AUTO_TRANSLATE_BAR_TAG = "auto_translate_bar"

internal class AssistiveBallWindowController(
    private val app: Application,
    private val scope: AppScope,
    private val settingsStore: SettingsStore,
    private val privilegeLocal: PrivilegeLocalStore,
    private val lazyChatService: Lazy<ChatService>,
    internal val tracker: AssistiveChatTargetTracker,
    private val actions: AssistiveActionExecutor,
    private val lazyNotes: Lazy<NoteRepository>,
    private val lazyTranslationRunner: Lazy<TranslationRunner>,
    private val lazyOcrRuntime: Lazy<PaddleOcrRuntime>,
    private val lazyScreenCapture: Lazy<ScreenCaptureManager>,
    private val lazyAutoTranslate: Lazy<AutoScreenTranslateController>,
) : Application.ActivityLifecycleCallbacks {
    private enum class Host { SYSTEM, APP }
    private enum class Edge { LEFT, RIGHT }
    private enum class ScreenshotPrivacyDecision { ACCEPT, SWITCH_OFFLINE, CANCEL }
    private sealed interface ModelPickerTarget {
        data class Chat(val conversationId: Uuid, val assistantId: Uuid?) : ModelPickerTarget
        data class Translate(val returnTo: Overlay.Translate, val vision: Boolean = false) : ModelPickerTarget
    }

    private sealed interface Overlay {
        class Menu(val profile: AssistiveProfile, val inApp: Boolean, val folder: AssistiveMenuEntry.Folder? = null) : Overlay
        data class Chat(val fullText: Boolean = false) : Overlay
        data class Translate(val source: String, val origin: TranslateOrigin, val session: FloatingTranslateSession) : Overlay
        data class TranslateLanguages(val returnTo: Overlay.Translate, val current: Locale) : Overlay {
            var committing by mutableStateOf(false)
        }
        /** [fromPanel]：从聊天面板打开时是面板的会话，选完或取消都回到面板 */
        data class Assistants(val fromPanel: Uuid? = null) : Overlay {
            var committing by mutableStateOf(false)
        }
        /** 面板上的模型列表；会话状态在列表打开时不再推送，所以打开时就记下目标、当前模型 id 与名 */
        data class Models(val target: ModelPickerTarget, val current: String, val currentModelId: Uuid? = null) : Overlay {
            var committing by mutableStateOf(false)
        }
        data class Notes(
            val conversationId: Uuid?,
            val editor: NoteEditorState? = null,
            val list: NoteListState = NoteListState(),
        ) : Overlay
        data class InstructionPrompt(val input: Boolean, val response: CompletableDeferred<String?> = CompletableDeferred()) : Overlay
        data class ScreenshotPrivacyConsent(
            val requestId: Long,
            val decision: CompletableDeferred<ScreenshotPrivacyDecision> = CompletableDeferred(),
        ) : Overlay
        class ScreenshotCapturePending(
            val requestId: Long,
            val session: FloatingTranslateSession,
        ) : Overlay
        data class AutoTranslateSelectRegion(val initialRegion: RegionRect?) : Overlay
        data object AutoTranslateFullText : Overlay
        data class AutoTranslateGuidance(
            val kind: AutoTranslateGuidanceKind,
            val decision: CompletableDeferred<AutoTranslateGuidanceChoice> = CompletableDeferred(),
        ) : Overlay
        /** 悬浮窗内置 Codemode 完整脚本审查浮层（无需跳转主 App，返回键回悬浮聊，usesKeyboard = false） */
        data class CodemodeReview(
            val conversationId: Uuid,
            val messageId: Uuid,
            val partIndex: Int,
            val scriptSha256: String?,
            val fromFullText: Boolean,
        ) : Overlay
    }

    private class ActiveScreenshotRequest(
        val requestId: Long,
        val session: FloatingTranslateSession,
    ) {
        var job: Job? = null
    }

    private class ClipboardFocusRequest(val ownerOverlay: Overlay, val hostGeneration: Int)

    private data class NoteChatTarget(val activity: RouteActivity, val conversationId: Uuid)

    private class DoubleTapSession(
        val menu: Overlay.Menu,
        val hostGeneration: Int,
        val frozenSelectionToken: Long?,
        val tracker: BallDoubleTapTracker,
    ) {
        var coordinates: LayoutCoordinates? = null
    }

    private fun Overlay?.translateSession(): FloatingTranslateSession? = when (this) {
        is Overlay.Translate -> session
        is Overlay.TranslateLanguages -> returnTo.session
        is Overlay.Models -> (target as? ModelPickerTarget.Translate)?.returnTo?.session
        is Overlay.ScreenshotCapturePending -> session
        else -> null
    }

    private fun Overlay?.isFloatingPanel() = this is Overlay.Chat || this is Overlay.Translate

    private fun Overlay?.usesKeyboard() =
        this is Overlay.Chat || this is Overlay.Translate || this is Overlay.Notes || this is Overlay.InstructionPrompt && input

    private fun Overlay?.handlesSystemBack() =
        this is Overlay.TranslateLanguages ||
            this is Overlay.Models ||
            this is Overlay.Assistants ||
            this is Overlay.ScreenshotPrivacyConsent ||
            this is Overlay.AutoTranslateSelectRegion ||
            this is Overlay.AutoTranslateFullText ||
            this is Overlay.AutoTranslateGuidance ||
            this is Overlay.CodemodeReview

    /** 聊天 / 翻译面板锁定或不盖遮罩时，窗口只占面板大小，面板外的点击交给底下的 App。 */
    private fun Overlay?.passesOutsideTouches() = isFloatingPanel() && (config.panelLocked || !config.panelOutsideScrim)

    /** 悬浮面板高度（dp）：半屏取常驻区域高度的一半（至少 220dp），全文取 90%，都不超过 [availableDp]。 */
    private fun floatingPanelHeightDp(fullText: Boolean, availableDp: Float): Float {
        val restingHeightDp = ((restingBounds ?: safeBounds).height / density).takeIf { it > 0f } ?: availableDp
        return if (fullText) (restingHeightDp * 0.9f).coerceAtMost(availableDp)
        else (restingHeightDp * 0.5f).coerceAtLeast(minOf(220f, availableDp)).coerceAtMost(availableDp)
    }

    /**
     * 可见悬浮面板的矩形（宿主坐标，px）：按没弹键盘时的安全区算，宽度和面板本身一样封顶（含两侧 8dp 留白），
     * 贴安全区顶部。面板外放行点击时窗口（App 内是直属内容）就是这么大。
     */
    private fun floatingPanelRect(fullText: Boolean): BallBounds {
        val area = restingBounds ?: safeBounds
        val width = minOf(area.width, ((if (fullText) 600f else 560f) + 16f) * density)
        val left = area.left + (area.width - width) / 2
        return BallBounds(left, area.top, left + width, area.top + floatingPanelHeightDp(fullText, area.height / density) * density)
    }

    /** 输入焦点：面板外放行点击时窗口默认不可聚焦，点输入框才申请，拿到窗口焦点后才让输入框取焦点。 */
    private enum class PanelEditing { IDLE, REQUESTED, ACTIVE }

    private var panelEditing by mutableStateOf(PanelEditing.IDLE)
    private var editingRequestJob: Job? = null
    private var editingRequestToken = 0L
    private var clipboardFocusRequest: ClipboardFocusRequest? = null
    private val outsideTaps = OutsideDoubleTap(ViewConfiguration.getDoubleTapTimeout().toLong())
    private var fittedOverlay: FxControl? = null
    private var fittedRect: BallBounds? = null
    private var fittedGeometryEpoch = -1
    private var fittedContentW = 0
    private var fittedContentH = 0

    private fun Overlay?.windowFocusable(): Boolean {
        val current = this ?: return false
        if (clipboardFocusRequest?.let { it.ownerOverlay === current && it.hostGeneration == hostGeneration } == true) {
            return true
        }
        return when {
            current.handlesSystemBack() -> true
            current.usesKeyboard() -> !current.passesOutsideTouches() || panelEditing != PanelEditing.IDLE
            else -> false
        }
    }

    /** 面板外放行点击时把覆盖窗口缩成面板矩形并监听外部按下，其余浮层盖满宿主。 */
    private fun fitOverlay(control: FxControl, showing: Overlay?) {
        val rect = when {
            !showing.passesOutsideTouches() -> null
            showing is Overlay.Chat -> floatingPanelRect(fullText = showing.fullText)
            showing is Overlay.Translate -> floatingPanelRect(fullText = false)
            else -> null
        }
        val x = rect?.left?.roundToInt() ?: 0
        val y = rect?.top?.roundToInt() ?: 0
        val window = control.systemContainer()
        if (fittedOverlay !== control) {
            outsideTaps.reset()
            window?.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) onOutsideDown(event.eventTime)
                false
            }
        }
        if (window != null) {
            val params = window.windowParams
            val watch = WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            val wantW = rect?.width?.roundToInt() ?: WindowManager.LayoutParams.MATCH_PARENT
            val wantH = rect?.height?.roundToInt() ?: WindowManager.LayoutParams.MATCH_PARENT
            val wantWatch = rect != null
            if (params.width != wantW || params.height != wantH || (params.flags and watch != 0) != wantWatch) {
                params.width = wantW
                params.height = wantH
                params.flags = if (wantWatch) params.flags or watch else params.flags and watch.inv()
                if (window.isAttachedToWm) app.getSystemService(WindowManager::class.java).updateViewLayout(window, params)
            }
        }
        // FloatingX 按内容当前的尺寸夹住位置，尺寸改变后要按新尺寸再定位一次。
        val content = control.contentView
        val contentW = content?.width ?: 0
        val contentH = content?.height ?: 0
        if (fittedOverlay === control && fittedRect == rect && fittedGeometryEpoch == geometryEpoch &&
            fittedContentW == contentW && fittedContentH == contentH
        ) {
            val posMatches = if (window != null) {
                // windowParams.x/y 是相对于锚点的偏移，position 才是屏幕坐标。
                val position = control.position
                position.x.roundToInt() == x && position.y.roundToInt() == y
            } else {
                content?.let { it.x.roundToInt() == x && it.y.roundToInt() == y } ?: true
            }
            if (posMatches) return
        }
        fittedOverlay = control
        fittedRect = rect
        fittedGeometryEpoch = geometryEpoch
        fittedContentW = contentW
        fittedContentH = contentH
        control.moveTo(x.toFloat(), y.toFloat(), animate = false)
    }

    /** 面板外的一次按下（系统悬浮窗的 ACTION_OUTSIDE，或 App 内宿主时 Activity 里落在面板外的按下）。 */
    private fun onOutsideDown(time: Long) {
        if (!overlay.passesOutsideTouches()) return
        stopEditing()
        if (!config.panelLocked && outsideTaps.down(time)) closeOverlay()
    }

    /** App 内宿主时由 [RouteActivity] 转来的触摸，只观察，不拦截。 */
    fun onActivityTouch(event: MotionEvent) {
        if (host != Host.APP || event.actionMasked != MotionEvent.ACTION_DOWN) return
        val rect = fittedRect ?: return
        val x = event.rawX - windowOrigin.x
        val y = event.rawY - windowOrigin.y
        if (x < rect.left || x > rect.right || y < rect.top || y > rect.bottom) onOutsideDown(event.eventTime)
    }

    private fun cancelEditingRequest() {
        editingRequestToken++
        editingRequestJob?.cancel()
        editingRequestJob = null
    }

    private fun requestEditing() {
        if (panelEditing != PanelEditing.IDLE) return
        val window = overlayWindow?.systemContainer()
        if (window == null) {
            panelEditing = PanelEditing.ACTIVE
            return
        }
        val expectedOverlay = overlay ?: return
        val expectedHostGen = hostGeneration
        val token = ++editingRequestToken
        panelEditing = PanelEditing.REQUESTED
        window.setWindowFocusable(true)
        editingRequestJob?.cancel()
        editingRequestJob = scope.launch {
            val focused = withTimeoutOrNull(1_200) {
                while (editingRequestToken == token && overlay === expectedOverlay &&
                    hostGeneration == expectedHostGen && window.isAttachedToWm && !window.hasWindowFocus()
                ) delay(16)
                window.hasWindowFocus()
            }
            if (editingRequestToken != token || panelEditing != PanelEditing.REQUESTED ||
                overlay !== expectedOverlay || hostGeneration != expectedHostGen ||
                overlayWindow?.systemContainer() !== window
            ) return@launch
            if (focused == true) panelEditing = PanelEditing.ACTIVE else {
                stopEditing()
                Toast.makeText(app, R.string.floating_chat_input_focus_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun stopEditing() {
        cancelEditingRequest()
        if (panelEditing == PanelEditing.IDLE) return
        hideOverlayKeyboard()
        panelEditing = PanelEditing.IDLE
        render()
    }

    private var noteChatTarget by mutableStateOf<NoteChatTarget?>(null)

    private fun updateNoteChatTarget() {
        val activity = resumedActivity
        val screen = activity?.assistiveScreen as? Screen.Chat
        val target = if (activity != null && screen != null) NoteChatTarget(activity, Uuid.parse(screen.id)) else null
        noteChatTarget = target
        val showing = overlay as? Overlay.Notes ?: return
        // 短暂失去前台只隐藏贴入操作，切换到另一会话才清空原来的选择。
        if (target != null && showing.conversationId != target.conversationId) {
            overlay = showing.copy(
                conversationId = target.conversationId,
                list = if (showing.conversationId == null) showing.list else NoteListState(),
            )
        }
    }

    private val positions = app.getSharedPreferences("assistive_ball_pos", Application.MODE_PRIVATE)
    private var edge = if (positions.getString("edge", "right") == "left") Edge.LEFT else Edge.RIGHT
    private var restingY = positions.getFloat("yFraction", 0.62f).coerceIn(0f, 1f)
    private var host: Host? = null
    private var appHostActivity: RouteActivity? = null
    private var ball: FxControl? = null
    private var strip: FxControl? = null
    private var overlayWindow: FxControl? = null
    private var autoTranslateBar: FxControl? = null
    private var draggedAutoBarPos: BallPoint? = null
    private var autoBarAnchoredRegion: RegionRect? = null
    private var autoCaptureHiding = false
    private var rejectedSystemHost = false
    private var backgroundMountAuthorized = false
    private var hasShownInActivity = false
    private var activeCaptureOwner: Any? = null
    private val captureInProgress: Boolean get() = activeCaptureOwner != null
    private var nextScreenshotRequestId: Long = 0L
    private var activeScreenshotRequest: ActiveScreenshotRequest? = null
    private val started = linkedSetOf<RouteActivity>()
    private val resumed = linkedSetOf<RouteActivity>()
    val resumedActivity: RouteActivity? get() = resumed.lastOrNull()
    private val visibleActivity: RouteActivity? get() = resumedActivity ?: started.lastOrNull()
    private val foreground get() = visibleActivity != null

    private var doubleTapSession: DoubleTapSession? = null
    private var overlayState by mutableStateOf<Overlay?>(null)
    private var overlay: Overlay?
        get() = overlayState
        set(value) {
            val previous = overlayState
            if (previous !== value) {
                clearDoubleTapSession()
                newPanelChatJob?.cancel()
                newPanelChatJob = null
                val prevSession = previous.translateSession()
                val nextSession = value.translateSession()
                if (prevSession != null && prevSession !== nextSession) prevSession.cancel()
                if (clipboardFocusRequest?.ownerOverlay === previous) clipboardFocusRequest = null
                val activeReq = activeScreenshotRequest
                if (activeReq != null) {
                    val keepsRequest = value.translateSession() === activeReq.session ||
                        (value is Overlay.ScreenshotPrivacyConsent && value.requestId == activeReq.requestId)
                    if (!keepsRequest) {
                        activeScreenshotRequest = null
                        activeReq.job?.cancel()
                    }
                }
            }
            overlayState = value
            if (previous is Overlay.InstructionPrompt && previous !== value) previous.response.complete(null)
            if (previous is Overlay.ScreenshotPrivacyConsent && previous !== value) {
                previous.decision.complete(ScreenshotPrivacyDecision.CANCEL)
            }
            if (previous is Overlay.AutoTranslateGuidance && previous !== value) {
                previous.decision.complete(AutoTranslateGuidanceChoice.CANCEL)
            }
            if (previous is Overlay.AutoTranslateSelectRegion && previous !== value) {
                autoTranslateIfInitialized()?.let { controller ->
                    if (controller.uiState.value.phase == AutoWatchPhase.SELECTING) {
                        controller.cancelRegionSelection()
                    }
                }
            }
            if (previous is Overlay.AutoTranslateFullText && previous !== value) {
                autoTranslateIfInitialized()?.exitFullTextReader()
            }
            if (previous != value) {
                outsideTaps.reset()
                cancelEditingRequest()
                panelEditing = PanelEditing.IDLE
            }
        }
    private val clipboardFocus = Mutex()
    private var hostGeneration = 0
    private var ballCenter by mutableStateOf(BallPoint.Zero)
    private var safeBounds by mutableStateOf(BallBounds(0f, 0f, 0f, 0f))
    private var windowOrigin by mutableStateOf(BallPoint.Zero)
    private var restingBounds by mutableStateOf<BallBounds?>(null)
    private var systemBoundsDirty = false
    private var geometryEpoch = 0
    private var lastBallPlacement: BallPoint? = null
    private var lastStripPlacement: BallPoint? = null
    private var config by mutableStateOf(AssistiveBallConfig())
    private var hideHalf = false
    private var fingerDown = false
    private var dragging = false
    private class GestureContext(
        val generation: Int,
        val inApp: Boolean,
        val profile: AssistiveProfile,
        val frozenSelectionToken: Long?,
        val downTimeMs: Long,
    ) {
        var multiTouch = false
    }
    private var gestureContext: GestureContext? = null
    private var pointerId: Int? = null
    private var gestureStart = BallPoint.Zero
    private var draggedTo: BallPoint? = null
    private var gestureTimer: Job? = null
    private var tuckTimer: Job? = null
    private var recognizer: BallGestureRecognizer? = null
    private var backCallback: OnBackPressedCallback? = null
    private var backOwner: RouteActivity? = null
    private var newPanelChatJob: Job? = null
    private var scrollRequest by mutableStateOf(0)
    private class FloatingDraft(val text: String) {
        var submitting = false
    }

    private val drafts = mutableStateMapOf<Uuid, FloatingDraft>()
    private val displayChatContent = MutableStateFlow(false)
    private val needChatMessages = MutableStateFlow(false)
    private val enabled = MutableStateFlow(false)

    /** The switch as the ball has applied it (settings and the user's stop, combined). */
    val enabledState: StateFlow<Boolean> = enabled.asStateFlow()
    private val generation = MutableStateFlow(AssistiveChatActivity())
    val chatActivity get() = generation.value
    // 面板上打开的助手 / 模型列表也算面板开着，目标会话不被别的会话的生成状态换掉
    val isChatPanelOpen get() = overlay.let {
        it is Overlay.Chat ||
            it is Overlay.CodemodeReview ||
            (it is Overlay.Models && it.target is ModelPickerTarget.Chat) ||
            (it is Overlay.Assistants && it.fromPanel != null)
    }
    val targetChat get() = tracker.target.value

    private val error = tracker.target.flatMapLatest { id ->
        if (id == null) flowOf(null) else combine(lazyChatService.value.errors, lazyChatService.value.assistiveReplyStartedAt(id)) { errors, since ->
            turnError(errors, id, since)
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val chatUi = combine(tracker.target, displayChatContent) { id, visible -> id.takeIf { visible } }
        .distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else chatState(id) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    @Volatile
    private var autoTranslateHostAttached = false

    private fun autoTranslateIfInitialized(): AutoScreenTranslateController? =
        if (lazyAutoTranslate.isInitialized()) lazyAutoTranslate.value else null

    private fun ensureAutoTranslate(): AutoScreenTranslateController {
        val controller = lazyAutoTranslate.value
        if (!autoTranslateHostAttached) {
            autoTranslateHostAttached = true
            controller.attachHost(createAutoTranslateHostBridge())
            scope.launch {
                controller.uiState.collect {
                    scheduleRender()
                }
            }
        }
        return controller
    }

    init {
        app.registerActivityLifecycleCallbacks(this)
        app.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) = onGeometryChanged()
            override fun onLowMemory() = Unit
        })
        app.getSystemService(DisplayManager::class.java).registerDisplayListener(object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY && config.enabled && host == Host.SYSTEM) onGeometryChanged()
            }
        }, Handler(Looper.getMainLooper()))
        val ops = app.getSystemService(AppOpsManager::class.java)
        runCatching {
            ops?.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, app.packageName) { _, name ->
                if (name == app.packageName) {
                    rejectedSystemHost = false
                    if (!Settings.canDrawOverlays(app)) {
                        autoTranslateIfInitialized()?.stopAsync()
                    }
                    scheduleRender()
                }
            }
        }
        scope.launch {
            combine(settingsStore.settingsFlow.map { it.assistiveBall }, privilegeLocal.state) { config, local ->
                if (local.userStoppedAssistiveBall) config.copy(enabled = false) else config
            }.distinctUntilChanged().collect { next ->
                val changed = next != config
                val panelModeChanged = next.panelLocked != config.panelLocked || next.panelOutsideScrim != config.panelOutsideScrim
                config = next
                if (panelModeChanged) {
                    outsideTaps.reset()
                    if (!overlay.passesOutsideTouches()) {
                        cancelEditingRequest()
                        panelEditing = PanelEditing.IDLE
                    }
                }
                if (changed) wakeBall()
                if (!next.enabled) {
                    backgroundMountAuthorized = false
                    tracker.clear()
                    AssistiveSelectionStore.shared.clear()
                    // A request may still be waiting for the auto-watch handoff, before its overlay exists.
                    activeScreenshotRequest?.job?.cancel()
                    activeScreenshotRequest = null
                }
                render()
                if (!next.enabled) {
                    autoTranslateIfInitialized()?.stop()
                    MediaProjectionHub.activeSessionState()?.let { (requestId, _) ->
                        MediaProjectionHub.stopSessionAndAwaitClosed(requestId, ProjectionMode.SINGLE_SHOT)
                    }
                }
                enabled.value = next.enabled
            }
        }
        scope.launch {
            enabled.flatMapLatest { active ->
                if (active) lazyChatService.value.assistiveActivity else flowOf(AssistiveChatActivity())
            }.collect { activity ->
                generation.value = activity
                if (config.enabled) tracker.update(activity, foreground, isChatPanelOpen)
                else tracker.clear()
                if (activity.awaitingApproval.isNotEmpty()) wakeBall()
                render()
            }
        }
        scope.launch { tracker.target.collect { render() } }
        scope.launch {
            error.collect {
                wakeBall()
                render()
            }
        }
    }

    fun showForKeepAlive(config: AssistiveBallConfig) {
        if (privilegeLocal.state.value.userStoppedAssistiveBall) return
        this.config = config
        enabled.value = config.enabled
        backgroundMountAuthorized = true
        rejectedSystemHost = false
        wakeBall()
        render()
    }

    fun hasVisibleSystemOverlay(): Boolean =
        host == Host.SYSTEM && sequenceOf(ball, strip, overlayWindow, autoTranslateBar).filterNotNull().any { control ->
            val view = control.contentView
            control.isShowing && control.systemContainer()?.isAttachedToWm == true &&
                view?.isAttachedToWindow == true && view.isShown && view.windowVisibility == View.VISIBLE
        }

    fun activityLayoutChanged(activity: RouteActivity) {
        if (activity != visibleActivity) return
        updateNoteChatTarget()
        val chat = activity.assistiveScreen as? Screen.Chat
        tracker.showChat(chat?.id?.let(Uuid::parse))
        if (config.enabled) tracker.update(chatActivity, foreground, isChatPanelOpen)
        scheduleRender()
    }

    private var renderJob: Job? = null
    private fun scheduleRender() {
        if (renderJob?.isActive != true) renderJob = scope.launch { render() }
    }

    private fun onGeometryChanged() {
        systemBoundsDirty = true
        onHostBoundsChanged()
    }

    private fun onHostBoundsChanged() {
        geometryEpoch++
        lastBallPlacement = null
        lastStripPlacement = null
        scheduleRender()
    }

    override fun onActivityStarted(activity: Activity) {
        if (activity !is RouteActivity) return
        started += activity
        hasShownInActivity = true
        activityLayoutChanged(activity)
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity !is RouteActivity) return
        resumed.remove(activity)
        resumed += activity
        rejectedSystemHost = false
        activityLayoutChanged(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        if (activity is RouteActivity) {
            resumed -= activity
            updateNoteChatTarget()
        }
    }

    override fun onActivityStopped(activity: Activity) {
        if (activity !is RouteActivity) return
        started -= activity
        resumed -= activity
        val next = visibleActivity
        if (next != null) activityLayoutChanged(next)
        else {
            tracker.showChat(null)
            if (config.enabled) tracker.update(chatActivity, foreground, isChatPanelOpen)
            scheduleRender()
        }
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (activity is RouteActivity) {
            started -= activity
            resumed -= activity
            updateNoteChatTarget()
            scheduleRender()
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    private fun autoHidePage(): AssistiveAutoHidePage? = when (visibleActivity?.assistiveScreen) {
        is Screen.WorkspaceFileEditor, is Screen.FileManagerEditor, is Screen.MemoryFile -> AssistiveAutoHidePage.EDITOR
        is Screen.WorkspaceDeviceDirectory -> AssistiveAutoHidePage.EDITOR.takeIf { visibleActivity?.assistiveDeviceEditing == true }
        is Screen.WorkspaceReader -> AssistiveAutoHidePage.READER
        is Screen.WorkspaceTerminal -> AssistiveAutoHidePage.TERMINAL
        else -> null
    }

    private fun hidesOnCurrentPage() = autoHidePage()?.let { it in config.autoHidePages } == true

    private fun render() {
        val currentActivity = visibleActivity
        val permission = Settings.canDrawOverlays(app)
        val wantHost = when {
            !config.enabled -> null
            permission && !rejectedSystemHost && (foreground || hasShownInActivity || backgroundMountAuthorized) -> Host.SYSTEM
            currentActivity != null -> Host.APP
            else -> null
        }
        val appOwner = currentActivity.takeIf { wantHost == Host.APP }
        if (host != wantHost || appHostActivity != appOwner) {
            flushNotes()
            destroyWindows()
            host = wantHost
            appHostActivity = appOwner
        }
        val currentHost = host
        if (currentHost == null) {
            overlay = null
            displayChatContent.value = false
            needChatMessages.value = false
            updateActivityBack(null)
            return
        }
        if (currentHost == Host.SYSTEM && systemBoundsDirty) {
            systemBoundsDirty = false
            ball?.systemContainer()?.refreshBounds()
            strip?.systemContainer()?.refreshBounds()
            overlayWindow?.systemContainer()?.refreshBounds()
            autoTranslateBar?.systemContainer()?.refreshBounds()
        }

        val hiddenByPage = hidesOnCurrentPage()
        if (hiddenByPage && overlay != null) {
            flushNotes()
            overlay = null
            tracker.update(chatActivity, foreground, panelOpen = false)
        }
        val autoState = autoTranslateIfInitialized()?.uiState?.value
        val expanded = overlay != null && overlay !is Overlay.ScreenshotCapturePending && !hiddenByPage && !captureInProgress && !autoCaptureHiding
        val showStrip = currentHost == Host.SYSTEM && !hiddenByPage && !captureInProgress && !autoCaptureHiding &&
            shouldShowAssistiveStrip(foreground, expanded, config.stripWhileGenerating, targetChat?.let { it in chatActivity.generating } == true)
        val showAutoBar = currentHost == Host.SYSTEM && !hiddenByPage && !captureInProgress && !autoCaptureHiding &&
            autoState != null && (autoState.isWatching || autoState.isPaused)
        val chatPanelExpanded = expanded && (overlay is Overlay.Chat || overlay is Overlay.CodemodeReview)
        displayChatContent.value = showStrip || chatPanelExpanded
        needChatMessages.value = chatPanelExpanded
        val showBall = !expanded && overlay !is Overlay.ScreenshotCapturePending && !hiddenByPage && !captureInProgress && !autoCaptureHiding
        if (!showBall && fingerDown) resetGesture()
        if (showBall) {
            val control = ball ?: install(ASSISTIVE_BALL_TAG, currentHost) { Ball() }.also { ball = it }
            if (!showChecked(control, currentHost)) return
        } else ball?.hide()
        if (showStrip) {
            val control = strip ?: install(ASSISTIVE_STRIP_TAG, currentHost) {
                ChatTheme {
                    val state by chatUi.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    state?.let {
                        val view = LocalView.current
                        DisposableEffect(view) {
                            view.keepScreenOn = true
                            onDispose { view.keepScreenOn = false }
                        }
                        val width = ((safeBounds.width / density) - 104f).coerceIn(1f, 560f)
                        Box(Modifier.width(width.dp).graphicsLayer { alpha = config.opacity }) { ChatFloatingStrip(it) { openChatPanel(it.conversationId) } }
                    }
                }
            }.also { strip = it }
            if (!showChecked(control, currentHost)) return
        } else strip?.hide()
        if (showAutoBar) {
            val control = autoTranslateBar ?: install(AUTO_TRANSLATE_BAR_TAG, currentHost) {
                ChatTheme {
                    val controller = ensureAutoTranslate()
                    val st by controller.uiState.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    AutoTranslateMiniControlBar(
                        state = st,
                        onTogglePause = { controller.toggleUserPause() },
                        onReselect = { controller.startReselect() },
                        onToggleDisplayMode = { controller.toggleDisplayMode() },
                        onExpandFullText = { controller.openFullTextReader() },
                        onStop = { controller.stopAsync() },
                        onDragBy = { dx, dy -> dragAutoBarBy(dx, dy) },
                    )
                }
            }.also { autoTranslateBar = it }
            if (!showChecked(control, currentHost)) return
        } else {
            autoTranslateBar?.hide()
            if (autoState == null || (!autoState.isWatching && !autoState.isPaused)) {
                draggedAutoBarPos = null
                autoBarAnchoredRegion = null
            }
        }
        if (expanded) {
            val control = overlayWindow ?: install(ASSISTIVE_OVERLAY_TAG, currentHost) { OverlayContent() }
                .also { overlayWindow = it }
            if (!showChecked(control, currentHost)) return
            control.systemContainer()?.setWindowFocusable(overlay.windowFocusable())
        } else {
            overlayWindow?.systemContainer()?.setWindowFocusable(false)
            overlayWindow?.hide()
        }
        // 面板外放行点击且没在输入时，返回键交给底下的页面
        updateActivityBack(currentActivity.takeIf { expanded && (!overlay.passesOutsideTouches() || panelEditing != PanelEditing.IDLE) })
        val boundsControl = overlayWindow.takeIf { expanded }
            ?: ball.takeIf { showBall }
            ?: autoTranslateBar.takeIf { showAutoBar }
            ?: strip.takeIf { showStrip }
            ?: ball ?: overlayWindow ?: autoTranslateBar ?: strip
        updateBounds(boundsControl)
        // 先更新边界再按它算面板矩形
        if (expanded) overlayWindow?.let { fitOverlay(it, overlay) }
        if (showBall && !dragging) positionBall(animate = true)
        if (showStrip) positionStrip()
        if (showAutoBar && autoState != null) positionAutoBar(autoState.region)
        if (showBall && tuckTimer == null && !hideHalf) scheduleTuck()
    }

    private fun showChecked(control: FxControl, currentHost: Host): Boolean {
        if (!control.isShowing) {
            if (currentHost == Host.SYSTEM) control.systemContainer()?.refreshBounds()
            control.show()
        }
        if (currentHost == Host.SYSTEM && control.systemContainer()?.isAttachedToWm != true) {
            rejectedSystemHost = true
            if (visibleActivity != null) {
                Toast.makeText(app, R.string.assistive_overlay_fallback, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(app, R.string.assistive_overlay_failed, Toast.LENGTH_SHORT).show()
            }
            render()
            return false
        }
        return true
    }

    private fun FxControl.systemContainer() = contentView?.parent as? FxWindowContainer

    private fun destroyWindows() {
        hostGeneration++
        clearDoubleTapSession()
        resetGesture()
        cancelEditingRequest()
        clipboardFocusRequest = null
        overlay.translateSession()?.clearComposition()
        tuckTimer?.cancel()
        tuckTimer = null
        hideHalf = false
        listOfNotNull(overlayWindow, strip, ball, autoTranslateBar).forEach { it.cancel() }
        overlayWindow = null
        strip = null
        ball = null
        autoTranslateBar = null
        draggedAutoBarPos = null
        autoBarAnchoredRegion = null
        lastBallPlacement = null
        lastStripPlacement = null
        if (config.enabled && !Settings.canDrawOverlays(app)) {
            autoTranslateIfInitialized()?.stopAsync()
        }
        restingBounds = null
        fittedOverlay = null
        fittedRect = null
        fittedGeometryEpoch = -1
        fittedContentW = 0
        fittedContentH = 0
        panelEditing = PanelEditing.IDLE
        outsideTaps.reset()
        updateActivityBack(null)
    }

    private fun install(tag: String, kind: Host, content: @Composable () -> Unit): FxControl {
        val fullScreen = tag == ASSISTIVE_OVERLAY_TAG
        return FloatingX.install(tag) {
            anchor(FxGravity.TOP_START)
            adsorb(FxAdsorb.none())
            gesture(FxGesture(click = false, longPress = false, drag = FxDrag.DISABLED))
            if (fullScreen) safeArea = false
            if (tag == ASSISTIVE_BALL_TAG) overflow(left = true, right = true)
            when (kind) {
                Host.SYSTEM -> systemHost(app) {
                    permission(FxPermissionStrategy.skip())
                    layoutParams { params ->
                        params.alpha = 1f
                        if (fullScreen) {
                            params.width = WindowManager.LayoutParams.MATCH_PARENT
                            params.height = WindowManager.LayoutParams.MATCH_PARENT
                            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                            when {
                                Build.VERSION.SDK_INT >= 30 -> {
                                    params.setFitInsetsTypes(0)
                                    params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                                }
                                Build.VERSION.SDK_INT >= 28 -> {
                                    params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                                }
                            }
                        }
                    }
                    if (fullScreen) onBackPressed { handleBack() }
                }
                Host.APP -> appHost(app) {
                    whitelist(RouteActivity::class.java)
                    attachTo(AppAttachTarget.CONTENT)
                }
            }
            compose { content() }
        }.also { control ->
            control.addFeature(object : FxFeature {
                private var observedWindow: FxWindowContainer? = null

                override fun onAttach(scope: FxFeatureScope) {
                    val window = scope.container as? FxWindowContainer ?: return
                    if (observedWindow === window) return
                    observedWindow = window
                    var lastInsets: Insets? = null
                    ViewCompat.setOnApplyWindowInsetsListener(window) { view, insets ->
                        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                        if (bars != lastInsets) {
                            lastInsets = bars
                            onGeometryChanged()
                        }
                        ViewCompat.onApplyWindowInsets(view, insets)
                    }
                    ViewCompat.requestApplyInsets(window)
                }

                override fun onDetach() = Unit
                override fun onBoundsChanged() = onHostBoundsChanged()
            })
            control.contentView?.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) scheduleRender()
            }
        }
    }

    private fun updateBounds(control: FxControl?) {
        val raw = control?.host?.bounds() ?: return
        if (raw.rect.width <= 0f || raw.rect.height <= 0f) return
        val container = if (host == Host.APP) control.contentView?.parent as? View else null
        windowOrigin = if (container != null) {
            val location = IntArray(2)
            container.getLocationOnScreen(location)
            BallPoint(location[0].toFloat(), location[1].toFloat())
        } else BallPoint.Zero
        val activity = visibleActivity
        val decor = activity?.window?.decorView
        val bars = decor?.let(ViewCompat::getRootWindowInsets)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val safe = raw.rect.let { rect ->
            val legacy = host == Host.SYSTEM && Build.VERSION.SDK_INT < 30
            BallBounds(
                rect.left + if (legacy) bars?.left?.toFloat() ?: 0f else raw.insets.left,
                rect.top + if (legacy) bars?.top?.toFloat() ?: legacyStatusBarHeight() else raw.insets.top,
                rect.right - if (legacy) bars?.right?.toFloat() ?: 0f else raw.insets.right,
                rect.bottom - if (legacy) bars?.bottom?.toFloat() ?: 0f else raw.insets.bottom,
            )
        }
        val imeTop = activity?.assistiveImeTop()
        restingBounds = if (host == Host.APP && imeTop != null && decor != null) {
            val containerInWindow = IntArray(2)
            container?.getLocationInWindow(containerInWindow)
            val fullBottom = (decor.height - containerInWindow[1] - (bars?.bottom ?: 0)).toFloat().coerceAtLeast(safe.bottom)
            safe.copy(bottom = fullBottom)
        } else safe
        safeBounds = if (host == Host.SYSTEM && imeTop != null) safe.copy(
            bottom = minOf(safe.bottom, imeTop.toFloat()).coerceAtLeast(safe.top),
        ) else safe
    }

    private fun legacyStatusBarHeight(): Float {
        val resource = app.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resource == 0) 0f else app.resources.getDimension(resource)
    }

    private val density get() = app.resources.displayMetrics.density
    private val ballSize get() = 48 * density
    private fun positionBall(animate: Boolean) {
        val ball = ball ?: return
        if (safeBounds.width < ballSize || safeBounds.height <= 0) return
        val base = restingBounds ?: safeBounds
        val maxY = (safeBounds.bottom - ballSize).coerceAtLeast(safeBounds.top)
        val tuck = if (hideHalf) ballSize / 2 else 0f
        val x = if (edge == Edge.LEFT) safeBounds.left - tuck else safeBounds.right - ballSize + tuck
        val y = (base.top + (base.height - ballSize).coerceAtLeast(0f) * restingY).coerceIn(safeBounds.top, maxY)
        moveBall(ball, BallPoint(x, y), animate)
    }

    private fun moveBall(ball: FxControl, position: BallPoint, animate: Boolean) {
        if (lastBallPlacement == position) return
        lastBallPlacement = position
        ballCenter = position + BallPoint(ballSize / 2, ballSize / 2)
        ball.moveTo(position.x, position.y, animate)
    }

    private fun positionStrip() {
        val strip = strip ?: return
        val width = (strip.contentView?.width ?: 0).toFloat()
        if (width <= 0) return
        val position = BallPoint(safeBounds.center.x - width / 2, safeBounds.top + 4 * density)
        if (position != lastStripPlacement) {
            lastStripPlacement = position
            strip.moveTo(position.x, position.y, animate = false)
        }
    }

    private fun wakeBall() {
        tuckTimer?.cancel()
        tuckTimer = null
        hideHalf = false
        if (!dragging) positionBall(animate = !fingerDown)
        scheduleTuck()
    }

    private fun scheduleTuck() {
        if (tuckTimer != null || !config.autoHide || error.value != null ||
            chatActivity.awaitingApproval.isNotEmpty() || overlay != null || fingerDown || ball?.isShowing != true
        ) return
        tuckTimer = scope.launch {
            delay(3_000)
            tuckTimer = null
            if (!fingerDown && overlay == null && error.value == null && chatActivity.awaitingApproval.isEmpty()) {
                hideHalf = true
                positionBall(animate = true)
            }
        }
    }

    private fun resetGesture() {
        gestureTimer?.cancel()
        gestureTimer = null
        gestureContext = null
        pointerId = null
        recognizer?.cancel()
        fingerDown = false
        dragging = false
        draggedTo = null
    }

    private fun handleTouch(event: MotionEvent, view: View): Boolean {
        val recognizer = recognizer ?: BallGestureRecognizer(ViewConfiguration.get(app).scaledTouchSlop / density)
            .also { recognizer = it }
        fun point(index: Int): BallPoint = BallPoint(
            (event.getX(index) + event.rawX - event.x - windowOrigin.x) / density,
            (event.getY(index) + event.rawY - event.y - windowOrigin.y) / density,
        )
        val index = event.actionIndex
        val time = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (gestureContext != null) resetGesture()
                val selections = AssistiveSelectionStore.shared
                val frozenToken = if (app.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                    selections.clear()
                    null
                } else selections.freezeForGesture()
                pointerId = event.getPointerId(0)
                fingerDown = true
                gestureStart = ball?.position?.let { BallPoint(it.x, it.y) } ?: BallPoint.Zero
                wakeBall()
                val inApp = foreground
                val gesture = GestureContext(hostGeneration, inApp, profileFor(inApp), frozenToken, time)
                    .also { gestureContext = it }
                applyEffects(recognizer.down(event.getPointerId(0).toLong(), point(0), time, gesture.profile.gestures), gesture, view)
                syncGestureTimer(recognizer, gesture, view)
            }
            MotionEvent.ACTION_POINTER_DOWN -> gestureContext?.multiTouch = true
            MotionEvent.ACTION_MOVE -> {
                val gesture = gestureContext ?: return true
                val id = pointerId ?: return true
                val pointer = event.findPointerIndex(id)
                if (pointer >= 0) {
                    applyEffects(recognizer.move(id.toLong(), point(pointer)), gesture, view)
                    syncGestureTimer(recognizer, gesture, view)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val gesture = gestureContext ?: return true
                val id = event.getPointerId(index)
                if (id != pointerId) return true
                pointerId = null
                fingerDown = false
                val effects = recognizer.up(id.toLong(), point(index), time)
                val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
                val doubleTap = if (
                    BallGestureRecognizer.Effect.OpenMenu in effects &&
                    gesture.profile.gestures.doubleTap != null &&
                    event.actionMasked == MotionEvent.ACTION_UP && !gesture.multiTouch &&
                    time - gesture.downTimeMs < longPressTimeout
                ) {
                    val configuration = ViewConfiguration.get(view.context)
                    BallDoubleTapTracker(
                        firstUp = BallPoint(event.rawX, event.rawY),
                        firstUpTimeMs = time,
                        timeoutMs = ViewConfiguration.getDoubleTapTimeout().toLong(),
                        doubleTapSlopPx = configuration.scaledDoubleTapSlop.toFloat(),
                        touchSlopPx = configuration.scaledTouchSlop.toFloat(),
                        longPressTimeoutMs = longPressTimeout,
                    )
                } else null
                applyEffects(effects, gesture, view, doubleTap)
                syncGestureTimer(recognizer, gesture, view)
            }
            MotionEvent.ACTION_CANCEL -> {
                resetGesture()
                positionBall(animate = true)
                scheduleTuck()
            }
        }
        return true
    }

    private fun syncGestureTimer(recognizer: BallGestureRecognizer, gesture: GestureContext, view: View) {
        gestureTimer?.cancel()
        gestureTimer = null
        val initialDeadline = recognizer.nextDeadlineUptimeMs
        if (initialDeadline == null) {
            if (!recognizer.isActive) {
                gestureContext = null
                scheduleTuck()
            }
            return
        }
        gestureTimer = scope.launch {
            while (gestureContext === gesture) {
                val deadline = recognizer.nextDeadlineUptimeMs ?: break
                delay((deadline - SystemClock.uptimeMillis()).coerceAtLeast(0))
                applyEffects(recognizer.tick(SystemClock.uptimeMillis()), gesture, view)
            }
            gestureTimer = null
            if (gestureContext === gesture && !recognizer.isActive) {
                gestureContext = null
                scheduleTuck()
            }
        }
    }

    private fun applyEffects(
        effects: List<BallGestureRecognizer.Effect>,
        gesture: GestureContext,
        view: View,
        doubleTap: BallDoubleTapTracker? = null,
    ) {
        if (gestureContext !== gesture || gesture.generation != hostGeneration) return
        for (effect in effects) when (effect) {
            BallGestureRecognizer.Effect.OpenMenu -> openMenu(
                gesture.inApp, gesture.profile, doubleTap, gesture.frozenSelectionToken,
            )
            is BallGestureRecognizer.Effect.Invoke -> {
                if (effect.haptic) view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                actions.execute(effect.action, this, gesture.inApp)
            }
            is BallGestureRecognizer.Effect.Drag -> {
                val control = ball ?: return
                dragging = true
                val position = gestureStart + effect.offset * density
                val clamped = BallPoint(
                    position.x.coerceIn(safeBounds.left, (safeBounds.right - ballSize).coerceAtLeast(safeBounds.left)),
                    position.y.coerceIn(safeBounds.top, (safeBounds.bottom - ballSize).coerceAtLeast(safeBounds.top)),
                )
                draggedTo = clamped
                moveBall(control, clamped, animate = false)
            }
            BallGestureRecognizer.Effect.Snap -> {
                val position = draggedTo ?: return
                val base = restingBounds ?: safeBounds
                edge = if (position.x + ballSize / 2 < safeBounds.center.x) Edge.LEFT else Edge.RIGHT
                restingY = ((position.y - base.top) / (base.height - ballSize).coerceAtLeast(1f)).coerceIn(0f, 1f)
                positions.edit {
                    putString("edge", if (edge == Edge.LEFT) "left" else "right")
                    putFloat("yFraction", restingY)
                }
                dragging = false
                draggedTo = null
                positionBall(animate = true)
            }
        }
    }

    private fun profileFor(inApp: Boolean) = config.profileFor(inApp)

    private fun clearDoubleTapSession() {
        doubleTapSession?.tracker?.onCancel()
        doubleTapSession = null
    }

    private fun openMenu(
        inApp: Boolean = foreground,
        profile: AssistiveProfile = profileFor(inApp),
        doubleTap: BallDoubleTapTracker? = null,
        frozenSelectionToken: Long? = null,
    ) {
        val menu = Overlay.Menu(profile, inApp)
        overlay = menu
        doubleTapSession = doubleTap?.let { DoubleTapSession(menu, hostGeneration, frozenSelectionToken, it) }
        render()
    }

    internal fun isOverlayCurrent(expected: Any): Boolean = overlay === expected

    fun openChatPanel(id: Uuid) {
        if (!config.enabled || hidesOnCurrentPage()) return
        tracker.select(id)
        overlay = Overlay.Chat(fullText = false)
        render()
    }

    private fun startNewPanelChat(assistantId: Uuid?) {
        if (newPanelChatJob?.isActive == true) return
        newPanelChatJob = scope.launch {
            val newId = Uuid.random()
            runCatching { lazyChatService.value.prepareChat(newId, preferredAssistantId = assistantId) }
            if (overlay !is Overlay.Chat) return@launch
            tracker.select(newId)
            if ((overlay as? Overlay.Chat)?.fullText == true) {
                overlay = Overlay.Chat(fullText = false)
                render()
            }
        }
    }

    fun openTranslatePanel(source: String, origin: TranslateOrigin) {
        if (!config.enabled || hidesOnCurrentPage()) {
            closeOverlay()
            return
        }
        val session = FloatingTranslateSession(
            origin = origin,
            initialSource = source,
            scope = scope,
            runner = lazyTranslationRunner,
            settings = { settingsStore.settingsFlow.value },
            fallbackErrorMessage = app.getString(R.string.error_unknown),
            onHistorySaveFailure = {
                Toast.makeText(app, R.string.floating_translate_history_save_failed, Toast.LENGTH_SHORT).show()
            },
        )
        overlay = Overlay.Translate(source = source, origin = origin, session = session)
        render()
        if (source.isNotBlank() && overlay.translateSession() === session && settingsStore.settingsFlow.value.translationModel() != null) {
            session.translate()
        }
    }

    fun triggerAutoScreenTranslate() {
        if (!config.enabled || hidesOnCurrentPage()) {
            closeOverlay()
            return
        }
        closeOverlay()
        ensureAutoTranslate().triggerFromAssistiveAction()
    }

    fun startScreenshotTranslate() = startScreenshotTranslate(null)

    private fun startScreenshotTranslate(mode: ScreenshotOcrMode?) {
        if (!config.enabled || hidesOnCurrentPage()) {
            closeOverlay()
            return
        }
        val prevReq = activeScreenshotRequest
        activeScreenshotRequest = null
        prevReq?.job?.cancel()

        val requestId = ++nextScreenshotRequestId
        val session = FloatingTranslateSession(
            origin = TranslateOrigin.SCREENSHOT,
            initialSource = "",
            scope = scope,
            runner = lazyTranslationRunner,
            settings = { settingsStore.settingsFlow.value },
            fallbackErrorMessage = app.getString(R.string.error_unknown),
            onHistorySaveFailure = {
                Toast.makeText(app, R.string.floating_translate_history_save_failed, Toast.LENGTH_SHORT).show()
            },
            onCancelExternal = {
                val active = activeScreenshotRequest
                if (active != null && active.requestId == requestId) {
                    activeScreenshotRequest = null
                    active.job?.cancel()
                }
            },
        )
        val req = ActiveScreenshotRequest(requestId, session)
        activeScreenshotRequest = req
        req.job = scope.launch {
            // B4: suspend auto-watch & await any active projection/hide release BEFORE checking busy
            autoTranslateIfInitialized()?.suspendForManualCapture()
            if (activeScreenshotRequest !== req) return@launch
            val captureManager = lazyScreenCapture.value
            if (captureInProgress || captureManager.isAwaitingProjectionConsent()) {
                Toast.makeText(app, R.string.screenshot_translate_busy, Toast.LENGTH_SHORT).show()
                if (activeScreenshotRequest === req) activeScreenshotRequest = null
                return@launch
            }
            executeScreenshotTranslate(req, mode)
        }
    }

    private suspend fun executeScreenshotTranslate(req: ActiveScreenshotRequest, requested: ScreenshotOcrMode?) {
        try {
            val initialSettings = settingsStore.settingsFlow.first { !it.init }
            if (activeScreenshotRequest !== req) return
            var mode = requested ?: initialSettings.screenshotOcrMode
            val localCli = initialSettings.providers.cliFor(initialSettings.translateVisionModelId ?: initialSettings.translateModeId) != null

            if (mode == ScreenshotOcrMode.VISION_MODEL &&
                !privilegeLocal.state.value.screenshotVisionPrivacyAccepted
            ) {
                val consent = Overlay.ScreenshotPrivacyConsent(req.requestId)
                overlay = consent
                render()
                val decision = consent.decision.await()
                if (activeScreenshotRequest !== req) return
                when (decision) {
                    ScreenshotPrivacyDecision.CANCEL -> {
                        if (overlay === consent) closeOverlay()
                        return
                    }
                    ScreenshotPrivacyDecision.ACCEPT -> {
                        privilegeLocal.update { it.copy(screenshotVisionPrivacyAccepted = true) }
                    }
                    ScreenshotPrivacyDecision.SWITCH_OFFLINE -> {
                        settingsStore.tryUpdate { it.copy(screenshotOcrMode = ScreenshotOcrMode.OFFLINE_PADDLE) }
                        mode = ScreenshotOcrMode.OFFLINE_PADDLE
                    }
                }
            }

            if (activeScreenshotRequest !== req) return

            // Validate mode readiness BEFORE capturing screen
            if (mode == ScreenshotOcrMode.OFFLINE_PADDLE) {
                if (!lazyOcrRuntime.value.isInstalled()) {
                    overlay = Overlay.Translate(source = "", origin = TranslateOrigin.SCREENSHOT, session = req.session)
                    req.session.markGuidance(
                        ScreenshotGuidance.OFFLINE_MODEL_MISSING,
                        app.getString(R.string.screenshot_translate_offline_missing_hint),
                    )
                    render()
                    return
                }
            } else {
                val latestSettings = settingsStore.settingsFlow.first { !it.init }
                val supported = runCatching {
                    TranslationHandler.resolveScreenshotVisionModel(latestSettings)
                }.isSuccess
                if (!supported) {
                    overlay = Overlay.Translate(source = "", origin = TranslateOrigin.SCREENSHOT, session = req.session)
                    req.session.markGuidance(
                        ScreenshotGuidance.VISION_MODEL_UNSUPPORTED,
                        app.getString(R.string.screenshot_translate_vision_unsupported),
                    )
                    render()
                    return
                }
            }

            if (activeScreenshotRequest !== req) return
            hideOverlayKeyboard()
            overlay = Overlay.ScreenshotCapturePending(req.requestId, req.session)
            render()

            val captureResult = lazyScreenCapture.value.captureScreen { captureAction ->
                withOverlaysHiddenForCapture(captureAction)
            }

            if (activeScreenshotRequest !== req || overlay.translateSession() !== req.session) {
                (captureResult as? ScreenCaptureResult.Success)?.bitmap?.recycle()
                return
            }

            when (captureResult) {
                is ScreenCaptureResult.Success -> {
                    val bitmap = captureResult.bitmap
                    try {
                        req.session.beginRecognizing()
                        val expectedRevision = req.session.editRevision
                        overlay = Overlay.Translate(source = "", origin = TranslateOrigin.SCREENSHOT, session = req.session)
                        render()

                        if (mode == ScreenshotOcrMode.OFFLINE_PADDLE) {
                            val ocrResult = try {
                                lazyOcrRuntime.value.recognize(bitmap)
                            } catch (_: OfflineOcrNotInstalledException) {
                                if (activeScreenshotRequest === req && overlay.translateSession() === req.session) {
                                    req.session.markGuidance(
                                        ScreenshotGuidance.OFFLINE_MODEL_MISSING,
                                        app.getString(R.string.screenshot_translate_offline_missing_hint),
                                    )
                                }
                                return
                            }
                            if (activeScreenshotRequest !== req || overlay.translateSession() !== req.session) return
                            if (ocrResult.joinedText.isBlank()) {
                                req.session.markRecognizeFailed(app.getString(R.string.screenshot_translate_empty_screen))
                            } else if (req.session.applyOcrSource(expectedRevision, ocrResult.joinedText) &&
                                settingsStore.settingsFlow.value.translationModel() != null
                            ) {
                                req.session.translate()
                            }
                        } else {
                            val dataUri = withContext(Dispatchers.Default) {
                                TranslationHandler.encodeBitmapToVisionDataUri(bitmap)
                            }
                            if (activeScreenshotRequest !== req || overlay.translateSession() !== req.session) return
                            req.session.runScreenshotVision(
                                imageDataUri = dataUri,
                                expectedRevision = expectedRevision,
                                emptyScreenMessage = app.getString(R.string.screenshot_translate_empty_screen),
                                visionUnsupportedMessage = app.getString(R.string.screenshot_translate_vision_unsupported),
                                truncatedMessage = app.getString(R.string.screenshot_translate_vision_truncated),
                                incompleteMessage = app.getString(R.string.screenshot_translate_vision_incomplete),
                                protocolErrorMessage = app.getString(R.string.screenshot_translate_vision_protocol_error),
                                localCli = localCli,
                            )
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                ScreenCaptureResult.UserCancelled -> {
                    if (overlay is Overlay.ScreenshotCapturePending) closeOverlay()
                }
                ScreenCaptureResult.SecureWindow -> {
                    overlay = Overlay.Translate(source = "", origin = TranslateOrigin.SCREENSHOT, session = req.session)
                    req.session.markRecognizeFailed(app.getString(R.string.screenshot_translate_empty_screen))
                    render()
                }
                ScreenCaptureResult.ScreenLocked -> {
                    if (overlay is Overlay.ScreenshotCapturePending) closeOverlay()
                    Toast.makeText(app, R.string.screenshot_translate_screen_locked, Toast.LENGTH_SHORT).show()
                }
                ScreenCaptureResult.Busy -> {
                    if (overlay is Overlay.ScreenshotCapturePending) closeOverlay()
                    Toast.makeText(app, R.string.screenshot_translate_busy, Toast.LENGTH_SHORT).show()
                }
                ScreenCaptureResult.InvalidWindow,
                ScreenCaptureResult.AccessLost,
                ScreenCaptureResult.NoNewFrame,
                is ScreenCaptureResult.Failed,
                is ScreenCaptureResult.Unavailable,
                -> {
                    if (overlay is Overlay.ScreenshotCapturePending) closeOverlay()
                    Toast.makeText(app, R.string.screenshot_translate_capture_failed, Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (activeScreenshotRequest === req && overlay.translateSession() === req.session) {
                if (overlay is Overlay.ScreenshotCapturePending) {
                    closeOverlay()
                    Toast.makeText(app, R.string.screenshot_translate_capture_failed, Toast.LENGTH_SHORT).show()
                } else {
                    req.session.markRecognizeFailed(
                        e.message?.takeIf { it.isNotBlank() } ?: app.getString(R.string.screenshot_translate_capture_failed),
                    )
                }
            }
        } finally {
            if (activeScreenshotRequest === req) {
                activeScreenshotRequest = null
            }
        }
    }

    private suspend fun withOverlaysHiddenForCapture(
        captureAction: suspend () -> ScreenCaptureResult,
    ): ScreenCaptureResult {
        if (captureInProgress) return ScreenCaptureResult.Busy
        val token = Any()
        activeCaptureOwner = token
        try {
            hideOverlayKeyboard()
            render()
            val decor = resumedActivity?.window?.decorView
            if (decor != null) {
                val flushed = withTimeoutOrNull(1_000L) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        decor.postOnAnimation {
                            decor.postOnAnimation {
                                if (cont.isActive) cont.resume(Unit)
                            }
                        }
                        decor.invalidate()
                    }
                }
                if (flushed == null) return ScreenCaptureResult.Failed("frame_flush_timeout")
            }
            if (host == Host.SYSTEM) {
                val synced = withTimeoutOrNull(1_000L) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        val choreographer = Choreographer.getInstance()
                        choreographer.postFrameCallback {
                            choreographer.postFrameCallback {
                                if (cont.isActive) cont.resume(Unit)
                            }
                        }
                    }
                }
                if (synced == null) return ScreenCaptureResult.Failed("choreographer_timeout")
                delay(80L)
            }
            return captureAction()
        } finally {
            if (activeCaptureOwner === token) {
                activeCaptureOwner = null
                render()
            }
        }
    }

    fun openAssistantPicker() {
        overlay = Overlay.Assistants()
        render()
    }

    /** 关掉最上面一层：从面板打开的助手 / 模型 / 语言列表回到原面板，其余直接关闭 */
    private fun dismissLayer() {
        val showing = overlay
        when {
            showing is Overlay.Models -> {
                overlay = when (val target = showing.target) {
                    is ModelPickerTarget.Chat -> Overlay.Chat()
                    is ModelPickerTarget.Translate -> target.returnTo
                }
                render()
            }
            showing is Overlay.TranslateLanguages -> {
                overlay = showing.returnTo
                render()
            }
            showing is Overlay.Assistants && showing.fromPanel != null -> {
                overlay = Overlay.Chat()
                render()
            }
            showing is Overlay.CodemodeReview -> {
                overlay = Overlay.Chat(fullText = showing.fromFullText)
                render()
            }
            else -> closeOverlay()
        }
    }

    private fun toggleLock() {
        scope.launch { settingsStore.tryUpdate { it.copy(assistiveBall = it.assistiveBall.copy(panelLocked = !it.assistiveBall.panelLocked)) } }
    }

    fun openNotes() {
        if (!config.enabled || hidesOnCurrentPage()) return
        overlay = Overlay.Notes(conversationId = noteChatTarget?.conversationId)
        render()
    }

    fun currentNoteId(): String? = lazyNotes.value.currentNoteId.value

    suspend fun readInstructionNote(openNoteId: String?): String? {
        val id = openNoteId ?: requestInstructionValue(input = false) ?: return null
        return lazyNotes.value.getById(id)?.content.also {
            if (it == null) Toast.makeText(app, R.string.assistive_instruction_note_missing, Toast.LENGTH_SHORT).show()
        }
    }

    suspend fun requestInstructionValue(input: Boolean): String? {
        if (!config.enabled || hidesOnCurrentPage()) return null
        val prompt = Overlay.InstructionPrompt(input)
        overlay = prompt
        render()
        return try {
            prompt.response.await()
        } finally {
            if (overlay === prompt) closeOverlay()
        }
    }

    suspend fun readInstructionClipboard(): String? = clipboardFocus.withLock {
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        fun readText(): String? {
            val clip = clipboard.primaryClip ?: return null
            return (0 until clip.itemCount).firstNotNullOfOrNull { index ->
                clip.getItemAt(index).text?.toString()?.takeIf { it.isNotBlank() }
            }
        }
        fun focusFailed(): String? {
            Toast.makeText(app, R.string.assistive_instruction_clipboard_focus, Toast.LENGTH_SHORT).show()
            return null
        }

        val text = try {
            val appWindow = visibleActivity?.window?.decorView
            if (appWindow != null && host == Host.APP && !appWindow.hasWindowFocus()) {
                withTimeoutOrNull(500) { while (!appWindow.hasWindowFocus()) delay(16) }
            }
            if (appWindow?.hasWindowFocus() == true) {
                val value = readText()
                if (!appWindow.hasWindowFocus()) return@withLock focusFailed()
                value
            } else {
                val control = ball ?: return@withLock focusFailed()
                val window = control.systemContainer() ?: return@withLock focusFailed()
                val wasFocusable = window.windowParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE == 0
                try {
                    window.setWindowFocusable(true)
                    val focused = withTimeoutOrNull(1_200) {
                        while (window.isAttachedToWm && control.isShowing && !window.hasWindowFocus()) delay(16)
                        window.isAttachedToWm && control.isShowing && window.hasWindowFocus()
                    }
                    if (focused != true || !window.hasWindowFocus()) return@withLock focusFailed()
                    val value = readText()
                    if (!window.hasWindowFocus()) return@withLock focusFailed()
                    value
                } finally {
                    window.setWindowFocusable(wasFocusable)
                }
            }
        } catch (_: SecurityException) {
            return@withLock focusFailed()
        } catch (_: IllegalArgumentException) {
            return@withLock focusFailed()
        }
        if (text == null) Toast.makeText(app, R.string.assistive_instruction_clipboard_empty, Toast.LENGTH_SHORT).show()
        text
    }

    private fun pasteIntoTranslate(owner: Overlay.Translate) {
        val expectedHostGen = hostGeneration
        val expectedEditRevision = owner.session.editRevision
        scope.launch {
            val text = readOverlayClipboard(owner, expectedHostGen, expectedEditRevision)
            if (text != null && overlay === owner && hostGeneration == expectedHostGen &&
                owner.session.editRevision == expectedEditRevision
            ) {
                owner.session.replaceSourceText(text)
            }
        }
    }

    private suspend fun readOverlayClipboard(
        owner: Overlay.Translate,
        expectedHostGen: Int,
        expectedEditRevision: Long,
    ): String? = clipboardFocus.withLock {
        fun stillValid() =
            overlay === owner && hostGeneration == expectedHostGen && owner.session.editRevision == expectedEditRevision

        if (!stillValid()) return@withLock null
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        fun readText(): String? {
            val clip = clipboard.primaryClip ?: return null
            return (0 until clip.itemCount).firstNotNullOfOrNull { index ->
                clip.getItemAt(index).text?.toString()?.takeIf { it.isNotBlank() }
            }
        }
        fun focusFailed(): String? {
            if (stillValid()) Toast.makeText(app, R.string.assistive_instruction_clipboard_focus, Toast.LENGTH_SHORT).show()
            return null
        }

        val text = try {
            val appWindow = visibleActivity?.window?.decorView
            if (appWindow != null && host == Host.APP && !appWindow.hasWindowFocus()) {
                withTimeoutOrNull(500) { while (stillValid() && !appWindow.hasWindowFocus()) delay(16) }
            }
            if (!stillValid()) return@withLock null
            if (appWindow?.hasWindowFocus() == true) {
                val value = readText()
                if (!appWindow.hasWindowFocus() || !stillValid()) return@withLock focusFailed()
                value
            } else {
                val control = overlayWindow ?: return@withLock focusFailed()
                val window = control.systemContainer() ?: return@withLock focusFailed()
                var request: ClipboardFocusRequest? = null
                try {
                    if (!window.hasWindowFocus()) {
                        val created = ClipboardFocusRequest(owner, expectedHostGen)
                        request = created
                        clipboardFocusRequest = created
                        render()
                        val focused = withTimeoutOrNull(1_200) {
                            while (stillValid() && clipboardFocusRequest === created &&
                                window.isAttachedToWm && control.isShowing && !window.hasWindowFocus()
                            ) delay(16)
                            stillValid() && clipboardFocusRequest === created &&
                                window.isAttachedToWm && control.isShowing && window.hasWindowFocus()
                        }
                        if (!stillValid()) return@withLock null
                        if (focused != true || !window.hasWindowFocus()) return@withLock focusFailed()
                    }
                    if (!stillValid() || !window.isAttachedToWm || !control.isShowing || !window.hasWindowFocus()) {
                        return@withLock if (stillValid()) focusFailed() else null
                    }
                    val value = readText()
                    if (!stillValid() || !window.hasWindowFocus()) return@withLock if (stillValid()) focusFailed() else null
                    value
                } finally {
                    if (request != null && clipboardFocusRequest === request) {
                        clipboardFocusRequest = null
                        render()
                    }
                }
            }
        } catch (_: SecurityException) {
            return@withLock focusFailed()
        } catch (_: IllegalArgumentException) {
            return@withLock focusFailed()
        }
        if (text == null && stillValid()) {
            Toast.makeText(app, R.string.assistive_instruction_clipboard_empty, Toast.LENGTH_SHORT).show()
        }
        text
    }

    private fun flushNotes() {
        val current = overlay as? Overlay.Notes ?: return
        current.editor?.flush()
        scope.launch(start = CoroutineStart.UNDISPATCHED) { lazyNotes.value.flushAll() }
    }

    private fun changeNote(showing: Overlay.Notes, next: NoteEditorState?) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (showing.editor?.finish() == false || overlay !== showing) return@launch
            overlay = showing.copy(editor = next)
            render()
        }
    }

    fun closeOverlay() {
        val current = overlay ?: return
        fun close() {
            overlay = null
            tracker.update(chatActivity, foreground, panelOpen = false)
            wakeBall()
            render()
        }
        if (current is Overlay.Notes && current.editor != null) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                if (current.editor.finish() && overlay === current) close()
            }
        } else close()
    }

    fun scrollPanelToBottom() { scrollRequest++ }

    suspend fun capture(activity: RouteActivity, id: Uuid?) {
        if (captureInProgress || activity != resumedActivity) return
        val token = Any()
        val result = captureAssistiveScreen(activity) { hidden ->
            if (hidden) {
                activeCaptureOwner = token
            } else if (activeCaptureOwner === token) {
                activeCaptureOwner = null
            }
            render()
        }
        result?.let { (uri, album) -> activity.showAssistiveCapture(uri, album, id) }
    }

    private fun updateActivityBack(activity: RouteActivity?) {
        if (backOwner == activity) return
        backCallback?.remove()
        backOwner = activity
        backCallback = activity?.let { owner ->
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { handleBack() }
            }.also { owner.onBackPressedDispatcher.addCallback(it) }
        }
    }

    private fun hideOverlayKeyboard() {
        val view = overlayWindow?.contentView ?: return
        view.clearFocus()
        app.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun handleBack(): Boolean {
        val showing = overlay ?: return false
        if (showing.passesOutsideTouches()) {
            // 返回只在输入时才会到这里：收起输入法、退出输入，面板不动
            stopEditing()
            return true
        }
        val view = overlayWindow?.contentView
        if (showing.usesKeyboard() && view != null &&
            ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        ) {
            app.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
            return true
        }
        when {
            showing is Overlay.Menu && showing.folder != null -> overlay = Overlay.Menu(showing.profile, showing.inApp)
            showing is Overlay.Chat && showing.fullText -> {
                overlay = Overlay.Chat(fullText = false)
                render()
            }
            showing is Overlay.Notes && showing.editor != null -> {
                if (!showing.editor.dismissAction()) changeNote(showing, null)
            }
            showing is Overlay.Notes -> if (!showing.list.dismissAction()) closeOverlay()
            else -> dismissLayer()
        }
        return true
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    private fun Ball() {
        val view = LocalView.current
        val activity by generation.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        val failure by error.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        val description = stringResource(R.string.setting_page_assistive_ball)
        RikkihubTheme {
            val colors = MaterialTheme.colorScheme
            val status = assistiveBallStatus(failure != null, activity)
            Box(
                Modifier.size(48.dp).graphicsLayer { alpha = config.opacity }.testTag(ASSISTIVE_BALL_TAG)
                    .semantics {
                        contentDescription = description
                        role = Role.Button
                        onClick { openMenu(); true }
                    }
                    .pointerInteropFilter { handleTouch(it, view) },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(38.dp)
                        .amoledOutline(CircleShape).clip(CircleShape).background(Color(0xFFF5F5F5)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(24.dp).clip(CircleShape), contentAlignment = Alignment.Center) {
                        LauncherIcon(24.dp)
                    }
                    if (status == AssistiveBallStatus.GENERATING) {
                        CircularProgressIndicator(Modifier.size(35.dp), strokeWidth = 2.dp)
                    }
                }
                val approval = status == AssistiveBallStatus.APPROVAL
                if (status == AssistiveBallStatus.ERROR || approval) {
                    val status = stringResource(if (approval) R.string.floating_chat_status_awaiting_approval else R.string.floating_chat_status_failed)
                    Box(
                        Modifier.align(Alignment.TopEnd).padding(3.dp)
                            .size(if (approval) 14.dp else 10.dp)
                            .semantics { contentDescription = status }
                            .background(if (approval) colors.tertiary else colors.error, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (approval) Text("!", color = colors.onTertiary, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }

    @Composable
    private fun ChatTheme(content: @Composable () -> Unit) {
        val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        CompositionLocalProvider(LocalSettings provides settings) { RikkihubTheme(content = content) }
    }

    @Composable
    private fun OverlayContent() = ChatTheme {
        val view = LocalView.current
        val showing = overlay
        if (Build.VERSION.SDK_INT >= 33 && host == Host.SYSTEM && (showing.usesKeyboard() || showing.handlesSystemBack())) {
            DisposableEffect(view) {
                val dispatcher = view.findOnBackInvokedDispatcher()
                val callback = OnBackInvokedCallback { handleBack() }
                dispatcher?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                onDispose { dispatcher?.unregisterOnBackInvokedCallback(callback) }
            }
        }
        if (showing is Overlay.AutoTranslateSelectRegion) {
            val bounds = BallBounds(
                safeBounds.left / density,
                safeBounds.top / density,
                safeBounds.right / density,
                safeBounds.bottom / density,
            )
            AutoTranslateRegionSelector(
                safeBoundsDp = bounds,
                initialRegionPx = showing.initialRegion,
                onConfirm = { rect -> ensureAutoTranslate().confirmRegionSelection(rect) },
                onCancel = {
                    overlay = null
                    render()
                    autoTranslateIfInitialized()?.cancelRegionSelection()
                },
            )
            return@ChatTheme
        }
        if (showing.passesOutsideTouches()) {
            // 窗口（App 内是直属内容）就是面板矩形，面板按局部坐标画；面板内按下让外部双击重新计数
            val fullText = (showing as? Overlay.Chat)?.fullText == true
            val rect = floatingPanelRect(fullText)
            val heightDp = rect.height / density
            Box(
                Modifier.size((rect.width / density).dp, heightDp.dp).testTag(ASSISTIVE_OVERLAY_TAG).pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) outsideTaps.reset()
                        }
                    }
                },
                contentAlignment = Alignment.TopCenter,
            ) {
                when (showing) {
                    is Overlay.Chat -> ChatPanels(showing, halfHeightDp = heightDp, fullHeightDp = heightDp)
                    is Overlay.Translate -> TranslatePanel(showing, panelHeightDp = heightDp)
                    else -> Unit
                }
            }
            return@ChatTheme
        }
        // Keep the pointer node attached while a nonmatching press is handled by a menu child.
        val doubleTap = remember(showing) { doubleTapSession?.takeIf { it.menu === showing } }
        val overlayModifier = Modifier.fillMaxSize().testTag(ASSISTIVE_OVERLAY_TAG)
        BoxWithConstraints(if (doubleTap != null) overlayModifier.interceptDoubleTap(doubleTap, view) else overlayModifier) {
            val closeLabel = stringResource(R.string.assistive_close)
            Box(
                if (showing.isFloatingPanel()) {
                    // 盖遮罩时双击遮罩关闭，单击没反应
                    Modifier.fillMaxSize().semantics { onClick(closeLabel) { closeOverlay(); true } }
                        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { closeOverlay() }) }
                } else {
                    Modifier.fillMaxSize().clickable(interactionSource = null, indication = null, onClickLabel = closeLabel) { dismissLayer() }
                },
            )
            val maxWidthDp = maxWidth.value
            val maxHeightDp = maxHeight.value
            val bottomInset = WindowInsets.ime.getBottom(LocalDensity.current)
            val keyboardTop = if (showing.usesKeyboard() && bottomInset > 0) {
                if (host == Host.SYSTEM) {
                    (overlayWindow?.host?.bounds()?.rect?.bottom ?: safeBounds.bottom) / density - bottomInset / density
                } else {
                    (view.rootView.height - windowOrigin.y - bottomInset) / density
                }
            } else maxHeightDp
            val bounds = BallBounds(
                safeBounds.left / density, safeBounds.top / density,
                minOf(safeBounds.right / density, maxWidthDp),
                minOf(safeBounds.bottom / density, maxHeightDp, keyboardTop),
            )
            if (bounds.width <= 0 || bounds.height <= 0) return@BoxWithConstraints
            when (showing) {
                is Overlay.Menu -> {
                    val entries = showing.folder?.items?.map { AssistiveMenuEntry.Action(it) } ?: showing.profile.slots
                    val point = ballCenter * (1f / density)
                    val width = minOf(240f, bounds.width)
                    val height = minOf(198f, bounds.height)
                    val x = (point.x - width / 2).coerceIn(bounds.left, bounds.right - width)
                    val y = (point.y - height / 2).coerceIn(bounds.top, bounds.bottom - height)
                    AssistiveGridMenu(
                        entries = entries,
                        instructions = config.quickInstructions,
                        inFolder = showing.folder != null,
                        onEntry = { _, entry ->
                            when (entry) {
                                is AssistiveMenuEntry.Folder -> overlay = Overlay.Menu(showing.profile, showing.inApp, entry)
                                is AssistiveMenuEntry.Action -> actions.execute(entry.action, this@AssistiveBallWindowController, showing.inApp)
                            }
                        },
                        onCenter = ::handleBack,
                        modifier = Modifier.absoluteOffset(x.dp, y.dp).width(width.dp).heightIn(max = height.dp),
                    )
                }
                is Overlay.Chat -> Box(
                    Modifier.absoluteOffset(bounds.left.dp, bounds.top.dp).width(bounds.width.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    ChatPanels(
                        showing,
                        halfHeightDp = floatingPanelHeightDp(fullText = false, availableDp = bounds.height),
                        fullHeightDp = floatingPanelHeightDp(fullText = true, availableDp = bounds.height),
                    )
                }
                is Overlay.Translate -> Box(
                    Modifier.absoluteOffset(bounds.left.dp, bounds.top.dp).width(bounds.width.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    TranslatePanel(
                        showing = showing,
                        panelHeightDp = floatingPanelHeightDp(fullText = false, availableDp = bounds.height),
                    )
                }
                is Overlay.TranslateLanguages -> TranslateLanguagePicker(showing, bounds)
                is Overlay.Notes -> {
                    val width = minOf(460f, bounds.width)
                    val shape = MaterialTheme.shapes.large
                    Surface(
                        modifier = Modifier.absoluteOffset((bounds.center.x - width / 2).dp, bounds.top.dp)
                            .width(width.dp).heightIn(max = minOf(560f, bounds.height).dp).amoledOutline(shape),
                        shape = shape,
                        shadowElevation = 8.dp,
                        onClick = {},
                    ) {
                        val target = noteChatTarget
                        val receive = target?.let { it.activity.noteInputs[it.conversationId] }
                        key(target, receive) {
                            NotePanel(
                                repository = lazyNotes.value,
                                editor = showing.editor,
                                list = showing.list,
                                onEdit = { editor -> changeNote(showing, editor) },
                                onClose = ::closeOverlay,
                                onSendToAi = { text ->
                                    closeOverlay()
                                    actions.open(AssistiveRouteRequest.Chat(Uuid.random(), initialText = text), this@AssistiveBallWindowController)
                                },
                                onPaste = if (target == null || receive == null) null else { paste: NotePaste ->
                                    val accepted = receive(paste) {
                                        overlay === showing && noteChatTarget == target
                                    }
                                    if (accepted) closeOverlay()
                                    accepted
                                },
                            )
                        }
                    }
                }
                is Overlay.InstructionPrompt -> key(showing) { InstructionPrompt(showing, bounds) }
                is Overlay.ScreenshotPrivacyConsent -> key(showing) { ScreenshotPrivacyPrompt(showing, bounds) }
                is Overlay.ScreenshotCapturePending -> Unit
                is Overlay.AutoTranslateSelectRegion -> Unit
                is Overlay.AutoTranslateFullText -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    val snap by ensureAutoTranslate().uiState.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    AutoTranslateFullTextPanel(
                        snapshot = snap.snapshot,
                        bounds = bounds,
                        onClose = ::closeOverlay,
                    )
                }
                is Overlay.AutoTranslateGuidance -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    AutoTranslateGuidanceDialog(
                        kind = showing.kind,
                        bounds = bounds,
                        onPrimaryAction = { showing.decision.complete(AutoTranslateGuidanceChoice.PRIMARY) },
                        onSecondaryAction = { showing.decision.complete(AutoTranslateGuidanceChoice.SECONDARY) },
                        onCancel = { showing.decision.complete(AutoTranslateGuidanceChoice.CANCEL) },
                    )
                }
                is Overlay.Models -> ModelPicker(showing, bounds)
                is Overlay.CodemodeReview -> CodemodeReviewOverlay(showing, bounds)
                is Overlay.Assistants -> {
                    val assistants = LocalSettings.current.assistants
                    val shape = RoundedCornerShape(18.dp)
                    val width = minOf(320f, bounds.width)
                    Surface(
                        modifier = Modifier.absoluteOffset((bounds.center.x - width / 2).dp, bounds.top.dp)
                            .width(width.dp).heightIn(max = bounds.height.dp).amoledOutline(shape),
                        shape = shape, shadowElevation = 8.dp, onClick = {},
                    ) {
                        LazyColumn(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            items(assistants.filter { it.enabled }, key = { it.id.toString() }) { assistant ->
                                TextButton(
                                    enabled = !showing.committing,
                                    onClick = {
                                        if (showing.committing) return@TextButton
                                        if (showing.fromPanel == null) {
                                            closeOverlay()
                                            actions.switchAssistant(assistant, this@AssistiveBallWindowController)
                                        } else {
                                            showing.committing = true
                                            scope.launch {
                                                // 等设置写好、拿到明确的会话再回面板；失败就回原来的会话
                                                val target = actions.switchAssistantForPanel(assistant)
                                                if (overlay !== showing) return@launch
                                                if (target != null) tracker.select(target)
                                                overlay = Overlay.Chat()
                                                render()
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                ) {
                                    Text(assistant.name.ifBlank { stringResource(assistantNameFallback(assistant.id)) })
                                }
                            }
                        }
                    }
                }
                null -> Unit
            }
        }
    }

    @Composable
    private fun Modifier.interceptDoubleTap(session: DoubleTapSession, view: View): Modifier {
        DisposableEffect(session, view) {
            fun cancel() {
                if (doubleTapSession === session) clearDoubleTapSession()
            }
            val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                if (!focused && session.tracker.isTracking) cancel()
            }
            val attachListener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit
                override fun onViewDetachedFromWindow(view: View) = cancel()
            }
            val observer = view.viewTreeObserver
            observer.addOnWindowFocusChangeListener(focusListener)
            view.addOnAttachStateChangeListener(attachListener)
            onDispose {
                view.removeOnAttachStateChangeListener(attachListener)
                (if (observer.isAlive) observer else view.viewTreeObserver).removeOnWindowFocusChangeListener(focusListener)
                cancel()
            }
        }

        fun liveAction() = if (hostGeneration == session.hostGeneration && foreground == session.menu.inApp) {
            profileFor(foreground).gestures.doubleTap
        } else null

        return onGloballyPositioned { session.coordinates = it }.pointerInput(session.menu) {
            val tracker = session.tracker
            awaitPointerEventScope {
                while (doubleTapSession === session) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (doubleTapSession !== session) break
                    val changes = event.changes
                    if (!tracker.isTracking) {
                        if (event.type != PointerEventType.Press) continue
                        val change = changes.firstOrNull { it.changedToDownIgnoreConsumed() }
                        val screen = change?.let { session.coordinates?.takeIf { coords -> coords.isAttached }?.localToScreen(it.position) }
                        if (change != null && !change.isConsumed && changes.count { it.pressed } == 1 &&
                            screen != null && screen.isSpecified && liveAction() != null &&
                            tracker.onDown(change.id.value, BallPoint(screen.x, screen.y), change.uptimeMillis)
                        ) {
                            changes.forEach { it.consume() }
                        } else clearDoubleTapSession()
                        continue
                    }

                    // Compose represents a cancelled stream as already-consumed pointer releases.
                    val cancelled = changes.any { it.isConsumed }
                    changes.forEach { it.consume() }
                    if (cancelled) {
                        clearDoubleTapSession()
                        continue
                    }
                    when (event.type) {
                        PointerEventType.Press -> tracker.onMultiTouch()
                        PointerEventType.Move, PointerEventType.Release -> {
                            val allReleased = changes.none { it.pressed }
                            val change = changes.firstOrNull { it.id.value == tracker.pointerId }
                                ?: if (allReleased) changes.first() else continue
                            val coordinates = session.coordinates?.takeIf { it.isAttached } ?: run {
                                if (allReleased) clearDoubleTapSession()
                                continue
                            }
                            val screen = coordinates.localToScreen(change.position)
                            if (!screen.isSpecified) {
                                clearDoubleTapSession()
                                continue
                            }
                            val point = BallPoint(screen.x, screen.y)
                            if (change.changedToUpIgnoreConsumed()) {
                                val fire = tracker.onUp(change.id.value, point, change.uptimeMillis, allReleased)
                                if (allReleased) clearDoubleTapSession()
                                if (fire) liveAction()?.let { action ->
                                    actions.execute(
                                        action,
                                        this@AssistiveBallWindowController,
                                        session.menu.inApp,
                                        doubleTap = AssistiveActionExecutor.DoubleTap(session.menu, session.frozenSelectionToken),
                                    )
                                }
                            } else tracker.onMove(change.id.value, point, change.uptimeMillis)
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    @Composable
    private fun InstructionPrompt(prompt: Overlay.InstructionPrompt, bounds: BallBounds) {
        val width = minOf(360f, bounds.width)
        val shape = MaterialTheme.shapes.large
        Surface(
            modifier = Modifier.absoluteOffset((bounds.center.x - width / 2).dp, bounds.top.dp)
                .width(width.dp).heightIn(max = minOf(380f, bounds.height).dp).amoledOutline(shape),
            shape = shape, shadowElevation = 8.dp, onClick = {},
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(if (prompt.input) R.string.assistive_instruction_input else R.string.assistive_instruction_pick_note),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (prompt.input) {
                    var text by remember { mutableStateOf("") }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                        minLines = 2,
                        maxLines = 5,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = ::closeOverlay) { Text(stringResource(R.string.cancel)) }
                        TextButton(onClick = { prompt.response.complete(text) }) { Text(stringResource(R.string.confirm)) }
                    }
                } else {
                    val notes by lazyNotes.value.observeAll().collectAsStateWithLifecycle(initialValue = null)
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        val loaded = notes
                        when {
                            loaded == null -> item { CircularProgressIndicator(Modifier.size(24.dp)) }
                            loaded.isEmpty() -> item { Text(stringResource(R.string.note_empty)) }
                            else -> items(loaded, key = { it.id }) { note ->
                                TextButton(onClick = { prompt.response.complete(note.id) }, modifier = Modifier.fillMaxWidth()) {
                                    Text(NoteTitle.display(note.content).ifBlank { stringResource(R.string.note_untitled) },
                                        modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                    }
                    TextButton(onClick = ::closeOverlay, modifier = Modifier.align(Alignment.End)) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        }
    }

    @Composable
    private fun ScreenshotPrivacyPrompt(consent: Overlay.ScreenshotPrivacyConsent, bounds: BallBounds) {
        val width = minOf(360f, bounds.width)
        val shape = MaterialTheme.shapes.large
        Surface(
            modifier = Modifier
                .absoluteOffset((bounds.center.x - width / 2).dp, bounds.top.dp)
                .width(width.dp)
                .heightIn(max = minOf(380f, bounds.height).dp)
                .amoledOutline(shape)
                .testTag("floating_screenshot_privacy_dialog"),
            shape = shape,
            shadowElevation = 8.dp,
            onClick = {},
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.screenshot_translate_privacy_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.screenshot_translate_privacy_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { consent.decision.complete(ScreenshotPrivacyDecision.CANCEL) },
                        modifier = Modifier.testTag("floating_screenshot_privacy_cancel"),
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                    TextButton(
                        onClick = { consent.decision.complete(ScreenshotPrivacyDecision.SWITCH_OFFLINE) },
                        modifier = Modifier.testTag("floating_screenshot_privacy_offline"),
                    ) {
                        Text(stringResource(R.string.screenshot_translate_switch_offline))
                    }
                    TextButton(
                        onClick = { consent.decision.complete(ScreenshotPrivacyDecision.ACCEPT) },
                        modifier = Modifier.testTag("floating_screenshot_privacy_accept"),
                    ) {
                        Text(stringResource(R.string.screenshot_translate_privacy_accept))
                    }
                }
            }
        }
    }

    private fun openChatContext(id: Uuid, messageId: Uuid? = null) {
        closeOverlay()
        actions.open(AssistiveRouteRequest.Chat(id, AssistiveChatCommand.Context(messageId)), this)
    }

    @Composable
    private fun ChatPanels(showing: Overlay.Chat, halfHeightDp: Float, fullHeightDp: Float) {
        val state by chatUi.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        val uiState = state?.takeIf { it.conversationId == targetChat } ?: return
        if (showing.fullText) {
            ChatFullTextPanel(
                state = uiState,
                maxHeight = fullHeightDp.dp,
                opacity = config.opacity,
                onBack = {
                    overlay = Overlay.Chat(fullText = false)
                    render()
                },
                onNewChat = { startNewPanelChat(uiState.assistantId) },
                onOpenContext = { messageId -> openChatContext(uiState.conversationId, messageId) },
                onDismiss = ::closeOverlay,
                onOpenConversation = {
                    closeOverlay()
                    actions.open(AssistiveRouteRequest.Chat(uiState.conversationId), this@AssistiveBallWindowController)
                },
                onReviewCodemode = { ref ->
                    val sha = ref.tool.metadataAs<me.rerere.ai.ui.CodemodeMetadata>()?.let {
                        it.scriptSha256 ?: it.pendingSnapshot?.scriptSha256
                    }
                    overlay = Overlay.CodemodeReview(
                        conversationId = uiState.conversationId,
                        messageId = ref.messageId,
                        partIndex = ref.partIndex,
                        scriptSha256 = sha,
                        fromFullText = true,
                    )
                    render()
                },
                scrollRequest = scrollRequest,
            )
        } else {
            ChatPanel(
                state = uiState,
                panelHeight = halfHeightDp.dp,
                opacity = config.opacity,
                onOpenFullText = {
                    hideOverlayKeyboard()
                    overlay = Overlay.Chat(fullText = true)
                    render()
                },
                onReviewCodemode = { ref ->
                    hideOverlayKeyboard()
                    val sha = ref.tool.metadataAs<me.rerere.ai.ui.CodemodeMetadata>()?.let {
                        it.scriptSha256 ?: it.pendingSnapshot?.scriptSha256
                    }
                    overlay = Overlay.CodemodeReview(
                        conversationId = uiState.conversationId,
                        messageId = ref.messageId,
                        partIndex = ref.partIndex,
                        scriptSha256 = sha,
                        fromFullText = false,
                    )
                    render()
                },
            )
        }
    }

    @Composable
    private fun CodemodeReviewOverlay(showing: Overlay.CodemodeReview, bounds: BallBounds) {
        val state by chatUi.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        val matchingRef = state?.takeIf { it.conversationId == showing.conversationId }?.pendingToolRefs?.firstOrNull {
            it.messageId == showing.messageId && it.partIndex == showing.partIndex
        }
        // 跨端（如 Web 或主 App 已处理完本张审批卡）安全自动退回悬浮聊，前提是已拿到同一会话的真实状态
        LaunchedEffect(state?.conversationId, matchingRef) {
            if (state != null && state?.conversationId == showing.conversationId && matchingRef == null) {
                overlay = Overlay.Chat(fullText = showing.fromFullText)
                render()
            }
        }
        val tool = matchingRef?.tool ?: return
        val cmMeta = remember(tool.metadata) { tool.metadataAs<me.rerere.ai.ui.CodemodeMetadata>() }
        val scriptCode = remember(tool.input) {
            me.rerere.rikkihub.ui.components.message.tools.extractCodemodeScriptCode(tool, tool.inputAsJson())
        }
        val triggered = cmMeta?.pendingSnapshot?.displayedGatedStableIds.orEmpty()
        val subagentTriggered = cmMeta?.pendingSnapshot?.displayedSubagentGatedStableIds.orEmpty()
        val dynamicAccess = cmMeta?.pendingSnapshot?.displayedDynamicAccess == true || cmMeta?.hasDynamicToolAccess == true
        val width = minOf(520f, bounds.width)
        val maxHeight = minOf(bounds.height * 0.85f, 620f)
        val shape = MaterialTheme.shapes.large
        val chatService = lazyChatService.value

        Surface(
            modifier = Modifier
                .absoluteOffset((bounds.center.x - width / 2).dp, bounds.top.dp)
                .width(width.dp)
                .heightIn(max = maxHeight.dp)
                .amoledOutline(shape),
            shape = shape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = 8.dp,
            onClick = {},
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.floating_codemode_review_title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            overlay = Overlay.Chat(fullText = showing.fromFullText)
                            render()
                        },
                    ) {
                        Text(stringResource(R.string.floating_codemode_back_to_chat))
                    }
                }
                if (triggered.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.codemode_pending_triggered_tools) + " " + triggered.joinToString(", "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (subagentTriggered.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.codemode_pending_subagent_tools) + " " + subagentTriggered.joinToString(", "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (dynamicAccess) {
                    Text(
                        text = stringResource(R.string.codemode_pending_dynamic_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 100.dp, max = 320.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp),
                    ) {
                        Text(
                            text = scriptCode.ifBlank { "// (empty)" },
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    // 悬浮窗内 1-tap 直接拒绝（usesKeyboard == false，不弹输入法）
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                chatService.handleToolApproval(
                                    conversationId = showing.conversationId,
                                    toolCallId = tool.decisionId,
                                    approved = false,
                                    messageId = showing.messageId,
                                    partIndex = showing.partIndex,
                                    expectedScriptSha256 = showing.scriptSha256,
                                )
                            }
                            overlay = Overlay.Chat(fullText = showing.fromFullText)
                            render()
                        },
                    ) {
                        Text(stringResource(R.string.codemode_action_deny))
                    }
                    Button(
                        onClick = {
                            runCatching {
                                chatService.handleToolApproval(
                                    conversationId = showing.conversationId,
                                    toolCallId = tool.decisionId,
                                    approved = true,
                                    messageId = showing.messageId,
                                    partIndex = showing.partIndex,
                                    expectedScriptSha256 = showing.scriptSha256,
                                )
                            }
                            overlay = Overlay.Chat(fullText = showing.fromFullText)
                            render()
                        },
                    ) {
                        Text(stringResource(R.string.codemode_action_approve))
                    }
                }
            }
        }
    }

    @Composable
    private fun ChatPanel(
        state: FloatingChatUiState,
        panelHeight: androidx.compose.ui.unit.Dp,
        opacity: Float,
        onOpenFullText: () -> Unit,
        onReviewCodemode: (me.rerere.rikkihub.data.model.PendingToolRef) -> Unit,
    ) {
        val chatService = lazyChatService.value
        val id = state.conversationId
        var pendingCommand by remember(id) { mutableStateOf<Job?>(null) }
        fun reportFailure(block: () -> Unit) {
            runCatching(block).onFailure { if (it !is AssistiveBindingException) chatService.addError(it, id) }
        }
        val displayedDraft = drafts[id]
        fun clearSent() {
            if (drafts[id] === displayedDraft) drafts.remove(id)
        }
        fun openCli(text: String, target: WorkspaceTarget) {
            closeOverlay()
            val command = AssistiveChatCommand.Cli(text, target, ::clearSent)
            actions.open(AssistiveRouteRequest.Chat(id, command), this)
        }
        val settings = LocalSettings.current
        val revision by chatService.chatModelChanges.collectAsStateWithLifecycle()
        val effort = remember(settings, state.modelId, revision, id) {
            if (chatService.assistiveModelOverrideId(id) != null) chatService.overrideEffort(id)
            else settings.chatEffort(state.assistantId?.let(settings::getAssistantById) ?: settings.getCurrentAssistant())
        }
        val activeModel = settings.findModelById(state.modelId)
        ChatFloatingPanel(
            state = state,
            recovery = {
                if (!state.isCliSession) {
                    CliQueueStatus(id.toString())
                    val error = state.error
                    val failure = error?.recoverableCause()
                    if (state.failed && error != null && failure is CliToolsUnavailableException) {
                        Text(stringResource(R.string.agy_tools_error, failure.toolCount), style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (failure.canSendWithoutTools) CliChoiceChip(stringResource(R.string.agy_plain_send), false, {
                                chatService.setPureTextWithoutTools(id, state.modelId)
                                reportFailure { chatService.retryChatRequest(error, ChatRequestRecovery(pureTextWithoutTools = true)) }
                            })
                            CliChoiceChip(stringResource(R.string.agy_change), false, {
                                overlay = Overlay.Models(ModelPickerTarget.Chat(id, state.assistantId), state.modelName, state.modelId)
                                render()
                            })
                        }
                    }
                }
            },
            panelHeight = panelHeight,
            opacity = opacity,
            onDismiss = ::closeOverlay,
            onNewChat = { startNewPanelChat(state.assistantId) },
            onOpenContext = { openChatContext(id) },
            onOpenConversation = {
                closeOverlay()
                actions.open(AssistiveRouteRequest.Chat(id), this)
            },
            onOpenFullText = onOpenFullText,
            onToolApproval = { tool, approved, messageId, partIndex ->
                reportFailure {
                    chatService.handleToolApproval(id, tool, approved, messageId = messageId, partIndex = partIndex)
                }
            },
            onReviewCodemode = onReviewCodemode,
            onStop = {
                if (state.compressing && state.isCliSession) chatService.cancelCompression(id)
                else scope.launch { chatService.stopGeneration(id) }
            },
            onSend = send@{ text ->
                if (state.sendBlockedReason != null) {
                    Toast.makeText(app, state.sendBlockedReason, Toast.LENGTH_SHORT).show()
                    return@send false
                }
                val target = state.workspaceTarget
                if (target == null || WorkspaceSelection.pendingFor(target, id) != null) {
                    Toast.makeText(app, R.string.workspace_binding_busy, Toast.LENGTH_SHORT).show()
                    return@send false
                }
                if (displayedDraft == null || drafts[id] !== displayedDraft || displayedDraft.submitting) return@send false
                val input = if (state.isCliSession) CliInput.parse(text) else CliInput.Prompt
                val chat = chatService.getConversationFlow(id).value
                val compact = target.cliAgentId == CliAgent.AGY && CliInput.slashName(text) == "compact"
                if (input == CliInput.Prompt && !compact) {
                    val admission = runCatching {
                        chatService.sendMessage(
                            id, listOf(UIMessagePart.Text(text)), expectedWorkspace = target, messageId = Uuid.random(),
                        )
                    }.getOrElse {
                        if (it !is AssistiveBindingException) chatService.addError(it, id)
                        return@send false
                    } ?: return@send true
                    displayedDraft.submitting = true
                    scope.launch {
                        try {
                            admission.await()
                            clearSent()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            chatService.addError(e, id)
                        } finally {
                            displayedDraft.submitting = false
                        }
                    }
                    return@send false
                }
                if (input is CliInput.LocalCommand && input.local != CliInput.Local.RESTART ||
                    compact && (!CliInput.isBareCompact(text) || settingsStore.settingsFlow.value.compression.resolvedFor(chat.compression).reviewBeforeApply)
                ) {
                    openCli(text, target)
                    return@send false
                }
                if (state.generating || state.compressing || pendingCommand?.isActive == true) {
                    Toast.makeText(app, R.string.floating_chat_cli_cmd_busy, Toast.LENGTH_SHORT).show()
                    return@send false
                }
                pendingCommand = scope.launch {
                    try {
                        when (input) {
                            is CliInput.Shell -> chatService.runCliShellCommand(id, input.command, expectedWorkspace = target)
                            is CliInput.LocalCommand -> chatService.restartCliSession(id)
                            CliInput.Prompt -> chatService.startCliCompact(
                                id, CompressOrigin.APP, expectedRevision = state.conversationRevision, expectedWorkspace = target,
                            )
                        }
                        clearSent()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (error is CompressRejectedException && (error.code == CompressErrorCodes.CLI_APP_SUMMARY_REQUIRED ||
                                error.code == CompressErrorCodes.CLI_MULTIPLE_REQUESTS)
                        ) {
                            openCli(text, target)
                        } else {
                            chatService.addError(error, id)
                        }
                    }
                }
                // A command clears its own draft only after the operation or target screen accepts it.
                false
            },
            onResumeQueue = {
                if (state.sendBlockedReason != null) {
                    Toast.makeText(app, state.sendBlockedReason, Toast.LENGTH_SHORT).show()
                } else {
                    reportFailure { chatService.resumeMessageQueue(id) }
                }
            },
            pickers = FloatingPanelPickers(
                locked = config.panelLocked,
                onToggleLock = ::toggleLock,
                assistantName = state.assistantName.ifBlank { stringResource(assistantNameFallback(state.assistantId)) },
                onPickAssistant = {
                    hideOverlayKeyboard()
                    overlay = Overlay.Assistants(fromPanel = id)
                    render()
                },
                modelName = activeModel?.selectionLabel(settings.providers, effort)?.let {
                    if (chatService.pureTextModel(id) == state.modelId) it + " · " + stringResource(R.string.agy_plain) else it
                } ?: state.modelName.ifBlank { stringResource(R.string.floating_models_title) },
                onPickModel = if (state.isCliSession) null else {
                    {
                        hideOverlayKeyboard()
                        overlay = Overlay.Models(
                            target = ModelPickerTarget.Chat(id, state.assistantId),
                            current = state.modelName,
                            currentModelId = state.modelId,
                        )
                        render()
                    }
                },
            ),
            scrollRequest = scrollRequest,
            draft = displayedDraft?.text.orEmpty(),
            onDraftChange = { if (it.isEmpty()) drafts.remove(id) else drafts[id] = FloatingDraft(it) },
            inputGate = if (overlay.passesOutsideTouches()) FloatingInputGate(
                editable = panelEditing == PanelEditing.ACTIVE,
                focusNow = panelEditing == PanelEditing.ACTIVE,
                onRequest = ::requestEditing,
                onEnd = ::stopEditing,
            ) else null,
        )
    }

    @Composable
    private fun TranslatePanel(showing: Overlay.Translate, panelHeightDp: Float) {
        val settings = LocalSettings.current
        val targetLanguage = remember(settings.translateTargetLanguage) {
            Locale.forLanguageTag(settings.translateTargetLanguage)
        }
        val model = settings.translationModel()
        val modelName = model?.selectionLabel(settings.providers, settings.translateCliEffort)
            ?: stringResource(R.string.floating_models_title)
        TranslateFloatingPanel(
            session = showing.session,
            panelHeight = panelHeightDp.dp,
            opacity = config.opacity,
            locked = config.panelLocked,
            targetLanguage = targetLanguage,
            modelName = modelName,
            hasModel = model != null,
            previousResult = showing.session.isPreviousResult(settings),
            onToggleLock = ::toggleLock,
            onPickLanguage = {
                hideOverlayKeyboard()
                showing.session.clearComposition()
                overlay = Overlay.TranslateLanguages(returnTo = showing, current = targetLanguage)
                render()
            },
            onPickModel = {
                hideOverlayKeyboard()
                showing.session.clearComposition()
                overlay = Overlay.Models(
                    target = ModelPickerTarget.Translate(returnTo = showing),
                    current = modelName,
                    currentModelId = settings.translateModeId,
                )
                render()
            },
            onPaste = { pasteIntoTranslate(showing) },
            onDismiss = ::closeOverlay,
            onScreenshotTranslate = { startScreenshotTranslate() },
            onOpenTranslateSettings = {
                closeOverlay()
                actions.open(AssistiveRouteRequest.Open(Screen.SettingTranslate), this)
            },
            onSwitchToVisionMode = {
                scope.launch {
                    if (settingsStore.tryUpdate { it.copy(screenshotOcrMode = ScreenshotOcrMode.VISION_MODEL) }) startScreenshotTranslate()
                    else Toast.makeText(app, R.string.floating_translate_settings_save_failed, Toast.LENGTH_SHORT).show()
                }
            },
            onPickVision = {
                hideOverlayKeyboard()
                overlay = Overlay.Models(ModelPickerTarget.Translate(showing, vision = true), "",
                    settings.translateVisionModelId ?: settings.translateModeId)
                render()
            },
            onSwitchToOfflineMode = {
                if (settings.providers.cliFor(settings.translateVisionModelId ?: settings.translateModeId) != null) {
                    startScreenshotTranslate(ScreenshotOcrMode.OFFLINE_PADDLE)
                } else scope.launch {
                    if (settingsStore.tryUpdate { it.copy(screenshotOcrMode = ScreenshotOcrMode.OFFLINE_PADDLE) }) startScreenshotTranslate()
                    else Toast.makeText(app, R.string.floating_translate_settings_save_failed, Toast.LENGTH_SHORT).show()
                }
            },
            inputGate = if (overlay.passesOutsideTouches()) FloatingInputGate(
                editable = panelEditing == PanelEditing.ACTIVE,
                focusNow = panelEditing == PanelEditing.ACTIVE,
                onRequest = ::requestEditing,
                onEnd = ::stopEditing,
            ) else null,
        )
    }

    /** 悬浮翻译面板的目标语言列表，选完回到原翻译会话（不中断进行中的翻译） */
    @Composable
    private fun TranslateLanguagePicker(showing: Overlay.TranslateLanguages, bounds: BallBounds) {
        val shape = RoundedCornerShape(18.dp)
        val width = minOf(320f, bounds.width)
        val currentTag = showing.current.toLanguageTag()
        Surface(
            modifier = Modifier.absoluteOffset((bounds.center.x - width / 2).dp, bounds.top.dp)
                .width(width.dp).heightIn(max = bounds.height.dp).amoledOutline(shape),
            shape = shape, shadowElevation = 8.dp, onClick = {},
        ) {
            LazyColumn(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(TranslationLanguages, key = { it.toLanguageTag() }) { language ->
                    val selected = language.toLanguageTag().equals(currentTag, ignoreCase = true)
                    TextButton(
                        enabled = !showing.committing,
                        onClick = { selectTranslateLanguage(showing, language) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text(
                            translationLanguageName(language),
                            fontWeight = if (selected) FontWeight.Bold else null,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    private fun selectTranslateLanguage(showing: Overlay.TranslateLanguages, language: Locale) {
        if (showing.committing) return
        showing.committing = true
        scope.launch {
            val ok = settingsStore.tryUpdate { it.copy(translateTargetLanguage = language.toLanguageTag()) }
            if (overlay !== showing) return@launch
            if (ok) {
                overlay = showing.returnTo
                render()
            } else {
                showing.committing = false
                Toast.makeText(app, R.string.floating_translate_settings_save_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 面板上的模型列表：已启用提供商里的聊天模型，按提供商分组；选完回到面板 */
    @Composable
    private fun ModelPicker(showing: Overlay.Models, bounds: BallBounds) {
        val settings = LocalSettings.current
        val target = showing.target
        val forTranslation = target is ModelPickerTarget.Translate
        val vision = (target as? ModelPickerTarget.Translate)?.vision == true
        val effort = when (target) {
            is ModelPickerTarget.Translate -> if (vision && settings.translateVisionModelId != null)
                settings.translateVisionCliEffort else settings.translateCliEffort
            is ModelPickerTarget.Chat -> with(lazyChatService.value) {
                if (assistiveModelOverrideId(target.conversationId) != null) overrideEffort(target.conversationId)
                else settings.chatEffort(target.assistantId?.let(settings::getAssistantById) ?: settings.getCurrentAssistant())
            }
        }
        fun accepts(model: Model, provider: ProviderSetting) = when {
            vision -> model.supportsScreenshotVision(provider)
            forTranslation -> model.supportsTextTranslation(provider)
            else -> model.type == ModelType.CHAT
        }
        val providers = settings.providers.selectableFor(ModelType.CHAT, ::accepts)
        val shape = RoundedCornerShape(18.dp)
        val width = minOf(320f, bounds.width)
        Surface(
            modifier = Modifier.absoluteOffset((bounds.center.x - width / 2).dp, bounds.top.dp)
                .width(width.dp).heightIn(max = bounds.height.dp).amoledOutline(shape),
            shape = shape, shadowElevation = 8.dp, onClick = {},
        ) {
            LazyColumn(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (providers.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            stringResource(R.string.floating_translate_no_models),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
                providers.forEach { provider ->
                    item(key = "p" + provider.id) {
                        Text(
                            provider.name,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 2.dp),
                        )
                    }
                    val cli = provider as? ProviderSetting.AntigravityCli
                    if (cli != null) item(key = "cli-status") {
                        Text(stringResource(R.string.agy_local), style = MaterialTheme.typography.labelSmall)
                        if (cli.models.isEmpty() || cli.refreshError != null || cli.needsBinding) {
                            val runtime = cliRuntime()
                            val busy by runtime.refreshing.collectAsStateWithLifecycle()
                            LaunchedEffect(runtime) {
                                runCatching { runtime.ensureCatalogIfNeeded() }
                            }
                            CliChoiceChip(stringResource(if (busy) R.string.agy_loading else R.string.agy_configure), false, {
                                actions.open(AssistiveRouteRequest.Open(Screen.SettingProviderDetail(cli.id.toString())), this@AssistiveBallWindowController)
                            }, enabled = !busy)
                            if (!busy) CliChoiceChip(stringResource(R.string.agy_check_again), false, {
                                scope.launch { runCatching { runtime.refresh(cli.hostId) } }
                            })
                        }
                    }
                    val models = provider.models.filter { accepts(it, provider) || cli != null }
                    items(models, key = { it.id.toString() }) { model ->
                        val name = model.displayName.ifBlank { model.modelId }
                        val selected = if (showing.currentModelId != null) model.id == showing.currentModelId
                        else name == showing.current
                        val reason = cli?.issue(model.modelId, null) ?: R.string.agy_text.takeUnless { accepts(model, provider) }
                        TextButton(
                            enabled = !showing.committing,
                            onClick = {
                                if (reason != null) Toast.makeText(app, reason, Toast.LENGTH_SHORT).show()
                                else selectPanelModel(showing, model.id, effort.takeIf { selected })
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Text(
                                if (reason == null) name else "$name · " + stringResource(reason),
                                fontWeight = if (selected) FontWeight.Bold else null,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (reason == null && cli != null) {
                            CliEfforts(cli.catalog[model.modelId], effort, selected) { selectPanelModel(showing, model.id, it) }
                        }
                    }
                }
            }
        }
    }

    /** 聊天面板按会话绑定/助手默认值改模型；翻译面板改全局翻译模型 translateModeId */
    private fun selectPanelModel(showing: Overlay.Models, modelId: Uuid, effort: String?) {
        if (showing.committing) return
        showing.committing = true
        when (val target = showing.target) {
            is ModelPickerTarget.Chat -> {
                val chatService = lazyChatService.value
                if (modelId != showing.currentModelId) chatService.setPureTextWithoutTools(target.conversationId, null)
                if (chatService.assistiveModelOverrideId(target.conversationId) != null) {
                    chatService.rebindAssistiveModel(target.conversationId, modelId, effort)
                    overlay = Overlay.Chat()
                    render()
                } else if (target.assistantId != null) scope.launch {
                    val ok = settingsStore.tryUpdate { it.withAssistantModel(target.assistantId, modelId, effort) }
                    if (overlay !== showing) return@launch
                    if (ok) {
                        overlay = Overlay.Chat()
                        render()
                    } else {
                        showing.committing = false
                        Toast.makeText(app, R.string.floating_translate_settings_save_failed, Toast.LENGTH_SHORT).show()
                    }
                } else {
                    overlay = Overlay.Chat()
                    render()
                }
            }
            is ModelPickerTarget.Translate -> scope.launch {
                val ok = settingsStore.tryUpdate {
                    if (target.vision) it.copy(translateVisionModelId = modelId, translateVisionCliEffort = effort)
                    else it.copy(translateModeId = modelId, translateCliEffort = effort)
                }
                if (overlay !== showing) return@launch
                if (ok && target.vision) {
                    startScreenshotTranslate(ScreenshotOcrMode.VISION_MODEL)
                } else if (ok) {
                    overlay = target.returnTo
                    render()
                } else {
                    showing.committing = false
                    Toast.makeText(app, R.string.floating_translate_settings_save_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun chatState(id: Uuid) = flow {
        val service = lazyChatService.value
        service.addConversationReference(id)
        try {
            kotlinx.coroutines.coroutineScope {
                launch { runCatching { service.prepareChat(id) } }
                emitAll(observeChatState(id))
            }
        } finally {
            service.removeConversationReference(id)
        }
    }

    private fun observeChatState(id: Uuid): kotlinx.coroutines.flow.Flow<me.rerere.rikkihub.ui.floating.FloatingChatUiState> = with(lazyChatService.value) {
        val messageCache = me.rerere.rikkihub.ui.floating.FloatingMessageItemCache()
        val remoteFlow = combine(getConversationFlow(id), settingsStore.settingsFlow) { conversation, settings ->
            conversation.effectivePrimaryWorkspaceId(settings)
        }.distinctUntilChanged().flatMapLatest { wsId -> observeWorkspaceRemote(wsId) }
        val sharedCliFlow = settingsStore.settingsFlow
            .map { it.sharedCliWorkspaceId }
            .distinctUntilChanged()
            .flatMapLatest { settingVal ->
                val repo = org.koin.java.KoinJavaComponent.getKoin().get<me.rerere.rikkihub.data.repository.WorkspaceRepository>()
                val rtFlow = repo.sharedRuntimeManager()?.sharedRuntimeState ?: flowOf(null)
                combine(repo.listFlow(), rtFlow) { _, _ -> repo.resolveSharedCliWorkspaceId(settingVal) != null }
            }
            .distinctUntilChanged()
        val source = combine(getConversationFlow(id), getReplyMessageIdFlow(id), settingsStore.settingsFlow, remoteFlow, sharedCliFlow) { conversation, reply, settings, isRemote, sharedAvailable ->
            listOf(conversation, reply, settings, isRemote, sharedAvailable)
        }
        val activity = combine(
            generation.map { id in it.generating }.distinctUntilChanged(),
            compressStateFlow(id).map { it?.status == CompressStatus.RUNNING },
            needChatMessages,
            ::Triple,
        )
        combine(source, activity, getProcessingStatusFlow(id), getMessageQueueFlow(id), error) {
                src, (generating, compressing, includeMessages), status, queue, failure ->
            val conversation = src[0] as me.rerere.rikkihub.data.model.Conversation
            val reply = src[1] as Uuid?
            val settings = src[2] as me.rerere.rikkihub.data.datastore.Settings
            val isRemoteWorkspace = src[3] as Boolean
            val sharedCliAvailable = src[4] as Boolean
            val previewReply = reply ?: if (!generating) {
                conversation.currentMessages.lastOrNull { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }?.id
            } else null
            val overrideId = assistiveModelOverrideId(id)
            val blocked = if (conversation.cliSession == null && overrideId != null) {
                if (settings.assistiveChatModel(overrideId) == null) app.getString(R.string.assistive_instruction_model_missing)
                else null
            } else {
                resolveSendBlockedReason(
                    conversation = conversation,
                    settings = settings,
                    noModelMessage = app.getString(R.string.chat_page_voice_select_model),
                    noWorkspaceMessage = app.getString(R.string.cli_error_no_workspace),
                    noAgentMessage = app.getString(R.string.cli_error_agent_missing),
                    isRemoteWorkspace = isRemoteWorkspace,
                    remoteWorkspaceMessage = app.getString(R.string.cli_error_remote_workspace),
                    sharedCliAvailable = sharedCliAvailable,
                    lockedEmptyWorkspaceMessage = app.getString(R.string.cli_error_workspace_locked_empty),
                )
            }
            val resolvedModel = if (conversation.cliSession == null) {
                overrideId?.let { settings.assistiveChatModel(it) }
                    ?: settings.findModelById(settings.getAssistantById(conversation.assistantId)?.chatModelId ?: settings.chatModelId)
            } else null
            buildFloatingChatUiState(
                conversation,
                previewReply,
                generating,
                compressing,
                status,
                queue,
                failure?.takeIf { it.conversationId == id },
                blocked,
                includeMessages = includeMessages,
                messageCache = messageCache,
            ).copy(
                workspaceTarget = workspaceView(conversation, settings).workspaceTarget(settings),
                conversationRevision = conversation.revision,
                assistantId = conversation.assistantId,
                assistantName = settings.getAssistantById(conversation.assistantId)?.name.orEmpty(),
                modelId = resolvedModel?.id,
                modelName = conversation.cliSession?.let { cli -> CliAgent.find(settings, cli.agentId)?.name ?: cli.agentId }
                    ?: resolvedModel?.let { it.displayName.ifBlank { it.modelId } }.orEmpty(),
            )
        }.flowOn(Dispatchers.Default)
    }

    private fun positionAutoBar(region: RegionRect?) {
        val control = autoTranslateBar ?: return
        val barW = (control.contentView?.width?.takeIf { it > 0 } ?: (210f * density).roundToInt()).toFloat()
        val barH = (control.contentView?.height?.takeIf { it > 0 } ?: (42f * density).roundToInt()).toFloat()
        val margin = 8f * density
        val minX = safeBounds.left + margin
        val maxX = (safeBounds.right - barW - margin).coerceAtLeast(minX)
        val minY = safeBounds.top + margin
        val maxY = (safeBounds.bottom - barH - margin).coerceAtLeast(minY)

        if (autoBarAnchoredRegion != region) {
            autoBarAnchoredRegion = region
            draggedAutoBarPos = null
        }
        // The pause message can make the bar taller. Recompute its anchor after layout.
        val dragged = draggedAutoBarPos
        val clamped = when {
            dragged != null -> BallPoint(dragged.x.coerceIn(minX, maxX), dragged.y.coerceIn(minY, maxY))
            region != null -> {
                val aboveY = region.top - barH - margin
                val belowY = region.bottom + margin
                val chosenY = when {
                    aboveY >= minY -> aboveY
                    belowY <= maxY -> belowY
                    else -> minY
                }
                val chosenX = (region.right - barW).coerceIn(minX, maxX)
                BallPoint(chosenX, chosenY.coerceIn(minY, maxY))
            }
            else -> BallPoint(maxX, minY)
        }
        if (dragged != null) draggedAutoBarPos = clamped
        val cur = control.position
        if (kotlin.math.abs(cur.x - clamped.x) > 1f || kotlin.math.abs(cur.y - clamped.y) > 1f) {
            control.moveTo(clamped.x, clamped.y, animate = false)
        }
    }

    private fun dragAutoBarBy(dx: Float, dy: Float) {
        val control = autoTranslateBar ?: return
        val barW = (control.contentView?.width?.takeIf { it > 0 } ?: (210f * density).roundToInt()).toFloat()
        val barH = (control.contentView?.height?.takeIf { it > 0 } ?: (42f * density).roundToInt()).toFloat()
        val margin = 4f * density
        val minX = safeBounds.left + margin
        val maxX = (safeBounds.right - barW - margin).coerceAtLeast(minX)
        val minY = safeBounds.top + margin
        val maxY = (safeBounds.bottom - barH - margin).coerceAtLeast(minY)
        val cur = draggedAutoBarPos ?: BallPoint(control.position.x, control.position.y)
        val next = BallPoint((cur.x + dx).coerceIn(minX, maxX), (cur.y + dy).coerceIn(minY, maxY))
        draggedAutoBarPos = next
        control.moveTo(next.x, next.y, animate = false)
    }

    private fun createAutoTranslateHostBridge(): AutoTranslateHostBridge = object : AutoTranslateHostBridge {
        override fun getDisplayInfo(): HostDisplayInfo {
            val wm = app.getSystemService(WindowManager::class.java)
            val dm = app.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val displayId = overlayWindow?.contentView?.display?.displayId
                ?: ball?.contentView?.display?.displayId
                ?: display?.displayId
                ?: Display.DEFAULT_DISPLAY
            val rotation = display?.rotation ?: Surface.ROTATION_0
            val (w, h, barRects) = if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val metrics = wm.currentWindowMetrics
                val b = metrics.bounds
                val sysInsets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout(),
                )
                val bars = buildList {
                    if (sysInsets.top > 0) add(RegionRect(0, 0, b.width(), sysInsets.top))
                    if (sysInsets.bottom > 0) add(RegionRect(0, b.height() - sysInsets.bottom, b.width(), b.height()))
                    if (sysInsets.left > 0) add(RegionRect(0, 0, sysInsets.left, b.height()))
                    if (sysInsets.right > 0) add(RegionRect(b.width() - sysInsets.right, 0, b.width(), b.height()))
                }
                Triple(b.width(), b.height(), bars)
            } else {
                val dmMetrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm?.defaultDisplay?.getRealMetrics(dmMetrics)
                val dw = if (dmMetrics.widthPixels > 0) dmMetrics.widthPixels else app.resources.displayMetrics.widthPixels
                val dh = if (dmMetrics.heightPixels > 0) dmMetrics.heightPixels else app.resources.displayMetrics.heightPixels
                val bars = buildList {
                    if (safeBounds.top > 0f) add(RegionRect(0, 0, dw, safeBounds.top.roundToInt()))
                    if (safeBounds.bottom > 0f && safeBounds.bottom < dh) {
                        add(RegionRect(0, safeBounds.bottom.roundToInt(), dw, dh))
                    }
                }
                Triple(dw, dh, bars)
            }
            return HostDisplayInfo(
                displayId = displayId,
                width = w,
                height = h,
                rotation = rotation,
                systemBarRects = barRects,
            )
        }

        override fun getOwnOverlayRects(): List<RegionRect> {
            val out = ArrayList<RegionRect>()
            fun collect(ctrl: FxControl?) {
                val v = ctrl?.contentView ?: return
                if (!ctrl.isShowing || !v.isAttachedToWindow || v.width <= 0 || v.height <= 0) return
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                out.add(RegionRect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height))
            }
            collect(ball)
            collect(strip)
            collect(overlayWindow)
            collect(autoTranslateBar)
            return out
        }

        override fun openRegionSelector(initialRegion: RegionRect?) {
            hideOverlayKeyboard()
            overlay = Overlay.AutoTranslateSelectRegion(initialRegion)
            render()
        }

        override fun closeSelectionOverlay() {
            if (overlay is Overlay.AutoTranslateSelectRegion) {
                overlay = null
                render()
            }
        }

        override fun openFullTextOverlay() {
            hideOverlayKeyboard()
            overlay = Overlay.AutoTranslateFullText
            render()
        }

        override fun closeFullTextOverlay() {
            if (overlay is Overlay.AutoTranslateFullText) {
                overlay = null
                render()
            }
        }

        override suspend fun requestVisionPrivacyConsent(): AutoTranslatePrivacyChoice {
            val consent = Overlay.ScreenshotPrivacyConsent(requestId = -1L)
            overlay = consent
            render()
            val decision = consent.decision.await()
            if (overlay === consent) {
                overlay = null
                render()
            }
            return when (decision) {
                ScreenshotPrivacyDecision.ACCEPT -> AutoTranslatePrivacyChoice.ACCEPT
                ScreenshotPrivacyDecision.SWITCH_OFFLINE -> AutoTranslatePrivacyChoice.SWITCH_OFFLINE
                ScreenshotPrivacyDecision.CANCEL -> AutoTranslatePrivacyChoice.CANCEL
            }
        }

        override suspend fun showGuidance(kind: AutoTranslateGuidanceKind): AutoTranslateGuidanceChoice {
            val dialog = Overlay.AutoTranslateGuidance(kind)
            overlay = dialog
            render()
            val choice = dialog.decision.await()
            if (overlay === dialog) {
                overlay = null
                render()
            }
            return choice
        }

        override suspend fun hideAssistiveUiForCapture(): Boolean {
            autoCaptureHiding = true
            render()
            val synced = withTimeoutOrNull(1_000L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val choreographer = Choreographer.getInstance()
                    choreographer.postFrameCallback {
                        choreographer.postFrameCallback {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
            }
            if (synced == null) return false
            delay(65L)
            return true
        }

        override fun restoreAssistiveUiAfterCapture() {
            autoCaptureHiding = false
            render()
        }

        override fun openTranslateSettings() {
            closeOverlay()
            actions.open(AssistiveRouteRequest.Open(Screen.SettingTranslate), this@AssistiveBallWindowController)
        }
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}

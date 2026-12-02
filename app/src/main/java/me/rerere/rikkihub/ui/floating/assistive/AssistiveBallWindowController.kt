package me.rerere.rikkihub.ui.floating.assistive

import android.app.Activity
import android.app.AppOpsManager
import android.app.Application
import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.OnBackPressedCallback
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInteropFilter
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.petterp.floatingx.app.AppAttachTarget
import com.petterp.floatingx.app.appHost
import com.petterp.floatingx.compose.compose
import com.petterp.floatingx.core.FloatingX
import com.petterp.floatingx.core.FxControl
import com.petterp.floatingx.core.gesture.FxDrag
import com.petterp.floatingx.core.gesture.FxGesture
import com.petterp.floatingx.core.layout.FxAdsorb
import com.petterp.floatingx.core.layout.FxGravity
import com.petterp.floatingx.system.container.FxWindowContainer
import com.petterp.floatingx.system.permission.FxPermissionStrategy
import com.petterp.floatingx.system.systemHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.assistive.AssistiveAutoHidePage
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.assistive.AssistiveMenuEntry
import me.rerere.rikkihub.data.assistive.AssistiveProfile
import me.rerere.rikkihub.data.assistive.assistiveChatModel
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.data.repository.NoteRepository
import me.rerere.rikkihub.data.repository.NoteTitle
import me.rerere.rikkihub.ui.pages.notes.NoteEditorState
import me.rerere.rikkihub.ui.pages.notes.NotePanel
import me.rerere.rikkihub.ui.pages.notes.NotePaste
import me.rerere.rikkihub.service.AssistiveBindingException
import me.rerere.rikkihub.service.AssistiveChatActivity
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.CompressStatus
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.floating.ChatFloatingPanel
import me.rerere.rikkihub.ui.floating.ChatFloatingStrip
import me.rerere.rikkihub.ui.floating.ChatFullTextPanel
import me.rerere.rikkihub.ui.floating.FloatingChatUiState
import me.rerere.rikkihub.ui.floating.LauncherIcon
import me.rerere.rikkihub.ui.floating.buildFloatingChatUiState
import me.rerere.rikkihub.ui.floating.resolveSendBlockedReason
import me.rerere.rikkihub.ui.floating.turnError
import me.rerere.rikkihub.ui.pages.chat.cli.CliInput
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.rikkihub.ui.theme.amoledOutline
import kotlin.uuid.Uuid

internal const val ASSISTIVE_BALL_TAG = "assistive_ball"
internal const val ASSISTIVE_STRIP_TAG = "assistive_strip"
internal const val ASSISTIVE_OVERLAY_TAG = "assistive_overlay"

internal class AssistiveBallWindowController(
    private val app: Application,
    private val scope: AppScope,
    private val settingsStore: SettingsStore,
    private val privilegeLocal: PrivilegeLocalStore,
    private val lazyChatService: Lazy<ChatService>,
    internal val tracker: AssistiveChatTargetTracker,
    private val actions: AssistiveActionExecutor,
    private val lazyNotes: Lazy<NoteRepository>,
) : Application.ActivityLifecycleCallbacks {
    private enum class Host { SYSTEM, APP }
    private enum class Edge { LEFT, RIGHT }
    private sealed interface Overlay {
        data class Menu(val profile: AssistiveProfile, val inApp: Boolean, val folder: AssistiveMenuEntry.Folder? = null) : Overlay
        data class Chat(val fullText: Boolean = false) : Overlay
        data object Assistants : Overlay
        data class Notes(val editor: NoteEditorState? = null) : Overlay
        data class InstructionPrompt(val input: Boolean, val response: CompletableDeferred<String?> = CompletableDeferred()) : Overlay
    }

    private data class NoteChatTarget(val activity: RouteActivity, val conversationId: Uuid)

    private fun Overlay?.usesKeyboard() =
        this is Overlay.Chat || this is Overlay.Notes || this is Overlay.InstructionPrompt && input

    private var noteChatTarget by mutableStateOf<NoteChatTarget?>(null)

    private fun updateNoteChatTarget() {
        val activity = resumedActivity
        val screen = activity?.assistiveScreen as? Screen.Chat
        noteChatTarget = if (activity != null && screen != null) NoteChatTarget(activity, Uuid.parse(screen.id)) else null
    }

    private val positions = app.getSharedPreferences("assistive_ball_pos", Application.MODE_PRIVATE)
    private var edge = if (positions.getString("edge", "right") == "left") Edge.LEFT else Edge.RIGHT
    private var restingY = positions.getFloat("yFraction", 0.62f).coerceIn(0f, 1f)
    private var host: Host? = null
    private var appHostActivity: RouteActivity? = null
    private var ball: FxControl? = null
    private var strip: FxControl? = null
    private var overlayWindow: FxControl? = null
    private var rejectedSystemHost = false
    private var backgroundMountAuthorized = false
    private var hasShownInActivity = false
    private var captureInProgress = false
    private val started = linkedSetOf<RouteActivity>()
    private val resumed = linkedSetOf<RouteActivity>()
    val resumedActivity: RouteActivity? get() = resumed.lastOrNull()
    private val visibleActivity: RouteActivity? get() = resumedActivity ?: started.lastOrNull()
    private val foreground get() = visibleActivity != null

    private var overlayState by mutableStateOf<Overlay?>(null)
    private var overlay: Overlay?
        get() = overlayState
        set(value) {
            val previous = overlayState
            overlayState = value
            if (previous is Overlay.InstructionPrompt && previous !== value) previous.response.complete(null)
        }
    private val clipboardFocus = Mutex()
    private var hostGeneration = 0
    private var ballCenter by mutableStateOf(BallPoint.Zero)
    private var safeBounds by mutableStateOf(BallBounds(0f, 0f, 0f, 0f))
    private var windowOrigin by mutableStateOf(BallPoint.Zero)
    private var restingBounds by mutableStateOf<BallBounds?>(null)
    private var lastBallPlacement: BallPoint? = null
    private var lastStripPlacement: BallPoint? = null
    private var config by mutableStateOf(AssistiveBallConfig())
    private var hideHalf = false
    private var fingerDown = false
    private var dragging = false
    private data class GestureContext(val generation: Int, val inApp: Boolean, val profile: AssistiveProfile)
    private var gestureContext: GestureContext? = null
    private var pointerId: Int? = null
    private var gestureStart = BallPoint.Zero
    private var draggedTo: BallPoint? = null
    private var gestureTimer: Job? = null
    private var tuckTimer: Job? = null
    private var recognizer: BallGestureRecognizer? = null
    private var backCallback: OnBackPressedCallback? = null
    private var backOwner: RouteActivity? = null
    private var scrollRequest by mutableStateOf(0)
    private val drafts = mutableStateMapOf<Uuid, String>()
    private val displayChatContent = MutableStateFlow(false)
    private val needChatMessages = MutableStateFlow(false)
    private val enabled = MutableStateFlow(false)
    private val generation = MutableStateFlow(AssistiveChatActivity())
    val chatActivity get() = generation.value
    val isChatPanelOpen get() = overlay is Overlay.Chat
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

    init {
        app.registerActivityLifecycleCallbacks(this)
        app.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) = scheduleRender()
            override fun onLowMemory() = Unit
        })
        val ops = app.getSystemService(AppOpsManager::class.java)
        runCatching {
            ops?.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, app.packageName) { _, name ->
                if (name == app.packageName) {
                    rejectedSystemHost = false
                    scheduleRender()
                }
            }
        }
        scope.launch {
            combine(settingsStore.settingsFlow.map { it.assistiveBall }, privilegeLocal.state) { config, local ->
                if (local.userStoppedAssistiveBall) config.copy(enabled = false) else config
            }.distinctUntilChanged().collect { next ->
                val changed = next != config
                config = next
                enabled.value = next.enabled
                if (changed) wakeBall()
                if (!next.enabled) {
                    backgroundMountAuthorized = false
                    tracker.clear()
                }
                render()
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
        host == Host.SYSTEM && sequenceOf(ball, strip, overlayWindow).filterNotNull().any { control ->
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

        val hiddenByPage = hidesOnCurrentPage()
        if (hiddenByPage && overlay != null) {
            flushNotes()
            overlay = null
            tracker.update(chatActivity, foreground, panelOpen = false)
        }
        val expanded = overlay != null && !hiddenByPage && !captureInProgress
        val showStrip = currentHost == Host.SYSTEM && !hiddenByPage &&
            shouldShowAssistiveStrip(foreground, expanded, config.stripWhileGenerating, targetChat?.let { it in chatActivity.generating } == true)
        val chatPanelExpanded = expanded && overlay is Overlay.Chat
        displayChatContent.value = showStrip || chatPanelExpanded
        needChatMessages.value = chatPanelExpanded
        val showBall = !expanded && !hiddenByPage && !captureInProgress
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
        if (expanded) {
            val control = overlayWindow ?: install(ASSISTIVE_OVERLAY_TAG, currentHost) { OverlayContent() }
                .also { overlayWindow = it }
            if (!showChecked(control, currentHost)) return
            control.systemContainer()?.setWindowFocusable(overlay.usesKeyboard())
        } else {
            overlayWindow?.systemContainer()?.setWindowFocusable(false)
            overlayWindow?.hide()
        }
        updateActivityBack(currentActivity.takeIf { expanded })
        updateBounds(ball ?: overlayWindow ?: strip)
        if (showBall && !dragging) positionBall(animate = true)
        if (showStrip) positionStrip()
        if (showBall && tuckTimer == null && !hideHalf) scheduleTuck()
    }

    private fun showChecked(control: FxControl, currentHost: Host): Boolean {
        if (!control.isShowing) control.show()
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
        resetGesture()
        tuckTimer?.cancel()
        tuckTimer = null
        hideHalf = false
        listOfNotNull(overlayWindow, strip, ball).forEach { it.cancel() }
        overlayWindow = null
        strip = null
        ball = null
        lastBallPlacement = null
        lastStripPlacement = null
        restingBounds = null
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
            control.contentView?.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) scheduleRender()
            }
        }
    }

    private fun updateBounds(control: FxControl?) {
        val raw = control?.host?.bounds() ?: return
        if (raw.rect.width <= 0f || raw.rect.height <= 0f) return
        val origin = if (host == Host.APP) {
            val container = control.contentView?.parent as? View
            val location = IntArray(2)
            container?.getLocationOnScreen(location)
            BallPoint(location[0].toFloat(), location[1].toFloat())
        } else BallPoint.Zero
        windowOrigin = origin
        val activity = visibleActivity
        val bars = activity?.window?.decorView?.let(ViewCompat::getRootWindowInsets)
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
        if (host == Host.SYSTEM || imeTop == null || restingBounds == null) restingBounds = safe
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
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val selections = AssistiveSelectionStore.shared
            if (app.getSystemService(KeyguardManager::class.java).isKeyguardLocked) selections.clear()
            else selections.freezeForGesture()
        }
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
                val previous = gestureContext
                if (previous != null && (previous.generation != hostGeneration || previous.inApp != foreground)) resetGesture()
                pointerId = event.getPointerId(0)
                fingerDown = true
                gestureStart = ball?.position?.let { BallPoint(it.x, it.y) } ?: BallPoint.Zero
                wakeBall()
                val gesture = gestureContext ?: GestureContext(hostGeneration, foreground, profileFor(foreground))
                    .also { gestureContext = it }
                applyEffects(recognizer.down(event.getPointerId(0).toLong(), point(0), time, gesture.profile.gestures), gesture, view)
                syncGestureTimer(recognizer, gesture, view)
            }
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
                applyEffects(recognizer.up(id.toLong(), point(index), time), gesture, view)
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

    private fun applyEffects(effects: List<BallGestureRecognizer.Effect>, gesture: GestureContext, view: View) {
        if (gestureContext !== gesture || gesture.generation != hostGeneration) return
        for (effect in effects) when (effect) {
            BallGestureRecognizer.Effect.OpenMenu -> openMenu(gesture.inApp, gesture.profile)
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

    private fun openMenu(inApp: Boolean = foreground, profile: AssistiveProfile = profileFor(inApp)) {
        overlay = Overlay.Menu(profile, inApp)
        render()
    }

    fun openChatPanel(id: Uuid) {
        if (!config.enabled || hidesOnCurrentPage()) return
        tracker.select(id)
        overlay = Overlay.Chat(fullText = false)
        render()
    }

    fun openAssistantPicker() {
        overlay = Overlay.Assistants
        render()
    }

    fun openNotes() {
        if (!config.enabled || hidesOnCurrentPage()) return
        overlay = Overlay.Notes()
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

    private fun flushNotes() {
        if (overlay is Overlay.Notes) scope.launch(start = CoroutineStart.UNDISPATCHED) { lazyNotes.value.flushAll() }
    }

    fun closeOverlay() {
        if (overlay == null) return
        flushNotes()
        overlay = null
        tracker.update(chatActivity, foreground, panelOpen = false)
        wakeBall()
        render()
    }

    fun scrollPanelToBottom() { scrollRequest++ }

    suspend fun capture(activity: RouteActivity, id: Uuid?) {
        if (captureInProgress || activity != resumedActivity) return
        val result = captureAssistiveScreen(activity) { hidden ->
            captureInProgress = hidden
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
        val view = overlayWindow?.contentView
        if (showing.usesKeyboard() && view != null &&
            ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        ) {
            app.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
            return true
        }
        when {
            showing is Overlay.Menu && showing.folder != null -> overlay = showing.copy(folder = null)
            showing is Overlay.Chat && showing.fullText -> {
                overlay = Overlay.Chat(fullText = false)
                render()
            }
            showing is Overlay.Notes && showing.editor != null -> {
                if (!showing.editor.dismissAction()) {
                    flushNotes()
                    overlay = Overlay.Notes()
                    render()
                }
            }
            else -> closeOverlay()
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
        if (Build.VERSION.SDK_INT >= 33 && host == Host.SYSTEM && showing.usesKeyboard()) {
            DisposableEffect(view) {
                val dispatcher = view.findOnBackInvokedDispatcher()
                val callback = OnBackInvokedCallback { handleBack() }
                dispatcher?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                onDispose { dispatcher?.unregisterOnBackInvokedCallback(callback) }
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize().testTag(ASSISTIVE_OVERLAY_TAG)) {
            Box(Modifier.fillMaxSize().clickable(
                interactionSource = null, indication = null, onClickLabel = stringResource(R.string.assistive_close),
            ) { closeOverlay() })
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
                                is AssistiveMenuEntry.Folder -> overlay = showing.copy(folder = entry)
                                is AssistiveMenuEntry.Action -> actions.execute(entry.action, this@AssistiveBallWindowController, showing.inApp)
                            }
                        },
                        onCenter = ::handleBack,
                        modifier = Modifier.absoluteOffset(x.dp, y.dp).width(width.dp).heightIn(max = height.dp),
                    )
                }
                is Overlay.Chat -> {
                    val state by chatUi.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    val restingHeightDp = ((restingBounds ?: safeBounds).height / density).takeIf { it > 0f } ?: bounds.height
                    val halfHeightDp = (restingHeightDp * 0.5f).coerceAtLeast(minOf(220f, bounds.height)).coerceAtMost(bounds.height)
                    val fullHeightDp = (restingHeightDp * 0.9f).coerceAtMost(bounds.height)
                    Box(
                        Modifier.absoluteOffset(bounds.left.dp, bounds.top.dp).width(bounds.width.dp),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        state?.takeIf { it.conversationId == targetChat }?.let { uiState ->
                            if (showing.fullText) {
                                ChatFullTextPanel(
                                    state = uiState,
                                    maxHeight = fullHeightDp.dp,
                                    onBack = {
                                        overlay = Overlay.Chat(fullText = false)
                                        render()
                                    },
                                    onDismiss = ::closeOverlay,
                                    onOpenConversation = {
                                        closeOverlay()
                                        actions.open(AssistiveRouteRequest.Chat(uiState.conversationId), this@AssistiveBallWindowController)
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
                                )
                            }
                        }
                    }
                }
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
                        key(target.takeIf { showing.editor == null }) {
                            NotePanel(
                                repository = lazyNotes.value,
                                editor = showing.editor,
                                onEdit = { editor ->
                                    if (editor == null) flushNotes()
                                    overlay = Overlay.Notes(editor)
                                    render()
                                },
                                onClose = ::closeOverlay,
                                onSendToAi = { text ->
                                    closeOverlay()
                                    actions.open(AssistiveRouteRequest.Chat(Uuid.random(), initialText = text), this@AssistiveBallWindowController)
                                },
                                onPaste = target?.let { chat ->
                                    { paste: NotePaste ->
                                        chat.activity.pasteNotes(chat.conversationId, paste)
                                        closeOverlay()
                                    }
                                },
                            )
                        }
                    }
                }
                is Overlay.InstructionPrompt -> key(showing) { InstructionPrompt(showing, bounds) }
                Overlay.Assistants -> {
                    val settings = LocalSettings.current
                    val shape = RoundedCornerShape(18.dp)
                    val width = minOf(320f, bounds.width)
                    Surface(
                        modifier = Modifier.absoluteOffset((bounds.center.x - width / 2).dp, bounds.top.dp)
                            .width(width.dp).heightIn(max = bounds.height.dp).amoledOutline(shape),
                        shape = shape, shadowElevation = 8.dp, onClick = {},
                    ) {
                        LazyColumn(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            items(settings.assistants.filter { it.enabled }, key = { it.id.toString() }) { assistant ->
                                TextButton(onClick = {
                                    closeOverlay()
                                    actions.switchAssistant(assistant, this@AssistiveBallWindowController)
                                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                    Text(assistant.name.ifBlank { stringResource(R.string.assistive_switch_assistant) })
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
    private fun ChatPanel(
        state: FloatingChatUiState,
        panelHeight: androidx.compose.ui.unit.Dp,
        opacity: Float,
        onOpenFullText: () -> Unit,
    ) {
        val chatService = lazyChatService.value
        val id = state.conversationId
        fun reportFailure(block: () -> Unit) {
            runCatching(block).onFailure { if (it !is AssistiveBindingException) chatService.addError(it, id) }
        }
        fun sendPrompt(text: String) {
            if (state.sendBlockedReason != null) {
                Toast.makeText(app, state.sendBlockedReason, Toast.LENGTH_SHORT).show()
            } else reportFailure { chatService.sendMessage(id, listOf(UIMessagePart.Text(text))) }
        }
        ChatFloatingPanel(
            state = state,
            panelHeight = panelHeight,
            opacity = opacity,
            onDismiss = ::closeOverlay,
            onOpenConversation = {
                closeOverlay()
                actions.open(AssistiveRouteRequest.Chat(id), this)
            },
            onOpenFullText = onOpenFullText,
            onToolApproval = { tool, approved -> reportFailure { chatService.handleToolApproval(id, tool, approved) } },
            onStop = { scope.launch { chatService.stopGeneration(id) } },
            onSend = { text ->
                when (val input = if (state.isCliSession) CliInput.parse(text) else CliInput.Prompt) {
                    CliInput.Prompt -> sendPrompt(text)
                    is CliInput.Shell -> when {
                        state.generating || state.compressing ->
                            Toast.makeText(app, R.string.floating_chat_cli_cmd_busy, Toast.LENGTH_SHORT).show()
                        state.sendBlockedReason != null ->
                            Toast.makeText(app, state.sendBlockedReason, Toast.LENGTH_SHORT).show()
                        else -> scope.launch {
                            runCatching { chatService.runCliShellCommand(id, input.command) }
                                .onFailure { if (it !is kotlinx.coroutines.CancellationException) chatService.addError(it, id) }
                        }
                    }
                    is CliInput.LocalCommand -> {
                        if (input.local == CliInput.Local.RESTART) scope.launch {
                            runCatching { chatService.restartCliSession(id) }
                                .onFailure { if (it !is kotlinx.coroutines.CancellationException) chatService.addError(it, id) }
                        } else Toast.makeText(app, R.string.floating_chat_cli_cmd_open_app, Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onResumeQueue = { reportFailure { chatService.resumeMessageQueue(id) } },
            scrollRequest = scrollRequest,
            draft = drafts[id].orEmpty(),
            onDraftChange = { if (it.isEmpty()) drafts.remove(id) else drafts[id] = it },
        )
    }

    private fun chatState(id: Uuid) = flow {
        val service = lazyChatService.value
        service.addConversationReference(id)
        try {
            kotlinx.coroutines.coroutineScope {
                launch { runCatching { service.prepareAssistivePanelConversation(id) } }
                emitAll(observeChatState(id))
            }
        } finally {
            service.removeConversationReference(id)
        }
    }

    private fun observeChatState(id: Uuid) = with(lazyChatService.value) {
        val messageCache = me.rerere.rikkihub.ui.floating.FloatingMessageItemCache()
        val source = combine(getConversationFlow(id), getReplyMessageIdFlow(id), settingsStore.settingsFlow, ::Triple)
        val activity = combine(
            generation.map { id in it.generating }.distinctUntilChanged(),
            compressStateFlow(id).map { it?.status == CompressStatus.RUNNING },
            needChatMessages,
            ::Triple,
        )
        combine(source, activity, getProcessingStatusFlow(id), getMessageQueueFlow(id), error) {
                (conversation, reply, settings), (generating, compressing, includeMessages), status, queue, failure ->
            val previewReply = reply ?: if (!generating) {
                conversation.currentMessages.lastOrNull { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }?.id
            } else null
            val overrideId = assistiveModelOverrideId(id)
            val blocked = if (conversation.cliSession == null && overrideId != null) {
                if (settings.assistiveChatModel(overrideId) == null) app.getString(R.string.assistive_instruction_model_missing)
                else null
            } else {
                resolveSendBlockedReason(conversation, settings,
                    app.getString(R.string.chat_page_voice_select_model),
                    app.getString(R.string.cli_error_no_workspace), app.getString(R.string.cli_error_agent_missing))
            }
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
            )
        }.flowOn(Dispatchers.Default)
    }
}

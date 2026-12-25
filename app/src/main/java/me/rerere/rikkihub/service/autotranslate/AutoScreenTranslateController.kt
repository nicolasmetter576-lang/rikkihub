package me.rerere.rikkihub.service.autotranslate

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.view.Choreographer
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.datastore.ScreenshotOcrMode
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.cli.CliDeliveryGuard
import me.rerere.rikkihub.data.ocr.OcrTextBlock
import me.rerere.rikkihub.data.ocr.OfflineOcrNotInstalledException
import me.rerere.rikkihub.data.ocr.PaddleOcrRuntime
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.service.accessibility.AccessibilityWindowSignal
import me.rerere.rikkihub.service.accessibility.RikkihubAccessibilityService
import me.rerere.rikkihub.service.capture.AccessibilityScreenshotScheduler
import me.rerere.rikkihub.service.capture.ContinuousProjectionHandle
import me.rerere.rikkihub.service.capture.MediaProjectionHub
import me.rerere.rikkihub.service.capture.ProjectionMode
import me.rerere.rikkihub.service.capture.ScreenCaptureManager
import me.rerere.rikkihub.service.capture.ScreenCaptureResult
import me.rerere.rikkihub.service.capture.cropRegionTransferOwnership
import me.rerere.rikkihub.ui.floating.autotranslate.AutoTranslateGuidanceKind
import me.rerere.rikkihub.ui.floating.autotranslate.AutoTranslateOverlayWindow
import java.util.Locale
import kotlin.coroutines.resume

internal enum class AutoTranslatePrivacyChoice {
    ACCEPT,
    SWITCH_OFFLINE,
    CANCEL,
}

internal enum class AutoTranslateGuidanceChoice {
    PRIMARY,
    SECONDARY,
    CANCEL,
}

internal data class HostDisplayInfo(
    val displayId: Int,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val systemBarRects: List<RegionRect>,
)

internal interface AutoTranslateHostBridge {
    fun getDisplayInfo(): HostDisplayInfo
    fun getOwnOverlayRects(): List<RegionRect>
    fun openRegionSelector(initialRegion: RegionRect?)
    fun closeSelectionOverlay()
    fun openFullTextOverlay()
    fun closeFullTextOverlay()
    suspend fun requestVisionPrivacyConsent(): AutoTranslatePrivacyChoice
    suspend fun showGuidance(kind: AutoTranslateGuidanceKind): AutoTranslateGuidanceChoice
    suspend fun hideAssistiveUiForCapture(): Boolean
    fun restoreAssistiveUiAfterCapture()
    fun openTranslateSettings()
}

/**
 * Single-owner coordinator for Batch 5 Auto Screen Translate (`2.77.0`).
 * Implements the full v4 plan + astra R1–R3 audited state machine:
 * - Uniform Accessibility window observation on API 26–37 (D5 strict no-flash `takeScreenshotOfWindow` on API 34+).
 * - Unified loop-based privacy & mode readiness gate covering initial Vision, offline-switch-to-Vision, and mid-watch switches.
 * - Explicit `Set<PauseReason>` keeping the corner control bar actionable during pause & preserving independent pause reasons.
 * - Scoped `MediaProjectionHub` handoff on manual screenshot trigger & lock-protected `PaddleOcrRuntime` immediate lease release.
 */
internal class AutoScreenTranslateController(
    private val app: Application,
    private val scope: AppScope,
    private val settingsStore: SettingsStore,
    private val privilegeLocal: PrivilegeLocalStore,
    private val accessibilityScheduler: AccessibilityScreenshotScheduler,
    private val screenCaptureManager: ScreenCaptureManager,
    private val ocrRuntime: PaddleOcrRuntime,
    private val lazyTranslationHandler: Lazy<TranslationHandler>,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val controlMutex = Mutex()
    private val captureHideMutex = Mutex()

    private val _uiState = MutableStateFlow(AutoWatchUiState())
    val uiState: StateFlow<AutoWatchUiState> = _uiState.asStateFlow()

    @Volatile
    private var hostBridge: AutoTranslateHostBridge? = null

    private var sessionEpoch: Long = 0L
    private var selectionGeneration: Long = 0L
    private var activeWatchToken: Long = 0L
    private var activeFgsToken: Long = 0L
    private var activeProjectionHandle: ContinuousProjectionHandle? = null
    private var activeProjectionRequestId: String? = null
    private var useAccessibilityCapture: Boolean = true

    private var anchor: TargetWindowAnchor? = null
    private var effectiveRegion: RegionRect? = null
    private var lastSelectedRawRegion: RegionRect? = null
    private var displayMode: AutoTranslateDisplayMode = AutoTranslateDisplayMode.PER_BLOCK
    private var pauseReasons: LinkedHashSet<PauseReason> = LinkedHashSet()
    private var committedSnapshot: RenderedFrameSnapshot? = null
    private var consecutiveCleanFrameFails: Int = 0

    private val detector = FrameChangeDetector()
    private val blockCache = AutoTranslateBlockCache()

    private var startFlowJob: Job? = null
    private var resumeJob: Job? = null
    private var watchLoopJob: Job? = null
    private var inFlightJob: Job? = null
    private var settingsWatchJob: Job? = null
    private var windowVerifyJob: Job? = null
    private var sawInvalidatingWindowSignal: Boolean = false

    private var screenOffRegistered: Boolean = false
    private var displayListenerRegistered: Boolean = false
    private var a11yListenersRegistered: Boolean = false

    private val overlayWindow = AutoTranslateOverlayWindow(
        onAlignmentMismatch = { mismatched ->
            if (mismatched && _uiState.value.isWatching) {
                addPauseReasonOnMain(PauseReason.GEOMETRY_UNVERIFIED)
            }
        },
    )

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                onSystemPauseEvent(PauseReason.SCREEN_OFF)
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val currentAnchor = anchor ?: return
            val rotation = readCurrentDisplayRotation()
            if (rotation != currentAnchor.displayRotation) {
                onSystemPauseEvent(PauseReason.ROTATION)
            }
        }
    }

    private val a11yDisconnectListener: (RikkihubAccessibilityService) -> Unit = { service ->
        mainHandler.post {
            overlayWindow.detachIfOwnedBy(service)
            if (_uiState.value.isActive) {
                Toast.makeText(app, R.string.auto_translate_stopped_a11y_disconnected, Toast.LENGTH_SHORT).show()
                stopAsync()
            }
        }
    }

    private val a11yWindowEventListener: (AccessibilityWindowSignal) -> Unit = { _ ->
        sawInvalidatingWindowSignal = true
        if (_uiState.value.isWatching && windowVerifyJob?.isActive != true) {
            windowVerifyJob = scope.launch(Dispatchers.Main.immediate) {
                delay(80L)
                if (!_uiState.value.isWatching) return@launch
                if (sawInvalidatingWindowSignal) {
                    sawInvalidatingWindowSignal = false
                    checkWatchWindowHealthOnMain()
                }
            }
        }
    }

    init {
        AutoTranslateFgsHub.setStopCallback {
            mainHandler.post { stopAsync() }
        }
    }

    fun attachHost(bridge: AutoTranslateHostBridge) {
        hostBridge = bridge
    }

    /**
     * Entry action from floating ball / gesture binding.
     * Toggles off cleanly if already active or selecting.
     */
    fun triggerFromAssistiveAction() {
        val phase = _uiState.value.phase
        if (phase != AutoWatchPhase.IDLE) {
            stopAsync()
            return
        }
        startFlowJob?.cancel()
        startFlowJob = scope.launch(Dispatchers.Main.immediate) {
            runEntryAndSelection(initialRegion = null)
        }
    }

    fun startReselect() {
        if (!_uiState.value.isActive) return
        resumeJob?.cancel()
        val prevRegion = effectiveRegion ?: lastSelectedRawRegion
        startFlowJob?.cancel()
        startFlowJob = scope.launch(Dispatchers.Main.immediate) {
            controlMutex.withLock {
                // Advance verified epochs BEFORE cancelling in-flight job so stale OCR never lands in new ROI (B5)
                sessionEpoch++
                selectionGeneration++
                detector.reset()
                blockCache.clear()
                inFlightJob?.cancel()
                inFlightJob = null
                watchLoopJob?.cancel()
                watchLoopJob = null
                committedSnapshot = null
                consecutiveCleanFrameFails = 0
                settingsWatchJob?.cancel()
                windowVerifyJob?.cancel()
                captureHideMutex.withLock { overlayWindow.detach() }
                unregisterWatchMonitorsLocked()
                if (activeWatchToken != 0L) ocrRuntime.endAutoWatch(activeWatchToken)
                activeWatchToken = 0L
                releaseActiveCaptureTransportLocked()
                pauseReasons.clear()
                _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.SELECTING, displayMode = displayMode)
            }
            hostBridge?.openRegionSelector(prevRegion)
        }
    }

    fun cancelRegionSelection() {
        if (_uiState.value.phase != AutoWatchPhase.SELECTING) return
        stopAsync()
    }

    fun confirmRegionSelection(rawRegion: RegionRect) {
        if (_uiState.value.phase != AutoWatchPhase.SELECTING) return
        lastSelectedRawRegion = rawRegion
        startFlowJob?.cancel()
        startFlowJob = scope.launch(Dispatchers.Main.immediate) {
            startWatchingWithRegion(rawRegion)
        }
    }

    fun toggleUserPause() {
        val state = _uiState.value
        if (state.isPaused && resumeJob?.isActive != true) {
            resumeJob = scope.launch(Dispatchers.Main.immediate) { resumeFromControlBar() }
        } else if (state.isWatching) {
            addPauseReasonOnMain(PauseReason.USER)
        }
    }

    fun toggleDisplayMode() {
        displayMode = if (displayMode == AutoTranslateDisplayMode.PER_BLOCK) {
            AutoTranslateDisplayMode.WHOLE_REGION
        } else {
            AutoTranslateDisplayMode.PER_BLOCK
        }
        publishUiState()
        syncOverlayViewOnMain()
    }

    fun openFullTextReader() {
        if (!_uiState.value.isActive) return
        addPauseReasonOnMain(PauseReason.FULL_TEXT_READER)
        hostBridge?.openFullTextOverlay()
    }

    fun exitFullTextReader() {
        if (PauseReason.FULL_TEXT_READER !in pauseReasons) return
        scope.launch(Dispatchers.Main.immediate) {
            pauseReasons.remove(PauseReason.FULL_TEXT_READER)
            // A stopped projection requires a fresh, explicit user action to request consent.
            if (pauseReasons.isEmpty() && !useAccessibilityCapture) pauseReasons.add(PauseReason.USER)
            if (pauseReasons.isEmpty()) {
                resumeAfterPauseCleared()
            } else {
                publishUiState()
                syncOverlayViewOnMain()
            }
        }
    }

    fun stopAsync() {
        scope.launch(Dispatchers.Main.immediate) {
            stop()
        }
    }

    /**
     * Unified idempotent teardown wired to bar Close, notification Stop, ball disable,
     * overlay revocation, Accessibility disconnect, and toggle-off (S6).
     */
    suspend fun stop() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        startFlowJob?.cancel()
        startFlowJob = null
        resumeJob?.cancel()
        resumeJob = null
        controlMutex.withLock {
            sessionEpoch++
            selectionGeneration++
            detector.reset()
            blockCache.clear()
            watchLoopJob?.cancel()
            watchLoopJob = null
            inFlightJob?.cancel()
            inFlightJob = null
            settingsWatchJob?.cancel()
            settingsWatchJob = null
            windowVerifyJob?.cancel()
            windowVerifyJob = null

            // Wait for any active capture-hide transaction before detaching
            captureHideMutex.withLock {
                overlayWindow.detach()
            }
            unregisterWatchMonitorsLocked()
            releaseActiveCaptureTransportLocked()

            val tokenToEnd = activeWatchToken
            activeWatchToken = 0L
            if (tokenToEnd != 0L) {
                ocrRuntime.endAutoWatch(tokenToEnd)
            }

            anchor = null
            effectiveRegion = null
            committedSnapshot = null
            pauseReasons.clear()
            consecutiveCleanFrameFails = 0
            hostBridge?.closeSelectionOverlay()
            hostBridge?.closeFullTextOverlay()
            _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
        }
    }

    /**
     * Deterministic, awaitable handoff invoked BEFORE manual `startScreenshotTranslate` checks
     * `captureInProgress` or `isAwaitingProjectionConsent` (B4).
     */
    suspend fun suspendForManualCapture() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        resumeJob?.cancel()
        val currentPhase = _uiState.value.phase
        if (currentPhase == AutoWatchPhase.IDLE) return@withContext
        if (currentPhase == AutoWatchPhase.SELECTING || currentPhase == AutoWatchPhase.STARTING) {
            stop()
            return@withContext
        }
        controlMutex.withLock {
            sessionEpoch++
            detector.reset()
            inFlightJob?.cancel()
            inFlightJob = null
            watchLoopJob?.cancel()
            watchLoopJob = null
            pauseReasons.add(PauseReason.MANUAL_CAPTURE)

            captureHideMutex.withLock { overlayWindow.detach() }
            updateNotificationPausedOnMain(paused = true)
            publishUiState(isProcessing = false)

            // If holding a continuous MediaProjection session, await scoped teardown before manual starts
            val reqId = activeProjectionRequestId
            if (reqId != null) {
                activeProjectionHandle = null
                activeProjectionRequestId = null
                MediaProjectionHub.stopSessionAndAwaitClosed(reqId, ProjectionMode.CONTINUOUS)
            }
        }
    }

    private suspend fun runEntryAndSelection(initialRegion: RegionRect?) {
        val bridge = hostBridge ?: return
        // 1. Overlay permission & default display check
        if (!AndroidSettings.canDrawOverlays(app)) {
            val choice = bridge.showGuidance(AutoTranslateGuidanceKind.OVERLAY_PERMISSION_REQUIRED)
            if (choice == AutoTranslateGuidanceChoice.PRIMARY) {
                runCatching {
                    val intent = Intent(
                        AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:${app.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    app.startActivity(intent)
                }
            }
            return
        }
        val displayInfo = bridge.getDisplayInfo()
        if (displayInfo.displayId != Display.DEFAULT_DISPLAY) {
            Toast.makeText(app, R.string.auto_translate_default_display_only, Toast.LENGTH_SHORT).show()
            return
        }

        // 2. Uniform Accessibility capability pre-check (B3 + D5)
        if (!isAccessibilityQualifiedForAutoWatch()) {
            val choice = bridge.showGuidance(AutoTranslateGuidanceKind.ACCESSIBILITY_REQUIRED)
            if (choice == AutoTranslateGuidanceChoice.PRIMARY) {
                runCatching {
                    app.startActivity(
                        Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
            return
        }

        // 3. Unified loop-based mode readiness + Vision privacy consent gate (fixes R2 privacy bypass)
        if (!ensureModeAndPrivacyReady(bridge)) {
            return
        }

        _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.SELECTING, displayMode = displayMode)
        bridge.openRegionSelector(initialRegion)
    }

    private suspend fun saveOcrMode(mode: ScreenshotOcrMode): Boolean {
        val saved = settingsStore.tryUpdate { it.copy(screenshotOcrMode = mode) }
        if (!saved) Toast.makeText(app, R.string.floating_translate_settings_save_failed, Toast.LENGTH_SHORT).show()
        return saved
    }

    private suspend fun ensureModeAndPrivacyReady(bridge: AutoTranslateHostBridge): Boolean {
        for (attempt in 0 until 6) {
            val settings = settingsStore.settingsFlow.first { !it.init }
            val mode = settings.screenshotOcrMode
            if (mode == ScreenshotOcrMode.VISION_MODEL) {
                if (!privilegeLocal.state.value.screenshotVisionPrivacyAccepted) {
                    when (bridge.requestVisionPrivacyConsent()) {
                        AutoTranslatePrivacyChoice.CANCEL -> return false
                        AutoTranslatePrivacyChoice.ACCEPT -> {
                            privilegeLocal.update { it.copy(screenshotVisionPrivacyAccepted = true) }
                        }
                        AutoTranslatePrivacyChoice.SWITCH_OFFLINE -> {
                            if (!saveOcrMode(ScreenshotOcrMode.OFFLINE_PADDLE)) return false
                            continue
                        }
                    }
                }
                val latest = settingsStore.settingsFlow.first { !it.init }
                val supported = runCatching {
                    TranslationHandler.resolveScreenshotVisionModel(latest)
                }.isSuccess
                if (!supported) {
                    when (bridge.showGuidance(AutoTranslateGuidanceKind.VISION_MODEL_UNSUPPORTED)) {
                        AutoTranslateGuidanceChoice.PRIMARY -> {
                            bridge.openTranslateSettings()
                            return false
                        }
                        AutoTranslateGuidanceChoice.SECONDARY -> {
                            if (!saveOcrMode(ScreenshotOcrMode.OFFLINE_PADDLE)) return false
                            continue
                        }
                        AutoTranslateGuidanceChoice.CANCEL -> return false
                    }
                }
                return true
            } else {
                if (!ocrRuntime.isInstalled()) {
                    when (bridge.showGuidance(AutoTranslateGuidanceKind.OFFLINE_MODEL_MISSING)) {
                        AutoTranslateGuidanceChoice.PRIMARY -> {
                            bridge.openTranslateSettings()
                            return false
                        }
                        AutoTranslateGuidanceChoice.SECONDARY -> {
                            // Switching to Vision loops back so Vision privacy consent is ALWAYS enforced!
                            if (!saveOcrMode(ScreenshotOcrMode.VISION_MODEL)) return false
                            continue
                        }
                        AutoTranslateGuidanceChoice.CANCEL -> return false
                    }
                }
                return true
            }
        }
        return false
    }

    private suspend fun startWatchingWithRegion(rawRegion: RegionRect) {
        val bridge = hostBridge ?: return
        val a11yStatus = RikkihubAccessibilityService.status.value
        val service = RikkihubAccessibilityService.activeInstance
        if (service == null || !isAccessibilityQualifiedForAutoWatch()) {
            bridge.closeSelectionOverlay()
            _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
            Toast.makeText(app, R.string.auto_translate_a11y_required_title, Toast.LENGTH_SHORT).show()
            return
        }

        val api = Build.VERSION.SDK_INT
        val willUseA11yCapture = api >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            (api >= Build.VERSION_CODES.R && a11yStatus.canTakeScreenshot)

        // B6: For Accessibility capture channels, promote specialUse FGS WHILE Overlay.AutoTranslateSelectRegion
        // (visible TYPE_APPLICATION_OVERLAY) is STILL attached to WM!
        var fgsToken = 0L
        var projHandle: ContinuousProjectionHandle? = null
        try {
            if (willUseA11yCapture) {
                fgsToken = AutoTranslateFgsHub.nextStartToken()
                val promoted = AutoTranslateFgsHub.startAndAwaitForeground(app, fgsToken)
                if (!promoted) {
                    fgsToken = 0L
                    bridge.closeSelectionOverlay()
                    _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                    Toast.makeText(app, R.string.auto_translate_fgs_failed, Toast.LENGTH_SHORT).show()
                    return
                }
            }

            _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.STARTING, displayMode = displayMode)
            // Close selection scrim and wait 2 frames + commit buffer before snapshotting interactive windows
            bridge.closeSelectionOverlay()
            awaitSurfaceFlingerCommit()

            val displayInfo = bridge.getDisplayInfo()
            val liveService = RikkihubAccessibilityService.activeInstance
            val windows = liveService?.snapshotInteractiveWindows(
                displayId = displayInfo.displayId,
                includeRootPackage = true,
            )
            if (liveService == null || windows == null) {
                _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                Toast.makeText(app, R.string.auto_translate_window_not_found, Toast.LENGTH_SHORT).show()
                return
            }

            val resolution = TargetWindowResolver.resolveTarget(
                rawRegion = rawRegion,
                systemBarRects = displayInfo.systemBarRects,
                windows = windows,
                ownWindowIds = emptySet(),
                ownOverlayRects = bridge.getOwnOverlayRects(),
                ownPackageName = app.packageName,
                displayId = displayInfo.displayId,
                displayWidth = displayInfo.width,
                displayHeight = displayInfo.height,
                displayRotation = displayInfo.rotation,
                requireFullDisplayGeometry = api >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            )

            val resolved = when (resolution) {
                is TargetResolutionResult.Resolved -> resolution
                TargetResolutionResult.RegionTooSmall -> {
                    _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                    Toast.makeText(app, R.string.auto_translate_region_too_small, Toast.LENGTH_SHORT).show()
                    return
                }
                TargetResolutionResult.NoTargetWindow -> {
                    _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                    Toast.makeText(app, R.string.auto_translate_window_not_found, Toast.LENGTH_SHORT).show()
                    return
                }
                TargetResolutionResult.CrossWindowOrOccluded -> {
                    _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                    Toast.makeText(app, R.string.auto_translate_cross_window_rejected, Toast.LENGTH_SHORT).show()
                    return
                }
                TargetResolutionResult.GeometryUnverified -> {
                    _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                    Toast.makeText(app, R.string.auto_translate_paused_geometry, Toast.LENGTH_SHORT).show()
                    return
                }
            }

            // For API 26-33 MediaProjection channel, acquire continuous projection (reuses its mediaProjection FGS)
            if (!willUseA11yCapture) {
                when (val openRes = screenCaptureManager.openContinuousProjection(
                    onSystemStop = { mainHandler.post { stopAsync() } },
                    onNotificationStop = { mainHandler.post { stopAsync() } },
                )) {
                    is ScreenCaptureManager.ContinuousOpenResult.Opened -> projHandle = openRes.handle
                    ScreenCaptureManager.ContinuousOpenResult.UserCancelled -> {
                        _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                        return
                    }
                    ScreenCaptureManager.ContinuousOpenResult.Busy -> {
                        _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                        Toast.makeText(app, R.string.screenshot_translate_busy, Toast.LENGTH_SHORT).show()
                        return
                    }
                    is ScreenCaptureManager.ContinuousOpenResult.Failed -> {
                        _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                        Toast.makeText(app, R.string.screenshot_translate_capture_failed, Toast.LENGTH_SHORT).show()
                        return
                    }
                }
            }

            val finalService = RikkihubAccessibilityService.activeInstance
            if (finalService == null) {
                _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                Toast.makeText(app, R.string.auto_translate_stopped_a11y_disconnected, Toast.LENGTH_SHORT).show()
                return
            }

            val attached = overlayWindow.attach(
                service = finalService,
                region = resolved.effectiveRegion,
                drawSentinel = !isApi34WindowCapture(),
            )
            if (!attached) {
                _uiState.value = AutoWatchUiState(phase = AutoWatchPhase.IDLE, displayMode = displayMode)
                Toast.makeText(app, R.string.assistive_overlay_failed, Toast.LENGTH_SHORT).show()
                return
            }

            controlMutex.withLock {
                sessionEpoch++
                selectionGeneration++
                detector.reset()
                blockCache.clear()
                activeWatchToken = ocrRuntime.beginAutoWatch()
                activeFgsToken = fgsToken
                activeProjectionHandle = projHandle
                activeProjectionRequestId = projHandle?.requestId
                fgsToken = 0L
                projHandle = null
                useAccessibilityCapture = willUseA11yCapture
                anchor = resolved.anchor
                effectiveRegion = resolved.effectiveRegion
                committedSnapshot = null
                pauseReasons.clear()
                consecutiveCleanFrameFails = 0

                registerWatchMonitorsLocked()
                publishUiState(isProcessing = false, errorHint = null)
                startSettingsObserverLocked(sessionEpoch)
                syncOverlayViewOnMain()
                startWatchLoopLocked(sessionEpoch)
            }
        } finally {
            if (fgsToken != 0L) AutoTranslateFgsHub.invalidateToken(app, fgsToken)
            projHandle?.stop()
        }
    }

    private suspend fun resumeFromControlBar() {
        val bridge = hostBridge ?: return
        if (PauseReason.ROTATION in pauseReasons || PauseReason.GEOMETRY_UNVERIFIED in pauseReasons) {
            startReselect()
            return
        }
        if (PauseReason.VISION_CONSENT_NEEDED in pauseReasons) {
            if (!ensureModeAndPrivacyReady(bridge)) return
        }

        if (screenCaptureManager.isScreenLockedOrOff()) return
        // Re-resolve target window if it was lost/occluded
        if (PauseReason.WINDOW_LOST in pauseReasons || PauseReason.OCCLUDED in pauseReasons) {
            val reg = effectiveRegion
            val disp = bridge.getDisplayInfo()
            val windows = RikkihubAccessibilityService.activeInstance?.snapshotInteractiveWindows(
                displayId = disp.displayId,
                includeRootPackage = true,
            )
            if (reg == null || windows == null) {
                Toast.makeText(app, R.string.auto_translate_window_not_found, Toast.LENGTH_SHORT).show()
                return
            }
            val reResolved = TargetWindowResolver.resolveTarget(
                rawRegion = reg,
                systemBarRects = disp.systemBarRects,
                windows = windows,
                ownWindowIds = emptySet(),
                ownOverlayRects = allOwnOverlayRects(),
                ownPackageName = app.packageName,
                displayId = disp.displayId,
                displayWidth = disp.width,
                displayHeight = disp.height,
                displayRotation = disp.rotation,
                requireFullDisplayGeometry = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            )
            if (reResolved is TargetResolutionResult.Resolved) {
                anchor = reResolved.anchor
                effectiveRegion = reResolved.effectiveRegion
                blockCache.clear()
            } else {
                Toast.makeText(app, R.string.auto_translate_window_not_found, Toast.LENGTH_SHORT).show()
                return
            }
        } else if (checkWatchWindowHealthOnMain() !is WatchVerifyResult.Ok) {
            return
        }

        // Resolve the target first. No projection should be left running after a failed resume.
        if (!useAccessibilityCapture) {
            val epoch = sessionEpoch
            val reasons = pauseReasons.toSet()
            activeProjectionRequestId?.let {
                MediaProjectionHub.stopSessionAndAwaitClosed(it, ProjectionMode.CONTINUOUS)
                activeProjectionRequestId = null
            }
            if (!_uiState.value.isPaused || sessionEpoch != epoch || pauseReasons != reasons) return
            val opened = screenCaptureManager.openContinuousProjection(
                onSystemStop = { mainHandler.post { stopAsync() } },
                onNotificationStop = { mainHandler.post { stopAsync() } },
            )
            when (opened) {
                is ScreenCaptureManager.ContinuousOpenResult.Opened -> {
                    if (!_uiState.value.isPaused || sessionEpoch != epoch || pauseReasons != reasons) {
                        opened.handle.stop()
                        return
                    }
                    activeProjectionHandle = opened.handle
                    activeProjectionRequestId = opened.handle.requestId
                }
                ScreenCaptureManager.ContinuousOpenResult.UserCancelled -> return
                else -> {
                    Toast.makeText(app, R.string.screenshot_translate_capture_failed, Toast.LENGTH_SHORT).show()
                    return
                }
            }
        }
        pauseReasons.clear()
        resumeAfterPauseCleared()
    }

    private suspend fun resumeAfterPauseCleared() {
        controlMutex.withLock {
            if (!_uiState.value.isPaused || pauseReasons.isNotEmpty()) return
            if (!overlayWindow.isAttached) {
                val service = RikkihubAccessibilityService.activeInstance
                val region = effectiveRegion
                if (service == null || region == null || !overlayWindow.attach(service, region, !isApi34WindowCapture())) {
                    addPauseReasonOnMain(PauseReason.GEOMETRY_UNVERIFIED)
                    Toast.makeText(app, R.string.assistive_overlay_failed, Toast.LENGTH_SHORT).show()
                    return
                }
            }
            sessionEpoch++
            detector.reset()
            committedSnapshot = null
            consecutiveCleanFrameFails = 0
            updateNotificationPausedOnMain(paused = false)
            publishUiState(isProcessing = false, errorHint = null, clearSnapshot = true)
            syncOverlayViewOnMain()
            startWatchLoopLocked(sessionEpoch)
        }
    }

    private fun onSystemPauseEvent(reason: PauseReason) {
        mainHandler.post {
            if (_uiState.value.isActive) {
                addPauseReasonOnMain(reason)
            }
        }
    }

    private fun addPauseReasonOnMain(reason: PauseReason) {
        val current = _uiState.value
        if (!current.isActive) return
        val wasWatching = current.isWatching
        pauseReasons.add(reason)
        if (reason == PauseReason.WINDOW_LOST || reason == PauseReason.OCCLUDED || reason == PauseReason.SCREEN_OFF) {
            overlayWindow.detach()
        }
        if (wasWatching || activeProjectionHandle != null) {
            sessionEpoch++
            detector.reset()
            watchLoopJob?.cancel()
            watchLoopJob = null
            inFlightJob?.cancel()
            inFlightJob = null
            // Stopping the sampling loop alone leaves Android sharing the display.
            activeProjectionHandle?.stop()
            activeProjectionHandle = null
            updateNotificationPausedOnMain(paused = true)
        }
        publishUiState(isProcessing = false)
        syncOverlayViewOnMain()
    }

    private fun checkWatchWindowHealthOnMain(): WatchVerifyResult {
        val currentAnchor = anchor ?: return WatchVerifyResult.WindowLost
        val reg = effectiveRegion ?: return WatchVerifyResult.WindowLost
        val bridge = hostBridge ?: run {
            addPauseReasonOnMain(PauseReason.WINDOW_LOST)
            return WatchVerifyResult.WindowLost
        }
        val disp = bridge.getDisplayInfo()
        val windows = RikkihubAccessibilityService.activeInstance?.snapshotInteractiveWindows(
            displayId = disp.displayId,
            includeRootPackage = false,
        ) ?: run {
            addPauseReasonOnMain(PauseReason.WINDOW_LOST)
            return WatchVerifyResult.WindowLost
        }

        val verify = TargetWindowResolver.verifyWatchState(
            anchor = currentAnchor,
            effectiveRegion = reg,
            systemBarRects = disp.systemBarRects,
            windows = windows,
            ownWindowIds = emptySet(),
            ownOverlayRects = allOwnOverlayRects(),
            ownPackageName = app.packageName,
            displayId = disp.displayId,
            currentRotation = disp.rotation,
            requireFullDisplayGeometry = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )
        when (verify) {
            is WatchVerifyResult.Ok -> Unit
            WatchVerifyResult.Rotated -> addPauseReasonOnMain(PauseReason.ROTATION)
            WatchVerifyResult.WindowLost -> addPauseReasonOnMain(PauseReason.WINDOW_LOST)
            WatchVerifyResult.Occluded -> addPauseReasonOnMain(PauseReason.OCCLUDED)
            WatchVerifyResult.GeometryChanged -> addPauseReasonOnMain(PauseReason.GEOMETRY_UNVERIFIED)
        }
        return verify
    }

    private fun startSettingsObserverLocked(expectedEpoch: Long) {
        settingsWatchJob?.cancel()
        settingsWatchJob = scope.launch(Dispatchers.Main.immediate) {
            settingsStore.settingsFlow
                .map { s ->
                    SettingWatchKey(
                        targetLang = s.translateTargetLanguage,
                        translateModelId = s.translateModeId,
                        visionModelId = s.translateVisionModelId,
                        translationEffort = s.translateCliEffort,
                        visionEffort = s.translateVisionCliEffort,
                        cliRevision = s.providers.filterIsInstance<me.rerere.ai.provider.ProviderSetting.AntigravityCli>()
                            .firstOrNull { p -> p.models.any { it.id == s.translateModeId || it.id == s.translateVisionModelId } }
                            ?.sourceRevision,
                        ocrMode = s.screenshotOcrMode,
                        thinkingBudget = s.translateThinkingBudget,
                    )
                }
                .distinctUntilChanged()
                .collect { key ->
                    if (!_uiState.value.isActive) return@collect
                    // Mid-watch switch to Vision without privacy consent -> pause & require consent!
                    if (key.ocrMode == ScreenshotOcrMode.VISION_MODEL &&
                        !privilegeLocal.state.value.screenshotVisionPrivacyAccepted
                    ) {
                        addPauseReasonOnMain(PauseReason.VISION_CONSENT_NEEDED)
                        return@collect
                    }
                    // Any result-affecting setting changed -> invalidate in-flight job, detector & cache
                    if (_uiState.value.isWatching) {
                        detector.reset()
                        blockCache.clear()
                        inFlightJob?.cancel()
                        inFlightJob = null
                        committedSnapshot = null
                        publishUiState(isProcessing = false, errorHint = null, clearSnapshot = true)
                        syncOverlayViewOnMain()
                    }
                }
        }
    }

    private fun startWatchLoopLocked(expectedSessionEpoch: Long) {
        watchLoopJob?.cancel()
        watchLoopJob = scope.launch(Dispatchers.Main.immediate) {
            while (isActive && sessionEpoch == expectedSessionEpoch && _uiState.value.isWatching) {
                runSingleWatchTick(expectedSessionEpoch)
                if (!isActive || sessionEpoch != expectedSessionEpoch || !_uiState.value.isWatching) break
                val delayMs = computeNextSampleDelayMs(firstResample = !detector.hasSeenSample())
                delay(delayMs)
            }
        }
    }

    private suspend fun runSingleWatchTick(expectedSessionEpoch: Long) {
        val currentAnchor = anchor ?: return
        val reg = effectiveRegion ?: return

        // Checkpoint 1: lockscreen + target window & occlusion check before capture
        if (screenCaptureManager.isScreenLockedOrOff()) {
            addPauseReasonOnMain(PauseReason.SCREEN_OFF)
            return
        }
        if (checkWatchWindowHealthOnMain() !is WatchVerifyResult.Ok) return
        if (sessionEpoch != expectedSessionEpoch) return

        // Acquire cropped ROI bitmap via active channel
        val roiBitmap = captureRegionBitmap(expectedSessionEpoch, currentAnchor, reg) ?: return

        var ownershipTransferred = false
        try {
            // Checkpoint 2: verify window & epoch immediately after capture callback
            if (sessionEpoch != expectedSessionEpoch || !_uiState.value.isWatching) return
            if (screenCaptureManager.isScreenLockedOrOff()) {
                addPauseReasonOnMain(PauseReason.SCREEN_OFF)
                return
            }
            if (checkWatchWindowHealthOnMain() !is WatchVerifyResult.Ok) return

            val w = roiBitmap.width
            val h = roiBitmap.height
            if (w <= 0 || h <= 0) return

            val pixels = withContext(Dispatchers.Default) {
                IntArray(w * h).also { buf ->
                    roiBitmap.getPixels(buf, 0, w, 0, 0, w, h)
                }
            }

            // API <= 33 clean-frame observable 4-color sentinel check (B2)
            if (!isApi34WindowCapture() && CleanFrameMarker.containsSentinel(pixels, w, h)) {
                consecutiveCleanFrameFails++
                if (consecutiveCleanFrameFails >= MAX_CONSECUTIVE_CLEAN_FRAME_FAILS) {
                    addPauseReasonOnMain(PauseReason.CLEAN_FRAME_FAILED)
                }
                return
            }
            consecutiveCleanFrameFails = 0

            val hash = withContext(Dispatchers.Default) {
                FrameHash.compute(pixels, w, h)
            }
            if (sessionEpoch != expectedSessionEpoch || !_uiState.value.isWatching) return

            val nowMs = SystemClock.elapsedRealtime()
            when (val decision = detector.evaluate(hash, nowMs, hasCommittedSnapshot = committedSnapshot != null)) {
                FrameDecision.KeepInFlight,
                FrameDecision.SkipUnchanged,
                FrameDecision.Backoff,
                FrameDecision.WaitStabilize,
                -> Unit

                is FrameDecision.CancelInFlightAndWait -> {
                    inFlightJob?.cancel()
                    inFlightJob = null
                    publishUiState(isProcessing = false, snapshotOverride = null, clearSnapshot = true)
                    syncOverlayViewOnMain()
                }

                FrameDecision.ClearStaleAndWait -> {
                    publishUiState(snapshotOverride = null, clearSnapshot = true)
                    syncOverlayViewOnMain()
                }

                FrameDecision.RestoreCommitted -> {
                    // A -> B -> A recovery without re-running OCR/network (B5)
                    publishUiState(snapshotOverride = committedSnapshot, errorHint = null)
                    syncOverlayViewOnMain()
                }

                is FrameDecision.Process -> {
                    val selGen = selectionGeneration
                    ownershipTransferred = true
                    publishUiState(isProcessing = true, errorHint = null)
                    inFlightJob?.cancel()
                    val guard = CliDeliveryGuard {
                        verifyUploadAllowedOnMain(expectedSessionEpoch, decision.frameEpoch, selGen)
                    }
                    inFlightJob = scope.launch(Dispatchers.Default + guard) {
                        processStableFrame(
                            roiBitmap = roiBitmap,
                            roiPixels = pixels,
                            roiWidth = w,
                            roiHeight = h,
                            frameHash = hash,
                            expectedSessionEpoch = expectedSessionEpoch,
                            expectedFrameEpoch = decision.frameEpoch,
                            expectedSelectionGen = selGen,
                            region = reg,
                            targetWindowId = currentAnchor.windowId,
                        )
                    }
                }
            }
        } finally {
            if (!ownershipTransferred && !roiBitmap.isRecycled) {
                roiBitmap.recycle()
            }
        }
    }

    private suspend fun captureRegionBitmap(
        expectedSessionEpoch: Long,
        currentAnchor: TargetWindowAnchor,
        region: RegionRect,
    ): Bitmap? {
        val bridge = hostBridge ?: return null
        if (isApi34WindowCapture()) {
            val res = accessibilityScheduler.captureWindow(currentAnchor.windowId)
            return when (res) {
                is ScreenCaptureResult.Success -> {
                    val mapping = TargetWindowResolver.computeVerifiedCrop(
                        anchor = currentAnchor,
                        effectiveRegion = region,
                        bitmapWidth = res.bitmap.width,
                        bitmapHeight = res.bitmap.height,
                    )
                    if (mapping == null) {
                        res.bitmap.recycle()
                        addPauseReasonOnMain(PauseReason.GEOMETRY_UNVERIFIED)
                        null
                    } else {
                        cropRegionTransferOwnership(
                            source = res.bitmap,
                            left = mapping.cropRect.left,
                            top = mapping.cropRect.top,
                            width = mapping.cropRect.width,
                            height = mapping.cropRect.height,
                            maxSide = MAX_ROI_SIDE_PX,
                        )
                    }
                }
                ScreenCaptureResult.SecureWindow -> {
                    publishUiState(errorHint = app.getString(R.string.auto_translate_secure_window))
                    addPauseReasonOnMain(PauseReason.WINDOW_LOST)
                    null
                }
                ScreenCaptureResult.InvalidWindow, ScreenCaptureResult.AccessLost -> {
                    addPauseReasonOnMain(PauseReason.WINDOW_LOST)
                    null
                }
                ScreenCaptureResult.Busy, ScreenCaptureResult.NoNewFrame -> null
                else -> null
            }
        }

        // API 30-33 Accessibility full-screen capture (hide strictly AFTER scheduler acquires mutex & rate-limit wait)
        if (useAccessibilityCapture) {
            val res = captureHideMutex.withLock {
                accessibilityScheduler.captureAutoWatchFullscreen(
                    beforeAttempt = {
                        overlayWindow.setHiddenForCapture(true)
                        if (!bridge.hideAssistiveUiForCapture()) {
                            addPauseReasonOnMain(PauseReason.CLEAN_FRAME_FAILED)
                            throw CancellationException("Could not hide translation overlays")
                        }
                    },
                    afterAttempt = {
                        overlayWindow.setHiddenForCapture(false)
                        bridge.restoreAssistiveUiAfterCapture()
                        syncOverlayViewOnMain()
                    },
                )
            }
            return when (res) {
                is ScreenCaptureResult.Success -> {
                    val mapping = TargetWindowResolver.computeVerifiedCrop(
                        anchor = currentAnchor,
                        effectiveRegion = region,
                        bitmapWidth = res.bitmap.width,
                        bitmapHeight = res.bitmap.height,
                    )
                    if (mapping == null) {
                        res.bitmap.recycle()
                        addPauseReasonOnMain(PauseReason.GEOMETRY_UNVERIFIED)
                        null
                    } else {
                        cropRegionTransferOwnership(
                            source = res.bitmap,
                            left = mapping.cropRect.left,
                            top = mapping.cropRect.top,
                            width = mapping.cropRect.width,
                            height = mapping.cropRect.height,
                            maxSide = MAX_ROI_SIDE_PX,
                        )
                    }
                }
                ScreenCaptureResult.SecureWindow -> {
                    publishUiState(errorHint = app.getString(R.string.auto_translate_secure_window))
                    addPauseReasonOnMain(PauseReason.WINDOW_LOST)
                    null
                }
                else -> null
            }
        }

        // API 26-33 Continuous MediaProjection capture
        val handle = activeProjectionHandle ?: return null
        return captureHideMutex.withLock {
            if (sessionEpoch != expectedSessionEpoch) return@withLock null
            try {
                overlayWindow.setHiddenForCapture(true)
                if (!bridge.hideAssistiveUiForCapture()) {
                    addPauseReasonOnMain(PauseReason.CLEAN_FRAME_FAILED)
                    return@withLock null
                }
                when (val res = handle.captureCroppedFrame(region, timeoutMs = 1_200L)) {
                    is ScreenCaptureResult.Success -> {
                        // Scale down if ROI exceeds MAX_ROI_SIDE_PX
                        cropRegionTransferOwnership(
                            source = res.bitmap,
                            left = 0,
                            top = 0,
                            width = res.bitmap.width,
                            height = res.bitmap.height,
                            maxSide = MAX_ROI_SIDE_PX,
                        )
                    }
                    ScreenCaptureResult.NoNewFrame, is ScreenCaptureResult.Failed -> {
                        consecutiveCleanFrameFails++
                        if (consecutiveCleanFrameFails >= MAX_CONSECUTIVE_CLEAN_FRAME_FAILS) {
                            addPauseReasonOnMain(PauseReason.CLEAN_FRAME_FAILED)
                        }
                        null
                    }
                    else -> null
                }
            } finally {
                overlayWindow.setHiddenForCapture(false)
                bridge.restoreAssistiveUiAfterCapture()
                syncOverlayViewOnMain()
            }
        }
    }

    private suspend fun processStableFrame(
        roiBitmap: Bitmap,
        roiPixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        frameHash: FrameHash,
        expectedSessionEpoch: Long,
        expectedFrameEpoch: Long,
        expectedSelectionGen: Long,
        region: RegionRect,
        targetWindowId: Int,
    ) {
        val settings = settingsStore.settingsFlow.first { !it.init }
        val mode = settings.screenshotOcrMode
        val targetLocale = Locale.forLanguageTag(settings.translateTargetLanguage.ifBlank { "zh-CN" })
        val effectiveModelId = if (mode == ScreenshotOcrMode.VISION_MODEL) {
            settings.translateVisionModelId ?: settings.translateModeId
        } else {
            settings.translateModeId
        }
        val cacheScope = AutoTranslateCacheScope(
            targetWindowId = targetWindowId,
            selectionGeneration = expectedSelectionGen,
            targetLanguageTag = targetLocale.toLanguageTag(),
            effectiveModelId = effectiveModelId,
            ocrMode = mode,
            translateThinkingBudget = settings.translateThinkingBudget,
            cliRevision = settings.providers.filterIsInstance<me.rerere.ai.provider.ProviderSetting.AntigravityCli>()
                .firstOrNull { p -> p.models.any { it.id == effectiveModelId } }?.sourceRevision,
            cliEffort = if (mode == ScreenshotOcrMode.VISION_MODEL && settings.translateVisionModelId != null)
                settings.translateVisionCliEffort else settings.translateCliEffort,
        )
        blockCache.updateScope(cacheScope)

        val scaleToRegionX = region.width.toFloat() / roiWidth.toFloat()
        val scaleToRegionY = region.height.toFloat() / roiHeight.toFloat()

        try {
            if (mode == ScreenshotOcrMode.OFFLINE_PADDLE) {
                val ocrResult: List<OcrTextBlock>
                val blockColors: List<SampledColors>
                val wholeColors: SampledColors
                try {
                    val recognized = ocrRuntime.recognize(roiBitmap, ownerToken = activeWatchToken)
                    ocrResult = recognized.blocks
                    val sampleGrid = ColorSampleGrid(roiWidth, roiHeight, roiPixels)
                    wholeColors = BlockColorSampler.sampleWholeRegion(sampleGrid)
                    blockColors = ocrResult.map { b ->
                        BlockColorSampler.sampleBlock(sampleGrid, b.left, b.top, b.right, b.bottom)
                    }
                } finally {
                    // Recycle ROI bitmap immediately after local OCR + color sampling, BEFORE network call (B7)
                    if (!roiBitmap.isRecycled) roiBitmap.recycle()
                }

                if (ocrResult.isEmpty()) {
                    commitFrameOnMain(
                        expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen, frameHash,
                        snapshot = null, complete = true, errorHint = null,
                    )
                    return
                }

                // Partition against LRU cache & deduplicate uncached unique source texts
                val uncachedUnique = LinkedHashMap<String, Int>()
                val requestItems = ArrayList<Pair<Int, String>>()
                for (block in ocrResult) {
                    val key = block.text.trim()
                    if (key.isEmpty()) continue
                    if (blockCache.get(key) == null && key !in uncachedUnique) {
                        val id = requestItems.size
                        uncachedUnique[key] = id
                        requestItems.add(id to key)
                    }
                }

                var batchComplete = true
                var errorHint: String? = null
                if (requestItems.isNotEmpty()) {
                    // Checkpoint 3: verify window, lockscreen & epoch right BEFORE uploading OCR text (B3)
                    if (!verifyUploadAllowedOnMain(expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen)) {
                        return
                    }
                    val batchRes = lazyTranslationHandler.value.translateAutoWatchBatch(
                        settings = settings,
                        items = requestItems,
                        targetLanguage = targetLocale,
                    )
                    if (!verifyUploadAllowedOnMain(expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen)) return
                    val newEntries = LinkedHashMap<String, String>()
                    for ((srcKey, id) in uncachedUnique) {
                        val trans = batchRes.translations[id]
                        if (!trans.isNullOrBlank()) {
                            newEntries[srcKey] = trans
                        }
                    }
                    if (newEntries.isNotEmpty()) {
                        blockCache.putAll(newEntries, cacheScope)
                    }
                    batchComplete = batchRes.complete
                    if (!batchComplete) {
                        errorHint = app.getString(R.string.auto_translate_partial_failed)
                    }
                }

                if (!verifyUploadAllowedOnMain(expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen)) return
                val renderedBlocks = ArrayList<RenderedTextBlock>(ocrResult.size)
                for (idx in ocrResult.indices) {
                    val b = ocrResult[idx]
                    val key = b.text.trim()
                    val trans = blockCache.get(key) ?: continue
                    val col = blockColors[idx]
                    renderedBlocks.add(
                        RenderedTextBlock(
                            sourceText = key,
                            translatedText = trans,
                            leftPx = b.left * scaleToRegionX,
                            topPx = b.top * scaleToRegionY,
                            rightPx = b.right * scaleToRegionX,
                            bottomPx = b.bottom * scaleToRegionY,
                            bgColor = col.backgroundColor,
                            textColor = col.textColor,
                        ),
                    )
                }

                val snapshot = if (renderedBlocks.isEmpty()) {
                    null
                } else {
                    RenderedFrameSnapshot(
                        blocks = renderedBlocks,
                        wholeRegionText = renderedBlocks.joinToString("\n") { it.translatedText },
                        wholeBgColor = wholeColors.backgroundColor,
                        wholeTextColor = wholeColors.textColor,
                        forceWholeRegion = false,
                    )
                }

                commitFrameOnMain(
                    expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen, frameHash,
                    snapshot = snapshot,
                    complete = batchComplete,
                    errorHint = if (renderedBlocks.isEmpty() && !batchComplete) {
                        app.getString(R.string.auto_translate_translate_failed)
                    } else {
                        errorHint
                    },
                )
            } else {
                // Vision model path: enforce hard privacy check BEFORE encoding or uploading!
                if (!privilegeLocal.state.value.screenshotVisionPrivacyAccepted) {
                    if (!roiBitmap.isRecycled) roiBitmap.recycle()
                    onSystemPauseEvent(PauseReason.VISION_CONSENT_NEEDED)
                    return
                }

                val colorGrid: ColorSampleGrid
                val dataUri: String
                try {
                    colorGrid = ColorSampleGrid.downsample(roiPixels, roiWidth, roiHeight)
                    dataUri = TranslationHandler.encodeBitmapToVisionDataUri(
                        bitmap = roiBitmap,
                        maxSide = VISION_MAX_SIDE_PX,
                        jpegQuality = 85,
                    )
                } finally {
                    // Recycle ROI bitmap immediately BEFORE network wait; only <=230 KB ColorSampleGrid stays (B7)
                    if (!roiBitmap.isRecycled) roiBitmap.recycle()
                }

                // Checkpoint 3: verify window, lockscreen & epoch right BEFORE uploading image (B3)
                if (!verifyUploadAllowedOnMain(expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen)) {
                    return
                }

                when (val parsed = lazyTranslationHandler.value.translateAutoWatchVision(settings, dataUri, targetLocale)) {
                    AutoVisionParsed.Empty -> {
                        commitFrameOnMain(
                            expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen, frameHash,
                            snapshot = null, complete = true, errorHint = null,
                        )
                    }
                    is AutoVisionParsed.PerBlock -> {
                        val wholeColors = BlockColorSampler.sampleWholeRegion(colorGrid)
                        val renderedBlocks = parsed.blocks.map { blk ->
                            val l = blk.left ?: 0
                            val t = blk.top ?: 0
                            val r = blk.right ?: 1000
                            val b = blk.bottom ?: 1000
                            val col = BlockColorSampler.sampleNormalizedBlock(colorGrid, l, t, r, b)
                            RenderedTextBlock(
                                sourceText = blk.source,
                                translatedText = blk.translation,
                                leftPx = (l / 1000f) * region.width,
                                topPx = (t / 1000f) * region.height,
                                rightPx = (r / 1000f) * region.width,
                                bottomPx = (b / 1000f) * region.height,
                                bgColor = col.backgroundColor,
                                textColor = col.textColor,
                            )
                        }
                        val snapshot = RenderedFrameSnapshot(
                            blocks = renderedBlocks,
                            wholeRegionText = renderedBlocks.joinToString("\n") { it.translatedText },
                            wholeBgColor = wholeColors.backgroundColor,
                            wholeTextColor = wholeColors.textColor,
                            forceWholeRegion = false,
                        )
                        commitFrameOnMain(
                            expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen, frameHash,
                            snapshot = snapshot, complete = true, errorHint = null,
                        )
                    }
                    is AutoVisionParsed.WholeRegion -> {
                        val wholeColors = BlockColorSampler.sampleWholeRegion(colorGrid)
                        val renderedBlocks = parsed.blocks.map { blk ->
                            RenderedTextBlock(
                                sourceText = blk.source,
                                translatedText = blk.translation,
                                leftPx = 0f,
                                topPx = 0f,
                                rightPx = region.width.toFloat(),
                                bottomPx = region.height.toFloat(),
                                bgColor = wholeColors.backgroundColor,
                                textColor = wholeColors.textColor,
                            )
                        }
                        val snapshot = RenderedFrameSnapshot(
                            blocks = renderedBlocks,
                            wholeRegionText = renderedBlocks.joinToString("\n") { it.translatedText },
                            wholeBgColor = wholeColors.backgroundColor,
                            wholeTextColor = wholeColors.textColor,
                            forceWholeRegion = true,
                        )
                        commitFrameOnMain(
                            expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen, frameHash,
                            snapshot = snapshot, complete = true, errorHint = null,
                        )
                    }
                    is AutoVisionParsed.Failed -> {
                        commitFrameOnMain(
                            expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen, frameHash,
                            snapshot = null,
                            complete = false,
                            errorHint = app.getString(R.string.auto_translate_translate_failed),
                            keepPreviousSnapshotOnFail = true,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            if (!roiBitmap.isRecycled) roiBitmap.recycle()
            throw e
        } catch (_: OfflineOcrNotInstalledException) {
            if (!roiBitmap.isRecycled) roiBitmap.recycle()
            commitFrameOnMain(
                expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen, frameHash,
                snapshot = null,
                complete = false,
                errorHint = app.getString(R.string.screenshot_translate_offline_missing_hint),
                keepPreviousSnapshotOnFail = true,
            )
        } catch (_: Throwable) {
            if (!roiBitmap.isRecycled) roiBitmap.recycle()
            commitFrameOnMain(
                expectedSessionEpoch, expectedFrameEpoch, expectedSelectionGen, frameHash,
                snapshot = null,
                complete = false,
                errorHint = app.getString(R.string.auto_translate_translate_failed),
                keepPreviousSnapshotOnFail = true,
            )
        }
    }

    private suspend fun verifyUploadAllowedOnMain(
        expectedSessionEpoch: Long,
        expectedFrameEpoch: Long,
        expectedSelectionGen: Long,
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        if (sessionEpoch != expectedSessionEpoch ||
            detector.frameEpoch != expectedFrameEpoch ||
            selectionGeneration != expectedSelectionGen ||
            !_uiState.value.isWatching
        ) {
            return@withContext false
        }
        if (screenCaptureManager.isScreenLockedOrOff()) {
            addPauseReasonOnMain(PauseReason.SCREEN_OFF)
            return@withContext false
        }
        checkWatchWindowHealthOnMain() is WatchVerifyResult.Ok
    }

    private suspend fun commitFrameOnMain(
        expectedSessionEpoch: Long,
        expectedFrameEpoch: Long,
        expectedSelectionGen: Long,
        frameHash: FrameHash,
        snapshot: RenderedFrameSnapshot?,
        complete: Boolean,
        errorHint: String?,
        keepPreviousSnapshotOnFail: Boolean = false,
    ) = withContext(Dispatchers.Main.immediate) {
        if (sessionEpoch != expectedSessionEpoch ||
            selectionGeneration != expectedSelectionGen ||
            !_uiState.value.isWatching
        ) {
            return@withContext
        }
        val accepted = if (complete) {
            detector.markCommitted(frameHash, expectedFrameEpoch)
        } else {
            detector.markFailed(frameHash, expectedFrameEpoch, SystemClock.elapsedRealtime())
        }
        if (!accepted) return@withContext

        if (complete) {
            committedSnapshot = snapshot
            publishUiState(
                isProcessing = false,
                errorHint = null,
                snapshotOverride = snapshot,
                clearSnapshot = snapshot == null,
            )
        } else {
            if (snapshot != null && !keepPreviousSnapshotOnFail) {
                publishUiState(
                    isProcessing = false,
                    errorHint = errorHint,
                    snapshotOverride = snapshot,
                )
            } else {
                publishUiState(isProcessing = false, errorHint = errorHint)
            }
        }
        syncOverlayViewOnMain()
    }

    private fun isAccessibilityQualifiedForAutoWatch(): Boolean {
        val status = RikkihubAccessibilityService.status.value
        if (!status.canObserveWindows()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !status.canTakeScreenshot) {
            return false
        }
        return RikkihubAccessibilityService.activeInstance != null
    }

    private fun isApi34WindowCapture(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    private fun computeNextSampleDelayMs(firstResample: Boolean): Long {
        val api = Build.VERSION.SDK_INT
        return if (firstResample) {
            when {
                api >= Build.VERSION_CODES.S -> 400L
                api == Build.VERSION_CODES.R -> 1_100L
                else -> 800L
            }
        } else {
            if (api == Build.VERSION_CODES.R) 1_100L else 1_000L
        }
    }

    private fun allOwnOverlayRects(): List<RegionRect> {
        val out = ArrayList<RegionRect>()
        hostBridge?.getOwnOverlayRects()?.let { out.addAll(it) }
        overlayWindow.currentMountedScreenRect()?.let { out.add(it) }
        return out
    }

    private fun registerWatchMonitorsLocked() {
        if (!screenOffRegistered) {
            runCatching {
                ContextCompat.registerReceiver(
                    app,
                    screenOffReceiver,
                    IntentFilter(Intent.ACTION_SCREEN_OFF),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                screenOffRegistered = true
            }
        }
        if (!displayListenerRegistered) {
            app.getSystemService(DisplayManager::class.java)
                ?.registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true
        }
        if (!a11yListenersRegistered) {
            RikkihubAccessibilityService.addDisconnectListener(a11yDisconnectListener)
            RikkihubAccessibilityService.addWindowEventListener(a11yWindowEventListener)
            a11yListenersRegistered = true
        }
    }

    private fun unregisterWatchMonitorsLocked() {
        if (screenOffRegistered) {
            screenOffRegistered = false
            runCatching { app.unregisterReceiver(screenOffReceiver) }
        }
        if (displayListenerRegistered) {
            displayListenerRegistered = false
            runCatching {
                app.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
            }
        }
        if (a11yListenersRegistered) {
            a11yListenersRegistered = false
            RikkihubAccessibilityService.removeDisconnectListener(a11yDisconnectListener)
            RikkihubAccessibilityService.removeWindowEventListener(a11yWindowEventListener)
        }
    }

    private suspend fun releaseActiveCaptureTransportLocked() {
        val fgs = activeFgsToken
        activeFgsToken = 0L
        if (fgs != 0L) {
            AutoTranslateFgsHub.invalidateToken(app, fgs)
        }
        val reqId = activeProjectionRequestId
        val handle = activeProjectionHandle
        activeProjectionRequestId = null
        activeProjectionHandle = null
        if (reqId != null) {
            MediaProjectionHub.stopSessionAndAwaitClosed(reqId, ProjectionMode.CONTINUOUS)
        } else {
            handle?.stop()
        }
    }

    private fun updateNotificationPausedOnMain(paused: Boolean) {
        if (activeFgsToken != 0L) {
            AutoTranslateFgsHub.updatePaused(app, activeFgsToken, paused)
        }
        activeProjectionHandle?.updateNotificationPaused(paused)
    }

    private fun syncOverlayViewOnMain() {
        val st = _uiState.value
        overlayWindow.updateRenderState(
            snapshot = if (st.isPaused) null else st.snapshot,
            paused = st.isPaused,
            wholeRegionMode = st.effectiveWholeRegion,
            drawSentinel = !isApi34WindowCapture(),
        )
    }

    private fun publishUiState(
        isProcessing: Boolean = _uiState.value.isProcessing,
        errorHint: String? = _uiState.value.errorHint,
        snapshotOverride: RenderedFrameSnapshot? = _uiState.value.snapshot,
        clearSnapshot: Boolean = false,
    ) {
        val phase = when {
            effectiveRegion == null -> AutoWatchPhase.IDLE
            pauseReasons.isNotEmpty() -> AutoWatchPhase.PAUSED
            else -> AutoWatchPhase.WATCHING
        }
        _uiState.value = AutoWatchUiState(
            phase = phase,
            pauseReasons = pauseReasons.toSet(),
            region = effectiveRegion,
            displayMode = displayMode,
            isProcessing = isProcessing,
            errorHint = errorHint,
            snapshot = if (clearSnapshot) null else snapshotOverride,
        )
    }

    private fun readCurrentDisplayRotation(): Int {
        val dm = app.getSystemService(DisplayManager::class.java)
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) return display.rotation
        @Suppress("DEPRECATION")
        return app.getSystemService(WindowManager::class.java)?.defaultDisplay?.rotation ?: Surface.ROTATION_0
    }

    private suspend fun awaitSurfaceFlingerCommit() {
        withTimeoutOrNull(1_000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                val ch = Choreographer.getInstance()
                ch.postFrameCallback {
                    ch.postFrameCallback {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
        }
        delay(65L)
    }

    private data class SettingWatchKey(
        val targetLang: String,
        val translateModelId: kotlin.uuid.Uuid,
        val visionModelId: kotlin.uuid.Uuid?,
        val translationEffort: String?,
        val visionEffort: String?,
        val cliRevision: String?,
        val ocrMode: ScreenshotOcrMode,
        val thinkingBudget: Int,
    )

    companion object {
        private const val MAX_ROI_SIDE_PX = 1920
        private const val VISION_MAX_SIDE_PX = 1280
        private const val MAX_CONSECUTIVE_CLEAN_FRAME_FAILS = 3
    }
}

package me.rerere.rikkihub.service.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.service.AssistiveKeepAliveCoordinator
import me.rerere.rikkihub.service.autotranslate.RegionRect
import me.rerere.rikkihub.service.autotranslate.WindowSnapshot
import me.rerere.rikkihub.ui.floating.assistive.AssistiveSelectionStore
import org.koin.android.ext.android.inject
import java.util.concurrent.CopyOnWriteArraySet

internal data class AssistiveAccessibilityStatus(
    val keepAliveConnected: Boolean = false,
    val canRetrieveWindowContent: Boolean = false,
    val canRetrieveInteractiveWindows: Boolean = false,
    val selectionReadable: Boolean = false,
    val canTakeScreenshot: Boolean = false,
) {
    fun canObserveWindows(): Boolean =
        keepAliveConnected && canRetrieveWindowContent && canRetrieveInteractiveWindows
}

internal data class AccessibilityWindowSignal(
    val eventType: Int,
    val windowId: Int,
    val packageName: String?,
    val isFullScreen: Boolean,
    val windowChanges: Int,
) {
    companion object {
        const val WINDOW_CHANGES_UNKNOWN = -1
    }
}

class RikkihubAccessibilityService : AccessibilityService() {
    private val local: PrivilegeLocalStore by inject()
    private val coordinator: AssistiveKeepAliveCoordinator by inject()
    private val scope: AppScope by inject()
    private val selections get() = AssistiveSelectionStore.shared
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private var localObserver: Job? = null
    private var bound = false

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) selections.clear()
        }
    }
    private val enabledObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refreshStatus()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        if (!bound) {
            bound = true
            ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
            contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, enabledObserver)
            contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED), false, enabledObserver)
            localObserver = scope.launch {
                combine(local.state, coordinator.ballEnabled) { config, enabled ->
                    enabled && !config.userStoppedAssistiveBall && config.accessibilitySelectionCapture
                }.distinctUntilChanged().collect { refreshStatus() }
            }
        }
        refreshStatus()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!coordinator.ballEnabled.value || local.state.value.userStoppedAssistiveBall) return
        val eventType = event.eventType
        val hasWindowWatchers = windowEventListeners.isNotEmpty()
        val selectionActive = current.value.selectionReadable && local.state.value.accessibilitySelectionCapture

        // Avoid redundant keyguard/power IPC on rapid TYPE_WINDOWS_CHANGED when idle
        if (!hasWindowWatchers && !selectionActive) {
            if (eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                val sensitiveEvent = event.isPassword || (Build.VERSION.SDK_INT >= 34 && event.isAccessibilityDataSensitive)
                if (sensitiveEvent) selections.clear()
            }
            return
        }

        val locked = keyguard.isKeyguardLocked || !power.isInteractive
        val sensitiveEvent = event.isPassword || (Build.VERSION.SDK_INT >= 34 && event.isAccessibilityDataSensitive)
        if (selections.clearIfPrivate(locked, sensitiveEvent)) {
            if (hasWindowWatchers &&
                (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED || eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            ) {
                dispatchWindowSignal(event)
            }
            return
        }

        // Dispatch lightweight window signals BEFORE selectionReadable guard (astra #13 / S1).
        if (hasWindowWatchers &&
            (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED || eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        ) {
            dispatchWindowSignal(event)
        }

        if (!selectionActive) return
        if (!handleSelectionEventMetadata(
                store = selections,
                eventType = eventType,
                eventPackageName = event.packageName?.toString(),
                windowId = event.windowId,
                ownPackageName = packageName,
                className = event.className?.toString(),
                isFullScreen = event.isFullScreen,
            )
        ) {
            return
        }
        val pkg = event.packageName?.toString() ?: return
        val windowId = event.windowId
        // Read only the event's source node on selection changes. Never query IPC on window transitions.
        val source = event.source
        try {
            val sensitive = source != null && (source.isPassword || isPasswordInput(source.inputType) ||
                (Build.VERSION.SDK_INT >= 34 && source.isAccessibilityDataSensitive))
            if (selections.clearIfPrivate(locked = false, sensitive = sensitive)) return
            val text = if (source == null || source.isShowingHintText) null
            else selectedText(source.text, source.hintText, event.fromIndex, event.toIndex)
            selections.capture(text, pkg, windowId)
        } finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) source?.recycle()
        }
    }

    private fun dispatchWindowSignal(event: AccessibilityEvent) {
        val changes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            event.windowChanges
        } else {
            AccessibilityWindowSignal.WINDOW_CHANGES_UNKNOWN
        }
        val signal = AccessibilityWindowSignal(
            eventType = event.eventType,
            windowId = event.windowId,
            packageName = event.packageName?.toString(),
            isFullScreen = event.isFullScreen,
            windowChanges = changes,
        )
        for (listener in windowEventListeners) {
            runCatching { listener(signal) }
        }
    }

    internal fun snapshotInteractiveWindows(
        displayId: Int = Display.DEFAULT_DISPLAY,
        includeRootPackage: Boolean = false,
    ): List<WindowSnapshot>? {
        if (!bound || activeInstance !== this) return null
        val rawWindows: List<AccessibilityWindowInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                windowsOnAllDisplays.get(displayId) ?: emptyList()
            } else {
                if (displayId == Display.DEFAULT_DISPLAY) windows else emptyList()
            }
        }.getOrNull() ?: return null

        val out = ArrayList<WindowSnapshot>(rawWindows.size)
        val tmpBounds = Rect()
        val tmpRegion = Region()
        val tmpPiece = Rect()
        for (w in rawWindows) {
            try {
                w.getBoundsInScreen(tmpBounds)
                val bounds = RegionRect(tmpBounds.left, tmpBounds.top, tmpBounds.right, tmpBounds.bottom)
                val regionRects = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    tmpRegion.setEmpty()
                    w.getRegionInScreen(tmpRegion)
                    val pieces = ArrayList<RegionRect>()
                    val iter = RegionIterator(tmpRegion)
                    while (iter.next(tmpPiece)) {
                        if (!tmpPiece.isEmpty) {
                            pieces.add(RegionRect(tmpPiece.left, tmpPiece.top, tmpPiece.right, tmpPiece.bottom))
                        }
                    }
                    pieces
                } else {
                    if (bounds.isEmpty) emptyList() else listOf(bounds)
                }
                val parent = w.parent
                val hasParent = parent != null
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT < 33) parent?.recycle()

                val pkg = if (includeRootPackage) {
                    val root = runCatching { w.root }.getOrNull()
                    try {
                        root?.packageName?.toString()
                    } finally {
                        @Suppress("DEPRECATION")
                        if (Build.VERSION.SDK_INT < 33) root?.recycle()
                    }
                } else {
                    null
                }
                val winDisplayId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    w.displayId
                } else {
                    Display.DEFAULT_DISPLAY
                }
                out.add(
                    WindowSnapshot(
                        windowId = w.id,
                        type = w.type,
                        layer = w.layer,
                        bounds = bounds,
                        regionRects = regionRects,
                        hasParent = hasParent,
                        isPip = w.isInPictureInPictureMode,
                        displayId = winDisplayId,
                        packageName = pkg,
                    ),
                )
            } finally {
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT < 33) runCatching { w.recycle() }
            }
        }
        return out
    }

    override fun onInterrupt() = selections.clear()

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun refreshStatus() {
        if (activeInstance !== this) return
        val manager = getSystemService(AccessibilityManager::class.java)
        val connected = bound && manager.isEnabled &&
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                val service = it.resolveInfo.serviceInfo
                service.packageName == packageName && service.name == javaClass.name
            }
        val info = serviceInfo
        val capabilities = info?.capabilities ?: 0
        val flags = info?.flags ?: 0
        val windowContent = connected && (capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT) != 0
        val interactiveWindows = connected && (flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0
        val screenshotCapable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            connected &&
            (capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
        val config = local.state.value
        val readable = windowContent && coordinator.ballEnabled.value &&
            !config.userStoppedAssistiveBall && config.accessibilitySelectionCapture
        if (!readable) selections.clear()
        val justConnected = connected && !current.value.keepAliveConnected
        current.value = AssistiveAccessibilityStatus(
            keepAliveConnected = connected,
            canRetrieveWindowContent = windowContent,
            canRetrieveInteractiveWindows = interactiveWindows,
            selectionReadable = readable,
            canTakeScreenshot = screenshotCapable,
        )
        if (justConnected) coordinator.accessibilityConnected()
    }

    private fun disconnect() {
        if (bound) {
            bound = false
            localObserver?.cancel()
            localObserver = null
            runCatching { unregisterReceiver(screenOff) }
            runCatching { contentResolver.unregisterContentObserver(enabledObserver) }
        }
        if (activeInstance === this) {
            activeInstance = null
            current.value = AssistiveAccessibilityStatus()
            selections.clear()
            for (listener in disconnectListeners) {
                runCatching { listener(this) }
            }
        }
    }

    companion object {
        private val current = MutableStateFlow(AssistiveAccessibilityStatus())
        internal val status = current.asStateFlow()

        @Volatile
        internal var activeInstance: RikkihubAccessibilityService? = null
            private set

        private val disconnectListeners = CopyOnWriteArraySet<(RikkihubAccessibilityService) -> Unit>()
        private val windowEventListeners = CopyOnWriteArraySet<(AccessibilityWindowSignal) -> Unit>()

        internal fun addDisconnectListener(listener: (RikkihubAccessibilityService) -> Unit) {
            disconnectListeners.add(listener)
        }

        internal fun removeDisconnectListener(listener: (RikkihubAccessibilityService) -> Unit) {
            disconnectListeners.remove(listener)
        }

        internal fun addWindowEventListener(listener: (AccessibilityWindowSignal) -> Unit) {
            windowEventListeners.add(listener)
        }

        internal fun removeWindowEventListener(listener: (AccessibilityWindowSignal) -> Unit) {
            windowEventListeners.remove(listener)
        }
    }
}

internal fun handleSelectionEventMetadata(
    store: AssistiveSelectionStore,
    eventType: Int,
    eventPackageName: String?,
    windowId: Int,
    ownPackageName: String,
    className: String?,
    isFullScreen: Boolean,
): Boolean {
    val selectionChanged = eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
    if (!selectionChanged && eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return false
    val pkg = eventPackageName ?: run {
        store.clear()
        return false
    }
    store.onWindowChanged(pkg, windowId, ownPackageName, className, isFullScreen)
    return selectionChanged
}

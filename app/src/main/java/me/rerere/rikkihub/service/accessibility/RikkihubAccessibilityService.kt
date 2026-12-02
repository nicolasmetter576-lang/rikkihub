package me.rerere.rikkihub.service.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.service.AssistiveKeepAliveCoordinator
import me.rerere.rikkihub.ui.floating.assistive.AssistiveSelectionStore
import org.koin.android.ext.android.inject

internal data class AssistiveAccessibilityStatus(
    val keepAliveConnected: Boolean = false,
    val selectionReadable: Boolean = false,
)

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
        if (!bound) {
            bound = true
            ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
            contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, enabledObserver)
            contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED), false, enabledObserver)
            localObserver = scope.launch { local.state.collect { refreshStatus() } }
        }
        refreshStatus()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val locked = keyguard.isKeyguardLocked || !power.isInteractive
        val sensitiveEvent = event.isPassword || (Build.VERSION.SDK_INT >= 34 && event.isAccessibilityDataSensitive)
        if (selections.clearIfPrivate(locked, sensitiveEvent)) return
        if (!current.value.selectionReadable || !local.state.value.accessibilitySelectionCapture) return
        val pkg = event.packageName?.toString() ?: return selections.clear()
        val windowId = event.windowId
        val selectionChanged = event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
        if (!selectionChanged && event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        selections.onWindowChanged(pkg, windowId, packageName, event.className?.toString())
        if (!selectionChanged) return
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
        val manager = getSystemService(AccessibilityManager::class.java)
        val connected = bound && manager.isEnabled &&
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                val service = it.resolveInfo.serviceInfo
                service.packageName == packageName && service.name == javaClass.name
            }
        val windowContent = ((serviceInfo?.capabilities ?: 0) and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT) != 0
        val readable = connected && windowContent && local.state.value.accessibilitySelectionCapture
        if (!readable) selections.clear()
        val justConnected = connected && !current.value.keepAliveConnected
        current.value = AssistiveAccessibilityStatus(connected, readable)
        if (justConnected) coordinator.accessibilityConnected()
    }

    private fun disconnect() {
        if (bound) {
            bound = false
            localObserver?.cancel()
            unregisterReceiver(screenOff)
            contentResolver.unregisterContentObserver(enabledObserver)
        }
        current.value = AssistiveAccessibilityStatus()
        selections.clear()
    }

    companion object {
        private val current = MutableStateFlow(AssistiveAccessibilityStatus())
        internal val status = current.asStateFlow()
    }
}

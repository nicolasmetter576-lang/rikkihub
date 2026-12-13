package me.rerere.rikkihub.service

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.data.privilege.PrivilegeService
import me.rerere.rikkihub.data.privilege.PrivilegedOp
import me.rerere.rikkihub.data.privilege.RootAuthorization
import me.rerere.rikkihub.service.accessibility.RikkihubAccessibilityService
import me.rerere.rikkihub.ui.floating.assistive.AssistiveBallWindowController
import me.rerere.rikkihub.ui.floating.assistive.AssistiveSelectionStore

internal class AssistiveKeepAliveCoordinator(
    private val app: Context,
    private val scope: AppScope,
    private val settings: SettingsStore,
    private val local: PrivilegeLocalStore,
    private val privilege: PrivilegeService,
    private val ball: AssistiveBallWindowController,
) {
    val ballEnabled = ball.enabledState
    private val changes = Mutex()
    private var rootWork: Job? = null
    private var scheduledToken: String? = null
    private var mountAfterRoot = false

    init {
        scope.launch {
            settings.settingsFlow.filter { !it.init }.map { it.assistiveBall.enabled }.distinctUntilChanged().collect {
                // A pending backup restore can replace the portable enabled setting.
                if (!it) changes.withLock {
                    if (!settings.settingsFlow.value.assistiveBall.enabled) {
                        val hadWatchdog = local.state.value.watchdogToken != null
                        local.setWatchdogArmed(false)
                        if (hadWatchdog) syncRoot()
                        AssistiveKeepAliveService.recheck(app)
                    }
                }
            }
        }
    }

    fun setBallEnabled(enabled: Boolean, imported: AssistiveBallConfig? = null): Job = scope.launch {
        changes.withLock {
            val enable = enabled && (imported == null || !local.state.value.userStoppedAssistiveBall)
            if (enable) {
                settings.update { it.copy(assistiveBall = (imported ?: it.assistiveBall).copy(enabled = true)) }
                local.update { it.copy(userStoppedAssistiveBall = false) }
                prepareRoot()
            } else {
                stopBall(imported)
            }
        }
        // Shown at once even with no activity open (the quick settings tile), as a background start is. The ball must
        // have applied the switch first: catching up on the states in between drops the background mount.
        if (enabled && Settings.canDrawOverlays(app)) {
            withTimeoutOrNull(1_000) { ball.enabledState.first { it } }
            mountAndStartForeground(readyConfig())
        } else if (enabled) {
            startForegroundIfWanted()
        }
    }

    fun setForegroundKeepAlive(enabled: Boolean) = scope.launch {
        local.update { it.copy(keepAliveForegroundService = enabled) }
        if (enabled) startForegroundIfWanted() else AssistiveKeepAliveService.recheck(app)
    }

    fun setSelectionCapture(enabled: Boolean) = scope.launch {
        if (!enabled) AssistiveSelectionStore.shared.clear()
        local.update { it.copy(accessibilitySelectionCapture = enabled) }
    }

    fun setRootEnabled(enabled: Boolean) = scope.launch {
        val arming = changes.withLock {
            local.update { it.copy(rootEnabled = enabled) }
            if (enabled) {
                prepareRoot()
                local.state.value.watchdogToken != null
            } else {
                syncRoot()
                false
            }
        }
        if (enabled && !arming && privilege.requestRoot()) changes.withLock { prepareRoot() }
    }

    fun setRootKeepAlive(enabled: Boolean) = scope.launch {
        changes.withLock {
            local.update { it.copy(rootKeepAliveEnabled = enabled) }
            if (enabled) prepareRoot() else syncRoot()
        }
    }

    fun recheckRoot() = scope.launch {
        val granted = privilege.requestRoot()
        changes.withLock {
            if (granted) prepareRoot(force = true)
            else {
                local.setWatchdogArmed(false)
                syncRoot()
            }
        }
    }

    fun activityResumed() = scope.launch {
        changes.withLock { prepareRoot() }
        startForegroundIfWanted()
    }

    fun accessibilityConnected() = scope.launch {
        val config = readyConfig()
        if (!isAllowed(config) || !RikkihubAccessibilityService.status.value.keepAliveConnected || honorUserStop()) {
            return@launch
        }
        if (Settings.canDrawOverlays(app)) mountAndStartForeground(config)
        changes.withLock { prepareRoot(mount = true) }
    }

    suspend fun restoreAfterBoot(): Boolean {
        val config = readyConfig()
        if (!config.showOnBoot || !isAllowed(config) || honorUserStop()) return false
        if (Settings.canDrawOverlays(app)) mountAndStartForeground(config)
        else if (foregroundWanted()) AssistiveKeepAliveService.start(app)
        return true
    }

    fun scheduleBootRootRecovery() = scope.launch {
        changes.withLock {
            if (readyConfig().showOnBoot) prepareRoot(mount = true)
        }
    }

    suspend fun watchdogWake(token: String?) {
        if (token == null || token != local.state.value.watchdogToken) return
        val config = readyConfig()
        if (!isAllowed(config) || !local.state.value.allowsWatchdog || token != local.state.value.watchdogToken) return
        if (honorUserStop()) return
        if (Settings.canDrawOverlays(app)) mountAndStartForeground(config)
        changes.withLock { prepareRoot(mount = true) }
        rootWork?.join()
    }

    suspend fun foregroundWanted(): Boolean {
        val config = readyConfig()
        val state = local.state.value
        return state.keepAliveForegroundService && config.enabled && !state.userStoppedAssistiveBall
    }

    fun batteryExempt(): Boolean =
        app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName)

    private suspend fun prepareRoot(mount: Boolean = false, force: Boolean = false) {
        val config = readyConfig()
        if (!isAllowed(config) || !local.state.value.allowsWatchdog) return
        if (recentUserStop()) {
            stopBall()
            return
        }
        if (privilege.status.value.authorization == RootAuthorization.UNAVAILABLE) return
        mountAfterRoot = mountAfterRoot || mount
        local.setWatchdogArmed(true)
        syncRoot(force)
    }

    private suspend fun stopBall(imported: AssistiveBallConfig? = null) {
        local.update { it.copy(userStoppedAssistiveBall = true) }
        mountAfterRoot = false
        syncRoot()
        AssistiveKeepAliveService.recheck(app)
        settings.update { it.copy(assistiveBall = (imported ?: it.assistiveBall).copy(enabled = false)) }
        // Serialize a quick re-enable behind window removal and capture teardown.
        ballEnabled.first { !it }
    }

    private suspend fun honorUserStop(): Boolean = changes.withLock {
        if (!recentUserStop()) return@withLock false
        stopBall()
        true
    }

    private fun syncRoot(force: Boolean = false) {
        val token = local.state.value.watchdogToken
        if (!force && token != null && token == scheduledToken &&
            (rootWork?.isActive == true || privilege.status.value.watchdogRunning == true)
        ) return
        scheduledToken = token
        rootWork?.cancel()
        rootWork = scope.launch {
            if (token != null) {
                for (op in SELF_HEAL_OPS) {
                    if (local.state.value.watchdogToken != token) return@launch
                    privilege.execute(op)
                    if (privilege.status.value.authorization == RootAuthorization.UNAVAILABLE) {
                        changes.withLock {
                            if (local.state.value.watchdogToken == token) local.setWatchdogArmed(false)
                        }
                        break
                    }
                }
            }
            privilege.execute(PrivilegedOp.SYNC_KEEPALIVE_WATCHDOG)
            if (token != null && token == local.state.value.watchdogToken) {
                val config = readyConfig()
                if (mountAfterRoot && isAllowed(config) && Settings.canDrawOverlays(app)) mountAndStartForeground(config)
                else startForegroundIfWanted()
                mountAfterRoot = false
            }
        }
    }

    private suspend fun startForegroundIfWanted() {
        if (foregroundWanted() && (ball.resumedActivity != null || ball.hasVisibleSystemOverlay())) {
            AssistiveKeepAliveService.start(app)
        }
    }

    private suspend fun mountAndStartForeground(config: AssistiveBallConfig) {
        if (!isAllowed(config)) return
        ball.showForKeepAlive(config)
        if (local.state.value.keepAliveForegroundService) {
            // Android 15+ requires an attached, visible overlay for the background start exemption.
            withTimeoutOrNull(500) {
                while (!ball.hasVisibleSystemOverlay()) delay(16)
            }
            startForegroundIfWanted()
        }
    }

    private fun isAllowed(config: AssistiveBallConfig) =
        config.enabled && !local.state.value.userStoppedAssistiveBall

    private suspend fun readyConfig() = settings.settingsFlow.first { !it.init }.assistiveBall

    private fun recentUserStop(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val armedAt = local.state.value.watchdogArmedAt
        if (armedAt == 0L) return false
        val activityManager = app.getSystemService(ActivityManager::class.java)
        val latest = activityManager.getHistoricalProcessExitReasons(app.packageName, 0, 8)
            .firstOrNull { it.processName == app.packageName } ?: return false
        if (latest.timestamp < armedAt) return false
        if (latest.reason == ApplicationExitInfo.REASON_USER_STOPPED) return true
        if (latest.reason != ApplicationExitInfo.REASON_USER_REQUESTED) return false
        // The same reason can describe a task swipe or, on older Android, an app update.
        val description = latest.description.orEmpty()
        return !description.startsWith("[REMOVE TASK]") && !description.startsWith("[PACKAGE UPDATE]")
    }

    private companion object {
        val SELF_HEAL_OPS = listOf(
            PrivilegedOp.GRANT_OVERLAY_APPOPS,
            PrivilegedOp.WHITELIST_BATTERY_IDLE,
            PrivilegedOp.SET_STANDBY_ACTIVE,
        )
    }
}

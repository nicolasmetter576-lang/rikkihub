package me.rerere.rikkihub.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.web.WebServerManager

class WebServerController(
    private val context: Context,
    private val appScope: AppScope,
    private val settingsStore: SettingsStore,
    private val manager: Lazy<WebServerManager>,
) {
    sealed interface Result {
        data class Running(val url: String) : Result
        data class Failed(val reason: String?) : Result
        data object MissingPermission : Result
        data object Stopped : Result
        data object Busy : Result
        data object Disabled : Result
    }

    private val changes = Mutex()

    suspend fun startIfEnabled(): Result = request(start = true, automatic = true)
    suspend fun start(): Result = request(start = true)
    suspend fun stop(): Result = request(start = false)
    suspend fun toggle(): Result = request(start = null)

    private suspend fun request(start: Boolean?, automatic: Boolean = false): Result =
        appScope.async { change(start, automatic) }.await()

    private suspend fun change(start: Boolean?, automatic: Boolean = false): Result {
        if (!changes.tryLock()) return Result.Busy
        try {
            val settings = settingsStore.settingsFlow.first { !it.init }
            if (automatic && !settings.webServerEnabled) return Result.Disabled
            val server = manager.value
            val current = server.state.value
            if (current.isLoading) return Result.Busy
            val starting = start ?: !current.isRunning
            if (starting && current.isRunning) return Result.Running(current.notificationUrl())
            if (!starting && !current.isRunning) return Result.Stopped
            if (starting && (
                    Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS) ||
                    Build.VERSION.SDK_INT >= 37 && !settings.webServerLocalhostOnly &&
                    !granted(Manifest.permission.ACCESS_LOCAL_NETWORK)
                )
            ) return Result.MissingPermission
            val intent = Intent(context, WebServerService::class.java).apply {
                action = if (starting) WebServerService.ACTION_START else WebServerService.ACTION_STOP
                putExtra(WebServerService.EXTRA_PORT, settings.webServerPort)
                putExtra(WebServerService.EXTRA_LOCALHOST_ONLY, settings.webServerLocalhostOnly)
            }
            try {
                if (starting) context.startForegroundService(intent) else context.startService(intent)
            } catch (e: IllegalStateException) {
                return Result.Failed(e.message)
            } catch (e: SecurityException) {
                return Result.Failed(e.message)
            }
            if (!automatic) settingsStore.tryUpdate { it.copy(webServerEnabled = starting) }
            val state = withTimeoutOrNull(15_000) {
                server.state.first { next ->
                    !next.isLoading && (if (starting) next.isRunning || next.error != null && next !== current
                    else !next.isRunning)
                }
            }
            return when {
                state == null -> Result.Failed(null)
                state.isRunning -> {
                    val withAddress = if (!state.localhostOnly && state.address == null) {
                        withTimeoutOrNull(1_000) { server.state.first { !it.isRunning || it.address != null } } ?: state
                    } else state
                    if (withAddress.isRunning) Result.Running(withAddress.notificationUrl()) else Result.Stopped
                }
                state.error != null -> Result.Failed(state.error)
                else -> Result.Stopped
            }
        } finally {
            changes.unlock()
        }
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}

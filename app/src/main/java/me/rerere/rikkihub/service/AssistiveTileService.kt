package me.rerere.rikkihub.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.net.toUri
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import org.koin.android.ext.android.inject

/**
 * The floating window's switch in the quick settings panel, for apps (banking apps, for one) that refuse to run
 * while another app's overlay is on screen. It works like the switch on the floating window's settings page.
 */
class AssistiveTileService : TileService() {
    private val scope: AppScope by inject()
    private val settings: SettingsStore by inject()
    private val local: PrivilegeLocalStore by inject()
    private val coordinator: AssistiveKeepAliveCoordinator by inject()
    private var listening: Job? = null

    override fun onStartListening() {
        listening?.cancel()
        listening = scope.launch {
            coordinator.ballEnabled.collect { on ->
                qsTile?.run {
                    state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                    updateTile()
                }
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
    }

    // Read the settings, not the tile: a click can come before listening has updated it.
    override fun onClick() {
        scope.launch {
            val config = settings.settingsFlow.first { !it.init }.assistiveBall
            val state = local.state.value
            val enable = !config.enabled || state.userStoppedAssistiveBall
            coordinator.setBallEnabled(enable)
            // Root keep-alive can grant the overlay permission itself, as on the settings page.
            if (enable && !Settings.canDrawOverlays(this@AssistiveTileService) && !(state.rootEnabled && state.rootKeepAliveEnabled)) {
                if (isLocked) unlockAndRun { openOverlayPermission() } else openOverlayPermission()
            }
        }
    }

    private fun openOverlayPermission() {
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}

package me.rerere.rikkihub.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import me.rerere.lansync.SyncEngine
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.LAN_SYNC_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.lansync.LanSyncManager
import org.koin.android.ext.android.inject

private const val TAG = "LanSyncFgs"

/** "Keep syncing in the background": keeps the process alive while auto folders sync, with a stop action. */
class LanSyncForegroundService : Service() {
    companion object {
        private const val ACTION_START = "me.rerere.rikkihub.action.LAN_SYNC_START"
        private const val ACTION_TURN_OFF = "me.rerere.rikkihub.action.LAN_SYNC_TURN_OFF"
        const val NOTIFICATION_ID = 2007

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, LanSyncForegroundService::class.java).setAction(ACTION_START))
            }.onFailure {
                // Started from the background (Android 12+ forbids it): sync still runs while the process lives.
                Log.w(TAG, "Unable to start LAN sync foreground service", it)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LanSyncForegroundService::class.java))
        }
    }

    private val appScope: AppScope by inject()
    private val manager: LanSyncManager by inject()
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> enterForeground()
            ACTION_TURN_OFF -> {
                appScope.launch { manager.setKeepAlive(false) }
                stopSelf()
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        watcher?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timed out (type=$fgsType)")
        stopSelf()
    }

    private fun enterForeground() {
        try {
            val notification = buildNotification(manager.state.value)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground", e)
            stopSelf()
            return
        }
        if (watcher == null) {
            watcher = manager.state.map(::summary).distinctUntilChanged().onEach {
                runCatching { NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(manager.state.value)) }
            }.launchIn(appScope)
        }
    }

    private fun summary(state: LanSyncManager.State): String = when {
        !state.running -> getString(R.string.lan_sync_status_waiting_network)
        state.engine.folders.values.any { it.state == SyncEngine.FolderState.SYNCING || it.state == SyncEngine.FolderState.SCANNING } ->
            getString(R.string.lan_sync_status_syncing)
        else -> getString(R.string.lan_sync_status_synced_devices, state.engine.connected.size)
    }

    private fun buildNotification(state: LanSyncManager.State) =
        NotificationCompat.Builder(this, LAN_SYNC_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkihub)
            .setContentTitle(getString(R.string.lan_sync_title))
            .setContentText(summary(state))
            .addAction(
                0,
                getString(R.string.lan_sync_stop_background),
                PendingIntent.getService(
                    this,
                    NOTIFICATION_ID,
                    Intent(this, LanSyncForegroundService::class.java).setAction(ACTION_TURN_OFF),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    NOTIFICATION_ID,
                    Intent(this, RouteActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
}

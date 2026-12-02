package me.rerere.rikkihub.service

import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.ASSISTIVE_KEEP_ALIVE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import org.koin.android.ext.android.inject

internal enum class AssistiveForegroundState { IDLE, STARTING, RUNNING, BLOCKED }

class AssistiveKeepAliveService : Service() {
    private val scope: AppScope by inject()
    private val coordinator: AssistiveKeepAliveCoordinator by inject()
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CLOSE -> scope.launch {
                coordinator.setBallEnabled(false).join()
                stopSelf(startId)
            }
            ACTION_RECHECK -> scope.launch {
                if (!coordinator.foregroundWanted()) stopSelf(startId)
            }
            else -> {
                // An enqueued foreground start must be promoted before awaiting DataStore.
                if (!enterForeground()) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                scope.launch {
                    if (withTimeoutOrNull(5_000) { coordinator.foregroundWanted() } != true) stopSelf(startId)
                }
                return START_STICKY
            }
        }
        return if (foreground) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        if (current.value != AssistiveForegroundState.BLOCKED) current.value = AssistiveForegroundState.IDLE
        super.onDestroy()
    }

    private fun enterForeground(): Boolean = try {
        val close = PendingIntent.getService(
            this,
            NOTIFICATION_ID,
            Intent(this, AssistiveKeepAliveService::class.java).setAction(ACTION_CLOSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, ASSISTIVE_KEEP_ALIVE_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkihub)
            .setContentTitle(getString(R.string.setting_page_assistive_ball))
            .setContentText(getString(R.string.assistive_keep_alive_notification))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(0, getString(R.string.assistive_stop_ball), close)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foreground = true
        current.value = AssistiveForegroundState.RUNNING
        true
    } catch (e: ForegroundServiceStartNotAllowedException) {
        blocked(e)
    } catch (e: SecurityException) {
        blocked(e)
    }

    companion object {
        private const val TAG = "AssistiveKeepAlive"
        private const val NOTIFICATION_ID = 2005
        private const val ACTION_START = "me.rerere.rikkihub.action.ASSISTIVE_KEEP_ALIVE"
        private const val ACTION_CLOSE = "me.rerere.rikkihub.action.ASSISTIVE_CLOSE"
        private const val ACTION_RECHECK = "me.rerere.rikkihub.action.ASSISTIVE_RECHECK"
        private val current = MutableStateFlow(AssistiveForegroundState.IDLE)
        internal val state = current.asStateFlow()

        internal fun start(context: Context) {
            if (current.value == AssistiveForegroundState.RUNNING || current.value == AssistiveForegroundState.STARTING) return
            current.value = AssistiveForegroundState.STARTING
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, AssistiveKeepAliveService::class.java).setAction(ACTION_START),
                )
            } catch (e: ForegroundServiceStartNotAllowedException) {
                blocked(e)
            } catch (e: SecurityException) {
                blocked(e)
            }
        }

        internal fun recheck(context: Context) {
            when (current.value) {
                AssistiveForegroundState.IDLE -> return
                AssistiveForegroundState.BLOCKED -> current.value = AssistiveForegroundState.IDLE
                else -> {
                    try {
                        context.startService(Intent(context, AssistiveKeepAliveService::class.java).setAction(ACTION_RECHECK))
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "Unable to recheck keep-alive service", e)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Unable to recheck keep-alive service", e)
                    }
                }
            }
        }

        private fun blocked(e: RuntimeException): Boolean {
            Log.w(TAG, "Unable to start keep-alive foreground service", e)
            current.value = AssistiveForegroundState.BLOCKED
            return false
        }
    }
}

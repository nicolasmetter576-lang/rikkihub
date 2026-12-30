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
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import me.rerere.rikkihub.BACKGROUND_SHELL_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.conversationIntent
import org.koin.android.ext.android.inject

private const val TAG = "BackgroundShellFgs"

/**
 * Visible keep-alive state for [BackgroundShellForegroundService], exposed to the task panel so
 * restricted or timed-out keep-alive is never silently hidden from the user.
 */
sealed interface BackgroundKeepAliveState {
    data object Idle : BackgroundKeepAliveState
    data class Active(val runningCount: Int) : BackgroundKeepAliveState
    data class Restricted(val reason: String? = null) : BackgroundKeepAliveState
    data object TimedOut : BackgroundKeepAliveState
}

/**
 * Dedicated `specialUse` foreground service that keeps the process alive while local PRoot
 * background shell commands are running. Uses [NOTIFICATION_ID] = 2009 and a dedicated quiet
 * channel so it never collides with assistive keep-alive (2005) or other foreground services.
 */
class BackgroundShellForegroundService : Service() {
    companion object {
        private const val ACTION_ACQUIRE = "me.rerere.rikkihub.action.BACKGROUND_SHELL_ACQUIRE"
        private const val ACTION_RELEASE = "me.rerere.rikkihub.action.BACKGROUND_SHELL_RELEASE"
        private const val EXTRA_HOLD_ID = "hold_id"
        private const val EXTRA_CONVERSATION_ID = "conversation_id"

        const val NOTIFICATION_ID = 2009

        /**
         * Requests a ref-counted foreground hold for [holdId]. Returns `true` only when
         * `startForegroundService` succeeded; callers must only call [release] for tickets where
         * [acquire] returned `true`.
         */
        fun acquire(
            context: Context,
            holdId: String,
            conversationId: String,
            onStateChanged: (BackgroundKeepAliveState) -> Unit,
        ): Boolean {
            val intent = Intent(context, BackgroundShellForegroundService::class.java).apply {
                action = ACTION_ACQUIRE
                putExtra(EXTRA_HOLD_ID, holdId)
                putExtra(EXTRA_CONVERSATION_ID, conversationId)
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "Background shell foreground keep-alive restricted by system", e)
                onStateChanged(BackgroundKeepAliveState.Restricted(e.message))
                false
            } catch (e: SecurityException) {
                Log.w(TAG, "Background shell foreground keep-alive denied", e)
                onStateChanged(BackgroundKeepAliveState.Restricted(e.message))
                false
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Background shell foreground keep-alive unavailable", e)
                onStateChanged(BackgroundKeepAliveState.Restricted(e.message))
                false
            }
        }

        fun release(context: Context, holdId: String) {
            val intent = Intent(context, BackgroundShellForegroundService::class.java).apply {
                action = ACTION_RELEASE
                putExtra(EXTRA_HOLD_ID, holdId)
            }
            runCatching { context.startService(intent) }
                .onFailure { Log.w(TAG, "Unable to release background shell foreground hold", it) }
        }
    }

    private val backgroundShellManager: BackgroundShellManager by inject()
    private val holds = linkedMapOf<String, String>()
    private var isForeground = false
    private var timedOut = false
    private var restricted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ACQUIRE -> handleAcquire(intent, startId)
            ACTION_RELEASE -> handleRelease(intent, startId)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val hadHolds = holds.isNotEmpty()
        val wasForeground = isForeground
        holds.clear()
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        if (wasForeground && !hadHolds && !timedOut && !restricted) {
            backgroundShellManager.onKeepAliveStateChanged(BackgroundKeepAliveState.Idle)
        }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Background shell foreground service timed out (type=$fgsType)")
        timedOut = true
        holds.clear()
        backgroundShellManager.onKeepAliveTimedOut()
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        stopSelf()
    }

    private fun handleAcquire(intent: Intent, startId: Int) {
        val holdId = intent.getStringExtra(EXTRA_HOLD_ID) ?: return stopSelf(startId)
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID) ?: return stopSelf(startId)
        timedOut = false
        restricted = false
        holds[holdId] = conversationId
        val notification = buildNotification(holds.size, conversationId)
        try {
            if (!isForeground) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                isForeground = true
            } else {
                runCatching { NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification) }
            }
            backgroundShellManager.onKeepAliveStateChanged(BackgroundKeepAliveState.Active(holds.size))
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w(TAG, "Failed to enter foreground for background shell", e)
            restricted = true
            holds.clear()
            backgroundShellManager.onKeepAliveRestricted(e.message)
            stopSelf()
        } catch (e: SecurityException) {
            Log.w(TAG, "Foreground service permission denied for background shell", e)
            restricted = true
            holds.clear()
            backgroundShellManager.onKeepAliveRestricted(e.message)
            stopSelf()
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unexpected foreground start failure for background shell", e)
            restricted = true
            holds.clear()
            backgroundShellManager.onKeepAliveRestricted(e.message)
            stopSelf()
        }
    }

    private fun handleRelease(intent: Intent, startId: Int) {
        val removed = intent.getStringExtra(EXTRA_HOLD_ID)?.let(holds::remove)
        if (holds.isEmpty()) {
            if (removed != null && !timedOut && !restricted) {
                backgroundShellManager.onKeepAliveStateChanged(BackgroundKeepAliveState.Idle)
            }
            stopSelf(startId)
        } else if (isForeground) {
            val latestConversationId = holds.values.lastOrNull()
            runCatching {
                NotificationManagerCompat.from(this).notify(
                    NOTIFICATION_ID,
                    buildNotification(holds.size, latestConversationId),
                )
            }
            backgroundShellManager.onKeepAliveStateChanged(BackgroundKeepAliveState.Active(holds.size))
        }
    }

    private fun buildNotification(runningCount: Int, conversationId: String?) =
        NotificationCompat.Builder(this, BACKGROUND_SHELL_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkihub)
            .setContentTitle(getString(R.string.background_shell_notification_title))
            .setContentText(getString(R.string.background_shell_notification_running, runningCount))
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    NOTIFICATION_ID,
                    if (!conversationId.isNullOrBlank()) {
                        conversationIntent(this, conversationId)
                    } else {
                        Intent(this, RouteActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        }
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            )
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
}

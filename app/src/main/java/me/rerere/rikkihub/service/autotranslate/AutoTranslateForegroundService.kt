package me.rerere.rikkihub.service.autotranslate

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.AUTO_TRANSLATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkihub.R
import java.util.concurrent.atomic.AtomicLong

/**
 * Token-guarded coordinator for [AutoTranslateForegroundService] so late starts, timeouts, and
 * target-resolution rollbacks never leave an orphan foreground notification (B6).
 */
internal object AutoTranslateFgsHub {
    private val lock = Any()
    private val nextToken = AtomicLong(1L)
    private var activeToken: Long = 0L
    private var startReceipt: CompletableDeferred<Boolean>? = null
    private var onStopCallback: (() -> Unit)? = null

    fun setStopCallback(callback: () -> Unit) = synchronized(lock) {
        onStopCallback = callback
    }

    fun nextStartToken(): Long = nextToken.getAndIncrement()

    suspend fun startAndAwaitForeground(
        context: Context,
        token: Long,
        timeoutMs: Long = 3_000L,
    ): Boolean {
        val receipt = CompletableDeferred<Boolean>()
        synchronized(lock) {
            activeToken = token
            startReceipt = receipt
        }
        val started = try {
            ContextCompat.startForegroundService(
                context,
                AutoTranslateForegroundService.createStartIntent(context, token),
            )
            true
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w(TAG, "Auto-translate FGS start blocked", e)
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "Auto-translate FGS start denied", e)
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Auto-translate FGS start illegal state", e)
            false
        }
        if (!started) {
            invalidateToken(context, token)
            return false
        }
        val ok = withTimeoutOrNull(timeoutMs) { receipt.await() } == true
        if (!ok) {
            invalidateToken(context, token)
            return false
        }
        return true
    }

    fun updatePaused(context: Context, token: Long, paused: Boolean) {
        val isActive = synchronized(lock) { activeToken == token }
        if (!isActive) return
        runCatching {
            context.startService(AutoTranslateForegroundService.createUpdateIntent(context, token, paused))
        }
    }

    fun invalidateToken(context: Context, token: Long) {
        synchronized(lock) {
            if (activeToken == token) {
                activeToken = 0L
                startReceipt?.complete(false)
                startReceipt = null
            }
        }
        runCatching {
            context.startService(AutoTranslateForegroundService.createStopIntent(context, token))
        }
    }

    internal fun onServicePromoted(token: Long): Boolean = synchronized(lock) {
        if (activeToken == token) {
            startReceipt?.complete(true)
            startReceipt = null
            true
        } else {
            false
        }
    }

    internal fun onServicePromoteFailed(token: Long) = synchronized(lock) {
        if (activeToken == token) {
            activeToken = 0L
            startReceipt?.complete(false)
            startReceipt = null
        }
    }

    internal fun isTokenCurrent(token: Long): Boolean = synchronized(lock) {
        activeToken != 0L && activeToken == token
    }

    internal fun onNotificationStopClicked(token: Long) {
        val cb = synchronized(lock) {
            if (activeToken == token) {
                activeToken = 0L
                startReceipt?.complete(false)
                startReceipt = null
                onStopCallback
            } else {
                null
            }
        }
        cb?.invoke()
    }

    private const val TAG = "AutoTranslateFgs"
}

/**
 * `specialUse` foreground service for Accessibility-based Auto Screen Translate (API 30+),
 * displaying a persistent notification with a one-tap Stop button that stops ONLY auto-translation
 * without disabling the floating ball.
 */
class AutoTranslateForegroundService : Service() {
    private var foreground = false
    private var activeToken: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = intent?.getLongExtra(EXTRA_TOKEN, 0L) ?: 0L
        when (intent?.action) {
            ACTION_START -> {
                val promoted = enterForeground(token, paused = false)
                if (!promoted) {
                    AutoTranslateFgsHub.onServicePromoteFailed(token)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (!AutoTranslateFgsHub.onServicePromoted(token)) {
                    // Token was already cancelled or timed out before onStartCommand ran -> clean rollback
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    foreground = false
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                activeToken = token
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val paused = intent.getBooleanExtra(EXTRA_PAUSED, false)
                if (foreground && token == activeToken && AutoTranslateFgsHub.isTokenCurrent(token)) {
                    val manager = getSystemService(NotificationManager::class.java)
                    runCatching { manager?.notify(NOTIFICATION_ID, buildNotification(token, paused)) }
                } else if (!AutoTranslateFgsHub.isTokenCurrent(activeToken)) {
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            ACTION_STOP_USER -> {
                if (token == activeToken || activeToken == 0L) {
                    AutoTranslateFgsHub.onNotificationStopClicked(token)
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            ACTION_STOP_INTERNAL -> {
                if (token == activeToken || !AutoTranslateFgsHub.isTokenCurrent(activeToken)) {
                    activeToken = 0L
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            else -> {
                if (!foreground) stopSelf(startId)
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        if (foreground) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            foreground = false
        }
        activeToken = 0L
        super.onDestroy()
    }

    private fun enterForeground(token: Long, paused: Boolean): Boolean = try {
        val notification = buildNotification(token, paused)
        if (Build.VERSION.SDK_INT >= 34) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foreground = true
        true
    } catch (e: ForegroundServiceStartNotAllowedException) {
        Log.w(TAG, "Unable to promote auto-translate FGS", e)
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "Unable to promote auto-translate FGS", e)
        false
    }

    private fun buildNotification(token: Long, paused: Boolean): Notification {
        val stopPending = PendingIntent.getService(
            this,
            NOTIFICATION_ID,
            Intent(this, AutoTranslateForegroundService::class.java).apply {
                action = ACTION_STOP_USER
                putExtra(EXTRA_TOKEN, token)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, AUTO_TRANSLATE_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkihub)
            .setContentTitle(getString(R.string.auto_translate_notification_title))
            .setContentText(
                getString(
                    if (paused) R.string.auto_translate_notification_paused
                    else R.string.auto_translate_notification_watching,
                ),
            )
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.auto_translate_stop), stopPending)
            .build()
    }

    companion object {
        private const val TAG = "AutoTranslateFgs"
        private const val NOTIFICATION_ID = 41077
        private const val EXTRA_TOKEN = "me.rerere.rikkihub.extra.AUTO_TRANSLATE_TOKEN"
        private const val EXTRA_PAUSED = "me.rerere.rikkihub.extra.AUTO_TRANSLATE_PAUSED"
        private const val ACTION_START = "me.rerere.rikkihub.action.AUTO_TRANSLATE_START"
        private const val ACTION_UPDATE = "me.rerere.rikkihub.action.AUTO_TRANSLATE_UPDATE"
        private const val ACTION_STOP_USER = "me.rerere.rikkihub.action.AUTO_TRANSLATE_STOP_USER"
        private const val ACTION_STOP_INTERNAL = "me.rerere.rikkihub.action.AUTO_TRANSLATE_STOP_INTERNAL"

        internal fun createStartIntent(context: Context, token: Long): Intent =
            Intent(context, AutoTranslateForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TOKEN, token)
            }

        internal fun createUpdateIntent(context: Context, token: Long, paused: Boolean): Intent =
            Intent(context, AutoTranslateForegroundService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TOKEN, token)
                putExtra(EXTRA_PAUSED, paused)
            }

        internal fun createStopIntent(context: Context, token: Long): Intent =
            Intent(context, AutoTranslateForegroundService::class.java).apply {
                action = ACTION_STOP_INTERNAL
                putExtra(EXTRA_TOKEN, token)
            }
    }
}

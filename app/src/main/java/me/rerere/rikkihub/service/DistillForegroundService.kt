package me.rerere.rikkihub.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity

private const val TAG = "DistillFgs"

/**
 * Keeps the process alive in the foreground while one or more distillation jobs are running.
 *
 * Job execution and persistence belong to [me.rerere.rikkihub.data.distill.DistillJobService].
 * Notification text is strictly generic so private novel drafts or extracted style text never
 * appear in system notifications or public logs.
 */
class DistillForegroundService : Service() {
    companion object {
        const val NOTIFICATION_CHANNEL_ID = "distill_jobs"
        const val NOTIFICATION_ID = 2008

        private const val ACTION_ACQUIRE = "me.rerere.rikkihub.action.DISTILL_JOB_ACQUIRE"
        private const val ACTION_RELEASE = "me.rerere.rikkihub.action.DISTILL_JOB_RELEASE"
        private const val EXTRA_JOB_ID = "distill_job_id"

        fun acquire(context: Context, jobId: String): Boolean {
            val intent = Intent(context, DistillForegroundService::class.java).apply {
                action = ACTION_ACQUIRE
                putExtra(EXTRA_JOB_ID, jobId)
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.onFailure { error ->
                Log.w(TAG, "Unable to start distill foreground service (${error.javaClass.simpleName})")
            }.getOrDefault(false)
        }

        fun release(context: Context, jobId: String) {
            val intent = Intent(context, DistillForegroundService::class.java).apply {
                action = ACTION_RELEASE
                putExtra(EXTRA_JOB_ID, jobId)
            }
            runCatching {
                context.startService(intent)
            }.onFailure { error ->
                Log.w(TAG, "Unable to release distill foreground service (${error.javaClass.simpleName})")
            }
        }
    }

    private val activeJobIds = linkedSetOf<String>()
    private var isForeground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ACQUIRE -> acquireJob(intent, startId)
            ACTION_RELEASE -> releaseJob(intent, startId)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        activeJobIds.clear()
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Jobs do not depend on FGS for recovery: if the process survives, the coroutine
        // continues; if killed, startup reconciliation marks the job as needs_verification.
        Log.w(TAG, "Foreground service timed out (type=$fgsType)")
        activeJobIds.clear()
        stopServiceNow()
    }

    private fun acquireJob(intent: Intent, startId: Int) {
        val jobId = intent.getStringExtra(EXTRA_JOB_ID)?.takeIf { it.isNotBlank() }
            ?: return stopSelf(startId)
        activeJobIds.add(jobId)
        updateForegroundNotification()
    }

    private fun releaseJob(intent: Intent, startId: Int) {
        intent.getStringExtra(EXTRA_JOB_ID)?.let(activeJobIds::remove)
        if (activeJobIds.isEmpty()) {
            // Stop only when no newer ACQUIRE intent is queued.
            stopSelf(startId)
        } else {
            updateForegroundNotification()
        }
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannelCompat.Builder(
            NOTIFICATION_CHANNEL_ID,
            NotificationManagerCompat.IMPORTANCE_LOW,
        )
            .setName(getString(R.string.distill_title))
            .setShowBadge(false)
            .build()
        runCatching {
            NotificationManagerCompat.from(this).createNotificationChannel(channel)
        }
    }

    private fun updateForegroundNotification() {
        try {
            ensureNotificationChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForeground = true
        } catch (error: Exception) {
            Log.w(TAG, "Failed to enter distill foreground (${error.javaClass.simpleName})")
            activeJobIds.clear()
            stopServiceNow()
        }
    }

    private fun stopServiceNow() {
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        stopSelf()
    }

    private fun buildNotification() =
        NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkihub)
            .setContentTitle(getString(R.string.distill_title))
            .setContentText(getString(R.string.distill_status_running))
            .setContentIntent(launchPendingIntent())
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()

    private fun launchPendingIntent(): PendingIntent {
        val intent = Intent(this, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}

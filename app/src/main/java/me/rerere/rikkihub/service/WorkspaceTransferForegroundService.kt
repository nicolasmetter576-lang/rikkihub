package me.rerere.rikkihub.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.text.format.Formatter
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.WORKSPACE_TRANSFER_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkihub.data.workspace.WorkspaceLocalConversion
import me.rerere.rikkihub.data.workspace.WorkspaceTransferState
import me.rerere.workspace.ssh.FolderTransferProgress
import org.koin.android.ext.android.inject
import kotlin.uuid.Uuid

private const val TAG = "WorkspaceTransferFgs"

/**
 * Keeps the process in the foreground while a workspace converts to local or syncs back to its PC, with the progress in
 * the notification and a cancel action. The work itself belongs to [WorkspaceLocalConversion].
 */
class WorkspaceTransferForegroundService : Service() {
    companion object {
        private const val ACTION_ACQUIRE = "me.rerere.rikkihub.action.WORKSPACE_TRANSFER_ACQUIRE"
        private const val ACTION_RELEASE = "me.rerere.rikkihub.action.WORKSPACE_TRANSFER_RELEASE"
        private const val ACTION_CANCEL = "me.rerere.rikkihub.action.WORKSPACE_TRANSFER_CANCEL"
        private const val EXTRA_HOLD_ID = "hold_id"
        private const val EXTRA_WORKSPACE_ID = "workspace_id"

        const val NOTIFICATION_ID = 2006

        fun acquire(context: Context, holdId: String, workspaceId: String): Boolean {
            val intent = Intent(context, WorkspaceTransferForegroundService::class.java).apply {
                action = ACTION_ACQUIRE
                putExtra(EXTRA_HOLD_ID, holdId)
                putExtra(EXTRA_WORKSPACE_ID, workspaceId)
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.onFailure {
                // Started from the background without another foreground service: the task still runs while the process lives.
                Log.w(TAG, "Unable to start workspace transfer foreground service", it)
            }.getOrDefault(false)
        }

        fun release(context: Context, holdId: String) {
            val intent = Intent(context, WorkspaceTransferForegroundService::class.java).apply {
                action = ACTION_RELEASE
                putExtra(EXTRA_HOLD_ID, holdId)
            }
            runCatching { context.startService(intent) }
                .onFailure { Log.e(TAG, "Unable to release workspace transfer foreground service", it) }
        }
    }

    private val appScope: AppScope by inject()
    private val conversion: WorkspaceLocalConversion by inject()
    private val holds = linkedMapOf<String, String>()
    private var isForeground = false
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ACQUIRE -> acquire(intent, startId)
            ACTION_RELEASE -> release(intent, startId)
            ACTION_CANCEL -> intent.getStringExtra(EXTRA_WORKSPACE_ID)?.let(conversion::cancel)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        watcher?.cancel()
        holds.clear()
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // The transfer resumes from what it saved; stop it rather than run on without the foreground.
        Log.w(TAG, "Foreground service timed out (type=$fgsType)")
        holds.values.toSet().forEach(conversion::cancel)
        holds.clear()
        stopForeground(STOP_FOREGROUND_REMOVE)
        isForeground = false
        stopSelf()
    }

    private fun acquire(intent: Intent, startId: Int) {
        val holdId = intent.getStringExtra(EXTRA_HOLD_ID) ?: return stopSelf(startId)
        val workspaceId = intent.getStringExtra(EXTRA_WORKSPACE_ID) ?: return stopSelf(startId)
        holds[holdId] = workspaceId
        try {
            val notification = buildNotification(conversion.state(workspaceId))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForeground = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground", e)
            holds.clear()
            stopSelf()
            return
        }
        if (watcher == null) {
            watcher = conversion.states.onEach { states ->
                val shown = holds.values.lastOrNull()?.let(states::get) ?: return@onEach
                if (isForeground) runCatching {
                    NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(shown))
                }
            }.launchIn(appScope)
        }
    }

    private fun release(intent: Intent, startId: Int) {
        intent.getStringExtra(EXTRA_HOLD_ID)?.let(holds::remove)
        // With startId: a newer acquire already sent but not yet delivered keeps the service alive.
        if (holds.isEmpty()) stopSelf(startId)
    }

    private fun buildNotification(state: WorkspaceTransferState?) =
        NotificationCompat.Builder(this, WORKSPACE_TRANSFER_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkihub)
            .setContentTitle(
                getString(
                    if (state?.kind == WorkspaceTransferState.Kind.PUSHBACK) R.string.workspace_transfer_pushing
                    else R.string.workspace_transfer_converting,
                )
            )
            .setContentText(
                when {
                    state == null || state.phase == FolderTransferProgress.Phase.SCANNING || state.totalFiles == 0 ->
                        getString(R.string.workspace_transfer_scanning)
                    else -> getString(
                        R.string.workspace_transfer_progress,
                        state.doneFiles,
                        state.totalFiles,
                        Formatter.formatShortFileSize(this, state.doneBytes),
                        Formatter.formatShortFileSize(this, state.totalBytes),
                    )
                }
            )
            .apply {
                if (state != null && state.totalFiles > 0) setProgress(state.totalFiles, state.doneFiles, false)
                else setProgress(0, 0, true)
                state?.let {
                    addAction(
                        0,
                        getString(R.string.cancel),
                        PendingIntent.getService(
                            this@WorkspaceTransferForegroundService,
                            it.workspaceId.hashCode(),
                            Intent(this@WorkspaceTransferForegroundService, WorkspaceTransferForegroundService::class.java)
                                .setAction(ACTION_CANCEL)
                                .putExtra(EXTRA_WORKSPACE_ID, it.workspaceId),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        ),
                    )
                }
            }
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    NOTIFICATION_ID,
                    Intent(this, RouteActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            )
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
}

/** Foreground hold for one workspace transfer: released when the task ends. */
fun workspaceTransferKeepAlive(context: Context): (String) -> AutoCloseable = { workspaceId ->
    val holdId = Uuid.random().toString()
    val started = WorkspaceTransferForegroundService.acquire(context, holdId, workspaceId)
    AutoCloseable { if (started) WorkspaceTransferForegroundService.release(context, holdId) }
}

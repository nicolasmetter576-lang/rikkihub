package me.rerere.rikkihub.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import me.rerere.rikkihub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkihub.R
import me.rerere.rikkihub.conversationIntent
import org.koin.android.ext.android.inject
import kotlin.uuid.Uuid

private const val TAG = "ChatGenerationFgs"

/**
 * Keeps the app process in the foreground while one or more chat generations are active.
 *
 * Generation itself remains owned by [ChatService]. This service only provides the Android
 * foreground-service lifetime required for streaming to continue after the activity is hidden.
 */
class ChatGenerationForegroundService : Service() {
    companion object {
        private const val ACTION_ACQUIRE = "me.rerere.rikkihub.action.CHAT_GENERATION_ACQUIRE"
        private const val ACTION_STOP = "me.rerere.rikkihub.action.STOP_GENERATION"
        private const val ACTION_RELEASE = "me.rerere.rikkihub.action.CHAT_GENERATION_RELEASE"
        private const val EXTRA_GENERATION_ID = "generation_id"
        private const val EXTRA_CONVERSATION_ID = "conversation_id"

        const val NOTIFICATION_ID = 2002

        fun acquire(context: Context, generationId: Uuid, conversationId: Uuid): Boolean {
            return runCatching {
                val intent = Intent(context, ChatGenerationForegroundService::class.java).apply {
                    action = ACTION_ACQUIRE
                    putExtra(EXTRA_GENERATION_ID, generationId.toString())
                    putExtra(EXTRA_CONVERSATION_ID, conversationId.toString())
                }
                ContextCompat.startForegroundService(context, intent)
                true
            }.onFailure {
                Log.e(TAG, "Unable to start chat generation foreground service", it)
            }.getOrDefault(false)
        }

        fun release(context: Context, generationId: Uuid) {
            runCatching {
                val intent = Intent(context, ChatGenerationForegroundService::class.java).apply {
                    action = ACTION_RELEASE
                    putExtra(EXTRA_GENERATION_ID, generationId.toString())
                }
                context.startService(intent)
            }.onFailure {
                Log.e(TAG, "Unable to release chat generation foreground service", it)
            }
        }
    }

    private val activeGenerations = linkedMapOf<String, String>()
    private var isForeground = false
    private val chatService: ChatService by inject()
    private val appScope: AppScope by inject()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ACQUIRE -> acquire(intent, startId)
            ACTION_RELEASE -> release(intent, startId)
            ACTION_STOP -> {
                val id = intent.getStringExtra(EXTRA_GENERATION_ID)
                if (id != null && id in activeGenerations) appScope.launch {
                    chatService.stopForegroundGeneration(Uuid.parse(id))
                }
                if (activeGenerations.isEmpty()) stopSelf(startId)
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        activeGenerations.clear()
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.e(TAG, "Foreground service timed out (type=$fgsType)")
        for (generation in activeGenerations.keys) {
            Uuid.parseOrNull(generation)?.let(chatService::onForegroundTimeout)
        }
        // Android only allows a few seconds after onTimeout before raising RemoteServiceException.
        stopService()
    }

    private fun acquire(intent: Intent, startId: Int) {
        val generationId = intent.getStringExtra(EXTRA_GENERATION_ID) ?: return stopSelf(startId)
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID) ?: return stopSelf(startId)
        activeGenerations[generationId] = conversationId
        updateForegroundNotification(conversationId)
    }

    private fun release(intent: Intent, startId: Int) {
        intent.getStringExtra(EXTRA_GENERATION_ID)?.let(activeGenerations::remove)
        if (activeGenerations.isEmpty()) {
            // Only stop when no newer start request is queued. A pending ACQUIRE came from
            // startForegroundService(); stopping before it calls startForeground() crashes the app
            // ("did not then call Service.startForeground()"). onDestroy() removes the notification.
            stopSelf(startId)
        } else {
            updateForegroundNotification(activeGenerations.values.last())
        }
    }

    private fun updateForegroundNotification(conversationId: String) {
        try {
            val notification = buildNotification(conversationId)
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
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground", e)
            activeGenerations.clear()
            stopSelf()
        }
    }

    private fun stopService() {
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        stopSelf()
    }

    private fun buildNotification(conversationId: String) =
        NotificationCompat.Builder(this, CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkihub)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_live_update_title))
            .setContentIntent(getConversationPendingIntent(conversationId))
            .apply {
                val generation = activeGenerations.keys.singleOrNull()
                if (generation != null) {
                    val stop = Intent(this@ChatGenerationForegroundService, ChatGenerationForegroundService::class.java)
                        .setAction(ACTION_STOP)
                        .setData(android.net.Uri.parse("rikkihub://generation/$generation"))
                        .putExtra(EXTRA_GENERATION_ID, generation)
                    addAction(0, getString(R.string.stop), PendingIntent.getService(
                        this@ChatGenerationForegroundService, 0, stop, PendingIntent.FLAG_IMMUTABLE,
                    ))
                }
            }
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun getConversationPendingIntent(conversationId: String): PendingIntent {
        return PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            conversationIntent(this, conversationId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}

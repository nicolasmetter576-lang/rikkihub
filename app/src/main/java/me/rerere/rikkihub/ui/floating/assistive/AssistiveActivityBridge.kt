package me.rerere.rikkihub.ui.floating.assistive

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.service.WorkspaceTarget
import kotlin.uuid.Uuid

internal sealed interface AssistiveRouteRequest {
    data class Open(val screen: Screen) : AssistiveRouteRequest
    data class Chat(
        val conversationId: Uuid,
        val command: AssistiveChatCommand? = null,
        val initialText: String? = null,
    ) : AssistiveRouteRequest
    data object NewMedia : AssistiveRouteRequest
}

internal sealed interface AssistiveChatCommand {
    data object CAMERA : AssistiveChatCommand
    data object DICTATE : AssistiveChatCommand
    data object SCROLL_BOTTOM : AssistiveChatCommand
    data class Context(val messageId: Uuid? = null) : AssistiveChatCommand
    class Cli(val text: String, val target: WorkspaceTarget, val accepted: () -> Unit) : AssistiveChatCommand
}

internal class PendingAssistiveChatCommand(
    val conversationId: Uuid,
    val command: AssistiveChatCommand,
    val expiresAt: Long = SystemClock.elapsedRealtime() + 5_000,
)

internal class AssistiveActivityBridge(private val context: Context, private val scope: AppScope) {
    private data class PendingAssistiveRequest(
        val token: Uuid,
        val route: AssistiveRouteRequest,
        val expiresAt: Long,
        val receipt: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val pending = mutableMapOf<Uuid, PendingAssistiveRequest>()

    fun open(route: AssistiveRouteRequest, resumed: RouteActivity?) {
        if (resumed?.acceptAssistiveRequest(route) == true) return
        val request = PendingAssistiveRequest(Uuid.random(), route, SystemClock.elapsedRealtime() + 5_000)
        pending[request.token] = request
        val intent = Intent(context, RouteActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_ASSISTIVE_TOKEN, request.token.toString())
        }
        val started = runCatching { context.startActivity(intent) }.isSuccess
        scope.launch {
            try {
                if (!started || withTimeoutOrNull(1_500) { request.receipt.await() } == null) {
                    Toast.makeText(context, R.string.assistive_launch_blocked, Toast.LENGTH_LONG).show()
                    delay((request.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                }
            } finally {
                pending.remove(request.token)
            }
        }
    }

    fun routeActivityReady(activity: RouteActivity, rawToken: String) {
        val token = runCatching { Uuid.parse(rawToken) }.getOrNull() ?: return
        val request = pending.remove(token) ?: return
        if (SystemClock.elapsedRealtime() < request.expiresAt && activity.acceptAssistiveRequest(request.route)) {
            request.receipt.complete(Unit)
        }
    }

    companion object {
        const val EXTRA_ASSISTIVE_TOKEN = "me.rerere.rikkihub.extra.ASSISTIVE_TOKEN"
    }
}

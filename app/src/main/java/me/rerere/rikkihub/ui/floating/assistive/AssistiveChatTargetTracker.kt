package me.rerere.rikkihub.ui.floating.assistive

import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.rikkihub.service.AssistiveChatActivity
import kotlin.uuid.Uuid

internal class AssistiveChatTargetTracker {
    private var state = TrackingState()
    val target = MutableStateFlow<Uuid?>(null)
    private val visits = ArrayDeque<Uuid>()
    private var visibleChat: Uuid? = null
    private var lastVisit: Uuid? = null

    fun update(activity: AssistiveChatActivity, foreground: Boolean, panelOpen: Boolean) {
        state = state.copy(foreground = foreground, currentChat = visibleChat, panelOpen = panelOpen)
            .withActivity(activity)
        target.value = state.target
    }

    fun showChat(id: Uuid?) {
        visibleChat = id
        if (id == null || lastVisit == id) return
        lastVisit?.let {
            visits.remove(it)
            visits.addLast(it)
        }
        visits.remove(id)
        if (visits.size > 100) visits.removeFirst()
        lastVisit = id
    }

    fun select(id: Uuid) {
        state = state.copy(target = id)
        target.value = id
    }

    fun currentVisit() = lastVisit
    fun recentVisits(): List<Uuid> = listOfNotNull(lastVisit) + visits.reversed()

    fun clear() {
        state = TrackingState()
        target.value = null
    }

    internal data class TrackingState(
        val foreground: Boolean = false,
        val currentChat: Uuid? = null,
        val panelOpen: Boolean = false,
        val activity: AssistiveChatActivity = AssistiveChatActivity(),
        val target: Uuid? = null,
    ) {
        fun withActivity(next: AssistiveChatActivity): TrackingState {
            val selected = when {
                panelOpen && target != null -> target
                foreground && currentChat != null -> currentChat
                target != null && target in next.awaitingApproval -> target
                else -> (next.awaitingApproval - activity.awaitingApproval).lastOrNull()
                    ?: (next.generating - activity.generating).lastOrNull()
                    ?: target?.takeIf { it in next.generating }
                    ?: next.awaitingApproval.lastOrNull()
                    ?: next.generating.lastOrNull()
                    ?: target
                    ?: currentChat
            }
            return copy(activity = next, target = selected)
        }
    }
}

internal fun shouldShowAssistiveStrip(foreground: Boolean, expanded: Boolean, enabled: Boolean, generating: Boolean) =
    !foreground && !expanded && enabled && generating

internal enum class AssistiveBallStatus { IDLE, GENERATING, APPROVAL, ERROR }

internal fun assistiveBallStatus(failed: Boolean, activity: AssistiveChatActivity): AssistiveBallStatus = when {
    failed -> AssistiveBallStatus.ERROR
    activity.awaitingApproval.isNotEmpty() -> AssistiveBallStatus.APPROVAL
    activity.generating.isNotEmpty() -> AssistiveBallStatus.GENERATING
    else -> AssistiveBallStatus.IDLE
}

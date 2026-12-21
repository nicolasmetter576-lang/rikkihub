package me.rerere.rikkihub.data.ai.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.mcp.LiveMcpToolPolicy
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.allowsGenericSubagent
import me.rerere.rikkihub.data.model.specialistDispatch
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

/** Approval is tied to a live request. Closing its turn revokes the request and drops both previews. */
internal class SpecialistApprovals {
    @Serializable
    data class Request(
        val id: String,
        val conversationId: String,
        val name: String,
        val global: Boolean,
        val operation: String,
        val path: String,
        val before: String?,
        val after: String?,
        val taskId: String? = null,
        val attempt: Int? = null,
    )

    // Only the live wait holds the issuer. Neither the ledger nor Web clients need a copy of the conversation.
    class Dispatch(
        route: CompanionRoute,
        private val generic: Boolean,
        private val companion: Boolean,
        private val delegatedBy: String?,
        val stillCurrent: suspend () -> Boolean,
    ) {
        private var owner = route.assistant
        private var chat = route.conversation

        fun canReview(current: CompanionRoute): Boolean {
            if (current.assistant.id != owner.id || current.conversation.generation != chat.generation) return false
            return if (generic) current.canIssueWorker(companion, delegatedBy) else current.canIssueSpecialists(companion)
        }

        fun revokedBy(assistantId: Uuid, conversationId: Uuid?, next: SubagentPolicy): Boolean {
            if (companion || (delegatedBy != null && delegatedBy != "main") || owner.id != assistantId) return false
            // A chat override can be removed after the assistant's default changed during this wait.
            if (conversationId == null) {
                if (next.revision <= owner.subagents.revision) return false
                owner = owner.copy(subagents = next)
            } else {
                if (conversationId != chat.id || next.revision <= chat.subagents.revision) return false
                chat = chat.copy(subagents = next)
            }
            return if (generic) !chat.allowsGenericSubagent(owner) else !chat.specialistDispatch(owner)
        }
    }

    private class Decision(val dispatch: Dispatch?) {
        val result = CompletableDeferred<Boolean>()
    }

    private val decisions = mutableMapOf<String, Decision>()
    private val requests = MutableStateFlow<List<Request>>(emptyList())
    val pending = requests.asStateFlow()

    fun mcpTool(
        tool: Tool, policy: LiveMcpToolPolicy, conversation: String?, role: String, summary: String,
        requireCurrent: suspend () -> Unit,
    ): Tool {
        val label = "${policy.serverName} · ${policy.serverId.toString().take(8)} · ${policy.tool.name} · $summary"
        return tool.copy(needsApproval = { false }, execute = execute@{ args ->
            requireCurrent()
            if (policy.needsApproval) {
                val approved = conversation != null && ask(
                    conversation, role, false, "mcp:${policy.serverId}", label, null, args.toString(),
                )
                if (!approved) return@execute listOf(UIMessagePart.Text("Request declined. No call was made to ${tool.name}."))
                currentCoroutineContext().ensureActive()
                requireCurrent()
            }
            tool.execute(args)
        })
    }

    suspend fun ask(
        conversationId: String,
        name: String,
        global: Boolean,
        operation: String,
        path: String,
        before: String?,
        after: String?,
        dispatch: Dispatch? = null,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val id = Uuid.random().toString()
        val work = currentCoroutineContext()[WorkRun]
        val request = Request(id, conversationId, name, global, operation, path, before, after,
            work?.task?.id, work?.task?.attempt)
        val decision = Decision(dispatch)
        suspend fun waitForUser(): Boolean {
            synchronized(decisions) {
                decisions[id] = decision
                requests.value += request
            }
            // A grant can be withdrawn while the ledger is registering the approval.
            if (dispatch != null && !dispatch.stillCurrent()) expire { key, _ -> key == id }
            return decision.result.await()
        }
        try {
            return work?.awaitDecision(id, JsonInstant.encodeToString(request), ::waitForUser) ?: waitForUser()
        } finally {
            synchronized(decisions) {
                decisions.remove(id)
                requests.value = requests.value.filterNot { it.id == id }
            }
        }
    }

    fun canReviewDispatch(id: String, route: CompanionRoute): Boolean = synchronized(decisions) {
        decisions[id]?.dispatch?.canReview(route) == true
    }

    fun recheckDispatch(assistantId: Uuid, conversationId: Uuid?, next: SubagentPolicy) {
        expire { _, decision -> decision.dispatch?.revokedBy(assistantId, conversationId, next) == true }
    }

    private fun expire(matches: (String, Decision) -> Boolean) {
        val expired = synchronized(decisions) {
            val revoked = decisions.filter { (id, decision) -> matches(id, decision) }
            if (revoked.isEmpty()) return
            decisions.keys.removeAll(revoked.keys)
            requests.value = requests.value.filterNot { it.id in revoked }
            revoked.values
        }
        expired.forEach { it.result.completeExceptionally(IllegalStateException("派发权限已变更。")) }
    }

    fun resolve(conversationId: String, id: String, allow: Boolean): Boolean = synchronized(decisions) {
        if (requests.value.none { it.id == id && it.conversationId == conversationId }) return false
        val chosen = decisions.remove(id)?.result?.complete(allow) == true
        if (chosen) requests.value = requests.value.filterNot { it.id == id }
        chosen
    }
}

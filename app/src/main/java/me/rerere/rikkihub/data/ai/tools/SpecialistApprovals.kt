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

    private val decisions = mutableMapOf<String, CompletableDeferred<Boolean>>()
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
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val id = Uuid.random().toString()
        val work = currentCoroutineContext()[WorkRun]
        val request = Request(id, conversationId, name, global, operation, path, before, after,
            work?.task?.id, work?.task?.attempt)
        val decision = CompletableDeferred<Boolean>()
        suspend fun waitForUser(): Boolean {
            synchronized(decisions) {
                decisions[id] = decision
                requests.value += request
            }
            return decision.await()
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

    fun resolve(conversationId: String, id: String, allow: Boolean): Boolean = synchronized(decisions) {
        if (requests.value.none { it.id == id && it.conversationId == conversationId }) return false
        val chosen = decisions.remove(id)?.complete(allow) == true
        if (chosen) requests.value = requests.value.filterNot { it.id == id }
        chosen
    }
}

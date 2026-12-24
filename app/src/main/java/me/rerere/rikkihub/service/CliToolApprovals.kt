package me.rerere.rikkihub.service

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.TOOL_REVIEW
import me.rerere.rikkihub.data.ai.tools.ToolReview
import me.rerere.rikkihub.data.ai.tools.externalReview
import me.rerere.rikkihub.data.ai.tools.matchesApprovalTarget
import me.rerere.rikkihub.data.ai.tools.refreshedReview
import me.rerere.rikkihub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AcpPermissionOutcome
import me.rerere.rikkihub.data.cli.AcpPermissionRequest
import me.rerere.rikkihub.data.cli.AcpSession
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.BridgeTool
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliApprovalDecision
import me.rerere.rikkihub.data.cli.CliHistory
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.cli.CliSkills
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/** One owner per prompt. A changed preview gets a fresh answer key, never a new native invocation. */
internal class CliToolApprovals(
    private val context: Context,
    private val conversationId: Uuid,
    private val messageId: Uuid,
    private val cli: ConversationCliSession,
    private val manager: AcpSessionManager,
    private val tools: Map<String, BridgeTool>,
    private val repository: WorkspaceRepository,
    private val workspace: WorkspaceEntity?,
    private val scope: String?,
    private val cwd: String,
    private val current: suspend () -> Boolean,
    private val publish: ((UIMessage) -> UIMessage) -> Unit,
    private val save: suspend () -> Unit,
    private val verify: suspend (String, ToolReview) -> JsonObject,
    private val owner: Job? = null,
    private val slot: WorkCoordinator.Slot? = null,
    private val live: AcpSessionManager.Live? = null,
    private val resultCurrent: suspend () -> Boolean = current,
    private val work: WorkRun? = null,
) {
    private val managed = cli.agentId == CliAgent.AGY && live?.launch?.agyProfileHash != null
    private val policyEpoch = workspace?.let { repository.runtimeGate.currentEpoch(it.id) }
    private val seen = ConcurrentHashMap.newKeySet<String>()
    private val userRefusals = ConcurrentHashMap.newKeySet<String>()
    private val grants = ConcurrentHashMap<String, Pair<String, JsonObject>>()
    private class Write(val tool: String, val args: JsonObject, val review: ToolReview) {
        var verification: Job? = null
    }
    private class Command(val channel: AcpSession.Channel, val args: JsonObject, val lease: WorkspaceRuntimeGate.WriteLease) {
        var post: JsonObject? = null
        var output: String? = null
        val confirmedCall get() = post?.takeIf { output != null && it.str("result") == output }?.obj("toolCall")
    }
    private val writes = ConcurrentHashMap<String, Write>()
    private val commands = ConcurrentHashMap<String, Command>()
    private val leases = ConcurrentHashMap<String, WorkspaceRuntimeGate.WriteLease>()

    // Only this prompt's decisions can settle its send, never the status of a replayed tool card.
    fun refusalsFor(replyId: Uuid): Set<String> =
        if (replyId == messageId && userRefusals.size == seen.size) userRefusals else emptySet()

    fun nativeNeedsApproval(name: String): Boolean {
        if (!managed || workspace == null) return false
        val stable = when (name) {
            "read_file", "view_file" -> BuiltinToolIds.WORKSPACE_READ_FILE
            "write_file" -> BuiltinToolIds.WORKSPACE_WRITE_FILE
            "edit_file" -> BuiltinToolIds.WORKSPACE_EDIT_FILE
            "run_command" -> BuiltinToolIds.WORKSPACE_SHELL
            else -> return false
        }
        return resolveWorkspaceToolApproval(stable, workspace.toolApprovalOverrides())
    }

    private val targetBound = cli.agyBindingSource?.let { source ->
        workspace != null && !cli.usesSharedWorkspace && cli.agyBindingId == source.targetBindingId &&
            (cli.hostKey == null || cli.hostKey == workspace.id)
    } ?: true

    suspend fun admitExternal(id: String, name: String, args: JsonObject): Boolean {
        val target = tools[name] ?: return false
        if (!targetBound) return false
        if (target.needsApproval && cli.permissionMode == CliPermissionMode.ASK && !grants.remove(id, name to args)) return false
        return current() && (target !is BridgeTool.ExternalMcp || target.isCurrent())
    }

    suspend fun afterWrite(payload: JsonObject) {
        val call = payload.obj("toolCall") ?: return
        val id = call.str("id") ?: return
        val write = writes[id] ?: return
        if (call.str("name") != write.tool || call.obj("args") != write.args) return
        if (!writes.remove(id, write)) return
        withContext(NonCancellable) {
            val success = payload.str("error") == ""
            val review = verifyWrite(id, write, success) ?: return@withContext
            publishReview(id, review)
            if (!success && review["verified"] == JsonPrimitive(true)) work?.endNative(id, WorkStage.PROCESSED, call)
        }
    }

    fun onNativeUpdate(channel: AcpSession.Channel, update: JsonObject) {
        val id = update.str("toolCallId") ?: return
        val command = commands[id]
        if (command != null) {
            if (channel !== command.channel || live?.mainChannel !== channel || owner?.isActive != true ||
                update.str("sessionUpdate") != "tool_call_update" || update.str("name") != "run_command" ||
                "sessionId" in update && update.str("sessionId") != channel.sessionId ||
                update.obj("rawInput") != command.args || update.obj("args") != command.args
            ) return
            val output = ToolOutputFile.backgroundResult(update) ?: return
            synchronized(command) {
                command.output = output
                if (command.confirmedCall != null) command.lease.close()
            }
            return
        }
        if (leases[id]?.isClosed != false) return
        val write = writes[id] ?: return
        // A completion alone cannot prove a change. Leave unverifiable calls available for their real Post.
        if (write.review.relative == null || write.review.after == null || write.review.before == write.review.after) return
        val owner = owner ?: return
        val live = live ?: return
        // The ACP reader must keep draining frames while the approved version is checked on disk.
        val job = synchronized(write) {
            if (live.bridge?.claimNativeFileCompletion(channel.sessionId, update, owner) != true) return
            CoroutineScope(owner + Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
                withContext(NonCancellable) {
                    val review = verifyWrite(id, write, hasReceipt = false)
                    if (review != null && review["verified"] == JsonPrimitive(true)) {
                        publishReview(id, review)
                        work?.endNative(id, WorkStage.PROCESSED, update)
                        finishWrite(id)
                    } else if (owner.isActive) {
                        manager.closeConversation(conversationId, live.session)
                    }
                }
            }.also { write.verification = it }
        }
        job.start()
    }

    private suspend fun verifyWrite(id: String, write: Write, hasReceipt: Boolean): JsonObject? {
        if (workspace == null || repository.runtimeGate.currentEpoch(workspace.id) != policyEpoch || !resultCurrent()) return null
        // Cancellation can precede or follow the actual write. Only compare the approved change on disk.
        val result = if (hasReceipt || write.review.before != write.review.after) verify(id, write.review)
            else write.review.display
        if (repository.runtimeGate.currentEpoch(workspace.id) != policyEpoch || !resultCurrent()) return null
        return if (result["verified"] == JsonPrimitive(true)) result
            else JsonObject(result + ("verified" to JsonPrimitive(false)))
    }

    private fun publishReview(id: String, review: JsonObject) {
        publish { message ->
            message.copy(parts = message.parts.map { part ->
                if (message.id != messageId || part !is UIMessagePart.Tool || part.toolCallId != id ||
                    part.approvalState is ToolApprovalState.Denied
                ) part
                else part.copy(metadata = JsonObject(part.metadata.orEmpty() + (TOOL_REVIEW to review)))
            })
        }
    }

    suspend fun settleNativeWrites() {
        val live = live ?: return
        // Both readers have drained. Supplement only the paired Post that lacked an exit code.
        for ((id, command) in commands) {
            val call = synchronized(command) { command.confirmedCall } ?: continue
            work?.endNative(id, WorkStage.PROCESSED, call)
        }
        for ((id, write) in writes) {
            val verification = synchronized(write) { write.verification }
            verification?.join()
            if (leases[id]?.isClosed != false) continue
            // No confirmed completion. Keep the original lease across shutdown and the final read.
            if (live.process.isAlive) manager.closeConversation(conversationId, live.session)
            if (live.process.isAlive) continue
            try {
                val review = verifyWrite(id, write, hasReceipt = false)
                if (review != null) publishReview(id, review)
                val verified = review?.get("verified") == JsonPrimitive(true)
                work?.endNative(id, if (verified) WorkStage.PROCESSED else WorkStage.UNKNOWN)
            } finally {
                finishWrite(id)
            }
        }
    }

    private fun finishWrite(id: String, payload: JsonObject? = null) {
        val lease = leases.remove(id) ?: return
        writes.remove(id)
        if (!lease.command || payload != null &&
            (payload.str("hookEventName") == "PreToolUse" || AcpLocalBridge.commandExited(payload))
        ) {
            commands.remove(id)
            lease.close()
        } else if (payload?.str("hookEventName") == "PostToolUse" && payload.str("error") == "") {
            // A background Post may omit the numeric exit. The original ACP frame can arrive on either side of it.
            val command = commands[id]
            val call = payload.obj("toolCall")
            if (command != null && payload.str("conversationId") == command.channel.sessionId &&
                (payload["stepIdx"] as? JsonPrimitive)?.intOrNull?.let { it >= 0 } == true &&
                call?.str("name") == "run_command" && call.obj("args") == command.args
            ) synchronized(command) {
                command.post = payload
                if (command.confirmedCall != null) lease.close()
            }
        }
        slot?.nativeFinished(id)
    }

    fun afterNativeTool(payload: JsonObject) {
        val id = payload.obj("toolCall")?.str("id") ?: return
        finishWrite(id, payload)
    }

    suspend fun ask(request: AcpPermissionRequest, commandNeedsApproval: Boolean? = null): AcpPermissionOutcome {
        return slot?.branch { decideRequest(request, commandNeedsApproval) } ?: decideRequest(request, commandNeedsApproval)
    }

    private suspend fun decideRequest(request: AcpPermissionRequest, commandNeedsApproval: Boolean?): AcpPermissionOutcome {
        val id = request.toolCallId
        if (!targetBound || id.isBlank() || !seen.add(id)) return AcpPermissionOutcome.Cancelled
        val call = request.toolCall
        val name = call.str("name") ?: call.str("toolName").orEmpty()
        val native = managed && workspace != null && name in nativeEffects
        val input = call.obj("rawInput") ?: call.obj("args") ?: JsonObject(emptyMap())
        val server = input.str("ServerName") ?: input.str("serverName") ?: input.str("server_name")
        val wireName = (input.str("ToolName") ?: input.str("toolName") ?: input.str("tool_name"))
            ?.takeIf { !native && server == AcpLocalBridge.SERVER_NAME }
        val bridgeTool = tools[wireName]
        val recipient = bridgeTool as? BridgeTool.ExternalMcp
        val args = input.obj("Arguments") ?: input.obj("arguments") ?: JsonObject(emptyMap())
        val once = request.options.firstOrNull { it.kind == "allow_once" }
        val reject = request.options.firstOrNull { it.kind == "reject_once" }
        val auto = if (cli.isFreehandAgy) {
            if (commandNeedsApproval == null) return AcpPermissionOutcome.Cancelled
            !commandNeedsApproval
        } else !nativeNeedsApproval(name) && (cli.permissionMode == CliPermissionMode.AUTO ||
            !native && (CliHistory.isHistoryRead(call) || CliSkills.isSkillsRead(call) || bridgeTool?.needsApproval == false))
        val allow = once ?: request.options.firstOrNull {
            !managed && !cli.isFreehandAgy && cli.permissionMode == CliPermissionMode.AUTO && it.kind == "allow_always"
        }
        val paired = managed && !cli.isFreehandAgy && (native || name == "read_file" || name == "view_file")
        suspend fun valid(): Boolean {
            currentCoroutineContext().ensureActive()
            if (owner?.isActive == false || !current() || wireName != null && bridgeTool == null ||
                recipient?.isCurrent() == false
            ) return false
            if (!managed || workspace == null) return true
            if (repository.runtimeGate.currentEpoch(workspace.id) != policyEpoch) return false
            if (name != "run_command") return true
            return if (cli.isFreehandAgy) {
                repository.freehandCommandState(workspace, cwd, scope) == WorkspaceRepository.CommandState.AVAILABLE
            } else repository.agyHookCapabilities(workspace.id).bash == true
        }
        suspend fun preview(): ToolReview? = if (recipient != null) {
            ToolReview(externalReview(recipient.recipient, recipient.tool.name))
        } else if (cli.agentId == CliAgent.AGY && workspace != null && wireName == null) {
            ToolReview.capture(repository, workspace, name, input, scope, cwd)
        } else null

        fun card(state: ToolApprovalState, review: JsonObject? = null, status: String? = null) = publish { message ->
            val shown = if (status != null || message.getTools().none { it.toolCallId == id }) {
                AcpParts.fold(message, JsonObject(call + mapOf(
                    "sessionUpdate" to JsonPrimitive("tool_call"), "status" to JsonPrimitive(status ?: "pending"),
                )))
            } else message
            shown.copy(parts = shown.parts.map { part ->
                if (part !is UIMessagePart.Tool || part.toolCallId != id) part
                else part.copy(
                    approvalState = state,
                    metadata = if (review == null) part.metadata else JsonObject(part.metadata.orEmpty() + (TOOL_REVIEW to review)),
                    output = if (state is ToolApprovalState.Denied) {
                        listOf(UIMessagePart.Text(state.reason.ifBlank { context.getString(R.string.cli_tool_denied) }))
                    } else part.output,
                )
            })
        }
        suspend fun deny(reason: String, byUser: Boolean = false): AcpPermissionOutcome {
            val declined = byUser && paired && native && reject != null && reject.optionId.isNotBlank() &&
                request.options.count { it.optionId == reject.optionId } == 1 && valid()
            card(ToolApprovalState.Denied(reason), status = if (declined) "denied" else null)
            save()
            if (declined) {
                currentCoroutineContext().ensureActive()
                userRefusals.add(id)
            }
            return reject?.let { AcpPermissionOutcome.Selected(it.optionId) } ?: AcpPermissionOutcome.Cancelled
        }
        val expired = context.getString(R.string.agy_approval_expired)
        suspend fun waitForDecision(displayed: JsonObject?) = coroutineScope {
            val key = displayed?.str("decisionId") ?: id
            val waiter = manager.awaitApproval(conversationId, messageId, key) ?: return@coroutineScope null
            val revoke = if (managed && workspace != null) launch {
                repository.runtimeGate.epochsFlow(workspace.id).first { it.policyEpoch != policyEpoch }
                waiter.complete(CliApprovalDecision.Deny(expired))
            } else null
            try {
                card(ToolApprovalState.Pending, displayed, status = "pending")
                save()
                slot?.awaitApproval(waiter) {
                    if (paired && owner != null) live?.bridge?.pauseNativeApproval(id, owner)
                } ?: waiter.await()
            } finally {
                revoke?.cancel()
                waiter.cancel()
            }
        }

        var issued = false
        suspend fun decide(): AcpPermissionOutcome {
            if (allow == null) return deny(context.getString(R.string.agy_approval_no_once))
            if (!valid()) return deny(expired)
            var review = if (auto) null else preview()
            var displayed = review?.display
            while (true) {
                if (!auto) {
                    if (native && displayed?.str("target") == null) return deny(expired)
                    val decision = waitForDecision(displayed) ?: return AcpPermissionOutcome.Cancelled
                    if (decision is CliApprovalDecision.Deny) return deny(decision.reason, decision.byUser)
                    if (!valid()) return deny(expired)
                }

                val lease = if (native) {
                    ToolReview.reserveNativeWrite(repository, checkNotNull(workspace), name, input, scope, cwd)
                        ?: return deny(expired)
                } else null
                try {
                    if (!valid()) return deny(expired)
                    val latest = if (auto && !native && recipient == null) null else preview()
                    val previous = review?.display
                    if (native && latest?.display?.str("target") == null) return deny(expired)
                    if (!auto && (previous != null && !previous.matchesApprovalTarget(latest?.display) ||
                            previous == null && latest != null)
                    ) {
                        review = latest
                        displayed = latest?.display?.refreshedReview() ?: return deny(expired)
                        continue
                    }
                    if (!valid()) return deny(expired)
                    if (bridgeTool?.needsApproval == true && wireName != null) {
                        val stamp = args.str(AcpLocalBridge.OPERATION)
                        if (stamp != null && stamp != id) return deny(expired)
                        grants[id] = wireName to JsonObject(args - AcpLocalBridge.OPERATION)
                    }
                    if (paired && (owner == null ||
                        live?.bridge?.approveNative(id, owner, latest?.relative != null && latest.after != null) != true)
                    ) return deny(expired)
                    if (!auto || latest != null) {
                        card(if (auto) ToolApprovalState.Auto else ToolApprovalState.Approved, latest?.display)
                    }
                    if (lease != null) {
                        manager.trackNativeWrite(checkNotNull(live).session, lease)
                        slot?.nativeStarted(id)
                        leases[id] = lease
                        if (lease.command && cli.isFreehandAgy) {
                            commands[id] = Command(checkNotNull(live.mainChannel), input, lease)
                        }
                    }
                    if (latest?.writing == true) writes[id] = Write(name, input, latest)
                    issued = true
                    return AcpPermissionOutcome.Selected(allow.optionId)
                } finally {
                    if (!issued) lease?.close()
                }
            }
        }

        return try {
            if (cli.agentId == CliAgent.AGY) withTimeoutOrNull(290_000L) { decide() }
                ?: deny(context.getString(R.string.agy_approval_timeout))
            else decide()
        } finally {
            if (paired && native && !issued) work?.endNative(id, WorkStage.DISCARDED, call)
        }
    }

    private companion object {
        val nativeEffects = setOf("write_file", "edit_file", "run_command")
    }
}

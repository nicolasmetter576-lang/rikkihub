package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.AIAvatar
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.TOOL_REVIEW
import me.rerere.rikkihub.data.ai.tools.ToolReview
import me.rerere.rikkihub.data.ai.tools.matchesApprovalTarget
import me.rerere.rikkihub.data.ai.tools.review
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.service.ToolOutputFile
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.generateUnifiedDiff
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * ACP transcript → chat message parts.
 *
 * Tool calls become [UIMessagePart.Tool] named `acp_<name|kind>` (agy sends a private `name`
 * such as `run_command`; standard agents only a `kind`). Everything ACP-specific stays in
 * `metadata.acp`: kind, title, status, locations and the non-text content (diffs, terminals);
 * its presence marks a part as belonging to a CLI session.
 */
object AcpParts {
    const val TOOL_PREFIX = "acp_"
    const val PLAN_TOOL = "acp_plan"
    const val ASK_QUESTION = "acp_ask_question"
    const val META_KEY = "acp"
    private const val META_PENDING_OUTPUT = "_pendingOutput"
    private const val META_PLACEHOLDER = "_placeholder"

    fun isAcpTool(part: UIMessagePart.Tool): Boolean = part.metadata?.containsKey(META_KEY) == true

    internal fun hasPlaceholderOutput(part: UIMessagePart.Tool): Boolean =
        (part.metadata?.obj(META_KEY)?.get(META_PLACEHOLDER) as? JsonPrimitive)?.booleanOrNull == true

    fun status(part: UIMessagePart.Tool): String? = part.metadata?.obj(META_KEY)?.str("status")

    private val background = Regex("""(?i)^\s*(?:tool is running as a )?background task with task id:\s*['"`]?([\w.-]+)?""")
    private val notifiedTask = Regex("""(?i)^\s*task id\s*:\s*([\w.-]+)""")

    internal fun commandCall(id: String, input: JsonObject, status: String) = buildJsonObject {
        put("sessionUpdate", "tool_call")
        put("name", "run_command")
        put("toolCallId", id)
        put("rawInput", input)
        put("title", input.str("CommandLine") ?: input.str("command") ?: "run_command")
        put("status", status)
    }

    internal fun startCommand(
        message: UIMessage, id: String, input: JsonObject, workspaceId: String, sessionId: String,
        commandChannel: String? = null, attemptId: String? = null,
    ): UIMessage {
        val started = fold(message, commandCall(id, input, "in_progress"))
        return started.copy(parts = started.parts.map { part ->
            if (part !is UIMessagePart.Tool || part.toolCallId != id) part else {
                val acp = part.metadata?.obj(META_KEY).orEmpty() + buildMap {
                    commandChannel?.let { put("commandChannel", JsonPrimitive(it)) }
                    put("commandOrigin", JsonPrimitive(CliPrompts.hash("${message.id}/$attemptId/$id")))
                    put("freehandWorkspaceId", JsonPrimitive(workspaceId))
                    put("sessionId", JsonPrimitive(sessionId))
                }
                part.copy(metadata = JsonObject(part.metadata.orEmpty() + (META_KEY to JsonObject(acp))))
            }
        })
    }

    internal fun checkpointFailed(message: UIMessage, id: String): UIMessage {
        val reason = "执行记录保存失败，命令未执行。"
        return message.copy(parts = message.parts.map { part ->
            if (part !is UIMessagePart.Tool || part.toolCallId != id) part else part.copy(
                output = listOf(UIMessagePart.Text(reason)),
                metadata = stripTransientAcpMeta(part.metadata, "failed"),
                approvalState = ToolApprovalState.Denied(reason),
                startedAt = null,
            )
        })
    }

    internal fun commandResult(message: UIMessage, id: String, payload: JsonObject): UIMessage {
        val output = payload["toolResponse"] ?: payload["toolOutput"] ?: payload["result"] ?: return message
        val code = ToolOutputFile.postExit(payload)
        if (code == null && !background.containsMatchIn(ToolOutputFile.commandText(output)) &&
            (output as? JsonObject)?.get("backgroundTaskId") == null
        ) return message
        return fold(message, buildJsonObject {
            put("sessionUpdate", "tool_call_update")
            put("toolCallId", id)
            put("status", "completed")
            code?.let { put("exitCode", it) }
            put("rawOutput", output)
        })
    }

    internal fun unconfirmedWorkspace(part: UIMessagePart.Tool): String? {
        if (part.approvalState is ToolApprovalState.Denied || part.approvalState is ToolApprovalState.Pending) return null
        val acp = part.metadata?.obj(META_KEY) ?: return null
        return acp.str("freehandWorkspaceId")?.takeIf {
            acp.str("sessionId") != null && acp.str("status") in setOf("background", "interrupted_unconfirmed", "in_progress")
        }
    }

    internal fun detachFreehandCommands(message: UIMessage): UIMessage {
        if (message.getTools().none { isAcpTool(it) && (!it.isExecuted || unconfirmedWorkspace(it) != null) }) return message
        val interrupted = finishInterrupted(message, "历史审批已失效，命令未执行。")
        return interrupted.copy(parts = interrupted.parts.map { part ->
            if (part !is UIMessagePart.Tool || !isAcpTool(part)) return@map part
            val meta = part.metadata.orEmpty()
            val acp = meta[META_KEY] as? JsonObject ?: return@map part
            part.copy(
                approvalState = if (part.approvalState is ToolApprovalState.Pending) {
                    ToolApprovalState.Denied("历史审批已失效。")
                } else part.approvalState,
                metadata = JsonObject(meta + (META_KEY to JsonObject(acp - "sessionId" - "commandChannel" - "commandOrigin"))),
            )
        })
    }

    private fun unconfirmed(part: UIMessagePart.Tool): UIMessagePart.Tool {
        val text = pendingOutputOf(part).takeIf { it.isNotBlank() }?.let { listOf(UIMessagePart.Text(it)) }.orEmpty()
        val reason = if (part.toolName == "acp_run_command") "回复已停，命令是否结束未确认" else "回复已停，文件是否写入未确认"
        return part.copy(
            output = part.output.takeUnless { hasPlaceholderOutput(part) }.orEmpty() + text + UIMessagePart.Text(reason),
            metadata = stripTransientAcpMeta(part.metadata, "interrupted_unconfirmed"),
            finishedAt = null,
        )
    }

    /** A delayed receipt can only close the original card in the original ACP session. */
    internal fun backgroundCommand(tool: UIMessagePart.Tool, sid: String, channel: String?): Boolean {
        val info = tool.metadata?.obj(META_KEY) ?: return false
        return info.str("sessionId") == sid && info.str("commandChannel") == channel && status(tool) == "background"
    }

    internal fun disconnected(message: UIMessage, sid: String, channel: String?): UIMessage {
        if (message.getTools().none { backgroundCommand(it, sid, channel) }) return message
        return message.copy(parts = message.parts.map {
            if (it is UIMessagePart.Tool && backgroundCommand(it, sid, channel)) unconfirmed(it) else it
        })
    }

    private fun UIMessagePart.Tool.matchesReceipt(sid: String, channel: String?, id: String?, task: String?): Boolean {
        val acp = metadata?.obj(META_KEY) ?: return false
        if (acp.str("sessionId") != sid || acp.str("commandChannel") != channel) return false
        val originalTask = acp.str("backgroundTaskId")
        return (id == toolCallId || id == null && task != null && task == originalTask) &&
            (task == null || originalTask == null || task == originalTask)
    }

    /** Edited versions can share the original command, but two invocations can reuse a task id. */
    internal fun uniqueBackgroundReceipt(
        messages: Sequence<UIMessage>, sessionId: String, update: JsonObject, channel: String?,
    ): Boolean {
        val id = update.str("toolCallId")
        val task = taskId(update, outputText(update))
        var origin: String? = null
        var input: String? = null
        for (message in messages) for (tool in message.getTools()) {
            if (!tool.matchesReceipt(sessionId, channel, id, task)) continue
            val key = tool.metadata?.obj(META_KEY)?.str("commandOrigin") ?: "${message.id}/${tool.toolCallId}"
            if (origin != null && (origin != key || input != tool.input)) return false
            origin = key
            input = tool.input
        }
        return origin != null
    }

    internal fun backgroundReceipt(message: UIMessage, sessionId: String, update: JsonObject, channel: String? = null): UIMessage {
        val id = update.str("toolCallId")
        val task = taskId(update, outputText(update))
        val candidate = message.getTools().singleOrNull { tool ->
            status(tool) in setOf("background", "interrupted_unconfirmed") && tool.matchesReceipt(sessionId, channel, id, task)
        } ?: return message
        val receipt = JsonObject(update + ("toolCallId" to JsonPrimitive(candidate.toolCallId)))
        val parts = upsertTool(message.parts, receipt, Clock.System.now(), create = false)
        return if (parts == message.parts) message else message.copy(parts = parts)
    }

    private fun taskId(update: JsonObject, text: String): String? {
        for (source in listOfNotNull(update, update.obj("rawOutput"), update.obj("_meta"), update.obj("metadata"))) {
            (source.str("backgroundTaskId") ?: source.str("taskId") ?: source.str("task_id"))
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val header = ToolOutputFile.commandText(update["rawOutput"], text)
        val notification = update.str("sessionUpdate") in setOf("task_update", "task_notification")
        val match = background.find(header) ?: if (notification) notifiedTask.find(header) else null
        return match?.groupValues?.get(1)?.trimEnd('.')?.takeIf { it.isNotBlank() }
    }

    internal fun openToolIds(message: UIMessage): Set<String> = message.parts.mapNotNullTo(mutableSetOf()) {
        if (it is UIMessagePart.Tool && isAcpTool(it) && !it.isExecuted) it.toolCallId else null
    }

    internal fun checkpointProgress(message: UIMessage): Int = message.parts.sumOf { part ->
        if (part is UIMessagePart.Tool && part.isExecuted) {
            if (hasPlaceholderOutput(part)) 1 else 2
        } else 0
    }

    /** A `!command` card: run by rikkihub itself, never seen by the agent. */
    fun isLocalCommand(part: UIMessagePart): Boolean =
        part is UIMessagePart.Tool && (part.metadata?.obj(META_KEY)?.get("local") as? JsonPrimitive)?.booleanOrNull == true

    internal fun isLocalRecord(message: UIMessage, next: UIMessage? = null): Boolean {
        if (message.cliHistoryStatus == "action" || message.parts.isNotEmpty() && message.parts.all(::isLocalCommand)) return true
        if (message.role != MessageRole.USER || message.literalInput) return false
        if (message.parts.isNotEmpty() && message.parts.all {
                it is UIMessagePart.Text && it.metadata?.obj(META_KEY)?.str("localPair") != null
            }) return true
        val tool = next?.parts?.singleOrNull() as? UIMessagePart.Tool ?: return false
        if (!isLocalCommand(tool) || tool.metadata?.obj(META_KEY)?.str("localPair") != null) return false
        val text = message.toRawText()
        if (!text.startsWith("!")) return false
        val command = tool.metadata?.obj(META_KEY)?.str("title")
            ?: runCatching { (JsonInstant.parseToJsonElement(tool.input) as? JsonObject)?.str("command") }.getOrNull()
        return command == null || command == text.drop(1)
    }

    internal fun UIMessage.tagLocalCommand(pair: String): UIMessage = copy(parts = parts.map { part ->
        val info = JsonObject(part.metadata?.obj(META_KEY).orEmpty() + mapOf(
            "local" to JsonPrimitive(true), "localPair" to JsonPrimitive(pair),
        ))
        val metadata = JsonObject(part.metadata.orEmpty() + (META_KEY to info))
        when (part) {
            is UIMessagePart.Text -> part.copy(metadata = metadata)
            is UIMessagePart.Tool -> part.copy(metadata = metadata)
            else -> part
        }
    })

    fun titleOf(tool: UIMessagePart.Tool): String {
        val title = tool.metadata?.obj(META_KEY)?.str("title")?.replace("\n", " ")?.trim()
        return title?.takeIf { it.isNotEmpty() }
            ?: tool.toolName.removePrefix(TOOL_PREFIX).replace('_', ' ')
    }

    /** Unified diffs of the `diff` content items (`{path, oldText, newText}`). */
    fun unifiedDiffOf(tool: UIMessagePart.Tool): String? {
        val content = tool.metadata?.obj(META_KEY)?.arr("content") ?: return null
        val diffs = content.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            if (obj.str("type") != "diff") return@mapNotNull null
            val path = obj.str("path") ?: return@mapNotNull null
            generateUnifiedDiff(obj.str("oldText").orEmpty(), obj.str("newText").orEmpty(), path)
        }
        return diffs.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    /** Coalesces adjacent same-kind ACP text/thought chunks while preserving first timestamps and empty chunks. */
    internal class TextRuns {
        private class Run(val kind: String, val startedAt: Instant) {
            val text = StringBuilder()
        }

        private val runs = ArrayList<Run>(2)

        val dirty: Boolean get() = runs.isNotEmpty()

        fun offer(update: JsonObject, now: Instant = Clock.System.now()): Boolean {
            val kind = update.str("sessionUpdate")
            if (kind != "agent_message_chunk" && kind != "agent_thought_chunk") return false
            val text = update.obj("content")?.textOrNull() ?: return true
            val last = runs.lastOrNull()
            if (last != null && last.kind == kind) {
                last.text.append(text)
            } else {
                runs.add(Run(kind, now).also { it.text.append(text) })
            }
            return true
        }

        fun drainInto(base: UIMessage): UIMessage {
            if (runs.isEmpty()) return base
            var current = base
            for (i in runs.indices) {
                val run = runs[i]
                current = appendChunk(current, run.kind, run.text.toString(), run.startedAt)
            }
            runs.clear()
            return current
        }

        fun clear() {
            runs.clear()
        }
    }

    /** For consumers that read only progress checkpoints and the final reply. Owned by one prompt. */
    internal class Transcript {
        private var message = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        private val runs = TextRuns()

        fun ingest(update: JsonObject, now: Instant = Clock.System.now()) {
            if (!runs.offer(update, now)) {
                message = fold(snapshot(), update, now)
            }
        }

        fun snapshot(): UIMessage {
            if (!runs.dirty) return message
            // The first chunk opens a thought or closes it, even when that chunk is empty.
            message = runs.drainInto(message)
            return message
        }

        fun finish(reason: String): UIMessage {
            message = finishTools(snapshot(), reason)
            return message
        }
    }

    /** Folds one `session/update` of the current turn into the assistant [message]. */
    fun fold(message: UIMessage, update: JsonObject, now: Instant = Clock.System.now()): UIMessage =
        when (val kind = update.str("sessionUpdate")) {
            "agent_message_chunk", "agent_thought_chunk" -> update.obj("content")?.textOrNull()?.let { text ->
                appendChunk(message, kind, text, now)
            } ?: message
            "tool_call" -> message.copy(parts = upsertTool(closeReasoning(message.parts, now), update, now, create = true))
            "tool_call_update" -> message.copy(parts = upsertTool(message.parts, update, now, create = false))
            "task_update", "task_notification" -> {
                val task = taskId(update, outputText(update))
                val tool = message.getTools().singleOrNull {
                    task != null && it.metadata?.obj(META_KEY)?.str("backgroundTaskId") == task
                }
                val session = tool?.metadata?.obj(META_KEY)?.str("sessionId")
                if (session == null) message else backgroundReceipt(message, session, update, tool.metadata?.obj(META_KEY)?.str("commandChannel"))
            }
            "plan" -> message.copy(parts = upsertPlan(closeReasoning(message.parts, now), update))
            else -> message
        }

    internal fun foldStopped(message: UIMessage, update: JsonObject): UIMessage {
        when (update.str("sessionUpdate")) {
            "task_update", "task_notification" -> return fold(message, update)
            "tool_call", "tool_call_update" -> Unit
            else -> return message
        }
        val id = update.str("toolCallId") ?: return message
        val tool = message.getTools().singleOrNull { it.toolCallId == id && isAcpTool(it) } ?: return message
        if (tool.approvalState is ToolApprovalState.Denied || tool.isPending ||
            update.str("status") in setOf("pending", "in_progress")
        ) return message
        val name = tool.metadata?.obj(META_KEY)?.str("name")
        if (name != null && update.str("name")?.let { it != name } == true) return message
        val raw = update["rawInput"] ?: update["args"]
        if (raw != null && raw !is JsonNull && !(raw is JsonObject && raw.isEmpty()) && tool.inputAsJson() != raw) return message
        val receipt = JsonObject(update - setOf("rawInput", "args", "name", "kind", "title", "locations"))
        val parts = upsertTool(message.parts, receipt, Clock.System.now(), create = false)
        return if (parts == message.parts) message else message.copy(parts = parts)
    }

    /** Local PostToolUse can finish after the stop click. Never replace the frozen body or approval. */
    internal fun mergeStoppedTools(frozen: UIMessage, next: UIMessage): UIMessage {
        if (frozen.id != next.id) return frozen
        val tools = next.getTools()
        var changed = false
        val parts = frozen.parts.map { part ->
            if (part !is UIMessagePart.Tool || !isAcpTool(part) || part.approvalState is ToolApprovalState.Denied) return@map part
            val receipt = tools.singleOrNull { it.toolCallId == part.toolCallId } ?: return@map part
            if (receipt.toolName != part.toolName || receipt.input != part.input || !isAcpTool(receipt)) return@map part
            val metadata = part.metadata.orEmpty().toMutableMap()
            receipt.metadata?.obj("tool_result")?.let { metadata["tool_result"] = it }
            val review = receipt.review
            if (review != null && review["verified"] == JsonPrimitive(true) && part.review?.matchesApprovalTarget(review) == true) {
                metadata[TOOL_REVIEW] = review
            }
            val previous = part.metadata?.obj(META_KEY)
            val incoming = receipt.metadata?.obj(META_KEY)
            val command = if (part.toolName == "acp_run_command" && previous != null && incoming != null &&
                previous.str("commandOrigin") != null && previous.str("commandOrigin") == incoming.str("commandOrigin") &&
                previous.str("commandChannel") == incoming.str("commandChannel") && previous.str("sessionId") == incoming.str("sessionId") &&
                (status(part) !in setOf("completed", "failed") || hasPlaceholderOutput(part)) &&
                status(receipt) in setOf("completed", "failed", "background") &&
                receipt.isExecuted && !hasPlaceholderOutput(receipt)
            ) {
                metadata[META_KEY] = incoming
                part.copy(output = receipt.output, finishedAt = receipt.finishedAt)
            } else part
            if (metadata == part.metadata) return@map part
            changed = true
            val merged = command.copy(metadata = JsonObject(metadata))
            if (status(part) == "interrupted_unconfirmed") merged.settleEffect(false, Clock.System.now()) ?: merged else merged
        }
        return if (changed) frozen.copy(parts = parts) else frozen
    }

    // A cancelled ACP call can report an empty failure after PostToolUse has already verified the file.
    private fun UIMessagePart.Tool.settleEffect(interrupted: Boolean, now: Instant?): UIMessagePart.Tool? {
        if (approvalState is ToolApprovalState.Denied || approvalState is ToolApprovalState.Pending ||
            isExecuted && !hasPlaceholderOutput(this) && status(this) != "interrupted_unconfirmed"
        ) return null
        val write = toolName == "acp_write_file" || toolName == "acp_edit_file"
        if (!write && toolName != "acp_run_command") return null
        val result = metadata?.obj("tool_result") ?: review?.obj("tool_result")
        val verified = write && (review?.get("verified") == JsonPrimitive(true) ||
            result?.str("kind") == "write" && result["verified"] == JsonPrimitive(true))
        if (!verified) {
            if (!interrupted || status(this) == "interrupted_unconfirmed") return null
            // A legacy ACP card can be in progress before the host has issued any execution permission.
            val reviewed = review?.let {
                it.str("target") != null && (if (write) ToolReview(it).writing else it.str("operation") == "command")
            } == true
            val command = if (write) null else metadata?.obj(META_KEY)
            val checkpoint = command?.str("freehandWorkspaceId") != null && command.str("sessionId") != null
            if (!reviewed && !checkpoint && result?.str("kind") != (if (write) "write" else "command")) return null
            return unconfirmed(this)
        }
        return copy(
            output = listOf(UIMessagePart.Text("已核对，文件已写入。")),
            metadata = stripTransientAcpMeta(metadata, "completed"),
            finishedAt = finishedAt ?: now,
        )
    }

    /**
     * End of turn: every ACP tool without output gets one, so no card stays "running" or is
     * later taken for an interrupted call. An [ASK_QUESTION] card gets an empty output: it is
     * answered by the user's next message. The others show [reason] (e.g. cancelled).
     */
    fun finishTools(
        message: UIMessage,
        reason: String,
        now: Instant = Clock.System.now(),
        cancelledCalls: Set<String>? = null,
        disconnected: Boolean = false,
    ): UIMessage =
        message.copy(parts = closeReasoning(message.parts, now).map { part ->
            if (part is UIMessagePart.Tool && isAcpTool(part)) {
                part.settleEffect(cancelledCalls != null || disconnected, now)?.let { return@map it }
                if (unconfirmedWorkspace(part) != null && status(part) != "interrupted_unconfirmed" &&
                    (status(part) != "background" || disconnected || cancelledCalls != null)
                ) return@map unconfirmed(part)
                // A cancel can be followed by an empty "failed" frame. Never rewrite a previous failure
                // or an actual result delivered during cancellation.
                val cancelledPlaceholder = cancelledCalls != null && part.toolCallId in cancelledCalls &&
                    status(part) == "failed" && hasPlaceholderOutput(part) && part.approvalState !is ToolApprovalState.Denied
                if (!part.isExecuted || cancelledPlaceholder) {
                    val staged = pendingOutputOf(part)
                    val text = when {
                        part.toolName == ASK_QUESTION -> ""
                        staged.isNotBlank() -> "$staged\n[${reason.removeSurrounding("[", "]")}]"
                        else -> reason
                    }
                    part.copy(
                        output = listOf(UIMessagePart.Text(text)),
                        metadata = stripTransientAcpMeta(part.metadata, when {
                            part.toolName == ASK_QUESTION && cancelledCalls == null -> null
                            cancelledCalls != null -> "cancelled"
                            else -> "interrupted"
                        }),
                        approvalState = if (part.isPending) ToolApprovalState.Auto else part.approvalState,
                        finishedAt = part.finishedAt ?: now,
                    )
                } else {
                    val cleanedMeta = stripTransientAcpMeta(part.metadata)
                    if (cleanedMeta === part.metadata) part else part.copy(metadata = cleanedMeta)
                }
            } else {
                part
            }
        })

    /**
     * Stale CLI recovery (process killed before [finishTools] could run): closes unfinished ACP
     * tools without faking a denied approval state or a post-restart duration, and seals open
     * reasoning blocks within the message's known activity window. Returns [message] unchanged
     * when nothing needed closing.
     */
    fun finishInterrupted(
        message: UIMessage,
        reason: String,
        now: Instant = Clock.System.now(),
        closeOpenReasoning: Boolean = true,
        keepBackground: Boolean = false,
    ): UIMessage {
        var latestActivity: Instant? = null
        for (part in message.parts) {
            val candidate = when (part) {
                is UIMessagePart.Tool -> part.finishedAt ?: part.startedAt
                is UIMessagePart.Reasoning -> part.finishedAt ?: part.createdAt
                else -> null
            }
            if (candidate != null && (latestActivity == null || candidate > latestActivity)) {
                latestActivity = candidate
            }
        }
        var changed = false
        val updatedParts = message.parts.map { part ->
            when {
                part is UIMessagePart.Reasoning && part.finishedAt == null && closeOpenReasoning -> {
                    changed = true
                    val sealed = (latestActivity?.coerceAtMost(now) ?: part.createdAt)
                        .coerceAtLeast(part.createdAt)
                    part.copy(finishedAt = sealed)
                }
                part is UIMessagePart.Tool && unconfirmedWorkspace(part) != null &&
                    status(part) != "interrupted_unconfirmed" && (!keepBackground || status(part) != "background") -> {
                    changed = true
                    unconfirmed(part)
                }
                part is UIMessagePart.Tool && isAcpTool(part) && (!part.isExecuted || hasPlaceholderOutput(part)) -> {
                    part.settleEffect(interrupted = true, now = null)?.let {
                        changed = true
                        return@map it
                    }
                    if (part.isExecuted) return@map part
                    changed = true
                    val staged = pendingOutputOf(part)
                    if (part.toolName == ASK_QUESTION) {
                        part.copy(
                            output = listOf(UIMessagePart.Text("")),
                            metadata = stripTransientAcpMeta(part.metadata),
                        )
                    } else {
                        val text = if (staged.isNotBlank()) "$staged\n[${reason.removeSurrounding("[", "]")}]" else reason
                        part.copy(
                            output = listOf(UIMessagePart.Text(text)),
                            metadata = stripTransientAcpMeta(part.metadata, status = "interrupted"),
                        )
                    }
                }
                part is UIMessagePart.Tool && isAcpTool(part) -> {
                    val cleanedMeta = stripTransientAcpMeta(part.metadata)
                    if (cleanedMeta !== part.metadata) {
                        changed = true
                        part.copy(metadata = cleanedMeta)
                    } else {
                        part
                    }
                }
                else -> part
            }
        }
        return if (changed) message.copy(parts = updatedParts) else message
    }

    private fun pendingOutputOf(part: UIMessagePart.Tool): String =
        part.metadata?.obj(META_KEY)?.str(META_PENDING_OUTPUT).orEmpty()

    private fun stripTransientAcpMeta(metadata: JsonObject?, status: String? = null): JsonObject? {
        val previous = metadata?.obj(META_KEY) ?: return metadata
        // A synthetic completion is still missing a result after saving and reloading the conversation.
        val keepPlaceholder = status == null && previous.str("status") == "completed"
        val hasTransient = META_PENDING_OUTPUT in previous || !keepPlaceholder && META_PLACEHOLDER in previous
        val statusUnchanged = status == null || previous.str("status") == status
        if (!hasTransient && statusUnchanged) return metadata
        val updated = JsonObject(buildMap {
            previous.forEach { (key, value) ->
                if (key != META_PENDING_OUTPUT && (key != META_PLACEHOLDER || keepPlaceholder)) put(key, value)
            }
            if (status != null) put("status", JsonPrimitive(status))
        })
        return JsonObject(metadata.orEmpty() + (META_KEY to updated))
    }

    private fun JsonObject.textOrNull(): String? = if (str("type") == "text") str("text") else null

    private fun closeReasoning(parts: List<UIMessagePart>, now: Instant): List<UIMessagePart> {
        var closed: MutableList<UIMessagePart>? = null
        for (index in parts.indices) {
            val part = parts[index]
            if (part is UIMessagePart.Reasoning && part.finishedAt == null) {
                if (closed == null) closed = parts.toMutableList()
                closed[index] = part.copy(finishedAt = now)
            }
        }
        return closed ?: parts
    }

    private fun appendChunk(message: UIMessage, kind: String, text: String, now: Instant): UIMessage {
        val thought = kind == "agent_thought_chunk"
        val parts = if (thought) message.parts else closeReasoning(message.parts, now)
        val last = parts.lastOrNull()
        val updated = when {
            thought && last is UIMessagePart.Reasoning && last.finishedAt == null ->
                parts.toMutableList().also { it[it.lastIndex] = last.copy(reasoning = last.reasoning + text) }
            thought -> parts + UIMessagePart.Reasoning(reasoning = text, createdAt = now, finishedAt = null)
            last is UIMessagePart.Text -> parts.toMutableList().also { it[it.lastIndex] = last.copy(text = last.text + text) }
            else -> parts + UIMessagePart.Text(text)
        }
        return message.copy(parts = updated)
    }

    private fun upsertTool(parts: List<UIMessagePart>, update: JsonObject, now: Instant, create: Boolean): List<UIMessagePart> {
        val id = update.str("toolCallId") ?: return parts
        val index = parts.indexOfFirst { it is UIMessagePart.Tool && it.toolCallId == id }
        // Updates for calls of an earlier turn (agy finishes a question when it is answered) are not ours.
        if (index < 0 && !create) return parts
        val existing = parts.getOrNull(index) as? UIMessagePart.Tool
        val previous = existing?.metadata?.obj(META_KEY) ?: JsonObject(emptyMap())
        val prevStaged = previous.str(META_PENDING_OUTPUT).orEmpty()
        val wasPlaceholder = (previous[META_PLACEHOLDER] as? JsonPrimitive)?.booleanOrNull == true
        val incoming = outputText(update)
        val reported = update.str("status")
        val name = previous.str("name") ?: update.str("name")
        val command = name == "run_command"
        if (existing?.approvalState is ToolApprovalState.Denied) return parts
        val raw = update["rawInput"]?.takeUnless { it is JsonNull } ?: update["args"]?.takeUnless { it is JsonNull }
        val input = raw?.let { JsonInstant.encodeToString(JsonElement.serializer(), it) }
        val native = command || name == "write_file" || name == "edit_file" || name == "read_file" || name == "view_file"
        if (native && existing != null) {
            if (update.str("name")?.let { it != name } == true) return parts
            if (input != null && input != "{}" && existing.input != "{}" &&
                input != existing.input && existing.inputAsJson() != raw
            ) return parts
        }
        val task = if (command) taskId(update, incoming) else null
        val oldTask = previous.str("backgroundTaskId")
        if (oldTask != null && task != null && task != oldTask) return parts
        val prior = previous.str("status")
        if (prior in setOf("completed", "failed") && !wasPlaceholder &&
            reported != null && reported != prior
        ) return parts
        val tracking = prior == "background" || prior == "interrupted_unconfirmed"
        val header = if (command) ToolOutputFile.commandText(update["rawOutput"], incoming) else ""
        val code = if (command) ToolOutputFile.exitCode(update, update["rawOutput"], header, previous.str("sessionId")) else null
        val backgrounded = command && code == null && (background.containsMatchIn(header) ||
            update["backgroundTask"] == JsonPrimitive(true) || task != null && !tracking)
        if (previous["backgroundTask"] == JsonPrimitive(true) && (!tracking || backgrounded)) return parts
        if ("freehandWorkspaceId" in previous && prior == "in_progress") {
            // ACP can report an empty failed frame while cancelling, without an exit receipt.
            if (reported == "pending" || reported == "failed" && code == null && incoming.isBlank()) return parts
        }
        val status = when {
            backgrounded -> "background"
            code != null && (reported == "completed" || reported == "failed" || tracking) -> if (code == 0) "completed" else "failed"
            tracking && (reported !in setOf("completed", "failed") || incoming.isBlank()) -> return parts
            else -> reported ?: prior ?: "pending"
        }
        val finished = status == "completed" || status == "failed"
        val initialName = update.str("name") ?: update.str("kind") ?: previous.str("name") ?: previous.str("kind") ?: "other"
        val base = existing ?: UIMessagePart.Tool(toolCallId = id, toolName = TOOL_PREFIX + initialName, input = input ?: "{}")

        val nextOutput: List<UIMessagePart>
        var nextStaged: String? = null
        var nextPlaceholder = false
        if (status == "background") {
            nextOutput = listOf(UIMessagePart.Text(incoming.ifBlank { "已转入后台" }))
        } else if (tracking && finished) {
            nextOutput = listOf(UIMessagePart.Text(incoming.ifBlank { "退出码 $code" }))
        } else if (!finished) {
            nextOutput = base.output
            if (base.output.isEmpty()) {
                nextStaged = incoming.ifBlank { prevStaged }.takeIf { it.isNotBlank() }
            }
        } else if (base.output.isEmpty() || wasPlaceholder) {
            val resolved = incoming.ifBlank { prevStaged }
            nextOutput = when {
                resolved.isNotBlank() -> listOf(UIMessagePart.Text(resolved))
                code != null -> listOf(UIMessagePart.Text("退出码 $code"))
                else -> {
                    nextPlaceholder = true
                    listOf(UIMessagePart.Text("[$status]"))
                }
            }
        } else {
            nextOutput = base.output
        }

        val acp = JsonObject(buildMap {
            previous.forEach { (key, value) ->
                if (key != META_PENDING_OUTPUT && key != META_PLACEHOLDER) put(key, value)
            }
            update.str("name")?.let { put("name", JsonPrimitive(it)) }
            update.str("kind")?.let { put("kind", JsonPrimitive(it)) }
            update.str("title")?.let { put("title", JsonPrimitive(it)) }
            put("status", JsonPrimitive(status))
            if (backgrounded) put("backgroundTask", JsonPrimitive(true))
            task?.let { put("backgroundTaskId", JsonPrimitive(it)) }
            code?.let { put("exitCode", JsonPrimitive(it)) }
            if (command && (incoming.contains("truncated", true) || incoming.contains("/.gemini/") ||
                    incoming.contains("/.rikkihub-agy/") || update.obj("rawOutput")?.get("truncated") == JsonPrimitive(true) ||
                    update.obj("_meta")?.get("truncated") == JsonPrimitive(true))
            ) put("previewOnly", JsonPrimitive(true))
            (update["locations"] as? JsonArray)?.let { put("locations", it) }
            (update["content"] as? JsonArray)?.let { content ->
                val rich = content.filter { (it as? JsonObject)?.str("type") != "content" }
                if (rich.isNotEmpty()) put("content", JsonArray(rich))
            }
            nextStaged?.let { put(META_PENDING_OUTPUT, JsonPrimitive(it)) }
            if (nextPlaceholder) put(META_PLACEHOLDER, JsonPrimitive(true))
        })
        val tool = base.copy(
            toolName = TOOL_PREFIX + (acp.str("name") ?: acp.str("kind") ?: "other"),
            input = if (native && base.input != "{}") base.input else input ?: base.input,
            metadata = JsonObject(base.metadata.orEmpty() + (META_KEY to acp)),
            startedAt = base.startedAt ?: now.takeIf { status == "in_progress" || finished },
            finishedAt = when {
                status == "background" -> null
                finished -> base.finishedAt ?: now
                else -> base.finishedAt
            },
            output = nextOutput,
        )
        return if (existing == null) parts + tool else parts.toMutableList().also { it[index] = tool }
    }

    private fun outputText(update: JsonObject): String {
        val content = update.arr("content").mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            if (obj.str("type") == "content") obj.obj("content")?.textOrNull()?.takeIf { it.isNotBlank() } else null
        }
        if (content.isNotEmpty()) return content.joinToString("\n")
        return rawOutputText(update["rawOutput"] ?: update["output"] ?: update["message"])
    }

    private fun rawOutputText(raw: JsonElement?): String = when (raw) {
        is JsonObject -> {
            val primary = raw.nonBlankStr("output") ?: raw.nonBlankStr("stdout")
            val stderr = raw.nonBlankStr("stderr")
            when {
                primary != null && stderr != null -> when {
                    stderr in primary -> primary
                    primary.endsWith("\n") -> "$primary$stderr"
                    else -> "$primary\n$stderr"
                }
                primary != null -> primary
                stderr != null -> stderr
                else -> raw.nonBlankStr("error")
                    ?: raw.obj("error")?.nonBlankStr("message")
                    ?: raw.nonBlankStr("message")
                    ?: raw.nonBlankStr("text")
                    ?: raw.nonBlankStr("result")
                    ?: raw.nonBlankStr("content")
                    ?: textBlocksOf(raw["content"] as? JsonArray)
            }
        }
        is JsonArray -> textBlocksOf(raw)
        is JsonPrimitive -> raw.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }.orEmpty()
        else -> ""
    }

    private fun JsonObject.nonBlankStr(key: String): String? = str(key)?.takeIf { it.isNotBlank() }

    private fun textBlocksOf(array: JsonArray?): String =
        array.orEmpty().mapNotNull { item ->
            (item as? JsonObject)?.textOrNull()?.takeIf { it.isNotBlank() }
        }.joinToString("\n")

    private fun upsertPlan(parts: List<UIMessagePart>, update: JsonObject): List<UIMessagePart> {
        val entries = update.arr("entries").mapNotNull { it as? JsonObject }
        val text = entries.joinToString("\n") { entry ->
            val mark = when (entry.str("status")) {
                "completed" -> "[x]"
                "in_progress" -> "[~]"
                else -> "[ ]"
            }
            "$mark ${entry.str("content").orEmpty()}"
        }
        val plan = UIMessagePart.Tool(
            toolCallId = PLAN_TOOL,
            toolName = PLAN_TOOL,
            input = JsonInstant.encodeToString(JsonElement.serializer(), JsonArray(entries)),
            output = listOf(UIMessagePart.Text(text)),
            metadata = buildJsonObject { put(META_KEY, buildJsonObject { put("kind", "plan") }) },
        )
        val index = parts.indexOfFirst { it is UIMessagePart.Tool && it.toolCallId == PLAN_TOOL }
        return if (index < 0) parts + plan else parts.toMutableList().also { it[index] = plan }
    }
}

/**
 * Resolves the display [Model] for a message: live provider lookup first, then [UIMessage.snapshotModel],
 * falling back to [UIMessage.modelSnapshot] with [Uuid.NIL] when `modelId` is null (e.g. CLI messages).
 */
fun UIMessage.displayModelOrNull(providers: List<ProviderSetting>): Model? =
    modelId?.let { providers.findModelById(it) }
        ?: snapshotModel()
        ?: modelSnapshot?.let {
            Model(modelId = it.modelId, displayName = it.displayName, id = Uuid.NIL, avatar = it.avatar)
        }

fun UIMessage.displayModelOrNull(modelsById: Map<Uuid, Model>): Model? =
    modelId?.let { modelsById[it] }
        ?: snapshotModel()
        ?: modelSnapshot?.let {
            Model(modelId = it.modelId, displayName = it.displayName, id = Uuid.NIL, avatar = it.avatar)
        }

/**
 * 解析消息展示用的所属供应商后备头像：
 * 当前模型仍存在时严格按最新供应商设置（显式清除时不从旧快照复活）；
 * 仅在模型已删除或无 modelId（CLI 消息）时回退到 [ModelSnapshot.providerAvatar]。
 */
fun UIMessage.displayProviderAvatarOrNull(providers: List<ProviderSetting>): AIAvatar? {
    val liveModel = modelId?.let { providers.findModelById(it) }
    if (liveModel != null) {
        return liveModel.findProvider(providers, checkOverwrite = false)?.avatar
    }
    return modelSnapshot?.providerAvatar
}

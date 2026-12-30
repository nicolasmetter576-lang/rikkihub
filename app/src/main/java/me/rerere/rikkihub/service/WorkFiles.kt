package me.rerere.rikkihub.service

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ChatToolFactory
import me.rerere.rikkihub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkihub.data.ai.tools.review
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AgyGuardEvalContext
import me.rerere.rikkihub.data.cli.AgyGuardEvaluator
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.arr
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WORKSPACE_TEXT_EXTENSIONS
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.workspace.workspaceFileExtension
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceManager
import kotlin.uuid.Uuid

/** Snapshots come from successful writes. A path in an answer, command or diff alone is never read from disk. */
internal class WorkFiles(
    private val ledger: WorkLedger,
    private val task: WorkTask,
    private val workspaceId: String?,
    private val current: suspend () -> Boolean,
) {
    class SaveFailure(cause: Exception) : IllegalStateException(
        "工作区文件已写入，未能确认成果版本已保存。请核对原文件，不要重复写入。", cause,
    )

    private val writes = Channel<Pair<String, String>>(Channel.UNLIMITED)
    private val receipts = NativeReceipts { writes.trySend(it) }

    fun written(id: String, path: String, text: String, scope: String?, entry: WorkspaceFileEntry) {
        if (workspaceId != id || entry.path != path || entry.isDirectory || !deliverable(path, scope)) return
        if (text.isEmpty() || '\u0000' in text || entry.sizeBytes != text.toByteArray().size.toLong()) return
        writes.trySend(path to text)
    }

    fun verifiedWrite(callId: String, workspace: String, path: String, scope: String?, text: String) {
        if (task.role != "main" || workspaceId != workspace || !deliverable(path, scope) ||
            text.isEmpty() || '\u0000' in text
        ) return
        receipts.verified(callId, path, text)
    }

    fun nativeResult(ctx: AgyGuardEvalContext, payload: JsonObject) {
        if (task.role != "main" || ctx.usesSharedWorkspace || ctx.workspaceId != workspaceId || ctx.hostFilesDir == null) return
        val session = payload.str("conversationId") ?: return
        if (session.isBlank() || ctx.currentAcpSessionIdProvider?.invoke() != session || payload.str("error") != "") return
        val call = payload.obj("toolCall") ?: return
        val name = call.str("name") ?: return
        if (name !in ctx.allowedBuiltinTools || name != "write_file" && name != "edit_file") return
        val path = call.obj("args")?.str("Path") ?: return
        if (deliverable(path, ctx.filesScope)) receipts.record(call)
    }

    fun observe(message: UIMessage) {
        if (workspaceId == null || task.role != "main") return
        receipts.observe(message)
    }

    internal class NativeReceipts(private val onWrite: (Pair<String, String>) -> Unit) {
        private val pending = mutableMapOf<String, JsonObject>()
        private val seen = mutableSetOf<String>()
        private val lastWrite = mutableMapOf<String, Int>()
        private var latest: UIMessage? = null

        @Synchronized
        fun verified(id: String, path: String, text: String) {
            if (!seen.add(id) && pending.remove(id) == null) return
            val index = latest?.parts?.indexOfFirst { it is UIMessagePart.Tool && it.toolCallId == id } ?: -1
            if (index < (lastWrite[path] ?: -1)) return
            lastWrite[path] = index
            onWrite(path to text)
        }

        @Synchronized
        fun record(call: JsonObject) {
            val id = call.str("id")?.takeIf { it.isNotBlank() } ?: return
            if (!seen.add(id)) return
            pending[id] = call
            latest?.let { observe(it) }
        }

        @Synchronized
        fun observe(message: UIMessage) {
            latest = message
            if (pending.isEmpty()) return
            for ((index, part) in message.parts.withIndex()) {
                if (part !is UIMessagePart.Tool || !part.isExecuted) continue
                val call = pending[part.toolCallId] ?: continue
                // ACP can complete a card before the update containing the file diff.
                if (AcpParts.status(part) == "completed" && part.approvalState !is ToolApprovalState.Denied) {
                    val changes = part.metadata?.obj(AcpParts.META_KEY)?.arr("content").orEmpty()
                    if (changes.none {
                            it is JsonObject && it.str("type") == "diff" && it.str("newText") != null &&
                                (call.str("name") != "edit_file" || it.str("oldText") != null)
                        }) continue
                }
                pending.remove(part.toolCallId)
                val write = confirmedWrite(call, part) ?: continue
                // A late update must not replace a newer version of the same file.
                if (index <= (lastWrite[write.first] ?: -1)) continue
                lastWrite[write.first] = index
                onWrite(write)
            }
        }
    }

    // Drain receipts away from the workspace writer and the ACP reader. A storage problem must
    // not cancel the remaining generation, or make a completed write look safe to repeat.
    suspend fun recording(block: suspend () -> Unit): Unit = coroutineScope {
        if (workspaceId == null) return@coroutineScope block()
        var failure: Exception? = null
        val writer = launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable + Dispatchers.IO) {
                var versions: MutableMap<String, WorkVersion>? = null
                for ((path, text) in writes) {
                    try {
                        if (!current()) continue
                        val saved = versions ?: ledger.files(task.id).associateByTo(mutableMapOf()) { it.label }
                            .also { versions = it }
                        val previous = saved[path]
                        if (previous != null && previous.sha256 == CliPrompts.hash(text)) continue
                        saved[path] = ledger.save(task.conversationId, path, text, previous?.id, owner = task)
                    } catch (error: Exception) {
                        failure = error
                    }
                }
            }
        }
        try {
            block()
        } finally {
            writes.close()
            withContext(NonCancellable) { writer.join() }
        }
        failure?.let { throw SaveFailure(it) }
    }

    companion object {
        private val textExtensions = WORKSPACE_TEXT_EXTENSIONS - setOf(
            "env", "log", "ini", "conf", "cfg", "properties", "json", "json5", "xml", "yaml", "yml", "toml", "gitignore",
        )
        private val privateNames = setOf(
            "tmp", "temp", "temporary", "scratch", "cache", "logs", "log", "node_modules", "build", "private",
            "临时", "日志", "缓存", "私密", "密钥", "凭据", "密码", "备份",
            "secret", "secrets", "password", "passwords", "credential", "credentials", "token", "tokens",
            "api_key", "apikey", "key", "keys", "id_rsa", "id_ed25519", "backup", "bak", "part", "swp",
        )

        internal fun confirmedWrite(call: JsonObject, part: UIMessagePart.Tool): Pair<String, String>? {
            if (part.toolCallId != call.str("id") || !part.isExecuted || part.approvalState is ToolApprovalState.Denied ||
                part.review?.get("verified") == JsonPrimitive(false)
            ) return null
            val name = call.str("name")
            if (part.toolName != AcpParts.TOOL_PREFIX + name || AcpParts.status(part) != "completed") return null
            val args = call.obj("args") ?: return null
            val path = args.str("Path") ?: return null
            if (part.inputAsJson() != args) return null
            val changes = part.metadata?.obj(AcpParts.META_KEY)?.arr("content").orEmpty()
            val diff = changes.filterIsInstance<JsonObject>().singleOrNull { it.str("type") == "diff" } ?: return null
            if (diff.str("path") != path) return null
            val after = diff.str("newText") ?: return null
            if (after.isEmpty() || '\u0000' in after) return null
            val before = diff.str("oldText").orEmpty()
            if (name == "write_file") {
                val content = args.str("Content") ?: return null
                val expected = if (args["Append"] == JsonPrimitive(true)) before + content else content
                if (expected != after) return null
            } else if (name == "edit_file") {
                if ("Edits" in args) {
                    if ("Target" in args || "Replacement" in args) return null
                    val edits = args["Edits"] as? JsonArray ?: return null
                    if (edits.any { it !is JsonObject || it.str("Target") == null || it.str("Replacement") == null }) return null
                } else {
                    val target = args.str("Target")?.takeIf { it.isNotEmpty() } ?: return null
                    val replacement = args.str("Replacement") ?: return null
                    if (target in before && before.replaceFirst(target, replacement) == after) return path to after
                }
                val edit = AgyGuardEvaluator.simulateEditFile(before, args) as? AgyGuardEvaluator.EditSimulation.Simulated
                if (edit?.proposedText != after) return null
            } else return null
            return path to after
        }

        internal fun deliverable(path: String, scope: String?): Boolean {
            val root = WorkspaceManager.ROOTFS_WORKSPACE_DIR + "/"
            if (!path.startsWith(root) || path.any { it == '\\' || it.isISOControl() } ||
                workspaceFileExtension(path) !in textExtensions || WorkspaceManager.isReservedFileToolPath(path)
            ) return false
            val relative = path.removePrefix(root)
            if (scope != null && !WorkspaceFilesScope.contains(scope, relative)) return false
            return relative.split('/').none { part ->
                part.isBlank() || part.startsWith('.') || part.trim() != part ||
                    part.lowercase().substringBefore('.') in privateNames ||
                    part.lowercase().split('.', '-', '_', ' ').any { it in privateNames } ||
                    part.equals("AGENTS.md", true) || part.equals("SKILL.md", true)
            }
        }

        internal fun allowsRead(tools: List<Tool>, id: String, disabled: Set<String>): Boolean = tools.any { tool ->
            val binding = tool.workspaceIdentity ?: return@any false
            if (binding.workspaceId != id || binding.stableId in disabled || tool.name in disabled ||
                AcpLocalBridge.NATIVE_PREFIX + tool.name in disabled
            ) return@any false
            when (binding.stableId) {
                BuiltinToolIds.WORKSPACE_READ_FILE -> !tool.needsApproval(JsonObject(emptyMap()))
                else -> false
            }
        }

        suspend fun canRead(
            route: CompanionRoute,
            role: String,
            model: String?,
            tools: ChatToolFactory,
            workspaces: WorkspaceRepository,
            profiles: AgyProfileStore?,
            guardStore: AgyGuardConfigStore,
        ): Boolean {
            val id = route.conversation.effectivePrimaryWorkspaceId(route.settings)?.toString() ?: return false
            val workspace = workspaces.getById(id)?.takeIf { it.filesReady } ?: return false
            if (workspace.mode == WorkspaceMode.FREEHAND) return false
            val gate = workspaces.runtimeGate.snapshot(id)
            if (gate.closed || gate.sealed || gate.quarantined) return false
            val conversation = route.conversation
            val policy = ContextJournal.policy(conversation.id, role)
            val scope = if (conversation.workspaceCwdScoped) WorkspaceFilesScope.normalize(conversation.workspaceCwd) else null
            if (role == "companion") {
                // The board process's native read_file can be limited to history alone.
                return tools.specialists.withCompanionTools(route, stillCurrent = { true }) { offered ->
                    allowsRead(offered, id, policy.disabledTools)
                }
            }
            if (role != "main") return false
            val assistant = policy.assistant(route.assistant)
            val cli = conversation.cliSession
            if (cli != null) {
                if (profiles == null || cli.agentId != CliAgent.AGY || cli.usesSharedWorkspace || workspace.remoteEnabled) return false
                val local = workspaces.localWorkspaceDir(id, createIfMissing = false) ?: return false
                val host = workspaces.localFilesDir(id) ?: return false
                val approval = BuiltinToolIds.WORKSPACE_READ_FILE
                val approvals = workspace.toolApprovalOverrides()
                if (resolveWorkspaceToolApproval(approval, approvals) || approval in policy.disabledTools) return false
                return withContext(Dispatchers.IO) {
                    val guard = guardStore.load(local)
                    val mode = profiles.resolveEffectiveMode(cli, guard, usesSharedWorkspace = false)
                    mode != AgyProfileMode.RAW_AGY && "read_file" in profiles.selectTools(
                        cli, workspace, host, scope, assistant, guard, usesSharedWorkspace = false,
                        allowNativeSubagents = false, disabledNativeTools = policy.disabledNativeTools(mode, cli.replaceWorkspaceAgentBody),
                    ).effective
                }
            }
            val selected = model?.let { Uuid.parseOrNull(it) ?: return false } ?: assistant.chatModelId ?: route.settings.chatModelId
            val api = route.settings.findModelById(selected) ?: return false
            val snapshot = tools.createSnapshot(
                route.settings, assistant, api, conversation.workspaceCwd, workspace, conversation.id,
                conversation.workspaceCwdScoped, conversation = conversation, readOnly = true, disabledTools = policy.disabledTools,
            )
            return snapshot.isCurrent() && allowsRead(snapshot.tools, id, policy.disabledTools)
        }

        suspend fun forDelivery(
            ledger: WorkLedger,
            sender: WorkTask,
            recipient: WorkTask,
            canRead: suspend () -> Boolean,
        ): JsonArray = buildJsonArray {
            if (sender.status != WorkStatus.COMPLETED || sender.parentId != recipient.id ||
                sender.conversationId != recipient.conversationId || sender.anchor != recipient.anchor
            ) return@buildJsonArray
            val files = ledger.files(sender.id)
                .filter { it.conversationId == recipient.conversationId && deliverable(it.label, null) }
                .associateBy { it.label }
            if (files.isEmpty() || !canRead()) return@buildJsonArray
            for (version in files.values) {
                add(buildJsonObject {
                    put("version", version.id)
                    put("label", version.label)
                    put("sha256", version.sha256)
                    put("bytes", version.bytes)
                    put("text", ledger.text(version.id))
                })
            }
        }
    }
}

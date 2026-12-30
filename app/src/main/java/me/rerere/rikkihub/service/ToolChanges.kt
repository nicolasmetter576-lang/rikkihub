package me.rerere.rikkihub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolReview
import me.rerere.rikkihub.data.ai.tools.declaredWorkspaceToolIds
import me.rerere.rikkihub.data.ai.tools.review
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AgyGuardConfig
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AgyGuardEvaluator
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.arr
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveAssistant
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.utils.workspaceEditDiff
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceStorageArea
import kotlin.uuid.Uuid

@Serializable
internal data class ToolChangeRequest(val changeId: String, val action: String = "inspect")

@Serializable
internal data class ToolChangeResult(val status: String, val diff: String? = null, val path: String? = null)

/** Original text and write authority stay on this device and never travel with a copied tool card. */
internal class ToolChanges(
    private val repository: WorkspaceRepository,
    private val settings: SettingsStore,
    private val guards: AgyGuardConfigStore,
    val results: ToolResults,
    private val liveConversation: (Uuid) -> Conversation? = { null },
    private val conversation: suspend (Uuid) -> Conversation?,
) {
    private class Change(
        val conversationId: Uuid, val generation: Long, val messageId: Uuid, val callId: String,
        val assistant: Uuid, val binding: String, val workspace: String, val scope: String?,
        val tool: String, val epoch: Long, val config: AgyGuardConfig?,
        val nativeOwner: String?, val login: String?, val authGeneration: String?,
        val path: String, val relative: String, val original: String,
        val source: String, val revision: String,
    ) {
        val lock = Mutex()
        var result: ToolChangeResult? = null
    }

    private val changes = LinkedHashMap<String, Change>()
    private var characters = 0L
    private val gate get() = repository.runtimeGate

    suspend fun verify(
        conversationId: Uuid, messageId: Uuid, callId: String, workspace: String, scope: String?, review: ToolReview,
    ): JsonObject = withContext(Dispatchers.IO) {
        val info = review.display
        val path = info.str("path") ?: return@withContext info
        var result = JsonObject(info + mapOf(
            "verified" to JsonPrimitive(false),
            "tool_result" to buildJsonObject {
                put("v", 1)
                put("kind", "write")
                put("receiptId", Uuid.random().toString())
                put("verified", false)
            },
        ))
        val expected = review.after ?: return@withContext result
        val relative = review.relative ?: return@withContext result
        try {
            if (repository.filesRelativePath(workspace, path, scope) != relative) return@withContext result
            val editor = repository.EditorFile(workspace, WorkspaceStorageArea.FILES, relative)
            val chat = conversation(conversationId) ?: return@withContext result
            val entity = repository.getById(workspace) ?: return@withContext result
            val file = repository.localFilesDir(workspace)?.resolve(relative)?.canonicalFile
            val task = currentCoroutineContext()[WorkRun]?.task
            suspend fun identity() = if (chat.cliSession != null) file?.let(FileReadCoverage::stamp)
                else FileReadCoverage.identity(repository, entity, path, scope, task?.conversationId)
            val before = identity()
            val (disk, source) = editor.read(null)
            if (disk.revision != CliPrompts.hash(expected) || before != identity()) return@withContext result
            result = JsonObject(info + ("verified" to JsonPrimitive(true)))
            val receipt = results.verifiedWrite(
                chat, messageId, callId, workspace, path, scope, file, review, expected, before, disk.revision,
            )
            result = JsonObject(result + ("tool_result" to receipt))
            val original = review.before ?: return@withContext result
            if (original == expected || original.startsWith('\uFEFF') || '\r' in original ||
                disk.content != expected || review.revision != CliPrompts.hash(original)
            ) return@withContext result
            val native = chat.cliSession != null
            val tool = if (info.str("operation") == "edit") BuiltinToolIds.WORKSPACE_EDIT_FILE else BuiltinToolIds.WORKSPACE_WRITE_FILE
            val config = if (native) {
                guards.load(repository.localWorkspaceDir(workspace, createIfMissing = false) ?: return@withContext result)
            } else null
            val change = Change(
                conversationId, chat.generation, messageId, callId, chat.assistantId,
                chat.effectiveWorkspaceBindingId(settings.settingsFlow.value)
                    ?: settings.settingsFlow.value.workspaceBinding(chat.assistantId), workspace, scope, tool,
                gate.currentToolEpoch(workspace, tool), config, chat.cliSession?.localBinding, chat.cliSession?.agyLoginSource,
                settings.settingsFlow.value.agyAuthGeneration, path, relative, original, source, disk.revision,
            )
            val id = Uuid.random().toString()
            synchronized(changes) {
                changes[id] = change
                characters += original.length
                val oldest = changes.iterator()
                while (characters > AgyGuardEvaluator.MAX_LOCK_PREVIEW_BYTES || changes.size > 128) {
                    characters -= oldest.next().value.original.length
                    oldest.remove()
                }
            }
            JsonObject(result + ("changeId" to JsonPrimitive(id)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            result
        }
    }

    suspend fun review(conversationId: Uuid, request: ToolChangeRequest): ToolChangeResult = withContext(Dispatchers.IO) {
        val unavailable = ToolChangeResult("unavailable")
        val change = synchronized(changes) { changes[request.changeId] }
            ?.takeIf { it.conversationId == conversationId } ?: return@withContext unavailable
        change.lock.withLock {
            val owner = currentCoroutineContext().job
            fun authorized(liveChat: Conversation): Boolean {
                val active = settings.settingsFlow.value
                val disabled = ContextJournal.policy(conversationId).disabledTools
                val native = if (change.tool == BuiltinToolIds.WORKSPACE_EDIT_FILE) "edit_file" else "write_file"
                return owner.isActive && liveChat.deletedAt == null &&
                    liveChat.effectiveWorkspaceBindingId(active) == change.binding &&
                    change.workspace in liveChat.effectiveWorkspaceIds(active).map { it.toString() } &&
                    gate.currentToolEpoch(change.workspace, change.tool) == change.epoch &&
                    (change.config == null || change.authGeneration == active.agyAuthGeneration) &&
                    change.tool !in disabled && "agy:$native" !in disabled
            }
            val chat = conversation(conversationId) ?: return@withLock unavailable
            if (!authorized(chat)) return@withLock unavailable
            val isPrimary = chat.effectivePrimaryWorkspaceId(settings.settingsFlow.value)?.toString() == change.workspace
            val scope = if (isPrimary && chat.workspaceCwdScoped) WorkspaceFilesScope.normalize(chat.workspaceCwd) else null
            if (chat.generation != change.generation || chat.deletedAt != null || chat.assistantId != change.assistant ||
                scope != change.scope || (chat.cliSession != null) != (change.config != null) ||
                chat.cliSession?.localBinding != change.nativeOwner || chat.cliSession?.agyLoginSource != change.login
            ) return@withLock unavailable
            val card = chat.currentMessages.singleOrNull { it.id == change.messageId }?.getTools()?.singleOrNull {
                it.toolCallId == change.callId && it.review?.str("changeId") == request.changeId &&
                    it.approvalState !is ToolApprovalState.Denied && it.isExecuted
            } ?: return@withLock unavailable
            val workspace = repository.getById(change.workspace) ?: return@withLock unavailable
            if (change.tool !in declaredWorkspaceToolIds(workspace) || card.toolName in ContextJournal.policy(conversationId).disabledTools) {
                return@withLock unavailable
            }
            if (change.config != null) {
                val dir = repository.localWorkspaceDir(change.workspace, createIfMissing = false) ?: return@withLock unavailable
                if (guards.load(dir) != change.config || AcpParts.status(card) != "completed") return@withLock unavailable
                val diff = card.metadata?.obj(AcpParts.META_KEY)?.arr("content")?.filterIsInstance<JsonObject>()
                    ?.singleOrNull { it.str("type") == "diff" } ?: return@withLock unavailable
                if (diff.str("path") != change.path || diff.str("oldText") != change.original ||
                    diff.str("newText")?.let(CliPrompts::hash) != change.revision
                ) return@withLock unavailable
            }
            change.result?.let { return@withLock it }
            val editor = repository.EditorFile(change.workspace, WorkspaceStorageArea.FILES, change.relative)
            val suffix = ".original-${request.changeId.take(8)}"
            val lease = if (request.action == "undo" || request.action == "copy") {
                val target = if (request.action == "copy") change.path + suffix else change.path
                ToolReview.reserveNativeWrite(repository, workspace, "write_file", buildJsonObject { put("Path", target) }, scope, null)
            } else null
            var started = false
            try {
                if (repository.filesRelativePath(change.workspace, change.path, scope) != change.relative) return@withLock unavailable
                val (disk, source) = editor.read(null)
                val latest = conversation(conversationId) ?: return@withLock unavailable
                if (!authorized(latest) || latest.deletedAt != null || latest.generation != change.generation ||
                    latest.workspaceTarget(settings.settingsFlow.value) != chat.workspaceTarget(settings.settingsFlow.value) ||
                    latest.cliSession?.localBinding != change.nativeOwner || latest.cliSession?.agyLoginSource != change.login ||
                    change.config != null && !results.loginCurrent(change.workspace, change.login) ||
                    latest.currentMessages.afterContextClear().singleOrNull { it.id == change.messageId }
                        ?.getTools()?.singleOrNull { it.toolCallId == change.callId } != card
                ) return@withLock unavailable
                if (source != change.source || disk.revision != change.revision) {
                    if (request.action != "copy") {
                        return@withLock ToolChangeResult("changed", workspaceEditDiff(disk.content, change.original, change.path))
                    }
                    val copy = change.relative + suffix
                    started = true
                    val entry = repository.createFile(change.workspace, copy, change.original)
                    return@withLock ToolChangeResult("copied", path = entry.path).also { change.result = it }
                }
                if (request.action != "undo") return@withLock ToolChangeResult("ready")
                started = true
                val (revision, saved) = editor.write(
                    change.original,
                    change.revision,
                    change.source,
                    WorkspaceRepository.ReplyEdit(IntRange.EMPTY) {
                        authorized(liveConversation(conversationId) ?: latest)
                    },
                )
                val confirmed = editor.read(saved).first.revision == revision && revision == CliPrompts.hash(change.original)
                results.fileChanged(change.workspace, change.relative)
                ToolChangeResult(if (confirmed) "undone" else "unknown").also { change.result = it }
            } catch (cancelled: CancellationException) {
                if (started) change.result = ToolChangeResult("unknown")
                throw cancelled
            } catch (_: WorkspaceFileRevisionConflictException) {
                val diff = runCatching {
                    workspaceEditDiff(editor.read(null).first.content, change.original, change.path)
                }.getOrNull()
                ToolChangeResult("changed", diff)
            } catch (_: Exception) {
                if (started) ToolChangeResult("unknown").also { change.result = it } else unavailable
            } finally {
                lease?.close()
            }
        }
    }
}

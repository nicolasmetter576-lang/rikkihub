package me.rerere.rikkihub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkihub.data.ai.tavern.ProcessedInput
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.assistive.AssistivePostAction
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.addLocalFileUrls
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.model.isWorkspaceLocked
import me.rerere.rikkihub.data.model.isWorkspaceSelectionCorrupted
import me.rerere.rikkihub.data.model.localFileUrls
import me.rerere.rikkihub.data.siwc.SiwcPermit
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import kotlin.uuid.Uuid

internal const val DRAFT_QUOTE_PREFIX = "> "

@Serializable
data class WorkspaceTarget(
    val assistantId: Uuid,
    val workspaceId: Uuid?,
    val bindingId: String,
    val workspaceCwd: String?,
    val workspaceCwdScoped: Boolean,
    val generation: Long,
    val branch: String,
    val cliAgentId: String,
    val freehand: Boolean,
    val extraWorkspaceIds: List<Uuid> = emptyList(),
    val locked: Boolean = false,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val corrupted: Boolean = false,
) {
    val workspaceIds: List<Uuid>
        get() = when {
            workspaceId == null && extraWorkspaceIds.isEmpty() -> emptyList()
            extraWorkspaceIds.isEmpty() -> listOf(workspaceId!!)
            else -> (listOfNotNull(workspaceId) + extraWorkspaceIds).distinct()
        }
}

internal fun Conversation.workspaceTarget(settings: Settings): WorkspaceTarget? {
    settings.getAssistantById(assistantId) ?: return null
    val bindingId = effectiveWorkspaceBindingId(settings) ?: return null
    val ids = effectiveWorkspaceIds(settings)
    return WorkspaceTarget(
        assistantId = assistantId,
        workspaceId = ids.firstOrNull(),
        bindingId = bindingId,
        workspaceCwd = workspaceCwd,
        workspaceCwdScoped = workspaceCwdScoped,
        generation = generation,
        branch = selectedBranch,
        cliAgentId = cliSession?.agentId.orEmpty(),
        freehand = cliSession?.isFreehandAgy == true,
        extraWorkspaceIds = if (ids.size > 1) ids.drop(1) else emptyList(),
        locked = isWorkspaceLocked,
        corrupted = isWorkspaceSelectionCorrupted,
    )
}

@Serializable
data class HistoryRef(val nodeId: Uuid, val messageId: Uuid)

@Serializable
data class HistoryChoice(
    val mode: String,
    val selected: List<HistoryRef> = emptyList(),
    val selectionStamp: String? = null,
)

internal fun queuedHoldReason(current: String?, reason: String): String = when {
    current == "IMPORTED" || reason == "IMPORTED" -> "IMPORTED"
    current == "WORKSPACE_CHANGED" || reason == "WORKSPACE_CHANGED" -> "WORKSPACE_CHANGED"
    current == "HISTORY_CHOICE" || reason == "HISTORY_CHOICE" -> "HISTORY_CHOICE"
    else -> reason
}

data class ChatRequestRecovery(
    val pureTextWithoutTools: Boolean = false,
    val recentOnly: Boolean = false,
    val ocr: me.rerere.rikkihub.data.ai.transformers.OcrRecovery? = null,
    val skipQubaguRefine: Boolean = false,
) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ChatRequestRecovery>
}

data class QueuedMessage(
    val id: Uuid = Uuid.random(),
    val parts: List<UIMessagePart>,
    val answer: Boolean = true,
    val isEditing: Boolean = false,
    // Optional in-memory observer; null result means the queued message was withdrawn.
    val reply: CompletableDeferred<String?>? = null,
    val runId: Uuid = Uuid.random(),
    val modelOverrideId: Uuid? = null,
    val cliEffort: String? = null,
    val cliRevision: String? = null,
    val recovery: ChatRequestRecovery? = null,
    val literalInput: Boolean = false,
    val containsQuote: Boolean = false,
    val siwcPermit: SiwcPermit? = null,
    val postAction: AssistivePostAction = AssistivePostAction.NONE,
    val freehandBinding: FreehandBinding? = null,
    val expectedBranch: String? = null,
    val scriptVisit: Uuid? = null,
    val webOperation: Uuid? = null,
    val editToken: Uuid? = null,
    val workspace: WorkspaceTarget? = null,
    val historyChoice: HistoryChoice? = null,
    val holdReason: String? = null,
    internal val agyAuthGeneration: String? = null,
    // 双端继续与撤回要核对编辑后的版本，普通热队列的工具审批仍归原轮次。
    internal val queueRunId: Uuid = runId,
    internal val replyEpoch: Long? = null,
) {
    internal val operation: Uuid get() = webOperation ?: id

    internal fun matchesBranch(chat: Conversation): Boolean =
        (replyEpoch == null || replyEpoch == chat.replyEpoch) &&
            (expectedBranch == null || expectedBranch == chat.selectedBranch) &&
            (workspace == null || workspace.branch == chat.selectedBranch)

    internal fun matchesPermissions(chat: Conversation, settings: Settings, epoch: (String) -> Long): Boolean =
        (chat.cliSession?.agentId != CliAgent.AGY || agyAuthGeneration == settings.agyAuthGeneration) &&
            (!answer || freehandBinding == chat.queuedFreehandBinding(epoch))

    data class FreehandBinding(
        val assistantId: Uuid,
        val workspaceId: String?,
        val generation: Long,
        val cwd: String?,
        val scoped: Boolean,
        val policyEpoch: Long?,
        val permissionMode: me.rerere.rikkihub.data.cli.CliPermissionMode,
    )
}

// A workspace rename also advances the general policy epoch. Only a command revocation invalidates this grant.
internal fun WorkspaceRuntimeGate.queuedCommandEpoch(workspaceId: String): Long =
    currentToolEpoch(workspaceId, BuiltinToolIds.BASH)

internal fun Conversation.queuedFreehandBinding(epoch: (String) -> Long = { 0L }): QueuedMessage.FreehandBinding? =
    cliSession?.takeIf { it.isFreehandAgy }?.let {
        QueuedMessage.FreehandBinding(assistantId, it.freehandWorkspaceId, generation, workspaceCwd, workspaceCwdScoped,
            it.freehandWorkspaceId?.let(epoch), it.permissionMode)
    }

internal inline fun QueuedMessage.processInput(process: () -> ProcessedInput): ProcessedInput =
    if (literalInput) ProcessedInput(parts, metadata = null, globalVariables = null) else process()

data class MessageQueueState(
    val messages: List<QueuedMessage> = emptyList(),
    val paused: Boolean = false,
)

internal fun unreferencedQueuedAttachmentUrls(
    previous: QueuedMessage,
    conversations: List<Conversation>,
    pendingMessages: List<QueuedMessage>,
): Set<String> {
    val retained = buildSet {
        conversations.forEach { addLocalFileUrls(it) }
        pendingMessages.forEach { addLocalFileUrls(it.parts) }
    }
    return previous.parts.localFileUrls() - retained
}

/** Pending input is kept outside conversation history until dispatched. */
class MessageQueuePausedException : IllegalStateException()

class MessageQueue {
    sealed interface FinishEditResult {
        data class Applied(
            val previousForCleanup: QueuedMessage?,
            val updatedQueueRunId: Uuid? = null,
        ) : FinishEditResult
        data object AlreadyUnlocked : FinishEditResult
        data object EmptyInput : FinishEditResult
        data object NotFound : FinishEditResult
        data object LockChanged : FinishEditResult
    }

    private val mutableState = MutableStateFlow(MessageQueueState())
    val state = mutableState.asStateFlow()
    private val awaitingChoice = mutableSetOf<Uuid>()
    private var headWait: Job? = null
    @Volatile internal var userPaused = false
        private set

    private val QueuedMessage.held get() = holdReason != null || id in awaitingChoice

    private fun publish(messages: List<QueuedMessage>) {
        mutableState.value = MessageQueueState(messages, paused = userPaused || messages.firstOrNull()?.held == true)
    }

    // The command receipt needs the chat's generation slot. While waiting, leave the input at the head.
    internal fun registerWait(message: QueuedMessage, waiter: Job): Boolean {
        val accepted = synchronized(this) {
            if (headWait === waiter) return ownsHead(message)
            if (headWait != null || !ownsHead(message) || waiter.isCancelled || waiter.isCompleted) return@synchronized false
            headWait = waiter
            true
        }
        if (accepted) {
            waiter.invokeOnCompletion {
                synchronized(this) { if (headWait === waiter) headWait = null }
            }
        } else waiter.cancel()
        return accepted
    }

    @Synchronized
    internal fun finishWait(message: QueuedMessage, waiter: Job): Boolean {
        if (headWait !== waiter || !ownsHead(message)) return false
        headWait = null
        return !waiter.isCancelled
    }

    internal fun cancelWait() {
        val waiter = synchronized(this) { headWait.also { headWait = null } }
        waiter?.cancel()
    }

    private fun ownsHead(message: QueuedMessage): Boolean {
        val head = peekNext() ?: return false
        return head.id == message.id && head.operation == message.operation && head.queueRunId == message.queueRunId
    }

    private inline fun <T> changeHead(change: () -> T): T {
        var cancel: Job? = null
        val result = synchronized(this) {
            val head = state.value.messages.firstOrNull()
            val waiting = headWait
            val result = change()
            if (waiting != null && headWait === waiting && peekNext() !== head) {
                cancel = waiting
                headWait = null
            }
            result
        }
        // Cancellation may immediately resume the waiter and re-enter the session.
        cancel?.cancel()
        return result
    }

    fun enqueue(parts: List<UIMessagePart>, answer: Boolean = true, reply: CompletableDeferred<String?>? = null) =
        enqueue(QueuedMessage(parts = parts, answer = answer, reply = reply))

    @Synchronized
    fun isHeld(id: Uuid): Boolean = userPaused || state.value.messages.any { it.id == id && it.held }

    @Synchronized
    internal fun heldIds(): Set<Uuid> = state.value.messages.mapNotNullTo(linkedSetOf()) {
        if (userPaused || it.held) it.id else null
    }

    @Synchronized
    internal fun enqueue(message: QueuedMessage) {
        if (message.parts.isEmptyInputMessage()) {
            message.reply?.complete(null)
            return
        }
        publish(state.value.messages + message.copy(parts = message.parts.toList()))
    }

    /** 下一条会被 [takeNext] 取走的消息，不取走。队首被暂留或编辑时不跳过插队。 */
    @Synchronized
    fun peekNext(): QueuedMessage? {
        val current = state.value
        if (current.paused) return null
        return current.messages.firstOrNull()?.takeUnless { it.isEditing }
    }

    @Synchronized
    fun takeNext(): QueuedMessage? {
        if (headWait != null) return null
        val next = peekNext() ?: return null
        publish(state.value.messages.filterNot { it.id == next.id })
        return next
    }

    internal fun returnToFront(message: QueuedMessage) = changeHead {
        publish(listOf(message) + state.value.messages)
    }

    internal fun updateMessage(id: Uuid, clearChoice: Boolean = false, transform: (QueuedMessage) -> QueuedMessage) = changeHead {
        if (clearChoice) awaitingChoice.remove(id)
        publish(state.value.messages.map { if (it.id == id && it.holdReason == null) transform(it) else it })
    }

    @Synchronized
    internal fun continueHeld(id: Uuid, expectedRunId: Uuid, updated: QueuedMessage): Boolean {
        val messages = state.value.messages
        val previous = messages.firstOrNull { it.id == id } ?: return false
        if (!previous.held || previous.isEditing || previous.queueRunId != expectedRunId ||
            updated.id != id || updated.operation != previous.operation || updated.queueRunId == expectedRunId
        ) {
            return false
        }
        awaitingChoice.remove(id)
        val next = previous.copy(
            runId = updated.runId,
            queueRunId = updated.queueRunId,
            replyEpoch = updated.replyEpoch,
            workspace = updated.workspace,
            historyChoice = updated.historyChoice,
            holdReason = null,
            expectedBranch = updated.expectedBranch,
            freehandBinding = updated.freehandBinding,
            cliRevision = updated.cliRevision,
            siwcPermit = updated.siwcPermit,
            agyAuthGeneration = updated.agyAuthGeneration,
            recovery = null,
        )
        publish(messages.map { if (it.id == id) next else it })
        return true
    }

    fun remove(id: Uuid, expectedRunId: Uuid? = null): QueuedMessage? {
        val removed = changeHead {
            state.value.messages.find { it.id == id && (expectedRunId == null || it.queueRunId == expectedRunId) }?.also {
                awaitingChoice.remove(id)
                publish(state.value.messages.filterNot { msg -> msg.id == id })
            }
        }
        removed?.reply?.complete(null)
        return removed
    }

    fun beginEdit(id: Uuid): QueuedMessage? = changeHead {
        val message = state.value.messages.find { it.id == id && !it.isEditing } ?: return@changeHead null
        val locked = message.copy(isEditing = true, editToken = Uuid.random())
        publish(state.value.messages.map { if (it.id == id) locked else it })
        locked
    }

    fun finishEdit(id: Uuid, parts: List<UIMessagePart>? = null, siwcPermit: SiwcPermit? = null): QueuedMessage? =
        (finishEditWithToken(id, parts, siwcPermit, expectedEditToken = null) as? FinishEditResult.Applied)
            ?.previousForCleanup

    fun finishEditWithToken(
        id: Uuid,
        parts: List<UIMessagePart>? = null,
        siwcPermit: SiwcPermit? = null,
        expectedEditToken: Uuid? = null,
    ): FinishEditResult = changeHead {
        if (parts != null && parts.isEmptyInputMessage()) return@changeHead FinishEditResult.EmptyInput
        val previous = state.value.messages.find { it.id == id } ?: return@changeHead FinishEditResult.NotFound
        if (expectedEditToken != null) {
            if (!previous.isEditing) {
                return@changeHead if (parts == null) FinishEditResult.AlreadyUnlocked else FinishEditResult.LockChanged
            }
            if (previous.editToken != expectedEditToken) {
                return@changeHead FinishEditResult.LockChanged
            }
        }
        val unlocked = previous.copy(isEditing = false, editToken = null)
        val next = if (parts == null) unlocked else {
            val version = Uuid.random()
            val renewRun = previous.held || previous.historyChoice != null || previous.freehandBinding != null ||
                previous.siwcPermit != null || siwcPermit != null
            unlocked.copy(
                parts = parts.toList(),
                runId = if (renewRun) version else previous.runId,
                queueRunId = version,
                historyChoice = null,
                holdReason = if (previous.historyChoice != null) {
                    queuedHoldReason(previous.holdReason, "HISTORY_CHOICE")
                } else previous.holdReason,
                siwcPermit = siwcPermit.takeIf { previous.holdReason == null || previous.holdReason == "WAITING_SOURCE" },
                containsQuote = previous.containsQuote && parts.any {
                    it is UIMessagePart.Text && DRAFT_QUOTE_PREFIX in it.text
                },
            )
        }
        publish(state.value.messages.map { if (it.id == id) next else it })
        // 取消编辑只释放占位，不能清理原附件。
        FinishEditResult.Applied(previous.takeIf { parts != null }, next.queueRunId.takeIf { parts != null })
    }

    internal fun holdForChoice(reason: String? = null, affected: (QueuedMessage) -> Boolean) = changeHead {
        val messages = state.value.messages
        if (reason == null) {
            messages.filter(affected).mapTo(awaitingChoice) { it.id }
            publish(messages)
            return@changeHead
        }
        publish(messages.map { message ->
            if (!affected(message)) return@map message
            val hold = queuedHoldReason(message.holdReason, reason)
            message.copy(
                holdReason = hold,
                historyChoice = message.historyChoice.takeIf { hold == "WAITING_SOURCE" },
                siwcPermit = message.siwcPermit.takeIf { hold == "WAITING_SOURCE" },
            )
        })
    }

    fun pause() {
        val waiters = changeHead {
            userPaused = true
            mutableState.value = state.value.copy(paused = true)
            state.value.messages.mapNotNull { it.reply }
        }
        // completeExceptionally 会同步恢复等待者，不能在锁内执行
        waiters.forEach { it.completeExceptionally(MessageQueuePausedException()) }
    }

    fun failReplyWaiters(message: String) {
        state.value.messages.forEach {
            it.reply?.completeExceptionally(IllegalStateException(message))
        }
    }

    @Synchronized
    fun resume() {
        userPaused = false
        awaitingChoice.clear()
        publish(state.value.messages)
    }
}

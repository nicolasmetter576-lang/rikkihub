package me.rerere.rikkihub.service

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.claudelife.CacheWarmer
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.withoutTemporaryImagePreviews
import me.rerere.rikkihub.data.ai.GenerationAttemptProtocolException
import me.rerere.rikkihub.data.ai.restoreProtocolFailedAttempt
import me.rerere.rikkihub.data.ai.tavern.PreparedTurn
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.assistive.AssistivePostAction
import me.rerere.rikkihub.data.board.StewardLetters
import me.rerere.rikkihub.data.model.ChatWorkspaceSelection
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.freehand.ContextDisplay
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.ChatSendStore
import me.rerere.rikkihub.data.repository.ReplyPlan
import me.rerere.rikkihub.data.siwc.SiwcPermit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import me.rerere.rikkihub.data.cli.AgyDispatch
import me.rerere.rikkihub.data.cli.CliPrompts
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

private const val TAG = "ConversationSession"
private const val IDLE_TIMEOUT_MS = 5_000L

internal class ReplyAttempt(val conversationId: Uuid, val answerId: Uuid) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ReplyAttempt>
}

internal enum class TurnOutcomeKind { SEND, REGENERATE }

internal sealed interface TurnOutcome {
    val kind: TurnOutcomeKind
    val operationId: Uuid
    val assistantId: Uuid
    val generation: Long

    data class Published(
        override val kind: TurnOutcomeKind,
        override val operationId: Uuid,
        override val assistantId: Uuid,
        override val generation: Long,
        val userNodeId: Uuid,
        val userMessageId: Uuid,
        val queueRunId: Uuid? = null,
        val answerMessageId: Uuid? = null,
        val answerAnchorNodeId: Uuid? = null,
    ) : TurnOutcome

    data class Ended(
        override val kind: TurnOutcomeKind,
        override val operationId: Uuid,
        override val assistantId: Uuid,
        override val generation: Long,
    ) : TurnOutcome
}

internal data class BoundRegenerateTurn(
    val operationId: Uuid,
    val job: Job,
    val assistantId: Uuid,
    val generation: Long,
    val userNodeId: Uuid,
    val originalUserMessageId: Uuid,
    val originalAnswerNodeId: Uuid?,
    val originalAnswerMessageIds: Set<Uuid>,
    val nextUserNodeId: Uuid? = null,
    val allowUserReplacement: Boolean = false,
    @Volatile var expectedUserMessageId: Uuid = originalUserMessageId,
)

private const val MAX_TURN_OUTCOMES = 32

private fun UIMessage.hasDisplayableReplyContent(): Boolean {
    if (role != MessageRole.ASSISTANT || isContextCheckpoint || isSynthetic) return false
    val cleaned = withoutTemporaryImagePreviews()
    return cleaned.parts.any { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotEmpty()
            is UIMessagePart.Reasoning -> part.reasoning.isNotEmpty()
            is UIMessagePart.Notice -> false
            else -> true
        }
    }
}

data class AttachedSendState(
    val messageId: Uuid,
    val operationId: Uuid,
    val runId: Uuid,
    val canContinueDirectly: Boolean,
    val canContinueWithConfirm: Boolean,
    val targetChanged: Boolean = false,
    val reason: String? = null,
    val workspace: WorkspaceTarget? = null,
    val holdReason: String? = null,
)

class ConversationSession(
    val id: Uuid,
    initial: Conversation,
    private val scope: CoroutineScope,
    private val onIdle: (Uuid) -> Unit,
    private val onGenerationFinished: (Uuid, Throwable?) -> Unit = { _, _ -> },
    /**
     * 缓存保活（claudelife）：每个会话自有一个 warmer，同一时刻最多一个活动任务。
     * 参数为任务结束回调（用于恢复空闲回收）；null 表示不启用（测试/无 Koin 场景）。
     */
    cacheWarmerFactory: ((onTaskEnded: () -> Unit) -> CacheWarmer)? = null,
    private val onPendingApprovalChanged: (ConversationSession, Boolean) -> Unit = { _, _ -> },
) {
    // 会话状态
    val state = MutableStateFlow(initial)
    internal val contextDisplay = MutableStateFlow(ContextDisplay())
    /** 打开对话后已经算过一次。此后一轮没结束就不再变。 */
    @Volatile internal var contextDisplayReady = false
    internal val contextDisplayUpdates = MutableStateFlow(0L)
    internal var contextDisplayJob: Job? = null
    @Volatile internal var replyPlan: ReplyPlan? = null
    @Volatile internal var savingReply: Uuid? = null
    @Volatile internal var appliedWorkspaceBinding: String? = null
    @Volatile internal var appliedPrimaryWorkspaceId: Uuid? = null
    internal var tavernChat: TavernChat? = null
    internal var tavernContinuation: Job? = null
    internal var webResults: Pair<String, me.rerere.rikkihub.data.ai.tavern.TavernScriptEdits>? = null
    internal val leftScriptVisits = java.util.concurrent.ConcurrentHashMap.newKeySet<Uuid>()
    internal val acceptedWebSends = java.util.concurrent.ConcurrentHashMap.newKeySet<Uuid>()
    internal val webSendMessageIds = java.util.concurrent.ConcurrentHashMap<Uuid, Uuid>()
    internal val webSendInitialRunIds = java.util.concurrent.ConcurrentHashMap<Uuid, Uuid>()
    private val mutableTurnOutcomes = MutableStateFlow<Map<Uuid, TurnOutcome>>(emptyMap())
    internal val turnOutcomes: StateFlow<Map<Uuid, TurnOutcome>> = mutableTurnOutcomes.asStateFlow()
    private var activeRegenerateTurn: BoundRegenerateTurn? = null
    internal val commandWait = MutableStateFlow<Pair<Job, ChatService.Wait>?>(null)
    @Volatile internal var commandAction: Job? = null
    internal val dispatch = MutableStateFlow<AgyDispatch?>(null)
    internal val claimingQueueItems = mutableSetOf<Uuid>()
    internal val queuedSends = java.util.concurrent.ConcurrentHashMap<Uuid, Deferred<ChatSendStore.Target?>>()
    internal val acceptingWebSends = mutableMapOf<Uuid, Deferred<*>>()
    @Volatile internal var queueWrite: Deferred<*>? = null
    internal val mutableAttachedSend = MutableStateFlow<AttachedSendState?>(null)
    val attachedSend: StateFlow<AttachedSendState?> = mutableAttachedSend.asStateFlow()
    @Volatile internal var attachedSendTarget: ChatSendStore.Target? = null
    @Volatile internal var inFlightAttachedId: Uuid? = null
    @Volatile internal var unconfirmedAttachedId: Uuid? = null

    internal fun setAttachedSend(state: AttachedSendState?, target: ChatSendStore.Target?) {
        attachedSendTarget = if (state != null) target else null
        mutableAttachedSend.value = state
    }

    private val initializationMutex = Mutex()
    private val persistenceMutex = Mutex()
    internal val cliChoiceMutex = Mutex()
    internal val toolApprovalMutex = Mutex()
    @Volatile
    internal var pendingCliChoices = 0
    @Volatile
    private var initialized = false
    @Volatile
    internal var isRestoring = false
        private set
    private var cleanedUp = false
    private var lastPendingApproval: Boolean = initial.hasPendingApproval
    val messageQueue = MessageQueue()

    init {
        if (lastPendingApproval) {
            onPendingApprovalChanged(this, true)
        }
    }

    private fun syncPendingApprovalLocked() {
        if (cleanedUp) return
        val currentPending = this.state.value.hasPendingApproval
        if (currentPending != lastPendingApproval) {
            lastPendingApproval = currentPending
            onPendingApprovalChanged(this, currentPending)
        }
    }

    /**
     * Load once. A delayed DB read may not replace state edited while it was suspended.
     * [restore] runs on the loaded state before anyone waiting here continues; if it fails, the next call loads again.
     * It holds the initialization lock, so it may start jobs but must not wait for one.
     */
    suspend fun initialize(restore: suspend () -> Unit = {}, load: suspend () -> Conversation) {
        initializationMutex.withLock {
            if (initialized) return
            val before = state.value
            val loaded = load()
            require(loaded.id == id)
            synchronized(this) {
                if (!initialized && state.value === before && getJob() == null) {
                    mutableModelOverride.value = loaded.messageNodes.asReversed().firstNotNullOfOrNull { node ->
                        node.currentMessage.chatModelOverrideId
                    }
                    state.value = loaded
                }
                isRestoring = true
                initialized = true
                syncPendingApprovalLocked()
            }
            var restored = false
            try {
                restore()
                restored = true
            } finally {
                synchronized(this) {
                    if (!restored) initialized = false
                    isRestoring = false
                }
            }
        }
    }

    /** Full message snapshots never undo metadata changed by a concurrent UI/REST operation. */
    @Synchronized
    internal fun replaceConversation(
        conversation: Conversation,
        onReplace: (Conversation, Conversation) -> Unit = { _, _ -> },
    ): Conversation {
        require(conversation.id == id)
        val current = state.value
        val updated = if (initialized) conversation.copy(
            assistantId = current.assistantId,
            folderId = current.folderId,
            isPinned = current.isPinned,
            title = current.title,
            customSystemPrompt = current.customSystemPrompt,
            workspaceCwd = current.workspaceCwd,
            workspaceCwdScoped = current.workspaceCwdScoped,
            workspaceSelection = current.workspaceSelection,
            modeInjectionIds = current.modeInjectionIds,
            lorebookIds = current.lorebookIds,
            diceIds = current.diceIds,
            cliSession = current.cliSession,
            compression = current.compression,
            collaborationOverride = current.collaborationOverride,
            subagents = current.subagents,
            revision = current.revision,
            generation = current.generation,
            replyEpoch = current.replyEpoch,
        ).inheritReplyPathFrom(conversation) else conversation
        onReplace(updated, current)
        state.value = updated
        initialized = true
        syncPendingApprovalLocked()
        return updated
    }

    /** False until the DB load (or a first in-memory write) has populated [state] and pending sends are restored. */
    internal val isInitialized: Boolean get() = initialized && !isRestoring

    @Synchronized
    internal fun updateState(update: (Conversation) -> Conversation): Conversation {
        val updated = update(state.value)
        require(updated.id == id)
        state.value = updated
        initialized = true
        syncPendingApprovalLocked()
        return updated
    }

    /** Full saves and partial metadata writes share this lock; no stale save can land last. */
    internal suspend fun <T> withPersistence(block: suspend () -> T): T =
        persistenceMutex.withLock { block() }

    // Lock initialization before persistence. Do not re-enter either lock or perform network work inside.
    internal suspend fun <T> withMetadataPersistence(block: suspend () -> T): T =
        initializationMutex.withLock { persistenceMutex.withLock { block() } }

    internal suspend fun updateMetadata(
        update: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
    ) = withPersistence {
        withContext(NonCancellable) {
            persist(updateState(update))
        }
    }

    /** Publish permissions only after the CAS succeeds. Streaming messages may advance during the write. */
    internal suspend fun updateCollaboration(
        expected: Conversation,
        config: CollaborationConfig?,
        persist: suspend (Conversation, CollaborationConfig?) -> Long,
        policy: me.rerere.rikkihub.data.model.SubagentPolicy = expected.subagents,
    ) = withPersistence {
        val current = state.value
        if (current.generation != expected.generation || current.assistantId != expected.assistantId ||
            current.collaborationOverride != expected.collaborationOverride || current.subagents != expected.subagents ||
            current.workspaceCwd != expected.workspaceCwd || current.workspaceCwdScoped != expected.workspaceCwdScoped ||
            current.workspaceSelection != expected.workspaceSelection
        ) throw MutationConflictException("Conversation changed while updating collaboration")
        withContext(NonCancellable) {
            val revision = persist(current.copy(subagents = policy), config)
            updateState { latest ->
                latest.copy(collaborationOverride = config, subagents = policy, revision = revision)
            }
        }
    }

    /** Await final persistence even after cancellation, before the generation slot is released. */
    internal suspend fun finishGeneration(
        failedAttempt: Boolean = false,
        reconcile: ((Conversation) -> Conversation)? = null,
        save: suspend (Conversation) -> Unit,
    ): Conversation =
        withContext(NonCancellable) {
            withPersistence {
                val finished = updateState { raw ->
                    val current = reconcile?.invoke(raw) ?: raw
                    val transientId = replyMessageId.value
                    val preferredSelectId = replyPlan?.takeIf { transientId != null && transientId in it.attempts }
                        ?.let { plan ->
                            val remaining = plan.attempts - transientId!!
                            if (remaining.isNotEmpty() && remaining.first() == plan.point.to) remaining.last()
                            else plan.point.from
                        }
                    val cleaned = current.projectForPersistence(
                        transientReplyId = transientId,
                        preferredSelectId = preferredSelectId,
                        dropEmptyTransientEvenIfFinished = failedAttempt,
                    )
                    if (transientId != null && cleaned.getMessageNodeByMessageId(transientId) == null) {
                        replyMessageId.value = null
                    }
                    var anyNodeChanged = cleaned !== current
                    val updatedNodes = cleaned.messageNodes.map { node ->
                        var nodeChanged = false
                        val updatedMessages = node.messages.map { message ->
                            val closed = message.finishReasoning()
                            if (closed !== message) nodeChanged = true
                            closed
                        }
                        if (nodeChanged) {
                            anyNodeChanged = true
                            node.copy(messages = updatedMessages)
                        } else {
                            node
                        }
                    }
                    cleaned.copy(
                        messageNodes = if (anyNodeChanged) updatedNodes else cleaned.messageNodes,
                        updateAt = Instant.now(),
                    )
                }
                coroutineScope {
                    save(finished)
                }
                finished
            }
        }

    // 从队列取出到写入会话历史之间，附件仍需作为有效引用保留。
    @Volatile
    var submittingMessage: QueuedMessage? = null
        internal set

    private val mutableModelOverride = MutableStateFlow<Uuid?>(null)
    internal val modelOverride = mutableModelOverride.asStateFlow()
    internal val modelOverrideId: Uuid? get() = modelOverride.value

    @Volatile internal var overrideEffort: String? = null
        private set
    @Volatile internal var pureTextModel: Uuid? = null

    internal data class MessageRun(
        val runId: Uuid,
        val modelOverrideId: Uuid?,
        val literalInput: Boolean,
        val postAction: AssistivePostAction,
        val cliEffort: String? = null,
        val cliRevision: String? = null,
        val recovery: ChatRequestRecovery? = null,
    )

    @Volatile
    internal var codexTurn: me.rerere.rikkihub.data.codex.CodexTurn? = null
    internal var codexPreview: ChatService.PreviewTicket? = null
    @Volatile
    internal var pendingCodexRegenerate: PendingCodexRegenerate? = null

    @Volatile
    internal var activeMessageRun: MessageRun? = null
        private set

    internal fun generationModelOverrideId(): Uuid? {
        val run = activeMessageRun ?: return modelOverrideId
        return run.modelOverrideId
    }

    @Synchronized
    internal fun bindModel(modelId: Uuid?, effort: String? = null) {
        overrideEffort = effort
        mutableModelOverride.value = modelId
    }

    @Synchronized
    internal fun beginMessageRun(message: QueuedMessage) {
        pendingCodexRegenerate = null
        activeMessageRun = MessageRun(message.runId, message.modelOverrideId, message.literalInput, message.postAction,
            message.cliEffort, message.cliRevision, message.recovery)
    }

    @Synchronized
    internal fun discardMessageRun(runId: Uuid? = activeMessageRun?.runId) {
        if (activeMessageRun?.runId == runId) activeMessageRun = null
    }

    @Synchronized
    internal fun finishMessageRun(
        runId: Uuid,
        conversation: Conversation,
        reply: UIMessage?,
    ): Pair<AssistivePostAction, String>? {
        val run = activeMessageRun?.takeIf { it.runId == runId } ?: return null
        if (conversation.hasPendingApproval) return null
        activeMessageRun = null
        if (run.postAction == AssistivePostAction.NONE || reply?.role != MessageRole.ASSISTANT ||
            reply.stopReason != null || reply.getTools().any { !it.isExecuted }
        ) return null
        val text = reply.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        return if (text.isBlank()) null else run.postAction to text
    }

    // 原子引用计数
    private val refCount = AtomicInteger(0)

    // 处理状态（如 OCR 识别中）
    val qubaguProgress = MutableStateFlow<me.rerere.rikkihub.data.ai.qubagu.QubaguProgress?>(null)
    internal var activeRefine: me.rerere.rikkihub.data.ai.qubagu.QubaguRun? = null
    val processingStatus = MutableStateFlow<String?>(null)

    // 最近一轮正在写的助手消息，这一轮还没有输出时为空。重新生成较早的消息时它不在会话末尾，
    // 生成期间那个节点还可能被切到别的分支，只能按 id 找；生成结束后保留到下一轮开始
    val replyMessageId = MutableStateFlow<Uuid?>(null)

    private class CliDrainRegistration(
        val owner: Job,
        val token: Any,
        val beforeStop: () -> Unit,
    )

    private class ManagedAgyRun(
        val token: Any,
        val job: Job,
        var provisionalReplyId: Uuid? = null,
        var deferStoppedWrite: Boolean = true,
    )

    private var publishedBy: Job? = null
    private var stoppedJob: Job? = null
    private var completedJob: Job? = null
    private var stoppedReply: UIMessage? = null
    private var cliDrain: CliDrainRegistration? = null
    private var managedAgyRun: ManagedAgyRun? = null

    @Synchronized
    internal fun beginManagedAgyRun(job: Job): Any {
        val token = Any()
        managedAgyRun = ManagedAgyRun(token = token, job = job)
        return token
    }

    @Synchronized
    internal fun isManagedAgyOwner(token: Any): Boolean =
        !cleanedUp && managedAgyRun?.token === token

    @Synchronized
    internal fun setManagedAgyProvisional(token: Any, replyId: Uuid?) {
        val active = managedAgyRun ?: return
        if (active.token === token) {
            active.provisionalReplyId = replyId
        }
    }

    @Synchronized
    internal fun shouldDeferPersistStopped(job: Job): Boolean {
        val active = managedAgyRun ?: return false
        return active.job === job && active.deferStoppedWrite
    }

    @Synchronized
    internal fun managedAgyProjectionIds(): Pair<Uuid?, Uuid?> {
        val active = managedAgyRun ?: return null to null
        val provisional = active.provisionalReplyId
        val deferredStopped = if (active.deferStoppedWrite && stoppedJob === active.job) {
            stoppedReply?.id
        } else {
            null
        }
        return provisional to deferredStopped
    }

    @Synchronized
    internal fun releaseManagedAgyFinalStop(token: Any) {
        val active = managedAgyRun ?: return
        if (active.token === token) {
            active.provisionalReplyId = null
            active.deferStoppedWrite = false
        }
    }

    @Synchronized
    internal fun endManagedAgyRun(token: Any) {
        if (managedAgyRun?.token === token) {
            managedAgyRun = null
        }
    }

    /**
     * Registers a synchronous pre-stop drain hook for the active CLI prompt segment.
     * Rejected if [owner] is no longer the active unstopped job on this session.
     */
    @Synchronized
    internal fun installCliDrain(owner: Job, token: Any, beforeStop: () -> Unit): Boolean {
        if (cleanedUp || getJob() !== owner || !owner.isActive || stoppedJob === owner || completedJob === owner) {
            return false
        }
        cliDrain = CliDrainRegistration(owner, token, beforeStop)
        return true
    }

    @Synchronized
    internal fun removeCliDrain(token: Any) {
        if (cliDrain?.token === token) {
            cliDrain = null
        }
    }

    @Synchronized
    internal fun publishTurnOutcome(outcome: TurnOutcome.Published) {
        val current = mutableTurnOutcomes.value
        val existing = current[outcome.operationId]
        if (existing is TurnOutcome.Ended) return
        if (existing is TurnOutcome.Published) {
            if (existing.kind == TurnOutcomeKind.SEND) return
            if (existing == outcome) return
        }
        val next = LinkedHashMap<Uuid, TurnOutcome>(current.size + 1)
        for ((k, v) in current) {
            if (k != outcome.operationId) next[k] = v
        }
        next[outcome.operationId] = outcome
        while (next.size > MAX_TURN_OUTCOMES) {
            next.remove(next.keys.first())
        }
        mutableTurnOutcomes.value = next
    }

    @Synchronized
    internal fun endTurnOutcome(
        kind: TurnOutcomeKind,
        operationId: Uuid,
        assistantId: Uuid = state.value.assistantId,
        generation: Long = state.value.generation,
    ) {
        val current = mutableTurnOutcomes.value
        if (operationId in current) return
        val next = LinkedHashMap<Uuid, TurnOutcome>(current.size + 1)
        next.putAll(current)
        next[operationId] = TurnOutcome.Ended(kind, operationId, assistantId, generation)
        while (next.size > MAX_TURN_OUTCOMES) {
            next.remove(next.keys.first())
        }
        mutableTurnOutcomes.value = next
    }

    @Synchronized
    internal fun bindRegenerateTurn(turn: BoundRegenerateTurn) {
        activeRegenerateTurn = turn
    }

    @Synchronized
    internal fun updateBoundRegenerateUserMessage(job: Job?, userNodeId: Uuid, newUserMessageId: Uuid) {
        val bound = activeRegenerateTurn ?: return
        if (bound.job === job && bound.userNodeId == userNodeId && bound.allowUserReplacement) {
            bound.expectedUserMessageId = newUserMessageId
        }
    }

    @Synchronized
    internal fun clearBoundRegenerateTurn(job: Job?, markEndedIfUnpublished: Boolean) {
        val bound = activeRegenerateTurn ?: return
        if (bound.job !== job) return
        activeRegenerateTurn = null
        if (markEndedIfUnpublished) {
            endTurnOutcome(TurnOutcomeKind.REGENERATE, bound.operationId, bound.assistantId, bound.generation)
        }
    }

    @Synchronized
    internal fun publishRegenerateIfFinal(job: Job?) {
        val replyId = replyMessageId.value ?: return
        val reply = state.value.getMessageNodeByMessageId(replyId)?.currentMessage?.takeIf { it.id == replyId } ?: return
        maybePublishRegenerateTurnLocked(job, reply)
    }

    private fun maybePublishRegenerateTurnLocked(job: Job?, message: UIMessage) {
        if (!message.hasDisplayableReplyContent()) return
        val conv = state.value
        val bound = activeRegenerateTurn
        if (bound != null && bound.job === job) {
            if (conv.assistantId != bound.assistantId || conv.generation != bound.generation) return
            if (message.id in bound.originalAnswerMessageIds) return
            val existing = mutableTurnOutcomes.value[bound.operationId] as? TurnOutcome.Published
            if (existing != null && existing.answerMessageId == message.id &&
                existing.userMessageId == bound.expectedUserMessageId
            ) return
            val nodes = conv.messageNodes
            val userIdx = nodes.indexOfFirst { it.id == bound.userNodeId }
            if (userIdx < 0) return
            val userNode = nodes[userIdx]
            val userMsgId = userNode.currentMessage.id
            if (userMsgId != bound.expectedUserMessageId) return
            val answerIdx = nodes.indexOfFirst { it.currentMessage.id == message.id }
            if (answerIdx <= userIdx) return
            val answerNode = nodes[answerIdx]
            val plan = replyPlan
            val isCli = conv.cliSession != null
            if (plan != null && plan.operation == bound.operationId) {
                if (!isCli && message.id !in plan.attempts) return
                if (!isCli && answerNode.id != plan.point.anchor) return
            } else {
                if (!isCli && bound.originalAnswerNodeId != null && answerNode.id != bound.originalAnswerNodeId) return
                val nextUserNodeId = bound.nextUserNodeId
                if (nextUserNodeId != null) {
                    val nextUserIdx = nodes.indexOfFirst { it.id == nextUserNodeId }
                    if (nextUserIdx >= 0 && answerIdx >= nextUserIdx) return
                }
            }
            publishTurnOutcome(
                TurnOutcome.Published(
                    kind = TurnOutcomeKind.REGENERATE,
                    operationId = bound.operationId,
                    assistantId = bound.assistantId,
                    generation = bound.generation,
                    userNodeId = userNode.id,
                    userMessageId = userMsgId,
                    answerMessageId = message.id,
                    answerAnchorNodeId = bound.originalAnswerNodeId ?: answerNode.id,
                ),
            )
            return
        }
        // Successor job (e.g. after tool approval) on an already-published ReplyPlan may switch attempt ID.
        val plan = replyPlan ?: return
        val planOp = plan.operation ?: return
        val existing = mutableTurnOutcomes.value[planOp] as? TurnOutcome.Published ?: return
        if (existing.kind != TurnOutcomeKind.REGENERATE || existing.answerMessageId == message.id) return
        if (conv.assistantId != existing.assistantId || conv.generation != existing.generation) return
        if (message.id !in plan.attempts) return
        val answerNode = conv.messageNodes.firstOrNull { it.currentMessage.id == message.id } ?: return
        if (conv.cliSession == null && answerNode.id != plan.point.anchor) return
        publishTurnOutcome(existing.copy(answerMessageId = message.id))
    }

    @Synchronized
    internal fun noteReply(job: Job?, message: UIMessage, publishTurnOutcome: Boolean = true) {
        val plan = replyPlan
        if (plan != null && plan.current.cliSession == null && message.id !in plan.attempts &&
            message.role == MessageRole.ASSISTANT && message.parts.isNotEmpty() &&
            state.value.getMessageNodeByMessageId(message.id)?.id == plan.point.anchor &&
            plan.current.getMessageNodeByMessageId(message.id) == null
        ) {
            replyPlan = plan.copy(attempts = plan.attempts + message.id)
        }
        publishedBy = job
        replyMessageId.value = message.id
        if (publishTurnOutcome) {
            maybePublishRegenerateTurnLocked(job, message)
        }
    }

    @Synchronized
    internal fun rollbackProvisionalReply(
        job: Job?,
        withdrawnId: Uuid,
        restoreReplyId: Uuid?,
        withdrawFromPlan: Boolean,
    ) {
        if (replyMessageId.value == withdrawnId) {
            replyMessageId.value = restoreReplyId
            if (restoreReplyId == null && publishedBy === job) {
                publishedBy = null
            }
        }
        if (stopped(job) && stoppedReply?.id == withdrawnId) {
            stoppedReply = restoreReplyId?.let { id ->
                state.value.messageNodes.firstNotNullOfOrNull { node ->
                    node.messages.firstOrNull { it.id == id }
                }?.takeIf { it.stopped != null }
            }
        }
        if (withdrawFromPlan) {
            val plan = replyPlan
            if (plan != null && plan.current.cliSession == null &&
                plan.attempts.size > 1 && plan.attempts.last() == withdrawnId
            ) {
                replyPlan = plan.copy(attempts = plan.attempts.dropLast(1))
            }
        }
    }

    @Synchronized
    internal fun clearReplyForCheckpoint(job: Job?) {
        replyMessageId.value = null
        if (publishedBy === job) publishedBy = null
        if (stoppedJob === job) {
            stoppedReply = null
        }
    }

    @Synchronized
    internal fun markStopped(expectedReply: Uuid?): Boolean {
        val owner = getJob()?.takeIf { it.isActive && it !== completedJob } ?: return false
        val visible = replyMessageId.value.takeIf { publishedBy === owner }
        if (expectedReply != null && visible != expectedReply) return false
        if (stoppedJob === owner) return true
        val drain = cliDrain?.takeIf { it.owner === owner }
        if (drain != null) {
            cliDrain = null
            drain.beforeStop()
        }
        val effectiveVisible = replyMessageId.value.takeIf { publishedBy === owner }
        stoppedJob = owner
        val currentNodes = state.value.messageNodes
        val lastCheckpointIndex = currentNodes.indexOfLast { it.currentMessage.activeCheckpoint }
        val raw = effectiveVisible?.let { id ->
            val nodeIndex = currentNodes.indexOfLast { node -> node.currentMessage.id == id }
            if (nodeIndex < 0 || nodeIndex < lastCheckpointIndex) null
            else currentNodes[nodeIndex].currentMessage
                .takeIf { it.id == id && it.role == MessageRole.ASSISTANT }
        }
        if (raw == null) {
            stoppedReply = null
            return true
        }
        val cleaned = raw.withoutTemporaryImagePreviews(trackPartIndexes = true)
        if (cleaned.isEmptyAssistantDraft() && (cleaned !== raw || cleaned.finishedAt == null)) {
            // 本轮仅有临时生图占位/预览或因单图保存失败已清空全部可见内容时，绝不冻结为空白 INCOMPLETE 幽灵气泡。
            stoppedReply = null
            if (replyMessageId.value == raw.id) replyMessageId.value = null
            val plan = replyPlan
            val preferredSelectId = if (plan != null && raw.id in plan.attempts) {
                val remaining = plan.attempts - raw.id
                if (remaining.isNotEmpty() && remaining.first() == plan.point.to) {
                    replyPlan = plan.copy(attempts = remaining)
                    remaining.last()
                } else {
                    // 无新尝试可保留时维持 ReplyPlan.attempts 非空约束，交由后续失败恢复逻辑收口，
                    // 同时在内存状态中立即恢复原分支选择。
                    plan.point.from
                }
            } else null
            updateState { current -> current.withoutMessageId(raw.id, preferredSelectId = preferredSelectId) }
            return true
        }
        val frozen = cleaned.freezeAgyStop()
        stoppedReply = frozen
        val visibleFrozen = if (frozen.partSourceIndexes != null) frozen.copy(partSourceIndexes = null) else frozen
        updateState { current ->
            current.copy(messageNodes = current.messageNodes.map { node ->
                if (node.currentMessage.id != visibleFrozen.id) node else node.copy(
                    messages = node.messages.toMutableList().apply { set(node.selectIndex, visibleFrozen) },
                )
            })
        }
        return true
    }

    @Synchronized
    internal fun stopped(job: Job?): Boolean = job != null && stoppedJob === job

    @Synchronized
    internal fun finishReply(job: Job?): UIMessage? {
        completedJob = job
        return stoppedReply.takeIf { stopped(job) }
    }

    @Synchronized
    internal fun frozenReply(job: Job?): UIMessage? = stoppedReply.takeIf { stopped(job) }

    @Synchronized
    internal fun updateStoppedReply(job: Job?, message: UIMessage) {
        if (stopped(job) && stoppedReply?.id == message.id) stoppedReply = message
    }

    @Synchronized
    internal fun adoptStoppedReply(job: Job?, message: UIMessage) {
        if (stopped(job)) {
            stoppedReply = message
            publishedBy = job
            replyMessageId.value = message.id
        }
    }

    // 最近一次生成任务开始的时间，用来认出这一轮报的错。在任务启动前同步记下，任务里报的错不会早于它
    val generationStartedAt = MutableStateFlow<Long?>(null)
    val assistiveReplyStartedAt = MutableStateFlow<Long?>(null)

    // 生成任务（内聚在 session 中）
    private val _generationJob = MutableStateFlow<Job?>(null)
    private val activeJobs = mutableSetOf<Job>()
    private var titleJob: Job? = null
    val generationJob: StateFlow<Job?> = _generationJob.asStateFlow()
    val isGenerating: Boolean get() = _generationJob.value?.isActive == true

    // A wake-up can start after a completed assistant message, before its own first chunk.
    internal fun collaborationBranch(conversation: Conversation): Conversation {
        if (!isGenerating) return conversation
        val reply = replyMessageId.value ?: return conversation
        val last = conversation.messageNodes.lastOrNull()?.currentMessage
        return if (last?.id == reply && last.role == MessageRole.ASSISTANT) {
            conversation.copy(messageNodes = conversation.messageNodes.dropLast(1))
        } else conversation
    }

    /**
     * 会话树（全分支节点）上是否还有待审批工具调用：!isExecuted 且
     * approvalState is Pending。审批等待期间通常没有 job 在跑，但决策
     * 一旦落地会继续本 turn——设备连接结构变更把这一刻视为 busy。
     */
    fun hasPendingToolApprovals(): Boolean = state.value.messageNodes.any { node ->
        node.messages.any { message ->
            message.parts.any { it is UIMessagePart.Tool && it.isPending }
        }
    }
    val isInUse: Boolean
        get() = refCount.get() > 0 || _generationJob.value != null || commandAction != null || savingReply != null ||
                messageQueue.state.value.messages.isNotEmpty() || queueWrite?.isActive == true ||
                pendingSendWrite != null || pendingSendReconcileJob != null ||
                cacheWarmer?.isActive == true || isCompressing ||
                hasPendingToolApprovals()

    /** Background compression; the last terminal state stays until the next start. */
    val compressState = MutableStateFlow<CompressState?>(null)

    /** Guarded by this session's monitor, like the generation job slot. */
    @Volatile
    internal var compressJob: Job? = null

    // A Web retry can arrive after another operation has replaced the visible progress.
    private val cliResults = linkedMapOf<String, CompressState>()

    internal fun cliReceipt(id: String): CompressState? =
        compressState.value?.takeIf { it.cliOperationId == id } ?: cliResults[id]

    internal fun rememberCliResult(state: CompressState) {
        val id = state.cliOperationId ?: return
        cliResults[id] = state
        if (cliResults.size > 32) cliResults.remove(cliResults.keys.first())
    }

    val isCompressing: Boolean get() = compressJob != null

    // Guarded by the session monitor.
    internal var lastOverflowFailure: OverflowFailureContext? = null
    internal var autoOverflowAnchorId: Uuid? = null
    internal var autoOverflowHistoryUsed = false
    internal var autoOverflowInTurnUsed = false
    // Guarded by the session monitor. Internal recovery facts attached to ChatError.id.
    internal val errorRecoveryMetadata = mutableMapOf<Uuid, ErrorRecoveryEvidence>()
    internal var pendingRestoredHistoricalError: PendingRestoredHistoricalError? = null
    internal var pendingApprovalRange: PendingApprovalRange? = null
    @Volatile internal var pendingSendWrite: PendingSendWrite? = null
    @Volatile internal var pendingSendReconcileJob: Job? = null
    internal val activeTranslations: MutableMap<Uuid, ActiveTranslation> = mutableMapOf()
    internal val translatingMessageIds: Set<Uuid> get() = activeTranslations.keys
    // Guarded by persistenceMutex.
    internal var generationSave: Pair<Job, suspend (Conversation, Uuid?) -> Conversation?>? = null

    internal fun resetOverflowRetry() {
        lastOverflowFailure = null
        autoOverflowAnchorId = null
        autoOverflowHistoryUsed = false
        autoOverflowInTurnUsed = false
    }

    internal fun automaticOverflowRetryPlan(failure: OverflowFailureContext, chatBudget: Int?): OverflowRetryPlan.Ready? {
        if (autoOverflowInTurnUsed) return null
        return planOverflowRetry(state.value, failure, chatBudget, forceInTurn = autoOverflowHistoryUsed)
            as? OverflowRetryPlan.Ready
    }

    internal fun recordAutomaticOverflowRetry(plan: OverflowRetryPlan.Ready) {
        // Branch changes can replace the selected user message without dispatching a new turn.
        if (autoOverflowAnchorId == null) autoOverflowAnchorId = plan.anchorUserMessageId
        when (plan.stage) {
            OverflowRetryStage.HISTORY_BEFORE_TURN -> autoOverflowHistoryUsed = true
            OverflowRetryStage.IN_TURN_CONTINUATION -> autoOverflowInTurnUsed = true
        }
    }

    internal data class MidTurnCompressionTurnKey(
        val generation: Long,
        val replyPathKey: String,
        val anchorUserMessageId: Uuid,
    )

    internal class MidTurnCompressionTracker {
        var turnKey: MidTurnCompressionTurnKey? = null
        var attemptsInTurn: Int = 0
        var suppressedForTurn: Boolean = false
        val attemptedReplyIds: MutableSet<Uuid> = mutableSetOf()
    }

    // Guarded by the session monitor.
    internal val midTurnCompression = MidTurnCompressionTracker()

    /** 「先看再采用」时等用户决定：采用（可能改过的摘要）或丢弃（null）。只在压缩任务内读写。 */
    @Volatile
    internal var compressReview: kotlinx.coroutines.CompletableDeferred<String?>? = null

    /** 「仅提醒」档位下用量越过触发比例时的提示；用户关掉、开始压缩或用量回落后清空。 */
    val compressSuggestion = MutableStateFlow<CompressSuggestion?>(null)

    /** 最近一次自动压缩 / 提醒针对的历史（节点数 + 最后一个检查点），同一份历史不重复触发。 */
    internal var autoCompressHistoryKey: String? = null

    // 空闲检查任务
    private var idleCheckJob: Job? = null

    /** 本会话的缓存保活器；任务活动期间会话不被空闲回收（任务不持久化，回收即丢失）。 */
    val cacheWarmer: CacheWarmer? = cacheWarmerFactory?.invoke {
        // 会话已销毁（close）后不再排空闲检查，避免误回收同 id 的新会话
        if (cacheWarmer?.isClosed != true && refCount.get() <= 0 && _generationJob.value == null) {
            scheduleIdleCheck()
        }
    }

    fun acquire(): Int = refCount.incrementAndGet().also {
        cancelIdleCheck()
        Log.d(TAG, "acquire $id (refs=$it)")
    }

    fun release(): Int = refCount.decrementAndGet().also {
        Log.d(TAG, "release $id (refs=$it)")
        if (it <= 0) scheduleIdleCheck()
    }

    @Synchronized
    internal fun tryResumeWork(job: Job, isolatedHistory: Boolean = false): Boolean {
        if (getJob() != null || commandAction != null || savingReply != null || isCompressing || pendingCliChoices > 0 ||
            !isolatedHistory && state.value.hasPendingApproval) return false
        replyMessageId.value = null
        setJob(job)
        return true
    }

    @Synchronized
    fun setJob(job: Job?, cancelPrevious: Boolean = true) {
        val previous = _generationJob.value
        if (job != null) generationStartedAt.value = System.currentTimeMillis()
        _generationJob.value = job
        if (cancelPrevious) previous?.cancel()
        if (job != null) activeJobs.add(job)
        job?.invokeOnCompletion { cause ->
            synchronized(this) {
                activeJobs.remove(job)
                if (stoppedJob === job) {
                    stoppedJob = null
                    stoppedReply = null
                }
                if (publishedBy === job) publishedBy = null
                if (completedJob === job) completedJob = null
                if (cliDrain?.owner === job) cliDrain = null
                if (managedAgyRun?.job === job) managedAgyRun = null
                if (tavernContinuation === job) tavernContinuation = null
                clearBoundRegenerateTurn(job, markEndedIfUnpublished = true)
                // Also propagate cancellation when a queued coroutine never entered its body.
                if (!cancelPrevious && cause is CancellationException) previous?.cancel()
                // A replaced job must not clear or advance its successor.
                if (_generationJob.compareAndSet(job, null)) {
                    onGenerationFinished(id, cause)
                    if (refCount.get() <= 0) scheduleIdleCheck()
                }
            }
        }
        job?.start()
    }

    fun getJob(): Job? = _generationJob.value

    /**
     * 批量取消（用户停止/会话清理用 [cause] = null；政策取消——如会话助手重绑
     * 工作区——由调用方传 `WorkspacePolicyCancellationException`，使链上每个 job 的
     * 完成原因可区分于用户停止：onGenerationFinished 不 pause 队列、在途工具由
     * 守卫写 outcome_unknown）。waiters 先取消，保证前任完成不会启动下一个任务。
     */
    @Synchronized
    fun cancelJobs(cause: CancellationException? = null): List<Job> =
        (activeJobs.toList() + listOfNotNull(commandAction)).also { jobs ->
            // Cancel waiters first so a predecessor finishing cannot start the next approval.
            jobs.asReversed().forEach { it.cancel(cause) }
        }

    @Synchronized
    fun registerTitleJob(job: Job, replaceExisting: Boolean): Boolean {
        if (cleanedUp) {
            job.cancel()
            return false
        }
        val existing = titleJob
        if (!replaceExisting && existing?.isActive == true) {
            job.cancel()
            return false
        }
        if (replaceExisting) {
            existing?.cancel()
        }
        titleJob = job
        job.invokeOnCompletion {
            synchronized(this) {
                if (titleJob === job) titleJob = null
            }
        }
        return true
    }

    @Synchronized
    fun cancelTitleJob() {
        titleJob?.cancel()
        titleJob = null
    }

    internal fun scheduleIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            if (refCount.get() <= 0 && !isGenerating && cacheWarmer?.isActive != true) {
                onIdle(id)
            }
        }
    }

    private fun cancelIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = null
    }

    @Synchronized
    fun cleanup() {
        messageQueue.cancelWait()
        commandAction?.cancel()
        cleanedUp = true
        contextDisplayJob?.cancel()
        pendingCodexRegenerate = null
        activeRegenerateTurn?.let { bound ->
            activeRegenerateTurn = null
            endTurnOutcome(TurnOutcomeKind.REGENERATE, bound.operationId, bound.assistantId, bound.generation)
        }
        errorRecoveryMetadata.clear()
        pendingRestoredHistoricalError = null
        pendingApprovalRange = null
        pendingSendReconcileJob?.cancel()
        pendingSendReconcileJob = null
        pendingSendWrite = null
        activeTranslations.values.forEach { it.job.cancel() }
        activeTranslations.clear()
        cliDrain = null
        managedAgyRun = null
        tavernChat?.close()
        tavernChat = null
        if (lastPendingApproval) {
            lastPendingApproval = false
            onPendingApprovalChanged(this, false)
        }
        _generationJob.value = null
        cancelJobs()
        cancelTitleJob()
        idleCheckJob?.cancel()
        idleCheckJob = null
        cacheWarmer?.close()
    }
}

internal data class ActiveTranslation(
    val job: Job,
    val nodeId: Uuid?,
    val sourceText: String,
    var baselineTranslation: String?,
    var confirmedTranslation: String? = baselineTranslation,
    var lastPreview: String?,
)

internal data class PendingSendWrite(
    val queued: QueuedMessage,
    val isNewConversation: Boolean,
    val writeBase: Conversation?,
    val liveBeforeClean: Conversation?,
    val expectedCandidate: Conversation,
    val preparedUserNode: MessageNode,
    val deliveredNoticeNode: MessageNode?,
    val deliveredNoticeMessage: UIMessage?,
    val noticeDelivery: Pair<BackgroundShellManager, PendingBackgroundNoticeBatch>?,
    val admittedTarget: ChatSendStore.Target?,
    val candidateAttachedTarget: ChatSendStore.Target?,
    val capturedSaving: Deferred<ChatSendStore.Target?>?,
    val letters: StewardLetters?,
    val targetIdentity: Pair<Uuid, Long>,
    val preparedAttachmentUrls: Set<String>,
    val expectedWorkspaceSelection: ChatWorkspaceSelection? = null,
    val expectedWorkspaceIds: List<Uuid>? = null,
    val expectedWorkspaceBindingId: String? = null,
    val expectedWorkspaceCwd: String? = null,
    val expectedWorkspaceCwdScoped: Boolean? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

internal data class PendingCodexRegenerate(
    val message: UIMessage,
    val regenerateAssistantMsg: Boolean,
    val modelUuid: String?,
    val expectedGeneration: Long,
    val expectedAssistantId: Uuid,
    val expectedReplyEpoch: Long,
    val expectedPathStamp: String,
    val recovery: ChatRequestRecovery? = null,
    val siwcPermit: SiwcPermit? = null,
) {
    internal fun isValidFor(
        conversation: Conversation,
        currentModelUuid: String?,
    ): Boolean {
        if (conversation.cliSession != null) return false
        if (conversation.generation != expectedGeneration) return false
        if (conversation.assistantId != expectedAssistantId) return false
        if (conversation.replyEpoch != expectedReplyEpoch) return false
        if (conversation.replyPathStamp != expectedPathStamp) return false
        if (modelUuid.isNullOrBlank() || currentModelUuid != modelUuid) return false
        return conversation.messageNodes.any { it.currentMessage.id == message.id }
    }
}

internal data class PendingApprovalSlot(
    val partIndex: Int,
    val toolCallId: String,
    val toolName: String,
    val input: String,
)

internal data class PendingApprovalRange(
    val target: HistoricalCandidateTarget,
    val slots: List<PendingApprovalSlot>,
)

internal data class HistoricalCandidateTarget(
    val originalRangeEndNodeId: Uuid,
    val originalRangeEndMessageId: Uuid,
    val targetNodeId: Uuid,
    val targetMessageId: Uuid,
    val targetSelectIndex: Int,
    val targetParts: List<UIMessagePart>,
    val nextBoundaryNodeId: Uuid? = null,
    val nextBoundarySelectedMessageId: Uuid? = null,
    val originalSelectedMessageId: Uuid? = null,
    val replyPlanOperation: Uuid? = null,
    val parkedNonSelected: Boolean = false,
    val effectiveSuffixEndNodeId: Uuid? = null,
    val effectiveSuffixEndMessageId: Uuid? = null,
    val protectedInput: List<MessageNode> = emptyList(),
    val excludedReplyNode: MessageNode? = null,
)

internal data class PendingRestoredHistoricalError(
    val errorId: Uuid,
    val planOperation: Uuid,
    val target: HistoricalCandidateTarget,
    val ownerJob: Job? = null,
)

internal data class ErrorRecoveryEvidence(
    val historicalCandidate: HistoricalCandidateTarget? = null,
    val effectiveBoundaryNodeId: Uuid? = null,
    val effectiveBoundaryMessageId: Uuid? = null,
    val effectiveBoundaryParts: List<UIMessagePart>? = null,
    val knownStaleMismatch: Boolean = false,
)

internal data class OverflowFailureContext(
    val anchorUserMessageId: Uuid,
    val requestEndNodeId: Uuid,
    val requestEndMessageId: Uuid,
    val isHistoricalRegenerate: Boolean,
    val midTurnAfterToolExecution: Boolean,
    val frozenTurn: PreparedTurn?,
    val historicalTail: Pair<Uuid, Uuid>? = null,
    val canReuseFrozenTurn: ((Conversation, Settings) -> Boolean)? = null,
    val inputEndNodeId: Uuid? = null,
    val inputEndMessageId: Uuid? = null,
    val failedReplyId: Uuid? = null,
    val tailSelectedNodeId: Uuid? = null,
    val tailSelectedMessageId: Uuid? = null,
    val branchPathStamp: String? = null,
    val continuedDraftId: Uuid? = null,
    val historicalCandidate: HistoricalCandidateTarget? = null,
    val inputEndParts: List<UIMessagePart>? = null,
    val tailParts: List<UIMessagePart>? = null,
    val effectiveBoundaryNodeId: Uuid? = null,
    val effectiveBoundaryMessageId: Uuid? = null,
    val effectiveBoundaryParts: List<UIMessagePart>? = null,
) {
    fun matches(nodes: List<MessageNode>): Boolean {
        val tail = nodes.lastOrNull() ?: return false
        val actualTail = tail.id to tail.currentMessage.id
        if (!isHistoricalRegenerate || historicalTail == null) {
            if (actualTail != (requestEndNodeId to requestEndMessageId)) return false
        } else {
            if (actualTail != historicalTail) return false
            if (nodes.none { it.id == requestEndNodeId && it.currentMessage.id == requestEndMessageId }) return false
        }
        if (inputEndNodeId != null && inputEndMessageId != null) {
            val inputNode = nodes.lastOrNull { it.id == inputEndNodeId && it.currentMessage.id == inputEndMessageId }
                ?: return false
            if (inputEndParts != null && inputNode.currentMessage.parts != inputEndParts) return false
        }
        if (tailSelectedNodeId != null && tailSelectedMessageId != null) {
            if (actualTail != (tailSelectedNodeId to tailSelectedMessageId)) return false
        }
        if (tailParts != null && tail.currentMessage.parts != tailParts) return false
        if (effectiveBoundaryNodeId != null && effectiveBoundaryMessageId != null) {
            val boundaryNode = nodes.lastOrNull {
                it.id == effectiveBoundaryNodeId && it.currentMessage.id == effectiveBoundaryMessageId
            } ?: return false
            if (effectiveBoundaryParts != null && boundaryNode.currentMessage.parts != effectiveBoundaryParts) {
                return false
            }
        }
        if (historicalCandidate != null) {
            val origEnd = nodes.lastOrNull {
                it.id == historicalCandidate.originalRangeEndNodeId &&
                    it.currentMessage.id == historicalCandidate.originalRangeEndMessageId
            } ?: return false
            val targetNode = nodes.firstOrNull { it.id == historicalCandidate.targetNodeId } ?: return false
            val targetMsg = targetNode.messages.firstOrNull { it.id == historicalCandidate.targetMessageId }
                ?: return false
            if (targetMsg.parts != historicalCandidate.targetParts) return false
            if (!historicalCandidate.parkedNonSelected) {
                if (targetNode.currentMessage.id != historicalCandidate.targetMessageId) return false
            } else if (historicalCandidate.originalSelectedMessageId != null &&
                targetNode.currentMessage.id != historicalCandidate.originalSelectedMessageId
            ) {
                return false
            }
            val origEndIdx = nodes.indexOf(origEnd)
            val targetIdx = nodes.indexOf(targetNode)
            if (targetIdx <= origEndIdx) return false
            if (historicalCandidate.protectedInput.isNotEmpty()) {
                val endNodeId = historicalCandidate.effectiveSuffixEndNodeId ?: historicalCandidate.targetNodeId
                val endMsgId = historicalCandidate.effectiveSuffixEndMessageId ?: historicalCandidate.targetMessageId
                val scopeEndIdx = nodes.indexOfLast { it.id == endNodeId && it.currentMessage.id == endMsgId }
                if (scopeEndIdx < targetIdx) return false
                var searchFrom = 0
                for (expected in historicalCandidate.protectedInput) {
                    val found = (searchFrom..scopeEndIdx).firstOrNull { idx ->
                        nodes[idx].id == expected.id &&
                            nodes[idx].currentMessage.id == expected.currentMessage.id &&
                            nodes[idx].currentMessage.parts == expected.currentMessage.parts
                    } ?: return false
                    searchFrom = found + 1
                }
            }
            if (historicalCandidate.excludedReplyNode != null) {
                val endNodeId = historicalCandidate.effectiveSuffixEndNodeId ?: historicalCandidate.targetNodeId
                val endMsgId = historicalCandidate.effectiveSuffixEndMessageId ?: historicalCandidate.targetMessageId
                val scopeEndIdx = nodes.indexOfLast { it.id == endNodeId && it.currentMessage.id == endMsgId }
                val excl = nodes.getOrNull(scopeEndIdx + 1) ?: return false
                val expectedExcl = historicalCandidate.excludedReplyNode
                if (excl.id != expectedExcl.id ||
                    excl.selectIndex != expectedExcl.selectIndex ||
                    excl.currentMessage.id != expectedExcl.currentMessage.id ||
                    excl.currentMessage.parts != expectedExcl.currentMessage.parts
                ) return false
                if (historicalCandidate.nextBoundaryNodeId != null) {
                    val nextNode = nodes.getOrNull(scopeEndIdx + 2) ?: return false
                    if (nextNode.id != historicalCandidate.nextBoundaryNodeId) return false
                    if (historicalCandidate.nextBoundarySelectedMessageId != null &&
                        nextNode.currentMessage.id != historicalCandidate.nextBoundarySelectedMessageId
                    ) return false
                } else if (scopeEndIdx + 1 < nodes.lastIndex) {
                    return false
                }
            }
        }
        if (branchPathStamp != null) {
            val actualStamp = CliPrompts.hash(nodes.joinToString(";") { "${it.id}/${it.currentMessage.id}" })
            if (actualStamp != branchPathStamp) return false
        }
        return true
    }

    fun matchesIgnoringInsertedCheckpoint(
        nodes: List<MessageNode>,
        insertedCheckpointNodeId: Uuid,
        insertedCheckpointMessageId: Uuid,
    ): Boolean {
        val idx = nodes.indexOfFirst {
            it.id == insertedCheckpointNodeId && it.currentMessage.id == insertedCheckpointMessageId
        }
        if (idx < 0) return false
        val withoutInserted = ArrayList<MessageNode>(nodes.size - 1)
        for (i in nodes.indices) {
            if (i != idx) withoutInserted.add(nodes[i])
        }
        return matches(withoutInserted)
    }
}

/** Keep the original stream failure, and leave invalid protocol snapshots to authoritative rollback. */
internal suspend fun ConversationSession.finishGenerationAfterStream(
    cause: Throwable?,
    reconcile: ((Conversation) -> Conversation)? = null,
    save: suspend (Conversation) -> Unit,
    onSaveFailure: (Exception) -> Unit,
): Conversation = try {
    finishGeneration(failedAttempt = cause != null, reconcile = reconcile) { finished ->
        if (cause !is GenerationAttemptProtocolException) save(finished)
    }
} catch (saveError: Exception) {
    if (cause == null) throw saveError
    onSaveFailure(saveError)
    state.value
}

/**
 * 消费 [GenerationAttemptProtocolException] 的权威清理: 把失败 attempt 的尾消息
 * 在内存会话态中恢复为 attempt 开始前的 `baseMessage`。
 *
 * - 任务归属校验: descriptor 的 conversationId 必须是本会话, 否则拒绝清理
 *   (串会话防护)。不按当前 session job 门控 —— 清理挂在前任任务
 *   `NonCancellable` 收尾里, 期间后继任务可能已接管 slot; 若因"后继已安装"
 *   跳过清理, 会留下 Auto/Approved 未执行的半截工具 part 被下一个生成步
 *   继续执行。安全性改由排序不变量保证: 所有后继生成都在前任完整结束
 *   (含其 NonCancellable 清理) 后才读取/改写会话态 —— sendMessage/regenerate
 *   路径取 `previousJob` 后第一步 `join()`, 审批路径走
 *   `afterPreviousGeneration`; 因此这里的恢复不可能覆盖任何后继的写入。
 * - 目标消息从未发布或已恢复 -> no-op (幂等), 返回 false, 不为清理新建消息。
 * - 只原位替换同 id 消息, 不回写整棵会话树; 先前成功步/已执行工具保留。
 *
 * 返回 true 表示内存态已变更, 调用方负责持久化 (落库失败只记日志,
 * 不得吞掉/替换原始协议错误)。
 */
internal fun ConversationSession.rollbackProtocolFailedAttempt(
    failure: GenerationAttemptProtocolException,
    targetNodeId: Uuid? = null,
): Boolean {
    if (failure.conversationId != null && failure.conversationId != id) return false
    synchronized(this) {
        val current = state.value
        val restored = current.restoreProtocolFailedAttempt(failure, targetNodeId = targetNodeId)
        if (restored === current) return false
        updateState { restored }
        return true
    }
}

/**
 * Rolls back a protocol-failed attempt and persists the result. The final save skipped this
 * failure, so persist even when nothing was rolled back: the turn's earlier steps, executed
 * tools included, otherwise exist only in memory and vanish when the session unloads.
 */
internal suspend fun ConversationSession.recoverProtocolFailedAttempt(
    failure: GenerationAttemptProtocolException,
    targetNodeId: Uuid? = null,
    persist: suspend (Conversation) -> Unit,
) {
    rollbackProtocolFailedAttempt(failure, targetNodeId = targetNodeId)
    persist(state.value)
}

/** Serialize approval saves without cancelling earlier decisions; stopping cancels the whole chain. */
internal suspend fun afterPreviousGeneration(previous: Job?, block: suspend () -> Unit) {
    try {
        previous?.join()
        block()
    } catch (e: CancellationException) {
        previous?.cancel()
        withContext(NonCancellable) { previous?.join() }
        throw e
    }
}


package me.rerere.rikkihub.service

import me.rerere.rikkihub.data.siwc.SiwcPermit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkihub.data.ai.tavern.ProcessedInput
import me.rerere.rikkihub.data.assistive.AssistivePostAction
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.addLocalFileUrls
import me.rerere.rikkihub.data.model.localFileUrls
import kotlin.uuid.Uuid

internal const val DRAFT_QUOTE_PREFIX = "> "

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
) {
    internal fun matchesBranch(chat: Conversation): Boolean = expectedBranch == null || expectedBranch == chat.selectedBranch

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
        data class Applied(val previousForCleanup: QueuedMessage?) : FinishEditResult
        data object AlreadyUnlocked : FinishEditResult
        data object EmptyInput : FinishEditResult
        data object NotFound : FinishEditResult
        data object LockChanged : FinishEditResult
    }

    private val mutableState = MutableStateFlow(MessageQueueState())
    val state = mutableState.asStateFlow()
    private val awaitingChoice = mutableSetOf<Uuid>()
    @Volatile internal var userPaused = false
        private set

    fun enqueue(parts: List<UIMessagePart>, answer: Boolean = true, reply: CompletableDeferred<String?>? = null) =
        enqueue(QueuedMessage(parts = parts, answer = answer, reply = reply))

    @Synchronized
    internal fun enqueue(message: QueuedMessage) {
        if (message.parts.isEmptyInputMessage()) {
            message.reply?.complete(null)
            return
        }
        mutableState.value = state.value.copy(
            messages = state.value.messages + message.copy(parts = message.parts.toList()),
            paused = userPaused,
        )
    }

    /** 下一条会被 [takeNext] 取走的消息，不取走。 */
    @Synchronized
    fun peekNext(): QueuedMessage? {
        val current = state.value
        if (current.paused) return null
        return current.messages.firstOrNull { it.isEditing || it.id !in awaitingChoice }?.takeUnless { it.isEditing }
    }

    @Synchronized
    fun takeNext(): QueuedMessage? {
        val current = state.value
        if (current.paused) return null
        val next = peekNext() ?: return null
        val remaining = current.messages.filterNot { it.id == next.id }
        mutableState.value = current.copy(messages = remaining,
            paused = remaining.isNotEmpty() && remaining.all { it.id in awaitingChoice })
        return next
    }

    @Synchronized
    internal fun returnToFront(message: QueuedMessage) {
        mutableState.value = state.value.copy(messages = listOf(message) + state.value.messages)
    }

    fun remove(id: Uuid): QueuedMessage? {
        val removed = synchronized(this) {
            state.value.messages.find { it.id == id }?.also {
                awaitingChoice.remove(id)
                val remaining = state.value.messages.filterNot { msg -> msg.id == id }
                mutableState.value = state.value.copy(messages = remaining,
                    paused = userPaused || remaining.isNotEmpty() && remaining.all { msg -> msg.id in awaitingChoice })
            }
        }
        removed?.reply?.complete(null)
        return removed
    }

    @Synchronized
    fun beginEdit(id: Uuid): QueuedMessage? {
        val message = state.value.messages.find { it.id == id && !it.isEditing } ?: return null
        val locked = message.copy(isEditing = true, editToken = Uuid.random())
        mutableState.value = state.value.copy(
            messages = state.value.messages.map { if (it.id == id) locked else it },
        )
        return locked
    }

    @Synchronized
    fun finishEdit(id: Uuid, parts: List<UIMessagePart>? = null, siwcPermit: SiwcPermit? = null): QueuedMessage? =
        (finishEditWithToken(id, parts, siwcPermit, expectedEditToken = null) as? FinishEditResult.Applied)
            ?.previousForCleanup

    @Synchronized
    fun finishEditWithToken(
        id: Uuid,
        parts: List<UIMessagePart>? = null,
        siwcPermit: SiwcPermit? = null,
        expectedEditToken: Uuid? = null,
    ): FinishEditResult {
        if (parts != null && parts.isEmptyInputMessage()) return FinishEditResult.EmptyInput
        val previous = state.value.messages.find { it.id == id } ?: return FinishEditResult.NotFound
        if (expectedEditToken != null) {
            if (!previous.isEditing) {
                return if (parts == null) FinishEditResult.AlreadyUnlocked else FinishEditResult.LockChanged
            }
            if (previous.editToken != expectedEditToken) {
                return FinishEditResult.LockChanged
            }
        }
        mutableState.value = state.value.copy(
            messages = state.value.messages.map {
                if (it.id == id) it.copy(
                    parts = parts?.toList() ?: it.parts,
                    siwcPermit = if (parts == null) it.siwcPermit else siwcPermit,
                    containsQuote = it.containsQuote && (parts == null || parts.any { part ->
                        part is UIMessagePart.Text && DRAFT_QUOTE_PREFIX in part.text
                    }),
                    isEditing = false,
                    editToken = null,
                ) else it
            },
        )
        // 取消编辑只释放占位，不能清理原附件。
        return FinishEditResult.Applied(previous.takeIf { parts != null })
    }

    @Synchronized
    internal fun holdForChoice(affected: (QueuedMessage) -> Boolean) {
        val messages = state.value.messages
        messages.filter(affected).mapTo(awaitingChoice) { it.id }
        mutableState.value = state.value.copy(paused = userPaused || messages.isNotEmpty() &&
            messages.all { it.id in awaitingChoice })
    }

    fun pause() {
        val waiters = synchronized(this) {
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
        mutableState.value = state.value.copy(paused = false)
    }
}

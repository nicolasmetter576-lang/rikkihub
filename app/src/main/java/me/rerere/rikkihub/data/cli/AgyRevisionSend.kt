package me.rerere.rikkihub.data.cli

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.ai.tavern.PreparedTurn
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid
import okio.ByteString.Companion.decodeBase64
import okio.utf8Size

private fun ConversationCliSession.sameNativeOwner(other: ConversationCliSession): Boolean =
    agentId == CliAgent.AGY && other.agentId == agentId &&
        !acpSessionId.isNullOrBlank() && acpSessionId == other.acpSessionId &&
        !hostKey.isNullOrBlank() && hostKey == other.hostKey && usesSharedWorkspace == other.usesSharedWorkspace &&
        !localBinding.isNullOrBlank() && localBinding == other.localBinding && runtimeGeneration == other.runtimeGeneration &&
        agyBindingId == other.agyBindingId && agyLoginSource == other.agyLoginSource &&
        agyRevision == other.agyRevision && agyRevisionProof == other.agyRevisionProof

@OptIn(ExperimentalSerializationApi::class)
@kotlinx.serialization.Serializable
internal data class AgyPendingTurn(
    val question: Uuid,
    val reply: Uuid,
    val originalHistory: String,
    val promptHash: String?,
    val cursor: AgyProfileStore.Companion.TranscriptCursor?,
    val candidate: ConversationCliSession,
    val operations: Map<Uuid, Uuid> = emptyMap(),
    val media: List<String> = emptyList(),
    val continuations: List<String> = emptyList(),
    val includeOnce: Boolean = false,
    val rerolled: UIMessage? = null,
    val metadata: JsonObject? = null,
    val globals: AgyVariableChange? = null,
    val workId: String? = null,
    val workAttempt: Int? = null,
    val workDelivery: Boolean = false,
    val resumedVersion: String? = null,
    val awaiting: List<Uuid> = emptyList(),
    val attemptId: String? = null,
    val bindingId: String? = null,
    val workspaceCwd: String? = null,
    val workspaceCwdScoped: Boolean? = null,
    val queuedRunId: Uuid? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val stoppedByUser: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val carriedFragments: List<Carry> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val rerolledId: Uuid? = null,
) {
    @kotlinx.serialization.Serializable
    data class Carry(
        val messageId: Uuid,
        val part: Int,
        val sha256: String,
        val start: Int,
        val bytes: Int,
        // The prompt uses UTF-8 bytes. The original slot uses Kotlin substring indices.
        @EncodeDefault(EncodeDefault.Mode.NEVER) val ownerHash: String? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val from: Int = 0,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val until: Int? = null,
    )

    val questionId: Uuid get() = rerolledId ?: rerolled?.id ?: question
    val isReroll: Boolean get() = rerolledId != null || rerolled != null

    fun sourceChat(saved: Conversation): Conversation {
        if (workspaceCwdScoped != null) return saved.copy(
            cliSession = candidate, workspaceCwd = workspaceCwd, workspaceCwdScoped = workspaceCwdScoped,
        )
        val source = listOfNotNull(saved.cliSession?.agyBindingSource, saved.cliSession?.agyProfileSource?.owner).firstOrNull {
            it.acpSessionId == candidate.acpSessionId && it.localBinding == candidate.localBinding &&
                it.agyRevision == candidate.agyRevision && it.agyRevisionProof == candidate.agyRevisionProof
        }
        return if (source == null) saved.copy(cliSession = candidate) else saved.copy(
            cliSession = candidate, workspaceCwd = source.workspaceCwd, workspaceCwdScoped = source.workspaceCwdScoped,
        )
    }

    fun matches(local: AgyReplySave): Boolean {
        if (stoppedByUser || local.reply.stopped != null || reply != local.reply.id || local.cli.agentId != CliAgent.AGY) return false
        val sameAttempt = !attemptId.isNullOrBlank() && attemptId == local.attemptId
        if ((local.attemptId != null || bindingId != null) && !sameAttempt) return false
        if (includeOnce && local.cli.acpSessionId == null && local.cli.needsHistorySeed) return sameAttempt
        return candidate.sameNativeOwner(local.cli)
    }

    /** The original operation and selected history must also match before publishing an answer. */
    fun canUpdateActive(saved: Conversation, currentBindingId: String, legacyBinding: Boolean = false): Boolean {
        val active = saved.cliSession ?: return false
        if (stoppedByUser || active.agentId != CliAgent.AGY || candidate.agentId != CliAgent.AGY ||
            active.agyAppliedProfile != null && active.agyAppliedProfile != candidate.agyAppliedProfile ||
            active.agyChoiceHash() != candidate.agyChoiceHash() ||
            active.permissionMode != candidate.permissionMode || active.permissionModeExplicit != candidate.permissionModeExplicit ||
            active.usesSharedWorkspace != candidate.usesSharedWorkspace ||
            active.hostKey != null && active.hostKey != candidate.hostKey ||
            active.acpSessionId != null && active.acpSessionId != candidate.acpSessionId &&
                active.acpSessionId != candidate.agyPreviousSid ||
            active.agyLoginSource != null && active.agyLoginSource != candidate.agyLoginSource
        ) return false
        if (rerolledId != null && saved.getMessageNodeByMessageId(question)?.messages?.any {
                it.id == rerolledId && it.role == MessageRole.USER
            } != true
        ) return false
        if (bindingId == null) return (currentBindingId.isEmpty() || legacyBinding) && active.agyBindingId == null &&
            candidate.agyBindingId == null && active.agyBindingSource == null && workspaceCwdScoped == null
        return bindingId == currentBindingId && bindingId == candidate.agyBindingId &&
            (active.agyBindingId == bindingId || active.agyBindingId == null && bindingId.isEmpty()) &&
            workspaceCwdScoped == saved.workspaceCwdScoped && workspaceCwd == saved.workspaceCwd
    }
}

@kotlinx.serialization.Serializable
internal data class AgyReplySave(
    val reply: UIMessage,
    val cli: ConversationCliSession,
    val metadata: JsonObject,
    val attemptId: String? = null,
)

@kotlinx.serialization.Serializable
internal data class AgyVariableChange(val before: JsonObject, val after: JsonObject) {
    fun apply(current: JsonObject): JsonObject {
        val updated = current.toMutableMap()
        for (key in before.keys + after.keys) {
            if (current[key] != before[key]) continue
            val value = after[key]
            if (value == null) updated.remove(key) else updated[key] = value
        }
        return JsonObject(updated)
    }

    companion object {
        fun between(before: JsonObject, after: JsonObject?): AgyVariableChange? {
            if (after == null || after == before) return null
            val changed = (before.keys + after.keys).filterTo(mutableSetOf()) { before[it] != after[it] }
            return AgyVariableChange(JsonObject(before.filterKeys { it in changed }), JsonObject(after.filterKeys { it in changed }))
        }
    }
}

/** The first business write owns the queued action. Later tool steps keep that ownership. */
internal class AgyDispatch(
    val target: me.rerere.rikkihub.data.repository.ChatSendStore.Target? = null,
    private val verifyBeforeWrite: suspend () -> Unit = {},
    private val checkSyncBeforeWrite: () -> Unit = {},
    private val writeInTransaction: (suspend (attempt: String, sessionId: String) -> String)? = null,
    private val beforeWrite: suspend (attempt: String, sessionId: String) -> String = { _, _ -> "" },
    private val revertInTransaction: (suspend (afterToken: String) -> Unit)? = null,
    private val onRevertUnwritten: suspend (afterToken: String) -> Unit = {},
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AgyDispatch>

    @Volatile var attempted = false
        private set
    @Volatile private var prepared = false
    @Volatile var committedAfterToken: String? = null
        private set
    @Volatile var waitingForHistoryChoice = false
    @Volatile var confirmedInDb = false
        private set
    @Volatile var placeholderReplyId: Uuid? = null
        private set
    @Volatile var cliNotices: List<UIMessage.CliNotice> = emptyList()
        private set
    @Volatile var cliInput: List<UIMessage.CliInput> = emptyList()
        private set

    @Synchronized
    fun recordNotices(notices: List<UIMessage.CliNotice>) {
        cliNotices = UIMessage.CliNotice.merge(cliNotices, notices)
    }

    @Synchronized
    fun recordProviderInput(input: List<UIMessage.CliInput>) {
        if (input.isEmpty()) return
        // Each observation covers an attempt. Preserve duplicates and their original positions within it.
        val attempts = cliInput.groupBy { it.attempt } + input.groupBy { it.attempt }
        cliInput = attempts.values.flatten()
    }

    fun bindPlaceholderReply(replyId: Uuid?) {
        if (!attempted || replyId == null) placeholderReplyId = replyId
    }

    suspend fun verify() {
        if (!attempted) verifyBeforeWrite()
    }

    fun checkSync() {
        if (!attempted) checkSyncBeforeWrite()
    }

    suspend fun writeInsideTransaction(attempt: String, sessionId: String): String {
        val fn = writeInTransaction ?: return ""
        return fn(attempt, sessionId)
    }

    fun markPrepared(afterToken: String) {
        if (afterToken.isNotEmpty()) {
            committedAfterToken = afterToken
            prepared = true
        }
    }

    suspend fun prepare(attempt: String, sessionId: String) {
        if (!attempted) {
            val token = beforeWrite(attempt, sessionId)
            markPrepared(token)
        }
    }

    fun writing() {
        attempted = true
    }

    fun markConfirmed() {
        confirmedInDb = true
    }

    /** Marks uncertain when zero-byte rollback itself fails so no caller can auto-retry. */
    fun markRollbackFailed() {
        attempted = true
    }

    fun peekUnwrittenToken(): String? = if (prepared && !attempted) committedAfterToken else null

    fun clearPrepared() {
        prepared = false
        committedAfterToken = null
    }

    suspend fun revertInsideTransaction(afterToken: String) {
        revertInTransaction?.invoke(afterToken)
    }

    /** Only reverts a durable WRITING mark when zero bytes were handed to the pipe. */
    suspend fun revertIfUnwritten() {
        val token = peekUnwrittenToken() ?: return
        onRevertUnwritten(token)
        clearPrepared()
    }
}

/** Scoped to one revised turn. A failed pipe write is already ambiguous, even if flush never returns. */
internal class AgyRevisionSend(
    sessionId: String,
    val fresh: Boolean = false,
    val projection: ConversationCliSession? = null,
    val reconnected: Boolean = false,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AgyRevisionSend>

    class Reopen(
        cause: Throwable? = null,
        val keepSession: Boolean = false,
        val confirmedLoss: Boolean = false,
    ) : IllegalStateException(
        if (keepSession) "AGY session needs reconnect" else "AGY session cannot be resumed",
        cause,
    )

    var sessionId = sessionId
        private set
    val attemptId = Uuid.random().toString()
    var dispatch: AgyDispatch? = null
    var source: AgyPromptSource? = null
    @Volatile var confirmQuote: (suspend (AgyTail) -> String?)? = null
    private val origins = java.util.IdentityHashMap<JsonObject, AgyPromptInput.Part>()
    private val orderedOrigins = mutableListOf<Pair<JsonObject, AgyPromptInput.Part>>()
    private var plannedFragments = emptyList<AgyPendingTurn.Carry>()
    var input: AgyPromptInput? = null
        private set

    fun recordInput(message: UIMessage, blocks: List<JsonObject>, scope: String? = null) {
        AgyPromptInput.nativeParts(message, blocks, origins, orderedOrigins, scope)
    }

    fun recordFragment(
        messageId: Uuid,
        part: Int,
        block: JsonObject,
        range: AgyTextRange,
        ownerHash: String? = null,
        from: Int = 0,
    ) {
        val origin = AgyPromptInput.Part(
            range, "history", messageId, part, "assistant", scope = "history", ownerHash = ownerHash, from = from,
        )
        origins[block] = origin
        orderedOrigins += block to origin
    }

    fun recordSplit(original: JsonObject, first: JsonObject) {
        origins.remove(original)?.let { origins[first] = it }
        for (index in orderedOrigins.indices) {
            val (block, origin) = orderedOrigins[index]
            if (block === original) orderedOrigins[index] = first to origin
        }
    }

    fun carriedFragments(blocks: List<JsonObject>): List<AgyPendingTurn.Carry> {
        if (orderedOrigins.none { it.second.kind == "history" }) return emptyList()
        plannedFragments = AgyPromptInput.assemble(blocks, origins, orderedOrigins).fragmentReceipts()
        return plannedFragments
    }

    private fun AgyPromptInput.fragmentReceipts() = parts.mapNotNull { item ->
        if (item.kind != "history" || item.role != "assistant" || item.messageId == null || item.part == null) {
            return@mapNotNull null
        }
        val range = item.range
        AgyPendingTurn.Carry(
            item.messageId, item.part, CliPrompts.hash(range.value),
            text.utf8Size(0, range.start).toInt(), range.value.utf8Size().toInt(),
            ownerHash = item.ownerHash, from = item.from, until = item.from + range.value.length,
        )
    }

    fun prepareInput(
        blocks: List<JsonObject>,
        workUri: String?,
        workParts: ((offset: Int, text: String) -> List<AgyPromptInput.Part>)? = null,
    ): AgyPromptInput =
        AgyPromptInput.assemble(blocks, origins, orderedOrigins, workUri = workUri, workParts = workParts).also { input = it }

    var preparedTurn: PreparedTurn? = null
    var registered: ConversationCliSession? = null
    var adoptedCli: ConversationCliSession? = null
    private var continuation = false
    var saveContinuation: (suspend (String) -> Unit)? = null

    fun bind(id: String) {
        check(!attempted)
        sessionId = id
    }

    fun nextDeliveryPart(id: String) {
        check(attempted && id == sessionId)
        continuation = true
    }

    suspend fun continueText(id: String, anchor: String) {
        check(attempted && id == sessionId)
        saveContinuation?.invoke(anchor)
        continuation = true
    }
    @Volatile var attempted = false
        private set
    @Volatile var exactPrompt: String? = null
        private set
    @Volatile var sentPromptText: String? = null
        private set
    @Volatile var exactMedia: List<String> = emptyList()
        private set

    @Volatile var verifyChoices: (() -> Unit)? = null

    @Synchronized
    fun beforeWrite(params: JsonObject, markAttempt: Boolean = true) {
        check((!attempted || continuation) && sessionId.isNotBlank() && params.str("sessionId") == sessionId) {
            "本轮已发出或会话已变化，请先核对已有结果。"
        }
        val owner = adoptedCli ?: projection?.takeIf {
            it.acpSessionId == sessionId && it.agyBindingId != null && !it.agyLoginSource.isNullOrBlank()
        }
        if (owner?.acpSessionId != null) {
            check(sessionId == owner.acpSessionId && owner.sameNativeOwner(checkNotNull(registered))) {
                "Antigravity 的会话或登录来源已变化，本轮未发送。"
            }
        }
        continuation = false
        verifyChoices?.invoke()
        // A continuation has its own observation. It cannot replace the original question's evidence.
        if (attempted) return
        if (plannedFragments.isNotEmpty()) check(input?.fragmentReceipts() == plannedFragments) {
            "本轮引用的位置已变化，问题尚未发送。"
        }
        val prompt = params.arr("prompt")
        if (prompt.isNotEmpty() && prompt.all { it is JsonObject && it.str("type") == "text" }) {
            exactPrompt = prompt.filterIsInstance<JsonObject>().joinToString("") { it.str("text").orEmpty() }
        }
        if (prompt.isNotEmpty()) {
            val items = prompt.filterIsInstance<JsonObject>()
            sentPromptText = input?.text ?: AgyPromptInput.assemble(items).text
            exactMedia = items
                .filter { it.str("type") in setOf("image", "audio") }
                .map { it.str("data")?.decodeBase64()?.sha256()?.hex().orEmpty() }
        }
        if (markAttempt) attempted = true
    }

    fun writing() {
        attempted = true
        dispatch?.writing()
    }

    // Keep the unanswered user message durable. Only its empty, local assistant placeholder may disappear.
    fun restoreUnwritten(input: Conversation, current: Conversation, replyId: Uuid?): Conversation? {
        if (attempted || input.id != current.id || input.generation != current.generation || input.replyEpoch != current.replyEpoch ||
            input.assistantId != current.assistantId || input.workspaceCwd != current.workspaceCwd ||
            input.workspaceCwdScoped != current.workspaceCwdScoped
        ) return null
        val source = adoptedCli ?: input.cliSession ?: return null
        val latest = current.cliSession ?: return null
        if (source.agentId != CliAgent.AGY) return null
        if (registered != null) {
            if (latest != registered) return null
        } else if (source.acpSessionId != sessionId || source.agyRevision == null || source.needsHistorySeed ||
            latest.copy(needsHistorySeed = source.needsHistorySeed, agyRevisionPending = source.agyRevisionPending) != source
        ) return null
        val size = input.messageNodes.size
        if (registered == null && input.messageNodes.lastOrNull()?.role != MessageRole.USER ||
            current.messageNodes.size !in size..size + 1 ||
            current.messageNodes.subList(0, size) != input.messageNodes
        ) return null
        if (current.messageNodes.size > size) {
            val reply = current.messageNodes.last().messages.singleOrNull() ?: return null
            if (reply.id != replyId || reply.role != MessageRole.ASSISTANT || reply.parts.isNotEmpty()) return null
        }
        return current.copy(messageNodes = input.messageNodes, cliSession = source, tavernMetadata = input.tavernMetadata)
    }

    /** The pending reply must still be the only change to the selected message tree. */
    fun recoveredReply(
        input: Conversation,
        current: Conversation,
        candidate: ConversationCliSession,
        partial: UIMessage,
        before: List<Pair<Boolean, String>>,
        after: List<Pair<Boolean, String>>,
    ): UIMessage? {
        val original = adoptedCli ?: input.cliSession ?: return null
        if (input.id != current.id || input.generation != current.generation || input.replyEpoch != current.replyEpoch ||
            current.deletedAt != null || partial.stopped != null ||
            input.assistantId != current.assistantId || input.workspaceCwd != current.workspaceCwd ||
            input.workspaceCwdScoped != current.workspaceCwdScoped || current.cliSession != candidate ||
            original.agentId != CliAgent.AGY || candidate.acpSessionId != sessionId ||
            registered != null && candidate != registered ||
            candidate.agyPendingTurn == null && (original.needsHistorySeed || original.agyRevision == null ||
                original.agyRevisionProof == null || !original.sameNativeOwner(candidate)) ||
            input.messageNodes.lastOrNull()?.role != MessageRole.USER ||
            current.messageNodes.size != input.messageNodes.size + 1 ||
            current.messageNodes.dropLast(1) != input.messageNodes ||
            current.messageNodes.last().messages.singleOrNull() != partial ||
            partial.role != MessageRole.ASSISTANT || partial.stopReason != null ||
            partial.parts.any { it !is UIMessagePart.Text && it !is UIMessagePart.Reasoning }
        ) return null
        val text = reconcile(before, after) ?: return null
        val visible = partial.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        if (!text.startsWith(visible)) return null
        // Keep every already displayed part and append only the verified missing suffix.
        if (visible == text) return partial
        val suffix = text.substring(visible.length)
        val last = partial.parts.lastOrNull()
        val parts = if (last is UIMessagePart.Text) {
            partial.parts.dropLast(1) + last.copy(text = last.text + suffix)
        } else partial.parts + UIMessagePart.Text(suffix)
        return partial.copy(parts = parts)
    }

    /** Both lists must be verified replays of this session. Only an exact one-pair extension proves a reply. */
    fun reconcile(before: List<Pair<Boolean, String>>, after: List<Pair<Boolean, String>>): String? {
        if (!attempted || after.size != before.size + 2 || before != after.subList(0, before.size)) return null
        val prompt = exactPrompt?.takeIf { it.isNotBlank() } ?: return null
        if (after[before.size] != (false to prompt) || !after.last().first) return null
        val text = after.last().second
        val message = UIMessage.assistant(text)
        return text.takeIf { message.agyNotificationPreview() != null }
    }
}

/** A node without a remaining version would require a different native step layout. */
internal fun Conversation.afterAgyVersionDeletion(messageId: Uuid): Conversation? {
    val node = messageNodes.singleOrNull { it.messages.any { message -> message.id == messageId } } ?: return null
    val kept = node.messages.filterNot { it.id == messageId }
    if (kept.isEmpty() || kept.size != node.messages.size - 1 || node.currentMessage.isContextCheckpoint) return null
    val selected = kept.indexOfFirst { it.id == node.currentMessage.id }
        .takeIf { it >= 0 } ?: node.selectIndex.coerceAtMost(kept.lastIndex)
    return copy(messageNodes = messageNodes.map {
        if (it.id == node.id) it.copy(messages = kept, selectIndex = selected) else it
    })
}

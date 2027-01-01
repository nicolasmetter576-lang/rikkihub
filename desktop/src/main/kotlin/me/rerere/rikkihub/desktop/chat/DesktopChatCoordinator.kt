package me.rerere.rikkihub.desktop.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.stream.CancelledRetentionPolicy
import me.rerere.ai.provider.stream.SingleStepConfig
import me.rerere.ai.provider.stream.SingleStepStreamExecutor
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.ui.limitContext
import me.rerere.rikkihub.desktop.storage.DesktopConversation
import me.rerere.rikkihub.desktop.storage.DesktopConversationStore
import me.rerere.rikkihub.desktop.storage.DesktopDeleteMessageResult
import me.rerere.rikkihub.desktop.storage.DesktopEditMessageResult
import me.rerere.rikkihub.desktop.storage.DesktopMessageNode
import me.rerere.rikkihub.desktop.storage.DesktopSettings
import me.rerere.rikkihub.desktop.storage.DesktopSettingsStore
import me.rerere.rikkihub.desktop.storage.legacyMainPrompt
import me.rerere.rikkihub.desktop.web.DesktopFileUrlMapper
import me.rerere.rikkihub.desktop.web.DesktopSecretMasker
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.NotFoundException
import io.ktor.http.HttpStatusCode
import org.slf4j.LoggerFactory
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.uuid.Uuid

data class DesktopChatError(
    val id: Uuid = Uuid.random(),
    val conversationId: Uuid,
    val message: String,
    val title: String? = null,
    val solution: String? = null,
    val errorCode: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val affectsReply: Boolean = true,
)

data class DesktopSendReceipt(
    val accepted: Boolean,
    val phase: String? = null,
    val messageId: Uuid? = null,
)

data class DesktopSendResult(
    val status: String,
    val messageId: Uuid? = null,
)

data class DesktopLiveConversationState(
    val conversation: DesktopConversation,
    val isGenerating: Boolean,
    val replyMessageId: Uuid?,
)

/**
 * Pure JVM chat orchestrator for `:desktop`.
 *
 * Drives streaming & non-streaming generation through `:ai`'s [SingleStepStreamExecutor]
 * (with `CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING`, `<think>` transform, and
 * 429/network retries), exposes reactive per-conversation state and errors for SSE, persists
 * only stable commits to [DesktopConversationStore] (never streaming intermediate frames),
 * tracks `webOperation` send receipts, and generates conversation titles asynchronously.
 */
class DesktopChatCoordinator(
    private val conversationStore: DesktopConversationStore,
    private val settingsStore: DesktopSettingsStore,
    private val providerManager: ProviderManager,
    private val fileUrlMapper: DesktopFileUrlMapper,
    private val streamExecutor: SingleStepStreamExecutor = SingleStepStreamExecutor(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    companion object {
        private val logger = LoggerFactory.getLogger(DesktopChatCoordinator::class.java)
        private const val MAX_SEND_RECEIPTS = 1024
        private const val MAX_DOCUMENT_INLINE_BYTES = 512 * 1024
        private const val TITLE_GENERATION_TIMEOUT_MS = 30_000L
        private val RETRY_STATUS_ERROR_ID: Uuid = Uuid.parse("00000000-0000-0000-0000-000000000429")

        private val DEFAULT_TITLE_PROMPT = """
            I will give you some dialogue content in the `<content>` block.
            You need to summarize the conversation between user and assistant into a short title.
            1. The title language should be consistent with the user's primary language
            2. Do not use punctuation or other special symbols
            3. Reply directly with the title
            4. Summarize using {locale} language
            5. The title should not exceed 10 characters

            <content>
            {content}
            </content>
        """.trimIndent()

        private val TEXT_DOCUMENT_EXTENSIONS = setOf(
            "txt", "md", "markdown", "json", "yaml", "yml", "xml", "csv", "tsv",
            "log", "ini", "toml", "conf", "env", "html", "htm", "css", "js", "ts",
            "tsx", "jsx", "kt", "kts", "java", "py", "rs", "go", "c", "cpp", "h",
            "hpp", "sh", "bash", "zsh", "sql", "diff", "patch",
        )
    }

    private data class SendReceiptEntry(
        val phase: String,
        val timestamp: Long,
        val messageId: Uuid? = null,
    )

    internal class ConversationRuntime(val conversationId: Uuid) {
        val mutex = Mutex()
        val liveState = MutableStateFlow<DesktopLiveConversationState?>(null)
        val errors = MutableStateFlow<List<DesktopChatError>>(emptyList())
        val transientErrors = MutableSharedFlow<DesktopChatError>(extraBufferCapacity = 32)
        val streamClosed = MutableStateFlow(false)

        // Protected exclusively by `runtimes.compute(conversationId)` critical sections.
        var holders: Int = 0
        var subscribers: Int = 0
        @Volatile
        var retired: Boolean = false

        @Volatile
        var activeJob: Job? = null

        @Volatile
        var activeReplyId: Uuid? = null

        @Volatile
        var activeTitleJob: Job? = null

        @Volatile
        var activeFolderId: Uuid? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtimes = ConcurrentHashMap<Uuid, ConversationRuntime>()
    private val activeGenerationJobs = ConcurrentHashMap.newKeySet<Job>()
    private val sendReceipts = ConcurrentHashMap<Pair<Uuid, Uuid>, SendReceiptEntry>()
    private val shuttingDown = AtomicBoolean(false)

    private val _generatingConversationIds = MutableStateFlow<Set<Uuid>>(emptySet())
    val generatingConversationIds: StateFlow<Set<Uuid>> = _generatingConversationIds.asStateFlow()

    private val _generationListEvents = MutableSharedFlow<Uuid>(extraBufferCapacity = 64)
    val generationListEvents: SharedFlow<Uuid> = _generationListEvents.asSharedFlow()

    internal fun activeRuntimeCount(): Int = runtimes.size

    internal fun hasRuntime(conversationId: Uuid): Boolean = runtimes.containsKey(conversationId)

    private fun shouldEvictLocked(rt: ConversationRuntime): Boolean =
        rt.retired || (
            rt.holders == 0 &&
                rt.subscribers == 0 &&
                rt.activeJob?.isCompleted != false &&
                rt.activeTitleJob?.isCompleted != false &&
                rt.errors.value.isEmpty()
            )

    private fun acquireRuntime(conversationId: Uuid, create: Boolean = true): ConversationRuntime? {
        var acquired: ConversationRuntime? = null
        runtimes.compute(conversationId) { _, existing ->
            val rt = when {
                existing != null && !existing.retired -> existing
                create -> ConversationRuntime(conversationId)
                else -> null
            }
            if (rt != null) {
                rt.holders++
                acquired = rt
            }
            rt
        }
        return acquired
    }

    private fun retainRuntime(runtime: ConversationRuntime): Boolean {
        var retained = false
        runtimes.compute(runtime.conversationId) { _, existing ->
            if (existing === runtime && !runtime.retired) {
                runtime.holders++
                retained = true
            }
            existing
        }
        return retained
    }

    private fun releaseRuntime(runtime: ConversationRuntime) {
        runtimes.compute(runtime.conversationId) { _, existing ->
            runtime.holders = (runtime.holders - 1).coerceAtLeast(0)
            if (existing === runtime && shouldEvictLocked(runtime)) {
                runtime.liveState.value = null
                null
            } else {
                existing
            }
        }
    }

    private inline fun <T> withRuntime(conversationId: Uuid, block: (ConversationRuntime) -> T): T {
        val runtime = checkNotNull(acquireRuntime(conversationId, create = true))
        return try {
            block(runtime)
        } finally {
            releaseRuntime(runtime)
        }
    }

    private inline fun <T> withExistingRuntime(conversationId: Uuid, block: (ConversationRuntime) -> T): T? {
        val runtime = acquireRuntime(conversationId, create = false) ?: return null
        return try {
            block(runtime)
        } finally {
            releaseRuntime(runtime)
        }
    }

    fun isGenerating(conversationId: Uuid, replyId: Uuid? = null): Boolean {
        val runtime = runtimes[conversationId] ?: return false
        val job = runtime.activeJob
        if (job == null || !job.isActive) return false
        return replyId == null || runtime.activeReplyId == replyId
    }

    suspend fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        val activeIds = _generatingConversationIds.value
        if (activeIds.isEmpty()) return false
        for (id in activeIds) {
            val runtimeFolder = runtimes[id]?.activeFolderId
            if (runtimeFolder == folderId) return true
            val dbConv = conversationStore.getConversation(id)
            if (dbConv?.folderId == folderId) return true
        }
        return false
    }

    fun getSendReceipt(conversationId: Uuid, operationId: Uuid): DesktopSendReceipt {
        val entry = sendReceipts[conversationId to operationId] ?: return DesktopSendReceipt(accepted = false)
        return DesktopSendReceipt(accepted = true, phase = entry.phase, messageId = entry.messageId)
    }

    suspend fun cancelSendReceipt(conversationId: Uuid, operationId: Uuid): Boolean {
        val key = conversationId to operationId
        val existing = sendReceipts[key]
        if (existing != null && existing.phase == "CANCELLED") return false
        val stopped = if (isGenerating(conversationId)) {
            stopGeneration(conversationId)
            true
        } else {
            false
        }
        if (existing == null || stopped) {
            recordReceipt(conversationId, operationId, "CANCELLED", existing?.messageId)
            return true
        }
        return false
    }

    /** Loads or returns the latest in-memory live view (including streaming preview if generating). */
    suspend fun getLiveState(conversationId: Uuid): DesktopLiveConversationState? {
        val runtime = acquireRuntime(conversationId, create = false)
        if (runtime != null) {
            return try {
                val cached = runtime.liveState.value
                if (cached != null) {
                    if (cached.isGenerating) return cached
                    val dbLatest = conversationStore.getConversation(conversationId) ?: return null
                    if (dbLatest != cached.conversation) {
                        val refreshed = DesktopLiveConversationState(dbLatest, isGenerating = false, replyMessageId = null)
                        runtime.liveState.value = refreshed
                        refreshed
                    } else {
                        cached
                    }
                } else {
                    val dbConv = conversationStore.getConversation(conversationId) ?: return null
                    val state = DesktopLiveConversationState(dbConv, isGenerating = false, replyMessageId = null)
                    runtime.liveState.compareAndSet(null, state)
                    state
                }
            } finally {
                releaseRuntime(runtime)
            }
        }
        val dbConv = conversationStore.getConversation(conversationId) ?: return null
        return DesktopLiveConversationState(dbConv, isGenerating = false, replyMessageId = null)
    }

    internal suspend fun attachStream(conversationId: Uuid): ConversationRuntime? {
        var acquired: ConversationRuntime? = null
        runtimes.compute(conversationId) { _, existing ->
            val rt = if (existing != null && !existing.retired) existing else ConversationRuntime(conversationId)
            rt.holders++
            rt.subscribers++
            acquired = rt
            rt
        }
        val runtime = checkNotNull(acquired)
        var attached = false
        return try {
            runtime.mutex.withLock {
                if (runtime.retired) return null
                if (runtime.liveState.value == null) {
                    val dbConv = conversationStore.getConversation(conversationId) ?: return null
                    runtime.liveState.compareAndSet(
                        null,
                        DesktopLiveConversationState(dbConv, isGenerating = false, replyMessageId = null),
                    )
                }
            }
            attached = true
            runtime
        } finally {
            runtimes.compute(conversationId) { _, existing ->
                runtime.holders = (runtime.holders - 1).coerceAtLeast(0)
                if (!attached) {
                    runtime.subscribers = (runtime.subscribers - 1).coerceAtLeast(0)
                }
                if (existing === runtime && shouldEvictLocked(runtime)) {
                    runtime.liveState.value = null
                    null
                } else {
                    existing
                }
            }
        }
    }

    internal fun detachStream(runtime: ConversationRuntime) {
        runtimes.compute(runtime.conversationId) { _, existing ->
            runtime.subscribers = (runtime.subscribers - 1).coerceAtLeast(0)
            if (existing === runtime && shouldEvictLocked(runtime)) {
                runtime.liveState.value = null
                null
            } else {
                existing
            }
        }
    }

    internal fun detachStream(conversationId: Uuid) {
        val runtime = runtimes[conversationId] ?: return
        detachStream(runtime)
    }

    fun dismissError(conversationId: Uuid, errorId: Uuid) {
        withExistingRuntime(conversationId) { runtime ->
            runtime.errors.update { list -> list.filterNot { it.id == errorId } }
        }
    }

    fun clearErrors(conversationId: Uuid) {
        withExistingRuntime(conversationId) { runtime ->
            if (runtime.errors.value.isNotEmpty()) {
                runtime.errors.value = emptyList()
            }
        }
    }

    /**
     * Appends a user message (creating the conversation atomically on first send with the
     * client-generated UUID and optional folder/title) and starts async model generation when
     * [answer] is true.
     */
    suspend fun sendMessage(
        conversationId: Uuid,
        rawParts: List<UIMessagePart>,
        folderId: Uuid? = null,
        answer: Boolean = true,
        webOperation: Uuid? = null,
        messageId: Uuid? = null,
        initialTitle: String? = null,
        expectedAssistantId: Uuid? = null,
        expectedBranch: String? = null,
    ): DesktopSendResult {
        if (rawParts.isEmptyInputMessage()) {
            throw BadRequestException("Empty message")
        }
        val operation = webOperation ?: messageId
        if (operation != null) {
            val prior = sendReceipts[conversationId to operation]
            if (prior != null) {
                return DesktopSendResult(
                    status = if (prior.phase == "CANCELLED") "cancelled" else "accepted",
                    messageId = prior.messageId,
                )
            }
        }

        val normalizedParts = fileUrlMapper.inboundParts(rawParts)
        return withRuntime(conversationId) { runtime ->
            val committed = runtime.mutex.withLock {
                if (operation != null) {
                    val prior = sendReceipts[conversationId to operation]
                    if (prior != null) {
                        return@withLock null to DesktopSendResult(
                            status = if (prior.phase == "CANCELLED") "cancelled" else "accepted",
                            messageId = prior.messageId,
                        )
                    }
                }

                if (messageId != null) {
                    val liveCollides = runtime.liveState.value?.conversation?.messageNodes?.any { node ->
                        node.messages.any { it.id == messageId }
                    } == true
                    val storedCollides = !liveCollides && conversationStore.getConversation(conversationId)?.messageNodes?.any { node ->
                        node.messages.any { it.id == messageId }
                    } == true
                    if (liveCollides || storedCollides) {
                        throw CodedApiException(
                            HttpStatusCode.Conflict,
                            "MESSAGE_ID_CONFLICT",
                            "Message ID already exists",
                        )
                    }
                }

                // If a previous turn is still winding down, cancel and await it cleanly before appending.
                stopActiveJobLocked(runtime)

                val existing = conversationStore.getConversation(conversationId)
                val resolvedAssistantId: Uuid
                if (existing != null) {
                    if (expectedAssistantId != null && existing.assistantId != expectedAssistantId) {
                        throw CodedApiException(HttpStatusCode.Conflict, "ASSISTANT_CHANGED", "The active assistant changed")
                    }
                    if (expectedBranch != null && existing.selectedBranch != expectedBranch) {
                        throw CodedApiException(HttpStatusCode.Conflict, "BRANCH_CHANGED", "The selected answer changed")
                    }
                    resolvedAssistantId = existing.assistantId
                } else {
                    val settings = settingsStore.current
                    resolvedAssistantId = expectedAssistantId ?: settings.assistantId
                    if (settings.getAssistant(resolvedAssistantId) == null) {
                        throw NotFoundException("Assistant not found")
                    }
                }

                if (runtime.errors.value.isNotEmpty()) {
                    runtime.errors.value = emptyList()
                }

                val userMessage = UIMessage(
                    id = messageId ?: Uuid.random(),
                    role = MessageRole.USER,
                    parts = normalizedParts,
                    createdAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                )
                val updated = conversationStore.appendUserMessage(
                    conversationId = conversationId,
                    assistantId = resolvedAssistantId,
                    message = userMessage,
                    folderId = if (existing == null) folderId else null,
                    initialTitle = if (existing == null) initialTitle else null,
                )
                if (operation != null) {
                    recordReceipt(conversationId, operation, "APPLIED", userMessage.id)
                }
                runtime.liveState.value = DesktopLiveConversationState(updated, isGenerating = false, replyMessageId = null)
                updated to DesktopSendResult("accepted", userMessage.id)
            }

            val (conversation, result) = committed
            if (conversation == null) return@withRuntime result

            if (answer) {
                startGeneration(
                    runtime = runtime,
                    baseConversation = conversation,
                    historyNodes = conversation.messageNodes,
                    targetNodeId = null,
                    appendAsCandidate = false,
                )
            }
            result
        }
    }

    /**
     * Edits a message as a new candidate version on its node without auto-generating.
     */
    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        rawParts: List<UIMessagePart>,
        expectedBranch: String? = null,
        expectedNodeId: Uuid? = null,
        expectedCurrentId: Uuid? = null,
        expectedReplyEpoch: Long? = null,
        expectedPathStamp: String? = null,
    ): DesktopEditMessageResult {
        if (rawParts.isEmptyInputMessage()) {
            throw BadRequestException("Empty message")
        }
        return withRuntime(conversationId) { runtime ->
            runtime.mutex.withLock {
                if (runtime.activeJob?.isActive == true) {
                    throw ConflictException("Conversation is currently generating")
                }
                val current = conversationStore.getConversation(conversationId)
                    ?: throw NotFoundException("Conversation not found")
                verifyReplyPath(current, expectedReplyEpoch, expectedPathStamp)
                if (expectedBranch != null && current.selectedBranch != expectedBranch) {
                    historyChanged()
                }
                val targetNode = current.getMessageNodeByMessageId(messageId)
                    ?: throw NotFoundException("Message not found")
                val original = targetNode.messages.first { it.id == messageId }
                val expectedCur = expectedCurrentId ?: messageId
                if (targetNode.currentMessage.id != expectedCur) {
                    historyChanged()
                }
                if (expectedNodeId != null && targetNode.id != expectedNodeId) {
                    historyChanged()
                }

                val preservedUrls = DesktopFileUrlMapper.collectPartUrls(original.parts)
                val normalizedParts = fileUrlMapper.inboundParts(rawParts, preservedUrls = preservedUrls)
                val result = conversationStore.editMessage(
                    conversationId = conversationId,
                    messageId = messageId,
                    newParts = normalizedParts,
                )
                runtime.liveState.value = DesktopLiveConversationState(
                    conversation = result.conversation,
                    isGenerating = false,
                    replyMessageId = null,
                )
                result
            }
        }
    }

    /**
     * Regenerates an assistant reply at [messageId] (either an assistant message or a user message).
     * Creates a new candidate on the target assistant node (or appends one if unanswered).
     */
    suspend fun regenerate(
        conversationId: Uuid,
        messageId: Uuid,
        expectedReplyEpoch: Long? = null,
        expectedPathStamp: String? = null,
        operationId: Uuid? = null,
    ): Uuid? {
        return withRuntime(conversationId) { runtime ->
            val plan = runtime.mutex.withLock {
                stopActiveJobLocked(runtime)
                val current = conversationStore.getConversation(conversationId)
                    ?: throw NotFoundException("Conversation not found")
                verifyReplyPath(current, expectedReplyEpoch, expectedPathStamp)
                val nodeIndex = current.messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
                if (nodeIndex < 0) throw NotFoundException("Message not found")
                val node = current.messageNodes[nodeIndex]
                val targetMessage = node.messages.first { it.id == messageId }
                if (node.currentMessage.id != messageId) {
                    historyChanged()
                }

                if (runtime.errors.value.isNotEmpty()) {
                    runtime.errors.value = emptyList()
                }

                when (targetMessage.role) {
                    MessageRole.ASSISTANT -> {
                        val historyNodes = current.messageNodes.subList(0, nodeIndex)
                        Triple(current, historyNodes, Pair(node.id, true))
                    }

                    MessageRole.USER -> {
                        val historyNodes = current.messageNodes.subList(0, nodeIndex + 1)
                        val nextNode = current.messageNodes.getOrNull(nodeIndex + 1)
                        if (nextNode != null && nextNode.role == MessageRole.ASSISTANT) {
                            Triple(current, historyNodes, Pair(nextNode.id, true))
                        } else {
                            Triple(current, historyNodes, Pair(null, false))
                        }
                    }

                    else -> throw BadRequestException("Cannot regenerate message of role ${targetMessage.role}")
                }
            }

            val (conversation, historyNodes, targetSpec) = plan
            startGeneration(
                runtime = runtime,
                baseConversation = conversation,
                historyNodes = historyNodes,
                targetNodeId = targetSpec.first,
                appendAsCandidate = targetSpec.second,
            )
        }
    }

    suspend fun selectCandidate(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int,
        expectedCurrentId: Uuid? = null,
        expectedTargetId: Uuid? = null,
        expectedReplyEpoch: Long? = null,
        expectedPathStamp: String? = null,
        locateNodeId: Uuid? = null,
        locateMessageId: Uuid? = null,
    ): DesktopConversation {
        return withRuntime(conversationId) { runtime ->
            runtime.mutex.withLock {
                if (runtime.activeJob?.isActive == true) {
                    throw ConflictException("Conversation is currently generating")
                }
                val current = conversationStore.getConversation(conversationId)
                    ?: throw NotFoundException("Conversation not found")
                verifyReplyPath(current, expectedReplyEpoch, expectedPathStamp)

                val targetNodeId: Uuid
                val targetSelectIndex: Int
                if (locateNodeId != null && locateMessageId != null) {
                    val loc = conversationStore.locateNode(conversationId, locateNodeId, locateMessageId)
                        ?: throw NotFoundException("Message not found")
                    targetNodeId = loc.nodeId
                    targetSelectIndex = loc.selectIndex
                } else {
                    val node = current.messageNodes.firstOrNull { it.id == nodeId }
                        ?: throw NotFoundException("Message node not found")
                    if (expectedCurrentId != null && node.currentMessage.id != expectedCurrentId) {
                        historyChanged()
                    }
                    if (selectIndex !in node.messages.indices) {
                        throw BadRequestException("selectIndex out of bounds")
                    }
                    if (expectedTargetId != null && node.messages[selectIndex].id != expectedTargetId) {
                        historyChanged()
                    }
                    targetNodeId = nodeId
                    targetSelectIndex = selectIndex
                }

                val updated = conversationStore.selectCandidate(conversationId, targetNodeId, targetSelectIndex)
                runtime.liveState.value = DesktopLiveConversationState(updated, isGenerating = false, replyMessageId = null)
                updated
            }
        }
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        expectedSelection: Uuid? = null,
        expectedReplyEpoch: Long? = null,
        expectedPathStamp: String? = null,
    ): DesktopDeleteMessageResult {
        return withRuntime(conversationId) { runtime ->
            runtime.mutex.withLock {
                if (runtime.activeJob?.isActive == true) {
                    throw ConflictException("Cannot delete message while generating")
                }
                val current = conversationStore.getConversation(conversationId)
                    ?: throw NotFoundException("Conversation not found")
                verifyReplyPath(current, expectedReplyEpoch, expectedPathStamp)
                val node = current.getMessageNodeByMessageId(messageId)
                    ?: throw NotFoundException("Message not found")
                if (expectedSelection != null && node.currentMessage.id != expectedSelection) {
                    historyChanged()
                }
                val result = conversationStore.deleteMessage(conversationId, messageId)
                runtime.liveState.value = DesktopLiveConversationState(
                    conversation = result.conversation,
                    isGenerating = false,
                    replyMessageId = null,
                )
                result
            }
        }
    }

    suspend fun restoreMessage(conversationId: Uuid, undoToken: String): DesktopConversation {
        return withRuntime(conversationId) { runtime ->
            runtime.mutex.withLock {
                if (runtime.activeJob?.isActive == true) {
                    throw ConflictException("Cannot restore message while generating")
                }
                val restored = conversationStore.restoreMessage(conversationId, undoToken)
                runtime.liveState.value = DesktopLiveConversationState(restored, isGenerating = false, replyMessageId = null)
                restored
            }
        }
    }

    suspend fun refreshFromStore(conversationId: Uuid, updated: DesktopConversation) {
        withExistingRuntime(conversationId) { runtime ->
            runtime.mutex.withLock {
                if (runtime.activeJob?.isActive != true) {
                    runtime.liveState.value = DesktopLiveConversationState(updated, isGenerating = false, replyMessageId = null)
                } else {
                    // Keep streaming node intact while reflecting metadata updates like title/pin/folder
                    runtime.liveState.update { cur ->
                        cur?.copy(
                            conversation = cur.conversation.copy(
                                title = updated.title,
                                isPinned = updated.isPinned,
                                customSystemPrompt = updated.customSystemPrompt,
                                folderId = updated.folderId,
                                assistantId = updated.assistantId,
                                revision = maxOf(cur.conversation.revision, updated.revision),
                                updateAt = maxOf(cur.conversation.updateAt, updated.updateAt),
                            ),
                        )
                    }
                    runtime.activeFolderId = updated.folderId
                }
            }
        }
    }

    suspend fun stopGeneration(conversationId: Uuid, replyId: Uuid? = null) {
        withExistingRuntime(conversationId) { runtime ->
            if (replyId != null && !isGenerating(conversationId, replyId)) {
                throw ConflictException("Reply changed")
            }
            val job = runtime.activeJob ?: return@withExistingRuntime
            job.cancel()
            withTimeoutOrNull(5_000L) { job.join() }
        }
    }

    suspend fun softDeleteConversation(conversationId: Uuid): Long {
        var retiredRuntime: ConversationRuntime? = null
        runtimes.compute(conversationId) { _, existing ->
            if (existing != null) {
                existing.retired = true
                existing.streamClosed.value = true
                retiredRuntime = existing
            }
            null
        }
        retiredRuntime?.let { rt ->
            rt.activeTitleJob?.cancel()
            val job = rt.activeJob
            if (job != null && job.isActive) {
                job.cancel()
                withTimeoutOrNull(5_000L) { job.join() }
            }
            rt.errors.value = emptyList()
            rt.liveState.value = null
        }
        val result = conversationStore.softDeleteConversation(conversationId)
        // Second retirement pass closes any runtime attached concurrently while awaiting job.join()
        // before softDeleteConversation committed to SQLite.
        var lateRuntime: ConversationRuntime? = null
        runtimes.compute(conversationId) { _, existing ->
            if (existing != null) {
                existing.retired = true
                existing.streamClosed.value = true
                lateRuntime = existing
            }
            null
        }
        lateRuntime?.let { rt ->
            rt.activeTitleJob?.cancel()
            rt.activeJob?.cancel()
            rt.errors.value = emptyList()
            rt.liveState.value = null
        }
        return result.generation
    }

    suspend fun deleteConversationsOfAssistant(assistantId: Uuid) {
        val ids = conversationStore.listConversations(assistantId).map { it.id }
        for (id in ids) {
            try {
                softDeleteConversation(id)
            } catch (_: NotFoundException) {
                // Already soft-deleted concurrently
            }
        }
    }

    suspend fun restoreConversation(conversationId: Uuid, generation: Long): DesktopConversation {
        val restored = conversationStore.restoreConversation(conversationId, generation)
        withExistingRuntime(conversationId) { rt ->
            rt.liveState.value = DesktopLiveConversationState(restored, isGenerating = false, replyMessageId = null)
        }
        return restored
    }

    fun triggerTitleGeneration(conversationId: Uuid, force: Boolean = false) {
        if (shuttingDown.get()) return
        withRuntime(conversationId) { runtime ->
            val prev = runtime.activeTitleJob
            if (prev?.isActive == true && !force) return@withRuntime
            prev?.cancel()
            if (!retainRuntime(runtime)) return@withRuntime
            var completionRegistered = false
            try {
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        runCatching { generateTitleInternal(conversationId, force) }
                            .onFailure { err ->
                                if (err !is CancellationException) {
                                    logger.warn("Title generation failed for conversation {}", conversationId, err)
                                }
                            }
                    } finally {
                        if (runtime.activeTitleJob === coroutineContext[Job]) {
                            runtime.activeTitleJob = null
                        }
                    }
                }
                job.invokeOnCompletion {
                    if (runtime.activeTitleJob === job) {
                        runtime.activeTitleJob = null
                    }
                    releaseRuntime(runtime)
                }
                completionRegistered = true
                runtime.activeTitleJob = job
                job.start()
            } catch (t: Throwable) {
                if (!completionRegistered) {
                    releaseRuntime(runtime)
                }
                throw t
            }
        }
    }

    /**
     * Cancels all in-flight generations and awaits their NonCancellable persistence up to [gracePeriodMs].
     */
    suspend fun shutdown(gracePeriodMs: Long = 5_000L) {
        shuttingDown.set(true)
        val titleJobs = runtimes.values.mapNotNull { it.activeTitleJob?.takeIf { job -> !job.isCompleted } }
        val generationJobs = activeGenerationJobs.filter { !it.isCompleted }
        titleJobs.forEach { it.cancel() }
        generationJobs.forEach { it.cancel() }
        withTimeoutOrNull(gracePeriodMs) {
            for (job in generationJobs) {
                runCatching { job.join() }
            }
        }
        scope.cancel()
        runtimes.values.forEach { it.streamClosed.value = true }
    }

    // ---------- Internal generation orchestration ----------

    private suspend fun startGeneration(
        runtime: ConversationRuntime,
        baseConversation: DesktopConversation,
        historyNodes: List<DesktopMessageNode>,
        targetNodeId: Uuid?,
        appendAsCandidate: Boolean,
    ): Uuid? {
        val conversationId = baseConversation.id
        val settings = settingsStore.current
        val assistant = settings.getAssistant(baseConversation.assistantId) ?: settings.getCurrentAssistant()
        val resolved = settings.resolveChatModel(baseConversation.assistantId)
        if (resolved == null) {
            recordFailureError(
                runtime = runtime,
                message = "No enabled chat model configured. Please configure a provider and model in Settings.",
                title = "Model not configured",
            )
            return null
        }

        val (ownerProvider, model) = resolved
        val effectiveProviderSetting = model.providerOverwrite ?: ownerProvider
        val provider = try {
            providerManager.getProviderByType(effectiveProviderSetting)
        } catch (t: Throwable) {
            recordFailureError(
                runtime = runtime,
                message = t.message ?: "Unsupported provider type",
                title = "Provider unavailable",
            )
            return null
        }

        val replyId = Uuid.random()
        val replyNodeId = targetNodeId ?: Uuid.random()
        val initialAssistant = UIMessage(
            id = replyId,
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            createdAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
            modelId = model.id,
            modelSnapshot = ModelSnapshot(
                modelId = model.modelId,
                displayName = model.displayName,
                avatar = model.avatar,
                providerAvatar = ownerProvider.avatar,
            ),
            contextLength = model.contextLength,
        )

        val requestMessages = buildModelMessages(
            baseConversation = baseConversation,
            assistant = assistant,
            historyNodes = historyNodes,
        )
        val params = TextGenerationParams(
            model = model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            topK = assistant.topK,
            frequencyPenalty = assistant.frequencyPenalty,
            presencePenalty = assistant.presencePenalty,
            repetitionPenalty = assistant.repetitionPenalty,
            minP = assistant.minP,
            topA = assistant.topA,
            seed = assistant.seed,
            maxTokens = assistant.maxTokens,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = assistant.customHeaders + model.customHeaders,
            customBody = assistant.customBodies + model.customBodies,
            sessionId = conversationId.toString(),
        )
        val stepConfig = SingleStepConfig(
            stream = assistant.streamOutput,
            applyThinkTagTransform = true,
            enableRateLimitRetry = settings.networkSetting.enableRateLimitRetry,
            enableNetworkRetry = settings.networkSetting.enableAutoRetry,
            cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
        )

        // Build ephemeral in-memory conversation containing the streaming reply node (never persisted yet)
        val streamingBase = withStreamingAssistantNode(
            conversation = baseConversation,
            replyNodeId = replyNodeId,
            assistantMessage = initialAssistant,
            appendAsCandidate = appendAsCandidate,
            updateAt = nowMillis(),
        )

        runtime.mutex.withLock {
            if (shuttingDown.get() || runtime.retired) return null
            if (!retainRuntime(runtime)) return null
            var completionRegistered = false
            try {
                runtime.activeReplyId = replyId
                runtime.activeFolderId = baseConversation.folderId
                runtime.liveState.value = DesktopLiveConversationState(
                    conversation = streamingBase,
                    isGenerating = true,
                    replyMessageId = replyId,
                )
                markGenerating(conversationId, baseConversation.assistantId, generating = true)

                val job = scope.launch(start = CoroutineStart.LAZY) {
                    var retainedOnCancel = false
                    try {
                        val result = streamExecutor.execute(
                            provider = provider,
                            providerSetting = effectiveProviderSetting,
                            model = model,
                            history = requestMessages,
                            initialAssistant = initialAssistant,
                            params = params,
                            config = stepConfig,
                            onPreview = { previewMessages, _ ->
                                val previewAssistant = previewMessages.last().copy(contextLength = model.contextLength)
                                runtime.liveState.update { current ->
                                    if (current == null || !current.isGenerating || current.replyMessageId != replyId) {
                                        current
                                    } else {
                                        current.copy(
                                            conversation = replaceStreamingAssistantMessage(
                                                conversation = current.conversation,
                                                replyNodeId = replyNodeId,
                                                assistantMessage = previewAssistant,
                                                updateAt = nowMillis(),
                                            ),
                                        )
                                    }
                                }
                            },
                            onRetryStatus = { status ->
                                updateRetryStatusNotice(runtime, status)
                            },
                            onCancelledRetained = { retainedMessages ->
                                retainedOnCancel = true
                                val retainedAssistant = retainedMessages.last()
                                    .finishReasoning()
                                    .copy(contextLength = model.contextLength)
                                val committed = conversationStore.commitAssistantReply(
                                    conversationId = conversationId,
                                    assistantMessage = retainedAssistant,
                                    targetNodeId = replyNodeId,
                                    appendAsCandidate = appendAsCandidate,
                                    changeKind = if (appendAsCandidate) {
                                        DesktopConversationStore.CHANGE_REGENERATE
                                    } else {
                                        DesktopConversationStore.CHANGE_REPLY_COMPLETE
                                    },
                                )
                                updateRetryStatusNotice(runtime, null)
                                runtime.liveState.value = DesktopLiveConversationState(
                                    conversation = committed,
                                    isGenerating = false,
                                    replyMessageId = null,
                                )
                            },
                        )

                        val finalAssistant = result.assistantMessage
                            .finishReasoning()
                            .copy(contextLength = model.contextLength)
                        val committed = conversationStore.commitAssistantReply(
                            conversationId = conversationId,
                            assistantMessage = finalAssistant,
                            targetNodeId = replyNodeId,
                            appendAsCandidate = appendAsCandidate,
                            changeKind = if (appendAsCandidate) {
                                DesktopConversationStore.CHANGE_REGENERATE
                            } else {
                                DesktopConversationStore.CHANGE_REPLY_COMPLETE
                            },
                        )
                        updateRetryStatusNotice(runtime, null)
                        runtime.liveState.value = DesktopLiveConversationState(
                            conversation = committed,
                            isGenerating = false,
                            replyMessageId = null,
                        )

                        maybeAutoTitleAfterReply(committed, result.conversationTitle)
                    } catch (_: CancellationException) {
                        updateRetryStatusNotice(runtime, null)
                        if (!retainedOnCancel) {
                            val dbLatest = runCatching { conversationStore.getConversation(conversationId) }.getOrNull()
                            if (dbLatest != null) {
                                runtime.liveState.value = DesktopLiveConversationState(
                                    conversation = dbLatest,
                                    isGenerating = false,
                                    replyMessageId = null,
                                )
                            }
                        }
                    } catch (error: Throwable) {
                        updateRetryStatusNotice(runtime, null)
                        val secrets = DesktopSecretMasker.secretsOf(effectiveProviderSetting)
                        val rawMessage = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                        val safeMessage = DesktopSecretMasker.mask(rawMessage, secrets)
                        logger.warn("Generation failed for conversation {}: {}", conversationId, safeMessage)
                        val dbLatest = runCatching { conversationStore.getConversation(conversationId) }.getOrNull()
                        if (dbLatest != null) {
                            runtime.liveState.value = DesktopLiveConversationState(
                                conversation = dbLatest,
                                isGenerating = false,
                                replyMessageId = null,
                            )
                        }
                        recordFailureError(runtime, message = safeMessage)
                    } finally {
                        if (runtime.activeReplyId == replyId) {
                            runtime.activeReplyId = null
                            runtime.activeJob = null
                            runtime.activeFolderId = null
                        }
                        markGenerating(conversationId, baseConversation.assistantId, generating = false)
                    }
                }
                activeGenerationJobs.add(job)
                job.invokeOnCompletion {
                    activeGenerationJobs.remove(job)
                    if (runtime.activeJob === job) {
                        runtime.activeJob = null
                    }
                    releaseRuntime(runtime)
                }
                completionRegistered = true
                runtime.activeJob = job
                job.start()
            } catch (t: Throwable) {
                if (!completionRegistered) {
                    if (runtime.activeReplyId == replyId) {
                        runtime.activeReplyId = null
                        runtime.activeJob = null
                        runtime.activeFolderId = null
                    }
                    markGenerating(conversationId, baseConversation.assistantId, generating = false)
                    releaseRuntime(runtime)
                }
                throw t
            }
        }
        return replyId
    }

    private suspend fun buildModelMessages(
        baseConversation: DesktopConversation,
        assistant: me.rerere.rikkihub.desktop.storage.DesktopAssistant,
        historyNodes: List<DesktopMessageNode>,
    ): List<UIMessage> {
        val selectedMessages = historyNodes
            .map { it.currentMessage }
            .limitContext(assistant.contextMessageLimit)
            .map { inlineReadableTextDocuments(it) }

        val systemPrompt = assistant.legacyMainPrompt(baseConversation.customSystemPrompt).trim()
        return if (systemPrompt.isNotEmpty() && selectedMessages.firstOrNull()?.role != MessageRole.SYSTEM) {
            listOf(UIMessage.system(systemPrompt)) + selectedMessages
        } else {
            selectedMessages
        }
    }

    private suspend fun inlineReadableTextDocuments(message: UIMessage): UIMessage {
        if (message.parts.none { it is UIMessagePart.Document }) return message
        return withContext(Dispatchers.IO) {
            val outParts = mutableListOf<UIMessagePart>()
            for (part in message.parts) {
                if (part is UIMessagePart.Document) {
                    val textContent = readTextDocumentIfSupported(part)
                    if (textContent != null) {
                        outParts.add(
                            UIMessagePart.Text(
                                "<UploadFile name=\"${part.fileName}\">\n```\n$textContent\n```\n</UploadFile>",
                            ),
                        )
                    }
                }
                outParts.add(part)
            }
            message.copy(parts = outParts)
        }
    }

    private fun readTextDocumentIfSupported(doc: UIMessagePart.Document): String? {
        val file: File = fileUrlMapper.resolveManagedLocalFile(doc.url) ?: return null
        val mime = doc.mime.substringBefore(';').trim().lowercase()
        val ext = doc.fileName.substringAfterLast('.', "").lowercase()
        val isText = mime.startsWith("text/") ||
            mime == "application/json" ||
            mime == "application/xml" ||
            ext in TEXT_DOCUMENT_EXTENSIONS
        if (!isText) return null
        return runCatching {
            val bytes = file.inputStream().use { input ->
                val buf = ByteArray(MAX_DOCUMENT_INLINE_BYTES)
                val read = input.read(buf)
                if (read <= 0) ByteArray(0) else buf.copyOf(read)
            }
            val text = String(bytes, Charsets.UTF_8)
            if (file.length() > MAX_DOCUMENT_INLINE_BYTES) "$text\n...[truncated]" else text
        }.getOrNull()
    }

    private fun withStreamingAssistantNode(
        conversation: DesktopConversation,
        replyNodeId: Uuid,
        assistantMessage: UIMessage,
        appendAsCandidate: Boolean,
        updateAt: Long,
    ): DesktopConversation {
        val mutableNodes = conversation.messageNodes.toMutableList()
        val existingIdx = mutableNodes.indexOfFirst { it.id == replyNodeId }
        val nextReplyEpoch = if (existingIdx >= 0 && appendAsCandidate) {
            conversation.replyEpoch + 1
        } else {
            conversation.replyEpoch
        }
        if (existingIdx >= 0) {
            val target = mutableNodes[existingIdx]
            val nextMsgs = target.messages + assistantMessage
            mutableNodes[existingIdx] = target.copy(messages = nextMsgs, selectIndex = nextMsgs.lastIndex)
        } else {
            mutableNodes.add(
                DesktopMessageNode(
                    id = replyNodeId,
                    messages = listOf(assistantMessage),
                    selectIndex = 0,
                ),
            )
        }
        return conversation.copy(
            messageNodes = mutableNodes,
            updateAt = updateAt,
            replyEpoch = nextReplyEpoch,
        )
    }

    private fun replaceStreamingAssistantMessage(
        conversation: DesktopConversation,
        replyNodeId: Uuid,
        assistantMessage: UIMessage,
        updateAt: Long,
    ): DesktopConversation {
        val nodes = conversation.messageNodes
        val idx = nodes.indexOfFirst { it.id == replyNodeId }
        if (idx < 0) return conversation
        val target = nodes[idx]
        val msgIdx = target.messages.indexOfFirst { it.id == assistantMessage.id }
        val updatedMsgs = if (msgIdx >= 0) {
            target.messages.toMutableList().apply { set(msgIdx, assistantMessage) }
        } else {
            target.messages + assistantMessage
        }
        val updatedNode = target.copy(
            messages = updatedMsgs,
            selectIndex = if (msgIdx >= 0) msgIdx else updatedMsgs.lastIndex,
        )
        val updatedNodes = nodes.toMutableList().apply { set(idx, updatedNode) }
        return conversation.copy(messageNodes = updatedNodes, updateAt = updateAt)
    }

    private suspend fun maybeAutoTitleAfterReply(
        committed: DesktopConversation,
        reportedTitle: String?,
    ) {
        if (committed.title.isNotBlank()) return
        val settings = settingsStore.current
        if (!settings.preferences.enableAutoTitle) return

        val directTitle = reportedTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (directTitle != null) {
            val titled = conversationStore.updateTitle(committed.id, sanitizeGeneratedTitle(directTitle))
            refreshFromStore(committed.id, titled)
            return
        }
        triggerTitleGeneration(committed.id, force = false)
    }

    private suspend fun generateTitleInternal(conversationId: Uuid, force: Boolean) {
        val conversation = conversationStore.getConversation(conversationId) ?: return
        if (conversation.messageNodes.isEmpty()) return
        if (!force && conversation.title.isNotBlank()) return

        val settings = settingsStore.current
        val messages = conversation.currentMessages
        val fallback = fallbackTruncatedTitle(messages)

        val target = resolveTitleModel(settings, conversation.assistantId)
        val generated = if (target != null) {
            val (ownerProvider, model) = target
            val effectiveProvider = model.providerOverwrite ?: ownerProvider
            val provider = runCatching { providerManager.getProviderByType(effectiveProvider) }.getOrNull()
            if (provider != null) {
                val content = messages.takeLast(4).joinToString("\n\n") { it.summaryAsText(maxLength = 500) }
                val prompt = DEFAULT_TITLE_PROMPT
                    .replace("{locale}", Locale.getDefault().displayName.ifBlank { "Chinese" })
                    .replace("{content}", content)
                runCatching {
                    withTimeoutOrNull(TITLE_GENERATION_TIMEOUT_MS) {
                        provider.generateText(
                            providerSetting = effectiveProvider,
                            messages = listOf(UIMessage.user(prompt)),
                            params = TextGenerationParams(
                                model = model,
                                reasoningLevel = ReasoningLevel.OFF,
                                customHeaders = model.customHeaders,
                                customBody = model.customBodies,
                                sessionId = null,
                            ),
                        ).message.toText()
                    }
                }.getOrNull()?.let(::sanitizeGeneratedTitle)?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        } else {
            null
        }

        val finalTitle = generated ?: fallback ?: return
        // Re-check conversation hasn't been manually titled while generating
        val latest = conversationStore.getConversation(conversationId) ?: return
        if (!force && latest.title.isNotBlank()) return
        val updated = conversationStore.updateTitle(conversationId, finalTitle)
        refreshFromStore(conversationId, updated)
    }

    private fun resolveTitleModel(settings: DesktopSettings, assistantId: Uuid): Pair<ProviderSetting, Model>? {
        val candidateIds = listOfNotNull(
            settings.titleModelId,
            settings.fastModelId,
            settings.getAssistant(assistantId)?.chatModelId,
            settings.chatModelId,
        )
        for (modelId in candidateIds) {
            val pair = settings.findModelById(modelId)
            if (pair != null && pair.first.enabled && pair.second.type == ModelType.CHAT) {
                return pair
            }
        }
        return settings.resolveChatModel(assistantId)
    }

    private fun fallbackTruncatedTitle(messages: List<UIMessage>): String? {
        val firstUserText = messages.firstOrNull { it.role == MessageRole.USER }?.toText()?.trim()
            ?: messages.firstOrNull()?.toText()?.trim()
            ?: return null
        if (firstUserText.isEmpty()) return null
        val singleLine = firstUserText.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (singleLine.isEmpty()) return null
        return if (singleLine.length > 24) singleLine.take(24) else singleLine
    }

    private fun sanitizeGeneratedTitle(raw: String): String {
        val cleaned = raw
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .trim()
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?.trim('"', '\'', '“', '”', '《', '》', '`', '。', '.', '!', '！', '?', '？')
            .orEmpty()
        return cleaned.take(60)
    }

    private fun updateRetryStatusNotice(runtime: ConversationRuntime, status: String?) {
        runtime.errors.update { existing ->
            val withoutRetry = existing.filterNot { it.id == RETRY_STATUS_ERROR_ID }
            if (status.isNullOrBlank()) {
                withoutRetry
            } else {
                withoutRetry + DesktopChatError(
                    id = RETRY_STATUS_ERROR_ID,
                    conversationId = runtime.conversationId,
                    message = status,
                    title = null,
                    timestamp = nowMillis(),
                    affectsReply = false,
                )
            }
        }
    }

    private fun recordFailureError(
        runtime: ConversationRuntime,
        message: String,
        title: String? = null,
        errorCode: String? = null,
    ) {
        val err = DesktopChatError(
            conversationId = runtime.conversationId,
            message = message,
            title = title,
            errorCode = errorCode,
            timestamp = nowMillis(),
            affectsReply = true,
        )
        runtime.errors.update { list -> list.filterNot { it.id == RETRY_STATUS_ERROR_ID } + err }
        runtime.transientErrors.tryEmit(err)
    }

    private fun markGenerating(conversationId: Uuid, assistantId: Uuid, generating: Boolean) {
        val changed = if (generating) {
            var added = false
            _generatingConversationIds.update { set ->
                if (conversationId in set) set else {
                    added = true
                    set + conversationId
                }
            }
            added
        } else {
            var removed = false
            _generatingConversationIds.update { set ->
                if (conversationId !in set) set else {
                    removed = true
                    set - conversationId
                }
            }
            removed
        }
        if (changed) {
            _generationListEvents.tryEmit(assistantId)
        }
    }

    private suspend fun stopActiveJobLocked(runtime: ConversationRuntime) {
        val prev = runtime.activeJob
        if (prev != null && prev.isActive) {
            withTimeoutOrNull(5_000L) { prev.cancelAndJoin() }
        }
    }

    private fun recordReceipt(conversationId: Uuid, operationId: Uuid, phase: String, messageId: Uuid? = null) {
        if (sendReceipts.size >= MAX_SEND_RECEIPTS) {
            val oldest = sendReceipts.entries.minByOrNull { it.value.timestamp }?.key
            if (oldest != null) sendReceipts.remove(oldest)
        }
        sendReceipts[conversationId to operationId] = SendReceiptEntry(
            phase = phase,
            timestamp = nowMillis(),
            messageId = messageId,
        )
    }

    private fun verifyReplyPath(
        conversation: DesktopConversation,
        expectedReplyEpoch: Long?,
        expectedPathStamp: String?,
    ) {
        if (expectedReplyEpoch != null && expectedReplyEpoch != conversation.replyEpoch) {
            historyChanged()
        }
        if (expectedPathStamp != null && expectedPathStamp != conversation.pathStamp) {
            historyChanged()
        }
    }

    private fun historyChanged(): Nothing =
        throw CodedApiException(HttpStatusCode.Conflict, "HISTORY_EDIT_CHANGED", "Message version changed")
}

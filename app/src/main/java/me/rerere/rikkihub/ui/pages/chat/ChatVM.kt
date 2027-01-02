package me.rerere.rikkihub.ui.pages.chat

import me.rerere.rikkihub.ui.components.ai.LongTextRun
import me.rerere.rikkihub.ui.components.ui.workspaceErrorResource
import me.rerere.rikkihub.data.ai.longTextKey
import kotlinx.coroutines.flow.onCompletion
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.service.ChatRequestRecovery
import me.rerere.rikkihub.data.ai.polish.PromptPolishHandler

import me.rerere.rikkihub.ui.hooks.assistantSwitchTarget
import me.rerere.rikkihub.ui.hooks.readBooleanPreference
import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteFullException
import android.util.Log
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.analytics.FirebaseAnalytics
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.ai.claudelife.CacheWarmStatus
import me.rerere.ai.provider.Model
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.board.CompanionRevision
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.withAssistantModel
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.SettingsWriteFailure
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.saveUploadFromUri
import me.rerere.rikkihub.service.MissingAgyFile
import me.rerere.rikkihub.data.ai.tools.decisionId
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.NodeFavoriteTarget
import me.rerere.rikkihub.data.model.ReplyPoint
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.model.isLockedToEmptyWorkspace
import me.rerere.rikkihub.data.model.isWorkspaceLocked
import me.rerere.rikkihub.data.model.isWorkspaceSelectionCorrupted
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.ai.tavern.ActiveCharacter
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FavoriteRepository
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.AttachedSendState
import me.rerere.rikkihub.service.HistoryChoice
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.HistoryRef
import me.rerere.rikkihub.service.MessageQueue
import me.rerere.rikkihub.service.QueuedMessage
import me.rerere.rikkihub.service.TurnOutcome
import me.rerere.rikkihub.service.WorkspaceTarget
import me.rerere.rikkihub.ui.pages.chat.ChatDraft.PendingSend.Unconfirmed
import me.rerere.rikkihub.service.workspaceTarget
import me.rerere.rikkihub.ui.hooks.WorkspaceSelection
import me.rerere.rikkihub.web.dto.ConversationMetadataPatch
import me.rerere.rikkihub.web.routes.sendPhase
import me.rerere.rikkihub.service.affectedByEdit
import me.rerere.rikkihub.service.agyQuestion
import me.rerere.rikkihub.service.agyRevisionText
import me.rerere.rikkihub.service.agyEditableTextSlots
import me.rerere.rikkihub.service.agyFileUrl
import me.rerere.rikkihub.service.forkPrefixStamps
import me.rerere.rikkihub.service.agyBodyParts
import me.rerere.rikkihub.service.canEditAgyMessage
import me.rerere.rikkihub.service.isAgyLocalCommand
import me.rerere.rikkihub.service.BUSY_REASON_COMPRESSING
import me.rerere.rikkihub.service.CompressOrigin
import me.rerere.rikkihub.service.CompressErrorCodes
import me.rerere.rikkihub.service.CompressRejectedException
import me.rerere.rikkihub.service.CompressRequest
import me.rerere.rikkihub.service.CompressState
import me.rerere.rikkihub.service.CompressSuggestion
import me.rerere.rikkihub.service.cliSummaryRange
import me.rerere.rikkihub.data.ai.ConversationCompressionOverride
import me.rerere.rikkihub.data.mutation.ConversationBusyException
import me.rerere.rikkihub.ui.hooks.writeStringPreference
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.withCliDefault
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliInput
import java.io.IOException
import java.util.Locale
import kotlin.uuid.Uuid

private const val TAG = "ChatVM"

class ChatVM internal constructor(
    id: String,
    internal val drafts: ChatDraftStore,
    /** 新会话要聊的角色；会话已经存在时不起作用。 */
    private val characterId: Uuid? = null,
    /** 新会话指定的助手（路由透传，仅新建及进程恢复兜底用）。 */
    private val routeAssistantId: Uuid? = null,
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val chatService: ChatService,
    private val analytics: FirebaseAnalytics,
    private val filesManager: FilesManager,
    private val favoriteRepository: FavoriteRepository,
    private val promptPolishHandler: PromptPolishHandler,
    private val characterRepository: CharacterRepository,
) : ViewModel() {
    private val _conversationId: Uuid = Uuid.parse(id)
    val conversation: StateFlow<Conversation> = chatService.getConversationFlow(_conversationId)
    val contextDisplay: StateFlow<me.rerere.rikkihub.data.freehand.ContextDisplay> =
        chatService.getContextDisplayFlow(_conversationId)
    var chatListInitialized by mutableStateOf(false) // 聊天列表是否已经滚动到底部
    internal var lastMainAnchor: String? = null

    private var currentDraft by mutableStateOf<ChatDraft?>(null)
    private var localSelection: Uuid? = null
    internal val ready get() = currentDraft != null
    internal val draft get() = currentDraft!!
    internal var showingCompanion = false
    internal var argumentsConsumed = false
    val inputState get() = draft.activeInput
    internal val materialDraft get() = draft.material

    private val _promptPolishErrors = MutableSharedFlow<Throwable>(extraBufferCapacity = 4)
    val promptPolishErrors: SharedFlow<Throwable> = _promptPolishErrors.asSharedFlow()

    internal sealed interface LocalScrollIntent {
        val visitToken: Long
        val seq: Int
        val conversationId: Uuid
        val assistantId: Uuid
        val generation: Long
        val operationId: Uuid

        data class Send(
            override val visitToken: Long,
            override val seq: Int,
            override val conversationId: Uuid,
            override val assistantId: Uuid,
            override val generation: Long,
            override val operationId: Uuid,
            val replyPathKey: String,
            val replyEpoch: Long,
            val selectedBranch: String,
            val admitted: Boolean = false,
            val expectedMessageId: Uuid? = null,
            val expectedQueueRunId: Uuid? = null,
        ) : LocalScrollIntent

        data class Regenerate(
            override val visitToken: Long,
            override val seq: Int,
            override val conversationId: Uuid,
            override val assistantId: Uuid,
            override val generation: Long,
            override val operationId: Uuid,
            val userNodeId: Uuid,
            val originalUserMessageId: Uuid,
            val originalAnswerNodeId: Uuid?,
            val isTailTurnAtInitiation: Boolean,
            val allowUserReplacement: Boolean = false,
            val prefixNodeIds: List<Uuid> = emptyList(),
        ) : LocalScrollIntent
    }

    internal data class ActiveRegenHandover(
        val intent: LocalScrollIntent.Regenerate,
        val userMessageId: Uuid = intent.originalUserMessageId,
        val answerMessageId: Uuid? = null,
        val sourceMainAnchor: String? = null,
        val originalAnswerMessageId: Uuid? = null,
        val originalAnswerMessageIds: Set<Uuid> = emptySet(),
        val directAnchor: Boolean = false,
        val userTakenOver: Boolean = false,
    )

    private var nextPageVisitToken = 0L
    @Volatile
    private var activePageVisitToken = 0L
    private val _activeVisitToken = MutableStateFlow(0L)
    private var nextLocalScrollSeq = 0
    private val _localScrollIntent = MutableStateFlow<LocalScrollIntent?>(null)
    internal val localScrollIntent: StateFlow<LocalScrollIntent?> = _localScrollIntent.asStateFlow()
    internal val turnOutcomes: StateFlow<Map<Uuid, TurnOutcome>> = chatService.getTurnOutcomesFlow(_conversationId)
    internal var activeRegenHandover by mutableStateOf<ActiveRegenHandover?>(null)
        private set

    internal fun beginPageVisit(): Long {
        val token = ++nextPageVisitToken
        activePageVisitToken = token
        _activeVisitToken.value = token
        _localScrollIntent.value = null
        activeRegenHandover = null
        return token
    }

    internal fun currentPageVisitToken(): Long = activePageVisitToken

    internal fun endPageVisit(token: Long) {
        if (activePageVisitToken == token) {
            activePageVisitToken = 0L
            _activeVisitToken.value = 0L
        }
        val current = _localScrollIntent.value
        if (current != null && current.visitToken == token) {
            _localScrollIntent.value = null
        }
        if (activeRegenHandover?.intent?.visitToken == token) {
            activeRegenHandover = null
        }
    }

    internal fun beginDirectRegenerateHandover(
        intent: LocalScrollIntent.Regenerate,
        sourceMainAnchor: String,
        originalAnswerMessageId: Uuid,
        originalAnswerMessageIds: Set<Uuid>,
    ): Boolean {
        if (intent.visitToken == 0L || intent.visitToken != activePageVisitToken) return false
        val currentIntent = _localScrollIntent.value
        if (currentIntent != null && currentIntent.visitToken == intent.visitToken && currentIntent.seq > intent.seq) {
            return false
        }
        val currentHandover = activeRegenHandover
        if (currentHandover != null && currentHandover.intent.visitToken == intent.visitToken &&
            currentHandover.intent.seq > intent.seq
        ) {
            return false
        }
        _localScrollIntent.value = null
        activeRegenHandover = ActiveRegenHandover(
            intent = intent,
            userMessageId = intent.originalUserMessageId,
            answerMessageId = null,
            sourceMainAnchor = sourceMainAnchor,
            originalAnswerMessageId = originalAnswerMessageId,
            originalAnswerMessageIds = originalAnswerMessageIds,
            directAnchor = true,
            userTakenOver = false,
        )
        return true
    }

    internal fun recordConsumedRegenerate(
        intent: LocalScrollIntent.Regenerate,
        published: TurnOutcome.Published,
        sourceMainAnchor: String? = null,
    ) {
        if (intent.visitToken == 0L || intent.visitToken != activePageVisitToken) return
        activeRegenHandover = ActiveRegenHandover(
            intent = intent,
            userMessageId = published.userMessageId,
            answerMessageId = published.answerMessageId,
            sourceMainAnchor = sourceMainAnchor,
            directAnchor = false,
            userTakenOver = false,
        )
    }

    internal fun markRegenerateHandoverTakenOver(visitToken: Long) {
        val current = activeRegenHandover ?: return
        if (current.intent.visitToken == visitToken && !current.userTakenOver) {
            activeRegenHandover = current.copy(userTakenOver = true)
        }
    }

    internal fun clearRegenerateHandover(operationId: Uuid? = null) {
        val current = activeRegenHandover ?: return
        if (operationId != null && current.intent.operationId != operationId) return
        activeRegenHandover = null
    }

    internal suspend fun lookupReplyPoint(operationId: Uuid): ReplyPoint? =
        conversationRepo.replyPoint(_conversationId, operationId)

    internal fun invalidateLocalScrollIntent(
        visitToken: Long? = null,
        seq: Int? = null,
        operationId: Uuid? = null,
    ) {
        val current = _localScrollIntent.value ?: return
        if (visitToken != null && current.visitToken != visitToken) return
        if (seq != null && current.seq != seq) return
        if (operationId != null && current.operationId != operationId) return
        _localScrollIntent.value = null
    }

    private fun registerLocalScrollIntent(intent: LocalScrollIntent): Boolean {
        if (intent.visitToken == 0L || intent.visitToken != activePageVisitToken) return false
        val current = _localScrollIntent.value
        if (current != null && current.visitToken == intent.visitToken && current.seq > intent.seq) {
            return false
        }
        val currentHandover = activeRegenHandover
        if (currentHandover != null && currentHandover.intent.visitToken == intent.visitToken &&
            currentHandover.intent.seq > intent.seq
        ) {
            return false
        }
        _localScrollIntent.value = intent
        if (currentHandover != null && currentHandover.intent.visitToken == intent.visitToken) {
            activeRegenHandover = null
        }
        return true
    }

    private fun markSendIntentAdmitted(
        visitToken: Long,
        seq: Int,
        operationId: Uuid,
        messageId: Uuid?,
        queueRunId: Uuid?,
    ) {
        val current = _localScrollIntent.value as? LocalScrollIntent.Send ?: return
        if (current.visitToken != visitToken || current.seq != seq || current.operationId != operationId) return
        _localScrollIntent.value = current.copy(
            admitted = true,
            expectedMessageId = messageId ?: current.expectedMessageId,
            expectedQueueRunId = queueRunId ?: current.expectedQueueRunId,
        )
    }

    private fun updateSendIntentQueueRunId(operationId: Uuid, newQueueRunId: Uuid) {
        val current = _localScrollIntent.value as? LocalScrollIntent.Send ?: return
        if (current.operationId != operationId) return
        if (current.visitToken != activePageVisitToken) return
        _localScrollIntent.value = current.copy(expectedQueueRunId = newQueueRunId)
    }

    private fun buildRegenerateIntent(
        source: Conversation,
        message: UIMessage,
        operationId: Uuid,
        visitToken: Long,
        allowUserReplacement: Boolean,
    ): LocalScrollIntent.Regenerate? {
        if (visitToken == 0L || visitToken != activePageVisitToken) return null
        val visible = source.messageNodes.filterNot { it.currentMessage.isNoticeOnly() }
        val userNode = if (source.cliSession?.agentId == CliAgent.AGY) {
            source.agyQuestion(message)?.let { question ->
                visible.firstOrNull { it.currentMessage.id == question.id }
            }
        } else {
            findTurnUserNode(visible, message.id)
        } ?: return null
        val userIdx = visible.indexOfFirst { it.id == userNode.id }
        if (userIdx < 0) return null
        val directReply = visible.drop(userIdx + 1).firstOrNull { node ->
            source.cliSession?.agentId != CliAgent.AGY || !source.isAgyLocalCommand(node.currentMessage.id)
        }?.takeIf { it.role == MessageRole.ASSISTANT && !it.currentMessage.isContextCheckpoint }
        val hasFollowingUser = visible.drop(userIdx + 1).any { node ->
            node.isAnchorableUserNode() &&
                (source.cliSession?.agentId != CliAgent.AGY || !source.isAgyLocalCommand(node.currentMessage.id))
        }
        return LocalScrollIntent.Regenerate(
            visitToken = visitToken,
            seq = ++nextLocalScrollSeq,
            conversationId = source.id,
            assistantId = source.assistantId,
            generation = source.generation,
            operationId = operationId,
            userNodeId = userNode.id,
            originalUserMessageId = userNode.currentMessage.id,
            originalAnswerNodeId = directReply?.id,
            isTailTurnAtInitiation = !hasFollowingUser,
            allowUserReplacement = allowUserReplacement,
            prefixNodeIds = visible.take(userIdx + 1).map { it.id },
        )
    }

    /** 输入框润色：用设置里的润色模型改写输入框文字（只是文字部分），可撤销。 */
    lateinit var promptPolisher: ChatInputPolisher
        private set

    internal var polishWork by mutableStateOf<LongTextRun?>(null)
        private set

    internal var polishInputDelivery by mutableStateOf<me.rerere.rikkihub.data.ai.LongTextInputDelivery?>(null)
        private set

    internal fun clearPolishInputDelivery() {
        polishInputDelivery = null
    }

    private fun polisherFor(inputState: ChatInputState) = ChatInputPolisher(
        scope = viewModelScope,
        polish = { text ->
            val current = settingsStore.settingsFlow.value
            val work = LongTextRun(longTextKey("polish", _conversationId))
            polishInputDelivery = null
            polishWork = work
            promptPolishHandler.polish(
                settings = current,
                input = text,
                context = conversation.value.currentMessages,
                conversationId = _conversationId,
                task = work.task,
            ).onCompletion {
                if (polishWork === work) {
                    polishInputDelivery = work.progress?.inputDelivery
                    polishWork = null
                }
            }
        },
        read = { inputState.textContent.text.toString() },
        write = { inputState.textContent.setTextAndPlaceCursorAtEnd(it) },
        onError = { _promptPolishErrors.tryEmit(it) },
    )

    val voiceSession = VoiceSessionController(viewModelScope, context::getString) { text ->
        val target = checkNotNull(this) { context.getString(R.string.workspace_send_changed) }
        try {
            if (WorkspaceSelection.pendingFor(target, _conversationId) != null) throw MutationConflictException("WORKSPACE_CHANGED")
            chatService.enqueueVoiceMessage(_conversationId, text, expectedWorkspace = target)
        } catch (e: MutationConflictException) {
            val original = ChatInputState.Draft(text, text.length, text.length, false, emptyList(), emptyMap())
            val owner = draft
            if (owner.owner.assistant == target.assistantId && owner.owner.generation == target.generation) {
                owner.recover(ChatDraft.PendingSend(Uuid.random(), original, true, target, null, target.workspaceId, owner.owner.branch ?: target.branch))
                drafts.save(conversation.value, owner)
            }
            throw IllegalStateException(context.getString(R.string.agy_queue_target_changed), e)
        }
    }

    // 异步任务 (从ChatService获取，响应式)
    val conversationJob: StateFlow<Job?> =
        chatService
            .getGenerationJobStateFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val processingStatus: StateFlow<String?> =
        chatService
            .getProcessingStatusFlow(_conversationId)

    val replyMessageId: StateFlow<Uuid?> =
        chatService
            .getReplyMessageIdFlow(_conversationId)

    /** 缓存保活状态：输入框提示区域显示。 */
    val cacheWarmStatus: StateFlow<CacheWarmStatus> = chatService
        .observeCacheWarmStatus(_conversationId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CacheWarmStatus.Inactive())

    /** 与 [CacheWarmStatus.Scheduled.nextWarmAtMs] 同一单调时钟。 */
    fun cacheWarmNowMs(): Long = chatService.cacheWarmNowMs()

    /** 加号抽屉开关：只切换全局缓存保活启停，走定向更新避免整包覆盖竞态。 */
    fun setCacheKeepAliveEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.tryUpdate { settings ->
                settings.copy(cacheKeepAliveConfig = settings.cacheKeepAliveConfig.copy(enabled = enabled))
            }
        }
    }

    /** 加号抽屉开关：去八股总开关（所有助手、所有会话），只改这一个字段。 */
    fun setQubaguEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.tryUpdate { settings -> settings.copy(qubagu = settings.qubagu.copy(enabled = enabled)) }
        }
    }

    val conversationJobs = chatService
        .getConversationJobs()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    init {
        // 添加对话引用
        chatService.addConversationReference(_conversationId)

        viewModelScope.launch {
            val requested = drafts.requestedAssistant?.takeIf { it.first == _conversationId }
            if (requested != null) drafts.requestedAssistant = null
            val preferredAssistant = requested?.second ?: routeAssistantId
            val unsent = drafts.prepare(_conversationId)?.takeIf { saved ->
                (requested == null || requested.second == saved.assistantId) &&
                    settingsStore.settingsSnapshot().getAssistantById(saved.assistantId) != null
            }
            chatService.prepareChat(_conversationId, characterId, preferredAssistant, unsent)
            conversation.map { it.draftOwner }.distinctUntilChanged().collectLatest {
                val prior = currentDraft
                val editing = prior?.activeInput
                if (editing?.savingHistoryEdit == true) snapshotFlow { editing.savingHistoryEdit }.first { !it }
                val chat = conversation.value
                if (prior != null) {
                    prior.nextHistory = null
                    review = null
                    pendingAttachedSendChoice = null
                    openingHistory?.cancel()
                    promptPolisher.cancel()
                    voiceSession.stop()
                }
                val next = if (prior != null && prior.owner.chat == chat.draftOwner.chat) {
                    if (localSelection?.let { target -> chat.getMessageNodeByMessageId(target)?.currentMessage?.id == target } != true) {
                        prior.holdEdit()
                    }
                    localSelection = null
                    drafts.select(chat, prior)
                    drafts.save(chat, prior)
                    prior
                } else {
                    if (prior != null) drafts.release(chat, prior, showingCompanion)
                    drafts.acquire(chat).also { showingCompanion = drafts.showingCompanion(chat) }
                }
                promptPolisher = polisherFor(next.main)
                currentDraft = next
                snapshotFlow { next.snapshot(null) }.collectLatest { value ->
                    if (value != null) delay(250)
                    drafts.save(conversation.value, next)
                }
            }
        }
    }

    internal suspend fun activate() {
        val target = conversation.value.assistantId
        val activation = currentCoroutineContext()
        context.writeStringPreference("lastConversationId", _conversationId.toString())
        if (settingsStore.settingsFlow.value.assistantId != target) {
            settingsStore.tryUpdate { current ->
                if (activation.isActive && conversation.value.assistantId == target &&
                    current.getAssistantById(target)?.enabled == true
                ) {
                    current.copy(assistantId = target)
                } else current
            }
        }
    }

    override fun onCleared() {
        voiceSession.stop()
        currentDraft?.let {
            promptPolisher.cancel()
            drafts.release(conversation.value, it, showingCompanion)
        }
        super.onCleared()
        // 移除对话引用
        chatService.removeConversationReference(_conversationId)
    }

    // 用户设置
    val settings: StateFlow<Settings> =
        settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    /** 这个会话聊的角色（含生效的角色书、卡内正则是否放行）；角色或设置变了就重新解析。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activeCharacter: StateFlow<ActiveCharacter?> = combine(
        conversation.map { it.characterId }.distinctUntilChanged(),
        settingsStore.settingsFlow,
        characterRepository.observeSummaries(),
    ) { id, s, _ -> id to s }
        .mapLatest { (id, s) -> ActiveCharacter.resolve(characterRepository, s, id) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val owner = conversation.map { it.assistantId to (it.cliSession != null) }.distinctUntilChanged()
    val enableWebSearch = combine(settings, owner) { current, (assistantId, _) ->
        (current.getAssistantById(assistantId) ?: current.getCurrentAssistant()).enableWebSearch
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val currentChatModel = combine(settings, owner, chatService.observeModelOverride(_conversationId)) {
        current, (assistantId, cli), override ->
        val assistant = current.getAssistantById(assistantId) ?: current.getCurrentAssistant()
        current.findModelById(override.takeUnless { cli } ?: assistant.chatModelId ?: current.chatModelId)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val cliEffort = combine(settings, owner, chatService.observeModelOverride(_conversationId), chatService.chatModelChanges) {
        current, (assistantId, cli), override, _ ->
        if (!cli && override != null) chatService.overrideEffort(_conversationId)
        else current.chatEffort(current.getAssistantById(assistantId) ?: current.getCurrentAssistant())
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val pureText = combine(currentChatModel, chatService.chatModelChanges) { model, _ ->
        model != null && model.id == chatService.pureTextModel(_conversationId)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val refineProgress = chatService.getQubaguProgressFlow(_conversationId)
    fun skipRefine() { chatService.skipActiveQubaguRefine(_conversationId) }

    private fun retryTargetCurrent(target: WorkspaceTarget): Boolean {
        if (WorkspaceSelection.pendingFor(target, _conversationId) != null) {
            reportWorkspaceFailure(IllegalStateException(context.getString(R.string.workspace_binding_busy)))
            return false
        }
        return try {
            chatService.requireWorkspace(conversation.value, settingsStore.settingsFlow.value, target)
            true
        } catch (e: MutationConflictException) {
            reportWorkspaceFailure(e)
            false
        }
    }

    fun retryRequest(error: ChatError, recovery: ChatRequestRecovery, target: WorkspaceTarget) {
        if (!retryTargetCurrent(target)) return
        if (recovery.pureTextWithoutTools) chatService.setPureTextWithoutTools(_conversationId, currentChatModel.value?.id)
        val anchor = conversation.value.currentMessages.lastOrNull {
            it.role == MessageRole.USER && !it.isContextCheckpoint && !it.isNoticeOnly() &&
                (error.retryAnchor == null || it.id == error.retryAnchor)
        }
        val pendingAttached = anchor?.let { msg ->
            attachedSend.value?.takeIf { it.messageId == msg.id }
        }
        if (pendingAttached != null && pendingAttached.canContinueWithConfirm) {
            continueAttachedSend(pendingAttached, target, recovery)
            return
        }
        runUnlessCompressing { chatService.retryChatRequest(error, recovery) }
    }

    // 错误状态
    val errors: StateFlow<List<ChatError>> = chatService.errors

    fun dismissError(id: Uuid) = chatService.dismissError(id)

    fun clearAllErrors() = chatService.clearAllErrors()

    val messageQueue = chatService.getMessageQueueFlow(_conversationId)

    val attachedSend = chatService.getAttachedSendFlow(_conversationId)

    internal data class BlockedSend(
        val messageId: Uuid, val parts: List<UIMessagePart>, val answer: Boolean, val target: WorkspaceTarget,
        val runId: Uuid?,
    )

    internal var pendingAttachedSendChoice by mutableStateOf<BlockedSend?>(null)
        private set

    internal var review by mutableStateOf<WorkspaceReview?>(null)

    private fun waitingForHistory(): WorkspaceReview? {
        attachedSend.value?.takeIf { it.holdReason == "HISTORY_CHOICE" }?.let {
            return WorkspaceReview.Attached(it, recovery = null)
        }
        messageQueue.value.messages.firstOrNull { it.holdReason == "HISTORY_CHOICE" }?.let {
            return WorkspaceReview.Queued(it)
        }
        return draft.pending.firstOrNull { it.historyDecision != null }?.let { WorkspaceReview.Pending(it) }
    }

    internal fun openHistoryReview() {
        review = waitingForHistory() ?: WorkspaceReview.Next
    }

    internal fun dismissAttachedSendChoice() {
        pendingAttachedSendChoice = null
    }

    internal fun continueAttachedSend(
        state: AttachedSendState, target: WorkspaceTarget, recovery: ChatRequestRecovery? = null,
    ) {
        if (state.targetChanged || state.holdReason != null || WorkspaceSelection.pendingFor(target, _conversationId) != null) {
            review = WorkspaceReview.Attached(state, recovery)
            return
        }
        drafts.appScope.launch {
            try {
                chatService.continueAttachedSend(
                    conversationId = _conversationId, messageId = state.messageId,
                    siwcPermit = chatService.chatPlanPermit(currentChatModel.value), recovery = recovery,
                    expectedRunId = state.runId, expectedWorkspace = target,
                )
            } catch (e: ChatService.AttachedSendNeedsConfirmationException) {
                attachedSend.value?.takeIf { it.messageId == state.messageId }?.let {
                    review = WorkspaceReview.Attached(it, recovery)
                } ?: reportMessageChangeFailure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportWorkspaceFailure(e)
            }
        }
    }

    internal fun isReviewCurrent(item: WorkspaceReview): Boolean = when (item) {
        WorkspaceReview.Next -> waitingForHistory() == null
        is WorkspaceReview.Attached -> attachedSend.value?.let {
            it.messageId == item.state.messageId && it.runId == item.state.runId
        } == true
        is WorkspaceReview.Queued -> messageQueue.value.messages.any {
            it.id == item.message.id && it.queueRunId == item.message.queueRunId && !it.isEditing && it.holdReason != null
        }
        is WorkspaceReview.Pending -> item.send in draft.pending && item.send.historyDecision?.isActive == true
    }

    internal suspend fun confirmReview(item: WorkspaceReview, target: WorkspaceTarget, choice: HistoryChoice?) {
        if (!isReviewCurrent(item)) throw MutationConflictException("CONTEXT_CHANGED")
        when (item) {
            WorkspaceReview.Next -> {
                chatService.requireWorkspace(conversation.value, settingsStore.settingsFlow.value, target)
                draft.nextHistory = target to requireNotNull(choice)
                drafts.save(conversation.value, draft)
            }
            is WorkspaceReview.Pending -> {
                if (item.send.resolved != target || item.send.historyDecision?.complete(choice) != true) {
                    throw MutationConflictException("WORKSPACE_CHANGED")
                }
            }
            is WorkspaceReview.Queued -> {
                val newRunId = chatService.continueQueuedSend(
                    conversationId = _conversationId, messageId = item.message.id,
                    expectedRunId = item.message.queueRunId, expectedWorkspace = target, historyChoice = choice,
                    siwcPermit = chatService.chatPlanPermit(currentChatModel.value),
                )
                updateSendIntentQueueRunId(item.message.operation, newRunId)
            }
            is WorkspaceReview.Attached -> chatService.continueAttachedSend(
                conversationId = _conversationId, messageId = item.state.messageId, confirmChanged = true,
                siwcPermit = chatService.chatPlanPermit(currentChatModel.value), recovery = item.recovery,
                expectedRunId = item.state.runId, expectedWorkspace = target, historyChoice = choice,
            )
        }
    }

    internal fun cancelAttachedSend(state: AttachedSendState) {
        if (pendingAttachedSendChoice?.messageId == state.messageId) pendingAttachedSendChoice = null
        drafts.appScope.launch {
            try {
                if (!chatService.cancelAttachedSend(_conversationId, state.messageId, expectedRunId = state.runId)) {
                    reportWorkspaceFailure(IllegalStateException(context.getString(R.string.workspace_send_check)))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportWorkspaceFailure(e)
            }
        }
    }

    internal fun removeQueuedMessage(message: QueuedMessage) {
        val current = currentDraft ?: return
        val chat = conversation.value
        if (current.owner != chat.draftOwner) return
        val text = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        val original = ChatInputState.Draft(
            text, text.length, text.length, message.containsQuote,
            message.parts.filterNot { it is UIMessagePart.Text }, emptyMap(),
        )
        val target = message.workspace ?: chat.workspaceTarget(settings.value) ?: return
        val backup = ChatDraft.PendingSend(message.webOperation ?: message.id, original, message.answer, target, null, target.workspaceId, chat.replyPathKey)
        invalidateLocalScrollIntent(operationId = message.operation)
        current.pending.firstOrNull { it.id == backup.id }?.let {
            if (!it.cancelling) cancelPending(it, message.queueRunId)
            return
        }
        backup.submitting = true
        backup.cancelling = true
        current.pending += backup
        drafts.appScope.launch {
            var removed = false
            try {
                if (drafts.save(chat, current)?.await() != true) return@launch
                val withdraw = chatService.withdrawQueuedMessage(
                    _conversationId, message.id, recover = true, expectedRunId = message.queueRunId,
                )
                when (withdraw.status) {
                    ChatService.QueuedWithdrawStatus.WITHDRAWN -> {
                        removed = true
                        chatService.awaitQueueWrite(_conversationId)
                        val phase = conversationRepo.sendPhase(_conversationId, backup.id)
                        if (phase == "CANCELLED" || phase == null && message.webOperation == null) {
                            current.withdrawn[message.id] = original
                        } else {
                            backup.unconfirmed = Unconfirmed.CANCELLATION
                        }
                    }
                    ChatService.QueuedWithdrawStatus.PENDING_VERIFY_CONFLICT -> {
                        backup.unconfirmed = Unconfirmed.CANCELLATION
                        reportWorkspaceFailure(IllegalStateException(context.getString(R.string.cli_history_status_uncertain)))
                    }
                    ChatService.QueuedWithdrawStatus.ALREADY_COMMITTED -> {
                        reportWorkspaceFailure(IllegalStateException(context.getString(R.string.workspace_send_check)))
                    }
                    ChatService.QueuedWithdrawStatus.STALE_RUN_ID -> {
                        throw MutationConflictException("ATTACHED_SEND_STALE")
                    }
                    ChatService.QueuedWithdrawStatus.NOT_FOUND -> {
                        chatService.awaitQueueWrite(_conversationId)
                        val phase = conversationRepo.sendPhase(_conversationId, backup.id)
                        if (phase == "CANCELLED") {
                            current.withdrawn[message.id] = original
                        } else {
                            throw MutationConflictException("ATTACHED_SEND_STALE")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (removed) backup.unconfirmed = Unconfirmed.CANCELLATION else reportWorkspaceFailure(e)
            } finally {
                backup.cancelling = false
                if (backup.unconfirmed == null) current.pending.remove(backup)
                drafts.save(conversation.value, current)
            }
        }
    }

    fun beginEditQueuedMessage(id: Uuid) = chatService.beginEditQueuedMessage(_conversationId, id)

    fun finishEditQueuedMessage(id: Uuid, parts: List<UIMessagePart>?) {
        val opId = messageQueue.value.messages.firstOrNull { it.id == id }?.operation ?: id
        val result = chatService.finishEditQueuedMessageChecked(
            _conversationId, id, parts, chatService.chatPlanPermit(currentChatModel.value),
        )
        if (result is MessageQueue.FinishEditResult.Applied && result.updatedQueueRunId != null) {
            updateSendIntentQueueRunId(opId, result.updatedQueueRunId)
        }
    }

    fun resumeMessageQueue() = chatService.resumeMessageQueue(_conversationId, personalChat = true)

    // 生成完成
    val generationDoneFlow: SharedFlow<Uuid> = chatService.generationDoneFlow

    // MCP管理器
    val mcpManager = chatService.mcpManager

    internal suspend fun targetForAssistant(assistantId: Uuid): Uuid =
        assistantSwitchTarget(context::readBooleanPreference) {
            conversationRepo.getFirstConversationIdOfAssistant(assistantId)
        }

    suspend fun switchAssistant(assistantId: Uuid): Uuid? {
        val target = targetForAssistant(assistantId)
        val written = settingsStore.tryUpdate { latest ->
            if (latest.assistants.any { it.id == assistantId }) latest.copy(assistantId = assistantId)
            else latest
        }
        return target.takeIf { written && settingsStore.settingsFlow.value.assistantId == assistantId }
    }

    // 更新设置：在最新的设置上修改，不整份写回界面手里的快照
    fun updateSettings(transform: (Settings) -> Settings): Job {
        return viewModelScope.launch {
            var change: Pair<Settings, Settings>? = null
            val written = settingsStore.tryUpdate { latest -> transform(latest).also { change = latest to it } }
            // 检查用户头像是否有变化，如果有则删除旧头像（写入成功后才删）
            change?.takeIf { written }?.let { (oldSettings, newSettings) -> checkUserAvatarDelete(oldSettings, newSettings) }
        }
    }

    // 检查用户头像删除
    private fun checkUserAvatarDelete(oldSettings: Settings, newSettings: Settings) {
        val oldAvatar = oldSettings.displaySetting.userAvatar
        val newAvatar = newSettings.displaySetting.userAvatar

        if (oldAvatar is Avatar.Image && oldAvatar != newAvatar) {
            filesManager.deleteChatFiles(listOf(oldAvatar.url.toUri()))
        }
    }

    // 新会话开始前归入抽屉里选中的文件夹
    suspend fun updateDraftFolder(folderId: Uuid?, preserveExisting: Boolean = false) {
        chatService.updateDraftConversationFolder(_conversationId, folderId, preserveExisting)
    }

    // 设置聊天模型
    fun setChatModel(assistant: Assistant, model: Model, effort: String? = null, retry: Pair<ChatError, WorkspaceTarget>? = null) {
        if (model.id != currentChatModel.value?.id) chatService.setPureTextWithoutTools(_conversationId, null)
        if (chatService.assistiveModelOverrideId(_conversationId) != null && conversation.value.cliSession == null) {
            chatService.rebindAssistiveModel(_conversationId, model.id, effort)
            if (retry != null) retryRequest(retry.first, ChatRequestRecovery(), retry.second)
        } else viewModelScope.launch {
            val saved = settingsStore.tryUpdate { it.withAssistantModel(assistant.id, model.id, effort) }
            if (saved && retry != null) retryRequest(retry.first, ChatRequestRecovery(), retry.second)
        }
    }

    internal fun workspaceView(chat: Conversation, settings: Settings) = chatService.workspaceView(chat, settings)

    internal fun historyStatus(chat: Conversation) = chatService.historyStatus(chat)

    private fun reportWorkspaceFailure(error: Exception) {
        val reason = workspaceErrorResource(error.message)
        chatService.addError(
            reason?.let { IllegalStateException(context.getString(it), error) } ?: error,
            _conversationId, title = context.getString(R.string.error_title_send_message), affectsReply = false,
        )
    }

    internal fun handleMessageSend(
        content: List<UIMessagePart>,
        answer: Boolean = true,
        fromBoard: Boolean = false,
        expectedWorkspace: WorkspaceTarget?,
        binding: WorkspaceSelection? = expectedWorkspace?.let { WorkspaceSelection.pendingFor(it, _conversationId) },
        skip: AttachedSendState? = null,
        previewToken: String? = null,
        visitToken: Long = currentPageVisitToken(),
    ): Boolean {
        if (content.isEmptyInputMessage()) return false
        val current = currentDraft ?: return false
        val target = expectedWorkspace ?: return false
        val chat = conversation.value
        if (current.owner != chat.draftOwner || current.owner.assistant != target.assistantId ||
            current.owner.generation != target.generation || chat.selectedBranch != target.branch
        ) return false
        val history = current.nextHistory.takeIf { answer && !fromBoard }
        current.targetChanged = false
        if (history != null && (history.first != target || binding != null)) {
            reportWorkspaceFailure(MutationConflictException("CONTEXT_CHANGED"))
            return false
        }
        val text = content.filterIsInstance<UIMessagePart.Text>().let { parts ->
            parts.singleOrNull()?.text ?: parts.joinToString("\n") { it.text }
        }
        val attachments = content.filterNot { it is UIMessagePart.Text }
        val original = if (fromBoard) null else current.main.draftValue()
        val input = original?.let { current.main.submittedDraft(content) }
            ?.takeIf { (it.text == text || it.notes.isNotEmpty()) && it.attachments == attachments }
            ?: ChatInputState.Draft(text, text.length, text.length, original?.quoted == true, attachments, emptyMap())
        val send = ChatDraft.PendingSend(
            Uuid.random(), input, answer, target, binding?.operation,
            if (binding == null) target.workspaceId else binding.workspaceId, pathKey = chat.replyPathKey,
        )
        val permit = if (fromBoard) null else chatService.chatPlanPermit(currentChatModel.value)
        analytics.logEvent("ai_send_message", null)
        val intentSeq = ++nextLocalScrollSeq
        val registeredIntent = registerLocalScrollIntent(
            LocalScrollIntent.Send(
                visitToken = visitToken,
                seq = intentSeq,
                conversationId = chat.id,
                assistantId = chat.assistantId,
                generation = chat.generation,
                operationId = send.id,
                replyPathKey = chat.replyPathKey,
                replyEpoch = chat.replyEpoch,
                selectedBranch = chat.selectedBranch,
                admitted = false,
                expectedMessageId = if (previewToken == null) send.id else null,
            ),
        )
        fun submit(to: WorkspaceTarget, choice: HistoryChoice?) = chatService.sendMessage(
            _conversationId, content, answer, permit, containsQuote = input.quoted,
            expectedBranch = to.branch, expectedCliAgentId = to.cliAgentId, expectedFreehand = to.freehand,
            expectedWorkspace = to, historyChoice = choice, messageId = send.id,
        )
        val prior = current.submissionTail?.takeIf { it.isActive }
        // Keep synchronous admission for the ordinary API and its existing error handling.
        val direct = binding == null && prior == null && skip == null && previewToken == null
        val admission = if (direct) {
            try {
                submit(target, history?.second).also { send.submitting = true }
            } catch (e: ChatService.AttachedSendBlockingException) {
                if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                if (fromBoard) reportMessageChangeFailure(e)
                else pendingAttachedSendChoice = BlockedSend(e.messageId, content, answer, target, attachedSend.value?.runId)
                return false
            } catch (e: CancellationException) {
                if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                throw e
            } catch (e: Exception) {
                if (e.message != "HISTORY_CHOICE") {
                    if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                    if (e.message == "WORKSPACE_CHANGED") current.targetChanged = true
                    else reportWorkspaceFailure(e)
                    return false
                }
                send.historyDecision = CompletableDeferred()
                null
            }
        } else null
        if (history != null) current.nextHistory = null
        if (direct && admission == null && send.historyDecision == null) {
            if (registeredIntent) {
                markSendIntentAdmitted(
                    visitToken = visitToken,
                    seq = intentSeq,
                    operationId = send.id,
                    messageId = send.id,
                    queueRunId = chatService.resolvedWebSendQueueRunId(_conversationId, send.id),
                )
            }
            return true
        }

        current.pending += send
        chatService.addConversationReference(_conversationId)
        current.submissionTail = drafts.appScope.launch {
            try {
                // The composer has handed off this snapshot and is already available for the next draft.
                val saved = drafts.save(chat, current)
                if (!direct && saved?.await() != true) {
                    if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                    if (current.pending.remove(send)) {
                        current.recover(send)
                        if (history != null && current.nextHistory == null && send.id !in current.withdrawn) current.nextHistory = history
                    }
                    return@launch
                }
                prior?.join()
                if (send !in current.pending || current.deleted) {
                    if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                    return@launch
                }
                val destination = binding?.resolve(target) ?: target
                send.resolved = destination
                if (send !in current.pending || current.deleted) {
                    if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                    return@launch
                }
                var choice = history?.second
                var usePreview = previewToken
                var skipOriginal = skip
                var receipt = admission
                while (true) {
                    send.historyDecision?.let { decision ->
                        choice = decision.await() ?: run {
                            if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                            return@launch
                        }
                        send.historyDecision = null
                    }
                    if (send !in current.pending || current.deleted) {
                        if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                        return@launch
                    }
                    send.submitting = true
                    try {
                        val token = usePreview
                        val attached = skipOriginal
                        when {
                            receipt != null -> receipt.await()
                            token != null -> chatService.sendPreview(
                                _conversationId, content, token, permit, containsQuote = input.quoted,
                                expectedWorkspace = destination, historyChoice = choice, messageId = send.id,
                            )
                            attached != null -> {
                                if (attachedSend.value?.runId != attached.runId) throw MutationConflictException("CONTEXT_CHANGED")
                                chatService.skipAttachedAndSend(
                                    _conversationId, attached.messageId, content, answer, permit, containsQuote = input.quoted,
                                    expectedBranch = destination.branch, expectedCliAgentId = destination.cliAgentId,
                                    expectedFreehand = destination.freehand, expectedWorkspace = destination,
                                    historyChoice = choice, messageId = send.id, expectedRunId = attached.runId,
                                )?.await()
                            }
                            else -> submit(destination, choice)?.await()
                        }
                        break
                    } catch (e: MutationConflictException) {
                        if (e.message != "HISTORY_CHOICE" || send.cancelling) throw e
                        send.submitting = false
                        send.historyDecision = CompletableDeferred()
                        receipt = null
                        usePreview = null
                        if (attachedSend.value == null) skipOriginal = null
                    }
                }
                if (!send.cancelling && send.unconfirmed == null) {
                    current.pending.remove(send)
                    val resolvedId = if (previewToken != null) {
                        chatService.resolvedWebSendMessageId(_conversationId, send.id)
                    } else {
                        chatService.resolvedWebSendMessageId(_conversationId, send.id) ?: send.id
                    }
                    if (registeredIntent) {
                        markSendIntentAdmitted(
                            visitToken = visitToken,
                            seq = intentSeq,
                            operationId = send.id,
                            messageId = resolvedId,
                            queueRunId = chatService.resolvedWebSendQueueRunId(_conversationId, send.id),
                        )
                    }
                } else if (registeredIntent) {
                    invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                }
            } catch (e: Exception) {
                if (e is CancellationException && !currentCoroutineContext().isActive) {
                    if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                    throw e
                }
                if (send.cancelling || send.unconfirmed != null || send !in current.pending) {
                    if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                    return@launch
                }
                if (send.submitting) {
                    val phase = try {
                        conversationRepo.sendPhase(chat.id, send.id)
                    } catch (cancel: CancellationException) {
                        if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                        throw cancel
                    } catch (_: Exception) {
                        if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                        if (!send.cancelling) send.unconfirmed = Unconfirmed.SUBMISSION
                        return@launch
                    }
                    if (phase != null && phase != "CANCELLED") {
                        if (!send.cancelling && send.unconfirmed == null) {
                            current.pending.remove(send)
                            if (phase != "HELD" && registeredIntent) {
                                val resolvedId = if (previewToken != null) {
                                    chatService.resolvedWebSendMessageId(_conversationId, send.id)
                                } else {
                                    chatService.resolvedWebSendMessageId(_conversationId, send.id) ?: send.id
                                }
                                markSendIntentAdmitted(
                                    visitToken = visitToken,
                                    seq = intentSeq,
                                    operationId = send.id,
                                    messageId = resolvedId,
                                    queueRunId = chatService.resolvedWebSendQueueRunId(_conversationId, send.id),
                                )
                            } else if (registeredIntent) {
                                invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                            }
                        }
                        return@launch
                    }
                }
                if (registeredIntent) invalidateLocalScrollIntent(visitToken, intentSeq, send.id)
                if (!send.cancelling && send.unconfirmed == null && current.pending.remove(send)) {
                    current.recover(send)
                    if (history != null && current.owner == chat.draftOwner && send.id !in current.withdrawn && current.nextHistory == null) {
                        current.nextHistory = history
                    }
                    if (e.message == "WORKSPACE_CHANGED") {
                        current.targetChanged = true
                    } else if (e is ChatService.AttachedSendBlockingException && !fromBoard && current === currentDraft) {
                        pendingAttachedSendChoice = BlockedSend(
                            e.messageId, content, answer, send.resolved ?: target, attachedSend.value?.runId,
                        )
                    } else if (binding != null && send.resolved == null && e !is MutationConflictException) {
                        val reason = if (binding.workspaceId == null) R.string.workspace_unbind_failed_draft
                            else R.string.workspace_bind_failed_draft
                        reportWorkspaceFailure(IllegalStateException(context.getString(reason), e))
                    } else {
                        reportWorkspaceFailure(e)
                    }
                }
            } finally {
                drafts.save(conversation.value, current)
                chatService.removeConversationReference(_conversationId)
            }
        }
        return true
    }

    internal fun checkPendingReceipt(send: ChatDraft.PendingSend, onResult: (Int) -> Unit) {
        val current = draft
        val issue = send.unconfirmed ?: return
        if (send !in current.pending || send.cancelling || send.checking) return
        send.checking = true
        drafts.appScope.launch {
            try {
                val phase = conversationRepo.sendPhase(_conversationId, send.id)
                val accepted = phase != null || chatService.receivedWebSend(_conversationId, send.id)
                if (!accepted) {
                    onResult(R.string.workspace_receipt_unavailable)
                    return@launch
                }
                if (issue == Unconfirmed.CANCELLATION && phase !in setOf("CANCELLED", "WRITING", "APPLIED", "UNCONFIRMED")) {
                    onResult(R.string.workspace_send_check)
                    return@launch
                }
                if (!current.pending.remove(send)) return@launch
                if (phase == "CANCELLED") current.recover(send)
                drafts.save(conversation.value, current)
                onResult(when {
                    phase == "CANCELLED" -> R.string.workspace_receipt_cancelled
                    issue == Unconfirmed.CANCELLATION -> R.string.workspace_send_check
                    else -> R.string.workspace_receipt_accepted
                })
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onResult(R.string.workspace_receipt_unavailable)
            } finally {
                send.checking = false
            }
        }
    }

    internal fun cancelWait(wait: ChatService.Wait) {
        val operation = wait.operationId ?: return
        val run = wait.runId ?: return
        invalidateLocalScrollIntent(operationId = operation)
        val queued = messageQueue.value.messages.firstOrNull { it.operation == operation && it.queueRunId == run }
        if (queued != null) return removeQueuedMessage(queued)
        val attached = attachedSend.value?.takeIf { it.operationId == operation && it.runId == run }
        if (attached != null) return cancelAttachedSend(attached)
        drafts.appScope.launch {
            try {
                if (!chatService.cancelWebSend(_conversationId, operation, expectedRunId = run)) {
                    reportWorkspaceFailure(IllegalStateException(context.getString(R.string.workspace_send_check)))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                reportWorkspaceFailure(failure)
            }
        }
    }

    internal fun cancelPending(send: ChatDraft.PendingSend, expectedRunId: Uuid? = null) {
        val current = draft
        if (send !in current.pending || send.cancelling || send.checking) return
        if (!send.submitting) {
            current.pending.remove(send)
            send.historyDecision?.complete(null)
            current.recover(send)
            drafts.save(conversation.value, current)
            invalidateLocalScrollIntent(operationId = send.id)
            return
        }
        val run = expectedRunId ?: waitState.value?.takeIf { it.operationId == send.id }?.runId
        send.cancelling = true
        invalidateLocalScrollIntent(operationId = send.id)
        drafts.save(conversation.value, current)
        drafts.appScope.launch {
            try {
                if (chatService.cancelWebSend(_conversationId, send.id, expectedRunId = run)) {
                    if (current.pending.remove(send)) current.recover(send)
                } else {
                    send.unconfirmed = Unconfirmed.CANCELLATION
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                send.unconfirmed = Unconfirmed.CANCELLATION
            } finally {
                send.cancelling = false
                drafts.save(conversation.value, current)
            }
        }
    }

    private fun reportMessageChangeFailure(error: Exception) {
        val failure = when (error) {
            is ConversationBusyException -> IllegalStateException(context.getString(R.string.history_edit_busy), error)
            is me.rerere.rikkihub.data.mutation.MutationConflictException ->
                if (error.message == context.getString(R.string.agy_revision_unavailable) ||
                    error.message == context.getString(R.string.history_restore_expired) ||
                    error.message == context.getString(R.string.agy_attached_send_cannot_exclude)
                ) error
                else IllegalStateException(context.getString(R.string.history_edit_changed), error)
            else -> error
        }
        chatService.addError(failure, _conversationId, title = context.getString(R.string.error_title_operation), affectsReply = false)
    }

    private var openingHistory: Job? = null

    fun startMessageEdit(message: UIMessage) {
        openingHistory?.cancel()
        val source = conversation.value
        val owner = currentDraft ?: return
        if (source.draftOwner != owner.owner) return
        if (owner.activeInput.isEditing() || owner.pausedEdit) {
            reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_finish_first)))
            return
        }
        fun editNormally() {
            owner.ordinaryEdit.editingMessage = message.id
            owner.ordinaryEdit.setContents(message.parts)
        }
        val cli = source.cliSession
        if (cli?.agentId != CliAgent.AGY) {
            editNormally()
            return
        }
        val node = source.getMessageNodeByMessageId(message.id)
        if (node?.currentMessage?.id != message.id || source.draftOwner != owner.owner) {
            reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_changed)))
            return
        }
        if (source.isAgyLocalCommand(message.id)) {
            reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_command)))
            return
        }
        if (CompanionRevision.of(message)?.complete == false) {
            reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_text_only)))
            return
        }
        val text = if (message.isContextCheckpoint) {
            message.toRawText().takeIf { it.isNotBlank() }
        } else if (message.canEditAgyMessage()) {
            message.agyRevisionText().orEmpty()
        } else null
        if (text == null) {
            reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_text_only)))
            return
        }
        owner.editHistory(
            ChatDraft.HistoryEdit(
                nodeId = node.id,
                sessionId = source.cliSession.acpSessionId,
                messageId = message.id,
                text = text,
                fragments = if (message.isContextCheckpoint) emptyList() else message.agyBodyParts(),
                textSlots = message.agyEditableTextSlots().takeIf { it.isNotEmpty() && !message.isContextCheckpoint },
                hasAttachments = !message.isContextCheckpoint && message.role == MessageRole.USER &&
                    message.parts.any { it.agyFileUrl != null },
                originalSummary = text.takeIf { message.isContextCheckpoint },
            ),
        )
    }

    fun handleMessageEdit(
        parts: List<UIMessagePart>,
        messageId: Uuid,
        revokeAffectedCheckpoints: Boolean = false,
        confirmedCheckpoints: List<Uuid>? = null,
        expectedCurrentId: Uuid? = null,
        onNativeSummary: (() -> Unit)? = null,
    ) {
        val owner = currentDraft ?: return
        val input = owner.activeInput
        if (input.savingHistoryEdit || input.editingMessage != messageId) return
        val source = conversation.value
        val edit = owner.historyEdit
        if (source.draftOwner != owner.owner) {
            reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_changed)))
            return
        }
        val node = source.getMessageNodeByMessageId(messageId)
        if (node == null || edit != null && node.id != edit.nodeId) {
            input.editSaveError = context.getString(R.string.history_edit_changed)
            return
        }
        if (node.currentMessage.id != (expectedCurrentId ?: messageId) ||
            edit?.originalSummary != null && node.currentMessage.toRawText() != edit.originalSummary
        ) {
            input.compareEdit = true
            return
        }
        if (edit != null) {
            if (edit.originalSummary != null &&
                (parts.none { it is UIMessagePart.Text && it.text.isNotBlank() } || parts.any { it !is UIMessagePart.Text })
            ) {
                reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_text_only)))
                return
            }
        }
        val removed = edit?.removed.orEmpty()
        val original = node.messages.first { it.id == messageId }
        if (parts.isEmptyInputMessage() && (!input.historyHasAttachments ||
                original.parts.indices.none { it !in removed && original.parts[it].agyFileUrl != null })) {
            if (removed.isNotEmpty()) input.editSaveError = context.getString(R.string.history_edit_empty)
            return
        }
        if (input.historyHasAttachments && removed.isEmpty() && parts.isEmptyInputMessage() && original.agyRevisionText() == null) {
            input.clearInput()
            return
        }
        val slots = edit?.textSlots
        if (slots != null && (slots != original.agyEditableTextSlots() || slots.size != parts.size)) {
            input.editSaveError = context.getString(R.string.history_edit_changed)
            return
        }
        val changed = slots?.mapIndexedNotNull { index, slot ->
            val text = parts[index] as UIMessagePart.Text
            if ((original.parts[slot] as UIMessagePart.Text).text == text.text) null else slot to text
        }
        val delta = changed?.takeIf { it.isNotEmpty() }
        val submitted = when {
            delta != null -> delta.map { it.second }
            removed.isNotEmpty() && (slots != null || parts.isEmptyInputMessage()) -> emptyList()
            else -> parts
        }
        val textSlots = delta?.map { it.first }
        if (changed?.isEmpty() == true && removed.isEmpty() && expectedCurrentId == null) {
            input.clearInput()
            return
        }
        input.editSaveError = null
        input.savingHistoryEdit = true
        analytics.logEvent("ai_edit_message", null)
        viewModelScope.launch {
            try {
                drafts.save(source, owner)?.join()
                var undoToken: Uuid? = null
                chatService.editMessage(
                    _conversationId, messageId, submitted, revokeAffectedCheckpoints,
                    failIfMissing = true, expectedNodeId = edit?.nodeId, expectedAgySessionId = null,
                    expectedCurrentId = expectedCurrentId,
                    expectedAffectedCheckpoints = confirmedCheckpoints, expectedSummary = edit?.originalSummary,
                    expectedReplyEpoch = source.replyEpoch, expectedPathStamp = source.replyPathStamp,
                    onUndo = { undoToken = it },
                    textSlots = textSlots, removedAttachmentSlots = removed,
                    expectedBranch = source.selectedBranch,
                )
                undoToken?.let { rememberDeletion(owner, it, attachment = true) }
                if (input.editingMessage == messageId && input.getContents() == parts) {
                    owner.followEdit(source, conversation.value, messageId, expectedCurrentId ?: messageId)
                    input.clearInput()
                    drafts.save(conversation.value, owner)
                }
            } catch (e: AgyHistoryRewriter.CoveredBySummary) {
                if (currentDraft === owner && input.editingMessage == messageId && input.getContents() == parts) {
                    onNativeSummary?.invoke() ?: reportMessageChangeFailure(e)
                }
            } catch (e: MutationConflictException) {
                val current = conversation.value.getMessageNodeByMessageId(messageId)?.currentMessage
                if (current != null && (current.id != messageId ||
                    edit?.originalSummary != null && current.toRawText() != edit.originalSummary)
                ) input.compareEdit = true
                else input.editSaveError = context.getString(R.string.history_edit_changed)
            } catch (e: ChatService.HistorySaveException) {
                input.editSaveError = e.message
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportMessageChangeFailure(e)
            } finally {
                input.savingHistoryEdit = false
            }
        }
    }

    fun updateMessageNode(
        original: MessageNode,
        updated: MessageNode,
        confirmedCheckpoints: List<Uuid>? = null,
        revokeSummaries: Boolean = confirmedCheckpoints != null,
        expectedReplyEpoch: Long = conversation.value.replyEpoch,
        onReviewCheckpoints: ((List<Uuid>) -> Unit)? = null,
    ) {
        if (original.selectIndex != updated.selectIndex) {
            val source = conversation.value
            if (currentDraft?.activeInput?.savingHistoryEdit == true) {
                reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_finish_first)))
                return
            }
            viewModelScope.launch {
                try {
                    if (onReviewCheckpoints != null && confirmedCheckpoints == null && source.cliSession?.agentId == CliAgent.AGY) {
                        val affected = source.affectedByEdit(original.currentMessage.id, updated.currentMessage)
                        if (affected.isNotEmpty() && chatService.usesAgyRevision(source)) {
                            if (source.getMessageNodeByMessageId(original.currentMessage.id)?.currentMessage?.id != original.currentMessage.id) {
                                throw IllegalStateException(context.getString(R.string.history_edit_changed))
                            }
                            onReviewCheckpoints(affected.map { it.currentMessage.id })
                            return@launch
                        }
                    }
                    if (activeRegenHandover != null) {
                        activeRegenHandover = null
                    }
                    localSelection = updated.currentMessage.id
                    chatService.selectMessageNode(
                        _conversationId, original.id, updated.selectIndex,
                        expectedCurrentId = original.currentMessage.id, expectedTargetId = updated.currentMessage.id,
                        revokeAffectedCheckpoints = revokeSummaries,
                        expectedReplyEpoch = expectedReplyEpoch, expectedPathStamp = source.replyPathStamp,
                        expectedAffectedCheckpoints = confirmedCheckpoints,
                    )
                } catch (e: AgyHistoryRewriter.CoveredBySummary) {
                    onReviewCheckpoints?.invoke(emptyList()) ?: reportMessageChangeFailure(e)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reportMessageChangeFailure(e)
                } finally {
                    val target = updated.currentMessage.id
                    if (localSelection == target && conversation.value.getMessageNodeByMessageId(target)?.currentMessage?.id != target) {
                        localSelection = null
                    }
                }
            }
            return
        }
        val title = updated.currentMessage.title
        if (title == original.currentMessage.title) return
        chatService.updateConversationState(_conversationId) { latest ->
            latest.copy(messageNodes = latest.messageNodes.map { node ->
                if (node.id != original.id) node else node.copy(messages = node.messages.map { message ->
                    if (message.id == original.currentMessage.id) message.copy(title = title) else message
                })
            })
        }
        saveConversationAsync()
    }

    /** Background compression shared with the web; survives leaving this page. */
    val compressState: StateFlow<CompressState?> = chatService.compressStateFlow(_conversationId)

    val compressSuggestion: StateFlow<CompressSuggestion?> = chatService.compressSuggestionFlow(_conversationId)

    fun startCompression(request: CompressRequest) {
        // 「先看再采用」的开关记住上次的选择
        if (settings.value.compression.reviewBeforeApply != request.review) {
            updateSettings { it.copy(compression = it.compression.copy(reviewBeforeApply = request.review)) }
        }
        launchCompression { chatService.startCompression(_conversationId, request, CompressOrigin.APP) }
    }

    fun compressAndRetry(conversationId: Uuid) {
        launchCompression { chatService.compressAndRetry(conversationId, CompressOrigin.APP) }
    }

    private fun launchCompression(start: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                start()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chatService.addError(
                    compressionStartError(e),
                    conversationId = _conversationId,
                    title = context.getString(R.string.error_title_compress_conversation),
                )
            }
        }
    }

    fun resolveCompressionReview(summary: String?) {
        chatService.resolveCompressionReview(_conversationId, summary)
    }

    fun dismissCompressSuggestion() {
        chatService.dismissCompressSuggestion(_conversationId)
    }

    fun updateCompressionOverride(override: ConversationCompressionOverride?) {
        viewModelScope.launch { chatService.updateConversationCompression(_conversationId, override) }
    }

    suspend fun updateConversationCollaboration(
        source: Conversation, config: CollaborationConfig?, displayed: CollaborationConfig, chooseMode: Boolean,
    ) {
        require(source.id == _conversationId)
        chatService.updateConversationCollaboration(source.id, config, source, displayed, chooseMode)
    }

    fun cancelCompression() {
        chatService.cancelCompression(_conversationId)
    }

    private fun compressionStartError(error: Exception): Throwable = when (error) {
        is ConversationBusyException -> IllegalStateException(context.getString(R.string.chat_page_compress_busy))
        else -> error
    }

    /** Regenerate/approval are refused while compressing; show it instead of crashing the caller. */
    private inline fun runUnlessCompressing(block: () -> Unit) {
        try {
            block()
        } catch (e: ConversationBusyException) {
            chatService.addError(
                IllegalStateException(
                    if (BUSY_REASON_COMPRESSING in e.reasons) context.getString(R.string.chat_page_compress_wait)
                    else context.getString(R.string.chat_page_compress_busy)
                ),
                conversationId = _conversationId,
                title = context.getString(R.string.error_title_operation),
            )
        }
    }

    internal suspend fun forkMessage(
        source: Conversation,
        messageId: Uuid,
        retry: ChatDraft.Fork? = null,
    ): Uuid? {
        val owner = currentDraft ?: return null
        if (owner.forking || owner.owner.chat != source.draftOwner.chat) return null
        owner.forking = true
        try {
            if (retry != owner.pendingFork) {
                reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_fork_pending)))
                return null
            }
            val request = retry ?: run {
                val policy = ContextJournal.policy(source.id)
                withContext(Dispatchers.Default) {
                    val end = source.messageNodes.indexOfFirst { it.currentMessage.id == messageId }
                    if (end < 0) throw MutationConflictException("FORK_PREFIX_CHANGED")
                    val path = source.messageNodes.take(end + 1).map { HistoryRef(it.id, it.currentMessage.id) }
                    val prefix = source.forkPrefixStamps(policy).getValue(path.last().nodeId)
                    ChatDraft.Fork(Uuid.random(), messageId, path, prefix)
                }
            }
            owner.pendingFork = request
            drafts.save(source, owner)?.await()
            return try {
                chatService.forkConversationAtMessage(
                    source.id, request.message, request.operation, source.generation, request.path, request.prefix,
                ).id
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                chatService.forkResult(source.id, request.operation) ?: throw failure
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            if (failure is MutationConflictException || failure is me.rerere.rikkihub.web.NotFoundException) {
                owner.pendingFork = null
                reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_fork_changed), failure))
            } else reportMessageChangeFailure(failure)
        } finally {
            owner.forking = false
            drafts.save(conversation.value, owner)
        }
        return null
    }

    internal suspend fun checkFork(owner: ChatDraft): Uuid? {
        val request = owner.pendingFork ?: return null
        return try {
            chatService.forkResult(_conversationId, request.operation)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            reportMessageChangeFailure(failure)
            null
        }
    }

    internal suspend fun canRetryFork() =
        conversationRepo.forkReceipt(_conversationId)?.phase in setOf("FORK_WAIT", "FORK_CHOICE")

    internal fun retryFork() {
        viewModelScope.launch {
            try {
                chatService.retryFork(_conversationId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                reportMessageChangeFailure(failure)
            }
        }
    }

    private suspend fun rememberDeletion(owner: ChatDraft, token: Uuid, attachment: Boolean) {
        val receipt = conversationRepo.operationReceipt("message-delete:${owner.owner.id}:$token")
        val expires = receipt?.takeIf { it.phase == "APPLIED" }?.afterToken?.substringAfterLast(':')?.toLongOrNull() ?: return
        owner.deletions[token] = ChatDraft.Deletion(expires, attachment)
        drafts.save(conversation.value, owner)
    }

    internal fun restoreDeletion(owner: ChatDraft, token: Uuid) {
        if (owner !== currentDraft) return
        val undo = owner.deletions.remove(token) ?: return
        viewModelScope.launch {
            try {
                chatService.undoMessageDeletion(owner.owner.id, token)
            } catch (cancel: CancellationException) {
                owner.deletions[token] = undo
                throw cancel
            } catch (failure: Exception) {
                if (undo.expires > System.currentTimeMillis()) owner.deletions[token] = undo
                reportMessageChangeFailure(failure)
            } finally {
                drafts.save(conversation.value, owner)
            }
        }
    }

    internal class DeletionRequest(
        val node: MessageNode,
        val epoch: Long,
        val pathStamp: String,
        val checkpoints: List<Uuid>,
        val related: Boolean,
        val impact: ConversationRepository.DeletionImpact?,
    )

    internal suspend fun prepareDeletion(source: Conversation, message: UIMessage): DeletionRequest? {
        return try {
            val node = source.getMessageNodeByMessageId(message.id)?.takeIf { it.currentMessage.id == message.id }
                ?: throw MutationConflictException("HISTORY_EDIT_CHANGED")
            val remaining = node.messages.filterNot { it.id == message.id }
            val checkpoints = if (message.isContextCheckpoint) emptyList() else {
                source.affectedByEdit(message.id, remaining.getOrNull(node.selectIndex) ?: remaining.lastOrNull())
                    .map { it.currentMessage.id }
            }
            val related = !message.isContextCheckpoint && ContextJournal.hasRelated(source.id, message.id)
            val impact = if (node.messages.size > 1 || node.id in source.replyAnchorIds) {
                chatService.messageDeletionImpact(source.id, message.id)
            } else null
            val current = conversation.value
            if (source.draftOwner != current.draftOwner || source.replyEpoch != current.replyEpoch ||
                source.replyPathStamp != current.replyPathStamp
            ) throw MutationConflictException("HISTORY_EDIT_CHANGED")
            DeletionRequest(node, source.replyEpoch, source.replyPathStamp, checkpoints, related, impact)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            reportMessageChangeFailure(failure)
            null
        }
    }

    internal fun deleteMessage(request: DeletionRequest, revokeAffectedCheckpoints: Boolean = false) {
        val id = _conversationId
        val owner = currentDraft ?: return
        val node = request.node
        val message = node.currentMessage
        viewModelScope.launch {
            try {
                val undo = chatService.deleteMessage(
                    id, message.id, failIfMissing = false, revokeAffectedCheckpoints = revokeAffectedCheckpoints,
                    deleteVersion = node.messages.size > 1, expectedSelection = node.currentMessage.id,
                    expectedAffectedCheckpoints = request.checkpoints.takeUnless { message.isContextCheckpoint },
                    expectedReplyEpoch = request.epoch, expectedPathStamp = request.pathStamp,
                    expectedDeletionImpact = request.impact?.stamp,
                )
                owner.historyEdit?.input?.takeIf {
                    it.editingMessage == message.id && it.historyHasAttachments && it.historyFields.all { field -> field.text.isBlank() }
                }?.clearInput()
                if (undo != null) rememberDeletion(owner, undo, attachment = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportMessageChangeFailure(e)
            }
        }
    }

    fun clearContext(onSuccess: () -> Unit = {}) {
        launchCompression {
            chatService.clearContext(_conversationId)
            onSuccess()
        }
    }

    fun revokeCheckpoints(
        checkpointNodeId: Uuid,
        cascadeLater: Boolean,
        onSuccess: () -> Unit = {},
    ) {
        launchCompression {
            chatService.revokeCheckpoints(_conversationId, checkpointNodeId, cascadeLater)
            onSuccess()
        }
    }

    internal suspend fun inspectContext(
        role: String, parts: List<UIMessagePart>, target: WorkspaceTarget?, historySelection: List<HistoryRef>? = null,
    ): me.rerere.rikkihub.service.ContextPreview {
        val confirmed = draft.nextHistory?.takeIf { role == "main" && historySelection == null && it.first == target }?.second
        val result = chatService.inspectContext(
            _conversationId, role, parts, expectedWorkspace = target,
            historySelection = historySelection ?: confirmed?.selected, historyChoice = confirmed,
        )
        if (confirmed != null && result.historyPreview?.selectionStamp != confirmed.selectionStamp) {
            throw MutationConflictException("CONTEXT_CHANGED")
        }
        return result
    }

    internal suspend fun editContext(edit: me.rerere.rikkihub.service.ContextEdit) =
        chatService.editContext(_conversationId, edit)

    suspend fun loadContextUsageBreakdown(draftParts: List<UIMessagePart>) =
        chatService.contextUsageBreakdown(_conversationId, draftParts)

    fun showDeleteBlockedWhileGeneratingError() {
        chatService.addError(
            error = IllegalStateException(context.getString(R.string.chat_delete_blocked_while_generating)),
            conversationId = _conversationId,
            title = context.getString(R.string.error_title_operation)
        )
    }

    internal class AttachmentRequest(
        val source: Conversation, val message: UIMessage, val operation: Uuid, val includeOnce: Boolean, val reroll: Boolean,
        val files: Map<Int, Long>, val missing: MissingAgyFile, val target: WorkspaceTarget,
    )

    internal var attachmentRequest by mutableStateOf<AttachmentRequest?>(null)
        private set

    private class ReplyChange(val anchor: Uuid, val selected: Uuid, val count: Int, val hasFollowing: Boolean)
    private var replyChange: ReplyChange? = null

    private fun rememberReply(source: Conversation, message: UIMessage) {
        val clicked = source.messageNodes.indexOfFirst { it.currentMessage.id == message.id }
        val index = if (message.role == MessageRole.USER) clicked + 1 else clicked
        val node = source.messageNodes.getOrNull(index)
        replyChange = if (node?.role == MessageRole.ASSISTANT && !node.currentMessage.isContextCheckpoint) {
            ReplyChange(node.id, node.currentMessage.id, node.messages.size, index < source.messageNodes.lastIndex)
        } else null
    }

    internal fun finishedReplyNotice(): Int? {
        val previous = replyChange ?: return null
        replyChange = null
        val chat = conversation.value
        val node = chat.messageNodes.firstOrNull { it.id == previous.anchor } ?: return null
        if (node.messages.size <= previous.count || node.messages.none { it.id == previous.selected }) return null
        return when {
            node.currentMessage.id == previous.selected && node.messages.drop(previous.count).any { it.stopped != null } ->
                R.string.cli_delivery_stopped_version
            previous.hasFollowing && node.id in chat.replyAnchorIds && node.currentMessage.id != previous.selected ->
                R.string.history_reply_kept
            else -> null
        }
    }

    private fun Conversation.following(message: UIMessage): List<Uuid> {
        val index = messageNodes.indexOfFirst { it.currentMessage.id == message.id }
        val next = messageNodes.getOrNull(index + 1)
        val directReply = message.role == MessageRole.USER && next?.role == MessageRole.ASSISTANT &&
            !next.currentMessage.isContextCheckpoint
        return messageNodes.drop(index + if (directReply) 2 else 1).map { it.currentMessage.id }
    }

    private suspend fun submitAgy(
        source: Conversation, message: UIMessage, includeOnce: Boolean, reroll: Boolean,
        operation: Uuid = Uuid.random(), files: Map<Int, Long> = emptyMap(),
        target: WorkspaceTarget,
    ) {
        try {
            chatService.submitAgyRequest(
                source, message, operation, includeOnce, reroll, files, expectedWorkspace = target,
                expectedFollowing = source.following(message), expectedReplyEpoch = source.replyEpoch,
                expectedPathStamp = source.replyPathStamp,
                expectedRunId = attachedSend.value?.takeIf { it.messageId == message.id }?.runId,
            )
        } catch (missing: MissingAgyFile) {
            attachmentRequest = AttachmentRequest(source, message, operation, includeOnce, reroll, files, missing, target)
        }
    }

    internal fun replaceMissingAttachment(uri: android.net.Uri?) {
        val request = attachmentRequest ?: return
        attachmentRequest = null
        if (uri == null) return
        viewModelScope.launch {
            var intent: LocalScrollIntent.Regenerate? = null
            try {
                val file = filesManager.saveUploadFromUri(uri)
                // OpenDocument 回调发生在 ON_START（早于 ON_RESUME），等待页面恢复活跃访问后再取新 visitToken
                val visitToken = currentPageVisitToken().takeIf { it != 0L }
                    ?: withTimeoutOrNull(1_500L) { _activeVisitToken.first { it != 0L } }
                    ?: 0L
                intent = buildRegenerateIntent(
                    source = request.source,
                    message = request.message,
                    operationId = request.operation,
                    visitToken = visitToken,
                    allowUserReplacement = true,
                )
                if (intent != null) registerLocalScrollIntent(intent)
                submitAgy(request.source, request.message, request.includeOnce, request.reroll, request.operation,
                    request.files + (request.missing.index to file.id), request.target)
                if (attachmentRequest != null && intent != null) {
                    invalidateLocalScrollIntent(intent.visitToken, intent.seq, intent.operationId)
                }
            } catch (cancel: CancellationException) {
                intent?.let { invalidateLocalScrollIntent(it.visitToken, it.seq, it.operationId) }
                throw cancel
            } catch (error: Exception) {
                intent?.let { invalidateLocalScrollIntent(it.visitToken, it.seq, it.operationId) }
                chatService.addError(error, request.source.id, title = context.getString(R.string.error_title_operation))
            }
        }
    }

    internal fun regenerateAtMessage(
        message: UIMessage,
        target: WorkspaceTarget,
        regenerateAssistantMsg: Boolean = true,
        includeOnce: Boolean = false,
        source: Conversation = conversation.value,
        directPinEligible: Boolean = false,
        onDirectPinAdmitted: ((LocalScrollIntent.Regenerate, String, Uuid, Set<Uuid>) -> Unit)? = null,
    ) {
        if (!retryTargetCurrent(target)) return
        analytics.logEvent("ai_regenerate_at_message", null)
        val pendingAttached = attachedSend.value?.takeIf {
            it.messageId == message.id && regenerateAssistantMsg && !includeOnce
        }
        if (pendingAttached != null) {
            continueAttachedSend(pendingAttached, target)
            return
        }
        val visitToken = currentPageVisitToken()
        val opId = Uuid.random()
        if (regenerateAssistantMsg) rememberReply(source, message)
        if (source.cliSession?.agentId == CliAgent.AGY && regenerateAssistantMsg) {
            val original = chatService.regenerationSource(source.id) ?: source
            val intent = buildRegenerateIntent(
                source = original,
                message = message,
                operationId = opId,
                visitToken = visitToken,
                allowUserReplacement = false,
            )
            if (intent != null) registerLocalScrollIntent(intent)
            viewModelScope.launch {
                try {
                    submitAgy(original, message, includeOnce, reroll = false, operation = opId, target = target)
                    if (attachmentRequest != null && intent != null) {
                        invalidateLocalScrollIntent(intent.visitToken, intent.seq, intent.operationId)
                    }
                } catch (cancel: CancellationException) {
                    if (intent != null) invalidateLocalScrollIntent(intent.visitToken, intent.seq, intent.operationId)
                    throw cancel
                } catch (error: Exception) {
                    if (intent != null) invalidateLocalScrollIntent(intent.visitToken, intent.seq, intent.operationId)
                    chatService.addError(error, original.id, title = context.getString(R.string.error_title_regenerate_message))
                }
            }
            return
        }
        val intent = if (regenerateAssistantMsg) {
            buildRegenerateIntent(
                source = source,
                message = message,
                operationId = opId,
                visitToken = visitToken,
                allowUserReplacement = false,
            )
        } else null
        val directAnswerNode = intent?.originalAnswerNodeId?.let { answerNodeId ->
            source.messageNodes.firstOrNull { it.id == answerNodeId }
        }
        val useDirectPin = directPinEligible &&
            onDirectPinAdmitted != null &&
            source.cliSession == null &&
            regenerateAssistantMsg &&
            intent != null &&
            !intent.allowUserReplacement &&
            directAnswerNode != null
        if (!useDirectPin && intent != null) registerLocalScrollIntent(intent)
        var submitted = false
        try {
            runUnlessCompressing {
                chatService.regenerateAtMessage(
                    source.id, message, regenerateAssistantMsg, chatService.chatPlanPermit(currentChatModel.value),
                    includeOnce = includeOnce, operationId = opId, expectedFollowing = source.following(message),
                    expectedReplyEpoch = source.replyEpoch, expectedPathStamp = source.replyPathStamp,
                )
                submitted = true
                if (useDirectPin &&
                    intent != null &&
                    directAnswerNode != null &&
                    onDirectPinAdmitted != null &&
                    turnOutcomes.value[opId] !is TurnOutcome.Ended
                ) {
                    onDirectPinAdmitted(
                        intent,
                        "main/${source.replyPathKey}",
                        directAnswerNode.currentMessage.id,
                        directAnswerNode.messages.mapTo(hashSetOf()) { it.id },
                    )
                }
            }
        } catch (conflict: MutationConflictException) {
            reportMessageChangeFailure(conflict)
        } finally {
            if (!submitted && !useDirectPin && intent != null) {
                invalidateLocalScrollIntent(intent.visitToken, intent.seq, intent.operationId)
            }
        }
    }

    /** 重掷最新一条用户消息的骰子并重新生成回复。 */
    fun rerollDice(messageId: Uuid, target: WorkspaceTarget) {
        if (!retryTargetCurrent(target)) return
        val source = conversation.value
        val visitToken = currentPageVisitToken()
        val opId = Uuid.random()
        viewModelScope.launch {
            val selected = source.getMessageNodeByMessageId(messageId)?.currentMessage ?: return@launch
            rememberReply(source, selected)
            val intent = buildRegenerateIntent(
                source = source,
                message = selected,
                operationId = opId,
                visitToken = visitToken,
                allowUserReplacement = true,
            )
            if (intent != null) registerLocalScrollIntent(intent)
            try {
                if (source.cliSession?.agentId == CliAgent.AGY) {
                    submitAgy(source, selected, includeOnce = false, reroll = true, operation = opId, target = target)
                    if (attachmentRequest != null && intent != null) {
                        invalidateLocalScrollIntent(intent.visitToken, intent.seq, intent.operationId)
                    }
                } else {
                    chatService.rerollDice(
                        source.id, messageId, chatService.chatPlanPermit(currentChatModel.value),
                        operationId = opId,
                        expectedFollowing = source.following(selected), expectedReplyEpoch = source.replyEpoch,
                        expectedPathStamp = source.replyPathStamp,
                    )
                }
            } catch (e: CancellationException) {
                if (intent != null) invalidateLocalScrollIntent(intent.visitToken, intent.seq, intent.operationId)
                throw e
            } catch (e: Exception) {
                if (intent != null) invalidateLocalScrollIntent(intent.visitToken, intent.seq, intent.operationId)
                chatService.addError(e, conversationId = _conversationId, title = context.getString(R.string.error_title_operation))
            }
        }
    }

    fun handleToolApproval(
        target: PendingToolRef,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
    ) {
        analytics.logEvent(if (answer == null) "ai_tool_approval" else "ai_tool_answer", null)
        runUnlessCompressing {
            val script = target.tool.metadataAs<CodemodeMetadata>()
            chatService.handleToolApproval(
                _conversationId, target.tool.decisionId, approved, reason, answer,
                messageId = target.messageId, partIndex = target.partIndex,
                expectedScriptSha256 = script?.pendingSnapshot?.scriptSha256 ?: script?.scriptSha256,
                siwcPermit = chatService.chatPlanPermit(currentChatModel.value),
            )
        }
    }

    fun stopGeneration(expectedReply: Uuid? = replyMessageId.value) {
        val id = _conversationId
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            chatService.stopGeneration(id, expectedReply)
        }
    }

    // ---- 工作区 CLI ----

    internal val waitState = chatService.waitFor(_conversationId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** null draft means the user entered through the context menu, without submitting the composer. */
    internal suspend fun compactCli(
        revision: Long,
        draft: List<UIMessagePart>?,
        decide: suspend (String, Boolean) -> Boolean?,
        sessions: me.rerere.rikkihub.data.cli.AcpSessionManager,
        useAppSummary: Boolean = false,
        expectedWorkspace: WorkspaceTarget,
    ): Boolean {
        chatService.requireWorkspace(conversation.value, settingsStore.settingsFlow.value, expectedWorkspace)
        val first = draft?.firstOrNull() as? UIMessagePart.Text
        val task = first?.text?.let(CliInput::arguments).orEmpty()
        val followUp = if (draft == null || task.isEmpty()) emptyList() else {
            val chat = conversation.value
            val mode = chatService.resolveCliProfileMode(chat)
                ?: throw IllegalStateException(context.getString(R.string.cli_error_agent_missing))
            val taskParts = listOf(UIMessagePart.Text(task)) + draft.drop(1)
            val noHistory = chat.cliSummaryRange().isEmpty()
            val native = mode == AgyProfileMode.RAW_AGY && chat.cliSession?.acpSessionId != null &&
                !chat.cliSession.needsHistorySeed && sessions.processState(_conversationId)?.takeIf {
                    it.conversationId == _conversationId && it.agentId == chat.cliSession.agentId
                }?.runtime?.value?.commands?.any { it.name == "compact" } == true
            val asSummary = when {
                noHistory -> {
                    if (decide(context.getString(R.string.cli_task_without_history), false) != true) return false
                    false
                }
                native -> false
                else -> decide(context.getString(R.string.cli_summary_continue_hint), true) ?: return false
            }
            if (conversation.value.revision != revision || conversation.value.cliSession != chat.cliSession) {
                throw IllegalStateException(context.getString(R.string.chat_page_compress_conversation_changed))
            }
            if (!asSummary) {
                return handleMessageSend(
                    if (noHistory) taskParts else draft, expectedWorkspace = expectedWorkspace, binding = null,
                )
            }
            taskParts
        }
        val operationId = Uuid.random().toString()
        var useApp = useAppSummary || followUp.isNotEmpty()
        var multiple = false
        while (true) {
            try {
                chatService.startCliCompact(
                    conversationId = _conversationId,
                    origin = CompressOrigin.APP,
                    operationId = operationId,
                    expectedRevision = revision,
                    useAppSummary = useApp,
                    followUp = followUp,
                    expectedWorkspace = expectedWorkspace,
                    review = settings.value.compression.reviewBeforeApply,
                    confirmMultiple = multiple,
                )
                return true
            } catch (e: CompressRejectedException) {
                when (e.code) {
                    CompressErrorCodes.CLI_APP_SUMMARY_REQUIRED -> if (!useApp) useApp = true else throw e
                    CompressErrorCodes.CLI_MULTIPLE_REQUESTS -> if (!multiple) multiple = true else throw e
                    else -> throw e
                }
                if (decide(e.message.orEmpty(), false) != true) return false
            } catch (e: ConversationBusyException) {
                throw compressionStartError(e)
            }
        }
    }

    /**
     * Picks the conversation's CLI (null = ordinary chat). An empty chat switches in place; a chat
     * with messages keeps its history as it is and the choice opens a new chat, whose id is returned.
     */
    fun selectCli(agentId: String?, freehand: Boolean = false): Uuid? {
        val current = conversation.value
        val currentSettings = settings.value
        val assistant = currentSettings.assistants.firstOrNull { it.id == current.assistantId }
        val effectivePrimaryId = current.effectivePrimaryWorkspaceId(currentSettings)
        val isLockedEmpty = current.isLockedToEmptyWorkspace
        if (agentId != null && isLockedEmpty) {
            chatService.addError(
                IllegalStateException(context.getString(R.string.cli_error_workspace_locked_empty)),
                _conversationId,
                title = context.getString(R.string.error_title_cli),
                affectsReply = false,
            )
            return null
        }
        if (freehand && effectivePrimaryId == null) {
            chatService.addError(IllegalStateException(context.getString(R.string.freehand_bind_phone)), _conversationId,
                title = context.getString(R.string.error_title_cli), affectsReply = false)
            return null
        }
        if (current.messageNodes.isEmpty()) {
            viewModelScope.launch {
                try {
                    chatService.setConversationCli(
                        _conversationId, agentId, freehand = freehand,
                        expected = current.takeIf { freehand || it.cliSession?.isFreehandAgy == true },
                        expectedWorkspaceId = effectivePrimaryId?.toString().takeIf { freehand },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val failure = when (e) {
                        is me.rerere.rikkihub.data.mutation.MutationConflictException ->
                            IllegalStateException(context.getString(R.string.freehand_changed), e)
                        is ConversationBusyException -> IllegalStateException(context.getString(R.string.cli_choice_busy), e)
                        else -> e
                    }
                    chatService.addError(failure, _conversationId, title = context.getString(R.string.error_title_cli),
                        affectsReply = false)
                }
            }
            return null
        }
        val newId = Uuid.random()
        drafts.requestedAssistant = newId to current.assistantId
        val usesShared = !isLockedEmpty && effectivePrimaryId == null
        chatService.prepareNewCliConversation(newId, agentId?.let {
            me.rerere.rikkihub.data.cli.CliAgent.initialSession(
                agentId = it,
                defaultPermissionMode = currentSettings.defaultCliPermissionMode,
                assistantPermissionMode = assistant?.defaultCliPermissionMode,
                currentPermissionMode = current.cliSession?.permissionMode,
                agentDefaults = currentSettings.cliAgentDefaults,
                usesSharedWorkspace = usesShared,
                freehandWorkspaceId = if (freehand) requireNotNull(effectivePrimaryId).toString() else null,
            )
        })
        return newId
    }

    private fun changeCliOption(change: suspend (Uuid) -> Unit) {
        val id = _conversationId
        viewModelScope.launch {
            try {
                change(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val failure = when (error) {
                    is ConversationBusyException -> IllegalStateException(context.getString(R.string.cli_choice_busy), error)
                    is me.rerere.rikkihub.data.mutation.MutationConflictException ->
                        IllegalStateException(context.getString(R.string.cli_choice_failed), error)
                    else -> error
                }
                chatService.addError(failure, id, title = context.getString(R.string.error_title_cli), affectsReply = false)
            }
        }
    }

    fun setCliPermissionMode(mode: me.rerere.rikkihub.data.cli.CliPermissionMode) =
        changeCliOption { chatService.setCliPermissionMode(it, mode) }

    fun exitCliToOrdinaryChat() = changeCliOption { chatService.exitCliToOrdinaryChat(it) }

    fun setCliConfigOption(source: Conversation, configId: String, value: String) =
        changeCliOption { chatService.setCliConfigOption(it, configId, value, source.revision, source.cliSession?.agentId) }

    fun setCliModel(source: Conversation, modelId: String) =
        changeCliOption { chatService.setCliModel(it, modelId, source.revision, source.cliSession?.agentId) }

    fun setCliMode(source: Conversation, modeId: String) =
        changeCliOption { chatService.setCliMode(it, modeId, source.revision, source.cliSession?.agentId) }

    fun setCliProfileMode(mode: AgyProfileMode) =
        changeCliOption { chatService.setCliProfileOptions(it, profileMode = mode) }

    fun setCliWorkspaceAgent(name: String?) =
        changeCliOption { chatService.setCliProfileOptions(it, workspaceAgentName = name, clearWorkspaceAgentName = name == null) }

    fun setCliReplaceWorkspaceAgentBody(replace: Boolean) =
        changeCliOption { chatService.setCliProfileOptions(it, replaceWorkspaceAgentBody = replace) }

    suspend fun buildAgyContextPreview() = chatService.buildAgyContextPreview(_conversationId)

    suspend fun readAgyTranscriptStepDetail(expectedSessionId: String, sourceStepIndex: Int) =
        chatService.readAgyTranscriptStepDetail(_conversationId, expectedSessionId, sourceStepIndex)

    suspend fun runAgyGuardSelfTest(workspaceId: String) = chatService.runAgyGuardSelfTest(workspaceId)

    fun restartCliSession(onAccepted: () -> Unit = {}) {
        viewModelScope.launch {
            runCatching { chatService.restartCliSession(_conversationId) }
                .onSuccess { onAccepted() }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    chatService.addError(it, _conversationId, title = context.getString(me.rerere.rikkihub.R.string.error_title_cli))
                }
        }
    }

    fun cliStderrTail(): String? = chatService.cliStderrTail(_conversationId)

    fun runCliShellCommand(command: String, target: WorkspaceTarget, onAccepted: () -> Unit): Job {
        val binding = WorkspaceSelection.pendingFor(target, _conversationId)
        return viewModelScope.launch {
            try {
                chatService.runCliShellCommand(
                    _conversationId, command, expectedWorkspace = binding?.resolve(target) ?: target,
                )
                onAccepted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: MutationConflictException) {
                reportWorkspaceFailure(e)
            } catch (e: Exception) {
                chatService.addError(e, _conversationId, title = context.getString(R.string.error_title_cli))
            }
        }
    }

    suspend fun probeCliCatalog(agentId: String, workspaceId: String?) =
        chatService.probeCliCatalog(agentId, workspaceId)

    /** Makes the conversation's CLI setting the default for new chats of its assistant (null agent = off). */
    fun setCliAssistantDefault(enabled: Boolean) {
        val cli = conversation.value.cliSession
        val assistantId = conversation.value.assistantId
        viewModelScope.launch {
            try {
                settingsStore.update { settings ->
                    settings.copy(assistants = settings.assistants.map { assistant ->
                        if (assistant.id != assistantId) assistant
                        else assistant.withCliDefault(cli, enabled, settings.defaultCliPermissionMode)
                    })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chatService.addError(e, _conversationId, title = context.getString(R.string.error_title_cli), affectsReply = false)
            }
        }
    }

    suspend fun ensureConversationSaved() = chatService.materializeConversation(_conversationId)

    fun saveConversationAsync() {
        viewModelScope.launch {
            chatService.saveConversation(_conversationId, conversation.value)
        }
    }

    fun updateTitle(title: String) {
        viewModelScope.launch {
            chatService.updateConversationMetadata(
                _conversationId,
                me.rerere.rikkihub.web.dto.ConversationMetadataPatch(patchedTitle = true, title = title),
            )
        }
    }

    fun updatePinnedStatus(conversation: Conversation) {
        viewModelScope.launch {
            chatService.toggleConversationPin(conversation.id)
        }
    }

    fun moveConversationToAssistant(conversation: Conversation, targetAssistantId: Uuid) {
        viewModelScope.launch {
            try {
                chatService.moveConversationToAssistant(conversation.id, targetAssistantId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to move conversation ${conversation.id} to assistant $targetAssistantId", e)
                val storageFailure = generateSequence<Throwable>(e) { it.cause }.any { cause ->
                    cause is IOException ||
                        cause is SQLiteFullException ||
                        cause.javaClass.simpleName == "SQLiteFullException" ||
                        (cause is Exception && SettingsWriteFailure.of(cause) == SettingsWriteFailure.STORAGE)
                }
                val failure = if (storageFailure) {
                    IllegalStateException(context.getString(R.string.settings_write_storage_failed), e)
                } else {
                    e
                }
                chatService.addError(
                    failure,
                    _conversationId,
                    title = context.getString(R.string.error_title_operation),
                    affectsReply = false,
                )
                return@launch
            }
            if (conversation.id == _conversationId) {
                settingsStore.tryUpdateAssistant(targetAssistantId)
            }
        }
    }

    fun translateMessage(message: UIMessage, targetLanguage: Locale) {
        chatService.translateMessage(_conversationId, message, targetLanguage)
    }

    fun generateTitle(conversation: Conversation, force: Boolean = false) {
        viewModelScope.launch {
            val conversationFull = conversationRepo.getConversationById(conversation.id, seedBaseline = false) ?: return@launch
            chatService.generateTitle(conversation.id, conversationFull, force)
        }
    }

    fun generateSuggestion(conversation: Conversation) {
        viewModelScope.launch {
            chatService.generateSuggestion(_conversationId, conversation)
        }
    }

    fun clearTranslationField(messageId: Uuid) {
        chatService.clearTranslationField(_conversationId, messageId)
    }

    val qubaguRefining: StateFlow<Set<Uuid>> get() = chatService.qubaguRefining

    fun setQubaguApplied(messageId: Uuid, part: Int?, edit: Int?, applied: Boolean) {
        viewModelScope.launch { chatService.setQubaguApplied(_conversationId, messageId, part, edit, applied) }
    }

    fun scanWithQubagu(messageId: Uuid) {
        viewModelScope.launch { chatService.cleanMessageWithQubagu(_conversationId, messageId) }
    }

    fun refineWithQubagu(messageId: Uuid) {
        chatService.launchQubaguRefine(_conversationId, messageId)
    }

    internal fun changeWorkspaces(
        chat: Conversation,
        setting: Settings,
        workspaceIds: List<Uuid>,
        workspaces: List<WorkspaceEntity>,
    ) {
        val pendingConv = WorkspaceSelection.pendingForConversation(chat.id)
        val effectiveLocked = pendingConv?.locked ?: chat.isWorkspaceLocked
        if (effectiveLocked) {
            val target = chat.workspaceTarget(setting) ?: return
            WorkspaceSelection.changeConversation(
                chatService = chatService,
                scope = drafts.appScope,
                conversationId = chat.id,
                expected = target,
                locked = true,
                ids = workspaceIds,
                displayIds = workspaceIds,
                workspaces = workspaces,
                folderId = chat.folderId,
                initialTitle = chat.title.takeIf { it.isNotBlank() },
                formatError = { error ->
                    workspaceErrorResource(error.message)?.let { context.getString(it) }
                        ?: error.message?.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.workspace_lock_save_failed)
                },
                onError = { error, message ->
                    chatService.addError(
                        IllegalStateException(message, error),
                        chat.id,
                        title = context.getString(R.string.workspace_lock_save_failed),
                        affectsReply = false,
                    )
                },
                onRetry = {
                    val latestChat = chatService.getConversationFlow(chat.id).value
                    val latestSettings = settingsStore.settingsFlow.value
                    changeWorkspaces(latestChat, latestSettings, workspaceIds, workspaces)
                },
            )
        } else {
            val assistant = setting.getAssistantById(chat.assistantId) ?: return
            WorkspaceSelection.select(
                store = settingsStore,
                scope = drafts.appScope,
                assistant = assistant,
                bindingId = setting.workspaceBinding(assistant.id),
                workspaceIds = workspaceIds,
                workspaces = workspaces,
            )
        }
    }

    internal fun toggleWorkspaceLock(
        chat: Conversation,
        setting: Settings,
        workspaces: List<WorkspaceEntity>,
    ) {
        val target = chat.workspaceTarget(setting) ?: return
        val assistant = setting.getAssistantById(chat.assistantId)
        val pendingConv = WorkspaceSelection.pendingForConversation(chat.id)
        val currentlyLocked = pendingConv?.locked ?: chat.isWorkspaceLocked
        val nextLocked = !currentlyLocked
        val displayIds = if (nextLocked) {
            when {
                pendingConv != null -> pendingConv.workspaceIds
                chat.isWorkspaceSelectionCorrupted -> emptyList()
                else -> WorkspaceSelection.pendingFor(chat.assistantId)?.workspaceIds
                    ?: chat.effectiveWorkspaceIds(setting)
            }
        } else {
            WorkspaceSelection.pendingFor(chat.assistantId)?.workspaceIds
                ?: assistant?.workspaceIds.orEmpty()
        }
        WorkspaceSelection.changeConversation(
            chatService = chatService,
            scope = drafts.appScope,
            conversationId = chat.id,
            expected = target,
            locked = nextLocked,
            ids = null,
            displayIds = displayIds,
            workspaces = workspaces,
            folderId = chat.folderId,
            initialTitle = chat.title.takeIf { it.isNotBlank() },
            formatError = { error ->
                workspaceErrorResource(error.message)?.let { context.getString(it) }
                    ?: error.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.workspace_lock_save_failed)
            },
            onError = { error, message ->
                chatService.addError(
                    IllegalStateException(message, error),
                    chat.id,
                    title = context.getString(R.string.workspace_lock_save_failed),
                    affectsReply = false,
                )
            },
            onRetry = {
                val latestChat = chatService.getConversationFlow(chat.id).value
                val latestSettings = settingsStore.settingsFlow.value
                toggleWorkspaceLock(latestChat, latestSettings, workspaces)
            },
        )
    }

    internal fun changeDirectory(target: WorkspaceTarget, patch: ConversationMetadataPatch) {
        drafts.appScope.launch {
            try {
                chatService.updateConversationMetadata(_conversationId, patch, expectedWorkspace = target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportWorkspaceFailure(e)
            }
        }
    }

    fun updateConversation(newConversation: Conversation) {
        chatService.updateConversationState(_conversationId) {
            newConversation
        }
    }

    fun toggleMessageFavorite(node: MessageNode) {
        viewModelScope.launch {
            val currentlyFavorited = favoriteRepository.isNodeFavorited(_conversationId, node.id)
            if (currentlyFavorited) {
                favoriteRepository.removeNodeFavorite(_conversationId, node.id)
            } else {
                favoriteRepository.addNodeFavorite(
                    NodeFavoriteTarget(
                        conversationId = _conversationId,
                        conversationTitle = conversation.value.title,
                        nodeId = node.id,
                        node = node
                    )
                )
            }

            chatService.updateConversationState(_conversationId) { currentConversation ->
                currentConversation.copy(
                    messageNodes = currentConversation.messageNodes.map { existingNode ->
                        if (existingNode.id == node.id) {
                            existingNode.copy(isFavorite = !currentlyFavorited)
                        } else {
                            existingNode
                        }
                    }
                )
            }
        }
    }

}

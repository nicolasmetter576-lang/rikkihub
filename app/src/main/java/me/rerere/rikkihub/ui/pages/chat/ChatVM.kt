package me.rerere.rikkihub.ui.pages.chat

import me.rerere.rikkihub.ui.components.ai.LongTextRun
import me.rerere.rikkihub.data.ai.longTextKey
import kotlinx.coroutines.flow.onCompletion
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.service.ChatRequestRecovery
import me.rerere.rikkihub.data.ai.polish.PromptPolishHandler

import me.rerere.rikkihub.ui.hooks.assistantSwitchTarget
import me.rerere.rikkihub.ui.hooks.readBooleanPreference
import android.app.Application
import android.content.Context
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.saveUploadFromUri
import me.rerere.rikkihub.service.MissingAgyFile
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.NodeFavoriteTarget
import me.rerere.rikkihub.data.ai.tavern.ActiveCharacter
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FavoriteRepository
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.affectedByEdit
import me.rerere.rikkihub.service.agyRevisionText
import me.rerere.rikkihub.service.agyBodyParts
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
import java.util.Locale
import kotlin.uuid.Uuid

private const val TAG = "ChatVM"

class ChatVM internal constructor(
    id: String,
    internal val drafts: ChatDraftStore,
    /** 新会话要聊的角色；会话已经存在时不起作用。 */
    private val characterId: Uuid? = null,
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
    var chatListInitialized by mutableStateOf(false) // 聊天列表是否已经滚动到底部

    private var currentDraft by mutableStateOf<ChatDraft?>(null)
    internal val ready get() = currentDraft != null
    internal val draft get() = currentDraft!!
    internal var showingCompanion = false
    internal var argumentsConsumed = false
    val inputState get() = draft.activeInput
    internal val materialDraft get() = draft.material

    private val _promptPolishErrors = MutableSharedFlow<Throwable>(extraBufferCapacity = 4)
    val promptPolishErrors: SharedFlow<Throwable> = _promptPolishErrors.asSharedFlow()

    /** 输入框润色：用设置里的润色模型改写输入框文字（只是文字部分），可撤销。 */
    lateinit var promptPolisher: ChatInputPolisher
        private set

    internal var polishWork by mutableStateOf<LongTextRun?>(null)
        private set

    private fun polisherFor(inputState: ChatInputState) = ChatInputPolisher(
        scope = viewModelScope,
        polish = { text ->
            val current = settingsStore.settingsFlow.value
            val work = LongTextRun(longTextKey("polish", _conversationId))
            polishWork = work
            promptPolishHandler.polish(
                settings = current,
                input = text,
                context = conversation.value.currentMessages,
                conversationId = _conversationId,
                task = work.task,
            ).onCompletion { if (polishWork === work) polishWork = null }
        },
        read = { inputState.textContent.text.toString() },
        write = { inputState.textContent.setTextAndPlaceCursorAtEnd(it) },
        onError = { _promptPolishErrors.tryEmit(it) },
    )

    val voiceSession = VoiceSessionController(viewModelScope, context::getString) {
        chatService.enqueueVoiceMessage(_conversationId, it)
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
            val unsent = drafts.prepare(_conversationId)?.takeIf { saved ->
                (requested == null || requested.second == saved.assistantId) &&
                    settingsStore.settingsSnapshot().getAssistantById(saved.assistantId) != null
            }
            chatService.prepareChat(_conversationId, characterId, requested?.second, unsent)
            conversation.map { it.draftOwner }.distinctUntilChanged().collectLatest {
                val prior = currentDraft
                val editing = prior?.activeInput
                if (editing?.savingHistoryEdit == true) snapshotFlow { editing.savingHistoryEdit }.first { !it }
                val chat = conversation.value
                if (prior != null) {
                    openingHistory?.cancel()
                    promptPolisher.cancel()
                    voiceSession.stop()
                }
                val next = if (prior != null && prior.owner.chat == chat.draftOwner.chat) {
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
                if (activation.isActive && conversation.value.assistantId == target && current.getAssistantById(target) != null) {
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

    fun retryRequest(error: ChatError, recovery: ChatRequestRecovery) {
        if (recovery.pureTextWithoutTools) chatService.setPureTextWithoutTools(_conversationId, currentChatModel.value?.id)
        runUnlessCompressing { chatService.retryChatRequest(error, recovery) }
    }

    // 错误状态
    val errors: StateFlow<List<ChatError>> = chatService.errors

    fun dismissError(id: Uuid) = chatService.dismissError(id)

    fun clearAllErrors() = chatService.clearAllErrors()

    val messageQueue = chatService.getMessageQueueFlow(_conversationId)

    fun removeQueuedMessage(id: Uuid) {
        val current = currentDraft ?: return
        val chat = conversation.value
        if (current.owner.chat != chat.draftOwner.chat) return
        val withdrawn = chatService.removeQueuedMessage(_conversationId, id, recover = true) ?: return
        val text = withdrawn.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        current.withdrawn[id] = ChatInputState.Draft(
            text, text.length, text.length, withdrawn.containsQuote,
            withdrawn.parts.filterNot { it is UIMessagePart.Text }, emptyMap(),
        )
        drafts.save(chat, current)
    }

    fun beginEditQueuedMessage(id: Uuid) = chatService.beginEditQueuedMessage(_conversationId, id)

    fun finishEditQueuedMessage(id: Uuid, parts: List<UIMessagePart>?) =
        chatService.finishEditQueuedMessage(_conversationId, id, parts, chatService.chatPlanPermit(currentChatModel.value))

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
    suspend fun updateDraftFolder(folderId: Uuid?) {
        chatService.updateDraftConversationFolder(_conversationId, folderId)
    }

    // 设置聊天模型
    fun setChatModel(assistant: Assistant, model: Model, effort: String? = null, retry: ChatError? = null) {
        if (model.id != currentChatModel.value?.id) chatService.setPureTextWithoutTools(_conversationId, null)
        if (chatService.assistiveModelOverrideId(_conversationId) != null && conversation.value.cliSession == null) {
            chatService.rebindAssistiveModel(_conversationId, model.id, effort)
            if (retry != null) retryRequest(retry, ChatRequestRecovery())
        } else viewModelScope.launch {
            val saved = settingsStore.tryUpdate { it.withAssistantModel(assistant.id, model.id, effort) }
            if (saved && retry != null) retryRequest(retry, ChatRequestRecovery())
        }
    }

    /**
     * 处理消息发送
     *
     * @param content 消息内容
     * @param answer 是否触发消息生成，如果为false，则仅添加消息到消息列表中
     */
    fun handleMessageSend(content: List<UIMessagePart>, answer: Boolean = true, fromBoard: Boolean = false): Boolean {
        if (content.isEmptyInputMessage()) return false
        val owner = if (fromBoard) null else currentDraft?.owner ?: return false
        if (owner != null && owner != conversation.value.draftOwner) return false
        analytics.logEvent("ai_send_message", null)

        val permit = if (fromBoard) null else chatService.chatPlanPermit(currentChatModel.value)
        try {
            chatService.sendMessage(
                _conversationId, content, answer, permit, containsQuote = !fromBoard && inputState.containsQuote,
                expectedBranch = owner?.branch,
            )
        } catch (e: me.rerere.rikkihub.data.mutation.MutationConflictException) {
            reportMessageChangeFailure(e)
            return false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (answer) throw e
            reportMessageChangeFailure(e)
            return false
        }
        return true
    }

    private fun reportMessageChangeFailure(error: Exception) {
        val failure = when (error) {
            is ConversationBusyException -> IllegalStateException(context.getString(R.string.history_edit_busy), error)
            is me.rerere.rikkihub.data.mutation.MutationConflictException ->
                if (error.message == context.getString(R.string.agy_revision_unavailable) ||
                    error.message == context.getString(R.string.history_restore_expired)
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
        if (owner.activeInput.isEditing()) {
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
        val sid = cli.acpSessionId
        openingHistory = viewModelScope.launch {
            try {
                val current = conversation.value
                val node = current.getMessageNodeByMessageId(message.id)
                if (node?.currentMessage != message || current.draftOwner != owner.owner ||
                    current.cliSession?.agentId != CliAgent.AGY
                ) {
                    reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_changed)))
                    return@launch
                }
                if (current.isAgyLocalCommand(message.id)) {
                    reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_command)))
                    return@launch
                }
                val text = if (message.isContextCheckpoint) message.toRawText().takeIf { it.isNotBlank() } else message.agyRevisionText()
                if (text == null || CompanionRevision.of(message)?.complete == false) {
                    reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_text_only)))
                    return@launch
                }
                if (currentDraft !== owner || current.draftOwner != owner.owner) return@launch
                if (!chatService.canEditAgyHistory(current)) {
                    reportMessageChangeFailure(IllegalStateException(context.getString(R.string.agy_revision_unavailable)))
                    return@launch
                }
                if (currentDraft !== owner || source.draftOwner != owner.owner || conversation.value.draftOwner != owner.owner) return@launch
                owner.editHistory(ChatDraft.HistoryEdit(node.id, sid, message.id, text,
                    fragments = if (message.isContextCheckpoint) emptyList() else message.agyBodyParts(),
                    originalSummary = text.takeIf { message.isContextCheckpoint }))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportMessageChangeFailure(e)
            }
        }
    }

    fun handleMessageEdit(
        parts: List<UIMessagePart>,
        messageId: Uuid,
        revokeAffectedCheckpoints: Boolean = false,
        confirmedCheckpoints: List<Uuid>? = null,
        onNativeSummary: (() -> Unit)? = null,
    ) {
        val owner = currentDraft ?: return
        val input = owner.activeInput
        if (input.savingHistoryEdit || input.editingMessage != messageId) return
        val source = conversation.value
        val edit = owner.historyEdit
        if (source.draftOwner != owner.owner || edit != null &&
            !chatService.usesAgyRevision(source)
        ) {
            reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_changed)))
            return
        }
        if (edit != null) {
            val node = source.getMessageNodeByMessageId(messageId)
            if (node?.id != edit.nodeId || node.currentMessage.id != messageId ||
                edit.originalSummary != null && node.currentMessage.toRawText() != edit.originalSummary) {
                reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_changed)))
                return
            }
            if (parts.none { it is UIMessagePart.Text && it.text.isNotBlank() } || parts.any { it !is UIMessagePart.Text }) {
                reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_text_only)))
                return
            }
        }
        if (parts.isEmptyInputMessage()) return
        input.savingHistoryEdit = true
        analytics.logEvent("ai_edit_message", null)
        viewModelScope.launch {
            try {
                chatService.editMessage(
                    _conversationId, messageId, parts, revokeAffectedCheckpoints,
                    failIfMissing = true, expectedNodeId = edit?.nodeId, expectedAgySessionId = edit?.sessionId,
                    expectedAffectedCheckpoints = confirmedCheckpoints, expectedSummary = edit?.originalSummary,
                    expectedBranch = source.selectedBranch,
                )
                if (input.editingMessage == messageId && input.getContents() == parts) {
                    owner.followEdit(source, conversation.value, messageId)
                    input.clearInput()
                    drafts.save(conversation.value, owner)
                }
            } catch (e: AgyHistoryRewriter.CoveredBySummary) {
                if (currentDraft === owner && input.editingMessage == messageId && input.getContents() == parts) {
                    onNativeSummary?.invoke() ?: reportMessageChangeFailure(e)
                }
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
        onReviewCheckpoints: ((List<Uuid>) -> Unit)? = null,
    ) {
        if (original.selectIndex != updated.selectIndex) {
            if (currentDraft?.activeInput?.savingHistoryEdit == true) {
                reportMessageChangeFailure(IllegalStateException(context.getString(R.string.history_edit_finish_first)))
                return
            }
            viewModelScope.launch {
                try {
                    val source = conversation.value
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
                    chatService.selectMessageNode(
                        _conversationId, original.id, updated.selectIndex,
                        expectedCurrentId = original.currentMessage.id, expectedTargetId = updated.currentMessage.id,
                        revokeAffectedCheckpoints = revokeSummaries,
                        expectedAffectedCheckpoints = confirmedCheckpoints,
                    )
                } catch (e: AgyHistoryRewriter.CoveredBySummary) {
                    onReviewCheckpoints?.invoke(emptyList()) ?: reportMessageChangeFailure(e)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reportMessageChangeFailure(e)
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

    suspend fun forkMessage(message: UIMessage): Conversation {
        return chatService.forkConversationAtMessage(_conversationId, message.id)
    }

    fun deleteMessage(
        message: UIMessage,
        revokeAffectedCheckpoints: Boolean = false,
        onUndo: ((() -> Unit) -> Unit)? = null,
        expected: MessageNode? = null,
        checkpoints: List<Uuid>? = null,
    ) {
        val id = _conversationId
        val node = expected ?: conversation.value.getMessageNodeByMessageId(message.id) ?: return
        viewModelScope.launch {
            try {
                val undo = chatService.deleteMessage(
                    id, message.id, failIfMissing = false, revokeAffectedCheckpoints = revokeAffectedCheckpoints,
                    deleteVersion = node.messages.size > 1, expectedSelection = node.currentMessage.id,
                    expectedAffectedCheckpoints = checkpoints,
                )
                if (undo != null) onUndo?.invoke {
                    viewModelScope.launch {
                        try {
                            chatService.undoMessageDeletion(id, undo)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            reportMessageChangeFailure(e)
                        }
                    }
                }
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

    internal suspend fun inspectContext(role: String, parts: List<UIMessagePart>) =
        chatService.inspectContext(_conversationId, role, parts)

    internal suspend fun editContext(edit: me.rerere.rikkihub.service.ContextEdit) =
        chatService.editContext(_conversationId, edit)

    internal suspend fun sendPreview(parts: List<UIMessagePart>, token: String) =
        chatService.sendPreview(
            _conversationId, parts, token, chatService.chatPlanPermit(currentChatModel.value),
            containsQuote = inputState.containsQuote,
        )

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
        val files: Map<Int, Long>, val missing: MissingAgyFile,
    )

    internal var attachmentRequest by mutableStateOf<AttachmentRequest?>(null)
        private set

    private suspend fun submitAgy(
        source: Conversation, message: UIMessage, includeOnce: Boolean, reroll: Boolean,
        operation: Uuid = Uuid.random(), files: Map<Int, Long> = emptyMap(),
    ) {
        try {
            chatService.submitAgyRequest(source, message, operation, includeOnce, reroll, files)
        } catch (missing: MissingAgyFile) {
            attachmentRequest = AttachmentRequest(source, message, operation, includeOnce, reroll, files, missing)
        }
    }

    internal fun replaceMissingAttachment(uri: android.net.Uri?) {
        val request = attachmentRequest ?: return
        attachmentRequest = null
        if (uri == null) return
        viewModelScope.launch {
            try {
                val file = filesManager.saveUploadFromUri(uri)
                submitAgy(request.source, request.message, request.includeOnce, request.reroll, request.operation,
                    request.files + (request.missing.index to file.id))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                chatService.addError(error, request.source.id, title = context.getString(R.string.error_title_operation))
            }
        }
    }

    fun regenerateAtMessage(
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true,
        includeOnce: Boolean = false,
    ) {
        analytics.logEvent("ai_regenerate_at_message", null)
        val source = conversation.value
        if (source.cliSession?.agentId == CliAgent.AGY && regenerateAssistantMsg) {
            val original = chatService.regenerationSource(source.id) ?: source
            viewModelScope.launch {
                try {
                    submitAgy(original, message, includeOnce, reroll = false)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    chatService.addError(error, original.id, title = context.getString(R.string.error_title_regenerate_message))
                }
            }
            return
        }
        runUnlessCompressing { chatService.regenerateAtMessage(_conversationId, message, regenerateAssistantMsg,
            chatService.chatPlanPermit(currentChatModel.value), includeOnce = includeOnce) }
    }

    /** 重掷最新一条用户消息的骰子并重新生成回复。 */
    fun rerollDice(messageId: Uuid) {
        val source = conversation.value
        viewModelScope.launch {
            try {
                if (source.cliSession?.agentId == CliAgent.AGY) {
                    val selected = source.getMessageNodeByMessageId(messageId)?.currentMessage ?: return@launch
                    submitAgy(source, selected, includeOnce = false, reroll = true)
                } else chatService.rerollDice(source.id, messageId, chatService.chatPlanPermit(currentChatModel.value))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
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
                _conversationId, target.tool.toolCallId, approved, reason, answer,
                messageId = target.messageId, partIndex = target.partIndex,
                expectedScriptSha256 = script?.pendingSnapshot?.scriptSha256 ?: script?.scriptSha256,
                siwcPermit = chatService.chatPlanPermit(currentChatModel.value),
            )
        }
    }

    fun stopGeneration() {
        viewModelScope.launch {
            chatService.stopGeneration(_conversationId)
        }
    }

    // ---- 工作区 CLI ----

    val cliProcessState get() = chatService.cliProcessState

    /** null draft means the user entered through the context menu, without submitting the composer. */
    internal suspend fun compactCli(
        revision: Long,
        draft: List<UIMessagePart>?,
        decide: suspend (String, Boolean) -> Boolean?,
        useAppSummary: Boolean = false,
    ): Boolean {
        val first = draft?.firstOrNull() as? UIMessagePart.Text
        val task = first?.text?.let(CliInput::arguments).orEmpty()
        val followUp = if (draft == null || task.isEmpty()) emptyList() else {
            val chat = conversation.value
            val mode = chatService.resolveCliProfileMode(chat)
                ?: throw IllegalStateException(context.getString(R.string.cli_error_agent_missing))
            val taskParts = listOf(UIMessagePart.Text(task)) + draft.drop(1)
            val noHistory = chat.cliSummaryRange().isEmpty()
            val native = mode == AgyProfileMode.RAW_AGY && chat.cliSession?.acpSessionId != null &&
                !chat.cliSession.needsHistorySeed && cliProcessState.value?.takeIf {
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
                return handleMessageSend(if (noHistory) taskParts else draft)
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
        if (freehand && assistant?.workspaceId == null) {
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
                        expectedWorkspaceId = assistant?.workspaceId?.toString().takeIf { freehand },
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
        val usesShared = assistant?.workspaceId == null
        chatService.prepareNewCliConversation(newId, agentId?.let {
            me.rerere.rikkihub.data.cli.CliAgent.initialSession(
                agentId = it,
                defaultPermissionMode = currentSettings.defaultCliPermissionMode,
                assistantPermissionMode = assistant?.defaultCliPermissionMode,
                currentPermissionMode = current.cliSession?.permissionMode,
                agentDefaults = currentSettings.cliAgentDefaults,
                usesSharedWorkspace = usesShared,
                freehandWorkspaceId = if (freehand) requireNotNull(assistant?.workspaceId).toString() else null,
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

    fun setCliConfigOption(configId: String, value: String) =
        changeCliOption { chatService.setCliConfigOption(it, configId, value) }

    fun setCliModel(modelId: String) = changeCliOption { chatService.setCliModel(it, modelId) }

    fun setCliMode(modeId: String) = changeCliOption { chatService.setCliMode(it, modeId) }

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

    fun runCliShellCommand(command: String, onAccepted: () -> Unit) = viewModelScope.launch {
        runCatching { chatService.runCliShellCommand(_conversationId, command) }
            .onSuccess { onAccepted() }
            .onFailure {
                if (it is CancellationException) throw it
                chatService.addError(it, _conversationId, title = context.getString(me.rerere.rikkihub.R.string.error_title_cli))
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
            chatService.moveConversationToAssistant(conversation.id, targetAssistantId)
            if (conversation.id == _conversationId) {
                settingsStore.updateAssistant(targetAssistantId)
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

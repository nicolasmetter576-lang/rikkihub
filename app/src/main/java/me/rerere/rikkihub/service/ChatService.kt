package me.rerere.rikkihub.service

import me.rerere.ai.ui.CodemodeApprovalGrant
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.canResumeUnexecuted
import me.rerere.ai.ui.extractMessageTitle
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeToolRunner
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.ai.tools.promptLanguage
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.BookLockPrompts
import me.rerere.rikkihub.data.book.history.HistorySource
import me.rerere.ai.provider.providers.deepseek.willInjectDeepSeekNativeTitle
import me.rerere.rikkihub.data.ai.executeDeepSeekNativeTitle
import me.rerere.rikkihub.data.ai.fallbackTruncatedTitle
import me.rerere.rikkihub.data.ai.resolveDeepSeekTitleSource
import me.rerere.rikkihub.data.ai.selectMessagesForDeepSeekTitle
import me.rerere.rikkihub.data.ai.wrapOrSelf
import me.rerere.rikkihub.data.ai.UsageTag
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.workspace.WorkspaceFileSnapshotTransformer
import me.rerere.rikkihub.data.workspace.withWorkspaceFileSnapshot
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.cli.AcpException
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpOpenResult
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AcpPermissionOutcome
import me.rerere.rikkihub.data.cli.AcpPermissionRequest
import me.rerere.rikkihub.data.cli.AcpSession
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.ActiveTurnContext
import me.rerere.rikkihub.data.cli.AgyContextPreview
import me.rerere.rikkihub.data.cli.AgyContextSection
import me.rerere.rikkihub.data.cli.AgyGuardConfig
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AgyGuardEvalContext
import me.rerere.rikkihub.data.cli.AgyGuardEvaluator
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgyRuntimeAlignment
import me.rerere.rikkihub.data.cli.AgySelfTestItem
import me.rerere.rikkihub.data.cli.AgySelfTestReport
import me.rerere.rikkihub.data.cli.AgyTranscriptStepDetail
import me.rerere.rikkihub.data.cli.AgyTranscriptTrace
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliApprovalDecision
import me.rerere.rikkihub.data.cli.CliBusyException
import me.rerere.rikkihub.data.cli.CliHistory
import me.rerere.rikkihub.data.cli.CliHistoryPrompt
import me.rerere.rikkihub.data.cli.CliHookDependencyMissingException
import me.rerere.rikkihub.data.cli.CliLaunch
import me.rerere.rikkihub.data.cli.CliNotInstalledException
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.CliRemoteWorkspaceUnsupportedException
import me.rerere.rikkihub.data.cli.CliSkills
import me.rerere.rikkihub.data.cli.CliTavernAdapter
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.ai.ui.stripMessageTitle
import me.rerere.ai.ui.displayTextOf
import me.rerere.ai.core.TokenUsage
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.classifyProviderFinishReason
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.ui.limitContext
import me.rerere.ai.provider.WorkspaceToolWirePolicy
import me.rerere.common.android.Logging
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.ai.claudelife.CacheWarmRequest
import me.rerere.ai.claudelife.CacheWarmStatus
import me.rerere.ai.claudelife.cacheWarmPrefixIntact
import me.rerere.rikkihub.claudelife.ClaudeLifeManager
import me.rerere.rikkihub.claudelife.cacheWarmGoogleProtocolChange
import me.rerere.rikkihub.data.ai.ProviderRequestObserver
import me.rerere.rikkihub.data.ai.GenerationAttemptProtocolException
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.tools.ChatToolFactory
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkihub.data.ai.tools.ToolCategory
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager
import me.rerere.ai.util.encodeLocalImageBase64
import me.rerere.rikkihub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.ai.transformers.VisualPass
import me.rerere.rikkihub.data.ai.transformers.readBoundedDocumentText
import me.rerere.rikkihub.data.workspace.resolveCliGuestPath
import me.rerere.rikkihub.data.workspace.resolveSafeLocalFile
import me.rerere.rikkihub.data.ai.transformers.OcrTransformer
import me.rerere.rikkihub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkihub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkihub.data.ai.tavern.ActivationRecord
import me.rerere.rikkihub.data.ai.tavern.ActiveCharacter
import me.rerere.rikkihub.data.ai.tavern.GreetingBuilder
import me.rerere.rikkihub.data.ai.tavern.PreparedTurn
import me.rerere.rikkihub.data.ai.tavern.RikkihubMacros
import me.rerere.rikkihub.data.ai.tavern.TavernInputProcessor
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.ai.dice.DiceResult
import me.rerere.rikkihub.data.ai.dice.DiceTransformer
import me.rerere.rikkihub.data.ai.qubagu.Qubagu
import me.rerere.rikkihub.data.ai.qubagu.QubaguOutputTransformer
import me.rerere.rikkihub.data.ai.qubagu.QubaguRefiner
import me.rerere.rikkihub.data.ai.qubagu.QubaguRecord
import me.rerere.rikkihub.data.ai.qubagu.QubaguRefineException
import me.rerere.rikkihub.data.ai.qubagu.withQubagu
import me.rerere.rikkihub.data.ai.qubagu.withQubaguRecord
import me.rerere.rikkihub.data.ai.tavern.TavernRegexOutputTransformer
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tavern.TurnPreparation
import me.rerere.rikkihub.data.ai.tavern.TurnRequest
import me.rerere.rikkihub.data.ai.transformers.MessageTitleConventionTransformer
import me.rerere.rikkihub.data.ai.transformers.MessageTitleTransformer
import me.rerere.rikkihub.data.ai.transformers.TimeReminderTransformer
import me.rerere.tavern.core.GenerationType
import me.rerere.rikkihub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkihub.data.event.AppEvent
import me.rerere.rikkihub.data.event.AppEventBus
import me.rerere.rikkihub.data.assistive.AssistivePostAction
import me.rerere.rikkihub.data.assistive.AssistiveQuickInstruction
import me.rerere.rikkihub.data.assistive.MAX_ASSISTIVE_TEMPLATE_LENGTH
import me.rerere.rikkihub.data.assistive.assistiveAssistant
import me.rerere.rikkihub.data.assistive.assistiveChatModel
import me.rerere.rikkihub.data.repository.NoteRepository
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.datastore.getCurrentChatModel
import me.rerere.rikkihub.data.ai.tools.finishInterruptedSubagentTool
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FileManagerService
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.files.extractUploadRelativePath
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.promptLibraryIds
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.appendClearContextCheckpoint
import me.rerere.rikkihub.data.model.fillModelSnapshots
import me.rerere.rikkihub.data.model.insertContextCheckpoint
import me.rerere.rikkihub.data.model.lastContextTokens
import me.rerere.rikkihub.data.model.legacyMainPrompt
import me.rerere.rikkihub.data.model.pendingToolCalls
import me.rerere.rikkihub.data.model.localFileUrls
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.mutation.ConversationVersion
import me.rerere.rikkihub.data.mutation.ConversationBusyException
import me.rerere.rikkihub.data.mutation.ConversationCommandApplier
import me.rerere.rikkihub.data.mutation.ConversationCommandContext
import me.rerere.rikkihub.data.mutation.ConversationHostIds
import me.rerere.rikkihub.data.mutation.ConversationMutationCommand
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FolderRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceDeviceUsage
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceOperationKind
import me.rerere.rikkihub.data.workspace.WorkspacePolicyCancellationException
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.utils.applyPlaceholders
import me.rerere.rikkihub.data.ai.AutoCompressMode
import me.rerere.rikkihub.data.ai.CarryOriginalsMode
import me.rerere.rikkihub.data.ai.CompressionRequestLimitException
import me.rerere.rikkihub.data.ai.CompressionRunResult
import me.rerere.rikkihub.data.ai.CompressionTimeoutException
import me.rerere.rikkihub.data.ai.CompressionToolCallException
import me.rerere.rikkihub.data.ai.CompressionSummaryTruncatedException
import me.rerere.rikkihub.data.ai.prompts.IN_TURN_CONTINUATION_FOCUS
import me.rerere.rikkihub.data.ai.parallelToolCallsPrompt
import me.rerere.rikkihub.data.ai.prompts.buildChunkFinalPrompt
import me.rerere.rikkihub.data.ai.prompts.buildChunkStagePrompt
import me.rerere.rikkihub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkihub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkihub.data.ai.prompts.builtInCompressStructure
import me.rerere.tavern.prompt.AssembledItem
import me.rerere.tavern.prompt.PromptMarkers
import me.rerere.tavern.token.TokenCounter
import me.rerere.ai.util.isContextLengthError
import me.rerere.ai.core.sum
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private const val TAG = "ChatService"
private const val MAX_ERRORS = 50
// 等用户处理 CLI 审批卡的上限：到时按拒绝处理（前台通知一直挂着，不能无限等）
private const val CLI_APPROVAL_TIMEOUT_MS = 30 * 60_000L

internal fun backgroundTextGenerationParams(
    model: Model,
    conversationId: Uuid? = null,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
).let { params ->
    // Known background requests belong to their conversation; independent callers
    // keep the SDK default (including its manual-session-header compatibility).
    if (conversationId != null) params.copy(sessionId = conversationId.toString()) else params
}

internal fun buildAssistiveActivityFlow(
    activeReplyJobs: Flow<Map<Uuid, Uuid>>,
    pendingApprovalSessions: Flow<Set<ConversationSession>>,
): Flow<AssistiveChatActivity> = combine(activeReplyJobs, pendingApprovalSessions) { generating, pendingSessions ->
    val pendingIds = if (pendingSessions.isEmpty()) {
        emptySet()
    } else {
        pendingSessions.mapTo(HashSet(pendingSessions.size)) { it.id }
    }
    AssistiveChatActivity(generating.keys, pendingIds)
}.distinctUntilChanged()

internal fun requireTitleGenerationTarget(
    model: Model?,
    providerForModel: (Model) -> ProviderSetting?,
    missingModelMessage: String,
    missingProviderMessage: String,
): Pair<Model, ProviderSetting> {
    val resolvedModel = model ?: throw IllegalStateException(missingModelMessage)
    val provider = providerForModel(resolvedModel) ?: throw IllegalStateException(missingProviderMessage)
    return resolvedModel to provider
}

// 只认 fork 自己生成的序号：紧贴标题末尾、前面不是空白。「Notes (2024)」这类标题里的数字不当序号
private val forkTitleSuffixRegex = Regex("""(?<=\S)\((\d+)\)$""")

internal fun forkConversationTitle(sourceTitle: String, existingTitles: Set<String>): String {
    // 原会话还没有标题时保持为空，交给自动生成
    if (sourceTitle.isBlank()) return ""
    // 源标题已带 (N) 时递增序号，避免多次 fork 后叠成 xxx(1)(1)
    val suffix = forkTitleSuffixRegex.find(sourceTitle)
    val baseTitle = suffix?.let { sourceTitle.removeRange(it.range) } ?: sourceTitle
    val start = suffix?.groupValues?.get(1)?.toIntOrNull()?.plus(1) ?: 1
    return generateSequence(start) { it + 1 }
        .map { "$baseTitle($it)" }
        .first { it !in existingTitles }
}

internal fun createForkConversation(
    source: Conversation,
    messageNodes: List<MessageNode>,
    existingTitles: Set<String> = emptySet(),
    remoteWorkspace: Boolean = false,
): Conversation = Conversation(
    id = Uuid.random(),
    assistantId = source.assistantId,
    title = forkConversationTitle(source.title, existingTitles),
    messageNodes = messageNodes,
    customSystemPrompt = source.customSystemPrompt,
    modeInjectionIds = source.modeInjectionIds,
    lorebookIds = source.lorebookIds,
    diceIds = source.diceIds,
    workspaceCwd = source.workspaceCwd,
    workspaceCwdScoped = source.workspaceCwdScoped,
    folderId = source.folderId,
    // 同一个 CLI、权限和模型设置，但另开 CLI 会话（带上复制过来的前文），两个分叉互不干扰；远程工作区直接落普通对话
    cliSession = if (remoteWorkspace) null else source.cliSession?.reset(),
)

internal fun createCompressedConversation(
    source: Conversation,
    messageNodes: List<MessageNode>,
    existingTitles: Set<String> = emptySet(),
): Conversation = Conversation(
    id = Uuid.random(),
    assistantId = source.assistantId,
    title = forkConversationTitle(source.title, existingTitles),
    messageNodes = messageNodes,
    customSystemPrompt = source.customSystemPrompt,
    modeInjectionIds = source.modeInjectionIds,
    lorebookIds = source.lorebookIds,
    diceIds = source.diceIds,
    workspaceCwd = source.workspaceCwd,
    workspaceCwdScoped = source.workspaceCwdScoped,
    folderId = source.folderId,
    tavernMetadata = source.tavernMetadata,
    characterId = source.characterId,
    compression = source.compression,
    cliSession = null,
)

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
    /** 为 false 时回复本身不受影响（标题生成失败、工具不可用提醒），悬浮窗不把它当成这一轮失败 */
    val affectsReply: Boolean = true,
)

/** A failed CLI turn fixed by running [command] in the terminal of [workspaceId] ([solution] says which kind). */
class CliTurnException(
    message: String,
    val solution: ChatErrorSolution,
    val workspaceId: String,
    val command: String,
    cause: Throwable,
) : IllegalStateException(message, cause)

enum class ChatErrorSolution {
    CheckFastModelSettings,
    /** Open the workspace terminal on the conversation's CLI login command. */
    CliLogin,
    /** Open the workspace terminal on the conversation's CLI install command. */
    CliInstall,
    /** Open the workspace detail page to repair missing rootfs or working directory. */
    WorkspaceDetail,
    /** The reply overflowed the context window: compress the history, then regenerate. */
    CompressAndRetry,
}

/**
 * 会话归属助手缺失/被删（边界）：本轮不恢复任何工作区工具，明确失败。
 * 不同于普通非法输入——不暗示用户操作可修；调用方按生成错误上报。
 */
internal class ConversationAssistantUnavailableException(
    conversationId: Uuid,
    assistantId: Uuid,
) : IllegalStateException(
    "assistant $assistantId of conversation $conversationId is unavailable " +
        "(deleted or unknown); workspace tools will not be restored for this run"
)

/**
 * 生成 run 途中会话助手的工作区归属改变（边界）：本 run 的 prompt/已签发
 * 工具与旧工作区绑定，静默继续只会以旧归属执行新请求。显式终止本 run，
 * 用户重新发送即以新归属开新 run。在途工具由 settings watcher 的政策取消
 * 处理（不 pause 队列）。
 */
internal class ConversationWorkspaceReboundException(
    conversationId: Uuid,
    initialWorkspaceId: Uuid?,
    currentWorkspaceId: Uuid?,
) : IllegalStateException(
    "workspace binding of conversation $conversationId changed mid-run " +
        "($initialWorkspaceId -> $currentWorkspaceId); aborting this run"
)

/**
 * 生成任务结束是否暂停队列。政策取消（gate 禁用/结构变更/助手重绑
 * 工作区导致的在途终止）不是用户停止，不能 pause——未开始的禁用调用由
 * pending 清理写实。独立成内部函数以便 JVM 单测精确覆盖。
 */
internal fun shouldPauseQueueOnGenerationFinished(cause: Throwable?): Boolean =
    cause != null && !cause.isWorkspacePolicyCancellation()

private val inputTransformers by lazy {
    listOf(
        TimeReminderTransformer,
        DocumentAsPromptTransformer,
        WorkspaceFileSnapshotTransformer,
        OcrTransformer,
    )
}

internal data class AssistiveChatActivity(
    val generating: Set<Uuid> = emptySet(),
    val awaitingApproval: Set<Uuid> = emptySet(),
)

internal class AssistiveBindingException(override val message: String) : IllegalStateException(message)

internal fun requireAssistiveChatModel(settings: Settings, id: Uuid, missingMessage: () -> String): Model =
    settings.assistiveChatModel(id) ?: throw AssistiveBindingException(missingMessage())

internal fun chatInputBudget(settings: Settings, assistant: Assistant, overrideId: Uuid?, missingMessage: () -> String): Int? {
    val model = overrideId?.let { requireAssistiveChatModel(settings, it, missingMessage) }
        ?: settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
        ?: return null
    return compressionInputBudget(model, assistant.maxTokens)
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val generationLoop: GenerationLoop,
    private val translationHandler: TranslationHandler,
    private val templateTransformer: TemplateTransformer,
    private val providerManager: ProviderManager,
    private val chatToolFactory: ChatToolFactory,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val workspaceRepository: WorkspaceRepository,
    private val folderRepository: FolderRepository,
    private val persistentBashSessionManager: WorkspacePersistentBashSessionManager,
    private val claudeLifeManager: ClaudeLifeManager,
    /**
     * 设备目录 busy 探针桥（可选；生产由 Koin 注入）。init 中注册
     * [isWorkspaceBusy]，由 WorkspaceDeviceDirectoryService.rejectIfBusy
     * 在 admissionMutex 内非 suspend 消费——覆盖 gate 册表看不到的
     * 「已派发未准入生成」与「无 job 的待审批」两缝。约定见
     * /tmp/workspace-direct/busy-api.txt。
     */
    private val workspaceDeviceUsage: WorkspaceDeviceUsage? = null,
    private val tavernRuntime: TavernRuntime = TavernRuntime(),
    private val characterRepository: CharacterRepository? = null,
    private val usageRecorder: UsageRecorder? = null,
    /** Collects sent attachments into the file manager library. */
    private val fileManager: FileManagerService? = null,
    /** Workspace CLI agents (ACP); null in tests that never open a CLI chat. */
    private val acpSessionManager: AcpSessionManager? = null,
    private val skillManager: SkillManager? = null,
    /** 作品的版本史：一轮生成结束后收尾逐处审阅的记录（null：测试里不开作品）。 */
    private val bookHistory: BookHistory? = null,
    private val noteRepository: NoteRepository,
    private val agyGuardConfigStore: AgyGuardConfigStore = AgyGuardConfigStore(),
    private val agyProfileStore: AgyProfileStore? = null,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)

    // 统一会话管理
    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()

    private val runtimeGate get() = workspaceRepository.runtimeGate

    /** gate 变更前回调的注销函数（cleanup 时解除注册）。 */
    private val workspaceBeforeChangeUnregister: () -> Unit

    /** busy 探针注册注销函数（未注入 usage 时为 no-op）。 */
    private val workspaceDeviceUsageUnregister: () -> Unit

    private val turnPreparation = TurnPreparation(tavernRuntime)
    private val tavernInput = TavernInputProcessor(tavernRuntime)
    private val qubagu = Qubagu(tavernRuntime.regexFactory)
    private val qubaguRefiner = QubaguRefiner(qubagu, providerManager, usageRecorder)
    private val tavernRegexOutputTransformer = TavernRegexOutputTransformer(tavernRuntime)
    private val outputTransformers = listOf(
        ThinkTagTransformer,
        MessageTitleTransformer,
        Base64ImageToLocalFileTransformer,
        tavernRegexOutputTransformer,
        QubaguOutputTransformer(qubagu, qubaguRefiner),
    )

    init {
        // claudelife：会话删除 → 立即停止该会话保活并取消在途重放。
        appScope.launch {
            conversationRepo.deletedConversationIds.collect { id ->
                stopCacheWarm(id, "conversation deleted")
                clearConversationErrors(id)
                runCatching { acpSessionManager?.closeConversation(id) }
                runCatching { agyProfileStore?.delete(id.toString()) }
            }
        }

        // workspace 配置发布前（victim 取消之前）立即停关联会话的保活并封锁
        // 本轮次——补「无 run 也可封锁」的能力缺口；同步、纯内存，绝不 suspend。
        workspaceBeforeChangeUnregister = runtimeGate.addOnBeforeChangeListener { change ->
            sessionsBoundToWorkspace(change.workspaceId).forEach { session ->
                session.cacheWarmer?.stop(
                    "workspace policy changed",
                    blockGeneration = true,
                )
            }
        }

        // 设备连接结构变更的 busy 探针：纯内存、非 suspend、无 gate 重入
        // （消费点在 admissionMutex 内），抛异常由 usage 桥按 busy 处理。
        workspaceDeviceUsageUnregister = workspaceDeviceUsage
            ?.registerProbe("chat-service") { workspaceId ->
                isWorkspaceBusy(workspaceId)
            } ?: {}

        // workspace 配置发布结束后（含 committed=false——epoch 已 bump）
        // 给关联会话排 pending 清理。committed=false 也要修：门已换代，按最新状态
        // 复核是幂等收敛，不做会留下新纪元下的旧 pending。
        appScope.launch {
            runtimeGate.changes.collect { event ->
                sessionsBoundToWorkspace(event.workspaceId).forEach { session ->
                    session.cacheWarmer?.stop(
                        "workspace policy changed",
                        blockGeneration = true,
                    )
                    scheduleWorkspacePendingRepair(
                        session.id,
                        "workspace config changed (ws=${event.workspaceId}, " +
                            "affected=${event.affectedStableIds}, committed=${event.committed})",
                    )
                }
            }
        }

        // 助手 workspaceId 变更 / 全局 toolOverrides 变化（Room 不触发，
        // 只能靠 settingsFlow 差分）→ 停关联 warmer + 排 pending 清理。
        // 第一帧只作基线，不把应用启动当成配置变更。
        appScope.launch {
            var previous: Settings? = null
            settingsStore.settingsFlow.collect { settings ->
                val old = previous
                previous = settings
                if (old != null) onSettingsPossiblyChanged(old, settings)
            }
        }
    }

    /**
     * 会话当前归属工作区 id（精确归属，不回落）：
     * conversation.assistantId → settings.getAssistantById → workspaceId。
     * 助手缺失 → null（不借全局助手归属，避免错误恢复其他工作区的调用）。
     */
    private fun sessionWorkspaceId(session: ConversationSession, settings: Settings): String? =
        settings.getAssistantById(session.state.value.assistantId)
            ?.workspaceId?.toString()

    private fun sessionsBoundToWorkspace(workspaceId: String): List<ConversationSession> {
        val settings = settingsStore.settingsFlow.value
        return sessions.values.filter { session ->
            sessionWorkspaceId(session, settings) == workspaceId
        }
    }

    private val assistiveBoundModelMap = object : LinkedHashMap<Uuid, Uuid>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uuid, Uuid>?): Boolean = size > 32
    }

    /**
     * 该工作区当前是否存在「gate 册表之外仍属忙碌」的会话（设备连接结构
     * 变更 busy 探针；非 suspend、纯内存、无 I/O）。
     *
     * gate 的 GENERATION op 覆盖「admission 到 turn 收尾」区间；这里补
     * 两个缝：
     *  - 生成 job 已占槽（dispatch 决定派发）但尚未走到 admission：
     *    `session.getJob() != null` 即算忙（含排队中的修复/审批 job，
     *    偏保守但 fail-closed）。
     *  - 待审批工具（!isExecuted 且 approvalState is Pending）挂在会话
     *    树上、期间无 job 在跑：审批一旦通过将继续本 turn 的生成，此刻
     *    改设备连接会让恢复的工具拿新结构执行旧签发 → 按忙拒绝。
     * 归属按助手最新 workspaceId 映射（同一 settings 快照，不重查 DB）。
     */
    fun isWorkspaceBusy(workspaceId: String): Boolean {
        val settings = settingsStore.settingsFlow.value
        return sessions.values.any { session ->
            sessionWorkspaceId(session, settings) == workspaceId &&
                (session.getJob() != null || session.hasPendingToolApprovals())
        }
    }

    private fun onSettingsPossiblyChanged(old: Settings, new: Settings) {
        val overridesChanged = old.toolOverrides != new.toolOverrides
        val mcpChanged = old.mcpServers != new.mcpServers
        val globalPromptChanged = old.promptTemplateId != new.promptTemplateId || old.promptTemplates != new.promptTemplates ||
            old.displaySetting.userNickname != new.displaySetting.userNickname
        sessions.values.forEach { session ->
            val assistantId = session.state.value.assistantId
            val oldAssistant = old.getAssistantById(assistantId)
            val newAssistant = new.getAssistantById(assistantId)
            val oldWs = oldAssistant?.workspaceId
            val newWs = newAssistant?.workspaceId
            val assistantMcpChanged = oldAssistant?.mcpServers != newAssistant?.mcpServers
            // 提示词模板影响所有请求（不只绑定了工作区的）：复核保活，模板指纹变了才会停。
            if (globalPromptChanged || oldAssistant?.promptTemplateId != newAssistant?.promptTemplateId) {
                session.cacheWarmer?.revalidate()
            }
            val bound = newWs != null || oldWs != null
            if (!bound) return@forEach
            if (oldWs != newWs || overridesChanged || mcpChanged || assistantMcpChanged) {
                session.cacheWarmer?.stop(
                    "workspace binding changed",
                    blockGeneration = true,
                )
                if (mcpChanged || assistantMcpChanged) {
                    scheduleWorkspacePendingRepair(session.id, "mcp config changed")
                }
                // 归属改绑（不只是 overrides 改名）：本会话在途的生成/工具
                // 仍按旧工作区签发，必须终止——同 bound 面只精确到"会话级"，
                // 不动绑定同一旧工作区的其他会话。用政策取消原因使
                // onGenerationFinished 不 pause 队列（非用户停止）；后继
                // 任务与清理仍走 setJob/前任 join 排序链。
                if (oldWs != newWs) {
                    session.cancelJobs(
                        WorkspacePolicyCancellationException(
                            oldWs?.toString() ?: newWs.toString()
                        )
                    )
                    appScope.launch {
                        acpSessionManager?.closeConversation(session.id)
                        val newWsRemote = newWs?.let { isRemoteWorkspace(it) } == true
                        updateSessionMetadata(
                            session.id,
                            update = { current ->
                                current.copy(
                                    workspaceCwd = null,
                                    workspaceCwdScoped = true,
                                    cliSession = when {
                                        newWs == null -> current.cliSession
                                        newWsRemote -> null
                                        else -> current.cliSession?.reset()
                                    },
                                )
                            },
                            persist = { updated ->
                                conversationRepo.updateWorkspaceCwd(session.id, updated.workspaceCwd)
                                conversationRepo.updateWorkspaceCwdScoped(session.id, updated.workspaceCwdScoped)
                                if (newWs != null) {
                                    conversationRepo.updateCliSession(session.id, updated.cliSession)
                                }
                            },
                        )
                    }
                }
                scheduleWorkspacePendingRepair(
                    session.id,
                    if (oldWs != newWs) {
                        "assistant workspace changed ($oldWs -> $newWs)"
                    } else {
                        "tool overrides changed"
                    },
                )
            }
        }
    }

    /**
     * 会话缓存保活状态（claudelife）。会话未装载或无 warmer 时为 null（UI 显示「未启用」）。
     */
    fun getCacheWarmStatusFlow(conversationId: Uuid): StateFlow<CacheWarmStatus>? =
        sessions[conversationId]?.cacheWarmer?.status

    /**
     * 会话缓存保活状态流（App / Web 共用）。会话装载与否都能订阅：
     * 未装载或会话被回收时发 [CacheWarmStatus.Inactive]；装载后跟随该会话 warmer。
     * 全局关闭时恒为 Inactive（warmer 关闭即停，状态自然回落）。
     */
    fun observeCacheWarmStatus(conversationId: Uuid): Flow<CacheWarmStatus> =
        _sessionsVersion.flatMapLatest {
            sessions[conversationId]?.cacheWarmer?.status ?: flowOf(CacheWarmStatus.Inactive())
        }.distinctUntilChanged()

    /** 与 [CacheWarmStatus.Scheduled.nextWarmAtMs] 同一单调时钟的当前毫秒值。 */
    fun cacheWarmNowMs(): Long = claudeLifeManager.nowMs()

    /** 会话被删除等使旧基线失效的操作：立即停止该会话的保活任务。 */
    fun stopCacheWarm(conversationId: Uuid, reason: String) {
        sessions[conversationId]?.cacheWarmer?.stop(reason, blockGeneration = true)
    }

    /**
     * 会话层结构性修改（编辑/删除消息、切换分支、压缩等）后的上下文复核：
     * 旧基线前缀已改变 → 停止；只是追加 → 保留。
     */
    private fun revalidateCacheWarm(conversationId: Uuid) {
        sessions[conversationId]?.cacheWarmer?.revalidate()
    }

    /** 一次请求用到两个作用域的模板：助手的（外层工具说明、系统提示）和全局的（搜索工具、每轮标题、持久化默认文本）。 */
    private fun promptFingerprint(settings: Settings, assistant: Assistant): String =
        "${settings.promptTexts(assistant).fingerprint}/${settings.promptTexts(null).fingerprint}"

    /**
     * 上下文有效性：返回 null 表示基线仍适用，否则返回失效原因。
     * 结合 rikki 的内容/版本（消息 id/角色/parts 前缀比较）与会话当前的
     * 助手、模型、system prompt 等明确的请求来源，而不是对象引用恒等。
     */
    private fun cacheWarmContextCheck(
        conversationId: Uuid,
        baseline: List<UIMessage>,
        modelId: Uuid,
        modelOverrideId: Uuid?,
        assistantId: Uuid,
        systemPrompt: String?,
        assistantPromptPreset: me.rerere.tavern.prompt.PromptPreset,
        assistantTavernMode: Boolean,
        requestProvider: ProviderSetting,
        // 本 attempt 实际捕获的 wire 策略（workspaceId/policyEpoch 快照），
        // 由 requestObserver 在 provider 请求开始侧从 params 取——不是生成启动时
        // 的旧 workspace，重试 attempt 各自带自己的捕获值。
        requestPolicy: WorkspaceToolWirePolicy?,
        // observer 启动时刻捕获的全局别名表指纹。isCurrent 在 replay 前
        // 同步复核——只靠异步 settingsFlow watcher 会让旧 observer 先 start；
        // epoch 只覆盖 Room 触发的 enablement，不覆盖 workspaceId 改绑与
        // toolOverrides 改名，这两项必须在本闭包内与实际值比较。
        requestToolOverrides: Map<String, ToolOverride>,
        // 本次请求用到的提示词模板指纹（助手作用域加全局作用域）；模板或用到的昵称变了，旧请求不再适用。
        requestPromptFingerprint: String,
    ): () -> String? = check@{
        val session = sessions[conversationId] ?: return@check "session released"
        val conversation = session.state.value
        if (conversation.assistantId != assistantId) return@check "assistant changed"
        if (conversation.customSystemPrompt != systemPrompt) return@check "conversation system prompt changed"
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(conversation.assistantId)
            ?: return@check "assistant removed"
        if (assistant.promptPreset != assistantPromptPreset) return@check "assistant system prompt changed"
        if (assistant.tavernMode != assistantTavernMode) return@check "assistant tavern mode changed"
        val currentModelId = session.generationModelOverrideId() ?: assistant.chatModelId ?: settings.chatModelId
        if (currentModelId != modelId) return@check "conversation model changed"
        if (modelOverrideId != null) {
            if (settings.assistiveChatModel(modelId) == null) return@check "model or provider unavailable"
        } else if (settings.findModelById(modelId) == null) return@check "model removed"
        cacheWarmGoogleProtocolChange(requestProvider, currentModelId, settings)?.let { return@check it }
        if (!cacheWarmPrefixIntact(baseline, conversation.currentMessages)) {
            return@check "baseline messages modified"
        }
        if (compressedAfterBaseline(baseline, conversation.currentMessages)) {
            return@check "context compressed"
        }
        // 当前归属与捕获归属逐字比对——request 无策略（无工作区）时
        // 捕获侧为 null；两边都是 String?，不等即失配（null→非 null 的绑定
        // 新增也算 workspace binding changed）。
        if (assistant.workspaceId?.toString() != requestPolicy?.workspaceId) {
            return@check "workspace binding changed"
        }
        val capturedOverridesFingerprint = requestPolicy?.toolOverridesFingerprint
        if ((capturedOverridesFingerprint != null &&
                me.rerere.rikkihub.data.ai.tools.toolOverridesFingerprint(settings.toolOverrides) !=
                capturedOverridesFingerprint) || settings.toolOverrides != requestToolOverrides
        ) {
            return@check "tool overrides changed"
        }
        if (promptFingerprint(settings, assistant) != requestPromptFingerprint) {
            return@check "prompt template changed"
        }
        // 捕获 policyEpoch 与当前 epoch 等值比对（warmer/observer 只比
        // policyEpoch）。无捕获（无工作区请求）→ 跳过；策略已换代 → 停任务并封轮次。
        val capturedWorkspaceId = requestPolicy?.workspaceId
        val capturedEpoch = requestPolicy?.policyEpoch
        if (capturedWorkspaceId != null && capturedEpoch != null &&
            requestPolicy.isStale(runtimeGate.currentEpoch(capturedWorkspaceId))
        ) {
            return@check "workspace policy changed"
        }
        null
    }
    private val _sessionsVersion = MutableStateFlow(0L)

    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
        affectsReply: Boolean = true,
    ) {
        if (error is CancellationException) return
        val resolvedSolution = solution ?: (error as? CliTurnException)?.solution
        _errors.update {
            (it + ChatError(
                title = title,
                error = error,
                conversationId = conversationId,
                solution = resolvedSolution,
                affectsReply = affectsReply,
            ))
                .takeLast(MAX_ERRORS)
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun dismissConversationError(conversationId: Uuid, errorId: Uuid) {
        _errors.update { list ->
            val filtered = list.filterNot { it.id == errorId && it.conversationId == conversationId }
            if (filtered.size == list.size) list else filtered
        }
    }

    fun clearConversationErrors(
        conversationId: Uuid,
        predicate: (ChatError) -> Boolean = { true },
    ) {
        _errors.update { list ->
            val filtered = list.filterNot { it.conversationId == conversationId && predicate(it) }
            if (filtered.size == list.size) list else filtered
        }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    // 生成完成流
    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    fun cleanup() = runCatching {
        workspaceBeforeChangeUnregister()
        workspaceDeviceUsageUnregister()
        sessions.values.forEach { it.cleanup() }
        sessions.clear()
        pendingApprovalSessions.value = emptySet()
        _sessionsVersion.update { it + 1 }
    }

    // ---- Session 管理 ----

    private fun getOrCreateSession(conversationId: Uuid): ConversationSession {
        var created = false
        val session = sessions.computeIfAbsent(conversationId) { id ->
            val settings = settingsStore.settingsFlow.value
            ConversationSession(
                id = id,
                initial = Conversation.ofId(
                    id = id,
                    assistantId = settings.getCurrentAssistant().id
                ),
                scope = appScope,
                onIdle = { removeSession(it) },
                cacheWarmerFactory = { onTaskEnded ->
                    claudeLifeManager.createWarmer(id.toString(), onTaskEnded)
                },
                onGenerationFinished = { id, cause ->
                    val session = sessions[id]
                    // gate 政策取消（WorkspacePolicyCancellationException，含在途
                    // 工具 victim 取消穿透上来的情形与助手重绑触发的会话取消）不
                    // pause 队列——未开始的禁用调用由 pending 清理写实，与用户
                    // 主动停止的 pause 语义区分。
                    if (cause != null) session?.discardMessageRun()
                    if (shouldPauseQueueOnGenerationFinished(cause)) {
                        session?.messageQueue?.pause()
                    }
                    if (session?.state?.value?.pendingToolCalls?.isNotEmpty() == true) {
                        session.messageQueue.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
                    }
                    appScope.launch { dispatchNextQueuedMessage(id) }
                },
                onPendingApprovalChanged = { targetSession, pending ->
                    pendingApprovalSessions.update { current ->
                        if (pending) current + targetSession else current - targetSession
                    }
                },
            ).also {
                created = true
                // 新 session 无引用方（如 Web/REST saveConversation 路径），立即排入空闲回收
                it.scheduleIdleCheck()
                Log.i(TAG, "createSession: $id (total: ${sessions.size + 1})")
            }
        }
        // Notify only AFTER the registry has installed the session, never inside its factory.
        if (created) _sessionsVersion.update { it + 1 }
        return session
    }

    private fun removeSession(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (session.isInUse) {
            Log.d(TAG, "removeSession: skipped $conversationId (still in use)")
            return
        }
        if (sessions.remove(conversationId, session)) {
            session.cleanup()
            pendingApprovalSessions.update { it - session }
            _sessionsVersion.update { it + 1 }
            Log.i(TAG, "removeSession: $conversationId (remaining: ${sessions.size})")
            // 没人再看这个对话了：有待整理的轮次就不必等空闲计时（CLI 会话不跑记忆整理）
            if (session.state.value.cliSession == null) {
                memoryConsolidationScheduler.onConversationLeft(conversationId)
            }
        }
    }

    // ---- 引用管理 ----

    fun addConversationReference(conversationId: Uuid) {
        getOrCreateSession(conversationId).acquire()
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessions[conversationId]?.release()
    }

    private fun launchWithConversationReference(
        conversationId: Uuid,
        block: suspend () -> Unit
    ): Job = appScope.launch {
        addConversationReference(conversationId)
        try {
            block()
        } finally {
            removeConversationReference(conversationId)
        }
    }

    // ---- 对话状态访问 ----

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> {
        return getOrCreateSession(conversationId).state
    }

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> =
        observeSession(_sessionsVersion, ConversationSession::generationJob) { sessions[conversationId] }

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        return getOrCreateSession(conversationId).processingStatus
    }

    fun getReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?> =
        getOrCreateSession(conversationId).replyMessageId

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> {
        return _sessionsVersion.flatMapLatest {
            val currentSessions = sessions.values.toList()
            if (currentSessions.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(currentSessions.map { s ->
                    s.generationJob.map { job -> s.id to job }
                }) { pairs ->
                    pairs.filter { it.second != null }.toMap()
                }
            }
        }
    }

    internal fun assistiveReplyStartedAt(conversationId: Uuid): Flow<Long?> =
        observeSession(_sessionsVersion, { it.assistiveReplyStartedAt }) { sessions[conversationId] }

    private val activeReplyJobs = MutableStateFlow<Map<Uuid, Uuid>>(emptyMap())
    private val pendingApprovalSessions = MutableStateFlow<Set<ConversationSession>>(emptySet())

    internal val assistiveActivity: Flow<AssistiveChatActivity>
        get() = buildAssistiveActivityFlow(activeReplyJobs, pendingApprovalSessions)

    internal suspend fun regenerateLastForAssistiveBall(conversationId: Uuid): Boolean =
        withConversationSession(conversationId) { session ->
            initializeSession(session)
            synchronized(session) {
                if (session.getJob() != null ||
                    session.state.value.pendingToolCalls.isNotEmpty() ||
                    session.isCompressing
                ) return@synchronized false
                val last = session.state.value.currentMessages.lastOrNull()
                    ?.takeIf { it.role == MessageRole.ASSISTANT } ?: return@synchronized false
                regenerateAtMessageLocked(session, last)
                true
            }
        }

    private fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        block: suspend () -> Unit,
    ): Job = startGenerationJob(conversationId, keepAliveInBackground, block).also { job ->
        // 任务完全结束之后（被新任务替换掉的也算）收尾这个对话里这一轮写进作品的改动；收尾异步，不挡下一次生成
        job.invokeOnCompletion { bookHistory?.finishConversation(conversationId.toString()) }
    }

    /**
     * 会话在内存里时，这些回复现在在不在（内存里的状态可能比数据库新）；会话不在内存里返回 null，由调用方查数据库。
     */
    fun messagePresence(conversationId: Uuid, messageIds: List<Uuid>): Map<Uuid, me.rerere.rikkihub.data.book.history.MessagePresence>? {
        val session = sessions[conversationId] ?: return null
        val nodes = session.state.value.messageNodes
        if (nodes.isEmpty()) return null
        return messageIds.associateWith { id ->
            val node = nodes.firstOrNull { node -> node.messages.any { it.id == id } }
            when {
                node == null -> me.rerere.rikkihub.data.book.history.MessagePresence.GONE
                node.messages.getOrNull(node.selectIndex)?.id == id -> me.rerere.rikkihub.data.book.history.MessagePresence.CURRENT
                else -> me.rerere.rikkihub.data.book.history.MessagePresence.OTHER_BRANCH
            }
        }
    }

    /** 这条回复正在生成吗（逐处审阅：在生成的不收尾）。 */
    fun isGenerating(conversationId: Uuid, messageId: Uuid): Boolean =
        sessions[conversationId]?.let { it.replyMessageId.value == messageId && it.getJob()?.isActive == true } == true

    private fun startGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean,
        block: suspend () -> Unit,
    ): Job {
        if (!keepAliveInBackground) return appScope.launch(start = CoroutineStart.LAZY) { block() }

        return appScope.launch(start = CoroutineStart.LAZY) {
            val generationId = Uuid.random()
            sessions[conversationId]?.assistiveReplyStartedAt?.value = System.currentTimeMillis()
            activeReplyJobs.update { it + (conversationId to generationId) }
            var foregroundStarted = false
            try {
                foregroundStarted = ChatGenerationForegroundService.acquire(
                    context = context,
                    generationId = generationId,
                    conversationId = conversationId,
                )
                block()
            } finally {
                activeReplyJobs.update { if (it[conversationId] == generationId) it - conversationId else it }
                if (foregroundStarted) {
                    ChatGenerationForegroundService.release(context, generationId)
                }
            }
        }
    }

    // ---- 初始化对话 ----

    private suspend fun <T> withConversationSession(
        conversationId: Uuid,
        block: suspend (ConversationSession) -> T,
    ): T {
        val session = getOrCreateSession(conversationId)
        session.acquire()
        return try { block(session) } finally { session.release() }
    }

    private suspend fun initializeSession(
        session: ConversationSession,
        characterId: Uuid? = null,
        preferredAssistantId: Uuid? = null,
    ) {
        session.initialize {
            conversationRepo.getConversationById(session.id) ?: run {
                val settings = settingsStore.settingsFlowRaw.first()
                val assistant = preferredAssistantId?.let { id ->
                    settings.assistants.firstOrNull { it.id == id && it.enabled }
                } ?: settings.getCurrentAssistant()
                val character = characterRepository?.let { ActiveCharacter.resolve(it, settings, characterId) }
                val override = pendingNewCliSessions.remove(session.id)
                val remoteWorkspace = assistant.workspaceId?.let { isRemoteWorkspace(it) } == true
                val sharedCliAvailable = assistant.workspaceId == null &&
                    workspaceRepository.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId) != null
                val blank = Conversation.ofId(session.id, assistantId = assistant.id, newConversation = true).copy(
                    cliSession = resolveInitialCliSession(
                        hasCharacter = character != null,
                        override = override,
                        assistant = assistant,
                        remoteWorkspace = remoteWorkspace,
                        sharedCliAvailable = sharedCliAvailable,
                        defaultPermissionMode = settings.defaultCliPermissionMode,
                        agentDefaults = settings.cliAgentDefaults,
                    ),
                )
                if (character == null) {
                    blank.updateCurrentMessages(assistant.presetMessages)
                } else {
                    // 绑了角色：开场白取代助手的预设消息
                    val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId) ?: Model()
                    val greeting = greetingBuilder.build(
                        character, assistant, settings, model, RikkihubMacros.resolvers(context, settings, model, assistant),
                    )
                    blank.copy(
                        characterId = character.id,
                        messageNodes = listOfNotNull(greeting?.node),
                        tavernMetadata = greeting?.metadata ?: blank.tavernMetadata,
                    )
                }
            }
        }
        if (session.modelOverrideId == null) {
            val remembered = synchronized(assistiveBoundModelMap) { assistiveBoundModelMap[session.id] }
            if (remembered != null) session.bindModel(remembered)
        }
    }

    /** [characterId] 只在会话还不存在时用：新建一个和这个角色的会话（带开场白）。 */
    suspend fun initializeConversation(conversationId: Uuid, characterId: Uuid? = null) =
        withConversationSession(conversationId) { session ->
            initializeSession(session, characterId)
            settingsStore.updateAssistant(session.state.value.assistantId)
            scheduleStaleCliCleanup(conversationId)
            // Keep the fork's lazy pending-tool repair, including inactive branches.
            scheduleWorkspacePendingRepair(conversationId, "conversation loaded")
        }

    internal suspend fun prepareAssistivePanelConversation(conversationId: Uuid, assistantId: Uuid? = null) =
        withConversationSession(conversationId) { session ->
            initializeSession(session, preferredAssistantId = assistantId)
            scheduleStaleCliCleanup(conversationId)
            scheduleWorkspacePendingRepair(conversationId, "conversation loaded")
        }

    internal fun validateAssistiveInstruction(instruction: AssistiveQuickInstruction, settings: Settings) {
        require(instruction.template.length <= MAX_ASSISTIVE_TEMPLATE_LENGTH)
        val assistant = assistiveInstructionAssistant(instruction, settings)
        assistiveInstructionModel(instruction, settings, assistant)
    }

    private fun assistiveInstructionAssistant(instruction: AssistiveQuickInstruction, settings: Settings): Assistant =
        settings.assistiveAssistant(instruction.assistantId)
            ?: throw AssistiveBindingException(context.getString(R.string.assistive_instruction_assistant_missing))

    private fun assistiveInstructionModel(instruction: AssistiveQuickInstruction, settings: Settings, assistant: Assistant): Uuid? {
        val override = instruction.modelId?.let {
            Uuid.parseOrNull(it)
                ?: throw AssistiveBindingException(context.getString(R.string.assistive_instruction_model_missing))
        }
        val modelId = override ?: assistant.chatModelId ?: settings.chatModelId
        if (settings.assistiveChatModel(modelId) == null) {
            throw AssistiveBindingException(context.getString(
                if (override != null) R.string.assistive_instruction_model_missing else R.string.chat_page_voice_select_model,
            ))
        }
        return override
    }

    internal suspend fun startAssistiveInstruction(instruction: AssistiveQuickInstruction, text: String): Uuid {
        require(instruction.template.length <= MAX_ASSISTIVE_TEMPLATE_LENGTH && text.isNotBlank())
        val settings = settingsStore.settingsFlow.first { !it.init }
        val assistant = assistiveInstructionAssistant(instruction, settings)
        val modelId = assistiveInstructionModel(instruction, settings, assistant)
        val id = Uuid.random()
        withConversationSession(id) { session ->
            session.initialize {
                Conversation.ofId(id, assistantId = assistant.id, newConversation = true)
                    .copy(cliSession = null)
                    .updateCurrentMessages(assistant.presetMessages)
            }
            synchronized(session) {
                if (modelId != null) {
                    synchronized(assistiveBoundModelMap) { assistiveBoundModelMap[id] = modelId }
                }
                session.bindModel(modelId)
                session.messageQueue.enqueue(QueuedMessage(
                    parts = listOf(UIMessagePart.Text(text)),
                    modelOverrideId = modelId,
                    literalInput = true,
                    postAction = instruction.postAction,
                ))
                dispatchNextQueuedMessage(id)
            }
        }
        return id
    }

    /** 悬浮面板里给绑定了模型的会话换模型：只改这个会话接下来用的模型，不动助手的默认模型。 */
    internal fun rebindAssistiveModel(conversationId: Uuid, modelId: Uuid) {
        synchronized(assistiveBoundModelMap) { assistiveBoundModelMap[conversationId] = modelId }
        sessions[conversationId]?.let { session -> synchronized(session) { session.bindModel(modelId) } }
    }

    internal fun assistiveModelOverrideId(conversationId: Uuid): Uuid? =
        sessions[conversationId]?.modelOverrideId
            ?: synchronized(assistiveBoundModelMap) { assistiveBoundModelMap[conversationId] }

    /**
     * 新建并保存一个和 [characterId] 的会话（开场白已在里面），返回会话 id。App 进聊天页时才建草稿，
     * 网页端没有草稿页，点“开始聊天”时就落库，这样能直接打开它。
     */
    suspend fun startCharacterConversation(characterId: Uuid): Uuid {
        val id = Uuid.random()
        // 初始化和保存之间一直拿着会话，免得它被回收后状态丢掉
        withConversationSession(id) { session ->
            initializeSession(session, characterId)
            saveConversation(id, session.state.value)
        }
        return id
    }

    // ---- 发送消息 ----

    fun getMessageQueueFlow(conversationId: Uuid): StateFlow<MessageQueueState> =
        getOrCreateSession(conversationId).messageQueue.state

    /**
     * 只读探针：session 未加载时返回 null，不创建占位 session。
     * Web 侧展示队列状态（GET /queue、会话快照）用；需要真实队列的写路径仍走 getOrCreateSession。
     */
    fun getMessageQueueStateIfLoaded(conversationId: Uuid): MessageQueueState? =
        sessions[conversationId]?.messageQueue?.state?.value

    /** 只读探针：session 未加载时返回 null，不创建占位 session。 */
    fun getConversationIfLoaded(conversationId: Uuid): Conversation? =
        sessions[conversationId]?.state?.value

    /**
     * 全部活跃 session 的本地附件 URL 只读快照（file:// URI 字符串集合）：
     * 覆盖每个 session 内存会话态的**全部分支**节点（含工具 output/input 嵌套）、
     * MessageQueue 待发送消息、以及已取出但尚未落库的 submittingMessage。
     * 只暴露 URL 字符串，不泄漏 Session/Conversation 对象本身。
     * 供 Web 存储清理的引用保护 fail-closed 判定使用（抛异常时调用方按有引用处理）。
     */
    fun referencedFileUrlsSnapshot(): Set<String> {
        return sessions.values.flatMap { session ->
            buildList {
                session.state.value.messageNodes.forEach { node ->
                    node.messages.forEach { addAll(it.parts.localFileUrls()) }
                }
                (session.messageQueue.state.value.messages + listOfNotNull(session.submittingMessage))
                    .forEach { addAll(it.parts.localFileUrls()) }
            }
        }.toSet()
    }

    fun removeQueuedMessage(conversationId: Uuid, messageId: Uuid) {
        sessions[conversationId]?.messageQueue?.remove(messageId)?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessions[conversationId]?.messageQueue?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null
    ) {
        sessions[conversationId]?.messageQueue?.finishEdit(messageId, parts)
            ?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        val candidates = previous.parts.localFileUrls()
        if (candidates.isEmpty()) return
        appScope.launch {
            try {
                // 未打开的会话及未选中的分支也可能引用同一附件。
                val persistedReferences =
                    candidates.filter { conversationRepo.hasFileReference(it) }.toSet()
                // 数据库查询挂起期间队列可能已推进，删除前重新读取内存引用。
                val currentSessions = sessions.values.toList()
                val unusedFiles = unreferencedQueuedAttachmentUrls(
                    previous = previous,
                    conversations = currentSessions.map { it.state.value },
                    pendingMessages = currentSessions.flatMap {
                        it.messageQueue.state.value.messages + listOfNotNull(it.submittingMessage)
                    },
                ) - persistedReferences
                // 草稿租约复查：同文件可能正被另一输入框/草稿续租中，删除前放行
                val unleased = unusedFiles.filter { url ->
                    val rel = extractUploadRelativePath(url)
                    rel == null || !filesManager.attachmentLeases.isLeased(rel)
                }
                val leased = unusedFiles - unleased.toSet()
                if (leased.isNotEmpty()) {
                    Log.d(TAG, "cleanupQueuedAttachments: keep leased files $leased")
                }
                if (unleased.isNotEmpty()) {
                    filesManager.deleteChatFiles(unleased.map { it.toUri() })
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 无法确认引用时保留文件，避免误删。
                Log.w(TAG, "Failed to clean queued attachments", e)
            }
        }
    }

    fun resumeMessageQueue(conversationId: Uuid) {
        sessions[conversationId]?.messageQueue?.resume()
        dispatchNextQueuedMessage(conversationId)
    }

    fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, answer: Boolean = true) {
        if (content.isEmptyInputMessage()) return
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
            val override = session.modelOverrideId.takeIf { session.state.value.cliSession == null }
            try {
                override?.let { requireOverrideModel(settingsStore.settingsFlow.value, it) }
            } catch (e: AssistiveBindingException) {
                pauseForModelError(session, e)
                throw e
            }
            val parts = collectAttachments(content)
            if (session.messageQueue.state.value.messages.isEmpty()) session.messageQueue.resume()
            session.messageQueue.enqueue(QueuedMessage(parts = parts, answer = answer, modelOverrideId = override))
            dispatchNextQueuedMessage(conversationId)
        }
    }

    private fun requireOverrideModel(settings: Settings, id: Uuid): Model =
        requireAssistiveChatModel(settings, id) { context.getString(R.string.assistive_instruction_model_missing) }

    private fun pauseForModelError(session: ConversationSession, error: AssistiveBindingException) {
        if (session.assistiveReplyStartedAt.value == null) {
            session.assistiveReplyStartedAt.value = System.currentTimeMillis()
        }
        session.messageQueue.pause()
        addError(error, session.id, title = context.getString(R.string.error_title_send_message))
    }

    /** Marks the sent attachments as collected and copies the new ones into the file manager library. */
    private fun collectAttachments(parts: List<UIMessagePart>): List<UIMessagePart> {
        val fileManager = fileManager ?: return parts
        val (marked, pending) = fileManager.markChatUploads(parts)
        if (pending.isNotEmpty()) appScope.launch { fileManager.collectChatUploads(pending) }
        return marked
    }

    /** Enqueue immediately; the result belongs to this item even after edits or later turns. */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val session = getOrCreateSession(conversationId)
        val reply = CompletableDeferred<String?>()
        synchronized(session) {
            check(text.isNotBlank()) { context.getString(R.string.chat_page_voice_empty) }
            check(!session.messageQueue.state.value.paused || session.messageQueue.state.value.messages.isEmpty()) {
                context.getString(R.string.chat_page_voice_resume_queue)
            }
            check(session.state.value.pendingToolCalls.isEmpty()) { context.getString(R.string.chat_page_voice_tools_before_resume) }
            if (session.messageQueue.state.value.messages.isEmpty()) session.messageQueue.resume()
            val override = session.modelOverrideId.takeIf { session.state.value.cliSession == null }
            try {
                override?.let { requireOverrideModel(settingsStore.settingsFlow.value, it) }
            } catch (e: AssistiveBindingException) {
                pauseForModelError(session, e)
                throw e
            }
            session.messageQueue.enqueue(QueuedMessage(
                parts = listOf(UIMessagePart.Text(text)),
                reply = reply,
                modelOverrideId = override,
            ))
            dispatchNextQueuedMessage(conversationId)
        }
        return reply
    }

    private fun dispatchNextQueuedMessage(conversationId: Uuid): Job? {
        val session = sessions[conversationId] ?: return null
        synchronized(session) {
            // A pending tool approval is still part of the current turn.
            // 同一 monitor 段内检查 job 槽位与派发: getJob() != null 时绝不派发,
            // 所以 sendQueuedMessage 拿到的 previousJob 恒为 null —— 新任务天生
            // 排在前任完整结束 (含 NonCancellable 协议清理) 之后; 该方法体内仍
            // 保留 previousJob?.join() 作为统一防御 (见 sendQueuedMessage 注释)。
            if (session.getJob() != null || session.state.value.pendingToolCalls.isNotEmpty()) return null
            // A running compression owns the history; sends wait in the queue until it ends.
            if (session.isCompressing) return null
            val peeked = session.messageQueue.peekNext() ?: return null
            try {
                peeked.modelOverrideId?.let { requireOverrideModel(settingsStore.settingsFlow.value, it) }
                if (peeked.answer && autoCompressLocked(session, peeked)) return null
            } catch (e: AssistiveBindingException) {
                pauseForModelError(session, e)
                return null
            }
            val next = session.messageQueue.takeNext() ?: return null
            invalidateOverflowRetryLocked(session, resetQuota = true)
            session.submittingMessage = next
            session.beginMessageRun(next)
            return sendQueuedMessage(session, next)
        }
    }

    // 调用约定: 在 synchronized(session) 内 (见 dispatchNextQueuedMessage),
    // 因此下面的 getJob() 与派发检查处于同一 monitor 段, 满足排序不变量
    // 的前任快照语义。
    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage): Job {
        val conversationId = session.id
        val content = queued.parts
        val answer = queued.answer
        // 排序不变量: 后继生成必须在前任完整结束 (含其 NonCancellable 协议失败
        // 清理) 之后才能读取会话态。dispatchNextQueuedMessage 已保证此处
        // previousJob 为 null (有 job 在槽位时不派发), 这里仍统一走
        // "捕获前任 -> job 体第一步 join" 模式: join 对已结束/不存在的
        // 前任即时返回, 且与 regenerate/审批路径保持同一防御写法, 若未来出现
        // 新调用点绕过派发检查也不会读旧状态。
        val previousJob = session.getJob()
        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = answer,
        ) {
            try {
                previousJob?.join()
                if (answer) clearConversationErrors(conversationId)
                // 新消息开始处理前就清掉上一轮的回复，处理失败也不能留着旧预览
                session.replyMessageId.value = null
                // 遗留工作区 pending 先按真实绑定/启用态精确复核
                // （unavailable 非空输出），再收尾失联 CLI 残卡，最后交旧的兜底 cancelled 清理。
                reconcileWorkspacePendingTools(conversationId)
                finishStaleCliTools(conversationId)
                finishInterruptedPendingTools(conversationId)

                val currentConversation = session.state.value
                val settings = settingsStore.settingsFlow.first()
                val assistant = if (queued.literalInput) {
                    settings.assistiveAssistant(currentConversation.assistantId.toString())
                        ?: throw AssistiveBindingException(context.getString(R.string.assistive_instruction_assistant_missing))
                } else {
                    settings.getAssistantById(currentConversation.assistantId) ?: settings.getCurrentAssistant()
                }
                val overrideModel = queued.modelOverrideId?.let { requireOverrideModel(settings, it) }
                val cli = currentConversation.cliSession != null && !queued.literalInput
                val newConversation = if (cli) {
                    if (answer) {
                        val (wsId, _) = resolveCliWorkspace(assistant, settings)
                        if (workspaceRepository.getById(wsId)?.remoteEnabled == true) {
                            throw CliRemoteWorkspaceUnsupportedException(
                                context.getString(R.string.cli_error_remote_workspace),
                            )
                        }
                    }
                    val cliModel = cliVirtualModel(currentConversation.cliSession!!)
                    val sent = queued.processInput {
                        tavernInput.processSend(
                            parts = content,
                            assistant = assistant,
                            settings = settings,
                            model = cliModel,
                            conversationId = conversationId,
                            metadata = currentConversation.tavernMetadata,
                            history = currentConversation.currentMessages,
                            ownMacros = RikkihubMacros.resolvers(context, settings, cliModel, assistant),
                            character = activeCharacterOf(currentConversation, settings),
                            dice = DiceRecord.selected(assistant, settings, currentConversation.diceIds),
                        )
                    }
                    sent.globalVariables?.let { updated ->
                        settingsStore.update { it.copy(tavern = it.tavern.copy(globalVariables = updated)) }
                    }
                    currentConversation.copy(
                        messageNodes = currentConversation.messageNodes + UIMessage(
                            role = MessageRole.USER,
                            parts = importAttachmentsIntoScope(sent.parts, currentConversation, assistant),
                        ).toMessageNode(),
                        tavernMetadata = sent.metadata ?: currentConversation.tavernMetadata,
                    )
                } else {
                    // 用户输入先过 USER_INPUT 正则再求宏，结果存进消息（宏求值有副作用：变量写进会话/设置）
                    val sent = queued.processInput {
                        val model = overrideModel
                            ?: settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
                            ?: Model()
                        tavernInput.processSend(
                            parts = content,
                            assistant = assistant,
                            settings = settings,
                            model = model,
                            conversationId = conversationId,
                            metadata = currentConversation.tavernMetadata,
                            history = currentConversation.currentMessages,
                            ownMacros = RikkihubMacros.resolvers(context, settings, model, assistant),
                            character = activeCharacterOf(currentConversation, settings),
                            // 快捷指令原样发送，不掷骰
                            dice = if (queued.literalInput) emptyList()
                            else DiceRecord.selected(assistant, settings, currentConversation.diceIds),
                        )
                    }
                    sent.globalVariables?.let { updated ->
                        settingsStore.update { it.copy(tavern = it.tavern.copy(globalVariables = updated)) }
                    }
                    val processedContent = attachFirstMessageFileSnapshot(
                        importAttachmentsIntoScope(sent.parts, currentConversation, assistant),
                        currentConversation, assistant,
                    )
                    currentConversation.copy(
                        messageNodes = currentConversation.messageNodes + UIMessage(
                            role = MessageRole.USER,
                            parts = processedContent,
                            literalInput = queued.literalInput,
                            chatModelOverrideId = queued.modelOverrideId,
                        ).toMessageNode(),
                        tavernMetadata = sent.metadata ?: currentConversation.tavernMetadata,
                    )
                }
                saveConversation(conversationId, newConversation)
                session.submittingMessage = null

                // 开始补全
                if (answer) {
                    if (cli) handleCliMessageComplete(conversationId) else handleMessageComplete(conversationId)
                }
                if (!answer || cli) session.discardMessageRun(queued.runId)

                queued.reply?.completeWith(runCatching {
                    val messages = session.state.value.currentMessages
                    check(!session.messageQueue.state.value.paused) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check(messages.none { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    val previousIds = currentConversation.currentMessages.map { it.id }.toSet()
                    messages.filter { it.id !in previousIds && it.role == MessageRole.ASSISTANT }
                        .joinToString("\n") { it.toText() }
                })
                // Voice owns playback, including when its observer has already left the page.
                // The ordinary autoplay collector must not read a late voice reply again.
                if (queued.reply == null) _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                session.discardMessageRun(queued.runId)
                queued.reply?.completeExceptionally(e)
                e.printStackTrace()
                if (e is CancellationException) throw e
                synchronized(session) {
                    if ((e is AssistiveBindingException || e is CliRemoteWorkspaceUnsupportedException) &&
                        session.submittingMessage?.id == queued.id
                    ) {
                        session.messageQueue.returnToFront(queued)
                    }
                    session.messageQueue.pause()
                }
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) queued.reply?.completeExceptionally(cause)
            synchronized(session) {
                if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
            }
        }
        session.setJob(job)
        return job
    }

    /**
     * A confined conversation cannot see `/upload`; copy its new local attachments into
     * the selected directory once. No-op when not confined or the directory no longer exists.
     */
    private suspend fun importAttachmentsIntoScope(
        parts: List<UIMessagePart>,
        conversation: Conversation,
        assistant: Assistant,
    ): List<UIMessagePart> {
        val workspaceId = assistant.workspaceId?.toString() ?: return parts
        if (!conversation.workspaceCwdScoped) return parts
        if (parts.none { it is UIMessagePart.Document || it is UIMessagePart.Image }) return parts
        val scope = runCatching {
            me.rerere.workspace.WorkspaceFilesScope.normalize(conversation.workspaceCwd)
        }.getOrNull() ?: return parts
        val guestPath = me.rerere.workspace.WorkspaceFilesScope.guestPath(scope)
        val scopeIsDirectory = runCatching {
            workspaceRepository.statRootfs(workspaceId, guestPath, scope).isDirectory
        }.getOrDefault(false)
        if (!scopeIsDirectory) return parts
        return me.rerere.rikkihub.data.workspace.copyAttachmentsIntoWorkspaceScope(parts) { name, input ->
            workspaceRepository.importFile(
                workspaceId, me.rerere.workspace.WorkspaceStorageArea.FILES, scope, name, input,
            ).path
        }
    }

    /**
     * 工作区开关「首条消息附带文件列表」：会话还没有用户消息时，把工作目录的一层列表冻结进这条消息
     * （[WorkspaceFileSnapshotTransformer] 请求时接到消息末尾），省掉模型开场先 ls 一次。失败就不附带。
     */
    private suspend fun attachFirstMessageFileSnapshot(
        parts: List<UIMessagePart>,
        conversation: Conversation,
        assistant: Assistant,
    ): List<UIMessagePart> {
        val workspaceId = assistant.workspaceId?.toString() ?: return parts
        if (conversation.currentMessages.any { it.role == MessageRole.USER }) return parts
        val snapshot = try {
            workspaceRepository.fileSnapshotForFirstMessage(
                workspaceId,
                conversation.workspaceCwd,
                conversation.workspaceCwdScoped,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "first message file snapshot failed", e)
            null
        } ?: return parts
        return parts.withWorkspaceFileSnapshot(snapshot)
    }

    // ---- 重新生成消息 ----

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true,
    ) = synchronized(getOrCreateSession(conversationId)) {
        regenerateAtMessageLocked(getOrCreateSession(conversationId), message, regenerateAssistantMsg)
    }

    private fun regenerateAtMessageLocked(
        session: ConversationSession,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true,
        reusePreparedTurn: PreparedTurn? = null,
        dryRunTurnPreparation: Boolean = false,
    ) {
        val conversationId = session.id
        requireNotCompressing(session)
        val previousJob = session.getJob()

        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = message.role == MessageRole.USER || regenerateAssistantMsg,
        ) {
            try {
                previousJob?.join()
                session.discardMessageRun()
                if (message.role == MessageRole.USER || regenerateAssistantMsg) {
                    clearConversationErrors(conversationId)
                }
                session.replyMessageId.value = null
                val conversation = session.state.value

                if (conversation.cliSession != null && (message.role == MessageRole.USER || regenerateAssistantMsg)) {
                    // 截断历史落库前先校验本地工作区/全局共享环境：避免远程工作区截断历史后再报错，同时修复纯聊 CLI 重生成
                    val settings = settingsStore.settingsFlow.first()
                    val assistant = settings.getAssistantById(conversation.assistantId)
                    resolveCliWorkspace(assistant, settings)
                    // CLI 对话不留分支：截回到那条用户消息再跑一轮；历史变了，下一轮自动换新会话并带上前文
                    val nodeIndex = conversation.messageNodes.indexOf(conversation.getMessageNodeByMessage(message))
                    val keep = if (message.role == MessageRole.USER) nodeIndex + 1 else nodeIndex
                    saveConversation(conversationId, conversation.copy(messageNodes = conversation.messageNodes.subList(0, keep)))
                    handleCliMessageComplete(conversationId)
                } else if (message.role == MessageRole.USER) {
                    regenerateAfterUserMessage(conversationId, conversation, message, reusePreparedTurn, dryRunTurnPreparation)
                } else {
                    if (regenerateAssistantMsg) {
                        val node = conversation.getMessageNodeByMessage(message)
                        val nodeIndex = conversation.messageNodes.indexOf(node)
                        handleMessageComplete(conversationId, messageRange = 0..<nodeIndex, generationType = GenerationType.REGENERATE)
                    } else {
                        saveConversation(conversationId, conversation)
                    }
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }

        session.setJob(job)
    }

    /** 从一条用户消息重新生成回复。 */
    private suspend fun regenerateAfterUserMessage(
        conversationId: Uuid,
        conversation: Conversation,
        message: UIMessage,
        reusePreparedTurn: PreparedTurn? = null,
        dryRunTurnPreparation: Boolean = false,
    ) {
        val node = conversation.getMessageNodeByMessage(message)
        val indexAt = conversation.messageNodes.indexOf(node)
        val hasReply = conversation.messageNodes.getOrNull(indexAt + 1)
            ?.currentMessage?.role == MessageRole.ASSISTANT
        if (hasReply) {
            // 后面已有回复：新回复成为它的另一个分支，旧回复（含已执行的工具结果）留着
            handleMessageComplete(
                conversationId, messageRange = 0..indexAt, generationType = GenerationType.REGENERATE,
                reusePreparedTurn = reusePreparedTurn, dryRunTurnPreparation = dryRunTurnPreparation,
            )
        } else {
            // 后面没有回复：截止到当前消息
            val newConversation = conversation.copy(
                messageNodes = conversation.messageNodes.subList(0, indexAt + 1)
            )
            saveConversation(conversationId, newConversation)
            handleMessageComplete(
                conversationId, reusePreparedTurn = reusePreparedTurn,
                dryRunTurnPreparation = dryRunTurnPreparation,
            )
        }
    }

    // ---- 处理工具调用审批 ----

    enum class ToolApprovalSubmitStatus {
        ACCEPTED,
        STALE_OR_NOT_FOUND,
        SCRIPT_HASH_MISMATCH,
    }

    /**
     * 同步精确审批提交（供 Web API 精确返回 200/409 及 App / FloatingX 复用）：
     * - 支持按 `(conversationId, messageId, partIndex, expectedScriptSha256)` 精确四元组寻址；
     * - 审批通过 Codemode 卡片时，在同一更新中原子签发落盘 [CodemodeApprovalGrant]；
     * - 同步写库后再异步续跑生成，绝不把过时/误点审批静默当成功。
     */
    suspend fun submitToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        messageId: Uuid? = null,
        partIndex: Int? = null,
        expectedScriptSha256: String? = null,
    ): ToolApprovalSubmitStatus {
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
            requireNotCompressing(session)
        }
        // CLI 审批卡快路径
        val cliTool = session.state.value.currentMessages.asSequence().flatMap { it.getTools() }
            .firstOrNull { it.toolCallId == toolCallId && it.isPending && AcpParts.isAcpTool(it) }
        if (cliTool != null) {
            val decision = if (approved) CliApprovalDecision.Approve() else CliApprovalDecision.Deny(reason)
            if (acpSessionManager?.tryDeliverPermissionDecision(conversationId, toolCallId, decision) == true) {
                return ToolApprovalSubmitStatus.ACCEPTED
            }
            if (synchronized(session) { session.getJob() != null }) return ToolApprovalSubmitStatus.ACCEPTED
            val job = launchGenerationJob(conversationId, keepAliveInBackground = false) {
                try {
                    finishStaleCliTools(conversationId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    Log.w(TAG, "stale CLI cleanup failed for $conversationId", failure)
                }
            }
            synchronized(session) { session.setJob(job, cancelPrevious = false) }
            return ToolApprovalSubmitStatus.ACCEPTED
        }

        val previousJob = synchronized(session) { session.getJob() }
        previousJob?.join()
        reconcileWorkspacePendingTools(conversationId)
        val conversation = session.state.value
        val located = locatePendingToolTarget(conversation, toolCallId, messageId, partIndex)
            ?: return ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND
        val (targetNodeIndex, targetMessageId, targetPartIndex, targetTool) = located
        val existingCmMeta = targetTool.metadataAs<CodemodeMetadata>()
        if (expectedScriptSha256 != null) {
            val actualSha = existingCmMeta?.scriptSha256 ?: existingCmMeta?.pendingSnapshot?.scriptSha256
            if (actualSha != expectedScriptSha256) {
                return ToolApprovalSubmitStatus.SCRIPT_HASH_MISMATCH
            }
        }
        session.generationModelOverrideId()?.let { requireOverrideModel(settingsStore.settingsFlow.value, it) }
        val newApprovalState = when {
            answer != null -> ToolApprovalState.Answered(answer)
            approved -> ToolApprovalState.Approved
            else -> ToolApprovalState.Denied(reason)
        }
        val updatedMetadata = if (approved && existingCmMeta != null) {
            val snap = existingCmMeta.pendingSnapshot
            val subagentGated = snap?.displayedSubagentGatedStableIds.orEmpty()
            val approvedIds = buildList {
                addAll(snap?.displayedGatedStableIds.orEmpty())
                addAll(subagentGated)
                if (subagentGated.isNotEmpty()) add(me.rerere.rikkihub.data.ai.tools.BuiltinToolIds.SUBAGENT)
            }.distinct().sorted()
            val grant = CodemodeApprovalGrant(
                conversationId = conversationId.toString(),
                messageId = targetMessageId.toString(),
                partIndex = targetPartIndex,
                scriptSha256 = snap?.scriptSha256 ?: existingCmMeta.scriptSha256,
                workspaceId = snap?.workspaceId,
                filesScope = snap?.filesScope,
                approvedStableIds = approvedIds,
                dynamicApprovedCapabilityDigest = snap?.displayedCapabilityDigest,
                dynamicAccessApproved = snap?.displayedDynamicAccess,
                approvalPolicyAtGrant = snap?.approvalPolicy,
            )
            CodemodeRunLogStore.mergeCodemodeMetadataPreservingOthers(
                existing = targetTool.metadata,
                updated = existingCmMeta.copy(codemodeStatus = "approved", approvalGrant = grant),
            )
        } else if (!approved && answer == null && existingCmMeta != null) {
            CodemodeRunLogStore.mergeCodemodeMetadataPreservingOthers(
                existing = targetTool.metadata,
                updated = existingCmMeta.copy(codemodeStatus = "denied"),
            )
        } else {
            targetTool.metadata
        }

        val targetNode = conversation.messageNodes[targetNodeIndex]
        val updatedNodes = conversation.messageNodes.toMutableList().apply {
            set(
                targetNodeIndex,
                targetNode.copy(
                    messages = targetNode.messages.map { msg ->
                        if (msg.id != targetMessageId) {
                            msg
                        } else {
                            msg.copy(
                                parts = msg.parts.mapIndexed { idx, part ->
                                    if (idx == targetPartIndex && part is UIMessagePart.Tool && part.isPending) {
                                        part.copy(approvalState = newApprovalState, metadata = updatedMetadata)
                                    } else {
                                        part
                                    }
                                }
                            )
                        }
                    }
                )
            )
        }
        val updatedConversation = conversation.copy(messageNodes = updatedNodes)
        saveConversation(conversationId, updatedConversation)

        val hasPendingTools = updatedNodes.any { node ->
            node.currentMessage.parts.any { part ->
                part is UIMessagePart.Tool && part.isPending
            }
        }
        val resumeJob = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = !hasPendingTools,
        ) {
            try {
                if (!hasPendingTools) {
                    clearConversationErrors(conversationId)
                    handleMessageComplete(conversationId)
                }
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
            }
        }
        synchronized(session) { session.setJob(resumeJob, cancelPrevious = false) }
        return ToolApprovalSubmitStatus.ACCEPTED
    }

    private data class LocatedPendingTool(
        val nodeIndex: Int,
        val messageId: Uuid,
        val partIndex: Int,
        val tool: UIMessagePart.Tool,
    )

    private fun locatePendingToolTarget(
        conversation: Conversation,
        toolCallId: String,
        messageId: Uuid?,
        partIndex: Int?,
    ): LocatedPendingTool? {
        conversation.messageNodes.forEachIndexed { nodeIdx, node ->
            val msg = node.currentMessage
            if (messageId != null && msg.id != messageId) return@forEachIndexed
            if (partIndex != null) {
                val p = msg.parts.getOrNull(partIndex) as? UIMessagePart.Tool
                if (p != null && p.isPending && (toolCallId.isEmpty() || p.toolCallId == toolCallId)) {
                    return LocatedPendingTool(nodeIdx, msg.id, partIndex, p)
                }
            } else {
                msg.parts.forEachIndexed { idx, part ->
                    if (part is UIMessagePart.Tool && part.isPending && part.toolCallId == toolCallId) {
                        return LocatedPendingTool(nodeIdx, msg.id, idx, part)
                    }
                }
            }
        }
        return null
    }

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        messageId: Uuid? = null,
        partIndex: Int? = null,
        expectedScriptSha256: String? = null,
    ) = synchronized(getOrCreateSession(conversationId)) {
        val session = getOrCreateSession(conversationId)
        requireNotCompressing(session)
        val previousJob = session.getJob()

        // CLI 审批卡：只唤醒正在等它的回合，状态由回合自己写；没人等（进程没了/App 重启过）就标为中断，绝不走 HTTP 续写
        val cliTool = session.state.value.currentMessages.asSequence().flatMap { it.getTools() }
            .firstOrNull { it.toolCallId == toolCallId && it.isPending && AcpParts.isAcpTool(it) }
        if (cliTool != null) {
            val decision = if (approved) CliApprovalDecision.Approve() else CliApprovalDecision.Deny(reason)
            if (acpSessionManager?.tryDeliverPermissionDecision(conversationId, toolCallId, decision) == true) return@synchronized
            if (previousJob != null) return@synchronized
            val job = launchGenerationJob(conversationId, keepAliveInBackground = false) {
                try {
                    finishStaleCliTools(conversationId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    Log.w(TAG, "stale CLI cleanup failed for $conversationId", failure)
                }
            }
            session.setJob(job, cancelPrevious = false)
            return@synchronized
        }

        val hasOtherPendingTools = session.state.value.messageNodes.any { node ->
            val msg = node.currentMessage
            msg.parts.withIndex().any { (idx, part) ->
                part is UIMessagePart.Tool && part.isPending &&
                    !(
                        (messageId == null || msg.id == messageId) &&
                            (partIndex == null && part.toolCallId == toolCallId || partIndex == idx)
                        )
            }
        }

        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = !hasOtherPendingTools,
        ) {
            try {
                afterPreviousGeneration(previousJob) {
                    reconcileWorkspacePendingTools(conversationId)
                    val conversation = session.state.value
                    val located = locatePendingToolTarget(conversation, toolCallId, messageId, partIndex)
                        ?: return@afterPreviousGeneration
                    val (targetNodeIndex, targetMessageId, targetPartIndex, targetTool) = located
                    val existingCmMeta = targetTool.metadataAs<CodemodeMetadata>()
                    if (expectedScriptSha256 != null) {
                        val actualSha = existingCmMeta?.scriptSha256 ?: existingCmMeta?.pendingSnapshot?.scriptSha256
                        if (actualSha != expectedScriptSha256) return@afterPreviousGeneration
                    }
                    session.generationModelOverrideId()?.let { requireOverrideModel(settingsStore.settingsFlow.value, it) }
                    val newApprovalState = when {
                        answer != null -> ToolApprovalState.Answered(answer)
                        approved -> ToolApprovalState.Approved
                        else -> ToolApprovalState.Denied(reason)
                    }
                    val updatedMetadata = if (approved && existingCmMeta != null) {
                        val snap = existingCmMeta.pendingSnapshot
                        val subagentGated = snap?.displayedSubagentGatedStableIds.orEmpty()
                        val approvedIds = buildList {
                            addAll(snap?.displayedGatedStableIds.orEmpty())
                            addAll(subagentGated)
                            if (subagentGated.isNotEmpty()) add(me.rerere.rikkihub.data.ai.tools.BuiltinToolIds.SUBAGENT)
                        }.distinct().sorted()
                        val grant = CodemodeApprovalGrant(
                            conversationId = conversationId.toString(),
                            messageId = targetMessageId.toString(),
                            partIndex = targetPartIndex,
                            scriptSha256 = snap?.scriptSha256 ?: existingCmMeta.scriptSha256,
                            workspaceId = snap?.workspaceId,
                            filesScope = snap?.filesScope,
                            approvedStableIds = approvedIds,
                            dynamicApprovedCapabilityDigest = snap?.displayedCapabilityDigest,
                            dynamicAccessApproved = snap?.displayedDynamicAccess,
                            approvalPolicyAtGrant = snap?.approvalPolicy,
                        )
                        CodemodeRunLogStore.mergeCodemodeMetadataPreservingOthers(
                            existing = targetTool.metadata,
                            updated = existingCmMeta.copy(codemodeStatus = "approved", approvalGrant = grant),
                        )
                    } else if (!approved && answer == null && existingCmMeta != null) {
                        CodemodeRunLogStore.mergeCodemodeMetadataPreservingOthers(
                            existing = targetTool.metadata,
                            updated = existingCmMeta.copy(codemodeStatus = "denied"),
                        )
                    } else {
                        targetTool.metadata
                    }

                    val targetNode = conversation.messageNodes[targetNodeIndex]
                    val updatedNodes = conversation.messageNodes.toMutableList().apply {
                        set(
                            targetNodeIndex,
                            targetNode.copy(
                                messages = targetNode.messages.map { msg ->
                                    if (msg.id != targetMessageId) {
                                        msg
                                    } else {
                                        msg.copy(
                                            parts = msg.parts.mapIndexed { idx, part ->
                                                if (idx == targetPartIndex && part is UIMessagePart.Tool && part.isPending) {
                                                    part.copy(approvalState = newApprovalState, metadata = updatedMetadata)
                                                } else {
                                                    part
                                                }
                                            }
                                        )
                                    }
                                }
                            )
                        )
                    }
                    val updatedConversation = conversation.copy(messageNodes = updatedNodes)
                    saveConversation(conversationId, updatedConversation)

                    val hasPendingTools = updatedNodes.any { node ->
                        node.currentMessage.parts.any { part ->
                            part is UIMessagePart.Tool && part.isPending
                        }
                    }

                    if (!hasPendingTools) {
                        clearConversationErrors(conversationId)
                        handleMessageComplete(conversationId)
                    }

                    _generationDoneFlow.emit(conversationId)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
            }
        }

        session.setJob(job, cancelPrevious = false)
    }

    // ---- 处理消息补全 ----

    // ---- 请求输入（正常对话与压缩共用：二者组装一致，压缩请求才能命中提示词缓存） ----

    private suspend fun memoriesFor(assistant: Assistant) =
        if (assistant.enableMemory) memoryRepository.getFiles(assistant.memoryId) else emptyList()

    private fun generationInputTransformers(assistant: Assistant, conversationId: Uuid) = buildList {
        addAll(inputTransformers)
        add(templateTransformer)
        add(workspaceReminderTransformer)
        addAll(chatToolFactory.creatorInputTransformers(assistant, conversationId))
        add(MessageTitleConventionTransformer)
        // 骰子最后插：用户位置不被消息模板包进去，系统位置排在每轮不变的约定文字之后
        add(DiceTransformer)
    }

    /**
     * 每个下一 provider 请求/每个重试 attempt 一致重建快照的来源。
     * 本轮 run 绑定范围固定（scope to run）：会话助手 id 与工作区归属
     * 必须保持 run 开始值——中途重绑/换助手不换 ctx/prompt/已签发工具
     * 语义，静默继续只会让新 schema 配旧提示（caps id 失配回落 DB 旧
     * 清单）或让旧工具查新表。因此：
     *   - assistantId 变了 → IllegalStateException（会话级重绑定，显式失败）；
     *   - 会话助手缺失 → ConversationAssistantUnavailableException
     *     （不借回落助手恢复 workspace 工具，亦不借其 prompt）；
     *   - workspaceId 变了 → ConversationWorkspaceReboundException
     *     （停止下一个请求；在途工具由 settings watcher 的政策取消处理）。
     * 这些异常上抛终止本 run（与普通生成错误同一路径报错+暂停），用户
     * 重新发送即以新归属开新 run。settings/model：model 恒为 run 开始
     * 固定实例；settings 取最新（toolOverrides 热生效是有意的设计）。
     */
    private fun toolSnapshotProviderFor(
        conversationId: Uuid,
        assistantId: Uuid,
        workspaceId: Uuid?,
        model: Model,
        modelOverrideId: Uuid? = null,
        /** 本次生成入口取的提示词模板快照；整次生成共用，不随设置热变。 */
        texts: PromptTexts,
        globalTexts: PromptTexts,
    ): suspend () -> ChatToolSnapshot = {
        val freshSettings = settingsStore.settingsFlow.value
        modelOverrideId?.let { requireOverrideModel(freshSettings, it) }
        val freshConversation = getConversationFlow(conversationId).value
        check(freshConversation.assistantId == assistantId) {
            "conversation assistant changed mid-run " +
                "($assistantId -> ${freshConversation.assistantId})"
        }
        val snapshotAssistant =
            freshSettings.getAssistantById(freshConversation.assistantId)
                ?: throw ConversationAssistantUnavailableException(
                    conversationId,
                    freshConversation.assistantId,
                )
        if (snapshotAssistant.workspaceId != workspaceId) {
            throw ConversationWorkspaceReboundException(
                conversationId,
                workspaceId,
                snapshotAssistant.workspaceId,
            )
        }
        chatToolFactory.createSnapshot(
            settings = freshSettings,
            assistant = snapshotAssistant,
            model = model,
            workspaceCwd = freshConversation.workspaceCwd,
            workspace = null,
            conversationId = conversationId,
            workspaceCwdScoped = freshConversation.workspaceCwdScoped,
            texts = texts,
            globalTexts = globalTexts,
            readActiveMessages = { getConversationFlow(conversationId).value.currentMessages },
            readCurrentToolPart = { msgId, pIdx ->
                if (msgId == null || pIdx < 0) null
                else getConversationFlow(conversationId).value.currentMessages
                    .firstOrNull { it.id.toString() == msgId }
                    ?.parts?.getOrNull(pIdx) as? UIMessagePart.Tool
            },
        )
    }

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null,
        generationType: GenerationType = GenerationType.NORMAL,
        reusePreparedTurn: PreparedTurn? = null,
        dryRunTurnPreparation: Boolean = false,
    ) {
        val session = getOrCreateSession(conversationId)
        val previousOverflow = synchronized(session) { session.lastOverflowFailure }
        val run = session.activeMessageRun
        val runId = run?.runId
        val modelOverrideId = if (run != null) run.modelOverrideId else session.modelOverrideId
        var generationEnd: GenerationChunk.GenerationEnd.Reason? = null
        var requestNodes = emptyList<MessageNode>()
        var historicalRegenerate = false
        var historicalTail: Pair<Uuid, Uuid>? = null
        var requestEndMessageId: Uuid? = null
        var lastGeneratedReplyId: Uuid? = null
        var midTurnAfterToolExecution = false
        var frozenTurn: PreparedTurn? = null
        var canReuseFrozenTurn: ((Conversation, Settings) -> Boolean)? = null
        val settings = settingsStore.settingsFlow.first()
        val initialConversation = getConversationFlow(conversationId).value
        // workspace 归属精确绑定会话助手。缺失时不允许借用全局助手的
        // workspace——连 transformers 也不能看到回落助手的 workspaceId，
        // 否则 WorkspaceReminderTransformer 会按全局助手归属查 DB 注入不
        // 属于本会话的工作区提示。assistant 变量沿用旧回落仅用于 system
        // prompt/记忆/展示名（workspaceId 剥掉）。
        val conversationAssistant = settings.getAssistantById(initialConversation.assistantId)
        val assistant = conversationAssistant
            ?: settings.getCurrentAssistant().copy(workspaceId = null)
        // 模型在 run 开始固定：快照刷新绝不暗换模型。
        val model = modelOverrideId?.let { requireOverrideModel(settings, it) }
            ?: settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            ?: throw IllegalStateException("No chat model selected")

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }
        val useExternalWebSearch = shouldUseExternalWebSearch(assistant, model)
        // 提示词模板在这次生成的入口取一次快照，整次生成（包括工具循环里的每个请求）共用；
        // 之后用户切模板，从下一次生成才生效。
        val runTexts = settings.promptTexts(assistant)
        val runGlobalTexts = settings.promptTexts(null)
        val runPromptFingerprint = promptFingerprint(settings, assistant)
        var nativeTitleBaselineTitle = initialConversation.title
        var nativeTitleBaselineGeneration = initialConversation.generation
        var nativeTitleActuallyRequested = false
        var nativeConversationTitle: String? = null

        runCatching {

            // reset suggestions
            updateConversation(
                conversationId,
                initialConversation.copy(chatSuggestions = emptyList()),
                checkFileRefs = false,
            )

            // memory tool
            if (!model.abilities.contains(ModelAbility.TOOL)) {
                if (useExternalWebSearch || mcpManager.getAllAvailableTools(assistant).isNotEmpty() ||
                    me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition.isCreator(assistant.id)
                ) {
                    addError(
                        IllegalStateException(context.getString(R.string.tools_warning)),
                        conversationId,
                        title = context.getString(R.string.error_title_tool_unavailable),
                        affectsReply = false,
                    )
                }
            }

            // check invalid messages（先 reconcile 遗留 workspace pending，再判删）
            checkInvalidMessages(conversationId)
            val conversation = getConversationFlow(conversationId).value
            requestNodes = if (messageRange == null) conversation.messageNodes else {
                conversation.messageNodes.subList(messageRange.start, messageRange.endInclusive + 1)
            }
            historicalRegenerate = messageRange != null && messageRange.endInclusive < conversation.messageNodes.lastIndex
            if (historicalRegenerate) {
                val tail = conversation.messageNodes.last()
                historicalTail = tail.id to tail.currentMessage.id
            }

            // workspace 元数据只从会话助手归属取；会话助手缺失 → null（工具面
            // 与能力面都拿不到工作区），不回落全局助手。非 READY 由 createSnapshot
            // 内部产出空能力面，不再提前过滤。
            val workspace = conversationAssistant?.workspaceId?.toString()
                ?.let { workspaceRepository.getById(it) }

            // 每个下一 provider 请求/每个重试 attempt 一致重建快照的来源。
            // 本轮 run 绑定范围固定（scope to run）：会话助手 id 与工作区归属
            // 必须保持 run 开始值——中途重绑/换助手不换 ctx/prompt/已签发工具
            // 语义，静默继续只会让新 schema 配旧提示（caps id 失配回落 DB 旧
            // 清单）或让旧工具查新表。因此：
            //   - assistantId 变了 → IllegalStateException（会话级重绑定，显式失败）；
            //   - 会话助手缺失 → ConversationAssistantUnavailableException
            //     （不借回落助手恢复 workspace 工具，亦不借其 prompt）；
            //   - workspaceId 变了 → ConversationWorkspaceReboundException
            //     （停止下一个请求；在途工具由 settings watcher 的政策取消处理）。
            // 这些异常上抛终止本 run（与普通生成错误同一路径报错+暂停），用户
            // 重新发送即以新归属开新 run。settings/model：model 恒为 run 开始
            // 固定实例；settings 取最新（toolOverrides 热生效是有意的设计）。
            val initialWorkspaceId = conversationAssistant?.workspaceId
            val toolSnapshotProvider = toolSnapshotProviderFor(
                conversationId = conversationId,
                assistantId = initialConversation.assistantId,
                workspaceId = initialWorkspaceId,
                model = model,
                modelOverrideId = modelOverrideId,
                texts = runTexts,
                globalTexts = runGlobalTexts,
            )

            val initialSnapshot = try {
                toolSnapshotProvider()
            } catch (error: InvalidMcpServerNamesException) {
                sessions[conversationId]?.messageQueue?.pause()
                addError(
                    error = IllegalStateException(
                        context.getString(
                            R.string.error_mcp_invalid_server_name,
                            error.names.joinToString(", "),
                        )
                    ),
                    conversationId = conversationId,
                )
                runId?.let(session::discardMessageRun)
                return
            }

            // 整 turn 的生产循环（首个 provider 请求 → 步间间隙 → 步级重试）
            // 作为一个 GENERATION 操作在 gate 在册：设备连接结构变更的
            // prepare/admission 复查据此判定 busy 拒绝；其他结构级 publish
            // （affected=null）会把本 op 当 victim 取消并重试后不再准入——
            // 空 stableIds 与非 null 的 affectedStableIds 不相交，单工具开关
            // 不会取消整个 turn。生成 job 派发到 admission 的缝由
            // isWorkspaceBusy 探针补上。无工作区会话不登记（设备面不涉及）。
            suspend fun runGenerationTurn() {
            val chatForTurn = requestNodes.map { it.currentMessage }
            // 审批后继续时接着上一条助手消息写，本轮回复就是它；否则等第一次输出
            session.replyMessageId.value = chatForTurn.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.id
            val turn = reusePreparedTurn ?: prepareTurn(
                conversation = conversation,
                assistant = assistant,
                model = model,
                messages = chatForTurn,
                generationType = generationType,
                dryRun = dryRunTurnPreparation,
            )
            frozenTurn = turn
            val preparedSettings = settingsStore.settingsFlow.value
            val assistantId = conversation.assistantId
            val systemPrompt = conversation.customSystemPrompt
            val characterId = conversation.characterId
            val libraryIds = conversation.modeInjectionIds
            val lorebookIds = conversation.lorebookIds
            val tavernMetadata = session.state.value.tavernMetadata
            canReuseFrozenTurn = { current, latestSettings ->
                latestSettings == preparedSettings && current.assistantId == assistantId &&
                    current.customSystemPrompt == systemPrompt && current.characterId == characterId &&
                    current.modeInjectionIds == libraryIds && current.lorebookIds == lorebookIds &&
                    current.tavernMetadata == tavernMetadata
            }
            val startingReply = chatForTurn.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
            val startedMidTurn = startingReply?.isMidTurnAfterToolExecution() == true
            // 世界书激活记录：生成开始前就有的消息不动，之后出现的回复补上记录（见 ActivationRecord）
            val knownMessageIds = conversation.currentMessages.mapTo(HashSet()) { it.id }
            val activationRecord = ActivationRecord.encode(turn.activations)
            // claudelife：每次用户发起的生成（发送/重新生成/审批后继续）一个轮次号；
            // 保活因失败/上下文变化停止后，本轮次后续请求不再重建任务。
            val cacheWarmGeneration = session.cacheWarmer?.newGeneration() ?: 0L
            nativeTitleBaselineTitle = session.state.value.title
            nativeTitleBaselineGeneration = session.state.value.generation
            val requestNativeTitle = settings.enableAutoTitle && nativeTitleBaselineTitle.isBlank()
            nativeTitleActuallyRequested = false
            nativeConversationTitle = null
            // Hand off tool results before a following provider failure can cancel the stream.
            generationLoop.generateTextObserved(
                promptTexts = runTexts,
                settings = settings,
                model = model,
                processingStatus = session.processingStatus,
                messages = chatForTurn,
                assistant = assistant,
                conversationId = conversationId,
                conversationSystemPrompt = conversation.customSystemPrompt,
                turn = turn,
                workspaceCwd = conversation.workspaceCwd,
                harnessMinimalWorkspace = workspace?.harnessMinimal == true,
                exposeUpload = workspace?.exposeUpload != false,
                memories = memoriesFor(assistant),
                inputTransformers = generationInputTransformers(assistant, conversationId),
                outputTransformers = outputTransformers,
                tools = initialSnapshot.tools,
                toolSnapshotProvider = toolSnapshotProvider,
                requestConversationTitle = requestNativeTitle,
                persistToolCheckpoint = { checkpointMessages ->
                    val tagged = ActivationRecord.attach(checkpointMessages, knownMessageIds, activationRecord)
                    val current = getConversationFlow(conversationId).value
                    val merged = preserveMonotonicToolCheckpoints(current.currentMessages, tagged)
                    val updatedConv = current.updateCurrentMessages(merged)
                    updateConversation(conversationId, updatedConv, checkFileRefs = false)
                    session.withPersistence { persistConversationSnapshot(session.state.value) }
                },
                // claudelife：每次真实 provider 请求开始侧（含重试 attempt）
                // 以本次完整构建输入建立/替换本会话的保活任务，旧任务与在途重放同时取消。
                requestObserver = ProviderRequestObserver { providerSetting, requestMessages, params, contextMessages ->
                    if (willInjectDeepSeekNativeTitle(providerSetting, params)) {
                        nativeTitleActuallyRequested = true
                    }
                    val end = contextMessages.lastOrNull()
                    requestEndMessageId = end?.id
                    midTurnAfterToolExecution = end != null && end.role == MessageRole.ASSISTANT &&
                        (end.getTools().any { it.hasOverflowExecutionResult(allowLegacyResult = false) } ||
                            (startedMidTurn && end.id == startingReply?.id))
                    session.cacheWarmer?.start(
                        request = CacheWarmRequest(
                            providerSetting = providerSetting,
                            messages = requestMessages,
                            params = params,
                            contextMessages = contextMessages,
                        ),
                        generation = cacheWarmGeneration,
                        isCurrent = cacheWarmContextCheck(
                            conversationId = conversationId,
                            baseline = contextMessages,
                            modelId = model.id,
                            modelOverrideId = modelOverrideId,
                            assistantId = conversation.assistantId,
                            systemPrompt = conversation.customSystemPrompt,
                            assistantPromptPreset = assistant.promptPreset,
                            assistantTavernMode = assistant.tavernMode,
                            requestProvider = providerSetting,
                            // 本 attempt 实际捕获的策略快照与
                            // observer 启动时刻的别名表（随重试刷新），
                            // isCurrent 闭包与 gate/最新 settings 实际比较。
                            requestPolicy = params.workspaceToolPolicy,
                            requestToolOverrides = settingsStore.settingsFlow.value.toolOverrides,
                            requestPromptFingerprint = runPromptFingerprint,
                        ),
                    )
                },
            ).buffer(0).onCompletion { cause ->
                try {
                    session.finishGenerationAfterStream(
                        cause = cause,
                        save = ::persistConversationSnapshot,
                        onSaveFailure = { saveError ->
                            Log.w(TAG, "final generation save failed ($conversationId)", saveError)
                            addError(saveError, conversationId)
                        },
                    )
                } finally {
                    appEventBus.tryEmit(
                        AppEvent.ChatGenerationEnded(
                            conversationId = conversationId,
                            senderName = senderName,
                            contentPreview = session.state.value.currentMessages.lastOrNull()
                                ?.toText()?.take(50)?.trim() ?: "",
                        )
                    )
                }
            }.let { generationFlow ->
                // collect lambda 与 onCompletion 默认跑在调用协程（Main）上，
                // 每 chunk 的会话重建挪到 Default，避免流式热路径阻塞 UI。
                withContext(Dispatchers.Default) {
                    // 回合中途落库：每一步结束、每多一个工具结果就存一次，进程被杀最多丢正在进行的这一步。
                    // 留下的未执行调用由下次发送/加载时的清理写成 unavailable，与中途停止一样。
                    var executedTools: Int? = null
                    var lastStepFinishReason: String? = null
                    generationFlow.collect { chunk ->
                        when (chunk) {
                            is GenerationChunk.Messages -> {
                                val chunkMessages = ActivationRecord.attach(chunk.messages, knownMessageIds, activationRecord)
                                val currentConv = getConversationFlow(conversationId).value
                                val monotonicMessages = preserveMonotonicToolCheckpoints(currentConv.currentMessages, chunkMessages)
                                val updatedConversation = currentConv.updateCurrentMessages(monotonicMessages)
                                updateConversation(conversationId, updatedConversation, checkFileRefs = false)
                                val reply = monotonicMessages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                                reply?.let {
                                    lastGeneratedReplyId = it.id
                                    session.replyMessageId.value = it.id
                                }
                                val executed = reply?.parts?.count { it is UIMessagePart.Tool && it.isExecuted } ?: 0
                                val previousExecuted = executedTools
                                executedTools = executed
                                if (previousExecuted != null && executed > previousExecuted) saveMidTurn(session)

                                // 通知等边缘副作用由 ChatNotificationManager 消费；
                                // tryEmit 不挂起，事件丢失只影响单次通知更新，不能反压生成链
                                chunkMessages.lastOrNull()?.let { lastMessage ->
                                    appEventBus.tryEmit(
                                        AppEvent.ChatGenerationUpdate(conversationId, lastMessage, senderName)
                                    )
                                }
                            }

                            // 主聊天 UI 以消息列表为准；步结束记录最后一步 finishReason 并落库。
                            is GenerationChunk.StepFinished -> {
                                lastStepFinishReason = chunk.finishReason
                                chunk.conversationTitle?.takeIf { it.isNotBlank() }?.let { title ->
                                    nativeConversationTitle = title
                                }
                                saveMidTurn(session)
                            }
                            is GenerationChunk.GenerationEnd -> {
                                generationEnd = chunk.reason
                                val stopReason = classifyGenerationStopReason(chunk.reason, lastStepFinishReason)
                                if (stopReason != null) {
                                    session.replyMessageId.value?.let { replyId ->
                                        updateConversationNodeMessage(conversationId, replyId) { it.copy(stopReason = stopReason) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
            val generationWorkspaceId = workspace?.id
            if (generationWorkspaceId == null) {
                runGenerationTurn()
            } else {
                runtimeGate.withOperation(
                    workspaceId = generationWorkspaceId,
                    kind = WorkspaceOperationKind.GENERATION,
                    stableIds = emptySet(),
                    handleClass = WorkspaceHandleClass.MODEL_EXECUTION,
                ) { runGenerationTurn() }
            }
        }.onFailure {
            // 协议失败 attempt 的权威清理: 上游错误经 flowOn 上抛时在途 Messages
            // 事件可能已丢, 不能靠 collect 恢复 —— 由 session 权威态按 id 把尾消息
            // 回滚到 attempt 开始前的 baseMessage, 然后无论是否回滚都落库 (最终保存
            // 跳过了协议失败, 不落库会丢掉本轮已执行的步骤)。清理不取消上下文内必须
            // 完成 (普通取消不会带协议异常, 此分支只在真实协议错误时执行)。不按 job 槽位门控: 后继任务的
            // setJob 与本清理之间无互斥, 安全由后继"先 join 前任再读状态"的
            // 排序不变量保证 (见 ConversationSession.rollbackProtocolFailedAttempt)。
            if (it is GenerationAttemptProtocolException) {
                val session = sessions[conversationId]
                if (session != null) {
                    runCatching {
                        withContext(NonCancellable) {
                            session.recoverProtocolFailedAttempt(it) { conversation ->
                                persistProtocolRollbackState(conversationId, conversation)
                            }
                        }
                    }.onFailure { cleanupError ->
                        Log.w(
                            TAG,
                            "protocol attempt rollback failed " +
                                "(code=${it.protocolCode}, conversation=$conversationId)",
                            cleanupError,
                        )
                    }
                }
            }
            // 兜底取消 Live Update 通知（生成开始前失败时 onCompletion 不会执行）
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            runId?.let(session::discardMessageRun)
            if (it is CancellationException) throw it
            sessions[conversationId]?.messageQueue?.pause()

            it.printStackTrace()
            val overflow = it !is CompressionSummaryTruncatedException && it.isContextLengthError()
            val failure = synchronized(session) {
                val latest = session.state.value.messageNodes
                val endId = requestEndMessageId ?: requestNodes.lastOrNull()?.currentMessage?.id
                val end = if (historicalRegenerate) {
                    latest.lastOrNull { node -> node.currentMessage.id == endId }
                } else {
                    latest.lastOrNull()?.takeIf { node ->
                        node.currentMessage.id == endId || node.currentMessage.id == lastGeneratedReplyId
                    }
                }
                val anchor = requestNodes.asReversed()
                    .firstOrNull { node -> node.currentMessage.role == MessageRole.USER }
                    ?.currentMessage
                    ?.let { message ->
                        if (message.isContextCheckpoint) message.checkpointMeta.inTurnAnchor() ?: message.id
                        else message.id
                    }
                val record = if (overflow && end != null && anchor != null) {
                    val generatedTail = latest.lastOrNull()?.takeIf { historicalRegenerate &&
                        it.currentMessage.id == lastGeneratedReplyId
                    }
                    OverflowFailureContext(
                        anchorUserMessageId = anchor,
                        requestEndNodeId = end.id,
                        requestEndMessageId = end.currentMessage.id,
                        isHistoricalRegenerate = historicalRegenerate,
                        midTurnAfterToolExecution = midTurnAfterToolExecution,
                        frozenTurn = frozenTurn,
                        historicalTail = generatedTail?.let { node -> node.id to node.currentMessage.id } ?: historicalTail,
                        canReuseFrozenTurn = canReuseFrozenTurn,
                    ).takeIf { failure ->
                        failure.matches(latest) && requestNodes.withIndex().all { (index, requested) ->
                            val current = latest.getOrNull(index)
                            current != null && current.id == requested.id &&
                                current.currentMessage.id == requested.currentMessage.id &&
                                (requested.currentMessage.role == MessageRole.ASSISTANT ||
                                    requested.currentMessage.parts == current.currentMessage.parts)
                        }
                    }
                } else null
                session.lastOverflowFailure = record
                addError(
                    it,
                    conversationId,
                    title = context.getString(R.string.error_title_generation),
                    solution = if (record != null) ChatErrorSolution.CompressAndRetry else null,
                )
                record
            }
            if (failure != null) scheduleOverflowRetry(session, failure)
            Logging.log(TAG, "handleMessageComplete: $it")
            Logging.log(TAG, it.stackTraceToString())
        }.onSuccess {
            val finalConversation = getConversationFlow(conversationId).value
            if (runId != null && generationEnd != GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL) {
                currentCoroutineContext().ensureActive()
                if (generationEnd == GenerationChunk.GenerationEnd.Reason.COMPLETED) {
                    val reply = lastGeneratedReplyId?.let { replyId ->
                        finalConversation.messageNodes.firstNotNullOfOrNull { node ->
                            node.messages.firstOrNull { it.id == replyId }
                        }
                    }
                    session.finishMessageRun(runId, finalConversation, reply)?.let { (action, text) ->
                        applyAssistivePostAction(conversationId, action, text)
                    }
                } else {
                    session.discardMessageRun(runId)
                }
            }

            when (generationEnd) {
                GenerationChunk.GenerationEnd.Reason.COMPLETED -> {
                    val nativeTitle = nativeConversationTitle?.trim()?.takeIf { it.isNotEmpty() }
                    when {
                        nativeTitle != null -> {
                            launchWithConversationReference(conversationId) {
                                commitGeneratedTitleIfUnchanged(
                                    conversationId = conversationId,
                                    expectedGeneration = nativeTitleBaselineGeneration,
                                    expectedTitle = nativeTitleBaselineTitle,
                                    newTitle = nativeTitle,
                                    onlyWhenBlank = true,
                                )
                            }
                        }
                        nativeTitleActuallyRequested -> {
                            // 方案二已在 DeepSeek 官方接口上请求原生标题，回合完成仍未返回时直接截字兜底，不补发快速模型
                            fallbackTruncatedTitle(finalConversation.currentMessages)?.let { truncated ->
                                launchWithConversationReference(conversationId) {
                                    commitGeneratedTitleIfUnchanged(
                                        conversationId = conversationId,
                                        expectedGeneration = nativeTitleBaselineGeneration,
                                        expectedTitle = nativeTitleBaselineTitle,
                                        newTitle = truncated,
                                        onlyWhenBlank = true,
                                    )
                                }
                            }
                        }
                        else -> {
                            launchAutoTitleGeneration(conversationId, finalConversation)
                        }
                    }
                }
                GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL -> {
                    // 方案一或方案二生效时等待审批恢复并完成本轮再命名，避免在工具审批前过早截字
                    val latestSettings = settingsStore.settingsFlow.value
                    if (!latestSettings.enableDeepSeekTitle && !nativeTitleActuallyRequested) {
                        launchAutoTitleGeneration(conversationId, finalConversation)
                    }
                }
                else -> {
                    // STEP_LIMIT / 未完成不启动新的原生标题任务；老逻辑在方案一/二都未启用时保持不变
                    val latestSettings = settingsStore.settingsFlow.value
                    if (!latestSettings.enableDeepSeekTitle && !nativeTitleActuallyRequested) {
                        launchAutoTitleGeneration(conversationId, finalConversation)
                    }
                }
            }
            launchWithConversationReference(conversationId) {
                generateSuggestion(conversationId, finalConversation)
            }
            // 停在等工具审批时最后一轮还没结束，整理器会把它留到审批之后
            val mayConsolidate = synchronized(session) {
                if (session.lastOverflowFailure === previousOverflow) session.lastOverflowFailure = null
                session.lastOverflowFailure == null && !session.isCompressing
            }
            val assistant = settingsStore.settingsFlow.value.getAssistantById(finalConversation.assistantId)
            if (mayConsolidate && assistant?.enableMemory == true) {
                memoryConsolidationScheduler.onTurnFinished(
                    finalConversation,
                    allowAutoHold = assistant.autoConsolidateMemory,
                )
            }
        }
    }

    private suspend fun applyAssistivePostAction(conversationId: Uuid, action: AssistivePostAction, text: String) {
        try {
            val message = when (action) {
                AssistivePostAction.NONE -> return
                AssistivePostAction.COPY_RESULT -> {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(null, text))
                    R.string.assistive_instruction_copied
                }
                AssistivePostAction.SAVE_AS_NOTE -> {
                    noteRepository.create(text)
                    R.string.assistive_instruction_note_saved
                }
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            addError(e, conversationId, title = context.getString(R.string.assistive_instruction_post_failed), affectsReply = false)
            Toast.makeText(context, R.string.assistive_instruction_post_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- 工作区 CLI：设置 ----

    // 新对话打开前选好的 CLI（非空对话切换 CLI 时另开新对话）；建空白会话时取走
    private val pendingNewCliSessions = java.util.concurrent.ConcurrentHashMap<Uuid, PendingCliOverride>()

    val cliProcessState: StateFlow<me.rerere.rikkihub.data.cli.CliProcessState?> =
        acpSessionManager?.state ?: MutableStateFlow(null)

    /** The next blank conversation [conversationId] starts with this CLI setting. */
    fun prepareNewCliConversation(conversationId: Uuid, cliSession: ConversationCliSession?) {
        if (pendingNewCliSessions.size > 128) {
            val excess = pendingNewCliSessions.size - 128
            val keys = pendingNewCliSessions.keys.iterator()
            repeat(excess) {
                if (keys.hasNext()) pendingNewCliSessions.remove(keys.next())
            }
        }
        pendingNewCliSessions[conversationId] =
            if (cliSession == null) PendingCliOverride.Disabled else PendingCliOverride.Enabled(cliSession)
    }

    private suspend fun isRemoteWorkspace(workspaceId: Uuid?): Boolean =
        workspaceId?.let { workspaceRepository.getById(it.toString())?.remoteEnabled == true } == true

    internal fun observeWorkspaceRemote(workspaceId: Uuid?): kotlinx.coroutines.flow.Flow<Boolean> =
        if (workspaceId == null) flowOf(false)
        else workspaceRepository.getByIdFlow(workspaceId.toString()).map { it?.remoteEnabled == true }.distinctUntilChanged()

    /**
     * Resolves `(workspaceId, usesSharedWorkspace)` for a CLI session:
     * - Bound assistant: uses its own local workspace (`usesSharedWorkspace = false`).
     * - Unbound assistant: borrows the global `sharedCliWorkspaceId` (`usesSharedWorkspace = true`).
     */
    private suspend fun resolveCliWorkspace(assistant: Assistant?, settings: Settings): Pair<String, Boolean> {
        val ownWs = assistant?.workspaceId?.toString()
        if (ownWs != null) {
            if (workspaceRepository.getById(ownWs)?.remoteEnabled == true) {
                throw CliRemoteWorkspaceUnsupportedException(
                    context.getString(R.string.cli_error_remote_workspace),
                )
            }
            return ownWs to false
        }
        val sharedWs = workspaceRepository.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId)
            ?: throw IllegalStateException(context.getString(R.string.cli_error_no_workspace))
        return sharedWs to true
    }

    private suspend fun requireLocalWorkspaceForCli(conversation: Conversation): String {
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId)
        return resolveCliWorkspace(assistant, settings).first
    }

    /** Turns the CLI of an (empty) conversation on, off, or to another agent. */
    suspend fun setConversationCli(conversationId: Uuid, agentId: String?) = withConversationSession(conversationId) { session ->
        initializeSession(session)
        val currentConversation = session.state.value
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(currentConversation.assistantId)
        var usesShared = false
        if (agentId != null) {
            usesShared = resolveCliWorkspace(assistant, settings).second
        }
        val current = currentConversation.cliSession
        if (current?.agentId == agentId && current?.usesSharedWorkspace == usesShared) return@withConversationSession
        acpSessionManager?.closeConversation(conversationId)
        session.updateMetadata(
            update = { conversation ->
                conversation.copy(cliSession = agentId?.let {
                    CliAgent.initialSession(
                        agentId = it,
                        defaultPermissionMode = settings.defaultCliPermissionMode,
                        assistantPermissionMode = assistant?.defaultCliPermissionMode,
                        currentPermissionMode = current?.permissionMode,
                        agentDefaults = settings.cliAgentDefaults,
                        usesSharedWorkspace = usesShared,
                        profileMode = current?.profileMode,
                    )
                })
            },
            persist = { conversationRepo.updateCliSession(conversationId, it.cliSession) },
        )
    }

    /**
     * Atomic Web API entry for `POST /api/conversations/{id}/cli`: loads the real conversation first,
     * validates all requested fields against its assistant/workspace before writing anything, and allows
     * explicit `agentId = null` exit even on remote workspaces.
     */
    suspend fun updateConversationCliFromApi(
        conversationId: Uuid,
        hasAgentId: Boolean,
        agentId: String?,
        permissionMode: CliPermissionMode?,
        modelId: String?,
        modeId: String?,
        hasProfileMode: Boolean = false,
        profileMode: AgyProfileMode? = null,
        hasWorkspaceAgentName: Boolean = false,
        workspaceAgentName: String? = null,
        replaceWorkspaceAgentBody: Boolean? = null,
    ) = withConversationSession(conversationId) { session ->
        initializeSession(session)
        val conversation = session.state.value
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId)
        val wsId = assistant?.workspaceId
        val remote = isRemoteWorkspace(wsId)
        val usesShared = wsId == null
        val hasCliOptions = permissionMode != null || !modelId.isNullOrBlank() || !modeId.isNullOrBlank() ||
            hasProfileMode || hasWorkspaceAgentName || replaceWorkspaceAgentBody != null

        if (hasAgentId && agentId == null) {
            if (remote && hasCliOptions) {
                throw CliRemoteWorkspaceUnsupportedException(
                    context.getString(R.string.cli_error_remote_workspace),
                )
            }
            acpSessionManager?.closeConversation(conversationId)
            session.updateMetadata(
                update = { it.copy(cliSession = null) },
                persist = { conversationRepo.updateCliSession(conversationId, null) },
            )
            return@withConversationSession
        }

        if (remote) {
            throw CliRemoteWorkspaceUnsupportedException(
                context.getString(R.string.cli_error_remote_workspace),
            )
        }
        if (hasAgentId && agentId != null) {
            if (usesShared && workspaceRepository.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId) == null) {
                throw IllegalArgumentException(context.getString(R.string.cli_error_no_workspace))
            }
        }

        val current = conversation.cliSession
        val agentChanged = hasAgentId && current?.agentId != agentId
        val profileChanged = (hasProfileMode && current?.profileMode != profileMode) ||
            (hasWorkspaceAgentName && current?.workspaceAgentName != workspaceAgentName) ||
            (replaceWorkspaceAgentBody != null && current?.replaceWorkspaceAgentBody != replaceWorkspaceAgentBody) ||
            (current != null && current.usesSharedWorkspace != usesShared)
        if (agentChanged || profileChanged) {
            acpSessionManager?.closeConversation(conversationId)
        }
        val effectiveBase = when {
            hasAgentId && agentId != null && current?.agentId != agentId ->
                CliAgent.initialSession(
                    agentId = agentId,
                    defaultPermissionMode = settings.defaultCliPermissionMode,
                    assistantPermissionMode = assistant?.defaultCliPermissionMode,
                    currentPermissionMode = current?.permissionMode,
                    explicitPermissionMode = permissionMode,
                    agentDefaults = settings.cliAgentDefaults,
                    usesSharedWorkspace = usesShared,
                )
            else -> current
        }
        if (effectiveBase != null && !profileChanged) {
            val live = liveCliSession(conversationId)
            if (live != null) {
                val liveConfigOptions = live.runtime.value.configOptions
                if (!modelId.isNullOrBlank()) {
                    val modelOpt = liveConfigOptions.firstOrNull { it.category == "model" }
                    if (modelOpt != null && modelOpt.options.any { it.id == modelId }) {
                        live.setConfigOption(modelOpt.id, modelId)
                    } else {
                        live.setModel(modelId)
                    }
                }
                if (!modeId.isNullOrBlank()) {
                    val modeOpt = liveConfigOptions.firstOrNull { it.category == "mode" }
                    if (modeOpt != null && modeOpt.options.any { it.id == modeId }) {
                        live.setConfigOption(modeOpt.id, modeId)
                    } else {
                        live.setMode(modeId)
                    }
                }
            }
        }
        session.updateMetadata(
            update = { conv ->
                val base = when {
                    hasAgentId && agentId != null && conv.cliSession?.agentId != agentId ->
                        CliAgent.initialSession(
                            agentId = agentId,
                            defaultPermissionMode = settings.defaultCliPermissionMode,
                            assistantPermissionMode = assistant?.defaultCliPermissionMode,
                            currentPermissionMode = conv.cliSession?.permissionMode,
                            explicitPermissionMode = permissionMode,
                            agentDefaults = settings.cliAgentDefaults,
                            usesSharedWorkspace = usesShared,
                        )
                    else -> conv.cliSession
                }
                if (base == null) conv else {
                    val effectiveProfileMode = if (usesShared) {
                        AgyProfileMode.NATIVE_ALIGNED
                    } else if (hasProfileMode) {
                        profileMode
                    } else {
                        base.profileMode
                    }
                    val updated = base.copy(
                        permissionMode = permissionMode ?: base.permissionMode,
                        modelId = modelId?.takeIf { it.isNotBlank() } ?: base.modelId,
                        modeId = modeId?.takeIf { it.isNotBlank() } ?: base.modeId,
                        profileMode = effectiveProfileMode,
                        workspaceAgentName = if (usesShared) null else if (hasWorkspaceAgentName) workspaceAgentName?.trim()?.takeIf { it.isNotEmpty() } else base.workspaceAgentName,
                        replaceWorkspaceAgentBody = replaceWorkspaceAgentBody ?: base.replaceWorkspaceAgentBody,
                        usesSharedWorkspace = usesShared,
                        agentProfileHash = if (profileChanged) null else base.agentProfileHash,
                    )
                    conv.copy(cliSession = updated)
                }
            },
            persist = { conversationRepo.updateCliSession(conversationId, it.cliSession) },
        )
    }

    /** Updates `agy` profile mode / workspace agent options on an active CLI conversation. */
    suspend fun setCliProfileOptions(
        conversationId: Uuid,
        profileMode: AgyProfileMode? = null,
        workspaceAgentName: String? = null,
        clearWorkspaceAgentName: Boolean = false,
        replaceWorkspaceAgentBody: Boolean? = null,
    ) = withConversationSession(conversationId) { session ->
        initializeSession(session)
        val current = session.state.value.cliSession ?: return@withConversationSession
        val nextMode = profileMode ?: current.profileMode
        val nextAgentName = when {
            clearWorkspaceAgentName -> null
            workspaceAgentName != null -> workspaceAgentName.trim().takeIf { it.isNotEmpty() }
            else -> current.workspaceAgentName
        }
        val nextReplace = replaceWorkspaceAgentBody ?: current.replaceWorkspaceAgentBody
        val changed = nextMode != current.profileMode ||
            nextAgentName != current.workspaceAgentName ||
            nextReplace != current.replaceWorkspaceAgentBody
        if (!changed) return@withConversationSession
        acpSessionManager?.closeConversation(conversationId)
        session.updateMetadata(
            update = { conv ->
                conv.cliSession?.let { cli ->
                    conv.copy(
                        cliSession = cli.copy(
                            profileMode = nextMode,
                            workspaceAgentName = nextAgentName,
                            replaceWorkspaceAgentBody = nextReplace,
                            agentProfileHash = null,
                        ),
                    )
                } ?: conv
            },
            persist = { conversationRepo.updateCliSession(conversationId, it.cliSession) },
        )
    }

    /** Strictly read-only pre-send composition preview + parsed host `transcript.jsonl` trace for `AgyGuardSheet` & Web API. */
    suspend fun buildAgyContextPreview(conversationId: Uuid): Pair<AgyContextPreview, AgyTranscriptTrace>? {
        val profileStore = agyProfileStore ?: return null
        val conversation = sessions[conversationId]?.state?.value
            ?: conversationRepo.getConversationById(conversationId)
            ?: return null
        val cli = conversation.cliSession ?: return null
        if (cli.agentId != CliAgent.AGY) return null
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId) ?: return null
        val (workspaceId, usesShared) = runCatching { resolveCliWorkspace(assistant, settings) }.getOrNull() ?: return null
        val isStandaloneShared = workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
        val workspace = if (isStandaloneShared) null else (workspaceRepository.getById(workspaceId) ?: return null)
        if (workspace?.remoteEnabled == true) return null
        val filesScope = if (!usesShared && conversation.workspaceCwdScoped) {
            me.rerere.workspace.WorkspaceFilesScope.normalize(conversation.workspaceCwd)
        } else null
        val messages = conversation.currentMessages
        val hasUploadAttachments = messages.any { msg ->
            msg.parts.any { it is UIMessagePart.Image || it is UIMessagePart.Document || it is UIMessagePart.Audio || it is UIMessagePart.Video }
        }
        val exposedTargets = if (usesShared) {
            buildSet { if (hasUploadAttachments) add("/upload") }
        } else {
            workspaceRepository.exposedTargetsReadOnly(workspaceId, filesScope).withBuiltinSkillsMount()
        }
        val exposeUpload = "/upload" in exposedTargets
        val rootfsEnv = if (usesShared) null else workspace?.let { workspaceRepository.rootfsEnvironment(it) }
        val localWsDir = workspaceRepository.localWorkspaceDir(workspaceId, createIfMissing = false)
        val localFilesDir = if (usesShared) null else workspaceRepository.localFilesDir(workspaceId)
        val guardConfig = localWsDir?.let { withContext(Dispatchers.IO) { agyGuardConfigStore.load(it) } } ?: AgyGuardConfig()

        val baseBuiltin = profileStore.resolveAllowedBuiltinTools(workspace, assistant, guardConfig, usesShared)
        val projectedSubagents = if (usesShared) emptyList() else AgyProfileStore.projectWorkspaceSubagentPresets(workspace, baseBuiltin)
        val effectiveMode = profileStore.resolveEffectiveMode(cli, guardConfig, usesShared)
        val hasReadFileTool = effectiveMode == AgyProfileMode.RAW_AGY || "read_file" in baseBuiltin
        val transcript = if (messages.isNotEmpty()) {
            CliPrompts.transcript(messages.map(DiceRecord::withUserBlocks), filesScope = filesScope, exposeUpload = exposeUpload)
        } else {
            emptyList()
        }
        val userNotes = if (messages.isNotEmpty()) {
            withContext(Dispatchers.IO) { acpSessionManager?.history?.readUserNotes(conversationId) }
        } else null
        val inlineHistory = if (settings.cliHistoryPrompt.enabled && !hasReadFileTool && transcript.isNotEmpty()) {
            CliHistory.buildInlineHistory(transcript, userNotes = userNotes)
        } else null
        val skillDelivery = CliPrompts.skillDelivery(
            assistant = assistant,
            allSkills = skillManager?.listSkillsReadOnly().orEmpty(),
            usesSharedWorkspace = usesShared,
            canReadFiles = hasReadFileTool,
            exposedTargets = exposedTargets,
            filesScope = filesScope,
        )

        val nativeTools = buildList {
            addAll(
                AcpLocalBridge.nativeToolsToBridge(
                    chatToolFactory.buildCliNativeTools(
                        settings, assistant,
                        bridgeSkills = skillDelivery?.via == CliPrompts.SkillDelivery.Via.TOOL,
                    ),
                ),
            )
            if (inlineHistory?.truncated == true) {
                add(AcpLocalBridge.buildHistoryReadTool(transcript))
            }
        }
        val exposedTools = AcpLocalBridge.buildExposedTools(
            nativeTools = nativeTools,
            externalTools = AcpLocalBridge.externalToolsForAssistant(mcpManager, assistant),
        )
        val memoryFiles = if (assistant.enableMemory) memoryRepository.getFiles(assistant.memoryId) else emptyList()
        val cheatSheet = AcpLocalBridge.buildToolCheatSheet(exposedTools).takeIf { it.isNotBlank() }
        val cliModel = cliVirtualModel(cli)
        val previewTurn = prepareTurn(
            conversation = conversation,
            assistant = assistant,
            model = cliModel,
            messages = messages,
            generationType = GenerationType.NORMAL,
            dryRun = true,
        )
        val (appendix, appendixSections) = CliPrompts.rikkihubAppendixDetailed(
            assistant = assistant,
            settings = settings,
            exposedTargets = exposedTargets,
            filesScope = filesScope,
            rootfsEnvironment = rootfsEnv,
            usesSharedWorkspace = usesShared,
            memoryFiles = memoryFiles,
            bookPromptLanguage = if (usesShared) null else workspace?.promptLanguage(),
            bridgedToolCheatSheet = cheatSheet,
            skillDelivery = skillDelivery,
        )
        val (prompt, stablePromptSections) = CliTavernAdapter.buildStablePromptDetailed(previewTurn, appendix, appendixSections)
        val promptHash = CliPrompts.hash(prompt)
        val prepared = withContext(Dispatchers.IO) {
            profileStore.prepareProfile(
                conversationId = conversationId,
                cliSession = cli,
                workspace = workspace,
                hostFilesDir = localFilesDir,
                filesScope = filesScope,
                assistant = assistant,
                guardConfig = guardConfig,
                stableSystemPrompt = prompt,
                bridgedMcpTools = exposedTools.keys.toList(),
                projectedSubagents = projectedSubagents,
                usesSharedWorkspace = usesShared,
                writeToDisk = false,
                stablePromptSections = stablePromptSections,
            )
        }

        val isManagedAgy = prepared.effectiveMode != AgyProfileMode.RAW_AGY
        val effectiveProfileHash = prepared.agentProfileHash
        val effectiveRuntimeGeneration = workspaceRepository.cliHostGeneration(workspaceId)
        val liveSnapshot = acpSessionManager?.livePreviewSnapshot(conversationId, cli.acpSessionId)
        val hostKeyDiverged = cli.hostKey != null && cli.hostKey != workspaceId
        val generationDiverged = cli.runtimeGeneration != null &&
            effectiveRuntimeGeneration != null &&
            cli.runtimeGeneration != effectiveRuntimeGeneration
        val rebuildReasons = computeAgyRebuildReasons(
            cli = cli,
            promptHash = promptHash,
            effectiveProfileHash = effectiveProfileHash,
            isManagedAgy = isManagedAgy,
            hostKeyDiverged = hostKeyDiverged,
            generationDiverged = generationDiverged,
            messages = messages,
            hasExposedTools = exposedTools.isNotEmpty(),
            activeSessionId = liveSnapshot?.activeSessionId,
        )
        val willRebuild = cli.acpSessionId == null || rebuildReasons.isNotEmpty()
        val diskProfileStatus = when {
            !isManagedAgy || prepared.usesWorkspaceAgentOwnBody -> "NOT_APPLICABLE"
            withContext(Dispatchers.IO) { profileStore.hasDiskMainAgentFile(conversationId, prepared.resolvedAgentName) } -> "READY"
            else -> "NOT_WRITTEN"
        }
        val workspaceAgentBodyUnverified = prepared.usesWorkspaceAgentOwnBody && cli.acpSessionId != null && rebuildReasons.isEmpty()
        val configSyncStatus = when {
            cli.acpSessionId == null -> "NO_SESSION"
            rebuildReasons.isNotEmpty() -> "REBUILD_REQUIRED"
            workspaceAgentBodyUnverified -> "BODY_UNVERIFIED"
            else -> "SYNCED"
        }
        val (dynamicSections, dynamicTavern) = buildAgyPreviewDynamicSections(
            conversationId = conversationId,
            conversation = conversation,
            assistant = assistant,
            workspaceId = workspaceId,
            workspace = workspace,
            usesShared = usesShared,
            cli = cli,
            messages = messages,
            transcript = transcript,
            userNotes = userNotes,
            historyPrompt = settings.cliHistoryPrompt,
            inlineHistoryText = inlineHistory?.blockText?.takeIf { it.isNotBlank() },
            previewTurn = previewTurn,
            willRebuild = willRebuild,
            liveInjectedWorldInfoHashes = liveSnapshot?.injectedWorldInfoHashes.orEmpty(),
        )
        val alignment = AgyRuntimeAlignment(
            acpSessionId = cli.acpSessionId,
            processAlive = liveSnapshot?.processAlive == true,
            processBusy = liveSnapshot?.processBusy == true,
            activeSessionId = liveSnapshot?.activeSessionId,
            diskProfileStatus = diskProfileStatus,
            configSyncStatus = configSyncStatus,
            rebuildReasons = rebuildReasons,
            workspaceAgentBodyUnverified = workspaceAgentBodyUnverified,
            worldInfoDedupCandidateCount = dynamicTavern.candidateWorldInfoCount,
            worldInfoDedupSkippedCount = dynamicTavern.skippedByDedupCount,
        )
        val enrichedPreview = prepared.preview.copy(
            dynamicSections = dynamicSections,
            runtimeAlignment = alignment,
        )
        val trace = readAgyTraceForSession(
            cli = cli,
            currentWorkspaceId = workspaceId,
            hostKeyDiverged = hostKeyDiverged,
            generationDiverged = generationDiverged,
        )
        return enrichedPreview to trace
    }

    private fun computeAgyRebuildReasons(
        cli: ConversationCliSession,
        promptHash: String,
        effectiveProfileHash: String,
        isManagedAgy: Boolean,
        hostKeyDiverged: Boolean,
        generationDiverged: Boolean,
        messages: List<UIMessage>,
        hasExposedTools: Boolean,
        activeSessionId: String?,
    ): List<String> {
        val sid = cli.acpSessionId ?: return emptyList()
        val reasons = mutableListOf<String>()
        if (cli.needsHistorySeed) reasons += "NEEDS_HISTORY_SEED"
        if (cli.systemPromptHash != promptHash) reasons += "SYSTEM_PROMPT_CHANGED"
        val profileDiverged = when {
            cli.agentProfileHash != null -> cli.agentProfileHash != effectiveProfileHash
            isManagedAgy -> true
            else -> false
        }
        if (profileDiverged) reasons += "AGENT_PROFILE_CHANGED"
        if (hostKeyDiverged) reasons += "HOST_CHANGED"
        if (generationDiverged) reasons += "RUNTIME_GENERATION_CHANGED"
        if (cli.historyFingerprint != CliPrompts.fingerprint(messages)) reasons += "HISTORY_CHANGED"
        if (isManagedAgy && hasExposedTools && activeSessionId != sid) reasons += "MANAGED_MCP_COLD_START"
        return reasons
    }

    private suspend fun buildAgyPreviewDynamicSections(
        conversationId: Uuid,
        conversation: Conversation,
        assistant: Assistant,
        workspaceId: String,
        workspace: me.rerere.rikkihub.data.db.entity.WorkspaceEntity?,
        usesShared: Boolean,
        cli: ConversationCliSession,
        messages: List<UIMessage>,
        transcript: List<CliPrompts.TranscriptEntry>,
        userNotes: String?,
        historyPrompt: CliHistoryPrompt,
        inlineHistoryText: String?,
        previewTurn: me.rerere.rikkihub.data.ai.tavern.PreparedTurn,
        willRebuild: Boolean,
        liveInjectedWorldInfoHashes: Map<String, String>,
    ): Pair<List<AgyContextSection>, me.rerere.rikkihub.data.cli.CliDynamicTavernInjection> {
        val activeBookHistory = bookHistory ?: runCatching {
            org.koin.java.KoinJavaComponent.getKoin().get<BookHistory>()
        }.getOrNull()
        val dynamicSections = mutableListOf<AgyContextSection>()
        if (willRebuild && transcript.isNotEmpty() && historyPrompt.enabled) {
            val isShortSingle = transcript.size == 1 &&
                (transcript.first().body.toByteArray(Charsets.UTF_8).size +
                    (userNotes?.toByteArray(Charsets.UTF_8)?.size ?: 0)) <= CliHistory.SINGLE_MESSAGE_INLINE_MAX_BYTES
            val historyGuide = when {
                inlineHistoryText != null -> inlineHistoryText
                isShortSingle -> CliHistory.buildInlineHistory(transcript, userNotes = userNotes).blockText.takeIf { it.isNotBlank() }
                else -> historyPrompt.effectiveGuide
            }
            if (historyGuide != null) {
                val isInline = inlineHistoryText != null || isShortSingle
                dynamicSections += AgyContextSection(
                    key = "history_guide",
                    label = if (isInline) "Earlier conversation (inline)" else "History guide (/.antihistory)",
                    layer = "DYNAMIC_TURN",
                    delivery = "USER_PROMPT_BLOCK",
                    chars = historyGuide.length,
                    content = historyGuide,
                    note = if (cli.acpSessionId == null) "首轮新建会话时附带" else "下轮重建会话时附带",
                )
            }
        }
        val bookLocks = if (usesShared) null else runCatching {
            val language = workspace?.promptLanguage() ?: return@runCatching null
            activeBookHistory
                ?.peekCliLockNews(workspaceId, conversationId.toString(), willRebuild)
                ?.let { (locks, notices) ->
                    BookLockPrompts.cliBlock(language, locks, notices) { "${me.rerere.workspace.WorkspaceManager.ROOTFS_WORKSPACE_DIR}/$it" }
                }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        if (bookLocks != null) {
            dynamicSections += AgyContextSection(
                key = "book_locks",
                label = "Book finalize locks",
                layer = "DYNAMIC_TURN",
                delivery = "USER_PROMPT_BLOCK",
                chars = bookLocks.length,
                content = bookLocks,
            )
        }
        val firstFileSnapshotBlock = if (
            !usesShared &&
            messages.none { it.role == MessageRole.USER } &&
            workspace?.firstMessageFileSnapshot == true
        ) {
            runCatching {
                workspaceRepository.fileSnapshotForFirstMessage(
                    workspaceId,
                    conversation.workspaceCwd,
                    conversation.workspaceCwdScoped,
                )
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        } else null
        if (firstFileSnapshotBlock != null) {
            dynamicSections += AgyContextSection(
                key = "first_file_snapshot",
                label = "First-message file snapshot",
                layer = "DYNAMIC_TURN",
                delivery = "USER_PROMPT_BLOCK",
                chars = firstFileSnapshotBlock.length,
                content = firstFileSnapshotBlock,
            )
        }
        val timeReminderBlock = if (assistant.enableTimeReminder) {
            CliPrompts.buildTimeReminderBlock(
                history = messages,
                currentUserMessage = UIMessage(role = MessageRole.USER, parts = emptyList()),
                intervalMinutes = assistant.timeReminderIntervalMinutes,
            )
        } else null
        if (timeReminderBlock != null) {
            dynamicSections += AgyContextSection(
                key = "time_reminder",
                label = "Time reminder",
                layer = "DYNAMIC_TURN",
                delivery = "USER_PROMPT_BLOCK",
                chars = timeReminderBlock.length,
                content = timeReminderBlock,
            )
        }
        val alreadyInjectedHashes = if (willRebuild) emptyMap() else liveInjectedWorldInfoHashes
        val dynamicTavern = CliTavernAdapter.buildDynamicLayer(
            turn = previewTurn,
            alreadyInjectedHashes = alreadyInjectedHashes,
            userMessageCount = messages.count { it.role == MessageRole.USER && !it.isSynthetic } + 1,
        )
        dynamicTavern.sections.forEach { sec ->
            dynamicSections += AgyContextSection(
                key = sec.key,
                label = sec.label,
                layer = "DYNAMIC_TURN",
                delivery = "USER_PROMPT_BLOCK",
                chars = sec.content.length,
                content = sec.content,
            )
        }
        return dynamicSections to dynamicTavern
    }

    private suspend fun readAgyTraceForSession(
        cli: ConversationCliSession,
        currentWorkspaceId: String,
        hostKeyDiverged: Boolean,
        generationDiverged: Boolean,
    ): AgyTranscriptTrace {
        if (cli.acpSessionId.isNullOrBlank()) {
            return AgyTranscriptTrace(available = false, diagnosticCode = "NO_SESSION")
        }
        if (generationDiverged) {
            return AgyTranscriptTrace(sessionId = cli.acpSessionId, available = false, diagnosticCode = "HOST_MISMATCH")
        }
        val traceHostId = cli.hostKey ?: currentWorkspaceId
        val traceHostRemote = traceHostId != me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID &&
            workspaceRepository.getById(traceHostId)?.remoteEnabled == true
        val traceLinuxDir = if (traceHostRemote) null else workspaceRepository.localLinuxDir(traceHostId)
        if (traceLinuxDir == null) {
            return AgyTranscriptTrace(
                sessionId = cli.acpSessionId,
                available = false,
                diagnosticCode = if (hostKeyDiverged) "HOST_MISMATCH" else "HOST_UNAVAILABLE",
            )
        }
        return withContext(Dispatchers.IO) {
            val parsed = AgyProfileStore.readTranscriptTrace(traceLinuxDir, cli.acpSessionId)
            if (!parsed.available && parsed.diagnosticCode == "FILE_MISSING" && hostKeyDiverged) {
                parsed.copy(diagnosticCode = "HOST_MISMATCH")
            } else {
                parsed
            }
        }
    }

    /** Strictly read-only on-demand step detail bound to this conversation's active `acpSessionId`. */
    suspend fun readAgyTranscriptStepDetail(
        conversationId: Uuid,
        expectedSessionId: String,
        sourceStepIndex: Int,
    ): AgyTranscriptStepDetail? {
        if (expectedSessionId.isBlank() || sourceStepIndex < 0) return null
        val conversation = sessions[conversationId]?.state?.value
            ?: conversationRepo.getConversationById(conversationId)
            ?: return null
        val cli = conversation.cliSession ?: return null
        if (cli.agentId != CliAgent.AGY) return null
        val actualSessionId = cli.acpSessionId ?: return null
        if (actualSessionId != expectedSessionId) return null
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId) ?: return null
        val (resolvedWorkspaceId, _) = runCatching { resolveCliWorkspace(assistant, settings) }.getOrNull() ?: return null
        val traceHostId = cli.hostKey ?: resolvedWorkspaceId
        val effectiveRuntimeGeneration = workspaceRepository.cliHostGeneration(traceHostId)
        val generationDiverged = cli.runtimeGeneration != null &&
            effectiveRuntimeGeneration != null &&
            cli.runtimeGeneration != effectiveRuntimeGeneration
        if (generationDiverged) return null
        val isStandaloneShared = traceHostId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
        if (!isStandaloneShared && workspaceRepository.getById(traceHostId)?.remoteEnabled == true) return null
        val traceLinuxDir = workspaceRepository.localLinuxDir(traceHostId) ?: return null
        return withContext(Dispatchers.IO) {
            AgyProfileStore.readTranscriptStepDetail(traceLinuxDir, actualSessionId, sourceStepIndex)
        }
    }

    /**
     * Runs the built-in `AgyGuardEvaluator` self-test suite plus an end-to-end loopback `curl -> /hook`
     * connectivity & dual-token isolation probe inside the workspace container.
     */
    suspend fun runAgyGuardSelfTest(workspaceId: String): AgySelfTestReport {
        val isStandaloneShared = workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
        val workspace = if (isStandaloneShared) null else (workspaceRepository.getById(workspaceId)
            ?: throw NoSuchElementException("Workspace not found: $workspaceId"))
        val localWsDir = workspaceRepository.localWorkspaceDir(workspaceId)
        val localFilesDir = if (isStandaloneShared) null else workspaceRepository.localFilesDir(workspaceId)
        val guardConfig = localWsDir?.let { agyGuardConfigStore.load(it) } ?: AgyGuardConfig()
        val allowedSubagents = (guardConfig.allowedWorkspaceSubagents + guardConfig.customAllowedSubagents)
            .map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val isSharedRuntime = isStandaloneShared || (workspace?.isSharedRuntime == true)
        val evalCtx = AgyGuardEvalContext(
            workspaceId = workspaceId,
            hostFilesDir = localFilesDir,
            usesSharedWorkspace = isStandaloneShared,
            isSharedRuntime = isSharedRuntime,
            isBookWorkspace = !isStandaloneShared && workspace?.bookMode == true,
            bookPromptLanguage = workspace?.promptLanguage() ?: me.rerere.rikkihub.data.ai.tools.BookPromptLanguage.ZH,
            config = guardConfig,
            allowedBuiltinTools = if (isStandaloneShared) emptySet() else setOf("read_file", "write_file", "edit_file", "run_command", "invoke_subagent"),
            allowedSubagents = allowedSubagents,
        )
        val liveProbe: suspend () -> AgySelfTestItem = {
            if (workspace?.remoteEnabled == true) {
                AgySelfTestItem(
                    id = "live_hook_probe",
                    name = "curl_hook_bridge",
                    passed = false,
                    expected = "allow",
                    actual = "remote_unsupported",
                    detail = context.getString(R.string.cli_error_remote_workspace),
                )
            } else if (!workspaceRepository.hasRootfsCurl(workspaceId)) {
                AgySelfTestItem(
                    id = "live_hook_probe",
                    name = "curl_hook_bridge",
                    passed = false,
                    expected = "allow",
                    actual = "missing_curl",
                    detail = context.getString(R.string.cli_error_curl_missing),
                )
            } else {
                val bridge = AcpLocalBridge(ActiveTurnContext(guardContext = evalCtx.copy(config = guardConfig.copy(logDenied = false)))).start()
                try {
                    val escapedToken = bridge.hookToken.replace("'", "'\\''")
                    val hookUrl = bridge.hookEndpointUrl
                    val mcpUrl = bridge.mcpEndpointUrl
                    val script = buildString {
                        appendLine("umask 077")
                        appendLine("CFG=\$(mktemp /tmp/.rikki-st.XXXXXX)")
                        appendLine("trap 'rm -f \"\$CFG\"' EXIT")
                        appendLine("printf 'header = \"Authorization: Bearer %s\"\\nheader = \"Content-Type: application/json\"\\n' '$escapedToken' > \"\$CFG\"")
                        appendLine("HOOK_RESP=\$(curl -fsS --noproxy '*' --connect-timeout 2 --max-time 5 -K \"\$CFG\" --data-binary '{\"hookEventName\":\"PreToolUse\",\"toolCall\":{\"id\":\"selftest\",\"name\":\"read_file\",\"args\":{\"Path\":\"/workspace/README.md\"}}}' '$hookUrl' 2>&1 || true)")
                        appendLine("MCP_CODE=\$(curl -sS --noproxy '*' --connect-timeout 2 --max-time 5 -o /dev/null -w '%{http_code}' -K \"\$CFG\" --data-binary '{}' '$mcpUrl' 2>/dev/null || echo 000)")
                        appendLine("printf 'HOOK=%s\\nMCP=%s\\n' \"\$HOOK_RESP\" \"\$MCP_CODE\"")
                    }
                    val res = workspaceRepository.executeLocalCommand(workspaceId, script, timeoutMillis = 15_000L)
                    val hookLine = res.stdout.lines().firstOrNull { it.startsWith("HOOK=") }?.removePrefix("HOOK=").orEmpty()
                    val mcpCode = res.stdout.lines().firstOrNull { it.startsWith("MCP=") }?.removePrefix("MCP=").orEmpty().trim()
                    val expectedDecision = if (isStandaloneShared) "deny" else "allow"
                    val ok = hookLine.contains("\"$expectedDecision\"") && mcpCode == "401"
                    AgySelfTestItem(
                        id = "live_hook_probe",
                        name = "curl_hook_bridge",
                        passed = ok,
                        expected = "hook=$expectedDecision, mcp_with_hook_token=401",
                        actual = "hook=$hookLine, mcp=$mcpCode",
                        detail = if (ok) "curl --noproxy '*' loopback & dual-token isolation OK" else res.stderr.take(200),
                    )
                } finally {
                    bridge.close()
                }
            }
        }
        return AgyGuardEvaluator.runSelfTest(evalCtx, liveHookProbe = liveProbe)
    }

    /** Exits CLI mode in place for an existing conversation, keeping its message history for ordinary chat. */
    suspend fun exitCliToOrdinaryChat(conversationId: Uuid) = withConversationSession(conversationId) { session ->
        initializeSession(session)
        acpSessionManager?.closeConversation(conversationId)
        session.updateMetadata(
            update = { it.copy(cliSession = null) },
            persist = { conversationRepo.updateCliSession(conversationId, null) },
        )
    }

    suspend fun setCliPermissionMode(conversationId: Uuid, mode: CliPermissionMode) =
        updateCliSession(conversationId) { it.copy(permissionMode = mode) }

    /** A session config option (model, thinking level, mode); applied now when the agent runs, kept for new sessions. */
    suspend fun setCliConfigOption(conversationId: Uuid, configId: String, value: String) {
        val live = liveCliSession(conversationId)
        live?.setConfigOption(configId, value)
        val liveCategory = live?.runtime?.value?.configOptions?.firstOrNull { it.id == configId }?.category
        updateCliSession(conversationId) { cli ->
            val category = liveCategory
                ?: acpSessionManager?.catalogStore?.resolve(cli.agentId, cli.hostKey)
                    ?.configOptions?.firstOrNull { it.id == configId }?.category
            cli.copy(
                configValues = cli.configValues + (configId to value),
                modelId = if (category == "model" || configId == "model") null else cli.modelId,
                modeId = if (category == "mode" || configId == "mode") null else cli.modeId,
            )
        }
    }

    suspend fun setCliModel(conversationId: Uuid, modelId: String) {
        liveCliSession(conversationId)?.setModel(modelId)
        updateCliSession(conversationId) { it.copy(modelId = modelId) }
    }

    suspend fun setCliMode(conversationId: Uuid, modeId: String) {
        liveCliSession(conversationId)?.setMode(modeId)
        updateCliSession(conversationId) { it.copy(modeId = modeId) }
    }

    /**
     * Probes available models/modes/configOptions for [agentId] without sending a chat message,
     * caching the discovered catalog in [AcpSessionManager.catalogStore].
     */
    suspend fun probeCliCatalog(agentId: String, workspaceId: String? = null): me.rerere.rikkihub.data.cli.AcpRuntimeInfo {
        val manager = acpSessionManager ?: error("CLI sessions are not configured")
        val settings = settingsStore.settingsFlow.first()
        val agent = CliAgent.find(settings, agentId)
            ?: throw IllegalStateException(context.getString(R.string.cli_error_agent_missing))
        val targetWorkspaceId = if (!workspaceId.isNullOrBlank()) {
            if (workspaceId != me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID &&
                workspaceRepository.getById(workspaceId)?.remoteEnabled == true
            ) {
                throw CliRemoteWorkspaceUnsupportedException(context.getString(R.string.cli_error_remote_workspace))
            }
            workspaceId
        } else {
            workspaceRepository.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId)
                ?: workspaceRepository.listFlow().first()
                    .firstOrNull { !it.remoteEnabled && it.shellStatus == me.rerere.workspace.WorkspaceShellStatus.READY.name }
                    ?.id
                ?: throw IllegalStateException(context.getString(R.string.cli_probe_no_runtime))
        }
        return try {
            manager.probeCatalog(targetWorkspaceId, agent)
        } catch (error: Throwable) {
            throw cliError(error, agent, targetWorkspaceId)
        }
    }

    /** Ends the agent process; the next message starts a new agent session carrying the chat so far. */
    suspend fun restartCliSession(conversationId: Uuid) = withConversationSession(conversationId) { session ->
        initializeSession(session)
        val conversation = session.state.value
        val settings = settingsStore.settingsFlow.first()
        val wsId = settings.getAssistantById(conversation.assistantId)?.workspaceId
        acpSessionManager?.closeConversation(conversationId)
        if (isRemoteWorkspace(wsId)) {
            throw CliRemoteWorkspaceUnsupportedException(
                context.getString(R.string.cli_error_remote_workspace),
            )
        }
        session.updateMetadata(
            update = { conv -> conv.cliSession?.let { conv.copy(cliSession = it.reset()) } ?: conv },
            persist = { conversationRepo.updateCliSession(conversationId, it.cliSession) },
        )
    }

    fun cliStderrTail(conversationId: Uuid): String? =
        acpSessionManager?.liveSession(conversationId)?.stderrTail()

    private fun liveCliSession(conversationId: Uuid): AcpSession? = acpSessionManager?.liveSession(conversationId)

    /**
     * `!command` in a CLI chat: runs once in the conversation's working directory and records the
     * command and its output as a local tool card. The agent does not see it, and its session stays
     * in step with the chat (the card does not count as an edit of the history).
     */
    suspend fun runCliShellCommand(conversationId: Uuid, command: String) = withConversationSession(conversationId) { session ->
        initializeSession(session)
        val conversation = session.state.value
        val cli = conversation.cliSession ?: return@withConversationSession
        val workspaceId = requireLocalWorkspaceForCli(conversation)
        val filesScope = if (conversation.workspaceCwdScoped) {
            me.rerere.workspace.WorkspaceFilesScope.normalize(conversation.workspaceCwd)
        } else null
        val cwd = conversation.workspaceCwd.orEmpty()
            .removePrefix(me.rerere.workspace.WorkspaceManager.ROOTFS_WORKSPACE_DIR).trim('/')
        val started = Clock.System.now()
        val result = workspaceRepository.executeCommand(workspaceId, command, cwd = cwd, filesScope = filesScope)
        val output = buildString {
            append(result.stdout)
            if (result.stderr.isNotBlank()) {
                if (isNotEmpty() && !endsWith("\n")) append("\n")
                append(result.stderr)
            }
            if (result.exitCode != 0) append("\n[exit code: ${result.exitCode}]")
        }.ifBlank { "[exit code: ${result.exitCode}]" }
        val card = UIMessagePart.Tool(
            toolCallId = "shell-${Uuid.random()}",
            toolName = AcpParts.TOOL_PREFIX + "shell",
            input = buildJsonObject { put("command", command) }.toString(),
            output = listOf(UIMessagePart.Text(output)),
            metadata = buildJsonObject {
                putJsonObject(AcpParts.META_KEY) {
                    put("kind", "execute")
                    put("title", command)
                    put("status", if (result.exitCode == 0) "completed" else "failed")
                    put("local", true)
                }
            },
            startedAt = started,
            finishedAt = Clock.System.now(),
        )
        val before = conversation.currentMessages
        val updated = conversation.copy(
            messageNodes = conversation.messageNodes +
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("!$command"))).toMessageNode() +
                UIMessage(role = MessageRole.ASSISTANT, parts = listOf(card)).toMessageNode(),
        )
        saveConversation(conversationId, updated)
        if (cli.historyFingerprint == CliPrompts.fingerprint(before)) {
            updateCliSession(conversationId) { it.copy(historyFingerprint = CliPrompts.fingerprint(session.state.value.currentMessages)) }
        }
    }

    // ---- 工作区 CLI 回合 ----

    /**
     * One CLI turn for the last user message: the agent process (reused or started), its session
     * (resumed, or new with the history when the chat diverged from what the agent saw), the
     * prompt, and the streamed reply folded into a new assistant message. Permission requests
     * become Pending tool cards (or are allowed at once in AUTO); see [handleToolApproval].
     */
    private suspend fun handleCliMessageComplete(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        val manager = checkNotNull(acpSessionManager) { "CLI sessions are not available" }
        finishStaleCliTools(conversationId)
        val settings = settingsStore.settingsFlow.first()
        val conversation = session.state.value
        val cli = conversation.cliSession ?: return
        val assistant = settings.getAssistantById(conversation.assistantId)
            ?: throw IllegalStateException(context.getString(R.string.cli_error_no_workspace))
        val (workspaceId, usesSharedWorkspace) = resolveCliWorkspace(assistant, settings)
        val workspace = workspaceRepository.getById(workspaceId)
        if (workspace?.remoteEnabled == true) {
            throw CliRemoteWorkspaceUnsupportedException(
                context.getString(R.string.cli_error_remote_workspace),
            )
        }
        val agent = CliAgent.find(settings, cli.agentId)
            ?: throw IllegalStateException(context.getString(R.string.cli_error_agent_missing))
        val messages = conversation.currentMessages
        val userMessage = messages.lastOrNull()?.takeIf { it.role == MessageRole.USER } ?: return
        val history = messages.dropLast(1)

        val filesScope = if (!usesSharedWorkspace && conversation.workspaceCwdScoped) {
            me.rerere.workspace.WorkspaceFilesScope.normalize(conversation.workspaceCwd)
        } else null
        val cwd = if (usesSharedWorkspace) {
            me.rerere.workspace.WorkspaceManager.ROOTFS_WORKSPACE_DIR
        } else {
            conversation.workspaceCwd
                ?: filesScope?.let(me.rerere.workspace.WorkspaceFilesScope::guestPath)
                ?: me.rerere.workspace.WorkspaceManager.ROOTFS_WORKSPACE_DIR
        }
        val hasUploadAttachments = messages.any { msg ->
            msg.parts.any { it is UIMessagePart.Image || it is UIMessagePart.Document || it is UIMessagePart.Audio || it is UIMessagePart.Video }
        }
        val exposedTargets = if (usesSharedWorkspace) {
            buildSet { if (hasUploadAttachments) add("/upload") }
        } else {
            workspaceRepository.executionMounts(workspaceId, filesScope).exposedTargets.withBuiltinSkillsMount()
        }
        val exposeUpload = "/upload" in exposedTargets
        val rootfsEnv = if (usesSharedWorkspace) null else workspace?.let { workspaceRepository.rootfsEnvironment(it) }

        val localWorkspaceDir = workspaceRepository.localWorkspaceDir(workspaceId)
        val localFilesDir = if (usesSharedWorkspace) null else workspaceRepository.localFilesDir(workspaceId)
        val guardConfig = localWorkspaceDir?.let { agyGuardConfigStore.load(it) } ?: AgyGuardConfig()
        val baseBuiltinTools = agyProfileStore?.resolveAllowedBuiltinTools(workspace, assistant, guardConfig, usesSharedWorkspace).orEmpty()
        val projectedSubagents = if (usesSharedWorkspace) {
            emptyList()
        } else {
            AgyProfileStore.projectWorkspaceSubagentPresets(workspace, baseBuiltinTools)
        }
        val hasReadFileTool = if (agent.id == CliAgent.AGY && agyProfileStore != null) {
            val effectiveMode = agyProfileStore.resolveEffectiveMode(cli, guardConfig, usesSharedWorkspace)
            effectiveMode == AgyProfileMode.RAW_AGY || "read_file" in baseBuiltinTools
        } else {
            !usesSharedWorkspace
        }

        val transcript = if (history.isNotEmpty()) {
            // 骰子的顶部 / 尾部块随消息冻结，重建会话时也和普通聊天一样带上
            CliPrompts.transcript(history.map(DiceRecord::withUserBlocks), filesScope = filesScope, exposeUpload = exposeUpload)
        } else {
            emptyList()
        }
        val userNotes = if (history.isNotEmpty()) {
            withContext(Dispatchers.IO) { manager.history.readUserNotes(conversationId) }
        } else null
        val inlineHistory = if (settings.cliHistoryPrompt.enabled && !hasReadFileTool && transcript.isNotEmpty()) {
            CliHistory.buildInlineHistory(transcript, userNotes = userNotes)
        } else null
        val skillDelivery = CliPrompts.skillDelivery(
            assistant = assistant,
            allSkills = skillManager?.listSkills().orEmpty(),
            usesSharedWorkspace = usesSharedWorkspace,
            canReadFiles = hasReadFileTool,
            exposedTargets = exposedTargets,
            filesScope = filesScope,
        )
        // Copies of the enabled skills at /.rkskills; emptied when this turn delivers skills another way.
        // A failed copy leaves the turn running: only the skill files are missing.
        skillManager?.let { skills ->
            val folder = skillDelivery?.takeIf { it.via == CliPrompts.SkillDelivery.Via.FOLDER }?.entries.orEmpty()
            withContext(Dispatchers.IO) {
                runCatching {
                    CliSkills.sync(
                        manager.history.skillsMountSource(conversationId),
                        folder.map { entry -> entry to skills.listSkillFiles(entry.skill).orEmpty() },
                    )
                }.onFailure { Log.w(TAG, "CLI skill folder sync failed", it) }
            }
        }

        val nativeTools = buildList {
            addAll(
                AcpLocalBridge.nativeToolsToBridge(
                    chatToolFactory.buildCliNativeTools(
                        settings, assistant,
                        bridgeSkills = skillDelivery?.via == CliPrompts.SkillDelivery.Via.TOOL,
                    ),
                ),
            )
            if (inlineHistory?.truncated == true) {
                add(AcpLocalBridge.buildHistoryReadTool(transcript))
            }
        }
        val exposedTools = AcpLocalBridge.buildExposedTools(
            nativeTools = nativeTools,
            externalTools = AcpLocalBridge.externalToolsForAssistant(mcpManager, assistant),
        )
        val cheatSheet = AcpLocalBridge.buildToolCheatSheet(exposedTools).takeIf { it.isNotBlank() }
        val memoryFiles = if (assistant.enableMemory) memoryRepository.getFiles(assistant.memoryId) else emptyList()
        val cliModel = cliVirtualModel(cli)
        val character = activeCharacterOf(conversation, settings)
        val preparedTurn = turnPreparation.prepare(
            TurnRequest(
                assistant = assistant,
                settings = settings,
                model = cliModel,
                conversationId = conversation.id,
                metadata = conversation.tavernMetadata,
                conversationLibraryEntryIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                customSystemPrompt = conversation.customSystemPrompt,
                messages = messages,
                generationType = GenerationType.NORMAL,
                dryRun = false,
                userName = RikkihubMacros.userName(settings),
                charName = RikkihubMacros.charName(assistant, character),
                character = character,
                ownMacros = RikkihubMacros.resolvers(context, settings, cliModel, assistant),
            ),
        )
        val appendix = CliPrompts.rikkihubAppendix(
            assistant = assistant,
            settings = settings,
            exposedTargets = exposedTargets,
            filesScope = filesScope,
            rootfsEnvironment = rootfsEnv,
            usesSharedWorkspace = usesSharedWorkspace,
            memoryFiles = memoryFiles,
            bookPromptLanguage = if (usesSharedWorkspace) null else workspace?.promptLanguage(),
            bridgedToolCheatSheet = cheatSheet,
            skillDelivery = skillDelivery,
        )
        val prompt = CliTavernAdapter.buildStablePrompt(preparedTurn, appendix)
        val promptHash = CliPrompts.hash(prompt)

        val preparedAgy = if (agent.id == CliAgent.AGY && agyProfileStore != null) {
            withContext(Dispatchers.IO) {
                agyProfileStore.prepareProfile(
                    conversationId = conversationId,
                    cliSession = cli,
                    workspace = workspace,
                    hostFilesDir = localFilesDir,
                    filesScope = filesScope,
                    assistant = assistant,
                    guardConfig = guardConfig,
                    stableSystemPrompt = prompt,
                    bridgedMcpTools = exposedTools.keys.toList(),
                    projectedSubagents = projectedSubagents,
                    usesSharedWorkspace = usesSharedWorkspace,
                    writeToDisk = true,
                )
            }
        } else null
        val isManagedAgy = preparedAgy != null && preparedAgy.effectiveMode != AgyProfileMode.RAW_AGY
        val effectiveProfileHash = preparedAgy?.agentProfileHash ?: promptHash

        val launch = CliLaunch(
            conversationId = conversationId,
            agent = agent,
            workspaceId = workspaceId,
            filesScope = filesScope,
            cwd = cwd,
            promptFileText = prompt.takeIf { agent.usesPromptFile },
            agyProfileMountSource = preparedAgy?.profileMountSource,
            agyAgentName = preparedAgy?.resolvedAgentName,
            useLocalBridge = isManagedAgy || exposedTools.isNotEmpty(),
            usesSharedWorkspace = usesSharedWorkspace,
            exposedTargetsOverride = exposedTargets,
        )

        val lock = Any()
        var reply = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        val executedTools = MutableStateFlow(0)
        fun publish(transform: (UIMessage) -> UIMessage) = synchronized(lock) {
            reply = transform(reply)
            session.replyMessageId.value = reply.id
            updateConversation(conversationId, session.state.value.updateCurrentMessages(messages + reply), checkFileRefs = false)
            // 真实输出覆盖 [completed]/[failed] 占位符时单调递增，触发中途落盘
            executedTools.value = reply.parts.sumOf { part ->
                if (part is UIMessagePart.Tool && part.isExecuted) {
                    if (AcpParts.hasPlaceholderOutput(part)) 1 else 2
                } else {
                    0
                }
            }
            appEventBus.tryEmit(AppEvent.ChatGenerationUpdate(conversationId, reply, agent.name))
        }

        var cause: Throwable? = null
        var started = false
        var prompted = false
        var cliShouldRunDeepSeekTitle = false
        val activeBookHistory = bookHistory ?: runCatching {
            org.koin.java.KoinJavaComponent.getKoin().get<BookHistory>()
        }.getOrNull()
        try {
            val turnHistorySource = HistorySource.Ai(conversationId.toString(), reply.id.toString())
            // 作品版本史：这一回合 CLI 改的文件算在这条回复上
            withContext(BookHistory.sourceElement(turnHistorySource)) { manager.withAgent(launch) { live ->
                val acp = live.session
                val profileDiverged = when {
                    cli.agentProfileHash != null -> cli.agentProfileHash != effectiveProfileHash
                    isManagedAgy && cli.acpSessionId != null -> true
                    else -> false
                }
                val effectiveRuntimeGeneration = workspaceRepository.cliHostGeneration(workspaceId)
                val hostDiverged = (cli.hostKey != null && cli.hostKey != workspaceId) ||
                    (cli.runtimeGeneration != null && effectiveRuntimeGeneration != null && cli.runtimeGeneration != effectiveRuntimeGeneration)
                val diverged = cli.needsHistorySeed || cli.systemPromptHash != promptHash ||
                    profileDiverged || hostDiverged || cli.historyFingerprint != CliPrompts.fingerprint(history)
                val saved = cli.acpSessionId.takeUnless { diverged }
                if (diverged) cli.acpSessionId?.let { acp.closeSession(it) }

                val activeAcpSessionRef = java.util.concurrent.atomic.AtomicReference<String?>(saved)
                val appendText = if (isManagedAgy) preparedAgy.systemPromptAppend else prompt
                val meta = if (acp.agent.agySystemPromptAppend && appendText.isNotBlank()) {
                    buildJsonObject { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", appendText) } } }
                } else null

                val isSharedRuntime = workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID ||
                    workspace?.isSharedRuntime == true
                val guardContext = if (isManagedAgy) {
                    val bookLang = workspace?.promptLanguage() ?: me.rerere.rikkihub.data.ai.tools.BookPromptLanguage.ZH
                    AgyGuardEvalContext(
                        workspaceId = workspaceId,
                        hostFilesDir = localFilesDir,
                        filesScope = filesScope,
                        cwd = cwd,
                        usesSharedWorkspace = usesSharedWorkspace,
                        isSharedRuntime = isSharedRuntime,
                        currentAcpSessionIdProvider = { activeAcpSessionRef.get() },
                        isBookWorkspace = !usesSharedWorkspace && workspace?.bookMode == true,
                        bookPromptLanguage = bookLang,
                        turnKey = "$conversationId:${reply.id}",
                        config = guardConfig,
                        allowedBuiltinTools = preparedAgy.allowedBuiltinTools,
                        allowedMcpToolNames = exposedTools.keys,
                        allowedSubagents = preparedAgy.allowedSubagents,
                        exposedTargets = exposedTargets,
                        sessionStartMessage = preparedAgy.sessionStartMessage,
                        lockedBookPaths = if (usesSharedWorkspace) emptySet() else activeBookHistory?.activeLockedPaths(workspaceId).orEmpty(),
                        bookHasActiveLock = { rel -> activeBookHistory?.hasActiveLock(workspaceId, rel) == true },
                        bookLockPreviewer = { rel, proposed -> activeBookHistory?.previewWriteLock(workspaceId, rel, proposed) },
                        onDenied = { entry -> localWorkspaceDir?.let { agyGuardConfigStore.appendLog(it, entry) } },
                    )
                } else null

                live.bridge?.updateTurnContext(
                    ActiveTurnContext(
                        exposedTools = exposedTools,
                        guardContext = guardContext,
                        historySource = turnHistorySource,
                    ),
                )
                try {
                    val openedViaRpc: Boolean
                    val opened = if (saved != null && acp.sessionId == saved) {
                        openedViaRpc = false
                        AcpOpenResult.Resumed(saved)
                    } else {
                        openedViaRpc = true
                        val mcpServers = if (
                            acp.agent.mcpHttp &&
                            exposedTools.isNotEmpty() &&
                            live.bridge != null
                        ) {
                            JsonArray(listOf(live.bridge.toAcpMcpServerJson()))
                        } else {
                            JsonArray(emptyList())
                        }
                        // Empirically verified on agy 1.5.24 (P1-2 gate): on a freshly started process with
                        // HTTP MCP servers, `session/resume` drops `call_mcp_tool` from tool validation even
                        // after re-syncing `tools/list`. Open a fresh session and restore prior chat via history.
                        val reopenId = saved.takeUnless {
                            isManagedAgy && mcpServers.isNotEmpty() && acp.sessionId != saved
                        }
                        acp.open(reopenId, cwd, meta, mcpServers)
                    }
                    activeAcpSessionRef.set(opened.sessionId)
                    val fresh = opened is AcpOpenResult.Created
                    if (openedViaRpc) {
                        manager.recordRuntimeCatalog(agent.id, workspaceId, acp.runtime.value)
                    }
                    // Dual-track adaptive history: always keep CliHistory folder synced for FileManager/notes.md;
                    // Track 2 (no read_file) or short 1-message Track 1 inlines `<earlier_conversation>` directly.
                    val historyGuide = if (fresh && transcript.isNotEmpty()) {
                        val written = withContext(Dispatchers.IO) { manager.history.write(conversationId, transcript) }
                        if (written) fileManager?.changed(me.rerere.rikkihub.data.files.FileManagerRoot.Library)
                        val isShortSingle = transcript.size == 1 &&
                            (transcript.first().body.toByteArray(Charsets.UTF_8).size +
                                (userNotes?.toByteArray(Charsets.UTF_8)?.size ?: 0)) <= CliHistory.SINGLE_MESSAGE_INLINE_MAX_BYTES
                        when {
                            !settings.cliHistoryPrompt.enabled -> null
                            inlineHistory != null -> inlineHistory.blockText.takeIf { it.isNotBlank() }
                            isShortSingle -> CliHistory.buildInlineHistory(transcript, userNotes = userNotes).blockText.takeIf { it.isNotBlank() }
                            written -> settings.cliHistoryPrompt.effectiveGuide
                            else -> null
                        }
                    } else null
                    updateCliSession(conversationId) {
                        it.copy(
                            acpSessionId = opened.sessionId,
                            systemPromptHash = promptHash,
                            agentProfileHash = effectiveProfileHash,
                            usesSharedWorkspace = usesSharedWorkspace,
                            hostKey = workspaceId,
                            runtimeGeneration = effectiveRuntimeGeneration,
                            needsHistorySeed = false,
                        )
                    }
                    if (openedViaRpc) applyCliChoices(acp, cli)
                    if (opened is AcpOpenResult.Created && opened.previousLost && !diverged) {
                        addError(
                            IllegalStateException(context.getString(R.string.cli_session_rebuilt)),
                            conversationId,
                            title = agent.name,
                            affectsReply = false,
                        )
                    }

                    val allowedImageDirs = listOf(filesManager.uploadDir())
                    val bookLocks = if (usesSharedWorkspace) null else runCatching {
                        val language = workspaceRepository.getById(workspaceId)?.promptLanguage() ?: return@runCatching null
                        activeBookHistory
                            ?.cliLockNews(workspaceId, conversationId.toString(), fresh)
                            ?.let { (locks, notices) -> BookLockPrompts.cliBlock(language, locks, notices) { "${me.rerere.workspace.WorkspaceManager.ROOTFS_WORKSPACE_DIR}/$it" } }
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                    val firstFileSnapshotBlock = if (
                        !usesSharedWorkspace &&
                        history.none { it.role == MessageRole.USER } &&
                        workspace?.firstMessageFileSnapshot == true
                    ) {
                        runCatching {
                            workspaceRepository.fileSnapshotForFirstMessage(
                                workspaceId,
                                conversation.workspaceCwd,
                                conversation.workspaceCwdScoped,
                            )
                        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                    } else null
                    val timeReminderBlock = if (assistant.enableTimeReminder) {
                        CliPrompts.buildTimeReminderBlock(
                            history = history,
                            currentUserMessage = userMessage,
                            intervalMinutes = assistant.timeReminderIntervalMinutes,
                        )
                    } else null
                    val dynamicTavern = CliTavernAdapter.buildDynamicLayer(
                        turn = preparedTurn,
                        alreadyInjectedHashes = live.worldInfoInjectedSnapshot(opened.sessionId),
                        userMessageCount = messages.count { it.role == MessageRole.USER && !it.isSynthetic },
                    )
                    val blocks = buildList {
                        if (fresh) {
                            if (!isManagedAgy && meta == null && !agent.usesPromptFile && prompt.isNotBlank()) {
                                add(cliContextBlock("<assistant_instructions>\n$prompt\n</assistant_instructions>"))
                            }
                            historyGuide?.let { add(cliContextBlock(it)) }
                        }
                        bookLocks?.let { add(cliContextBlock(it)) }
                        firstFileSnapshotBlock?.let { add(cliContextBlock(it)) }
                        timeReminderBlock?.let { add(cliContextBlock(it)) }
                        dynamicTavern.blockText?.let { add(cliContextBlock(it)) }
                        // 系统位置的骰子每轮不同，进稳定系统提示词会让会话每轮重建，所以作本轮前置块
                        DiceRecord.systemBlocks(messages).forEach { add(cliContextBlock(it)) }
                        addAll(
                            cliPromptBlocks(
                                message = DiceRecord.withUserBlocks(userMessage),
                                images = acp.agent.imagePrompts,
                                filesScope = filesScope,
                                exposeUpload = exposeUpload,
                                allowedImageDirs = allowedImageDirs,
                            )
                        )
                    }
                    val systemTextForCap = if (isManagedAgy) {
                        buildString {
                            if (!preparedAgy.usesWorkspaceAgentOwnBody) append(prompt)
                            if (appendText.isNotBlank()) {
                                if (isNotEmpty()) append('\n')
                                append(appendText)
                            }
                        }
                    } else {
                        prompt.takeIf { meta != null }.orEmpty()
                    }
                    when (val over = cliPromptOverCap(agent, systemTextForCap, blocks)) {
                        is CliPromptOverCap.Turn -> throw IllegalStateException(
                            context.getString(R.string.cli_error_turn_too_long, agent.name, over.bytes / 3, over.cap / 3),
                        )
                        is CliPromptOverCap.Message -> throw IllegalStateException(
                            context.getString(R.string.cli_error_message_too_long, agent.name, over.bytes / 3, over.cap / 3),
                        )
                        null -> Unit
                    }
                    // Commit WorldInfo timed effects and macro variables only once the real turn clears pre-send checks.
                    val newTavernMeta = preparedTurn.newConversationState().toMetadata()
                    if (newTavernMeta != session.state.value.tavernMetadata) {
                        updateConversationState(conversationId) { it.copy(tavernMetadata = newTavernMeta) }
                    }
                    if (preparedTurn.globalVariablesChanged) {
                        val updatedGlobals = preparedTurn.newGlobalVariables()
                        settingsStore.update { it.copy(tavern = it.tavern.copy(globalVariables = updatedGlobals)) }
                    }
                    started = true
                    publish { it }
                    prompted = true
                    var permissionWaitMs = 0L
                    val startTime = System.currentTimeMillis()
                    val result = coroutineScope {
                        // 和普通回合一样，每多一个已结束的工具卡片就落库一次（publish 在 ACP 读线程上，不能挂起）
                        // 主线程忙时工具可能先于这里的订阅完成，所以按 0 过滤，不能跳过第一个值
                        val midTurnSaves = launch { executedTools.filter { it > 0 }.collect { saveMidTurn(session) } }
                        try {
                            acp.prompt(
                                blocks = blocks,
                                onUpdate = { update -> publish { AcpParts.fold(it, update) } },
                                onPermission = { request ->
                                    val waitStart = System.currentTimeMillis()
                                    try {
                                        askCliPermission(conversationId, request, ::publish)
                                    } finally {
                                        permissionWaitMs += (System.currentTimeMillis() - waitStart).coerceAtLeast(0L)
                                    }
                                },
                            )
                        } finally {
                            midTurnSaves.cancel()
                        }
                    }
                    live.recordInjectedWorldInfo(opened.sessionId, dynamicTavern.newlyInjectedWorldInfoHashes)
                    val generationTimeMs = (System.currentTimeMillis() - startTime - permissionWaitMs).coerceAtLeast(0L)
                    val runtime = acp.runtime.value
                    val modelSnapshot = ModelSnapshot(
                        modelId = runtime.currentModelId ?: cli.modelId ?: agent.id,
                        displayName = runtime.currentModelName ?: runtime.currentModeName ?: agent.name,
                    )
                    val contextLength = runtime.contextTokens?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
                    val contextUsed = runtime.usedTokens?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
                    val tokenUsage = result.usage?.let { usage ->
                        TokenUsage(
                            promptTokens = usage.cliInt("inputTokens"),
                            completionTokens = usage.cliInt("outputTokens"),
                            cachedTokens = usage.cliInt("cachedReadTokens"),
                            totalTokens = usage.cliInt("totalTokens"),
                        )
                    }
                    val stopReason = classifyCliStopReason(result.stopReason)
                    if (tokenUsage != null || contextUsed != null) {
                        // The agent reports the whole turn at once; its context occupancy comes from usage_update.
                        publish {
                            it.copy(
                                modelSnapshot = modelSnapshot,
                                contextLength = contextLength,
                                generationTimeMs = generationTimeMs,
                                usage = tokenUsage ?: TokenUsage(),
                                lastUsage = contextUsed?.let { used -> TokenUsage(promptTokens = used, totalTokens = used) },
                                stepCount = 1,
                                usageComplete = tokenUsage != null,
                                stopReason = stopReason,
                            )
                        }
                    } else {
                        publish {
                            it.copy(
                                modelSnapshot = modelSnapshot,
                                contextLength = contextLength,
                                generationTimeMs = generationTimeMs,
                                stopReason = stopReason,
                            )
                        }
                    }
                    // An internal failure ends the turn normally: agy reports it as one line of reply text, others may send nothing.
                    val failedInside = agent.internalErrorMarker?.let { marker ->
                        synchronized(lock) { reply.parts.any { it is UIMessagePart.Text && marker in it.text } }
                    } == true
                    val silentReply = synchronized(lock) { isSilentCliReply(reply) }
                    if (failedInside) {
                        addError(
                            IllegalStateException(context.getString(R.string.cli_error_internal, agent.name, agent.logDir.orEmpty())),
                            conversationId,
                            title = agent.name,
                        )
                    } else if (result.stopReason == "end_turn" && silentReply) {
                        val message = agent.logDir?.let { context.getString(R.string.cli_error_empty_turn_log, agent.name, it) }
                            ?: context.getString(R.string.cli_error_empty_turn, agent.name)
                        addError(IllegalStateException(message), conversationId, title = agent.name)
                    }
                    if (tokenUsage != null) {
                        usageRecorder?.recordCliUsage(
                            agentId = agent.id,
                            agentName = agent.name,
                            modelName = runtime.currentModelId ?: cli.modelId,
                            conversationId = conversationId,
                            usage = tokenUsage,
                        )
                    }
                    val latestTitleSettings = settingsStore.settingsFlow.value
                    val preferDeepSeekTitle = latestTitleSettings.enableAutoTitle &&
                        latestTitleSettings.enableDeepSeekTitle &&
                        result.stopReason == "end_turn" &&
                        !failedInside &&
                        !silentReply
                    if (!preferDeepSeekTitle) {
                        acp.runtime.value.title?.takeIf { session.state.value.title.isBlank() }?.let { title ->
                            updateConversationState(conversationId) { it.copy(title = title) }
                        }
                    }
                    cliShouldRunDeepSeekTitle = preferDeepSeekTitle
                } finally {
                    live.bridge?.clearActiveTurn()
                }
            } }
        } catch (error: Throwable) {
            cause = error
            throw cliError(error, agent, workspaceId)
        } finally {
            if (started) withContext(NonCancellable) {
                val finishedBase = synchronized(lock) {
                    AcpParts.finishTools(reply, context.getString(R.string.cli_tool_cancelled))
                        .copy(finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()))
                }
                val regexed = runCatching {
                    tavernRegexOutputTransformer.visualTransform(
                        TransformerContext(
                            context = context,
                            model = cliModel,
                            assistant = assistant,
                            settings = settings,
                            turn = preparedTurn,
                            visualPass = VisualPass.FINAL,
                        ),
                        listOf(finishedBase),
                    ).single()
                }.getOrElse { finishedBase }
                val titled = regexed.extractMessageTitle()?.let { extracted -> regexed.copy(title = extracted) } ?: regexed
                val activationRecord = ActivationRecord.encode(preparedTurn.activations)
                val finalReply = if (activationRecord != null) {
                    val knownIds = messages.mapTo(HashSet()) { it.id }
                    ActivationRecord.attach(messages + titled, knownIds, activationRecord).last()
                } else {
                    titled
                }
                val postMeta = preparedTurn.newConversationState().toMetadata()
                if (postMeta != session.state.value.tavernMetadata) {
                    updateConversationState(conversationId) { it.copy(tavernMetadata = postMeta) }
                }
                if (preparedTurn.globalVariablesChanged) {
                    val updatedGlobals = preparedTurn.newGlobalVariables()
                    settingsStore.update { it.copy(tavern = it.tavern.copy(globalVariables = updatedGlobals)) }
                }
                publish { finalReply }
                session.finishGenerationAfterStream(
                    cause = cause,
                    save = ::persistConversationSnapshot,
                    onSaveFailure = { saveError -> addError(saveError, conversationId) },
                )
                // Only a prompt the agent received makes its session match this chat.
                if (prompted) runCatching {
                    updateCliSession(conversationId) {
                        it.copy(
                            historyFingerprint = CliPrompts.fingerprint(session.state.value.currentMessages),
                            lastActiveAtMillis = System.currentTimeMillis(),
                        )
                    }
                }
                appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, agent.name, reply.toText().take(50).trim()))
                if (cause == null && cliShouldRunDeepSeekTitle) {
                    val finalConversation = session.state.value
                    if (finalConversation.title.isBlank()) {
                        launchAutoTitleGeneration(conversationId, finalConversation)
                    }
                }
            }
        }
    }

    /** ASK: a Pending card the user answers through [handleToolApproval]; AUTO: allowed at once. */
    private suspend fun askCliPermission(
        conversationId: Uuid,
        request: AcpPermissionRequest,
        publish: ((UIMessage) -> UIMessage) -> Unit,
    ): AcpPermissionOutcome {
        val manager = checkNotNull(acpSessionManager)
        val allow = request.options.firstOrNull { it.kind == "allow_once" }
            ?: request.options.firstOrNull { it.kind.startsWith("allow") }
        val reject = request.options.firstOrNull { it.kind == "reject_once" }
            ?: request.options.firstOrNull { it.kind.startsWith("reject") }
        val mode = sessions[conversationId]?.state?.value?.cliSession?.permissionMode
        if (mode == CliPermissionMode.AUTO && allow != null) return AcpPermissionOutcome.Selected(allow.optionId)
        if (allow != null && (CliHistory.isHistoryRead(request.toolCall) || CliSkills.isSkillsRead(request.toolCall))) {
            return AcpPermissionOutcome.Selected(allow.optionId)
        }
        if (allow != null && isAutoAllowedBridgeToolCall(manager.liveBridge(conversationId), request.toolCall)) {
            return AcpPermissionOutcome.Selected(allow.optionId)
        }

        fun setCard(state: ToolApprovalState, output: String? = null) = publish { message ->
            message.copy(parts = message.parts.map { part ->
                if (part is UIMessagePart.Tool && part.toolCallId == request.toolCallId) {
                    part.copy(
                        approvalState = state,
                        output = output?.let { listOf(UIMessagePart.Text(it)) } ?: part.output,
                    )
                } else part
            })
        }
        val waiter = manager.awaitApproval(conversationId, request.toolCallId)
        try {
            setCard(ToolApprovalState.Pending)
            sessions[conversationId]?.let { saveConversation(conversationId, it.state.value) }
            val decision = withTimeoutOrNull(CLI_APPROVAL_TIMEOUT_MS) { waiter.await() }
                ?: CliApprovalDecision.Deny(context.getString(R.string.cli_approval_timeout))
            return when (decision) {
                is CliApprovalDecision.Approve -> {
                    setCard(ToolApprovalState.Approved)
                    val always = request.options.firstOrNull { it.kind == "allow_always" }
                    AcpPermissionOutcome.Selected(((if (decision.always) always else null) ?: allow)?.optionId ?: return AcpPermissionOutcome.Cancelled)
                }
                is CliApprovalDecision.Deny -> {
                    setCard(ToolApprovalState.Denied(decision.reason), decision.reason.ifBlank { context.getString(R.string.cli_tool_denied) })
                    reject?.let { AcpPermissionOutcome.Selected(it.optionId) } ?: AcpPermissionOutcome.Cancelled
                }
            }
        } finally {
            manager.dropApproval(conversationId, request.toolCallId)
        }
    }

    private fun JsonObject.cliInt(key: String): Int = (this[key] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0

    /**
     * Authoritative approval check for `call_mcp_tool` calls targeting `rikkihub-mcp`:
     * never trusts name prefixes alone; queries [AcpLocalBridge.needsApproval] (fail-closed true on unknown).
     */
    private fun isAutoAllowedBridgeToolCall(bridge: AcpLocalBridge?, toolCall: JsonObject): Boolean {
        if (bridge == null) return false
        val rawInput = (toolCall["rawInput"] as? JsonObject) ?: return false
        val server = (rawInput["ServerName"] ?: rawInput["serverName"] ?: rawInput["server_name"])
            ?.let { (it as? JsonPrimitive)?.content } ?: return false
        if (server != AcpLocalBridge.SERVER_NAME) return false
        val tool = (rawInput["ToolName"] ?: rawInput["toolName"] ?: rawInput["tool_name"])
            ?.let { (it as? JsonPrimitive)?.content } ?: return false
        return !bridge.needsApproval(tool)
    }

    /** User-facing error for a failed CLI turn; cancellation passes through. */
    private fun cliError(error: Throwable, agent: CliAgent, workspaceId: String): Throwable = when {
        error is CancellationException -> error
        error is CliBusyException -> IllegalStateException(context.getString(R.string.cli_error_busy), error)
        error is CliNotInstalledException -> CliTurnException(
            context.getString(R.string.cli_error_not_installed, agent.name),
            ChatErrorSolution.CliInstall, workspaceId, agent.installCommand, error,
        )
        error is CliHookDependencyMissingException -> CliTurnException(
            context.getString(R.string.cli_error_curl_missing),
            ChatErrorSolution.CliInstall, workspaceId, error.installCommand, error,
        )
        error is AcpException && error.code == AcpException.AUTH_REQUIRED -> CliTurnException(
            context.getString(R.string.cli_error_login_required, agent.name) + "\n" + error.message.orEmpty(),
            ChatErrorSolution.CliLogin, workspaceId, agent.loginCommand, error,
        )
        error is IllegalArgumentException && error.message == "Rootfs is not installed" -> CliTurnException(
            context.getString(R.string.cli_error_rootfs_missing),
            ChatErrorSolution.WorkspaceDetail, workspaceId, "", error,
        )
        error is IllegalArgumentException && error.message == "Working directory does not exist" -> CliTurnException(
            context.getString(R.string.cli_error_cwd_missing),
            ChatErrorSolution.WorkspaceDetail, workspaceId, "", error,
        )
        else -> error
    }

    /** Persists a change of the conversation's CLI state (its own column; full saves keep it). */
    private suspend fun updateCliSession(conversationId: Uuid, update: (ConversationCliSession) -> ConversationCliSession) =
        updateSessionMetadata(
            conversationId,
            update = { conversation -> conversation.copy(cliSession = conversation.cliSession?.let(update)) },
            persist = { conversationRepo.updateCliSession(conversationId, it.cliSession) },
        )

    /** Idle-only stale CLI cleanup: never touches a live CLI turn, active job, or compression. */
    private fun scheduleStaleCliCleanup(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (!session.state.value.hasStaleCliState()) return
        synchronized(session) {
            if (session.getJob() != null || session.isCompressing || acpSessionManager?.isRunning(conversationId) == true) {
                return
            }
            val job = launchGenerationJob(conversationId, keepAliveInBackground = false) {
                try {
                    finishStaleCliTools(conversationId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    Log.w(TAG, "stale CLI cleanup failed for $conversationId", failure)
                }
            }
            session.setJob(job, cancelPrevious = false)
        }
    }

    /** Unfinished CLI cards and open reasoning nobody waits for any more (process gone, app restarted). */
    private suspend fun finishStaleCliTools(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (acpSessionManager?.isRunning(conversationId) == true) return
        val interrupted = context.getString(R.string.cli_tool_interrupted)
        var changed = false
        session.updateState { current ->
            val updated = current.finishStaleCliState(interrupted)
            if (updated !== current) changed = true
            updated
        }
        if (changed) {
            persistSessionState(conversationId)
            revalidateCacheWarm(conversationId)
            dispatchNextQueuedMessage(conversationId)
        }
    }

    // ---- 检查无效消息 ----

    private suspend fun checkInvalidMessages(conversationId: Uuid) {
        // 先 reconcile——被禁/失效的工作区调用拿到非空 unavailable 输出后，
        // 消息不再落在「未执行且不可恢复」分支。
        reconcileWorkspacePendingTools(conversationId)
        val conversation = getConversationFlow(conversationId).value

        // 历史保留：不为 policy/失效消息删除整消息（也不为了它删其他任何
        // 消息）。唯一处理是 part 粒度写实：「未执行且不可恢复」的 Tool part
        // （Auto 被中断/旧历史残留）原位打非空 unavailable 输出——从未执行、不
        // 冒充成功、不冒充用户取消；metadata/approvalState 保留。
        // 例外（保持原语义）：
        //   - 审批 Pending 的 part 合法保留（含非当前分支）：就绪审批交互、队列
        //     阻塞语义照旧，不因清理重放或删除；
        //   - Approved/Denied/Answered 可恢复 → 不动；
        //   - 当前分支最后一条助手消息里还有调用在等审批或待恢复时，同一批的
        //     Auto 调用是在等这批审批，恢复时一起执行，不动；
        //   - 节点结构/selectIndex/非当前分支消息一律保留。
        val awaitingBatchId = awaitingToolBatchMessageId(conversation.currentMessages)
        val patchedNodes = conversation.messageNodes.map { node ->
            var nodeChanged = false
            val messages = node.messages.map { message ->
                var msgChanged = false
                val isAwaitingBatch = message.id == awaitingBatchId
                val parts = message.parts.map { part ->
                    if (part !is UIMessagePart.Tool || part.isExecuted) {
                        return@map part
                    }
                    // 已开始执行（startedAt != null）却未产生结果：无论审批态（含 Approved）或同批有无 Pending，
                    // 一律结算为 interrupted/outcome_unknown，绝不重启重跑！
                    if (part.startedAt != null) {
                        msgChanged = true
                        return@map CodemodeToolRunner.finishInterruptedCodemodeTool(part, context.filesDir)
                            ?: finishInterruptedSubagentTool(part, File(context.filesDir, FileFolders.SUBAGENT_RUNS))
                            ?: part.copy(output = closedPendingToolOutput(part, UNRESUMABLE_TOOL_CALL_REASON))
                    }
                    if (isAwaitingBatch) {
                        return@map part
                    }
                    if (part.approvalState !is ToolApprovalState.Pending &&
                        !part.canResumeUnexecuted()
                    ) {
                        msgChanged = true
                        part.copy(
                            output = closedPendingToolOutput(part, UNRESUMABLE_TOOL_CALL_REASON)
                        )
                    } else {
                        part
                    }
                }
                if (msgChanged) {
                    nodeChanged = true
                    message.copy(parts = parts)
                } else {
                    message
                }
            }
            if (nodeChanged) node.copy(messages = messages) else node
        }

        updateConversation(
            conversationId,
            conversation.copy(messageNodes = patchedNodes),
            checkFileRefs = false,
        )
    }

    private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool = tool.cancelledByUser(kotlin.time.Clock.System.now())

    private suspend fun finishInterruptedPendingTools(conversationId: Uuid) {
        val currentConversation = getConversationFlow(conversationId).value
        val lastNode = currentConversation.messageNodes.lastOrNull() ?: return
        val lastMessage = lastNode.currentMessage
        val updatedMessage = withContext(Dispatchers.IO) {
            lastMessage.finishPendingTools { tool ->
                CodemodeToolRunner.finishInterruptedCodemodeTool(tool, context.filesDir)
                    ?: finishInterruptedSubagentTool(tool, File(context.filesDir, FileFolders.SUBAGENT_RUNS))
                    ?: cancelToolByUser(tool)
            }
        }
        if (updatedMessage == lastMessage) {
            return
        }

        val updatedConversation = currentConversation.copy(
            messageNodes = currentConversation.messageNodes.dropLast(1) + lastNode.copy(
                messages = lastNode.messages.map { message ->
                    if (message.id == lastMessage.id) updatedMessage else message
                }
            )
        )
        saveConversation(conversationId, updatedConversation)
    }

    // ---- 工作区 pending 清理 ----

    /**
     * 把 pending 修复排进会话前任 join 排序链：lazy job + 上任 generation join
     * 后执行，不取消在途生成（不借 stopGeneration——那会 pause 队列），不覆盖
     * loop 本地 messages（本清理只写会话权威态，与流式生产侧无交集）。
     *
     * 排序不变量复用审批路径：setJob(cancelPrevious=false) + job 体第一步
     * previousJob.join()——清理必定落在前任完整结束（含 NonCancellable 协议
     * 回滚）之后、后继生成读状态之前。job 占槽期间 dispatch 自然排队。
     *
     * 队列语义：体内吞掉非取消异常（记日志），job 正常完成 →
     * onGenerationFinished(cause=null) 不 pause 队列；CE 照常传播（用户
     * stop 仍能连带取消本清理）。清理失败不留 pending 永卡队列——判不出就
     * fail-closed 写 unavailable。
     */
    private fun scheduleWorkspacePendingRepair(conversationId: Uuid, reason: String) {
        val session = sessions[conversationId] ?: return
        // 快路径：全树没有未完成工具 part 时不排队（避免空 job 占槽）。
        val hasUnfinishedTool = session.state.value.messageNodes.any { node ->
            node.messages.any { message ->
                message.parts.any { it is UIMessagePart.Tool && !it.isExecuted }
            }
        }
        if (!hasUnfinishedTool) return
        synchronized(session) {
            // Repair writes the history; it runs again on the next load after the compression.
            if (session.isCompressing) return
            val previousJob = session.getJob()
            val job = launchGenerationJob(conversationId, keepAliveInBackground = false) {
                try {
                    previousJob?.join()
                    reconcileWorkspacePendingTools(conversationId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    Log.w(
                        TAG,
                        "workspace pending repair failed for $conversationId ($reason)",
                        failure,
                    )
                }
            }
            session.setJob(job, cancelPrevious = false)
        }
    }

    /**
     * 会话级 pending 复核：一次性组装 judge（最新 settings + 会话助手精确归属
     * 工作区 + 最新实体），然后 state.update 内按
     * node/message/part 原位打补（全分支都扫）。判定是纯内存操作，CAS 重放安全。
     *
     * 归属/DB 读取失败退化为「无会话工作区」判定表——工作区形状的 pending
     * 一律 unavailable，绝不让 pending 永卡队列。
     * 有变更才 saveConversation（持久化 + 触发队列重检）。
     */
    private suspend fun reconcileWorkspacePendingTools(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        val judge = try {
            val settings = settingsStore.settingsFlow.value
            val sessionWorkspace = settings
                .getAssistantById(session.state.value.assistantId)
                ?.workspaceId?.toString()
                ?.let { workspaceRepository.getById(it) }
            buildWorkspacePendingToolJudge(
                sessionWorkspace = sessionWorkspace,
                toolOverrides = settings.toolOverrides,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Log.w(TAG, "reconcileWorkspacePendingTools: degrade judge ($conversationId)", failure)
            buildWorkspacePendingToolJudge(
                sessionWorkspace = null,
                toolOverrides = emptyMap(),
            )
        }
        var result: WorkspacePendingToolPatchResult? = null
        session.updateState { current ->
            current.patchWorkspacePendingToolCalls(judge).also { result = it }.conversation
        }
        val patched = result ?: return
        if (patched.patchedParts > 0) {
            Log.i(
                TAG,
                "reconcileWorkspacePendingTools: $conversationId " +
                    "patched=${patched.patchedParts} examined=${patched.examinedParts}",
            )
            // 持久化走不分整状态回写的路径：patch 已在 state.update CAS 里落定，
            // 这里只落库最新快照，绝不再次覆盖会话态（避免在 job 链上把并发
            // 状态（如刚刚 dispatch 生成的首 chunk）回旧）。
            persistSessionState(conversationId)
            // 修复可能解除 pending 阻塞/改变基线，重检队列与保活基线。
            revalidateCacheWarm(conversationId)
            dispatchNextQueuedMessage(conversationId)
        }
    }

    /**
     * 只把会话当前内存态落库，不动 session.state（区别于 [saveConversation] 的
     * "调用方构造对象→覆盖内存→落库"）。供已在 CAS 内完成内存改写的路径使用
     * （pending 清理），保证持久化与并发状态更新不构成读旧-写回竞态。
     */
    private suspend fun persistSessionState(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        session.withPersistence { persistConversationSnapshot(session.state.value) }
    }

    /** 回合中途落库；失败只记日志，回合继续，收尾时还会再存一次。 */
    private suspend fun saveMidTurn(session: ConversationSession) {
        try {
            session.withPersistence { persistConversationSnapshot(session.state.value) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "mid-turn save failed (${session.id})", e)
        }
    }

    /**
     * Under the session persistence lock; no state replacement or attachment GC.
     *
     * Every durable row write advances `revision`; the session adopts the new version
     * so its next CAS write expects the right baseline. If another publication advanced
     * the row first (single-column metadata write, folder clear, management command),
     * the session — the tree's only writer — adopts the durable version and retries
     * once. A soft-deleted conversation is never resurrected.
     */
    private suspend fun persistConversationSnapshot(conversation: Conversation) {
        val exists = conversationRepo.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) return
        val written = try {
            if (exists) conversationRepo.updateConversation(conversation)
            else conversationRepo.insertConversation(conversation)
        } catch (conflict: MutationConflictException) {
            val durable = conversationRepo.currentVersion(conversation.id) ?: throw conflict
            if (conversationRepo.isSoftDeleted(conversation.id)) throw conflict
            conversationRepo.updateConversation(
                conversation.copy(revision = durable.revision, generation = durable.generation)
            )
        }
        adoptDurableVersion(conversation.id, written)
    }

    private fun adoptDurableVersion(conversationId: Uuid, version: ConversationVersion) {
        sessions[conversationId]?.updateState { current ->
            current.copy(revision = version.revision, generation = version.generation)
        }
    }

    private suspend fun adoptDurableVersion(conversationId: Uuid) {
        conversationRepo.currentVersion(conversationId)?.let { adoptDurableVersion(conversationId, it) }
    }

    // ---- 生成标题 ----

    private fun launchAutoTitleGeneration(
        conversationId: Uuid,
        conversation: Conversation,
    ) {
        appScope.launch {
            generateTitle(conversationId, conversation, force = false)
        }
    }

    /**
     * 条件写回标题：在持久化锁内确认会话未被删除重建、标题未被用户手动改写后，再通过 DAO
     * `WHERE generation = :expectedGeneration AND title = :expectedTitle` 原子更新，防止并发覆盖手动改名。
     */
    private suspend fun commitGeneratedTitleIfUnchanged(
        conversationId: Uuid,
        expectedGeneration: Long,
        expectedTitle: String,
        newTitle: String,
        onlyWhenBlank: Boolean,
    ): Boolean {
        val cleaned = newTitle.trim()
        if (cleaned.isEmpty()) return false
        return withConversationSession(conversationId) { session ->
            initializeSession(session)
            session.withPersistence {
                withContext(NonCancellable) {
                    val current = session.state.value
                    if (current.generation != expectedGeneration) return@withContext false
                    if (onlyWhenBlank && current.title.isNotBlank()) return@withContext false
                    if (current.title != expectedTitle) return@withContext false
                    val applied = conversationRepo.updateTitleIfUnchanged(
                        conversationId = conversationId,
                        expectedGeneration = expectedGeneration,
                        expectedTitle = expectedTitle,
                        title = cleaned,
                    )
                    if (applied) {
                        session.updateState { it.copy(title = cleaned) }
                        revalidateCacheWarm(conversationId)
                        adoptDurableVersion(conversationId)
                    }
                    applied
                }
            }
        }
    }

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false
    ) {
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return

        val settings = settingsStore.settingsFlow.first()
        // 关掉自动生成后只跳过对话结束时的自动调用，手动重新生成照常执行
        if (!force && !settings.enableAutoTitle) return

        val session = getOrCreateSession(conversationId)
        val trackedJob = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            addConversationReference(conversationId)
            try {
                generateTitleInternal(
                    conversationId = conversationId,
                    conversation = conversation,
                    settings = settings,
                    force = force,
                )
            } finally {
                removeConversationReference(conversationId)
            }
        }
        if (!session.registerTitleJob(trackedJob, replaceExisting = force)) return
        trackedJob.start()
        try {
            trackedJob.join()
        } catch (cancel: CancellationException) {
            trackedJob.cancel(cancel)
            throw cancel
        }
    }

    private suspend fun generateTitleInternal(
        conversationId: Uuid,
        conversation: Conversation,
        settings: Settings,
        force: Boolean,
    ) {
        val expectedTitle = conversation.title
        val expectedGeneration = conversation.generation
        if (settings.enableDeepSeekTitle) {
            generateTitleWithDeepSeek(
                conversationId = conversationId,
                conversation = conversation,
                settings = settings,
                expectedGeneration = expectedGeneration,
                expectedTitle = expectedTitle,
                force = force,
            )
            return
        }

        try {
            val (model, provider) = requireTitleGenerationTarget(
                model = settings.findModelById(settings.fastModelId),
                providerForModel = { it.findProvider(settings.providers) },
                missingModelMessage = context.getString(R.string.error_fast_model_not_found),
                missingProviderMessage = context.getString(R.string.error_fast_model_provider_not_found),
            )

            val providerHandler = usageRecorder.wrapOrSelf(
                providerManager.getProviderByType(provider),
                UsageTag(UsageSource.TITLE, assistantId = conversation.assistantId, conversationId = conversationId),
            )
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText(maxLength = 500) })
                    ),
                ),
                params = backgroundTextGenerationParams(model, conversationId, settings.fastModelReasoningLevel),
            )

            currentCoroutineContext().ensureActive()
            val title = result.message.toText().trim()
            commitGeneratedTitleIfUnchanged(
                conversationId = conversationId,
                expectedGeneration = expectedGeneration,
                expectedTitle = expectedTitle,
                newTitle = title,
                onlyWhenBlank = !force,
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            error.printStackTrace()
            addError(
                error = error,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_generate_title),
                solution = ChatErrorSolution.CheckFastModelSettings,
                affectsReply = false,
            )
        }
    }

    private suspend fun generateTitleWithDeepSeek(
        conversationId: Uuid,
        conversation: Conversation,
        settings: Settings,
        expectedGeneration: Long,
        expectedTitle: String,
        force: Boolean,
    ) {
        val selectedMessages = selectMessagesForDeepSeekTitle(conversation.currentMessages)
        val fallbackTitle = fallbackTruncatedTitle(conversation.currentMessages)
        if (selectedMessages.isEmpty()) {
            if (fallbackTitle != null) {
                commitGeneratedTitleIfUnchanged(
                    conversationId = conversationId,
                    expectedGeneration = expectedGeneration,
                    expectedTitle = expectedTitle,
                    newTitle = fallbackTitle,
                    onlyWhenBlank = !force,
                )
            }
            return
        }

        val source = resolveDeepSeekTitleSource(settings)
        if (source == null) {
            addError(
                error = IllegalStateException(context.getString(R.string.error_deepseek_title_key_not_found)),
                conversationId = conversationId,
                title = context.getString(R.string.error_title_generate_title),
                solution = null,
                affectsReply = false,
            )
            if (!force || expectedTitle.isBlank()) {
                fallbackTitle?.let {
                    commitGeneratedTitleIfUnchanged(
                        conversationId = conversationId,
                        expectedGeneration = expectedGeneration,
                        expectedTitle = expectedTitle,
                        newTitle = it,
                        onlyWhenBlank = !force,
                    )
                }
            }
            return
        }

        val outcome = executeDeepSeekNativeTitle(
            providerManager = providerManager,
            usageRecorder = usageRecorder,
            conversation = conversation,
            source = source,
            messages = selectedMessages,
        )
        currentCoroutineContext().ensureActive()

        val generated = outcome.title?.trim()?.takeIf { it.isNotEmpty() }
        if (generated != null) {
            commitGeneratedTitleIfUnchanged(
                conversationId = conversationId,
                expectedGeneration = expectedGeneration,
                expectedTitle = expectedTitle,
                newTitle = generated,
                onlyWhenBlank = !force,
            )
            return
        }

        val failure = outcome.failure
        if (failure != null && outcome.isCredentialOrBillingFailure) {
            addError(
                error = failure,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_generate_title),
                solution = null,
                affectsReply = false,
            )
            if (force && expectedTitle.isNotBlank()) return
        }

        // 未返回标题（拒答/超时/端点异常等）直接截字兜底，不回退快速模型
        fallbackTitle?.let {
            commitGeneratedTitleIfUnchanged(
                conversationId = conversationId,
                expectedGeneration = expectedGeneration,
                expectedTitle = expectedTitle,
                newTitle = it,
                onlyWhenBlank = !force,
            )
        }
    }

    // ---- 生成建议 ----

    suspend fun generateSuggestion(
        conversationId: Uuid,
        conversation: Conversation,
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            if (!settings.enableSuggestion) return@runCatching
            val model = settings.findModelById(settings.fastModelId)
                ?: return@runCatching
            val provider = model.findProvider(settings.providers) ?: return@runCatching

            val providerHandler = usageRecorder.wrapOrSelf(
                providerManager.getProviderByType(provider),
                UsageTag(UsageSource.SUGGESTION, assistantId = conversation.assistantId, conversationId = conversationId),
            )
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        settings.suggestionPrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(8).joinToString("\n\n") { it.summaryAsText(maxLength = 500) }),
                    )
                ),
                params = backgroundTextGenerationParams(model, conversationId, settings.fastModelReasoningLevel),
            )
            val suggestions =
                result.message.toText().split("\n").map { it.trim() }
                    .filter { it.isNotBlank() }
                    .take(10)

            // 建议列表是会话行字段：单列更新 + 内存同步，不重建消息节点
            updateSessionMetadata(
                conversationId,
                update = { it.copy(chatSuggestions = suggestions) },
                persist = { conversationRepo.updateChatSuggestions(conversationId, it.chatSuggestions) },
            )
        }.onFailure {
            it.printStackTrace()
        }
    }

    // ---- 压缩对话历史（服务级后台任务，App 与 Web 共用） ----

    /** 压缩状态；App 聊天页与 Web 会话流都持有会话引用，取用时创建会话无副作用。 */
    fun compressStateFlow(conversationId: Uuid): StateFlow<CompressState?> =
        getOrCreateSession(conversationId).compressState.asStateFlow()

    /** 未加载的会话没有压缩状态；只读查询不为此创建会话。 */
    fun currentCompressState(conversationId: Uuid): CompressState? = sessions[conversationId]?.compressState?.value

    /** 「仅提醒」档位的提示；App 聊天页与 Web 会话流共用。 */
    fun compressSuggestionFlow(conversationId: Uuid): StateFlow<CompressSuggestion?> =
        getOrCreateSession(conversationId).compressSuggestion.asStateFlow()

    fun dismissCompressSuggestion(conversationId: Uuid) {
        sessions[conversationId]?.compressSuggestion?.value = null
    }

    /**
     * 开始后台压缩。开始时会话必须空闲（生成中、待审批、提交中、有排队消息都拒绝），上一个检查点之后
     * 有新消息且没有未执行完的工具调用；期间新消息只进队列不派发；提交时在持久化锁内复核忙碌状态与
     * 被总结的范围，变了就放弃（不覆盖）。成功后在切点插入摘要检查点，原消息原样保留。
     *
     * @throws CompressRejectedException 已在压缩 / 没有可压缩的消息 / 有未执行完的工具调用
     * @throws me.rerere.rikkihub.data.mutation.ConversationBusyException 会话忙
     */
    suspend fun startCompression(conversationId: Uuid, request: CompressRequest, origin: CompressOrigin) {
        withConversationSession(conversationId) { session ->
            initializeSession(session)
            val job = synchronized(session) {
                requireNotAlreadyCompressing(session)
                requireIdle(session, conversationId)
                beginCompressionLocked(session, request, origin)
            }
            job.start()
        }
    }

    /** 回复超限后优先压旧历史，必要时收束已有工具结果的当前回合。 */
    suspend fun compressAndRetry(conversationId: Uuid, origin: CompressOrigin) {
        withConversationSession(conversationId) { session ->
            initializeSession(session)
            val job = synchronized(session) {
                requireNotAlreadyCompressing(session)
                requireIdle(session, conversationId, allowQueued = true)
                val current = session.state.value
                val failure = session.lastOverflowFailure
                val plan = planOverflowRetry(
                    current, failure, inputBudgetFor(current, settingsStore.settingsFlow.value, session.generationModelOverrideId()),
                    forceInTurn = false,
                )
                when (plan) {
                    is OverflowRetryPlan.Ready -> {
                        val tail = current.messageNodes.last()
                        val retryFailure = failure ?: OverflowFailureContext(
                            anchorUserMessageId = plan.anchorUserMessageId,
                            requestEndNodeId = tail.id,
                            requestEndMessageId = tail.currentMessage.id,
                            isHistoricalRegenerate = false,
                            midTurnAfterToolExecution = tail.currentMessage.isMidTurnAfterToolExecution(),
                            frozenTurn = null,
                        ).also { session.lastOverflowFailure = it }
                        beginCompressionLocked(session, plan.toCompressRequest(), origin, retryFailure)
                    }
                    is OverflowRetryPlan.Rejected -> throw CompressRejectedException(
                        plan.code,
                        context.getString(when (plan.code) {
                            CompressErrorCodes.CONVERSATION_CHANGED -> R.string.chat_page_compress_conversation_changed
                            CompressErrorCodes.TURN_NOT_COMPRESSIBLE -> R.string.chat_page_compress_turn_not_compressible
                            else -> R.string.chat_page_compress_nothing_to_compress
                        }),
                    )
                }
            }
            job.start()
        }
    }

    /** 「先看再采用」：[summary] 为 null 时丢弃，否则用它（可能改过）作为检查点。返回是否有待确认的压缩。 */
    fun resolveCompressionReview(conversationId: Uuid, summary: String?): Boolean {
        require(summary == null || summary.isNotBlank()) { "summary must not be blank" }
        val pending = sessions[conversationId]?.compressReview ?: return false
        return pending.complete(summary)
    }

    /** 压缩对话框的本地预估；会话未加载或没有可压缩的消息时为 null。 */
    fun compressionEstimate(
        conversationId: Uuid,
        keepRecent: Int,
        fromOriginal: Boolean = false,
        carryMode: CarryOriginalsMode? = null,
        carryCount: Int? = null,
        carryIncludeReplies: Boolean? = null,
        carryExcludedNodeIds: Set<Uuid> = emptySet(),
        carryEdits: Map<Uuid, CarriedOriginalEdit> = emptyMap(),
        templateId: String? = null,
        additionalPrompt: String = "",
    ): CompressionEstimate? {
        val conversation = sessions[conversationId]?.state?.value ?: return null
        val settings = settingsStore.settingsFlow.value
        val config = settings.compression.resolvedFor(conversation.compression)
        val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
        val chatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
        val compressionModel = config.modelId?.let { settings.findModelById(it) } ?: chatModel
        val chatBudget = chatModel?.let { compressionInputBudget(it, assistant.maxTokens) }
        val compressionBudget = compressionModel?.let { compressionInputBudget(it, config.summaryTokens) }
        val resolvedTemplateId = templateId?.takeIf { config.templateExists(it) } ?: config.templateId
        val structure = config.customTemplates.firstOrNull { it.id == resolvedTemplateId }?.prompt
            ?: builtInCompressStructure(resolvedTemplateId)
        return conversation.estimateCompression(
            keepRecent = keepRecent,
            summaryTokens = config.summaryTokens,
            budget = chatBudget,
            fromOriginal = fromOriginal,
            carryMode = carryMode ?: config.carryOriginalsMode,
            carryCount = carryCount ?: config.carryOriginalsCount,
            carryIncludeReplies = carryIncludeReplies ?: config.carryIncludeReplies,
            carryExcludedNodeIds = carryExcludedNodeIds,
            carryEdits = carryEdits,
            targetPercent = config.targetPercent,
            compressionBudget = compressionBudget,
            maxChunkRequests = config.maxChunkRequests,
            separateModel = chatModel != null && compressionModel != null && compressionModel.id != chatModel.id,
            structure = structure,
            focus = additionalPrompt,
            locale = Locale.getDefault().displayName,
        )
    }

    /** 会话对话模型的输入预算；模型未知或上下文窗口未知时为 null。 */
    private fun inputBudgetFor(conversation: Conversation, settings: Settings, modelOverrideId: Uuid?): Int? {
        val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
        return chatInputBudget(settings, assistant, modelOverrideId) {
            context.getString(R.string.assistive_instruction_model_missing)
        }
    }

    private fun requireNotAlreadyCompressing(session: ConversationSession) {
        if (session.isCompressing) {
            throw CompressRejectedException(CompressErrorCodes.ALREADY_COMPRESSING, "A compression is already running")
        }
    }

    private fun invalidateOverflowRetryLocked(session: ConversationSession, resetQuota: Boolean = false) {
        if (resetQuota) session.resetOverflowRetry() else session.lastOverflowFailure = null
        clearConversationErrors(session.id) { it.solution == ChatErrorSolution.CompressAndRetry }
    }

    /**
     * 在 `synchronized(session)` 内调用：校验范围、置运行状态并建好（未启动的）任务，调用方在锁外或锁内 `start()`。
     * 忙碌状态由调用方检查（自动压缩在派发排队消息时发起，队列本来就不空）。
     */
    private fun beginCompressionLocked(
        session: ConversationSession,
        request: CompressRequest,
        origin: CompressOrigin,
        overflowFailure: OverflowFailureContext? = null,
        modelOverrideId: Uuid? = session.generationModelOverrideId(),
    ): Job {
        val current = session.state.value
        if (current.cliSession != null) {
            throw CompressRejectedException(
                CompressErrorCodes.CLI_CONVERSATION,
                context.getString(R.string.cli_compress_unsupported),
            )
        }
        val range = compressionRange(current.messageNodes, request.keepRecent, request.fromOriginal) ?: run {
            // 有新消息但都在要保留的最近几条里，和根本没有新消息分开提示
            val notEnough = request.keepRecent > 0 &&
                compressionRange(current.messageNodes, fromOriginal = request.fromOriginal) != null
            throw CompressRejectedException(
                if (notEnough) CompressErrorCodes.NOT_ENOUGH_MESSAGES else CompressErrorCodes.NOTHING_TO_COMPRESS,
                context.getString(
                    if (notEnough) R.string.chat_page_compress_not_enough_messages
                    else R.string.chat_page_compress_nothing_to_compress
                ),
            )
        }
        // 只总结到切点：保留的最近几条不进摘要请求，检查点也插在切点之后
        val snapshot = current.copy(
            messageNodes = current.messageNodes.take(current.messageNodes.size - request.keepRecent),
        )
        // 没有结果的工具调用会让请求被拒，压到检查点之前也再不会执行
        if (range.hasUnfinishedToolCalls()) {
            throw CompressRejectedException(
                CompressErrorCodes.PENDING_TOOLS,
                context.getString(R.string.chat_page_compress_handle_pending_tools),
            )
        }
        val startedAt = System.currentTimeMillis()
        session.compressState.value = CompressState(
            status = CompressStatus.RUNNING,
            origin = origin,
            startedAt = startedAt,
            fromOriginal = request.fromOriginal,
            createNewConversation = request.createNewConversation,
        )
        session.compressSuggestion.value = null
        clearConversationErrors(session.id) { it.solution == ChatErrorSolution.CompressAndRetry }
        // The task holds its own reference: leaving the chat page no longer stops it.
        session.acquire()
        val outcome = java.util.concurrent.atomic.AtomicReference<CompressionOutcome?>(null)
        return appScope.launch(start = CoroutineStart.LAZY) {
            outcome.set(runCompression(session, snapshot, current, request, origin, startedAt, overflowFailure, modelOverrideId))
        }.also { job ->
            session.compressJob = job
            // Runs even when cancelled before the body started, so state and reference never leak.
            job.invokeOnCompletion { cause ->
                finishCompression(session, job, request, origin, startedAt, outcome.get(), cause, overflowFailure)
            }
        }
    }

    /**
     * 派发排队消息前（锁内）检查用量：「仅提醒」越过触发比例时给出提示，「自动」时先压缩、这条消息留在队列里，
     * 压缩结束后照常派发。返回 true 表示已经开始压缩，这次不派发。
     */
    private fun autoCompressLocked(session: ConversationSession, next: QueuedMessage): Boolean {
        val conversation = session.state.value
        if (conversation.cliSession != null) return false
        val settings = settingsStore.settingsFlow.value
        val config = settings.compression.resolvedFor(conversation.compression)
        if (config.mode == AutoCompressMode.OFF) {
            session.compressSuggestion.value = null
            return false
        }
        val budget = inputBudgetFor(conversation, settings, next.modelOverrideId) ?: return false
        val pendingText = next.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        val usage = conversation.contextUsage(pendingText)
        val percent = usagePercent(usage.tokens, budget) ?: return false
        if (percent < config.triggerPercent) {
            session.compressSuggestion.value = null
            session.autoCompressHistoryKey = null
            return false
        }
        val checkpointId = conversation.messageNodes.lastOrNull { it.currentMessage.isContextCheckpoint }?.id
        if (config.mode == AutoCompressMode.NOTIFY) {
            // 每越过一次阈值（之间没有新的检查点）只弹一次：还开着就跟着更新用量，关掉后不再弹
            val key = "notify:$checkpointId"
            if (session.autoCompressHistoryKey != key || session.compressSuggestion.value != null) {
                session.autoCompressHistoryKey = key
                session.compressSuggestion.value = CompressSuggestion(percent, usage.exact)
            }
            return false
        }
        // 同一份历史只自动压一次：失败后这条照常发出，下一条（历史变了）再试
        val key = "auto:${conversation.messageNodes.size}:$checkpointId"
        if (session.autoCompressHistoryKey == key) return false
        session.autoCompressHistoryKey = key
        val checkpointIndex = conversation.messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint }
        val keep = autoKeepRecent(
            tailTokens = conversation.messageNodes.drop(checkpointIndex + 1).map { it.currentMessage.estimatedTokens() },
            preferred = config.keepRecent,
            minKeep = 0,
            // 这条待发的消息压缩后也要放得下
            fixedTokens = conversation.fixedContextTokens() + TokenCounter.count(pendingText),
            summaryTokens = config.summaryTokens,
            targetTokens = (budget * config.targetPercent / 100),
        )
        return try {
            beginCompressionLocked(
                session, CompressRequest(keepRecent = keep), CompressOrigin.AUTO,
                modelOverrideId = next.modelOverrideId,
            ).start()
            true
        } catch (rejected: CompressRejectedException) {
            Log.i(TAG, "auto compression skipped for ${session.id}: ${rejected.code}")
            false
        }
    }

    private fun scheduleOverflowRetry(session: ConversationSession, failure: OverflowFailureContext) {
        val conversationId = session.id
        val generation = session.getJob()
        launchWithConversationReference(conversationId) {
            generation?.join()
            val job = synchronized(session) {
                val current = session.state.value
                val settings = settingsStore.settingsFlow.value
                val config = settings.compression.resolvedFor(current.compression)
                val currentGeneration = session.getJob()
                if (session.lastOverflowFailure !== failure ||
                    (currentGeneration != null && currentGeneration !== generation) ||
                    config.mode != AutoCompressMode.AUTO || current.cliSession != null
                ) return@launchWithConversationReference
                val budget = try {
                    inputBudgetFor(current, settings, session.generationModelOverrideId())
                } catch (e: AssistiveBindingException) {
                    pauseForModelError(session, e)
                    return@launchWithConversationReference
                }
                val plan = session.automaticOverflowRetryPlan(failure, budget) ?: return@launchWithConversationReference
                try {
                    requireIdle(session, conversationId, allowQueued = true)
                    beginCompressionLocked(session, plan.toCompressRequest(), CompressOrigin.AUTO, failure).also {
                        session.recordAutomaticOverflowRetry(plan)
                    }
                } catch (e: CompressRejectedException) {
                    return@launchWithConversationReference
                } catch (e: ConversationBusyException) {
                    return@launchWithConversationReference
                } catch (e: me.rerere.rikkihub.data.mutation.ConversationDirtyException) {
                    return@launchWithConversationReference
                }
            }
            job.start()
        }
    }

    /** 取消正在进行的压缩；返回是否真的有任务被取消。提交开始后不可取消（要么全成要么不动）。 */
    fun cancelCompression(conversationId: Uuid): Boolean {
        val job = sessions[conversationId]?.compressJob ?: return false
        job.cancel()
        return true
    }

    private data class CompressionGenerationOutcome(
        val summary: String,
        val templateId: String,
        val requestCount: Int,
        val completedChunks: Int,
        val totalChunks: Int,
        val chunked: Boolean,
        val cacheBypassed: Boolean,
        val carriedCount: Int,
        val rangeStartNodeId: Uuid?,
        val rangeEndNodeId: Uuid?,
        val summarizedCount: Int,
        val supersededCheckpointNodeId: Uuid?,
        val totalUsage: TokenUsage?,
    )

    private data class CompressionOutcome(val state: CompressState, val checkpointMessageId: Uuid? = null)

    /** Body of the task; returns the terminal state, or throws [CancellationException] when cancelled. */
    private suspend fun runCompression(
        session: ConversationSession,
        snapshot: Conversation,
        originalConversation: Conversation,
        request: CompressRequest,
        origin: CompressOrigin,
        startedAt: Long,
        overflowFailure: OverflowFailureContext?,
        modelOverrideId: Uuid?,
    ): CompressionOutcome {
        fun finished(
            status: CompressStatus,
            code: String? = null,
            message: String? = null,
            generated: CompressionGenerationOutcome? = null,
            targetConversationId: Uuid? = null,
            checkpointMessageId: Uuid? = null,
        ) = CompressionOutcome(CompressState(
            status = status,
            origin = origin,
            startedAt = startedAt,
            finishedAt = System.currentTimeMillis(),
            errorCode = code,
            errorMessage = message,
            requestCount = generated?.requestCount ?: 0,
            completedChunks = generated?.completedChunks ?: 0,
            totalChunks = generated?.totalChunks ?: 0,
            chunked = generated?.chunked ?: false,
            fromOriginal = request.fromOriginal,
            cacheBypassed = generated?.cacheBypassed ?: false,
            carriedCount = generated?.carriedCount ?: 0,
            createNewConversation = request.createNewConversation,
            targetConversationId = targetConversationId,
            totalUsage = generated?.totalUsage,
        ), checkpointMessageId)
        return try {
            val generated = summarizeForCompression(
                session = session,
                snapshot = snapshot,
                originalConversation = originalConversation,
                request = request,
                origin = origin,
                startedAt = startedAt,
                modelOverrideId = modelOverrideId,
            )
            currentCoroutineContext().ensureActive()
            val summary = if (request.review) {
                val decision = CompletableDeferred<String?>()
                session.compressReview = decision
                session.compressState.value = CompressState(
                    status = CompressStatus.AWAITING_REVIEW,
                    origin = origin,
                    startedAt = startedAt,
                    reviewSummary = generated.summary,
                    requestCount = generated.requestCount,
                    completedChunks = generated.completedChunks,
                    totalChunks = generated.totalChunks,
                    chunked = generated.chunked,
                    fromOriginal = request.fromOriginal,
                    cacheBypassed = generated.cacheBypassed,
                    carriedCount = generated.carriedCount,
                    createNewConversation = request.createNewConversation,
                    totalUsage = generated.totalUsage,
                )
                try {
                    decision.await()
                } finally {
                    session.compressReview = null
                } ?: return finished(CompressStatus.CANCELLED, generated = generated)
            } else {
                generated.summary
            }
            val kind = when {
                request.retryMessageId != null -> ContextCheckpointKind.OVERFLOW_RETRY
                origin == CompressOrigin.AUTO -> ContextCheckpointKind.AUTO
                else -> ContextCheckpointKind.MANUAL
            }
            val checkpointMeta = ContextCheckpointMetadata(
                kind = kind,
                templateId = generated.templateId,
                fromOriginal = request.fromOriginal,
                chunked = generated.chunked,
                requestCount = generated.requestCount,
                carriedCount = generated.carriedCount,
                rangeStartNodeId = generated.rangeStartNodeId,
                rangeEndNodeId = generated.rangeEndNodeId,
                summarizedCount = generated.summarizedCount,
                supersededCheckpointNodeId = generated.supersededCheckpointNodeId,
                usage = generated.totalUsage,
                inTurnContinuation = request.inTurnContinuation,
                anchorUserMessageId = request.anchorUserMessageId?.toString(),
            )
            val (targetId, checkpointId) = withContext(NonCancellable) {
                if (request.createNewConversation) {
                    commitCompressionToNewConversation(session, snapshot, summary, checkpointMeta).id to null
                } else {
                    null to commitCompression(
                        session, snapshot, summary, checkpointMeta, request.requireTailAnchor, overflowFailure,
                    )
                }
            }
            finished(
                CompressStatus.SUCCEEDED, generated = generated, targetConversationId = targetId,
                checkpointMessageId = checkpointId,
            )
        } catch (rejected: CompressRejectedException) {
            finished(CompressStatus.FAILED, rejected.code, rejected.message)
        } catch (limit: CompressionRequestLimitException) {
            finished(
                CompressStatus.FAILED,
                CompressErrorCodes.REQUEST_LIMIT_EXCEEDED,
                context.getString(R.string.chat_page_compress_error_request_limit, limit.maxRequests),
            )
        } catch (timeout: CompressionTimeoutException) {
            finished(
                CompressStatus.FAILED,
                CompressErrorCodes.REQUEST_TIMEOUT,
                context.getString(R.string.chat_page_compress_error_timeout, timeout.timeoutSeconds),
            )
        } catch (toolCall: CompressionToolCallException) {
            finished(
                CompressStatus.FAILED,
                CompressErrorCodes.TOOL_CALL_RESPONSE,
                context.getString(R.string.chat_page_compress_tool_call_response),
            )
        } catch (truncated: CompressionSummaryTruncatedException) {
            val (code, message) = when (truncated.stopReason) {
                MessageStopReason.MAX_TOKENS -> CompressErrorCodes.SUMMARY_TRUNCATED to
                    R.string.chat_page_compress_summary_truncated
                MessageStopReason.CONTENT_FILTER -> CompressErrorCodes.SUMMARY_BLOCKED to
                    R.string.chat_page_compress_summary_blocked
                MessageStopReason.INCOMPLETE, MessageStopReason.STEP_LIMIT -> CompressErrorCodes.SUMMARY_INCOMPLETE to
                    R.string.chat_page_compress_summary_incomplete
            }
            finished(CompressStatus.FAILED, code, context.getString(message))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "compression failed for ${session.id}", error)
            finished(CompressStatus.FAILED, CompressErrorCodes.COMPRESS_FAILED, error.message ?: error.javaClass.simpleName)
        }
    }

    /** Completion handler: publish the terminal state, drop the task's reference, release held sends. */
    private fun finishCompression(
        session: ConversationSession,
        job: Job,
        request: CompressRequest,
        origin: CompressOrigin,
        startedAt: Long,
        outcome: CompressionOutcome?,
        cause: Throwable?,
        overflowFailure: OverflowFailureContext?,
    ) {
        val final = outcome?.state ?: CompressState(
            status = if (cause is CancellationException) CompressStatus.CANCELLED else CompressStatus.FAILED,
            origin = origin,
            startedAt = startedAt,
            finishedAt = System.currentTimeMillis(),
            errorCode = if (cause is CancellationException) null else CompressErrorCodes.COMPRESS_FAILED,
            errorMessage = cause?.takeUnless { it is CancellationException }?.message,
            fromOriginal = request.fromOriginal,
            createNewConversation = request.createNewConversation,
        )
        synchronized(session) {
            check(session.compressJob === job)
            session.compressJob = null
            session.compressState.value = final
            val current = session.state.value
            val sameFailure = session.lastOverflowFailure === overflowFailure
            val solution = overflowCompressionRetrySolution(
                request, final, session.lastOverflowFailure?.takeIf { sameFailure }, current.messageNodes,
            )
            if (solution != null || (final.status == CompressStatus.FAILED && origin != CompressOrigin.WEB)) {
                addError(
                    IllegalStateException(final.errorMessage ?: final.errorCode
                        ?: context.getString(R.string.chat_page_compress_cancelled)),
                    conversationId = session.id,
                    title = context.getString(R.string.error_title_compress_conversation),
                    solution = solution,
                )
            }
            if (request.retryMessageId != null && final.status == CompressStatus.SUCCEEDED) {
                runCatching {
                    val tail = current.messageNodes.lastOrNull()?.currentMessage
                    val canContinue = if (request.inTurnContinuation) {
                        val checkpointId = checkNotNull(outcome?.checkpointMessageId)
                        tail?.id == checkpointId
                    } else overflowFailure?.matches(current.messageNodes) != false
                    if (!sameFailure || !canContinue || session.getJob()?.isCompleted == false) {
                        throw CompressRejectedException(
                            CompressErrorCodes.CONVERSATION_CHANGED,
                            context.getString(R.string.chat_page_compress_conversation_changed),
                        )
                    }
                    val preparedTurn = overflowFailure?.takeIf {
                        origin == CompressOrigin.AUTO ||
                            it.canReuseFrozenTurn?.invoke(current, settingsStore.settingsFlow.value) == true
                    }?.frozenTurn
                    val midTurn = overflowFailure?.let { !it.isHistoricalRegenerate && it.midTurnAfterToolExecution }
                        ?: (tail?.isMidTurnAfterToolExecution() == true)
                    if (request.inTurnContinuation || midTurn) {
                        continueGenerationLocked(session, preparedTurn)
                    } else {
                        val user = current.currentMessages.first { it.id == request.retryMessageId }
                        regenerateAtMessageLocked(
                            session, user, reusePreparedTurn = preparedTurn, dryRunTurnPreparation = true,
                        )
                    }
                }.onFailure { error ->
                    addError(error, session.id, title = context.getString(R.string.error_title_regenerate_message))
                }
            }
        }
        session.release()
        dispatchNextQueuedMessage(session.id)
    }

    /** 安装续写任务时调用方持有会话锁，排队的用户消息等续写结束后再派发。 */
    private fun continueGenerationLocked(session: ConversationSession, preparedTurn: PreparedTurn?) {
        val conversationId = session.id
        val job = launchGenerationJob(conversationId = conversationId, keepAliveInBackground = true) {
            try {
                clearConversationErrors(conversationId)
                handleMessageComplete(
                    conversationId, reusePreparedTurn = preparedTurn, dryRunTurnPreparation = true,
                )
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }
        session.setJob(job)
    }

    private val greetingBuilder = GreetingBuilder(tavernRuntime)

    /** 会话绑定的角色（连同这一刻生效的角色书、卡内正则是否放行）；没绑或角色已删除返回 null。 */
    private suspend fun activeCharacterOf(conversation: Conversation, settings: Settings): ActiveCharacter? =
        characterRepository?.let { ActiveCharacter.resolve(it, settings, conversation.characterId) }

    /**
     * 回合准备：世界书扫描与激活、预设文本里的宏求值（一次，之后冻结）。结果里的变量与计时状态写回会话和设置；
     * 预演（[dryRun]）不写。
     */
    private suspend fun prepareTurn(
        conversation: Conversation,
        assistant: Assistant,
        model: Model,
        messages: List<UIMessage>,
        generationType: GenerationType,
        dryRun: Boolean = false,
    ): PreparedTurn {
        val settings = settingsStore.settingsFlow.first()
        val character = activeCharacterOf(conversation, settings)
        val turn = turnPreparation.prepare(
            TurnRequest(
                assistant = assistant,
                settings = settings,
                model = model,
                conversationId = conversation.id,
                metadata = conversation.tavernMetadata,
                conversationLibraryEntryIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                customSystemPrompt = conversation.customSystemPrompt,
                messages = messages,
                generationType = generationType,
                dryRun = dryRun,
                userName = RikkihubMacros.userName(settings),
                charName = RikkihubMacros.charName(assistant, character),
                character = character,
                ownMacros = RikkihubMacros.resolvers(context, settings, model, assistant),
            )
        )
        if (!dryRun) {
            val newMetadata = turn.newConversationState().toMetadata()
            if (newMetadata != conversation.tavernMetadata) {
                updateConversationState(conversation.id) { it.copy(tavernMetadata = newMetadata) }
            }
            if (turn.globalVariablesChanged) {
                val updated = turn.newGlobalVariables()
                settingsStore.update { it.copy(tavern = it.tavern.copy(globalVariables = updated)) }
            }
        }
        return turn
    }

    /**
     * 生成摘要：普通压缩走正常对话请求组装（同模型时命中提示词缓存）；超出预算 / 单次超限 / 「从原文重压」
     * 改走独立分段通道；若配置了「原话带上」，将选出的原话直接写进摘要正文之后（D7）。
     */
    private suspend fun summarizeForCompression(
        session: ConversationSession,
        snapshot: Conversation,
        originalConversation: Conversation,
        request: CompressRequest,
        origin: CompressOrigin,
        startedAt: Long,
        modelOverrideId: Uuid?,
    ): CompressionGenerationOutcome {
        val settings = settingsStore.settingsFlow.first()
        val conversationAssistant = settings.getAssistantById(snapshot.assistantId)
        val assistant = conversationAssistant ?: settings.getCurrentAssistant().copy(workspaceId = null)
        val config = settings.compression.resolvedFor(snapshot.compression)
        val chatModel = modelOverrideId?.let { requireOverrideModel(settings, it) }
            ?: settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
        // 另选的压缩模型不再和对话共用请求前缀（命中不了缓存），被删掉时回到对话模型
        val model = config.modelId?.let { settings.findModelById(it) }
            ?: chatModel
            ?: throw IllegalStateException("No chat model selected")
        val separateModel = chatModel != null && model.id != chatModel.id
        val templateId = request.templateId?.takeIf { config.templateExists(it) } ?: config.templateId
        val structure = config.customTemplates.firstOrNull { it.id == templateId }?.prompt
            ?: builtInCompressStructure(templateId)
        val locale = Locale.getDefault().displayName
        val compressionBudget = compressionInputBudget(model, config.summaryTokens)
        val chatBudget = chatModel?.let { compressionInputBudget(it, assistant.maxTokens) }
        val focus = if (request.inTurnContinuation) {
            listOf(request.additionalPrompt, IN_TURN_CONTINUATION_FOCUS).filter { it.isNotBlank() }.joinToString("\n")
        } else request.additionalPrompt
        val fixedTokens = originalConversation.fixedContextTokens()
        val summaryTokens = if (request.inTurnContinuation && chatBudget != null) {
            minOf(config.summaryTokens, (chatBudget - fixedTokens - IN_TURN_CHECKPOINT_OVERHEAD).coerceAtLeast(1))
        } else config.summaryTokens

        val carriedPlan = planCarriedOriginals(
            conversation = originalConversation,
            keepRecent = request.keepRecent,
            fromOriginal = request.fromOriginal,
            mode = request.carryMode ?: config.carryOriginalsMode,
            count = request.carryCount ?: config.carryOriginalsCount,
            includeReplies = request.carryIncludeReplies ?: config.carryIncludeReplies,
            excludedNodeIds = request.carryExcludedNodeIds,
            edits = request.carryEdits,
            summaryTokens = summaryTokens,
            targetPercent = config.targetPercent,
            chatBudget = chatBudget,
        )

        val range = compressionRange(snapshot.messageNodes, keepRecent = 0, fromOriginal = request.fromOriginal)
            ?: throw CompressRejectedException(
                CompressErrorCodes.NOTHING_TO_COMPRESS,
                context.getString(R.string.chat_page_compress_nothing_to_compress),
            )
        val checkpointIndex = snapshot.messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint }
        val previousCheckpointNode = snapshot.messageNodes.getOrNull(checkpointIndex)
        val previousSummaryNode = if (request.fromOriginal) {
            null
        } else {
            previousCheckpointNode?.currentMessage?.takeUnless { it.isClearContextCheckpoint }
        }
        val previousSummaryText = previousSummaryNode?.toText().orEmpty()
        val materials = serializeForChunkedCompression(range, includeToolMedia = request.inTurnContinuation)

        val renderStage = { prev: String, seg: String, target: Int ->
            buildChunkStagePrompt(prev, seg, focus, target, locale)
        }
        val renderFinal = { prev: String, seg: String, target: Int ->
            buildChunkFinalPrompt(structure, prev, seg, focus, target, locale)
        }

        suspend fun runStandalone(
            budgetTokens: Int,
            maxRequests: Int,
            priorRequests: Int = 0,
            initialMaxSegmentTokens: Int? = null,
        ): CompressionRunResult {
            if (materials.isEmpty() && previousSummaryText.isBlank()) {
                throw CompressRejectedException(
                    CompressErrorCodes.NOTHING_TO_COMPRESS,
                    context.getString(R.string.chat_page_compress_nothing_to_compress),
                )
            }
            return generationLoop.generateStandaloneCompressionSummary(
                settings = settings,
                model = model,
                assistant = assistant,
                conversationId = snapshot.id,
                materials = materials,
                initialPreviousSummary = previousSummaryText,
                inputBudgetTokens = budgetTokens,
                summaryTokens = summaryTokens,
                maxRequests = maxRequests,
                timeoutSeconds = config.chunkTimeoutSeconds,
                initialMaxSegmentTokens = initialMaxSegmentTokens,
                renderStage = renderStage,
                renderFinal = renderFinal,
                onProgress = { completed, total, requests ->
                    currentCoroutineContext().ensureActive()
                    session.compressState.value = CompressState(
                        status = CompressStatus.RUNNING,
                        origin = origin,
                        startedAt = startedAt,
                        requestCount = requests + priorRequests,
                        completedChunks = completed,
                        totalChunks = total,
                        chunked = total > 1 || requests + priorRequests > 1,
                        fromOriginal = request.fromOriginal,
                        cacheBypassed = true,
                        createNewConversation = request.createNewConversation,
                    )
                },
            )
        }

        val runResult: CompressionRunResult
        val cacheBypassed: Boolean
        if (request.fromOriginal || (request.inTurnContinuation && !separateModel && !range.hasNonTextMediaInRange())) {
            runResult = runStandalone(compressionBudget ?: DEFAULT_UNKNOWN_WINDOW_CHUNK_BUDGET, config.maxChunkRequests)
            cacheBypassed = true
        } else {
            val singlePassPrompt = buildCompressPrompt(
                structure = structure,
                focus = focus,
                summaryTokens = summaryTokens,
                locale = locale,
            )
            val summarizedMessages = listOfNotNull(previousSummaryNode) + range.map { it.currentMessage }
            val singlePassTokens = fixedTokens +
                summarizedMessages.sumOf { it.estimatedTokens() } +
                TokenCounter.count(singlePassPrompt)
            if (compressionBudget != null && singlePassTokens > compressionBudget) {
                runResult = runStandalone(compressionBudget, config.maxChunkRequests)
                cacheBypassed = true
            } else {
                val singleAttempt = try {
                    val workspace = conversationAssistant?.workspaceId?.toString()?.let { workspaceRepository.getById(it) }
                    // 摘要是预演：不推进世界书计时、不掷概率骰、变量不保存，但请求前缀与正常对话一致
                    val turn = prepareTurn(
                        conversation = snapshot,
                        assistant = assistant,
                        model = model,
                        messages = snapshot.currentMessages,
                        generationType = GenerationType.QUIET,
                        dryRun = true,
                    )
                    generationLoop.generateCompressionSummary(
                        settings = settings,
                        model = model,
                        messages = snapshot.currentMessages,
                        inputTransformers = generationInputTransformers(assistant, snapshot.id),
                        assistant = assistant,
                        memories = memoriesFor(assistant),
                        toolSnapshotProvider = toolSnapshotProviderFor(
                            conversationId = snapshot.id,
                            assistantId = snapshot.assistantId,
                            workspaceId = conversationAssistant?.workspaceId,
                            model = model,
                            texts = settings.promptTexts(assistant),
                            globalTexts = settings.promptTexts(null),
                        ),
                        compressPrompt = singlePassPrompt,
                        conversationSystemPrompt = snapshot.customSystemPrompt,
                        turn = turn,
                        conversationId = snapshot.id,
                        workspaceCwd = snapshot.workspaceCwd,
                        harnessMinimalWorkspace = workspace?.harnessMinimal == true,
                        exposeUpload = workspace?.exposeUpload != false,
                        timeoutSeconds = config.chunkTimeoutSeconds,
                    )
                } catch (e: Throwable) {
                    if (e is CancellationException || e is CompressionSummaryTruncatedException ||
                        !e.isContextLengthError()
                    ) throw e
                    // 单次请求意外超限时自动退到分段压缩：保持完整输入预算，仅收紧单段原文上限触发拆段
                    val materialsTokens = materials.sumOf { TokenCounter.count(it) }
                    val fallbackSegCap = if (materialsTokens > 16) {
                        minOf(materialsTokens - 1, (materialsTokens * 65 / 100)).coerceAtLeast(16)
                    } else {
                        null
                    }
                    val remaining = (config.maxChunkRequests - 1).coerceAtLeast(1)
                    val staged = try {
                        runStandalone(
                            budgetTokens = compressionBudget ?: DEFAULT_UNKNOWN_WINDOW_CHUNK_BUDGET,
                            maxRequests = remaining,
                            priorRequests = 1,
                            initialMaxSegmentTokens = fallbackSegCap,
                        )
                    } catch (e: CompressionRequestLimitException) {
                        throw CompressionRequestLimitException(config.maxChunkRequests)
                    }
                    staged.copy(requestCount = staged.requestCount + 1, chunked = true)
                }
                runResult = singleAttempt
                cacheBypassed = separateModel || singleAttempt.chunked
            }
        }

        val (combinedSummary, carriedCount) = if (request.inTurnContinuation) {
            buildInTurnCheckpoint(runResult.summary, carriedPlan.items, request, chatBudget?.minus(fixedTokens))
        } else {
            appendCarriedOriginals(runResult.summary, carriedPlan.items) to carriedPlan.items.size
        }
        return CompressionGenerationOutcome(
            summary = combinedSummary,
            templateId = templateId,
            requestCount = runResult.requestCount,
            completedChunks = runResult.completedChunks,
            totalChunks = runResult.totalChunks,
            chunked = runResult.chunked,
            cacheBypassed = cacheBypassed,
            carriedCount = carriedCount,
            rangeStartNodeId = range.firstOrNull()?.id,
            rangeEndNodeId = range.lastOrNull()?.id,
            summarizedCount = range.size,
            supersededCheckpointNodeId = previousCheckpointNode?.id,
            totalUsage = runResult.totalUsage,
        )
    }

    /**
     * 在持久化锁内复核：没有生成/待审批/提交中（排队允许——只可能是压缩期间被扣住的新消息），
     * 且被总结的范围没变；然后在切点之后插入摘要检查点并持久化。不删任何消息，附件引用不变。
     */
    private suspend fun commitCompression(
        session: ConversationSession,
        snapshot: Conversation,
        summary: String,
        meta: ContextCheckpointMetadata,
        requireTailAnchor: Boolean,
        overflowFailure: OverflowFailureContext?,
    ): Uuid = session.withPersistence {
        val (updated, checkpointId) = synchronized(session) {
            val busy = when {
                session.isGenerating -> "GENERATING"
                session.hasPendingToolApprovals() -> "PENDING_APPROVAL"
                session.submittingMessage != null -> "SUBMITTING"
                else -> null
            }
            val current = session.state.value
            val code = if (overflowFailure != null &&
                (session.lastOverflowFailure !== overflowFailure || !overflowFailure.matches(current.messageNodes))
            ) {
                CompressErrorCodes.CONVERSATION_CHANGED
            } else compressionCommitError(snapshot, current, busy, requireTailAnchor)
            when (code) {
                null -> Unit
                CompressErrorCodes.CONVERSATION_BUSY -> throw CompressRejectedException(
                    CompressErrorCodes.CONVERSATION_BUSY, "Conversation became busy ($busy)",
                )
                else -> throw CompressRejectedException(
                    CompressErrorCodes.CONVERSATION_CHANGED,
                    context.getString(R.string.chat_page_compress_conversation_changed),
                )
            }
            val compressed = checkNotNull(current.insertContextCheckpoint(
                afterNodeId = snapshot.messageNodes.last().id,
                summary = summary,
                meta = meta,
            ))
            val checkpointId = compressed.messageNodes[snapshot.messageNodes.size].currentMessage.id
            session.replaceConversation(compressed.copy(chatSuggestions = emptyList())) to checkpointId
        }
        persistConversationSnapshot(updated)
        revalidateCacheWarm(session.id)
        checkpointId
    }

    /** 基于压缩摘要和切点之后保留的最近消息新建会话，原会话保持不变。 */
    private suspend fun commitCompressionToNewConversation(
        session: ConversationSession,
        snapshot: Conversation,
        summary: String,
        meta: ContextCheckpointMetadata,
    ): Conversation {
        val current = session.withPersistence {
            val busy = synchronized(session) {
                when {
                    session.isGenerating -> "GENERATING"
                    session.hasPendingToolApprovals() -> "PENDING_APPROVAL"
                    session.submittingMessage != null -> "SUBMITTING"
                    else -> null
                }
            }
            val latest = session.state.value
            when (compressionCommitError(snapshot, latest, busy)) {
                null -> Unit
                CompressErrorCodes.CONVERSATION_BUSY -> throw CompressRejectedException(
                    CompressErrorCodes.CONVERSATION_BUSY, "Conversation became busy ($busy)",
                )
                else -> throw CompressRejectedException(
                    CompressErrorCodes.CONVERSATION_CHANGED,
                    context.getString(R.string.chat_page_compress_conversation_changed),
                )
            }
            latest
        }
        val anchorId = snapshot.messageNodes.last().id
        val anchorIndex = current.messageNodes.indexOfFirst { it.id == anchorId }
        if (anchorIndex < 0) {
            throw CompressRejectedException(
                CompressErrorCodes.CONVERSATION_CHANGED,
                context.getString(R.string.chat_page_compress_conversation_changed),
            )
        }
        val checkpointNode = UIMessage.user(summary).copy(
            isContextCheckpoint = true,
            checkpointMeta = meta.copy(
                rangeStartNodeId = null,
                rangeEndNodeId = null,
                supersededCheckpointNodeId = null,
            ),
        ).toMessageNode()
        val copiedTailNodes = current.messageNodes
            .drop(anchorIndex + 1)
            .map { node ->
                node.copy(
                    id = Uuid.random(),
                    messages = node.messages.map { message ->
                        message.copy(
                            id = Uuid.random(),
                            parts = message.parts.map { part -> part.copyWithForkedFileUrl() },
                        )
                    },
                )
            }
        val existingTitles = conversationRepo.getConversationTitlesOfAssistant(current.assistantId)
        val newConversation = createCompressedConversation(
            source = current,
            messageNodes = listOf(checkpointNode) + copiedTailNodes,
            existingTitles = existingTitles,
        )
        saveConversation(newConversation.id, newConversation)
        memoryConsolidationScheduler.onConversationForked(newConversation)
        return newConversation
    }

    private suspend fun loadConversationReadOnly(conversationId: Uuid): Conversation? {
        sessions[conversationId]?.takeIf { it.isInitialized }?.state?.value?.let { return it }
        return conversationRepo.getConversationById(conversationId)
    }

    /** 列出当前会话的全部压缩/清空检查点记录（旧在前），并一并返回当前是否允许执行「清空上下文」。 */
    suspend fun contextRecordsSnapshot(conversationId: Uuid): Pair<List<ContextCheckpointRecord>, Boolean> {
        val conversation = loadConversationReadOnly(conversationId)
            ?: throw NotFoundException("Conversation not found")
        return listContextRecords(conversation.messageNodes) to canClearContext(conversation.messageNodes)
    }

    /** 列出当前会话的全部压缩/清空检查点记录（旧在前）。 */
    suspend fun contextRecords(conversationId: Uuid): List<ContextCheckpointRecord> =
        contextRecordsSnapshot(conversationId).first

    /** 追加一条空摘要检查点（「清空上下文」），仅截断发往模型的历史，保留全部消息记录。 */
    suspend fun clearContext(conversationId: Uuid): ContextCheckpointRecord =
        withConversationSession(conversationId) { session ->
            initializeSession(session)
            val current = session.state.value
            if (current.cliSession != null) {
                throw CompressRejectedException(
                    CompressErrorCodes.CLI_CONVERSATION,
                    context.getString(R.string.cli_compress_unsupported),
                )
            }
            synchronized(session) {
                requireNotAlreadyCompressing(session)
                requireIdle(session, conversationId)
            }
            if (!canClearContext(current.messageNodes)) {
                throw CompressRejectedException(
                    CompressErrorCodes.NOTHING_TO_COMPRESS,
                    context.getString(R.string.chat_page_compress_nothing_to_compress),
                )
            }
            session.withPersistence {
                val updated = synchronized(session) {
                    requireNotAlreadyCompressing(session)
                    requireIdle(session, conversationId)
                    val latest = session.state.value
                    if (!canClearContext(latest.messageNodes)) {
                        throw CompressRejectedException(
                            CompressErrorCodes.NOTHING_TO_COMPRESS,
                            context.getString(R.string.chat_page_compress_nothing_to_compress),
                        )
                    }
                    val prevCpIdx = latest.messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint }
                    val prevCpNode = latest.messageNodes.getOrNull(prevCpIdx)
                    val coveredNodes = latest.messageNodes.drop(prevCpIdx + 1)
                        .filterNot { it.currentMessage.isContextCheckpoint }
                    val meta = ContextCheckpointMetadata(
                        kind = ContextCheckpointKind.CLEAR,
                        rangeStartNodeId = coveredNodes.firstOrNull()?.id,
                        rangeEndNodeId = coveredNodes.lastOrNull()?.id,
                        summarizedCount = coveredNodes.size,
                        supersededCheckpointNodeId = prevCpNode?.id,
                    )
                    invalidateOverflowRetryLocked(session, resetQuota = true)
                    session.compressSuggestion.value = null
                    session.autoCompressHistoryKey = null
                    session.replaceConversation(
                        latest.appendClearContextCheckpoint(meta).copy(chatSuggestions = emptyList())
                    )
                }
                persistConversationSnapshot(updated)
                revalidateCacheWarm(conversationId)
                listContextRecords(updated.messageNodes).last()
            }
        }

    /** 撤销指定检查点；[cascadeLater] 为 true 时同时撤销该检查点之后的所有检查点。 */
    suspend fun revokeCheckpoints(
        conversationId: Uuid,
        checkpointNodeId: Uuid,
        cascadeLater: Boolean,
    ): List<Uuid> = withConversationSession(conversationId) { session ->
        initializeSession(session)
        synchronized(session) {
            requireNotAlreadyCompressing(session)
            requireIdle(session, conversationId)
        }
        session.withPersistence {
            val (updated, removedIds) = synchronized(session) {
                requireNotAlreadyCompressing(session)
                requireIdle(session, conversationId)
                val latest = session.state.value
                val (nextNodes, removedIds) = revokeCheckpointNodes(
                    nodes = latest.messageNodes,
                    checkpointNodeId = checkpointNodeId,
                    cascadeLater = cascadeLater,
                ) ?: throw NotFoundException("Context checkpoint not found")
                invalidateOverflowRetryLocked(session)
                session.replaceConversation(
                    latest.copy(messageNodes = nextNodes, chatSuggestions = emptyList())
                ) to removedIds
            }
            persistConversationSnapshot(updated)
            revalidateCacheWarm(conversationId)
            removedIds
        }
    }

    /** 计算当前会话（及可选草稿输入）的上下文分项构成。预演酒馆回合时严格只读（`dryRun = true`）。 */
    suspend fun contextUsageBreakdown(
        conversationId: Uuid,
        draftParts: List<UIMessagePart> = emptyList(),
    ): ContextUsageBreakdown = withContext(Dispatchers.Default) {
        val conversation = loadConversationReadOnly(conversationId)
            ?: throw NotFoundException("Conversation not found")
        val settings = settingsStore.settingsFlow.first()
        val conversationAssistant = settings.getAssistantById(conversation.assistantId)
        val assistant = conversationAssistant ?: settings.getCurrentAssistant().copy(workspaceId = null)
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
        val activeMessages = conversation.currentMessages.limitContext(assistant.contextMessageLimit)
        val memories = memoriesFor(assistant)
        val memoryPrompt = if (assistant.enableMemory) {
            buildMemoryPrompt(memories, settings.toolOverrides)
        } else {
            ""
        }
        val memoryTokens = if (memoryPrompt.isNotBlank()) TokenCounter.count(memoryPrompt) else 0

        var systemPromptTokens = 0
        var lorebookAndTavernTokens = 0
        var activeLorebookCount = 0
        var toolsLocalTokens = 0
        var toolsMcpTokens = 0
        var toolsSkillsTokens = 0
        var toolsWorkspaceTokens = 0
        var toolsLocalCount = 0
        var toolsMcpCount = 0
        var toolsSkillsCount = 0
        var toolsWorkspaceCount = 0

        var codemodeManagedToolCount = 0
        var codemodeDeferredMcpCount = 0
        if (model != null) {
            val workspace = conversationAssistant?.workspaceId?.toString()?.let { workspaceRepository.getById(it) }
            val snapshot = runCatching {
                chatToolFactory.createSnapshot(
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    workspaceCwd = conversation.workspaceCwd,
                    workspace = workspace,
                    conversationId = conversation.id,
                    workspaceCwdScoped = conversation.workspaceCwdScoped,
                )
            }.getOrNull()

            if (snapshot != null) {
                codemodeManagedToolCount = snapshot.workspaceCapabilities?.codemodeManagedToolCount ?: 0
                codemodeDeferredMcpCount = snapshot.workspaceCapabilities?.codemodeDeferredMcpCount ?: 0
                snapshot.tools.forEach { tool ->
                    val tokens = estimateToolTokens(tool, model, activeMessages)
                    when (snapshot.toolCategories[tool.name] ?: ToolCategory.LOCAL) {
                        ToolCategory.LOCAL -> {
                            toolsLocalCount++
                            toolsLocalTokens += tokens
                        }
                        ToolCategory.MCP -> {
                            toolsMcpCount++
                            toolsMcpTokens += tokens
                        }
                        ToolCategory.SKILLS -> {
                            toolsSkillsCount++
                            toolsSkillsTokens += tokens
                        }
                        ToolCategory.WORKSPACE -> {
                            toolsWorkspaceCount++
                            toolsWorkspaceTokens += tokens
                        }
                    }
                }
                parallelToolCallsPrompt(settings.toolExecution, snapshot.tools, snapshot.texts)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { systemPromptTokens += TokenCounter.count(it) }
            }

            val turn = prepareTurn(
                conversation = conversation,
                assistant = assistant,
                model = model,
                messages = activeMessages,
                generationType = GenerationType.NORMAL,
                dryRun = true,
            )
            activeLorebookCount = turn.activations.size
            DiceRecord.systemBlocks(activeMessages).forEach { systemPromptTokens += TokenCounter.count(it) }
            val assembled = turn.inspect(activeMessages, rikkihubContext = "")
            assembled.forEach { item ->
                if (item !is AssembledItem.Generated) return@forEach
                if (item.identifier == PromptMarkers.RIKKIHUB_CONTEXT || item.content.isBlank()) return@forEach
                val itemTokens = TokenCounter.count(item.content) + 4
                val isTavernOrLore = item.identifier == PromptMarkers.WORLD_INFO_BEFORE ||
                    item.identifier == PromptMarkers.WORLD_INFO_AFTER ||
                    item.identifier == PromptMarkers.CHAR_DESCRIPTION ||
                    item.identifier == PromptMarkers.CHAR_PERSONALITY ||
                    item.identifier == PromptMarkers.SCENARIO ||
                    item.identifier == PromptMarkers.PERSONA_DESCRIPTION ||
                    item.identifier == PromptMarkers.DIALOGUE_EXAMPLES ||
                    item.identifier == "PERSONA_DESCRIPTION" ||
                    item.identifier == "DEPTH_PROMPT" ||
                    item.identifier == "authorsNote" ||
                    item.identifier == "example" ||
                    item.identifier == "summary" ||
                    item.identifier == "vectorsMemory" ||
                    item.identifier == "vectorsDataBank" ||
                    item.identifier == "smartContext" ||
                    item.identifier.startsWith("customDepthWI_") ||
                    item.identifier in turn.libraryIdentifiers
                if (isTavernOrLore) {
                    lorebookAndTavernTokens += itemTokens
                } else {
                    systemPromptTokens += itemTokens
                }
            }

            val reminderMessages = runCatching {
                workspaceReminderTransformer.transform(
                    TransformerContext(
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings,
                        workspaceCwd = conversation.workspaceCwd,
                        harnessMinimalWorkspace = workspace?.harnessMinimal == true,
                        exposeUpload = workspace?.exposeUpload != false,
                        workspaceCapabilities = snapshot?.workspaceCapabilities,
                        turn = turn,
                        workspaceCwdScoped = conversation.workspaceCwdScoped,
                    ),
                    emptyList(),
                )
            }.getOrDefault(emptyList())
            systemPromptTokens += reminderMessages.sumOf { msg ->
                val text = msg.toRawText()
                if (text.isBlank()) 0 else TokenCounter.count(text)
            }
        } else {
            val baseSystem = assistant.legacyMainPrompt(conversation.customSystemPrompt)
            if (baseSystem.isNotBlank()) {
                systemPromptTokens += TokenCounter.count(baseSystem) + 4
            }
        }

        val checkpointMessage = activeMessages.firstOrNull()?.takeIf { it.isContextCheckpoint }
        val regularMessages = if (checkpointMessage != null) activeMessages.drop(1) else activeMessages
        val historyCheckpointTokens = checkpointMessage?.historyBodyEstimatedTokens() ?: 0
        val historyMessagesTokens = regularMessages.sumOf { it.historyBodyEstimatedTokens() }

        var attachmentsTokens = 0
        var attachmentCount = 0
        val draftTokens: Int
        withContext(Dispatchers.IO) {
            val docReader: (UIMessagePart.Document) -> String = DocumentAsPromptTransformer::readDocumentContent
            activeMessages.forEach { message ->
                message.parts.forEach { part ->
                    val partTokens = estimateAttachmentPartTokens(part, docReader)
                    if (partTokens > 0) {
                        attachmentCount++
                        attachmentsTokens += partTokens
                    }
                }
            }
            draftTokens = estimateDraftPartsTokens(draftParts, docReader)
        }

        val estimatedTotalTokens = systemPromptTokens +
            memoryTokens +
            lorebookAndTavernTokens +
            toolsLocalTokens +
            toolsMcpTokens +
            toolsSkillsTokens +
            toolsWorkspaceTokens +
            historyCheckpointTokens +
            historyMessagesTokens +
            attachmentsTokens +
            draftTokens

        val reportedContextTokens = conversation.lastContextTokens()
        val totalExact = reportedContextTokens != null && draftTokens == 0
        val totalTokens = when {
            totalExact -> reportedContextTokens!!
            reportedContextTokens != null -> reportedContextTokens + draftTokens
            else -> estimatedTotalTokens
        }

        ContextUsageBreakdown(
            totalTokens = totalTokens,
            totalExact = totalExact,
            reportedContextTokens = reportedContextTokens,
            estimatedTotalTokens = estimatedTotalTokens,
            contextLength = model?.contextLength,
            inputBudgetTokens = model?.let { compressionInputBudget(it, assistant.maxTokens) },
            systemPromptTokens = systemPromptTokens,
            memoryTokens = memoryTokens,
            lorebookAndTavernTokens = lorebookAndTavernTokens,
            toolsLocalTokens = toolsLocalTokens,
            toolsMcpTokens = toolsMcpTokens,
            toolsSkillsTokens = toolsSkillsTokens,
            toolsWorkspaceTokens = toolsWorkspaceTokens,
            historyCheckpointTokens = historyCheckpointTokens,
            historyMessagesTokens = historyMessagesTokens,
            attachmentsTokens = attachmentsTokens,
            draftTokens = draftTokens,
            toolsLocalCount = toolsLocalCount,
            toolsMcpCount = toolsMcpCount,
            toolsSkillsCount = toolsSkillsCount,
            toolsWorkspaceCount = toolsWorkspaceCount,
            historyMessageCount = regularMessages.size,
            hasActiveCheckpoint = checkpointMessage != null,
            attachmentCount = attachmentCount,
            activeLorebookCount = activeLorebookCount,
            memoryFileCount = memories.size,
            codemodeManagedToolCount = codemodeManagedToolCount,
            codemodeDeferredMcpCount = codemodeDeferredMcpCount,
        )
    }

    private fun requireNotCompressing(session: ConversationSession) {
        if (session.isCompressing) {
            throw me.rerere.rikkihub.data.mutation.ConversationBusyException(
                session.id.toString(), listOf(BUSY_REASON_COMPRESSING),
            )
        }
    }

    // ---- 对话状态更新 ----

    /**
     * [checkFileRefs] 为 true 时对比新旧会话的附件引用并清理被移除的本地文件。
     * 只在删消息/删节点/分支截断/工具输出覆盖等结构性更新时需要；
     * 流式 chunk、翻译等不减少附件引用的热路径应传 false 跳过 O(files) 对比。
     */
    private fun updateConversation(
        conversationId: Uuid,
        conversation: Conversation,
        checkFileRefs: Boolean = true,
    ) {
        if (conversation.id != conversationId) return
        val session = getOrCreateSession(conversationId)
        session.replaceConversation(conversation) { updated, old ->
            if (checkFileRefs) checkFilesDelete(updated, old)
        }
    }

    /**
     * 收藏表变化后同步已加载会话的节点星标。未加载的会话不为此加载：加载时星标本来就从收藏表推出，
     * 而对未初始化会话写内存态会把它标成已初始化，让真正的加载被跳过。
     */
    suspend fun syncLoadedNodeFavorite(conversationId: Uuid, nodeId: Uuid, isFavorite: Boolean) {
        val session = sessions[conversationId]?.takeIf { it.isInitialized } ?: return
        session.withPersistence {
            session.updateState { conversation ->
                conversation.copy(messageNodes = conversation.messageNodes.map { node ->
                    if (node.id == nodeId) node.copy(isFavorite = isFavorite) else node
                })
            }
        }
    }

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        getOrCreateSession(conversationId).updateState { old ->
            update(old).also { checkFilesDelete(it, old) }
        }
        revalidateCacheWarm(conversationId)
    }

    private suspend fun updateSessionMetadata(
        conversationId: Uuid,
        update: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
    ) = withConversationSession(conversationId) { session ->
        // A history metadata edit must NOT switch the currently selected assistant.
        initializeSession(session)
        session.updateMetadata(update) { updated ->
            revalidateCacheWarm(conversationId)
            persist(updated)
            // Single-column writes advance the durable revision too.
            adoptDurableVersion(conversationId)
        }
    }

    /** 会话自己的压缩设置（档位、模板）；null 或全空 = 全部跟随全局。单列写，不受生成 / 压缩占用影响。 */
    suspend fun updateConversationCompression(
        conversationId: Uuid,
        override: me.rerere.rikkihub.data.ai.ConversationCompressionOverride?,
    ) = updateSessionMetadata(
        conversationId,
        update = { it.copy(compression = override?.takeUnless { value -> value.isEmpty }) },
        persist = { conversationRepo.updateCompression(conversationId, it.compression) },
    )

    suspend fun toggleConversationPin(conversationId: Uuid) = updateSessionMetadata(
        conversationId,
        update = { it.copy(isPinned = !it.isPinned) },
        persist = { conversationRepo.updatePinStatus(conversationId, it.isPinned) },
    )

    suspend fun moveConversationToAssistant(conversationId: Uuid, assistantId: Uuid) {
        val settings = settingsStore.settingsFlow.first()
        val newWs = settings.getAssistantById(assistantId)?.workspaceId
        val newWsRemote = isRemoteWorkspace(newWs)
        withConversationSession(conversationId) { session ->
            initializeSession(session)
            val oldWs = settings.getAssistantById(session.state.value.assistantId)?.workspaceId
            val workspaceChanged = oldWs != newWs
            val clearingCli = newWsRemote && session.state.value.cliSession != null
            if (workspaceChanged || clearingCli) {
                session.cancelJobs().forEach { it.join() }
                acpSessionManager?.closeConversation(conversationId)
            }
            session.updateMetadata(
                update = { current ->
                    applyMoveConversationToAssistant(
                        current = current,
                        targetAssistantId = assistantId,
                        workspaceChanged = workspaceChanged,
                        newWorkspaceId = newWs,
                        newWorkspaceRemote = newWsRemote,
                    )
                },
                persist = { updated ->
                    revalidateCacheWarm(conversationId)
                    conversationRepo.updateConversationAssistantAndCli(
                        conversationId = conversationId,
                        assistantId = updated.assistantId,
                        resetWorkspaceFields = workspaceChanged,
                        workspaceCwd = updated.workspaceCwd,
                        workspaceCwdScoped = updated.workspaceCwdScoped,
                        cliSession = updated.cliSession,
                        updateCliSession = workspaceChanged || clearingCli,
                    )
                    adoptDurableVersion(conversationId)
                },
            )
        }
    }

    /**
     * 还没落库的新会话跟随抽屉 / 侧边栏里选中的文件夹，首次落库时一并写入；
     * 已经落库的会话不受影响，移动走 [moveConversationToFolder]。
     * 判断和修改都在持久化锁内，不会和首次落库交错。
     */
    suspend fun updateDraftConversationFolder(conversationId: Uuid, folderId: Uuid?) {
        val folder = folderId?.let { folderRepository.getFolderById(it) }
        withConversationSession(conversationId) { session ->
            initializeSession(session)
            session.withPersistence {
                if (conversationRepo.existsConversationById(conversationId)) return@withPersistence
                session.updateState { latest ->
                    // 文件夹属于助手：已被删除或不属于会话的助手时不归入
                    val target = folder?.takeIf { it.assistantId == latest.assistantId }?.id
                    if (latest.folderId == target) latest else latest.copy(folderId = target)
                }
            }
        }
    }

    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) = updateSessionMetadata(
        conversationId,
        update = { it.copy(folderId = folderId) },
        persist = { conversationRepo.updateConversationFolderId(conversationId, it.folderId) },
    )

    suspend fun updateConversationInjections(
        conversationId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
        diceIds: Set<Uuid>,
    ) = updateSessionMetadata(
        conversationId,
        update = { it.copy(modeInjectionIds = modeInjectionIds, lorebookIds = lorebookIds, diceIds = diceIds) },
        persist = { conversationRepo.updateInjectionIds(conversationId, it.modeInjectionIds, it.lorebookIds, it.diceIds) },
    )

    /**
     * 改会话里的酒馆状态（作者注释、聊天变量）：先把会话载入内存，再在**最新**状态上做变换并只写这一列，
     * 消息节点不动。App 的作者注释面板走会话页自己的保存，网页端走这里（会话没人开着时内存状态会被回收，只改内存就丢了）。
     */
    suspend fun updateTavernMetadata(
        conversationId: Uuid,
        transform: (kotlinx.serialization.json.JsonObject) -> kotlinx.serialization.json.JsonObject,
    ) = updateSessionMetadata(
        conversationId,
        update = { it.copy(tavernMetadata = transform(it.tavernMetadata)) },
        persist = { conversationRepo.updateTavernMetadata(conversationId, it.tavernMetadata) },
    )

    /** Web merge-patch: only touched columns are saved; streamed nodes are never rewritten. */
    suspend fun updateConversationMetadata(
        conversationId: Uuid,
        patch: me.rerere.rikkihub.web.dto.ConversationMetadataPatch,
    ) = updateSessionMetadata(
        conversationId,
        update = {
            it.copy(
                title = if (patch.patchedTitle) patch.title.orEmpty() else it.title,
                customSystemPrompt = if (patch.patchedCustomSystemPrompt) patch.customSystemPrompt else it.customSystemPrompt,
                workspaceCwd = if (patch.patchedWorkspaceCwd) patch.workspaceCwd else it.workspaceCwd,
                workspaceCwdScoped = patch.workspaceCwdScoped ?: it.workspaceCwdScoped,
            )
        },
        persist = {
            if (patch.patchedTitle) conversationRepo.updateTitle(conversationId, it.title)
            if (patch.patchedCustomSystemPrompt) conversationRepo.updateCustomSystemPrompt(conversationId, it.customSystemPrompt)
            if (patch.patchedWorkspaceCwd) conversationRepo.updateWorkspaceCwd(conversationId, it.workspaceCwd)
            if (patch.workspaceCwdScoped != null) conversationRepo.updateWorkspaceCwdScoped(conversationId, it.workspaceCwdScoped)
        },
    )

    /**
     * Typed ordinary-conversation command channel. Management writes enter
     * conversations ONLY here: full initialization → session persistence lock → BUSY and
     * version check → target built from the latest in-memory state → one Room transaction
     * (row CAS + nodes + FTS + retention + receipt) → memory adopts the durable result.
     *
     * A replay of an already committed [operationId] returns the durable version without
     * re-applying. Reserved/creator assistants are never valid targets.
     */
    suspend fun applyConversationCommand(
        conversationId: Uuid,
        expected: ConversationVersion?,
        operationId: String,
        command: ConversationMutationCommand,
        hostIds: ConversationHostIds,
    ): ConversationVersion {
        require(operationId.isNotBlank() && operationId.length <= 512)
        conversationRepo.operationReceipt(operationId)?.let {
            return conversationRepo.currentVersion(conversationId)
                ?: throw MutationConflictException("conversation $conversationId disappeared after commit")
        }
        val settings = settingsStore.settingsSnapshot()
        val registry = me.rerere.rikkihub.data.creator.definition.AssistantRegistry()
        val ordinary = settings.assistants.map { it.id }
            .filterNot { me.rerere.rikkihub.data.creator.definition.AssistantRegistry.isReservedAssistantId(it) }
            .toSet()
        suspend fun context(targetAssistant: Uuid?, folder: String?): ConversationCommandContext {
            val folderIds = folder?.let(Uuid::parse)?.let { id ->
                folderRepository.getFolderById(id)?.takeIf { targetAssistant == null || it.assistantId == targetAssistant }
                    ?.let { setOf(it.id) }
            }.orEmpty()
            return ConversationCommandContext(ordinary, folderIds,
                settings.promptLibraryIds(), settings.lorebooks.map { it.id }.toSet(),
                diceIds = settings.dice.map { it.id }.toSet(),
                characterIds = characterRepository?.summaries()?.map { it.id }?.toSet().orEmpty())
        }
        return when (command) {
            is ConversationMutationCommand.CreateOrdinaryConversation -> {
                require(expected == null)
                require(hostIds.conversationId == conversationId.toString())
                if (conversationRepo.currentVersion(conversationId) != null)
                    throw MutationConflictException("conversation $conversationId already exists")
                val created = ConversationCommandApplier.create(command, hostIds,
                    context(Uuid.parse(command.assistantId), command.folderId))
                registry.requireOrdinaryAssistantId(created.assistantId)
                withConversationSession(conversationId) { session ->
                    session.withPersistence {
                        val revision = conversationRepo.persistConversationCas(created, operationId)
                        val version = ConversationVersion(0, created.generation, revision)
                        session.replaceConversation(created.copy(revision = revision))
                        version
                    }
                }
            }
            ConversationMutationCommand.SoftDelete -> withConversationSession(conversationId) { session ->
                initializeSession(session)
                requireIdle(session, conversationId)
                session.withPersistence {
                    val current = session.state.value
                    requireExpected(current, expected)
                    val files = current.files.map { it.toString() }
                    val byPath = files.mapNotNull { url ->
                        me.rerere.rikkihub.data.files.extractUploadRelativePath(url)?.let { it to url }
                    }.toMap()
                    val deleted = conversationRepo.softDeleteConversation(conversationId,
                        ConversationVersion(0, current.generation, current.revision), operationId,
                        retainRelativePaths = byPath.keys.toList(), retainSourceUrls = byPath)
                    ConversationVersion(0, deleted.generation, deleted.revision)
                }
            }.also { removeSessionAfterDelete(conversationId) }
            ConversationMutationCommand.Restore -> {
                val durable = conversationRepo.currentVersion(conversationId)
                    ?: throw MutationConflictException("conversation $conversationId not found")
                if (expected != null && durable != expected)
                    throw MutationConflictException("conversation $conversationId restore baseline changed")
                val restored = conversationRepo.restoreConversation(conversationId, durable.generation, operationId)
                sessions[conversationId]?.let { session ->
                    session.withPersistence { session.replaceConversation(restored) }
                }
                ConversationVersion(0, restored.generation, restored.revision)
            }
            else -> withConversationSession(conversationId) { session ->
                initializeSession(session)
                if (conversationRepo.isDirtyConversation(conversationId))
                    throw me.rerere.rikkihub.data.mutation.ConversationDirtyException(conversationId.toString())
                requireIdle(session, conversationId)
                session.withPersistence {
                    val current = session.state.value
                    requireExpected(current, expected)
                    registry.requireOrdinaryAssistantId(current.assistantId)
                    val target = (command as? ConversationMutationCommand.PatchMetadata)?.moveToAssistantId?.let(Uuid::parse)
                        ?: current.assistantId
                    val folder = (command as? ConversationMutationCommand.PatchMetadata)?.folderId
                    val result = ConversationCommandApplier.apply(current, command, hostIds, context(target, folder))
                    val retained = conversationRepo.retentionForReleasedFiles(conversationId,
                        result.releasedFiles, "management-command")
                    val revision = conversationRepo.persistConversationCas(result.conversation, operationId, retained)
                    val committed = result.conversation.copy(revision = revision)
                    session.updateState { committed }
                    revalidateCacheWarm(conversationId)
                    ConversationVersion(0, committed.generation, revision)
                }
            }
        }
    }

    /** Management planning view: a loaded session that is not idle (null = idle or not loaded). */
    fun managementBusyReason(conversationId: Uuid): String? {
        val session = sessions[conversationId] ?: return null
        return when {
            session.isCompressing -> BUSY_REASON_COMPRESSING
            session.isGenerating -> "GENERATING"
            session.hasPendingToolApprovals() -> "PENDING_APPROVAL"
            session.submittingMessage != null -> "SUBMITTING"
            session.messageQueue.state.value.messages.isNotEmpty() -> "QUEUED_MESSAGES"
            conversationRepo.isDirtyConversation(conversationId) -> "PARTIALLY_LOADED"
            else -> null
        }
    }

    private fun requireIdle(session: ConversationSession, conversationId: Uuid, allowQueued: Boolean = false) {
        val reason = when {
            session.isCompressing -> BUSY_REASON_COMPRESSING
            session.isGenerating -> "GENERATING"
            session.hasPendingToolApprovals() -> "PENDING_APPROVAL"
            session.submittingMessage != null -> "SUBMITTING"
            !allowQueued && session.messageQueue.state.value.messages.isNotEmpty() -> "QUEUED_MESSAGES"
            else -> null
        }
        if (reason != null) throw ConversationBusyException(conversationId.toString(), listOf(reason))
        if (conversationRepo.isDirtyConversation(conversationId))
            throw me.rerere.rikkihub.data.mutation.ConversationDirtyException(conversationId.toString())
    }

    private fun requireExpected(current: Conversation, expected: ConversationVersion?) {
        requireNotNull(expected) { "Conversation commands require an expected version" }
        if (current.revision != expected.revision || current.generation != expected.generation) {
            throw MutationConflictException("conversation ${current.id} changed since the change was planned")
        }
    }

    private fun removeSessionAfterDelete(conversationId: Uuid) {
        sessions[conversationId]?.let { session ->
            session.cancelJobs()
            session.cancelTitleJob()
            if (!session.isInUse && sessions.remove(conversationId, session)) {
                session.cleanup()
                pendingApprovalSessions.update { it - session }
                _sessionsVersion.update { it + 1 }
            }
        }
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessions.values.any { it.isGenerating && it.state.value.folderId == folderId }
    }

    fun hasActiveGenerationOrCompression(): Boolean {
        return sessions.values.any { it.isGenerating || it.isCompressing }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     *
     * 先把内存中归属该文件夹的活跃 session folderId 置空，再删库：
     * 否则 clearFolder 只改了数据库，而活跃 session 内存态仍指向该文件夹，
     * 后续整对象保存会写回一个已被删除的 folder_id，导致会话在列表中悬空。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        sessions.values
            .filter { it.state.value.folderId == folderId }
            .forEach { moveConversationToFolder(it.id, null) }
        folderRepository.deleteFolder(folderId)
    }

    private fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation) {
        val session = sessions[newConversation.id]
        val queuedFiles = (session?.messageQueue?.state?.value?.messages.orEmpty() +
                listOfNotNull(session?.submittingMessage))
            .flatMap { it.parts }.localFileUrls().map { it.toUri() }
        val newFiles = newConversation.files + queuedFiles
        val oldFiles = oldConversation.files
        val deletedFiles = oldFiles.filter { file ->
            newFiles.none { it == file }
        }
        if (deletedFiles.isNotEmpty()) {
            filesManager.deleteChatFiles(deletedFiles)
            Log.w(TAG, "checkFilesDelete: $deletedFiles")
        }
    }

    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) {
        require(conversation.id == conversationId)
        persistConversationUpdate(conversationId) { conversation }
    }

    private suspend fun persistConversationUpdate(
        conversationId: Uuid,
        invalidateOverflow: Boolean = false,
        update: (Conversation) -> Conversation?,
    ) {
        val saved = withConversationSession(conversationId) { session ->
            session.withPersistence {
                val updated = synchronized(session) {
                    val next = update(session.state.value) ?: return@withPersistence false
                    val withSnapshots = next.fillModelSnapshots(settingsStore.settingsFlow.value)
                    session.replaceConversation(withSnapshots) { new, old ->
                        if (invalidateOverflow) invalidateOverflowRetryLocked(session)
                        checkFilesDelete(new, old)
                    }
                }
                persistConversationSnapshot(updated)
                revalidateCacheWarm(conversationId)
                true
            }
        }
        if (saved) dispatchNextQueuedMessage(conversationId)
    }

    /**
     * 协议失败回滚后的持久化路径，与 [saveConversation] 同一事务语义，但禁用
     * 附件引用 GC ([updateConversation] 的 checkFileRefs=false)。
     *
     * 为什么不能走带 GC 的保存：回滚把尾消息恢复为 attempt 开始前的快照，新旧
     * 状态差集中可能含半截工具 input 引用的 file:// 附件 —— 文件还在磁盘上且
     * 可能是用户上传的原件，按“旧减新”差集删除会误删文件。回滚本身已由
     * 生成方保证不新增真实附件引用，因此这里只做内存同步 + 行/节点 upsert。
     *
     * 不重新调度队列：协议失败的队列暂停与错误上报由 handleMessageComplete
     * 的 onFailure 负责；回滚持久化发生在失败任务体内，dispatch 检查即便执行
     * 也必然因当前任务仍在槽位而 no-op，这里显式不调以保持语义单一。
     */
    private suspend fun persistProtocolRollbackState(
        conversationId: Uuid,
        conversation: Conversation,
    ) {
        withConversationSession(conversationId) { session ->
            session.withPersistence {
                // No attachment GC or queue dispatch on protocol rollback.
                persistConversationSnapshot(session.replaceConversation(conversation))
            }
        }
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            try {
                val settings = settingsStore.settingsFlow.first()

                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { message.displayTextOf(it) }
                    .trim()

                if (messageText.isBlank()) return@launch

                // Set loading state for translation
                val loadingText = context.getString(R.string.translating)
                updateTranslationField(conversationId, message.id, loadingText)

                translationHandler.translateText(
                    settings = settings,
                    sourceText = messageText,
                    targetLanguage = targetLanguage
                ) { translatedText ->
                    // Update translation field in real-time
                    updateTranslationField(conversationId, message.id, translatedText)
                }.collect { /* Final translation already handled in onStreamUpdate */ }

                // Save the conversation after translation is complete
                saveConversation(conversationId, getConversationFlow(conversationId).value)
            } catch (e: Exception) {
                // Clear translation field on error
                clearTranslationField(conversationId, message.id)
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    private fun updateTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        translationText: String
    ) {
        // 流式翻译更新只改内存态，完成后由调用方 saveConversation 一次性落库
        updateConversationNodeMessage(conversationId, messageId) { msg ->
            msg.copy(translation = translationText)
        }
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        editedParts: List<UIMessagePart>,
        revokeAffectedCheckpoints: Boolean = false,
    ) {
        if (editedParts.isEmptyInputMessage()) return
        val parts = collectAttachments(editedParts)

        val currentConversation = getConversationFlow(conversationId).value
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(currentConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val isCli = currentConversation.cliSession != null
        val processedParts = importAttachmentsIntoScope(
            tavernInput.processEdit(parts, assistant, settings, activeCharacterOf(currentConversation, settings)),
            currentConversation, assistant,
        )
        persistConversationUpdate(conversationId, invalidateOverflow = true) { latest ->
            val (updatedNodes, edited) = applyEditedMessageNodes(latest.messageNodes, messageId, processedParts, isCli)
            if (!edited) return@persistConversationUpdate null
            val affected = if (revokeAffectedCheckpoints) {
                affectedCheckpointsForMessage(latest.messageNodes, messageId).mapTo(HashSet()) { it.id }
            } else emptySet()
            latest.copy(messageNodes = updatedNodes.filterNot { it.id in affected })
        }
    }

    /**
     * 重掷最新一条用户消息的骰子：按会话现在选用的骰子重新掷，结果作为这条用户消息的新分支，
     * 再像重新生成一样生成回复（后面已有回复时新回复成为另一个分支，旧回复保留）。
     * CLI 会话不留分支：和 CLI 的编辑、重新生成一样原地换成新消息，截掉后面的回复再跑一轮。
     * 会话必须空闲；重掷、建分支、生成在同一个生成任务里做完。
     */
    fun rerollDice(conversationId: Uuid, messageId: Uuid) {
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
            requireIdle(session, conversationId)
            val conversation = session.state.value
            val cli = conversation.cliSession
            val messages = conversation.currentMessages
            val index = messages.indexOfLast { it.role == MessageRole.USER && !it.isContextCheckpoint }
            val message = messages.getOrNull(index)
            require(message?.id == messageId && !message.literalInput) { "Only the latest user message can be rerolled" }
            val nodeId = conversation.getMessageNodeByMessageId(messageId)?.id
            val settings = settingsStore.settingsFlow.value
            val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
            val dice = DiceRecord.selected(assistant, settings, conversation.diceIds)
            check(dice.isNotEmpty()) { "No dice are selected for this conversation" }

            val job = launchGenerationJob(conversationId) {
                try {
                    session.discardMessageRun()
                    clearConversationErrors(conversationId)
                    session.replyMessageId.value = null
                    val model = cli?.let(::cliVirtualModel)
                        ?: settings.findModelById(assistant.chatModelId ?: settings.chatModelId) ?: Model()
                    val rolled = tavernInput.processReroll(
                        parts = message.parts,
                        dice = dice,
                        assistant = assistant,
                        settings = settings,
                        model = model,
                        conversationId = conversationId,
                        metadata = conversation.tavernMetadata,
                        history = messages.subList(0, index),
                        ownMacros = RikkihubMacros.resolvers(context, settings, model, assistant),
                        character = activeCharacterOf(conversation, settings),
                    )
                    rolled.globalVariables?.let { updated ->
                        settingsStore.update { it.copy(tavern = it.tavern.copy(globalVariables = updated)) }
                    }
                    persistConversationUpdate(conversationId, invalidateOverflow = true) { latest ->
                        val (nodes, edited) = applyEditedMessageNodes(
                            latest.messageNodes, messageId, rolled.parts, isCli = cli != null,
                            dice = DiceRecord.of(rolled.parts).orEmpty(),
                        )
                        if (!edited) return@persistConversationUpdate null
                        latest.copy(messageNodes = nodes, tavernMetadata = rolled.metadata ?: latest.tavernMetadata)
                    }
                    val updated = session.state.value
                    val nodeIndex = updated.messageNodes.indexOfFirst { it.id == nodeId }
                    val rerolled = updated.messageNodes.getOrNull(nodeIndex)?.currentMessage
                        ?.takeIf { it.id != messageId }
                        ?: return@launchGenerationJob
                    if (cli != null) {
                        saveConversation(conversationId, updated.copy(messageNodes = updated.messageNodes.subList(0, nodeIndex + 1)))
                        handleCliMessageComplete(conversationId)
                    } else {
                        regenerateAfterUserMessage(conversationId, updated, rerolled)
                    }
                    _generationDoneFlow.emit(conversationId)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    session.messageQueue.pause()
                    addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
                }
            }
            session.setJob(job)
        }
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            throw NotFoundException("Message not found")
        }

        val copiedNodes = currentConversation.messageNodes
            .subList(0, targetNodeIndex + 1)
            .map { node ->
                node.copy(
                    id = Uuid.random(),
                    messages = node.messages.map { message ->
                        message.copy(
                            parts = message.parts.map { part ->
                                part.copyWithForkedFileUrl()
                            }
                        )
                    }
                )
            }

        val existingTitles = conversationRepo.getConversationTitlesOfAssistant(currentConversation.assistantId)
        val settings = settingsStore.settingsFlow.first()
        val forkRemote = isRemoteWorkspace(settings.getAssistantById(currentConversation.assistantId)?.workspaceId)
        val forkConversation = createForkConversation(
            currentConversation,
            copiedNodes,
            existingTitles,
            remoteWorkspace = forkRemote,
        )

        saveConversation(forkConversation.id, forkConversation)
        // 复制过来的轮次由原对话负责整理
        memoryConsolidationScheduler.onConversationForked(forkConversation)
        return forkConversation
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        val session = getOrCreateSession(conversationId)
        val switched = session.withPersistence {
            val targetNode = session.state.value.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw NotFoundException("Message node not found")
            if (selectIndex !in targetNode.messages.indices) throw BadRequestException("Invalid selectIndex")
            if (targetNode.selectIndex == selectIndex) return@withPersistence false
            // 先使恢复目标失效，避免分支写入期间安装续写。
            synchronized(session) { invalidateOverflowRetryLocked(session) }
            conversationRepo.updateNodeSelectIndex(conversationId, nodeId, selectIndex)
            session.updateState { conversation ->
                conversation.copy(
                    messageNodes = conversation.messageNodes.map { node ->
                        if (node.id == nodeId) node.copy(selectIndex = selectIndex) else node
                    }
                )
            }
            true
        }
        if (!switched) return
        // claudelife：切换分支 → 旧基线不再适用即停止保活。
        revalidateCacheWarm(conversationId)

        // 惰性复核：切到的分支可能带着失联 CLI 残卡或 gate 事件后未修的 pending。
        scheduleStaleCliCleanup(conversationId)
        scheduleWorkspacePendingRepair(conversationId, "message node selected")

        // 切换分支可能解除工具审批阻塞，重新检查队列。
        dispatchNextQueuedMessage(conversationId)
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
        revokeAffectedCheckpoints: Boolean = false,
    ) {
        persistConversationUpdate(conversationId, invalidateOverflow = true) { latest ->
            val updated = buildConversationAfterMessageDelete(latest, messageId)
            if (updated == null) {
                if (failIfMissing) throw NotFoundException("Message not found")
                return@persistConversationUpdate null
            }
            if (!revokeAffectedCheckpoints) return@persistConversationUpdate updated
            val affected = affectedCheckpointsForMessage(latest.messageNodes, messageId).mapTo(HashSet()) { it.id }
            updated.copy(messageNodes = updated.messageNodes.filterNot { it.id in affected })
        }
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
        revokeAffectedCheckpoints: Boolean = false,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false, revokeAffectedCheckpoints = revokeAffectedCheckpoints)
    }

    private fun buildConversationAfterMessageDelete(
        conversation: Conversation,
        messageId: Uuid,
    ): Conversation? {
        val targetNodeIndex = conversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            return null
        }

        val updatedNodes = conversation.messageNodes.mapIndexedNotNull { index, node ->
            if (index != targetNodeIndex) {
                return@mapIndexedNotNull node
            }

            val nextMessages = node.messages.filterNot { it.id == messageId }
            if (nextMessages.isEmpty()) {
                return@mapIndexedNotNull null
            }

            val nextSelectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex)
            node.copy(
                messages = nextMessages,
                selectIndex = nextSelectIndex,
            )
        }

        return conversation.copy(messageNodes = updatedNodes)
    }

    private fun UIMessagePart.copyWithForkedFileUrl(): UIMessagePart {
        fun copyLocalFileIfNeeded(url: String): String {
            if (!url.startsWith("file:")) return url
            val copied = filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()
            return copied?.toString() ?: url
        }

        return when (this) {
            is UIMessagePart.Image -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Document -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Video -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Audio -> copy(url = copyLocalFileIfNeeded(url))
            else -> this
        }
    }

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        updateConversationNodeMessage(conversationId, messageId) { msg ->
            msg.copy(translation = null)
        }
    }

    /** 只更新包含 [messageId] 的那个节点，逐 chunk 调用不跑附件引用检查。 */
    private fun updateConversationNodeMessage(
        conversationId: Uuid,
        messageId: Uuid,
        transform: (UIMessage) -> UIMessage,
    ) {
        val session = getOrCreateSession(conversationId)
        session.updateState { conversation ->
            conversation.copy(
                messageNodes = conversation.messageNodes.map { node ->
                    if (node.messages.any { it.id == messageId }) {
                        node.copy(
                            messages = node.messages.map { msg ->
                                if (msg.id == messageId) transform(msg) else msg
                            }
                        )
                    } else {
                        node
                    }
                }
            )
        }
    }

    // ---- 去八股 ----

    /** 正在等 AI 精修结果的消息。 */
    val qubaguRefining: StateFlow<Set<Uuid>> get() = _qubaguRefining
    private val _qubaguRefining = MutableStateFlow<Set<Uuid>>(emptySet())

    /**
     * 改动清单里的应用 / 撤销：[part] 是文字段在消息 parts 里的下标，[edit] 是那一段记录里的第几条；
     * 两个都为 null = 这条消息的全部改动。
     */
    suspend fun setQubaguApplied(conversationId: Uuid, messageId: Uuid, part: Int?, edit: Int?, applied: Boolean) {
        updateConversationNodeMessage(conversationId, messageId) { message ->
            message.copy(parts = message.parts.mapIndexed { index, it ->
                if (it !is UIMessagePart.Text || (part != null && part != index)) it
                else it.withQubagu { _, record -> if (edit == null) record.withAllApplied(applied) else record.withApplied(edit, applied) }
            })
        }
        saveConversation(conversationId, getConversationFlow(conversationId).value)
    }

    /**
     * 手动给一条回复去八股（助手没开开关、或是以前的消息也可以）：按现在的规则重新找一遍，
     * 已有的记录先还原成原文。返回找到了几处。
     */
    suspend fun cleanMessageWithQubagu(conversationId: Uuid, messageId: Uuid): Int {
        val conversation = getConversationFlow(conversationId).value
        val messages = conversation.currentMessages
        val position = messages.indexOfFirst { it.id == messageId }
        val message = messages.getOrNull(position)?.takeIf { it.role == MessageRole.ASSISTANT } ?: return 0
        val config = settingsStore.settingsFlow.first().qubagu
        val recent = messages.take(position).filter { it.role == MessageRole.ASSISTANT }
            .takeLast(QubaguOutputTransformer.RECENT_REPLIES).joinToString("\n") { it.toText() }
        var found = 0
        val parts = message.parts.map { part ->
            if (part !is UIMessagePart.Text || part.text.isBlank()) return@map part
            val original = QubaguRecord.of(part)?.original(part.text) ?: part.text
            val record = qubagu.clean(original.stripMessageTitle(), config, recent)
            found += record.edits.size
            part.withQubaguRecord(original, record)
        }
        updateConversationNodeMessage(conversationId, messageId) { it.copy(parts = parts) }
        saveConversation(conversationId, getConversationFlow(conversationId).value)
        return found
    }

    /**
     * 让模型重写这条回复里命中套话的句子，结果并进改动记录。同一条消息同时只跑一次（重复调用直接返回）。
     * 没有可精修的句子、没有模型、模型没给出能用的改写时抛 [QubaguRefineException]。
     */
    suspend fun refineMessageWithQubagu(conversationId: Uuid, messageId: Uuid) {
        var claimed = false
        _qubaguRefining.update { current -> (current + messageId).also { claimed = messageId !in current } }
        if (!claimed) return
        try {
            val settings = settingsStore.settingsFlow.first()
            val conversation = getConversationFlow(conversationId).value
            val message = conversation.currentMessages.firstOrNull { it.id == messageId }
                ?: throw QubaguRefineException(QubaguRefineException.Reason.NOTHING_TO_REFINE)
            val assistant = settings.getAssistantById(conversation.assistantId)
            val fallback = settings.findModelById(assistant?.chatModelId ?: settings.chatModelId)
            var failure: QubaguRefineException? = null
            val refined = message.parts.mapIndexed { index, part ->
                val text = part as? UIMessagePart.Text ?: return@mapIndexed null
                val record = QubaguRecord.of(text) ?: return@mapIndexed null
                val original = record.original(text.text) ?: return@mapIndexed null
                try {
                    index to qubaguRefiner.refine(original, record, settings, fallback, assistant?.id, conversationId)
                } catch (e: QubaguRefineException) {
                    failure = e
                    null
                }
            }.filterNotNull().toMap()
            if (refined.isEmpty()) throw failure ?: QubaguRefineException(QubaguRefineException.Reason.NOTHING_TO_REFINE)
            // 等模型的这段时间里消息可能被改过：只在没变的段上落结果
            updateConversationNodeMessage(conversationId, messageId) { current ->
                current.copy(parts = current.parts.mapIndexed { index, part ->
                    val next = refined[index]
                    if (next == null || part !is UIMessagePart.Text || part != message.parts.getOrNull(index)) part
                    else part.withQubagu { _, _ -> next }
                })
            }
            saveConversation(conversationId, getConversationFlow(conversationId).value)
        } finally {
            _qubaguRefining.update { it - messageId }
        }
    }

    /** App 改动清单里的「AI 精修」：后台跑，出错记到会话的错误列表里。 */
    fun launchQubaguRefine(conversationId: Uuid, messageId: Uuid) {
        appScope.launch(Dispatchers.IO) {
            try {
                refineMessageWithQubagu(conversationId, messageId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val shown = when ((e as? QubaguRefineException)?.reason) {
                    QubaguRefineException.Reason.NO_MODEL -> IllegalStateException(context.getString(R.string.qubagu_refine_no_model))
                    QubaguRefineException.Reason.NOTHING_TO_REFINE -> IllegalStateException(context.getString(R.string.qubagu_refine_nothing))
                    QubaguRefineException.Reason.NO_REWRITES -> IllegalStateException(context.getString(R.string.qubagu_refine_no_rewrites))
                    null -> e
                }
                addError(shown, conversationId, title = context.getString(R.string.qubagu_refine_error_title))
            }
        }
    }

    // 停止当前会话生成任务（不清理会话缓存）
    suspend fun stopGeneration(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        val jobs = synchronized(session) {
            session.messageQueue.pause()
            session.discardMessageRun()
            session.cancelJobs()
        }
        if (jobs.isEmpty()) return
        jobs.forEach { it.join() }
        finishStaleCliTools(conversationId)
        finishInterruptedPendingTools(conversationId)
    }
}

/**
 * 当前分支最后一条消息是一批还在等审批（或审批完待恢复）的工具调用时返回它的 id。
 *
 * 同一批里有调用需要审批时，免审批的调用不先执行，审批之后整批一起执行；这期间它们
 * 未执行、状态仍是 Auto，清理「未执行且不可恢复」的调用时不能把它们当成中断残留。
 */
internal fun awaitingToolBatchMessageId(currentMessages: List<UIMessage>): Uuid? {
    val last = currentMessages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return null
    val awaiting = last.getTools().any { tool ->
        !tool.isExecuted && tool.startedAt == null && (tool.isPending || tool.canResumeUnexecuted())
    }
    return if (awaiting) last.id else null
}

/**
 * 单调合并：防止后到达的旧预览帧擦除已经同步落盘的 `startedAt`、`codemode_run_id` 与 `codemode_approval_grant`。
 */
internal fun preserveMonotonicToolCheckpoints(
    existing: List<UIMessage>,
    incoming: List<UIMessage>,
): List<UIMessage> {
    if (existing.isEmpty() || incoming.isEmpty()) return incoming
    val existingById = existing.associateBy { it.id }
    return incoming.map { msg ->
        val prev = existingById[msg.id] ?: return@map msg
        var changed = false
        val mergedParts = msg.parts.mapIndexed { idx, part ->
            val prevTool = prev.parts.getOrNull(idx) as? UIMessagePart.Tool
            if (part is UIMessagePart.Tool && prevTool != null && prevTool.toolCallId == part.toolCallId) {
                var next = part
                if (next.startedAt == null && prevTool.startedAt != null) {
                    next = next.copy(startedAt = prevTool.startedAt)
                    changed = true
                }
                val prevMeta = prevTool.metadata
                if (prevMeta != null) {
                    val curMeta = next.metadata.orEmpty()
                    val preservedKeys = buildMap {
                        listOf("codemode_run_id", "codemode_approval_grant").forEach { key ->
                            if (key !in curMeta && key in prevMeta) {
                                put(key, prevMeta[key]!!)
                            }
                        }
                    }
                    if (preservedKeys.isNotEmpty()) {
                        next = next.copy(metadata = JsonObject(curMeta + preservedKeys))
                        changed = true
                    }
                }
                next
            } else {
                part
            }
        }
        if (changed) msg.copy(parts = mergedParts) else msg
    }
}

/**
 * 取消原因链里是否含 gate 政策取消（[WorkspacePolicyCancellationException]）。
 * gate 取消在册 victim 操作时给 job 的 cancellation cause 是该类型；穿透到
 * 生成 job 的完成 cause 后仍可在 cause 链上识别（有界遍历防环）。
 */
private fun Throwable.isWorkspacePolicyCancellation(): Boolean =
    generateSequence(this) { it.cause }
        .take(8)
        .any { it is WorkspacePolicyCancellationException }

internal sealed interface PendingCliOverride {
    data class Enabled(val session: ConversationCliSession) : PendingCliOverride
    data object Disabled : PendingCliOverride
}

internal fun cliVirtualModel(cli: ConversationCliSession, contextTokens: Int = 200_000): Model =
    Model(
        modelId = cli.modelId?.takeIf { it.isNotBlank() } ?: cli.agentId,
        displayName = cli.modelId?.takeIf { it.isNotBlank() } ?: cli.agentId,
        contextLength = contextTokens.coerceAtLeast(1),
    )

internal suspend fun applyCliChoices(acp: AcpSession, cli: ConversationCliSession) {
    if (acp.runtime.value.configOptions.isNotEmpty()) {
        val explicitModelId = cli.modelId?.takeIf { it.isNotBlank() }
        val explicitModeId = cli.modeId?.takeIf { it.isNotBlank() }
        for ((id, value) in cli.configValues) {
            val runtime = acp.runtime.value
            val option = runtime.configOptions.firstOrNull { it.id == id } ?: continue
            if (explicitModelId != null && option.category == "model") continue
            if (explicitModeId != null && option.category == "mode") continue
            if (option.currentValue != value && option.options.any { it.id == value }) {
                try {
                    acp.setConfigOption(id, value)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
        }
        if (explicitModelId != null) {
            val runtime = acp.runtime.value
            val modelOpt = runtime.configOptions.firstOrNull { it.category == "model" }
            if (modelOpt != null && modelOpt.currentValue != explicitModelId && modelOpt.options.any { it.id == explicitModelId }) {
                try {
                    acp.setConfigOption(modelOpt.id, explicitModelId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
        }
        if (explicitModeId != null) {
            val runtime = acp.runtime.value
            val modeOpt = runtime.configOptions.firstOrNull { it.category == "mode" }
            if (modeOpt != null && modeOpt.currentValue != explicitModeId && modeOpt.options.any { it.id == explicitModeId }) {
                try {
                    acp.setConfigOption(modeOpt.id, explicitModeId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
        }
        return
    }
    cli.modelId?.takeIf { it.isNotBlank() }?.let { desired ->
        val runtime = acp.runtime.value
        if (desired != runtime.currentModelId && runtime.models.any { it.id == desired }) {
            try {
                acp.setModel(desired)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }
    cli.modeId?.takeIf { it.isNotBlank() }?.let { desired ->
        val runtime = acp.runtime.value
        if (desired != runtime.currentModeId && runtime.modes.any { it.id == desired }) {
            try {
                acp.setMode(desired)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }
}

internal fun resolveInitialCliSession(
    hasCharacter: Boolean = false,
    override: PendingCliOverride?,
    assistant: Assistant,
    remoteWorkspace: Boolean = false,
    sharedCliAvailable: Boolean = false,
    defaultPermissionMode: CliPermissionMode = CliPermissionMode.ASK,
    agentDefaults: List<me.rerere.rikkihub.data.cli.CliAgentDefaultConfig> = emptyList(),
): ConversationCliSession? {
    if (remoteWorkspace) return null
    return when (override) {
        is PendingCliOverride.Enabled -> override.session
        PendingCliOverride.Disabled -> null
        null -> assistant.defaultCliAgentId?.takeIf { assistant.workspaceId != null || sharedCliAvailable }?.let {
            val usesShared = assistant.workspaceId == null
            CliAgent.initialSession(
                agentId = it,
                defaultPermissionMode = defaultPermissionMode,
                assistantPermissionMode = assistant.defaultCliPermissionMode,
                agentDefaults = agentDefaults,
                usesSharedWorkspace = usesShared,
            )
        }
    }
}

internal fun applyMoveConversationToAssistant(
    current: Conversation,
    targetAssistantId: Uuid,
    workspaceChanged: Boolean,
    newWorkspaceId: Uuid?,
    newWorkspaceRemote: Boolean = false,
): Conversation {
    val moved = current.copy(assistantId = targetAssistantId, folderId = null)
    if (!workspaceChanged) {
        return if (newWorkspaceRemote) moved.copy(cliSession = null) else moved
    }
    return moved.copy(
        workspaceCwd = null,
        workspaceCwdScoped = true,
        cliSession = if (newWorkspaceId == null || newWorkspaceRemote) null else current.cliSession?.reset(),
    )
}

internal fun applyEditedMessageNodes(
    nodes: List<MessageNode>,
    messageId: Uuid,
    processedParts: List<UIMessagePart>,
    isCli: Boolean,
    /** 重掷给的新掷骰结果；null = 编辑：不信客户端带来的记录，挂回原消息发送时的结果。 */
    dice: List<DiceResult>? = null,
): Pair<List<MessageNode>, Boolean> {
    var edited = false
    val updated = nodes.map { node ->
        val original = node.messages.firstOrNull { it.id == messageId } ?: return@map node
        edited = true
        val safeParts = sanitizeEditedCodemodeParts(original.parts, processedParts).let { parts ->
            // 掷骰结果只由服务端写：编辑保留发送时的结果，客户端带来的一律丢掉
            val record = dice ?: DiceRecord.of(original)
            if (record == null) DiceRecord.strip(parts) else DiceRecord.attach(parts, record)
        }
        if (original.isContextCheckpoint) {
            // 摘要原地改写：新建分支会丢掉检查点标记，删除摘要时还会露出旧版本
            return@map node.copy(
                messages = node.messages.map { message ->
                    if (message.id == messageId) message.copy(parts = safeParts) else message
                }
            )
        }
        if (isCli) {
            // CLI 会话原地单版本覆盖，不建分支且必须换新 id 让 CliPrompts.fingerprint 感知编辑
            return@map node.copy(
                messages = listOf(
                    UIMessage(
                        id = Uuid.random(),
                        role = node.role,
                        parts = safeParts,
                        createdAt = original.createdAt,
                        modelId = original.modelId,
                        modelSnapshot = original.modelSnapshot,
                    )
                ),
                selectIndex = 0,
            )
        }
        node.copy(
            messages = node.messages + UIMessage(
                role = node.role,
                parts = safeParts,
                // 编辑的是原消息的内容，来源仍是生成它的模型
                modelId = original.modelId,
                modelSnapshot = original.modelSnapshot,
            ),
            selectIndex = node.messages.size,
        )
    }
    return updated to edited
}

/** 保护服务端所有权：编辑消息绝不允许客户端伪造/篡改 `codemode_approval_grant`、`codemode_store_writes`、`codemode_pending_snapshot` 或擅自提升 `Pending` 审批态。 */
private fun sanitizeEditedCodemodeParts(
    originalParts: List<UIMessagePart>,
    incomingParts: List<UIMessagePart>,
): List<UIMessagePart> {
    val uniqueOrigToolsById = originalParts.filterIsInstance<UIMessagePart.Tool>()
        .filter { it.toolCallId.isNotBlank() }
        .groupBy { it.toolCallId }
        .mapValues { (_, list) -> list.singleOrNull() }
    return incomingParts.mapIndexed { idx, part ->
        if (part !is UIMessagePart.Tool) return@mapIndexed part
        val meta = part.metadata
        val origAtIdx = (originalParts.getOrNull(idx) as? UIMessagePart.Tool)
            ?.takeIf { it.toolCallId == part.toolCallId }
        val origTool = origAtIdx ?: uniqueOrigToolsById[part.toolCallId]
        val origMeta = origTool?.metadata
        // Never let a client edit elevate a Pending tool's approvalState out of Pending
        val safeApprovalState = if (origTool?.approvalState is ToolApprovalState.Pending &&
            part.approvalState !is ToolApprovalState.Pending
        ) {
            origTool.approvalState
        } else {
            part.approvalState
        }
        val unchangedTool = origTool != null &&
            origTool.toolName == part.toolName &&
            origTool.input == part.input &&
            origTool.approvalState == safeApprovalState
        val origStoreWrites = origMeta?.get("codemode_store_writes")
        val origGrant = if (unchangedTool) origMeta?.get("codemode_approval_grant") else null
        val origPendingSnap = if (unchangedTool) origMeta?.get("codemode_pending_snapshot") else null
        if (meta == null && origStoreWrites == null && origGrant == null && origPendingSnap == null &&
            safeApprovalState == part.approvalState
        ) {
            return@mapIndexed part
        }
        val cleaned = (meta?.toMutableMap() ?: mutableMapOf()).apply {
            remove("codemode_approval_grant")
            remove("codemode_store_writes")
            remove("codemode_pending_snapshot")
            if (origStoreWrites != null) put("codemode_store_writes", origStoreWrites)
            if (origGrant != null) put("codemode_approval_grant", origGrant)
            if (origPendingSnap != null) put("codemode_pending_snapshot", origPendingSnap)
        }
        val nextMeta = if (cleaned.isEmpty()) null else JsonObject(cleaned)
        if (nextMeta == meta && safeApprovalState == part.approvalState) {
            part
        } else {
            part.copy(approvalState = safeApprovalState, metadata = nextMeta)
        }
    }
}

internal fun cliTextBlock(text: String) = buildJsonObject {
    put("type", "text")
    put("text", text)
}

/** A prompt over one of the agent's caps, sizes in UTF-8 bytes. */
internal sealed interface CliPromptOverCap {
    val bytes: Int
    val cap: Int

    /** The system prompt and this prompt together are over [CliAgent.maxTurnBytes]: the turn would fail. */
    data class Turn(override val bytes: Int, override val cap: Int) : CliPromptOverCap

    /** This prompt is over [CliAgent.maxMessageBytes]: the agent would cut it. */
    data class Message(override val bytes: Int, override val cap: Int) : CliPromptOverCap
}

/** Whether [blocks] (agy joins them into one message) are over a cap, given the [systemPrompt] the session carries. */
internal fun cliPromptOverCap(agent: CliAgent, systemPrompt: String, blocks: List<JsonObject>): CliPromptOverCap? {
    val message = blocks.sumOf { (it["text"] as? JsonPrimitive)?.content?.toByteArray()?.size ?: 0 }
    val turn = message + systemPrompt.toByteArray().size
    agent.maxTurnBytes?.let { cap -> if (turn > cap) return CliPromptOverCap.Turn(turn, cap) }
    agent.maxMessageBytes?.let { cap -> if (message > cap) return CliPromptOverCap.Message(message, cap) }
    return null
}

/** A CLI reply with nothing in it: no text, thinking, tool call or file. */
internal fun isSilentCliReply(reply: UIMessage): Boolean = reply.parts.all { part ->
    when (part) {
        is UIMessagePart.Text -> part.text.isBlank()
        is UIMessagePart.Reasoning -> part.reasoning.isBlank()
        else -> false
    }
}

/**
 * A text block that goes before the user's words: agy joins the blocks of a prompt end to end, so each
 * of these ends with a blank line to keep the next block from running on in the same line.
 */
internal fun cliContextBlock(text: String) = cliTextBlock(text.trimEnd() + "\n\n")

/** `/builtin_skills` is bound together with `/skills` (see `WorkspaceManager`), so a CLI prompt can point at packaged skills. */
private fun Set<String>.withBuiltinSkillsMount(): Set<String> = if ("/skills" in this) this + "/builtin_skills" else this

/** The user's message as ACP content: text, images when the agent takes them, other files by workspace path or bounded inline text. */
internal suspend fun cliPromptBlocks(
    message: UIMessage,
    images: Boolean,
    filesScope: String? = null,
    exposeUpload: Boolean = false,
    allowedImageDirs: List<File> = emptyList(),
    readDocumentText: suspend (UIMessagePart.Document) -> String = ::readBoundedDocumentText,
): List<JsonObject> = message.parts.flatMap { part ->
    when (part) {
        is UIMessagePart.Text -> listOfNotNull(part.text.takeIf { it.isNotBlank() }?.let(::cliTextBlock))
        is UIMessagePart.Image -> {
            val guestPath = resolveCliGuestPath(part, filesScope, exposeUpload)
            val imageBlock = if (images) {
                resolveSafeLocalFile(part.url, allowedImageDirs)
                    ?.encodeLocalImageBase64()
                    ?.getOrNull()
                    ?.let { encoded ->
                        buildJsonObject {
                            put("type", "image")
                            put("mimeType", encoded.mimeType)
                            put("data", encoded.base64)
                        }
                    }
            } else {
                null
            }
            if (imageBlock != null) {
                if (guestPath != null) listOf(imageBlock, cliTextBlock("[Image at $guestPath]")) else listOf(imageBlock)
            } else {
                val fallback = if (guestPath != null) {
                    "[Image at $guestPath]"
                } else {
                    val fileName = part.url.substringAfterLast('/').substringBefore('?').ifBlank { "image" }
                    "[Image: $fileName]"
                }
                listOf(cliTextBlock(fallback))
            }
        }
        is UIMessagePart.Document -> {
            val guestPath = resolveCliGuestPath(part, filesScope, exposeUpload)
            if (guestPath != null) {
                listOf(cliTextBlock("[File: ${part.fileName} at $guestPath]"))
            } else {
                val text = try {
                    readDocumentText(part)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (text != null) {
                    listOf(cliTextBlock("<UploadFile name=\"${part.fileName}\">\n```\n$text\n```\n</UploadFile>"))
                } else {
                    listOf(cliTextBlock("[File: ${part.fileName}]"))
                }
            }
        }
        is UIMessagePart.Video -> resolveCliGuestPath(part, filesScope, exposeUpload)?.let { guestPath ->
            listOf(cliTextBlock("[Video: ${guestPath.substringAfterLast('/')} at $guestPath]"))
        }.orEmpty()
        is UIMessagePart.Audio -> resolveCliGuestPath(part, filesScope, exposeUpload)?.let { guestPath ->
            listOf(cliTextBlock("[Audio: ${guestPath.substringAfterLast('/')} at $guestPath]"))
        }.orEmpty()
        else -> emptyList()
    }
}

internal fun Conversation.hasStaleCliState(): Boolean =
    messageNodes.any { node ->
        node.messages.any { message ->
            var hasAcpTool = false
            var hasOpenReasoning = false
            for (part in message.parts) {
                if (part is UIMessagePart.Tool && AcpParts.isAcpTool(part)) {
                    if (!part.isExecuted) return@any true
                    hasAcpTool = true
                } else if (part is UIMessagePart.Reasoning && part.finishedAt == null) {
                    hasOpenReasoning = true
                }
            }
            hasOpenReasoning && (cliSession != null || hasAcpTool)
        }
    }

internal fun Conversation.finishStaleCliState(
    interruptedReason: String,
    now: kotlin.time.Instant = Clock.System.now(),
): Conversation {
    var anyChanged = false
    val nodes = messageNodes.map { node ->
        var nodeChanged = false
        val messages = node.messages.map { message ->
            val closeReasoning = cliSession != null ||
                message.parts.any { it is UIMessagePart.Tool && AcpParts.isAcpTool(it) }
            val updated = AcpParts.finishInterrupted(
                message = message,
                reason = interruptedReason,
                now = now,
                closeOpenReasoning = closeReasoning,
            )
            if (updated !== message) nodeChanged = true
            updated
        }
        if (nodeChanged) {
            anyChanged = true
            node.copy(messages = messages)
        } else {
            node
        }
    }
    return if (anyChanged) copy(messageNodes = nodes) else this
}

internal fun classifyGenerationStopReason(
    endReason: GenerationChunk.GenerationEnd.Reason,
    lastStepFinishReason: String?,
): MessageStopReason? = when (endReason) {
    GenerationChunk.GenerationEnd.Reason.STEP_LIMIT -> MessageStopReason.STEP_LIMIT
    GenerationChunk.GenerationEnd.Reason.COMPLETED -> classifyProviderFinishReason(lastStepFinishReason)
    GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL -> null
}

internal fun classifyCliStopReason(stopReason: String?): MessageStopReason? =
    when (stopReason?.trim()?.lowercase()) {
        "max_tokens" -> MessageStopReason.MAX_TOKENS
        "max_turn_requests" -> MessageStopReason.STEP_LIMIT
        "refusal" -> MessageStopReason.CONTENT_FILTER
        else -> null
    }

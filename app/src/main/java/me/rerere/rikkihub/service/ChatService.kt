package me.rerere.rikkihub.service

import me.rerere.rikkihub.data.projects.DeliveryState
import me.rerere.rikkihub.data.projects.ProjectMember
import me.rerere.rikkihub.data.projects.ProjectStore
import me.rerere.rikkihub.data.projects.projectAccess
import me.rerere.rikkihub.data.projects.ProjectTurn
import me.rerere.rikkihub.data.projects.withoutOldProjectCalls
import me.rerere.rikkihub.data.projects.withoutProjectHistory

import me.rerere.rikkihub.data.siwc.SiwcPermit
import me.rerere.rikkihub.data.siwc.SiwcProvider
import me.rerere.rikkihub.data.datastore.DEFAULT_SIWC_PROVIDER_ID
import me.rerere.ai.ui.CodemodeApprovalGrant
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.canResumeUnexecuted
import me.rerere.ai.ui.extractMessageTitle
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeToolRunner
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.common.prompt.PromptTexts
import me.rerere.ai.provider.providers.deepseek.willInjectDeepSeekNativeTitle
import me.rerere.rikkihub.data.ai.executeDeepSeekNativeTitle
import me.rerere.rikkihub.data.ai.fallbackTruncatedTitle
import me.rerere.rikkihub.data.ai.resolveDeepSeekTitleSource
import me.rerere.rikkihub.data.ai.selectCliTitleMessages
import me.rerere.rikkihub.data.ai.selectMessagesForDeepSeekTitle
import me.rerere.rikkihub.data.ai.truncateByCodePoints
import me.rerere.rikkihub.data.ai.wrapOrSelf
import me.rerere.rikkihub.data.ai.UsageTag
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.codex.CodexProvider
import me.rerere.rikkihub.data.codex.previewModel
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.codex.CodexSelectionError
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
import kotlinx.coroutines.flow.catch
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.delay
import me.rerere.ai.core.InputSchema
import me.rerere.rikkihub.data.ai.tavern.ProcessedInput
import me.rerere.rikkihub.data.ai.tools.isBuiltinParallel
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.FREEHAND_AGY_UNAVAILABLE
import me.rerere.rikkihub.data.cli.FreehandCommandGate
import me.rerere.rikkihub.data.cli.FreehandPrompt
import me.rerere.rikkihub.data.cli.AcpPermissionOption
import me.rerere.rikkihub.data.workspace.workspacePath
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.rikkihub.data.cli.AcpException
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AgySpecialistCalls
import me.rerere.rikkihub.data.cli.BridgeTool
import me.rerere.rikkihub.data.creator.definition.CreatorToolNamespace
import me.rerere.rikkihub.data.cli.AcpOpenResult
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AcpPermissionOutcome
import me.rerere.rikkihub.data.cli.AcpPermissionRequest
import me.rerere.rikkihub.data.cli.AcpSession
import me.rerere.rikkihub.data.cli.AcpClosedException
import me.rerere.rikkihub.data.cli.AcpTimeoutException
import me.rerere.rikkihub.data.cli.AcpErrorKind
import me.rerere.rikkihub.data.cli.classifyAcpError
import me.rerere.rikkihub.data.cli.AgyReuseAction
import me.rerere.rikkihub.data.cli.AgySessionReuseInput
import me.rerere.rikkihub.data.cli.resolveAgySessionReuse
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.ActiveTurnContext
import me.rerere.rikkihub.data.cli.AgyContextPreview
import me.rerere.rikkihub.data.cli.AgyContextSection
import me.rerere.rikkihub.data.cli.AgyDelivery
import me.rerere.rikkihub.data.cli.agyDelivery
import me.rerere.rikkihub.data.cli.agyNotificationPreview
import me.rerere.rikkihub.data.cli.hasAgyExecutorError
import me.rerere.rikkihub.data.cli.AgyGuardConfig
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AgyGuardEvalContext
import me.rerere.rikkihub.data.cli.AgyGuardEvaluator
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.forSharedWorkspace
import me.rerere.rikkihub.data.cli.AgyArchive
import me.rerere.rikkihub.data.cli.AgyGenerationEvidence
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter
import me.rerere.rikkihub.data.cli.AgyRevisionStore
import me.rerere.rikkihub.data.cli.AgyPendingTurn
import me.rerere.rikkihub.data.cli.AgyReplySave
import me.rerere.rikkihub.data.cli.AgyVariableChange
import me.rerere.rikkihub.data.cli.AgyRevisionSend
import me.rerere.rikkihub.data.cli.afterAgyVersionDeletion
import me.rerere.rikkihub.data.cli.AgyReconstruction
import me.rerere.rikkihub.data.cli.AgyTurnRecord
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
import me.rerere.rikkihub.data.cli.CliInput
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
import kotlinx.serialization.json.JsonElement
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
import me.rerere.ai.provider.ModelType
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
import me.rerere.rikkihub.data.board.BoardRecord
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CollaborationStatus
import me.rerere.rikkihub.data.board.CompanionRevision
import me.rerere.rikkihub.data.ai.transformers.withoutMessageRecord
import me.rerere.rikkihub.data.board.RevisionRequest
import me.rerere.rikkihub.data.board.completedApiTurn
import me.rerere.rikkihub.data.board.completedAgyTurn
import me.rerere.rikkihub.data.board.hasCompleteAgyReply
import me.rerere.rikkihub.data.board.BoardTransformer
import me.rerere.rikkihub.data.board.BoardAgyHost
import me.rerere.rikkihub.data.board.StewardRecord
import me.rerere.rikkihub.data.repository.BoardAwarenessSnapshot
import me.rerere.rikkihub.data.ai.GenerationAttemptProtocolException
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.StepMessages
import me.rerere.rikkihub.data.ai.COLLABORATION_GRANT
import me.rerere.rikkihub.utils.JsonInstant
import okio.ByteString.Companion.decodeBase64
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.resolvedName
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import me.rerere.rikkihub.data.ai.tools.specialistReadIds
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.tools.ChatToolFactory
import me.rerere.rikkihub.data.ai.tools.providerToolPreview
import me.rerere.rikkihub.data.ai.tools.accessLabel
import me.rerere.rikkihub.data.ai.mcp.offeredMcpTools
import me.rerere.rikkihub.data.ai.mcp.byWireName
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.withProviderWireToolRenames
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.freehand.FreehandBashExecutor
import me.rerere.rikkihub.data.freehand.FreehandMemorySummary
import me.rerere.rikkihub.data.freehand.FreehandTranscriptStore
import me.rerere.rikkihub.data.ai.tools.ToolCategory
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.ai.util.encodeBase64
import me.rerere.rikkihub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkihub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.ai.transformers.VisualPass
import me.rerere.rikkihub.data.ai.transformers.readBoundedDocumentText
import me.rerere.rikkihub.data.workspace.resolveCliGuestPath
import me.rerere.rikkihub.data.workspace.resolveSafeLocalFile
import me.rerere.rikkihub.data.ai.transformers.OcrTransformer
import me.rerere.rikkihub.data.ai.CliChatOptions
import me.rerere.rikkihub.data.cli.CliInputTooLargeException
import me.rerere.rikkihub.data.datastore.chatEffort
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
import me.rerere.rikkihub.data.ai.qubagu.QubaguRun
import me.rerere.rikkihub.data.ai.qubagu.QubaguMode
import me.rerere.rikkihub.data.ai.qubagu.QubaguRecord
import me.rerere.rikkihub.data.ai.qubagu.QubaguRefineException
import me.rerere.rikkihub.data.ai.qubagu.withQubagu
import me.rerere.rikkihub.data.ai.qubagu.withQubaguRecord
import me.rerere.rikkihub.data.ai.tavern.TavernRegexOutputTransformer
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tavern.TavernGeneration
import me.rerere.rikkihub.data.ai.tavern.TavernScriptInput
import me.rerere.rikkihub.data.ai.tavern.TavernConversationState
import me.rerere.rikkihub.data.ai.tavern.mergeVariableEdit
import me.rerere.rikkihub.data.ai.tavern.withScriptChanges
import me.rerere.rikkihub.data.ai.tavern.inheritScriptState
import me.rerere.rikkihub.data.ai.tavern.HELPER_KEY
import me.rerere.rikkihub.data.ai.tavern.forkScriptMetadata
import me.rerere.rikkihub.data.ai.tavern.TavernScriptPage
import me.rerere.rikkihub.data.ai.tavern.helperScripts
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
import me.rerere.rikkihub.data.datastore.DEFAULT_AUTO_MODEL_ID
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
import me.rerere.rikkihub.data.model.SubagentEdit
import me.rerere.rikkihub.data.model.SubagentState
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.mergeCollaborationEdit
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.newChatGenericSubagentEnabled
import me.rerere.rikkihub.data.model.specialistDispatch
import me.rerere.rikkihub.data.model.allowsGenericSubagent
import me.rerere.rikkihub.data.model.companionVisible
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.data.model.automaticCollaboration
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.model.promptLibraryIds
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.appendClearContextCheckpoint
import me.rerere.rikkihub.data.model.fillModelSnapshots
import me.rerere.rikkihub.data.model.insertContextCheckpoint
import me.rerere.rikkihub.data.model.lastContextTokens
import me.rerere.rikkihub.data.model.legacyMainPrompt
import me.rerere.rikkihub.data.model.addLocalFileUrls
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
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.decodeSettings
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FolderRepository
import me.rerere.rikkihub.data.repository.matchesDrawerSelection
import me.rerere.rikkihub.data.model.Folder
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
import me.rerere.rikkihub.data.ai.requestPromptSection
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

internal data class TitleSelection(
    val id: Uuid, val effort: String?, val prompt: String, val cliRevision: String?,
)

internal fun Settings.titleSelection(): TitleSelection? = titleModelId?.let { id ->
    val owner = findModelById(id)?.findProvider(providers)
    TitleSelection(id, titleCliEffort, titlePrompt, (owner as? ProviderSetting.AntigravityCli)?.sourceRevision)
}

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

private fun List<MessageNode>.detachFreehandCommands(): List<MessageNode> = map { node ->
    node.copy(messages = node.messages.map(AcpParts::detachFreehandCommands))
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
    messageNodes = if (source.cliSession?.isFreehandAgy == true) messageNodes.detachFreehandCommands() else messageNodes,
    customSystemPrompt = source.customSystemPrompt,
    modeInjectionIds = source.modeInjectionIds,
    lorebookIds = source.lorebookIds,
    diceIds = source.diceIds,
    workspaceCwd = source.workspaceCwd,
    workspaceCwdScoped = source.workspaceCwdScoped,
    folderId = source.folderId,
    characterId = source.characterId.takeIf { HELPER_KEY in source.tavernMetadata },
    tavernMetadata = source.forkScriptMetadata(messageNodes),
    collaborationOverride = source.collaborationOverride,
    subagents = source.subagents,
    // Freehand 保留原工作区身份，目标不再适用时暂停发送。
    cliSession = if (remoteWorkspace && source.cliSession?.isFreehandAgy != true) null else source.cliSession?.reset(),
)

internal fun createCompressedConversation(
    source: Conversation,
    messageNodes: List<MessageNode>,
    existingTitles: Set<String> = emptySet(),
): Conversation = Conversation(
    id = Uuid.random(),
    assistantId = source.assistantId,
    title = forkConversationTitle(source.title, existingTitles),
    messageNodes = if (source.cliSession?.isFreehandAgy == true) messageNodes.detachFreehandCommands() else messageNodes,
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
    collaborationOverride = source.collaborationOverride,
    subagents = source.subagents,
    cliSession = source.cliSession?.takeIf { it.isFreehandAgy }?.reset(),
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
    val retryAnchor: Uuid? = null,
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
    private val noteRepository: NoteRepository,
    internal val boardRepository: BoardRepository,
    /** The board steward of each conversation with a board; null in tests that never use a board. */
    internal val boardSteward: CompanionEngine? = null,
    private val agyGuardConfigStore: AgyGuardConfigStore = AgyGuardConfigStore(),
    private val agyProfileStore: AgyProfileStore? = null,
    ledger: me.rerere.rikkihub.data.board.WorkLedger? = null,
    private val projects: ProjectStore? = null,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)
    private val collaborationStatus = CollaborationStatus(context)
    internal val specialistApprovals get() = chatToolFactory.approvals

    // 统一会话管理
    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
    private val cliReplacements = ConcurrentHashMap<ConversationSession, CliReplacement>()
    private val messageDeletions = ConcurrentHashMap<Uuid, DeletedMessageRows>()
    private val unsavedAnswers = ConcurrentHashMap<Uuid, AgyReplySave>()
    private val recoveringChats = ConcurrentHashMap.newKeySet<Uuid>()
    private val recoveryRequested = ConcurrentHashMap.newKeySet<Uuid>()
    private class Regeneration(
        val original: Conversation, val question: Uuid, val includeOnce: Set<String>,
        val owner: Uuid, val source: Uuid, val reroll: Boolean = false,
    ) {
        val requests = mapOf(owner to source)
        @Volatile var published = false
        @Volatile var saving = false
    }
    private val activeRegenerations = ConcurrentHashMap<Uuid, Regeneration>()

    internal fun regenerationSource(id: Uuid): Conversation? = activeRegenerations[id]?.original

    internal suspend fun submitAgyRequest(
        conversation: Conversation, message: UIMessage, operation: Uuid, includeOnce: Boolean, reroll: Boolean,
        replacementFiles: Map<Int, Long> = emptyMap(),
    ): String {
        val id = conversation.id
        val session = getOrCreateSession(id)
        return session.cliChoiceMutex.withLock {
            val running = activeRegenerations[id]
            val current = running?.original ?: session.state.value
            val target = current.agyQuestion(message) ?: throw MutationConflictException("AGY selection changed")
            val once = if (includeOnce) current.excludedAgyQuestion(target) else emptySet()
            val targetIndex = current.messageNodes.indexOfFirst { it.currentMessage.id == target.id }
            val sourcePrefix = if (targetIndex >= 0) conversation.messageNodes.take(targetIndex + 1).map { it.currentMessage.id } else null
            val currentPrefix = if (targetIndex >= 0) current.messageNodes.take(targetIndex + 1).map { it.currentMessage.id } else null
            if (current.generation != conversation.generation || current.cliSession?.agentId != CliAgent.AGY ||
                sourcePrefix == null || currentPrefix != sourcePrefix
            ) throw MutationConflictException("AGY selection changed")
            if (running != null) {
                if (running.question != target.id || running.reroll != reroll || running.includeOnce != once) {
                    throw ConversationBusyException(id.toString(), listOf("GENERATING"))
                }
                if (operation != running.owner) {
                    conversationRepo.rememberAgyRequest(id, operation, message.id, "JOINED", "agy:$id:${running.owner}")
                }
                return@withLock if (running.published) "completed" else "accepted"
            }
            val attachments = readAgyAttachments(current, target, replacementFiles).takeIf { it != target.parts }
            if (session.state.value.generation != current.generation ||
                session.state.value.getMessageNodeByMessageId(target.id)?.currentMessage?.id != target.id
            ) throw MutationConflictException("AGY question changed")
            val kind = if (reroll) "roll" else if (includeOnce) "once" else "reply"
            val selection = "$kind:${conversation.generation}:${CliPrompts.historyFingerprint(conversation.currentMessages)}" +
                if (replacementFiles.isEmpty()) "" else "|" + JsonInstant.encodeToString(replacementFiles)
            val phase = conversationRepo.rememberAgyRequest(id, operation, message.id, "QUEUED", selection)
            if (phase != "QUEUED") return@withLock if (phase == "APPLIED") "completed" else phase.lowercase()
            try {
                if (reroll) rerollDice(id, message.id, operationId = operation, repaired = attachments)
                else synchronized(session) {
                    regenerateAtMessageLocked(session, message, includeOnce = includeOnce, operationId = operation,
                        repaired = attachments)
                }
            } catch (failure: Exception) {
                conversationRepo.rememberAgyRequest(id, operation, message.id, "FAILED")
                throw failure
            }
            "accepted"
        }
    }

    private fun trackRegeneration(id: Uuid, job: Job) {
        val request = activeRegenerations.getValue(id)
        job.invokeOnCompletion { failure ->
            activeRegenerations.remove(id, request)
            if (request.saving) return@invokeOnCompletion
            appScope.launch(Dispatchers.IO) {
                val phase = when {
                    request.published -> "APPLIED"
                    failure is CancellationException -> "CANCELLED"
                    else -> "FAILED"
                }
                for ((operation, message) in request.requests) {
                    conversationRepo.rememberAgyRequest(id, operation, message, phase)
                }
            }
        }
    }

    private fun turnPolicy(chat: Conversation): ContextPolicy {
        val policy = ContextJournal.cliPolicy(chat.id, chat.cliSession?.agentId)
        val once = activeRegenerations[chat.id]?.includeOnce.orEmpty()
        return if (once.isEmpty()) policy else policy.copy(excluded = policy.excluded - once)
    }
    internal val work = ledger?.let { WorkCoordinator(it, context, appScope, settingsStore, this) }

    private val runtimeGate get() = workspaceRepository.runtimeGate

    /** gate 变更前回调的注销函数（cleanup 时解除注册）。 */
    private val workspaceBeforeChangeUnregister: () -> Unit

    /** busy 探针注册注销函数（未注入 usage 时为 no-op）。 */
    private val workspaceDeviceUsageUnregister: () -> Unit

    private val agyRevisions by lazy { AgyRevisionStore(context.noBackupFilesDir) }
    private val turnPreparation = TurnPreparation(tavernRuntime)
    private val specialistRevision = java.util.concurrent.atomic.AtomicLong()
    private val tavernInput = TavernInputProcessor(tavernRuntime)
    private val qubagu = Qubagu(tavernRuntime.regexFactory)
    private val qubaguRefiner = QubaguRefiner(qubagu, providerManager, usageRecorder)
    private val qubaguOutputTransformer = QubaguOutputTransformer(qubagu, qubaguRefiner)
    private val tavernRegexOutputTransformer = TavernRegexOutputTransformer(tavernRuntime)
    private val outputTransformers = listOf(
        ThinkTagTransformer,
        MessageTitleTransformer,
        Base64ImageToLocalFileTransformer,
        tavernRegexOutputTransformer,
        qubaguOutputTransformer,
    )

    init {
        val startup = System.currentTimeMillis()
        if (work != null) appScope.launch(Dispatchers.IO) {
            work.awaitRecovery()
            recoverAcceptedRequests(startup)
            for (id in conversationRepo.pendingAgyChats()) {
                withConversationSession(id) { session ->
                    if (!session.isInitialized && conversationRepo.existsConversationById(id)) initializeSession(session)
                }
            }
        }

        // claudelife：会话删除 → 立即停止该会话保活并取消在途重放。
        appScope.launch {
            conversationRepo.deletedConversationIds.collect { id ->
                if (!conversationRepo.isSoftDeleted(id)) return@collect
                stopCacheWarm(id, "conversation deleted")
                clearConversationErrors(id)
                workspaceRepository.trackFreehandAgyCommands(id, emptySet())
                runCatching { boardSteward?.stop(id) }
                withConversationSession(id) { session ->
                    session.withMetadataPersistence {
                        if (conversationRepo.isSoftDeleted(id)) {
                            runCatching { acpSessionManager?.closeConversation(id) }
                        }
                    }
                }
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
        // 看板归属或「主会话知道看板」开关变化时复核保活任务。
        appScope.launch {
            boardRepository.awarenessUpdates.collect {
                sessions.values.forEach { session ->
                    session.cacheWarmer?.revalidate()
                }
            }
        }
        appScope.launch {
            boardSteward?.specialistUpdates?.catch { failure ->
                Log.w(TAG, "Specialist directory updates unavailable", failure)
                emit(Unit)
            }?.collect {
                specialistRevision.incrementAndGet()
                sessions.values.forEach { it.cacheWarmer?.revalidate() }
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

    private val assistiveBoundModelMap = object : LinkedHashMap<Uuid, Pair<Uuid, String?>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uuid, Pair<Uuid, String?>>?): Boolean = size > 32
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
        if (workspaceRepository.hasUnconfirmedFreehandCommand(workspaceId)) return true
        val settings = settingsStore.settingsFlow.value
        return sessions.values.any { session ->
            sessionWorkspaceId(session, settings) == workspaceId &&
                (session.getJob() != null || session.hasPendingToolApprovals())
        }
    }

    private fun trackAgyCommands(conversation: Conversation): Boolean {
        val targets = buildSet {
            for (node in conversation.messageNodes) for (message in node.messages) {
                message.getTools().mapNotNullTo(this, AcpParts::unconfirmedWorkspace)
            }
        }
        workspaceRepository.trackFreehandAgyCommands(conversation.id, targets)
        return targets.isNotEmpty()
    }

    private fun observeBackgroundCommands(id: Uuid, generation: Long, acp: AcpSession, channel: AcpSession.Channel) {
        if (channel.onBackgroundUpdate != null) return
        val sid = channel.sessionId
        fun receive(update: JsonObject?) {
            appScope.launch {
                withConversationSession(id) { session ->
                    if (!session.isInitialized) {
                        val saved = conversationRepo.getConversationById(id) ?: return@withConversationSession
                        session.initialize { saved }
                    }
                    while (true) {
                        session.getJob()?.join()
                        val settled = session.withPersistence {
                            if (session.getJob()?.isActive == true) return@withPersistence null
                            val current = session.state.value
                            if (current.generation != generation) return@withPersistence true
                            val next = current.applyAgyBackgroundReceipt(sid, update, channel.commandChannel)
                            if (next !== current) {
                                val cli = current.cliSession
                                val policy = ContextJournal.cliPolicy(id, cli?.agentId)
                                fun fingerprint(chat: Conversation) = CliPrompts.historyFingerprint(
                                    policy.project(chat).withoutProjectHistory().cliHistoryMessages())
                                val updated = if (cli?.acpSessionId == sid && cli.historyFingerprint == fingerprint(current)) {
                                    next.copy(cliSession = cli.copy(historyFingerprint = fingerprint(next)))
                                } else next
                                val saved = conversationRepo.updateConversation(updated)
                                session.updateState { it.copy(messageNodes = updated.messageNodes,
                                    cliSession = updated.cliSession, revision = saved.revision) }
                                trackAgyCommands(updated)
                            }
                            next.messageNodes.none { node ->
                                node.messages.any { message -> message.getTools().any { AcpParts.backgroundCommand(it, sid, channel.commandChannel) } }
                            }
                        } ?: continue
                        if (settled) {
                            acpSessionManager?.finishCommands(acp, channel)
                            recoverAnswers(id)
                        }
                        break
                    }
                }
            }
        }
        channel.onBackgroundUpdate = { receive(it) }
        acp.closed.invokeOnCompletion {
            if (channel.runningCommands) receive(null)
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
            if (old.chatModelId != new.chatModelId || oldAssistant?.chatModelId != newAssistant?.chatModelId) {
                val id = session.modelOverrideId ?: newAssistant?.chatModelId ?: new.chatModelId
                if (session.pureTextModel != null && session.pureTextModel != id) {
                    session.pureTextModel = null
                    modelChanges.update { it + 1 }
                }
                if (new.findModelById(id)?.findProvider(new.providers) is ProviderSetting.AntigravityCli) {
                    session.cacheWarmer?.stop("local CLI model", blockGeneration = true)
                }
            }
            if (session.autoCompressHistoryKey != null || session.compressSuggestion.value != null) {
                val before = old.findModelById(session.modelOverrideId ?: oldAssistant?.chatModelId ?: old.chatModelId)
                val after = new.findModelById(session.modelOverrideId ?: newAssistant?.chatModelId ?: new.chatModelId)
                if (before?.id != after?.id || before?.contextLength != after?.contextLength ||
                    before?.codexManualContext != after?.codexManualContext || oldAssistant?.maxTokens != newAssistant?.maxTokens ||
                    old.compression != new.compression
                ) synchronized(session) {
                    session.compressSuggestion.value = null
                    session.autoCompressHistoryKey = null
                }
            }
            val oldWs = oldAssistant?.workspaceId
            val newWs = newAssistant?.workspaceId
            val assistantMcpChanged = oldAssistant?.mcpServers != newAssistant?.mcpServers
            // 提示词模板影响所有请求（不只绑定了工作区的）：复核保活，模板指纹变了才会停。
            if (globalPromptChanged || oldAssistant?.promptTemplateId != newAssistant?.promptTemplateId ||
                oldAssistant?.collaboration != newAssistant?.collaboration ||
                oldAssistant?.subagents != newAssistant?.subagents || overridesChanged ||
                oldAssistant?.customBodies != newAssistant?.customBodies || old.providers != new.providers
            ) {
                session.cacheWarmer?.revalidate()
            }
            if (oldAssistant?.subagents != newAssistant?.subagents) {
                scheduleWorkspacePendingRepair(session.id, "subagent settings changed")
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
                                        current.cliSession?.isFreehandAgy == true -> current.cliSession.reset()
                                        newWs == null && current.cliSession?.agentId != CliAgent.AGY -> current.cliSession
                                        newWsRemote -> null
                                        else -> current.cliSession?.reset()
                                    },
                                )
                            },
                            persist = { updated ->
                                conversationRepo.updateWorkspaceCwd(session.id, updated.workspaceCwd)
                                conversationRepo.updateWorkspaceCwdScoped(session.id, updated.workspaceCwdScoped)
                                if (newWs != null || updated.cliSession?.agentId == CliAgent.AGY) {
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
        // 本次请求构造工具与历史变换前捕获的看板归属及「主会话知道看板」快照。
        requestBoardAwareness: BoardAwarenessSnapshot,
        requestCollaboration: CollaborationConfig?,
        assistantCollaboration: CollaborationConfig?,
        requestSubagents: SubagentPolicy,
        assistantSubagents: SubagentPolicy,
        requestSpecialistRevision: Long,
        requestCustomBodies: List<me.rerere.ai.provider.CustomBody>,
    ): () -> String? = check@{
        val session = sessions[conversationId] ?: return@check "session released"
        val conversation = session.state.value
        if (conversation.assistantId != assistantId) return@check "assistant changed"
        if (conversation.customSystemPrompt != systemPrompt) return@check "conversation system prompt changed"
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(conversation.assistantId)
            ?: return@check "assistant removed"
        if (conversation.collaborationOverride != requestCollaboration || assistant.collaboration != assistantCollaboration ||
            conversation.subagents != requestSubagents || assistant.subagents != assistantSubagents ||
            specialistRevision.get() != requestSpecialistRevision
        ) return@check "collaboration settings changed"
        if (assistant.customBodies + settings.findModelById(modelId)?.customBodies.orEmpty() != requestCustomBodies) {
            return@check "custom request body changed"
        }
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
        val currentBoardAwareness = boardRepository.cachedAwareness(conversationId.toString(), assistantId.toString())
        if (currentBoardAwareness != null && currentBoardAwareness != requestBoardAwareness) {
            return@check "board mainAware changed"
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
    private val failedCliTitles = MutableStateFlow<Set<Uuid>>(emptySet())
    internal val cliTitleFailures = failedCliTitles.asStateFlow()
    private val modelChanges = MutableStateFlow(0L)
    internal val chatModelChanges = modelChanges.asStateFlow()

    internal fun overrideEffort(id: Uuid) = sessions[id]?.overrideEffort
    internal fun pureTextModel(id: Uuid) = sessions[id]?.pureTextModel

    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
        affectsReply: Boolean = true,
        retryAnchor: Uuid? = null,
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
                retryAnchor = retryAnchor,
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
                    val agy = session?.state?.value?.cliSession?.agentId == CliAgent.AGY
                    if (!agy && shouldPauseQueueOnGenerationFinished(cause)) {
                        session?.messageQueue?.pause()
                    }
                    if (!agy && session?.state?.value?.hasPendingApproval == true) {
                        session.messageQueue.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
                    }
                    appScope.launch {
                        try {
                            chatToolFactory.creatorSkill?.finishTurn(id, cause is CancellationException)
                        } finally {
                            dispatchNextQueuedMessage(id)
                        }
                    }
                },
                onPendingApprovalChanged = { targetSession, pending ->
                    pendingApprovalSessions.update { current ->
                        if (pending) current + targetSession else current - targetSession
                    }
                    if (!pending && !targetSession.state.value.hasPendingApproval) projects?.toolApprovalFinished(targetSession.id)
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

    private fun settleBoardTurn(session: ConversationSession, replyId: Uuid?, complete: Boolean, parent: ContextRun?) {
        val steward = boardSteward ?: return
        val state = session.state.value
        // Only an existing implicit board may follow a partial, user-stopped reply.
        if (!complete && settingsStore.settingsFlow.value.getAssistantById(state.assistantId)
                ?.let { state.automaticCollaboration(it) } != true) return
        if (state.hasPendingApproval) return
        val reply = state.currentMessages.lastOrNull { it.id == replyId }?.takeIf { it.role == MessageRole.ASSISTANT } ?: return
        if (reply.parts.all { it is UIMessagePart.Reasoning }) return
        val job = session.getJob()
        if (job == null) {
            steward.onMainTurnSettled(session.id, reply.id, parent)
        } else job.invokeOnCompletion { cause ->
            if (cause == null || !complete && cause is CancellationException) steward.onMainTurnSettled(session.id, reply.id, parent)
        }
    }

    /**
     * Where [conversation]'s `agy` runs, for the board process: the same host and agent, with the
     * chat's model choices. Null when it is not an `agy` CLI chat; an error when the chat's CLI cannot run now.
     */
    private val installationId by lazy {
        val file = File(context.noBackupFilesDir, "cli-installation")
        if (!file.exists()) {
            val temp = File.createTempFile("cli-installation", ".tmp", file.parentFile)
            temp.writeText(Uuid.random().toString())
            java.nio.file.Files.move(temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }
        Uuid.parse(file.readText())
    }

    private suspend fun cliHostBinding(workspaceId: String): String = withContext(Dispatchers.IO) {
        val workspace = workspaceRepository.getById(workspaceId)
        val root = workspaceRepository.localLinuxDir(workspaceId)
        val directoryKey = root?.takeIf { it.isDirectory }?.let {
            java.nio.file.Files.readAttributes(it.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
        }
        CliPrompts.hash(listOf(
            installationId, me.rerere.rikkihub.data.sync.restoreGeneration(context.noBackupFilesDir),
            workspaceId, workspace?.root, workspace?.createdAt, workspace?.linuxRuntimeId,
            workspaceRepository.cliHostGeneration(workspaceId), root?.canonicalPath, directoryKey,
        ).joinToString("\u0000"))
    }

    private fun Conversation.cliBinding(host: String, sid: String): String = CliPrompts.hash(listOf(
        host, id, generation, assistantId, workspaceCwd, workspaceCwdScoped, sid,
    ).joinToString("\u0000"))

    private fun Conversation.toolScope(
        host: String,
        mode: AgyProfileMode?,
        allowed: List<String>,
        guard: AgyGuardConfig,
    ) = CliPrompts.hash(listOf(
        cliBinding(host, "tools"), mode, cliSession?.permissionMode, cliSession?.workspaceAgentName,
        allowed.sorted(), guard, collaborationOverride, subagents,
    ).joinToString("\u0000"))

    internal suspend fun boardAgyTarget(conversation: Conversation): BoardAgyHost.Target? {
        val cli = conversation.cliSession?.takeIf { it.agentId == CliAgent.AGY } ?: return null
        val settings = settingsStore.settingsFlow.value
        val agent = CliAgent.find(settings, cli.agentId) ?: throw IllegalStateException(context.getString(R.string.cli_error_agent_missing))
        if (cli.isFreehandAgy) requireFreehandAgy(conversation)
        val (workspaceId, _) = resolveCliWorkspace(settings.getAssistantById(conversation.assistantId), settings)
        if (workspaceRepository.getById(workspaceId)?.remoteEnabled == true) {
            throw CliRemoteWorkspaceUnsupportedException(context.getString(R.string.cli_error_remote_workspace))
        }
        return BoardAgyHost.Target(workspaceId, workspaceRepository.cliHostGeneration(workspaceId), agent, cli, cliHostBinding(workspaceId))
    }

    /** The conversation as its board steward reads it: without a reply still being generated; null when it is gone. */
    internal suspend fun boardStewardView(conversationId: Uuid): Conversation? {
        val session = sessions[conversationId]
        val conversation = session?.state?.value?.takeIf { it.messageNodes.isNotEmpty() }
            ?: conversationRepo.getConversationById(conversationId, seedBaseline = false)
            ?: return null
        return session?.collaborationBranch(conversation) ?: conversation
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

    private val foregroundJobs = ConcurrentHashMap<Uuid, Job>()

    internal suspend fun stopForegroundGeneration(generation: Uuid) {
        val job = foregroundJobs[generation]
        if (work?.stopForeground(generation, job) != true) job?.cancel()
    }

    internal fun onForegroundTimeout(generation: Uuid) {
        foregroundJobs[generation]?.cancel(WorkCoordinator.ServiceTimeout())
        work?.interrupt(generation)
    }

    private val activeReplyJobs = MutableStateFlow<Map<Uuid, Uuid>>(emptyMap())
    private val pendingApprovalSessions = MutableStateFlow<Set<ConversationSession>>(emptySet())

    internal val assistiveActivity: Flow<AssistiveChatActivity>
        get() = buildAssistiveActivityFlow(activeReplyJobs, pendingApprovalSessions)

    internal suspend fun regenerateLastForAssistiveBall(conversationId: Uuid): Boolean =
        withConversationSession(conversationId) { session ->
            initializeSession(session)
            synchronized(session) {
                val running = activeRegenerations[conversationId]
                if (running != null) return@synchronized !running.reroll && running.original.messageNodes
                    .withoutLocalCommands().lastOrNull { it.role == MessageRole.USER }?.currentMessage?.id == running.question
                if (session.getJob() != null || session.state.value.hasPendingApproval || session.isCompressing) return@synchronized false
                val state = session.state.value
                val last = (if (state.cliSession?.agentId == CliAgent.AGY) state.messageNodes.withoutLocalCommands()
                    else state.messageNodes).lastOrNull()?.currentMessage
                    ?.takeIf { it.role == MessageRole.ASSISTANT && !it.isContextCheckpoint } ?: return@synchronized false
                if (state.cliSession?.agentId == CliAgent.AGY &&
                    (state.agyQuestion(last) == null || state.excludedAgyQuestion(last).isNotEmpty())
                ) return@synchronized false
                regenerateAtMessageLocked(session, last)
                true
            }
        }

    private fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        scriptVisit: Uuid? = null,
        block: suspend () -> Unit,
    ): Job = startGenerationJob(conversationId, keepAliveInBackground) {
        if (scriptVisit == null) block() else withContext(TavernGeneration.WebVisit(scriptVisit)) { block() }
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
            foregroundJobs[generationId] = currentCoroutineContext()[Job]!!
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
                foregroundJobs.remove(generationId)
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

    private suspend fun recoverAcceptedRequests(startup: Long) {
        // Older builds could store a second QUEUED row for the answer after dispatching its question.
        val byChat = conversationRepo.queuedAgyRequests(startup).groupBy { it.objectKey }
        for ((key, receipts) in byChat) {
            val id = Uuid.parse(key.substringAfter("conversation:"))
            val saved = conversationRepo.getConversationById(id, seedBaseline = false)
            val cli = saved?.cliSession
            val pending = cli?.pendingTurns().orEmpty().map { JsonInstant.decodeFromString<AgyPendingTurn>(it) }
            val groups = receipts.groupBy { receipt ->
                val selected = saved?.getMessageNodeByMessageId(Uuid.parse(receipt.beforeToken))?.currentMessage
                receipt.afterToken to selected?.let { saved.agyQuestion(it)?.id }
            }
            val ready = mutableListOf<Triple<Uuid, UIMessage, String>>()
            for ((identity, requests) in groups) {
                val (request, question) = identity
                val selection = request.substringBefore('|')
                val action = selection.substringBefore(':')
                val ids = requests.associate { Uuid.parse(it.operationId.substringAfterLast(':')) to Uuid.parse(it.beforeToken) }
                val accepted = pending.firstOrNull { item -> item.operations.keys.any(ids::containsKey) }
                    ?: pending.firstOrNull { item ->
                        item.originalHistory == selection.substringAfterLast(':') && item.question == question &&
                            item.includeOnce == (action == "once") && (item.rerolled != null) == (action == "roll")
                    }
                if (accepted != null) {
                    val owner = accepted.operations.keys.firstOrNull() ?: accepted.reply
                    for ((operation, message) in ids) {
                        if (operation == owner) conversationRepo.rememberAgyRequest(id, operation, message, "DISPATCHING")
                        else conversationRepo.rememberAgyRequest(id, operation, message, "JOINED", "agy:$id:$owner")
                    }
                    continue
                }
                if (saved == null || cli?.agentId != CliAgent.AGY || question == null ||
                    selection != "$action:${saved.generation}:${CliPrompts.historyFingerprint(saved.currentMessages)}"
                ) {
                    for ((operation, message) in ids) conversationRepo.rememberAgyRequest(id, operation, message, "CANCELLED")
                    continue
                }
                val owner = ids.keys.first()
                for ((operation, message) in ids) {
                    if (operation != owner) conversationRepo.rememberAgyRequest(id, operation, message, "JOINED", "agy:$id:$owner")
                }
                val selected = saved.getMessageNodeByMessageId(ids.getValue(owner))?.currentMessage ?: continue
                if (selected.id == ids.getValue(owner)) ready += Triple(owner, selected, request)
                else conversationRepo.rememberAgyRequest(id, owner, ids.getValue(owner), "CANCELLED")
            }
            for ((operation, message, request) in ready) {
                try {
                    initializeConversation(id)
                    val action = request.substringBefore(':')
                    val files = if ('|' in request) JsonInstant.decodeFromString<Map<Int, Long>>(request.substringAfter('|'))
                        else emptyMap()
                    submitAgyRequest(checkNotNull(saved), message, operation, action == "once", action == "roll", files)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    addError(failure, id)
                }
            }
        }
    }

    private fun storageUnavailable(error: Throwable): Boolean = generateSequence(error) { it.cause }.any {
        it is android.database.sqlite.SQLiteException || it is java.io.IOException ||
            it is android.system.ErrnoException || it.javaClass.name.startsWith("io.requery.android.database.sqlite.SQLite")
    }

    private fun recoverAnswers(id: Uuid) {
        recoveryRequested.add(id)
        if (!recoveringChats.add(id)) return
        appScope.launch(Dispatchers.IO) {
            recoveryRequested.remove(id)
            try {
                withConversationSession(id) { active ->
                    var delayMs = 250L
                    while (true) {
                        active.generationJob.first { it == null }
                        val before = active.state.value
                        val cli = before.cliSession ?: break
                        if (before.deletedAt != null) break
                        try {
                            val receipts = cli.pendingTurns().asReversed()
                            if (receipts.isEmpty() && cli.isFreehandAgy && cli.agyRevisionPending && cli.needsHistorySeed) {
                                val restored = recoverFreehandText(before)
                                if (restored !== before) active.updateState { if (it == before) restored else it }
                            }
                            for (receipt in receipts) {
                                val saved = active.state.value
                                if (receipt !in saved.cliSession?.pendingTurns().orEmpty()) continue
                                val next = recoverPendingTurn(saved, receipt)
                                if (next === saved) continue
                                val pending = JsonInstant.decodeFromString<AgyPendingTurn>(receipt)
                                active.withPersistence {
                                    if (active.getJob() != null || active.state.value != saved) {
                                        recoveryRequested.add(id)
                                        return@withPersistence
                                    }
                                    val version = conversationRepo.commitRecoveredAgyTurn(next, pending)
                                    active.updateState { next.copy(revision = version.revision) }
                                    unsavedAnswers.remove(pending.reply)
                                    trackAgyCommands(next)
                                    pruneAgyHistory(next)
                                }
                            }
                            if (active.getJob() == null) settleAgyVariables(active)
                            val current = active.state.value
                            if (current == before || current.cliSession?.pendingTurns().isNullOrEmpty()) break
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (failure: Exception) {
                            if (!storageUnavailable(failure) && failure !is MutationConflictException) throw failure
                            if (failure is MutationConflictException) {
                                val durable = conversationRepo.getConversationById(id, seedBaseline = false) ?: break
                                if (durable.generation != before.generation) break
                                active.updateState { if (it == before) durable else it }
                            }
                            delay(delayMs)
                            delayMs = (delayMs * 2).coerceAtMost(10_000L)
                        }
                    }
                }
            } finally {
                recoveringChats.remove(id)
                if (recoveryRequested.remove(id)) recoverAnswers(id)
            }
        }
    }

    private suspend fun recoverPendingTurn(saved: Conversation, encoded: String): Conversation {
        val cli = saved.cliSession ?: return saved
        if (saved.deletedAt != null) return saved
        return try {
            val pending = JsonInstant.decodeFromString<AgyPendingTurn>(encoded)
            val local = unsavedAnswers[pending.reply] ?: agyRevisions.answer(saved.id, pending.reply)
            val candidate = pending.candidate
            val sid = candidate.acpSessionId ?: return saved
            val host = candidate.hostKey ?: return saved
            val settings = settingsStore.settingsFlowRaw.first()
            val assistant = settings.getAssistantById(saved.assistantId)
            if (local == null && (assistant == null || resolveCliWorkspace(assistant, settings).first != host ||
                    saved.cliBinding(cliHostBinding(host), sid) != candidate.localBinding)) return saved
            val question = saved.messageNodes.indexOfFirst { node -> node.messages.any { it.id == pending.question } }
            if (question < 0 && !pending.workDelivery) return saved
            val partial = saved.getMessageNodeByMessageId(pending.reply)?.messages?.find { it.id == pending.reply }
            val received = local?.reply ?: withContext(Dispatchers.IO) {
                val linux = agyLinuxDir(saved.id, candidate, host)
                agyRevisions.completedTurn(saved.id, linux, pending, partial)
            }?.copy(
                finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                stopReason = null, cliHistoryStatus = null,
            ) ?: return saved
            val prefixText = pending.resumedVersion?.takeIf { local == null }?.let { work?.ledger?.text(it) }
            val reply = if (prefixText == null) received else received.copy(parts = listOf(UIMessagePart.Text(prefixText)) + received.parts)
            val previous = saved.currentMessages.filterNot { it.id == pending.reply }
            val stillSelected = cli.agyPendingTurn == encoded &&
                CliPrompts.historyFingerprint(previous) == pending.originalHistory
            val remaining = cli.pendingTurns() - encoded
            if (!stillSelected && pending.workDelivery && partial == null) return saved
            val next = if (stillSelected) {
                val prefix = if (pending.workDelivery) saved.messageNodes
                    .filterNot { it.currentMessage.id == pending.reply }.toMutableList()
                    else saved.messageNodes.take(question + 1).toMutableList()
                pending.rerolled?.let { rolled ->
                    val node = prefix.last()
                    prefix[question] = node.copy(messages = node.messages + rolled, selectIndex = node.messages.size)
                }
                val recovered = saved.copy(messageNodes = prefix + reply.toMessageNode(),
                    tavernMetadata = local?.metadata ?: pending.metadata ?: saved.tavernMetadata, cliSession = candidate)
                val selected = if (pending.workDelivery) recovered else saved.withAgyReply(question + 1, recovered)
                val projected = ContextJournal.cliPolicy(saved.id, candidate.agentId).project(selected).withoutProjectHistory()
                val priorHistory = projected.withoutPendingHistory().cliHistoryMessages().dropLast(1)
                    .limitContext(assistant?.contextMessageLimit ?: 0).withoutOldProjectCalls()
                    .filterNot(candidate::awaitingHistory)
                val fingerprint = CliPrompts.historyFingerprint(priorHistory + reply)
                val binding = local?.cli ?: if (pending.includeOnce) candidate.rebuildHistory() else candidate.copy(
                    needsHistorySeed = false, agyRevisionPending = false, historyFingerprint = fingerprint,
                    lastActiveAtMillis = System.currentTimeMillis(),
                )
                selected.copy(cliSession = binding.copy(agyPendingTurn = null, agyUnsettled = remaining,
                    agyVariableChange = local?.cli?.agyVariableChange ?: pending.globals?.let { JsonInstant.encodeToString(it) }))
            } else {
                // A late answer may fill its own old version, but must never change the current selection.
                val node = saved.getMessageNodeByMessageId(pending.reply)
                    ?: saved.messageNodes.getOrNull(question + 1)?.takeIf { it.role == MessageRole.ASSISTANT }
                    ?: return saved
                if (node.currentMessage.id == pending.reply && node.currentMessage != partial) return saved
                val versions = if (partial == null) node.messages + reply else node.messages.map {
                    if (it.id == pending.reply) reply else it
                }
                saved.copy(
                    messageNodes = saved.messageNodes.map { if (it.id == node.id) node.copy(messages = versions) else it },
                    cliSession = cli.copy(agyPendingTurn = cli.agyPendingTurn?.takeUnless { it == encoded },
                        agyUnsettled = cli.agyUnsettled - encoded),
                )
            }
            next
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (storageUnavailable(error)) throw error
            saved
        }
    }

    // A closed process can leave one completed text answer on disk after the last saved question.
    // Reading it never supplies an execution receipt or reissues a prompt.
    private suspend fun recoverFreehandText(saved: Conversation): Conversation {
        val cli = saved.cliSession ?: return saved
        if (!cli.isFreehandAgy || cli.agyRevision == null || !cli.agyRevisionPending ||
            !cli.needsHistorySeed || cli.historyLookup ||
            saved.deletedAt != null || saved.messageNodes.lastOrNull()?.role != MessageRole.USER
        ) return saved
        val sid = cli.acpSessionId ?: return saved
        val host = cli.hostKey ?: return saved
        val binding = cli.localBinding ?: return saved
        val profile = cli.agentProfileHash ?: return saved
        val manager = acpSessionManager ?: return saved
        val store = agyProfileStore ?: return saved
        val messages = saved.cliHistoryMessages()
        if (cli.historyFingerprint != CliPrompts.historyFingerprint(messages.dropLast(1))) return saved
        val prompt = messages.lastOrNull()?.agyRevisionText() ?: return saved
        return try {
            val count = AgyRevisionStore.ReplayBinding.size(cli.agyRevisionProof ?: return saved)
            val selected = AgyHistoryEdit(saved, saved, omitLastQuestion = true)
                .nativeRows(count / 2, false) { error("Unchanged history") } + AgyHistoryRewriter.Entry(false, prompt)
            suspend fun current(): Boolean {
                if (drawerConversationBusy(saved.id) || manager.liveSession(saved.id) != null) return false
                val settings = settingsStore.settingsFlowRaw.first()
                val assistant = settings.getAssistantById(saved.assistantId) ?: return false
                if (!assistant.enabled || !cli.belongsToFreehandWorkspace(assistant, workspaceRepository.getById(host)) ||
                    resolveCliWorkspace(assistant, settings).first != host || saved.cliBinding(cliHostBinding(host), sid) != binding
                ) return false
                val policy = ContextJournal.cliPolicy(saved.id, cli.agentId)
                return policy.project(saved).withoutProjectHistory().cliHistoryMessages() == messages &&
                    withContext(Dispatchers.IO) { store.hasFreehandOrigin(saved.id, sid, binding, profile) }
            }
            if (!current()) return saved
            val body = withContext(Dispatchers.IO) { agyRevisions.completedReply(saved.id, cli, selected) } ?: return saved
            val now = Clock.System.now()
            val restoredAt = now.toLocalDateTime(TimeZone.currentSystemDefault())
            val reply = UIMessage.assistant(body).copy(
                createdAt = restoredAt,
                finishedAt = restoredAt,
                modelSnapshot = (cli.configValues["model"] ?: cli.modelId)?.let { ModelSnapshot(it, it) },
            )
            val next = saved.copy(
                messageNodes = saved.messageNodes + reply.toMessageNode(),
                cliSession = cli.copy(
                    needsHistorySeed = false,
                    agyRevisionPending = false,
                    historyFingerprint = CliPrompts.historyFingerprint(messages + reply),
                    lastActiveAtMillis = now.toEpochMilliseconds(),
                    lastPromptTokens = null,
                    lastPromptModel = null,
                ),
            )
            if (!current()) return saved
            val version = conversationRepo.updateConversation(next)
            next.copy(revision = version.revision)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            conversationRepo.getConversationById(saved.id, seedBaseline = false) ?: saved
        }
    }

    private suspend fun initializeSession(
        session: ConversationSession,
        characterId: Uuid? = null,
        preferredAssistantId: Uuid? = null,
        unsent: Conversation? = null,
    ) {
        var loaded: Conversation? = null
        session.initialize {
            conversationRepo.getConversationById(session.id)?.also { loaded = it } ?: unsent ?: run {
                val settings = settingsStore.settingsFlowRaw.first()
                val assistant = preferredAssistantId?.let { id ->
                    settings.assistants.firstOrNull { it.id == id && it.enabled }
                } ?: settings.getCurrentAssistant()
                val character = characterRepository?.let { ActiveCharacter.resolve(it, settings, characterId) }
                val override = pendingNewCliSessions.remove(session.id)
                val workspace = assistant.workspaceId?.let { workspaceRepository.getById(it.toString()) }
                val sharedCliAvailable = assistant.workspaceId == null &&
                    workspaceRepository.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId) != null
                val blank = Conversation.ofId(session.id, assistantId = assistant.id, newConversation = true).copy(
                    subagents = SubagentPolicy(genericToolEnabled = assistant.newChatGenericSubagentEnabled()),
                    cliSession = resolveInitialCliSession(
                        hasCharacter = character != null,
                        override = override,
                        assistant = assistant,
                        workspace = workspace,
                        agyDefaultProfileMode = agyDefaultMode(workspace),
                        sharedCliAvailable = sharedCliAvailable,
                        defaultPermissionMode = settings.defaultCliPermissionMode,
                        agentDefaults = settings.cliAgentDefaults,
                    ),
                )
                if (character == null || blank.cliSession?.isFreehandAgy == true) {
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
        val saved = loaded
        if (saved?.cliSession?.agentId == CliAgent.AGY && saved.generation >= 2 && saved.cliSession.localBinding != null) appScope.launch(Dispatchers.IO) {
            withConversationSession(saved.id) { active ->
                active.cliChoiceMutex.withLock {
                    if (active.getJob() == null && active.state.value == saved) resumeRestoredAgy(active)
                }
            }
        }
        if (saved?.cliSession?.agentId == CliAgent.AGY && saved.cliSession.agyRevision != null) {
            appScope.launch(Dispatchers.IO) {
                session.withPersistence {
                    if (session.getJob() == null && session.pendingCliChoices == 0 &&
                        session.state.value == saved && !session.isCompressing
                    ) pruneAgyHistory(saved)
                }
            }
        }
        if (saved?.cliSession?.let { it.agyVariableChange != null || it.agyPendingTurn != null || it.agyUnsettled.isNotEmpty() ||
                it.isFreehandAgy && it.agyRevisionPending && it.needsHistorySeed } == true
        ) recoverAnswers(saved.id)
        if (session.modelOverrideId == null) {
            val remembered = synchronized(assistiveBoundModelMap) { assistiveBoundModelMap[session.id] }
            val assignment = if (remembered == null) projects?.ready()?.member(session.id.toString()) else null
            val initial = assignment?.initialModelId?.takeIf {
                assignment.generation == session.state.value.generation &&
                    session.state.value.messageNodes.none { it.currentMessage.role == MessageRole.USER }
            }?.let(Uuid::parse)
            (remembered?.first ?: initial)?.let { session.bindModel(it, remembered?.second ?: assignment?.initialCliEffort) }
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

    internal suspend fun prepareChat(
        conversationId: Uuid,
        characterId: Uuid? = null,
        preferredAssistantId: Uuid? = null,
        unsent: Conversation? = null,
    ) = withConversationSession(conversationId) { session ->
        initializeSession(session, characterId, preferredAssistantId, unsent)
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
                    .copy(subagents = SubagentPolicy(genericToolEnabled = assistant.newChatGenericSubagentEnabled()))
                    .updateCurrentMessages(assistant.presetMessages)
            }
            synchronized(session) {
                if (modelId != null) {
                    synchronized(assistiveBoundModelMap) { assistiveBoundModelMap[id] = modelId to instruction.cliEffort }
                }
                session.bindModel(modelId, instruction.cliEffort)
                session.messageQueue.enqueue(QueuedMessage(
                    parts = listOf(UIMessagePart.Text(text)),
                    modelOverrideId = modelId,
                    cliEffort = instruction.cliEffort,
                    cliRevision = cliRevision(session),
                    literalInput = true,
                    postAction = instruction.postAction,
                ))
                dispatchNextQueuedMessage(id)
            }
        }
        return id
    }

    /** 悬浮面板里给绑定了模型的会话换模型：只改这个会话接下来用的模型，不动助手的默认模型。 */
    internal fun rebindAssistiveModel(conversationId: Uuid, modelId: Uuid, cliEffort: String? = null) {
        synchronized(assistiveBoundModelMap) { assistiveBoundModelMap[conversationId] = modelId to cliEffort }
        sessions[conversationId]?.let { session -> synchronized(session) {
            session.bindModel(modelId, cliEffort)
            modelChanges.update { it + 1 }
            session.cacheWarmer?.revalidate()
        } }
    }

    internal fun observeModelOverride(conversationId: Uuid) = getOrCreateSession(conversationId).modelOverride

    internal fun assistiveModelOverrideId(conversationId: Uuid): Uuid? =
        sessions[conversationId]?.modelOverrideId
            ?: synchronized(assistiveBoundModelMap) { assistiveBoundModelMap[conversationId]?.first }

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
        sessions[conversationId]?.takeIf { it.isInitialized }?.state?.value

    /**
     * 全部活跃 session 的本地附件 URL 只读快照（file:// URI 字符串集合）：
     * 覆盖每个 session 内存会话态的**全部分支**节点（含工具 output/input 嵌套）、
     * MessageQueue 待发送消息、以及已取出但尚未落库的 submittingMessage。
     * 只暴露 URL 字符串，不泄漏 Session/Conversation 对象本身。
     * 供 Web 存储清理的引用保护 fail-closed 判定使用（抛异常时调用方按有引用处理）。
     */
    fun referencedFileUrlsSnapshot(): Set<String> = buildSet {
        sessions.values.forEach { session ->
            addLocalFileUrls(session.state.value)
            addQueuedFileUrls(session)
        }
    }

    private fun MutableSet<String>.addQueuedFileUrls(session: ConversationSession) {
        session.messageQueue.state.value.messages.forEach { addLocalFileUrls(it.parts) }
        session.submittingMessage?.let { addLocalFileUrls(it.parts) }
    }

    fun removeQueuedMessage(conversationId: Uuid, messageId: Uuid, recover: Boolean = false): QueuedMessage? {
        val withdrawn = sessions[conversationId]?.messageQueue?.remove(messageId)
        if (withdrawn != null) {
            if (recover) {
                // Hand off to the requesting editor's draft leases, including while the HTTP reply is in flight.
                withdrawn.parts.localFileUrls().mapNotNull(::extractUploadRelativePath).forEach {
                    filesManager.attachmentLeases.track(it)
                }
            } else cleanupQueuedAttachments(withdrawn)
        }
        dispatchNextQueuedMessage(conversationId)
        return withdrawn
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessions[conversationId]?.messageQueue?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null,
        siwcPermit: SiwcPermit? = null,
    ) {
        sessions[conversationId]?.messageQueue?.finishEdit(messageId, parts, siwcPermit)
            ?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    internal fun finishEditQueuedMessageChecked(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null,
        siwcPermit: SiwcPermit? = null,
        expectedEditToken: Uuid? = null,
    ): MessageQueue.FinishEditResult {
        val result = sessions[conversationId]?.messageQueue
            ?.finishEditWithToken(messageId, parts, siwcPermit, expectedEditToken)
            ?: return MessageQueue.FinishEditResult.NotFound
        if (result is MessageQueue.FinishEditResult.Applied) {
            result.previousForCleanup?.let(::cleanupQueuedAttachments)
            dispatchNextQueuedMessage(conversationId)
        }
        return result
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

    fun resumeMessageQueue(conversationId: Uuid, personalChat: Boolean = false) {
        val session = sessions[conversationId] ?: return
        synchronized(session) {
            val queue = session.messageQueue
            if (!personalChat && queue.state.value.messages.any { it.siwcPermit != null }) {
                throw BadRequestException(context.getString(R.string.siwc_personal_chat))
            }
            queue.resume()
            projects?.queueResumed(conversationId)
            dispatchNextQueuedMessage(conversationId)
        }
    }

    internal data class PreviewTicket(
        val conversation: Conversation,
        val settings: Settings,
        val policy: ContextPolicy,
        val parts: List<UIMessagePart>,
        val sent: ProcessedInput,
        val turn: PreparedTurn,
        val message: UIMessage,
        val overrideId: Uuid?,
        val specialistRevision: Long,
        val historyStamp: String? = null,
    )

    private class QuotedCommandException(message: String) : IllegalStateException(message)

    private val previews = LinkedHashMap<String, PreviewTicket>()

    internal fun chatPlanPermit(model: Model?): SiwcPermit? {
        if (model == null || model.findProvider(settingsStore.settingsFlow.value.providers, false) !is ProviderSetting.Siwc) return null
        return (providerManager.getProvider("siwc") as SiwcProvider).accounts.permit(model)
    }

    internal suspend fun sendPreview(
        conversationId: Uuid, content: List<UIMessagePart>, token: String, siwcPermit: SiwcPermit? = null,
        containsQuote: Boolean = false,
        scriptVisit: Uuid? = null,
        webOperation: Uuid? = null,
    ) =
        withConversationSession(conversationId) { session ->
            // initializeConversation also publishes an assistant selection, changing the settings revision.
            initializeSession(session)
            val preview = synchronized(previews) { previews.remove(token) }
            val stale = context.getString(R.string.context_preview_stale)
            require(preview != null && preview.parts == content && preview.conversation.id == conversationId) { stale }
            val current = session.state.value
            val settings = settingsStore.settingsFlow.value
            require(current.assistantId == preview.conversation.assistantId &&
                activeCharacterOf(current, settings)?.record?.revision == preview.turn.characterRevision &&
                boardSteward?.lettersFor(current, dryRun = true) == StewardRecord.of(preview.message)) { stale }
            synchronized(session) {
                val override = session.modelOverrideId.takeIf { current.cliSession == null }
                val ready = preview.conversation == session.state.value &&
                    preview.settings == settingsStore.settingsFlow.value && preview.overrideId == override &&
                    preview.policy == ContextJournal.policy(conversationId) &&
                    preview.specialistRevision == specialistRevision.get() && session.getJob() == null &&
                    session.messageQueue.state.value.messages.isEmpty() && !session.isCompressing &&
                    !current.hasPendingApproval && session.pendingCliChoices == 0
                require(ready) { stale }
                enqueueMessage(session, content, true, preview, siwcPermit, containsQuote, scriptVisit = scriptVisit, webOperation = webOperation)
            }
        }

    internal suspend fun resetProjectContext(id: Uuid) {
        stopCacheWarm(id, "Project membership changed")
        val current = sessions[id]?.state?.value ?: conversationRepo.getConversationById(id, seedBaseline = false)
        check(current?.hasPendingApproval != true)
        if (current?.cliSession != null) restartCliSession(id)
    }

    internal suspend fun startProjectTurn(
        member: ProjectMember, text: String, explicit: Boolean, turn: ProjectTurn, authorized: () -> Boolean = { true },
    ): DeliveryState {
        val id = Uuid.parse(member.conversationId)
        return withConversationSession(id) { session ->
            initializeSession(session)
            val store = projects ?: return@withConversationSession DeliveryState.LEFT
            val access = store.access(session.state.value)
            if (access?.id != member.id) return@withConversationSession DeliveryState.LEFT
            synchronized(session) {
                if (!authorized() || store.state.value.member(member.conversationId)?.id != member.id) {
                    return@synchronized DeliveryState.PENDING
                }
                val queue = session.messageQueue.state.value
                if (session.state.value.hasPendingApproval) return@synchronized DeliveryState.APPROVAL
                if (!explicit && queue.paused) return@synchronized DeliveryState.PAUSED
                val running = session.getJob()
                if (running != null) {
                    if (explicit) return@synchronized DeliveryState.FAILED
                    running.invokeOnCompletion { store.retryWake() }
                    return@synchronized DeliveryState.QUEUED
                }
                if (session.isCompressing || queue.messages.isNotEmpty()) return@synchronized DeliveryState.PENDING
                val config = settingsStore.settingsFlow.value
                val owner = config.getAssistantById(session.state.value.assistantId)
                if (owner == null || !owner.enabled) return@synchronized DeliveryState.FAILED
                if (session.state.value.cliSession == null) {
                    val model = config.findModelById(session.modelOverrideId ?: owner.chatModelId ?: config.chatModelId)
                    if (model == null || model.findProvider(config.providers) is ProviderSetting.Siwc) {
                        return@synchronized DeliveryState.FAILED
                    }
                }
                session.messageQueue.resume()
                session.messageQueue.enqueue(QueuedMessage(
                    cliEffort = session.overrideEffort, cliRevision = cliRevision(session),
                    parts = turn.attach(text), modelOverrideId = session.modelOverrideId, literalInput = true,
                ))
                dispatchNextQueuedMessage(id)
                if (session.getJob() != null) DeliveryState.AWAKE else DeliveryState.QUEUED
            }
        }
    }

    fun setPureTextWithoutTools(conversationId: Uuid, modelId: Uuid?) {
        getOrCreateSession(conversationId).pureTextModel = modelId
        modelChanges.update { it + 1 }
    }

    private fun cliRevision(session: ConversationSession): String? {
        val settings = settingsStore.settingsFlow.value
        val conversation = session.state.value
        if (conversation.cliSession != null) return null
        val id = session.modelOverrideId ?: settings.getAssistantById(conversation.assistantId)?.chatModelId ?: settings.chatModelId
        return (settings.findModelById(id)?.findProvider(settings.providers) as? ProviderSetting.AntigravityCli)?.sourceRevision
    }

    fun sendMessage(
        conversationId: Uuid, content: List<UIMessagePart>, answer: Boolean = true, siwcPermit: SiwcPermit? = null,
        containsQuote: Boolean = false,
        expectedCliAgentId: String? = null,
        expectedFreehand: Boolean? = null,
        recovery: ChatRequestRecovery? = null,
        expectedBranch: String? = null,
        scriptVisit: Uuid? = null,
        webOperation: Uuid? = null,
    ) {
        if (content.isEmptyInputMessage()) return
        skipActiveQubaguRefine(conversationId)
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
            // A pending choice can change the recipient before the queue dispatches this message.
            if (expectedFreehand != null && (session.pendingCliChoices > 0 ||
                    (session.state.value.cliSession?.isFreehandAgy == true) != expectedFreehand) ||
                expectedCliAgentId != null &&
                (session.pendingCliChoices > 0 || session.state.value.cliSession?.agentId.orEmpty() != expectedCliAgentId)
            ) throw MutationConflictException("CLI selection changed")
            if (expectedBranch != null && expectedBranch != session.state.value.selectedBranch) {
                throw MutationConflictException(context.getString(R.string.history_edit_changed))
            }
            enqueueMessage(session, content, answer, null, siwcPermit, containsQuote, recovery, expectedBranch, scriptVisit, webOperation)
        }
    }

    private fun enqueueMessage(
        session: ConversationSession,
        content: List<UIMessagePart>,
        answer: Boolean,
        preview: PreviewTicket?,
        siwcPermit: SiwcPermit?,
        containsQuote: Boolean,
        recovery: ChatRequestRecovery? = null,
        expectedBranch: String? = null,
        scriptVisit: Uuid? = null,
        webOperation: Uuid? = null,
    ) {
        if (webOperation != null && webOperation in session.acceptedWebSends) return
        val override = session.modelOverrideId.takeIf { session.state.value.cliSession == null }
        try {
            override?.let { requireOverrideModel(settingsStore.settingsFlow.value, it) }
        } catch (e: AssistiveBindingException) {
            pauseForModelError(session, e)
            throw e
        }
        val parts = collectAttachments(content)
        if (session.messageQueue.state.value.messages.isEmpty()) session.messageQueue.resume()
        session.messageQueue.enqueue(QueuedMessage(
            freehandBinding = session.state.value.queuedFreehandBinding(runtimeGate::currentEpoch),
            cliEffort = session.overrideEffort, cliRevision = cliRevision(session), recovery = recovery, expectedBranch = expectedBranch,
            scriptVisit = scriptVisit, webOperation = webOperation,
            parts = parts, answer = answer, modelOverrideId = override, siwcPermit = siwcPermit, containsQuote = containsQuote,
        ))
        if (webOperation != null) session.acceptedWebSends.add(webOperation)
        dispatchNextQueuedMessage(session.id, preview)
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
            check(!session.state.value.hasPendingApproval) { context.getString(R.string.chat_page_voice_tools_before_resume) }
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
                freehandBinding = session.state.value.queuedFreehandBinding(runtimeGate::currentEpoch),
                reply = reply,
                modelOverrideId = override, cliEffort = session.overrideEffort, cliRevision = cliRevision(session),
            ))
            dispatchNextQueuedMessage(conversationId)
        }
        return reply
    }

    private val codex: CodexProvider?
        get() = runCatching { providerManager.getProvider("codex") as? CodexProvider }.getOrNull()

    private suspend fun Model.forContextPreview(settings: Settings, conversationId: Uuid): Model {
        if (findProvider(settings.providers) !is ProviderSetting.Codex) return this
        val provider = codex ?: return this
        val dialog = provider.sessions?.get(conversationId.toString()) ?: CodexDialog()
        return dialog.previewModel(this, provider.repository.accounts.value, sessions[conversationId]?.isGenerating == true)
    }

    private fun prepareCodexQueue(session: ConversationSession, next: QueuedMessage, preview: PreviewTicket?): Job? {
        if (!next.answer || next.siwcPermit != null || session.state.value.cliSession != null) return null
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(session.state.value.assistantId) ?: settings.getCurrentAssistant()
        val model = settings.findModelById(next.modelOverrideId ?: assistant.chatModelId ?: settings.chatModelId)
            ?: return null
        val setting = model.findProvider(settings.providers) as? ProviderSetting.Codex ?: return null
        val provider = codex ?: return null
        val prepared = session.codexTurn?.takeIf { it.id == next.runId.toString() && it.modelUuid == model.id.toString() }
        if (prepared != null) {
            if (model.codexManualContext == true && model.contextLength != prepared.contextLength) {
                session.codexTurn = prepared.copy(contextLength = model.contextLength)
            }
            return null
        }

        val job = startGenerationJob(session.id, keepAliveInBackground = false) {
            try {
                val turn = provider.prepare(setting, session.id.toString(), next.runId.toString(), model, next.parts)
                synchronized(session) {
                    if (session.messageQueue.peekNext() == next) {
                        session.codexTurn = turn
                        if (preview != null) session.codexPreview = preview
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                session.messageQueue.pause()
                next.reply?.completeExceptionally(error)
                addError(error, session.id, title = context.getString(R.string.error_title_send_message))
            }
        }
        session.setJob(job)
        return job
    }

    internal suspend fun resumeCodex(id: Uuid, key: String?, once: Boolean, normal: Boolean) {
        val dialogs = codex?.sessions ?: error("Codex unavailable")
        withConversationSession(id) { session ->
            initializeSession(session)
            requireIdle(session, id, allowQueued = true)
            val updated = dialogs.edit(id.toString()) { dialog ->
                val previous = dialog.turn?.takeIf { it.paused }
                check(previous != null || dialog.conflict != null) { "No suspended Codex request" }
                dialog.copy(
                    account = if (key != null && !once) key else dialog.account,
                    turn = previous?.copy(
                        key = key ?: previous.key,
                        pinned = key != null || previous.pinned,
                        fast = !normal && previous.fast,
                    ),
                    normalOnce = normal,
                    conflict = null,
                )
            }
            synchronized(session) {
                session.codexTurn = null
                if (updated.turn?.paused == true) {
                    requireIdle(session, id, allowQueued = true)
                    continueGenerationLocked(session, null)
                } else resumeMessageQueue(id)
            }
        }
    }

    private fun dispatchNextQueuedMessage(conversationId: Uuid, preview: PreviewTicket? = null): Job? {
        if (chatToolFactory.creatorSkill?.hasDeferred(conversationId) == true) return null
        val session = sessions[conversationId] ?: return null
        synchronized(session) {
            // A pending tool approval is still part of the current turn.
            if (session.pendingCliChoices > 0) return null
            // 同一 monitor 段内检查 job 槽位与派发: getJob() != null 时绝不派发,
            // 所以 sendQueuedMessage 拿到的 previousJob 恒为 null —— 新任务天生
            // 排在前任完整结束 (含 NonCancellable 协议清理) 之后; 该方法体内仍
            // 保留 previousJob?.join() 作为统一防御 (见 sendQueuedMessage 注释)。
            if (session.getJob() != null || session.state.value.hasPendingApproval) return null
            // A running compression owns the history; sends wait in the queue until it ends.
            if (session.isCompressing) return null
            val peeked = session.messageQueue.peekNext() ?: return null
            val state = session.state.value
            if (!peeked.matchesBranch(state)) {
                session.messageQueue.pause()
                addError(MutationConflictException(context.getString(R.string.history_queue_branch_changed)), conversationId)
                return null
            }
            if (peeked.cliRevision != null && peeked.cliRevision != cliRevision(session)) {
                session.messageQueue.pause()
                addError(IllegalStateException("本机 CLI 来源已变化，请重新发送"), conversationId)
                return null
            }
            try {
                peeked.modelOverrideId?.let { requireOverrideModel(settingsStore.settingsFlow.value, it) }
                prepareCodexQueue(session, peeked, preview)?.let { return it }
                if (peeked.answer && autoCompressLocked(session, peeked)) return null
            } catch (e: AssistiveBindingException) {
                pauseForModelError(session, e)
                return null
            }
            val next = session.messageQueue.takeNext() ?: return null
            invalidateOverflowRetryLocked(session, resetQuota = true)
            session.submittingMessage = next
            session.beginMessageRun(next)
            val pendingPreview = session.codexPreview
            session.codexPreview = null
            return sendQueuedMessage(session, next, preview ?: pendingPreview?.takeIf { session.codexTurn?.id == next.runId.toString() })
        }
    }

    internal suspend fun freehandWorkspace(assistant: Assistant): WorkspaceEntity? =
        assistant.workspaceId?.let { workspaceRepository.getById(it.toString()) }?.takeIf { it.mode == WorkspaceMode.FREEHAND }

    internal suspend fun requireFreehandAgy(conversation: Conversation): WorkspaceEntity {
        val cli = checkNotNull(conversation.cliSession) { FREEHAND_AGY_UNAVAILABLE }
        val assistant = settingsStore.settingsFlow.value.getAssistantById(conversation.assistantId)
        val workspace = cli.freehandWorkspaceId?.let { workspaceRepository.getById(it) }
        check(assistant?.enabled == true && cli.belongsToFreehandWorkspace(assistant, workspace)) { FREEHAND_AGY_UNAVAILABLE }
        return checkNotNull(workspace)
    }

    private suspend fun preflightFreehandAgy(conversation: Conversation): WorkspaceEntity {
        val workspace = requireFreehandAgy(conversation)
        val agent = checkNotNull(CliAgent.find(settingsStore.settingsFlow.value, CliAgent.AGY))
        val id = workspace.id
        check(agyProfileStore != null && acpSessionManager != null) { "Antigravity 执行检查无法启动。" }
        try {
            withContext(Dispatchers.IO) {
                val dir = checkNotNull(workspaceRepository.localWorkspaceDir(id, createIfMissing = false)) { FREEHAND_AGY_UNAVAILABLE }
                check(agyGuardConfigStore.load(dir).enabled) { "请先启用 Antigravity 执行检查。" }
                if (!workspaceRepository.hasInstalledAgy(id) &&
                    agent.executable !in workspaceRepository.installedExecutables(id, listOf(agent.executable))
                ) throw CliNotInstalledException(agent, "agy")
            }
        } catch (error: Exception) {
            throw cliError(error, agent, id)
        }
        return workspace
    }

    private suspend fun readAgyAttachments(
        chat: Conversation, message: UIMessage, replacements: Map<Int, Long>? = null,
    ): List<UIMessagePart> {
        if (message.parts.none { it.agyFileUrl != null }) return message.parts
        return withContext(Dispatchers.IO) {
            val assistant = settingsStore.settingsFlow.value.getAssistantById(chat.assistantId)
            val workspace = assistant?.workspaceId?.toString()
            val root = if (workspace != null && message.parts.any { it.workspacePath != null }) {
                try {
                    workspaceRepository.localFilesDir(workspace)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: java.io.IOException) {
                    null
                }
            } else null
            val scope = if (chat.workspaceCwdScoped) WorkspaceFilesScope.normalize(chat.workspaceCwd) else null
            val uploads = listOf(filesManager.uploadDir())
            val selected = message.parts.mapIndexed { index, part ->
                val url = part.agyFileUrl ?: return@mapIndexed part
                val type = when (part) {
                    is UIMessagePart.Image -> "image/*"
                    is UIMessagePart.Audio -> "audio/*"
                    is UIMessagePart.Video -> "video/*"
                    is UIMessagePart.Document -> part.mime
                    else -> return@mapIndexed part
                }
                val name = (part as? UIMessagePart.Document)?.fileName ?: part.workspacePath?.substringAfterLast('/')
                    ?: url.substringAfterLast('/').substringBefore('?')
                val workspaceFile = if (part.workspacePath != null && root != null) {
                    runCatching { freehandAttachmentFile(part, root, scope) }.getOrNull()
                } else null
                val local = resolveSafeLocalFile(url, uploads)
                val file = if (part.workspacePath == null) local else workspaceFile
                val digest = file?.let { runCatching { it.attachmentDigest() }.getOrNull() }
                if (replacements == null) return@mapIndexed part.identifiedFile(digest)
                val expected = part.agyFileDigest
                if (digest != null && (expected == null || digest == expected)) return@mapIndexed part
                val match = if (expected == null) null else chat.getMessageNodeByMessageId(message.id)?.messages
                    ?.asSequence()?.mapNotNull { it.parts.getOrNull(index)?.agyFileUrl }
                    ?.distinct()?.mapNotNull { resolveSafeLocalFile(it, uploads) }
                    ?.firstOrNull { runCatching { it.attachmentDigest() }.getOrNull() == expected }
                if (match != null && (part is UIMessagePart.Image || part is UIMessagePart.Audio)) {
                    return@mapIndexed part.identifiedFile(expected, match.toUri().toString())
                }
                val upload = replacements[index]?.let { filesManager.resolveUploadEntity(it) }
                    ?: throw MissingAgyFile(index, name, type)
                val (entity, replacement) = upload
                if (part !is UIMessagePart.Document && !entity.mimeType.startsWith(type.substringBefore('/') + "/")) {
                    throw MissingAgyFile(index, name, type)
                }
                val attached = part.identifiedFile(replacement.attachmentDigest(), replacement.toUri().toString())
                if (attached is UIMessagePart.Document) attached.copy(fileName = entity.displayName, mime = entity.mimeType)
                else attached
            }
            if (replacements == null || selected == message.parts) return@withContext selected
            val imported = if (chat.cliSession?.isFreehandAgy == true) {
                prepareFreehandAgyAttachments(chat, requireFreehandAgy(chat), selected)
            } else importAttachmentsIntoScope(selected, chat, checkNotNull(assistant))
            collectAttachments(imported)
        }
    }

    private suspend fun prepareFreehandAgyAttachments(
        conversation: Conversation,
        workspace: WorkspaceEntity,
        parts: List<UIMessagePart>,
    ): List<UIMessagePart> = withContext(Dispatchers.IO) {
        val cwd = WorkspaceFilesScope.normalize(conversation.workspaceCwd)
        val scope = cwd.takeIf { conversation.workspaceCwdScoped }
        val files = checkNotNull(workspaceRepository.localFilesDir(workspace.id)) { FREEHAND_AGY_UNAVAILABLE }
        val uploads = listOf(filesManager.uploadDir())
        parts.map { part ->
            val url = when (part) {
                is UIMessagePart.Document -> part.url
                is UIMessagePart.Image -> part.url
                is UIMessagePart.Audio -> part.url
                is UIMessagePart.Video -> part.url
                else -> return@map part
            }
            if (part.workspacePath != null) {
                freehandAttachmentFile(part, files, scope)
                return@map part
            }
            val file = checkNotNull(resolveSafeLocalFile(url, uploads)) { "附件已失效或无法访问，请重新选择。" }
            if (part is UIMessagePart.Image || part is UIMessagePart.Audio) return@map part
            val name = if (part is UIMessagePart.Document) part.fileName else file.name
            val path = file.inputStream().use {
                workspaceRepository.importFile(workspace.id, me.rerere.workspace.WorkspaceStorageArea.FILES,
                    cwd.orEmpty(), name.substringAfterLast('/').substringAfterLast('\\'), it).path
            }
            val meta = JsonObject(part.metadata.orEmpty() +
                (me.rerere.rikkihub.data.workspace.WORKSPACE_PATH_METADATA_KEY to JsonPrimitive("/workspace/$path")))
            when (part) {
                is UIMessagePart.Document -> part.copy(metadata = meta)
                is UIMessagePart.Video -> part.copy(metadata = meta)
                else -> part
            }
        }
    }

    private suspend fun freehandExecutor(
        workspace: WorkspaceEntity, conversation: Conversation, assistant: Assistant, model: Model,
    ) = FreehandBashExecutor.create(
        context.noBackupFilesDir, filesManager.uploadDir(), workspaceRepository, workspace, conversation, model, assistant,
    ) {
        val live = sessions[conversation.id]?.state?.value ?: conversation
        live.assistantId == conversation.assistantId && live.workspaceCwd == conversation.workspaceCwd &&
            live.workspaceCwdScoped == conversation.workspaceCwdScoped && live.cliSession == null &&
            settingsStore.settingsFlow.value.getAssistantById(live.assistantId)?.workspaceId == assistant.workspaceId
    }

    // 调用约定: 在 synchronized(session) 内 (见 dispatchNextQueuedMessage),
    // 因此下面的 getJob() 与派发检查处于同一 monitor 段, 满足排序不变量
    // 的前任快照语义。
    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage, preview: PreviewTicket?): Job {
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
            scriptVisit = queued.scriptVisit,
        ) {
            var preparingFreehand = false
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
                if (!queued.matchesBranch(currentConversation)) {
                    throw MutationConflictException(context.getString(R.string.history_queue_branch_changed))
                }
                val settings = settingsStore.settingsFlow.first()
                val policy = ContextJournal.cliPolicy(conversationId, currentConversation.cliSession?.agentId)
                val projected = policy.project(currentConversation)
                val assistant = if (queued.literalInput) {
                    settings.assistiveAssistant(currentConversation.assistantId.toString())
                        ?: throw AssistiveBindingException(context.getString(R.string.assistive_instruction_assistant_missing))
                } else {
                    settings.getAssistantById(currentConversation.assistantId) ?: settings.getCurrentAssistant()
                }
                val overrideModel = queued.modelOverrideId?.let { requireOverrideModel(settings, it) }
                val cli = currentConversation.cliSession != null && !queued.literalInput
                // 快捷指令原样发送，不带总管的信
                val freehandWorkspace = if (cli || queued.literalInput) null else freehandWorkspace(assistant)
                val freehandAgy = currentConversation.cliSession?.isFreehandAgy == true
                val freehand = freehandWorkspace != null || freehandAgy
                preparingFreehand = freehand || queued.freehandBinding != null
                val binding = currentConversation.queuedFreehandBinding(runtimeGate::currentEpoch)
                check(queued.freehandBinding?.copy(
                    policyEpoch = binding?.policyEpoch,
                    permissionMode = binding?.permissionMode ?: queued.freehandBinding.permissionMode,
                ) == binding && !(queued.literalInput && freehandAgy)) {
                    FREEHAND_AGY_UNAVAILABLE
                }
                if (!freehand && !queued.literalInput) projects?.userActivity(conversationId, stopped = false)
                val letters = if (queued.literalInput) null else boardSteward?.lettersFor(currentConversation)
                var prepared = preview?.turn
                var executor: FreehandBashExecutor? = null
                if (preview != null) {
                    val stamp = preview.historyStamp?.let { withContext(Dispatchers.IO) {
                        acpSessionManager?.history?.previewStamp(conversationId)
                    } }
                    require(preview.historyStamp == stamp && preview.conversation.cliSession == currentConversation.cliSession &&
                        preview.settings == settings && preview.policy == policy &&
                        preview.conversation.currentMessages == currentConversation.currentMessages &&
                        StewardRecord.of(preview.message) == letters &&
                        preview.turn.freehandMode == freehand &&
                        (freehand || activeCharacterOf(currentConversation, settings)?.record?.revision == preview.turn.characterRevision)
                    ) { context.getString(R.string.context_preview_stale) }
                }
                val userMessageId = preview?.message?.id ?: Uuid.random()
                val newConversation = if (freehandWorkspace != null) {
                    val resolved = policy.assistant(assistant)
                    val message = preview?.message ?: UIMessage(
                        id = userMessageId, role = MessageRole.USER, parts = StewardRecord.attach(DiceRecord.strip(content), letters),
                        chatModelOverrideId = queued.modelOverrideId,
                    )
                    if (answer) {
                        val model = overrideModel ?: settings.findModelById(resolved.chatModelId ?: settings.chatModelId)
                            ?: error("请选择支持工具调用的模型。")
                        val runtime = freehandExecutor(freehandWorkspace, currentConversation, resolved, model)
                        val snapshot = toolSnapshotProviderFor(conversationId, assistant.id, assistant.workspaceId, model,
                            queued.modelOverrideId, settings.promptTexts(resolved), settings.promptTexts(null),
                            resolved, preview = currentConversation)().withProviderWireToolRenames(
                            checkNotNull(model.findProvider(settings.providers)) { "模型服务不可用。" }, settings.toolOverrides,
                        )
                        val wire = snapshot.wirePolicy?.freehandCommandName
                        val history = projected.currentMessages + message
                        val turn = prepared ?: prepareTurn(currentConversation, resolved, model, history,
                            GenerationType.NORMAL, commit = false, freehandMode = true)
                        turn.build(runtime.project(history, wire, readOnly = true), runtime.prompt(wire, snapshot.tools))
                        prepared = turn
                        executor = runtime
                    }
                    currentConversation.copy(messageNodes = currentConversation.messageNodes + message.toMessageNode())
                } else if (freehandAgy) {
                    val stripped = if (answer) CliInput.markAgyCommand(content, DiceRecord.strip(content)) else DiceRecord.strip(content)
                    val parts = if (answer) prepareFreehandAgyAttachments(
                        currentConversation, requireFreehandAgy(currentConversation), stripped,
                    ) else stripped
                    val message = UIMessage(id = userMessageId, role = MessageRole.USER, parts = StewardRecord.attach(parts, letters))
                    if (answer && prepared == null) {
                        val resolved = policy.assistant(assistant)
                        prepared = prepareTurn(currentConversation, resolved, cliVirtualModel(currentConversation.cliSession),
                            (projected.activeHistory() + message).limitContext(resolved.contextMessageLimit),
                            GenerationType.NORMAL, commit = false, freehandMode = true)
                    }
                    if (answer) CliTavernAdapter.buildFreehandStablePromptDetailed(checkNotNull(prepared))
                    check(binding == session.state.value.queuedFreehandBinding(runtimeGate::currentEpoch)) {
                        FREEHAND_AGY_UNAVAILABLE
                    }
                    if (answer) requireFreehandAgy(currentConversation)
                    currentConversation.copy(messageNodes = currentConversation.messageNodes + message.toMessageNode())
                } else if (cli) {
                    if (answer) {
                        val (wsId, _) = resolveCliWorkspace(assistant, settings)
                        if (workspaceRepository.getById(wsId)?.remoteEnabled == true) {
                            throw CliRemoteWorkspaceUnsupportedException(
                                context.getString(R.string.cli_error_remote_workspace),
                            )
                        }
                    }
                    val cliModel = cliVirtualModel(currentConversation.cliSession)
                    val sent = preview?.sent ?: queued.processInput {
                        tavernInput.processSend(
                            parts = content,
                            assistant = assistant,
                            settings = settings,
                            model = cliModel,
                            conversationId = conversationId,
                            metadata = currentConversation.tavernMetadata,
                            variableOverrides = policy.variables,
                            history = projected.currentMessages.afterContextClear(),
                            ownMacros = RikkihubMacros.resolvers(context, settings, cliModel, assistant),
                            character = activeCharacterOf(currentConversation, settings),
                            dice = DiceRecord.selected(assistant, settings, currentConversation.diceIds),
                        )
                    }
                    // Evaluate macros exactly once. Never promote a quotation to a command after input processing.
                    if (queued.containsQuote && CliInput.promotedCommand(content, sent.parts)) {
                        throw QuotedCommandException(context.getString(R.string.tablet_quote_command))
                    }
                    sent.globalVariables?.let { updated ->
                        settingsStore.update { it.copy(tavern = it.tavern.copy(globalVariables = updated)) }
                    }
                    currentConversation.copy(
                        messageNodes = currentConversation.messageNodes + UIMessage(
                            id = userMessageId,
                            createdAt = preview?.message?.createdAt ?: Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                            role = MessageRole.USER,
                            parts = StewardRecord.attach(
                                importAttachmentsIntoScope(
                                    if (answer && currentConversation.cliSession.agentId == CliAgent.AGY) {
                                        CliInput.markAgyCommand(content, sent.parts)
                                    } else sent.parts,
                                    currentConversation, assistant,
                                ),
                                letters,
                            ),
                        ).toMessageNode(),
                        tavernMetadata = sent.metadata ?: currentConversation.tavernMetadata,
                    )
                } else {
                    // 用户输入先过 USER_INPUT 正则再求宏，结果存进消息（宏求值有副作用：变量写进会话/设置）
                    val sent = preview?.sent ?: queued.processInput {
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
                            variableOverrides = policy.variables,
                            history = projected.currentMessages.afterContextClear(),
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
                    val processedContent = StewardRecord.attach(
                        attachFirstMessageFileSnapshot(
                            importAttachmentsIntoScope(sent.parts, currentConversation, assistant),
                            currentConversation, assistant,
                        ),
                        letters,
                    )
                    currentConversation.copy(
                        messageNodes = currentConversation.messageNodes + UIMessage(
                            id = userMessageId,
                            createdAt = preview?.message?.createdAt ?: Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                            role = MessageRole.USER,
                            parts = processedContent,
                            literalInput = queued.literalInput,
                            chatModelOverrideId = queued.modelOverrideId,
                        ).toMessageNode(),
                        tavernMetadata = sent.metadata ?: currentConversation.tavernMetadata,
                    )
                }
                val submitted = if (currentConversation.cliSession?.agentId == CliAgent.AGY) {
                    val node = newConversation.messageNodes.last()
                    val stamped = node.currentMessage.copy(
                        parts = readAgyAttachments(newConversation, node.currentMessage),
                        cliHistoryStatus = if (answer) node.currentMessage.cliHistoryStatus else "unsent",
                    )
                    newConversation.copy(messageNodes = newConversation.messageNodes.dropLast(1) +
                        node.copy(messages = listOf(stamped)))
                } else newConversation
                persistConversationUpdate(conversationId, webOperation = queued.webOperation) { current ->
                    if (!queued.matchesBranch(current)) {
                        throw MutationConflictException(context.getString(R.string.history_queue_branch_changed))
                    }
                    submitted
                }
                // Only a saved message has delivered its letters; if saving failed, the next message takes them.
                letters?.let { boardSteward?.markDelivered(it, userMessageId) }
                session.submittingMessage = null

                // 开始补全
                if (answer) {
                    if (cli) {
                        handleCliMessageComplete(conversationId, previewTurn = prepared, draft = content, historyStamp = preview?.historyStamp)
                    } else handleMessageComplete(conversationId, reusePreparedTurn = prepared, draft = content,
                        siwcPermit = queued.siwcPermit, assisted = queued.literalInput, preparedFreehand = executor)
                }
                if (!answer || cli) session.discardMessageRun(queued.runId)

                queued.reply?.completeWith(runCatching {
                    val messages = session.state.value.currentMessages
                    check(!session.messageQueue.userPaused) { context.getString(R.string.chat_page_voice_generation_failed) }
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
                    if ((preview != null || e is AssistiveBindingException || e is CliRemoteWorkspaceUnsupportedException ||
                            e is QuotedCommandException || preparingFreehand ||
                            e is MutationConflictException && queued.expectedBranch != null) &&
                        session.submittingMessage?.id == queued.id
                    ) {
                        session.messageQueue.returnToFront(queued)
                    }
                    if (session.state.value.cliSession?.agentId != CliAgent.AGY) session.messageQueue.pause()
                    else if (session.messageQueue.state.value.messages.firstOrNull()?.id == queued.id) {
                        session.messageQueue.holdForChoice { it.id == queued.id }
                    }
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

    suspend fun reviseFromReport(
        conversationId: Uuid,
        reportId: String,
        selected: Set<Int>? = null,
    ): Boolean = withConversationSession(conversationId) { session ->
        val engine = boardSteward ?: return@withConversationSession false
        initializeSession(session)
        val report = engine.findReport(conversationId, reportId) ?: return@withConversationSession false
        val current = session.state.value
        if (current.cliSession?.isFreehandAgy == true) return@withConversationSession false
        val route = engine.route(current) ?: return@withConversationSession false
        val config = route.config
        if (!config.mainAware || !route.acceptsDestination(report.target) || !report.isCurrent(current) ||
            report.summary(selected).isBlank()
        ) return@withConversationSession false
        val messages = current.currentMessages
        val projected = ContextJournal.policy(conversationId).project(current)
        if (projected.currentMessages.takeLast(2).map { it.id } != messages.takeLast(2).map { it.id }) {
            return@withConversationSession false
        }
        val draft = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
            ?: return@withConversationSession false
        if (messages.getOrNull(messages.size - 2)?.role != MessageRole.USER) return@withConversationSession false
        val revision = CompanionRevision(
            report.id, automatic = false, round = 0, limit = 0, originalId = report.anchor, complete = false,
        )
        val request = RevisionRequest(report, revision, draft.toText(), selected)
        currentCoroutineContext().ensureActive()
        synchronized(session) {
            if (session.getJob() != null || managementBusyReason(conversationId) != null ||
                specialistApprovals.pending.value.any { it.conversationId == conversationId.toString() } ||
                session.state.value !== current
            ) return@synchronized false
            val job = launchGenerationJob(conversationId) {
                try {
                    val latest = session.state.value
                    if (!report.isCurrent(latest) || engine.route(latest)?.identity != route.identity) return@launchGenerationJob
                    session.discardMessageRun()
                    session.replyMessageId.value = null
                    clearConversationErrors(conversationId)
                    if (current.cliSession != null) {
                        handleCliMessageComplete(conversationId, request)
                    } else {
                        handleMessageComplete(
                            conversationId, messageRange = 0..<current.messageNodes.lastIndex,
                            generationType = GenerationType.REGENERATE, dryRunTurnPreparation = true, revision = request,
                        )
                    }
                    _generationDoneFlow.emit(conversationId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    addError(error, conversationId, title = context.getString(R.string.error_title_regenerate_message))
                }
            }
            session.setJob(job)
            true
        }
    }

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true,
        siwcPermit: SiwcPermit? = null,
        recovery: ChatRequestRecovery? = null,
        includeOnce: Boolean = false,
        operationId: Uuid? = null,
        scriptVisit: Uuid? = null,
    ) = synchronized(getOrCreateSession(conversationId)) {
        regenerateAtMessageLocked(getOrCreateSession(conversationId), message, regenerateAssistantMsg, siwcPermit = siwcPermit, recovery = recovery, includeOnce = includeOnce, operationId = operationId, scriptVisit = scriptVisit)
    }

    private fun regenerateAtMessageLocked(
        session: ConversationSession,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true,
        reusePreparedTurn: PreparedTurn? = null,
        dryRunTurnPreparation: Boolean = false,
        siwcPermit: SiwcPermit? = null,
        recovery: ChatRequestRecovery? = null,
        includeOnce: Boolean = false,
        operationId: Uuid? = null,
        scriptVisit: Uuid? = null,
        repaired: List<UIMessagePart>? = null,
    ) {
        val conversationId = session.id
        requireNotCompressing(session)
        val previousJob = session.getJob()
        val state = session.state.value
        val question = if (state.cliSession?.agentId == CliAgent.AGY) {
            val running = activeRegenerations[conversationId]
            val source = running?.original ?: state
            val target = source.agyQuestion(message) ?: return
            val permitted = if (includeOnce) source.excludedAgyQuestion(target) else emptySet()
            if (running?.question == target.id && !running.reroll && running.includeOnce == permitted) return
            if (previousJob?.isActive == true) throw ConversationBusyException(conversationId.toString(), listOf("GENERATING"))
            activeRegenerations[conversationId] = Regeneration(source, target.id, permitted, operationId ?: Uuid.random(), message.id)
            target
        } else null

        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = message.role == MessageRole.USER || regenerateAssistantMsg,
            scriptVisit = scriptVisit,
        ) {
            try {
                previousJob?.join()
                session.discardMessageRun()
                if (message.role == MessageRole.USER || regenerateAssistantMsg) {
                    clearConversationErrors(conversationId)
                }
                session.replyMessageId.value = null
                val conversation = session.state.value

                if (message.role == MessageRole.USER || regenerateAssistantMsg) {
                    val index = conversation.messageNodes.indexOf(conversation.getMessageNodeByMessage(message))
                    val target = if (message.role == MessageRole.USER) index else index - 1
                    val original = question ?: conversation.messageNodes.getOrNull(target)?.currentMessage
                    val policy = if (question != null) turnPolicy(conversation) else ContextJournal.policy(conversation.id)
                    if (original != null && (original.id.toString() in policy.excluded ||
                            original.id.toString() in policy.invalidated || original.projectTemporary(policy)?.projectTools(policy) == null)) {
                        error(context.getString(R.string.ctx_excluded_retry))
                    }
                }
                if (conversation.cliSession != null && (message.role == MessageRole.USER || regenerateAssistantMsg)) {
                    // 截断历史落库前先校验本地工作区/全局共享环境：避免远程工作区截断历史后再报错，同时修复纯聊 CLI 重生成
                    val settings = settingsStore.settingsFlow.first()
                    val assistant = settings.getAssistantById(conversation.assistantId)
                    resolveCliWorkspace(assistant, settings)
                    val nodeIndex = conversation.messageNodes.indexOfFirst { it.currentMessage.id == (question ?: message).id }
                    val keep = if ((question ?: message).role == MessageRole.USER) nodeIndex + 1 else nodeIndex
                    if (keep <= 0 || conversation.messageNodes[keep - 1].role != MessageRole.USER) {
                        throw MutationConflictException("CLI request changed")
                    }
                    val input = conversation.messageNodes.take(keep).toMutableList()
                    val last = input.last()
                    val carriedNodesForTarget = if (conversation.cliSession.agentId == CliAgent.AGY) {
                        conversation.cliSession.agyCarriedByQuestion[last.id.toString()].orEmpty().toSet()
                    } else emptySet()
                    if (carriedNodesForTarget.isNotEmpty()) {
                        for (i in 0 until input.lastIndex) {
                            val node = input[i]
                            if (node.id.toString() in carriedNodesForTarget) {
                                input[i] = node.copy(messages = node.messages.map {
                                    if (it.id == node.currentMessage.id) it.copy(cliHistoryStatus = "unsent") else it
                                })
                            }
                        }
                    }
                    if (repaired != null) {
                        val revised = last.currentMessage.copy(id = Uuid.random(), parts = repaired, cliHistoryStatus = null)
                        input[input.lastIndex] = last.copy(messages = last.messages + revised, selectIndex = last.messages.size)
                    } else if (last.currentMessage.cliHistoryStatus == "unsent") {
                        input[input.lastIndex] = last.copy(messages = last.messages.map {
                            if (it.id == last.currentMessage.id) it.copy(cliHistoryStatus = null) else it
                        })
                    }
                    val candidate = conversation.copy(messageNodes = input)
                    val regenerate = message.role != MessageRole.USER ||
                        conversation.messageNodes.getOrNull(keep)?.currentMessage?.role == MessageRole.ASSISTANT
                    val questionAlreadyInNative = conversation.cliSession.agentId == CliAgent.AGY &&
                        keep == conversation.messageNodes.size &&
                        repaired == null &&
                        last.currentMessage.cliHistoryStatus != "unsent" &&
                        conversation.cliSession.acpSessionId != null &&
                        !conversation.cliSession.needsHistorySeed &&
                        run {
                            val cli = conversation.cliSession
                            val policy = ContextJournal.cliPolicy(conversation.id, cli.agentId)
                            val projected = policy.project(conversation).withoutProjectHistory().withoutPendingHistory()
                            val previous = projected.cliHistoryMessages()
                            val prior = previous.dropLast(1)
                            previous.lastOrNull()?.id == last.currentMessage.id &&
                                cli.historyFingerprint != CliPrompts.historyFingerprint(
                                    prior.withoutOldProjectCalls().filterNot(cli::awaitingHistory),
                                )
                        }
                    if (conversation.cliSession.agentId == CliAgent.AGY &&
                        (keep < conversation.messageNodes.size || repaired != null || questionAlreadyInNative)
                    ) {
                        replaceCliReply(session, conversation, candidate, retry = true, regenerate = regenerate)
                    } else {
                        saveConversation(conversationId, candidate)
                        handleCliMessageComplete(
                            conversationId, retry = keep < conversation.messageNodes.size,
                            generationType = if (regenerate) GenerationType.REGENERATE else GenerationType.NORMAL,
                        )
                    }
                } else if (message.role == MessageRole.USER) {
                    withContext(recovery ?: kotlin.coroutines.EmptyCoroutineContext) {
                        regenerateAfterUserMessage(conversationId, conversation, message, reusePreparedTurn, dryRunTurnPreparation, siwcPermit)
                    }
                } else {
                    if (regenerateAssistantMsg) {
                        val node = conversation.getMessageNodeByMessage(message)
                        val nodeIndex = conversation.messageNodes.indexOf(node)
                        handleMessageComplete(conversationId, messageRange = 0..<nodeIndex, generationType = GenerationType.REGENERATE, siwcPermit = siwcPermit)
                    } else {
                        saveConversation(conversationId, conversation)
                    }
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (question == null) session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }

        if (question != null) trackRegeneration(conversationId, job)
        session.setJob(job)
    }

    /** The new path is live for approvals. Disk retains the original selection until the reply commits. */
    private class CliReplacement(val original: Conversation, val input: List<MessageNode>) {
        val viewId = Uuid.random()
        var globals: AgyVariableChange? = null
        var pending: String? = null
        val durableCli get() = original.cliSession?.let { cli ->
            if (pending == null) cli else cli.copy(agyPendingTurn = pending, agyUnsettled = cli.pendingTurns())
        }
        fun matches(current: Conversation, replyId: Uuid?): Boolean {
            val nodes = current.messageNodes
            return current.generation == original.generation && current.assistantId == original.assistantId &&
                (nodes.size == input.size || nodes.size == input.size + 1 && nodes.last().currentMessage.id == replyId) &&
                input.indices.all { index ->
                    val from = input[index]
                    val to = nodes[index]
                    from === to || from.id == to.id && from.currentMessage.id == to.currentMessage.id &&
                        from.currentMessage.parts == to.currentMessage.parts
                }
        }

        fun recover(current: Conversation, interrupted: String): Conversation {
            val nodes = original.messageNodes.toMutableList()
            for (index in input.indices) {
                val node = current.messageNodes[index]
                if (node.currentMessage.id == nodes[index].currentMessage.id) nodes[index] = node
            }
            val candidate = current.messageNodes.getOrNull(input.size)?.currentMessage
            if (candidate != null && !isSilentCliReply(candidate)) {
                val reply = AcpParts.finishTools(candidate, interrupted).copy(
                    cliHistoryStatus = "uncertain",
                    stopReason = candidate.stopReason ?: MessageStopReason.INCOMPLETE,
                )
                val old = nodes.getOrNull(input.size)
                if (old?.role == MessageRole.ASSISTANT) {
                    nodes[input.size] = old.copy(messages = old.messages + reply)
                } else {
                    nodes.add(input.size, reply.toMessageNode())
                }
            }
            return current.copy(messageNodes = nodes, tavernMetadata = original.tavernMetadata, cliSession = durableCli)
        }
    }

    private suspend fun prepareAgyReply(original: Conversation, input: Conversation): ConversationCliSession {
        val cli = checkNotNull(original.cliSession)
        val sid = cli.acpSessionId ?: return cli
        if (activeRegenerations[original.id]?.includeOnce?.isNotEmpty() == true ||
            cli.needsHistorySeed || !ownsAgyHistory(original)
        ) return cli.rebuildHistory()
        val policy = ContextJournal.cliPolicy(original.id, cli.agentId)
        val source = policy.project(original).withoutProjectHistory()
        val targetNode = original.messageNodes[input.messageNodes.lastIndex]
        val target = targetNode.currentMessage
        val priorNodeIds = input.messageNodes.dropLast(1).mapTo(hashSetOf()) { it.id.toString() }
        val targetCarriedNodes = cli.agyCarriedByQuestion[targetNode.id.toString()].orEmpty().toSet()
        val targetCarriedMsgIds = input.messageNodes.dropLast(1)
            .filter { it.id.toString() in targetCarriedNodes }
            .flatMap { it.messages }
            .mapTo(hashSetOf()) { it.id.toString() }
        val trimmedCarriedByQuestion = cli.agyCarriedByQuestion
            .filterKeys { it in priorNodeIds && it != targetNode.id.toString() }
            .mapValues { (_, list) -> list.filter { it in priorNodeIds && it !in targetCarriedNodes } }
            .filterValues { it.isNotEmpty() }
        val priorKeptMsgIds = input.messageNodes.dropLast(1)
            .filterNot { it.id.toString() in targetCarriedNodes }
            .flatMap { it.messages }
            .mapTo(hashSetOf()) { it.id.toString() }
        val trimmedCarried = cli.agyCarried.filterTo(mutableSetOf()) { it in priorKeptMsgIds && it !in targetCarriedMsgIds }
        val prior = policy.project(input).withoutProjectHistory().withoutPendingHistory().cliHistoryMessages()
            .dropLast(1)
            .filterNot { it.id.toString() in targetCarriedMsgIds }
        val layout = AgyHistoryEdit(source, source, omitLastQuestion = false)
        val host = checkNotNull(cli.hostKey)
        return try {
            checkNotNull(acpSessionManager).retireForRevision(original.id, sid)
            withContext(Dispatchers.IO) {
                val linux = if (cli.agyRevision == null) checkNotNull(workspaceRepository.localLinuxDir(host))
                    else agyRevisions.linux(original.id, cli)
                val window = if (cli.agyRevision != null) {
                    agyRevisions.verifyReplayPrefix(linux, sid, checkNotNull(cli.agyRevisionProof))
                    agyRevisions.window(original.id, cli)
                } else null
                val turns = agyRevisions.userTurns(linux, sid, window)
                val keep = layout.turnsBefore(target.id, turns)
                if (keep == 0 && prior.isEmpty()) return@withContext cli.reset().copy(
                    agyUnsettled = cli.pendingTurns(),
                    agyQuestionByAnswer = cli.agyQuestionByAnswer,
                )
                if (keep == 0 && prior.isNotEmpty()) return@withContext cli.rebuildHistory()
                val entries = layout.nativeRows(turns, false) { error("Unchanged history") }
                val key = agyRevisions.prepare(original.id, cli, linux, entries, keepTurns = keep)
                val staged = cli.copy(
                    agyRevision = key, agyRevisionPending = true,
                    agyCarried = trimmedCarried,
                    agyCarriedByQuestion = trimmedCarriedByQuestion,
                    historyFingerprint = CliPrompts.historyFingerprint(prior.withoutOldProjectCalls().filterNot(cli::awaitingHistory)),
                    lastPromptTokens = null,
                )
                staged.copy(agyRevisionProof = agyRevisions.replayProof(agyRevisions.linux(original.id, staged), sid))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (ownsAgyHistory(original) &&
                error !is java.nio.file.NoSuchFileException &&
                error !is java.io.FileNotFoundException
            ) throw error
            Log.i(TAG, "Rebuilding AGY prefix before dispatch: ${error.javaClass.simpleName}")
            cli.rebuildHistory()
        }
    }

    private suspend fun replaceCliReply(
        session: ConversationSession,
        original: Conversation,
        candidate: Conversation,
        retry: Boolean,
        regenerate: Boolean,
        rolledGlobals: JsonObject? = null,
    ) {
        val prepared = prepareAgyReply(original, candidate)
        val replacement = CliReplacement(original, candidate.messageNodes)
        replacement.globals = AgyVariableChange.between(settingsStore.settingsFlow.value.tavern.globalVariables, rolledGlobals)
        session.withPersistence {
            synchronized(session) {
                if (session.state.value !== original || cliReplacements.putIfAbsent(session, replacement) != null) {
                    throw MutationConflictException("CLI conversation changed")
                }
                invalidateOverflowRetryLocked(session)
                session.replaceConversation(candidate)
                session.updateState { it.copy(cliSession = prepared) }
            }
        }
        try {
            handleCliMessageComplete(
                session.id, retry = retry,
                generationType = if (regenerate) GenerationType.REGENERATE else GenerationType.NORMAL,
            )
            if (!cliReplacements.containsKey(session)) settleAgyVariables(session)
        } finally {
            withContext(NonCancellable) {
                val rollback = session.withPersistence {
                    if (!cliReplacements.remove(session, replacement)) return@withPersistence false
                    session.updateState { current ->
                        if (replacement.matches(current, session.replyMessageId.value)) {
                            replacement.recover(current, context.getString(R.string.cli_tool_interrupted))
                        } else current
                    }
                    true
                }
                if (rollback && replacement.pending == null && prepared.agyRevision != null && prepared.agyRevision != original.cliSession?.agyRevision) {
                    withContext(Dispatchers.IO) { agyRevisions.discard(original.id, prepared.agyRevision) }
                }
            }
        }
    }

    private suspend fun settleAgyVariables(session: ConversationSession) {
        val current = session.state.value
        val cli = current.cliSession ?: return
        val change = cli.agyVariableChange?.let { JsonInstant.decodeFromString<AgyVariableChange>(it) } ?: return
        settingsStore.update { it.copy(tavern = it.tavern.copy(globalVariables = change.apply(it.tavern.globalVariables))) }
        commitCliSession(session, current, cli.copy(agyVariableChange = null))
    }

    private fun Conversation.withAgyReply(keep: Int, finished: Conversation): Conversation {
        val tail = messageNodes.drop(keep)
        val answer = tail.firstOrNull { !isAgyLocalCommand(it.currentMessage.id) }?.takeIf {
            it.role == MessageRole.ASSISTANT && agyQuestion(it.currentMessage)?.id == messageNodes[keep - 1].currentMessage.id
        }
        val newReply = finished.messageNodes.last()
        val reply = if (answer == null) newReply else {
            val previous = answer.messages.filterNot { it.id == newReply.currentMessage.id }
            answer.copy(messages = previous + newReply.currentMessage, selectIndex = previous.size)
        }
        val retained = tail.mapNotNull { node ->
            if (node === answer) return@mapNotNull null
            if (isAgyLocalCommand(node.currentMessage.id)) return@mapNotNull node
            val actions = node.messages.flatMap { it.getTools() }.filter { AcpParts.unconfirmedWorkspace(it) != null }
                .distinctBy { it.toolCallId }
            if (actions.isEmpty()) null else UIMessage(role = MessageRole.ASSISTANT, parts = actions,
                cliHistoryStatus = "action").toMessageNode()
        }
        return finished.copy(messageNodes = finished.messageNodes.take(keep) + reply + retained)
    }

    private suspend fun saveCliReply(session: ConversationSession, finished: Conversation, complete: Boolean): Boolean {
        val replacement = cliReplacements[session]
        if (replacement == null || !complete) {
            val operations = activeRegenerations[session.id]?.requests.orEmpty()
            if (replacement == null && complete && operations.isNotEmpty()) {
                adoptDurableVersion(session.id, conversationRepo.updateConversation(finished, agyOperations = operations))
            } else persistConversationSnapshot(finished)
            if (replacement == null && (finished.cliSession != session.state.value.cliSession ||
                    finished.messageNodes != session.state.value.messageNodes)) {
                session.updateState { it.copy(messageNodes = finished.messageNodes, cliSession = finished.cliSession) }
            }
            if (replacement == null && complete) {
                activeRegenerations[session.id]?.published = true
                if (finished.cliSession?.agentId == CliAgent.AGY) pruneAgyHistory(finished)
            }
            return replacement == null
        }
        if (!replacement.matches(finished, session.replyMessageId.value)) throw MutationConflictException("CLI reply changed")
        val published = replacement.original.withAgyReply(replacement.input.size, finished.copy(
            cliSession = finished.cliSession?.copy(agyVariableChange = replacement.globals?.let { JsonInstant.encodeToString(it) }),
        ))
        val version = conversationRepo.updateConversation(published,
            agyOperations = activeRegenerations[session.id]?.requests.orEmpty())
        session.updateState { it.copy(messageNodes = published.messageNodes, cliSession = published.cliSession) }
        adoptDurableVersion(session.id, version)
        activeRegenerations[session.id]?.published = true
        cliReplacements.remove(session, replacement)
        pruneAgyHistory(published)
        checkFilesDelete(published, replacement.original)
        return true
    }

    /** 从一条用户消息重新生成回复。 */
    private suspend fun regenerateAfterUserMessage(
        conversationId: Uuid,
        conversation: Conversation,
        message: UIMessage,
        reusePreparedTurn: PreparedTurn? = null,
        dryRunTurnPreparation: Boolean = false,
        siwcPermit: SiwcPermit? = null,
    ) {
        val node = conversation.getMessageNodeByMessage(message)
        val indexAt = conversation.messageNodes.indexOf(node)
        val hasReply = conversation.messageNodes.getOrNull(indexAt + 1)
            ?.currentMessage?.role == MessageRole.ASSISTANT
        if (hasReply) {
            // 后面已有回复：新回复成为它的另一个分支，旧回复（含已执行的工具结果）留着
            handleMessageComplete(
                conversationId, messageRange = 0..indexAt, generationType = GenerationType.REGENERATE,
                reusePreparedTurn = reusePreparedTurn, dryRunTurnPreparation = dryRunTurnPreparation, siwcPermit = siwcPermit,
            )
        } else {
            // 后面没有回复：截止到当前消息
            val newConversation = conversation.copy(
                messageNodes = conversation.messageNodes.subList(0, indexAt + 1)
            )
            saveConversation(conversationId, newConversation)
            handleMessageComplete(
                conversationId, reusePreparedTurn = reusePreparedTurn,
                dryRunTurnPreparation = dryRunTurnPreparation, siwcPermit = siwcPermit,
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
        siwcPermit: SiwcPermit? = null,
    ): ToolApprovalSubmitStatus {
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
            requireNotCompressing(session)
        }
        // CLI 审批卡快路径
        val current = session.state.value
        if (current.cliSession != null) {
            val card = locatePendingToolTarget(current, toolCallId, messageId, partIndex)
                ?.takeIf { AcpParts.isAcpTool(it.tool) } ?: return ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND
            if (approved && current.cliSession.isFreehandAgy) {
                val assistant = settingsStore.settingsFlow.value.getAssistantById(current.assistantId)
                val workspace = current.cliSession.freehandWorkspaceId?.let { workspaceRepository.getById(it) }
                if (!current.cliSession.matchesFreehandWorkspace(assistant, workspace)) {
                    acpSessionManager?.tryDeliverPermissionDecision(conversationId, card.messageId, card.tool.toolCallId,
                        CliApprovalDecision.Deny(FREEHAND_AGY_UNAVAILABLE))
                    return ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND
                }
            }
            val decision = if (approved) CliApprovalDecision.Approve() else CliApprovalDecision.Deny(reason)
            if (acpSessionManager?.tryDeliverPermissionDecision(conversationId, card.messageId, card.tool.toolCallId, decision) == true) {
                return ToolApprovalSubmitStatus.ACCEPTED
            }
            if (synchronized(session) { session.getJob() != null }) return ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND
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
            return ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND
        }

        val selected = locatePendingToolTarget(current, toolCallId, messageId, partIndex)
            ?: return ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND
        val previousJob = synchronized(session) { session.getJob() }
        previousJob?.join()
        val decision = applyToolDecision(session, selected, approved, reason, answer, expectedScriptSha256)
        if (decision.status != ToolApprovalSubmitStatus.ACCEPTED) return decision.status
        val resumeJob = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = decision.resume,
        ) {
            try {
                if (decision.resume) {
                    clearConversationErrors(conversationId)
                    handleMessageComplete(conversationId, siwcPermit = siwcPermit, approvedMessageId = selected.messageId)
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

    private data class ToolDecision(val status: ToolApprovalSubmitStatus, val resume: Boolean = false)

    // Both UI front ends can act while a previous generation is settling. Recheck the
    // original position under the same lock as the write, and release it before inference.
    private suspend fun applyToolDecision(
        session: ConversationSession,
        selected: LocatedPendingTool,
        approved: Boolean,
        reason: String,
        answer: String?,
        expectedScriptSha256: String?,
    ): ToolDecision = session.toolApprovalMutex.withLock {
        val conversationId = session.id
        reconcileWorkspacePendingTools(conversationId)
        val conversation = session.state.value
        val located = locatePendingToolTarget(conversation, selected.tool.toolCallId, selected.messageId, selected.partIndex)
        if (located == null || located.tool.toolCallId != selected.tool.toolCallId ||
            located.tool.toolName != selected.tool.toolName || located.tool.input != selected.tool.input
        ) {
            return@withLock ToolDecision(ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND)
        }
        val (targetNodeIndex, targetMessageId, targetPartIndex, targetTool) = located
        val card = PendingToolRef(targetMessageId, targetPartIndex, targetTool)
        if (work?.approvalCurrent(conversationId.toString(), targetMessageId.toString(), card) == false) {
            return@withLock ToolDecision(ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND)
        }
        val existingCmMeta = targetTool.metadataAs<CodemodeMetadata>()
        if (expectedScriptSha256 != null) {
            val actualSha = existingCmMeta?.scriptSha256 ?: existingCmMeta?.pendingSnapshot?.scriptSha256
            if (actualSha != expectedScriptSha256) {
                return@withLock ToolDecision(ToolApprovalSubmitStatus.SCRIPT_HASH_MISMATCH)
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
        ToolDecision(ToolApprovalSubmitStatus.ACCEPTED,
            resume = !hasPendingTools || work != null && targetTool.issuedWorkspaceIdentity?.stableId in specialistReadIds)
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
        var match: LocatedPendingTool? = null
        for ((nodeIndex, node) in conversation.messageNodes.withIndex()) {
            val message = node.currentMessage
            if (messageId != null && message.id != messageId) continue
            for ((index, part) in message.parts.withIndex()) {
                if (partIndex != null && index != partIndex) continue
                if (part !is UIMessagePart.Tool || !part.isPending) continue
                // Older indexed requests could omit the provider id. An ambiguous
                // match must never fall through to the first visible card.
                if (part.toolCallId != toolCallId && !(partIndex != null && toolCallId.isEmpty())) continue
                if (match != null) return null
                match = LocatedPendingTool(nodeIndex, message.id, index, part)
            }
        }
        return match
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
        siwcPermit: SiwcPermit? = null,
    ) = synchronized(getOrCreateSession(conversationId)) {
        val session = getOrCreateSession(conversationId)
        requireNotCompressing(session)
        val previousJob = session.getJob()

        // CLI 审批卡：只唤醒正在等它的回合，状态由回合自己写；没人等（进程没了/App 重启过）就标为中断，绝不走 HTTP 续写
        val current = session.state.value
        if (current.cliSession != null) {
            val card = locatePendingToolTarget(current, toolCallId, messageId, partIndex)
                ?.takeIf { AcpParts.isAcpTool(it.tool) } ?: return@synchronized
            val decision = if (approved) CliApprovalDecision.Approve() else CliApprovalDecision.Deny(reason)
            if (acpSessionManager?.tryDeliverPermissionDecision(conversationId, card.messageId, card.tool.toolCallId, decision) == true) return@synchronized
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

        val selected = locatePendingToolTarget(current, toolCallId, messageId, partIndex) ?: return@synchronized
        val hasOtherPendingTools = current.messageNodes.any { node ->
            val message = node.currentMessage
            message.parts.withIndex().any { (index, part) ->
                part is UIMessagePart.Tool && part.isPending &&
                    (selected.messageId != message.id || selected.partIndex != index)
            }
        }

        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = !hasOtherPendingTools,
        ) {
            try {
                afterPreviousGeneration(previousJob) {
                    val decision = applyToolDecision(session, selected, approved, reason, answer, expectedScriptSha256)
                    if (decision.status != ToolApprovalSubmitStatus.ACCEPTED) return@afterPreviousGeneration
                    if (decision.resume) {
                        clearConversationErrors(conversationId)
                        handleMessageComplete(conversationId, siwcPermit = siwcPermit, approvedMessageId = selected.messageId)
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

    private fun reportUnavailableDocument(conversationId: Uuid, fileName: String) {
        addError(
            IllegalStateException(context.getString(R.string.chat_document_original_only, fileName)),
            conversationId,
            affectsReply = false,
        )
    }

    private fun generationInputTransformers(
        assistant: Assistant,
        conversationId: Uuid,
        userMessageId: Uuid? = null,
        recovery: ChatRequestRecovery? = null,
    ) = buildList<InputMessageTransformer> {
        add(TimeReminderTransformer)
        add(userMessageId?.let { id ->
            DocumentAsPromptTransformer.forMessage(id) { reportUnavailableDocument(conversationId, it) }
        } ?: DocumentAsPromptTransformer)
        add(WorkspaceFileSnapshotTransformer)
        add(OcrTransformer.forRequest(recovery?.ocr))
        add(templateTransformer)
        add(workspaceReminderTransformer)
        add(MessageTitleConventionTransformer)
        // 骰子最后插：用户位置不被消息模板包进去，系统位置排在每轮不变的约定文字之后
        add(DiceTransformer)
        add(BoardTransformer {
            val current = getConversationFlow(conversationId).value
            val owner = settingsStore.settingsFlow.value.getAssistantById(assistant.id)
            current.assistantId == assistant.id && owner != null && companionVisible(current, owner)
        })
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
        requestAssistant: Assistant,
        codexSearch: String? = null,
        requestEnd: Int? = null,
        preview: Conversation? = null,
    ): suspend () -> ChatToolSnapshot = lambda@{
        val freshSettings = settingsStore.settingsFlow.value
        modelOverrideId?.let { requireOverrideModel(freshSettings, it) }
        val freshConversation = preview ?: getConversationFlow(conversationId).value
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
        val policy = ContextJournal.policy(conversationId)
        val dispatchCurrent = dispatchCurrentCheck(freshConversation, snapshotAssistant)
        val snapshot = chatToolFactory.createSnapshot(
            readOnly = preview != null,
            disabledTools = policy.disabledTools,
            settings = freshSettings,
            assistant = if (codexSearch == null) snapshotAssistant
                else snapshotAssistant.copy(enableWebSearch = codexSearch == "local"),
            model = model,
            workspaceCwd = freshConversation.workspaceCwd,
            workspace = null,
            conversationId = conversationId,
            workspaceCwdScoped = freshConversation.workspaceCwdScoped,
            conversation = freshConversation,
            requestEnd = requestEnd,
            dispatchCurrent = dispatchCurrent,
            texts = texts,
            globalTexts = globalTexts,
            readActiveMessages = { policy.project(getConversationFlow(conversationId).value).withoutProjectHistory().activeHistory() },
            readCurrentToolPart = { msgId, pIdx ->
                if (msgId == null || pIdx < 0) null
                else getConversationFlow(conversationId).value.currentMessages
                    .firstOrNull { it.id.toString() == msgId }
                    ?.parts?.getOrNull(pIdx) as? UIMessagePart.Tool
            },
        )
        val freehand = snapshot.wirePolicy?.freehandCommandName != null || freehandWorkspace(snapshotAssistant) != null
        val engine = boardSteward ?: return@lambda policy.filter(snapshot)
        val revision = specialistRevision.get()
        val awareness = boardRepository.snapshotAwareness(conversationId.toString(), assistantId.toString())
        val conflict = collaborationModelProblem(requestAssistant, model, freehand)
        if (preview == null) engine.reportMainToolProblem(conversationId, conflict?.reason)
        val requestChat = if (requestEnd == null) freshConversation else {
            freshConversation.copy(messageNodes = freshConversation.messageNodes.take(requestEnd + 1))
        }
        val candidates = if (conflict == null) mainToolsFor(requestChat, model, preview = preview != null, freehand = freehand,
            generic = snapshot.tools.any {
                it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT ||
                    it.name == BuiltinToolCatalog.require(BuiltinToolIds.SUBAGENT).resolvedName(freshSettings.toolOverrides)
            }) else emptyList()
        val occupied = (snapshot.bindings.keys + snapshot.forbiddenWorkspaceToolNames.orEmpty() +
            freshSettings.toolOverrides.mapNotNull { (id, edit) ->
                val spec = BuiltinToolCatalog[id]
                if (spec?.renamable == true && !edit.name.isNullOrBlank()) spec.resolvedName(freshSettings.toolOverrides) else null
            }).toMutableSet()
        val collisions = mutableListOf<String>()
        val additions = candidates.filter { entry ->
            occupied.add(entry.tool.name).also { free -> if (!free) collisions += entry.tool.name }
        }
        if (preview == null && collisions.isNotEmpty()) {
            engine.reportMainToolProblem(conversationId, "${collaborationStatus.toolNames} ${collisions.joinToString()}")
        }
        policy.filter(snapshot.copy(
            tools = snapshot.tools + additions.map { it.tool },
            bindings = snapshot.bindings + additions.associate { it.tool.name to it.tool },
            toolCategories = snapshot.toolCategories + additions.associate { it.tool.name to ToolCategory.LOCAL },
            collaborationIdentities = snapshot.collaborationIdentities + additions.associate { it.tool.name to it::identity },
            isCurrent = {
                snapshot.isCurrent() && specialistRevision.get() == revision &&
                    dispatchCurrent() &&
                    boardRepository.cachedAwareness(conversationId.toString(), assistantId.toString()) == awareness
            },
        ))
    }

    // The CLI bridge keeps this check while idle. Do not capture the conversation's message tree.
    private fun dispatchCurrentCheck(conversation: Conversation, assistant: Assistant): () -> Boolean {
        val conversationId = conversation.id
        val assistantId = assistant.id
        val workspaceId = assistant.workspaceId
        val assistantPolicy = assistant.subagents
        val conversationPolicy = conversation.subagents
        val collaboration = conversation.resolveCollaboration(assistant, null).executionSettings()
        val automatic = conversation.automaticCollaboration(assistant)
        val specialist = conversation.specialistDispatch(assistant)
        val generic = conversation.allowsGenericSubagent(assistant)
        return check@{
            val current = sessions[conversationId]?.state?.value ?: return@check false
            val actor = settingsStore.settingsFlow.value.getAssistantById(current.assistantId) ?: return@check false
            actor.id == assistantId && actor.workspaceId == workspaceId &&
                actor.subagents == assistantPolicy && current.subagents == conversationPolicy &&
                current.automaticCollaboration(actor) == automatic &&
                current.resolveCollaboration(actor, null).executionSettings() == collaboration &&
                current.specialistDispatch(actor) == specialist && current.allowsGenericSubagent(actor) == generic
        }
    }

    private fun collaborationModelProblem(assistant: Assistant, model: Model, freehand: Boolean): CompanionEngine.StewardBackend.Unavailable? =
        when {
            ModelAbility.TOOL !in model.abilities ->
                CompanionEngine.StewardBackend.Unavailable(collaborationStatus.modelTools(model.displayName), "tools")
            !freehand && (assistant.customBodies + model.customBodies).any { overridesToolBody(it.key, it.value) } ->
                CompanionEngine.StewardBackend.Unavailable(collaborationStatus.toolConflict, "toolConflict")
            else -> null
        }

    internal suspend fun collaborationMainProblem(
        conversation: Conversation,
        assistant: Assistant,
        model: Model?,
    ): CompanionEngine.StewardBackend.Unavailable? {
        val cli = conversation.cliSession
        if (cli == null) return if (model == null) {
            CompanionEngine.StewardBackend.Unavailable(collaborationStatus.chooseModel, "model")
        } else collaborationModelProblem(assistant, model, freehandWorkspace(assistant) != null)
        if (cli.agentId != CliAgent.AGY) return CompanionEngine.StewardBackend.Unavailable(collaborationStatus.cliUnsupported, "cli")
        val (id, shared) = resolveCliWorkspace(assistant, settingsStore.settingsFlow.value)
        val store = agyProfileStore ?: return CompanionEngine.StewardBackend.Unavailable(collaborationStatus.agyUnavailable, "agy")
        val config = if (shared) AgyGuardConfig() else withContext(Dispatchers.IO) {
            workspaceRepository.localWorkspaceDir(id, createIfMissing = false)?.let { agyGuardConfigStore.load(it) } ?: AgyGuardConfig()
        }
        return if (store.resolveEffectiveMode(cli, config, shared) == AgyProfileMode.RAW_AGY) {
            CompanionEngine.StewardBackend.Unavailable(collaborationStatus.raw, "raw")
        } else null
    }

    private fun overridesToolBody(key: String, value: JsonElement): Boolean {
        if (key.split('.', '/', '[', ']').any { it.lowercase().replace("_", "") in setOf(
                "tools", "functions", "toolchoice", "functioncall", "toolconfig", "functioncallingconfig", "allowedfunctionnames",
            ) }) return true
        return when (value) {
            is JsonObject -> value.any { (child, content) -> overridesToolBody(child, content) }
            is JsonArray -> value.any { overridesToolBody("", it) }
            is JsonPrimitive -> false
        }
    }

    private suspend fun mainToolsFor(conversation: Conversation, model: Model? = null, preview: Boolean = false, generic: Boolean = false, freehand: Boolean = false): List<CompanionEngine.MainTool> =
        try {
            val branch = sessions[conversation.id]?.collaborationBranch(conversation) ?: conversation
            boardSteward?.mainTools(branch, model, cli = model == null, preview = preview, generic = generic, freehand = freehand).orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "Unable to load collaboration tools", failure)
            if (!preview) boardSteward?.reportMainToolProblem(conversation.id, collaborationStatus.directoryUnavailable)
            emptyList()
        }

    internal suspend fun workFileAccess(workspaceId: Uuid): String? {
        val id = workspaceId.toString()
        val workspace = workspaceRepository.getById(id) ?: return null
        return CliPrompts.hash(listOf(
            id, workspace.createdAt, workspace.root, workspace.toolEnablement, workspace.toolApprovals,
            workspace.subagentPresets, workspace.subagentAllowContext, workspace.subagentModelId,
            workspace.resolvedCodemodeMode,
        ).joinToString("\u0000"))
    }

    internal suspend fun workLookupLocation(id: String): String? {
        val workspace = workspaceRepository.getById(id)?.takeIf { it.filesReady } ?: return null
        val remote = if (workspace.remoteEnabled) workspaceRepository.remoteSubagentTarget(id) ?: return null else null
        return CliPrompts.hash(listOf(
            id, workspace.root, workspace.createdAt, workspace.mode, workspace.remoteEnabled,
            remote?.host, remote?.port, remote?.username, remote?.remotePath, remote?.trustedFingerprint,
        ).joinToString("\u0000"))
    }

    internal fun workEpoch(id: Uuid) = runtimeGate.currentEpochs(id.toString()).toString()

    internal suspend fun canReadWorkFiles(route: CompanionRoute, role: String, model: String?) =
        WorkFiles.canRead(route, role, model, chatToolFactory, workspaceRepository, agyProfileStore, agyGuardConfigStore)

    internal suspend fun awaitConfigurationSlot(id: Uuid, waiting: suspend (String) -> Unit) {
        var previous: String? = null
        while (true) {
            val session = sessions[id] ?: return
            val reason = managementBusyReason(id) ?: return
            if (reason != previous) {
                waiting(reason)
                previous = reason
            }
            when (reason) {
                "GENERATING" -> session.getJob()?.join()
                "PENDING_APPROVAL" -> session.state.first { !it.hasPendingApproval }
                BUSY_REASON_COMPRESSING -> session.compressJob?.join()
                "QUEUED_MESSAGES" -> session.messageQueue.state.first { it.messages.isEmpty() }
                "SUBMITTING", "CLI_OPTIONS" -> delay(100)
                else -> return
            }
        }
    }

    internal suspend fun awaitMainSlot(id: Uuid, isolatedHistory: Boolean) {
        withConversationSession(id) { session ->
            initializeSession(session)
            combine(session.generationJob, session.state, session.compressState) { job, state, _ ->
                job == null && !session.isCompressing && (isolatedHistory || !state.hasPendingApproval)
            }.first { it }
        }
    }

    internal suspend fun resumeMainWork(
        id: Uuid,
        isolatedHistory: Boolean,
        savedDecision: Uuid?,
        start: suspend (generate: suspend () -> Unit) -> Unit,
    ) {
        withConversationSession(id) { session ->
            initializeSession(session)
            coroutineScope {
                // A user turn can win the slot while the worker is waiting for a model permit.
                // Leave the delivery unclaimed so the next idle notification can resume it.
                if (!session.tryResumeWork(currentCoroutineContext()[Job]!!, isolatedHistory)) return@coroutineScope
                start {
                    if (session.state.value.cliSession != null) handleCliMessageComplete(id)
                    else handleMessageComplete(id, approvedMessageId = savedDecision)
                    _generationDoneFlow.emit(id)
                }
            }
        }
    }

    internal suspend fun executeAssignment(run: WorkRun, route: CompanionRoute) {
        val engine = checkNotNull(boardSteward)
        val task = run.task
        val input = run.ledger.input(task)
        val id = route.conversation.id
        if (task.role == "companion") {
            if (run.target.inboxId != null) {
                val result = engine.runInbox(route, run)
                if (run.body == null) run.original(result)
                return
            }
            val request = if (run.target.version != null || run.target.forwardedFrom != null) input else
                (JsonInstant.parseToJsonElement(input) as JsonObject).str("request") ?: error("委派内容缺失。")
            val result = engine.ask(id, route.identity, request)
            if (run.body == null) run.original(result)
            return
        }
        val args = JsonInstant.parseToJsonElement(input) as JsonObject
        val parent = task.parentId?.let { run.ledger.get(it) }
        val execution = me.rerere.ai.core.ToolExecutionContext(
            toolCallId = task.id, messageId = task.id,
            publishMetadataCallback = { metadata ->
                currentCoroutineContext()[ContextRun]?.add("tool", task.label, metadata.toString(), task.id)
            },
        )
        val model = run.target.workerModel?.let { checkNotNull(route.settings.findModelById(Uuid.parse(it))) }
        val parts = when (run.target.tool) {
            BuiltinToolIds.BOARD_DISPATCH -> engine.executeBoardAssignment(route, args, execution)
            BuiltinToolIds.SUBAGENT -> {
                val actor = route.assistant
                val snapshot = toolSnapshotProviderFor(id, actor.id, actor.workspaceId, checkNotNull(model),
                    texts = route.settings.promptTexts(actor), globalTexts = route.settings.promptTexts(null),
                    requestAssistant = actor, preview = route.conversation)()
                val name = BuiltinToolCatalog.require(BuiltinToolIds.SUBAGENT).resolvedName(route.settings.toolOverrides)
                val definition = checkNotNull(snapshot.bindings[name])
                val identity = snapshot.collaborationIdentities[name]?.invoke(args)
                check(identity != null && CliPrompts.hash(identity) == run.target.identity && snapshot.isCurrent()) {
                    "子代理配置已变更，未执行旧请求。"
                }
                definition.executeWithContext?.invoke(args, execution) ?: definition.execute(args)
            }
            BuiltinToolIds.INVOKE_SPECIALIST, BuiltinToolIds.DISPATCH_SPECIALIST -> {
                val directory = chatToolFactory.specialists.directory(
                    route, model, if (model == null) boardAgyTarget(route.conversation) else null,
                    dispatch = run.target.tool == BuiltinToolIds.DISPATCH_SPECIALIST,
                    executing = true, delegatedBy = parent?.role,
                    currentBoardPath = { checkNotNull(boardStewardView(id)?.let { engine.route(it) }).path.map { it.id } },
                    stillCurrent = { boardStewardView(id)?.let { engine.route(it) }?.isContinuationOf(route) == true },
                )
                check(directory.identity(args) == run.target.identity) { "专家或授权已经变更。" }
                val tool = checkNotNull(directory.tool)
                tool.executeWithContext?.invoke(args, execution) ?: tool.execute(args)
            }
            else -> error("原始工具不可用。")
        }
        if (run.waiting) return
        val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        val result = runCatching { JsonInstant.parseToJsonElement(text) as? JsonObject }.getOrNull()
        val status = result?.str("status")
        check(status == null || status == "ok") { result?.str("error") ?: result?.str("summary") ?: status.orEmpty() }
        if (run.body == null) run.original(result?.str("summary") ?: text)
    }

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null,
        generationType: GenerationType = GenerationType.NORMAL,
        reusePreparedTurn: PreparedTurn? = null,
        dryRunTurnPreparation: Boolean = false,
        revision: RevisionRequest? = null,
        draft: List<UIMessagePart>? = null,
        siwcPermit: SiwcPermit? = null,
        assisted: Boolean = false,
        approvedMessageId: Uuid? = null,
        preparedFreehand: FreehandBashExecutor? = null,
    ) {
        val session = getOrCreateSession(conversationId)
        val chat = session.state.value
        val settings = settingsStore.settingsFlow.value
        val freehand = if (revision == null && !assisted && chat.cliSession == null) {
            settings.getAssistantById(chat.assistantId)?.let { freehandWorkspace(it) }
        } else null
        check(preparedFreehand == null || freehand != null) { "工作区模式已变化，请重新发送。" }
        suspend fun execute() = completeApiSegment(conversationId, messageRange, generationType, reusePreparedTurn,
            dryRunTurnPreparation, revision, draft, siwcPermit, approvedMessageId, freehand, preparedFreehand)
        if (work == null || currentCoroutineContext()[WorkRun] != null || revision != null || siwcPermit != null || assisted) {
            execute()
            return
        }
        val source = if (messageRange != null) chat.copy(messageNodes = chat.messageNodes.take(messageRange.endInclusive + 1)) else chat
        val selected = session.generationModelOverrideId() ?: settings.getAssistantById(source.assistantId)?.chatModelId ?: settings.chatModelId
        work.main(source, selected, approvedMessageId?.toString()) { execute() }
    }

    private suspend fun completeApiSegment(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>?,
        generationType: GenerationType,
        reusePreparedTurn: PreparedTurn?,
        dryRunTurnPreparation: Boolean,
        revision: RevisionRequest?,
        draft: List<UIMessagePart>?,
        siwcPermit: SiwcPermit?,
        approvedMessageId: Uuid?,
        freehandWorkspace: WorkspaceEntity?,
        preparedFreehand: FreehandBashExecutor?,
    ) {
        val session = getOrCreateSession(conversationId)
        val workRun = currentCoroutineContext()[WorkRun]
        val previousOverflow = synchronized(session) { session.lastOverflowFailure }
        val run = session.activeMessageRun
        val recovery = run?.recovery ?: currentCoroutineContext()[ChatRequestRecovery]
        val runId = run?.runId
        val modelOverrideId = if (workRun?.resuming == true) workRun.target.model?.let(Uuid::parse)
            else if (run != null) run.modelOverrideId else session.modelOverrideId
        var generationEnd: GenerationChunk.GenerationEnd.Reason? = null
        var requestNodes = emptyList<MessageNode>()
        var historicalRegenerate = false
        var historicalTail: Pair<Uuid, Uuid>? = null
        var requestEndMessageId: Uuid? = null
        var lastGeneratedReplyId: Uuid? = null
        var lastStep: GenerationChunk.StepFinished? = null
        var completeReply = false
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
        val policy = ContextJournal.policy(conversationId)
        val activeAssistant = conversationAssistant ?: settings.getCurrentAssistant().copy(workspaceId = null)
        val baseAssistant = policy.assistant(session.tavernChat?.takeIf { it.assistantId == activeAssistant.id && activeAssistant.tavernMode }
            ?.current(activeAssistant) ?: activeAssistant)
        val previous = if (draft == null && generationType != GenerationType.REGENERATE) {
            codex?.sessions?.get(conversationId.toString())?.turn?.takeIf {
                it.paused || it.awaitingApproval || dryRunTurnPreparation && session.codexTurn?.id == it.id
            }
        } else null
        val baseModel = previous?.let { settings.findModelById(Uuid.parse(it.modelUuid)) }
            ?: modelOverrideId?.let { requireOverrideModel(settings, it) }
            ?: settings.findModelById(baseAssistant.chatModelId ?: settings.chatModelId)
            ?: throw IllegalStateException("No chat model selected")
        val owner = baseModel.findProvider(settings.providers, checkOverwrite = false)
        if (run?.cliRevision != null && (owner as? ProviderSetting.AntigravityCli)?.sourceRevision != run.cliRevision) {
            error("本机 CLI 来源已变化，请重新发送")
        }
        if (owner is ProviderSetting.AntigravityCli) session.cacheWarmer?.stop("local CLI model", blockGeneration = true)
        if (owner is ProviderSetting.Siwc || siwcPermit != null || baseModel.providerOverwrite is ProviderSetting.Siwc) {
            check(owner is ProviderSetting.Siwc && owner.id == DEFAULT_SIWC_PROVIDER_ID && owner.enabled &&
                baseModel.providerOverwrite == null && siwcPermit?.modelId == baseModel.id && siwcPermit.slug == baseModel.modelId
            ) { context.getString(R.string.siwc_personal_chat) }
        }
        val codexSetting = baseModel.findProvider(settings.providers) as? ProviderSetting.Codex
        val selected = if (codexSetting == null) null else {
            session.codexTurn?.takeIf {
                runId != null && it.id == runId.toString() && it.modelUuid == baseModel.id.toString() && previous == null
            } ?: codex?.prepare(
                codexSetting, conversationId.toString(), previous?.id ?: Uuid.random().toString(), baseModel,
                initialConversation.currentMessages.take((messageRange?.endInclusive ?: Int.MAX_VALUE - 1) + 1)
                    .lastOrNull { it.role == MessageRole.USER }?.parts.orEmpty(), resume = previous != null,
            )
        }
        session.codexTurn = selected
        val assistant = if (freehandWorkspace != null) baseAssistant.copy(enableWebSearch = false)
            else selected?.search?.let { baseAssistant.copy(enableWebSearch = it == "local") } ?: baseAssistant
        val model = selected?.let {
            CodexDialog(search = it.search).modelFor(baseModel).copy(contextLength = it.contextLength)
        } ?: baseModel

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }
        val freehand = freehandWorkspace?.let {
            preparedFreehand ?: freehandExecutor(it, initialConversation, assistant, model)
        }
        val useExternalWebSearch = freehand == null && shouldUseExternalWebSearch(assistant, model)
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
            if (revision == null && owner !is ProviderSetting.AntigravityCli && !model.abilities.contains(ModelAbility.TOOL)) {
                if (useExternalWebSearch || mcpManager.getLiveTools(assistant).isNotEmpty() ||
                    SkillManager.CONFIGURATION in assistant.enabledSkills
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
            val capturedBoardAwareness = if (freehand != null) null else boardRepository.snapshotAwareness(
                conversationId.toString(),
                initialConversation.assistantId.toString(),
            )
            val capturedSpecialistRevision = specialistRevision.get()
            val toolSnapshotProvider = toolSnapshotProviderFor(
                conversationId = conversationId,
                assistantId = initialConversation.assistantId,
                workspaceId = initialWorkspaceId,
                model = model,
                modelOverrideId = modelOverrideId,
                texts = runTexts,
                globalTexts = runGlobalTexts,
                requestAssistant = assistant,
                codexSearch = selected?.search,
                requestEnd = messageRange?.endInclusive,
            )

            val noTools = revision != null || freehand == null && workspace?.mode == WorkspaceMode.FREEHAND
            val initialSnapshot = if (noTools) ChatToolSnapshot(
                tools = emptyList(), bindings = emptyMap(), texts = runTexts, globalTexts = runGlobalTexts,
            ) else toolSnapshotProvider()
            if (freehand != null) {
                if (generationType == GenerationType.REGENERATE) withContext(Dispatchers.IO) { freehand.store.restore() }
            }

            // 整 turn 的生产循环（首个 provider 请求 → 步间间隙 → 步级重试）
            // 作为一个 GENERATION 操作在 gate 在册：设备连接结构变更的
            // prepare/admission 复查据此判定 busy 拒绝；其他结构级 publish
            // （affected=null）会把本 op 当 victim 取消并重试后不再准入——
            // 空 stableIds 与非 null 的 affectedStableIds 不相交，单工具开关
            // 不会取消整个 turn。生成 job 派发到 admission 的缝由
            // isWorkspaceBusy 探针补上。无工作区会话不登记（设备面不涉及）。
            suspend fun runGenerationTurn() {
            val projected = policy.project(conversation.copy(messageNodes = requestNodes))
            val resume = workRun?.takeIf { it.resuming }
            val saved = workRun?.takeIf { it.resuming || approvedMessageId != null }
            val history = saved?.ledger?.history(saved.task)?.let { JsonInstant.decodeFromString<List<UIMessage>>(it) }
            val chatForTurn = when {
                resume != null -> resume.withResults(history ?: projected.currentMessages)
                approvedMessageId != null -> {
                    val path = projected.currentMessages
                    val index = path.indexOfLast { it.id == approvedMessageId }
                    check(index >= 0) { "审批消息已不在当前分支。" }
                    if (history == null) path.take(index + 1) else WorkRun.applyApproval(history, path[index])
                }
                else -> projected.currentMessages
            }
            val returning = resume != null || approvedMessageId != null
            val originals = if (!returning && projected.messageNodes === requestNodes) chatForTurn else requestNodes.map { it.currentMessage }
            val originalIds = originals.mapTo(HashSet()) { it.id }
            val activeReply = chatForTurn.lastOrNull()?.takeIf {
                it.role == MessageRole.ASSISTANT && it === originals.lastOrNull() && it.id.toString() !in policy.corrections
            }?.id
            // Projection controls model input only. Stream updates must retain the complete editable branch.
            fun toDisplay(messages: List<UIMessage>): List<UIMessage> {
                if (originals === chatForTurn) return messages
                if (returning) {
                    val incoming = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return originals
                    val before = chatForTurn.firstOrNull { it.id == incoming.id }
                    val old = originals.firstOrNull { it.id == incoming.id }
                    if (old == null) return originals + incoming
                    val visible = if (before == null) incoming else incoming.copy(parts = incoming.parts.mapIndexed { i, part ->
                        if (part is UIMessagePart.Tool && i < before.parts.size && part == before.parts[i]) {
                            old.parts.getOrNull(i) ?: part
                        } else part
                    })
                    return originals.map { if (it.id == visible.id) visible else it }
                }
                val updatedReply = activeReply?.let { id -> messages.lastOrNull { it.id == id } }
                return buildList(originals.size + 1) {
                    for (old in originals) add(if (updatedReply != null && old.id == activeReply) updatedReply else old)
                    messages.filterNotTo(this) { it.id in originalIds }
                }
            }
            // 审批后继续时接着上一条助手消息写，本轮回复就是它；否则等第一次输出
            session.replyMessageId.value = chatForTurn.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.id
            check(reusePreparedTurn == null || reusePreparedTurn.freehandMode == (freehand != null)) {
                "工作区模式已变化，请重新发送。"
            }
            val turn = reusePreparedTurn ?: prepareTurn(
                freehandMode = freehand != null,
                conversation = conversation,
                assistant = assistant,
                model = model,
                messages = chatForTurn,
                generationType = generationType,
                dryRun = dryRunTurnPreparation,
            )
            frozenTurn = turn
            if (reusePreparedTurn != null && !dryRunTurnPreparation) commitTurn(conversation, turn)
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
            val knownMessageIds = if (requestNodes === conversation.messageNodes) originalIds
                else conversation.messageNodes.mapTo(HashSet()) { it.currentMessage.id }
            val activationRecord = ActivationRecord.encode(turn.activations)
            // claudelife：每次用户发起的生成（发送/重新生成/审批后继续）一个轮次号；
            // 保活因失败/上下文变化停止后，本轮次后续请求不再重建任务。
            val cacheWarmGeneration = session.cacheWarmer?.newGeneration() ?: 0L
            nativeTitleBaselineTitle = session.state.value.title
            nativeTitleBaselineGeneration = session.state.value.generation
            val requestNativeTitle = settings.titleModelId == null && freehand == null && revision == null && settings.enableAutoTitle && nativeTitleBaselineTitle.isBlank()
            nativeTitleActuallyRequested = false
            nativeConversationTitle = null
            val requestMemories = if (freehand != null) emptyList() else memoriesFor(assistant).projectMemory(policy, assistant.memoryId)
            val journal = ContextJournal.begin(conversationId,
                anchor = chatForTurn.lastOrNull()?.id?.toString().orEmpty(),
                dependencies = chatForTurn.map { it.id.toString() })
            if (journal != null) {
                workRun?.let { it.ledger.linkRecord(it.task, "CONTEXT", journal.id) }
                chatForTurn.lastOrNull { it.role == MessageRole.USER && !it.isContextCheckpoint }?.let {
                    journal.recordInput(it, draft)
                }
                journal.recordTurn(turn, originals, requestMemories, assistant.memoryId, assistant.id.toString())
            }
            val scripts = if (assistant.tavernMode && freehand == null && revision == null &&
                generationType != GenerationType.QUIET) {
                getTavernChat(conversationId)?.let { runtime ->
                    val input = TavernScriptInput(assistant, preparedSettings, activeCharacterOf(conversation, preparedSettings), session.state.value)
                    TavernGeneration(runtime.page, input).also { it.start(chatForTurn, generationType, model, returning, turn) }
                }
            } else null
            // Hand off tool results before a following provider failure can cancel the stream.
            generationLoop.generateTextObserved(
                usageTag = if (selected != null || siwcPermit != null) {
                    UsageTag(UsageSource.CHAT, assistant.id, conversationId, codexTurn = selected, siwcPermit = siwcPermit)
                } else null,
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
                exposeUpload = workspace?.exposeUpload != false,
                memories = requestMemories,
                inputTransformers = if (freehand != null) emptyList() else generationInputTransformers(
                    assistant,
                    conversationId,
                    recovery = recovery,
                    userMessageId = chatForTurn.lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }?.id,
                ) + listOfNotNull(revision),
                outputTransformers = if (freehand == null) outputTransformers else
                    listOf(ThinkTagTransformer, Base64ImageToLocalFileTransformer),
                tools = initialSnapshot.tools,
                toolSnapshotProvider = toolSnapshotProvider.takeUnless { noTools },
                requestConversationTitle = requestNativeTitle,
                cliChat = if (owner is ProviderSetting.AntigravityCli) CliChatOptions(
                    effort = if (modelOverrideId == null) settings.chatEffort(assistant)
                        else if (run != null) run.cliEffort else session.overrideEffort,
                    pureTextWithoutTools = recovery?.pureTextWithoutTools == true || session.pureTextModel == model.id,
                    recentOnly = freehand == null && recovery?.recentOnly == true,
                ) else null,
                refineLocal = if (freehand == null && settings.qubagu.enabled && settings.qubagu.refine &&
                    settings.qubagu.mode == QubaguMode.AUTO && recovery?.skipQubaguRefine != true &&
                    qubaguRefiner.usesCli(settings, model)
                ) { local, from, publish ->
                    val run = QubaguRun(session.qubaguProgress)
                    synchronized(session) { session.activeRefine = run }
                    try {
                        publish()
                        val refined = qubaguRefiner.refineMessage(local, from, settings, model,
                            UsageTag(UsageSource.QUBAGU, assistant.id, conversationId), run, automatic = true)
                        val current = session.state.value.currentMessages.lastOrNull { it.id == local.id }
                        if (current == null || current.parts == local.parts) refined else {
                            local.copy(parts = local.parts.mapIndexed { index, part ->
                                val visible = current.parts.getOrNull(index)
                                if (part is UIMessagePart.Text && visible is UIMessagePart.Text && visible != part) visible
                                else refined.parts[index]
                            })
                        }
                    } finally {
                        synchronized(session) { if (session.activeRefine === run) session.activeRefine = null }
                    }
                } else null,
                persistToolCheckpoint = if (revision != null) null else { checkpointMessages ->
                    val tagged = ActivationRecord.attach(checkpointMessages, knownMessageIds, activationRecord)
                    val current = getConversationFlow(conversationId).value
                    val merged = current.mergeStreamedCheckpoints(toDisplay(tagged), originals, originalIds)
                    val updatedConv = current.updateCurrentMessages(merged)
                    updateConversation(conversationId, updatedConv, checkFileRefs = false)
                    session.withPersistence { persistConversationSnapshot(session.state.value) }
                },
                // claudelife：每次真实 provider 请求开始侧（含重试 attempt）
                // 以本次完整构建输入建立/替换本会话的保活任务，旧任务与在途重放同时取消。
                requestObserver = ProviderRequestObserver { providerSetting, requestMessages, params, contextMessages ->
                    if (revision != null) return@ProviderRequestObserver
                    if (willInjectDeepSeekNativeTitle(providerSetting, params)) {
                        nativeTitleActuallyRequested = true
                    }
                    val end = contextMessages.lastOrNull()
                    requestEndMessageId = end?.id
                    midTurnAfterToolExecution = end != null && end.role == MessageRole.ASSISTANT &&
                        (end.getTools().any { it.hasOverflowExecutionResult(allowLegacyResult = false) } ||
                            (startedMidTurn && end.id == startingReply?.id))
                    if (providerSetting is ProviderSetting.AntigravityCli || freehand != null || projects?.state?.value?.member(conversationId.toString()) != null) return@ProviderRequestObserver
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
                            requestBoardAwareness = checkNotNull(capturedBoardAwareness),
                            requestCollaboration = initialConversation.collaborationOverride,
                            assistantCollaboration = assistant.collaboration,
                            requestSubagents = initialConversation.subagents,
                            assistantSubagents = assistant.subagents,
                            requestSpecialistRevision = capturedSpecialistRevision,
                            requestCustomBodies = assistant.customBodies + model.customBodies,
                        ),
                    )
                },
            ).let { if (freehand != null) it.flowOn(freehand) else it }
                .let { if (scripts != null) it.flowOn(scripts) else it }
                .let { if (journal != null) it.flowOn(journal) else it }.buffer(0).onCompletion { cause ->
                if (cause != null) scripts?.stop()
                if (cause != null) journal?.add("error", "API", cause.javaClass.simpleName, failed = true)
                journal?.finish()
                try {
                    if (revision != null) {
                        session.updateState { revision.settle(it, lastGeneratedReplyId, cause == null && completeReply) }
                    }
                    session.finishGenerationAfterStream(
                        cause = cause,
                        save = ::persistConversationSnapshot,
                        onSaveFailure = { saveError ->
                            Log.w(TAG, "final generation save failed ($conversationId)", saveError)
                            addError(saveError, conversationId)
                        },
                    )
                    // A finished reply, or one the user stopped after it said something, wakes the board steward.
                    if (cause == null && workRun?.waiting != true) {
                        settleBoardTurn(session, lastGeneratedReplyId, cause == null && completeReply, journal)
                    }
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
                    val replies = StreamedReplies(originals, originalIds)
                    generationFlow.collect { chunk ->
                        when (chunk) {
                            is GenerationChunk.Messages -> {
                                val tagged = ActivationRecord.attach(chunk.messages, knownMessageIds, activationRecord)
                                val chunkMessages = if (revision == null) tagged else tagged.map { message ->
                                    if (message.role == MessageRole.ASSISTANT && message.id !in knownMessageIds) revision.revision.attach(message) else message
                                }
                                val currentConv = getConversationFlow(conversationId).value
                                val displayed = toDisplay(chunkMessages)
                                val reply = if (revision == null) {
                                    val (updated, tail) = replies.update(currentConv, displayed)
                                    updateConversation(conversationId, updated, checkFileRefs = false)
                                    if (returning) {
                                        val generated = chunkMessages.lastOrNull()?.id
                                        updated.currentMessages.lastOrNull { it.id == generated }
                                    } else tail
                                } else {
                                    currentConv.mergeStreamedCheckpoints(displayed, originals, originalIds).lastOrNull()
                                }?.takeIf { it.role == MessageRole.ASSISTANT }
                                if (revision != null && reply != null && reply.id !in knownMessageIds) {
                                    session.updateState { revision.publish(it, reply) }
                                }
                                reply?.let {
                                    workRun?.progress(it)
                                    if (lastGeneratedReplyId != it.id) journal?.bind(it.id.toString())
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
                                lastStep = chunk
                                chunk.conversationTitle?.takeIf { it.isNotBlank() }?.let { title ->
                                    nativeConversationTitle = title
                                }
                                saveMidTurn(session)
                            }
                            is GenerationChunk.GenerationEnd -> {
                                generationEnd = chunk.reason
                                if (chunk.reason == GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL) {
                                    workRun?.approvalMessage = session.replyMessageId.value?.toString()
                                }
                                val stopReason = classifyGenerationStopReason(chunk.reason, lastStep?.finishReason)
                                completeReply = session.state.value.currentMessages.lastOrNull { it.id == lastGeneratedReplyId }
                                    ?.let { completedApiTurn(chunk, lastStep, it) && (revision == null || it.toText().isNotBlank()) } == true
                                if (stopReason != null) {
                                    workRun?.failure = "生成未完整结束。原因 ${lastStep?.finishReason ?: chunk.reason}"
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
                ) {
                    try {
                        runGenerationTurn()
                    } finally {
                        if (freehand?.close() == false) addError(
                            IllegalStateException("Freehand 临时目录未能清理，电脑上可能仍有残留。"),
                            conversationId, affectsReply = false,
                        )
                    }
                }
            }
        }.onFailure {
            workRun?.failure = it.message ?: it.javaClass.simpleName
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
            val overflow = it is CliInputTooLargeException || it !is CompressionSummaryTruncatedException && it.isContextLengthError()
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
                val record = if (revision == null && overflow && end != null && anchor != null) {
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
                    retryAnchor = anchor,
                )
                record
            }
            if (selected != null && failure == null && !historicalRegenerate) {
                codex?.sessions?.edit(conversationId.toString()) { dialog ->
                    if (dialog.turn?.id != selected.id) dialog
                    else dialog.copy(turn = selected.copy(paused = true),
                        conflict = (it as? CodexSelectionError)?.reasons?.joinToString() ?: "interrupted")
                }
            }
            if (failure != null && it !is CliInputTooLargeException) scheduleOverflowRetry(session, failure)
            if (Logging.isRequestLoggingEnabled()) {
                Logging.log(TAG, "handleMessageComplete: $it")
                Logging.log(TAG, it.stackTraceToString())
            }
        }.onSuccess {
            if (workRun?.waiting == true) {
                runId?.let(session::discardMessageRun)
                return@onSuccess
            }
            if (selected != null) {
                codex?.sessions?.edit(conversationId.toString()) { dialog ->
                    if (dialog.turn?.id != selected.id) dialog else
                        dialog.copy(turn = selected.copy(
                            awaitingApproval = generationEnd == GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL,
                        ))
                }
            }
            if (revision != null) {
                // A replacement draft is part of the same turn. Do not repeat title, suggestions or memory jobs.
                if (!completeReply) addError(
                    IllegalStateException(collaborationStatus.incomplete),
                    conversationId, title = context.getString(R.string.error_title_regenerate_message),
                )
                return@onSuccess
            }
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

            if (freehand != null) return@onSuccess
            when (generationEnd) {
                GenerationChunk.GenerationEnd.Reason.COMPLETED -> {
                    val nativeTitle = nativeConversationTitle?.trim()?.takeIf { it.isNotEmpty() }
                    when {
                        settingsStore.settingsFlow.value.titleModelId != null ->
                            launchAutoTitleGeneration(conversationId, finalConversation)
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
                    if (latestSettings.titleModelId != null || !latestSettings.enableDeepSeekTitle && !nativeTitleActuallyRequested) {
                        launchAutoTitleGeneration(conversationId, finalConversation)
                    }
                }
                else -> {
                    // STEP_LIMIT / 未完成不启动新的原生标题任务；老逻辑在方案一/二都未启用时保持不变
                    val latestSettings = settingsStore.settingsFlow.value
                    if (latestSettings.titleModelId != null || !latestSettings.enableDeepSeekTitle && !nativeTitleActuallyRequested) {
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

    internal suspend fun agyDefaultMode(workspace: WorkspaceEntity?): AgyProfileMode {
        if (workspace == null || workspace.remoteEnabled) return AgyProfileMode.NATIVE_ALIGNED
        return withContext(Dispatchers.IO) {
            workspaceRepository.localWorkspaceDir(workspace.id, createIfMissing = false)?.let {
                agyGuardConfigStore.load(it).defaultMode
            } ?: AgyProfileMode.NATIVE_ALIGNED
        }
    }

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

    suspend fun resolveCliProfileMode(conversationId: Uuid): AgyProfileMode? {
        val conversation = getConversationIfLoaded(conversationId)
            ?: conversationRepo.getConversationById(conversationId, seedBaseline = false)
        return conversation?.let { resolveCliProfileMode(it) }
    }

    suspend fun resolveCliProfileMode(conversation: Conversation): AgyProfileMode? {
        val cli = conversation.cliSession?.takeIf { it.agentId == CliAgent.AGY } ?: return null
        if (cli.isFreehandAgy) return AgyProfileMode.FREEHAND
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(conversation.assistantId) ?: return null
        val id = assistant.workspaceId?.toString() ?: return cli.profileMode.forSharedWorkspace()
        val config = withContext(Dispatchers.IO) {
            workspaceRepository.localWorkspaceDir(id, createIfMissing = false)?.let { agyGuardConfigStore.load(it) }
        }
        return agyProfileStore?.resolveEffectiveMode(cli, config ?: AgyGuardConfig(), usesSharedWorkspace = false)
    }

    private suspend fun requireLocalWorkspaceForCli(conversation: Conversation): String {
        if (conversation.cliSession?.isFreehandAgy == true) return preflightFreehandAgy(conversation).id
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId)
        return resolveCliWorkspace(assistant, settings).first
    }

    /** Reserve the queue before suspending for ACP. Consecutive selections finish in order before the next send. */
    private suspend fun configureCli(
        conversationId: Uuid,
        expectedRevision: Long? = null,
        expectedAgentId: String? = null,
        change: suspend (Conversation) -> ConversationCliSession?,
    ) = withConversationSession(conversationId) { session ->
        initializeSession(session)
        val queuedFrom = synchronized(session) {
            requireIdle(session, conversationId, allowQueued = session.messageQueue.state.value.paused, allowCliChoices = true)
            session.pendingCliChoices++
            session.state.value
        }
        try {
            session.cliChoiceMutex.withLock {
                val current = session.state.value
                val before = current.cliSession
                if (current.generation != queuedFrom.generation || current.assistantId != queuedFrom.assistantId ||
                    before?.isFreehandAgy != queuedFrom.cliSession?.isFreehandAgy ||
                    before?.freehandWorkspaceId != queuedFrom.cliSession?.freehandWorkspaceId ||
                    before?.agentId != queuedFrom.cliSession?.agentId || before?.acpSessionId != queuedFrom.cliSession?.acpSessionId ||
                    expectedRevision != null && current.revision != expectedRevision ||
                    expectedAgentId != null && before?.agentId != expectedAgentId
                ) throw MutationConflictException("CLI selection changed")
                val next = change(current)
                if (next == before) return@withLock
                val manager = acpSessionManager
                val live = manager?.liveChannel(conversationId)
                val sameProfile = before != null && next != null && before.agentId == next.agentId &&
                    before.usesSharedWorkspace == next.usesSharedWorkspace &&
                    before.freehandWorkspaceId == next.freehandWorkspaceId &&
                    before.profileMode == next.profileMode && before.workspaceAgentName == next.workspaceAgentName &&
                    before.replaceWorkspaceAgentBody == next.replaceWorkspaceAgentBody &&
                    before.acpSessionId == next.acpSessionId
                if (!sameProfile) manager?.closeConversation(conversationId)
                if (!sameProfile || manager == null || live == null || !live.isOpen || live.sessionId != before.acpSessionId ||
                    before.modelId == next.modelId && before.modeId == next.modeId && before.configValues == next.configValues
                ) {
                    commitCliSession(session, current, next, expectedRevision)
                    return@withLock
                }
                val process = manager.liveSession(conversationId)?.takeIf { it.channel(live.sessionId) === live }
                try {
                    manager.withCurrentChannel(conversationId, live.sessionId) { channel ->
                        if (channel !== live) throw MutationConflictException("CLI connection changed")
                        val confirmed = withTimeoutOrNull(AcpSessionManager.PROBE_TIMEOUT_MS) {
                            if (next.agentId == CliAgent.AGY) {
                                val failed = applyCliChoices(channel, next)
                                if (failed.isNotEmpty()) throw IllegalArgumentException(collaborationStatus.agyOptions(failed.joinToString()))
                            } else {
                                // Custom agents may accept options not listed in their catalogue.
                                for ((id, value) in next.configValues) {
                                    if (value != before.configValues[id]) channel.setConfigOption(id, value)
                                }
                                if (next.modelId != null && next.modelId != before.modelId) channel.setModel(next.modelId)
                                if (next.modeId != null && next.modeId != before.modeId) channel.setMode(next.modeId)
                            }
                            next.withConfirmedThoughtLevel(channel.runtime.value)
                        } ?: throw IllegalArgumentException(context.getString(R.string.cli_choice_failed))
                        if (!live.isOpen || manager.liveChannel(conversationId) !== channel) {
                            throw MutationConflictException("CLI connection changed")
                        }
                        commitCliSession(session, current, confirmed, expectedRevision)
                    }
                } catch (failure: Throwable) {
                    // A partial option change or a failed durable commit makes this process unsafe to reuse.
                    if (before.agentId == CliAgent.AGY && session.messageQueue.state.value.messages.isNotEmpty() &&
                        (before.modelId != next.modelId || before.configValues != next.configValues)
                    ) session.messageQueue.holdForChoice { it.answer }
                    if (process != null) withContext(NonCancellable) { manager.retireIdleImmediate(process) }
                    throw failure
                }
            }
        } finally {
            synchronized(session) {
                session.pendingCliChoices--
                if (session.pendingCliChoices == 0) dispatchNextQueuedMessage(conversationId)
            }
        }
    }

    private fun ConversationCliSession.selectOptions(
        conversationId: Uuid,
        model: String? = null,
        mode: String? = null,
        option: Pair<String, String>? = null,
    ): ConversationCliSession {
        val live = liveCliSession(conversationId)?.takeIf { it.isOpen && it.sessionId == acpSessionId }
        val runtime = live?.runtime?.value
        val cached = if (runtime == null) acpSessionManager?.catalogStore?.resolve(agentId, hostKey)
            ?.takeIf { hostKey == null || it.hostKey == hostKey } else null
        val options = runtime?.configOptions ?: cached?.configOptions.orEmpty()
        val values = configValues.toMutableMap()
        var nextModel = modelId
        var nextMode = modeId
        var inherited = inheritedThoughtLevel
        val requestedOption = option?.let { selected -> options.firstOrNull { it.id == selected.first } }
        val category = requestedOption?.category ?: option?.first
        fun select(category: String, value: String): String? {
            val matching = options.firstOrNull { it.category == category || it.id == category }
            values.remove(category)
            matching?.let { values.remove(it.id) }
            if (matching == null || matching.options.none { it.id == value }) return value
            values[matching.id] = value
            return null
        }
        if (!model.isNullOrBlank()) nextModel = select("model", model)
        if (!mode.isNullOrBlank()) nextMode = select("mode", mode)
        if (option != null) {
            values[option.first] = option.second
            when (category) {
                "model" -> nextModel = null
                "mode" -> nextMode = null
            }
        }
        if (agentId == CliAgent.AGY) {
            if (nextModel != null && !model.isNullOrBlank() &&
                (runtime?.models ?: cached?.models).orEmpty().any { it.id == nextModel }
            ) {
                // AGY's legacy catalogue selects the complete variant, including its thinking level.
                values.remove("thought_level")
                inherited = false
            } else if (option?.first == "thought_level") {
                inherited = false
            } else if ((category == "model" || !model.isNullOrBlank()) && (nextModel != modelId || values != configValues)) {
                val previous = runtime?.configOptions?.firstOrNull { it.id == "thought_level" }
                    ?.currentValue?.takeIf { it.isNotBlank() } ?: values["thought_level"]
                if (previous != null) values["thought_level"] = previous
                inherited = previous != null
            }
        }
        return copy(modelId = nextModel, modeId = nextMode, configValues = values, inheritedThoughtLevel = inherited)
    }

    /** Turns the CLI of an (empty) conversation on, off, or to another agent. */
    suspend fun setConversationCli(
        conversationId: Uuid,
        agentId: String?,
        expected: Conversation? = null,
        freehand: Boolean = false,
        expectedWorkspaceId: String? = null,
        expectedWorkspaceMode: WorkspaceMode? = null,
    ) = configureCli(conversationId, expected?.revision) { conversation ->
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId)
        if (expected != null) {
            if (expected.generation != conversation.generation || expected.assistantId != conversation.assistantId ||
                expected.cliSession != conversation.cliSession || conversation.messageNodes.isNotEmpty() ||
                assistant?.enabled != true || agentId != null && CliAgent.find(settings, agentId) == null
            ) throw MutationConflictException("CLI selection changed")
            if (getMessageQueueStateIfLoaded(conversationId)?.messages?.isNotEmpty() == true) {
                throw ConversationBusyException(conversationId.toString(), listOf("QUEUED_MESSAGES"))
            }
        }
        val usesShared = agentId != null && resolveCliWorkspace(assistant, settings).second
        val current = conversation.cliSession
        val workspace = assistant?.workspaceId?.let { workspaceRepository.getById(it.toString()) }
        if (expectedWorkspaceId != null && expectedWorkspaceId != workspace?.id ||
            expectedWorkspaceMode != null && expectedWorkspaceMode != workspace?.mode ||
            freehand && (agentId != CliAgent.AGY || workspace?.mode != WorkspaceMode.FREEHAND || usesShared)
        ) throw MutationConflictException(FREEHAND_AGY_UNAVAILABLE)
        if (current?.agentId == agentId && current?.usesSharedWorkspace == usesShared &&
            current.isFreehandAgy == freehand && (!freehand || current.freehandWorkspaceId == workspace?.id)
        ) return@configureCli current
        if (conversation.messageNodes.isNotEmpty() && (freehand || current?.isFreehandAgy == true)) {
            throw MutationConflictException("请另开对话切换 Antigravity 配置。")
        }
        agentId?.let {
            CliAgent.initialSession(
                agentId = it,
                defaultPermissionMode = settings.defaultCliPermissionMode,
                assistantPermissionMode = assistant?.defaultCliPermissionMode,
                currentPermissionMode = current?.permissionMode,
                agentDefaults = settings.cliAgentDefaults,
                usesSharedWorkspace = usesShared,
                profileMode = current?.profileMode.takeUnless { current?.isFreehandAgy == true },
                freehandWorkspaceId = workspace?.id.takeIf { freehand },
            )
        }
    }

    /** Atomic Web API entry, including explicit exit on remote workspaces. */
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
        expectedRevision: Long? = null,
        expectedFreehand: Boolean? = null,
        freehand: Boolean? = null,
    ) = configureCli(conversationId, expectedRevision) { conversation ->
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId)
        val wsId = assistant?.workspaceId
        val remote = isRemoteWorkspace(wsId)
        val usesShared = wsId == null
        val hasCliOptions = permissionMode != null || !modelId.isNullOrBlank() || !modeId.isNullOrBlank() ||
            hasProfileMode || hasWorkspaceAgentName || replaceWorkspaceAgentBody != null
        val exit = hasAgentId && agentId == null
        if (remote && (!exit || hasCliOptions)) {
            throw CliRemoteWorkspaceUnsupportedException(context.getString(R.string.cli_error_remote_workspace))
        }
        val current = conversation.cliSession
        val wasFreehand = current?.isFreehandAgy == true
        if (expectedFreehand != null && expectedFreehand != wasFreehand) throw MutationConflictException("CLI selection changed")
        if (exit) return@configureCli null
        val target = if (hasAgentId) agentId else current?.agentId
        val wantsFreehand = freehand ?: if (hasProfileMode) profileMode == AgyProfileMode.FREEHAND else wasFreehand && target == CliAgent.AGY
        val workspace = wsId?.let { workspaceRepository.getById(it.toString()) }
        if (wantsFreehand && (target != CliAgent.AGY || workspace?.mode != WorkspaceMode.FREEHAND ||
                hasProfileMode && profileMode != AgyProfileMode.FREEHAND) ||
            !wantsFreehand && profileMode == AgyProfileMode.FREEHAND ||
            wasFreehand && current.freehandWorkspaceId != workspace?.id ||
            (wantsFreehand != wasFreehand && (expectedFreehand == null || conversation.messageNodes.isNotEmpty())) ||
            expectedFreehand == null && hasAgentId && target == CliAgent.AGY && current?.agentId != target && workspace?.mode == WorkspaceMode.FREEHAND
        ) throw MutationConflictException("CLI selection changed")
        if (hasAgentId && agentId != null && usesShared &&
            workspaceRepository.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId) == null
        ) throw IllegalArgumentException(context.getString(R.string.cli_error_no_workspace))

        val base = if (target != null && (current?.agentId != target || wantsFreehand != wasFreehand)) {
            CliAgent.initialSession(
                agentId = target,
                freehandWorkspaceId = workspace?.id.takeIf { wantsFreehand },
                defaultPermissionMode = settings.defaultCliPermissionMode,
                assistantPermissionMode = assistant?.defaultCliPermissionMode,
                currentPermissionMode = current?.permissionMode,
                explicitPermissionMode = permissionMode,
                agentDefaults = settings.cliAgentDefaults,
                usesSharedWorkspace = usesShared,
            )
        } else current ?: return@configureCli null
        val requestedProfile = if (wantsFreehand) AgyProfileMode.FREEHAND else if (hasProfileMode) profileMode else base.profileMode
        val next = base.copy(
            permissionMode = permissionMode ?: base.permissionMode,
            profileMode = if (usesShared) requestedProfile.forSharedWorkspace() else requestedProfile,
            workspaceAgentName = when {
                usesShared -> null
                hasWorkspaceAgentName -> workspaceAgentName?.trim()?.takeIf { it.isNotEmpty() }
                else -> base.workspaceAgentName
            },
            replaceWorkspaceAgentBody = replaceWorkspaceAgentBody ?: base.replaceWorkspaceAgentBody,
            usesSharedWorkspace = usesShared,
        )
        val changed = base.profileMode != next.profileMode || base.usesSharedWorkspace != next.usesSharedWorkspace ||
            base.workspaceAgentName != next.workspaceAgentName || base.replaceWorkspaceAgentBody != next.replaceWorkspaceAgentBody
        next.copy(
            agentProfileHash = next.agentProfileHash.takeUnless { changed },
            needsHistorySeed = next.needsHistorySeed || changed && next.acpSessionId != null,
        )
            .selectOptions(conversationId, modelId, modeId)
    }

    /** Updates `agy` profile mode / workspace agent options on an active CLI conversation. */
    suspend fun setCliProfileOptions(
        conversationId: Uuid,
        profileMode: AgyProfileMode? = null,
        workspaceAgentName: String? = null,
        clearWorkspaceAgentName: Boolean = false,
        replaceWorkspaceAgentBody: Boolean? = null,
    ) = configureCli(conversationId) { conversation ->
        val current = conversation.cliSession ?: return@configureCli null
        if (current.isFreehandAgy || profileMode == AgyProfileMode.FREEHAND) {
            throw MutationConflictException("请通过代理选择切换 Freehand。")
        }
        val next = current.copy(
            profileMode = profileMode ?: current.profileMode,
            workspaceAgentName = when {
                clearWorkspaceAgentName -> null
                workspaceAgentName != null -> workspaceAgentName.trim().takeIf { it.isNotEmpty() }
                else -> current.workspaceAgentName
            },
            replaceWorkspaceAgentBody = replaceWorkspaceAgentBody ?: current.replaceWorkspaceAgentBody,
        )
        if (current == next) current else next.copy(
            agentProfileHash = null,
            needsHistorySeed = current.needsHistorySeed || current.acpSessionId != null,
        )
    }

    private suspend fun collaborationBoardSettings(conversation: Conversation, assistant: Assistant) =
        boardRepository.effectiveBoardId(conversation.id.toString(), assistant.id.toString())
            ?.let { boardRepository.getBoard(it)?.decodeSettings() }

    private suspend fun companionVisible(conversation: Conversation, assistant: Assistant) =
        conversation.companionVisible(assistant, collaborationBoardSettings(conversation, assistant))

    private fun cliUserBlocks(message: UIMessage, visible: Boolean): UIMessage {
        val diced = DiceRecord.withUserBlocks(message)
        return if (visible) StewardRecord.withUserBlock(BoardRecord.withUserBlock(diced)) else diced
    }

    private data class CliTools(
        val exposed: Map<String, BridgeTool>,
        val collaborationIdentity: String?,
        val specialistWireName: String?,
        val preview: List<me.rerere.rikkihub.data.cli.AgySpecialistPreview> = emptyList(),
        val canRequest: Boolean = false,
    ) {
        fun promptHash(prompt: String) =
            CliPrompts.hash(if (collaborationIdentity == null) prompt else "$prompt\u0000$collaborationIdentity")
    }

    private suspend fun cliToolsFor(
        conversation: Conversation,
        assistant: Assistant,
        settings: Settings,
        profileMode: AgyProfileMode?,
        visible: Boolean,
        collaboration: CollaborationConfig,
        skillDelivery: CliPrompts.SkillDelivery?,
        historyRead: List<CliPrompts.TranscriptEntry>?,
        disabled: Set<String>,
        readOnly: Boolean = false,
    ): CliTools {
        val freehand = profileMode == AgyProfileMode.FREEHAND
        val native = if (freehand) mutableListOf() else AcpLocalBridge.nativeToolsToBridge(
            chatToolFactory.buildCliNativeTools(
                settings, assistant,
                bridgeSkills = skillDelivery?.takeIf { it.via == CliPrompts.SkillDelivery.Via.TOOL }?.entries.orEmpty().map { it.skill },
                configurationChat = conversation.takeIf {
                    skillDelivery?.entries?.any { entry -> entry.skill.isBuiltin && entry.skill.name == SkillManager.CONFIGURATION } == true
                },
            ).filterNot {
                // ask_user can only be answered by GenerationLoop. AGY owns its interactive questions.
                profileMode != null && it.name == BuiltinToolIds.ASK_USER
            },
        ).toMutableList()
        val project = if (freehand) null else projects?.projectAccess(conversation)
        val taskTools = if (project == null) emptyList() else listOf(project.tool()) + chatToolFactory.vaultTools(conversation)
        native += AcpLocalBridge.nativeToolsToBridge(taskTools)
        if (!freehand && historyRead != null) native += AcpLocalBridge.buildHistoryReadTool(historyRead)
        val exposed = AcpLocalBridge.buildExposedTools(
            nativeTools = native,
            externalTools = if (freehand) emptyList() else AcpLocalBridge.externalToolsForAssistant(mcpManager, assistant),
        ).toMutableMap()
        val explicit = !conversation.automaticCollaboration(assistant)
        val boardId = boardRepository.effectiveBoardId(conversation.id.toString(), assistant.id.toString())
        val managedAgy = profileMode != null && profileMode != AgyProfileMode.RAW_AGY
        val cli = conversation.cliSession
        // After opening, a null profile with a saved session ID means legacy RAW. Freeze the
        // inherited managed choice now so the first directory and its later admission agree.
        val projected = if (managedAgy && cli != null && cli.profileMode == null) {
            conversation.copy(cliSession = cli.copy(profileMode = profileMode))
        } else conversation
        // RAW and non-agy agents retain their original board_request only.
        val legacyBoard = !explicit && visible && boardId != null
        val unsupported = if (explicit && profileMode == AgyProfileMode.RAW_AGY) collaborationStatus.raw else null
        if (!readOnly) boardSteward?.reportMainToolProblem(conversation.id, unsupported)
        val additions = if (managedAgy || legacyBoard) mainToolsFor(projected, preview = readOnly) else emptyList()
        val identities = mutableListOf<String>()
        val combinedRequest = managedAgy && explicit &&
            additions.any { it.tool.name == BuiltinToolIds.BOARD_REQUEST } &&
            additions.any { it.tool.name == BuiltinToolIds.COMPANION_REQUEST } &&
            "${AcpLocalBridge.NATIVE_PREFIX}${BuiltinToolIds.COMPANION_REQUEST}" !in disabled &&
            "${AcpLocalBridge.NATIVE_PREFIX}${BuiltinToolIds.BOARD_REQUEST}" !in disabled &&
            settings.toolOverrides[BuiltinToolIds.BOARD_REQUEST]?.isBlank() != false
        var specialistWireName: String? = null
        var canRequest = false
        var preview = emptyList<me.rerere.rikkihub.data.cli.AgySpecialistPreview>()
        for (issued in additions) {
            if (combinedRequest && issued.tool.name == BuiltinToolIds.BOARD_REQUEST) continue
            val bridged = AcpLocalBridge.nativeToolsToBridge(listOf(issued.tool)).single()
            val name = AcpLocalBridge.buildExposedTools(listOf(bridged)).keys.single()
            if (name in disabled) continue
            if (name in exposed) {
                if (!readOnly) boardSteward?.reportMainToolProblem(conversation.id, "${collaborationStatus.toolNames} $name")
                continue
            }
            identities += "$name:${issued.channelIdentity}:${CliPrompts.hash("${bridged.description}\n${bridged.inputSchema}")}"
            val permits = if (issued.tool.name == BuiltinToolIds.INVOKE_SPECIALIST) {
                specialistWireName = name
                preview = issued.preview
                val execution = settings.toolExecution
                Semaphore(if (execution.isBuiltinParallel(issued.tool.name)) execution.effectiveLimit() else 1)
            } else null
            if (issued.tool.name == BuiltinToolIds.COMPANION_REQUEST) canRequest = true
            val description = if (combinedRequest && issued.tool.name == BuiltinToolIds.COMPANION_REQUEST) {
                "${bridged.description.orEmpty()} For a board update, describe the change in request and set mode to async."
            } else bridged.description
            exposed[name] = bridged.copy(description = description, execute = { args ->
                // MCP calls bypass GenerationLoop. Admit only this prompt's specialist calls here.
                suspend fun executeCurrent(): List<UIMessagePart> {
                    currentCoroutineContext().ensureActive()
                    val original = issued.identity(args)
                    val current = getConversationFlow(conversation.id).value
                    val latest = mainToolsFor(current).singleOrNull {
                        it.tool.name == issued.tool.name && it.catalogueIdentity == issued.catalogueIdentity
                    }
                    if (original == null || latest?.identity(args) != original) {
                        val reason = collaborationStatus.accessChanged
                        boardSteward?.reportMainToolProblem(conversation.id, reason)
                        error(reason)
                    }
                    return bridged.execute(args)
                }
                suspend fun runAdmitted() = if (permits == null) executeCurrent() else permits.withPermit { executeCurrent() }
                runAdmitted()
            })
        }
        // An unchanged implicit board exposes the same board_request as before collaboration modes.
        val identity = if (legacyBoard && identities.size == 1) null else if (explicit || !visible || boardId != null || identities.isNotEmpty()) {
            val audience = listOf(visible, assistant.id, boardId, conversation.generation,
                collaboration.executionSettings(), identities)
            val policy = if (managedAgy) listOf(conversation.subagents, assistant.subagents) else emptyList()
            CliPrompts.hash((audience + policy).joinToString("\u0000"))
        } else null
        exposed.keys.removeAll(disabled)
        // The compact tool guide omits long descriptions and nested schemas. A change still invalidates AGY's cached tool list.
        val tools = if (managedAgy) AcpLocalBridge.withManagedTools(exposed, disabled) else exposed
        val signature = if (taskTools.isNotEmpty() || managedAgy && tools.isNotEmpty()) {
            AcpLocalBridge.catalogueHash(identity.orEmpty() + project?.cliIdentity.orEmpty(), tools)
        } else identity
        return CliTools(tools, signature, specialistWireName, preview, canRequest)
    }

    /** Strictly read-only pre-send composition preview + parsed host `transcript.jsonl` trace for `AgyGuardSheet` & Web API. */
    suspend fun buildAgyContextPreview(conversationId: Uuid): Pair<AgyContextPreview, AgyTranscriptTrace>? =
        previewAgy(conversationId, null)

    private suspend fun previewAgy(conversationId: Uuid, preparedTurn: PreparedTurn?): Pair<AgyContextPreview, AgyTranscriptTrace>? {
        val profileStore = agyProfileStore ?: return null
        val policy = ContextJournal.policy(conversationId)
        val stored = sessions[conversationId]?.state?.value
            ?: conversationRepo.getConversationById(conversationId, seedBaseline = false)
            ?: return null
        val conversation = policy.project(stored).withoutProjectHistory()
        val cli = conversation.cliSession ?: return null
        if (cli.agentId != CliAgent.AGY) return null
        val freehand = cli.isFreehandAgy
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId)?.let(policy::assistant) ?: return null
        val (workspaceId, usesShared) = runCatching { resolveCliWorkspace(assistant, settings) }.getOrNull() ?: return null
        val isStandaloneShared = workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
        val workspace = if (isStandaloneShared) null else (workspaceRepository.getById(workspaceId) ?: return null)
        if (workspace?.remoteEnabled == true || freehand && !cli.belongsToFreehandWorkspace(assistant, workspace)) return null
        val filesScope = if (!usesShared && conversation.workspaceCwdScoped) {
            me.rerere.workspace.WorkspaceFilesScope.normalize(conversation.workspaceCwd)
        } else null
        val messages = conversation.cliHistoryMessages().limitContext(assistant.contextMessageLimit)
        val previewAwaitingIds = messages.filter { cli.awaitingHistory(it) && it.id.toString() !in cli.agyOmitted }
            .mapTo(hashSetOf()) { it.id }
        val previewHistory = if (previewAwaitingIds.isEmpty()) messages else messages.filterNot { it.id in previewAwaitingIds }
        val hostBinding = cliHostBinding(workspaceId)
        val sameOwner = cli.acpSessionId?.let { cli.localBinding == conversation.cliBinding(hostBinding, it) } ?: true
        val hasUploadAttachments = messages.any { msg ->
            msg.parts.any { it is UIMessagePart.Image || it is UIMessagePart.Document || it is UIMessagePart.Audio || it is UIMessagePart.Video }
        }
        val availableTargets = if (freehand) emptySet() else if (usesShared) {
            buildSet { if (hasUploadAttachments) add("/upload") }
        } else {
            workspaceRepository.exposedTargetsReadOnly(workspaceId, filesScope).withBuiltinSkillsMount()
        }
        val exposeUpload = "/upload" in availableTargets
        val rootfsEnv = if (freehand || usesShared) null else workspace?.let { workspaceRepository.rootfsEnvironment(it) }
        val localWsDir = workspaceRepository.localWorkspaceDir(workspaceId, createIfMissing = false)
        val localFilesDir = if (usesShared) null else workspaceRepository.localFilesDir(workspaceId)
        val guardConfig = localWsDir?.let { withContext(Dispatchers.IO) { agyGuardConfigStore.load(it) } } ?: AgyGuardConfig()

        val boardSettingsForTools = if (freehand) null else collaborationBoardSettings(conversation, assistant)
        val collaborationForTools = conversation.resolveCollaboration(assistant, boardSettingsForTools)
        val projectedSubagents = if (freehand) emptyList() else AgyProfileStore.nativeWorkspaceSubagents(
            conversation, assistant, workspace, guardConfig, collaborationForTools,
        )
        val allowNativeSubagents = projectedSubagents.isNotEmpty()
        val effectiveMode = profileStore.resolveEffectiveMode(cli, guardConfig, usesShared)
        val managed = effectiveMode != AgyProfileMode.RAW_AGY
        val exposedTargets = if (managed) availableTargets - setOf("/skills", "/builtin_skills") else availableTargets
        val disabledNative = policy.disabledNativeTools(effectiveMode, cli.replaceWorkspaceAgentBody).let { disabled ->
            if (freehand && workspace != null && !workspaceRepository.freehandCommandAvailable(workspace, conversation.workspaceCwd, filesScope))
                disabled + "run_command" else disabled
        }
        val selection = withContext(Dispatchers.IO) {
            profileStore.selectTools(cli, workspace, localFilesDir, filesScope, assistant, guardConfig,
                usesShared, allowNativeSubagents, disabledNative)
        }
        val hasReadFileTool = effectiveMode == AgyProfileMode.RAW_AGY || "read_file" in selection.effective
        val boardAware = !freehand && conversation.companionVisible(assistant, boardSettingsForTools)
        val toolScope = conversation.toolScope(hostBinding, effectiveMode, selection.effective, guardConfig)
        val rawTranscript = if (freehand) {
            settings.cliHistoryPrompt.freehandTranscript(previewHistory, filesScope, sameOwner, toolScope)
        } else if (previewHistory.isNotEmpty()) {
            CliPrompts.transcript(previewHistory.map { cliUserBlocks(it, boardAware) }, filesScope, exposeUpload,
                includeToolResults = sameOwner, toolScope = toolScope,
                allowedBuiltinTools = selection.effective.toSet().takeIf { managed })
        } else {
            emptyList()
        }
        val archiveOwner = conversation.cliBinding(hostBinding, "archive")
        val isolated = freehand || withContext(Dispatchers.IO) {
            acpSessionManager?.history?.ownsArchive(conversationId, archiveOwner) == false
        } || policy.excluded.isNotEmpty() || policy.corrections.isNotEmpty() || policy.invalidated.isNotEmpty() || policy.temporary.isNotEmpty() ||
            conversation.currentMessages.any { it.isClearContextCheckpoint } || messages.size < conversation.activeHistory().size
        val transcript = if (settings.cliHistoryPrompt.enabled && !isolated) withContext(Dispatchers.IO) {
            acpSessionManager?.history?.deliveryEntries(conversationId, rawTranscript,
                conversation.messageNodes.lastOrNull { it.currentMessage.activeCheckpoint }?.id) ?: rawTranscript
        } else rawTranscript
        val userNotes = if (!isolated && messages.isNotEmpty()) {
            withContext(Dispatchers.IO) { acpSessionManager?.history?.readUserNotes(conversationId) }
        } else null
        val inlineHistory = if (settings.cliHistoryPrompt.enabled && transcript.isNotEmpty()) {
            CliHistory.buildInlineHistory(transcript, userNotes, disabledTools = if (freehand) policy.disabledTools + "rk__history_read" else policy.disabledTools,
                fileGuide = settings.cliHistoryPrompt.guide.takeIf { hasReadFileTool })
        } else null
        val skillDelivery = if (freehand) null else CliPrompts.skillDelivery(
            assistant = assistant,
            allSkills = skillManager?.listSkillsReadOnly().orEmpty(),
            usesSharedWorkspace = usesShared,
            canReadFiles = hasReadFileTool,
            managed = managed,
            excludedSkills = guardConfig.excludedSkills,
            exposedTargets = exposedTargets,
            filesScope = filesScope,
        )

        val canReadHistory = hasReadFileTool && !usesShared
        val canonicalHistoryFingerprint = CliPrompts.historyFingerprint(messages.withoutOldProjectCalls().filterNot(cli::awaitingHistory))
        val cliTools = cliToolsFor(
            stored, assistant, settings, profileMode = effectiveMode, visible = boardAware, readOnly = true,
            collaboration = collaborationForTools,
            skillDelivery = skillDelivery,
            historyRead = transcript.takeIf { settings.cliHistoryPrompt.enabled && !canReadHistory &&
                (cli.historyLookup || cli.acpSessionId == null && inlineHistory?.truncated == true) },
            disabled = policy.disabledTools,
        )
        val exposedTools = cliTools.exposed
        val memoryFiles = if (freehand) emptyList() else memoriesFor(assistant).projectMemory(policy, assistant.memoryId)
        val cheatSheet = AcpLocalBridge.buildToolCheatSheet(exposedTools, managed = effectiveMode != AgyProfileMode.RAW_AGY)
            .takeIf { it.isNotBlank() }
        val cliModel = cliVirtualModel(cli)
        val previewTurn = preparedTurn ?: prepareTurn(
            conversation = conversation,
            assistant = assistant,
            model = cliModel,
            messages = messages,
            generationType = GenerationType.NORMAL,
            dryRun = true,
            freehandMode = freehand,
        )
        val (appendix, appendixSections) = if (freehand) "" to emptyList() else CliPrompts.rikkihubAppendixDetailed(
            assistant = assistant,
            settings = settings,
            exposedTargets = exposedTargets,
            filesScope = filesScope,
            rootfsEnvironment = rootfsEnv,
            usesSharedWorkspace = usesShared,
            memoryFiles = memoryFiles,
            bridgedToolCheatSheet = cheatSheet,
            managedTools = exposedTools.keys.takeIf { managed },
            skillDelivery = skillDelivery?.takeUnless { it.via == CliPrompts.SkillDelivery.Via.TOOL && "rk__use_skill" !in exposedTools },
        )
        val (prompt, stablePromptSections) = if (freehand) CliTavernAdapter.buildFreehandStablePromptDetailed(
            previewTurn, CliTavernAdapter.freehandPrompt("run_command" in selection.effective),
        )
            else CliTavernAdapter.buildStablePromptDetailed(previewTurn, appendix, appendixSections)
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
                allowNativeSubagents = allowNativeSubagents,
                disabledNativeTools = disabledNative,
                selection = selection,
                bridgedToolGuide = cheatSheet,
                skillDelivery = skillDelivery?.takeUnless { it.via == CliPrompts.SkillDelivery.Via.TOOL && "rk__use_skill" !in exposedTools },
                catalogueIdentity = cliTools.collaborationIdentity,
                freehandDeviceFingerprint = if (freehand) workspaceRepository.freehandDeviceFingerprint(workspaceId, filesScope) else null,
            )
        }

        val isManagedAgy = prepared.effectiveMode != AgyProfileMode.RAW_AGY
        val effectiveProfileHash = prepared.agentProfileHash
        val effectiveRuntimeGeneration = workspaceRepository.cliHostGeneration(workspaceId)
        val liveSnapshot = acpSessionManager?.livePreviewSnapshot(conversationId, cli.acpSessionId)
        val reuseDecision = resolveAgySessionReuse(
            AgySessionReuseInput(
                cli = cli,
                effectiveMode = prepared.effectiveMode,
                resolvedWorkspaceAgentName = selection.chosen?.name,
                replaceWorkspaceAgentBody = cli.replaceWorkspaceAgentBody,
                usesSharedWorkspace = usesShared,
                workspaceId = workspaceId,
                sameOwner = sameOwner,
                effectiveRuntimeGeneration = effectiveRuntimeGeneration,
                canonicalHistoryFingerprint = canonicalHistoryFingerprint,
                processLaunchHash = effectiveProfileHash,
                isManagedAgy = isManagedAgy,
                liveChannelSessionId = liveSnapshot?.activeSessionId,
                liveProcessLaunchHash = liveSnapshot?.agyProfileHash,
                liveChannelSystemAppend = liveSnapshot?.systemAppend,
                desiredSystemAppend = if (isManagedAgy) prepared.systemPromptAppend else prompt,
                legacyProfileHashes = prepared.legacyProfileHashes,
            ),
        )
        val hostKeyDiverged = reuseDecision.hostKeyDiverged
        val generationDiverged = reuseDecision.generationDiverged
        val rebuildReasons = reuseDecision.reasons
        val willRebuild = reuseDecision.willRebuild
        val diskProfileStatus = when {
            !isManagedAgy -> "NOT_APPLICABLE"
            withContext(Dispatchers.IO) { profileStore.hasDiskMainAgentFile(conversationId, prepared.resolvedAgentName, prepared.agentProfileHash) } -> "READY"
            else -> "NOT_WRITTEN"
        }
        val configSyncStatus = when {
            cli.acpSessionId == null -> "NO_SESSION"
            reuseDecision.action is AgyReuseAction.RebuildNewSession -> "REBUILD_REQUIRED"
            reuseDecision.action is AgyReuseAction.ReconnectSameSession -> "RESTORE_PENDING"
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
            worldInfoDedupCandidateCount = dynamicTavern.candidateWorldInfoCount,
            worldInfoDedupSkippedCount = dynamicTavern.skippedByDedupCount,
        )
        val companion = boardSteward?.route(conversation, settings)
        val unavailable = if (isManagedAgy) {
            boardSteward?.directoryProblems?.value?.get(conversationId.toString()).orEmpty().toMutableMap().apply {
                if (companion != null && companion.mode != CollaborationMode.SOLO) {
                    val backend = checkNotNull(boardSteward).resolveBackend(conversation, companion.board, settings, companion.presets)
                    if (backend is CompanionEngine.StewardBackend.Unavailable) put("companion", backend.reason)
                }
            }
        } else mapOf("agy" to collaborationStatus.raw)
        val enrichedPreview = prepared.preview.copy(
            controlledSpecialists = cliTools.preview,
            specialistUnavailable = unavailable,
            canRequest = cliTools.canRequest,
            companionMode = companion?.mode,
            companionName = companion?.specialist?.name,
            dynamicSections = dynamicSections,
            runtimeAlignment = alignment,
        )
        val trace = readAgyTraceForSession(
            conversationId = conversationId,
            cli = cli,
            currentWorkspaceId = workspaceId,
            hostKeyDiverged = hostKeyDiverged,
            generationDiverged = generationDiverged,
        )
        return enrichedPreview to trace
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
        val dynamicSections = mutableListOf<AgyContextSection>()
        val pendingInputs = messages.filter { cli.awaitingHistory(it) && it.id.toString() !in cli.agyOmitted }
        if (pendingInputs.isNotEmpty()) {
            val previewText = pendingInputs.joinToString("\n\n") { it.agyRevisionText() ?: "[附件]" }
            dynamicSections += AgyContextSection(
                key = "pending_inputs",
                label = "Staged send-only messages (${pendingInputs.size})",
                layer = "DYNAMIC_TURN",
                delivery = "USER_PROMPT_BLOCK",
                chars = previewText.length,
                content = previewText,
                note = "下次提问时按原顺序随本轮输入一起发出",
            )
        }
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
        val firstFileSnapshotBlock = if (
            !cli.isFreehandAgy && !usesShared &&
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
        val timeReminderBlock = if (!cli.isFreehandAgy && assistant.enableTimeReminder) {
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
        val projectDelivery = if (!cli.isFreehandAgy) projects?.projectAccess(conversation)?.delivery() else null
        if (projectDelivery != null && projectDelivery.text.isNotBlank()) {
            dynamicSections += AgyContextSection(
                key = "project_delivery",
                label = "Project updates",
                layer = "DYNAMIC_TURN",
                delivery = "USER_PROMPT_BLOCK",
                chars = projectDelivery.text.length,
                content = projectDelivery.text,
            )
        }
        return dynamicSections to dynamicTavern
    }

    private suspend fun agyLinuxDir(id: Uuid, cli: ConversationCliSession, host: String): File? =
        if (cli.agyRevision == null) workspaceRepository.localLinuxDir(host)
        else withContext(Dispatchers.IO) {
            runCatching { agyRevisions.linux(id, cli) }.getOrNull()
        }

    private suspend fun readAgyTraceForSession(
        conversationId: Uuid,
        cli: ConversationCliSession,
        currentWorkspaceId: String,
        hostKeyDiverged: Boolean,
        generationDiverged: Boolean,
    ): AgyTranscriptTrace {
        if (hostKeyDiverged || generationDiverged) {
            return AgyTranscriptTrace(available = false, diagnosticCode = "HOST_MISMATCH")
        }
        if (cli.acpSessionId.isNullOrBlank()) {
            return AgyTranscriptTrace(available = false, diagnosticCode = "NO_SESSION")
        }
        if (generationDiverged) {
            return AgyTranscriptTrace(sessionId = cli.acpSessionId, available = false, diagnosticCode = "HOST_MISMATCH")
        }
        val traceHostId = cli.hostKey ?: currentWorkspaceId
        val traceHostRemote = traceHostId != me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID &&
            workspaceRepository.getById(traceHostId)?.remoteEnabled == true
        val traceLinuxDir = if (traceHostRemote) null else agyLinuxDir(conversationId, cli, traceHostId)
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
            ?: conversationRepo.getConversationById(conversationId, seedBaseline = false)
            ?: return null
        val cli = conversation.cliSession ?: return null
        if (cli.agentId != CliAgent.AGY) return null
        val actualSessionId = cli.acpSessionId ?: return null
        if (actualSessionId != expectedSessionId) return null
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId) ?: return null
        val (resolvedWorkspaceId, _) = runCatching { resolveCliWorkspace(assistant, settings) }.getOrNull() ?: return null
        val traceHostId = cli.hostKey ?: resolvedWorkspaceId
        if (traceHostId != resolvedWorkspaceId ||
            cli.localBinding != conversation.cliBinding(cliHostBinding(traceHostId), actualSessionId)
        ) return null
        val effectiveRuntimeGeneration = workspaceRepository.cliHostGeneration(traceHostId)
        val generationDiverged = cli.runtimeGeneration != null &&
            effectiveRuntimeGeneration != null &&
            cli.runtimeGeneration != effectiveRuntimeGeneration
        if (generationDiverged) return null
        val isStandaloneShared = traceHostId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
        if (!isStandaloneShared && workspaceRepository.getById(traceHostId)?.remoteEnabled == true) return null
        val traceLinuxDir = agyLinuxDir(conversationId, cli, traceHostId) ?: return null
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
            } else {
                val bridge = AcpLocalBridge(ActiveTurnContext(guardContext = evalCtx.copy(config = guardConfig.copy(logDenied = false)))).start()
                try {
                    val escapedToken = bridge.hookToken.replace("'", "'\\''")
                    val hookUrl = bridge.hookEndpointUrl
                    val mcpUrl = bridge.mcpEndpointUrl
                    val script = buildString {
                        appendLine("PATH=\"/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:\${PATH:-}\"")
                        appendLine("export PATH")
                        appendLine("umask 077")
                        appendLine("CFG=\$(mktemp /tmp/.rikki-st.XXXXXX)")
                        appendLine("BODY=\$(mktemp /tmp/.rikki-st-body.XXXXXX)")
                        appendLine("trap 'rm -f \"\$CFG\" \"\$BODY\"' EXIT")
                        appendLine("printf '%s' '{\"hookEventName\":\"PreToolUse\",\"toolCall\":{\"id\":\"selftest\",\"name\":\"read_file\",\"args\":{\"Path\":\"/workspace/README.md\"}}}' > \"\$BODY\"")
                        appendLine("if command -v curl >/dev/null 2>&1; then")
                        appendLine("  TRANSPORT=curl")
                        appendLine("  printf 'header = \"Authorization: Bearer %s\"\\nheader = \"Content-Type: application/json\"\\n' '$escapedToken' > \"\$CFG\"")
                        appendLine("  HOOK_RESP=\$(curl -fsS --noproxy '*' --connect-timeout 2 --max-time 5 -K \"\$CFG\" --data-binary @\"\$BODY\" '$hookUrl' 2>&1 || true)")
                        appendLine("  MCP_CODE=\$(curl -sS --noproxy '*' --connect-timeout 2 --max-time 5 -o /dev/null -w '%{http_code}' -K \"\$CFG\" --data-binary '{}' '$mcpUrl' 2>/dev/null || echo 000)")
                        appendLine("elif BASH_BIN=\$(command -v bash 2>/dev/null || ([ -x /bin/bash ] && printf '%s' /bin/bash || true)); [ -n \"\$BASH_BIN\" ]; then")
                        appendLine("  TRANSPORT=bash")
                        appendLine("  printf \"RIKKI_HOOK_TOKEN='%s'\\n\" '$escapedToken' > \"\$CFG\"")
                        appendLine("  OUT=\$(\"\$BASH_BIN\" -c '")
                        appendLine("    set -euo pipefail")
                        appendLine("    . \"\$1\"")
                        appendLine("    CR=\$(printf \"\\r\")")
                        appendLine("    post_req() {")
                        appendLine("      local url=\"\$1\" body=\"\$2\" rest port path clen status hdr rlen=\"\"")
                        appendLine("      rest=\"\${url#http://127.0.0.1:}\"")
                        appendLine("      port=\"\${rest%%/*}\"")
                        appendLine("      path=\"/\${rest#*/}\"")
                        appendLine("      clen=\$(wc -c < \"\$body\" | tr -d \"[:space:]\")")
                        appendLine("      exec 3<>\"/dev/tcp/127.0.0.1/\$port\"")
                        appendLine("      { printf \"POST %s HTTP/1.1\\r\\nHost: 127.0.0.1:%s\\r\\nAuthorization: Bearer %s\\r\\nContent-Type: application/json\\r\\nContent-Length: %s\\r\\nConnection: close\\r\\n\\r\\n\" \"\$path\" \"\$port\" \"\$RIKKI_HOOK_TOKEN\" \"\$clen\"; cat \"\$body\"; } >&3")
                        appendLine("      IFS= read -r -t 5 status <&3 || { echo \"000|\"; return; }")
                        appendLine("      status=\"\${status%\"\$CR\"}\"")
                        appendLine("      local code=\$(printf \"%s\" \"\$status\" | awk \"{print \\\$2}\")")
                        appendLine("      while IFS= read -r -t 5 hdr <&3; do")
                        appendLine("        hdr=\"\${hdr%\"\$CR\"}\"")
                        appendLine("        [ -z \"\$hdr\" ] && break")
                        appendLine("        case \"\$hdr\" in [Cc][Oo][Nn][Tt][Ee][Nn][Tt]-[Ll][Ee][Nn][Gg][Tt][Hh]:*) rlen=\$(printf \"%s\" \"\${hdr#*:}\" | tr -d \"[:space:]\") ;; esac")
                        appendLine("      done")
                        appendLine("      local resp=\"\"")
                        appendLine("      if [ -n \"\$rlen\" ] && [ \"\$rlen\" -gt 0 ]; then resp=\$(head -c \"\$rlen\" <&3); else resp=\$(cat <&3); fi")
                        appendLine("      exec 3>&- 3<&-")
                        appendLine("      printf \"%s|%s\" \"\$code\" \"\$resp\"")
                        appendLine("    }")
                        appendLine("    R1=\$(post_req \"\$2\" \"\$3\")")
                        appendLine("    printf \"{}\" > \"\$3\"")
                        appendLine("    R2=\$(post_req \"\$4\" \"\$3\")")
                        appendLine("    printf \"HOOK=%s\\nMCP=%s\\n\" \"\${R1#*|}\" \"\${R2%%|*}\"")
                        appendLine("  ' _ \"\$CFG\" '$hookUrl' \"\$BODY\" '$mcpUrl' 2>&1 || true)")
                        appendLine("  HOOK_RESP=\$(printf '%s\\n' \"\$OUT\" | sed -n 's/^HOOK=//p' | head -n 1)")
                        appendLine("  MCP_CODE=\$(printf '%s\\n' \"\$OUT\" | sed -n 's/^MCP=//p' | head -n 1)")
                        appendLine("else")
                        appendLine("  TRANSPORT=none")
                        appendLine("  HOOK_RESP=missing_transport")
                        appendLine("  MCP_CODE=000")
                        appendLine("fi")
                        appendLine("printf 'TRANSPORT=%s\\nHOOK=%s\\nMCP=%s\\n' \"\$TRANSPORT\" \"\$HOOK_RESP\" \"\$MCP_CODE\"")
                    }
                    val res = workspaceRepository.executeLocalCommand(workspaceId, script, timeoutMillis = 15_000L)
                    val transport = res.stdout.lines().firstOrNull { it.startsWith("TRANSPORT=") }?.removePrefix("TRANSPORT=").orEmpty().trim()
                    val hookLine = res.stdout.lines().firstOrNull { it.startsWith("HOOK=") }?.removePrefix("HOOK=").orEmpty()
                    val mcpCode = res.stdout.lines().firstOrNull { it.startsWith("MCP=") }?.removePrefix("MCP=").orEmpty().trim()
                    val expectedDecision = if (isStandaloneShared) "deny" else "allow"
                    val ok = hookLine.contains("\"$expectedDecision\"") && mcpCode == "401"
                    AgySelfTestItem(
                        id = "live_hook_probe",
                        name = "curl_hook_bridge",
                        passed = ok,
                        expected = "hook=$expectedDecision, mcp_with_hook_token=401",
                        actual = "transport=$transport, hook=$hookLine, mcp=$mcpCode",
                        detail = if (ok) "$transport loopback & dual-token isolation OK" else res.stderr.take(200),
                    )
                } finally {
                    bridge.close()
                }
            }
        }
        return AgyGuardEvaluator.runSelfTest(evalCtx, liveHookProbe = liveProbe)
    }

    /** Exits CLI mode in place for an existing conversation, keeping its message history for ordinary chat. */
    suspend fun exitCliToOrdinaryChat(conversationId: Uuid) = configureCli(conversationId) { null }

    suspend fun setCliPermissionMode(conversationId: Uuid, mode: CliPermissionMode) =
        configureCli(conversationId) { it.cliSession?.copy(permissionMode = mode) }

    suspend fun setCliConfigOption(
        conversationId: Uuid,
        configId: String,
        value: String,
        expectedRevision: Long? = null,
        expectedAgentId: String? = null,
    ) = configureCli(conversationId, expectedRevision, expectedAgentId) {
        it.cliSession?.selectOptions(conversationId, option = configId to value)
    }

    suspend fun setCliModel(
        conversationId: Uuid,
        modelId: String,
        expectedRevision: Long? = null,
        expectedAgentId: String? = null,
    ) = configureCli(conversationId, expectedRevision, expectedAgentId) {
        it.cliSession?.selectOptions(conversationId, model = modelId)
    }

    suspend fun setCliMode(
        conversationId: Uuid,
        modeId: String,
        expectedRevision: Long? = null,
        expectedAgentId: String? = null,
    ) = configureCli(conversationId, expectedRevision, expectedAgentId) {
        it.cliSession?.selectOptions(conversationId, mode = modeId)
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
            if (error is CliBusyException && !manager.isRunning(error.conversationId)) {
                throw IllegalStateException(context.getString(R.string.cli_choice_catalog_busy))
            }
            throw cliError(error, agent, targetWorkspaceId)
        }
    }

    /** Ends the agent process; the next message starts a new agent session carrying the chat so far. */
    suspend fun restartCliSession(conversationId: Uuid) = configureCli(conversationId) { conversation ->
        val settings = settingsStore.settingsFlow.first()
        val wsId = settings.getAssistantById(conversation.assistantId)?.workspaceId
        if (isRemoteWorkspace(wsId)) {
            throw CliRemoteWorkspaceUnsupportedException(
                context.getString(R.string.cli_error_remote_workspace),
            )
        }
        val cli = conversation.cliSession ?: return@configureCli null
        cli.reset().copy(profileMode = resolveCliProfileMode(conversation) ?: cli.profileMode)
    }

    fun cliStderrTail(conversationId: Uuid): String? =
        acpSessionManager?.liveSession(conversationId)?.stderrTail()

    private fun liveCliSession(conversationId: Uuid): AcpSession.Channel? = acpSessionManager?.liveChannel(conversationId)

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
        val policy = ContextJournal.cliPolicy(conversationId, cli.agentId)
        val before = policy.project(conversation).cliHistoryMessages()
        val commandPair = AcpParts.run {
            listOf(UIMessage.user("!$command"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(card)))
                .map { it.tagLocalCommand(card.toolCallId).toMessageNode() }
        }
        persistConversationUpdate(conversationId) { latest ->
            if (latest.generation != conversation.generation || latest.assistantId != conversation.assistantId ||
                latest.workspaceCwd != conversation.workspaceCwd || latest.workspaceCwdScoped != conversation.workspaceCwdScoped ||
                latest.cliSession?.agentId != cli.agentId || latest.cliSession.acpSessionId != cli.acpSessionId ||
                session.isGenerating || session.isCompressing || session.submittingMessage != null
            ) throw MutationConflictException("CLI session changed")
            latest.copy(
                messageNodes = latest.messageNodes + commandPair,
            )
        }
        if (cli.agentId != CliAgent.AGY && cli.historyFingerprint == CliPrompts.fingerprint(before)) {
            updateCliSession(conversationId) { it.copy(historyFingerprint = CliPrompts.fingerprint(policy.project(session.state.value).cliHistoryMessages())) }
        }
    }

    // ---- 工作区 CLI 回合 ----

    /**
     * One CLI turn for the last user message: the agent process (reused or started), its session
     * (resumed, or new with the history when the chat diverged from what the agent saw), the
     * prompt, and the streamed reply folded into a new assistant message. Permission requests
     * become Pending tool cards (or are allowed at once in AUTO); see [handleToolApproval].
     */
    private suspend fun handleCliMessageComplete(
        conversationId: Uuid,
        revision: RevisionRequest? = null,
        retry: Boolean = false,
        generationType: GenerationType = if (revision == null) GenerationType.NORMAL else GenerationType.REGENERATE,
        previewTurn: PreparedTurn? = null,
        draft: List<UIMessagePart>? = null,
        historyStamp: String? = null,
    ) {
        val session = sessions[conversationId] ?: return
        suspend fun runSegment() {
            if (session.state.value.cliSession?.agentId == CliAgent.AGY && revision == null) {
                withAgyWindow(session) {
                    completeCliSegment(conversationId, null, retry, generationType, previewTurn, draft, historyStamp)
                }
            } else completeCliSegment(conversationId, revision, retry, generationType, previewTurn, draft, historyStamp)
        }
        if (work == null ||
            currentCoroutineContext()[WorkRun] != null || revision != null
        ) runSegment() else work.main(session.state.value, model = null) { runSegment() }
    }

    private suspend fun pendingAgyTurn(
        session: ConversationSession,
        snapshot: Conversation,
        candidate: ConversationCliSession,
        question: UIMessage,
        reply: UIMessage,
        blocks: List<JsonObject>,
        linux: File?,
        awaiting: List<Uuid> = emptyList(),
    ): AgyPendingTurn {
        val cursor = if (linux == null) null else withContext(Dispatchers.IO) {
            runCatching {
                AgyProfileStore.transcriptCursor(AgyProfileStore.cliDataDir(linux), checkNotNull(candidate.acpSessionId))
            }.getOrNull()
        }
        val work = currentCoroutineContext()[WorkRun]
        val text = buildString {
            for (block in blocks) when (block.str("type")) {
                "text" -> append(block.str("text").orEmpty())
                "resource" -> block.obj("resource")?.let { resource ->
                    if (isNotEmpty()) append('\n')
                    append("Content of ").append(resource.str("uri")).append(":\n")
                    append(resource.str("text")).append('\n')
                }
            }
        }
        val media = blocks.filter { it.str("type") in setOf("image", "audio") }.map {
            it.str("data")?.decodeBase64()?.sha256()?.hex().orEmpty()
        }
        val replacement = cliReplacements[session]
        val original = replacement?.original ?: snapshot
        val prior = replacement?.let { original.messageNodes[it.input.lastIndex].currentMessage }
        return AgyPendingTurn(prior?.id ?: question.id, reply.id, CliPrompts.historyFingerprint(original.currentMessages),
            CliPrompts.hash(text), cursor, candidate.copy(agyPendingTurn = null, agyUnsettled = emptyList()),
            activeRegenerations[snapshot.id]?.requests.orEmpty(), media,
            includeOnce = activeRegenerations[snapshot.id]?.includeOnce?.isNotEmpty() == true,
            rerolled = question.takeIf { prior != null && prior.id != it.id },
            metadata = session.state.value.tavernMetadata.takeIf { it != original.tavernMetadata },
            globals = replacement?.globals, workId = work?.task?.id, workAttempt = work?.task?.attempt,
            workDelivery = work?.resuming == true, resumedVersion = work?.resumedVersion,
            awaiting = awaiting)
    }

    private enum class AgyTurnDelivery { CONFIRMED, UNCONFIRMED_LIVE, NOT_CONFIRMED }

    private fun stripAgyUserWrapper(raw: String): String =
        raw.substringBeforeLast("\n</USER_REQUEST>\n<ADDITIONAL_METADATA>").removePrefix("<USER_REQUEST>\n")

    private fun matchesAgyUserStep(
        step: JsonObject,
        expectedText: String? = null,
        expectedHash: String? = null,
    ): Boolean {
        if (step.str("type") != "USER_INPUT") return false
        val raw = AgyProfileStore.extractTranscriptText(step)
        val unwrapped = stripAgyUserWrapper(raw)
        if (expectedText != null) {
            if (expectedText.isEmpty()) return false
            if (unwrapped == expectedText) return true
            val stripped = expectedText.replace("\u200B", "").replace("\u2060", "")
            if (stripped != expectedText && unwrapped == stripped) return true
            return AgyGenerationEvidence.matchesClippedUserPrefix(raw, expectedText)
        }
        if (expectedHash != null) {
            return CliPrompts.hash(unwrapped) == expectedHash
        }
        return false
    }

    private suspend fun confirmedAgyQuote(
        message: UIMessage, pending: AgyPendingTurn?, linux: File?,
    ): Boolean {
        if (linux == null || pending?.cursor == null || !message.toRawText().hasAgyExecutorError()) return false
        return withContext(Dispatchers.IO) {
            runCatching {
                val data = AgyProfileStore.cliDataDir(linux)
                val row = AgyProfileStore.transcriptSince(data, pending.cursor)?.steps?.lastOrNull()
                row?.str("source") == "MODEL" && row.str("type") == "PLANNER_RESPONSE" &&
                    row.str("status") == "DONE" && row.str("content")?.trim() == message.agyRevisionText()?.trim()
            }.getOrDefault(false)
        }
    }

    private suspend fun openRevisedChat(
        live: AcpSessionManager.Live, cli: ConversationCliSession, cwd: String, servers: JsonArray, meta: JsonObject?,
    ) = try {
        val id = checkNotNull(cli.acpSessionId)
        val expected = checkNotNull(live.revisionPrefix)
        if (servers.isNotEmpty()) {
            checkNotNull(live.bridge).openRevisedMcp(live.session, id, cwd, meta, expected, !cli.agyRevisionPending)
        } else live.session.openRevised(id, cwd, servers, meta, expected, !cli.agyRevisionPending)
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        if (classifyAcpError(error) == AcpErrorKind.AUTH_REQUIRED) throw error
        if (error is AcpClosedException || error is AcpTimeoutException) {
            throw AgyRevisionSend.Reopen(error, keepSession = true)
        }
        throw error
    }

    private suspend fun completeCliSegment(
        conversationId: Uuid,
        revision: RevisionRequest?,
        retry: Boolean,
        generationType: GenerationType,
        previewTurn: PreparedTurn?,
        draft: List<UIMessagePart>?,
        historyStamp: String?,
    ) {
        val session = sessions[conversationId] ?: return
        val manager = checkNotNull(acpSessionManager) { "CLI sessions are not available" }
        val workRun = currentCoroutineContext()[WorkRun]
        val resume = workRun?.takeIf { it.resuming }
        finishStaleCliTools(conversationId)
        val settings = settingsStore.settingsFlow.first()
        val snapshot = session.state.value
        val policy = turnPolicy(snapshot)
        val selected = policy.project(snapshot).withoutProjectHistory()
        val dispatch = currentCoroutineContext()[AgyRevisionSend]
        val conversation = when {
            dispatch?.fresh == true -> selected.copy(cliSession = selected.cliSession?.rebuildHistory())
            dispatch?.projection != null -> selected.copy(cliSession = dispatch.projection)
            else -> selected
        }
        val cli = conversation.cliSession ?: return
        val freehand = cli.isFreehandAgy
        if (freehand) {
            check(revision == null) { "Freehand 不自动润色已有回复。" }
            preflightFreehandAgy(conversation)
        }
        val assistant = settings.getAssistantById(conversation.assistantId)?.let(policy::assistant)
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
        val replyHistory = snapshot.messageNodes.toList()
        val checkpoint = conversation.messageNodes.lastOrNull { it.currentMessage.activeCheckpoint }
            ?.takeIf { agent.id == CliAgent.AGY }
        val agy = agent.id == CliAgent.AGY
        val hostBinding = if (agy) cliHostBinding(workspaceId) else null
        val sameOwner = !agy || cli.acpSessionId?.let {
            cli.localBinding == conversation.cliBinding(checkNotNull(hostBinding), it)
        } ?: true
        val source = conversation.cliHistoryMessages()
        val beforeReply = if (revision == null) source else source.dropLast(1)
        val active = if (agy) beforeReply.limitContext(assistant.contextMessageLimit) else beforeReply
        val archiveOwner = hostBinding?.let { conversation.cliBinding(it, "archive") }
        val archiveChanged = !freehand && archiveOwner != null && !withContext(Dispatchers.IO) {
            manager.history.ownsArchive(conversationId, archiveOwner)
        }
        val restrictedHistory = policy.excluded.isNotEmpty() || policy.corrections.isNotEmpty() ||
            policy.invalidated.isNotEmpty() || policy.temporary.isNotEmpty() ||
            agy && (conversation.currentMessages.any { it.isClearContextCheckpoint } ||
                active.size < beforeReply.size)
        val viewId = cliReplacements[session]?.viewId?.takeIf { agy && !freehand }
        val isolatedHistory = freehand || archiveChanged || restrictedHistory || cli.agyRevision != null || viewId != null
        val historyView = checkpoint?.id ?: conversationId.takeIf { isolatedHistory || agy }
        val messages = active
        val original = if (resume?.target?.version != null || resume?.target?.deliveryAnchor == conversationId.toString()) {
            UIMessage.user(checkNotNull(resume.delivery)).copy(isSynthetic = true)
        } else if (resume != null) {
            checkNotNull(source.lastOrNull { it.id.toString() == (resume.target.deliveryAnchor ?: resume.task.anchor) && it.role == MessageRole.USER && !it.isContextCheckpoint }) {
                "原始任务已不在有效上下文中，成果保留。"
            }
        } else messages.lastOrNull()?.takeIf { it.role == MessageRole.USER && !it.isContextCheckpoint } ?: return
        val isolatedRevision = revision != null && cli.agentId == CliAgent.AGY
        // Reserve the exact insertion point before wrapping the user text with any dice and board blocks.
        val draftSlot = if (isolatedRevision) Uuid.random().toString() else null
        val userMessage = if (revision == null) original else revision.apply(original, draftSlot ?: revision.draft)
        val history = (if (resume != null) messages else messages.dropLast(1)).withoutOldProjectCalls()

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
        val availableTargets = if (freehand) emptySet() else if (usesSharedWorkspace) {
            buildSet { if (hasUploadAttachments) add("/upload") }
        } else {
            workspaceRepository.executionMounts(workspaceId, filesScope).exposedTargets.withBuiltinSkillsMount()
        }
        val exposeUpload = "/upload" in availableTargets
        val rootfsEnv = if (freehand || usesSharedWorkspace) null else workspace?.let { workspaceRepository.rootfsEnvironment(it) }

        val localWorkspaceDir = workspaceRepository.localWorkspaceDir(workspaceId)
        val localFilesDir = if (usesSharedWorkspace) null else workspaceRepository.localFilesDir(workspaceId)
        val guardConfig = localWorkspaceDir?.let { agyGuardConfigStore.load(it) } ?: AgyGuardConfig()
        val boardSettingsForTools = if (freehand) null else collaborationBoardSettings(conversation, assistant)
        val collaborationForTools = conversation.resolveCollaboration(assistant, boardSettingsForTools)
        val projectedSubagents = if (freehand) emptyList() else AgyProfileStore.nativeWorkspaceSubagents(
            conversation, assistant, workspace, guardConfig, collaborationForTools,
        )
        val allowNativeSubagents = projectedSubagents.isNotEmpty()
        val effectiveMode = agyProfileStore?.takeIf { agent.id == CliAgent.AGY }
            ?.resolveEffectiveMode(cli, guardConfig, usesSharedWorkspace)
        val managed = effectiveMode != null && effectiveMode != AgyProfileMode.RAW_AGY
        val exposedTargets = if (managed) availableTargets - setOf("/skills", "/builtin_skills") else availableTargets
        val disabledNative = policy.disabledNativeTools(effectiveMode, cli.replaceWorkspaceAgentBody).let { disabled ->
            if (freehand && workspace != null && !workspaceRepository.freehandCommandAvailable(workspace, conversation.workspaceCwd, filesScope))
                disabled + "run_command" else disabled
        }
        val selection = if (effectiveMode != null) withContext(Dispatchers.IO) {
            agyProfileStore.selectTools(cli, workspace, localFilesDir, filesScope, assistant, guardConfig,
                usesSharedWorkspace, allowNativeSubagents, disabledNative).let { selection ->
                if (usesSharedWorkspace && resume?.needsDocument(agent) == true && "read_file" !in disabledNative) {
                    AgyProfileStore.ToolSelection(selection.agents, selection.chosen, selection.base,
                        (selection.effective + "read_file").distinct())
                } else selection
            }
        } else null
        if (freehand) check(effectiveMode == AgyProfileMode.FREEHAND &&
            cli.belongsToFreehandWorkspace(assistant, workspace) && guardConfig.enabled
        ) { FREEHAND_AGY_UNAVAILABLE }
        val baseBuiltinTools = selection?.base.orEmpty()
        val hasReadFileTool = if (selection != null) {
            effectiveMode == AgyProfileMode.RAW_AGY || "read_file" in selection.effective
        } else {
            !usesSharedWorkspace
        }

        val boardAware = !freehand && conversation.companionVisible(assistant, boardSettingsForTools)
        val revisionHistory = isolatedRevision && settings.cliHistoryPrompt.enabled
        val canReadHistory = hasReadFileTool && (!agy || !usesSharedWorkspace)
        // Reconcile any unconfirmed stopped/failed turn from the prior channel without sleeping or rebuilding.
        var lateSettledPendingAwaiting: Set<Uuid> = emptySet()
        var unconfirmedPendingAwaiting: Set<Uuid> = emptySet()
        var pendingTurnExcludedFromHash: Set<Uuid> = emptySet()
        if (agy && cli.acpSessionId != null && cli.agyPendingTurn != null && !cli.needsHistorySeed) {
            val pendingTurn = runCatching { JsonInstant.decodeFromString<AgyPendingTurn>(cli.agyPendingTurn) }.getOrNull()
            if (pendingTurn != null && pendingTurn.candidate.acpSessionId == cli.acpSessionId && pendingTurn.cursor != null) {
                val linuxDir = withContext(Dispatchers.IO) { runCatching { agyLinuxDir(conversationId, cli, workspaceId) }.getOrNull() }
                val landed = if (linuxDir != null) withContext(Dispatchers.IO) {
                    runCatching {
                        val dataDir = AgyProfileStore.cliDataDir(linuxDir)
                        val delta = AgyProfileStore.transcriptSince(dataDir, pendingTurn.cursor, singleInput = false)
                        val matchedTranscript = delta?.steps?.any { step ->
                            matchesAgyUserStep(step, expectedHash = pendingTurn.promptHash)
                        } == true
                        if (matchedTranscript) return@runCatching true
                        val hasUserStep = delta?.steps?.any { it.str("type") == "USER_INPUT" } == true
                        if (!hasUserStep) return@runCatching false
                        // Exact fallback against SQLite step_payload when zero-width chars, media-only, or clipped transcripts differ.
                        val steps = AgyHistoryRewriter.mixedReplay(dataDir, cli.acpSessionId, allowTrailingAppends = true)
                        steps.drop(pendingTurn.cursor.step + 1).any { step ->
                            if (!step.explicitUser) return@any false
                            val body = step.payload.message(19) ?: return@any false
                            val rendered = body.text(2).orEmpty()
                            val bodyText = body.messages(3).joinToString("") { it.text(1).orEmpty() }
                            val textOk = pendingTurn.promptHash == null ||
                                CliPrompts.hash(rendered) == pendingTurn.promptHash ||
                                CliPrompts.hash(bodyText) == pendingTurn.promptHash
                            val mediaOk = pendingTurn.media.isEmpty() || body.messages(9).size == pendingTurn.media.size
                            textOk && mediaOk
                        }
                    }.getOrDefault(false)
                } else false
                pendingTurnExcludedFromHash = buildSet {
                    add(pendingTurn.question)
                    add(pendingTurn.reply)
                    addAll(pendingTurn.awaiting)
                }
                if (landed) {
                    lateSettledPendingAwaiting = pendingTurn.awaiting.toSet()
                } else {
                    // Keep unconfirmed staged messages bound to the pending operation without clearing or auto-resending.
                    unconfirmedPendingAwaiting = pendingTurn.awaiting.toSet()
                }
            }
        }
        val awaitingMessages = if (agy && resume == null && !isolatedRevision) {
            history.filter {
                cli.awaitingHistory(it) && it.id.toString() !in cli.agyOmitted &&
                    it.id !in lateSettledPendingAwaiting && it.id !in unconfirmedPendingAwaiting
            }
        } else emptyList()
        val awaiting = awaitingMessages.mapTo(hashSetOf()) { it.id }
        val historyForTranscript = if (awaiting.isEmpty()) history else history.filterNot { it.id in awaiting }
        val effectiveHistoryForHash = if (pendingTurnExcludedFromHash.isEmpty()) {
            history.filterNot(cli::awaitingHistory)
        } else {
            history.filterNot { it.id in pendingTurnExcludedFromHash || cli.awaitingHistory(it) }
        }
        val historyHash = if (agy) CliPrompts.historyFingerprint(effectiveHistoryForHash) else CliPrompts.fingerprint(history)
        val priorChanged = cli.historyFingerprint != historyHash
        val toolScope = hostBinding?.let {
            conversation.toolScope(it, effectiveMode, selection?.effective.orEmpty(), guardConfig)
        }
        val rawTranscript = if (freehand) {
            settings.cliHistoryPrompt.freehandTranscript(historyForTranscript, filesScope, sameOwner, toolScope)
        } else if (historyForTranscript.isNotEmpty() && (!isolatedRevision || revisionHistory)) {
            // 骰子的顶部 / 尾部块随消息冻结，重建会话时也和普通聊天一样带上
            CliPrompts.transcript(historyForTranscript.map { cliUserBlocks(it, boardAware) }, filesScope, exposeUpload,
                includeToolResults = agy && sameOwner && !isolatedRevision, toolScope = toolScope,
                allowedBuiltinTools = selection?.effective?.toSet()?.takeIf { managed })
        } else {
            emptyList()
        }
        val transcript = if (agy && !isolatedHistory && (cli.historyLookup || !canReadHistory || isolatedRevision)) {
            withContext(Dispatchers.IO) { manager.history.deliveryEntries(conversationId, rawTranscript, checkpoint?.id) }
        } else rawTranscript
        val userNotes = if (!isolatedHistory && (revisionHistory || !isolatedRevision && history.isNotEmpty())) {
            withContext(Dispatchers.IO) { manager.history.readUserNotes(conversationId) }
        } else null
        val inlineHistory = if (!freehand && !isolatedRevision && settings.cliHistoryPrompt.enabled && (!canReadHistory || !agy && historyView != null) && transcript.isNotEmpty()) {
            CliHistory.buildInlineHistory(transcript, userNotes = userNotes, disabledTools = policy.disabledTools)
        } else null
        val skillDelivery = if (freehand || isolatedRevision) null else CliPrompts.skillDelivery(
            assistant = assistant,
            allSkills = skillManager?.listSkills().orEmpty(),
            usesSharedWorkspace = usesSharedWorkspace,
            canReadFiles = hasReadFileTool,
            managed = managed,
            excludedSkills = guardConfig.excludedSkills,
            exposedTargets = exposedTargets,
            filesScope = filesScope,
        )
        // Copies of the enabled skills at /.rkskills; emptied when this turn delivers skills another way.
        // A failed copy leaves the turn running: only the skill files are missing.
        if (!isolatedRevision && !managed) skillManager?.let { skills ->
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

        val effectiveRuntimeGeneration = workspaceRepository.cliHostGeneration(workspaceId)
        val agyBaseDecision = if (agy && effectiveMode != null) {
            resolveAgySessionReuse(
                AgySessionReuseInput(
                    cli = cli,
                    effectiveMode = effectiveMode,
                    resolvedWorkspaceAgentName = selection?.chosen?.name,
                    replaceWorkspaceAgentBody = cli.replaceWorkspaceAgentBody,
                    usesSharedWorkspace = usesSharedWorkspace,
                    workspaceId = workspaceId,
                    sameOwner = sameOwner,
                    effectiveRuntimeGeneration = effectiveRuntimeGeneration,
                    canonicalHistoryFingerprint = historyHash,
                    processLaunchHash = "",
                    isManagedAgy = managed,
                ),
            )
        } else null
        // Adding history_read changes the agent profile. Keep the original tool list until
        // native recovery has actually failed, even if the old process has exited.
        val deferHistoryLookup = agy && cli.acpSessionId != null && !cli.historyLookup &&
            agyBaseDecision?.willRebuild == false && inlineHistory?.truncated == true &&
            !canReadHistory && "rk__history_read" !in policy.disabledTools
        val cliTools = if (isolatedRevision) CliTools(emptyMap(), null, null) else cliToolsFor(
            snapshot, assistant, settings, profileMode = effectiveMode,
            visible = boardAware,
            collaboration = collaborationForTools,
            skillDelivery = skillDelivery,
            historyRead = transcript.takeIf { settings.cliHistoryPrompt.enabled && !canReadHistory &&
                (agy && cli.historyLookup || inlineHistory?.truncated == true && !deferHistoryLookup) },
            disabled = policy.disabledTools,
        )
        val exposedTools = cliTools.exposed
        val cheatSheet = AcpLocalBridge.buildToolCheatSheet(
            exposedTools, managed = effectiveMode != null && effectiveMode != AgyProfileMode.RAW_AGY,
        ).takeIf { it.isNotBlank() }
        val memoryFiles = if (freehand) emptyList() else memoriesFor(assistant).projectMemory(policy, assistant.memoryId)
        val cliModel = cliVirtualModel(cli)
        val preparedTurn = previewTurn ?: dispatch?.preparedTurn ?: prepareTurn(
            conversation = conversation,
            assistant = assistant,
            model = cliModel,
            messages = messages,
            generationType = generationType,
            dryRun = isolatedRevision,
            commit = false,
            freehandMode = freehand,
        )
        dispatch?.preparedTurn = preparedTurn
        val appendix = if (freehand) "" else if (isolatedRevision) buildString {
            memoryFiles.filter { it.path == me.rerere.rikkihub.data.model.MemoryFile.PROFILE_PATH ||
                it.path == me.rerere.rikkihub.data.model.MemoryFile.PREFERENCES_PATH
            }.forEach { file ->
                appendLine("<memory path=\"${file.path}\">")
                appendLine(file.promptContent)
                appendLine("</memory>")
            }
            if (assistant.enableMessageTitle) append(settings.messageTitlePrompt)
        } else CliPrompts.rikkihubAppendix(
            assistant = assistant,
            settings = settings,
            exposedTargets = exposedTargets,
            filesScope = filesScope,
            rootfsEnvironment = rootfsEnv,
            usesSharedWorkspace = usesSharedWorkspace,
            memoryFiles = memoryFiles,
            bridgedToolCheatSheet = cheatSheet,
            managedTools = exposedTools.keys.takeIf { managed },
            skillDelivery = skillDelivery?.takeUnless { it.via == CliPrompts.SkillDelivery.Via.TOOL && "rk__use_skill" !in exposedTools },
        )
        val prompt = if (freehand) CliTavernAdapter.buildFreehandStablePromptDetailed(
            preparedTurn, CliTavernAdapter.freehandPrompt("run_command" in selection?.effective.orEmpty()),
        ).first
            else CliTavernAdapter.buildStablePrompt(preparedTurn, appendix)
        val promptHash = cliTools.promptHash(prompt)

        val preparedAgy = if (!isolatedRevision && agent.id == CliAgent.AGY && agyProfileStore != null) {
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
                    workspaceRepository = workspaceRepository,
                    guardConfigStore = agyGuardConfigStore,
                    allowNativeSubagents = allowNativeSubagents,
                    disabledNativeTools = disabledNative,
                    selection = checkNotNull(selection),
                    bridgedToolGuide = cheatSheet,
                    skillDelivery = skillDelivery?.takeUnless { it.via == CliPrompts.SkillDelivery.Via.TOOL && "rk__use_skill" !in exposedTools },
                    catalogueIdentity = cliTools.collaborationIdentity,
                    freehandDeviceFingerprint = if (freehand) workspaceRepository.freehandDeviceFingerprint(workspaceId, filesScope) else null,
                )
            }
        } else null
        val isManagedAgy = preparedAgy != null && preparedAgy.effectiveMode != AgyProfileMode.RAW_AGY
        val effectiveProfileHash = preparedAgy?.agentProfileHash ?: promptHash
        if (freehand) {
            requireFreehandAgy(session.state.value)
            check(preparedAgy?.isProjectionCurrent?.invoke() == true) { FREEHAND_AGY_UNAVAILABLE }
        }

        // Replace stale projections before a different session can see the mount.
        val historyIds = if (historyView == null) emptyList() else history.map { it.id }
        suspend fun writeHistory(): Boolean = withContext(Dispatchers.IO) {
            if (isolatedHistory) {
                manager.history.project(conversationId, checkNotNull(historyView), transcript, viewId = viewId)
                transcript.isNotEmpty()
            } else if (transcript.isEmpty()) {
                manager.history.clearGenerated(conversationId, historyView)
                false
            } else {
                manager.history.write(conversationId, transcript, historyView, historyIds)
            }
        }
        val replacedHistory = !agy && !isolatedRevision && (
            !boardAware && cli.systemPromptHash != promptHash ||
                historyView != null && (cli.needsHistorySeed || cli.historyFingerprint != CliPrompts.fingerprint(history))
            )
        if (replacedHistory || agy && !isolatedRevision && !freehand &&
            (cli.agyRevision != null || viewId != null || isolatedHistory && cli.acpSessionId != null)
        ) writeHistory()

        val revisionRoot = if (cli.agyRevision != null && !isolatedRevision) withContext(Dispatchers.IO) {
            if (!agy || !sameOwner || cli.hostKey != workspaceId) throw AgyRevisionSend.Reopen()
            try {
                agyRevisions.linux(conversationId, cli)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                throw AgyRevisionSend.Reopen(error)
            }
        } else null
        val launch = CliLaunch(
            conversationId = conversationId,
            agent = agent,
            workspaceId = workspaceId,
            filesScope = filesScope,
            cwd = cwd,
            promptFileText = prompt.takeIf { agent.usesPromptFile },
            agyProfileMountSource = preparedAgy?.profileMountSource,
            agyAgentName = preparedAgy?.resolvedAgentName,
            agyProfileHash = preparedAgy?.agentProfileHash?.takeIf { isManagedAgy },
            collaborationIdentity = cliTools.collaborationIdentity,
            historyCheckpointId = historyView,
            historyViewId = viewId,
            mountConversationFolders = !freehand,
            freehandMountIsolation = freehand,
            agyRevisionLinux = revisionRoot,
            agyRevisionSession = revisionRoot?.let { cli.acpSessionId },
            agyRevisionProof = revisionRoot?.let { cli.agyRevisionProof },
            useLocalBridge = isManagedAgy || exposedTools.isNotEmpty(),
            usesSharedWorkspace = usesSharedWorkspace,
            exposedTargetsOverride = exposedTargets,
        )

        val lock = Any()
        var reply = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        val executedTools = MutableStateFlow(0)
        val links = cliTools.specialistWireName?.let { AgySpecialistCalls(AcpLocalBridge.SERVER_NAME, it, reply.id.toString()) }
        fun publish(transform: (UIMessage) -> UIMessage) = synchronized(lock) {
            reply = transform(reply).let { links?.apply(it) ?: it }
            if (revision != null) reply = revision.revision.attach(reply)
            session.replyMessageId.value = reply.id
            if (revision == null) {
                session.updateState { it.updateStreamReply(replyHistory, reply) }
            } else {
                session.updateState { revision.publish(it, reply) }
            }
            workRun?.progress(reply)
            executedTools.value = AcpParts.checkpointProgress(reply)
            appEventBus.tryEmit(AppEvent.ChatGenerationUpdate(conversationId, reply, agent.name))
        }

        var cause: Throwable? = null
        var cancelledCalls: Set<String>? = null
        var cancelStopReason: String? = null
        var started = false
        var pendingCli: ConversationCliSession? = null
        var priorCarriedForRollback: Pair<Set<String>, Map<String, List<String>>>? = null
        var deliveredAwaiting: Set<Uuid> = emptySet()
        var interruptedReply: (suspend (FreehandPrompt.MissingReceipt?) -> UIMessage?)? = null
        var verifyTurnDelivered: (suspend (UIMessage, Boolean) -> AgyTurnDelivery)? = null
        var accepted = false
        var confirmedUsage: Long? = null
        var confirmedModel: String? = null
        var confirmedCli: ConversationCliSession? = null
        var confirmedWorldInfo = emptyMap<String, String>()
        var cliShouldGenerateTitle = false
        var reportedTitle: String? = null
        var cliBoardEligible = false
        var completeCliReply = false
        var replyDelivery: AgyDelivery? = null
        var verifiedModelText = false
        val contextRun = ContextJournal.begin(
            conversationId, anchor = reply.id.toString(), source = if (agent.id == CliAgent.AGY) "agy" else "cli",
            dependencies = messages.map { it.id.toString() },
        )
        if (contextRun != null) workRun?.let { it.ledger.linkRecord(it.task, "CONTEXT", contextRun.id) }
        val record = AgyTurnRecord(contextRun)

        // Keep the isolated revision in its own coroutine state machine, away from the live CLI turn.
        suspend fun runIsolatedRevision() {
            val dynamic = CliTavernAdapter.buildDynamicLayer(
                turn = preparedTurn,
                alreadyInjectedHashes = emptyMap(),
                userMessageCount = messages.count { it.role == MessageRole.USER && !it.isSynthetic },
            )
            val request = cliUserBlocks(userMessage, boardAware)
            val uploads = listOf(filesManager.uploadDir())
            val attachmentError = context.getString(R.string.revision_agy_attachment)
            // The isolated session has no /workspace or /upload. Only the original local attachments are eligible.
            val documents = withContext(Dispatchers.IO) {
                request.parts.filterIsInstance<UIMessagePart.Document>().associate { part ->
                    val file = checkNotNull(resolveSafeLocalFile(part.url, uploads)) { attachmentError }
                    val content = readBoundedDocumentText(
                        part.copy(url = android.net.Uri.fromFile(file).toString()),
                        maxChars = agent.maxMessageBytes ?: Int.MAX_VALUE,
                    )
                    check(!content.startsWith("[ERROR,")) { attachmentError }
                    part.url to content
                }
            }
            val blocks = buildList {
                dynamic.blockText?.let { add(cliContextBlock(it)) }
                DiceRecord.systemBlocks(messages).forEach { add(cliContextBlock(it)) }
                addAll(cliPromptBlocks(
                    message = request.copy(parts = request.parts.map { part ->
                        when (part) {
                            is UIMessagePart.Document -> part.copy(metadata = null)
                            is UIMessagePart.Image -> part.copy(metadata = null)
                            else -> part
                        }
                    }),
                    images = true,
                    allowedImageDirs = uploads,
                    readDocumentText = { documents.getValue(it.url) },
                ))
            }
            check(blocks.count { it["type"] == JsonPrimitive("image") } ==
                request.parts.count { it is UIMessagePart.Image }
            ) { attachmentError }
            val input = withContext(Dispatchers.Default) {
                CliHistory.revisionInput(
                    agent, prompt, blocks, checkNotNull(draftSlot), checkNotNull(revision).draft,
                    transcript, userNotes, context.getString(R.string.revision_agy_limit),
                )
            }
            var reads = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
            val startTime = System.currentTimeMillis()
            contextRun?.recordTurn(preparedTurn, snapshot.currentMessages, memoryFiles, assistant.memoryId, assistant.id.toString())
            contextRun?.recordDispatch(listOf(userMessage), prompt + dynamic.blockText.orEmpty())
            val (result, snapshot) = withContext(contextRun ?: kotlin.coroutines.EmptyCoroutineContext) {
                checkNotNull(boardSteward).reviseWithAgy(conversation, input) { update ->
                    started = true
                    val event = (update["sessionUpdate"] as? JsonPrimitive)?.content
                    if (input.tools.isNotEmpty() && (event == "tool_call" || event == "tool_call_update")) {
                        // Validate retrieval calls before accepting the turn, without saving another copy of the draft.
                        synchronized(lock) { reads = AcpParts.fold(reads, update) }
                    } else publish { AcpParts.fold(it, update) }
                }
            }
            val usage = result.tokenUsage()
            if (usage != null) usageRecorder?.recordCliUsage(
                agentId = agent.id, agentName = agent.name, modelName = snapshot.modelId,
                conversationId = conversationId, usage = usage,
            )
            check(input.receivedRequiredPages()) { context.getString(R.string.revision_agy_unread) }
            check(synchronized(lock) {
                (reads.getTools().isEmpty() || completedAgyTurn(result, reads)) &&
                    completedAgyTurn(result, reply) && reply.agyDelivery(result) == AgyDelivery.ANSWER
            }) {
                collaborationStatus.revisionStopped
            }
            started = true
            publish {
                it.copy(
                    usage = usage, lastUsage = usage, modelSnapshot = snapshot,
                    generationTimeMs = (System.currentTimeMillis() - startTime).coerceAtLeast(0L),
                )
            }
            cliBoardEligible = true
            completeCliReply = true
            replyDelivery = AgyDelivery.ANSWER
        }

        suspend fun commitTurnVariables() {
            if (!preparedTurn.globalVariablesChanged) return
            val updated = preparedTurn.newGlobalVariables()
            val replacement = cliReplacements[session]
            if (replacement == null) settingsStore.update {
                it.copy(tavern = it.tavern.copy(globalVariables = updated))
            } else {
                val combined = replacement.globals?.apply(updated) ?: updated
                replacement.globals = AgyVariableChange.between(settings.tavern.globalVariables, combined)
            }
        }

        suspend fun runCliTurn() {
            contextRun?.recordInput(original, draft)
            if (isolatedRevision) {
                runIsolatedRevision()
                return
            }
            manager.withAgent(launch) { live ->
                val acp = live.session
                val appendText = if (isManagedAgy) preparedAgy.systemPromptAppend else prompt
                val agyReuse = if (agy && preparedAgy != null) {
                    resolveAgySessionReuse(
                        AgySessionReuseInput(
                            cli = cli,
                            effectiveMode = preparedAgy.effectiveMode,
                            resolvedWorkspaceAgentName = selection?.chosen?.name,
                            replaceWorkspaceAgentBody = cli.replaceWorkspaceAgentBody,
                            usesSharedWorkspace = usesSharedWorkspace,
                            workspaceId = workspaceId,
                            sameOwner = sameOwner,
                            effectiveRuntimeGeneration = effectiveRuntimeGeneration,
                            canonicalHistoryFingerprint = historyHash,
                            processLaunchHash = effectiveProfileHash,
                            isManagedAgy = isManagedAgy,
                            liveChannelSessionId = live.mainChannel?.takeIf { it.isOpen }?.sessionId,
                            liveProcessLaunchHash = live.launch.agyProfileHash,
                            liveChannelSystemAppend = live.mainChannel?.systemAppend,
                            desiredSystemAppend = appendText,
                            legacyProfileHashes = preparedAgy.legacyProfileHashes,
                        ),
                    )
                } else null
                val hostDiverged = agyReuse?.hostKeyDiverged ?: ((cli.hostKey != null && cli.hostKey != workspaceId) ||
                    (cli.runtimeGeneration != null && effectiveRuntimeGeneration != null && cli.runtimeGeneration != effectiveRuntimeGeneration))
                val diverged = if (agyReuse != null) {
                    agyReuse.willRebuild
                } else {
                    cli.needsHistorySeed || cli.systemPromptHash != promptHash ||
                        hostDiverged || !sameOwner || priorChanged
                }
                if (revisionRoot != null && (diverged || !acp.agent.canLoadSession || cli.acpSessionId == null)) {
                    throw AgyRevisionSend.Reopen()
                }
                val saved = cli.verifiedAgyResumeId(diverged, avoidCheckpoint = false)
                if (revisionRoot == null && diverged && sameOwner && !hostDiverged) {
                    cli.acpSessionId?.takeIf { acp.channel(it) != null }?.let { acp.closeSession(it) }
                } else if (revisionRoot == null && agyReuse?.action is AgyReuseAction.ReconnectSameSession &&
                    saved != null && live.mainChannel?.sessionId == saved && acp.channel(saved) != null
                ) {
                    // RAW_AGY systemAppend updated: reopen the same session ID with the fresh reopenMeta.
                    acp.closeSession(saved)
                }

                val activeAcpSessionRef = java.util.concurrent.atomic.AtomicReference<String?>(saved)
                val meta = if ((acp.agent.agySystemPromptAppend || acp.agent.isBuiltInAgy) && appendText.isNotBlank()) {
                    buildJsonObject { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", appendText) } } }
                } else null

                val isSharedRuntime = workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID ||
                    workspace?.isSharedRuntime == true
                val guardContext = if (isManagedAgy) {
                    val dispatchCurrent = dispatchCurrentCheck(conversation, assistant)
                    AgyGuardEvalContext(
                        workspaceId = workspaceId,
                        hostFilesDir = localFilesDir,
                        filesScope = filesScope,
                        cwd = cwd,
                        usesSharedWorkspace = usesSharedWorkspace,
                        isSharedRuntime = isSharedRuntime,
                        freehand = freehand,
                        currentAcpSessionIdProvider = { activeAcpSessionRef.get() },
                        turnKey = "$conversationId:${reply.id}",
                        config = guardConfig,
                        allowedBuiltinTools = preparedAgy.allowedBuiltinTools,
                        allowedMcpToolNames = exposedTools.keys,
                        allowedSubagents = preparedAgy.allowedSubagents,
                        skillRoot = preparedAgy.profileMountSource?.resolve("skills"),
                        readablePaths = resume?.documentPaths.orEmpty(),
                        isProjectionCurrent = {
                            dispatchCurrent() && preparedAgy.isProjectionCurrent?.invoke() != false &&
                                ContextJournal.policy(conversationId).disabledTools == policy.disabledTools &&
                                settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.let(policy::assistant)
                                    ?.copy(defaultGenericSubagentEnabled = assistant.defaultGenericSubagentEnabled) == assistant
                        },
                        nativeDispatchAllowed = {
                            allowNativeSubagents && "invoke_subagent" in baseBuiltinTools &&
                                dispatchCurrent()
                        },
                        namedSubagentsOnly = !conversation.allowsGenericSubagent(assistant) ||
                            !assistant.subagents.followWorkspaceDefaults,
                        exposedTargets = exposedTargets,
                        sessionStartMessage = preparedAgy.sessionStartMessage,
                        onDenied = { entry -> localWorkspaceDir?.let { agyGuardConfigStore.appendLog(it, entry) } },
                    )
                } else null

                var activeBridge = live.bridge
                val commandGate = if (freehand) {
                    checkNotNull(activeBridge) { "Antigravity 执行检查无法启动。" }
                    val guard = checkNotNull(guardContext)
                    val target = checkNotNull(workspace)
                    val owner = currentCoroutineContext()[Job]!!
                    FreehandCommandGate(
                        current = {
                            val state = session.state.value
                            val active = state.cliSession
                            owner.isActive && state.generation == snapshot.generation &&
                                state.assistantId == snapshot.assistantId && state.workspaceCwd == snapshot.workspaceCwd &&
                                state.workspaceCwdScoped == snapshot.workspaceCwdScoped && active == pendingCli &&
                                active?.acpSessionId == activeAcpSessionRef.get() &&
                                active?.belongsToFreehandWorkspace(settingsStore.settingsFlow.value.getAssistantById(assistant.id),
                                    workspaceRepository.getById(workspaceId)) == true &&
                                guard.isProjectionCurrent?.invoke() == true &&
                                workspaceRepository.cliHostGeneration(workspaceId) == effectiveRuntimeGeneration
                        },
                        authorize = authorize@{ id, args ->
                            if ("run_command" !in baseBuiltinTools) return@authorize false
                            val request = AcpPermissionRequest(id, AcpParts.commandCall(id, args, "pending"),
                                listOf(AcpPermissionOption("once", "允许一次", "allow_once")))
                            askCliPermission(conversationId, reply.id, request, ::publish,
                                commandNeedsApproval = cli.commandNeedsApproval(target)) == AcpPermissionOutcome.Selected("once")
                        },
                        checkpoint = { id, args ->
                            val channel = checkNotNull(live.mainChannel)
                            publish { AcpParts.startCommand(it, id, args, workspaceId, channel.sessionId, channel.commandChannel) }
                            val saved = saveMidTurn(session)
                            if (saved) trackAgyCommands(session.state.value)
                            else publish { AcpParts.checkpointFailed(it, id) }
                            saved
                        },
                    )
                } else null
                val turnContext = ActiveTurnContext(
                        exposedTools = exposedTools,
                        sessionId = { activeAcpSessionRef.get() },
                        guardContext = guardContext,
                        beforeCommand = commandGate?.let { it::beforeCommand },
                        afterCommand = if (commandGate == null) null else { id, payload ->
                            commandGate.finished(id)
                            publish { AcpParts.commandResult(it, id, payload) }
                        },
                        messageId = reply.id.toString(),
                        owner = currentCoroutineContext()[Job],
                        onPreToolUse = links?.let { it::onHook },
                        nativeCall = { name, args ->
                            if ((exposedTools[name] as? BridgeTool.Native)?.rawName?.let(CreatorToolNamespace::isCreatorWireName) == true) me.rerere.ai.core.ToolExecutionContext(
                                toolCallId = Uuid.random().toString(),
                                messageId = reply.id.toString(),
                                publishMetadataCallback = {},
                                persistCheckpointCallback = {
                                    publish { it }
                                    persistSessionState(conversationId)
                                },
                            ) else links?.bind(name, args) { publish { it } }
                        },
                        onMcpResponse = record.onMcpResponse,
                        recordContext = (contextRun ?: kotlin.coroutines.EmptyCoroutineContext) + (workRun ?: kotlin.coroutines.EmptyCoroutineContext),
                )
                activeBridge?.updateTurnContext(turnContext.copy(allowExecution = false))
                try {
                    val openedViaRpc: Boolean
                    val channel: AcpSession.Channel
                    val current = live.mainChannel?.takeIf { saved != null && it.sessionId == saved && it.isOpen }
                    val opened = if (current != null) {
                        openedViaRpc = false
                        channel = current
                        AcpOpenResult.Resumed(current.sessionId)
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
                        val reopened = when {
                            revisionRoot != null -> openRevisedChat(live, cli, cwd, mcpServers, meta)
                            deferHistoryLookup -> saved?.let { acp.tryReopen(it, cwd, mcpServers, meta) }
                                ?: throw AgyRevisionSend.Reopen()
                            else -> acp.open(saved, cwd, meta, mcpServers, reopenMeta = meta.takeIf { agy })
                        }
                        channel = reopened.channel
                        live.useMainChannel(channel)
                        live.revisionPrefix = null
                        reopened.result
                    }
                    activeAcpSessionRef.set(opened.sessionId)
                    if (freehand) {
                        observeBackgroundCommands(conversationId, snapshot.generation, acp, channel)
                        requireFreehandAgy(session.state.value)
                    }
                    val fresh = opened is AcpOpenResult.Created
                    val activeCli = cli
                    val freehandPrompt = if (freehand) {
                        val binding = conversation.cliBinding(checkNotNull(hostBinding), opened.sessionId)
                        check(fresh || saved == opened.sessionId && cli.localBinding == binding && sameOwner) { FREEHAND_AGY_UNAVAILABLE }
                        manager.prepareFreehand(
                            live, channel, !fresh, binding, checkNotNull(commandGate)::isCurrent,
                            previousProfileHash = activeCli.agentProfileHash,
                            legacyProfileHashes = preparedAgy?.legacyProfileHashes.orEmpty(),
                        )
                    } else null
                    if (openedViaRpc && revisionRoot == null) {
                        manager.recordRuntimeCatalog(agent.id, workspaceId, channel.runtime.value)
                    }
                    if (openedViaRpc || agy) {
                        val failed = applyCliChoices(channel, activeCli)
                        if (agy && failed.isNotEmpty()) {
                            throw IllegalArgumentException(collaborationStatus.agyOptions(failed.joinToString()))
                        }
                        if (revisionRoot != null && channel.runtime.value.hasModelCatalog) {
                            manager.recordRuntimeCatalog(agent.id, workspaceId, channel.runtime.value)
                        }
                        if (agy && workRun != null && activeCli.withConfirmedThoughtLevel(channel.runtime.value) != activeCli) {
                            // The waiting task was authorized for a different variant. Do not silently retarget it.
                            throw IllegalArgumentException(context.getString(R.string.cli_choice_failed))
                        }
                    }
                    val systemTextForCap = if (isManagedAgy) {
                        listOfNotNull(prompt.takeUnless { preparedAgy.usesWorkspaceAgentOwnBody },
                            appendText.takeIf { it.isNotBlank() }).joinToString("\n")
                    } else prompt.takeIf { meta != null }.orEmpty()
                    val delivery = if (agy && fresh && !isolatedHistory && !cli.historyLookup && canReadHistory) {
                        withContext(Dispatchers.IO) { manager.history.deliveryEntries(conversationId, rawTranscript, checkpoint?.id) }
                    } else transcript
                    if (historyStamp != null) {
                        require(withContext(Dispatchers.IO) {
                            manager.history.previewStamp(conversationId) == historyStamp
                        }) { context.getString(R.string.context_preview_stale) }
                    }
                    if (fresh && !freehand) {
                        val written = if (agy) withContext(Dispatchers.IO) {
                            val published = manager.history.publish(
                                conversationId, rawTranscript, delivery, checkpoint?.id, isolatedHistory, userNotes, archiveOwner, viewId,
                            )
                            if (published && viewId == null && archiveChanged && !restrictedHistory && archiveOwner != null &&
                                settings.cliHistoryPrompt.enabled && resume == null
                            ) {
                                manager.history.adoptGeneratedArchive(conversationId, archiveOwner, rawTranscript, checkpoint?.id)
                            }
                            published
                        } else replacedHistory || writeHistory()
                        if (written) fileManager?.changed(me.rerere.rikkihub.data.files.FileManagerRoot.Library)
                    }
                    val historyEnabled = settings.cliHistoryPrompt.enabled && delivery.isNotEmpty()
                    val lookup = "rk__history_read" in exposedTools
                    val historyDisabledTools = if (lookup) policy.disabledTools else policy.disabledTools + "rk__history_read"
                    fun earlier(room: Int) = CliHistory.buildInlineHistory(
                        delivery, userNotes, room, historyDisabledTools,
                        fileGuide = settings.cliHistoryPrompt.guide.takeIf { canReadHistory },
                    )
                    var historyGuide: String? = if (!agy && historyEnabled && fresh) {
                        when {
                            inlineHistory != null -> inlineHistory.blockText
                            delivery.size == 1 && delivery.first().body.toByteArray().size +
                                (userNotes?.toByteArray()?.size ?: 0) <= CliHistory.SINGLE_MESSAGE_INLINE_MAX_BYTES ->
                                CliHistory.buildInlineHistory(delivery, userNotes).blockText
                            else -> settings.cliHistoryPrompt.effectiveGuide
                        }
                    } else null
                    var incompleteHistory = false
                    val incoming = if (resume != null && isManagedAgy) {
                        if (fresh && historyEnabled) {
                            val carried = earlier(resume.historyRoom(agent, systemTextForCap))
                            historyGuide = carried.blockText.takeIf { it.isNotBlank() }
                            incompleteHistory = carried.truncated
                        }
                        resume.project(agent, checkNotNull(preparedAgy.profileMountSource),
                            context = historyGuide, allowRead = "read_file" in preparedAgy.allowedBuiltinTools,
                            systemPrompt = systemTextForCap).also {
                            if (resume.historyOmitted) {
                                historyGuide = null
                                incompleteHistory = true
                            }
                        }
                    } else null
                    if (!fresh && openedViaRpc) live.recordInjectedWorldInfo(opened.sessionId, cli.injectedWorldInfo)

                    val allowedImageDirs = listOf(filesManager.uploadDir())
                    val firstFileSnapshotBlock = if (
                        !freehand && !usesSharedWorkspace &&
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
                    val timeReminderBlock = if (!cli.isFreehandAgy && assistant.enableTimeReminder) {
                        CliPrompts.buildTimeReminderBlock(
                            history = history,
                            currentUserMessage = userMessage,
                            intervalMinutes = assistant.timeReminderIntervalMinutes,
                        )
                    } else null
                    val dynamicTavern = if (incoming != null) me.rerere.rikkihub.data.cli.CliDynamicTavernInjection(null, emptyMap()) else CliTavernAdapter.buildDynamicLayer(
                        turn = preparedTurn,
                        alreadyInjectedHashes = live.worldInfoInjectedSnapshot(opened.sessionId),
                        userMessageCount = messages.count { it.role == MessageRole.USER && !it.isSynthetic },
                    )
                    val projectDelivery = if (!freehand && incoming == null) projects?.projectAccess(snapshot)?.delivery() else null
                    val unavailableDocuments = linkedSetOf<String>()
                    var directCommand = false
                    suspend fun renderPromptBlocks(msg: UIMessage): List<JsonObject> = cliPromptBlocks(
                        message = msg,
                        images = acp.agent.imagePrompts,
                        filesScope = filesScope,
                        exposeUpload = exposeUpload,
                        canReadFiles = freehand || !agy || canReadHistory,
                        freehandFiles = localFilesDir.takeIf { freehand },
                        audio = acp.agent.audioPrompts,
                        onUnavailable = if (agy) ({ name -> unavailableDocuments.add(name); Unit }) else null,
                        allowedImageDirs = allowedImageDirs,
                        readDocumentText = { part ->
                            if (agy && resolveSafeLocalFile(part.url, allowedImageDirs) == null) {
                                unavailableDocuments.add(part.fileName)
                                ""
                            } else {
                                val limit = if (agy) agent.maxMessageBytes ?: Int.MAX_VALUE else 32_000
                                readBoundedDocumentText(part, limit) { unavailableDocuments.add(it) }.also {
                                    if (agy && agent.maxMessageBytes != null && it.length > limit) unavailableDocuments.add(part.fileName)
                                }
                            }
                        },
                    )
                    val actuallyEncodedAwaiting = linkedSetOf<Uuid>()
                    val actuallyEncodedAwaitingNodes = mutableListOf<String>()
                    val required = if (incoming != null) listOf(incoming) else buildList {
                        if (fresh) {
                            if (!isManagedAgy && meta == null && !agent.usesPromptFile && prompt.isNotBlank()) {
                                add(cliContextBlock("<assistant_instructions>\n$prompt\n</assistant_instructions>"))
                            }
                            historyGuide?.let { add(cliContextBlock(it)) }
                        }
                        firstFileSnapshotBlock?.let { add(cliContextBlock(it)) }
                        timeReminderBlock?.let { add(cliContextBlock(it)) }
                        dynamicTavern.blockText?.let { add(cliContextBlock(it)) }
                        projectDelivery?.let { add(cliContextBlock(it.text)) }
                        // 系统位置的骰子每轮不同，进稳定系统提示词会让会话每轮重建，所以作本轮前置块
                        if (!freehand) DiceRecord.systemBlocks(messages).forEach { add(cliContextBlock(it)) }
                        // Deliver staged send-only user messages verbatim in order, independent of cliHistoryPrompt.enabled,
                        // preserving exact whitespace and never wrapping in <earlier_conversation> or executing historical ! or /.
                        for (pendingMsg in awaitingMessages) {
                            val pendingBody = if (freehand) StewardRecord.withUserBlock(pendingMsg)
                                else cliUserBlocks(pendingMsg, boardAware)
                            val rawBlocks = renderPromptBlocks(pendingBody)
                            if (rawBlocks.isEmpty()) continue
                            actuallyEncodedAwaiting += pendingMsg.id
                            conversation.getMessageNodeByMessageId(pendingMsg.id)?.id?.toString()?.let {
                                actuallyEncodedAwaitingNodes += it
                            }
                            addAll(CliInput.neutralizeAgyContext(rawBlocks))
                            add(cliTextBlock("\n\n"))
                        }
                        val routed = if (agent.id == CliAgent.AGY) {
                            val input = if (retry && effectiveMode == AgyProfileMode.RAW_AGY) {
                                CliInput.onlyContinuationOnRetry(userMessage)
                            } else userMessage
                            CliInput.routeAgyCommand(input, channel, hasPrefix = isNotEmpty() || fresh && historyEnabled)
                        } else null
                        val body = if (freehand) StewardRecord.withUserBlock(routed?.message ?: userMessage)
                            else cliUserBlocks(routed?.message ?: userMessage, boardAware)
                        if (routed != null) {
                            directCommand = routed.head != null || (isEmpty() && CliInput.isDirectCommand(routed.message) &&
                                CliInput.sameLeadingCommand(routed.message, body))
                            routed.head?.let { add(0, cliContextBlock(it)) }
                        }
                        addAll(renderPromptBlocks(body))
                    }
                    check(unavailableDocuments.isEmpty()) {
                        context.getString(R.string.chat_document_text_unavailable, unavailableDocuments.joinToString())
                    }
                    // Staged send-only messages are already delivered verbatim in `required` above.
                    // Only a genuinely fresh session backfills older answered turns when history carry is enabled.
                    val assembled = if (agy && historyEnabled && incoming == null && fresh) {
                        val room = CliHistory.historyBudget(agent, systemTextForCap, required)
                        val carry = earlier(room)
                        incompleteHistory = carry.truncated
                        historyGuide = carry.blockText.takeIf { it.isNotBlank() }
                        historyGuide?.let { text ->
                            required.toMutableList().apply {
                                add(if (directCommand) 1 else 0, cliContextBlock(text))
                            }
                        } ?: required
                    } else required
                    val blocks = when {
                        resume != null || !agy -> assembled
                        directCommand -> CliInput.isolateAgyCommand(assembled)
                        else -> CliInput.neutralizeAgyContext(assembled)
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
                    commitTurnVariables()
                    if (agy) {
                        val status = when {
                            opened is AcpOpenResult.Created && (opened.previousLost ||
                                dispatch?.fresh == true && snapshot.cliSession?.acpSessionId != null) -> when {
                                !historyEnabled -> "lost"
                                incompleteHistory || historyGuide == null -> "lost_partial"
                                else -> "lost_restored"
                            }
                            fresh && historyForTranscript.isNotEmpty() -> when {
                                !settings.cliHistoryPrompt.enabled -> "disabled"
                                incompleteHistory || historyGuide == null -> "partial"
                                else -> "restored"
                            }
                            else -> null
                        }
                        reply = reply.copy(cliHistoryStatus = status, cliToolScope = toolScope)
                    }
                    val traceDir = contextRun?.let { run ->
                        run.recordTurn(preparedTurn, snapshot.currentMessages, memoryFiles, assistant.memoryId, assistant.id.toString())
                        run.recordDispatch(listOf(userMessage), listOfNotNull(
                            preparedAgy?.agentBody, channel.systemAppend, dynamicTavern.blockText, historyGuide,
                            prompt.takeIf { agent.id != CliAgent.AGY && (fresh || agent.usesPromptFile) },
                        ).joinToString("\n"))
                        if (agent.id != CliAgent.AGY && agent.usesPromptFile && prompt.isNotBlank()) {
                            run.add("prompt", agent.name, prompt, "CLI")
                        }
                        val state = when {
                            !openedViaRpc -> "复用当前通道"
                            !fresh -> "恢复已有会话"
                            cli.acpSessionId != null -> "重建会话"
                            else -> "新建会话"
                        }
                        run.add("status", state, opened.sessionId, preparedAgy?.effectiveMode?.name.orEmpty())
                        if (isManagedAgy) {
                            val workspaceBody = preparedAgy.usesWorkspaceAgentOwnBody
                            val title = if (workspaceBody) "工作区代理文件快照" else "托管代理正文"
                            run.add("prompt", title, preparedAgy.agentBody.orEmpty(), preparedAgy.resolvedAgentName.orEmpty(),
                                failed = preparedAgy.agentBody == null)
                        }
                        channel.systemAppend?.let { text ->
                            run.add("prompt", "通道建立时的附加提示", text, "_meta.antigravity.systemPrompt.append")
                        }
                        if (cheatSheet != null &&
                            (isManagedAgy || channel.systemAppend != null || fresh && meta == null)
                        ) run.add("tool", "工具速查表", cheatSheet, "RikkiHub")
                        historyGuide?.let { run.add("history", "历史引导或内联历史", it, "RikkiHub") }
                        dynamicTavern.blockText?.let { run.add("prompt", "本轮动态注入", it, "RikkiHub") }
                        if (agent.id != CliAgent.AGY) null else runCatching { (revisionRoot ?: workspaceRepository.localLinuxDir(workspaceId))?.let { AgyProfileStore.cliDataDir(it) } }
                            .onFailure { if (it is CancellationException) throw it }.getOrNull()
                    }
                    check(projectDelivery?.current() != false) { context.getString(R.string.wp_changed) }
                    projectDelivery?.record(contextRun)
                    currentCoroutineContext().ensureActive()
                    if (freehand) {
                        requireFreehandAgy(session.state.value)
                        check(guardContext?.isProjectionCurrent?.invoke() == true) { FREEHAND_AGY_UNAVAILABLE }
                    }
                    currentCoroutineContext()[AgyRevisionSend]?.let {
                        it.verifyChoices?.invoke()
                        it.bind(opened.sessionId)
                    }
                    deliveredAwaiting = if (agy && incoming == null) {
                        (actuallyEncodedAwaiting + lateSettledPendingAwaiting).toSet()
                    } else lateSettledPendingAwaiting
                    val hostNodeId = conversation.getMessageNodeByMessageId(original.id)?.id?.toString()
                    val openedCli = activeCli.copy(
                        acpSessionId = opened.sessionId,
                        agyVersion = acp.agent.version.takeIf { agy },
                        agyRestoreStamp = null,
                        agyForkFromSid = null,
                        agyCarried = activeCli.agyCarried + deliveredAwaiting.map { it.toString() },
                        agyCarriedByQuestion = if (agy && hostNodeId != null && actuallyEncodedAwaitingNodes.isNotEmpty()) {
                            activeCli.agyCarriedByQuestion + (hostNodeId to actuallyEncodedAwaitingNodes.toList())
                        } else activeCli.agyCarriedByQuestion,
                        agyPartlyCarried = activeCli.agyPartlyCarried,
                        agyOmitted = activeCli.agyOmitted,
                        agyHistoryCopies = if (agy) {
                            val retained = if (fresh) emptyMap() else activeCli.agyHistoryCopies
                            val node = conversation.getMessageNodeByMessageId(original.id)
                            val copy = historyGuide?.trimEnd()
                            if (node == null || copy.isNullOrBlank() || incoming != null) retained
                            else retained + (node.id.toString() to CliPrompts.hash(copy))
                        } else emptyMap(),
                        agyPreviousSid = if (agy && fresh) snapshot.cliSession?.acpSessionId ?: activeCli.agyPreviousSid else activeCli.agyPreviousSid,
                        agyFirstNode = if (agy && fresh) conversation.getMessageNodeByMessageId(original.id)?.id?.toString()
                            else activeCli.agyFirstNode ?: conversation.messageNodes.withoutLocalCommands()
                                .firstOrNull { it.role == MessageRole.USER && !it.currentMessage.isContextCheckpoint }?.id?.toString()?.takeIf { agy },
                        agyRevision = activeCli.agyRevision.takeIf { revisionRoot != null },
                        agyRevisionPending = activeCli.agyRevisionPending && revisionRoot != null,
                        agyRevisionProof = activeCli.agyRevisionProof.takeIf { revisionRoot != null },
                        profileMode = activeCli.profileMode ?: effectiveMode?.takeIf { agy },
                        workspaceAgentName = activeCli.workspaceAgentName
                            ?: selection?.chosen?.name?.takeIf { agy && effectiveMode == AgyProfileMode.WORKSPACE_AGENT },
                        systemPromptHash = promptHash,
                        agentProfileHash = effectiveProfileHash,
                        usesSharedWorkspace = usesSharedWorkspace,
                        hostKey = workspaceId,
                        runtimeGeneration = effectiveRuntimeGeneration,
                        localBinding = hostBinding?.let { conversation.cliBinding(it, opened.sessionId) },
                        historyLookup = agy && lookup,
                        needsHistorySeed = fresh || activeCli.needsHistorySeed,
                    )
                    val attempt = currentCoroutineContext()[AgyRevisionSend]
                    val sourceLinux = if (attempt == null) null else revisionRoot ?: workspaceRepository.localLinuxDir(workspaceId)
                    val pending = if (attempt != null) pendingAgyTurn(
                        session, snapshot, openedCli, original, reply, blocks, sourceLinux,
                        awaiting = deliveredAwaiting.toList(),
                    ) else null
                    val candidate = if (pending == null) openedCli else openedCli.copy(
                        agyPendingTurn = JsonInstant.encodeToString(pending), agyUnsettled = snapshot.cliSession?.pendingTurns().orEmpty(),
                    )
                    // Leave the old history unconfirmed until the actual response is durable.
                    updateCliSession(conversationId, snapshot.cliSession, snapshot.generation) { candidate }
                    pendingCli = candidate
                    priorCarriedForRollback = activeCli.agyCarried to activeCli.agyCarriedByQuestion
                    attempt?.registered = candidate
                    if (attempt != null && pending != null) {
                        for ((op, message) in pending.operations) {
                            conversationRepo.rememberAgyRequest(conversationId, op, message, "DISPATCHING")
                        }
                        var segment: AgyPendingTurn = pending
                        attempt.saveContinuation = { anchor ->
                            segment = segment.copy(continuations = segment.continuations + anchor)
                            val prior = checkNotNull(pendingCli)
                            val next = prior.copy(agyPendingTurn = JsonInstant.encodeToString(segment))
                            updateCliSession(conversationId, prior, snapshot.generation) { next }
                            pendingCli = next
                        }
                    }
                    started = true
                    publish { it }
                    activeBridge?.activateTurn(turnContext.copy(
                        guardContext = guardContext?.copy(readablePaths = resume?.documentPaths.orEmpty()),
                    ), freehandPrompt)
                    if (sourceLinux != null && attempt != null && attempt.sessionId == opened.sessionId &&
                        resume == null && projectDelivery == null && !CliInput.isDirectCommand(userMessage)
                    ) {
                        val cursor = pending?.cursor
                        verifyTurnDelivered = check@{ partial, cancelled ->
                            if (!attempt.attempted || workRun?.resuming == true || workRun?.waiting == true ||
                                workRun?.sent == true || workRun?.uncertain == true || workRun?.awaitingOriginal == true ||
                                hostBinding != cliHostBinding(workspaceId)
                            ) return@check AgyTurnDelivery.NOT_CONFIRMED
                            val dataDir = AgyProfileStore.cliDataDir(sourceLinux)
                            val baseCursor = cursor ?: if (fresh) {
                                AgyProfileStore.Companion.TranscriptCursor(opened.sessionId, "", 0L, -1, 0, "")
                            } else null
                            // Tier 1: Read-only matched-input check on current session — zero fixed delay, zero process kill.
                            val expected = attempt.sentPromptText.orEmpty()
                            val matchedStep = if (baseCursor != null) withContext(Dispatchers.IO) {
                                runCatching {
                                    val delta = AgyProfileStore.transcriptSince(dataDir, baseCursor, singleInput = false)
                                        ?: return@runCatching false
                                    if (expected.isNotEmpty()) {
                                        delta.steps.any { step -> matchesAgyUserStep(step, expectedText = expected) }
                                    } else if (attempt.exactMedia.isNotEmpty() && delta.steps.any { it.str("type") == "USER_INPUT" }) {
                                        agyRevisions.stoppedTurn(
                                            sourceLinux, opened.sessionId, null, baseCursor,
                                            "", partial.agyRevisionText().orEmpty(), attempt.exactMedia,
                                        )
                                    } else false
                                }.getOrDefault(false)
                            } else false
                            if (matchedStep) return@check AgyTurnDelivery.CONFIRMED
                            if (channel.isOpen && channel.sessionId == opened.sessionId) {
                                // Keep same SID + pending state on live channel (cancel or model error before transcript flush);
                                // never sleep, never falsely clear unsent awaiting items.
                                return@check AgyTurnDelivery.UNCONFIRMED_LIVE
                            }
                            // Tier 2: Closed-channel read-only disk verification before deciding whether to keep the session ID.
                            if (baseCursor != null) {
                                val proof = if (revisionRoot != null) candidate.agyRevisionProof else null
                                val ok = withContext(Dispatchers.IO) {
                                    runCatching {
                                        agyRevisions.stoppedTurn(
                                            sourceLinux, opened.sessionId, proof, baseCursor,
                                            expected, partial.agyRevisionText().orEmpty(), attempt.exactMedia,
                                        )
                                    }.getOrDefault(false)
                                }
                                if (ok) return@check AgyTurnDelivery.CONFIRMED
                            }
                            // An existing session with prior confirmed turns stays on the same SID until resume/load fails natively.
                            if (!fresh) AgyTurnDelivery.UNCONFIRMED_LIVE else AgyTurnDelivery.NOT_CONFIRMED
                        }
                        if (cursor != null) {
                            interruptedReply = recover@{ missing ->
                                if (missing != null && (!freehand || missing.prompt !== freehandPrompt || workRun != null ||
                                        missing.prompt.sessionId != opened.sessionId || missing.prompt.observedAction)
                                ) return@recover null
                                if (!attempt.attempted || attempt.exactPrompt == null || cancelledCalls != null ||
                                    channel.compacted || workRun?.waiting == true || workRun?.sent == true ||
                                    workRun?.uncertain == true || workRun?.failure != null || workRun?.awaitingOriginal == true
                                ) return@recover null
                                manager.retireForRevision(conversationId, opened.sessionId)
                                if (live.process.isAlive || manager.isRunning(conversationId) ||
                                    missing?.prompt?.observedAction == true
                                ) return@recover null
                                val (before, after) = withContext(Dispatchers.IO) {
                                    agyRevisions.deliveryHistory(conversationId, candidate, cursor, sourceLinux)
                                }
                                if (hostBinding != cliHostBinding(workspaceId)) return@recover null
                                val state = session.state.value
                                if (freehand) requireFreehandAgy(state)
                                currentCoroutineContext().ensureActive()
                                val partial = synchronized(lock) { reply }
                                if (session.replyMessageId.value != partial.id) return@recover null
                                val verified = attempt.recoveredReply(snapshot, state, candidate, partial, before, after)
                                    ?: return@recover null
                                val recovered = if (missing == null) verified else verified.copy(
                                    parts = listOf(UIMessagePart.Text(after.last().second)),
                                )
                                val runtime = channel.runtime.value
                                confirmedCli = candidate.withConfirmedThoughtLevel(runtime)
                                confirmedModel = runtime.effectiveModelId
                                confirmedUsage = channel.lastPromptUsed
                                confirmedWorldInfo = live.worldInfoInjectedSnapshot(opened.sessionId) +
                                    dynamicTavern.newlyInjectedWorldInfoHashes
                                recovered.copy(modelSnapshot = ModelSnapshot(
                                    modelId = runtime.effectiveModelId ?: cli.modelId ?: agent.id,
                                    displayName = runtime.currentModelName ?: runtime.currentModeName ?: agent.name,
                                ))
                            }
                        }
                    }
                    var permissionWaitMs = 0L
                    val startTime = System.currentTimeMillis()
                    val result = withContext(freehandPrompt ?: kotlin.coroutines.EmptyCoroutineContext) {
                        // 和普通回合一样，每多一个已结束的工具卡片就落库一次（publish 在 ACP 读线程上，不能挂起）
                        // 主线程忙时工具可能先于这里的订阅完成，所以按 0 过滤，不能跳过第一个值
                        val midTurnSaves = launch { executedTools.filter { it > 0 }.collect { saveMidTurn(session) } }
                        try {
                            record.withTranscript(traceDir, channel, profile = {
                                AgyReconstruction.Profile.main(preparedAgy, exposedTools.keys.toList())
                            }) {
                                channel.prompt(
                                    blocks = blocks,
                                    onCancel = { synchronized(lock) { cancelledCalls = AcpParts.openToolIds(reply) } },
                                    onCancelSettled = { reason -> cancelStopReason = reason },
                                    onUpdate = { update ->
                                        val updateKind = update.str("sessionUpdate")
                                        links?.onCard(update)
                                        if (freehandPrompt != null) when (updateKind) {
                                            "tool_call", "tool_call_update", "task_notification", "task_update" ->
                                                freehandPrompt.noteToolActivity()
                                        }
                                        if (freehand && update.str("sessionUpdate") in setOf("tool_call_update", "task_notification", "task_update") &&
                                            synchronized(lock) { reply.getTools().none { it.toolCallId == update.str("toolCallId") } }
                                        ) channel.onBackgroundUpdate?.invoke(update)
                                        publish { AcpParts.fold(it, update) }
                                    },
                                    onPermission = { request ->
                                        freehandPrompt?.noteToolActivity()
                                        val waitStart = System.currentTimeMillis()
                                        try {
                                            (if (commandGate == null) {
                                                askCliPermission(conversationId, reply.id, request, ::publish)
                                            } else if (isAutoAllowedBridgeToolCall(activeBridge, request.toolCall)) {
                                                request.options.firstOrNull { it.kind == "allow_once" }
                                                    ?.let { AcpPermissionOutcome.Selected(it.optionId) } ?: AcpPermissionOutcome.Cancelled
                                            } else commandGate.permission(request)).also { outcome ->
                                                if (outcome is AcpPermissionOutcome.Selected && request.options.any {
                                                        it.optionId == outcome.optionId && it.kind.startsWith("allow")
                                                    }) links?.onCard(request.toolCall)
                                                else workRun?.endNative(request.toolCallId, me.rerere.rikkihub.data.board.WorkStage.DISCARDED)
                                            }
                                        } finally {
                                            permissionWaitMs += (System.currentTimeMillis() - waitStart).coerceAtLeast(0L)
                                        }
                                    },
                                ).let { activeBridge?.finishPrompt(it) ?: it }
                            }
                        } finally {
                            midTurnSaves.cancel()
                            activeBridge?.clearActiveTurnAndJoin()
                            activeBridge = null
                        }
                    }
                    if (freehand && reply.getTools().any { AcpParts.backgroundCommand(it, opened.sessionId, channel.commandChannel) }) {
                        channel.runningCommands = true
                    }
                    interruptedReply = null
                    workRun?.checkAgy(result)
                    projectDelivery?.received()
                    if (channel.compacted) {
                        live.resetWorldInfo()
                    } else live.recordInjectedWorldInfo(opened.sessionId, dynamicTavern.newlyInjectedWorldInfoHashes)
                    confirmedWorldInfo = live.worldInfoInjectedSnapshot(opened.sessionId)
                    confirmedUsage = channel.lastPromptUsed
                    val generationTimeMs = (System.currentTimeMillis() - startTime - permissionWaitMs).coerceAtLeast(0L)
                    val runtime = channel.runtime.value
                    val modelSnapshot = ModelSnapshot(
                        modelId = runtime.effectiveModelId ?: cli.modelId ?: agent.id,
                        displayName = runtime.currentModelName ?: runtime.currentModeName ?: agent.name,
                    )
                    if (agent.id == CliAgent.AGY && (contextRun == null || channel.lastPromptUsed == null)) {
                        val model = runtime.configOptions.firstOrNull { it.category == "model" }?.currentValue
                            ?: modelSnapshot.modelId
                        ContextJournal.usage(conversationId, "main", channel.lastPromptUsed, runtime.contextTokens, model,
                            threshold = channel.agent.compactThreshold(runtime.contextTokens))
                    }
                    val contextLength = runtime.contextTokens?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
                    val used = if (agent.id == CliAgent.AGY) channel.lastPromptUsed else runtime.usedTokens
                    val contextUsed = used?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
                    val tokenUsage = result.tokenUsage()
                    val stopReason = classifyCliStopReason(result.stopReason) ?: MessageStopReason.INCOMPLETE.takeIf {
                        agent.id == CliAgent.AGY && (!result.hasExplicitStopReason || result.stopReason != "end_turn" && result.stopReason != "cancelled")
                    }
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
                    val observed = synchronized(lock) { reply }
                    verifiedModelText = agy && confirmedAgyQuote(observed, pending, sourceLinux)
                    replyDelivery = if (agy) observed.agyDelivery(result, verifiedModelText) else null
                    val failedInside = if (agy) replyDelivery == AgyDelivery.INTERNAL_ERROR else agent.internalErrorMarker?.let { marker ->
                        observed.parts.any { it is UIMessagePart.Text && marker in it.text }
                    } == true
                    val silentReply = if (agy) replyDelivery == AgyDelivery.EMPTY else isSilentCliReply(observed)
                    val partialUserDelivery = if (agy && sourceLinux != null &&
                        result.hasExplicitStopReason && result.stopReason == "end_turn" && !failedInside && !silentReply
                    ) {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val scratch = File(context.cacheDir, "agy-delivery-${Uuid.random()}")
                                AgyArchive.inspectLatestUserDelivery(
                                    scratch = scratch,
                                    filesDir = context.filesDir,
                                    dataDir = AgyProfileStore.cliDataDir(sourceLinux),
                                    sessionId = opened.sessionId,
                                    afterStep = pending?.cursor?.step ?: -1,
                                )
                            }.getOrNull()
                        }
                    } else null
                    if (replyDelivery == AgyDelivery.ANSWER) {
                        workRun?.acknowledgeAgy(result, retainedUserText = partialUserDelivery?.retainedText)
                    }
                    if (failedInside || result.stopReason != "end_turn" || !result.hasExplicitStopReason) {
                        workRun?.failure = "AGY 未正常完成本轮。结束原因 ${result.stopReason}"
                    }
                    if (failedInside) {
                        addError(
                            IllegalStateException(context.getString(R.string.cli_error_internal, agent.name, agent.logDir.orEmpty())),
                            conversationId,
                            title = agent.name,
                        )
                    } else if (!result.parked && result.stopReason == "end_turn" && silentReply) {
                        workRun?.failure = "AGY 返回结束信号，但没有可交付的答复。"
                        val message = if (agy && observed.getTools().any { it.toolName != AcpParts.PLAN_TOOL }) {
                            context.getString(R.string.cli_history_status_uncertain)
                        } else agent.logDir?.let { context.getString(R.string.cli_error_empty_turn_log, agent.name, it) }
                            ?: context.getString(R.string.cli_error_empty_turn, agent.name)
                        addError(IllegalStateException(message), conversationId, title = agent.name)
                    }
                    accepted = result.hasExplicitStopReason && result.stopReason == "end_turn" &&
                        !failedInside && !result.handoffUncertain && replyDelivery != AgyDelivery.INCOMPLETE && (!silentReply || result.parked)
                    if (agy && (failedInside || silentReply)) {
                        publish { it.copy(stopReason = MessageStopReason.INCOMPLETE) }
                    }
                    confirmedModel = runtime.effectiveModelId
                    confirmedCli = candidate.withConfirmedThoughtLevel(runtime)
                    if (agy && (channel.compacted || !accepted || partialUserDelivery != null)) publish {
                        val nextStatus = when {
                            !accepted -> "uncertain"
                            channel.compacted -> "compressed"
                            partialUserDelivery != null -> "input_partial"
                            else -> it.cliHistoryStatus
                        }
                        it.copy(cliHistoryStatus = nextStatus)
                    }
                    val eligible = !result.parked && !failedInside && !silentReply && (!agy || replyDelivery == AgyDelivery.ANSWER)
                    cliBoardEligible = eligible
                    completeCliReply = if (agy) eligible else eligible && synchronized(lock) { completedAgyTurn(result, reply) }
                    if (tokenUsage != null) {
                        usageRecorder?.recordCliUsage(
                            agentId = agent.id,
                            agentName = agent.name,
                            modelName = runtime.effectiveModelId ?: cli.modelId,
                            conversationId = conversationId,
                            usage = tokenUsage,
                        )
                    }
                    val latestTitleSettings = settingsStore.settingsFlow.value
                    val titleEligible = !freehand && eligible && latestTitleSettings.enableAutoTitle && result.stopReason == "end_turn"
                    if (latestTitleSettings.titleModelId != null) {
                        cliShouldGenerateTitle = titleEligible && revision == null && snapshot.title.isBlank()
                    } else if (agent.builtIn) {
                        cliShouldGenerateTitle = titleEligible && revision == null && snapshot.title.isBlank()
                        if (cliShouldGenerateTitle) reportedTitle = channel.runtime.value.title?.trim()?.takeIf { it.isNotEmpty() }
                    } else if (titleEligible && latestTitleSettings.enableDeepSeekTitle) {
                        cliShouldGenerateTitle = true
                    } else {
                        channel.runtime.value.title?.takeIf { session.state.value.title.isBlank() }?.let { title ->
                            updateConversationState(conversationId) { it.copy(title = title) }
                        }
                    }
                } finally {
                    activeBridge?.clearActiveTurnAndJoin()
                }
            }
        }

        suspend fun recoverCliTurn(error: Throwable) {
            if (dispatch != null && !dispatch.attempted && !dispatch.fresh && !dispatch.reconnected &&
                (error is AcpClosedException || error is AcpTimeoutException)
            ) {
                throw AgyRevisionSend.Reopen(error, keepSession = true)
            }
            val missing = error as? FreehandPrompt.MissingReceipt
            val recovered = if (error is AcpClosedException || missing != null) try {
                currentCoroutineContext().ensureActive()
                interruptedReply?.invoke(missing)
            } catch (cancel: CancellationException) {
                cause = cancel
                throw cancel
            } catch (_: Exception) {
                null
            } else null
            if (recovered == null) {
                cause = error
                contextRun?.add("error", "CLI 回合未完成", error.javaClass.simpleName, "ACP", failed = true)
                throw cliError(error, agent, workspaceId)
            }
            if (missing != null) {
                Log.w(TAG, "Freehand invocation receipt missing. Restored only verified text after process exit.")
                contextRun?.add("error", "未收到本轮执行检查回执，关闭进程后仅核实了原生文字回复", agent.name,
                    "transcript", failed = true)
            } else contextRun?.add("status", "连接中断后核实了已完成的原生回复", agent.name, "transcript")
            publish { recovered }
            replyDelivery = AgyDelivery.ANSWER
            accepted = true
            completeCliReply = true
        }

        suspend fun finishCliSegment() {
            contextRun?.finish()
            suspend fun finishCliTurn(): String? {
                val finishedBase = synchronized(lock) {
                    val reason = if (cancelledCalls != null) R.string.cli_tool_cancelled else R.string.cli_tool_interrupted
                    val closed = AcpParts.finishTools(reply, context.getString(reason), cancelledCalls = cancelledCalls,
                        disconnected = cause != null || reply.stopReason != null)
                    closed.copy(
                        finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                        cliHistoryStatus = if (agy && cause != null && pendingCli != null) "uncertain" else closed.cliHistoryStatus,
                        // Stopping between the final tool result and the answer must not leave a
                        // tool-only success that history compaction treats as a complete exchange.
                        stopReason = closed.stopReason ?: MessageStopReason.INCOMPLETE.takeIf {
                            agent.id == CliAgent.AGY && (cause != null || cancelledCalls != null) &&
                                (closed.parts.any { it is UIMessagePart.Text && it.text.isNotBlank() } || closed.hasCompleteAgyReply())
                        },
                    )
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
                val qubagued = if (cause == null && !freehand && settings.qubagu.enabled) {
                    val qubaguModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId) ?: cliModel
                    runCatching {
                        qubaguOutputTransformer.onGenerationFinish(
                            TransformerContext(
                                context = context,
                                model = qubaguModel,
                                assistant = assistant,
                                settings = settings,
                                history = messages,
                                turn = preparedTurn,
                                visualPass = VisualPass.FINAL,
                            ),
                            listOf(regexed),
                        ).single()
                    }.getOrElse { regexed }
                } else regexed
                val rendered = qubagued.extractMessageTitle()?.let { extracted -> qubagued.copy(title = extracted) } ?: qubagued
                val titled = if (replyDelivery == AgyDelivery.ANSWER && rendered.agyNotificationPreview(verifiedModelText) == null) {
                    // A final display rule can hide every character. Never expose the pre-transform body as a preview.
                    accepted = false
                    completeCliReply = false
                    cliBoardEligible = false
                    cliShouldGenerateTitle = false
                    workRun?.failure = context.getString(R.string.chat_message_stop_reason_incomplete)
                    rendered.copy(stopReason = MessageStopReason.INCOMPLETE, cliHistoryStatus = "uncertain")
                } else rendered
                val activationRecord = ActivationRecord.encode(preparedTurn.activations)
                val resumed = workRun?.resumedText
                val joined = if (resumed != null && completeCliReply) {
                    titled.copy(parts = listOf(UIMessagePart.Text(resumed)) + titled.parts)
                } else titled
                val finalReply = if (activationRecord != null) {
                    val knownIds = messages.mapTo(HashSet()) { it.id }
                    ActivationRecord.attach(messages + joined, knownIds, activationRecord).last()
                } else joined
                if (!isolatedRevision && workRun?.waiting != true) {
                    val postMeta = preparedTurn.newConversationState().toMetadata()
                    if (postMeta != session.state.value.tavernMetadata) {
                        updateConversationState(conversationId) { it.copy(tavernMetadata = postMeta) }
                    }
                    commitTurnVariables()
                }
                publish { finalReply }
                if (freehand) trackAgyCommands(session.state.value)
                if (revision != null) {
                    session.updateState { revision.settle(it, finalReply.id, cause == null && completeCliReply) }
                }
                var clearDeliveredAwaiting = false
                var schedulePendingRecovery = false
                val settledCli = pendingCli?.let { candidate ->
                    val outcome = when {
                        cause == null && (accepted || !agy) -> AgyTurnDelivery.CONFIRMED
                        agy && !accepted && session.state.value.cliSession == candidate ->
                            runCatching { verifyTurnDelivered?.invoke(finalReply, cancelledCalls != null) }
                                .onFailure { Log.w(TAG, "verifyTurnDelivered failed for $conversationId", it) }
                                .getOrDefault(AgyTurnDelivery.NOT_CONFIRMED)
                        else -> AgyTurnDelivery.NOT_CONFIRMED
                    }
                    if (outcome == AgyTurnDelivery.NOT_CONFIRMED) return@let null
                    if (outcome == AgyTurnDelivery.UNCONFIRMED_LIVE) {
                        // Unconfirmed on live/existing session: keep same SID & agyPendingTurn,
                        // do NOT clear unsent awaiting messages or falsely claim delivery.
                        val (priorCarried, priorCarriedByQ) = priorCarriedForRollback
                            ?: (candidate.agyCarried to candidate.agyCarriedByQuestion)
                        schedulePendingRecovery = true
                        return@let candidate.copy(
                            needsHistorySeed = false,
                            agyRevisionPending = false,
                            agyCarried = priorCarried,
                            agyCarriedByQuestion = priorCarriedByQ,
                            lastActiveAtMillis = System.currentTimeMillis(),
                        )
                    }
                    clearDeliveredAwaiting = true
                    if (activeRegenerations[conversationId]?.includeOnce?.isNotEmpty() == true) return@let candidate.rebuildHistory().copy(agyUnsettled = candidate.agyUnsettled)
                    val settled = policy.project(session.state.value).withoutProjectHistory()
                    val fingerprint = if (agy) {
                        val included = active.mapTo(hashSetOf()) { it.id }
                        included += finalReply.id
                        CliPrompts.historyFingerprint(settled.cliHistoryMessages().filter {
                            it.id in included && !candidate.awaitingHistory(it)
                        })
                    } else CliPrompts.fingerprint(settled.cliHistoryMessages())
                    (confirmedCli ?: candidate).copy(
                        needsHistorySeed = false, agyRevisionPending = false, agyPendingTurn = null,
                        agyUnsettled = candidate.agyUnsettled,
                        historyFingerprint = fingerprint, lastActiveAtMillis = System.currentTimeMillis(),
                        lastPromptTokens = confirmedUsage, lastPromptModel = confirmedModel,
                        injectedWorldInfo = confirmedWorldInfo,
                    )
                }
                session.finishGenerationAfterStream(
                    cause = cause,
                    save = { finished ->
                        val settledNow = settledCli != null && finished.cliSession == pendingCli
                        val readyBase = if (settledNow) finished.copy(cliSession = settledCli) else finished
                        val ready = if (settledNow && clearDeliveredAwaiting && deliveredAwaiting.isNotEmpty()) {
                            readyBase.copy(messageNodes = readyBase.messageNodes.map { node ->
                                if (node.messages.none { it.id in deliveredAwaiting && it.cliHistoryStatus == "unsent" }) node
                                else node.copy(messages = node.messages.map { msg ->
                                    if (msg.id in deliveredAwaiting && msg.cliHistoryStatus == "unsent") msg.copy(cliHistoryStatus = null)
                                    else msg
                                })
                            })
                        } else readyBase
                        val complete = cause == null && accepted && completeCliReply
                        val saved = try {
                            saveCliReply(session, ready, complete)
                        } catch (error: Exception) {
                            if (!complete || pendingCli?.agyPendingTurn == null || error is CancellationException ||
                                !storageUnavailable(error) && error !is MutationConflictException
                            ) throw error
                            val variables = cliReplacements[session]?.globals
                            val item = AgyReplySave(finalReply, checkNotNull(ready.cliSession).copy(
                                agyVariableChange = variables?.let { JsonInstant.encodeToString(it) },
                                agyPendingTurn = null, agyUnsettled = emptyList(),
                            ), ready.tavernMetadata)
                            unsavedAnswers[finalReply.id] = item
                            activeRegenerations[session.id]?.saving = true
                            withContext(Dispatchers.IO) {
                                runCatching { agyRevisions.saveAnswer(session.id, item) }
                                    .onFailure { Log.w(TAG, "Retaining received AGY answer in memory until storage returns", it) }
                            }
                            recoverAnswers(session.id)
                            false
                        }
                        if (!saved) {
                            accepted = false
                            cliBoardEligible = false
                            cliShouldGenerateTitle = false
                        }
                    },
                    onSaveFailure = { saveError -> addError(saveError, conversationId) },
                )
                if (schedulePendingRecovery) recoverAnswers(conversationId)
                if (cause == null && cliBoardEligible) {
                    settleBoardTurn(session, finalReply.id, cause == null && completeCliReply, contextRun)
                }
                if (cause == null && cliShouldGenerateTitle) {
                    val finalConversation = session.state.value
                    if (finalConversation.title.isBlank() && (!agent.builtIn ||
                            finalConversation.generation == snapshot.generation &&
                            finalConversation.cliSession?.agentId == agent.id &&
                            finalConversation.messageNodes.lastOrNull()?.currentMessage?.id == finalReply.id)
                    ) {
                        launchAutoTitleGeneration(conversationId, finalConversation, reportedTitle)
                    }
                }
                if (!agy) return reply.toText().take(50).trim()
                return if (cause == null && replyDelivery == AgyDelivery.ANSWER && completeCliReply &&
                    (accepted || isolatedRevision) && session.state.value.currentMessages.lastOrNull()?.id == finalReply.id
                ) finalReply.agyNotificationPreview(verifiedModelText) else null
            }
            if (started && dispatch?.attempted != false) withContext(NonCancellable) {
                var preview: String? = null
                try {
                    preview = finishCliTurn()
                } finally {
                    appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, agent.name, preview))
                }
            }
        }

        // Keep the exception table and the non-cancellable save out of the setup state machine.
        suspend fun executeCliTurn() {
            try {
                runCliTurn()
            } catch (error: Throwable) {
                recoverCliTurn(error)
            } finally {
                finishCliSegment()
            }
        }
        executeCliTurn()
    }

    /** ASK: a Pending card the user answers through [handleToolApproval]; AUTO: allowed at once. */
    private suspend fun askCliPermission(
        conversationId: Uuid,
        messageId: Uuid,
        request: AcpPermissionRequest,
        publish: ((UIMessage) -> UIMessage) -> Unit,
        commandNeedsApproval: Boolean? = null,
    ): AcpPermissionOutcome {
        val manager = checkNotNull(acpSessionManager)
        if (request.toolCallId.isBlank()) return AcpPermissionOutcome.Cancelled
        val allow = request.options.firstOrNull { it.kind == "allow_once" }
            ?: request.options.firstOrNull { it.kind.startsWith("allow") }
        val reject = request.options.firstOrNull { it.kind == "reject_once" }
            ?: request.options.firstOrNull { it.kind.startsWith("reject") }
        val conversation = sessions[conversationId]?.state?.value ?: return AcpPermissionOutcome.Cancelled
        val cli = conversation.cliSession ?: return AcpPermissionOutcome.Cancelled
        if (cli.isFreehandAgy) {
            if (commandNeedsApproval == null || allow?.kind != "allow_once") return AcpPermissionOutcome.Cancelled
            val workspace = requireFreehandAgy(conversation)
            if (!commandNeedsApproval && !cli.commandNeedsApproval(workspace)) return AcpPermissionOutcome.Selected(allow.optionId)
        }
        if (!cli.isFreehandAgy && cli.permissionMode == CliPermissionMode.AUTO && allow != null) return AcpPermissionOutcome.Selected(allow.optionId)
        if (!cli.isFreehandAgy && allow != null && (CliHistory.isHistoryRead(request.toolCall) || CliSkills.isSkillsRead(request.toolCall))) {
            return AcpPermissionOutcome.Selected(allow.optionId)
        }
        if (!cli.isFreehandAgy && allow != null && isAutoAllowedBridgeToolCall(manager.liveBridge(conversationId), request.toolCall)) {
            return AcpPermissionOutcome.Selected(allow.optionId)
        }

        fun setCard(state: ToolApprovalState, output: String? = null) = publish { message ->
            val data = if (state is ToolApprovalState.Pending &&
                (cli.isFreehandAgy || message.getTools().none { it.toolCallId == request.toolCallId })
            ) {
                AcpParts.fold(message, JsonObject(request.toolCall + mapOf(
                    "sessionUpdate" to JsonPrimitive("tool_call"), "status" to JsonPrimitive("pending"),
                )))
            } else message
            data.copy(parts = data.parts.map { part ->
                if (part is UIMessagePart.Tool && part.toolCallId == request.toolCallId) {
                    part.copy(
                        approvalState = state,
                        output = output?.let { listOf(UIMessagePart.Text(it)) } ?: part.output,
                    )
                } else part
            })
        }
        val waiter = manager.awaitApproval(conversationId, messageId, request.toolCallId) ?: return AcpPermissionOutcome.Cancelled
        try {
            setCard(ToolApprovalState.Pending)
            sessions[conversationId]?.let { saveMidTurn(it) }
            val decision = if (cli.isFreehandAgy) withTimeoutOrNull(290_000L) { waiter.await() }
                ?: CliApprovalDecision.Deny("等待确认超时，命令未执行。") else waiter.await()
            return when (decision) {
                is CliApprovalDecision.Approve -> {
                    setCard(ToolApprovalState.Approved)
                    if (cli.isFreehandAgy) {
                        val current = sessions[conversationId]?.state?.value ?: return AcpPermissionOutcome.Cancelled
                        if (current.cliSession != cli || current.assistantId != conversation.assistantId ||
                            current.generation != conversation.generation) return AcpPermissionOutcome.Cancelled
                        requireFreehandAgy(current)
                    }
                    val always = request.options.firstOrNull { it.kind == "allow_always" && !cli.isFreehandAgy }
                    AcpPermissionOutcome.Selected(((if (decision.always) always else null) ?: allow)?.optionId ?: return AcpPermissionOutcome.Cancelled)
                }
                is CliApprovalDecision.Deny -> {
                    setCard(ToolApprovalState.Denied(decision.reason), decision.reason.ifBlank { context.getString(R.string.cli_tool_denied) })
                    reject?.let { AcpPermissionOutcome.Selected(it.optionId) } ?: AcpPermissionOutcome.Cancelled
                }
            }
        } finally {
            waiter.cancel()
        }
    }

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
        classifyAcpError(error) == AcpErrorKind.AUTH_REQUIRED -> CliTurnException(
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

    private suspend fun commitCliSession(
        session: ConversationSession,
        expected: Conversation,
        next: ConversationCliSession?,
        expectedRevision: Long? = null,
    ) = session.withPersistence {
        val current = session.state.value
        if (current.generation != expected.generation || current.assistantId != expected.assistantId ||
            current.cliSession != expected.cliSession || current.workspaceCwd != expected.workspaceCwd ||
            current.workspaceCwdScoped != expected.workspaceCwdScoped ||
            expectedRevision != null && current.revision != expectedRevision
        ) throw MutationConflictException("CLI session changed")
        if (current.cliSession == next) return@withPersistence
        cliReplacements[session]?.let { replacement ->
            val receipt = next?.agyPendingTurn
            val revision = if (receipt != null && receipt != replacement.pending) {
                val stored = replacement.original.cliSession?.let { it.copy(agyPendingTurn = receipt, agyUnsettled = it.pendingTurns()) }
                conversationRepo.updateCliSessionIfCurrent(current, stored).also { replacement.pending = receipt }
            } else current.revision
            session.updateState { it.copy(cliSession = next, revision = revision) }
            return@withPersistence
        }
        withContext(NonCancellable) {
            val revision = conversationRepo.updateCliSessionIfCurrent(current, next)
            session.updateState { it.copy(cliSession = next, revision = revision) }
            if (current.cliSession?.isFreehandAgy == true && next?.isFreehandAgy != true) {
                workspaceRepository.trackFreehandAgyCommands(session.id, emptySet())
            }
            revalidateCacheWarm(session.id)
        }
    }

    private suspend fun updateCliSession(
        conversationId: Uuid,
        expectedCli: ConversationCliSession? = null,
        expectedGeneration: Long? = null,
        update: (ConversationCliSession) -> ConversationCliSession,
    ) = withConversationSession(conversationId) { session ->
        initializeSession(session)
        val current = session.state.value
        if (expectedCli != null && current.cliSession != expectedCli ||
            expectedGeneration != null && current.generation != expectedGeneration
        ) throw MutationConflictException("CLI session changed")
        current.cliSession?.let { commitCliSession(session, current, update(it)) }
    }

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
        val keepBackground = liveCliSession(conversationId)?.isOpen == true || acpSessionManager?.runningCommands(conversationId) == true
        var changed = false
        session.updateState { current ->
            val updated = current.finishStaleCliState(interrupted, keepBackground = keepBackground)
            if (updated !== current) changed = true
            updated
        }
        if (session.state.value.cliSession?.isFreehandAgy == true) trackAgyCommands(session.state.value)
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

    private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool =
        if (tool.startedAt != null && "freehand_execution_id" in tool.metadata.orEmpty()) {
            tool.copy(output = closedPendingToolOutput(tool, "FREEHAND_INTERRUPTED"), finishedAt = Clock.System.now())
        } else tool.cancelledByUser(Clock.System.now())

    internal suspend fun restoreWorkApprovals(id: Uuid, pending: List<PendingToolRef>) {
        withConversationSession(id) { session ->
            initializeSession(session)
            if (session.getJob() != null || session.state.value.cliSession != null) return@withConversationSession
            val before = session.state.value
            val requests = pending.associateBy { it.messageId to it.partIndex }
            val messages = before.currentMessages.map { message ->
                val parts = message.parts.mapIndexed { index, part ->
                    val original = requests[message.id to index]?.tool ?: return@mapIndexed part
                    if (part is UIMessagePart.Tool && !part.isExecuted &&
                        (part.approvalState is ToolApprovalState.Auto || part.approvalState is ToolApprovalState.Approved) &&
                        part.toolCallId == original.toolCallId && part.toolName == original.toolName && part.input == original.input
                    ) original else part
                }
                if (parts == message.parts) message else message.copy(parts = parts)
            }
            if (messages != before.currentMessages) saveConversation(id, before.updateCurrentMessages(messages))
        }
    }

    internal suspend fun cancelWorkApproval(id: Uuid, message: String) {
        withConversationSession(id) { session ->
            initializeSession(session)
            val messageId = Uuid.parse(message)
            updateConversationNodeMessage(id, messageId) { current ->
                current.finishPendingTools(::cancelToolByUser)
            }
            session.withPersistence { persistConversationSnapshot(session.state.value) }
        }
    }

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
            val conversation = session.state.value
            val assistant = settings.getAssistantById(conversation.assistantId)
            val sessionWorkspace = assistant?.workspaceId?.toString()
                ?.let { workspaceRepository.getById(it) }
            buildWorkspacePendingToolJudge(
                sessionWorkspace = sessionWorkspace,
                runtimeGate = workspaceRepository.runtimeGate,
                toolOverrides = settings.toolOverrides,
                conversation = conversation,
                assistant = assistant,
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

    /** 命令执行前必须确认写入成功，普通进度快照仍可在收尾时重试。 */
    private suspend fun saveMidTurn(session: ConversationSession): Boolean {
        try {
            session.withPersistence { persistConversationSnapshot(session.state.value) }
            return true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "mid-turn save failed (${session.id})", e)
            return false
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
    private suspend fun persistConversationSnapshot(
        conversation: Conversation,
        deletedMessageIds: Set<Uuid> = emptySet(),
        webOperation: Uuid? = null,
    ) {
        val session = sessions[conversation.id]
        val replacement = session?.let { cliReplacements[it] }
        if (replacement != null) {
            if (!replacement.matches(conversation, session.replyMessageId.value)) {
                throw MutationConflictException("CLI reply changed")
            }
            val retained = replacement.recover(conversation, context.getString(R.string.cli_tool_interrupted))
            adoptDurableVersion(conversation.id, conversationRepo.updateConversation(retained, deletedMessageIds))
            return
        }
        val exists = conversationRepo.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) return
        suspend fun persist(snapshot: Conversation, update: Boolean): ConversationVersion {
            if (webOperation != null) {
                // Record delivery in the same transaction as the user message.
                val revision = conversationRepo.persistConversationCas(snapshot, "web-send:${snapshot.id}:$webOperation")
                return ConversationVersion(0, snapshot.generation, revision)
            }
            return if (update) conversationRepo.updateConversation(snapshot, deletedMessageIds)
                else conversationRepo.insertConversation(snapshot)
        }
        val written = try {
            persist(conversation, exists)
        } catch (conflict: MutationConflictException) {
            val durable = conversationRepo.managedRow(conversation.id) ?: throw conflict
            if (durable.deletedAt != null || durable.generation != conversation.generation) throw conflict
            val policy = durable.subagents
            persist(
                conversation.copy(revision = durable.revision, collaborationOverride = durable.collaborationOverride, subagents = policy),
                update = true,
            ).also {
                sessions[conversation.id]?.updateState { current ->
                    current.copy(collaborationOverride = durable.collaborationOverride, subagents = policy)
                }
            }
        }
        adoptDurableVersion(conversation.id, written)
    }

    private fun adoptDurableVersion(conversationId: Uuid, version: ConversationVersion) {
        sessions[conversationId]?.updateState { current ->
            current.copy(revision = version.revision, generation = version.generation, newConversation = false)
        }
    }

    private suspend fun adoptDurableVersion(conversationId: Uuid) {
        conversationRepo.currentVersion(conversationId)?.let { adoptDurableVersion(conversationId, it) }
    }

    // ---- 生成标题 ----

    private class TitleRequest(
        val conversation: Conversation,
        val selection: TitleSelection?,
        val force: Boolean = false,
        val batch: Boolean = false,
        val reportedTitle: String? = null,
    ) {
        val agent = conversation.cliSession?.let { cli -> CliAgent.BUILT_IN.firstOrNull { it.id == cli.agentId } }
        val strict = batch || agent != null || selection != null
    }

    private fun launchAutoTitleGeneration(
        conversationId: Uuid,
        conversation: Conversation,
        reportedTitle: String? = null,
    ) {
        val selection = settingsStore.settingsFlow.value.titleSelection()
        appScope.launch {
            generateTitle(conversationId, TitleRequest(conversation, selection, reportedTitle = reportedTitle))
        }
    }

    private fun canApplyTitle(session: ConversationSession, request: TitleRequest): Boolean {
        val expected = request.conversation
        val currentSettings = settingsStore.settingsFlow.value
        if (currentSettings.titleSelection() != request.selection || !request.force && !currentSettings.enableAutoTitle) return false
        if (request.batch && (drawerConversationBusy(session.id) || expected.hasPendingApproval ||
                settingsStore.settingsFlow.value.getAssistantById(expected.assistantId)?.enabled != true)
        ) return false
        if (!session.isInitialized) return true
        val current = session.state.value
        if (current.generation != expected.generation || current.title != expected.title) return false
        if (!request.strict) return true
        if (current.assistantId != expected.assistantId || current.cliSession?.agentId != expected.cliSession?.agentId ||
            request.batch && !current.matchesDrawerSelection(expected)
        ) return false
        // 同一 CLI 分支继续聊天不应丢掉已在生成的标题；批处理只接受原始选中快照。
        val nodes = current.messageNodes
        val saved = expected.messageNodes
        if (nodes.size < saved.size || request.batch && nodes.size != saved.size) return false
        return nodes === saved || saved.indices.all { index ->
            val a = nodes[index]
            val b = saved[index]
            a === b || a.id == b.id && a.selectIndex == b.selectIndex && a.currentMessage == b.currentMessage
        }
    }

    /** 冷会话仅条件更新标题列，不为批量操作打开或保留整份消息树。 */
    private suspend fun commitGeneratedTitleIfUnchanged(
        conversationId: Uuid,
        expectedGeneration: Long,
        expectedTitle: String,
        newTitle: String,
        onlyWhenBlank: Boolean,
        request: TitleRequest? = null,
    ): Boolean {
        val cleaned = newTitle.trim()
        if (cleaned.isEmpty() || onlyWhenBlank && expectedTitle.isNotBlank()) return false
        return withConversationSession(conversationId) { session ->
            session.withMetadataPersistence {
                currentCoroutineContext().ensureActive()
                if (request != null && !canApplyTitle(session, request)) return@withMetadataPersistence false
                if (request == null && settingsStore.settingsFlow.value.let { it.titleModelId != null || !it.enableAutoTitle }) {
                    return@withMetadataPersistence false
                }
                if (request == null && session.isInitialized) {
                    val current = session.state.value
                    if (current.generation != expectedGeneration || current.title != expectedTitle) return@withMetadataPersistence false
                }
                if (request?.batch == true && cleaned == expectedTitle) {
                    return@withMetadataPersistence conversationRepo.managedRow(conversationId)
                        ?.matchesDrawerSelection(request.conversation) == true && !drawerConversationBusy(conversationId)
                }
                withContext(NonCancellable) {
                    val applied = conversationRepo.updateTitleIfUnchanged(
                        conversationId = conversationId,
                        expectedGeneration = expectedGeneration,
                        expectedTitle = expectedTitle,
                        title = cleaned,
                        expectedRevision = request?.takeIf { it.batch || it.strict && !session.isInitialized }
                            ?.conversation?.revision,
                    )
                    if (applied && session.isInitialized) {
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
        force: Boolean = false,
        batch: Boolean = false,
    ): Boolean = generateTitle(conversationId, TitleRequest(conversation, settingsStore.settingsFlow.first { !it.init }.titleSelection(), force, batch))

    private suspend fun generateTitle(conversationId: Uuid, request: TitleRequest): Boolean {
        val conversation = request.conversation
        if (conversation.id != conversationId || conversation.messageNodes.isEmpty() ||
            !request.force && conversation.title.isNotBlank()
        ) return false
        val settings = settingsStore.settingsFlow.first { !it.init }
        if (request.selection != settings.titleSelection() || !request.force && !settings.enableAutoTitle) return false

        return withConversationSession(conversationId) { session ->
            coroutineScope {
                val tracked = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        if (!canApplyTitle(session, request)) return@async false
                        val title = generateTitleInternal(request, settings) ?: return@async false
                        currentCoroutineContext().ensureActive()
                        if (!request.force && !settingsStore.settingsFlow.value.enableAutoTitle) return@async false
                        val applied = commitGeneratedTitleIfUnchanged(
                            conversationId = conversationId,
                            expectedGeneration = conversation.generation,
                            expectedTitle = conversation.title,
                            newTitle = title,
                            onlyWhenBlank = !request.force,
                            request = request,
                        )
                        if (applied) failedCliTitles.update { it - conversationId }
                        applied
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Throwable) {
                        if (!request.batch) addError(
                            error, conversationId, title = context.getString(R.string.error_title_generate_title),
                            affectsReply = false,
                        )
                        false
                    }
                }
                val registered = synchronized(session) {
                    if (!session.registerTitleJob(tracked, replaceExisting = request.force && !request.batch)) false
                    else tracked.start()
                }
                try {
                    registered && tracked.await()
                } catch (_: CancellationException) {
                    // A newer manual request can supersede this job while its Web caller is still active.
                    currentCoroutineContext().ensureActive()
                    false
                }
            }
        }
    }

    private suspend fun generateTitleInternal(request: TitleRequest, settings: Settings): String? {
        val conversation = request.conversation
        val agent = request.agent
        val selected = request.selection
        if (selected == null && !settings.enableDeepSeekTitle && request.reportedTitle != null) return request.reportedTitle
        val messages = if (agent == null) conversation.currentMessages else {
            val policy = ContextJournal.policy(conversation.id)
            selectCliTitleMessages(conversation, policy.excluded + policy.invalidated, agent.internalErrorMarker)
        }
        if (messages.isEmpty()) return request.reportedTitle.takeIf { selected == null }
        if (selected == null && settings.enableDeepSeekTitle) return generateTitleWithDeepSeek(request, settings, messages)

        val cliFallback = if (selected == null && agent != null && conversation.title.isBlank()) fallbackTruncatedTitle(messages) else null
        val fast = settings.findModelById(selected?.id ?: settings.fastModelId)?.takeIf {
            agent == null || it.id != DEFAULT_AUTO_MODEL_ID && it.type == ModelType.CHAT && it.modelId.isNotBlank()
        }
        val owner = fast?.findProvider(settings.providers)?.takeIf { selected != null || agent == null || it.enabled || it is ProviderSetting.AntigravityCli }
        if (agent != null && owner == null && (!request.force || conversation.title.isBlank())) return cliFallback
        return try {
            val (model, provider) = requireTitleGenerationTarget(
                model = fast,
                providerForModel = { owner },
                missingModelMessage = context.getString(R.string.error_fast_model_not_found),
                missingProviderMessage = context.getString(R.string.error_fast_model_provider_not_found),
            )
            val providerHandler = usageRecorder.wrapOrSelf(
                providerManager.getProviderByType(provider),
                UsageTag(UsageSource.TITLE, assistantId = conversation.assistantId, conversationId = conversation.id),
            )
            val content = messages.takeLast(4).joinToString("\n\n") {
                if (agent == null) it.summaryAsText(maxLength = 500)
                else truncateByCodePoints("[${it.role.name}]: ${it.toText()}", 500)
            }
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(UIMessage.user(prompt = settings.titlePrompt.applyPlaceholders(
                    "locale" to Locale.getDefault().displayName,
                    "content" to content,
                ))),
                params = backgroundTextGenerationParams(model, conversation.id, settings.fastModelReasoningLevel).copy(
                    cliEffort = if (selected != null) selected.effort else settings.fastCliEffort,
                    cliBackground = request.batch || !request.force,
                ),
            )
            currentCoroutineContext().ensureActive()
            result.message.toText().trim().ifEmpty { cliFallback }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            if (owner is ProviderSetting.AntigravityCli && !request.force && !request.batch) {
                currentCoroutineContext().ensureActive()
                if (settingsStore.settingsFlow.value.titleSelection() == request.selection) {
                    failedCliTitles.update { it + conversation.id }
                }
            } else if (!request.batch) addError(
                error = error,
                conversationId = conversation.id,
                title = context.getString(R.string.error_title_generate_title),
                solution = if (selected == null) ChatErrorSolution.CheckFastModelSettings else null,
                affectsReply = false,
            )
            cliFallback
        }
    }

    private suspend fun generateTitleWithDeepSeek(
        request: TitleRequest,
        settings: Settings,
        messages: List<UIMessage>,
    ): String? {
        val conversation = request.conversation
        val selected = selectMessagesForDeepSeekTitle(messages)
        val fallback = request.reportedTitle ?: fallbackTruncatedTitle(messages)
        if (selected.isEmpty()) return fallback
        val source = resolveDeepSeekTitleSource(settings)
        if (source == null) {
            if (!request.batch) addError(
                error = IllegalStateException(context.getString(R.string.error_deepseek_title_key_not_found)),
                conversationId = conversation.id,
                title = context.getString(R.string.error_title_generate_title),
                solution = null,
                affectsReply = false,
            )
            return fallback.takeIf { !request.force || conversation.title.isBlank() }
        }
        val outcome = executeDeepSeekNativeTitle(
            providerManager = providerManager,
            usageRecorder = usageRecorder,
            conversation = conversation,
            source = source,
            messages = selected,
        )
        currentCoroutineContext().ensureActive()
        outcome.title?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val failure = outcome.failure
        if (failure != null && outcome.isCredentialOrBillingFailure && !request.batch) {
            addError(
                error = failure,
                conversationId = conversation.id,
                title = context.getString(R.string.error_title_generate_title),
                solution = null,
                affectsReply = false,
            )
        }
        // 显式选择 DeepSeek 后不再补发其他模型。凭据失败时保留旧标题。
        return fallback.takeUnless {
            request.force && conversation.title.isNotBlank() && (outcome.isCredentialOrBillingFailure || request.agent != null)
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
                params = backgroundTextGenerationParams(model, conversationId, settings.fastModelReasoningLevel).copy(
                    cliEffort = settings.fastCliEffort, cliBackground = true,
                ),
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

    /** Only an explicit control request may start a billable CLI summary. Ordinary text remains a prompt. */
    suspend fun startCliCompact(
        conversationId: Uuid,
        origin: CompressOrigin,
        operationId: String = Uuid.random().toString(),
        expectedRevision: Long? = null,
        useAppSummary: Boolean = false,
        followUp: List<UIMessagePart> = emptyList(),
        review: Boolean = false,
        confirmMultiple: Boolean = false,
    ): CompressState = withConversationSession(conversationId) { session ->
        require(operationId.isNotBlank() && operationId.length <= 128)
        require(followUp.isEmpty() || useAppSummary && !followUp.isEmptyInputMessage())
        initializeSession(session)
        val original = synchronized(session) {
            session.cliReceipt(operationId)?.let { return@withConversationSession it }
            requireIdle(session, conversationId)
            session.state.value
        }
        if (expectedRevision != null && expectedRevision != original.revision) cliConversationChanged()
        val cli = original.cliSession
        if (cli == null || cli.agentId != CliAgent.AGY) {
            throw CompressRejectedException(CompressErrorCodes.CLI_CONVERSATION, context.getString(R.string.cli_compress_unsupported))
        }
        val settings = settingsStore.settingsFlow.value
        val config = settings.compression.resolvedFor(original.compression)
        val projected = ContextJournal.policy(conversationId).project(original).withoutProjectHistory()
        val range = projected.cliSummaryRange()
        if (range.isEmpty()) {
            throw CompressRejectedException(CompressErrorCodes.NOTHING_TO_COMPRESS, context.getString(R.string.chat_page_compress_nothing_to_compress))
        }
        if (original.messageNodes.hasUnfinishedToolCalls()) {
            throw CompressRejectedException(CompressErrorCodes.PENDING_TOOLS, context.getString(R.string.chat_page_compress_handle_pending_tools))
        }
        val target = boardAgyTarget(original) ?: cliConversationChanged()
        val channel = liveCliSession(conversationId)?.takeIf {
            it.isOpen && it.sessionId == cli.acpSessionId && cli.hostKey == target.workspaceId &&
                cli.runtimeGeneration == target.generation && !cli.needsHistorySeed
        }
        val runtime = channel?.awaitCommands()
        val native = !useAppSummary && cli.supportsNativeCompact(runtime, projected.activeHistory()) &&
            buildAgyContextPreview(conversationId)?.first?.runtimeAlignment?.let {
                it.activeSessionId == cli.acpSessionId && it.rebuildReasons.isEmpty() && !it.workspaceAgentBodyUnverified
            } == true
        if (!native && !useAppSummary) {
            throw CompressRejectedException(CompressErrorCodes.CLI_APP_SUMMARY_REQUIRED, context.getString(R.string.cli_compact_fallback))
        }
        val keepRecent = if (native) 0 else projected.messageNodes.size - range.size -
            (projected.messageNodes.indexOfLast { it.currentMessage.activeCheckpoint } + 1)
        val plan = CliCompaction(
            original, target.copy(cli = cli.withLiveChoices(runtime)), config, range,
            native, operationId, confirmMultiple, Uuid.random().takeIf { followUp.isNotEmpty() }, projected,
        )
        if (!native) {
            if (!settings.cliHistoryPrompt.enabled) {
                throw CompressRejectedException(CompressErrorCodes.CLI_CONVERSATION, context.getString(R.string.cli_compact_history_off))
            }
            if (keepRecent == 0 && !useAppSummary) {
                throw CompressRejectedException(CompressErrorCodes.CLI_APP_SUMMARY_REQUIRED, context.getString(R.string.cli_compact_all))
            }
            val count = try {
                checkNotNull(boardSteward).estimateAgySummary(plan.input, range, plan.priorSummary, config, config.templateId, "")
            } catch (limit: CompressionRequestLimitException) {
                throw CompressRejectedException(CompressErrorCodes.REQUEST_LIMIT_EXCEEDED,
                    context.getString(R.string.chat_page_compress_error_request_limit, limit.maxRequests))
            }
            if (count > 1 && !confirmMultiple) {
                throw CompressRejectedException(CompressErrorCodes.CLI_MULTIPLE_REQUESTS, context.getString(R.string.cli_compact_multiple, count))
            }
        }
        val request = CompressRequest(keepRecent = keepRecent, review = !native && (review || config.reviewBeforeApply))
        val (job, started) = synchronized(session) {
            session.cliReceipt(operationId)?.let { return@withConversationSession it }
            requireIdle(session, conversationId)
            if (!plan.matches(session.state.value)) cliConversationChanged()
            val job = beginCompressionLocked(session, request, origin, cliPlan = plan)
            if (followUp.isNotEmpty()) {
                session.messageQueue.resume()
                session.messageQueue.enqueue(QueuedMessage(id = checkNotNull(plan.followUpId), parts = followUp,
                    freehandBinding = original.queuedFreehandBinding(runtimeGate::currentEpoch)))
            }
            job to checkNotNull(session.compressState.value)
        }
        job.start()
        started
    }

    private fun cliConversationChanged(): Nothing = throw CompressRejectedException(
        CompressErrorCodes.CONVERSATION_CHANGED, context.getString(R.string.chat_page_compress_conversation_changed),
    )

    private suspend fun checkCliPlan(session: ConversationSession, plan: CliCompaction) {
        val current = session.state.value
        if (!plan.matches(current) || boardAgyTarget(plan.input) != plan.target ||
            (!plan.native && !settingsStore.settingsFlow.value.cliHistoryPrompt.enabled)
        ) cliConversationChanged()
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
    suspend fun compressionEstimate(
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
        val conversation = ContextJournal.policy(conversationId).project(sessions[conversationId]?.state?.value ?: return null)
        val settings = settingsStore.settingsFlow.value
        val config = settings.compression.resolvedFor(conversation.compression)
        val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
        val chatModel = settings.findModelById(sessions[conversationId]?.modelOverrideId ?: assistant.chatModelId ?: settings.chatModelId)
            ?.forContextPreview(settings, conversationId)
        val compressionModel = config.modelId?.takeUnless { it == chatModel?.id }?.let { settings.findModelById(it) } ?: chatModel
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
        cliPlan: CliCompaction? = null,
    ): Job {
        val current = ContextJournal.policy(session.id).project(session.state.value)
        if (current.cliSession != null && cliPlan == null) {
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
            cliOperationId = cliPlan?.operationId,
            cliNative = cliPlan?.native == true,
        )
        session.compressSuggestion.value = null
        clearConversationErrors(session.id) { it.solution == ChatErrorSolution.CompressAndRetry }
        // The task holds its own reference: leaving the chat page no longer stops it.
        session.acquire()
        val outcome = java.util.concurrent.atomic.AtomicReference<CompressionOutcome?>(null)
        return appScope.launch(start = CoroutineStart.LAZY) {
            val journal = if (cliPlan == null) ContextJournal.begin(session.id, role = "compression",
                dependencies = snapshot.currentMessages.map { it.id.toString() }) else null
            try {
                withContext(journal ?: kotlin.coroutines.EmptyCoroutineContext) {
                    val result = runCompression(session, snapshot, current, request, origin, startedAt, overflowFailure, modelOverrideId, cliPlan)
                    result.checkpointMessageId?.let { journal?.bind(it.toString()) }
                    outcome.set(result)
                }
            } finally {
                journal?.finish()
            }
        }.also { job ->
            session.compressJob = job
            // Runs even when cancelled before the body started, so state and reference never leak.
            job.invokeOnCompletion { cause ->
                finishCompression(session, job, request, origin, startedAt, outcome.get(), cause, overflowFailure, cliPlan)
            }
        }
    }

    /**
     * 派发排队消息前（锁内）检查用量：「仅提醒」越过触发比例时给出提示，「自动」时先压缩、这条消息留在队列里，
     * 压缩结束后照常派发。返回 true 表示已经开始压缩，这次不派发。
     */
    private fun autoCompressLocked(session: ConversationSession, next: QueuedMessage): Boolean {
        if (session.state.value.cliSession != null) return false
        val conversation = ContextJournal.policy(session.id).project(session.state.value)
        val settings = settingsStore.settingsFlow.value
        val config = settings.compression.resolvedFor(conversation.compression)
        if (config.mode == AutoCompressMode.OFF) {
            session.compressSuggestion.value = null
            return false
        }
        val selected = session.codexTurn?.takeIf { it.id == next.runId.toString() }
        val budget = selected?.let {
            settings.findModelById(Uuid.parse(it.modelUuid))?.let { model ->
                compressionInputBudget(model.copy(contextLength = it.contextLength),
                    settings.getAssistantById(conversation.assistantId)?.maxTokens)
            }
        } ?: inputBudgetFor(conversation, settings, next.modelOverrideId) ?: return false
        val pendingText = next.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        val usage = conversation.contextUsage(pendingText)
        val percent = usagePercent(usage.tokens, budget) ?: return false
        if (percent < config.triggerPercent) {
            session.compressSuggestion.value = null
            session.autoCompressHistoryKey = null
            return false
        }
        val checkpointId = conversation.messageNodes.lastOrNull { it.currentMessage.activeCheckpoint }?.id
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
        val checkpointIndex = conversation.messageNodes.indexOfLast { it.currentMessage.activeCheckpoint }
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

    /** Bare /compact has no user turn: no dice, title, letters, tools, or dummy assistant bubble. */
    private suspend fun compactNativeSession(
        session: ConversationSession,
        plan: CliCompaction,
    ): CompressionOutcome {
        val id = session.id
        val manager = checkNotNull(acpSessionManager)
        val sid = plan.target.cli.acpSessionId ?: cliConversationChanged()
        val host = plan.target.workspaceId
        val started = checkNotNull(session.compressState.value)
        checkCliPlan(session, plan)
        return manager.withCurrentChannel(id, sid) { channel ->
            if (channel.runtime.value.commands.none { it.name == "compact" }) cliConversationChanged()
            val linuxDir = agyLinuxDir(id, checkNotNull(plan.projected.cliSession), host)
            val cursor = withContext(Dispatchers.IO) {
                linuxDir?.let { AgyProfileStore.compactCursor(it, sid) }
            }
            val contextRun = ContextJournal.begin(
                id, role = "compression", source = "agy",
                dependencies = plan.projected.cliHistoryMessages().map { it.id.toString() },
            )
            try {
                val dataDir = linuxDir?.let { AgyProfileStore.cliDataDir(it) }
                AgyTurnRecord(contextRun).withTranscript(dataDir, channel) {
                    val attemptedTool = java.util.concurrent.atomic.AtomicBoolean()
                    val reply = StringBuilder()
                    var compactionId: String? = null
                    var eventStatus: String? = null
                    val timeout = plan.config.chunkTimeoutSeconds ?: me.rerere.rikkihub.data.ai.CompressionConfig.MAX_CHUNK_TIMEOUT_SECONDS
                    val result = withTimeoutOrNull(timeout * 1000L) {
                        channel.prompt(
                            blocks = listOf(cliTextBlock("/compact")),
                            onUpdate = { update ->
                                when ((update["sessionUpdate"] as? JsonPrimitive)?.content) {
                                    "tool_call", "tool_call_update" -> attemptedTool.set(true)
                                    "agent_message_chunk" -> {
                                        val text = ((update["content"] as? JsonObject)?.get("text") as? JsonPrimitive)?.content
                                        if (text != null && reply.length < 512) reply.append(text.take(512))
                                    }
                                    "compaction_update" -> {
                                        val eventId = (update["compactionId"] as? JsonPrimitive)?.content
                                        val status = (update["status"] as? JsonPrimitive)?.content
                                        if (eventId != null && status == "in_progress") compactionId = eventId
                                        if (eventId != null && compactionId == eventId && status != null) eventStatus = status
                                    }
                                }
                            },
                            onPermission = {
                                attemptedTool.set(true)
                                AcpPermissionOutcome.Cancelled
                            },
                        )
                    } ?: throw CompressionTimeoutException(timeout)
                    val usage = result.tokenUsage()
                    if (usage != null) withContext(NonCancellable) {
                        usageRecorder?.recordCliUsage(
                            agentId = plan.target.agent.id,
                            agentName = plan.target.agent.name,
                            modelName = channel.runtime.value.effectiveModelId ?: plan.target.cli.modelId,
                            conversationId = id,
                            usage = usage,
                            source = UsageSource.COMPRESSION,
                            assistantId = plan.original.assistantId,
                        )
                    }
                    if (attemptedTool.get()) throw CompressionToolCallException()
                    if (!result.hasExplicitStopReason || result.stopReason != "end_turn" ||
                        reply.toString().hasAgyExecutorError() || eventStatus in setOf("failed", "cancelled")
                    ) {
                        throw CompressRejectedException(CompressErrorCodes.SUMMARY_INCOMPLETE, context.getString(R.string.cli_compact_incomplete))
                    }
                    // Older agy emits no compaction updates. Only new, matching steps in this session count.
                    val confirmed = eventStatus == "completed" || (cursor != null && linuxDir != null &&
                        withContext(Dispatchers.IO) {
                            withTimeoutOrNull(1_000L) {
                                while (!AgyProfileStore.compactConfirmed(linuxDir, cursor)) kotlinx.coroutines.delay(80)
                                true
                            } == true
                        })
                    checkCliPlan(session, plan)
                    if (confirmed) {
                        val info = channel.runtime.value
                        val model = info.configOptions.firstOrNull { it.category == "model" }?.currentValue ?: info.currentModelId
                        ContextJournal.usage(id, "main", channel.lastPromptUsed, info.contextTokens, model,
                            threshold = channel.agent.compactThreshold(info.contextTokens))
                    }
                    CompressionOutcome(started.copy(
                        status = if (confirmed) CompressStatus.SUCCEEDED else CompressStatus.FAILED,
                        errorCode = if (confirmed) null else CompressErrorCodes.CLI_UNCONFIRMED,
                        errorMessage = if (confirmed) null else context.getString(R.string.cli_compact_unconfirmed),
                        requestCount = 1,
                        totalUsage = usage,
                        finishedAt = System.currentTimeMillis(),
                    ))
                }
            } finally {
                contextRun?.finish()
            }
        }
    }

    private suspend fun summarizeCli(
        session: ConversationSession,
        plan: CliCompaction,
        request: CompressRequest,
    ): CompressionGenerationOutcome {
        checkCliPlan(session, plan)
        val config = plan.config
        val contextRun = ContextJournal.begin(
            session.id, role = "compression", source = "agy",
            dependencies = (listOfNotNull(plan.previous) + plan.range).map { it.currentMessage.id.toString() },
        )
        val generated = try {
            withContext(contextRun ?: kotlin.coroutines.EmptyCoroutineContext) {
                checkNotNull(boardSteward).summarizeWithAgy(
                    plan.input, plan.range, plan.priorSummary, config, config.templateId, "",
                    allowMultiple = plan.allowMultiple,
                ) { calls, completed, total, usage ->
                    session.compressState.update {
                        it?.copy(requestCount = calls, completedChunks = completed, totalChunks = total,
                            chunked = total > 1, cacheBypassed = true, totalUsage = usage)
                    }
                }.also { contextRun?.add("history", "生成的摘要", it.summary, "RikkiHub") }
            }
        } finally {
            contextRun?.finish()
        }
        val carry = planCarriedOriginals(
            conversation = plan.projected,
            keepRecent = request.keepRecent,
            fromOriginal = false,
            mode = config.carryOriginalsMode,
            count = config.carryOriginalsCount,
            includeReplies = config.carryIncludeReplies,
            summaryTokens = config.summaryTokens,
            targetPercent = config.targetPercent,
            precomputedRange = plan.range.withoutLocalCommands(),
        )
        return CompressionGenerationOutcome(
            summary = appendCarriedOriginals(generated.summary, carry.items),
            templateId = config.templateId,
            requestCount = generated.requestCount,
            completedChunks = generated.completedChunks,
            totalChunks = generated.totalChunks,
            chunked = generated.chunked,
            cacheBypassed = true,
            carriedCount = carry.items.size,
            rangeStartNodeId = plan.range.first().id,
            rangeEndNodeId = plan.range.last().id,
            summarizedCount = plan.range.size,
            supersededCheckpointNodeId = plan.previous?.id,
            totalUsage = generated.totalUsage,
        )
    }

    private suspend fun commitCliSummary(
        session: ConversationSession,
        plan: CliCompaction,
        summary: String,
        meta: ContextCheckpointMetadata,
    ): Uuid {
        val originalTokens = plan.range.withoutLocalCommands().sumOf { it.currentMessage.historyBodyEstimatedTokens() } +
            TokenCounter.count(plan.priorSummary.orEmpty())
        if (summary.isBlank() || TokenCounter.count(summary) >= originalTokens ||
            cliPromptOverCap(plan.target.agent, "", listOf(cliTextBlock(summary))) != null
        ) throw CompressRejectedException(CompressErrorCodes.SUMMARY_INCOMPLETE,
            context.getString(R.string.cli_compact_not_smaller))
        val checkpoint = session.withPersistence {
            checkCliPlan(session, plan)
            val current = session.state.value
            val updated = current.insertContextCheckpoint(
                afterNodeId = plan.range.last().id,
                summary = summary,
                meta = meta,
            ) ?: cliConversationChanged()
            persistCliCheckpoint(session, updated)
            updated.messageNodes[current.messageNodes.indexOfFirst { it.id == plan.range.last().id } + 1].currentMessage.id
        }
        acpSessionManager?.closeConversation(session.id)
        revalidateCacheWarm(session.id)
        return checkpoint
    }

    /** Write nodes and the invalidated ACP identity in one CAS, then publish. Never retry on a newer branch. */
    private suspend fun persistCliCheckpoint(session: ConversationSession, updated: Conversation) {
        val candidate = updated.copy(newConversation = false, cliSession = updated.cliSession?.let {
            if (it.agentId == CliAgent.AGY) it.rebuildHistory() else it.reset()
        }, chatSuggestions = emptyList())
        val version = conversationRepo.updateConversation(candidate)
        session.updateState { current ->
            current.copy(
                messageNodes = candidate.messageNodes,
                cliSession = candidate.cliSession,
                newConversation = false,
                chatSuggestions = emptyList(),
                revision = version.revision,
                generation = version.generation,
            )
        }
    }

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
        cliPlan: CliCompaction?,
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
            requestCount = generated?.requestCount ?: session.compressState.value?.requestCount ?: 0,
            completedChunks = generated?.completedChunks ?: session.compressState.value?.completedChunks ?: 0,
            totalChunks = generated?.totalChunks ?: session.compressState.value?.totalChunks ?: 0,
            chunked = generated?.chunked ?: false,
            fromOriginal = request.fromOriginal,
            cacheBypassed = generated?.cacheBypassed ?: false,
            carriedCount = generated?.carriedCount ?: 0,
            createNewConversation = request.createNewConversation,
            targetConversationId = targetConversationId,
            totalUsage = generated?.totalUsage ?: session.compressState.value?.totalUsage,
            cliOperationId = cliPlan?.operationId,
            cliNative = cliPlan?.native == true,
        ), checkpointMessageId)
        return try {
            if (cliPlan?.native == true) return compactNativeSession(session, cliPlan)
            if (cliPlan == null && origin == CompressOrigin.AUTO && overflowFailure == null) {
                val settings = settingsStore.settingsFlow.value
                val owner = settings.getAssistantById(originalConversation.assistantId)
                val workspace = owner?.let { freehandWorkspace(it) }
                if (workspace != null) {
                    val model = checkNotNull(settings.findModelById(modelOverrideId ?: owner.chatModelId ?: settings.chatModelId))
                    val runtime = freehandExecutor(workspace, originalConversation, owner, model)
                    val effective = runtime.project(originalConversation.currentMessages, "bash", readOnly = true)
                    val pending = session.messageQueue.peekNext()?.parts?.filterIsInstance<UIMessagePart.Text>()
                        ?.joinToString("\n") { it.text }.orEmpty()
                    val tokens = effective.sumOf { it.estimatedTokens() } + TokenCounter.count(pending) + originalConversation.fixedContextTokens()
                    val threshold = settings.compression.resolvedFor(originalConversation.compression).triggerPercent
                    if ((usagePercent(tokens, compressionInputBudget(model, owner.maxTokens)) ?: 0) < threshold) {
                        return finished(CompressStatus.CANCELLED)
                    }
                }
            }
            val generated = if (cliPlan != null) summarizeCli(session, cliPlan, request) else summarizeForCompression(
                session = session,
                snapshot = snapshot.withoutProjectHistory(),
                originalConversation = originalConversation.withoutProjectHistory(),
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
                    cliOperationId = cliPlan?.operationId,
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
            currentCoroutineContext().ensureActive()
            val (targetId, checkpointId) = withContext(NonCancellable) {
                if (cliPlan != null) {
                    null to commitCliSummary(session, cliPlan, summary, checkpointMeta)
                } else if (request.createNewConversation) {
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
        cliPlan: CliCompaction?,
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
            cliOperationId = cliPlan?.operationId,
            cliNative = cliPlan?.native == true,
        )
        synchronized(session) {
            check(session.compressJob === job)
            session.rememberCliResult(final)
            if (origin == CompressOrigin.AUTO && final.status != CompressStatus.SUCCEEDED &&
                session.codexTurn?.pinned == true && session.messageQueue.peekNext()?.runId?.toString() == session.codexTurn?.id
            ) {
                session.messageQueue.pause()
                session.autoCompressHistoryKey = null
            }
            if (cliPlan?.followUpId != null && final.status != CompressStatus.SUCCEEDED) {
                session.messageQueue.holdForChoice { it.id == cliPlan.followUpId }
            }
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
    internal fun retryChatRequest(error: ChatError, recovery: ChatRequestRecovery) {
        val id = error.conversationId ?: return
        val session = getOrCreateSession(id)
        synchronized(session) {
            if (errors.value.none { it.id == error.id } || session.getJob()?.isActive == true) return
            requireNotCompressing(session)
            val messages = session.state.value.currentMessages
            val anchor = messages.lastOrNull {
                it.role == MessageRole.USER && !it.isContextCheckpoint &&
                    (error.retryAnchor == null || it.id == error.retryAnchor)
            } ?: return
            val latest = messages.lastOrNull { it.role == MessageRole.USER && !it.isContextCheckpoint }
            if (latest?.id == anchor.id && messages.last().isMidTurnAfterToolExecution()) {
                continueGenerationLocked(session, null, recovery)
            } else {
                val settings = settingsStore.settingsFlow.value
                val owner = settings.getAssistantById(session.state.value.assistantId)
                val model = settings.findModelById(session.modelOverrideId ?: owner?.chatModelId ?: settings.chatModelId)
                regenerateAtMessageLocked(session, anchor, siwcPermit = chatPlanPermit(model), recovery = recovery)
            }
        }
    }

    private fun continueGenerationLocked(
        session: ConversationSession, preparedTurn: PreparedTurn?, recovery: ChatRequestRecovery? = null,
    ) {
        val conversationId = session.id
        val job = launchGenerationJob(conversationId = conversationId, keepAliveInBackground = true) {
            try {
                clearConversationErrors(conversationId)
                withContext(recovery ?: kotlin.coroutines.EmptyCoroutineContext) {
                    handleMessageComplete(
                        conversationId, reusePreparedTurn = preparedTurn, dryRunTurnPreparation = true,
                    )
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

    private val greetingBuilder = GreetingBuilder(tavernRuntime)

    internal suspend fun webScriptSource() = withContext(Dispatchers.IO) {
        context.assets.open("tavern/runtime.js").bufferedReader().use { it.readText() }
    }

    internal suspend fun receivedWebSend(id: Uuid, operation: Uuid): Boolean =
        sessions[id]?.acceptedWebSends?.contains(operation) == true ||
            conversationRepo.operationReceipt("web-send:$id:$operation")?.phase == "APPLIED"

    internal fun leaveScriptVisit(id: Uuid, owner: Uuid, visit: Uuid) {
        val session = sessions[id] ?: return
        if (session.state.value.assistantId != owner) return
        if (session.leftScriptVisits.add(visit)) session.tavernChat?.page?.leave(visit)
    }

    internal fun hasLeftScriptVisit(id: Uuid, owner: Uuid, visit: Uuid): Boolean {
        val session = sessions[id] ?: return true
        return session.state.value.assistantId != owner || visit in session.leftScriptVisits
    }

    internal suspend fun webGenerationResults(
        id: Uuid, owner: Uuid,
    ): me.rerere.rikkihub.data.ai.tavern.TavernScriptEdits? {
        val session = sessions[id] ?: return null
        val results = synchronized(session) {
            val current = session.state.value
            if (current.assistantId != owner) return null
            val slot = "requests-$owner-$id-${current.generation}"
            session.webResults?.takeIf { it.first == slot }?.second ?:
                me.rerere.rikkihub.data.ai.tavern.TavernScriptEdits(context, appScope, slot).also {
                    session.webResults = slot to it
                }
        }
        results.restoring.join()
        return results
    }

    internal fun currentTavernChat(id: Uuid, owner: Uuid): TavernChat? {
        val session = sessions[id] ?: return null
        return session.tavernChat?.takeIf { it.assistantId == owner && session.state.value.assistantId == owner }
    }

    private class WebScriptPanel(val session: ConversationSession, val owner: Uuid) {
        @Volatile var trees: JsonObject? = null
        val requests = mutableSetOf<Job>()
        var expiration: Job? = null
    }

    private val webScriptPanels = mutableMapOf<Uuid, WebScriptPanel>()

    private fun closeWebPanel(key: Uuid, panel: WebScriptPanel) {
        synchronized(webScriptPanels) {
            if (!webScriptPanels.remove(key, panel)) return
            panel.expiration?.cancel()
            panel.requests.toList().forEach { it.cancel() }
            panel.session.release()
        }
    }

    internal suspend fun webScriptAction(
        id: Uuid,
        owner: Uuid,
        panelId: Uuid,
        action: String,
        data: JsonElement,
    ): JsonElement {
        val job = currentCoroutineContext()[Job]!!
        val panel = synchronized(webScriptPanels) {
            val panel = webScriptPanels[panelId] ?: when (action) {
                "snapshot" -> WebScriptPanel(getOrCreateSession(id), owner).also {
                    it.session.acquire()
                    webScriptPanels[panelId] = it
                }
                "close" -> return JsonPrimitive(true)
                else -> error("The script panel has closed")
            }
            check(panel.session.id == id && panel.owner == owner) { "Conversation changed" }
            if (action == "close") {
                closeWebPanel(panelId, panel)
                return JsonPrimitive(true)
            }
            panel.expiration?.cancel()
            panel.expiration = appScope.launch {
                while (true) {
                    delay(90_000)
                    synchronized(webScriptPanels) {
                        if (webScriptPanels[panelId] !== panel) return@launch
                        if (panel.requests.isEmpty()) {
                            closeWebPanel(panelId, panel)
                            return@launch
                        }
                    }
                }
            }
            if (action == "heartbeat") return JsonPrimitive(true)
            panel.requests.add(job)
            panel
        }
        try {
            val session = panel.session
            initializeSession(session, preferredAssistantId = owner)
            check(session.state.value.assistantId == owner) { "Conversation changed" }
            val settings = settingsStore.settingsFlow.value
            val assistant = checkNotNull(settings.getAssistantById(owner))
            check(assistant.tavernMode) { "Tavern mode is off" }
            if (action == "snapshot" || action == "refresh") {
                val runtime = getTavernChat(id, messageView = (data as? JsonObject)?.get("messageView") == JsonPrimitive(true))
                if (runtime == null && action == "refresh") return JsonObject(emptyMap())
                checkNotNull(runtime) { "No script is available" }
                val initial = runtime.page.call("mirror")
                val current = session.state.value
                val live = settingsStore.settingsFlow.value
                val input = TavernScriptInput(runtime.current(checkNotNull(live.getAssistantById(owner))),
                    live, activeCharacterOf(current, live), current)
                panel.trees = input.trees
                return JsonObject(input.snapshot() + ("mirror" to initial))
            }
            val runtime = checkNotNull(session.tavernChat?.takeIf { it.assistantId == owner })
            currentCoroutineContext().ensureActive()
            if (action == "history") {
                val current = session.state.value
                val card = if (current.characterId == null) null else activeCharacterOf(current, settings)
                val input = TavernScriptInput(assistant, settings, card, current)
                val changed = panel.trees != input.trees
                if (changed) runtime.sync(input)
                val state = runtime.page.call("snapshot") as JsonObject
                return buildJsonObject {
                    for ((key, value) in state) put(key, value)
                    put("chat", input.chat(current.currentMessages))
                    if (changed) {
                        val mirror = runtime.page.call("mirror")
                        put("scripts", JsonObject(input.scriptSnapshot() + ("mirror" to mirror)))
                        panel.trees = input.trees
                    }
                }
            }
            if (action == "generate" && data is JsonObject && data["requestId"] != null) {
                return runtime.startWebGeneration(panelId, data)
            }
            return if (action == "save") {
                runtime.saveState(data as JsonObject)
                runtime.page.call("rebase", data)
                JsonPrimitive(true)
            } else runtime.action(action, data).also { result ->
                if (action == "rows" || action == "append") runtime.page.call("change", buildJsonObject { put("chat", result) })
            }
        } catch (error: Throwable) {
            if (action == "snapshot") {
                synchronized(webScriptPanels) { panel.requests.remove(job) }
                closeWebPanel(panelId, panel)
            }
            throw error
        } finally {
            synchronized(webScriptPanels) { panel.requests.remove(job) }
        }
    }

    internal suspend fun getTavernChat(id: Uuid, messageView: Boolean = false): TavernChat? {
        val session = getOrCreateSession(id)
        val conversation = session.state.value
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(conversation.assistantId) ?: return null
        val hasSources = assistant.tavernScriptsEnabled && assistant.promptPreset.helperScripts.isNotEmpty() ||
            settings.tavern.globalScripts.isNotEmpty() || settings.tavern.scriptSources.isNotEmpty()
        val input = if (assistant.tavernMode && (hasSources || messageView)) {
            TavernScriptInput(assistant, settings, activeCharacterOf(conversation, settings), conversation)
        } else null
        val allowView = messageView && (assistant.tavernScriptsEnabled || "character:${conversation.characterId}" in settings.tavern.scriptSources ||
            input?.books?.any { "worldbook:${it.id}" in settings.tavern.scriptSources } == true)
        if (input == null || input.activeScripts.isEmpty() && !allowView) {
            synchronized(session) {
                session.tavernChat?.close()
                session.tavernChat = null
            }
            return null
        }
        val runtime = synchronized(session) {
            if (session.tavernChat?.assistantId != assistant.id || session.tavernChat?.page?.closed == true) {
                session.tavernChat?.close()
                session.tavernChat = null
            }
            session.tavernChat ?: TavernChat(context, appScope, this, session, settingsStore, generationLoop, assistant.id, characterRepository, providerManager)
                .also { session.tavernChat = it }
        }
        try {
            runtime.sync(input)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            runtime.page.problem.value = error.message
            addError(error, id, affectsReply = false)
            return null
        }
        return runtime
    }

    internal suspend fun applyTavernChanges(id: Uuid, changes: kotlinx.serialization.json.JsonArray, page: TavernScriptPage, token: String?) {
        val removed = mutableSetOf<Uuid>()
        var deletion: Pair<Conversation, Conversation>? = null
        val retire = if (changes.any { (it as? JsonObject)?.get("delete") == JsonPrimitive(true) }) work?.beforeMessageDeletion(id) else null
        persistConversationUpdate(id, invalidateOverflow = true, deletedMessageIds = removed) { current ->
            page.requireCurrent(token)
            val next = current.withScriptChanges(changes, removed)
            if (removed.isNotEmpty()) deletion = current to next
            next
        }
        deletion?.let { (before, after) ->
            rememberDeletion(before, after, removed)
            retire?.invoke()
        }
    }

    internal suspend fun appendTavernMessages(
        id: Uuid,
        messages: List<UIMessage>,
        fields: List<JsonObject>,
        before: Uuid?,
        page: TavernScriptPage,
        token: String?,
    ) {
        persistConversationUpdate(id, invalidateOverflow = true) { current ->
            page.requireCurrent(token)
            val target = before?.let { key -> current.messageNodes.indexOfFirst { it.id == key } } ?: current.messageNodes.size
            check(target >= 0) { "The insertion point was removed" }
            val additions = messages.map { MessageNode.of(it) }
            val nodes = current.messageNodes.toMutableList().apply { addAll(target, additions) }
            val changes = additions.mapIndexed { index, node ->
                buildJsonObject {
                    put("node", node.id.toString())
                    put("ids", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(node.currentMessage.id.toString()))))
                    for (field in listOf("name", "role", "is_hidden")) fields[index][field]?.let { put(field, it) }
                }
            }
            current.copy(messageNodes = nodes).withScriptChanges(kotlinx.serialization.json.JsonArray(changes), mutableSetOf())
        }
    }

    internal fun continueTavern(id: Uuid, continueReply: Boolean, page: TavernScriptPage, token: String?) {
        val session = getOrCreateSession(id)
        synchronized(session) {
            page.requireCurrent(token)
            val running = session.getJob()
            if (running?.isActive == true) {
                // A manual /continue and a timer can both target the same live
                // continuation. Keep the original job and its stop control.
                if (continueReply && session.tavernContinuation === running && session.tavernChat?.page === page) return
                error("Reply still in progress")
            }
            val job = launchGenerationJob(conversationId = id, keepAliveInBackground = true, scriptVisit = page.visitFor(token)) {
                try {
                    page.requireCurrent(token)
                    handleMessageComplete(id, generationType = if (continueReply) GenerationType.CONTINUE else GenerationType.NORMAL)
                    _generationDoneFlow.emit(id)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    addError(error, id)
                }
            }
            if (continueReply) session.tavernContinuation = job
            session.setJob(job)
        }
    }

    /** 会话绑定的角色（连同这一刻生效的角色书、卡内正则是否放行）；没绑或角色已删除返回 null。 */
    private suspend fun activeCharacterOf(conversation: Conversation, settings: Settings): ActiveCharacter? =
        characterRepository?.let { ActiveCharacter.resolve(it, settings, conversation.characterId) }

    /**
     * 回合准备：世界书扫描与激活、预设文本里的宏求值（一次，之后冻结）。结果里的变量与计时状态写回会话和设置；
     * 预演（[dryRun]）不写。
     */
    internal suspend fun prepareTurn(
        conversation: Conversation,
        assistant: Assistant,
        model: Model,
        messages: List<UIMessage>,
        generationType: GenerationType,
        dryRun: Boolean = false,
        commit: Boolean = !dryRun,
        preparedSettings: Settings? = null,
        freehandMode: Boolean = false,
    ): PreparedTurn {
        val settings = preparedSettings ?: settingsStore.settingsFlow.first()
        val character = if (freehandMode) null else activeCharacterOf(conversation, settings)
        val turn = turnPreparation.prepare(
            TurnRequest(
                assistant = assistant,
                settings = settings,
                model = model,
                conversationId = conversation.id,
                metadata = conversation.tavernMetadata,
                collectSources = preparedSettings != null || ContextJournal.enabled(conversation.id),
                freehandMode = freehandMode,
                variableOverrides = ContextJournal.policy(conversation.id).variables.takeUnless {
                    conversation.cliSession?.agentId?.let { it != CliAgent.AGY } == true
                },
                conversationLibraryEntryIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                customSystemPrompt = conversation.customSystemPrompt,
                messages = messages.withoutOldProjectCalls().afterContextClear(),
                generationType = generationType,
                dryRun = dryRun,
                userName = RikkihubMacros.userName(settings),
                charName = RikkihubMacros.charName(assistant, character),
                character = character,
                ownMacros = RikkihubMacros.resolvers(context, settings, model, assistant),
            )
        )
        if (commit) commitTurn(conversation, turn)
        return turn
    }

    private suspend fun commitTurn(conversation: Conversation, turn: PreparedTurn) {
        val newMetadata = turn.newConversationState().toMetadata()
        if (newMetadata != conversation.tavernMetadata) {
            updateConversationState(conversation.id) { it.copy(tavernMetadata = newMetadata) }
        }
        if (turn.globalVariablesChanged) {
            val updated = turn.newGlobalVariables()
            settingsStore.update { it.copy(tavern = it.tavern.copy(globalVariables = updated)) }
        }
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
        val assistant = ContextJournal.policy(snapshot.id).assistant(conversationAssistant ?: settings.getCurrentAssistant().copy(workspaceId = null))
        val config = settings.compression.resolvedFor(snapshot.compression)
        val chatModel = (modelOverrideId?.let { requireOverrideModel(settings, it) }
            ?: settings.findModelById(assistant.chatModelId ?: settings.chatModelId))?.forContextPreview(settings, snapshot.id)
        // 另选的压缩模型不再和对话共用请求前缀（命中不了缓存），被删掉时回到对话模型
        val model = config.modelId?.takeUnless { it == chatModel?.id }?.let { settings.findModelById(it) }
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
        val checkpointIndex = snapshot.messageNodes.indexOfLast { it.currentMessage.activeCheckpoint }
        val previousCheckpointNode = snapshot.messageNodes.getOrNull(checkpointIndex)
        val previousSummaryNode = if (request.fromOriginal) {
            null
        } else {
            previousCheckpointNode?.currentMessage?.takeUnless { it.isClearContextCheckpoint }
        }
        val previousSummaryText = previousSummaryNode?.toText().orEmpty()
        val freehand = freehandWorkspace(assistant)
        val materials = if (freehand != null && !request.fromOriginal && chatModel != null) {
            val runtime = freehandExecutor(freehand, originalConversation, assistant, chatModel)
            runtime.project(snapshot.currentMessages, "bash", readOnly = true)
                .filterNot { it.isContextCheckpoint }
                .mapIndexedNotNull { index, message -> serializeMessageForChunking(index, message, request.inTurnContinuation) }
        } else serializeForChunkedCompression(range, includeToolMedia = request.inTurnContinuation)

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
                model = if (freehand == null) model else model.copy(tools = emptySet()),
                assistant = assistant,
                conversationId = snapshot.id,
                materials = materials,
                initialPreviousSummary = previousSummaryText,
                inputBudgetTokens = budgetTokens,
                summaryTokens = summaryTokens,
                maxRequests = maxRequests,
                timeoutSeconds = config.chunkTimeoutSeconds,
                initialMaxSegmentTokens = initialMaxSegmentTokens,
                cliEffort = when {
                    config.modelId == model.id -> config.cliEffort
                    modelOverrideId == model.id -> session.activeMessageRun?.cliEffort ?: session.overrideEffort
                    else -> settings.chatEffort(assistant)
                },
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
        if (model.findProvider(settings.providers) is ProviderSetting.AntigravityCli) {
            runResult = runStandalone(minOf(compressionBudget ?: 32_000, 32_000), config.maxChunkRequests)
            cacheBypassed = true
        } else if (freehand != null || request.fromOriginal || (request.inTurnContinuation && !separateModel && !range.hasNonTextMediaInRange())) {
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
                        memories = memoriesFor(assistant).projectMemory(ContextJournal.policy(snapshot.id), assistant.memoryId),
                        toolSnapshotProvider = toolSnapshotProviderFor(
                            conversationId = snapshot.id,
                            requestAssistant = assistant,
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
            } else compressionCommitError(snapshot, ContextJournal.policy(session.id).project(current), busy, requireTailAnchor)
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
            val checkpointId = compressed.messageNodes[current.messageNodes.indexOfFirst { it.id == snapshot.messageNodes.last().id } + 1].currentMessage.id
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
            val latest = ContextJournal.policy(session.id).project(session.state.value)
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
        codex?.sessions?.inherit(current.id.toString(), newConversation.id.toString())
        saveConversation(newConversation.id, newConversation)
        memoryConsolidationScheduler.onConversationForked(newConversation)
        return newConversation
    }

    private suspend fun loadConversationReadOnly(conversationId: Uuid): Conversation? {
        sessions[conversationId]?.takeIf { it.isInitialized }?.state?.value?.let { return it }
        return conversationRepo.getConversationById(conversationId, seedBaseline = false)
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
            if (current.cliSession != null && current.cliSession.agentId != CliAgent.AGY) {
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
                    val prevCpIdx = latest.messageNodes.indexOfLast { it.currentMessage.activeCheckpoint }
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
                    val next = latest.appendClearContextCheckpoint(meta).copy(chatSuggestions = emptyList())
                    if (latest.cliSession?.agentId == CliAgent.AGY) next else session.replaceConversation(next)
                }
                if (updated.cliSession?.agentId == CliAgent.AGY) {
                    withContext(NonCancellable) {
                        persistCliCheckpoint(session, updated)
                        acpSessionManager?.closeConversation(conversationId)
                    }
                } else persistConversationSnapshot(updated)
                if (updated.cliSession == null) withContext(Dispatchers.IO) {
                    FreehandTranscriptStore.clear(context.noBackupFilesDir, conversationId.toString())
                }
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
                val remaining = if (!cascadeLater && latest.cliSession?.agentId == CliAgent.AGY) {
                    latest.markDependentSummaries(latest.messageNodes.indexOfFirst { it.id == checkpointNodeId })
                        .messageNodes.filterNot { it.id == checkpointNodeId }
                } else nextNodes
                val candidate = latest.copy(messageNodes = remaining, chatSuggestions = emptyList())
                (if (latest.cliSession?.agentId == CliAgent.AGY) candidate else session.replaceConversation(candidate)) to removedIds
            }
            if (updated.cliSession?.agentId == CliAgent.AGY) {
                withContext(NonCancellable) {
                    persistCliCheckpoint(session, updated)
                    acpSessionManager?.closeConversation(conversationId)
                }
            } else persistConversationSnapshot(updated)
            revalidateCacheWarm(conversationId)
            removedIds
        }
    }

    internal suspend fun inspectContext(
        conversationId: Uuid,
        role: String = "main",
        draftParts: List<UIMessagePart> = emptyList(),
    ): ContextPreview = withContext(Dispatchers.Default) {
        if (role == "companion") return@withContext requireNotNull(boardSteward).inspectContext(conversationId, draftParts)
        if (role.startsWith("expert:")) return@withContext requireNotNull(boardSteward).inspectExpert(conversationId, role)
        require(role == "main")
        val base = loadConversationReadOnly(conversationId) ?: throw NotFoundException("Conversation not found")
        val settings = settingsStore.settingsFlow.first()
        val policy = ContextJournal.policy(conversationId)
        val assistant = policy.assistant(requireNotNull(settings.getAssistantById(base.assistantId)))
        val conversation = policy.project(base)
        val cli = base.cliSession
        require(cli == null || cli.agentId == CliAgent.AGY)
        val override = sessions[conversationId]?.modelOverrideId.takeIf { cli == null }
        val model = cli?.let { cliVirtualModel(it) } ?: requireNotNull(settings.findModelById(override ?: assistant.chatModelId ?: settings.chatModelId))
            .forContextPreview(settings, conversationId)
        val historyStamp = if (cli != null && !cli.isFreehandAgy && settings.cliHistoryPrompt.enabled) {
            withContext(Dispatchers.IO) { acpSessionManager?.history?.previewStamp(conversationId) }
        } else null
        val before = when {
            cli == null -> conversation.currentMessages
            else -> conversation.cliHistoryMessages()
        }
        val freehand = if (cli != null) null else freehandWorkspace(assistant)?.let {
            freehandExecutor(it, base, assistant, model)
        }
        var memory: FreehandMemorySummary? = null
        val draft = draftParts.takeUnless { it.isEmptyInputMessage() }
        val freehandMode = freehand != null || cli?.isFreehandAgy == true
        val character = if (!freehandMode) activeCharacterOf(base, settings) else null
        val sent = draft?.let {
            if (freehandMode) return@let ProcessedInput(DiceRecord.strip(it), null, null)
            tavernInput.processSend(
                parts = it, assistant = assistant, settings = settings, model = model,
                conversationId = conversationId, metadata = base.tavernMetadata,
                variableOverrides = policy.variables,
                history = conversation.currentMessages.afterContextClear(), ownMacros = RikkihubMacros.resolvers(context, settings, model, assistant),
                character = character, dice = DiceRecord.selected(assistant, settings, base.diceIds),
            )
        }
        val message = sent?.let {
            val letters = boardSteward?.lettersFor(base, dryRun = true)
            val parts = if (cli == null && !freehandMode) attachFirstMessageFileSnapshot(it.parts, base, assistant) else it.parts
            UIMessage(role = MessageRole.USER, parts = StewardRecord.attach(parts, letters))
        }
        val input = if (message == null) before else before + message
        val all = if (cli != null) input.limitContext(assistant.contextMessageLimit) else input
        val preparedSettings = sent?.globalVariables?.let { settings.copy(tavern = settings.tavern.copy(globalVariables = it)) } ?: settings
        val turn = prepareTurn(
            conversation.copy(tavernMetadata = sent?.metadata ?: conversation.tavernMetadata), assistant, model, all,
            GenerationType.NORMAL, commit = false, preparedSettings = preparedSettings, freehandMode = freehandMode,
        )
        val boundWorkspace = assistant.workspaceId?.let { workspaceRepository.getById(it.toString()) }
        val workspaceId = boundWorkspace?.id
        val workspaceName = boundWorkspace?.name.orEmpty()
        val characterId = base.characterId?.toString()
        val sections = mutableListOf<ContextSection>()
        val tools = linkedSetOf<String>()
        var rebuild = false
        val contributing = hashSetOf<String>()
        val checkpointCutIds = checkpointCoveredMessageIds(input)
        val limitedIds = input.limitContext(assistant.contextMessageLimit).mapTo(hashSetOf()) { it.id.toString() }
        var freehandRetainedIds: Set<String>? = null
        fun addMessage(msg: UIMessage, source: String, segments: List<ContextSegment> = emptyList()) {
            val id = msg.id.toString().takeIf { !msg.isSynthetic && msg.id != message?.id }
            if (id != null) contributing.add(id)
            val text = msg.inspectionText()
            val kind = when {
                msg.id == message?.id -> "draft"
                msg.isContextCheckpoint -> "checkpoint"
                msg.isSynthetic -> "prompt"
                else -> "history"
            }
            sections += ContextSection(kind, msg.role.name, text, source, id, msg.estimatedTokens(), segments = segments)
        }
        if (cli != null) {
            val preview = previewAgy(conversationId, turn)?.first
            if (preview != null) {
                rebuild = preview.runtimeAlignment.configSyncStatus in setOf("REBUILD_REQUIRED", "NO_SESSION")
                sections += mergeAgyStableSections(
                    stableSections = preview.stableSections,
                    freehand = freehandMode,
                    assistantId = assistant.id.toString(),
                    characterId = characterId,
                    workspaceId = workspaceId,
                    workspaceName = workspaceName,
                    libraryIdentifiers = turn.libraryIdentifiers,
                    systemPromptText = preview.systemPromptText,
                )
                if (preview.postOverrideText.isNotBlank()) sections += ContextSection(
                    "prompt", "systemPrompt.append", preview.postOverrideText, "ACP",
                    tokens = TokenCounter.count(preview.postOverrideText), delivery = "SYSTEM_PROMPT_APPEND", origin = "cli",
                )
                if (preview.sessionStartText.isNotBlank()) sections += ContextSection(
                    "prompt", "SessionStart", preview.sessionStartText, "AGY",
                    tokens = TokenCounter.count(preview.sessionStartText), delivery = "SESSION_START", origin = "cli",
                )
                tools.addAll(preview.bridgedMcpTools)
                if (preview.effectiveMode == AgyProfileMode.FREEHAND || preview.effectiveMode == AgyProfileMode.NATIVE_ALIGNED ||
                    preview.effectiveMode == AgyProfileMode.WORKSPACE_AGENT && cli.replaceWorkspaceAgentBody
                ) tools.addAll(preview.allowedBuiltinTools.map { "agy:$it" })
                if (preview.allowedBuiltinTools.isNotEmpty()) {
                    sections += ContextSection("tools", "AGY", preview.allowedBuiltinTools.joinToString("\n"), "CLI")
                }
                val skipped = preview.runtimeAlignment.worldInfoDedupSkippedCount
                if (skipped > 0) sections += ContextSection("world_info", "World Info", skipped.toString(), "AGY", omitted = "duplicate")
            } else {
                sections += ContextSection("error", "Antigravity CLI", "", omitted = "unavailable")
            }
            val visible = !freehandMode && companionVisible(conversation, assistant)
            // A live CLI owns the retained history. A file mounted for a rebuild does not prove it was read.
            val history = conversation.messageNodes.withoutLocalCommands().mapTo(hashSetOf()) { it.currentMessage.id }
            all.filter { it.id in history }.forEach { prior ->
                val id = prior.id.toString()
                contributing += id
                sections += ContextSection("history", prior.role.name, prior.inspectionText(), "AGY", id,
                    omitted = "retained".takeUnless { cli.awaitingHistory(prior) }, delivery = "ACP".takeIf { cli.awaitingHistory(prior) })
            }
            preview?.dynamicSections?.forEach { block ->
                sections += agyDynamicSectionToContext(block, assistant.id.toString(), workspaceId, workspaceName)
            }
            if (!freehandMode) DiceRecord.systemBlocks(all).forEach { sections += ContextSection("dice", "Dice", it, "RikkiHub") }
            if (message != null) addMessage(if (freehandMode) StewardRecord.withUserBlock(message) else cliUserBlocks(message, visible), "ACP")
        } else {
            val initial = toolSnapshotProviderFor(
                conversationId, assistant.id, assistant.workspaceId, model, override,
                settings.promptTexts(assistant), settings.promptTexts(null), assistant, preview = base,
            )()
            val snapshot = initial.withSafeProviderRenamesAndFilter(model, settings, policy)
            if (freehand != null) {
                val name = snapshot.freehandWireName()
                val history = freehand.project(all, name, readOnly = true)
                freehandRetainedIds = history.mapTo(hashSetOf()) { it.id.toString() }
                memory = freehand.store.summary(all.limitContext(assistant.contextMessageLimit), history)
                val freehandPrompt = freehand.prompt(name, snapshot.tools)
                val freehandSegments = if (freehandPrompt.isNotBlank()) listOf(
                    ContextSegment("freehand_guide", "", freehandPrompt.trim(), "Freehand", workspaceId?.let { "workspace/$it" }),
                ) else emptyList()
                val builtMessages = buildSegmentedTurnMessages(
                    turn = turn,
                    history = history,
                    rikkihubContext = freehandPrompt,
                    rikkihubSegments = freehandSegments,
                    assistant = assistant,
                    customSystemPrompt = conversation.customSystemPrompt,
                    characterId = characterId,
                    workspaceId = workspaceId,
                )
                for (item in builtMessages) {
                    val segs = if (item.segments.isNotEmpty()) item.segments else freehandMessageSegments(item.message, policy)
                    addMessage(item.message, if (item.message.isSynthetic) "Freehand" else item.message.role.name, segs)
                }
                if (name == null || ModelAbility.TOOL !in model.abilities) {
                    sections += ContextSection("error", "Freehand", context.getString(R.string.ctx_freehand_bash_unavailable), omitted = "unavailable")
                }
            } else {
                model.providerToolPreview(context)?.let { sections += it }
                val ctx = TransformerContext(
                    context = context, model = model, assistant = assistant, settings = settings,
                    workspaceCwd = conversation.workspaceCwd, exposeUpload = boundWorkspace?.exposeUpload != false,
                    workspaceCwdScoped = conversation.workspaceCwdScoped,
                    workspaceCapabilities = snapshot.workspaceCapabilities, turn = turn,
                )
                val boardDelivery = if (me.rerere.rikkihub.data.projects.PROJECT_BOARD in snapshot.collaborationIdentities) {
                    snapshot.projectAccess?.delivery()
                } else null
                val (ownRaw, ownSegments) = buildRequestPromptParts(
                    assistant = assistant,
                    memories = memoriesFor(assistant).projectMemory(policy, assistant.memoryId),
                    settings = settings,
                    snapshot = snapshot,
                    model = model,
                    messages = all,
                    boardDeliveryText = boardDelivery?.text,
                )
                val visible = companionVisible(conversation, assistant)
                val assembled = assembleStandardApiPreview(
                    ctx = ctx,
                    turn = turn,
                    allMessages = all,
                    ownText = ownRaw.removePrefix("\n"),
                    ownSegments = ownSegments,
                    assistant = assistant,
                    customSystemPrompt = conversation.customSystemPrompt,
                    characterId = characterId,
                    workspaceId = workspaceId,
                    workspaceName = workspaceName,
                    policy = policy,
                    uploadDir = filesManager.uploadDir(),
                    templateTransformer = templateTransformer,
                    workspaceReminderTransformer = workspaceReminderTransformer,
                    companionVisible = visible,
                )
                for (item in assembled) addMessage(item.message, if (item.message.isSynthetic) "RikkiHub" else item.message.role.name, item.segments)
            }
            val servers = if (freehand == null) settings.offeredMcpTools(assistant).byWireName() else emptyMap()
            for (tool in snapshot.tools) {
                tools += tool.name
                val schema = tool.parameters()?.let { kotlinx.serialization.json.Json.encodeToString(InputSchema.serializer(), it) }
                val text = listOfNotNull(tool.description, schema).joinToString("\n")
                val origin = servers[tool.name]?.accessLabel(context)
                sections += ContextSection("tools", tool.name, text, origin ?: snapshot.toolCategories[tool.name]?.name ?: "API",
                    tokens = TokenCounter.count(text))
            }
        }
        tools += policy.disabledTools
        for (node in base.messageNodes) {
            val msg = node.currentMessage
            val id = msg.id.toString()
            if (id in contributing || msg.isClearContextCheckpoint) continue
            val reason = classifyOmittedHistoryReason(
                message = msg,
                base = base,
                policy = policy,
                projectedMessages = before,
                checkpointCutIds = checkpointCutIds,
                limitedIds = limitedIds,
                freehandRetainedIds = freehandRetainedIds,
                isCli = cli != null,
            )
            sections += ContextSection("history", msg.role.name, msg.inspectionText(), msg.role.name, id, omitted = reason)
        }
        val omissions = sections.associate { it.messageId to it.omitted }
        for (msg in base.currentMessages) sections += msg.toolSections(policy, omissions[msg.id.toString()])
        for (id in policy.excluded) {
            val old = base.currentMessages.firstOrNull { it.id.toString() == id } ?: continue
            val text = old.toRawText().trim()
            if (text.length < 6) continue
            val quote = text.take(64)
            for (later in base.currentMessages.dropWhile { it.id != old.id }.drop(1)) {
                if (later.id.toString() in contributing && quote in later.toRawText()) {
                    sections += ContextSection("history", later.role.name, quote, id, later.id.toString(), omitted = "reference")
                }
            }
        }
        for (item in turn.contextSources()) sections += item
        DiceRecord.of(message?.parts.orEmpty()).orEmpty().forEach { die ->
            sections += ContextSection("variables", die.name, "${die.roll} → ${die.value}\n${die.text}", "Dice")
        }
        val meter = contextMeter(base, settings, assistant, model).withEstimatedFallback(sections, cli != null)
        val local = cli != null && draft?.filterIsInstance<UIMessagePart.Text>()?.firstOrNull()?.text?.let {
            CliInput.parse(it) != CliInput.Prompt || CliInput.slashName(it) == "compact"
        } == true
        val config = settings.compression.resolvedFor(base.compression)
        val willCompress = cli == null && config.mode == AutoCompressMode.AUTO &&
            (usagePercent(conversation.contextUsage(draftParts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }).tokens,
                compressionInputBudget(model, assistant.maxTokens)) ?: 0) >= config.triggerPercent
        val token = if (sent != null && message != null && !local && !willCompress &&
            sessions[conversationId]?.isGenerating != true && !base.hasPendingApproval
        ) {
            val key = Uuid.random().toString()
            val ticket = PreviewTicket(base, settings, policy, draftParts, sent, turn, message, override, specialistRevision.get(), historyStamp)
            synchronized(previews) {
                if (previews.size >= 4) previews.remove(previews.keys.first())
                previews[key] = ticket
            }
            appScope.launch {
                delay(300_000)
                synchronized(previews) { previews.remove(key) }
            }
            key
        } else null
        val linked = sections.map { section ->
            val origin = when {
                section.origin != null || section.messageId != null || section.kind == "draft" -> null
                section.segments.size == 1 && section.segments.single().origin != null -> section.segments.single().origin
                section.source == "memory" -> "memory/${assistant.id}"
                section.source == "skills" -> "skills"
                section.source == "bridged_tools" || section.kind == "tools" -> "tools"
                section.source.startsWith("character") && base.characterId != null -> "character/${base.characterId}"
                section.kind == "dice" || section.source == "Dice" -> "dice"
                section.source.removePrefix("preset:") in turn.libraryIdentifiers -> "library"
                section.delivery in setOf("SYSTEM_PROMPT_APPEND", "SESSION_START", "WORKSPACE_AGENT_FILE") -> "cli"
                section.kind in setOf("prompt", "template", "variables") -> "assistant/${assistant.id}"
                else -> null
            }
            (if (origin != null) section.copy(origin = origin) else section).withSanitizedOrigins()
        }
        ContextPreview(role, meter, policy.selectedExclusions(base), linked, tools.toList(), token, cli != null, rebuild, memory,
            scriptChanges = if (assistant.tavernMode && cli == null) currentTavernChat(conversationId, assistant.id)?.page?.lastScriptChanges else null)
    }

    internal suspend fun getFreehandMemorySummary(conversationId: Uuid): FreehandMemorySummary =
        freehandMemory(conversationId)

    internal suspend fun undoFreehandMemory(conversationId: Uuid) =
        freehandMemory(conversationId) { store, history -> store.undo(history) }

    internal suspend fun restoreFreehandOriginalMemory(conversationId: Uuid) =
        freehandMemory(conversationId) { store, _ -> store.restore() }

    private suspend fun freehandMemory(
        id: Uuid, update: ((FreehandTranscriptStore, List<UIMessage>) -> Unit)? = null,
    ): FreehandMemorySummary = withContext(Dispatchers.IO) {
        val base = loadConversationReadOnly(id) ?: throw NotFoundException("Conversation not found")
        val settings = settingsStore.settingsFlow.first()
        val policy = ContextJournal.policy(id)
        val assistant = policy.assistant(checkNotNull(settings.getAssistantById(base.assistantId)))
        val workspace = checkNotNull(freehandWorkspace(assistant)) { "当前会话未使用 Freehand。" }
        check(base.cliSession == null) { "仅原生 API 聊天支持整理工作稿。" }
        val model = checkNotNull(settings.findModelById(sessions[id]?.modelOverrideId ?: assistant.chatModelId ?: settings.chatModelId))
        val runtime = freehandExecutor(workspace, base, assistant, model)
        val store = runtime.store
        val history = policy.project(base).currentMessages.limitContext(assistant.contextMessageLimit)
        if (update != null) {
            check(sessions[id]?.isGenerating != true && !base.hasPendingApproval) { "请先停止生成或完成审批。" }
            update(store, history)
            synchronized(previews) { previews.entries.removeAll { it.value.conversation.id == id } }
        }
        val snapshot = toolSnapshotProviderFor(id, assistant.id, assistant.workspaceId, model, sessions[id]?.modelOverrideId,
            settings.promptTexts(assistant), settings.promptTexts(null), assistant, preview = base)()
            .withSafeProviderRenamesAndFilter(model, settings, policy)
        val name = snapshot.freehandWireName()
        store.summary(history, runtime.project(history, name, readOnly = true))
    }

    internal suspend fun editContext(conversationId: Uuid, edit: ContextEdit) = withConversationSession(conversationId) { session ->
        initializeSession(session)
        val roles = edit.alsoApplyTo + edit.role
        require(roles.all { it == "main" || it == "companion" || it.startsWith("expert:") && Uuid.parseOrNull(it.substringAfter(':')) != null })
        require(edit.policy.compressionHint?.let { it > 0 } != false)
        val base = session.state.value
        val engine = boardSteward
        suspend fun applyEdit() {
            val originalPolicy = ContextJournal.policy(conversationId, edit.role)
            require(originalPolicy == edit.previous || edit.role == "main" &&
                originalPolicy.selectedExclusions(base) == edit.previous)
            val companion = if ("companion" in roles && engine != null) {
                engine.virtualConversation(conversationId, base.assistantId, engine.observeMessages(conversationId).first())
            } else null
            session.withPersistence {
                synchronized(session) {
                    requireIdle(session, conversationId)
                    requireNotAlreadyCompressing(session)
                    require(base == session.state.value)
                }
                val changed = edit.previous.copy(compressionHint = edit.policy.compressionHint) != edit.policy ||
                    edit.selectedTemporaryKey != null && edit.alsoApplyTo.isNotEmpty()
                if (changed && "main" in roles) {
                    stopCacheWarm(conversationId, "Context changed")
                    invalidateOverflowRetryLocked(session, resetQuota = true)
                    if (base.cliSession != null && (base.cliSession.agentId == CliAgent.AGY || edit.previous.temporary != edit.policy.temporary)) {
                        acpSessionManager?.closeConversation(conversationId)
                        if (base.newConversation && base.revision == 0L && conversationRepo.currentVersion(base.id) == null) {
                            session.updateState { chat ->
                                chat.copy(cliSession = chat.cliSession?.let {
                                    if (it.agentId == CliAgent.AGY) it.rebuildHistory() else it.reset()
                                })
                            }
                        } else persistCliCheckpoint(session, base)
                    }
                }
                ContextJournal.updatePolicies(conversationId, edit.copy(previous = originalPolicy), base, companion)
                if (changed && "main" in roles && base.cliSession == null) withContext(Dispatchers.IO) {
                    FreehandTranscriptStore.clear(context.noBackupFilesDir, conversationId.toString())
                }
            }
        }
        if (engine != null && roles.any { it != "main" }) engine.changeContext(conversationId, ::applyEdit)
        else applyEdit()
    }

    /** 计算当前会话（及可选草稿输入）的上下文分项构成。预演酒馆回合时严格只读（`dryRun = true`）。 */
    suspend fun contextUsageBreakdown(
        conversationId: Uuid,
        draftParts: List<UIMessagePart> = emptyList(),
    ): ContextUsageBreakdown = withContext(Dispatchers.Default) {
        val policy = ContextJournal.policy(conversationId)
        val base = loadConversationReadOnly(conversationId) ?: throw NotFoundException("Conversation not found")
        val conversation = policy.project(base)
        val settings = settingsStore.settingsFlow.first()
        val conversationAssistant = settings.getAssistantById(base.assistantId)
        val assistant = policy.assistant(conversationAssistant ?: settings.getCurrentAssistant().copy(workspaceId = null))
        val override = sessions[conversationId]?.modelOverrideId.takeIf { base.cliSession == null }
        val model = settings.findModelById(override ?: assistant.chatModelId ?: settings.chatModelId)
            ?.forContextPreview(settings, conversationId)
        val freehand = if (base.cliSession != null || model == null) null else freehandWorkspace(assistant)?.let {
            freehandExecutor(it, base, assistant, model)
        }
        val workspace = conversationAssistant?.workspaceId?.toString()?.let { workspaceRepository.getById(it) }
        val snapshot = if (model == null) null else runCatching {
            val initial = if (conversationAssistant != null) {
                toolSnapshotProviderFor(
                    conversationId, assistant.id, assistant.workspaceId, model, override,
                    settings.promptTexts(assistant), settings.promptTexts(null), assistant, preview = base,
                )()
            } else {
                chatToolFactory.createSnapshot(
                    readOnly = true,
                    disabledTools = policy.disabledTools,
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    workspaceCwd = base.workspaceCwd,
                    workspace = workspace,
                    conversationId = base.id,
                    workspaceCwdScoped = base.workspaceCwdScoped,
                    conversation = base,
                )
            }
            initial.withSafeProviderRenamesAndFilter(model, settings, policy)
        }.getOrNull()
        val freehandName = snapshot?.freehandWireName()
        val activeMessages = freehand?.project(conversation.currentMessages, freehandName, readOnly = true)
            ?: conversation.currentMessages.limitContext(assistant.contextMessageLimit)
        val memories = if (freehand != null) emptyList() else memoriesFor(assistant).projectMemory(policy, assistant.memoryId)
        val memoryPrompt = if (freehand == null && assistant.enableMemory) {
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
                if (freehand == null) {
                    snapshot.tools.forEach { tool ->
                        tool.systemPrompt(model, activeMessages).takeIf { it.isNotBlank() }?.let {
                            systemPromptTokens += TokenCounter.count(it)
                        }
                    }
                    parallelToolCallsPrompt(settings.toolExecution, snapshot.tools, snapshot.texts)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { systemPromptTokens += TokenCounter.count(it) }
                    if (me.rerere.rikkihub.data.projects.PROJECT_BOARD in snapshot.collaborationIdentities) {
                        snapshot.projectAccess?.delivery()?.text?.takeIf { it.isNotBlank() }?.let {
                            systemPromptTokens += TokenCounter.count(it)
                        }
                    }
                }
            }

            val turn = prepareTurn(
                conversation = conversation,
                assistant = assistant,
                model = model,
                messages = activeMessages,
                generationType = GenerationType.NORMAL,
                dryRun = true,
                freehandMode = freehand != null,
            )
            activeLorebookCount = turn.activations.size
            if (freehand != null) {
                systemPromptTokens += TokenCounter.count(freehand.prompt(freehandName, snapshot?.tools.orEmpty()))
            } else {
                DiceRecord.systemBlocks(activeMessages).forEach { systemPromptTokens += TokenCounter.count(it) }
                if (assistant.enableMessageTitle && settings.messageTitlePrompt.isNotBlank()) {
                    systemPromptTokens += TokenCounter.count(settings.messageTitlePrompt)
                }
            }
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

            if (freehand == null) {
                val reminderMessages = runCatching {
                    workspaceReminderTransformer.transform(
                        TransformerContext(
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings,
                            workspaceCwd = conversation.workspaceCwd,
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
            val docReader: (UIMessagePart.Document) -> String = { DocumentAsPromptTransformer.readDocumentContent(it) }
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
        if (session.pendingCliChoices > 0) throw ConversationBusyException(session.id.toString(), listOf("CLI_OPTIONS"))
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
            update(old).copy(
                collaborationOverride = old.collaborationOverride,
                subagents = old.subagents,
                revision = old.revision,
                generation = old.generation,
            ).also { checkFilesDelete(it, old) }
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
        updateSessionMetadata(session, update, persist)
    }

    private suspend fun updateSessionMetadata(
        session: ConversationSession,
        update: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
    ) = session.updateMetadata(update) { updated ->
        revalidateCacheWarm(session.id)
        persist(updated)
        // Single-column writes advance the durable revision too.
        adoptDurableVersion(session.id)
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

    private suspend fun subagentRoute(assistantId: Uuid, conversationId: Uuid?): CompanionRoute {
        val source = if (conversationId == null) {
            // A fixed key gives the assistant editor a stable revision without creating a chat.
            Conversation(id = assistantId, assistantId = assistantId, messageNodes = emptyList())
        } else {
            sessions[conversationId]?.takeIf { it.isInitialized }?.state?.value
                ?: conversationRepo.getConversationById(conversationId, seedBaseline = false)
                ?: throw MutationConflictException("Conversation no longer exists")
        }
        if (source.assistantId != assistantId) throw MutationConflictException("Conversation owner changed")
        return requireNotNull(boardSteward?.route(source)) { "Collaboration is unavailable" }
    }

    internal suspend fun subagentState(assistantId: Uuid, conversationId: Uuid?): SubagentState =
        chatToolFactory.specialists.subagentState(
            subagentRoute(assistantId, conversationId), defaults = conversationId == null,
        ).first

    internal suspend fun editSubagents(
        assistantId: Uuid,
        conversationId: Uuid?,
        edit: SubagentEdit,
    ): SubagentState {
        val route = subagentRoute(assistantId, conversationId)
        val (_, next) = chatToolFactory.specialists.subagentState(route, conversationId == null, edit)
        if (conversationId == null) {
            val updated = if (edit.action == "generic") {
                route.assistant.copy(defaultGenericSubagentEnabled = edit.value)
            } else route.assistant.copy(subagents = next)
            if (updated != route.assistant) {
                settingsStore.mutate { latest ->
                    if (latest.getAssistantById(assistantId) != route.assistant) {
                        throw MutationConflictException("Assistant permissions changed")
                    }
                    latest.copy(assistants = latest.assistants.map { if (it.id == assistantId) updated else it })
                }
                if (next != route.assistant.subagents) {
                    specialistApprovals.recheckDispatch(assistantId, null, next)
                }
            }
        } else if (next != route.conversation.subagents) {
            withConversationSession(conversationId) { session ->
                initializeSession(session)
                if (session.isGenerating || session.isCompressing) {
                    throw MutationConflictException("Conversation is busy")
                }
                materializeConversation(conversationId)
                val expected = route.conversation
                checkNotNull(boardSteward).changeSubagents(conversationId) {
                    val latest = subagentRoute(assistantId, conversationId)
                    if (latest.identity != route.identity || session.isGenerating) {
                        throw MutationConflictException("Conversation permissions changed")
                    }
                    session.updateCollaboration(
                        expected, expected.collaborationOverride, conversationRepo::updateCollaboration, next,
                    )
                    specialistApprovals.recheckDispatch(assistantId, conversationId, next)
                }
                revalidateCacheWarm(conversationId)
                scheduleWorkspacePendingRepair(conversationId, "subagent settings changed")
            }
        }
        return subagentState(assistantId, conversationId)
    }

    suspend fun updateConversationCollaboration(
        conversationId: Uuid,
        config: CollaborationConfig?,
        expectedSource: Conversation? = null,
        displayed: CollaborationConfig? = null,
        chooseMode: Boolean = false,
    ) = withConversationSession(conversationId) { session ->
        initializeSession(session)
        val original = expectedSource ?: session.state.value
        materializeConversation(conversationId)
        suspend fun save() {
            val current = session.state.value
            if (original.id != current.id || original.generation != current.generation ||
                original.assistantId != current.assistantId
            ) throw MutationConflictException("Collaboration target changed")
            val owner = settingsStore.settingsFlow.value.getAssistantById(current.assistantId)
                ?: throw MutationConflictException("Collaboration owner changed")
            val board = boardRepository.effectiveBoardId(conversationId.toString(), owner.id.toString())
                ?.let { boardRepository.getBoard(it)?.decodeSettings() }
            val next = current.collaborationOverride.mergeCollaborationEdit(
                original.collaborationOverride, displayed, config, current.resolveCollaboration(owner, board), chooseMode,
            )
            if (next != current.collaborationOverride) {
                session.updateCollaboration(current, next, conversationRepo::updateCollaboration)
            }
        }
        if (boardSteward == null) save() else boardSteward.changeConfiguration(conversationId, ::save)
        revalidateCacheWarm(conversationId)
    }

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
            val clearingCli = newWsRemote && session.state.value.cliSession != null ||
                session.state.value.cliSession?.isFreehandAgy == true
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
                    withContext(Dispatchers.IO) { FreehandTranscriptStore.clear(context.noBackupFilesDir, conversationId.toString()) }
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

    suspend fun updateDraftConversationTitle(conversationId: Uuid, title: String) {
        withConversationSession(conversationId) { session ->
            initializeSession(session)
            session.withPersistence {
                if (conversationRepo.existsConversationById(conversationId)) return@withPersistence
                session.updateState { latest ->
                    if (latest.title.isBlank()) latest.copy(title = title) else latest
                }
            }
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

    /**
     * 把还没落库的空会话写进数据库：看板等表用外键引用会话，第一次写入前会话行必须存在。
     * 普通保存会跳过没有标题和消息的新会话（见 [persistConversationSnapshot]），这里是显式要求落库。
     */
    suspend fun materializeConversation(conversationId: Uuid, preferredAssistantId: Uuid? = null) {
        withConversationSession(conversationId) { session ->
            initializeSession(session, preferredAssistantId = preferredAssistantId)
            session.withPersistence {
                if (conversationRepo.existsConversationById(conversationId)) return@withPersistence
                val conversation = session.state.value.fillModelSnapshots(settingsStore.settingsFlow.value)
                adoptDurableVersion(conversationId, conversationRepo.insertConversation(conversation))
            }
        }
    }

    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) = updateSessionMetadata(
        conversationId,
        update = { it.copy(folderId = folderId) },
        persist = { conversationRepo.updateConversationFolderId(conversationId, it.folderId) },
    )

    internal fun drawerConversationBusy(id: Uuid): Boolean {
        val key = id.toString()
        val companionCompression = boardSteward?.compressStates?.value?.get(key)?.status
        return sessions[id]?.getJob() != null || managementBusyReason(id) != null ||
            conversationRepo.isDirtyConversation(id) || acpSessionManager?.isRunning(id) == true ||
            specialistApprovals.pending.value.any { it.conversationId == key } ||
            boardSteward?.running?.value?.contains(key) == true ||
            companionCompression == CompressStatus.RUNNING || companionCompression == CompressStatus.AWAITING_REVIEW
    }

    private suspend fun withDrawerSelection(
        selected: Conversation,
        change: suspend (ConversationSession, Conversation, () -> Boolean) -> Boolean,
    ): Boolean = withConversationSession(selected.id) { session ->
        session.withMetadataPersistence {
            val initialized = session.isInitialized
            val before = session.state.value
            val current = if (initialized) before else {
                conversationRepo.managedRow(selected.id) ?: return@withMetadataPersistence false
            }
            fun stillCurrent() = session.isInitialized == initialized && session.state.value === before &&
                settingsStore.settingsFlow.value.getAssistantById(selected.assistantId)?.enabled == true &&
                !drawerConversationBusy(selected.id)
            if (!current.matchesDrawerSelection(selected) || !stillCurrent() ||
                !initialized && conversationRepo.hasStoredPendingApprovals(selected.id)
            ) return@withMetadataPersistence false
            change(session, current, ::stillCurrent)
        }
    }

    private suspend fun reclaimDeletedAgy(before: Conversation, nextGeneration: Long): String? {
        val cli = before.cliSession ?: return null
        val host = cli.hostKey ?: return null
        val sid = cli.acpSessionId ?: return null
        val old = cli.localBinding ?: return null
        if (cli.agentId != CliAgent.AGY ||
            cli.needsHistorySeed || cli.historyFingerprint.isNullOrEmpty()
        ) return null
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(before.assistantId) ?: return null
        if (resolveCliWorkspace(assistant, settings).first != host) return null
        val workspace = workspaceRepository.getById(host)
        if (workspace?.remoteEnabled == true || cli.isFreehandAgy && !cli.belongsToFreehandWorkspace(assistant, workspace)) return null
        val native = workspaceRepository.localLinuxDir(host) ?: return null
        val identity = cliHostBinding(host)
        if (before.cliBinding(identity, sid) != old) return null
        val binding = before.copy(generation = nextGeneration).cliBinding(identity, sid)
        acpSessionManager?.closeConversation(before.id)
        withContext(Dispatchers.IO) {
            if (cli.agyRevision != null) {
                val revision = agyRevisions.linux(before.id, cli)
                val proof = checkNotNull(cli.agyRevisionProof)
                if (cli.agyRevisionPending) agyRevisions.verifyReplay(revision, sid, proof)
                else agyRevisions.verifyReplayPrefix(revision, sid, proof)
                agyRevisions.prepareRestoredOwner(before.id, cli, binding)
            } else {
                check(Uuid.parse(sid).toString() == sid)
                val root = AgyProfileStore.cliDataDir(native.canonicalFile)
                val db = root.resolve("conversations/$sid.db")
                check(db.canonicalFile == db && db.isFile && db.length() > 0)
                check((AgyProfileStore.transcriptCursor(root, sid)?.step ?: -1) >= 1)
            }
            if (cli.isFreehandAgy) {
                checkNotNull(agyProfileStore).prepareRestoredFreehandOrigin(
                    before.id, sid, old, binding, checkNotNull(cli.agentProfileHash),
                )
            }
        }
        return binding.takeIf { cliHostBinding(host) == identity }
    }

    private suspend fun resumeRestoredAgy(session: ConversationSession) {
        val saved = session.state.value
        val cli = saved.cliSession ?: return
        val stamp = cli.agyRestoreStamp ?: conversationRepo.pendingRestore(saved) ?: return
        val rebound = try {
            if (!withContext(Dispatchers.IO) { agyRevisions.ownsDeletion(saved.id, stamp) }) return
            val binding = reclaimDeletedAgy(saved.copy(generation = saved.generation - 2), saved.generation) ?: return
            cli.copy(localBinding = binding, agyRestoreStamp = null)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return
        }
        session.withPersistence {
            if (session.state.value != saved) return@withPersistence
            val revision = conversationRepo.commitRestoredBinding(saved, checkNotNull(rebound.localBinding))
            session.updateState { it.copy(cliSession = rebound, revision = revision) }
        }
    }

    internal suspend fun restoreConversation(
        conversationId: Uuid,
        expectedGeneration: Long,
        operationId: String = "",
    ): Conversation = withConversationSession(conversationId) { session ->
        session.withMetadataPersistence {
            withContext(NonCancellable) {
                val restored = conversationRepo.restoreConversation(
                    conversationId, expectedGeneration, operationId, ::reclaimDeletedAgy,
                )
                if (session.isInitialized) {
                    session.updateState { restored }
                    if (restored.cliSession?.agentId == CliAgent.AGY && conversationRepo.pendingRestore(restored) != null) {
                        appScope.launch(Dispatchers.IO) {
                            session.cliChoiceMutex.withLock {
                                if (session.state.value == restored && session.getJob() == null) resumeRestoredAgy(session)
                            }
                        }
                    }
                }
                restored
            }
        }
    }

    internal suspend fun deleteDrawerConversation(selected: Conversation, discardDocuments: Boolean = false): Boolean =
        withDrawerSelection(selected) { session, current, stillCurrent ->
            val full = if (session.isInitialized) current else {
                conversationRepo.getConversationById(selected.id, seedBaseline = false) ?: return@withDrawerSelection false
            }
            if (!full.matchesDrawerSelection(selected) || !stillCurrent()) {
                return@withDrawerSelection false
            }
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                conversationRepo.deleteConversation(
                    full, ConversationVersion(0, selected.generation, selected.revision), discardDocuments,
                ) { row -> row.matchesDrawerSelection(selected) && stillCurrent() }
            }
            true
        }

    internal suspend fun moveDrawerConversation(
        selected: Conversation,
        assistantId: Uuid,
        folderId: Uuid?,
        create: Folder? = null,
    ): Boolean {
        val id = selected.id
        val changingOwner = assistantId != selected.assistantId
        if (!changingOwner && selected.folderId == folderId) return false
        val settings = settingsStore.settingsFlow.value
        val source = settings.getAssistantById(selected.assistantId) ?: return false
        val destination = settings.getAssistantById(assistantId)?.takeIf { it.enabled } ?: return false
        val workspaceChanged = source.workspaceId != destination.workspaceId
        val remote = if (changingOwner && destination.workspaceId != null) {
            workspaceRepository.getById(destination.workspaceId.toString())?.remoteEnabled ?: return false
        } else false

        var oldCli: AcpSession? = null
        suspend fun move() = withDrawerSelection(selected) { session, current, stillCurrent ->
            if (workspaceChanged || remote && current.cliSession != null || changingOwner && current.cliSession?.isFreehandAgy == true) oldCli = acpSessionManager?.liveSession(id)
            val target = if (changingOwner) {
                applyMoveConversationToAssistant(current, assistantId, workspaceChanged, destination.workspaceId, remote)
            } else current.copy(folderId = folderId)
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                val revision = conversationRepo.moveDrawerConversation(current, target, workspaceChanged, create) {
                    val workspaceMatches = !changingOwner || destination.workspaceId == null ||
                        workspaceRepository.getById(destination.workspaceId.toString())?.remoteEnabled == remote
                    val latest = settingsStore.settingsFlow.value
                    val owner = latest.getAssistantById(assistantId)
                    workspaceMatches && stillCurrent() && owner?.enabled == true &&
                        owner.workspaceId == destination.workspaceId &&
                        latest.getAssistantById(selected.assistantId)?.workspaceId == source.workspaceId
                }
                if (session.isInitialized) {
                    session.updateState { previous ->
                        previous.copy(
                            assistantId = target.assistantId,
                            folderId = target.folderId,
                            workspaceCwd = if (workspaceChanged) target.workspaceCwd else previous.workspaceCwd,
                            workspaceCwdScoped = if (workspaceChanged) target.workspaceCwdScoped else previous.workspaceCwdScoped,
                            cliSession = if (changingOwner) target.cliSession else previous.cliSession,
                            revision = revision,
                        )
                    }
                    revalidateCacheWarm(id)
                }
            }
            true
        }

        if (!changingOwner) return move()
        val steward = boardSteward
        var moved = false
        // Serialize admission with material delivery, without cancelling a companion turn.
        if (steward == null) moved = move() else steward.changeContext(id) { moved = move() }
        if (moved && !drawerConversationBusy(id)) oldCli?.let { expected ->
            try {
                acpSessionManager?.retireIdleImmediate(expected)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Moved conversation $id but could not retire its previous idle CLI", e)
            }
        }
        return moved
    }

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
        persist = { if (!it.newConversation) conversationRepo.updateTavernMetadata(conversationId, it.tavernMetadata) },
    )

    internal suspend fun recoverScriptVariables(
        id: Uuid, owner: Uuid, generation: Long, before: JsonObject, next: JsonObject,
    ) {
        fun applyDraft(metadata: JsonObject): JsonObject {
            val current = metadata[TavernConversationState.VARIABLES] ?: JsonObject(emptyMap())
            val merged = try {
                mergeVariableEdit(before, next, current) as JsonObject
            } catch (_: IllegalStateException) {
                throw MutationConflictException("The same variable changed in another editor")
            }
            return TavernConversationState.writeVariables(metadata, merged)
        }

        withConversationSession(id) { session ->
            initializeSession(session)
            session.withMetadataPersistence {
                val chat = session.state.value
                if (chat.assistantId != owner || chat.generation != generation || chat.newConversation)
                    throw MutationConflictException("The original conversation has changed")
                withContext(NonCancellable) {
                    val (stored, revision) = conversationRepo.recoverTavernMetadata(chat, ::applyDraft)
                    session.updateState { latest ->
                        val metadata = if (latest.tavernMetadata == chat.tavernMetadata) stored
                            else applyDraft(latest.tavernMetadata)
                        latest.copy(tavernMetadata = metadata, revision = revision)
                    }
                    revalidateCacheWarm(id)
                }
            }
        }
        // Notify an existing page only. Starting scripts here could repeat a model request.
        currentTavernChat(id, owner)?.page?.signal("rebase", buildJsonObject {
            putJsonObject("before") { put("variables", before) }
            putJsonObject("next") { put("variables", next) }
        })
    }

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
                val owner = requireNotNull(settings.getAssistantById(Uuid.parse(command.assistantId)))
                val created = ConversationCommandApplier.create(command, hostIds,
                    context(owner.id, command.folderId)).copy(
                    subagents = SubagentPolicy(genericToolEnabled = owner.newChatGenericSubagentEnabled()),
                )
                registry.requireOrdinaryAssistantId(created.assistantId)
                withConversationSession(conversationId) { session ->
                    session.withPersistence {
                        val revision = conversationRepo.persistConversationCas(created, operationId)
                        val version = ConversationVersion(0, created.generation, revision)
                        session.updateState { created.copy(revision = revision) }
                        version
                    }
                }
            }
            ConversationMutationCommand.SoftDelete -> withConversationSession(conversationId) { session ->
                initializeSession(session)
                requireIdle(session, conversationId, allowQueued = chatToolFactory.creatorSkill?.hasDeferred(conversationId) == true)
                session.withPersistence {
                    val current = session.state.value
                    requireExpected(current, expected)
                    val byPath = buildMap {
                        current.localFileUrls().forEach { url ->
                            extractUploadRelativePath(url)?.let { put(it, url) }
                        }
                    }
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
                val restored = restoreConversation(conversationId, durable.generation, operationId)
                ConversationVersion(0, restored.generation, restored.revision)
            }
            else -> withConversationSession(conversationId) { session ->
                initializeSession(session)
                if (conversationRepo.isDirtyConversation(conversationId))
                    throw me.rerere.rikkihub.data.mutation.ConversationDirtyException(conversationId.toString())
                requireIdle(session, conversationId, allowQueued = chatToolFactory.creatorSkill?.hasDeferred(conversationId) == true)
                suspend fun commit() = session.withPersistence {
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
                if (command is ConversationMutationCommand.SetCollaboration && boardSteward != null) {
                    lateinit var version: ConversationVersion
                    boardSteward.changeConfiguration(conversationId) {
                        requireIdle(session, conversationId, allowQueued = chatToolFactory.creatorSkill?.hasDeferred(conversationId) == true)
                        version = commit()
                    }
                    version
                } else commit()
            }
        }
    }

    internal fun restoreConfigurationUploads(root: File, copies: File, urls: Set<String>): Map<String, String> {
        val upload = root.resolve(FileFolders.UPLOAD).canonicalFile
        val replacements = mutableMapOf<String, String>()
        for (url in urls) {
            val file = url.toUri().path?.let(::File) ?: continue
            if (file.parentFile?.canonicalFile != upload) continue
            val backup = copies.resolve(file.name)
            if (!backup.isFile) continue
            val original = file.isFile && file.length() == backup.length() && file.inputStream().use { live ->
                backup.inputStream().use { saved ->
                    val left = ByteArray(DEFAULT_BUFFER_SIZE)
                    val right = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val n = live.read(left)
                        if (n != saved.read(right) || !left.contentEquals(right)) return@use false
                        if (n < 0) break
                    }
                    true
                }
            }
            if (original && filesManager.attachmentLeases.track("${FileFolders.UPLOAD}/${file.name}") { file.isFile }) continue
            replacements[url] = filesManager.createChatFilesByContents(listOf(backup.toUri())).single().toString()
        }
        return replacements
    }

    internal suspend fun restoreConfigurationConversation(
        conversationId: Uuid,
        missing: Conversation? = null,
        collaboration: Boolean = false,
        restore: (Conversation) -> Conversation,
    ) = withConversationSession(conversationId) { session ->
        if (missing == null) initializeSession(session)
        suspend fun commit() = session.withPersistence {
            withContext(NonCancellable) {
                if (missing != null && conversationRepo.currentVersion(conversationId) != null) return@withContext
                val current = missing ?: session.state.value
                val next = restore(current)
                if (missing == null && next == current) return@withContext
                val released = if (next.messageNodes === current.messageNodes) emptySet()
                    else current.localFileUrls() - next.localFileUrls()
                val retained = conversationRepo.retentionForReleasedFiles(conversationId, released, "configuration-undo")
                val revision = conversationRepo.persistConversationCas(next, retainedFiles = retained)
                session.updateState { latest ->
                    val updated = if (missing != null || latest === current) next else restore(latest)
                    updated.copy(revision = revision)
                }
                revalidateCacheWarm(conversationId)
            }
        }
        if (collaboration && boardSteward != null) boardSteward.changeConfiguration(conversationId) { commit() }
        else commit()
    }

    /** Management planning view: a loaded session that is not idle (null = idle or not loaded). */
    fun managementBusyReason(conversationId: Uuid): String? {
        val session = sessions[conversationId] ?: return null
        return when {
            session.pendingCliChoices > 0 -> "CLI_OPTIONS"
            session.isCompressing -> BUSY_REASON_COMPRESSING
            session.isGenerating -> "GENERATING"
            session.hasPendingToolApprovals() -> "PENDING_APPROVAL"
            session.submittingMessage != null -> "SUBMITTING"
            session.messageQueue.state.value.messages.isNotEmpty() &&
                chatToolFactory.creatorSkill?.hasDeferred(conversationId) != true -> "QUEUED_MESSAGES"
            conversationRepo.isDirtyConversation(conversationId) -> "PARTIALLY_LOADED"
            else -> null
        }
    }

    private fun requireIdle(
        session: ConversationSession,
        conversationId: Uuid,
        allowQueued: Boolean = false,
        allowCliChoices: Boolean = false,
    ) {
        val reason = when {
            !allowCliChoices && session.pendingCliChoices > 0 -> "CLI_OPTIONS"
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
        if (newConversation.messageNodes === oldConversation.messageNodes) return
        val previous = oldConversation.localFileUrls()
        if (previous.isEmpty()) return
        val retained = buildSet {
            addLocalFileUrls(newConversation)
            sessions[newConversation.id]?.let {
                addQueuedFileUrls(it)
                cliReplacements[it]?.let { replacement -> addLocalFileUrls(replacement.original) }
            }
        }
        val deletedFiles = previous.mapNotNull { url -> if (url in retained) null else url.toUri() }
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
        deletedMessageIds: Set<Uuid> = emptySet(),
        webOperation: Uuid? = null,
        update: (Conversation) -> Conversation?,
    ) {
        val saved = withConversationSession(conversationId) { session ->
            session.withPersistence {
                val (previous, updated) = synchronized(session) {
                    val previous = session.state.value
                    val next = update(previous) ?: return@withPersistence false
                    if (invalidateOverflow) invalidateOverflowRetryLocked(session)
                    previous to session.replaceConversation(next.fillModelSnapshots(settingsStore.settingsFlow.value))
                }
                try {
                    persistConversationSnapshot(updated, deletedMessageIds, webOperation)
                } catch (failure: Throwable) {
                    session.updateState { if (it.messageNodes === updated.messageNodes) previous else it }
                    throw failure
                }
                if (updated.messageNodes !== previous.messageNodes && invalidateOverflow) withContext(Dispatchers.IO) {
                    FreehandTranscriptStore.clear(context.noBackupFilesDir, conversationId.toString())
                }
                checkFilesDelete(updated, previous)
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

    internal suspend fun localAgyBinding(chat: Conversation, host: String, sid: String): String =
        chat.cliBinding(cliHostBinding(host), sid)

    internal fun usesAgyRevision(chat: Conversation): Boolean {
        val cli = chat.cliSession ?: return false
        return cli.agentId == CliAgent.AGY && (cli.acpSessionId != null || cli.agyRevision == null)
    }

    internal fun canEditAgyHistory(chat: Conversation): Boolean = chat.cliSession?.agentId == CliAgent.AGY

    private suspend fun ownsAgyHistory(chat: Conversation): Boolean {
        if (!canEditAgyHistory(chat)) return false
        val cli = chat.cliSession ?: return false
        // Offline imports and chats immediately after Clear have no native session to update.
        val sid = cli.acpSessionId ?: return true
        val host = cli.hostKey ?: return false
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(chat.assistantId) ?: return false
        if (resolveCliWorkspace(assistant, settings).first != host) return false
        return cli.localBinding != null && workspaceRepository.localLinuxDir(host) != null &&
            cli.localBinding == chat.cliBinding(cliHostBinding(host), sid)
    }

    private fun revisionUnavailable(): Nothing =
        throw MutationConflictException(context.getString(R.string.agy_revision_unavailable))

    private suspend fun pruneAgyHistory(
        conversation: Conversation,
        extraKeep: Set<String> = emptySet(),
    ) = withContext(Dispatchers.IO) {
        val cli = conversation.cliSession ?: return@withContext
        val mounted = acpSessionManager?.mountedRevisions(conversation.id).orEmpty()
        val now = System.currentTimeMillis()
        val undoKeep = messageDeletions.values.mapNotNullTo(mutableSetOf()) { undo ->
            undo.beforeCli?.agyRevision?.takeIf { undo.conversation == conversation.id && undo.expires >= now }
        }
        runCatching { agyRevisions.prune(conversation.id, cli, mounted, extraKeep = extraKeep + undoKeep) }
            .onFailure { Log.w(TAG, "Could not reclaim unused AGY history", it) }
        Unit
    }

    private suspend fun materializeForkedAgySession(session: ConversationSession) {
        val conversation = session.state.value
        val cli = conversation.cliSession ?: return
        val oldSid = cli.acpSessionId ?: return
        if (cli.agentId != CliAgent.AGY || cli.agyForkFromSid != oldSid || cli.agyRevision == null) return
        if (!ownsAgyHistory(conversation)) return
        val manager = acpSessionManager ?: return
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId) ?: return
        val (workspaceId, usesSharedWorkspace) = resolveCliWorkspace(assistant, settings)
        if (cli.hostKey != workspaceId) return
        val agent = CliAgent.find(settings, cli.agentId) ?: return
        val hostBinding = cliHostBinding(workspaceId)
        val revisionRoot = withContext(Dispatchers.IO) { agyRevisions.linux(conversation.id, cli) }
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
        val forkLaunch = CliLaunch(
            conversationId = conversation.id,
            agent = agent,
            workspaceId = workspaceId,
            filesScope = filesScope,
            cwd = cwd,
            promptFileText = null,
            mountConversationFolders = false,
            freehandMountIsolation = cli.isFreehandAgy,
            agyRevisionLinux = revisionRoot,
            agyRevisionSession = oldSid,
            agyRevisionProof = cli.agyRevisionProof,
            useLocalBridge = false,
            usesSharedWorkspace = usesSharedWorkspace,
            exposedTargetsOverride = emptySet(),
        )
        suspend fun clearForkFlag() {
            val cleared = cli.copy(agyForkFromSid = null)
            session.withPersistence {
                val current = session.state.value
                if (current.generation != conversation.generation || current.assistantId != conversation.assistantId ||
                    current.messageNodes != conversation.messageNodes || current.cliSession != cli
                ) return@withPersistence
                val version = conversationRepo.updateCliSessionIfCurrent(current, cleared)
                session.updateState { it.copy(cliSession = cleared, revision = version) }
            }
        }
        val newSid = try {
            manager.withAgent(forkLaunch) { live ->
                val forked = live.session.fork(oldSid, cwd, JsonArray(emptyList()), null)
                check(forked.channel.isOpen && forked.channel.sessionId != oldSid) {
                    "session/fork did not return an open distinct session"
                }
                forked.channel.sessionId
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (classifyAcpError(error) == AcpErrorKind.AUTH_REQUIRED) throw error
            Log.i(TAG, "Using verified isolated fork prefix without session/fork for ${conversation.id}: ${error.javaClass.simpleName}")
            withContext(NonCancellable) { manager.closeConversation(conversation.id) }
            clearForkFlag()
            return
        }
        withContext(NonCancellable) { manager.closeConversation(conversation.id) }
        var stagedKey: String? = null
        var committed = false
        try {
            val candidateCli = cli.copy(
                acpSessionId = newSid,
                agyForkFromSid = null,
                localBinding = conversation.cliBinding(hostBinding, newSid),
            )
            val (newKey, newProof) = withContext(Dispatchers.IO) {
                agyRevisions.adoptForkedSession(conversation.id, cli, candidateCli)
            }
            stagedKey = newKey
            val adoptedCli = candidateCli.copy(
                agyRevision = newKey,
                agyRevisionProof = newProof,
                agyRevisionPending = true,
                agyForkFromSid = null,
            )
            session.withPersistence {
                val current = session.state.value
                if (current.generation != conversation.generation || current.assistantId != conversation.assistantId ||
                    current.messageNodes != conversation.messageNodes || current.cliSession != cli
                ) throw MutationConflictException("CLI conversation changed")
                val version = conversationRepo.updateCliSessionIfCurrent(current, adoptedCli)
                committed = true
                session.updateState { it.copy(cliSession = adoptedCli, revision = version) }
            }
            pruneAgyHistory(session.state.value)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (conflict: MutationConflictException) {
            throw conflict
        } catch (error: Exception) {
            Log.w(TAG, "Forked native session verification failed for ${conversation.id}; retaining verified isolated prefix", error)
            clearForkFlag()
        } finally {
            if (!committed) stagedKey?.let { unused ->
                withContext(NonCancellable + Dispatchers.IO) { runCatching { agyRevisions.discard(conversation.id, unused) } }
            }
        }
    }

    private suspend fun withAgyWindow(session: ConversationSession, send: suspend () -> Unit) {
        if (session.state.value.generation >= 2 && session.state.value.cliSession?.localBinding != null &&
            !cliReplacements.containsKey(session)) {
            session.cliChoiceMutex.withLock { resumeRestoredAgy(session) }
        }
        if (session.state.value.cliSession?.let {
                it.agentId == CliAgent.AGY && it.agyForkFromSid != null &&
                    it.agyForkFromSid == it.acpSessionId && it.agyRevision != null
            } == true && !cliReplacements.containsKey(session)
        ) {
            session.cliChoiceMutex.withLock { materializeForkedAgySession(session) }
        }
        // Wait for any in-flight local edit commit on this conversation to finish so single-click send sees the latest selection.
        val initial = session.cliChoiceMutex.withLock { session.state.value }
        val originalCli = checkNotNull(initial.cliSession)
        val resume = currentCoroutineContext()[WorkRun]?.resuming == true
        val prepared = if (originalCli.agyRevision == null) originalCli else try {
            prepareAgyWindow(session, resume)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (conflict: MutationConflictException) {
            throw conflict
        } catch (e: Exception) {
            // Only local projection/ownership failures qualify. Input, model and tool failures are not replay errors.
            if (e !is AgyRevisionSend.Reopen && e !is IllegalArgumentException && !storageUnavailable(e)) throw e
            null
        }
        val input = session.state.value
        if (input.generation != initial.generation || input.assistantId != initial.assistantId ||
            input.messageNodes != initial.messageNodes || input.cliSession != initial.cliSession
        ) throw MutationConflictException("CLI conversation changed")
        suspend fun dispatch(attempt: AgyRevisionSend) {
            try {
                withContext(attempt) { send() }
            } catch (failure: Throwable) {
                if (!attempt.attempted && attempt.registered != null) withContext(NonCancellable) {
                    session.withPersistence {
                        val current = session.state.value
                        val restored = attempt.restoreUnwritten(input, current, session.replyMessageId.value)
                            ?: throw MutationConflictException("CLI request changed")
                        val replacement = cliReplacements[session]
                        val previous = attempt.adoptedCli ?: replacement?.original?.cliSession ?: input.cliSession
                        val version = conversationRepo.updateCliSessionIfCurrent(current, previous)
                        replacement?.pending = null
                        session.updateState { restored.copy(cliSession = previous, revision = version) }
                    }
                }
                throw failure
            }
        }
        val attempt = AgyRevisionSend(originalCli.acpSessionId.orEmpty(), fresh = prepared == null, projection = prepared)
        try {
            dispatch(attempt)
        } catch (failure: AgyRevisionSend.Reopen) {
            currentCoroutineContext().ensureActive()
            val latest = session.state.value
            if (attempt.attempted || attempt.fresh || latest.messageNodes != input.messageNodes ||
                latest.cliSession != input.cliSession || latest.generation != input.generation ||
                latest.assistantId != input.assistantId || latest.workspaceCwd != input.workspaceCwd ||
                latest.workspaceCwdScoped != input.workspaceCwdScoped
            ) throw failure.cause ?: failure
            if (failure.keepSession) {
                if (attempt.reconnected) throw failure.cause ?: failure
                acpSessionManager?.retireIdleImmediate()
                dispatch(
                    AgyRevisionSend(
                        originalCli.acpSessionId.orEmpty(),
                        fresh = false,
                        projection = prepared,
                        reconnected = true,
                    ).also { it.preparedTurn = attempt.preparedTurn },
                )
            } else {
                dispatch(AgyRevisionSend("", fresh = true).also { it.preparedTurn = attempt.preparedTurn })
            }
        }
    }

    private suspend fun prepareAgyWindow(session: ConversationSession, resume: Boolean): ConversationCliSession {
        val input = session.state.value
        val cli = checkNotNull(input.cliSession)
        val host = cli.hostKey ?: revisionUnavailable()
        val sid = cli.acpSessionId ?: revisionUnavailable()
        val assistant = settingsStore.settingsFlow.value.getAssistantById(input.assistantId) ?: revisionUnavailable()
        val projected = turnPolicy(input).project(input).withoutProjectHistory().withoutPendingHistory()
        val messages = projected.cliHistoryMessages()
        val currentCount = if (resume) 0 else 1
        val historical = messages.dropLast(currentCount)
        val selected = messages.limitContext(assistant.contextMessageLimit).dropLast(currentCount)
        val start = historical.size - selected.size
        val window = withContext(Dispatchers.IO) { agyRevisions.window(input.id, cli) }
        if (window == null && cli.agyFirstNode == null && !cli.needsHistorySeed && !resume) {
            // Before explicit send boundaries existed, two identical saved-only questions could
            // be mistaken for the first native input. Compare the whole selected exchange once.
            val layout = AgyHistoryEdit(projected, projected, omitLastQuestion = true)
            withContext(Dispatchers.IO) {
                val linux = agyRevisions.linux(input.id, cli)
                val steps = AgyHistoryRewriter.mixedReplay(AgyProfileStore.cliDataDir(linux), sid)
                val count = steps.count { it.explicitUser }
                if (count > 0) {
                    val rows = layout.nativeRows(count, false) { error("Unchanged history") }
                    me.rerere.rikkihub.data.cli.AgyMixedHistory.verifyTurns(steps, rows)
                } else require(historical.isEmpty())
            }
        }
        if (start == 0 && window == null) return cli
        if (cli.needsHistorySeed || !resume && messages.lastOrNull()?.role != MessageRole.USER ||
            cli.localBinding != input.cliBinding(cliHostBinding(host), sid) ||
            resolveCliWorkspace(assistant, settingsStore.settingsFlow.value).first != host
        ) throw IllegalArgumentException("AGY history binding changed")
        // Stay on a verified live channel while the context limit keeps the same suffix.
        // After a cold start or a moved boundary, validate all appended pairs before projecting.
        if (window != null && cli.matchesUnsentWindow(window, historical, start) &&
            acpSessionManager?.liveChannel(input.id)?.let { it.isOpen && it.sessionId == sid } == true
        ) return cli
        val layout = AgyHistoryEdit(projected, projected, omitLastQuestion = !resume)
        checkNotNull(acpSessionManager).retireForRevision(input.id, sid)
        var key: String? = null
        var committed = false
        try {
            val next = withContext(Dispatchers.IO) {
                val old = agyRevisions.linux(input.id, cli)
                agyRevisions.verifyReplayPrefix(old, sid, cli.agyRevisionProof ?: revisionUnavailable())
                val turns = agyRevisions.userTurns(old, sid, window)
                val retained = selected.count { !it.isContextCheckpoint }
                val cut = if (start == 0) 0 else layout.nativeStart(turns, retained)
                val entries = layout.nativeRows(turns, includeEarlier = start > 0 && cut == 0) { earlier ->
                    val remaining = earlier.filter { it in selected }
                    if (remaining.isEmpty() || !settingsStore.settingsFlow.value.cliHistoryPrompt.enabled) ""
                    else CliHistory.buildInlineHistory(CliPrompts.transcript(remaining, input.workspaceCwd),
                        disabledTools = setOf("rk__history_read")).blockText
                }
                key = agyRevisions.prepareWindow(input.id, cli, entries, cut)
                val staged = cli.copy(agyRevision = key, agyRevisionPending = true,
                    historyFingerprint = CliPrompts.historyFingerprint(selected.withoutOldProjectCalls().filterNot(cli::awaitingHistory)))
                staged.copy(agyRevisionProof = agyRevisions.replayProof(agyRevisions.linux(input.id, staged), sid))
            }
            currentCoroutineContext().ensureActive()
            committed = true
            return next
        } finally {
            if (!committed) key?.let { unused ->
                withContext(NonCancellable + Dispatchers.IO) { runCatching { agyRevisions.discard(input.id, unused) } }
            }
        }
    }

    private suspend fun saveAgyRevision(
        source: Conversation,
        deletedMessageIds: Set<Uuid> = emptySet(),
        revokeAffectedCheckpoints: Boolean = false,
        protectRevisions: Set<String> = emptySet(),
        onCommitted: ((Conversation) -> Unit)? = null,
        transform: suspend (Conversation) -> Conversation,
    ) = withConversationSession(source.id) { session ->
        initializeSession(session)
        synchronized(session) {
            requireIdle(session, source.id, allowQueued = true)
        }
        var committed = false
        var staged: String? = null
        try {
            session.cliChoiceMutex.withLock {
                session.withPersistence {
                    val current = session.state.value
                    val cli = current.cliSession?.takeIf { it.agentId == CliAgent.AGY } ?: revisionUnavailable()
                    val sid = cli.acpSessionId
                    requireIdle(session, source.id, allowQueued = true, allowCliChoices = true)
                    if (current.generation != source.generation || current.assistantId != source.assistantId) {
                        revisionUnavailable()
                    }
                    val changed = transform(current)
                    val settings = settingsStore.settingsFlow.first()
                    val nativeBefore = current.withoutPendingHistory()
                    val nativeAfter = changed.withoutPendingHistory()
                    val nextCli = if (sid == null || nativeBefore.currentMessages == nativeAfter.currentMessages) cli else try {
                        if (!ownsAgyHistory(current)) throw IllegalStateException("Origin unavailable")
                        val host = cli.hostKey ?: revisionUnavailable()
                        val policy = ContextJournal.cliPolicy(source.id, cli.agentId)
                        val original = policy.project(nativeBefore).withoutProjectHistory()
                        val projected = policy.project(nativeAfter).withoutProjectHistory()
                        val oldById = original.messageNodes.associateBy { it.id }
                        val switched = projected.messageNodes.filter { node ->
                            oldById[node.id]?.currentMessage?.id != node.currentMessage.id &&
                                node.currentMessage.parts.any { it.agyFileUrl != null }
                        }.mapTo(hashSetOf()) { it.id }
                        suspend fun comparable(chat: Conversation): Conversation {
                            if (switched.isEmpty()) return chat
                            return chat.copy(messageNodes = chat.messageNodes.map { node ->
                                if (node.id !in switched) return@map node
                                val message = node.currentMessage
                                if (message.parts.none { it.agyFileUrl != null && it.agyFileDigest == null }) return@map node
                                val measured = readAgyAttachments(chat, message)
                                val normalized = message.copy(parts = message.parts.mapIndexed { index, part ->
                                    if (part.agyFileDigest == null) measured[index] else part
                                })
                                node.copy(messages = node.messages.map { if (it.id == message.id) normalized else it })
                            })
                        }
                        val window = if (cli.agyRevision == null) null else withContext(Dispatchers.IO) {
                            agyRevisions.window(current.id, cli)
                        }
                        val previous = original.cliHistoryMessages()
                        val prior = previous.dropLast(1)
                        val unsent = !cli.needsHistorySeed && previous.lastOrNull()?.role == MessageRole.USER &&
                            (cli.historyFingerprint == CliPrompts.historyFingerprint(prior.withoutOldProjectCalls().filterNot(cli::awaitingHistory)) ||
                                window != null && cli.matchesUnsentWindow(window, prior))
                        val layout = AgyHistoryEdit(comparable(original), comparable(projected), unsent)
                        require(layout.compatibleLayout)
                        require(original.currentMessages.filter { it.isContextCheckpoint } ==
                            projected.currentMessages.filter { it.isContextCheckpoint } || revokeAffectedCheckpoints)
                        val removedCheckpoint = current.messageNodes.count { it.currentMessage.isContextCheckpoint } !=
                            changed.messageNodes.count { it.currentMessage.isContextCheckpoint }
                        val selected = layout.selected
                        // A selection covered by an active checkpoint needs the same explicit revocation as editing.
                        require(!layout.changedBehindCheckpoint || !layout.changedBody)
                        val fingerprint = CliPrompts.historyFingerprint(selected.withoutOldProjectCalls().filterNot(cli::awaitingHistory))
                        val firstRevision = cli.agyRevision == null && !layout.changedBehindCheckpoint
                        val needsWrite = removedCheckpoint || layout.changedBody || layout.deletedNodeIds.isNotEmpty() ||
                            layout.changedVersion && (firstRevision || cli.needsHistorySeed)
                        var proof = cli.agyRevisionProof
                        if (needsWrite) {
                            val manager = acpSessionManager ?: revisionUnavailable()
                            manager.retireForRevision(current.id, sid)
                            val linux = if (cli.agyRevision == null) workspaceRepository.localLinuxDir(host)
                                ?: revisionUnavailable() else withContext(Dispatchers.IO) { agyRevisions.linux(current.id, cli) }
                            withContext(Dispatchers.IO) {
                                if (cli.agyRevision != null) {
                                    agyRevisions.verifyReplayPrefix(linux, sid, cli.agyRevisionProof ?: revisionUnavailable())
                                }
                                val turns = agyRevisions.userTurns(linux, sid, window)
                                val entries = layout.nativeRows(turns, removedCheckpoint) { earlier ->
                                    if (!settings.cliHistoryPrompt.enabled) return@nativeRows ""
                                    val history = if (cli.isFreehandAgy) settings.cliHistoryPrompt.freehandTranscript(
                                        earlier, current.workspaceCwd, sameOwner = false, toolScope = null,
                                    ) else CliPrompts.transcript(earlier, filesScope = current.workspaceCwd)
                                    val carry = CliHistory.buildInlineHistory(
                                        history,
                                        userNotes = if (cli.isFreehandAgy) null else manager.history.readUserNotes(current.id),
                                        disabledTools = setOf("rk__history_read"),
                                    )
                                    carry.blockText
                                }
                                staged = agyRevisions.prepare(current.id, cli, linux, entries, revoke = revokeAffectedCheckpoints)
                                val prepared = agyRevisions.linux(current.id, cli.copy(agyRevision = staged))
                                proof = agyRevisions.replayProof(prepared, sid)
                            }
                        }
                        if (current.cliBinding(cliHostBinding(host), sid) != cli.localBinding) revisionUnavailable()
                        if (!layout.changedVersion && staged == null) cli else cli.copy(
                            historyFingerprint = fingerprint,
                            agyRevision = staged ?: cli.agyRevision,
                            agyRevisionProof = proof,
                            agyRevisionPending = staged != null || cli.agyRevisionPending,
                            needsHistorySeed = cli.needsHistorySeed && staged == null,
                            lastPromptTokens = null,
                        )
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (covered: AgyHistoryRewriter.CoveredBySummary) {
                        if (deletedMessageIds.isEmpty()) throw covered
                        cli
                    } catch (failure: Exception) {
                        // Keep local edit authoritative and preserve original native binding instead of silently rebuilding history.
                        Log.i(TAG, "Saved AGY edit locally without wiping native session: ${failure.javaClass.simpleName}")
                        cli
                    }
                    currentCoroutineContext().ensureActive()
                    val latest = session.state.value
                    requireIdle(session, source.id, allowQueued = true, allowCliChoices = true)
                    if (latest.generation != current.generation || latest.assistantId != current.assistantId ||
                        latest.messageNodes != current.messageNodes || latest.cliSession?.acpSessionId != current.cliSession?.acpSessionId
                    ) revisionUnavailable()
                    val selectedIds = changed.messageNodes.mapTo(hashSetOf()) { it.id.toString() }
                    val owners = cli.agyQuestionByAnswer.filterKeys { it in selectedIds }.toMutableMap()
                    val sequence = current.messageNodes.withoutLocalCommands()
                    for ((position, answer) in sequence.withIndex()) {
                        if (answer.role != MessageRole.ASSISTANT) continue
                        val question = sequence.getOrNull(position - 1) ?: continue
                        if (question.role == MessageRole.USER && !question.currentMessage.isContextCheckpoint &&
                            question.id.toString() !in selectedIds && answer.id.toString() in selectedIds
                        ) owners.putIfAbsent(answer.id.toString(), question.id.toString())
                    }
                    val updatedCarriedByQuestion = buildMap<String, List<String>> {
                        for ((hostId, carriedList) in nextCli.agyCarriedByQuestion) {
                            val kept = carriedList.filter { it in selectedIds }
                            if (hostId in selectedIds) {
                                if (kept.isNotEmpty()) put(hostId, kept)
                            } else if (kept.size >= 2) {
                                put(kept.last(), kept.dropLast(1))
                            }
                        }
                    }
                    val carriedNodeIdSet = updatedCarriedByQuestion.values.flatten().toSet()
                    val survivingMsgIds = changed.messageNodes.flatMap { it.messages }.mapTo(hashSetOf()) { it.id.toString() }
                    val updatedCarried = nextCli.agyCarried.filterTo(mutableSetOf()) { it in survivingMsgIds }
                    for (node in changed.messageNodes) {
                        if (node.id.toString() in carriedNodeIdSet) {
                            updatedCarried += node.currentMessage.id.toString()
                        }
                    }
                    val next = latest.copy(
                        messageNodes = changed.messageNodes,
                        cliSession = nextCli.copy(
                            agyQuestionByAnswer = owners,
                            agyCarried = updatedCarried,
                            agyCarriedByQuestion = updatedCarriedByQuestion,
                        ),
                    ).fillModelSnapshots(settings)
                    withContext(NonCancellable) {
                        val retention = if (deletedMessageIds.isEmpty()) emptyList() else {
                            conversationRepo.retentionForReleasedFiles(current.id,
                                current.localFileUrls() - next.localFileUrls(), "AGY_MESSAGE_DELETE")
                        }
                        val version = try {
                            conversationRepo.updateConversation(next, deletedMessageIds, retention)
                        } catch (conflict: MutationConflictException) {
                            val durable = conversationRepo.managedRow(current.id) ?: throw conflict
                            if (durable.deletedAt != null || durable.generation != current.generation) throw conflict
                            conversationRepo.updateConversation(
                                next.copy(
                                    revision = durable.revision,
                                    collaborationOverride = durable.collaborationOverride,
                                    subagents = durable.subagents,
                                ),
                                deletedMessageIds,
                                retention,
                            )
                        }
                        committed = true
                        synchronized(session) {
                            invalidateOverflowRetryLocked(session)
                            session.updateState { it.copy(messageNodes = next.messageNodes, cliSession = next.cliSession, revision = version.revision) }
                        }
                        onCommitted?.invoke(next.copy(revision = version.revision))
                        ContextJournal.followAgySelection(current, next)
                        if (cli.agyRevision != null || staged != null) pruneAgyHistory(next, protectRevisions)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (conflict: MutationConflictException) {
            throw conflict
        } catch (busy: ConversationBusyException) {
            throw busy
        } catch (covered: AgyHistoryRewriter.CoveredBySummary) {
            throw covered
        } catch (_: Exception) {
            revisionUnavailable()
        } finally {
            if (!committed) staged?.let { unused ->
                withContext(NonCancellable + Dispatchers.IO) { runCatching { agyRevisions.discard(source.id, unused) } }
            }
        }
        revalidateCacheWarm(source.id)
    }

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        editedParts: List<UIMessagePart>,
        revokeAffectedCheckpoints: Boolean = false,
        failIfMissing: Boolean = false,
        expectedNodeId: Uuid? = null,
        expectedAgySessionId: String? = null,
        expectedAffectedCheckpoints: List<Uuid>? = null,
        expectedSummary: String? = null,
        expectedBranch: String? = null,
        onSavedBranch: ((String) -> Unit)? = null,
    ) {
        if (editedParts.isEmptyInputMessage()) return
        if (sessions[conversationId]?.qubaguProgress?.value?.messageId == messageId) skipActiveQubaguRefine(conversationId)
        val currentConversation = getConversationFlow(conversationId).value
        fun requireSelection(chat: Conversation) {
            val targetNode = chat.getMessageNodeByMessageId(messageId)
            if (targetNode == null) return
            if (expectedBranch != null && targetNode.currentMessage.id != messageId) {
                throw MutationConflictException(context.getString(R.string.history_edit_changed))
            }
        }
        requireSelection(currentConversation)
        val originalNode = currentConversation.getMessageNodeByMessageId(messageId)
        val nativeEdit = usesAgyRevision(currentConversation) && originalNode?.currentMessage?.isContextCheckpoint != true
        if (expectedNodeId != null && (!usesAgyRevision(currentConversation) || originalNode?.id != expectedNodeId)) {
            revisionUnavailable()
        }
        if (usesAgyRevision(currentConversation) && originalNode?.currentMessage?.isContextCheckpoint == true) {
            if (originalNode.currentMessage.id != messageId || originalNode.currentMessage.isClearContextCheckpoint ||
                expectedSummary != null && originalNode.currentMessage.toRawText() != expectedSummary
            ) revisionUnavailable()
            val body = editedParts.singleOrNull() as? UIMessagePart.Text ?: revisionUnavailable()
            saveAgyRevision(currentConversation) { current ->
                val latestNode = current.getMessageNodeByMessageId(messageId) ?: revisionUnavailable()
                if (latestNode.currentMessage.id != messageId ||
                    expectedSummary != null && latestNode.currentMessage.toRawText() != expectedSummary
                ) revisionUnavailable()
                val summaryIndex = current.messageNodes.indexOf(latestNode)
                val dependent = if (body.text == latestNode.currentMessage.toRawText()) current
                    else current.markDependentSummaries(summaryIndex)
                val updated = dependent.messageNodes.map { node ->
                    if (node.id != latestNode.id) node else node.copy(messages = node.messages.map {
                        if (it.id == messageId) it.copy(parts = listOf(body), cliHistoryStatus = "manual") else it
                    })
                }
                current.copy(messageNodes = updated)
            }
            return
        }
        if (nativeEdit) {
            if (originalNode?.currentMessage?.id != messageId || currentConversation.isAgyLocalCommand(messageId)) {
                revisionUnavailable()
            }
            extractAgyEditedFragments(originalNode.currentMessage, editedParts) ?: revisionUnavailable()
            val removed = mutableSetOf<Uuid>()
            var revisedBranch: String? = null
            saveAgyRevision(currentConversation, removed, revokeAffectedCheckpoints) { current ->
                val latestNode = current.getMessageNodeByMessageId(messageId) ?: revisionUnavailable()
                if (latestNode.currentMessage.id != messageId ||
                    (expectedNodeId != null && latestNode.id != expectedNodeId)
                ) revisionUnavailable()
                val extracted = extractAgyEditedFragments(latestNode.currentMessage, editedParts) ?: revisionUnavailable()
                val settings = settingsStore.settingsFlow.value
                val assistant = settings.getAssistantById(current.assistantId) ?: revisionUnavailable()
                val parts = extracted.map { UIMessagePart.Text(it) }
                val revised = if (current.cliSession?.isFreehandAgy == true) parts
                    else tavernInput.processEdit(parts, assistant, settings, activeCharacterOf(current, settings))
                val fragments = revised.filterIsInstance<UIMessagePart.Text>().map { it.text }
                val updated = current.editAgyText(messageId, fragments.joinToString(""),
                    fragments.takeIf { it.size > 1 }.orEmpty())
                val affected = current.affectedByEdit(messageId, updated.getMessageNodeByMessageId(messageId)?.currentMessage)
                if (expectedAffectedCheckpoints != null &&
                    expectedAffectedCheckpoints != affected.map { it.currentMessage.id }
                ) revisionUnavailable()
                if (affected.isEmpty()) {
                    if (onSavedBranch != null) revisedBranch = updated.selectedBranch
                    return@saveAgyRevision updated
                }
                if (revokeAffectedCheckpoints && expectedAffectedCheckpoints != null) {
                    affected.filterNot { it.currentMessage.cliHistoryStatus == "manual" }
                        .forEach { checkpoint -> checkpoint.messages.mapTo(removed) { it.id } }
                }
                val revisedChat = updated.markDependentSummaries(current.messageNodes.indexOf(latestNode))
                revisedChat.copy(messageNodes = revisedChat.messageNodes.filterNot { it.currentMessage.id in removed }).also {
                    if (onSavedBranch != null) revisedBranch = it.selectedBranch
                }
            }
            revisedBranch?.let { onSavedBranch?.invoke(it) }
            return
        }
        val parts = collectAttachments(editedParts)
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(currentConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val isCli = currentConversation.cliSession != null
        val freehand = currentConversation.cliSession?.isFreehandAgy == true || !isCli && freehandWorkspace(assistant) != null
        val edited = if (freehand) DiceRecord.strip(parts)
            else tavernInput.processEdit(parts, assistant, settings, activeCharacterOf(currentConversation, settings))
        val strippedEdited = if (currentConversation.cliSession?.agentId == CliAgent.AGY) CliInput.stripAgyCommand(edited) else edited
        val processedParts = if (freehand) strippedEdited else importAttachmentsIntoScope(strippedEdited, currentConversation, assistant)
        var editedNode: Uuid? = null
        var editedBranch: String? = null
        persistConversationUpdate(conversationId, invalidateOverflow = true) { latest ->
            requireSelection(latest)
            val (updatedNodes, edited) = applyEditedMessageNodes(latest.messageNodes, messageId, processedParts, isCli)
            if (!edited) {
                if (failIfMissing) throw NotFoundException("Message not found")
                return@persistConversationUpdate null
            }
            val affected = if (revokeAffectedCheckpoints) {
                affectedCheckpointsForMessage(latest.messageNodes, messageId).mapTo(HashSet()) { it.id }
            } else emptySet()
            val updated = latest.copy(messageNodes = updatedNodes.filterNot { it.id in affected })
            editedNode = latest.getMessageNodeByMessageId(messageId)?.id
            if (onSavedBranch != null) editedBranch = updated.selectedBranch
            val selection = updatedNodes.firstOrNull { it.id == editedNode }?.currentMessage?.id
            if (!isCli && !freehand && selection != null) updated.inheritScriptState(messageId, selection) else updated
        }
        editedBranch?.let { onSavedBranch?.invoke(it) }
        editedNode?.let { sessions[conversationId]?.tavernChat?.historyChanged("message_edited", it) }
    }

    /**
     * 重掷最新一条用户消息的骰子：按会话现在选用的骰子重新掷，结果作为这条用户消息的新分支，
     * 再像重新生成一样生成回复（后面已有回复时新回复成为另一个分支，旧回复保留）。
     * CLI 会话不留分支：和 CLI 的编辑、重新生成一样原地换成新消息，截掉后面的回复再跑一轮。
     * 会话必须空闲；重掷、建分支、生成在同一个生成任务里做完。
     */
    fun rerollDice(
        conversationId: Uuid, messageId: Uuid, siwcPermit: SiwcPermit? = null, operationId: Uuid? = null,
        repaired: List<UIMessagePart>? = null,
    ) {
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
            val running = activeRegenerations[conversationId]
            if (running?.reroll == true && running.question == messageId) return
            requireIdle(session, conversationId)
            val conversation = session.state.value
            val cli = conversation.cliSession
            val messages = conversation.currentMessages
            val index = messages.indexOfLast { it.role == MessageRole.USER && !it.isContextCheckpoint &&
                (cli?.agentId != CliAgent.AGY || !conversation.isAgyLocalCommand(it.id)) }
            val message = messages.getOrNull(index)
            require(message?.id == messageId && !message.literalInput) { "Only the latest user message can be rerolled" }
            val nodeId = conversation.getMessageNodeByMessageId(messageId)?.id
            val settings = settingsStore.settingsFlow.value
            val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
            val dice = DiceRecord.selected(assistant, settings, conversation.diceIds)
            check(dice.isNotEmpty()) { "No dice are selected for this conversation" }
            if (cli?.agentId == CliAgent.AGY) {
                activeRegenerations[conversationId] = Regeneration(conversation, messageId, emptySet(),
                    operationId ?: Uuid.random(), messageId, reroll = true)
            }

            val job = launchGenerationJob(conversationId) {
                try {
                    session.discardMessageRun()
                    clearConversationErrors(conversationId)
                    session.replyMessageId.value = null
                    val model = cli?.let(::cliVirtualModel)
                        ?: settings.findModelById(assistant.chatModelId ?: settings.chatModelId) ?: Model()
                    val rolled = tavernInput.processReroll(
                        variableOverrides = ContextJournal.policy(conversationId).variables,
                        parts = repaired ?: message.parts,
                        dice = dice,
                        assistant = assistant,
                        settings = settings,
                        model = model,
                        conversationId = conversationId,
                        metadata = conversation.tavernMetadata,
                        history = ContextJournal.policy(conversationId).project(conversation.copy(
                            messageNodes = conversation.messageNodes.take(index),
                        )).currentMessages.afterContextClear(),
                        ownMacros = RikkihubMacros.resolvers(context, settings, model, assistant),
                        character = activeCharacterOf(conversation, settings),
                    )
                    if (cli?.agentId == CliAgent.AGY) {
                        val (nodes, edited) = applyEditedMessageNodes(
                            conversation.messageNodes, messageId, rolled.parts, isCli = false,
                            dice = DiceRecord.of(rolled.parts).orEmpty(),
                        )
                        if (!edited) throw MutationConflictException("CLI request changed")
                        val candidate = conversation.copy(
                            messageNodes = nodes.take(index + 1),
                            tavernMetadata = rolled.metadata ?: conversation.tavernMetadata,
                        )
                        replaceCliReply(session, conversation, candidate, retry = false, regenerate = false, rolledGlobals = rolled.globalVariables)
                        _generationDoneFlow.emit(conversationId)
                        return@launchGenerationJob
                    }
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
                        regenerateAfterUserMessage(conversationId, updated, rerolled, siwcPermit = siwcPermit)
                    }
                    _generationDoneFlow.emit(conversationId)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (cli?.agentId != CliAgent.AGY) session.messageQueue.pause()
                    addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
                }
            }
            if (cli?.agentId == CliAgent.AGY) trackRegeneration(conversationId, job)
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

        val forkFiles = mutableMapOf<String, String>()
        val agy = currentConversation.cliSession?.agentId == CliAgent.AGY
        val copiedNodes = withContext(Dispatchers.IO) { currentConversation.messageNodes
            .subList(0, targetNodeIndex + 1)
            .map { node ->
                node.copy(
                    id = Uuid.random(),
                    messages = node.messages.map { message ->
                        message.copy(
                            parts = message.parts.map { part ->
                                if (!agy || part.agyFileUrl == null) part.copyWithForkedFileUrl(forkFiles) else {
                                    val file = resolveSafeLocalFile(checkNotNull(part.agyFileUrl), listOf(filesManager.uploadDir()))
                                    val actual = file?.let { runCatching { it.attachmentDigest() }.getOrNull() }
                                    val previous = part.agyFileDigest
                                    if (actual == null || previous != null && previous != actual) part
                                    else part.identifiedFile(actual).copyWithForkedFileUrl(forkFiles)
                                }
                            }
                        )
                    }
                )
            }
        }

        val existingTitles = conversationRepo.getConversationTitlesOfAssistant(currentConversation.assistantId)
        val settings = settingsStore.settingsFlow.first()
        val forkRemote = isRemoteWorkspace(settings.getAssistantById(currentConversation.assistantId)?.workspaceId)
        val baseForkConversation = createForkConversation(
            currentConversation,
            copiedNodes,
            existingTitles,
            remoteWorkspace = forkRemote,
        )
        val forkConversation = if (!forkRemote && agy) {
            prepareForkedAgySession(currentConversation, baseForkConversation, targetNodeIndex, copiedNodes)
        } else baseForkConversation

        codex?.sessions?.inherit(conversationId.toString(), forkConversation.id.toString())
        saveConversation(forkConversation.id, forkConversation)
        boardRepository.copyForFork(
            sourceConversationId = conversationId.toString(),
            forkConversationId = forkConversation.id.toString(),
            assistantId = currentConversation.assistantId.toString(),
            pathMessageIds = forkConversation.currentMessages.map { it.id.toString() },
        )
        // 复制过来的轮次由原对话负责整理
        memoryConsolidationScheduler.onConversationForked(forkConversation)
        return forkConversation
    }

    private suspend fun prepareForkedAgySession(
        source: Conversation,
        fork: Conversation,
        targetNodeIndex: Int,
        copiedNodes: List<MessageNode>,
    ): Conversation {
        val srcCli = source.cliSession ?: return fork
        val srcSid = srcCli.acpSessionId ?: return fork
        if (srcCli.agentId != CliAgent.AGY || srcCli.needsHistorySeed || !ownsAgyHistory(source)) return fork
        val host = srcCli.hostKey ?: return fork
        val hostBinding = cliHostBinding(host)
        val policy = ContextJournal.cliPolicy(source.id, srcCli.agentId)
        val projectedSrc = policy.project(source).withoutProjectHistory().withoutPendingHistory()
        val forkSliceOrig = source.messageNodes.subList(0, targetNodeIndex + 1)
        val forkSliceNodeIds = forkSliceOrig.mapTo(hashSetOf()) { it.id.toString() }
        val forkSliceNonCmd = forkSliceOrig.withoutLocalCommands()
        val targetNode = forkSliceOrig.last()
        val carriedByQuestion = srcCli.agyCarriedByQuestion
        val carriedNodeIds = carriedByQuestion.values.flatten().toSet()
        val carriedMsgIds = srcCli.agyCarried
        fun isNativeHostUser(node: MessageNode): Boolean =
            node.role == MessageRole.USER &&
                !node.currentMessage.isContextCheckpoint &&
                node.currentMessage.cliHistoryStatus != "unsent" &&
                node.id.toString() !in carriedNodeIds &&
                node.currentMessage.id.toString() !in carriedMsgIds

        val splitCarriedHost = carriedByQuestion.entries.firstOrNull { (hostId, list) ->
            targetNode.id.toString() in list && hostId !in forkSliceNodeIds
        }
        val forkEndsOnAnsweredUser = splitCarriedHost == null &&
            targetNode.role == MessageRole.USER &&
            targetNode.currentMessage.cliHistoryStatus != "unsent" &&
            isNativeHostUser(targetNode) &&
            source.messageNodes.getOrNull(targetNodeIndex + 1)?.role == MessageRole.ASSISTANT

        val resetToUnsentSourceIds: Set<Uuid> = when {
            splitCarriedHost != null -> splitCarriedHost.value
                .filter { it in forkSliceNodeIds }
                .mapNotNullTo(linkedSetOf()) { Uuid.parseOrNull(it) }
            forkEndsOnAnsweredUser -> buildSet {
                add(targetNode.id)
                carriedByQuestion[targetNode.id.toString()].orEmpty()
                    .mapNotNullTo(this) { Uuid.parseOrNull(it) }
            }
            else -> emptySet()
        }
        val forkNodes = if (resetToUnsentSourceIds.isEmpty()) fork.messageNodes else {
            fork.messageNodes.mapIndexed { idx, node ->
                if (source.messageNodes[idx].id !in resetToUnsentSourceIds) node
                else node.copy(messages = node.messages.map {
                    if (it.id == node.currentMessage.id) it.copy(cliHistoryStatus = "unsent") else it
                })
            }
        }
        val baseFork = fork.copy(messageNodes = forkNodes)

        val layout = AgyHistoryEdit(projectedSrc, projectedSrc, omitLastQuestion = false)
        val sourceBusy = acpSessionManager?.let {
            it.isRunning(source.id) || it.runningCommands(source.id)
        } == true

        suspend fun stageFromSource(allowTrailingAppends: Boolean): Conversation {
            val sourceLinux = withContext(Dispatchers.IO) {
                if (srcCli.agyRevision == null) workspaceRepository.localLinuxDir(host)
                else agyRevisions.linux(source.id, srcCli)
            } ?: throw AgyRevisionStore.MissingNativeSessionException("Source AGY directory unavailable")
            return withContext(Dispatchers.IO) {
                val window = if (srcCli.agyRevision != null) {
                    agyRevisions.verifyReplayPrefix(
                        sourceLinux,
                        srcSid,
                        checkNotNull(srcCli.agyRevisionProof),
                        allowTrailingAppends = allowTrailingAppends,
                    )
                    agyRevisions.window(source.id, srcCli)
                } else null
                val turns = agyRevisions.userTurns(
                    sourceLinux,
                    srcSid,
                    window,
                    allowTrailingAppends = allowTrailingAppends,
                )
                val keepTurns = when {
                    splitCarriedHost != null -> {
                        val hostNode = source.messageNodes.firstOrNull { it.id.toString() == splitCarriedHost.key }
                            ?: return@withContext baseFork.copy(cliSession = srcCli.reset().copy(needsHistorySeed = false))
                        layout.turnsBefore(hostNode.currentMessage.id, turns)
                    }
                    forkEndsOnAnsweredUser -> layout.turnsBefore(targetNode.currentMessage.id, turns)
                    else -> {
                        val lastNativeUser = forkSliceNonCmd.lastOrNull(::isNativeHostUser)
                        if (lastNativeUser == null) 0 else layout.turnsBefore(lastNativeUser.currentMessage.id, turns) + 1
                    }
                }
                if (keepTurns <= 0) {
                    return@withContext baseFork.copy(
                        cliSession = srcCli.reset().copy(needsHistorySeed = false),
                    )
                }
                val entries = layout.nativeRows(turns, false) { error("Unchanged history") }
                val nodeIdMap = source.messageNodes.subList(0, targetNodeIndex + 1)
                    .map { it.id }.zip(copiedNodes.map { it.id }).toMap()
                val resetForkNodeIds = resetToUnsentSourceIds.mapNotNullTo(hashSetOf()) { nodeIdMap[it]?.toString() }
                val resetForkMsgIds = forkNodes.filter { it.id.toString() in resetForkNodeIds }
                    .flatMap { it.messages }.mapTo(hashSetOf()) { it.id.toString() }
                val keptMsgIds = forkNodes.flatMap { it.messages }.mapTo(hashSetOf()) { it.id.toString() } - resetForkMsgIds
                val keptNodeIds = forkNodes.mapTo(hashSetOf()) { it.id.toString() } - resetForkNodeIds
                val mappedFirst = srcCli.agyFirstNode?.let { Uuid.parseOrNull(it) }?.let { nodeIdMap[it]?.toString() }
                    ?.takeIf { it in keptNodeIds }
                    ?: forkNodes.withoutLocalCommands().firstOrNull {
                        it.role == MessageRole.USER && !it.currentMessage.isContextCheckpoint && it.id.toString() in keptNodeIds
                    }?.id?.toString()
                val mappedOwners = srcCli.agyQuestionByAnswer.mapNotNull { (ans, q) ->
                    val newAns = Uuid.parseOrNull(ans)?.let { nodeIdMap[it]?.toString() } ?: return@mapNotNull null
                    val newQ = Uuid.parseOrNull(q)?.let { nodeIdMap[it]?.toString() } ?: return@mapNotNull null
                    if (newAns !in keptNodeIds || newQ !in keptNodeIds) return@mapNotNull null
                    newAns to newQ
                }.toMap()
                val mappedCarriedByQuestion = buildMap<String, List<String>> {
                    for ((hostId, list) in carriedByQuestion) {
                        val newHost = Uuid.parseOrNull(hostId)?.let { nodeIdMap[it]?.toString() }
                            ?.takeIf { it in keptNodeIds } ?: continue
                        val newList = list.mapNotNull { cid ->
                            Uuid.parseOrNull(cid)?.let { nodeIdMap[it]?.toString() }?.takeIf { it in keptNodeIds }
                        }
                        if (newList.isNotEmpty()) put(newHost, newList)
                    }
                }
                val forkCarried = srcCli.agyCarried.filterTo(mutableSetOf()) { it in keptMsgIds }
                val forkPartly = srcCli.agyPartlyCarried.filterTo(mutableSetOf()) { it in keptMsgIds }
                val provisionalCli = srcCli.copy(
                    acpSessionId = srcSid,
                    agyForkFromSid = srcSid,
                    agyRevision = null,
                    agyRevisionPending = true,
                    agyRevisionProof = null,
                    agyFirstNode = mappedFirst,
                    agyHistoryCopies = emptyMap(),
                    agyQuestionByAnswer = mappedOwners,
                    agyCarried = forkCarried,
                    agyCarriedByQuestion = mappedCarriedByQuestion,
                    agyPartlyCarried = forkPartly,
                    agyOmitted = emptySet(),
                    agyPreviousSid = null,
                    agyPendingTurn = null,
                    agyVariableChange = null,
                    agyRestoreStamp = null,
                    agyUnsettled = emptyList(),
                    localBinding = baseFork.cliBinding(hostBinding, srcSid),
                    needsHistorySeed = false,
                    lastPromptTokens = null,
                )
                val revKey = agyRevisions.prepareFork(
                    sourceId = source.id,
                    targetId = fork.id,
                    sourceCli = srcCli,
                    targetCli = provisionalCli,
                    sourceLinux = sourceLinux,
                    entries = entries,
                    keepTurns = keepTurns,
                    allowTrailingAppends = allowTrailingAppends,
                )
                val stagedCli = provisionalCli.copy(agyRevision = revKey)
                val proof = agyRevisions.replayProof(agyRevisions.linux(fork.id, stagedCli), srcSid)
                val forkHistory = baseFork.withoutPendingHistory().cliHistoryMessages()
                    .withoutOldProjectCalls().filterNot(stagedCli::awaitingHistory)
                baseFork.copy(
                    cliSession = stagedCli.copy(
                        agyRevisionProof = proof,
                        historyFingerprint = CliPrompts.historyFingerprint(forkHistory),
                    ),
                )
            }
        }

        // Read-only snapshot first: never kill or preempt a busy source session, never sleep-retry,
        // and never silently return a reset empty baseFork on transient auxiliary file or checkpoint races.
        var lastError: Exception? = null
        try {
            return stageFromSource(allowTrailingAppends = sourceBusy)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (missing: AgyRevisionStore.MissingNativeSessionException) {
            if (!sourceBusy) {
                Log.w(TAG, "Source AGY native DB absent for fork ${fork.id}", missing)
                return baseFork
            }
            lastError = missing
        } catch (concurrent: AgyRevisionStore.ConcurrentNativeWriteException) {
            // Snapshot observed an actual SQLite checkpoint/WAL rotation mid-copy.
            // Re-read immediately once against the newly committed DB (no fixed sleep).
            lastError = concurrent
            try {
                return stageFromSource(allowTrailingAppends = sourceBusy)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (secondConcurrent: AgyRevisionStore.ConcurrentNativeWriteException) {
                lastError = secondConcurrent
                val sourceSession = sessions[source.id]
                if (sourceBusy && sourceSession != null) {
                    // Event-driven wait for the active source turn's stable commit, using our frozen prefix.
                    sourceSession.generationJob.first { it == null }
                    try {
                        return stageFromSource(allowTrailingAppends = false)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        lastError = error
                    }
                }
            } catch (error: Exception) {
                lastError = error
            }
        } catch (error: Exception) {
            lastError = error
        }
        if (!sourceBusy) {
            try {
                acpSessionManager?.retireForRevision(source.id, srcSid)
                return stageFromSource(allowTrailingAppends = false)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (missing: AgyRevisionStore.MissingNativeSessionException) {
                Log.w(TAG, "Source AGY native DB absent after idle flush for fork ${fork.id}", missing)
                return baseFork
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw IllegalStateException(
            "Unable to prepare isolated native fork prefix for ${fork.id}",
            lastError,
        )
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int,
        expectedCurrentId: Uuid? = null,
        expectedTargetId: Uuid? = null,
        revokeAffectedCheckpoints: Boolean = false,
        expectedAffectedCheckpoints: List<Uuid>? = null,
    ) {
        val session = getOrCreateSession(conversationId)
        val source = session.state.value
        if (usesAgyRevision(source)) {
            val node = source.messageNodes.singleOrNull { it.id == nodeId } ?: revisionUnavailable()
            val target = node.messages.getOrNull(selectIndex) ?: revisionUnavailable()
            if (expectedCurrentId != null && expectedCurrentId != node.currentMessage.id ||
                expectedTargetId != null && expectedTargetId != target.id
            ) revisionUnavailable()
            if (node.selectIndex == selectIndex) return
            if (source.isAgyLocalCommand(node.currentMessage.id)) revisionUnavailable()
            val removed = mutableSetOf<Uuid>()
            saveAgyRevision(source, removed, revokeAffectedCheckpoints) { current ->
                val affected = current.affectedByEdit(node.currentMessage.id, target)
                if (expectedAffectedCheckpoints != null && expectedAffectedCheckpoints != affected.map { it.currentMessage.id }) {
                    revisionUnavailable()
                }
                if (revokeAffectedCheckpoints) {
                    if (expectedCurrentId == null || expectedTargetId == null || expectedAffectedCheckpoints == null) revisionUnavailable()
                    affected.filterNot { it.currentMessage.cliHistoryStatus == "manual" }
                        .forEach { checkpoint -> checkpoint.messages.mapTo(removed) { it.id } }
                }
                val base = if (affected.isEmpty()) current else current.markDependentSummaries(current.messageNodes.indexOf(node))
                base.copy(messageNodes = base.messageNodes.mapNotNull {
                    when {
                        it.id == nodeId -> it.copy(selectIndex = selectIndex)
                        it.currentMessage.id in removed -> null
                        else -> it
                    }
                })
            }
            return
        }
        if (revokeAffectedCheckpoints || expectedAffectedCheckpoints != null) revisionUnavailable()
        val switched = session.withPersistence {
            if (cliReplacements.containsKey(session)) throw ConversationBusyException(conversationId.toString(), listOf("GENERATING"))
            val targetNode = session.state.value.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw NotFoundException("Message node not found")
            if (expectedCurrentId != null || expectedTargetId != null) {
                val queue = session.messageQueue.state.value
                requireIdle(session, conversationId, allowQueued = queue.paused && queue.messages.any { !it.matchesBranch(source) })
                if (specialistApprovals.pending.value.any { it.conversationId == conversationId.toString() }) {
                    throw ConversationBusyException(conversationId.toString(), listOf("PENDING_APPROVAL"))
                }
                if (expectedCurrentId != targetNode.currentMessage.id || targetNode.messages.getOrNull(selectIndex)?.id != expectedTargetId) {
                    throw MutationConflictException("Reply versions changed. Refresh and try again.")
                }
            }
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
        session.tavernChat?.historyChanged("message_swiped", nodeId)
        withContext(Dispatchers.IO) { FreehandTranscriptStore.clear(context.noBackupFilesDir, conversationId.toString()) }
        // claudelife：切换分支 → 旧基线不再适用即停止保活。
        revalidateCacheWarm(conversationId)

        // 惰性复核：切到的分支可能带着失联 CLI 残卡或 gate 事件后未修的 pending。
        scheduleStaleCliCleanup(conversationId)
        scheduleWorkspacePendingRepair(conversationId, "message node selected")

        // 切换分支可能解除工具审批阻塞，重新检查队列。
        dispatchNextQueuedMessage(conversationId)
    }

    @kotlinx.serialization.Serializable
    private data class DeletedRow(val index: Int, val value: MessageNode, val source: String? = null)

    @kotlinx.serialization.Serializable
    private data class DeletedMessageRows(
        val conversation: Uuid,
        val generation: Long,
        val assistant: Uuid,
        val rows: List<DeletedRow>,
        val after: Map<Uuid, MessageNode>,
        val order: List<Uuid>,
        val expires: Long,
        val agy: Boolean = true,
        val beforeCli: ConversationCliSession? = null,
        val afterCli: ConversationCliSession? = null,
    )

    private fun rememberDeletion(before: Conversation, result: Conversation, removed: Set<Uuid>): Uuid {
        val after = result.messageNodes.associateBy { it.id }
        val changedRows = before.messageNodes.mapIndexedNotNull { position, original ->
            if (original == after[original.id]) null else DeletedRow(position, original,
                if (original.currentMessage.isContextCheckpoint) before.messageNodes.summarySource(position) else null)
        }
        val token = Uuid.random()
        val isAgy = usesAgyRevision(before)
        val undo = DeletedMessageRows(
            before.id, before.generation, before.assistantId, changedRows,
            changedRows.mapNotNull { row -> after[row.value.id]?.let { it.id to it } }.toMap(),
            before.messageNodes.map { it.id }, System.currentTimeMillis() + 30_000L, isAgy,
            beforeCli = before.cliSession.takeIf { isAgy },
            afterCli = result.cliSession.takeIf { isAgy },
        )
        messageDeletions[token] = undo
        appScope.launch(Dispatchers.IO) {
            runCatching { agyRevisions.saveUndo(undo.conversation, token, undo.expires, JsonInstant.encodeToString(undo)) }
                .onFailure { Log.w(TAG, "Keeping undo in this session", it) }
            delay((undo.expires - System.currentTimeMillis()).coerceAtLeast(0L))
            val expired = messageDeletions.remove(token)
            agyRevisions.removeUndo(undo.conversation, token, undo.expires)
            if (expired != null) {
                chatToolFactory.creatorSkill?.expireReplies(undo.conversation, removed)
                if (expired.beforeCli?.agyRevision != null) {
                    sessions[undo.conversation]?.state?.value?.let { pruneAgyHistory(it) }
                }
            }
        }
        return token
    }

    suspend fun undoMessageDeletion(conversationId: Uuid, token: Uuid) {
        val undo = messageDeletions[token] ?: withContext(Dispatchers.IO) {
            agyRevisions.readUndo(conversationId, token)?.let { JsonInstant.decodeFromString<DeletedMessageRows>(it) }
        }
        if (undo == null || undo.expires < System.currentTimeMillis() || undo.conversation != conversationId) {
            throw MutationConflictException(context.getString(R.string.history_restore_expired))
        }
        fun restore(current: Conversation): Conversation {
            var nodes = current.messageNodes.toMutableList()
            for ((index, old, dependencies) in undo.rows) {
                val existing = nodes.indexOfFirst { it.id == old.id }
                val after = undo.after[old.id]
                val live = nodes.getOrNull(existing)
                val position = if (existing >= 0) existing else {
                    val next = undo.order.drop(index + 1).firstNotNullOfOrNull { id ->
                        nodes.indexOfFirst { it.id == id }.takeIf { it >= 0 }
                    }
                    next ?: (undo.order.take(index).asReversed().firstNotNullOfOrNull { id ->
                        nodes.indexOfFirst { it.id == id }.takeIf { it >= 0 }
                    }?.plus(1) ?: 0)
                }
                if (dependencies != null) {
                    if (live?.currentMessage?.id != after?.currentMessage?.id ||
                        live?.currentMessage?.parts != after?.currentMessage?.parts ||
                        live?.currentMessage?.cliHistoryStatus != after?.currentMessage?.cliHistoryStatus) continue
                    val restored = if (live == null) old else live.copy(messages = live.messages.map { message ->
                        if (message.id == old.currentMessage.id) message.copy(cliHistoryStatus = old.currentMessage.cliHistoryStatus)
                        else message
                    })
                    if (live == null) nodes.add(position, restored) else nodes[position] = restored
                    if (nodes.summarySource(position) != dependencies && !old.currentMessage.isClearContextCheckpoint) {
                        nodes[position] = restored.copy(messages = restored.messages.map {
                            if (it.id == restored.currentMessage.id) it.copy(cliHistoryStatus = "stale") else it
                        })
                    }
                    continue
                }
                if (live == null) {
                    if (after == null) nodes.add(position, old) else {
                        // Other candidates may have been removed separately since this deletion.
                        val removed = old.messages.filter { m -> after.messages.none { it.id == m.id } }
                        if (removed.isNotEmpty()) nodes.add(position, old.copy(messages = removed, selectIndex = 0))
                    }
                } else {
                    val versions = live.messages.toMutableList()
                    old.messages.forEachIndexed { i, message ->
                        if (after?.messages?.any { it.id == message.id } != true && versions.none { it.id == message.id }) {
                            versions.add(i.coerceAtMost(versions.size), message)
                        }
                    }
                    val choose = if (after != null && live.currentMessage.id == after.currentMessage.id &&
                        live.currentMessage.parts == after.currentMessage.parts) old.currentMessage.id else live.currentMessage.id
                    val selected = versions.indexOfFirst { it.id == choose }.takeIf { it >= 0 }
                        ?: versions.indexOfFirst { it.id == live.currentMessage.id }
                    nodes[position] = live.copy(messages = versions, selectIndex = selected)
                }
                if (!undo.agy) continue
                val restored = current.copy(messageNodes = nodes)
                if (live?.currentMessage?.id != nodes[position].currentMessage.id &&
                    !restored.isAgyLocalCommand(nodes[position].currentMessage.id)
                ) nodes = restored.markDependentSummaries(position).messageNodes.toMutableList()
            }
            return current.copy(messageNodes = nodes)
        }
        withConversationSession(conversationId) { session ->
            initializeSession(session)
            if (undo.agy) {
                val source = session.state.value
                if (undo.generation != source.generation || undo.assistant != source.assistantId || !usesAgyRevision(source)) {
                    revisionUnavailable()
                }
                val beforeCli = undo.beforeCli
                val canDirectRestore = beforeCli != null &&
                    source.cliSession == undo.afterCli &&
                    beforeCli.acpSessionId != null &&
                    (beforeCli.agyRevision == null || withContext(Dispatchers.IO) {
                        runCatching {
                            val dir = agyRevisions.linux(conversationId, beforeCli)
                            dir.isDirectory && beforeCli.agyRevisionProof != null && run {
                                agyRevisions.verifyReplayPrefix(dir, beforeCli.acpSessionId, beforeCli.agyRevisionProof)
                                true
                            }
                        }.getOrDefault(false)
                    })
                if (canDirectRestore && beforeCli != null) {
                    session.cliChoiceMutex.withLock {
                        session.withPersistence {
                            val current = session.state.value
                            requireIdle(session, conversationId, allowQueued = true, allowCliChoices = true)
                            if (current.generation != undo.generation || current.assistantId != undo.assistant ||
                                current.cliSession != undo.afterCli
                            ) revisionUnavailable()
                            if (current.cliSession?.agyRevision != beforeCli.agyRevision) {
                                current.cliSession?.acpSessionId?.let { sid ->
                                    acpSessionManager?.retireForRevision(conversationId, sid)
                                }
                            }
                            val settings = settingsStore.settingsFlow.first()
                            val restored = restore(current).copy(cliSession = beforeCli).fillModelSnapshots(settings)
                            withContext(NonCancellable) {
                                val version = try {
                                    conversationRepo.updateConversation(restored)
                                } catch (conflict: MutationConflictException) {
                                    val durable = conversationRepo.managedRow(current.id) ?: throw conflict
                                    if (durable.deletedAt != null || durable.generation != current.generation) throw conflict
                                    conversationRepo.updateConversation(
                                        restored.copy(
                                            revision = durable.revision,
                                            collaborationOverride = durable.collaborationOverride,
                                            subagents = durable.subagents,
                                        ),
                                    )
                                }
                                synchronized(session) {
                                    invalidateOverflowRetryLocked(session)
                                    session.updateState {
                                        it.copy(
                                            messageNodes = restored.messageNodes,
                                            cliSession = restored.cliSession,
                                            revision = version.revision,
                                        )
                                    }
                                }
                                ContextJournal.followAgySelection(current, restored)
                            }
                        }
                    }
                    revalidateCacheWarm(conversationId)
                } else {
                    saveAgyRevision(source) { restore(it) }
                }
            } else {
                persistConversationUpdate(conversationId, invalidateOverflow = true) { current ->
                    requireIdle(session, conversationId)
                    if (current.generation != undo.generation || usesAgyRevision(current)) {
                        throw MutationConflictException(context.getString(R.string.history_edit_changed))
                    }
                    restore(current)
                }
            }
        }
        messageDeletions.remove(token)
        withContext(Dispatchers.IO) { agyRevisions.removeUndo(conversationId, token, undo.expires) }
        if (undo.agy) {
            sessions[conversationId]?.state?.value?.let { pruneAgyHistory(it) }
        }
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
        revokeAffectedCheckpoints: Boolean = false,
        deleteVersion: Boolean? = null,
        expectedSelection: Uuid? = null,
        expectedAffectedCheckpoints: List<Uuid>? = null,
    ): Uuid? {
        val removed = mutableSetOf(messageId)
        val flow = getConversationFlow(conversationId)
        val retire = work?.beforeMessageDeletion(conversationId)
        val source = flow.value
        val node = source.getMessageNodeByMessageId(messageId)
        val agyCli = source.cliSession
        if (usesAgyRevision(source) && node != null) {
            if (expectedSelection != null && node.currentMessage.id != expectedSelection ||
                deleteVersion != null && deleteVersion != (node.messages.size > 1)
            ) revisionUnavailable()
            var beforeSnapshot = source
            var resultSnapshot = source
            saveAgyRevision(
                source,
                removed,
                revokeAffectedCheckpoints,
                protectRevisions = setOfNotNull(source.cliSession?.agyRevision),
                onCommitted = { resultSnapshot = it },
            ) { current ->
                val latestNode = current.getMessageNodeByMessageId(messageId) ?: revisionUnavailable()
                if (expectedSelection != null && latestNode.currentMessage.id != expectedSelection ||
                    deleteVersion != null && deleteVersion != (latestNode.messages.size > 1)
                ) revisionUnavailable()
                val remaining = latestNode.messages.filterNot { it.id == messageId }
                val alternative = remaining.getOrNull(latestNode.selectIndex) ?: remaining.lastOrNull()
                val dependencies = current.affectedByEdit(messageId, alternative)
                if (revokeAffectedCheckpoints && expectedAffectedCheckpoints != null &&
                    dependencies.map { it.currentMessage.id } != expectedAffectedCheckpoints
                ) revisionUnavailable()
                val index = current.messageNodes.indexOf(latestNode)
                val before = current.markShellBeforeRemoval(index)
                val selected = latestNode.currentMessage.id == messageId
                val base = if (selected && (dependencies.isNotEmpty() || latestNode.currentMessage.activeCheckpoint)) before.markDependentSummaries(index) else before
                val updated = if (latestNode.messages.size > 1) base.afterAgyVersionDeletion(messageId) ?: revisionUnavailable()
                    else base.copy(messageNodes = base.messageNodes.filterNot { it.id == latestNode.id })
                val affected = if (revokeAffectedCheckpoints && selected) {
                    dependencies.filterNot { it.currentMessage.cliHistoryStatus == "manual" }.mapTo(HashSet()) { it.id }
                } else emptySet()
                val result = updated.copy(messageNodes = updated.messageNodes.filterNot {
                    if (it.id !in affected) return@filterNot false
                    it.messages.mapTo(removed) { message -> message.id }
                    true
                })
                beforeSnapshot = before
                resultSnapshot = result
                result
            }
            val token = rememberDeletion(beforeSnapshot, resultSnapshot, removed)
            retire?.invoke()
            return token
        }
        var deletion: Pair<Conversation, Conversation>? = null
        persistConversationUpdate(conversationId, invalidateOverflow = true, deletedMessageIds = removed) { latest ->
            if (agyCli?.agyRevision != null && (latest.generation != source.generation || latest.cliSession != agyCli ||
                    latest.messageNodes != source.messageNodes || sessions[conversationId]?.getJob() != null)
            ) revisionUnavailable()
            val updated = buildConversationAfterMessageDelete(latest, messageId)
            if (updated == null) {
                if (failIfMissing) throw NotFoundException("Message not found")
                return@persistConversationUpdate null
            }
            val result = if (!revokeAffectedCheckpoints) updated else {
                val affected = affectedCheckpointsForMessage(latest.messageNodes, messageId).mapTo(HashSet()) { it.id }
                updated.copy(messageNodes = updated.messageNodes.filterNot { node ->
                    if (node.id !in affected) return@filterNot false
                    node.messages.mapTo(removed) { it.id }
                    true
                })
            }
            deletion = latest to result
            result
        }
        val token = deletion?.let { (before, result) -> rememberDeletion(before, result, removed) }
        retire?.invoke()
        return token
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

    private fun UIMessagePart.copyWithForkedFileUrl(copies: MutableMap<String, String> = mutableMapOf()): UIMessagePart {
        fun copyLocalFileIfNeeded(url: String): String {
            if (!url.startsWith("file:")) return url
            val contentKey = agyFileDigest?.let { "${this::class.simpleName}:$it:${url.substringAfterLast('.', "")}" }
            return copies.getOrPut(contentKey ?: url) {
                filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()?.toString() ?: url
            }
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

    private suspend fun saveQubaguChange(
        id: Uuid, messageId: Uuid, transform: (UIMessage) -> UIMessage,
    ) {
        val source = getConversationFlow(id).value
        if (!usesAgyRevision(source)) {
            updateConversationNodeMessage(id, messageId, transform)
            saveConversation(id, getConversationFlow(id).value)
            return
        }
        val node = source.getMessageNodeByMessageId(messageId) ?: return
        val original = node.currentMessage.takeIf { it.id == messageId } ?: return
        val result = transform(original)
        if (original.parts == result.parts) return
        val next = original.copy(id = Uuid.random(), parts = result.parts.withoutMessageRecord(CompanionRevision.KEY),
            title = null, translation = null)
        saveAgyRevision(source) { current ->
            val at = current.messageNodes.indexOfFirst { it.id == node.id }
            val base = current.markDependentSummaries(at)
            base.copy(messageNodes = base.messageNodes.map {
                if (it.id == node.id) it.copy(messages = node.messages + next, selectIndex = node.messages.size) else it
            })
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
        if (sessions[conversationId]?.qubaguProgress?.value?.messageId == messageId) skipActiveQubaguRefine(conversationId)
        saveQubaguChange(conversationId, messageId) { message ->
            message.copy(parts = message.parts.mapIndexed { index, it ->
                if (it !is UIMessagePart.Text || (part != null && part != index)) it
                else it.withQubagu { _, record -> if (edit == null) record.withAllApplied(applied) else record.withApplied(edit, applied) }
            })
        }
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
        saveQubaguChange(conversationId, messageId) { if (it.parts == message.parts) it.copy(parts = parts) else it }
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
            if (qubaguRefiner.usesCli(settings, fallback)) {
                if (conversation.currentMessages.lastOrNull()?.id != messageId) return
                val session = getOrCreateSession(conversationId)
                val next = qubaguRefiner.refineMessage(message, 0, settings, fallback,
                    UsageTag(UsageSource.QUBAGU, assistant?.id, conversationId), QubaguRun(session.qubaguProgress), automatic = false)
                if (usesAgyRevision(conversation)) {
                    saveQubaguChange(conversationId, messageId) { if (it.parts == message.parts) next else it }
                    return
                }
                session.updateState { current ->
                    if (current.currentMessages != conversation.currentMessages || current.currentMessages.lastOrNull() != message) current
                    else current.updateCurrentMessages(current.currentMessages.dropLast(1) + next)
                }
                saveConversation(conversationId, session.state.value)
                return
            }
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
            saveQubaguChange(conversationId, messageId) { current ->
                current.copy(parts = current.parts.mapIndexed { index, part ->
                    val next = refined[index]
                    if (next == null || part !is UIMessagePart.Text || part != message.parts.getOrNull(index)) part
                    else part.withQubagu { _, _ -> next }
                })
            }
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

    fun getQubaguProgressFlow(conversationId: Uuid) = getOrCreateSession(conversationId).qubaguProgress.asStateFlow()

    fun skipActiveQubaguRefine(conversationId: Uuid): Boolean {
        val session = sessions[conversationId] ?: return false
        return synchronized(session) {
            val active = session.activeRefine ?: return false
            active.skip()
            true
        }
    }

    // 停止当前会话生成任务（不清理会话缓存）
    suspend fun stopGeneration(conversationId: Uuid, expectedReply: Uuid? = null) {
        val session = sessions[conversationId] ?: return
        val jobs = synchronized(session) {
            if (expectedReply != null && (session.replyMessageId.value != expectedReply || session.getJob()?.isActive != true)) return
            session.tavernChat?.page?.signal("stop")
            session.activeRefine?.let { it.skip(); return }
            session.messageQueue.pause()
            session.discardMessageRun()
            session.cancelJobs()
        }
        projects?.userActivity(conversationId, stopped = true)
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

/** A single collector can reuse a checked prefix while both immutable histories are unchanged. */
private class StreamedReplies(
    private val originals: List<UIMessage>,
    private val originalIds: Set<Uuid>,
) {
    private var checkedMessages: List<UIMessage>? = null
    private var checkedNodes: List<MessageNode>? = null

    fun update(current: Conversation, incoming: List<UIMessage>): Pair<Conversation, UIMessage?> {
        val nodes = current.messageNodes
        val last = nodes.lastOrNull()
        if (incoming is StepMessages && incoming.reply.role == MessageRole.ASSISTANT &&
            last?.messages?.size == 1 && last.selectIndex == 0
        ) {
            val history = current.replyHistory
            val checked = history != null && history === checkedNodes && incoming.history === checkedMessages
            if (current.matchesStreamPrefix(incoming, originals, originalIds, checked)) {
                val prefix = history ?: nodes.dropLast(1)
                checkedNodes = prefix
                checkedMessages = incoming.history
                val reply = incoming.reply.withToolCheckpointsFrom(last.currentMessage)
                return current.updateStreamReply(prefix, reply) to reply
            }
        }
        val merged = current.mergeStreamedCheckpoints(incoming, originals, originalIds)
        return current.updateCurrentMessages(merged) to merged.lastOrNull()
    }
}

private fun Conversation.matchesStreamPrefix(
    incoming: List<UIMessage>,
    originals: List<UIMessage>,
    originalIds: Set<Uuid>,
    checked: Boolean,
): Boolean {
    val tail = incoming.last()
    val history = (incoming as? StepMessages)?.history ?: incoming
    return messageNodes.size == incoming.size && incoming.lastIndex <= originals.size &&
        originalIds.size == originals.size && messageNodes.last().currentMessage.id == tail.id &&
        (tail.id !in originalIds || originals.getOrNull(incoming.lastIndex)?.id == tail.id) &&
        (checked || (0 until incoming.lastIndex).all { i ->
            history[i] === originals[i] && messageNodes[i].currentMessage === originals[i]
        })
}

private fun Conversation.mergeStreamedCheckpoints(
    incoming: List<UIMessage>,
    originals: List<UIMessage>,
    originalIds: Set<Uuid>,
): List<UIMessage> {
    val tail = incoming.lastOrNull() ?: return incoming
    if (!matchesStreamPrefix(incoming, originals, originalIds, checked = false)) {
        return preserveMonotonicToolCheckpoints(currentMessages, incoming)
    }
    val merged = tail.withToolCheckpointsFrom(messageNodes.last().currentMessage)
    if (merged === tail) return incoming
    return incoming.toMutableList().also { it[it.lastIndex] = merged }
}

internal fun preserveMonotonicToolCheckpoints(
    existing: List<UIMessage>,
    incoming: List<UIMessage>,
): List<UIMessage> {
    if (existing.isEmpty() || incoming.isEmpty()) return incoming
    val existingById = existing.associateBy { it.id }
    return incoming.map { msg ->
        existingById[msg.id]?.let { msg.withToolCheckpointsFrom(it) } ?: msg
    }
}

private val TOOL_CHECKPOINT_KEYS = listOf(
    "codemode_run_id", "codemode_approval_grant", COLLABORATION_GRANT, "freehand_execution_id", "freehand_target",
)

/** 迟到的预览帧不能擦除已同步落盘的执行时间、运行标识与授权。 */
private fun UIMessage.withToolCheckpointsFrom(previous: UIMessage): UIMessage {
    if (this === previous) return this
    var mergedParts: MutableList<UIMessagePart>? = null
    for (i in parts.indices) {
        val tool = parts[i] as? UIMessagePart.Tool ?: continue
        val prev = previous.parts.getOrNull(i) as? UIMessagePart.Tool ?: continue
        if (tool === prev || tool.toolCallId != prev.toolCallId) continue
        val startedAt = tool.startedAt ?: prev.startedAt
        val metadata = tool.metadata
        val prevMeta = prev.metadata
        val mergedMeta = if (prevMeta != null && TOOL_CHECKPOINT_KEYS.any { it in prevMeta && it !in metadata.orEmpty() }) {
            JsonObject(buildMap {
                putAll(metadata.orEmpty())
                for (key in TOOL_CHECKPOINT_KEYS) prevMeta[key]?.let { putIfAbsent(key, it) }
            })
        } else metadata
        val keepReceipt = prev.isExecuted && !tool.isExecuted && "freehand_execution_id" in prevMeta.orEmpty()
        if (keepReceipt || startedAt != tool.startedAt || mergedMeta !== metadata) {
            if (mergedParts == null) mergedParts = parts.toMutableList()
            mergedParts[i] = if (keepReceipt) prev else tool.copy(startedAt = startedAt, metadata = mergedMeta)
        }
    }
    return if (mergedParts == null) this else copy(parts = mergedParts)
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

// Recent requests share one checkpoint section. Hydrogen retains about 10 KiB, default Neon about
// 80 KiB. Reserve space for framing and a 4 KiB history resource. An override can shrink Neon's section.
internal fun agyCheckpointBudget(model: String?, threshold: Int?): Long =
    if (threshold == null && model?.contains("gemini-4-neon", ignoreCase = true) == true) 64 * 1024L else 4096L

internal fun ConversationCliSession.supportsNativeCompact(
    runtime: me.rerere.rikkihub.data.cli.AcpRuntimeInfo?, history: List<UIMessage>,
): Boolean = agentId == CliAgent.AGY && acpSessionId != null && !needsHistorySeed &&
    runtime?.commands?.any { it.name == "compact" } == true && historyFingerprint == CliPrompts.historyFingerprint(history)

internal fun ConversationCliSession.needsFreshAgyInput(
    message: UIMessage, delivery: String?, limit: Int, compactThreshold: Int? = null,
): Boolean {
    val model = modelId ?: configValues["model"] ?: lastPromptModel
    if (!shouldProtectHistory(model, limit.toLong(), compactThreshold)) return false
    val bytes = delivery?.toByteArray()?.size?.toLong() ?: message.parts.sumOf { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.toByteArray().size.toLong()
            // Inline attachment sizes are known only after routing and resolving access to the upload.
            is UIMessagePart.Image, is UIMessagePart.Document -> limit.toLong()
            else -> 0L
        }
    }
    return bytes >= agyCheckpointBudget(model, compactThreshold) && shouldProtectHistory(model, bytes, compactThreshold)
}

internal fun ConversationCliSession.shouldProtectHistory(
    model: String?, bytes: Long, compactThreshold: Int? = null,
): Boolean {
    val previous = lastPromptTokens ?: return false
    val threshold = compactThreshold ?: listOfNotNull(lastPromptModel, model).mapNotNull(::agyCompressionPoint).minOrNull()
        ?: return false
    // The CLI includes the request envelope when deciding to compact, before it reports the next usage.
    return previous + (bytes + 2) / 3 + 128 >= threshold
}

internal fun cliVirtualModel(cli: ConversationCliSession, contextTokens: Int = 200_000): Model {
    val model = cli.modelId?.takeIf { it.isNotBlank() } ?: cli.configValues["model"] ?: cli.agentId
    return Model(modelId = model, displayName = model, contextLength = contextTokens.coerceAtLeast(1))
}

/**
 * Applies [cli]'s saved config/model/mode choices to [acp], falling back from `set_config_option` to legacy
 * `setModel`/`setMode` when needed. Returns the list of unmet choice labels (empty when all applied).
 */
internal suspend fun applyCliChoices(acp: AcpSession.Channel, cli: ConversationCliSession): List<String> {
    val failed = mutableListOf<String>()
    val wanted = linkedMapOf<String, String>()
    val initial = acp.runtime.value
    val agy = cli.agentId == CliAgent.AGY
    val explicit = mapOf("model" to cli.modelId, "mode" to cli.modeId)
    suspend fun change(label: String, action: suspend () -> Unit) {
        try {
            if (withTimeoutOrNull(AcpSessionManager.PROBE_TIMEOUT_MS) { action(); true } != true) failed += label
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed += label
        }
    }

    val revised = agy && cli.agyRevision != null
    val model = cli.modelId?.takeIf { it.isNotBlank() } ?: cli.configValues["model"]?.takeIf { it.isNotBlank() }
    var restored = false
    if (revised && model != null && (!acp.isOpen || !acp.reopened || acp.sessionId != cli.acpSessionId)) {
        return listOf(model)
    }
    if (agy && model != null && (acp.modelUnconfirmed || !initial.hasModelCatalog && !initial.matchesModel(model))) {
        change(model) {
            restored = acp.confirmSelectedModel(model, legacy = !cli.modelId.isNullOrBlank())
        }
        if (failed.isNotEmpty()) return failed
    }

    // Changing a model may replace the entire option catalogue, including the available thinking levels.
    for ((category, legacy) in explicit) {
        if (restored && category == "model") {
            if (cli.modelId.isNullOrBlank()) wanted["model"] = checkNotNull(model)
            continue
        }
        val runtime = acp.runtime.value
        val option = runtime.configOptions.firstOrNull { it.category == category || it.id == category }
        val target = legacy?.takeIf { it.isNotBlank() } ?: option?.let { cli.configValues[it.id] }
            ?: cli.configValues[category]?.takeIf { agy } ?: continue
        when {
            option != null && (option.currentValue == target || option.options.any { it.id == target }) -> {
                wanted[option.id] = target
                if (option.currentValue != target) change(target) { acp.setConfigOption(option.id, target) }
            }
            category == "model" && agy && !acp.modelUnconfirmed && runtime.matchesModel(target) -> Unit
            category == "model" && runtime.models.any { it.id == target } -> {
                if (if (agy) !runtime.matchesModel(target) else runtime.currentModelId != target) {
                    change(target) { acp.setModel(target) }
                }
            }
            category == "mode" && runtime.modes.any { it.id == target } -> {
                if (runtime.currentModeId != target) change(target) { acp.setMode(target) }
            }
            else -> failed += target
        }
        if (agy && failed.isNotEmpty()) return failed
    }
    if (initial.configOptions.isNotEmpty() || agy) for ((id, value) in cli.configValues) {
        val option = acp.runtime.value.configOptions.firstOrNull { it.id == id }
        if (id in explicit || id in wanted || option?.category in explicit) continue
        if (agy && cli.inheritedThoughtLevel && option?.category == "thought_level" &&
            cli.modelId != null && "model" !in wanted
        ) continue
        val label = "${option?.name?.takeIf { it.isNotBlank() } ?: id}=$value"
        if (option == null) {
            if (id in setOf("model", "mode", "thought_level")) failed += label
            continue
        }
        if (option.currentValue != value && option.options.none { it.id == value }) {
            if (cli.inheritedThoughtLevel && option.category == "thought_level" &&
                option.options.any { it.id == option.currentValue }
            ) continue
            failed += label
            continue
        }
        wanted[id] = value
        if (option.currentValue != value) change(label) { acp.setConfigOption(id, value) }
    }
    if (agy && failed.isEmpty()) {
        val final = acp.runtime.value
        for ((id, value) in wanted) {
            if (final.configOptions.none { it.id == id && it.currentValue == value }) failed += "$id=$value"
        }
        if (model != null) {
            if (!acp.isOpen || revised && acp.sessionId != cli.acpSessionId || !final.matchesModel(model)) failed += model
            if (failed.isEmpty()) currentCoroutineContext()[AgyRevisionSend]?.verifyChoices = {
                val now = acp.runtime.value
                if (!acp.isOpen || acp.modelUnconfirmed || !now.matchesModel(model) || wanted.any { (id, value) ->
                        now.configOptions.none { it.id == id && it.currentValue == value }
                    }) throw AgyRevisionSend.Reopen(keepSession = true)
            }
        }
    }
    return failed
}

internal fun resolveInitialCliSession(
    hasCharacter: Boolean = false,
    override: PendingCliOverride?,
    assistant: Assistant,
    remoteWorkspace: Boolean = false,
    sharedCliAvailable: Boolean = false,
    defaultPermissionMode: CliPermissionMode = CliPermissionMode.ASK,
    agentDefaults: List<me.rerere.rikkihub.data.cli.CliAgentDefaultConfig> = emptyList(),
    workspace: WorkspaceEntity? = null,
    agyDefaultProfileMode: AgyProfileMode = AgyProfileMode.NATIVE_ALIGNED,
): ConversationCliSession? {
    if (remoteWorkspace || workspace?.remoteEnabled == true) return null
    when (override) {
        is PendingCliOverride.Enabled -> return override.session
        PendingCliOverride.Disabled -> return null
        null -> Unit
    }
    val shared = assistant.workspaceId == null
    if (shared && !sharedCliAvailable) return null
    val local = workspace?.takeIf { it.mode == WorkspaceMode.FREEHAND && it.id == assistant.workspaceId?.toString() }
    val mode = agyDefaultProfileMode.takeUnless { it == AgyProfileMode.FREEHAND } ?: AgyProfileMode.NATIVE_ALIGNED
    val freehand = local != null && local.id !in assistant.disabledFreehandAgyWorkspaceIds &&
        (local.id in assistant.freehandAgyWorkspaceIds ||
            assistant.defaultCliAgentId == CliAgent.AGY && mode == AgyProfileMode.NATIVE_ALIGNED)
    val agent = if (freehand) CliAgent.AGY else assistant.defaultCliAgentId ?: return null
    return CliAgent.initialSession(
        agentId = agent,
        defaultPermissionMode = defaultPermissionMode,
        assistantPermissionMode = assistant.defaultCliPermissionMode,
        agentDefaults = agentDefaults,
        usesSharedWorkspace = shared,
        freehandWorkspaceId = local?.id.takeIf { freehand },
        profileMode = mode.takeIf { local != null && agent == CliAgent.AGY },
    )
}

internal fun applyMoveConversationToAssistant(
    current: Conversation,
    targetAssistantId: Uuid,
    workspaceChanged: Boolean,
    newWorkspaceId: Uuid?,
    newWorkspaceRemote: Boolean = false,
): Conversation {
    val moved = current.copy(assistantId = targetAssistantId, folderId = null)
    if (current.cliSession?.isFreehandAgy == true) {
        return moved.copy(
            cliSession = current.cliSession.reset(),
            workspaceCwd = current.workspaceCwd.takeUnless { workspaceChanged },
            workspaceCwdScoped = workspaceChanged || current.workspaceCwdScoped,
        )
    }
    if (!workspaceChanged) {
        return when {
            newWorkspaceRemote -> moved.copy(cliSession = null)
            current.cliSession?.agentId == CliAgent.AGY && current.assistantId != targetAssistantId ->
                moved.copy(cliSession = current.cliSession.reset())
            else -> moved
        }
    }
    return moved.copy(
        workspaceCwd = null,
        workspaceCwdScoped = true,
        cliSession = if (newWorkspaceId == null || newWorkspaceRemote) null else current.cliSession?.reset(),
    )
}

// The selected suffix was frozen before sending. A later settings change must not redefine it.
internal fun ConversationCliSession.matchesUnsentWindow(
    window: me.rerere.rikkihub.data.cli.AgyWindow,
    prior: List<UIMessage>,
    start: Int = window.start,
): Boolean {
    if (start != window.start || needsHistorySeed || agyRevision == null || agyRevisionProof == null) return false
    val appended = prior.size - window.count
    return appended >= 0 && agyRevisionPending == (appended == 0) &&
        AgyRevisionStore.ReplayBinding.size(agyRevisionProof) == window.count - window.start &&
        historyFingerprint == CliPrompts.historyFingerprint(
            prior.drop(window.start).withoutOldProjectCalls().filterNot(this::awaitingHistory),
        )
}

internal fun ConversationCliSession.verifiedAgyResumeId(
    diverged: Boolean,
    avoidCheckpoint: Boolean = false,
): String? {
    if (agyRevision == null) return acpSessionId.takeUnless { diverged || (avoidCheckpoint && agentId != CliAgent.AGY) }
    check(agentId == CliAgent.AGY && !diverged && !acpSessionId.isNullOrBlank())
    return acpSessionId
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
            val diced = if (record == null) DiceRecord.strip(parts) else DiceRecord.attach(parts, record)
            // 看板记录和总管信件同理：只认发送时冻结的那份
            StewardRecord.attach(BoardRecord.attach(diced, BoardRecord.of(original)), StewardRecord.of(original))
        }
        val editedText = safeParts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        val preserveLiteral = original.literalInput || (node.role == MessageRole.USER && CliInput.hasCommandHead(editedText))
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
                        literalInput = preserveLiteral,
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
                literalInput = preserveLiteral,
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
        val collaboration = origMeta?.get(COLLABORATION_GRANT)
        val origPendingSnap = if (unchangedTool) origMeta?.get("codemode_pending_snapshot") else null
        if (meta == null && origStoreWrites == null && origGrant == null && origPendingSnap == null && collaboration == null &&
            safeApprovalState == part.approvalState
        ) {
            return@mapIndexed part
        }
        val cleaned = (meta?.toMutableMap() ?: mutableMapOf()).apply {
            remove("codemode_approval_grant")
            remove("codemode_store_writes")
            remove("codemode_pending_snapshot")
            remove(COLLABORATION_GRANT)
            if (collaboration != null) put(COLLABORATION_GRANT, JsonPrimitive(""))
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

internal fun cliPromptBytes(blocks: List<JsonObject>): Long = blocks.sumOf { block ->
    when (block.str("type")) {
        "resource", "resource_link" -> block.toString().toByteArray().size.toLong()
        else -> block.str("text")?.toByteArray()?.size?.toLong() ?: 0L
    }
}

/** Whether [blocks] (agy joins them into one message) are over a cap, given the [systemPrompt] the session carries. */
internal fun cliPromptOverCap(agent: CliAgent, systemPrompt: String, blocks: List<JsonObject>): CliPromptOverCap? {
    val message = cliPromptBytes(blocks)
    val turn = message + systemPrompt.toByteArray().size
    agent.maxTurnBytes?.let { cap -> if (turn > cap) return CliPromptOverCap.Turn(turn.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), cap) }
    agent.maxMessageBytes?.let { cap -> if (message > cap) return CliPromptOverCap.Message(message.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), cap) }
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
internal fun freehandAttachmentFile(part: UIMessagePart, files: File, scope: String?): File {
    val path = checkNotNull(resolveCliGuestPath(part, scope, exposeUpload = false)) { "附件已失效或不在当前授权目录内。" }
    val file = File(files.canonicalFile, path.removePrefix("/workspace/"))
    check(file.canonicalFile == file && file.isFile && file.canRead()) { "附件已失效或无法访问，请重新选择。" }
    return file
}

internal suspend fun cliPromptBlocks(
    message: UIMessage,
    images: Boolean,
    filesScope: String? = null,
    exposeUpload: Boolean = false,
    allowedImageDirs: List<File> = emptyList(),
    canReadFiles: Boolean = true,
    freehandFiles: File? = null,
    audio: Boolean = false,
    onUnavailable: ((String) -> Unit)? = null,
    readDocumentText: suspend (UIMessagePart.Document) -> String = { readBoundedDocumentText(it) },
): List<JsonObject> = message.parts.flatMap { part ->
    val workspaceFile = if (freehandFiles != null && part.workspacePath != null) {
        withContext(Dispatchers.IO) { freehandAttachmentFile(part, freehandFiles, filesScope) }
    } else null
    when (part) {
        is UIMessagePart.Text -> listOfNotNull(part.text.takeIf { it.isNotBlank() }?.let(::cliTextBlock))
        is UIMessagePart.Image -> {
            val guestPath = resolveCliGuestPath(part, filesScope, exposeUpload)?.takeIf { canReadFiles }
            val imageBlock = if (images) {
                (workspaceFile ?: resolveSafeLocalFile(part.url, allowedImageDirs))
                    ?.let { UIMessagePart.Image("file://${it.absolutePath}").encodeBase64(withPrefix = false, preserve = true) }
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
                if (guestPath != null && onUnavailable == null) listOf(imageBlock, cliTextBlock("[Image at $guestPath]")) else listOf(imageBlock)
            } else {
                val fallback = if (guestPath != null) {
                    "[Image at $guestPath]"
                } else {
                    val fileName = part.url.substringAfterLast('/').substringBefore('?').ifBlank { "image" }
                    onUnavailable?.invoke(fileName)
                    "[Image: $fileName]"
                }
                listOf(cliTextBlock(fallback))
            }
        }
        is UIMessagePart.Document -> {
            val guestPath = resolveCliGuestPath(part, filesScope, exposeUpload)?.takeIf { canReadFiles }
            if (guestPath != null) {
                val details = workspaceFile?.let { " · ${part.mime} · ${it.length()} 字节" }.orEmpty()
                listOf(cliTextBlock("[File: ${part.fileName}$details at $guestPath]"))
            } else if (freehandFiles != null) {
                error("附件 ${part.fileName} 不在当前授权目录内，请重新选择。")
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
                    onUnavailable?.invoke(part.fileName)
                    listOf(cliTextBlock("[File: ${part.fileName}]"))
                }
            }
        }
        is UIMessagePart.Video -> resolveCliGuestPath(part, filesScope, exposeUpload)?.takeIf { canReadFiles }?.let { guestPath ->
            listOf(cliTextBlock("[Video: ${guestPath.substringAfterLast('/')} at $guestPath]"))
        } ?: run { onUnavailable?.invoke(part.url.substringAfterLast('/')); emptyList() }
        is UIMessagePart.Audio -> if (audio) {
            val file = checkNotNull(workspaceFile ?: resolveSafeLocalFile(part.url, allowedImageDirs)) { "音频已失效，请重新选择。" }
            val mime = when (file.extension.lowercase()) {
                "mp3" -> "audio/mpeg"
                "m4a" -> "audio/mp4"
                "wav", "ogg", "flac", "aac", "webm" -> "audio/${file.extension.lowercase()}"
                else -> error("当前音频格式无法投递。")
            }
            val encoded = withContext(Dispatchers.IO) {
                check(file.length() <= 16 * 1024 * 1024) { "音频过大，请选择工作区中的文件。" }
                java.util.Base64.getEncoder().encodeToString(file.readBytes())
            }
            listOf(buildJsonObject { put("type", "audio"); put("mimeType", mime); put("data", encoded) })
        } else resolveCliGuestPath(part, filesScope, exposeUpload)?.takeIf { canReadFiles }?.let { guestPath ->
            listOf(cliTextBlock("[Audio: ${guestPath.substringAfterLast('/')} at $guestPath]"))
        } ?: run { onUnavailable?.invoke(part.url.substringAfterLast('/')); emptyList() }
        else -> emptyList()
    }
}

internal fun Conversation.applyAgyBackgroundReceipt(sid: String, update: JsonObject?, channel: String? = null): Conversation {
    var changed = false
    val nodes = messageNodes.map { node ->
        val versions = node.messages.map { message ->
            val next = if (update == null) AcpParts.disconnected(message, sid, channel) else AcpParts.backgroundReceipt(message, sid, update, channel)
            if (next !== message) changed = true
            next
        }
        if (versions == node.messages) node else node.copy(messages = versions)
    }
    return if (changed) copy(messageNodes = nodes) else this
}

internal fun Conversation.hasStaleCliState(): Boolean =
    messageNodes.any { node ->
        node.messages.any { message ->
            var hasAcpTool = false
            var hasOpenReasoning = false
            for (part in message.parts) {
                if (part is UIMessagePart.Tool && AcpParts.isAcpTool(part)) {
                    if (!part.isExecuted || AcpParts.unconfirmedWorkspace(part) != null) return@any true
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
    keepBackground: Boolean = false,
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
                keepBackground = keepBackground,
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

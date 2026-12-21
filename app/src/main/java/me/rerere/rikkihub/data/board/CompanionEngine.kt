package me.rerere.rikkihub.data.board

import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
import me.rerere.rikkihub.data.datastore.chatEffort
import android.database.sqlite.SQLiteConstraintException
import android.util.Log
import me.rerere.rikkihub.service.WorkRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.core.ToolConcurrency
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.providers.antigravity.schemaOf
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.SubagentMetadata
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.stripMessageTitle
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.AutoCompressMode
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.CompressionRunResult
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.prompts.buildChunkFinalPrompt
import me.rerere.rikkihub.data.ai.prompts.buildChunkStagePrompt
import me.rerere.rikkihub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkihub.data.ai.prompts.builtInCompressStructure
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.rikkihub.data.ai.transformers.messageRecord
import me.rerere.rikkihub.data.ai.transformers.withMessageRecord
import me.rerere.rikkihub.data.ai.tools.ChatToolFactory
import me.rerere.rikkihub.data.ai.tools.providerToolPreview
import me.rerere.rikkihub.data.freehand.FreehandBashExecutor
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability
import me.rerere.rikkihub.data.ai.tools.SpecialistRun
import me.rerere.rikkihub.data.ai.tools.SubagentPresetGenerationConfig
import me.rerere.rikkihub.data.ai.tools.SubagentArgs
import me.rerere.rikkihub.data.ai.tools.collaborationSystemPrompt
import me.rerere.rikkihub.data.ai.tools.encodeSubagentResult
import me.rerere.rikkihub.data.ai.tools.specialistDispatchLimit
import me.rerere.rikkihub.data.ai.tools.withBuiltinConcurrency
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.applyBuiltinOverride
import me.rerere.rikkihub.data.ai.tools.SubagentRunResult
import me.rerere.rikkihub.data.ai.tools.isToolCapableChatModel
import me.rerere.rikkihub.data.ai.tools.stripWorkerAssistant
import me.rerere.rikkihub.data.ai.tools.toSubagentMetadata
import me.rerere.rikkihub.data.ai.tools.writeSubagentLogFile
import me.rerere.rikkihub.data.board.CompanionReport.ReferenceResult
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.db.dao.BoardStewardDAO
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMailEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.companionVisible
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.presetModelConfigConflict
import me.rerere.rikkihub.data.ai.tools.presetWorkerAssistant
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageTag
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.decodeSettings
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AgySpecialistCalls
import me.rerere.rikkihub.data.cli.AcpOpenResult
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.cli.BridgeTool
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliHistory
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.service.agyCheckpointBudget
import me.rerere.rikkihub.service.cliPromptBlocks
import me.rerere.rikkihub.service.cliPromptBytes
import me.rerere.rikkihub.service.cliContextBlock
import me.rerere.rikkihub.service.cliPromptOverCap
import me.rerere.rikkihub.service.cliTextBlock
import me.rerere.rikkihub.service.ChunkCompressionPlanner
import me.rerere.rikkihub.service.CompressErrorCodes
import me.rerere.rikkihub.service.CompressOrigin
import me.rerere.rikkihub.service.CompressRejectedException
import me.rerere.rikkihub.service.CompressRequest
import me.rerere.rikkihub.service.CompressState
import me.rerere.rikkihub.service.CompressStatus
import me.rerere.rikkihub.service.ContextUsageBreakdown
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.service.ContextPreview
import me.rerere.rikkihub.service.ContextRun
import me.rerere.rikkihub.service.ContextSection
import me.rerere.rikkihub.service.ContextSegment
import me.rerere.rikkihub.service.buildRequestPromptParts
import me.rerere.rikkihub.service.contextMeter
import me.rerere.rikkihub.service.withEstimatedFallback
import me.rerere.rikkihub.service.withSanitizedOrigins
import me.rerere.rikkihub.service.DEFAULT_UNKNOWN_WINDOW_CHUNK_BUDGET
import me.rerere.rikkihub.service.appendCarriedOriginals
import me.rerere.rikkihub.service.applyCliChoices
import me.rerere.rikkihub.service.autoKeepRecent
import me.rerere.rikkihub.service.canClearContext
import me.rerere.rikkihub.service.compressionInputBudget
import me.rerere.rikkihub.service.compressionRange
import me.rerere.rikkihub.service.estimateDraftPartsTokens
import me.rerere.rikkihub.service.estimateToolTokens
import me.rerere.rikkihub.service.estimatedTokens
import me.rerere.rikkihub.service.historyBodyEstimatedTokens
import me.rerere.rikkihub.service.hasUnfinishedToolCalls
import me.rerere.rikkihub.service.planCarriedOriginals
import me.rerere.rikkihub.service.prepareChunkingInputs
import me.rerere.rikkihub.service.projectTools
import me.rerere.rikkihub.service.projectTemporary
import me.rerere.rikkihub.service.revokeCheckpointNodes
import me.rerere.rikkihub.data.projects.withoutProjectHistory
import me.rerere.rikkihub.service.serializeForChunkedCompression
import me.rerere.rikkihub.service.shouldProtectHistory
import me.rerere.rikkihub.service.toolSections
import me.rerere.rikkihub.service.usagePercent
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tavern.token.TokenCounter
import okio.utf8Size
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

/**
 * One serialized companion history per chat. Solo parks it and runs only explicitly
 * requested board work. Fusion owns one draft per turn. Trine delegates maintenance.
 */
class CompanionEngine(
    private val filesDir: File,
    private val settingsStore: SettingsStore,
    private val dao: BoardStewardDAO,
    private val boards: BoardRepository,
    private val generationLoop: GenerationLoop,
    private val worker: BoardWorker,
    private val templates: BoardTemplates,
    private val appScope: AppScope,
    /** The main chat as the steward reads it: without a reply still being generated; null when it is gone. */
    private val mainChat: suspend (Uuid) -> Conversation?,
    /** The board process; null where CLI sessions are not available. */
    private val agyHost: BoardAgyHost? = null,
    /** Where an `agy` chat's `agy` runs; null for other chats, an error when it cannot run there now. */
    private val agyTarget: suspend (Conversation) -> BoardAgyHost.Target? = { null },
    private val usageRecorder: UsageRecorder? = null,
    private val library: SubagentPresetRepository? = null,
    private val chatTools: ChatToolFactory? = null,
    private val materialize: suspend (Uuid) -> Unit = {},
    private val pendingChats: suspend () -> List<String> = { emptyList() },
    private val submitWork: suspend (BoardStewardInboxEntity) -> Boolean = { false },
    private val statusContext: android.content.Context? = null,
    private val mainProblem: suspend (Conversation, Assistant, Model?) -> StewardBackend.Unavailable? = { _, _, _ -> null },
    private val workLedger: WorkLedger? = null,
) {
    enum class Source { MAIN_TOOL, BUTTON, STEWARD_VIEW, DIRECT_ROUTE, MAIN_SYNC }

    internal enum class InboxAction { RETRY, HOLD, DISMISS }

    internal sealed interface InboxResult {
        data object Done : InboxResult
        data object Unavailable : InboxResult
        data object ImagesUnsupported : InboxResult
        data class Blocked(val by: String) : InboxResult
    }

    /** Resolved backend of a conversation's steward, used by TopBar and FilesPicker. */
    sealed interface StewardBackend {
        data class Api(val model: Model) : StewardBackend {
            val recipientLabel: String
                get() = if (model.displayName.isBlank() || model.displayName == model.modelId) model.modelId
                    else "${model.displayName} (${model.modelId})"
        }
        data class Agy(val modelLabel: String?) : StewardBackend
        data class Unavailable(val reason: String, val code: String = "unavailable") : StewardBackend
    }

    private class Compression(val job: Job, val operationId: String?) {
        val outcome = CompletableDeferred<Result<Unit>>()
        @Volatile var review: CompletableDeferred<String?>? = null
    }

    private class Lane {
        @Volatile var compression: Compression? = null
        /** Serializes all mutating steward operations (turns, compression, clear, revoke) per conversation. */
        val opLock = Mutex()
        val admission = Mutex()
        // Budget checks run inside opLock. They must not wait for admission while stop cancels the turn.
        val inboxChanges = Mutex()
        val tasks = mutableMapOf<Job, AtomicBoolean>()
        val questions = mutableSetOf<Job>()
        var active: Job? = null
        @Volatile var generation = 0L
    }

    private val lanes = HashMap<String, Lane>()
    private val collaborationStatus = CollaborationStatus(statusContext)
    private val materials = CompanionMaterials(filesDir, collaborationStatus)

    private val _activity = MutableStateFlow<Map<String, CompanionActivity>>(emptyMap())
    internal val activity = _activity.asStateFlow()
    private val _running = MutableStateFlow<Set<String>>(emptySet())

    /** Conversations whose steward is in a turn. */
    val running: StateFlow<Set<String>> = _running.asStateFlow()

    private val _problems = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Why a conversation's steward cannot take its next turn (no usable model …), until it can. */
    val problems: StateFlow<Map<String, String>> = _problems.asStateFlow()

    private val _modelWarnings = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Non-fatal notice when an `agy` steward could not apply the main chat's CLI model/option choices. */
    val modelWarnings: StateFlow<Map<String, String>> = _modelWarnings.asStateFlow()

    private val _liveReplies = MutableStateFlow<Map<String, Pair<Long, UIMessage>>>(emptyMap())

    /** In-flight streaming reply overlay per conversation (`replySeq -> message`), shown only while the DB row is `RUNNING`. */
    val liveReplies: StateFlow<Map<String, Pair<Long, UIMessage>>> = _liveReplies.asStateFlow()

    private val _compressStates = MutableStateFlow<Map<String, CompressState>>(emptyMap())

    /** Manual/auto compression progress per conversation for Steward View dialogs. */
    val compressStates: StateFlow<Map<String, CompressState>> = _compressStates.asStateFlow()

    val specialistUpdates: Flow<Unit> = library?.libraryFlow()?.map { } ?: kotlinx.coroutines.flow.emptyFlow()

    private val reservedInbox = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val recovered = appScope.async(Dispatchers.IO) {
        val rows = pendingChats().flatMap { inboxPreviews(it) }.filterNot { CompanionRoute.materialBudget(it)?.held == true }
        reservedInbox.addAll(rows.map { it.id })
        recoverInterrupted()
        rows
    }

    internal suspend fun pendingAtStartup(): List<BoardStewardInboxEntity> = recovered.await()

    fun observeMessages(conversationId: Uuid): Flow<List<BoardStewardMessageEntity>> =
        dao.observeMessages(conversationId.toString())

    internal suspend fun storedReplyIds(conversationId: String, ids: Set<Uuid>): Set<Uuid> =
        dao.getMessages(conversationId).asSequence().filter { it.kind == KIND_STEWARD }
            .mapNotNull { decode(it.message)?.id }.filter { it in ids }.toSet()

    fun observeInbox(conversationId: Uuid): Flow<List<BoardStewardInboxEntity>> =
        dao.observeInbox(conversationId.toString())

    private suspend fun inboxPreviews(key: String) =
        dao.observeInboxPreviews(key, CompanionRoute.INBOX_PREVIEW_CHARS + 1).first()

    internal fun observeInbox(route: CompanionRoute): Flow<List<CompanionRoute.InboxItem>> =
        combine(dao.observeInboxPreviews(route.key, CompanionRoute.INBOX_PREVIEW_CHARS + 1), dao.observeSteward(route.key)) { rows, cursor ->
            route.inbox(rows, cursor)
        }.distinctUntilChanged().flowOn(Dispatchers.Default)

    internal suspend fun inboxOriginal(conversationId: Uuid, id: String): String? {
        return try {
            val row = dao.getInbox(conversationId.toString(), id).singleOrNull() ?: return null
            if (CompanionRoute.materialInput(row) == null) row.text else checkNotNull(workLedger).materialText(row)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "Cannot verify private material $id: ${error.javaClass.simpleName}")
            null
        }
    }

    fun observeSteward(conversationId: Uuid): Flow<BoardStewardEntity?> =
        dao.observeSteward(conversationId.toString())

    internal suspend fun route(conversation: Conversation, settings: Settings? = null): CompanionRoute? {
        if (conversation.deletedAt != null) return null
        val board = boards.effectiveBoardId(conversation.id.toString(), conversation.assistantId.toString())?.let { boards.getBoard(it) }
        val presets = try {
            library?.list()?.presets.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "Cannot load specialist library", failure)
            emptyList()
        }
        val snapshot = settings ?: settingsStore.settingsFlow.value
        val assistant = snapshot.getAssistantById(conversation.assistantId) ?: return null
        return CompanionRoute(conversation, assistant, board, presets, snapshot)
    }

    private suspend fun currentRoute(id: Uuid) = mainChat(id)?.let { route(it) }

    fun resolveBackend(
        conversation: Conversation,
        board: BoardEntity?,
        settings: Settings,
        presets: List<WorkspaceSubagentPreset> = emptyList(),
    ): StewardBackend {
        val assistant = settings.getAssistantById(conversation.assistantId) ?: return StewardBackend.Unavailable(collaborationStatus.assistantMissing, "missing")
        return resolveBackend(CompanionRoute(conversation, assistant, board, presets, settings))
    }

    internal fun resolveBackend(route: CompanionRoute): StewardBackend {
        if (route.mode == CollaborationMode.SOLO) return StewardBackend.Unavailable(collaborationStatus.solo)
        if (route.mode == CollaborationMode.FUSION && route.specialist == null) {
            return StewardBackend.Unavailable(collaborationStatus.roleMissing, "missing")
        }
        if (route.usesAgy) {
            if (route.specialist?.let { it.generationConfig != SubagentPresetGenerationConfig() } == true) {
                return StewardBackend.Unavailable(collaborationStatus.agyParameters, "parameters")
            }
            return StewardBackend.Agy(route.conversation.cliSession?.modelId?.takeIf { it.isNotBlank() })
        }
        val model = route.apiModel
            ?: return StewardBackend.Unavailable(if (route.fixedModelId == null) collaborationStatus.chooseModel else collaborationStatus.modelMissing, "model")
        if (!model.findProvider(route.settings.providers, checkOverwrite = false).acceptsSavedSelection ||
            !route.apiProvider.acceptsSavedSelection
        ) {
            return StewardBackend.Unavailable(collaborationStatus.providerDisabled(model.displayName), "provider")
        }
        route.specialist?.let { preset ->
            presetModelConfigConflict(model, preset)?.let { reason ->
                return StewardBackend.Unavailable("${collaborationStatus.modelConflict} $reason", "conflict")
            }
        }
        return StewardBackend.Api(model)
    }

    internal suspend fun preview(route: CompanionRoute): CompanionPreview = withContext(Dispatchers.Default) {
        val settings = route.settings
        val issues = linkedMapOf<String, String>()
        val codes = mutableMapOf<String, String>()
        val chat = route.conversation
        val solo = route.mode == CollaborationMode.SOLO
        val runtime = checkNotNull(chatTools).specialists
        var names = emptyList<String>()
        var roleTools = emptyMap<String, List<String>>()
        var tools = emptyList<String>()
        try {
            val mainModel = if (chat.cliSession == null) settings.findModelById(route.assistant.chatModelId ?: settings.chatModelId) else null
            if ((if (solo) route.dispatchEnabled else route.config.mainAware) && !route.legacyBoard) {
                mainProblem(chat, route.assistant, mainModel)?.let {
                    issues["main"] = it.reason
                    codes["main"] = it.code
                }
            }
            if (route.mode != CollaborationMode.FUSION && route.board != null && !route.maintenanceAllowed) {
                issues["board"] = collaborationStatus.boardMaintainer
            }
            val backend = if (solo) null else resolveBackend(route)
            if (backend is StewardBackend.Unavailable) {
                issues["companion"] = backend.reason
                codes["companion"] = backend.code
            }
            val useAgy = if (solo) chat.cliSession?.agentId == CliAgent.AGY else backend is StewardBackend.Agy
            val target = if (useAgy) agyTarget(chat) else null
            if (useAgy && target == null) {
                issues["agy"] = collaborationStatus.agyUnavailable
                codes["agy"] = "agy"
            }
            if ("companion" !in issues && "agy" !in issues && (!solo || "main" !in issues)) {
                if (route.mode == CollaborationMode.FUSION) {
                    tools = runtime.previewFusion(route) { code, reason ->
                        issues["workspace"] = reason
                        codes["workspace"] = code
                    }
                } else {
                    val model = if (solo) mainModel else (backend as? StewardBackend.Api)?.model
                    val directory = runtime.directory(route, model, target, dispatch = !solo) { false }
                    names = directory.names
                    roleTools = directory.roleTools
                    issues.putAll(directory.unavailable)
                    codes.putAll(directory.codes)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            issues["*"] = collaborationStatus.directoryUnavailable
        }
        CompanionPreview(names, issues, tools, codes, roleTools)
    }

    internal class MainTool(
        val tool: Tool,
        val catalogueIdentity: String,
        val preview: List<me.rerere.rikkihub.data.cli.AgySpecialistPreview> = emptyList(),
        val channelIdentity: String = catalogueIdentity,
        private val identify: (JsonElement) -> String?,
    ) {
        fun identity(args: JsonElement): String? = identify(args)
    }

    private val _directoryProblems = MutableStateFlow<Map<String, Map<String, String>>>(emptyMap())
    val directoryProblems = _directoryProblems.asStateFlow()

    internal fun reportMainToolProblem(id: Uuid, reason: String?) {
        val key = id.toString()
        _directoryProblems.update { previous ->
            val rows = previous[key].orEmpty() - "main"
            val next = if (reason == null) rows else rows + ("main" to reason)
            if (next.isEmpty()) previous - key else previous + (key to next)
        }
    }

    private fun setDirectoryProblems(key: String, unavailable: Map<String, String>) {
        _directoryProblems.update { previous ->
            val rows = previous[key].orEmpty().filterKeys { it == "main" } + unavailable
            if (rows.isEmpty()) previous - key else previous + (key to rows)
        }
    }

    internal suspend fun mainTools(conversation: Conversation, model: Model? = null, cli: Boolean = false, preview: Boolean = false, generic: Boolean = false, freehand: Boolean = false): List<MainTool> {
        val settings = settingsStore.settingsFlow.value
        val route = route(conversation, settings) ?: return emptyList()
        val id = conversation.id
        if (route.mode == CollaborationMode.SOLO && !route.dispatchEnabled) {
            if (!preview) setDirectoryProblems(route.key, emptyMap())
            return emptyList()
        }
        val entries = mutableListOf<MainTool>()
        val texts = settings.promptTexts(route.assistant)
        suspend fun fromMain(message: String): Boolean = message.isNotBlank() &&
            enqueueRequest(id, Source.MAIN_TOOL, message, emptyList(), route.identity, route.pathFingerprint)
        if ((route.mode != CollaborationMode.TRINE || route.legacyBoard) && route.board != null && route.canRequestBoard && (route.maintenanceAllowed || route.mode == CollaborationMode.FUSION) &&
            (!route.board.locked || route.legacyBoard)
        ) {
            val original = requestTool(settings.toolOverrides, texts) { message ->
                fromMain(message)
            }
            val boardTool = if (route.mode == CollaborationMode.TRINE) original else {
                val role = if (route.mode == CollaborationMode.FUSION) "专属助手" else "一次性看板维护专家"
                original.copy(
                    description = "把当前看板的设计或更新要求交给$role。任务进入后台，主会话可以继续。",
                    parameters = { InputSchema.Obj(properties = buildJsonObject {
                        putJsonObject("message") { put("type", "string"); put("description", "本次看板更新要求") }
                    }, required = listOf("message")) },
                    execute = { args ->
                        val message = args.stringArg("message").ifBlank { args.stringArg("instruction") }
                        val accepted = fromMain(message)
                        listOf(UIMessagePart.Text(if (accepted) "已交给$role。" else "看板请求未入队，请检查绑定、锁定和协作设置。"))
                    },
                )
            }
            entries += MainTool(boardTool, route.identity, channelIdentity = route.channelIdentity) {
                "board:${route.identity}:${route.pathFingerprint}"
            }
        }
        if (route.mode != CollaborationMode.SOLO && route.config.mainAware && !route.legacyBoard) {
            val role = if (route.mode == CollaborationMode.FUSION) "专属助手" else "总管"
            val tool = Tool(
                name = BuiltinToolIds.COMPANION_REQUEST,
                description = BuiltinToolCatalog.require(BuiltinToolIds.COMPANION_REQUEST).defaultDescription,
                parameters = {
                    InputSchema.Obj(properties = buildJsonObject {
                        putJsonObject("request") { put("type", "string"); put("description", "问题、任务和需要参考的原文") }
                        putJsonObject("mode") {
                            put("type", "string")
                            put("enum", JsonArray(listOf(JsonPrimitive("sync"), JsonPrimitive("async"))))
                            put("default", "async")
                        }
                    }, required = listOf("request"))
                },
                executeWithContext = { args, execution ->
                    val segment = currentCoroutineContext()[WorkRun]
                    val message = args.stringArg("request")
                    val mode = args.stringArg("mode")
                    require(message.isNotBlank())
                    require(mode in setOf("", "sync", "async"))
                    if (segment != null) {
                        val latest = checkNotNull(currentRoute(id))
                        check(latest.isContinuationOf(route) && latest.config.mainAware)
                        segment.dispatch("companion", route.specialist?.name ?: role, BuiltinToolIds.COMPANION_REQUEST,
                            args as JsonObject, execution, route.identity, wait = mode == "sync",
                            backend = if (route.usesAgy) "AGY" else route.apiModel?.displayName.orEmpty())
                    } else {
                        val outcome = if (mode == "sync") ask(id, route.identity, message, route.pathFingerprint)
                            else if (fromMain(message)) "已交给$role 在后台处理。" else "请求未入队，请检查内容和当前协作设置。"
                        listOf(UIMessagePart.Text(outcome))
                    }
                },
                execute = { args ->
                    val message = args.stringArg("request")
                    val outcome = when (args.stringArg("mode")) {
                        "sync" -> ask(id, route.identity, message, route.pathFingerprint)
                        "", "async" -> if (fromMain(message)) "已交给$role 在后台处理。" else "请求未入队，请检查内容和当前协作设置。"
                        else -> "mode 只能填写 sync 或 async"
                    }
                    listOf(UIMessagePart.Text(outcome))
                },
            ).withBuiltinConcurrency(settings.toolExecution).applyBuiltinOverride(settings.toolOverrides, texts = texts)
            entries += MainTool(tool, route.identity, channelIdentity = route.channelIdentity) {
                "companion:${route.identity}:${route.pathFingerprint}"
            }
        }
        if (route.mode != CollaborationMode.TRINE && (route.mode == CollaborationMode.SOLO || cli || freehand) && chatTools != null) {
            val unavailable = mutableMapOf<String, String>()
            try {
                val target = if (cli) agyTarget(conversation) else null
                val directory = chatTools.specialists.directory(
                    route, model, target, dispatch = false, currentBoardPath = {
                        checkNotNull(currentRoute(id)).path.map { it.id }
                    },
                ) {
                    currentRoute(id)?.isContinuationOf(route) == true
                }
                unavailable.putAll(directory.unavailable)
                directory.tool?.let { tool ->
                    entries += MainTool(
                        tool, "${route.identity}:${directory.catalogueIdentity}", directory.preview,
                        channelIdentity = "${route.channelIdentity}:${directory.channelIdentity}",
                    ) { args ->
                        directory.identity(args)?.let { "specialist:${route.identity}:${route.pathFingerprint}:$it" }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Specialist directory unavailable", failure)
                unavailable["*"] = collaborationStatus.directoryUnavailable
            }
            if (!preview) setDirectoryProblems(route.key, unavailable)
        } else if (!preview && (route.mode != CollaborationMode.TRINE || route.legacyBoard)) {
            setDirectoryProblems(route.key, emptyMap())
        }
        if ((generic || entries.isNotEmpty()) && !route.legacyBoard && (cli || model != null)) {
            for (tool in WorkRun.communication(route.config, "main", child = false, overrides = settings.toolOverrides, texts = texts)) {
                entries += MainTool(tool, route.identity, channelIdentity = route.channelIdentity) {
                    "coordinate:${route.identity}:${route.pathFingerprint}"
                }
            }
        }
        return entries
    }

    suspend fun request(
        conversationId: Uuid,
        source: Source,
        text: String,
        expectedIdentity: String? = null,
        expectedBranch: String? = null,
        operationId: String? = null,
        onEnqueued: (BoardStewardInboxEntity) -> Unit = {},
    ): Boolean {
        if (text.isBlank()) return false
        return enqueueRequest(conversationId, source, text, emptyList(), expectedIdentity, expectedBranch, onEnqueued, operationId)
    }

    private fun submissionId(conversationId: Uuid, operationId: String) =
        UUID.nameUUIDFromBytes("$conversationId/material/${Uuid.parse(operationId)}".encodeToByteArray()).toString()

    internal suspend fun receivedSubmission(conversationId: Uuid, operationId: String) =
        dao.receivedMaterial(conversationId.toString(), submissionId(conversationId, operationId))

    suspend fun submitMaterial(
        conversationId: Uuid,
        text: String,
        images: List<UIMessagePart.Image>,
        expectedIdentity: String,
        operationId: String? = null,
        expectedBranch: String? = null,
    ): Result<Unit> = try {
        require(text.isNotBlank() || images.isNotEmpty()) { collaborationStatus.noMaterial }
        check(enqueueRequest(conversationId, Source.DIRECT_ROUTE, text, images, expectedIdentity, expectedBranch, operationId = operationId)) {
            collaborationStatus.targetChanged
        }
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    private suspend fun enqueueRequest(
        conversationId: Uuid,
        source: Source,
        text: String,
        images: List<UIMessagePart.Image>,
        expectedIdentity: String?,
        expectedBranch: String? = null,
        onEnqueued: (BoardStewardInboxEntity) -> Unit = {},
        operationId: String? = null,
    ): Boolean {
        recovered.await()
        val lane = laneOf(conversationId)
        return lane.admission.withLock {
            val submission = operationId?.let { submissionId(conversationId, it) }
            if (submission != null && dao.receivedMaterial(conversationId.toString(), submission)) return@withLock true
            if (source != Source.MAIN_TOOL) materialize(conversationId)
            val route = currentRoute(conversationId) ?: return@withLock false
            if ((expectedIdentity != null || source == Source.DIRECT_ROUTE) && route.identity != expectedIdentity) return@withLock false
            if (expectedBranch != null && route.pathFingerprint != expectedBranch) return@withLock false
            if (route.mode == CollaborationMode.SOLO && (route.board == null || source !in setOf(Source.MAIN_TOOL, Source.BUTTON))) return@withLock false
            if (source == Source.MAIN_TOOL && (!route.config.mainAware ||
                    route.mode == CollaborationMode.SOLO && !route.dispatchEnabled)) return@withLock false
            if (source == Source.BUTTON && route.board == null) return@withLock false
            if (!route.maintenanceAllowed && (route.mode == CollaborationMode.SOLO ||
                    route.mode == CollaborationMode.TRINE && source == Source.BUTTON)
            ) {
                _problems.update { it + (route.key to collaborationStatus.boardMaintainer) }
                return@withLock false
            }
            if (route.board?.locked == true && (source == Source.BUTTON || route.mode == CollaborationMode.SOLO)) return@withLock false
            if (images.isNotEmpty()) requireImageSupport(resolveBackend(route))
            val item = BoardStewardInboxEntity(
                id = submission ?: Uuid.random().toString(),
                conversationId = route.key,
                source = source.name,
                text = text,
                createdAt = System.currentTimeMillis(),
                target = route.encodeDestination(),
            )
            var stored = false
            try {
                val names = if (images.isEmpty()) null else materials.copyImages(route.key, item.id, images)
                if (names != null) {
                    val latest = currentRoute(conversationId) ?: return@withLock false
                    if (!latest.isContinuationOf(route)) return@withLock false
                    requireImageSupport(resolveBackend(latest))
                }
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    if (source == Source.MAIN_TOOL) {
                        currentCoroutineContext()[ContextRun]?.let { ContextJournal.linkInbox(it, item.id) }
                    }
                    val incoming = item.copy(images = names)
                    reservedInbox.add(incoming.id)
                    // Managed requests publish the queued row and the input in one transaction.
                    if (!submitWork(incoming)) {
                        dao.insertInbox(incoming)
                        reservedInbox.remove(incoming.id)
                    }
                    stored = true
                }
            } catch (e: SQLiteConstraintException) {
                Log.w(TAG, "Companion request lost its conversation", e)
                return@withLock false
            } finally {
                if (!stored) reservedInbox.remove(item.id)
                if (!stored && images.isNotEmpty()) withContext(NonCancellable + Dispatchers.IO) {
                    materials.directory(route.key).resolve(item.id).deleteRecursively()
                }
            }
            onEnqueued(item)
            if (item.id !in reservedInbox) enqueueLocked(conversationId, lane)
            true
        }
    }

    private fun requireImageSupport(backend: StewardBackend) {
        when (backend) {
            is StewardBackend.Api -> require(Modality.IMAGE in backend.model.inputModalities) { collaborationStatus.imageUnsupported }
            is StewardBackend.Unavailable -> error(backend.reason)
            is StewardBackend.Agy -> Unit
        }
    }

    internal suspend fun updateInbox(
        conversationId: Uuid,
        id: String,
        action: InboxAction,
        expectedIdentity: String,
        revision: String?,
    ): InboxResult {
        val lane = laneOf(conversationId)
        return lane.admission.withLock {
            val route = currentRoute(conversationId) ?: return@withLock InboxResult.Unavailable
            if (expectedIdentity != route.identity) return@withLock InboxResult.Unavailable
            lane.inboxChanges.withLock {
                val inbox = route.inbox(dao.getInbox(route.key, id), dao.getSteward(route.key))
                val item = inbox.firstOrNull { it.row.id == id } ?: return InboxResult.Unavailable
                if (revision != null && revision != item.revision || revision == null && item.held) return InboxResult.Unavailable
                val target = when (action) {
                    InboxAction.RETRY -> {
                        if (!item.canRetry) return InboxResult.Unavailable
                        if (item.row.images != null) {
                            when (val backend = resolveBackend(route)) {
                                is StewardBackend.Unavailable -> return InboxResult.Unavailable
                                is StewardBackend.Api -> if (Modality.IMAGE !in backend.model.inputModalities) {
                                    return InboxResult.ImagesUnsupported
                                }
                                is StewardBackend.Agy -> Unit
                            }
                        }
                        val destination = route.encodeDestination()
                        CompanionRoute.materialInput(item.row)?.let { CompanionRoute.withMaterialInput(destination, it) }
                            ?: destination
                    }
                    InboxAction.HOLD -> {
                        if (!item.blocking) return InboxResult.Unavailable
                        route.withBudget(item.row, checkNotNull(item.budget).copy(held = true))
                    }
                    InboxAction.DISMISS -> null
                }
                withContext(NonCancellable) {
                    if (!dao.updateInboxIfCurrent(item.row, target)) return@withContext InboxResult.Unavailable
                    reservedInbox.remove(item.row.id)
                    if (action == InboxAction.RETRY || item.blocking &&
                        route.inbox(inboxPreviews(route.key), dao.getSteward(route.key)).any { it.row.id != id && it.ready }
                    ) {
                        enqueueLocked(conversationId, lane)
                    }
                    if (action == InboxAction.DISMISS && item.row.images != null) withContext(Dispatchers.IO) {
                        materials.directory(route.key).resolve(Uuid.parse(id).toString()).deleteRecursively()
                    }
                    InboxResult.Done
                }
            }
        }
    }

    internal suspend fun continueLast(conversationId: Uuid, seq: Long, expectedIdentity: String? = null): Boolean {
        recovered.await()
        val lane = laneOf(conversationId)
        return lane.admission.withLock {
            if (synchronized(lanes) { lane.tasks.isNotEmpty() }) return@withLock false
            lane.opLock.withLock resume@{
                val route = currentRoute(conversationId) ?: return@resume false
                if (route.mode == CollaborationMode.SOLO || expectedIdentity != null && route.identity != expectedIdentity ||
                    inboxPreviews(route.key).any { CompanionRoute.materialBudget(it)?.held != true }
                ) return@resume false
                val state = dao.getSteward(route.key)?.takeUnless { it.turnComplete } ?: return@resume false
                val target = runCatching { JsonInstant.decodeFromString(StewardFeed.Flags.serializer(), state.fedFlags) }
                    .getOrNull()?.turnTarget ?: return@resume false
                if (!route.acceptsDestination(target)) return@resume false
                val last = dao.messagesBefore(route.key, Long.MAX_VALUE, 1).firstOrNull() ?: return@resume false
                if (last.seq != seq || last.kind != KIND_STEWARD ||
                    last.status !in setOf(STATUS_FAILED, STATUS_INTERRUPTED, STATUS_STOPPED)
                ) return@resume false
                val turn = last.turnSeq ?: return@resume false
                val requested = dao.messagesBefore(route.key, seq, (seq - turn).toInt()).asReversed()
                    .filter { it.turnSeq == turn && it.kind == KIND_USER }
                val requests = projectRows(requested, ContextJournal.policy(conversationId, "companion"))
                    .mapNotNull { decode(it.message) }
                if (requests.size != requested.size) return@resume false
                val privateMaterial = requests.any { it.parts.firstOrNull()?.metadata?.get(SOURCE_KEY) == JsonPrimitive(Source.DIRECT_ROUTE.name) }
                val receiver = resolveBackend(route)
                if (receiver is StewardBackend.Unavailable) {
                    _problems.update { it + (route.key to receiver.reason) }
                    return@resume false
                }
                val images = requests.flatMap { it.parts.filterIsInstance<UIMessagePart.Image>() }
                if (images.isNotEmpty() && receiver is StewardBackend.Api && Modality.IMAGE !in receiver.model.inputModalities) {
                    _problems.update { it + (route.key to collaborationStatus.imageUnsupported) }
                    return@resume false
                }
                // Continue from the transcript. Replaying old calls could duplicate committed external changes.
                val continuation = StewardRow.Request(
                    if (privateMaterial) Source.DIRECT_ROUTE else Source.STEWARD_VIEW,
                    collaborationStatus.continueRequest,
                    if (receiver is StewardBackend.Agy) images else emptyList(),
                )
                enqueueLocked(conversationId, lane, route.identity, route.pathFingerprint, continuation)
                true
            }
        }
    }

    internal fun onMainTurnSettled(conversationId: Uuid, replyId: Uuid? = null, parent: ContextRun? = null) {
        val lane = laneOf(conversationId)
        val generation = lane.generation
        appScope.launch(Dispatchers.Default) {
            lane.admission.withLock {
                if (generation != lane.generation) return@withLock
                val route = currentRoute(conversationId) ?: return@withLock
                if (replyId != null && route.conversation.currentMessages.lastOrNull()?.id != replyId) return@withLock
                if (route.mode != CollaborationMode.SOLO && route.config.autoFollow) {
                    enqueueLocked(conversationId, lane, follow = route.identity, branch = route.pathFingerprint, parent = parent)
                }
            }
        }
    }

    private fun enqueueLocked(
        id: Uuid,
        lane: Lane,
        follow: String? = null,
        branch: String? = null,
        continuation: StewardRow.Request? = null,
        parent: ContextRun? = null,
    ) {
        val withdrawn = AtomicBoolean()
        val task = appScope.launch(Dispatchers.Default + (parent ?: EmptyCoroutineContext), start = CoroutineStart.LAZY) {
            try {
                recovered.await()
                lane.opLock.withLock {
                    if (follow != null) {
                        turn(id, withdrawn, follow, branch = branch, continuation = continuation)
                    } else {
                        var remaining = inboxPreviews(id.toString())
                        while (remaining.isNotEmpty()) {
                            turn(id, withdrawn, follow = null)
                            currentCoroutineContext().ensureActive()
                            val next = inboxPreviews(id.toString())
                            if (next.size >= remaining.size) break
                            remaining = next
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Companion could not complete a turn ($id)", failure)
                _problems.update { it + (id.toString() to (failure.message ?: collaborationStatus.failed)) }
            }
        }
        register(id, lane, task, withdrawn)
        task.start()
    }

    private fun register(id: Uuid, lane: Lane, task: Job, withdrawn: AtomicBoolean, question: Boolean = false) {
        val key = id.toString()
        synchronized(lanes) {
            lane.tasks[task] = withdrawn
            if (question) lane.questions += task
            _running.update { it + key }
        }
        task.invokeOnCompletion {
            synchronized(lanes) {
                lane.tasks.remove(task)
                lane.questions.remove(task)
                if (lane.tasks.isEmpty()) _running.update { it - key }
            }
        }
    }

    /** A revision receives the main prompt and model, without any action tools or the main session's writable mounts. */
    internal suspend fun reviseWithAgy(
        conversation: Conversation,
        input: me.rerere.rikkihub.data.cli.CliHistory.RevisionInput,
        onUpdate: (JsonObject) -> Unit,
    ): Pair<me.rerere.rikkihub.data.cli.AcpPromptResult, me.rerere.ai.ui.ModelSnapshot> {
        val target = checkNotNull(agyTarget(conversation))
        return checkNotNull(agyHost).isolatedTurn(
            target, input.server, input.system, input.blocks, input.tools,
            collaborationStatus.revisionLimit, collaborationStatus.revisionOptions, onUpdate = onUpdate,
        )
    }

    private suspend fun agySummary(
        conversation: Conversation,
        range: List<MessageNode>,
        previousSummary: String?,
        config: CompressionConfig,
        templateId: String,
        focus: String,
    ): AgySummary {
        if (!settingsStore.settingsFlow.value.cliHistoryPrompt.enabled) {
            throw CompressRejectedException(CompressErrorCodes.CLI_CONVERSATION, collaborationStatus.summaryHistoryOff)
        }
        val target = agyTarget(conversation) ?: error(collaborationStatus.agyUnavailable)
        return AgySummary(target, range, previousSummary, config, templateId, focus, collaborationStatus)
    }

    internal suspend fun estimateAgySummary(
        conversation: Conversation,
        range: List<MessageNode>,
        previousSummary: String?,
        config: CompressionConfig,
        templateId: String,
        focus: String,
    ): Int = withContext(Dispatchers.Default) {
        agySummary(conversation, range, previousSummary, config, templateId, focus).estimate
    }

    internal suspend fun summarizeWithAgy(
        conversation: Conversation,
        range: List<MessageNode>,
        previousSummary: String?,
        config: CompressionConfig,
        templateId: String,
        focus: String,
        allowMultiple: Boolean = false,
        onProgress: (requests: Int, completed: Int, total: Int, usage: TokenUsage?) -> Unit = { _, _, _, _ -> },
    ): CompressionRunResult = withContext(Dispatchers.Default) {
        agySummary(conversation, range, previousSummary, config, templateId, focus).generate(
            conversation, checkNotNull(agyHost) { collaborationStatus.agyHost },
            usageRecorder, allowMultiple, agyTarget, onProgress,
        )
    }

    internal suspend fun executeBoardAssignment(
        route: CompanionRoute, args: JsonObject, execution: ToolExecutionContext,
    ): List<UIMessagePart> {
        check(route.dispatchEnabled && route.maintenanceAllowed && route.board?.locked == false)
        val tools = Tools(route, dao.maxSeq(route.key) + 1, AtomicBoolean(), agyTarget(route.conversation),
            route.settings.toolOverrides, route.settings.promptTexts(route.assistant))
        return listOf(UIMessagePart.Text(tools.runDispatch(args, execution)))
    }

    internal suspend fun runInbox(route: CompanionRoute, work: WorkRun): String {
        val id = route.conversation.id
        val lane = laneOf(id)
        val withdrawn = AtomicBoolean()
        val itemId = checkNotNull(work.target.inboxId)
        val self = currentCoroutineContext()[Job]!!
        lane.admission.withLock { register(id, lane, self, withdrawn) }
        return try {
            lane.opLock.withLock {
                val row = dao.getInbox(route.key, itemId).singleOrNull()
                val result = if (row != null) {
                    check(route.accepts(row, dao.getSteward(route.key))) { collaborationStatus.targetChanged }
                    turn(id, withdrawn, follow = null)
                } else {
                    check(work.resuming) { "收件记录已变化，无法再次执行。" }
                    val source = Source.valueOf(work.target.identity)
                    turn(id, withdrawn, follow = route.identity, branch = route.pathFingerprint,
                        continuation = StewardRow.Request(source, "内部任务来信 · ${work.task.id}"))
                }
                checkNotNull(result) { collaborationStatus.paused }
            }
        } finally {
            withdrawn.set(true)
            if (inboxPreviews(route.key).none { it.id == itemId }) reservedInbox.remove(itemId)
        }
    }

    internal suspend fun ask(id: Uuid, identity: String, text: String, branch: String? = null): String {
        require(text.isNotBlank()) { "问题为空" }
        val lane = laneOf(id)
        val withdrawn = AtomicBoolean()
        return try {
            coroutineScope {
                val self = currentCoroutineContext()[Job]!!
                lane.admission.withLock { register(id, lane, self, withdrawn, question = true) }
                recovered.await()
                lane.opLock.withLock {
                    turn(id, withdrawn, follow = identity, question = text, branch = branch) ?: error("当前助手不可用，请检查协作设置")
                }
            }
        } finally {
            withdrawn.set(true)
        }
    }

    internal suspend fun stopQuestion(id: Uuid, expectedStartedAt: Long?, taskId: String? = null): Boolean =
        stopTask(id, expectedStartedAt, question = true, taskId = taskId)

    internal suspend fun stopActivity(id: Uuid, expectedStartedAt: Long, anchor: String?, taskId: String? = null): Boolean =
        stopTask(id, expectedStartedAt, question = false, anchor = anchor, taskId = taskId)

    internal suspend fun stopBoardRequest(id: Uuid, activity: CompanionActivity, request: String): Boolean =
        stopTask(id, activity.startedAt, question = false, taskId = null, anchor = activity.anchor, boardRequest = request)

    private suspend fun stopTask(
        id: Uuid,
        expectedStartedAt: Long?,
        question: Boolean,
        taskId: String?,
        anchor: String? = null,
        boardRequest: String? = null,
    ): Boolean {
        val job = synchronized(lanes) {
            val key = id.toString()
            val lane = lanes[key] ?: return false
            val job = if (expectedStartedAt == null) {
                if (taskId != null) return false
                lane.questions.singleOrNull() ?: return false
            } else {
                val activity = _activity.value[key] ?: return false
                if (boardRequest != null && (activity.boardRequest != boardRequest || activity.sharedRequest || activity.taskId != null)) return false
                if (activity.startedAt != expectedStartedAt || question != activity.synchronous ||
                    activity.anchor != anchor || taskId != null && activity.taskId != taskId
                ) return false
                lane.active ?: return false
            }
            if (lane.tasks[job]?.compareAndSet(false, true) != true) return false
            job
        }
        job.cancelAndJoin()
        return true
    }

    private suspend fun cancelLocked(lane: Lane) {
        lane.generation++
        val tasks = synchronized(lanes) {
            lane.tasks.values.forEach { it.set(true) }
            lane.tasks.keys.toList()
        }
        tasks.forEach { it.cancel() }
        lane.compression?.job?.cancelAndJoin()
        tasks.joinAll()
    }

    suspend fun stop(conversationId: Uuid) {
        val lane = laneOf(conversationId)
        lane.admission.withLock { cancelLocked(lane) }
    }

    internal suspend fun changeSubagents(conversationId: Uuid, save: suspend () -> Unit) {
        val lane = laneOf(conversationId)
        lane.admission.withLock {
            // Changing an access decision must never deliver the waiting inbox or retry old work.
            save()
            _directoryProblems.update { it - conversationId.toString() }
        }
    }

    internal suspend fun changeContext(conversationId: Uuid, save: suspend () -> Unit) {
        recovered.await()
        val lane = laneOf(conversationId)
        lane.admission.withLock {
            require(lane.compression == null && conversationId.toString() !in _running.value && lane.opLock.tryLock()) {
                collaborationStatus.busy
            }
            try {
                val previous = ContextJournal.policy(conversationId, "companion")
                save()
                val next = ContextJournal.policy(conversationId, "companion")
                if (previous.copy(compressionHint = next.compressionHint) != next) {
                    invalidateAgySessionLocked(conversationId.toString())
                }
            } finally {
                lane.opLock.unlock()
            }
        }
    }

    internal suspend fun changeConfiguration(conversationId: Uuid, save: suspend () -> Unit) {
        val lane = laneOf(conversationId)
        lane.admission.withLock {
            val before = currentRoute(conversationId)?.identity
            // A refused write must leave the running turn, compression and waiting inbox untouched.
            save()
            withContext(NonCancellable) {
                try {
                    val next = currentRoute(conversationId)
                    if (before == next?.identity) return@withContext
                    cancelLocked(lane)
                    lane.opLock.withLock {
                        _problems.update { it - conversationId.toString() }
                        next?.takeUnless { it.mode == CollaborationMode.SOLO }?.let { recordRoleChange(it) }
                    }
                    if (inboxPreviews(conversationId.toString()).any { CompanionRoute.materialBudget(it)?.held != true }) {
                        enqueueLocked(conversationId, lane)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // The configuration is already committed. The next feed also compares the persisted roles.
                    Log.w(TAG, "Could not append the companion role change ($conversationId)", failure)
                }
            }
        }
    }

    private fun roleNotice(before: StewardFeed.Flags, after: StewardFeed.Flags): String {
        fun label(flags: StewardFeed.Flags) = when (flags.mode) {
            CollaborationMode.SOLO -> "Solo"
            CollaborationMode.FUSION -> listOfNotNull("Fusion", flags.specialistName).joinToString(" · ")
            CollaborationMode.TRINE -> "Trine"
        }
        return collaborationStatus.roleChange(label(before), label(after))
    }

    private suspend fun recordRoleChange(route: CompanionRoute) {
        val state = dao.getSteward(route.key) ?: return
        val previous = runCatching { JsonInstant.decodeFromString(StewardFeed.Flags.serializer(), state.fedFlags) }.getOrNull()
            ?: return
        if (!route.changesRole(previous)) return
        val now = System.currentTimeMillis()
        val seq = dao.maxSeq(route.key) + 1
        val note = StewardRow.Feed(roleNotice(previous, route.flags), roleChange = true).entity(route.key, seq, seq, now)
        // The next real turn must still see any intervening change of board, visibility or branch.
        val flags = previous.copy(mode = route.mode, specialistId = route.specialistId, specialistName = route.specialist?.name)
        dao.claim(emptyList(), listOf(note), state.copy(
            fedFlags = JsonInstant.encodeToString(StewardFeed.Flags.serializer(), flags), cliSession = "", updatedAt = now,
        ))
        dropAgySession(route.key)
    }

    private fun laneOf(conversationId: Uuid): Lane = synchronized(lanes) {
        lanes.getOrPut(conversationId.toString()) { Lane() }
    }

    private suspend fun turn(
        conversationId: Uuid,
        withdrawn: AtomicBoolean,
        follow: String?,
        question: String? = null,
        branch: String? = null,
        continuation: StewardRow.Request? = null,
    ): String? {
        val route = currentRoute(conversationId) ?: return null
        val key = route.key
        val work = currentCoroutineContext()[WorkRun]
        val steward = dao.getSteward(key)
        val synchronous = question != null && (work == null || work.parentWaiting())
        val pending = if (question == null && follow == null) {
            val selected = work?.target?.inboxId
            route.inbox(inboxPreviews(key), steward).filter {
                !it.held && if (selected != null) it.row.id == selected else it.row.id !in reservedInbox
            }.mapNotNull { entry ->
                if (entry.row.source == Source.DIRECT_ROUTE.name || entry.row.text.length <= CompanionRoute.INBOX_PREVIEW_CHARS) entry
                else dao.getInbox(key, entry.row.id).singleOrNull()?.takeIf { it.target == entry.row.target }?.let { entry.copy(row = it) }
            }
        } else emptyList()
        val matching = pending.filter { it.budget == null && it.accepted && (it.row.source != Source.MAIN_TOOL.name ||
            route.config.mainAware && (route.mode != CollaborationMode.SOLO || route.dispatchEnabled)) }
        val followNow = follow == route.identity && branch == route.pathFingerprint &&
            (route.config.autoFollow || continuation != null) && route.mode != CollaborationMode.SOLO
        if (question != null && (follow != route.identity || branch != null && branch != route.pathFingerprint ||
                (!route.config.mainAware && work?.target?.version == null) || route.mode == CollaborationMode.SOLO)
        ) {
            if (work != null) error(collaborationStatus.accessChanged)
            return "协作设置已改变，请重新发起请求"
        }
        if (matching.size != pending.size) {
            _problems.update { it + (key to collaborationStatus.paused) }
        }
        if (matching.isEmpty() && !followNow && question == null) return null
        val appSettings = route.settings
        val chatAgy = if (agyHost == null) Result.success(null) else runCatching { agyTarget(route.conversation) }
            .onFailure { if (it is CancellationException) throw it }
        fun unavailable(message: String): String {
            if (work != null) error(message)
            _problems.update { it + (key to message) }
            return message
        }
        val selected = if (route.mode == CollaborationMode.SOLO) null else resolveBackend(route)
        if (selected is StewardBackend.Unavailable) return unavailable(selected.reason)
        if (selected is StewardBackend.Agy && chatAgy.getOrNull() == null) {
            return unavailable(collaborationStatus.agyUnavailable)
        }
        if (matching.size == pending.size) _problems.update { it - key }
        val lane = laneOf(conversationId)
        val task = currentCoroutineContext()[Job]!!
        return coroutineScope {
            val owner = currentCoroutineContext()[Job]!!
            val watcher = if (library != null) launch {
                val boardFlow = route.board?.let { board ->
                    boards.observeBoard(board.id).map { it?.let { entity -> entity.locked to entity.settings } }.distinctUntilChanged()
                } ?: flowOf(null)
                combine(
                    settingsStore.settingsFlow,
                    boards.observeEffectiveBoardId(key, route.assistant.id.toString()),
                    boardFlow,
                    library.libraryFlow(),
                ) { _, _, _, _ -> Unit }.collect {
                    if (currentRoute(conversationId)?.isContinuationOf(route) != true) {
                        withdrawn.set(true)
                        owner.cancel(CancellationException("协作设置已改变"))
                    }
                }
            } else null
            synchronized(lanes) {
                lane.active = task
                _activity.update { states ->
                    states + (key to CompanionActivity(
                        anchor = route.path.lastOrNull()?.id?.takeIf { followNow && question == null && continuation == null }, mode = route.mode,
                        name = route.specialist?.name, synchronous = synchronous, startedAt = System.currentTimeMillis(),
                        taskId = work?.task?.id, ownerReplyId = work?.task?.anchor,
                    ))
                }
            }
            try {
                when (route.mode) {
                    CollaborationMode.SOLO -> {
                        if (route.board == null || route.board.locked) return@coroutineScope unavailable(collaborationStatus.boardUnavailable)
                        if (!route.maintenanceAllowed) return@coroutineScope unavailable(collaborationStatus.boardMaintainer)
                        if (chatAgy.isFailure && route.board.decodeSettings().writerModelId == null && route.maintainer?.modelId == null) {
                            return@coroutineScope unavailable(collaborationStatus.agyUnavailable)
                        }
                        var last: String? = null
                        for (item in matching) {
                            currentCoroutineContext().ensureActive()
                            markBoardActivity(key, listOf(item.row))
                            last = runSolo(route, item.row, chatAgy.getOrNull(), withdrawn)
                            if (last == null || _problems.value[key] == last) break
                        }
                        last
                    }
                    CollaborationMode.FUSION, CollaborationMode.TRINE -> {
                        val disabled = route.mode == CollaborationMode.TRINE && !route.maintenanceAllowed
                        if (matching.any { !it.ready }) unavailable(if (disabled) collaborationStatus.boardMaintainer else collaborationStatus.boardLocked)
                        var directText: String? = null
                        val ready = matching.filter { it.ready }.map { it.row }.dropWhile { row ->
                            if (CompanionRoute.materialInput(row) == null) return@dropWhile false
                            directText = inboxOriginal(conversationId, row.id)
                            if (directText != null) return@dropWhile false
                            unavailable(statusContext?.getString(R.string.work_error) ?: "无法核对这份原稿，已保留收件记录。")
                            true
                        }
                        if (ready.isEmpty() && !followNow && question == null) return@coroutineScope null
                        // A direct upload never shares a prompt with a job that can mail or revise the main chat.
                        val first = ready.firstOrNull()
                        val direct = first?.source == Source.DIRECT_ROUTE.name
                        val manual = !route.dispatchEnabled && route.mode == CollaborationMode.TRINE
                        val batch = if (direct || manual && first?.source == Source.BUTTON.name) listOf(checkNotNull(first)) else {
                            val budget = (selected as? StewardBackend.Api)?.model?.let {
                                compressionInputBudget(it, route.specialist?.generationConfig?.maxTokens ?: route.assistant.maxTokens)
                            }
                            var used = 0
                            ready.takeWhile { item ->
                                if (item.source == Source.DIRECT_ROUTE.name || manual && item.source == Source.BUTTON.name) return@takeWhile false
                                if (budget == null || route.legacyBoard) return@takeWhile true
                                used += TokenCounter.count(item.text) + 32
                                item == first || used < budget / 2
                            }
                        }
                        val claimed = if (direct && directText == null && checkNotNull(first).text.length > CompanionRoute.INBOX_PREVIEW_CHARS) {
                            val original = dao.getInbox(key, first.id).singleOrNull()?.takeIf { it.target == first.target }
                                ?: return@coroutineScope unavailable(collaborationStatus.targetChanged)
                            listOf(original)
                        } else batch
                        markBoardActivity(key, claimed)
                        runCompanion(route, appSettings, checkNotNull(selected), chatAgy.getOrNull(), steward, claimed, withdrawn, question,
                            continuation = continuation, directText = directText)
                    }
                }
            } finally {
                watcher?.cancel()
                synchronized(lanes) {
                    lane.active = null
                    _activity.update { it - key }
                }
            }
        }
    }

    private fun markBoardActivity(key: String, batch: List<BoardStewardInboxEntity>) {
        val item = batch.firstOrNull { it.source == Source.BUTTON.name }
        synchronized(lanes) {
            _activity.update { states ->
                val active = states[key] ?: return@update states
                states + (key to active.copy(
                    boardRequest = item?.id, boardTarget = item?.target, sharedRequest = batch.size > 1,
                ))
            }
        }
    }

    private suspend fun boardJob(
        route: CompanionRoute,
        task: String,
        target: BoardAgyHost.Target?,
        withdrawn: AtomicBoolean,
        runId: String = Uuid.random().toString(),
    ): BoardWorker.Job {
        val board = checkNotNull(route.board)
        val ids = route.path.map { it.id }
        val baseline = boards.resolve(board.id, route.key, ids)?.id
        return BoardWorker.Job(
            runId = runId, conversationId = route.key, assistantId = route.assistant.id,
            boardId = board.id, pathMessageIds = ids,
            baseRevisionId = baseline,
            task = task, withdrawn = withdrawn::get, agyTarget = target, mode = route.mode,
            stillCurrent = {
                val latest = currentRoute(route.conversation.id)
                !withdrawn.get() && latest != null && latest.isContinuationOf(route) &&
                    (route.mode == CollaborationMode.TRINE || boards.resolve(board.id, route.key, latest.path.map { it.id })?.id == baseline)
            },
            maintainer = route.maintainer,
            pathFingerprint = route.pathFingerprint,
        )
    }

    private val _legacyBoardResults = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 8)
    internal val legacyBoardResults = _legacyBoardResults.asSharedFlow()
    private val _soloTargets = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val soloTargets = _soloTargets.asStateFlow()
    private val _soloResults = MutableStateFlow<Map<String, String>>(emptyMap())
    val soloResults = _soloResults.asStateFlow()

    suspend fun soloCovered(conversationId: Uuid, boardId: String, messages: List<UIMessage>): Boolean {
        val hash = CompanionRoute.fingerprint(StewardFeed.fedPathOf(messages))
        return worker.readLog(boardId).any { entry ->
            entry.conversationId == conversationId.toString() && entry.mode == CollaborationMode.SOLO &&
                entry.pathFingerprint == hash && entry.outcome != BoardLogEntry.Outcome.FAILED
        }
    }

    private suspend fun runSolo(
        route: CompanionRoute,
        item: BoardStewardInboxEntity,
        target: BoardAgyHost.Target?,
        withdrawn: AtomicBoolean,
    ): String? {
        val feed = StewardFeed.feed(route.conversation.currentMessages, null) { BoardRecord.estimateTokens(it) <= 24_000 }
        val task = buildString {
            appendLine("请按这次要求直接维护看板，完成后简要说明结果。")
            appendLine(item.text)
            if (feed.chunks.isNotEmpty()) {
                appendLine("以下是主会话中可见的上下文，仅供理解剧情和当前进展。")
                append(feed.chunks.joinToString("\n\n").takeLast(48_000))
            }
        }
        _soloTargets.update { it + (route.key to route.encodeDestination()) }
        val job = boardJob(route, task, target, withdrawn)
        worker.unavailableReason(job)?.let { error ->
            _problems.update { it + (route.key to error) }
            return error
        }
        if (!job.stillCurrent() || !dao.claimCurrent(route.key, listOf(item), emptyList(), null)) return null
        _soloResults.update { it - route.key }
        return try {
            val items = if (item.source == Source.MAIN_TOOL.name) listOf(item.id) else emptyList()
            val result = worker.run(job, items)
            val text = when (result.status) {
                BoardWorker.WorkerResult.Status.COMMITTED -> collaborationStatus.boardOk(result.opCount)
                BoardWorker.WorkerResult.Status.NO_CHANGE -> collaborationStatus.boardUnchanged
                BoardWorker.WorkerResult.Status.CANCELLED -> collaborationStatus.boardStopped
                BoardWorker.WorkerResult.Status.FAILED, BoardWorker.WorkerResult.Status.TIMEOUT,
                BoardWorker.WorkerResult.Status.REJECTED -> collaborationStatus.boardFailed(result.error ?: collaborationStatus.failed)
            }
            _soloResults.update { it + (route.key to text) }
            if (result.status !in setOf(BoardWorker.WorkerResult.Status.COMMITTED, BoardWorker.WorkerResult.Status.NO_CHANGE)) {
                _problems.update { it + (route.key to text) }
            }
            text
        } catch (cancelled: CancellationException) {
            _soloResults.update { it + (route.key to collaborationStatus.boardStopped) }
            throw cancelled
        }
    }

    private data class PendingFeed(
        val feed: StewardFeed.Feed,
        val revisionId: String?,
        val previousFlags: StewardFeed.Flags?,
    )

    private suspend fun pendingFeed(
        route: CompanionRoute,
        model: Model?,
        steward: BoardStewardEntity?,
    ): PendingFeed {
        val board = route.board
        val boardId = board?.id
        val key = route.key
        val policy = ContextJournal.policy(route.conversation.id, "companion")
        val path = policy.project(route.conversation).currentMessages.let { messages ->
            if (policy.excluded.isEmpty() && policy.corrections.isEmpty() && policy.invalidated.isEmpty()) messages
            else messages.map { message ->
                message.copy(parts = message.parts.map { part ->
                    if (part is UIMessagePart.Tool && AcpParts.isAcpTool(part) && !AcpParts.isLocalCommand(part)) {
                        AgySummary.toolOutcome(part)
                    } else part
                })
            }
        }
        val revision = boardId?.let { boards.resolve(it, key, route.path.map { message -> message.id }) }
        val flags = route.flags
        val fedFlags = steward?.let { runCatching { JsonInstant.decodeFromString(StewardFeed.Flags.serializer(), it.fedFlags) }.getOrNull() }
        val fedSnapshot = when {
            board == null || steward?.fedBoardId != board.id -> null
            steward.fedRevisionId == null -> BoardSnapshot()
            else -> boards.getRevision(steward.fedRevisionId)?.toSnapshot()
        }
        val notices = buildList {
            if (fedFlags != null && route.changesRole(fedFlags)) add(roleNotice(fedFlags, flags))
            if (fedFlags == null) {
                if (board != null) add(StewardFeed.statusLine(board.name, flags))
            } else if (route.mode == CollaborationMode.FUSION) {
                if (steward.fedBoardId != boardId || fedFlags.locked != flags.locked) {
                    add(if (board == null) "已解除看板绑定。" else StewardFeed.statusLine(board.name, flags))
                } else if (board != null && steward.fedRevisionId != revision?.id) {
                    add("用户修改了看板，请在需要时读取当前可见内容。")
                }
            } else {
                addAll(StewardFeed.boardNotices(
                    steward.fedBoardId, fedSnapshot, fedFlags, boardId, board?.name.orEmpty(),
                    board?.let { revision?.toSnapshot() ?: BoardSnapshot() }, flags, board?.decodeSettings()?.revealHidden == true,
                ))
            }
        }
        val fedPath = steward?.let { decodeFedPath(it.fedPath) }
        val budget = (model?.contextLength ?: AGY_CONTEXT_TOKENS) * FIRST_FEED_SHARE
        val feed = StewardFeed.feed(path, fedPath, notices) { BoardRecord.estimateTokens(it) <= budget }
        return PendingFeed(feed, revision?.id, fedFlags)
    }

    private suspend fun runCompanion(
        route: CompanionRoute,
        appSettings: Settings,
        backend: StewardBackend,
        chatAgy: BoardAgyHost.Target?,
        steward: BoardStewardEntity?,
        inbox: List<BoardStewardInboxEntity>,
        turnWithdrawn: AtomicBoolean,
        question: String?,
        continuation: StewardRow.Request?,
        directText: String?,
    ): String? {
        val conversation = route.conversation
        val conversationId = conversation.id
        val key = route.key
        val board = route.board
        val assistant = route.assistant
        val assistantId = assistant.id
        val boardId = board?.id
        val target = chatAgy.takeIf { backend is StewardBackend.Agy }
        val model = (backend as? StewardBackend.Api)?.model
        val path = conversation.currentMessages
        val (feed, revisionId, fedFlags) = pendingFeed(route, model, steward)
        val flags = route.flags
        val now = System.currentTimeMillis()
        val segment = currentCoroutineContext()[WorkRun]
        val synchronous = question != null && (segment == null || segment.parentWaiting())
        val hasWork = feed.chunks.isNotEmpty() || inbox.isNotEmpty() || question != null || continuation != null
        // Moving the feed cursor alone must not retarget a previously interrupted turn.
        val nextFlags = flags.copy(turnTarget = if (hasWork) route.encodeDestination() else fedFlags?.turnTarget)
        val cursor = (steward ?: BoardStewardEntity(conversationId = key, updatedAt = now)).copy(
            fedPath = JsonInstant.encodeToString(ListSerializer(StewardFeed.FedMessage.serializer()), feed.fedPath),
            fedBoardId = boardId,
            fedRevisionId = revisionId,
            fedFlags = JsonInstant.encodeToString(StewardFeed.Flags.serializer(), nextFlags),
            updatedAt = now,
        )
        if (!hasWork) {
            if (steward?.copy(updatedAt = now) != cursor) dao.upsertSteward(cursor)
            return null
        }
        val turnSeq = dao.maxSeq(key) + 1
        val feeds = feed.chunks.mapIndexed { index, chunk -> StewardRow.Feed(chunk, sources = feed.sources[index]) }
        val requests = buildList {
            if (inbox.any { it.images != null }) requireImageSupport(backend)
            inbox.forEach { item ->
                val images = if (item.images == null) emptyList() else withContext(Dispatchers.IO) { materials.images(item) }
                add(StewardRow.Request(Source.valueOf(item.source), directText ?: item.text, images))
            }
            if (question != null) add(StewardRow.Request(
                when {
                    segment?.target?.version != null -> Source.DIRECT_ROUTE
                    synchronous -> Source.MAIN_SYNC
                    else -> Source.MAIN_TOOL
                },
                if (segment?.resuming == true) "内部任务来信 · ${segment.task.id}" else question,
            ))
            if (continuation != null) add(continuation)
        }
        val groups = if (target != null) buildAgyPromptGroups(feeds, requests) else {
            val rows = requests.flatMap { it.parts() }
            listOf((feeds + rows) to false)
        }
        val claimed = mutableListOf<BoardStewardMessageEntity>()
        val prompts = groups.map { (group, commandCandidate) ->
            val rows = group.map { row -> row.entity(key, turnSeq + claimed.size, turnSeq, now).also { claimed += it } }
            val replySeq = turnSeq + claimed.size
            val placeholder = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()).withCompanionName(route)
            claimed += replyRow(key, replySeq, turnSeq, STATUS_RUNNING, placeholder, now)
            Prompt(rows, replySeq, commandCandidate, placeholder.id, group.any { it is StewardRow.Feed && it.intermediate })
        }
        val draft = if (board != null && !board.locked && route.mode == CollaborationMode.FUSION) {
            worker.prepareFusion(boardJob(route, inbox.joinToString("\n") { it.text }.ifBlank { question ?: "跟进主会话" }, chatAgy, turnWithdrawn))
        } else null
        val texts = appSettings.promptTexts(assistant)
        val direct = segment?.target?.version != null || continuation?.source == Source.DIRECT_ROUTE ||
            inbox.any { it.source == Source.DIRECT_ROUTE.name }
        val tools = Tools(route, turnSeq, turnWithdrawn, chatAgy, appSettings.toolOverrides, texts, draft, direct,
            manualBoard = inbox.any { it.source == Source.BUTTON.name } || continuation?.source == Source.BUTTON,
            canReview = !synchronous && !direct && path.lastOrNull()?.role == MessageRole.ASSISTANT)
        var persisted = false
        try {
            val system = tools.policy.instructions(systemPrompt(route, appSettings, target != null, draft?.instructions))
            suspend fun runTurn(): String? = tools.withAccess(model) {
                var prepared: List<UIMessage>? = null
                if (model != null && (!route.legacyBoard || direct)) {
                    val available = compressionInputBudget(model, route.specialist?.generationConfig?.maxTokens ?: assistant.maxTokens)
                    if (available != null) {
                        val currentRows = prompts.single().rows
                        val input = assemble(currentRows, currentTurn = turnSeq)
                        val overhead = TokenCounter.count(system) + 4 + tools.available().sumOf { estimateToolTokens(it, model, emptyList()) }
                        val required = input.sumOf { it.estimatedTokens() } + overhead
                        if (required > available && !route.legacyBoard && input.isNotEmpty()) {
                            val (feedRows, requestRows) = currentRows.partition { it.kind == KIND_FEED }
                            val details = if (requestRows.isNotEmpty()) assemble(feedRows).singleOrNull() else null
                            val original = if (details == null) input.single()
                                else assemble(requestRows, currentTurn = turnSeq).single()
                            val source = inbox.singleOrNull()
                            var part = 0
                            prepared = materials.prepareTurn(original, details, source, route.identity, available - overhead) { section, limit ->
                                tools.requireCurrent()
                                val label = collaborationStatus.readingPart(++part)
                                _activity.update { all -> all[key]?.let { all + (key to it.copy(active = listOf(label))) } ?: all }
                                val notes = readMaterialPart(route, appSettings, model, section, limit)
                                tools.requireCurrent()
                                notes
                            }?.let(::listOf)
                            _activity.update { all -> all[key]?.let { all + (key to it.copy(active = emptyList())) } ?: all }
                        }
                        if (required > available && prepared == null) {
                            val reason = collaborationStatus.apiLimit(required, available)
                            if (direct && inbox.isNotEmpty()) {
                                val item = inbox.single()
                                val budget = CompanionRoute.MaterialBudget(required, available)
                                laneOf(conversationId).inboxChanges.withLock {
                                    tools.requireCurrent()
                                    val target = route.withBudget(item, budget)
                                    if (item.target != target) dao.updateInboxIfCurrent(item, target)
                                }
                            } else _problems.update { it + (key to reason) }
                            if (segment != null) error(reason)
                            return@withAccess reason
                        }
                    }
                }
                tools.requireCurrent()
                persisted = dao.claimCurrent(key, inbox, claimed, cursor.copy(turnComplete = false))
                if (!persisted) return@withAccess null
                if (steward != null && (continuation != null || steward.fedBoardId != boardId || route.changesRole(fedFlags))) {
                    invalidateAgySessionLocked(key)
                }
                val ids = prompts.flatMap { it.rows }.mapNotNull { decode(it.message)?.id?.toString() } +
                    prompts.map { it.replyId.toString() } + route.path.map { it.id }
                // Only the legacy inbox has journal links. Managed attempts own their run records.
                val items = if (segment != null) emptyList() else inbox.filter { it.source == Source.MAIN_TOOL.name }.map { it.id }
                withCollaborationContext(conversationId, "companion", ids, target != null, items) { record ->
                    record?.add("prompt", route.specialist?.name ?: route.mode.name, system, "companion")
                    record?.addSource("prompt", route.specialist?.name ?: route.mode.name, system, "role/prompt", system, "role/companion")
                    if (target != null) {
                        agyTurn(conversationId, assistantId, target, system, tools, prompts, turnSeq, now, synchronous = synchronous)
                    } else {
                        apiTurn(route, appSettings, checkNotNull(model), system, tools, prompts.single(), turnSeq, now, prepared)
                    }
                }
            }
            return runTurn()
        } catch (failure: Throwable) {
            if (persisted) withContext(NonCancellable) {
                val running = dao.getMessages(key).filter { it.turnSeq == turnSeq && it.status == STATUS_RUNNING }
                val stopped = failure is CancellationException
                for (row in running) {
                    val message = decode(row.message) ?: UIMessage.assistant("")
                    val text = if (stopped) STOPPED_CALL else FAILED_CALL
                    dao.settleReply(replyRow(key, row.seq, turnSeq, if (stopped) STATUS_STOPPED else STATUS_FAILED,
                        withUnansweredTools(message, text).let { it.copy(parts = it.parts + UIMessagePart.Text(text, ERROR_METADATA)) }, now))
                }
            }
            throw failure
        } finally {
            withContext(NonCancellable) {
                if (persisted) tools.abort() else draft?.discard()
                if (route.legacyBoard && inbox.any { it.source == Source.BUTTON.name }) {
                    val outcome = if (persisted) dao.messagesBefore(key, Long.MAX_VALUE, 1)
                        .firstOrNull { it.turnSeq == turnSeq && it.kind == KIND_STEWARD }?.status else null
                    inbox.filter { it.source == Source.BUTTON.name }.forEach {
                        _legacyBoardResults.tryEmit(it.id to (outcome ?: STATUS_FAILED))
                    }
                }
            }
        }
    }

    private suspend fun systemPrompt(
        route: CompanionRoute,
        appSettings: Settings,
        agy: Boolean = false,
        boardGuide: String? = null,
    ): String {
        val board = route.board
        val texts = appSettings.promptTexts(route.assistant)
        val prefix = if (agy) AcpLocalBridge.NATIVE_PREFIX else ""
        val base = when {
            route.mode == CollaborationMode.FUSION -> buildString {
                val specialist = checkNotNull(route.specialist)
                appendLine(specialist.systemPrompt)
                if (boardGuide != null) {
                    appendLine("你直接维护当前看板。读取结果只展示玩家可见的内容，请仅修改明确可见的项目。")
                    appendLine(if (agy) boardGuide.replace("board_", "${prefix}board_") else boardGuide)
                }
            }
            board == null -> ""
            else -> {
                val settings = board.decodeSettings()
                BoardPrompt.stewardSystem(
                    settings = settings.copy(instructions = route.config.instructions),
                    boardName = board.name,
                    templateGuide = settings.templateId?.let { templates.get(it, Locale.SIMPLIFIED_CHINESE) }?.guide.orEmpty(),
                    templates = templates.list(Locale.SIMPLIFIED_CHINESE).sortedBy { it.id }.map { it.name to it.description },
                    toolPrefix = prefix,
                    overrides = appSettings.toolOverrides,
                    texts = texts,
                )
            }
        }
        val historyNote = if (agy) "协作历史文件里的同步求助都已结束，旧工具回执仅供核对进度。请按本轮收到的请求处理。\n" else ""
        if (route.legacyBoard) return historyNote + base
        return buildString {
            append(historyNote)
            appendLine(collaborationSystemPrompt(
                id = if (route.mode == CollaborationMode.FUSION) BuiltinToolIds.FUSION_ASSISTANT_SYSTEM else BuiltinToolIds.TRINE_STEWARD_SYSTEM,
                overrides = appSettings.toolOverrides, texts = texts, toolPrefix = prefix,
                specialistName = route.specialist?.name.orEmpty(), dispatchLimit = appSettings.toolExecution.specialistDispatchLimit(),
            ))
            if (base.isNotBlank()) appendLine(base.trimEnd())
            if (!route.config.mainAware) appendLine("当前为幕后协作，不向主会话发送消息。")
            if (board == null || route.mode == CollaborationMode.FUSION) {
                route.config.instructions.trim().takeIf { it.isNotEmpty() }?.let { appendLine("用户的额外要求：\n$it") }
            }
        }.trimEnd()
    }

    private suspend fun readMaterialPart(
        route: CompanionRoute,
        settings: Settings,
        model: Model,
        input: UIMessage,
        limit: Int,
    ): String {
        val assistant = stripWorkerAssistant(route.assistant, "先整理本段证据和未完成的工作。保持原要求和资料的受众，不执行外部操作。").copy(
            workspaceId = null, chatModelId = model.id, maxTokens = minOf(route.assistant.maxTokens ?: limit, limit),
            tavernMode = false, contextMessageLimit = 0,
        )
        // Intermediate summaries have no tools and must not become the owning task's reply or replay checkpoint.
        return kotlinx.coroutines.CoroutineScope(currentCoroutineContext().minusKey(WorkRun)).async {
            var result = UIMessage.assistant("")
            var end: GenerationChunk.GenerationEnd? = null
            var step: GenerationChunk.StepFinished? = null
            generationLoop.generateTextObserved(
                settings = settings, model = model, messages = listOf(input), assistant = assistant,
                memories = emptyList(), maxSteps = 1, conversationId = requestId(route.conversation.id),
                usageTag = UsageTag(UsageSource.BOARD, route.assistant.id, route.conversation.id),
            ).collect { chunk ->
                when (chunk) {
                    is GenerationChunk.StepFinished -> step = chunk
                    is GenerationChunk.GenerationEnd -> end = chunk
                    is GenerationChunk.Messages -> result = merge(chunk.messages.drop(1))
                    else -> Unit
                }
            }
            check(completedApiTurn(end, step, result) && result.toText().isNotBlank()) { collaborationStatus.incomplete }
            result.toText()
        }.await()
    }

    private suspend fun apiTurn(
        route: CompanionRoute,
        appSettings: Settings,
        apiModel: Model,
        system: String,
        tools: Tools,
        prompt: Prompt,
        turnSeq: Long,
        now: Long,
        prepared: List<UIMessage>? = null,
    ): String {
        val key = route.key
        val conversation = route.conversation
        val conversationId = conversation.id
        val assistant = route.assistant
        val replySeq = prompt.replySeq
        var reply = UIMessage(id = prompt.replyId, role = MessageRole.ASSISTANT, parts = emptyList())
        suspend fun saveTerminalReply(status: String) =
            tools.save(replyRow(key, replySeq, turnSeq, status, tools.publicReply(reply), now), reply)
        suspend fun saveRunningReply() {
            dao.updateRunningMessage(key, replySeq, JsonInstant.encodeToString(UIMessage.serializer(), tools.publicReply(reply)))
        }
        _modelWarnings.update { it - key }
        invalidateAgySessionLocked(key)
        val stewardAssistant = (route.specialist?.let { presetWorkerAssistant(assistant, apiModel, it) }
            ?: stripWorkerAssistant(assistant).copy(reasoningLevel = ReasoningLevel.AUTO)).copy(
            promptPreset = AssistantPresets.withSystemPrompt(system),
            chatModelId = apiModel.id,
            chatCliEffort = if (route.fixedModelId != null) route.config.stewardCliEffort else route.settings.chatEffort(assistant),
            workspaceId = null,
            tavernMode = false,
            streamOutput = true,
            contextMessageLimit = 0,
        )
        val stewardTools = tools.available()
        var savedTools = 0
        var lastStep: GenerationChunk.StepFinished? = null
        var end: GenerationChunk.GenerationEnd? = null
        try {
            if (prepared == null) maybeAutoCompressApiSteward(
                conversationId = conversationId,
                conversation = conversation,
                assistant = assistant,
                stewardAssistant = stewardAssistant,
                apiModel = apiModel,
                appSettings = appSettings,
                system = system,
                stewardTools = stewardTools,
                replySeq = replySeq,
                claimedUserRows = prompt.rows,
            )
            val rows = if (prepared == null) projectRows(dao.getMessages(key).filter { it.seq != replySeq }, tools.policy) else emptyList()
            val work = currentCoroutineContext()[WorkRun]
            val saved = work?.takeIf { it.resuming && prepared == null }?.let { it.ledger.history(it.task) }
            val base = prepared ?: saved?.let { JsonInstant.decodeFromString<List<UIMessage>>(it) }
                ?: assemble(rows, Modality.IMAGE in apiModel.inputModalities, turnSeq)
            val assembled = if (work?.resuming == true) work.withResults(base) else base
            val last = assembled.lastOrNull()
            val lookup = if (work?.target?.lookupVersion != null && (work.resuming || last?.role == MessageRole.USER) && !prompt.intermediate) {
                val fits = me.rerere.rikkihub.service.WorkLookup.budget(
                    apiModel, stewardAssistant.maxTokens, system, assembled, stewardTools,
                )
                work.assignmentLookup(stewardTools, route.specialist?.acceptContext != false, fits)
            } else null
            val history = if (lookup == null || last == null) assembled else assembled.dropLast(1) +
                last.copy(parts = last.parts + UIMessagePart.Text(lookup))
            currentCoroutineContext()[ContextRun]?.let { record ->
                for (item in history) record.add("history", item.role.name, item.toText(), "companion")
            }
            generationLoop.generateTextObserved(
                settings = appSettings,
                model = apiModel,
                messages = history,
                assistant = stewardAssistant,
                memories = emptyList(),
                tools = stewardTools,
                maxSteps = route.specialist?.maxSteps ?: MAX_STEPS,
                persistToolCheckpoint = if (work == null && stewardTools.any {
                        it.workspaceIdentity?.mode == me.rerere.ai.ui.WorkspaceToolMode.FREEHAND
                    }) { checkpoint ->
                    reply = checkpoint.last().copy(id = prompt.replyId)
                    saveRunningReply()
                } else null,
                processingStatus = MutableStateFlow(null),
                conversationId = requestId(conversationId),
                usageTag = UsageTag(UsageSource.BOARD, assistant.id, conversationId),
            ).collect { chunk ->
                when (chunk) {
                    is GenerationChunk.StepFinished -> lastStep = chunk
                    is GenerationChunk.GenerationEnd -> end = chunk
                    is GenerationChunk.Messages -> {
                        val output = if (saved != null && chunk.messages.size == history.size) {
                            val original = history.last()
                            listOf(chunk.messages.last().copy(parts = chunk.messages.last().parts.drop(original.parts.size)))
                        } else chunk.messages.drop(history.size)
                        reply = merge(output).copy(id = prompt.replyId)
                        work?.progress(reply)
                        _liveReplies.update { it + (key to (replySeq to tools.publicReply(reply))) }
                        val finished = reply.parts.count { it is UIMessagePart.Tool && it.isExecuted }
                        if (finished != savedTools) {
                            savedTools = finished
                            saveRunningReply()
                        }
                    }
                }
            }
            if (work?.waiting == true) {
                withContext(NonCancellable) { saveTerminalReply(STATUS_WAITING) }
                return ""
            }
            work?.original(me.rerere.rikkihub.data.ai.tools.lastAssistantText(listOf(reply)))
            if (!route.legacyBoard) check(completedApiTurn(end, lastStep, reply)) { collaborationStatus.incomplete }
            tools.finish()
            withContext(NonCancellable) { saveTerminalReply(STATUS_DONE) }
            return reply.toText().trim()
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                reply = withUnansweredTools(reply, STOPPED_CALL)
                saveTerminalReply(STATUS_STOPPED)
            }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Companion generation failed ($conversationId)", e)
            reply = withUnansweredTools(reply, FAILED_CALL).let { it.copy(parts = it.parts + tools.failurePart(e)) }
            saveTerminalReply(STATUS_FAILED)
            if (currentCoroutineContext()[WorkRun] != null) throw e
            return "本次求助失败，未取得完整回复"
        } finally {
            _liveReplies.update { current -> if (current[key]?.first == replySeq) current - key else current }
        }
    }

    private class IncompleteAgyReply(val detail: String) : IllegalStateException(detail)

    /** One prompt of a turn: its user rows, the row its reply goes to, and whether the user chose a text command. */
    private class Prompt(
        val rows: List<BoardStewardMessageEntity>,
        val replySeq: Long,
        val commandCandidate: Boolean,
        val replyId: Uuid,
        val intermediate: Boolean,
    ) {
        val messages by lazy(LazyThreadSafetyMode.NONE) { rows.mapNotNull { decode(it.message) } }
    }

    /**
     * An `agy` steward's turn in the board process: its session is the one kept in the process, else the
     * saved one resumed with the same prompt, else a new one told where its earlier history is. The tools come through the
     * session's bridge route; a dispatch runs in this turn's scope, so stopping the turn stops it.
     */
    private suspend fun agyTurn(
        conversationId: Uuid,
        assistantId: Uuid,
        target: BoardAgyHost.Target,
        system: String,
        tools: Tools,
        prompts: List<Prompt>,
        turnSeq: Long,
        now: Long,
        synchronous: Boolean,
    ): String {
        val key = conversationId.toString()
        val lock = Any()
        val owner = "$key:${tools.route.conversation.generation}:$assistantId:${tools.route.mode}"
        val toolScope = target.binding(owner, "${tools.route.channelIdentity}:${tools.access}")
        val replies = MutableList(prompts.size) {
            UIMessage(id = prompts[it].replyId, role = MessageRole.ASSISTANT, parts = emptyList(), cliToolScope = toolScope)
        }
        var current = 0
        var cancelledCalls: Set<String>? = null
        var answer: String? = null
        suspend fun saveTerminal(index: Int, status: String, cliSession: String? = null) =
            tools.save(
                replyRow(key, prompts[index].replySeq, turnSeq, status, synchronized(lock) { tools.publicReply(replies[index]) }, now),
                synchronized(lock) { replies[index] }, cliSession,
            )
        suspend fun saveRunning(index: Int) {
            val encoded = JsonInstant.encodeToString(UIMessage.serializer(), synchronized(lock) { tools.publicReply(replies[index]) })
            dao.updateRunningMessage(key, prompts[index].replySeq, encoded)
        }
        try {
            checkNotNull(agyHost).lease(target) { lease ->
                supervisorScope {
                    val turn = this
                    val segment = currentCoroutineContext()[WorkRun]
                    var links = emptyMap<String, AgySpecialistCalls>()
                    val finished = MutableStateFlow(0 to 0)
                    fun update(transform: (UIMessage) -> UIMessage) {
                        val snapshot = synchronized(lock) {
                            val next = links.values.fold(transform(replies[current])) { message, link -> link.apply(message) }
                            replies[current] = next
                            segment?.progress(next)
                            val runs = next.parts.count { it is UIMessagePart.Tool && it.runId() != null }
                            finished.value = current to (AcpParts.checkpointProgress(next) + runs)
                            prompts[current].replySeq to tools.publicReply(next)
                        }
                        _liveReplies.update { it + (key to snapshot) }
                    }
                    val work = currentCoroutineContext()[WorkRun]
                    val available = tools.available()
                    val instructions = tools.route.agyWorkspaceInstructions(system, available)
                    val exposed = tools.bridge(available) { tool, args ->
                        val call = currentCoroutineContext()[AcpLocalBridge.McpCall]
                        val running = turn.async(call ?: EmptyCoroutineContext) {
                            tools.requireCurrent()
                            if (synchronized(lock) { prompts[current].intermediate }) {
                                return@async listOf(UIMessagePart.Text("资料还在分段发送，请等待最后一段再操作。"))
                            }
                            val context = call?.execution ?: ToolExecutionContext(Uuid.random().toString()) {}
                            check(!tool.needsApproval(args)) { collaborationStatus.approval }
                            tool.executeWithContext?.invoke(args, context) ?: tool.execute(args)
                        }
                        try {
                            running.await()
                        } finally {
                            withContext(NonCancellable) { running.cancelAndJoin() }
                        }
                    }
                    val previous = dao.getSteward(key)?.let { BoardAgyHost.decodeSaved(it.cliSession) }
                        ?.takeIf {
                            target.localBinding != null && it.hostKey == target.hostKey && it.access == tools.access &&
                                it.promptHash == BoardAgyHost.promptHash(instructions, it.serverName, exposed) &&
                                it.binding == target.binding("$owner:${turnSeq - 1}", it.acpSessionId)
                        }
                    val priorUsage = previous?.let {
                        target.cli.copy(lastPromptTokens = it.lastPromptTokens, lastPromptModel = it.lastPromptModel)
                    }
                    val historyEnabled = tools.route.settings.cliHistoryPrompt.enabled
                    fun noRoom(): Nothing = throw IncompleteAgyReply(
                        statusContext?.getString(me.rerere.rikkihub.R.string.cli_continuity_no_room) ?: collaborationStatus.agyLimit,
                    )
                    var checkpointHistory: List<CliPrompts.TranscriptEntry>? = null
                    val avoidCheckpoint = priorUsage != null && needsFreshAgySession(
                        priorUsage, prompts.map { it.messages },
                        work?.takeIf { it.resuming }?.delivery?.utf8Size() ?: 0L,
                        target.agent.maxMessageBytes ?: 190_000, lease.compactThreshold,
                    ) {
                        if (!historyEnabled || prompts.first().commandCandidate) 0L else {
                            val entries = historyForAgy(key, turnSeq, tools.policy, toolScope)
                            checkpointHistory = entries
                            entries.sumOf { it.body.utf8Size() }
                        }
                    }
                    if (avoidCheckpoint && !historyEnabled) noRoom()
                    val saved = previous.takeUnless { avoidCheckpoint }
                    val kept = lease.keptSteward(key, saved)
                    val session = kept ?: lease.open(
                        saved = saved?.acpSessionId,
                        // Names stay taken in a process even after their session closes, so a new session gets a new one.
                        serverName = saved?.serverName ?: "rikkihub-steward-${Uuid.random().toString().take(8)}",
                        system = instructions,
                        tools = exposed,
                    ) { id -> listOf(BoardAgyHost.brainGuestPath(id), BoardAgyHost.historyGuestPath(key)) }.also { opened ->
                        if (opened.opened is AcpOpenResult.Created) ContextJournal.invalidateCompanionMeter(key)
                        lease.keepSteward(key, opened)
                    }
                    val sessionId = session.opened.sessionId
                    val record = BoardAgyHost.SavedSession(
                        sessionId, session.promptHash, session.serverName, target.hostKey, tools.access,
                        target.binding("$owner:${prompts.last().replySeq}", sessionId),
                    )
                    val fresh = kept == null && session.opened is AcpOpenResult.Created
                    var protectedAt: String? = null
                    var retain = false
                    val saver = launch { finished.collect { (index, count) -> if (count > 0) saveRunning(index) } }
                    try {
                        val failedChoices = applyCliChoices(session.channel, target.cli.reset())
                        val problem = failedChoices.takeIf { it.isNotEmpty() }?.let { collaborationStatus.agyOptions(it.joinToString()) }
                        _modelWarnings.update { if (problem == null) it - key else it + (key to problem) }
                        if (problem != null) throw IncompleteAgyReply(problem)
                        tools.requireCurrent()
                        prompts.forEachIndexed { index, prompt ->
                            synchronized(lock) {
                                current = index
                                links = listOf(BuiltinToolIds.BOARD_DISPATCH, BuiltinToolIds.DISPATCH_SPECIALIST)
                                    .map { AcpLocalBridge.NATIVE_PREFIX + it }
                                    .filter { it in exposed }
                                    .associateWith { AgySpecialistCalls(session.serverName, it, prompt.replyId.toString()) }
                            }
                            session.bind(
                                exposed,
                                onPreToolUse = { id, args -> links.values.forEach { it.onHook(id, args) } },
                                nativeCall = { name, args -> links[name]?.bind(name, args) { update { it } } },
                            )
                            val messages = prompt.messages
                            val directMessage = messages.singleOrNull()?.takeIf { prompt.commandCandidate }
                            val command = directMessage?.let { message ->
                                val name = CliInput.slashName(message.toText())
                                val runtime = session.channel.awaitCommands()
                                name?.takeIf { runtime.commandsReady && runtime.commands.any { it.name == name } }
                            }
                            val text = if (command != null) {
                                val part = directMessage.parts.first() as UIMessagePart.Text
                                StewardRow.requestText(directMessage.copy(parts = listOf(part.copy(text = CliInput.arguments(part.text)))))
                            } else messages.joinToString("\n\n") { StewardRow.requestText(it) }
                            val delivery = work?.takeIf { it.resuming && index == prompts.lastIndex }
                            val core = listOfNotNull(command?.let { cliContextBlock("/$it") }, cliTextBlock(text))
                            val lookup = if (index == prompts.lastIndex && command == null) {
                                work?.assignmentLookup(available, tools.route.specialist?.acceptContext != false) { material ->
                                    cliPromptOverCap(target.agent, session.channel.systemAppend.orEmpty(), core + cliTextBlock(material)) == null
                                }
                            } else null
                            val required = if (lookup == null) core else core + cliTextBlock(lookup)
                            val before = session.channel.runtime.value
                            val threshold = session.channel.agent.compactThreshold(before.contextTokens)
                            val protect = !fresh && index == 0 && command == null && delivery == null && historyEnabled &&
                                priorUsage?.shouldProtectHistory(before.effectiveModelId, text.utf8Size(), threshold) == true
                            val earlier = if (index == 0 && (fresh || protect)) {
                                checkpointHistory ?: historyForAgy(key, turnSeq, tools.policy, toolScope)
                            } else emptyList()
                            val carried = if (historyEnabled && earlier.isNotEmpty()) {
                                val systemText = session.channel.systemAppend.orEmpty()
                                val room = delivery?.historyRoom(target.agent, systemText)
                                    ?: CliHistory.historyBudget(target.agent, systemText, required)
                                val file = BoardAgyHost.historyGuestPath(key)
                                val guide = "此前的协作记录保存在 `$file`，需要其他段落时可用 read_file 查阅。"
                                CliHistory.buildInlineHistory(
                                    earlier, maxBytes = if (protect) minOf(room, 4096) else room,
                                    fileGuide = guide, fileIndex = file,
                                )
                            } else null
                            val history = carried?.blockText?.takeIf { it.isNotBlank() }
                            if (fresh && carried != null && history == null && delivery == null) noRoom()
                            val images = messages.flatMap { it.parts.filterIsInstance<UIMessagePart.Image>() }
                            val incoming = delivery?.let { session.deliveryBlock(it, text, history) }
                            val blocks = when {
                                incoming != null -> mutableListOf(incoming)
                                history == null -> required.toMutableList()
                                protect -> required.toMutableList().apply {
                                    protectedAt = CliPrompts.hash(history)
                                    if (protectedAt != saved?.lastProtection && session.channel.agent.embeddedContext) {
                                        add(buildJsonObject {
                                            put("type", "resource")
                                            putJsonObject("resource") {
                                                put("uri", "rikkihub://history/companion/$key")
                                                put("mimeType", "text/plain")
                                                put("text", history)
                                            }
                                        })
                                    }
                                }
                                else -> required.toMutableList().apply { add(if (command == null) 0 else 1, cliContextBlock(history)) }
                            }
                            if (images.isNotEmpty()) {
                                check(session.channel.agent.imagePrompts) { collaborationStatus.agyImages }
                                val encoded = withContext(Dispatchers.IO) {
                                    cliPromptBlocks(
                                        UIMessage(role = MessageRole.USER, parts = images),
                                        images = true, allowedImageDirs = listOf(materials.directory(key)),
                                    )
                                }
                                check(encoded.count { it["type"] == JsonPrimitive("image") } == images.size) { collaborationStatus.imageRead }
                                blocks.addAll(encoded)
                            }
                            // The previous group may have consumed more than the preflight estimate.
                            val latest = if (index == 0) priorUsage.takeUnless { fresh }
                                else target.cli.copy(lastPromptTokens = session.channel.lastPromptUsed, lastPromptModel = null)
                            if (latest != null) {
                                val bytes = if (images.isEmpty()) cliPromptBytes(if (protect) required else blocks)
                                    else (target.agent.maxMessageBytes ?: 190_000).toLong()
                                if (bytes >= agyCheckpointBudget(before.effectiveModelId, threshold) &&
                                    latest.shouldProtectHistory(before.effectiveModelId, bytes, threshold)
                                ) noRoom()
                            }
                            val finalText = StringBuilder()
                            tools.requireCurrent()
                            val result = session.prompt(
                                blocks, directCommand = command, limitError = collaborationStatus.agyLimit,
                                onCancel = { synchronized(lock) { cancelledCalls = AcpParts.openToolIds(replies[index]) } },
                            ) { event ->
                                links.values.forEach { it.onCard(event) }
                                update { message ->
                                    val next = AcpParts.fold(message, event)
                                    // Tool updates replace an earlier card in place. Only text after the last
                                    // call or result can answer a synchronous request.
                                    when (event.str("sessionUpdate")) {
                                        "tool_call", "tool_call_update" -> if (next.parts !== message.parts) finalText.clear()
                                        "agent_message_chunk" -> event.obj("content")?.takeIf { it.str("type") == "text" }
                                            ?.str("text")?.let(finalText::append)
                                    }
                                    next
                                }
                            }
                            val runtime = session.channel.runtime.value
                            val currentModel = runtime.effectiveModelId ?: target.cli.modelId ?: target.cli.configValues["model"]
                            if (session.channel.compacted) protectedAt = null
                            val savedAfterTurn = JsonInstant.encodeToString(record.copy(
                                lastPromptTokens = session.channel.lastPromptUsed,
                                lastPromptModel = currentModel,
                                lastProtection = protectedAt,
                            ))
                            val historyStatus = when {
                                session.channel.compacted -> "compressed"
                                !fresh || earlier.isEmpty() -> null
                                !historyEnabled -> "disabled"
                                carried?.truncated == true || delivery?.historyOmitted == true -> "partial"
                                else -> "restored"
                            }
                            if (historyStatus != null) update { it.copy(cliHistoryStatus = historyStatus) }
                            ContextJournal.usage(conversationId, "companion", session.channel.lastPromptUsed,
                                runtime.contextTokens, currentModel, threshold = session.channel.agent.compactThreshold(runtime.contextTokens))
                            result.tokenUsage()?.let { usage ->
                                usageRecorder?.recordCliUsage(
                                    agentId = target.agent.id,
                                    agentName = target.agent.name,
                                    modelName = currentModel,
                                    conversationId = conversationId,
                                    usage = usage,
                                    source = UsageSource.BOARD,
                                    assistantId = assistantId,
                                )
                            }
                            if (result.stopReason == "cancelled") throw CancellationException(STOPPED_CALL)
                            work?.checkAgy(result)
                            if (result.parked) {
                                update { AcpParts.finishTools(it, "[${result.stopReason}]") }
                                check(index == prompts.lastIndex) { collaborationStatus.agyIncomplete }
                                withContext(NonCancellable) { saveTerminal(index, STATUS_WAITING, savedAfterTurn) }
                                retain = true
                                return@forEachIndexed
                            }
                            if (!tools.route.legacyBoard || prompt.commandCandidate) {
                                val snapshot = synchronized(lock) { replies[index] }
                                val tail = finalText.toString().stripMessageTitle().trim()
                                if (!completedAgyTurn(result, snapshot)) {
                                    if (!result.hasExplicitStopReason || result.stopReason != "end_turn") {
                                        throw IncompleteAgyReply(collaborationStatus.agyIncomplete)
                                    }
                                    if (index != prompts.lastIndex || prompt.intermediate || prompt.commandCandidate ||
                                        tail.isEmpty() || !snapshot.hasOnlyReadFailures(session.serverName, exposed, available)
                                    ) {
                                        val problem = if (snapshot.getTools().any { AcpParts.status(it) == "failed" }) {
                                            collaborationStatus.toolProblem
                                        } else collaborationStatus.agyIncomplete
                                        throw IncompleteAgyReply(problem)
                                    }
                                    tools.requireCurrent()
                                    answer = "[${collaborationStatus.partialReply}]\n$tail"
                                    update { AcpParts.finishTools(it, FAILED_CALL) }
                                    withContext(NonCancellable) { saveTerminal(index, STATUS_PARTIAL) }
                                    return@forEachIndexed
                                }
                                if (synchronous && index == prompts.lastIndex) {
                                    if (tail.isEmpty()) throw IncompleteAgyReply(collaborationStatus.noAnswer)
                                    work?.original(finalText.toString())
                                    answer = tail
                                }
                            }
                            update { AcpParts.finishTools(it, "[${result.stopReason}]") }
                            if (index == prompts.lastIndex) tools.finish()
                            val last = index == prompts.lastIndex
                            withContext(NonCancellable) { saveTerminal(index, STATUS_DONE, savedAfterTurn.takeIf { last }) }
                            retain = last
                        }
                    } finally {
                        saver.cancel()
                        // Calls that come late (after a stop) find no tools.
                        session.bind(emptyMap())
                        if (!retain) withContext(NonCancellable) { lease.dropSteward(key) }
                    }
                }
            }
            return answer ?: replies.last().toText().trim()
        } catch (e: CancellationException) {
            val timedOut = e is TimeoutCancellationException
            withContext(NonCancellable) {
                for (index in current until prompts.size) {
                    synchronized(lock) {
                        replies[index] = if (timedOut) AcpParts.finishTools(replies[index], FAILED_CALL)
                            else AcpParts.finishTools(replies[index], STOPPED_CALL, cancelledCalls = cancelledCalls.orEmpty())
                    }
                    saveTerminal(index, if (timedOut) STATUS_INTERRUPTED else STATUS_STOPPED)
                }
            }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "agy steward turn failed ($conversationId)", e)
            for (index in current until prompts.size) {
                synchronized(lock) {
                    replies[index] = withUnansweredTools(AcpParts.finishTools(replies[index], FAILED_CALL), FAILED_CALL).let {
                        if (index == current) it.copy(parts = it.parts + tools.failurePart(e)) else it
                    }
                }
                saveTerminal(index, STATUS_FAILED)
            }
            if (currentCoroutineContext()[WorkRun] != null) throw e
            if (synchronous) error((e as? IncompleteAgyReply)?.detail ?: collaborationStatus.agyIncomplete)
            return "Antigravity 本次求助未完成"
        } finally {
            val replySeqs = prompts.mapTo(HashSet()) { it.replySeq }
            _liveReplies.update { currentMap -> if (currentMap[key]?.first in replySeqs) currentMap - key else currentMap }
        }
    }

    private fun UIMessage.hasOnlyReadFailures(
        server: String,
        exposed: Map<String, BridgeTool>,
        available: List<Tool>,
    ): Boolean {
        var failed = false
        val terminal = hasTerminalAgyReply { tool ->
            when (AcpParts.status(tool)) {
                "failed" -> failed = true
                "completed" -> Unit
                else -> return@hasTerminalAgyReply false
            }
            when (tool.toolName.removePrefix(AcpParts.TOOL_PREFIX)) {
                "read_file" -> true
                "list_resources", "read_resource", "call_mcp_tool" -> {
                    val input = tool.inputAsJson() as? JsonObject ?: return@hasTerminalAgyReply false
                    if (input.str("ServerName") != server) return@hasTerminalAgyReply false
                    if (tool.toolName != "acp_call_mcp_tool") return@hasTerminalAgyReply true
                    val entry = exposed[input.str("ToolName")] as? BridgeTool.Native ?: return@hasTerminalAgyReply false
                    if ((entry.rawName == "tool_info" || entry.rawName == "read_result") &&
                        input.str("ToolName") == AcpLocalBridge.NATIVE_PREFIX + entry.rawName &&
                        available.none { it.name == entry.rawName }
                    ) return@hasTerminalAgyReply true
                    val actual = available.singleOrNull { it.name == entry.rawName } ?: return@hasTerminalAgyReply false
                    when (actual.workspaceIdentity?.stableId ?: entry.rawName) {
                        BuiltinToolIds.WORKSPACE_READ_FILE, BuiltinToolIds.BOOK_READ, BuiltinToolIds.BOOK_CONTENTS,
                        BuiltinToolIds.BOOK_SEARCH, BuiltinToolIds.MEMORY_READ, BuiltinToolIds.MEMORY_LIST -> true
                        else -> false
                    }
                }
                else -> false
            }
        }
        return terminal && failed
    }

    /**
     * For a new `agy` session of a steward with history: writes the active history before [turnSeq] (respecting the latest
     * checkpoint so cleared content is not leaked back) to the file the session may read.
     */
    private suspend fun historyForAgy(
        conversationId: String,
        turnSeq: Long,
        policy: ContextPolicy,
        toolScope: String,
    ): List<CliPrompts.TranscriptEntry> {
        val allBefore = projectRows(dao.getMessages(conversationId).filter { it.seq < turnSeq }, policy)
        val checkpoint = allBefore.lastOrNull { it.kind == KIND_CHECKPOINT }
        val kept = if (checkpoint == null) allBefore else allBefore.filter { it.kind != KIND_CHECKPOINT && it.seq >= (checkpoint.cutSeq ?: 0L) }
        val summary = checkpoint?.let { decode(it.message) }?.takeUnless { it.isClearContextCheckpoint }
        val entries = mutableListOf<CliPrompts.TranscriptEntry>()
        val body = buildString {
            if (summary != null && summary.toText().isNotBlank()) {
                val text = summary.toText().trim()
                entries += CliPrompts.TranscriptEntry(1, "Earlier conversation summary", summary.createdAt, text)
                appendLine("## 此前历史摘要")
                appendLine(text)
                appendLine()
            }
            append(renderHistory(kept, checkpoint?.seq, entries, toolScope))
        }.trim()
        withContext(Dispatchers.IO) {
            val target = checkNotNull(agyHost).historyFile(conversationId)
            val temp = Files.createTempFile(target.toPath().parent, "history-", ".tmp")
            try {
                Files.write(temp, body.toByteArray())
                Files.move(temp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
        if (body.isNotBlank()) currentCoroutineContext()[ContextRun]?.add(
            "history", "协作历史文件", body, "AGY · read_file",
        )
        return entries
    }

    private fun historyMessage(row: BoardStewardMessageEntity, checkpointSeq: Long?, policy: ContextPolicy? = null): UIMessage? {
        val original = decode(row.message) ?: return null
        val message = if (policy == null || original.isClearContextCheckpoint) original
            else original.projectTemporary(policy)?.projectTools(policy) ?: return null
        if (row.kind != KIND_STEWARD) return message
        return message.historyTools(beforeCheckpoint = checkpointSeq != null && row.seq < checkpointSeq)
    }

    private fun previousReply(row: BoardStewardMessageEntity, checkpointSeq: Long?): UIMessage? {
        val message = historyMessage(row, checkpointSeq) ?: return null
        val outcome = when (row.status) {
            STATUS_PARTIAL -> "已回复，部分读取失败。"
            STATUS_STOPPED -> "用户或调用方已停止这轮处理。"
            STATUS_FAILED -> "这轮处理失败。"
            STATUS_INTERRUPTED -> "这轮处理被中断。"
            else -> null
        }
        val parts = message.parts.filterNot {
            it is UIMessagePart.Text && (it.metadata?.get("steward_error") == JsonPrimitive(true) ||
                it.text.isEmpty() && it.metadata?.containsKey(COMPANION_NAME_KEY) == true)
        }
        if (outcome == null) return message.copy(parts = parts)
        val notice = UIMessagePart.Text("[协作记录] $outcome 已经执行的操作可能保留，请先核对结果。")
        return message.copy(parts = parts + notice)
    }

    /** The steward's history as plain text, for a new `agy` session to read. */
    internal fun renderHistory(
        rows: List<BoardStewardMessageEntity>,
        checkpointSeq: Long? = null,
        entries: MutableList<CliPrompts.TranscriptEntry>? = null,
        toolScope: String? = null,
    ): String = buildString {
        rows.forEach { row ->
            val assistant = row.kind == KIND_STEWARD
            val message = (if (assistant) previousReply(row, checkpointSeq) else historyMessage(row, checkpointSeq))
                ?.takeIf { it.parts.isNotEmpty() } ?: return@forEach
            appendLine("## 第 ${row.seq} 条 · ${if (assistant) "你" else "收到"}")
            val start = length
            if (assistant) {
                for (part in message.parts) {
                    when (part) {
                        is UIMessagePart.Text -> appendLine(part.text)
                        is UIMessagePart.Tool -> {
                            if (toolScope != null && message.cliToolScope != toolScope) {
                                appendLine(AgySummary.toolOutcome(part).text)
                                continue
                            }
                            val name = if (AcpParts.isAcpTool(part)) AcpParts.titleOf(part) else part.toolName
                            appendLine("[调用 $name] ${part.input}")
                            appendLine("[结果] ${part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }}")
                        }
                        else -> Unit
                    }
                }
            } else {
                appendLine(StewardRow.requestText(message, historical = true))
            }
            if (entries != null && length > start) {
                entries += CliPrompts.TranscriptEntry(
                    entries.size + 1, if (assistant) "Assistant" else "User", message.createdAt, substring(start, length - 1),
                )
            }
            appendLine()
        }
    }

    /** One turn's tools; letters get ids from the turn and the call's order, so a turn that runs again overwrites them. */
    private inner class Tools(
        val route: CompanionRoute,
        private val turnSeq: Long,
        private val turnWithdrawn: AtomicBoolean,
        private val agyTarget: BoardAgyHost.Target?,
        private val overrides: Map<String, ToolOverride>,
        private val texts: PromptTexts,
        private val draft: BoardWorker.FusionDraft? = null,
        private val direct: Boolean = false,
        private val manualBoard: Boolean = false,
        private val canReview: Boolean = false,
    ) {
        val policy = ContextJournal.policy(route.conversation.id, "companion")
        private val key = route.key
        private val dispatching = Mutex()
        private val sending = Mutex()
        private val pending = mutableListOf<BoardStewardMailEntity>()
        private val slots = Semaphore(route.settings.toolExecution.specialistDispatchLimit())
        private var extraTools: List<Tool> = emptyList()
        private var directoryAccess: String? = null
        val access: String? get() {
            if (policy.excluded.isEmpty() && policy.invalidated.isEmpty() && policy.corrections.isEmpty() &&
                policy.temporary.isEmpty() && policy.disabledTools.isEmpty()
            ) return directoryAccess
            val projection = JsonInstant.encodeToString(ContextPolicy.serializer(), policy.copy(compressionHint = null))
            return "${directoryAccess.orEmpty()}:${UUID.nameUUIDFromBytes(projection.toByteArray())}"
        }
        private var finished = false
        private var closedDraft = false
        private var boardEvent: String? = null
        private val findings = mutableListOf<CompanionReport.Finding>()

        suspend fun isCurrent(): Boolean = !turnWithdrawn.get() &&
            currentRoute(route.conversation.id)?.isContinuationOf(route) == true

        suspend fun requireCurrent() {
            currentCoroutineContext().ensureActive()
            check(isCurrent()) { collaborationStatus.accessChanged }
        }

        private suspend fun <T> assign(name: String, board: Boolean, block: suspend () -> T): T {
            fun update(transform: (CompanionActivity) -> CompanionActivity) {
                _activity.update { states -> states[key]?.let { states + (key to transform(it)) } ?: states }
            }
            update { it.copy(queued = it.queued + 1) }
            var started = false
            return try {
                suspend fun run() = slots.withPermit {
                    requireCurrent()
                    started = true
                    update { it.copy(active = it.active + name, queued = it.queued - 1) }
                    block()
                }
                if (board) dispatching.withLock { run() } else run()
            } finally {
                update { if (started) it.copy(active = it.active - name) else it.copy(queued = it.queued - 1) }
            }
        }

        suspend fun <T> withAccess(model: Model?, preview: Boolean = false, block: suspend () -> T): T {
            val runtime = chatTools?.specialists
            if (runtime == null || route.legacyBoard) return block()
            val directory = if (route.mode == CollaborationMode.TRINE || route.config.companionSubagents) {
                runtime.directory(
                    route, model, agyTarget, dispatch = true,
                    boardDispatch = dispatch.takeIf {
                        route.board?.locked == false && route.maintenanceAllowed && it.name !in policy.disabledTools
                    },
                    onBoardCommitted = ::advanceBoard,
                    currentBoardPath = { checkNotNull(currentRoute(route.conversation.id)).path.map { it.id } },
                    stillCurrent = ::isCurrent,
                )
            } else null
            directoryAccess = "${route.channelIdentity}:${directory?.channelIdentity.orEmpty()}"
            if (!preview) setDirectoryProblems(route.key, directory?.unavailable.orEmpty())
            return runtime.withCompanionTools(route, ::isCurrent) { tools ->
                val dispatchTool = directory?.tool?.let { tool ->
                    tool.copy(
                        executeWithContext = { args, context ->
                            val key = args.stringArg("specialist")
                            val name = route.presets.firstOrNull { it.key == key }?.name ?: key
                            if (route.maintainer?.key == key) {
                                tool.executeWithContext?.invoke(args, context) ?: tool.execute(args)
                            } else assign(name, board = key in directory.boardRoles) {
                                tool.executeWithContext?.invoke(args, context) ?: tool.execute(args)
                            }
                        },
                    )
                }
                val communication = if (preview || currentCoroutineContext()[WorkRun] != null) {
                    WorkRun.communication(route.config, "companion",
                        child = currentCoroutineContext()[WorkRun]?.task?.parentId != null,
                        mayAssign = dispatchTool != null || route.board != null,
                        overrides = overrides, texts = texts)
                } else emptyList()
                extraTools = tools + listOfNotNull(dispatchTool) + communication
                block()
            }
        }

        fun available(): List<Tool> = if (!route.usesAgy && route.apiModel?.let(::isToolCapableChatModel) == false) emptyList() else buildList {
            if ((route.config.mainAware || route.legacyBoard) && (!route.usesAgy || !direct)) add(messageMain)
            if (!route.legacyBoard && (!route.usesAgy || canReview)) add(publishReport)
            if (route.mode == CollaborationMode.TRINE && route.board != null && route.maintenanceAllowed &&
                (route.dispatchEnabled || manualBoard) && (!route.board.locked || route.legacyBoard)
            ) add(dispatch)
            draft?.let { addAll(it.tools) }
            addAll(extraTools)
        }.distinctBy { it.name }.filterNot { it.name in policy.disabledTools }

        fun bridge(
            available: List<Tool>,
            invoke: suspend (Tool, JsonObject) -> List<UIMessagePart>,
        ): Map<String, BridgeTool> {
            val exposed = AcpLocalBridge.buildExposedTools(nativeTools = available.map { tool ->
                BridgeTool.Native(
                    rawName = if (tool === dispatch) BuiltinToolIds.BOARD_DISPATCH else tool.name,
                    description = tool.description,
                    inputSchema = tool.parameters(),
                    needsApproval = false,
                    execute = { args -> invoke(tool, args) },
                )
            })
            return if (route.legacyBoard) exposed else AcpLocalBridge.withManagedTools(exposed, policy.disabledTools)
        }

        fun failurePart(e: Exception): UIMessagePart.Text = when {
            e is IncompleteAgyReply -> UIMessagePart.Text(e.detail, ERROR_METADATA)
            draft != null -> UIMessagePart.Text(collaborationStatus.replyFailed, ERROR_METADATA)
            else -> errorPart(e)
        }

        fun publicReply(reply: UIMessage): UIMessage {
            if (route.specialist == null) return reply
            val parts = if (draft == null) reply.parts else buildList {
                reply.parts.filterIsInstance<UIMessagePart.Text>().forEach { part ->
                    add(UIMessagePart.Text(part.text, part.metadata?.takeIf { it == ERROR_METADATA }))
                }
                boardEvent?.let { add(UIMessagePart.Text(it)) }
            }
            return reply.copy(
                parts = parts,
                annotations = if (draft == null) reply.annotations else emptyList(),
            ).withCompanionName(route)
        }

        suspend fun finish() {
            requireCurrent()
            if (draft != null) {
                closedDraft = true
                val result = draft.finish(success = true)
                when (result.status) {
                    BoardWorker.WorkerResult.Status.COMMITTED -> {
                        boardEvent = collaborationStatus.boardOk(result.opCount)
                        advanceBoard(result)
                    }
                    BoardWorker.WorkerResult.Status.NO_CHANGE -> Unit
                    else -> error(result.error ?: collaborationStatus.boardNotSaved)
                }
            }
            sending.withLock {
                requireCurrent()
                finished = true
            }
        }

        suspend fun abort() {
            if (!finished && !closedDraft && draft != null) {
                closedDraft = true
                draft.discard()
            }
        }

        private suspend fun advanceBoard(result: BoardWorker.WorkerResult) {
            dao.getSteward(key)?.takeIf { it.fedBoardId == route.board?.id && it.fedRevisionId == result.baseRevisionId }
                ?.let { dao.upsertSteward(it.copy(fedRevisionId = result.revisionIds.first(), updatedAt = System.currentTimeMillis())) }
        }

        val publishReport = Tool(
            name = BuiltinToolIds.PUBLISH_REPORT,
            description = BuiltinToolCatalog.require(BuiltinToolIds.PUBLISH_REPORT).defaultDescription,
            parameters = {
                InputSchema.Obj(properties = buildJsonObject {
                    putJsonObject("severity") {
                        put("type", "string")
                        put("enum", JsonArray(CompanionReport.Severity.entries.map { JsonPrimitive(it.name) }))
                        put("description", "INFO 表示完成或无误，SUGGESTION 表示建议，CRITICAL 仅用于有据可查的严重问题")
                    }
                    putJsonObject("summary") { put("type", "string"); put("description", "一句话说明结论，最多 160 字") }
                    putJsonObject("detail") { put("type", "string"); put("description", "依据与修订建议，最多 1600 字。请勿泄露私有资料。") }
                }, required = listOf("severity", "summary"))
            },
            execute = { args ->
                val severity = CompanionReport.Severity.entries.firstOrNull { it.name == args.stringArg("severity").uppercase() }
                val summary = args.stringArg("summary")
                val detail = args.stringArg("detail")
                val text = sending.withLock {
                    requireCurrent()
                    when {
                        finished || !canReview -> "当前没有可审阅的回复"
                        severity == null -> "请指定 INFO、SUGGESTION 或 CRITICAL"
                        summary.isBlank() || summary.length > 160 || detail.length > 1600 -> "请提供简洁的结论，摘要最多 160 字，详情最多 1600 字"
                        findings.size >= 12 -> "本轮已收到 12 条意见，请结束本轮"
                        else -> {
                            val finding = CompanionReport.Finding(severity, summary, detail)
                            if (finding !in findings) findings += finding
                            "已记录，本轮完成后展示给用户。"
                        }
                    }
                }
                listOf(UIMessagePart.Text(text))
            },
        ).withBuiltinConcurrency(settingsStore.settingsFlow.value.toolExecution)
            .applyBuiltinOverride(overrides, texts = texts)

        suspend fun save(row: BoardStewardMessageEntity, original: UIMessage, cliSession: String? = null) {
            if (row.status != STATUS_DONE || !finished) {
                dao.settleReply(row, cliSession = cliSession)
                return
            }
            val report = if (!canReview || route.legacyBoard) null else report(row, original)?.let { queueAutomaticReference(it) }
            dao.settleReply(
                row.copy(report = report?.let { JsonInstant.encodeToString(CompanionReport.serializer(), it) }),
                completeTurn = true, mail = if (route.legacyBoard) emptyList() else pending, cliSession = cliSession,
            )
        }

        private suspend fun queueAutomaticReference(report: CompanionReport): CompanionReport {
            if (!route.config.mainAware) return report
            val actionable = report.findings.indices.filterTo(mutableSetOf()) {
                val item = report.findings[it]
                item.usable && item.severity != CompanionReport.Severity.INFO
            }
            if (actionable.isEmpty()) return report
            val texts = reportLetters(report.entries(actionable))
            val complete = texts.joinToString("\n")
            if (pending.any { it.text == complete }) return report
            pending += report.mail(route, texts)
            return report
        }

        private fun report(row: BoardStewardMessageEntity, original: UIMessage): CompanionReport? {
            val items = findings.toMutableList()
            for (part in original.parts.filterIsInstance<UIMessagePart.Tool>()) {
                val run = part.metadataAs<SubagentMetadata>() ?: continue
                val log = run.logPath?.takeIf { it.startsWith("/${FileFolders.SUBAGENT_RUNS}/") } ?: continue
                val status = when (run.status) {
                    null -> continue
                    "running" -> "interrupted"
                    else -> run.status
                }
                val summary = run.summary?.trim().orEmpty()
                if (items.none { it.logPath == log }) {
                    val title = run.title?.takeIf { it.isNotBlank() } ?: run.presetName ?: summary.take(80)
                    items += CompanionReport.Finding(
                        CompanionReport.Severity.INFO, title,
                        if (status == "ok") summary.take(1600) else "", run.presetName, log, status,
                    )
                }
            }
            boardEvent?.let { items += CompanionReport.Finding(CompanionReport.Severity.INFO, it) }
            if (items.isEmpty()) return null
            return CompanionReport(
                id = "$key:$turnSeq:review", replySeq = row.seq,
                anchor = route.path.last().id, branch = route.pathFingerprint,
                mode = route.mode, specialistName = route.specialist?.name,
                findings = items, createdAt = System.currentTimeMillis(), target = route.encodeDestination(),
            )
        }

        val messageMain = Tool(
            name = BuiltinToolIds.BOARD_MESSAGE_MAIN,
            description = BuiltinToolCatalog.require(BuiltinToolIds.BOARD_MESSAGE_MAIN).defaultDescription,
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("message") {
                            put("type", "string")
                            put("description", "信的内容，用平常的话写")
                        }
                    },
                    required = listOf("message"),
                )
            },
            execute = { args ->
                val message = args.stringArg("message")
                val text = sending.withLock {
                    requireCurrent()
                    when {
                        finished -> "本轮已结束"
                        message.isEmpty() -> "缺少 message"
                        direct -> "这批资料仅交给你，不能转给主会话"
                        !route.config.mainAware -> "主会话目前未接收协作消息"
                        else -> {
                            val letter = BoardStewardMailEntity(
                                id = "$key:$turnSeq:${pending.size}",
                                conversationId = key,
                                boardId = route.board?.id.orEmpty(),
                                text = message,
                                createdAt = System.currentTimeMillis(),
                                sender = route.mode.name,
                                target = if (route.legacyBoard) null else route.encodeDestination(),
                            )
                            pending += letter
                            if (route.legacyBoard) dao.upsertMail(letter)
                            if (route.legacyBoard) "已记下，会随用户的下一条消息交给主会话。"
                            else "已记下。本轮成功结束后，信件会随用户的下一条消息交给主会话。"
                        }
                    }
                }
                listOf(UIMessagePart.Text(text))
            },
        ).applyBuiltinOverride(overrides, texts = texts)

        val dispatch = Tool(
            name = BuiltinToolIds.BOARD_DISPATCH,
            description = BuiltinToolCatalog.require(BuiltinToolIds.BOARD_DISPATCH).defaultDescription,
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("task") {
                            put("type", "string")
                            put("description", "要维护会话做什么")
                        }
                        putJsonObject("excerpts") {
                            put("type", "string")
                            put("description", "维护会话需要的主会话原文片段，原样摘录")
                        }
                        putJsonObject("summary") {
                            put("type", "string")
                            put("description", "维护会话需要知道的前情总结")
                        }
                    },
                    required = listOf("task"),
                )
            },
            execute = { error("board_dispatch runs with its context") },
            executeWithContext = { args, context ->
                val segment = currentCoroutineContext()[WorkRun]
                val label = route.maintainer?.name ?: DISPATCH_TITLE
                if (segment != null && segment.task.role != "board") {
                    requireCurrent()
                    segment.dispatch("board", label, BuiltinToolIds.BOARD_DISPATCH, args as JsonObject, context, route.identity)
                } else assign(label, board = true) { listOf(UIMessagePart.Text(runDispatch(args, context))) }
            },
            concurrency = if (route.legacyBoard) ToolConcurrency.Exclusive else ToolConcurrency.Parallel,
        ).applyBuiltinOverride(overrides, texts = texts)

        suspend fun runDispatch(args: JsonElement, context: ToolExecutionContext): String {
            if (!route.dispatchEnabled && !manualBoard) return collaborationStatus.accessChanged
            val task = args.stringArg("task")
            val excerpts = args.stringArg("excerpts")
            val summary = args.stringArg("summary")
            if (task.isEmpty()) return "缺少 task"
            val text = buildString {
                append(task)
                if (excerpts.isNotEmpty()) append("\n\n<excerpts>\n$excerpts\n</excerpts>")
                if (summary.isNotEmpty()) append("\n\n<summary>\n$summary\n</summary>")
            }
            requireCurrent()
            val boardId = route.board?.id ?: return "这个会话现在没有看板"
            if (route.board.locked) return "看板已锁定，不能派活"
            val maintainer = route.maintainer
            val unified = !route.legacyBoard && maintainer != null && args.stringArg("specialist") == maintainer.key
            val previous = args.stringArg("resume_run_id").takeIf { unified && it.isNotBlank() }
            val run = if (!route.legacyBoard && maintainer != null && statusContext != null) {
                SpecialistRun(
                    statusContext, route, "board:${route.identity}:$boardId:${route.board.settings}:${agyTarget?.hostKey}",
                    setOf(SpecialistCapability.BOARD), previous, ::requireCurrent,
                )
            } else null
            if (previous != null && run?.loadHistory() != true) {
                return "无法续接，请选用同一分支、看板与专家最近一次已完成的 run_id，或发起新任务。"
            }
            val runId = run?.runId ?: Uuid.random().toString()
            val logPath = "/${FileFolders.SUBAGENT_RUNS}/$runId.json"
            val request = SubagentArgs(prompt = text, description = DISPATCH_TITLE, context = null)
            val assignment = if (previous != null) checkNotNull(run).prompt(request) else text
            val startedAt = System.currentTimeMillis()
            fun runResult(status: String, summary: String, steps: Int, error: String? = null) = SubagentRunResult(
                status = status,
                summary = summary,
                toolsUsed = emptyList(),
                editedPaths = emptyList(),
                truncated = false,
                logPath = logPath,
                stepCount = steps,
                title = DISPATCH_TITLE,
                error = error,
                elapsedMs = System.currentTimeMillis() - startedAt,
                startedAtEpochMs = startedAt,
                completedAtEpochMs = if (status == "running") null else System.currentTimeMillis(),
                presetId = maintainer?.id,
                presetKey = maintainer?.key,
                presetName = maintainer?.name,
                presetRevision = maintainer?.executionRevision,
                runId = runId,
                resumedFromRunId = previous,
                capabilities = setOf(SpecialistCapability.BOARD),
            )
            context.publishMetadata(runResult("running", "", 0).toSubagentMetadata().toMetadata().withRunId(runId))
            val result = worker.run(boardJob(route, assignment, agyTarget, turnWithdrawn, runId))
            if (result.status == BoardWorker.WorkerResult.Status.COMMITTED) {
                advanceBoard(result)
            }
            val reportText = dispatchReport(result)
            val finished = runResult(
                status = when (result.status) {
                    BoardWorker.WorkerResult.Status.COMMITTED, BoardWorker.WorkerResult.Status.NO_CHANGE -> "ok"
                    BoardWorker.WorkerResult.Status.CANCELLED -> "cancelled"
                    else -> "error"
                },
                summary = reportText,
                steps = result.messages.count { it.role == MessageRole.ASSISTANT },
                error = result.error,
            )
            withContext(Dispatchers.IO) {
                runCatching {
                    val content = writeSubagentLogFile(
                        File(filesDir, FileFolders.SUBAGENT_RUNS), runId, request, result.messages, finished,
                    )
                    if (finished.status == "ok") run?.remember(content)
                }.onFailure { Log.w(TAG, "write dispatch log failed", it) }
            }
            context.publishMetadata(finished.toSubagentMetadata().toMetadata().withRunId(runId))
            return if (unified) encodeSubagentResult(finished).toString() else reportText
        }
    }

    /**
     * Letters waiting for [conversation]'s next user message: only those about its current board, and none
     * a message on its path already carries (saved there but not marked before the app was killed). Letters about
     * another board are discarded. Null when there is nothing to send or the main chat does not know the board.
     */
    suspend fun lettersFor(conversation: Conversation, dryRun: Boolean = false): StewardLetters? {
        val key = conversation.id.toString()
        val route = route(conversation) ?: return null
        if (!route.config.mainAware || route.mode == CollaborationMode.SOLO) return null
        val boardId = route.board?.id.orEmpty()
        val pending = dao.getUndeliveredMail(key)
        if (pending.isEmpty()) return null
        val accepted = route.acceptedDestinations(pending.mapNotNullTo(hashSetOf()) { it.target })
        val (current, stale) = pending.partition { it.boardId == boardId && (it.target == null || it.target in accepted) }
        if (!dryRun && stale.isNotEmpty()) dao.markMailDelivered(stale.map { it.id }, BoardStewardMailEntity.DISCARDED)
        val carried = conversation.currentMessages.flatMap { message ->
            StewardRecord.of(message)?.letters.orEmpty().map { it.id to message.id.toString() }
        }.toMap()
        if (!dryRun) {
            current.filter { it.id in carried }.groupBy { carried.getValue(it.id) }.forEach { (messageId, letters) ->
                dao.markMailDelivered(letters.map { it.id }, messageId)
            }
        }
        return current.filter { it.id !in carried }.takeIf { it.isNotEmpty() }
            ?.let { letters -> StewardLetters(letters.map { StewardLetters.Letter(it.id, it.text, it.sender) }) }
    }

    fun observeReports(conversationId: Uuid): Flow<List<CompanionReport>> =
        dao.observeReports(conversationId.toString()).distinctUntilChanged().map { rows ->
            rows.mapNotNull { json ->
                runCatching { JsonInstant.decodeFromString(CompanionReport.serializer(), json) }.getOrNull()
                    ?.takeIf { it.findings.isNotEmpty() && it.id.startsWith("$conversationId:") }
            }
        }

    internal suspend fun reports(id: Uuid): List<CompanionReport> = observeReports(id).first()

    internal suspend fun historyPage(id: Uuid, before: Long, limit: Int) =
        dao.historyPage(id.toString(), before, limit)

    internal suspend fun historyOriginal(id: Uuid, seq: Long, messageId: String): String? = withContext(Dispatchers.Default) {
        // CLI turns can interleave each continuation with a feed and a reply. The next unmarked
        // request, even from the same sender in the same turn, starts another original.
        val rows = dao.requestsInTurn(id.toString(), seq)
        val selected = rows.indexOfFirst { it.seq == seq }
        if (selected < 0) return@withContext null
        val requests = rows.map { decode(it.message) }
        val request = requests[selected]?.takeIf { it.id.toString() == messageId } ?: return@withContext null
        val source = requestSource(request)
        var start = selected
        while (continuedRequest(checkNotNull(requests[start]))) {
            if (start == 0 || requests[start - 1]?.let(::requestSource) != source) return@withContext null
            start--
        }
        var end = selected + 1
        while (end < requests.size) {
            val next = requests[end] ?: break
            if (!continuedRequest(next) || requestSource(next) != source) break
            end++
        }
        requests.subList(start, end).joinToString("") { part ->
            checkNotNull(part).parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        }
    }

    internal suspend fun materialImage(id: Uuid, seq: Long, index: Int): UIMessagePart.Image? {
        val row = dao.messagesBefore(id.toString(), seq + 1, 1).singleOrNull {
            it.seq == seq && it.kind == KIND_USER
        } ?: return null
        return decode(row.message)?.parts?.filterIsInstance<UIMessagePart.Image>()?.getOrNull(index)
    }

    internal suspend fun findReport(id: Uuid, reportId: String): CompanionReport? =
        reports(id).firstOrNull { it.id == reportId }

    suspend fun dismissReport(id: Uuid, reportId: String) {
        val report = findReport(id, reportId) ?: return
        dao.dismissReport(id.toString(), reportId, report.replySeq)
    }

    private fun reportLetters(entries: List<String>): List<String> = buildList {
        val text = StringBuilder()
        for (entry in entries) {
            if (text.isNotEmpty() && text.length + 1 + entry.length > StewardFeed.CHUNK_BYTES) {
                add(text.toString())
                text.clear()
            }
            if (text.isNotEmpty()) text.append('\n')
            text.append(entry)
        }
        if (text.isNotEmpty()) add(text.toString())
    }

    private fun CompanionReport.mail(
        route: CompanionRoute,
        texts: List<String>,
        selection: Uuid? = null,
    ): List<BoardStewardMailEntity> {
        val timestamp = if (selection == null) createdAt else System.currentTimeMillis()
        val batch = when {
            selection != null -> "$id:$selection"
            texts.size > 1 -> "$id:auto"
            else -> id
        }
        return texts.mapIndexed { index, text ->
            BoardStewardMailEntity(
                id = if (texts.size == 1) batch else "$batch:${index.toString().padStart(4, '0')}",
                conversationId = route.key, boardId = route.board?.id.orEmpty(),
                text = text, createdAt = timestamp, sender = mode.name, target = target,
            )
        }
    }

    suspend fun referenceReport(id: Uuid, reportId: String, selected: Set<Int>? = null): ReferenceResult {
        val lane = laneOf(id)
        return lane.opLock.withLock {
            val route = currentRoute(id) ?: return@withLock ReferenceResult.UNAVAILABLE
            val report = findReport(id, reportId) ?: return@withLock ReferenceResult.UNAVAILABLE
            if (route.mode == CollaborationMode.SOLO || !route.config.mainAware || !route.acceptsDestination(report.target) ||
                selected?.any { report.findings.getOrNull(it)?.usable != true } == true
            ) {
                return@withLock ReferenceResult.UNAVAILABLE
            }
            val texts = reportLetters(report.entries(selected))
            if (texts.isEmpty()) return@withLock ReferenceResult.UNAVAILABLE
            dao.queueReport(report.id, report.replySeq, report.mail(route, texts, Uuid.random()), Int.MAX_VALUE)
        }
    }

    /** Whether the steward's last feed of [conversationId] reached [messageId]. */
    suspend fun hasFed(conversationId: Uuid, messageId: Uuid): Boolean {
        val fed = dao.getSteward(conversationId.toString())?.let { decodeFedPath(it.fedPath) } ?: return false
        return fed.any { it.id == messageId.toString() }
    }

    /**
     * Whether [steward]'s cursor already covers [replyPath] on [boardId] with matching ids and fingerprints.
     */
    fun isReplyUpToDate(steward: BoardStewardEntity?, boardId: String, replyPath: List<UIMessage>): Boolean {
        if (steward == null || !steward.turnComplete || steward.fedBoardId != boardId) return false
        return StewardFeed.isPathFed(decodeFedPath(steward.fedPath), replyPath)
    }

    /** Invalidates any persisted or kept `agy` steward session when Room history diverges (API turn, compress, clear, revoke). */
    private suspend fun invalidateAgySessionLocked(key: String) {
        val existing = dao.getSteward(key)
        if (existing != null && existing.cliSession.isNotBlank()) {
            dao.upsertSteward(existing.copy(cliSession = "", updatedAt = System.currentTimeMillis()))
        }
        dropAgySession(key)
    }

    private suspend fun dropAgySession(key: String) {
        ContextJournal.invalidateCompanionMeter(key)
        agyHost?.dropSteward(key)
    }

    /**
     * Packs steward rows into an in-memory [Conversation] with `CHECKPOINT` rows placed at their logical `cutSeq`
     * position, so `compressionRange`, `autoKeepRecent`, `contextUsage`, `listContextRecords`, and
     * `canClearContext` work identically to main chat. Uses each row's persisted `UIMessage.id` as its `MessageNode.id`
     * so deleting a checkpoint can never make an old node id alias a newly inserted row.
     */
    fun toVirtualConversation(
        conversationId: Uuid,
        assistantId: Uuid,
        rows: List<BoardStewardMessageEntity>,
    ): Pair<Conversation, Map<Uuid, Long>> {
        val nodeToSeq = HashMap<Uuid, Long>(rows.size)
        val nodes = historyNodes(rows) { row, message -> nodeToSeq[message.id] = row.seq }
        return Conversation(id = conversationId, assistantId = assistantId, messageNodes = nodes) to nodeToSeq
    }

    /** Convenience overload returning only the virtual [Conversation] for UI sheets and context bar. */
    fun virtualConversation(conversationId: Uuid, assistantId: Uuid, rows: List<BoardStewardMessageEntity>): Conversation =
        Conversation(id = conversationId, assistantId = assistantId, messageNodes = historyNodes(rows))

    private suspend fun maybeAutoCompressApiSteward(
        conversationId: Uuid,
        conversation: Conversation,
        assistant: Assistant,
        stewardAssistant: Assistant,
        apiModel: Model,
        appSettings: Settings,
        system: String,
        stewardTools: List<Tool>,
        replySeq: Long,
        claimedUserRows: List<BoardStewardMessageEntity>,
    ) {
        val config = appSettings.compression.resolvedFor(conversation.compression)
        if (config.mode != AutoCompressMode.AUTO) return
        val budget = compressionInputBudget(apiModel, assistant.maxTokens) ?: return
        val key = conversationId.toString()
        val rowsBeforeReply = projectRows(dao.getMessages(key).filter { it.seq != replySeq }, ContextJournal.policy(conversationId, "companion"))
        val (originalBefore, nodeToSeq) = toVirtualConversation(conversationId, assistant.id, rowsBeforeReply)
        val virtualBefore = originalBefore.withoutProjectHistory()
        val assembledTokens = assemble(rowsBeforeReply).sumOf { it.estimatedTokens() }
        val systemTokens = TokenCounter.count(system) + 4
        val toolTokens = stewardTools.sumOf { estimateToolTokens(it, apiModel, emptyList()) }
        val estimatedTotal = systemTokens + toolTokens + assembledTokens
        // Only trust server-reported prior usage if no checkpoint sits after it and the same model produced it.
        val priorTotal = run {
            val activeNodes = virtualBefore.messageNodes.let { nodes ->
                val cp = nodes.indexOfLast { it.currentMessage.isContextCheckpoint }
                if (cp < 0) nodes else nodes.drop(cp + 1)
            }
            val lastApiReply = activeNodes.lastOrNull { it.currentMessage.role == MessageRole.ASSISTANT }?.currentMessage
            val reported = lastApiReply?.takeIf { it.modelId == apiModel.id }?.contextTokens()?.takeIf { it > 0 }
            val claimedTokens = claimedUserRows.sumOf { decode(it.message)?.estimatedTokens() ?: 0 }
            reported?.let { it + claimedTokens }
        }
        val totalTokens = maxOf(estimatedTotal, priorTotal ?: 0)
        val percent = usagePercent(totalTokens, budget) ?: return
        if (percent < config.triggerPercent) return

        val cpIdx = virtualBefore.messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint }
        val tailNodes = virtualBefore.messageNodes.drop(cpIdx + 1)
        val protectedCount = claimedUserRows.size.coerceAtMost(tailNodes.size)
        val keep = autoKeepRecent(
            tailTokens = tailNodes.map { it.currentMessage.estimatedTokens() },
            preferred = maxOf(config.keepRecent, protectedCount),
            minKeep = protectedCount,
            fixedTokens = systemTokens + toolTokens,
            summaryTokens = config.summaryTokens,
            targetTokens = budget * config.targetPercent / 100,
        )
        val range = compressionRange(virtualBefore.messageNodes, keepRecent = keep, fromOriginal = false) ?: return
        val firstKeptNode = virtualBefore.messageNodes.getOrNull(virtualBefore.messageNodes.size - keep)
        val cutSeq = firstKeptNode?.let { nodeToSeq[it.id] } ?: (dao.maxSeq(key) + 1)
        val prevCpNode = virtualBefore.messageNodes.getOrNull(cpIdx)
        val prevSummary = prevCpNode?.currentMessage?.takeUnless { it.isClearContextCheckpoint }?.toText()?.trim()
        val carryPlan = planCarriedOriginals(
            conversation = virtualBefore,
            keepRecent = keep,
            fromOriginal = false,
            mode = config.carryOriginalsMode,
            count = config.carryOriginalsCount,
            includeReplies = config.carryIncludeReplies,
            excludedNodeIds = emptySet(),
            edits = emptyMap(),
            summaryTokens = config.summaryTokens,
            targetPercent = config.targetPercent,
            chatBudget = budget,
        )
        val summary = try {
            withCollaborationContext(conversationId, "compression", conversation.currentMessages.map { it.id.toString() }, false) { record ->
                summarizeStewardRange(
                    conversationId = conversationId,
                    assistant = assistant,
                    stewardAssistant = stewardAssistant,
                    apiModel = apiModel,
                    appSettings = appSettings,
                    config = config,
                    range = range,
                    previousSummary = prevSummary,
                    templateId = config.templateId,
                    focus = "",
                    carryPlan = carryPlan,
                    onChunk = { _, _ -> },
                ).also { record?.add("history", "协作自动摘要", it, "companion") }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "steward auto-compression failed ($conversationId), proceeding without compression", e)
            return
        }
        val meta = ContextCheckpointMetadata(
            kind = ContextCheckpointKind.AUTO,
            templateId = config.templateId,
            fromOriginal = false,
            carriedCount = carryPlan.items.size,
            rangeStartNodeId = range.firstOrNull()?.id,
            rangeEndNodeId = range.lastOrNull()?.id,
            summarizedCount = range.size,
            supersededCheckpointNodeId = prevCpNode?.id,
        )
        val checkpointMsg = UIMessage.user(summary).copy(isContextCheckpoint = true, checkpointMeta = meta)
        dao.insertMessages(
            listOf(
                BoardStewardMessageEntity(
                    conversationId = key,
                    seq = dao.maxSeq(key) + 1,
                    kind = KIND_CHECKPOINT,
                    cutSeq = cutSeq,
                    message = JsonInstant.encodeToString(UIMessage.serializer(), checkpointMsg),
                    createdAt = System.currentTimeMillis(),
                ),
            ),
        )
    }

    /** A GUI or authenticated control request, never a command discovered inside conversation text. */
    suspend fun compress(
        conversationId: Uuid,
        request: CompressRequest,
        expectedIdentity: String? = null,
        operationId: String? = null,
        allowMultiple: Boolean = false,
        origin: CompressOrigin = CompressOrigin.APP,
    ): Result<Unit> = runCatching {
        recovered.await()
        val lane = laneOf(conversationId)
        val key = conversationId.toString()
        coroutineScope {
            val operation = Compression(currentCoroutineContext()[Job]!!, operationId)
            val existing = lane.admission.withLock {
                val active = lane.compression
                if (active != null && operationId != null && operationId == active.operationId) return@withLock active
                if (active != null || key in _running.value || !lane.opLock.tryLock()) {
                    throw CompressRejectedException(CompressErrorCodes.CONVERSATION_BUSY, collaborationStatus.busy)
                }
                lane.compression = operation
                null
            }
            if (existing != null) return@coroutineScope existing.outcome.await().getOrThrow()
            val startedAt = System.currentTimeMillis()
            var state = CompressState(
                status = CompressStatus.RUNNING,
                origin = origin,
                startedAt = startedAt,
                cliOperationId = operationId,
                fromOriginal = request.fromOriginal,
            )
            fun publish(next: CompressState) {
                state = next
                _compressStates.update { it + (key to next) }
            }
            try {
                val route = currentRoute(conversationId)?.takeIf { it.conversation.deletedAt == null }
                    ?: error(collaborationStatus.chatMissing)
                if (expectedIdentity != null && expectedIdentity != route.identity) {
                    throw CompressRejectedException(CompressErrorCodes.CONVERSATION_CHANGED, collaborationStatus.targetChanged)
                }
                val backend = resolveBackend(route)
                if (backend is StewardBackend.Unavailable) error(backend.reason)
                val conversation = route.conversation
                val settings = route.settings
                val assistant = route.assistant
                val config = settings.compression.resolvedFor(conversation.compression)
                val cursor = dao.getSteward(key)
                val rows = dao.getMessages(key)
                val checkpointId = operationId?.let {
                    Uuid.parse(UUID.nameUUIDFromBytes("companion:$key:$it".toByteArray()).toString())
                } ?: Uuid.random()
                if (operationId != null && rows.any { it.kind == KIND_CHECKPOINT && decode(it.message)?.id == checkpointId }) {
                    operation.outcome.complete(Result.success(Unit))
                    return@coroutineScope
                }
                val policy = ContextJournal.policy(conversationId, "companion")
                val (source, nodeToSeq) = toVirtualConversation(conversationId, assistant.id, projectRows(rows, policy))
                val virtual = source.withoutProjectHistory()
                val agy = backend is StewardBackend.Agy
                val cpIdx = virtual.messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint }
                val previous = virtual.messageNodes.getOrNull(cpIdx)
                if (agy && request.fromOriginal && virtual.messageNodes.any { it.currentMessage.isClearContextCheckpoint }) {
                    throw CompressRejectedException(CompressErrorCodes.TURN_NOT_COMPRESSIBLE, collaborationStatus.emptyContext)
                }
                val range = compressionRange(virtual.messageNodes, request.keepRecent, request.fromOriginal)
                    ?: throw CompressRejectedException(CompressErrorCodes.NOTHING_TO_COMPRESS, collaborationStatus.noMessages)
                if (range.hasUnfinishedToolCalls() || rows.any { it.status == STATUS_RUNNING }) {
                    throw CompressRejectedException(CompressErrorCodes.PENDING_TOOLS, collaborationStatus.busy)
                }
                val previousSummary = if (request.fromOriginal) null else {
                    previous?.currentMessage?.takeUnless { it.isClearContextCheckpoint }?.toText()?.trim()
                }
                val firstKept = virtual.messageNodes.getOrNull(virtual.messageNodes.size - request.keepRecent)
                val nextSeq = (rows.lastOrNull()?.seq ?: 0L) + 1
                val cutSeq = firstKept?.let { nodeToSeq.getValue(it.id) } ?: nextSeq
                val template = request.templateId?.takeIf { config.templateExists(it) } ?: config.templateId
                val carryPlan = planCarriedOriginals(
                    conversation = virtual,
                    keepRecent = request.keepRecent,
                    fromOriginal = request.fromOriginal,
                    mode = request.carryMode ?: config.carryOriginalsMode,
                    count = request.carryCount ?: config.carryOriginalsCount,
                    includeReplies = request.carryIncludeReplies ?: config.carryIncludeReplies,
                    excludedNodeIds = request.carryExcludedNodeIds,
                    edits = request.carryEdits,
                    summaryTokens = config.summaryTokens,
                    targetPercent = config.targetPercent,
                    chatBudget = (backend as? StewardBackend.Api)?.model?.let { compressionInputBudget(it, assistant.maxTokens) },
                )
                publish(state.copy(carriedCount = carryPlan.items.size))
                val target = if (agy) agyTarget(conversation) ?: error(collaborationStatus.agyUnavailable) else null
                val generated = withCollaborationContext(conversationId, "compression", route.path.map { it.id }, agy) { record ->
                    when (backend) {
                        is StewardBackend.Api -> {
                            val stewardAssistant = stripWorkerAssistant(assistant).copy(
                                promptPreset = AssistantPresets.withSystemPrompt(policy.instructions(systemPrompt(route, settings))),
                                chatModelId = backend.model.id,
                                workspaceId = null,
                                tavernMode = false,
                                reasoningLevel = ReasoningLevel.AUTO,
                                streamOutput = true,
                                contextMessageLimit = 0,
                            )
                            summarizeStewardRange(
                                conversationId, assistant, stewardAssistant, backend.model, settings,
                                config, range, previousSummary, template, request.additionalPrompt, carryPlan,
                            ) { completed, total ->
                                publish(state.copy(chunked = total > 1, totalChunks = total, completedChunks = completed))
                            }
                        }
                        is StewardBackend.Agy -> {
                            val result = summarizeWithAgy(
                                conversation, range, previousSummary, config, template, request.additionalPrompt, allowMultiple,
                            ) { calls, completed, total, usage ->
                                publish(state.copy(
                                    requestCount = calls, chunked = total > 1, totalChunks = total,
                                    completedChunks = completed, totalUsage = usage, cacheBypassed = true,
                                ))
                            }
                            appendCarriedOriginals(result.summary, carryPlan.items)
                        }
                        is StewardBackend.Unavailable -> error(backend.reason)
                    }.also { record?.add("history", "协作摘要", it, "companion") }
                }
                val summary = if (request.review) {
                    val review = CompletableDeferred<String?>()
                    operation.review = review
                    publish(state.copy(status = CompressStatus.AWAITING_REVIEW, reviewSummary = generated))
                    review.await() ?: throw CancellationException("Summary discarded")
                } else generated
                if (agy) {
                    val size = TokenCounter.count(summary)
                    if (summary.isBlank() || size >= range.sumOf { it.currentMessage.estimatedTokens() } +
                        TokenCounter.count(previousSummary.orEmpty())
                    ) throw CompressRejectedException(CompressErrorCodes.COMPRESS_FAILED, collaborationStatus.summaryNotSmaller)
                    if (cliPromptOverCap(checkNotNull(target).agent, "", listOf(cliTextBlock(summary))) != null) {
                        throw CompressRejectedException(CompressErrorCodes.SUMMARY_TRUNCATED, collaborationStatus.agyLimit)
                    }
                }
                val latest = currentRoute(conversationId)
                if (latest == null || !latest.isContinuationOf(route) || latest.path != route.path ||
                    latest.conversation.deletedAt != null || latest.conversation.generation != conversation.generation ||
                    (agy && (!latest.settings.cliHistoryPrompt.enabled || agyTarget(latest.conversation) != target))
                ) throw CompressRejectedException(CompressErrorCodes.CONVERSATION_CHANGED, collaborationStatus.accessChanged)
                val meta = ContextCheckpointMetadata(
                    kind = ContextCheckpointKind.MANUAL,
                    templateId = template,
                    fromOriginal = request.fromOriginal,
                    chunked = state.chunked,
                    requestCount = state.requestCount.takeIf { it > 0 },
                    carriedCount = carryPlan.items.size,
                    rangeStartNodeId = range.first().id,
                    rangeEndNodeId = range.last().id,
                    summarizedCount = range.size,
                    supersededCheckpointNodeId = previous?.id,
                    usage = state.totalUsage,
                )
                val checkpoint = UIMessage.user(summary).copy(id = checkpointId, isContextCheckpoint = true, checkpointMeta = meta)
                val row = BoardStewardMessageEntity(
                    conversationId = key,
                    seq = nextSeq,
                    kind = KIND_CHECKPOINT,
                    cutSeq = cutSeq,
                    message = JsonInstant.encodeToString(UIMessage.serializer(), checkpoint),
                    createdAt = System.currentTimeMillis(),
                )
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    commitHistory(key, cursor, rows, append = row)
                    publish(state.copy(status = CompressStatus.SUCCEEDED, reviewSummary = null, finishedAt = System.currentTimeMillis()))
                    operation.outcome.complete(Result.success(Unit))
                }
            } catch (failure: Throwable) {
                if (!operation.outcome.isCompleted) {
                    publish(state.copy(
                        status = if (failure is CancellationException) CompressStatus.CANCELLED else CompressStatus.FAILED,
                        finishedAt = System.currentTimeMillis(),
                        reviewSummary = null,
                        errorCode = (failure as? CompressRejectedException)?.code,
                        errorMessage = failure.message,
                    ))
                    operation.outcome.complete(Result.failure(failure))
                }
                throw failure
            } finally {
                lane.compression = null
                lane.opLock.unlock()
            }
        }
    }

    fun cancelCompression(conversationId: Uuid, operationId: String? = null): Boolean {
        val operation = laneOf(conversationId).compression ?: return false
        if (operationId != null && operationId != operation.operationId || operation.outcome.isCompleted) return false
        operation.job.cancel()
        return true
    }

    internal fun reviewCompression(
        conversationId: Uuid,
        startedAt: Long,
        summary: String?,
        operationId: String? = null,
    ): Boolean {
        val operation = laneOf(conversationId).compression ?: return false
        if (operationId != null && operationId != operation.operationId) return false
        if (_compressStates.value[conversationId.toString()]?.startedAt != startedAt) return false
        return operation.review?.complete(summary) == true
    }

    private suspend fun commitHistory(
        key: String,
        cursor: BoardStewardEntity?,
        rows: List<BoardStewardMessageEntity>,
        append: BoardStewardMessageEntity? = null,
        revoke: List<Long> = emptyList(),
    ) {
        if (!dao.applyCheckpointChange(key, cursor, rows, append, revoke)) {
            throw CompressRejectedException(CompressErrorCodes.CONVERSATION_CHANGED, collaborationStatus.accessChanged)
        }
        dropAgySession(key)
    }

    /** Appends a CLEAR checkpoint to the steward history; serialized on the lane. */
    suspend fun clearContext(conversationId: Uuid): Result<Unit> {
        recovered.await()
        val key = conversationId.toString()
        val lane = laneOf(conversationId)
        return runCatching {
            lane.opLock.withLock {
                if (key in _running.value) {
                    throw CompressRejectedException(CompressErrorCodes.CONVERSATION_BUSY, collaborationStatus.busy)
                }
                val conversation = mainChat(conversationId)?.takeIf { it.deletedAt == null }
                    ?: error(collaborationStatus.chatMissing)
                val cursor = dao.getSteward(key)
                val rows = dao.getMessages(key)
                val (virtual, _) = toVirtualConversation(conversationId, conversation.assistantId, rows)
                if (!canClearContext(virtual.messageNodes)) {
                    throw CompressRejectedException(CompressErrorCodes.NOTHING_TO_COMPRESS, collaborationStatus.emptyContext)
                }
                val prevCpIdx = virtual.messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint }
                val prevCpNode = virtual.messageNodes.getOrNull(prevCpIdx)
                val coveredNodes = virtual.messageNodes.drop(prevCpIdx + 1)
                    .filterNot { it.currentMessage.isContextCheckpoint }
                val meta = ContextCheckpointMetadata(
                    kind = ContextCheckpointKind.CLEAR,
                    rangeStartNodeId = coveredNodes.firstOrNull()?.id,
                    rangeEndNodeId = coveredNodes.lastOrNull()?.id,
                    summarizedCount = coveredNodes.size,
                    supersededCheckpointNodeId = prevCpNode?.id,
                )
                val checkpointMsg = UIMessage(
                    role = MessageRole.USER,
                    parts = emptyList(),
                    isContextCheckpoint = true,
                    checkpointMeta = meta,
                )
                val nextSeq = dao.maxSeq(key) + 1
                commitHistory(
                    key, cursor, rows,
                    append = BoardStewardMessageEntity(
                        conversationId = key,
                        seq = nextSeq,
                        kind = KIND_CHECKPOINT,
                        cutSeq = nextSeq + 1,
                        message = JsonInstant.encodeToString(UIMessage.serializer(), checkpointMsg),
                        createdAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    /** Revokes one (or cascading later) steward checkpoint rows by persisted checkpoint message UUID. */
    suspend fun revokeCheckpoints(conversationId: Uuid, checkpointNodeId: Uuid, cascadeLater: Boolean): Result<List<Uuid>> {
        recovered.await()
        val key = conversationId.toString()
        val lane = laneOf(conversationId)
        return runCatching {
            lane.opLock.withLock {
                if (key in _running.value) {
                    throw CompressRejectedException(CompressErrorCodes.CONVERSATION_BUSY, collaborationStatus.busy)
                }
                val conversation = mainChat(conversationId)?.takeIf { it.deletedAt == null }
                    ?: error(collaborationStatus.chatMissing)
                val cursor = dao.getSteward(key)
                val rows = dao.getMessages(key)
                val (virtual, nodeToSeq) = toVirtualConversation(conversationId, conversation.assistantId, rows)
                val (_, removedIds) = revokeCheckpointNodes(virtual.messageNodes, checkpointNodeId, cascadeLater)
                    ?: error(collaborationStatus.checkpointMissing)
                val seqs = removedIds.mapNotNull { nodeToSeq[it] }
                if (seqs.isNotEmpty()) {
                    commitHistory(key, cursor, rows, revoke = seqs)
                }
                removedIds
            }
        }
    }

    private fun projectRows(rows: List<BoardStewardMessageEntity>, policy: ContextPolicy): List<BoardStewardMessageEntity> {
        if (policy.excluded.isEmpty() && policy.corrections.isEmpty() && policy.invalidated.isEmpty() &&
            policy.temporary.keys.none { it.startsWith("message/") }
        ) return rows
        return rows.mapNotNull { row ->
            // An earlier read_file tool result can itself contain the entire old history file.
            val message = historyMessage(row, Long.MAX_VALUE, policy) ?: return@mapNotNull null
            if (message.isClearContextCheckpoint) return@mapNotNull row
            val id = message.id.toString()
            if (id in policy.excluded || id in policy.invalidated) return@mapNotNull null
            val note = policy.corrections[id]?.takeIf { it.isNotBlank() }
            val updated = if (note == null) message else {
                val suffix = "\n\n[Correction] $note"
                val first = message.parts.firstOrNull()
                if (message.role == MessageRole.USER && first is UIMessagePart.Text) {
                    message.copy(parts = listOf(first.copy(text = first.text + suffix)) + message.parts.drop(1))
                } else message.copy(parts = message.parts + UIMessagePart.Text(suffix))
            }
            row.copy(message = JsonInstant.encodeToString(UIMessage.serializer(), updated))
        }
    }

    internal suspend fun inspectExpert(conversationId: Uuid, role: String): ContextPreview = withContext(Dispatchers.Default) {
        val route = currentRoute(conversationId) ?: error(collaborationStatus.chatMissing)
        val id = role.removePrefix("expert:")
        val chat = route.conversation
        val target = if (chat.cliSession?.agentId == CliAgent.AGY) agyTarget(chat) else null
        if (id == SubagentPresetRepository.boardMaintainerId && route.board?.locked == false && route.mode != CollaborationMode.FUSION) {
            return@withContext worker.inspectContext(boardJob(route, "", target, AtomicBoolean()))
        }
        val preset = route.presets.firstOrNull { it.id == id }
        val draft = if (preset != null && SpecialistCapability.BOARD in preset.capabilities &&
            route.board?.locked == false && route.mode != CollaborationMode.FUSION
        ) {
            worker.prepareFusion(boardJob(route, "", target, AtomicBoolean()).copy(ordinarySpecialist = true))
        } else null
        val parentModel = when {
            route.mode == CollaborationMode.TRINE -> route.apiModel
            target != null -> null
            else -> route.settings.findModelById(route.assistant.chatModelId ?: route.settings.chatModelId)
        }
        val history = dao.getMessages(route.key).asSequence().filter { it.kind == KIND_STEWARD }
            .mapNotNull { decode(it.message) }.flatMap { it.parts.asSequence() }
            .filterIsInstance<UIMessagePart.Tool>().mapNotNull { tool ->
                val metadata = tool.metadataAs<SubagentMetadata>() ?: return@mapNotNull null
                if (metadata.presetId != id || metadata.status != "ok") return@mapNotNull null
                val runId = metadata.logPath?.substringAfterLast('/')?.removeSuffix(".json") ?: return@mapNotNull null
                ContextSection("history", metadata.title.orEmpty(), metadata.summary.orEmpty(), "resume_run_id", runId)
            }.toList()
        checkNotNull(chatTools).specialists.inspectExpert(route, role, parentModel, history, draft)
    }

    internal suspend fun inspectContext(
        conversationId: Uuid,
        draftParts: List<UIMessagePart>,
    ): ContextPreview = withContext(Dispatchers.Default) {
        val route = currentRoute(conversationId) ?: error(collaborationStatus.chatMissing)
        val settings = route.settings
        val backend = resolveBackend(route)
        val agy = backend is StewardBackend.Agy
        val model = (backend as? StewardBackend.Api)?.model
        val target = if (route.conversation.cliSession?.agentId == CliAgent.AGY) agyTarget(route.conversation) else null
        val withdrawn = AtomicBoolean()
        val draft = if (route.mode == CollaborationMode.FUSION && route.board?.locked == false) {
            worker.prepareFusion(boardJob(route, "", target, withdrawn))
        } else null
        val tools = Tools(route, 0L, withdrawn, target, settings.toolOverrides, settings.promptTexts(route.assistant), draft,
            canReview = route.conversation.currentMessages.lastOrNull()?.role == MessageRole.ASSISTANT)
        val policy = tools.policy
        val rows = dao.getMessages(route.key)
        val projected = projectRows(rows, policy)
        val virtual = virtualConversation(conversationId, route.assistant.id, projected)
            .copy(compression = route.conversation.compression)
        val steward = dao.getSteward(route.key)
        val checkpoint = projected.lastOrNull { it.kind == KIND_CHECKPOINT }
        val bySeq = projected.associateBy { it.seq }
        val (available, providerTools, freehandPrompt) = tools.withAccess(model, preview = true) {
            val activeTools = tools.available()
            val freehand = currentCoroutineContext()[FreehandBashExecutor]
            val native = if (freehand == null && statusContext != null)
                model?.providerToolPreview(statusContext) else null
            val fp = if (!agy && freehand != null) {
                val wireName = activeTools.singleOrNull {
                    it.workspaceIdentity?.mode == me.rerere.ai.ui.WorkspaceToolMode.FREEHAND
                }?.name
                freehand.prompt(wireName, activeTools)
            } else null
            Triple(activeTools, native, fp)
        }
        val base = policy.instructions(systemPrompt(route, settings, agy, draft?.instructions))
        val companionOrigin = route.specialist?.takeIf { s -> route.presets.any { it.id == s.id } }?.let { "subagent/${it.id}" }
        val workspaceOrigin = route.assistant.workspaceId?.let { "workspace/$it" }
        val systemSegments = mutableListOf(
            ContextSegment(
                kind = "role_prompt",
                label = route.specialist?.name ?: route.mode.name,
                text = base,
                source = "companion",
                origin = companionOrigin,
            ),
        )
        val system = when {
            agy -> {
                val full = route.agyWorkspaceInstructions(base, available)
                if (full != base) {
                    val extra = full.removePrefix(base).trim()
                    if (extra.isNotEmpty()) {
                        val wsLabel = statusContext?.getString(R.string.ctx_seg_workspace_guide) ?: "Workspace instructions"
                        systemSegments += ContextSegment(
                            kind = "workspace_instructions",
                            label = wsLabel,
                            text = extra,
                            source = "workspace",
                            origin = workspaceOrigin,
                        )
                    }
                }
                full
            }
            freehandPrompt != null -> {
                if (freehandPrompt.isNotBlank()) {
                    systemSegments += ContextSegment(
                        kind = "freehand_guide",
                        text = freehandPrompt.trim(),
                        source = "Freehand",
                        origin = workspaceOrigin,
                    )
                }
                "$base\n$freehandPrompt"
            }
            model != null -> {
                val snapshot = me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot(
                    tools = available,
                    bindings = available.associateBy { it.name },
                    texts = settings.promptTexts(route.assistant),
                    globalTexts = settings.promptTexts(null),
                )
                val (ownRaw, ownSegments) = buildRequestPromptParts(
                    assistant = route.assistant,
                    memories = emptyList(),
                    settings = settings,
                    snapshot = snapshot,
                    model = model,
                    messages = emptyList(),
                    includeMemory = false,
                )
                systemSegments += ownSegments
                base + ownRaw
            }
            else -> base
        }
        val sections = buildList {
            add(ContextSection(
                "prompt", route.specialist?.name ?: route.mode.name, system, "companion",
                tokens = me.rerere.tavern.token.TokenCounter.count(system),
                origin = companionOrigin,
                segments = systemSegments,
            ))
            providerTools?.let { add(it) }
            if (policy.variables.isNotEmpty()) add(ContextSection("variables", "变量", policy.variables.toString(), "companion"))
            for (tool in available) {
                val content = "${tool.description}\n${schemaOf(tool)}"
                add(ContextSection("tools", tool.name, content, "companion", tokens = me.rerere.tavern.token.TokenCounter.count(content)))
            }
            for (row in rows) {
                val original = decode(row.message) ?: continue
                val effective = bySeq[row.seq] ?: row
                val message = if (effective === row) original else decode(effective.message) ?: continue
                if (message.isClearContextCheckpoint) continue
                val id = message.id.toString()
                val omitted = when {
                    id in policy.excluded -> "excluded"
                    id in policy.invalidated -> "invalidated"
                    row.seq !in bySeq -> "excluded"
                    row.kind == KIND_CHECKPOINT && row.seq != checkpoint?.seq -> "checkpoint"
                    row.seq < (checkpoint?.cutSeq ?: 0L) && row.seq != checkpoint?.seq -> "checkpoint"
                    else -> null
                }
                val text = if (row.kind == KIND_STEWARD) renderHistory(listOf(effective), checkpoint?.seq) else StewardRow.requestText(message, historical = true)
                val kind = if (row.kind == KIND_CHECKPOINT) "checkpoint" else "history"
                add(ContextSection(kind, "#${row.seq} · ${row.kind}", text, "companion", id, message.estimatedTokens(), omitted))
                addAll(original.toolSections(policy, omitted))
            }
            for (chunk in pendingFeed(route, model, steward).feed.chunks) {
                add(ContextSection("history", "主会话增量", chunk, "feed", tokens = me.rerere.tavern.token.TokenCounter.count(chunk)))
            }
            for (item in route.inbox(inboxPreviews(route.key), steward)) {
                add(ContextSection("history", item.row.source, item.row.text, "inbox",
                    tokens = me.rerere.tavern.token.TokenCounter.count(item.row.text),
                    omitted = if (item.ready) null else "pending"))
            }
            if (draftParts.isNotEmpty()) {
                val message = UIMessage(role = MessageRole.USER, parts = draftParts)
                add(ContextSection("draft", "草稿", message.toText(), "companion", tokens = message.estimatedTokens()))
            }
            if (backend is StewardBackend.Unavailable) add(ContextSection("error", "协作", backend.reason))
        }.map { it.withSanitizedOrigins() }
        val saved = steward?.let { BoardAgyHost.decodeSaved(it.cliSession) }
        val rebuild = agy && (saved == null || saved.access != tools.access || saved.hostKey != target?.hostKey ||
            saved.promptHash != BoardAgyHost.promptHash(system, saved.serverName, tools.bridge(available) { _, _ -> error("Preview only") }))
        val rawMeter = contextMeter(virtual, settings, route.assistant, model, "companion", agy)
        val meter = (if (rebuild) rawMeter.copy(used = null) else rawMeter).withEstimatedFallback(sections, agy)
        ContextPreview(
            "companion", meter, policy,
            sections, (available.map { it.name } + policy.disabledTools).distinct(),
            cli = agy, rebuild = rebuild,
        )
    }

    /** Computes the API steward's context usage breakdown for `ContextUsageBreakdownSheet`. */
    suspend fun contextUsageBreakdown(
        conversationId: Uuid,
        draftParts: List<UIMessagePart> = emptyList(),
    ): ContextUsageBreakdown = withContext(Dispatchers.Default) {
        val key = conversationId.toString()
        val conversation = mainChat(conversationId) ?: error(collaborationStatus.chatMissing)
        val appSettings = settingsStore.settingsFlow.value
        val assistant = appSettings.getAssistantById(conversation.assistantId) ?: error(collaborationStatus.assistantMissing)
        val route = route(conversation, appSettings) ?: error(collaborationStatus.directoryUnavailable)
        val backend = resolveBackend(route)
        val agy = backend is StewardBackend.Agy
        val model = (backend as? StewardBackend.Api)?.model
        val target = if (conversation.cliSession?.agentId == CliAgent.AGY) agyTarget(conversation) else null
        val withdrawn = AtomicBoolean(false)
        val draft = if (route.mode == CollaborationMode.FUSION && route.board?.locked == false) {
            worker.prepareFusion(boardJob(route, "", target, withdrawn))
        } else null
        val texts = appSettings.promptTexts(assistant)
        val tools = Tools(
            route, 0L, withdrawn, target, appSettings.toolOverrides, texts, draft,
            canReview = conversation.currentMessages.lastOrNull()?.role == MessageRole.ASSISTANT,
        )
        val policy = tools.policy
        val rows = projectRows(dao.getMessages(key), policy)
        val virtual = virtualConversation(conversationId, assistant.id, rows)
        val (stewardTools, freehandPrompt) = tools.withAccess(model, preview = true) {
            val activeTools = tools.available()
            val freehand = currentCoroutineContext()[FreehandBashExecutor]
            val fp = if (!agy && freehand != null) {
                val wireName = activeTools.singleOrNull {
                    it.workspaceIdentity?.mode == me.rerere.ai.ui.WorkspaceToolMode.FREEHAND
                }?.name
                freehand.prompt(wireName, activeTools)
            } else null
            activeTools to fp
        }
        val baseSystem = policy.instructions(systemPrompt(route, appSettings, agy, draft?.instructions))
        val system = when {
            agy -> route.agyWorkspaceInstructions(baseSystem, stewardTools)
            freehandPrompt != null -> "$baseSystem\n$freehandPrompt"
            model != null -> {
                val snapshot = me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot(
                    tools = stewardTools,
                    bindings = stewardTools.associateBy { it.name },
                    texts = texts,
                    globalTexts = appSettings.promptTexts(null),
                )
                baseSystem + me.rerere.rikkihub.service.buildRequestPromptParts(
                    assistant = assistant,
                    memories = emptyList(),
                    settings = appSettings,
                    snapshot = snapshot,
                    model = model,
                    messages = emptyList(),
                    includeMemory = false,
                ).first
            }
            else -> baseSystem
        }
        val systemPromptTokens = if (system.isNotBlank()) TokenCounter.count(system) + 4 else 0
        var toolsLocalTokens = 0
        var toolsWorkspaceTokens = 0
        var toolsLocalCount = 0
        var toolsWorkspaceCount = 0
        for (tool in stewardTools) {
            val tokens = if (model != null) estimateToolTokens(tool, model, emptyList()) else 0
            if (tool.workspaceIdentity != null) {
                toolsWorkspaceCount++
                toolsWorkspaceTokens += tokens
            } else {
                toolsLocalCount++
                toolsLocalTokens += tokens
            }
        }

        val activeMessages = virtual.currentMessages.let { msgs ->
            val cpIdx = msgs.indexOfLast { it.isContextCheckpoint }
            when {
                cpIdx < 0 -> msgs
                msgs[cpIdx].isClearContextCheckpoint -> msgs.drop(cpIdx + 1)
                else -> msgs.drop(cpIdx)
            }
        }
        val checkpointMessage = activeMessages.firstOrNull()?.takeIf { it.isContextCheckpoint }
        val regularMessages = if (checkpointMessage != null) activeMessages.drop(1) else activeMessages
        val historyCheckpointTokens = checkpointMessage?.historyBodyEstimatedTokens() ?: 0
        val historyMessagesTokens = regularMessages.sumOf { it.historyBodyEstimatedTokens() }
        val draftTokens = estimateDraftPartsTokens(draftParts) { "" }
        val estimatedTotalTokens = systemPromptTokens + toolsLocalTokens + toolsWorkspaceTokens +
            historyCheckpointTokens + historyMessagesTokens + draftTokens
        val meter = contextMeter(
            virtual, appSettings, assistant, model, "companion", agy,
        )
        val reportedContextTokens = meter.used
        val totalExact = reportedContextTokens != null && draftTokens == 0
        val totalTokens = when {
            totalExact -> reportedContextTokens
            reportedContextTokens != null -> reportedContextTokens + draftTokens
            else -> estimatedTotalTokens
        }
        ContextUsageBreakdown(
            totalTokens = totalTokens,
            totalExact = totalExact,
            reportedContextTokens = reportedContextTokens,
            estimatedTotalTokens = estimatedTotalTokens,
            contextLength = meter.window,
            inputBudgetTokens = model?.let { compressionInputBudget(it, assistant.maxTokens) },
            systemPromptTokens = systemPromptTokens,
            memoryTokens = 0,
            lorebookAndTavernTokens = 0,
            toolsLocalTokens = toolsLocalTokens,
            toolsMcpTokens = 0,
            toolsSkillsTokens = 0,
            toolsWorkspaceTokens = toolsWorkspaceTokens,
            historyCheckpointTokens = historyCheckpointTokens,
            historyMessagesTokens = historyMessagesTokens,
            attachmentsTokens = 0,
            draftTokens = draftTokens,
            toolsLocalCount = toolsLocalCount,
            toolsMcpCount = 0,
            toolsSkillsCount = 0,
            toolsWorkspaceCount = toolsWorkspaceCount,
            historyMessageCount = regularMessages.size,
            hasActiveCheckpoint = checkpointMessage != null,
            attachmentCount = 0,
            activeLorebookCount = 0,
            memoryFileCount = 0,
        )
    }

    private suspend fun summarizeStewardRange(
        conversationId: Uuid,
        assistant: Assistant,
        stewardAssistant: Assistant,
        apiModel: Model,
        appSettings: Settings,
        config: CompressionConfig,
        range: List<MessageNode>,
        previousSummary: String?,
        templateId: String,
        focus: String,
        carryPlan: me.rerere.rikkihub.service.CarriedOriginalsPlan,
        onChunk: (completed: Int, total: Int) -> Unit,
    ): String {
        val structure = config.customTemplates.firstOrNull { it.id == templateId }?.prompt
            ?: builtInCompressStructure(templateId)
        val locale = Locale.getDefault().displayName
        val summaryBudget = compressionInputBudget(apiModel, config.summaryTokens)
        val summaryAssistant = stewardAssistant.copy(
            maxTokens = config.summaryTokens,
            streamOutput = true,
            contextMessageLimit = 0,
        )
        suspend fun runOnce(messages: List<UIMessage>, assistantOverride: Assistant): String {
            var latest: UIMessage? = null
            generationLoop.generateTextObserved(
                settings = appSettings,
                model = apiModel,
                messages = messages,
                assistant = assistantOverride,
                memories = emptyList(),
                tools = emptyList(),
                maxSteps = 1,
                processingStatus = MutableStateFlow(null),
                conversationId = requestId(conversationId),
                usageTag = UsageTag(UsageSource.BOARD, assistant.id, conversationId),
            ).collect { chunk ->
                if (chunk is GenerationChunk.Messages) {
                    latest = chunk.messages.lastOrNull()
                }
            }
            return latest?.toText()?.trim()?.takeIf { it.isNotBlank() }
                ?: error(collaborationStatus.summaryEmpty)
        }

        val rangeMessages = range.map { it.currentMessage }
        val compressInstruction = buildCompressPrompt(structure, focus, config.summaryTokens, locale)
        val singleShotMessages = buildList {
            if (!previousSummary.isNullOrBlank()) add(UIMessage.user(previousSummary))
            addAll(rangeMessages)
            add(UIMessage.user(compressInstruction))
        }
        val singleShotTokens = singleShotMessages.sumOf { it.estimatedTokens() } +
            TokenCounter.count(stewardAssistant.promptPreset.prompts.joinToString("\n") { it.content.orEmpty() })
        val rawSummary = if (summaryBudget == null || singleShotTokens <= summaryBudget) {
            onChunk(0, 1)
            runOnce(singleShotMessages, summaryAssistant)
        } else {
            // Chunked fallback using the summary output reserve (not assistant.maxTokens).
            val chunkBudget = summaryBudget.coerceAtLeast(DEFAULT_UNKNOWN_WINDOW_CHUNK_BUDGET / 4)
            val serialized = serializeForChunkedCompression(range)
            val renderStage: (String, String, Int) -> String = { prev, seg, target ->
                buildChunkStagePrompt(prev, seg, focus, target, locale)
            }
            val renderFinal: (String, String, Int) -> String = { prev, seg, target ->
                buildChunkFinalPrompt(structure, prev, seg, focus, target, locale)
            }
            val (materials, initPrev) = prepareChunkingInputs(
                materials = serialized,
                previousSummary = previousSummary.orEmpty(),
                summaryTokens = config.summaryTokens,
                budget = chunkBudget,
                renderStage = renderStage,
                renderFinal = renderFinal,
            )
            val planner = ChunkCompressionPlanner(
                materials = materials,
                summaryTokens = config.summaryTokens,
                renderStage = renderStage,
                renderFinal = renderFinal,
            )
            val estTotal = planner.estimateChunkCount(initPrev, chunkBudget, config.maxChunkRequests).coerceIn(1, config.maxChunkRequests)
            var idx = 0
            var off = 0
            var runningSummary = initPrev
            var step = 0
            val plainAssistant = summaryAssistant.copy(promptPreset = AssistantPresets.withSystemPrompt(""))
            while (idx < materials.size && step < config.maxChunkRequests) {
                onChunk(step, estTotal)
                val planned = planner.nextSegment(idx, off, runningSummary, chunkBudget)
                runningSummary = runOnce(listOf(UIMessage.user(planned.prompt)), plainAssistant)
                idx = planned.nextIndex
                off = planned.nextOffset
                step++
                if (planned.isFinal) break
            }
            runningSummary
        }
        return appendCarriedOriginals(rawSummary, carryPlan.items)
    }

    /** Marks [letters] delivered with the user message [messageId] once that message is saved. */
    suspend fun markDelivered(letters: StewardLetters, messageId: Uuid) =
        dao.markMailDelivered(letters.letters.map { it.id }, messageId.toString())

    /** Whether the main chat of [conversationId] knows its board (true when it has none: old board notes stay as they were). */
    suspend fun mainAware(conversationId: Uuid, assistantId: Uuid): Boolean {
        val assistant = settingsStore.settingsFlow.value.getAssistantById(assistantId) ?: return false
        val board = boards.effectiveBoardId(conversationId.toString(), assistantId.toString())?.let { boards.getBoard(it) }
        val conversation = mainChat(conversationId) ?: Conversation(id = conversationId, assistantId = assistantId, messageNodes = emptyList())
        return conversation.assistantId == assistantId && conversation.companionVisible(assistant, board?.decodeSettings())
    }

    /**
     * Turns left running by a killed app become interrupted. A dispatch without a result gets one
     * from the board log of its run; nothing is run again.
     */
    private suspend fun recoverInterrupted() {
        dao.getMessagesWithStatus(STATUS_RUNNING).forEach { row ->
            val message = runCatching { JsonInstant.decodeFromString(UIMessage.serializer(), row.message) }.getOrNull()
                ?: UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
            val unanswered = message.parts.any { it is UIMessagePart.Tool && !it.isExecuted && it.isDispatch() }
            val logs = if (unanswered) committedRuns(row.conversationId) else emptyMap()
            val interrupted = "（这一轮被中断，这次调用没有结果）"
            val closed = AcpParts.finishInterrupted(message, interrupted)
            val parts = closed.parts.mapIndexed { index, part ->
                val original = message.parts[index] as? UIMessagePart.Tool ?: return@mapIndexed part
                if (original.isExecuted || part !is UIMessagePart.Tool) return@mapIndexed part
                val text = if (part.isDispatch()) {
                    logs[part.runId()]?.let { "维护会话已提交 $it 项改动，报告未能取回。" }
                        ?: if (AcpParts.isAcpTool(part)) "维护会话被中断，未能确认提交结果，请先核对看板。" else "维护会话被中断，未提交。"
                } else {
                    if (part.isExecuted) return@mapIndexed part
                    interrupted
                }
                part.copy(output = listOf(UIMessagePart.Text(text)))
            }
            dao.settleReply(
                row.copy(
                    status = STATUS_INTERRUPTED,
                    message = JsonInstant.encodeToString(UIMessage.serializer(), closed.copy(parts = parts)),
                ),
            )
        }
    }

    /** Runs committed for the conversation on the board it was last fed, by run id: their op counts. */
    private suspend fun committedRuns(conversationId: String): Map<String, Int> {
        val boardId = dao.getSteward(conversationId)?.fedBoardId ?: return emptyMap()
        return worker.readLog(boardId)
            .filter { it.conversationId == conversationId && it.outcome == BoardLogEntry.Outcome.APPLIED && it.runId != null }
            .associate { it.runId!! to it.ops }
    }

    /**
     * The steward's history as a request: rows from the latest checkpoint on (its summary leading unless it cleared the
     * history), one turn's feed chunks and requests joined into one user message, calls left unanswered by an
     * interrupted turn answered as such.
     */
    internal fun assemble(
        rows: List<BoardStewardMessageEntity>,
        includeImages: Boolean = true,
        currentTurn: Long? = null,
    ): List<UIMessage> {
        val checkpoint = rows.lastOrNull { it.kind == KIND_CHECKPOINT }
        val kept = if (checkpoint == null) rows else rows.filter { it.kind != KIND_CHECKPOINT && it.seq >= (checkpoint.cutSeq ?: 0) }
        val summary = checkpoint?.let { decode(it.message) }?.takeUnless { it.isClearContextCheckpoint }?.takeIf { it.toText().isNotBlank() }
        val messages = mutableListOf<UIMessage>()
        // The summary opens the next user message, so roles still alternate.
        var userText = StringBuilder(summary?.toText().orEmpty())
        val images = mutableListOf<UIMessagePart.Image>()
        fun flushUser() {
            if (userText.isNotEmpty()) {
                val content = listOf(UIMessagePart.Text(userText.toString())) + images
                messages += UIMessage(role = MessageRole.USER, parts = content)
            }
            images.clear()
            userText = StringBuilder()
        }
        kept.forEach { row ->
            when (row.kind) {
                KIND_STEWARD -> {
                    val message = previousReply(row, checkpoint?.seq) ?: return@forEach
                    if (message.parts.isEmpty()) return@forEach
                    flushUser()
                    messages += withUnansweredTools(message, "（这一轮被中断，这次调用没有结果）")
                }
                else -> {
                    val message = decode(row.message) ?: return@forEach
                    val first = message.parts.firstOrNull() as? UIMessagePart.Text
                    val continuation = first?.metadata?.get(CONTINUATION_KEY) == JsonPrimitive(true) && userText.isNotEmpty()
                    if (includeImages) images += message.parts.filterIsInstance<UIMessagePart.Image>()
                    if (continuation) userText.append(first.text) else {
                        if (userText.isNotEmpty()) userText.append("\n\n")
                        userText.append(StewardRow.requestText(message, historical = row.turnSeq != currentTurn))
                    }
                }
            }
        }
        flushUser()
        return messages
    }

    private fun decodeFedPath(json: String) =
        runCatching { JsonInstant.decodeFromString(ListSerializer(StewardFeed.FedMessage.serializer()), json) }.getOrNull()

    /** A steward history row before it is stored. */
    internal sealed interface StewardRow {
        fun entity(conversationId: String, seq: Long, turnSeq: Long, now: Long): BoardStewardMessageEntity

        class Feed(
            val chunk: String,
            private val roleChange: Boolean = false,
            val intermediate: Boolean = false,
            val sources: Set<String> = emptySet(),
        ) : StewardRow {
            override fun entity(conversationId: String, seq: Long, turnSeq: Long, now: Long) = BoardStewardMessageEntity(
                conversationId = conversationId,
                seq = seq,
                kind = KIND_FEED,
                turnSeq = turnSeq,
                message = JsonInstant.encodeToString(UIMessage.serializer(), UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text(chunk, buildJsonObject {
                        if (roleChange) put(ROLE_CHANGE_KEY, true)
                        else put("context_main_ids", JsonArray(sources.map { JsonPrimitive(it) }))
                    })),
                )),
                createdAt = now,
            )
        }

        class Request(
            val source: Source,
            val text: String,
            val images: List<UIMessagePart.Image> = emptyList(),
            private val continuation: Boolean = false,
        ) : StewardRow {
            // Storage and prompt boundaries must not insert separators into the user's original text.
            fun parts(limit: Int = StewardFeed.CHUNK_BYTES): List<Request> {
                if (text.length <= limit / 3) return listOf(this)
                val result = mutableListOf<Request>()
                var start = 0
                var offset = 0
                var bytes = 0
                while (offset < text.length) {
                    val point = text.codePointAt(offset)
                    val width = when {
                        point < 0x80 -> 1
                        point < 0x800 -> 2
                        point < 0x10000 -> 3
                        else -> 4
                    }
                    if (bytes + width > limit) {
                        result += Request(source, text.substring(start, offset), continuation = start != 0)
                        start = offset
                        bytes = 0
                    }
                    offset += Character.charCount(point)
                    bytes += width
                }
                if (start == 0) return listOf(this)
                result += Request(source, text.substring(start), images, continuation = true)
                return result
            }

            override fun entity(conversationId: String, seq: Long, turnSeq: Long, now: Long) = BoardStewardMessageEntity(
                conversationId = conversationId,
                seq = seq,
                kind = KIND_USER,
                turnSeq = turnSeq,
                message = JsonInstant.encodeToString(
                    UIMessage.serializer(),
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(UIMessagePart.Text(text, buildJsonObject {
                            put(SOURCE_KEY, source.name)
                            if (continuation) put(CONTINUATION_KEY, true)
                        })) + images,
                    ),
                ),
                createdAt = now,
            )
        }

        companion object {
            /** A stored user row as the steward model reads it: requests say who sent them. */
            fun requestText(message: UIMessage, historical: Boolean = false): String {
                val part = message.parts.firstOrNull() as? UIMessagePart.Text ?: return message.toText()
                val source = (part.metadata?.get(SOURCE_KEY) as? JsonPrimitive)?.contentOrNull ?: return part.text
                val who = when (source) {
                    Source.MAIN_TOOL.name -> if (historical) "此前主会话的委托" else "主会话的后台委托，可独立处理"
                    Source.MAIN_SYNC.name -> if (historical) "此前主会话的同步求助，等待已结束" else "主会话正在等你的答复，请直接回答。本次不发布巡检报告"
                    Source.DIRECT_ROUTE.name -> "用户单独交给你的材料，不要转发原文"
                    Source.BUTTON.name -> "用户在看板上点了按钮"
                    else -> "用户对你说"
                }
                val count = message.parts.count { it is UIMessagePart.Image }
                val attached = if (count == 0) "" else " · 含 $count 张图片"
                return "[$who$attached]\n${part.text}"
            }
        }
    }

    companion object {
        private const val TAG = "CompanionEngine"
        private const val DISPATCH_TITLE = "看板维护"
        private const val MAX_STEPS = 16
        private const val FIRST_FEED_SHARE = 0.3
        const val SOURCE_KEY = "steward_source"
        private const val CONTINUATION_KEY = "steward_request_continued"
        internal fun requestSource(message: UIMessage) =
            (message.parts.firstOrNull()?.metadata?.get(SOURCE_KEY) as? JsonPrimitive)?.contentOrNull

        internal fun continuedRequest(message: UIMessage): Boolean =
            message.parts.firstOrNull()?.metadata?.get(CONTINUATION_KEY) == JsonPrimitive(true) &&
                (requestSource(message) == Source.DIRECT_ROUTE.name || requestSource(message) == Source.STEWARD_VIEW.name)

        const val ROLE_CHANGE_KEY = "companion_role_change"
        private const val COMPANION_NAME_KEY = "companion_name"

        fun companionName(message: UIMessage) =
            (message.parts.messageRecord(COMPANION_NAME_KEY) as? JsonPrimitive)?.contentOrNull

        private fun UIMessage.withCompanionName(route: CompanionRoute): UIMessage {
            val name = route.specialist?.name ?: return this
            val content = if (parts.any { it is UIMessagePart.Text || it is UIMessagePart.Image || it is UIMessagePart.Document }) {
                parts
            } else parts + UIMessagePart.Text("")
            return copy(parts = content.withMessageRecord(COMPANION_NAME_KEY, JsonPrimitive(name)))
        }

        const val RUN_ID_KEY = "board_run_id"

        const val KIND_FEED = "FEED"
        const val KIND_USER = "USER"
        const val KIND_STEWARD = "STEWARD"
        const val KIND_CHECKPOINT = "CHECKPOINT"
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_WAITING = "WAITING"
        const val STATUS_PARTIAL = "PARTIAL"
        const val STATUS_DONE = "DONE"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_STOPPED = "STOPPED"
        const val STATUS_INTERRUPTED = "INTERRUPTED"

        private fun decode(json: String) = runCatching { JsonInstant.decodeFromString(UIMessage.serializer(), json) }.getOrNull()

        // Each history read can contain another copy of every previous read, including expired requests.
        private fun UIMessage.historyTools(beforeCheckpoint: Boolean): UIMessage {
            var updated: MutableList<UIMessagePart>? = null
            for ((index, part) in parts.withIndex()) {
                if (part !is UIMessagePart.Tool || !AcpParts.isAcpTool(part)) continue
                if (!beforeCheckpoint && !BoardAgyHost.isHistoryRead(part)) continue
                if (updated == null) updated = parts.toMutableList()
                updated[index] = AgySummary.toolOutcome(part)
            }
            return if (updated == null) this else copy(parts = updated)
        }

        /** Decode once in logical order. Only the virtual conversation needs the legacy feed marker. */
        internal fun historyNodes(
            rows: List<BoardStewardMessageEntity>,
            onMessage: (BoardStewardMessageEntity, UIMessage) -> Unit = { _, _ -> },
        ): List<MessageNode> {
            val regulars = rows.filter { it.kind != KIND_CHECKPOINT }.sortedBy { it.seq }
            val checkpoints = rows.filter { it.kind == KIND_CHECKPOINT }.sortedWith(
                compareBy<BoardStewardMessageEntity> { it.cutSeq ?: Long.MAX_VALUE }.thenBy { it.seq },
            )
            val nodes = ArrayList<MessageNode>(rows.size)
            var cpIdx = 0
            fun emitCheckpoint(cp: BoardStewardMessageEntity) {
                val raw = decode(cp.message) ?: UIMessage(role = MessageRole.USER, parts = emptyList())
                val msg = if (raw.isContextCheckpoint) {
                    raw
                } else if (raw.toText().isBlank()) {
                    raw.copy(
                        role = MessageRole.USER,
                        parts = emptyList(),
                        isContextCheckpoint = true,
                        checkpointMeta = ContextCheckpointMetadata(kind = ContextCheckpointKind.CLEAR),
                    )
                } else {
                    raw.copy(
                        role = MessageRole.USER,
                        isContextCheckpoint = true,
                        checkpointMeta = ContextCheckpointMetadata(kind = ContextCheckpointKind.MANUAL),
                    )
                }
                nodes += MessageNode(id = msg.id, messages = listOf(msg), selectIndex = 0)
                onMessage(cp, msg)
            }
            for (row in regulars) {
                while (cpIdx < checkpoints.size && (checkpoints[cpIdx].cutSeq ?: Long.MAX_VALUE) <= row.seq) {
                    emitCheckpoint(checkpoints[cpIdx++])
                }
                val raw = decode(row.message) ?: continue
                val first = raw.parts.firstOrNull() as? UIMessagePart.Text
                val msg = when {
                    row.kind == KIND_STEWARD -> raw.historyTools(beforeCheckpoint = false)
                    row.kind == KIND_FEED && first != null && first.metadata == null -> {
                        val legacy = first.copy(metadata = buildJsonObject { put("context_legacy_feed", true) })
                        raw.copy(parts = listOf(legacy) + raw.parts.drop(1))
                    }
                    else -> raw
                }
                nodes += MessageNode(id = msg.id, messages = listOf(msg), selectIndex = 0)
                onMessage(row, raw)
            }
            while (cpIdx < checkpoints.size) {
                emitCheckpoint(checkpoints[cpIdx++])
            }
            return nodes
        }

        private val ERROR_METADATA = buildJsonObject { put("steward_error", true) }
        private const val STOPPED_CALL = "（协作已停止，这次调用没有结果）"
        private const val FAILED_CALL = "（出错，这次调用没有结果）"

        /** First-feed budget of an `agy` steward: agy compacts around 256K tokens. */
        private const val AGY_CONTEXT_TOKENS = 256_000

        private fun errorPart(e: Exception) = UIMessagePart.Text("出错：${e.javaClass.simpleName}: ${e.message.orEmpty().take(300)}", ERROR_METADATA)

        private fun replyRow(conversationId: String, seq: Long, turnSeq: Long, status: String, message: UIMessage, now: Long) =
            BoardStewardMessageEntity(
                conversationId = conversationId,
                seq = seq,
                kind = KIND_STEWARD,
                status = status,
                turnSeq = turnSeq,
                message = JsonInstant.encodeToString(UIMessage.serializer(), message),
                createdAt = now,
            )

        private fun UIMessagePart.Tool.runId() = (metadata?.get(RUN_ID_KEY) as? JsonPrimitive)?.contentOrNull

        /** A dispatch call: the API steward's own tool, or an `agy` steward's bridge call linked to its run. */
        private fun UIMessagePart.Tool.isDispatch() = toolName == BuiltinToolIds.BOARD_DISPATCH || runId() != null

        /**
         * The main chat's `board_request`: a message to the board's steward, stored before it returns, so the reply goes
         * on while the steward works.
         */
        fun requestTool(
            overrides: Map<String, ToolOverride>,
            texts: PromptTexts,
            onRequest: suspend (String) -> Boolean,
        ) = Tool(
            name = BuiltinToolIds.BOARD_REQUEST,
            description = BuiltinToolCatalog.require(BuiltinToolIds.BOARD_REQUEST).defaultDescription,
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("message") {
                            put("type", "string")
                            put("description", "要对总管说的话，用平常的话说")
                        }
                    },
                    required = listOf("message"),
                )
            },
            execute = { args ->
                val message = args.stringArg("message").ifEmpty { args.stringArg("instruction") }
                val text = when {
                    message.isEmpty() -> "缺少 message"
                    onRequest(message) -> "已交给总管，它会与你同时工作。请继续你的回复。"
                    else -> "没能交给总管：这段对话还没有保存。"
                }
                listOf(UIMessagePart.Text(text))
            },
        ).applyBuiltinOverride(overrides, texts = texts)

        /** The steward's provider request identity: apart from the main chat's, and stable for caching. */
        fun requestId(conversationId: Uuid): Uuid =
            Uuid.parse(UUID.nameUUIDFromBytes("rikkihub.board.steward.$conversationId".toByteArray(Charsets.UTF_8)).toString())

        /** What the steward is told of a dispatch: a status line and the worker's report. */
        internal fun dispatchReport(result: BoardWorker.WorkerResult): String {
            val status = when (result.status) {
                BoardWorker.WorkerResult.Status.COMMITTED -> "已提交 ${result.opCount} 项改动"
                BoardWorker.WorkerResult.Status.NO_CHANGE -> "没有改动"
                BoardWorker.WorkerResult.Status.REJECTED -> result.error ?: "改动未提交"
                BoardWorker.WorkerResult.Status.FAILED -> "维护会话出错：${result.error.orEmpty()}"
                BoardWorker.WorkerResult.Status.CANCELLED -> "已取消"
                BoardWorker.WorkerResult.Status.TIMEOUT -> result.error ?: "维护会话超时"
            }
            val report = result.report.trim().ifEmpty {
                if (result.status == BoardWorker.WorkerResult.Status.COMMITTED) "维护会话没有给出报告。" else ""
            }
            return if (report.isEmpty()) "[$status]" else "[$status]\n$report"
        }

        // A native checkpoint can truncate the current input even when the ACP message itself fits.
        // Count all groups before opening: later groups share the same conversation and token budget.
        internal inline fun needsFreshAgySession(
            cli: ConversationCliSession,
            groups: List<List<UIMessage>>,
            deliveryBytes: Long,
            imageBytes: Int,
            compactThreshold: Int? = null,
            priorBytes: () -> Long = { 0L },
        ): Boolean {
            if (cli.lastPromptTokens == null) return false
            var bytes = deliveryBytes
            for (group in groups) {
                for ((index, message) in group.withIndex()) {
                    if (index > 0) bytes += 2
                    bytes += StewardRow.requestText(message).utf8Size()
                    if (message.parts.any { it is UIMessagePart.Image }) bytes += imageBytes
                }
            }
            val model = cli.modelId ?: cli.configValues["model"] ?: cli.lastPromptModel
            if (!cli.shouldProtectHistory(model, bytes, compactThreshold)) return false
            val budget = agyCheckpointBudget(model, compactThreshold)
            return bytes >= budget || bytes + priorBytes() >= budget
        }

        /**
         * Splits an `agy` turn's feeds and inbox requests into sequential prompts:
         * - multi-chunk feeds send intermediate chunks alone with the "reply 收到" suffix;
         * - a direct text command gets its own prompt, preserving the source label and history guide.
         */
        internal fun buildAgyPromptGroups(
            feeds: List<StewardRow>,
            requests: List<StewardRow>,
        ): List<Pair<List<StewardRow>, Boolean>> {
            val out = mutableListOf<Pair<List<StewardRow>, Boolean>>()
            val pendingNormal = mutableListOf<StewardRow>()
            if (feeds.size > 1) {
                feeds.dropLast(1).forEachIndexed { index, row ->
                    val feedRow = row as StewardRow.Feed
                    out += listOf(StewardRow.Feed("${feedRow.chunk}\n\n（主会话更新第 ${index + 1}/${feeds.size} 段，后面还有。先只回复「收到」，不要调用工具）",
                        intermediate = true, sources = feedRow.sources)) to false
                }
                pendingNormal += feeds.last()
            } else {
                pendingNormal += feeds
            }
            var bytes = pendingNormal.sumOf { (it as StewardRow.Feed).chunk.toByteArray().size }
            fun sendPending(more: Boolean = false) {
                if (pendingNormal.isEmpty()) return
                if (more) pendingNormal += StewardRow.Feed("（后面还有材料。先只回复「收到」，不要调用工具。）", intermediate = true)
                out += pendingNormal.toList() to false
                pendingNormal.clear()
                bytes = 0
            }
            requests.forEach { row ->
                val request = row as StewardRow.Request
                if (request.source == Source.STEWARD_VIEW && request.images.isEmpty() &&
                    CliInput.slashName(request.text) in CliInput.agyTextCommands &&
                    request.text.toByteArray().size <= StewardFeed.CHUNK_BYTES - 1024
                ) {
                    sendPending()
                    out += listOf(row) to true
                } else {
                    request.parts(StewardFeed.CHUNK_BYTES - 1024).forEach { chunk ->
                        // Account for the source label and separators, even in a batch of many short notes.
                        val size = chunk.text.toByteArray().size + 128
                        if (bytes + size > StewardFeed.CHUNK_BYTES) sendPending(more = true)
                        pendingNormal += chunk
                        bytes += size
                    }
                }
            }
            sendPending()
            return out
        }

        /** One assistant message of a turn's reply (the loop keeps a turn's steps in one message). */
        private fun merge(messages: List<UIMessage>): UIMessage = when (messages.size) {
            0 -> UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
            1 -> messages.first()
            else -> messages.last().copy(parts = messages.flatMap { it.parts })
        }

        private fun withUnansweredTools(message: UIMessage, text: String) = message.copy(
            parts = message.parts.map { part ->
                if (part is UIMessagePart.Tool && !part.isExecuted) part.copy(output = listOf(UIMessagePart.Text(text))) else part
            },
        )

        private fun JsonObject.withRunId(runId: String) = JsonObject(this + (RUN_ID_KEY to JsonPrimitive(runId)))

        private fun JsonElement.stringArg(name: String): String =
            ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    }
}

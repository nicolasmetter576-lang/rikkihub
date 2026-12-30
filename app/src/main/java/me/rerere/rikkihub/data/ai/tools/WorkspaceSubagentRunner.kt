package me.rerere.rikkihub.data.ai.tools

import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageTag
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.core.ToolProgressException
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.SubagentMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.data.ai.GenerationAttemptProtocolException
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.GenerationEventObserver
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.GenerationRunStats
import me.rerere.rikkihub.data.ai.replaceToolProgressMetadata
import me.rerere.rikkihub.data.ai.rollbackProtocolFailedAttempt
import me.rerere.rikkihub.data.ai.subagentCompletionReason
import me.rerere.rikkihub.data.ai.toChatToolSnapshot
import me.rerere.rikkihub.data.ai.transcriptForStats
import me.rerere.rikkihub.data.ai.withBuiltinConcurrency
import me.rerere.rikkihub.data.ai.mapTools
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeSubagentGrantElement
import me.rerere.rikkihub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkihub.data.board.WorkKind
import me.rerere.rikkihub.data.board.completedApiTurn
import me.rerere.rikkihub.data.board.withCollaborationContext
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.mainPromptText
import me.rerere.rikkihub.data.model.withMainPromptText
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.service.ContextRun
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import kotlinx.serialization.json.JsonArray
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

private const val TAG = "WorkspaceSubagentRunner"

/** v2 adds full messages/statistics; v3 adds optional preset identity and safe startup config. */
const val SUBAGENT_LOG_VERSION = 3

/** 运行中写日志/发 metadata 的最小间隔, 避免每个流式 chunk 都整文件重写 */
internal const val SUBAGENT_PROGRESS_FLUSH_INTERVAL_MS = 1500L

/** 子代理运行日志保留时长 (30 天), 写新日志时顺手按 mtime 清理 */
internal const val SUBAGENT_RUN_TTL_MILLIS = 30L * 24 * 60 * 60 * 1000

private const val SUBAGENT_ACTIVE_PROTECT_MILLIS = 5L * 60 * 1000

/** 非工作区工具仅接受宿主按当前助手授权构建的原始工具，不能复用工作区的免批路径。 */
private fun Map<SpecialistCapability, List<Tool>>.grantedTools(
    parent: Assistant,
): List<Tool> = flatMap { (capability, candidates) ->
    candidates.filter { tool ->
        tool.workspaceIdentity == null && when (capability) {
            SpecialistCapability.MEMORY_READ ->
                parent.enableMemory && (tool.name == MemoryToolNames.READ || tool.name == MemoryToolNames.LIST)
            SpecialistCapability.MEMORY_WRITE -> parent.enableMemory && tool.name in MemoryToolNames.WRITES
            SpecialistCapability.WEB_AND_EXTERNAL ->
                (parent.enableWebSearch && (tool.name == BuiltinToolIds.SEARCH_WEB || tool.name == BuiltinToolIds.SCRAPE_WEB)) ||
                    (parent.mcpServers.isNotEmpty() && tool.name.startsWith("mcp__"))
            else -> false
        } && !tool.needsApproval(JsonObject(emptyMap()))
    }
}

internal fun Map<SpecialistCapability, List<Tool>>.forIndependentReview(): Map<SpecialistCapability, List<Tool>> =
    filterKeys { it == SpecialistCapability.WEB_AND_EXTERNAL }.mapValues { (_, tools) ->
        tools.filter { it.name == BuiltinToolIds.SEARCH_WEB || it.name == BuiltinToolIds.SCRAPE_WEB }
    }

class WorkspaceSubagentRunner(
    private val generationHandler: GenerationLoop,
    /** 测试注入点: 生产由次构造包装 `settingsStore.settingsFlow::value` */
    private val settingsProvider: () -> Settings,
    private val reminderTransformer: InputMessageTransformer,
    private val context: Context,
    private val maxSteps: Int = SUBAGENT_DEFAULT_STEPS,
    /**
     * 测试注入点: running 快照的节流间隔。测试可传 0 让每个 Messages chunk
     * 都发布快照; 生产保持 [SUBAGENT_PROGRESS_FLUSH_INTERVAL_MS] 不变。
     */
    private val progressFlushIntervalMs: Long = SUBAGENT_PROGRESS_FLUSH_INTERVAL_MS,
) {
    /**
     * 生产构造: 直接使用 [SettingsStore.settingsFlow] 的当前值。
     */
    constructor(
        generationHandler: GenerationLoop,
        settingsStore: SettingsStore,
        reminderTransformer: InputMessageTransformer,
        context: Context,
        maxSteps: Int = SUBAGENT_DEFAULT_STEPS,
        progressFlushIntervalMs: Long = SUBAGENT_PROGRESS_FLUSH_INTERVAL_MS,
    ) : this(
        generationHandler = generationHandler,
        settingsProvider = { settingsStore.settingsFlow.value },
        reminderTransformer = reminderTransformer,
        context = context,
        maxSteps = maxSteps,
        progressFlushIntervalMs = progressFlushIntervalMs,
    )

    suspend fun run(
        parentAssistant: Assistant,
        parentModel: Model,
        cwd: String?,
        allowContext: Boolean,
        subagentModelId: String?,
        args: JsonElement,
        childTools: List<Tool>,
        toolContext: ToolExecutionContext? = null,
        /**
         * child 工具快照来源：非 null 时每个 provider 请求/网络重试
         * 都重取一份 WorkspaceToolSnapshot（重读 DB 的 enablement/READY），
         * child 继承最新禁用集合；null = 固定 childTools（旧行为，派发时刻
         * 装配一次）。提供者返回 null 表示工作区已不可用 → 运行失败。
         */
        childToolSnapshotProvider: (suspend () -> WorkspaceToolSnapshot?)? = null,
        /** Frozen, workspace-owned role selected by the request closure; never model-supplied config. */
        preset: WorkspaceSubagentPreset? = null,
        /** 父生成的提示词模板。 */
        texts: PromptTexts = PromptTexts.ORIGINAL_EN,
        /** 每次取快照都重新授权。调用方核对外部服务、工具身份并处理每次审批。 */
        additionalTools: (suspend () -> Map<SpecialistCapability, List<Tool>>)? = null,
        workerTools: (suspend (Model) -> List<Tool>)? = null,
        parentConversationId: Uuid? = null,
        dispatchCurrent: () -> Boolean = { true },
        subagentCliEffort: String? = null,
        approveWorkspace: (suspend (String, String, JsonElement) -> Boolean)? = null,
    ): List<UIMessagePart> {
        if (!dispatchCurrent()) return failParts("unavailable", "Subagent dispatch settings changed.", null)
        val parsed = parseSubagentArgs(args, allowContext)
        if (parsed is SubagentParseResult.Fail) {
            return failParts(parsed.status, parsed.message, title = null)
        }
        val request = (parsed as SubagentParseResult.Ok).args
        if (request.agent != (preset?.key ?: WorkspaceSubagentPresets.DEFAULT_AGENT)) {
            return failParts("unavailable", "Selected subagent preset is unavailable", request.description)
        }
        if (preset != null) {
            if (!preset.enabled || preset.builtinKind != null || runCatching { WorkspaceSubagentPresets.validate(preset) }.isFailure) {
                return failParts("unavailable", "Selected subagent preset is unavailable", request.description)
            }
            if (args is JsonObject && "context" in args && (!allowContext || !preset.acceptContext)) {
                return failParts("error", "Context is not allowed for this subagent preset", request.description)
            }
        }
        val specialist = currentCoroutineContext()[SpecialistRun]
        val work = currentCoroutineContext()[WorkRun]?.takeIf {
            it.task.role == "subagent" || it.task.role.startsWith("expert:")
        }
        if (work != null && work.task.role != preset.workerRole()) {
            return failParts("unavailable", "The assigned role no longer matches this worker.", request.description, toolContext)
        }
        val independent = work?.task?.independent == true
        val ownerId = parentConversationId ?: currentCoroutineContext()[ContextRun]?.conversationId
        val role = "expert:${preset?.libraryPresetId ?: preset?.id ?: GENERIC_EXPERT_ID}"
        val policy = ownerId?.let { ContextJournal.policy(it, role) } ?: ContextPolicy()
        specialist?.requireCurrent?.invoke()
        val settings = settingsProvider()
        val model = (if (preset == null) {
            resolveSubagentModel(
                settings, settings.findModelById(parentModel.id) ?: parentModel, subagentModelId,
                requiresTools = false,
            )
                ?.takeIf { it.findProvider(settings.providers, checkOverwrite = false).acceptsSavedSelection &&
                    it.findProvider(settings.providers).acceptsSavedSelection }
        } else availableSubagentPresetModel(settings, parentModel, subagentModelId, preset,
            checkConfig = false, requiresTools = false))
            ?: return failParts(
                status = "model_unavailable",
                message = if (preset != null) {
                    "The selected specialist's chat model or provider is unavailable."
                } else if (subagentModelId.isNullOrBlank()) {
                    "The parent chat model cannot use tools, so a subagent cannot run."
                } else {
                    "Configured subagent model is missing or cannot use tools."
                },
                title = request.description,
            )

        if (preset != null) {
            presetModelConfigConflict(model, preset)?.let { conflict ->
                return failParts("config_invalid", conflict, request.description)
            }
        }

        val grant = currentCoroutineContext()[CodemodeSubagentGrantElement]
        val workspaceId = parentAssistant.workspaceId?.toString()
        if (grant != null && workspaceId != null && grant.workspaceId != workspaceId) {
            return failParts("unavailable", "The script is bound to a different workspace.", request.description)
        }
        val writable = grant?.hasWritePermit != false
        val collaboration = if (work != null && isToolCapableChatModel(model)) {
            workerTools?.invoke(model) ?: work.communicationTools(settings, parentAssistant)
        } else emptyList()
        val fixed = if (childToolSnapshotProvider == null) {
            val tools = childTools.subagentWorkspaceTools(
                preset, grant?.allowedStableIds, grant?.workspaceId ?: workspaceId, writable, independent,
            )
            ChatToolSnapshot(tools, buildToolBindings(tools), texts = texts, globalTexts = texts)
        } else null
        suspend fun snapshot(): ChatToolSnapshot {
            check(dispatchCurrent()) { "Subagent dispatch settings changed." }
            specialist?.requireCurrent?.invoke()
            if (!isToolCapableChatModel(model)) return ChatToolSnapshot(emptyList(), emptyMap(), texts = texts, globalTexts = texts)
            val base = fixed ?: run {
                val slice = childToolSnapshotProvider!!.invoke()
                    ?: error("Workspace is not available for subagent child tools")
                val expectedId = grant?.workspaceId ?: workspaceId
                check(expectedId == null || expectedId == slice.capabilities.workspaceId) {
                    "The child tool snapshot belongs to a different workspace."
                }
                slice.forSubagent(preset, grant?.allowedStableIds, writable, independent).toChatToolSnapshot()
            }
            val workspace = base.mapTools { tool ->
                val gated = tool.withWorkerApproval { id, input ->
                    val approved = grant != null || approveWorkspace?.invoke(preset?.name ?: request.description ?: "General", id, input) == true
                    if (approved) {
                        check(dispatchCurrent()) { "Subagent dispatch settings changed." }
                        specialist?.requireCurrent?.invoke()
                    }
                    approved
                }
                specialist?.authorized(gated) ?: gated
            }.withBuiltinConcurrency(settingsProvider().toolExecution)
            val extra = if (additionalTools != null && grant == null && isToolCapableChatModel(model)) {
                val issued = additionalTools()
                val access = if (independent) issued.forIndependentReview() else issued
                access.grantedTools(parentAssistant) + specialist?.boardTools.orEmpty()
            } else emptyList()
            if (extra.isEmpty() && collaboration.isEmpty()) return policy.filter(workspace)
            val tools = workspace.tools + extra + collaboration
            check(tools.map { it.name }.distinct().size == tools.size)
            return policy.filter(workspace.copy(tools = tools, bindings = buildToolBindings(tools)))
        }
        val initial = if (specialist != null || !isToolCapableChatModel(model) || work?.target?.lookupVersion != null) {
            snapshot()
        } else null

        val hasWorkspace = initial?.tools?.any { it.workspaceIdentity != null }
            ?: fixed?.tools?.isNotEmpty() ?: preset.allowsWorkspaceTool(BuiltinToolIds.WORKSPACE_READ_FILE)

        // 每次执行独立的运行 id / 日志文件, 并发或重试互不覆盖
        val logId = specialist?.runId ?: Uuid.random().toString()
        work?.let { it.ledger.linkRecord(it.task, "SUBAGENT_LOG", logId) }
        val guestLogPath = "/${FileFolders.SUBAGENT_RUNS}/$logId.json"
        val startedAtNanos = System.nanoTime()
        val startedAtEpochMs = System.currentTimeMillis()
        fun elapsedNow(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos)

        val base = if (hasWorkspace) SUBAGENT_WORKER_PREAMBLE else SPECIALIST_WORKER_PREAMBLE
        val preamble = buildString {
            append(specialist?.preamble(base, agy = false) ?: base)
            if (independent && initial?.tools?.any { it.workspaceIdentity?.stableId == BuiltinToolIds.BASH } == true) {
                append(INDEPENDENT_COMMAND_REVIEW)
            }
        }
        val inherited = if (parentAssistant.chatModelId == null)
            parentAssistant.copy(chatCliEffort = settings.chatEffort(parentAssistant)) else parentAssistant
        val workerParent = if (hasWorkspace) inherited else inherited.withWorkspace(null)
        val baseWorker = if (preset != null) presetWorkerAssistant(workerParent, model, preset, preamble)
            else stripWorkerAssistant(workerParent, preamble).copy(
                chatModelId = model.id,
                chatCliEffort = if (subagentModelId.isNullOrBlank()) settings.chatEffort(parentAssistant) else subagentCliEffort,
                reasoningLevel = ReasoningLevel.AUTO,
                streamOutput = true,
            )
        val worker = if (policy.prompt == null && policy.variables.isEmpty() && "role/prompt" !in policy.temporary) baseWorker else
            baseWorker.withMainPromptText(policy.instructions(baseWorker.mainPromptText))
        val runMaxSteps = preset?.maxSteps ?: maxSteps
        // Safe startup snapshot only: no model custom bodies, credentials or raw headers.
        val generationConfig = buildJsonObject {
            worker.temperature?.let { put("temperature", it) }
            worker.topP?.let { put("top_p", it) }
            worker.maxTokens?.let { put("max_tokens", it) }
            put("reasoning_level", worker.reasoningLevel.name)
            put("context_message_limit", worker.contextMessageLimit)
            put("max_steps", runMaxSteps)
            put("stream_output", worker.streamOutput)
        }
        val assignment = UIMessage.user(specialist?.prompt(request) ?: buildSubagentUserMessage(request))
        val lookup = if (work?.target?.lookupVersion != null && initial?.isCurrent?.invoke() == true) {
            val fits = me.rerere.rikkihub.service.WorkLookup.budget(
                model, worker.maxTokens, worker.mainPromptText + initial.workspaceCapabilities?.reminderPrompt.orEmpty(),
                listOf(assignment), initial.tools,
            )
            work.assignmentLookup(initial.tools, allowContext && preset?.acceptContext != false, fits)
        } else null
        val userMessage = if (lookup == null) assignment else assignment.copy(parts = assignment.parts + UIMessagePart.Text(lookup))
        val startingMessages = if (work?.resuming == true) {
            val prior = work.ledger.historyMessages(work.task)
            val suppliedAfterCompletion = work.task.draftId != null && work.events.any { it.kind == WorkKind.INSTRUCTION }
            check(prior != null || work.task.attempt == 1 || suppliedAfterCompletion) {
                "找不到上次工具批的回执。已保留原任务，未重新执行。"
            }
            work.withResults(prior ?: listOf(userMessage))
        } else listOf(userMessage)
        var transcript = startingMessages
        // 本次运行的会话标识, 透传给生成循环; 协议失败 descriptor 据此校验任务归属
        val runConversationId = Uuid.random()
        // 事件驱动统计: 每个成功 provider 步一次 StepFinished, 与合并后的
        // assistant 消息条数无关。所有出口 (结果 JSON / 运行中 metadata / v2 日志
        // / 取消恢复) 都读这一份口径。
        val runStats = GenerationRunStats()
        var end: GenerationChunk.GenerationEnd? = null
        var lastStep: GenerationChunk.StepFinished? = null
        var status = "ok"
        var error: String? = null
        var lastFlushNanos = 0L

        fun buildResult(
            resultStatus: String,
            resultError: String?,
            completedAt: Long?,
            completionReason: String? = resultStatus,
        ): SubagentRunResult {
            // 统计剔除「未真实执行」的占位结果（unavailable/outcome_unknown）：
            // 不冒充工具使用，也不计入 edited_paths。
            val visible = specialist?.transcript(transcript, resultStatus) ?: transcript
            val (toolsUsed, editedPaths) = collectSubagentStats(
                transcriptForStats(JsonInstant, visible),
                resultStatus == "step_limit",
            )
            val summary = if (resultStatus == "running") "" else if (specialist != null && resultError != null) {
                resultError
            } else lastAssistantText(visible).ifBlank {
                resultError ?: "The subagent finished without a text report."
            }
            // 快照读多个字段, 与 eventsObserver 写入并发时也不会拿到撕裂视图
            val statsSnapshot = runStats.snapshot()
            return SubagentRunResult(
                status = resultStatus,
                summary = summary,
                toolsUsed = toolsUsed,
                editedPaths = editedPaths,
                truncated = false,
                logPath = guestLogPath,
                stepCount = statsSnapshot.stepCount,
                title = request.description ?: request.prompt.replace("\n", " ").trim().take(80),
                error = resultError,
                modelId = model.modelId,
                elapsedMs = elapsedNow(),
                totalTokens = statsSnapshot.totalTokens,
                startedAtEpochMs = startedAtEpochMs,
                completedAtEpochMs = completedAt,
                // running 阶段不给出终态判断; 终态取生成循环的真实结束原因
                completionReason = if (resultStatus == "running") null else completionReason,
                presetId = preset?.id,
                presetKey = preset?.key,
                presetName = preset?.name,
                presetRevision = preset?.executionRevision,
                runId = specialist?.runId,
                resumedFromRunId = specialist?.resumedFromRunId,
                capabilities = specialist?.capabilities,
            )
        }

        suspend fun persist(result: SubagentRunResult) = withContext(Dispatchers.IO) {
            runCatching {
                val content = writeSubagentLogFile(
                    dir = File(context.filesDir, FileFolders.SUBAGENT_RUNS),
                    logId = logId,
                    request = request,
                    transcript = specialist?.transcript(transcript, result.status) ?: transcript,
                    result = if (work == null) result else result.copy(runId = logId),
                    workerSystemPrompt = worker.mainPromptText,
                    generationConfig = generationConfig,
                    modelConfigId = model.id.toString(),
                    preamble = preamble,
                )
                if (result.status == "ok") specialist?.remember(content)
            }.onFailure { Log.w(TAG, "write subagent log failed", it) }
        }

        // 运行中限频推进；首次请求之前也发布一次，等待首 token 时即可查看/取消。
        suspend fun flushProgress(force: Boolean) {
            val now = System.nanoTime()
            if (!force && TimeUnit.NANOSECONDS.toMillis(now - lastFlushNanos) < progressFlushIntervalMs) {
                return
            }
            lastFlushNanos = now
            specialist?.requireCurrent?.invoke()
            if (work != null) work.checkpoint(lastAssistantText(transcript))
            val result = buildResult("running", null, completedAt = null, completionReason = null)
            // 先关联日志路径，再写文件；即使首次 IO 期间取消也不会遗失入口。
            toolContext?.publishMetadata(result.toSubagentMetadata().toMetadata())
            persist(result)
        }

        try {
            flushProgress(force = true)
            withCollaborationContext(ownerId, role, listOfNotNull(toolContext?.messageId), false) { record ->
                record?.add("prompt", preset?.name ?: "General", worker.mainPromptText, logId)
                record?.addSource("prompt", preset?.name ?: "General", worker.mainPromptText, "role/prompt", baseWorker.mainPromptText, "role/$role")
                record?.add("history", "任务", userMessage.toText(), logId)
                generationHandler.generateTextObserved(
                    promptTexts = texts,
                    settings = settings,
                    model = if (hasWorkspace && preset == null) model
                        else model.copy(tools = emptySet()),
                    messages = startingMessages,
                    inputTransformers = if (hasWorkspace && fixed == null) listOf(reminderTransformer) else emptyList(),
                    outputTransformers = emptyList(),
                    assistant = worker,
                    memories = emptyList(),
                    tools = emptyList(),
                    toolSnapshotProvider = {
                        snapshot().also {
                            check(it.tools.isEmpty() || isToolCapableChatModel(model)) {
                                "The selected specialist model cannot use the enabled tools."
                            }
                        }
                    },
                    maxSteps = runMaxSteps,
                    processingStatus = MutableStateFlow(null),
                    conversationSystemPrompt = null,
                    conversationId = runConversationId,
                    archiveConversationId = ownerId,
                    workspaceCwd = cwd.takeIf { hasWorkspace },
                    exposeUpload = hasWorkspace,
                    // 统计走生产侧观测口: flowOn 的 channel 在上游抛错时会丢弃
                    // 在途事件, collect 端靠不住; observer 在生产协程内同步收到
                    // StepFinished/GenerationEnd, 与真实生产顺序一致。observer 只
                    // 做轻量统计 (synchronized 内存记账), 不做 IO。
                    eventsObserver = GenerationEventObserver(runStats::onChunk),
                    usageTag = UsageTag(UsageSource.SUBAGENT, assistantId = parentAssistant.id, codexOwner = ownerId),
                ).collect { chunk ->
                    check(dispatchCurrent()) { "Subagent dispatch settings changed." }
                    when (chunk) {
                        is GenerationChunk.Messages -> {
                            transcript = chunk.messages
                            flushProgress(force = false)
                        }

                        is GenerationChunk.StepFinished -> lastStep = chunk
                        is GenerationChunk.GenerationEnd -> end = chunk
                        is GenerationChunk.ToolBatchCompleted -> chunk.decision.complete(null)
                    }
                }
            }
            if (work?.waiting == true) {
                work.checkpoint(lastAssistantText(transcript))
                val parked = buildResult("waiting", null, completedAt = null)
                persist(parked)
                return resultParts(parked)
            }
            // 终态由生成循环事件决定, 不再从 merged assistant 条数反推。
            when (runStats.snapshot().endReason) {
                GenerationChunk.GenerationEnd.Reason.STEP_LIMIT -> {
                    status = "step_limit"
                    error = "Subagent stopped after $runMaxSteps steps."
                }

                // 子代理工具全部免审批, 正常不应出现; 防御性映射为 error 而不是伪造 ok。
                GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL -> {
                    status = "error"
                    error = "Subagent paused unexpectedly waiting for tool approval."
                }

                // COMPLETED 只代表最后一步纯文本自然结束, 不附带任务成败判断。
                // null 理论上不可达 (正常循环退出必有一次 GenerationEnd), 按 completed 处理。
                GenerationChunk.GenerationEnd.Reason.COMPLETED, null -> if (specialist != null) {
                    check(transcript.lastOrNull()?.let { completedApiTurn(end, lastStep, it) } == true)
                    specialist.complete(transcript)?.let {
                        status = "error"
                        error = it
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            // 协程已取消: 只完成日志 IO，绝不向外层 Flow 再发射。
            val result = buildResult(
                resultStatus = "cancelled",
                // The exception text is coroutine internals ("LazyStandaloneCoroutine was cancelled"),
                // not something to show the user or feed back to the model.
                resultError = "Subagent was cancelled.",
                completedAt = System.currentTimeMillis(),
                completionReason = "cancelled",
            )
            withContext(NonCancellable) {
                persist(result)
                work?.checkpoint(lastAssistantText(transcript))
            }
            throw cancelled
        } catch (failure: Throwable) {
            // 协议失败 attempt 的权威清理: flowOn 上抛时在途 Messages 事件可能已丢,
            // 不能依赖 collect 端见过的状态 —— 按 descriptor 把 transcript 中同 id
            // 消息恢复为 attempt 开始前的 baseMessage (未发布过则 no-op), 日志/messages
            // 落盘只含已验证的先前成功步, 不留半截工具 part。会话 id 校验任务归属。
            if (failure is GenerationAttemptProtocolException &&
                (failure.conversationId == null || failure.conversationId == runConversationId)
            ) {
                transcript = transcript.rollbackProtocolFailedAttempt(failure)
            }
            if (failure is ToolProgressException) {
                withContext(NonCancellable) {
                    persist(
                        buildResult(
                            "interrupted",
                            "Progress delivery was interrupted.",
                            System.currentTimeMillis(),
                            completionReason = "interrupted",
                        )
                    )
                }
                throw failure
            }
            if (work != null) {
                work.checkpoint(lastAssistantText(transcript))
                if (work.waiting) {
                    throw failure
                }
            }
            status = "error"
            error = if (specialist == null) failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
                else "The specialist could not finish. Check its current permissions and model, then retry."
        }

        val result = buildResult(
            status,
            error,
            completedAt = System.currentTimeMillis(),
            completionReason = if (specialist != null && status != "ok") status
                else runStats.snapshot().endReason?.subagentCompletionReason ?: status,
        )
        // 即使在生成刚结束时取消，也先留下已完成的真实终态供收尾逻辑恢复。
        withContext(NonCancellable) { persist(result) }
        // 终态强制发布, 让卡片从 running 收敛到准确终态; 若此刻协程被取消,
        // emit 会抛 CancellationException, 属预期收尾语义
        toolContext?.publishMetadata(result.toSubagentMetadata().toMetadata())
        if (work != null && status == "ok") {
            work.original(lastAssistantText(specialist?.transcript(transcript, status) ?: transcript))
            return resultParts(result)
        }
        return specialistResultParts(result) { specialist?.transcript(transcript, status) ?: transcript }
    }
}

// The caller publishes the original report separately from the compact card.
internal fun specialistResultParts(result: SubagentRunResult, visible: () -> List<UIMessage>): List<UIMessagePart> {
    if (result.status != "ok" || !result.truncated) return resultParts(result)
    val full = result.copy(summary = lastAssistantText(visible()), truncated = false)
    return listOf(UIMessagePart.Text(encodeSubagentResult(full).toString(), result.toSubagentMetadata().toMetadata()))
}

fun resultParts(result: SubagentRunResult): List<UIMessagePart> {
    val json = encodeSubagentResult(result)
    return listOf(
        UIMessagePart.Text(
            text = json.toString(),
            metadata = result.toSubagentMetadata().toMetadata(),
        )
    )
}

internal suspend fun failParts(
    status: String,
    message: String,
    title: String?,
    toolContext: ToolExecutionContext? = null,
): List<UIMessagePart> {
    val result = SubagentRunResult(
        status = status,
        summary = message,
        toolsUsed = emptyList(),
        editedPaths = emptyList(),
        truncated = false,
        logPath = "",
        stepCount = 0,
        title = title ?: "subagent",
        error = message,
        elapsedMs = 0,
        completedAtEpochMs = System.currentTimeMillis(),
    )
    toolContext?.publishMetadata(result.toSubagentMetadata().toMetadata())
    return resultParts(result)
}

/**
 * 原子写子代理运行日志 (tmp + rename), 并把同一目录里过期日志按 mtime 清理。
 * 日志 IO 整体 best-effort, 由调用方包 runCatching。
 */
internal fun writeSubagentLogFile(
    dir: File,
    logId: String,
    request: SubagentArgs,
    transcript: List<UIMessage>,
    result: SubagentRunResult,
    workerSystemPrompt: String? = null,
    generationConfig: JsonObject? = null,
    modelConfigId: String? = null,
    preamble: String = SUBAGENT_WORKER_PREAMBLE,
): String {
    dir.mkdirs()
    val content = JsonInstant.encodeToString(subagentLogObject(request, transcript, result,
        workerSystemPrompt, generationConfig, modelConfigId, preamble))
    val target = File(dir, "$logId.json")
    val tmp = File(dir, "$logId.json.tmp")
    tmp.writeText(content)
    if (!tmp.renameTo(target)) {
        tmp.delete()
        throw IOException("Could not atomically replace subagent log")
    }
    // 清理不在流式热路径中进行。
    if (result.status != "running") pruneStaleSubagentLogs(dir, protectFileName = target.name)
    return content
}

/** 按 mtime 清理过期运行日志与孤儿 .tmp, 并执行目录容量 LRU 淘汰 */
internal fun pruneStaleSubagentLogs(
    dir: File,
    nowMillis: Long = System.currentTimeMillis(),
    ttlMillis: Long = SUBAGENT_RUN_TTL_MILLIS,
    maxTotalBytes: Long = 64L * 1024 * 1024,
    protectFileName: String? = null,
) {
    val cutoff = nowMillis - ttlMillis
    val activeCutoff = nowMillis - SUBAGENT_ACTIVE_PROTECT_MILLIS
    runCatching {
        val entries = dir.listFiles() ?: return@runCatching
        val remaining = ArrayList<Triple<File, Long, Long>>(entries.size)
        for (file in entries) {
            if (!file.isFile) continue
            val mtime = file.lastModified()
            if (file.name.endsWith(".tmp")) {
                val staleTmp = (protectFileName == null && mtime < nowMillis) || mtime < activeCutoff || mtime < cutoff
                if (staleTmp && !file.delete()) {
                    Log.w(TAG, "pruneStaleSubagentLogs: failed to delete ${file.name}")
                }
                continue
            }
            if (file.name != protectFileName && mtime < cutoff) {
                if (!file.delete()) {
                    Log.w(TAG, "pruneStaleSubagentLogs: failed to delete ${file.name}")
                }
                continue
            }
            if (file.extension == "json") {
                remaining += Triple(file, mtime, file.length())
            }
        }
        var totalBytes = remaining.sumOf { it.third }
        if (totalBytes > maxTotalBytes) {
            remaining.sortWith(compareBy<Triple<File, Long, Long>> { it.second }.thenBy { it.first.name })
            for ((file, mtime, size) in remaining) {
                if (totalBytes <= maxTotalBytes) break
                if (file.name == protectFileName || mtime >= activeCutoff) continue
                if (file.delete()) {
                    totalBytes -= size
                } else {
                    Log.w(TAG, "pruneStaleSubagentLogs: failed to evict ${file.name}")
                }
            }
        }
    }.onFailure { Log.w(TAG, "pruneStaleSubagentLogs failed", it) }
}

/**
 * 把日志里仍是 running 的 run 标记为 interrupted (进程被杀/崩溃的兜底收尾)。
 * 返回是否修改了文件。
 */
internal fun markSubagentLogInterrupted(
    file: File,
    nowMillis: Long = System.currentTimeMillis(),
    status: String = "interrupted",
): Boolean {
    val obj = runCatching {
        JsonInstant.parseToJsonElement(file.readText()) as? JsonObject
    }.getOrNull() ?: return false
    if (obj["status"]?.jsonPrimitive?.content != "running") return false
    val backfilledTranscript = if ("transcript" !in obj) {
        obj["messages"]?.let { rawMessages ->
            runCatching { JsonInstant.decodeFromJsonElement<List<UIMessage>>(rawMessages) }.getOrNull()
        }?.let(::buildLegacyTranscriptJson)
    } else null
    val patched = JsonObject(
        obj + buildJsonObject {
            put("status", status)
            put("error", "Subagent run was interrupted before it could finish.")
            put("completed_at_epoch_ms", nowMillis)
            obj["started_at_epoch_ms"]?.jsonPrimitive?.longOrNull?.let { started ->
                put("elapsed_ms", (nowMillis - started).coerceAtLeast(0))
            }
            backfilledTranscript?.let { put("transcript", it) }
        }
    )
    val tmp = File(file.parentFile, "${file.name}.tmp")
    tmp.writeText(JsonInstant.encodeToString(patched))
    if (!tmp.renameTo(file)) {
        tmp.delete()
        throw IOException("Could not atomically finalize subagent log")
    }
    return true
}

/** 启动时对日志目录做一次 running->interrupted 清扫 */
internal fun markStaleRunningSubagentLogs(dir: File, nowMillis: Long = System.currentTimeMillis()): Int {
    // nowMillis 是本次进程启动时刻；后台扫描不得把启动后新创建的运行标成中断。
    val files = dir.listFiles()?.filter {
        it.isFile && it.extension == "json" && it.lastModified() < nowMillis
    } ?: return 0
    var patched = 0
    files.forEach { file ->
        // 进程停止后的离线时间不是执行耗时，冻结在最后一次持久化的时间。
        if (runCatching { markSubagentLogInterrupted(file, file.lastModified()) }.getOrDefault(false)) {
            patched++
        }
    }
    return patched
}

/** 在生成 job 已 join 后调用（IO 调度器）。优先恢复日志中的真实终态，避免取消覆盖刚完成的结果。 */
internal fun finishInterruptedSubagentTool(
    tool: UIMessagePart.Tool,
    logDir: File,
    nowMillis: Long = System.currentTimeMillis(),
): UIMessagePart.Tool? {
    var metadata = tool.metadataAs<SubagentMetadata>() ?: return null
    if (metadata.stepCount == null || metadata.status == null) return null
    val fileName = metadata.logPath?.removePrefix("/${FileFolders.SUBAGENT_RUNS}/")
    if (fileName != null && fileName.matches(Regex("[A-Za-z0-9_-]+\\.json"))) {
        runCatching {
            val file = File(logDir, fileName)
            if (file.canonicalFile.parentFile == logDir.canonicalFile && file.isFile) {
                markSubagentLogInterrupted(file, nowMillis, status = "cancelled")
                val log = JsonInstant.parseToJsonElement(file.readText()) as JsonObject
                val keys = mapOf(
                    "status" to "status", "summary" to "summary", "error" to "error",
                    "step_count" to "stepCount", "tools_used" to "toolsUsed",
                    "edited_paths" to "editedPaths", "model_id" to "modelId",
                    "elapsed_ms" to "elapsedMs", "total_tokens" to "totalTokens",
                    "started_at_epoch_ms" to "startedAtEpochMs",
                    "completed_at_epoch_ms" to "completedAtEpochMs",
                    "preset_id" to "presetId", "preset_key" to "presetKey",
                    "preset_name" to "presetName", "preset_revision" to "presetRevision",
                )
                val fields = keys.mapNotNull { (from, to) -> log[from]?.let { to to it } }.toMap()
                metadata = JsonInstant.decodeFromJsonElement(
                    JsonObject(metadata.toMetadata() + fields)
                )
            }
        }.onFailure { Log.w(TAG, "Could not recover interrupted subagent log", it) }
    }
    if (metadata.status == "running") {
        metadata = metadata.copy(
            status = "cancelled",
            error = "Generation cancelled by user before tool execution completed.",
            elapsedMs = metadata.startedAtEpochMs?.let { (nowMillis - it).coerceAtLeast(0) }
                ?: metadata.elapsedMs,
            completedAtEpochMs = nowMillis,
        )
    }
    val result = SubagentRunResult(
        status = metadata.status ?: "cancelled",
        summary = metadata.summary ?: metadata.error.orEmpty(),
        toolsUsed = metadata.toolsUsed,
        editedPaths = metadata.editedPaths,
        truncated = metadata.truncated ?: false,
        logPath = metadata.logPath.orEmpty(),
        stepCount = metadata.stepCount ?: 0,
        title = metadata.title ?: "subagent",
        error = metadata.error,
        modelId = metadata.modelId,
        elapsedMs = metadata.elapsedMs,
        totalTokens = metadata.totalTokens,
        startedAtEpochMs = metadata.startedAtEpochMs,
        completedAtEpochMs = metadata.completedAtEpochMs,
        presetId = metadata.presetId,
        presetKey = metadata.presetKey,
        presetName = metadata.presetName,
        presetRevision = metadata.presetRevision,
    )
    return tool.copy(
        output = resultParts(result),
        metadata = replaceToolProgressMetadata(tool.metadata, result.toSubagentMetadata().toMetadata()),
    )
}

private fun subagentLogObject(
    request: SubagentArgs,
    transcript: List<UIMessage>,
    result: SubagentRunResult,
    workerSystemPrompt: String? = null,
    generationConfig: JsonObject? = null,
    modelConfigId: String? = null,
    preamble: String,
): JsonObject = buildJsonObject {
    put("version", SUBAGENT_LOG_VERSION)
    workerSystemPrompt?.let { put("worker_system_prompt", it) }
    generationConfig?.let { put("generation_config", it) }
    modelConfigId?.let { put("model_config_id", it) }
    result.presetId?.let { put("preset_id", it) }
    result.presetKey?.let { put("preset_key", it) }
    result.presetName?.let { put("preset_name", it) }
    result.presetRevision?.let { put("preset_revision", it) }
    result.runId?.let {
        put("run_id", it)
        put("specialistKey", result.presetKey)
    }
    result.capabilities?.let { put("capabilities", JsonInstant.encodeToJsonElement(it.sorted())) }
    result.resumedFromRunId?.let { put("resumedFromRunId", it) }
    put("title", result.title)
    put("prompt", request.prompt)
    request.description?.let { put("description", it) }
    request.context?.let { put("context", it) }
    put("preamble", preamble)
    put("status", result.status)
    put("summary", result.summary)
    put("step_count", result.stepCount)
    result.error?.let { put("error", it) }
    result.modelId?.let { put("model_id", it) }
    result.elapsedMs?.let { put("elapsed_ms", it) }
    result.totalTokens?.let { put("total_tokens", it) }
    result.startedAtEpochMs?.let { put("started_at_epoch_ms", it) }
    result.completedAtEpochMs?.let { put("completed_at_epoch_ms", it) }
    result.completionReason?.let { put("completion_reason", it) }
    val encodedResult = encodeSubagentResult(result)
    put("tools_used", encodedResult["tools_used"]!!)
    put("edited_paths", encodedResult["edited_paths"]!!)
    // v2: 完整 UIMessage 列表, 保留 reasoning / 工具输入输出 / usage, 读端可直接渲染
    put("messages", JsonInstant.encodeToJsonElement(transcript))
    // 保留旧版可读 transcript 结构, 兼容只看 role/text/tools 的读取方; running 热路径省略
    if (result.status != "running") {
        put("transcript", buildLegacyTranscriptJson(transcript))
    }
}

private fun buildLegacyTranscriptJson(transcript: List<UIMessage>): JsonArray = buildJsonArray {
    transcript.forEach { message ->
        add(
            buildJsonObject {
                put("role", message.role.name)
                put("text", message.toText())
                val reasoning = message.parts.filterIsInstance<UIMessagePart.Reasoning>()
                    .joinToString("\n") { it.reasoning }
                if (reasoning.isNotBlank()) put("reasoning", reasoning)
                val tools = message.getTools()
                if (tools.isNotEmpty()) {
                    put(
                        "tools",
                        buildJsonArray {
                            tools.forEach { tool ->
                                add(
                                    buildJsonObject {
                                        put("name", tool.toolName)
                                        put("input", tool.input)
                                        val output = tool.output
                                            .filterIsInstance<UIMessagePart.Text>()
                                            .joinToString("\n") { it.text }
                                        if (output.isNotBlank()) put("output", output)
                                    }
                                )
                            }
                        }
                    )
                }
            }
        )
    }
}

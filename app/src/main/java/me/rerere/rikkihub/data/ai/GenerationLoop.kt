package me.rerere.rikkihub.data.ai

import me.rerere.ai.provider.usesInteractionsApi
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.data.projects.PROJECT_BOARD
import me.rerere.rikkihub.data.projects.ProjectDelivery
import me.rerere.rikkihub.data.projects.isProjectPart
import me.rerere.rikkihub.data.projects.withoutOldProjectCalls

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.service.StepSlotMap
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.AgyDispatch
import me.rerere.rikkihub.data.cli.AgyProviderAttempt
import me.rerere.rikkihub.data.cli.AntigravityCliInput
import me.rerere.rikkihub.data.cli.CliSourceException
import me.rerere.rikkihub.data.cli.CliInputTooLargeException
import me.rerere.rikkihub.data.cli.AntigravityCliProvider
import me.rerere.rikkihub.data.cli.agyFailureStopReason
import me.rerere.rikkihub.data.cli.cliRequestModel
import me.rerere.rikkihub.data.cli.hasVisibleAgyText
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.withAgyFacts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.yield
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.sum
import me.rerere.ai.core.Tool
import me.rerere.rikkihub.data.ai.tavern.TavernGeneration
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.core.ToolProgressException
import me.rerere.ai.core.mayRunInParallel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextRequestCapture
import me.rerere.ai.provider.defaultTextSessionId
import me.rerere.ai.provider.providers.google.StreamedArgumentsFallbackException
import me.rerere.ai.provider.AIAvatar
import me.rerere.ai.provider.providers.openai.CodexExplicitFailureException
import me.rerere.ai.provider.providers.openai.CodexExplicitFailureKind
import me.rerere.ai.provider.providers.openai.IMAGE_GENERATION_FAILED_FINISH_REASON as AI_IMAGE_GENERATION_FAILED_FINISH_REASON
import me.rerere.ai.provider.stream.CancelledRetentionPolicy
import me.rerere.ai.provider.stream.DEFAULT_STREAM_PREVIEW_COALESCE_MS
import me.rerere.ai.provider.stream.DEFAULT_STREAM_PREVIEW_SETTLE_MS
import me.rerere.ai.provider.stream.NetworkRetryPolicy
import me.rerere.ai.provider.stream.RateLimitRetryPolicy as AiRateLimitRetryPolicy
import me.rerere.ai.provider.stream.RateLimitedStatus as AiRateLimitedStatus
import me.rerere.ai.provider.stream.StreamAttemptCollector
import me.rerere.ai.provider.stream.StreamAttemptFailure
import me.rerere.ai.provider.stream.StreamAttemptOutcome
import me.rerere.ai.provider.stream.ToolStreamProtocolException
import me.rerere.ai.provider.stream.computeNetworkRetryDelayMs
import me.rerere.ai.provider.stream.computeRateLimitDelayMs
import me.rerere.ai.provider.stream.rateLimitedStatus as aiRateLimitedStatus
import me.rerere.ai.provider.stream.shouldRetryNetwork
import me.rerere.ai.util.CredentialSwitchObserver
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.isContextLengthError
import me.rerere.rikkihub.service.ChunkCompressionPlanner
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextRun
import me.rerere.rikkihub.service.ReplyAttempt
import me.rerere.rikkihub.service.inspectionText
import me.rerere.rikkihub.service.prepareChunkingInputs
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.classifyProviderFinishReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.shrinksCrowdedImages
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.isTemporaryImagePreview
import me.rerere.ai.ui.limitContext
import me.rerere.ai.ui.transformThinkTags
import me.rerere.ai.ui.withoutImageStageMetadata
import me.rerere.ai.ui.withoutTemporaryImagePreviews
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkihub.data.ai.transformers.MessageTransformer
import me.rerere.rikkihub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkihub.data.ai.transformers.VisualPass
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkihub.data.ai.transformers.transforms
import me.rerere.rikkihub.data.ai.transformers.visualTransforms
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.TOOL_REVIEW
import me.rerere.rikkihub.data.ai.tools.ToolReview
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.tools.matchesApprovalTarget
import me.rerere.rikkihub.data.ai.tools.refreshedReview
import me.rerere.rikkihub.data.ai.tools.review
import me.rerere.rikkihub.data.ai.tools.subagentString
import me.rerere.rikkihub.service.ToolChanges
import me.rerere.rikkihub.service.withToolResult
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeScriptReach
import me.rerere.rikkihub.data.mutation.MutationDomain
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.ai.tools.local.PseudoIo
import me.rerere.rikkihub.data.ai.tools.local.PseudoIoNames
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.rikkihub.data.ai.tools.EXTRA_FREEHAND_SHELL_IMPLEMENTATION_ID
import me.rerere.rikkihub.data.ai.tools.FREEHAND_BASH_IMPLEMENTATION_ID
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_BINDING_ID
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_IDENTITY
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_LABEL
import me.rerere.rikkihub.data.ai.tools.WorkspaceRouteResolution
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceBindingId
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceLabel
import me.rerere.rikkihub.data.ai.tools.specialistReadIds
import me.rerere.rikkihub.data.ai.tools.workspaceRoutingErrorParts
import me.rerere.rikkihub.service.closedPendingToolOutput
import me.rerere.rikkihub.service.isMidTurnAfterToolExecution
import me.rerere.rikkihub.service.isRetiredWorkspaceCall
import me.rerere.rikkihub.service.retiredWorkspaceToolNames
import me.rerere.ai.ui.TOOL_STEP_START_KEY
import me.rerere.ai.ui.markedAsStepStart
import me.rerere.common.prompt.PromptTexts
import me.rerere.common.prompt.PromptRegistry
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.ToolCategory
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.ToolReuseTarget
import me.rerere.rikkihub.data.ai.tools.ToolExecutionConfig
import me.rerere.rikkihub.data.ai.tools.resolveBuiltinToolId
import me.rerere.rikkihub.data.ai.tools.withProviderWireToolRenames
import me.rerere.rikkihub.data.codex.CodexProvider
import me.rerere.rikkihub.data.codex.CodexTask
import me.rerere.rikkihub.data.datastore.NetworkSetting
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.workspace.WorkspacePolicyCancellationException
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import me.rerere.rikkihub.data.workspace.isToolOutputTruncationExempt
import me.rerere.rikkihub.data.workspace.planToolOutputTruncation
import me.rerere.rikkihub.data.workspace.renderNotice
import me.rerere.rikkihub.data.workspace.upstreamCaptureTruncation
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkihub.data.model.MemoryFile
import me.rerere.rikkihub.data.ai.tavern.PreparedTurn
import me.rerere.rikkihub.data.freehand.FreehandBashExecutor
import me.rerere.rikkihub.data.freehand.FreehandEditDrop
import me.rerere.rikkihub.data.freehand.ManagedContext
import me.rerere.rikkihub.data.freehand.withFreehandEdit
import me.rerere.rikkihub.data.freehand.withFreehandContextTokens
import me.rerere.rikkihub.data.freehand.withFreehandNotes
import me.rerere.rikkihub.data.freehand.withRejectedContext
import me.rerere.rikkihub.data.ai.transformers.PreAssemblyTransformer
import me.rerere.rikkihub.data.model.legacyMainPrompt
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private const val TAG = "GenerationLoop"
private const val CLI_SOURCE = "rikkihub_cli_source"
private const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024
private const val TOOL_OUTPUTS_DIRECTORY_UNAVAILABLE = "tool outputs directory is unavailable"
private val DEFAULT_NETWORK_RETRY_POLICY = NetworkRetryPolicy()
private const val MAX_TOOL_ERROR_CHARS = 1_536
/** 工具返回空列表时写入的占位输出：输出为空会被当成没执行过，之后每一步都会再执行一次。 */
internal const val EMPTY_TOOL_OUTPUT = "(no output)"
/** 多个工具调用同时在跑时，进度更新合并后的最短发送间隔。 */
internal const val TOOL_PROGRESS_COALESCE_MS = 200L
/** 流式增量预览合并后的最短发送间隔（首帧与结构性事件零延迟直通）。 */
internal const val STREAM_PREVIEW_COALESCE_MS = DEFAULT_STREAM_PREVIEW_COALESCE_MS
/** 上游这么久没有新分片，就把最后一帧按定稿重新转换一次（节流的转换器可能还显示着旧结果）。 */
internal const val STREAM_PREVIEW_SETTLE_MS = DEFAULT_STREAM_PREVIEW_SETTLE_MS

/**
 * 同 [channelFlow]，但生产侧失败时以该异常关闭通道而不是直接抛出：抛出会立刻取消收集方，
 * 收集方若还没从 receive 恢复，刚交出去的那一帧（比如出错前补发的尾帧）就丢了。
 */
internal fun <T> channelFlowDeliveringFailure(block: suspend ProducerScope<T>.() -> Unit): Flow<T> = channelFlow {
    try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Throwable) {
        close(failure)
    }
}

/** 限流（429/503）退避重试策略；开关是「限流自动重试」（`NetworkSetting.enableRateLimitRetry`）。 */
internal typealias RateLimitRetryPolicy = AiRateLimitRetryPolicy

internal typealias RateLimitedStatus = AiRateLimitedStatus

/** 沿 cause 链找 HTTP 429/503（[HttpException] 或 Devin 的 [DevinApiException]）；命中不可重试标记直接返回 null。 */
internal fun rateLimitedStatus(error: Throwable): RateLimitedStatus? =
    aiRateLimitedStatus(error) { it is CodexProvider.NonRetryableException }

internal fun requestPromptSection(
    assistant: Assistant,
    memories: List<MemoryFile>,
    settings: Settings,
    snapshot: ChatToolSnapshot,
    model: Model,
    messages: List<UIMessage>,
): String = buildString {
    if (assistant.enableMemory) {
        appendLine()
        append(buildMemoryPrompt(memories, settings.toolOverrides))
    }
    // 工具prompt（本 attempt 快照的 tools）
    snapshot.tools.forEach { tool ->
        appendLine()
        append(tool.systemPrompt(model, messages))
    }
    parallelToolCallsPrompt(settings.toolExecution, snapshot.tools, snapshot.texts)?.let {
        appendLine()
        append(it)
    }
}

private const val TOOL_OUTPUT_TTL_MILLIS = 7L * 24 * 60 * 60 * 1000
/**
 * 请求构建后快照时效复查的最大重建次数：isCurrent 复查不过即整份重建，
 * 超过上限说明策略在被反复修改（busy loop）→ 抛 [StaleToolSnapshotException]
 * 本地错误终止本 step，不落入网络重试、也不发半更新请求。
 */
private const val MAX_STALE_SNAPSHOT_REBUILDS = 3

internal class ImageGenerationFailedException(
    message: String = "Image generation failed",
    kind: CodexExplicitFailureKind = CodexExplicitFailureKind.IMAGE_GENERATION_FAILED,
    cause: Throwable? = null,
) : CodexExplicitFailureException(
    kind = kind,
    message = message,
    errorCode = "image_generation_failed",
    cause = cause,
)

/**
 * 一次待处理工具调用在其宿主消息里的确定位置。
 *
 * [GenerationLoop] 在选取本轮要执行/待审批的工具时记录 part 下标 (及其宿主消息
 * 下标), 之后的执行回写 / 审批回写 / 实时 metadata 回写一律按下标定位, 不再用
 * `toolCallId` 匹配: 空 id / 同一 response 里重复 id / 跨轮复用已执行 call 的 id
 * 都会让按 id 的 `find` 把输出/metadata 写进所有同 id part (含已执行历史 part),
 * 或把两个独立 call 的结果混为一谈。下标在选取后不变 (工具执行期间 messages 只会
 * 被替换式更新, part 顺序与消息顺序不变), 因此是稳定定位。
 */
private data class ToolPartRef(
    val messageIndex: Int,
    val partIndex: Int,
    val tool: UIMessagePart.Tool,
)

internal const val COLLABORATION_GRANT = "rk_collaboration_grant"

// A backup can carry pending calls. Neither the signing key nor the storage epoch travels with it.
private val collaborationKey: SecretKey by lazy {
    val alias = "rikki_collaboration_calls_v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance(
        KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore",
    ).run {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setDigests(KeyProperties.DIGEST_SHA256).build())
        generateKey()
    }
}

// Null means an ordinary tool, an empty string marks an unprovable collaboration call.
private fun ChatToolSnapshot.collaborationIdentity(tool: UIMessagePart.Tool): String? {
    val args = tool.inputAsJson()
    collaborationIdentities[tool.toolName]?.let { identify ->
        if (bindings[tool.toolName]?.workspaceIdentity?.stableId == BuiltinToolIds.CODEMODE) {
            val code = (args as? JsonObject)?.subagentString("code") ?: return null
            val stable = BuiltinToolIds.SUBAGENT
            val alias = workspaceCapabilities?.codemodeCallableTools?.get(stable) ?: return null
            val reach = CodemodeScriptReach.analyze(code, mapOf(stable to stable, alias to stable), emptySet())
            if (!reach.referencesSubagent && !reach.hasDynamicAccess) return null
        }
        return identify(args).orEmpty()
    }
    val resolved = (resolveWorkspaceTool(tool.toolName, args) as? WorkspaceRouteResolution.Resolved)
    val local = resolved?.tool?.workspaceIdentity ?: bindings[tool.toolName]?.workspaceIdentity ?: return null
    if (local.implementationId == FREEHAND_BASH_IMPLEMENTATION_ID) return "freehand:${JsonInstant.encodeToString(local)}"
    if (local.stableId != BuiltinToolIds.SUBAGENT) return null
    val agent = (args as? JsonObject)?.subagentString("agent") ?: return null
    if (agent == WorkspaceSubagentPresets.DEFAULT_AGENT) return null
    return listOf("workspace", local.workspaceId, local.mode, local.viewFingerprint, local.implementationId, agent, resolved?.label)
        .joinToString("") { value -> value?.let { "${it.length}:$it" } ?: "-" }
}

/**
 * 生产侧同步观测口 (仅 internal, 见 [GenerationLoop.generateTextObserved])。
 *
 * `generateText` 末尾 `flowOn(Dispatchers.IO)` 把生产/消费解耦进同一 channel;
 * 上游抛错时已发出的事件先交付再抛错（[channelFlowDeliveringFailure]），但默认缓冲的
 * 消费者被取消时缓冲里的事件仍会丢弃。
 * 需要"每个成功步恰一次"精确统计的消费者 (如子代理 runStats) 实现本接口:
 * 它在生产协程内、与 emit 同一顺序收到 [GenerationChunk.StepFinished] /
 * [GenerationChunk.GenerationEnd], 不受通道丢弃影响。
 *
 * 契约: 只做轻量统计/记账, 禁止慢 IO; Messages 走 collect 即可 (显示用途允许
 * 尽力交付)。实现抛出的非取消异常不会冒充 provider 错误, 也不会终止生成:
 * 只记录日志后按原序继续 (下游 emit 依旧照常收到同一事件)。
 */
internal fun interface GenerationEventObserver {
    fun onEvent(chunk: GenerationChunk)
}

/**
 * 真实 provider 请求开始侧观测口（claudelife 缓存保活）。
 *
 * 在 [GenerationLoop] 每次调用 provider 的 `streamText`/`generateText` **之前**、
 * 生产协程内同步回调一次（网络重试的每个 attempt 各一次，末次生效）。参数为本次请求的
 * 完整构建输入：有效 provider、交给 provider 的最终消息（含 system、经全部输入 transformer
 * 处理）、请求参数；[contextMessages] 为构建前的会话层消息快照。
 *
 * 契约：只做轻量内存操作，禁止慢 IO；抛出的非取消异常只记日志，不影响生成。
 */
internal fun interface ProviderRequestObserver {
    fun onProviderRequestStart(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        contextMessages: List<UIMessage>,
    )
}

sealed interface GenerationChunk {
    data class Messages(
        val messages: List<UIMessage>
    ) : GenerationChunk {
        internal var stepMap: StepSlotMap? = null
            private set
        internal var attemptId: Uuid? = null
            private set
        internal var agyRequest: String? = null
            private set

        internal constructor(
            messages: List<UIMessage>,
            stepMap: StepSlotMap?,
            attemptId: Uuid? = stepMap?.messageId,
            agyRequest: String? = null,
        ) : this(messages) {
            this.stepMap = stepMap
            this.attemptId = attemptId
            this.agyRequest = agyRequest
        }
    }

    /**
     * 一次成功的 provider 生成步恰好发射一次 (网络层自动重试不重复计步,
     * 失败 attempt 的统计被丢弃)。同一个 assistant UIMessage 可能承载多个 step,
     * 因此 step 数/usage 不能以消息条数或 message.usage 反推。
     *
     * @param stepIndex 该生成步在循环中的下标 (0 起)
     * @param stepNumber 人读序号, 恒等于 stepIndex + 1
     * @param usage 本步的规范化用量。流式与消息共用 handler 的请求级快照，
     *              保留明确的零值/独立total，允许向下修正；
     *              非流式: `TextGenerationResult.usage`。provider 未上报时为 null
     * @param finishReason provider 上报的结束原因原文 (流式 Finish / 非流式 result), 可为 null
     * @param pendingToolCount 本步产生且尚未执行的工具调用数; 0 表示文本步
     */
    data class StepFinished(
        val stepIndex: Int,
        val stepNumber: Int = stepIndex + 1,
        val usage: TokenUsage? = null,
        val finishReason: String? = null,
        val pendingToolCount: Int = 0,
        /**
         * The step's final message list (same object sent in the preceding Messages
         * chunk). Lets a synchronous [GenerationEventObserver] see the step's new tool
         * calls BEFORE they are executed; channel consumers may ignore it.
         */
        val stepMessages: List<UIMessage>? = null,
        /** 提供商在回答结束时顺带返回的会话标题（如 DeepSeek 原生会话标题）；未返回时为 null。 */
        val conversationTitle: String? = null,
    ) : GenerationChunk

    /**
     * 主对话一轮内整批工具执行完成并已发出完整 [Messages] 后的同步决策边界。
     * 仅在调用方显式启用 [enableMidTurnBatchBoundary] 时发送；消费端处理完毕后通过
     * [decision] 返回替换后的新消息列表（已完成中途压缩），或 null 表示沿原列表继续。
     */
    data class ToolBatchCompleted(
        val tailMessageId: Uuid,
        val stepIndex: Int,
        val decision: CompletableDeferred<List<UIMessage>?>,
        val regularBatchBoundary: Boolean = true,
    ) : GenerationChunk

    /**
     * 生成循环每次正常退出恰好发射一次, 表示真实终态 (与是否产出文件/目标是否达成无关)。
     * 异常与取消仍然走 throw, 不发射本事件。
     */
    data class GenerationEnd(
        val reason: Reason,
        val approvalMessageId: Uuid? = null,
    ) : GenerationChunk {
        enum class Reason {
            /** 最后一步以纯文本结束, 无未执行工具调用 */
            COMPLETED,

            /** 仍有工具循环要继续但 maxSteps 耗尽 */
            STEP_LIMIT,

            /** 有工具调用等待用户审批 (denied/answered 恢复语义不变) */
            AWAITING_APPROVAL,
        }
    }
}

internal data class ToolCheckpoint(
    val messages: List<UIMessage>,
    val stepMap: StepSlotMap?,
    val targetMessageId: Uuid? = null,
    val targetOriginalSlot: Int? = null,
)

internal data class CancelledRetainedReply(
    val messages: List<UIMessage>,
    val stepMap: StepSlotMap?,
)

internal data class RetainedAttempt(
    val frame: GenerationChunk.Messages,
    val nextId: Uuid,
    val hasStepBase: Boolean,
)

internal data class AgyFacts(
    val request: String,
    val input: List<UIMessage.CliInput>,
    val notices: List<UIMessage.CliNotice>,
    val finalUsage: TokenUsage? = null,
    val finalUsageComplete: Boolean = false,
)

internal sealed interface AgyReplyFrame {
    val request: String

    data class Started(
        override val request: String,
        val baseId: Uuid,
        val stepBase: Uuid?,
    ) : AgyReplyFrame

    data class Update(
        override val request: String,
        val frame: GenerationChunk.Messages,
        val phase: Phase,
    ) : AgyReplyFrame

    data class Interrupted(
        override val request: String,
        val attempt: RetainedAttempt,
    ) : AgyReplyFrame

    data class Closed(
        val facts: AgyFacts,
        val failure: Throwable?,
    ) : AgyReplyFrame {
        override val request: String get() = facts.request
    }

    enum class Phase { PREVIEW, INTERRUPTED, SETTLED, FAILED, CANCELLED }
}

/**
 * 一次成功 provider 生成的观测结果, 由 [GenerationLoop] 内部采集并转成
 * [GenerationChunk.StepFinished] 发射。消息与事件共用同一份规范化用量和完成时点。
 */
internal data class GenerationStepOutcome(
    val messages: List<UIMessage>,
    val usage: TokenUsage? = null,
    val finishReason: String? = null,
    /**
     * 本 step 成功 attempt 实际使用的工具快照（tools/bindings/capabilities/
     * wirePolicy 同源）。签发绑定与审批判定必须查这张冻结表，不能用最新
     * Override 反解 alias；固定 tools 调用者恒等于入参包装快照。
     */
    val toolSnapshot: ChatToolSnapshot? = null,
    val conversationTitle: String? = null,
    val agyDelivery: WorkLedger.AgyDelivery? = null,
    val agyHistoryOnlyClipped: Boolean = false,
)

/**
 * 一次 provider 请求的完整构建输入（每 step / 每网络重试 attempt 重建）。
 * tools、系统提示里的工具段、transformer 能力与最终 wire 策略来自同一份
 * [ChatToolSnapshot]，避免半更新请求。
 */
private data class ProviderAttemptRequest(
    val snapshot: ChatToolSnapshot,
    val internalMessages: List<UIMessage>,
    val params: TextGenerationParams,
    val projectDelivery: ProjectDelivery? = null,
    val origins: AntigravityCliInput.Origins? = null,
) {
    fun checkProjectScope() {
        if (snapshot.projectAccess?.current() == false || projectDelivery?.current() == false) {
            throw StaleToolSnapshotException(0)
        }
    }
}

internal data class CliChatOptions(
    val effort: String?,
    val pureTextWithoutTools: Boolean = false,
    val recentOnly: Boolean = false,
)

/**
 * 组装一次 provider 请求所需的输入（正常对话的每一步与压缩摘要共用，二者前缀一致才能命中提示词缓存）。
 */
private data class ProviderRequestInputs(
    val assistant: Assistant,
    val settings: Settings,
    val transformers: List<MessageTransformer>,
    val model: Model,
    val provider: ProviderSetting,
    val snapshotProvider: suspend () -> ChatToolSnapshot,
    val memories: List<MemoryFile>,
    val requestSessionId: String?,
    val processingStatus: MutableStateFlow<String?>,
    val conversationSystemPrompt: String?,
    val turn: PreparedTurn?,
    val conversationId: Uuid?,
    val workspaceCwd: String?,
    val exposeUpload: Boolean,
    val requestConversationTitle: Boolean = false,
    val deliverProjects: Boolean = false,
    val cliChat: CliChatOptions? = null,
    val cliBackground: Boolean = false,
    val managedContext: ManagedContext? = null,
)

/**
 * 运行期状态文案解析 seam。生产默认走 `context.getString`;
 * `Context.getString` 是 final, JVM 单测无法构造真实 Resources,
 * 测试经 [GenerationLoop] 构造参数注入等价实现, 不改生产行为。
 */
internal fun interface StatusStringResolver {
    fun resolve(resId: Int, vararg formatArgs: Any?): String
}

class GenerationLoop(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val json: Json,
    private val usageRecorder: UsageRecorder? = null,
    private val persistGeneratedImage: (suspend (UIMessagePart.Image) -> Result<UIMessagePart.Image>)? = null,
) {
    // The collector may already be cancelled when an in-flight tool returns.
    internal class CompletedTools {
        private val completed = mutableMapOf<Pair<Uuid, Int>, UIMessagePart.Tool>()

        @Volatile
        var anyToolExecuted: Boolean = false
            private set

        fun markToolExecutionStarted() {
            anyToolExecuted = true
        }

        @Synchronized
        fun record(messageId: Uuid, index: Int, tool: UIMessagePart.Tool) {
            if (tool.finishedAt != null && tool.isExecuted) {
                anyToolExecuted = true
                completed[messageId to index] = tool
            }
        }

        @Synchronized
        internal fun recordedMessageIds(): Set<Uuid> = completed.keys.mapTo(HashSet()) { it.first }

        @Synchronized
        fun merge(
            frozen: UIMessage,
            originalPartIndexes: List<Int>? = frozen.partSourceIndexes,
            slotIndexResolver: ((Int) -> Int?)? = null,
        ): UIMessage {
            val mappedIndexes = originalPartIndexes?.takeIf { it.size == frozen.parts.size }
            if (completed.isEmpty()) {
                return if (frozen.partSourceIndexes != null) frozen.copy(partSourceIndexes = null) else frozen
            }
            return frozen.copy(
                parts = frozen.parts.mapIndexed { index, part ->
                    if (part !is UIMessagePart.Tool || part.isExecuted || part.isPending) return@mapIndexed part
                    val originalIndex = if (slotIndexResolver != null) {
                        slotIndexResolver(index) ?: return@mapIndexed part
                    } else {
                        mappedIndexes?.get(index) ?: index
                    }
                    val result = completed[frozen.id to originalIndex] ?: return@mapIndexed part
                    if (part.toolCallId != result.toolCallId ||
                        part.toolName != result.toolName ||
                        part.input != result.input ||
                        part.approvalState != result.approvalState ||
                        (part.startedAt != null && part.startedAt != result.startedAt)
                    ) {
                        return@mapIndexed part
                    }
                    result.mergeToolResult(part.metadata)
                },
                partSourceIndexes = null,
            )
        }
    }

    // Attach only at dispatch. The observer used for cache replays must retain untagged params.
    private suspend fun providerFor(provider: ProviderSetting, tag: UsageTag): Provider<ProviderSetting> {
        val impl = usageRecorder.wrapOrSelf(providerManager.getProviderByType(provider), tag)
        val run = currentCoroutineContext()[ContextRun] ?: return impl
        if (tag.source == UsageSource.MEMORY) return impl
        return object : Provider<ProviderSetting> by impl {
            private suspend fun <T> capture(
                messages: List<UIMessage>,
                params: TextGenerationParams,
                send: suspend (TextGenerationParams) -> T,
            ): T {
                if (params.sensitiveContent) return send(params)
                if (provider is ProviderSetting.AntigravityCli) {
                    runCatching { run.recordDispatch(messages) }
                    return send(params)
                }
                // Account-based Antigravity stays entirely outside transport observation.
                if (provider is ProviderSetting.Antigravity) {
                    runCatching {
                        run.recordDispatch(messages)
                        val source = "Antigravity · RikkiHub #${run.requestCount.incrementAndGet()}"
                        run.add("error", "Antigravity", "账号通道不采集最终请求体。下列内容为应用交给提供商的消息。", source, failed = true)
                        for (message in messages) run.add("history", message.role.name, message.inspectionText(), source)
                        for (tool in params.tools) run.add("tool", tool.name, tool.description, source)
                    }
                    return send(params)
                }
                val tagged = runCatching {
                    params.copy(requestCapture = TextRequestCapture(
                        params.model.modelId, run.requestCount.incrementAndGet(), params.customBody,
                        { kind, title, text, source, failed ->
                            run.add(kind, title, text, source, failed)
                            if (kind == "request") run.recordDispatch(messages, wire = text)
                        },
                    ))
                }.getOrElse {
                    runCatching { run.add("error", "API", "未能建立请求记录", failed = true) }
                    return send(params)
                }
                try {
                    return send(tagged)
                } catch (error: Throwable) {
                    tagged.requestCapture?.failed(error.javaClass.simpleName)
                    throw error
                }
            }

            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult = capture(messages, params) { tagged ->
                impl.generateText(providerSetting, messages, tagged).also {
                    if (it.finishReason == "MALFORMED_FUNCTION_CALL") tagged.requestCapture?.failed("MALFORMED_FUNCTION_CALL")
                }
            }

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = flow {
                capture(messages, params) { tagged ->
                    impl.streamText(providerSetting, messages, tagged).collect { chunk ->
                        if (chunk is StreamChunk.Finish && chunk.finishReason == "MALFORMED_FUNCTION_CALL") {
                            tagged.requestCapture?.failed("MALFORMED_FUNCTION_CALL")
                        }
                        emit(chunk)
                    }
                }
            }
        }
    }

    /**
     * 运行期状态文案解析 seam。生产默认走 `context.getString`;
     * `Context.getString` 是 final, JVM 单测无法构造真实 Resources,
     * 测试在构造后经 `loop.statusStrings = ...` 注入等价实现, 不改生产行为。
     */
    internal var statusStrings: StatusStringResolver = StatusStringResolver { resId, args ->
        context.getString(resId, *args)
    }

    // Monotonic in production; deterministic clock for final-publication and retry timing tests.
    internal var generationTimeSource: TimeSource = TimeSource.Monotonic

    private fun ContextRun.recordTool(message: UIMessage, index: Int, part: UIMessagePart, includeInput: Boolean = true) {
        val origin = "${message.id} · #$index"
        val redactCodex = message.hasCodexData
        fun recorded(text: String) = if (redactCodex) TextRequestCapture.codexToolText(text) else text
        runCatching {
            when (part) {
                is UIMessagePart.Tool -> {
                    val source = if (redactCodex) origin else "$origin · ${part.toolCallId}"
                    if (includeInput) add("tool_input", part.toolName, recorded(part.input), source)
                    part.output.forEachIndexed { i, value ->
                        val text = when {
                            value is UIMessagePart.Text -> recorded(value.text)
                            redactCodex -> "[redacted]"
                            else -> json.encodeToString(UIMessagePart.serializer(), value)
                        }
                        add("tool_result", part.toolName, text, "$source · ${i + 1}/${part.output.size}")
                    }
                }
                is UIMessagePart.ServerTool -> {
                    val source = if (redactCodex) origin else "$origin · ${part.toolCallId}"
                    part.input?.let { add("tool_input", part.toolName, if (redactCodex) "[redacted]" else it.toString(), source) }
                    part.output?.let { add("tool_result", part.toolName, if (redactCodex) "[redacted]" else it.toString(), source) }
                }
                else -> Unit
            }
        }.onFailure { add("error", "工具", "未能记录工具内容", origin, failed = true) }
    }

    // Production backoff; tests shorten the waits.
    internal var rateLimitRetryPolicy: RateLimitRetryPolicy = RateLimitRetryPolicy()

    internal var toolOutputWriter: suspend (File, String) -> Unit = { file, text ->
        FileOutputStream(file).use { stream ->
            stream.write(text.toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
    }

    fun generateText(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        memories: List<MemoryFile>? = null,
        tools: List<Tool> = emptyList(),
        maxSteps: Int = 256,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        turn: PreparedTurn? = null,
        conversationId: Uuid? = null,
        workspaceCwd: String? = null,
        exposeUpload: Boolean = true,
        usageTag: UsageTag? = null,
    ): Flow<GenerationChunk> = generateTextObserved(
        settings = settings,
        model = model,
        messages = messages,
        inputTransformers = inputTransformers,
        outputTransformers = outputTransformers,
        assistant = assistant,
        memories = memories,
        tools = tools,
        maxSteps = maxSteps,
        processingStatus = processingStatus,
        conversationSystemPrompt = conversationSystemPrompt,
        turn = turn,
        conversationId = conversationId,
        workspaceCwd = workspaceCwd,
        exposeUpload = exposeUpload,
        eventsObserver = null,
        usageTag = usageTag,
    )

    /**
     * [generateText] 的模块内观测变体。公共 API 不变; 额外暴露
     * [GenerationEventObserver] 让需要精确步统计的消费者 (子代理 runStats)
     * 在生产协程内同步收到 StepFinished/GenerationEnd, 绕开 `flowOn` channel
     * 在上游抛错时丢弃在途事件的问题 (见 [GenerationEventObserver] 契约)。
     */
    internal fun generateTextObserved(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        memories: List<MemoryFile>? = null,
        tools: List<Tool> = emptyList(),
        maxSteps: Int = 256,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        turn: PreparedTurn? = null,
        conversationId: Uuid? = null,
        workspaceCwd: String? = null,
        exposeUpload: Boolean = true,
        eventsObserver: GenerationEventObserver? = null,
        requestObserver: ProviderRequestObserver? = null,
        /**
         * 请求一致工具快照来源。非 null 时**每个**下一 provider 请求与
         * 每个网络重试 attempt 都重新取一份（tools + 工具提示 + capabilities +
         * wirePolicy 同源重建），热禁用/改名在下一次请求生效；null = 固定
         * caller，全期复用入参 [tools]（旧行为不变）。快照失败抛出的异常
         * 不经网络重试路径，直接终止生成。
         */
        toolSnapshotProvider: (suspend () -> ChatToolSnapshot)? = null,
        /** 普通 API 主聊的工作稿，发送时用它代替完整历史。 */
        managedContext: ManagedContext? = null,
        /** 用量记到哪个来源；null = 对话（CHAT，记在 [conversationId] 与 [assistant] 名下） */
        usageTag: UsageTag? = null,
        /** 本次生成的提示词模板：快照取不到时（拒绝、刷新失败）也用它，不回落出厂默认。 */
        promptTexts: PromptTexts = PromptTexts.ORIGINAL_EN,
        /** 是否请求支持原生会话标题的提供商（如 DeepSeek Flash）顺带返回会话标题。 */
        requestConversationTitle: Boolean = false,
        /** 可选同步检查点持久化回调：工具在关键状态转换（如 Codemode 启动前）写库，失败必须直接上抛。 */
        persistToolCheckpoint: (suspend (List<UIMessage>) -> Unit)? = null,
        cliChat: CliChatOptions? = null,
        toolChanges: ToolChanges? = null,
        agyDispatch: AgyDispatch? = null,
        // 协作请求的会话号是派生的。缺少归属的后台请求不能借用该号取得记录权限。
        archiveConversationId: Uuid? = if (usageTag == null) conversationId else usageTag.conversationId,
        completedTools: CompletedTools? = null,
        refineLocal: (suspend (UIMessage, Int, suspend () -> Unit) -> UIMessage)? = null,
        onCancelledRetainedReply: ((List<UIMessage>) -> Unit)? = null,
        enableMidTurnBatchBoundary: Boolean = false,
        onStepInput: ((List<UIMessage>, TextContinuation?) -> Unit)? = null,
        approvedNoticeRecoveryMessageId: Uuid? = null,
        isPersistenceAborted: (() -> Boolean)? = null,
        onContinuationDraft: ((UIMessage) -> Unit)? = null,
        onAttemptReplaced: ((Uuid, Uuid, Boolean) -> Unit)? = null,
        isStopped: (() -> Boolean)? = null,
        publicAssistantBase: ((Uuid) -> UIMessage?)? = null,
        persistStepToolCheckpoint: (suspend (ToolCheckpoint) -> Unit)? = null,
        onCancelledRetainedStepReply: ((CancelledRetainedReply) -> Unit)? = null,
        onAgyReply: (suspend (AgyReplyFrame) -> Unit)? = null,
        onAgyRevisionFacts: ((Uuid, AgyFacts) -> Unit)? = null,
    ): Flow<GenerationChunk> = channelFlowDeliveringFailure {
        // channelFlow 而非 flow{}：工具执行经 gate 会切到带 WorkspaceOpElement 的
        // SupervisorJob 上下文，flow{} 的 SafeCollector 对外来 emit 做严格 context
        // 等值检查会抛 invariant violation；channelFlow 的 send 只走通道，跨上下文
        // 调用合法。send 挂起交付，生产仍单线程顺序，不改变 emit 语义与顺序。
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val ctx = currentCoroutineContext()
        ctx[CodexTask]?.job = ctx[Job]
        ObservedGenerationRun(
            scope = this,
            provider = provider,
            freehand = ctx[FreehandBashExecutor],
            contextRun = ctx[ContextRun]?.takeUnless { usageTag?.source == UsageSource.MEMORY },
            work = ctx[WorkRun],
            settings = settings,
            model = model,
            initialMessages = messages,
            inputTransformers = inputTransformers,
            outputTransformers = outputTransformers,
            assistant = assistant,
            memories = memories,
            tools = tools,
            maxSteps = maxSteps,
            processingStatus = processingStatus,
            conversationSystemPrompt = conversationSystemPrompt,
            turn = turn,
            conversationId = conversationId,
            workspaceCwd = workspaceCwd,
            exposeUpload = exposeUpload,
            eventsObserver = eventsObserver,
            requestObserver = requestObserver,
            toolSnapshotProvider = toolSnapshotProvider,
            managedContext = managedContext,
            usageTag = usageTag,
            promptTexts = promptTexts,
            requestConversationTitle = requestConversationTitle,
            persistToolCheckpoint = persistToolCheckpoint,
            cliChat = cliChat,
            toolChanges = toolChanges,
            agyDispatch = agyDispatch,
            archiveConversationId = archiveConversationId,
            completedTools = completedTools,
            refineLocal = refineLocal,
            onCancelledRetainedReply = onCancelledRetainedReply,
            enableMidTurnBatchBoundary = enableMidTurnBatchBoundary,
            onStepInput = onStepInput,
            approvedNoticeRecoveryMessageId = approvedNoticeRecoveryMessageId,
            isPersistenceAborted = isPersistenceAborted,
            onContinuationDraft = onContinuationDraft,
            onAttemptReplaced = onAttemptReplaced,
            isStopped = isStopped,
            publicAssistantBase = publicAssistantBase,
            persistStepToolCheckpoint = persistStepToolCheckpoint,
            onCancelledRetainedStepReply = onCancelledRetainedStepReply,
            onAgyReply = onAgyReply,
            onAgyRevisionFacts = onAgyRevisionFacts,
        ).run()
    }.flowOn(Dispatchers.IO + CodexTask(
        (usageTag?.codexOwner ?: conversationId)?.toString(),
        usageTag?.source ?: UsageSource.CHAT,
        conversationId?.toString(),
        usageTag?.codexTurn,
    ))

    private data class PendingOutcomeCandidate(
        val requestId: String,
        val outcome: StreamAttemptOutcome,
        val snapshot: ChatToolSnapshot,
        val stepMap: StepSlotMap?,
        val messagesWithStats: List<UIMessage>,
    )

    private sealed interface ObservedModelStepResult {
        data object ContinueLoop : ObservedModelStepResult
        data object BreakLoop : ObservedModelStepResult
        data class RunTools(val batch: List<ToolPartRef>) : ObservedModelStepResult
    }

    private enum class ObservedToolBatchControl {
        CONTINUE,
        BREAK,
        RETURN_EARLY,
    }

    private data class PreparedToolExecution(
        val executionSnapshot: ChatToolSnapshot,
        val toolDef: Tool,
        val args: JsonElement,
        val resolvedIdentity: WorkspaceToolIdentity?,
        val targetCapabilities: WorkspaceRequestCapabilities?,
    )

    private sealed interface PreparedToolOutcome {
        data class Done(val executed: ToolPartRef) : PreparedToolOutcome
        data class Ready(val prepared: PreparedToolExecution) : PreparedToolOutcome
    }

    private inner class ObservedGenerationRun(
        private val scope: ProducerScope<GenerationChunk>,
        private val provider: ProviderSetting,
        private val freehand: FreehandBashExecutor?,
        private val contextRun: ContextRun?,
        private val work: WorkRun?,
        private val settings: Settings,
        private val model: Model,
        initialMessages: List<UIMessage>,
        private val inputTransformers: List<InputMessageTransformer>,
        private val outputTransformers: List<OutputMessageTransformer>,
        private val assistant: Assistant,
        private val memories: List<MemoryFile>?,
        tools: List<Tool>,
        private val maxSteps: Int,
        private val processingStatus: MutableStateFlow<String?>,
        private val conversationSystemPrompt: String?,
        private val turn: PreparedTurn?,
        private val conversationId: Uuid?,
        private val workspaceCwd: String?,
        private val exposeUpload: Boolean,
        private val eventsObserver: GenerationEventObserver?,
        private val requestObserver: ProviderRequestObserver?,
        private val toolSnapshotProvider: (suspend () -> ChatToolSnapshot)?,
        private val managedContext: ManagedContext?,
        private val usageTag: UsageTag?,
        promptTexts: PromptTexts,
        requestConversationTitle: Boolean,
        private val persistToolCheckpoint: (suspend (List<UIMessage>) -> Unit)?,
        private val cliChat: CliChatOptions?,
        private val toolChanges: ToolChanges?,
        private val agyDispatch: AgyDispatch?,
        private val archiveConversationId: Uuid?,
        private val completedTools: CompletedTools?,
        private val refineLocal: (suspend (UIMessage, Int, suspend () -> Unit) -> UIMessage)?,
        private val onCancelledRetainedReply: ((List<UIMessage>) -> Unit)?,
        private val enableMidTurnBatchBoundary: Boolean,
        private val onStepInput: ((List<UIMessage>, TextContinuation?) -> Unit)?,
        approvedNoticeRecoveryMessageId: Uuid?,
        private val isPersistenceAborted: (() -> Boolean)?,
        private val onContinuationDraft: ((UIMessage) -> Unit)?,
        private val onAttemptReplaced: ((Uuid, Uuid, Boolean) -> Unit)?,
        private val isStopped: (() -> Boolean)?,
        private val publicAssistantBase: ((Uuid) -> UIMessage?)?,
        private val persistStepToolCheckpoint: (suspend (ToolCheckpoint) -> Unit)?,
        private val onCancelledRetainedStepReply: ((CancelledRetainedReply) -> Unit)?,
        private val onAgyReply: (suspend (AgyReplyFrame) -> Unit)?,
        private val onAgyRevisionFacts: ((Uuid, AgyFacts) -> Unit)?,
    ) {
        private val requestModel = if (provider is ProviderSetting.AntigravityCli) model.cliRequestModel() else model
        private lateinit var providerImpl: Provider<ProviderSetting>
        private var activeStepMap: StepSlotMap? = null
        private var activeAgyRequest: String? = null
        private val hasToolCheckpointSink = persistStepToolCheckpoint != null || persistToolCheckpoint != null
        private val archiveEpoch = if (provider is ProviderSetting.AntigravityCli) {
            archiveConversationId?.let(ContextJournal::archiveEpoch)
        } else null
        // Once per collected run (not per tool step, retry, or snapshot rebuild).
        // A real conversation keeps its original identity/priority; standalone manual
        // session headers remain untouched instead of being overwritten by a new UUID.
        private val requestSessionId = conversationId?.toString()
            ?: defaultTextSessionId(assistant.customHeaders + model.customHeaders)

        private var messages: List<UIMessage> = initialMessages

        // 工具执行阶段的并发安全：改 messages + 发送一律在锁内，并行调用的结果与进度
        // 不会互相覆盖。只有一个调用在跑时进度即时发送（与逐个执行时相同）；多个同时
        // 在跑时合并为最多每 TOOL_PROGRESS_COALESCE_MS 发一次最新状态。
        private val messagesLock = Mutex()
        private var checkpointBatch = false
        private val runningTools = java.util.concurrent.atomic.AtomicInteger(0)
        private var lastProgressSentAt = 0L
        private var progressDirty = false
        private var progressFlushJob: Job? = null

        // 固定 caller 的兼容快照（bindings 首重名保留 = 旧 `find{}` 语义）。
        private val fixedSnapshot = fixedToolsSnapshot(tools).copy(texts = promptTexts)
        private val retiredNames = retiredWorkspaceToolNames(settings.toolOverrides)
        // 本 run 最近一次成功 provider 请求使用的签发快照（响应名表随该请求冻结）。
        private var lastIssuedSnapshot: ChatToolSnapshot? = null
        // provider 请求构建用的快照源（不含执行侧回落：拿不到最新快照不应发出请求）。
        private val requestSnapshotProvider: suspend () -> ChatToolSnapshot =
            toolSnapshotProvider ?: { fixedSnapshot }

        private var consumedSteps = 0
        private var endReason: GenerationChunk.GenerationEnd.Reason? = null
        private var approvalMessageId: Uuid? = null
        private var batchReplacedThisStep = false
        private var titleStillNeeded = requestConversationTitle
        private var continuation: TextContinuation? = null
        private var pendingApprovedRecoveryId: Uuid? = approvedNoticeRecoveryMessageId
        private val autoContinue = freehand == null && (work?.config?.autoContinue ?: (assistant.collaboration?.autoContinue == true))
        private var schedulingSnapshot: ChatToolSnapshot? = null

        private suspend fun send(chunk: GenerationChunk) = scope.send(chunk)

        private val isClosedForSend: Boolean
            get() = scope.isClosedForSend

        private suspend fun invokeToolCheckpoint(
            checkpointMessages: List<UIMessage>,
            targetMessageId: Uuid? = null,
            targetOriginalSlot: Int? = null,
        ) {
            val checkpointStepMap = activeStepMap
            if (persistStepToolCheckpoint != null) {
                persistStepToolCheckpoint(
                    ToolCheckpoint(
                        messages = checkpointMessages,
                        stepMap = checkpointStepMap,
                        targetMessageId = targetMessageId,
                        targetOriginalSlot = targetOriginalSlot,
                    )
                )
            } else {
                persistToolCheckpoint?.invoke(checkpointMessages)
            }
        }

        private suspend fun saveFreehandCheckpoint(
            history: List<UIMessage>,
            targetMessageId: Uuid? = null,
            targetOriginalSlot: Int? = null,
        ) {
            if (hasToolCheckpointSink) {
                invokeToolCheckpoint(history, targetMessageId, targetOriginalSlot)
            } else {
                val owner = checkNotNull(currentCoroutineContext()[WorkRun]) { "未能保存当前任务进度。" }
                val ledgerView = owner.historyForLedger(history)
                check(owner.ledger.storeHistory(owner.task, JsonInstant.encodeToString(ledgerView)))
            }
        }

        private fun nowMillis(): Long = System.nanoTime() / 1_000_000

        private fun bindExistingAssistantStepMap(
            tail: UIMessage,
            previous: StepSlotMap?,
            replacedByBatch: Boolean,
        ): StepSlotMap {
            val samePrevious = previous?.takeIf { !replacedByBatch && (it.messageId == tail.id || it.rootMessageId == tail.id) }
            if (work != null && work.task.role == "main") {
                val workMap = work.currentStepMap(tail.id)
                if (workMap != null) {
                    if (workMap.modelBase == tail && workMap.messageId == tail.id) return workMap
                    return advanceStepSlotMap(samePrevious ?: workMap, tail, work.currentVerifiedPublicSlots())
                }
                if (samePrevious != null) {
                    return advanceStepSlotMap(samePrevious, tail, work.currentVerifiedPublicSlots())
                }
                return publicAssistantBase?.invoke(tail.id)?.let { StepSlotMap.fromBases(it, tail) }
                    ?: fallbackStepSlotMap(tail)
            }
            if (samePrevious != null) {
                return advanceStepSlotMap(samePrevious, tail, emptyMap())
            }
            return publicAssistantBase?.invoke(tail.id)?.let { StepSlotMap.fromBases(it, tail) }
                ?: fallbackStepSlotMap(tail)
        }

        private suspend fun publishProgress(update: (List<UIMessage>) -> List<UIMessage>) {
            messagesLock.withLock {
                messages = update(messages)
                val now = nowMillis()
                if (runningTools.get() <= 1 || now - lastProgressSentAt >= TOOL_PROGRESS_COALESCE_MS) {
                    send(GenerationChunk.Messages(messages, activeStepMap, activeStepMap?.messageId, activeAgyRequest))
                    lastProgressSentAt = now
                    progressDirty = false
                } else {
                    progressDirty = true
                    if (progressFlushJob?.isActive != true) {
                        val wait = TOOL_PROGRESS_COALESCE_MS - (now - lastProgressSentAt)
                        progressFlushJob = scope.launch {
                            delay(wait.coerceAtLeast(0))
                            messagesLock.withLock {
                                if (progressDirty) {
                                    send(GenerationChunk.Messages(messages, activeStepMap, activeStepMap?.messageId, activeAgyRequest))
                                    lastProgressSentAt = nowMillis()
                                    progressDirty = false
                                }
                            }
                        }
                    }
                }
            }
        }

        // 单个调用完成即回写并发送：先完成的先出结果；停止生成时已完成的调用保留真实结果。
        private suspend fun publishToolResult(executed: ToolPartRef) {
            val ownerId = messages[executed.messageIndex].id
            val origSlot = tryResolveOriginalSlot(activeStepMap, ownerId, executed.partIndex) ?: executed.partIndex
            completedTools?.record(ownerId, origSlot, executed.tool)
            contextRun?.recordTool(messages[executed.messageIndex], origSlot, executed.tool, includeInput = false)
            messagesLock.withLock {
                messages = applyToolResultAt(messages, executed)
                if (freehand != null) saveFreehandCheckpoint(messages, ownerId, origSlot)
                if (checkpointBatch && work != null) {
                    val ledgerView = work.historyForLedger(messages)
                    check(work.ledger.storeHistory(work.task, JsonInstant.encodeToString(ledgerView)))
                }
                send(GenerationChunk.Messages(messages, activeStepMap, activeStepMap?.messageId, activeAgyRequest))
                lastProgressSentAt = nowMillis()
                progressDirty = false
            }
        }

        private suspend fun grant(messageId: Uuid, index: Int, tool: UIMessagePart.Tool, identity: String): String {
            if (identity.isEmpty() || conversationId == null) return ""
            return try {
                val runtime = MutationRuntime.forContext(context)
                runtime.ensureReady()
                val epoch = runtime.epochs.epoch(MutationDomain.ROOM_CONVERSATION)
                val mac = Mac.getInstance("HmacSHA256").apply { init(collaborationKey) }
                val target = if (freehand == null) identity else "$identity:${freehand.stamp}"
                listOf(epoch, conversationId, assistant.id, messageId, index, tool.toolCallId, tool.toolName, target)
                    .forEach { value ->
                        val text = value.toString()
                        mac.update("${text.length}:$text".toByteArray())
                    }
                val digest = MessageDigest.getInstance("SHA-256").digest(tool.input.toByteArray())
                Base64.getEncoder().encodeToString(mac.doFinal(digest))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ""
            }
        }

        private suspend fun stillAuthorized(ref: ToolPartRef, snapshot: ChatToolSnapshot): Boolean {
            val ownerId = messages[ref.messageIndex].id
            val origSlot = tryResolveOriginalSlot(activeStepMap, ownerId, ref.partIndex) ?: return false
            val parsedArgs = ref.tool.inputAsJson()
            val resolution = snapshot.resolveWorkspaceTool(ref.tool.toolName, parsedArgs)
            if (resolution is WorkspaceRouteResolution.Rejected) {
                // 新发出的 Auto 多区工具若参数缺失/错误，交给执行期显性返回可选值列表；已签发/待审/单区过期标签一律拦截。
                val isFreshMultiRouteError = ref.tool.approvalState is ToolApprovalState.Auto &&
                    WORKSPACE_TOOL_IDENTITY !in ref.tool.metadata.orEmpty() &&
                    WORKSPACE_TOOL_LABEL !in ref.tool.metadata.orEmpty() &&
                    (snapshot.routedWorkspaceTools.containsKey(ref.tool.toolName) ||
                        (snapshot.isMultiWorkspace && snapshot.bindings[ref.tool.toolName]?.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT))
                if (!isFreshMultiRouteError) return false
            }
            val resolved = resolution as? WorkspaceRouteResolution.Resolved
            val current = resolved?.tool?.workspaceIdentity ?: snapshot.bindings[ref.tool.toolName]?.workspaceIdentity
            if (current != null && ref.tool.isRetiredWorkspaceCall(retiredNames, current.stableId)) return false
            if (WORKSPACE_TOOL_BINDING_ID in ref.tool.metadata.orEmpty()) {
                val issuedBinding = ref.tool.issuedWorkspaceBindingId
                if (snapshot.workspaceBindingId != null && issuedBinding != snapshot.workspaceBindingId) return false
            }
            if (WORKSPACE_TOOL_LABEL in ref.tool.metadata.orEmpty()) {
                if (resolved == null || ref.tool.issuedWorkspaceLabel != resolved.label) return false
            }
            if (snapshot.isMultiWorkspace && current != null &&
                WORKSPACE_TOOL_IDENTITY !in ref.tool.metadata.orEmpty() &&
                ref.tool.approvalState !is ToolApprovalState.Auto
            ) {
                return false
            }
            val isPrimaryFreehand = current?.implementationId == FREEHAND_BASH_IMPLEMENTATION_ID
            if (WORKSPACE_TOOL_IDENTITY in ref.tool.metadata.orEmpty() || isPrimaryFreehand) {
                val issued = ref.tool.issuedWorkspaceIdentity ?: return false
                if (current == null || !issued.matches(current)) return false
                if (isPrimaryFreehand && (issued != current || ref.tool.startedAt != null)) return false
            }
            val signed = ref.tool.metadata?.get(COLLABORATION_GRANT)
            val identity = snapshot.collaborationIdentity(ref.tool) ?: return signed == null
            val expected = grant(ownerId, origSlot, ref.tool, identity)
            return expected.isNotEmpty() && signed == JsonPrimitive(expected)
        }

        private fun ToolPartRef.unavailable(snapshot: ChatToolSnapshot) = copy(tool = tool.copy(
            output = if (WORKSPACE_TOOL_IDENTITY in tool.metadata.orEmpty() ||
                WORKSPACE_TOOL_LABEL in tool.metadata.orEmpty() ||
                snapshot.bindings[tool.toolName]?.workspaceIdentity?.mode == WorkspaceToolMode.FREEHAND
            ) {
                closedPendingToolOutput(tool, "WORKSPACE_BINDING_INVALID")
            } else unavailableToolParts(
                json, "协作目标或权限已变更，或缺少有效授权。请按当前工具目录重新发起调用。", tool.toolName, fixedSnapshot.texts,
            ),
        ))

        private fun ToolPartRef.snapshotRefreshFailed() = copy(tool = tool.copy(
            output = if (tool.startedAt != null) {
                closedPendingToolOutput(tool, "SNAPSHOT_REFRESH_FAILED")
            } else {
                unavailableToolParts(json, "SNAPSHOT_REFRESH_FAILED", tool.toolName, fixedSnapshot.texts)
            },
        ))

        // 输出转换只作用于本轮助手消息里这一步新生成的 part（下标 newPartsFrom 起）：
        // 历史消息和之前步骤的内容已经处理过，再处理会让正则这类改写叠加。
        private suspend fun List<UIMessage>.withTransformedStep(
            newPartsFrom: Int,
            transform: suspend (List<UIMessage>) -> List<UIMessage>,
        ): List<UIMessage> {
            val last = lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return this
            return replaceLast(last.transformNewParts(newPartsFrom, transform))
        }

        suspend fun run() {
            providerImpl = providerFor(
                provider,
                usageTag ?: UsageTag(UsageSource.CHAT, assistantId = assistant.id, conversationId = conversationId),
            )
            consumedSteps = work?.let { run ->
                run.ledger.attempts(run.task.id).filter { it.attempt < run.task.attempt }.sumOf { it.steps }
            } ?: 0
            for (stepIndex in consumedSteps until maxSteps) {
                Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")
                val replacedByBatch = batchReplacedThisStep
                batchReplacedThisStep = false

                // 末尾助手消息里还没执行的调用（审批之后继续）。按下标选取（而不是按
                // toolCallId 存取）：空 id / 重复 id / 同 id 跨轮复用时每个未执行 part 仍是
                // 独立调用，回写只命中自己的 part。已执行的独立读取在审批后不会重复。
                val lastMessageIndex = messages.lastIndex
                val pendingTools = messages.lastOrNull()
                    ?.takeIf { it.role == MessageRole.ASSISTANT }
                    ?.parts?.mapIndexedNotNull { index, part ->
                        if (part is UIMessagePart.Tool && !part.isExecuted) {
                            ToolPartRef(lastMessageIndex, index, part)
                        } else null
                    } ?: emptyList()

                // 伪工具读写：这条回复已经在等用户输入（同一步里的其他调用也都处理完了），回合结束
                if (pendingTools.isEmpty() && messages.lastOrNull()?.let(PseudoIo::awaitsUser) == true) {
                    endReason = GenerationChunk.GenerationEnd.Reason.COMPLETED
                    break
                }

                // 并行分段用的工具表（只用来判定可否并行；执行仍按每次调用取的最新快照）
                schedulingSnapshot = null
                // 本步私有的快照复用协调器（不跨步/跨请求/跨重试）
                val stepSnapshots = ExecutionSnapshots(
                    providerFetch = {
                        checkNotNull(toolSnapshotProvider).invoke()
                            .withProviderWireToolRenames(provider, settings.toolOverrides)
                    },
                    fixedFallback = { lastIssuedSnapshot ?: fixedSnapshot },
                    isDynamic = toolSnapshotProvider != null,
                )

                val resumedFromPendingTools = pendingTools.isNotEmpty()
                val batch: List<ToolPartRef> = if (pendingTools.isEmpty()) {
                    when (val stepResult = runModelStep(stepIndex, replacedByBatch, stepSnapshots)) {
                        ObservedModelStepResult.ContinueLoop -> continue
                        ObservedModelStepResult.BreakLoop -> break
                        is ObservedModelStepResult.RunTools -> stepResult.batch
                    }
                } else {
                    Log.i(TAG, "generateText: resuming with ${pendingTools.size} unexecuted tools")
                    activeAgyRequest = null
                    activeStepMap = bindExistingAssistantStepMap(messages.last(), activeStepMap, replacedByBatch)
                    gateApprovals(pendingTools, stepSnapshots)
                }

                when (
                    ToolBatchRun(
                        stepIndex = stepIndex,
                        batch = batch,
                        resumedFromPendingTools = resumedFromPendingTools,
                        stepSnapshots = stepSnapshots,
                        scheduling = schedulingSnapshot,
                    ).execute()
                ) {
                    ObservedToolBatchControl.CONTINUE -> Unit
                    ObservedToolBatchControl.BREAK -> break
                    ObservedToolBatchControl.RETURN_EARLY -> return
                }
            }

            // 每次正常循环退出恰一次终态事件; maxSteps 耗尽时仍有待执行工具才算 STEP_LIMIT,
            // 其余正常退出路径在循环内已显式标注原因。异常/取消在到达这里之前抛出。
            val finalReason = endReason ?: GenerationChunk.GenerationEnd.Reason.STEP_LIMIT
            val endEvent = GenerationChunk.GenerationEnd(
                reason = finalReason,
                approvalMessageId = if (finalReason == GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL) {
                    approvalMessageId
                } else null,
            )
            if (endEvent.reason == GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL && work != null) {
                val ledgerView = work.historyForLedger(messages)
                check(work.ledger.storeHistory(work.task, JsonInstant.encodeToString(ledgerView)))
            } else if (endEvent.reason == GenerationChunk.GenerationEnd.Reason.COMPLETED &&
                work != null && work.task.role == "main"
            ) {
                work.stageFinalHistory(messages)
            }
            notifyObserver(eventsObserver, endEvent)
            send(endEvent)
        }

        // 置 Pending/进入执行前取一次最新快照：请求发出后被禁用的工具不得进入
        // Pending 卡住审批。快照刷新失败不回落旧表，免审批的调用直接写非空
        // unavailable 结果（解除 pending、不算执行统计）；执行守卫在 body 内仍会
        // 按最新 DB 做二次确认。取消是用户语义，必须传播。
        private suspend fun gateApprovals(
            refs: List<ToolPartRef>,
            stepSnapshots: ExecutionSnapshots,
        ): List<ToolPartRef> {
                val cli = provider as? ProviderSetting.AntigravityCli
                if (refs.any { ref ->
                        ref.tool.metadata?.get(CLI_SOURCE)?.let { it != JsonPrimitive(cli?.sourceRevision) } == true
                    }
                ) throw CliSourceException("本机 CLI 来源已变化，请重新确认工具请求")
                if (cli != null) {
                    val implementation = providerManager.getProviderByType(cli)
                    if (implementation is AntigravityCliProvider) implementation.runtime.requireCurrent(cli)
                }
                val approvalSnapshot = runCatching { stepSnapshots.current(ToolReuseTarget.Approval) }
                    .onFailure { failure ->
                        if (failure is CancellationException) throw failure
                        Log.w(TAG, "generateText: tool snapshot refresh failed before approval gating", failure)
                    }
                    .getOrNull()
                schedulingSnapshot = approvalSnapshot
                var hasPendingApproval = false
                val gated = refs.map { ref ->
                    val tool = ref.tool
                    when (tool.approvalState) {
                        // 已拒绝/已回答：用户已结算，不执行工具，交由执行阶段按原态写入真实结果
                        is ToolApprovalState.Denied,
                        is ToolApprovalState.Answered -> ref
                        // 仍在等审批（同一批里还有没处理的）：快照瞬时失败时保留待决态不误杀；
                        // 快照可用时仍做绑定与权限复核，防止已失效调用长期卡在待审。
                        ToolApprovalState.Pending -> when {
                            approvalSnapshot == null -> {
                                hasPendingApproval = true
                                ref
                            }
                            !stillAuthorized(ref, approvalSnapshot) -> ref.unavailable(approvalSnapshot)
                            else -> {
                                hasPendingApproval = true
                                ref
                            }
                        }
                        // 已批准：快照取不到则明确受限（不回落旧表、不误判为绑定失效）；
                        // 快照可用时复核绑定/权限及审批目标是否变化，变化则刷新差异与新的 decisionId 并退回待审批。
                        ToolApprovalState.Approved -> when {
                            approvalSnapshot == null -> ref.snapshotRefreshFailed()
                            !stillAuthorized(ref, approvalSnapshot) -> ref.unavailable(approvalSnapshot)
                            else -> {
                                val previous = tool.review
                                val inspect = approvalSnapshot.bindings[tool.toolName]?.prepareApprovalMetadata
                                if (previous != null && inspect != null) {
                                    val latest = inspect(tool.inputAsJson())?.obj(TOOL_REVIEW)
                                    if (previous.matchesApprovalTarget(latest)) {
                                        ref
                                    } else if (latest != null) {
                                        hasPendingApproval = true
                                        val mergedMeta = replaceToolProgressMetadata(
                                            tool.metadata,
                                            JsonObject(mapOf(TOOL_REVIEW to latest.refreshedReview())),
                                        )
                                        ref.copy(tool = tool.copy(approvalState = ToolApprovalState.Pending, metadata = mergedMeta))
                                    } else {
                                        ref.unavailable(approvalSnapshot)
                                    }
                                } else {
                                    ref
                                }
                            }
                        }
                        // 免审批新调用：快照取不到则明确受限（不回落旧表复活已关能力，也不误判为绑定失效）；
                        // 快照可用时先校验绑定/权限，再按最新策略决定是否置 Pending。
                        ToolApprovalState.Auto -> when {
                            approvalSnapshot == null -> ref.snapshotRefreshFailed()
                            !stillAuthorized(ref, approvalSnapshot) -> ref.unavailable(approvalSnapshot)
                            else -> {
                                val toolDef = approvalSnapshot.bindings[tool.toolName]
                                // 当前表里没有定义（模型幻觉/工具已关）→ 放行到执行阶段写
                                // "Tool not found" 错误 JSON 回灌，不置 Pending、不做近似匹配。
                                val parsedArgs = tool.inputAsJson()
                                if (toolDef != null && toolDef.needsApproval(parsedArgs)) {
                                    hasPendingApproval = true
                                    val approvalMeta = toolDef.prepareApprovalMetadata?.invoke(parsedArgs)
                                    val mergedMeta = if (approvalMeta != null) {
                                        replaceToolProgressMetadata(tool.metadata, approvalMeta)
                                    } else {
                                        tool.metadata
                                    }
                                    ref.copy(tool = tool.copy(approvalState = ToolApprovalState.Pending, metadata = mergedMeta))
                                } else {
                                    ref
                                }
                            }
                        }
                    }
                }
                // 有调用改成了 Pending（或写了 unavailable）就先写回消息
                val changed = gated.map { it.tool } != refs.map { it.tool }
                if (changed) {
                    val gatedByIndex = gated.associate { it.partIndex to it.tool }
                    val lastMessage = messages.last()
                    val updatedParts = lastMessage.parts.mapIndexed { index, part ->
                        gatedByIndex[index]
                            ?.takeIf { part is UIMessagePart.Tool && part.toolCallId == it.toolCallId }
                            ?: part
                    }
                    messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
                }
                if (hasPendingApproval) {
                    val targetAssistant = messages.last()
                    if (work != null) {
                        checkpointBatch = true
                        val pendingIndices = gated
                            .filter { it.tool.isPending }
                            .map { it.partIndex }
                        val prepared = work.prepareApprovalHistory(
                            modelMessages = messages,
                            targetAssistantId = targetAssistant.id,
                            pendingModelIndices = pendingIndices,
                            stepMap = activeStepMap?.takeIf {
                                it.messageId == targetAssistant.id || it.rootMessageId == targetAssistant.id
                            },
                        )
                        // A pending card may be saved by the chat as soon as the first
                        // independent read returns. Bind the batch before either becomes visible.
                        check(
                            work.ledger.storeHistory(
                                work.task,
                                JsonInstant.encodeToString(prepared.ledgerMessages),
                                prepared.approvalMessage,
                            )
                        )
                        approvalMessageId = prepared.approvalMessage.id
                    } else {
                        approvalMessageId = targetAssistant.id
                    }
                } else {
                    approvalMessageId = null
                }
                if (changed) send(GenerationChunk.Messages(messages, activeStepMap, activeStepMap?.messageId, activeAgyRequest))
                if (contextRun != null) {
                    val calls = if (hasPendingApproval) gated else refs
                    calls.forEach {
                        val origSlot = tryResolveOriginalSlot(activeStepMap, messages[it.messageIndex].id, it.partIndex)
                            ?: it.partIndex
                        contextRun.recordTool(messages[it.messageIndex], origSlot, it.tool)
                    }
                }
                return gated
            }

        private suspend fun runModelStep(
            stepIndex: Int,
            replacedByBatch: Boolean,
            stepSnapshots: ExecutionSnapshots,
        ): ObservedModelStepResult {
            if (isPersistenceAborted?.invoke() == true) {
                throw CancellationException("Persistence aborted")
            }
            work?.applyDeferredDeliveryIfNeeded(messages)?.let { updated ->
                if (updated !== messages) messages = updated
            }
            // 本轮助手消息已有的 part 来自之前的步骤（或续写前的内容），不再转换
            val stepTail = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
            val newPartsFrom = stepTail?.parts?.size ?: 0
            val plannedAnswerId = if (stepTail == null) {
                currentCoroutineContext()[ReplyAttempt]?.takeIf {
                    it.conversationId == conversationId && (usageTag == null || usageTag.source == UsageSource.CHAT) &&
                        stepIndex == consumedSteps
                }?.answerId ?: Uuid.random()
            } else null
            activeStepMap = if (stepTail != null) {
                bindExistingAssistantStepMap(stepTail, activeStepMap, replacedByBatch)
            } else {
                StepSlotMap.forNewAssistant(checkNotNull(plannedAnswerId))
            }
            val continuing = continuation
            continuation = null
            onStepInput?.invoke(messages, continuing)
            activeAgyRequest = null
            val agyReply = onAgyReply.takeIf { continuing == null }
            val agy = if (provider is ProviderSetting.AntigravityCli) {
                AgyProviderAttempt(
                    dispatch = agyDispatch,
                    work = work.takeIf { continuing == null },
                    queueOwner = work,
                    conversationId = archiveConversationId,
                    archiveEpoch = archiveEpoch,
                )
            } else null
            return ModelStepRun(
                stepIndex = stepIndex,
                stepTail = stepTail,
                newPartsFrom = newPartsFrom,
                plannedAnswerId = plannedAnswerId,
                continuing = continuing,
                agyReply = agyReply,
                agy = agy,
            ).execute(stepSnapshots)
        }

        private inner class ModelStepRun(
            private val stepIndex: Int,
            private val stepTail: UIMessage?,
            private val newPartsFrom: Int,
            private val plannedAnswerId: Uuid?,
            private val continuing: TextContinuation?,
            private val agyReply: (suspend (AgyReplyFrame) -> Unit)?,
            private val agy: AgyProviderAttempt?,
        ) {
            private var lastShownReply: UIMessage? = null
            private var activeRequestId: String? = null
            private var requestOpened = false
            private var deliveredTerminalId: Uuid? = null
            private var stepFailure: Throwable? = null
            private var cancelCallbackError: Throwable? = null
            private var terminalCallbackFailed = false
            private var pendingOutcomeCandidate: PendingOutcomeCandidate? = null
            private var acceptedContinuationSuffix: String? = null
            private var stepOutcomeHolder: GenerationStepOutcome? = null
            private var settledRetry = false
            private var isImagePartialFailure = false

            suspend fun execute(stepSnapshots: ExecutionSnapshots): ObservedModelStepResult {
                try {
                    val received = ProviderStepRun(
                        codexTask = currentCoroutineContext()[CodexTask].takeIf { provider is ProviderSetting.Codex },
                        stepFreehand = currentCoroutineContext()[FreehandBashExecutor],
                    ).execute()
                    processReceivedStep(received)
                } catch (failure: Throwable) {
                    stepFailure = failure
                    cancelCallbackError?.let { cbErr ->
                        failure.attachSuppressedPreservingRoot(cbErr)
                    }
                    throw failure
                } finally {
                    withContext(NonCancellable) {
                        finalizeAttempt()
                    }
                }
                return completeStepAndGate(stepSnapshots)
            }

            private suspend fun settleForPreservation(
                    updated: List<UIMessage>,
                    attemptSnapshot: ChatToolSnapshot,
                    stripNewUnexecutedTools: Boolean = false,
                ): List<UIMessage>? {
                    if (continuing != null) return null
                    val pseudoIo = attemptSnapshot.pseudoIoFor(model)
                    val sanitizedLast = updated.last().withoutTemporaryImagePreviews().let { msg ->
                        if (!stripNewUnexecutedTools) msg
                        else if (pseudoIo == null) msg.withoutNewUnexecutedTools(newPartsFrom, trackPartIndexes = true)
                        else msg.withoutNewUnexecutedTools(newPartsFrom, trackPartIndexes = true) { tool ->
                            tool.toolName != pseudoIo.read && tool.toolName != pseudoIo.write
                        }
                    }
                    val settled = sanitizedLast
                        .settleInterruptedAttempt(newPartsFrom, pseudoIo, json, attemptSnapshot.texts)
                        ?.withoutTemporaryImagePreviews()
                        ?.let { if (stripNewUnexecutedTools) it.withoutNewUnexecutedTools(newPartsFrom, trackPartIndexes = true) else it }
                        ?: return null
                    val transformed = updated.replaceLast(settled).withTransformedStep(newPartsFrom) {
                        it.transforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings,
                            turn = turn,
                        ).visualTransforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings,
                            turn = turn,
                        )
                    }
                    return transformed.replaceLast(
                        transformed.last()
                            .withoutTemporaryImagePreviews()
                            .let { if (stripNewUnexecutedTools) it.withoutNewUnexecutedTools(newPartsFrom, trackPartIndexes = true) else it }
                            .finishReasoning()
                            .copy(
                                finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                            )
                    )
                }

                private suspend fun handlePrepareAttempt() {
                    val replySink = agyReply ?: return
                    pendingOutcomeCandidate = null
                    val previousId = activeRequestId
                    if (requestOpened && previousId != null) {
                        requestOpened = false
                        activeRequestId = null
                        replySink(
                            AgyReplyFrame.Closed(
                                AgyFacts(previousId, emptyList(), emptyList(), null),
                                null,
                            )
                        )
                    }
                }

                private suspend fun handleStartAttempt(reqId: String, baseId: Uuid, stepBaseId: Uuid?) {
                    val replySink = checkNotNull(agyReply)
                    activeRequestId = reqId
                    activeAgyRequest = reqId
                    replySink(AgyReplyFrame.Started(reqId, baseId, stepBaseId))
                    requestOpened = true
                }

                private suspend fun handleUpdateMessages(
                    updated: List<UIMessage>,
                    attemptSnapshot: ChatToolSnapshot,
                    pass: VisualPass,
                ) {
                    // Do not expose the copied anchor or an unverified replacement as a live edit.
                    if (continuing != null) return
                    // 循环内部保留原始内容（think 标签等要等这一步结束才真正处理），
                    // 发出去的是本步新 part 做过视觉转换的版本
                    messages = updated
                    // 伪工具读写：write 还在传的参数先显示成回复文字
                    val shown = attemptSnapshot.pseudoIoFor(model)?.let { names ->
                        updated.replaceLast(PseudoIo.preview(updated.last(), newPartsFrom, names))
                    } ?: updated
                    val transformed = shown.withTransformedStep(newPartsFrom) {
                        it.visualTransforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings,
                            turn = turn,
                            visualPass = pass,
                        )
                    }.let { list ->
                        if (agyReply != null && list.isNotEmpty()) {
                            list.replaceLast(list.last().withoutNewUnexecutedTools(newPartsFrom, trackPartIndexes = true))
                        } else list
                    }
                    // 定稿帧和上一帧显示得一样就不再发，免得每次停顿都多一轮会话合并和通知
                    val reply = transformed.lastOrNull()
                    if (pass != VisualPass.SETTLED_PREVIEW || reply != lastShownReply) {
                        lastShownReply = reply
                        if (reply != null) currentCoroutineContext()[TavernGeneration]?.stream(reply)
                        if (agyReply != null) {
                            val reqId = checkNotNull(activeRequestId)
                            agyReply(
                                AgyReplyFrame.Update(
                                    request = reqId,
                                    frame = GenerationChunk.Messages(
                                        transformed,
                                        activeStepMap,
                                        activeStepMap?.messageId,
                                        reqId,
                                    ),
                                    phase = AgyReplyFrame.Phase.PREVIEW,
                                )
                            )
                        } else {
                            send(GenerationChunk.Messages(transformed, activeStepMap, activeStepMap?.messageId))
                        }
                    }
                }

                private suspend fun handleDiscardBodylessPreview(bodylessFrame: List<UIMessage>) {
                    val replySink = agyReply ?: return
                    if (lastShownReply != null) {
                        val reqId = activeRequestId
                        if (reqId != null) {
                            replySink(
                                AgyReplyFrame.Update(
                                    request = reqId,
                                    frame = GenerationChunk.Messages(
                                        bodylessFrame,
                                        activeStepMap,
                                        activeStepMap?.messageId,
                                        reqId,
                                    ),
                                    phase = AgyReplyFrame.Phase.INTERRUPTED,
                                )
                            )
                        }
                        lastShownReply = null
                    }
                }

                private suspend fun handleInterruptedAttempt(attempt: RetainedAttempt) {
                    val replySink = checkNotNull(agyReply)
                    val reqId = checkNotNull(activeRequestId)
                    try {
                        replySink(AgyReplyFrame.Interrupted(reqId, attempt))
                    } catch (err: Throwable) {
                        terminalCallbackFailed = true
                        if (cancelCallbackError == null) cancelCallbackError = err
                        throw err
                    }
                    activeStepMap = if (attempt.hasStepBase) {
                        activeStepMap?.forAttemptReplacement(attempt.nextId)
                            ?: StepSlotMap.forNewAssistant(attempt.nextId)
                    } else {
                        StepSlotMap.forNewAssistant(attempt.nextId)
                    }
                    lastShownReply = null
                }

                private suspend fun handleFailedAttempt(
                    interrupted: List<UIMessage>,
                    attemptSnapshot: ChatToolSnapshot,
                ) {
                    val replySink = checkNotNull(agyReply)
                    val settled = settleForPreservation(
                        interrupted,
                        attemptSnapshot,
                        stripNewUnexecutedTools = true,
                    )
                    val reqId = checkNotNull(activeRequestId)
                    if (settled == null) {
                        if (lastShownReply != null) {
                            val stripped = interrupted.replaceLast(
                                interrupted.last()
                                    .withoutTemporaryImagePreviews()
                                    .withoutNewUnexecutedTools(newPartsFrom, trackPartIndexes = true)
                            )
                            try {
                                replySink(
                                    AgyReplyFrame.Update(
                                        request = reqId,
                                        frame = GenerationChunk.Messages(stripped, activeStepMap, stripped.last().id, reqId),
                                        phase = AgyReplyFrame.Phase.FAILED,
                                    )
                                )
                            } catch (err: Throwable) {
                                terminalCallbackFailed = true
                                throw err
                            }
                            lastShownReply = null
                        }
                        return
                    }
                    val last = settled.last()
                    val closed = settled.replaceLast(
                        last.copy(stopReason = last.stopReason ?: MessageStopReason.INCOMPLETE)
                    )
                    messages = closed
                    try {
                        replySink(
                            AgyReplyFrame.Update(
                                request = reqId,
                                frame = GenerationChunk.Messages(closed, activeStepMap, last.id, reqId),
                                phase = AgyReplyFrame.Phase.FAILED,
                            )
                        )
                        deliveredTerminalId = last.id
                    } catch (err: Throwable) {
                        terminalCallbackFailed = true
                        throw err
                    }
                }

                private suspend fun handlePreserveInterruptedAttempt(
                    updated: List<UIMessage>,
                    attemptSnapshot: ChatToolSnapshot,
                ): Boolean {
                    val finalized = settleForPreservation(updated, attemptSnapshot) ?: return false
                    messages = finalized
                    send(GenerationChunk.Messages(finalized, activeStepMap, activeStepMap?.messageId))
                    return true
                }

                private suspend fun handleCancelledRetainedAttempt(
                    retained: List<UIMessage>,
                    attemptSnapshot: ChatToolSnapshot,
                ) {
                    if (continuing != null) return
                    val cleaned = retained.replaceLast(retained.last().withoutTemporaryImagePreviews(trackPartIndexes = true))
                    val shown = attemptSnapshot.pseudoIoFor(model)?.let { names ->
                        cleaned.replaceLast(PseudoIo.preview(cleaned.last(), newPartsFrom, names))
                    } ?: cleaned
                    val transformed = shown.withTransformedStep(newPartsFrom) {
                        it.visualTransforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings,
                            turn = turn,
                            visualPass = VisualPass.SETTLED_PREVIEW,
                        )
                    }.let { list ->
                        val stripped = list.last()
                            .withoutTemporaryImagePreviews(trackPartIndexes = true)
                            .let { if (agyReply != null) it.withoutNewUnexecutedTools(newPartsFrom, trackPartIndexes = true) else it }
                        list.replaceLast(stripped)
                    }
                    messages = transformed
                    val retainedStepMap = activeStepMap
                    if (agyReply != null) {
                        val reqId = activeRequestId
                        if (reqId != null) {
                            try {
                                agyReply(
                                    AgyReplyFrame.Update(
                                        request = reqId,
                                        frame = GenerationChunk.Messages(
                                            transformed,
                                            retainedStepMap,
                                            retainedStepMap?.messageId,
                                            reqId,
                                        ),
                                        phase = AgyReplyFrame.Phase.CANCELLED,
                                    )
                                )
                                deliveredTerminalId = transformed.last().id
                            } catch (err: Throwable) {
                                terminalCallbackFailed = true
                                if (cancelCallbackError == null) cancelCallbackError = err
                                throw err
                            }
                        }
                    } else {
                        onCancelledRetainedStepReply?.invoke(CancelledRetainedReply(transformed, retainedStepMap))
                        onCancelledRetainedReply?.invoke(transformed)
                        val retainedChunk = GenerationChunk.Messages(transformed, retainedStepMap, retainedStepMap?.messageId)
                        notifyObserver(eventsObserver, retainedChunk)
                        if (!isClosedForSend) {
                            runCatching { send(retainedChunk) }
                        }
                    }
                }

                private inner class ProviderStepRun(
                    private val codexTask: CodexTask?,
                    private val stepFreehand: FreehandBashExecutor?,
                ) {
                    private var requestMessages: List<UIMessage> = this@ObservedGenerationRun.messages
                    private val publishPreview: Boolean = assistant.streamOutput
                    private val requestInputs = ProviderRequestInputs(
                        deliverProjects = continuing == null,
                        cliChat = cliChat,
                        cliBackground = usageTag?.source == UsageSource.MEMORY,
                        managedContext = managedContext,
                        assistant = assistant,
                        settings = settings,
                        transformers = inputTransformers,
                        model = requestModel,
                        provider = provider,
                        snapshotProvider = requestSnapshotProvider,
                        memories = memories ?: emptyList(),
                        requestSessionId = requestSessionId,
                        processingStatus = processingStatus,
                        conversationSystemPrompt = conversationSystemPrompt,
                        turn = turn,
                        conversationId = conversationId,
                        workspaceCwd = workspaceCwd,
                        exposeUpload = exposeUpload,
                        requestConversationTitle = titleStillNeeded,
                    )

                    // 本次成功 attempt 的观测结果。重试时在 attempt 开始时重置, 失败 attempt 的
                    // 统计被丢弃, 保证“一次成功的 provider 请求恰一次 StepFinished”的口径。
                    private var stepUsage: TokenUsage? = null
                    private var stepFinishReason: String? = null
                    private var stepConversationTitle: String? = null
                    // 本次 step 成功 attempt 使用的工具快照（签发绑定/审批判定的冻结表）。
                    private var stepSnapshot: ChatToolSnapshot? = null

                    // 每次重试都从本次模型调用开始前的消息快照重新合并，避免将重试响应
                    // 追加到已经展示的半截回复后面。预先创建助手消息可让所有尝试复用同一 ID，
                    // ChatService 因而会覆盖当前分支，而不是创建新的候选消息。
                    // 多轮工具调用共用同一条助手消息，消息上已有的 usage 和耗时来自之前的步骤。
                    // 本步从清空的统计开始（StreamChunkHandler 的 merge 只适合同一次请求内的
                    // 快照），结束时再与之前的步骤累加。
                    private var stepBase: UIMessage? = requestMessages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                    // The handler only changes the assistant. Reattach this flat history when publishing.
                    private var history: List<UIMessage> = if (stepBase != null) requestMessages.dropLast(1) else requestMessages.toList()
                    private var responseBase: UIMessage = if (stepBase != null) {
                        stepBase!!.copy(
                            usage = null, generationTimeMs = null, lastUsage = null,
                            codex = null, codexTiming = null,
                            finishedAt = null, usageComplete = false, stopReason = null,
                        )
                    } else {
                        UIMessage(
                            id = plannedAnswerId ?: Uuid.random(),
                            role = MessageRole.ASSISTANT,
                            parts = emptyList(),
                            modelId = requestModel.id,
                        )
                    }
                    private var retryCount = 0
                    private var rateLimitRetries = 0
                    private var malformedToolCallRetries = 0
                    private var transientMalformedHint: String? = null
                    private var statusShown = false
                    private var disableStreamedToolArgumentsForStep = false
                    private val diagnostics = GenerationDiagnostics(provider, settings.networkSetting, statusStrings)
                    private val streamCollector = StreamAttemptCollector(generationTimeSource)

                    // 非流式拿不到首 token 时间，只能统计最后一次尝试的整个请求耗时
                    private var nonStreamRequestMark = generationTimeSource.markNow()
                    private var nonStreamCodexMillis: Long? = null

                    suspend fun execute(): GenerationStepOutcome {
                        try {
                            return if (assistant.streamOutput ||
                                provider is ProviderSetting.Codex ||
                                agyReply != null
                            ) {
                                executeStreaming()
                            } else {
                                executeNonStreaming()
                            }
                        } finally {
                            processingStatus.value = null
                        }
                    }

                    private fun UIMessage.withCliInput(): UIMessage =
                        if (agy == null) this else withAgyFacts(agy.input, agy.cliNotices)

                    private fun UIMessage.withRequestTiming(base: UIMessage?, elapsedMs: Long?): UIMessage {
                        if (provider !is ProviderSetting.Codex && base?.hasCodexData != true) return this
                        val current = codexTask?.receipt
                        val previous = base?.codex
                        val priorTiming = base?.codexTiming
                        val priorModel = previous?.confirmedModel?.takeIf { it.isNotBlank() } ?: priorTiming?.earlierModel
                        val priorTier = previous?.confirmedTier?.takeIf { it.isNotBlank() } ?: priorTiming?.earlierTier
                        val priorEffort = previous?.effort ?: priorTiming?.earlierEffort
                        val first = base == null || (base.parts.isEmpty() && base.stepCount == null &&
                            base.usage == null && base.generationTimeMs == null && !base.hasCodexData)
                        val sameSource = when {
                            provider !is ProviderSetting.Codex || priorTiming?.sameSource == false -> false
                            current == null -> null
                            first -> true
                            // Older Codex builds already recorded step counts before receipts existed.
                            previous == null -> null
                            current.account != previous.account || current.model != previous.model || current.fast != previous.fast -> false
                            priorModel != null && current.confirmedModel != null && priorModel != current.confirmedModel -> false
                            priorTier != null && current.confirmedTier != null && priorTier != current.confirmedTier -> false
                            priorEffort != null && current.effort != null && priorEffort != current.effort -> false
                            priorTiming?.sameSource != true || current.effort != previous.effort -> null
                            priorModel == null || priorTier == null || current.confirmedModel == null || current.confirmedTier == null -> null
                            else -> true
                        }
                        val previousMs = if (first) 0L else priorTiming?.requestMs?.takeIf { it > 0 }
                        val totalMs = if (sameSource == true && usageComplete == true && elapsedMs != null && elapsedMs > 0 &&
                            previousMs != null && previousMs <= Long.MAX_VALUE - elapsedMs
                        ) previousMs + elapsedMs else null
                        return copy(
                            contextLength = codexTask?.turn?.contextLength.takeIf { sameSource == true },
                            codex = current ?: previous,
                            codexTiming = UIMessage.CodexTiming(
                                totalMs, sameSource,
                                earlierModel = priorModel.takeIf { sameSource == null && current?.confirmedModel == null },
                                earlierTier = priorTier.takeIf { sameSource == null && current?.confirmedTier == null },
                                earlierEffort = priorEffort.takeIf { sameSource == null && current?.effort == null },
                            ),
                        )
                    }

                    private fun List<UIMessage>.withStepStats(
                        firstChunkElapsedMs: Long,
                        hasCompleteUsage: Boolean,
                        requestMillis: Long? = null,
                    ): List<UIMessage> = StepMessages(
                        history,
                        last().withStepStats(
                            stepBase = stepBase,
                            stepTimeMillis = if (publishPreview) {
                                firstChunkElapsedMs
                            } else {
                                requestMillis ?: firstChunkElapsedMs
                            },
                            hasCompleteUsage = hasCompleteUsage,
                            stepFinished = requestMillis != null,
                        ).withRequestTiming(stepBase, requestMillis).withModelSnapshot(
                            requestModel,
                            requestModel.findProvider(settings.providers, checkOverwrite = false)?.avatar,
                        ).withCliInput()
                    )

                    private fun buildOutcome(): GenerationStepOutcome = GenerationStepOutcome(
                        messages = requestMessages,
                        usage = stepUsage,
                        finishReason = stepFinishReason,
                        toolSnapshot = stepSnapshot,
                        conversationTitle = stepConversationTitle,
                        agyDelivery = agy?.delivery,
                        agyHistoryOnlyClipped = agy?.historyOnlyClipped == true,
                    )

                    private suspend fun buildCurrentAttempt(allowStreamedToolArguments: Boolean = true): ProviderAttemptRequest {
                        val request = buildCurrentProviderRequest(requestInputs, requestMessages, allowStreamedToolArguments)
                        if (continuing == null) {
                            val run = currentCoroutineContext()[WorkRun]
                            if (provider is ProviderSetting.AntigravityCli) run?.validateDelivery(request.internalMessages)
                            else run?.beforeSend(request.internalMessages)
                            return request
                        }
                        check(currentCoroutineContext()[WorkRun]?.mayContinueText() != false) {
                            "原任务或授权已变化，已保留续写前的正文。"
                        }
                        val reply = request.internalMessages.lastOrNull { it.id == requestMessages.last().id }
                        check(reply?.toRawText()?.endsWith(continuing.anchor) == true) { "原稿末尾已变化，自动续写已停止。" }
                        val system = UIMessage.system(continuing.instruction).copy(isSynthetic = true)
                        return request.copy(
                            internalMessages = listOf(system) + request.internalMessages,
                            params = request.params.copy(
                                tools = emptyList(), model = requestModel.copy(tools = emptySet()), requestConversationTitle = false,
                            ),
                        )
                    }

                    // 接口拒收整理后的历史时退回上一版，并记下原因，重试和之后的请求都会告诉模型。
                    private suspend fun rollbackFreehandEdit(error: Throwable): Boolean {
                        if ((stepFreehand?.store ?: managedContext?.store)?.rollback(error) != true) return false
                        val detail = generateSequence(error) { it.cause }.filterIsInstance<HttpException>().first().message
                        requestMessages = if (stepFreehand != null) requestMessages.withFreehandEdit(FreehandEditDrop.REJECTED, detail)
                            else requestMessages.withRejectedContext(detail)
                        this@ObservedGenerationRun.messages = requestMessages
                        saveFreehandCheckpoint(requestMessages)
                        send(GenerationChunk.Messages(requestMessages, activeStepMap, activeStepMap?.messageId, activeAgyRequest))
                        return true
                    }

                    private suspend fun executeStreaming(): GenerationStepOutcome {
                        while (true) {
                            // 每个 attempt（含重试）重新取完整快照 + 重建 prompt/params；
                            // 失败不落盘，成功 attempt 的快照即本 step 的签发冻结表。
                            // 构建后复查快照时效（见 buildCurrentAttempt）。
                            val attempt = buildCurrentAttempt(
                                allowStreamedToolArguments = !disableStreamedToolArgumentsForStep,
                            )
                            val internalMessages = transientMalformedHint?.let { hint ->
                                attempt.internalMessages + UIMessage(
                                    role = MessageRole.USER,
                                    parts = listOf(UIMessagePart.Text(hint)),
                                )
                            } ?: attempt.internalMessages
                            val request = StreamRequest(attempt, internalMessages, diagnostics.begin())
                            try {
                                val (outcome, requestMillis) = request.collect()
                                acceptOutcome(request, outcome, requestMillis)?.let { return it }
                            } catch (error: Throwable) {
                                handleStreamFailure(error, request)
                            }
                        }
                    }

                    private inner class StreamRequest(
                        val attempt: ProviderAttemptRequest,
                        private val internalMessages: List<UIMessage>,
                        private val trace: GenerationTrace,
                    ) {
                        var failureState: StreamAttemptFailure? = null
                        private var requestId: String? = null
                        private var pending: StreamAttemptCollector.Pending? = null

                        suspend fun collect(): Pair<StreamAttemptOutcome, Long> {
                            attempt.projectDelivery?.record(currentCoroutineContext()[ContextRun])
                            notifyRequestObserver(requestObserver, provider, internalMessages, attempt.params, requestMessages)
                            return withProviderObservers(
                                agy = agy,
                                trace = trace,
                                processingStatus = processingStatus,
                                onSwitched = { statusShown = true },
                            ) {
                                collectObserved()
                            }
                        }

                        private suspend fun collectObserved(): Pair<StreamAttemptOutcome, Long> {
                            attempt.checkProjectScope()
                            if (agy != null || agyReply != null) {
                                if (agyReply != null) handlePrepareAttempt()
                                val reqId = Uuid.random().toHexString()
                                requestId = reqId
                                pending = if (agyReply != null) StreamAttemptCollector.Pending() else null
                                agy?.prepareRequest(reqId, pending)
                                agy?.origins = attempt.origins
                                if (agyReply != null) handleStartAttempt(reqId, responseBase.id, stepBase?.id)
                            }
                            codexTask?.receipt = null
                            if (internalMessages.showsImageShrink(provider, processingStatus)) statusShown = true
                            val started = generationTimeSource.markNow()
                            val stream = providerImpl.streamText(
                                providerSetting = provider,
                                messages = internalMessages,
                                params = attempt.params,
                            )
                            val collected = collectStream(stream)
                            val elapsedMs = started.elapsedNow().inWholeMilliseconds
                            val reqId = requestId
                            if (agyReply != null && reqId != null) {
                                val withStats = collected.messages.withStepStats(
                                    collected.firstChunkElapsedMs ?: 0L,
                                    collected.hasCompleteUsage,
                                    elapsedMs,
                                )
                                pendingOutcomeCandidate = PendingOutcomeCandidate(
                                    requestId = reqId,
                                    outcome = collected,
                                    snapshot = attempt.snapshot,
                                    stepMap = activeStepMap,
                                    messagesWithStats = withStats,
                                )
                            }
                            return collected to elapsedMs
                        }

                        private suspend fun collectStream(stream: Flow<StreamChunk>): StreamAttemptOutcome =
                            streamCollector.collectAttempt(
                                stream = stream,
                                model = requestModel,
                                responseBase = responseBase,
                                publishPreview = publishPreview,
                                previewCoalesceMs = STREAM_PREVIEW_COALESCE_MS,
                                previewSettleMs = STREAM_PREVIEW_SETTLE_MS,
                                cancelRetention = if (agyReply != null) {
                                    CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING
                                } else {
                                    CancelledRetentionPolicy.WHEN_NO_LIVE_PREVIEW
                                },
                                hasRetainableContent = { cleaned ->
                                    cleaned.hasRetainableStepContent(
                                        newPartsFrom = stepBase?.parts?.size ?: 0,
                                        requirePersistedImages = persistGeneratedImage != null,
                                        requireVisibleAgyText = agyReply != null,
                                    )
                                },
                                onImageSnapshot = persistGeneratedImage?.let { persist ->
                                    { chunk -> persistStreamImage(persist, chunk) }
                                },
                                onPreview = { published, settled ->
                                    handleUpdateMessages(
                                        published,
                                        attempt.snapshot,
                                        if (settled) VisualPass.SETTLED_PREVIEW else VisualPass.PREVIEW,
                                    )
                                },
                                onCancelledRetained = { retained ->
                                    handleCancelledRetainedAttempt(retained, attempt.snapshot)
                                },
                                onChunkReceived = {
                                    if (retryCount > 0 || rateLimitRetries > 0 || statusShown) {
                                        processingStatus.value = null
                                        statusShown = false
                                    }
                                },
                                formatSnapshot = { snap, elapsedMs, hasCompleteUsage, _ ->
                                    snap.withStepStats(elapsedMs, hasCompleteUsage)
                                },
                                shouldSuppressFinish = { finish, currentMessage, imageFailureCount ->
                                    (imageFailureCount > 0 || finish.finishReason == AI_IMAGE_GENERATION_FAILED_FINISH_REASON) &&
                                        (currentMessage == null ||
                                            !currentMessage
                                                .withoutTemporaryImagePreviews()
                                                .hasDeliveredStepOutput(
                                                    newPartsFrom = stepBase?.parts?.size ?: 0,
                                                    requirePersistedImages = persistGeneratedImage != null,
                                                ))
                                },
                                ignoreLeadingNonVisibleChunks = agy != null,
                                onReset = if (agyReply == null) null else ::reset,
                                pending = pending,
                                onFailure = { failureState = it },
                            )

                        private suspend fun persistStreamImage(
                            persist: suspend (UIMessagePart.Image) -> Result<UIMessagePart.Image>,
                            chunk: StreamChunk.ImageSnapshot,
                        ): Result<UIMessagePart.Image> {
                            val url = if (chunk.data.startsWith("data:")) {
                                chunk.data
                            } else {
                                val mime = chunk.mimeType?.takeIf { it.isNotBlank() } ?: "image/png"
                                "data:$mime;base64,${chunk.data}"
                            }
                            return persist(
                                UIMessagePart.Image(
                                    url = url,
                                    metadata = chunk.metadata.withoutImageStageMetadata(),
                                )
                            )
                        }

                        private suspend fun reset(partial: List<UIMessage>): UIMessage? {
                            val newFrom = stepBase?.parts?.size ?: 0
                            val settled = settleForPreservation(
                                partial,
                                attempt.snapshot,
                                stripNewUnexecutedTools = true,
                            )
                            if (settled == null) {
                                val stripped = partial.replaceLast(
                                    partial.last()
                                        .withoutTemporaryImagePreviews()
                                        .withoutNewUnexecutedTools(newFrom, trackPartIndexes = true)
                                )
                                handleDiscardBodylessPreview(stripped)
                                return null
                            }
                            val last = settled.last()
                            val hasNewRetainable = last.parts.drop(newFrom.coerceIn(0, last.parts.size)).any { part ->
                                when (part) {
                                    is UIMessagePart.Text -> part.text.hasVisibleAgyText()
                                    is UIMessagePart.Image -> !part.isTemporaryImagePreview() &&
                                        part.url.isNotBlank() &&
                                        (persistGeneratedImage == null || !part.url.startsWith("data:"))
                                    else -> false
                                }
                            }
                            if (!hasNewRetainable) {
                                handleDiscardBodylessPreview(settled)
                                return null
                            }
                            val old = responseBase.id
                            val next = Uuid.random()
                            val map = activeStepMap
                            val closed = settled.replaceLast(
                                last.copy(stopReason = last.stopReason ?: MessageStopReason.INCOMPLETE)
                            )
                            handleInterruptedAttempt(
                                RetainedAttempt(
                                    frame = GenerationChunk.Messages(closed, map, old, requestId),
                                    nextId = next,
                                    hasStepBase = stepBase != null,
                                )
                            )
                            stepBase = stepBase?.copy(id = next)
                            stepBase?.let { requestMessages = requestMessages.replaceLast(it) }
                            responseBase = responseBase.copy(id = next, stopped = null)
                            return responseBase
                        }
                    }

                    private suspend fun acceptOutcome(
                        request: StreamRequest,
                        outcome: StreamAttemptOutcome,
                        requestMillis: Long,
                    ): GenerationStepOutcome? {
                        var attemptFinishReason = outcome.finishReason
                        val imageFailed = outcome.imageFailureCount > 0 ||
                            attemptFinishReason == AI_IMAGE_GENERATION_FAILED_FINISH_REASON
                        if (imageFailed) {
                            val hasDeliveredOutput = outcome.hasIngested && outcome.messages.last().hasDeliveredStepOutput(
                                newPartsFrom = stepBase?.parts?.size ?: 0,
                                requirePersistedImages = persistGeneratedImage != null,
                            )
                            if (!hasDeliveredOutput) {
                                if (agyReply != null) pendingOutcomeCandidate = null
                                val storageFailure = outcome.lastImageFailure is IOException
                                throw ImageGenerationFailedException(
                                    message = if (storageFailure) {
                                        "Failed to save generated image"
                                    } else {
                                        "Image generation failed"
                                    },
                                    kind = if (storageFailure) {
                                        CodexExplicitFailureKind.LOCAL_STORAGE_FAILED
                                    } else {
                                        CodexExplicitFailureKind.IMAGE_GENERATION_FAILED
                                    },
                                    cause = outcome.lastImageFailure,
                                )
                            }
                            attemptFinishReason = AI_IMAGE_GENERATION_FAILED_FINISH_REASON
                        }
                        if (agy?.attempted != true && attemptFinishReason == "MALFORMED_FUNCTION_CALL" && malformedToolCallRetries < 1) {
                            malformedToolCallRetries++
                            transientMalformedHint = MALFORMED_TOOL_CALL_RETRY_HINT
                            Log.w(TAG, "ProviderStepRun: Gemini/AI Studio MALFORMED_FUNCTION_CALL on stream; retrying once with formatting hint")
                            return null
                        }
                        request.attempt.projectDelivery?.received()
                        requestMessages = outcome.messages.withStepStats(
                            outcome.firstChunkElapsedMs ?: 0L, outcome.hasCompleteUsage, requestMillis,
                        )
                        stepUsage = outcome.usage
                        stepFinishReason = attemptFinishReason
                        stepConversationTitle = outcome.conversationTitle
                        stepSnapshot = request.attempt.snapshot
                        return buildOutcome()
                    }

                    private suspend fun handleStreamFailure(error: Throwable, request: StreamRequest) {
                        if (error is CancellationException || error is ImageGenerationFailedException) {
                            throw error
                        }
                        val failure = request.failureState
                        val hasIngested = failure?.hasIngested == true
                        val effectiveError = failure?.error ?: error
                        val isCallbackError = failure?.isCallbackError == true
                        // 协议错误 (decoder 直接上抛, 或 handler/onUpdateMessages
                        // 抛出的 ToolStreamProtocolException): 先 unwrap 再分类。
                        // 整 attempt 标记失败 —— 不重试、不发 StepFinished/GenerationEnd,
                        // 由权威消费侧按 descriptor 回滚该消息到本 attempt 开始前的
                        // baseMessage (flowOn 的在途事件可能已丢, 不能靠 emit 恢复)。
                        if (agy?.attempted != true && !hasIngested && rollbackFreehandEdit(effectiveError)) {
                            if (stepBase != null) {
                                val noted = requestMessages.last()
                                stepBase = noted
                                responseBase = responseBase.copy(parts = noted.parts)
                            }
                            history = if (stepBase != null) requestMessages.dropLast(1) else requestMessages.toList()
                            return
                        }
                        val protocolError = generateSequence<Throwable>(effectiveError) { it.cause }
                            .take(8)
                            .filterIsInstance<ToolStreamProtocolException>()
                            .firstOrNull()
                        if (protocolError != null && agy?.attempted != true) {
                            // Vertex MALFORMED_FUNCTION_CALL 单次轻量重试（不留中断分支、不进网络重试额度）
                            if (continuing == null && protocolError.rawFinishReason == "MALFORMED_FUNCTION_CALL" && malformedToolCallRetries < 1) {
                                malformedToolCallRetries++
                                transientMalformedHint = MALFORMED_TOOL_CALL_RETRY_HINT
                                Log.w(TAG, "ProviderStepRun: Vertex MALFORMED_FUNCTION_CALL on stream; retrying once with formatting hint")
                                return
                            }
                            val interrupted = if (protocolError.code == "interactions_unexpected_eof" && currentCoroutineContext().isActive) {
                                diagnostics.report(protocolError, retrying = false)
                            } else null
                            // 回滚到这一步开始前的消息（含之前步骤的统计）
                            val baseMessage = stepBase ?: responseBase
                            Log.w(
                                TAG,
                                "ProviderStepRun: stream protocol failure " +
                                    "(code=${protocolError.code}, attempt=$retryCount, " +
                                    "conversation=$conversationId, assistant=${baseMessage.id}); " +
                                    "failing attempt closed",
                            )
                            throw GenerationAttemptProtocolException(
                                protocolError = interrupted?.let { ToolStreamProtocolException(protocolError.code, it.detail) }
                                    ?: protocolError,
                                conversationId = conversationId,
                                assistantMessageId = baseMessage.id,
                                attemptIndex = retryCount,
                                baseMessage = baseMessage,
                                stepMap = activeStepMap,
                            )
                        }
                        if (isCallbackError) {
                            throw effectiveError
                        }
                        if (effectiveError is StreamedArgumentsFallbackException) {
                            disableStreamedToolArgumentsForStep = true
                        }
                        val interrupted = failure?.partialMessages
                        val shouldPublishInterrupted = publishFailedAttempt(interrupted, request.attempt.snapshot, effectiveError)
                        retryAfterFailure(effectiveError, interrupted, shouldPublishInterrupted, request.attempt.snapshot)
                    }

                    private suspend fun publishFailedAttempt(
                        interrupted: List<UIMessage>?,
                        attemptSnapshot: ChatToolSnapshot,
                        effectiveError: Throwable,
                    ): Boolean {
                        val shouldPublishInterrupted = interrupted != null && if (agyReply != null) {
                            interrupted.last().hasRetainableStepContent(
                                newPartsFrom = stepBase?.parts?.size ?: 0,
                                requirePersistedImages = persistGeneratedImage != null,
                                requireVisibleAgyText = true,
                            )
                        } else if (publishPreview) {
                            interrupted.last().parts.isNotEmpty() || stepBase != null
                        } else {
                            interrupted.last().hasRetainableStepContent(
                                newPartsFrom = stepBase?.parts?.size ?: 0,
                                requirePersistedImages = persistGeneratedImage != null,
                            )
                        }
                        if (shouldPublishInterrupted) {
                            if (agyReply != null) {
                                try {
                                    handleFailedAttempt(interrupted, attemptSnapshot)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (publishError: Throwable) {
                                    effectiveError.attachSuppressedPreservingRoot(publishError)
                                    throw effectiveError
                                }
                            } else {
                                // 无论接下来重试还是失败，先把已收到的全部内容按定稿显示：合并缓冲里没发的
                                // 尾巴、节流还没追上的转换结果。等重试（可能好几秒）期间按停止，保存的也是它。
                                try {
                                    handleUpdateMessages(
                                        interrupted,
                                        attemptSnapshot,
                                        VisualPass.SETTLED_PREVIEW,
                                    )
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (publishError: Exception) {
                                    Log.w(TAG, "ProviderStepRun: publishing the failed attempt's tail failed", publishError)
                                }
                            }
                        }
                        return shouldPublishInterrupted
                    }

                    private suspend fun retryAfterFailure(
                        effectiveError: Throwable,
                        interrupted: List<UIMessage>?,
                        shouldPublishInterrupted: Boolean,
                        attemptSnapshot: ChatToolSnapshot,
                    ) {
                        if (agy?.attempted == true || (agyReply != null && shouldPublishInterrupted)) throw effectiveError
                        if (
                            awaitRateLimitRetry(
                                error = effectiveError,
                                retries = rateLimitRetries,
                                enabled = settings.networkSetting.enableRateLimitRetry,
                                processingStatus = processingStatus,
                            )
                        ) {
                            rateLimitRetries++
                        } else {
                            retryCount = awaitNetworkRetryOrThrow(
                                diagnostics = diagnostics,
                                error = effectiveError,
                                retryCount = retryCount,
                                processingStatus = processingStatus,
                                enabled = settings.networkSetting.enableAutoRetry,
                            )
                        }
                        // 确定要重试了：这次尝试已经显示出来的内容结算成「已中断」留在前一个分支，
                        // 重试写进一条新 id 的助手消息，Conversation.updateCurrentMessages 让它成为当前分支。
                        currentCoroutineContext().ensureActive()
                        val preserved = interrupted != null && handlePreserveInterruptedAttempt(interrupted, attemptSnapshot)
                        if (preserved) {
                            val oldId = stepBase?.id ?: responseBase.id
                            val freshId = Uuid.random()
                            val hasStepBase = stepBase != null
                            stepBase?.let { currentBase ->
                                val freshBase = currentBase.copy(id = freshId)
                                stepBase = freshBase
                                requestMessages = requestMessages.replaceLast(freshBase)
                            }
                            responseBase = responseBase.copy(id = freshId)
                            work?.registerAttemptReplacement(oldId, freshId, hasStepBase)
                            activeStepMap = if (hasStepBase) {
                                activeStepMap?.forAttemptReplacement(freshId) ?: StepSlotMap.forNewAssistant(freshId)
                            } else {
                                StepSlotMap.forNewAssistant(freshId)
                            }
                            onAttemptReplaced?.invoke(oldId, freshId, hasStepBase)
                        }
                    }

                    private suspend fun executeNonStreaming(): GenerationStepOutcome {
                        var nonStreamMalformedRetries = 0
                        var nonStreamMalformedHint: String? = null
                        var result: me.rerere.ai.provider.TextGenerationResult
                        while (true) {
                            result = executeProviderRequestWithRetry(
                                agy = agy,
                                rollback = { rollbackFreehandEdit(it) },
                                provider = provider,
                                processingStatus = processingStatus,
                                network = settings.networkSetting,
                            ) { trace ->
                                requestNonStreaming(trace, nonStreamMalformedHint)
                            }
                            if (agy?.attempted != true && continuing == null &&
                                result.finishReason == "MALFORMED_FUNCTION_CALL" && nonStreamMalformedRetries < 1
                            ) {
                                nonStreamMalformedRetries++
                                nonStreamMalformedHint = MALFORMED_TOOL_CALL_RETRY_HINT
                                Log.w(TAG, "ProviderStepRun: non-stream MALFORMED_FUNCTION_CALL; retrying once with formatting hint")
                                continue
                            }
                            break
                        }
                        val requestMillis = nonStreamRequestMark.elapsedNow().inWholeMilliseconds
                        mergeNonStreamingResult(result, requestMillis, nonStreamCodexMillis)
                        return buildOutcome()
                    }

                    private suspend fun requestNonStreaming(
                        trace: GenerationTrace,
                        malformedHint: String?,
                    ): me.rerere.ai.provider.TextGenerationResult {
                        // 非流式同样每 attempt 重建（快照/提示/能力/策略一致），
                        // 且构建后复查时效——发送面不落半更新快照。
                        val attempt = buildCurrentAttempt()
                        stepSnapshot = attempt.snapshot
                        val reqMessages = malformedHint?.let { hint ->
                            attempt.internalMessages + UIMessage(
                                role = MessageRole.USER,
                                parts = listOf(UIMessagePart.Text(hint)),
                            )
                        } ?: attempt.internalMessages
                        attempt.projectDelivery?.record(currentCoroutineContext()[ContextRun])
                        notifyRequestObserver(
                            requestObserver,
                            provider,
                            reqMessages,
                            attempt.params,
                            requestMessages,
                        )
                        nonStreamRequestMark = generationTimeSource.markNow()
                        var switched = false
                        return withProviderObservers(
                            agy = agy,
                            trace = trace,
                            processingStatus = processingStatus,
                            onSwitched = { switched = true },
                        ) {
                            attempt.checkProjectScope()
                            agy?.prepareRequest(Uuid.random().toHexString(), null)
                            agy?.origins = attempt.origins
                            codexTask?.receipt = null
                            if (reqMessages.showsImageShrink(provider, processingStatus)) switched = true
                            val started = generationTimeSource.markNow()
                            providerImpl.generateText(
                                providerSetting = provider,
                                messages = reqMessages,
                                params = attempt.params,
                            ).also { nonStreamCodexMillis = started.elapsedNow().inWholeMilliseconds }
                        }.also {
                            if (switched) processingStatus.value = null
                            attempt.projectDelivery?.received()
                        }
                    }

                    private suspend fun mergeNonStreamingResult(
                        result: me.rerere.ai.provider.TextGenerationResult,
                        requestMillis: Long,
                        codexMillis: Long?,
                    ) {
                        // 同流式：本步从清空的统计开始，一次请求只有一份 usage，再与之前的步骤累加
                        val currentStepBase = requestMessages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                        val stepStart = if (currentStepBase != null) {
                            requestMessages.dropLast(1) + currentStepBase.copy(
                                usage = null, generationTimeMs = null, lastUsage = null,
                                codex = null, codexTiming = null,
                                finishedAt = null, usageComplete = false, stopReason = null,
                            )
                        } else {
                            requestMessages
                        }
                        // 多步工具调用共用同一条助手消息：本步的文字/思考单独成段，不拼进上一步末尾
                        requestMessages = stepStart.handleTextGenerationResult(result = result, model = requestModel, newStep = true)
                        requestMessages = requestMessages.dropLast(1) + requestMessages.last()
                            .copy(id = plannedAnswerId ?: requestMessages.last().id, usage = result.usage)
                            .withStepStats(
                                currentStepBase, requestMillis,
                                hasCompleteUsage = result.hasCompleteUsage == true,
                                stepFinished = true,
                            )
                            .withRequestTiming(currentStepBase, codexMillis)
                            .withModelSnapshot(
                                requestModel,
                                requestModel.findProvider(settings.providers, checkOverwrite = false)?.avatar,
                            )
                            .withCliInput()
                        stepSnapshot?.let { handleUpdateMessages(requestMessages, it, VisualPass.PREVIEW) }
                        stepUsage = result.usage
                        stepFinishReason = result.finishReason
                        stepConversationTitle = result.conversationTitle
                    }
                }

                private suspend fun publishSettledFrame(publishedMessages: List<UIMessage>) {
                    if (agyReply != null) {
                        val reqId = checkNotNull(activeRequestId)
                        try {
                            agyReply(
                                AgyReplyFrame.Update(
                                    request = reqId,
                                    frame = GenerationChunk.Messages(
                                        publishedMessages,
                                        activeStepMap,
                                        activeStepMap?.messageId,
                                        reqId,
                                    ),
                                    phase = AgyReplyFrame.Phase.SETTLED,
                                )
                            )
                            deliveredTerminalId = publishedMessages.last().id
                        } catch (err: Throwable) {
                            terminalCallbackFailed = true
                            throw err
                        }
                    } else {
                        send(GenerationChunk.Messages(publishedMessages, activeStepMap, activeStepMap?.messageId))
                    }
                }

                private suspend fun processReceivedStep(received: GenerationStepOutcome) {
                    val stepOutcome = if (continuing == null) received else {
                        val prior = messages.last()
                        val candidate = received.messages.last()
                        val parts = candidate.parts.drop(prior.parts.size)
                        val suffix = if (parts.all { it is UIMessagePart.Text || it is UIMessagePart.Reasoning }) {
                            continuing.suffix(
                                parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }, received.finishReason,
                            )
                        } else null
                        acceptedContinuationSuffix = suffix
                        if (suffix == null) {
                            contextRun?.add("status", "续写衔接待核实", "保留原稿，未合并本次输出。", "continuation", failed = true)
                        }
                        val verified = candidate.copy(parts = prior.parts + listOfNotNull(suffix?.let { UIMessagePart.Text(it) }))
                        received.copy(
                            messages = messages.replaceLast(verified),
                            finishReason = if (suffix == null) "incomplete:continuation_boundary" else received.finishReason,
                        )
                    }
                    stepOutcomeHolder = stepOutcome
                    // Use the statistics frozen after collection, not the last chunk's preview.
                    // Reuse the existing final publication instead of sending another preview.
                    // 本步成功 attempt 的冻结快照：审批判定/后续签发一律查这张表，
                    // 不用最新 Override 反解 alias。
                    val issuedSnapshot = stepOutcome.toolSnapshot ?: fixedSnapshot
                    lastIssuedSnapshot = issuedSnapshot
                    val script = currentCoroutineContext()[TavernGeneration]
                    isImagePartialFailure = stepOutcome.finishReason == AI_IMAGE_GENERATION_FAILED_FINISH_REASON
                    val settled = settleReceivedStep(
                        receivedReply = stepOutcome.messages.last(),
                        newPartsFrom = newPartsFrom,
                        finishReason = stepOutcome.finishReason,
                        pseudoIo = issuedSnapshot.pseudoIoFor(model),
                        json = json,
                        texts = issuedSnapshot.texts,
                        reportResponse = { reply -> script?.reportResponse(reply, stepOutcome.usage, stepOutcome.finishReason) },
                        handleScriptFunctions = { reply -> script?.handleFunctions(reply, newPartsFrom) ?: reply },
                    )
                    settledRetry = settled.retry
                    messages = stepOutcome.messages.replaceLast(settled.message).withTransformedStep(newPartsFrom) {
                        it.transforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings,
                            turn = turn,
                        ).visualTransforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings,
                            turn = turn,
                        ).onGenerationFinish(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings,
                            turn = turn,
                            history = stepOutcome.messages.dropLast(1),
                        )
                    }
                    if (continuing != null) {
                        val reply = messages.last()
                        val original = reply.parts.take(newPartsFrom)
                        val previous = original.last() as UIMessagePart.Text
                        val extra = reply.parts.drop(newPartsFrom).filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
                        messages = messages.replaceLast(reply.copy(parts = original.dropLast(1) + previous.copy(text = previous.text + extra)))
                    }
                    messages = messages.replaceLast(
                        messages.last().withoutTemporaryImagePreviews().copy(
                            finishedAt = Clock.System.now()
                                .toLocalDateTime(TimeZone.currentSystemDefault()),
                            stopReason = if (isImagePartialFailure) MessageStopReason.INCOMPLETE else messages.last().stopReason,
                            partSourceIndexes = null,
                        )
                    )
                    // 拼接参数（{A}{B}）拆回独立调用：须在审批判定前，让每个调用按
                    // 自己的参数审批/执行/回写。诊断日志只记身份与计数，不记参数正文。
                    // 名字不在本轮表里的调用不拆（执行端只会报 not found）。
                    if (!isImagePartialFailure) {
                        val (splitLast, toolCallSplits) = messages.last()
                            .splitConcatenatedToolCalls(json, issuedSnapshot.bindings.keys)
                        if (toolCallSplits.isNotEmpty()) {
                            toolCallSplits.forEach { split ->
                                Log.w(
                                    TAG,
                                    "generateText: split concatenated tool arguments " +
                                        "(tool=${split.toolName}, callId=${split.toolCallId}, " +
                                        "segments=${split.segments}, " +
                                        "duplicatesDropped=${split.duplicatesDropped}, " +
                                        "provider=${provider::class.simpleName}, model=${model.modelId})",
                                )
                            }
                            messages = messages.dropLast(1) + splitLast
                        }
                    }
                    // Provider metadata is untrusted. Mint grants only for this successful
                    // request, after splitting so even empty or duplicate call ids stay distinct.
                    val reply = messages.last()
                    val issuedParts = mintIssuedToolParts(reply, issuedSnapshot)
                    messages = messages.replaceLast(reply.copy(parts = issuedParts))
                    if (script != null && !settled.retry && issuedParts.none { it is UIMessagePart.Tool && !it.isExecuted }) {
                        messages = messages.replaceLast(script.finish(messages.last()))
                    }
                    if (refineLocal != null && issuedParts.drop(newPartsFrom).any {
                            it is UIMessagePart.Text && me.rerere.rikkihub.data.ai.qubagu.QubaguRecord.of(it) != null
                        }) {
                        val local = messages
                        val refined = refineLocal(local.last(), newPartsFrom) {
                            publishSettledFrame(local)
                            invokeToolCheckpoint(local)
                        }
                        if (refined != messages.last()) {
                            messages = messages.replaceLast(refined)
                            publishSettledFrame(messages)
                        }
                    } else {
                        publishSettledFrame(messages)
                    }
                }

                private suspend fun mintIssuedToolParts(
                    reply: UIMessage,
                    issuedSnapshot: ChatToolSnapshot,
                ): List<UIMessagePart> = reply.parts.mapIndexed { index, part ->
                    val origSlot = tryResolveOriginalSlot(activeStepMap, reply.id, index)
                    if (index >= newPartsFrom && (part is UIMessagePart.ServerTool || part is UIMessagePart.Tool && part.isExecuted)) {
                        contextRun?.recordTool(reply, origSlot ?: index, part)
                    }
                    if (index < newPartsFrom || part !is UIMessagePart.Tool || part.isExecuted) return@mapIndexed part
                    val identity = issuedSnapshot.collaborationIdentity(part)
                    val resolvedRoute = issuedSnapshot.resolveWorkspaceTool(part.toolName, part.inputAsJson()) as? WorkspaceRouteResolution.Resolved
                    val binding = resolvedRoute?.tool?.workspaceIdentity
                    val bindingId = if (binding != null) issuedSnapshot.workspaceBindingId else null
                    val workspaceLabel = resolvedRoute?.label
                    val cliSource = (provider as? ProviderSetting.AntigravityCli)?.sourceRevision
                    if (cliSource == null && CLI_SOURCE !in part.metadata.orEmpty() &&
                        identity == null && binding == null && bindingId == null && workspaceLabel == null &&
                        COLLABORATION_GRANT !in part.metadata.orEmpty() &&
                        WORKSPACE_TOOL_IDENTITY !in part.metadata.orEmpty() &&
                        WORKSPACE_TOOL_BINDING_ID !in part.metadata.orEmpty() &&
                        WORKSPACE_TOOL_LABEL !in part.metadata.orEmpty()
                    ) return@mapIndexed part
                    val meta = part.metadata.orEmpty().toMutableMap()
                    if (cliSource == null) meta.remove(CLI_SOURCE) else meta[CLI_SOURCE] = JsonPrimitive(cliSource)
                    if (binding == null) meta.remove(WORKSPACE_TOOL_IDENTITY)
                    else meta[WORKSPACE_TOOL_IDENTITY] = JsonInstant.encodeToJsonElement(binding)
                    if (bindingId == null) meta.remove(WORKSPACE_TOOL_BINDING_ID)
                    else meta[WORKSPACE_TOOL_BINDING_ID] = JsonPrimitive(bindingId)
                    if (workspaceLabel == null) meta.remove(WORKSPACE_TOOL_LABEL)
                    else meta[WORKSPACE_TOOL_LABEL] = JsonPrimitive(workspaceLabel)
                    if (identity == null) meta.remove(COLLABORATION_GRANT)
                    else meta[COLLABORATION_GRANT] = JsonPrimitive(grant(reply.id, resolveOriginalSlot(activeStepMap, reply.id, index), part, identity))
                    part.copy(metadata = meta.takeIf { it.isNotEmpty() }?.let(::JsonObject))
                }

                private suspend fun finalizeAttempt() {
                    val failureNow = stepFailure
                    if (agyReply != null) {
                        val candidate = pendingOutcomeCandidate
                        if (candidate != null && cancelCallbackError == null && !terminalCallbackFailed) {
                            val candidateTail = candidate.messagesWithStats.lastOrNull()
                            if (candidateTail != null &&
                                candidateTail.id != deliveredTerminalId &&
                                candidateTail.withoutTemporaryImagePreviews().hasRetainableStepContent(
                                    newPartsFrom = newPartsFrom,
                                    requirePersistedImages = persistGeneratedImage != null,
                                    requireVisibleAgyText = true,
                                )
                            ) {
                                try {
                                    val toolFreeTail = candidateTail.withoutNewUnexecutedTools(
                                        newPartsFrom = newPartsFrom,
                                        trackPartIndexes = true,
                                    )
                                    val settled = settleForPreservation(
                                        candidate.messagesWithStats.replaceLast(toolFreeTail),
                                        candidate.snapshot,
                                        stripNewUnexecutedTools = true,
                                    )
                                    if (settled != null) {
                                        val safeLast = settled.last()
                                        val safeClosed = settled.replaceLast(
                                            safeLast.copy(stopReason = safeLast.stopReason ?: MessageStopReason.INCOMPLETE)
                                        )
                                        val phase = if (failureNow is CancellationException) {
                                            AgyReplyFrame.Phase.CANCELLED
                                        } else {
                                            AgyReplyFrame.Phase.FAILED
                                        }
                                        agyReply(
                                            AgyReplyFrame.Update(
                                                request = candidate.requestId,
                                                frame = GenerationChunk.Messages(
                                                    safeClosed,
                                                    candidate.stepMap,
                                                    safeLast.id,
                                                    candidate.requestId,
                                                ),
                                                phase = phase,
                                            )
                                        )
                                        deliveredTerminalId = safeLast.id
                                    }
                                } catch (fallbackErr: Throwable) {
                                    if (failureNow != null) {
                                        failureNow.attachSuppressedPreservingRoot(fallbackErr)
                                    } else {
                                        throw fallbackErr
                                    }
                                }
                            }
                        }
                        val reqId = activeRequestId
                        if (reqId != null && (agy?.attempted == true || requestOpened)) {
                            val facts = if (agy?.attempted == true) {
                                AgyFacts(
                                    request = reqId,
                                    input = agy.input,
                                    notices = agy.cliNotices,
                                    finalUsage = agy.finalUsage,
                                    finalUsageComplete = agy.finalUsageComplete,
                                )
                            } else {
                                AgyFacts(
                                    request = reqId,
                                    input = emptyList(),
                                    notices = emptyList(),
                                    finalUsage = null,
                                    finalUsageComplete = false,
                                )
                            }
                            requestOpened = false
                            try {
                                agyReply(AgyReplyFrame.Closed(facts, failureNow))
                            } catch (closeErr: Throwable) {
                                if (failureNow != null) {
                                    failureNow.attachSuppressedPreservingRoot(closeErr)
                                } else {
                                    throw closeErr
                                }
                            }
                        }
                    }
                    if (onAgyRevisionFacts != null && agy != null && agy.attempted) {
                        val reqId = agy.requestId ?: activeRequestId
                        if (reqId != null) {
                            val candidateId = stepTail?.id ?: checkNotNull(plannedAnswerId)
                            onAgyRevisionFacts(
                                candidateId,
                                AgyFacts(
                                    request = reqId,
                                    input = agy.input,
                                    notices = agy.cliNotices,
                                    finalUsage = agy.finalUsage,
                                    finalUsageComplete = agy.finalUsageComplete,
                                ),
                            )
                        }
                    }
                }

                private suspend fun completeStepAndGate(stepSnapshots: ExecutionSnapshots): ObservedModelStepResult {
                    val stepOutcome = checkNotNull(stepOutcomeHolder)

                // 本轮新产生的未执行工具调用, 带各自 part 下标。已执行 part (含同 id
                // 的旧调用) 不参与: 回写一律经 ref 定位, 不会污染历史输出。
                // 注意消息下标在生成后重新取: ProviderStepRun 会把新的 assistant
                // 消息追加到列表末尾。
                val toolCallRefs = if (isImagePartialFailure) {
                    emptyList()
                } else {
                    messages.last().parts.mapIndexedNotNull { index, part ->
                        if (part is UIMessagePart.Tool && !part.isExecuted) {
                            ToolPartRef(messages.lastIndex, index, part)
                        } else null
                    }
                }
                val plannedContinuation: TextContinuation? = if (
                    toolCallRefs.isEmpty() && !settledRetry && !isImagePartialFailure &&
                    autoContinue && stepIndex + 1 < maxSteps && work?.waiting != true &&
                    assistant.customBodies.isEmpty() && model.customBodies.isEmpty() &&
                    messages.last().parts.all { it is UIMessagePart.Text || it is UIMessagePart.Reasoning }
                ) {
                    (messages.last().parts.lastOrNull() as? UIMessagePart.Text)?.text?.let { draft ->
                        TextContinuation.plan(
                            draft, stepOutcome.finishReason, stepOutcome.usage, assistant.maxTokens, model.contextLength.toLong(),
                        )
                    }
                } else null
                if (plannedContinuation != null || (continuing != null && acceptedContinuationSuffix != null)) {
                    onContinuationDraft?.invoke(messages.last())
                }
                if (!stepOutcome.conversationTitle.isNullOrBlank()) {
                    titleStillNeeded = false
                }
                if (work != null) {
                    if (provider is ProviderSetting.AntigravityCli) {
                        work.settleAgyDelivery(stepOutcome.agyDelivery, stepOutcome.agyHistoryOnlyClipped)
                    } else {
                        work.acknowledged()
                    }
                    work.ledger.recordSteps(work.task, stepIndex - consumedSteps + 1)
                    work.usage(stepOutcome.usage?.totalTokens)
                }
                val stepFinished = GenerationChunk.StepFinished(
                    stepIndex = stepIndex,
                    usage = stepOutcome.usage,
                    finishReason = stepOutcome.finishReason,
                    pendingToolCount = toolCallRefs.size,
                    stepMessages = messages,
                    conversationTitle = stepOutcome.conversationTitle,
                )
                notifyObserver(eventsObserver, stepFinished)
                send(stepFinished)
                (freehand?.store ?: managedContext?.store)?.let { withContext(Dispatchers.IO) { it.accept() } }
                if (toolCallRefs.isEmpty()) {
                    // 伪工具读写给模型回了提示或报错：让它看到后再答一次
                    if (settledRetry) return ObservedModelStepResult.ContinueLoop
                    if (plannedContinuation != null && work?.mayContinueText() != false) {
                        val draft = (messages.last().parts.lastOrNull() as? UIMessagePart.Text)?.text
                        if (draft != null) {
                            continuation = plannedContinuation
                            currentCoroutineContext().ensureActive()
                            work?.checkpoint(draft)
                            contextRun?.add("status", "已确认输出长度截断", "仅续接本次正文。", "continuation")
                            return ObservedModelStepResult.ContinueLoop
                        }
                    }
                    endReason = GenerationChunk.GenerationEnd.Reason.COMPLETED
                    return ObservedModelStepResult.BreakLoop
                }

                return ObservedModelStepResult.RunTools(gateApprovals(toolCallRefs, stepSnapshots))
            }
        }

        private inner class ToolBatchRun(
            private val stepIndex: Int,
            private val batch: List<ToolPartRef>,
            private val resumedFromPendingTools: Boolean,
            private val stepSnapshots: ExecutionSnapshots,
            private val scheduling: ChatToolSnapshot?,
        ) {
            private val waiting = batch.filter { !it.tool.isExecuted && it.tool.approvalState is ToolApprovalState.Pending }
            private val toolsToProcess = if (waiting.isEmpty()) batch else batch.filter { ref ->
                ref.tool.isExecuted || ref.tool.approvalState is ToolApprovalState.Denied ||
                    ref.tool.approvalState is ToolApprovalState.Answered || independentRead(ref, waiting)
            }
            private val commandParts = if (freehand == null) emptyList() else toolsToProcess.filter { ref ->
                if (ref.tool.isExecuted || ref.tool.approvalState is ToolApprovalState.Denied) return@filter false
                val resolvedId = (scheduling?.resolveWorkspaceTool(ref.tool.toolName, ref.tool.inputAsJson()) as? WorkspaceRouteResolution.Resolved)
                    ?.tool?.workspaceIdentity
                resolvedId?.implementationId == FREEHAND_BASH_IMPLEMENTATION_ID
            }
            private val toolLimit = if (freehand != null) 1 else settings.toolExecution.effectiveLimit()
            private val executedTools = java.util.Collections.synchronizedList(arrayListOf<ToolPartRef>())

            private fun independentRead(ref: ToolPartRef, blocked: List<ToolPartRef>): Boolean {
                val tool = ref.tool
                if (tool.isExecuted || tool.approvalState is ToolApprovalState.Pending || scheduling == null) return false
                val id = scheduling.bindings[tool.toolName]?.workspaceIdentity?.stableId
                    ?: scheduling.builtinToolId(tool.toolName, settings.toolOverrides)
                val args = tool.inputAsJson() as? JsonObject ?: return false
                if (id == BuiltinToolIds.COORDINATE) return args["action"] == JsonPrimitive("status")
                if (id !in specialistReadIds) return false
                val path = args["path"] ?: return false
                return blocked.none { (it.tool.inputAsJson() as? JsonObject)?.get("path") == path }
            }

            private fun runsInParallel(ref: ToolPartRef): Boolean {
                if (toolLimit <= 1 || scheduling == null) return false
                val tool = ref.tool
                // 不执行的 part（已有结果/拒绝/已回答/待审批）不构成分隔点
                if (tool.isExecuted) return true
                when (tool.approvalState) {
                    is ToolApprovalState.Denied,
                    is ToolApprovalState.Answered,
                    is ToolApprovalState.Pending -> return true
                    else -> Unit
                }
                // 找不到定义/参数不合法：执行端会立即写错误，按独占处理（安全默认）
                val definition = scheduling.bindings[tool.toolName] ?: return false
                val args = runCatching { json.parseToJsonElement(tool.input.ifBlank { "{}" }) }
                    .getOrNull() ?: return false
                return definition.concurrency.isParallel(args)
            }

            suspend fun execute(): ObservedToolBatchControl {
                if (toolsToProcess.isEmpty()) {
                    endReason = GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL
                    return ObservedToolBatchControl.BREAK
                }
                // 保序分段：连续的可并行调用合成一段同时执行（最多 toolLimit 个），独占调用
                // 单独成段并作为分隔点；段与段按原顺序进行。关闭并行/上限 1 = 逐个执行。
                if (commandParts.isNotEmpty()) checkNotNull(freehand).beginBatch(messages, commandParts.first().tool.toolName)
                if (toolsToProcess.isNotEmpty()) managedContext?.beginBatch(messages)
                val segments = mutableListOf<List<ToolPartRef>>()
                var openSegment: MutableList<ToolPartRef>? = null
                toolsToProcess.forEach { ref ->
                    if (runsInParallel(ref)) {
                        val segment = openSegment ?: mutableListOf<ToolPartRef>().also {
                            openSegment = it
                            segments += it
                        }
                        segment += ref
                    } else {
                        openSegment = null
                        segments += listOf(ref)
                    }
                }
                try {
                    if (isPersistenceAborted?.invoke() == true) {
                        throw CancellationException("Persistence aborted")
                    }
                    val early = mutableSetOf<Int>()
                    for ((index, group) in segments.withIndex()) {
                        val segment = group.filterNot { it.partIndex in early }
                        if (segment.isEmpty()) continue
                        if (work == null) {
                            executeSegment(segment)
                            continue
                        }
                        // Worker approval is requested inside the tool. Only independent reads may
                        // pass a suspended call. Their output stays at the provider's original index.
                        val approval = WorkRun.ApprovalBatch {
                            messagesLock.withLock {
                                checkpointBatch = true
                                val ledgerView = work.historyForLedger(messages)
                                check(work.ledger.storeHistory(work.task, JsonInstant.encodeToString(ledgerView)))
                            }
                        }
                        coroutineScope {
                            val executing = async(approval) { executeSegment(segment) }
                            val suspended = select {
                                executing.onAwait { false }
                                approval.requested.onAwait { true }
                            }
                            if (suspended) {
                                for (next in segments.drop(index + 1)) {
                                    if (next.any { !independentRead(it, segment) }) break
                                    for (ref in next) if (early.add(ref.partIndex)) {
                                        withContext(approval) { runToolAndPublish(ref) }
                                    }
                                }
                                executing.await()
                            }
                        }
                    }
                    // 末尾回写会发完整状态；残留的合流发送不能晚于本段与后续单线程逻辑并发
                    progressFlushJob?.cancelAndJoin()
                } finally {
                    progressFlushJob?.cancel()
                    withContext(NonCancellable) { stepSnapshots.clear() }
                }

                if (executedTools.isEmpty()) {
                    // No results to add (all tools were pending)
                    endReason = GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL
                    return ObservedToolBatchControl.BREAK
                }
                return handlePostBatchBoundary()
            }

            private suspend fun runToolAndPublish(ref: ToolPartRef) {
                val executed = runTool(ref) ?: return
                executedTools += executed
                publishToolResult(executed)
            }

            private suspend fun executeSegment(segment: List<ToolPartRef>) {
                if (segment.size == 1) runToolAndPublish(segment.single())
                else coroutineScope {
                    val permits = Semaphore(toolLimit)
                    segment.map { ref -> async { permits.withPermit { runToolAndPublish(ref) } } }.awaitAll()
                }
            }

            // Handle tools (execute approved tools, handle denied tools)
            // 单个调用的处理：返回已完成态结果（Pending 返回 null；调用方负责回写/发送）。
            private suspend fun runTool(ref: ToolPartRef): ToolPartRef? {
                val tool = ref.tool
                // 审批前验证阶段已写入完成态结果（unavailable 等）的 part 不再走
                // 审批状态分派；原样进入回写集合。
                if (tool.isExecuted) {
                    return ref
                }
                return when (val approvalState = tool.approvalState) {
                    is ToolApprovalState.Denied -> {
                        // Tool was denied by user
                        val reason = approvalState.reason
                        ref.copy(
                            tool = tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(
                                            buildJsonObject {
                                                val runTexts = (lastIssuedSnapshot ?: fixedSnapshot).texts
                                                put(
                                                    "error",
                                                    JsonPrimitive(
                                                        runTexts.text(
                                                            "result.f01",
                                                            "reason" to reason.ifBlank { runTexts.text("fragment.f28.no_reason") },
                                                        )
                                                    )
                                                )
                                            }
                                        )
                                    )
                                )
                            )
                        )
                    }

                    is ToolApprovalState.Answered -> {
                        // Tool was answered by user (e.g., ask_user tool)
                        val answer = approvalState.answer
                        ref.copy(
                            tool = tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(answer)
                                )
                            )
                        )
                    }

                    is ToolApprovalState.Pending -> null

                    else -> when (val prep = prepareToolExecution(ref)) {
                        is PreparedToolOutcome.Done -> prep.executed
                        is PreparedToolOutcome.Ready -> executePreparedTool(ref, prep.prepared)
                    }
                }
            }

            private suspend fun prepareToolExecution(ref: ToolPartRef): PreparedToolOutcome {
                val tool = ref.tool
                // Auto or Approved - execute the tool
                // 最新策略快照（provider 模式经步内 ExecutionSnapshots 逐调用校验；
                // 未声明 validateReuse 或校验不通过时回退原工厂重建；取不到最新快照时
                // 明确受限写 unavailable，绝不回落旧快照）。stillAuthorized 每次现算绝不缓存。
                val hintSnapshot = schedulingSnapshot ?: lastIssuedSnapshot
                val parsedHintArgs = runCatching {
                    json.parseToJsonElement(tool.input.ifBlank { "{}" })
                }.getOrNull()
                val hintRoute = if (hintSnapshot != null && parsedHintArgs != null) {
                    hintSnapshot.resolveWorkspaceTool(tool.toolName, parsedHintArgs) as? WorkspaceRouteResolution.Resolved
                } else null
                val hintIdentity = hintRoute?.tool?.workspaceIdentity
                    ?: hintSnapshot?.bindings?.get(tool.toolName)?.workspaceIdentity
                    ?: tool.issuedWorkspaceIdentity
                val hintCanonicalWire = hintSnapshot?.canonicalWireName(tool.toolName) ?: tool.toolName
                val hintStableId = hintIdentity?.stableId
                    ?: hintSnapshot?.builtinToolId(tool.toolName, settings.toolOverrides)
                    ?: resolveBuiltinToolId(hintCanonicalWire, settings.toolOverrides)
                val hintCategory = hintSnapshot?.toolCategories?.get(tool.toolName)
                val executionSnapshot = runCatching {
                    stepSnapshots.current(
                        ToolReuseTarget.Execute(
                            wireName = hintCanonicalWire,
                            stableId = hintStableId,
                            category = hintCategory,
                            implementationId = hintIdentity?.implementationId,
                        )
                    )
                }
                    .getOrElse { failure ->
                        if (failure is CancellationException) throw failure
                        Log.w(
                            TAG,
                            "generateText: tool snapshot refresh failed before " +
                                "execution (callId=${tool.toolCallId})",
                            failure,
                        )
                        return PreparedToolOutcome.Done(ref.snapshotRefreshFailed())
                    }
                if (!stillAuthorized(ref, executionSnapshot)) {
                    return PreparedToolOutcome.Done(ref.unavailable(executionSnapshot))
                }
                val toolDef = executionSnapshot.bindings[tool.toolName]
                if (toolDef == null) {
                    Log.w(
                        TAG,
                        "generateText: tool not found (tool=${tool.toolName}, " +
                            "callId=${tool.toolCallId}, " +
                            "provider=${provider::class.simpleName}, model=${model.modelId})",
                    )
                    val cmCaps = executionSnapshot.workspaceCapabilities
                    val cmHint = if (cmCaps != null &&
                        cmCaps.codemodeMode == me.rerere.rikkihub.data.db.entity.CodemodeMode.ONLY &&
                        cmCaps.codemodeWireName != null
                    ) {
                        val jsName = cmCaps.codemodeCallableTools[tool.toolName]
                            ?: cmCaps.codemodeCallableTools.values.firstOrNull { it == tool.toolName }
                        if (jsName != null) {
                            "This workspace is in Codemode ONLY mode. Call `${cmCaps.codemodeWireName}` with `await tools.$jsName(...)` instead of calling `${tool.toolName}` directly."
                        } else {
                            "This workspace is in Codemode ONLY mode. Call workspace/memory/search/MCP tools inside `${cmCaps.codemodeWireName}` via `tools.<name>(args)`."
                        }
                    } else null
                    return PreparedToolOutcome.Done(
                        ref.copy(
                            tool = tool.copy(
                                output = toolNotFoundParts(
                                    json,
                                    tool.toolName,
                                    executionSnapshot.bindings.keys,
                                    executionSnapshot.texts,
                                    codemodeHint = cmHint,
                                )
                            )
                        )
                    )
                }
                // 非法参数（含无法严格切分的拼接参数）：回灌可操作的错误，
                // 不附堆栈；日志不记参数正文。
                val args = runCatching {
                    json.parseToJsonElement(tool.input.ifBlank { "{}" })
                }.getOrElse { parseFailure ->
                    Log.w(
                        TAG,
                        "generateText: invalid tool arguments JSON " +
                            "(tool=${tool.toolName}, callId=${tool.toolCallId}, " +
                            "inputLength=${tool.input.length}, " +
                            "provider=${provider::class.simpleName}, model=${model.modelId})",
                    )
                    return PreparedToolOutcome.Done(
                        ref.copy(
                            tool = tool.copy(
                                output = invalidToolArgumentsParts(json, tool.toolName, parseFailure, executionSnapshot.texts)
                            )
                        )
                    )
                }
                // 多区工具先精确解析目标切片与原 Tool，缺失/非法/过期标签零副作用直接返回。
                val routeResolution = executionSnapshot.resolveWorkspaceTool(tool.toolName, args)
                if (routeResolution is WorkspaceRouteResolution.Rejected) {
                    return PreparedToolOutcome.Done(
                        ref.copy(
                            tool = tool.copy(
                                output = workspaceRoutingErrorParts(
                                    routeResolution.reason,
                                    routeResolution.message,
                                    routeResolution.allowedLabels,
                                )
                            )
                        )
                    )
                }
                val resolvedRoute = routeResolution as? WorkspaceRouteResolution.Resolved
                val resolvedIdentity = resolvedRoute?.tool?.workspaceIdentity ?: toolDef.workspaceIdentity
                val targetCapabilities = resolvedRoute?.capabilities ?: executionSnapshot.workspaceCapabilities

                // 不记录 args 正文（避免泄露敏感参数/撑爆日志）；只留调用
                // 标识。注意这是「请求执行」而非「已开始 body」——守卫准入
                // 在 execute 包装内先行，日志不误称已执行。
                Log.i(
                    TAG,
                    "generateText: dispatching tool ${toolDef.name} " +
                        "(callId=${tool.toolCallId}, partIndex=${ref.partIndex}, " +
                        "stableId=${resolvedIdentity?.stableId ?: "-"}, " +
                        "workspaceId=${resolvedIdentity?.workspaceId ?: "-"})",
                )
                // 防护：已持久化 runId+startedAt 的 Codemode 卡片绝不二次重跑
                if (tool.startedAt != null &&
                    tool.metadata?.get("codemode_run_id") != null
                ) {
                    return PreparedToolOutcome.Done(
                        ref.copy(
                            tool = tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        buildJsonObject {
                                            put("status", JsonPrimitive("outcome_unknown"))
                                            put("started", JsonPrimitive(true))
                                            put("tool", JsonPrimitive(tool.toolName))
                                            put("error", JsonPrimitive("Codemode script already started previously and will not be re-executed automatically."))
                                        }.toString()
                                    )
                                )
                            )
                        )
                    )
                }
                return PreparedToolOutcome.Ready(
                    PreparedToolExecution(
                        executionSnapshot = executionSnapshot,
                        toolDef = toolDef,
                        args = args,
                        resolvedIdentity = resolvedIdentity,
                        targetCapabilities = targetCapabilities,
                    )
                )
            }

            private fun createToolExecutionContext(
                ref: ToolPartRef,
                ownerMessageId: Uuid,
                origSlot: Int,
            ): ToolExecutionContext {
                val tool = ref.tool
                return ToolExecutionContext(
                    toolCallId = tool.toolCallId,
                    publishMetadataCallback = { metadata ->
                        publishProgress { current ->
                            updateToolPartMetadataAt(
                                messages = current,
                                messageIndex = ref.messageIndex,
                                partIndex = ref.partIndex,
                                expectedToolCallId = ref.tool.toolCallId,
                                metadata = metadata,
                            )
                        }
                    },
                    persistCheckpointCallback = { mutator ->
                        var mutatedPart: UIMessagePart.Tool? = null
                        val candidateMessages = messagesLock.withLock {
                            progressFlushJob?.cancel()
                            progressFlushJob = null
                            val msg = messages.getOrNull(ref.messageIndex)
                            val currentPart = msg?.parts?.getOrNull(ref.partIndex) as? UIMessagePart.Tool
                            if (msg != null && currentPart != null && currentPart.toolCallId == ref.tool.toolCallId) {
                                val next = mutator(currentPart)
                                val mutated = next.copy(
                                    metadata = replaceToolProgressMetadata(
                                        currentPart.metadata, next.metadata ?: JsonObject(emptyMap()),
                                    ),
                                )
                                mutatedPart = mutated
                                val updatedParts = msg.parts.toMutableList().apply { set(ref.partIndex, mutated) }
                                messages.toMutableList().apply { set(ref.messageIndex, msg.copy(parts = updatedParts)) }
                            } else {
                                check(freehand == null) { "执行检查点已失效，命令未启动。" }
                                messages
                            }
                        }
                        // 同步落盘：失败直接上抛阻断进入 QuickJS，绝不吞错也不污染内存 messages！
                        if (freehand != null) saveFreehandCheckpoint(candidateMessages, ownerMessageId, origSlot)
                        else invokeToolCheckpoint(candidateMessages, ownerMessageId, origSlot)
                        messagesLock.withLock {
                            val toApply = mutatedPart
                            if (toApply != null) {
                                val msg = messages.getOrNull(ref.messageIndex)
                                val currentPart = msg?.parts?.getOrNull(ref.partIndex) as? UIMessagePart.Tool
                                if (msg != null && currentPart != null && currentPart.toolCallId == ref.tool.toolCallId && !currentPart.isExecuted) {
                                    val merged = toApply.copy(
                                        metadata = replaceToolProgressMetadata(
                                            currentPart.metadata, toApply.metadata ?: JsonObject(emptyMap()),
                                        ),
                                    )
                                    val updatedParts = msg.parts.toMutableList().apply { set(ref.partIndex, merged) }
                                    messages = messages.toMutableList().apply { set(ref.messageIndex, msg.copy(parts = updatedParts)) }
                                }
                            }
                            send(GenerationChunk.Messages(messages, activeStepMap, activeStepMap?.messageId, activeAgyRequest))
                            lastProgressSentAt = nowMillis()
                            progressDirty = false
                        }
                    },
                    messageId = ownerMessageId.toString(),
                    partIndex = origSlot,
                )
            }

            private suspend fun executePreparedTool(
                ref: ToolPartRef,
                prepared: PreparedToolExecution,
            ): ToolPartRef {
                val tool = ref.tool
                val executionSnapshot = prepared.executionSnapshot
                val toolDef = prepared.toolDef
                val args = prepared.args
                val resolvedIdentity = prepared.resolvedIdentity
                val targetCapabilities = prepared.targetCapabilities
                val ownerMessageId = messages[ref.messageIndex].id
                val origSlot = resolveOriginalSlot(activeStepMap, ownerMessageId, ref.partIndex)
                val toolExecutionContext = createToolExecutionContext(ref, ownerMessageId, origSlot)
                if (isPersistenceAborted?.invoke() == true) {
                    throw CancellationException("Persistence aborted")
                }
                // 先把开始时间写进消息，界面才能在执行期间实时显示耗时
                val startedAt = Clock.System.now()
                val command = resolvedIdentity?.implementationId == FREEHAND_BASH_IMPLEMENTATION_ID
                if (!command) publishProgress { current ->
                    markToolStartedAt(
                        messages = current,
                        messageIndex = ref.messageIndex,
                        partIndex = ref.partIndex,
                        expectedToolCallId = tool.toolCallId,
                        startedAt = startedAt,
                    )
                }
                val needsPreExecCheckpoint = !command && hasToolCheckpointSink && (
                    provider is ProviderSetting.Codex ||
                        tool.approvalState is ToolApprovalState.Approved ||
                        resumedFromPendingTools ||
                        waiting.isNotEmpty() ||
                        batch.any { it.tool.approvalState is ToolApprovalState.Approved }
                    )
                if (needsPreExecCheckpoint) {
                    val checkpointSnapshot = messagesLock.withLock { messages }
                    invokeToolCheckpoint(checkpointSnapshot, ownerMessageId, origSlot)
                    if (provider is ProviderSetting.Codex) {
                        completedTools?.markToolExecutionStarted()
                    }
                }
                if (provider is ProviderSetting.Codex) {
                    currentCoroutineContext()[CodexTask]?.executedTool = true
                }
                val stable = resolvedIdentity?.stableId ?:
                    executionSnapshot.builtinToolId(tool.toolName, settings.toolOverrides)
                val approvedReview = when {
                    tool.approvalState is ToolApprovalState.Approved -> tool.review
                    tool.approvalState is ToolApprovalState.Auto &&
                        stable in setOf(BuiltinToolIds.WORKSPACE_WRITE_FILE, BuiltinToolIds.WORKSPACE_EDIT_FILE) ->
                        toolDef.prepareApprovalMetadata?.invoke(args)?.obj(TOOL_REVIEW)
                    else -> null
                }
                val ownerJob = currentCoroutineContext().job
                val workspaceIdentity = resolvedIdentity
                val reviewExecution = if (approvedReview != null && workspaceIdentity != null) {
                    ToolReview.Execution(approvedReview, verify = { target ->
                        if (conversationId == null) null else toolChanges?.verify(
                            conversationId, ownerMessageId, tool.toolCallId,
                            targetCapabilities?.workspaceId ?: workspaceIdentity.workspaceId, targetCapabilities?.filesScope, target,
                        )
                    }) {
                        ownerJob.isActive && executionSnapshot.isCurrent()
                    }
                } else null
                runningTools.incrementAndGet()
                val result = try {
                    invokeToolBody(
                        tool = tool,
                        prepared = prepared,
                        toolExecutionContext = toolExecutionContext,
                        reviewExecution = reviewExecution,
                        ownerMessageId = ownerMessageId,
                        origSlot = origSlot,
                        stable = stable,
                    )
                } catch (policyCancelled: WorkspacePolicyCancellationException) {
                    // gate/范围策略取消（typed CE，主 job 仍 active）→ 记
                    // outcome_unknown 结果继续处理其余工具，不取消整次生成。
                    // 用户整体取消时 ensureActive 抛原 CE 上抛（不发正常
                    // GenerationEnd、不误记 provider 错误）。
                    currentCoroutineContext().ensureActive()
                    Log.w(
                        TAG,
                        "generateText: tool call cancelled in-flight by workspace " +
                            "policy change (callId=${tool.toolCallId}, " +
                            "partIndex=${ref.partIndex})",
                    )
                    return ref.copy(
                        tool = tool.timedSince(startedAt).copy(
                            output = scopeCancelledToolParts(
                                json,
                                tool.toolName,
                                policyCancelled,
                                executionSnapshot.texts,
                            )
                        )
                    )
                } catch (cancelled: CancellationException) {
                    // 其余取消一律向上传播（用户停止/外部 CE），不吞为工具结果。
                    // 并行段里 awaitAll 会把它重抛给段，段内其余调用随之取消。
                    throw cancelled
                } catch (progress: ToolProgressException) {
                    throw (progress.cause ?: progress)
                } catch (failure: Throwable) {
                    if (command) {
                        Log.w(TAG, "generateText: freehand tool execution failed (callId=${tool.toolCallId})", failure)
                        val latest = messages[ref.messageIndex].parts[ref.partIndex] as UIMessagePart.Tool
                        return ref.copy(tool = latest.timedSince(latest.startedAt).copy(
                            output = closedPendingToolOutput(latest, "FREEHAND_EXECUTION_FAILED"),
                        ))
                    }
                    failure.printStackTrace()
                    return ref.copy(
                        tool = tool.timedSince(startedAt).copy(
                            output = listOf(
                                UIMessagePart.Text(
                                    json.encodeToString(
                                        buildJsonObject {
                                            put(
                                                "error",
                                                JsonPrimitive(
                                                    toolFailureText(
                                                        texts = executionSnapshot.textsFor(
                                                            executionSnapshot.builtinToolId(tool.toolName, settings.toolOverrides),
                                                        ),
                                                        failure = failure,
                                                        ambient = toolArgumentsAsVars(json, tool.input),
                                                        builtinTool = executionSnapshot.builtinToolId(tool.toolName, settings.toolOverrides) != null,
                                                        maxStackChars = MAX_TOOL_ERROR_CHARS,
                                                    )
                                                )
                                            )
                                        }
                                    )
                                )
                            )
                        )
                    )
                } finally {
                    runningTools.decrementAndGet()
                }
                val verifiedReview = if (reviewExecution != null && reviewExecution.written) {
                    reviewExecution.verified ?: reviewExecution.target?.display ?: approvedReview
                } else if (tool.review?.let { "refreshed" in it || "decisionId" in it } == true) {
                    JsonObject(tool.review.orEmpty() - "refreshed" - "decisionId")
                } else null
                return finalizeToolOutput(
                    ref = ref,
                    prepared = prepared,
                    result = result,
                    startedAt = startedAt,
                    verifiedReview = verifiedReview,
                    ownerMessageId = ownerMessageId,
                    origSlot = origSlot,
                    command = command,
                    stable = stable,
                )
            }

            private suspend fun invokeToolBody(
                tool: UIMessagePart.Tool,
                prepared: PreparedToolExecution,
                toolExecutionContext: ToolExecutionContext,
                reviewExecution: ToolReview.Execution?,
                ownerMessageId: Uuid,
                origSlot: Int,
                stable: String?,
            ): List<UIMessagePart> {
                val args = prepared.args
                val toolDef = prepared.toolDef
                val executionSnapshot = prepared.executionSnapshot
                suspend fun execute() = withContext(reviewExecution ?: EmptyCoroutineContext) {
                    toolDef.executeWithContext?.invoke(args, toolExecutionContext)
                        ?: toolDef.execute(args)
                }
                if (work == null || args !is JsonObject) return execute()
                val operation = "${work.task.attempt}:$ownerMessageId:$origSlot:${tool.toolCallId}"
                return work.operation(operation, tool.toolName, args, stable) {
                    if (stable == BuiltinToolIds.SUBAGENT && work.task.role == "main") {
                        val identity = checkNotNull(executionSnapshot.collaborationIdentity(tool))
                        val agent = args.subagentString("agent") ?: WorkspaceSubagentPresets.DEFAULT_AGENT
                        val role = executionSnapshot.workerRoles.getValue(agent)
                        work.dispatch(
                            role, agent, stable, JsonObject(args - "wait" - "independent"),
                            toolExecutionContext, CliPrompts.hash(identity),
                            wait = args["wait"] != JsonPrimitive(false),
                            independent = args["independent"] == JsonPrimitive(true),
                            model = model.id.toString(),
                        )
                    } else execute()
                }
            }

            private suspend fun finalizeToolOutput(
                ref: ToolPartRef,
                prepared: PreparedToolExecution,
                result: List<UIMessagePart>,
                startedAt: Instant,
                verifiedReview: JsonObject?,
                ownerMessageId: Uuid,
                origSlot: Int,
                command: Boolean,
                stable: String?,
            ): ToolPartRef {
                val tool = ref.tool
                val executionSnapshot = prepared.executionSnapshot
                val args = prepared.args
                val resolvedIdentity = prepared.resolvedIdentity
                val targetCapabilities = prepared.targetCapabilities
                if (command) {
                    val latest = messages[ref.messageIndex].parts[ref.partIndex] as UIMessagePart.Tool
                    val updatedMeta = if (verifiedReview != null) {
                        JsonObject(latest.metadata.orEmpty() + (TOOL_REVIEW to verifiedReview))
                    } else latest.metadata
                    val finished = latest.timedSince(latest.startedAt).copy(
                        output = result,
                        metadata = updatedMeta,
                    )
                    val recorded = toolChanges?.results?.freehandOutput(
                        conversationId, ownerMessageId, origSlot, finished,
                        targetCapabilities,
                    )
                    return ref.copy(tool = recorded ?: finished)
                }
                val timedTool = tool.timedSince(startedAt).let { base ->
                    if (verifiedReview != null) {
                        base.copy(metadata = JsonObject(base.metadata.orEmpty() + (TOOL_REVIEW to verifiedReview)))
                    } else base
                }
                val localizedOutput = executionSnapshot.builtinToolId(tool.toolName, settings.toolOverrides)?.let { toolId ->
                    localizeToolOutput(json, executionSnapshot.textsFor(toolId), toolArgumentsAsVars(json, tool.input), result, toolId)
                } ?: result
                val exempt = tool.isProjectPart() || isToolOutputTruncationExempt(
                    toolName = tool.toolName,
                    overrides = settings.toolOverrides,
                    stableId = resolvedIdentity?.stableId,
                )
                val totalOutputChars = if (exempt) 0 else localizedOutput.sumOf { part ->
                    if (part is UIMessagePart.Text) part.text.length else 0
                }
                val willTruncate = !exempt && totalOutputChars > MAX_TOOL_OUTPUT_CHARS
                val isShellOutput = stable == BuiltinToolIds.WORKSPACE_SHELL ||
                    resolvedIdentity?.implementationId == EXTRA_FREEHAND_SHELL_IMPLEMENTATION_ID
                val finalOutput = if (!willTruncate) {
                    localizedOutput
                } else {
                    // 需截断/回读能力时优先复用已校验快照；刷新失败时严禁回落
                    // executionSnapshot 授权落盘或提示回读，只保留结果预览。
                    val readbackCanonicalWire = executionSnapshot.canonicalWireName(tool.toolName)
                    val outputSnapshot = runCatching {
                        stepSnapshots.current(
                            ToolReuseTarget.Readback(
                                wireName = readbackCanonicalWire,
                                stableId = stable,
                                category = executionSnapshot.toolCategories[tool.toolName],
                                implementationId = resolvedIdentity?.implementationId,
                            )
                        )
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                    val noReadbackCaps = targetCapabilities?.copy(
                        availableToolNames = emptyMap(),
                        exposedTargets = emptySet(),
                        codemodeCallableTools = emptyMap(),
                        codemodeWireName = null,
                    )
                    val resolvedOutputRoute = outputSnapshot?.resolveWorkspaceTool(tool.toolName, args)
                        as? WorkspaceRouteResolution.Resolved
                    val outputStillBound = outputSnapshot != null && (
                        resolvedOutputRoute != null ||
                            resolvedIdentity == null ||
                            (!outputSnapshot.isMultiWorkspace &&
                                outputSnapshot.bindings[tool.toolName]?.workspaceIdentity?.workspaceId == resolvedIdentity.workspaceId)
                        )
                    val outputTargetCapabilities = when {
                        outputSnapshot == null -> noReadbackCaps
                        resolvedOutputRoute != null -> resolvedOutputRoute.capabilities
                        resolvedIdentity == null -> outputSnapshot.workspaceCapabilities
                        outputStillBound -> outputSnapshot.workspaceCapabilities
                        else -> noReadbackCaps
                    }
                    val fallbackCanSave = outputSnapshot != null && outputStillBound && outputSnapshot.tools.any {
                        it.workspaceIdentity?.stableId == BuiltinToolIds.WORKSPACE_SHELL ||
                            it.name == BuiltinToolIds.WORKSPACE_SHELL ||
                            resolveBuiltinToolId(it.name, settings.toolOverrides) ==
                            BuiltinToolIds.WORKSPACE_SHELL
                    }
                    maybeTruncateToolOutput(
                        toolCallId = tool.toolCallId,
                        exempt = false,
                        output = localizedOutput,
                        capabilities = outputTargetCapabilities,
                        fallbackCanSave = fallbackCanSave,
                        saved = { name, text, partial ->
                            if (outputSnapshot != null &&
                                outputStillBound &&
                                isShellOutput &&
                                conversationId != null &&
                                outputSnapshot.isCurrent() &&
                                executionSnapshot.isCurrent()
                            ) {
                                toolChanges?.results?.apiOutput(
                                    conversationId, ownerMessageId, origSlot, tool,
                                    outputTargetCapabilities, name, text, partial,
                                )
                            } else null
                        },
                    )
                }
                return ref.copy(
                    tool = timedTool.copy(
                        output = finalOutput.ifEmpty { listOf(UIMessagePart.Text(executionSnapshot.texts.text("result.f09"))) }
                    )
                )
            }

            private suspend fun handlePostBatchBoundary(): ObservedToolBatchControl {

            // Update last message with executed tools (NOT create TOOL message)
            // 执行期间可能已通过 publishMetadata 发布了实时 metadata (如 subagent 进度),
            // 合并时以 messages 里最新的 part metadata 为准, 避免执行前的 tool 快照覆盖它。
            // 回写严格按 part 下标定位: 空 id / 重复 id / 同 id 复用已执行 call 时,
            // 新结果只进自己的 part, 不覆盖已执行历史, 也不把两个 call 混为一个。
            val transcriptEdit = if (commandParts.isEmpty()) null else freehand?.finishBatch(commandParts.size)
            val executedByIndex = executedTools.associate { it.partIndex to it.tool }
            val lastMessage = messages.last()
            val updatedParts = lastMessage.parts.mapIndexed { index, part ->
                executedByIndex[index]
                    ?.takeIf { part is UIMessagePart.Tool && part.toolCallId == it.toolCallId }
                    ?.let { it.mergeToolResult((part as UIMessagePart.Tool).metadata) }
                    ?: part
            }
            messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
            if (freehand?.contextUsage == true) messages = messages.withFreehandContextTokens()
            if (transcriptEdit != null) {
                messages = messages.withFreehandEdit(transcriptEdit)
                saveFreehandCheckpoint(messages)
            }
            send(GenerationChunk.Messages(messages, activeStepMap, activeStepMap?.messageId, activeAgyRequest))
            if (waiting.isNotEmpty()) {
                endReason = GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL
                return ObservedToolBatchControl.BREAK
            }
            if (work != null) {
                val pause = work.pauseAtBoundary()
                if (pause || work.task.attempt > 1) {
                    val ledgerView = work.historyForLedger(messages)
                    check(work.ledger.storeHistory(work.task, JsonInstant.encodeToString(ledgerView)))
                }
                if (pause) return ObservedToolBatchControl.RETURN_EARLY
            }
            val batchTail = messages.lastOrNull()
            val regularBatchBoundary = enableMidTurnBatchBoundary &&
                batchTail?.isMidTurnAfterToolExecution() == true
            val approvedRecoveryBoundary = pendingApprovedRecoveryId != null &&
                batchTail != null &&
                batchTail.id == pendingApprovedRecoveryId &&
                batchTail.getTools().all { it.isExecuted }
            val needsMandatoryToolSaveSync = onStepInput != null &&
                !regularBatchBoundary &&
                !approvedRecoveryBoundary &&
                batchTail != null &&
                batchTail.getTools().any { it.isExecuted }
            if (batchTail != null &&
                (regularBatchBoundary || approvedRecoveryBoundary || needsMandatoryToolSaveSync) &&
                freehand == null &&
                stepIndex + 1 < maxSteps &&
                !PseudoIo.awaitsUser(batchTail)
            ) {
                val decision = CompletableDeferred<List<UIMessage>?>()
                send(
                    GenerationChunk.ToolBatchCompleted(
                        tailMessageId = batchTail.id,
                        stepIndex = stepIndex,
                        decision = decision,
                        regularBatchBoundary = regularBatchBoundary,
                    )
                )
                val replacement = decision.await()
                currentCoroutineContext().ensureActive()
                if (isStopped?.invoke() == true) {
                    throw CancellationException("Generation stopped")
                }
                if (isPersistenceAborted?.invoke() == true) {
                    throw CancellationException("Persistence aborted")
                }
                if (approvedRecoveryBoundary) {
                    pendingApprovedRecoveryId = null
                }
                val beforeReplace = messages
                if (work != null) {
                    messages = work.restoreStashedSuffixIfSettled(messages, publicReplacement = replacement)
                    if (replacement != null || messages !== beforeReplace || work.hasPendingUnprojectedBatchChange()) {
                        val ledgerView = work.historyForLedger(messages)
                        check(work.ledger.storeHistory(work.task, JsonInstant.encodeToString(ledgerView)))
                        work.confirmLedgerHistory(ledgerView)
                    }
                    if (replacement != null || messages !== beforeReplace) {
                        batchReplacedThisStep = true
                    }
                } else if (replacement != null) {
                    messages = replacement
                    batchReplacedThisStep = true
                }
            } else if (work != null && batchTail != null && batchTail.getTools().all { it.isExecuted }) {
                val beforeRestore = messages
                messages = work.restoreStashedSuffixIfSettled(messages)
                if (messages !== beforeRestore || work.hasPendingUnprojectedBatchChange()) {
                    val ledgerView = work.historyForLedger(messages)
                    check(work.ledger.storeHistory(work.task, JsonInstant.encodeToString(ledgerView)))
                    work.confirmLedgerHistory(ledgerView)
                }
                if (messages !== beforeRestore) {
                    batchReplacedThisStep = true
                }
            }
            return ObservedToolBatchControl.CONTINUE
        }
        }
    }

    private suspend fun <T : Any> withOptionalTimeout(timeoutSeconds: Int?, block: suspend () -> T): T {
        if (timeoutSeconds == null) return block()
        val result = withTimeoutOrNull(timeoutSeconds * 1000L) { block() }
        if (result != null) return result
        currentCoroutineContext().ensureActive()
        throw CompressionTimeoutException(timeoutSeconds)
    }

    /**
     * 生成压缩摘要。
     *
     * 请求按正常对话组装（系统提示词、记忆、工具定义、输入转换、参数和 sessionId 都相同），
     * 只在末尾追加压缩指令：前缀与上一轮对话一致，可以命中提示词缓存，模型也能看到工具调用和结果。
     * 工具定义必须保留，它属于请求前缀，去掉或改动 tool_choice 都会让缓存失效。
     * 不经过请求开始侧观测（缓存保活不重放压缩请求）。
     *
     * @throws CompressionToolCallException 模型没写摘要而是发起了工具调用
     * @throws CompressionTimeoutException 单次请求超过配置超时
     */
    internal suspend fun generateCompressionSummary(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer>,
        assistant: Assistant,
        memories: List<MemoryFile>,
        toolSnapshotProvider: suspend () -> ChatToolSnapshot,
        compressPrompt: String,
        conversationSystemPrompt: String?,
        turn: PreparedTurn?,
        conversationId: Uuid,
        workspaceCwd: String? = null,
        exposeUpload: Boolean = true,
        timeoutSeconds: Int? = null,
    ): CompressionRunResult {
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val providerImpl = providerFor(
            provider,
            UsageTag(UsageSource.COMPRESSION, assistantId = assistant.id, conversationId = conversationId),
        )
        val inputs = ProviderRequestInputs(
            assistant = assistant,
            settings = settings,
            transformers = inputTransformers,
            model = model,
            provider = provider,
            snapshotProvider = toolSnapshotProvider,
            memories = memories,
            requestSessionId = conversationId.toString(),
            processingStatus = MutableStateFlow(null),
            conversationSystemPrompt = conversationSystemPrompt,
            turn = turn,
            conversationId = conversationId,
            workspaceCwd = workspaceCwd,
            exposeUpload = exposeUpload,
        )
        val agy = if (provider is ProviderSetting.AntigravityCli) AgyProviderAttempt(conversationId = conversationId) else null
        val reply = executeProviderRequestWithRetry(
            agy = agy,
            provider = provider,
            processingStatus = inputs.processingStatus,
            network = settings.networkSetting,
        ) { trace ->
            val attempt = buildCurrentProviderRequest(inputs, messages)
            var switched = false
            val result = withOptionalTimeout(timeoutSeconds) {
                withProviderObservers(
                    agy = agy,
                    trace = trace,
                    processingStatus = inputs.processingStatus,
                    onSwitched = { switched = true },
                ) {
                    attempt.checkProjectScope()
                    // 压缩指令不经过输入转换器（模板转换器会把其中的花括号当成模板语法）
                    val instruction = UIMessage.user(compressPrompt)
                    agy?.origins = attempt.origins?.apply { compression = instruction.id }
                    compressionReply {
                        providerImpl.generateText(
                            providerSetting = provider,
                            messages = attempt.internalMessages + instruction,
                            // 助手的输出上限是给聊天回复定的，结构化摘要写不完会被截断；max_tokens 不属于请求前缀
                            params = attempt.params.copy(maxTokens = null),
                        )
                    }
                }
            }.also {
                if (switched) inputs.processingStatus.value = null
            }
            // 伪工具读写开着时历史全是 write 调用，模型照样用 write 交摘要：落定成文字，read 不算工具调用
            attempt.snapshot.pseudoIoFor(model)?.let { names ->
                val settled = PseudoIo.settle(result.message, newPartsFrom = 0, names).message
                result.copy(message = settled.copy(parts = settled.parts.filterNot(PseudoIo::isRead)))
            } ?: result
        }
        val summary = reply.message.compressionSummaryOrNull() ?: throw CompressionToolCallException()
        validateCompressionFinishReason(reply.finishReason, agy?.input)
        val text = summary.ifBlank { error("The model returned an empty summary") }
        return CompressionRunResult(
            summary = text,
            requestCount = 1,
            completedChunks = 1,
            totalChunks = 1,
            chunked = false,
            totalUsage = reply.usage,
        )
    }

    /**
     * 独立通道分段压缩（单次请求放不下时的兜底，或「从原文重新总结」跳过旧检查点与对话前缀）。
     * 每次请求均经 [UsageSource.COMPRESSION] 记账；受 [maxRequests] 与 [timeoutSeconds] 约束。
     */
    internal suspend fun generateStandaloneCompressionSummary(
        settings: Settings,
        model: Model,
        assistant: Assistant,
        conversationId: Uuid,
        materials: List<String>,
        initialPreviousSummary: String,
        inputBudgetTokens: Int,
        summaryTokens: Int,
        maxRequests: Int,
        timeoutSeconds: Int?,
        initialMaxSegmentTokens: Int? = null,
        cliEffort: String? = null,
        renderStage: (previousSummary: String, segment: String, targetTokens: Int) -> String,
        renderFinal: (previousSummary: String, segment: String, targetTokens: Int) -> String,
        onProgress: suspend (completedChunks: Int, totalChunks: Int, requestCount: Int) -> Unit = { _, _, _ -> },
    ): CompressionRunResult {
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val providerImpl = providerFor(
            provider,
            UsageTag(UsageSource.COMPRESSION, assistantId = assistant.id, conversationId = conversationId),
        )
        val processingStatus = MutableStateFlow<String?>(null)
        val params = TextGenerationParams(
            model = model,
            cliEffort = cliEffort,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = null,
            tools = emptyList(),
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = assistant.customHeaders + model.customHeaders,
            customBody = assistant.customBodies + model.customBodies,
            defaultSessionId = null,
            sessionId = conversationId.toString(),
        )
        var budget = inputBudgetTokens.coerceAtLeast(256)
        var segmentCap = initialMaxSegmentTokens
        val (preparedMaterials, preparedPrev) = prepareChunkingInputs(
            materials, initialPreviousSummary, summaryTokens, budget, renderStage, renderFinal,
        )
        val planner = ChunkCompressionPlanner(preparedMaterials, summaryTokens, renderStage, renderFinal)
        var totalChunks = planner.estimateChunkCount(preparedPrev, budget, segmentCapTokens = segmentCap).coerceAtLeast(1)
        if (totalChunks > maxRequests) {
            throw CompressionRequestLimitException(maxRequests)
        }

        var index = 0
        var offset = 0
        var runningSummary = preparedPrev
        var pendingPreviousOnly = preparedMaterials.isEmpty() && runningSummary.isNotBlank()
        var attempts = 0
        var completedChunks = 0
        var totalUsage: TokenUsage? = null

        while (index < preparedMaterials.size || pendingPreviousOnly) {
            currentCoroutineContext().ensureActive()
            if (attempts >= maxRequests) throw CompressionRequestLimitException(maxRequests)
            val segment = planner.nextSegment(index, offset, runningSummary, budget, segmentCap)
            val estimatedTotal = maxOf(totalChunks, completedChunks + if (segment.isFinal) 1 else 2)
            onProgress(completedChunks, estimatedTotal, attempts + 1)
            attempts++
            val agy = if (provider is ProviderSetting.AntigravityCli) AgyProviderAttempt(conversationId = conversationId) else null
            try {
                val result = executeProviderRequestWithRetry(
                    agy = agy,
                    provider = provider,
                    processingStatus = processingStatus,
                    network = settings.networkSetting,
                ) { trace ->
                    var switched = false
                    withOptionalTimeout(timeoutSeconds) {
                        withProviderObservers(
                            agy = agy,
                            trace = trace,
                            processingStatus = processingStatus,
                            onSwitched = { switched = true },
                        ) {
                            compressionReply {
                                providerImpl.generateText(
                                    providerSetting = provider,
                                    messages = listOf(UIMessage.user(segment.prompt)),
                                    params = params,
                                )
                            }
                        }
                    }.also {
                        if (switched) processingStatus.value = null
                    }
                }
                totalUsage = totalUsage.sum(result.usage)
                val summary = result.message.compressionSummaryOrNull() ?: throw CompressionToolCallException()
                validateCompressionFinishReason(result.finishReason, agy?.input)
                if (summary.isBlank()) error("The model returned an empty summary")
                runningSummary = summary
                index = segment.nextIndex
                offset = segment.nextOffset
                pendingPreviousOnly = !segment.isFinal && segment.nextIndex >= preparedMaterials.size
                completedChunks++
                totalChunks = maxOf(
                    totalChunks,
                    completedChunks + if (pendingPreviousOnly || index < preparedMaterials.size) 1 else 0,
                )
            } catch (error: Throwable) {
                if (agy?.attempted == true || error is CancellationException || error is CompressionSummaryTruncatedException ||
                    error !is CliInputTooLargeException && !error.isContextLengthError()
                ) throw error
                val currentSeg = segmentCap ?: segment.segmentTokens
                val nextSegCap = if (currentSeg > 12) minOf(currentSeg - 1, (currentSeg * 65) / 100) else 0
                if (nextSegCap >= 12) {
                    segmentCap = nextSegCap
                } else {
                    val empty = planner.minPromptTokens(runningSummary, budget)
                    val margin = (budget - empty).coerceAtLeast(0)
                    val shrunk = minOf(budget - 1, maxOf((budget * 65) / 100, empty + (margin / 2)))
                    val minRequired = planner.minPromptTokens(runningSummary, shrunk) + 16
                    if (shrunk < minRequired || shrunk >= budget) throw error
                    budget = shrunk
                }
            }
        }
        return CompressionRunResult(
            summary = runningSummary,
            requestCount = attempts,
            completedChunks = completedChunks,
            totalChunks = completedChunks,
            chunked = completedChunks > 1 || attempts > 1,
            totalUsage = totalUsage,
        )
    }

    /**
     * 观测口只做轻量统计。回调异常不得冒充 provider 错误也不应终止生成:
     * 取消异常照常传播, 其余只记日志后按原序继续, 下游 emit 不受影响。
     */
    /** 请求开始侧观测：同 [notifyObserver]，回调异常只记日志，取消照常传播。 */
    private fun notifyRequestObserver(
        observer: ProviderRequestObserver?,
        provider: ProviderSetting,
        internalMessages: List<UIMessage>,
        params: TextGenerationParams,
        contextMessages: List<UIMessage>,
    ) {
        if (observer == null) return
        try {
            observer.onProviderRequestStart(provider, internalMessages, params, contextMessages)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Log.w(TAG, "requestObserver threw; continuing", failure)
        }
    }

    private fun notifyObserver(observer: GenerationEventObserver?, chunk: GenerationChunk) {
        if (observer == null) return
        try {
            observer.onEvent(chunk)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Log.w(TAG, "eventsObserver threw for ${chunk.javaClass.simpleName}; continuing", failure)
        }
    }

    // 每个真实 provider 请求（含网络重试 attempt）重建完整输入：工具表、
    // 系统提示里的工具段、transformer 能力快照与 wire 策略来自同一份
    // ChatToolSnapshot，热禁用/改名在下一次请求生效，不会发出半更新请求。
    // 快照/构建失败不经网络重试路径（调用点在 retry catch 之前）。
    private suspend fun buildProviderRequest(
        inputs: ProviderRequestInputs,
        messages: List<UIMessage>,
        allowStreamedToolArguments: Boolean,
    ): ProviderAttemptRequest = with(inputs) {
        // 按 provider 要求重映射 wire 工具名（如 Devin 的保留名 bash）。
        // 改名在快照消费点发生：tools/bindings/capabilities/reminder 同源
        // 替换，wireRenames 记进快照供 params 回放历史调用名。
        val snapshot = snapshotProvider().withProviderWireToolRenames(
            provider = provider,
            overrides = settings.toolOverrides,
        )
        // rikkihub 自有段：记忆、工具说明、并行提示。每项前面一个换行（空项也占一个），
        // 去掉最前面的换行后放在系统块里，和旧版拼进系统提示词时逐字一致
        val history = messages.withoutOldProjectCalls(
            snapshot.projectAccess.takeIf { deliverProjects }, snapshot.collaborationIdentities.keys,
        )
        val boardDelivery = if (deliverProjects && PROJECT_BOARD in snapshot.collaborationIdentities) {
            snapshot.projectAccess?.delivery()
        } else null
        val freehand = currentCoroutineContext()[FreehandBashExecutor]
        val wireName = snapshot.tools.singleOrNull { it.workspaceIdentity?.mode == WorkspaceToolMode.FREEHAND }?.name
        check(freehand != null || wireName == null) { "当前任务未绑定 Freehand 命令环境。" }
        if (freehand != null) {
            val protectedFields = when (provider) {
                is ProviderSetting.OpenAI -> if (provider.useResponseApi) setOf("input", "instructions", "previous_response_id") else setOf("messages")
                is ProviderSetting.Codex, is ProviderSetting.Siwc -> setOf("input", "instructions", "previous_response_id")
                is ProviderSetting.Google -> if (provider.usesInteractionsApi()) setOf("input", "system_instruction", "previous_interaction_id")
                    else setOf("contents", "systemInstruction", "system_instruction")
                is ProviderSetting.Claude -> setOf("messages", "system")
                is ProviderSetting.Antigravity -> setOf("contents", "systemInstruction", "system_instruction")
                is ProviderSetting.AntigravityCli, is ProviderSetting.Devin -> emptySet()
            }
            val conflict = (assistant.customBodies + model.customBodies).firstOrNull {
                it.key.substringBefore('.').substringBefore('[').substringBefore('/') in protectedFields
            }
            check(conflict == null) { "Freehand 请求不能覆盖 ${conflict?.key}。" }
        }
        val ownSection = if (freehand != null) {
            "\n" + freehand.prompt(wireName, snapshot.tools, snapshot.texts, snapshot.workspaceCapabilities?.boundWorkspaces.orEmpty())
        } else {
            requestPromptSection(assistant, memories, settings, snapshot, model, history) +
                boardDelivery?.let { "\n${it.text}" }.orEmpty()
        }
        suspend fun List<UIMessage>.runTransformers(which: List<MessageTransformer>) = transforms(
            transformers = which,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
            processingStatus = processingStatus,
            workspaceCwd = workspaceCwd,
            exposeUpload = exposeUpload,
            workspaceCapabilities = snapshot.workspaceCapabilities,
        )
        val (preTransformers, postTransformers) = transformers.partition { it is PreAssemblyTransformer }
        val chat = freehand?.project(history, wireName, trackReferences = provider is ProviderSetting.AntigravityCli)
            ?: (managedContext?.project(history) ?: history.limitContext(assistant.contextMessageLimit)).runTransformers(preTransformers)
        val assembled = if (turn != null) {
            // 酒馆组装：系统块、世界书、库条目、深度注入按预设布局落位，聊天消息原样保留。
            // 其余转换器在组装之后——它们要看到完整的请求消息（文档包装、OCR、消息模板……）
            turn.build(chat, rikkihubContext = ownSection.removePrefix("\n"))
        } else {
            // 不走酒馆组装的调用方（记忆整理、子代理）：助手的提示词文本 + 自有段，没有注入和世界书
            val system = assistant.legacyMainPrompt(conversationSystemPrompt) + ownSection
            if (system.isBlank()) chat else listOf(UIMessage.system(prompt = system).copy(isSynthetic = true)) + chat
        }
        if (turn != null) {
            val checkpoint = chat.lastOrNull()?.takeIf { it.isContextCheckpoint && !it.isClearContextCheckpoint }
            check(checkpoint == null || assembled.any { it.id == checkpoint.id }) {
                "Tavern prompt assembly dropped the context checkpoint. Check the chat history entry and context budget."
            }
        }
        val origins = if (provider is ProviderSetting.AntigravityCli) {
            AntigravityCliInput.Origins(chat, currentCoroutineContext()[WorkRun])
        } else null
        val transformed = if (origins == null) assembled.runTransformers(postTransformers) else {
            val tagged = withContext(origins) { assembled.runTransformers(postTransformers) }
            origins.detach(tagged)
        }
        val pseudo = snapshot.pseudoIoFor(model)
        val wireMessages = PseudoIo.toWire(transformed, pseudo)
        origins?.bind(transformed, wireMessages, pseudo != null)
        freehand?.recordOutbound(wireMessages)
        // 内置 Antigravity 自己管理上下文，不报用量。
        val internalMessages = freehand?.annotate(
            wireMessages, snapshot.texts, usage = freehand.contextUsage && provider !is ProviderSetting.AntigravityCli,
        ) ?: if (managedContext == null) wireMessages else {
            wireMessages.withFreehandNotes(history, snapshot.texts, usage = false, window = null)
        }
        val clearBuiltInTools = freehand != null || cliChat?.pureTextWithoutTools == true
        val params = TextGenerationParams(
            model = if (clearBuiltInTools) model.copy(tools = emptySet()) else model,
            cliEffort = if (cliChat != null) cliChat.effort else settings.chatEffort(assistant),
            cliBackground = cliBackground,
            cliOptionalTools = cliChat != null && freehand == null,
            pureTextWithoutTools = cliChat?.pureTextWithoutTools == true,
            cliRecentOnly = cliChat?.recentOnly == true,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            topK = assistant.topK,
            frequencyPenalty = assistant.frequencyPenalty,
            presencePenalty = assistant.presencePenalty,
            repetitionPenalty = assistant.repetitionPenalty,
            minP = assistant.minP,
            topA = assistant.topA,
            seed = assistant.seed,
            tools = snapshot.tools,
            sensitiveContent = snapshot.sensitiveContent,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(model.customBodies)
            },
            defaultSessionId = if (conversationId == null) requestSessionId else null,
            sessionId = requestSessionId,
            workspaceToolPolicy = if (freehand == null) snapshot.wirePolicy else {
                (snapshot.wirePolicy ?: me.rerere.ai.provider.WorkspaceToolWirePolicy()).copy(
                    freehandCommandName = wireName,
                    freehandToolNames = snapshot.tools.mapTo(linkedSetOf()) { it.name },
                )
            },
            toolWireRenames = snapshot.wireRenames,
            coordinationToolNames = if (currentCoroutineContext()[WorkRun] == null) emptySet() else {
                snapshot.tools.mapNotNullTo(linkedSetOf()) { tool ->
                    val id = tool.workspaceIdentity?.stableId ?: snapshot.builtinToolId(tool.name, settings.toolOverrides)
                    when (id) {
                        BuiltinToolIds.COORDINATE, BuiltinToolIds.INVOKE_SPECIALIST, BuiltinToolIds.DISPATCH_SPECIALIST,
                        BuiltinToolIds.COMPANION_REQUEST, BuiltinToolIds.BOARD_REQUEST, BuiltinToolIds.BOARD_DISPATCH,
                        BuiltinToolIds.SUBAGENT -> tool.name
                        else -> null
                    }
                }
            },
            allowStreamedToolArguments = allowStreamedToolArguments,
            requestConversationTitle = requestConversationTitle,
        )
        val scripted = currentCoroutineContext()[TavernGeneration]?.prepare(internalMessages, params)
        val outgoing = scripted?.messages ?: internalMessages
        ProviderAttemptRequest(snapshot, outgoing, scripted?.params ?: params, boardDelivery?.takeIf { delivery ->
            outgoing.any { message -> message.parts.any { it is UIMessagePart.Text && delivery.text in it.text } }
        }, origins)
    }

    // 请求构建完成后、notifyRequestObserver/streamText 之前复查快照时效：
    // transformer 自身会重读 enablement/policy，构建期间策略若已变化，本
    // attempt 的提示/能力/策略就是半更新请求 → 整份重建（不是局部换表；
    // StreamChunkHandler 等也在下次 attempt 重建，绝不中途切换 decoder
    // 注册表）。复查不过 yield 后重建，上限内持续漂移即抛本地错误。
    private suspend fun buildCurrentProviderRequest(
        inputs: ProviderRequestInputs,
        messages: List<UIMessage>,
        allowStreamedToolArguments: Boolean = true,
    ): ProviderAttemptRequest {
        var attempt = buildProviderRequest(inputs, messages, allowStreamedToolArguments)
        var rebuilds = 0
        while (!attempt.snapshot.isCurrent() || attempt.projectDelivery?.current() == false) {
            rebuilds++
            if (rebuilds > MAX_STALE_SNAPSHOT_REBUILDS) {
                throw StaleToolSnapshotException(MAX_STALE_SNAPSHOT_REBUILDS)
            }
            // 尊重取消 + 让出正在发布策略变更的一方，避免紧忙重建循环
            yield()
            Log.i(
                TAG,
                "tool snapshot went stale during request build; " +
                    "rebuilding attempt ($rebuilds/$MAX_STALE_SNAPSHOT_REBUILDS)",
            )
            attempt = buildProviderRequest(inputs, messages, allowStreamedToolArguments)
        }
        return attempt
    }


    private suspend fun <T> executeProviderRequestWithRetry(
        agy: AgyProviderAttempt?,
        provider: ProviderSetting,
        processingStatus: MutableStateFlow<String?>,
        network: NetworkSetting,
        rollback: suspend (Throwable) -> Boolean = { false },
        block: suspend (GenerationTrace) -> T,
    ): T {
        val diagnostics = GenerationDiagnostics(provider, network, statusStrings)
        var retryCount = 0
        var rateLimitRetries = 0
        while (true) {
            try {
                return block(diagnostics.begin())
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (agy?.attempted == true) {
                    // 单次压缩已起写，不能让上层按普通上下文错误再分段投递。
                    if (agy.origins?.compression != null &&
                        error !is CompressionSummaryTruncatedException &&
                        error.isContextLengthError()
                    ) {
                        throw CompressionSummaryTruncatedException(MessageStopReason.INCOMPLETE, "context_length")
                            .apply { initCause(error) }
                    }
                    throw error
                }
                if (rollback(error)) continue
                if (awaitRateLimitRetry(error, rateLimitRetries, network.enableRateLimitRetry, processingStatus)) {
                    rateLimitRetries++
                    continue
                }
                retryCount = awaitNetworkRetryOrThrow(
                    diagnostics = diagnostics,
                    error = error,
                    retryCount = retryCount,
                    processingStatus = processingStatus,
                    enabled = network.enableAutoRetry,
                )
            }
        }
    }

    private suspend inline fun <T> compressionReply(block: () -> T): T = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Throwable) {
        val reason = error.agyFailureStopReason() ?: throw error
        val raw = when (reason) {
            MessageStopReason.CONTENT_FILTER -> "content_filter"
            MessageStopReason.MAX_TOKENS -> "max_tokens"
            MessageStopReason.STEP_LIMIT -> "max_turn_requests"
            MessageStopReason.INCOMPLETE -> "incomplete"
        }
        throw CompressionSummaryTruncatedException(reason, raw)
    }

    private suspend inline fun <T> withProviderObservers(
        agy: AgyProviderAttempt?,
        trace: GenerationTrace,
        processingStatus: MutableStateFlow<String?>,
        crossinline onSwitched: () -> Unit = {},
        crossinline block: suspend () -> T,
    ): T {
        val observer = CredentialSwitchObserver { event ->
            onSwitched()
            val statusCodeText = event.statusCode?.let { " (HTTP $it)" } ?: ""
            processingStatus.value = statusStrings.resolve(
                R.string.chat_generation_credential_switching,
                event.fromLabel.ifBlank { "#1" },
                statusCodeText,
                event.toLabel,
                event.attempt,
                event.total,
            )
        }
        return withContext(observer + trace + (agy ?: EmptyCoroutineContext)) {
            block()
        }
    }

    /** 图片太多、部分图要再缩小才发得出去时，在等待首字的状态行说明。 */
    private suspend fun List<UIMessage>.showsImageShrink(
        provider: ProviderSetting,
        processingStatus: MutableStateFlow<String?>,
    ): Boolean = withContext(Dispatchers.IO) { shrinksCrowdedImages(provider) }.also {
        if (it) processingStatus.value = statusStrings.resolve(R.string.chat_generation_images_shrunk)
    }

    /**
     * 限流退避：开关开着、[error] 是 429/503 且未超过 [rateLimitRetryPolicy] 的次数时，
     * 在状态栏提示后等待并返回 true（调用方重发），否则返回 false 交给后续分类。
     * 等待取 `Retry-After`，没有则指数退避，都不超过上限。
     */
    private suspend fun awaitRateLimitRetry(
        error: Throwable,
        retries: Int,
        enabled: Boolean,
        processingStatus: MutableStateFlow<String?>,
    ): Boolean {
        val policy = rateLimitRetryPolicy
        if (!enabled || retries >= policy.maxRetries) return false
        val limited = rateLimitedStatus(error) ?: return false
        currentCoroutineContext().ensureActive()
        val wait = computeRateLimitDelayMs(policy, limited, retries)
        processingStatus.value = statusStrings.resolve(
            R.string.chat_generation_rate_limit_retrying,
            limited.statusCode,
            (wait + 999) / 1000,
            retries + 1,
            policy.maxRetries,
        )
        Log.w(
            TAG,
            "Provider rate limited (HTTP ${limited.statusCode}), retrying in ${wait}ms " +
                "(${retries + 1}/${policy.maxRetries})",
        )
        delay(wait)
        return true
    }

    private suspend fun awaitNetworkRetryOrThrow(
        diagnostics: GenerationDiagnostics,
        error: Throwable,
        retryCount: Int,
        processingStatus: MutableStateFlow<String?>,
        enabled: Boolean,
    ): Int {
        val policy = DEFAULT_NETWORK_RETRY_POLICY
        // 用户主动停止生成时，底层连接也可能以 IOException("canceled") 收尾；
        // shouldRetryNetwork 先检查协程状态，确保取消不会被当作网络波动重新拉起。
        val retrying = shouldRetryNetwork(error, retryCount, policy, enabled)
        val report = diagnostics.report(error, retrying)
        if (error is CodexProvider.FinalAnswerInterruptedException) {
            val warning = statusStrings.resolve(R.string.chat_generation_codex_interrupted)
            if (report != null) throw IllegalStateException("$warning\n${report.detail}")
            throw IllegalStateException(warning, error)
        }
        if (!retrying || error !is IOException) throw report?.terminalError(error) ?: error

        val nextRetryCount = retryCount + 1
        val retryDelay = computeNetworkRetryDelayMs(policy, retryCount)
        processingStatus.value = statusStrings.resolve(
            R.string.chat_generation_network_retrying,
            report?.reason ?: getNetworkErrorMessage(error),
            nextRetryCount,
            policy.maxRetries,
        )
        Log.w(
            TAG,
            "Provider connection failed, retrying in ${retryDelay}ms " +
                    "($nextRetryCount/${policy.maxRetries})",
        )
        delay(retryDelay)
        return nextRetryCount
    }

    private fun getNetworkErrorMessage(error: IOException): String {
        val messageRes = when (error) {
            is StreamedArgumentsFallbackException -> R.string.chat_generation_network_tool_fallback
            is UnknownHostException -> R.string.chat_generation_network_unknown_host
            is SocketTimeoutException -> R.string.chat_generation_network_timeout
            is ConnectException, is NoRouteToHostException -> R.string.chat_generation_network_unreachable
            else -> R.string.chat_generation_network_disconnected
        }
        return statusStrings.resolve(messageRes)
    }

    /**
     * 工具输出截断。判定委托 [planToolOutputTruncation]：
     * - [capabilities] 非 null（快照 caller）：按真实能力——有可回读工具且
     *   `/tool_outputs` 已挂载才保存已采集的结果并给回读指引；否则明确截断、不保存、
     *   不假称可回读（与是否有 shell 无关，大输出也截断）。
     * - [capabilities] 为 null（固定 tools 旧 caller）：沿用旧口径——
     *   [fallbackCanSave]（原 hasShellAccess）为 true 才保存，否则原样返回。
     * - [exempt]（[isToolOutputTruncationExempt]）为 true 时一律原样返回。
     */
    internal suspend fun maybeTruncateToolOutput(
        toolCallId: String,
        exempt: Boolean,
        output: List<UIMessagePart>,
        capabilities: WorkspaceRequestCapabilities?,
        fallbackCanSave: Boolean,
        saved: (suspend (fileName: String?, fullText: String, partial: Boolean) -> JsonObject?)? = null,
    ): List<UIMessagePart> {
        // 免截断的工具（搜索）：截断后不再是 JSON，结果列表显示为空、引用跳转失效
        if (exempt) return output
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val nonTextParts = output.filter { it !is UIMessagePart.Text }
        val totalChars = textParts.sumOf { it.text.length }
        val capture = textParts.firstNotNullOfOrNull { part ->
            part.upstreamCaptureTruncation()?.let { it to part.metadata }
        }

        val plan = planToolOutputTruncation(
            totalChars = totalChars,
            maxOutputChars = MAX_TOOL_OUTPUT_CHARS,
            capabilities = capabilities,
            fallbackCanSave = fallbackCanSave,
            upstreamCaptureTruncation = capture?.first,
        ) ?: return output

        val metadata = capture?.second ?: textParts.firstNotNullOfOrNull { it.metadata }
        val fullText = textParts.joinToString("\n") { it.text }
        val preview = fullText.take(TOOL_OUTPUT_PREVIEW_CHARS)

        var fileName: String? = null
        var persistError: String? = null
        if (plan.persistFullOutput) {
            Log.i(TAG, "maybeTruncateToolOutput: persisting tool $toolCallId output ($totalChars chars)")
            var tempFile: File? = null
            try {
                val canonicalFilesDir = context.filesDir.canonicalFile
                val outputDir = File(canonicalFilesDir, FileFolders.TOOL_OUTPUTS)
                if (Files.isSymbolicLink(outputDir.toPath())) {
                    throw IOException(TOOL_OUTPUTS_DIRECTORY_UNAVAILABLE)
                }
                outputDir.mkdirs()
                if (!Files.isDirectory(outputDir.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    outputDir.canonicalFile != outputDir.absoluteFile
                ) {
                    throw IOException(TOOL_OUTPUTS_DIRECTORY_UNAVAILABLE)
                }
                pruneStaleToolOutputs(outputDir)
                val temp = File.createTempFile(".tmp-", ".part", outputDir)
                tempFile = temp
                val target = File(outputDir, toolOutputFileName(toolCallId))
                toolOutputWriter(temp, fullText)
                currentCoroutineContext().ensureActive()
                try {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp.toPath(), target.toPath())
                }
                fileName = target.name
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                persistError = toolOutputPersistError(failure)
            } catch (failure: SecurityException) {
                currentCoroutineContext().ensureActive()
                persistError = toolOutputPersistError(failure)
            } finally {
                tempFile?.let { temp -> runCatching { Files.deleteIfExists(temp.toPath()) } }
            }
        } else {
            Log.i(TAG, "maybeTruncateToolOutput: truncating tool $toolCallId output ($totalChars chars, no readback)")
        }

        val receipt = saved?.invoke(fileName, fullText, capture != null)
        return listOf(
            UIMessagePart.Text(
                plan.renderNotice(fileName, preview, persistError),
                metadata = if (receipt == null) metadata else JsonObject(metadata.orEmpty() + ("tool_result" to receipt)),
            )
        ) + nonTextParts
    }

    private fun toolOutputPersistError(failure: Exception): String {
        val causes = generateSequence<Throwable>(failure) { it.cause }.take(8).toList()
        val messages = causes.mapNotNull { it.message?.lowercase() }
        val reason = when {
            failure.message == TOOL_OUTPUTS_DIRECTORY_UNAVAILABLE -> TOOL_OUTPUTS_DIRECTORY_UNAVAILABLE
            messages.any { "enospc" in it || "no space" in it || "disk full" in it } -> "insufficient storage space"
            messages.any { "erofs" in it || "read-only" in it } -> "storage is read-only"
            causes.any { it is AccessDeniedException || it is SecurityException } ||
                messages.any { "eacces" in it || "eperm" in it || "permission denied" in it } -> "permission denied"
            else -> "storage I/O error"
        }
        Log.w(TAG, "Tool output persistence failed: $reason (${failure.javaClass.simpleName})")
        return reason
    }

    // 截断输出与消息无强引用，按 mtime 做 LRU 兜底清理，避免目录无限增长。
    private fun pruneStaleToolOutputs(dir: File) {
        val cutoff = System.currentTimeMillis() - TOOL_OUTPUT_TTL_MILLIS
        runCatching {
            dir.listFiles()?.forEach { file ->
                val isOutput = file.extension == "txt"
                val isTemp = file.name.startsWith(".tmp-") && file.extension == "part"
                if ((isOutput || isTemp) &&
                    Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    file.lastModified() < cutoff && !file.delete()
                ) {
                    Log.w(TAG, "pruneStaleToolOutputs: failed to delete a stale file")
                }
            }
        }.onFailure {
            Log.w(TAG, "pruneStaleToolOutputs failed (${it.javaClass.simpleName})")
        }
    }

}

/**
 * 把 [metadata] 写回 [messages] 里 [messageIndex] 消息的第 [partIndex] 个 part,
 * 其他 part 不动。只被 ToolExecutionContext 发布回调调用, 保持在原 flow 协程内顺序执行。
 *
 * 严格按下标定位, 不按 toolCallId 匹配: 空 id / 重复 id / 同 id 复用已执行 call
 * 时, 进度只写进本次调用自己的 part, 不会污染同 id 的已执行历史 part, 也不会把
 * 两个并行调用的进度写到同一处。[expectedToolCallId] 仅作确定性健全校验
 * (下标处的 part 必须与选取时记录的是同一个调用); 校验不过时原样返回,
 * 不做模糊查找。
 */
/**
 * 把一次调用的结果写回它自己的 part（按下标定位并核对 toolCallId，不按 id 查找）。
 * metadata 以 messages 里最新的为准：执行期间发布的实时进度不被执行前的快照覆盖。
 */
private fun UIMessagePart.Tool.mergeToolResult(current: JsonObject?): UIMessagePart.Tool {
    val merged = if (current == null || current === metadata) this else {
        val result = metadata.orEmpty().filterKeys { it == TOOL_REVIEW || it == "tool_result" }
        copy(metadata = if (result.isEmpty()) current else JsonObject(current + result))
    }
    return merged.withToolResult()
}

private fun applyToolResultAt(messages: List<UIMessage>, executed: ToolPartRef): List<UIMessage> {
    val target = messages.getOrNull(executed.messageIndex) ?: return messages
    val part = target.parts.getOrNull(executed.partIndex) as? UIMessagePart.Tool ?: return messages
    if (part.toolCallId != executed.tool.toolCallId) return messages
    val updated = target.copy(
        parts = target.parts.toMutableList().apply {
            set(executed.partIndex, executed.tool.mergeToolResult(part.metadata))
        }
    )
    return messages.toMutableList().apply { set(executed.messageIndex, updated) }
}

/**
 * 截断落盘的文件名：provider 的 toolCallId 去掉非法字符后加随机后缀，每次保存都是新文件。
 * 同一个 id 会在后续请求里再次出现（Chat Completions 合成的 `response:tool-N`），
 * 固定文件名会让后一次输出覆盖前一次、旧提示指向的全文随之丢失。
 */
internal fun toolOutputFileName(toolCallId: String): String {
    val sanitized = toolCallId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64).ifBlank { "tool_output" }
    return "${sanitized}_${Uuid.random().toHexString().take(12)}.txt"
}

/**
 * 输出转换只处理这一步新生成的 part（下标 [newPartsFrom] 起）：之前步骤的内容已经处理过，
 * 再处理一遍会让正则这类改写叠加；也让每一步开头的 `<think>` 都能被识别出来。
 */
internal suspend fun UIMessage.transformNewParts(
    newPartsFrom: Int,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): UIMessage {
    val keep = newPartsFrom.coerceIn(0, parts.size)
    if (keep == 0) {
        return transform(listOf(this)).single()
    }
    val transformed = transform(listOf(copy(parts = parts.drop(keep)))).single()
    return transformed.copy(parts = parts.take(keep) + transformed.parts)
}

internal class StepMessages(
    val history: List<UIMessage>,
    val reply: UIMessage,
) : AbstractList<UIMessage>(), RandomAccess {
    override val size = history.size + 1
    override fun get(index: Int) = if (index == size - 1) reply else history[index]
}

private fun List<UIMessage>.replaceLast(newLast: UIMessage): List<UIMessage> {
    if (isEmpty()) return listOf(newLast)
    if (last() === newLast) return this
    if (this is StepMessages) return StepMessages(history, newLast)
    val out = ArrayList<UIMessage>(size)
    for (i in 0 until lastIndex) out.add(this[i])
    out.add(newLast)
    return out
}

/** 不支持工具的模型收不到这两个工具，按普通对话处理。 */
internal fun ChatToolSnapshot.pseudoIoFor(model: Model): PseudoIoNames? =
    pseudoIo?.takeIf { ModelAbility.TOOL in model.abilities }

/**
 * 收到单步回复后的函数/脚本分流入口：
 * 部分生图失败时必须在调用任何函数处理器（酒馆脚本 `handleFunctions`、伪工具 `PseudoIo`、
 * 普通工具审批/执行）之前先剥离本步未执行工具并阻断执行，仅保留正文与有效成图并上报响应。
 */
internal suspend fun settleReceivedStep(
    receivedReply: UIMessage,
    newPartsFrom: Int,
    finishReason: String?,
    pseudoIo: PseudoIoNames?,
    json: Json,
    texts: PromptTexts,
    reportResponse: suspend (UIMessage) -> Unit = {},
    handleScriptFunctions: suspend (UIMessage) -> UIMessage = { it },
): PseudoIo.Settled {
    val isImagePartialFailure = finishReason == AI_IMAGE_GENERATION_FAILED_FINISH_REASON
    val cleanedReply = receivedReply.withoutTemporaryImagePreviews().let { reply ->
        if (!isImagePartialFailure) reply
        else reply.copy(
            parts = reply.parts.filterIndexed { index, part ->
                index < newPartsFrom || part !is UIMessagePart.Tool || part.isExecuted
            }
        )
    }
    reportResponse(cleanedReply)
    if (isImagePartialFailure) {
        return PseudoIo.Settled(cleanedReply.withStepStartMarked(newPartsFrom), retry = false)
    }
    val scriptedReply = handleScriptFunctions(cleanedReply)
    val marked = scriptedReply.withStepStartMarked(newPartsFrom)
    val incomplete = classifyProviderFinishReason(finishReason) == MessageStopReason.MAX_TOKENS &&
        marked.parts.drop(newPartsFrom).any {
            it is UIMessagePart.Tool && !it.isExecuted &&
                (it.input.isBlank() || runCatching { json.parseToJsonElement(it.input) }.isFailure)
        }
    return if (incomplete) {
        val retained = marked.parts.mapIndexed { index, part ->
            if (index < newPartsFrom || part !is UIMessagePart.Tool || part.isExecuted) part
            else part.copy(output = unavailableToolParts(
                json, "OUTPUT_LIMIT_DRAFT", part.toolName, texts,
            ))
        }
        PseudoIo.Settled(marked.copy(parts = retained), retry = false)
    } else {
        pseudoIo?.let { PseudoIo.settle(marked, newPartsFrom, it) }
            ?: PseudoIo.Settled(marked, retry = false)
    }
}

internal const val INTERRUPTED_TOOL_CALL_REASON = "RESPONSE_INTERRUPTED"

/**
 * 流中途断开、马上要重试时，把这次尝试已经给用户看到的内容结算成「已中断」的回复，留作前一个分支；
 * 这一步没有可见内容（只有空白文字/思考、空的伪工具 write）时返回 null，照旧直接重试。
 *
 * 伪工具读写走 [PseudoIo.settleInterrupted]（write 变文字）。其余这一步里还没执行的调用写上
 * unavailable 结果：永远不会再执行，这个分支以后被接着聊时也是成对的调用与结果。
 */
private fun UIMessage.hasDeliveredStepOutput(
    newPartsFrom: Int,
    requirePersistedImages: Boolean,
): Boolean = parts.drop(newPartsFrom.coerceIn(0, parts.size)).any { part ->
    when (part) {
        is UIMessagePart.Text -> part.text.isNotBlank()
        is UIMessagePart.Image -> !part.isTemporaryImagePreview() &&
            part.url.isNotBlank() &&
            (!requirePersistedImages || !part.url.startsWith("data:"))
        is UIMessagePart.Tool -> part.isExecuted
        is UIMessagePart.ServerTool -> part.output != null
        else -> false
    }
}

internal fun UIMessage.withoutNewUnexecutedTools(
    newPartsFrom: Int,
    trackPartIndexes: Boolean = false,
    predicate: (UIMessagePart.Tool) -> Boolean = { true },
): UIMessage {
    val start = newPartsFrom.coerceIn(0, parts.size)
    var hasTarget = false
    for (i in start until parts.size) {
        val part = parts[i]
        if (part is UIMessagePart.Tool && !part.isExecuted && predicate(part)) {
            hasTarget = true
            break
        }
    }
    if (!hasTarget) return this
    val priorIndexes = partSourceIndexes?.takeIf { it.size == parts.size }
    val priorSourceSlots = sourceSlots?.takeIf { it.size == parts.size }
    val keptParts = ArrayList<UIMessagePart>(parts.size)
    val keptIndexes = if (trackPartIndexes || priorIndexes != null) ArrayList<Int>(parts.size) else null
    val keptSourceSlots = if (priorSourceSlots != null) ArrayList<Int?>(parts.size) else null
    for (i in parts.indices) {
        val part = parts[i]
        if (i >= start && part is UIMessagePart.Tool && !part.isExecuted && predicate(part)) continue
        keptParts.add(part)
        keptIndexes?.add(priorIndexes?.get(i) ?: i)
        keptSourceSlots?.add(priorSourceSlots!![i])
    }
    return copy(
        parts = keptParts,
        partSourceIndexes = keptIndexes,
        sourceSlots = keptSourceSlots,
    )
}

internal fun Throwable.attachSuppressedPreservingRoot(suppressedError: Throwable) {
    if (suppressedError === this) return
    val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    var root: Throwable = this
    visited.add(root)
    var depth = 0
    while (depth < 8) {
        val next = root.cause ?: break
        if (!visited.add(next)) break
        root = next
        depth++
    }
    if (suppressedError !== root && root.suppressed.none { it === suppressedError }) {
        root.addSuppressed(suppressedError)
    }
    if (root !== this && suppressed.none { it === suppressedError }) {
        addSuppressed(suppressedError)
    }
}

private fun UIMessage.hasRetainableStepContent(
    newPartsFrom: Int,
    requirePersistedImages: Boolean,
    requireVisibleAgyText: Boolean = false,
): Boolean = parts.drop(newPartsFrom.coerceIn(0, parts.size)).any { part ->
    when (part) {
        is UIMessagePart.Text -> part.text.isNotBlank() && (!requireVisibleAgyText || part.text.hasVisibleAgyText())
        is UIMessagePart.Image -> !part.isTemporaryImagePreview() &&
            part.url.isNotBlank() &&
            (!requirePersistedImages || !part.url.startsWith("data:"))
        else -> false
    }
}

internal fun UIMessage.settleInterruptedAttempt(
    newPartsFrom: Int,
    pseudoIo: PseudoIoNames?,
    json: Json,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): UIMessage? {
    val rawKeepFrom = newPartsFrom.coerceIn(0, parts.size)
    val removedBeforeKeepFrom = parts.take(rawKeepFrom)
        .count { it is UIMessagePart.Image && it.isTemporaryImagePreview() }
    val cleaned = withoutTemporaryImagePreviews()
    val keepFrom = (rawKeepFrom - removedBeforeKeepFrom).coerceIn(0, cleaned.parts.size)
    pseudoIo?.let { names -> PseudoIo.settleInterrupted(cleaned, keepFrom, names)?.let { return it } }
    fun isPseudoCall(part: UIMessagePart.Tool) = pseudoIo != null && part.toolName in setOf(pseudoIo.read, pseudoIo.write)
    val visible = cleaned.parts.drop(keepFrom).any { part ->
        part is UIMessagePart.Text && part.text.isNotBlank() ||
            part is UIMessagePart.Image && !part.isTemporaryImagePreview() &&
                part.url.isNotBlank() && !part.url.startsWith("data:") ||
            part is UIMessagePart.Tool && !part.isExecuted && !isPseudoCall(part)
    }
    if (!visible) return null
    val marked = cleaned.withStepStartMarked(keepFrom)
    return marked.copy(parts = marked.parts.mapIndexedNotNull { index, part ->
        when {
            index < keepFrom || part !is UIMessagePart.Tool || part.isExecuted -> part
            isPseudoCall(part) -> null
            else -> part.copy(output = unavailableToolParts(json, INTERRUPTED_TOOL_CALL_REASON, part.toolName, texts))
        }
    })
}

/** 给这一步的第一个工具调用打上步界标记（见 [TOOL_STEP_START_KEY]）。 */
internal fun UIMessage.withStepStartMarked(newPartsFrom: Int): UIMessage {
    val index = parts.indices.firstOrNull { it >= newPartsFrom && (parts[it] as? UIMessagePart.Tool)?.isExecuted == false }
        ?: return this
    return copy(parts = parts.toMutableList().apply { set(index, (parts[index] as UIMessagePart.Tool).markedAsStepStart()) })
}

/** 压缩请求的回复里有工具调用而没有摘要。 */
class CompressionToolCallException : IllegalStateException("The model called a tool instead of writing the summary")

class CompressionSummaryTruncatedException(
    val stopReason: MessageStopReason,
    val rawFinishReason: String?,
) : IllegalStateException("The provider did not complete the compression summary ($rawFinishReason)")

private val NON_SUCCESS_COMPRESSION_FINISH_REASONS =
    setOf("failed", "cancelled", "aborted", "in_progress", "queued", "requires_action")

internal fun validateCompressionFinishReason(finishReason: String?, input: List<UIMessage.CliInput>? = null) {
    val stopReason = classifyProviderFinishReason(finishReason) ?: MessageStopReason.INCOMPLETE.takeIf {
        finishReason?.trim()?.lowercase()?.let { it in NON_SUCCESS_COMPRESSION_FINISH_REASONS } == true
    }
    if (stopReason != null) throw CompressionSummaryTruncatedException(stopReason, finishReason)
    validateCompressionInput(input)
}

internal fun validateCompressionInput(input: List<UIMessage.CliInput>?) {
    if (input?.any { it.call == "initial" && it.partial } == true) {
        throw CliSourceException("压缩时只有部分内容送达，已保留原文。请缩小本次压缩范围后再试。")
    }
}

/** 单次压缩请求超过用户设定的超时秒数。 */
class CompressionTimeoutException(val timeoutSeconds: Int) :
    IllegalStateException("Compression request timed out after ${timeoutSeconds}s")

/** 分段压缩所需或实际发起的请求次数超过上限。 */
class CompressionRequestLimitException(val maxRequests: Int) :
    IllegalStateException("Compression exceeded the limit of $maxRequests requests")

internal data class CompressionRunResult(
    val summary: String,
    val requestCount: Int,
    val completedChunks: Int,
    val totalChunks: Int,
    val chunked: Boolean,
    val totalUsage: TokenUsage?,
)

/**
 * 取出压缩请求回复里的摘要正文。
 *
 * 指令要求不调用工具，模型仍可能发起调用。这时附带的文本只是「我先看看文件」之类的说明，
 * 当成摘要保存会让之后的请求丢掉全部历史，所以返回 null 交给调用方报错。
 * 压缩请求不经过输出转换器，正文开头的 <think> 思考内容也要在这里剥掉，否则会存进摘要。
 */
internal fun UIMessage.compressionSummaryOrNull(): String? {
    if (getTools().isNotEmpty()) return null
    return listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
        .toText()
        .trim()
}

/** 由本轮模型生成的消息记下模型名称与头像快照，模型以后被删掉也能显示是谁生成的。 */
internal fun UIMessage.withModelSnapshot(model: Model, providerAvatar: AIAvatar? = null): UIMessage =
    if (modelId == model.id && modelSnapshot == null) {
        copy(
            modelSnapshot = ModelSnapshot(
                modelId = model.modelId,
                displayName = model.displayName,
                avatar = model.avatar,
                providerAvatar = providerAvatar,
            )
        )
    } else {
        this
    }

/** 本次快照里 [wireName] 对应的内置工具稳定 ID；MCP 工具即使名字撞上内置别名也不算。 */
private data class SnapshotSlotState(
    val entry: ChatToolSnapshot?,
    val generation: Long,
    val inflight: Pair<Long, CompletableDeferred<ChatToolSnapshot>>?,
    val reuseEnabled: Boolean,
)

/**
 * 步内单次审批批次私有的工具快照复用协调器（每轮 step 重建，不跨请求/重试，不缓存 stillAuthorized）。
 * Mutex 仅保护 entry / generation / inflight；外部校验、工厂重建与等待全部在锁外执行。
 */
private class ExecutionSnapshots(
    private val providerFetch: suspend () -> ChatToolSnapshot,
    private val fixedFallback: () -> ChatToolSnapshot,
    private val isDynamic: Boolean,
) {
    private val mutex = Mutex()
    private var entry: ChatToolSnapshot? = null
    private var generation: Long = 0L
    private var reuseEnabled: Boolean = isDynamic
    private var inflight: Pair<Long, CompletableDeferred<ChatToolSnapshot>>? = null

    private suspend fun isReusable(snapshot: ChatToolSnapshot, target: ToolReuseTarget): Boolean {
        val validator = snapshot.validateReuse ?: return false
        return snapshot.isCurrent() && validator(target) && snapshot.isCurrent()
    }

    suspend fun current(target: ToolReuseTarget): ChatToolSnapshot {
        if (!isDynamic) return fixedFallback()
        if (target is ToolReuseTarget.Request) return providerFetch()
        if (target is ToolReuseTarget.Approval) {
            val fresh = providerFetch()
            val canReuse = fresh.validateReuse != null
            mutex.withLock {
                generation++
                reuseEnabled = canReuse
                entry = if (canReuse && fresh.isCurrent()) fresh else null
                inflight = null
            }
            return fresh
        }
        var attempts = 0
        while (true) {
            val (candidate, seenGen, existingFlight, allowed) = mutex.withLock {
                SnapshotSlotState(entry, generation, inflight, reuseEnabled)
            }
            if (!allowed) return providerFetch()
            if (candidate != null && isReusable(candidate, target)) {
                return candidate
            }
            if (existingFlight != null) {
                val awaited = existingFlight.second.await()
                if (isReusable(awaited, target)) return awaited
                if (awaited.isCurrent()) {
                    // Fresh snapshot is current, meaning this target explicitly opted out of reuse.
                    return providerFetch()
                }
                attempts++
                if (attempts > MAX_STALE_SNAPSHOT_REBUILDS) {
                    throw StaleToolSnapshotException(MAX_STALE_SNAPSHOT_REBUILDS)
                }
                yield()
                continue
            }
            var flightToRun: CompletableDeferred<ChatToolSnapshot>? = null
            var flightGen = 0L
            var flightToJoin: CompletableDeferred<ChatToolSnapshot>? = null
            var retryLoop = false
            mutex.withLock {
                if (!reuseEnabled) {
                    retryLoop = false
                } else if (generation != seenGen && entry != null && entry !== candidate) {
                    retryLoop = true
                } else if (inflight != null) {
                    flightToJoin = inflight!!.second
                } else {
                    val created = CompletableDeferred<ChatToolSnapshot>()
                    flightGen = ++generation
                    inflight = flightGen to created
                    flightToRun = created
                }
            }
            if (retryLoop) continue
            val join = flightToJoin
            if (join != null) {
                val awaited = join.await()
                if (isReusable(awaited, target)) return awaited
                if (awaited.isCurrent()) return providerFetch()
                attempts++
                if (attempts > MAX_STALE_SNAPSHOT_REBUILDS) {
                    throw StaleToolSnapshotException(MAX_STALE_SNAPSHOT_REBUILDS)
                }
                yield()
                continue
            }
            val flight = flightToRun ?: return providerFetch()
            try {
                val fresh = providerFetch()
                val canReuse = fresh.validateReuse != null
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (generation == flightGen) {
                            reuseEnabled = canReuse
                            entry = if (canReuse && fresh.isCurrent()) fresh else null
                            if (inflight?.first == flightGen) inflight = null
                        }
                    }
                }
                flight.complete(fresh)
                return fresh
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (generation == flightGen) {
                            entry = null
                            if (inflight?.first == flightGen) inflight = null
                        }
                    }
                }
                flight.completeExceptionally(failure)
                throw failure
            }
        }
    }

    suspend fun clear() {
        mutex.withLock {
            generation++
            entry = null
            inflight = null
        }
    }
}

private fun ChatToolSnapshot.canonicalWireName(wireName: String): String {
    if (wireRenames.isEmpty()) return wireName
    return wireRenames.entries.firstOrNull { it.value == wireName }?.key ?: wireName
}

private fun ChatToolSnapshot.builtinToolId(wireName: String, overrides: Map<String, ToolOverride>): String? {
    if (toolCategories[wireName] == ToolCategory.MCP) return null
    return resolveBuiltinToolId(wireName, overrides).takeIf { BuiltinToolCatalog[it] != null }
}

/** 搜索工具的报错只跟全局模板（和它的参数一样），其余跟本次生成的模板。 */
private fun ChatToolSnapshot.textsFor(toolId: String?): PromptTexts =
    if (toolId == BuiltinToolIds.SEARCH_WEB || toolId == BuiltinToolIds.SCRAPE_WEB) globalTexts else texts

/** Preserve user-written parallel instructions, including custom templates with a built-in fallback. */
internal fun parallelToolCallsPrompt(config: ToolExecutionConfig, tools: List<Tool>, texts: PromptTexts = PromptTexts.ORIGINAL_EN): String? {
    if (config.effectiveLimit() <= 1) return null
    val parallelTools = tools.filter { it.concurrency.mayRunInParallel }
    if (parallelTools.size < 2) return null
    if (texts.templateId in PromptRegistry.BUILTIN_IDS) return null
    val keys = buildList {
        add("prompt.f10")
        if (parallelTools.any { it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT }) add("prompt.f27")
    }
    return keys.mapNotNull { key ->
        val value = texts.raw(key)
        if (value.isNullOrBlank() || PromptRegistry.data.builtins.values.any { it.entries[key] == value }) null
        else texts.text(key)
    }.joinToString(" ").ifEmpty { null }
}

/**
 * 在 [messageIndex]/[partIndex] 的工具 part 上写入开始执行时间（同时清掉可能残留的结束时间）。
 * 和 [updateToolPartMetadataAt] 一样按下标定位并核对 [expectedToolCallId]，对不上原样返回。
 */
internal fun markToolStartedAt(
    messages: List<UIMessage>,
    messageIndex: Int,
    partIndex: Int,
    expectedToolCallId: String,
    startedAt: Instant,
): List<UIMessage> {
    val target = messages.getOrNull(messageIndex) ?: return messages
    val part = target.parts.getOrNull(partIndex) as? UIMessagePart.Tool ?: return messages
    if (part.toolCallId != expectedToolCallId) return messages
    val updated = target.copy(
        parts = target.parts.toMutableList().apply {
            set(partIndex, part.copy(startedAt = startedAt, finishedAt = null))
        }
    )
    return messages.toMutableList().apply { set(messageIndex, updated) }
}

/** 工具从 [startedAt] 开始执行并在此刻结束；[startedAt] 为空（没有真正执行）时原样返回。 */
internal fun UIMessagePart.Tool.timedSince(startedAt: Instant?): UIMessagePart.Tool =
    if (startedAt == null) this else copy(startedAt = startedAt, finishedAt = Clock.System.now())

internal fun updateToolPartMetadataAt(
    messages: List<UIMessage>,
    messageIndex: Int,
    partIndex: Int,
    expectedToolCallId: String,
    metadata: JsonObject,
): List<UIMessage> {
    val target = messages.getOrNull(messageIndex) ?: return messages
    val part = target.parts.getOrNull(partIndex) as? UIMessagePart.Tool ?: return messages
    if (part.toolCallId != expectedToolCallId) {
        Log.w(
            TAG,
            "updateToolPartMetadataAt: index $messageIndex/$partIndex expected $expectedToolCallId " +
                "but found ${part.toolCallId}; skip (no fuzzy dispatch)",
        )
        return messages
    }
    val updated = target.copy(
        parts = target.parts.toMutableList().apply {
            set(partIndex, part.copy(metadata = replaceToolProgressMetadata(part.metadata, metadata)))
        }
    )
    return messages.toMutableList().apply { set(messageIndex, updated) }
}

private const val MALFORMED_TOOL_CALL_RETRY_HINT =
    "Your previous tool call was rejected by the API with MALFORMED_FUNCTION_CALL (likely due to invalid JSON or complex string escaping). Please retry once with cleanly formatted valid JSON arguments and simpler string quoting."

// Provider-issued signature/order provenance and server-issued Codemode approval grant.
// Gemini 3+ rejects the next request with HTTP 400 when the step's first function call comes back
// without its thoughtSignature; Codemode requires preserving its signed approval grant across progress updates.
private val PROVIDER_TOOL_METADATA_KEYS = setOf(
    "thoughtSignature",
    "interactions_signature", "interactions_step_index", "interactions_content_index", "interactions_exchange_key",
    CLI_SOURCE,
    TOOL_STEP_START_KEY,
    "codemode_approval_grant",
    COLLABORATION_GRANT,
    WORKSPACE_TOOL_IDENTITY,
    WORKSPACE_TOOL_BINDING_ID,
    WORKSPACE_TOOL_LABEL,
)

/** Progress replaces its own UI metadata, but never erases provider provenance or forges it. */
internal fun replaceToolProgressMetadata(current: JsonObject?, progress: JsonObject): JsonObject {
    val preserved = current.orEmpty().filterKeys { it in PROVIDER_TOOL_METADATA_KEYS }
    return JsonObject(progress.filterKeys { it !in PROVIDER_TOOL_METADATA_KEYS } + preserved)
}

private fun tryResolveOriginalSlot(
    stepMap: StepSlotMap?,
    messageId: Uuid,
    modelPartIndex: Int,
): Int? {
    val active = stepMap?.takeIf { it.messageId == messageId || it.rootMessageId == messageId }
        ?: return modelPartIndex
    return active.modelToOriginal(modelPartIndex)
}

private fun resolveOriginalSlot(
    stepMap: StepSlotMap?,
    messageId: Uuid,
    modelPartIndex: Int,
): Int = checkNotNull(tryResolveOriginalSlot(stepMap, messageId, modelPartIndex)) {
    "工具槽位置 $modelPartIndex 指向合成前缀，无法映射到原槽。"
}

private fun fallbackStepSlotMap(tail: UIMessage): StepSlotMap {
    val slots = tail.sourceSlots
    return if (slots == null) {
        StepSlotMap.fromBases(tail, tail)
    } else {
        val inferredOrigSize = (slots.filterNotNull().maxOrNull() ?: -1) + 1
        StepSlotMap(
            messageId = tail.id,
            rootMessageId = tail.id,
            publicBase = null,
            modelBase = tail,
            originalPrefixSize = inferredOrigSize,
            projectedPrefixSlots = slots.toList(),
        )
    }
}

private fun advanceStepSlotMap(
    previous: StepSlotMap,
    currentModelTail: UIMessage,
    verifiedPublicSlots: Map<Pair<Uuid, Int>, List<UIMessagePart>>,
): StepSlotMap {
    if (previous.modelBase == currentModelTail && previous.messageId == currentModelTail.id) {
        return previous
    }
    val advancedPublic = WorkRun.projectAssistantForPublic(
        incoming = currentModelTail,
        stepMap = previous,
        verifiedPublicSlots = verifiedPublicSlots,
        isStepBaseReplacement = false,
        framePartSourceIndexes = null,
    ) ?: previous.publicBase ?: currentModelTail.copy(sourceSlots = null, partSourceIndexes = null)
    val isIdentity = previous.projectedPrefixSlots == null &&
        previous.originalPrefixSize == previous.projectedPrefixSize &&
        advancedPublic.parts.size == currentModelTail.parts.size
    val extendedSlots = if (isIdentity) {
        null
    } else {
        List(currentModelTail.parts.size) { idx -> previous.modelToOriginal(idx) }
    }
    return StepSlotMap(
        messageId = currentModelTail.id,
        rootMessageId = previous.rootMessageId,
        publicBase = advancedPublic,
        modelBase = currentModelTail,
        originalPrefixSize = advancedPublic.parts.size,
        projectedPrefixSlots = extendedSlots,
    )
}

package me.rerere.rikkihub.web.dto

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ImageSend
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.freehand.ContextDisplay
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.service.HistoryChoice
import me.rerere.rikkihub.service.HistoryRef
import me.rerere.rikkihub.service.WorkspaceTarget
import me.rerere.rikkihub.service.agyEditableTextSlots
import me.rerere.rikkihub.service.forkPrefixStamps
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

// ========== Request DTOs ==========

@Serializable
data class SendMessageRequest(
    val parts: List<UIMessagePart>,
    /** 新会话首条消息归入的文件夹（侧边栏当前选中的）；已存在的会话忽略 */
    val folderId: String? = null,
    val modeInjectionIds: List<String>? = null,
    val lorebookIds: List<String>? = null,
    val diceIds: List<String>? = null,
    val answer: Boolean = true,
    val previewToken: String? = null,
    val scriptVisit: String? = null,
    val webOperation: String? = null,
    val messageId: String? = null,
    val initialTitle: String? = null,
    val expectedAssistantId: String? = null,
    /** Absent for older clients, empty for ordinary chat, otherwise the selected CLI agent. */
    val expectedCliAgentId: String? = null,
    val expectedBranch: String? = null,
    val skipAttachedMessageId: String? = null,
    val expectedRunId: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val expectedWorkspace: WorkspaceTarget? = null,
    val historyChoice: HistoryChoice? = null,
)

@Serializable
data class ContinueAttachedSendRequest(
    val confirmChanged: Boolean = false,
    val operationId: String? = null,
    val expectedRunId: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val expectedWorkspace: WorkspaceTarget? = null,
    val historyChoice: HistoryChoice? = null,
)

@Serializable
data class RegenerateRequest(
    val messageId: String,
    val scriptVisit: String? = null,
    val operationId: String? = null,
    val includeOnce: Boolean = false,
    val confirmedFollowing: List<String>? = null,
    val replacementFiles: Map<Int, Long> = emptyMap(),
    /** The client's view ended with this question, so it asked for a first answer, not another version. */
    val unanswered: Boolean = false,
    val expectedRunId: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val expectedWorkspace: WorkspaceTarget? = null,
    val historyChoice: HistoryChoice? = null,
    val expectedReplyEpoch: Long? = null,
    val expectedPathStamp: String? = null,
    val expectedFollowing: List<String>? = null,
    val confirmChanged: Boolean = false,
)

@Serializable
data class ToolApprovalRequest(
    val toolCallId: String,
    val approved: Boolean,
    val reason: String = "",
    val answer: String? = null,
    val messageId: String? = null,
    val partIndex: Int? = null,
    val expectedScriptSha256: String? = null,
)

@Serializable
data class EditMessageRequest(
    val parts: List<UIMessagePart>,
    val expectedBranch: String? = null,
    val revokeAffectedCheckpoints: Boolean = false,
    val expectedNodeId: String? = null,
    val expectedCurrentId: String? = null,
    val expectedAgySessionId: String? = null,
    val expectedSummary: String? = null,
    val expectedAffectedCheckpoints: List<String>? = null,
    val textSlots: List<Int>? = null,
    val removedAttachmentSlots: List<Int> = emptyList(),
    val expectedReplyEpoch: Long? = null,
    val expectedPathStamp: String? = null,
)

@Serializable
data class ForkConversationRequest(
    val messageId: String,
    val operationId: String? = null,
    val expectedGeneration: Long? = null,
    val expectedPath: List<HistoryRef>? = null,
    val expectedPrefix: String? = null,
)

@Serializable
data class SelectMessageNodeRequest(
    val selectIndex: Int,
    val expectedCurrentId: String? = null,
    val expectedTargetId: String? = null,
    val revokeAffectedCheckpoints: Boolean = false,
    val expectedAffectedCheckpoints: List<String>? = null,
    val expectedReplyEpoch: Long? = null,
    val expectedPathStamp: String? = null,
    val locate: HistoryRef? = null,
)

@Serializable
data class MoveConversationRequest(
    val assistantId: String
)

@Serializable
data class UpdateConversationTitleRequest(
    val title: String
)

@Serializable
data class UpdateConversationInjectionsRequest(
    val modeInjectionIds: List<String>,
    val lorebookIds: List<String>,
    /** null = 不改（旧网页端不发这个字段）。 */
    val diceIds: List<String>? = null,
)

@Serializable
data class CreateFolderRequest(
    val name: String
)

@Serializable
data class RenameFolderRequest(
    val name: String
)

@Serializable
data class MoveConversationToFolderRequest(
    // null 表示移出文件夹（未归类）
    val folderId: String? = null
)

@Serializable
data class UpdateAssistantRequest(
    val assistantId: String
)

@Serializable
data class UpdateAssistantModelRequest(
    val assistantId: String,
    val modelId: String,
)

@Serializable
data class UpdateAssistantReasoningLevelRequest(
    val assistantId: String,
    val reasoningLevel: ReasoningLevel,
)

@Serializable
data class UpdateAssistantMcpServersRequest(
    val assistantId: String,
    val mcpServerIds: List<String>,
)

@Serializable
data class UpdateAssistantInjectionsRequest(
    val assistantId: String,
    val modeInjectionIds: List<String>,
    val lorebookIds: List<String>,
    // Omitted keeps the legacy empty list. The separate quick-message drawer sends null to preserve membership.
    val quickMessageIds: List<String>? = emptyList(),
    /** null = 不改（旧网页端不发这个字段）。 */
    val diceIds: List<String>? = null,
)

@Serializable
data class UpdateSearchEnabledRequest(
    val assistantId: String,
    val enabled: Boolean,
)

@Serializable
data class UpdateSearchServiceRequest(
    val index: Int,
)

@Serializable
data class UpdateBuiltInToolRequest(
    val modelId: String,
    val tool: String,
    val enabled: Boolean,
)

@Serializable
data class UpdateFavoriteModelsRequest(
    val modelIds: List<String>,
)

/**
 * Validated merge-patch body for PUT /api/conversations/{id}.
 *
 * A patchedXxx flag marks the key as present in the request body; a null value
 * then means "clear the field" (explicit JSON null), not "leave unchanged".
 */
data class ConversationMetadataPatch(
    val patchedTitle: Boolean = false,
    val title: String? = null,
    val patchedCustomSystemPrompt: Boolean = false,
    val customSystemPrompt: String? = null,
    val patchedWorkspaceCwd: Boolean = false,
    val workspaceCwd: String? = null,
    /** null = unchanged. */
    val workspaceCwdScoped: Boolean? = null,
)

@Serializable
data class TranslateMessageRequest(
    val language: String,
)

// ========== Response DTOs ==========

@Serializable
data class ConversationListDto(
    val id: String,
    val generation: Long,
    val revision: Long,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val folderId: String? = null,
    val characterId: String? = null,
    val createAt: Long,
    val updateAt: Long,
    val isGenerating: Boolean = false
)

@Serializable
data class FolderDto(
    val id: String,
    val assistantId: String,
    val name: String,
    val sortIndex: Int,
    val createAt: Long,
)

@Serializable
data class PagedResult<T>(
    val items: List<T>,
    val nextOffset: Int? = null,
    val hasMore: Boolean = nextOffset != null
)

@Serializable
data class UploadedFileDto(
    val id: Long,
    val url: String,
    val fileName: String,
    val mime: String,
    val size: Long,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val image: UploadedImageDto? = null,
)

@Serializable
data class UploadedImageDto(
    /** 按设置定下的处理方式，为空时要问用户。 */
    val send: ImageSend?,
    val original: ImageSend,
    val compressed: ImageSend,
    /** 超过提示线时才有。 */
    val before: Facts?,
    /** 要问用户时才有。 */
    val after: Facts?,
) {
    @Serializable
    data class Facts(val width: Int, val height: Int, val bytes: Long)
}

@Serializable
data class UploadFilesResponseDto(
    val files: List<UploadedFileDto>,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val rejected: List<Rejected> = emptyList(),
) {
    @Serializable
    data class Rejected(val fileName: String, val reason: String)
}

// JsonInstant encodes defaults. Even empty local bindings must stay off the wire.
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
private object WebCliSessionSerializer : JsonTransformingSerializer<ConversationCliSession>(ConversationCliSession.serializer()) {
    private val visible = setOf(
        "agentId", "acpSessionId", "permissionMode", "modelId", "modeId", "configValues", "historyFingerprint",
        "needsHistorySeed", "lastActiveAtMillis", "profileMode", "workspaceAgentName", "replaceWorkspaceAgentBody",
        "usesSharedWorkspace", "freehandWorkspaceId",
    )

    override fun transformSerialize(element: JsonElement): JsonElement = JsonObject(element.jsonObject.filterKeys { it in visible })
}

@Serializable
data class ConversationDto(
    val id: String,
    val assistantId: String,
    val title: String,
    val messages: List<MessageNodeDto>,
    val chatSuggestions: List<String>,
    val isPinned: Boolean,
    val customSystemPrompt: String? = null,
    val modeInjectionIds: List<String> = emptyList(),
    val lorebookIds: List<String> = emptyList(),
    val diceIds: List<String> = emptyList(),
    val workspaceCwd: String? = null,
    val workspaceCwdScoped: Boolean = true,
    val folderId: String? = null,
    val characterId: String? = null,
    @Serializable(with = WebCliSessionSerializer::class)
    val cliSession: ConversationCliSession? = null,
    val agyRevisionActive: Boolean = false,
    /** 本会话的压缩设置（mode: off | notify | auto，templateId）；null 或缺字段 = 跟随全局 */
    val compression: me.rerere.rikkihub.data.ai.ConversationCompressionOverride? = null,
    val createAt: Long,
    val updateAt: Long,
    val isGenerating: Boolean = false,
    val queueSize: Int = 0,
    val queuePaused: Boolean = false,
    val replyMessageId: String? = null,
    val generation: Long = 0,
    val linkedTavernSources: List<String> = emptyList(),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val attachedSend: AttachedSendDto? = null,
    val workspaceTarget: WorkspaceTarget? = null,
    val historyStatus: String? = null,
    val replyEpoch: Long = 0,
    val replyPathKey: String = "",
    val pathStamp: String? = null,
    val canRetryFork: Boolean = false,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val contextDisplay: ContextDisplay? = null,
    /**
     * 「仅显示」正则处理后的 `contextDisplay` 精简正文，外层键是消息 ID，内层键是 part 下标（只含被改过的 TEXT 项）。
     * `contextDisplay.parts` 里的 `text` 保持未经过「仅显示」正则的原精简文字，供单条复制使用；无改写时为 null。
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val contextPartDisplay: Map<String, Map<Int, String>>? = null,
)

@Serializable
data class AttachedSendDto(
    val messageId: String,
    val operationId: String,
    val canContinueDirectly: Boolean,
    val canContinueWithConfirm: Boolean,
    val targetChanged: Boolean = false,
    val reason: String? = null,
    val runId: String? = null,
    val workspace: WorkspaceTarget? = null,
    val holdReason: String? = null,
)

@Serializable
data class MessageNodeDto(
    val id: String,
    val messages: List<MessageDto>,
    val selectIndex: Int,
    val isFavorite: Boolean = false,
    val forkPrefix: String? = null,
)

@Serializable
internal data class MessageLocationDto(
    val visible: Boolean,
    val node: MessageNodeDto,
    val path: List<HistoryRef>,
    val replyEpoch: Long,
    val pathStamp: String,
)

@Serializable
data class QueuedMessageDto(
    val id: String,
    val parts: List<UIMessagePart>,
    val answer: Boolean,
    val isEditing: Boolean,
    val runId: String? = null,
    val workspace: WorkspaceTarget? = null,
    val holdReason: String? = null,
    val operationId: String? = null,
)

@Serializable
data class ConversationWaitDto(
    val reason: String,
    val operationId: String? = null,
    val runId: String? = null,
    val messageId: String? = null,
    val replyId: String? = null,
)

@Serializable
data class MessageQueueDto(
    val messages: List<QueuedMessageDto>,
    val paused: Boolean,
    val wait: ConversationWaitDto? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val updatedRunId: String? = null,
)

@Serializable
data class MessageDto(
    val id: String,
    val role: String,
    val parts: List<UIMessagePart>,
    val annotations: List<UIMessageAnnotation> = emptyList(),
    val createdAt: String,
    val finishedAt: String? = null,
    val modelId: String? = null,
    /** 模型名称快照：模型被删除后用它显示这条消息由谁生成 */
    val modelSnapshot: ModelSnapshot? = null,
    val contextLength: Int? = null,
    /** 同一消息各逻辑模型步骤已报告用量的累计 */
    val usage: TokenUsage? = null,
    /** true = 完整成功累计；false = 生成中或已知不完整；null = 旧数据未知 */
    val usageComplete: Boolean? = null,
    /** 异常结束原因（达到最大输出/内容拦截/工具步数上限/提前结束）；正常结束为 null */
    val stopReason: MessageStopReason? = null,
    /** 应用侧观测耗时（毫秒）：流式从首 chunk 起，非流式含请求等待；不含工具/审批 */
    val generationTimeMs: Long? = null,
    /** 最近逻辑模型步骤的 usage 参考，不是下一次请求的精确上下文容量 */
    val lastUsage: TokenUsage? = null,
    val stepCount: Int? = null,
    val translation: String? = null,
    /** 每轮标题；正文里的 `<rk-title>` 标签由网页端显示时去掉 */
    val title: String? = null,
    /** 压缩检查点：此消息是它之前全部历史的摘要，之前的消息不再发送给模型 */
    val isContextCheckpoint: Boolean = false,
    /** 检查点元数据（生成方式、模板、覆盖范围、用量等）；旧检查点缺省为 null */
    val checkpointMeta: ContextCheckpointMetadata? = null,
    /** Validated chart_display results; null when the message has none. */
    val charts: List<ChartDto>? = null,
    /**
     * 「仅显示」正则处理后的文字，键是 `parts` 的下标（只有文字和推理部分，且只含被改过的）。
     * 存储里的文字不变；没有这类脚本时为 null。
     */
    val display: Map<Int, String>? = null,
    val companionRevision: me.rerere.rikkihub.data.board.CompanionRevision? = null,
    val hasCodexDetails: Boolean = false,
    val cliHistoryStatus: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val cliInput: List<CliInputDto> = emptyList(),
    val isSynthetic: Boolean = false,
    val literalInput: Boolean = false,
    val editableTextSlots: List<Int>? = null,
    val stoppedBodySlots: List<Int>? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cliNotices: List<CliNoticeDto> = emptyList(),
)

@Serializable
data class CliNoticeDto(val kind: String, val call: String)

@Serializable
data class CliInputDto(
    val messageId: String? = null,
    val part: Int? = null,
    val kind: String,
    val status: String,
    val retainedBytes: Long? = null,
    val totalBytes: Long,
    val role: String? = null,
    val call: String = "initial",
    val scope: String? = null,
    val clipStamp: String? = null,
    val sourceKey: String? = null,
)

@Serializable
data class ForkConversationResponse(
    val conversationId: String
)

@Serializable
data class MessageSearchResultDto(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Long,
    val snippet: String,
    val matchText: String = "",
    val matchOffset: Int = 0,
)

// ========== SSE Event DTOs ==========

@Serializable
data class ConversationSnapshotEvent(
    val type: String = "snapshot",
    val seq: Long,
    val conversation: ConversationDto,
    val serverTime: Long = System.currentTimeMillis()
)

@Serializable
data class ConversationNodeUpdateEvent(
    val type: String = "node_update",
    val seq: Long,
    val conversationId: String,
    val nodeId: String,
    val nodeIndex: Int,
    val node: MessageNodeDto,
    val updateAt: Long,
    val isGenerating: Boolean,
    val serverTime: Long = System.currentTimeMillis(),
    val replyMessageId: String? = null,
    val replyEpoch: Long = 0,
    val replyPathKey: String = "",
    val pathStamp: String? = null,
)

@Serializable
data class ConversationQueueEvent(
    val type: String = "queue_update",
    val conversationId: String,
    val queue: MessageQueueDto,
    val serverTime: Long = System.currentTimeMillis()
)

@Serializable
data class ConversationAttachedSendEvent(
    val type: String = "attached_send",
    val conversationId: String,
    val attachedSend: AttachedSendDto? = null,
    val serverTime: Long = System.currentTimeMillis()
)

@Serializable
data class ErrorEvent(
    val type: String = "error",
    val message: String,
    /** compress_and_retry：回复超出上下文窗口，可「压缩后重试」 */
    val solution: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val errorCode: String? = null,
)

@Serializable
data class ConversationErrorDto(
    val id: String,
    val message: String,
    val title: String? = null,
    /** compress_and_retry：回复超出上下文窗口，可「压缩后重试」 */
    val solution: String? = null,
    val timestamp: Long,
    val affectsReply: Boolean = true,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val errorCode: String? = null,
)

@Serializable
data class ConversationTurnResultEvent(
    val type: String = "turn_result",
    val conversationId: String,
    val kind: String,
    val status: String,
    val operationId: String,
    val assistantId: String,
    val generation: Long,
    val userNodeId: String? = null,
    val userMessageId: String? = null,
    val queueRunId: String? = null,
    val answerMessageId: String? = null,
    val answerAnchorNodeId: String? = null,
)

@Serializable
data class ConversationErrorsEvent(
    val type: String = "errors",
    val conversationId: String,
    val errors: List<ConversationErrorDto>,
)

@Serializable
data class ConversationListInvalidateEvent(
    val type: String = "invalidate",
    val assistantId: String,
    val timestamp: Long
)

@Serializable
data class FolderListEvent(
    val assistantId: String,
    val folders: List<FolderDto>,
)

/**
 * `workspace_update` 多路事件: 工作区行任意列变化后推送受影响 id。
 * 前端据此 invalidate React Query 工作区 detail/list, 跨 App/Web 修改可见。
 */
@Serializable
data class WorkspaceUpdateEvent(
    val workspaceIds: List<String>,
    val timestamp: Long,
)

// ========== Conversion Extensions ==========

fun Conversation.toListDto(isGenerating: Boolean = false) = ConversationListDto(
    id = id.toString(),
    generation = generation,
    revision = revision,
    assistantId = assistantId.toString(),
    title = title,
    isPinned = isPinned,
    folderId = folderId?.toString(),
    characterId = characterId?.toString(),
    createAt = createAt.toEpochMilli(),
    updateAt = updateAt.toEpochMilli(),
    isGenerating = isGenerating
)

fun me.rerere.rikkihub.data.model.Folder.toDto() = FolderDto(
    id = id.toString(),
    assistantId = assistantId.toString(),
    name = name,
    sortIndex = sortIndex,
    createAt = createAt.toEpochMilli(),
)

fun Conversation.toDto(
    isGenerating: Boolean = false,
    queueSize: Int = 0,
    queuePaused: Boolean = false,
    attachedSend: AttachedSendDto? = null,
    workspaceTarget: WorkspaceTarget? = null,
    historyStatus: String? = null,
    forkPrefixes: Map<Uuid, String> = forkPrefixStamps(),
    canRetryFork: Boolean = false,
) = ConversationDto(
    id = id.toString(),
    generation = generation,
    assistantId = assistantId.toString(),
    title = title,
    messages = messageNodes.map { it.toDto(forkPrefixes[it.id]) },
    replyEpoch = replyEpoch,
    replyPathKey = replyPathKey,
    pathStamp = replyPathStamp,
    canRetryFork = canRetryFork,
    chatSuggestions = chatSuggestions,
    isPinned = isPinned,
    customSystemPrompt = customSystemPrompt,
    modeInjectionIds = modeInjectionIds.map { it.toString() },
    lorebookIds = lorebookIds.map { it.toString() },
    diceIds = diceIds.map { it.toString() },
    workspaceCwd = workspaceCwd,
    workspaceCwdScoped = workspaceCwdScoped,
    folderId = folderId?.toString(),
    characterId = characterId?.toString(),
    agyRevisionActive = cliSession?.agentId == CliAgent.AGY && cliSession.agyRevision != null,
    cliSession = cliSession?.let { cli ->
        // Older clients use the presence and changes of the session ID for display and cache invalidation.
        ConversationCliSession(
            agentId = cli.agentId,
            acpSessionId = cli.acpSessionId?.takeIf { it.isNotBlank() }?.let { CliPrompts.hash("$id/$it") },
            permissionMode = cli.permissionMode,
            modelId = cli.modelId,
            modeId = cli.modeId,
            configValues = cli.configValues,
            historyFingerprint = cli.historyFingerprint?.let { CliPrompts.hash("$id/$it") },
            agyFragmentCopies = emptyMap(),
            needsHistorySeed = cli.needsHistorySeed,
            lastActiveAtMillis = cli.lastActiveAtMillis,
            profileMode = cli.profileMode,
            workspaceAgentName = cli.workspaceAgentName,
            replaceWorkspaceAgentBody = cli.replaceWorkspaceAgentBody,
            usesSharedWorkspace = cli.usesSharedWorkspace,
            freehandWorkspaceId = cli.freehandWorkspaceId?.takeIf { it.isNotBlank() }?.let { CliPrompts.hash("$id/$it") },
        )
    },
    compression = compression,
    createAt = createAt.toEpochMilli(),
    updateAt = updateAt.toEpochMilli(),
    isGenerating = isGenerating,
    queueSize = queueSize,
    queuePaused = queuePaused,
    attachedSend = attachedSend,
    workspaceTarget = workspaceTarget,
    historyStatus = historyStatus,
)

fun me.rerere.rikkihub.service.AttachedSendState.toDto() = AttachedSendDto(
    messageId = messageId.toString(),
    operationId = operationId.toString(),
    canContinueDirectly = canContinueDirectly,
    canContinueWithConfirm = canContinueWithConfirm,
    targetChanged = targetChanged,
    reason = reason,
    runId = runId.toString(),
    workspace = workspace,
    holdReason = holdReason,
)

fun MessageNode.toDto(forkPrefix: String? = null) = MessageNodeDto(
    forkPrefix = forkPrefix,
    id = id.toString(),
    messages = messages.map { it.toDto() },
    selectIndex = selectIndex,
    isFavorite = isFavorite,
)

fun me.rerere.rikkihub.service.QueuedMessage.toDto() = QueuedMessageDto(
    id = id.toString(),
    operationId = operation.toString(),
    parts = sanitizeToolPartsForWeb(parts),
    answer = answer,
    isEditing = isEditing,
    runId = queueRunId.toString(),
    workspace = workspace,
    holdReason = holdReason,
)

fun me.rerere.rikkihub.service.MessageQueueState.toDto(
    wait: ConversationWaitDto? = null,
    updatedRunId: String? = null,
) = MessageQueueDto(
    wait = wait,
    messages = messages.map { it.toDto() },
    paused = paused,
    updatedRunId = updatedRunId,
)

private val publicResultFields = setOf(
    "v", "receiptId", "kind", "preview", "version", "firstLine", "lastLine", "verified",
    "complete", "bytes", "total", "nextOffset", "unit",
)

internal fun sanitizeToolPartsForWeb(parts: List<UIMessagePart>): List<UIMessagePart> {
    var changed = false
    val mapped = parts.map { part ->
        if (part is UIMessagePart.Text && part.metadata?.containsKey("tool_result") == true) {
            changed = true
            return@map part.copy(metadata = (part.metadata.orEmpty() - "tool_result").takeIf { it.isNotEmpty() }?.let(::JsonObject))
        }
        if (part !is UIMessagePart.Tool) return@map part
        val output = sanitizeToolPartsForWeb(part.output)
        val meta = part.metadata
        val filtered = meta?.toMutableMap()?.apply {
            remove("codemode_store_writes")
            remove("codemode_approval_grant")
            remove("freehand_execution_id")
            (get("agy_approval") as? JsonObject)?.let { review ->
                put("agy_approval", JsonObject(review - "target" - "tool_result"))
            }
            (get("acp") as? JsonObject)?.let { acp ->
                put("acp", JsonObject(acp - "sessionId" - "commandChannel" - "commandOrigin" - "freehandWorkspaceId"))
            }
            if ("tool_result" in this) {
                val result = remove("tool_result") as? JsonObject
                if (result != null) put("tool_result", JsonObject(result.filter { (key, value) ->
                    key in publicResultFields && value is JsonPrimitive
                }))
            }
        }?.takeIf { it.isNotEmpty() }?.let(::JsonObject)
        if (output === part.output && filtered == meta) return@map part
        changed = true
        part.copy(output = output, metadata = filtered)
    }
    return if (changed) mapped else parts
}

internal fun UIMessage.CliInput.clipStamp(anchorId: Uuid, index: Int): String =
    CliPrompts.hash("$anchorId/$index/" + JsonInstant.encodeToString(UIMessage.CliInput.serializer(), this))

internal fun UIMessage.CliInput.deliverySource(): UIMessage.CliInput? =
    if (messageId == null || part == null || sha256.isBlank()) null
    else copy(attempt = "", step = null, call = "", path = path.drop(1), retainedBytes = null)

private fun UIMessage.CliInput.toWebDto(anchorId: Uuid, index: Int): CliInputDto {
    val safeTotal = totalBytes.coerceAtLeast(0L)
    val safeRetained = retainedBytes?.takeIf { it >= 0L && kind != "reference" }
    val status = when {
        kind == "reference" -> "reference"
        safeRetained == null -> "unknown"
        safeTotal == 0L -> "full"
        safeRetained == 0L -> "missing"
        safeRetained < safeTotal -> "partial"
        else -> "full"
    }
    return CliInputDto(
        messageId = messageId?.toString(),
        part = part,
        kind = kind,
        status = status,
        retainedBytes = safeRetained,
        totalBytes = safeTotal,
        role = role?.takeIf { it in setOf("user", "assistant", "system", "tool") },
        call = call.takeIf { it in setOf("initial", "continuation") } ?: "initial",
        scope = scope?.takeIf { it in setOf("current", "material", "history", "auxiliary") },
        clipStamp = if (messageId != null && status in setOf("partial", "missing") &&
            kind in setOf("text", "history", "document", "request") && (field == null || field == "text")
        ) clipStamp(anchorId, index) else null,
        sourceKey = deliverySource()?.let {
            CliPrompts.hash("$anchorId/" + JsonInstant.encodeToString(UIMessage.CliInput.serializer(), it))
        },
    )
}

fun UIMessage.toDto(): MessageDto {
    val redactCodex = hasCodexData
    return MessageDto(
        id = id.toString(),
        role = role.name,
        parts = sanitizeToolPartsForWeb(parts).let { sanitized ->
            if (!redactCodex) sanitized else sanitized.map { part ->
                when (part) {
                    is UIMessagePart.Reasoning -> part.copy(metadata = null)
                    is UIMessagePart.ServerTool -> part.copy(metadata = null)
                    else -> part
                }
            }
        },
        annotations = annotations,
        createdAt = createdAt.toString(),
        finishedAt = finishedAt?.toString(),
        modelId = modelId?.toString(),
        modelSnapshot = modelSnapshot,
        contextLength = contextLength,
        usage = usage.takeUnless { redactCodex },
        usageComplete = usageComplete.takeUnless { redactCodex },
        stopReason = stopReason,
        generationTimeMs = generationTimeMs,
        lastUsage = lastUsage.takeUnless { redactCodex },
        stepCount = stepCount,
        translation = translation,
        title = title,
        isContextCheckpoint = isContextCheckpoint,
        checkpointMeta = checkpointMeta,
        charts = WebChartProjection.chartsOf(this),
        companionRevision = me.rerere.rikkihub.data.board.CompanionRevision.of(this),
        hasCodexDetails = codex != null,
        cliHistoryStatus = cliHistoryStatus,
        cliInput = cliInput.mapIndexed { index, item -> item.toWebDto(id, index) },
        cliNotices = UIMessage.CliNotice.merge(emptyList(), cliNotices).mapNotNull {
            when (it.kind) {
                "compacted", "history_summary", "current_summary", "budget_error", "no_answer_request" ->
                    CliNoticeDto(it.kind, if (it.prompt == 0) "initial" else "continuation")
                else -> null
            }
        },
        editableTextSlots = agyEditableTextSlots(),
        stoppedBodySlots = stopped?.bodySlots,
        isSynthetic = isSynthetic,
        literalInput = literalInput,
    )
}

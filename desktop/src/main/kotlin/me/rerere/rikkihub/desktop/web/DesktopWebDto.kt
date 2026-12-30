package me.rerere.rikkihub.desktop.web

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ImageFacts
import me.rerere.ai.util.ImageSend
import me.rerere.rikkihub.desktop.storage.DesktopConversation
import me.rerere.rikkihub.desktop.storage.DesktopConversationSummary
import me.rerere.rikkihub.desktop.storage.DesktopFolder
import me.rerere.rikkihub.desktop.storage.DesktopMessageNode
import me.rerere.rikkihub.desktop.storage.DesktopUploadedImageInfo
import me.rerere.rikkihub.desktop.storage.DraftDelete
import me.rerere.rikkihub.desktop.storage.DraftUpsert
import me.rerere.rikkihub.web.BadRequestException
import kotlin.uuid.Uuid

val DesktopWebJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun String?.toDesktopUuid(name: String = "id"): Uuid {
    if (this == null) throw BadRequestException("Missing $name")
    return runCatching { Uuid.parse(this) }.getOrNull()
        ?: throw BadRequestException("Invalid $name")
}

// ========== Conversation / Message Request DTOs ==========

@Serializable
data class DesktopSendMessageRequest(
    val parts: List<UIMessagePart>,
    val folderId: String? = null,
    val answer: Boolean = true,
    val webOperation: String? = null,
    val messageId: String? = null,
    val initialTitle: String? = null,
    val expectedAssistantId: String? = null,
    val expectedBranch: String? = null,
)

@Serializable
data class DesktopEditMessageRequest(
    val parts: List<UIMessagePart>,
    val expectedBranch: String? = null,
    val expectedNodeId: String? = null,
    val expectedCurrentId: String? = null,
    val expectedReplyEpoch: Long? = null,
    val expectedPathStamp: String? = null,
)

@Serializable
data class DesktopRegenerateRequest(
    val messageId: String,
    val operationId: String? = null,
    val includeOnce: Boolean = false,
    val unanswered: Boolean = false,
    val expectedReplyEpoch: Long? = null,
    val expectedPathStamp: String? = null,
)

@Serializable
data class DesktopHistoryRefDto(
    val nodeId: String,
    val messageId: String,
)

@Serializable
data class DesktopSelectMessageNodeRequest(
    val selectIndex: Int,
    val expectedCurrentId: String? = null,
    val expectedTargetId: String? = null,
    val expectedReplyEpoch: Long? = null,
    val expectedPathStamp: String? = null,
    val locate: DesktopHistoryRefDto? = null,
)

@Serializable
data class DesktopMoveConversationRequest(
    val assistantId: String,
)

@Serializable
data class DesktopUpdateConversationTitleRequest(
    val title: String,
)

@Serializable
data class DesktopMoveConversationToFolderRequest(
    val folderId: String? = null,
)

@Serializable
data class DesktopCreateFolderRequest(
    val name: String,
)

@Serializable
data class DesktopRenameFolderRequest(
    val name: String,
)

// ========== Settings / Provider / Assistant Request DTOs ==========

@Serializable
data class DesktopUpdateAssistantRequest(
    val assistantId: String,
)

@Serializable
data class DesktopUpdateAssistantModelRequest(
    val assistantId: String,
    val modelId: String,
)

@Serializable
data class DesktopUpdateAssistantReasoningLevelRequest(
    val assistantId: String,
    val reasoningLevel: ReasoningLevel,
)

@Serializable
data class DesktopUpdateFavoriteModelsRequest(
    val modelIds: List<String>,
)

@Serializable
data class DesktopUpdateBuiltInToolRequest(
    val modelId: String,
    val tool: String,
    val enabled: Boolean,
)

@Serializable
data class DesktopCreateAssistantRequest(
    val name: String? = null,
)

@Serializable
data class DesktopAssistantTagRequest(
    val name: String? = null,
)

@Serializable
data class DesktopCreateProviderRequest(
    val type: String,
    val name: String? = null,
)

@Serializable
data class DesktopReorderIdsRequest(
    val ids: List<String>,
)

@Serializable
data class DesktopProviderEnablementDto(
    val enabled: Boolean,
)

@Serializable
data class DesktopResetCredentialsRequest(
    val credentialId: String? = null,
)

@Serializable
data class DesktopTestCredentialRequest(
    val type: String,
    val credentialId: String? = null,
    val key: String? = null,
    val projectId: String? = null,
    val serviceAccountEmail: String? = null,
    val privateKey: String? = null,
    val location: String? = null,
    val expectedTarget: JsonObject? = null,
)

@Serializable
data class DesktopCliSlotResetRequest(
    val slot: String,
    val id: String? = null,
)

@Serializable
data class DesktopProbeModelsRequest(
    val type: String,
    val baseUrl: String,
    val apiKey: String = "",
    val customHeaders: List<CustomHeader> = emptyList(),
)

@Serializable
data class DesktopProbedModelDto(
    val modelId: String,
    val displayName: String,
)

@Serializable
data class DesktopProbeModelsResponse(
    val models: List<DesktopProbedModelDto> = emptyList(),
    val error: String? = null,
)

@Serializable
data class DesktopOnboardingRequestDto(
    val type: String,
    val name: String = "",
    val baseUrl: String,
    val apiKey: String = "",
    val modelId: String,
    val displayName: String? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
)

@Serializable
data class DesktopDraftBatchRequestDto(
    val upserts: List<DraftUpsert> = emptyList(),
    val deletes: List<DraftDelete> = emptyList(),
)

@Serializable
data class DesktopStorageLeaseRenewRequest(
    val urls: List<String> = emptyList(),
    val owner: String? = null,
)

@Serializable
data class DesktopStorageLeaseRenewResponse(
    val renewed: Int,
    val rejected: List<String>,
    val leaseTtlMillis: Long,
)

// ========== Response DTOs ==========

@Serializable
data class DesktopConversationListDto(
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
    val isGenerating: Boolean = false,
)

@Serializable
data class DesktopFolderDto(
    val id: String,
    val assistantId: String,
    val name: String,
    val sortIndex: Int,
    val createAt: Long,
)

@Serializable
data class DesktopPagedResultDto<T>(
    val items: List<T>,
    val nextOffset: Int? = null,
    val hasMore: Boolean = nextOffset != null,
)

@Serializable
data class DesktopUploadedFileDto(
    val id: Long,
    val url: String,
    val fileName: String,
    val mime: String,
    val size: Long,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val image: DesktopUploadedImageDto? = null,
)

@Serializable
data class DesktopUploadedImageDto(
    val send: ImageSend?,
    val original: ImageSend,
    val compressed: ImageSend,
    val before: Facts?,
    val after: Facts?,
) {
    @Serializable
    data class Facts(val width: Int, val height: Int, val bytes: Long)
}

@Serializable
data class DesktopUploadFilesResponseDto(
    val files: List<DesktopUploadedFileDto>,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val rejected: List<Rejected> = emptyList(),
) {
    @Serializable
    data class Rejected(val fileName: String, val reason: String)
}

@Serializable
data class DesktopWorkspaceTargetDto(
    val assistantId: String,
    val workspaceId: String? = null,
    val bindingId: String = "",
    val workspaceCwd: String? = null,
    val workspaceCwdScoped: Boolean = true,
    val generation: Long = 0,
    val branch: String = "",
    val cliAgentId: String = "",
    val freehand: Boolean = false,
    val extraWorkspaceIds: List<String> = emptyList(),
    val locked: Boolean = false,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val corrupted: Boolean = false,
)

@Serializable
data class DesktopConversationDto(
    val id: String,
    val assistantId: String,
    val title: String,
    val messages: List<DesktopMessageNodeDto>,
    val chatSuggestions: List<String> = emptyList(),
    val isPinned: Boolean,
    val customSystemPrompt: String? = null,
    val modeInjectionIds: List<String> = emptyList(),
    val lorebookIds: List<String> = emptyList(),
    val diceIds: List<String> = emptyList(),
    val workspaceCwd: String? = null,
    val workspaceCwdScoped: Boolean = true,
    val folderId: String? = null,
    val characterId: String? = null,
    val agyRevisionActive: Boolean = false,
    val createAt: Long,
    val updateAt: Long,
    val isGenerating: Boolean = false,
    val queueSize: Int = 0,
    val queuePaused: Boolean = false,
    val replyMessageId: String? = null,
    val generation: Long = 0,
    val linkedTavernSources: List<String> = emptyList(),
    val workspaceTarget: DesktopWorkspaceTargetDto? = null,
    val replyEpoch: Long = 0,
    val replyPathKey: String = "",
    val pathStamp: String? = null,
    val canRetryFork: Boolean = false,
)

@Serializable
data class DesktopMessageNodeDto(
    val id: String,
    val messages: List<DesktopMessageDto>,
    val selectIndex: Int,
    val isFavorite: Boolean = false,
    val forkPrefix: String? = null,
)

@Serializable
data class DesktopMessageLocationDto(
    val visible: Boolean,
    val node: DesktopMessageNodeDto,
    val path: List<DesktopHistoryRefDto>,
    val replyEpoch: Long,
    val pathStamp: String,
)

@Serializable
data class DesktopMessageQueueDto(
    val messages: List<JsonElement> = emptyList(),
    val paused: Boolean = false,
)

@Serializable
data class DesktopMessageDto(
    val id: String,
    val role: String,
    val parts: List<UIMessagePart>,
    val annotations: List<UIMessageAnnotation> = emptyList(),
    val createdAt: String,
    val finishedAt: String? = null,
    val modelId: String? = null,
    val modelSnapshot: ModelSnapshot? = null,
    val contextLength: Int? = null,
    val usage: TokenUsage? = null,
    val usageComplete: Boolean? = null,
    val stopReason: MessageStopReason? = null,
    val generationTimeMs: Long? = null,
    val lastUsage: TokenUsage? = null,
    val stepCount: Int? = null,
    val translation: String? = null,
    val title: String? = null,
    val isContextCheckpoint: Boolean = false,
    val checkpointMeta: ContextCheckpointMetadata? = null,
    val hasCodexDetails: Boolean = false,
    val isSynthetic: Boolean = false,
    val literalInput: Boolean = false,
)

@Serializable
data class DesktopRemoteModelsResponse(
    val models: List<Model> = emptyList(),
    val error: String? = null,
)

@Serializable
data class DesktopModelCapabilitiesResponse(
    val inputModalities: List<Modality>,
    val outputModalities: List<Modality>,
    val abilities: List<ModelAbility>,
    val contextLength: Int?,
    val referencePrice: ModelPricing? = null,
    val recognized: Boolean = false,
)

@Serializable
data class DesktopCredentialRuntimeStatusDto(
    val credentialId: String,
    val status: String,
    val cooldownUntil: Long,
    val remainingMillis: Long,
    val consecutiveRateLimits: Int,
    val lastStatusCode: Int? = null,
    val lastErrorSummary: String? = null,
    val modelCooldowns: Map<String, Long> = emptyMap(),
)

@Serializable
data class DesktopCredentialStatusResponse(
    val statuses: Map<String, DesktopCredentialRuntimeStatusDto>,
)

@Serializable
data class DesktopTestCredentialResponse(
    val ok: Boolean,
    val modelCount: Int? = null,
    val error: String? = null,
)

// ========== SSE Event DTOs ==========

@Serializable
data class DesktopConversationSnapshotEvent(
    val type: String = "snapshot",
    val seq: Long,
    val conversation: DesktopConversationDto,
    val serverTime: Long = System.currentTimeMillis(),
)

@Serializable
data class DesktopConversationNodeUpdateEvent(
    val type: String = "node_update",
    val seq: Long,
    val conversationId: String,
    val nodeId: String,
    val nodeIndex: Int,
    val node: DesktopMessageNodeDto,
    val updateAt: Long,
    val isGenerating: Boolean,
    val serverTime: Long = System.currentTimeMillis(),
    val replyMessageId: String? = null,
    val replyEpoch: Long = 0,
    val replyPathKey: String = "",
    val pathStamp: String? = null,
)

@Serializable
data class DesktopConversationQueueEvent(
    val type: String = "queue_update",
    val conversationId: String,
    val queue: DesktopMessageQueueDto = DesktopMessageQueueDto(),
    val serverTime: Long = System.currentTimeMillis(),
)

@Serializable
data class DesktopErrorEvent(
    val type: String = "error",
    val message: String,
    val solution: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val errorCode: String? = null,
)

@Serializable
data class DesktopConversationErrorDto(
    val id: String,
    val message: String,
    val title: String? = null,
    val solution: String? = null,
    val timestamp: Long,
    val affectsReply: Boolean = true,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val errorCode: String? = null,
)

@Serializable
data class DesktopConversationErrorsEvent(
    val type: String = "errors",
    val conversationId: String,
    val errors: List<DesktopConversationErrorDto>,
)

@Serializable
data class DesktopConversationListInvalidateEvent(
    val type: String = "invalidate",
    val assistantId: String,
    val timestamp: Long,
)

@Serializable
data class DesktopFolderListEvent(
    val assistantId: String,
    val folders: List<DesktopFolderDto>,
)

// ========== Conversions ==========

fun DesktopConversationSummary.toListDto(isGenerating: Boolean = false): DesktopConversationListDto =
    DesktopConversationListDto(
        id = id.toString(),
        generation = generation,
        revision = revision,
        assistantId = assistantId.toString(),
        title = title,
        isPinned = isPinned,
        folderId = folderId?.toString(),
        createAt = createAt,
        updateAt = updateAt,
        isGenerating = isGenerating,
    )

fun DesktopFolder.toDto(): DesktopFolderDto = DesktopFolderDto(
    id = id.toString(),
    assistantId = assistantId.toString(),
    name = name,
    sortIndex = sortIndex,
    createAt = createAt,
)

fun DesktopUploadedImageInfo.toDto(): DesktopUploadedImageDto = DesktopUploadedImageDto(
    send = send,
    original = original,
    compressed = compressed,
    before = before?.toDto(),
    after = after?.toDto(),
)

private fun ImageFacts.toDto(): DesktopUploadedImageDto.Facts =
    DesktopUploadedImageDto.Facts(width = width, height = height, bytes = bytes)

fun DesktopConversation.toDto(
    fileUrlMapper: DesktopFileUrlMapper,
    isGenerating: Boolean = false,
    replyMessageId: String? = null,
): DesktopConversationDto = DesktopConversationDto(
    id = id.toString(),
    assistantId = assistantId.toString(),
    title = title,
    messages = messageNodes.map { it.toDto(fileUrlMapper) },
    isPinned = isPinned,
    customSystemPrompt = customSystemPrompt.takeIf { it.isNotBlank() },
    folderId = folderId?.toString(),
    createAt = createAt,
    updateAt = updateAt,
    isGenerating = isGenerating,
    replyMessageId = replyMessageId?.takeIf { isGenerating },
    generation = generation,
    replyEpoch = replyEpoch,
    replyPathKey = replyPathKey,
    pathStamp = pathStamp,
)

fun DesktopMessageNode.toDto(fileUrlMapper: DesktopFileUrlMapper): DesktopMessageNodeDto =
    DesktopMessageNodeDto(
        id = id.toString(),
        messages = messages.map { it.toDto(fileUrlMapper) },
        selectIndex = selectIndex,
    )

fun UIMessage.toDto(fileUrlMapper: DesktopFileUrlMapper): DesktopMessageDto {
    val projectedParts = sanitizeToolPartsForDesktopWeb(fileUrlMapper.outboundParts(parts))
    return DesktopMessageDto(
        id = id.toString(),
        role = role.name,
        parts = projectedParts,
        annotations = annotations,
        createdAt = createdAt.toString(),
        finishedAt = finishedAt?.toString(),
        modelId = modelId?.toString(),
        modelSnapshot = modelSnapshot,
        contextLength = contextLength,
        usage = usage,
        usageComplete = usageComplete,
        stopReason = stopReason,
        generationTimeMs = generationTimeMs,
        lastUsage = lastUsage,
        stepCount = stepCount,
        translation = translation,
        title = title,
        isContextCheckpoint = isContextCheckpoint,
        checkpointMeta = checkpointMeta,
        hasCodexDetails = hasCodexData,
        isSynthetic = isSynthetic,
        literalInput = literalInput,
    )
}

private val publicToolResultFields = setOf(
    "v", "receiptId", "kind", "preview", "version", "firstLine", "lastLine", "verified",
    "complete", "bytes", "total", "nextOffset", "unit",
)

private fun sanitizeToolPartsForDesktopWeb(parts: List<UIMessagePart>): List<UIMessagePart> {
    var changed = false
    val mapped = parts.map { part ->
        if (part is UIMessagePart.Text && part.metadata?.containsKey("tool_result") == true) {
            changed = true
            return@map part.copy(
                metadata = (part.metadata.orEmpty() - "tool_result").takeIf { it.isNotEmpty() }?.let(::JsonObject),
            )
        }
        if (part !is UIMessagePart.Tool) return@map part
        val output = sanitizeToolPartsForDesktopWeb(part.output)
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
                if (result != null) {
                    put(
                        "tool_result",
                        JsonObject(result.filter { (key, value) -> key in publicToolResultFields && value is JsonPrimitive }),
                    )
                }
            }
        }?.takeIf { it.isNotEmpty() }?.let(::JsonObject)
        if (output === part.output && filtered == meta) return@map part
        changed = true
        part.copy(output = output, metadata = filtered)
    }
    return if (changed) mapped else parts
}

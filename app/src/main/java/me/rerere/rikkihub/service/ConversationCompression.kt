package me.rerere.rikkihub.service

import me.rerere.rikkihub.data.projects.isProjectPart
import me.rerere.rikkihub.data.projects.withoutProjectHistory

import kotlinx.serialization.json.Json
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.DEFAULT_MODEL_CONTEXT_LENGTH
import me.rerere.ai.provider.Model
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf
import me.rerere.ai.ui.limitContext
import me.rerere.rikkihub.data.ai.CarryOriginalsMode
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.CompressionTemplates
import me.rerere.rikkihub.data.ai.hasUnavailableOutcome
import me.rerere.rikkihub.data.ai.prompts.IN_TURN_CONTINUATION_INSTRUCTION
import me.rerere.rikkihub.data.ai.prompts.buildChunkFinalPrompt
import me.rerere.rikkihub.data.ai.prompts.buildChunkStagePrompt
import me.rerere.rikkihub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkihub.data.ai.prompts.builtInCompressStructure
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.lastContextTokens
import me.rerere.tavern.token.TokenCounter
import kotlin.math.ceil
import kotlin.uuid.Uuid

/**
 * 后台压缩会话历史：状态、参数与纯函数部分。执行与提交在 [ChatService.startCompression]。
 *
 * 压缩不删任何消息，只在切点插入一条带 `isContextCheckpoint` 标记的摘要；组装请求时从最后一个
 * 检查点开始取，删掉这条摘要就等于撤销压缩，再次压缩只处理上一个检查点之后的部分（除非选择从原文重压）。
 */
/** [AUTO]：用量达到触发比例、或回复超限后自动发起，不是用户手动。 */
enum class CompressOrigin { APP, WEB, AUTO }

/** [AWAITING_REVIEW]：摘要已生成、等用户看过后采用或丢弃（「先看再采用」），期间仍占着会话。 */
enum class CompressStatus { RUNNING, AWAITING_REVIEW, SUCCEEDED, FAILED, CANCELLED }

data class CompressState(
    val status: CompressStatus,
    val origin: CompressOrigin,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    /** [CompressStatus.AWAITING_REVIEW] 时待确认的摘要 */
    val reviewSummary: String? = null,
    /** 本次压缩累计发起的模型请求次数（含分段与超限缩容重试） */
    val requestCount: Int = 0,
    val completedChunks: Int = 0,
    val totalChunks: Int = 0,
    val chunked: Boolean = false,
    val fromOriginal: Boolean = false,
    /** 不走正常对话前缀（另选压缩模型 / 分段压缩 / 从原文重压）导致提示词缓存未命中 */
    val cacheBypassed: Boolean = false,
    /** 附带进检查点正文的用户原话条数 */
    val carriedCount: Int = 0,
    /** 本次压缩全部请求累计的模型用量 */
    val totalUsage: TokenUsage? = null,
    /** true = 摘要完成后写入新会话，原会话不动 */
    val createNewConversation: Boolean = false,
    /** [createNewConversation] 成功时新建会话的 id */
    val targetConversationId: Uuid? = null,
    val cliOperationId: String? = null,
    val cliNative: Boolean = false,
)

object CompressErrorCodes {
    const val CLI_APP_SUMMARY_REQUIRED = "CLI_APP_SUMMARY_REQUIRED"
    const val CLI_MULTIPLE_REQUESTS = "CLI_MULTIPLE_REQUESTS"
    const val CLI_UNCONFIRMED = "CLI_UNCONFIRMED"
    /** 上一个检查点之后没有新消息 */
    const val NOTHING_TO_COMPRESS = "NOTHING_TO_COMPRESS"
    /** 有新消息，但扣掉要保留的最近几条之后没有可压缩的 */
    const val NOT_ENOUGH_MESSAGES = "NOT_ENOUGH_MESSAGES"
    /** 要压缩的范围里还有没执行完的工具调用（没有结果的调用会让请求被拒） */
    const val PENDING_TOOLS = "PENDING_TOOLS"
    const val ALREADY_COMPRESSING = "ALREADY_COMPRESSING"
    const val CONVERSATION_CHANGED = "CONVERSATION_CHANGED"
    const val CONVERSATION_BUSY = "CONVERSATION_BUSY"
    /** 模型没写摘要而是发起了工具调用 */
    const val TOOL_CALL_RESPONSE = "TOOL_CALL_RESPONSE"
    const val TURN_NOT_COMPRESSIBLE = "TURN_NOT_COMPRESSIBLE"
    const val SUMMARY_TRUNCATED = "SUMMARY_TRUNCATED"
    const val SUMMARY_BLOCKED = "SUMMARY_BLOCKED"
    const val SUMMARY_INCOMPLETE = "SUMMARY_INCOMPLETE"
    /** 分段压缩所需或实际发起的请求次数超过上限 */
    const val REQUEST_LIMIT_EXCEEDED = "REQUEST_LIMIT_EXCEEDED"
    /** 单次压缩请求超过配置的超时 */
    const val REQUEST_TIMEOUT = "REQUEST_TIMEOUT"
    const val COMPRESS_FAILED = "COMPRESS_FAILED"
    /** Ordinary compression requests have no CLI control intent. */
    const val CLI_CONVERSATION = "CLI_CONVERSATION"
}

/** 「仅提醒」档位的提示：用量约占输入预算的 [percent]%（[exact] 同 [ContextUsage.exact]）。 */
data class CompressSuggestion(val percent: Int, val exact: Boolean)

/** Busy reason reported while a compression owns the conversation. */
const val BUSY_REASON_COMPRESSING = "COMPRESSING"

/** A compression that was refused or could not be committed; [code] is one of [CompressErrorCodes]. */
class CompressRejectedException(val code: String, message: String) : Exception(message)

/** 用户在对话框里修改单条「带上原话」副本的结果；只影响写入检查点正文的副本，原消息不动。 */
data class CarriedOriginalEdit(
    val userText: String? = null,
    val replyText: String? = null,
) {
    init {
        require((userText?.length ?: 0) <= MAX_EDIT_LENGTH && (replyText?.length ?: 0) <= MAX_EDIT_LENGTH) {
            "carried original edit must be at most $MAX_EDIT_LENGTH characters"
        }
    }

    companion object {
        const val MAX_EDIT_LENGTH = 32_000
    }
}

/** 选定将附带进检查点的一条用户原话（可选带当时回复）。 */
data class CarriedOriginalItem(
    val nodeId: Uuid,
    val userText: String,
    val replyText: String?,
    val tokens: Int,
    val edited: Boolean,
)

/** 原话带上的挑拣与容量评估结果，预估对话框和实际生成共用。 */
data class CarriedOriginalsPlan(
    val items: List<CarriedOriginalItem>,
    val totalTokens: Int,
    val excludedCount: Int,
    val skippedForBudget: Int,
    val overBudget: Boolean,
    val budgetTokens: Int?,
)

/**
 * 压缩参数。普通压缩固定用会话的聊天模型和结构化总结指令（与正常对话同一套请求组装，命中提示词缓存）；
 * 另选模型、分段压缩、从原文重新总结时不走正常对话前缀（不命中缓存）。
 */
data class CompressRequest(
    val additionalPrompt: String = "",
    val keepRecent: Int = 0,
    /** 摘要模板；null = 会话生效的模板（会话覆盖或全局默认） */
    val templateId: String? = null,
    /** 摘要生成后先停在 [CompressStatus.AWAITING_REVIEW]，等用户采用或丢弃 */
    val review: Boolean = false,
    /** 成功后从这条用户消息重新生成回复（回复因超限失败时的「压缩后重试」） */
    val retryMessageId: Uuid? = null,
    /** 跳过历史检查点，从第一条消息到切点的全部原文重新总结 */
    val fromOriginal: Boolean = false,
    /** null = 跟随全局设置 */
    val carryMode: CarryOriginalsMode? = null,
    val carryCount: Int? = null,
    val carryIncludeReplies: Boolean? = null,
    val carryExcludedNodeIds: Set<Uuid> = emptySet(),
    val carryEdits: Map<Uuid, CarriedOriginalEdit> = emptyMap(),
    /** true = 生成摘要后新建会话并带入摘要与保留消息，原会话保持不变 */
    val createNewConversation: Boolean = false,
    val inTurnContinuation: Boolean = false,
    val anchorUserMessageId: Uuid? = null,
    val continuationTaskNodeId: Uuid? = null,
    val continuationTaskText: String? = null,
    val requireTailAnchor: Boolean = false,
) {
    init {
        require(additionalPrompt.length <= MAX_ADDITIONAL_PROMPT) {
            "additionalPrompt must be at most $MAX_ADDITIONAL_PROMPT characters"
        }
        require(keepRecent in 0..MAX_KEEP_RECENT) {
            "keepRecent must be between 0 and $MAX_KEEP_RECENT"
        }
        if (carryCount != null) {
            require(carryCount in CompressionConfig.MIN_CARRY_COUNT..CompressionConfig.MAX_CARRY_COUNT) {
                "carryCount must be between ${CompressionConfig.MIN_CARRY_COUNT} and ${CompressionConfig.MAX_CARRY_COUNT}"
            }
        }
        require(carryExcludedNodeIds.size <= MAX_CARRY_EXCLUDED) {
            "carryExcludedNodeIds must have at most $MAX_CARRY_EXCLUDED entries"
        }
        require(carryEdits.size <= MAX_CARRY_EDITS) {
            "carryEdits must have at most $MAX_CARRY_EDITS entries"
        }
    }

    companion object {
        const val MAX_ADDITIONAL_PROMPT = 2_000
        const val MAX_KEEP_RECENT = 100_000
        const val MAX_CARRY_EXCLUDED = 500
        const val MAX_CARRY_EDITS = 200
    }
}

internal fun hasContextCheckpoint(nodes: List<MessageNode>): Boolean =
    nodes.any { it.currentMessage.isContextCheckpoint }

internal enum class OverflowRetryStage { HISTORY_BEFORE_TURN, IN_TURN_CONTINUATION }

internal sealed interface OverflowRetryPlan {
    data class Ready(
        val stage: OverflowRetryStage,
        val keepRecent: Int,
        val anchorUserMessageId: Uuid,
        val continuationTaskNodeId: Uuid? = null,
        val continuationTaskText: String? = null,
    ) : OverflowRetryPlan {
        fun toCompressRequest() = CompressRequest(
            keepRecent = keepRecent,
            retryMessageId = anchorUserMessageId,
            inTurnContinuation = stage == OverflowRetryStage.IN_TURN_CONTINUATION,
            anchorUserMessageId = anchorUserMessageId,
            continuationTaskNodeId = continuationTaskNodeId,
            continuationTaskText = continuationTaskText,
            requireTailAnchor = stage == OverflowRetryStage.IN_TURN_CONTINUATION,
        )
    }

    data class Rejected(val code: String) : OverflowRetryPlan
}

internal fun UIMessagePart.Tool.hasOverflowExecutionResult(allowLegacyResult: Boolean): Boolean =
    isExecuted && (startedAt != null || allowLegacyResult) &&
        (approvalState == ToolApprovalState.Auto || approvalState == ToolApprovalState.Approved) &&
        !hasUnavailableOutcome(Json)

internal fun UIMessage.hasUnfinishedOrStartedTools(): Boolean =
    getTools().any { !it.isExecuted && (it.isPending || it.canResumeExecution || it.startedAt != null) }

internal fun List<MessageNode>.hasUnfinishedOrStartedSuffixTools(): Boolean =
    any { node -> node.currentMessage.hasUnfinishedOrStartedTools() }

/**
 * Only pure text/reasoning (or empty) assistant replies qualify as safely deletable failed pure replies.
 * Any Tool (including Denied/Answered/unavailable/outcome_unknown), ServerTool, or media/attachment
 * part is preserved and never deleted as a failed pure reply.
 */
internal fun UIMessage.isDeletableFailedPureReply(): Boolean =
    role == MessageRole.ASSISTANT && parts.all { it is UIMessagePart.Text || it is UIMessagePart.Reasoning }

/**
 * Any assistant message containing a settled local Tool (Auto/Approved/Denied/Answered/unavailable/
 * outcome_unknown with output) or any ServerTool (IN_PROGRESS/COMPLETED/FAILED) must be preserved
 * on retry rather than regressed to RegenerateUser(U) or deleted as P.
 * Kept distinct from [hasOverflowExecutionResult], which governs in-turn compression eligibility.
 */
internal fun UIMessage.hasProtectedSettledToolOrServerRecord(): Boolean =
    role == MessageRole.ASSISTANT && !hasUnfinishedOrStartedTools() &&
        parts.any { (it is UIMessagePart.Tool && it.isExecuted) || it is UIMessagePart.ServerTool }

/**
 * Retention token estimate for next-request budget checks: matches [estimatedTokens] for regular
 * text/tool/image messages and adds only the ServerTool input/output delta absent from [estimatedTokens],
 * without double-counting shared text.
 */
internal fun UIMessage.estimatedRetentionTokens(): Long {
    val base = estimatedTokens().toLong()
    val serverToolDelta = parts.sumOf { part ->
        if (part is UIMessagePart.ServerTool) {
            (part.input?.toString()?.let(TokenCounter::count)?.toLong() ?: 0L) +
                (part.output?.toString()?.let(TokenCounter::count)?.toLong() ?: 0L)
        } else 0L
    }
    return base + serverToolDelta
}

internal fun inTurnCheckpointMinimumOverhead(): Int = maxOf(
    IN_TURN_CHECKPOINT_OVERHEAD,
    TokenCounter.count("\n\n" + IN_TURN_CONTINUATION_INSTRUCTION) + MESSAGE_OVERHEAD_TOKENS,
)

internal fun UIMessage.isMidTurnAfterToolExecution(): Boolean =
    role == MessageRole.ASSISTANT && !hasUnfinishedOrStartedTools() &&
        parts.asReversed().takeWhile { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }
            .any { it is UIMessagePart.Tool && it.hasOverflowExecutionResult(allowLegacyResult = true) }

internal fun ContextCheckpointMetadata.isInTurnContinuationCheckpoint(): Boolean =
    inTurnContinuation && kind in setOf(ContextCheckpointKind.OVERFLOW_RETRY, ContextCheckpointKind.AUTO)

internal fun ContextCheckpointMetadata?.inTurnAnchor(): Uuid? =
    this?.takeIf { it.isInTurnContinuationCheckpoint() }
        ?.anchorUserMessageId?.let { runCatching { Uuid.parse(it) }.getOrNull() }

internal fun UIMessage.isMatchingContinuationCheckpoint(anchorId: Uuid?): Boolean =
    activeCheckpoint &&
        !isClearContextCheckpoint &&
        checkpointMeta?.isInTurnContinuationCheckpoint() == true &&
        (anchorId == null || checkpointMeta.inTurnAnchor() == null || checkpointMeta.inTurnAnchor() == anchorId)

internal fun computeBranchPathStamp(nodes: List<MessageNode>): String =
    CliPrompts.hash(nodes.joinToString(";") { "${it.id}/${it.currentMessage.id}" })

internal data class OverflowRetryAnalysis(
    val plan: OverflowRetryPlan,
    val cutNodeId: Uuid? = null,
    val inputEndIndex: Int = -1,
    val effectiveInputEndIndex: Int = -1,
    val keptForNextRequestNodeIds: Set<Uuid> = emptySet(),
    val historicalScopeEndIndex: Int = -1,
)

internal data class RetryTurn(
    val anchorId: Uuid,
    val userIndex: Int?,
    val continuationIndex: Int?,
    val minBoundaryIndex: Int,
    val toolScanStart: Int,
)

/**
 * Resolves the active retry turn within `messages[0..upperInclusive]`, strictly bounded by the
 * latest `CLEAR` and active checkpoint. Manual checkpoints, normal `AUTO`/`OVERFLOW_RETRY`
 * checkpoints, and `CLEAR` never resurrect an earlier user prompt `U1`.
 */
internal fun resolveRetryTurn(messages: List<UIMessage>, upperInclusive: Int): RetryTurn? {
    if (messages.isEmpty() || upperInclusive < 0) return null
    val upper = upperInclusive.coerceAtMost(messages.lastIndex)
    val lastClearIndex = (upper downTo 0).firstOrNull { messages[it].isClearContextCheckpoint } ?: -1
    val activeCheckpointIndex = (upper downTo lastClearIndex + 1).firstOrNull { messages[it].activeCheckpoint } ?: -1
    val latestUserIndex = (upper downTo maxOf(lastClearIndex, activeCheckpointIndex) + 1).firstOrNull { i ->
        messages[i].let {
            it.role == MessageRole.USER &&
                !it.isContextCheckpoint &&
                !it.isNoticeOnly() &&
                !it.isCancelledUnsent &&
                !it.isSynthetic
        }
    } ?: -1
    if (latestUserIndex >= 0) {
        return RetryTurn(
            anchorId = messages[latestUserIndex].id,
            userIndex = latestUserIndex,
            continuationIndex = null,
            minBoundaryIndex = latestUserIndex + 1,
            toolScanStart = (latestUserIndex + 1).coerceAtMost(upper + 1),
        )
    }
    val activeCp = messages.getOrNull(activeCheckpointIndex)?.takeIf {
        !it.isClearContextCheckpoint && it.checkpointMeta?.isInTurnContinuationCheckpoint() == true
    } ?: return null
    val anchorId = activeCp.checkpointMeta.inTurnAnchor() ?: activeCp.id
    return RetryTurn(
        anchorId = anchorId,
        userIndex = null,
        continuationIndex = activeCheckpointIndex,
        minBoundaryIndex = activeCheckpointIndex,
        toolScanStart = (activeCheckpointIndex + 1).coerceAtMost(upper + 1),
    )
}

internal fun analyzeOverflowRetry(
    conversation: Conversation,
    failure: OverflowFailureContext?,
    chatBudget: Int?,
    forceInTurn: Boolean,
    budgetConversation: Conversation = conversation,
): OverflowRetryAnalysis {
    val nodes = conversation.messageNodes
    if (failure != null && !failure.matches(nodes)) {
        return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED))
    }
    if (nodes.isEmpty()) {
        return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.NOTHING_TO_COMPRESS))
    }
    val historicalCandidate = failure?.historicalCandidate
    if (historicalCandidate?.parkedNonSelected == true) {
        return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED))
    }
    val historical = failure?.isHistoricalRegenerate == true || historicalCandidate != null

    val historicalOrigEndIdx = if (historicalCandidate != null) {
        nodes.indexOfLast {
            it.id == historicalCandidate.originalRangeEndNodeId &&
                it.currentMessage.id == historicalCandidate.originalRangeEndMessageId
        }
    } else -1
    val historicalScopeEndIdx = if (historicalCandidate != null) {
        val endNodeId = historicalCandidate.effectiveSuffixEndNodeId ?: historicalCandidate.targetNodeId
        val endMsgId = historicalCandidate.effectiveSuffixEndMessageId ?: historicalCandidate.targetMessageId
        nodes.indexOfLast { it.id == endNodeId && it.currentMessage.id == endMsgId }
    } else -1
    if (historicalCandidate != null && (historicalOrigEndIdx < 0 || historicalScopeEndIdx <= historicalOrigEndIdx)) {
        return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED))
    }

    val inputEndIndex = when {
        historicalCandidate != null -> historicalScopeEndIdx
        failure?.inputEndNodeId != null && failure.inputEndMessageId != null -> {
            nodes.indexOfLast { it.id == failure.inputEndNodeId && it.currentMessage.id == failure.inputEndMessageId }
        }
        historical -> nodes.indexOfLast { it.id == failure!!.requestEndNodeId }
        else -> nodes.lastIndex
    }
    if (inputEndIndex < 0) {
        return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED))
    }
    if (!historical && inputEndIndex < nodes.lastIndex) {
        val trailing = nodes.last()
        if (inputEndIndex != nodes.lastIndex - 1 || trailing.role != MessageRole.ASSISTANT) {
            return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED))
        }
        if (failure?.continuedDraftId != null && trailing.currentMessage.id != failure.continuedDraftId) {
            return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED))
        }
        if (failure?.failedReplyId != null && trailing.currentMessage.id != failure.failedReplyId) {
            return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED))
        }
    }

    val checkpointSearchUpper = if (historicalCandidate != null) historicalOrigEndIdx else inputEndIndex
    val checkpointIndex = (checkpointSearchUpper downTo 0).firstOrNull { nodes[it].currentMessage.activeCheckpoint }
        ?: if (!historical) nodes.indexOfLast { it.currentMessage.activeCheckpoint } else -1
    var effectiveInputEndIndex = inputEndIndex
    while (effectiveInputEndIndex >= 0 && nodes[effectiveInputEndIndex].currentMessage.isNoticeOnly()) {
        effectiveInputEndIndex--
    }
    val userSearchUpper = if (historicalCandidate != null) historicalOrigEndIdx else inputEndIndex
    val lastUserIndex = (userSearchUpper downTo 0).firstOrNull { index ->
        nodes[index].currentMessage.let {
            it.role == MessageRole.USER && !it.isContextCheckpoint && !it.isNoticeOnly() && !it.isCancelledUnsent
        }
    } ?: -1

    val effectiveTailNode = nodes.getOrNull(effectiveInputEndIndex)
    val effectiveTailMsg = effectiveTailNode?.currentMessage
    val canInTurnCompress = !historical &&
        effectiveInputEndIndex > checkpointIndex &&
        effectiveTailMsg != null &&
        effectiveTailMsg.role == MessageRole.ASSISTANT &&
        !effectiveTailMsg.hasUnfinishedOrStartedTools() &&
        if (failure != null) {
            failure.midTurnAfterToolExecution &&
                effectiveTailMsg.getTools().any { it.hasOverflowExecutionResult(allowLegacyResult = true) }
        } else {
            effectiveTailMsg.isMidTurnAfterToolExecution()
        }

    val unavailable = OverflowRetryAnalysis(
        plan = OverflowRetryPlan.Rejected(CompressErrorCodes.TURN_NOT_COMPRESSIBLE),
        inputEndIndex = inputEndIndex,
        effectiveInputEndIndex = effectiveInputEndIndex,
        historicalScopeEndIndex = historicalScopeEndIdx,
    )

    val trailingNode = if (!historical && nodes.lastIndex == inputEndIndex + 1) nodes.last() else null
    val trailingExcludedFromNextRequest = trailingNode != null && (
        (failure?.failedReplyId == trailingNode.currentMessage.id &&
            trailingNode.currentMessage.isDeletableFailedPureReply()) ||
            (failure?.failedReplyId == null && failure?.continuedDraftId == trailingNode.currentMessage.id) ||
            (failure?.failedReplyId == null && failure?.inputEndNodeId != null)
        )
    val nextRequestEndIndex = when {
        historicalCandidate != null -> historicalScopeEndIdx
        historical -> inputEndIndex
        trailingNode != null && !trailingExcludedFromNextRequest -> nodes.lastIndex
        else -> inputEndIndex
    }

    if (lastUserIndex > checkpointIndex) {
        val task = nodes[lastUserIndex]
        if (failure != null && task.currentMessage.id != failure.anchorUserMessageId) {
            return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED))
        }
        var turnStart = lastUserIndex
        while (turnStart - 1 > checkpointIndex && nodes[turnStart - 1].currentMessage.isNoticeOnly()) {
            turnStart--
        }
        val turnExceedsBudget = !historical && canInTurnCompress && chatBudget != null && run {
            val turnNodeIds = nodes.subList(turnStart, nextRequestEndIndex + 1).mapTo(HashSet()) { it.id }
            val budgetUpper = budgetConversation.messageNodes.indexOfLast { it.id == nodes[nextRequestEndIndex].id }
                .takeIf { it >= 0 } ?: budgetConversation.messageNodes.lastIndex
            val fixed = budgetConversation.fixedContextTokensForRetention(budgetUpper)
            val turnTokens = budgetConversation.messageNodes
                .filter { it.id in turnNodeIds }
                .sumOf { it.currentMessage.estimatedRetentionTokens() }
            fixed + turnTokens > chatBudget.toLong()
        }
        if (turnStart > checkpointIndex + 1 && !forceInTurn && !turnExceedsBudget) {
            val suffixEnd = when {
                historicalCandidate != null -> (historicalScopeEndIdx + 1).coerceAtMost(nodes.size)
                !historical || (inputEndIndex == nodes.lastIndex - 1 && nodes.last().role == MessageRole.ASSISTANT) -> nodes.size
                else -> (inputEndIndex + 1).coerceAtMost(nodes.size)
            }
            if (nodes.subList(turnStart, suffixEnd).hasUnfinishedOrStartedSuffixTools()) {
                return OverflowRetryAnalysis(
                    plan = OverflowRetryPlan.Rejected(CompressErrorCodes.PENDING_TOOLS),
                    inputEndIndex = inputEndIndex,
                    effectiveInputEndIndex = effectiveInputEndIndex,
                    historicalScopeEndIndex = historicalScopeEndIdx,
                )
            }
            val keptIds = nodes.subList(turnStart, (nextRequestEndIndex + 1).coerceAtMost(nodes.size))
                .mapTo(HashSet()) { it.id }
            return OverflowRetryAnalysis(
                plan = OverflowRetryPlan.Ready(
                    OverflowRetryStage.HISTORY_BEFORE_TURN,
                    nodes.size - turnStart,
                    task.currentMessage.id,
                ),
                cutNodeId = nodes[turnStart - 1].id,
                inputEndIndex = inputEndIndex,
                effectiveInputEndIndex = effectiveInputEndIndex,
                keptForNextRequestNodeIds = keptIds,
                historicalScopeEndIndex = historicalScopeEndIdx,
            )
        }
        if (historical || !canInTurnCompress || effectiveTailNode == null) return unavailable
        if (nodes.subList(effectiveInputEndIndex + 1, nodes.size).hasUnfinishedOrStartedSuffixTools()) {
            return OverflowRetryAnalysis(
                plan = OverflowRetryPlan.Rejected(CompressErrorCodes.PENDING_TOOLS),
                inputEndIndex = inputEndIndex,
                effectiveInputEndIndex = effectiveInputEndIndex,
            )
        }
        val keepRecent = nodes.lastIndex - effectiveInputEndIndex
        val keptIds = if (nextRequestEndIndex > effectiveInputEndIndex) {
            nodes.subList(effectiveInputEndIndex + 1, (nextRequestEndIndex + 1).coerceAtMost(nodes.size))
                .mapTo(HashSet()) { it.id }
        } else emptySet()
        return OverflowRetryAnalysis(
            plan = OverflowRetryPlan.Ready(
                OverflowRetryStage.IN_TURN_CONTINUATION,
                keepRecent,
                task.currentMessage.id,
                task.id,
                task.currentMessage.toText(),
            ),
            cutNodeId = effectiveTailNode.id,
            inputEndIndex = inputEndIndex,
            effectiveInputEndIndex = effectiveInputEndIndex,
            keptForNextRequestNodeIds = keptIds,
        )
    }

    val checkpoint = nodes.getOrNull(checkpointIndex)?.currentMessage
        ?: return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.NOTHING_TO_COMPRESS))
    val meta = checkpoint.checkpointMeta
    if (historical || checkpoint.isClearContextCheckpoint || meta?.isInTurnContinuationCheckpoint() != true ||
        !canInTurnCompress || effectiveTailNode == null
    ) return unavailable

    val anchor = meta.inTurnAnchor() ?: checkpoint.id
    if (failure != null && failure.anchorUserMessageId != anchor) {
        return OverflowRetryAnalysis(OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED))
    }
    if (nodes.subList(effectiveInputEndIndex + 1, nodes.size).hasUnfinishedOrStartedSuffixTools()) {
        return OverflowRetryAnalysis(
            plan = OverflowRetryPlan.Rejected(CompressErrorCodes.PENDING_TOOLS),
            inputEndIndex = inputEndIndex,
            effectiveInputEndIndex = effectiveInputEndIndex,
        )
    }
    val clearIndex = (checkpointIndex downTo 0).firstOrNull { nodes[it].currentMessage.isClearContextCheckpoint } ?: -1
    val nonContCpIndex = (checkpointIndex - 1 downTo clearIndex + 1).firstOrNull { idx ->
        val m = nodes[idx].currentMessage
        m.activeCheckpoint && m.checkpointMeta?.isInTurnContinuationCheckpoint() != true
    } ?: -1
    val scanFrom = maxOf(clearIndex, nonContCpIndex) + 1
    val latestUserBeforeCp = (checkpointIndex - 1 downTo scanFrom).firstOrNull { idx ->
        nodes[idx].currentMessage.let {
            it.role == MessageRole.USER &&
                !it.isContextCheckpoint &&
                !it.isNoticeOnly() &&
                !it.isCancelledUnsent &&
                !it.isSynthetic
        }
    }
    val task = latestUserBeforeCp?.let { idx ->
        nodes[idx].takeIf { it.currentMessage.id == anchor }
    }
    val keepRecent = nodes.lastIndex - effectiveInputEndIndex
    val keptIds = if (nextRequestEndIndex > effectiveInputEndIndex) {
        nodes.subList(effectiveInputEndIndex + 1, (nextRequestEndIndex + 1).coerceAtMost(nodes.size))
            .mapTo(HashSet()) { it.id }
    } else emptySet()
    return OverflowRetryAnalysis(
        plan = OverflowRetryPlan.Ready(
            OverflowRetryStage.IN_TURN_CONTINUATION,
            keepRecent,
            anchor,
            task?.id,
            task?.currentMessage?.toText(),
        ),
        cutNodeId = effectiveTailNode.id,
        inputEndIndex = inputEndIndex,
        effectiveInputEndIndex = effectiveInputEndIndex,
        keptForNextRequestNodeIds = keptIds,
    )
}

internal fun planOverflowRetry(
    conversation: Conversation,
    failure: OverflowFailureContext?,
    chatBudget: Int?,
    forceInTurn: Boolean,
): OverflowRetryPlan = analyzeOverflowRetry(conversation, failure, chatBudget, forceInTurn).plan

/**
 * Evaluates actual runtime executability of an overflow compression plan (separating structural
 * eligibility in [analyzeOverflowRetry] from real-budget feasibility in [projectedConversation]).
 * Shared by failure-time button gating, manual compressAndRetry, automatic overflow scheduling,
 * and summarizeForCompression.
 */
internal fun evaluateExecutableOverflowRetry(
    rawConversation: Conversation,
    projectedConversation: Conversation,
    failure: OverflowFailureContext?,
    chatBudget: Int?,
    forceInTurn: Boolean,
): OverflowRetryAnalysis {
    val analysis = analyzeOverflowRetry(
        conversation = rawConversation,
        failure = failure,
        chatBudget = chatBudget,
        forceInTurn = forceInTurn,
        budgetConversation = projectedConversation,
    )
    val ready = analysis.plan as? OverflowRetryPlan.Ready ?: return analysis
    val cutNodeId = analysis.cutNodeId
        ?: return analysis.copy(plan = OverflowRetryPlan.Rejected(CompressErrorCodes.NOTHING_TO_COMPRESS))
    val projCutIdx = projectedConversation.messageNodes.indexOfFirst { it.id == cutNodeId }
    if (projCutIdx < 0) {
        return analysis.copy(plan = OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED))
    }
    if (ready.stage == OverflowRetryStage.IN_TURN_CONTINUATION) {
        val projCutMsg = projectedConversation.messageNodes[projCutIdx].currentMessage
        val validProjectedTool = projCutMsg.role == MessageRole.ASSISTANT &&
            !projCutMsg.hasUnfinishedOrStartedTools() &&
            projCutMsg.getTools().any { it.hasOverflowExecutionResult(allowLegacyResult = true) }
        if (!validProjectedTool) {
            return analysis.copy(plan = OverflowRetryPlan.Rejected(CompressErrorCodes.TURN_NOT_COMPRESSIBLE))
        }
        if (chatBudget != null) {
            val projKeptNodes = projectedConversation.messageNodes.drop(projCutIdx + 1)
                .filter { it.id in analysis.keptForNextRequestNodeIds }
            val keptTokens = projKeptNodes.sumOf { it.currentMessage.estimatedRetentionTokens() }
            val scopeEndNodeId = rawConversation.messageNodes.getOrNull(analysis.inputEndIndex)?.id
            val projScopeUpper = scopeEndNodeId?.let { id ->
                projectedConversation.messageNodes.indexOfLast { it.id == id }
            }?.takeIf { it >= 0 } ?: projectedConversation.messageNodes.lastIndex
            val fixedTokens = projectedConversation.fixedContextTokensForRetention(projScopeUpper)
            val remaining = chatBudget.toLong() - fixedTokens - keptTokens - inTurnCheckpointMinimumOverhead().toLong()
            if (remaining <= 0L) {
                return analysis.copy(plan = OverflowRetryPlan.Rejected(CompressErrorCodes.TURN_NOT_COMPRESSIBLE))
            }
        }
    }
    val projectedKeepRecent = projectedConversation.messageNodes.lastIndex - projCutIdx
    val range = compressionRange(
        projectedConversation.messageNodes,
        keepRecent = projectedKeepRecent,
        fromOriginal = false,
    ) ?: return analysis.copy(plan = OverflowRetryPlan.Rejected(CompressErrorCodes.NOTHING_TO_COMPRESS))
    if (range.hasUnfinishedToolCalls()) {
        return analysis.copy(plan = OverflowRetryPlan.Rejected(CompressErrorCodes.PENDING_TOOLS))
    }
    return analysis
}

internal data class RetrySnapshotExpectation(
    val anchorUserMessageId: Uuid?,
    val failedReplyId: Uuid? = null,
    val inputEndNodeId: Uuid? = null,
    val inputEndMessageId: Uuid? = null,
    val branchPathStamp: String? = null,
    val tailSelectedNodeId: Uuid? = null,
    val tailSelectedMessageId: Uuid? = null,
    val inputEndParts: List<UIMessagePart>? = null,
    val tailParts: List<UIMessagePart>? = null,
    val isHistoricalRegenerate: Boolean = false,
    val continuedDraftId: Uuid? = null,
    val historicalCandidate: HistoricalCandidateTarget? = null,
    val effectiveBoundaryNodeId: Uuid? = null,
    val effectiveBoundaryMessageId: Uuid? = null,
    val effectiveBoundaryParts: List<UIMessagePart>? = null,
    val knownStaleMismatch: Boolean = false,
)

internal sealed interface ContinuationRetryDecision {
    data class ContinueDirect(
        val anchorUserMessageId: Uuid,
        val expectedPathStamp: String,
        val expectedTailNodeId: Uuid,
        val expectedTailMessageId: Uuid,
        val expectedTailParts: List<UIMessagePart>,
        val expectedBoundaryNodeId: Uuid? = null,
        val expectedBoundaryMessageId: Uuid? = null,
        val expectedBoundaryParts: List<UIMessagePart>? = null,
    ) : ContinuationRetryDecision

    data class TrimFailedPureReplyAndContinue(
        val anchorUserMessageId: Uuid,
        val failedReplyNodeId: Uuid,
        val failedReplyMessageId: Uuid,
        val failedReplySelectIndex: Int,
        val expectedPathStamp: String,
        val expectedInputEndNodeId: Uuid,
        val expectedInputEndMessageId: Uuid,
        val expectedInputEndParts: List<UIMessagePart>,
        val expectedTailParts: List<UIMessagePart>,
        val expectedBoundaryNodeId: Uuid? = null,
        val expectedBoundaryMessageId: Uuid? = null,
        val expectedBoundaryParts: List<UIMessagePart>? = null,
    ) : ContinuationRetryDecision

    data class RegenerateContinuationTail(
        val anchorUserMessageId: Uuid,
        val tailNodeId: Uuid,
        val tailMessageId: Uuid,
        val expectedPathStamp: String,
        val expectedInputEndNodeId: Uuid,
        val expectedInputEndMessageId: Uuid,
        val expectedInputEndParts: List<UIMessagePart>,
        val expectedTailParts: List<UIMessagePart>,
        val expectedBoundaryNodeId: Uuid? = null,
        val expectedBoundaryMessageId: Uuid? = null,
        val expectedBoundaryParts: List<UIMessagePart>? = null,
        val continuedDraftId: Uuid? = null,
    ) : ContinuationRetryDecision

    data class ContinueHistoricalCandidate(
        val anchorUserMessageId: Uuid,
        val target: HistoricalCandidateTarget,
        val expectedPathStamp: String,
        val endNodeId: Uuid,
        val endMessageId: Uuid,
        val endParts: List<UIMessagePart>,
        val insertBeforeNodeId: Uuid?,
        val parkedNonSelected: Boolean,
    ) : ContinuationRetryDecision

    data class RegenerateUser(val anchorUserMessageId: Uuid) : ContinuationRetryDecision

    data class BlockedByTools(val reason: String) : ContinuationRetryDecision

    data object StaleBranchChanged : ContinuationRetryDecision
}

internal fun isValidContinuationBoundaryAt(
    messages: List<UIMessage>,
    index: Int,
    anchorId: Uuid?,
    minBoundaryIndex: Int,
): Boolean {
    if (messages.isEmpty() || minBoundaryIndex < 0) return false
    var cursor = index.coerceAtMost(messages.lastIndex)
    while (cursor >= minBoundaryIndex && cursor >= 0) {
        while (cursor >= 0 && messages[cursor].isNoticeOnly()) {
            cursor--
        }
        if (cursor < minBoundaryIndex || cursor < 0) return false
        val msg = messages[cursor]
        if (msg.isMatchingContinuationCheckpoint(anchorId)) return true
        if (msg.role != MessageRole.ASSISTANT) return false
        if (msg.hasUnfinishedOrStartedTools()) return false
        if (msg.hasProtectedSettledToolOrServerRecord()) return true
        if (msg.isDeletableFailedPureReply()) return false
        cursor--
    }
    return false
}

private fun boundaryNodeBeforeNotices(nodes: List<MessageNode>, fromIndex: Int): MessageNode? {
    var cursor = fromIndex.coerceAtMost(nodes.lastIndex)
    while (cursor >= 0 && nodes[cursor].currentMessage.isNoticeOnly()) {
        cursor--
    }
    return nodes.getOrNull(cursor)
}

internal fun resolveContinuationRetryAction(
    conversation: Conversation,
    expectation: RetrySnapshotExpectation,
    insertedCheckpointNodeId: Uuid? = null,
    insertedCheckpointMessageId: Uuid? = null,
): ContinuationRetryDecision {
    if (expectation.knownStaleMismatch) return ContinuationRetryDecision.StaleBranchChanged
    val nodes = conversation.messageNodes
    if (nodes.isEmpty()) return ContinuationRetryDecision.StaleBranchChanged

    val insertedCheckpointIdx = if (insertedCheckpointNodeId != null && insertedCheckpointMessageId != null) {
        nodes.indexOfFirst {
            it.id == insertedCheckpointNodeId && it.currentMessage.id == insertedCheckpointMessageId
        }.also { idx ->
            if (idx < 0) return ContinuationRetryDecision.StaleBranchChanged
        }
    } else {
        -1
    }
    val nodesWithoutInserted = if (insertedCheckpointIdx >= 0) {
        ArrayList<MessageNode>(nodes.size - 1).apply {
            for (i in nodes.indices) if (i != insertedCheckpointIdx) add(nodes[i])
        }
    } else {
        nodes
    }

    if (expectation.branchPathStamp != null &&
        computeBranchPathStamp(nodesWithoutInserted) != expectation.branchPathStamp
    ) {
        return ContinuationRetryDecision.StaleBranchChanged
    }
    if (expectation.tailSelectedNodeId != null && expectation.tailSelectedMessageId != null) {
        val tailNoInsert = nodesWithoutInserted.lastOrNull()
        if (tailNoInsert == null ||
            tailNoInsert.id != expectation.tailSelectedNodeId ||
            tailNoInsert.currentMessage.id != expectation.tailSelectedMessageId
        ) {
            return ContinuationRetryDecision.StaleBranchChanged
        }
    }
    if (expectation.effectiveBoundaryNodeId != null && expectation.effectiveBoundaryMessageId != null) {
        val boundaryNode = nodes.lastOrNull {
            it.id == expectation.effectiveBoundaryNodeId &&
                it.currentMessage.id == expectation.effectiveBoundaryMessageId
        } ?: return ContinuationRetryDecision.StaleBranchChanged
        if (expectation.effectiveBoundaryParts != null &&
            boundaryNode.currentMessage.parts != expectation.effectiveBoundaryParts
        ) {
            return ContinuationRetryDecision.StaleBranchChanged
        }
    }

    val messages = conversation.currentMessages
    val pathStampNow = conversation.replyPathStamp

    // 0) Historical regeneration candidate branch: prove ownership and handle before any RegenerateUser fallback.
    val histTarget = expectation.historicalCandidate
    if (histTarget != null) {
        val origEndIdx = nodes.indexOfLast {
            it.id == histTarget.originalRangeEndNodeId && it.currentMessage.id == histTarget.originalRangeEndMessageId
        }
        val targetNodeIdx = nodes.indexOfFirst { it.id == histTarget.targetNodeId }
        if (origEndIdx < 0 || targetNodeIdx <= origEndIdx) {
            return ContinuationRetryDecision.StaleBranchChanged
        }
        val targetNode = nodes[targetNodeIdx]
        val targetMsg = targetNode.messages.firstOrNull { it.id == histTarget.targetMessageId }
            ?: return ContinuationRetryDecision.StaleBranchChanged
        if (targetMsg.parts != histTarget.targetParts) {
            return ContinuationRetryDecision.StaleBranchChanged
        }
        val origTurn = resolveRetryTurn(messages, origEndIdx)
            ?: return ContinuationRetryDecision.StaleBranchChanged
        val resolvedAnchorId = expectation.anchorUserMessageId ?: origTurn.anchorId
        if (resolvedAnchorId != origTurn.anchorId) {
            return ContinuationRetryDecision.StaleBranchChanged
        }
        val canRegenerateHistoricalUser = origTurn.userIndex != null

        if (conversation.hasPendingApproval || targetMsg.hasUnfinishedOrStartedTools()) {
            return ContinuationRetryDecision.BlockedByTools("PENDING_OR_UNFINISHED_TOOLS")
        }
        val isSelected = targetNode.currentMessage.id == histTarget.targetMessageId
        if (!isSelected) {
            if (!histTarget.parkedNonSelected && histTarget.replyPlanOperation == null) {
                return ContinuationRetryDecision.StaleBranchChanged
            }
            if (histTarget.originalSelectedMessageId != null &&
                targetNode.currentMessage.id != histTarget.originalSelectedMessageId
            ) {
                return ContinuationRetryDecision.StaleBranchChanged
            }
            return if (targetMsg.hasProtectedSettledToolOrServerRecord() || !targetMsg.isDeletableFailedPureReply()) {
                ContinuationRetryDecision.ContinueHistoricalCandidate(
                    anchorUserMessageId = resolvedAnchorId,
                    target = histTarget.copy(parkedNonSelected = true),
                    expectedPathStamp = pathStampNow,
                    endNodeId = targetNode.id,
                    endMessageId = targetMsg.id,
                    endParts = targetMsg.parts,
                    insertBeforeNodeId = histTarget.nextBoundaryNodeId,
                    parkedNonSelected = true,
                )
            } else if (canRegenerateHistoricalUser) {
                ContinuationRetryDecision.RegenerateUser(resolvedAnchorId)
            } else {
                ContinuationRetryDecision.StaleBranchChanged
            }
        }

        val scopeEndIdx = if (histTarget.effectiveSuffixEndNodeId != null && histTarget.effectiveSuffixEndMessageId != null) {
            nodes.indexOfLast {
                it.id == histTarget.effectiveSuffixEndNodeId && it.currentMessage.id == histTarget.effectiveSuffixEndMessageId
            }
        } else {
            targetNodeIdx
        }
        if (scopeEndIdx < targetNodeIdx) return ContinuationRetryDecision.StaleBranchChanged
        for (i in (origEndIdx + 1)..scopeEndIdx) {
            val m = messages[i]
            if (m.isClearContextCheckpoint ||
                (m.activeCheckpoint && m.checkpointMeta?.isInTurnContinuationCheckpoint() != true) ||
                (m.role == MessageRole.USER && !m.isContextCheckpoint && !m.isNoticeOnly() && !m.isCancelledUnsent && !m.isSynthetic)
            ) {
                return ContinuationRetryDecision.StaleBranchChanged
            }
        }
        for (i in (targetNodeIdx + 1)..scopeEndIdx) {
            if (!nodes[i].currentMessage.isNoticeOnly()) return ContinuationRetryDecision.StaleBranchChanged
        }
        if (histTarget.protectedInput.isNotEmpty()) {
            var searchFrom = 0
            for (expected in histTarget.protectedInput) {
                val found = (searchFrom..scopeEndIdx).firstOrNull { idx ->
                    nodes[idx].id == expected.id &&
                        nodes[idx].currentMessage.id == expected.currentMessage.id &&
                        nodes[idx].currentMessage.parts == expected.currentMessage.parts
                } ?: return ContinuationRetryDecision.StaleBranchChanged
                searchFrom = found + 1
            }
        }
        val expectedNextIdx = if (histTarget.excludedReplyNode != null) {
            val excl = nodes.getOrNull(scopeEndIdx + 1) ?: return ContinuationRetryDecision.StaleBranchChanged
            if (!excl.matchesProtectedNode(histTarget.excludedReplyNode)) {
                return ContinuationRetryDecision.StaleBranchChanged
            }
            scopeEndIdx + 2
        } else {
            scopeEndIdx + 1
        }
        if (histTarget.nextBoundaryNodeId != null) {
            val nextNode = nodes.getOrNull(expectedNextIdx) ?: return ContinuationRetryDecision.StaleBranchChanged
            if (nextNode.id != histTarget.nextBoundaryNodeId) return ContinuationRetryDecision.StaleBranchChanged
            if (histTarget.nextBoundarySelectedMessageId != null &&
                nextNode.currentMessage.id != histTarget.nextBoundarySelectedMessageId
            ) {
                return ContinuationRetryDecision.StaleBranchChanged
            }
        } else if (expectedNextIdx <= nodes.lastIndex) {
            return ContinuationRetryDecision.StaleBranchChanged
        }
        if (nodes.subList(origEndIdx + 1, scopeEndIdx + 1).hasUnfinishedOrStartedSuffixTools()) {
            return ContinuationRetryDecision.BlockedByTools("UNFINISHED_TOOLS")
        }
        if (targetMsg.hasProtectedSettledToolOrServerRecord() ||
            !targetMsg.isDeletableFailedPureReply() ||
            histTarget.excludedReplyNode != null
        ) {
            val endNode = nodes[scopeEndIdx]
            return ContinuationRetryDecision.ContinueHistoricalCandidate(
                anchorUserMessageId = resolvedAnchorId,
                target = histTarget.copy(parkedNonSelected = false),
                expectedPathStamp = pathStampNow,
                endNodeId = endNode.id,
                endMessageId = endNode.currentMessage.id,
                endParts = endNode.currentMessage.parts,
                insertBeforeNodeId = histTarget.nextBoundaryNodeId,
                parkedNonSelected = false,
            )
        }
        return if (canRegenerateHistoricalUser) {
            ContinuationRetryDecision.RegenerateUser(resolvedAnchorId)
        } else {
            ContinuationRetryDecision.StaleBranchChanged
        }
    }

    val hasExplicitInputEnd = expectation.inputEndNodeId != null && expectation.inputEndMessageId != null
    val rawInputEndIndex = if (hasExplicitInputEnd) {
        nodes.indexOfLast {
            it.id == expectation.inputEndNodeId && it.currentMessage.id == expectation.inputEndMessageId
        }.also { idx ->
            if (idx < 0) return ContinuationRetryDecision.StaleBranchChanged
            if (expectation.inputEndParts != null && nodes[idx].currentMessage.parts != expectation.inputEndParts) {
                return ContinuationRetryDecision.StaleBranchChanged
            }
        }
    } else {
        -1
    }
    if (expectation.tailParts != null && nodesWithoutInserted.lastOrNull()?.currentMessage?.parts != expectation.tailParts) {
        return ContinuationRetryDecision.StaleBranchChanged
    }

    val turnUpperInclusive = if (hasExplicitInputEnd && expectation.isHistoricalRegenerate) {
        rawInputEndIndex
    } else {
        nodes.lastIndex
    }
    val retryTurn = resolveRetryTurn(messages, turnUpperInclusive)
        ?: return ContinuationRetryDecision.StaleBranchChanged
    val currentTurnAnchorId = retryTurn.anchorId
    val minBoundaryIndex = retryTurn.minBoundaryIndex
    val anchorId = expectation.anchorUserMessageId ?: currentTurnAnchorId
    if (anchorId != currentTurnAnchorId) {
        return ContinuationRetryDecision.StaleBranchChanged
    }
    val canRegenerateUser = retryTurn.userIndex != null

    val inputEndIndex = if (hasExplicitInputEnd &&
        insertedCheckpointIdx >= 0 &&
        rawInputEndIndex + 1 == insertedCheckpointIdx &&
        messages[insertedCheckpointIdx].isMatchingContinuationCheckpoint(anchorId)
    ) {
        insertedCheckpointIdx
    } else {
        rawInputEndIndex
    }

    if (conversation.hasPendingApproval) {
        return ContinuationRetryDecision.BlockedByTools("PENDING_APPROVAL")
    }
    val currentTurnNodes = nodes.subList(retryTurn.toolScanStart, (turnUpperInclusive + 1).coerceAtMost(nodes.size))
    if (currentTurnNodes.hasUnfinishedOrStartedSuffixTools()) {
        return ContinuationRetryDecision.BlockedByTools("UNFINISHED_TOOLS")
    }

    val tailNode = nodes.last()
    val tailMsg = tailNode.currentMessage

    if (hasExplicitInputEnd) {
        if (inputEndIndex == nodes.lastIndex) {
            return if (isValidContinuationBoundaryAt(messages, nodes.lastIndex, anchorId, minBoundaryIndex)) {
                val boundary = boundaryNodeBeforeNotices(nodes, nodes.lastIndex)
                ContinuationRetryDecision.ContinueDirect(
                    anchorUserMessageId = anchorId,
                    expectedPathStamp = pathStampNow,
                    expectedTailNodeId = tailNode.id,
                    expectedTailMessageId = tailMsg.id,
                    expectedTailParts = tailMsg.parts,
                    expectedBoundaryNodeId = boundary?.id,
                    expectedBoundaryMessageId = boundary?.currentMessage?.id,
                    expectedBoundaryParts = boundary?.currentMessage?.parts,
                )
            } else if (canRegenerateUser) {
                ContinuationRetryDecision.RegenerateUser(anchorId)
            } else {
                ContinuationRetryDecision.StaleBranchChanged
            }
        }
        if (inputEndIndex == nodes.lastIndex - 1 && tailNode.role == MessageRole.ASSISTANT) {
            val inputEndNode = nodes[inputEndIndex]
            val boundary = boundaryNodeBeforeNotices(nodes, inputEndIndex)
            // 1) Auto-continued draft D: keep D as preserved candidate, regenerate from original boundary.
            if (expectation.continuedDraftId != null) {
                if (expectation.continuedDraftId != tailMsg.id || expectation.failedReplyId != null) {
                    return ContinuationRetryDecision.StaleBranchChanged
                }
                return if (isValidContinuationBoundaryAt(messages, inputEndIndex, anchorId, minBoundaryIndex)) {
                    ContinuationRetryDecision.RegenerateContinuationTail(
                        anchorUserMessageId = anchorId,
                        tailNodeId = tailNode.id,
                        tailMessageId = tailMsg.id,
                        expectedPathStamp = pathStampNow,
                        expectedInputEndNodeId = inputEndNode.id,
                        expectedInputEndMessageId = inputEndNode.currentMessage.id,
                        expectedInputEndParts = inputEndNode.currentMessage.parts,
                        expectedTailParts = tailMsg.parts,
                        expectedBoundaryNodeId = boundary?.id,
                        expectedBoundaryMessageId = boundary?.currentMessage?.id,
                        expectedBoundaryParts = boundary?.currentMessage?.parts,
                        continuedDraftId = expectation.continuedDraftId,
                    )
                } else if (canRegenerateUser) {
                    ContinuationRetryDecision.RegenerateUser(anchorId)
                } else {
                    ContinuationRetryDecision.StaleBranchChanged
                }
            }
            // 2) This run produced new output in tailNode: check output ownership BEFORE asking if inputEnd had tools.
            if (expectation.failedReplyId == tailMsg.id) {
                if (!tailMsg.isDeletableFailedPureReply()) {
                    return ContinuationRetryDecision.ContinueDirect(
                        anchorUserMessageId = anchorId,
                        expectedPathStamp = pathStampNow,
                        expectedTailNodeId = tailNode.id,
                        expectedTailMessageId = tailMsg.id,
                        expectedTailParts = tailMsg.parts,
                        expectedBoundaryNodeId = tailNode.id,
                        expectedBoundaryMessageId = tailMsg.id,
                        expectedBoundaryParts = tailMsg.parts,
                    )
                }
                return if (isValidContinuationBoundaryAt(messages, inputEndIndex, anchorId, minBoundaryIndex)) {
                    ContinuationRetryDecision.TrimFailedPureReplyAndContinue(
                        anchorUserMessageId = anchorId,
                        failedReplyNodeId = tailNode.id,
                        failedReplyMessageId = tailMsg.id,
                        failedReplySelectIndex = tailNode.selectIndex,
                        expectedPathStamp = pathStampNow,
                        expectedInputEndNodeId = inputEndNode.id,
                        expectedInputEndMessageId = inputEndNode.currentMessage.id,
                        expectedInputEndParts = inputEndNode.currentMessage.parts,
                        expectedTailParts = tailMsg.parts,
                        expectedBoundaryNodeId = boundary?.id,
                        expectedBoundaryMessageId = boundary?.currentMessage?.id,
                        expectedBoundaryParts = boundary?.currentMessage?.parts,
                    )
                } else if (canRegenerateUser) {
                    ContinuationRetryDecision.RegenerateUser(anchorId)
                } else {
                    ContinuationRetryDecision.StaleBranchChanged
                }
            }
            // 3) Excluded prior candidate V (failedReplyId == null): append sibling only when inputEnd is a valid boundary.
            if (expectation.failedReplyId == null) {
                return if (isValidContinuationBoundaryAt(messages, inputEndIndex, anchorId, minBoundaryIndex)) {
                    ContinuationRetryDecision.RegenerateContinuationTail(
                        anchorUserMessageId = anchorId,
                        tailNodeId = tailNode.id,
                        tailMessageId = tailMsg.id,
                        expectedPathStamp = pathStampNow,
                        expectedInputEndNodeId = inputEndNode.id,
                        expectedInputEndMessageId = inputEndNode.currentMessage.id,
                        expectedInputEndParts = inputEndNode.currentMessage.parts,
                        expectedTailParts = tailMsg.parts,
                        expectedBoundaryNodeId = boundary?.id,
                        expectedBoundaryMessageId = boundary?.currentMessage?.id,
                        expectedBoundaryParts = boundary?.currentMessage?.parts,
                    )
                } else if (canRegenerateUser) {
                    ContinuationRetryDecision.RegenerateUser(anchorId)
                } else {
                    ContinuationRetryDecision.StaleBranchChanged
                }
            }
            return ContinuationRetryDecision.StaleBranchChanged
        }
        return if (expectation.isHistoricalRegenerate && canRegenerateUser) {
            ContinuationRetryDecision.RegenerateUser(anchorId)
        } else {
            ContinuationRetryDecision.StaleBranchChanged
        }
    }

    // Legacy error fallback without explicit inputEnd / branchPathStamp
    if (tailMsg.isNoticeOnly() || tailMsg.isMatchingContinuationCheckpoint(anchorId)) {
        return if (isValidContinuationBoundaryAt(messages, nodes.lastIndex, anchorId, minBoundaryIndex)) {
            val boundary = boundaryNodeBeforeNotices(nodes, nodes.lastIndex)
            ContinuationRetryDecision.ContinueDirect(
                anchorUserMessageId = anchorId,
                expectedPathStamp = pathStampNow,
                expectedTailNodeId = tailNode.id,
                expectedTailMessageId = tailMsg.id,
                expectedTailParts = tailMsg.parts,
                expectedBoundaryNodeId = boundary?.id,
                expectedBoundaryMessageId = boundary?.currentMessage?.id,
                expectedBoundaryParts = boundary?.currentMessage?.parts,
            )
        } else if (canRegenerateUser) {
            ContinuationRetryDecision.RegenerateUser(anchorId)
        } else {
            ContinuationRetryDecision.StaleBranchChanged
        }
    }
    if (tailMsg.role == MessageRole.ASSISTANT) {
        if (tailMsg.hasProtectedSettledToolOrServerRecord()) {
            return ContinuationRetryDecision.ContinueDirect(
                anchorUserMessageId = anchorId,
                expectedPathStamp = pathStampNow,
                expectedTailNodeId = tailNode.id,
                expectedTailMessageId = tailMsg.id,
                expectedTailParts = tailMsg.parts,
                expectedBoundaryNodeId = tailNode.id,
                expectedBoundaryMessageId = tailMsg.id,
                expectedBoundaryParts = tailMsg.parts,
            )
        }
        if (nodes.lastIndex >= 1 && isValidContinuationBoundaryAt(messages, nodes.lastIndex - 1, anchorId, minBoundaryIndex)) {
            val prevNode = nodes[nodes.lastIndex - 1]
            val boundary = boundaryNodeBeforeNotices(nodes, nodes.lastIndex - 1)
            return when {
                expectation.failedReplyId == tailMsg.id -> {
                    if (tailMsg.isDeletableFailedPureReply()) {
                        ContinuationRetryDecision.TrimFailedPureReplyAndContinue(
                            anchorUserMessageId = anchorId,
                            failedReplyNodeId = tailNode.id,
                            failedReplyMessageId = tailMsg.id,
                            failedReplySelectIndex = tailNode.selectIndex,
                            expectedPathStamp = pathStampNow,
                            expectedInputEndNodeId = prevNode.id,
                            expectedInputEndMessageId = prevNode.currentMessage.id,
                            expectedInputEndParts = prevNode.currentMessage.parts,
                            expectedTailParts = tailMsg.parts,
                            expectedBoundaryNodeId = boundary?.id,
                            expectedBoundaryMessageId = boundary?.currentMessage?.id,
                            expectedBoundaryParts = boundary?.currentMessage?.parts,
                        )
                    } else {
                        ContinuationRetryDecision.ContinueDirect(
                            anchorUserMessageId = anchorId,
                            expectedPathStamp = pathStampNow,
                            expectedTailNodeId = tailNode.id,
                            expectedTailMessageId = tailMsg.id,
                            expectedTailParts = tailMsg.parts,
                            expectedBoundaryNodeId = tailNode.id,
                            expectedBoundaryMessageId = tailMsg.id,
                            expectedBoundaryParts = tailMsg.parts,
                        )
                    }
                }
                expectation.failedReplyId == null -> {
                    if (!tailMsg.isDeletableFailedPureReply() && tailMsg.hasProtectedSettledToolOrServerRecord()) {
                        ContinuationRetryDecision.ContinueDirect(
                            anchorUserMessageId = anchorId,
                            expectedPathStamp = pathStampNow,
                            expectedTailNodeId = tailNode.id,
                            expectedTailMessageId = tailMsg.id,
                            expectedTailParts = tailMsg.parts,
                            expectedBoundaryNodeId = tailNode.id,
                            expectedBoundaryMessageId = tailMsg.id,
                            expectedBoundaryParts = tailMsg.parts,
                        )
                    } else {
                        ContinuationRetryDecision.RegenerateContinuationTail(
                            anchorUserMessageId = anchorId,
                            tailNodeId = tailNode.id,
                            tailMessageId = tailMsg.id,
                            expectedPathStamp = pathStampNow,
                            expectedInputEndNodeId = prevNode.id,
                            expectedInputEndMessageId = prevNode.currentMessage.id,
                            expectedInputEndParts = prevNode.currentMessage.parts,
                            expectedTailParts = tailMsg.parts,
                            expectedBoundaryNodeId = boundary?.id,
                            expectedBoundaryMessageId = boundary?.currentMessage?.id,
                            expectedBoundaryParts = boundary?.currentMessage?.parts,
                        )
                    }
                }
                else -> ContinuationRetryDecision.StaleBranchChanged
            }
        }
    }
    return if (canRegenerateUser) ContinuationRetryDecision.RegenerateUser(anchorId)
    else ContinuationRetryDecision.StaleBranchChanged
}

internal data class OverflowCommitBaseline(
    val expectedGeneration: Long,
    val expectedAssistantId: Uuid,
    val expectedReplyEpoch: Long,
    val expectedProjected: Conversation,
    val cutNodeId: Uuid,
    val expectedRawCutNode: MessageNode,
    val expectedRawSuffix: List<MessageNode>,
    val expectedProjectedSuffix: List<MessageNode>,
    val inspectSuffixForUnfinishedTools: Boolean,
    val inspectSuffixPrefixCount: Int? = null,
    val inspectSuffixScopeNodeIds: Set<Uuid>? = null,
    val keptForNextRequestNodeIds: Set<Uuid>? = null,
) {
    val hasProtectedSuffix: Boolean
        get() = expectedRawSuffix.isNotEmpty() || expectedProjectedSuffix.isNotEmpty()
}

internal fun MessageNode.matchesProtectedNode(expected: MessageNode): Boolean =
    id == expected.id &&
        selectIndex == expected.selectIndex &&
        messages.size == expected.messages.size &&
        messages.indices.all { i -> messages[i].id == expected.messages[i].id } &&
        currentMessage.id == expected.currentMessage.id &&
        currentMessage.parts == expected.currentMessage.parts

internal fun overflowCompressionCommitError(
    snapshot: Conversation,
    latestRaw: Conversation,
    latestProjected: Conversation,
    busyReason: String?,
    requireTailAnchor: Boolean,
    baseline: OverflowCommitBaseline,
): String? {
    if (busyReason != null) return CompressErrorCodes.CONVERSATION_BUSY
    if (latestRaw.generation != baseline.expectedGeneration ||
        latestRaw.assistantId != baseline.expectedAssistantId ||
        latestRaw.replyEpoch != baseline.expectedReplyEpoch
    ) {
        return CompressErrorCodes.CONVERSATION_CHANGED
    }
    val projectedError = if (baseline.hasProtectedSuffix) {
        compressionCommitError(
            snapshot = baseline.expectedProjected,
            current = latestProjected,
            busyReason = null,
            requireTailAnchor = true,
        )
    } else {
        compressionCommitError(
            snapshot = snapshot,
            current = latestProjected,
            busyReason = null,
            requireTailAnchor = requireTailAnchor,
        )
    }
    if (projectedError != null) return projectedError

    val projCutIdx = latestProjected.messageNodes.indexOfFirst { it.id == baseline.cutNodeId }
    if (projCutIdx < 0) return CompressErrorCodes.CONVERSATION_CHANGED
    val expectedProjCut = baseline.expectedProjected.messageNodes.firstOrNull { it.id == baseline.cutNodeId }
        ?: return CompressErrorCodes.CONVERSATION_CHANGED
    if (!latestProjected.messageNodes[projCutIdx].matchesProtectedNode(expectedProjCut)) {
        return CompressErrorCodes.CONVERSATION_CHANGED
    }
    val actualProjSuffix = latestProjected.messageNodes.drop(projCutIdx + 1)
    if (actualProjSuffix.size != baseline.expectedProjectedSuffix.size ||
        actualProjSuffix.indices.any { i -> !actualProjSuffix[i].matchesProtectedNode(baseline.expectedProjectedSuffix[i]) }
    ) {
        return CompressErrorCodes.CONVERSATION_CHANGED
    }

    val rawCutIdx = latestRaw.messageNodes.indexOfFirst { it.id == baseline.cutNodeId }
    if (rawCutIdx < 0) return CompressErrorCodes.CONVERSATION_CHANGED
    if (!latestRaw.messageNodes[rawCutIdx].matchesProtectedNode(baseline.expectedRawCutNode)) {
        return CompressErrorCodes.CONVERSATION_CHANGED
    }
    val actualRawSuffix = latestRaw.messageNodes.drop(rawCutIdx + 1)
    if (actualRawSuffix.size != baseline.expectedRawSuffix.size ||
        actualRawSuffix.indices.any { i -> !actualRawSuffix[i].matchesProtectedNode(baseline.expectedRawSuffix[i]) }
    ) {
        return CompressErrorCodes.CONVERSATION_CHANGED
    }
    if (baseline.inspectSuffixForUnfinishedTools) {
        val rawToInspect = when {
            baseline.inspectSuffixScopeNodeIds != null -> actualRawSuffix.filter { it.id in baseline.inspectSuffixScopeNodeIds }
            baseline.inspectSuffixPrefixCount != null -> actualRawSuffix.take(baseline.inspectSuffixPrefixCount)
            else -> actualRawSuffix
        }
        val projToInspect = when {
            baseline.inspectSuffixScopeNodeIds != null -> actualProjSuffix.filter { it.id in baseline.inspectSuffixScopeNodeIds }
            baseline.inspectSuffixPrefixCount != null -> actualProjSuffix.take(baseline.inspectSuffixPrefixCount)
            else -> actualProjSuffix
        }
        if (rawToInspect.hasUnfinishedOrStartedSuffixTools() || projToInspect.hasUnfinishedOrStartedSuffixTools()) {
            return CompressErrorCodes.PENDING_TOOLS
        }
    }
    return null
}

internal const val MAX_MID_TURN_COMPRESSIONS_PER_TURN = 2

internal fun countCommittedMidTurnCheckpoints(
    nodes: List<MessageNode>,
    anchorUserMessageId: Uuid,
): Int {
    val clearIndex = nodes.indexOfLast { it.currentMessage.isClearContextCheckpoint }
    var count = 0
    for (i in (clearIndex + 1) until nodes.size) {
        val message = nodes[i].currentMessage
        if (message.activeCheckpoint &&
            message.checkpointMeta?.isInTurnContinuationCheckpoint() == true &&
            message.checkpointMeta.inTurnAnchor() == anchorUserMessageId
        ) {
            count++
        }
    }
    return count
}

/**
 * 轮中工具批次完成后的上下文占用估算（Long 防溢出）：
 * - 尾助手有有效服务端 `contextTokens()` 时，在临时估算副本中清空其所有 `UIMessagePart.Tool.output`
 *   求工具回执增量并叠加，覆盖审批前已完成的部分工具且不改动真实消息；
 * - 缺真实用量时按投影并 `limitContext` 后的有效历史加固定部分估算，排除下一条排队文本。
 */
internal fun estimateMidTurnContextTokens(
    projectedConversation: Conversation,
    contextLimit: Int,
): Long {
    val tail = projectedConversation.messageNodes.lastOrNull()?.currentMessage
    if (tail != null && tail.role == MessageRole.ASSISTANT) {
        val reported = tail.contextTokens()
        if (reported != null) {
            val stripped = tail.copy(
                parts = tail.parts.map { part ->
                    if (part is UIMessagePart.Tool && part.output.isNotEmpty()) part.copy(output = emptyList())
                    else part
                },
            )
            val toolOutputDelta = (tail.estimatedTokens().toLong() - stripped.estimatedTokens().toLong())
                .coerceAtLeast(0L)
            return reported.toLong() + toolOutputDelta
        }
    }
    val activeMessages = projectedConversation.activeHistory().limitContext(contextLimit)
    val fixed = projectedConversation.fixedContextTokens().toLong()
    return fixed + activeMessages.sumOf { it.estimatedTokens().toLong() }
}

internal fun exceedsMidTurnCompressionThreshold(
    estimatedTokens: Long,
    chatBudget: Int?,
    triggerPercent: Int,
): Boolean {
    if (chatBudget == null || chatBudget <= 0) return false
    val clampedPercent = triggerPercent.coerceIn(
        CompressionConfig.MIN_TRIGGER_PERCENT,
        CompressionConfig.MAX_TRIGGER_PERCENT,
    )
    return estimatedTokens * 100L >= chatBudget.toLong() * clampedPercent.toLong()
}

internal fun overflowCompressionRetrySolution(
    request: CompressRequest,
    result: CompressState,
    failure: OverflowFailureContext?,
    nodes: List<MessageNode>,
): ChatErrorSolution? {
    val canRetry = when (result.status) {
        CompressStatus.CANCELLED -> true
        CompressStatus.FAILED -> result.errorCode != CompressErrorCodes.TURN_NOT_COMPRESSIBLE &&
            result.errorCode != CompressErrorCodes.NOTHING_TO_COMPRESS
        else -> false
    }
    return ChatErrorSolution.CompressAndRetry.takeIf {
        canRetry && request.retryMessageId == failure?.anchorUserMessageId && failure?.matches(nodes) == true
    }
}

/**
 * 要压缩的范围：
 * - [fromOriginal] 为 false：上一个检查点之后的节点，去掉最后 [keepRecent] 个。
 * - [fromOriginal] 为 true：从开头到切点（去掉最后 [keepRecent] 个）的全部非检查点原消息；
 *   切点不能落在最后一个检查点之前（否则新检查点插入切点后仍会被旧检查点遮蔽）。
 */
internal fun compressionRange(
    nodes: List<MessageNode>,
    keepRecent: Int = 0,
    fromOriginal: Boolean = false,
): List<MessageNode>? {
    val checkpointIndex = nodes.indexOfLast { it.currentMessage.activeCheckpoint }
    val end = nodes.size - keepRecent.coerceAtLeast(0)
    if (!fromOriginal) {
        if (end <= checkpointIndex + 1) return null
        return nodes.subList(checkpointIndex + 1, end)
    }
    if (end <= 0 || end <= checkpointIndex) return null
    return nodes.subList(0, end)
        .filterNot { it.currentMessage.isContextCheckpoint }
        .takeIf { it.isNotEmpty() }
}

/**
 * 缓存保活用：基线之后插入了压缩检查点。下一次请求从检查点开始，基线这份前缀不会再被用到，
 * 继续保活只是白花钱（检查点追加在末尾时前缀核对本身发现不了；保留最近消息时检查点插在中间，
 * 按消息 id 判断两种位置都能认出）。
 */
internal fun compressedAfterBaseline(baseline: List<UIMessage>, current: List<UIMessage>): Boolean {
    val known = baseline.mapTo(HashSet()) { it.id }
    return current.any { it.isContextCheckpoint && it.id !in known }
}

/**
 * 范围里是否还有等审批或审批后待恢复的工具调用：它们还没有结果，压到检查点之前也再不会执行。
 * 免审批却没有输出的旧调用（中断残留、旧版本的空输出）不算，请求里照常带上，与正常发送一致。
 */
internal fun List<MessageNode>.hasUnfinishedToolCalls(): Boolean =
    any { node -> node.currentMessage.getTools().any { it.isPending || it.canResumeExecution } }

/**
 * 提交前（持久化锁内）复核：null 表示可以把检查点插到 [snapshot] 的最后一个节点之后。
 *
 * 被总结的范围（直到切点为止的当前分支）必须还是开始压缩时的那些消息；之后追加的节点、
 * 翻译、标题这类不改变内容的写入都不影响。排队允许：只可能是压缩期间被扣住的新消息。
 */
internal fun compressionCommitError(
    snapshot: Conversation,
    current: Conversation,
    busyReason: String?,
    requireTailAnchor: Boolean = false,
): String? {
    if (busyReason != null) return CompressErrorCodes.CONVERSATION_BUSY
    val cut = snapshot.messageNodes.lastOrNull() ?: return CompressErrorCodes.CONVERSATION_CHANGED
    val index = current.messageNodes.indexOfFirst { it.id == cut.id }
    if (index < 0) return CompressErrorCodes.CONVERSATION_CHANGED
    if (requireTailAnchor) {
        val actualCut = current.messageNodes[index].currentMessage
        if (index != current.messageNodes.lastIndex || actualCut.parts != cut.currentMessage.parts) {
            return CompressErrorCodes.CONVERSATION_CHANGED
        }
    }
    val planned = snapshot.messageNodes.map { it.id to it.currentMessage.id }
    val actual = current.messageNodes.subList(0, index + 1).map { it.id to it.currentMessage.id }
    return if (planned == actual) null else CompressErrorCodes.CONVERSATION_CHANGED
}

/** 没有设输出上限时给回复预留的 token 数 */
internal const val DEFAULT_OUTPUT_RESERVE = 8192
/** 模型窗口未知时，分段/兜底切段的默认容量上限 */
internal const val DEFAULT_UNKNOWN_WINDOW_CHUNK_BUDGET = 64_000
private const val DEFAULT_AUTO_CARRY_BUDGET = 16_000
private const val CARRY_HEADER_TOKENS = 16

/** 模型的上下文窗口。模型 id 没被识别、也没手动填过（仍是默认的 100 万）时返回 null。 */
internal fun Model.knownContextWindow(): Int? = contextLength.takeIf {
    it > 0 && (codexManualContext == true || it != DEFAULT_MODEL_CONTEXT_LENGTH ||
        ModelRegistry.MODEL_CONTEXT_LENGTH.getData(modelId) != null)
}

/**
 * 输入预算：上下文窗口减去输出预留和 5% 余量。窗口未知（模型 id 没被识别、也没手动填过，仍是默认的 100 万）
 * 时返回 null，自动压缩不触发。
 */
internal fun compressionInputBudget(model: Model, maxOutputTokens: Int?): Int? {
    val window = model.knownContextWindow() ?: return null
    val output = (maxOutputTokens ?: DEFAULT_OUTPUT_RESERVE).coerceIn(0, window / 2)
    return (window - output - ceil(window * 0.05).toInt()).takeIf { it > 0 }
}

/** 图片按固定体积估（各家计法不同，常见尺寸大约在这个量级） */
private const val IMAGE_TOKEN_ESTIMATE = 1_000
/** 每条消息的角色与分隔开销 */
private const val MESSAGE_OVERHEAD_TOKENS = 4

private object MessageTokenCache {
    private const val SETTLED_MAX_ENTRIES = 2048
    private const val UNSETTLED_MAX_ENTRIES = 128
    private const val CARRIED_MAX_ENTRIES = 1024
    private const val UNSET = -1

    data class Key(
        val messageId: Uuid,
        val partCount: Int,
        val totalChars: Int,
        val contentStamp: Int,
    )

    private data class CarriedKey(
        val nodeId: Uuid,
        val userLen: Int,
        val userHash: Int,
        val replyLen: Int,
        val replyHash: Int,
    )

    private val lock = Any()
    private val settledCache = lruMap(256, SETTLED_MAX_ENTRIES)
    private val unsettledCache = lruMap(32, UNSETTLED_MAX_ENTRIES)

    private val carriedLock = Any()
    private val carriedCache = object : LinkedHashMap<CarriedKey, Int>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CarriedKey, Int>?): Boolean =
            size > CARRIED_MAX_ENTRIES
    }

    private fun lruMap(initialCapacity: Int, maxEntries: Int) =
        object : LinkedHashMap<Key, Long>(initialCapacity, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Long>?): Boolean =
                size > maxEntries
        }

    private fun isSettled(message: UIMessage): Boolean =
        message.role != MessageRole.ASSISTANT || message.finishedAt != null

    private fun packTokens(est: Int, body: Int): Long =
        (est.toLong() shl 32) or (body.toLong() and 0xFFFF_FFFFL)

    private fun unpackEst(packed: Long): Int = (packed shr 32).toInt()
    private fun unpackBody(packed: Long): Int = packed.toInt()

    @Suppress("DEPRECATION")
    fun keyOf(message: UIMessage): Key {
        var totalChars = 0
        var stamp = 1
        for (part in message.parts) {
            when (part) {
                is UIMessagePart.Text -> {
                    totalChars += part.text.length
                    stamp = 31 * stamp + 1
                    stamp = 31 * stamp + part.text.length
                    stamp = 31 * stamp + part.text.hashCode()
                }
                is UIMessagePart.Tool -> {
                    totalChars += part.input.length
                    stamp = 31 * stamp + 2
                    stamp = 31 * stamp + part.input.length
                    stamp = 31 * stamp + part.input.hashCode()
                    stamp = 31 * stamp + part.output.size
                    for (out in part.output) {
                        if (out is UIMessagePart.Text) {
                            totalChars += out.text.length
                            stamp = 31 * stamp + out.text.length
                            stamp = 31 * stamp + out.text.hashCode()
                        } else {
                            stamp = 31 * stamp + 17
                        }
                    }
                }
                is UIMessagePart.ServerTool -> {
                    stamp = 31 * stamp + 3
                    stamp = 31 * stamp + (part.input?.hashCode() ?: 0)
                    stamp = 31 * stamp + (part.output?.hashCode() ?: 0)
                }
                is UIMessagePart.Image -> stamp = 31 * stamp + 4
                is UIMessagePart.Video -> stamp = 31 * stamp + 5
                is UIMessagePart.Audio -> stamp = 31 * stamp + 6
                is UIMessagePart.Document -> stamp = 31 * stamp + 7
                is UIMessagePart.Reasoning -> stamp = 31 * stamp + 8
                is UIMessagePart.Search -> stamp = 31 * stamp + 9
                is UIMessagePart.ToolCall -> stamp = 31 * stamp + 10
                is UIMessagePart.ToolResult -> stamp = 31 * stamp + 11
                is UIMessagePart.Notice -> {
                    totalChars += part.text.length
                    stamp = 31 * stamp + 12
                    stamp = 31 * stamp + part.text.length
                    stamp = 31 * stamp + part.text.hashCode()
                }
            }
        }
        return Key(
            messageId = message.id,
            partCount = message.parts.size,
            totalChars = totalChars,
            contentStamp = stamp,
        )
    }

    fun estimatedTokens(message: UIMessage): Int {
        val key = keyOf(message)
        val settled = isSettled(message)
        synchronized(lock) {
            val ring = if (settled) settledCache else unsettledCache
            ring[key]?.let { packed ->
                val cached = unpackEst(packed)
                if (cached != UNSET) return cached
            }
        }
        val computed = MESSAGE_OVERHEAD_TOKENS + message.parts.sumOf { part ->
            when (part) {
                is UIMessagePart.Text -> TokenCounter.count(part.text)
                is UIMessagePart.Notice -> TokenCounter.count(part.text)
                is UIMessagePart.Tool -> TokenCounter.count(part.input) +
                    part.output.sumOf { (it as? UIMessagePart.Text)?.let { text -> TokenCounter.count(text.text) } ?: 0 }
                is UIMessagePart.Image -> IMAGE_TOKEN_ESTIMATE
                else -> 0
            }
        }
        synchronized(lock) {
            val ring = if (settled) settledCache else unsettledCache
            val prevBody = ring[key]?.let(::unpackBody) ?: UNSET
            ring[key] = packTokens(computed, prevBody)
        }
        return computed
    }

    fun historyBodyTokens(message: UIMessage): Int {
        val key = keyOf(message)
        val settled = isSettled(message)
        synchronized(lock) {
            val ring = if (settled) settledCache else unsettledCache
            ring[key]?.let { packed ->
                val cached = unpackBody(packed)
                if (cached != UNSET) return cached
            }
        }
        val computed = MESSAGE_OVERHEAD_TOKENS + message.parts.sumOf { part ->
            when (part) {
                is UIMessagePart.Text -> TokenCounter.count(part.text)
                is UIMessagePart.Notice -> TokenCounter.count(part.text)
                is UIMessagePart.Tool -> TokenCounter.count(part.input) +
                    part.output.sumOf { (it as? UIMessagePart.Text)?.let { text -> TokenCounter.count(text.text) } ?: 0 }
                is UIMessagePart.ServerTool -> (part.input?.toString()?.let(TokenCounter::count) ?: 0) +
                    (part.output?.toString()?.let(TokenCounter::count) ?: 0)
                else -> 0
            }
        }
        synchronized(lock) {
            val ring = if (settled) settledCache else unsettledCache
            val prevEst = ring[key]?.let(::unpackEst) ?: UNSET
            ring[key] = packTokens(prevEst, computed)
        }
        return computed
    }

    fun carriedCandidateTokens(nodeId: Uuid, userText: String, replyText: String?): Int {
        val key = CarriedKey(
            nodeId = nodeId,
            userLen = userText.length,
            userHash = userText.hashCode(),
            replyLen = replyText?.length ?: -1,
            replyHash = replyText?.hashCode() ?: 0,
        )
        synchronized(carriedLock) {
            carriedCache[key]?.let { return it }
        }
        val computed = TokenCounter.count(userText) + 8 + (replyText?.let { TokenCounter.count(it) + 6 } ?: 0)
        synchronized(carriedLock) {
            carriedCache[key] = computed
        }
        return computed
    }

    fun hasSettled(message: UIMessage): Boolean = synchronized(lock) {
        settledCache.containsKey(keyOf(message))
    }

    fun hasUnsettled(message: UIMessage): Boolean = synchronized(lock) {
        unsettledCache.containsKey(keyOf(message))
    }

    fun clear() {
        synchronized(lock) {
            settledCache.clear()
            unsettledCache.clear()
        }
        synchronized(carriedLock) {
            carriedCache.clear()
        }
    }
}

internal fun isSettledTokenCachedForTest(message: UIMessage): Boolean = MessageTokenCache.hasSettled(message)
internal fun isUnsettledTokenCachedForTest(message: UIMessage): Boolean = MessageTokenCache.hasUnsettled(message)
internal fun clearMessageTokenCacheForTest() = MessageTokenCache.clear()

/** 一条消息发给模型时的大约 token 数（cl100k 近似）：文字、工具调用的参数与结果、图片。 */
internal fun UIMessage.estimatedTokens(): Int = MessageTokenCache.estimatedTokens(this)

/** 当前上下文用量：[exact] 表示基数来自服务端返回的真实用量，否则全部是本地估算。 */
data class ContextUsage(val tokens: Int, val exact: Boolean)

/**
 * 下一次请求的大约体积：上一条回复的真实用量（含系统提示词、工具等固定部分）加上还没发出的 [pendingText]；
 * 没有可用的真实用量（刚压缩过、提供商不返回用量）时只能估最后一个检查点之后的历史，固定部分不计。
 */
internal fun Conversation.contextUsage(pendingText: String = ""): ContextUsage {
    val pending = if (pendingText.isEmpty()) 0 else TokenCounter.count(pendingText) + MESSAGE_OVERHEAD_TOKENS
    lastContextTokens()?.let { return ContextUsage(it + pending, exact = true) }
    return ContextUsage(activeHistory().sumOf { it.estimatedTokens() } + pending, exact = false)
}

/**
 * 固定部分（系统提示词、记忆、世界书、工具定义……）的大约体积：真实用量减去估算的历史；没有真实用量时为 0。
 */
internal fun Conversation.fixedContextTokens(): Int =
    lastContextTokens()?.let { (it - activeHistory().sumOf { message -> message.estimatedTokens() }).coerceAtLeast(0) } ?: 0

/**
 * Fixed context overhead using the same [estimatedRetentionTokens] scale as kept-message retention
 * (including `ServerTool` input/output), bounded to `[0..scopeUpperInclusive]` and subtracting only
 * active history up to the reporting assistant so later notices or unsent messages do not shrink `fixed`.
 */
internal fun Conversation.fixedContextTokensForRetention(
    scopeUpperInclusive: Int = messageNodes.lastIndex,
): Long {
    if (scopeUpperInclusive < 0 || messageNodes.isEmpty()) return 0L
    val clampedUpper = scopeUpperInclusive.coerceAtMost(messageNodes.lastIndex)
    val scoped = if (clampedUpper < messageNodes.lastIndex) {
        copy(messageNodes = messageNodes.subList(0, clampedUpper + 1))
    } else {
        this
    }
    val active = scoped.activeHistory()
    val reportIdx = active.indexOfLast { it.role == MessageRole.ASSISTANT && it.contextTokens() != null }
    if (reportIdx < 0) return 0L
    val reported = active[reportIdx].contextTokens() ?: return 0L
    val accounted = active.subList(0, reportIdx + 1)
    return (reported.toLong() - accounted.sumOf { it.estimatedRetentionTokens() }).coerceAtLeast(0L)
}

internal val UIMessage.activeCheckpoint: Boolean
    get() = isContextCheckpoint && cliHistoryStatus != "stale"

internal val UIMessage.isCancelledUnsent: Boolean
    get() = role == MessageRole.USER && cliHistoryStatus == "cancelled"

/** 会发给模型的历史：最后一个检查点（若为清空检查点则跳过它本身）及之后的消息。 */
internal fun Conversation.activeHistory(): List<UIMessage> {
    val messages = currentMessages.filterNot {
        (it.isContextCheckpoint && it.cliHistoryStatus == "stale") || it.isCancelledUnsent
    }
    val checkpoint = messages.indexOfLast { it.isContextCheckpoint }
    if (checkpoint < 0) return messages
    val start = if (messages[checkpoint].isClearContextCheckpoint) checkpoint + 1 else checkpoint
    return messages.subList(start, messages.size)
}

/** 用量占输入预算的百分比；预算未知时为 null。 */
internal fun usagePercent(tokens: Int, budget: Int?): Int? = budget?.let { (tokens * 100L / it).toInt() }

/**
 * 自动压缩时保留几条：从 [preferred] 开始往少里减，直到「固定部分 + 摘要上限 + 保留部分」低于 [targetTokens]；
 * 最少 [minKeep] 条（超限重试时失败的那一轮必须留下）。[tailTokens] 是检查点之后各节点的估算体积，按时间顺序。
 */
internal fun autoKeepRecent(
    tailTokens: List<Int>,
    preferred: Int,
    minKeep: Int,
    fixedTokens: Int,
    summaryTokens: Int,
    targetTokens: Int,
): Int {
    var keep = preferred.coerceIn(minKeep, tailTokens.size)
    while (keep > minKeep && fixedTokens + summaryTokens + tailTokens.takeLast(keep).sum() > targetTokens) keep--
    return keep
}

/**
 * 从将被收进摘要的范围里挑选附带的用户原话（可选附带当时助手的可见回复）。
 *
 * - [CarryOriginalsMode.RECENT]：取最新 [count] 条（被移除的项仍占位置，不顶替滑入更旧的）。
 * - [CarryOriginalsMode.AUTO]：在「压到」目标比例扣除固定部分、摘要预留与保留消息后的剩余空间内，
 *   从新到旧连续装入，遇到第一条放不下的就停；未知窗口时按 [DEFAULT_AUTO_CARRY_BUDGET] 兜底。
 */
internal fun planCarriedOriginals(
    conversation: Conversation,
    keepRecent: Int,
    fromOriginal: Boolean,
    mode: CarryOriginalsMode,
    count: Int,
    includeReplies: Boolean,
    excludedNodeIds: Set<Uuid> = emptySet(),
    edits: Map<Uuid, CarriedOriginalEdit> = emptyMap(),
    summaryTokens: Int = CompressionConfig.DEFAULT_SUMMARY_TOKENS,
    targetPercent: Int = CompressionConfig.DEFAULT_TARGET_PERCENT,
    chatBudget: Int? = null,
    precomputedRange: List<MessageNode>? = null,
    precomputedSummarizedTokens: Int? = null,
    precomputedKeptTokens: Int? = null,
    precomputedFixedTokens: Int? = null,
): CarriedOriginalsPlan {
    if (mode == CarryOriginalsMode.OFF) {
        return CarriedOriginalsPlan(emptyList(), 0, 0, 0, overBudget = false, budgetTokens = null)
    }
    val range = precomputedRange ?: compressionRange(conversation.messageNodes, keepRecent, fromOriginal)
        ?: return CarriedOriginalsPlan(emptyList(), 0, 0, 0, overBudget = false, budgetTokens = null)

    val summarizedTokens = precomputedSummarizedTokens ?: run {
        val checkpointIndex = conversation.messageNodes.indexOfLast { it.currentMessage.activeCheckpoint }
        val previousSummary = if (fromOriginal) {
            null
        } else {
            conversation.messageNodes.getOrNull(checkpointIndex)?.currentMessage?.takeUnless { it.isClearContextCheckpoint }
        }
        (listOfNotNull(previousSummary) + range.map { it.currentMessage }).sumOf { it.estimatedTokens() }
    }
    val keptTokens = precomputedKeptTokens
        ?: conversation.messageNodes.takeLast(keepRecent.coerceAtLeast(0).coerceAtMost(conversation.messageNodes.size)).sumOf {
            it.currentMessage.estimatedTokens()
        }
    val fixed = precomputedFixedTokens ?: conversation.fixedContextTokens()
    val summaryReserve = ceil(summarizedTokens * 0.3).toInt().coerceAtMost(summaryTokens)
    val carryBudget = chatBudget?.let { budget ->
        val targetTotal = (budget.toLong() * targetPercent / 100L).toInt()
        (targetTotal - fixed - summaryReserve - keptTokens - CARRY_HEADER_TOKENS).coerceAtLeast(0)
    } ?: if (mode == CarryOriginalsMode.AUTO) DEFAULT_AUTO_CARRY_BUDGET else null

    val candidates = ArrayList<CarriedOriginalItem>()
    for (i in range.indices) {
        val node = range[i]
        val message = node.currentMessage
        if (message.isContextCheckpoint || message.isNoticeOnly() || message.role != MessageRole.USER) continue
        val rawUser = message.toText().trim()
        val edit = edits[node.id]
        val userText = edit?.userText?.trim()?.takeIf { it.isNotEmpty() } ?: rawUser
        if (userText.isBlank()) continue

        val rawReply = if (includeReplies) {
            buildList {
                var j = i + 1
                while (j < range.size) {
                    val nextMsg = range[j].currentMessage
                    if (!nextMsg.isContextCheckpoint && !nextMsg.isNoticeOnly() && nextMsg.role == MessageRole.USER) break
                    if (nextMsg.role == MessageRole.ASSISTANT) {
                        val visible = nextMsg.toText().trim()
                        if (visible.isNotEmpty()) add(visible)
                    }
                    j++
                }
            }.joinToString("\n\n").ifBlank { null }
        } else null

        val replyText = if (includeReplies) {
            if (edit?.replyText != null) edit.replyText.trim().ifEmpty { null } else rawReply
        } else null

        val edited = edit != null && (userText != rawUser || replyText != rawReply)
        val tokens = MessageTokenCache.carriedCandidateTokens(node.id, userText, replyText)
        candidates.add(CarriedOriginalItem(node.id, userText, replyText, tokens, edited))
    }

    if (candidates.isEmpty()) {
        return CarriedOriginalsPlan(emptyList(), 0, 0, 0, overBudget = false, budgetTokens = carryBudget)
    }

    var excludedCount = 0
    var skippedForBudget = 0
    val selected = if (mode == CarryOriginalsMode.RECENT) {
        val window = candidates.takeLast(count.coerceAtLeast(1))
        window.filter { item ->
            if (item.nodeId in excludedNodeIds) {
                excludedCount++
                false
            } else {
                true
            }
        }
    } else {
        val budget = carryBudget ?: DEFAULT_AUTO_CARRY_BUDGET
        val pickedReversed = ArrayList<CarriedOriginalItem>()
        var used = 0
        for (idx in candidates.indices.reversed()) {
            val item = candidates[idx]
            if (item.nodeId in excludedNodeIds) {
                excludedCount++
                continue
            }
            if (used + item.tokens <= budget) {
                pickedReversed.add(item)
                used += item.tokens
            } else {
                // 遇到第一条装不下的就停，保持按时间从新到旧的连续性
                for (k in idx downTo 0) {
                    if (candidates[k].nodeId !in excludedNodeIds) skippedForBudget++
                }
                break
            }
        }
        pickedReversed.reverse()
        pickedReversed
    }

    val totalTokens = selected.sumOf { it.tokens }
    val overBudget = mode == CarryOriginalsMode.RECENT &&
        selected.isNotEmpty() &&
        carryBudget != null &&
        totalTokens > carryBudget

    return CarriedOriginalsPlan(
        items = selected,
        totalTokens = totalTokens,
        excludedCount = excludedCount,
        skippedForBudget = skippedForBudget,
        overBudget = overBudget,
        budgetTokens = carryBudget,
    )
}

internal const val CARRIED_ORIGINALS_HEADING = "## Verbatim User Messages"

/** D7：将挑出的原话直接附在摘要之后写进检查点正文，可见、可编辑，删除检查点即连带撤销。 */
internal fun appendCarriedOriginals(summary: String, items: List<CarriedOriginalItem>): String {
    if (items.isEmpty()) return summary
    return buildString {
        append(summary.trimEnd())
        append("\n\n---\n\n")
        append(CARRIED_ORIGINALS_HEADING)
        append('\n')
        items.forEachIndexed { index, item ->
            append("\n### ").append(index + 1).append(". User\n")
            append(item.userText)
            if (!item.replyText.isNullOrBlank()) {
                append("\n\n### ").append(index + 1).append(". Assistant\n")
                append(item.replyText)
            }
            if (index < items.lastIndex) append('\n')
        }
    }
}

internal const val IN_TURN_CHECKPOINT_OVERHEAD = 32
private const val MAX_IN_TURN_ORIGINAL_TOKENS = 2_000

internal fun buildInTurnCheckpoint(
    summary: String,
    carried: List<CarriedOriginalItem>,
    request: CompressRequest,
    availableChatTokens: Int?,
): Pair<String, Int> {
    fun checkpoint(items: List<CarriedOriginalItem>) =
        appendCarriedOriginals(summary, items) + "\n\n" + IN_TURN_CONTINUATION_INSTRUCTION

    val base = checkpoint(emptyList())
    val baseTokens = TokenCounter.count(base)
    val bodyBudget = (availableChatTokens ?: Int.MAX_VALUE) - MESSAGE_OVERHEAD_TOKENS
    check(baseTokens <= bodyBudget) { "The compression summary exceeds the available context budget." }
    val limit = minOf(bodyBudget, baseTokens + MAX_IN_TURN_ORIGINAL_TOKENS)
    val items = mutableListOf<CarriedOriginalItem>()
    val taskId = request.continuationTaskNodeId
    val taskText = request.continuationTaskText?.trim().orEmpty()
    if (taskId != null && taskText.isNotEmpty()) {
        val task = CarriedOriginalItem(taskId, taskText, replyText = null, tokens = 0, edited = false)
        if (TokenCounter.count(checkpoint(listOf(task))) <= limit) {
            items.add(task)
        } else {
            var low = 1
            var high = taskText.lastIndex
            var best: CarriedOriginalItem? = null
            while (low <= high) {
                val middle = (low + high) ushr 1
                val end = utf16SafeEnd(taskText, middle)
                val shortened = task.copy(userText = taskText.take(end).trimEnd() + "…")
                if (end == 0 || TokenCounter.count(checkpoint(listOf(shortened))) <= limit) {
                    if (end > 0) best = shortened
                    low = middle + 1
                } else {
                    high = middle - 1
                }
            }
            best?.let(items::add)
        }
    }
    for (item in carried) {
        if (item.nodeId != taskId && TokenCounter.count(checkpoint(items + item)) <= limit) items.add(item)
    }
    return checkpoint(items) to items.size
}

private fun UIMessagePart.mediaPlaceholder(): String? = when (this) {
    is UIMessagePart.Document -> "[Document: ${fileName.ifBlank { url }}]"
    is UIMessagePart.Image -> "[Image]"
    is UIMessagePart.Audio -> "[Audio]"
    is UIMessagePart.Video -> "[Video]"
    else -> null
}

internal fun List<MessageNode>.hasNonTextMediaInRange(): Boolean =
    any { node ->
        node.currentMessage.parts.any { part ->
            part.mediaPlaceholder() != null ||
                (part is UIMessagePart.Tool && part.output.any { it.mediaPlaceholder() != null })
        }
    }

/** 把单条消息序列化为分段压缩输入（略过检查点与思考内容）。 */
internal fun serializeMessageForChunking(index: Int, message: UIMessage, includeToolMedia: Boolean = false): String? {
    if (message.isContextCheckpoint) return null
    val roleLabel = when (message.role) {
        MessageRole.USER -> "User"
        MessageRole.ASSISTANT -> "Assistant"
        MessageRole.SYSTEM -> "System"
        MessageRole.TOOL -> "Tool"
    }
    val body = buildString {
        message.parts.forEach { part ->
            if (part.isProjectPart()) return@forEach
            when (part) {
                is UIMessagePart.Text -> {
                    val text = message.displayTextOf(part).trim()
                    if (text.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        append(text)
                    }
                }
                is UIMessagePart.Tool -> {
                    if (isNotEmpty()) append("\n\n")
                    append("[Tool: ").append(part.toolName).append("]")
                    if (part.input.isNotBlank()) append("\nInput: ").append(part.input.trim())
                    val outText = part.output.mapNotNull {
                        (it as? UIMessagePart.Text)?.text ?: if (includeToolMedia) it.mediaPlaceholder() else null
                    }.joinToString("\n").trim()
                    if (outText.isNotEmpty()) append("\nOutput: ").append(outText)
                }
                is UIMessagePart.ServerTool -> {
                    if (isNotEmpty()) append("\n\n")
                    append("[ServerTool: ").append(part.toolName).append("]")
                    part.input?.let { append("\nInput: ").append(it.toString()) }
                    part.output?.let { append("\nOutput: ").append(it.toString()) }
                }
                else -> part.mediaPlaceholder()?.let { placeholder ->
                    if (isNotEmpty()) append("\n\n")
                    append(placeholder)
                }
            }
        }
    }.trim()
    if (body.isEmpty()) return null
    return "[Message #${index + 1} | $roleLabel]\n$body"
}

internal fun serializeForChunkedCompression(nodes: List<MessageNode>, includeToolMedia: Boolean = false): List<String> =
    nodes.mapIndexedNotNull { index, node -> serializeMessageForChunking(index, node.currentMessage, includeToolMedia) }

/** 避免在 UTF-16 高低代理对中间截断，破坏 emoji 等增补平面字符。 */
internal fun utf16SafeEnd(text: String, end: Int): Int {
    val clamped = end.coerceIn(0, text.length)
    if (clamped <= 0 || clamped >= text.length) return clamped
    return if (Character.isHighSurrogate(text[clamped - 1]) && Character.isLowSurrogate(text[clamped])) {
        clamped - 1
    } else {
        clamped
    }
}

internal data class PlannedChunk(
    val prompt: String,
    val nextIndex: Int,
    val nextOffset: Int,
    val isFinal: Boolean,
    val segmentTokens: Int = 0,
)

/**
 * 按输入预算把待压缩的消息序列切分成一段段请求：
 * 尽量按完整消息边界切分，只有单条消息本身就超限时才按 UTF-16 安全边界并优先在换行处拆分。
 */
internal class ChunkCompressionPlanner(
    private val materials: List<String>,
    private val summaryTokens: Int,
    private val renderStage: (previousSummary: String, segment: String, targetTokens: Int) -> String,
    private val renderFinal: (previousSummary: String, segment: String, targetTokens: Int) -> String,
    private val fitsRequest: (String) -> Boolean = { true },
) {
    private fun effectiveTarget(budget: Int): Int = minOf(summaryTokens, (budget / 3).coerceAtLeast(128))

    private fun fits(prompt: String, budget: Int): Boolean =
        prompt.length <= MAX_PROMPT_CHARS && TokenCounter.count(prompt) <= budget && fitsRequest(prompt)

    private fun fitsSegment(segment: String, segmentCapTokens: Int?): Boolean =
        segmentCapTokens == null || TokenCounter.count(segment) <= segmentCapTokens

    private fun fragment(index: Int, start: Int, end: Int): String {
        val text = materials[index]
        if (start == 0 && end == text.length) return text
        val firstLine = text.substringBefore('\n').take(120)
        return "[Fragment ${index + 1}; $firstLine; UTF-16 $start..$end/${text.length}]\n${text.substring(start, end)}"
    }

    fun canFitEmptyPrompts(previousSummary: String, budget: Int): Boolean {
        val target = effectiveTarget(budget)
        return fits(renderStage(previousSummary, "", target), budget) &&
            fits(renderFinal(previousSummary, "", target), budget)
    }

    fun minPromptTokens(previousSummary: String, budget: Int): Int {
        val target = effectiveTarget(budget)
        return maxOf(
            TokenCounter.count(renderStage(previousSummary, "", target)),
            TokenCounter.count(renderFinal(previousSummary, "", target)),
        )
    }

    fun nextSegment(
        index: Int,
        offset: Int,
        previousSummary: String,
        budget: Int,
        segmentCapTokens: Int? = null,
    ): PlannedChunk {
        val target = effectiveTarget(budget)
        val emptyStage = renderStage(previousSummary, "", target)
        val emptyFinal = renderFinal(previousSummary, "", target)
        if (!fits(emptyStage, budget) || !fits(emptyFinal, budget)) {
            throw CompressRejectedException(
                CompressErrorCodes.COMPRESS_FAILED,
                "Compression prompt exceeds model context budget",
            )
        }
        if (index >= materials.size) {
            return PlannedChunk(emptyFinal, materials.size, 0, isFinal = true, segmentTokens = 0)
        }

        // 先看剩下全部材料能否在末段（带用户所选模板）里一次发完
        var remainingChars = 0L
        for (i in index until materials.size) {
            val start = if (i == index) offset else 0
            remainingChars += (materials[i].length - start) + if (i == index) 0 else 2
            if (remainingChars > MAX_PROMPT_CHARS) break
        }
        if (remainingChars <= MAX_PROMPT_CHARS - emptyFinal.length) {
            val allRemaining = (index until materials.size).joinToString("\n\n") { i ->
                val start = if (i == index) offset else 0
                fragment(i, start, materials[i].length)
            }
            val wholeFinal = renderFinal(previousSummary, allRemaining, target)
            if (fits(wholeFinal, budget) && fitsSegment(allRemaining, segmentCapTokens)) {
                return PlannedChunk(
                    prompt = wholeFinal,
                    nextIndex = materials.size,
                    nextOffset = 0,
                    isFinal = true,
                    segmentTokens = TokenCounter.count(allRemaining),
                )
            }
        }

        // 放不下末段或超出单段上限：按完整消息尽可能多装入阶段请求
        val availableChars = (MAX_PROMPT_CHARS - emptyStage.length).coerceAtLeast(0)
        val pieces = ArrayList<String>()
        var chars = 0
        for (i in index until materials.size) {
            val start = if (i == index) offset else 0
            val separator = if (pieces.isEmpty()) 0 else 2
            val piece = fragment(i, start, materials[i].length)
            if (chars + separator + piece.length > availableChars) break
            pieces.add(piece)
            chars += separator + piece.length
        }

        if (pieces.isNotEmpty()) {
            var low = 0
            var high = pieces.size
            while (low < high) {
                val mid = (low + high + 1) / 2
                val segText = pieces.take(mid).joinToString("\n\n")
                val candidate = renderStage(previousSummary, segText, target)
                if (fits(candidate, budget) && fitsSegment(segText, segmentCapTokens)) low = mid else high = mid - 1
            }
            var count = low
            // 若阶段请求吃光了全部剩余消息（末段因模板更长或刚好擦边），留最后一条给末段，确保最后一段必走用户模板
            if (count > 1 && index + count == materials.size) {
                count--
            }
            if (count > 0 && index + count < materials.size) {
                val segText = pieces.take(count).joinToString("\n\n")
                val prompt = renderStage(previousSummary, segText, target)
                return PlannedChunk(prompt, index + count, 0, isFinal = false, segmentTokens = TokenCounter.count(segText))
            }
        }

        // 单条消息（或最后一条剩余内容）本身放不下：按 UTF-16 安全边界切分
        val text = materials[index]
        val remaining = text.length - offset
        val splitCap = if (index == materials.lastIndex && remaining > 32) {
            minOf(remaining - 1, availableChars)
        } else {
            minOf(remaining, availableChars)
        }
        var low = 0
        var high = splitCap
        while (low < high) {
            val mid = (low + high + 1) / 2
            val end = utf16SafeEnd(text, offset + mid)
            val frag = if (end > offset) fragment(index, offset, end) else ""
            if (end > offset &&
                fits(renderStage(previousSummary, frag, target), budget) &&
                fitsSegment(frag, segmentCapTokens)
            ) {
                low = mid
            } else {
                high = mid - 1
            }
        }
        var end = utf16SafeEnd(text, offset + low)
        if (end - offset < minOf(16, remaining)) {
            throw CompressRejectedException(
                CompressErrorCodes.COMPRESS_FAILED,
                "Single message fragment cannot fit model context budget",
            )
        }
        val slice = text.substring(offset, end)
        val halfway = slice.length / 2
        val paragraph = slice.lastIndexOf("\n\n")
        val line = slice.lastIndexOf('\n')
        val boundary = when {
            paragraph >= halfway -> offset + paragraph + 2
            line >= halfway -> offset + line + 1
            else -> end
        }.let { utf16SafeEnd(text, it) }
        if (boundary in (offset + 1)..end) {
            val boundaryFrag = fragment(index, offset, boundary)
            if (fits(renderStage(previousSummary, boundaryFrag, target), budget) &&
                fitsSegment(boundaryFrag, segmentCapTokens)
            ) {
                end = boundary
            }
        }
        val finalFrag = fragment(index, offset, end)
        val payload = renderStage(previousSummary, finalFrag, target)
        if (!fits(payload, budget)) {
            throw CompressRejectedException(
                CompressErrorCodes.COMPRESS_FAILED,
                "Message fragment exceeds model context budget",
            )
        }
        val finishedItem = end >= text.length
        return PlannedChunk(
            prompt = payload,
            nextIndex = if (finishedItem) index + 1 else index,
            nextOffset = if (finishedItem) 0 else end,
            isFinal = false,
            segmentTokens = TokenCounter.count(finalFrag),
        )
    }

    fun estimateChunkCount(
        initialPreviousSummary: String,
        budget: Int,
        maxCap: Int = 99,
        segmentCapTokens: Int? = null,
    ): Int {
        if (materials.isEmpty()) return if (initialPreviousSummary.isNotBlank()) 1 else 0
        var idx = 0
        var off = 0
        var prev = initialPreviousSummary
        var count = 0
        while (idx < materials.size && count < maxCap) {
            val seg = runCatching { nextSegment(idx, off, prev, budget, segmentCapTokens) }.getOrNull() ?: return maxCap
            count++
            if (seg.isFinal) return count
            if (seg.nextIndex >= materials.size) return (count + 1).coerceAtMost(maxCap)
            idx = seg.nextIndex
            off = seg.nextOffset
            if (count == 1) {
                val headroom = (budget - minPromptTokens("", budget) - 32).coerceAtLeast(16)
                val reserveTokens = minOf(summaryTokens, (budget / 4).coerceAtLeast(32), headroom)
                prev = "summary ".repeat(reserveTokens).trimEnd()
            }
        }
        return count.coerceAtLeast(1)
    }

    companion object {
        const val MAX_PROMPT_CHARS = 100_000
    }
}

/**
 * 若 [previousSummary] 自身已经大到空提示词放不进 [budget]，把它折进材料首条一起分段，避免卡死。
 */
internal fun prepareChunkingInputs(
    materials: List<String>,
    previousSummary: String,
    summaryTokens: Int,
    budget: Int,
    renderStage: (previousSummary: String, segment: String, targetTokens: Int) -> String,
    renderFinal: (previousSummary: String, segment: String, targetTokens: Int) -> String,
    fitsRequest: (String) -> Boolean = { true },
): Pair<List<String>, String> {
    if (previousSummary.isBlank()) return materials to ""
    val probe = ChunkCompressionPlanner(materials, summaryTokens, renderStage, renderFinal, fitsRequest)
    return if (probe.canFitEmptyPrompts(previousSummary, budget)) {
        materials to previousSummary
    } else {
        (listOf("[Previous summary]\n$previousSummary") + materials) to ""
    }
}

/** 压缩前后的本地预估（不调模型），压缩对话框里显示。 */
data class CompressionEstimate(
    val summarizedMessages: Int,
    val summarizedChars: Int,
    val summarizedTokens: Int,
    val keptMessages: Int,
    val keptTokens: Int,
    val beforeTokens: Int,
    /** 压缩前用量来自服务端真实用量 */
    val beforeExact: Boolean,
    val afterMinTokens: Int,
    val afterMaxTokens: Int,
    /** 会话对话模型的输入预算；模型上下文窗口未知时为 null */
    val budgetTokens: Int?,
    val carriedCount: Int = 0,
    val carriedTokens: Int = 0,
    val carriedOverBudget: Boolean = false,
    val carriedSkippedForBudget: Int = 0,
    val carriedExcludedCount: Int = 0,
    val carriedItems: List<CarriedOriginalItem> = emptyList(),
    val hasPreviousCheckpoint: Boolean = false,
    val fromOriginal: Boolean = false,
    val willChunk: Boolean = false,
    val estimatedChunks: Int = 1,
    val maxChunkRequests: Int = CompressionConfig.DEFAULT_MAX_CHUNK_REQUESTS,
    val willBreakCache: Boolean = false,
)

/**
 * 按当前选项预估压缩结果；没有可压缩的消息时返回 null。
 *
 * 非从原文重压时，被总结部分包含上一份检查点摘要（它在请求开头，会被一并再总结）；
 * 从原文重压时跳过旧检查点，只统计原文消息。摘要按被总结部分的 10%–30% 估（不超过 [summaryTokens]），
 * 再加上 [carriedPlan] 的附带原话体积。
 */
internal fun Conversation.estimateCompression(
    keepRecent: Int,
    summaryTokens: Int,
    budget: Int?,
    fromOriginal: Boolean = false,
    carryMode: CarryOriginalsMode = CarryOriginalsMode.OFF,
    carryCount: Int = CompressionConfig.DEFAULT_CARRY_COUNT,
    carryIncludeReplies: Boolean = false,
    carryExcludedNodeIds: Set<Uuid> = emptySet(),
    carryEdits: Map<Uuid, CarriedOriginalEdit> = emptyMap(),
    targetPercent: Int = CompressionConfig.DEFAULT_TARGET_PERCENT,
    compressionBudget: Int? = budget,
    maxChunkRequests: Int = CompressionConfig.DEFAULT_MAX_CHUNK_REQUESTS,
    separateModel: Boolean = false,
    structure: String = builtInCompressStructure(CompressionTemplates.GENERAL),
    focus: String = "",
    locale: String = "en",
): CompressionEstimate? {
    val projected = withoutProjectHistory()
    val range = compressionRange(projected.messageNodes, keepRecent, fromOriginal) ?: return null
    val checkpointIndex = messageNodes.indexOfLast { it.currentMessage.activeCheckpoint }
    val hasPrevCheckpoint = checkpointIndex >= 0
    val previousSummaryNode = if (fromOriginal) {
        null
    } else {
        projected.messageNodes.getOrNull(checkpointIndex)?.currentMessage?.takeUnless { it.isClearContextCheckpoint }
    }
    val summarized = listOfNotNull(previousSummaryNode) + range.map { it.currentMessage }
    val keptLimit = if (fromOriginal) keepRecent else keepRecent.coerceAtMost(messageNodes.size - checkpointIndex - 1)
    val kept = messageNodes.takeLast(keptLimit.coerceAtLeast(0)).map { it.currentMessage }
    val summarizedTokens = summarized.sumOf { it.estimatedTokens() }
    val keptTokens = kept.sumOf { it.estimatedTokens() }
    val activeTokens = if (!fromOriginal || !hasPrevCheckpoint) {
        summarizedTokens + keptTokens
    } else {
        activeHistory().sumOf { it.estimatedTokens() }
    }
    val reported = lastContextTokens()
    val beforeTokens = reported ?: activeTokens
    val beforeExact = reported != null
    val fixed = if (reported != null) (reported - activeTokens).coerceAtLeast(0) else 0
    val summaryMin = (summarizedTokens * 0.1).toInt().coerceAtMost(summaryTokens)
    val summaryMax = ceil(summarizedTokens * 0.3).toInt().coerceAtMost(summaryTokens)

    val carriedPlan = planCarriedOriginals(
        conversation = this,
        keepRecent = keepRecent,
        fromOriginal = fromOriginal,
        mode = carryMode,
        count = carryCount,
        includeReplies = carryIncludeReplies,
        excludedNodeIds = carryExcludedNodeIds,
        edits = carryEdits,
        summaryTokens = summaryTokens,
        targetPercent = targetPercent,
        chatBudget = budget,
        precomputedRange = range,
        precomputedSummarizedTokens = summarizedTokens,
        precomputedKeptTokens = keptTokens,
        precomputedFixedTokens = fixed,
    )

    val promptTokens = TokenCounter.count(buildCompressPrompt(structure, focus, summaryTokens, locale))
    val singlePassTokens = fixed + summarizedTokens + promptTokens
    val needsChunkByBudget = compressionBudget != null && singlePassTokens > compressionBudget
    val standaloneBudget = compressionBudget ?: DEFAULT_UNKNOWN_WINDOW_CHUNK_BUDGET
    val estimatedChunks = if (fromOriginal || needsChunkByBudget) {
        val rawMaterials = serializeForChunkedCompression(range)
        val prevText = previousSummaryNode?.toText().orEmpty()
        val stageRenderer = { prev: String, seg: String, target: Int ->
            buildChunkStagePrompt(prev, seg, focus, target, locale)
        }
        val finalRenderer = { prev: String, seg: String, target: Int ->
            buildChunkFinalPrompt(structure, prev, seg, focus, target, locale)
        }
        val (materials, initialPrev) = prepareChunkingInputs(
            rawMaterials, prevText, summaryTokens, standaloneBudget, stageRenderer, finalRenderer,
        )
        ChunkCompressionPlanner(materials, summaryTokens, stageRenderer, finalRenderer)
            .estimateChunkCount(initialPrev, standaloneBudget)
            .coerceAtLeast(1)
    } else {
        1
    }
    val willChunk = needsChunkByBudget || (fromOriginal && estimatedChunks > 1)
    val willBreakCache = fromOriginal || separateModel || willChunk

    return CompressionEstimate(
        summarizedMessages = summarized.size,
        summarizedChars = summarized.sumOf { it.toRawText().length },
        summarizedTokens = summarizedTokens,
        keptMessages = kept.size,
        keptTokens = keptTokens,
        beforeTokens = beforeTokens,
        beforeExact = beforeExact,
        afterMinTokens = fixed + summaryMin + keptTokens + carriedPlan.totalTokens,
        afterMaxTokens = fixed + summaryMax + keptTokens + carriedPlan.totalTokens,
        budgetTokens = budget,
        carriedCount = carriedPlan.items.size,
        carriedTokens = carriedPlan.totalTokens,
        carriedOverBudget = carriedPlan.overBudget,
        carriedSkippedForBudget = carriedPlan.skippedForBudget,
        carriedExcludedCount = carriedPlan.excludedCount,
        carriedItems = carriedPlan.items,
        hasPreviousCheckpoint = hasPrevCheckpoint,
        fromOriginal = fromOriginal,
        willChunk = willChunk,
        estimatedChunks = estimatedChunks,
        maxChunkRequests = maxChunkRequests,
        willBreakCache = willBreakCache,
    )
}

/** 压缩 / 清空记录里展示的被覆盖原文条目。 */
data class ContextRecordMessagePreview(
    val nodeId: Uuid,
    val messageId: Uuid,
    val nodeIndex: Int,
    val role: MessageRole,
    val previewText: String,
)

/** 会话里一条压缩或清空检查点记录。 */
data class ContextCheckpointRecord(
    val nodeId: Uuid,
    val messageId: Uuid,
    val nodeIndex: Int,
    val createdAt: String,
    val isClear: Boolean,
    val summaryText: String,
    val meta: ContextCheckpointMetadata?,
    val rangeStartIndex: Int?,
    val rangeEndIndex: Int?,
    val rangeStartNodeId: Uuid?,
    val rangeEndNodeId: Uuid?,
    val coveredMessageCount: Int,
    val coveredPreviews: List<ContextRecordMessagePreview>,
    val isActive: Boolean,
    val laterCheckpointNodeIds: List<Uuid>,
    val supersededByNodeId: Uuid?,
)

private val PREVIEW_WHITESPACE = Regex("\\s+")

private fun messagePreviewSnippet(message: UIMessage): String {
    val text = message.toText().replace(PREVIEW_WHITESPACE, " ").trim()
    if (text.isNotEmpty()) return text.take(160)
    return when (val firstPart = message.parts.firstOrNull()) {
        is UIMessagePart.Tool -> "[Tool: ${firstPart.toolName}]"
        is UIMessagePart.ServerTool -> "[ServerTool: ${firstPart.toolName}]"
        is UIMessagePart.Document -> "[Document: ${firstPart.fileName.ifBlank { "file" }}]"
        is UIMessagePart.Image -> "[Image]"
        is UIMessagePart.Audio -> "[Audio]"
        is UIMessagePart.Video -> "[Video]"
        is UIMessagePart.Reasoning -> "[Reasoning]"
        else -> "[Message]"
    }
}

/** 列出当前会话里的全部压缩/清空检查点，按时间顺序（旧在前），并解析对应原文范围与后继关系。 */
internal fun listContextRecords(nodes: List<MessageNode>): List<ContextCheckpointRecord> {
    val checkpointIndices = nodes.indices.filter { nodes[it].currentMessage.isContextCheckpoint }
    if (checkpointIndices.isEmpty()) return emptyList()
    val checkpointIds = checkpointIndices.map { nodes[it].id }
    val nodeIndexById by lazy(LazyThreadSafetyMode.NONE) {
        buildMap { nodes.forEachIndexed { index, node -> putIfAbsent(node.id, index) } }
    }
    // 从原文重压时范围会重叠。按位置复用这一次快照的预览，避免把旧分支带到下一次查询。
    val previewByIndex = arrayOfNulls<ContextRecordMessagePreview>(checkpointIndices.last())
    val records = ArrayList<ContextCheckpointRecord>(checkpointIndices.size)
    var nextFromOriginal: Uuid? = null
    for (pos in checkpointIndices.indices.reversed()) {
        val cpIdx = checkpointIndices[pos]
        val cpNode = nodes[cpIdx]
        val cpMsg = cpNode.currentMessage
        val meta = cpMsg.checkpointMeta
        val prevCpIdx = if (pos > 0) checkpointIndices[pos - 1] else -1

        val startMetaIdx = meta?.rangeStartNodeId?.let { nodeIndexById[it] }?.takeIf { it < cpIdx }
        val endMetaIdx = meta?.rangeEndNodeId?.let { nodeIndexById[it] }?.takeIf { it < cpIdx }
        val range = when {
            meta?.kind == ContextCheckpointKind.CLEAR && meta.summarizedCount == 0 -> IntRange.EMPTY
            startMetaIdx != null && endMetaIdx != null && startMetaIdx <= endMetaIdx ->
                startMetaIdx..endMetaIdx
            meta?.fromOriginal == true -> 0 until cpIdx
            else -> (prevCpIdx + 1) until cpIdx
        }
        val previews = range.mapNotNull { idx ->
            val node = nodes[idx]
            val msg = node.currentMessage
            if (msg.isContextCheckpoint || msg.isNoticeOnly()) return@mapNotNull null
            previewByIndex[idx] ?: ContextRecordMessagePreview(
                nodeId = node.id,
                messageId = msg.id,
                nodeIndex = idx,
                role = msg.role,
                previewText = messagePreviewSnippet(msg),
            ).also { previewByIndex[idx] = it }
        }
        val laterIds = checkpointIds.subList(pos + 1, checkpointIds.size)
        records += ContextCheckpointRecord(
            nodeId = cpNode.id,
            messageId = cpMsg.id,
            nodeIndex = cpIdx,
            createdAt = cpMsg.createdAt.toString(),
            isClear = cpMsg.isClearContextCheckpoint,
            summaryText = if (cpMsg.isClearContextCheckpoint) "" else cpMsg.toText(),
            meta = meta,
            rangeStartIndex = previews.firstOrNull()?.nodeIndex,
            rangeEndIndex = previews.lastOrNull()?.nodeIndex,
            rangeStartNodeId = previews.firstOrNull()?.nodeId ?: meta?.rangeStartNodeId,
            rangeEndNodeId = previews.lastOrNull()?.nodeId ?: meta?.rangeEndNodeId,
            coveredMessageCount = if (previews.isNotEmpty()) previews.size else (meta?.summarizedCount ?: 0),
            coveredPreviews = previews,
            isActive = laterIds.isEmpty(),
            laterCheckpointNodeIds = laterIds,
            supersededByNodeId = nextFromOriginal ?: laterIds.firstOrNull(),
        )
        if (meta?.fromOriginal == true) nextFromOriginal = cpNode.id
    }
    records.reverse()
    return records
}

/** 会话非空且最后一条还不是「清空上下文」时才允许清空上下文。 */
internal fun canClearContext(nodes: List<MessageNode>): Boolean =
    nodes.isNotEmpty() && !nodes.last().currentMessage.isClearContextCheckpoint

/** 找出在 [messageId] 之后、会遮蔽它的所有检查点（按出现顺序）；改/删原文前提示用户。 */
internal fun affectedCheckpointsForMessage(nodes: List<MessageNode>, messageId: Uuid): List<MessageNode> {
    val idx = nodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
    if (idx < 0 || nodes[idx].currentMessage.isContextCheckpoint) return emptyList()
    return nodes.drop(idx + 1).filter { it.currentMessage.activeCheckpoint }
}

/** 撤销指定检查点（及可选的后续检查点）；找不到或不是检查点返回 null。 */
internal fun revokeCheckpointNodes(
    nodes: List<MessageNode>,
    checkpointNodeId: Uuid,
    cascadeLater: Boolean,
): Pair<List<MessageNode>, List<Uuid>>? {
    val idx = nodes.indexOfFirst { it.id == checkpointNodeId && it.currentMessage.isContextCheckpoint }
    if (idx < 0) return null
    val removedIds = buildList {
        add(checkpointNodeId)
        if (cascadeLater) {
            for (i in (idx + 1) until nodes.size) {
                if (nodes[i].currentMessage.isContextCheckpoint) add(nodes[i].id)
            }
        }
    }
    val removedSet = removedIds.toSet()
    return nodes.filterNot { it.id in removedSet } to removedIds
}

/** 上下文用量分项（各分项均由本地 `TokenCounter` 估算，总计若有真实用量则标明 `totalExact`）。 */
data class ContextUsageBreakdown(
    val totalTokens: Int,
    val totalExact: Boolean,
    val reportedContextTokens: Int?,
    val estimatedTotalTokens: Int,
    val contextLength: Int?,
    val inputBudgetTokens: Int?,
    val systemPromptTokens: Int,
    val memoryTokens: Int,
    val lorebookAndTavernTokens: Int,
    val toolsLocalTokens: Int,
    val toolsMcpTokens: Int,
    val toolsSkillsTokens: Int,
    val toolsWorkspaceTokens: Int,
    val historyCheckpointTokens: Int,
    val historyMessagesTokens: Int,
    val attachmentsTokens: Int,
    val draftTokens: Int,
    val toolsLocalCount: Int,
    val toolsMcpCount: Int,
    val toolsSkillsCount: Int,
    val toolsWorkspaceCount: Int,
    val historyMessageCount: Int,
    val hasActiveCheckpoint: Boolean,
    val attachmentCount: Int,
    val activeLorebookCount: Int,
    val memoryFileCount: Int,
    val codemodeManagedToolCount: Int = 0,
    val codemodeDeferredMcpCount: Int = 0,
)

internal fun estimateToolTokens(tool: Tool, model: Model, messages: List<UIMessage>): Int {
    val schemaTokens = tool.parameters()?.let { TokenCounter.count(Json.encodeToString(InputSchema.serializer(), it)) } ?: 0
    val promptText = tool.systemPrompt(model, messages)
    val promptTokens = if (promptText.isNotBlank()) TokenCounter.count(promptText) else 0
    return TokenCounter.count(tool.name) + TokenCounter.count(tool.description) + schemaTokens + 12 + promptTokens
}

internal fun estimateAttachmentPartTokens(
    part: UIMessagePart,
    readDocument: (UIMessagePart.Document) -> String,
): Int = when (part) {
    is UIMessagePart.Image, is UIMessagePart.Audio, is UIMessagePart.Video -> IMAGE_TOKEN_ESTIMATE
    is UIMessagePart.Document -> TokenCounter.count(readDocument(part)) + 16
    else -> 0
}

internal fun UIMessage.historyBodyEstimatedTokens(): Int = MessageTokenCache.historyBodyTokens(this)

internal fun estimateDraftPartsTokens(
    parts: List<UIMessagePart>,
    readDocument: (UIMessagePart.Document) -> String,
): Int {
    if (parts.isEmpty()) return 0
    var tokens = 0
    var hasContent = false
    parts.forEach { part ->
        when (part) {
            is UIMessagePart.Text -> if (part.text.isNotBlank()) {
                hasContent = true
                tokens += TokenCounter.count(part.text)
            }
            is UIMessagePart.Image, is UIMessagePart.Document, is UIMessagePart.Audio, is UIMessagePart.Video -> {
                hasContent = true
                tokens += estimateAttachmentPartTokens(part, readDocument)
            }
            else -> Unit
        }
    }
    return if (hasContent) tokens + MESSAGE_OVERHEAD_TOKENS else 0
}

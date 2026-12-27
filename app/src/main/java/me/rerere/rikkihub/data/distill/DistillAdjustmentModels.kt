package me.rerere.rikkihub.data.distill

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

object DistillAdjustmentErrorCodes {
    const val EMPTY_INSTRUCTION = "empty_instruction"
    const val EMPTY_SELECTION = "empty_selection"
    const val BOUNDARY_ONLY_SELECTION = "boundary_only_selection"
    const val NO_TARGET_BLOCKS = "no_target_blocks"
    const val ALL_TARGETS_LOCKED = "all_targets_locked"
    const val BLOCK_REVISION_CONFLICT = "block_revision_conflict"
    const val CANDIDATE_NOT_FOUND = "candidate_not_found"
    const val CANDIDATE_REVISION_CONFLICT = "candidate_revision_conflict"
    const val SELECTION_EXPAND_REQUIRED = "selection_expand_required"
    const val SOURCE_NEEDS_REVIEW = "source_needs_review"
    const val SOURCE_TEXT_UNAVAILABLE = "source_text_unavailable"
    const val SOURCE_DELETED = "source_deleted"
    const val NO_RELIABLE_SOURCE_SCOPE = "no_reliable_source_scope"
    const val WORK_NOT_FOUND = "work_not_found"
    const val WORK_NOT_STOPPABLE = "work_not_stoppable"
    const val WORK_NOT_RETRYABLE = "work_not_retryable"
}

@Serializable
enum class DistillAdjustmentWorkStatus {
    @SerialName("queued")
    QUEUED,

    @SerialName("running")
    RUNNING,

    @SerialName("stopping")
    STOPPING,

    @SerialName("stopped")
    STOPPED,

    @SerialName("completed")
    COMPLETED,

    @SerialName("failed")
    FAILED,

    @SerialName("needs_verification")
    NEEDS_VERIFICATION;

    val wireValue: String
        get() = name.lowercase()

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == STOPPING

    val isTerminal: Boolean
        get() = !isActive

    val canRetry: Boolean
        get() = this == FAILED || this == STOPPED || this == NEEDS_VERIFICATION

    companion object {
        fun fromWire(raw: String?): DistillAdjustmentWorkStatus = when (raw?.trim()?.lowercase()) {
            "queued" -> QUEUED
            "running" -> RUNNING
            "stopping" -> STOPPING
            "stopped" -> STOPPED
            "completed" -> COMPLETED
            "failed" -> FAILED
            else -> NEEDS_VERIFICATION
        }
    }
}

@Serializable
enum class DistillAdjustmentSourceStatus {
    @SerialName("ready")
    READY,

    @SerialName("ranges_need_review")
    RANGES_NEED_REVIEW,

    @SerialName("text_unavailable")
    TEXT_UNAVAILABLE,

    @SerialName("deleted")
    DELETED,

    @SerialName("no_reliable_scope")
    NO_RELIABLE_SCOPE,
}

@Serializable
data class DistillAdjustmentSegmentInput(
    val itemId: String = Uuid.random().toString(),
    val blockId: String,
    val baseBlockRevision: Long = 0L,
    val startOffset: Int,
    val endOffset: Int,
    val quote: String = "",
    val prefixContext: String = "",
    val suffixContext: String = "",
)

/** One numbered editable unit sent to the adjustment model (`part` is 1-based). */
@Serializable
data class DistillAdjustmentPartTarget(
    val part: Int,
    val itemId: String,
    val blockId: String,
    val blockKey: String? = null,
    val blockTitle: String,
    val baseBlockRevision: Long,
    /** Non-null for selection-mode segments; null for whole-block targets. */
    val startOffset: Int? = null,
    val endOffset: Int? = null,
    val editableText: String,
    val prefixContext: String = "",
    val suffixContext: String = "",
)

@Serializable
data class DistillAdjustmentSourceRef(
    val materialId: String? = null,
    val materialRevision: Long = 0L,
    val title: String,
    val status: DistillAdjustmentSourceStatus,
    val rangeSummary: String = "",
    val charCount: Int = 0,
    val ranges: List<DistillTextRange> = emptyList(),
    val textFile: String? = null,
)

@Serializable
data class DistillAdjustmentStartRequest(
    val operationId: String = Uuid.random().toString(),
    val styleId: String,
    val baseStyleRevision: Long,
    val scopeMode: DistillCandidateScopeMode = DistillCandidateScopeMode.FULL,
    val targetBlockIds: List<String> = emptyList(),
    val selection: DistillBlockSelection? = null,
    val segments: List<DistillAdjustmentSegmentInput> = emptyList(),
    val lockedBlockIds: List<String> = emptyList(),
    val instruction: String = "",
    val sourceMode: DistillCandidateSourceMode = DistillCandidateSourceMode.AUTO,
    val sourceMaterialIds: List<String> = emptyList(),
    /** Optional candidate being refined further; its effective content is frozen at start time. */
    val sourceCandidateId: String? = null,
    val expectedSourceCandidateRevision: Long? = null,
    val modelSelection: DistillModelSelection? = null,
    val expectedBlockRevisions: Map<String, Long> = emptyMap(),
)

@Serializable
data class DistillAdjustmentPreview(
    val styleId: String,
    val styleRevision: Long,
    val scopeMode: DistillCandidateScopeMode,
    val requestedSourceMode: DistillCandidateSourceMode,
    val effectiveSourceMode: DistillCandidateSourceMode,
    val targets: List<DistillAdjustmentPartTarget> = emptyList(),
    val lockedBlockIds: List<String> = emptyList(),
    val modelSelection: DistillModelSelection? = null,
    val modelErrorCode: String? = null,
    val sources: List<DistillAdjustmentSourceRef> = emptyList(),
    val sourceNotice: String? = null,
    val blockingErrorCode: String? = null,
    val canFallbackPromptOnly: Boolean = false,
)

/** Public DTO for a persisted AI-adjustment work item (no internal tokens or file paths). */
@Serializable
data class DistillAdjustmentWork(
    val workId: String,
    val styleId: String,
    val operationId: String,
    val seq: Long,
    val status: DistillAdjustmentWorkStatus,
    val scopeMode: DistillCandidateScopeMode,
    val requestedSourceMode: DistillCandidateSourceMode,
    val effectiveSourceMode: DistillCandidateSourceMode,
    val instruction: String = "",
    val lockedBlockIds: List<String> = emptyList(),
    val targetBlockIds: List<String> = emptyList(),
    val targetCount: Int = 0,
    val modelSelection: DistillModelSelection? = null,
    val sources: List<DistillAdjustmentSourceRef> = emptyList(),
    val sourceNotice: String? = null,
    val streamingPreviewText: String? = null,
    val candidateId: String? = null,
    val usage: DistillJobUsage = DistillJobUsage(),
    val inputReceiptStatus: DistillReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE,
    val agyNotices: DistillAgyNotices = DistillAgyNotices(),
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val finishedAt: Long? = null,
)

@Serializable
sealed interface DistillAdjustmentStartResult {
    @Serializable
    @SerialName("accepted")
    data class Accepted(
        val work: DistillAdjustmentWork,
        val reusedExisting: Boolean = false,
    ) : DistillAdjustmentStartResult

    @Serializable
    @SerialName("rejected")
    data class Rejected(
        val errorCode: String,
        val currentStyleRevision: Long? = null,
        val modelSelection: DistillModelSelection? = null,
        val sources: List<DistillAdjustmentSourceRef> = emptyList(),
        val canFallbackPromptOnly: Boolean = false,
        val currentCandidate: DistillCandidate? = null,
    ) : DistillAdjustmentStartResult
}

@Serializable
sealed interface DistillAdjustmentControlResult {
    @Serializable
    @SerialName("updated")
    data class Updated(
        val work: DistillAdjustmentWork,
    ) : DistillAdjustmentControlResult

    @Serializable
    @SerialName("rejected")
    data class Rejected(
        val errorCode: String,
        val work: DistillAdjustmentWork? = null,
    ) : DistillAdjustmentControlResult

    @Serializable
    @SerialName("not_found")
    data object NotFound : DistillAdjustmentControlResult
}

@Serializable
internal data class DistillAdjustmentCheckpoint(
    val workId: String,
    val styleId: String,
    val operationId: String,
    val seq: Long = 1L,
    val status: DistillAdjustmentWorkStatus = DistillAdjustmentWorkStatus.QUEUED,
    val baseStyleRevision: Long,
    val scopeMode: DistillCandidateScopeMode,
    val requestedSourceMode: DistillCandidateSourceMode,
    val effectiveSourceMode: DistillCandidateSourceMode,
    val instruction: String,
    val lockedBlockIds: List<String> = emptyList(),
    val frozenBlocks: List<DistillBlock> = emptyList(),
    val frozenOutputFormat: DistillOutputFormat? = null,
    val frozenTemplateSnapshot: DistillTemplate? = null,
    val targets: List<DistillAdjustmentPartTarget> = emptyList(),
    val modelSelection: DistillModelSelection? = null,
    val sources: List<DistillAdjustmentSourceRef> = emptyList(),
    val sourceNotice: String? = null,
    val sourceExcerptsText: String = "",
    val sourceCandidateId: String? = null,
    val sourceCandidateRevision: Long? = null,
    val streamingPreviewText: String? = null,
    val candidateId: String? = null,
    val usage: DistillJobUsage = DistillJobUsage(),
    val inputReceiptStatus: DistillReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE,
    val agyNotices: DistillAgyNotices = DistillAgyNotices(),
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val finishedAt: Long? = null,
) {
    fun toPublicWork(): DistillAdjustmentWork = DistillAdjustmentWork(
        workId = workId,
        styleId = styleId,
        operationId = operationId,
        seq = seq,
        status = status,
        scopeMode = scopeMode,
        requestedSourceMode = requestedSourceMode,
        effectiveSourceMode = effectiveSourceMode,
        instruction = instruction,
        lockedBlockIds = lockedBlockIds,
        targetBlockIds = targets.map { it.blockId }.distinct(),
        targetCount = targets.size,
        modelSelection = modelSelection,
        sources = sources.map { it.copy(textFile = null) },
        sourceNotice = sourceNotice,
        streamingPreviewText = streamingPreviewText,
        candidateId = candidateId,
        usage = usage,
        inputReceiptStatus = inputReceiptStatus,
        agyNotices = agyNotices,
        errorCode = errorCode,
        errorHttpStatus = errorHttpStatus,
        canRetryNonStream = canRetryNonStream,
        createdAt = createdAt,
        updatedAt = updatedAt,
        finishedAt = finishedAt,
    )
}

package me.rerere.rikkihub.data.distill

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

const val DISTILL_WORK_KIND_REFINE = DistillWorkKind.REFINE

object DistillRefineErrorCodes {
    const val MATERIAL_NOT_FOUND = "material_not_found"
    const val WORK_NOT_FOUND = "work_not_found"
    const val ITEM_NOT_FOUND = "item_not_found"
    const val SEQ_CONFLICT = "seq_conflict"
    const val MATERIAL_REVISION_CONFLICT = "material_revision_conflict"
    const val SUBSEQUENT_EDITS_CONFLICT = "subsequent_edits_conflict"
    const val NOTHING_TO_REFINE = "nothing_to_refine"
    const val NOTHING_TO_RESTORE = "nothing_to_restore"
    const val INVALID_RESPONSE = "invalid_response"
    const val WORK_ALREADY_COMPLETED = "work_already_completed"
    const val WORK_ACTIVE = "work_active"
}

@Serializable
enum class DistillRefineMode {
    /** Local heuristic suspect scan; sends only suspect segments with minimal neighboring lines. */
    @SerialName("suspects")
    SUSPECTS,

    /** Explicit opt-in full-book pass over the allowed scope in sequential resumable batches. */
    @SerialName("full")
    FULL,
}

@Serializable
enum class DistillRefineScope {
    /** Whole material text minus any excluded ranges. */
    @SerialName("all")
    ALL,

    /** Currently selected sections minus any excluded ranges. */
    @SerialName("selected")
    SELECTED,
}

@Serializable
enum class DistillRefineStatus {
    @SerialName("queued")
    QUEUED,

    @SerialName("running")
    RUNNING,

    @SerialName("pausing")
    PAUSING,

    @SerialName("paused")
    PAUSED,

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

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == PAUSING || this == STOPPING

    val isTerminal: Boolean
        get() = !isActive

    val canResume: Boolean
        get() = this == PAUSED || this == STOPPED || this == FAILED || this == NEEDS_VERIFICATION

    val canApplyItems: Boolean
        get() = !isActive
}

/** Strict category whitelist for AI refine proposals. Unknown categories are always rejected. */
@Serializable
enum class DistillRefineCategory(val wireValue: String) {
    /** Broken mid-sentence line wraps, stray inline spaces, or excessive blank lines. */
    @SerialName("whitespace_line_wrap")
    WHITESPACE_LINE_WRAP("whitespace_line_wrap"),

    /** Standalone page numbers or repeated running headers/footers mixed into text. */
    @SerialName("page_artifact")
    PAGE_ARTIFACT("page_artifact"),

    /** Leftover HTML/XML/BBCode tags, attributes, or broken markup entities. */
    @SerialName("residual_tag")
    RESIDUAL_TAG("residual_tag"),

    /** Leftover image or illustration placeholder markers. */
    @SerialName("image_placeholder")
    IMAGE_PLACEHOLDER("image_placeholder"),

    /** Unreadable garbled text; mark-only annotation, never auto-guessed or rewritten. */
    @SerialName("garbled_mark")
    GARBLED_MARK("garbled_mark");

    val markOnly: Boolean
        get() = this == GARBLED_MARK

    companion object {
        private val BY_WIRE: Map<String, DistillRefineCategory> = entries.associateBy { it.wireValue }

        fun fromWire(raw: String?): DistillRefineCategory? =
            raw?.trim()?.lowercase()?.let { BY_WIRE[it] }
    }
}

@Serializable
enum class DistillRefineItemDecision {
    @SerialName("pending")
    PENDING,

    @SerialName("accepted")
    ACCEPTED,

    @SerialName("ignored")
    IGNORED,
}

@Serializable
enum class DistillRefineRejectReason {
    @SerialName("disallowed_category")
    DISALLOWED_CATEGORY,

    @SerialName("unknown_segment")
    UNKNOWN_SEGMENT,

    @SerialName("empty_original")
    EMPTY_ORIGINAL,

    @SerialName("original_not_found")
    ORIGINAL_NOT_FOUND,

    @SerialName("ambiguous_match")
    AMBIGUOUS_MATCH,

    @SerialName("no_op")
    NO_OP,

    @SerialName("garbled_guess_rejected")
    GARBLED_GUESS_REJECTED,

    @SerialName("prose_modified")
    PROSE_MODIFIED,

    @SerialName("introduces_new_text")
    INTRODUCES_NEW_TEXT,

    @SerialName("non_noise_deletion")
    NON_NOISE_DELETION,

    @SerialName("whole_paragraph_deletion")
    WHOLE_PARAGRAPH_DELETION,

    @SerialName("cross_paragraph_deletion")
    CROSS_PARAGRAPH_DELETION,

    @SerialName("cross_section_boundary")
    CROSS_SECTION_BOUNDARY,

    @SerialName("conflicting_overlap")
    CONFLICTING_OVERLAP,

    @SerialName("excluded_range")
    EXCLUDED_RANGE,
}

@Serializable
data class DistillRefineBatch(
    val id: String,
    val orderIndex: Int,
    val firstTitle: String,
    val lastTitle: String,
    val segmentCount: Int,
    val charLength: Int,
    val tokens: Int,
    val status: DistillBatchStatus = DistillBatchStatus.PENDING,
    val itemCount: Int = 0,
    val rejectedCount: Int = 0,
    val usage: DistillJobUsage = DistillJobUsage(),
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
    val inputReceiptStatus: DistillReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE,
    val notices: DistillAgyNotices = DistillAgyNotices(),
)

/** One verified, locatable refine suggestion anchored to the baseline text coordinates. */
@Serializable
data class DistillRefineItem(
    val id: String = Uuid.random().toString(),
    val batchId: String,
    val segmentId: Int,
    val sectionIndex: Int,
    val sectionTitle: String,
    /** Half-open UTF-16 offset `[start, end)` in the baseline text file before refine. */
    val start: Int,
    val end: Int,
    val category: DistillRefineCategory,
    val markOnly: Boolean = category.markOnly,
    val original: String,
    /** Null for mark-only items ([DistillRefineCategory.GARBLED_MARK]). */
    val replacement: String? = null,
    val beforeContext: String = "",
    val afterContext: String = "",
    val reason: String = "",
    val decision: DistillRefineItemDecision = DistillRefineItemDecision.PENDING,
)

@Serializable
data class DistillRefineRejectedItem(
    val batchId: String,
    val segmentId: Int? = null,
    val rawCategory: String = "",
    val reason: DistillRefineRejectReason,
    val originalPreview: String = "",
)

@Serializable
data class DistillRefineEstimate(
    val styleId: String,
    val materialId: String,
    val materialRevision: Long,
    val materialTitle: String,
    val mode: DistillRefineMode,
    val scope: DistillRefineScope,
    val modelSelection: DistillModelSelection? = null,
    val modelErrorCode: String? = null,
    val capacity: DistillCapacity = DistillCapacity(),
    val totalChars: Int = 0,
    val scopedChars: Int = 0,
    val excludedChars: Int = 0,
    val effectiveRanges: List<DistillTextRange> = emptyList(),
    val suspectSegmentCount: Int = 0,
    val suspectReasonCounts: Map<String, Int> = emptyMap(),
    val plannedBatchCount: Int = 0,
    val plannedSegmentCount: Int = 0,
    val estimatedInputChars: Int = 0,
    val estimatedInputTokens: Int = 0,
    val nothingToCheck: Boolean = false,
)

/**
 * Client-safe status projection of a refine work item shared by mobile Compose and Web API.
 * Never carries disk file names/paths, API keys, or full book text.
 */
@Serializable
data class DistillRefineWork(
    val id: String,
    val styleId: String,
    val materialId: String,
    val materialTitle: String,
    val baseRevision: Long,
    val appliedRevision: Long? = null,
    val seq: Long,
    val mode: DistillRefineMode,
    val scope: DistillRefineScope,
    val status: DistillRefineStatus,
    val pauseRequested: Boolean = false,
    val stopRequested: Boolean = false,
    val modelSelection: DistillModelSelection = DistillModelSelection(),
    val transport: DistillTransportMode? = null,
    val effectiveRanges: List<DistillTextRange> = emptyList(),
    val totalChars: Int = 0,
    val scannedChars: Int = 0,
    val batches: List<DistillRefineBatch> = emptyList(),
    val items: List<DistillRefineItem> = emptyList(),
    val totalItemCount: Int = 0,
    val pendingItemCount: Int = 0,
    val acceptedItemCount: Int = 0,
    val ignoredItemCount: Int = 0,
    val markOnlyItemCount: Int = 0,
    val rejectedCount: Int = 0,
    val rejectedReasonCounts: Map<String, Int> = emptyMap(),
    val usage: DistillJobUsage = DistillJobUsage(),
    val notices: DistillAgyNotices = DistillAgyNotices(),
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
    val hasUnconfirmedBatch: Boolean = false,
    val canRestoreOriginal: Boolean = false,
    val restoredOriginal: Boolean = false,
    val inCurrentProcess: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val finishedAt: Long? = null,
)

// ---- Request parameters ----

@Serializable
data class DistillRefineEstimateParams(
    val styleId: String,
    val materialId: String,
    val mode: DistillRefineMode = DistillRefineMode.SUSPECTS,
    val scope: DistillRefineScope = DistillRefineScope.ALL,
    val modelOverride: DistillModelSelection? = null,
)

@Serializable
data class DistillRefineStartParams(
    val operationId: String = Uuid.random().toString(),
    val styleId: String,
    val materialId: String,
    val baseRevision: Long? = null,
    val mode: DistillRefineMode = DistillRefineMode.SUSPECTS,
    val scope: DistillRefineScope = DistillRefineScope.ALL,
    val modelOverride: DistillModelSelection? = null,
)

@Serializable
data class DistillRefineControlParams(
    val operationId: String = Uuid.random().toString(),
    val expectedSeq: Long? = null,
)

@Serializable
data class DistillRefineResumeParams(
    val operationId: String = Uuid.random().toString(),
    val expectedSeq: Long? = null,
    val modelOverride: DistillModelSelection? = null,
    val streamOverride: Boolean? = null,
    /** Must be explicitly true to resend a batch whose previous delivery outcome is unknown. */
    val resendUnconfirmed: Boolean = false,
)

@Serializable
data class DistillRefineItemActionParams(
    val operationId: String = Uuid.random().toString(),
    val itemId: String,
    val decision: DistillRefineItemDecision,
    val baseRevision: Long? = null,
    val expectedSeq: Long? = null,
)

@Serializable
data class DistillRefineBulkActionParams(
    val operationId: String = Uuid.random().toString(),
    val decision: DistillRefineItemDecision,
    val includeDecided: Boolean = false,
    val baseRevision: Long? = null,
    val expectedSeq: Long? = null,
)

@Serializable
data class DistillRefineRestoreParams(
    val operationId: String = Uuid.random().toString(),
    val baseRevision: Long? = null,
    val expectedSeq: Long? = null,
    /** Must be explicitly true to overwrite manual edits made after refine was applied. */
    val forceOverwrite: Boolean = false,
)

// ---- Results ----

sealed interface DistillRefineStartResult {
    data class Accepted(
        val work: DistillRefineWork,
        val reusedExisting: Boolean = false,
    ) : DistillRefineStartResult

    data class Rejected(
        val errorCode: String,
        val selectionSnapshot: DistillModelSelection? = null,
        val activeWork: DistillRefineWork? = null,
        val currentMaterialRevision: Long? = null,
    ) : DistillRefineStartResult
}

sealed interface DistillRefineActionResult {
    data class Updated(
        val work: DistillRefineWork,
        val material: DistillMaterial? = null,
        val reusedExisting: Boolean = false,
    ) : DistillRefineActionResult

    data class Conflict(
        val errorCode: String,
        val work: DistillRefineWork? = null,
        val currentMaterial: DistillMaterial? = null,
        val hasSubsequentEdits: Boolean = false,
    ) : DistillRefineActionResult

    data class Rejected(
        val errorCode: String,
        val work: DistillRefineWork? = null,
        val selectionSnapshot: DistillModelSelection? = null,
    ) : DistillRefineActionResult

    data class NotFound(
        val workId: String,
    ) : DistillRefineActionResult
}

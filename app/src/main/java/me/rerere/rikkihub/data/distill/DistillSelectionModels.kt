package me.rerere.rikkihub.data.distill

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** Error codes specific to AI material selection; shared codes remain in [DistillErrorCodes]. */
object DistillSelectionErrorCodes {
    const val WORK_NOT_FOUND = "selection_work_not_found"
    const val SELECTION_ALREADY_ACTIVE = "selection_already_active"
    const val EMPTY_QUERY = "selection_empty_query"
    const val INVALID_MATERIAL_MODE = "selection_invalid_material_mode"
    const val SEQ_CONFLICT = "selection_seq_conflict"
    const val INVALID_STATE = "selection_invalid_state"
    const val CANDIDATE_NOT_FOUND = "selection_candidate_not_found"
    const val RANGE_OUTSIDE_ALLOWED = "selection_range_outside_allowed"
    const val INVALID_SELECTOR_RESPONSE = "selection_invalid_selector_response"
    const val INVALID_DISTILL_RESPONSE = "selection_invalid_distill_response"
    const val NO_USABLE_TEXT = "selection_no_usable_text"
    const val UNCONFIRMED_STEP_PENDING = "selection_unconfirmed_step_pending"
    const val HANDOFF_FAILED = "selection_handoff_failed"
}

/** Review gate policy controlling when AI selection pauses for user confirmation. */
@Serializable
enum class DistillSelectionReviewMode {
    @SerialName("auto")
    AUTO,

    @SerialName("first_only")
    FIRST_ONLY,

    @SerialName("every_time")
    EVERY_TIME,
}

@Serializable
enum class DistillSelectionStatus {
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

    @SerialName("awaiting_review")
    AWAITING_REVIEW,

    @SerialName("needs_verification")
    NEEDS_VERIFICATION,

    @SerialName("needs_input")
    NEEDS_INPUT,

    @SerialName("ready")
    READY,

    @SerialName("handing_off")
    HANDING_OFF,

    @SerialName("handed_off")
    HANDED_OFF,

    @SerialName("failed")
    FAILED;

    val isActive: Boolean
        get() = this == RUNNING || this == PAUSING || this == STOPPING || this == HANDING_OFF

    val isTerminal: Boolean
        get() = this == HANDED_OFF || this == STOPPED || this == FAILED

    val needsAttention: Boolean
        get() = isActive ||
            this == PAUSED ||
            this == AWAITING_REVIEW ||
            this == NEEDS_VERIFICATION ||
            this == NEEDS_INPUT ||
            this == READY

    val isConfirmedReadyForDistill: Boolean
        get() = this == READY || this == HANDING_OFF || this == HANDED_OFF
}

@Serializable
enum class DistillSelectionPhase {
    @SerialName("searching")
    SEARCHING,

    @SerialName("reviewing")
    REVIEWING,

    @SerialName("reading")
    READING,

    @SerialName("followup_search")
    FOLLOWUP_SEARCH,

    @SerialName("finalizing")
    FINALIZING,

    @SerialName("done")
    DONE,
}

@Serializable
enum class DistillSelectionCandidateOrigin {
    @SerialName("search")
    SEARCH,

    @SerialName("followup_search")
    FOLLOWUP_SEARCH,

    @SerialName("expand")
    EXPAND,

    @SerialName("manual_focus")
    MANUAL_FOCUS,

    @SerialName("manual_added")
    MANUAL_ADDED,
}

@Serializable
enum class DistillSelectionCandidateStatus {
    @SerialName("pending_review")
    PENDING_REVIEW,

    @SerialName("approved")
    APPROVED,

    @SerialName("excluded")
    EXCLUDED,
}

@Serializable
enum class DistillSelectionExclusionOrigin {
    @SerialName("initial")
    INITIAL,

    @SerialName("rejected")
    REJECTED,

    @SerialName("shrunk")
    SHRUNK,

    @SerialName("manual")
    MANUAL,
}

@Serializable
enum class DistillSelectionReadVerification {
    @SerialName("unread")
    UNREAD,

    @SerialName("verified")
    VERIFIED,

    @SerialName("unverified")
    UNVERIFIED,
}

@Serializable
enum class DistillSelectionUnconfirmedKind {
    @SerialName("search_batch")
    SEARCH_BATCH,

    @SerialName("search_clarify")
    SEARCH_CLARIFY,

    @SerialName("distill_turn")
    DISTILL_TURN,
}

@Serializable
enum class DistillSelectionStaleReason {
    @SerialName("missing")
    MISSING,

    @SerialName("inactive")
    INACTIVE,

    @SerialName("revision_changed")
    REVISION_CHANGED,

    @SerialName("allowed_changed")
    ALLOWED_CHANGED,

    @SerialName("excluded_changed")
    EXCLUDED_CHANGED,

    @SerialName("purpose_changed")
    PURPOSE_CHANGED,

    @SerialName("text_unavailable")
    TEXT_UNAVAILABLE,
}

// ---- Requests ----

/** Request to preview or launch an AI material selection work. */
@Serializable
data class DistillSelectionStartRequest(
    val operationId: String = Uuid.random().toString(),
    val styleId: String,
    val baseStyleRevision: Long? = null,
    /** Ordered active materials seen by the caller; validated atomically against DB. */
    val materials: List<DistillMaterialRef>,
    /** `combined`, `separate`, or `assigned`. */
    val materialMode: String = "combined",
    val generalQuery: String = "",
    /** Optional per-block search queries keyed by stable block ID. */
    val blockQueries: Map<String, String> = emptyMap(),
    /** Selector model; null defaults to the resolved distill model. */
    val selectorModel: DistillModelSelection? = null,
    val distillModel: DistillModelSelection? = null,
    val reviewMode: DistillSelectionReviewMode = DistillSelectionReviewMode.AUTO,
    /** Explicit user-selected focus ranges keyed by materialId (always delivered & kept). */
    val focusRanges: Map<String, List<DistillTextRange>> = emptyMap(),
    /** When true, carries a material's `sampling.mode == "manual"` ranges as focus ranges. */
    val includeManualSamplingAsFocus: Boolean = false,
    // Downstream distillation parameters frozen at selection start.
    val targetMode: DistillExtractTargetMode? = null,
    val selectedBlockIds: List<String>? = null,
    val templateIdOverride: String? = null,
    val templateOverride: DistillTemplate? = null,
    val outputFormatOverride: DistillOutputFormat? = null,
    val blockOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
    val supplementOverride: String? = null,
    val batchOptions: DistillBatchOptions = DistillBatchOptions(),
    val autoHandoff: Boolean = true,
)

@Serializable
data class DistillSelectionCandidateAdjustment(
    val candidateId: String,
    val start: Int,
    val end: Int,
)

@Serializable
data class DistillSelectionManualAdd(
    val materialId: String,
    val start: Int,
    val end: Int,
    val blockId: String? = null,
    val isFocus: Boolean = true,
    val note: String = "",
)

/**
 * Review edits and/or confirmation action submitted from phone or web.
 * Shrinking a candidate automatically adds the trimmed-off regions to the work's exclusions.
 */
@Serializable
data class DistillSelectionReviewAction(
    val operationId: String = Uuid.random().toString(),
    val expectedSeq: Long? = null,
    /** When null and [confirmAndContinue] is true, approves all remaining non-excluded pending items. */
    val approveIds: List<String>? = null,
    val excludeIds: List<String> = emptyList(),
    val adjustments: List<DistillSelectionCandidateAdjustment> = emptyList(),
    val focusIds: List<String> = emptyList(),
    val unfocusIds: List<String> = emptyList(),
    val manualAdditions: List<DistillSelectionManualAdd> = emptyList(),
    /** Switch future rounds to automatic without reversing any existing exclusions. */
    val switchToAuto: Boolean = false,
    val confirmAndContinue: Boolean = true,
)

/** Explicit user action to resume a paused, failed, or needs-verification selection work. */
@Serializable
data class DistillSelectionResumeRequest(
    val operationId: String = Uuid.random().toString(),
    val expectedSeq: Long? = null,
    /** Must be true to resend an unconfirmed in-flight step (user accepts possible double billing). */
    val resendUnconfirmed: Boolean = false,
    /** Skip the unconfirmed step and continue with remaining work instead of resending it. */
    val skipUnconfirmed: Boolean = false,
    /** Optional in-place replacement selector model (or streamOverride = false). */
    val selectorModelOverride: DistillModelSelection? = null,
    /** Optional in-place replacement distill model (or streamOverride = false). */
    val distillModelOverride: DistillModelSelection? = null,
)

/** Refine queries or add manual passages when paused, awaiting review, stopped, or needing input. */
@Serializable
data class DistillSelectionUpdateQueryRequest(
    val operationId: String = Uuid.random().toString(),
    val expectedSeq: Long? = null,
    val generalQuery: String? = null,
    val blockQueries: Map<String, String>? = null,
    val manualAdditions: List<DistillSelectionManualAdd> = emptyList(),
)

/** Stop further search/reading and freeze currently usable passages to hand off to distillation. */
@Serializable
data class DistillSelectionProceedRequest(
    val operationId: String = Uuid.random().toString(),
    val expectedSeq: Long? = null,
    /** Optional refreshed style revision when retrying a handoff after style edits. */
    val baseStyleRevision: Long? = null,
    val autoHandoff: Boolean = true,
)

/** Reuse a prior completed selection work on the same style, re-selecting only stale sources. */
@Serializable
data class DistillSelectionReuseRequest(
    val operationId: String = Uuid.random().toString(),
    val sourceWorkId: String,
    val baseStyleRevision: Long? = null,
    val materials: List<DistillMaterialRef>,
    val selectorModel: DistillModelSelection? = null,
    val distillModel: DistillModelSelection? = null,
    val reviewMode: DistillSelectionReviewMode? = null,
    val autoHandoff: Boolean = true,
)

// ---- Public Previews, State & Audit DTOs (never expose disk paths or API keys) ----

@Serializable
data class DistillSelectionPreviewSource(
    val materialId: String,
    val revision: Long,
    val title: String,
    val allowedChars: Int,
    val excludedRangeCount: Int,
    val focusChars: Int,
    val blockIds: List<String> = emptyList(),
    val textAvailable: Boolean,
)

@Serializable
data class DistillSelectionPreview(
    val styleId: String,
    val materialMode: String,
    val reviewMode: DistillSelectionReviewMode,
    val selectorModel: DistillModelSelection,
    val selectorModelReady: Boolean,
    val selectorErrorCode: String? = null,
    val distillModel: DistillModelSelection,
    val distillModelReady: Boolean,
    val distillErrorCode: String? = null,
    val generalQuery: String,
    val blockQueries: Map<String, String> = emptyMap(),
    val sources: List<DistillSelectionPreviewSource> = emptyList(),
    val uncoveredBlockIds: List<String> = emptyList(),
    val validationErrorCode: String? = null,
)

@Serializable
data class DistillSelectionSourceSummary(
    val materialId: String,
    val revision: Long,
    val title: String,
    val charLength: Int,
    val allowedChars: Int,
    val excludedChars: Int,
    val focusChars: Int,
    val searchedChars: Int,
    val candidateCount: Int,
    val approvedCount: Int,
    val excludedCount: Int,
    val verifiedReadChars: Int,
    val unverifiedReadChars: Int,
    val finalChars: Int,
    val blockIds: List<String> = emptyList(),
)

@Serializable
data class DistillSelectionSearchRoundSummary(
    val roundIndex: Int,
    val origin: DistillSelectionCandidateOrigin,
    val blockId: String? = null,
    val query: String,
    val totalBatches: Int,
    val completedBatches: Int,
    val failedBatches: Int,
    val unconfirmedBatches: Int,
    val hitCount: Int,
    val newHitCount: Int,
    val usage: DistillJobUsage = DistillJobUsage(),
)

/**
 * One selectable candidate passage. Never carries raw body text in polling state; clients read text
 * on demand via [DistillSelectionService.readCandidateText].
 */
@Serializable
data class DistillSelectionCandidate(
    val id: String,
    val materialId: String,
    val materialTitle: String,
    val blockId: String? = null,
    val sectionIndex: Int,
    val sectionTitle: String,
    val range: DistillTextRange,
    val charLength: Int,
    val description: String = "",
    val reasons: List<String> = emptyList(),
    val origin: DistillSelectionCandidateOrigin,
    val status: DistillSelectionCandidateStatus,
    val isFocus: Boolean = false,
    val roundIndex: Int = 0,
    val readVerification: DistillSelectionReadVerification = DistillSelectionReadVerification.UNREAD,
)

@Serializable
data class DistillSelectionExclusion(
    val materialId: String,
    val range: DistillTextRange,
    val origin: DistillSelectionExclusionOrigin,
)

@Serializable
data class DistillSelectionReadRecord(
    val turnIndex: Int,
    val materialId: String,
    val blockId: String? = null,
    val candidateIds: List<String> = emptyList(),
    val ranges: List<DistillTextRange> = emptyList(),
    val charLength: Int,
    val receiptStatus: DistillReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE,
    val verification: DistillSelectionReadVerification = DistillSelectionReadVerification.VERIFIED,
)

@Serializable
data class DistillSelectionFinalRange(
    val materialId: String,
    val blockId: String? = null,
    val ranges: List<DistillTextRange> = emptyList(),
    val charLength: Int,
)

@Serializable
data class DistillSelectionProgress(
    val totalSearchBatches: Int = 0,
    val completedSearchBatches: Int = 0,
    val searchedChapters: Int = 0,
    val totalChapters: Int = 0,
    val candidateCount: Int = 0,
    val pendingReviewCount: Int = 0,
    val approvedCount: Int = 0,
    val excludedCount: Int = 0,
    val readPassageCount: Int = 0,
    val verifiedReadChars: Int = 0,
    val unverifiedReadChars: Int = 0,
    val finalChars: Int = 0,
    val readTurnsCompleted: Int = 0,
    val followupSearchRounds: Int = 0,
)

@Serializable
data class DistillSelectionUnconfirmedStep(
    val kind: DistillSelectionUnconfirmedKind,
    val stepId: String,
    val materialId: String? = null,
    val materialTitle: String? = null,
    val blockId: String? = null,
    val label: String = "",
    val errorCode: String? = null,
)

@Serializable
data class DistillSelectionHandoffItem(
    val materialId: String,
    val styleId: String? = null,
    val jobId: String? = null,
    val errorCode: String? = null,
    val reusedExisting: Boolean = false,
)

/** Complete observable state of an AI selection work for phone UI and web API. */
@Serializable
data class DistillSelectionState(
    val workId: String,
    val styleId: String,
    val seq: Long,
    val status: DistillSelectionStatus,
    val phase: DistillSelectionPhase,
    val reviewMode: DistillSelectionReviewMode,
    val materialMode: String,
    val generalQuery: String,
    val blockQueries: Map<String, String> = emptyMap(),
    val selectorModel: DistillModelSelection,
    val distillModel: DistillModelSelection,
    val pauseRequested: Boolean = false,
    val stopRequested: Boolean = false,
    val autoHandoff: Boolean = true,
    val inCurrentProcess: Boolean = false,
    val sources: List<DistillSelectionSourceSummary> = emptyList(),
    val searchRounds: List<DistillSelectionSearchRoundSummary> = emptyList(),
    val candidates: List<DistillSelectionCandidate> = emptyList(),
    val exclusions: List<DistillSelectionExclusion> = emptyList(),
    val readRecords: List<DistillSelectionReadRecord> = emptyList(),
    val finalRanges: List<DistillSelectionFinalRange> = emptyList(),
    val insufficientBlockIds: List<String> = emptyList(),
    val progress: DistillSelectionProgress = DistillSelectionProgress(),
    val selectorUsage: DistillJobUsage = DistillJobUsage(),
    val distillUsage: DistillJobUsage = DistillJobUsage(),
    val totalUsage: DistillJobUsage = DistillJobUsage(),
    val unconfirmedStep: DistillSelectionUnconfirmedStep? = null,
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
    val downstreamOperationId: String? = null,
    val downstreamJobs: List<DistillSelectionHandoffItem> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

@Serializable
data class DistillSelectionTextSegment(
    val range: DistillTextRange,
    val text: String,
    val sectionTitle: String = "",
)

/** On-demand text read for a candidate or allowed range, split at exclusion gaps. */
@Serializable
data class DistillSelectionTextSlice(
    val workId: String,
    val materialId: String,
    val candidateId: String? = null,
    val segments: List<DistillSelectionTextSegment> = emptyList(),
    val hasGaps: Boolean = false,
)

@Serializable
data class DistillSelectionStaleSource(
    val materialId: String,
    val title: String,
    val frozenRevision: Long,
    val currentRevision: Long? = null,
    val reasons: List<DistillSelectionStaleReason>,
)

@Serializable
data class DistillSelectionReuseReport(
    val workId: String,
    val styleId: String,
    val reusable: Boolean,
    val validMaterialIds: List<String> = emptyList(),
    val staleSources: List<DistillSelectionStaleSource> = emptyList(),
)

// ---- Service Return Envelopes ----

sealed interface DistillSelectionStartResult {
    data class Accepted(
        val state: DistillSelectionState,
        val reusedExisting: Boolean = false,
    ) : DistillSelectionStartResult

    data class Rejected(
        val errorCode: String,
        val selectorModel: DistillModelSelection? = null,
        val distillModel: DistillModelSelection? = null,
        val activeWorkId: String? = null,
        val currentStyleRevision: Long? = null,
        val currentMaterials: List<DistillMaterialRef> = emptyList(),
    ) : DistillSelectionStartResult
}

sealed interface DistillSelectionActionResult {
    data class Updated(
        val state: DistillSelectionState,
        val reusedExisting: Boolean = false,
    ) : DistillSelectionActionResult

    data class Conflict(
        val current: DistillSelectionState,
        val errorCode: String = DistillSelectionErrorCodes.SEQ_CONFLICT,
    ) : DistillSelectionActionResult

    data class Rejected(
        val errorCode: String,
        val current: DistillSelectionState? = null,
    ) : DistillSelectionActionResult

    data class NotFound(val workId: String) : DistillSelectionActionResult
}

// ---- Internal Persisted Checkpoint Schema (stored in distill_work payloadBlobId) ----

@Serializable
internal data class DistillSelectionSegmentRef(
    val segId: Int,
    val start: Int,
    val end: Int,
    val sectionIndex: Int,
)

@Serializable
internal enum class DistillSelectionBatchStatus {
    @SerialName("pending")
    PENDING,

    @SerialName("running")
    RUNNING,

    @SerialName("done")
    DONE,

    @SerialName("failed")
    FAILED,

    @SerialName("unconfirmed")
    UNCONFIRMED,

    @SerialName("skipped")
    SKIPPED,
}

@Serializable
internal data class DistillSelectionPendingClarifyItem(
    val rawFirst: Int? = null,
    val rawLast: Int? = null,
    val description: String = "",
    val reason: String = "",
) {
    val key: String get() = "${rawFirst ?: "?"}-${rawLast ?: "?"}"
}

@Serializable
internal data class DistillSelectionSearchBatch(
    val id: String,
    val roundIndex: Int,
    val materialId: String,
    val blockId: String? = null,
    val query: String,
    val segments: List<DistillSelectionSegmentRef>,
    val status: DistillSelectionBatchStatus = DistillSelectionBatchStatus.PENDING,
    val hitCount: Int = 0,
    val newHitCount: Int = 0,
    val clarifiedInvalidIds: List<String> = emptyList(),
    val usage: DistillJobUsage = DistillJobUsage(),
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val mainSearchDone: Boolean = false,
    val clarifyStatus: DistillSelectionBatchStatus? = null,
    val pendingClarifyItems: List<DistillSelectionPendingClarifyItem> = emptyList(),
)

@Serializable
internal data class DistillSelectionSearchRound(
    val roundIndex: Int,
    val origin: DistillSelectionCandidateOrigin,
    val blockId: String? = null,
    val query: String,
    val requestedByDistill: Boolean = false,
)

@Serializable
internal data class DistillSelectionFrozenSource(
    val materialId: String,
    val revision: Long,
    val title: String,
    /** Internal immutable store name; never exposed in public DTOs. */
    val textFile: String,
    val charLength: Int,
    val sections: List<DistillMaterialSection>,
    val blockIds: List<String> = emptyList(),
    /** Selected chapters minus initial material exclusions at freeze time. */
    val allowed: List<DistillTextRange>,
    /** Initial material exclusions recorded at freeze time. */
    val initialExcluded: List<DistillTextRange> = emptyList(),
    /** User-confirmed focus ranges (always intersected with allowed minus exclusions). */
    val focusRanges: List<DistillTextRange> = emptyList(),
)

@Serializable
internal data class DistillSelectionFrozenJobParams(
    val targetMode: DistillExtractTargetMode? = null,
    val selectedBlockIds: List<String>? = null,
    val expectedBlocks: List<DistillExpectedBlock> = emptyList(),
    val templateIdOverride: String? = null,
    val templateOverride: DistillTemplate? = null,
    val outputFormatOverride: DistillOutputFormat? = null,
    val blockOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
    val supplementOverride: String? = null,
    val batchOptions: DistillBatchOptions = DistillBatchOptions(),
)

@Serializable
internal data class DistillSelectionPendingDelivery(
    val materialId: String,
    val blockId: String? = null,
    val candidateIds: List<String> = emptyList(),
    val ranges: List<DistillTextRange> = emptyList(),
    val isFocus: Boolean = false,
)

@Serializable
internal data class DistillSelectionDistillTurn(
    val turnIndex: Int,
    val catalogPage: Int = 1,
    val deliveries: List<DistillSelectionPendingDelivery> = emptyList(),
    val status: DistillSelectionBatchStatus = DistillSelectionBatchStatus.PENDING,
    val requestedReadSummary: String = "",
    val receiptStatus: DistillReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE,
    val usage: DistillJobUsage = DistillJobUsage(),
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
)

@Serializable
internal data class DistillSelectionCheckpoint(
    val workId: String,
    val styleId: String,
    val targetStyleRevision: Long,
    val restoreGeneration: String,
    val processToken: String = "",
    val requestFingerprint: String = "",
    val status: DistillSelectionStatus = DistillSelectionStatus.RUNNING,
    val phase: DistillSelectionPhase = DistillSelectionPhase.SEARCHING,
    val reviewMode: DistillSelectionReviewMode = DistillSelectionReviewMode.AUTO,
    val materialMode: String = "combined",
    val generalQuery: String = "",
    val blockQueries: Map<String, String> = emptyMap(),
    val selectorModel: DistillModelSelection = DistillModelSelection(),
    val distillModel: DistillModelSelection = DistillModelSelection(),
    val autoHandoff: Boolean = true,
    val pauseRequested: Boolean = false,
    val stopRequested: Boolean = false,
    val initialReviewCompleted: Boolean = false,
    val nextCandidateNumber: Int = 1,
    val nextRoundIndex: Int = 1,
    val nextTurnIndex: Int = 1,
    val currentCatalogPage: Int = 1,
    val focusDelivered: Boolean = false,
    val sources: List<DistillSelectionFrozenSource> = emptyList(),
    val frozenJobParams: DistillSelectionFrozenJobParams = DistillSelectionFrozenJobParams(),
    val searchRounds: List<DistillSelectionSearchRound> = emptyList(),
    val searchBatches: List<DistillSelectionSearchBatch> = emptyList(),
    val candidates: List<DistillSelectionCandidate> = emptyList(),
    val exclusions: List<DistillSelectionExclusion> = emptyList(),
    /** Ranges confirmed delivered & processed per (materialId, blockId?). */
    val readRecords: List<DistillSelectionReadRecord> = emptyList(),
    /** Queued passages waiting to be delivered to the distill model. */
    val pendingDeliveries: List<DistillSelectionPendingDelivery> = emptyList(),
    /** Current or historical distill reading turns (never embeds excluded text). */
    val distillTurns: List<DistillSelectionDistillTurn> = emptyList(),
    /** Non-excluded past distill requests tracked to prevent duplicate loops. */
    val executedSearchKeys: List<String> = emptyList(),
    val rejectedInvalidCandidateIds: List<String> = emptyList(),
    val consecutiveNoProgressTurns: Int = 0,
    /** Frozen final ranges written once selection is confirmed complete. */
    val finalRanges: List<DistillSelectionFinalRange> = emptyList(),
    val insufficientBlockIds: List<String> = emptyList(),
    val selectorUsage: DistillJobUsage = DistillJobUsage(),
    val distillUsage: DistillJobUsage = DistillJobUsage(),
    val unconfirmedStep: DistillSelectionUnconfirmedStep? = null,
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
    val downstreamOperationId: String = "",
    val downstreamJobs: List<DistillSelectionHandoffItem> = emptyList(),
    val appliedOperationIds: List<String> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

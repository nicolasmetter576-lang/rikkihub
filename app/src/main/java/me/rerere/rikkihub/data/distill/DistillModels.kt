package me.rerere.rikkihub.data.distill

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
enum class DistillExtractScopeMode {
    @SerialName("full")
    FULL,

    @SerialName("selection")
    SELECTION,
}

@Serializable
enum class DistillExtractTargetMode {
    @SerialName("full")
    FULL,

    @SerialName("partial")
    PARTIAL,
}

@Serializable
enum class DistillLibrarySort {
    @SerialName("recently_updated")
    RECENTLY_UPDATED,

    @SerialName("manual_order")
    MANUAL_ORDER,

    @SerialName("created_desc")
    CREATED_DESC,

    @SerialName("name_asc")
    NAME_ASC,
}

@Serializable
enum class DistillVersionKind {
    @SerialName("manual")
    MANUAL,

    @SerialName("finalized")
    FINALIZED,

    @SerialName("before_adopt")
    BEFORE_ADOPT,

    @SerialName("before_restore")
    BEFORE_RESTORE,

    @SerialName("initial_extract")
    INITIAL_EXTRACT,

    @SerialName("auto")
    AUTO,
}

@Serializable
enum class DistillJobStatus {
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

    @SerialName("partial")
    PARTIAL,

    @SerialName("truncated")
    TRUNCATED,

    @SerialName("failed")
    FAILED,

    @SerialName("needs_verification")
    NEEDS_VERIFICATION;

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == PAUSING || this == STOPPING

    val isTerminal: Boolean
        get() = !isActive

    val needsAttention: Boolean
        get() = isActive || this == PAUSED || this == NEEDS_VERIFICATION
}

@Serializable
enum class DistillReceiptStatus {
    @SerialName("not_applicable")
    NOT_APPLICABLE,

    @SerialName("verified_full")
    VERIFIED_FULL,

    @SerialName("partial")
    PARTIAL,

    @SerialName("zero")
    ZERO,

    @SerialName("unverified")
    UNVERIFIED,
}

@Serializable
enum class DistillUsageState {
    @SerialName("complete")
    COMPLETE,

    @SerialName("partial")
    PARTIAL,

    @SerialName("zero")
    ZERO,

    @SerialName("unknown")
    UNKNOWN,
}

@Serializable
enum class DistillCandidateStatus {
    @SerialName("pending")
    PENDING,

    @SerialName("incomplete")
    INCOMPLETE,

    @SerialName("partially_adopted")
    PARTIALLY_ADOPTED,

    @SerialName("adopted")
    ADOPTED,

    @SerialName("discarded")
    DISCARDED,
}

@Serializable
enum class DistillCandidateMatchKind {
    @SerialName("matched")
    MATCHED,

    @SerialName("duplicate")
    DUPLICATE,

    @SerialName("unknown_heading")
    UNKNOWN_HEADING,

    @SerialName("extra_note")
    EXTRA_NOTE,

    @SerialName("bare_text")
    BARE_TEXT,
}

@Serializable
enum class DistillOperationStatus {
    @SerialName("pending")
    PENDING,

    @SerialName("applied")
    APPLIED,

    @SerialName("conflict")
    CONFLICT,

    @SerialName("failed")
    FAILED,

    @SerialName("expired")
    EXPIRED,

    @SerialName("superseded")
    SUPERSEDED,
}

/** Half-open UTF-16 offset range `[start, end)`. */
@Serializable
data class DistillTextRange(
    val start: Int,
    val end: Int,
) {
    val min: Int get() = minOf(start, end)
    val max: Int get() = maxOf(start, end)
    val length: Int get() = (max - min).coerceAtLeast(0)
    val isEmpty: Boolean get() = start == end

    fun normalized(): DistillTextRange = DistillTextRange(min, max)
}

/**
 * Selection anchored by source version, optional block ID, and UTF-16 half-open `[startOffset, endOffset)`.
 */
@Serializable
data class DistillTextSelection(
    val sourceId: String,
    val sourceVersion: Long,
    val startOffset: Int,
    val endOffset: Int,
    val blockId: String? = null,
) {
    val minOffset: Int get() = minOf(startOffset, endOffset)
    val maxOffset: Int get() = maxOf(startOffset, endOffset)
    val length: Int get() = (maxOffset - minOffset).coerceAtLeast(0)
    val isEmpty: Boolean get() = startOffset == endOffset

    fun normalized(): DistillTextSelection = copy(startOffset = minOffset, endOffset = maxOffset)
}

@Serializable
data class DistillSourceAttribution(
    val workTitle: String = "",
    val author: String = "",
)

/** Non-sensitive model & provider configuration remembered per style, config, or job. */
@Serializable
data class DistillModelSelection(
    val providerId: String? = null,
    val providerType: String? = null,
    val providerName: String? = null,
    val modelId: String? = null,
    val modelName: String? = null,
    val thinkingEffort: String? = null,
    val streamOverride: Boolean? = null,
)

@Serializable
data class DistillJobUsage(
    val promptTokens: Long? = null,
    val completionTokens: Long? = null,
    val cachedTokens: Long? = null,
    val totalTokens: Long? = null,
    val state: DistillUsageState = DistillUsageState.UNKNOWN,
) {
    operator fun plus(other: DistillJobUsage): DistillJobUsage = DistillJobUsage(
        promptTokens = sum(promptTokens, other.promptTokens),
        completionTokens = sum(completionTokens, other.completionTokens),
        cachedTokens = sum(cachedTokens, other.cachedTokens),
        totalTokens = sum(totalTokens, other.totalTokens),
        state = if (state == other.state) state else DistillUsageState.PARTIAL,
    )

    private fun sum(a: Long?, b: Long?): Long? = if (a == null && b == null) null else (a ?: 0L) + (b ?: 0L)
}

@Serializable
data class DistillExpectedBlock(
    val blockId: String,
    val key: String? = null,
    val title: String,
    val shortIndex: Int,
)

@Serializable
data class DistillBlockOrigin(
    val templateBlockId: String? = null,
    val sourceStyleId: String? = null,
    val sourceStyleName: String = "",
    val sourceBlockId: String? = null,
)

/**
 * A single style block. Identity is always immutable [id]; [key] holds one of
 * [DistillBlockKey.BUILT_IN_KEYS] for built-in slots or null for custom blocks.
 */
@Serializable
data class DistillBlock(
    val id: String = Uuid.random().toString(),
    val key: String? = null,
    val title: String,
    val content: String = "",
    val enabled: Boolean = true,
    val orderIndex: Int = 0,
    val formatOverride: DistillBlockFormatOverride? = null,
    val origin: DistillBlockOrigin? = null,
    val revision: Long = 1L,
    val updatedAt: Long = 0L,
) {
    fun toFormatInput(): DistillFormatBlockInput = DistillFormatBlockInput(
        blockId = id,
        blockKey = key,
        title = title,
        content = content,
        enabled = enabled,
        formatOverride = formatOverride,
    )

    fun toEditableBlock(): DistillEditableBlock = DistillEditableBlock(
        blockId = id,
        key = key,
        title = title,
        content = content,
        enabled = enabled,
    )
}

@Serializable
data class DistillBlockSummary(
    val id: String,
    val key: String? = null,
    val title: String,
    val enabled: Boolean = true,
    val orderIndex: Int = 0,
    val hasContent: Boolean = false,
    val contentLength: Int = 0,
    val preview: String = "",
    val origin: DistillBlockOrigin? = null,
    val revision: Long = 1L,
)

@Serializable
data class DistillSource(
    val id: String,
    val styleId: String,
    val version: Long = 1L,
    val title: String = "",
    val content: String = "",
    val charLength: Int = 0,
    val sha256: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/** Lightweight job status attached to library cards and style detail views. */
@Serializable
data class DistillJobBrief(
    val jobId: String,
    val styleId: String,
    val attempt: Int,
    val seq: Long,
    val status: DistillJobStatus,
    val pauseRequested: Boolean = false,
    val stopRequested: Boolean = false,
    val inputReceiptStatus: DistillReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE,
    val outputConfirmed: Boolean = false,
    val errorCode: String? = null,
    val updatedAt: Long = 0L,
)

/** Lightweight library list row; never carries full block bodies or full source text. */
@Serializable
data class DistillStyleSummary(
    val id: String,
    val revision: Long,
    val name: String,
    val summary: String,
    val effectiveSummary: String,
    val sourceMeta: List<DistillSourceAttribution> = emptyList(),
    val tags: List<String> = emptyList(),
    val favorite: Boolean = false,
    val manualOrder: Long = 0L,
    val coverId: String? = null,
    val blocks: List<DistillBlockSummary> = emptyList(),
    val finalizedVersionId: String? = null,
    val finalizedBlockVersions: Map<String, String> = emptyMap(),
    val hasUnfinalizedChanges: Boolean = false,
    val hasSourceText: Boolean = false,
    val hasStyleContent: Boolean = false,
    val activeJob: DistillJobBrief? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/** Full editable style record with reconstructed block content and optional source content. */
@Serializable
data class DistillStyleDetail(
    val id: String,
    val revision: Long,
    val name: String,
    val summary: String,
    val effectiveSummary: String,
    val sourceMeta: List<DistillSourceAttribution> = emptyList(),
    val tags: List<String> = emptyList(),
    val favorite: Boolean = false,
    val manualOrder: Long = 0L,
    val coverId: String? = null,
    val blocks: List<DistillBlock> = emptyList(),
    val source: DistillSource? = null,
    val selection: DistillTextSelection? = null,
    val templateId: String = DistillTemplate.BUILTIN_BRIEF_ID,
    val templateSnapshot: DistillTemplate? = null,
    val outputFormat: DistillOutputFormat? = null,
    val supplementText: String = "",
    val modelConfig: DistillModelSelection? = null,
    val selectedBlockIds: List<String>? = null,
    val extractScopeMode: DistillExtractScopeMode = DistillExtractScopeMode.FULL,
    val extractTargetMode: DistillExtractTargetMode = DistillExtractTargetMode.FULL,
    val finalizedVersionId: String? = null,
    val finalizedBlockVersions: Map<String, String> = emptyMap(),
    val hasUnfinalizedChanges: Boolean = false,
    val activeJob: DistillJobBrief? = null,
    val pendingCandidateCount: Int = 0,
    val versionCount: Int = 0,
    val deletedAt: Long? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    /** 炼丹炉出的稿，尚未存入文风库。 */
    val unfiled: Boolean = false,
)

@Serializable
data class DistillLibraryQuery(
    val searchQuery: String = "",
    val tag: String? = null,
    val favoriteOnly: Boolean = false,
    val blockKeyFilter: String? = null,
    val blockTitleFilter: String? = null,
    val sortBy: DistillLibrarySort = DistillLibrarySort.RECENTLY_UPDATED,
)

@Serializable
data class DistillVersionSummary(
    val id: String,
    val styleId: String,
    val versionNumber: Int,
    val name: String = "",
    val kind: DistillVersionKind,
    val isFinalized: Boolean = false,
    val finalizedBlockIds: List<String>? = null,
    val coverId: String? = null,
    val sourceJobId: String? = null,
    val createdAt: Long = 0L,
)

/** Immutable snapshot body stored chunked in Room. */
@Serializable
data class DistillVersionSnapshot(
    val name: String = "",
    val summary: String = "",
    val sourceMeta: List<DistillSourceAttribution> = emptyList(),
    val tags: List<String> = emptyList(),
    val coverId: String? = null,
    val blocks: List<DistillBlock> = emptyList(),
    /** Frozen rendered texts keyed by blockId at finalize/snapshot time. */
    val renderedBlockTexts: Map<String, String> = emptyMap(),
    val templateId: String? = null,
    val templateSnapshot: DistillTemplate? = null,
    val outputFormat: DistillOutputFormat? = null,
    val sourceId: String? = null,
    val sourceVersion: Long = 0L,
)

@Serializable
data class DistillVersionDetail(
    val summary: DistillVersionSummary,
    val snapshot: DistillVersionSnapshot,
)

@Serializable
data class DistillJob(
    val id: String,
    val styleId: String,
    val operationId: String,
    val attempt: Int = 1,
    val seq: Long = 1L,
    val processToken: String = "",
    val restoreGeneration: String = "",
    val status: DistillJobStatus = DistillJobStatus.QUEUED,
    val pauseRequested: Boolean = false,
    val stopRequested: Boolean = false,
    val targetStyleRevision: Long = 1L,
    val isFirstExtract: Boolean = false,
    val sourceId: String? = null,
    val sourceVersion: Long = 0L,
    val sourceBlobId: String? = null,
    val selection: DistillTextSelection? = null,
    val templateId: String? = null,
    val templateSnapshot: DistillTemplate? = null,
    val expectedBlocks: List<DistillExpectedBlock> = emptyList(),
    val modelConfig: DistillModelSelection = DistillModelSelection(),
    val hasStreamingPreview: Boolean = false,
    val hasOutputText: Boolean = false,
    val streamingPreviewText: String? = null,
    val outputText: String? = null,
    val candidateId: String? = null,
    val inputReceiptStatus: DistillReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE,
    val inputTotalBytes: Long? = null,
    val inputRetainedBytes: Long? = null,
    val finishReasonRaw: String? = null,
    val stopReason: String? = null,
    val outputConfirmed: Boolean = false,
    val usage: DistillJobUsage = DistillJobUsage(),
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val appliedToStyle: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val finishedAt: Long? = null,
    /** Empty when the source went out in one request. */
    val batches: List<DistillBatch> = emptyList(),
    /** Effective multi-material processing mode (`combined` or `assigned`). */
    val materialMode: String = "combined",
    /** Optional pre-distill AI selection work ID that supplied the frozen ranges. */
    val selectionWorkId: String? = null,
    /** Frozen per-book source coverage and gap summary for multi-source and single-book jobs. */
    val sources: List<DistillJobSourceCoverage> = emptyList(),
    /** Target blocks left untouched because no assigned material or AI selection hit covered them. */
    val uncoveredBlockIds: List<String> = emptyList(),
    /**
     * True only when the job completed with confirmed output, full non-excerpt coverage of every
     * source book, zero parse or pending OCR scan-page gaps, all target blocks covered, and a
     * verifiable input receipt (`NOT_APPLICABLE` or `VERIFIED_FULL`).
     */
    val fullTextCompleted: Boolean = false,
) {
    fun toBrief(): DistillJobBrief = DistillJobBrief(
        jobId = id,
        styleId = styleId,
        attempt = attempt,
        seq = seq,
        status = status,
        pauseRequested = pauseRequested,
        stopRequested = stopRequested,
        inputReceiptStatus = inputReceiptStatus,
        outputConfirmed = outputConfirmed,
        errorCode = errorCode,
        updatedAt = updatedAt,
    )
}

/** Progress of one request of a book that is read in parts. */
@Serializable
data class DistillBatch(
    val id: String,
    /** 0 reads the book; higher levels condense earlier notes; 1000 synthesizes one isolated purpose group. */
    val level: Int,
    val firstTitle: String,
    val lastTitle: String,
    val charLength: Int,
    val tokens: Int,
    val status: DistillBatchStatus,
    val usage: DistillJobUsage = DistillJobUsage(),
    val errorCode: String? = null,
    val materialId: String? = null,
    val materialTitle: String? = null,
    val groupId: String? = null,
    val blockIds: List<String> = emptyList(),
)

/** Per-book coverage and gap state computed from frozen job sources and completed batches. */
@Serializable
data class DistillJobSourceCoverage(
    val materialId: String,
    val materialRevision: Long,
    val title: String,
    val orderIndex: Int = 0,
    val blockIds: List<String> = emptyList(),
    val samplingMode: String = DistillSampling.MODE_FULL,
    val isExcerpt: Boolean = false,
    /** Total UTF-16 chars of non-supplement body text in this book at freeze time. */
    val totalBodyChars: Int = 0,
    /** Deduplicated UTF-16 chars scheduled to be read for this book. */
    val plannedChars: Int = 0,
    /** Deduplicated union of UTF-16 chars actually read by confirmed completed requests. */
    val readChars: Int = 0,
    /** True when the book had missing files, unreadable sections, or empty-section parse issues. */
    val hasParseGaps: Boolean = false,
    /** Count of PDF scan pages still pending OCR or retry at freeze time. */
    val pendingScanPages: Int = 0,
    /** True only when full non-excerpt body is completely covered with no gaps and verifiable receipt. */
    val fullBookCovered: Boolean = false,
)

@Serializable
enum class DistillCandidateScopeMode {
    @SerialName("full")
    FULL,

    @SerialName("block")
    BLOCK,

    @SerialName("selection")
    SELECTION,
}

@Serializable
enum class DistillCandidateSourceMode {
    @SerialName("auto")
    AUTO,

    @SerialName("prompt_only")
    PROMPT_ONLY,

    @SerialName("with_source")
    WITH_SOURCE,
}

/** Precise UTF-16 half-open `[startOffset, endOffset)` replacement anchored inside a block's base content. */
@Serializable
data class DistillCandidateTextSpanEdit(
    val editId: String = Uuid.random().toString(),
    val partIndex: Int = 0,
    val blockId: String,
    val baseBlockRevision: Long = 0L,
    val startOffset: Int,
    val endOffset: Int,
    val quote: String = "",
    val prefixContext: String = "",
    val suffixContext: String = "",
    val replacementText: String = "",
    val reason: String = "",
    val applied: Boolean = false,
    val discarded: Boolean = false,
    val deleteExplicit: Boolean = false,
)

@Serializable
data class DistillCandidateAdjustmentMeta(
    val workId: String? = null,
    val scopeMode: DistillCandidateScopeMode = DistillCandidateScopeMode.FULL,
    val sourceMode: DistillCandidateSourceMode = DistillCandidateSourceMode.PROMPT_ONLY,
    val instruction: String = "",
    val lockedBlockIds: List<String> = emptyList(),
    val referencedSources: List<String> = emptyList(),
    val sourceNotice: String? = null,
    val modelSelection: DistillModelSelection? = null,
    val sourceCandidateId: String? = null,
    val sourceCandidateRevision: Long? = null,
    val parsePartial: Boolean = false,
    val parseWarnings: List<String> = emptyList(),
)

@Serializable
data class DistillCandidateBlockItem(
    val itemId: String = Uuid.random().toString(),
    val targetBlockId: String? = null,
    val key: String? = null,
    val heading: String = "",
    val content: String = "",
    val baseContent: String? = null,
    val matchKind: DistillCandidateMatchKind = DistillCandidateMatchKind.MATCHED,
    val adopted: Boolean = false,
    val discarded: Boolean = false,
    val baseBlockRevision: Long? = null,
    val spanEdits: List<DistillCandidateTextSpanEdit> = emptyList(),
    val reason: String = "",
    /** True after the user explicitly expands a selection-scoped item into full-block editing. */
    val expandedToWholeBlock: Boolean = false,
)

@Serializable
data class DistillCandidatePayload(
    val items: List<DistillCandidateBlockItem> = emptyList(),
    val missingBlockIds: List<String> = emptyList(),
    val templateSnapshot: DistillTemplate? = null,
    val baseBlocks: List<DistillBlock> = emptyList(),
    val baseOutputFormat: DistillOutputFormat? = null,
    val revision: Long = 1L,
    val scopeMode: DistillCandidateScopeMode = DistillCandidateScopeMode.FULL,
    val adjustmentMeta: DistillCandidateAdjustmentMeta? = null,
)

@Serializable
data class DistillCandidate(
    val id: String = Uuid.random().toString(),
    val styleId: String,
    val jobId: String? = null,
    val attempt: Int = 1,
    val baseStyleRevision: Long = 0L,
    val status: DistillCandidateStatus = DistillCandidateStatus.PENDING,
    val isCompleteOutput: Boolean = true,
    val rawText: String = "",
    val items: List<DistillCandidateBlockItem> = emptyList(),
    val missingBlockIds: List<String> = emptyList(),
    val templateSnapshot: DistillTemplate? = null,
    val baseBlocks: List<DistillBlock> = emptyList(),
    val baseOutputFormat: DistillOutputFormat? = null,
    val revision: Long = 1L,
    val scopeMode: DistillCandidateScopeMode = DistillCandidateScopeMode.FULL,
    val adjustmentMeta: DistillCandidateAdjustmentMeta? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/** Lightweight Room-stored defaults so distill state does not expand global Settings. */
@Serializable
data class DistillConfig(
    val defaultTemplateId: String = DistillTemplate.BUILTIN_BRIEF_ID,
    val defaultOutputFormat: DistillOutputFormat = DistillOutputFormat(),
    val defaultModel: DistillModelSelection? = null,
    val lastMergeAssistantId: String? = null,
    val mobileLibraryColumns: Int = 1,
    val webLibraryColumns: Int = 1,
    val habitReference: DistillHabitConfig = DistillHabitConfig(),
    val revision: Long = 1L,
    val updatedAt: Long = 0L,
) {
    /**
     * Full model-habit reference text (with the required user-specified instruction) to attach
     * to distillation prompts when enabled, or empty string when disabled or no active profile
     * has usable content.
     */
    val enabledHabitReference: String
        get() = habitReference.buildEnabledReferenceText()
}

/**
 * Field-level patch for [DistillConfig]. Only explicitly provided fields are merged inside a
 * transaction so concurrent updates from mobile/web/merge never overwrite unrelated settings.
 */
@Serializable
data class DistillConfigPatch(
    val defaultTemplateId: String? = null,
    val defaultOutputFormat: DistillOutputFormat? = null,
    val updateDefaultModel: Boolean = false,
    val defaultModel: DistillModelSelection? = null,
    val updateLastMergeAssistantId: Boolean = false,
    val lastMergeAssistantId: String? = null,
    val mobileLibraryColumns: Int? = null,
    val webLibraryColumns: Int? = null,
)

@Serializable
sealed interface DistillConfigUpdateResult {
    val config: DistillConfig

    @Serializable
    @SerialName("applied")
    data class Applied(
        override val config: DistillConfig,
        val appliedFields: List<String> = emptyList(),
    ) : DistillConfigUpdateResult

    @Serializable
    @SerialName("partial_conflict")
    data class PartialConflict(
        override val config: DistillConfig,
        val appliedFields: List<String> = emptyList(),
        val conflicts: List<DistillFieldConflict> = emptyList(),
    ) : DistillConfigUpdateResult
}

/** Durable operation record in Room (used for idempotency receipts and D1 merge/undo basis). */
@Serializable
data class DistillOperationRecord(
    val operationId: String,
    val domain: String,
    val targetId: String,
    val restoreGeneration: String,
    val settingsRestoreGeneration: String = "",
    val fingerprint: String = "",
    val status: DistillOperationStatus = DistillOperationStatus.PENDING,
    val payloadJson: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/** Unconfirmed local editing draft saved on background/disconnect/view-switch. */
@Serializable
data class DistillDraftRecovery(
    val styleId: String,
    val clientKey: String,
    val baseRevision: Long,
    val pendingOperationId: String? = null,
    val draftPayloadJson: String,
    val updatedAt: Long = 0L,
)

// ---- Compare-and-update & mutation requests / results ----

@Serializable
data class DistillFieldChange<T>(
    val base: T,
    val next: T,
)

@Serializable
data class DistillMetadataPatch(
    val name: DistillFieldChange<String>? = null,
    val summary: DistillFieldChange<String>? = null,
    val sourceMeta: DistillFieldChange<List<DistillSourceAttribution>>? = null,
    val tags: DistillFieldChange<List<String>>? = null,
    val favorite: DistillFieldChange<Boolean>? = null,
    val manualOrder: DistillFieldChange<Long>? = null,
    val coverId: DistillFieldChange<String?>? = null,
    val templateId: DistillFieldChange<String>? = null,
    val templateSnapshot: DistillFieldChange<DistillTemplate?>? = null,
    val outputFormat: DistillFieldChange<DistillOutputFormat?>? = null,
    val supplementText: DistillFieldChange<String>? = null,
    val modelConfig: DistillFieldChange<DistillModelSelection?>? = null,
    val selectedBlockIds: DistillFieldChange<List<String>?>? = null,
    val extractScopeMode: DistillFieldChange<DistillExtractScopeMode>? = null,
    val extractTargetMode: DistillFieldChange<DistillExtractTargetMode>? = null,
)

@Serializable
enum class DistillBlockPatchAction {
    @SerialName("update")
    UPDATE,

    @SerialName("add")
    ADD,

    @SerialName("delete")
    DELETE,
}

@Serializable
data class DistillBlockPatch(
    val blockId: String,
    val action: DistillBlockPatchAction,
    val title: DistillFieldChange<String>? = null,
    val enabled: DistillFieldChange<Boolean>? = null,
    val content: DistillFieldChange<String>? = null,
    val formatOverride: DistillFieldChange<DistillBlockFormatOverride?>? = null,
    val key: DistillFieldChange<String?>? = null,
    /** Required for [DistillBlockPatchAction.ADD]. */
    val newBlock: DistillBlock? = null,
    /** Optional anchor for [DistillBlockPatchAction.ADD]; null appends at end (or uses [newBlock.orderIndex]). */
    val insertAfterBlockId: String? = null,
    /** Optional base snapshot checks for [DistillBlockPatchAction.DELETE]. */
    val baseContent: String? = null,
    val baseTitle: String? = null,
)

@Serializable
data class DistillSourcePatch(
    val sourceId: String? = null,
    val title: DistillFieldChange<String>? = null,
    val content: DistillFieldChange<String>? = null,
    val selection: DistillFieldChange<DistillTextSelection?>? = null,
)

class DistillStyleAlreadyExistsException(
    val styleId: String,
    val deleted: Boolean = false,
) : IllegalStateException("Distill style already exists: $styleId")

class DistillRevisionConflictException(
    val styleId: String,
    val operation: String,
    val expectedRevision: Long,
    val currentRevision: Long,
    val currentStyle: DistillStyleDetail? = null,
    val conflictedBlockIds: List<String> = emptyList(),
) : IllegalStateException(
    "Distill style revision conflict on $operation for $styleId: expected $expectedRevision, actual $currentRevision"
)

@Serializable
data class DistillCreateStyleRequest(
    val operationId: String = Uuid.random().toString(),
    val styleId: String = Uuid.random().toString(),
    val name: String = "",
    val summary: String = "",
    val sourceMeta: List<DistillSourceAttribution> = emptyList(),
    val tags: List<String> = emptyList(),
    val favorite: Boolean = false,
    val coverId: String? = null,
    val blocks: List<DistillBlock> = defaultEmptyDistillBlocks(),
    val sourceTitle: String = "",
    val sourceText: String = "",
    val selection: DistillTextSelection? = null,
    val templateId: String = DistillTemplate.BUILTIN_BRIEF_ID,
    val templateSnapshot: DistillTemplate? = null,
    val outputFormat: DistillOutputFormat? = null,
    val supplementText: String = "",
    val modelConfig: DistillModelSelection? = null,
    val selectedBlockIds: List<String>? = null,
    val extractScopeMode: DistillExtractScopeMode = DistillExtractScopeMode.FULL,
    val extractTargetMode: DistillExtractTargetMode = DistillExtractTargetMode.FULL,
)

@Serializable
data class DistillCombineBlockSelection(
    val sourceStyleId: String,
    val sourceBlockId: String,
)

@Serializable
data class DistillStyleUpdateRequest(
    val operationId: String,
    val styleId: String,
    val baseRevision: Long,
    val metadataPatch: DistillMetadataPatch? = null,
    val blockPatches: List<DistillBlockPatch> = emptyList(),
    val blockOrderChange: DistillFieldChange<List<String>>? = null,
    val sourcePatch: DistillSourcePatch? = null,
    val forceOverwriteFields: Set<String> = emptySet(),
    val forceOverwriteBlockIds: Set<String> = emptySet(),
)

@Serializable
data class DistillFieldConflict(
    val field: String,
    val baseJson: String,
    val currentJson: String,
    val proposedJson: String,
)

@Serializable
enum class DistillBlockConflictKind {
    @SerialName("field_conflict")
    FIELD_CONFLICT,

    @SerialName("deleted_remotely")
    DELETED_REMOTELY,

    @SerialName("already_exists")
    ALREADY_EXISTS,

    @SerialName("modified_before_delete")
    MODIFIED_BEFORE_DELETE,
}

@Serializable
data class DistillBlockConflict(
    val blockId: String,
    val kind: DistillBlockConflictKind,
    val conflictedFields: List<String> = emptyList(),
    val baseBlock: DistillBlock? = null,
    val currentBlock: DistillBlock? = null,
    val proposedBlock: DistillBlock? = null,
)

@Serializable
data class DistillSourceConflict(
    val field: String,
    val baseValue: String? = null,
    val currentValue: String? = null,
    val proposedValue: String? = null,
)

@Serializable
sealed interface DistillStyleUpdateResult {
    @Serializable
    @SerialName("applied")
    data class Applied(
        val style: DistillStyleDetail,
        val appliedFields: List<String> = emptyList(),
        val appliedBlockIds: List<String> = emptyList(),
        val replayed: Boolean = false,
    ) : DistillStyleUpdateResult

    @Serializable
    @SerialName("partial_conflict")
    data class PartialConflict(
        val style: DistillStyleDetail,
        val appliedFields: List<String> = emptyList(),
        val appliedBlockIds: List<String> = emptyList(),
        val fieldConflicts: List<DistillFieldConflict> = emptyList(),
        val blockConflicts: List<DistillBlockConflict> = emptyList(),
        val sourceConflicts: List<DistillSourceConflict> = emptyList(),
        val replayed: Boolean = false,
    ) : DistillStyleUpdateResult

    @Serializable
    @SerialName("not_found")
    data class NotFound(
        val styleId: String,
        val deleted: Boolean = false,
    ) : DistillStyleUpdateResult
}

@Serializable
data class DistillTemplateSaveRequest(
    val operationId: String = Uuid.random().toString(),
    val template: DistillTemplate,
    /** Null when creating a new user template; required for compare-and-update of an existing one. */
    val baseRevision: Long? = null,
    val baseTemplate: DistillTemplate? = null,
    val forceOverwrite: Boolean = false,
)

@Serializable
sealed interface DistillTemplateSaveResult {
    @Serializable
    @SerialName("saved")
    data class Saved(
        val template: DistillTemplate,
        val replayed: Boolean = false,
    ) : DistillTemplateSaveResult

    @Serializable
    @SerialName("conflict")
    data class Conflict(
        val baseTemplate: DistillTemplate? = null,
        val currentTemplate: DistillTemplate,
        val proposedTemplate: DistillTemplate,
        val replayed: Boolean = false,
    ) : DistillTemplateSaveResult

    @Serializable
    @SerialName("built_in_read_only")
    data class BuiltInReadOnly(
        val templateId: String,
    ) : DistillTemplateSaveResult
}

@Serializable
enum class DistillAdoptConflictKind {
    @SerialName("content_diverged")
    CONTENT_DIVERGED,

    @SerialName("span_modified")
    SPAN_MODIFIED,

    @SerialName("ambiguous_relocation")
    AMBIGUOUS_RELOCATION,

    @SerialName("block_deleted")
    BLOCK_DELETED,

    @SerialName("block_cleared")
    BLOCK_CLEARED,

    @SerialName("stale_force_target")
    STALE_FORCE_TARGET,
}

@Serializable
data class DistillAdoptSpanConflict(
    val editId: String,
    val partIndex: Int = 0,
    val startOffset: Int,
    val endOffset: Int,
    val baseQuote: String,
    val currentSnippet: String,
    val candidateReplacement: String,
    val reason: String = "",
    val kind: DistillAdoptConflictKind = DistillAdoptConflictKind.SPAN_MODIFIED,
)

class DistillCandidateConflictException(
    val styleId: String,
    val candidateId: String,
    val errorCode: String,
    val currentCandidate: DistillCandidate? = null,
    val expectedRevision: Long? = null,
    val currentRevision: Long? = null,
) : IllegalStateException(
    "Distill candidate conflict ($errorCode) on $candidateId in style $styleId"
)

@Serializable
data class DistillAdoptItemSelection(
    val itemId: String,
    /** Target block ID to update; if null, uses [DistillCandidateBlockItem.targetBlockId] or creates a new block if [createNewBlock] is true. */
    val targetBlockId: String? = null,
    /** Optional user-edited override text before adoption. */
    val overrideContent: String? = null,
    val overrideTitle: String? = null,
    val createNewBlock: Boolean = false,
    /** Optional span-level overrides for selection-scoped items. */
    val overrideSpanEdits: List<DistillCandidateTextSpanEdit>? = null,
    /**
     * Exact current block text last reviewed by the user before forcing overwrite, preventing a
     * stale force flag from bypassing a second concurrent edit.
     */
    val expectedCurrentContent: String? = null,
    /** Optional expected current block revision when forcing overwrite. */
    val expectedCurrentBlockRevision: Long? = null,
)

@Serializable
data class DistillAdoptCandidateRequest(
    val operationId: String = Uuid.random().toString(),
    val styleId: String,
    val candidateId: String,
    val selections: List<DistillAdoptItemSelection>,
    val forceOverwriteItemIds: Set<String> = emptySet(),
    val createBackupVersion: Boolean = true,
    /** Optional optimistic concurrency check against [DistillCandidate.revision]. */
    val expectedCandidateRevision: Long? = null,
)

@Serializable
data class DistillAdoptConflict(
    val itemId: String,
    val targetBlockId: String,
    val baseContent: String?,
    val currentContent: String,
    val candidateContent: String,
    val kind: DistillAdoptConflictKind = DistillAdoptConflictKind.CONTENT_DIVERGED,
    val currentBlockRevision: Long? = null,
    val spanConflicts: List<DistillAdoptSpanConflict> = emptyList(),
)

@Serializable
sealed interface DistillAdoptResult {
    @Serializable
    @SerialName("adopted")
    data class Adopted(
        val style: DistillStyleDetail,
        val candidate: DistillCandidate,
        val backupVersionId: String? = null,
        val adoptedItemIds: List<String> = emptyList(),
        val replayed: Boolean = false,
    ) : DistillAdoptResult

    @Serializable
    @SerialName("partial_conflict")
    data class PartialConflict(
        val style: DistillStyleDetail,
        val candidate: DistillCandidate,
        val backupVersionId: String? = null,
        val adoptedItemIds: List<String> = emptyList(),
        val conflicts: List<DistillAdoptConflict> = emptyList(),
        val replayed: Boolean = false,
    ) : DistillAdoptResult

    @Serializable
    @SerialName("not_found")
    data class NotFound(
        val styleId: String,
        val candidateId: String,
    ) : DistillAdoptResult
}

@Serializable
sealed interface DistillFinalizeResult {
    @Serializable
    @SerialName("finalized")
    data class Finalized(
        val style: DistillStyleDetail,
        val version: DistillVersionDetail,
        val previousFinalizedVersionId: String? = null,
        val previousFinalizedBlockVersions: Map<String, String> = emptyMap(),
        val replayed: Boolean = false,
    ) : DistillFinalizeResult

    @Serializable
    @SerialName("not_found")
    data class NotFound(val styleId: String) : DistillFinalizeResult
}

@Serializable
sealed interface DistillRestoreResult {
    @Serializable
    @SerialName("restored")
    data class Restored(
        val style: DistillStyleDetail,
        val backupVersionId: String,
        val restoredBlockIds: List<String>,
        val replayed: Boolean = false,
    ) : DistillRestoreResult

    @Serializable
    @SerialName("not_found")
    data class NotFound(val styleId: String, val versionId: String) : DistillRestoreResult
}

@Serializable
data class DistillDeleteResult(
    val styleId: String,
    val deleted: Boolean,
    val deletedAt: Long? = null,
    val undoOperationId: String = "",
)

/**
 * Result of instantiating style blocks from a [DistillTemplate] with fresh immutable block UUIDs
 * plus a deterministic 1-to-1 mapping from template block IDs to the new style block IDs.
 */
data class DistillTemplateInstantiation(
    val blocks: List<DistillBlock>,
    val templateBlockIdToStyleBlockId: Map<String, String>,
    val boundTemplateSnapshot: DistillTemplate,
) {
    fun mapBlockIds(templateOrStyleBlockIds: List<String>?): List<String>? =
        templateOrStyleBlockIds?.map { id -> templateBlockIdToStyleBlockId[id] ?: id }?.distinct()

    fun mapBlockIdSet(templateOrStyleBlockIds: Set<String>): Set<String> =
        templateOrStyleBlockIds.mapTo(LinkedHashSet(templateOrStyleBlockIds.size)) { id ->
            templateBlockIdToStyleBlockId[id] ?: id
        }

    fun mapBlockRunOverrides(
        overrides: Map<String, DistillBlockRunOverride>,
    ): Map<String, DistillBlockRunOverride> {
        if (overrides.isEmpty()) return emptyMap()
        val mapped = LinkedHashMap<String, DistillBlockRunOverride>(overrides.size)
        for ((id, override) in overrides) {
            val targetId = templateBlockIdToStyleBlockId[id] ?: id
            mapped[targetId] = override.copy(blockId = targetId)
        }
        return mapped
    }
}

/** Creates the 7 canonical empty built-in blocks with fresh immutable UUIDs. */
fun defaultEmptyDistillBlocks(nowMs: Long = System.currentTimeMillis()): List<DistillBlock> =
    DistillBlockKey.BUILT_IN_KEYS.mapIndexed { index, key ->
        DistillBlock(
            id = Uuid.random().toString(),
            key = key,
            title = DistillBlockKey.defaultTitle(key) ?: key,
            content = "",
            enabled = true,
            orderIndex = index,
            revision = 1L,
            updatedAt = nowMs,
        )
    }

/**
 * Instantiates empty style blocks aligned 1-to-1 with [template], preserving custom and
 * same-title block identity via [DistillTemplateInstantiation.templateBlockIdToStyleBlockId] and
 * [DistillTemplateInstantiation.boundTemplateSnapshot].
 */
fun instantiateBlocksFromTemplate(
    template: DistillTemplate,
    nowMs: Long = System.currentTimeMillis(),
): DistillTemplateInstantiation {
    val blocks = ArrayList<DistillBlock>(template.blocks.size)
    val idMap = LinkedHashMap<String, String>(template.blocks.size)
    val boundTemplateBlocks = ArrayList<DistillTemplateBlock>(template.blocks.size)
    template.blocks.forEachIndexed { index, block ->
        val styleBlockId = Uuid.random().toString()
        idMap[block.id] = styleBlockId
        blocks.add(
            DistillBlock(
                id = styleBlockId,
                key = block.key,
                title = block.title,
                content = "",
                enabled = block.enabled,
                orderIndex = index,
                formatOverride = block.formatOverride,
                origin = DistillBlockOrigin(templateBlockId = block.id),
                revision = 1L,
                updatedAt = nowMs,
            )
        )
        boundTemplateBlocks.add(block.copy(id = styleBlockId))
    }
    return DistillTemplateInstantiation(
        blocks = blocks,
        templateBlockIdToStyleBlockId = idMap,
        boundTemplateSnapshot = template.copy(blocks = boundTemplateBlocks),
    )
}

/** Creates empty style blocks aligned to a [DistillTemplate] with fresh immutable block UUIDs. */
fun distillBlocksFromTemplate(
    template: DistillTemplate,
    nowMs: Long = System.currentTimeMillis(),
): List<DistillBlock> = instantiateBlocksFromTemplate(template, nowMs).blocks

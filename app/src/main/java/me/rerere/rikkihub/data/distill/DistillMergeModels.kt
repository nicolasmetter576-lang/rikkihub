package me.rerere.rikkihub.data.distill

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.DistillDeletedSource
import me.rerere.rikkihub.data.model.DistillEntrySource

object DistillMergeDefaults {
    /** 主方案（README.md#合入助手）约定的新建写作搭档默认身份提示词。 */
    const val DEFAULT_PARTNER_IDENTITY: String =
        "你是我的小说写作搭档。创作时沿用我给定的人物与事实，按我指定的视角和篇幅完成正文。我请你讨论写法时，先回答我的问题，把是否改写留给我决定。"

    const val DEFAULT_ASSISTANT_NAME: String = "小说写作搭档"
    const val OPERATION_DOMAIN_MERGE: String = "distill_merge"
    const val OPERATION_DOMAIN_UNDO: String = "distill_merge_undo"
}

@Serializable
enum class DistillMergeVersionMode {
    @SerialName("current")
    CURRENT,

    @SerialName("finalized")
    FINALIZED,

    @SerialName("version")
    SPECIFIC_VERSION,
}

@Serializable
data class DistillMergeSourceSpec(
    val styleId: String,
    val versionMode: DistillMergeVersionMode = DistillMergeVersionMode.CURRENT,
    /** Required when [versionMode] is [DistillMergeVersionMode.SPECIFIC_VERSION]. */
    val versionId: String? = null,
    /**
     * Specific block IDs to include in order; null means include all blocks of the style
     * (default-selecting enabled blocks with non-blank text, while keeping previously deleted
     * entries unselected until the user explicitly chooses to re-add).
     */
    val blockIds: List<String>? = null,
)

@Serializable
enum class DistillMergeTargetMode {
    @SerialName("existing")
    EXISTING,

    @SerialName("create_new")
    CREATE_NEW,
}

@Serializable
data class DistillMergeTargetSpec(
    val mode: DistillMergeTargetMode = DistillMergeTargetMode.EXISTING,
    /** Existing assistant UUID string when [mode] is [DistillMergeTargetMode.EXISTING]. */
    val assistantId: String? = null,
    /** Editable assistant name when [mode] is [DistillMergeTargetMode.CREATE_NEW]. */
    val newAssistantName: String? = null,
    /** Editable main identity prompt when [mode] is [DistillMergeTargetMode.CREATE_NEW]. */
    val newAssistantIdentityPrompt: String? = null,
)

@Serializable
enum class DistillMergeItemAction {
    @SerialName("add_new")
    ADD_NEW,

    @SerialName("update_existing")
    UPDATE_EXISTING,

    @SerialName("unchanged")
    UNCHANGED,

    @SerialName("conflict_manual_edit")
    CONFLICT_MANUAL_EDIT,

    @SerialName("previously_deleted")
    PREVIOUSLY_DELETED,
}

@Serializable
enum class DistillMergeConflictResolution {
    /** 保留助手当前手改正文，不覆盖。 */
    @SerialName("keep_existing")
    KEEP_EXISTING,

    /** 用本次文风正文替换助手原条目正文（保留名称、启停、角色、位置与其他原生字段）。 */
    @SerialName("replace_existing")
    REPLACE_EXISTING,

    /** 保留助手原手改条目（转为独立副本仅保留字面选择），并另增一条新条目承载本次文风。 */
    @SerialName("keep_both")
    KEEP_BOTH,

    /** 主动重新加入曾被显式删除的文风来源（分配新条目 ID 并清除墓碑）。 */
    @SerialName("re_add")
    RE_ADD,
}

@Serializable
data class DistillMergeItemChoice(
    val itemKey: String,
    val selected: Boolean? = null,
    val resolution: DistillMergeConflictResolution? = null,
    val literalText: Boolean? = null,
    val followFinalized: Boolean? = null,
    val replaceEntryId: String? = null,
)

@Serializable
data class DistillMergeLayoutSlot(
    val identifier: String,
    val name: String,
    val isMarker: Boolean,
    val enabled: Boolean,
    val isDistillEntry: Boolean = false,
    val isChatHistory: Boolean = false,
    val replaceableContent: String? = null,
    val sourceDigest: String? = null,
    val literalText: Boolean? = null,
)

@Serializable
data class DistillMergeAdjacentContext(
    val insertBeforeIdentifier: String? = null,
    val previousEntry: DistillMergeLayoutSlot? = null,
    val nextEntry: DistillMergeLayoutSlot? = null,
    val layoutSlots: List<DistillMergeLayoutSlot> = emptyList(),
)

@Serializable
data class DistillMergePreviewItem(
    /** Stable unique key within this preview (distinguishes same-named styles and blocks). */
    val itemKey: String,
    val styleId: String,
    val styleName: String,
    val styleRevision: Long,
    val blockId: String,
    val blockKey: String? = null,
    val blockTitle: String,
    val blockEnabled: Boolean,
    /** Resolved source version token (`current:<rev>` or immutable version ID). */
    val sourceVersionId: String,
    val sourceVersionLabel: String,
    val sourceVersionMode: DistillMergeVersionMode,
    val entryName: String,
    val rawBlockContent: String,
    val renderedContent: String,
    val action: DistillMergeItemAction,
    val selected: Boolean,
    val defaultSelected: Boolean,
    val resolution: DistillMergeConflictResolution? = null,
    val literalText: Boolean = true,
    /** Pre-assigned stable entry ID for ADD_NEW / KEEP_BOTH / RE_ADD (fixed before commit). */
    val plannedNewEntryId: String? = null,
    /** Existing assistant entry ID matched by (styleId, blockId), if any. */
    val existingEntryId: String? = null,
    val existingEntryName: String? = null,
    val existingEntryEnabled: Boolean? = null,
    val existingEntryOrderIndex: Int? = null,
    /** Three-way comparison values for existing / hand-edited entries. */
    val lastWrittenContent: String? = null,
    val currentAssistantContent: String? = null,
    /** Previously deleted tombstone timestamp, if [action] == [DistillMergeItemAction.PREVIOUSLY_DELETED]. */
    val deletedAtMillis: Long? = null,
    val followFinalized: Boolean = false,
    val existingSourceDigest: String? = null,
    val replacingSource: Boolean = false,
)

@Serializable
data class DistillMergePreviewRequest(
    val sources: List<DistillMergeSourceSpec>,
    val target: DistillMergeTargetSpec,
    val insertBeforeIdentifier: String? = null,
    val orderedItemKeys: List<String>? = null,
    val itemChoices: List<DistillMergeItemChoice> = emptyList(),
    /**
     * Optional reference to an uncommitted preview to carry forward local option defaults into a
     * new independent preview. Every preview always allocates a fresh `operationId` and fresh
     * pre-assigned stable IDs and never modifies the referenced record.
     */
    val baseOperationId: String? = null,
)

@Serializable
data class DistillMergePreview(
    val operationId: String,
    val dbRestoreGeneration: String,
    val settingsRestoreGeneration: String,
    val settingsEpoch: Long,
    val targetMode: DistillMergeTargetMode,
    /** Pre-assigned UUID string for CREATE_NEW, or existing assistant UUID string for EXISTING. */
    val targetAssistantId: String,
    val targetAssistantName: String,
    val newAssistantIdentityPrompt: String? = null,
    val targetTavernMode: Boolean = false,
    /** True when the target assistant allows per-conversation system prompt overrides. */
    val allowConversationSystemPrompt: Boolean = false,
    val adjacent: DistillMergeAdjacentContext,
    val items: List<DistillMergePreviewItem>,
    val hasUnresolvedConflicts: Boolean,
    val createdAtMillis: Long,
)

@Serializable
sealed interface DistillMergePreviewResult {
    @Serializable
    @SerialName("ready")
    data class Ready(val preview: DistillMergePreview) : DistillMergePreviewResult

    @Serializable
    @SerialName("source_not_found")
    data class SourceNotFound(
        val styleId: String,
        val versionId: String? = null,
    ) : DistillMergePreviewResult

    @Serializable
    @SerialName("target_not_found")
    data class TargetNotFound(val assistantId: String) : DistillMergePreviewResult

    @Serializable
    @SerialName("invalid_request")
    data class InvalidRequest(val reason: String) : DistillMergePreviewResult
}

@Serializable
data class DistillMergeApplyRequest(
    /** Server-fixed preview operationId. Client passes only identity and explicit choices. */
    val operationId: String,
    val newAssistantName: String? = null,
    val newAssistantIdentityPrompt: String? = null,
    val insertBeforeIdentifier: String? = null,
    val orderedItemKeys: List<String>? = null,
    val itemChoices: List<DistillMergeItemChoice> = emptyList(),
)

@Serializable
enum class DistillMergeAppliedItemOutcome {
    @SerialName("added")
    ADDED,

    @SerialName("updated")
    UPDATED,

    @SerialName("kept_both")
    KEPT_BOTH,

    @SerialName("re_added")
    RE_ADDED,

    @SerialName("kept_existing")
    KEPT_EXISTING,

    @SerialName("unchanged")
    UNCHANGED,

    @SerialName("skipped")
    SKIPPED,
}

@Serializable
data class DistillMergeAppliedItem(
    val itemKey: String,
    val styleId: String,
    val blockId: String,
    val sourceVersionId: String,
    val outcome: DistillMergeAppliedItemOutcome,
    val entryId: String? = null,
    val entryName: String = "",
    val detachedOriginalEntryId: String? = null,
    val contentBefore: String? = null,
    val contentAfter: String? = null,
    val nameBefore: String? = null,
    val nameAfter: String? = null,
    val enabledBefore: Boolean? = null,
    val enabledAfter: Boolean? = null,
    val orderIndexBefore: Int? = null,
    val orderIndexAfter: Int? = null,
    val sourceBefore: DistillEntrySource? = null,
    val sourceAfter: DistillEntrySource? = null,
    val detachedSourceBefore: DistillEntrySource? = null,
    val detachedSourceAfter: DistillEntrySource? = null,
    val removedDeletedKey: String? = null,
    val removedDeletedSource: DistillDeletedSource? = null,
)

@Serializable
data class DistillMergeEntryDiff(
    val itemKey: String,
    val entryId: String,
    val entryName: String,
    val reason: String,
    val expectedContent: String? = null,
    val actualContent: String? = null,
    val expectedEnabled: Boolean? = null,
    val actualEnabled: Boolean? = null,
    val expectedOrderIndex: Int? = null,
    val actualOrderIndex: Int? = null,
    val expectedLiteral: Boolean? = null,
    val actualLiteral: Boolean? = null,
    val entryExists: Boolean = true,
)

@Serializable
data class DistillMergeApplyConflictItem(
    val itemKey: String,
    val styleId: String,
    val blockId: String,
    val blockTitle: String,
    val reason: String,
    val lastWrittenContent: String? = null,
    val previewBaselineContent: String? = null,
    val currentAssistantContent: String? = null,
    val incomingContent: String,
    val existingEntryId: String? = null,
)

@Serializable
enum class DistillMergeApplyStatus {
    @SerialName("applied")
    APPLIED,

    @SerialName("replayed")
    REPLAYED,

    @SerialName("applied_subsequently_modified")
    APPLIED_SUBSEQUENTLY_MODIFIED,

    @SerialName("conflict")
    CONFLICT,

    @SerialName("stale_generation")
    STALE_GENERATION,

    @SerialName("target_not_found")
    TARGET_NOT_FOUND,

    @SerialName("preview_not_found")
    PREVIEW_NOT_FOUND,

    @SerialName("invalid_state")
    INVALID_STATE,
}

@Serializable
data class DistillMergeApplyResult(
    val status: DistillMergeApplyStatus,
    val operationId: String,
    val undoOperationId: String? = null,
    val targetMode: DistillMergeTargetMode? = null,
    val targetAssistantId: String? = null,
    val targetAssistantName: String = "",
    val allowConversationSystemPrompt: Boolean = false,
    val appliedItems: List<DistillMergeAppliedItem> = emptyList(),
    val conflicts: List<DistillMergeApplyConflictItem> = emptyList(),
    val subsequentDiffs: List<DistillMergeEntryDiff> = emptyList(),
    /** Retained preview snapshot when generation changed or audit basis is incomplete. */
    val retainedPreview: DistillMergePreview? = null,
    val message: String? = null,
) {
    val isSuccess: Boolean
        get() = status == DistillMergeApplyStatus.APPLIED ||
            status == DistillMergeApplyStatus.REPLAYED ||
            status == DistillMergeApplyStatus.APPLIED_SUBSEQUENTLY_MODIFIED

    val canUndo: Boolean
        get() = undoOperationId != null && isSuccess
}

@Serializable
data class DistillMergeUndoRequest(
    val mergeOperationId: String,
    /** Optional explicit undo operation ID; defaults to the independent undo ID assigned on merge commit. */
    val undoOperationId: String? = null,
)

@Serializable
enum class DistillMergeUndoItemStatus {
    @SerialName("reverted")
    REVERTED,

    @SerialName("skipped_modified")
    SKIPPED_MODIFIED,

    @SerialName("skipped_missing")
    SKIPPED_MISSING,

    @SerialName("no_change")
    NO_CHANGE,
}

@Serializable
data class DistillMergeUndoItemResult(
    val itemKey: String,
    val entryId: String? = null,
    val entryName: String = "",
    val status: DistillMergeUndoItemStatus,
    val reason: String? = null,
    val diff: DistillMergeEntryDiff? = null,
)

@Serializable
enum class DistillMergeUndoStatus {
    @SerialName("undone")
    UNDONE,

    @SerialName("replayed")
    REPLAYED,

    @SerialName("undone_partial")
    UNDONE_PARTIAL,

    @SerialName("undone_subsequently_modified")
    UNDONE_SUBSEQUENTLY_MODIFIED,

    @SerialName("stale_generation")
    STALE_GENERATION,

    @SerialName("not_found")
    NOT_FOUND,

    @SerialName("incomplete_basis")
    INCOMPLETE_BASIS,

    @SerialName("not_applied")
    NOT_APPLIED,
}

@Serializable
data class DistillMergeUndoResult(
    val status: DistillMergeUndoStatus,
    val mergeOperationId: String,
    val undoOperationId: String? = null,
    val targetAssistantId: String? = null,
    val assistantDeleted: Boolean = false,
    val assistantKeptBecauseModified: Boolean = false,
    val items: List<DistillMergeUndoItemResult> = emptyList(),
    val subsequentDiffs: List<DistillMergeEntryDiff> = emptyList(),
    val retainedPreview: DistillMergePreview? = null,
    val message: String? = null,
) {
    val isSuccess: Boolean
        get() = status == DistillMergeUndoStatus.UNDONE ||
            status == DistillMergeUndoStatus.REPLAYED ||
            status == DistillMergeUndoStatus.UNDONE_PARTIAL ||
            status == DistillMergeUndoStatus.UNDONE_SUBSEQUENTLY_MODIFIED
}

@Serializable
enum class DistillMergeReconcileState {
    @SerialName("preview_only")
    PREVIEW_ONLY,

    @SerialName("pending_not_applied")
    PENDING_NOT_APPLIED,

    @SerialName("applied_exact")
    APPLIED_EXACT,

    @SerialName("applied_subsequently_modified")
    APPLIED_SUBSEQUENTLY_MODIFIED,

    @SerialName("undone_exact")
    UNDONE_EXACT,

    @SerialName("undone_subsequently_modified")
    UNDONE_SUBSEQUENTLY_MODIFIED,

    @SerialName("stale_generation")
    STALE_GENERATION,

    @SerialName("incomplete_basis")
    INCOMPLETE_BASIS,

    @SerialName("not_found")
    NOT_FOUND,
}

@Serializable
data class DistillMergeVerificationResult(
    val operationId: String,
    val state: DistillMergeReconcileState,
    val undoOperationId: String? = null,
    val targetAssistantId: String? = null,
    val targetAssistantName: String = "",
    val matchedViaReceipt: Boolean = false,
    val matchedViaStableIds: Boolean = false,
    val diffs: List<DistillMergeEntryDiff> = emptyList(),
    val retainedPreview: DistillMergePreview? = null,
    val message: String? = null,
)

/**
 * Durable Room payload stored in [DistillOperationRecord.payloadJson] for merge operations.
 * Carries server-fixed preview, chosen apply options, pre-commit baseline, and post-commit audit
 * snapshots so replay, reopen verification, and selective undo never depend on client-supplied state.
 */
@Serializable
internal data class DistillMergeRecordPayload(
    val preview: DistillMergePreview,
    val ledgerOperationId: String = "",
    val applyRequest: DistillMergeApplyRequest? = null,
    val undoOperationId: String? = null,
    val appliedItems: List<DistillMergeAppliedItem> = emptyList(),
    val finalTargetAssistantName: String = "",
    val createdAssistantSnapshot: Assistant? = null,
    val previousSelectedAssistantId: String? = null,
    val committedAtMillis: Long? = null,
)

/** Durable Room payload stored in [DistillOperationRecord.payloadJson] for merge undo operations. */
@Serializable
internal data class DistillMergeUndoRecordPayload(
    val mergeOperationId: String,
    val undoOperationId: String,
    val ledgerOperationId: String,
    val settingsEpoch: Long,
    val targetAssistantId: String,
    val assistantDeleted: Boolean = false,
    val assistantKeptBecauseModified: Boolean = false,
    val items: List<DistillMergeUndoItemResult> = emptyList(),
    val committedAtMillis: Long? = null,
)

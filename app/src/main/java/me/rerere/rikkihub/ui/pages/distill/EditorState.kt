package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillBlockAnchor
import me.rerere.rikkihub.data.distill.DistillBlockPatch
import me.rerere.rikkihub.data.distill.DistillBlockPatchAction
import me.rerere.rikkihub.data.distill.DistillBlockSelection
import me.rerere.rikkihub.data.distill.DistillBufferSelection
import me.rerere.rikkihub.data.distill.DistillEditHistory
import me.rerere.rikkihub.data.distill.DistillEditableBlock
import me.rerere.rikkihub.data.distill.DistillEditing
import me.rerere.rikkihub.data.distill.DistillFieldChange
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleUpdateRequest
import me.rerere.rikkihub.data.distill.DistillStyleUpdateResult
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateInstantiation
import me.rerere.rikkihub.data.distill.DistillTextRange
import me.rerere.rikkihub.data.distill.DistillWholeDocument
import me.rerere.rikkihub.data.distill.defaultEmptyDistillBlocks
import me.rerere.rikkihub.data.distill.instantiateBlocksFromTemplate
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

internal enum class EditorViewMode(val key: String) {
    WHOLE("whole"),
    BLOCKS("blocks"),
    ;

    companion object {
        fun fromKey(raw: String?): EditorViewMode = when (raw) {
            "blocks" -> BLOCKS
            else -> WHOLE
        }
    }
}

internal enum class EditorSaveStatus {
    IDLE,
    DIRTY,
    SAVING,
    SAVED,
    FAILED,
    CONFLICT,
}

/**
 * Unconfirmed local draft payload serialized to Room `distill_draft_recovery` on pause/disconnect/failure.
 * Never stored inside Android Bundle / SavedStateHandle so arbitrarily long styles never hit Parcel limits.
 */
@Serializable
internal data class EditorDraftRecoveryPayload(
    val draftId: String? = null,
    val styleId: String? = null,
    val baseRevision: Long = 0L,
    val editSeq: Long = 0L,
    val blocks: List<DistillBlock> = emptyList(),
    val selection: DistillBlockSelection? = null,
    val viewMode: String = EditorViewMode.WHOLE.key,
    val updatedAt: Long = 0L,
)

internal data class PreparedEditorUpdate(
    val request: DistillStyleUpdateRequest,
    val submittedBlocks: List<DistillBlock>,
    val submittedEditSeq: Long,
    val forcedBlockIds: Set<String>,
    val forcedOrder: Boolean,
)

internal data class EditorConflictState(
    val result: DistillStyleUpdateResult.PartialConflict,
    val proposedBlocks: List<DistillBlock>,
    val proposedOrder: List<String>,
    val baseBlocks: List<DistillBlock>,
)

internal enum class EditorDiffLineKind {
    UNCHANGED,
    REMOVED,
    ADDED,
}

internal data class EditorDiffLine(
    val kind: EditorDiffLineKind,
    val text: String,
)

internal enum class EditorBlockDiffStatus {
    UNCHANGED,
    MODIFIED,
    ADDED_IN_CURRENT,
    REMOVED_IN_CURRENT,
}

internal data class EditorBlockComparison(
    val blockId: String,
    val key: String?,
    val title: String,
    val status: EditorBlockDiffStatus,
    val historicalBlock: DistillBlock?,
    val currentBlock: DistillBlock?,
    val lineDiff: List<EditorDiffLine>,
)

/**
 * Live per-style editor controller backed strictly by [DistillWholeDocument] and [DistillEditHistory].
 *
 * Held in process memory across rotation/view-switches via [EditorSessionRegistry] (so large prose
 * never enters Android's SavedStateHandle Bundle) and mirrored to Room's `DistillDraftRecovery`
 * on background/failure/navigation.
 */
internal class EditorSessionController(
    val draftId: String,
    initialStyleId: String?,
    initialBlocks: List<DistillBlock>,
    initialRevision: Long,
    initialDetail: DistillStyleDetail? = null,
    initialIsUnpersistedTemplate: Boolean = initialStyleId == null,
    initialTemplate: DistillTemplate? = null,
    initialTemplateBoundSnapshot: DistillTemplate? = null,
    initialTemplateLocked: Boolean = initialStyleId != null || initialTemplate != null,
) {
    val saveMutex = Mutex()
    val recoveryMutex = Mutex()

    var styleId: String? by mutableStateOf(initialStyleId?.takeIf { it == draftId })
        private set

    var lastConfirmedDetail: DistillStyleDetail? by mutableStateOf(initialDetail?.takeIf { it.id == draftId })
        private set

    var initialTemplateId: String? by mutableStateOf(initialTemplate?.id ?: initialDetail?.templateId)
        private set

    var initialTemplateSnapshot: DistillTemplate? by mutableStateOf(
        initialTemplateBoundSnapshot ?: initialDetail?.templateSnapshot,
    )
        private set

    var initialTemplateLocked: Boolean by mutableStateOf(initialTemplateLocked)
        private set

    var wholeScrollPx: Int by mutableIntStateOf(0)
    var blocksScrollPx: Int by mutableIntStateOf(0)

    var baseRevision: Long by mutableLongStateOf(initialRevision)
        private set

    var baseBlocks: List<DistillBlock> by mutableStateOf(initialBlocks.normalizedOrder())
        private set

    var workingBlocks: List<DistillBlock> by mutableStateOf(initialBlocks.normalizedOrder())
        private set

    var wholeDocument: DistillWholeDocument by mutableStateOf(
        DistillWholeDocument.fromDistillBlocks(initialBlocks.normalizedOrder()),
    )
        private set

    var wholeTextFieldValue: TextFieldValue by mutableStateOf(
        TextFieldValue(
            text = wholeDocument.text,
            selection = TextRange.Zero,
            composition = null,
        ),
    )
        private set

    var blockSelection: DistillBlockSelection? by mutableStateOf(
        wholeDocument.toBlockSelection(DistillBufferSelection.collapsed(0)),
    )
        private set

    var focusedBlockId: String? by mutableStateOf(initialBlocks.firstOrNull()?.id)
        private set

    var blockTextFieldValues: Map<String, TextFieldValue> by mutableStateOf(
        initialBlocks.associate { block ->
            block.id to TextFieldValue(text = block.content, selection = TextRange(block.content.length))
        },
    )
        private set

    var viewMode: EditorViewMode by mutableStateOf(EditorViewMode.WHOLE)
        private set

    var saveStatus: EditorSaveStatus by mutableStateOf(EditorSaveStatus.IDLE)
        private set

    var lastErrorMessage: String? by mutableStateOf(null)
        private set

    var conflictState: EditorConflictState? by mutableStateOf(null)
        private set

    var conflictedBlockIds: Set<String> by mutableStateOf(emptySet())
        private set

    var orderConflicted: Boolean by mutableStateOf(false)
        private set

    private var conflictedBaseOrder: List<String>? = null
    private var initialTemplateBlockIds: Set<String> =
        if (initialIsUnpersistedTemplate) initialBlocks.mapTo(HashSet()) { it.id } else emptySet()
    private var initialTemplateBlockSnapshotById: Map<String, DistillBlock> =
        if (initialIsUnpersistedTemplate) initialBlocks.associateBy { it.id } else emptyMap()

    var recoveredDraftNotice: Boolean by mutableStateOf(false)

    var editSeq: Long by mutableLongStateOf(0L)
        private set

    var dirtyVersion: Long by mutableLongStateOf(0L)
        private set

    var pendingOperationId: String? = null
        private set

    var lastRecoveryWriteSeq: Long = -1L

    fun ensurePendingOperationId(): String =
        pendingOperationId ?: Uuid.random().toString().also { pendingOperationId = it }

    private val history = DistillEditHistory()
    private val metadataCache = LinkedHashMap<String, DistillBlock>().apply {
        initialBlocks.forEach { put(it.id, it) }
    }

    var canUndo: Boolean by mutableStateOf(false)
        private set

    var canRedo: Boolean by mutableStateOf(false)
        private set

    /** True while [blockSelection] holds a multi-block span preserved intact across a temporary Block-view visit. */
    private var preservedMultiBlockSelection: DistillBlockSelection? = null

    val hasUnsavedChanges: Boolean
        get() = if (styleId == null) {
            workingBlocks.any { it.content.isNotBlank() } ||
                workingBlocks.map { it.title to it.enabled } != baseBlocks.map { it.title to it.enabled }
        } else {
            !blocksSemanticallyEqual(workingBlocks, baseBlocks)
        }

    fun updateViewMode(target: EditorViewMode) {
        if (viewMode == target) return
        when (target) {
            EditorViewMode.BLOCKS -> {
                val sel = blockSelection
                if (sel != null) {
                    val focusId = sel.focus.blockId
                    focusedBlockId = focusId
                    if (sel.anchor.blockId == sel.focus.blockId) {
                        preservedMultiBlockSelection = null
                        val blockContent = workingBlocks.firstOrNull { it.id == focusId }?.content.orEmpty()
                        val a = DistillEditing.snapSurrogateOffset(blockContent, sel.anchor.offset, false)
                        val f = DistillEditing.snapSurrogateOffset(blockContent, sel.focus.offset, false)
                        val currentTfv = blockTextFieldValues[focusId]
                        blockTextFieldValues = blockTextFieldValues + (
                            focusId to TextFieldValue(
                                text = blockContent,
                                selection = TextRange(a, f),
                                composition = currentTfv?.composition?.clampToLength(blockContent.length),
                            )
                        )
                    } else {
                        // Keep exact cross-block directed selection so switching right back restores both endpoints.
                        preservedMultiBlockSelection = sel
                        val focusContent = workingBlocks.firstOrNull { it.id == focusId }?.content.orEmpty()
                        val focusOffset = DistillEditing.snapSurrogateOffset(focusContent, sel.focus.offset, false)
                        blockTextFieldValues = blockTextFieldValues + (
                            focusId to TextFieldValue(
                                text = focusContent,
                                selection = TextRange(focusOffset, focusOffset),
                            )
                        )
                    }
                }
            }
            EditorViewMode.WHOLE -> {
                val restoreSel = preservedMultiBlockSelection ?: blockSelection
                val bufSel = restoreSel?.let { wholeDocument.toBufferSelection(it) }
                    ?: DistillBufferSelection.collapsed(0)
                val activeComp = focusedBlockId?.let { id ->
                    val tfv = blockTextFieldValues[id]
                    val span = wholeDocument.spanOf(id)
                    if (tfv?.composition != null && span != null) {
                        val comp = tfv.composition!!
                        val start = (span.startOffset + comp.min).coerceIn(span.startOffset, span.endOffset)
                        val end = (span.startOffset + comp.max).coerceIn(start, span.endOffset)
                        if (start < end) TextRange(start, end) else null
                    } else null
                }
                wholeTextFieldValue = TextFieldValue(
                    text = wholeDocument.text,
                    selection = TextRange(bufSel.anchor, bufSel.focus),
                    composition = activeComp,
                )
                blockSelection = wholeDocument.toBlockSelection(bufSel)
            }
        }
        viewMode = target
    }

    /**
     * Handle Compose `BasicTextField` updates in whole-document continuous mode.
     * Routes every text/selection/composing change through [DistillWholeDocument.applyTextFieldUpdate]
     * so structural newlines, empty blocks, cross-boundary replacements, surrogate pairs, and IME
     * composition sessions are all preserved without ever scanning for newlines or sentinel chars.
     */
    fun onWholeTextFieldValueChange(incoming: TextFieldValue) {
        val oldSel = DistillBufferSelection(
            anchor = wholeTextFieldValue.selection.start,
            focus = wholeTextFieldValue.selection.end,
        )
        val oldComp = wholeTextFieldValue.composition?.toDistillRange()
        val newSel = DistillBufferSelection(
            anchor = incoming.selection.start,
            focus = incoming.selection.end,
        )
        val newComp = incoming.composition?.toDistillRange()

        val beforeDoc = wholeDocument
        val beforeSelection = blockSelection

        val editResult = beforeDoc.applyTextFieldUpdate(
            oldSelection = oldSel,
            oldComposing = oldComp,
            newText = incoming.text,
            newSelection = newSel,
            newComposing = newComp,
        )

        val nextTfv = TextFieldValue(
            text = editResult.document.text,
            selection = TextRange(editResult.selection.anchor, editResult.selection.focus),
            composition = editResult.composing?.let { TextRange(it.start, it.end) },
        )

        wholeTextFieldValue = nextTfv
        blockSelection = editResult.blockSelection
        preservedMultiBlockSelection = null
        editResult.blockSelection?.focus?.blockId?.let { focusedBlockId = it }

        if (!editResult.blocksChanged) {
            return
        }

        val nowMs = System.currentTimeMillis()
        val nextFullBlocks = rebuildFullBlocks(editResult.document.blocks, nowMs)
        val groupKey = computeCoalesceKey(
            beforeDoc = beforeDoc,
            afterDoc = editResult.document,
            changedBlockIds = editResult.changedBlockIds,
            composingActive = editResult.composing != null,
        )
        history.record(
            beforeBlocks = beforeDoc.blocks,
            afterBlocks = editResult.document.blocks,
            selectionBefore = beforeSelection,
            selectionAfter = editResult.blockSelection,
            groupKey = groupKey,
            nowMs = nowMs,
        )
        wholeDocument = editResult.document
        workingBlocks = nextFullBlocks
        syncPerBlockFieldsFromWorking(changedIds = editResult.changedBlockIds)
        markDirty()
    }

    /** Place the cursor into a specific block in whole-document view (e.g. tapping an empty block header). */
    fun focusBlockInWholeView(blockId: String, atEnd: Boolean = true) {
        val span = wholeDocument.spanOf(blockId) ?: return
        val offset = if (atEnd) span.endOffset else span.startOffset
        val sel = DistillBufferSelection.collapsed(offset)
        wholeTextFieldValue = TextFieldValue(
            text = wholeDocument.text,
            selection = TextRange(offset, offset),
            composition = null,
        )
        blockSelection = wholeDocument.toBlockSelection(sel)
        preservedMultiBlockSelection = null
        focusedBlockId = blockId
    }

    /** Handle Compose `BasicTextField` updates for a single block inside Block view. */
    fun onBlockTextFieldValueChange(blockId: String, incoming: TextFieldValue) {
        val index = workingBlocks.indexOfFirst { it.id == blockId }
        if (index < 0) return
        val block = workingBlocks[index]
        val clampedStart = DistillEditing.snapSurrogateOffset(incoming.text, incoming.selection.start, false)
        val clampedEnd = DistillEditing.snapSurrogateOffset(incoming.text, incoming.selection.end, false)
        val nextField = incoming.copy(selection = TextRange(clampedStart, clampedEnd))

        blockTextFieldValues = blockTextFieldValues + (blockId to nextField)
        focusedBlockId = blockId
        preservedMultiBlockSelection = null

        val beforeSelection = blockSelection
        val nextBlockSelection = DistillBlockSelection(
            anchor = DistillBlockAnchor(blockId = blockId, offset = clampedStart),
            focus = DistillBlockAnchor(blockId = blockId, offset = clampedEnd),
        )
        blockSelection = nextBlockSelection

        if (incoming.text == block.content) {
            return
        }

        val nowMs = System.currentTimeMillis()
        val beforeEditable = wholeDocument.blocks
        val updatedBlock = block.copy(content = incoming.text, updatedAt = nowMs)
        metadataCache[blockId] = updatedBlock
        val nextBlocks = workingBlocks.toMutableList().apply { set(index, updatedBlock) }.normalizedOrder()
        val nextDoc = DistillWholeDocument.fromDistillBlocks(nextBlocks)

        val deltaLen = kotlin.math.abs(incoming.text.length - block.content.length)
        val groupKey = if (deltaLen <= 2 && incoming.composition == null) "block_edit:$blockId" else null
        history.record(
            beforeBlocks = beforeEditable,
            afterBlocks = nextDoc.blocks,
            selectionBefore = beforeSelection,
            selectionAfter = nextBlockSelection,
            groupKey = groupKey,
            nowMs = nowMs,
        )

        workingBlocks = nextBlocks
        wholeDocument = nextDoc
        syncWholeTextFieldSelectionFromBlockSelection(nextDoc, nextBlockSelection, nextField.composition, blockId)
        markDirty()
    }

    fun onBlockFocused(blockId: String) {
        if (focusedBlockId == blockId) return
        focusedBlockId = blockId
        val tfv = blockTextFieldValues[blockId]
        if (tfv != null && preservedMultiBlockSelection == null) {
            blockSelection = DistillBlockSelection(
                anchor = DistillBlockAnchor(blockId, tfv.selection.start),
                focus = DistillBlockAnchor(blockId, tfv.selection.end),
            )
        }
    }

    fun renameBlock(blockId: String, newTitle: String) {
        val index = workingBlocks.indexOfFirst { it.id == blockId }
        if (index < 0) return
        val current = workingBlocks[index]
        if (current.title == newTitle) return
        applyStructuralBlockEdit(
            nextBlocks = workingBlocks.toMutableList().apply {
                set(index, current.copy(title = newTitle, updatedAt = System.currentTimeMillis()))
            },
            nextSelection = blockSelection,
        )
    }

    fun setBlockEnabled(blockId: String, enabled: Boolean) {
        val index = workingBlocks.indexOfFirst { it.id == blockId }
        if (index < 0) return
        val current = workingBlocks[index]
        if (current.enabled == enabled) return
        applyStructuralBlockEdit(
            nextBlocks = workingBlocks.toMutableList().apply {
                set(index, current.copy(enabled = enabled, updatedAt = System.currentTimeMillis()))
            },
            nextSelection = blockSelection,
        )
    }

    fun moveBlock(fromIndex: Int, toIndex: Int) {
        if (fromIndex !in workingBlocks.indices || toIndex !in workingBlocks.indices || fromIndex == toIndex) return
        val next = workingBlocks.toMutableList()
        val moved = next.removeAt(fromIndex)
        next.add(toIndex, moved)
        applyStructuralBlockEdit(
            nextBlocks = next,
            nextSelection = blockSelection,
        )
    }

    fun addCustomBlock(title: String, initialContent: String = ""): DistillBlock {
        val nowMs = System.currentTimeMillis()
        val created = DistillBlock(
            id = Uuid.random().toString(),
            key = null,
            title = title,
            content = initialContent,
            enabled = true,
            orderIndex = workingBlocks.size,
            revision = 1L,
            updatedAt = nowMs,
        )
        val nextSel = DistillBlockSelection(
            anchor = DistillBlockAnchor(created.id, initialContent.length),
            focus = DistillBlockAnchor(created.id, initialContent.length),
        )
        applyStructuralBlockEdit(
            nextBlocks = workingBlocks + created,
            nextSelection = nextSel,
        )
        focusedBlockId = created.id
        return created
    }

    fun deleteBlock(blockId: String) {
        val index = workingBlocks.indexOfFirst { it.id == blockId }
        if (index < 0 || workingBlocks.size <= 1) return
        val next = workingBlocks.filterNot { it.id == blockId }
        val neighbor = next.getOrNull((index - 1).coerceAtLeast(0)) ?: next.firstOrNull()
        val nextSel = neighbor?.let {
            DistillBlockSelection(
                anchor = DistillBlockAnchor(it.id, it.content.length),
                focus = DistillBlockAnchor(it.id, it.content.length),
            )
        }
        applyStructuralBlockEdit(
            nextBlocks = next,
            nextSelection = nextSel,
        )
        focusedBlockId = neighbor?.id
    }

    fun undo(): Boolean {
        val step = history.undo(wholeDocument.blocks) ?: return false
        applyUndoRedoStep(step.blocks, step.selection)
        return true
    }

    fun redo(): Boolean {
        val step = history.redo(wholeDocument.blocks) ?: return false
        applyUndoRedoStep(step.blocks, step.selection)
        return true
    }

    fun extractSelectedPlainText(): String {
        return when (viewMode) {
            EditorViewMode.WHOLE -> {
                val sel = DistillBufferSelection(
                    anchor = wholeTextFieldValue.selection.start,
                    focus = wholeTextFieldValue.selection.end,
                )
                wholeDocument.extractClipboardText(sel)
            }
            EditorViewMode.BLOCKS -> {
                val id = focusedBlockId ?: return ""
                val tfv = blockTextFieldValues[id] ?: return ""
                if (tfv.selection.collapsed) "" else tfv.text.substring(tfv.selection.min, tfv.selection.max)
            }
        }
    }

    fun restoreSelectionFromSaved(selection: DistillBlockSelection?, savedViewMode: EditorViewMode?) {
        if (savedViewMode != null && savedViewMode != viewMode) {
            updateViewMode(savedViewMode)
        }
        if (selection == null) return
        val bufSel = wholeDocument.toBufferSelection(selection) ?: return
        blockSelection = wholeDocument.toBlockSelection(bufSel)
        focusedBlockId = selection.focus.blockId
        if (viewMode == EditorViewMode.WHOLE) {
            wholeTextFieldValue = wholeTextFieldValue.copy(
                selection = TextRange(bufSel.anchor, bufSel.focus),
                composition = null,
            )
        } else if (selection.anchor.blockId == selection.focus.blockId) {
            val id = selection.focus.blockId
            val content = workingBlocks.firstOrNull { it.id == id }?.content.orEmpty()
            val a = DistillEditing.snapSurrogateOffset(content, selection.anchor.offset, false)
            val f = DistillEditing.snapSurrogateOffset(content, selection.focus.offset, false)
            blockTextFieldValues = blockTextFieldValues + (
                id to TextFieldValue(text = content, selection = TextRange(a, f))
            )
        } else {
            preservedMultiBlockSelection = selection
        }
    }

    /** Export lightweight recovery payload for Room `distill_draft_recovery`. */
    fun exportRecoveryPayload(): EditorDraftRecoveryPayload = EditorDraftRecoveryPayload(
        draftId = draftId,
        styleId = styleId,
        baseRevision = baseRevision,
        editSeq = editSeq,
        blocks = workingBlocks,
        selection = preservedMultiBlockSelection ?: blockSelection,
        viewMode = viewMode.key,
        updatedAt = System.currentTimeMillis(),
    )

    /** Apply a previously persisted local recovery draft when reopening after interruption/failure. */
    fun applyRecoveredDraft(payload: EditorDraftRecoveryPayload) {
        if (payload.draftId != null && payload.draftId != draftId) return
        if (payload.blocks.isEmpty()) return
        val normalized = payload.blocks.normalizedOrder()
        normalized.forEach { metadataCache[it.id] = it }
        workingBlocks = normalized
        val nextDoc = DistillWholeDocument.fromDistillBlocks(normalized)
        wholeDocument = nextDoc
        syncAllFieldsToDocument(nextDoc, payload.selection)
        viewMode = EditorViewMode.fromKey(payload.viewMode)
        recoveredDraftNotice = true
        markDirty()
    }

    /**
     * Build a compare-and-update request covering only changed blocks and order since [baseBlocks].
     * Unresolved conflicted blocks and order are NEVER included unless explicitly authorized via
     * [forceOverwriteBlockIds] / [forceOverwriteOrder], preventing passive flushes from overwriting.
     */
    fun buildUpdateRequest(
        targetStyleId: String,
        forceOverwriteBlockIds: Set<String> = emptySet(),
        forceOverwriteOrder: Boolean = false,
    ): PreparedEditorUpdate? {
        val snapshotWorking = workingBlocks.normalizedOrder()
        val snapshotBase = baseBlocks.normalizedOrder()
        val baseById = snapshotBase.associateBy { it.id }
        val workingById = snapshotWorking.associateBy { it.id }
        val patches = ArrayList<DistillBlockPatch>()

        fun blockAllowed(blockId: String): Boolean =
            blockId !in conflictedBlockIds || blockId in forceOverwriteBlockIds

        snapshotWorking.forEachIndexed { index, current ->
            if (!blockAllowed(current.id)) return@forEachIndexed
            val base = baseById[current.id]
            if (base == null) {
                val anchorId = snapshotWorking.take(index).lastOrNull { it.id in baseById }?.id
                patches.add(
                    DistillBlockPatch(
                        blockId = current.id,
                        action = DistillBlockPatchAction.ADD,
                        newBlock = current,
                        insertAfterBlockId = anchorId,
                    )
                )
            } else {
                val titleChange = if (current.title != base.title) DistillFieldChange(base.title, current.title) else null
                val enabledChange = if (current.enabled != base.enabled) DistillFieldChange(base.enabled, current.enabled) else null
                val contentChange = if (current.content != base.content) DistillFieldChange(base.content, current.content) else null
                val formatChange = if (current.formatOverride != base.formatOverride) {
                    DistillFieldChange(base.formatOverride, current.formatOverride)
                } else null
                val keyChange = if (current.key != base.key) DistillFieldChange(base.key, current.key) else null
                if (titleChange != null || enabledChange != null || contentChange != null || formatChange != null || keyChange != null) {
                    patches.add(
                        DistillBlockPatch(
                            blockId = current.id,
                            action = DistillBlockPatchAction.UPDATE,
                            title = titleChange,
                            enabled = enabledChange,
                            content = contentChange,
                            formatOverride = formatChange,
                            key = keyChange,
                        )
                    )
                }
            }
        }

        for (base in snapshotBase) {
            if (base.id !in workingById && blockAllowed(base.id)) {
                patches.add(
                    DistillBlockPatch(
                        blockId = base.id,
                        action = DistillBlockPatchAction.DELETE,
                        baseContent = base.content,
                        baseTitle = base.title,
                    )
                )
            }
        }

        val orderAllowed = !orderConflicted || forceOverwriteOrder
        val baseOrder = if (orderConflicted && forceOverwriteOrder) {
            conflictedBaseOrder ?: snapshotBase.map { it.id }
        } else {
            snapshotBase.map { it.id }
        }
        val workingOrder = snapshotWorking.map { it.id }
        val orderChange = if (orderAllowed && baseOrder != workingOrder) {
            DistillFieldChange(baseOrder, workingOrder)
        } else null

        if (patches.isEmpty() && orderChange == null) {
            return null
        }

        val forceFields = if (forceOverwriteOrder && orderChange != null) setOf("blockOrder") else emptySet()
        val opId = if (forceOverwriteBlockIds.isNotEmpty() || forceOverwriteOrder) {
            Uuid.random().toString()
        } else {
            ensurePendingOperationId()
        }
        val request = DistillStyleUpdateRequest(
            operationId = opId,
            styleId = targetStyleId,
            baseRevision = baseRevision,
            blockPatches = patches,
            blockOrderChange = orderChange,
            forceOverwriteFields = forceFields,
            forceOverwriteBlockIds = forceOverwriteBlockIds,
        )
        return PreparedEditorUpdate(
            request = request,
            submittedBlocks = snapshotWorking,
            submittedEditSeq = editSeq,
            forcedBlockIds = forceOverwriteBlockIds,
            forcedOrder = forceOverwriteOrder,
        )
    }

    fun markSaving() {
        saveStatus = EditorSaveStatus.SAVING
        lastErrorMessage = null
    }

    /**
     * Reconcile a style creation response. Returns true if [created] already reflects our submitted
     * blocks, or false if the sibling Source tab created [draftId] first and our local edits still
     * need an `updateStyle` pass.
     */
    fun onStyleCreated(
        created: DistillStyleDetail,
        submittedBlocks: List<DistillBlock>,
        submittedEditSeq: Long,
    ): Boolean {
        if (created.id != draftId) return false
        val createdIds = created.blocks.map { it.id }.toSet()
        val submittedIds = submittedBlocks.map { it.id }.toSet()
        if (createdIds != submittedIds) {
            adoptExternallyCreatedStyle(created)
            return false
        }
        styleId = created.id
        onSaveApplied(
            serverStyle = created,
            submittedBlocks = submittedBlocks,
            submittedEditSeq = submittedEditSeq,
            appliedBlockIds = submittedBlocks.map { it.id },
            appliedFields = emptyList(),
            forcedBlockIds = emptySet(),
            forcedOrder = false,
        )
        return true
    }

    /**
     * Anchors this unpersisted session onto [detail] created by the sibling Source tab for our
     * shared [draftId], remapping edits on initial empty built-in slots onto [detail.blocks] by
     * exact ID or unique built-in key (never by title) while keeping all user edits dirty.
     */
    fun adoptExternallyCreatedStyle(detail: DistillStyleDetail) {
        if (detail.id != draftId) return
        val serverNormalized = detail.blocks.normalizedOrder()
        serverNormalized.forEach { metadataCache[it.id] = it }
        styleId = detail.id
        lastConfirmedDetail = detail
        baseRevision = detail.revision
        baseBlocks = serverNormalized
        pendingOperationId = null

        if (!hasUnsavedChanges) {
            workingBlocks = serverNormalized
            val nextDoc = DistillWholeDocument.fromDistillBlocks(serverNormalized)
            wholeDocument = nextDoc
            syncAllFieldsToDocument(nextDoc, preservedMultiBlockSelection ?: blockSelection)
            if (saveStatus == EditorSaveStatus.IDLE) {
                saveStatus = EditorSaveStatus.SAVED
            }
            return
        }

        val serverById = serverNormalized.associateBy { it.id }
        val serverByUniqueKey = serverNormalized
            .filter { !it.key.isNullOrBlank() }
            .groupBy { it.key!! }
            .filterValues { it.size == 1 }
            .mapValues { it.value.first() }
        val remappedIdMap = LinkedHashMap<String, String>()
        val usedServerIds = HashSet<String>()
        val remappedWorking = ArrayList<DistillBlock>(maxOf(workingBlocks.size, serverNormalized.size))

        for (local in workingBlocks) {
            val direct = serverById[local.id]
            val keyMatched = if (direct == null && local.id in initialTemplateBlockIds && !local.key.isNullOrBlank()) {
                serverByUniqueKey[local.key]
            } else null
            val targetServer = direct ?: keyMatched
            if (targetServer != null && usedServerIds.add(targetServer.id)) {
                remappedIdMap[local.id] = targetServer.id
                val origTemplate = initialTemplateBlockSnapshotById[local.id]
                val titleEdited = origTemplate == null || local.title != origTemplate.title
                val enabledEdited = origTemplate == null || local.enabled != origTemplate.enabled
                val contentEdited = origTemplate == null || local.content != origTemplate.content
                val formatEdited = origTemplate == null || local.formatOverride != origTemplate.formatOverride
                val merged = targetServer.copy(
                    title = if (titleEdited) local.title else targetServer.title,
                    enabled = if (enabledEdited) local.enabled else targetServer.enabled,
                    content = if (contentEdited) local.content else targetServer.content,
                    formatOverride = if (formatEdited) local.formatOverride else targetServer.formatOverride,
                    updatedAt = if (contentEdited || titleEdited || enabledEdited || formatEdited) {
                        local.updatedAt
                    } else {
                        targetServer.updatedAt
                    },
                )
                metadataCache[merged.id] = merged
                remappedWorking.add(merged)
            } else {
                metadataCache[local.id] = local
                remappedWorking.add(local)
            }
        }
        for (srv in serverNormalized) {
            if (srv.id !in usedServerIds) {
                remappedWorking.add(srv)
            }
        }

        val normalizedWorking = remappedWorking.normalizedOrder()
        val prevSel = preservedMultiBlockSelection ?: blockSelection
        val remappedSel = prevSel?.let { sel ->
            DistillBlockSelection(
                anchor = sel.anchor.copy(blockId = remappedIdMap[sel.anchor.blockId] ?: sel.anchor.blockId),
                focus = sel.focus.copy(blockId = remappedIdMap[sel.focus.blockId] ?: sel.focus.blockId),
            )
        }
        workingBlocks = normalizedWorking
        val nextDoc = DistillWholeDocument.fromDistillBlocks(normalizedWorking)
        wholeDocument = nextDoc
        syncAllFieldsToDocument(nextDoc, remappedSel)
        dirtyVersion++
        saveStatus = if (hasUnsavedChanges) EditorSaveStatus.DIRTY else EditorSaveStatus.SAVED
    }

    /**
     * Reconcile a confirmed server save without ever discarding keystrokes typed while the save was
     * in flight and without clearing unrelated unresolved conflicts.
     */
    fun onSaveApplied(
        serverStyle: DistillStyleDetail,
        submittedBlocks: List<DistillBlock>,
        submittedEditSeq: Long,
        appliedBlockIds: List<String> = emptyList(),
        appliedFields: List<String> = emptyList(),
        forcedBlockIds: Set<String> = emptySet(),
        forcedOrder: Boolean = false,
    ) {
        if (serverStyle.id != draftId) return
        styleId = serverStyle.id
        lastConfirmedDetail = serverStyle
        pendingOperationId = null
        lastErrorMessage = null
        recoveredDraftNotice = false

        val resolvedBlockIds = appliedBlockIds.toSet() + forcedBlockIds
        val remainingConflictedIds = conflictedBlockIds - resolvedBlockIds
        val remainingOrderConflicted = orderConflicted &&
            !forcedOrder &&
            "blockOrder" !in appliedFields

        conflictedBlockIds = remainingConflictedIds
        orderConflicted = remainingOrderConflicted
        if (remainingConflictedIds.isEmpty() && !remainingOrderConflicted) {
            conflictState = null
            conflictedBaseOrder = null
        } else {
            conflictState = conflictState?.let { prev ->
                val remainingBlockConflicts = prev.result.blockConflicts.filterNot { it.blockId in resolvedBlockIds }
                val remainingFieldConflicts = if (remainingOrderConflicted) {
                    prev.result.fieldConflicts
                } else {
                    prev.result.fieldConflicts.filterNot { it.field == "blockOrder" }
                }
                if (remainingBlockConflicts.isEmpty() && remainingFieldConflicts.isEmpty()) {
                    null
                } else {
                    prev.copy(
                        result = prev.result.copy(
                            style = serverStyle,
                            blockConflicts = remainingBlockConflicts,
                            fieldConflicts = remainingFieldConflicts,
                        ),
                    )
                }
            }
        }

        val serverNormalized = serverStyle.blocks.normalizedOrder()
        serverNormalized.forEach { metadataCache[it.id] = it }

        val prevBaseById = baseBlocks.associateBy { it.id }
        val nextBaseList = buildPreservedBaseBlocks(
            serverNormalized = serverNormalized,
            prevBaseById = prevBaseById,
            remainingConflictedIds = remainingConflictedIds,
        )
        baseBlocks = nextBaseList
        baseRevision = serverStyle.revision

        val localUnchangedSinceSubmit = editSeq == submittedEditSeq &&
            blocksSemanticallyEqual(workingBlocks, submittedBlocks)

        if (localUnchangedSinceSubmit && remainingConflictedIds.isEmpty() && !remainingOrderConflicted) {
            if (!blocksSemanticallyEqual(workingBlocks, serverNormalized)) {
                workingBlocks = serverNormalized
                val nextDoc = DistillWholeDocument.fromDistillBlocks(serverNormalized)
                wholeDocument = nextDoc
                syncAllFieldsToDocument(nextDoc, preservedMultiBlockSelection ?: blockSelection)
            }
            saveStatus = EditorSaveStatus.SAVED
        } else {
            val submittedById = submittedBlocks.associateBy { it.id }
            val workingById = workingBlocks.associateBy { it.id }
            val serverById = serverNormalized.associateBy { it.id }
            val merged = workingBlocks.map { local ->
                val sub = submittedById[local.id]
                val srv = serverById[local.id]
                if (local.id !in remainingConflictedIds &&
                    srv != null &&
                    sub != null &&
                    blockContentEqual(local, sub)
                ) {
                    srv
                } else {
                    local
                }
            }.toMutableList()
            for (srv in serverNormalized) {
                if (srv.id !in workingById && srv.id !in submittedById && srv.id !in remainingConflictedIds) {
                    merged.add(srv)
                }
            }
            val nextWorking = merged.normalizedOrder()
            if (!blocksSemanticallyEqual(nextWorking, workingBlocks)) {
                workingBlocks = nextWorking
                val nextDoc = DistillWholeDocument.fromDistillBlocks(nextWorking)
                wholeDocument = nextDoc
                syncAllFieldsToDocument(nextDoc, preservedMultiBlockSelection ?: blockSelection)
            }
            saveStatus = when {
                conflictState != null -> EditorSaveStatus.CONFLICT
                editSeq != submittedEditSeq || hasUnsavedChanges -> EditorSaveStatus.DIRTY
                else -> EditorSaveStatus.SAVED
            }
        }
    }

    /**
     * Record a partial conflict WITHOUT promoting conflicting remote block values or order into
     * [baseBlocks]. Already-applied non-conflicting blocks advance cleanly; unresolved conflicted
     * blocks keep their original pre-conflict baseline until the user explicitly decides.
     */
    fun onSaveConflict(
        conflict: DistillStyleUpdateResult.PartialConflict,
        submittedBlocks: List<DistillBlock>,
    ) {
        if (conflict.style.id != draftId) return
        lastConfirmedDetail = conflict.style
        pendingOperationId = null
        lastErrorMessage = null
        val serverNormalized = conflict.style.blocks.normalizedOrder()
        serverNormalized.forEach { metadataCache[it.id] = it }

        val appliedBlockSet = conflict.appliedBlockIds.toSet()
        val newBlockConflictsById = LinkedHashMap<String, me.rerere.rikkihub.data.distill.DistillBlockConflict>()
        conflictState?.result?.blockConflicts?.forEach { existing ->
            if (existing.blockId !in appliedBlockSet) {
                newBlockConflictsById[existing.blockId] = existing
            }
        }
        conflict.blockConflicts.forEach { incoming ->
            newBlockConflictsById[incoming.blockId] = incoming
        }

        val appliedFieldSet = conflict.appliedFields.toSet()
        val newFieldConflictsByName = LinkedHashMap<String, me.rerere.rikkihub.data.distill.DistillFieldConflict>()
        conflictState?.result?.fieldConflicts?.forEach { existing ->
            if (existing.field !in appliedFieldSet) {
                newFieldConflictsByName[existing.field] = existing
            }
        }
        conflict.fieldConflicts.forEach { incoming ->
            newFieldConflictsByName[incoming.field] = incoming
        }

        val nextConflictedIds = (conflictedBlockIds - appliedBlockSet) + newBlockConflictsById.keys
        val nextOrderConflicted = (orderConflicted && "blockOrder" !in appliedFieldSet) ||
            "blockOrder" in newFieldConflictsByName
        if (nextOrderConflicted && conflictedBaseOrder == null) {
            conflictedBaseOrder = baseBlocks.map { it.id }
        }

        val prevBaseById = baseBlocks.associateBy { it.id }
        val mergedResult = conflict.copy(
            blockConflicts = newBlockConflictsById.values.toList(),
            fieldConflicts = newFieldConflictsByName.values.toList(),
        )
        conflictState = EditorConflictState(
            result = mergedResult,
            proposedBlocks = workingBlocks.normalizedOrder(),
            proposedOrder = workingBlocks.map { it.id },
            baseBlocks = baseBlocks,
        )
        conflictedBlockIds = nextConflictedIds
        orderConflicted = nextOrderConflicted

        // Preserve original pre-conflict base for conflicted blocks; advance non-conflicting ones.
        baseBlocks = buildPreservedBaseBlocks(
            serverNormalized = serverNormalized,
            prevBaseById = prevBaseById,
            remainingConflictedIds = nextConflictedIds,
        )
        baseRevision = conflict.style.revision

        // Absorb non-conflicting server blocks while keeping user's proposed text on conflicted blocks.
        val submittedById = submittedBlocks.associateBy { it.id }
        val workingById = workingBlocks.associateBy { it.id }
        val serverById = serverNormalized.associateBy { it.id }
        val combined = ArrayList<DistillBlock>(maxOf(workingBlocks.size, serverNormalized.size))
        val seen = HashSet<String>()
        for (local in workingBlocks) {
            val srv = serverById[local.id]
            val sub = submittedById[local.id]
            val chosen = when {
                local.id in nextConflictedIds -> local
                srv != null && sub != null && blockContentEqual(local, sub) -> srv
                else -> local
            }
            combined.add(chosen)
            seen.add(chosen.id)
        }
        for (srv in serverNormalized) {
            if (seen.add(srv.id) && srv.id !in nextConflictedIds && srv.id !in workingById) {
                combined.add(srv)
            }
        }
        val nextWorking = combined.normalizedOrder()
        if (!blocksSemanticallyEqual(nextWorking, workingBlocks)) {
            workingBlocks = nextWorking
            val nextDoc = DistillWholeDocument.fromDistillBlocks(nextWorking)
            wholeDocument = nextDoc
            syncAllFieldsToDocument(nextDoc, preservedMultiBlockSelection ?: blockSelection)
        }
        saveStatus = EditorSaveStatus.CONFLICT
    }

    fun onSaveFailed(message: String?) {
        // Keep pendingOperationId and workingBlocks intact so Retry replays safely with zero data loss.
        saveStatus = EditorSaveStatus.FAILED
        lastErrorMessage = message
    }

    fun acceptLatestFromConflict() {
        val conflict = conflictState ?: return
        conflictState = null
        conflictedBlockIds = emptySet()
        orderConflicted = false
        conflictedBaseOrder = null
        forceSyncFromServer(conflict.result.style, recordUndo = true)
    }

    fun clearConflictBanner() {
        conflictState = null
        conflictedBlockIds = emptySet()
        orderConflicted = false
        conflictedBaseOrder = null
        saveStatus = if (hasUnsavedChanges) EditorSaveStatus.DIRTY else EditorSaveStatus.SAVED
    }

    fun confirmedDetailIfClean(): DistillStyleDetail? {
        val detail = lastConfirmedDetail ?: return null
        if (detail.id != draftId || styleId != draftId) return null
        if (hasUnsavedChanges || conflictState != null || conflictedBlockIds.isNotEmpty() || orderConflicted) {
            return null
        }
        if (saveStatus == EditorSaveStatus.FAILED || saveStatus == EditorSaveStatus.CONFLICT) {
            return null
        }
        return detail
    }

    /**
     * Re-instantiates an untouched, unpersisted blank draft from [template] via
     * [instantiateBlocksFromTemplate] once Room delivers the real default template (including
     * user templates that were not yet loaded on initial composition).
     *
     * Never discards edits if the user has already typed or modified blocks.
     */
    fun applyDefaultTemplateIfUntouched(template: DistillTemplate) {
        if (styleId != null || hasUnsavedChanges || editSeq > 0L) return
        if (initialTemplateLocked &&
            initialTemplateId == template.id &&
            initialTemplateSnapshot?.revision == template.revision
        ) return
        val instantiation: DistillTemplateInstantiation = instantiateBlocksFromTemplate(template)
        val normalized = instantiation.blocks.normalizedOrder()
        normalized.forEach { metadataCache[it.id] = it }
        initialTemplateId = template.id
        initialTemplateSnapshot = instantiation.boundTemplateSnapshot
        initialTemplateLocked = true
        initialTemplateBlockIds = normalized.mapTo(HashSet()) { it.id }
        initialTemplateBlockSnapshotById = normalized.associateBy { it.id }
        baseBlocks = normalized
        workingBlocks = normalized
        val nextDoc = DistillWholeDocument.fromDistillBlocks(normalized)
        wholeDocument = nextDoc
        preservedMultiBlockSelection = null
        syncAllFieldsToDocument(nextDoc, null)
    }

    /**
     * Returns the real bound [DistillTemplate] snapshot for first-time style creation aligned to
     * [submittedBlocks], or `null` if the configured user template had not loaded yet (never
     * fabricating a mismatched Brief snapshot).
     */
    fun templateSnapshotForCreate(
        targetTemplateId: String,
        submittedBlocks: List<DistillBlock>,
    ): DistillTemplate? {
        val snapshot = initialTemplateSnapshot ?: return null
        if (initialTemplateId != targetTemplateId) return null
        val snapshotById = snapshot.blocks.associateBy { it.id }
        val alignedBlocks = submittedBlocks.mapNotNull { blk ->
            snapshotById[blk.id]?.copy(
                title = blk.title,
                enabled = blk.enabled,
                formatOverride = blk.formatOverride ?: snapshotById[blk.id]?.formatOverride,
            )
        }
        return if (alignedBlocks.isNotEmpty()) snapshot.copy(blocks = alignedBlocks) else snapshot
    }

    /** Passive sync from Room Flow observation: never overwrites active unsaved user edits or wrong styles. */
    fun syncFromObservedServer(detail: DistillStyleDetail) {
        if (detail.id != draftId) return
        if (styleId == null) {
            adoptExternallyCreatedStyle(detail)
            return
        }
        lastConfirmedDetail = detail
        val serverNormalized = detail.blocks.normalizedOrder()
        serverNormalized.forEach { metadataCache[it.id] = it }
        if (conflictState != null || conflictedBlockIds.isNotEmpty() || orderConflicted) return
        if (!hasUnsavedChanges && saveStatus != EditorSaveStatus.SAVING) {
            if (detail.revision != baseRevision || !blocksSemanticallyEqual(workingBlocks, serverNormalized)) {
                baseRevision = detail.revision
                baseBlocks = serverNormalized
                workingBlocks = serverNormalized
                val nextDoc = DistillWholeDocument.fromDistillBlocks(serverNormalized)
                wholeDocument = nextDoc
                syncAllFieldsToDocument(nextDoc, preservedMultiBlockSelection ?: blockSelection)
                if (saveStatus == EditorSaveStatus.IDLE) {
                    saveStatus = EditorSaveStatus.SAVED
                }
            }
        }
    }

    /**
     * Reconcile the server result of a user-triggered Version Restore, Candidate Adopt, or Undo
     * while strictly preserving any keystrokes or structural edits the user made AFTER starting
     * the operation.
     */
    fun applyServerOperationResult(
        detail: DistillStyleDetail,
        preActionBlocks: List<DistillBlock>,
        preActionEditSeq: Long,
        recordUndo: Boolean = true,
    ) {
        if (detail.id != draftId) return
        if (editSeq == preActionEditSeq && blocksSemanticallyEqual(workingBlocks, preActionBlocks)) {
            forceSyncFromServer(detail, recordUndo = recordUndo)
            return
        }

        val serverNormalized = detail.blocks.normalizedOrder()
        serverNormalized.forEach { metadataCache[it.id] = it }
        val preById = preActionBlocks.associateBy { it.id }
        val curById = workingBlocks.associateBy { it.id }
        val srvById = serverNormalized.associateBy { it.id }

        val mergedWorking = ArrayList<DistillBlock>(maxOf(serverNormalized.size, workingBlocks.size))
        val mergedBase = ArrayList<DistillBlock>(serverNormalized.size)
        val seenIds = HashSet<String>()

        for (srv in serverNormalized) {
            seenIds.add(srv.id)
            val pre = preById[srv.id]
            val cur = curById[srv.id]
            val userEdited = cur != null && (pre == null || !blockContentEqual(cur, pre))
            val userDeleted = cur == null && pre != null
            val serverChanged = pre == null || !blockContentEqual(srv, pre)

            when {
                userEdited -> {
                    mergedWorking.add(cur!!)
                    if (serverChanged && pre != null && !blockContentEqual(cur, srv)) {
                        // Both server operation and post-start typing modified this exact block:
                        // keep user's typed text AND keep original pre-action base so next save
                        // compares honestly instead of silently overwriting either version.
                        mergedBase.add(pre)
                    } else {
                        mergedBase.add(srv)
                    }
                }
                userDeleted && !serverChanged -> {
                    mergedBase.add(srv)
                }
                else -> {
                    mergedWorking.add(srv)
                    mergedBase.add(srv)
                }
            }
        }

        // Preserve any custom blocks the user added after starting the operation.
        for (cur in workingBlocks) {
            if (seenIds.add(cur.id) && cur.id !in preById && cur.id !in srvById) {
                mergedWorking.add(cur)
            }
        }

        val normalizedWorking = mergedWorking.normalizedOrder()
        val normalizedBase = mergedBase.normalizedOrder()
        val beforeEditable = wholeDocument.blocks
        val beforeSel = preservedMultiBlockSelection ?: blockSelection
        val nextDoc = DistillWholeDocument.fromDistillBlocks(normalizedWorking)
        if (recordUndo && beforeEditable != nextDoc.blocks) {
            history.record(
                beforeBlocks = beforeEditable,
                afterBlocks = nextDoc.blocks,
                selectionBefore = beforeSel,
                selectionAfter = nextDoc.toBlockSelection(
                    beforeSel?.let { nextDoc.toBufferSelection(it) } ?: DistillBufferSelection.collapsed(0),
                ),
                groupKey = null,
            )
            canUndo = history.canUndo
            canRedo = history.canRedo
        }

        styleId = detail.id
        lastConfirmedDetail = detail
        baseRevision = detail.revision
        baseBlocks = normalizedBase
        workingBlocks = normalizedWorking
        wholeDocument = nextDoc
        conflictState = null
        conflictedBlockIds = emptySet()
        orderConflicted = false
        conflictedBaseOrder = null
        pendingOperationId = null
        lastErrorMessage = null
        recoveredDraftNotice = false
        syncAllFieldsToDocument(nextDoc, beforeSel)
        dirtyVersion++
        saveStatus = if (hasUnsavedChanges) EditorSaveStatus.DIRTY else EditorSaveStatus.SAVED
    }

    /** Authoritative reload used when user explicitly chooses Keep Latest or no post-start edits occurred. */
    fun forceSyncFromServer(detail: DistillStyleDetail, recordUndo: Boolean = false) {
        if (detail.id != draftId) return
        val serverNormalized = detail.blocks.normalizedOrder()
        serverNormalized.forEach { metadataCache[it.id] = it }
        val beforeEditable = wholeDocument.blocks
        val beforeSel = preservedMultiBlockSelection ?: blockSelection
        val nextDoc = DistillWholeDocument.fromDistillBlocks(serverNormalized)
        if (recordUndo && beforeEditable != nextDoc.blocks) {
            history.record(
                beforeBlocks = beforeEditable,
                afterBlocks = nextDoc.blocks,
                selectionBefore = beforeSel,
                selectionAfter = nextDoc.toBlockSelection(
                    beforeSel?.let { nextDoc.toBufferSelection(it) } ?: DistillBufferSelection.collapsed(0),
                ),
                groupKey = null,
            )
            canUndo = history.canUndo
            canRedo = history.canRedo
        }
        styleId = detail.id
        lastConfirmedDetail = detail
        baseRevision = detail.revision
        baseBlocks = serverNormalized
        workingBlocks = serverNormalized
        wholeDocument = nextDoc
        conflictState = null
        conflictedBlockIds = emptySet()
        orderConflicted = false
        conflictedBaseOrder = null
        pendingOperationId = null
        lastErrorMessage = null
        recoveredDraftNotice = false
        syncAllFieldsToDocument(nextDoc, beforeSel)
        saveStatus = EditorSaveStatus.SAVED
    }

    private fun buildPreservedBaseBlocks(
        serverNormalized: List<DistillBlock>,
        prevBaseById: Map<String, DistillBlock>,
        remainingConflictedIds: Set<String>,
    ): List<DistillBlock> {
        val result = ArrayList<DistillBlock>(serverNormalized.size + remainingConflictedIds.size)
        val seen = HashSet<String>()
        for (srv in serverNormalized) {
            if (srv.id in remainingConflictedIds) {
                val origBase = prevBaseById[srv.id]
                if (origBase != null) {
                    result.add(origBase)
                    seen.add(origBase.id)
                }
                // If origBase == null (ALREADY_EXISTS conflict on a local ADD), keep absent from baseBlocks.
            } else {
                result.add(srv)
                seen.add(srv.id)
            }
        }
        // Keep remotely-deleted conflicted blocks in baseBlocks with their original base entry.
        for (id in remainingConflictedIds) {
            if (id !in seen) {
                prevBaseById[id]?.let { orig ->
                    result.add(orig)
                    seen.add(orig.id)
                }
            }
        }
        return result.normalizedOrder()
    }

    private fun applyStructuralBlockEdit(
        nextBlocks: List<DistillBlock>,
        nextSelection: DistillBlockSelection?,
    ) {
        val normalized = nextBlocks.normalizedOrder()
        normalized.forEach { metadataCache[it.id] = it }
        val beforeEditable = wholeDocument.blocks
        val beforeSel = preservedMultiBlockSelection ?: blockSelection
        val nextDoc = DistillWholeDocument.fromDistillBlocks(normalized)
        val clampedSel = nextSelection?.let { sel ->
            nextDoc.toBufferSelection(sel)?.let { nextDoc.toBlockSelection(it) }
        } ?: nextDoc.toBlockSelection(DistillBufferSelection.collapsed(0))

        history.record(
            beforeBlocks = beforeEditable,
            afterBlocks = nextDoc.blocks,
            selectionBefore = beforeSel,
            selectionAfter = clampedSel,
            groupKey = null,
        )
        workingBlocks = normalized
        wholeDocument = nextDoc
        preservedMultiBlockSelection = null
        syncAllFieldsToDocument(nextDoc, clampedSel)
        markDirty()
    }

    private fun applyUndoRedoStep(
        restoredEditable: List<DistillEditableBlock>,
        restoredSelection: DistillBlockSelection?,
    ) {
        val nowMs = System.currentTimeMillis()
        val restoredFull = rebuildFullBlocks(restoredEditable, nowMs)
        val nextDoc = DistillWholeDocument.fromDistillBlocks(restoredFull)
        workingBlocks = restoredFull
        wholeDocument = nextDoc
        preservedMultiBlockSelection = null
        syncAllFieldsToDocument(nextDoc, restoredSelection)
        markDirty()
    }

    private fun rebuildFullBlocks(
        editable: List<DistillEditableBlock>,
        nowMs: Long,
    ): List<DistillBlock> {
        val workingById = workingBlocks.associateBy { it.id }
        val baseById = baseBlocks.associateBy { it.id }
        return editable.mapIndexed { index, item ->
            val existing = workingById[item.blockId] ?: metadataCache[item.blockId] ?: baseById[item.blockId]
            val built = existing?.copy(
                key = item.key,
                title = item.title,
                content = item.content,
                enabled = item.enabled,
                orderIndex = index,
                updatedAt = if (existing.content != item.content || existing.title != item.title || existing.enabled != item.enabled) {
                    nowMs
                } else {
                    existing.updatedAt
                },
            ) ?: DistillBlock(
                id = item.blockId,
                key = item.key,
                title = item.title,
                content = item.content,
                enabled = item.enabled,
                orderIndex = index,
                revision = 1L,
                updatedAt = nowMs,
            )
            metadataCache[built.id] = built
            built
        }
    }

    private fun syncPerBlockFieldsFromWorking(changedIds: Set<String>) {
        val nextMap = LinkedHashMap<String, TextFieldValue>(workingBlocks.size)
        for (block in workingBlocks) {
            val prev = blockTextFieldValues[block.id]
            nextMap[block.id] = if (prev != null && block.id !in changedIds && prev.text == block.content) {
                prev
            } else {
                val anchor = blockSelection?.takeIf { it.focus.blockId == block.id }?.focus?.offset
                    ?: block.content.length
                val clamped = DistillEditing.snapSurrogateOffset(block.content, anchor, false)
                TextFieldValue(text = block.content, selection = TextRange(clamped, clamped))
            }
        }
        blockTextFieldValues = nextMap
    }

    private fun syncWholeTextFieldSelectionFromBlockSelection(
        doc: DistillWholeDocument,
        sel: DistillBlockSelection,
        localComposing: TextRange?,
        blockId: String,
    ) {
        val bufSel = doc.toBufferSelection(sel) ?: DistillBufferSelection.collapsed(0)
        val span = doc.spanOf(blockId)
        val mappedComp = if (localComposing != null && span != null) {
            val s = (span.startOffset + localComposing.min).coerceIn(span.startOffset, span.endOffset)
            val e = (span.startOffset + localComposing.max).coerceIn(s, span.endOffset)
            if (s < e) TextRange(s, e) else null
        } else null
        wholeTextFieldValue = TextFieldValue(
            text = doc.text,
            selection = TextRange(bufSel.anchor, bufSel.focus),
            composition = mappedComp,
        )
    }

    private fun syncAllFieldsToDocument(
        doc: DistillWholeDocument,
        preferredSelection: DistillBlockSelection?,
    ) {
        val bufSel = preferredSelection?.let { doc.toBufferSelection(it) }
            ?: DistillBufferSelection.collapsed(0)
        val resolvedSel = doc.toBlockSelection(bufSel)
        wholeTextFieldValue = TextFieldValue(
            text = doc.text,
            selection = TextRange(bufSel.anchor, bufSel.focus),
            composition = null,
        )
        blockSelection = resolvedSel
        focusedBlockId = resolvedSel?.focus?.blockId ?: workingBlocks.firstOrNull()?.id

        val nextMap = LinkedHashMap<String, TextFieldValue>(workingBlocks.size)
        for (block in workingBlocks) {
            val localRange = if (resolvedSel != null &&
                resolvedSel.anchor.blockId == block.id &&
                resolvedSel.focus.blockId == block.id
            ) {
                val a = DistillEditing.snapSurrogateOffset(block.content, resolvedSel.anchor.offset, false)
                val f = DistillEditing.snapSurrogateOffset(block.content, resolvedSel.focus.offset, false)
                TextRange(a, f)
            } else if (resolvedSel != null && resolvedSel.focus.blockId == block.id) {
                val f = DistillEditing.snapSurrogateOffset(block.content, resolvedSel.focus.offset, false)
                TextRange(f, f)
            } else {
                TextRange(block.content.length, block.content.length)
            }
            nextMap[block.id] = TextFieldValue(text = block.content, selection = localRange)
        }
        blockTextFieldValues = nextMap
    }

    private fun markDirty() {
        canUndo = history.canUndo
        canRedo = history.canRedo
        pendingOperationId = null
        editSeq++
        dirtyVersion++
        if (conflictState == null) {
            saveStatus = if (hasUnsavedChanges) EditorSaveStatus.DIRTY else EditorSaveStatus.SAVED
        } else {
            saveStatus = EditorSaveStatus.CONFLICT
        }
    }

    private fun computeCoalesceKey(
        beforeDoc: DistillWholeDocument,
        afterDoc: DistillWholeDocument,
        changedBlockIds: Set<String>,
        composingActive: Boolean,
    ): String? {
        if (composingActive) return null
        if (changedBlockIds.size != 1) return null
        val id = changedBlockIds.first()
        val beforeContent = beforeDoc.blocks.firstOrNull { it.blockId == id }?.content.orEmpty()
        val afterContent = afterDoc.blocks.firstOrNull { it.blockId == id }?.content.orEmpty()
        val delta = kotlin.math.abs(afterContent.length - beforeContent.length)
        if (delta > 2) return null
        if (afterContent.count { it == '\n' } != beforeContent.count { it == '\n' }) return null
        return "whole_edit:$id"
    }
}

/**
 * Process-scoped cache retaining live [EditorSessionController] instances across configuration changes
 * (rotation, IME resize, tab switches) keyed strictly by immutable [draftId] (never a global null key).
 */
internal object EditorSessionRegistry {
    private const val MAX_CACHED_SESSIONS = 16
    private val sessions = LinkedHashMap<String, EditorSessionController>()

    @Synchronized
    fun obtain(
        draftId: String,
        persistedStyleId: String?,
        detail: DistillStyleDetail?,
        resolvedDefaultTemplate: DistillTemplate? = null,
        allowLockDefaultTemplate: Boolean = false,
    ): EditorSessionController {
        require(draftId.isNotBlank()) { "draftId must not be blank" }
        val validDetail = detail?.takeIf { it.id == draftId }
        val existing = sessions[draftId]
        if (existing != null) {
            if (validDetail != null) {
                existing.syncFromObservedServer(validDetail)
            } else if (resolvedDefaultTemplate != null && allowLockDefaultTemplate) {
                existing.applyDefaultTemplateIfUntouched(resolvedDefaultTemplate)
            }
            return existing
        }
        val instantiation = if (validDetail == null && resolvedDefaultTemplate != null && allowLockDefaultTemplate) {
            instantiateBlocksFromTemplate(resolvedDefaultTemplate)
        } else null
        val initialBlocks = validDetail?.blocks?.takeIf { it.isNotEmpty() }
            ?: instantiation?.blocks?.takeIf { it.isNotEmpty() }
            ?: defaultEmptyDistillBlocks()
        val controller = EditorSessionController(
            draftId = draftId,
            initialStyleId = validDetail?.id ?: persistedStyleId?.takeIf { it == draftId },
            initialBlocks = initialBlocks,
            initialRevision = validDetail?.revision ?: 0L,
            initialDetail = validDetail,
            initialIsUnpersistedTemplate = validDetail == null && persistedStyleId == null,
            initialTemplate = if (validDetail == null) resolvedDefaultTemplate?.takeIf { allowLockDefaultTemplate } else null,
            initialTemplateBoundSnapshot = instantiation?.boundTemplateSnapshot,
            initialTemplateLocked = validDetail != null || (resolvedDefaultTemplate != null && allowLockDefaultTemplate),
        )
        sessions[draftId] = controller
        trimIfNeeded(keepKey = draftId)
        return controller
    }

    private fun trimIfNeeded(keepKey: String) {
        while (sessions.size > MAX_CACHED_SESSIONS) {
            val victim = sessions.entries.firstOrNull { (key, controller) ->
                key != keepKey && !controller.hasUnsavedChanges && controller.conflictState == null
            }?.key ?: break
            sessions.remove(victim)
        }
    }
}

internal fun encodeBlockSelectionJson(selection: DistillBlockSelection?): String {
    if (selection == null) return ""
    return runCatching { JsonInstant.encodeToString(DistillBlockSelection.serializer(), selection) }.getOrDefault("")
}

internal fun decodeBlockSelectionJson(raw: String): DistillBlockSelection? {
    if (raw.isBlank()) return null
    return runCatching { JsonInstant.decodeFromString(DistillBlockSelection.serializer(), raw) }.getOrNull()
}

internal fun encodeRecoveryPayloadJson(payload: EditorDraftRecoveryPayload): String =
    JsonInstant.encodeToString(EditorDraftRecoveryPayload.serializer(), payload)

internal fun decodeRecoveryPayloadJson(raw: String): EditorDraftRecoveryPayload? =
    runCatching { JsonInstant.decodeFromString(EditorDraftRecoveryPayload.serializer(), raw) }.getOrNull()

/**
 * Compare a historical version's blocks against current draft blocks strictly by immutable [DistillBlock.id]
 * (never guessing correspondence by title).
 */
internal fun compareStyleBlocks(
    historicalBlocks: List<DistillBlock>,
    currentBlocks: List<DistillBlock>,
): List<EditorBlockComparison> {
    val historicalById = historicalBlocks.associateBy { it.id }
    val currentById = currentBlocks.associateBy { it.id }
    val orderedIds = LinkedHashSet<String>(historicalBlocks.size + currentBlocks.size).apply {
        historicalBlocks.forEach { add(it.id) }
        currentBlocks.forEach { add(it.id) }
    }
    return orderedIds.map { id ->
        val hist = historicalById[id]
        val curr = currentById[id]
        val title = curr?.title?.ifBlank { hist?.title.orEmpty() } ?: hist?.title.orEmpty()
        val key = curr?.key ?: hist?.key
        when {
            hist != null && curr == null -> EditorBlockComparison(
                blockId = id,
                key = key,
                title = title,
                status = EditorBlockDiffStatus.REMOVED_IN_CURRENT,
                historicalBlock = hist,
                currentBlock = null,
                lineDiff = splitLinesPreservingEmpty(hist.content).map { EditorDiffLine(EditorDiffLineKind.REMOVED, it) },
            )
            hist == null && curr != null -> EditorBlockComparison(
                blockId = id,
                key = key,
                title = title,
                status = EditorBlockDiffStatus.ADDED_IN_CURRENT,
                historicalBlock = null,
                currentBlock = curr,
                lineDiff = splitLinesPreservingEmpty(curr.content).map { EditorDiffLine(EditorDiffLineKind.ADDED, it) },
            )
            else -> {
                val h = hist!!
                val c = curr!!
                val same = h.content == c.content && h.title == c.title && h.enabled == c.enabled
                EditorBlockComparison(
                    blockId = id,
                    key = key,
                    title = title,
                    status = if (same) EditorBlockDiffStatus.UNCHANGED else EditorBlockDiffStatus.MODIFIED,
                    historicalBlock = h,
                    currentBlock = c,
                    lineDiff = if (h.content == c.content) emptyList() else computeLineDiff(h.content, c.content),
                )
            }
        }
    }
}

/**
 * Bounded LCS line diff that highlights exact added/removed lines for version & candidate comparisons
 * without risking O(N*M) memory explosion on extraordinarily long texts.
 */
internal fun computeLineDiff(before: String, after: String): List<EditorDiffLine> {
    if (before == after) {
        return splitLinesPreservingEmpty(after).map { EditorDiffLine(EditorDiffLineKind.UNCHANGED, it) }
    }
    val oldLines = splitLinesPreservingEmpty(before)
    val newLines = splitLinesPreservingEmpty(after)

    var prefix = 0
    val minSize = minOf(oldLines.size, newLines.size)
    while (prefix < minSize && oldLines[prefix] == newLines[prefix]) {
        prefix++
    }
    var suffix = 0
    while (suffix < minSize - prefix &&
        oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
    ) {
        suffix++
    }

    val result = ArrayList<EditorDiffLine>(oldLines.size + newLines.size)
    for (i in 0 until prefix) {
        result.add(EditorDiffLine(EditorDiffLineKind.UNCHANGED, oldLines[i]))
    }

    val midOld = oldLines.subList(prefix, oldLines.size - suffix)
    val midNew = newLines.subList(prefix, newLines.size - suffix)

    if (midOld.isEmpty()) {
        midNew.forEach { result.add(EditorDiffLine(EditorDiffLineKind.ADDED, it)) }
    } else if (midNew.isEmpty()) {
        midOld.forEach { result.add(EditorDiffLine(EditorDiffLineKind.REMOVED, it)) }
    } else if (midOld.size.toLong() * midNew.size.toLong() <= 60_000L) {
        val m = midOld.size
        val n = midNew.size
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i][j] = if (midOld[i] == midNew[j]) {
                    dp[i + 1][j + 1] + 1
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }
        var i = 0
        var j = 0
        while (i < m && j < n) {
            when {
                midOld[i] == midNew[j] -> {
                    result.add(EditorDiffLine(EditorDiffLineKind.UNCHANGED, midOld[i]))
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> {
                    result.add(EditorDiffLine(EditorDiffLineKind.REMOVED, midOld[i]))
                    i++
                }
                else -> {
                    result.add(EditorDiffLine(EditorDiffLineKind.ADDED, midNew[j]))
                    j++
                }
            }
        }
        while (i < m) {
            result.add(EditorDiffLine(EditorDiffLineKind.REMOVED, midOld[i]))
            i++
        }
        while (j < n) {
            result.add(EditorDiffLine(EditorDiffLineKind.ADDED, midNew[j]))
            j++
        }
    } else {
        // Fallback for giant differing sections: emit trimmed hunk directly.
        midOld.forEach { result.add(EditorDiffLine(EditorDiffLineKind.REMOVED, it)) }
        midNew.forEach { result.add(EditorDiffLine(EditorDiffLineKind.ADDED, it)) }
    }

    for (i in (oldLines.size - suffix) until oldLines.size) {
        result.add(EditorDiffLine(EditorDiffLineKind.UNCHANGED, oldLines[i]))
    }
    return result
}

private fun splitLinesPreservingEmpty(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    return text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
}

private fun List<DistillBlock>.normalizedOrder(): List<DistillBlock> =
    mapIndexed { idx, block -> if (block.orderIndex == idx) block else block.copy(orderIndex = idx) }

private fun blockContentEqual(a: DistillBlock, b: DistillBlock): Boolean =
    a.id == b.id &&
        a.key == b.key &&
        a.title == b.title &&
        a.content == b.content &&
        a.enabled == b.enabled &&
        a.formatOverride == b.formatOverride

private fun blocksSemanticallyEqual(a: List<DistillBlock>, b: List<DistillBlock>): Boolean {
    if (a.size != b.size) return false
    for (i in a.indices) {
        if (!blockContentEqual(a[i], b[i])) return false
    }
    return true
}

private fun TextRange.toDistillRange(): DistillTextRange = DistillTextRange(start = start, end = end)

private fun TextRange.clampToLength(length: Int): TextRange? {
    val s = min.coerceIn(0, length)
    val e = max.coerceIn(s, length)
    return if (s < e) TextRange(s, e) else null
}

package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.QuillWrite01
import me.rerere.hugeicons.stroke.Redo
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Share01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.hugeicons.stroke.Undo
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillAdjustmentControlResult
import me.rerere.rikkihub.data.distill.DistillAdjustmentPreview
import me.rerere.rikkihub.data.distill.DistillAdjustmentStartRequest
import me.rerere.rikkihub.data.distill.DistillAdjustmentStartResult
import me.rerere.rikkihub.data.distill.DistillAdjustmentWork
import me.rerere.rikkihub.data.distill.DistillAdoptCandidateRequest
import me.rerere.rikkihub.data.distill.DistillAdoptResult
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillBlockSelection
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillCandidateConflictException
import me.rerere.rikkihub.data.distill.DistillCandidateScopeMode
import me.rerere.rikkihub.data.distill.DistillCandidateStatus
import me.rerere.rikkihub.data.distill.DistillCandidateTextSpanEdit
import me.rerere.rikkihub.data.distill.DistillCreateStyleRequest
import me.rerere.rikkihub.data.distill.DistillDraftRecovery
import me.rerere.rikkihub.data.distill.DistillEditing
import me.rerere.rikkihub.data.distill.DistillFinalizeResult
import me.rerere.rikkihub.data.distill.DistillFormatRenderer
import me.rerere.rikkihub.data.distill.DistillFurnaceInput
import me.rerere.rikkihub.data.distill.DistillFurnaceItemKind
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeSpan
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillRestoreResult
import me.rerere.rikkihub.data.distill.DistillRevisionConflictException
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleUpdateRequest
import me.rerere.rikkihub.data.distill.DistillStyleUpdateResult
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillVersionDetail
import me.rerere.rikkihub.data.distill.DistillVersionSummary
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import kotlin.uuid.Uuid

internal const val DISTILL_MOBILE_EDITOR_CLIENT_KEY = "mobile_editor"
private const val EDITOR_AUTOSAVE_DEBOUNCE_MS = 650L

/**
 * Full mobile style editor surface:
 * - Continuous whole-document buffer (`WholeDocumentEditorView`) with decorative headers, 7-empty-block
 *   distinct tap targets/offsets, cross-boundary editing, IME composing, and clean clipboard extraction.
 * - Per-block view (`BlocksEditorView`) with disabled blocks, drag-reorder + Up/Down, rename,
 *   enable/disable, add/delete, and single-block re-extract.
 * - Exact cursor, selection, view-mode, and uncommitted-draft preservation across view switches,
 *   rotation, IME toggles, and backgrounding (with zero large prose placed in SavedStateHandle).
 * - Debounced serial persistence with compare-and-update conflict resolution, failure draft retention
 *   + idempotent retry, on-leave flush, and Room `DistillDraftRecovery`.
 * - Candidate review & selective adoption (`CandidateReviewSheet`), Version history / diff / restore /
 *   duplicate (`VersionHistorySheet`), and Finalize / Per-block Finalize / Unfinalize.
 */
@Composable
internal fun DistillEditorSection(
    styleId: String?,
    styleDetail: DistillStyleDetail?,
    uiState: DistillUiState,
    versions: List<DistillVersionSummary>,
    candidates: List<DistillCandidate>,
    adjustmentWorks: List<DistillAdjustmentWork> = emptyList(),
    flushScope: CoroutineScope,
    onCreateStyle: suspend (DistillCreateStyleRequest) -> DistillStyleDetail?,
    onUpdateStyle: suspend (DistillStyleUpdateRequest) -> DistillStyleUpdateResult,
    onLoadDraftRecovery: suspend (styleId: String) -> DistillDraftRecovery?,
    onSaveDraftRecovery: suspend (styleId: String, baseRevision: Long, pendingOpId: String?, payloadJson: String) -> Unit,
    onClearDraftRecovery: suspend (styleId: String) -> Unit,
    onLoadVersionDetail: suspend (versionId: String) -> DistillVersionDetail?,
    onSaveNamedVersion: suspend (style: DistillStyleDetail, name: String) -> DistillVersionSummary?,
    onFinalizeStyle: suspend (style: DistillStyleDetail, blockIds: List<String>?) -> DistillFinalizeResult,
    onUndoFinalize: suspend (finalized: DistillFinalizeResult.Finalized) -> DistillStyleDetail?,
    onUnfinalizeStyle: suspend (style: DistillStyleDetail) -> DistillStyleDetail?,
    onRestoreVersion: suspend (style: DistillStyleDetail, versionId: String, blockIds: List<String>?) -> DistillRestoreResult,
    onDuplicateFromVersion: suspend (styleId: String, versionId: String) -> DistillStyleDetail?,
    onAdoptCandidate: suspend (DistillAdoptCandidateRequest) -> DistillAdoptResult,
    onUpdateCandidateItem: (suspend (
        styleId: String,
        candidateId: String,
        itemId: String,
        targetBlockId: String?,
        updateTargetBlockId: Boolean,
        content: String?,
        discarded: Boolean?,
        expectedCandidateRevision: Long?,
        spanEdits: List<DistillCandidateTextSpanEdit>?,
        expandToWholeBlock: Boolean,
    ) -> DistillCandidate?)? = null,
    onPreviewAdjustment: (suspend (DistillAdjustmentStartRequest) -> DistillAdjustmentPreview)? = null,
    onStartAdjustment: (suspend (DistillAdjustmentStartRequest) -> DistillAdjustmentStartResult)? = null,
    onStopAdjustment: (suspend (workId: String) -> DistillAdjustmentControlResult)? = null,
    onRetryAdjustment: (suspend (workId: String, nonStream: Boolean) -> DistillAdjustmentControlResult)? = null,
    onDiscardCandidate: suspend (styleId: String, candidateId: String) -> Unit,
    onCopyPlainText: (String) -> Unit,
    onNotify: (message: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    onOpenSource: (focusBlockIds: Set<String>) -> Unit,
    onOpenMerge: (DistillMergeRequest) -> Unit,
    onOpenTrial: ((styleId: String, candidateId: String?, versionId: String?, section: DistillTrialSection) -> Unit)? = null,
    onOpenInfo: () -> Unit,
    onDraftCreated: (styleId: String) -> Unit,
    onAddToFurnace: ((List<DistillFurnaceInput>) -> Unit)? = null,
    onOpenInForge: ((ForgeIncomingMaterial) -> Unit)? = null,
    onExportStyle: (() -> Unit)? = null,
    onDeleteStyle: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uiScope = rememberCoroutineScope()
    val fallbackDraftId = remember(styleId) { styleId ?: Uuid.random().toString() }
    val draftId = uiState.draftId.ifBlank { fallbackDraftId }
    val matchedStyleDetail = styleDetail?.takeIf { it.id == draftId }
    val matchedVersions = remember(versions, draftId) { versions.filter { it.styleId == draftId } }
    val matchedCandidates = remember(candidates, draftId) { candidates.filter { it.styleId == draftId } }

    // Resolve the real default template without locking into Brief before Room has loaded a
    // configured user default template.
    val configuredDefaultTemplateId = uiState.config.defaultTemplateId
    val resolvedDefaultTemplate: DistillTemplate? = remember(
        uiState.loaded,
        configuredDefaultTemplateId,
        uiState.templates,
    ) {
        val exact = uiState.templates.firstOrNull { it.id == configuredDefaultTemplateId }
        when {
            exact != null -> exact
            !uiState.loaded -> null
            !DistillTemplate.isBuiltInId(configuredDefaultTemplateId) -> null
            else -> uiState.templates.firstOrNull { it.id == DistillTemplate.BUILTIN_BRIEF_ID }
                ?: uiState.templates.firstOrNull()
        }
    }
    val canLockDefaultTemplate = uiState.loaded && resolvedDefaultTemplate != null

    val controller = remember(draftId) {
        EditorSessionRegistry.obtain(
            draftId = draftId,
            persistedStyleId = styleId?.takeIf { it == draftId },
            detail = matchedStyleDetail,
            resolvedDefaultTemplate = resolvedDefaultTemplate,
            allowLockDefaultTemplate = canLockDefaultTemplate,
        )
    }
    val effectiveStyleDetail = matchedStyleDetail ?: controller.lastConfirmedDetail?.takeIf { it.id == draftId }

    // Apply the real default template (including custom user templates) once Room finishes loading,
    // without ever discarding edits if the user has already started typing.
    LaunchedEffect(controller, canLockDefaultTemplate, resolvedDefaultTemplate?.id, resolvedDefaultTemplate?.revision) {
        if (canLockDefaultTemplate && resolvedDefaultTemplate != null) {
            controller.applyDefaultTemplateIfUntouched(resolvedDefaultTemplate)
        }
    }

    // Keep passive Room Flow updates synced without ever clobbering active unsaved user edits or wrong styles.
    LaunchedEffect(matchedStyleDetail) {
        if (matchedStyleDetail != null) {
            controller.syncFromObservedServer(matchedStyleDetail)
        }
    }

    // Compact saveable metadata ONLY keyed strictly by draftId (never a shared global null key).
    var savedViewModeKey by rememberSaveable(draftId) {
        mutableStateOf(controller.viewMode.key)
    }
    var savedSelectionJson by rememberSaveable(draftId) {
        mutableStateOf(encodeBlockSelectionJson(controller.blockSelection))
    }
    var savedWholeScrollPx by rememberSaveable(draftId) {
        mutableIntStateOf(controller.wholeScrollPx)
    }
    var savedBlocksScrollPx by rememberSaveable(draftId) {
        mutableIntStateOf(controller.blocksScrollPx)
    }

    LaunchedEffect(controller) {
        val restoredMode = EditorViewMode.fromKey(savedViewModeKey)
        val restoredSel = decodeBlockSelectionJson(savedSelectionJson)
        if (controller.wholeScrollPx == 0 && savedWholeScrollPx > 0) {
            controller.wholeScrollPx = savedWholeScrollPx
        }
        if (controller.blocksScrollPx == 0 && savedBlocksScrollPx > 0) {
            controller.blocksScrollPx = savedBlocksScrollPx
        }
        controller.restoreSelectionFromSaved(restoredSel, restoredMode)
    }
    LaunchedEffect(
        controller.viewMode,
        controller.blockSelection,
        controller.wholeScrollPx,
        controller.blocksScrollPx,
    ) {
        savedViewModeKey = controller.viewMode.key
        savedSelectionJson = encodeBlockSelectionJson(controller.blockSelection)
        savedWholeScrollPx = controller.wholeScrollPx
        savedBlocksScrollPx = controller.blocksScrollPx
    }

    // Check persisted Room recovery draft once per draftId when reopening with clean memory state.
    var recoveryCheckedFor by remember(draftId) { mutableStateOf<String?>(null) }
    LaunchedEffect(draftId, matchedStyleDetail?.id) {
        if (recoveryCheckedFor == draftId) return@LaunchedEffect
        recoveryCheckedFor = draftId
        if (controller.hasUnsavedChanges || controller.conflictState != null) return@LaunchedEffect
        val seqBeforeLoad = controller.editSeq
        val recovered = runCatching { onLoadDraftRecovery(draftId) }.getOrNull() ?: return@LaunchedEffect
        val payload = decodeRecoveryPayloadJson(recovered.draftPayloadJson) ?: return@LaunchedEffect
        if (payload.draftId != null && payload.draftId != draftId) return@LaunchedEffect
        if (controller.editSeq != seqBeforeLoad || controller.hasUnsavedChanges || controller.conflictState != null) {
            return@LaunchedEffect
        }
        val currentBlocks = matchedStyleDetail?.blocks ?: controller.workingBlocks
        if (payload.blocks.isNotEmpty() && payload.blocks != currentBlocks) {
            controller.applyRecoveredDraft(payload)
        } else {
            controller.recoveryMutex.withLock {
                if (controller.editSeq == seqBeforeLoad &&
                    !controller.hasUnsavedChanges &&
                    controller.conflictState == null
                ) {
                    runCatching { onClearDraftRecovery(draftId) }
                }
            }
        }
    }

    // Latest callbacks for safe use inside serial flush / lifecycle / onDispose hooks.
    val latestOnCreate by rememberUpdatedState(onCreateStyle)
    val latestOnUpdate by rememberUpdatedState(onUpdateStyle)
    val latestOnSaveRecovery by rememberUpdatedState(onSaveDraftRecovery)
    val latestOnClearRecovery by rememberUpdatedState(onClearDraftRecovery)
    val latestOnDraftCreated by rememberUpdatedState(onDraftCreated)
    val latestConfig by rememberUpdatedState(uiState.config)

    var showVersionsSheet by remember(draftId) { mutableStateOf(false) }
    var showCandidatesSheet by remember(draftId) { mutableStateOf(false) }
    var focusedCandidateId by rememberSaveable(draftId) { mutableStateOf<String?>(null) }
    var adjustSheetRequest by remember(draftId) { mutableStateOf<DistillAdjustSheetRequest?>(null) }
    var dismissedAdjustWorkId by rememberSaveable(draftId) { mutableStateOf<String?>(null) }
    val latestAdjustWork = remember(adjustmentWorks, dismissedAdjustWorkId) {
        adjustmentWorks.firstOrNull { w ->
            w.status.isActive ||
                (w.workId != dismissedAdjustWorkId && (w.candidateId != null || w.status.canRetry))
        }
    }
    var showConflictSheet by remember(draftId) { mutableStateOf(false) }
    var showStatusDetailSheet by remember(draftId) { mutableStateOf(false) }
    var showAddBlockDialog by remember(draftId) { mutableStateOf(false) }
    var showSaveNamedDialog by remember(draftId) { mutableStateOf(false) }
    var actionBusy by remember(draftId) { mutableStateOf(false) }
    var candidateConflict by remember(draftId) { mutableStateOf<CandidateAdoptConflictState?>(null) }

    val saveFailedMsg = stringResource(R.string.distill_save_failed)
    val conflictTitleMsg = stringResource(R.string.distill_conflict_title)
    val undoLabel = stringResource(R.string.distill_undo)
    val untitledLabel = stringResource(R.string.distill_untitled)
    val noContentHintMsg = stringResource(R.string.distill_editor_no_content_hint)
    val selectionRelocateFailedMsg = stringResource(R.string.distill_editor_selection_relocate_failed)
    val finalizedToast = stringResource(R.string.distill_version_finalized_toast)
    val unfinalizedToast = stringResource(R.string.distill_version_unfinalized_toast)
    val restoredToast = stringResource(R.string.distill_version_restored_toast)
    val candidateDiscardedToast = stringResource(R.string.distill_candidate_discarded_toast)

    suspend fun persistRecoverySnapshot(
        targetController: EditorSessionController,
        snapshotSeq: Long,
        snapshotBaseRev: Long,
        snapshotPendingOp: String?,
        snapshotJson: String,
    ) {
        targetController.recoveryMutex.withLock {
            if (snapshotSeq < targetController.lastRecoveryWriteSeq) return@withLock
            if (!targetController.hasUnsavedChanges &&
                targetController.conflictState == null &&
                targetController.editSeq > snapshotSeq
            ) {
                return@withLock
            }
            targetController.lastRecoveryWriteSeq = snapshotSeq
            runCatching {
                latestOnSaveRecovery(targetController.draftId, snapshotBaseRev, snapshotPendingOp, snapshotJson)
            }
        }
    }

    suspend fun clearRecoveryIfStillClean(
        targetController: EditorSessionController,
        expectedSeq: Long,
    ) {
        targetController.recoveryMutex.withLock {
            if (targetController.editSeq == expectedSeq &&
                !targetController.hasUnsavedChanges &&
                targetController.conflictState == null
            ) {
                runCatching { latestOnClearRecovery(targetController.draftId) }
            }
        }
    }

    /**
     * Serial save routine protected by [EditorSessionController.saveMutex].
     * Creates a new style with `styleId = draftId` on first non-blank edit, or drains
     * compare-and-update deltas until causal convergence on `editSeq` (no arbitrary iteration cap).
     *
     * Returns a confirmed [DistillStyleDetail] ONLY when no unconfirmed edits, conflicts, or
     * failures remain; otherwise returns `null` (never returning a stale style ID as success).
     */
    suspend fun flushSerialSave(
        targetController: EditorSessionController = controller,
        forceOverwriteBlockIds: Set<String> = emptySet(),
        forceOverwriteOrder: Boolean = false,
        openConflictSheetOnConflict: Boolean = true,
    ): DistillStyleDetail? {
        return targetController.saveMutex.withLock {
            // Never overwrite unresolved conflicts during passive flush; non-conflicted blocks may still persist.
            if (targetController.conflictState != null &&
                forceOverwriteBlockIds.isEmpty() &&
                !forceOverwriteOrder
            ) {
                val targetId = targetController.styleId ?: return@withLock null
                val nonConflicted = targetController.buildUpdateRequest(
                    targetStyleId = targetId,
                    forceOverwriteBlockIds = emptySet(),
                    forceOverwriteOrder = false,
                )
                if (nonConflicted != null) {
                    targetController.markSaving()
                    try {
                        when (val res = latestOnUpdate(nonConflicted.request)) {
                            is DistillStyleUpdateResult.Applied -> {
                                targetController.onSaveApplied(
                                    serverStyle = res.style,
                                    submittedBlocks = nonConflicted.submittedBlocks,
                                    submittedEditSeq = nonConflicted.submittedEditSeq,
                                    appliedBlockIds = res.appliedBlockIds,
                                    appliedFields = res.appliedFields,
                                    forcedBlockIds = emptySet(),
                                    forcedOrder = false,
                                )
                            }
                            is DistillStyleUpdateResult.PartialConflict -> {
                                targetController.onSaveConflict(res, nonConflicted.submittedBlocks)
                            }
                            is DistillStyleUpdateResult.NotFound -> {
                                targetController.onSaveFailed(saveFailedMsg)
                            }
                        }
                    } catch (e: CancellationException) {
                        withContext(NonCancellable) {
                            persistRecoverySnapshot(
                                targetController = targetController,
                                snapshotSeq = targetController.editSeq,
                                snapshotBaseRev = targetController.baseRevision,
                                snapshotPendingOp = nonConflicted.request.operationId,
                                snapshotJson = encodeRecoveryPayloadJson(targetController.exportRecoveryPayload()),
                            )
                        }
                        throw e
                    } catch (e: Exception) {
                        targetController.onSaveFailed(saveFailedMsg)
                    }
                }
                persistRecoverySnapshot(
                    targetController = targetController,
                    snapshotSeq = targetController.editSeq,
                    snapshotBaseRev = targetController.baseRevision,
                    snapshotPendingOp = targetController.pendingOperationId,
                    snapshotJson = encodeRecoveryPayloadJson(targetController.exportRecoveryPayload()),
                )
                return@withLock null
            }

            // First-time blank style creation using shared draftId and real instantiated template snapshot.
            if (targetController.styleId == null) {
                if (!targetController.hasUnsavedChanges) return@withLock null
                val snapshotWorking = targetController.workingBlocks
                val submittedSeq = targetController.editSeq
                val opId = targetController.ensurePendingOperationId()
                val createTemplateId = targetController.initialTemplateId ?: latestConfig.defaultTemplateId
                val createTemplateSnapshot = targetController.templateSnapshotForCreate(
                    targetTemplateId = createTemplateId,
                    submittedBlocks = snapshotWorking,
                )
                targetController.markSaving()
                try {
                    val created = latestOnCreate(
                        DistillCreateStyleRequest(
                            operationId = opId,
                            styleId = targetController.draftId,
                            blocks = snapshotWorking,
                            templateId = createTemplateId,
                            templateSnapshot = createTemplateSnapshot,
                            outputFormat = latestConfig.defaultOutputFormat,
                        ),
                    )
                    if (created == null || created.id != targetController.draftId) {
                        targetController.onSaveFailed(saveFailedMsg)
                        persistRecoverySnapshot(
                            targetController = targetController,
                            snapshotSeq = targetController.editSeq,
                            snapshotBaseRev = targetController.baseRevision,
                            snapshotPendingOp = opId,
                            snapshotJson = encodeRecoveryPayloadJson(targetController.exportRecoveryPayload()),
                        )
                        return@withLock null
                    }
                    val reflectedOurCreate = targetController.onStyleCreated(created, snapshotWorking, submittedSeq)
                    latestOnDraftCreated(targetController.draftId)
                    if (reflectedOurCreate &&
                        !targetController.hasUnsavedChanges &&
                        targetController.conflictState == null
                    ) {
                        clearRecoveryIfStillClean(targetController, submittedSeq)
                        return@withLock targetController.confirmedDetailIfClean()
                    }
                    // Otherwise fall through into the update loop to flush subsequent edits or
                    // edits onto a sibling-created style.
                } catch (e: CancellationException) {
                    withContext(NonCancellable) {
                        persistRecoverySnapshot(
                            targetController = targetController,
                            snapshotSeq = targetController.editSeq,
                            snapshotBaseRev = targetController.baseRevision,
                            snapshotPendingOp = opId,
                            snapshotJson = encodeRecoveryPayloadJson(targetController.exportRecoveryPayload()),
                        )
                    }
                    throw e
                } catch (e: Exception) {
                    targetController.onSaveFailed(saveFailedMsg)
                    persistRecoverySnapshot(
                        targetController = targetController,
                        snapshotSeq = targetController.editSeq,
                        snapshotBaseRev = targetController.baseRevision,
                        snapshotPendingOp = opId,
                        snapshotJson = encodeRecoveryPayloadJson(targetController.exportRecoveryPayload()),
                    )
                    return@withLock null
                }
            }

            val targetId = targetController.styleId ?: return@withLock null
            var forceIds = forceOverwriteBlockIds
            var forceOrder = forceOverwriteOrder
            var lastAttemptedSeq = -1L
            while (true) {
                val currentSeq = targetController.editSeq
                if (currentSeq == lastAttemptedSeq && forceIds.isEmpty() && !forceOrder) {
                    break
                }
                val built = targetController.buildUpdateRequest(
                    targetStyleId = targetId,
                    forceOverwriteBlockIds = forceIds,
                    forceOverwriteOrder = forceOrder,
                )
                if (built == null) {
                    if (!targetController.hasUnsavedChanges && targetController.conflictState == null) {
                        clearRecoveryIfStillClean(targetController, currentSeq)
                    }
                    break
                }
                lastAttemptedSeq = currentSeq
                forceIds = emptySet()
                forceOrder = false
                targetController.markSaving()
                try {
                    when (val res = latestOnUpdate(built.request)) {
                        is DistillStyleUpdateResult.Applied -> {
                            targetController.onSaveApplied(
                                serverStyle = res.style,
                                submittedBlocks = built.submittedBlocks,
                                submittedEditSeq = built.submittedEditSeq,
                                appliedBlockIds = res.appliedBlockIds,
                                appliedFields = res.appliedFields,
                                forcedBlockIds = built.forcedBlockIds,
                                forcedOrder = built.forcedOrder,
                            )
                            if (!targetController.hasUnsavedChanges && targetController.conflictState == null) {
                                clearRecoveryIfStillClean(targetController, built.submittedEditSeq)
                                return@withLock targetController.confirmedDetailIfClean()
                            }
                            if (targetController.editSeq == built.submittedEditSeq) {
                                break
                            }
                        }
                        is DistillStyleUpdateResult.PartialConflict -> {
                            targetController.onSaveConflict(res, built.submittedBlocks)
                            persistRecoverySnapshot(
                                targetController = targetController,
                                snapshotSeq = targetController.editSeq,
                                snapshotBaseRev = res.style.revision,
                                snapshotPendingOp = null,
                                snapshotJson = encodeRecoveryPayloadJson(targetController.exportRecoveryPayload()),
                            )
                            if (openConflictSheetOnConflict && targetController === controller) {
                                showConflictSheet = true
                            }
                            return@withLock null
                        }
                        is DistillStyleUpdateResult.NotFound -> {
                            targetController.onSaveFailed(saveFailedMsg)
                            persistRecoverySnapshot(
                                targetController = targetController,
                                snapshotSeq = targetController.editSeq,
                                snapshotBaseRev = targetController.baseRevision,
                                snapshotPendingOp = built.request.operationId,
                                snapshotJson = encodeRecoveryPayloadJson(targetController.exportRecoveryPayload()),
                            )
                            return@withLock null
                        }
                    }
                } catch (e: CancellationException) {
                    withContext(NonCancellable) {
                        persistRecoverySnapshot(
                            targetController = targetController,
                            snapshotSeq = targetController.editSeq,
                            snapshotBaseRev = targetController.baseRevision,
                            snapshotPendingOp = built.request.operationId,
                            snapshotJson = encodeRecoveryPayloadJson(targetController.exportRecoveryPayload()),
                        )
                    }
                    throw e
                } catch (e: Exception) {
                    targetController.onSaveFailed(saveFailedMsg)
                    persistRecoverySnapshot(
                        targetController = targetController,
                        snapshotSeq = targetController.editSeq,
                        snapshotBaseRev = targetController.baseRevision,
                        snapshotPendingOp = built.request.operationId,
                        snapshotJson = encodeRecoveryPayloadJson(targetController.exportRecoveryPayload()),
                    )
                    return@withLock null
                }
            }
            targetController.confirmedDetailIfClean()
        }
    }

    /**
     * Strict action-precondition flush: returns a matching [DistillStyleDetail] ONLY when the
     * latest editor input is confirmed persisted with zero unresolved conflicts or pending diffs.
     */
    suspend fun flushForAction(): DistillStyleDetail? {
        val confirmed = flushSerialSave(targetController = controller) ?: return null
        if (confirmed.id != draftId) return null
        return controller.confirmedDetailIfClean()
    }

    // Debounced automatic serial save after each edit.
    LaunchedEffect(controller.dirtyVersion, controller.draftId) {
        if (controller.dirtyVersion == 0L) return@LaunchedEffect
        if (controller.conflictState != null) return@LaunchedEffect
        delay(EDITOR_AUTOSAVE_DEBOUNCE_MS)
        flushSerialSave(targetController = controller)
    }

    // Persist unconfirmed draft & deliver current snapshot to the original draftId on backgrounding.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        val capturedController = controller
        if (capturedController.hasUnsavedChanges || capturedController.conflictState != null) {
            val snapshotSeq = capturedController.editSeq
            val snapshotPayload = encodeRecoveryPayloadJson(capturedController.exportRecoveryPayload())
            val snapshotBaseRev = capturedController.baseRevision
            val snapshotPendingOp = capturedController.pendingOperationId
            flushScope.launch {
                withContext(NonCancellable) {
                    persistRecoverySnapshot(
                        targetController = capturedController,
                        snapshotSeq = snapshotSeq,
                        snapshotBaseRev = snapshotBaseRev,
                        snapshotPendingOp = snapshotPendingOp,
                        snapshotJson = snapshotPayload,
                    )
                    flushSerialSave(
                        targetController = capturedController,
                        forceOverwriteBlockIds = emptySet(),
                        forceOverwriteOrder = false,
                        openConflictSheetOnConflict = false,
                    )
                }
            }
        }
    }

    // Register pre-leave flusher with G1 so tab/style switch and Back deliver snapshot before teardown,
    // and keep onDispose fallback on flushScope for non-G1 disposal paths.
    val registerDraftFlusher = LocalRegisterDistillDraftFlusher.current
    DisposableEffect(registerDraftFlusher, controller) {
        val capturedController = controller
        val unregister = registerDraftFlusher?.invoke(capturedController.draftId) {
            if (capturedController.hasUnsavedChanges || capturedController.conflictState != null) {
                val snapshotSeq = capturedController.editSeq
                val snapshotPayload = encodeRecoveryPayloadJson(capturedController.exportRecoveryPayload())
                val snapshotBaseRev = capturedController.baseRevision
                val snapshotPendingOp = capturedController.pendingOperationId
                withContext(NonCancellable) {
                    persistRecoverySnapshot(
                        targetController = capturedController,
                        snapshotSeq = snapshotSeq,
                        snapshotBaseRev = snapshotBaseRev,
                        snapshotPendingOp = snapshotPendingOp,
                        snapshotJson = snapshotPayload,
                    )
                    flushSerialSave(
                        targetController = capturedController,
                        forceOverwriteBlockIds = emptySet(),
                        forceOverwriteOrder = false,
                        openConflictSheetOnConflict = false,
                    )
                }
            }
        }
        onDispose {
            unregister?.invoke()
            if (capturedController.hasUnsavedChanges || capturedController.conflictState != null) {
                val snapshotSeq = capturedController.editSeq
                val snapshotPayload = encodeRecoveryPayloadJson(capturedController.exportRecoveryPayload())
                val snapshotBaseRev = capturedController.baseRevision
                val snapshotPendingOp = capturedController.pendingOperationId
                flushScope.launch {
                    withContext(NonCancellable) {
                        persistRecoverySnapshot(
                            targetController = capturedController,
                            snapshotSeq = snapshotSeq,
                            snapshotBaseRev = snapshotBaseRev,
                            snapshotPendingOp = snapshotPendingOp,
                            snapshotJson = snapshotPayload,
                        )
                        flushSerialSave(
                            targetController = capturedController,
                            forceOverwriteBlockIds = emptySet(),
                            forceOverwriteOrder = false,
                            openConflictSheetOnConflict = false,
                        )
                    }
                }
            }
        }
    }

    val openCandidates = remember(matchedCandidates) {
        matchedCandidates.filter {
            it.status != DistillCandidateStatus.DISCARDED && it.status != DistillCandidateStatus.ADOPTED
        }
    }
    val pendingCandidateCount = maxOf(openCandidates.size, effectiveStyleDetail?.pendingCandidateCount ?: 0)
    val hasFinalized = effectiveStyleDetail?.finalizedVersionId != null ||
        !effectiveStyleDetail?.finalizedBlockVersions.isNullOrEmpty()
    val hasAnyContent = controller.workingBlocks.any { it.content.isNotBlank() }
    val effectiveOutputFormat: DistillOutputFormat = effectiveStyleDetail?.outputFormat
        ?: effectiveStyleDetail?.templateSnapshot?.outputFormat
        ?: uiState.config.defaultOutputFormat

    fun runWithPersistedStyle(block: suspend (persisted: DistillStyleDetail) -> Unit) {
        if (actionBusy) return
        actionBusy = true
        uiScope.launch {
            try {
                val confirmed = flushForAction()
                if (confirmed == null) {
                    if (controller.conflictState != null) {
                        showConflictSheet = true
                    } else {
                        onNotify(saveFailedMsg, true, null, null)
                    }
                    return@launch
                }
                block(confirmed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DistillRevisionConflictException) {
                e.currentStyle?.let(controller::syncFromObservedServer)
                onNotify(conflictTitleMsg, true, null, null)
            } catch (e: Exception) {
                onNotify(saveFailedMsg, true, null, null)
            } finally {
                actionBusy = false
            }
        }
    }

    fun saveWorkingBlocksAsCopy(
        blocksToCopy: List<DistillBlock>,
        nameSuffix: String? = null,
        resolveConflictAfterCopy: Boolean,
    ) {
        if (actionBusy) return
        val baseName = effectiveStyleDetail?.name?.takeIf { it.isNotBlank() } ?: untitledLabel
        val copyName = if (nameSuffix == null) {
            context.getString(R.string.distill_template_duplicate_name, baseName)
        } else {
            "$baseName $nameSuffix".trim()
        }
        val freshBlocks = blocksToCopy.mapIndexed { idx, b ->
            b.copy(id = Uuid.random().toString(), orderIndex = idx, revision = 1L)
        }
        actionBusy = true
        uiScope.launch {
            try {
                val copy = onCreateStyle(
                    DistillCreateStyleRequest(
                        operationId = Uuid.random().toString(),
                        styleId = Uuid.random().toString(),
                        name = copyName,
                        summary = effectiveStyleDetail?.summary.orEmpty(),
                        sourceMeta = effectiveStyleDetail?.sourceMeta.orEmpty(),
                        tags = effectiveStyleDetail?.tags.orEmpty(),
                        blocks = freshBlocks,
                        templateId = effectiveStyleDetail?.templateId ?: uiState.config.defaultTemplateId,
                        templateSnapshot = effectiveStyleDetail?.templateSnapshot,
                        outputFormat = effectiveStyleDetail?.outputFormat,
                    ),
                )
                if (copy != null) {
                    if (resolveConflictAfterCopy && controller.conflictState != null) {
                        controller.acceptLatestFromConflict()
                        clearRecoveryIfStillClean(controller, controller.editSeq)
                    }
                    onNotify(
                        context.getString(
                            R.string.distill_duplicated_toast,
                            copy.name.ifBlank { untitledLabel },
                        ),
                        false,
                        null,
                        null,
                    )
                } else {
                    onNotify(saveFailedMsg, true, null, null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DistillRevisionConflictException) {
                e.currentStyle?.let(controller::syncFromObservedServer)
                onNotify(conflictTitleMsg, true, null, null)
            } catch (e: Exception) {
                onNotify(saveFailedMsg, true, null, null)
            } finally {
                actionBusy = false
            }
        }
    }

    fun performCopyWhole() {
        val preview = DistillFormatRenderer.renderAssistantPreview(
            blocks = controller.workingBlocks.map { it.toFormatInput() },
            outputFormat = effectiveOutputFormat,
            isSample = false,
            includeDisabled = false,
            includeEmpty = false,
        )
        val textToCopy = preview.combinedText.ifBlank {
            controller.wholeDocument.text.trim()
        }
        if (textToCopy.isNotEmpty()) {
            onCopyPlainText(textToCopy)
        } else {
            onNotify(noContentHintMsg, false, null, null)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("distill_editor_section"),
    ) {
        // Fixed-height editor top toolbar: Whole/Blocks toggle + fixed save-status slot (no typing jump) + Undo/Redo + IME hide
        EditorTopToolbar(
            viewMode = controller.viewMode,
            saveStatus = controller.saveStatus,
            recoveredDraftNotice = controller.recoveredDraftNotice,
            canUndo = controller.canUndo,
            canRedo = controller.canRedo,
            pendingCandidateCount = pendingCandidateCount,
            onSelectViewMode = controller::updateViewMode,
            onSaveNow = { uiScope.launch { flushSerialSave() } },
            onOpenStatusDetail = { showStatusDetailSheet = true },
            onOpenConflict = { showConflictSheet = true },
            onUndo = { controller.undo() },
            onRedo = { controller.redo() },
            onOpenCandidates = { showCandidatesSheet = true },
        )

        if (latestAdjustWork != null) {
            DistillAdjustmentStatusBar(
                work = latestAdjustWork,
                onOpenCandidate = { candId ->
                    focusedCandidateId = candId
                    dismissedAdjustWorkId = latestAdjustWork.workId
                    showCandidatesSheet = true
                },
                onStop = { wid ->
                    uiScope.launch { onStopAdjustment?.invoke(wid) }
                },
                onRetry = { wid, nonStream ->
                    uiScope.launch { onRetryAdjustment?.invoke(wid, nonStream) }
                },
                onDismiss = { dismissedAdjustWorkId = latestAdjustWork.workId },
            )
        }

        // Main editor surface (Whole continuous buffer or Per-block cards)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            when (controller.viewMode) {
                EditorViewMode.WHOLE -> {
                    WholeDocumentEditorView(
                        controller = controller,
                        onAddBlockClick = { showAddBlockDialog = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                EditorViewMode.BLOCKS -> {
                    BlocksEditorView(
                        controller = controller,
                        onReExtractBlock = { blockId ->
                            uiScope.launch {
                                flushSerialSave()
                                onOpenSource(setOf(blockId))
                            }
                        },
                        onAdjustBlock = if (onPreviewAdjustment != null && onStartAdjustment != null) {
                            { blockId ->
                                runWithPersistedStyle { persisted ->
                                    adjustSheetRequest = DistillAdjustSheetRequest(
                                        style = persisted,
                                        scopeMode = DistillCandidateScopeMode.BLOCK,
                                        initialTargetBlockIds = listOf(blockId),
                                    )
                                }
                            }
                        } else null,
                        onAddBlockToFurnace = onAddToFurnace?.let { send ->
                            { blockId ->
                                runWithPersistedStyle { persisted ->
                                    send(
                                        listOf(
                                            DistillFurnaceInput(
                                                kind = DistillFurnaceItemKind.BLOCK,
                                                styleId = persisted.id,
                                                blockId = blockId,
                                            ),
                                        ),
                                    )
                                }
                            }
                        },
                        onAddBlockClick = { showAddBlockDialog = true },
                        onCopyText = onCopyPlainText,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        val selectedText = controller.extractSelectedPlainText()
        val hasSelection = selectedText.isNotEmpty()
        val isUnfiled = effectiveStyleDetail?.unfiled == true
        val focusedBlockWithContent = controller.focusedBlockId?.let { fId ->
            controller.workingBlocks.firstOrNull { it.id == fId && it.content.isNotBlank() }
        }

        // Contextual selection bar above bottom bar: never mutates bottom-bar labels or clears selection.
        if (hasSelection) {
            HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = AppSpacing.sm, vertical = 4.dp)
                        .testTag("distill_editor_selection_furnace_bar"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = { onCopyPlainText(selectedText) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("distill_editor_selection_copy_btn"),
                    ) {
                        Icon(HugeIcons.Copy01, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.distill_editor_copy_selection),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }
                    if (onPreviewAdjustment != null && onStartAdjustment != null) {
                        OutlinedButton(
                            onClick = {
                                val selSnapshot = controller.blockSelection ?: return@OutlinedButton
                                runWithPersistedStyle { persisted ->
                                    adjustSheetRequest = DistillAdjustSheetRequest(
                                        style = persisted,
                                        scopeMode = DistillCandidateScopeMode.SELECTION,
                                        selection = selSnapshot,
                                    )
                                }
                            },
                            enabled = !actionBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("distill_editor_selection_adjust_btn"),
                        ) {
                            Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.distill_adjust_selection_action),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }
                    }
                    if (onOpenInForge != null) {
                        FilledTonalButton(
                            onClick = {
                                val selSnapshot = controller.blockSelection ?: return@FilledTonalButton
                                val preBlocks = controller.workingBlocks
                                runWithPersistedStyle { persisted ->
                                    val relocated = relocateForgeSpansForPersistedStyle(
                                        preBlocks = preBlocks,
                                        selection = selSnapshot,
                                        persistedBlocks = persisted.blocks,
                                    )
                                    if (relocated == null) {
                                        onNotify(selectionRelocateFailedMsg, true, null, null)
                                        return@runWithPersistedStyle
                                    }
                                    val (blockIds, spans) = relocated
                                    onOpenInForge(
                                        ForgeIncomingMaterial(
                                            source = ForgeSource(
                                                styleId = persisted.id,
                                                revision = persisted.revision,
                                                versionId = null,
                                                candidateId = null,
                                                blockIds = blockIds.ifEmpty { null },
                                                kind = "style",
                                                name = persisted.name,
                                                ranges = spans,
                                            ),
                                            label = persisted.name.ifBlank { spans.first().quote.take(24) },
                                        ),
                                    )
                                }
                            },
                            enabled = !actionBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("distill_editor_selection_forge_btn"),
                        ) {
                            Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.distill_library_send_to_forge),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }
                    }
                    if (onAddToFurnace != null) {
                        TextButton(
                            onClick = {
                                val selSnapshot = controller.blockSelection ?: return@TextButton
                                runWithPersistedStyle { persisted ->
                                    val inputs = buildFurnaceInputsFromBlockSelection(
                                        styleId = persisted.id,
                                        blocks = persisted.blocks,
                                        selection = selSnapshot,
                                    )
                                    if (inputs.isNotEmpty()) {
                                        onAddToFurnace(inputs)
                                    }
                                }
                            },
                            enabled = !actionBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("distill_editor_selection_furnace_btn"),
                        ) {
                            Icon(HugeIcons.Fire, null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.distill_furnace_add_action),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        // Compact 360dp-safe thumb-reachable bottom bar (fixed labels/widths; whole-style scope only)
        EditorBottomBar(
            hasFinalized = hasFinalized,
            hasUnfinalizedChanges = effectiveStyleDetail?.hasUnfinalizedChanges == true || controller.hasUnsavedChanges,
            hasStyleOrContent = controller.styleId != null || hasAnyContent,
            hideFinalizeAndSource = isUnfiled,
            hasFocusedBlockContent = focusedBlockWithContent != null,
            pendingCandidateCount = pendingCandidateCount,
            busy = actionBusy,
            onNoContentHint = { onNotify(noContentHintMsg, false, null, null) },
            onFinalizeClick = {
                runWithPersistedStyle { persisted ->
                    when (val res = onFinalizeStyle(persisted, null)) {
                        is DistillFinalizeResult.Finalized -> {
                            controller.syncFromObservedServer(res.style)
                            onNotify(
                                finalizedToast,
                                false,
                                undoLabel,
                                {
                                    uiScope.launch {
                                        try {
                                            val undone = onUndoFinalize(res)
                                            if (undone != null) {
                                                controller.syncFromObservedServer(undone)
                                                onNotify(unfinalizedToast, false, null, null)
                                            } else {
                                                onNotify(saveFailedMsg, true, null, null)
                                            }
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (conflict: DistillRevisionConflictException) {
                                            conflict.currentStyle?.let(controller::syncFromObservedServer)
                                            onNotify(conflictTitleMsg, true, null, null)
                                        } catch (_: Exception) {
                                            onNotify(saveFailedMsg, true, null, null)
                                        }
                                    }
                                },
                            )
                        }
                        is DistillFinalizeResult.NotFound -> {
                            onNotify(saveFailedMsg, true, null, null)
                        }
                    }
                }
            },
            onUnfinalizeClick = {
                runWithPersistedStyle { persisted ->
                    val updated = onUnfinalizeStyle(persisted)
                    if (updated != null) {
                        controller.syncFromObservedServer(updated)
                        onNotify(unfinalizedToast, false, null, null)
                    } else {
                        onNotify(saveFailedMsg, true, null, null)
                    }
                }
            },
            onCopyWholeClick = ::performCopyWhole,
            onMergeClick = {
                runWithPersistedStyle { persisted ->
                    onOpenMerge(
                        DistillMergeRequest(
                            sourceStyleId = persisted.id,
                            targetAssistantId = uiState.rememberedTargetAssistantId,
                            targetEntryId = uiState.rememberedTargetEntryId,
                        ),
                    )
                }
            },
            onSaveNamedVersion = {
                if (controller.styleId != null) {
                    showSaveNamedDialog = true
                } else if (hasAnyContent) {
                    runWithPersistedStyle { showSaveNamedDialog = true }
                }
            },
            onOpenVersions = {
                if (controller.styleId != null) showVersionsSheet = true
                else if (hasAnyContent) runWithPersistedStyle { showVersionsSheet = true }
            },
            onOpenCandidates = { showCandidatesSheet = true },
            onOpenTrial = onOpenTrial?.let { openTrial ->
                {
                    runWithPersistedStyle { persisted ->
                        openTrial(persisted.id, null, null, DistillTrialSection.TRIALS)
                    }
                }
            },
            onOpenSamples = onOpenTrial?.let { openTrial ->
                {
                    runWithPersistedStyle { persisted ->
                        openTrial(persisted.id, null, null, DistillTrialSection.SAMPLES)
                    }
                }
            },
            onAiAdjustWhole = if (onPreviewAdjustment != null && onStartAdjustment != null) {
                {
                    runWithPersistedStyle { persisted ->
                        adjustSheetRequest = DistillAdjustSheetRequest(
                            style = persisted,
                            scopeMode = DistillCandidateScopeMode.FULL,
                            selection = null,
                        )
                    }
                }
            } else null,
            onAddBlock = { showAddBlockDialog = true },
            onAddWholeToFurnace = onAddToFurnace?.let { send ->
                {
                    runWithPersistedStyle { persisted ->
                        send(
                            listOf(
                                DistillFurnaceInput(
                                    kind = DistillFurnaceItemKind.STYLE,
                                    styleId = persisted.id,
                                ),
                            ),
                        )
                    }
                }
            },
            onAddCurrentBlockToFurnace = onAddToFurnace?.let { send ->
                {
                    val targetBlockId = controller.focusedBlockId
                    if (targetBlockId != null) {
                        runWithPersistedStyle { persisted ->
                            val exists = persisted.blocks.any { it.id == targetBlockId && it.content.isNotBlank() }
                            if (exists) {
                                send(
                                    listOf(
                                        DistillFurnaceInput(
                                            kind = DistillFurnaceItemKind.BLOCK,
                                            styleId = persisted.id,
                                            blockId = targetBlockId,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                }
            },
            onOpenWholeInForge = onOpenInForge?.let { send ->
                {
                    runWithPersistedStyle { persisted ->
                        send(
                            ForgeIncomingMaterial(
                                source = ForgeSource(
                                    styleId = persisted.id,
                                    revision = persisted.revision,
                                    versionId = null,
                                    candidateId = null,
                                    blockIds = null,
                                    kind = "style",
                                    name = persisted.name,
                                ),
                                label = persisted.name.ifBlank { untitledLabel },
                            ),
                        )
                    }
                }
            },
            onOpenCurrentBlockInForge = onOpenInForge?.let { send ->
                {
                    val targetBlockId = controller.focusedBlockId
                    if (targetBlockId != null) {
                        runWithPersistedStyle { persisted ->
                            val block = persisted.blocks.firstOrNull { it.id == targetBlockId && it.content.isNotBlank() }
                            if (block != null) {
                                val fallbackBlockTitle = distillBuiltInBlockLabelRes(block.key)?.let {
                                    context.getString(it)
                                } ?: context.getString(R.string.distill_candidate_unnamed_block)
                                val blockLabel = block.title.ifBlank { fallbackBlockTitle }
                                send(
                                    ForgeIncomingMaterial(
                                        source = ForgeSource(
                                            styleId = persisted.id,
                                            revision = persisted.revision,
                                            versionId = null,
                                            candidateId = null,
                                            blockIds = listOf(block.id),
                                            kind = "style",
                                            name = persisted.name,
                                        ),
                                        label = "${persisted.name.ifBlank { untitledLabel }} · $blockLabel",
                                    ),
                                )
                            }
                        }
                    }
                }
            },
            onReExtractAll = {
                uiScope.launch {
                    flushSerialSave()
                    onOpenSource(emptySet())
                }
            },
            onOpenInfo = {
                uiScope.launch {
                    if (controller.styleId != null) {
                        flushSerialSave()
                        onOpenInfo()
                    } else {
                        val confirmed = flushForAction()
                        if (confirmed != null) {
                            onOpenInfo()
                        } else {
                            onNotify(saveFailedMsg, true, null, null)
                        }
                    }
                }
            },
            onExportStyle = onExportStyle,
            onDeleteStyle = onDeleteStyle,
        )
    }

    // ---- Modal sheets & dialogs ----

    if (showVersionsSheet && effectiveStyleDetail != null) {
        VersionHistorySheet(
            styleDetail = effectiveStyleDetail,
            currentBlocks = controller.workingBlocks,
            versions = matchedVersions,
            busy = actionBusy,
            loadVersionDetail = onLoadVersionDetail,
            onSaveNamedVersion = { name ->
                runWithPersistedStyle { persisted ->
                    val created = onSaveNamedVersion(persisted, name)
                    if (created != null) {
                        val label = created.name.ifBlank { "v${created.versionNumber}" }
                        onNotify(
                            context.getString(R.string.distill_version_saved_toast, label),
                            false,
                            null,
                            null,
                        )
                    } else {
                        onNotify(saveFailedMsg, true, null, null)
                    }
                }
            },
            onFinalizeFull = {
                runWithPersistedStyle { persisted ->
                    when (val res = onFinalizeStyle(persisted, null)) {
                        is DistillFinalizeResult.Finalized -> {
                            controller.syncFromObservedServer(res.style)
                            onNotify(
                                finalizedToast,
                                false,
                                undoLabel,
                                {
                                    uiScope.launch {
                                        try {
                                            val undone = onUndoFinalize(res)
                                            if (undone != null) {
                                                controller.syncFromObservedServer(undone)
                                                onNotify(unfinalizedToast, false, null, null)
                                            } else {
                                                onNotify(saveFailedMsg, true, null, null)
                                            }
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (conflict: DistillRevisionConflictException) {
                                            conflict.currentStyle?.let(controller::syncFromObservedServer)
                                            onNotify(conflictTitleMsg, true, null, null)
                                        } catch (_: Exception) {
                                            onNotify(saveFailedMsg, true, null, null)
                                        }
                                    }
                                },
                            )
                        }
                        is DistillFinalizeResult.NotFound -> {
                            onNotify(saveFailedMsg, true, null, null)
                        }
                    }
                }
            },
            onFinalizeBlocks = { blockIds ->
                runWithPersistedStyle { persisted ->
                    when (val res = onFinalizeStyle(persisted, blockIds)) {
                        is DistillFinalizeResult.Finalized -> {
                            controller.syncFromObservedServer(res.style)
                            onNotify(
                                finalizedToast,
                                false,
                                undoLabel,
                                {
                                    uiScope.launch {
                                        try {
                                            val undone = onUndoFinalize(res)
                                            if (undone != null) {
                                                controller.syncFromObservedServer(undone)
                                                onNotify(unfinalizedToast, false, null, null)
                                            } else {
                                                onNotify(saveFailedMsg, true, null, null)
                                            }
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (conflict: DistillRevisionConflictException) {
                                            conflict.currentStyle?.let(controller::syncFromObservedServer)
                                            onNotify(conflictTitleMsg, true, null, null)
                                        } catch (_: Exception) {
                                            onNotify(saveFailedMsg, true, null, null)
                                        }
                                    }
                                },
                            )
                        }
                        is DistillFinalizeResult.NotFound -> {
                            onNotify(saveFailedMsg, true, null, null)
                        }
                    }
                }
            },
            onUnfinalize = {
                runWithPersistedStyle { persisted ->
                    val updated = onUnfinalizeStyle(persisted)
                    if (updated != null) {
                        controller.syncFromObservedServer(updated)
                        onNotify(unfinalizedToast, false, null, null)
                    } else {
                        onNotify(saveFailedMsg, true, null, null)
                    }
                }
            },
            onRestoreFull = { versionId ->
                runWithPersistedStyle { persisted ->
                    val preBlocks = controller.workingBlocks
                    val preSeq = controller.editSeq
                    when (val res = onRestoreVersion(persisted, versionId, null)) {
                        is DistillRestoreResult.Restored -> {
                            controller.applyServerOperationResult(
                                detail = res.style,
                                preActionBlocks = preBlocks,
                                preActionEditSeq = preSeq,
                                recordUndo = true,
                            )
                            onNotify(
                                restoredToast,
                                false,
                                undoLabel,
                                {
                                    uiScope.launch {
                                        val undoPreBlocks = controller.workingBlocks
                                        val undoPreSeq = controller.editSeq
                                        try {
                                            val reverted = onRestoreVersion(res.style, res.backupVersionId, null)
                                            if (reverted is DistillRestoreResult.Restored) {
                                                controller.applyServerOperationResult(
                                                    detail = reverted.style,
                                                    preActionBlocks = undoPreBlocks,
                                                    preActionEditSeq = undoPreSeq,
                                                    recordUndo = true,
                                                )
                                            } else {
                                                onNotify(saveFailedMsg, true, null, null)
                                            }
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (conflict: DistillRevisionConflictException) {
                                            conflict.currentStyle?.let(controller::syncFromObservedServer)
                                            onNotify(conflictTitleMsg, true, null, null)
                                        } catch (_: Exception) {
                                            onNotify(saveFailedMsg, true, null, null)
                                        }
                                    }
                                },
                            )
                        }
                        is DistillRestoreResult.NotFound -> onNotify(saveFailedMsg, true, null, null)
                    }
                }
            },
            onRestoreBlocks = { versionId, blockIds ->
                runWithPersistedStyle { persisted ->
                    val preBlocks = controller.workingBlocks
                    val preSeq = controller.editSeq
                    when (val res = onRestoreVersion(persisted, versionId, blockIds)) {
                        is DistillRestoreResult.Restored -> {
                            controller.applyServerOperationResult(
                                detail = res.style,
                                preActionBlocks = preBlocks,
                                preActionEditSeq = preSeq,
                                recordUndo = true,
                            )
                            onNotify(
                                restoredToast,
                                false,
                                undoLabel,
                                {
                                    uiScope.launch {
                                        val undoPreBlocks = controller.workingBlocks
                                        val undoPreSeq = controller.editSeq
                                        try {
                                            val reverted = onRestoreVersion(res.style, res.backupVersionId, blockIds)
                                            if (reverted is DistillRestoreResult.Restored) {
                                                controller.applyServerOperationResult(
                                                    detail = reverted.style,
                                                    preActionBlocks = undoPreBlocks,
                                                    preActionEditSeq = undoPreSeq,
                                                    recordUndo = true,
                                                )
                                            } else {
                                                onNotify(saveFailedMsg, true, null, null)
                                            }
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (conflict: DistillRevisionConflictException) {
                                            conflict.currentStyle?.let(controller::syncFromObservedServer)
                                            onNotify(conflictTitleMsg, true, null, null)
                                        } catch (_: Exception) {
                                            onNotify(saveFailedMsg, true, null, null)
                                        }
                                    }
                                },
                            )
                        }
                        is DistillRestoreResult.NotFound -> onNotify(saveFailedMsg, true, null, null)
                    }
                }
            },
            onDuplicateFromVersion = { versionId ->
                val targetId = controller.styleId ?: return@VersionHistorySheet
                if (actionBusy) return@VersionHistorySheet
                actionBusy = true
                uiScope.launch {
                    try {
                        val copy = onDuplicateFromVersion(targetId, versionId)
                        if (copy != null) {
                            val copyName = copy.name.ifBlank { untitledLabel }
                            onNotify(
                                context.getString(R.string.distill_duplicated_toast, copyName),
                                false,
                                null,
                                null,
                            )
                        } else {
                            onNotify(saveFailedMsg, true, null, null)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onNotify(saveFailedMsg, true, null, null)
                    } finally {
                        actionBusy = false
                    }
                }
            },
            onTrialVersion = onOpenTrial?.let { openTrial ->
                { versionId ->
                    runWithPersistedStyle { persisted ->
                        openTrial(persisted.id, null, versionId, DistillTrialSection.TRIALS)
                    }
                }
            },
            onCopyText = onCopyPlainText,
            onDismiss = { showVersionsSheet = false },
        )
    }

    if (showCandidatesSheet) {
        val candidateEditSavedMsg = stringResource(R.string.distill_candidate_edit_saved)
        val candidateRevConflictMsg = stringResource(R.string.distill_candidate_revision_conflict)
        CandidateReviewSheet(
            candidates = matchedCandidates,
            currentBlocks = controller.workingBlocks,
            busy = actionBusy,
            conflictState = candidateConflict,
            initialCandidateId = focusedCandidateId,
            onAdoptItems = { candidateId, candidateRevision, selections, forceIds ->
                runWithPersistedStyle { persisted ->
                    val id = persisted.id
                    val preBlocks = controller.workingBlocks
                    val preSeq = controller.editSeq
                    val req = DistillAdoptCandidateRequest(
                        operationId = Uuid.random().toString(),
                        styleId = id,
                        candidateId = candidateId,
                        selections = selections,
                        forceOverwriteItemIds = forceIds,
                        createBackupVersion = true,
                        expectedCandidateRevision = candidateRevision,
                    )
                    try {
                        when (val res = onAdoptCandidate(req)) {
                            is DistillAdoptResult.Adopted -> {
                                candidateConflict = null
                                controller.applyServerOperationResult(
                                    detail = res.style,
                                    preActionBlocks = preBlocks,
                                    preActionEditSeq = preSeq,
                                    recordUndo = true,
                                )
                                val count = res.adoptedItemIds.size.coerceAtLeast(selections.size)
                                val toastText = context.getString(R.string.distill_candidate_adopted_toast, count)
                                val backupId = res.backupVersionId
                                onNotify(
                                    toastText,
                                    false,
                                    if (backupId != null) undoLabel else null,
                                    if (backupId != null) {
                                        {
                                            uiScope.launch {
                                                val undoPreBlocks = controller.workingBlocks
                                                val undoPreSeq = controller.editSeq
                                                try {
                                                    val reverted = onRestoreVersion(res.style, backupId, null)
                                                    if (reverted is DistillRestoreResult.Restored) {
                                                        controller.applyServerOperationResult(
                                                            detail = reverted.style,
                                                            preActionBlocks = undoPreBlocks,
                                                            preActionEditSeq = undoPreSeq,
                                                            recordUndo = true,
                                                        )
                                                    } else {
                                                        onNotify(saveFailedMsg, true, null, null)
                                                    }
                                                } catch (cancel: CancellationException) {
                                                    throw cancel
                                                } catch (conflict: DistillRevisionConflictException) {
                                                    conflict.currentStyle?.let(controller::syncFromObservedServer)
                                                    onNotify(conflictTitleMsg, true, null, null)
                                                } catch (_: Exception) {
                                                    onNotify(saveFailedMsg, true, null, null)
                                                }
                                            }
                                        }
                                    } else null,
                                )
                                if (res.candidate.status == DistillCandidateStatus.ADOPTED) {
                                    showCandidatesSheet = false
                                }
                            }
                            is DistillAdoptResult.PartialConflict -> {
                                controller.applyServerOperationResult(
                                    detail = res.style,
                                    preActionBlocks = preBlocks,
                                    preActionEditSeq = preSeq,
                                    recordUndo = true,
                                )
                                candidateConflict = CandidateAdoptConflictState(
                                    candidateId = candidateId,
                                    candidateRevision = res.candidate.revision,
                                    originalSelections = selections,
                                    conflicts = res.conflicts,
                                    adoptedCount = res.adoptedItemIds.size,
                                )
                            }
                            is DistillAdoptResult.NotFound -> {
                                candidateConflict = null
                                onNotify(saveFailedMsg, true, null, null)
                            }
                        }
                    } catch (_: DistillCandidateConflictException) {
                        candidateConflict = null
                        onNotify(candidateRevConflictMsg, true, null, null)
                    }
                }
            },
            onSaveCandidateItemEdit = onUpdateCandidateItem?.let { updater ->
                { cand, itemId, st, expand ->
                    val targetStyleId = controller.styleId
                    if (targetStyleId != null && !actionBusy) {
                        actionBusy = true
                        uiScope.launch {
                            try {
                                updater.saveItem(targetStyleId, cand.id, cand.revision, itemId, st, expand)
                                onNotify(candidateEditSavedMsg, false, null, null)
                            } catch (_: DistillCandidateConflictException) {
                                onNotify(candidateRevConflictMsg, true, null, null)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                onNotify(saveFailedMsg, true, null, null)
                            } finally {
                                actionBusy = false
                            }
                        }
                    }
                }
            },
            onSaveCandidateItemEditSilent = onUpdateCandidateItem?.let { updater ->
                { candId, expectedRev, itemId, st, expand ->
                    val targetStyleId = controller.styleId
                    if (targetStyleId == null) null
                    else updater.saveItem(targetStyleId, candId, expectedRev, itemId, st, expand)
                }
            },
            flushScope = flushScope,
            onNotify = { msg -> onNotify(msg, false, null, null) },
            onContinueAdjustCandidate = if (onPreviewAdjustment != null && onStartAdjustment != null) {
                { cand ->
                    showCandidatesSheet = false
                    runWithPersistedStyle { persisted ->
                        adjustSheetRequest = DistillAdjustSheetRequest(
                            style = persisted,
                            scopeMode = DistillCandidateScopeMode.FULL,
                            sourceCandidate = cand,
                        )
                    }
                }
            } else null,
            onTrialCandidate = onOpenTrial?.let { openTrial ->
                { candId ->
                    showCandidatesSheet = false
                    runWithPersistedStyle { persisted ->
                        openTrial(persisted.id, candId, null, DistillTrialSection.TRIALS)
                    }
                }
            },
            onDiscardCandidate = { candidateId ->
                val targetId = controller.styleId ?: return@CandidateReviewSheet
                if (actionBusy) return@CandidateReviewSheet
                actionBusy = true
                uiScope.launch {
                    try {
                        onDiscardCandidate(targetId, candidateId)
                        candidateConflict = null
                        onNotify(candidateDiscardedToast, false, null, null)
                        if (openCandidates.size <= 1) {
                            showCandidatesSheet = false
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onNotify(saveFailedMsg, true, null, null)
                    } finally {
                        actionBusy = false
                    }
                }
            },
            onSaveCandidateAsNewStyle = { _, editedBlocks ->
                saveWorkingBlocksAsCopy(
                    blocksToCopy = editedBlocks,
                    nameSuffix = "(${matchedVersions.size + 1})",
                    resolveConflictAfterCopy = false,
                )
            },
            onReExtractMissing = { missingIds ->
                showCandidatesSheet = false
                uiScope.launch {
                    flushSerialSave()
                    onOpenSource(missingIds)
                }
            },
            onDismissConflict = { candidateConflict = null },
            onCopyText = onCopyPlainText,
            onDismiss = {
                candidateConflict = null
                showCandidatesSheet = false
            },
        )
    }

    val activeConflict = controller.conflictState
    if (showConflictSheet && activeConflict != null) {
        EditorConflictSheet(
            conflictState = activeConflict,
            busy = actionBusy,
            onKeepMine = {
                val forceIds = activeConflict.result.blockConflicts.mapTo(HashSet()) { it.blockId }
                val forceOrder = activeConflict.result.fieldConflicts.any { it.field == "blockOrder" }
                showConflictSheet = false
                uiScope.launch {
                    flushSerialSave(
                        targetController = controller,
                        forceOverwriteBlockIds = forceIds,
                        forceOverwriteOrder = forceOrder,
                    )
                }
            },
            onKeepLatest = {
                showConflictSheet = false
                controller.acceptLatestFromConflict()
                uiScope.launch {
                    clearRecoveryIfStillClean(controller, controller.editSeq)
                }
            },
            onSaveAsCopy = {
                showConflictSheet = false
                saveWorkingBlocksAsCopy(
                    blocksToCopy = controller.workingBlocks,
                    nameSuffix = null,
                    resolveConflictAfterCopy = true,
                )
            },
            onCopyText = onCopyPlainText,
            onDismiss = { showConflictSheet = false },
        )
    }

    if (showStatusDetailSheet && (controller.saveStatus == EditorSaveStatus.FAILED || controller.recoveredDraftNotice)) {
        EditorSaveStatusSheet(
            saveStatus = controller.saveStatus,
            errorMessage = controller.lastErrorMessage,
            recoveredDraftNotice = controller.recoveredDraftNotice,
            busy = actionBusy,
            onSaveNow = {
                showStatusDetailSheet = false
                uiScope.launch { flushSerialSave() }
            },
            onSaveAsCopy = {
                showStatusDetailSheet = false
                saveWorkingBlocksAsCopy(
                    blocksToCopy = controller.workingBlocks,
                    nameSuffix = null,
                    resolveConflictAfterCopy = false,
                )
            },
            onDismissRecovered = {
                controller.recoveredDraftNotice = false
                showStatusDetailSheet = false
            },
            onDismiss = { showStatusDetailSheet = false },
        )
    }

    if (showAddBlockDialog) {
        AddCustomBlockDialog(
            onConfirm = { title ->
                controller.addCustomBlock(title)
                showAddBlockDialog = false
            },
            onDismiss = { showAddBlockDialog = false },
        )
    }

    if (showSaveNamedDialog) {
        SaveNamedVersionDialog(
            suggestedName = "v${matchedVersions.size + 1}",
            onConfirm = { name ->
                showSaveNamedDialog = false
                runWithPersistedStyle { persisted ->
                    val created = onSaveNamedVersion(persisted, name)
                    if (created != null) {
                        val label = created.name.ifBlank { "v${created.versionNumber}" }
                        onNotify(
                            context.getString(R.string.distill_version_saved_toast, label),
                            false,
                            null,
                            null,
                        )
                    } else {
                        onNotify(saveFailedMsg, true, null, null)
                    }
                }
            },
            onDismiss = { showSaveNamedDialog = false },
        )
    }

    val pendingAdjustReq = adjustSheetRequest
    if (pendingAdjustReq != null && onPreviewAdjustment != null && onStartAdjustment != null) {
        DistillAdjustSheet(
            request = pendingAdjustReq,
            onPreview = onPreviewAdjustment,
            onStart = onStartAdjustment,
            onOpenSource = { onOpenSource(emptySet()) },
            onStarted = {
                dismissedAdjustWorkId = null
                onNotify(context.getString(R.string.distill_adjust_running), false, null, null)
            },
            onError = { err -> onNotify(err, true, null, null) },
            onDismiss = { adjustSheetRequest = null },
        )
    }
}

/**
 * Relocates pre-save editor selection spans onto the confirmed persisted style blocks:
 * every touched block must still exist by exact [DistillBlock.id], and every selected quote must
 * match either at its exact UTF-16 offset or uniquely inside that same block. Any ambiguity or
 * missing text fails closed (`null`) so the caller prompts the user to re-select.
 */
private fun relocateForgeSpansForPersistedStyle(
    preBlocks: List<DistillBlock>,
    selection: DistillBlockSelection,
    persistedBlocks: List<DistillBlock>,
): Pair<List<String>, List<ForgeSpan>>? {
    if (selection.isCollapsed || preBlocks.isEmpty() || persistedBlocks.isEmpty()) return null
    val anchorIdx = preBlocks.indexOfFirst { it.id == selection.anchor.blockId }
    val focusIdx = preBlocks.indexOfFirst { it.id == selection.focus.blockId }
    if (anchorIdx < 0 || focusIdx < 0) return null

    val (startIdx, startOff, endIdx, endOff) = when {
        anchorIdx < focusIdx -> listOf(anchorIdx, selection.anchor.offset, focusIdx, selection.focus.offset)
        anchorIdx > focusIdx -> listOf(focusIdx, selection.focus.offset, anchorIdx, selection.anchor.offset)
        selection.anchor.offset <= selection.focus.offset ->
            listOf(anchorIdx, selection.anchor.offset, focusIdx, selection.focus.offset)
        else -> listOf(focusIdx, selection.focus.offset, anchorIdx, selection.anchor.offset)
    }

    val preSpans = ArrayList<ForgeSpan>()
    for (i in startIdx..endIdx) {
        val block = preBlocks[i]
        val text = block.content
        if (text.isEmpty()) continue
        val rawStart = DistillEditing.snapSurrogateOffset(
            text,
            (if (i == startIdx) startOff else 0).coerceIn(0, text.length),
            biasForward = false,
        )
        val rawEnd = DistillEditing.snapSurrogateOffset(
            text,
            (if (i == endIdx) endOff else text.length).coerceIn(rawStart, text.length),
            biasForward = true,
        )
        if (rawStart >= rawEnd) continue
        val rawSlice = text.substring(rawStart, rawEnd)
        val trimmed = rawSlice.trim()
        if (trimmed.isEmpty()) continue
        val lead = rawSlice.indexOf(trimmed)
        val s = rawStart + lead
        val e = s + trimmed.length
        if (s in 0 until e && e <= text.length && text.substring(s, e) == trimmed) {
            preSpans.add(
                ForgeSpan(
                    blockId = block.id,
                    start = s,
                    end = e,
                    quote = trimmed,
                    kind = "keep",
                ),
            )
        }
    }
    if (preSpans.isEmpty()) return null

    val persistedById = persistedBlocks.associateBy { it.id }
    val relocatedBlockIds = ArrayList<String>(preSpans.size)
    val relocatedSpans = ArrayList<ForgeSpan>(preSpans.size)
    for (span in preSpans) {
        val targetBlock = persistedById[span.blockId] ?: return null
        val text = targetBlock.content
        val quote = span.quote
        val relocated = when {
            span.start in 0 until span.end &&
                span.end <= text.length &&
                text.substring(span.start, span.end) == quote &&
                DistillEditing.snapSurrogateOffset(text, span.start, false) == span.start &&
                DistillEditing.snapSurrogateOffset(text, span.end, true) == span.end -> {
                span
            }
            else -> {
                val first = text.indexOf(quote)
                if (first < 0 || text.lastIndexOf(quote) != first) {
                    return null
                }
                val end = first + quote.length
                if (DistillEditing.snapSurrogateOffset(text, first, false) != first ||
                    DistillEditing.snapSurrogateOffset(text, end, true) != end
                ) {
                    return null
                }
                span.copy(start = first, end = end)
            }
        }
        if (relocated.blockId !in relocatedBlockIds) {
            relocatedBlockIds.add(relocated.blockId)
        }
        relocatedSpans.add(relocated)
    }
    return relocatedBlockIds to relocatedSpans
}

@Composable
private fun EditorTopToolbar(
    viewMode: EditorViewMode,
    saveStatus: EditorSaveStatus,
    recoveredDraftNotice: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    pendingCandidateCount: Int,
    onSelectViewMode: (EditorViewMode) -> Unit,
    onSaveNow: () -> Unit,
    onOpenStatusDetail: () -> Unit,
    onOpenConflict: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onOpenCandidates: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val imeVisible = WindowInsets.isImeVisible
    val keyboardController = LocalSoftwareKeyboardController.current

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .padding(horizontal = AppSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Compact Whole / Blocks segmented switcher
            Surface(
                shape = MaterialTheme.shapes.small,
                color = colors.surfaceContainerLow,
            ) {
                Row(
                    modifier = Modifier.padding(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    EditorViewMode.entries.forEach { mode ->
                        val selected = mode == viewMode
                        val labelRes = when (mode) {
                            EditorViewMode.WHOLE -> R.string.distill_editor_whole
                            EditorViewMode.BLOCKS -> R.string.distill_editor_blocks
                        }
                        Surface(
                            onClick = { onSelectViewMode(mode) },
                            shape = MaterialTheme.shapes.extraSmall,
                            color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
                            contentColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                            modifier = Modifier.testTag("distill_editor_mode_${mode.key}"),
                        ) {
                            Text(
                                text = stringResource(labelRes),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            // Fixed-height save status slot
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                when {
                    saveStatus == EditorSaveStatus.CONFLICT -> {
                        Surface(
                            onClick = onOpenConflict,
                            shape = MaterialTheme.shapes.small,
                            color = colors.errorContainer,
                            contentColor = colors.onErrorContainer,
                            modifier = Modifier.testTag("distill_editor_conflict_banner"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(HugeIcons.Alert02, null, modifier = Modifier.size(12.dp))
                                Text(
                                    text = stringResource(R.string.distill_editor_conflict_short),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    saveStatus == EditorSaveStatus.FAILED -> {
                        Surface(
                            onClick = onOpenStatusDetail,
                            shape = MaterialTheme.shapes.small,
                            color = colors.errorContainer,
                            contentColor = colors.onErrorContainer,
                            modifier = Modifier.testTag("distill_editor_save_failed_banner"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(HugeIcons.Alert02, null, modifier = Modifier.size(12.dp))
                                Text(
                                    text = stringResource(R.string.distill_editor_failed_short),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    recoveredDraftNotice -> {
                        Surface(
                            onClick = onOpenStatusDetail,
                            shape = MaterialTheme.shapes.small,
                            color = colors.secondaryContainer,
                            contentColor = colors.onSecondaryContainer,
                            modifier = Modifier.testTag("distill_editor_recovered_banner"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_editor_recovered_short),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                            )
                        }
                    }
                    saveStatus == EditorSaveStatus.SAVING -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(11.dp), strokeWidth = 1.5.dp)
                            Text(
                                text = stringResource(R.string.distill_editor_saving_short),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    saveStatus == EditorSaveStatus.DIRTY -> {
                        Text(
                            text = stringResource(R.string.distill_editor_dirty_short),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .clickable(onClick = onSaveNow)
                                .padding(vertical = 4.dp)
                                .testTag("distill_editor_save_now"),
                        )
                    }
                }
            }

            if (pendingCandidateCount > 0) {
                Surface(
                    onClick = onOpenCandidates,
                    shape = MaterialTheme.shapes.small,
                    color = colors.tertiaryContainer,
                    contentColor = colors.onTertiaryContainer,
                    modifier = Modifier.testTag("distill_editor_candidates_badge"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(12.dp))
                        Text(
                            text = "${stringResource(R.string.distill_candidates)} $pendingCandidateCount",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }

            IconButton(
                onClick = onUndo,
                enabled = canUndo,
                modifier = Modifier.size(32.dp).testTag("distill_editor_undo"),
            ) {
                Icon(
                    imageVector = HugeIcons.Undo,
                    contentDescription = stringResource(R.string.distill_undo),
                    modifier = Modifier.size(17.dp),
                )
            }
            IconButton(
                onClick = onRedo,
                enabled = canRedo,
                modifier = Modifier.size(32.dp).testTag("distill_editor_redo"),
            ) {
                Icon(
                    imageVector = HugeIcons.Redo,
                    contentDescription = stringResource(R.string.distill_redo),
                    modifier = Modifier.size(17.dp),
                )
            }
            if (imeVisible) {
                IconButton(
                    onClick = { keyboardController?.hide() },
                    modifier = Modifier.size(32.dp).testTag("distill_editor_hide_keyboard"),
                ) {
                    Icon(
                        imageVector = HugeIcons.ArrowDown01,
                        contentDescription = stringResource(R.string.distill_editor_hide_keyboard),
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun EditorSaveStatusSheet(
    saveStatus: EditorSaveStatus,
    errorMessage: String?,
    recoveredDraftNotice: Boolean,
    busy: Boolean,
    onSaveNow: () -> Unit,
    onSaveAsCopy: () -> Unit,
    onDismissRecovered: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AppSpacing.sm)
                .padding(bottom = AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Alert02,
                    contentDescription = null,
                    tint = if (saveStatus == EditorSaveStatus.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.distill_editor_status_detail_title),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
            }

            if (saveStatus == EditorSaveStatus.FAILED) {
                Text(
                    text = errorMessage?.takeIf { it.isNotBlank() } ?: stringResource(R.string.distill_save_failed),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onSaveAsCopy,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).testTag("distill_editor_failed_save_copy"),
                    ) {
                        Text(stringResource(R.string.distill_conflict_save_copy), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = onSaveNow,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).testTag("distill_editor_retry_save"),
                    ) {
                        Text(stringResource(R.string.distill_retry), maxLines = 1)
                    }
                }
            } else if (recoveredDraftNotice) {
                Text(
                    text = stringResource(R.string.distill_editor_recovered_draft),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onDismissRecovered,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.distill_close), maxLines = 1)
                    }
                    Button(
                        onClick = onSaveNow,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.distill_save), maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun EditorBottomBar(
    hasFinalized: Boolean,
    hasUnfinalizedChanges: Boolean,
    hasStyleOrContent: Boolean,
    hideFinalizeAndSource: Boolean = false,
    hasFocusedBlockContent: Boolean = false,
    pendingCandidateCount: Int,
    busy: Boolean,
    onNoContentHint: () -> Unit,
    onFinalizeClick: () -> Unit,
    onUnfinalizeClick: () -> Unit,
    onCopyWholeClick: () -> Unit,
    onMergeClick: () -> Unit,
    onSaveNamedVersion: () -> Unit,
    onOpenVersions: () -> Unit,
    onOpenCandidates: () -> Unit,
    onOpenTrial: (() -> Unit)? = null,
    onOpenSamples: (() -> Unit)? = null,
    onAiAdjustWhole: (() -> Unit)? = null,
    onAddBlock: () -> Unit,
    onAddWholeToFurnace: (() -> Unit)? = null,
    onAddCurrentBlockToFurnace: (() -> Unit)? = null,
    onOpenWholeInForge: (() -> Unit)? = null,
    onOpenCurrentBlockInForge: (() -> Unit)? = null,
    onReExtractAll: () -> Unit,
    onOpenInfo: () -> Unit,
    onExportStyle: (() -> Unit)? = null,
    onDeleteStyle: (() -> Unit)? = null,
) {
    var moreExpanded by remember { mutableStateOf(false) }
    val dimmedAlpha = if (hasStyleOrContent) 1f else 0.45f

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Finalize / finalized pill (fixed compact width for 360dp)
            if (!hideFinalizeAndSource) {
                if (hasFinalized && !hasUnfinalizedChanges) {
                    OutlinedButton(
                        onClick = { if (hasStyleOrContent) onOpenVersions() else onNoContentHint() },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        modifier = Modifier.alpha(dimmedAlpha).testTag("distill_editor_finalized_pill"),
                    ) {
                        Icon(HugeIcons.CheckmarkCircle02, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = stringResource(R.string.distill_status_finalized),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    FilledTonalButton(
                        onClick = { if (hasStyleOrContent) onFinalizeClick() else onNoContentHint() },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        modifier = Modifier.alpha(dimmedAlpha).testTag("distill_editor_finalize_btn"),
                    ) {
                        Icon(HugeIcons.Tick01, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = stringResource(R.string.distill_editor_finalize_short),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Whole-style copy (never hijacked by selection; selection has its own bar)
            IconButton(
                onClick = { if (hasStyleOrContent) onCopyWholeClick() else onNoContentHint() },
                modifier = Modifier.size(36.dp).alpha(dimmedAlpha).testTag("distill_editor_copy"),
            ) {
                Icon(
                    imageVector = HugeIcons.Copy01,
                    contentDescription = stringResource(R.string.distill_action_copy_text),
                    modifier = Modifier.size(18.dp),
                )
            }

            if (onAiAdjustWhole != null) {
                OutlinedButton(
                    onClick = { if (hasStyleOrContent) onAiAdjustWhole() else onNoContentHint() },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.alpha(dimmedAlpha).testTag("distill_editor_ai_adjust"),
                ) {
                    Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = stringResource(R.string.distill_adjust_title),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.weight(1f))

            // Primary action: use for assistant (sole solid primary button on screen)
            Button(
                onClick = { if (hasStyleOrContent) onMergeClick() else onNoContentHint() },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.alpha(dimmedAlpha).testTag("distill_editor_merge_btn"),
            ) {
                Icon(HugeIcons.Link01, null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.distill_library_use_for_assistant),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Overflow menu for secondary editor actions
            Box {
                IconButton(
                    onClick = { moreExpanded = true },
                    modifier = Modifier.size(36.dp).testTag("distill_editor_more"),
                ) {
                    Icon(
                        imageVector = HugeIcons.MoreVertical,
                        contentDescription = stringResource(R.string.more_options),
                        modifier = Modifier.size(18.dp),
                    )
                }
                DropdownMenu(
                    expanded = moreExpanded,
                    onDismissRequest = { moreExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.distill_versions)) },
                        leadingIcon = { Icon(HugeIcons.TransactionHistory, null, modifier = Modifier.size(16.dp)) },
                        enabled = hasStyleOrContent,
                        onClick = {
                            moreExpanded = false
                            onOpenVersions()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.distill_version_save_named)) },
                        leadingIcon = { Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(16.dp)) },
                        enabled = hasStyleOrContent,
                        onClick = {
                            moreExpanded = false
                            onSaveNamedVersion()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            val label = stringResource(R.string.distill_candidates)
                            Text(if (pendingCandidateCount > 0) "$label ($pendingCandidateCount)" else label)
                        },
                        leadingIcon = { Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            moreExpanded = false
                            onOpenCandidates()
                        },
                    )
                    if (onOpenTrial != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_trial_title)) },
                            leadingIcon = { Icon(HugeIcons.QuillWrite01, null, modifier = Modifier.size(16.dp)) },
                            enabled = hasStyleOrContent,
                            onClick = {
                                moreExpanded = false
                                onOpenTrial()
                            },
                        )
                    }
                    if (onOpenSamples != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_trial_tab_samples)) },
                            leadingIcon = { Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(16.dp)) },
                            enabled = hasStyleOrContent,
                            onClick = {
                                moreExpanded = false
                                onOpenSamples()
                            },
                        )
                    }
                    if (hasFinalized && !hideFinalizeAndSource) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_unfinalize)) },
                            leadingIcon = { Icon(HugeIcons.Cancel01, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                moreExpanded = false
                                onUnfinalizeClick()
                            },
                        )
                    }
                    if (onOpenWholeInForge != null && hasStyleOrContent) {
                        HorizontalDivider()
                        if (onOpenCurrentBlockInForge != null && hasFocusedBlockContent) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_editor_send_block_to_forge)) },
                                leadingIcon = { Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    moreExpanded = false
                                    onOpenCurrentBlockInForge()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_library_send_to_forge)) },
                            leadingIcon = { Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                moreExpanded = false
                                onOpenWholeInForge()
                            },
                        )
                    }
                    if (onAddWholeToFurnace != null && hasStyleOrContent) {
                        HorizontalDivider()
                        if (onAddCurrentBlockToFurnace != null && hasFocusedBlockContent) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_furnace_add_current_block)) },
                                leadingIcon = { Icon(HugeIcons.Fire, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    moreExpanded = false
                                    onAddCurrentBlockToFurnace()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_furnace_add_action)) },
                            leadingIcon = { Icon(HugeIcons.Fire, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                moreExpanded = false
                                onAddWholeToFurnace()
                            },
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.distill_editor_add_block)) },
                        leadingIcon = { Icon(HugeIcons.Add01, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            moreExpanded = false
                            onAddBlock()
                        },
                    )
                    if (!hideFinalizeAndSource) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_editor_reextract_all)) },
                            leadingIcon = { Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                moreExpanded = false
                                onReExtractAll()
                            },
                        )
                    }
                    if (hasStyleOrContent) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_action_edit_info)) },
                            leadingIcon = { Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                moreExpanded = false
                                onOpenInfo()
                            },
                        )
                    }
                    if (onExportStyle != null && hasStyleOrContent) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_file_export)) },
                            leadingIcon = { Icon(HugeIcons.Share01, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                moreExpanded = false
                                onExportStyle()
                            },
                        )
                    }
                    if (onDeleteStyle != null && hasStyleOrContent) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) },
                            leadingIcon = {
                                Icon(
                                    HugeIcons.Delete01,
                                    null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            onClick = {
                                moreExpanded = false
                                onDeleteStyle()
                            },
                        )
                    }
                }
            }
        }
    }
}

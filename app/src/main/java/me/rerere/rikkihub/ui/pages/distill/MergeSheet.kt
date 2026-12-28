package me.rerere.rikkihub.ui.pages.distill

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillMergeApplyRequest
import me.rerere.rikkihub.data.distill.DistillMergeApplyResult
import me.rerere.rikkihub.data.distill.DistillMergePreviewRequest
import me.rerere.rikkihub.data.distill.DistillMergePreviewResult
import me.rerere.rikkihub.data.distill.DistillMergeService
import me.rerere.rikkihub.data.distill.DistillMergeSourceSpec
import me.rerere.rikkihub.data.distill.DistillMergeTargetMode
import me.rerere.rikkihub.data.distill.DistillMergeUndoRequest
import me.rerere.rikkihub.data.distill.DistillMergeUndoResult
import me.rerere.rikkihub.data.distill.DistillMergeVersionMode
import me.rerere.rikkihub.data.mutation.MutationActor
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject

/**
 * Direct entry point for G4's mobile independent-merge sheet, backed by D1's [DistillMergeService].
 */
@Composable
fun DistillMergeSheet(
    state: DistillUiState,
    request: DistillMergeRequest,
    onDismiss: () -> Unit,
    onMerged: (DistillMergeApplyResult) -> Unit,
    modifier: Modifier = Modifier,
    settings: Settings = LocalSettings.current,
    mergeService: DistillMergeService = koinInject(),
    onFinalizeFirst: (suspend (List<DistillMergeSourceSpec>) -> Boolean)? = null,
    onOpenAssistant: ((assistantId: String) -> Unit)? = null,
) {
    val navController = LocalNavController.current

    var completedMergeToNotify by remember(request) {
        mutableStateOf<DistillMergeApplyResult?>(null)
    }

    fun finishAndDismiss() {
        val result = completedMergeToNotify
        completedMergeToNotify = null
        if (result != null) {
            onMerged(result)
        }
        onDismiss()
    }

    DistillMergeSheetContent(
        uiState = state,
        settings = settings,
        request = request,
        modifier = modifier,
        onPreview = { req -> mergeService.preview(req) },
        onApply = { req ->
            val result = mergeService.apply(req, actor = MutationActor.APP)
            if (result.isSuccess) {
                completedMergeToNotify = result
            }
            result
        },
        onUndo = { req ->
            val result = mergeService.undo(req, actor = MutationActor.APP)
            if (result.isSuccess) {
                completedMergeToNotify = null
            }
            result
        },
        onFinalizeFirst = onFinalizeFirst,
        onOpenAssistant = { assistantId ->
            finishAndDismiss()
            if (onOpenAssistant != null) {
                onOpenAssistant(assistantId)
            } else {
                navController.navigate(Screen.AssistantPrompt(assistantId))
            }
        },
        onDismiss = ::finishAndDismiss,
    )
}

/**
 * Full mobile independent-merge bottom sheet UI.
 * Supports existing & new assistant targets, version mode toggle, layout insertion slot with live
 * adjacent preview, entry selection & ordering, 3-way manual-edit conflict resolution, per-entry
 * literal switch, lock-time conflict & stale-generation recovery, and post-merge selective undo.
 */
@Composable
internal fun DistillMergeSheetContent(
    uiState: DistillUiState,
    settings: Settings,
    request: DistillMergeRequest,
    onPreview: suspend (DistillMergePreviewRequest) -> DistillMergePreviewResult,
    onApply: suspend (DistillMergeApplyRequest) -> DistillMergeApplyResult,
    onUndo: suspend (DistillMergeUndoRequest) -> DistillMergeUndoResult,
    onFinalizeFirst: (suspend (List<DistillMergeSourceSpec>) -> Boolean)? = null,
    onOpenAssistant: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val baseSources = remember(request) { request.toMergeSourceSpecs() }
    val canFinalizeFirst = remember(request) { mergeSourcesCanFinalizeFirst(request) }
    var finalizingFirst by remember { mutableStateOf(false) }
    val sourceSnapshots = remember(baseSources, uiState.styles, uiState.activeStyleDetail) {
        buildMergeSourceSnapshots(
            baseSources = baseSources,
            styles = uiState.styles,
            activeStyleDetail = uiState.activeStyleDetail,
        )
    }
    val hasFinalizedOption = remember(request, uiState.styles, uiState.activeStyleDetail) {
        mergeSourcesHaveFinalizedVersion(
            request = request,
            styles = uiState.styles,
            activeStyleDetail = uiState.activeStyleDetail,
        )
    }
    val selectableAssistants = remember(
        settings.assistants,
        request.targetAssistantId,
        uiState.rememberedTargetAssistantId,
        uiState.config.lastMergeAssistantId,
    ) {
        selectableMergeAssistants(
            allAssistants = settings.assistants,
            rememberedTargetId = request.targetAssistantId
                ?: uiState.rememberedTargetAssistantId
                ?: uiState.config.lastMergeAssistantId,
        )
    }

    var state by remember(request) {
        mutableStateOf(
            initialMergeSheetState(
                request = request,
                uiState = uiState,
                assistants = selectableAssistants,
                currentAssistantId = settings.assistantId.toString(),
            ),
        )
    }
    // Monotonic across sheet lifetime so stale preview responses from earlier inputs/requests never match.
    var latestPreviewSeq by remember { mutableLongStateOf(0L) }
    var previewLoadNonce by remember { mutableLongStateOf(0L) }

    val currentIdentity = remember(
        baseSources,
        sourceSnapshots,
        state.targetMode,
        state.selectedAssistantId,
        state.versionMode,
        state.insertBeforeIdentifier,
    ) {
        state.currentPreviewIdentity(
            baseSources = baseSources,
            sourceSnapshots = sourceSnapshots,
        )
    }

    // Keep selected existing assistant valid if the assistants list changes while open.
    LaunchedEffect(
        selectableAssistants,
        state.targetMode,
        state.selectedAssistantId,
        state.applying,
        state.applyResult,
    ) {
        if (state.applying || state.applyResult != null) return@LaunchedEffect
        if (state.targetMode == DistillMergeTargetMode.EXISTING) {
            val currentId = state.selectedAssistantId
            val exists = currentId != null && selectableAssistants.any {
                it.id.toString().equals(currentId, ignoreCase = true)
            }
            if (!exists) {
                val fallbackId = selectableAssistants.firstOrNull()?.id?.toString()
                if (!fallbackId.equals(currentId, ignoreCase = true)) {
                    val nextSeq = ++latestPreviewSeq
                    state = state.withAssistantSelected(fallbackId, nextSeq)
                    previewLoadNonce++
                }
            }
        }
    }

    val genericPreviewError = stringResource(R.string.distill_merge_preview_error)
    val genericUndoError = stringResource(R.string.distill_merge_undo_failed)
    val mergeLoadingHint = stringResource(R.string.distill_merge_loading_hint)
    val mergeNoAssistantHint = stringResource(R.string.distill_merge_no_assistant_hint)
    val mergeConflictPickHint = stringResource(R.string.distill_merge_conflict_pick_hint)
    val mergeNoSelectionHint = stringResource(R.string.distill_merge_no_selection)

    LaunchedEffect(request, currentIdentity, previewLoadNonce) {
        if (state.applying || state.applyResult != null) return@LaunchedEffect
        val seq = ++latestPreviewSeq
        val targetIdentity = currentIdentity

        if (baseSources.isEmpty()) {
            state = state.withPreviewStarted(seq).withPreviewFailed(seq, genericPreviewError)
            return@LaunchedEffect
        }
        if (targetIdentity.targetMode == DistillMergeTargetMode.EXISTING && targetIdentity.targetAssistantId == null) {
            state = state.withPreviewStarted(seq).withNoTargetAssistant(seq)
            return@LaunchedEffect
        }

        val previewReq = state.buildPreviewRequest(baseSources = baseSources)
        state = state.withPreviewStarted(seq)
        try {
            val result = onPreview(previewReq)
            if (seq != latestPreviewSeq || seq != state.activePreviewSeq) return@LaunchedEffect
            if (state.applying || state.applyResult != null) return@LaunchedEffect
            if (state.currentPreviewIdentity(baseSources, sourceSnapshots) != targetIdentity) {
                return@LaunchedEffect
            }
            state = when (result) {
                is DistillMergePreviewResult.Ready -> {
                    if (targetIdentity.matchesPreview(result.preview)) {
                        state.withPreviewLoaded(
                            requestSeq = seq,
                            identity = targetIdentity,
                            next = result.preview,
                        )
                    } else {
                        state.withPreviewFailed(seq, genericPreviewError)
                    }
                }
                is DistillMergePreviewResult.SourceNotFound ->
                    state.withPreviewFailed(seq, genericPreviewError)
                is DistillMergePreviewResult.TargetNotFound ->
                    state.withPreviewFailed(seq, genericPreviewError)
                is DistillMergePreviewResult.InvalidRequest -> {
                    val msg = result.reason.takeIf { it.isNotBlank() && !isMachineErrorCode(it) }
                        ?: genericPreviewError
                    state.withPreviewFailed(seq, msg)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            if (seq != latestPreviewSeq || seq != state.activePreviewSeq) return@LaunchedEffect
            if (state.applying || state.applyResult != null) return@LaunchedEffect
            state = state.withPreviewFailed(seq, genericPreviewError)
        }
    }

    fun triggerFreshPreview() {
        val nextSeq = ++latestPreviewSeq
        state = state.withFreshPreviewRequested(nextSeq)
        previewLoadNonce++
    }

    fun submitMerge() {
        if (state.applying || state.undoing) return
        val applyReq = state.buildApplyRequest(currentIdentity) ?: return
        val operationId = applyReq.operationId
        state = state.withApplyStarted(operationId)
        scope.launch {
            try {
                val result = onApply(applyReq)
                state = state.withApplyCompleted(operationId, result)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                state = state.withApplyFailed(operationId, genericPreviewError)
            }
        }
    }

    fun submitUndo() {
        if (state.undoing || state.applying) return
        val undoReq = state.buildUndoRequest() ?: return
        val mergeOpId = undoReq.mergeOperationId
        state = state.withUndoStarted(mergeOpId)
        scope.launch {
            try {
                val result = onUndo(undoReq)
                state = state.withUndoCompleted(mergeOpId, result)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                state = state.withUndoFailed(mergeOpId, genericUndoError)
            }
        }
    }

    val activePreview = state.verifiedPreview(currentIdentity)
    val effectiveItems = state.effectiveItems(currentIdentity)
    val selectedCount = state.selectedCount(currentIdentity)
    val hasUnresolvedConflicts = state.hasUnresolvedConflicts(currentIdentity)
    val canSubmit = state.canSubmit(currentIdentity) && !finalizingFirst
    val showStyleNameOnCards = state.showStyleNameOnCards(currentIdentity)
    val controlsEnabled = !state.applying && !state.undoing && !finalizingFirst && state.applyResult == null
    val selectedExistingAssistant = remember(selectableAssistants, state.selectedAssistantId) {
        val id = state.selectedAssistantId ?: return@remember null
        selectableAssistants.firstOrNull { it.id.toString().equals(id, ignoreCase = true) }
    }
    val allowConversationSystemPrompt = activePreview?.allowConversationSystemPrompt
        ?: (state.targetMode == DistillMergeTargetMode.EXISTING && selectedExistingAssistant?.allowConversationSystemPrompt == true)

    ModalBottomSheet(
        onDismissRequest = rememberGuardedSheetDismiss(sheetState, locked = state.applying || state.undoing, onDismiss = onDismiss),
        modifier = modifier,
        sheetState = sheetState,
        sheetGesturesEnabled = !state.applying && !state.undoing,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = AppSpacing.md, end = AppSpacing.xs, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_library_use_for_assistant),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(
                    onClick = onDismiss,
                    enabled = !state.applying && !state.undoing,
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), Modifier.size(18.dp))
                }
            }
            HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("distill_merge_sheet_list"),
                contentPadding = PaddingValues(horizontal = AppSpacing.md, vertical = AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val applyResult = state.applyResult
                if (applyResult != null) {
                    item("outcome") {
                        MergeApplyOutcomeSection(
                            result = applyResult,
                            undoResult = state.undoResult,
                            undoError = state.undoError,
                            retainedDraftItems = state.retainedDraftItems,
                            undoing = state.undoing,
                            onUndo = ::submitUndo,
                            onRefreshPreview = ::triggerFreshPreview,
                            onOpenAssistant = { assistantId ->
                                onOpenAssistant(assistantId)
                            },
                            onClose = onDismiss,
                        )
                    }
                } else {
                    item("target") {
                        MergeTargetSection(
                            targetMode = state.targetMode,
                            assistants = selectableAssistants,
                            selectedAssistantId = state.selectedAssistantId,
                            newAssistantName = state.newAssistantName,
                            newAssistantIdentityPrompt = state.newAssistantIdentityPrompt,
                            allowConversationSystemPrompt = allowConversationSystemPrompt,
                            enabled = controlsEnabled,
                            onTargetModeChange = { nextMode ->
                                if (nextMode != state.targetMode) {
                                    val fallbackId = state.selectedAssistantId
                                        ?: selectableAssistants.firstOrNull()?.id?.toString()
                                    val nextSeq = ++latestPreviewSeq
                                    state = state.withTargetModeSelected(
                                        nextMode = nextMode,
                                        fallbackAssistantId = fallbackId,
                                        nextSeq = nextSeq,
                                    )
                                    previewLoadNonce++
                                }
                            },
                            onSelectAssistant = { nextId ->
                                if (!nextId.equals(state.selectedAssistantId, ignoreCase = true)) {
                                    val nextSeq = ++latestPreviewSeq
                                    state = state.withAssistantSelected(
                                        nextAssistantId = nextId,
                                        nextSeq = nextSeq,
                                    )
                                    previewLoadNonce++
                                }
                            },
                            onNewAssistantNameChange = { value ->
                                state = state.copy(newAssistantName = value, newAssistantNameDirty = true)
                            },
                            onNewAssistantIdentityChange = { value ->
                                state = state.copy(
                                    newAssistantIdentityPrompt = value,
                                    newAssistantIdentityDirty = true,
                                )
                            },
                        )
                    }

                    item("version") {
                        MergeSourceVersionSection(
                            versionMode = state.versionMode,
                            hasFinalizedOption = hasFinalizedOption,
                            followAllFinalized = state.allFollowFinalized(currentIdentity),
                            onFollowAllChange = { followAll ->
                                state = state.withFollowAll(currentIdentity, followAll)
                            },
                            enabled = controlsEnabled,
                            onVersionModeChange = { nextVersion ->
                                if (nextVersion != state.versionMode) {
                                    val nextSeq = ++latestPreviewSeq
                                    state = state.withVersionModeSelected(
                                        nextVersionMode = nextVersion,
                                        nextSeq = nextSeq,
                                    )
                                    previewLoadNonce++
                                }
                            },
                            canFinalizeFirst = canFinalizeFirst,
                            finalizingFirst = finalizingFirst,
                            onFinalizeFirst = onFinalizeFirst?.let { finalize ->
                                {
                                    if (!finalizingFirst && controlsEnabled) {
                                        finalizingFirst = true
                                        scope.launch {
                                            try {
                                                val ok = finalize(baseSources)
                                                if (ok) {
                                                    val nextSeq = ++latestPreviewSeq
                                                    state = state.withVersionModeSelected(
                                                        nextVersionMode = DistillMergeVersionMode.FINALIZED,
                                                        nextSeq = nextSeq,
                                                    )
                                                    previewLoadNonce++
                                                }
                                            } catch (ce: CancellationException) {
                                                throw ce
                                            } finally {
                                                finalizingFirst = false
                                            }
                                        }
                                    }
                                }
                            },
                        )
                    }

                    val positionAdjacent = activePreview?.adjacent
                        ?: state.retainedAdjacent.takeIf { state.targetMode == DistillMergeTargetMode.EXISTING }
                    if (positionAdjacent != null) {
                        item("position") {
                            MergeInsertPositionSection(
                                targetMode = activePreview?.targetMode ?: state.targetMode,
                                adjacent = positionAdjacent,
                                selectedInsertBefore = state.insertBeforeIdentifier,
                                enabled = controlsEnabled,
                                onSelectInsertBefore = { anchor ->
                                    if (anchor != state.insertBeforeIdentifier) {
                                        val nextSeq = ++latestPreviewSeq
                                        state = state.withInsertBeforeSelected(
                                            anchor = anchor,
                                            nextSeq = nextSeq,
                                        )
                                        previewLoadNonce++
                                    }
                                },
                            )
                        }
                    }

                    if (state.loadingPreview && activePreview == null) {
                        item("loading") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 20.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Text(
                                    text = stringResource(R.string.distill_merge_loading),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 10.dp),
                                )
                            }
                        }
                    }

                    val previewErr = state.previewError
                    if (previewErr != null) {
                        item("error") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MergeInfoBanner(text = previewErr, isWarning = true)
                                if (activePreview == null && state.retainedDraftItems.isNotEmpty()) {
                                    MergeRetainedDraftItemsCard(items = state.retainedDraftItems)
                                }
                                OutlinedButton(
                                    onClick = ::triggerFreshPreview,
                                    enabled = controlsEnabled && !state.loadingPreview,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("distill_merge_retry_preview"),
                                ) {
                                    Icon(HugeIcons.Refresh03, null, Modifier.size(16.dp))
                                    Text(
                                        text = stringResource(R.string.distill_retry),
                                        modifier = Modifier.padding(start = 6.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (activePreview != null) {
                        item("entries_header") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.distill_merge_entries_title,
                                        selectedCount,
                                        effectiveItems.size,
                                    ),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                )
                                if (state.loadingPreview) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                }
                                TextButton(
                                    onClick = { state = state.selectActiveDefaults(currentIdentity) },
                                    enabled = controlsEnabled && effectiveItems.isNotEmpty(),
                                ) {
                                    Text(stringResource(R.string.distill_merge_select_default))
                                }
                            }
                        }

                        itemsIndexed(
                            items = effectiveItems,
                            key = { _, item -> item.itemKey },
                        ) { index, item ->
                            MergePreviewItemCard(
                                item = item,
                                index = index,
                                totalCount = effectiveItems.size,
                                showStyleName = showStyleNameOnCards,
                                targetTavernMode = state.targetMode == DistillMergeTargetMode.EXISTING &&
                                    selectedExistingAssistant?.tavernMode == true,
                                enabled = controlsEnabled,
                                onToggleSelected = { checked ->
                                    state = state.toggleItemSelected(currentIdentity, item.itemKey, checked)
                                },
                                onMove = { delta ->
                                    state = state.moveItem(currentIdentity, item.itemKey, delta)
                                },
                                onSelectResolution = { resolution ->
                                    state = state.selectConflictResolution(currentIdentity, item.itemKey, resolution)
                                },
                                follow = state.follows(item),
                                onFollow = { value ->
                                    state = state.copy(followByKey = state.followByKey + (item.itemKey to value))
                                },
                                replaceEntryId = state.replaceByKey[item.itemKey],
                                replacements = activePreview?.adjacent?.layoutSlots.orEmpty().filter { slot ->
                                    slot.replaceableContent != null && effectiveItems.none {
                                        it.selected && it.itemKey != item.itemKey &&
                                            (it.existingEntryId == slot.identifier || state.replaceByKey[it.itemKey] == slot.identifier)
                                    }
                                },
                                onReplace = { slot ->
                                    state = state.copy(
                                        replaceByKey = if (slot == null) state.replaceByKey - item.itemKey
                                        else state.replaceByKey + (item.itemKey to slot.identifier),
                                    )
                                    slot?.literalText?.let { state = state.toggleItemLiteral(currentIdentity, item.itemKey, it) }
                                },
                                onToggleLiteral = { literal ->
                                    state = state.toggleItemLiteral(currentIdentity, item.itemKey, literal)
                                },
                            )
                        }
                    }
                }
            }

            if (state.applyResult == null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val footerHint = when {
                        activePreview != null && hasUnresolvedConflicts ->
                            stringResource(R.string.distill_merge_conflict_pick_hint)
                        activePreview != null && !state.loadingPreview && selectedCount == 0 ->
                            stringResource(R.string.distill_merge_no_selection)
                        else -> null
                    }
                    if (footerHint != null) {
                        Text(
                            text = footerHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = onDismiss,
                            enabled = !state.applying,
                        ) {
                            Text(stringResource(R.string.distill_cancel))
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            Button(
                                onClick = {
                                    if (canSubmit) {
                                        submitMerge()
                                    } else {
                                        val hint = when {
                                            state.loadingPreview -> mergeLoadingHint
                                            state.targetMode == DistillMergeTargetMode.EXISTING && state.selectedAssistantId == null ->
                                                mergeNoAssistantHint
                                            state.previewError != null -> state.previewError!!
                                            hasUnresolvedConflicts -> mergeConflictPickHint
                                            selectedCount == 0 -> mergeNoSelectionHint
                                            else -> mergeLoadingHint
                                        }
                                        Toast.makeText(context, hint, Toast.LENGTH_SHORT).show()
                                    }
                                },
                                enabled = !state.applying && !finalizingFirst,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .alpha(if (canSubmit) 1f else 0.45f)
                                    .testTag("distill_merge_confirm_button"),
                            ) {
                                if (state.applying) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                    )
                                    Text(
                                        text = stringResource(R.string.distill_merge_applying),
                                        modifier = Modifier.padding(start = 8.dp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                } else {
                                    Text(
                                        text = stringResource(
                                            if (state.targetMode == DistillMergeTargetMode.CREATE_NEW) {
                                                R.string.distill_merge_confirm_create
                                            } else {
                                                R.string.distill_merge_confirm_apply
                                            },
                                            selectedCount,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

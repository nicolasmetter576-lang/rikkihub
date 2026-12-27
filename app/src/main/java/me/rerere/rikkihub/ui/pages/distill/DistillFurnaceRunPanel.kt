package me.rerere.rikkihub.ui.pages.distill

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.Lock
import me.rerere.hugeicons.stroke.LockOpen
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.QuillWrite01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillAdjustmentWork
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillCandidateScopeMode
import me.rerere.rikkihub.data.distill.DistillCandidateStatus
import me.rerere.rikkihub.data.distill.DistillFurnaceAction
import me.rerere.rikkihub.data.distill.DistillFurnaceGroup
import me.rerere.rikkihub.data.distill.DistillFurnaceGroupStatus
import me.rerere.rikkihub.data.distill.DistillFurnaceLockProblem
import me.rerere.rikkihub.data.distill.DistillFurnaceMethod
import me.rerere.rikkihub.data.distill.DistillFurnaceOutput
import me.rerere.rikkihub.data.distill.DistillFurnaceOutputLock
import me.rerere.rikkihub.data.distill.DistillFurnaceRun
import me.rerere.rikkihub.data.distill.DistillFurnaceRunStatus
import me.rerere.rikkihub.data.distill.DistillFurnaceRunSummary
import me.rerere.rikkihub.data.distill.DistillFurnaceWeightMode
import me.rerere.rikkihub.data.distill.DistillReceiptStatus
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.composerSurface

private data class PendingRetryConfirm(
    val runId: String,
    val groupId: String,
    val isUnconfirmed: Boolean,
    val isTogether: Boolean,
    val streamOverride: Boolean?,
)

private data class PendingApplyOutputEdit(
    val runId: String,
    val output: DistillFurnaceOutput,
    val expectedCurrent: String,
)

private data class PendingManualBlockEdit(
    val styleDetail: DistillStyleDetail,
    val blockId: String,
    val title: String,
    val initialText: String,
)

private data class PendingFileDialog(
    val runId: String,
    val suggestedName: String,
    val forMerge: Boolean,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillFurnaceRunPanel(
    runs: List<DistillFurnaceRunSummary>,
    activeRun: DistillFurnaceRun?,
    activeRunStyle: DistillStyleDetail?,
    activeRunCandidates: List<DistillCandidate>,
    activeRunAdjustmentWorks: List<DistillAdjustmentWork>,
    busy: Boolean,
    listState: LazyListState,
    onScrollChanged: (Int, Int) -> Unit,
    onSelectRun: (String) -> Unit,
    onStopRun: (String) -> Unit,
    onRetryGroup: (runId: String, groupIds: List<String>, confirmResend: Boolean, streamOverride: Boolean?) -> Unit,
    onResolveConflict: (runId: String, targetId: String, keepLockId: String?, keepAll: Boolean) -> Unit,
    onApplyOutput: (runId: String, targetId: String, text: String, expectedCurrent: String, onDone: () -> Unit) -> Unit,
    onSaveManualBlockEdit: (styleDetail: DistillStyleDetail, blockId: String, expected: String, next: String, onDone: () -> Unit) -> Unit,
    onOpenAiAdjust: (styleDetail: DistillStyleDetail, scopeMode: DistillCandidateScopeMode, blockIds: List<String>) -> Unit,
    onOpenCandidates: (candidateId: String?) -> Unit,
    onStopAdjustment: (String) -> Unit,
    onRetryAdjustment: (String, Boolean) -> Unit,
    onOpenTrial: (styleId: String) -> Unit,
    onLockOutputAndRebrew: (runId: String, targetId: String, extraOutputLocks: List<DistillFurnaceOutputLock>) -> Unit,
    onRebrewSame: (runId: String, outputLocks: List<DistillFurnaceOutputLock>) -> Unit,
    onLoadRunToEdit: (runId: String, lockTargetIds: Set<String>) -> Unit,
    onFileRun: (runId: String, name: String, openMergeAfter: Boolean) -> Unit,
    onOpenFiledStyle: (styleId: String) -> Unit,
    onOpenMergeDirectly: (styleId: String) -> Unit,
    onDiscardRun: (runId: String, ordinal: Int) -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme

    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { (idx, off) -> onScrollChanged(idx, off) }
    }

    if (runs.isEmpty()) {
        Box(
            modifier = modifier.fillMaxSize().padding(AppSpacing.lg),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.distill_furnace_runs_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
        return
    }

    val run = activeRun
    val runId = run?.summary?.runId
    val lockedTargetIds = remember(runId) { mutableStateListOf<String>() }
    val showOriginalMap = remember(runId) { mutableStateMapOf<String, Boolean>() }
    var snapshotExpanded by remember(runId) { mutableStateOf(false) }
    var dismissedAdjustWorkId by remember(runId) { mutableStateOf<String?>(null) }

    var pendingRetryConfirm by remember { mutableStateOf<PendingRetryConfirm?>(null) }
    var pendingApplyEdit by remember { mutableStateOf<PendingApplyOutputEdit?>(null) }
    var pendingManualEdit by remember { mutableStateOf<PendingManualBlockEdit?>(null) }
    var pendingFileDialog by remember { mutableStateOf<PendingFileDialog?>(null) }

    val openCandidates = remember(activeRunCandidates) {
        activeRunCandidates.filter {
            it.status != DistillCandidateStatus.DISCARDED && it.status != DistillCandidateStatus.ADOPTED
        }
    }
    val latestAdjustWork = remember(activeRunAdjustmentWorks, dismissedAdjustWorkId) {
        activeRunAdjustmentWorks.firstOrNull { w ->
            w.status.isActive ||
                (w.workId != dismissedAdjustWorkId && (w.candidateId != null || w.status.canRetry))
        }
    }

    fun collectSelectedOutputLocks(currentRun: DistillFurnaceRun): List<DistillFurnaceOutputLock> {
        val styleBlocksById = activeRunStyle?.blocks?.associateBy { it.id }.orEmpty()
        return lockedTargetIds.mapNotNull { tId ->
            val output = currentRun.groups.asSequence()
                .flatMap { it.outputs.asSequence() }
                .firstOrNull { it.targetId == tId }
                ?: return@mapNotNull null
            val text = if (!currentRun.summary.styleDeleted) {
                styleBlocksById[output.blockId]?.content?.takeIf { it.isNotBlank() } ?: output.text
            } else {
                output.text
            }
            if (text.isBlank()) null
            else DistillFurnaceOutputLock(targetId = tId, runId = currentRun.summary.runId, text = text)
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Horizontal run switcher
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(runs, key = { it.runId }) { summary ->
                val selected = summary.runId == runId
                val ordinalLabel = stringResource(R.string.distill_furnace_run_ordinal, summary.ordinal)
                val statusShort = runStatusShortLabel(summary)
                val filedTag = if (summary.filed) " · " + stringResource(R.string.distill_furnace_run_filed_badge) else ""
                CliChoiceChip(
                    label = "$ordinalLabel · $statusShort$filedTag",
                    selected = selected,
                    onClick = { onSelectRun(summary.runId) },
                    modifier = Modifier.testTag("furnace_run_chip_${summary.ordinal}"),
                )
            }
        }

        if (run == null) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
            }
            return
        }

        if (latestAdjustWork != null) {
            DistillAdjustmentStatusBar(
                work = latestAdjustWork,
                onOpenCandidate = { candId ->
                    dismissedAdjustWorkId = latestAdjustWork.workId
                    onOpenCandidates(candId)
                },
                onStop = onStopAdjustment,
                onRetry = onRetryAdjustment,
                onDismiss = { dismissedAdjustWorkId = latestAdjustWork.workId },
            )
        }

        val styleBlocksById = remember(activeRunStyle) {
            activeRunStyle?.blocks?.associateBy { it.id }.orEmpty()
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .testTag("furnace_run_list"),
            contentPadding = PaddingValues(horizontal = AppSpacing.sm, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Run summary header (status, stop button, pending candidates, deleted notice)
            if (
                run.summary.status != DistillFurnaceRunStatus.COMPLETED || run.summary.filed ||
                run.summary.styleDeleted || openCandidates.isNotEmpty()
            ) {
                item("run_header_${run.summary.runId}") {
                    RunStatusHeaderCard(
                        run = run,
                        pendingCandidateCount = openCandidates.size,
                        onStop = { onStopRun(run.summary.runId) },
                        onOpenCandidates = { onOpenCandidates(openCandidates.firstOrNull()?.id) },
                    )
                }
            }

            // Collapsible frozen materials & weights snapshot for this run
            item("run_snapshot_${run.summary.runId}") {
                RunFrozenMaterialsCard(
                    run = run,
                    expanded = snapshotExpanded,
                    onToggle = { snapshotExpanded = !snapshotExpanded },
                )
            }

            // Each group and its outputs
            items(run.groups, key = { "${run.summary.runId}_${it.id}" }) { group ->
                val isTogether = run.recipe.method == DistillFurnaceMethod.TOGETHER
                RunGroupCard(
                    run = run,
                    group = group,
                    isTogether = isTogether,
                    streamingText = run.streaming[group.id].orEmpty(),
                    styleDetail = activeRunStyle,
                    styleBlocksById = styleBlocksById,
                    lockedTargetIds = lockedTargetIds,
                    showOriginalMap = showOriginalMap,
                    busy = busy,
                    onResolveConflict = { targetId, keepId, keepAll ->
                        onResolveConflict(run.summary.runId, targetId, keepId, keepAll)
                    },
                    onRetryClicked = { streamOverride ->
                        if (group.status == DistillFurnaceGroupStatus.UNCONFIRMED) {
                            pendingRetryConfirm = PendingRetryConfirm(
                                runId = run.summary.runId,
                                groupId = group.id,
                                isUnconfirmed = true,
                                isTogether = isTogether,
                                streamOverride = streamOverride,
                            )
                        } else {
                            onRetryGroup(run.summary.runId, listOf(group.id), false, streamOverride)
                        }
                    },
                    onToggleLockTarget = { targetId ->
                        if (targetId in lockedTargetIds) lockedTargetIds.remove(targetId)
                        else lockedTargetIds.add(targetId)
                    },
                    onToggleOriginal = { targetId ->
                        showOriginalMap[targetId] = !(showOriginalMap[targetId] ?: false)
                    },
                    onOpenApplyEdit = { output, expected ->
                        pendingApplyEdit = PendingApplyOutputEdit(
                            runId = run.summary.runId,
                            output = output,
                            expectedCurrent = expected,
                        )
                    },
                    onOpenManualEdit = { detail, blockId, title, currentText ->
                        pendingManualEdit = PendingManualBlockEdit(
                            styleDetail = detail,
                            blockId = blockId,
                            title = title,
                            initialText = currentText,
                        )
                    },
                    onOpenBlockAiAdjust = { detail, blockId ->
                        onOpenAiAdjust(detail, DistillCandidateScopeMode.BLOCK, listOf(blockId))
                    },
                    onLockAndRebrew = { targetId ->
                        onLockOutputAndRebrew(
                            run.summary.runId,
                            targetId,
                            collectSelectedOutputLocks(run),
                        )
                    },
                    onCopyText = onCopyText,
                )
            }
        }

        // Bottom thumb-reachable run actions bar
        RunBottomActionBar(
            run = run,
            activeRunStyle = activeRunStyle,
            lockedCount = lockedTargetIds.size,
            busy = busy,
            onTryWrite = { onOpenTrial(run.summary.styleId) },
            onFileToLibrary = {
                val suggested = run.summary.name.ifBlank {
                    context.getString(R.string.distill_furnace_default_run_name, run.summary.ordinal)
                }
                pendingFileDialog = PendingFileDialog(run.summary.runId, suggested, forMerge = false)
            },
            onOpenFiledStyle = { onOpenFiledStyle(run.summary.styleId) },
            onMergeAssistant = {
                if (run.summary.filed && !run.summary.styleDeleted) {
                    onOpenMergeDirectly(run.summary.styleId)
                } else {
                    val suggested = run.summary.name.ifBlank {
                        context.getString(R.string.distill_furnace_default_run_name, run.summary.ordinal)
                    }
                    pendingFileDialog = PendingFileDialog(run.summary.runId, suggested, forMerge = true)
                }
            },
            onRebrewSame = { onRebrewSame(run.summary.runId, collectSelectedOutputLocks(run)) },
            onLoadToEdit = { onLoadRunToEdit(run.summary.runId, lockedTargetIds.toSet()) },
            onAiAdjustFull = {
                activeRunStyle?.let { detail ->
                    onOpenAiAdjust(detail, DistillCandidateScopeMode.FULL, emptyList())
                }
            },
            onDiscardRun = { onDiscardRun(run.summary.runId, run.summary.ordinal) },
        )
    }

    // Unconfirmed retry confirmation dialog (explains possible billing + together full-group resend)
    pendingRetryConfirm?.let { req ->
        AlertDialog(
            onDismissRequest = { pendingRetryConfirm = null },
            title = { Text(stringResource(R.string.distill_furnace_retry_unconfirmed_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.distill_furnace_retry_unconfirmed_desc),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (req.isTogether) {
                        Text(
                            text = stringResource(R.string.distill_furnace_retry_together_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingRetryConfirm = null
                        onRetryGroup(req.runId, listOf(req.groupId), true, req.streamOverride)
                    },
                ) {
                    Text(stringResource(R.string.distill_furnace_retry_confirm_btn))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRetryConfirm = null }) {
                    Text(stringResource(R.string.distill_cancel))
                }
            },
        )
    }

    // Edit & Apply dialog for outputs with lock mismatches or unapplied results
    pendingApplyEdit?.let { req ->
        ApplyOutputEditDialog(
            output = req.output,
            busy = busy,
            onCopyText = onCopyText,
            onConfirm = { editedText ->
                onApplyOutput(req.runId, req.output.targetId, editedText, req.expectedCurrent) {
                    pendingApplyEdit = null
                }
            },
            onDismiss = { pendingApplyEdit = null },
        )
    }

    // In-place manual block edit dialog (updates run's style directly via repository.updateStyle)
    pendingManualEdit?.let { req ->
        ManualEditBlockDialog(
            title = req.title,
            initialText = req.initialText,
            busy = busy,
            onConfirm = { nextText ->
                onSaveManualBlockEdit(req.styleDetail, req.blockId, req.initialText, nextText) {
                    pendingManualEdit = null
                }
            },
            onDismiss = { pendingManualEdit = null },
        )
    }

    // Save to library / File-before-merge dialog
    pendingFileDialog?.let { req ->
        var styleName by remember(req) { mutableStateOf(req.suggestedName) }
        AlertDialog(
            onDismissRequest = { if (!busy) pendingFileDialog = null },
            title = { Text(stringResource(R.string.distill_furnace_file_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (req.forMerge) {
                        Text(
                            text = stringResource(R.string.distill_furnace_file_for_merge_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedTextField(
                        value = styleName,
                        onValueChange = { styleName = it },
                        label = { Text(stringResource(R.string.distill_furnace_file_name_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("furnace_file_name_input"),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val finalName = styleName.trim().ifBlank { req.suggestedName }
                        pendingFileDialog = null
                        onFileRun(req.runId, finalName, req.forMerge)
                    },
                    enabled = !busy && styleName.isNotBlank(),
                ) {
                    Text(
                        stringResource(
                            if (req.forMerge) R.string.distill_furnace_file_and_merge
                            else R.string.distill_save,
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingFileDialog = null }, enabled = !busy) {
                    Text(stringResource(R.string.distill_cancel))
                }
            },
        )
    }
}

@Composable
private fun runStatusShortLabel(summary: DistillFurnaceRunSummary): String = when (summary.status) {
    DistillFurnaceRunStatus.QUEUED -> stringResource(R.string.distill_furnace_run_status_queued)
    DistillFurnaceRunStatus.RUNNING -> stringResource(
        R.string.distill_furnace_run_status_running,
        summary.groupsDone,
        summary.groupsTotal,
    )
    DistillFurnaceRunStatus.STOPPING -> stringResource(R.string.distill_furnace_run_status_stopping)
    DistillFurnaceRunStatus.COMPLETED -> stringResource(R.string.distill_furnace_run_status_completed)
    DistillFurnaceRunStatus.PARTIAL -> stringResource(R.string.distill_furnace_run_status_partial)
    DistillFurnaceRunStatus.FAILED -> stringResource(R.string.distill_furnace_run_status_failed)
    DistillFurnaceRunStatus.STOPPED -> stringResource(R.string.distill_furnace_run_status_stopped)
    DistillFurnaceRunStatus.NEEDS_VERIFICATION -> stringResource(R.string.distill_furnace_run_status_unconfirmed)
}

@Composable
private fun groupStatusLabel(status: DistillFurnaceGroupStatus): String = stringResource(
    when (status) {
        DistillFurnaceGroupStatus.QUEUED -> R.string.distill_furnace_run_status_queued
        DistillFurnaceGroupStatus.RUNNING -> R.string.distill_furnace_start_running
        DistillFurnaceGroupStatus.DONE -> R.string.distill_furnace_run_status_completed
        DistillFurnaceGroupStatus.PARTIAL -> R.string.distill_furnace_run_status_partial
        DistillFurnaceGroupStatus.FAILED -> R.string.distill_furnace_run_status_failed
        DistillFurnaceGroupStatus.STOPPED -> R.string.distill_furnace_run_status_stopped
        DistillFurnaceGroupStatus.UNCONFIRMED -> R.string.distill_furnace_run_status_unconfirmed
        DistillFurnaceGroupStatus.CONFLICT -> R.string.distill_furnace_run_status_conflict
    },
)

@Composable
private fun outputSourceLabel(source: DistillFurnaceAction): String = stringResource(
    when (source) {
        DistillFurnaceAction.GENERATE -> R.string.distill_furnace_source_generate
        DistillFurnaceAction.LOCKED -> R.string.distill_furnace_source_locked
        DistillFurnaceAction.REUSE -> R.string.distill_furnace_source_reuse
        DistillFurnaceAction.CONFLICT -> R.string.distill_furnace_source_conflict
        DistillFurnaceAction.EMPTY -> R.string.distill_furnace_source_empty
    },
)

@Composable
private fun lockProblemLabel(problem: DistillFurnaceLockProblem): String = stringResource(
    when (problem) {
        DistillFurnaceLockProblem.MISSING -> R.string.distill_furnace_lock_issue_missing
        DistillFurnaceLockProblem.REPEATED -> R.string.distill_furnace_lock_issue_repeated
        DistillFurnaceLockProblem.UNKNOWN -> R.string.distill_furnace_lock_issue_unknown
        DistillFurnaceLockProblem.MOVED -> R.string.distill_furnace_lock_issue_moved
    },
)

@Composable
private fun RunStatusHeaderCard(
    run: DistillFurnaceRun,
    pendingCandidateCount: Int,
    onStop: () -> Unit,
    onOpenCandidates: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isActive = run.summary.status.isActive
    val isWarning = run.summary.status == DistillFurnaceRunStatus.FAILED ||
        run.summary.status == DistillFurnaceRunStatus.NEEDS_VERIFICATION

    Surface(
        shape = MaterialTheme.shapes.small,
        color = when {
            isWarning -> colors.errorContainer.copy(alpha = 0.55f)
            isActive -> colors.primaryContainer.copy(alpha = 0.5f)
            else -> colors.surfaceContainerLow
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isActive) {
                    CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = buildString {
                            append(stringResource(R.string.distill_furnace_run_ordinal, run.summary.ordinal))
                            append(" · ")
                            append(runStatusShortLabel(run.summary))
                            if (run.summary.filed && run.summary.name.isNotBlank()) {
                                append(" · ")
                                append(run.summary.name)
                            }
                        },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    run.summary.errorCode?.let { errCode ->
                        Text(
                            text = stringResource(distillJobErrorLabelRes(errCode)),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                }
                if (isActive) {
                    OutlinedButton(
                        onClick = onStop,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Icon(HugeIcons.Stop, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.distill_stop), style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (pendingCandidateCount > 0) {
                    FilledTonalButton(
                        onClick = onOpenCandidates,
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                    ) {
                        Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(13.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "${stringResource(R.string.distill_candidates)} $pendingCandidateCount",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
            if (run.summary.styleDeleted) {
                Text(
                    text = stringResource(R.string.distill_furnace_run_style_deleted_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun RunFrozenMaterialsCard(
    run: DistillFurnaceRun,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val methodLabel = stringResource(
        if (run.recipe.method == DistillFurnaceMethod.TOGETHER) R.string.distill_furnace_method_together
        else R.string.distill_furnace_method_separate,
    )
    val weightLabel = stringResource(
        if (run.recipe.weightMode == DistillFurnaceWeightMode.PER_BLOCK) R.string.distill_furnace_weight_per_block
        else R.string.distill_furnace_weight_overall,
    )

    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.surfaceContainerLow,
        border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_furnace_run_snapshot_header, run.recipe.items.size),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "$methodLabel · $weightLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
            if (expanded) {
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
                Column(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    val targetMap = remember(run.recipe.targets) { run.recipe.targets.associateBy { it.id } }
                    val previewByTarget = remember(run.preview) { run.preview.associateBy { it.targetId } }
                    run.recipe.items.forEach { item ->
                        val itemTitle = resolveFurnaceItemTitle(item, context)
                        val kindText = furnaceItemKindLabel(item.kind)
                        val shareSummary = if (run.recipe.weightMode == DistillFurnaceWeightMode.OVERALL) {
                            val firstPct = run.preview.asSequence()
                                .flatMap { it.shares.asSequence() }
                                .firstOrNull { it.itemId == item.id }
                                ?.percent
                            val pctStr = firstPct?.let { " ($it%)" }.orEmpty()
                            "${item.overallWeight}$pctStr"
                        } else {
                            item.parts.mapNotNull { it.targetId }.distinct().joinToString(" / ") { tId ->
                                val tTitle = targetMap[tId]?.let { resolveFurnaceTargetLabel(it, context) }.orEmpty()
                                val w = item.blockWeights[tId] ?: 1
                                val pct = previewByTarget[tId]?.shares?.firstOrNull { it.itemId == item.id }?.percent
                                val pctStr = pct?.let { " $it%" }.orEmpty()
                                "$tTitle $w$pctStr"
                            }.ifBlank { "${item.blockWeights[""] ?: 1}" }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "$itemTitle ($kindText)",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = shareSummary,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (run.recipe.requirement.isNotBlank()) {
                        Text(
                            text = "${stringResource(R.string.distill_furnace_requirement_label)}：${run.recipe.requirement}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    run.recipe.model?.modelName?.takeIf { it.isNotBlank() }?.let { modelName ->
                        Text(
                            text = "${stringResource(R.string.distill_furnace_model_label)}：$modelName",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunGroupCard(
    run: DistillFurnaceRun,
    group: DistillFurnaceGroup,
    isTogether: Boolean,
    streamingText: String,
    styleDetail: DistillStyleDetail?,
    styleBlocksById: Map<String, DistillBlock>,
    lockedTargetIds: List<String>,
    showOriginalMap: Map<String, Boolean>,
    busy: Boolean,
    onResolveConflict: (targetId: String, keepLockId: String?, keepAll: Boolean) -> Unit,
    onRetryClicked: (streamOverride: Boolean?) -> Unit,
    onToggleLockTarget: (String) -> Unit,
    onToggleOriginal: (String) -> Unit,
    onOpenApplyEdit: (DistillFurnaceOutput, String) -> Unit,
    onOpenManualEdit: (DistillStyleDetail, String, String, String) -> Unit,
    onOpenBlockAiAdjust: (DistillStyleDetail, String) -> Unit,
    onLockAndRebrew: (String) -> Unit,
    onCopyText: (String) -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val targetMap = remember(run.recipe.targets) { run.recipe.targets.associateBy { it.id } }

    val groupTitle = remember(group, targetMap, isTogether, context) {
        if (isTogether && group.targetIds.size > 1) {
            context.getString(R.string.distill_furnace_run_together_group)
        } else {
            group.targetIds.firstOrNull()?.let { targetMap[it] }?.let { resolveFurnaceTargetLabel(it, context) }
                ?: group.outputs.firstOrNull()?.title
                ?: context.getString(R.string.distill_furnace_run_together_group)
        }
    }
    val canRetryGroup = group.status == DistillFurnaceGroupStatus.FAILED ||
        group.status == DistillFurnaceGroupStatus.STOPPED ||
        group.status == DistillFurnaceGroupStatus.PARTIAL ||
        group.status == DistillFurnaceGroupStatus.UNCONFIRMED

    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.surfaceContainerLow,
        border = BorderStroke(0.6.dp, colors.outlineVariant.copy(alpha = 0.65f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("furnace_group_${group.id}"),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // A finished single-block group would only repeat the block title below
                if (group.targetIds.size > 1 || group.outputs.size != 1 || group.status != DistillFurnaceGroupStatus.DONE) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (group.status.isActive) {
                            CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.8.dp)
                        }
                        Text(
                            text = groupTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (group.attempt > 1) {
                            CompactInlineTag(
                                text = stringResource(R.string.distill_furnace_run_attempt, group.attempt),
                                containerColor = colors.surfaceContainerHighest,
                                contentColor = colors.onSurfaceVariant,
                            )
                        }
                        CompactInlineTag(
                            text = groupStatusLabel(group.status),
                            containerColor = when (group.status) {
                                DistillFurnaceGroupStatus.FAILED,
                                DistillFurnaceGroupStatus.UNCONFIRMED,
                                DistillFurnaceGroupStatus.CONFLICT,
                                -> colors.errorContainer
                                DistillFurnaceGroupStatus.PARTIAL -> colors.tertiaryContainer
                                DistillFurnaceGroupStatus.DONE -> colors.primaryContainer.copy(alpha = 0.7f)
                                else -> colors.secondaryContainer
                            },
                            contentColor = when (group.status) {
                                DistillFurnaceGroupStatus.FAILED,
                                DistillFurnaceGroupStatus.UNCONFIRMED,
                                DistillFurnaceGroupStatus.CONFLICT,
                                -> colors.onErrorContainer
                                DistillFurnaceGroupStatus.PARTIAL -> colors.onTertiaryContainer
                                DistillFurnaceGroupStatus.DONE -> colors.onPrimaryContainer
                                else -> colors.onSecondaryContainer
                            },
                        )
                    }
                }

                // AGY delivery receipt warning when non-full
                if (group.receipt != DistillReceiptStatus.NOT_APPLICABLE &&
                    group.receipt != DistillReceiptStatus.VERIFIED_FULL
                ) {
                    val receiptRes = when (group.receipt) {
                        DistillReceiptStatus.PARTIAL -> R.string.distill_job_receipt_partial_plain
                        DistillReceiptStatus.ZERO -> R.string.distill_job_receipt_zero_plain
                        else -> R.string.distill_receipt_unverified
                    }
                    Text(
                        text = stringResource(receiptRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.error,
                    )
                }

                // Whole-block lock conflict inline resolution (no model request)
                if (group.status == DistillFurnaceGroupStatus.CONFLICT) {
                    group.targetIds.forEach { tId ->
                        val target = targetMap[tId]
                        if (target != null) {
                            FurnaceWholeLockConflictCard(
                                target = target,
                                recipe = run.recipe,
                                action = DistillFurnaceAction.CONFLICT,
                                onChoose = { keepId, keepAll -> onResolveConflict(tId, keepId, keepAll) },
                            )
                        }
                    }
                }

                // Error details + retry controls
                if (group.errorCode != null || canRetryGroup) {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        group.errorCode?.let { err ->
                            val httpSuffix = group.errorHttpStatus?.let { " (HTTP $it)" }.orEmpty()
                            Text(
                                text = stringResource(distillJobErrorLabelRes(err)) + httpSuffix,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.error,
                            )
                        }
                        if (canRetryGroup && isTogether) {
                            Text(
                                text = stringResource(R.string.distill_furnace_retry_together_note),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        if (canRetryGroup) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { onRetryClicked(null) },
                                    enabled = !busy && !run.summary.status.isActive,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                                    modifier = Modifier.testTag("furnace_retry_${group.id}"),
                                ) {
                                    Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = stringResource(
                                            if (isTogether) R.string.distill_furnace_retry_together
                                            else R.string.distill_furnace_retry_group,
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                                if (group.canRetryNonStream) {
                                    OutlinedButton(
                                        onClick = { onRetryClicked(false) },
                                        enabled = !busy && !run.summary.status.isActive,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.distill_furnace_retry_non_stream),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Live streaming text while running
                if (group.status.isActive && streamingText.isNotBlank()) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = colors.surface,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        SelectionContainer {
                            Text(
                                text = streamingText,
                                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
                                modifier = Modifier.padding(8.dp),
                            )
                        }
                    }
                }

                // Per-block outputs
                group.outputs.forEachIndexed { idx, output ->
                    if (idx > 0) {
                        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                    }
                    val currentBlock = styleBlocksById[output.blockId]
                    val currentText = if (!run.summary.styleDeleted && currentBlock != null && currentBlock.content.isNotBlank()) {
                        currentBlock.content
                    } else {
                        output.text
                    }
                    val isEdited = output.applied && !run.summary.styleDeleted &&
                        currentBlock != null && currentBlock.content != output.text

                    RunOutputBlockSection(
                        output = output,
                        displayedText = currentText,
                        isManuallyEdited = isEdited,
                        styleDeleted = run.summary.styleDeleted,
                        runActive = run.summary.status.isActive,
                        lockedForRebrew = output.targetId in lockedTargetIds,
                        showOriginal = showOriginalMap[output.targetId] == true,
                        canManualEdit = styleDetail != null && !run.summary.styleDeleted && currentBlock != null,
                        busy = busy,
                        onToggleLock = { onToggleLockTarget(output.targetId) },
                        onToggleOriginal = { onToggleOriginal(output.targetId) },
                        onEditAndApply = { onOpenApplyEdit(output, currentBlock?.content.orEmpty()) },
                        onManualEdit = {
                            if (styleDetail != null && currentBlock != null) {
                                onOpenManualEdit(styleDetail, currentBlock.id, output.title, currentBlock.content)
                            }
                        },
                        onAiAdjust = {
                            if (styleDetail != null && currentBlock != null) {
                                onOpenBlockAiAdjust(styleDetail, currentBlock.id)
                            }
                        },
                        onLockAndRebrew = { onLockAndRebrew(output.targetId) },
                        onCopyText = onCopyText,
                    )
                }

                // Unassigned or partial raw text (copyable)
                if (group.unassignedText.isNotBlank()) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = colors.surface,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_furnace_raw_output_label),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    onClick = { onCopyText(group.unassignedText) },
                                    modifier = Modifier.size(24.dp),
                                ) {
                                    Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(14.dp))
                                }
                            }
                            SelectionContainer {
                                Text(
                                    text = group.unassignedText,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunOutputBlockSection(
    output: DistillFurnaceOutput,
    displayedText: String,
    isManuallyEdited: Boolean,
    styleDeleted: Boolean,
    runActive: Boolean,
    lockedForRebrew: Boolean,
    showOriginal: Boolean,
    canManualEdit: Boolean,
    busy: Boolean,
    onToggleLock: () -> Unit,
    onToggleOriginal: () -> Unit,
    onEditAndApply: () -> Unit,
    onManualEdit: () -> Unit,
    onAiAdjust: () -> Unit,
    onLockAndRebrew: () -> Unit,
    onCopyText: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val hasBlockingIssues = output.issues.any { it.problem != DistillFurnaceLockProblem.MOVED }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("furnace_output_${output.targetId}"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Block title + source + status + lock toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = output.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            CompactInlineTag(
                text = outputSourceLabel(output.source),
                containerColor = colors.secondaryContainer.copy(alpha = 0.7f),
                contentColor = colors.onSecondaryContainer,
            )
            CompactInlineTag(
                text = stringResource(
                    when {
                        !output.applied && hasBlockingIssues -> R.string.distill_furnace_output_lock_mismatch
                        !output.applied -> R.string.distill_furnace_output_unapplied
                        isManuallyEdited -> R.string.distill_furnace_output_edited
                        else -> R.string.distill_furnace_output_applied
                    },
                ),
                containerColor = when {
                    !output.applied && hasBlockingIssues -> colors.errorContainer
                    !output.applied -> colors.tertiaryContainer
                    isManuallyEdited -> colors.primaryContainer
                    else -> colors.surfaceContainerHighest
                },
                contentColor = when {
                    !output.applied && hasBlockingIssues -> colors.onErrorContainer
                    !output.applied -> colors.onTertiaryContainer
                    isManuallyEdited -> colors.onPrimaryContainer
                    else -> colors.onSurfaceVariant
                },
            )
            IconButton(
                onClick = onToggleLock,
                modifier = Modifier
                    .size(28.dp)
                    .testTag("furnace_output_lock_${output.targetId}"),
            ) {
                Icon(
                    imageVector = if (lockedForRebrew) HugeIcons.Lock else HugeIcons.LockOpen,
                    contentDescription = stringResource(
                        if (lockedForRebrew) R.string.distill_furnace_locked_for_rebrew
                        else R.string.distill_furnace_lock_for_rebrew,
                    ),
                    tint = if (lockedForRebrew) colors.primary else colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        // Lock mismatch issues: show marker + exact locked text + copy button
        if (output.issues.isNotEmpty()) {
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = if (hasBlockingIssues) colors.errorContainer.copy(alpha = 0.55f)
                else colors.tertiaryContainer.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    output.issues.forEach { issue ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Alert02,
                                contentDescription = null,
                                tint = if (issue.problem == DistillFurnaceLockProblem.MOVED) colors.tertiary else colors.error,
                                modifier = Modifier.padding(top = 2.dp).size(14.dp),
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "${lockProblemLabel(issue.problem)} · ${issue.marker}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (hasBlockingIssues) colors.onErrorContainer else colors.onTertiaryContainer,
                                )
                                if (issue.text.isNotBlank()) {
                                    SelectionContainer {
                                        Text(
                                            text = issue.text,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurface,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(MaterialTheme.shapes.extraSmall)
                                                .background(colors.surface.copy(alpha = 0.85f))
                                                .padding(horizontal = 6.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                            if (issue.text.isNotBlank()) {
                                TextButton(
                                    onClick = { onCopyText(issue.text) },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(26.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_furnace_copy_locked_text),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }
                    }
                    if (!output.applied && !styleDeleted) {
                        Button(
                            onClick = onEditAndApply,
                            enabled = !busy && !runActive,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                            modifier = Modifier.testTag("furnace_apply_${output.targetId}"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_furnace_edit_and_apply),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
        } else if (!output.applied && !styleDeleted) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                FilledTonalButton(
                    onClick = onEditAndApply,
                    enabled = !busy && !runActive,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_furnace_edit_and_apply),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }

        // Main output prose
        if (displayedText.isNotBlank()) {
            SelectionContainer {
                Text(
                    text = displayedText,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 22.sp),
                )
            }
        }

        // Compare original run output when user has manually edited this block
        if (isManuallyEdited && showOriginal) {
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = colors.surface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_furnace_view_original_output),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                    SelectionContainer {
                        Text(
                            text = output.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // Compact per-block actions
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (canManualEdit && !runActive) {
                TextButton(
                    onClick = onManualEdit,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 0.dp),
                    modifier = Modifier.height(28.dp),
                ) {
                    Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(stringResource(R.string.distill_furnace_manual_edit), style = MaterialTheme.typography.labelSmall)
                }
                TextButton(
                    onClick = onAiAdjust,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 0.dp),
                    modifier = Modifier.height(28.dp),
                ) {
                    Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(stringResource(R.string.distill_furnace_ai_adjust), style = MaterialTheme.typography.labelSmall)
                }
            }
            if (!runActive && displayedText.isNotBlank()) {
                TextButton(
                    onClick = onLockAndRebrew,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 0.dp),
                    modifier = Modifier.height(28.dp),
                ) {
                    Icon(HugeIcons.Lock, null, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(stringResource(R.string.distill_furnace_lock_and_rebrew), style = MaterialTheme.typography.labelSmall)
                }
            }
            if (isManuallyEdited) {
                TextButton(
                    onClick = onToggleOriginal,
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 0.dp),
                    modifier = Modifier.height(28.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (showOriginal) R.string.distill_furnace_hide_original_output
                            else R.string.distill_furnace_view_original_output,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            if (displayedText.isNotBlank()) {
                IconButton(
                    onClick = { onCopyText(displayedText) },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(14.dp))
                }
            }
        }
    }
}

@Composable
private fun RunMenuItem(@StringRes label: Int, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { Icon(icon, null, modifier = Modifier.size(16.dp)) },
        enabled = enabled,
        onClick = onClick,
    )
}

@Composable
private fun RunBottomActionBar(
    run: DistillFurnaceRun,
    activeRunStyle: DistillStyleDetail?,
    lockedCount: Int,
    busy: Boolean,
    onTryWrite: () -> Unit,
    onFileToLibrary: () -> Unit,
    onOpenFiledStyle: () -> Unit,
    onMergeAssistant: () -> Unit,
    onRebrewSame: () -> Unit,
    onLoadToEdit: () -> Unit,
    onAiAdjustFull: () -> Unit,
    onDiscardRun: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isActive = run.summary.status.isActive
    val styleDeleted = run.summary.styleDeleted
    var moreExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .composerSurface()
            .navigationBarsPadding(),
    ) {
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (lockedCount > 0) {
                    OutlinedButton(
                        onClick = onRebrewSame,
                        enabled = !busy && !isActive,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.fillMaxWidth().testTag("furnace_rebrew_same"),
                    ) {
                        Icon(HugeIcons.Fire, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.distill_furnace_rebrew_with_locks, lockedCount),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }

                // Everything else lives in the overflow menu so the reading area stays tall
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!styleDeleted) {
                        OutlinedButton(
                            onClick = onTryWrite,
                            enabled = !busy && !isActive,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("furnace_run_trial"),
                        ) {
                            Icon(HugeIcons.QuillWrite01, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.distill_furnace_try_write),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }
                    }

                    if (!run.summary.filed) {
                        Button(
                            onClick = onFileToLibrary,
                            enabled = !busy && !isActive && !styleDeleted,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f).testTag("furnace_run_file"),
                        ) {
                            Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = stringResource(R.string.distill_furnace_file_to_library),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else if (!styleDeleted) {
                        Button(
                            onClick = onOpenFiledStyle,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f).testTag("furnace_run_open_filed"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_furnace_filed_open),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }

                    Box {
                        IconButton(
                            onClick = { moreExpanded = true },
                            modifier = Modifier.size(34.dp).testTag("furnace_run_more"),
                        ) {
                            Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options), modifier = Modifier.size(18.dp))
                        }
                        DropdownMenu(
                            expanded = moreExpanded,
                            onDismissRequest = { moreExpanded = false },
                        ) {
                            RunMenuItem(R.string.distill_furnace_rebrew_same, HugeIcons.Fire, !busy && !isActive) {
                                moreExpanded = false
                                onRebrewSame()
                            }
                            RunMenuItem(R.string.distill_furnace_load_to_edit, HugeIcons.PencilEdit01, !busy && !isActive) {
                                moreExpanded = false
                                onLoadToEdit()
                            }
                            if (!styleDeleted) {
                                if (activeRunStyle != null) {
                                    RunMenuItem(R.string.distill_furnace_ai_adjust, HugeIcons.Sparkles, !busy && !isActive) {
                                        moreExpanded = false
                                        onAiAdjustFull()
                                    }
                                }
                                RunMenuItem(R.string.distill_furnace_merge_assistant, HugeIcons.Link01, !busy && !isActive) {
                                    moreExpanded = false
                                    onMergeAssistant()
                                }
                            }
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(R.string.distill_furnace_discard_run),
                                        color = colors.error,
                                    )
                                },
                                leadingIcon = {
                                    Icon(HugeIcons.Delete01, null, tint = colors.error, modifier = Modifier.size(16.dp))
                                },
                                enabled = !busy && !isActive,
                                onClick = {
                                    moreExpanded = false
                                    onDiscardRun()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApplyOutputEditDialog(
    output: DistillFurnaceOutput,
    busy: Boolean,
    onCopyText: (String) -> Unit,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(output.targetId, output.text) { mutableStateOf(output.text) }
    val issuesWithText = remember(output.issues) { output.issues.filter { it.text.isNotBlank() } }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.distill_furnace_apply_title, output.title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (issuesWithText.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        issuesWithText.forEach { issue ->
                            OutlinedButton(
                                onClick = {
                                    draft = if (draft.contains(issue.marker)) {
                                        draft.replace(issue.marker, issue.text)
                                    } else {
                                        if (draft.isBlank()) issue.text else "$draft\n${issue.text}"
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = "${stringResource(R.string.distill_furnace_insert_locked)} (${issue.marker})",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            TextButton(
                                onClick = { onCopyText(issue.text) },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            ) {
                                Text(stringResource(R.string.distill_furnace_copy_locked_text), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    minLines = 5,
                    maxLines = 14,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("furnace_apply_text_input"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(draft) },
                enabled = !busy && draft.isNotBlank(),
            ) {
                Text(stringResource(R.string.distill_furnace_apply_btn))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(stringResource(R.string.distill_cancel))
            }
        },
    )
}

@Composable
private fun ManualEditBlockDialog(
    title: String,
    initialText: String,
    busy: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(initialText) { mutableStateOf(initialText) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.distill_furnace_edit_block_title, title)) },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                minLines = 6,
                maxLines = 16,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("furnace_manual_edit_input"),
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(draft) },
                enabled = !busy && draft != initialText,
            ) {
                Text(stringResource(R.string.distill_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(stringResource(R.string.distill_cancel))
            }
        },
    )
}

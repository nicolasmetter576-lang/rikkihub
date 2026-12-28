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
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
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
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillFurnaceAction
import me.rerere.rikkihub.data.distill.DistillFurnaceGroup
import me.rerere.rikkihub.data.distill.DistillFurnaceGroupStatus
import me.rerere.rikkihub.data.distill.DistillFurnaceLockProblem
import me.rerere.rikkihub.data.distill.DistillFurnaceMethod
import me.rerere.rikkihub.data.distill.DistillFurnaceOutput
import me.rerere.rikkihub.data.distill.DistillFurnaceRun
import me.rerere.rikkihub.data.distill.DistillFurnaceRunStatus
import me.rerere.rikkihub.data.distill.DistillFurnaceRunSummary
import me.rerere.rikkihub.data.distill.DistillFurnaceWeightMode
import me.rerere.rikkihub.data.distill.DistillReceiptStatus
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.composerSurface

internal data class PendingRetryConfirm(
    val runId: String,
    val groupId: String,
    val isUnconfirmed: Boolean,
    val isTogether: Boolean,
    val streamOverride: Boolean?,
)

internal data class PendingApplyOutputEdit(
    val runId: String,
    val output: DistillFurnaceOutput,
    val expectedCurrent: String,
)

internal data class PendingManualBlockEdit(
    val styleDetail: DistillStyleDetail,
    val blockId: String,
    val title: String,
    val initialText: String,
)

internal data class PendingFileDialog(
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
    lockedTargetIds: Map<String, String>,
    busy: Boolean,
    listState: LazyListState,
    onScrollChanged: (Int, Int) -> Unit,
    onSelectRun: (String) -> Unit,
    onStopRun: (String) -> Unit,
    onRetryGroup: (runId: String, groupIds: List<String>, confirmResend: Boolean, streamOverride: Boolean?) -> Unit,
    onResolveConflict: (runId: String, targetId: String, keepLockId: String?, keepAll: Boolean) -> Unit,
    onToggleLockOutput: (runId: String, targetId: String, existingLockId: String?) -> Unit,
    onRequestRetryConfirm: (PendingRetryConfirm) -> Unit,
    onRequestApplyEdit: (PendingApplyOutputEdit) -> Unit,
    onRequestManualEdit: (PendingManualBlockEdit) -> Unit,
    onOpenAiAdjust: (styleDetail: DistillStyleDetail, scopeMode: DistillCandidateScopeMode, blockIds: List<String>) -> Unit,
    onOpenCandidates: (candidateId: String?) -> Unit,
    onStopAdjustment: (String) -> Unit,
    onRetryAdjustment: (String, Boolean) -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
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
    val showOriginalMap = remember(runId) { mutableStateMapOf<String, Boolean>() }
    var snapshotExpanded by remember(runId) { mutableStateOf(false) }
    var dismissedAdjustWorkId by remember(runId) { mutableStateOf<String?>(null) }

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

    Column(modifier = modifier.fillMaxSize()) {
        // Horizontal run switcher
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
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
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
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
                RunFrozenMaterialsSection(
                    run = run,
                    expanded = snapshotExpanded,
                    onToggle = { snapshotExpanded = !snapshotExpanded },
                )
            }

            // Each group and its outputs (frameless with hairline dividers)
            items(run.groups, key = { "${run.summary.runId}_${it.id}" }) { group ->
                val isTogether = run.recipe.method == DistillFurnaceMethod.TOGETHER
                RunGroupSection(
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
                            onRequestRetryConfirm(
                                PendingRetryConfirm(
                                    runId = run.summary.runId,
                                    groupId = group.id,
                                    isUnconfirmed = true,
                                    isTogether = isTogether,
                                    streamOverride = streamOverride,
                                ),
                            )
                        } else {
                            onRetryGroup(run.summary.runId, listOf(group.id), false, streamOverride)
                        }
                    },
                    onToggleLockTarget = { targetId ->
                        onToggleLockOutput(run.summary.runId, targetId, lockedTargetIds[targetId])
                    },
                    onToggleOriginal = { targetId ->
                        showOriginalMap[targetId] = !(showOriginalMap[targetId] ?: false)
                    },
                    onOpenApplyEdit = { output, expected ->
                        onRequestApplyEdit(
                            PendingApplyOutputEdit(
                                runId = run.summary.runId,
                                output = output,
                                expectedCurrent = expected,
                            ),
                        )
                    },
                    onOpenManualEdit = { detail, blockId, title, currentText ->
                        onRequestManualEdit(
                            PendingManualBlockEdit(
                                styleDetail = detail,
                                blockId = blockId,
                                title = title,
                                initialText = currentText,
                            ),
                        )
                    },
                    onOpenBlockAiAdjust = { detail, blockId ->
                        onOpenAiAdjust(detail, DistillCandidateScopeMode.BLOCK, listOf(blockId))
                    },
                    onCopyText = onCopyText,
                )
            }
        }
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

@StringRes
internal fun furnaceErrorAdviceRes(
    errorCode: String?,
    isUnconfirmed: Boolean = false,
): Int = when {
    isUnconfirmed || errorCode in setOf(
        DistillErrorCodes.UNCONFIRMED_RESULT,
        DistillErrorCodes.BATCH_UNCONFIRMED,
        DistillErrorCodes.PROCESS_INTERRUPTED,
        DistillErrorCodes.RESTORE_GENERATION_CHANGED,
        "unconfirmed_result",
    ) -> R.string.distill_furnace_err_advice_unconfirmed
    errorCode in setOf(
        DistillErrorCodes.NETWORK_ERROR,
        DistillErrorCodes.NETWORK_TIMEOUT,
    ) -> R.string.distill_furnace_err_advice_network
    errorCode in setOf(
        DistillErrorCodes.AUTH_FAILED,
        DistillErrorCodes.PROVIDER_DISABLED,
        DistillErrorCodes.MODEL_UNAVAILABLE,
        DistillErrorCodes.NO_MODEL,
        DistillErrorCodes.CLI_AUTH_REQUIRED,
        DistillErrorCodes.CLI_ENV_UNBOUND,
    ) -> R.string.distill_furnace_err_advice_auth
    errorCode in setOf(
        DistillErrorCodes.RATE_LIMITED,
        DistillErrorCodes.SPEND_LIMIT_REACHED,
    ) -> R.string.distill_furnace_err_advice_rate_limit
    errorCode in setOf(
        DistillErrorCodes.OUTPUT_INCOMPLETE,
        DistillErrorCodes.OUTPUT_TRUNCATED,
        DistillErrorCodes.EMPTY_OUTPUT,
        DistillErrorCodes.STREAM_INCOMPATIBLE,
        DistillErrorCodes.CONTENT_FILTERED,
    ) -> R.string.distill_furnace_err_advice_incomplete
    else -> R.string.distill_furnace_err_advice_generic
}

@Composable
internal fun FurnaceErrorDetailBanner(
    errorCode: String?,
    httpStatus: Int? = null,
    isUnconfirmed: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember(errorCode, httpStatus, isUnconfirmed) { mutableStateOf(false) }
    val headline = if (errorCode != null) {
        stringResource(distillJobErrorLabelRes(errorCode))
    } else if (isUnconfirmed) {
        stringResource(R.string.distill_furnace_run_status_unconfirmed)
    } else {
        stringResource(R.string.distill_furnace_err_generic)
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Alert02,
                contentDescription = null,
                tint = colors.error,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = headline,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = colors.error,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { expanded = !expanded },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier.height(26.dp),
            ) {
                Text(
                    text = stringResource(
                        if (expanded) R.string.distill_furnace_err_hide_detail
                        else R.string.distill_furnace_err_what_to_do,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 21.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = stringResource(furnaceErrorAdviceRes(errorCode, isUnconfirmed)),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                if (httpStatus != null) {
                    Text(
                        text = stringResource(R.string.distill_furnace_err_http_hint, httpStatus),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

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
            isWarning -> colors.errorContainer.copy(alpha = 0.45f)
            isActive -> colors.primaryContainer.copy(alpha = 0.45f)
            else -> colors.surfaceContainerLow
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isActive) {
                    CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                }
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
                    modifier = Modifier.weight(1f),
                )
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
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
            if (run.summary.errorCode != null) {
                FurnaceErrorDetailBanner(
                    errorCode = run.summary.errorCode,
                    isUnconfirmed = run.summary.status == DistillFurnaceRunStatus.NEEDS_VERIFICATION,
                )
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
private fun RunFrozenMaterialsSection(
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

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_furnace_run_snapshot_header, run.recipe.items.size),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "$methodLabel · $weightLabel",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier.padding(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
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
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (run.recipe.requirement.isNotBlank()) {
                    Text(
                        text = "${stringResource(R.string.distill_furnace_requirement_label)}：${run.recipe.requirement}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                run.recipe.model?.modelName?.takeIf { it.isNotBlank() }?.let { modelName ->
                    Text(
                        text = "${stringResource(R.string.distill_furnace_model_label)}：$modelName",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunGroupSection(
    run: DistillFurnaceRun,
    group: DistillFurnaceGroup,
    isTogether: Boolean,
    streamingText: String,
    styleDetail: DistillStyleDetail?,
    styleBlocksById: Map<String, DistillBlock>,
    lockedTargetIds: Map<String, String>,
    showOriginalMap: Map<String, Boolean>,
    busy: Boolean,
    onResolveConflict: (targetId: String, keepLockId: String?, keepAll: Boolean) -> Unit,
    onRetryClicked: (streamOverride: Boolean?) -> Unit,
    onToggleLockTarget: (String) -> Unit,
    onToggleOriginal: (String) -> Unit,
    onOpenApplyEdit: (DistillFurnaceOutput, String) -> Unit,
    onOpenManualEdit: (DistillStyleDetail, String, String, String) -> Unit,
    onOpenBlockAiAdjust: (DistillStyleDetail, String) -> Unit,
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

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("furnace_group_${group.id}"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // A finished single-block group would only repeat the block title below
            if (group.targetIds.size > 1 || group.outputs.size != 1 || group.status != DistillFurnaceGroupStatus.DONE) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (group.status.isActive) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.8.dp)
                    }
                    Text(
                        text = groupTitle,
                        style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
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
                    style = MaterialTheme.typography.bodySmall,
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
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (group.errorCode != null || group.status == DistillFurnaceGroupStatus.UNCONFIRMED) {
                        FurnaceErrorDetailBanner(
                            errorCode = group.errorCode,
                            httpStatus = group.errorHttpStatus,
                            isUnconfirmed = group.status == DistillFurnaceGroupStatus.UNCONFIRMED,
                        )
                    }
                    if (canRetryGroup && isTogether) {
                        Text(
                            text = stringResource(R.string.distill_furnace_retry_together_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    if (canRetryGroup) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                SelectionContainer {
                    Text(
                        text = streamingText,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 23.sp),
                        color = colors.onSurface,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    )
                }
            }

            // Per-block outputs
            group.outputs.forEachIndexed { idx, output ->
                if (idx > 0) {
                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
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
                    onCopyText = onCopyText,
                )
            }

            // Unassigned or partial raw text (copyable)
            if (group.unassignedText.isNotBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.extraSmall)
                        .background(colors.surfaceContainerLow)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_furnace_raw_output_label),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = { onCopyText(group.unassignedText) },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(15.dp))
                        }
                    }
                    SelectionContainer {
                        Text(
                            text = group.unassignedText,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 23.sp),
                        )
                    }
                }
            }

            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.45f))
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
    onCopyText: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val hasBlockingIssues = output.issues.any { it.problem != DistillFurnaceLockProblem.MOVED }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("furnace_output_${output.targetId}"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Block title + source + status
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = output.title,
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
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
            if (!output.applied || isManuallyEdited) {
                CompactInlineTag(
                    text = stringResource(
                        when {
                            !output.applied && hasBlockingIssues -> R.string.distill_furnace_output_lock_mismatch
                            !output.applied -> R.string.distill_furnace_output_unapplied
                            else -> R.string.distill_furnace_output_edited
                        },
                    ),
                    containerColor = when {
                        !output.applied && hasBlockingIssues -> colors.errorContainer
                        !output.applied -> colors.tertiaryContainer
                        else -> colors.primaryContainer
                    },
                    contentColor = when {
                        !output.applied && hasBlockingIssues -> colors.onErrorContainer
                        !output.applied -> colors.onTertiaryContainer
                        else -> colors.onPrimaryContainer
                    },
                )
            }
        }

        // Lock mismatch issues: show marker + exact locked text + copy button
        if (output.issues.isNotEmpty()) {
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = if (hasBlockingIssues) colors.errorContainer.copy(alpha = 0.5f)
                else colors.tertiaryContainer.copy(alpha = 0.5f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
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
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }
                    if (!output.applied && !styleDeleted) {
                        FilledTonalButton(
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

        // Main output prose rendered via MarkdownBlock at 14.5sp / 23sp
        if (displayedText.isNotBlank()) {
            SelectionContainer {
                MarkdownBlock(
                    content = displayedText,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 23.sp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // Compare original run output when user has manually edited this block
        if (isManuallyEdited && showOriginal) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(colors.surfaceContainerLow)
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_furnace_view_original_output),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                SelectionContainer {
                    Text(
                        text = output.text,
                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }

        // Compact per-block actions
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!runActive && displayedText.isNotBlank()) {
                Surface(
                    onClick = { if (!busy) onToggleLock() },
                    shape = MaterialTheme.shapes.small,
                    color = if (lockedForRebrew) colors.primaryContainer else colors.surfaceContainerLow,
                    contentColor = if (lockedForRebrew) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    border = BorderStroke(
                        width = 0.65.dp,
                        color = if (lockedForRebrew) colors.primary.copy(alpha = 0.55f)
                        else colors.outlineVariant.copy(alpha = 0.6f),
                    ),
                    modifier = Modifier
                        .height(30.dp)
                        .testTag("furnace_output_lock_${output.targetId}"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = if (lockedForRebrew) HugeIcons.Lock else HugeIcons.LockOpen,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = stringResource(
                                if (lockedForRebrew) R.string.distill_furnace_locked_for_rebrew
                                else R.string.distill_furnace_lock_for_rebrew,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (lockedForRebrew) FontWeight.SemiBold else FontWeight.Medium,
                        )
                    }
                }
            }
            if (canManualEdit && !runActive) {
                TextButton(
                    onClick = onManualEdit,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp),
                ) {
                    Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(stringResource(R.string.distill_furnace_manual_edit), style = MaterialTheme.typography.labelMedium)
                }
                TextButton(
                    onClick = onAiAdjust,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp),
                ) {
                    Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(stringResource(R.string.distill_furnace_ai_adjust), style = MaterialTheme.typography.labelMedium)
                }
            }
            if (isManuallyEdited) {
                TextButton(
                    onClick = onToggleOriginal,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (showOriginal) R.string.distill_furnace_hide_original_output
                            else R.string.distill_furnace_view_original_output,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            if (displayedText.isNotBlank()) {
                IconButton(
                    onClick = { onCopyText(displayedText) },
                    modifier = Modifier.size(30.dp),
                ) {
                    Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(15.dp))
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
internal fun FurnaceRunBottomActionBar(
    run: DistillFurnaceRun,
    activeRunStyle: DistillStyleDetail?,
    lockedCount: Int,
    busy: Boolean,
    applyNavigationBarsPadding: Boolean = true,
    onTryWrite: () -> Unit,
    onFileToLibrary: () -> Unit,
    onOpenFiledStyle: () -> Unit,
    onMergeAssistant: () -> Unit,
    onRebrewSame: () -> Unit,
    onLoadToEdit: () -> Unit,
    onAiAdjustFull: () -> Unit,
    onDiscardRun: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val isActive = run.summary.status.isActive
    val styleDeleted = run.summary.styleDeleted
    var moreExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .composerSurface()
            .then(if (applyNavigationBarsPadding) Modifier.navigationBarsPadding() else Modifier),
    ) {
        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (lockedCount > 0) {
                    FilledTonalButton(
                        onClick = onRebrewSame,
                        enabled = !busy && !isActive,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.fillMaxWidth().height(38.dp).testTag("furnace_rebrew_same"),
                    ) {
                        Icon(HugeIcons.Fire, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(5.dp))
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
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!styleDeleted) {
                        OutlinedButton(
                            onClick = onTryWrite,
                            enabled = !busy && !isActive,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.height(40.dp).testTag("furnace_run_trial"),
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
                            modifier = Modifier.weight(1f).height(40.dp).testTag("furnace_run_file"),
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
                            modifier = Modifier.weight(1f).height(40.dp).testTag("furnace_run_open_filed"),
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
                            modifier = Modifier.size(36.dp).testTag("furnace_run_more"),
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

@Composable
internal fun FurnaceRetryConfirmSheet(
    req: PendingRetryConfirm,
    onConfirm: () -> Unit,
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
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_furnace_retry_unconfirmed_title),
                style = MaterialTheme.typography.compactSheetTitle,
            )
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(onClick = onConfirm) {
                    Text(stringResource(R.string.distill_furnace_retry_confirm_btn))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FurnaceApplyOutputEditSheet(
    draftKey: String,
    output: DistillFurnaceOutput,
    busy: Boolean,
    onCopyText: (String) -> Unit,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val editDraft = rememberSheetTextDraft(draftKey, output.text)
    var draft by editDraft::value
    val issuesWithText = remember(output.issues) { output.issues.filter { it.text.isNotBlank() } }

    ModalBottomSheet(
        onDismissRequest = rememberGuardedSheetDismiss(sheetState, locked = busy, onDismiss = onDismiss),
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_furnace_apply_title, output.title),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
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
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                            TextButton(
                                onClick = { onCopyText(issue.text) },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_furnace_copy_locked_text),
                                    style = MaterialTheme.typography.labelMedium,
                                )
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(
                    onClick = {
                        editDraft.discard()
                        onDismiss()
                    },
                    enabled = !busy,
                ) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = { onConfirm(draft) },
                    enabled = !busy && draft.isNotBlank(),
                ) {
                    Text(stringResource(R.string.distill_furnace_apply_btn))
                }
            }
        }
    }
}

@Composable
internal fun FurnaceManualEditBlockSheet(
    draftKey: String,
    title: String,
    initialText: String,
    busy: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val editDraft = rememberSheetTextDraft(draftKey, initialText)
    var draft by editDraft::value

    ModalBottomSheet(
        onDismissRequest = rememberGuardedSheetDismiss(sheetState, locked = busy, onDismiss = onDismiss),
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_furnace_edit_block_title, title),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                minLines = 6,
                maxLines = 16,
                enabled = !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .testTag("furnace_manual_edit_input"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(
                    onClick = {
                        editDraft.discard()
                        onDismiss()
                    },
                    enabled = !busy,
                ) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = { onConfirm(draft) },
                    enabled = !busy && draft != initialText,
                ) {
                    Text(stringResource(R.string.distill_save))
                }
            }
        }
    }
}

@Composable
internal fun FurnaceFileRunSheet(
    req: PendingFileDialog,
    busy: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var styleName by remember(req) { mutableStateOf(req.suggestedName) }

    ModalBottomSheet(
        onDismissRequest = rememberGuardedSheetDismiss(sheetState, locked = busy, onDismiss = onDismiss),
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_furnace_file_dialog_title),
                style = MaterialTheme.typography.compactSheetTitle,
            )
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
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("furnace_file_name_input"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = onDismiss, enabled = !busy) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = {
                        val finalName = styleName.trim().ifBlank { req.suggestedName }
                        onConfirm(finalName)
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
            }
        }
    }
}

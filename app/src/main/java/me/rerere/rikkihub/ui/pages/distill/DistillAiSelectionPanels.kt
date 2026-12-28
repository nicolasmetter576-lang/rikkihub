package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillSelectionCandidateStatus
import me.rerere.rikkihub.data.distill.DistillSelectionExclusionOrigin
import me.rerere.rikkihub.data.distill.DistillSelectionHandoffItem
import me.rerere.rikkihub.data.distill.DistillSelectionReadVerification
import me.rerere.rikkihub.data.distill.DistillSelectionReuseReport
import me.rerere.rikkihub.data.distill.DistillSelectionService
import me.rerere.rikkihub.data.distill.DistillSelectionState
import me.rerere.rikkihub.data.distill.DistillSelectionStatus
import me.rerere.rikkihub.data.distill.DistillSelectionUnconfirmedStep
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle

@Composable
internal fun SelectionStatusChip(
    status: DistillSelectionStatus,
    modifier: Modifier = Modifier,
) {
    val (bg, fg) = when (status) {
        DistillSelectionStatus.RUNNING,
        DistillSelectionStatus.HANDING_OFF,
        -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer

        DistillSelectionStatus.AWAITING_REVIEW,
        DistillSelectionStatus.NEEDS_INPUT,
        DistillSelectionStatus.PAUSING,
        DistillSelectionStatus.PAUSED,
        DistillSelectionStatus.STOPPING,
        -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer

        DistillSelectionStatus.NEEDS_VERIFICATION,
        DistillSelectionStatus.FAILED,
        -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer

        DistillSelectionStatus.READY,
        DistillSelectionStatus.HANDED_OFF,
        -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer

        DistillSelectionStatus.STOPPED ->
            MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = bg,
        modifier = modifier,
    ) {
        Text(
            text = stringResource(distillSelectionStatusLabelRes(status)),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillAiSelectionOverviewPanel(
    state: DistillSelectionState,
    targetBlocks: List<DistillTemplateBlock>,
    settings: Settings,
    actionBusy: Boolean,
    showModelSwitcher: Boolean,
    onToggleModelSwitcher: (Boolean) -> Unit,
    selectorModelDraft: DistillModelSelection?,
    onSelectorModelDraftChange: (DistillModelSelection?) -> Unit,
    distillModelDraft: DistillModelSelection?,
    onDistillModelDraftChange: (DistillModelSelection?) -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onResume: () -> Unit,
    onApplyModelAndResume: () -> Unit,
    onRetryNonStream: () -> Unit,
    onRequestResendUnconfirmed: () -> Unit,
    onSkipUnconfirmed: () -> Unit,
    onProceedWithCurrent: () -> Unit,
    onStartExtractionReady: () -> Unit,
    onRetryHandoff: () -> Unit,
    onOpenDownstreamJob: (jobId: String, targetStyleId: String) -> Unit,
    onOpenReviewTab: () -> Unit,
    onOpenRefineQuery: () -> Unit,
    onCheckReuse: () -> Unit,
    onOpenProviders: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val sourceTitleById = remember(state.sources) {
        state.sources.associate { it.materialId to it.title }
    }
    val hasUsablePassages = remember(state.candidates, state.readRecords, state.finalRanges) {
        state.candidates.any { it.status == DistillSelectionCandidateStatus.APPROVED } ||
            state.readRecords.isNotEmpty() ||
            state.finalRanges.isNotEmpty()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AppSpacing.md, vertical = AppSpacing.sm)
            .testTag("distill_selection_overview_panel"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Live status & progress summary card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SelectionStatusChip(status = state.status)
                    Text(
                        text = stringResource(distillSelectionPhaseLabelRes(state.phase)),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.status.isActive) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                }

                // Progress bar for search batches
                val totalBatches = state.progress.totalSearchBatches
                val completedBatches = state.progress.completedSearchBatches
                if (state.status.isActive || totalBatches > 0) {
                    if (totalBatches > 0) {
                        val fraction = (completedBatches.toFloat() / totalBatches.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                        )
                    } else if (state.status.isActive) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                        )
                    }
                }

                Text(
                    text = stringResource(
                        R.string.distill_selection_progress_chapters,
                        state.progress.searchedChapters,
                        state.progress.totalChapters,
                        completedBatches,
                        totalBatches,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(
                        R.string.distill_selection_progress_counts,
                        state.progress.candidateCount,
                        state.progress.approvedCount,
                        state.progress.readPassageCount,
                        state.progress.excludedCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                val detailStats = buildList {
                    if (state.progress.pendingReviewCount > 0) {
                        add(stringResource(R.string.distill_selection_progress_pending, state.progress.pendingReviewCount))
                    }
                    if (state.progress.verifiedReadChars > 0) {
                        add(
                            stringResource(
                                R.string.distill_selection_banner_read_chars,
                                formatBookChars(context, state.progress.verifiedReadChars),
                            ),
                        )
                    }
                    if (state.progress.unverifiedReadChars > 0) {
                        add(
                            stringResource(
                                R.string.distill_selection_banner_unverified_chars,
                                formatBookChars(context, state.progress.unverifiedReadChars),
                            ),
                        )
                    }
                    if (state.progress.finalChars > 0) {
                        add(
                            stringResource(
                                R.string.distill_selection_progress_final_chars,
                                formatBookChars(context, state.progress.finalChars),
                            ),
                        )
                    }
                }
                if (detailStats.isNotEmpty()) {
                    Text(
                        text = detailStats.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (state.status == DistillSelectionStatus.PAUSING) {
                    Text(
                        text = stringResource(R.string.distill_selection_pausing_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else if (state.status == DistillSelectionStatus.STOPPING) {
                    Text(
                        text = stringResource(R.string.distill_selection_stopping_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                HorizontalDivider()

                // Models & active query summary
                Text(
                    text = stringResource(
                        R.string.distill_selection_preview_selector_to,
                        formatSelectionModelLabel(context, state.selectorModel),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(
                        R.string.distill_selection_preview_distill_to,
                        formatSelectionModelLabel(context, state.distillModel),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (state.generalQuery.isNotBlank()) {
                    Text(
                        text = "${stringResource(R.string.distill_selection_general_query_label)}: ${state.generalQuery}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // 2. Unconfirmed step card (explicit user decision: resend vs skip)
        val unconfirmed = state.unconfirmedStep
        if (state.status == DistillSelectionStatus.NEEDS_VERIFICATION && unconfirmed != null) {
            UnconfirmedStepCard(
                step = unconfirmed,
                actionBusy = actionBusy,
                onRequestResend = onRequestResendUnconfirmed,
                onSkip = onSkipUnconfirmed,
            )
        }

        // 3. Awaiting review callout
        if (state.status == DistillSelectionStatus.AWAITING_REVIEW) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(
                            R.string.distill_selection_review_banner_title,
                            state.progress.pendingReviewCount,
                        ),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Text(
                        text = stringResource(R.string.distill_selection_review_banner_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Button(
                        onClick = onOpenReviewTab,
                        modifier = Modifier.testTag("distill_selection_overview_go_review"),
                    ) {
                        Text(stringResource(R.string.distill_selection_banner_open_review))
                    }
                }
            }
        }

        // 4. Needs input callout
        if (state.status == DistillSelectionStatus.NEEDS_INPUT) {
            NeedsInputCalloutCard(
                state = state,
                targetBlocks = targetBlocks,
                actionBusy = actionBusy,
                onOpenRefineQuery = onOpenRefineQuery,
                onOpenReviewTab = onOpenReviewTab,
            )
        }

        // 5. Insufficient blocks notice (non-fatal)
        if (state.insufficientBlockIds.isNotEmpty() && state.status != DistillSelectionStatus.NEEDS_INPUT) {
            val names = state.insufficientBlockIds.joinToString("、") {
                resolveSelectionBlockName(context, it, targetBlocks)
            }
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.InformationCircle,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.distill_selection_insufficient_blocks, names),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // 6. Error card (for FAILED or READY handoff error)
        if (state.errorCode != null &&
            state.status != DistillSelectionStatus.NEEDS_VERIFICATION &&
            state.status != DistillSelectionStatus.NEEDS_INPUT
        ) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Alert02,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = distillSelectionErrorMessage(context, state.errorCode, state.errorHttpStatus),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (state.canRetryNonStream && !state.status.isActive) {
                        OutlinedButton(
                            onClick = onRetryNonStream,
                            enabled = !actionBusy,
                            modifier = Modifier.testTag("distill_selection_retry_non_stream"),
                        ) {
                            Text(stringResource(R.string.distill_selection_retry_non_stream))
                        }
                    }
                }
            }
        }

        // 7. Action controls (pause / stop / resume / proceed / refine / model replace / reuse)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (state.status == DistillSelectionStatus.RUNNING) {
                OutlinedButton(
                    onClick = onPause,
                    enabled = !actionBusy && !state.pauseRequested,
                    modifier = Modifier.testTag("distill_selection_pause_button"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Pause,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.distill_selection_pause),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }

            if (state.status.isActive && state.status != DistillSelectionStatus.STOPPING) {
                OutlinedButton(
                    onClick = onStop,
                    enabled = !actionBusy,
                    modifier = Modifier.testTag("distill_selection_stop_button"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Stop,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.distill_selection_stop),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }

            if (state.status == DistillSelectionStatus.PAUSED ||
                state.status == DistillSelectionStatus.STOPPED ||
                state.status == DistillSelectionStatus.FAILED
            ) {
                Button(
                    onClick = onResume,
                    enabled = !actionBusy,
                    modifier = Modifier.testTag("distill_selection_resume_button"),
                ) {
                    Icon(
                        imageVector = if (state.status == DistillSelectionStatus.FAILED) HugeIcons.Refresh01 else HugeIcons.Play,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(
                            if (state.status == DistillSelectionStatus.FAILED) R.string.distill_selection_retry_manual
                            else R.string.distill_selection_resume,
                        ),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }

            if (!state.status.isActive &&
                state.status != DistillSelectionStatus.HANDED_OFF &&
                state.status != DistillSelectionStatus.READY &&
                hasUsablePassages
            ) {
                OutlinedButton(
                    onClick = onProceedWithCurrent,
                    enabled = !actionBusy,
                    modifier = Modifier.testTag("distill_selection_proceed_current_button"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Sparkles,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.distill_selection_proceed_current),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }

            if (!state.status.isActive && state.status != DistillSelectionStatus.HANDED_OFF) {
                OutlinedButton(
                    onClick = onOpenRefineQuery,
                    enabled = !actionBusy,
                    modifier = Modifier.testTag("distill_selection_edit_query_button"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Search01,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.distill_selection_edit_query),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }

                if (state.status != DistillSelectionStatus.READY) {
                    OutlinedButton(
                        onClick = { onToggleModelSwitcher(!showModelSwitcher) },
                        enabled = !actionBusy,
                        modifier = Modifier.testTag("distill_selection_change_model_button"),
                    ) {
                        Text(stringResource(R.string.distill_selection_change_model))
                    }
                }
            }

            if (state.status.isConfirmedReadyForDistill) {
                OutlinedButton(
                    onClick = onCheckReuse,
                    enabled = !actionBusy,
                    modifier = Modifier.testTag("distill_selection_reuse_check_button"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Refresh01,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.distill_selection_reuse_check),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
        }

        // 8. In-place model replacement panel (for PAUSED / FAILED / NEEDS_VERIFICATION / STOPPED / AWAITING_REVIEW)
        if (showModelSwitcher && !state.status.isActive && state.status != DistillSelectionStatus.HANDED_OFF) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_selection_models_section),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.distill_selection_selector_model_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SourceModelPickerContent(
                        settings = settings,
                        selection = selectorModelDraft,
                        configDefault = state.selectorModel,
                        isSettingsDefaultMode = false,
                        onSelectionChange = onSelectorModelDraftChange,
                        onOpenProviders = onOpenProviders,
                        inlineInSheet = true,
                    )
                    HorizontalDivider()
                    Text(
                        text = stringResource(R.string.distill_selection_distill_model_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SourceModelPickerContent(
                        settings = settings,
                        selection = distillModelDraft,
                        configDefault = state.distillModel,
                        isSettingsDefaultMode = false,
                        onSelectionChange = onDistillModelDraftChange,
                        onOpenProviders = onOpenProviders,
                        inlineInSheet = true,
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { onToggleModelSwitcher(false) }) {
                            Text(stringResource(R.string.distill_selection_cancel))
                        }
                        Button(
                            onClick = onApplyModelAndResume,
                            enabled = !actionBusy,
                            modifier = Modifier.testTag("distill_selection_apply_model_resume"),
                        ) {
                            Text(stringResource(R.string.distill_selection_apply_model_resume))
                        }
                    }
                }
            }
        }

        // 9. Downstream extraction handoff & separate-mode results panel
        if (state.status == DistillSelectionStatus.READY ||
            state.status == DistillSelectionStatus.HANDING_OFF ||
            state.status == DistillSelectionStatus.HANDED_OFF ||
            state.downstreamJobs.isNotEmpty()
        ) {
            DownstreamHandoffCard(
                state = state,
                sourceTitleById = sourceTitleById,
                actionBusy = actionBusy,
                onStartExtractionReady = onStartExtractionReady,
                onRetryHandoff = onRetryHandoff,
                onOpenDownstreamJob = onOpenDownstreamJob,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NeedsInputCalloutCard(
    state: DistillSelectionState,
    targetBlocks: List<DistillTemplateBlock>,
    actionBusy: Boolean,
    onOpenRefineQuery: () -> Unit,
    onOpenReviewTab: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_selection_needs_input_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = stringResource(R.string.distill_selection_needs_input_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            if (state.insufficientBlockIds.isNotEmpty()) {
                val names = state.insufficientBlockIds.joinToString("、") {
                    resolveSelectionBlockName(context, it, targetBlocks)
                }
                Text(
                    text = stringResource(R.string.distill_selection_insufficient_blocks, names),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onOpenRefineQuery,
                    enabled = !actionBusy,
                    modifier = Modifier.testTag("distill_selection_needs_input_refine"),
                ) {
                    Text(stringResource(R.string.distill_selection_edit_query))
                }
                if (onOpenReviewTab != null) {
                    OutlinedButton(
                        onClick = onOpenReviewTab,
                        enabled = !actionBusy,
                    ) {
                        Text(stringResource(R.string.distill_selection_manual_add))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UnconfirmedStepCard(
    step: DistillSelectionUnconfirmedStep,
    actionBusy: Boolean,
    onRequestResend: () -> Unit,
    onSkip: () -> Unit,
) {
    val context = LocalContext.current
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_selection_unconfirmed_card"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Alert02,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.error,
                )
                Text(
                    text = stringResource(R.string.distill_selection_unconfirmed_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                text = stringResource(R.string.distill_selection_unconfirmed_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            val detail = buildList {
                add(stringResource(distillSelectionUnconfirmedKindLabelRes(step.kind)))
                step.materialTitle?.takeIf { it.isNotBlank() }?.let { add(it) }
                step.label.takeIf { it.isNotBlank() }?.let { add(it) }
                step.errorCode?.let { add(distillSelectionErrorMessage(context, it)) }
            }.joinToString(" · ")
            if (detail.isNotBlank()) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onRequestResend,
                    enabled = !actionBusy,
                    modifier = Modifier.testTag("distill_selection_unconfirmed_resend"),
                ) {
                    Text(stringResource(R.string.distill_selection_unconfirmed_resend))
                }
                OutlinedButton(
                    onClick = onSkip,
                    enabled = !actionBusy,
                    modifier = Modifier.testTag("distill_selection_unconfirmed_skip"),
                ) {
                    Text(stringResource(R.string.distill_selection_unconfirmed_skip))
                }
            }
        }
    }
}

@Composable
private fun DownstreamHandoffCard(
    state: DistillSelectionState,
    sourceTitleById: Map<String, String>,
    actionBusy: Boolean,
    onStartExtractionReady: () -> Unit,
    onRetryHandoff: () -> Unit,
    onOpenDownstreamJob: (jobId: String, targetStyleId: String) -> Unit,
) {
    val context = LocalContext.current
    val isSeparate = state.materialMode == DistillSelectionService.MODE_SEPARATE
    val distinctJobs = remember(state.downstreamJobs, isSeparate) {
        if (isSeparate) {
            state.downstreamJobs
        } else {
            val seen = HashSet<String>()
            state.downstreamJobs.filter { item ->
                val key = item.jobId ?: "${item.materialId}:${item.errorCode}"
                seen.add(key)
            }
        }
    }
    val hasFailedHandoff = state.status == DistillSelectionStatus.READY &&
        (state.errorCode != null || state.downstreamJobs.any { it.errorCode != null })

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_selection_handoff_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_selection_handoff_section),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )

            if (state.status == DistillSelectionStatus.READY && state.downstreamJobs.isEmpty()) {
                Text(
                    text = stringResource(
                        R.string.distill_selection_handoff_ready_desc,
                        formatBookChars(context, state.progress.finalChars),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = if (hasFailedHandoff) onRetryHandoff else onStartExtractionReady,
                    enabled = !actionBusy,
                    modifier = Modifier.testTag("distill_selection_handoff_start_button"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Sparkles,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(
                            if (hasFailedHandoff) R.string.distill_selection_handoff_retry_failed
                            else R.string.distill_selection_banner_start_extract,
                        ),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }

            distinctJobs.forEach { item: DistillSelectionHandoffItem ->
                val itemTitle = if (isSeparate) {
                    sourceTitleById[item.materialId]?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.distill_untitled)
                } else {
                    stringResource(R.string.distill_selection_handoff_started_item)
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = if (item.jobId != null) HugeIcons.CheckmarkCircle02 else HugeIcons.Alert02,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = if (item.jobId != null) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = itemTitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (item.reusedExisting) {
                                    Surface(
                                        shape = RoundedCornerShape(4.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.distill_selection_handoff_reused_badge),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                            }
                            if (item.errorCode != null) {
                                Text(
                                    text = distillSelectionErrorMessage(context, item.errorCode),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            } else if (isSeparate) {
                                Text(
                                    text = stringResource(R.string.distill_selection_handoff_started_item),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (item.jobId != null && item.styleId != null) {
                            TextButton(
                                onClick = { onOpenDownstreamJob(item.jobId, item.styleId) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.testTag("distill_selection_open_job_${item.materialId}"),
                            ) {
                                Text(stringResource(R.string.distill_selection_handoff_open_job))
                            }
                        }
                    }
                }
            }

            if (hasFailedHandoff && state.downstreamJobs.isNotEmpty()) {
                OutlinedButton(
                    onClick = onRetryHandoff,
                    enabled = !actionBusy,
                    modifier = Modifier.testTag("distill_selection_handoff_retry_button"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Refresh01,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.distill_selection_handoff_retry_failed),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun DistillAiSelectionTracePanel(
    state: DistillSelectionState,
    targetBlocks: List<DistillTemplateBlock>,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val sourceTitleById = remember(state.sources) {
        state.sources.associate { it.materialId to it.title }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AppSpacing.md, vertical = AppSpacing.sm)
            .testTag("distill_selection_trace_panel"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Search rounds
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_selection_trace_rounds, state.searchRounds.size),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (state.searchRounds.isEmpty()) {
                    Text(
                        text = stringResource(R.string.distill_selection_trace_no_data),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    state.searchRounds.forEach { round ->
                        val originLabel = stringResource(distillSelectionOriginLabelRes(round.origin))
                        val blockSuffix = round.blockId?.let {
                            " · ${resolveSelectionBlockName(context, it, targetBlocks)}"
                        }.orEmpty()
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(
                                    R.string.distill_selection_trace_round_item,
                                    round.roundIndex,
                                    originLabel + blockSuffix,
                                    round.completedBatches,
                                    round.totalBatches,
                                    round.hitCount,
                                    round.newHitCount,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (round.query.isNotBlank()) {
                                Text(
                                    text = round.query,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2. Per-source coverage
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_selection_trace_sources, state.sources.size),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (state.sources.isEmpty()) {
                    Text(
                        text = stringResource(R.string.distill_selection_trace_no_data),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    state.sources.forEach { src ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = src.title,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(
                                    R.string.distill_selection_trace_source_stats,
                                    formatBookChars(context, src.allowedChars),
                                    formatBookChars(context, src.excludedChars),
                                    formatBookChars(context, src.verifiedReadChars),
                                    formatBookChars(context, src.finalChars),
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (src.unverifiedReadChars > 0) {
                                Text(
                                    text = stringResource(
                                        R.string.distill_selection_trace_source_unverified,
                                        formatBookChars(context, src.unverifiedReadChars),
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. Exclusions summary by origin
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_selection_trace_exclusions, state.exclusions.size),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (state.exclusions.isEmpty()) {
                    Text(
                        text = stringResource(R.string.distill_selection_trace_no_data),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val initialCount = state.exclusions.count { it.origin == DistillSelectionExclusionOrigin.INITIAL }
                    val rejectedCount = state.exclusions.count { it.origin == DistillSelectionExclusionOrigin.REJECTED }
                    val shrunkCount = state.exclusions.count { it.origin == DistillSelectionExclusionOrigin.SHRUNK }
                    val manualCount = state.exclusions.count { it.origin == DistillSelectionExclusionOrigin.MANUAL }
                    val summaryParts = buildList {
                        if (initialCount > 0) add(stringResource(R.string.distill_selection_exclusion_initial, initialCount))
                        if (rejectedCount > 0) add(stringResource(R.string.distill_selection_exclusion_rejected, rejectedCount))
                        if (shrunkCount > 0) add(stringResource(R.string.distill_selection_exclusion_shrunk, shrunkCount))
                        if (manualCount > 0) add(stringResource(R.string.distill_selection_exclusion_manual, manualCount))
                    }
                    Text(
                        text = summaryParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // 4. Actual read records
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_selection_trace_reads, state.readRecords.size),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (state.readRecords.isEmpty()) {
                    Text(
                        text = stringResource(R.string.distill_selection_trace_no_data),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    state.readRecords.forEach { rec ->
                        val title = sourceTitleById[rec.materialId]?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.distill_untitled)
                        val blockPart = rec.blockId?.let {
                            " · ${resolveSelectionBlockName(context, it, targetBlocks)}"
                        }.orEmpty()
                        val verifyPart = when (rec.verification) {
                            DistillSelectionReadVerification.VERIFIED ->
                                " · ${stringResource(R.string.distill_selection_read_verified)}"
                            DistillSelectionReadVerification.UNVERIFIED ->
                                " · ${stringResource(R.string.distill_selection_read_unverified)}"
                            DistillSelectionReadVerification.UNREAD -> ""
                        }
                        Text(
                            text = stringResource(
                                R.string.distill_selection_trace_read_turn,
                                rec.turnIndex,
                                title + blockPart,
                                formatBookChars(context, rec.charLength) + verifyPart,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (rec.verification == DistillSelectionReadVerification.UNVERIFIED) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }
        }

        // 5. Frozen ranges for final style
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_selection_trace_final_ranges, state.finalRanges.size),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (state.finalRanges.isEmpty()) {
                    Text(
                        text = stringResource(R.string.distill_selection_trace_no_data),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    state.finalRanges.forEach { entry ->
                        val title = sourceTitleById[entry.materialId]?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.distill_untitled)
                        val blockLabel = entry.blockId?.let {
                            resolveSelectionBlockName(context, it, targetBlocks)
                        } ?: stringResource(R.string.distill_selection_badge_general_block)
                        val rangeSummary = entry.ranges.take(4).joinToString(", ") { "${it.start}–${it.end}" } +
                            if (entry.ranges.size > 4) "…" else ""
                        Text(
                            text = "$title · $blockLabel · ${formatBookChars(context, entry.charLength)} ($rangeSummary)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        // 6. Token usage
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_selection_trace_usage),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(
                        R.string.distill_selection_trace_usage_selector,
                        formatSelectionUsage(context, state.selectorUsage),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(
                        R.string.distill_selection_trace_usage_distill,
                        formatSelectionUsage(context, state.distillUsage),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(
                        R.string.distill_selection_trace_usage_total,
                        formatSelectionUsage(context, state.totalUsage),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
internal fun UnconfirmedResendPanel(
    step: DistillSelectionUnconfirmedStep,
    onConfirmResend: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = buildList {
        add(stringResource(distillSelectionUnconfirmedKindLabelRes(step.kind)))
        step.materialTitle?.takeIf { it.isNotBlank() }?.let { add(it) }
        step.label.takeIf { it.isNotBlank() }?.let { add(it) }
    }.joinToString(" · ")

    Column(
        modifier = modifier.fillMaxSize(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowLeft01,
                    contentDescription = stringResource(R.string.back),
                    modifier = Modifier.size(18.dp),
                )
            }
            Text(
                text = stringResource(R.string.distill_selection_unconfirmed_dialog_title),
                style = MaterialTheme.typography.compactSheetTitle,
                modifier = Modifier.weight(1f),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(
                    R.string.distill_selection_unconfirmed_dialog_body,
                    label,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.md, vertical = 10.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.distill_selection_cancel))
            }
            Button(
                onClick = onConfirmResend,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .testTag("distill_selection_unconfirmed_dialog_confirm"),
            ) {
                Text(stringResource(R.string.distill_selection_unconfirmed_dialog_confirm))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RefineQueryPanel(
    initialGeneralQuery: String,
    initialBlockQueries: Map<String, String>,
    targetBlocks: List<DistillTemplateBlock>,
    busy: Boolean,
    onSubmit: (generalQuery: String, blockQueries: Map<String, String>) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.isImeVisible
    var general by remember(initialGeneralQuery) { mutableStateOf(initialGeneralQuery) }
    var blockMap by remember(initialBlockQueries) { mutableStateOf(initialBlockQueries) }
    val hasAny = general.isNotBlank() || blockMap.values.any { it.isNotBlank() }

    Column(
        modifier = modifier.fillMaxSize(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = { if (!busy) onDismiss() },
                enabled = !busy,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowLeft01,
                    contentDescription = stringResource(R.string.back),
                    modifier = Modifier.size(18.dp),
                )
            }
            Text(
                text = stringResource(R.string.distill_selection_edit_query),
                style = MaterialTheme.typography.compactSheetTitle,
                modifier = Modifier.weight(1f),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = general,
                onValueChange = { general = it },
                label = { Text(stringResource(R.string.distill_selection_general_query_label)) },
                placeholder = { Text(stringResource(R.string.distill_selection_general_query_hint)) },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            targetBlocks.forEach { block ->
                val blockName = selectionBlockDisplayName(block.id, targetBlocks)
                OutlinedTextField(
                    value = blockMap[block.id].orEmpty(),
                    onValueChange = { v -> blockMap = blockMap + (block.id to v) },
                    label = { Text(blockName) },
                    placeholder = {
                        Text(stringResource(R.string.distill_selection_block_query_hint, blockName))
                    },
                    minLines = 1,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.md, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (imeVisible) {
                TextButton(
                    onClick = { keyboardController?.hide() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_mat_hide_keyboard),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss, enabled = !busy) {
                    Text(stringResource(R.string.distill_selection_cancel))
                }
                Button(
                    onClick = {
                        keyboardController?.hide()
                        onSubmit(general.trim(), blockMap)
                    },
                    enabled = !busy && hasAny,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .testTag("distill_selection_refine_query_submit"),
                ) {
                    Text(stringResource(R.string.distill_selection_run_followup_search))
                }
            }
        }
    }
}

@Composable
internal fun ReuseSelectionPanel(
    report: DistillSelectionReuseReport?,
    loading: Boolean,
    busy: Boolean,
    onConfirmReuse: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = { if (!busy) onDismiss() },
                enabled = !busy,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowLeft01,
                    contentDescription = stringResource(R.string.back),
                    modifier = Modifier.size(18.dp),
                )
            }
            Text(
                text = stringResource(R.string.distill_selection_reuse_dialog_title),
                style = MaterialTheme.typography.compactSheetTitle,
                modifier = Modifier.weight(1f),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (loading) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.distill_selection_preview_loading))
                }
            } else if (report != null) {
                Text(
                    text = stringResource(
                        R.string.distill_selection_reuse_valid_count,
                        report.validMaterialIds.size,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (report.staleSources.isEmpty()) {
                    Text(
                        text = stringResource(
                            if (report.reusable) R.string.distill_selection_reuse_all_valid
                            else R.string.distill_selection_reuse_not_reusable,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = stringResource(
                            R.string.distill_selection_reuse_stale_count,
                            report.staleSources.size,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    val context = LocalContext.current
                    report.staleSources.forEach { stale ->
                        val reasonText = stale.reasons.joinToString("、") { reason ->
                            context.getString(distillSelectionStaleReasonLabelRes(reason))
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stale.title,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = reasonText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.md, vertical = 10.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(stringResource(R.string.distill_selection_close))
            }
            if (!loading && report != null && report.reusable) {
                Button(
                    onClick = onConfirmReuse,
                    enabled = !busy,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .testTag("distill_selection_reuse_confirm_button"),
                ) {
                    Text(stringResource(R.string.distill_selection_reuse_confirm))
                }
            }
        }
    }
}

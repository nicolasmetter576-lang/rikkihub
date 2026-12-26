package me.rerere.rikkihub.ui.pages.distill

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.flowOf
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Stop
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillAgyNotices
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillJob
import me.rerere.rikkihub.data.distill.DistillJobService
import me.rerere.rikkihub.data.distill.DistillJobSnapshot
import me.rerere.rikkihub.data.distill.DistillJobStatus
import me.rerere.rikkihub.data.distill.DistillJobUsage
import me.rerere.rikkihub.data.distill.DistillReceiptStatus
import me.rerere.rikkihub.data.distill.DistillUsageState
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import java.text.NumberFormat

@StringRes
internal fun distillJobStatusLabelRes(status: DistillJobStatus): Int = when (status) {
    DistillJobStatus.QUEUED -> R.string.distill_job_status_queued
    DistillJobStatus.RUNNING -> R.string.distill_status_running
    DistillJobStatus.PAUSING -> R.string.distill_job_status_pausing
    DistillJobStatus.PAUSED -> R.string.distill_job_status_paused
    DistillJobStatus.STOPPING -> R.string.distill_job_status_stopping
    DistillJobStatus.STOPPED -> R.string.distill_job_status_stopped
    DistillJobStatus.COMPLETED -> R.string.distill_job_status_completed
    DistillJobStatus.PARTIAL -> R.string.distill_job_status_partial
    DistillJobStatus.TRUNCATED -> R.string.distill_job_status_truncated
    DistillJobStatus.FAILED -> R.string.distill_job_status_failed
    DistillJobStatus.NEEDS_VERIFICATION -> R.string.distill_status_needs_check
}

internal fun isDistillStreamIncompatibleError(errorCode: String?): Boolean =
    errorCode == DistillErrorCodes.STREAM_INCOMPATIBLE

@StringRes
internal fun distillJobErrorLabelRes(errorCode: String?): Int = when (errorCode) {
    DistillErrorCodes.SIWC_PHONE_CHAT_ONLY -> R.string.distill_job_error_siwc
    DistillErrorCodes.NO_MODEL -> R.string.distill_source_no_model_hint
    DistillErrorCodes.MODEL_UNAVAILABLE -> R.string.distill_job_error_model_unavailable
    DistillErrorCodes.PROVIDER_DISABLED -> R.string.distill_job_error_provider_disabled
    DistillErrorCodes.EMPTY_SOURCE -> R.string.distill_job_error_empty_source
    DistillErrorCodes.EMPTY_SELECTION -> R.string.distill_job_error_empty_selection
    DistillErrorCodes.NO_TARGET_BLOCKS -> R.string.distill_job_error_no_target_blocks
    DistillErrorCodes.STYLE_REVISION_CONFLICT,
    DistillErrorCodes.SOURCE_MISMATCH,
    DistillErrorCodes.OPERATION_CONFLICT,
    -> R.string.distill_conflict_title
    DistillErrorCodes.JOB_ALREADY_ACTIVE -> R.string.distill_status_running
    DistillErrorCodes.SPEND_LIMIT_REACHED -> R.string.distill_job_error_spend_limit
    DistillErrorCodes.INPUT_TOO_LARGE,
    DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED,
    -> R.string.distill_job_error_context_budget
    DistillErrorCodes.STREAM_INCOMPATIBLE -> R.string.distill_job_error_stream_incompatible
    DistillErrorCodes.OUTPUT_TRUNCATED -> R.string.distill_job_error_truncated
    DistillErrorCodes.CONTENT_FILTERED -> R.string.distill_job_error_content_filter
    DistillErrorCodes.STEP_LIMIT_REACHED -> R.string.distill_job_finish_step_limit
    DistillErrorCodes.OUTPUT_INCOMPLETE -> R.string.distill_job_finish_incomplete
    DistillErrorCodes.UNCONFIRMED_RESULT -> R.string.distill_job_finish_unconfirmed
    DistillErrorCodes.EMPTY_OUTPUT -> R.string.distill_job_error_empty_output
    DistillErrorCodes.INPUT_PARTIAL -> R.string.distill_job_receipt_partial_plain
    DistillErrorCodes.INPUT_ZERO -> R.string.distill_job_receipt_zero_plain
    DistillErrorCodes.CLI_ENV_UNBOUND -> R.string.agy_bind
    DistillErrorCodes.CLI_AUTH_REQUIRED -> R.string.agy_sign_in
    DistillErrorCodes.CLI_CHOICE_UNCONFIRMED -> R.string.agy_check
    DistillErrorCodes.CLI_FAILED -> R.string.distill_job_error_cli_failed
    DistillErrorCodes.RATE_LIMITED -> R.string.distill_job_error_rate_limited
    DistillErrorCodes.AUTH_FAILED -> R.string.distill_job_error_auth
    DistillErrorCodes.HTTP_ERROR -> R.string.distill_job_error_http
    DistillErrorCodes.NETWORK_TIMEOUT,
    DistillErrorCodes.NETWORK_ERROR,
    -> R.string.distill_job_error_network
    DistillErrorCodes.STOPPED_BY_USER -> R.string.distill_job_status_stopped
    DistillErrorCodes.PAUSED_BY_USER -> R.string.distill_job_status_paused
    DistillErrorCodes.PROCESS_INTERRUPTED,
    DistillErrorCodes.RESTORE_GENERATION_CHANGED,
    -> R.string.distill_job_needs_verification_desc
    else -> R.string.distill_job_error_generic
}

@StringRes
internal fun distillFinishReasonLabelRes(job: DistillJob): Int? {
    val token = (job.stopReason ?: job.finishReasonRaw)?.trim()?.lowercase().orEmpty()
    return when {
        token == "max_tokens" ||
            token == "length" ||
            token == "max_output_tokens" ||
            token == "incomplete:max_output_tokens" ||
            token == "model_context_window_exceeded" ||
            token == "cli_output_truncated" ||
            job.status == DistillJobStatus.TRUNCATED ->
            R.string.distill_job_finish_max_tokens
        token == "content_filter" || token == "safety" ->
            R.string.distill_job_finish_content_filter
        token == "step_limit" || token == "max_steps" ->
            R.string.distill_job_finish_step_limit
        token == "incomplete" ->
            R.string.distill_job_finish_incomplete
        job.status.isTerminal &&
            !job.outputConfirmed &&
            job.status != DistillJobStatus.STOPPED &&
            job.status != DistillJobStatus.FAILED &&
            job.status != DistillJobStatus.PAUSED &&
            job.status != DistillJobStatus.NEEDS_VERIFICATION ->
            R.string.distill_job_finish_unconfirmed
        else -> null
    }
}

/**
 * Observe the active or most recent [DistillJobSnapshot] from C's [DistillJobService] for
 * [styleId] / [preferredJobId], reconciling orphaned/restored jobs once without auto-resending.
 */
@Composable
internal fun rememberObservedDistillJobSnapshot(
    jobService: DistillJobService,
    styleId: String?,
    preferredJobId: String? = null,
): DistillJobSnapshot? {
    LaunchedEffect(jobService) {
        jobService.reconcileOrphanedJobs()
    }
    val styleJobsFlow = remember(jobService, styleId) {
        if (styleId != null) jobService.observeJobsForStyle(styleId) else flowOf(emptyList())
    }
    val styleJobs by styleJobsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val resolvedJobId = remember(styleId, preferredJobId, styleJobs) {
        if (styleId == null) {
            null
        } else {
            when {
                !preferredJobId.isNullOrBlank() &&
                    (styleJobs.isEmpty() || styleJobs.any { it.id == preferredJobId }) -> preferredJobId
                else -> styleJobs.firstOrNull()?.id
            }
        }
    }
    val snapshotFlow = remember(jobService, resolvedJobId) {
        if (resolvedJobId != null) jobService.observeJobSnapshot(resolvedJobId) else flowOf(null)
    }
    val snapshot by snapshotFlow.collectAsStateWithLifecycle(initialValue = null)
    return snapshot?.takeIf { styleId != null && it.job.styleId == styleId }
}

/** Convenience overload binding directly to C's [DistillJobSnapshot]. */
@Composable
internal fun JobStatusSnapshotPanel(
    snapshot: DistillJobSnapshot,
    actionBusy: Boolean,
    onStop: () -> Unit,
    onPause: () -> Unit,
    onRetry: (() -> Unit)? = null,
    onRetryNonStream: (() -> Unit)? = null,
    onOpenCandidate: (() -> Unit)? = null,
    onCopyText: (String) -> Unit,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    JobStatusPanel(
        job = snapshot.job,
        actionBusy = actionBusy,
        onStop = onStop,
        onPause = onPause,
        agyNotices = snapshot.notices,
        canSuggestNonStreamRetry = snapshot.canRetryNonStream,
        onRetry = onRetry,
        onRetryNonStream = onRetryNonStream,
        onOpenCandidate = onOpenCandidate,
        onCopyText = onCopyText,
        onDismiss = onDismiss,
        modifier = modifier,
    )
}

/**
 * Job status, AGY input delivery receipt, AGY transient notices, usage, live preview,
 * retained copyable output, and user action controls panel.
 *
 * Design invariants:
 * - AGY delivery receipt (`inputReceiptStatus`) is rendered on its own independent row and NEVER
 *   masks job status, AGY compaction/budget notices, truncation, failure, unconfirmed end signal,
 *   or usage.
 * - `DistillReceiptStatus.UNVERIFIED` explicitly displays `distill_receipt_unverified` ("原文收件未能核实")
 *   while keeping viewing, copying, adopting, and merging fully enabled.
 * - Never displays raw gateway response bodies, exception messages, headers, or URLs.
 * - Never auto-resends on `NEEDS_VERIFICATION` / `FAILED` / `TRUNCATED`; all retries are manual.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun JobStatusPanel(
    job: DistillJob,
    actionBusy: Boolean,
    onStop: () -> Unit,
    onPause: () -> Unit,
    agyNotices: DistillAgyNotices = DistillAgyNotices(),
    canSuggestNonStreamRetry: Boolean = false,
    onRetry: (() -> Unit)? = null,
    onRetryNonStream: (() -> Unit)? = null,
    onOpenCandidate: (() -> Unit)? = null,
    onCopyText: (String) -> Unit,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val isActive = job.status.isActive
    val isWarning = job.status == DistillJobStatus.TRUNCATED ||
        job.status == DistillJobStatus.PARTIAL ||
        job.status == DistillJobStatus.NEEDS_VERIFICATION ||
        job.status == DistillJobStatus.PAUSED
    val isError = job.status == DistillJobStatus.FAILED

    val border = when {
        isError -> BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f))
        isWarning -> BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.55f))
        isActive -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
        else -> null
    }

    val liveText = if (isActive) {
        if (job.hasStreamingPreview) job.streamingPreviewText.orEmpty() else ""
    } else {
        job.outputText?.takeIf { it.isNotBlank() }
            ?: job.streamingPreviewText?.takeIf { it.isNotBlank() }
            ?: ""
    }
    var outputExpanded by remember(job.id, job.attempt, job.status) {
        mutableStateOf(
            isActive ||
                job.status == DistillJobStatus.TRUNCATED ||
                job.status == DistillJobStatus.PARTIAL ||
                job.status == DistillJobStatus.FAILED ||
                job.status == DistillJobStatus.STOPPED ||
                job.status == DistillJobStatus.NEEDS_VERIFICATION,
        )
    }

    val finishReasonRes = remember(job.stopReason, job.finishReasonRaw, job.status, job.outputConfirmed) {
        distillFinishReasonLabelRes(job)
    }
    val canViewResult = !isActive && (
        job.candidateId != null ||
            job.appliedToStyle ||
            liveText.isNotBlank()
        )
    val canManualRetry = !isActive && onRetry != null && job.status != DistillJobStatus.COMPLETED
    val isAgyJob = job.modelConfig.providerType == "antigravity_cli"
    val showNonStreamRetry = !isActive &&
        !isAgyJob &&
        onRetryNonStream != null &&
        (canSuggestNonStreamRetry ||
            isDistillStreamIncompatibleError(job.errorCode) ||
            (job.status == DistillJobStatus.FAILED &&
                job.errorCode == DistillErrorCodes.EMPTY_OUTPUT &&
                job.modelConfig.streamOverride != false))

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Card(
            modifier = modifier
                .fillMaxWidth()
                .testTag("distill_job_panel_${job.id}"),
            border = border,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when {
                        isActive -> CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        isError -> Icon(
                            imageVector = HugeIcons.Alert02,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(17.dp),
                        )
                        job.status == DistillJobStatus.COMPLETED -> Icon(
                            imageVector = HugeIcons.CheckmarkCircle02,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(17.dp),
                        )
                        else -> Icon(
                            imageVector = HugeIcons.InformationCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(17.dp),
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(distillJobStatusLabelRes(job.status)),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = when {
                                isError -> MaterialTheme.colorScheme.error
                                isWarning -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.testTag("distill_job_status_text"),
                        )
                        val metaLine = buildJobMetaLine(job)
                        if (metaLine.isNotEmpty()) {
                            Text(
                                text = metaLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (!isActive && onDismiss != null) {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Cancel01,
                                contentDescription = stringResource(R.string.distill_close),
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }

                if (job.pauseRequested || job.status == DistillJobStatus.PAUSING || job.status == DistillJobStatus.PAUSED) {
                    Text(
                        text = stringResource(R.string.distill_job_pause_single_batch_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (job.status == DistillJobStatus.NEEDS_VERIFICATION) {
                    Text(
                        text = stringResource(R.string.distill_job_needs_verification_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("distill_job_needs_verification_desc"),
                    )
                }

                // Independent finish-reason / truncation / unconfirmed-end row
                if (finishReasonRes != null) {
                    JobNoticeRow(
                        label = stringResource(finishReasonRes),
                        isError = job.status == DistillJobStatus.FAILED,
                        isWarning = true,
                        tag = "distill_job_finish_reason",
                    )
                }

                // Localized structured error code + optional numeric HTTP status (never raw body/headers/URL)
                val showErrorRow = (job.errorCode != null &&
                    job.errorCode != DistillErrorCodes.STOPPED_BY_USER &&
                    job.errorCode != DistillErrorCodes.PAUSED_BY_USER &&
                    job.errorCode != DistillErrorCodes.PROCESS_INTERRUPTED &&
                    job.errorCode != DistillErrorCodes.RESTORE_GENERATION_CHANGED) ||
                    job.status == DistillJobStatus.FAILED
                if (showErrorRow) {
                    val baseError = stringResource(distillJobErrorLabelRes(job.errorCode))
                    val errorLine = job.errorHttpStatus?.let { code -> "$baseError (HTTP $code)" } ?: baseError
                    JobNoticeRow(
                        label = errorLine,
                        isError = true,
                        isWarning = false,
                        tag = "distill_job_error_line",
                    )
                }

                // Independent AGY compaction / budget notices (never masked by receipt status)
                if (agyNotices.hasAnyNotice) {
                    JobAgyNoticesColumn(notices = agyNotices)
                }

                // Independent AGY input delivery receipt row (never suppresses other statuses or blocks adoption)
                if (job.inputReceiptStatus != DistillReceiptStatus.NOT_APPLICABLE) {
                    JobReceiptRow(
                        status = job.inputReceiptStatus,
                        retainedBytes = job.inputRetainedBytes,
                        totalBytes = job.inputTotalBytes,
                    )
                }

                if (!isActive &&
                    liveText.isNotBlank() &&
                    (job.status == DistillJobStatus.TRUNCATED ||
                        job.status == DistillJobStatus.PARTIAL ||
                        job.status == DistillJobStatus.STOPPED ||
                        job.status == DistillJobStatus.FAILED)
                ) {
                    Text(
                        text = stringResource(R.string.distill_job_partial_kept_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                JobUsageRow(usage = job.usage, isTerminal = !isActive)

                if (liveText.isNotBlank()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(
                                if (isActive) R.string.distill_job_live_preview
                                else R.string.distill_job_retained_output,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(
                                onClick = { outputExpanded = !outputExpanded },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        if (outputExpanded) R.string.distill_collapse_card
                                        else R.string.distill_expand_card,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            IconButton(
                                onClick = { onCopyText(liveText) },
                                modifier = Modifier.size(28.dp).testTag("distill_job_copy_output"),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Copy01,
                                    contentDescription = stringResource(R.string.copy),
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                    if (outputExpanded) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 180.dp)
                                .testTag("distill_job_output_preview"),
                        ) {
                            SelectionContainer {
                                Text(
                                    text = liveText,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .verticalScroll(rememberScrollState())
                                        .padding(8.dp),
                                )
                            }
                        }
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isActive) {
                        OutlinedButton(
                            onClick = onPause,
                            enabled = !actionBusy && !job.pauseRequested && job.status != DistillJobStatus.STOPPING,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_job_pause"),
                        ) {
                            Icon(HugeIcons.Pause, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(R.string.distill_pause),
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                        OutlinedButton(
                            onClick = onStop,
                            enabled = !actionBusy && !job.stopRequested && job.status != DistillJobStatus.STOPPING,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_job_stop"),
                        ) {
                            Icon(HugeIcons.Stop, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(R.string.distill_stop),
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    } else {
                        if (canViewResult && onOpenCandidate != null) {
                            Button(
                                onClick = onOpenCandidate,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("distill_job_open_candidate"),
                            ) {
                                Text(
                                    text = stringResource(
                                        if (job.candidateId != null) R.string.distill_job_view_candidate
                                        else R.string.distill_tab_style,
                                    ),
                                )
                            }
                        }
                        if (showNonStreamRetry && onRetryNonStream != null) {
                            OutlinedButton(
                                onClick = onRetryNonStream,
                                enabled = !actionBusy,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("distill_job_retry_non_stream"),
                            ) {
                                Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(15.dp))
                                Text(
                                    text = stringResource(R.string.distill_job_retry_non_stream),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }
                        if (canManualRetry && onRetry != null) {
                            OutlinedButton(
                                onClick = onRetry,
                                enabled = !actionBusy,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("distill_job_retry"),
                            ) {
                                Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(15.dp))
                                Text(
                                    text = stringResource(R.string.distill_retry),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JobAgyNoticesColumn(notices: DistillAgyNotices) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (notices.currentSummary) {
            JobNoticeRow(
                label = stringResource(R.string.cli_delivery_current_summary),
                isError = false,
                isWarning = true,
                tag = "distill_job_notice_current_summary",
            )
        } else if (notices.compacted) {
            JobNoticeRow(
                label = stringResource(R.string.cli_delivery_current_summary),
                isError = false,
                isWarning = true,
                tag = "distill_job_notice_compacted",
            )
        }
        if (notices.historySummary) {
            JobNoticeRow(
                label = stringResource(R.string.cli_delivery_history_summary),
                isError = false,
                isWarning = true,
                tag = "distill_job_notice_history_summary",
            )
        }
        if (notices.budgetError) {
            JobNoticeRow(
                label = stringResource(R.string.cli_delivery_budget_error),
                isError = true,
                isWarning = false,
                tag = "distill_job_notice_budget_error",
            )
        }
        if (notices.noAnswerRequest) {
            JobNoticeRow(
                label = stringResource(R.string.cli_delivery_no_request),
                isError = true,
                isWarning = false,
                tag = "distill_job_notice_no_answer",
            )
        }
    }
}

@Composable
private fun JobReceiptRow(
    status: DistillReceiptStatus,
    retainedBytes: Long?,
    totalBytes: Long?,
) {
    val formatter = remember { NumberFormat.getIntegerInstance() }
    val (headline, hint, isError, isWarning) = when (status) {
        DistillReceiptStatus.VERIFIED_FULL -> {
            val text = if (retainedBytes != null && totalBytes != null) {
                stringResource(
                    R.string.distill_job_receipt_verified_full,
                    formatter.format(retainedBytes),
                    formatter.format(totalBytes),
                )
            } else {
                stringResource(R.string.distill_job_receipt_verified_full_plain)
            }
            ReceiptPresentation(text, null, isError = false, isWarning = false)
        }
        DistillReceiptStatus.PARTIAL -> {
            val text = if (retainedBytes != null && totalBytes != null) {
                stringResource(
                    R.string.distill_job_receipt_partial,
                    formatter.format(retainedBytes),
                    formatter.format(totalBytes),
                )
            } else {
                stringResource(R.string.distill_job_receipt_partial_plain)
            }
            ReceiptPresentation(text, null, isError = false, isWarning = true)
        }
        DistillReceiptStatus.ZERO -> {
            val text = if (totalBytes != null) {
                stringResource(R.string.distill_job_receipt_zero, formatter.format(totalBytes))
            } else {
                stringResource(R.string.distill_job_receipt_zero_plain)
            }
            ReceiptPresentation(text, null, isError = true, isWarning = false)
        }
        DistillReceiptStatus.UNVERIFIED -> ReceiptPresentation(
            headline = stringResource(R.string.distill_receipt_unverified),
            hint = stringResource(R.string.distill_job_receipt_unverified_hint),
            isError = false,
            isWarning = false,
        )
        DistillReceiptStatus.NOT_APPLICABLE -> return
    }

    Surface(
        shape = MaterialTheme.shapes.small,
        color = when {
            isError -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
            isWarning -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_job_receipt_${status.name.lowercase()}"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = headline,
                style = MaterialTheme.typography.labelMedium,
                color = when {
                    isError -> MaterialTheme.colorScheme.error
                    isWarning -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            if (hint != null) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private data class ReceiptPresentation(
    val headline: String,
    val hint: String?,
    val isError: Boolean,
    val isWarning: Boolean,
)

@Composable
private fun JobNoticeRow(
    label: String,
    isError: Boolean,
    isWarning: Boolean,
    tag: String,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = when {
            isError -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)
            isWarning -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f)
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier.fillMaxWidth().testTag(tag),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = when {
                isError -> MaterialTheme.colorScheme.error
                isWarning -> MaterialTheme.colorScheme.onTertiaryContainer
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun JobUsageRow(
    usage: DistillJobUsage,
    isTerminal: Boolean,
) {
    val formatter = remember { NumberFormat.getIntegerInstance() }
    val text = when (usage.state) {
        DistillUsageState.UNKNOWN -> {
            if (!isTerminal) return
            stringResource(R.string.distill_job_usage_unknown)
        }
        DistillUsageState.ZERO -> stringResource(R.string.distill_job_usage_zero)
        DistillUsageState.COMPLETE, DistillUsageState.PARTIAL -> {
            val parts = buildList {
                usage.promptTokens?.let { add(stringResource(R.string.distill_job_usage_in, formatter.format(it))) }
                usage.completionTokens?.let { add(stringResource(R.string.distill_job_usage_out, formatter.format(it))) }
                usage.cachedTokens?.takeIf { it > 0L }?.let {
                    add(stringResource(R.string.distill_job_usage_cached, formatter.format(it)))
                }
                usage.totalTokens?.let { add(stringResource(R.string.distill_job_usage_total, formatter.format(it))) }
            }
            val joined = parts.joinToString(" · ")
            if (usage.state == DistillUsageState.PARTIAL) {
                if (joined.isEmpty()) stringResource(R.string.distill_job_usage_partial)
                else "$joined · ${stringResource(R.string.distill_job_usage_partial)}"
            } else {
                joined.ifEmpty { stringResource(R.string.distill_job_usage_unknown) }
            }
        }
    }
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("distill_job_usage"),
    )
}

private fun buildJobMetaLine(job: DistillJob): String {
    val parts = buildList {
        job.modelConfig.providerName?.takeIf { it.isNotBlank() }?.let(::add)
        job.modelConfig.modelName?.takeIf { it.isNotBlank() }?.let(::add)
        job.modelConfig.thinkingEffort?.takeIf { it.isNotBlank() }?.let(::add)
        if (job.expectedBlocks.isNotEmpty()) {
            add("${job.expectedBlocks.size}")
        }
    }
    return parts.joinToString(" · ")
}

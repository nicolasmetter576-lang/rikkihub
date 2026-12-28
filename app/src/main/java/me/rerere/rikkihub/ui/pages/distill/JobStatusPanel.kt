package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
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
import me.rerere.rikkihub.data.distill.DistillBatch
import me.rerere.rikkihub.data.distill.DistillBatchExecutor
import me.rerere.rikkihub.data.distill.DistillTier
import me.rerere.rikkihub.data.distill.DistillBatchStatus
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillJob
import me.rerere.rikkihub.data.distill.DistillJobService
import me.rerere.rikkihub.data.distill.DistillJobSnapshot
import me.rerere.rikkihub.data.distill.DistillJobSourceCoverage
import me.rerere.rikkihub.data.distill.DistillJobStatus
import me.rerere.rikkihub.data.distill.DistillJobUsage
import me.rerere.rikkihub.data.distill.DistillReceiptStatus
import me.rerere.rikkihub.data.distill.DistillSampling
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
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
    DistillErrorCodes.SOURCE_UNAVAILABLE -> R.string.distill_book_text_unavailable
    DistillErrorCodes.BATCH_UNCONFIRMED -> R.string.distill_batch_unconfirmed_title
    DistillErrorCodes.EMPTY_SELECTION -> R.string.distill_job_error_empty_selection
    DistillErrorCodes.RANGES_NEED_REVIEW -> R.string.distill_mat_sample_range_needs_check
    DistillErrorCodes.SELECTION_WORK_INVALID -> R.string.distill_mat_error_selection_work_invalid
    DistillErrorCodes.INVALID_MATERIAL_MODE -> R.string.distill_mat_error_invalid_material_mode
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
    DistillErrorCodes.CLI_ENV_UNBOUND -> R.string.distill_mat_err_cli_unbound
    DistillErrorCodes.CLI_AUTH_REQUIRED -> R.string.distill_mat_err_cli_auth
    DistillErrorCodes.CLI_CHOICE_UNCONFIRMED -> R.string.distill_mat_err_cli_check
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
    // The newest job wins, so one started from the web page replaces an older one started here.
    val resolvedJobId = remember(styleId, preferredJobId, styleJobs) {
        if (styleId == null) null else styleJobs.maxByOrNull { it.createdAt }?.id ?: preferredJobId
    }
    val snapshotFlow = remember(jobService, resolvedJobId) {
        if (resolvedJobId != null) jobService.observeJobSnapshot(resolvedJobId) else flowOf(null)
    }
    val snapshot by snapshotFlow.collectAsStateWithLifecycle(initialValue = null)
    return snapshot?.takeIf { styleId != null && it.job.styleId == styleId }
}

@StringRes
internal fun distillBatchStatusLabelRes(status: DistillBatchStatus): Int = when (status) {
    DistillBatchStatus.PENDING -> R.string.distill_batch_status_pending
    DistillBatchStatus.RUNNING -> R.string.distill_batch_status_running
    DistillBatchStatus.DONE -> R.string.distill_batch_status_done
    DistillBatchStatus.FAILED -> R.string.distill_batch_status_failed
    DistillBatchStatus.UNCONFIRMED -> R.string.distill_batch_status_unconfirmed
}

/** Convenience overload binding directly to C's [DistillJobSnapshot]. */
@Composable
internal fun JobStatusSnapshotPanel(
    snapshot: DistillJobSnapshot,
    actionBusy: Boolean,
    onStop: () -> Unit,
    onPause: () -> Unit,
    bookChaptersChangedForJob: Boolean = false,
    isFullTextEligible: Boolean = true,
    blockTitles: Map<String, String> = emptyMap(),
    onRetry: (() -> Unit)? = null,
    onRetryNonStream: (() -> Unit)? = null,
    onUseFinishedBatches: (() -> Unit)? = null,
    onOpenCandidate: (() -> Unit)? = null,
    onOpenModelPicker: (() -> Unit)? = null,
    onOpenProviders: (() -> Unit)? = null,
    onOpenBatchSettings: (() -> Unit)? = null,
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
        bookChaptersChangedForJob = bookChaptersChangedForJob,
        isFullTextEligible = isFullTextEligible,
        blockTitles = blockTitles,
        onRetry = onRetry,
        onRetryNonStream = onRetryNonStream,
        onUseFinishedBatches = onUseFinishedBatches,
        onOpenCandidate = onOpenCandidate,
        onOpenModelPicker = onOpenModelPicker,
        onOpenProviders = onOpenProviders,
        onOpenBatchSettings = onOpenBatchSettings,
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
    bookChaptersChangedForJob: Boolean = false,
    isFullTextEligible: Boolean = true,
    blockTitles: Map<String, String> = emptyMap(),
    onRetry: (() -> Unit)? = null,
    onRetryNonStream: (() -> Unit)? = null,
    onUseFinishedBatches: (() -> Unit)? = null,
    onOpenCandidate: (() -> Unit)? = null,
    onOpenModelPicker: (() -> Unit)? = null,
    onOpenProviders: (() -> Unit)? = null,
    onOpenBatchSettings: (() -> Unit)? = null,
    onCopyText: (String) -> Unit,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isActive = job.status.isActive
    val isBatchJob = job.batches.isNotEmpty()
    val professional = job.templateSnapshot?.tier == DistillTier.PROFESSIONAL
    val progressBatches = remember(job.batches, professional) {
        if (professional) job.batches else job.batches.filter { it.level == 0 }
    }
    val progressTotal = progressBatches.size
    val progressDone = remember(progressBatches) { progressBatches.count { it.status == DistillBatchStatus.DONE } }
    val runningBatchIndex = remember(progressBatches) { progressBatches.indexOfFirst { it.status == DistillBatchStatus.RUNNING } }
    val anyCondenseRunning = remember(job.batches) {
        job.batches.any {
            it.level in 1 until DistillBatchExecutor.SYNTHESIS_LEVEL &&
                it.status == DistillBatchStatus.RUNNING
        }
    }
    val anySynthesisRunning = remember(job.batches) {
        job.batches.any {
            it.level >= DistillBatchExecutor.SYNTHESIS_LEVEL &&
                it.status == DistillBatchStatus.RUNNING
        }
    }
    val anyBatchRunning = remember(job.batches) { job.batches.any { it.status == DistillBatchStatus.RUNNING } }
    val unconfirmedBatchCount = remember(job.batches) {
        job.batches.count {
            it.status == DistillBatchStatus.UNCONFIRMED || it.status == DistillBatchStatus.RUNNING
        }
    }
    val allBatchesDone = progressTotal > 0 && progressDone == progressTotal
    val fullTextCompleted = isFullTextEligible && job.fullTextCompleted
    val templateBlocks = remember(job.templateSnapshot) { job.templateSnapshot?.blocks.orEmpty() }
    val resolvedBlockTitles = remember(templateBlocks, job.expectedBlocks, blockTitles) {
        buildMap {
            putAll(blockTitles)
            templateBlocks.forEach { block ->
                val builtIn = distillBuiltInBlockLabelRes(block.key)?.let { context.getString(it) }
                val label = block.title.ifBlank { builtIn.orEmpty() }
                if (label.isNotBlank()) put(block.id, label)
            }
            job.expectedBlocks.forEach { expected ->
                if (expected.title.isNotBlank()) put(expected.blockId, expected.title)
            }
        }
    }
    val showBatchMaterialTitle = remember(job.sources, job.batches) {
        job.sources.size > 1 || job.batches.mapNotNull { it.materialId }.distinct().size > 1
    }
    var batchesExpanded by remember(job.id) { mutableStateOf(false) }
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
                        val batchRunningStage = if (isBatchJob && progressTotal > 0) {
                            when {
                                professional && job.batches.any {
                                    it.level == DistillBatchExecutor.CONSOLIDATION_LEVEL && it.status == DistillBatchStatus.RUNNING
                                } -> stringResource(R.string.distill_consolidate)
                                professional -> stringResource(R.string.distill_requests_done, progressDone, progressTotal)
                                anySynthesisRunning || ((allBatchesDone || job.hasStreamingPreview) && !anyBatchRunning) ->
                                    stringResource(R.string.distill_batch_stage_writing)
                                anyCondenseRunning -> stringResource(R.string.distill_batch_stage_condensing)
                                else -> {
                                    val currentBatchNo = if (runningBatchIndex >= 0) {
                                        runningBatchIndex + 1
                                    } else {
                                        (progressDone + 1).coerceAtMost(progressTotal)
                                    }
                                    stringResource(R.string.distill_batch_stage_reading, currentBatchNo, progressTotal)
                                }
                            }
                        } else {
                            null
                        }
                        val statusHeadline = when {
                            isBatchJob && job.status == DistillJobStatus.RUNNING && batchRunningStage != null ->
                                batchRunningStage
                            isBatchJob && job.status == DistillJobStatus.PAUSED && progressTotal > 0 ->
                                stringResource(R.string.distill_batch_paused_progress, progressDone, progressTotal)
                            fullTextCompleted && (isBatchJob || job.sources.isNotEmpty()) ->
                                stringResource(R.string.distill_batch_full_completed)
                            isBatchJob && job.status == DistillJobStatus.PARTIAL && progressTotal > 0 ->
                                stringResource(R.string.distill_batch_partial_summary, progressDone, progressTotal)
                            else -> stringResource(distillJobStatusLabelRes(job.status))
                        }
                        Text(
                            text = statusHeadline,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = when {
                                isError -> MaterialTheme.colorScheme.error
                                isWarning -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.testTag("distill_job_status_text"),
                        )
                        if (isBatchJob && job.status == DistillJobStatus.PAUSING && batchRunningStage != null) {
                            Text(
                                text = batchRunningStage,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val metaLine = buildJobMetaLine(context, job)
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
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Cancel01,
                                contentDescription = stringResource(R.string.distill_close),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }

                if (isBatchJob && progressTotal > 0 && (isActive || job.status == DistillJobStatus.PAUSED)) {
                    val progress = (progressDone.toFloat() / progressTotal.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .testTag("distill_batch_progress"),
                    )
                }

                if (isBatchJob) {
                    if (isActive && (job.pauseRequested || job.status == DistillJobStatus.PAUSING)) {
                        Text(
                            text = stringResource(R.string.distill_batch_pause_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("distill_batch_pause_note"),
                        )
                    }
                } else if (job.pauseRequested || job.status == DistillJobStatus.PAUSING || job.status == DistillJobStatus.PAUSED) {
                    Text(
                        text = stringResource(R.string.distill_job_pause_single_batch_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (isBatchJob && !isActive && progressDone > 0 && job.status != DistillJobStatus.COMPLETED) {
                    if (bookChaptersChangedForJob) {
                        Text(
                            text = stringResource(R.string.distill_batch_reuse_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("distill_batch_reuse_hint"),
                        )
                    } else if (job.status == DistillJobStatus.FAILED ||
                        job.status == DistillJobStatus.STOPPED ||
                        job.status == DistillJobStatus.TRUNCATED ||
                        job.status == DistillJobStatus.NEEDS_VERIFICATION
                    ) {
                        Text(
                            text = stringResource(R.string.distill_batch_done_not_resent, progressDone),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("distill_batch_done_not_resent"),
                        )
                    }
                }

                if (job.status == DistillJobStatus.NEEDS_VERIFICATION) {
                    Text(
                        text = stringResource(R.string.distill_job_needs_verification_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("distill_job_needs_verification_desc"),
                    )
                    val unconfirmedHint = when {
                        isBatchJob && unconfirmedBatchCount > 0 -> stringResource(
                            R.string.distill_mat_job_unconfirmed_batch_hint,
                            unconfirmedBatchCount,
                            progressDone,
                        )
                        isBatchJob -> stringResource(
                            R.string.distill_mat_job_unconfirmed_synthesis_hint,
                            progressDone,
                        )
                        else -> stringResource(R.string.distill_mat_job_unconfirmed_single_hint)
                    }
                    JobNoticeRow(
                        label = unconfirmedHint,
                        isError = false,
                        isWarning = true,
                        tag = "distill_job_unconfirmed_hint",
                    )
                }

                // Uncovered target blocks left untouched (assigned mode or AI selection gaps)
                if (job.uncoveredBlockIds.isNotEmpty()) {
                    val uncoveredNames = remember(job.uncoveredBlockIds, resolvedBlockTitles, templateBlocks) {
                        job.uncoveredBlockIds.joinToString("、") { id ->
                            resolveJobBlockTitle(context, id, resolvedBlockTitles, templateBlocks)
                        }
                    }
                    JobNoticeRow(
                        label = stringResource(R.string.distill_mat_job_uncovered_blocks, uncoveredNames),
                        isError = false,
                        isWarning = true,
                        tag = "distill_job_uncovered_blocks",
                    )
                }

                // Per-book actual coverage & gaps from frozen job sources
                if (job.sources.isNotEmpty()) {
                    JobSourcesCoverageCard(
                        job = job,
                        fullTextCompleted = fullTextCompleted,
                        blockTitles = resolvedBlockTitles,
                        templateBlocks = templateBlocks,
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

                // In-place expandable error type + advice + direct actions (never raw body/headers/URL)
                val showErrorRow = (job.errorCode != null &&
                    job.errorCode != DistillErrorCodes.STOPPED_BY_USER &&
                    job.errorCode != DistillErrorCodes.PAUSED_BY_USER &&
                    job.errorCode != DistillErrorCodes.PROCESS_INTERRUPTED &&
                    job.errorCode != DistillErrorCodes.RESTORE_GENERATION_CHANGED) ||
                    job.status == DistillJobStatus.FAILED
                if (showErrorRow) {
                    JobErrorExpandableRow(
                        job = job,
                        actionBusy = actionBusy,
                        showNonStreamRetry = showNonStreamRetry,
                        onRetryNonStream = onRetryNonStream,
                        onOpenModelPicker = onOpenModelPicker,
                        onOpenProviders = onOpenProviders,
                        onOpenBatchSettings = onOpenBatchSettings,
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

                if (isBatchJob) {
                    Surface(
                        onClick = { batchesExpanded = !batchesExpanded },
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth().testTag("distill_batch_list_toggle"),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = if (progressTotal > 0) {
                                    "${stringResource(R.string.distill_batch_view_list)} ($progressDone / $progressTotal)"
                                } else {
                                    stringResource(R.string.distill_batch_view_list)
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(
                                    if (batchesExpanded) R.string.distill_collapse_card
                                    else R.string.distill_expand_card,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    if (batchesExpanded) {
                        BatchProgressList(
                            batches = job.batches,
                            blockTitles = resolvedBlockTitles,
                            templateBlocks = templateBlocks,
                            showMaterialTitle = showBatchMaterialTitle,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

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
                                modifier = Modifier.size(36.dp).testTag("distill_job_copy_output"),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Copy01,
                                    contentDescription = stringResource(R.string.copy),
                                    modifier = Modifier.size(16.dp),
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
                        if (isBatchJob) {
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
                                    text = stringResource(
                                        if (isBatchJob) R.string.distill_batch_continue
                                        else R.string.distill_retry,
                                    ),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }
                        if (isBatchJob &&
                            onUseFinishedBatches != null &&
                            progressDone > 0 &&
                            progressDone < progressTotal &&
                            job.status != DistillJobStatus.COMPLETED &&
                            job.status != DistillJobStatus.PARTIAL
                        ) {
                            OutlinedButton(
                                onClick = onUseFinishedBatches,
                                enabled = !actionBusy,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("distill_batch_use_finished"),
                            ) {
                                Text(text = stringResource(R.string.distill_batch_use_finished))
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

private enum class JobErrorCategory {
    AUTH,
    TOO_LARGE,
    RATE_LIMIT,
    SERVER,
    NETWORK,
    STREAM,
    MODEL,
    CLI,
    INCOMPLETE,
    GENERIC,
}

private fun classifyJobError(job: DistillJob): JobErrorCategory {
    val http = job.errorHttpStatus
    return when {
        job.errorCode == DistillErrorCodes.AUTH_FAILED || http == 401 || http == 403 -> JobErrorCategory.AUTH
        job.errorCode == DistillErrorCodes.INPUT_TOO_LARGE ||
            job.errorCode == DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED ||
            http == 413 -> JobErrorCategory.TOO_LARGE
        job.errorCode == DistillErrorCodes.RATE_LIMITED ||
            job.errorCode == DistillErrorCodes.SPEND_LIMIT_REACHED ||
            http == 429 -> JobErrorCategory.RATE_LIMIT
        http != null && http in 500..599 -> JobErrorCategory.SERVER
        job.errorCode == DistillErrorCodes.STREAM_INCOMPATIBLE -> JobErrorCategory.STREAM
        job.errorCode == DistillErrorCodes.NETWORK_TIMEOUT ||
            job.errorCode == DistillErrorCodes.NETWORK_ERROR -> JobErrorCategory.NETWORK
        job.errorCode == DistillErrorCodes.NO_MODEL ||
            job.errorCode == DistillErrorCodes.MODEL_UNAVAILABLE ||
            job.errorCode == DistillErrorCodes.PROVIDER_DISABLED ||
            job.errorCode == DistillErrorCodes.SIWC_PHONE_CHAT_ONLY -> JobErrorCategory.MODEL
        job.errorCode == DistillErrorCodes.CLI_ENV_UNBOUND ||
            job.errorCode == DistillErrorCodes.CLI_AUTH_REQUIRED ||
            job.errorCode == DistillErrorCodes.CLI_CHOICE_UNCONFIRMED ||
            job.errorCode == DistillErrorCodes.CLI_FAILED -> JobErrorCategory.CLI
        job.errorCode == DistillErrorCodes.OUTPUT_TRUNCATED ||
            job.errorCode == DistillErrorCodes.OUTPUT_INCOMPLETE ||
            job.errorCode == DistillErrorCodes.EMPTY_OUTPUT ||
            job.errorCode == DistillErrorCodes.UNCONFIRMED_RESULT -> JobErrorCategory.INCOMPLETE
        else -> JobErrorCategory.GENERIC
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobErrorExpandableRow(
    job: DistillJob,
    actionBusy: Boolean,
    showNonStreamRetry: Boolean,
    onRetryNonStream: (() -> Unit)?,
    onOpenModelPicker: (() -> Unit)?,
    onOpenProviders: (() -> Unit)?,
    onOpenBatchSettings: (() -> Unit)?,
) {
    var expanded by remember(job.id, job.attempt, job.errorCode, job.errorHttpStatus) { mutableStateOf(false) }
    val category = remember(job.errorCode, job.errorHttpStatus) { classifyJobError(job) }
    val headline = when {
        category == JobErrorCategory.AUTH -> stringResource(R.string.distill_mat_err_type_auth)
        category == JobErrorCategory.TOO_LARGE -> stringResource(R.string.distill_mat_err_type_too_large)
        category == JobErrorCategory.RATE_LIMIT -> stringResource(R.string.distill_mat_err_type_rate_limit)
        category == JobErrorCategory.SERVER -> stringResource(R.string.distill_mat_err_type_server)
        category == JobErrorCategory.NETWORK -> stringResource(R.string.distill_mat_err_type_network)
        category == JobErrorCategory.MODEL -> stringResource(R.string.distill_mat_err_type_model)
        category == JobErrorCategory.CLI -> stringResource(R.string.distill_mat_err_type_cli)
        category == JobErrorCategory.INCOMPLETE -> stringResource(R.string.distill_mat_err_type_incomplete)
        job.errorHttpStatus != null -> stringResource(R.string.distill_mat_err_type_http, job.errorHttpStatus)
        else -> stringResource(R.string.distill_mat_err_type_generic)
    }
    val detailBase = stringResource(distillJobErrorLabelRes(job.errorCode))
    val detailLine = job.errorHttpStatus?.let { code -> "$detailBase (HTTP $code)" } ?: detailBase
    val adviceRes = when (category) {
        JobErrorCategory.AUTH -> R.string.distill_mat_err_advice_auth
        JobErrorCategory.TOO_LARGE -> R.string.distill_mat_err_advice_too_large
        JobErrorCategory.RATE_LIMIT -> R.string.distill_mat_err_advice_rate_limit
        JobErrorCategory.SERVER -> R.string.distill_mat_err_advice_server
        JobErrorCategory.NETWORK -> R.string.distill_mat_err_advice_network
        JobErrorCategory.STREAM -> R.string.distill_mat_err_advice_stream
        JobErrorCategory.MODEL, JobErrorCategory.CLI -> R.string.distill_mat_err_advice_auth
        JobErrorCategory.INCOMPLETE, JobErrorCategory.GENERIC -> R.string.distill_mat_err_advice_generic
    }

    val suggestModelSwitch = onOpenModelPicker != null && category in setOf(
        JobErrorCategory.AUTH,
        JobErrorCategory.RATE_LIMIT,
        JobErrorCategory.SERVER,
        JobErrorCategory.MODEL,
        JobErrorCategory.CLI,
        JobErrorCategory.NETWORK,
    )
    val suggestProviders = onOpenProviders != null && category in setOf(
        JobErrorCategory.AUTH,
        JobErrorCategory.MODEL,
        JobErrorCategory.CLI,
    )
    val suggestBatch = onOpenBatchSettings != null && category == JobErrorCategory.TOO_LARGE

    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.52f),
        modifier = Modifier.fillMaxWidth().testTag("distill_job_error_line"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = headline,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.testTag("distill_job_error_expand_toggle"),
                ) {
                    Text(
                        text = stringResource(
                            if (expanded) R.string.distill_collapse_card
                            else R.string.distill_mat_err_what_to_do,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            if (detailLine != headline) {
                Text(
                    text = detailLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            if (expanded) {
                Text(
                    text = stringResource(adviceRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("distill_job_error_advice"),
                )
                if (suggestModelSwitch || suggestProviders || suggestBatch || (showNonStreamRetry && onRetryNonStream != null)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (suggestModelSwitch && onOpenModelPicker != null) {
                            OutlinedButton(
                                onClick = onOpenModelPicker,
                                enabled = !actionBusy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("distill_job_error_switch_model"),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_mat_bar_switch_model),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                        if (suggestProviders && onOpenProviders != null) {
                            OutlinedButton(
                                onClick = onOpenProviders,
                                enabled = !actionBusy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("distill_job_error_open_providers"),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_mat_err_action_provider_settings),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                        if (suggestBatch && onOpenBatchSettings != null) {
                            OutlinedButton(
                                onClick = onOpenBatchSettings,
                                enabled = !actionBusy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("distill_job_error_batch_settings"),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_mat_err_action_smaller_batch),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                        if (showNonStreamRetry && onRetryNonStream != null) {
                            OutlinedButton(
                                onClick = onRetryNonStream,
                                enabled = !actionBusy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_job_retry_non_stream),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun resolveJobBlockTitle(
    context: Context,
    blockId: String,
    blockTitles: Map<String, String>,
    templateBlocks: List<DistillTemplateBlock>,
): String {
    blockTitles[blockId]?.takeIf { it.isNotBlank() }?.let { return it }
    val block = templateBlocks.firstOrNull { it.id == blockId }
    if (block != null) {
        if (block.title.isNotBlank()) return block.title
        distillBuiltInBlockLabelRes(block.key)?.let { return context.getString(it) }
    }
    return context.getString(R.string.distill_mat_unnamed_block)
}

private fun buildJobMetaLine(context: Context, job: DistillJob): String {
    val parts = buildList {
        job.modelConfig.providerName?.takeIf { it.isNotBlank() }?.let(::add)
        job.modelConfig.modelName?.takeIf { it.isNotBlank() }?.let(::add)
        job.modelConfig.thinkingEffort?.takeIf { it.isNotBlank() }?.let(::add)
        if (job.expectedBlocks.isNotEmpty()) {
            add(context.getString(R.string.distill_mat_meta_blocks_count, job.expectedBlocks.size))
        }
    }
    return parts.joinToString(" · ")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobSourcesCoverageCard(
    job: DistillJob,
    fullTextCompleted: Boolean,
    blockTitles: Map<String, String>,
    templateBlocks: List<DistillTemplateBlock>,
) {
    val context = LocalContext.current
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().testTag("distill_job_sources_coverage"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.distill_mat_job_coverage_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (job.status == DistillJobStatus.COMPLETED) {
                    Text(
                        text = stringResource(
                            if (fullTextCompleted) R.string.distill_batch_full_completed
                            else R.string.distill_mat_job_partial_coverage,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = if (fullTextCompleted) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.tertiary
                        },
                        modifier = Modifier.testTag("distill_job_coverage_badge"),
                    )
                }
            }
            job.sources.forEachIndexed { idx, source ->
                if (idx > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                }
                JobSourceCoverageRow(
                    source = source,
                    isAssignedMode = job.materialMode == "assigned",
                    isAiSelected = job.selectionWorkId != null,
                    blockTitles = blockTitles,
                    templateBlocks = templateBlocks,
                    context = context,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobSourceCoverageRow(
    source: DistillJobSourceCoverage,
    isAssignedMode: Boolean,
    isAiSelected: Boolean,
    blockTitles: Map<String, String>,
    templateBlocks: List<DistillTemplateBlock>,
    context: Context,
) {
    val statsLine = when {
        source.plannedChars <= 0 -> stringResource(R.string.distill_mat_job_source_not_sent)
        source.plannedChars == source.totalBodyChars && source.totalBodyChars > 0 -> stringResource(
            R.string.distill_mat_job_source_read_full_plan,
            formatBookChars(context, source.readChars),
            formatBookChars(context, source.totalBodyChars),
        )
        else -> stringResource(
            R.string.distill_mat_job_source_read_plan,
            formatBookChars(context, source.readChars),
            formatBookChars(context, source.plannedChars),
            formatBookChars(context, source.totalBodyChars),
        )
    }
    val assignedNames = if (isAssignedMode && source.blockIds.isNotEmpty()) {
        source.blockIds.joinToString("、") { id ->
            resolveJobBlockTitle(context, id, blockTitles, templateBlocks)
        }
    } else {
        null
    }

    Column(
        modifier = Modifier.fillMaxWidth().testTag("distill_job_source_${source.materialId}"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = source.title.ifBlank { stringResource(R.string.distill_untitled) },
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = if (assignedNames != null) "$statsLine · $assignedNames" else statsLine,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val badges = buildList {
            if (source.fullBookCovered) {
                add(stringResource(R.string.distill_mat_job_source_full_covered) to false)
            } else if (source.plannedChars > 0 && (isAiSelected || source.isExcerpt || source.samplingMode != DistillSampling.MODE_FULL)) {
                val label = stringResource(
                    if (isAiSelected) R.string.distill_mat_sample_ai
                    else R.string.distill_mat_job_source_excerpt,
                )
                add(label to false)
            }
            if (source.hasParseGaps) {
                add(stringResource(R.string.distill_mat_job_source_parse_gaps) to true)
            }
            if (source.pendingScanPages > 0) {
                add(stringResource(R.string.distill_mat_job_source_pending_ocr, source.pendingScanPages) to true)
            }
        }
        if (badges.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                badges.forEach { (label, isWarn) ->
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isWarn) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun BatchProgressList(
    batches: List<DistillBatch>,
    blockTitles: Map<String, String>,
    templateBlocks: List<DistillTemplateBlock>,
    showMaterialTitle: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val formatter = remember { NumberFormat.getIntegerInstance() }
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.testTag("distill_batch_list"),
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 260.dp),
        ) {
            itemsIndexed(
                items = batches,
                key = { _, batch -> batch.id },
            ) { index, batch ->
                if (index > 0) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                    )
                }
                BatchProgressRow(
                    batch = batch,
                    displayIndex = index + 1,
                    blockTitles = blockTitles,
                    templateBlocks = templateBlocks,
                    showMaterialTitle = showMaterialTitle,
                    context = context,
                    formatter = formatter,
                )
            }
        }
    }
}

@Composable
private fun BatchProgressRow(
    batch: DistillBatch,
    displayIndex: Int,
    blockTitles: Map<String, String>,
    templateBlocks: List<DistillTemplateBlock>,
    showMaterialTitle: Boolean,
    context: Context,
    formatter: NumberFormat,
) {
    val first = batch.firstTitle.trim()
    val last = batch.lastTitle.trim()
    val baseTitle = when {
        first.isNotEmpty() && last.isNotEmpty() && first == last -> first
        first.isNotEmpty() && last.isNotEmpty() -> stringResource(R.string.distill_batch_range, first, last)
        first.isNotEmpty() -> first
        last.isNotEmpty() -> last
        else -> stringResource(R.string.distill_batch_item_fallback, displayIndex)
    }
    val materialPrefix = batch.materialTitle?.trim()?.takeIf {
        showMaterialTitle && batch.level == 0 && it.isNotEmpty() && it != baseTitle
    }
    val rowTitle = when {
        batch.level == DistillBatchExecutor.CONSOLIDATION_LEVEL -> stringResource(R.string.distill_consolidate)
        batch.level >= DistillBatchExecutor.SYNTHESIS_LEVEL ->
            stringResource(R.string.distill_mat_batch_synthesis_item, baseTitle)
        batch.level > 0 -> stringResource(R.string.distill_batch_condense_item, baseTitle)
        materialPrefix != null -> "$materialPrefix · $baseTitle"
        else -> baseTitle
    }
    val statusColor = when (batch.status) {
        DistillBatchStatus.DONE, DistillBatchStatus.RUNNING -> MaterialTheme.colorScheme.primary
        DistillBatchStatus.FAILED -> MaterialTheme.colorScheme.error
        DistillBatchStatus.UNCONFIRMED -> MaterialTheme.colorScheme.tertiary
        DistillBatchStatus.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val charsText = formatBookChars(context, batch.charLength)
    val usageText = formatCompactBatchUsage(context, batch.usage, formatter)
    val blockScopeText = if (batch.blockIds.isNotEmpty()) {
        batch.blockIds.joinToString("、") { id ->
            resolveJobBlockTitle(context, id, blockTitles, templateBlocks)
        }
    } else {
        ""
    }
    val metaLine = listOf(blockScopeText, charsText, usageText)
        .filter { it.isNotEmpty() }
        .joinToString(" · ")

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = rowTitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(distillBatchStatusLabelRes(batch.status)),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = statusColor,
                maxLines = 1,
            )
        }
        Text(
            text = metaLine,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!batch.errorCode.isNullOrBlank() &&
            (batch.status == DistillBatchStatus.FAILED || batch.status == DistillBatchStatus.UNCONFIRMED)
        ) {
            Text(
                text = stringResource(distillJobErrorLabelRes(batch.errorCode)),
                style = MaterialTheme.typography.labelSmall,
                color = if (batch.status == DistillBatchStatus.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.tertiary
                },
            )
        }
    }
}

private fun formatCompactBatchUsage(
    context: Context,
    usage: DistillJobUsage,
    formatter: NumberFormat,
): String {
    if (usage.state != DistillUsageState.COMPLETE && usage.state != DistillUsageState.PARTIAL) {
        return ""
    }
    val parts = buildList {
        usage.promptTokens?.let { add(context.getString(R.string.distill_job_usage_in, formatter.format(it))) }
        usage.completionTokens?.let { add(context.getString(R.string.distill_job_usage_out, formatter.format(it))) }
        if (isEmpty()) {
            usage.totalTokens?.let { add(context.getString(R.string.distill_job_usage_total, formatter.format(it))) }
        }
    }
    return parts.joinToString(" · ")
}

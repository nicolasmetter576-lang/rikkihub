package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialRef
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillSelectionActionResult
import me.rerere.rikkihub.data.distill.DistillSelectionExclusionOrigin
import me.rerere.rikkihub.data.distill.DistillSelectionPhase
import me.rerere.rikkihub.data.distill.DistillSelectionPreview
import me.rerere.rikkihub.data.distill.DistillSelectionProceedRequest
import me.rerere.rikkihub.data.distill.DistillSelectionResumeRequest
import me.rerere.rikkihub.data.distill.DistillSelectionReuseReport
import me.rerere.rikkihub.data.distill.DistillSelectionReuseRequest
import me.rerere.rikkihub.data.distill.DistillSelectionReviewMode
import me.rerere.rikkihub.data.distill.DistillSelectionService
import me.rerere.rikkihub.data.distill.DistillSelectionStartRequest
import me.rerere.rikkihub.data.distill.DistillSelectionStartResult
import me.rerere.rikkihub.data.distill.DistillSelectionState
import me.rerere.rikkihub.data.distill.DistillSelectionStatus
import me.rerere.rikkihub.data.distill.DistillSelectionUpdateQueryRequest
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject

private enum class SelectionWorkTab {
    OVERVIEW,
    CANDIDATES,
    TRACE,
}

/**
 * 挂载在原文页顶部的轻量 AI 选材状态与追溯横幅。
 * 无选材任务时不占高度；待检查/进行中/已有结果时展示状态与可展开追溯，点击后打开 [DistillAiSelectionSheet]。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillAiSelectionStatusBanner(
    styleId: String,
    onOpenSelection: (workId: String) -> Unit,
    onStartExtractionWithWork: (selectionWorkId: String) -> Unit,
    onShowMessage: (text: String, isError: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    selectionService: DistillSelectionService = koinInject(),
) {
    val context = LocalContext.current

    LaunchedEffect(selectionService) {
        runCatching { selectionService.reconcileOrphanedWorks() }
    }

    val worksFlow = remember(selectionService, styleId) {
        selectionService.observeWorksForStyle(styleId)
    }
    val works by worksFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    if (works.isEmpty()) return

    val orderedWorks = remember(works) {
        works.sortedByDescending { it.updatedAt }
    }
    val primaryWork = remember(orderedWorks) {
        orderedWorks.firstOrNull { it.status.needsAttention } ?: orderedWorks.first()
    }
    var traceExpanded by remember(primaryWork.workId) { mutableStateOf(false) }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Card(
            modifier = modifier
                .fillMaxWidth()
                .testTag("distill_selection_status_banner"),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Sparkles,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = stringResource(R.string.distill_selection_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    SelectionStatusChip(status = primaryWork.status)
                    if (primaryWork.status.isActive) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                }

                if (primaryWork.status == DistillSelectionStatus.AWAITING_REVIEW ||
                    primaryWork.progress.pendingReviewCount > 0
                ) {
                    Text(
                        text = stringResource(
                            R.string.distill_selection_banner_pending_review,
                            primaryWork.progress.pendingReviewCount,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    Text(
                        text = stringResource(distillSelectionPhaseLabelRes(primaryWork.phase)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Text(
                    text = stringResource(
                        R.string.distill_selection_banner_summary,
                        primaryWork.progress.completedSearchBatches,
                        primaryWork.progress.totalSearchBatches,
                        primaryWork.progress.candidateCount,
                        primaryWork.progress.readPassageCount,
                        primaryWork.progress.excludedCount,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                val readSummary = buildList {
                    if (primaryWork.progress.verifiedReadChars > 0) {
                        add(
                            stringResource(
                                R.string.distill_selection_banner_read_chars,
                                formatBookChars(context, primaryWork.progress.verifiedReadChars),
                            ),
                        )
                    }
                    if (primaryWork.progress.unverifiedReadChars > 0) {
                        add(
                            stringResource(
                                R.string.distill_selection_banner_unverified_chars,
                                formatBookChars(context, primaryWork.progress.unverifiedReadChars),
                            ),
                        )
                    }
                    if (primaryWork.progress.finalChars > 0) {
                        add(
                            stringResource(
                                R.string.distill_selection_progress_final_chars,
                                formatBookChars(context, primaryWork.progress.finalChars),
                            ),
                        )
                    }
                }
                if (readSummary.isNotEmpty()) {
                    Text(
                        text = readSummary.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (primaryWork.errorCode != null &&
                    (primaryWork.status == DistillSelectionStatus.FAILED ||
                        primaryWork.status == DistillSelectionStatus.NEEDS_VERIFICATION ||
                        primaryWork.status == DistillSelectionStatus.READY)
                ) {
                    Text(
                        text = distillSelectionErrorMessage(
                            context,
                            primaryWork.errorCode,
                            primaryWork.errorHttpStatus,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val primaryActionLabel = when (primaryWork.status) {
                        DistillSelectionStatus.AWAITING_REVIEW -> R.string.distill_selection_banner_open_review
                        DistillSelectionStatus.NEEDS_VERIFICATION -> R.string.distill_selection_banner_open_verify
                        DistillSelectionStatus.NEEDS_INPUT -> R.string.distill_selection_banner_open_input
                        else -> R.string.distill_selection_banner_open_detail
                    }
                    if (primaryWork.status == DistillSelectionStatus.READY &&
                        primaryWork.downstreamJobs.isEmpty() &&
                        primaryWork.errorCode == null
                    ) {
                        Button(
                            onClick = { onStartExtractionWithWork(primaryWork.workId) },
                            modifier = Modifier.testTag("distill_selection_banner_start_extract"),
                        ) {
                            Text(stringResource(R.string.distill_selection_banner_start_extract))
                        }
                        OutlinedButton(
                            onClick = { onOpenSelection(primaryWork.workId) },
                            modifier = Modifier.testTag("distill_selection_banner_open_detail"),
                        ) {
                            Text(stringResource(R.string.distill_selection_banner_open_detail))
                        }
                    } else {
                        Button(
                            onClick = { onOpenSelection(primaryWork.workId) },
                            modifier = Modifier.testTag("distill_selection_banner_primary_action"),
                        ) {
                            Text(stringResource(primaryActionLabel))
                        }
                    }

                    TextButton(
                        onClick = { traceExpanded = !traceExpanded },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("distill_selection_banner_trace_toggle"),
                    ) {
                        Text(
                            text = stringResource(
                                if (traceExpanded) R.string.distill_selection_banner_collapse_trace
                                else R.string.distill_selection_banner_expand_trace,
                            ),
                        )
                        Icon(
                            imageVector = if (traceExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                            contentDescription = null,
                            modifier = Modifier
                                .padding(start = 4.dp)
                                .size(14.dp),
                        )
                    }
                }

                if (traceExpanded) {
                    HorizontalDivider()
                    BannerInlineTraceSummary(
                        work = primaryWork,
                        otherWorks = orderedWorks.drop(1),
                        onOpenSelection = onOpenSelection,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BannerInlineTraceSummary(
    work: DistillSelectionState,
    otherWorks: List<DistillSelectionState>,
    onOpenSelection: (String) -> Unit,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_selection_banner_trace_body"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (work.searchRounds.isNotEmpty()) {
            Text(
                text = stringResource(R.string.distill_selection_trace_rounds, work.searchRounds.size),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
            )
            work.searchRounds.take(3).forEach { round ->
                Text(
                    text = stringResource(
                        R.string.distill_selection_trace_round_item,
                        round.roundIndex,
                        stringResource(distillSelectionOriginLabelRes(round.origin)),
                        round.completedBatches,
                        round.totalBatches,
                        round.hitCount,
                        round.newHitCount,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (work.sources.isNotEmpty()) {
            Text(
                text = stringResource(R.string.distill_selection_trace_sources, work.sources.size),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
            )
            work.sources.forEach { src ->
                Text(
                    text = "${src.title}: " + stringResource(
                        R.string.distill_selection_trace_source_stats,
                        formatBookChars(context, src.allowedChars),
                        formatBookChars(context, src.excludedChars),
                        formatBookChars(context, src.verifiedReadChars),
                        formatBookChars(context, src.finalChars),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (work.exclusions.isNotEmpty()) {
            val initCount = work.exclusions.count { it.origin == DistillSelectionExclusionOrigin.INITIAL }
            val rejCount = work.exclusions.count { it.origin == DistillSelectionExclusionOrigin.REJECTED }
            val shrunkCount = work.exclusions.count { it.origin == DistillSelectionExclusionOrigin.SHRUNK }
            val manualCount = work.exclusions.count { it.origin == DistillSelectionExclusionOrigin.MANUAL }
            val parts = buildList {
                if (initCount > 0) add(stringResource(R.string.distill_selection_exclusion_initial, initCount))
                if (rejCount > 0) add(stringResource(R.string.distill_selection_exclusion_rejected, rejCount))
                if (shrunkCount > 0) add(stringResource(R.string.distill_selection_exclusion_shrunk, shrunkCount))
                if (manualCount > 0) add(stringResource(R.string.distill_selection_exclusion_manual, manualCount))
            }
            Text(
                text = "${stringResource(R.string.distill_selection_trace_exclusions, work.exclusions.size)} · ${parts.joinToString(" / ")}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Text(
            text = stringResource(
                R.string.distill_selection_trace_usage_total,
                formatSelectionUsage(context, work.totalUsage),
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (otherWorks.isNotEmpty()) {
            Text(
                text = stringResource(R.string.distill_selection_history_count, otherWorks.size + 1),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                otherWorks.take(3).forEach { item ->
                    CliChoiceChip(
                        label = stringResource(distillSelectionStatusLabelRes(item.status)) +
                            item.generalQuery.takeIf { it.isNotBlank() }?.let { " · ${it.take(14)}" }.orEmpty(),
                        selected = false,
                        onClick = { onOpenSelection(item.workId) },
                    )
                }
            }
        }
    }
}

/**
 * AI 选材配置、启动、候选检查、调边界/排除与取阅结果弹窗。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillAiSelectionSheet(
    styleId: String,
    materials: List<DistillMaterial>,
    materialMode: String,
    targetBlocks: List<DistillTemplateBlock>,
    extractionModel: DistillModelSelection?,
    settings: Settings,
    initialWorkId: String? = null,
    onFlushBeforeStart: suspend () -> DistillAiSelectionStartContext?,
    onStartExtractionWithWork: (selectionWorkId: String) -> Unit,
    onDownstreamJobStarted: (jobId: String, targetStyleId: String) -> Unit,
    onOpenProviders: () -> Unit,
    onCopyText: (String) -> Unit,
    onShowMessage: (text: String, isError: Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    selectionService: DistillSelectionService = koinInject(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    // Reconcile orphaned works once on open (never auto-resends or auto-starts downstream).
    LaunchedEffect(selectionService) {
        runCatching { selectionService.reconcileOrphanedWorks() }
    }

    val worksFlow = remember(selectionService, styleId) {
        selectionService.observeWorksForStyle(styleId)
    }
    val styleWorks by worksFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val orderedWorks = remember(styleWorks) { styleWorks.sortedByDescending { it.updatedAt } }
    val existingAttentionWork = remember(orderedWorks) {
        orderedWorks.firstOrNull { it.status.needsAttention }
    }

    var selectedWorkId by remember(styleId, initialWorkId) { mutableStateOf(initialWorkId) }
    var creatingNewTask by remember(styleId, initialWorkId) { mutableStateOf(false) }
    var seededInitialWorks by remember(styleId, initialWorkId) { mutableStateOf(false) }

    // Track works that were ALREADY handed off when the sheet opened so we never auto-close historical views.
    val preExistingHandedOffWorkIds = remember(styleId) { mutableSetOf<String>() }
    val notifiedHandoffKeys = remember(styleId) { mutableSetOf<String>() }
    val manualStartTriggeredWorkIds = remember(styleId) { mutableSetOf<String>() }

    // Seed preExistingHandedOffWorkIds once on first non-empty works emission, and auto-reenter active/pending work.
    LaunchedEffect(orderedWorks) {
        if (seededInitialWorks || orderedWorks.isEmpty()) return@LaunchedEffect
        orderedWorks.filter { it.status == DistillSelectionStatus.HANDED_OFF }
            .forEach { preExistingHandedOffWorkIds.add(it.workId) }
        if (initialWorkId == null && !creatingNewTask) {
            val activeOrPending = orderedWorks.firstOrNull {
                it.status.isActive ||
                    it.status == DistillSelectionStatus.AWAITING_REVIEW ||
                    it.status == DistillSelectionStatus.NEEDS_VERIFICATION ||
                    it.status == DistillSelectionStatus.NEEDS_INPUT
            }
            if (activeOrPending != null) {
                selectedWorkId = activeOrPending.workId
            }
        }
        seededInitialWorks = true
    }

    val activeWorkId = if (creatingNewTask) null else selectedWorkId
    val observedWorkFlow = remember(selectionService, activeWorkId) {
        if (activeWorkId != null) selectionService.observeWork(activeWorkId) else flowOf(null)
    }
    val observedWork by observedWorkFlow.collectAsStateWithLifecycle(initialValue = null)

    // Keep latest action response when its seq is ahead of the Room flow snapshot, and fall back to list snapshot.
    var latestActionOverride by remember(activeWorkId) { mutableStateOf<DistillSelectionState?>(null) }
    val listFallbackWork = remember(orderedWorks, activeWorkId) {
        activeWorkId?.let { id -> orderedWorks.firstOrNull { it.workId == id } }
    }
    val currentWork = remember(observedWork, latestActionOverride, listFallbackWork) {
        val base = observedWork ?: listFallbackWork
        val ov = latestActionOverride
        when {
            base == null -> ov
            ov == null -> base
            ov.workId == base.workId && ov.seq > base.seq -> ov
            else -> base
        }
    }

    // ---- Setup form state ----
    val queryDraftKey = "ai_selection:$styleId"
    var generalQuery by remember(styleId) { mutableStateOf(SheetInputDrafts.get(queryDraftKey)[""].orEmpty()) }
    var blockQueries by remember(styleId) { mutableStateOf(SheetInputDrafts.get(queryDraftKey) - "") }
    var useCustomSelectorModel by remember(styleId) { mutableStateOf(false) }
    var customSelectorModel by remember(styleId) { mutableStateOf<DistillModelSelection?>(null) }
    var distillModelOverride by remember(styleId) { mutableStateOf<DistillModelSelection?>(null) }
    var reviewMode by remember(styleId) { mutableStateOf(DistillSelectionReviewMode.AUTO) }
    var autoHandoff by remember(styleId) { mutableStateOf(true) }
    val initialFocusSummary = remember(materials, materialMode, targetBlocks) {
        computeManualFocusSummary(materials, materialMode, targetBlocks)
    }
    var includeManualFocus by remember(styleId) { mutableStateOf(initialFocusSummary.rangeCount > 0) }
    var preview by remember(styleId) { mutableStateOf<DistillSelectionPreview?>(null) }
    var previewLoading by remember(styleId) { mutableStateOf(false) }
    var previewNonce by remember(styleId) { mutableIntStateOf(0) }
    var starting by remember(styleId) { mutableStateOf(false) }

    // ---- Work detail state ----
    var activeTab by remember(activeWorkId) { mutableStateOf(SelectionWorkTab.OVERVIEW) }
    var lastAutoSwitchedStatus by remember(activeWorkId) { mutableStateOf<DistillSelectionStatus?>(null) }
    var actionBusy by remember(activeWorkId) { mutableStateOf(false) }
    var showModelSwitcher by remember(activeWorkId) { mutableStateOf(false) }
    var selectorModelDraft by remember(activeWorkId) { mutableStateOf<DistillModelSelection?>(null) }
    var distillModelDraft by remember(activeWorkId) { mutableStateOf<DistillModelSelection?>(null) }
    var showUnconfirmedDialog by remember(activeWorkId) { mutableStateOf(false) }
    var showRefineQueryDialog by remember(activeWorkId) { mutableStateOf(false) }
    var showReuseDialog by remember(activeWorkId) { mutableStateOf(false) }
    var reuseLoading by remember(activeWorkId) { mutableStateOf(false) }
    var reuseReport by remember(activeWorkId) { mutableStateOf<DistillSelectionReuseReport?>(null) }

    // Auto-select Candidates/Review tab when entering or transitioning into AWAITING_REVIEW or NEEDS_INPUT.
    LaunchedEffect(currentWork?.workId, currentWork?.status) {
        val work = currentWork ?: return@LaunchedEffect
        val status = work.status
        if (status != lastAutoSwitchedStatus) {
            if (status == DistillSelectionStatus.AWAITING_REVIEW ||
                status == DistillSelectionStatus.NEEDS_INPUT
            ) {
                activeTab = SelectionWorkTab.CANDIDATES
            }
            if (!status.isActive && isSelectionModelError(work.errorCode)) {
                showModelSwitcher = true
                if (selectorModelDraft == null) selectorModelDraft = work.selectorModel.normalizeOrNull()
                if (distillModelDraft == null) distillModelDraft = work.distillModel.normalizeOrNull()
            }
            lastAutoSwitchedStatus = status
        }
    }

    // Automatic handoff observation WITHOUT double-launching downstream extraction.
    LaunchedEffect(currentWork?.workId, currentWork?.status, currentWork?.downstreamJobs) {
        val work = currentWork ?: return@LaunchedEffect
        if (work.status != DistillSelectionStatus.HANDED_OFF) return@LaunchedEffect
        if (work.workId in preExistingHandedOffWorkIds) return@LaunchedEffect

        if (work.materialMode == DistillSelectionService.MODE_SEPARATE) {
            val key = "${work.workId}:separate_done"
            if (notifiedHandoffKeys.add(key)) {
                activeTab = SelectionWorkTab.OVERVIEW
                onShowMessage(context.getString(R.string.distill_selection_status_handed_off), false)
            }
        } else {
            val started = work.downstreamJobs.firstOrNull { it.jobId != null && it.styleId != null }
            if (started != null) {
                val key = "${work.workId}:${started.jobId}"
                if (notifiedHandoffKeys.add(key)) {
                    onDownstreamJobStarted(started.jobId!!, started.styleId!!)
                }
            }
        }
    }

    // Live pre-launch preview (never calls any AI model).
    LaunchedEffect(
        activeWorkId,
        styleId,
        materials,
        materialMode,
        targetBlocks,
        generalQuery,
        blockQueries,
        useCustomSelectorModel,
        customSelectorModel,
        distillModelOverride,
        extractionModel,
        reviewMode,
        autoHandoff,
        includeManualFocus,
        previewNonce,
    ) {
        if (activeWorkId != null) return@LaunchedEffect
        delay(120)
        previewLoading = true
        try {
            val req = DistillSelectionStartRequest(
                styleId = styleId,
                materials = materials.map { DistillMaterialRef(it.id, it.revision) },
                materialMode = materialMode,
                generalQuery = generalQuery,
                blockQueries = blockQueries.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() },
                selectorModel = if (useCustomSelectorModel) customSelectorModel else null,
                distillModel = distillModelOverride ?: extractionModel,
                reviewMode = reviewMode,
                includeManualSamplingAsFocus = includeManualFocus,
                selectedBlockIds = targetBlocks.map { it.id }.takeIf { it.isNotEmpty() },
                autoHandoff = autoHandoff,
            )
            preview = selectionService.preview(req)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            preview = null
        } finally {
            previewLoading = false
        }
    }

    fun handleActionResult(result: DistillSelectionActionResult) {
        when (result) {
            is DistillSelectionActionResult.Updated -> {
                latestActionOverride = result.state
                if (result.state.status == DistillSelectionStatus.HANDED_OFF) {
                    preExistingHandedOffWorkIds.remove(result.state.workId)
                }
            }
            is DistillSelectionActionResult.Conflict -> {
                latestActionOverride = result.current
                onShowMessage(distillSelectionErrorMessage(context, result.errorCode), true)
            }
            is DistillSelectionActionResult.Rejected -> {
                result.current?.let { latestActionOverride = it }
                onShowMessage(distillSelectionErrorMessage(context, result.errorCode), true)
            }
            is DistillSelectionActionResult.NotFound -> {
                onShowMessage(context.getString(R.string.distill_selection_error_work_not_found), true)
                selectedWorkId = null
                creatingNewTask = true
            }
        }
    }

    fun launchAction(block: suspend () -> DistillSelectionActionResult) {
        if (actionBusy) return
        actionBusy = true
        scope.launch {
            try {
                handleActionResult(block())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                actionBusy = false
            }
        }
    }

    fun handleStartSelection() {
        if (starting) return
        starting = true
        scope.launch {
            try {
                val flushed = onFlushBeforeStart()
                if (flushed == null) {
                    previewNonce++
                    return@launch
                }
                val sp = flushed.startJobParams
                val targetBlockIds = flushed.targetBlocks.map { it.id }.toSet()
                val cleanedBlockQueries = blockQueries
                    .filterKeys { it in targetBlockIds }
                    .mapValues { it.value.trim() }
                    .filterValues { it.isNotEmpty() }
                val effectiveDistillModel = distillModelOverride ?: sp.modelOverride ?: extractionModel
                val effectiveSelectorModel = if (useCustomSelectorModel) customSelectorModel else null

                val request = DistillSelectionStartRequest(
                    styleId = flushed.styleId,
                    baseStyleRevision = flushed.styleRevision,
                    materials = flushed.materialRefs,
                    materialMode = flushed.materialMode,
                    generalQuery = generalQuery.trim(),
                    blockQueries = cleanedBlockQueries,
                    selectorModel = effectiveSelectorModel,
                    distillModel = effectiveDistillModel,
                    reviewMode = reviewMode,
                    includeManualSamplingAsFocus = includeManualFocus,
                    targetMode = sp.targetMode,
                    selectedBlockIds = sp.selectedBlockIds,
                    templateIdOverride = sp.templateIdOverride,
                    templateOverride = sp.templateOverride,
                    outputFormatOverride = sp.outputFormatOverride,
                    blockOverrides = sp.blockOverrides,
                    supplementOverride = sp.supplementOverride,
                    batchOptions = sp.batchOptions,
                    autoHandoff = autoHandoff,
                )

                // Re-verify flushed snapshot with service preview before launching
                val confirmedPreview = selectionService.preview(request)
                preview = confirmedPreview
                if (confirmedPreview.validationErrorCode != null) {
                    onShowMessage(
                        distillSelectionErrorMessage(context, confirmedPreview.validationErrorCode),
                        true,
                    )
                    return@launch
                }

                when (val result = selectionService.start(request)) {
                    is DistillSelectionStartResult.Accepted -> {
                        SheetInputDrafts.put(queryDraftKey, emptyMap())
                        preExistingHandedOffWorkIds.remove(result.state.workId)
                        creatingNewTask = false
                        selectedWorkId = result.state.workId
                        latestActionOverride = result.state
                        activeTab = SelectionWorkTab.OVERVIEW
                    }
                    is DistillSelectionStartResult.Rejected -> {
                        onShowMessage(distillSelectionErrorMessage(context, result.errorCode), true)
                        if (result.activeWorkId != null) {
                            creatingNewTask = false
                            selectedWorkId = result.activeWorkId
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                starting = false
            }
        }
    }

    fun handleOpenReuseCheck(workId: String) {
        showReuseDialog = true
        reuseLoading = true
        reuseReport = null
        scope.launch {
            try {
                reuseReport = selectionService.inspectReuse(workId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                reuseReport = null
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                reuseLoading = false
            }
        }
    }

    fun handleConfirmReuse(work: DistillSelectionState) {
        if (actionBusy) return
        actionBusy = true
        scope.launch {
            try {
                val flushed = onFlushBeforeStart() ?: return@launch
                val req = DistillSelectionReuseRequest(
                    sourceWorkId = work.workId,
                    baseStyleRevision = flushed.styleRevision,
                    materials = flushed.materialRefs,
                    selectorModel = work.selectorModel,
                    distillModel = work.distillModel,
                    reviewMode = work.reviewMode,
                    autoHandoff = work.autoHandoff,
                )
                when (val res = selectionService.reuse(req)) {
                    is DistillSelectionStartResult.Accepted -> {
                        showReuseDialog = false
                        preExistingHandedOffWorkIds.remove(res.state.workId)
                        creatingNewTask = false
                        selectedWorkId = res.state.workId
                        latestActionOverride = res.state
                        activeTab = SelectionWorkTab.OVERVIEW
                    }
                    is DistillSelectionStartResult.Rejected -> {
                        onShowMessage(distillSelectionErrorMessage(context, res.errorCode), true)
                        if (res.activeWorkId != null) {
                            showReuseDialog = false
                            creatingNewTask = false
                            selectedWorkId = res.activeWorkId
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                actionBusy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        val hasSubPanel = showUnconfirmedDialog || showRefineQueryDialog || showReuseDialog
        BackHandler(enabled = hasSubPanel) {
            when {
                showUnconfirmedDialog -> showUnconfirmedDialog = false
                showRefineQueryDialog && !actionBusy -> showRefineQueryDialog = false
                showReuseDialog && !actionBusy -> showReuseDialog = false
            }
        }

        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f)
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("distill_ai_selection_sheet"),
            ) {
                // Sheet header
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.md, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_selection_title),
                            style = MaterialTheme.typography.compactSheetTitle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (currentWork != null && !currentWork.status.isActive) {
                            TextButton(
                                onClick = {
                                    creatingNewTask = true
                                    selectedWorkId = null
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("distill_selection_new_task_button"),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Add01,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = stringResource(R.string.distill_selection_new_task),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("distill_ai_selection_close"),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Cancel01,
                                contentDescription = stringResource(R.string.distill_selection_close),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    val effectiveMode = currentWork?.materialMode ?: materialMode
                    val sourceCount = currentWork?.sources?.size ?: materials.size
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        currentWork?.let { SelectionStatusChip(status = it.status) }
                        Text(
                            text = stringResource(
                                R.string.distill_selection_subtitle_meta,
                                sourceCount,
                                stringResource(distillSelectionModeLabelRes(effectiveMode)),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                val work = currentWork
                if (activeWorkId != null && work == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (work == null) {
                    DistillAiSelectionSetupPanel(
                        materials = materials,
                        materialMode = materialMode,
                        targetBlocks = targetBlocks,
                        extractionModel = extractionModel,
                        settings = settings,
                        existingAttentionWork = existingAttentionWork,
                        recentWorks = orderedWorks,
                        generalQuery = generalQuery,
                        onGeneralQueryChange = {
                            generalQuery = it
                            SheetInputDrafts.put(queryDraftKey, blockQueries + ("" to it))
                        },
                        blockQueries = blockQueries,
                        onBlockQueryChange = { blockId, value ->
                            blockQueries = blockQueries + (blockId to value)
                            SheetInputDrafts.put(queryDraftKey, blockQueries + ("" to generalQuery))
                        },
                        useCustomSelectorModel = useCustomSelectorModel,
                        onUseCustomSelectorModelChange = { useCustomSelectorModel = it },
                        customSelectorModel = customSelectorModel,
                        onCustomSelectorModelChange = { customSelectorModel = it },
                        distillModelOverride = distillModelOverride,
                        onDistillModelOverrideChange = { distillModelOverride = it },
                        reviewMode = reviewMode,
                        onReviewModeChange = { reviewMode = it },
                        autoHandoff = autoHandoff,
                        onAutoHandoffChange = { autoHandoff = it },
                        includeManualFocus = includeManualFocus,
                        onIncludeManualFocusChange = { includeManualFocus = it },
                        preview = preview,
                        previewLoading = previewLoading,
                        onRefreshPreview = { previewNonce++ },
                        starting = starting,
                        onStart = ::handleStartSelection,
                        onOpenWork = { workId ->
                            creatingNewTask = false
                            selectedWorkId = workId
                        },
                        onOpenProviders = onOpenProviders,
                        onShowBlockedHint = { msg -> onShowMessage(msg, true) },
                        modifier = Modifier.weight(1f),
                    )
                } else if (showUnconfirmedDialog && work.unconfirmedStep != null) {
                    UnconfirmedResendPanel(
                        step = work.unconfirmedStep,
                        onConfirmResend = {
                            showUnconfirmedDialog = false
                            launchAction {
                                val res = selectionService.resume(
                                    workId = work.workId,
                                    request = DistillSelectionResumeRequest(
                                        expectedSeq = work.seq,
                                        resendUnconfirmed = true,
                                        selectorModelOverride = selectorModelDraft.takeIf { showModelSwitcher },
                                        distillModelOverride = distillModelDraft.takeIf { showModelSwitcher },
                                    ),
                                )
                                if (res is DistillSelectionActionResult.Updated) {
                                    showModelSwitcher = false
                                }
                                res
                            }
                        },
                        onDismiss = { showUnconfirmedDialog = false },
                        modifier = Modifier.weight(1f),
                    )
                } else if (showRefineQueryDialog) {
                    RefineQueryPanel(
                        initialGeneralQuery = work.generalQuery,
                        initialBlockQueries = work.blockQueries,
                        targetBlocks = targetBlocks,
                        busy = actionBusy,
                        onSubmit = { nextGeneral, nextBlockMap ->
                            launchAction {
                                val res = selectionService.updateQueryAndSearch(
                                    workId = work.workId,
                                    request = DistillSelectionUpdateQueryRequest(
                                        expectedSeq = work.seq,
                                        generalQuery = nextGeneral,
                                        blockQueries = nextBlockMap,
                                    ),
                                )
                                if (res is DistillSelectionActionResult.Updated) {
                                    showRefineQueryDialog = false
                                    activeTab = SelectionWorkTab.OVERVIEW
                                }
                                res
                            }
                        },
                        onDismiss = { showRefineQueryDialog = false },
                        modifier = Modifier.weight(1f),
                    )
                } else if (showReuseDialog) {
                    ReuseSelectionPanel(
                        report = reuseReport,
                        loading = reuseLoading,
                        busy = actionBusy,
                        onConfirmReuse = { handleConfirmReuse(work) },
                        onDismiss = { showReuseDialog = false },
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    // Work view tabs: Overview / Candidates (ReviewPanel) / Trace
                    val tabItems = listOf(
                        SelectionWorkTab.OVERVIEW to stringResource(R.string.distill_selection_tab_overview),
                        SelectionWorkTab.CANDIDATES to stringResource(
                            R.string.distill_selection_tab_candidates,
                            work.candidates.size,
                        ),
                        SelectionWorkTab.TRACE to stringResource(R.string.distill_selection_tab_trace),
                    )
                    DistillFlatSegmentedBar(
                        labels = tabItems.map { it.second },
                        selectedIndex = tabItems.indexOfFirst { it.first == activeTab }.coerceAtLeast(0),
                        itemTestTags = tabItems.map { "distill_selection_tab_${it.first.name.lowercase()}" },
                        onSelect = { idx -> activeTab = tabItems[idx].first },
                        modifier = Modifier
                            .padding(horizontal = AppSpacing.md, vertical = 6.dp)
                            .testTag("distill_selection_work_tabs"),
                    )

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        when (activeTab) {
                            SelectionWorkTab.OVERVIEW -> {
                                DistillAiSelectionOverviewPanel(
                                    state = work,
                                    targetBlocks = targetBlocks,
                                    settings = settings,
                                    actionBusy = actionBusy,
                                    showModelSwitcher = showModelSwitcher,
                                    onToggleModelSwitcher = { open ->
                                        showModelSwitcher = open
                                        if (open) {
                                            if (selectorModelDraft == null) {
                                                selectorModelDraft = work.selectorModel.normalizeOrNull()
                                            }
                                            if (distillModelDraft == null) {
                                                distillModelDraft = work.distillModel.normalizeOrNull()
                                            }
                                        }
                                    },
                                    selectorModelDraft = selectorModelDraft,
                                    onSelectorModelDraftChange = { selectorModelDraft = it },
                                    distillModelDraft = distillModelDraft,
                                    onDistillModelDraftChange = { distillModelDraft = it },
                                    onPause = {
                                        launchAction { selectionService.pause(work.workId, work.seq) }
                                    },
                                    onStop = {
                                        launchAction { selectionService.stop(work.workId, work.seq) }
                                    },
                                    onResume = {
                                        launchAction {
                                            selectionService.resume(
                                                workId = work.workId,
                                                request = DistillSelectionResumeRequest(expectedSeq = work.seq),
                                            )
                                        }
                                    },
                                    onApplyModelAndResume = {
                                        val isUnconfirmed = work.status == DistillSelectionStatus.NEEDS_VERIFICATION
                                        if (isUnconfirmed) {
                                            showUnconfirmedDialog = true
                                        } else {
                                            launchAction {
                                                val res = selectionService.resume(
                                                    workId = work.workId,
                                                    request = DistillSelectionResumeRequest(
                                                        expectedSeq = work.seq,
                                                        selectorModelOverride = selectorModelDraft,
                                                        distillModelOverride = distillModelDraft,
                                                    ),
                                                )
                                                if (res is DistillSelectionActionResult.Updated) {
                                                    showModelSwitcher = false
                                                }
                                                res
                                            }
                                        }
                                    },
                                    onRetryNonStream = {
                                        val isReadingStage = work.phase == DistillSelectionPhase.READING
                                        launchAction {
                                            selectionService.resume(
                                                workId = work.workId,
                                                request = DistillSelectionResumeRequest(
                                                    expectedSeq = work.seq,
                                                    selectorModelOverride = if (!isReadingStage) {
                                                        work.selectorModel.copy(streamOverride = false)
                                                    } else null,
                                                    distillModelOverride = if (isReadingStage) {
                                                        work.distillModel.copy(streamOverride = false)
                                                    } else null,
                                                ),
                                            )
                                        }
                                    },
                                    onRequestResendUnconfirmed = { showUnconfirmedDialog = true },
                                    onSkipUnconfirmed = {
                                        launchAction {
                                            selectionService.resume(
                                                workId = work.workId,
                                                request = DistillSelectionResumeRequest(
                                                    expectedSeq = work.seq,
                                                    skipUnconfirmed = true,
                                                    selectorModelOverride = selectorModelDraft.takeIf { showModelSwitcher },
                                                    distillModelOverride = distillModelDraft.takeIf { showModelSwitcher },
                                                ),
                                            )
                                        }
                                    },
                                    onProceedWithCurrent = {
                                        launchAction {
                                            preExistingHandedOffWorkIds.remove(work.workId)
                                            selectionService.proceedWithCurrent(
                                                workId = work.workId,
                                                request = DistillSelectionProceedRequest(
                                                    expectedSeq = work.seq,
                                                    autoHandoff = true,
                                                ),
                                            )
                                        }
                                    },
                                    onStartExtractionReady = {
                                        if (manualStartTriggeredWorkIds.add(work.workId)) {
                                            onStartExtractionWithWork(work.workId)
                                        }
                                    },
                                    onRetryHandoff = {
                                        launchAction {
                                            val refreshedRev = if (work.errorCode == DistillErrorCodes.STYLE_REVISION_CONFLICT) {
                                                onFlushBeforeStart()?.styleRevision
                                            } else {
                                                null
                                            }
                                            preExistingHandedOffWorkIds.remove(work.workId)
                                            selectionService.proceedWithCurrent(
                                                workId = work.workId,
                                                request = DistillSelectionProceedRequest(
                                                    expectedSeq = work.seq,
                                                    baseStyleRevision = refreshedRev,
                                                    autoHandoff = true,
                                                ),
                                            )
                                        }
                                    },
                                    onOpenDownstreamJob = { jobId, targetStyleId ->
                                        onDownstreamJobStarted(jobId, targetStyleId)
                                    },
                                    onOpenReviewTab = { activeTab = SelectionWorkTab.CANDIDATES },
                                    onOpenRefineQuery = { showRefineQueryDialog = true },
                                    onCheckReuse = { handleOpenReuseCheck(work.workId) },
                                    onOpenProviders = onOpenProviders,
                                )
                            }

                            SelectionWorkTab.CANDIDATES -> {
                                DistillSelectionReviewPanel(
                                    state = work,
                                    selectionService = selectionService,
                                    onResult = ::handleActionResult,
                                    onCopyText = onCopyText,
                                    onShowMessage = onShowMessage,
                                    targetBlocks = targetBlocks,
                                    materials = materials,
                                    modifier = Modifier.fillMaxSize(),
                                    topContent = if (work.status == DistillSelectionStatus.NEEDS_INPUT) {
                                        {
                                            NeedsInputCalloutCard(
                                                state = work,
                                                targetBlocks = targetBlocks,
                                                actionBusy = actionBusy,
                                                onOpenRefineQuery = { showRefineQueryDialog = true },
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                )
                            }

                            SelectionWorkTab.TRACE -> {
                                DistillAiSelectionTracePanel(
                                    state = work,
                                    targetBlocks = targetBlocks,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

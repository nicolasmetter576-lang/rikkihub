package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Share01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillAgyNotices
import me.rerere.rikkihub.data.distill.DistillBatchStatus
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillJobUsage
import me.rerere.rikkihub.data.distill.DistillMarkdownPlan
import me.rerere.rikkihub.data.distill.DistillMarkdownPrepareResult
import me.rerere.rikkihub.data.distill.DistillMarkdownScope
import me.rerere.rikkihub.data.distill.DistillMarkdownService
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialRestoreResult
import me.rerere.rikkihub.data.distill.DistillMaterialService
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillReceiptStatus
import me.rerere.rikkihub.data.distill.DistillRefineActionResult
import me.rerere.rikkihub.data.distill.DistillRefineBatch
import me.rerere.rikkihub.data.distill.DistillRefineBulkActionParams
import me.rerere.rikkihub.data.distill.DistillRefineCategory
import me.rerere.rikkihub.data.distill.DistillRefineControlParams
import me.rerere.rikkihub.data.distill.DistillRefineErrorCodes
import me.rerere.rikkihub.data.distill.DistillRefineEstimate
import me.rerere.rikkihub.data.distill.DistillRefineEstimateParams
import me.rerere.rikkihub.data.distill.DistillRefineItem
import me.rerere.rikkihub.data.distill.DistillRefineItemActionParams
import me.rerere.rikkihub.data.distill.DistillRefineItemDecision
import me.rerere.rikkihub.data.distill.DistillRefineMode
import me.rerere.rikkihub.data.distill.DistillRefineRestoreParams
import me.rerere.rikkihub.data.distill.DistillRefineResumeParams
import me.rerere.rikkihub.data.distill.DistillRefineScope
import me.rerere.rikkihub.data.distill.DistillRefineService
import me.rerere.rikkihub.data.distill.DistillRefineStartParams
import me.rerere.rikkihub.data.distill.DistillRefineStartResult
import me.rerere.rikkihub.data.distill.DistillRefineStatus
import me.rerere.rikkihub.data.distill.DistillRefineWork
import me.rerere.rikkihub.data.distill.DistillTransportMode
import me.rerere.rikkihub.data.distill.DistillUsageState
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.text.NumberFormat
import kotlin.uuid.Uuid

private const val EXPORT_PREVIEW_MAX_BYTES = 24 * 1024

private enum class RefineItemFilter {
    ALL,
    PENDING,
    ACCEPTED,
    IGNORED,
    MARK_ONLY,
}

private sealed interface ExportPreviewState {
    data object Loading : ExportPreviewState
    data object TextUnavailable : ExportPreviewState
    data object EmptySelection : ExportPreviewState
    data object Failed : ExportPreviewState
    data class Ready(
        val plan: DistillMarkdownPlan,
        val previewText: String,
        val truncated: Boolean,
    ) : ExportPreviewState
}

private data class PendingUnconfirmedResume(
    val workId: String,
    val expectedSeq: Long,
    val unconfirmedCount: Int,
    val modelOverride: DistillModelSelection?,
    val streamOverride: Boolean?,
)

private data class PendingForceRestore(
    val workId: String?,
    val latestRevision: Long,
    val latestSeq: Long?,
)

@Composable
internal fun DistillMarkdownRefineSheet(
    styleId: String,
    material: DistillMaterial,
    selectedSectionIndices: Set<Int>,
    initialMode: DistillMarkdownRefineMode,
    settings: Settings,
    defaultModel: DistillModelSelection?,
    onSaveMarkdownDocument: (
        plan: DistillMarkdownPlan,
        onResult: (saved: Boolean) -> Unit,
    ) -> Unit,
    onShareMarkdownDocument: (
        plan: DistillMarkdownPlan,
        onResult: (shared: Boolean) -> Unit,
    ) -> Unit,
    onMaterialUpdated: (DistillMaterial) -> Unit,
    onOpenProviders: () -> Unit,
    onCopyText: (String) -> Unit,
    onShowMessage: (text: String, isError: Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    refineService: DistillRefineService = koinInject(),
    materialService: DistillMaterialService = koinInject(),
    markdownService: DistillMarkdownService = koinInject(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var activeTab by remember(material.id, initialMode) { mutableStateOf(initialMode) }

    // ---- Export tab state (strictly local, zero AI calls) ----
    var exportScope by remember(material.id) { mutableStateOf(DistillMarkdownScope.ALL) }
    var exportPreview by remember(material.id) { mutableStateOf<ExportPreviewState>(ExportPreviewState.Loading) }
    var exportBusy by remember(material.id) { mutableStateOf(false) }
    var exportSavedRecently by remember(material.id) { mutableStateOf(false) }

    // ---- AI Refine tab state ----
    var refineMode by remember(material.id) { mutableStateOf(DistillRefineMode.SUSPECTS) }
    var refineScope by remember(material.id) { mutableStateOf(DistillRefineScope.ALL) }
    var refineModelOverride by remember(material.id) { mutableStateOf<DistillModelSelection?>(null) }
    var showConfigModelPicker by remember(material.id) { mutableStateOf(false) }
    var estimate by remember(material.id) { mutableStateOf<DistillRefineEstimate?>(null) }
    var estimateLoading by remember(material.id) { mutableStateOf(false) }
    var estimateNonce by remember(material.id) { mutableLongStateOf(0L) }

    var selectedWorkId by remember(material.id) { mutableStateOf<String?>(null) }
    var creatingNewPass by remember(material.id) { mutableStateOf(false) }
    var refineBusy by remember(material.id) { mutableStateOf(false) }
    var itemFilter by remember(material.id) { mutableStateOf(RefineItemFilter.ALL) }
    var batchesExpanded by remember(material.id) { mutableStateOf(false) }
    var rejectedExpanded by remember(material.id) { mutableStateOf(false) }
    var showResumeModelPicker by remember(material.id) { mutableStateOf(false) }
    var resumeModelOverride by remember(material.id) { mutableStateOf<DistillModelSelection?>(null) }

    var pendingUnconfirmedResume by remember(material.id) { mutableStateOf<PendingUnconfirmedResume?>(null) }
    var pendingForceRestore by remember(material.id) { mutableStateOf<PendingForceRestore?>(null) }

    // Reconcile orphaned works once on open (never auto-resends).
    LaunchedEffect(refineService) {
        runCatching { refineService.reconcileOrphanedWork() }
    }

    // Observe all refine works for this material (supports re-entry & cross-device takeover).
    val materialWorksFlow = remember(refineService, styleId, material.id) {
        refineService.observeForStyle(styleId = styleId, materialId = material.id, includeItems = false)
    }
    val materialWorks by materialWorksFlow.collectAsStateWithLifecycle(initialValue = emptyList())

    // Auto-select active work or latest work when entering or when another device starts an active run.
    LaunchedEffect(material.id, materialWorks, creatingNewPass) {
        val activeRun = materialWorks.firstOrNull { it.status.isActive }
        if (activeRun != null) {
            selectedWorkId = activeRun.id
            creatingNewPass = false
            return@LaunchedEffect
        }
        if (creatingNewPass) return@LaunchedEffect
        val currentStillExists = selectedWorkId != null && materialWorks.any { it.id == selectedWorkId }
        if (!currentStillExists) {
            selectedWorkId = materialWorks.maxByOrNull { it.updatedAt }?.id
        }
    }

    val activeWorkId = if (creatingNewPass) null else selectedWorkId
    val observedWorkFlow = remember(refineService, activeWorkId) {
        if (activeWorkId != null) {
            refineService.observe(activeWorkId, includeItems = true)
        } else {
            flowOf(null)
        }
    }
    val observedWork by observedWorkFlow.collectAsStateWithLifecycle(initialValue = null)

    // Auto-expand in-place model switcher when the current run failed due to a model/provider error.
    LaunchedEffect(observedWork?.id, observedWork?.status, observedWork?.errorCode) {
        val work = observedWork ?: return@LaunchedEffect
        if (work.status.canResume && isRefineModelError(work.errorCode)) {
            showResumeModelPicker = true
            if (resumeModelOverride == null) {
                resumeModelOverride = work.modelSelection.normalizeOrNull()
            }
        }
    }

    // Load local Markdown export preview whenever export inputs or material revision change.
    LaunchedEffect(
        activeTab,
        material.id,
        material.revision,
        material.textAvailable,
        exportScope,
        selectedSectionIndices,
    ) {
        if (activeTab != DistillMarkdownRefineMode.EXPORT) return@LaunchedEffect
        exportSavedRecently = false
        if (!material.textAvailable) {
            exportPreview = ExportPreviewState.TextUnavailable
            return@LaunchedEffect
        }
        if (exportScope == DistillMarkdownScope.SELECTED && selectedSectionIndices.isEmpty()) {
            exportPreview = ExportPreviewState.EmptySelection
            return@LaunchedEffect
        }
        exportPreview = ExportPreviewState.Loading
        exportPreview = loadExportPreview(markdownService, material.id, exportScope)
    }

    // Load local AI refine estimate whenever config view is shown or inputs change (zero AI calls).
    LaunchedEffect(
        activeTab,
        activeWorkId,
        material.id,
        material.revision,
        material.textAvailable,
        refineMode,
        refineScope,
        refineModelOverride,
        selectedSectionIndices,
        estimateNonce,
    ) {
        if (activeTab != DistillMarkdownRefineMode.REFINE || activeWorkId != null) return@LaunchedEffect
        if (!material.textAvailable) {
            estimate = null
            estimateLoading = false
            return@LaunchedEffect
        }
        estimateLoading = true
        estimate = runCatching {
            refineService.estimate(
                DistillRefineEstimateParams(
                    styleId = styleId,
                    materialId = material.id,
                    mode = refineMode,
                    scope = refineScope,
                    modelOverride = refineModelOverride,
                ),
            )
        }.getOrNull()
        estimateLoading = false
    }

    fun handleStartRefine() {
        if (refineBusy) return
        refineBusy = true
        scope.launch {
            try {
                val result = refineService.start(
                    DistillRefineStartParams(
                        operationId = Uuid.random().toString(),
                        styleId = styleId,
                        materialId = material.id,
                        baseRevision = material.revision,
                        mode = refineMode,
                        scope = refineScope,
                        modelOverride = refineModelOverride,
                    ),
                )
                when (result) {
                    is DistillRefineStartResult.Accepted -> {
                        selectedWorkId = result.work.id
                        creatingNewPass = false
                        itemFilter = RefineItemFilter.ALL
                    }
                    is DistillRefineStartResult.Rejected -> {
                        if (result.activeWork != null &&
                            (result.errorCode == DistillErrorCodes.JOB_ALREADY_ACTIVE ||
                                result.errorCode == DistillRefineErrorCodes.WORK_ACTIVE)
                        ) {
                            selectedWorkId = result.activeWork.id
                            creatingNewPass = false
                            onShowMessage(
                                context.getString(R.string.distill_refine_error_work_active),
                                false,
                            )
                        } else if (result.errorCode == DistillRefineErrorCodes.MATERIAL_REVISION_CONFLICT) {
                            estimateNonce++
                            onShowMessage(
                                context.getString(R.string.distill_refine_conflict_updated),
                                true,
                            )
                        } else {
                            onShowMessage(
                                context.getString(refineErrorLabelRes(result.errorCode)),
                                true,
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                refineBusy = false
            }
        }
    }

    fun handlePause(work: DistillRefineWork) {
        if (refineBusy) return
        refineBusy = true
        scope.launch {
            try {
                when (
                    val result = refineService.pause(
                        workId = work.id,
                        params = DistillRefineControlParams(expectedSeq = work.seq),
                    )
                ) {
                    is DistillRefineActionResult.Updated -> {
                        result.material?.let(onMaterialUpdated)
                    }
                    is DistillRefineActionResult.Conflict -> {
                        result.currentMaterial?.let(onMaterialUpdated)
                        onShowMessage(context.getString(R.string.distill_refine_conflict_updated), true)
                    }
                    is DistillRefineActionResult.Rejected -> {
                        onShowMessage(context.getString(refineErrorLabelRes(result.errorCode)), true)
                    }
                    is DistillRefineActionResult.NotFound -> {
                        selectedWorkId = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                refineBusy = false
            }
        }
    }

    fun handleStop(work: DistillRefineWork) {
        if (refineBusy) return
        refineBusy = true
        scope.launch {
            try {
                when (
                    val result = refineService.stop(
                        workId = work.id,
                        params = DistillRefineControlParams(expectedSeq = work.seq),
                    )
                ) {
                    is DistillRefineActionResult.Updated -> {
                        result.material?.let(onMaterialUpdated)
                    }
                    is DistillRefineActionResult.Conflict -> {
                        result.currentMaterial?.let(onMaterialUpdated)
                        onShowMessage(context.getString(R.string.distill_refine_conflict_updated), true)
                    }
                    is DistillRefineActionResult.Rejected -> {
                        onShowMessage(context.getString(refineErrorLabelRes(result.errorCode)), true)
                    }
                    is DistillRefineActionResult.NotFound -> {
                        selectedWorkId = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                refineBusy = false
            }
        }
    }

    fun executeResume(
        workId: String,
        expectedSeq: Long,
        modelOverride: DistillModelSelection?,
        streamOverride: Boolean?,
        resendUnconfirmed: Boolean,
        knownUnconfirmedCount: Int,
    ) {
        if (refineBusy) return
        refineBusy = true
        scope.launch {
            try {
                val result = refineService.resume(
                    workId = workId,
                    params = DistillRefineResumeParams(
                        expectedSeq = expectedSeq,
                        modelOverride = modelOverride,
                        streamOverride = streamOverride,
                        resendUnconfirmed = resendUnconfirmed,
                    ),
                )
                when (result) {
                    is DistillRefineActionResult.Updated -> {
                        showResumeModelPicker = false
                        result.material?.let(onMaterialUpdated)
                    }
                    is DistillRefineActionResult.Conflict -> {
                        result.currentMaterial?.let(onMaterialUpdated)
                        onShowMessage(context.getString(R.string.distill_refine_conflict_updated), true)
                    }
                    is DistillRefineActionResult.Rejected -> {
                        if (result.errorCode == DistillErrorCodes.BATCH_UNCONFIRMED && !resendUnconfirmed) {
                            val latestWork = result.work
                            val count = latestWork?.batches?.count { it.status == DistillBatchStatus.UNCONFIRMED }
                                ?.takeIf { it > 0 } ?: knownUnconfirmedCount.coerceAtLeast(1)
                            pendingUnconfirmedResume = PendingUnconfirmedResume(
                                workId = workId,
                                expectedSeq = latestWork?.seq ?: expectedSeq,
                                unconfirmedCount = count,
                                modelOverride = modelOverride,
                                streamOverride = streamOverride,
                            )
                        } else {
                            if (isRefineModelError(result.errorCode)) {
                                showResumeModelPicker = true
                            }
                            onShowMessage(context.getString(refineErrorLabelRes(result.errorCode)), true)
                        }
                    }
                    is DistillRefineActionResult.NotFound -> {
                        selectedWorkId = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                refineBusy = false
            }
        }
    }

    fun requestResume(
        work: DistillRefineWork,
        modelOverride: DistillModelSelection? = null,
        streamOverride: Boolean? = null,
    ) {
        val unconfirmedCount = work.batches.count { it.status == DistillBatchStatus.UNCONFIRMED }
        if (work.hasUnconfirmedBatch || unconfirmedCount > 0) {
            pendingUnconfirmedResume = PendingUnconfirmedResume(
                workId = work.id,
                expectedSeq = work.seq,
                unconfirmedCount = unconfirmedCount.coerceAtLeast(1),
                modelOverride = modelOverride,
                streamOverride = streamOverride,
            )
        } else {
            executeResume(
                workId = work.id,
                expectedSeq = work.seq,
                modelOverride = modelOverride,
                streamOverride = streamOverride,
                resendUnconfirmed = false,
                knownUnconfirmedCount = 0,
            )
        }
    }

    fun handleApplyItem(work: DistillRefineWork, item: DistillRefineItem, decision: DistillRefineItemDecision) {
        if (refineBusy) return
        refineBusy = true
        scope.launch {
            try {
                val result = refineService.applyItem(
                    workId = work.id,
                    params = DistillRefineItemActionParams(
                        itemId = item.id,
                        decision = decision,
                        baseRevision = material.revision,
                        expectedSeq = work.seq,
                    ),
                )
                when (result) {
                    is DistillRefineActionResult.Updated -> {
                        if (result.material != null) {
                            onMaterialUpdated(result.material)
                            onShowMessage(context.getString(R.string.distill_refine_applied_toast), false)
                        }
                    }
                    is DistillRefineActionResult.Conflict -> {
                        result.currentMaterial?.let(onMaterialUpdated)
                        onShowMessage(context.getString(R.string.distill_refine_conflict_updated), true)
                    }
                    is DistillRefineActionResult.Rejected -> {
                        onShowMessage(context.getString(refineErrorLabelRes(result.errorCode)), true)
                    }
                    is DistillRefineActionResult.NotFound -> {
                        selectedWorkId = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                refineBusy = false
            }
        }
    }

    fun handleApplyAll(work: DistillRefineWork, decision: DistillRefineItemDecision, pendingCount: Int) {
        if (refineBusy) return
        refineBusy = true
        scope.launch {
            try {
                val result = refineService.applyAll(
                    workId = work.id,
                    params = DistillRefineBulkActionParams(
                        decision = decision,
                        includeDecided = false,
                        baseRevision = material.revision,
                        expectedSeq = work.seq,
                    ),
                )
                when (result) {
                    is DistillRefineActionResult.Updated -> {
                        result.material?.let(onMaterialUpdated)
                        val msg = if (decision == DistillRefineItemDecision.ACCEPTED) {
                            context.getString(R.string.distill_refine_bulk_accepted_toast, pendingCount)
                        } else {
                            context.getString(R.string.distill_refine_bulk_ignored_toast)
                        }
                        onShowMessage(msg, false)
                    }
                    is DistillRefineActionResult.Conflict -> {
                        result.currentMaterial?.let(onMaterialUpdated)
                        onShowMessage(context.getString(R.string.distill_refine_conflict_updated), true)
                    }
                    is DistillRefineActionResult.Rejected -> {
                        onShowMessage(context.getString(refineErrorLabelRes(result.errorCode)), true)
                    }
                    is DistillRefineActionResult.NotFound -> {
                        selectedWorkId = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                refineBusy = false
            }
        }
    }

    fun executeRestore(
        workId: String?,
        baseRevision: Long,
        expectedSeq: Long?,
        forceOverwrite: Boolean,
    ) {
        if (refineBusy) return
        refineBusy = true
        scope.launch {
            try {
                if (workId != null) {
                    val result = refineService.restoreOriginal(
                        workId = workId,
                        params = DistillRefineRestoreParams(
                            baseRevision = baseRevision,
                            expectedSeq = expectedSeq,
                            forceOverwrite = forceOverwrite,
                        ),
                    )
                    when (result) {
                        is DistillRefineActionResult.Updated -> {
                            result.material?.let(onMaterialUpdated)
                            onShowMessage(context.getString(R.string.distill_refine_restore_success), false)
                        }
                        is DistillRefineActionResult.Conflict -> {
                            result.currentMaterial?.let(onMaterialUpdated)
                            if ((result.hasSubsequentEdits ||
                                    result.errorCode == DistillRefineErrorCodes.SUBSEQUENT_EDITS_CONFLICT) &&
                                !forceOverwrite
                            ) {
                                pendingForceRestore = PendingForceRestore(
                                    workId = workId,
                                    latestRevision = result.currentMaterial?.revision ?: baseRevision,
                                    latestSeq = result.work?.seq ?: expectedSeq,
                                )
                            } else {
                                onShowMessage(context.getString(R.string.distill_refine_conflict_updated), true)
                            }
                        }
                        is DistillRefineActionResult.Rejected -> {
                            onShowMessage(context.getString(refineErrorLabelRes(result.errorCode)), true)
                        }
                        is DistillRefineActionResult.NotFound -> {
                            selectedWorkId = null
                        }
                    }
                } else {
                    when (
                        val restored = materialService.restorePreRefine(
                            materialId = material.id,
                            baseRevision = baseRevision,
                            force = forceOverwrite,
                        )
                    ) {
                        is DistillMaterialRestoreResult.Restored -> {
                            onMaterialUpdated(restored.material)
                            estimateNonce++
                            onShowMessage(context.getString(R.string.distill_refine_restore_success), false)
                        }
                        is DistillMaterialRestoreResult.Conflict -> {
                            onMaterialUpdated(restored.current)
                            if (restored.hasSubsequentEdits && !forceOverwrite) {
                                pendingForceRestore = PendingForceRestore(
                                    workId = null,
                                    latestRevision = restored.current.revision,
                                    latestSeq = null,
                                )
                            } else {
                                onShowMessage(context.getString(R.string.distill_refine_conflict_updated), true)
                            }
                        }
                        DistillMaterialRestoreResult.NoBackup -> {
                            onShowMessage(context.getString(R.string.distill_refine_error_nothing_to_restore), true)
                        }
                        DistillMaterialRestoreResult.BackupFileMissing -> {
                            onShowMessage(context.getString(R.string.distill_refine_text_unavailable), true)
                        }
                        DistillMaterialRestoreResult.NotFound -> {
                            onShowMessage(context.getString(R.string.distill_job_error_generic), true)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(context.getString(R.string.distill_job_error_generic), true)
            } finally {
                refineBusy = false
            }
        }
    }

    fun triggerMarkdownHostExport(isShare: Boolean) {
        if (exportBusy) return
        exportBusy = true
        exportSavedRecently = false
        scope.launch {
            try {
                when (val prepared = markdownService.prepare(material.id, exportScope)) {
                    is DistillMarkdownPrepareResult.NotFound -> {
                        exportBusy = false
                        onShowMessage(context.getString(R.string.distill_job_error_generic), true)
                    }
                    is DistillMarkdownPrepareResult.TextUnavailable -> {
                        exportBusy = false
                        onShowMessage(context.getString(R.string.distill_refine_text_unavailable), true)
                    }
                    is DistillMarkdownPrepareResult.EmptySelection -> {
                        exportBusy = false
                        onShowMessage(context.getString(R.string.distill_refine_export_empty_selection), true)
                    }
                    is DistillMarkdownPrepareResult.Ready -> {
                        val plan = prepared.plan
                        if (isShare) {
                            onShareMarkdownDocument(plan) { _ ->
                                exportBusy = false
                            }
                        } else {
                            onSaveMarkdownDocument(plan) { saved ->
                                exportBusy = false
                                exportSavedRecently = saved
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                exportBusy = false
                throw e
            } catch (_: Throwable) {
                exportBusy = false
                onShowMessage(context.getString(R.string.distill_refine_export_preview_failed), true)
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f)
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("distill_markdown_refine_sheet"),
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.md, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = material.title.ifBlank { material.fileName },
                                style = MaterialTheme.typography.compactSheetTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (material.preRefineAvailable) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_refine_refined_badge),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text = "${material.format.uppercase()} · ${formatBookChars(context, material.charLength)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(36.dp).testTag("distill_markdown_refine_close"),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.distill_close),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                // Mode switcher (Export / AI Refine)
                val tabOptions = listOf(
                    DistillMarkdownRefineMode.EXPORT to R.string.distill_refine_tab_export,
                    DistillMarkdownRefineMode.REFINE to R.string.distill_refine_tab_ai,
                )
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.md, vertical = 6.dp)
                        .testTag("distill_markdown_refine_tabs"),
                ) {
                    tabOptions.forEachIndexed { index, (tab, labelRes) ->
                        SegmentedButton(
                            selected = activeTab == tab,
                            onClick = { activeTab = tab },
                            shape = segmentShape(index, tabOptions.size),
                            modifier = Modifier.testTag("distill_markdown_refine_tab_${tab.name.lowercase()}"),
                        ) {
                            Text(
                                text = stringResource(labelRes),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                val pendingUnconfirmed = pendingUnconfirmedResume
                val pendingRestore = pendingForceRestore
                BackHandler(enabled = pendingUnconfirmed != null || pendingRestore != null) {
                    pendingUnconfirmedResume = null
                    pendingForceRestore = null
                }

                if (pendingUnconfirmed != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(AppSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_refine_unconfirmed_dialog_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(
                                R.string.distill_refine_unconfirmed_dialog_body,
                                pendingUnconfirmed.unconfirmedCount,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { pendingUnconfirmedResume = null },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.distill_cancel))
                            }
                            Button(
                                onClick = {
                                    pendingUnconfirmedResume = null
                                    executeResume(
                                        workId = pendingUnconfirmed.workId,
                                        expectedSeq = pendingUnconfirmed.expectedSeq,
                                        modelOverride = pendingUnconfirmed.modelOverride,
                                        streamOverride = pendingUnconfirmed.streamOverride,
                                        resendUnconfirmed = true,
                                        knownUnconfirmedCount = pendingUnconfirmed.unconfirmedCount,
                                    )
                                },
                                modifier = Modifier.weight(1f).testTag("distill_refine_unconfirmed_confirm"),
                            ) {
                                Text(stringResource(R.string.distill_refine_unconfirmed_confirm))
                            }
                        }
                    }
                } else if (pendingRestore != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(AppSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_refine_restore_conflict_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(R.string.distill_refine_restore_conflict_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    pendingForceRestore = null
                                    executeRestore(
                                        workId = pendingRestore.workId,
                                        baseRevision = pendingRestore.latestRevision,
                                        expectedSeq = pendingRestore.latestSeq,
                                        forceOverwrite = true,
                                    )
                                },
                                modifier = Modifier.weight(1f).testTag("distill_refine_restore_force"),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_refine_restore_force),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            Button(
                                onClick = { pendingForceRestore = null },
                                modifier = Modifier.weight(1f).testTag("distill_refine_restore_keep_newer"),
                            ) {
                                Text(stringResource(R.string.distill_refine_restore_keep_newer))
                            }
                        }
                    }
                } else if (!material.textAvailable) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(AppSpacing.md),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        RefineNoticeBanner(
                            text = stringResource(R.string.distill_refine_text_unavailable),
                            isError = true,
                            isWarning = false,
                            tag = "distill_refine_text_unavailable",
                        )
                    }
                } else if (activeTab == DistillMarkdownRefineMode.EXPORT) {
                    MarkdownExportTabContent(
                        material = material,
                        selectedSectionIndices = selectedSectionIndices,
                        exportScope = exportScope,
                        onExportScopeChange = { exportScope = it },
                        previewState = exportPreview,
                        exportBusy = exportBusy,
                        savedRecently = exportSavedRecently,
                        onSave = { triggerMarkdownHostExport(isShare = false) },
                        onShare = { triggerMarkdownHostExport(isShare = true) },
                        onCopyPreview = { text -> onCopyText(text) },
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    AiRefineTabContent(
                        material = material,
                        selectedSectionCount = selectedSectionIndices.size,
                        settings = settings,
                        defaultModel = defaultModel,
                        materialWorks = materialWorks,
                        observedWork = observedWork,
                        creatingNewPass = creatingNewPass,
                        refineMode = refineMode,
                        onRefineModeChange = { refineMode = it },
                        refineScope = refineScope,
                        onRefineScopeChange = { refineScope = it },
                        refineModelOverride = refineModelOverride,
                        onRefineModelOverrideChange = { refineModelOverride = it },
                        showConfigModelPicker = showConfigModelPicker,
                        onToggleConfigModelPicker = { showConfigModelPicker = !showConfigModelPicker },
                        estimate = estimate,
                        estimateLoading = estimateLoading,
                        refineBusy = refineBusy,
                        itemFilter = itemFilter,
                        onItemFilterChange = { itemFilter = it },
                        batchesExpanded = batchesExpanded,
                        onToggleBatchesExpanded = { batchesExpanded = !batchesExpanded },
                        rejectedExpanded = rejectedExpanded,
                        onToggleRejectedExpanded = { rejectedExpanded = !rejectedExpanded },
                        showResumeModelPicker = showResumeModelPicker,
                        onToggleResumeModelPicker = { showResumeModelPicker = !showResumeModelPicker },
                        resumeModelOverride = resumeModelOverride,
                        onResumeModelOverrideChange = { resumeModelOverride = it },
                        onSelectWork = { workId ->
                            selectedWorkId = workId
                            creatingNewPass = false
                            itemFilter = RefineItemFilter.ALL
                        },
                        onEnterNewPass = {
                            creatingNewPass = true
                            estimateNonce++
                        },
                        onBackToLatestWork = {
                            creatingNewPass = false
                            if (selectedWorkId == null) {
                                selectedWorkId = materialWorks.maxByOrNull { it.updatedAt }?.id
                            }
                        },
                        onStartRefine = ::handleStartRefine,
                        onPause = ::handlePause,
                        onStop = ::handleStop,
                        onResume = { work, modelOverride, streamOverride ->
                            requestResume(work, modelOverride, streamOverride)
                        },
                        onApplyItem = ::handleApplyItem,
                        onApplyAll = ::handleApplyAll,
                        onRestoreOriginal = { work ->
                            executeRestore(
                                workId = work?.id,
                                baseRevision = material.revision,
                                expectedSeq = work?.seq,
                                forceOverwrite = false,
                            )
                        },
                        onCopyText = onCopyText,
                        onOpenProviders = onOpenProviders,
                        onShowMessage = onShowMessage,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

// ============================================================================
// Mode 1: Export to Markdown (100% local, zero AI calls)
// ============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MarkdownExportTabContent(
    material: DistillMaterial,
    selectedSectionIndices: Set<Int>,
    exportScope: DistillMarkdownScope,
    onExportScopeChange: (DistillMarkdownScope) -> Unit,
    previewState: ExportPreviewState,
    exportBusy: Boolean,
    savedRecently: Boolean,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onCopyPreview: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val readyPreview = previewState as? ExportPreviewState.Ready
    val canExport = readyPreview != null && !exportBusy

    LazyColumn(
        modifier = modifier
            .fillMaxWidth()
            .testTag("distill_markdown_export_list"),
        contentPadding = PaddingValues(AppSpacing.md),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (material.preRefineAvailable) {
            item(key = "using_refined") {
                RefineNoticeBanner(
                    text = stringResource(R.string.distill_refine_export_using_refined_hint),
                    isError = false,
                    isWarning = false,
                    tag = "distill_export_using_refined",
                )
            }
        }

        item(key = "export_scope") {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_refine_export_scope_label),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_refine_export_scope_all),
                            selected = exportScope == DistillMarkdownScope.ALL,
                            onClick = { onExportScopeChange(DistillMarkdownScope.ALL) },
                            modifier = Modifier.testTag("distill_export_scope_all"),
                        )
                        CliChoiceChip(
                            label = "${stringResource(R.string.distill_refine_export_scope_selected)} (${selectedSectionIndices.size})",
                            selected = exportScope == DistillMarkdownScope.SELECTED,
                            onClick = { onExportScopeChange(DistillMarkdownScope.SELECTED) },
                            modifier = Modifier.testTag("distill_export_scope_selected"),
                        )
                    }
                    Text(
                        text = stringResource(R.string.distill_refine_export_scope_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (readyPreview != null) {
                        Text(
                            text = stringResource(
                                R.string.distill_refine_export_summary,
                                readyPreview.plan.sectionCount,
                                formatBookChars(context, readyPreview.plan.charCount),
                            ) + " · ${readyPreview.plan.fileName}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("distill_export_summary"),
                        )
                    }
                }
            }
        }

        item(key = "export_actions") {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onSave,
                        enabled = canExport,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        modifier = Modifier.testTag("distill_export_save_btn"),
                    ) {
                        if (exportBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(16.dp))
                        }
                        Text(
                            text = stringResource(
                                if (exportBusy) R.string.distill_refine_export_saving
                                else R.string.distill_refine_export_save,
                            ),
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                    OutlinedButton(
                        onClick = onShare,
                        enabled = canExport,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        modifier = Modifier.testTag("distill_export_share_btn"),
                    ) {
                        Icon(HugeIcons.Share01, null, modifier = Modifier.size(16.dp))
                        Text(
                            text = stringResource(
                                if (exportBusy) R.string.distill_refine_export_sharing
                                else R.string.distill_refine_export_share,
                            ),
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                    if (readyPreview != null) {
                        OutlinedButton(
                            onClick = { onCopyPreview(readyPreview.previewText) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.testTag("distill_export_copy_btn"),
                        ) {
                            Icon(HugeIcons.Copy01, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(
                                    if (readyPreview.truncated) R.string.distill_refine_export_copy_preview
                                    else R.string.distill_refine_export_copy_all,
                                ),
                                modifier = Modifier.padding(start = 5.dp),
                            )
                        }
                    }
                }
                if (savedRecently) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.testTag("distill_export_saved_badge"),
                    ) {
                        Icon(
                            imageVector = HugeIcons.CheckmarkCircle02,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = stringResource(R.string.distill_refine_export_saved_hint),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        item(key = "export_preview") {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_refine_export_preview_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    when (previewState) {
                        ExportPreviewState.Loading -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Text(
                                    text = stringResource(R.string.distill_refine_export_preview_loading),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        ExportPreviewState.TextUnavailable -> {
                            Text(
                                text = stringResource(R.string.distill_refine_text_unavailable),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        ExportPreviewState.EmptySelection -> {
                            Text(
                                text = stringResource(R.string.distill_refine_export_empty_selection),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                        ExportPreviewState.Failed -> {
                            Text(
                                text = stringResource(R.string.distill_refine_export_preview_failed),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        is ExportPreviewState.Ready -> {
                            if (previewState.truncated) {
                                Text(
                                    text = stringResource(R.string.distill_refine_export_preview_truncated),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 100.dp, max = 280.dp)
                                    .testTag("distill_export_preview_box"),
                            ) {
                                SelectionContainer {
                                    Text(
                                        text = previewState.previewText,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .verticalScroll(rememberScrollState())
                                            .padding(10.dp),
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

// ============================================================================
// Mode 2: AI Refine (Estimate -> Run -> Review/Apply -> Restore/Conflict Guard)
// ============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AiRefineTabContent(
    material: DistillMaterial,
    selectedSectionCount: Int,
    settings: Settings,
    defaultModel: DistillModelSelection?,
    materialWorks: List<DistillRefineWork>,
    observedWork: DistillRefineWork?,
    creatingNewPass: Boolean,
    refineMode: DistillRefineMode,
    onRefineModeChange: (DistillRefineMode) -> Unit,
    refineScope: DistillRefineScope,
    onRefineScopeChange: (DistillRefineScope) -> Unit,
    refineModelOverride: DistillModelSelection?,
    onRefineModelOverrideChange: (DistillModelSelection?) -> Unit,
    showConfigModelPicker: Boolean,
    onToggleConfigModelPicker: () -> Unit,
    estimate: DistillRefineEstimate?,
    estimateLoading: Boolean,
    refineBusy: Boolean,
    itemFilter: RefineItemFilter,
    onItemFilterChange: (RefineItemFilter) -> Unit,
    batchesExpanded: Boolean,
    onToggleBatchesExpanded: () -> Unit,
    rejectedExpanded: Boolean,
    onToggleRejectedExpanded: () -> Unit,
    showResumeModelPicker: Boolean,
    onToggleResumeModelPicker: () -> Unit,
    resumeModelOverride: DistillModelSelection?,
    onResumeModelOverrideChange: (DistillModelSelection?) -> Unit,
    onSelectWork: (String) -> Unit,
    onEnterNewPass: () -> Unit,
    onBackToLatestWork: () -> Unit,
    onStartRefine: () -> Unit,
    onPause: (DistillRefineWork) -> Unit,
    onStop: (DistillRefineWork) -> Unit,
    onResume: (DistillRefineWork, DistillModelSelection?, Boolean?) -> Unit,
    onApplyItem: (DistillRefineWork, DistillRefineItem, DistillRefineItemDecision) -> Unit,
    onApplyAll: (DistillRefineWork, DistillRefineItemDecision, Int) -> Unit,
    onRestoreOriginal: (DistillRefineWork?) -> Unit,
    onCopyText: (String) -> Unit,
    onOpenProviders: () -> Unit,
    onShowMessage: (text: String, isError: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val work = if (creatingNewPass) null else observedWork
    val filteredItems = remember(work?.items, itemFilter) {
        val all = work?.items.orEmpty()
        when (itemFilter) {
            RefineItemFilter.ALL -> all
            RefineItemFilter.PENDING -> all.filter { it.decision == DistillRefineItemDecision.PENDING }
            RefineItemFilter.ACCEPTED -> all.filter { it.decision == DistillRefineItemDecision.ACCEPTED }
            RefineItemFilter.IGNORED -> all.filter { it.decision == DistillRefineItemDecision.IGNORED }
            RefineItemFilter.MARK_ONLY -> all.filter { it.markOnly }
        }
    }
    val hasModelError = !estimate?.modelErrorCode.isNullOrBlank()
    val canStart = estimate != null && !estimateLoading && !refineBusy && !estimate.nothingToCheck && !hasModelError
    val busyHint = stringResource(R.string.distill_refine_busy_hint)
    val emptyHint = stringResource(R.string.distill_refine_empty_hint)

    Column(modifier = modifier.fillMaxWidth()) {
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .testTag("distill_refine_list"),
            contentPadding = PaddingValues(AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (material.rangesNeedReview) {
                item(key = "ranges_review") {
                    RefineNoticeBanner(
                        text = stringResource(R.string.distill_refine_ranges_review_hint),
                        isError = false,
                        isWarning = true,
                        tag = "distill_refine_ranges_review_banner",
                    )
                }
            }

            // Historical run switcher / new pass bar when runs exist.
            if (materialWorks.isNotEmpty()) {
                item(key = "work_bar") {
                    RefineWorkHistoryBar(
                        works = materialWorks,
                        selectedWorkId = work?.id,
                        creatingNewPass = creatingNewPass,
                        hasActiveWork = materialWorks.any { it.status.isActive },
                        onSelectWork = onSelectWork,
                        onEnterNewPass = onEnterNewPass,
                        onBackToLatestWork = onBackToLatestWork,
                    )
                }
            }

            if (work == null) {
                // Standalone restore card if book already has pre-refine backup even when starting a new pass.
                if (material.preRefineAvailable) {
                    item(key = "standalone_restore") {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_refine_refined_badge),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                OutlinedButton(
                                    onClick = { onRestoreOriginal(null) },
                                    enabled = !refineBusy,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.testTag("distill_refine_restore_standalone_btn"),
                                ) {
                                    Icon(HugeIcons.ArrowTurnBackward, null, modifier = Modifier.size(15.dp))
                                    Text(
                                        text = stringResource(R.string.distill_refine_restore_btn),
                                        modifier = Modifier.padding(start = 5.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "refine_config") {
                    RefineConfigCard(
                        selectedSectionCount = selectedSectionCount,
                        settings = settings,
                        defaultModel = defaultModel,
                        refineMode = refineMode,
                        onRefineModeChange = onRefineModeChange,
                        refineScope = refineScope,
                        onRefineScopeChange = onRefineScopeChange,
                        modelOverride = refineModelOverride,
                        onModelOverrideChange = onRefineModelOverrideChange,
                        showModelPicker = showConfigModelPicker,
                        onToggleModelPicker = onToggleConfigModelPicker,
                        onOpenProviders = onOpenProviders,
                    )
                }

                item(key = "refine_estimate") {
                    RefineEstimateCard(
                        context = context,
                        mode = refineMode,
                        estimate = estimate,
                        loading = estimateLoading,
                        onSwitchToFull = { onRefineModeChange(DistillRefineMode.FULL) },
                        onOpenProviders = onOpenProviders,
                    )
                }
            } else {
                item(key = "work_status") {
                    RefineWorkStatusCard(
                        context = context,
                        work = work,
                        material = material,
                        settings = settings,
                        defaultModel = defaultModel,
                        busy = refineBusy,
                        batchesExpanded = batchesExpanded,
                        onToggleBatchesExpanded = onToggleBatchesExpanded,
                        showResumeModelPicker = showResumeModelPicker,
                        onToggleResumeModelPicker = onToggleResumeModelPicker,
                        resumeModelOverride = resumeModelOverride,
                        onResumeModelOverrideChange = onResumeModelOverrideChange,
                        onPause = { onPause(work) },
                        onStop = { onStop(work) },
                        onResume = { modelOverride, streamOverride ->
                            onResume(work, modelOverride, streamOverride)
                        },
                        onRestoreOriginal = { onRestoreOriginal(work) },
                        onOpenProviders = onOpenProviders,
                    )
                }

                if (work.restoredOriginal) {
                    item(key = "restored_banner") {
                        RefineNoticeBanner(
                            text = stringResource(R.string.distill_refine_restored_banner),
                            isError = false,
                            isWarning = false,
                            tag = "distill_refine_restored_banner",
                        )
                    }
                }

                if (work.rejectedCount > 0) {
                    item(key = "rejected_summary") {
                        RefineRejectedSummaryCard(
                            rejectedCount = work.rejectedCount,
                            rejectedReasonCounts = work.rejectedReasonCounts,
                            expanded = rejectedExpanded,
                            onToggleExpanded = onToggleRejectedExpanded,
                        )
                    }
                }

                item(key = "items_header") {
                    RefineItemsControlCard(
                        work = work,
                        filter = itemFilter,
                        onFilterChange = onItemFilterChange,
                        busy = refineBusy,
                        onAcceptAll = { count -> onApplyAll(work, DistillRefineItemDecision.ACCEPTED, count) },
                        onIgnoreAll = { count -> onApplyAll(work, DistillRefineItemDecision.IGNORED, count) },
                    )
                }

                if (filteredItems.isEmpty()) {
                    item(key = "items_empty") {
                        Text(
                            text = stringResource(
                                if (work.status.isActive) R.string.distill_refine_items_empty_active
                                else R.string.distill_refine_items_empty_done,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                        )
                    }
                } else {
                    items(
                        items = filteredItems,
                        key = { it.id },
                    ) { item ->
                        RefineDiffItemCard(
                            item = item,
                            canApply = work.status.canApplyItems && !refineBusy,
                            onDecision = { decision -> onApplyItem(work, item, decision) },
                            onCopyOriginal = { onCopyText(item.original) },
                        )
                    }
                }
            }
        }

        // Fixed bottom start bar so users never have to scroll past cards to begin formatting cleanup.
        if (work == null) {
            HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            ) {
                Button(
                    onClick = {
                        when {
                            estimateLoading || refineBusy -> onShowMessage(busyHint, false)
                            hasModelError -> onShowMessage(
                                context.getString(refineErrorLabelRes(estimate?.modelErrorCode)),
                                true,
                            )
                            estimate == null || estimate.nothingToCheck -> onShowMessage(emptyHint, false)
                            else -> onStartRefine()
                        }
                    },
                    enabled = !refineBusy,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (canStart) 1f else 0.45f)
                        .testTag("distill_refine_start_btn"),
                ) {
                    if (refineBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp))
                    }
                    Text(
                        text = stringResource(
                            if (refineMode == DistillRefineMode.FULL) R.string.distill_refine_start_full
                            else R.string.distill_refine_start,
                        ),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RefineWorkHistoryBar(
    works: List<DistillRefineWork>,
    selectedWorkId: String?,
    creatingNewPass: Boolean,
    hasActiveWork: Boolean,
    onSelectWork: (String) -> Unit,
    onEnterNewPass: () -> Unit,
    onBackToLatestWork: () -> Unit,
) {
    val sortedWorks = remember(works) { works.sortedByDescending { it.createdAt } }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.distill_refine_history_label, sortedWorks.size),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (creatingNewPass) {
                TextButton(
                    onClick = onBackToLatestWork,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.testTag("distill_refine_back_to_work_btn"),
                ) {
                    Text(stringResource(R.string.distill_refine_back_to_work))
                }
            } else if (!hasActiveWork) {
                TextButton(
                    onClick = onEnterNewPass,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.testTag("distill_refine_new_pass_btn"),
                ) {
                    Text(stringResource(R.string.distill_refine_new_pass))
                }
            }
        }
        if (sortedWorks.size > 1) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                sortedWorks.take(5).forEachIndexed { idx, item ->
                    val modeLabel = stringResource(
                        if (item.mode == DistillRefineMode.SUSPECTS) R.string.distill_refine_mode_suspects
                        else R.string.distill_refine_mode_full,
                    )
                    val statusLabel = stringResource(refineStatusLabelRes(item.status))
                    CliChoiceChip(
                        label = "#${sortedWorks.size - idx} $modeLabel · $statusLabel",
                        selected = !creatingNewPass && item.id == selectedWorkId,
                        onClick = { onSelectWork(item.id) },
                        modifier = Modifier.testTag("distill_refine_history_chip_${item.id}"),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RefineConfigCard(
    selectedSectionCount: Int,
    settings: Settings,
    defaultModel: DistillModelSelection?,
    refineMode: DistillRefineMode,
    onRefineModeChange: (DistillRefineMode) -> Unit,
    refineScope: DistillRefineScope,
    onRefineScopeChange: (DistillRefineScope) -> Unit,
    modelOverride: DistillModelSelection?,
    onModelOverrideChange: (DistillModelSelection?) -> Unit,
    showModelPicker: Boolean,
    onToggleModelPicker: () -> Unit,
    onOpenProviders: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Check mode: Suspects (default) vs Full-book pass
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.distill_refine_mode_label),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_refine_mode_suspects),
                        selected = refineMode == DistillRefineMode.SUSPECTS,
                        onClick = { onRefineModeChange(DistillRefineMode.SUSPECTS) },
                        modifier = Modifier.testTag("distill_refine_mode_suspects"),
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_refine_mode_full),
                        selected = refineMode == DistillRefineMode.FULL,
                        onClick = { onRefineModeChange(DistillRefineMode.FULL) },
                        modifier = Modifier.testTag("distill_refine_mode_full"),
                    )
                }
                Text(
                    text = stringResource(
                        if (refineMode == DistillRefineMode.SUSPECTS) R.string.distill_refine_mode_suspects_desc
                        else R.string.distill_refine_mode_full_desc,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            // Refine scope: Whole book vs Selected chapters
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.distill_refine_scope_label),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_refine_scope_all),
                        selected = refineScope == DistillRefineScope.ALL,
                        onClick = { onRefineScopeChange(DistillRefineScope.ALL) },
                        modifier = Modifier.testTag("distill_refine_scope_all"),
                    )
                    CliChoiceChip(
                        label = "${stringResource(R.string.distill_refine_scope_selected)} ($selectedSectionCount)",
                        selected = refineScope == DistillRefineScope.SELECTED,
                        onClick = { onRefineScopeChange(DistillRefineScope.SELECTED) },
                        modifier = Modifier.testTag("distill_refine_scope_selected"),
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            // Independent refine model selector (reusing SourceModelPickerContent)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.distill_refine_model_label),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(
                        onClick = onToggleModelPicker,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.testTag("distill_refine_toggle_model_picker"),
                    ) {
                        Text(
                            text = stringResource(
                                if (showModelPicker) R.string.distill_refine_model_collapse
                                else R.string.distill_refine_model_change,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                if (showModelPicker) {
                    SourceModelPickerContent(
                        settings = settings,
                        selection = modelOverride,
                        configDefault = defaultModel,
                        isSettingsDefaultMode = false,
                        inlineInSheet = true,
                        onSelectionChange = onModelOverrideChange,
                        onOpenProviders = onOpenProviders,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RefineEstimateCard(
    context: Context,
    mode: DistillRefineMode,
    estimate: DistillRefineEstimate?,
    loading: Boolean,
    onSwitchToFull: () -> Unit,
    onOpenProviders: () -> Unit,
) {
    val formatter = remember { NumberFormat.getIntegerInstance() }
    val hasModelError = !estimate?.modelErrorCode.isNullOrBlank()

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_refine_estimate_title),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )

            if (loading && estimate == null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(R.string.distill_refine_estimate_loading),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (estimate != null) {
                val modelSummary = formatModelSelectionLabel(estimate.modelSelection)
                if (modelSummary.isNotEmpty() && !hasModelError) {
                    Text(
                        text = stringResource(R.string.distill_refine_estimate_model, modelSummary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("distill_refine_estimate_model"),
                    )
                }

                if (hasModelError) {
                    RefineNoticeBanner(
                        text = stringResource(refineErrorLabelRes(estimate.modelErrorCode)),
                        isError = true,
                        isWarning = false,
                        tag = "distill_refine_estimate_model_error",
                    )
                    if (estimate.modelErrorCode == DistillErrorCodes.NO_MODEL ||
                        estimate.modelErrorCode == DistillErrorCodes.PROVIDER_DISABLED
                    ) {
                        TextButton(
                            onClick = onOpenProviders,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        ) {
                            Text(stringResource(R.string.model_list_setup_provider))
                        }
                    }
                }

                Text(
                    text = stringResource(
                        R.string.distill_refine_estimate_scope_chars,
                        formatBookChars(context, estimate.scopedChars),
                        estimate.effectiveRanges.size,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (estimate.excludedChars > 0) {
                    Text(
                        text = stringResource(
                            R.string.distill_refine_estimate_excluded_chars,
                            formatBookChars(context, estimate.excludedChars),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                if (mode == DistillRefineMode.SUSPECTS && estimate.suspectSegmentCount > 0) {
                    Text(
                        text = stringResource(
                            R.string.distill_refine_estimate_suspects_found,
                            estimate.suspectSegmentCount,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (estimate.suspectReasonCounts.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            estimate.suspectReasonCounts.entries.forEach { (key, count) ->
                                if (count > 0) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    ) {
                                        Text(
                                            text = formatSuspectReasonLabel(context, key, count),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (estimate.nothingToCheck) {
                    val emptyMsg = if (mode == DistillRefineMode.SUSPECTS && estimate.scopedChars > 0) {
                        stringResource(R.string.distill_refine_estimate_nothing_suspects)
                    } else {
                        stringResource(R.string.distill_refine_estimate_nothing_scope)
                    }
                    RefineNoticeBanner(
                        text = emptyMsg,
                        isError = false,
                        isWarning = true,
                        tag = "distill_refine_estimate_empty",
                    )
                    if (mode == DistillRefineMode.SUSPECTS && estimate.scopedChars > 0) {
                        OutlinedButton(
                            onClick = onSwitchToFull,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_refine_switch_full_btn"),
                        ) {
                            Text(stringResource(R.string.distill_refine_estimate_switch_full))
                        }
                    }
                } else {
                    Text(
                        text = stringResource(
                            R.string.distill_refine_estimate_batches,
                            estimate.plannedBatchCount,
                            estimate.plannedSegmentCount,
                            formatBookChars(context, estimate.estimatedInputChars),
                            formatBookCount(context, estimate.estimatedInputTokens),
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("distill_refine_estimate_batches"),
                    )
                    estimate.capacity.availableTokens?.let { room ->
                        Text(
                            text = stringResource(
                                R.string.distill_refine_estimate_window,
                                formatter.format(room),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RefineWorkStatusCard(
    context: Context,
    work: DistillRefineWork,
    material: DistillMaterial,
    settings: Settings,
    defaultModel: DistillModelSelection?,
    busy: Boolean,
    batchesExpanded: Boolean,
    onToggleBatchesExpanded: () -> Unit,
    showResumeModelPicker: Boolean,
    onToggleResumeModelPicker: () -> Unit,
    resumeModelOverride: DistillModelSelection?,
    onResumeModelOverrideChange: (DistillModelSelection?) -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onResume: (modelOverride: DistillModelSelection?, streamOverride: Boolean?) -> Unit,
    onRestoreOriginal: () -> Unit,
    onOpenProviders: () -> Unit,
) {
    val isActive = work.status.isActive
    val isError = work.status == DistillRefineStatus.FAILED
    val isWarning = work.status == DistillRefineStatus.PAUSED ||
        work.status == DistillRefineStatus.NEEDS_VERIFICATION ||
        work.hasUnconfirmedBatch
    val totalBatches = work.batches.size
    val doneBatches = remember(work.batches) { work.batches.count { it.status == DistillBatchStatus.DONE } }
    val unconfirmedCount = remember(work.batches) { work.batches.count { it.status == DistillBatchStatus.UNCONFIRMED } }
    val border = when {
        isError -> BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f))
        isWarning -> BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.55f))
        isActive -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
        else -> null
    }
    val canShowNonStreamRetry = work.status.canResume &&
        work.transport != DistillTransportMode.AGY_STREAM &&
        (work.canRetryNonStream ||
            work.errorCode == DistillErrorCodes.STREAM_INCOMPATIBLE ||
            work.batches.any { it.canRetryNonStream })
    val canShowRestore = !isActive && (work.canRestoreOriginal || material.preRefineAvailable)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_refine_status_card_${work.id}"),
        border = border,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Headline row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    isActive -> CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    isError -> Icon(
                        imageVector = HugeIcons.Alert02,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(17.dp),
                    )
                    work.status == DistillRefineStatus.COMPLETED -> Icon(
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
                        text = stringResource(refineStatusLabelRes(work.status)),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = when {
                            isError -> MaterialTheme.colorScheme.error
                            isWarning -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.testTag("distill_refine_status_headline"),
                    )
                    val modeLabel = stringResource(
                        if (work.mode == DistillRefineMode.SUSPECTS) R.string.distill_refine_mode_suspects
                        else R.string.distill_refine_mode_full,
                    )
                    val scopeLabel = stringResource(
                        if (work.scope == DistillRefineScope.ALL) R.string.distill_refine_scope_all
                        else R.string.distill_refine_scope_selected,
                    )
                    val modelLabel = formatModelSelectionLabel(work.modelSelection)
                    val meta = listOf(modeLabel, scopeLabel, modelLabel)
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Progress bar & scanned chars
            if (totalBatches > 0) {
                val progress = (doneBatches.toFloat() / totalBatches.toFloat()).coerceIn(0f, 1f)
                if (isActive || work.status == DistillRefineStatus.PAUSED) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .testTag("distill_refine_progress"),
                    )
                }
                Text(
                    text = stringResource(
                        R.string.distill_refine_progress_batches,
                        doneBatches,
                        totalBatches,
                        formatBookChars(context, work.scannedChars),
                        formatBookChars(context, work.totalChars),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (isActive && (work.pauseRequested || work.status == DistillRefineStatus.PAUSING)) {
                Text(
                    text = stringResource(R.string.distill_refine_pause_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (work.status == DistillRefineStatus.NEEDS_VERIFICATION) {
                RefineNoticeBanner(
                    text = stringResource(R.string.distill_refine_needs_verification_desc),
                    isError = false,
                    isWarning = true,
                    tag = "distill_refine_needs_verification",
                )
            }

            if (work.hasUnconfirmedBatch || unconfirmedCount > 0) {
                RefineNoticeBanner(
                    text = stringResource(
                        R.string.distill_refine_unconfirmed_banner,
                        unconfirmedCount.coerceAtLeast(1),
                    ),
                    isError = false,
                    isWarning = true,
                    tag = "distill_refine_unconfirmed_banner",
                )
            }

            val showErrorRow = (work.errorCode != null &&
                work.errorCode != DistillErrorCodes.STOPPED_BY_USER &&
                work.errorCode != DistillErrorCodes.PAUSED_BY_USER &&
                work.errorCode != DistillErrorCodes.PROCESS_INTERRUPTED &&
                work.errorCode != DistillErrorCodes.RESTORE_GENERATION_CHANGED) ||
                work.status == DistillRefineStatus.FAILED
            if (showErrorRow) {
                val baseError = stringResource(refineErrorLabelRes(work.errorCode))
                val line = work.errorHttpStatus?.let { "$baseError (HTTP $it)" } ?: baseError
                RefineNoticeBanner(
                    text = line,
                    isError = true,
                    isWarning = false,
                    tag = "distill_refine_error_banner",
                )
            }

            if (work.notices.hasAnyNotice) {
                RefineAgyNoticesColumn(work.notices)
            }

            RefineUsageRow(usage = work.usage, isTerminal = !isActive)

            // Expandable batch breakdown
            if (totalBatches > 0) {
                Surface(
                    onClick = onToggleBatchesExpanded,
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().testTag("distill_refine_batches_toggle"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_refine_batches_toggle, doneBatches, totalBatches),
                            style = MaterialTheme.typography.labelMedium,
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
                    RefineBatchList(context = context, batches = work.batches)
                }
            }

            // In-place model replacement panel when resumable
            if (work.status.canResume && showResumeModelPicker) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SourceModelPickerContent(
                            settings = settings,
                            selection = resumeModelOverride,
                            configDefault = defaultModel,
                            isSettingsDefaultMode = false,
                            inlineInSheet = true,
                            onSelectionChange = onResumeModelOverrideChange,
                            onOpenProviders = onOpenProviders,
                        )
                        Button(
                            onClick = { onResume(resumeModelOverride, null) },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_refine_resume_with_model_btn"),
                        ) {
                            Icon(HugeIcons.Play, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(R.string.distill_refine_resume_with_model),
                                modifier = Modifier.padding(start = 5.dp),
                            )
                        }
                    }
                }
            }

            // Action buttons (FlowRow for narrow screens)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (isActive) {
                    OutlinedButton(
                        onClick = onPause,
                        enabled = !busy && !work.pauseRequested && work.status != DistillRefineStatus.STOPPING,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_refine_pause_btn"),
                    ) {
                        Icon(HugeIcons.Pause, null, modifier = Modifier.size(15.dp))
                        Text(
                            text = stringResource(R.string.distill_pause),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                    OutlinedButton(
                        onClick = onStop,
                        enabled = !busy && !work.stopRequested && work.status != DistillRefineStatus.STOPPING,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_refine_stop_btn"),
                    ) {
                        Icon(HugeIcons.Stop, null, modifier = Modifier.size(15.dp))
                        Text(
                            text = stringResource(R.string.distill_stop),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                } else {
                    if (work.status.canResume) {
                        Button(
                            onClick = { onResume(null, null) },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_refine_resume_btn"),
                        ) {
                            Icon(HugeIcons.Play, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(R.string.distill_refine_resume),
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                        if (canShowNonStreamRetry) {
                            OutlinedButton(
                                onClick = { onResume(null, false) },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("distill_refine_retry_non_stream_btn"),
                            ) {
                                Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(15.dp))
                                Text(
                                    text = stringResource(R.string.distill_refine_retry_non_stream),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = onToggleResumeModelPicker,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_refine_switch_model_toggle"),
                        ) {
                            Text(
                                text = stringResource(
                                    if (showResumeModelPicker) R.string.distill_refine_model_collapse
                                    else R.string.distill_refine_model_change,
                                ),
                            )
                        }
                    }
                    if (canShowRestore) {
                        OutlinedButton(
                            onClick = onRestoreOriginal,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_refine_restore_btn"),
                        ) {
                            Icon(HugeIcons.ArrowTurnBackward, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(R.string.distill_refine_restore_btn),
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RefineBatchList(
    context: Context,
    batches: List<DistillRefineBatch>,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth().testTag("distill_refine_batch_list"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            batches.forEachIndexed { index, batch ->
                if (index > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                }
                val first = batch.firstTitle.trim()
                val last = batch.lastTitle.trim()
                val title = when {
                    first.isNotEmpty() && last.isNotEmpty() && first == last -> first
                    first.isNotEmpty() && last.isNotEmpty() -> stringResource(R.string.distill_batch_range, first, last)
                    first.isNotEmpty() -> first
                    last.isNotEmpty() -> last
                    else -> stringResource(R.string.distill_batch_item_fallback, index + 1)
                }
                val statusColor = when (batch.status) {
                    DistillBatchStatus.DONE, DistillBatchStatus.RUNNING -> MaterialTheme.colorScheme.primary
                    DistillBatchStatus.FAILED -> MaterialTheme.colorScheme.error
                    DistillBatchStatus.UNCONFIRMED -> MaterialTheme.colorScheme.tertiary
                    DistillBatchStatus.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
                }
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
                            text = title,
                            style = MaterialTheme.typography.bodySmall,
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
                    val stats = stringResource(
                        R.string.distill_refine_batch_stats,
                        batch.segmentCount,
                        formatBookChars(context, batch.charLength),
                        batch.itemCount,
                    )
                    val meta = if (batch.rejectedCount > 0) {
                        "$stats · ${stringResource(R.string.distill_refine_batch_rejected_suffix, batch.rejectedCount)}"
                    } else {
                        stats
                    }
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (batch.inputReceiptStatus == DistillReceiptStatus.PARTIAL ||
                        batch.inputReceiptStatus == DistillReceiptStatus.ZERO ||
                        batch.inputReceiptStatus == DistillReceiptStatus.UNVERIFIED
                    ) {
                        val receiptLabel = when (batch.inputReceiptStatus) {
                            DistillReceiptStatus.PARTIAL -> stringResource(R.string.distill_job_receipt_partial_plain)
                            DistillReceiptStatus.ZERO -> stringResource(R.string.distill_job_receipt_zero_plain)
                            DistillReceiptStatus.UNVERIFIED -> stringResource(R.string.distill_receipt_unverified)
                            else -> ""
                        }
                        if (receiptLabel.isNotEmpty()) {
                            Text(
                                text = receiptLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (batch.inputReceiptStatus == DistillReceiptStatus.ZERO) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.tertiary
                                },
                            )
                        }
                    }
                    if (!batch.errorCode.isNullOrBlank() &&
                        (batch.status == DistillBatchStatus.FAILED || batch.status == DistillBatchStatus.UNCONFIRMED)
                    ) {
                        val err = stringResource(refineErrorLabelRes(batch.errorCode))
                        Text(
                            text = batch.errorHttpStatus?.let { "$err (HTTP $it)" } ?: err,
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
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RefineRejectedSummaryCard(
    rejectedCount: Int,
    rejectedReasonCounts: Map<String, Int>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
) {
    val context = LocalContext.current
    Surface(
        onClick = onToggleExpanded,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_refine_rejected_summary"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.distill_refine_rejected_summary, rejectedCount),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (rejectedReasonCounts.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            if (expanded) R.string.distill_collapse_card
                            else R.string.distill_expand_card,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            if (expanded && rejectedReasonCounts.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    rejectedReasonCounts.entries.forEach { (reasonKey, count) ->
                        if (count > 0) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.distill_refine_rejected_item,
                                        formatRejectReasonLabel(context, reasonKey),
                                        count,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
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
private fun RefineItemsControlCard(
    work: DistillRefineWork,
    filter: RefineItemFilter,
    onFilterChange: (RefineItemFilter) -> Unit,
    busy: Boolean,
    onAcceptAll: (pendingEditableCount: Int) -> Unit,
    onIgnoreAll: (pendingCount: Int) -> Unit,
) {
    val pendingEditableCount = remember(work.items) {
        work.items.count { !it.markOnly && it.decision == DistillRefineItemDecision.PENDING }
    }
    val pendingTotalCount = work.pendingItemCount

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(
                R.string.distill_refine_items_summary,
                work.totalItemCount,
                work.pendingItemCount,
                work.acceptedItemCount,
                work.ignoredItemCount,
            ),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("distill_refine_items_summary"),
        )

        if (work.totalItemCount > 0) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CliChoiceChip(
                    label = stringResource(R.string.distill_refine_filter_all, work.totalItemCount),
                    selected = filter == RefineItemFilter.ALL,
                    onClick = { onFilterChange(RefineItemFilter.ALL) },
                    modifier = Modifier.testTag("distill_refine_filter_all"),
                )
                CliChoiceChip(
                    label = stringResource(R.string.distill_refine_filter_pending, work.pendingItemCount),
                    selected = filter == RefineItemFilter.PENDING,
                    onClick = { onFilterChange(RefineItemFilter.PENDING) },
                    modifier = Modifier.testTag("distill_refine_filter_pending"),
                )
                CliChoiceChip(
                    label = stringResource(R.string.distill_refine_filter_accepted, work.acceptedItemCount),
                    selected = filter == RefineItemFilter.ACCEPTED,
                    onClick = { onFilterChange(RefineItemFilter.ACCEPTED) },
                    modifier = Modifier.testTag("distill_refine_filter_accepted"),
                )
                CliChoiceChip(
                    label = stringResource(R.string.distill_refine_filter_ignored, work.ignoredItemCount),
                    selected = filter == RefineItemFilter.IGNORED,
                    onClick = { onFilterChange(RefineItemFilter.IGNORED) },
                    modifier = Modifier.testTag("distill_refine_filter_ignored"),
                )
                if (work.markOnlyItemCount > 0) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_refine_filter_mark_only, work.markOnlyItemCount),
                        selected = filter == RefineItemFilter.MARK_ONLY,
                        onClick = { onFilterChange(RefineItemFilter.MARK_ONLY) },
                        modifier = Modifier.testTag("distill_refine_filter_mark_only"),
                    )
                }
            }
        }

        if (work.status.canApplyItems && pendingTotalCount > 0) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (pendingEditableCount > 0) {
                    Button(
                        onClick = { onAcceptAll(pendingEditableCount) },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_refine_accept_all_btn"),
                    ) {
                        Icon(HugeIcons.Tick02, null, modifier = Modifier.size(15.dp))
                        Text(
                            text = stringResource(R.string.distill_refine_accept_all, pendingEditableCount),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
                OutlinedButton(
                    onClick = { onIgnoreAll(pendingTotalCount) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("distill_refine_ignore_all_btn"),
                ) {
                    Text(stringResource(R.string.distill_refine_ignore_all, pendingTotalCount))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RefineDiffItemCard(
    item: DistillRefineItem,
    canApply: Boolean,
    onDecision: (DistillRefineItemDecision) -> Unit,
    onCopyOriginal: () -> Unit,
) {
    val decisionColor = when (item.decision) {
        DistillRefineItemDecision.ACCEPTED -> MaterialTheme.colorScheme.primary
        DistillRefineItemDecision.IGNORED -> MaterialTheme.colorScheme.onSurfaceVariant
        DistillRefineItemDecision.PENDING -> MaterialTheme.colorScheme.tertiary
    }
    val decisionBg = when (item.decision) {
        DistillRefineItemDecision.ACCEPTED -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        DistillRefineItemDecision.IGNORED -> MaterialTheme.colorScheme.surfaceContainerLow
        DistillRefineItemDecision.PENDING -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_refine_item_${item.id}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Top badges + section title (wraps gracefully on narrow screens)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (item.markOnly) {
                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f)
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                    },
                ) {
                    Text(
                        text = stringResource(refineCategoryLabelRes(item.category)),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (item.markOnly) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = decisionBg,
                ) {
                    Text(
                        text = stringResource(refineDecisionLabelRes(item.decision)),
                        style = MaterialTheme.typography.labelSmall,
                        color = decisionColor,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                if (item.sectionTitle.isNotBlank()) {
                    Text(
                        text = item.sectionTitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                }
            }

            if (item.reason.isNotBlank()) {
                Text(
                    text = item.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Vertical stacked before/after diff (always readable on narrow phones)
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.28f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_refine_diff_before),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Medium,
                    )
                    SelectionContainer {
                        Text(
                            text = buildContextAnnotatedString(
                                before = item.beforeContext,
                                focus = item.original,
                                after = item.afterContext,
                                contextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                focusColor = MaterialTheme.colorScheme.onSurface,
                                focusBg = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            if (item.markOnly) {
                RefineNoticeBanner(
                    text = stringResource(R.string.distill_refine_garbled_mark_hint),
                    isError = false,
                    isWarning = true,
                    tag = "distill_refine_garbled_hint_${item.id}",
                )
            } else {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_refine_diff_after),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                        )
                        val replacementText = item.replacement.orEmpty()
                        val displayFocus = replacementText.ifEmpty {
                            stringResource(R.string.distill_refine_diff_deleted)
                        }
                        SelectionContainer {
                            Text(
                                text = buildContextAnnotatedString(
                                    before = item.beforeContext,
                                    focus = displayFocus,
                                    after = item.afterContext,
                                    contextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    focusColor = if (replacementText.isEmpty()) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    focusBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            // Item actions
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (item.markOnly) {
                    if (canApply) {
                        if (item.decision == DistillRefineItemDecision.PENDING) {
                            OutlinedButton(
                                onClick = { onDecision(DistillRefineItemDecision.IGNORED) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                                modifier = Modifier.testTag("distill_refine_mark_dismiss_${item.id}"),
                            ) {
                                Text(stringResource(R.string.distill_refine_mark_handled))
                            }
                        } else {
                            OutlinedButton(
                                onClick = { onDecision(DistillRefineItemDecision.PENDING) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                                modifier = Modifier.testTag("distill_refine_mark_reopen_${item.id}"),
                            ) {
                                Text(stringResource(R.string.distill_refine_reopen_pending))
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = onCopyOriginal,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                        modifier = Modifier.testTag("distill_refine_copy_orig_${item.id}"),
                    ) {
                        Icon(HugeIcons.Copy01, null, modifier = Modifier.size(14.dp))
                        Text(
                            text = stringResource(R.string.distill_refine_copy_original),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                } else if (canApply) {
                    when (item.decision) {
                        DistillRefineItemDecision.PENDING -> {
                            Button(
                                onClick = { onDecision(DistillRefineItemDecision.ACCEPTED) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                modifier = Modifier.testTag("distill_refine_accept_${item.id}"),
                            ) {
                                Icon(HugeIcons.Tick02, null, modifier = Modifier.size(14.dp))
                                Text(
                                    text = stringResource(R.string.distill_refine_accept),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                            OutlinedButton(
                                onClick = { onDecision(DistillRefineItemDecision.IGNORED) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                modifier = Modifier.testTag("distill_refine_ignore_${item.id}"),
                            ) {
                                Text(stringResource(R.string.distill_refine_ignore))
                            }
                        }
                        DistillRefineItemDecision.ACCEPTED -> {
                            OutlinedButton(
                                onClick = { onDecision(DistillRefineItemDecision.PENDING) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                modifier = Modifier.testTag("distill_refine_undo_${item.id}"),
                            ) {
                                Icon(HugeIcons.ArrowTurnBackward, null, modifier = Modifier.size(14.dp))
                                Text(
                                    text = stringResource(R.string.distill_refine_undo_accept),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                            OutlinedButton(
                                onClick = { onDecision(DistillRefineItemDecision.IGNORED) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                modifier = Modifier.testTag("distill_refine_ignore_${item.id}"),
                            ) {
                                Text(stringResource(R.string.distill_refine_ignore))
                            }
                        }
                        DistillRefineItemDecision.IGNORED -> {
                            OutlinedButton(
                                onClick = { onDecision(DistillRefineItemDecision.ACCEPTED) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                modifier = Modifier.testTag("distill_refine_accept_${item.id}"),
                            ) {
                                Icon(HugeIcons.Tick02, null, modifier = Modifier.size(14.dp))
                                Text(
                                    text = stringResource(R.string.distill_refine_accept),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                            OutlinedButton(
                                onClick = { onDecision(DistillRefineItemDecision.PENDING) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                modifier = Modifier.testTag("distill_refine_reopen_${item.id}"),
                            ) {
                                Text(stringResource(R.string.distill_refine_reopen_pending))
                            }
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// Shared UI building blocks & helpers
// ============================================================================

@Composable
private fun RefineNoticeBanner(
    text: String,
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
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = when {
                isError -> MaterialTheme.colorScheme.error
                isWarning -> MaterialTheme.colorScheme.onTertiaryContainer
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun RefineAgyNoticesColumn(notices: DistillAgyNotices) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (notices.currentSummary || notices.compacted) {
            RefineNoticeBanner(
                text = stringResource(R.string.cli_delivery_current_summary),
                isError = false,
                isWarning = true,
                tag = "distill_refine_notice_compacted",
            )
        }
        if (notices.historySummary) {
            RefineNoticeBanner(
                text = stringResource(R.string.cli_delivery_history_summary),
                isError = false,
                isWarning = true,
                tag = "distill_refine_notice_history_summary",
            )
        }
        if (notices.budgetError) {
            RefineNoticeBanner(
                text = stringResource(R.string.cli_delivery_budget_error),
                isError = true,
                isWarning = false,
                tag = "distill_refine_notice_budget_error",
            )
        }
        if (notices.noAnswerRequest) {
            RefineNoticeBanner(
                text = stringResource(R.string.cli_delivery_no_request),
                isError = true,
                isWarning = false,
                tag = "distill_refine_notice_no_answer",
            )
        }
    }
}

@Composable
private fun RefineUsageRow(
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
        modifier = Modifier.testTag("distill_refine_usage"),
    )
}

private fun buildContextAnnotatedString(
    before: String,
    focus: String,
    after: String,
    contextColor: androidx.compose.ui.graphics.Color,
    focusColor: androidx.compose.ui.graphics.Color,
    focusBg: androidx.compose.ui.graphics.Color,
) = buildAnnotatedString {
    if (before.isNotEmpty()) {
        withStyle(SpanStyle(color = contextColor)) {
            append(before)
        }
    }
    withStyle(SpanStyle(color = focusColor, background = focusBg, fontWeight = FontWeight.Medium)) {
        append(focus)
    }
    if (after.isNotEmpty()) {
        withStyle(SpanStyle(color = contextColor)) {
            append(after)
        }
    }
}

private fun formatModelSelectionLabel(selection: DistillModelSelection?): String {
    if (selection == null) return ""
    return listOfNotNull(
        selection.providerName?.takeIf { it.isNotBlank() },
        selection.modelName?.takeIf { it.isNotBlank() },
        selection.thinkingEffort?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
}

private fun isRefineModelError(errorCode: String?): Boolean = when (errorCode) {
    DistillErrorCodes.NO_MODEL,
    DistillErrorCodes.MODEL_UNAVAILABLE,
    DistillErrorCodes.PROVIDER_DISABLED,
    DistillErrorCodes.SIWC_PHONE_CHAT_ONLY,
    DistillErrorCodes.SPEND_LIMIT_REACHED,
    DistillErrorCodes.AUTH_FAILED,
    DistillErrorCodes.CLI_ENV_UNBOUND,
    DistillErrorCodes.CLI_AUTH_REQUIRED,
    -> true
    else -> false
}

@StringRes
private fun refineStatusLabelRes(status: DistillRefineStatus): Int = when (status) {
    DistillRefineStatus.QUEUED -> R.string.distill_refine_status_queued
    DistillRefineStatus.RUNNING -> R.string.distill_refine_status_running
    DistillRefineStatus.PAUSING -> R.string.distill_refine_status_pausing
    DistillRefineStatus.PAUSED -> R.string.distill_refine_status_paused
    DistillRefineStatus.STOPPING -> R.string.distill_refine_status_stopping
    DistillRefineStatus.STOPPED -> R.string.distill_refine_status_stopped
    DistillRefineStatus.COMPLETED -> R.string.distill_refine_status_completed
    DistillRefineStatus.FAILED -> R.string.distill_refine_status_failed
    DistillRefineStatus.NEEDS_VERIFICATION -> R.string.distill_refine_status_needs_verification
}

@StringRes
private fun refineCategoryLabelRes(category: DistillRefineCategory): Int = when (category) {
    DistillRefineCategory.WHITESPACE_LINE_WRAP -> R.string.distill_refine_cat_whitespace
    DistillRefineCategory.PAGE_ARTIFACT -> R.string.distill_refine_cat_page_artifact
    DistillRefineCategory.RESIDUAL_TAG -> R.string.distill_refine_cat_residual_tag
    DistillRefineCategory.IMAGE_PLACEHOLDER -> R.string.distill_refine_cat_image_placeholder
    DistillRefineCategory.GARBLED_MARK -> R.string.distill_refine_cat_garbled_mark
}

@StringRes
private fun refineDecisionLabelRes(decision: DistillRefineItemDecision): Int = when (decision) {
    DistillRefineItemDecision.PENDING -> R.string.distill_refine_decision_pending
    DistillRefineItemDecision.ACCEPTED -> R.string.distill_refine_decision_accepted
    DistillRefineItemDecision.IGNORED -> R.string.distill_refine_decision_ignored
}

@StringRes
private fun refineErrorLabelRes(errorCode: String?): Int = when (errorCode) {
    DistillRefineErrorCodes.NOTHING_TO_REFINE -> R.string.distill_refine_error_nothing_to_refine
    DistillRefineErrorCodes.NOTHING_TO_RESTORE -> R.string.distill_refine_error_nothing_to_restore
    DistillRefineErrorCodes.WORK_ACTIVE -> R.string.distill_refine_error_work_active
    DistillRefineErrorCodes.INVALID_RESPONSE -> R.string.distill_refine_error_invalid_response
    DistillRefineErrorCodes.WORK_ALREADY_COMPLETED -> R.string.distill_refine_error_work_completed
    DistillRefineErrorCodes.SEQ_CONFLICT,
    DistillRefineErrorCodes.MATERIAL_REVISION_CONFLICT,
    DistillRefineErrorCodes.SUBSEQUENT_EDITS_CONFLICT,
    -> R.string.distill_refine_conflict_updated
    else -> distillJobErrorLabelRes(errorCode)
}

private fun formatSuspectReasonLabel(context: Context, key: String, count: Int): String = when (key) {
    "whitespace" -> context.getString(R.string.distill_refine_suspect_whitespace, count)
    "broken_line_wrap" -> context.getString(R.string.distill_refine_suspect_broken_line_wrap, count)
    "page_artifact" -> context.getString(R.string.distill_refine_suspect_page_artifact, count)
    "residual_tag" -> context.getString(R.string.distill_refine_suspect_residual_tag, count)
    "image_placeholder" -> context.getString(R.string.distill_refine_suspect_image_placeholder, count)
    "garbled" -> context.getString(R.string.distill_refine_suspect_garbled, count)
    else -> context.getString(R.string.distill_refine_suspect_other, count)
}

private fun formatRejectReasonLabel(context: Context, key: String): String = when (key) {
    "disallowed_category" -> context.getString(R.string.distill_refine_reject_disallowed_category)
    "unknown_segment" -> context.getString(R.string.distill_refine_reject_unknown_segment)
    "empty_original" -> context.getString(R.string.distill_refine_reject_empty_original)
    "original_not_found" -> context.getString(R.string.distill_refine_reject_original_not_found)
    "ambiguous_match" -> context.getString(R.string.distill_refine_reject_ambiguous_match)
    "no_op" -> context.getString(R.string.distill_refine_reject_no_op)
    "garbled_guess_rejected" -> context.getString(R.string.distill_refine_reject_garbled_guess)
    "prose_modified" -> context.getString(R.string.distill_refine_reject_prose_modified)
    "introduces_new_text" -> context.getString(R.string.distill_refine_reject_new_text)
    "non_noise_deletion" -> context.getString(R.string.distill_refine_reject_non_noise_deletion)
    "whole_paragraph_deletion" -> context.getString(R.string.distill_refine_reject_whole_paragraph)
    "cross_paragraph_deletion" -> context.getString(R.string.distill_refine_reject_cross_paragraph)
    "cross_section_boundary" -> context.getString(R.string.distill_refine_reject_cross_section)
    "conflicting_overlap" -> context.getString(R.string.distill_refine_reject_overlap)
    "excluded_range" -> context.getString(R.string.distill_refine_reject_excluded_range)
    else -> context.getString(R.string.distill_refine_reject_other)
}

// ============================================================================
// Bounded O(1)-memory Markdown preview loader via DistillMarkdownService.writeTo
// ============================================================================

private class PreviewLimitReachedException : RuntimeException()

private class BoundedUtf8PreviewOutputStream(
    private val maxBytes: Int,
) : OutputStream() {
    private val buffer = ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
    var truncated: Boolean = false
        private set

    override fun write(b: Int) {
        if (buffer.size() >= maxBytes) {
            truncated = true
            throw PreviewLimitReachedException()
        }
        buffer.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        val remaining = maxBytes - buffer.size()
        if (remaining <= 0) {
            truncated = true
            throw PreviewLimitReachedException()
        }
        if (len > remaining) {
            buffer.write(b, off, remaining)
            truncated = true
            throw PreviewLimitReachedException()
        }
        buffer.write(b, off, len)
    }

    fun toSafeUtf8String(): String {
        val raw = buffer.toByteArray()
        if (raw.isEmpty()) return ""
        val validLen = if (truncated) trimIncompleteUtf8Tail(raw) else raw.size
        return String(raw, 0, validLen, Charsets.UTF_8)
    }
}

private fun trimIncompleteUtf8Tail(bytes: ByteArray): Int {
    var end = bytes.size
    var continuationCount = 0
    while (end > 0 && (bytes[end - 1].toInt() and 0xC0) == 0x80) {
        end--
        continuationCount++
        if (continuationCount >= 3) break
    }
    if (end == 0) return 0
    val lead = bytes[end - 1].toInt() and 0xFF
    val expectedTotal = when {
        (lead and 0x80) == 0x00 -> 1
        (lead and 0xE0) == 0xC0 -> 2
        (lead and 0xF0) == 0xE0 -> 3
        (lead and 0xF8) == 0xF0 -> 4
        else -> 1
    }
    val actualTotal = 1 + continuationCount
    return if (actualTotal < expectedTotal) end - 1 else bytes.size
}

private suspend fun loadExportPreview(
    markdownService: DistillMarkdownService,
    materialId: String,
    scope: DistillMarkdownScope,
): ExportPreviewState = try {
    when (val prepared = markdownService.prepare(materialId, scope)) {
        is DistillMarkdownPrepareResult.NotFound -> ExportPreviewState.Failed
        is DistillMarkdownPrepareResult.TextUnavailable -> ExportPreviewState.TextUnavailable
        is DistillMarkdownPrepareResult.EmptySelection -> ExportPreviewState.EmptySelection
        is DistillMarkdownPrepareResult.Ready -> {
            val capture = BoundedUtf8PreviewOutputStream(EXPORT_PREVIEW_MAX_BYTES)
            try {
                markdownService.writeTo(prepared.plan, capture)
            } catch (_: PreviewLimitReachedException) {
                // Expected early stop once preview cap is reached.
            }
            ExportPreviewState.Ready(
                plan = prepared.plan,
                previewText = capture.toSafeUtf8String(),
                truncated = capture.truncated,
            )
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (_: Throwable) {
    ExportPreviewState.Failed
}

package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillCreateStyleRequest
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillJobStatus
import me.rerere.rikkihub.data.distill.DistillSessionService
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeFailure
import me.rerere.rikkihub.data.distill.ForgeFreshness
import me.rerere.rikkihub.data.distill.ForgeLiveTail
import me.rerere.rikkihub.data.distill.ForgeMethodStatus
import me.rerere.rikkihub.data.distill.ForgePresentation
import me.rerere.rikkihub.data.distill.ForgePreview
import me.rerere.rikkihub.data.distill.ForgeProjection
import me.rerere.rikkihub.data.distill.ForgeProjectionRequest
import me.rerere.rikkihub.data.distill.ForgeReceipt
import me.rerere.rikkihub.data.distill.ForgeSession
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.data.distill.ForgeSummary
import kotlin.uuid.Uuid

internal data class ForgeDraftConflict(
    val sessionId: String,
    val baseRevision: Long,
    val localDraft: ForgeDraft,
    val remoteSession: ForgeSession,
    val errorCode: String,
    val dialogOpen: Boolean = true,
    val mergedDraft: ForgeDraft? = null,
    val conflictedFields: Set<String> = emptySet(),
)

internal data class ForgePreviewDialogState(
    val method: String,
    val sessionId: String,
    val command: ForgeCommand,
    val preview: ForgePreview? = null,
    val loading: Boolean = true,
    val error: String? = null,
    val errorCode: String? = null,
    val availableActions: List<ForgeAction> = emptyList(),
)

internal data class ForgeRetryConfirmState(
    val sessionId: String,
    val runId: String,
    val command: ForgeCommand,
    val unconfirmedSteps: List<ForgeStep>,
)

internal data class ForgeIncomingPlacementState(
    val material: ForgeIncomingMaterial,
    val targetMethod: String,
)

internal data class ForgeTransferPlacementState(
    val sourceMethod: String,
    val sourceSessionId: String,
    val command: ForgeCommand,
    val targetBlend: ForgeSummary?,
    val primaryCandidate: ForgeSource? = null,
    val selectedPrimary: ForgeSource? = primaryCandidate,
)

internal data class ForgeMethodBuffer(
    val method: String,
    val sessionId: String? = null,
    val summary: ForgeSummary? = null,
    val restoreGeneration: String? = null,
    val serverDraft: ForgeDraft = ForgeDraft(),
    val localDraft: ForgeDraft = ForgeDraft(),
    val dirty: Boolean = false,
    val saving: Boolean = false,
    val loadingSession: Boolean = false,
    val steps: List<ForgeStep> = emptyList(),
    val loadedSteps: Map<String, ForgeStep> = emptyMap(),
    val loadingStepIds: Set<String> = emptySet(),
    val failedStepIds: Set<String> = emptySet(),
    val selectedStepId: String? = null,
    val conflict: ForgeDraftConflict? = null,
    val generationStale: Boolean = false,
    val errorMessage: String? = null,
    val pendingCreateOpId: String? = null,
    val pendingCreateSnapshot: ForgeDraft? = null,
    val pendingDraftOpId: String? = null,
    val pendingDraftSnapshot: ForgeDraft? = null,
    val record: ForgeRecordCopy? = null,
    val projection: ForgeProjection? = null,
    val projecting: Boolean = false,
    val freshness: ForgeFreshness? = null,
    val liveTail: ForgeLiveTail? = null,
    val projectionStepId: String? = null,
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val errorCanRetryNonStream: Boolean = false,
    val workCopySaveError: Boolean = false,
    val runStartedElapsedMs: Long? = null,
    val userEdits: Long = 0,
    val runStartUserEdits: Long? = null,
    val seenResultSeq: Long? = null,
    val newResultBannerStepId: String? = null,
    val presentStepId: String? = null,
    val cachedPreview: ForgePreview? = null,
    val cachedPreviewAction: String? = null,
    val pendingSaveKey: String? = null,
    val pendingSaveOpId: String? = null,
    val pendingRawStyleId: String? = null,
) {
    val activeRunId: String?
        get() = summary?.activeRunId ?: steps.lastOrNull { it.isActiveStatus() }?.runId

    val hasActiveRun: Boolean
        get() = activeRunId != null || steps.any { it.isActiveStatus() }

    fun hydrationStateOf(step: ForgeStep): HydrationState {
        if (step.isActiveStatus()) return HydrationState.LOADED
        val cached = loadedSteps[step.id]
        if (cached != null && cached.seq >= step.seq && cached.status == step.status) {
            return HydrationState.LOADED
        }
        if (step.id in loadingStepIds) return HydrationState.LOADING
        if (step.id in failedStepIds) return HydrationState.FAILED
        return HydrationState.UNLOADED
    }

    val hydrationStates: Map<String, HydrationState>
        get() = steps.associate { it.id to hydrationStateOf(it) }

    val hydrationGate: ForgeHydrationGateStatus
        get() = evaluateForgeHydrationGate(
            method = method,
            draft = localDraft,
            steps = shownSteps,
            hydrationStates = hydrationStates,
            record = record,
            selectedStepId = selectedStepId,
        )

    /** Steps ordered chronologically with loaded full outputs/originals merged in without losing live progress. */
    val mergedSteps: List<ForgeStep>
        get() = steps.map { base ->
            val cached = loadedSteps[base.id]
            when {
                cached == null -> base
                base.isActiveStatus() && base.total > cached.total -> cached.copy(
                    status = base.status,
                    seq = maxOf(cached.seq, base.seq),
                    total = base.total,
                )
                cached.seq >= base.seq && cached.status == base.status -> cached
                else -> base
            }
        }

    /** Leaves out drafts that just arrived until they are either presented or offered through the banner. */
    val shownSteps: List<ForgeStep>
        get() {
            val seen = seenResultSeq ?: return mergedSteps
            return mergedSteps.filterNot { it.isRunResult() && it.seq > seen }
        }

    val userEditedSinceRunStart: Boolean
        get() = runStartUserEdits != null && userEdits > runStartUserEdits

    /** False while an existing record is still being read, so its blank placeholder must not be edited or saved. */
    val isLoaded: Boolean
        get() = sessionId == null || summary != null

    val hasContent: Boolean
        get() = sessionId != null || localDraft.hasSubstantiveInput(method)

    val work: WorkCopy
        get() {
            val rec = record ?: return WorkCopy()
            val stepKey = rec.activeStepId
                ?: selectedStepId
                ?: localDraft.resultId
                ?: ""
            return rec.byStep[stepKey] ?: WorkCopy()
        }
}

internal data class ForgeShellUiState(
    val method: String = FORGE_METHOD_HEART,
    val restoreGeneration: String? = null,
    val summaries: List<ForgeSummary> = emptyList(),
    val trashSummaries: List<ForgeSummary> = emptyList(),
    val loadingTrash: Boolean = false,
    val buffers: Map<String, ForgeMethodBuffer> = emptyMap(),
    val commandBusy: Boolean = false,
    val historySheetOpen: Boolean = false,
    val modelsSheetOpen: Boolean = false,
    val stepsSheetOpen: Boolean = false,
    val previewDialog: ForgePreviewDialogState? = null,
    val retryConfirm: ForgeRetryConfirmState? = null,
    val incomingPlacement: ForgeIncomingPlacementState? = null,
    val transferPlacement: ForgeTransferPlacementState? = null,
    val methodStatus: ForgeMethodStatus = ForgeMethodStatus(),
    val missingTarget: ForgeMissingTarget? = null,
    val liveTailStepId: String? = null,
    val isolatedCopies: List<ForgeRecordCopy> = emptyList(),
    val recoverySheetOpen: Boolean = false,
    val moreSheetOpen: Boolean = false,
) {
    val activeBuffer: ForgeMethodBuffer
        get() = buffers[method] ?: ForgeMethodBuffer(
            method = method,
            restoreGeneration = restoreGeneration,
            record = defaultRecordCopy(method, restoreGeneration.orEmpty()),
        )
}

internal fun defaultSegmentForMethod(method: String): String = when (method) {
    "extract" -> "source"
    "blend" -> "primary"
    else -> ""
}

private fun defaultRecordCopy(
    method: String,
    restoreGeneration: String,
    sessionId: String? = null,
    segment: String = defaultSegmentForMethod(method),
): ForgeRecordCopy = ForgeRecordCopy(
    restoreGeneration = restoreGeneration,
    method = method,
    draftUuid = newForgeDraftUuid(),
    sessionId = sessionId,
    segment = segment,
)

internal fun ForgeStep.isActiveStatus(): Boolean =
    status == "queued" || status == "running" || status == "stopping"

private val RUN_RESULT_KINDS = setOf("compose", "revise", "revise_and_retest")

internal fun ForgeStep.isRunResult(): Boolean =
    kind in RUN_RESULT_KINDS && (status == "done" || status == "partial")

private fun List<ForgeStep>.latestRunResultSeq(): Long =
    filter { it.isRunResult() }.maxOfOrNull { it.seq } ?: 0L

internal fun ForgeStep.isRetryableStatus(): Boolean =
    status == "failed" || status == "stopped" || status == "partial" || status == "unconfirmed"

internal fun ForgeDraft.hasSubstantiveInput(method: String): Boolean {
    if (sources.isNotEmpty() || tasks.isNotEmpty() || marks.isNotEmpty() || choices.isNotEmpty()) return true
    if (title.isNotBlank() || intent.isNotBlank() || direction.isNotBlank() || keep.isNotBlank() || feedback.isNotBlank()) {
        return true
    }
    return method == "heart" && intent.isNotBlank()
}

private fun ForgeShellUiState.withoutOverlays(): ForgeShellUiState = copy(
    historySheetOpen = false,
    modelsSheetOpen = false,
    stepsSheetOpen = false,
    previewDialog = null,
    retryConfirm = null,
    incomingPlacement = null,
    transferPlacement = null,
    recoverySheetOpen = false,
    moreSheetOpen = false,
)

@Stable
internal class ForgeShellController(
    private val service: DistillSessionService,
    private val uiScope: CoroutineScope,
    private val flushScope: CoroutineScope,
    private val context: Context,
    private val onOpenStyle: (String) -> Unit,
    private val onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    private val onSelectionChanged: (method: String, sessionId: String?) -> Unit,
    private val onUseForAssistant: (String) -> Unit = onOpenStyle,
    private val onCreatePlainStyle: (suspend (DistillCreateStyleRequest) -> DistillStyleDetail?)? = null,
) {
    private val _state = MutableStateFlow(ForgeShellUiState())
    val state: StateFlow<ForgeShellUiState> = _state.asStateFlow()

    private val workCopyStore = ForgeWorkCopyStore(context, flushScope)
    private val writeMutex = Mutex()
    private val debounceJobs = HashMap<String, Job>()
    private val projectionJobs = HashMap<String, Job>()
    private val freshnessJobs = HashMap<String, Job>()
    private val lastLoadedSessionByMethod = HashMap<String, String>()
    /** Receipts of drafts saved for the first time, by draft id. Only touched while holding [writeMutex]. */
    private val createdSessions = HashMap<String, ForgeReceipt>()
    private var observeJob: Job? = null
    private var activePollJob: Job? = null
    private val foregroundFlow = MutableStateFlow(true)
    private var started = false
    private var externalExtractRunning = false
    private var externalExtractAttention = false
    private var baseMethodStatus = ForgeMethodStatus()

    private data class ActivePollTarget(
        val method: String,
        val sessionId: String,
        val activeRunId: String,
        val restoreGeneration: String?,
        val liveTailStepId: String?,
    )

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun start() {
        if (started) return
        started = true
        foregroundFlow.value = true
        uiScope.launch {
            val gen = refreshLibraryGeneration()
            refreshMethodStatus()
            if (gen != null) {
                loadIsolatedCopies(gen)
                restoreUnsavedCopyIfBlank(_state.value.method, gen)
            }
        }
        observeJob = uiScope.launch {
            service.observe().collect { summaries ->
                handleObservedSummaries(summaries)
            }
        }
        startPollingCoordinator()
    }

    fun dispose() {
        foregroundFlow.value = false
        observeJob?.cancel()
        activePollJob?.cancel()
        debounceJobs.values.forEach { it.cancel() }
        debounceJobs.clear()
        projectionJobs.values.forEach { it.cancel() }
        projectionJobs.clear()
        freshnessJobs.values.forEach { it.cancel() }
        freshnessJobs.clear()
        val records = loadedRecords()
        val detached = _state.value.buffers.values.mapNotNull { captureDetachedFlush(it) }
        if (records.isNotEmpty() || detached.isNotEmpty()) {
            flushScope.launch {
                for (rec in records) {
                    runCatching { workCopyStore.flushRecord(rec) }
                }
                for (snap in detached) {
                    runCatching { flushDetachedSnapshot(snap) }
                }
            }
        }
    }

    fun onPause() {
        foregroundFlow.value = false
        val records = loadedRecords()
        val methods = dirtyFlushableMethods()
        flushScope.launch {
            for (rec in records) {
                runCatching { workCopyStore.flushRecord(rec) }
            }
            for (m in methods) {
                runCatching { flushDraft(m, forceCreate = false) }
            }
        }
    }

    fun onResume() {
        foregroundFlow.value = true
        uiScope.launch {
            val gen = refreshLibraryGeneration()
            refreshMethodStatus()
            if (gen != null) loadIsolatedCopies(gen)
            val buf = _state.value.activeBuffer
            val sid = buf.sessionId
            if (sid != null && !buf.generationStale) {
                refreshActiveSessionIncremental(buf.method, sid, forceFull = true)
            }
        }
    }

    private fun startPollingCoordinator() {
        if (activePollJob?.isActive == true) return
        activePollJob = uiScope.launch {
            combine(foregroundFlow, _state) { fg, curState ->
                if (!fg) return@combine null
                val buf = curState.activeBuffer
                val sid = buf.sessionId ?: return@combine null
                val runId = buf.activeRunId ?: return@combine null
                if (!buf.hasActiveRun || buf.loadingSession || buf.generationStale) return@combine null
                ActivePollTarget(
                    method = buf.method,
                    sessionId = sid,
                    activeRunId = runId,
                    restoreGeneration = buf.restoreGeneration ?: curState.restoreGeneration,
                    liveTailStepId = curState.liveTailStepId,
                )
            }.distinctUntilChanged().collectLatest { target ->
                if (target == null) return@collectLatest
                var delayMs = ACTIVE_POLL_INTERVAL_MS
                while (currentCoroutineContext().isActive) {
                    delay(delayMs)
                    val ok = refreshActiveSessionIncremental(target.method, target.sessionId, includeRunning = true)
                    val tailStepId = target.liveTailStepId
                    val gen = target.restoreGeneration
                    if (tailStepId != null && gen != null) {
                        pollLiveTail(target.method, target.sessionId, target.activeRunId, tailStepId, gen)
                    }
                    delayMs = if (ok) ACTIVE_POLL_INTERVAL_MS else (delayMs * 2).coerceAtMost(ACTIVE_POLL_MAX_BACKOFF_MS)
                }
            }
        }
    }

    fun refreshMethodStatus() {
        uiScope.launch {
            try {
                val status = service.methodStatus()
                baseMethodStatus = status
                publishMergedMethodStatus()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                // Keep last known status badges on transient read failure.
            }
        }
    }

    fun mergeExternalMethodStatus(activeJobs: List<DistillActiveJobItem>) {
        val running = activeJobs.any { it.brief.status.isActive }
        val attention = activeJobs.any {
            it.brief.status == DistillJobStatus.FAILED ||
                it.brief.status == DistillJobStatus.NEEDS_VERIFICATION ||
                it.brief.status == DistillJobStatus.TRUNCATED
        }
        if (running != externalExtractRunning || attention != externalExtractAttention) {
            externalExtractRunning = running
            externalExtractAttention = attention
            publishMergedMethodStatus()
        }
    }

    private fun publishMergedMethodStatus() {
        val running = LinkedHashSet(baseMethodStatus.runningMethods)
        val attention = LinkedHashSet(baseMethodStatus.attentionMethods)
        if (externalExtractRunning) running.add("extract")
        if (externalExtractAttention) attention.add("extract")
        _state.update {
            it.copy(
                methodStatus = baseMethodStatus.copy(
                    runningMethods = running,
                    attentionMethods = attention,
                ),
            )
        }
    }

    // ---- Work Copy & Record State ----

    private fun loadedRecords(): List<ForgeRecordCopy> =
        _state.value.buffers.values.filter { it.isLoaded }.mapNotNull { it.record }

    private fun flushRecordInBackground(buf: ForgeMethodBuffer?) {
        val rec = buf?.takeIf { it.isLoaded }?.record ?: return
        flushScope.launch { runCatching { workCopyStore.flushRecord(rec) } }
    }

    fun workCopy(stepId: String?): WorkCopy {
        val buf = _state.value.activeBuffer
        return buf.record?.workFor(stepId) ?: WorkCopy()
    }

    fun updateWorkCopy(stepId: String?, change: (WorkCopy) -> WorkCopy) {
        val method = _state.value.method
        val stepKey = stepId.orEmpty()
        var needsProjection = false
        var persistedRecord: ForgeRecordCopy? = null

        updateBuffer(method) { buf ->
            if (!buf.isLoaded) return@updateBuffer buf
            val gen = buf.restoreGeneration ?: _state.value.restoreGeneration.orEmpty()
            val curRec = buf.record ?: defaultRecordCopy(method, gen, sessionId = buf.sessionId)
            val prevWork = curRec.byStep[stepKey] ?: WorkCopy()
            val rawNext = change(prevWork)
            if (rawNext == prevWork) return@updateBuffer buf
            val onlyViewChanged = rawNext.copy(activeTab = prevWork.activeTab, anchor = prevWork.anchor) == prevWork

            val contentChanged = rawNext.editsByBlock != prevWork.editsByBlock ||
                rawNext.selectedIds != prevWork.selectedIds ||
                rawNext.originalFormat != prevWork.originalFormat
            val nextSeq = curRec.editSeq + 1
            val finalWork = if (contentChanged) {
                rawNext.copy(
                    editSeq = nextSeq,
                    savedStyleId = null,
                    savedDigest = null,
                )
            } else {
                rawNext
            }
            val nextRec = curRec.copy(
                byStep = curRec.byStep + (stepKey to finalWork),
                activeStepId = if (stepId != null) stepId else curRec.activeStepId,
                editSeq = nextSeq,
            )
            persistedRecord = nextRec
            if (contentChanged && stepId != null && buf.sessionId != null) {
                needsProjection = true
            }
            buf.copy(
                record = nextRec,
                userEdits = if (onlyViewChanged) buf.userEdits else buf.userEdits + 1,
                workCopySaveError = false,
                cachedPreview = if (contentChanged) null else buf.cachedPreview,
                cachedPreviewAction = if (contentChanged) null else buf.cachedPreviewAction,
            )
        }

        persistedRecord?.let { rec ->
            workCopyStore.enqueueSave(rec) {
                updateBuffer(method) { cur ->
                    if (cur.record?.recordKey() == rec.recordKey()) cur.copy(workCopySaveError = true) else cur
                }
            }
        }

        if (needsProjection && stepId != null) {
            requestProjection(stepId)
        }
    }

    /** [recordKey] pins a late report from a pane that is going away to the record it was showing. */
    fun updateAnchor(anchor: ForgeAnchor, recordKey: String? = null) {
        val method = if (recordKey == null) {
            _state.value.method
        } else {
            _state.value.buffers.values.firstOrNull { it.record?.recordKey() == recordKey }?.method ?: return
        }
        var persistedRecord: ForgeRecordCopy? = null
        updateBuffer(method) { buf ->
            if (!buf.isLoaded || (recordKey != null && buf.record?.recordKey() != recordKey)) return@updateBuffer buf
            val gen = buf.restoreGeneration ?: _state.value.restoreGeneration.orEmpty()
            val curRec = buf.record ?: defaultRecordCopy(method, gen, sessionId = buf.sessionId)
            val stepKey = (curRec.activeStepId ?: buf.selectedStepId ?: buf.localDraft.resultId).orEmpty()
            val prevWork = curRec.byStep[stepKey] ?: WorkCopy()
            if (curRec.anchor == anchor && prevWork.anchor == anchor) return@updateBuffer buf
            val nextRec = curRec.copy(
                anchor = anchor,
                byStep = curRec.byStep + (stepKey to prevWork.copy(anchor = anchor)),
                editSeq = curRec.editSeq + 1,
            )
            persistedRecord = nextRec
            buf.copy(record = nextRec)
        }
        persistedRecord?.let { rec ->
            workCopyStore.enqueueSave(rec)
        }
    }

    fun setSegment(segment: String) {
        val method = _state.value.method
        var persistedRecord: ForgeRecordCopy? = null
        updateBuffer(method) { buf ->
            val gen = buf.restoreGeneration ?: _state.value.restoreGeneration.orEmpty()
            val curRec = buf.record ?: defaultRecordCopy(method, gen, sessionId = buf.sessionId)
            if (curRec.segment == segment) return@updateBuffer buf
            val nextRec = curRec.copy(segment = segment, editSeq = curRec.editSeq + 1)
            if (buf.isLoaded) persistedRecord = nextRec
            buf.copy(record = nextRec)
        }
        persistedRecord?.let { workCopyStore.enqueueSave(it) }
    }

    fun retryWorkCopySave() {
        val method = _state.value.method
        val rec = _state.value.buffers[method]?.record ?: return
        uiScope.launch {
            val res = workCopyStore.flushRecord(rec)
            updateBuffer(method) { cur ->
                if (cur.record?.recordKey() == rec.recordKey()) {
                    cur.copy(workCopySaveError = res.isFailure)
                } else cur
            }
        }
    }

    fun retryFailedHydration() {
        val buf = _state.value.activeBuffer
        val sid = buf.sessionId ?: return
        val gate = buf.hydrationGate
        val ids = (gate.failedIds + gate.unloadedIds + buf.failedStepIds).distinct()
        if (ids.isEmpty()) return
        uiScope.launch {
            ensureStepsLoaded(buf.method, sid, ids)
        }
    }

    fun consumeMissingTarget() {
        _state.update { if (it.missingTarget == null) it else it.copy(missingTarget = null) }
    }

    fun triggerMissingTarget(target: ForgeMissingTarget, hint: String?) {
        _state.update { it.copy(missingTarget = target) }
        if (!hint.isNullOrBlank()) {
            onShowMessage(hint, false, null, null)
        }
    }

    fun markResultPresented(stepId: String) {
        updateBuffer(_state.value.method) { buf ->
            if (buf.presentStepId == stepId) buf.copy(presentStepId = null) else buf
        }
    }

    fun viewArrivedResult() {
        val method = _state.value.method
        val buf = _state.value.buffers[method] ?: return
        val arrived = buf.mergedSteps.firstOrNull { it.id == buf.newResultBannerStepId } ?: return
        selectArrivedResult(method, arrived, resultId = arrived.id, present = true)
        requestProjection(arrived.id)
    }

    /** Keeps the draft on screen; the new one stays reachable from the version row. */
    fun dismissArrivedResultBanner() {
        val method = _state.value.method
        val buf = _state.value.buffers[method] ?: return
        val arrived = buf.mergedSteps.firstOrNull { it.id == buf.newResultBannerStepId } ?: return
        val shown = buf.shownSteps.resolveActiveResult(buf.localDraft) ?: return
        selectArrivedResult(method, arrived, resultId = shown.id, present = false)
    }

    private fun selectArrivedResult(method: String, arrived: ForgeStep, resultId: String, present: Boolean) {
        var recordToSave: ForgeRecordCopy? = null
        updateBuffer(method) { cur ->
            val nextDraft = cur.localDraft.copy(resultId = resultId)
            val dirty = nextDraft != cur.serverDraft
            val nextRec = cur.record?.copy(
                baseDraft = cur.serverDraft,
                pendingDraft = nextDraft.takeIf { dirty },
                activeStepId = resultId,
                editSeq = cur.record.editSeq + 1,
            )
            recordToSave = nextRec
            cur.copy(
                localDraft = nextDraft,
                dirty = dirty,
                record = nextRec,
                newResultBannerStepId = null,
                seenResultSeq = maxOf(cur.seenResultSeq ?: 0L, arrived.seq),
                presentStepId = if (present) resultId else null,
            )
        }
        recordToSave?.let { workCopyStore.enqueueSave(it) }
        scheduleDebouncedFlush(method)
    }

    /**
     * Shows a draft that just arrived, unless the user changed input, edits or version since the run
     * started. In that case what is on screen stays and the banner offers the new draft.
     */
    private fun settleArrivedResult(method: String, sessionId: String) {
        updateBuffer(method) { cur ->
            if (cur.sessionId != sessionId) return@updateBuffer cur
            val seen = cur.seenResultSeq ?: return@updateBuffer cur
            val idle = if (cur.hasActiveRun) cur else cur.copy(runStartUserEdits = null)
            val arrived = cur.mergedSteps.filter { it.isRunResult() && it.seq > seen }.maxByOrNull { it.seq }
                ?: return@updateBuffer idle
            // Not read yet: stays hidden until the next refresh can load it.
            if (arrived.output == null) return@updateBuffer cur
            val shown = cur.shownSteps.resolveActiveResult(cur.localDraft)
            val readable = arrived.effectiveAssessment().canSave
            when {
                !readable && shown != null -> idle.copy(seenResultSeq = arrived.seq)
                cur.userEditedSinceRunStart -> cur.copy(newResultBannerStepId = arrived.id)
                else -> {
                    val nextDraft = if (readable) cur.localDraft.copy(resultId = arrived.id) else cur.localDraft
                    idle.copy(
                        localDraft = nextDraft,
                        dirty = nextDraft != cur.serverDraft,
                        record = cur.record?.copy(activeStepId = arrived.id),
                        seenResultSeq = arrived.seq,
                        newResultBannerStepId = null,
                        presentStepId = arrived.id,
                    )
                }
            }
        }
    }

    // ---- Projection, Save Visible, Freshness & Live Tail ----

    fun requestProjection(stepId: String) {
        val method = _state.value.method
        val buf = _state.value.buffers[method] ?: return
        val sid = buf.sessionId ?: return
        if (buf.generationStale) return
        val gen = buf.restoreGeneration ?: _state.value.restoreGeneration ?: return
        val baseRev = buf.summary?.revision ?: 0L
        val recordKey = buf.record?.recordKey()
        val snapshotWork = buf.record?.workFor(stepId) ?: WorkCopy()
        val expectedSeq = snapshotWork.editSeq

        projectionJobs.remove(method)?.cancel()
        updateBuffer(method) { cur ->
            if (cur.sessionId != sid) cur else cur.copy(projecting = true)
        }

        projectionJobs[method] = uiScope.launch {
            try {
                val baseCmd = ForgeCommand(
                    operationId = "",
                    restoreGeneration = gen,
                    baseRevision = baseRev,
                    stepId = stepId,
                    originalFormat = snapshotWork.originalFormat,
                )
                val finalProjection: ForgeProjection
                var reconciledWork: WorkCopy? = null

                if (snapshotWork.selectedIds != null && snapshotWork.editsByBlock.isNotEmpty()) {
                    val baseProj = service.projectResult(
                        sid,
                        ForgeProjectionRequest(
                            command = baseCmd,
                            selectedIds = snapshotWork.selectedIds,
                            editSeq = expectedSeq,
                        ),
                    )
                    val mergedWork = reconcileEditsAgainstProjection(snapshotWork, baseProj.style)
                    reconciledWork = mergedWork
                    finalProjection = if (mergedWork.editsByBlock.isEmpty()) {
                        baseProj
                    } else {
                        service.projectResult(
                            sid,
                            ForgeProjectionRequest(
                                command = baseCmd.copy(edits = mergedWork.editsByBlock),
                                selectedIds = mergedWork.selectedIds,
                                editSeq = expectedSeq,
                            ),
                        )
                    }
                } else {
                    finalProjection = service.projectResult(
                        sid,
                        ForgeProjectionRequest(
                            command = baseCmd.copy(edits = snapshotWork.editsByBlock),
                            selectedIds = snapshotWork.selectedIds,
                            editSeq = expectedSeq,
                        ),
                    )
                }

                updateBuffer(method) { cur ->
                    val latestWork = cur.record?.workFor(stepId) ?: WorkCopy()
                    if (cur.sessionId != sid ||
                        cur.record?.recordKey() != recordKey ||
                        latestWork.editSeq != expectedSeq
                    ) {
                        return@updateBuffer cur.copy(projecting = false)
                    }
                    val nextRec = if (reconciledWork != null && reconciledWork != latestWork && cur.record != null) {
                        cur.record.copy(byStep = cur.record.byStep + (stepId to reconciledWork))
                    } else {
                        cur.record
                    }
                    cur.copy(
                        record = nextRec,
                        projection = finalProjection,
                        projectionStepId = stepId,
                        projecting = false,
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                updateBuffer(method) { cur ->
                    if (cur.sessionId != sid) cur else cur.copy(projecting = false)
                }
                val code = (e as? ForgeFailure)?.code
                if (code == "forge_revision_conflict") {
                    refreshActiveSessionIncremental(method, sid, forceFull = true)
                }
            }
        }
    }

    fun saveVisible(stepId: String) {
        val method = _state.value.method
        uiScope.launch {
            if (_state.value.commandBusy) return@launch
            val preBuf = _state.value.buffers[method] ?: return@launch
            val sid = preBuf.sessionId ?: return@launch
            val clickedWork = preBuf.record?.workFor(stepId) ?: WorkCopy()
            if (clickedWork.conflictBlockIds.isNotEmpty()) {
                triggerMissingTarget(
                    ForgeMissingTarget("result", clickedWork.conflictBlockIds.first()),
                    context.getString(R.string.forge_shell_hint_resolve_edit_conflict),
                )
                return@launch
            }
            val clickedSeq = clickedWork.editSeq
            val clickedRecordKey = preBuf.record?.recordKey()

            _state.update { it.copy(commandBusy = true) }
            try {
                val ready = if (preBuf.dirty) {
                    readyForAction(method, forceCreate = false) ?: return@launch
                } else {
                    FlushResult.Ready(
                        sessionId = sid,
                        revision = preBuf.summary?.revision ?: 0L,
                        restoreGeneration = preBuf.restoreGeneration ?: ensureRestoreGeneration(),
                    )
                }

                val bufAfterFlush = _state.value.buffers[method] ?: return@launch
                if (bufAfterFlush.sessionId != ready.sessionId || bufAfterFlush.record?.recordKey() != clickedRecordKey) {
                    return@launch
                }
                val currentWorkBeforeProj = bufAfterFlush.record?.workFor(stepId) ?: WorkCopy()
                if (currentWorkBeforeProj.editSeq != clickedSeq) {
                    onShowMessage(context.getString(R.string.forge_shell_hint_projecting_wait), false, null, null)
                    return@launch
                }

                val proj = if (bufAfterFlush.projection != null &&
                    bufAfterFlush.projectionStepId == stepId &&
                    bufAfterFlush.projection.editSeq == clickedSeq &&
                    !bufAfterFlush.projecting
                ) {
                    bufAfterFlush.projection
                } else {
                    val freshProj = service.projectResult(
                        ready.sessionId,
                        ForgeProjectionRequest(
                            command = ForgeCommand(
                                operationId = "",
                                restoreGeneration = ready.restoreGeneration,
                                baseRevision = ready.revision,
                                stepId = stepId,
                                edits = clickedWork.editsByBlock,
                                originalFormat = clickedWork.originalFormat,
                            ),
                            selectedIds = clickedWork.selectedIds,
                            editSeq = clickedSeq,
                        ),
                    )
                    val afterProjWork = _state.value.buffers[method]?.record?.workFor(stepId) ?: WorkCopy()
                    if (afterProjWork.editSeq != clickedSeq) {
                        // User edited while waiting for projection; do not silently save the stale screen.
                        onShowMessage(context.getString(R.string.forge_shell_hint_projecting_wait), false, null, null)
                        return@launch
                    }
                    updateBuffer(method) { cur ->
                        if (cur.sessionId == ready.sessionId) {
                            cur.copy(projection = freshProj, projectionStepId = stepId, projecting = false)
                        } else cur
                    }
                    freshProj
                }

                val step = bufAfterFlush.mergedSteps.firstOrNull { it.id == stepId }
                val resolvedName = resolveStyleSaveName(
                    method = method,
                    userSaveName = clickedWork.saveName,
                    step = step,
                    draft = bufAfterFlush.localDraft,
                )
                val saveKey = "${ready.sessionId}|$stepId|$clickedSeq|${proj.digest}|$resolvedName"
                val opId = if (bufAfterFlush.pendingSaveKey == saveKey && !bufAfterFlush.pendingSaveOpId.isNullOrBlank()) {
                    bufAfterFlush.pendingSaveOpId
                } else {
                    newOperationId()
                }
                updateBuffer(method) { cur ->
                    if (cur.sessionId == ready.sessionId) cur.copy(pendingSaveKey = saveKey, pendingSaveOpId = opId) else cur
                }

                val receipt = service.saveVisible(
                    ready.sessionId,
                    ForgeProjectionRequest(
                        command = ForgeCommand(
                            operationId = opId,
                            restoreGeneration = ready.restoreGeneration,
                            baseRevision = ready.revision,
                            stepId = stepId,
                            edits = clickedWork.editsByBlock,
                            name = resolvedName,
                            originalFormat = clickedWork.originalFormat,
                        ),
                        selectedIds = clickedWork.selectedIds,
                        editSeq = clickedSeq,
                        expectedDigest = proj.digest,
                    ),
                )

                val savedStyleId = receipt.styleId
                var stillMatchesSubmitted = false
                var recordToPersist: ForgeRecordCopy? = null
                updateBuffer(method) { cur ->
                    if (cur.sessionId != ready.sessionId) return@updateBuffer cur
                    val latestWork = cur.record?.workFor(stepId) ?: WorkCopy()
                    stillMatchesSubmitted = latestWork.editSeq == clickedSeq
                    val nextRec = if (stillMatchesSubmitted && cur.record != null && !savedStyleId.isNullOrBlank()) {
                        cur.record.copy(
                            byStep = cur.record.byStep + (
                                stepId to latestWork.copy(
                                    savedStyleId = savedStyleId,
                                    savedDigest = proj.digest,
                                    saveName = resolvedName,
                                )
                            ),
                        ).also { recordToPersist = it }
                    } else {
                        cur.record
                    }
                    cur.copy(
                        record = nextRec,
                        pendingSaveKey = null,
                        pendingSaveOpId = null,
                    )
                }
                recordToPersist?.let { workCopyStore.enqueueSave(it) }

                val toastMsg = if (stillMatchesSubmitted) {
                    context.getString(R.string.forge_shell_saved_style_toast)
                } else {
                    context.getString(R.string.forge_shell_saved_prev_version_toast)
                }
                onShowMessage(
                    toastMsg,
                    false,
                    savedStyleId?.let { context.getString(R.string.forge_shell_open_style_action) },
                    savedStyleId?.let { id -> { onOpenStyle(id) } },
                )
                refreshActiveSessionIncremental(method, ready.sessionId, forceFull = true)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                val code = (e as? ForgeFailure)?.code
                if (code == "forge_projection_changed") {
                    updateBuffer(method) { it.copy(pendingSaveKey = null, pendingSaveOpId = null) }
                    requestProjection(stepId)
                }
                applyBufferError(method, e)
            } finally {
                _state.update { it.copy(commandBusy = false) }
            }
        }
    }

    fun refreshFreshness(command: ForgeCommand) {
        val method = _state.value.method
        if (method != "blend" && method != "temper") return
        val buf = _state.value.buffers[method] ?: return
        val sid = buf.sessionId ?: return
        if (buf.generationStale || buf.dirty) return
        val gen = buf.restoreGeneration ?: _state.value.restoreGeneration ?: return
        val rev = buf.summary?.revision ?: 0L
        val analysisId = command.stepId ?: buf.localDraft.analysisId ?: return

        freshnessJobs.remove(method)?.cancel()
        freshnessJobs[method] = uiScope.launch {
            try {
                val filled = command.copy(
                    restoreGeneration = gen,
                    baseRevision = rev,
                    stepId = analysisId,
                )
                val result = service.analysisFreshness(sid, filled)
                updateBuffer(method) { cur ->
                    if (cur.sessionId == sid && (cur.summary?.revision ?: 0L) == rev) {
                        cur.copy(freshness = result)
                    } else cur
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                // Keep previous freshness state on transient read failure.
            }
        }
    }

    fun showLiveTail(stepId: String?) {
        _state.update { it.copy(liveTailStepId = stepId) }
        val method = _state.value.method
        if (stepId == null) {
            updateBuffer(method) { it.copy(liveTail = null) }
            return
        }
        val buf = _state.value.buffers[method] ?: return
        val sid = buf.sessionId ?: return
        val runId = buf.activeRunId ?: return
        val gen = buf.restoreGeneration ?: _state.value.restoreGeneration ?: return
        uiScope.launch {
            pollLiveTail(method, sid, runId, stepId, gen)
        }
    }

    private suspend fun pollLiveTail(
        method: String,
        sessionId: String,
        runId: String,
        stepId: String,
        generation: String,
    ) {
        try {
            val tail = service.liveTail(sessionId, runId, stepId, generation)
            updateBuffer(method) { cur ->
                if (cur.sessionId == sessionId &&
                    cur.activeRunId == runId &&
                    _state.value.liveTailStepId == stepId
                ) {
                    cur.copy(liveTail = tail)
                } else cur
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            if ((e as? ForgeFailure)?.code == "forge_live_ended") {
                _state.update { if (it.liveTailStepId == stepId) it.copy(liveTailStepId = null) else it }
                updateBuffer(method) { cur ->
                    if (cur.sessionId == sessionId) cur.copy(liveTail = null) else cur
                }
                ensureStepsLoaded(method, sessionId, listOf(stepId))
            }
        }
    }

    // ---- Action Dispatch ----

    fun dispatch(action: ForgeAction) {
        if (action.missingTarget != null) {
            triggerMissingTarget(action.missingTarget, action.hint)
            return
        }
        when (action.verb) {
            "stop" -> {
                stopActiveRun()
            }
            "source", "evidence", "primary", "ratio" -> {
                setSegment(action.verb)
            }
            "save-visible" -> {
                val buf = _state.value.activeBuffer
                val stepId = action.command.stepId ?: buf.mergedSteps.resolveActiveResult(buf.localDraft)?.id ?: return
                saveVisible(stepId)
            }
            "assistant" -> {
                val styleId = action.command.targetId?.takeIf { it.isNotBlank() } ?: return
                onUseForAssistant(styleId)
            }
            "copy-draft" -> {
                createPlainStyleFromRaw(action.command.stepId, action.command.name)
            }
            "preview" -> {
                executeCommand("preview", action.command)
            }
            "runs" -> {
                val trialKind = action.command.action in TRIAL_ACTIONS
                val targetStepId = action.command.stepId
                if (trialKind && !targetStepId.isNullOrBlank()) {
                    val resultWork = workCopy(targetStepId)
                    if (resultWork.needsMaterializing()) {
                        materializeProjectionThen(targetStepId, resultWork) { stepId ->
                            executeCommand("runs", action.command.copy(stepId = stepId))
                        }
                        return
                    }
                }
                executeCommand("runs", action.command)
            }
            else -> {
                executeCommand(action.verb, action.command)
            }
        }
    }

    fun openPreview(action: ForgeAction, alternatives: List<ForgeAction> = emptyList()) {
        if (action.missingTarget != null) {
            triggerMissingTarget(action.missingTarget, action.hint)
            return
        }
        val method = _state.value.method
        val cmd = action.command
        val sourceStepId = cmd.stepId
        if (cmd.action in TRIAL_ACTIONS && !sourceStepId.isNullOrBlank()) {
            val resultWork = workCopy(sourceStepId)
            if (resultWork.needsMaterializing()) {
                // Preview exactly the text on screen, not the draft before its edits.
                materializeProjectionThen(sourceStepId, resultWork) { stepId ->
                    fun moved(item: ForgeAction): ForgeAction =
                        if (item.command.stepId == sourceStepId) item.copy(command = item.command.copy(stepId = stepId)) else item
                    openPreview(moved(action), alternatives.map(::moved))
                }
                return
            }
        }
        uiScope.launch {
            if (_state.value.commandBusy) return@launch
            _state.update { it.copy(commandBusy = true) }
            try {
                val ready = readyForAction(method) ?: return@launch
                val filled = cmd.copy(
                    operationId = cmd.operationId.ifBlank { newOperationId() },
                    restoreGeneration = ready.restoreGeneration,
                    baseRevision = ready.revision,
                    draft = null,
                )
                runPreview(method, ready.sessionId, filled, availableActions = alternatives)
            } finally {
                _state.update { it.copy(commandBusy = false) }
            }
        }
    }

    fun switchPreviewAction(action: ForgeAction) {
        val currentDialog = _state.value.previewDialog ?: return
        openPreview(action, currentDialog.availableActions)
    }

    private fun WorkCopy.needsMaterializing(): Boolean =
        selectedIds != null || editsByBlock.isNotEmpty()

    private fun materializeProjectionThen(
        sourceStepId: String,
        resultWork: WorkCopy,
        onReady: (stepId: String) -> Unit,
    ) {
        val method = _state.value.method
        val conflictBlockId = resultWork.conflictBlockIds.firstOrNull()
        if (conflictBlockId != null) {
            triggerMissingTarget(
                ForgeMissingTarget("result", conflictBlockId),
                context.getString(R.string.forge_shell_hint_resolve_edit_conflict),
            )
            return
        }
        uiScope.launch {
            if (_state.value.commandBusy) return@launch
            val sid = _state.value.buffers[method]?.sessionId ?: return@launch
            _state.update { it.copy(commandBusy = true) }
            try {
                val ready = readyForAction(method)
                if (ready == null) {
                    _state.update { it.copy(commandBusy = false) }
                    return@launch
                }
                var currentStepId = sourceStepId
                var currentRev = ready.revision
                if (resultWork.selectedIds != null) {
                    val applyReceipt = service.mutate(
                        id = ready.sessionId,
                        verb = "draft",
                        cmd = ForgeCommand(
                            operationId = newOperationId(),
                            restoreGeneration = ready.restoreGeneration,
                            baseRevision = currentRev,
                            action = "apply",
                            stepId = currentStepId,
                            itemIds = resultWork.selectedIds.toList(),
                            originalFormat = resultWork.originalFormat,
                        ),
                    )
                    currentStepId = applyReceipt.stepId ?: currentStepId
                    currentRev = applyReceipt.revision
                }
                if (resultWork.editsByBlock.isNotEmpty()) {
                    val editReceipt = service.mutate(
                        id = ready.sessionId,
                        verb = "draft",
                        cmd = ForgeCommand(
                            operationId = newOperationId(),
                            restoreGeneration = ready.restoreGeneration,
                            baseRevision = currentRev,
                            action = "edit",
                            stepId = currentStepId,
                            edits = resultWork.editsByBlock,
                        ),
                    )
                    currentStepId = editReceipt.stepId ?: currentStepId
                    currentRev = editReceipt.revision
                }
                refreshActiveSessionIncremental(method, ready.sessionId, forceFull = true)
                _state.update { it.copy(commandBusy = false) }
                if (_state.value.method != method) return@launch
                if (currentStepId != sourceStepId) {
                    updateWorkCopy(currentStepId) {
                        it.copy(saveName = it.saveName ?: resultWork.saveName, activeTab = resultWork.activeTab)
                    }
                }
                onReady(currentStepId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                _state.update { it.copy(commandBusy = false) }
                refreshActiveSessionIncremental(method, sid, forceFull = true)
                applyBufferError(method, e)
            }
        }
    }

    private fun createPlainStyleFromRaw(stepId: String?, preferredName: String) {
        val creator = onCreatePlainStyle ?: return
        val method = _state.value.method
        val buf = _state.value.buffers[method] ?: return
        val step = if (!stepId.isNullOrBlank()) {
            buf.mergedSteps.firstOrNull { it.id == stepId }
        } else {
            buf.mergedSteps.resolveRawOnlyResult(buf.localDraft)
        }
        val editedRaw = step?.id?.let { buf.record?.workFor(it)?.editsByBlock?.get("raw") }
        val rawText = editedRaw?.takeIf { it.isNotBlank() } ?: step?.output?.text.orEmpty()
        uiScope.launch {
            if (_state.value.commandBusy) return@launch
            _state.update { it.copy(commandBusy = true) }
            try {
                val resolvedName = resolveStyleSaveName(method, preferredName.ifBlank { null }, step, buf.localDraft)
                val rawKey = "raw|${buf.sessionId}|${step?.id.orEmpty()}|$resolvedName"
                val opId = if (buf.pendingSaveKey == rawKey && !buf.pendingSaveOpId.isNullOrBlank()) {
                    buf.pendingSaveOpId
                } else {
                    newOperationId()
                }
                val styleId = if (buf.pendingSaveKey == rawKey && !buf.pendingRawStyleId.isNullOrBlank()) {
                    buf.pendingRawStyleId
                } else {
                    Uuid.random().toString()
                }
                updateBuffer(method) {
                    it.copy(pendingSaveKey = rawKey, pendingSaveOpId = opId, pendingRawStyleId = styleId)
                }
                val request = if (rawText.isNotBlank()) {
                    DistillCreateStyleRequest(
                        operationId = opId,
                        styleId = styleId,
                        name = resolvedName,
                        blocks = listOf(
                            DistillBlock(
                                title = context.getString(R.string.forge_shell_unclassified_block),
                                content = rawText,
                            ),
                        ),
                    )
                } else {
                    // D part #4: When completely empty, create an editable blank style without claiming a saved model output.
                    DistillCreateStyleRequest(
                        operationId = opId,
                        styleId = styleId,
                        name = resolvedName,
                    )
                }
                val created = creator(request)
                updateBuffer(method) {
                    it.copy(pendingSaveKey = null, pendingSaveOpId = null, pendingRawStyleId = null)
                }
                if (created != null) {
                    if (rawText.isNotBlank()) {
                        onShowMessage(
                            context.getString(R.string.forge_shell_saved_style_toast),
                            false,
                            context.getString(R.string.forge_shell_open_style_action),
                        ) { onOpenStyle(created.id) }
                    } else {
                        onOpenStyle(created.id)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                applyBufferError(method, e)
            } finally {
                _state.update { it.copy(commandBusy = false) }
            }
        }
    }

    // ---- Navigation & Session Selection ----

    fun syncRoute(method: String, sessionId: String?) {
        val normalized = normalizeForgeMethod(method)
        val current = _state.value
        val existingBuf = current.buffers[normalized]
        if (current.method == normalized && existingBuf != null && (sessionId == null || existingBuf.sessionId == sessionId)) {
            if (sessionId != null && existingBuf.summary == null && !existingBuf.loadingSession) {
                loadSessionIntoBuffer(normalized, sessionId, silentMissing = true)
            }
            return
        }
        selectMethod(normalized, explicitSessionId = sessionId, emitSelection = false)
    }

    fun selectMethod(
        method: String,
        explicitSessionId: String? = null,
        emitSelection: Boolean = true,
    ) {
        val targetMethod = normalizeForgeMethod(method)
        val prevMethod = _state.value.method
        if (prevMethod != targetMethod) {
            val prevBuf = _state.value.buffers[prevMethod]
            flushRecordInBackground(prevBuf)
            if (prevBuf != null && prevBuf.dirty && !prevBuf.generationStale && prevBuf.conflict == null &&
                (prevBuf.sessionId != null || prevBuf.localDraft.hasSubstantiveInput(prevMethod))
            ) {
                flushScope.launch {
                    runCatching { flushDraft(prevMethod) }
                }
            }
        }

        val existing = _state.value.buffers[targetMethod]
        if (explicitSessionId != null && existing != null && existing.sessionId != explicitSessionId) {
            detachBuffer(existing)
        }
        val targetSessionId = explicitSessionId
            ?: existing?.sessionId
            ?: lastLoadedSessionByMethod[targetMethod]
            ?: prefs.getString(methodSessionPrefKey(targetMethod), null)?.takeIf { it.isNotBlank() }

        val desiredSegment = if (targetMethod == "extract" && explicitSessionId != null) {
            "evidence"
        } else {
            existing?.record?.segment?.ifBlank { defaultSegmentForMethod(targetMethod) }
                ?: defaultSegmentForMethod(targetMethod)
        }

        _state.update { prev ->
            val gen = prev.restoreGeneration.orEmpty()
            val buf = existing?.let {
                if (targetMethod == "extract" && explicitSessionId != null) {
                    val rec = (it.record ?: defaultRecordCopy(targetMethod, gen, sessionId = targetSessionId))
                        .copy(segment = "evidence")
                    it.copy(record = rec)
                } else it
            } ?: ForgeMethodBuffer(
                method = targetMethod,
                sessionId = targetSessionId,
                restoreGeneration = prev.restoreGeneration,
                record = defaultRecordCopy(targetMethod, gen, sessionId = targetSessionId, segment = desiredSegment),
            )
            prev.copy(
                method = targetMethod,
                buffers = prev.buffers + (targetMethod to buf),
                retryConfirm = null,
                liveTailStepId = null,
                missingTarget = null,
            )
        }

        if (emitSelection) {
            onSelectionChanged(targetMethod, targetSessionId)
        }

        if (targetSessionId != null) {
            val currentBuf = _state.value.buffers[targetMethod]
            if (currentBuf == null || currentBuf.sessionId != targetSessionId || currentBuf.summary == null) {
                loadSessionIntoBuffer(targetMethod, targetSessionId, silentMissing = explicitSessionId == null)
            } else {
                uiScope.launch {
                    refreshActiveSessionIncremental(targetMethod, targetSessionId)
                }
            }
        } else {
            val gen = _state.value.restoreGeneration
            if (gen != null) {
                uiScope.launch { restoreUnsavedCopyIfBlank(targetMethod, gen) }
            }
        }
    }

    fun startNewSession(
        method: String = _state.value.method,
        initialDraft: ForgeDraft = ForgeDraft(),
        showNotice: Boolean = false,
    ) {
        val targetMethod = normalizeForgeMethod(method)
        val prevBuf = _state.value.buffers[targetMethod]
        val hadPrevContent = prevBuf?.hasContent == true
        detachBuffer(prevBuf)
        debounceJobs.remove(targetMethod)?.cancel()
        projectionJobs.remove(targetMethod)?.cancel()
        freshnessJobs.remove(targetMethod)?.cancel()
        lastLoadedSessionByMethod.remove(targetMethod)
        prefs.edit().remove(methodSessionPrefKey(targetMethod)).apply()

        val gen = _state.value.restoreGeneration
        val freshRec = defaultRecordCopy(
            method = targetMethod,
            restoreGeneration = gen.orEmpty(),
            sessionId = null,
            segment = if (targetMethod == "extract" && initialDraft.sources.isNotEmpty()) "evidence" else defaultSegmentForMethod(targetMethod),
        ).copy(
            pendingDraft = if (initialDraft != ForgeDraft()) initialDraft else null,
            editSeq = 1,
        )
        val fresh = ForgeMethodBuffer(
            method = targetMethod,
            sessionId = null,
            restoreGeneration = gen,
            serverDraft = ForgeDraft(),
            localDraft = initialDraft,
            dirty = initialDraft != ForgeDraft(),
            record = freshRec,
        )
        _state.update { prev ->
            prev.withoutOverlays().copy(
                method = targetMethod,
                buffers = prev.buffers + (targetMethod to fresh),
                liveTailStepId = null,
                missingTarget = null,
            )
        }
        if (freshRec.pendingDraft != null) workCopyStore.enqueueSave(freshRec)
        onSelectionChanged(targetMethod, null)
        if (showNotice && hadPrevContent) {
            onShowMessage(context.getString(R.string.forge_shell_new_opened_toast), false, null, null)
        }
    }

    fun openSession(summary: ForgeSummary) {
        val targetMethod = normalizeForgeMethod(summary.method)
        val prevMethod = _state.value.method
        val prevBuf = _state.value.buffers[prevMethod]
        if (prevBuf != null && prevBuf.sessionId != summary.id) {
            flushRecordInBackground(prevBuf)
            if (prevMethod == targetMethod) {
                detachBuffer(prevBuf)
            } else if (prevBuf.dirty && !prevBuf.generationStale && prevBuf.conflict == null &&
                (prevBuf.sessionId != null || prevBuf.localDraft.hasSubstantiveInput(prevMethod))
            ) {
                flushScope.launch {
                    runCatching { flushDraft(prevMethod) }
                }
            }
        }
        if (prevMethod != targetMethod) {
            val existingTargetBuf = _state.value.buffers[targetMethod]
            if (existingTargetBuf != null && existingTargetBuf.sessionId != summary.id) {
                detachBuffer(existingTargetBuf)
            }
        }
        debounceJobs.remove(targetMethod)?.cancel()
        projectionJobs.remove(targetMethod)?.cancel()
        freshnessJobs.remove(targetMethod)?.cancel()
        _state.update {
            it.withoutOverlays().copy(
                method = targetMethod,
                liveTailStepId = null,
                missingTarget = null,
            )
        }
        rememberMethodSession(targetMethod, summary.id)
        onSelectionChanged(targetMethod, summary.id)
        loadSessionIntoBuffer(
            method = targetMethod,
            sessionId = summary.id,
            silentMissing = false,
            forceSegment = if (targetMethod == "extract") "evidence" else null,
        )
    }

    fun onDraftChange(nextDraft: ForgeDraft) {
        val method = _state.value.method
        val prevBuf = _state.value.buffers[method]
        if (prevBuf?.isLoaded == false) return
        val newlyReferencedSteps = buildList {
            nextDraft.resultId?.takeIf { it != prevBuf?.localDraft?.resultId }?.let(::add)
            nextDraft.analysisId?.takeIf { it != prevBuf?.localDraft?.analysisId }?.let(::add)
        }
        var recordToSave: ForgeRecordCopy? = null
        updateBuffer(method) { buf ->
            if (buf.localDraft == nextDraft) {
                buf
            } else {
                val dirty = nextDraft != buf.serverDraft
                val gen = buf.restoreGeneration ?: _state.value.restoreGeneration.orEmpty()
                val curRec = buf.record ?: defaultRecordCopy(method, gen, sessionId = buf.sessionId)
                val nextRec = curRec.copy(
                    baseRevision = buf.summary?.revision ?: curRec.baseRevision,
                    baseDraft = buf.serverDraft,
                    pendingDraft = if (dirty) nextDraft else null,
                    activeStepId = nextDraft.resultId ?: curRec.activeStepId,
                    editSeq = curRec.editSeq + 1,
                )
                recordToSave = nextRec
                buf.copy(
                    localDraft = nextDraft,
                    dirty = dirty,
                    userEdits = buf.userEdits + 1,
                    record = nextRec,
                    errorMessage = null,
                    errorCode = null,
                    errorHttpStatus = null,
                    errorCanRetryNonStream = false,
                    cachedPreview = null,
                    cachedPreviewAction = null,
                    pendingCreateOpId = if (buf.pendingCreateSnapshot == nextDraft) buf.pendingCreateOpId else null,
                    pendingCreateSnapshot = if (buf.pendingCreateSnapshot == nextDraft) buf.pendingCreateSnapshot else null,
                    pendingDraftOpId = if (buf.pendingDraftSnapshot == nextDraft) buf.pendingDraftOpId else null,
                    pendingDraftSnapshot = if (buf.pendingDraftSnapshot == nextDraft) buf.pendingDraftSnapshot else null,
                )
            }
        }
        recordToSave?.let { rec ->
            workCopyStore.enqueueSave(rec) {
                updateBuffer(method) { cur ->
                    if (cur.record?.recordKey() == rec.recordKey()) cur.copy(workCopySaveError = true) else cur
                }
            }
        }
        val sid = _state.value.buffers[method]?.sessionId
        if (sid != null && newlyReferencedSteps.isNotEmpty()) {
            uiScope.launch { ensureStepsLoaded(method, sid, newlyReferencedSteps) }
            if (nextDraft.resultId != null && nextDraft.resultId != prevBuf?.localDraft?.resultId) {
                requestProjection(nextDraft.resultId)
            }
        }
        scheduleDebouncedFlush(method)
    }

    fun saveNow() {
        val method = _state.value.method
        uiScope.launch {
            flushDraft(method, forceCreate = true)
        }
    }

    fun dismissError() {
        updateBuffer(_state.value.method) {
            it.copy(
                errorMessage = null,
                errorCode = null,
                errorHttpStatus = null,
                errorCanRetryNonStream = false,
            )
        }
    }

    fun selectStep(stepId: String?) {
        val method = _state.value.method
        updateBuffer(method) { buf ->
            val nextRec = buf.record?.copy(activeStepId = stepId ?: buf.record.activeStepId)
            buf.copy(selectedStepId = stepId, record = nextRec)
        }
        val buf = _state.value.buffers[method]
        val sid = buf?.sessionId
        if (sid != null && stepId != null) {
            val step = buf.steps.firstOrNull { it.id == stepId }
            if (step?.status == "running") {
                showLiveTail(stepId)
            } else {
                showLiveTail(null)
                uiScope.launch { ensureStepsLoaded(method, sid, listOf(stepId)) }
            }
        } else {
            showLiveTail(null)
        }
    }

    fun loadMoreStepText(stepId: String) {
        val method = _state.value.method
        val buf = _state.value.buffers[method] ?: return
        val sid = buf.sessionId ?: return
        val current = buf.loadedSteps[stepId] ?: buf.steps.firstOrNull { it.id == stepId } ?: return
        if (current.end >= current.total && current.total > 0) return
        if (stepId in buf.loadingStepIds) return
        uiScope.launch {
            updateBuffer(method) { it.copy(loadingStepIds = it.loadingStepIds + stepId) }
            try {
                val nextStart = current.end.coerceAtLeast(0)
                val nextEnd = nextStart + STEP_TEXT_PAGE_SIZE
                val page = service.step(sid, stepId, start = nextStart, end = nextEnd)
                val prevText = current.output?.text.orEmpty()
                val appendedText = page.output?.text.orEmpty()
                val combined = if (nextStart > 0 && prevText.isNotEmpty()) {
                    page.copy(
                        start = 0,
                        end = page.end,
                        assessment = current.assessment ?: page.assessment,
                        output = (current.output ?: page.output)?.copy(text = prevText + appendedText),
                    )
                } else {
                    page
                }
                updateBuffer(method) { b ->
                    if (b.sessionId != sid) b
                    else b.copy(
                        loadedSteps = b.loadedSteps + (stepId to combined),
                        loadingStepIds = b.loadingStepIds - stepId,
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                updateBuffer(method) { b -> b.copy(loadingStepIds = b.loadingStepIds - stepId) }
                applyBufferError(method, e)
            }
        }
    }

    // ---- Modal Controls & Back Interception ----

    fun setHistorySheetOpen(open: Boolean) {
        _state.update { prev ->
            if (open) prev.withoutOverlays().copy(historySheetOpen = true)
            else prev.copy(historySheetOpen = false)
        }
        if (open) {
            refreshMethodStatus()
            uiScope.launch { loadTrash() }
        }
    }

    fun setModelsSheetOpen(open: Boolean) {
        _state.update { prev ->
            if (open) prev.withoutOverlays().copy(modelsSheetOpen = true)
            else prev.copy(modelsSheetOpen = false)
        }
    }

    fun setStepsSheetOpen(open: Boolean) {
        _state.update { prev ->
            if (open) prev.withoutOverlays().copy(stepsSheetOpen = true)
            else prev.copy(stepsSheetOpen = false, liveTailStepId = null)
        }
        if (open) {
            val buf = _state.value.activeBuffer
            val sid = buf.sessionId
            if (sid != null) {
                uiScope.launch { refreshActiveSessionIncremental(buf.method, sid, includeRunning = true) }
            }
        } else {
            updateBuffer(_state.value.method) { it.copy(liveTail = null) }
        }
    }

    fun setRecoverySheetOpen(open: Boolean) {
        _state.update { prev ->
            if (open) prev.withoutOverlays().copy(recoverySheetOpen = true)
            else prev.copy(recoverySheetOpen = false)
        }
    }

    fun setMoreSheetOpen(open: Boolean) {
        _state.update { prev ->
            if (open) prev.withoutOverlays().copy(moreSheetOpen = true)
            else prev.copy(moreSheetOpen = false)
        }
    }

    fun openConflictDialog() {
        _state.update { it.withoutOverlays() }
        updateBuffer(_state.value.method) { buf ->
            val conflict = buf.conflict ?: return@updateBuffer buf
            buf.copy(conflict = conflict.copy(localDraft = buf.localDraft, dialogOpen = true))
        }
    }

    fun dismissConflictDialog() {
        updateBuffer(_state.value.method) { buf ->
            val conflict = buf.conflict ?: return@updateBuffer buf
            buf.copy(conflict = conflict.copy(dialogOpen = false))
        }
    }

    fun dismissPreviewDialog() {
        _state.update { it.copy(previewDialog = null) }
    }

    fun dismissRetryConfirm() {
        _state.update { it.copy(retryConfirm = null) }
    }

    fun dismissIncomingPlacement() {
        _state.update { it.copy(incomingPlacement = null) }
    }

    fun dismissTransferPlacement() {
        _state.update { it.copy(transferPlacement = null) }
    }

    fun hasOpenOverlay(): Boolean {
        val s = _state.value
        return s.retryConfirm != null ||
            s.transferPlacement != null ||
            s.incomingPlacement != null ||
            s.activeBuffer.conflict?.dialogOpen == true ||
            s.previewDialog != null ||
            s.stepsSheetOpen ||
            s.modelsSheetOpen ||
            s.historySheetOpen ||
            s.recoverySheetOpen ||
            s.moreSheetOpen
    }

    fun dismissTopOverlay(): Boolean {
        val s = _state.value
        return when {
            s.retryConfirm != null -> {
                _state.update { it.copy(retryConfirm = null) }
                true
            }
            s.transferPlacement != null -> {
                _state.update { it.copy(transferPlacement = null) }
                true
            }
            s.incomingPlacement != null -> {
                _state.update { it.copy(incomingPlacement = null) }
                true
            }
            s.activeBuffer.conflict?.dialogOpen == true -> {
                dismissConflictDialog()
                true
            }
            s.previewDialog != null -> {
                _state.update { it.copy(previewDialog = null) }
                true
            }
            s.stepsSheetOpen -> {
                setStepsSheetOpen(false)
                true
            }
            s.modelsSheetOpen -> {
                _state.update { it.copy(modelsSheetOpen = false) }
                true
            }
            s.historySheetOpen -> {
                _state.update { it.copy(historySheetOpen = false) }
                true
            }
            s.recoverySheetOpen -> {
                _state.update { it.copy(recoverySheetOpen = false) }
                true
            }
            s.moreSheetOpen -> {
                _state.update { it.copy(moreSheetOpen = false) }
                true
            }
            else -> false
        }
    }

    // ---- Isolated Pre-Restore Copies ----

    private suspend fun loadIsolatedCopies(currentGen: String) {
        val copies = workCopyStore.listIsolatedCopies(currentGen)
        _state.update { it.copy(isolatedCopies = copies) }
    }

    fun copyIsolatedToNewSession(copy: ForgeRecordCopy) {
        val rawDraft = copy.pendingDraft ?: copy.baseDraft ?: ForgeDraft()
        val sanitized = sanitizeDraftForNewSession(rawDraft)
        startNewSession(method = copy.method, initialDraft = sanitized, showNotice = false)
        scheduleDebouncedFlush(copy.method)
        onShowMessage(context.getString(R.string.forge_shell_new_opened_toast), false, null, null)
    }

    fun deleteIsolatedCopy(copy: ForgeRecordCopy) {
        uiScope.launch {
            workCopyStore.deleteIsolatedCopy(copy)
            val gen = _state.value.restoreGeneration
            if (gen != null) loadIsolatedCopies(gen)
        }
    }

    // ---- Incoming Material Placement ----

    fun hasExistingTargetSession(method: String): Boolean {
        val normalized = normalizeForgeMethod(method)
        val buf = _state.value.buffers[normalized]
        if (buf != null && buf.hasContent) return true
        val prefId = prefs.getString(methodSessionPrefKey(normalized), null)?.takeIf { it.isNotBlank() }
        if (prefId != null && _state.value.summaries.any { it.id == prefId && it.deletedAt == null }) return true
        return _state.value.summaries.any { it.method == normalized && it.deletedAt == null }
    }

    fun acceptIncomingMaterial(material: ForgeIncomingMaterial) {
        val defaultMethod = material.suggestedMethod
            ?.let(::normalizeForgeMethod)
            ?: _state.value.method.takeIf { it != "heart" && it != "extract" }
            ?: "blend"
        if (material.suggestedMethod != null && !hasExistingTargetSession(defaultMethod)) {
            applyIncomingAsNew(material, defaultMethod)
        } else {
            _state.update {
                it.withoutOverlays().copy(
                    incomingPlacement = ForgeIncomingPlacementState(
                        material = material,
                        targetMethod = defaultMethod,
                    ),
                )
            }
        }
    }

    fun setIncomingTargetMethod(method: String) {
        val normalized = normalizeForgeMethod(method)
        _state.update { prev ->
            val current = prev.incomingPlacement ?: return@update prev
            prev.copy(incomingPlacement = current.copy(targetMethod = normalized))
        }
    }

    fun applyIncomingAsNew(material: ForgeIncomingMaterial, method: String) {
        val targetMethod = normalizeForgeMethod(method)
        _state.update { it.copy(incomingPlacement = null) }
        val draft = ForgeDraft(
            title = material.label.take(40),
            sources = listOf(material.source),
        )
        startNewSession(targetMethod, initialDraft = draft)
        scheduleDebouncedFlush(targetMethod)
        onShowMessage(
            context.getString(R.string.forge_shell_incoming_added_toast, material.label.ifBlank { material.source.name }),
            false,
            null,
            null,
        )
    }

    fun applyIncomingToCurrent(
        material: ForgeIncomingMaterial,
        method: String,
        asPrimary: Boolean = false,
        replaceSingle: Boolean = false,
    ) {
        val targetMethod = normalizeForgeMethod(method)
        _state.update { it.copy(incomingPlacement = null) }
        uiScope.launch {
            // Load unopened target session from summaries/prefs before applying incoming material.
            val existingBuf = _state.value.buffers[targetMethod]
            val targetSessionId = existingBuf?.sessionId
                ?: lastLoadedSessionByMethod[targetMethod]
                ?: prefs.getString(methodSessionPrefKey(targetMethod), null)?.takeIf { id ->
                    id.isNotBlank() && _state.value.summaries.any { it.id == id && it.deletedAt == null }
                }
                ?: _state.value.summaries.firstOrNull { it.method == targetMethod && it.deletedAt == null }?.id

            if (targetSessionId != null && (existingBuf == null || existingBuf.sessionId != targetSessionId || existingBuf.summary == null)) {
                try {
                    val loaded = service.get(targetSessionId)
                    rememberMethodSession(targetMethod, loaded.summary.id)
                    _state.update { it.copy(method = targetMethod) }
                    applyLoadedSession(targetMethod, loaded, overwriteLocal = false)
                    onSelectionChanged(targetMethod, loaded.summary.id)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Throwable) {
                    applyBufferError(targetMethod, e)
                    return@launch
                }
            } else {
                selectMethod(targetMethod)
            }

            updateBuffer(targetMethod) { buf ->
                val currentSources = buf.localDraft.sources
                val nextSources = when {
                    // The passage being revised is not the style that gets replaced.
                    replaceSingle && targetMethod == "feedback" ->
                        listOf(material.source) + currentSources.filter { it.kind != material.source.kind }
                    replaceSingle -> listOf(material.source)
                    asPrimary -> listOf(material.source) + currentSources
                    else -> currentSources + material.source
                }
                val nextDraft = buf.localDraft.copy(sources = nextSources)
                val gen = buf.restoreGeneration ?: _state.value.restoreGeneration.orEmpty()
                val curRec = buf.record ?: defaultRecordCopy(targetMethod, gen, sessionId = buf.sessionId)
                val inputWork = curRec.workFor(null)
                val nextRec = curRec.copy(
                    baseDraft = buf.serverDraft,
                    pendingDraft = nextDraft,
                    byStep = if (inputWork.emptySourceIndexes.isEmpty()) curRec.byStep else {
                        curRec.byStep + (
                            "" to inputWork.copy(
                                emptySourceIndexes = when {
                                    replaceSingle -> emptySet()
                                    asPrimary -> inputWork.emptySourceIndexes.mapTo(HashSet()) { it + 1 }
                                    else -> inputWork.emptySourceIndexes
                                },
                            )
                        )
                    },
                    editSeq = curRec.editSeq + 1,
                )
                workCopyStore.enqueueSave(nextRec)
                buf.copy(
                    localDraft = nextDraft,
                    dirty = nextDraft != buf.serverDraft,
                    userEdits = buf.userEdits + 1,
                    record = nextRec,
                    errorMessage = null,
                    errorCode = null,
                )
            }
            scheduleDebouncedFlush(targetMethod)
            onShowMessage(
                context.getString(R.string.forge_shell_incoming_added_toast, material.label.ifBlank { material.source.name }),
                false,
                null,
                null,
            )
        }
    }

    // ---- Draft Flush & Safe Leave ----

    /** Hands a record over to background saving before its method slot shows another one. */
    private fun detachBuffer(buf: ForgeMethodBuffer?) {
        flushRecordInBackground(buf)
        captureDetachedFlush(buf)?.let { snap ->
            flushScope.launch { runCatching { flushDetachedSnapshot(snap) } }
        }
    }

    private data class DetachedFlushSnapshot(
        val method: String,
        val sessionId: String?,
        val baseRevision: Long,
        val restoreGeneration: String?,
        val draft: ForgeDraft,
        val pendingCreateOpId: String?,
        val pendingCreateSnapshot: ForgeDraft?,
        val pendingDraftOpId: String?,
        val pendingDraftSnapshot: ForgeDraft?,
        val record: ForgeRecordCopy?,
    )

    private fun captureDetachedFlush(buf: ForgeMethodBuffer?): DetachedFlushSnapshot? {
        if (buf == null || !buf.dirty || buf.generationStale || buf.conflict != null) return null
        if (buf.sessionId == null && !buf.localDraft.hasSubstantiveInput(buf.method)) return null
        return DetachedFlushSnapshot(
            method = buf.method,
            sessionId = buf.sessionId,
            baseRevision = buf.summary?.revision ?: 0L,
            restoreGeneration = buf.restoreGeneration,
            draft = buf.localDraft,
            pendingCreateOpId = buf.pendingCreateOpId,
            pendingCreateSnapshot = buf.pendingCreateSnapshot,
            pendingDraftOpId = buf.pendingDraftOpId,
            pendingDraftSnapshot = buf.pendingDraftSnapshot,
            record = buf.record,
        )
    }

    private suspend fun flushDetachedSnapshot(snap: DetachedFlushSnapshot) = writeMutex.withLock {
        val generation = snap.restoreGeneration ?: ensureRestoreGeneration()
        val created = snap.record?.draftUuid?.let { createdSessions[it] }
        if (snap.sessionId == null && created == null) {
            val opId = if (snap.pendingCreateSnapshot == snap.draft && !snap.pendingCreateOpId.isNullOrBlank()) {
                snap.pendingCreateOpId
            } else {
                newOperationId()
            }
            val receipt = service.mutate(
                id = null,
                verb = "create",
                cmd = ForgeCommand(
                    operationId = opId,
                    restoreGeneration = generation,
                    method = snap.method,
                    draft = snap.draft,
                ),
            )
            snap.record?.let { adoptCreatedSession(it, receipt, snap.draft) }
        } else {
            val opId = if (snap.pendingDraftSnapshot == snap.draft && !snap.pendingDraftOpId.isNullOrBlank()) {
                snap.pendingDraftOpId
            } else {
                newOperationId()
            }
            service.mutate(
                id = snap.sessionId ?: created?.sessionId,
                verb = "draft",
                cmd = ForgeCommand(
                    operationId = opId,
                    restoreGeneration = generation,
                    baseRevision = if (snap.sessionId == null && created != null) created.revision else snap.baseRevision,
                    draft = snap.draft,
                ),
            )
        }
    }

    /** Moves the local copy of an unsaved draft to its new session, so it is not offered again as unsaved. */
    private suspend fun adoptCreatedSession(record: ForgeRecordCopy, receipt: ForgeReceipt, draft: ForgeDraft) {
        createdSessions[record.draftUuid] = receipt
        workCopyStore.migrateKey(
            record,
            record.copy(
                sessionId = receipt.sessionId,
                baseRevision = receipt.revision,
                baseDraft = draft,
                pendingDraft = null,
                editSeq = record.editSeq + 1,
            ),
        )
    }

    private fun dirtyFlushableMethods(): List<String> {
        val active = _state.value.method
        val all = _state.value.buffers.values
            .filter { buf ->
                buf.dirty && !buf.generationStale && buf.conflict == null &&
                    (buf.sessionId != null || buf.localDraft.hasSubstantiveInput(buf.method))
            }
            .map { it.method }
        return if (active in all) listOf(active) + all.filterNot { it == active } else all
    }

    suspend fun flushActiveDraftForLeave() {
        val records = loadedRecords()
        val methods = dirtyFlushableMethods()
        withContext(NonCancellable) {
            for (rec in records) {
                runCatching { workCopyStore.flushRecord(rec) }
            }
            for (m in methods) {
                runCatching { flushDraft(m, forceCreate = false) }
            }
        }
    }

    fun flushBeforeLeave(onReady: () -> Unit) {
        val records = loadedRecords()
        val methods = dirtyFlushableMethods()
        if (records.isEmpty() && methods.isEmpty()) {
            onReady()
            return
        }
        uiScope.launch {
            val job = flushScope.launch {
                for (rec in records) {
                    runCatching { workCopyStore.flushRecord(rec) }
                }
                for (m in methods) {
                    runCatching { flushDraft(m, forceCreate = false) }
                }
            }
            withTimeoutOrNull(LEAVE_FLUSH_TIMEOUT_MS) { job.join() }
            onReady()
        }
    }

    private sealed interface FlushResult {
        data class Ready(val sessionId: String, val revision: Long, val restoreGeneration: String) : FlushResult
        data object NoSession : FlushResult
        data object Conflict : FlushResult
        data object GenerationStale : FlushResult
        data class Failed(val error: Throwable) : FlushResult
    }

    /** Saves the draft an action depends on, and shows why when that is not possible. */
    private suspend fun readyForAction(method: String, forceCreate: Boolean = true): FlushResult.Ready? =
        when (val flushed = flushDraft(method, forceCreate)) {
            is FlushResult.Ready -> flushed
            FlushResult.Conflict -> {
                if (_state.value.method == method) openConflictDialog()
                null
            }
            else -> null
        }

    private suspend fun flushDraft(method: String, forceCreate: Boolean = false): FlushResult = writeMutex.withLock {
        debounceJobs.remove(method)?.cancel()
        val buf = _state.value.buffers[method] ?: return FlushResult.NoSession
        if (buf.generationStale) return FlushResult.GenerationStale
        if (buf.conflict != null) return FlushResult.Conflict

        val generation = buf.restoreGeneration ?: ensureRestoreGeneration().also { resolved ->
            updateBuffer(method) { cur -> if (cur.restoreGeneration == null) cur.copy(restoreGeneration = resolved) else cur }
        }
        val sid = buf.sessionId
        val snapshot = buf.localDraft

        if (sid == null) {
            if (!forceCreate && !snapshot.hasSubstantiveInput(method)) {
                return FlushResult.NoSession
            }
            val opId = if (buf.pendingCreateSnapshot == snapshot && !buf.pendingCreateOpId.isNullOrBlank()) {
                buf.pendingCreateOpId
            } else {
                newOperationId()
            }
            updateBuffer(method) {
                it.copy(
                    saving = true,
                    pendingCreateOpId = opId,
                    pendingCreateSnapshot = snapshot,
                    errorMessage = null,
                    errorCode = null,
                )
            }
            return try {
                val receipt = service.mutate(
                    id = null,
                    verb = "create",
                    cmd = ForgeCommand(
                        operationId = opId,
                        restoreGeneration = generation,
                        method = method,
                        draft = snapshot,
                    ),
                )
                val oldRecord = buf.record ?: defaultRecordCopy(method, generation, sessionId = null)
                fun ForgeMethodBuffer?.isSameDraft(): Boolean =
                    this != null && sessionId == null && record?.draftUuid == buf.record?.draftUuid
                // The slot already shows another draft: finish saving this one without touching that.
                if (!_state.value.buffers[method].isSameDraft()) {
                    adoptCreatedSession(oldRecord, receipt, snapshot)
                    return FlushResult.NoSession
                }
                createdSessions[oldRecord.draftUuid] = receipt
                rememberMethodSession(method, receipt.sessionId)
                val loaded = runCatching { service.get(receipt.sessionId) }.getOrNull()
                var migratedRecord: ForgeRecordCopy? = null
                updateBuffer(method) { cur ->
                    if (!cur.isSameDraft()) return@updateBuffer cur
                    val unchanged = cur.localDraft == snapshot
                    val nextGen = loaded?.restoreGeneration ?: generation
                    val nextRev = loaded?.summary?.revision ?: receipt.revision
                    val nextServer = loaded?.draft ?: snapshot
                    val curRec = cur.record ?: oldRecord
                    val newRec = curRec.copy(
                        restoreGeneration = nextGen,
                        sessionId = receipt.sessionId,
                        baseRevision = nextRev,
                        baseDraft = nextServer,
                        pendingDraft = if (unchanged) null else cur.localDraft,
                        pendingOperationId = null,
                        editSeq = curRec.editSeq + 1,
                    )
                    migratedRecord = newRec
                    cur.copy(
                        sessionId = receipt.sessionId,
                        summary = loaded?.summary ?: ForgeSummary(
                            id = receipt.sessionId,
                            method = method,
                            title = snapshot.title,
                            revision = receipt.revision,
                            seq = receipt.seq,
                            updatedAt = System.currentTimeMillis(),
                        ),
                        restoreGeneration = nextGen,
                        serverDraft = nextServer,
                        localDraft = if (unchanged) nextServer else cur.localDraft,
                        dirty = !unchanged,
                        saving = false,
                        record = newRec,
                        seenResultSeq = 0L,
                        pendingCreateOpId = null,
                        pendingCreateSnapshot = null,
                        pendingDraftOpId = null,
                        pendingDraftSnapshot = null,
                    )
                }
                val newRecord = migratedRecord
                if (newRecord == null) {
                    adoptCreatedSession(oldRecord, receipt, snapshot)
                    return FlushResult.NoSession
                }
                // Migrate local work copy: write new sessionId key first, then delete old draftUuid key.
                workCopyStore.migrateKey(oldRecord, newRecord)
                if (_state.value.method == method) {
                    onSelectionChanged(method, receipt.sessionId)
                }
                if (_state.value.buffers[method]?.dirty == true) {
                    scheduleDebouncedFlush(method)
                }
                val finalBuf = _state.value.buffers[method]
                FlushResult.Ready(
                    sessionId = receipt.sessionId,
                    revision = finalBuf?.summary?.revision ?: receipt.revision,
                    restoreGeneration = finalBuf?.restoreGeneration ?: generation,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                handleWriteThrowable(method, null, 0L, snapshot, e)
            }
        }

        if (!buf.dirty) {
            return FlushResult.Ready(
                sessionId = sid,
                revision = buf.summary?.revision ?: 0L,
                restoreGeneration = generation,
            )
        }

        val baseRev = buf.summary?.revision ?: 0L
        val opId = if (buf.pendingDraftSnapshot == snapshot && !buf.pendingDraftOpId.isNullOrBlank()) {
            buf.pendingDraftOpId
        } else {
            newOperationId()
        }
        updateBuffer(method) {
            it.copy(
                saving = true,
                pendingDraftOpId = opId,
                pendingDraftSnapshot = snapshot,
                errorMessage = null,
                errorCode = null,
            )
        }
        return try {
            val receipt = service.mutate(
                id = sid,
                verb = "draft",
                cmd = ForgeCommand(
                    operationId = opId,
                    restoreGeneration = generation,
                    baseRevision = baseRev,
                    draft = snapshot,
                ),
            )
            var recordToSave: ForgeRecordCopy? = null
            updateBuffer(method) { cur ->
                if (cur.sessionId != sid) return@updateBuffer cur
                val unchanged = cur.localDraft == snapshot
                val curRec = cur.record ?: defaultRecordCopy(method, generation, sessionId = sid)
                val nextRec = curRec.copy(
                    baseRevision = receipt.revision,
                    baseDraft = snapshot,
                    pendingDraft = if (unchanged) null else cur.localDraft,
                    pendingOperationId = null,
                    editSeq = curRec.editSeq + 1,
                )
                recordToSave = nextRec
                cur.copy(
                    summary = cur.summary?.copy(
                        revision = receipt.revision,
                        seq = maxOf(cur.summary.seq, receipt.seq),
                        title = snapshot.title.ifBlank { cur.summary.title },
                        updatedAt = System.currentTimeMillis(),
                    ),
                    serverDraft = snapshot,
                    dirty = !unchanged,
                    saving = false,
                    conflict = null,
                    record = nextRec,
                    pendingDraftOpId = if (unchanged) null else cur.pendingDraftOpId,
                    pendingDraftSnapshot = if (unchanged) null else cur.pendingDraftSnapshot,
                )
            }
            recordToSave?.let { workCopyStore.enqueueSave(it) }
            if (_state.value.buffers[method]?.dirty == true) {
                scheduleDebouncedFlush(method)
            } else if (method == "blend" || method == "temper") {
                scheduleFreshnessCheck(method)
            }
            FlushResult.Ready(sid, receipt.revision, generation)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            handleWriteThrowable(method, sid, baseRev, snapshot, e)
        }
    }

    private suspend fun handleWriteThrowable(
        method: String,
        sessionId: String?,
        baseRevision: Long,
        localDraft: ForgeDraft,
        error: Throwable,
    ): FlushResult {
        val failure = error as? ForgeFailure
        val code = failure?.code
        // Always persist local recovery copy on any write failure.
        _state.value.buffers[method]?.record?.let { rec ->
            workCopyStore.enqueueSave(rec.copy(pendingDraft = localDraft, editSeq = rec.editSeq + 1))
        }
        if (code == DistillErrorCodes.RESTORE_GENERATION_CHANGED) {
            debounceJobs.remove(method)?.cancel()
            updateBuffer(method) {
                it.copy(
                    saving = false,
                    generationStale = true,
                    pendingCreateOpId = null,
                    pendingCreateSnapshot = null,
                    pendingDraftOpId = null,
                    pendingDraftSnapshot = null,
                    errorMessage = translateError(error),
                    errorCode = code,
                    errorHttpStatus = failure?.status,
                )
            }
            return FlushResult.GenerationStale
        }
        if (sessionId != null && code == "forge_revision_conflict") {
            debounceJobs.remove(method)?.cancel()
            val remote = runCatching { service.get(sessionId) }.getOrNull()
            if (remote != null) {
                val baseDraft = _state.value.buffers[method]?.serverDraft
                val merge = mergeForgeDraftThreeWay(baseDraft, localDraft, remote.draft)
                _state.update { it.withoutOverlays() }
                updateBuffer(method) {
                    it.copy(
                        saving = false,
                        conflict = ForgeDraftConflict(
                            sessionId = sessionId,
                            baseRevision = baseRevision,
                            localDraft = localDraft,
                            remoteSession = remote,
                            errorCode = code,
                            dialogOpen = true,
                            mergedDraft = merge.merged,
                            conflictedFields = merge.conflictedFields,
                        ),
                        pendingCreateOpId = null,
                        pendingCreateSnapshot = null,
                        pendingDraftOpId = null,
                        pendingDraftSnapshot = null,
                        errorMessage = null,
                        errorCode = null,
                    )
                }
                return FlushResult.Conflict
            }
        }
        val dropPendingOps = code == DistillErrorCodes.OPERATION_CONFLICT || failure?.status == 400
        updateBuffer(method) {
            it.copy(
                saving = false,
                pendingCreateOpId = if (dropPendingOps) null else it.pendingCreateOpId,
                pendingCreateSnapshot = if (dropPendingOps) null else it.pendingCreateSnapshot,
                pendingDraftOpId = if (dropPendingOps) null else it.pendingDraftOpId,
                pendingDraftSnapshot = if (dropPendingOps) null else it.pendingDraftSnapshot,
                errorMessage = translateError(error),
                errorCode = code,
                errorHttpStatus = failure?.status,
            )
        }
        return FlushResult.Failed(error)
    }

    // ---- Conflict & Generation Recovery Actions ----

    private fun sanitizeDraftForNewSession(draft: ForgeDraft): ForgeDraft = draft.copy(
        resultId = null,
        analysisId = null,
        choices = draft.choices.filter { it.stepId == null },
        sources = draft.sources.mapNotNull { src ->
            if (src.stepId == null) src
            else if (src.kind == "style" && src.styleId.isBlank()) null
            else src.copy(stepId = null)
        },
    )

    private fun sanitizeDraftForSessionSteps(draft: ForgeDraft, steps: List<ForgeStep>): ForgeDraft {
        val validStepIds = steps.mapTo(HashSet(steps.size)) { it.id }
        return draft.copy(
            resultId = draft.resultId?.takeIf { it in validStepIds },
            analysisId = draft.analysisId?.takeIf { it in validStepIds },
            choices = draft.choices.filter { it.stepId == null || it.stepId in validStepIds },
            sources = draft.sources.mapNotNull { src ->
                if (src.stepId == null || src.stepId in validStepIds) src
                else if (src.kind == "style" && src.styleId.isBlank()) null
                else src.copy(stepId = null)
            },
        )
    }

    fun resolveConflictKeepMine() {
        val method = _state.value.method
        val conflict = _state.value.buffers[method]?.conflict ?: return
        uiScope.launch {
            writeMutex.withLock {
                updateBuffer(method) { it.copy(saving = true, errorMessage = null, errorCode = null) }
                val rawDraft = _state.value.buffers[method]?.localDraft ?: conflict.localDraft
                val candidate = if (conflict.conflictedFields.isEmpty() && conflict.mergedDraft != null && rawDraft == conflict.localDraft) {
                    conflict.mergedDraft
                } else {
                    rawDraft
                }
                val draftToSave = sanitizeDraftForSessionSteps(candidate, conflict.remoteSession.steps)
                try {
                    val receipt = service.mutate(
                        id = conflict.sessionId,
                        verb = "draft",
                        cmd = ForgeCommand(
                            operationId = newOperationId(),
                            restoreGeneration = conflict.remoteSession.restoreGeneration,
                            baseRevision = conflict.remoteSession.summary.revision,
                            draft = draftToSave,
                        ),
                    )
                    val refreshed = service.get(conflict.sessionId)
                    val unchanged = _state.value.buffers[method]?.localDraft == rawDraft
                    applyLoadedSession(method, refreshed, overwriteLocal = unchanged)
                    updateBuffer(method) { cur ->
                        cur.copy(
                            saving = false,
                            conflict = null,
                            generationStale = false,
                            restoreGeneration = refreshed.restoreGeneration,
                            summary = refreshed.summary.copy(
                                revision = maxOf(refreshed.summary.revision, receipt.revision),
                                seq = maxOf(refreshed.summary.seq, receipt.seq),
                            ),
                            pendingDraftOpId = null,
                            pendingDraftSnapshot = null,
                        )
                    }
                    if (!unchanged && _state.value.buffers[method]?.dirty == true) {
                        scheduleDebouncedFlush(method)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Throwable) {
                    handleWriteThrowable(
                        method = method,
                        sessionId = conflict.sessionId,
                        baseRevision = conflict.remoteSession.summary.revision,
                        localDraft = _state.value.buffers[method]?.localDraft ?: conflict.localDraft,
                        error = e,
                    )
                }
            }
        }
    }

    fun resolveConflictUseRemote() {
        val method = _state.value.method
        val conflict = _state.value.buffers[method]?.conflict ?: return
        uiScope.launch {
            val latest = runCatching { service.get(conflict.sessionId) }.getOrDefault(conflict.remoteSession)
            applyLoadedSession(method, latest, overwriteLocal = true)
            updateBuffer(method) { cur ->
                val nextRec = cur.record?.copy(
                    baseRevision = latest.summary.revision,
                    baseDraft = latest.draft,
                    pendingDraft = null,
                    editSeq = cur.record.editSeq + 1,
                )
                nextRec?.let { workCopyStore.enqueueSave(it) }
                cur.copy(
                    conflict = null,
                    generationStale = false,
                    record = nextRec,
                    pendingCreateOpId = null,
                    pendingCreateSnapshot = null,
                    pendingDraftOpId = null,
                    pendingDraftSnapshot = null,
                    errorMessage = null,
                    errorCode = null,
                )
            }
        }
    }

    fun resolveConflictSaveAsNew() {
        val method = _state.value.method
        val buf = _state.value.buffers[method] ?: return
        val localDraft = sanitizeDraftForNewSession(buf.localDraft)
        uiScope.launch {
            writeMutex.withLock {
                updateBuffer(method) { it.copy(saving = true, errorMessage = null, errorCode = null) }
                try {
                    val generation = ensureRestoreGeneration(forceRefresh = true)
                    val receipt = service.mutate(
                        id = null,
                        verb = "create",
                        cmd = ForgeCommand(
                            operationId = newOperationId(),
                            restoreGeneration = generation,
                            method = method,
                            draft = localDraft,
                        ),
                    )
                    rememberMethodSession(method, receipt.sessionId)
                    val loaded = service.get(receipt.sessionId)
                    // These edits now live in the new record, so the old one must not offer them again.
                    updateBuffer(method) { cur ->
                        cur.copy(record = cur.record?.copy(pendingDraft = null, editSeq = cur.record.editSeq + 1))
                    }
                    applyLoadedSession(method, loaded, overwriteLocal = true)
                    updateBuffer(method) {
                        it.copy(
                            saving = false,
                            conflict = null,
                            generationStale = false,
                            pendingCreateOpId = null,
                            pendingCreateSnapshot = null,
                            pendingDraftOpId = null,
                            pendingDraftSnapshot = null,
                        )
                    }
                    onSelectionChanged(method, receipt.sessionId)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Throwable) {
                    updateBuffer(method) { it.copy(saving = false) }
                    applyBufferError(method, e)
                }
            }
        }
    }

    fun reloadAfterGenerationChange() {
        val method = _state.value.method
        val buf = _state.value.buffers[method] ?: return
        debounceJobs.remove(method)?.cancel()
        uiScope.launch {
            val freshGen = ensureRestoreGeneration(forceRefresh = true)
            loadIsolatedCopies(freshGen)
            val sid = buf.sessionId
            if (sid == null) {
                updateBuffer(method) {
                    it.copy(
                        restoreGeneration = freshGen,
                        generationStale = false,
                        record = defaultRecordCopy(method, freshGen, sessionId = null),
                        pendingCreateOpId = null,
                        pendingCreateSnapshot = null,
                        errorMessage = null,
                        errorCode = null,
                    )
                }
            } else {
                val remote = runCatching { service.get(sid) }.getOrNull()
                if (remote != null) {
                    val latestBuf = _state.value.buffers[method] ?: buf
                    val preserveLocal = latestBuf.dirty ||
                        (latestBuf.localDraft.hasSubstantiveInput(method) && latestBuf.localDraft != remote.draft)
                    if (preserveLocal) {
                        updateBuffer(method) { cur ->
                            cur.copy(
                                restoreGeneration = remote.restoreGeneration,
                                generationStale = false,
                                dirty = cur.localDraft != remote.draft,
                                conflict = ForgeDraftConflict(
                                    sessionId = sid,
                                    baseRevision = cur.summary?.revision ?: 0L,
                                    localDraft = cur.localDraft,
                                    remoteSession = remote,
                                    errorCode = DistillErrorCodes.RESTORE_GENERATION_CHANGED,
                                    dialogOpen = true,
                                ),
                                pendingDraftOpId = null,
                                pendingDraftSnapshot = null,
                                errorMessage = null,
                                errorCode = null,
                            )
                        }
                    } else {
                        applyLoadedSession(method, remote, overwriteLocal = true)
                        updateBuffer(method) {
                            it.copy(generationStale = false, conflict = null, errorMessage = null, errorCode = null)
                        }
                    }
                } else {
                    lastLoadedSessionByMethod.remove(method)
                    prefs.edit().remove(methodSessionPrefKey(method)).apply()
                    updateBuffer(method) { cur ->
                        val preservedDraft = sanitizeDraftForNewSession(cur.localDraft)
                        cur.copy(
                            sessionId = null,
                            summary = null,
                            restoreGeneration = freshGen,
                            serverDraft = ForgeDraft(),
                            localDraft = preservedDraft,
                            dirty = preservedDraft != ForgeDraft(),
                            generationStale = false,
                            conflict = null,
                            steps = emptyList(),
                            loadedSteps = emptyMap(),
                            selectedStepId = null,
                            record = defaultRecordCopy(method, freshGen, sessionId = null).copy(
                                pendingDraft = preservedDraft.takeIf { it != ForgeDraft() },
                            ),
                            pendingCreateOpId = null,
                            pendingCreateSnapshot = null,
                            pendingDraftOpId = null,
                            pendingDraftSnapshot = null,
                            errorMessage = null,
                            errorCode = null,
                        )
                    }
                    if (_state.value.method == method) {
                        onSelectionChanged(method, null)
                    }
                }
            }
        }
    }

    // ---- Command Execution (Workbench & Shell Triggers) ----

    fun stopActiveRun() {
        val buf = _state.value.activeBuffer
        val sid = buf.sessionId ?: return
        val runId = buf.activeRunId ?: return
        executeCommand(
            verb = "stop",
            rawCmd = ForgeCommand(operationId = "", restoreGeneration = ""),
            explicitRunId = runId,
        )
    }

    fun requestRetry(
        runId: String,
        stepIds: List<String> = emptyList(),
        nonStream: Boolean = false,
    ) {
        executeCommand(
            verb = "retry",
            rawCmd = ForgeCommand(
                operationId = "",
                restoreGeneration = "",
                stepIds = stepIds,
                nonStream = nonStream,
            ),
            explicitRunId = runId,
        )
    }

    fun confirmUnconfirmedRetry() {
        val pending = _state.value.retryConfirm ?: return
        _state.update { it.copy(retryConfirm = null) }
        val confirmed = (pending.command.confirmedIds + pending.unconfirmedSteps.map { it.id }).distinct()
        executeCommand(
            verb = "retry",
            rawCmd = pending.command.copy(confirmedIds = confirmed),
            explicitRunId = pending.runId,
            skipUnconfirmedGate = true,
        )
    }

    fun confirmPreviewAndRun() {
        val dialog = _state.value.previewDialog ?: return
        val preview = dialog.preview ?: return
        _state.update { it.copy(previewDialog = null) }
        executeCommand(
            verb = "runs",
            rawCmd = dialog.command.copy(previewHash = preview.previewHash),
        )
    }

    fun discardSession(sessionId: String) {
        uiScope.launch {
            try {
                val matchingBuf = _state.value.buffers.values.firstOrNull { it.sessionId == sessionId }
                val generation = matchingBuf?.restoreGeneration ?: ensureRestoreGeneration()
                val baseRevision = matchingBuf?.summary?.revision
                    ?: _state.value.summaries.firstOrNull { it.id == sessionId }?.revision
                    ?: 0L
                val sessionMethod = matchingBuf?.method
                    ?: _state.value.summaries.firstOrNull { it.id == sessionId }?.method
                val receipt = service.mutate(
                    id = sessionId,
                    verb = "discard",
                    cmd = ForgeCommand(
                        operationId = newOperationId(),
                        restoreGeneration = generation,
                        baseRevision = baseRevision,
                    ),
                )
                if (sessionMethod != null) {
                    workCopyStore.isolateToTrash(generation, normalizeForgeMethod(sessionMethod), sessionId)
                }
                val affectedMethods = _state.value.buffers.values
                    .filter { it.sessionId == sessionId }
                    .map { it.method }
                for (m in affectedMethods) {
                    debounceJobs.remove(m)?.cancel()
                    projectionJobs.remove(m)?.cancel()
                    freshnessJobs.remove(m)?.cancel()
                    if (_state.value.method == m) {
                        lastLoadedSessionByMethod.remove(m)
                        prefs.edit().remove(methodSessionPrefKey(m)).apply()
                        val fresh = ForgeMethodBuffer(
                            method = m,
                            sessionId = null,
                            restoreGeneration = _state.value.restoreGeneration,
                            record = defaultRecordCopy(m, _state.value.restoreGeneration.orEmpty()),
                        )
                        _state.update { prev ->
                            prev.copy(buffers = prev.buffers + (m to fresh), historySheetOpen = false)
                        }
                        onSelectionChanged(m, null)
                    } else {
                        _state.update { prev -> prev.copy(buffers = prev.buffers - m) }
                        lastLoadedSessionByMethod.remove(m)
                        prefs.edit().remove(methodSessionPrefKey(m)).apply()
                    }
                }
                _state.update { prev -> prev.copy(historySheetOpen = false) }
                loadTrash()
                refreshMethodStatus()
                onShowMessage(
                    context.getString(R.string.forge_shell_discarded_toast),
                    false,
                    context.getString(R.string.forge_shell_undo),
                ) { restoreSession(sessionId, expectedRevision = receipt.revision) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                if ((e as? ForgeFailure)?.code == DistillErrorCodes.RESTORE_GENERATION_CHANGED) {
                    _state.value.buffers.values
                        .filter { it.sessionId == sessionId }
                        .forEach { b -> updateBuffer(b.method) { it.copy(generationStale = true) } }
                }
                onShowMessage(translateError(e), true, null, null)
            }
        }
    }

    fun restoreSession(sessionId: String, expectedRevision: Long? = null) {
        uiScope.launch {
            try {
                val generation = ensureRestoreGeneration()
                val baseRevision = expectedRevision
                    ?: _state.value.trashSummaries.firstOrNull { it.id == sessionId }?.revision
                    ?: _state.value.summaries.firstOrNull { it.id == sessionId }?.revision
                    ?: 0L
                val receipt = service.mutate(
                    id = sessionId,
                    verb = "restore",
                    cmd = ForgeCommand(
                        operationId = newOperationId(),
                        restoreGeneration = generation,
                        baseRevision = baseRevision,
                    ),
                )
                val restored = service.get(receipt.sessionId)
                val m = normalizeForgeMethod(restored.summary.method)
                workCopyStore.restoreFromTrash(restored.restoreGeneration, m, restored.summary.id)
                rememberMethodSession(m, restored.summary.id)
                _state.update { it.withoutOverlays().copy(method = m) }
                applyLoadedSession(m, restored, overwriteLocal = false)
                onSelectionChanged(m, restored.summary.id)
                loadTrash()
                refreshMethodStatus()
                onShowMessage(context.getString(R.string.forge_shell_restored_toast), false, null, null)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                onShowMessage(translateError(e), true, null, null)
            }
        }
    }

    fun selectTransferPrimary(source: ForgeSource?) {
        _state.update { prev ->
            val current = prev.transferPlacement ?: return@update prev
            prev.copy(transferPlacement = current.copy(selectedPrimary = source))
        }
    }

    fun confirmTransferPlacement(appendToExisting: Boolean) {
        val pending = _state.value.transferPlacement ?: return
        _state.update { it.copy(transferPlacement = null) }
        uiScope.launch {
            val targetId: String?
            val targetRevision: Long?
            val primaryDraft: ForgeDraft?
            if (appendToExisting && pending.targetBlend != null) {
                val blendBuf = _state.value.buffers["blend"]
                if (blendBuf != null && blendBuf.sessionId == pending.targetBlend.id && blendBuf.dirty) {
                    val flushed = flushDraft("blend", forceCreate = false)
                    if (flushed !is FlushResult.Ready) return@launch
                    targetId = flushed.sessionId
                    targetRevision = flushed.revision
                } else {
                    val latestTarget = runCatching { service.get(pending.targetBlend.id) }.getOrNull()
                    targetId = latestTarget?.summary?.id ?: pending.targetBlend.id
                    targetRevision = latestTarget?.summary?.revision ?: pending.targetBlend.revision
                }
                primaryDraft = null
            } else {
                targetId = null
                targetRevision = null
                primaryDraft = pending.selectedPrimary?.let { ForgeDraft(sources = listOf(it)) } ?: pending.command.draft
            }
            executeCommand(
                verb = "transfer",
                rawCmd = pending.command.copy(
                    targetId = targetId,
                    targetRevision = targetRevision,
                    draft = primaryDraft,
                ),
                skipTransferGate = true,
            )
        }
    }

    fun executeCommand(
        verb: String,
        rawCmd: ForgeCommand,
        explicitRunId: String? = null,
        skipUnconfirmedGate: Boolean = false,
        skipTransferGate: Boolean = false,
    ) {
        val method = _state.value.method
        uiScope.launch {
            if (verb == "create") {
                val draftToUse = rawCmd.draft ?: _state.value.activeBuffer.localDraft
                updateBuffer(method) { it.copy(localDraft = draftToUse, dirty = true) }
                flushDraft(method, forceCreate = true)
                return@launch
            }

            if (verb == "restore") {
                val sid = _state.value.activeBuffer.sessionId ?: return@launch
                restoreSession(sid)
                return@launch
            }

            if (verb == "discard") {
                val sid = _state.value.activeBuffer.sessionId ?: return@launch
                discardSession(sid)
                return@launch
            }

            if (verb == "copy-draft") {
                val curBuf = _state.value.buffers[method]
                if (curBuf != null && curBuf.hydrationGate.isBlocked) {
                    retryFailedHydration()
                    return@launch
                }
                createPlainStyleFromRaw(rawCmd.stepId, rawCmd.name)
                return@launch
            }

            // R-Beta S-2 hard gate: never dispatch outbound/write commands while any required
            // step in the current method's dependency closure is UNLOADED, LOADING, or FAILED.
            if (verb != "stop") {
                val curBuf = _state.value.buffers[method]
                if (curBuf != null && curBuf.hydrationGate.isBlocked) {
                    retryFailedHydration()
                    return@launch
                }
                curBuf?.record?.let { rec ->
                    runCatching { workCopyStore.flushRecord(rec) }
                }
            }

            // Never absorb transfer target draft into the source (compare) buffer.
            if (rawCmd.draft != null && verb != "stop" && verb != "retry" && verb != "transfer") {
                updateBuffer(method) { buf ->
                    buf.copy(
                        localDraft = rawCmd.draft,
                        dirty = rawCmd.draft != buf.serverDraft,
                        errorMessage = null,
                        errorCode = null,
                    )
                }
            }

            // Stop never waits on draft flush.
            if (verb == "stop") {
                val buf = _state.value.buffers[method] ?: return@launch
                val sid = buf.sessionId ?: return@launch
                val runId = explicitRunId
                    ?: buf.activeRunId
                    ?: buf.steps.firstOrNull { it.id == rawCmd.stepId }?.runId
                    ?: buf.steps.lastOrNull()?.runId
                    ?: return@launch
                val gen = buf.restoreGeneration ?: ensureRestoreGeneration()
                val charsReceived = buf.liveTail?.total
                    ?: buf.mergedSteps.lastOrNull { it.isActiveStatus() }?.total
                    ?: 0
                _state.update { it.copy(commandBusy = true) }
                try {
                    service.mutate(
                        id = sid,
                        verb = "stop",
                        cmd = rawCmd.copy(
                            operationId = rawCmd.operationId.ifBlank { newOperationId() },
                            restoreGeneration = gen,
                            baseRevision = buf.summary?.revision ?: 0L,
                        ),
                        runId = runId,
                    )
                    val stopMsg = if (charsReceived > 0) {
                        context.getString(R.string.forge_shell_stopped_chars_toast, charsReceived)
                    } else {
                        context.getString(R.string.forge_shell_stop_requested)
                    }
                    onShowMessage(stopMsg, false, null, null)
                    refreshActiveSessionIncremental(method, sid, forceFull = true)
                    refreshMethodStatus()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Throwable) {
                    handleCommandError(method, sid, rawCmd, e)
                } finally {
                    _state.update { it.copy(commandBusy = false) }
                }
                return@launch
            }

            if (_state.value.commandBusy) return@launch

            // Retry: resolve target run & unconfirmed gate before mutating.
            if (verb == "retry") {
                val buf = _state.value.buffers[method] ?: return@launch
                val sid = buf.sessionId ?: return@launch
                val targetRunId = explicitRunId
                    ?: rawCmd.stepIds.firstOrNull()?.let { id -> buf.steps.firstOrNull { it.id == id }?.runId }
                    ?: rawCmd.stepId?.let { id -> buf.steps.firstOrNull { it.id == id }?.runId }
                    ?: buf.steps.lastOrNull { it.isRetryableStatus() }?.runId
                    ?: buf.steps.lastOrNull()?.runId
                if (targetRunId.isNullOrBlank()) {
                    applyBufferError(method, ForgeFailure("forge_invalid_action", 400))
                    return@launch
                }
                val runSteps = buf.mergedSteps.filter { it.runId == targetRunId }
                val latestByUnit = runSteps.groupBy { it.unitKey }.mapValues { (_, list) -> list.maxBy { it.attempt } }
                val targetSteps = if (rawCmd.stepIds.isNotEmpty()) {
                    val wanted = rawCmd.stepIds.toSet()
                    runSteps.filter { it.id in wanted && latestByUnit[it.unitKey]?.id == it.id }
                } else {
                    // Default retry covers explicitly failed or stopped units (not partial).
                    latestByUnit.values.filter { it.status == "failed" || it.status == "stopped" }
                }
                val unconfirmed = targetSteps.filter { it.status == "unconfirmed" && it.id !in rawCmd.confirmedIds }
                if (!skipUnconfirmedGate && unconfirmed.isNotEmpty()) {
                    _state.update {
                        it.withoutOverlays().copy(
                            retryConfirm = ForgeRetryConfirmState(
                                sessionId = sid,
                                runId = targetRunId,
                                command = rawCmd,
                                unconfirmedSteps = unconfirmed,
                            ),
                        )
                    }
                    return@launch
                }
                val gen = buf.restoreGeneration ?: ensureRestoreGeneration()
                _state.update { it.copy(commandBusy = true) }
                try {
                    val filled = rawCmd.copy(
                        operationId = rawCmd.operationId.ifBlank { newOperationId() },
                        restoreGeneration = gen,
                        baseRevision = buf.summary?.revision ?: 0L,
                    )
                    markRunStartSnapshot(method)
                    service.mutate(id = sid, verb = "retry", cmd = filled, runId = targetRunId)
                    onShowMessage(context.getString(R.string.forge_shell_retry_started), false, null, null)
                    refreshActiveSessionIncremental(method, sid, forceFull = true)
                    refreshMethodStatus()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Throwable) {
                    if ((e as? ForgeFailure)?.code == DistillErrorCodes.UNCONFIRMED_RESULT) {
                        val refreshed = runCatching { service.get(sid) }.getOrNull()
                        val serverLatest = refreshed?.steps
                            ?.filter { it.runId == targetRunId }
                            ?.groupBy { it.unitKey }
                            ?.mapValues { (_, list) -> list.maxBy { it.attempt } }
                            ?.values
                            .orEmpty()
                        val serverUnconfirmed = serverLatest.filter { it.status == "unconfirmed" }
                        if (serverUnconfirmed.isNotEmpty()) {
                            _state.update {
                                it.withoutOverlays().copy(
                                    retryConfirm = ForgeRetryConfirmState(
                                        sessionId = sid,
                                        runId = targetRunId,
                                        command = rawCmd,
                                        unconfirmedSteps = serverUnconfirmed,
                                    ),
                                )
                            }
                        } else {
                            handleCommandError(method, sid, rawCmd, e)
                        }
                    } else {
                        handleCommandError(method, sid, rawCmd, e)
                    }
                } finally {
                    _state.update { it.copy(commandBusy = false) }
                }
                return@launch
            }

            if (verb == "draft" && rawCmd.action.isBlank()) {
                flushDraft(method, forceCreate = true)
                return@launch
            }

            _state.update { it.copy(commandBusy = true) }
            try {
                val ready = readyForAction(method) ?: return@launch

                // Default primary style for new blend transfer from compare.
                val defaultTransferPrimary = if (verb == "transfer" && rawCmd.targetId.isNullOrBlank() && rawCmd.draft == null) {
                    _state.value.buffers[method]?.localDraft?.sources
                        ?.firstOrNull { it.kind == "style" && it.styleId.isNotBlank() && it.stepId == null }
                        ?.copy(stepId = null)
                } else null

                val filled = rawCmd.copy(
                    operationId = rawCmd.operationId.ifBlank { newOperationId() },
                    restoreGeneration = ready.restoreGeneration,
                    baseRevision = ready.revision,
                    draft = when (verb) {
                        "materials" -> rawCmd.draft ?: _state.value.buffers[method]?.localDraft
                        "transfer" -> rawCmd.draft ?: defaultTransferPrimary?.let { ForgeDraft(sources = listOf(it)) }
                        else -> null
                    },
                )

                if (verb == "preview") {
                    runPreview(method, ready.sessionId, filled)
                    return@launch
                }

                if (verb == "transfer" && !skipTransferGate && filled.targetId.isNullOrBlank()) {
                    val existingBlend = _state.value.buffers["blend"]?.summary
                        ?: _state.value.summaries.firstOrNull { it.method == "blend" && it.deletedAt == null }
                    val transferPrimary = filled.draft?.sources?.firstOrNull()
                    if (existingBlend != null || transferPrimary == null) {
                        _state.update {
                            it.withoutOverlays().copy(
                                transferPlacement = ForgeTransferPlacementState(
                                    sourceMethod = method,
                                    sourceSessionId = ready.sessionId,
                                    command = filled,
                                    targetBlend = existingBlend,
                                    primaryCandidate = transferPrimary,
                                    selectedPrimary = transferPrimary,
                                ),
                            )
                        }
                        return@launch
                    }
                }

                if (verb == "runs") {
                    markRunStartSnapshot(method, filled.action)
                }

                val receipt = service.mutate(id = ready.sessionId, verb = verb, cmd = filled)
                handleMutationReceipt(method, ready.sessionId, verb, receipt)
                refreshMethodStatus()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                val sid = _state.value.buffers[method]?.sessionId
                if (sid != null) {
                    handleCommandError(method, sid, rawCmd, e)
                } else {
                    applyBufferError(method, e)
                    onShowMessage(translateError(e), true, null, null)
                }
            } finally {
                _state.update { it.copy(commandBusy = false) }
            }
        }
    }

    private fun markRunStartSnapshot(method: String, action: String? = null) {
        updateBuffer(method) { cur ->
            val clearPinnedRound = action in setOf("explore", "find_evidence")
            val nextRec = if (clearPinnedRound && cur.record?.byStep?.get("")?.selectedStepId != null) {
                val prevInput = cur.record.byStep[""] ?: WorkCopy()
                cur.record.copy(
                    byStep = cur.record.byStep + ("" to prevInput.copy(selectedStepId = null)),
                    editSeq = cur.record.editSeq + 1,
                )
            } else {
                cur.record
            }
            cur.copy(
                record = nextRec,
                runStartedElapsedMs = SystemClock.elapsedRealtime(),
                runStartUserEdits = cur.userEdits,
                seenResultSeq = cur.mergedSteps.latestRunResultSeq(),
                presentStepId = null,
                newResultBannerStepId = null,
                liveTail = null,
            )
        }
    }

    private suspend fun runPreview(
        method: String,
        sessionId: String,
        cmd: ForgeCommand,
        availableActions: List<ForgeAction> = emptyList(),
    ) {
        _state.update {
            it.withoutOverlays().copy(
                previewDialog = ForgePreviewDialogState(
                    method = method,
                    sessionId = sessionId,
                    command = cmd,
                    preview = null,
                    loading = true,
                    error = null,
                    availableActions = availableActions,
                ),
            )
        }
        try {
            val preview = service.preview(sessionId, cmd)
            _state.update { prev ->
                val dialog = prev.previewDialog ?: return@update prev
                if (dialog.sessionId != sessionId) return@update prev
                prev.copy(
                    previewDialog = dialog.copy(
                        preview = preview,
                        loading = false,
                        error = null,
                        errorCode = null,
                    ),
                )
            }
            updateBuffer(method) { cur ->
                if (cur.sessionId == sessionId) {
                    cur.copy(cachedPreview = preview, cachedPreviewAction = cmd.action)
                } else cur
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            val code = (e as? ForgeFailure)?.code
            val msg = translateError(e)
            _state.update { prev ->
                val dialog = prev.previewDialog ?: return@update prev
                prev.copy(
                    previewDialog = dialog.copy(
                        loading = false,
                        error = msg,
                        errorCode = code,
                    ),
                )
            }
        }
    }

    private suspend fun handleMutationReceipt(
        method: String,
        sessionId: String,
        verb: String,
        receipt: ForgeReceipt,
    ) {
        when (verb) {
            "save-style" -> {
                val savedStyleId = receipt.styleId
                onShowMessage(
                    context.getString(R.string.forge_shell_saved_style_toast),
                    false,
                    savedStyleId?.let { context.getString(R.string.forge_shell_open_style_action) },
                    savedStyleId?.let { id -> { onOpenStyle(id) } },
                )
                refreshActiveSessionIncremental(method, sessionId, forceFull = true)
            }
            "transfer" -> {
                val targetId = receipt.sessionId
                onShowMessage(context.getString(R.string.forge_shell_transferred_toast), false, null, null)
                val target = runCatching { service.get(targetId) }.getOrNull()
                if (target != null) {
                    val targetMethod = normalizeForgeMethod(target.summary.method)
                    rememberMethodSession(targetMethod, target.summary.id)
                    _state.update { it.withoutOverlays().copy(method = targetMethod) }
                    applyLoadedSession(targetMethod, target, overwriteLocal = true)
                    onSelectionChanged(targetMethod, target.summary.id)
                } else {
                    refreshActiveSessionIncremental(method, sessionId, forceFull = true)
                }
            }
            "runs" -> {
                refreshActiveSessionIncremental(method, sessionId, forceFull = true)
            }
            else -> {
                refreshActiveSessionIncremental(method, sessionId, forceFull = true)
                val newStepId = receipt.stepId
                if (!newStepId.isNullOrBlank()) {
                    if (verb == "draft") {
                        updateBuffer(method) { cur ->
                            if (cur.sessionId == sessionId &&
                                cur.localDraft.resultId != newStepId &&
                                cur.steps.any { it.id == newStepId }
                            ) {
                                cur.copy(localDraft = cur.localDraft.copy(resultId = newStepId))
                            } else {
                                cur
                            }
                        }
                    }
                    ensureStepsLoaded(method, sessionId, listOf(newStepId))
                }
            }
        }
    }

    private suspend fun handleCommandError(
        method: String,
        sessionId: String,
        cmd: ForgeCommand,
        error: Throwable,
    ) {
        val failure = error as? ForgeFailure
        val code = failure?.code
        when (code) {
            DistillErrorCodes.RESTORE_GENERATION_CHANGED -> {
                debounceJobs.remove(method)?.cancel()
                updateBuffer(method) {
                    it.copy(
                        generationStale = true,
                        errorMessage = translateError(error),
                        errorCode = code,
                        errorHttpStatus = failure.status,
                    )
                }
            }
            "forge_revision_conflict" -> {
                debounceJobs.remove(method)?.cancel()
                val buf = _state.value.buffers[method]
                val remote = runCatching { service.get(sessionId) }.getOrNull()
                if (buf != null && remote != null) {
                    val merge = mergeForgeDraftThreeWay(buf.serverDraft, buf.localDraft, remote.draft)
                    _state.update { it.withoutOverlays() }
                    updateBuffer(method) {
                        it.copy(
                            conflict = ForgeDraftConflict(
                                sessionId = sessionId,
                                baseRevision = buf.summary?.revision ?: 0L,
                                localDraft = buf.localDraft,
                                remoteSession = remote,
                                errorCode = code,
                                dialogOpen = true,
                                mergedDraft = merge.merged,
                                conflictedFields = merge.conflictedFields,
                            ),
                        )
                    }
                } else {
                    applyBufferError(method, error)
                }
            }
            "forge_preview_expired" -> {
                onShowMessage(translateError(error), true, null, null)
                runPreview(method, sessionId, cmd.copy(previewHash = null))
            }
            else -> {
                applyBufferError(method, error)
                onShowMessage(translateError(error), true, null, null)
            }
        }
    }

    // ---- Session Loading, Observation & Step Hydration ----

    private fun applyObservedGeneration(serverGen: String, sessionsForInit: List<ForgeSummary>? = null) {
        var staleMethods: List<String> = emptyList()
        _state.update { prev ->
            val staleList = mutableListOf<String>()
            val updatedBuffers = prev.buffers.mapValues { (m, buf) ->
                when {
                    buf.restoreGeneration == null -> buf.copy(
                        restoreGeneration = serverGen,
                        record = buf.record?.copy(restoreGeneration = serverGen)
                            ?: defaultRecordCopy(m, serverGen, sessionId = buf.sessionId),
                    )
                    buf.restoreGeneration != serverGen -> {
                        staleList.add(m)
                        buf.copy(generationStale = true)
                    }
                    else -> buf
                }
            }
            staleMethods = staleList
            prev.copy(
                restoreGeneration = serverGen,
                summaries = if (sessionsForInit != null && prev.summaries.isEmpty()) sessionsForInit else prev.summaries,
                buffers = updatedBuffers,
            )
        }
        for (m in staleMethods) {
            debounceJobs.remove(m)?.cancel()
            projectionJobs.remove(m)?.cancel()
            freshnessJobs.remove(m)?.cancel()
        }
        if (staleMethods.isNotEmpty()) {
            uiScope.launch { loadIsolatedCopies(serverGen) }
        }
    }

    private suspend fun refreshLibraryGeneration(): String? {
        return try {
            val lib = service.library()
            applyObservedGeneration(lib.restoreGeneration, sessionsForInit = lib.sessions)
            lib.restoreGeneration
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            _state.value.restoreGeneration
        }
    }

    private suspend fun ensureRestoreGeneration(forceRefresh: Boolean = false): String {
        val existing = _state.value.restoreGeneration
        if (!forceRefresh && existing != null) return existing
        return refreshLibraryGeneration() ?: _state.value.restoreGeneration ?: ""
    }

    private suspend fun loadTrash() {
        _state.update { it.copy(loadingTrash = true) }
        try {
            val lib = service.library(deleted = true)
            applyObservedGeneration(lib.restoreGeneration)
            _state.update { prev ->
                prev.copy(
                    trashSummaries = lib.sessions,
                    loadingTrash = false,
                )
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            _state.update { it.copy(loadingTrash = false) }
        }
    }

    private suspend fun restoreUnsavedCopyIfBlank(method: String, generation: String) {
        val buf = _state.value.buffers[method]
        if (buf != null && (buf.sessionId != null || buf.hasContent)) return
        val restored = workCopyStore.loadLatestUnsaved(generation, method) ?: return
        val restoredDraft = restored.pendingDraft ?: restored.baseDraft ?: ForgeDraft()
        updateBuffer(method) { cur ->
            if (cur.sessionId != null || cur.hasContent) return@updateBuffer cur
            cur.copy(
                restoreGeneration = generation,
                localDraft = restoredDraft,
                dirty = restoredDraft != ForgeDraft(),
                record = restored,
            )
        }
    }

    private fun loadSessionIntoBuffer(
        method: String,
        sessionId: String,
        silentMissing: Boolean,
        forceSegment: String? = null,
    ) {
        updateBuffer(method) { buf ->
            val switching = buf.sessionId != null && buf.sessionId != sessionId
            val gen = _state.value.restoreGeneration.orEmpty()
            val seg = forceSegment ?: defaultSegmentForMethod(method)
            if (switching) {
                ForgeMethodBuffer(
                    method = method,
                    sessionId = sessionId,
                    restoreGeneration = _state.value.restoreGeneration,
                    loadingSession = true,
                    record = defaultRecordCopy(method, gen, sessionId = sessionId, segment = seg),
                )
            } else {
                buf.copy(
                    sessionId = sessionId,
                    loadingSession = true,
                    errorMessage = null,
                    errorCode = null,
                    record = (buf.record ?: defaultRecordCopy(method, gen, sessionId = sessionId, segment = seg)).let {
                        if (forceSegment != null) it.copy(segment = forceSegment) else it
                    },
                )
            }
        }
        uiScope.launch {
            try {
                val session = service.get(sessionId)
                if (_state.value.buffers[method]?.sessionId != sessionId) return@launch
                rememberMethodSession(method, session.summary.id)
                applyLoadedSession(
                    method = method,
                    session = session,
                    overwriteLocal = false,
                    forceSegment = forceSegment,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                val isNotFound = (e as? ForgeFailure)?.status == 404 ||
                    (e as? ForgeFailure)?.code == "forge_session_not_found"
                if (isNotFound) {
                    lastLoadedSessionByMethod.remove(method)
                    prefs.edit().remove(methodSessionPrefKey(method)).apply()
                    updateBuffer(method) {
                        ForgeMethodBuffer(
                            method = method,
                            sessionId = null,
                            restoreGeneration = _state.value.restoreGeneration,
                            record = defaultRecordCopy(method, _state.value.restoreGeneration.orEmpty()),
                            errorMessage = if (silentMissing) null else translateError(e),
                            errorCode = if (silentMissing) null else (e as? ForgeFailure)?.code,
                        )
                    }
                    if (_state.value.method == method) {
                        onSelectionChanged(method, null)
                    }
                } else {
                    updateBuffer(method) { it.copy(loadingSession = false) }
                    applyBufferError(method, e)
                }
            }
        }
    }

    private suspend fun handleObservedSummaries(summaries: List<ForgeSummary>) {
        _state.update { it.copy(summaries = summaries) }
        refreshMethodStatus()
        val activeBuf = _state.value.activeBuffer
        val sid = activeBuf.sessionId ?: return
        if (activeBuf.generationStale) return
        val observed = summaries.firstOrNull { it.id == sid }
        if (observed == null) {
            if (!activeBuf.dirty && activeBuf.conflict == null && activeBuf.summary != null) {
                lastLoadedSessionByMethod.remove(activeBuf.method)
                prefs.edit().remove(methodSessionPrefKey(activeBuf.method)).apply()
                updateBuffer(activeBuf.method) {
                    ForgeMethodBuffer(
                        method = activeBuf.method,
                        restoreGeneration = _state.value.restoreGeneration,
                        record = defaultRecordCopy(activeBuf.method, _state.value.restoreGeneration.orEmpty()),
                    )
                }
            }
            return
        }
        val prevSummary = activeBuf.summary
        val needsRefresh = prevSummary == null ||
            observed.seq > prevSummary.seq ||
            observed.revision != prevSummary.revision ||
            observed.activeRunId != prevSummary.activeRunId
        if (needsRefresh && !activeBuf.loadingSession) {
            refreshActiveSessionIncremental(
                method = activeBuf.method,
                sessionId = sid,
                forceFull = prevSummary == null || observed.revision != prevSummary.revision || observed.activeRunId != prevSummary.activeRunId,
                includeRunning = observed.activeRunId != null,
            )
        }
    }

    private suspend fun refreshActiveSessionIncremental(
        method: String,
        sessionId: String,
        forceFull: Boolean = false,
        includeRunning: Boolean = false,
    ): Boolean {
        val current = _state.value.buffers[method] ?: return true
        if (current.sessionId != sessionId || current.generationStale) return true
        return try {
            if (forceFull || current.summary == null) {
                val full = service.get(sessionId)
                if (_state.value.buffers[method]?.sessionId != sessionId) return true
                applyLoadedSession(method, full, overwriteLocal = false)
            } else {
                val maxSeq = current.steps.maxOfOrNull { it.seq } ?: 0L
                val delta = service.steps(sessionId, afterSeq = maxSeq, includeRunning = includeRunning || current.hasActiveRun)
                if (delta.isNotEmpty()) {
                    mergeStepSummaries(method, sessionId, delta)
                }
                val observed = _state.value.summaries.firstOrNull { it.id == sessionId }
                if (observed != null && (observed.revision != current.summary.revision || observed.activeRunId != current.summary.activeRunId)) {
                    val full = service.get(sessionId)
                    if (_state.value.buffers[method]?.sessionId != sessionId) return true
                    applyLoadedSession(method, full, overwriteLocal = false)
                }
            }
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun applyLoadedSession(
        method: String,
        session: ForgeSession,
        overwriteLocal: Boolean,
        forceSegment: String? = null,
    ) {
        var generationChanged = false
        var superseded = false
        var recordToSave: ForgeRecordCopy? = null
        fun ForgeMethodBuffer?.shows(sessionId: String): Boolean =
            this != null && this.sessionId == sessionId && summary != null

        val before = _state.value.buffers[method]
        if (before != null && before.sessionId != session.summary.id) detachBuffer(before)
        // Only the first read of a record takes the local copy. Afterwards memory is always newer.
        val persistedCopy = if (before.shows(session.summary.id)) {
            null
        } else {
            workCopyStore.loadBySession(session.restoreGeneration, method, session.summary.id)
        }

        updateBuffer(method) { prev ->
            val sameSession = prev.shows(session.summary.id)
            val switchedAway = prev.sessionId != session.summary.id && prev.sessionId != before?.sessionId
            val olderThanLocal = sameSession && !overwriteLocal &&
                prev.restoreGeneration == session.restoreGeneration &&
                session.summary.revision < (prev.summary?.revision ?: 0L)
            if (switchedAway || olderThanLocal) {
                superseded = true
                return@updateBuffer if (olderThanLocal) prev.copy(loadingSession = false) else prev
            }
            if (!overwriteLocal && sameSession &&
                prev.restoreGeneration != null &&
                prev.restoreGeneration != session.restoreGeneration
            ) {
                generationChanged = true
                return@updateBuffer prev.copy(
                    loadingSession = false,
                    generationStale = true,
                )
            }

            val validStepIds = session.steps.mapTo(HashSet(session.steps.size)) { it.id }
            val loadedRecord = when {
                sameSession && prev.record != null -> prev.record.copy(
                    restoreGeneration = session.restoreGeneration,
                    sessionId = session.summary.id,
                    segment = forceSegment ?: prev.record.segment.ifBlank { defaultSegmentForMethod(method) },
                )
                persistedCopy != null && persistedCopy.restoreGeneration == session.restoreGeneration -> {
                    val filteredByStep = persistedCopy.byStep.filterKeys { it.isEmpty() || it in validStepIds }
                    persistedCopy.copy(
                        byStep = filteredByStep,
                        activeStepId = persistedCopy.activeStepId?.takeIf { it in validStepIds },
                        segment = forceSegment
                            ?: prev.record?.segment?.takeIf {
                                prev.sessionId == session.summary.id && it.isNotBlank() && it != defaultSegmentForMethod(method)
                            }
                            ?: persistedCopy.segment.ifBlank { defaultSegmentForMethod(method) },
                    )
                }
                else -> defaultRecordCopy(
                    method = method,
                    restoreGeneration = session.restoreGeneration,
                    sessionId = session.summary.id,
                    segment = forceSegment
                        ?: prev.record?.segment?.takeIf { prev.sessionId == session.summary.id && it.isNotBlank() }
                        ?: defaultSegmentForMethod(method),
                ).copy(baseRevision = session.summary.revision, baseDraft = session.draft)
            }

            var resolvedConflict = prev.conflict.takeIf { sameSession }
            fun mergeLocal(base: ForgeDraft?, baseRevision: Long, local: ForgeDraft): ForgeDraft {
                val merge = mergeForgeDraftThreeWay(base, local, session.draft)
                if (merge.conflictedFields.isEmpty()) return merge.merged
                resolvedConflict = ForgeDraftConflict(
                    sessionId = session.summary.id,
                    baseRevision = baseRevision,
                    localDraft = local,
                    remoteSession = session,
                    errorCode = "forge_revision_conflict",
                    dialogOpen = false,
                    mergedDraft = merge.merged,
                    conflictedFields = merge.conflictedFields,
                )
                return local
            }
            val unsyncedCopy = persistedCopy?.pendingDraft?.withBookTextFrom(session.draft)?.takeIf { it != session.draft }
            val nextDraft: ForgeDraft = when {
                overwriteLocal -> session.draft
                sameSession && (prev.conflict != null || prev.generationStale) -> prev.localDraft
                // The saved draft moved while there are unsaved edits, or is this buffer's own save still in flight.
                sameSession && prev.dirty -> mergeLocal(
                    base = if (session.draft == prev.pendingDraftSnapshot) session.draft else prev.serverDraft,
                    baseRevision = prev.summary?.revision ?: 0L,
                    local = prev.localDraft,
                )
                !sameSession && persistedCopy != null && unsyncedCopy != null -> if (persistedCopy.baseRevision == session.summary.revision) {
                    unsyncedCopy
                } else {
                    mergeLocal(
                        base = persistedCopy.baseDraft?.let { it.withBookTextFrom(session.draft) ?: it },
                        baseRevision = persistedCopy.baseRevision,
                        local = unsyncedCopy,
                    )
                }
                else -> session.draft
            }

            val mergedCache = if (sameSession) {
                prev.loadedSteps.filterKeys { id -> id in validStepIds }
            } else {
                emptyMap()
            }

            val nowHasActiveRun = session.summary.activeRunId != null || session.steps.any { it.isActiveStatus() }
            val nextRunStarted = when {
                nowHasActiveRun -> prev.runStartedElapsedMs.takeIf { sameSession } ?: SystemClock.elapsedRealtime()
                else -> null
            }
            val seenResultSeq = if (sameSession) prev.seenResultSeq ?: 0L else session.steps.latestRunResultSeq()
            // The service may already point at a draft the user has not been offered yet.
            val finalDraft = if (sameSession && !overwriteLocal && prev.userEditedSinceRunStart &&
                session.steps.any { it.isRunResult() && it.seq > seenResultSeq }
            ) {
                nextDraft.copy(
                    resultId = prev.shownSteps.resolveActiveResult(prev.localDraft)?.id ?: prev.localDraft.resultId,
                )
            } else {
                nextDraft
            }

            val dirty = finalDraft != session.draft
            val nextRecord = loadedRecord.copy(activeStepId = finalDraft.resultId ?: loadedRecord.activeStepId).let { rec ->
                // An open conflict still needs the draft both sides started from.
                if (resolvedConflict != null) rec
                else rec.copy(
                    baseRevision = session.summary.revision,
                    baseDraft = session.draft,
                    pendingDraft = finalDraft.takeIf { dirty },
                )
            }
            if (nextRecord != prev.record) recordToSave = nextRecord
            val host = if (prev.sessionId == session.summary.id) prev else ForgeMethodBuffer(method = method)
            host.copy(
                sessionId = session.summary.id,
                summary = session.summary,
                restoreGeneration = if (sameSession && prev.generationStale && !overwriteLocal) {
                    prev.restoreGeneration
                } else {
                    session.restoreGeneration
                },
                serverDraft = session.draft,
                localDraft = finalDraft,
                dirty = dirty,
                loadingSession = false,
                steps = session.steps,
                loadedSteps = mergedCache,
                selectedStepId = host.selectedStepId?.takeIf { it in validStepIds },
                conflict = resolvedConflict,
                generationStale = if (overwriteLocal) false else host.generationStale,
                record = nextRecord,
                runStartedElapsedMs = nextRunStarted,
                runStartUserEdits = host.runStartUserEdits ?: host.userEdits.takeIf { nowHasActiveRun },
                seenResultSeq = seenResultSeq,
                newResultBannerStepId = host.newResultBannerStepId?.takeIf { it in validStepIds },
                liveTail = if (nowHasActiveRun) host.liveTail else null,
            )
        }
        if (superseded) return
        recordToSave?.let { workCopyStore.enqueueSave(it) }
        if (generationChanged) {
            debounceJobs.remove(method)?.cancel()
            applyObservedGeneration(session.restoreGeneration)
            return
        }
        applyObservedGeneration(session.restoreGeneration)
        val activeBuf = _state.value.buffers[method]
        val toHydrate = selectStepIdsToHydrate(
            method = method,
            draft = session.draft,
            steps = session.steps,
            record = activeBuf?.record,
            selectedStepId = activeBuf?.selectedStepId,
        )
        if (toHydrate.isNotEmpty()) {
            ensureStepsLoaded(method, session.summary.id, toHydrate)
        }
        settleArrivedResult(method, session.summary.id)
        refreshShownProjection(method)
        scheduleDebouncedFlush(method)
        if (method == "blend" || method == "temper") {
            scheduleFreshnessCheck(method)
        }
    }

    private suspend fun mergeStepSummaries(
        method: String,
        sessionId: String,
        delta: List<ForgeStep>,
    ) {
        var nextSteps: List<ForgeStep> = emptyList()
        var currentDraft = ForgeDraft()
        var selectedId: String? = null
        updateBuffer(method) { prev ->
            if (prev.sessionId != sessionId) return@updateBuffer prev
            val byId = LinkedHashMap<String, ForgeStep>(prev.steps.size + delta.size)
            for (s in prev.steps) byId[s.id] = s
            for (s in delta) {
                val old = byId[s.id]
                byId[s.id] = if (old != null && s.isActiveStatus() && old.seq == s.seq) {
                    s.copy(total = maxOf(old.total, s.total))
                } else {
                    s
                }
            }
            val merged = byId.values.toList()
            nextSteps = merged
            currentDraft = prev.localDraft
            selectedId = prev.selectedStepId
            val updatedSummary = prev.summary?.copy(
                seq = maxOf(prev.summary.seq, delta.maxOfOrNull { it.seq } ?: prev.summary.seq),
            )
            val nowHasActive = updatedSummary?.activeRunId != null || merged.any { it.isActiveStatus() }
            prev.copy(
                summary = updatedSummary,
                steps = merged,
                runStartedElapsedMs = if (nowHasActive) (prev.runStartedElapsedMs ?: SystemClock.elapsedRealtime()) else null,
                runStartUserEdits = prev.runStartUserEdits ?: prev.userEdits.takeIf { nowHasActive },
            )
        }
        // Only hydrate terminal or non-running changed steps so active streaming ticks stay lightweight.
        val terminalDeltaIds = delta.filter { !it.isActiveStatus() }.map { it.id }
        val activeRec = _state.value.buffers[method]?.record
        val toHydrate = (
            terminalDeltaIds + selectStepIdsToHydrate(
                method = method,
                draft = currentDraft,
                steps = nextSteps,
                record = activeRec,
                selectedStepId = selectedId,
            )
            ).distinct()
        if (toHydrate.isNotEmpty()) {
            ensureStepsLoaded(method, sessionId, toHydrate)
        }
        settleArrivedResult(method, sessionId)
        refreshShownProjection(method)
        scheduleDebouncedFlush(method)
    }

    private fun selectStepIdsToHydrate(
        method: String,
        draft: ForgeDraft,
        steps: List<ForgeStep>,
        record: ForgeRecordCopy?,
        selectedStepId: String?,
    ): List<String> {
        if (steps.isEmpty()) return emptyList()
        val required = computeRequiredForgeStepIds(
            method = method,
            draft = draft,
            steps = steps,
            record = record,
            selectedStepId = selectedStepId,
        )
        val ordered = LinkedHashSet<String>(required)
        // Prefetch at most RECENT_STEPS_TO_HYDRATE (12) non-essential terminal steps;
        // required dependency closure is never truncated by the prefetch cap.
        val nonEssential = steps.asSequence()
            .filter { !it.isActiveStatus() && it.id !in required }
            .toList()
            .takeLast(RECENT_STEPS_TO_HYDRATE)
        for (step in nonEssential) {
            ordered.add(step.id)
        }
        val validIds = steps.mapTo(HashSet(steps.size)) { it.id }
        return ordered.filter { it in validIds }
    }

    private suspend fun ensureStepsLoaded(method: String, sessionId: String, stepIds: List<String>) {
        val initialBuf = _state.value.buffers[method] ?: return
        if (initialBuf.sessionId != sessionId) return
        val summaryById = initialBuf.steps.associateBy { it.id }
        val needed = stepIds.distinct().filter { id ->
            val summary = summaryById[id] ?: return@filter false
            if (summary.isActiveStatus()) return@filter false
            if (id in initialBuf.loadingStepIds) return@filter false
            val cached = initialBuf.loadedSteps[id]
            cached == null || cached.seq < summary.seq || cached.status != summary.status
        }
        if (needed.isEmpty()) return

        val expectedGen = initialBuf.restoreGeneration ?: _state.value.restoreGeneration
        updateBuffer(method) { cur ->
            if (cur.sessionId != sessionId) cur
            else cur.copy(
                loadingStepIds = cur.loadingStepIds + needed,
                failedStepIds = cur.failedStepIds - needed.toSet(),
            )
        }

        try {
            for (batch in needed.chunked(HYDRATION_BATCH_SIZE)) {
                val curBefore = _state.value.buffers[method]
                if (curBefore == null || curBefore.sessionId != sessionId || curBefore.generationStale) {
                    break
                }
                val batchSet = batch.toSet()
                try {
                    val details = service.details(
                        sessionId = sessionId,
                        expectedGeneration = expectedGen,
                        ids = batch,
                        end = STEP_TEXT_PAGE_SIZE,
                    )
                    val detailById = details.associateBy { it.id }
                    updateBuffer(method) { cur ->
                        if (cur.sessionId != sessionId) return@updateBuffer cur
                        val curSummaryById = cur.steps.associateBy { it.id }
                        val nextLoaded = LinkedHashMap(cur.loadedSteps)
                        val missingFromResponse = LinkedHashSet<String>()
                        for (id in batch) {
                            val fetched = detailById[id]
                            val summary = curSummaryById[id]
                            if (fetched != null && (summary == null || (fetched.seq >= summary.seq && fetched.status == summary.status))) {
                                nextLoaded[id] = fetched
                            } else if (summary != null && !summary.isActiveStatus() && id !in nextLoaded) {
                                missingFromResponse.add(id)
                            }
                        }
                        val trimmedLoaded = evictNonProtectedLoadedSteps(
                            method = cur.method,
                            draft = cur.localDraft,
                            steps = cur.steps,
                            record = cur.record,
                            selectedStepId = cur.selectedStepId,
                            loaded = nextLoaded,
                        )
                        cur.copy(
                            loadedSteps = trimmedLoaded,
                            loadingStepIds = cur.loadingStepIds - batchSet,
                            failedStepIds = (cur.failedStepIds - batchSet) + missingFromResponse,
                        )
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (err: Throwable) {
                    if ((err as? ForgeFailure)?.code == DistillErrorCodes.RESTORE_GENERATION_CHANGED) {
                        updateBuffer(method) { cur ->
                            if (cur.sessionId != sessionId) cur
                            else cur.copy(
                                generationStale = true,
                                loadingStepIds = cur.loadingStepIds - batchSet,
                                failedStepIds = cur.failedStepIds + batchSet,
                            )
                        }
                        break
                    }
                    updateBuffer(method) { cur ->
                        if (cur.sessionId != sessionId) cur
                        else cur.copy(
                            loadingStepIds = cur.loadingStepIds - batchSet,
                            failedStepIds = cur.failedStepIds + batchSet,
                        )
                    }
                }
            }
        } finally {
            val neededSet = needed.toSet()
            updateBuffer(method) { cur ->
                if (cur.sessionId != sessionId || cur.loadingStepIds.none { it in neededSet }) cur
                else cur.copy(loadingStepIds = cur.loadingStepIds - neededSet)
            }
        }
        refreshShownProjection(method)
        if (method == "blend" || method == "temper") {
            scheduleFreshnessCheck(method)
        }
    }

    private fun evictNonProtectedLoadedSteps(
        method: String,
        draft: ForgeDraft,
        steps: List<ForgeStep>,
        record: ForgeRecordCopy?,
        selectedStepId: String?,
        loaded: LinkedHashMap<String, ForgeStep>,
    ): Map<String, ForgeStep> {
        if (loaded.size <= MAX_LOADED_STEP_CACHE) return loaded
        val protectedIds = computeRequiredForgeStepIds(method, draft, steps, record, selectedStepId)
        val iterator = loaded.entries.iterator()
        while (loaded.size > MAX_LOADED_STEP_CACHE && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in protectedIds) {
                iterator.remove()
            }
        }
        return loaded
    }

    private fun refreshShownProjection(method: String) {
        if (_state.value.method != method) return
        val buf = _state.value.buffers[method] ?: return
        val shown = buf.shownSteps.resolveActiveResult(buf.localDraft, buf.hydrationStates) ?: return
        val current = buf.projection?.takeIf { buf.projectionStepId == shown.id }
        if (!buf.projecting && current?.editSeq != (buf.record?.workFor(shown.id)?.editSeq ?: 0L)) {
            requestProjection(shown.id)
        }
    }

    private fun scheduleFreshnessCheck(method: String) {
        val buf = _state.value.buffers[method] ?: return
        if (buf.sessionId == null || buf.dirty || buf.generationStale) return
        val kinds = when (method) {
            "blend" -> setOf("analyze_blend")
            "temper" -> setOf("diagnose")
            else -> return
        }
        val analysis = buf.mergedSteps.resolveActiveAnalysis(buf.localDraft, kinds, buf.hydrationStates) ?: return
        refreshFreshness(
            forgeCmd(
                action = if (method == "blend") "compose" else "revise_and_retest",
                stepId = analysis.id,
            ),
        )
    }

    // ---- Internal Helpers ----

    private fun scheduleDebouncedFlush(method: String) {
        debounceJobs.remove(method)?.cancel()
        val buf = _state.value.buffers[method] ?: return
        if (!buf.dirty || buf.conflict != null || buf.generationStale) return
        val hasSession = buf.sessionId != null
        if (!hasSession && !buf.localDraft.hasSubstantiveInput(method)) return

        debounceJobs[method] = uiScope.launch {
            delay(if (hasSession) DRAFT_DEBOUNCE_EXISTING_MS else DRAFT_DEBOUNCE_CREATE_MS)
            debounceJobs.remove(method)
            flushDraft(method, forceCreate = false)
        }
    }

    private fun rememberMethodSession(method: String, sessionId: String) {
        lastLoadedSessionByMethod[method] = sessionId
        prefs.edit().putString(methodSessionPrefKey(method), sessionId).apply()
    }

    private fun updateBuffer(method: String, transform: (ForgeMethodBuffer) -> ForgeMethodBuffer) {
        _state.update { prev ->
            val current = prev.buffers[method] ?: ForgeMethodBuffer(
                method = method,
                restoreGeneration = prev.restoreGeneration,
                record = defaultRecordCopy(method, prev.restoreGeneration.orEmpty()),
            )
            val next = transform(current)
            if (next === current) prev else prev.copy(buffers = prev.buffers + (method to next))
        }
    }

    private fun applyBufferError(method: String, error: Throwable) {
        val failure = error as? ForgeFailure
        val code = failure?.code
        val httpStatus = failure?.status
        val msg = translateForgeError(context, code, httpStatus = httpStatus)
        updateBuffer(method) {
            it.copy(
                errorMessage = msg,
                errorCode = code,
                errorHttpStatus = httpStatus,
                errorCanRetryNonStream = false,
            )
        }
    }

    private fun translateError(error: Throwable): String {
        val failure = error as? ForgeFailure
        return translateForgeError(context, failure?.code, httpStatus = failure?.status)
    }

    private fun resolveStyleSaveName(
        method: String,
        userSaveName: String?,
        step: ForgeStep?,
        draft: ForgeDraft,
    ): String {
        userSaveName?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        val primarySourceName = draft.sources.firstOrNull { it.kind == "style" }?.name?.trim()?.takeIf { it.isNotBlank() }
            ?: step?.original?.name?.trim()?.takeIf { it.isNotBlank() }
        val suggested = step?.output?.suggestedName
            ?.replace(Regex("""[\r\n\t]+"""), " ")
            ?.replace(Regex("""\s{2,}"""), " ")
            ?.trim()
            ?.takeCodePoints(MAX_SUGGESTED_NAME_CHARS)
            ?.takeIf { it.isNotBlank() && it != primarySourceName }
        if (suggested != null) return suggested
        val styleName = step?.output?.style?.name?.trim()?.takeIf { it.isNotBlank() }
        if (primarySourceName == null && method != "heart" && styleName != null) return styleName
        val methodName = context.getString(forgeMethodNameRes(method))
        return if (primarySourceName != null) {
            context.getString(R.string.forge_shell_default_style_pair_name, primarySourceName, methodName)
        } else {
            context.getString(R.string.forge_shell_default_new_style_name, methodName)
        }
    }

    private fun String.takeCodePoints(limit: Int): String {
        if (length <= limit) return this
        var count = 0
        var i = 0
        while (i < length && count < limit) {
            val cp = codePointAt(i)
            i += Character.charCount(cp)
            count++
        }
        return substring(0, i)
    }

    private fun newOperationId(): String = "op_${Uuid.random()}"

    private companion object {
        const val PREFS_NAME = "distill_ui_prefs"
        val TRIAL_ACTIONS = setOf("write", "write_original", "rewrite")
        const val DRAFT_DEBOUNCE_EXISTING_MS = 700L
        const val DRAFT_DEBOUNCE_CREATE_MS = 1_200L
        const val ACTIVE_POLL_INTERVAL_MS = 1_500L
        const val ACTIVE_POLL_MAX_BACKOFF_MS = 8_000L
        const val LEAVE_FLUSH_TIMEOUT_MS = 2_000L
        const val STEP_TEXT_PAGE_SIZE = 65_536
        const val HYDRATION_BATCH_SIZE = 4
        const val RECENT_STEPS_TO_HYDRATE = 12
        const val MAX_LOADED_STEP_CACHE = 48
        const val MAX_SUGGESTED_NAME_CHARS = 12

        fun methodSessionPrefKey(method: String): String = "forge_last_session_$method"
    }
}

@Composable
internal fun rememberForgeShellController(
    service: DistillSessionService,
    flushScope: CoroutineScope,
    context: Context,
    onOpenStyle: (String) -> Unit,
    onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    onSelectionChanged: (method: String, sessionId: String?) -> Unit,
    onUseForAssistant: (String) -> Unit = onOpenStyle,
    onCreatePlainStyle: (suspend (DistillCreateStyleRequest) -> DistillStyleDetail?)? = null,
): ForgeShellController {
    val uiScope = rememberCoroutineScope()
    val controller = remember(service, flushScope, context) {
        ForgeShellController(
            service = service,
            uiScope = uiScope,
            flushScope = flushScope,
            context = context,
            onOpenStyle = onOpenStyle,
            onShowMessage = onShowMessage,
            onSelectionChanged = onSelectionChanged,
            onUseForAssistant = onUseForAssistant,
            onCreatePlainStyle = onCreatePlainStyle,
        )
    }
    DisposableEffect(controller) {
        controller.start()
        onDispose { controller.dispose() }
    }
    // Bound to the whole page, so polling also stops when the app is left from the library or the editor.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { controller.onResume() }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { controller.onPause() }
    return controller
}

/**
 * Translates any Forge error code through the single [ForgePresentation] whitelist.
 * Never echoes raw exception messages or internal English error codes.
 */
internal fun translateForgeError(
    context: Context,
    errorCode: String?,
    httpStatus: Int? = null,
    canRetryNonStream: Boolean = false,
): String {
    val presentation = ForgePresentation.errorPresentation(
        code = errorCode,
        httpStatus = httpStatus,
        canRetryNonStream = canRetryNonStream,
    )
    return context.getString(presentation.titleRes)
}

@StringRes
internal fun forgeMethodNameRes(method: String): Int = when (method) {
    "extract" -> R.string.distill_forge_grid_method_extract
    "blend" -> R.string.distill_forge_grid_method_blend
    "condense" -> R.string.distill_forge_grid_method_condense
    "generalize" -> R.string.distill_forge_grid_method_generalize
    "heart" -> R.string.distill_forge_grid_method_heart
    "branch" -> R.string.distill_forge_grid_method_branch
    "feedback" -> R.string.distill_forge_grid_method_feedback
    "compare" -> R.string.distill_forge_grid_method_compare
    "temper" -> R.string.distill_forge_grid_method_temper
    else -> R.string.distill_forge_grid_method_heart
}

@StringRes
internal fun forgeStepStatusLabelRes(status: String): Int = when (status) {
    "queued" -> R.string.forge_shell_status_queued
    "running" -> R.string.forge_shell_status_running
    "stopping" -> R.string.forge_shell_status_stopping
    "done" -> R.string.forge_shell_status_done
    "partial" -> R.string.forge_shell_status_partial
    "failed" -> R.string.forge_shell_status_failed
    "stopped" -> R.string.forge_shell_status_stopped
    "unconfirmed" -> R.string.forge_shell_status_unconfirmed
    else -> R.string.forge_shell_status_done
}

@StringRes
internal fun forgeStepKindLabelRes(kind: String): Int = when (kind) {
    "explore" -> R.string.forge_shell_kind_explore
    "compose" -> R.string.forge_shell_kind_compose
    "find_evidence" -> R.string.forge_shell_kind_find_evidence
    "analyze_blend" -> R.string.forge_shell_kind_analyze_blend
    "extract_prose" -> R.string.forge_shell_kind_extract_prose
    "revise" -> R.string.forge_shell_kind_revise
    "derive_task" -> R.string.forge_shell_kind_derive_task
    "compare" -> R.string.forge_shell_kind_compare
    "write" -> R.string.forge_shell_kind_write
    "write_original" -> R.string.forge_shell_kind_write_original
    "rewrite" -> R.string.forge_shell_kind_rewrite
    "generate_tasks" -> R.string.forge_shell_kind_generate_tasks
    "diagnose" -> R.string.forge_shell_kind_diagnose
    "revise_and_retest" -> R.string.forge_shell_kind_revise_and_retest
    "edit" -> R.string.forge_shell_kind_edit
    "apply" -> R.string.forge_shell_kind_apply
    else -> R.string.forge_shell_kind_revise
}

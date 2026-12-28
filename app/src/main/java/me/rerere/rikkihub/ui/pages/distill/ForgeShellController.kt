package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillSessionService
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeFailure
import me.rerere.rikkihub.data.distill.ForgePreview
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
)

internal data class ForgePreviewDialogState(
    val method: String,
    val sessionId: String,
    val command: ForgeCommand,
    val preview: ForgePreview? = null,
    val loading: Boolean = true,
    val error: String? = null,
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
    val targetBlend: ForgeSummary,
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
    val selectedStepId: String? = null,
    val conflict: ForgeDraftConflict? = null,
    val generationStale: Boolean = false,
    val errorMessage: String? = null,
    val pendingCreateOpId: String? = null,
    val pendingCreateSnapshot: ForgeDraft? = null,
    val pendingDraftOpId: String? = null,
    val pendingDraftSnapshot: ForgeDraft? = null,
) {
    val activeRunId: String?
        get() = summary?.activeRunId ?: steps.lastOrNull { it.isActiveStatus() }?.runId

    val hasActiveRun: Boolean
        get() = activeRunId != null || steps.any { it.isActiveStatus() }

    /** Steps ordered chronologically with loaded full outputs/originals merged in. */
    val mergedSteps: List<ForgeStep>
        get() = steps.map { base ->
            val cached = loadedSteps[base.id]
            if (cached != null && cached.seq >= base.seq) cached else base
        }

    val hasContent: Boolean
        get() = sessionId != null || localDraft.hasSubstantiveInput(method)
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
) {
    val activeBuffer: ForgeMethodBuffer
        get() = buffers[method] ?: ForgeMethodBuffer(method = method, restoreGeneration = restoreGeneration)
}

internal fun ForgeStep.isActiveStatus(): Boolean =
    status == "queued" || status == "running" || status == "stopping"

internal fun ForgeStep.isRetryableStatus(): Boolean =
    status == "failed" || status == "stopped" || status == "partial" || status == "unconfirmed"

internal fun ForgeDraft.hasSubstantiveInput(method: String): Boolean {
    if (sources.isNotEmpty() || tasks.isNotEmpty() || marks.isNotEmpty() || choices.isNotEmpty()) return true
    if (title.isNotBlank() || intent.isNotBlank() || direction.isNotBlank() || keep.isNotBlank() || feedback.isNotBlank()) {
        return true
    }
    return method == "heart" && intent.isNotBlank()
}

internal fun defaultPreviewCommandForMethod(method: String, draft: ForgeDraft, steps: List<ForgeStep>): ForgeCommand = when (method) {
    "heart" -> ForgeCommand(
        operationId = "",
        restoreGeneration = "",
        action = if (draft.choices.any { it.choice == "like" }) "compose" else "explore",
    )
    "extract" -> ForgeCommand(operationId = "", restoreGeneration = "", action = "find_evidence")
    "blend" -> {
        val analysis = steps.resolveActiveAnalysis(draft, setOf("analyze_blend"))
            ?.takeIf { it.status == "done" }
        if (analysis != null) {
            ForgeCommand(operationId = "", restoreGeneration = "", action = "compose", stepId = analysis.id)
        } else {
            ForgeCommand(operationId = "", restoreGeneration = "", action = "analyze_blend")
        }
    }
    "condense", "generalize", "branch" -> ForgeCommand(operationId = "", restoreGeneration = "", action = "revise")
    "feedback" -> ForgeCommand(
        operationId = "",
        restoreGeneration = "",
        action = if (draft.sources.any { it.kind == "prose" } && draft.feedback.isBlank() && draft.marks.isEmpty()) "derive_task" else "revise",
    )
    "compare" -> if (draft.tasks.isNotEmpty() && draft.analysisId != null) {
        ForgeCommand(operationId = "", restoreGeneration = "", action = "write", taskIds = draft.tasks.map { it.id })
    } else {
        ForgeCommand(operationId = "", restoreGeneration = "", action = "compare")
    }
    "temper" -> if (draft.tasks.isEmpty()) {
        ForgeCommand(operationId = "", restoreGeneration = "", action = "generate_tasks")
    } else {
        ForgeCommand(operationId = "", restoreGeneration = "", action = "write", taskIds = draft.tasks.map { it.id })
    }
    else -> ForgeCommand(operationId = "", restoreGeneration = "", action = "explore")
}

@Stable
internal class ForgeShellController(
    private val service: DistillSessionService,
    private val uiScope: CoroutineScope,
    private val flushScope: CoroutineScope,
    private val context: Context,
    private val onOpenStyle: (String) -> Unit,
    private val onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    private val onSelectionChanged: (method: String, sessionId: String?) -> Unit,
) {
    private val _state = MutableStateFlow(ForgeShellUiState())
    val state: StateFlow<ForgeShellUiState> = _state.asStateFlow()

    private val writeMutex = Mutex()
    private val debounceJobs = HashMap<String, Job>()
    private val lastLoadedSessionByMethod = HashMap<String, String>()
    private var observeJob: Job? = null
    private var activePollJob: Job? = null
    private var started = false

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun start() {
        if (started) return
        started = true
        uiScope.launch {
            refreshLibraryGeneration()
        }
        observeJob = uiScope.launch {
            service.observe().collect { summaries ->
                handleObservedSummaries(summaries)
            }
        }
        activePollJob = uiScope.launch {
            while (isActive) {
                delay(ACTIVE_POLL_INTERVAL_MS)
                val buf = _state.value.activeBuffer
                val sid = buf.sessionId
                if (sid != null && buf.hasActiveRun && !buf.loadingSession) {
                    refreshActiveSessionIncremental(buf.method, sid)
                }
            }
        }
    }

    fun dispose() {
        observeJob?.cancel()
        activePollJob?.cancel()
        debounceJobs.values.forEach { it.cancel() }
        debounceJobs.clear()
    }

    fun onResume() {
        uiScope.launch {
            refreshLibraryGeneration()
            val buf = _state.value.activeBuffer
            val sid = buf.sessionId
            if (sid != null && !buf.generationStale) {
                refreshActiveSessionIncremental(buf.method, sid, forceFull = true)
            }
        }
    }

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
            if (prevBuf != null && prevBuf.dirty && !prevBuf.generationStale && prevBuf.conflict == null &&
                (prevBuf.sessionId != null || prevBuf.localDraft.hasSubstantiveInput(prevMethod))
            ) {
                flushScope.launch {
                    runCatching { flushDraft(prevMethod) }
                }
            }
        }

        val existing = _state.value.buffers[targetMethod]
        val targetSessionId = explicitSessionId
            ?: existing?.sessionId
            ?: lastLoadedSessionByMethod[targetMethod]
            ?: prefs.getString(methodSessionPrefKey(targetMethod), null)?.takeIf { it.isNotBlank() }

        _state.update { prev ->
            val buf = prev.buffers[targetMethod] ?: ForgeMethodBuffer(
                method = targetMethod,
                sessionId = targetSessionId,
                restoreGeneration = prev.restoreGeneration,
            )
            prev.copy(
                method = targetMethod,
                buffers = prev.buffers + (targetMethod to buf),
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
        }
    }

    fun startNewSession(method: String = _state.value.method, initialDraft: ForgeDraft = ForgeDraft()) {
        val targetMethod = normalizeForgeMethod(method)
        val prevBuf = _state.value.buffers[targetMethod]
        captureDetachedFlush(prevBuf)?.let { snap ->
            flushScope.launch { runCatching { flushDetachedSnapshot(snap) } }
        }
        debounceJobs.remove(targetMethod)?.cancel()
        lastLoadedSessionByMethod.remove(targetMethod)
        prefs.edit().remove(methodSessionPrefKey(targetMethod)).apply()

        val fresh = ForgeMethodBuffer(
            method = targetMethod,
            sessionId = null,
            restoreGeneration = _state.value.restoreGeneration,
            serverDraft = ForgeDraft(),
            localDraft = initialDraft,
            dirty = initialDraft != ForgeDraft(),
        )
        _state.update { prev ->
            prev.copy(
                method = targetMethod,
                buffers = prev.buffers + (targetMethod to fresh),
                historySheetOpen = false,
            )
        }
        onSelectionChanged(targetMethod, null)
    }

    fun openSession(summary: ForgeSummary) {
        val targetMethod = normalizeForgeMethod(summary.method)
        val prevMethod = _state.value.method
        val prevBuf = _state.value.buffers[prevMethod]
        if (prevBuf != null && prevBuf.sessionId != summary.id) {
            if (prevMethod == targetMethod) {
                captureDetachedFlush(prevBuf)?.let { snap ->
                    flushScope.launch { runCatching { flushDetachedSnapshot(snap) } }
                }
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
                captureDetachedFlush(existingTargetBuf)?.let { snap ->
                    flushScope.launch { runCatching { flushDetachedSnapshot(snap) } }
                }
            }
        }
        debounceJobs.remove(targetMethod)?.cancel()
        _state.update { it.copy(historySheetOpen = false, method = targetMethod) }
        rememberMethodSession(targetMethod, summary.id)
        onSelectionChanged(targetMethod, summary.id)
        loadSessionIntoBuffer(targetMethod, summary.id, silentMissing = false)
    }

    fun onDraftChange(nextDraft: ForgeDraft) {
        val method = _state.value.method
        val prevBuf = _state.value.buffers[method]
        val newlyReferencedSteps = buildList {
            nextDraft.resultId?.takeIf { it != prevBuf?.localDraft?.resultId }?.let(::add)
            nextDraft.analysisId?.takeIf { it != prevBuf?.localDraft?.analysisId }?.let(::add)
        }
        updateBuffer(method) { buf ->
            if (buf.localDraft == nextDraft) {
                buf
            } else {
                val dirty = nextDraft != buf.serverDraft
                buf.copy(
                    localDraft = nextDraft,
                    dirty = dirty,
                    errorMessage = null,
                    pendingCreateOpId = if (buf.pendingCreateSnapshot == nextDraft) buf.pendingCreateOpId else null,
                    pendingCreateSnapshot = if (buf.pendingCreateSnapshot == nextDraft) buf.pendingCreateSnapshot else null,
                    pendingDraftOpId = if (buf.pendingDraftSnapshot == nextDraft) buf.pendingDraftOpId else null,
                    pendingDraftSnapshot = if (buf.pendingDraftSnapshot == nextDraft) buf.pendingDraftSnapshot else null,
                )
            }
        }
        val sid = _state.value.buffers[method]?.sessionId
        if (sid != null && newlyReferencedSteps.isNotEmpty()) {
            uiScope.launch { ensureStepsLoaded(method, sid, newlyReferencedSteps) }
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
        updateBuffer(_state.value.method) { it.copy(errorMessage = null) }
    }

    fun selectStep(stepId: String?) {
        val method = _state.value.method
        updateBuffer(method) { it.copy(selectedStepId = stepId) }
        val sid = _state.value.buffers[method]?.sessionId
        if (sid != null && stepId != null) {
            uiScope.launch { ensureStepsLoaded(method, sid, listOf(stepId)) }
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
                        output = (page.output ?: current.output)?.copy(text = prevText + appendedText),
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
                updateBuffer(method) { b ->
                    b.copy(
                        loadingStepIds = b.loadingStepIds - stepId,
                        errorMessage = translateError(e),
                    )
                }
            }
        }
    }

    // ---- Modal Controls & Back Interception ----

    fun setHistorySheetOpen(open: Boolean) {
        _state.update { it.copy(historySheetOpen = open) }
        if (open) {
            uiScope.launch { loadTrash() }
        }
    }

    fun setModelsSheetOpen(open: Boolean) {
        _state.update { it.copy(modelsSheetOpen = open) }
    }

    fun setStepsSheetOpen(open: Boolean) {
        _state.update { it.copy(stepsSheetOpen = open) }
        if (open) {
            val buf = _state.value.activeBuffer
            val sid = buf.sessionId
            if (sid != null) {
                uiScope.launch { refreshActiveSessionIncremental(buf.method, sid) }
            }
        }
    }

    fun openConflictDialog() {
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
            s.historySheetOpen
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
                _state.update { it.copy(stepsSheetOpen = false) }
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
            else -> false
        }
    }

    // ---- Incoming Material Placement (Editor / Library -> Forge) ----

    fun acceptIncomingMaterial(material: ForgeIncomingMaterial) {
        val defaultMethod = material.suggestedMethod
            ?.let(::normalizeForgeMethod)
            ?: _state.value.method.takeIf { it != "heart" && it != "extract" }
            ?: "blend"
        val existingBuf = _state.value.buffers[defaultMethod]
        if (material.suggestedMethod != null && (existingBuf == null || !existingBuf.hasContent)) {
            applyIncomingAsNew(material, defaultMethod)
        } else {
            _state.update {
                it.copy(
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

    fun applyIncomingToCurrent(material: ForgeIncomingMaterial, method: String, asPrimary: Boolean = false) {
        val targetMethod = normalizeForgeMethod(method)
        _state.update { it.copy(incomingPlacement = null) }
        selectMethod(targetMethod)
        updateBuffer(targetMethod) { buf ->
            val currentSources = buf.localDraft.sources
            val nextSources = if (asPrimary) {
                listOf(material.source) + currentSources
            } else {
                currentSources + material.source
            }
            val nextDraft = buf.localDraft.copy(sources = nextSources)
            buf.copy(
                localDraft = nextDraft,
                dirty = nextDraft != buf.serverDraft,
                errorMessage = null,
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

    // ---- Draft Flush & Safe Leave ----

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
        )
    }

    private suspend fun flushDetachedSnapshot(snap: DetachedFlushSnapshot) = writeMutex.withLock {
        val generation = snap.restoreGeneration ?: ensureRestoreGeneration()
        if (snap.sessionId == null) {
            val opId = if (snap.pendingCreateSnapshot == snap.draft && !snap.pendingCreateOpId.isNullOrBlank()) {
                snap.pendingCreateOpId
            } else {
                newOperationId()
            }
            service.mutate(
                id = null,
                verb = "create",
                cmd = ForgeCommand(
                    operationId = opId,
                    restoreGeneration = generation,
                    method = snap.method,
                    draft = snap.draft,
                ),
            )
        } else {
            val opId = if (snap.pendingDraftSnapshot == snap.draft && !snap.pendingDraftOpId.isNullOrBlank()) {
                snap.pendingDraftOpId
            } else {
                newOperationId()
            }
            service.mutate(
                id = snap.sessionId,
                verb = "draft",
                cmd = ForgeCommand(
                    operationId = opId,
                    restoreGeneration = generation,
                    baseRevision = snap.baseRevision,
                    draft = snap.draft,
                ),
            )
        }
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
        val methods = dirtyFlushableMethods()
        if (methods.isEmpty()) return
        withContext(NonCancellable) {
            for (m in methods) {
                runCatching { flushDraft(m, forceCreate = false) }
            }
        }
    }

    fun flushBeforeLeave(onReady: () -> Unit) {
        val methods = dirtyFlushableMethods()
        if (methods.isEmpty()) {
            onReady()
            return
        }
        uiScope.launch {
            val job = flushScope.launch {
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
                rememberMethodSession(method, receipt.sessionId)
                val loaded = runCatching { service.get(receipt.sessionId) }.getOrNull()
                updateBuffer(method) { cur ->
                    val unchanged = cur.localDraft == snapshot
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
                        restoreGeneration = loaded?.restoreGeneration ?: generation,
                        serverDraft = loaded?.draft ?: snapshot,
                        localDraft = if (unchanged) (loaded?.draft ?: snapshot) else cur.localDraft,
                        dirty = !unchanged,
                        saving = false,
                        pendingCreateOpId = null,
                        pendingCreateSnapshot = null,
                        pendingDraftOpId = null,
                        pendingDraftSnapshot = null,
                    )
                }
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
            updateBuffer(method) { cur ->
                if (cur.sessionId != sid) return@updateBuffer cur
                val unchanged = cur.localDraft == snapshot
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
                    pendingDraftOpId = if (unchanged) null else cur.pendingDraftOpId,
                    pendingDraftSnapshot = if (unchanged) null else cur.pendingDraftSnapshot,
                )
            }
            if (_state.value.buffers[method]?.dirty == true) {
                scheduleDebouncedFlush(method)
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
                )
            }
            return FlushResult.GenerationStale
        }
        if (sessionId != null && code == "forge_revision_conflict") {
            debounceJobs.remove(method)?.cancel()
            val remote = runCatching { service.get(sessionId) }.getOrNull()
            if (remote != null) {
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
                        ),
                        pendingCreateOpId = null,
                        pendingCreateSnapshot = null,
                        pendingDraftOpId = null,
                        pendingDraftSnapshot = null,
                        errorMessage = null,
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
                updateBuffer(method) { it.copy(saving = true, errorMessage = null) }
                val rawDraft = _state.value.buffers[method]?.localDraft ?: conflict.localDraft
                val draftToSave = sanitizeDraftForSessionSteps(rawDraft, conflict.remoteSession.steps)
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
            updateBuffer(method) {
                it.copy(
                    conflict = null,
                    generationStale = false,
                    pendingCreateOpId = null,
                    pendingCreateSnapshot = null,
                    pendingDraftOpId = null,
                    pendingDraftSnapshot = null,
                    errorMessage = null,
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
                updateBuffer(method) { it.copy(saving = true, errorMessage = null) }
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
                    updateBuffer(method) { it.copy(saving = false, errorMessage = translateError(e)) }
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
            val sid = buf.sessionId
            if (sid == null) {
                updateBuffer(method) {
                    it.copy(
                        restoreGeneration = freshGen,
                        generationStale = false,
                        pendingCreateOpId = null,
                        pendingCreateSnapshot = null,
                        errorMessage = null,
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
                            )
                        }
                    } else {
                        applyLoadedSession(method, remote, overwriteLocal = true)
                        updateBuffer(method) { it.copy(generationStale = false, conflict = null, errorMessage = null) }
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
                            pendingCreateOpId = null,
                            pendingCreateSnapshot = null,
                            pendingDraftOpId = null,
                            pendingDraftSnapshot = null,
                            errorMessage = null,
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

    fun openPreviewForCurrentMethod() {
        val buf = _state.value.activeBuffer
        val cmd = defaultPreviewCommandForMethod(buf.method, buf.localDraft, buf.mergedSteps)
        executeCommand("preview", cmd)
    }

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
                val receipt = service.mutate(
                    id = sessionId,
                    verb = "discard",
                    cmd = ForgeCommand(
                        operationId = newOperationId(),
                        restoreGeneration = generation,
                        baseRevision = baseRevision,
                    ),
                )
                val affectedMethods = _state.value.buffers.values
                    .filter { it.sessionId == sessionId }
                    .map { it.method }
                for (m in affectedMethods) {
                    debounceJobs.remove(m)?.cancel()
                    if (_state.value.method == m) {
                        lastLoadedSessionByMethod.remove(m)
                        prefs.edit().remove(methodSessionPrefKey(m)).apply()
                        val fresh = ForgeMethodBuffer(
                            method = m,
                            sessionId = null,
                            restoreGeneration = _state.value.restoreGeneration,
                        )
                        _state.update { prev -> prev.copy(buffers = prev.buffers + (m to fresh), historySheetOpen = false) }
                        onSelectionChanged(m, null)
                    } else {
                        _state.update { prev -> prev.copy(buffers = prev.buffers - m) }
                        lastLoadedSessionByMethod.remove(m)
                        prefs.edit().remove(methodSessionPrefKey(m)).apply()
                    }
                }
                loadTrash()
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
                rememberMethodSession(m, restored.summary.id)
                _state.update { it.copy(method = m, historySheetOpen = false) }
                applyLoadedSession(m, restored, overwriteLocal = true)
                onSelectionChanged(m, restored.summary.id)
                loadTrash()
                onShowMessage(context.getString(R.string.forge_shell_restored_toast), false, null, null)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                onShowMessage(translateError(e), true, null, null)
            }
        }
    }

    fun confirmTransferPlacement(appendToExisting: Boolean) {
        val pending = _state.value.transferPlacement ?: return
        _state.update { it.copy(transferPlacement = null) }
        uiScope.launch {
            val targetId: String?
            val targetRevision: Long?
            if (appendToExisting) {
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
            } else {
                targetId = null
                targetRevision = null
            }
            executeCommand(
                verb = "transfer",
                rawCmd = pending.command.copy(targetId = targetId, targetRevision = targetRevision),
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

            // If caller supplied an updated draft alongside draft/materials/runs/preview, absorb it first.
            if (rawCmd.draft != null && verb != "stop" && verb != "retry") {
                updateBuffer(method) { buf ->
                    buf.copy(
                        localDraft = rawCmd.draft,
                        dirty = rawCmd.draft != buf.serverDraft,
                        errorMessage = null,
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
                    onShowMessage(context.getString(R.string.forge_shell_stop_requested), false, null, null)
                    refreshActiveSessionIncremental(method, sid, forceFull = true)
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
                    updateBuffer(method) { it.copy(errorMessage = context.getString(R.string.forge_shell_err_invalid_action)) }
                    return@launch
                }
                val runSteps = buf.mergedSteps.filter { it.runId == targetRunId }
                val latestByUnit = runSteps.groupBy { it.unitKey }.mapValues { (_, list) -> list.maxBy { it.attempt } }
                val targetSteps = if (rawCmd.stepIds.isNotEmpty()) {
                    val wanted = rawCmd.stepIds.toSet()
                    runSteps.filter { it.id in wanted && latestByUnit[it.unitKey]?.id == it.id }
                } else {
                    latestByUnit.values.filter { it.isRetryableStatus() }
                }
                val unconfirmed = targetSteps.filter { it.status == "unconfirmed" && it.id !in rawCmd.confirmedIds }
                if (!skipUnconfirmedGate && unconfirmed.isNotEmpty()) {
                    _state.update {
                        it.copy(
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
                    service.mutate(id = sid, verb = "retry", cmd = filled, runId = targetRunId)
                    onShowMessage(context.getString(R.string.forge_shell_retry_started), false, null, null)
                    refreshActiveSessionIncremental(method, sid, forceFull = true)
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
                                it.copy(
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

            // Plain draft save when no local edit/apply action is specified.
            if (verb == "draft" && rawCmd.action.isBlank()) {
                flushDraft(method, forceCreate = true)
                return@launch
            }

            _state.update { it.copy(commandBusy = true) }
            try {
                // All remaining verbs require flushing pending local draft first (and creating the session if unsaved).
                val flushResult = flushDraft(method, forceCreate = true)
                val ready = when (flushResult) {
                    is FlushResult.Ready -> flushResult
                    FlushResult.NoSession,
                    FlushResult.Conflict,
                    FlushResult.GenerationStale,
                    is FlushResult.Failed,
                    -> return@launch
                }

                val filled = rawCmd.copy(
                    operationId = rawCmd.operationId.ifBlank { newOperationId() },
                    restoreGeneration = ready.restoreGeneration,
                    baseRevision = ready.revision,
                    draft = if (verb == "materials") (rawCmd.draft ?: _state.value.buffers[method]?.localDraft) else null,
                )

                if (verb == "preview") {
                    runPreview(method, ready.sessionId, filled)
                    return@launch
                }

                if (verb == "transfer" && !skipTransferGate && filled.targetId.isNullOrBlank()) {
                    val existingBlend = _state.value.buffers["blend"]?.summary
                        ?: _state.value.summaries.firstOrNull { it.method == "blend" && it.deletedAt == null }
                    if (existingBlend != null) {
                        _state.update {
                            it.copy(
                                transferPlacement = ForgeTransferPlacementState(
                                    sourceMethod = method,
                                    sourceSessionId = ready.sessionId,
                                    command = filled,
                                    targetBlend = existingBlend,
                                ),
                            )
                        }
                        return@launch
                    }
                }

                val receipt = service.mutate(id = ready.sessionId, verb = verb, cmd = filled)
                handleMutationReceipt(method, ready.sessionId, verb, receipt)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                val sid = _state.value.buffers[method]?.sessionId
                if (sid != null) {
                    handleCommandError(method, sid, rawCmd, e)
                } else {
                    val msg = translateError(e)
                    updateBuffer(method) { it.copy(errorMessage = msg) }
                    onShowMessage(msg, true, null, null)
                }
            } finally {
                _state.update { it.copy(commandBusy = false) }
            }
        }
    }

    private suspend fun runPreview(method: String, sessionId: String, cmd: ForgeCommand) {
        _state.update {
            it.copy(
                previewDialog = ForgePreviewDialogState(
                    method = method,
                    sessionId = sessionId,
                    command = cmd,
                    preview = null,
                    loading = true,
                    error = null,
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
                    ),
                )
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            val msg = translateError(e)
            _state.update { prev ->
                val dialog = prev.previewDialog ?: return@update prev
                prev.copy(
                    previewDialog = dialog.copy(
                        loading = false,
                        error = msg,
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
                    _state.update { it.copy(method = targetMethod) }
                    applyLoadedSession(targetMethod, target, overwriteLocal = true)
                    onSelectionChanged(targetMethod, target.summary.id)
                } else {
                    refreshActiveSessionIncremental(method, sessionId, forceFull = true)
                }
            }
            "runs" -> {
                onShowMessage(context.getString(R.string.forge_shell_run_started), false, null, null)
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
        val code = (error as? ForgeFailure)?.code
        when (code) {
            DistillErrorCodes.RESTORE_GENERATION_CHANGED -> {
                debounceJobs.remove(method)?.cancel()
                updateBuffer(method) {
                    it.copy(generationStale = true, errorMessage = translateError(error))
                }
            }
            "forge_revision_conflict" -> {
                debounceJobs.remove(method)?.cancel()
                val buf = _state.value.buffers[method]
                val remote = runCatching { service.get(sessionId) }.getOrNull()
                if (buf != null && remote != null) {
                    updateBuffer(method) {
                        it.copy(
                            conflict = ForgeDraftConflict(
                                sessionId = sessionId,
                                baseRevision = buf.summary?.revision ?: 0L,
                                localDraft = buf.localDraft,
                                remoteSession = remote,
                                errorCode = code,
                                dialogOpen = true,
                            ),
                        )
                    }
                } else {
                    updateBuffer(method) { it.copy(errorMessage = translateError(error)) }
                }
            }
            "forge_preview_expired" -> {
                onShowMessage(translateError(error), true, null, null)
                runPreview(method, sessionId, cmd.copy(previewHash = null))
            }
            else -> {
                val msg = translateError(error)
                updateBuffer(method) { it.copy(errorMessage = msg) }
                onShowMessage(msg, true, null, null)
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
                    buf.restoreGeneration == null -> buf.copy(restoreGeneration = serverGen)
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

    private fun loadSessionIntoBuffer(method: String, sessionId: String, silentMissing: Boolean) {
        updateBuffer(method) { buf ->
            val switching = buf.sessionId != null && buf.sessionId != sessionId
            if (switching) {
                ForgeMethodBuffer(
                    method = method,
                    sessionId = sessionId,
                    restoreGeneration = _state.value.restoreGeneration,
                    loadingSession = true,
                )
            } else {
                buf.copy(
                    sessionId = sessionId,
                    loadingSession = true,
                    errorMessage = null,
                )
            }
        }
        uiScope.launch {
            try {
                val session = service.get(sessionId)
                rememberMethodSession(method, session.summary.id)
                applyLoadedSession(method, session, overwriteLocal = false)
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
                            errorMessage = if (silentMissing) null else translateError(e),
                        )
                    }
                    if (_state.value.method == method) {
                        onSelectionChanged(method, null)
                    }
                } else {
                    updateBuffer(method) {
                        it.copy(
                            loadingSession = false,
                            errorMessage = translateError(e),
                        )
                    }
                }
            }
        }
    }

    private suspend fun handleObservedSummaries(summaries: List<ForgeSummary>) {
        _state.update { it.copy(summaries = summaries) }
        val activeBuf = _state.value.activeBuffer
        val sid = activeBuf.sessionId ?: return
        if (activeBuf.generationStale) return
        val observed = summaries.firstOrNull { it.id == sid }
        if (observed == null) {
            // Session was deleted elsewhere; keep local draft if dirty or in conflict, else clear.
            if (!activeBuf.dirty && activeBuf.conflict == null && activeBuf.summary != null) {
                lastLoadedSessionByMethod.remove(activeBuf.method)
                prefs.edit().remove(methodSessionPrefKey(activeBuf.method)).apply()
                updateBuffer(activeBuf.method) {
                    ForgeMethodBuffer(
                        method = activeBuf.method,
                        restoreGeneration = _state.value.restoreGeneration,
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
            )
        }
    }

    private suspend fun refreshActiveSessionIncremental(
        method: String,
        sessionId: String,
        forceFull: Boolean = false,
    ) {
        val current = _state.value.buffers[method] ?: return
        if (current.sessionId != sessionId || current.generationStale) return
        try {
            if (forceFull || current.summary == null) {
                val full = service.get(sessionId)
                applyLoadedSession(method, full, overwriteLocal = false)
            } else {
                val maxSeq = current.steps.maxOfOrNull { it.seq } ?: 0L
                val delta = service.steps(sessionId, afterSeq = maxSeq)
                if (delta.isNotEmpty()) {
                    mergeStepSummaries(method, sessionId, delta)
                }
                val observed = _state.value.summaries.firstOrNull { it.id == sessionId }
                if (observed != null && (observed.revision != current.summary.revision || observed.activeRunId != current.summary.activeRunId)) {
                    val full = service.get(sessionId)
                    applyLoadedSession(method, full, overwriteLocal = false)
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            // Transient poll failure does not discard local draft or disrupt UI.
        }
    }

    private suspend fun applyLoadedSession(
        method: String,
        session: ForgeSession,
        overwriteLocal: Boolean,
    ) {
        var generationChanged = false
        updateBuffer(method) { prev ->
            val sameSession = prev.sessionId == session.summary.id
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
            val keepLocal = sameSession && (prev.dirty || prev.conflict != null || prev.generationStale) && !overwriteLocal
            val nextDraft = if (keepLocal) prev.localDraft else session.draft
            val mergedCache = if (sameSession) {
                prev.loadedSteps.filterKeys { id -> session.steps.any { it.id == id } }
            } else {
                emptyMap()
            }
            prev.copy(
                sessionId = session.summary.id,
                summary = session.summary,
                restoreGeneration = if (sameSession && prev.generationStale && !overwriteLocal) {
                    prev.restoreGeneration
                } else {
                    session.restoreGeneration
                },
                serverDraft = session.draft,
                localDraft = nextDraft,
                dirty = if (keepLocal) nextDraft != session.draft else false,
                loadingSession = false,
                steps = session.steps,
                loadedSteps = mergedCache,
                selectedStepId = prev.selectedStepId?.takeIf { id -> session.steps.any { it.id == id } },
                generationStale = if (overwriteLocal) false else prev.generationStale,
            )
        }
        if (generationChanged) {
            debounceJobs.remove(method)?.cancel()
            applyObservedGeneration(session.restoreGeneration)
            return
        }
        applyObservedGeneration(session.restoreGeneration)
        val toHydrate = selectStepIdsToHydrate(method, session.draft, session.steps, _state.value.buffers[method]?.selectedStepId)
        if (toHydrate.isNotEmpty()) {
            ensureStepsLoaded(method, session.summary.id, toHydrate)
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
            for (s in delta) byId[s.id] = s
            val merged = byId.values.toList()
            nextSteps = merged
            currentDraft = prev.localDraft
            selectedId = prev.selectedStepId
            val updatedSummary = prev.summary?.copy(
                seq = maxOf(prev.summary.seq, delta.maxOfOrNull { it.seq } ?: prev.summary.seq),
            )
            prev.copy(
                summary = updatedSummary,
                steps = merged,
            )
        }
        val toHydrate = (delta.map { it.id } + selectStepIdsToHydrate(method, currentDraft, nextSteps, selectedId)).distinct()
        if (toHydrate.isNotEmpty()) {
            ensureStepsLoaded(method, sessionId, toHydrate)
        }
    }

    private fun selectStepIdsToHydrate(
        method: String,
        draft: ForgeDraft,
        steps: List<ForgeStep>,
        selectedStepId: String?,
    ): List<String> {
        if (steps.isEmpty()) return emptyList()
        val wanted = LinkedHashSet<String>()
        draft.resultId?.let { wanted.add(it) }
        draft.analysisId?.let { wanted.add(it) }
        selectedStepId?.let { wanted.add(it) }
        for (choice in draft.choices) choice.stepId?.let { wanted.add(it) }
        for (src in draft.sources) src.stepId?.let { wanted.add(it) }

        val latestRunId = steps.lastOrNull()?.runId
        if (latestRunId != null) {
            for (step in steps) {
                if (step.runId == latestRunId) wanted.add(step.id)
            }
        }
        // Hydrate cross-round completed/partial steps across all methods so round/result selectors
        // and before/after trial comparisons remain populated even on long multi-round sessions.
        for (step in steps) {
            if ((step.status == "done" || step.status == "partial") && step.kind in WORKBENCH_HYDRATE_KINDS) {
                wanted.add(step.id)
            }
        }
        steps.takeLast(RECENT_STEPS_TO_HYDRATE).forEach { wanted.add(it.id) }
        val validIds = steps.mapTo(HashSet(steps.size)) { it.id }
        return wanted.filter { it in validIds }
    }

    private suspend fun ensureStepsLoaded(method: String, sessionId: String, stepIds: List<String>) {
        val buf = _state.value.buffers[method] ?: return
        if (buf.sessionId != sessionId) return
        val summaryById = buf.steps.associateBy { it.id }
        val needed = stepIds.filter { id ->
            val summary = summaryById[id] ?: return@filter false
            if (summary.status == "queued") return@filter false
            val cached = buf.loadedSteps[id]
            cached == null || cached.seq < summary.seq || cached.status != summary.status
        }
        if (needed.isEmpty()) return

        for (stepId in needed) {
            try {
                val full = service.step(sessionId, stepId, start = 0, end = STEP_TEXT_PAGE_SIZE)
                updateBuffer(method) { cur ->
                    if (cur.sessionId != sessionId) cur
                    else cur.copy(loadedSteps = cur.loadedSteps + (stepId to full))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                // Keep summary entry if individual detail fetch fails.
            }
        }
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
            // Only the delay is replaceable. A flush cancels any timer still registered here.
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
            )
            val next = transform(current)
            if (next === current) prev else prev.copy(buffers = prev.buffers + (method to next))
        }
    }

    private fun translateError(error: Throwable): String {
        val code = (error as? ForgeFailure)?.code
        return translateForgeError(context, code, error.message)
    }

    private fun newOperationId(): String = "op_${Uuid.random()}"

    private companion object {
        const val PREFS_NAME = "distill_ui_prefs"
        const val DRAFT_DEBOUNCE_EXISTING_MS = 700L
        const val DRAFT_DEBOUNCE_CREATE_MS = 1_200L
        const val ACTIVE_POLL_INTERVAL_MS = 1_500L
        const val LEAVE_FLUSH_TIMEOUT_MS = 2_000L
        const val STEP_TEXT_PAGE_SIZE = 65_536
        const val RECENT_STEPS_TO_HYDRATE = 12
        val WORKBENCH_HYDRATE_KINDS = setOf(
            "explore",
            "compose",
            "find_evidence",
            "analyze_blend",
            "extract_prose",
            "revise",
            "derive_task",
            "compare",
            "generate_tasks",
            "diagnose",
            "revise_and_retest",
            "edit",
            "apply",
            "write",
            "write_original",
            "rewrite",
        )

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
        )
    }
    DisposableEffect(controller) {
        controller.start()
        onDispose { controller.dispose() }
    }
    return controller
}

internal fun translateForgeError(context: Context, errorCode: String?, fallbackMessage: String? = null): String {
    val res = forgeErrorLabelResOrNull(errorCode)
    if (res != null) return context.getString(res)
    if (!errorCode.isNullOrBlank()) {
        val sharedRes = distillJobErrorLabelRes(errorCode)
        if (sharedRes != R.string.distill_job_error_generic) {
            return context.getString(sharedRes)
        }
    }
    return context.getString(
        R.string.forge_shell_err_generic,
        errorCode?.takeIf { it.isNotBlank() } ?: fallbackMessage?.take(60) ?: "unknown",
    )
}

@StringRes
internal fun forgeErrorLabelResOrNull(errorCode: String?): Int? = when (errorCode) {
    "forge_revision_conflict" -> R.string.forge_shell_err_revision_conflict
    DistillErrorCodes.RESTORE_GENERATION_CHANGED -> R.string.forge_shell_err_generation_mismatch
    DistillErrorCodes.OPERATION_CONFLICT -> R.string.forge_shell_err_operation_conflict
    "forge_session_busy" -> R.string.forge_shell_err_busy
    "forge_session_not_found",
    "forge_step_not_found",
    "forge_run_not_found",
    "forge_candidate_not_found",
    "forge_version_not_found",
    -> R.string.forge_shell_err_not_found
    DistillErrorCodes.STYLE_NOT_FOUND,
    DistillErrorCodes.SOURCE_UNAVAILABLE,
    DistillErrorCodes.JOB_NOT_FOUND,
    -> R.string.forge_shell_err_source_missing
    "forge_empty_draft",
    "forge_empty_input",
    "forge_empty_feedback",
    "forge_empty_selection",
    "forge_empty_style",
    "forge_empty_tasks",
    "forge_empty_edits",
    "forge_empty_name",
    "forge_empty_transfer",
    "forge_insufficient_sources",
    "forge_missing_prose",
    "forge_nothing_to_run",
    "forge_no_writes_to_diagnose",
    -> R.string.forge_shell_err_empty_input
    "forge_pending_decisions" -> R.string.forge_shell_err_unresolved_conflicts
    "forge_analysis_stale",
    "forge_analysis_not_ready",
    "forge_analysis_required",
    -> R.string.forge_shell_err_analysis_stale
    "forge_preview_expired" -> R.string.forge_shell_err_preview_stale
    DistillErrorCodes.UNCONFIRMED_RESULT -> R.string.forge_shell_err_unconfirmed_required
    DistillErrorCodes.OUTPUT_INCOMPLETE,
    DistillErrorCodes.EMPTY_OUTPUT,
    -> R.string.forge_shell_err_parse_failed
    "forge_invalid_action",
    "forge_invalid_method",
    "forge_invalid_verb",
    "forge_invalid_block",
    "forge_invalid_choice",
    "forge_duplicate_choice",
    "forge_invalid_cursor",
    "forge_incomplete_writes",
    "forge_invalid_item_id",
    "forge_invalid_mark",
    "forge_invalid_range",
    "forge_invalid_source",
    "forge_invalid_step_ids",
    "forge_invalid_target_method",
    "forge_invalid_transfer_step",
    "forge_invalid_task_id",
    "forge_invalid_tasks",
    "forge_missing_draft",
    "forge_missing_step",
    "forge_missing_run_id",
    "forge_step_has_no_original",
    "forge_step_has_no_style",
    "forge_step_not_ready",
    "forge_step_not_retryable",
    "forge_step_superseded",
    "forge_run_not_retryable",
    -> R.string.forge_shell_err_invalid_action
    else -> null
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

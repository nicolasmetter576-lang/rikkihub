package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillAdjustmentService
import me.rerere.rikkihub.data.distill.DistillAdjustmentWork
import me.rerere.rikkihub.data.distill.DistillBlockFormatOverride
import me.rerere.rikkihub.data.distill.DistillBlockPatch
import me.rerere.rikkihub.data.distill.DistillBlockPatchAction
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillFieldChange
import me.rerere.rikkihub.data.distill.DistillFurnace
import me.rerere.rikkihub.data.distill.DistillFurnaceAdd
import me.rerere.rikkihub.data.distill.DistillFurnaceEngine
import me.rerere.rikkihub.data.distill.DistillFurnaceFailure
import me.rerere.rikkihub.data.distill.DistillFurnaceInput
import me.rerere.rikkihub.data.distill.DistillFurnaceInputPart
import me.rerere.rikkihub.data.distill.DistillFurnaceItem
import me.rerere.rikkihub.data.distill.DistillFurnaceItemKind
import me.rerere.rikkihub.data.distill.DistillFurnaceLock
import me.rerere.rikkihub.data.distill.DistillFurnaceMethod
import me.rerere.rikkihub.data.distill.DistillFurnaceNotice
import me.rerere.rikkihub.data.distill.DistillFurnaceOutputLock
import me.rerere.rikkihub.data.distill.DistillFurnacePreview
import me.rerere.rikkihub.data.distill.DistillFurnaceRecipe
import me.rerere.rikkihub.data.distill.DistillFurnaceRetry
import me.rerere.rikkihub.data.distill.DistillFurnaceRun
import me.rerere.rikkihub.data.distill.DistillFurnaceService
import me.rerere.rikkihub.data.distill.DistillFurnaceStart
import me.rerere.rikkihub.data.distill.DistillFurnaceTarget
import me.rerere.rikkihub.data.distill.DistillFurnaceWeightMode
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillRecipeDetail
import me.rerere.rikkihub.data.distill.DistillRecipeSave
import me.rerere.rikkihub.data.distill.DistillRecipeSummary
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleUpdateRequest
import me.rerere.rikkihub.data.distill.DistillStyleUpdateResult
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

internal enum class DistillFurnaceTab(val key: String) {
    INPUT("input"),
    RUNS("runs"),
    ;

    companion object {
        fun fromKey(raw: String?): DistillFurnaceTab =
            entries.firstOrNull { it.key == raw } ?: INPUT
    }
}

internal data class FurnaceAddedNotice(
    val furnaceId: String,
    val itemIds: List<String>,
    val count: Int,
    val nonce: Long = System.nanoTime(),
)

internal sealed interface DistillFurnaceEvent {
    data class Message(
        val text: String,
        val isError: Boolean = false,
        val actionLabel: String? = null,
        val onAction: (() -> Unit)? = null,
    ) : DistillFurnaceEvent

    data class OpenMerge(val styleId: String) : DistillFurnaceEvent
    data class OpenFiledStyle(val styleId: String) : DistillFurnaceEvent
}

internal data class DistillFurnaceUiState(
    val isOpen: Boolean = false,
    val tab: DistillFurnaceTab = DistillFurnaceTab.INPUT,
    val furnace: DistillFurnace? = null,
    val effectiveRecipe: DistillFurnaceRecipe = DistillFurnaceRecipe(),
    val preview: DistillFurnacePreview = buildLocalPreview("", 0L, DistillFurnaceRecipe(), null),
    val selectedRunId: String? = null,
    val activeRun: DistillFurnaceRun? = null,
    val activeRunStyle: DistillStyleDetail? = null,
    val activeRunCandidates: List<DistillCandidate> = emptyList(),
    val activeRunAdjustmentWorks: List<DistillAdjustmentWork> = emptyList(),
    val recipes: List<DistillRecipeSummary> = emptyList(),
    val recentFurnaces: List<DistillRecipeSummary> = emptyList(),
    val historyLoadError: Boolean = false,
    val lockedRunOutputs: Map<String, Map<String, String>> = emptyMap(),
    val loadNotices: List<DistillFurnaceNotice> = emptyList(),
    val addedNotice: FurnaceAddedNotice? = null,
    val hasUnsavedEdits: Boolean = false,
    val saveError: Boolean = false,
    val busy: Boolean = false,
    val expandedItemId: String? = null,
    val inputScrollIndex: Int = 0,
    val inputScrollOffset: Int = 0,
    val runScrollIndex: Int = 0,
    val runScrollOffset: Int = 0,
) {
    val itemCount: Int get() = effectiveRecipe.items.size
    val activeRunRunning: Boolean get() = activeRun?.summary?.status?.isActive == true
    val anyRunActive: Boolean get() = furnace?.runs?.any { it.status.isActive } == true
}

private data class PendingRecipeEdit(
    val seq: Long,
    val coalesceKey: String?,
    val apply: (DistillFurnaceRecipe) -> DistillFurnaceRecipe,
)

@OptIn(ExperimentalCoroutinesApi::class)
internal class DistillFurnaceVM(
    private val savedStateHandle: SavedStateHandle,
    private val context: Context,
    private val furnaceService: DistillFurnaceService,
    private val repository: DistillRepository,
    private val adjustmentService: DistillAdjustmentService,
    private val appScope: AppScope,
) : ViewModel() {

    private val furnaceIdFlow = MutableStateFlow(savedStateHandle.get<String>(KEY_FURNACE_ID))
    private val selectedRunIdFlow = MutableStateFlow(savedStateHandle.get<String>(KEY_SELECTED_RUN_ID))

    private val _uiState = MutableStateFlow(
        DistillFurnaceUiState(
            isOpen = savedStateHandle.get<Boolean>(KEY_OPEN) ?: false,
            tab = DistillFurnaceTab.fromKey(savedStateHandle.get<String>(KEY_TAB)),
            selectedRunId = savedStateHandle.get<String>(KEY_SELECTED_RUN_ID),
            inputScrollIndex = savedStateHandle.get<Int>(KEY_INPUT_SCROLL_INDEX) ?: 0,
            inputScrollOffset = savedStateHandle.get<Int>(KEY_INPUT_SCROLL_OFFSET) ?: 0,
            runScrollIndex = savedStateHandle.get<Int>(KEY_RUN_SCROLL_INDEX) ?: 0,
            runScrollOffset = savedStateHandle.get<Int>(KEY_RUN_SCROLL_OFFSET) ?: 0,
        ),
    )
    val uiState: StateFlow<DistillFurnaceUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<DistillFurnaceEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<DistillFurnaceEvent> = _events.asSharedFlow()

    private val pendingLock = Any()
    private val pendingEdits = ArrayList<PendingRecipeEdit>()
    private val nextEditSeq = AtomicLong(0L)
    private val saveMutex = Mutex()
    private var serverFurnace: DistillFurnace? = null
    private var lastServerPreview: DistillFurnacePreview? = null
    private var lastServerPreviewModelInput: DistillModelSelection? = null
    private var debouncedSaveJob: Job? = null
    private var previewRefreshJob: Job? = null
    private var addedNoticeAutoDismissJob: Job? = null

    init {
        observeActiveFurnace()
        observeSelectedRun()
        observeActiveRunStyleAndWork()
        observeRecipeList()
    }

    override fun onCleared() {
        flushInBackground()
        super.onCleared()
    }

    // ---- Reactive Observations ----

    private fun observeActiveFurnace() {
        viewModelScope.launch {
            furnaceIdFlow
                .flatMapLatest { id ->
                    if (id.isNullOrBlank()) furnaceService.observeCurrentFurnace()
                    else furnaceService.observeFurnace(id)
                }
                .collect { observed ->
                    if (observed == null && !furnaceIdFlow.value.isNullOrBlank()) {
                        // Selected furnace was deleted; fall back to current furnace.
                        setTrackedFurnaceId(null)
                        return@collect
                    }
                    val prevId = serverFurnace?.id
                    val prevRev = serverFurnace?.revision
                    serverFurnace = observed
                    if (observed != null && prevId != observed.id) {
                        savedStateHandle[KEY_FURNACE_ID] = observed.id
                    }
                    // Pick a valid run if current selection is absent or belongs to another furnace.
                    val runs = observed?.runs.orEmpty()
                    val currentRunId = selectedRunIdFlow.value
                    val nextRunId = when {
                        runs.isEmpty() -> null
                        currentRunId != null && runs.any { it.runId == currentRunId } -> currentRunId
                        else -> runs.first().runId
                    }
                    if (nextRunId != currentRunId) {
                        selectedRunIdFlow.value = nextRunId
                        savedStateHandle[KEY_SELECTED_RUN_ID] = nextRunId
                    }
                    recomputeStateFromServer(observed, nextRunId)
                    if (observed != null && (observed.id != prevId || observed.revision != prevRev)) {
                        requestServerPreview(observed.id)
                    }
                }
        }
    }

    private fun observeSelectedRun() {
        viewModelScope.launch {
            selectedRunIdFlow
                .flatMapLatest { runId ->
                    if (runId.isNullOrBlank()) flowOf(null)
                    else furnaceService.observeRun(runId)
                }
                .collect { run ->
                    _uiState.update { it.copy(activeRun = run) }
                }
        }
    }

    private fun observeActiveRunStyleAndWork() {
        val styleIdFlow = _uiState
            .map { state ->
                val run = state.activeRun
                if (run != null && !run.summary.styleDeleted) run.summary.styleId else null
            }
            .distinctUntilChanged()

        viewModelScope.launch {
            styleIdFlow
                .flatMapLatest { styleId ->
                    if (styleId == null) flowOf(null)
                    else repository.observeStyleDetail(styleId, includeSourceText = false).onStart { emit(null) }
                }
                .collect { detail ->
                    _uiState.update { it.copy(activeRunStyle = detail) }
                }
        }
        viewModelScope.launch {
            styleIdFlow
                .flatMapLatest { styleId ->
                    if (styleId == null) flowOf(emptyList())
                    else repository.observeCandidates(styleId).onStart { emit(emptyList()) }
                }
                .collect { cands ->
                    _uiState.update { it.copy(activeRunCandidates = cands) }
                }
        }
        viewModelScope.launch {
            styleIdFlow
                .flatMapLatest { styleId ->
                    if (styleId == null) flowOf(emptyList())
                    else adjustmentService.observeWorks(styleId).onStart { emit(emptyList()) }
                }
                .collect { works ->
                    _uiState.update { it.copy(activeRunAdjustmentWorks = works) }
                }
        }
    }

    private fun observeRecipeList() {
        viewModelScope.launch {
            furnaceService.observeRecipes().collect { list ->
                _uiState.update { it.copy(recipes = list) }
            }
        }
    }

    private fun recomputeStateFromServer(
        furnace: DistillFurnace?,
        selectedRunId: String? = selectedRunIdFlow.value,
    ) {
        val baseRecipe = furnace?.recipe ?: DistillFurnaceRecipe()
        val (effective, hasPending) = synchronized(pendingLock) {
            val applied = pendingEdits.fold(baseRecipe) { acc, edit -> edit.apply(acc) }
            applied to pendingEdits.isNotEmpty()
        }
        val preview = buildLocalPreview(
            furnaceId = furnace?.id.orEmpty(),
            revision = furnace?.revision ?: 0L,
            recipe = effective,
            serverPreview = lastServerPreview?.takeIf {
                it.furnaceId == furnace?.id && lastServerPreviewModelInput == effective.model
            },
        )
        val validLockIds = effective.outputLocks.mapTo(HashSet()) { it.id }
        _uiState.update { prev ->
            val prunedLocks = if (prev.lockedRunOutputs.isEmpty()) {
                prev.lockedRunOutputs
            } else {
                prev.lockedRunOutputs.mapValues { (_, entries) ->
                    entries.filterValues { it in validLockIds }
                }.filterValues { it.isNotEmpty() }
            }
            prev.copy(
                furnace = furnace,
                effectiveRecipe = effective,
                preview = preview,
                selectedRunId = selectedRunId,
                hasUnsavedEdits = hasPending,
                lockedRunOutputs = prunedLocks,
            )
        }
    }

    private fun requestServerPreview(furnaceId: String) {
        previewRefreshJob?.cancel()
        previewRefreshJob = viewModelScope.launch {
            val modelAtRequest = serverFurnace?.takeIf { it.id == furnaceId }?.recipe?.model
            val preview = runCatching { furnaceService.preview(furnaceId) }.getOrNull() ?: return@launch
            lastServerPreview = preview
            lastServerPreviewModelInput = modelAtRequest
            if (serverFurnace?.id == furnaceId) {
                recomputeStateFromServer(serverFurnace)
            }
        }
    }

    // ---- Navigation & Persistent UI State ----

    fun openFurnace(tab: DistillFurnaceTab? = null) {
        savedStateHandle[KEY_OPEN] = true
        val targetTab = tab ?: _uiState.value.tab
        savedStateHandle[KEY_TAB] = targetTab.key
        dismissAddedNotice()
        _uiState.update { it.copy(isOpen = true, tab = targetTab) }
        serverFurnace?.id?.let(::requestServerPreview)
    }

    fun closeFurnace() {
        flushInBackground()
        savedStateHandle[KEY_OPEN] = false
        _uiState.update { it.copy(isOpen = false) }
    }

    fun selectTab(tab: DistillFurnaceTab) {
        savedStateHandle[KEY_TAB] = tab.key
        _uiState.update { it.copy(tab = tab) }
    }

    fun selectRun(runId: String) {
        selectedRunIdFlow.value = runId
        savedStateHandle[KEY_SELECTED_RUN_ID] = runId
        _uiState.update { it.copy(selectedRunId = runId) }
    }

    fun setExpandedItem(itemId: String?) {
        _uiState.update { it.copy(expandedItemId = itemId) }
    }

    fun updateInputScroll(index: Int, offset: Int) {
        savedStateHandle[KEY_INPUT_SCROLL_INDEX] = index
        savedStateHandle[KEY_INPUT_SCROLL_OFFSET] = offset
        _uiState.update { prev ->
            if (prev.inputScrollIndex == index && prev.inputScrollOffset == offset) prev
            else prev.copy(inputScrollIndex = index, inputScrollOffset = offset)
        }
    }

    fun updateRunScroll(index: Int, offset: Int) {
        savedStateHandle[KEY_RUN_SCROLL_INDEX] = index
        savedStateHandle[KEY_RUN_SCROLL_OFFSET] = offset
        _uiState.update { prev ->
            if (prev.runScrollIndex == index && prev.runScrollOffset == offset) prev
            else prev.copy(runScrollIndex = index, runScrollOffset = offset)
        }
    }

    fun dismissLoadNotices() {
        _uiState.update { it.copy(loadNotices = emptyList()) }
    }

    fun dismissAddedNotice() {
        addedNoticeAutoDismissJob?.cancel()
        _uiState.update { it.copy(addedNotice = null) }
    }

    fun refreshRecentFurnaces() {
        viewModelScope.launch {
            runCatching { furnaceService.listFurnaces() }
                .onSuccess { list ->
                    _uiState.update { it.copy(recentFurnaces = list, historyLoadError = false) }
                }
                .onFailure {
                    _uiState.update { it.copy(historyLoadError = true) }
                }
        }
    }

    fun createNewEmptyFurnace(onCreated: () -> Unit = {}) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                if (!flushPendingEdits()) return@launch
                val created = furnaceService.createEmptyFurnace()
                synchronized(pendingLock) { pendingEdits.clear() }
                lastServerPreview = null
                serverFurnace = created
                setTrackedFurnaceId(created.id)
                selectedRunIdFlow.value = null
                savedStateHandle[KEY_SELECTED_RUN_ID] = null
                savedStateHandle[KEY_TAB] = DistillFurnaceTab.INPUT.key
                _uiState.update {
                    it.copy(
                        tab = DistillFurnaceTab.INPUT,
                        loadNotices = emptyList(),
                        expandedItemId = null,
                        lockedRunOutputs = emptyMap(),
                    )
                }
                recomputeStateFromServer(created, null)
                requestServerPreview(created.id)
                onCreated()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun switchFurnace(furnaceId: String) {
        viewModelScope.launch {
            // 没存上就先留在这一炉，免得改动跟着丢掉。
            if (!flushPendingEdits()) return@launch
            lastServerPreview = null
            setTrackedFurnaceId(furnaceId)
            _uiState.update { it.copy(loadNotices = emptyList(), expandedItemId = null, tab = DistillFurnaceTab.INPUT) }
            savedStateHandle[KEY_TAB] = DistillFurnaceTab.INPUT.key
        }
    }

    private fun setTrackedFurnaceId(id: String?) {
        savedStateHandle[KEY_FURNACE_ID] = id
        furnaceIdFlow.value = id
    }

    // ---- Add / Remove Materials ----

    fun addInputs(
        inputs: List<DistillFurnaceInput>,
        showFloatingNotice: Boolean = true,
        onAdded: (() -> Unit)? = null,
    ) {
        if (inputs.isEmpty()) return
        viewModelScope.launch {
            try {
                flushPendingEdits()
                val targetFurnaceId = serverFurnace?.id
                val added = furnaceService.addItems(
                    DistillFurnaceAdd(
                        operationId = Uuid.random().toString(),
                        furnaceId = targetFurnaceId,
                        inputs = inputs,
                    ),
                )
                serverFurnace = added.furnace
                if (furnaceIdFlow.value != added.furnace.id) {
                    setTrackedFurnaceId(added.furnace.id)
                }
                recomputeStateFromServer(added.furnace)
                // Flush any edits made while the furnace was still empty before first add.
                if (hasPendingEdits()) {
                    flushPendingEdits()
                }
                requestServerPreview(added.furnace.id)
                onAdded?.invoke()
                if (showFloatingNotice) {
                    showAddedNotice(added.furnace.id, added.itemIds)
                } else {
                    val msg = if (added.itemIds.size <= 1) {
                        context.getString(R.string.distill_furnace_added_one_toast)
                    } else {
                        context.getString(R.string.distill_furnace_added_toast, added.itemIds.size)
                    }
                    emitMessage(msg)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    fun undoAdd(furnaceId: String, itemIds: List<String>) {
        dismissAddedNotice()
        if (itemIds.isEmpty()) return
        viewModelScope.launch {
            try {
                flushPendingEdits()
                val updated = furnaceService.removeItems(furnaceId, itemIds)
                serverFurnace = updated
                recomputeStateFromServer(updated)
                requestServerPreview(updated.id)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    fun removeItem(itemId: String) {
        val current = _uiState.value.effectiveRecipe.items.firstOrNull { it.id == itemId } ?: return
        val label = current.title.ifBlank { context.getString(R.string.distill_untitled) }
        val furnaceId = serverFurnace?.id ?: return
        val removedSnapshot = current
        viewModelScope.launch {
            try {
                flushPendingEdits()
                val updated = furnaceService.removeItems(furnaceId, listOf(itemId))
                serverFurnace = updated
                recomputeStateFromServer(updated)
                requestServerPreview(updated.id)
                emitMessage(
                    text = context.getString(R.string.distill_furnace_item_removed_toast, label),
                    actionLabel = context.getString(R.string.distill_undo),
                    onAction = {
                        enqueueRecipeEdit(coalesceKey = null, debounceMs = 0L) { recipe ->
                            if (recipe.items.any { it.id == removedSnapshot.id }) recipe
                            else recipe.copy(items = recipe.items + removedSnapshot)
                        }
                    },
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    fun removeItemFromTarget(itemId: String, targetId: String) {
        val currentRecipe = _uiState.value.effectiveRecipe
        val current = currentRecipe.items.firstOrNull { it.id == itemId } ?: return
        val remainingParts = current.parts.filterNot { it.targetId == targetId }
        if (remainingParts.isEmpty()) {
            removeItem(itemId)
            return
        }
        val itemLabel = resolveFurnaceItemTitle(current, context)
        val targetLabel = currentRecipe.targets.firstOrNull { it.id == targetId }
            ?.let { resolveFurnaceTargetLabel(it, context) }
            ?: context.getString(R.string.distill_furnace_unassigned)
        val removedSnapshot = current
        enqueueRecipeEdit(coalesceKey = null, debounceMs = 0L) { recipe ->
            recipe.copy(
                items = recipe.items.map { item ->
                    if (item.id != itemId) item
                    else item.copy(
                        parts = item.parts.filterNot { it.targetId == targetId },
                        blockWeights = item.blockWeights - targetId,
                    )
                },
            )
        }
        emitMessage(
            text = context.getString(R.string.distill_furnace_block_removed_toast, targetLabel, itemLabel),
            actionLabel = context.getString(R.string.distill_undo),
            onAction = {
                enqueueRecipeEdit(coalesceKey = null, debounceMs = 0L) { recipe ->
                    if (recipe.items.any { it.id == removedSnapshot.id }) {
                        recipe.copy(items = recipe.items.map { if (it.id == removedSnapshot.id) removedSnapshot else it })
                    } else {
                        recipe.copy(items = recipe.items + removedSnapshot)
                    }
                }
            },
        )
    }

    fun replaceItemWithParts(itemId: String, title: String, parts: List<DistillFurnaceInputPart>) {
        if (parts.isEmpty()) return
        val furnaceId = serverFurnace?.id ?: return
        viewModelScope.launch {
            try {
                flushPendingEdits()
                // 先放入新的再移除旧的，中途失败也不会丢材料。
                furnaceService.addItems(
                    DistillFurnaceAdd(
                        operationId = Uuid.random().toString(),
                        furnaceId = furnaceId,
                        inputs = listOf(
                            DistillFurnaceInput(
                                kind = DistillFurnaceItemKind.TEXT,
                                title = title,
                                parts = parts,
                            ),
                        ),
                    ),
                )
                val updated = furnaceService.removeItems(furnaceId, listOf(itemId))
                serverFurnace = updated
                recomputeStateFromServer(updated)
                requestServerPreview(updated.id)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    private fun showAddedNotice(furnaceId: String, itemIds: List<String>) {
        val notice = FurnaceAddedNotice(
            furnaceId = furnaceId,
            itemIds = itemIds,
            count = itemIds.size.coerceAtLeast(1),
        )
        _uiState.update { it.copy(addedNotice = notice) }
        addedNoticeAutoDismissJob?.cancel()
        addedNoticeAutoDismissJob = viewModelScope.launch {
            delay(ADDED_NOTICE_DURATION_MS)
            _uiState.update { prev ->
                if (prev.addedNotice?.nonce == notice.nonce) prev.copy(addedNotice = null) else prev
            }
        }
    }

    // ---- Optimistic Local Edits with Coalescing & Revision Conflict Replay ----

    fun setWeightMode(mode: DistillFurnaceWeightMode) {
        enqueueRecipeEdit(coalesceKey = "weightMode", debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(weightMode = mode)
        }
    }

    fun setMethod(method: DistillFurnaceMethod) {
        enqueueRecipeEdit(coalesceKey = "method", debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(method = method)
        }
    }

    fun setOverallWeight(itemId: String, weight: Int) {
        val clamped = weight.coerceIn(DistillFurnaceEngine.MIN_WEIGHT, DistillFurnaceEngine.MAX_WEIGHT)
        enqueueRecipeEdit(coalesceKey = "weight:overall:$itemId", debounceMs = CONTINUOUS_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                items = recipe.items.map { item ->
                    if (item.id == itemId) item.copy(overallWeight = clamped) else item
                },
            )
        }
    }

    fun setBlockWeight(itemId: String, targetKey: String, weight: Int) {
        val clamped = weight.coerceIn(DistillFurnaceEngine.MIN_WEIGHT, DistillFurnaceEngine.MAX_WEIGHT)
        enqueueRecipeEdit(coalesceKey = "weight:block:$itemId:$targetKey", debounceMs = CONTINUOUS_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                items = recipe.items.map { item ->
                    if (item.id == itemId) {
                        item.copy(blockWeights = item.blockWeights + (targetKey to clamped))
                    } else item
                },
            )
        }
    }

    fun setItemRequirement(itemId: String, requirement: String) {
        enqueueRecipeEdit(coalesceKey = "itemReq:$itemId", debounceMs = CONTINUOUS_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                items = recipe.items.map { item ->
                    if (item.id == itemId) item.copy(requirement = requirement) else item
                },
            )
        }
    }

    fun setPartTarget(itemId: String, partId: String, targetId: String?) {
        enqueueRecipeEdit(coalesceKey = "partTarget:$itemId:$partId", debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                items = recipe.items.map { item ->
                    if (item.id != itemId) item
                    else item.copy(
                        parts = item.parts.map { part ->
                            if (part.id == partId) part.copy(targetId = targetId) else part
                        },
                    )
                },
            )
        }
    }

    fun setPartLockWhole(itemId: String, partId: String, locked: Boolean) {
        enqueueRecipeEdit(coalesceKey = "partLockWhole:$itemId:$partId", debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                items = recipe.items.map { item ->
                    if (item.id != itemId) item
                    else item.copy(
                        parts = item.parts.map { part ->
                            if (part.id != partId) part
                            else {
                                val useRange = item.kind == DistillFurnaceItemKind.EXCERPT ||
                                    part.targetId == null
                                if (useRange) {
                                    part.copy(
                                        lockWhole = false,
                                        locks = if (locked && part.text.isNotEmpty()) {
                                            listOf(DistillFurnaceLock(start = 0, end = part.text.length, text = part.text))
                                        } else emptyList(),
                                    )
                                } else {
                                    part.copy(lockWhole = locked)
                                }
                            }
                        },
                    )
                },
            )
        }
    }

    fun addPartLock(itemId: String, partId: String, start: Int, end: Int) {
        if (start >= end) return
        enqueueRecipeEdit(coalesceKey = null, debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                items = recipe.items.map { item ->
                    if (item.id != itemId) item
                    else item.copy(
                        parts = item.parts.map { part ->
                            if (part.id != partId) part
                            else {
                                val s = start.coerceIn(0, part.text.length)
                                val e = end.coerceIn(s, part.text.length)
                                if (s >= e) part
                                else part.copy(
                                    locks = part.locks + DistillFurnaceLock(
                                        start = s,
                                        end = e,
                                        text = part.text.substring(s, e),
                                    ),
                                )
                            }
                        },
                    )
                },
            )
        }
    }

    fun removePartLock(itemId: String, partId: String, lockId: String) {
        enqueueRecipeEdit(coalesceKey = null, debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                items = recipe.items.map { item ->
                    if (item.id != itemId) item
                    else item.copy(
                        parts = item.parts.map { part ->
                            if (part.id == partId) part.copy(locks = part.locks.filterNot { it.id == lockId })
                            else part
                        },
                    )
                },
            )
        }
    }

    fun updateCustomPartText(itemId: String, partId: String, newText: String) {
        enqueueRecipeEdit(coalesceKey = "partText:$itemId:$partId", debounceMs = CONTINUOUS_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                items = recipe.items.map { item ->
                    if (item.id != itemId) item
                    else item.copy(
                        parts = item.parts.map { part ->
                            if (part.id != partId) part
                            else {
                                val validLocks = part.locks.filter {
                                    it.start in 0 until it.end &&
                                        it.end <= newText.length &&
                                        newText.substring(it.start, it.end) == it.text
                                }
                                part.copy(text = newText, locks = validLocks)
                            }
                        },
                    )
                },
            )
        }
    }

    fun setRequirement(requirement: String) {
        enqueueRecipeEdit(coalesceKey = "requirement", debounceMs = CONTINUOUS_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(requirement = requirement)
        }
    }

    fun setOutputFormat(format: DistillOutputFormat) {
        enqueueRecipeEdit(coalesceKey = "outputFormat", debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(outputFormat = format)
        }
    }

    fun setModel(model: DistillModelSelection?) {
        enqueueRecipeEdit(coalesceKey = "model", debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(model = model)
        }
    }

    fun setTargetEnabled(targetId: String, enabled: Boolean?) {
        enqueueRecipeEdit(coalesceKey = "targetEnabled:$targetId", debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                targets = recipe.targets.map { t ->
                    if (t.id == targetId) t.copy(enabled = enabled) else t
                },
            )
        }
    }

    fun resetTargetsEnabledAuto() {
        enqueueRecipeEdit(coalesceKey = "targetsResetAuto", debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(targets = recipe.targets.map { it.copy(enabled = null) })
        }
    }

    fun setTargetFormatOverride(targetId: String, override: DistillBlockFormatOverride?) {
        enqueueRecipeEdit(coalesceKey = "targetFormat:$targetId", debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                targets = recipe.targets.map { t ->
                    if (t.id == targetId) t.copy(formatOverride = override) else t
                },
            )
        }
    }

    fun addCustomTarget(title: String) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return
        enqueueRecipeEdit(coalesceKey = null, debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            val target = DistillFurnaceTarget(title = trimmed, enabled = true)
            recipe.copy(targets = recipe.targets + target)
        }
    }

    fun setTargetLockConflictChoice(targetId: String, keepLockId: String?, keepAll: Boolean) {
        enqueueRecipeEdit(coalesceKey = "targetConflict:$targetId", debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(
                targets = recipe.targets.map { t ->
                    if (t.id == targetId) t.copy(keepLockId = if (keepAll) null else keepLockId, keepAllLocks = keepAll)
                    else t
                },
            )
        }
    }

    fun removeOutputLock(lockId: String) {
        enqueueRecipeEdit(coalesceKey = null, debounceMs = DISCRETE_SAVE_DEBOUNCE_MS) { recipe ->
            recipe.copy(outputLocks = recipe.outputLocks.filterNot { it.id == lockId })
        }
    }

    fun setItemFollow(itemId: String, follow: Boolean) {
        viewModelScope.launch {
            try {
                flushPendingEdits()
                val current = serverFurnace ?: return@launch
                val updated = furnaceService.setFollow(current.id, current.revision, itemId, follow)
                serverFurnace = updated
                recomputeStateFromServer(updated)
                requestServerPreview(updated.id)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    fun setTemplate(templateId: String) {
        viewModelScope.launch {
            try {
                flushPendingEdits()
                val current = serverFurnace ?: return@launch
                val updated = furnaceService.setTemplate(current.id, current.revision, templateId)
                serverFurnace = updated
                recomputeStateFromServer(updated)
                requestServerPreview(updated.id)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    fun retryPendingSave() {
        viewModelScope.launch {
            flushPendingEdits()
        }
    }

    fun flushInBackground() {
        if (!hasPendingEdits()) return
        appScope.launch {
            withContext(NonCancellable) {
                flushPendingEdits()
            }
        }
    }

    private fun hasPendingEdits(): Boolean = synchronized(pendingLock) { pendingEdits.isNotEmpty() }

    private fun enqueueRecipeEdit(
        coalesceKey: String?,
        debounceMs: Long,
        apply: (DistillFurnaceRecipe) -> DistillFurnaceRecipe,
    ) {
        synchronized(pendingLock) {
            val seq = nextEditSeq.incrementAndGet()
            if (coalesceKey != null) {
                pendingEdits.removeAll { it.coalesceKey == coalesceKey }
            }
            pendingEdits.add(PendingRecipeEdit(seq = seq, coalesceKey = coalesceKey, apply = apply))
        }
        recomputeStateFromServer(serverFurnace)
        debouncedSaveJob?.cancel()
        debouncedSaveJob = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            flushPendingEdits()
        }
    }

    /**
     * Drains queued local edits serially under [saveMutex].
     * On `furnace_revision_conflict`, reloads the latest furnace from Room and replays every
     * remaining local edit cleanly on top so user input is never lost.
     */
    suspend fun flushPendingEdits(): Boolean = saveMutex.withLock {
        var conflictAttempts = 0
        var succeeded = true
        while (true) {
            val batch = synchronized(pendingLock) {
                if (pendingEdits.isEmpty()) null else pendingEdits.toList()
            } ?: break
            val base = serverFurnace ?: break
            val maxSeq = batch.last().seq
            val merged = DistillFurnaceEngine.normalize(
                batch.fold(base.recipe) { acc, edit -> edit.apply(acc) },
            )
            try {
                val saved = furnaceService.saveFurnace(base.id, base.revision, merged)
                serverFurnace = saved
                synchronized(pendingLock) {
                    pendingEdits.removeAll { it.seq <= maxSeq }
                }
                _uiState.update { it.copy(saveError = false) }
                recomputeStateFromServer(saved)
                requestServerPreview(saved.id)
                conflictAttempts = 0
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: DistillFurnaceFailure) {
                if (failure.code == "furnace_revision_conflict" && conflictAttempts < MAX_CONFLICT_RETRIES) {
                    conflictAttempts++
                    val latest = runCatching { furnaceService.getFurnace(base.id) }.getOrNull()
                    if (latest != null) {
                        serverFurnace = latest
                        recomputeStateFromServer(latest)
                        continue
                    }
                }
                _uiState.update { it.copy(saveError = true) }
                emitMessage(furnaceErrorMessage(context, failure), isError = true)
                succeeded = false
                break
            } catch (e: Exception) {
                _uiState.update { it.copy(saveError = true) }
                emitMessage(furnaceErrorMessage(context, e), isError = true)
                succeeded = false
                break
            }
        }
        succeeded
    }

    // ---- Start / Stop / Retry / Conflict / Apply ----

    fun startBlend(
        fromRunId: String? = null,
        outputLocks: List<DistillFurnaceOutputLock> = emptyList(),
    ) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                if (!flushPendingEdits()) return@launch
                val current = serverFurnace ?: run {
                    emitMessage(context.getString(R.string.distill_furnace_block_empty), isError = true)
                    return@launch
                }
                val run = furnaceService.start(
                    DistillFurnaceStart(
                        operationId = Uuid.random().toString(),
                        furnaceId = current.id,
                        baseRevision = current.revision,
                        fromRunId = fromRunId,
                        outputLocks = outputLocks.distinctBy { it.targetId },
                    ),
                )
                selectRun(run.summary.runId)
                selectTab(DistillFurnaceTab.RUNS)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun stopRun(runId: String) {
        viewModelScope.launch {
            try {
                furnaceService.stop(runId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    fun retryRun(
        runId: String,
        groupIds: List<String>? = null,
        confirmResend: Boolean = false,
        streamOverride: Boolean? = null,
    ) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                furnaceService.retry(
                    DistillFurnaceRetry(
                        runId = runId,
                        groupIds = groupIds,
                        confirmResend = confirmResend,
                        streamOverride = streamOverride,
                    ),
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun resolveRunConflict(runId: String, targetId: String, keepLockId: String?, keepAll: Boolean) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                furnaceService.resolveConflict(runId, targetId, keepLockId, keepAll)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun applyRunOutput(
        runId: String,
        targetId: String,
        text: String,
        expectedCurrent: String,
        onApplied: () -> Unit,
    ) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                furnaceService.applyOutput(runId, targetId, text, expectedCurrent)
                emitMessage(context.getString(R.string.distill_saved))
                onApplied()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    /** Manual in-place edit of a run's block via [DistillRepository.updateStyle] (never `openStyle`). */
    fun saveManualBlockEdit(
        styleDetail: DistillStyleDetail,
        blockId: String,
        expectedContent: String,
        newContent: String,
        onSaved: () -> Unit,
    ) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                val result = repository.updateStyle(
                    DistillStyleUpdateRequest(
                        operationId = Uuid.random().toString(),
                        styleId = styleDetail.id,
                        baseRevision = styleDetail.revision,
                        blockPatches = listOf(
                            DistillBlockPatch(
                                blockId = blockId,
                                action = DistillBlockPatchAction.UPDATE,
                                content = DistillFieldChange(base = expectedContent, next = newContent),
                            ),
                        ),
                    ),
                )
                when (result) {
                    is DistillStyleUpdateResult.Applied -> {
                        emitMessage(context.getString(R.string.distill_saved))
                        onSaved()
                    }
                    is DistillStyleUpdateResult.PartialConflict -> {
                        emitMessage(context.getString(R.string.distill_furnace_err_revision_conflict), isError = true)
                    }
                    is DistillStyleUpdateResult.NotFound -> {
                        emitMessage(context.getString(R.string.distill_save_failed), isError = true)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun lockRunOutput(
        runId: String,
        targetId: String,
    ) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                if (!flushPendingEdits()) return@launch
                val current = serverFurnace ?: return@launch
                val prevLockIds = current.recipe.outputLocks.mapTo(HashSet()) { it.id }
                val updated = furnaceService.lockOutput(current.id, current.revision, runId, targetId)
                val writtenLock = updated.recipe.outputLocks.lastOrNull { it.runId == runId && it.id !in prevLockIds }
                    ?: updated.recipe.outputLocks.lastOrNull { it.runId == runId && it.targetId == targetId }
                    ?: updated.recipe.outputLocks.lastOrNull { it.runId == runId }
                serverFurnace = updated
                if (writtenLock != null) {
                    _uiState.update { prev ->
                        val nextForRun = prev.lockedRunOutputs[runId].orEmpty() + (targetId to writtenLock.id)
                        prev.copy(lockedRunOutputs = prev.lockedRunOutputs + (runId to nextForRun))
                    }
                }
                recomputeStateFromServer(updated)
                requestServerPreview(updated.id)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun unlockRunOutput(
        runId: String,
        targetId: String,
        lockId: String?,
    ) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                if (!flushPendingEdits()) return@launch
                val current = serverFurnace ?: return@launch
                val targetLockId = lockId ?: _uiState.value.lockedRunOutputs[runId]?.get(targetId)
                val nextLocks = current.recipe.outputLocks.filterNot { lock ->
                    when {
                        targetLockId != null -> lock.id == targetLockId
                        else -> lock.runId == runId && lock.targetId == targetId
                    }
                }
                if (nextLocks.size == current.recipe.outputLocks.size) {
                    _uiState.update { prev ->
                        val remaining = prev.lockedRunOutputs[runId].orEmpty() - targetId
                        val nextMap = if (remaining.isEmpty()) prev.lockedRunOutputs - runId
                        else prev.lockedRunOutputs + (runId to remaining)
                        prev.copy(lockedRunOutputs = nextMap)
                    }
                    return@launch
                }
                val saved = furnaceService.saveFurnace(
                    current.id,
                    current.revision,
                    DistillFurnaceEngine.normalize(current.recipe.copy(outputLocks = nextLocks)),
                )
                serverFurnace = saved
                _uiState.update { prev ->
                    val remaining = prev.lockedRunOutputs[runId].orEmpty() - targetId
                    val nextMap = if (remaining.isEmpty()) prev.lockedRunOutputs - runId
                    else prev.lockedRunOutputs + (runId to remaining)
                    prev.copy(lockedRunOutputs = nextMap)
                }
                recomputeStateFromServer(saved)
                requestServerPreview(saved.id)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun loadRunToEdit(runId: String, lockTargetIds: Set<String> = emptySet()) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                if (!flushPendingEdits()) return@launch
                val current = serverFurnace ?: return@launch
                var updated = furnaceService.loadRun(current.id, current.revision, runId)
                for (targetId in lockTargetIds) {
                    updated = furnaceService.lockOutput(updated.id, updated.revision, runId, targetId)
                }
                serverFurnace = updated
                recomputeStateFromServer(updated)
                requestServerPreview(updated.id)
                selectTab(DistillFurnaceTab.INPUT)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun fileRun(runId: String, name: String, openMergeAfter: Boolean = false) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                val filed = furnaceService.fileRun(runId, name.trim())
                if (openMergeAfter) {
                    _events.tryEmit(DistillFurnaceEvent.OpenMerge(filed.id))
                } else {
                    emitMessage(
                        text = context.getString(R.string.distill_furnace_filed_toast, filed.name),
                        actionLabel = context.getString(R.string.distill_furnace_filed_open),
                        onAction = { _events.tryEmit(DistillFurnaceEvent.OpenFiledStyle(filed.id)) },
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun discardRun(runId: String, ordinal: Int) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                val changed = furnaceService.discardRun(runId)
                if (changed) {
                    emitMessage(
                        text = context.getString(R.string.distill_furnace_run_discarded_toast, ordinal),
                        actionLabel = context.getString(R.string.distill_undo),
                        onAction = { restoreRun(runId, ordinal) },
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    private fun restoreRun(runId: String, ordinal: Int) {
        viewModelScope.launch {
            try {
                val restored = furnaceService.restoreRun(runId)
                selectRun(restored.summary.runId)
                selectTab(DistillFurnaceTab.RUNS)
                emitMessage(context.getString(R.string.distill_furnace_run_restored_toast, ordinal))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    fun discardCurrentFurnace() {
        val currentId = serverFurnace?.id ?: return
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                debouncedSaveJob?.cancel()
                synchronized(pendingLock) { pendingEdits.clear() }
                val changed = furnaceService.discardFurnace(currentId)
                if (changed) {
                    lastServerPreview = null
                    setTrackedFurnaceId(null)
                    _uiState.update {
                        it.copy(
                            loadNotices = emptyList(),
                            expandedItemId = null,
                            tab = DistillFurnaceTab.INPUT,
                        )
                    }
                    savedStateHandle[KEY_TAB] = DistillFurnaceTab.INPUT.key
                    emitMessage(
                        text = context.getString(R.string.distill_furnace_discarded_toast),
                        actionLabel = context.getString(R.string.distill_undo),
                        onAction = { restoreFurnace(currentId) },
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    private fun restoreFurnace(furnaceId: String) {
        viewModelScope.launch {
            try {
                val restored = furnaceService.restoreFurnace(furnaceId)
                serverFurnace = restored
                setTrackedFurnaceId(restored.id)
                recomputeStateFromServer(restored)
                requestServerPreview(restored.id)
                emitMessage(context.getString(R.string.distill_furnace_restored_toast))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    // ---- Recipes ----

    fun saveRecipe(
        name: String,
        updateRecipeId: String? = null,
        updateBaseRevision: Long? = null,
        onSaved: (DistillRecipeDetail) -> Unit = {},
    ) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                if (!flushPendingEdits()) return@launch
                val current = serverFurnace ?: run {
                    emitMessage(context.getString(R.string.distill_furnace_block_empty), isError = true)
                    return@launch
                }
                val saved = furnaceService.saveRecipe(
                    DistillRecipeSave(
                        operationId = Uuid.random().toString(),
                        furnaceId = current.id,
                        name = name.trim(),
                        recipeId = updateRecipeId,
                        baseRevision = updateBaseRevision,
                    ),
                )
                val msg = if (updateRecipeId != null) {
                    context.getString(R.string.distill_recipe_updated_toast, saved.name)
                } else {
                    context.getString(R.string.distill_recipe_saved_toast, saved.name)
                }
                emitMessage(msg)
                onSaved(saved)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun renameRecipe(id: String, baseRevision: Long, newName: String) {
        viewModelScope.launch {
            try {
                val renamed = furnaceService.renameRecipe(id, baseRevision, newName.trim())
                emitMessage(context.getString(R.string.distill_recipe_renamed_toast, renamed.name))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    fun duplicateRecipe(id: String, copyName: String) {
        viewModelScope.launch {
            try {
                val copy = furnaceService.duplicateRecipe(id, copyName.trim(), Uuid.random().toString())
                emitMessage(context.getString(R.string.distill_recipe_duplicated_toast, copy.name))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    fun deleteRecipe(summary: DistillRecipeSummary) {
        viewModelScope.launch {
            try {
                val deleted = furnaceService.deleteRecipe(summary.id)
                if (deleted) {
                    emitMessage(
                        text = context.getString(R.string.distill_recipe_deleted_toast, summary.name),
                        actionLabel = context.getString(R.string.distill_undo),
                        onAction = { restoreRecipe(summary.id) },
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    private fun restoreRecipe(id: String) {
        viewModelScope.launch {
            try {
                val restored = furnaceService.restoreRecipe(id)
                emitMessage(context.getString(R.string.distill_recipe_restored_toast, restored.name))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            }
        }
    }

    fun loadRecipe(id: String, onLoaded: () -> Unit = {}) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true) }
            try {
                flushPendingEdits()
                val loaded = furnaceService.loadRecipe(id)
                synchronized(pendingLock) { pendingEdits.clear() }
                lastServerPreview = null
                serverFurnace = loaded.furnace
                setTrackedFurnaceId(loaded.furnace.id)
                selectedRunIdFlow.value = null
                savedStateHandle[KEY_SELECTED_RUN_ID] = null
                savedStateHandle[KEY_TAB] = DistillFurnaceTab.INPUT.key
                _uiState.update {
                    it.copy(
                        tab = DistillFurnaceTab.INPUT,
                        loadNotices = loaded.notices,
                        expandedItemId = null,
                    )
                }
                recomputeStateFromServer(loaded.furnace, null)
                requestServerPreview(loaded.furnace.id)
                emitMessage(context.getString(R.string.distill_recipe_loaded_toast, loaded.furnace.name))
                onLoaded()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                emitMessage(furnaceErrorMessage(context, e), isError = true)
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun onRecipeImported(recipeId: String) {
        emitMessage(
            text = context.getString(R.string.distill_recipe_imported_toast),
            actionLabel = context.getString(R.string.distill_recipe_load_now),
            onAction = { loadRecipe(recipeId) },
        )
    }

    fun emitMessage(
        text: String,
        isError: Boolean = false,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        _events.tryEmit(DistillFurnaceEvent.Message(text, isError, actionLabel, onAction))
    }

    private companion object {
        const val KEY_OPEN = "furnace_open"
        const val KEY_FURNACE_ID = "furnace_id"
        const val KEY_TAB = "furnace_tab"
        const val KEY_SELECTED_RUN_ID = "furnace_selected_run_id"
        const val KEY_INPUT_SCROLL_INDEX = "furnace_input_scroll_index"
        const val KEY_INPUT_SCROLL_OFFSET = "furnace_input_scroll_offset"
        const val KEY_RUN_SCROLL_INDEX = "furnace_run_scroll_index"
        const val KEY_RUN_SCROLL_OFFSET = "furnace_run_scroll_offset"
        const val CONTINUOUS_SAVE_DEBOUNCE_MS = 400L
        const val DISCRETE_SAVE_DEBOUNCE_MS = 180L
        const val ADDED_NOTICE_DURATION_MS = 6_000L
        const val MAX_CONFLICT_RETRIES = 4
    }
}

private fun buildLocalPreview(
    furnaceId: String,
    revision: Long,
    recipe: DistillFurnaceRecipe,
    serverPreview: DistillFurnacePreview?,
): DistillFurnacePreview {
    val normalized = DistillFurnaceEngine.normalize(recipe)
    val plan = DistillFurnaceEngine.plan(normalized)
    return DistillFurnacePreview(
        furnaceId = furnaceId,
        revision = revision,
        requestCount = plan.requestCount,
        targets = plan.targets.map { it.preview() },
        unassigned = plan.unassignedShares,
        notices = plan.notices,
        model = serverPreview?.model ?: recipe.model,
        modelErrorCode = if (plan.requestCount > 0) serverPreview?.modelErrorCode else null,
        blockingCode = plan.blockingCode,
    )
}

internal fun furnaceErrorMessage(context: Context, throwable: Throwable): String {
    val code = (throwable as? DistillFurnaceFailure)?.code
    return when (code) {
        "furnace_busy" -> context.getString(R.string.distill_furnace_err_busy)
        "not_finalized" -> context.getString(R.string.distill_furnace_err_not_finalized)
        "excerpt_changed" -> context.getString(R.string.distill_furnace_err_excerpt_changed)
        "furnace_revision_conflict",
        "recipe_revision_conflict",
        "style_revision_conflict",
        "operation_conflict",
        -> context.getString(R.string.distill_furnace_err_revision_conflict)
        "furnace_empty" -> context.getString(R.string.distill_furnace_block_empty)
        "unassigned_materials" -> context.getString(R.string.distill_furnace_block_unassigned)
        "no_target_blocks" -> context.getString(R.string.distill_furnace_block_no_targets)
        "run_has_no_output" -> context.getString(R.string.distill_furnace_err_no_output)
        "run_not_retryable" -> context.getString(R.string.distill_furnace_err_not_retryable)
        "lock_choice_invalid" -> context.getString(R.string.distill_furnace_err_lock_choice)
        "unconfirmed_result" -> context.getString(R.string.distill_furnace_retry_unconfirmed_desc)
        "furnace_not_found",
        "recipe_not_found",
        "run_not_found",
        -> context.getString(R.string.distill_furnace_err_not_found)
        DistillErrorCodes.STYLE_NOT_FOUND -> context.getString(R.string.distill_furnace_err_style_not_found)
        null -> context.getString(R.string.distill_furnace_err_generic)
        else -> context.getString(distillJobErrorLabelRes(code))
    }
}

internal fun resolveFurnaceTargetLabel(
    target: DistillFurnaceTarget,
    context: Context,
): String = target.title.ifBlank {
    distillBuiltInBlockLabelRes(target.key)?.let(context::getString)
        ?: context.getString(R.string.distill_untitled)
}

internal fun resolveFurnaceItemTitle(
    item: DistillFurnaceItem,
    context: Context,
): String = item.title.ifBlank {
    item.origin?.styleName?.takeIf { it.isNotBlank() }
        ?: item.parts.firstOrNull()?.title?.takeIf { it.isNotBlank() }
        ?: context.getString(R.string.distill_untitled)
}

internal fun resolveLockedOutputIdsForRun(
    run: DistillFurnaceRun,
    effectiveRecipe: DistillFurnaceRecipe,
    trackedByRun: Map<String, Map<String, String>>,
): Map<String, String> {
    val runId = run.summary.runId
    val locksById = effectiveRecipe.outputLocks.associateBy { it.id }
    val runLocks = effectiveRecipe.outputLocks.filter { it.runId == runId }
    if (runLocks.isEmpty()) return emptyMap()

    val result = LinkedHashMap<String, String>()
    val claimedLockIds = HashSet<String>()
    val runTargetIds = run.recipe.targets.mapTo(HashSet()) { it.id }

    trackedByRun[runId].orEmpty().forEach { (origTargetId, lockId) ->
        if (origTargetId in runTargetIds && lockId in locksById) {
            result[origTargetId] = lockId
            claimedLockIds.add(lockId)
        }
    }

    val recipeTargetsById = effectiveRecipe.targets.associateBy { it.id }
    for (lock in runLocks) {
        if (lock.id in claimedLockIds) continue
        val matchedRunTargetId = when {
            lock.targetId in runTargetIds -> lock.targetId
            else -> {
                val recipeTarget = recipeTargetsById[lock.targetId]
                if (recipeTarget != null) {
                    DistillFurnaceEngine.findTarget(run.recipe.targets, recipeTarget.key, recipeTarget.title)?.id
                } else null
            }
        }
        if (matchedRunTargetId != null && matchedRunTargetId !in result) {
            result[matchedRunTargetId] = lock.id
            claimedLockIds.add(lock.id)
        }
    }
    return result
}

internal fun collectRunOutputLocksForRebrew(
    run: DistillFurnaceRun,
    activeRunStyle: DistillStyleDetail?,
    effectiveRecipe: DistillFurnaceRecipe,
    trackedByRun: Map<String, Map<String, String>>,
): List<DistillFurnaceOutputLock> {
    val lockedMap = resolveLockedOutputIdsForRun(run, effectiveRecipe, trackedByRun)
    if (lockedMap.isEmpty()) return emptyList()
    val locksById = effectiveRecipe.outputLocks.associateBy { it.id }
    val styleBlocksById = activeRunStyle?.blocks?.associateBy { it.id }.orEmpty()
    return lockedMap.entries.mapNotNull { (origTargetId, lockId) ->
        val output = run.groups.asSequence()
            .flatMap { it.outputs.asSequence() }
            .firstOrNull { it.targetId == origTargetId }
        // Newest first: the edited block, then the text saved when locking, then what the model wrote.
        val text = output?.let { styleBlocksById[it.blockId]?.content }?.takeIf { it.isNotBlank() }
            ?: locksById[lockId]?.text?.takeIf { it.isNotBlank() }
            ?: output?.text.orEmpty()
        if (text.isBlank()) null
        else DistillFurnaceOutputLock(targetId = origTargetId, runId = run.summary.runId, text = text)
    }.distinctBy { it.targetId }
}

package me.rerere.rikkihub.ui.pages.distill

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import me.rerere.rikkihub.data.distill.DistillPublicationConflict
import me.rerere.rikkihub.data.distill.DistillPublicationPreview
import me.rerere.rikkihub.data.distill.DistillPublicationRequired
import me.rerere.rikkihub.data.distill.DistillMergeSourceSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.distill.DistillAdoptCandidateRequest
import me.rerere.rikkihub.data.distill.DistillAdoptResult
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillBlockConflict
import me.rerere.rikkihub.data.distill.DistillBlockConflictKind
import me.rerere.rikkihub.data.distill.DistillBlockKey
import me.rerere.rikkihub.data.distill.DistillBlockPatch
import me.rerere.rikkihub.data.distill.DistillBlockPatchAction
import me.rerere.rikkihub.data.distill.DistillBuiltInTemplates
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillConfig
import me.rerere.rikkihub.data.distill.DistillConfigPatch
import me.rerere.rikkihub.data.distill.DistillConfigUpdateResult
import me.rerere.rikkihub.data.distill.DistillCoverStore
import me.rerere.rikkihub.data.distill.DistillCreateStyleRequest
import me.rerere.rikkihub.data.distill.DistillDraftRecovery
import me.rerere.rikkihub.data.distill.DistillExtractScopeMode
import me.rerere.rikkihub.data.distill.DistillExtractTargetMode
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillFieldChange
import me.rerere.rikkihub.data.distill.DistillFieldConflict
import me.rerere.rikkihub.data.distill.DistillFinalizeResult
import me.rerere.rikkihub.data.distill.DistillFormatRenderer
import me.rerere.rikkihub.data.distill.DistillJobBrief
import me.rerere.rikkihub.data.distill.DistillJobService
import me.rerere.rikkihub.data.distill.DistillLibrarySort
import me.rerere.rikkihub.data.distill.DistillMaterialService
import me.rerere.rikkihub.data.distill.DistillMergeApplyResult
import me.rerere.rikkihub.data.distill.DistillMetadataPatch
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillRestoreResult
import me.rerere.rikkihub.data.distill.DistillSourceAttribution
import me.rerere.rikkihub.data.distill.DistillSourceConflict
import me.rerere.rikkihub.data.distill.DistillSourcePatch
import me.rerere.rikkihub.data.distill.DistillStyleAlreadyExistsException
import me.rerere.rikkihub.data.distill.DistillAdjustmentControlResult
import me.rerere.rikkihub.data.distill.DistillAdjustmentPreview
import me.rerere.rikkihub.data.distill.DistillAdjustmentService
import me.rerere.rikkihub.data.distill.DistillAdjustmentStartRequest
import me.rerere.rikkihub.data.distill.DistillAdjustmentStartResult
import me.rerere.rikkihub.data.distill.DistillAdjustmentWork
import me.rerere.rikkihub.data.distill.DistillCandidateTextSpanEdit
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleFiles
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillStyleUpdateRequest
import me.rerere.rikkihub.data.distill.DistillStyleUpdateResult
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.data.distill.DistillTemplateFiles
import me.rerere.rikkihub.data.distill.DistillTemplateLoader
import me.rerere.rikkihub.data.distill.DistillTemplateSaveRequest
import me.rerere.rikkihub.data.distill.DistillTemplateSaveResult
import me.rerere.rikkihub.data.distill.DistillVersionDetail
import me.rerere.rikkihub.data.distill.DistillVersionKind
import me.rerere.rikkihub.data.distill.DistillVersionSummary
import me.rerere.rikkihub.data.distill.InvalidDistillCoverException
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

/**
 * Shared mobile ViewModel for the Style Library, Reader, Metadata/Cover sheet, Workspace shell,
 * and Settings/Template/Editor/Merge coordination.
 *
 * Only compact navigation IDs enter [SavedStateHandle] (never prose or source text) so process
 * recreation reconstructs the active route and draft identity cleanly from Room without hitting
 * Bundle limits.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class DistillVM(
    private val savedStateHandle: SavedStateHandle,
    private val context: Context,
    private val repository: DistillRepository,
    settingsStore: SettingsStore,
    private val templateLoader: DistillTemplateLoader,
    private val coverStore: DistillCoverStore,
    val jobService: DistillJobService,
    val materialService: DistillMaterialService,
    val adjustmentService: DistillAdjustmentService,
    private val appScope: AppScope,
) : ViewModel() {

    internal val fileSession = StyleFileSession(DistillStyleFiles(repository, coverStore), viewModelScope)
    internal val templateFileSession = TemplateFileSession(DistillTemplateFiles(repository, templateLoader), viewModelScope)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val coverDraftPinOwner = "distill_meta_draft_${Uuid.random()}"

    val settings: StateFlow<Settings> = settingsStore.settingsFlow
    val builtInTemplates: DistillBuiltInTemplates get() = templateLoader.loadBuiltIns()
    val flushScope: CoroutineScope get() = appScope

    private val initialLayout = DistillLibraryLayout.fromColumns(
        prefs.getInt(PREF_LAYOUT_COLUMNS, DistillLibraryLayout.SINGLE.columns),
    )
    private val initialSort = runCatching {
        DistillLibrarySort.valueOf(prefs.getString(PREF_SORT, DistillLibrarySort.RECENTLY_UPDATED.name)!!)
    }.getOrDefault(DistillLibrarySort.RECENTLY_UPDATED)

    private val restoredRoute: DistillRouteView? = restoreRouteFromSavedState()

    private val _uiState = MutableStateFlow(
        DistillUiState(
            loaded = false,
            route = restoredRoute ?: DistillRouteView.Loading,
            draftId = (restoredRoute as? DistillRouteView.Workspace)?.draftId.orEmpty(),
            templates = emptyList(),
            layout = initialLayout,
            sort = initialSort,
            readerStyleId = savedStateHandle.get<String>(KEY_READER_STYLE_ID),
            readerExpanded = savedStateHandle.get<Boolean>(KEY_READER_EXPANDED) ?: false,
            readerFullStyle = savedStateHandle.get<Boolean>(KEY_READER_FULL_STYLE) ?: false,
            rememberedTargetAssistantId = savedStateHandle.get<String>(KEY_TARGET_ASSISTANT_ID),
            rememberedTargetEntryId = savedStateHandle.get<String>(KEY_TARGET_ENTRY_ID),
            returnToForgeFromLibrary = savedStateHandle.get<Boolean>(KEY_RETURN_TO_FORGE_FROM_LIBRARY) ?: false,
            returnToForgeFromWorkspace = savedStateHandle.get<Boolean>(KEY_RETURN_TO_FORGE_FROM_WORKSPACE) ?: false,
            hasForgeReturn = !savedStateHandle.get<String>(KEY_FORGE_RETURN_POINT).isNullOrBlank(),
        )
    )
    val uiState: StateFlow<DistillUiState> = _uiState.asStateFlow()

    @Volatile
    var lastScrollAnchor: DistillScrollAnchor? = null
        private set

    fun updateScrollAnchorQuiet(anchor: DistillScrollAnchor) {
        lastScrollAnchor = anchor
    }

    internal data class PickingAssistantTarget(
        val assistantId: String,
        val entryId: String? = null,
    )

    private val _pickingForAssistant = MutableStateFlow<PickingAssistantTarget?>(
        savedStateHandle.get<String>(KEY_PICKING_ASSISTANT_ID)
            ?.takeIf { it.isNotBlank() }
            ?.let { id ->
                PickingAssistantTarget(
                    assistantId = id,
                    entryId = savedStateHandle.get<String>(KEY_PICKING_ENTRY_ID)?.takeIf { it.isNotBlank() },
                )
            },
    )
    internal val pickingForAssistant: StateFlow<PickingAssistantTarget?> = _pickingForAssistant.asStateFlow()

    private val _events = MutableSharedFlow<DistillUiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<DistillUiEvent> = _events.asSharedFlow()

    private val activeStyleIdFlow: StateFlow<String?> = _uiState
        .map { (it.route as? DistillRouteView.Workspace)?.styleId }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, (restoredRoute as? DistillRouteView.Workspace)?.styleId)

    val activeStyleVersions: StateFlow<List<DistillVersionSummary>> = activeStyleIdFlow
        .flatMapLatest { id ->
            if (id == null) {
                flowOf(emptyList())
            } else {
                repository.observeVersions(id)
                    .map { list -> list.filter { it.styleId == id } }
                    .onStart { emit(emptyList()) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeStyleCandidates: StateFlow<List<DistillCandidate>> = activeStyleIdFlow
        .flatMapLatest { id ->
            if (id == null) {
                flowOf(emptyList())
            } else {
                repository.observeCandidates(id)
                    .map { list -> list.filter { it.styleId == id } }
                    .onStart { emit(emptyList()) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeStyleAdjustmentWorks: StateFlow<List<DistillAdjustmentWork>> = activeStyleIdFlow
        .flatMapLatest { id ->
            if (id == null) {
                flowOf(emptyList())
            } else {
                adjustmentService.observeWorks(id)
                    .onStart { emit(emptyList()) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val searchQueryFlow = MutableStateFlow("")
    private val matchedSearchIds = MutableStateFlow<Set<String>?>(null)

    private val draftWriteMutexes = HashMap<String, Mutex>()
    private val configWriteMutex = Mutex()
    private val pendingCreatedStyleIds = ConcurrentHashMap.newKeySet<String>()
    private val routeEpoch = AtomicLong(0L)
    private val metadataOpenEpoch = AtomicLong(0L)

    private val activeDraftFlushers = ConcurrentHashMap<String, suspend () -> Unit>()
    private val extractStyleIdFlow = MutableStateFlow<String?>(null)
    private var currentExtractGeneration: String = ""
    private var routeTransitionJob: Job? = null

    private var lastAppliedRouteKey: String? = savedStateHandle.get<String>(KEY_APPLIED_ROUTE_KEY)
    private var explicitLibraryRequested: Boolean = false
    private var initialRouteResolved: Boolean = restoredRoute != null

    init {
        observeLibraryAndConfig()
        observeActiveStyleDetail()
        observeExtractStyleDetail()
        observeSearchQueries()
    }

    override fun onCleared() {
        coverStore.releaseRetained(coverDraftPinOwner)
        super.onCleared()
    }

    // ---- Reactive Room Subscriptions ----

    private data class LibrarySnapshotBundle(
        val baseSummaries: List<DistillStyleSummary>,
        val attentionJobs: List<DistillJobBrief>,
        val searchIds: Set<String>?,
        val config: DistillConfig,
        val templates: List<DistillTemplate>,
    )

    /**
     * Combines library summaries, attention jobs, search hits, persisted [DistillConfig], and all
     * user templates so [DistillUiState.loaded] only flips true (and initial routing only leaves
     * [DistillRouteView.Loading]) once real config and custom templates are ready — preventing new
     * drafts from prematurely locking onto built-in Brief before Room finishes loading.
     */
    private fun observeLibraryAndConfig() {
        viewModelScope.launch {
            combine(
                repository.observeLibrary(),
                jobService.observeAttentionJobs(),
                matchedSearchIds,
                repository.observeConfig(),
                repository.observeUserTemplates(),
            ) { baseSummaries, attentionJobs, searchIds, config, userTemplates ->
                val allTemplates = withContext(Dispatchers.IO) {
                    templateLoader.listAllTemplates(userTemplates)
                }
                LibrarySnapshotBundle(
                    baseSummaries = baseSummaries,
                    attentionJobs = attentionJobs,
                    searchIds = searchIds,
                    config = config,
                    templates = allTemplates,
                )
            }.collect { bundle ->
                val baseSummaries = bundle.baseSummaries
                val attentionJobs = bundle.attentionJobs
                val searchIds = bundle.searchIds
                val jobsByStyle = attentionJobs.groupBy { it.styleId }
                    .mapValues { (_, list) ->
                        list.maxWithOrNull(compareBy<DistillJobBrief>({ it.updatedAt }, { it.seq }))
                    }
                val summaries = baseSummaries.map { summary ->
                    val liveJob = jobsByStyle[summary.id]
                    if (liveJob == summary.activeJob) summary else summary.copy(activeJob = liveJob)
                }
                val validStyleIds = summaries.mapTo(HashSet(summaries.size)) { it.id }
                pendingCreatedStyleIds.removeAll(validStyleIds)

                val currentWorkspaceStyleId = (_uiState.value.route as? DistillRouteView.Workspace)?.styleId
                if (currentWorkspaceStyleId != null &&
                    currentWorkspaceStyleId !in validStyleIds &&
                    currentWorkspaceStyleId in pendingCreatedStyleIds
                ) {
                    val exists = runCatching {
                        repository.getStyleDetail(currentWorkspaceStyleId, includeSourceText = false) != null
                    }.getOrDefault(true)
                    if (!exists) {
                        pendingCreatedStyleIds.remove(currentWorkspaceStyleId)
                    }
                }

                val styleNameById = summaries.associate { it.id to it.name }
                val activeJobs = attentionJobs.map { brief ->
                    DistillActiveJobItem(
                        brief = brief,
                        styleName = styleNameById[brief.styleId].orEmpty(),
                    )
                }

                _uiState.update { prev ->
                    val resolvedRoute = resolveRouteAfterLoad(prev.route, summaries, validStyleIds)
                    val resolvedWorkspace = resolvedRoute as? DistillRouteView.Workspace
                    val resolvedDetail = prev.activeStyleDetail?.takeIf {
                        resolvedWorkspace?.styleId != null && it.id == resolvedWorkspace.styleId
                    }
                    val validReaderId = prev.readerStyleId?.takeIf { it in validStyleIds }
                    if (validReaderId != prev.readerStyleId) {
                        savedStateHandle[KEY_READER_STYLE_ID] = validReaderId
                    }
                    val prunedSelections = prev.selectedBlocks.filter { it.styleId in validStyleIds }
                    val tags = summaries.asSequence()
                        .flatMap { it.tags.asSequence() }
                        .filter { it.isNotBlank() }
                        .distinct()
                        .sorted()
                        .toList()
                    val customBlocks = collectCustomBlocks(summaries)
                    val validTag = prev.selectedTag?.takeIf { it in tags }
                    val validBrowseView = when (val bv = prev.browseView) {
                        is DistillBrowseView.CustomBlock -> {
                            if (customBlocks.any { it.blockId == bv.blockId }) bv else DistillBrowseView.Summary
                        }
                        else -> bv
                    }
                    val nextState = prev.copy(
                        loaded = true,
                        route = resolvedRoute,
                        draftId = resolvedWorkspace?.draftId.orEmpty(),
                        activeStyleDetail = resolvedDetail,
                        styles = summaries,
                        config = bundle.config,
                        templates = bundle.templates,
                        activeJobs = activeJobs,
                        availableTags = tags,
                        availableCustomBlocks = customBlocks,
                        selectedTag = validTag,
                        browseView = validBrowseView,
                        selectedBlocks = prunedSelections,
                        readerStyleId = validReaderId,
                    )
                    nextState.copy(filteredStyles = computeFilteredStyles(nextState, searchIds))
                }
            }
        }
    }

    private fun observeActiveStyleDetail() {
        viewModelScope.launch {
            activeStyleIdFlow.flatMapLatest { styleId ->
                if (styleId == null) {
                    flowOf(null to null)
                } else {
                    combine(
                        repository.observeStyleDetail(styleId, includeSourceText = true),
                        jobService.observeAttentionJobs(),
                    ) { detail, jobs ->
                        val matchedDetail = detail?.takeIf { it.id == styleId && it.deletedAt == null }
                        val liveJob = jobs.asSequence()
                            .filter { it.styleId == styleId }
                            .maxWithOrNull(compareBy<DistillJobBrief>({ it.updatedAt }, { it.seq }))
                        styleId to matchedDetail?.let {
                            if (liveJob == it.activeJob) it else it.copy(activeJob = liveJob)
                        }
                    }
                }
            }.collect { (targetStyleId, detail) ->
                _uiState.update { prev ->
                    val currentStyleId = (prev.route as? DistillRouteView.Workspace)?.styleId
                    if (currentStyleId != targetStyleId) {
                        if (prev.activeStyleDetail != null && prev.activeStyleDetail.id != currentStyleId) {
                            prev.copy(activeStyleDetail = null)
                        } else {
                            prev
                        }
                    } else {
                        prev.copy(activeStyleDetail = detail?.takeIf { it.id == currentStyleId })
                    }
                }
            }
        }
    }

    private fun observeExtractStyleDetail() {
        viewModelScope.launch {
            extractStyleIdFlow.flatMapLatest { styleId ->
                if (styleId == null) {
                    flowOf(null to null)
                } else {
                    combine(
                        repository.observeStyleDetail(styleId, includeSourceText = true),
                        jobService.observeAttentionJobs(),
                    ) { detail, jobs ->
                        val matchedDetail = detail?.takeIf { it.id == styleId && it.deletedAt == null }
                        val liveJob = jobs.asSequence()
                            .filter { it.styleId == styleId }
                            .maxWithOrNull(compareBy<DistillJobBrief>({ it.updatedAt }, { it.seq }))
                        styleId to matchedDetail?.let {
                            if (liveJob == it.activeJob) it else it.copy(activeJob = liveJob)
                        }
                    }
                }
            }.collect { (targetStyleId, detail) ->
                _uiState.update { prev ->
                    if (prev.extractStyleId != targetStyleId) prev
                    else prev.copy(extractStyleDetail = detail)
                }
            }
        }
    }

    private fun observeSearchQueries() {
        viewModelScope.launch {
            searchQueryFlow
                .map { it.trim() }
                .distinctUntilChanged()
                .debounce(160L)
                .collect { query ->
                    if (query.isEmpty()) {
                        matchedSearchIds.value = null
                    } else {
                        matchedSearchIds.value = runCatching { repository.searchActiveStyleIds(query) }
                            .getOrDefault(emptySet())
                    }
                }
        }
    }

    private fun resolveRouteAfterLoad(
        current: DistillRouteView,
        styles: List<DistillStyleSummary>,
        validStyleIds: Set<String>,
    ): DistillRouteView {
        if (current is DistillRouteView.Workspace && current.styleId != null) {
            val stillExists = current.styleId in validStyleIds || current.styleId in pendingCreatedStyleIds
            if (!stillExists) {
                val fallback = if (styles.isNotEmpty() || explicitLibraryRequested) {
                    DistillRouteView.Library
                } else {
                    lastForgeRoute()
                }
                persistRouteToSavedState(fallback)
                return fallback
            }
            return current
        }
        if (current is DistillRouteView.Loading && !initialRouteResolved) {
            initialRouteResolved = true
            val initial = if (explicitLibraryRequested) {
                DistillRouteView.Library
            } else {
                lastForgeRoute()
            }
            persistRouteToSavedState(initial)
            return initial
        }
        return current
    }

    private fun lastForgeRoute(): DistillRouteView.Forge {
        val method = normalizeForgeMethod(prefs.getString(PREF_FORGE_LAST_METHOD, FORGE_METHOD_HEART))
        val sessionId = prefs.getString(PREF_FORGE_LAST_SESSION_ID, null)?.takeIf { it.isNotBlank() }
        return DistillRouteView.Forge(method = method, sessionId = sessionId)
    }

    private fun persistLastForgeSelection(method: String, sessionId: String?) {
        val normalized = normalizeForgeMethod(method)
        prefs.edit()
            .putString(PREF_FORGE_LAST_METHOD, normalized)
            .apply {
                if (sessionId.isNullOrBlank()) {
                    remove(PREF_FORGE_LAST_SESSION_ID)
                } else {
                    putString(PREF_FORGE_LAST_SESSION_ID, sessionId)
                }
            }
            .apply()
    }

    // ---- Draft Flush Coordination ----

    /**
     * Registers the currently mounted workspace tab's pre-leave flush handler for [draftId].
     * Switching tabs, changing styles, or navigating back invokes it before tearing down the pane.
     */
    fun registerDraftFlusher(draftId: String, flusher: suspend () -> Unit): () -> Unit {
        activeDraftFlushers[draftId] = flusher
        return {
            activeDraftFlushers.remove(draftId, flusher)
        }
    }

    private fun runAfterFlushingCurrentDraft(onReady: () -> Unit) {
        routeTransitionJob?.cancel()
        val keysToFlush = when (val route = _uiState.value.route) {
            is DistillRouteView.Workspace -> listOfNotNull(route.draftId.takeIf { it.isNotBlank() })
            is DistillRouteView.Forge -> listOfNotNull(
                FORGE_DRAFT_FLUSHER_KEY,
                _uiState.value.extractDraftId.takeIf { it.isNotBlank() },
            )
            else -> emptyList()
        }
        val flushers = keysToFlush.mapNotNull { activeDraftFlushers[it] }
        if (flushers.isEmpty()) {
            onReady()
            return
        }
        routeTransitionJob = viewModelScope.launch {
            val flushJob = appScope.launch {
                for (flusher in flushers) {
                    try {
                        flusher()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // Never block navigation on a failed flush; caller retains local draft/recovery.
                    }
                }
            }
            withTimeoutOrNull(DRAFT_LEAVE_FLUSH_TIMEOUT_MS) { flushJob.join() }
            onReady()
        }
    }

    // ---- Route & Navigation ----

    fun applyRouteEntry(
        styleId: String? = null,
        tab: String? = null,
        targetAssistantId: String? = null,
        targetEntryId: String? = null,
        jobId: String? = null,
        method: String? = null,
        sessionId: String? = null,
    ) {
        val encodedKey = encodeRouteEntryKey(styleId, tab, targetAssistantId, targetEntryId, jobId, method, sessionId)
        if (encodedKey == lastAppliedRouteKey) return
        lastAppliedRouteKey = encodedKey
        savedStateHandle[KEY_APPLIED_ROUTE_KEY] = encodedKey

        if (!targetAssistantId.isNullOrBlank()) {
            savedStateHandle[KEY_TARGET_ASSISTANT_ID] = targetAssistantId
            savedStateHandle[KEY_TARGET_ENTRY_ID] = targetEntryId
            savedStateHandle[KEY_PICKING_ASSISTANT_ID] = targetAssistantId
            savedStateHandle[KEY_PICKING_ENTRY_ID] = targetEntryId
            _pickingForAssistant.value = PickingAssistantTarget(
                assistantId = targetAssistantId,
                entryId = targetEntryId?.takeIf { it.isNotBlank() },
            )
            _uiState.update {
                it.copy(
                    rememberedTargetAssistantId = targetAssistantId,
                    rememberedTargetEntryId = targetEntryId,
                )
            }
        } else {
            clearPickingAssistant()
        }

        val normalizedTab = tab?.lowercase()
        if (normalizedTab == "library") {
            explicitLibraryRequested = true
            initialRouteResolved = true
            setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
            setRoute(DistillRouteView.Library)
            return
        }

        if (!jobId.isNullOrBlank()) {
            initialRouteResolved = true
            setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
            if (!styleId.isNullOrBlank()) {
                setRoute(
                    DistillRouteView.Workspace(
                        styleId = styleId,
                        tab = DistillWorkspaceTab.fromRoute(tab) ?: DistillWorkspaceTab.SOURCE,
                        draftId = styleId,
                        jobId = jobId,
                    )
                )
            } else {
                val expectedEpoch = routeEpoch.get()
                viewModelScope.launch {
                    val job = runCatching { jobService.getJob(jobId) }.getOrNull()
                    if (routeEpoch.get() != expectedEpoch) return@launch
                    if (job != null) {
                        setRoute(
                            DistillRouteView.Workspace(
                                styleId = job.styleId,
                                tab = DistillWorkspaceTab.SOURCE,
                                draftId = job.styleId,
                                jobId = job.id,
                            )
                        )
                    } else if (_uiState.value.loaded) {
                        setRoute(
                            if (_uiState.value.styles.isNotEmpty()) DistillRouteView.Library
                            else lastForgeRoute()
                        )
                    }
                }
            }
            return
        }

        if (!styleId.isNullOrBlank()) {
            initialRouteResolved = true
            setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
            setRoute(
                DistillRouteView.Workspace(
                    styleId = styleId,
                    tab = DistillWorkspaceTab.fromRoute(tab) ?: DistillWorkspaceTab.STYLE,
                    draftId = styleId,
                )
            )
            return
        }

        val explicitWorkspaceTab = DistillWorkspaceTab.fromRoute(tab)
        if (explicitWorkspaceTab != null) {
            initialRouteResolved = true
            setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
            setRoute(newDraftWorkspaceRoute(explicitWorkspaceTab))
            return
        }

        if (!method.isNullOrBlank() || !sessionId.isNullOrBlank()) {
            initialRouteResolved = true
            val resolvedMethod = normalizeForgeMethod(method)
            persistLastForgeSelection(resolvedMethod, sessionId)
            setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
            setRoute(DistillRouteView.Forge(method = resolvedMethod, sessionId = sessionId))
            return
        }

        if (!targetAssistantId.isNullOrBlank()) {
            explicitLibraryRequested = true
            initialRouteResolved = true
            setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
            setRoute(DistillRouteView.Library)
            return
        }

        val snapshot = _uiState.value
        if (snapshot.route is DistillRouteView.Loading) {
            initialRouteResolved = true
            setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
            setRoute(lastForgeRoute())
        }
    }

    internal fun rememberForgeReturn(point: ForgeReturnPoint) {
        val encoded = JsonInstant.encodeToString(ForgeReturnPoint.serializer(), point)
        savedStateHandle[KEY_FORGE_RETURN_POINT] = encoded
        _uiState.update { it.copy(hasForgeReturn = true) }
    }

    internal fun consumeForgeReturn(): ForgeReturnPoint? {
        val raw = savedStateHandle.get<String>(KEY_FORGE_RETURN_POINT)
        savedStateHandle.remove<String>(KEY_FORGE_RETURN_POINT)
        _uiState.update { it.copy(hasForgeReturn = false) }
        if (raw.isNullOrBlank()) return null
        return runCatching {
            JsonInstant.decodeFromString(ForgeReturnPoint.serializer(), raw)
        }.getOrNull()
    }

    internal fun returnFromForge(point: ForgeReturnPoint) {
        val snapshot = _uiState.value
        when (point.route) {
            "workspace" -> {
                val targetId = point.draftId?.takeIf { it.isNotBlank() }
                val targetStillExists = targetId != null && snapshot.styles.any { it.id == targetId }
                if (targetStillExists && targetId != null) {
                    setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
                    setRoute(
                        DistillRouteView.Workspace(
                            styleId = targetId,
                            tab = DistillWorkspaceTab.fromRoute(point.tab) ?: DistillWorkspaceTab.STYLE,
                            draftId = targetId,
                            focusBlockIds = setOfNotNull(point.blockId),
                        ),
                    )
                } else {
                    setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
                    setRoute(DistillRouteView.Library)
                }
            }
            else -> {
                setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
                setRoute(DistillRouteView.Library)
                val anchorId = point.anchor.blockId?.takeIf { it.isNotBlank() }
                if (anchorId != null) {
                    _events.tryEmit(DistillUiEvent.ScrollLibraryTo(anchorId, point.anchor.offset))
                }
            }
        }
    }

    internal fun syncExtractResumableTarget(restoreGeneration: String) {
        val cur = _uiState.value
        val validIds = cur.styles.mapTo(HashSet(cur.styles.size)) { it.id }
        val genChanged = currentExtractGeneration != restoreGeneration
        currentExtractGeneration = restoreGeneration

        val prefDraftKey = "${PREF_EXTRACT_DRAFT_PREFIX}$restoreGeneration"
        val prefStyleKey = "${PREF_EXTRACT_STYLE_PREFIX}$restoreGeneration"
        val prefJobKey = "${PREF_EXTRACT_JOB_PREFIX}$restoreGeneration"

        val currentDraftId = if (!genChanged && cur.extractDraftId.isNotBlank()) cur.extractDraftId else null
        val currentStyleId = if (!genChanged) cur.extractStyleId?.takeIf { it in validIds || it in pendingCreatedStyleIds } else null
        val currentJobId = if (!genChanged) cur.extractJobId else null

        if (currentDraftId != null && (cur.extractStyleId == null || currentStyleId != null)) {
            if (extractStyleIdFlow.value != currentStyleId) extractStyleIdFlow.value = currentStyleId
            return
        }

        val savedStyleId = prefs.getString(prefStyleKey, null)?.takeIf { it.isNotBlank() && it in validIds }
        val savedDraftId = prefs.getString(prefDraftKey, null)?.takeIf { it.isNotBlank() }
        val savedJobId = prefs.getString(prefJobKey, null)?.takeIf { it.isNotBlank() }
        val activeJob = cur.activeJobs.firstOrNull { it.brief.styleId in validIds }

        val resolvedStyleId: String?
        val resolvedDraftId: String
        val resolvedJobId: String?
        when {
            savedStyleId != null -> {
                resolvedStyleId = savedStyleId
                resolvedDraftId = savedStyleId
                resolvedJobId = savedJobId ?: cur.activeJobs.firstOrNull { it.brief.styleId == savedStyleId }?.brief?.jobId
            }
            savedDraftId != null -> {
                resolvedStyleId = null
                resolvedDraftId = savedDraftId
                resolvedJobId = null
            }
            activeJob != null -> {
                resolvedStyleId = activeJob.brief.styleId
                resolvedDraftId = activeJob.brief.styleId
                resolvedJobId = activeJob.brief.jobId
            }
            else -> {
                resolvedStyleId = null
                resolvedDraftId = Uuid.random().toString()
                resolvedJobId = null
            }
        }
        persistExtractTarget(restoreGeneration, resolvedStyleId, resolvedDraftId, resolvedJobId)
        extractStyleIdFlow.value = resolvedStyleId
        _uiState.update {
            it.copy(
                extractDraftId = resolvedDraftId,
                extractStyleId = resolvedStyleId,
                extractJobId = resolvedJobId,
                extractStyleDetail = it.extractStyleDetail?.takeIf { d -> d.id == resolvedStyleId },
            )
        }
    }

    internal fun resetExtractDraft(restoreGeneration: String) {
        currentExtractGeneration = restoreGeneration
        val freshDraftId = Uuid.random().toString()
        persistExtractTarget(restoreGeneration, null, freshDraftId, null)
        extractStyleIdFlow.value = null
        _uiState.update {
            it.copy(
                extractDraftId = freshDraftId,
                extractStyleId = null,
                extractJobId = null,
                extractStyleDetail = null,
            )
        }
    }

    private fun persistExtractTarget(
        restoreGeneration: String,
        styleId: String?,
        draftId: String,
        jobId: String?,
    ) {
        prefs.edit()
            .putString("${PREF_EXTRACT_DRAFT_PREFIX}$restoreGeneration", draftId)
            .apply {
                if (styleId.isNullOrBlank()) remove("${PREF_EXTRACT_STYLE_PREFIX}$restoreGeneration")
                else putString("${PREF_EXTRACT_STYLE_PREFIX}$restoreGeneration", styleId)
                if (jobId.isNullOrBlank()) remove("${PREF_EXTRACT_JOB_PREFIX}$restoreGeneration")
                else putString("${PREF_EXTRACT_JOB_PREFIX}$restoreGeneration", jobId)
            }
            .apply()
    }

    fun openForge(
        method: String? = null,
        sessionId: String? = null,
        incoming: ForgeIncomingMaterial? = null,
    ) {
        initialRouteResolved = true
        val prevSnapshot = _uiState.value
        if (incoming != null && !prevSnapshot.hasForgeReturn) {
            when (val curRoute = prevSnapshot.route) {
                is DistillRouteView.Workspace -> {
                    val firstSpan = incoming.source.ranges.firstOrNull()
                    rememberForgeReturn(
                        ForgeReturnPoint(
                            route = "workspace",
                            draftId = curRoute.styleId ?: curRoute.draftId,
                            tab = curRoute.tab.routeKey,
                            blockId = firstSpan?.blockId ?: incoming.source.blockIds?.firstOrNull(),
                            start = firstSpan?.start,
                            end = firstSpan?.end,
                        ),
                    )
                }
                DistillRouteView.Library -> {
                    val currentAnchor = lastScrollAnchor ?: prevSnapshot.scrollAnchor
                    rememberForgeReturn(
                        ForgeReturnPoint(
                            route = "library",
                            anchor = ForgeAnchor(
                                sectionId = "library",
                                blockId = currentAnchor?.styleId,
                                offset = currentAnchor?.offsetPx ?: 0,
                            ),
                        ),
                    )
                }
                else -> Unit
            }
        }
        val fallback = lastForgeRoute()
        val resolvedMethod = method?.let(::normalizeForgeMethod) ?: fallback.method
        val resolvedSessionId = sessionId ?: if (method == null || resolvedMethod == fallback.method) fallback.sessionId else null
        runAfterFlushingCurrentDraft {
            persistLastForgeSelection(resolvedMethod, resolvedSessionId)
            setReturnToForgeFlags(fromLibrary = false, fromWorkspace = false)
            if (incoming != null) {
                _uiState.update { it.copy(pendingForgeMaterial = incoming) }
            }
            setRoute(DistillRouteView.Forge(method = resolvedMethod, sessionId = resolvedSessionId))
        }
    }

    fun updateForgeSelection(method: String, sessionId: String?) {
        val normalized = normalizeForgeMethod(method)
        persistLastForgeSelection(normalized, sessionId)
        val nextRoute = DistillRouteView.Forge(method = normalized, sessionId = sessionId)
        _uiState.update { prev ->
            if (prev.route !is DistillRouteView.Forge) {
                prev
            } else if (prev.route == nextRoute) {
                prev
            } else {
                persistRouteToSavedState(nextRoute)
                prev.copy(route = nextRoute)
            }
        }
    }

    fun consumePendingForgeMaterial(nonce: Long) {
        _uiState.update { prev ->
            if (prev.pendingForgeMaterial?.nonce == nonce) prev.copy(pendingForgeMaterial = null) else prev
        }
    }

    fun openLibrary(fromForge: Boolean = false) {
        explicitLibraryRequested = true
        initialRouteResolved = true
        val keepReturnToForge = fromForge ||
            (_uiState.value.route is DistillRouteView.Forge) ||
            (_uiState.value.route is DistillRouteView.Workspace && _uiState.value.returnToForgeFromLibrary)
        runAfterFlushingCurrentDraft {
            setReturnToForgeFlags(fromLibrary = keepReturnToForge, fromWorkspace = false)
            setRoute(DistillRouteView.Library)
        }
    }

    fun openStyle(
        styleId: String,
        tab: DistillWorkspaceTab = DistillWorkspaceTab.STYLE,
        focusBlockIds: Set<String> = emptySet(),
        jobId: String? = null,
        fromForge: Boolean = false,
    ) {
        initialRouteResolved = true
        val cameFromForge = fromForge || _uiState.value.route is DistillRouteView.Forge
        runAfterFlushingCurrentDraft {
            setReturnToForgeFlags(
                fromLibrary = _uiState.value.returnToForgeFromLibrary,
                fromWorkspace = cameFromForge,
            )
            setRoute(
                DistillRouteView.Workspace(
                    styleId = styleId,
                    tab = tab,
                    draftId = styleId,
                    focusBlockIds = focusBlockIds,
                    jobId = jobId,
                )
            )
        }
    }

    fun openNewDraft(
        tab: DistillWorkspaceTab = DistillWorkspaceTab.SOURCE,
        fromForge: Boolean = false,
    ) {
        initialRouteResolved = true
        val cameFromForge = fromForge || _uiState.value.route is DistillRouteView.Forge
        runAfterFlushingCurrentDraft {
            setReturnToForgeFlags(
                fromLibrary = _uiState.value.returnToForgeFromLibrary,
                fromWorkspace = cameFromForge,
            )
            setRoute(newDraftWorkspaceRoute(tab))
        }
    }

    private fun setReturnToForgeFlags(fromLibrary: Boolean, fromWorkspace: Boolean) {
        savedStateHandle[KEY_RETURN_TO_FORGE_FROM_LIBRARY] = fromLibrary
        savedStateHandle[KEY_RETURN_TO_FORGE_FROM_WORKSPACE] = fromWorkspace
        _uiState.update {
            it.copy(
                returnToForgeFromLibrary = fromLibrary,
                returnToForgeFromWorkspace = fromWorkspace,
            )
        }
    }

    fun leaveWorkspace(onComplete: () -> Unit) {
        runAfterFlushingCurrentDraft(onComplete)
    }

    fun switchWorkspaceTab(
        tab: DistillWorkspaceTab,
        focusBlockIds: Set<String> = emptySet(),
    ) {
        val origin = _uiState.value.route as? DistillRouteView.Workspace ?: return
        if (origin.tab == tab && (tab != DistillWorkspaceTab.SOURCE || origin.focusBlockIds == focusBlockIds)) {
            return
        }
        val originDraftId = origin.draftId
        runAfterFlushingCurrentDraft {
            val latest = _uiState.value.route as? DistillRouteView.Workspace ?: return@runAfterFlushingCurrentDraft
            if (latest.draftId != originDraftId) return@runAfterFlushingCurrentDraft
            setRoute(
                latest.copy(
                    tab = tab,
                    focusBlockIds = if (tab == DistillWorkspaceTab.SOURCE) focusBlockIds else emptySet(),
                )
            )
        }
    }

    /**
     * Claims the persisted [styleId] for the current workspace draft only when it matches the
     * active workspace's [DistillRouteView.Workspace.draftId]. Late receipts from an earlier draft
     * are ignored so they can never hijack a newly opened draft or another style.
     */
    fun onDraftCreated(styleId: String) {
        if (styleId.isBlank()) return
        val cur = _uiState.value
        if (cur.route is DistillRouteView.Forge && cur.extractDraftId == styleId) {
            pendingCreatedStyleIds.add(styleId)
            persistExtractTarget(currentExtractGeneration, styleId, styleId, cur.extractJobId)
            extractStyleIdFlow.value = styleId
            _uiState.update { prev ->
                if (prev.extractDraftId != styleId) prev
                else prev.copy(extractStyleId = styleId)
            }
            return
        }
        _uiState.update { prev ->
            val current = prev.route as? DistillRouteView.Workspace ?: return@update prev
            if (current.draftId != styleId) return@update prev
            if (current.styleId == styleId) return@update prev
            val nextRoute = current.copy(styleId = styleId)
            persistRouteToSavedState(nextRoute)
            pendingCreatedStyleIds.add(styleId)
            prev.copy(
                route = nextRoute,
                draftId = styleId,
            )
        }
    }

    internal fun clearPickingAssistant() {
        savedStateHandle[KEY_PICKING_ASSISTANT_ID] = null
        savedStateHandle[KEY_PICKING_ENTRY_ID] = null
        _pickingForAssistant.value = null
    }

    fun clearTargetAssistant() {
        clearPickingAssistant()
        savedStateHandle[KEY_TARGET_ASSISTANT_ID] = null
        savedStateHandle[KEY_TARGET_ENTRY_ID] = null
        _uiState.update {
            it.copy(
                rememberedTargetAssistantId = null,
                rememberedTargetEntryId = null,
            )
        }
    }

    // ---- Library Filters, Layout & Scroll Anchors ----

    fun setSearchOpen(open: Boolean) {
        _uiState.update { prev ->
            if (!open && prev.searchQuery.isNotEmpty()) {
                searchQueryFlow.value = ""
                matchedSearchIds.value = null
                val next = prev.copy(searchOpen = false, searchQuery = "")
                next.copy(filteredStyles = computeFilteredStyles(next, null))
            } else {
                prev.copy(searchOpen = open)
            }
        }
    }

    fun setSearchQuery(query: String) {
        searchQueryFlow.value = query
        _uiState.update { prev ->
            val next = prev.copy(searchQuery = query)
            if (query.isBlank()) {
                matchedSearchIds.value = null
                next.copy(filteredStyles = computeFilteredStyles(next, null))
            } else {
                next.copy(filteredStyles = computeFilteredStyles(next, matchedSearchIds.value))
            }
        }
    }

    fun setFavoriteOnly(favoriteOnly: Boolean) {
        _uiState.update { prev ->
            val next = prev.copy(favoriteOnly = favoriteOnly)
            next.copy(filteredStyles = computeFilteredStyles(next, matchedSearchIds.value))
        }
    }

    fun setSelectedTag(tag: String?) {
        _uiState.update { prev ->
            val next = prev.copy(selectedTag = tag)
            next.copy(filteredStyles = computeFilteredStyles(next, matchedSearchIds.value))
        }
    }

    fun setBrowseView(view: DistillBrowseView) {
        _uiState.update { prev ->
            val next = prev.copy(browseView = view)
            next.copy(filteredStyles = computeFilteredStyles(next, matchedSearchIds.value))
        }
    }

    fun resetFilters() {
        searchQueryFlow.value = ""
        matchedSearchIds.value = null
        _uiState.update { prev ->
            val next = prev.copy(
                searchOpen = false,
                searchQuery = "",
                favoriteOnly = false,
                selectedTag = null,
                browseView = DistillBrowseView.Summary,
            )
            next.copy(filteredStyles = computeFilteredStyles(next, null))
        }
    }

    fun setSort(sort: DistillLibrarySort) {
        prefs.edit().putString(PREF_SORT, sort.name).apply()
        _uiState.update { prev ->
            val next = prev.copy(sort = sort)
            next.copy(filteredStyles = computeFilteredStyles(next, matchedSearchIds.value))
        }
    }

    fun toggleLayout(anchor: DistillScrollAnchor?) {
        val prevLayout = _uiState.value.layout
        val nextLayout = if (prevLayout == DistillLibraryLayout.MASONRY) {
            DistillLibraryLayout.SINGLE
        } else {
            DistillLibraryLayout.MASONRY
        }
        prefs.edit().putInt(PREF_LAYOUT_COLUMNS, nextLayout.columns).apply()
        val targetAnchor = anchor ?: lastScrollAnchor ?: _uiState.value.scrollAnchor
        if (targetAnchor != null) {
            lastScrollAnchor = targetAnchor
        }
        _uiState.update { it.copy(layout = nextLayout) }
        if (targetAnchor != null) {
            _events.tryEmit(DistillUiEvent.ScrollLibraryTo(targetAnchor.styleId, targetAnchor.offsetPx))
        }
        viewModelScope.launch {
            configWriteMutex.withLock {
                val base = _uiState.value.config.copy(mobileLibraryColumns = prevLayout.columns)
                runCatching {
                    repository.updateConfig(
                        base = base,
                        patch = DistillConfigPatch(mobileLibraryColumns = nextLayout.columns),
                        forceOverwriteFields = setOf("mobileLibraryColumns"),
                    )
                }
            }
        }
    }

    fun onScrollAnchorChanged(anchor: DistillScrollAnchor) {
        updateScrollAnchorQuiet(anchor)
    }

    fun toggleCardExpanded(styleId: String) {
        _uiState.update { prev ->
            val next = if (styleId in prev.expandedCardIds) {
                prev.expandedCardIds - styleId
            } else {
                prev.expandedCardIds + styleId
            }
            prev.copy(expandedCardIds = next)
        }
    }

    // ---- Reader Sheet ----

    fun openReader(styleId: String, anchor: DistillScrollAnchor?) {
        savedStateHandle[KEY_READER_STYLE_ID] = styleId
        savedStateHandle[KEY_READER_EXPANDED] = false
        savedStateHandle[KEY_READER_FULL_STYLE] = false
        val resolvedAnchor = anchor ?: lastScrollAnchor ?: _uiState.value.scrollAnchor
        if (resolvedAnchor != null) {
            lastScrollAnchor = resolvedAnchor
        }
        _uiState.update { prev ->
            prev.copy(
                readerStyleId = styleId,
                readerExpanded = false,
                readerFullStyle = false,
                preReaderAnchor = resolvedAnchor,
            )
        }
    }

    fun setReaderActiveStyle(styleId: String) {
        savedStateHandle[KEY_READER_STYLE_ID] = styleId
        _uiState.update { it.copy(readerStyleId = styleId) }
    }

    fun setReaderExpanded(expanded: Boolean) {
        savedStateHandle[KEY_READER_EXPANDED] = expanded
        _uiState.update { it.copy(readerExpanded = expanded) }
    }

    fun setReaderFullStyle(fullStyle: Boolean) {
        savedStateHandle[KEY_READER_FULL_STYLE] = fullStyle
        _uiState.update { it.copy(readerFullStyle = fullStyle) }
    }

    fun closeReader() {
        val restoreAnchor = _uiState.value.preReaderAnchor
        savedStateHandle[KEY_READER_STYLE_ID] = null
        savedStateHandle[KEY_READER_EXPANDED] = false
        savedStateHandle[KEY_READER_FULL_STYLE] = false
        _uiState.update {
            it.copy(
                readerStyleId = null,
                readerExpanded = false,
                readerFullStyle = false,
                preReaderAnchor = null,
            )
        }
        if (restoreAnchor != null) {
            _events.tryEmit(DistillUiEvent.ScrollLibraryTo(restoreAnchor.styleId, restoreAnchor.offsetPx))
        }
    }

    suspend fun loadFullBlocks(styleId: String): List<DistillBlock> = repository.getStyleBlocks(styleId)

    // ---- Metadata & Vertical Cover Sheet ----

    fun openMetadata(style: DistillStyleSummary) {
        metadataOpenEpoch.incrementAndGet()
        coverStore.releaseRetained(coverDraftPinOwner)
        val primaryMeta = style.sourceMeta.firstOrNull()
        _uiState.update {
            it.copy(
                metadataDraft = DistillMetadataDraft(
                    styleId = style.id,
                    revision = style.revision,
                    originalName = style.name,
                    originalSummary = style.summary,
                    originalSourceMeta = style.sourceMeta,
                    originalSourceWork = primaryMeta?.workTitle.orEmpty(),
                    originalAuthor = primaryMeta?.author.orEmpty(),
                    originalTags = style.tags,
                    originalCoverId = style.coverId,
                    name = style.name,
                    summary = style.summary,
                    sourceWork = primaryMeta?.workTitle.orEmpty(),
                    author = primaryMeta?.author.orEmpty(),
                    tagsInput = style.tags.joinToString(", "),
                    coverId = style.coverId,
                )
            )
        }
    }

    fun openMetadataById(styleId: String) {
        val existing = _uiState.value.styles.firstOrNull { it.id == styleId }
        if (existing != null) {
            openMetadata(existing)
            return
        }
        val expectedEpoch = metadataOpenEpoch.incrementAndGet()
        coverStore.releaseRetained(coverDraftPinOwner)
        viewModelScope.launch {
            val detail = runCatching {
                repository.getStyleDetail(styleId, includeSourceText = false)
            }.getOrNull() ?: return@launch
            if (metadataOpenEpoch.get() != expectedEpoch) return@launch
            val primaryMeta = detail.sourceMeta.firstOrNull()
            _uiState.update {
                it.copy(
                    metadataDraft = DistillMetadataDraft(
                        styleId = detail.id,
                        revision = detail.revision,
                        originalName = detail.name,
                        originalSummary = detail.summary,
                        originalSourceMeta = detail.sourceMeta,
                        originalSourceWork = primaryMeta?.workTitle.orEmpty(),
                        originalAuthor = primaryMeta?.author.orEmpty(),
                        originalTags = detail.tags,
                        originalCoverId = detail.coverId,
                        name = detail.name,
                        summary = detail.summary,
                        sourceWork = primaryMeta?.workTitle.orEmpty(),
                        author = primaryMeta?.author.orEmpty(),
                        tagsInput = detail.tags.joinToString(", "),
                        coverId = detail.coverId,
                    )
                )
            }
        }
    }

    fun updateMetadataDraft(draft: DistillMetadataDraft) {
        _uiState.update { prev ->
            val current = prev.metadataDraft ?: return@update prev
            if (current.styleId != draft.styleId) return@update prev
            prev.copy(
                metadataDraft = draft.copy(
                    saving = current.saving,
                    uploadingCover = current.uploadingCover,
                    pendingOperationId = null,
                    conflicts = current.conflicts,
                    latestStyle = current.latestStyle,
                )
            )
        }
    }

    fun pickCoverFromUri(uri: Uri) {
        val current = _uiState.value.metadataDraft ?: return
        if (current.uploadingCover) return
        val targetStyleId = current.styleId
        _uiState.update { prev ->
            if (prev.metadataDraft?.styleId != targetStyleId) return@update prev
            prev.copy(metadataDraft = prev.metadataDraft.copy(uploadingCover = true))
        }
        viewModelScope.launch {
            try {
                val published = coverStore.saveCoverFromUri(uri, ownerPin = coverDraftPinOwner)
                var applied = false
                _uiState.update { prev ->
                    val active = prev.metadataDraft
                    if (active == null || active.styleId != targetStyleId) return@update prev
                    applied = true
                    prev.copy(
                        metadataDraft = active.copy(
                            coverId = published.coverId,
                            uploadingCover = false,
                            pendingOperationId = null,
                        )
                    )
                }
                if (applied) {
                    coverStore.retainCovers(coverDraftPinOwner, setOf(published.coverId))
                } else {
                    coverStore.releaseRetained(coverDraftPinOwner)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: InvalidDistillCoverException) {
                _uiState.update { prev ->
                    if (prev.metadataDraft?.styleId != targetStyleId) return@update prev
                    prev.copy(metadataDraft = prev.metadataDraft.copy(uploadingCover = false))
                }
                showMessage(context.getString(R.string.distill_cover_save_failed), isError = true)
            } catch (_: Exception) {
                _uiState.update { prev ->
                    if (prev.metadataDraft?.styleId != targetStyleId) return@update prev
                    prev.copy(metadataDraft = prev.metadataDraft.copy(uploadingCover = false))
                }
                showMessage(context.getString(R.string.distill_cover_save_failed), isError = true)
            }
        }
    }

    fun removeDraftCover() {
        _uiState.update { prev ->
            prev.copy(
                metadataDraft = prev.metadataDraft?.copy(
                    coverId = null,
                    pendingOperationId = null,
                )
            )
        }
    }

    fun saveMetadataDraft(forceOverwriteFields: Set<String> = emptySet()) {
        val draft = _uiState.value.metadataDraft ?: return
        if (draft.saving || draft.uploadingCover) return
        val targetStyleId = draft.styleId
        val opId = if (forceOverwriteFields.isNotEmpty()) {
            Uuid.random().toString()
        } else {
            draft.pendingOperationId ?: Uuid.random().toString()
        }
        _uiState.update { prev ->
            if (prev.metadataDraft?.styleId != targetStyleId) return@update prev
            prev.copy(
                metadataDraft = prev.metadataDraft.copy(
                    saving = true,
                    pendingOperationId = opId,
                )
            )
        }
        viewModelScope.launch {
            try {
                val trimmedName = draft.name.trim()
                val trimmedSummary = draft.summary.trim()
                val nextTags = parseDistillTagsInput(draft.tagsInput)
                val nextMeta = buildNextSourceMeta(draft)
                val latest = draft.latestStyle
                val patch = DistillMetadataPatch(
                    name = if (
                        trimmedName != draft.originalName ||
                        ("name" in forceOverwriteFields && latest != null && trimmedName != latest.name)
                    ) {
                        DistillFieldChange(draft.originalName, trimmedName)
                    } else null,
                    summary = if (
                        trimmedSummary != draft.originalSummary ||
                        ("summary" in forceOverwriteFields && latest != null && trimmedSummary != latest.summary)
                    ) {
                        DistillFieldChange(draft.originalSummary, trimmedSummary)
                    } else null,
                    sourceMeta = if (
                        nextMeta != draft.originalSourceMeta ||
                        ("sourceMeta" in forceOverwriteFields && latest != null && nextMeta != latest.sourceMeta)
                    ) {
                        DistillFieldChange(draft.originalSourceMeta, nextMeta)
                    } else null,
                    tags = if (
                        nextTags != draft.originalTags ||
                        ("tags" in forceOverwriteFields && latest != null && nextTags != latest.tags)
                    ) {
                        DistillFieldChange(draft.originalTags, nextTags)
                    } else null,
                    coverId = if (
                        draft.coverId != draft.originalCoverId ||
                        ("coverId" in forceOverwriteFields && latest != null && draft.coverId != latest.coverId)
                    ) {
                        DistillFieldChange(draft.originalCoverId, draft.coverId)
                    } else null,
                )
                val hasChanges = patch.name != null ||
                    patch.summary != null ||
                    patch.sourceMeta != null ||
                    patch.tags != null ||
                    patch.coverId != null
                if (!hasChanges) {
                    if (draft.hasConflicts) {
                        _uiState.update { prev ->
                            if (prev.metadataDraft?.styleId != targetStyleId) return@update prev
                            prev.copy(metadataDraft = prev.metadataDraft.copy(saving = false))
                        }
                    } else {
                        coverStore.releaseRetained(coverDraftPinOwner)
                        _uiState.update { prev ->
                            if (prev.metadataDraft?.styleId == targetStyleId) prev.copy(metadataDraft = null) else prev
                        }
                    }
                    return@launch
                }
                val result = draftMutex(targetStyleId).withLock {
                    repository.updateStyle(
                        DistillStyleUpdateRequest(
                            operationId = opId,
                            styleId = targetStyleId,
                            baseRevision = draft.revision,
                            metadataPatch = patch,
                            forceOverwriteFields = forceOverwriteFields,
                        )
                    )
                }
                when (result) {
                    is DistillStyleUpdateResult.Applied -> {
                        coverStore.releaseRetained(coverDraftPinOwner)
                        _uiState.update { prev ->
                            if (prev.metadataDraft?.styleId == targetStyleId) prev.copy(metadataDraft = null) else prev
                        }
                        showMessage(context.getString(R.string.distill_saved))
                    }
                    is DistillStyleUpdateResult.PartialConflict -> {
                        val appliedSet = result.appliedFields.toSet()
                        val mergedConflicts = LinkedHashMap<String, DistillFieldConflict>()
                        for (existingConflict in draft.conflicts) {
                            if (existingConflict.field !in appliedSet) {
                                mergedConflicts[existingConflict.field] = existingConflict
                            }
                        }
                        for (incoming in result.fieldConflicts) {
                            mergedConflicts[incoming.field] = incoming
                        }
                        val nextConflicts = mergedConflicts.values.toList()
                        val conflictedNames = mergedConflicts.keys
                        val server = result.style
                        val serverPrimaryMeta = server.sourceMeta.firstOrNull()
                        var retainCoverId: String? = null
                        _uiState.update { prev ->
                            val active = prev.metadataDraft
                            if (active == null || active.styleId != targetStyleId) return@update prev
                            val nameResolved = "name" !in conflictedNames
                            val summaryResolved = "summary" !in conflictedNames
                            val sourceMetaResolved = "sourceMeta" !in conflictedNames
                            val tagsResolved = "tags" !in conflictedNames
                            val coverResolved = "coverId" !in conflictedNames

                            val nextOriginalName = if (nameResolved) server.name else active.originalName
                            val nextName = if (nameResolved && active.name.trim() == active.originalName) {
                                server.name
                            } else active.name

                            val nextOriginalSummary = if (summaryResolved) server.summary else active.originalSummary
                            val nextSummary = if (summaryResolved && active.summary.trim() == active.originalSummary) {
                                server.summary
                            } else active.summary

                            val nextOriginalSourceMeta = if (sourceMetaResolved) server.sourceMeta else active.originalSourceMeta
                            val nextOriginalSourceWork = if (sourceMetaResolved) {
                                serverPrimaryMeta?.workTitle.orEmpty()
                            } else active.originalSourceWork
                            val nextOriginalAuthor = if (sourceMetaResolved) {
                                serverPrimaryMeta?.author.orEmpty()
                            } else active.originalAuthor
                            val sourceMetaUntouched = active.sourceWork.trim() == active.originalSourceWork.trim() &&
                                active.author.trim() == active.originalAuthor.trim()
                            val nextSourceWork = if (sourceMetaResolved && sourceMetaUntouched) {
                                serverPrimaryMeta?.workTitle.orEmpty()
                            } else active.sourceWork
                            val nextAuthor = if (sourceMetaResolved && sourceMetaUntouched) {
                                serverPrimaryMeta?.author.orEmpty()
                            } else active.author

                            val nextOriginalTags = if (tagsResolved) server.tags else active.originalTags
                            val nextTagsInput = if (tagsResolved && parseDistillTagsInput(active.tagsInput) == active.originalTags) {
                                server.tags.joinToString(", ")
                            } else active.tagsInput

                            val nextOriginalCoverId = if (coverResolved) server.coverId else active.originalCoverId
                            val nextCoverId = if (coverResolved && active.coverId == active.originalCoverId) {
                                server.coverId
                            } else active.coverId

                            retainCoverId = nextCoverId?.takeIf { it != server.coverId }

                            prev.copy(
                                metadataDraft = active.copy(
                                    revision = server.revision,
                                    originalName = nextOriginalName,
                                    originalSummary = nextOriginalSummary,
                                    originalSourceMeta = nextOriginalSourceMeta,
                                    originalSourceWork = nextOriginalSourceWork,
                                    originalAuthor = nextOriginalAuthor,
                                    originalTags = nextOriginalTags,
                                    originalCoverId = nextOriginalCoverId,
                                    name = nextName,
                                    summary = nextSummary,
                                    sourceWork = nextSourceWork,
                                    author = nextAuthor,
                                    tagsInput = nextTagsInput,
                                    coverId = nextCoverId,
                                    saving = false,
                                    pendingOperationId = null,
                                    conflicts = nextConflicts,
                                    latestStyle = server,
                                )
                            )
                        }
                        if (retainCoverId != null) {
                            coverStore.retainCovers(coverDraftPinOwner, setOf(retainCoverId!!))
                        } else {
                            coverStore.releaseRetained(coverDraftPinOwner)
                        }
                        showMessage(context.getString(R.string.distill_conflict_title), isError = true)
                    }
                    is DistillStyleUpdateResult.NotFound -> {
                        coverStore.releaseRetained(coverDraftPinOwner)
                        _uiState.update { prev ->
                            if (prev.metadataDraft?.styleId == targetStyleId) prev.copy(metadataDraft = null) else prev
                        }
                        showMessage(context.getString(R.string.distill_save_failed), isError = true)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                _uiState.update { prev ->
                    if (prev.metadataDraft?.styleId != targetStyleId) return@update prev
                    prev.copy(metadataDraft = prev.metadataDraft.copy(saving = false))
                }
                showMessage(context.getString(R.string.distill_save_failed), isError = true)
            }
        }
    }

    fun resolveMetadataConflictKeepMine() {
        val draft = _uiState.value.metadataDraft ?: return
        if (!draft.hasConflicts || draft.saving || draft.uploadingCover) return
        saveMetadataDraft(forceOverwriteFields = draft.conflictedFieldNames)
    }

    fun resolveMetadataConflictKeepLatest() {
        val draft = _uiState.value.metadataDraft ?: return
        val latest = draft.latestStyle ?: return
        if (draft.saving) return
        val conflicted = draft.conflictedFieldNames
        val primaryMeta = latest.sourceMeta.firstOrNull()
        var retainCoverId: String? = null
        _uiState.update { prev ->
            val active = prev.metadataDraft
            if (active == null || active.styleId != draft.styleId) return@update prev
            val nextCoverId = if ("coverId" in conflicted) latest.coverId else active.coverId
            retainCoverId = nextCoverId?.takeIf { it != latest.coverId }
            prev.copy(
                metadataDraft = active.copy(
                    revision = latest.revision,
                    originalName = if ("name" in conflicted) latest.name else active.originalName,
                    name = if ("name" in conflicted) latest.name else active.name,
                    originalSummary = if ("summary" in conflicted) latest.summary else active.originalSummary,
                    summary = if ("summary" in conflicted) latest.summary else active.summary,
                    originalSourceMeta = if ("sourceMeta" in conflicted) latest.sourceMeta else active.originalSourceMeta,
                    originalSourceWork = if ("sourceMeta" in conflicted) primaryMeta?.workTitle.orEmpty() else active.originalSourceWork,
                    originalAuthor = if ("sourceMeta" in conflicted) primaryMeta?.author.orEmpty() else active.originalAuthor,
                    sourceWork = if ("sourceMeta" in conflicted) primaryMeta?.workTitle.orEmpty() else active.sourceWork,
                    author = if ("sourceMeta" in conflicted) primaryMeta?.author.orEmpty() else active.author,
                    originalTags = if ("tags" in conflicted) latest.tags else active.originalTags,
                    tagsInput = if ("tags" in conflicted) latest.tags.joinToString(", ") else active.tagsInput,
                    originalCoverId = if ("coverId" in conflicted) latest.coverId else active.originalCoverId,
                    coverId = nextCoverId,
                    pendingOperationId = null,
                    conflicts = emptyList(),
                    latestStyle = null,
                )
            )
        }
        if (retainCoverId != null) {
            coverStore.retainCovers(coverDraftPinOwner, setOf(retainCoverId!!))
        } else {
            coverStore.releaseRetained(coverDraftPinOwner)
        }
    }

    fun dismissMetadataDraft() {
        metadataOpenEpoch.incrementAndGet()
        coverStore.releaseRetained(coverDraftPinOwner)
        _uiState.update { it.copy(metadataDraft = null) }
    }

    fun resolveCoverFile(coverId: String?): File? = coverStore.resolveCoverFile(coverId)

    // ---- Library Card Actions ----

    fun toggleFavorite(styleId: String) {
        viewModelScope.launch {
            runCatching { repository.toggleFavorite(styleId) }
        }
    }

    fun duplicateStyle(styleId: String) {
        viewModelScope.launch {
            val untitled = context.getString(R.string.distill_untitled)
            val created = runCatching {
                repository.duplicateStyle(
                    styleId = styleId,
                    copyName = { original ->
                        context.getString(R.string.distill_template_duplicate_name, original.ifBlank { untitled })
                    },
                )
            }.getOrNull()
            if (created != null) {
                showMessage(context.getString(R.string.distill_duplicated_toast, created.name.ifBlank { untitled }))
            } else {
                showMessage(context.getString(R.string.distill_save_failed), isError = true)
            }
        }
    }

    fun copyStyleText(style: DistillStyleSummary, view: DistillBrowseView) {
        viewModelScope.launch {
            val detail = runCatching {
                repository.getStyleDetail(style.id, includeSourceText = false)
            }.getOrNull() ?: return@launch
            val outputFormat = detail.outputFormat
                ?: detail.templateSnapshot?.outputFormat
                ?: _uiState.value.config.defaultOutputFormat
            val text = when (view) {
                DistillBrowseView.Summary -> {
                    val rendered = DistillFormatRenderer.renderAssistantPreview(
                        blocks = detail.blocks.map { it.toFormatInput() },
                        outputFormat = outputFormat,
                        isSample = false,
                        includeDisabled = false,
                        includeEmpty = false,
                    )
                    rendered.combinedText.ifBlank {
                        detail.effectiveSummary.ifBlank { detail.summary }
                    }
                }
                is DistillBrowseView.BuiltInBlock -> {
                    detail.blocks.firstOrNull { it.key == view.key && it.content.isNotBlank() }?.content.orEmpty()
                }
                is DistillBrowseView.CustomBlock -> {
                    detail.blocks.firstOrNull { it.id == view.blockId && it.content.isNotBlank() }?.content.orEmpty()
                }
            }
            if (text.isNotBlank()) {
                copyPlainText(text)
            }
        }
    }

    fun copyPlainText(text: String) {
        if (text.isEmpty()) return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.distill_title), text))
        showMessage(context.getString(R.string.distill_copied_toast))
    }

    private data class PublicationDecision(
        val confirmed: Boolean,
        val resolutions: Map<String, DistillPublicationPreview.Resolution> = emptyMap(),
    )

    private val pendingPublication = MutableStateFlow<DistillPublicationPreview?>(null)
    internal val publicationPreview = pendingPublication.asStateFlow()
    private val _publicationConflicts = MutableStateFlow<List<DistillPublicationConflict>>(emptyList())
    internal val publicationConflicts = _publicationConflicts.asStateFlow()
    private val publicationReview = Mutex()
    private var publicationAnswer: CompletableDeferred<PublicationDecision>? = null

    internal fun answerPublication(
        confirmed: Boolean,
        resolutions: Map<String, DistillPublicationPreview.Resolution> = emptyMap(),
    ) {
        publicationAnswer?.complete(PublicationDecision(confirmed, resolutions))
    }

    fun refreshPublicationConflicts(styleId: String? = null) {
        viewModelScope.launch {
            val list = runCatching { repository.listPublicationConflicts(styleId) }.getOrDefault(emptyList())
            _publicationConflicts.value = list
        }
    }

    fun dismissPublicationConflict(operationId: String, styleId: String? = null) {
        viewModelScope.launch {
            val ok = runCatching { repository.dismissPublicationConflict(operationId) }.getOrDefault(false)
            if (ok) {
                refreshPublicationConflicts(styleId)
            } else {
                showMessage(context.getString(R.string.distill_save_failed), isError = true)
            }
        }
    }

    private suspend fun <T> reviewPublication(
        write: suspend (String?, Map<String, DistillPublicationPreview.Resolution>) -> T,
    ): T {
        var fingerprint: String? = null
        var resolutions: Map<String, DistillPublicationPreview.Resolution> = emptyMap()
        while (true) {
            try {
                return write(fingerprint, resolutions).also { refreshPublicationConflicts() }
            } catch (required: DistillPublicationRequired) {
                publicationReview.withLock {
                    val decision = CompletableDeferred<PublicationDecision>()
                    publicationAnswer = decision
                    pendingPublication.value = required.preview
                    try {
                        val answer = decision.await()
                        if (!answer.confirmed) throw CancellationException("Publication cancelled")
                        fingerprint = required.preview.fingerprint
                        resolutions = answer.resolutions
                    } finally {
                        pendingPublication.value = null
                        publicationAnswer = null
                    }
                }
            }
        }
    }

    suspend fun finalizeMergeSources(sources: List<DistillMergeSourceSpec>): Boolean {
        if (sources.isEmpty()) return false
        return try {
            for (spec in sources) {
                val detail = repository.getStyleDetail(spec.styleId, includeSourceText = false) ?: return false
                val alreadyCovered = when {
                    !detail.finalizedVersionId.isNullOrBlank() -> true
                    spec.blockIds != null -> spec.blockIds.all { it in detail.finalizedBlockVersions }
                    else -> detail.finalizedBlockVersions.isNotEmpty()
                }
                if (alreadyCovered) continue
                val res = finalizeStyle(detail, spec.blockIds)
                if (res !is DistillFinalizeResult.Finalized) {
                    showMessage(context.getString(R.string.distill_save_failed), isError = true)
                    return false
                }
            }
            showMessage(context.getString(R.string.distill_version_finalized_toast))
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            showMessage(context.getString(R.string.distill_save_failed), isError = true)
            false
        }
    }

    fun deleteStyle(styleId: String) {
        val styleName = _uiState.value.styles.firstOrNull { it.id == styleId }?.name
            ?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.distill_untitled)
        pendingCreatedStyleIds.remove(styleId)
        viewModelScope.launch {
            val result = try {
                reviewPublication { fp, resolutions ->
                    repository.softDeleteStyle(styleId, impactFingerprint = fp, resolutions = resolutions)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (result?.deleted == true) {
                showMessage(
                    text = context.getString(R.string.distill_deleted_toast, styleName),
                    isError = false,
                    undoLabel = context.getString(R.string.distill_undo),
                    onUndo = {
                        viewModelScope.launch {
                            val restored = runCatching {
                                repository.restoreSoftDeletedStyle(
                                    styleId = styleId,
                                    deleteOperationId = result.undoOperationId.takeIf { it.isNotBlank() },
                                )
                            }.getOrNull()
                            if (restored == null) {
                                showMessage(context.getString(R.string.distill_save_failed), isError = true)
                            }
                        }
                    },
                )
            } else {
                showMessage(context.getString(R.string.distill_save_failed), isError = true)
            }
        }
    }

    fun moveStyle(styleId: String, delta: Int) {
        val current = _uiState.value
        val list = current.filteredStyles
        val index = list.indexOfFirst { it.id == styleId }
        val target = index + delta
        if (index < 0 || target !in list.indices) return

        val allOrdered = if (current.sort == DistillLibrarySort.MANUAL_ORDER) {
            current.styles.sortedWith(compareBy<DistillStyleSummary> { it.manualOrder }.thenByDescending { it.updatedAt })
        } else {
            current.styles.sortedByDescending { it.updatedAt }
        }.map { it.id }.toMutableList()

        val idA = list[index].id
        val idB = list[target].id
        val posA = allOrdered.indexOf(idA)
        val posB = allOrdered.indexOf(idB)
        if (posA < 0 || posB < 0) return
        allOrdered[posA] = idB
        allOrdered[posB] = idA

        if (current.sort != DistillLibrarySort.MANUAL_ORDER) {
            setSort(DistillLibrarySort.MANUAL_ORDER)
        }
        viewModelScope.launch {
            runCatching { repository.reorderStyles(allOrdered) }
        }
    }

    fun openJob(item: DistillActiveJobItem) {
        openStyle(
            styleId = item.brief.styleId,
            tab = DistillWorkspaceTab.SOURCE,
            jobId = item.brief.jobId,
        )
    }

    // ---- Cross-Filter Multi-Select & Combined Style Save ----

    fun setMultiSelectActive(active: Boolean) {
        _uiState.update { prev ->
            prev.copy(
                multiSelectActive = active,
                selectedBlocks = if (active) prev.selectedBlocks else emptyList(),
            )
        }
    }

    fun toggleWholeStyleSelected(style: DistillStyleSummary) {
        val untitled = context.getString(R.string.distill_untitled)
        _uiState.update { prev ->
            val hasAnyForStyle = prev.selectedBlocks.any { it.styleId == style.id }
            val next = if (hasAnyForStyle) {
                prev.selectedBlocks.filterNot { it.styleId == style.id }
            } else {
                val additions = style.toSelectedBlocks(fallbackStyleName = untitled)
                val existingKeys = prev.selectedBlocks.mapTo(HashSet()) { it.selectionKey }
                prev.selectedBlocks + additions.filter { it.selectionKey !in existingKeys }
            }
            prev.copy(multiSelectActive = true, selectedBlocks = next)
        }
    }

    fun toggleSingleBlockSelected(style: DistillStyleSummary, blockId: String) {
        val block = style.blocks.firstOrNull { it.id == blockId } ?: return
        val untitled = context.getString(R.string.distill_untitled)
        val item = DistillSelectedBlock(
            styleId = style.id,
            styleName = style.name.ifBlank { untitled },
            blockId = block.id,
            blockKey = block.key,
            blockTitle = block.title,
        )
        _uiState.update { prev ->
            val exists = prev.selectedBlocks.any { it.selectionKey == item.selectionKey }
            val next = if (exists) {
                prev.selectedBlocks.filterNot { it.selectionKey == item.selectionKey }
            } else {
                prev.selectedBlocks + item
            }
            prev.copy(multiSelectActive = true, selectedBlocks = next)
        }
    }

    fun setStyleSelectedBlocks(style: DistillStyleSummary, blockIds: Set<String>) {
        val untitled = context.getString(R.string.distill_untitled)
        _uiState.update { prev ->
            val others = prev.selectedBlocks.filterNot { it.styleId == style.id }
            val additions = style.toSelectedBlocks(fallbackStyleName = untitled, blockIds = blockIds)
            prev.copy(multiSelectActive = true, selectedBlocks = others + additions)
        }
    }

    fun removeSelectedBlock(selectionKey: String) {
        _uiState.update { prev ->
            prev.copy(selectedBlocks = prev.selectedBlocks.filterNot { it.selectionKey == selectionKey })
        }
    }

    fun clearSelectedBlocks() {
        _uiState.update { it.copy(selectedBlocks = emptyList()) }
    }

    fun clearMultiSelectAfterFurnaceAdd() {
        if (_uiState.value.multiSelectActive || _uiState.value.selectedBlocks.isNotEmpty()) {
            _uiState.update { it.copy(multiSelectActive = false, selectedBlocks = emptyList()) }
        }
    }

    fun saveSelectedBlocksAsStyle(name: String) {
        val selected = _uiState.value.selectedBlocks
        if (selected.isEmpty()) return
        val trimmedName = name.trim().ifBlank { context.getString(R.string.distill_untitled) }
        viewModelScope.launch {
            val created = runCatching {
                repository.combineStyles(
                    name = trimmedName,
                    selections = selected.map { it.toCombineSelection() },
                )
            }.getOrNull()
            if (created != null) {
                pendingCreatedStyleIds.add(created.id)
                _uiState.update {
                    it.copy(
                        multiSelectActive = false,
                        selectedBlocks = emptyList(),
                    )
                }
                showMessage(context.getString(R.string.distill_multiselect_saved_toast, created.name))
                openStyle(created.id, DistillWorkspaceTab.STYLE)
            } else {
                showMessage(context.getString(R.string.distill_save_failed), isError = true)
            }
        }
    }

    // ---- Merge Sheet Handoff (G4) ----

    fun openMergeForStyle(styleId: String, preferFinalVersion: Boolean = false) {
        val cur = _uiState.value
        openMerge(
            DistillMergeRequest(
                sourceStyleId = styleId,
                targetAssistantId = cur.rememberedTargetAssistantId,
                targetEntryId = cur.rememberedTargetEntryId,
                preferFinalVersion = preferFinalVersion,
            )
        )
    }

    fun openMergeForSelectedBlocks() {
        val cur = _uiState.value
        if (cur.selectedBlocks.isEmpty()) return
        openMerge(
            DistillMergeRequest(
                selectedBlocks = cur.selectedBlocks,
                targetAssistantId = cur.rememberedTargetAssistantId,
                targetEntryId = cur.rememberedTargetEntryId,
            )
        )
    }

    fun openMerge(request: DistillMergeRequest) {
        val cur = _uiState.value
        val enriched = request.copy(
            targetAssistantId = request.targetAssistantId ?: cur.rememberedTargetAssistantId,
            targetEntryId = request.targetEntryId ?: cur.rememberedTargetEntryId,
        )
        _uiState.update { it.copy(mergeRequest = enriched) }
    }

    fun dismissMerge() {
        _uiState.update { it.copy(mergeRequest = null) }
    }

    fun onMergeApplied(result: DistillMergeApplyResult) {
        // D1's DistillMergeService persists lastMergeAssistantId atomically; G1 only clears UI selection.
        if (result.isSuccess) {
            clearPickingAssistant()
            if (_uiState.value.multiSelectActive) {
                _uiState.update { it.copy(multiSelectActive = false, selectedBlocks = emptyList()) }
            }
        }
    }

    // ---- Downstream Persistence Methods (G2 / G3) ----

    /**
     * Serializes first-time draft creation per [DistillCreateStyleRequest.styleId] (`draftId`).
     *
     * When the Source tab and Style tab both flush edits for the same fresh `draftId`, the first
     * write creates the Room row and the second write finds it already created and merges only its
     * own unwritten delta via [DistillRepository.updateStyle] — never merging duplicate keys,
     * never treating a conflicted create as success, and preserving concrete conflicts in state.
     */
    suspend fun createStyle(request: DistillCreateStyleRequest): DistillStyleDetail? {
        val targetId = request.styleId.trim().ifBlank { Uuid.random().toString() }
        val normalized = request.copy(styleId = targetId)
        return draftMutex(targetId).withLock {
            try {
                val created = repository.createStyle(normalized)
                pendingCreatedStyleIds.add(created.id)
                clearCreateConflict(targetId)
                created
            } catch (exists: DistillStyleAlreadyExistsException) {
                if (exists.deleted) {
                    null
                } else {
                    mergeDeferredCreateOntoExisting(targetId, normalized)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun updateStyle(request: DistillStyleUpdateRequest): DistillStyleUpdateResult =
        draftMutex(request.styleId).withLock {
            repository.updateStyle(request)
        }

    /**
     * Field-level compare-and-update for [DistillConfig] using the edit-start snapshot [base] and
     * minimal [patch]. Only mobile-owned settings fields are forwarded; D1 owns
     * `lastMergeAssistantId` and web owns `webLibraryColumns`.
     *
     * Passes through [DistillConfigUpdateResult.Applied] and
     * [DistillConfigUpdateResult.PartialConflict] untouched so callers distinguish conflicts from
     * I/O errors (`null`).
     */
    suspend fun saveConfig(
        base: DistillConfig,
        patch: DistillConfigPatch,
    ): DistillConfigUpdateResult? = configWriteMutex.withLock {
        val scopedPatch = patch.copy(
            updateLastMergeAssistantId = false,
            lastMergeAssistantId = null,
            webLibraryColumns = null,
        )
        try {
            repository.updateConfig(base = base, patch = scopedPatch)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    suspend fun setDefaultTemplate(
        base: DistillConfig,
        templateId: String,
    ): DistillConfigUpdateResult? = saveConfig(
        base = base,
        patch = DistillConfigPatch(defaultTemplateId = templateId),
    )

    suspend fun saveTemplate(request: DistillTemplateSaveRequest): DistillTemplateSaveResult =
        repository.saveUserTemplate(request)

    suspend fun deleteTemplate(templateId: String): Boolean =
        runCatching { repository.softDeleteUserTemplate(templateId) }.getOrDefault(false)

    suspend fun restoreDeletedTemplate(templateId: String): Boolean =
        runCatching { repository.restoreSoftDeletedUserTemplate(templateId) != null }.getOrDefault(false)

    suspend fun loadDraftRecovery(
        styleId: String,
        clientKey: String = DISTILL_MOBILE_EDITOR_CLIENT_KEY,
    ): DistillDraftRecovery? =
        runCatching { repository.getDraftRecovery(styleId, clientKey) }.getOrNull()

    suspend fun saveDraftRecovery(
        styleId: String,
        baseRevision: Long,
        pendingOpId: String?,
        payloadJson: String,
        clientKey: String = DISTILL_MOBILE_EDITOR_CLIENT_KEY,
    ) {
        runCatching {
            repository.saveDraftRecovery(
                DistillDraftRecovery(
                    styleId = styleId,
                    clientKey = clientKey,
                    baseRevision = baseRevision,
                    pendingOperationId = pendingOpId,
                    draftPayloadJson = payloadJson,
                )
            )
        }
    }

    suspend fun clearDraftRecovery(
        styleId: String,
        clientKey: String = DISTILL_MOBILE_EDITOR_CLIENT_KEY,
    ) {
        runCatching { repository.clearDraftRecovery(styleId, clientKey) }
    }

    suspend fun loadVersionDetail(versionId: String): DistillVersionDetail? =
        runCatching { repository.getVersionDetail(versionId) }.getOrNull()

    suspend fun saveNamedVersion(
        style: DistillStyleDetail,
        name: String,
    ): DistillVersionSummary? = draftMutex(style.id).withLock {
        repository.createVersion(
            styleId = style.id,
            name = name,
            kind = DistillVersionKind.MANUAL,
            baseRevision = style.revision,
        )?.summary
    }

    suspend fun finalizeStyle(
        style: DistillStyleDetail,
        blockIds: List<String>?,
    ): DistillFinalizeResult = reviewPublication { fingerprint, resolutions ->
        draftMutex(style.id).withLock {
            val requestedSet = blockIds?.filterTo(HashSet()) { it.isNotBlank() }.orEmpty()
            val baseBlockRevisions = if (requestedSet.isNotEmpty()) {
                style.blocks
                    .filter { it.id in requestedSet }
                    .associate { it.id to it.revision }
            } else {
                null
            }
            repository.finalizeStyle(
                impactFingerprint = fingerprint,
                resolutions = resolutions,
                styleId = style.id,
                blockIds = blockIds,
                baseRevision = style.revision,
                baseBlockRevisions = baseBlockRevisions,
            )
        }
    }

    suspend fun undoFinalizeStyle(
        finalized: DistillFinalizeResult.Finalized,
    ): DistillStyleDetail? = reviewPublication { fingerprint, resolutions ->
        draftMutex(finalized.style.id).withLock {
            repository.undoFinalizeStyle(
                impactFingerprint = fingerprint,
                resolutions = resolutions,
                styleId = finalized.style.id,
                previousFinalizedVersionId = finalized.previousFinalizedVersionId,
                previousFinalizedBlockVersions = finalized.previousFinalizedBlockVersions,
                baseRevision = finalized.style.revision,
                expectedFinalizedVersionId = finalized.style.finalizedVersionId,
                expectedFinalizedBlockVersions = finalized.style.finalizedBlockVersions,
            )
        }
    }

    suspend fun unfinalizeStyle(
        style: DistillStyleDetail,
    ): DistillStyleDetail? = reviewPublication { fingerprint, resolutions ->
        draftMutex(style.id).withLock {
            repository.unfinalizeStyle(
                impactFingerprint = fingerprint,
                resolutions = resolutions,
                styleId = style.id,
                baseRevision = style.revision,
                expectedFinalizedVersionId = style.finalizedVersionId,
                expectedFinalizedBlockVersions = style.finalizedBlockVersions,
            )
        }
    }

    suspend fun restoreVersion(
        style: DistillStyleDetail,
        versionId: String,
        blockIds: List<String>?,
    ): DistillRestoreResult = draftMutex(style.id).withLock {
        val requestedSet = blockIds?.filterTo(HashSet()) { it.isNotBlank() }.orEmpty()
        val baseBlockRevisions = if (requestedSet.isNotEmpty()) {
            val byId = style.blocks
                .filter { it.id in requestedSet }
                .associate { it.id to it.revision }
            if (byId.size == requestedSet.size) {
                byId
            } else {
                // Historical block IDs may match a current built-in block by unique semantic key;
                // use the confirmed snapshot's revisions directly without re-reading Room.
                style.blocks.associate { it.id to it.revision }
            }
        } else {
            null
        }
        repository.restoreVersion(
            styleId = style.id,
            versionId = versionId,
            blockIds = blockIds,
            baseRevision = style.revision,
            baseBlockRevisions = baseBlockRevisions,
        )
    }

    suspend fun duplicateFromVersion(styleId: String, versionId: String): DistillStyleDetail? {
        val untitled = context.getString(R.string.distill_untitled)
        return runCatching {
            repository.duplicateFromVersion(
                styleId = styleId,
                versionId = versionId,
                copyName = { original ->
                    context.getString(R.string.distill_template_duplicate_name, original.ifBlank { untitled })
                },
            )
        }.getOrNull()
    }

    suspend fun adoptCandidate(request: DistillAdoptCandidateRequest): DistillAdoptResult =
        repository.adoptCandidate(request)

    suspend fun updateCandidateItem(
        styleId: String,
        candidateId: String,
        itemId: String,
        targetBlockId: String? = null,
        updateTargetBlockId: Boolean = false,
        content: String? = null,
        discarded: Boolean? = null,
        expectedCandidateRevision: Long? = null,
        spanEdits: List<DistillCandidateTextSpanEdit>? = null,
        expandToWholeBlock: Boolean = false,
    ): DistillCandidate? = repository.updateCandidateItem(
        styleId = styleId,
        candidateId = candidateId,
        itemId = itemId,
        targetBlockId = targetBlockId,
        updateTargetBlockId = updateTargetBlockId,
        content = content,
        discarded = discarded,
        expectedCandidateRevision = expectedCandidateRevision,
        spanEdits = spanEdits,
        expandToWholeBlock = expandToWholeBlock,
    )

    suspend fun saveCandidateAsNewStyle(
        styleId: String,
        candidateId: String,
        itemIds: Set<String>? = null,
        newName: String? = null,
        expectedCandidateRevision: Long? = null,
        overrideContents: Map<String, String> = emptyMap(),
        includeBaseBlocks: Boolean = false,
    ): DistillStyleDetail? = repository.saveCandidateAsNewStyle(
        styleId = styleId,
        candidateId = candidateId,
        itemIds = itemIds,
        newName = newName,
        expectedCandidateRevision = expectedCandidateRevision,
        overrideContents = overrideContents,
        includeBaseBlocks = includeBaseBlocks,
    )

    suspend fun previewAdjustment(request: DistillAdjustmentStartRequest): DistillAdjustmentPreview =
        adjustmentService.previewAdjustment(request)

    suspend fun startAdjustment(request: DistillAdjustmentStartRequest): DistillAdjustmentStartResult =
        adjustmentService.startAdjustment(request)

    suspend fun stopAdjustment(workId: String): DistillAdjustmentControlResult =
        adjustmentService.stopWork(workId)

    suspend fun retryAdjustment(workId: String, nonStream: Boolean = false): DistillAdjustmentControlResult =
        adjustmentService.retryWork(workId, streamOverride = if (nonStream) false else null)

    suspend fun discardCandidate(styleId: String, candidateId: String) {
        runCatching { repository.discardCandidate(styleId, candidateId) }
    }

    fun resolveCreateConflictKeepMine() {
        val conflict = _uiState.value.createConflict ?: return
        if (conflict.resolving) return
        val draftId = conflict.draftId
        _uiState.update { prev ->
            if (prev.createConflict?.draftId != draftId) return@update prev
            prev.copy(createConflict = prev.createConflict.copy(resolving = true))
        }
        viewModelScope.launch {
            try {
                val appliedStyle = draftMutex(draftId).withLock {
                    val latest = repository.getStyleDetail(draftId, includeSourceText = true)
                        ?.takeIf { it.deletedAt == null }
                        ?: return@withLock null
                    val defaultConfig = if (_uiState.value.loaded) _uiState.value.config else repository.getConfig()
                    val allTemplates = if (_uiState.value.loaded && _uiState.value.templates.isNotEmpty()) {
                        _uiState.value.templates
                    } else {
                        withContext(Dispatchers.IO) {
                            templateLoader.listAllTemplates(repository.listUserTemplates())
                        }
                    }
                    val plan = buildDeferredDraftUpdate(
                        existing = latest,
                        request = conflict.request,
                        defaultConfig = defaultConfig,
                        allTemplates = allTemplates,
                    )
                    val forceFields = buildSet {
                        conflict.fieldConflicts.forEach { add(it.field) }
                        conflict.sourceConflicts.forEach {
                            add(it.field)
                            if (it.field == "selection") add("source.selection")
                        }
                    }
                    val forceBlockIds = conflict.blockConflicts.mapTo(HashSet()) { it.blockId }
                    val existingBlockIds = latest.blocks.mapTo(HashSet()) { it.id }
                    val basePatches = plan.updateRequest?.blockPatches.orEmpty().toMutableList()
                    val patchedIds = basePatches.mapTo(HashSet()) { it.blockId }
                    val addedIdMap = LinkedHashMap<String, String>()
                    for (bc in plan.preflightBlockConflicts) {
                        val proposed = bc.proposedBlock ?: continue
                        if (proposed.id !in existingBlockIds && proposed.id !in patchedIds) {
                            basePatches.add(
                                DistillBlockPatch(
                                    blockId = proposed.id,
                                    action = DistillBlockPatchAction.ADD,
                                    newBlock = proposed,
                                )
                            )
                            patchedIds.add(proposed.id)
                            addedIdMap[proposed.id] = proposed.id
                            forceBlockIds.add(proposed.id)
                        }
                    }
                    var nextMetadataPatch = plan.updateRequest?.metadataPatch
                    if ("selectedBlockIds" in forceFields &&
                        conflict.request.selectedBlockIds != null &&
                        nextMetadataPatch?.selectedBlockIds == null
                    ) {
                        val validNow = existingBlockIds + patchedIds
                        val remappedSelected = conflict.request.selectedBlockIds.mapNotNull { id ->
                            addedIdMap[id] ?: id.takeIf { it in validNow }
                        }.distinct()
                        if (remappedSelected.isNotEmpty()) {
                            nextMetadataPatch = (nextMetadataPatch ?: DistillMetadataPatch()).copy(
                                selectedBlockIds = DistillFieldChange(base = null, next = remappedSelected),
                            )
                        }
                    }
                    val updateReq = (plan.updateRequest ?: DistillStyleUpdateRequest(
                        operationId = Uuid.random().toString(),
                        styleId = latest.id,
                        baseRevision = latest.revision,
                    )).copy(
                        operationId = Uuid.random().toString(),
                        baseRevision = latest.revision,
                        metadataPatch = nextMetadataPatch,
                        blockPatches = basePatches,
                        forceOverwriteFields = forceFields,
                        forceOverwriteBlockIds = forceBlockIds,
                    )
                    when (val result = repository.updateStyle(updateReq)) {
                        is DistillStyleUpdateResult.Applied -> result.style
                        is DistillStyleUpdateResult.PartialConflict -> {
                            recordCreateConflict(
                                draftId = draftId,
                                request = conflict.request,
                                latestStyle = result.style,
                                appliedFields = result.appliedFields,
                                appliedBlockIds = result.appliedBlockIds,
                                fieldConflicts = result.fieldConflicts,
                                blockConflicts = result.blockConflicts,
                                sourceConflicts = result.sourceConflicts,
                            )
                            null
                        }
                        is DistillStyleUpdateResult.NotFound -> null
                    }
                }
                if (appliedStyle != null) {
                    pendingCreatedStyleIds.add(appliedStyle.id)
                    clearCreateConflict(draftId)
                    onDraftCreated(appliedStyle.id)
                    showMessage(context.getString(R.string.distill_saved))
                } else {
                    _uiState.update { prev ->
                        if (prev.createConflict?.draftId != draftId) return@update prev
                        prev.copy(createConflict = prev.createConflict.copy(resolving = false))
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                _uiState.update { prev ->
                    if (prev.createConflict?.draftId != draftId) return@update prev
                    prev.copy(createConflict = prev.createConflict.copy(resolving = false))
                }
                showMessage(context.getString(R.string.distill_save_failed), isError = true)
            }
        }
    }

    fun resolveCreateConflictKeepLatest() {
        val conflict = _uiState.value.createConflict ?: return
        if (conflict.resolving) return
        val draftId = conflict.draftId
        pendingCreatedStyleIds.add(draftId)
        clearCreateConflict(draftId)
        onDraftCreated(draftId)
    }

    fun resolveCreateConflictSaveAsCopy() {
        val conflict = _uiState.value.createConflict ?: return
        if (conflict.resolving) return
        val draftId = conflict.draftId
        _uiState.update { prev ->
            if (prev.createConflict?.draftId != draftId) return@update prev
            prev.copy(createConflict = prev.createConflict.copy(resolving = true))
        }
        viewModelScope.launch {
            try {
                val untitled = context.getString(R.string.distill_untitled)
                val req = conflict.request
                val copyIdMap = LinkedHashMap<String, String>(req.blocks.size)
                val freshBlocks = req.blocks.mapIndexed { idx, block ->
                    val newId = Uuid.random().toString()
                    copyIdMap[block.id] = newId
                    block.copy(id = newId, orderIndex = idx, revision = 1L)
                }
                val reboundSnapshot = req.templateSnapshot?.let { rebindTemplateSnapshot(it, copyIdMap) }
                val reboundSelected = req.selectedBlockIds?.map { copyIdMap[it] ?: it }?.distinct()
                val copyName = context.getString(
                    R.string.distill_template_duplicate_name,
                    req.name.ifBlank { untitled },
                )
                val created = repository.createStyle(
                    req.copy(
                        operationId = Uuid.random().toString(),
                        styleId = Uuid.random().toString(),
                        name = copyName,
                        sourceTitle = copyName,
                        blocks = freshBlocks,
                        templateSnapshot = reboundSnapshot,
                        selectedBlockIds = reboundSelected,
                    )
                )
                pendingCreatedStyleIds.add(created.id)
                clearCreateConflict(draftId)
                showMessage(context.getString(R.string.distill_duplicated_toast, created.name.ifBlank { untitled }))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                _uiState.update { prev ->
                    if (prev.createConflict?.draftId != draftId) return@update prev
                    prev.copy(createConflict = prev.createConflict.copy(resolving = false))
                }
                showMessage(context.getString(R.string.distill_save_failed), isError = true)
            }
        }
    }

    fun dismissCreateConflict() {
        _uiState.update { it.copy(createConflict = null) }
    }

    fun showMessage(
        text: String,
        isError: Boolean = false,
        undoLabel: String? = null,
        onUndo: (() -> Unit)? = null,
    ) {
        _events.tryEmit(
            DistillUiEvent.Message(
                text = text,
                isError = isError,
                undoLabel = undoLabel,
                onUndo = onUndo,
            )
        )
    }

    // ---- Helpers ----

    private fun draftMutex(id: String): Mutex =
        synchronized(draftWriteMutexes) { draftWriteMutexes.getOrPut(id) { Mutex() } }

    private data class DeferredDraftPlan(
        val updateRequest: DistillStyleUpdateRequest?,
        val preflightFieldConflicts: List<DistillFieldConflict> = emptyList(),
        val preflightBlockConflicts: List<DistillBlockConflict> = emptyList(),
        val preflightSourceConflicts: List<DistillSourceConflict> = emptyList(),
    ) {
        val hasPreflightConflicts: Boolean
            get() = preflightFieldConflicts.isNotEmpty() ||
                preflightBlockConflicts.isNotEmpty() ||
                preflightSourceConflicts.isNotEmpty()
    }

    private fun recordCreateConflict(
        draftId: String,
        request: DistillCreateStyleRequest,
        latestStyle: DistillStyleDetail,
        appliedFields: List<String>,
        appliedBlockIds: List<String>,
        fieldConflicts: List<DistillFieldConflict>,
        blockConflicts: List<DistillBlockConflict>,
        sourceConflicts: List<DistillSourceConflict>,
    ) {
        _uiState.update { prev ->
            prev.copy(
                createConflict = DistillCreateConflict(
                    draftId = draftId,
                    request = request,
                    latestStyle = latestStyle,
                    appliedFields = appliedFields,
                    appliedBlockIds = appliedBlockIds,
                    fieldConflicts = fieldConflicts,
                    blockConflicts = blockConflicts,
                    sourceConflicts = sourceConflicts,
                )
            )
        }
        showMessage(context.getString(R.string.distill_conflict_title), isError = true)
    }

    private fun clearCreateConflict(draftId: String) {
        _uiState.update { prev ->
            if (prev.createConflict?.draftId == draftId) prev.copy(createConflict = null) else prev
        }
    }

    private suspend fun mergeDeferredCreateOntoExisting(
        styleId: String,
        request: DistillCreateStyleRequest,
    ): DistillStyleDetail? {
        val existing = repository.getStyleDetail(styleId, includeSourceText = true)
            ?.takeIf { it.deletedAt == null }
            ?: return null
        val defaultConfig = if (_uiState.value.loaded) _uiState.value.config else repository.getConfig()
        val allTemplates = if (_uiState.value.loaded && _uiState.value.templates.isNotEmpty()) {
            _uiState.value.templates
        } else {
            withContext(Dispatchers.IO) {
                templateLoader.listAllTemplates(repository.listUserTemplates())
            }
        }
        val plan = buildDeferredDraftUpdate(
            existing = existing,
            request = request,
            defaultConfig = defaultConfig,
            allTemplates = allTemplates,
        )
        val updateResult = plan.updateRequest?.let { repository.updateStyle(it) }
        return when (updateResult) {
            null -> {
                if (plan.hasPreflightConflicts) {
                    recordCreateConflict(
                        draftId = styleId,
                        request = request,
                        latestStyle = existing,
                        appliedFields = emptyList(),
                        appliedBlockIds = emptyList(),
                        fieldConflicts = plan.preflightFieldConflicts,
                        blockConflicts = plan.preflightBlockConflicts,
                        sourceConflicts = plan.preflightSourceConflicts,
                    )
                    null
                } else {
                    clearCreateConflict(styleId)
                    existing
                }
            }
            is DistillStyleUpdateResult.Applied -> {
                if (plan.hasPreflightConflicts) {
                    recordCreateConflict(
                        draftId = styleId,
                        request = request,
                        latestStyle = updateResult.style,
                        appliedFields = updateResult.appliedFields,
                        appliedBlockIds = updateResult.appliedBlockIds,
                        fieldConflicts = plan.preflightFieldConflicts,
                        blockConflicts = plan.preflightBlockConflicts,
                        sourceConflicts = plan.preflightSourceConflicts,
                    )
                    null
                } else {
                    clearCreateConflict(styleId)
                    updateResult.style
                }
            }
            is DistillStyleUpdateResult.PartialConflict -> {
                recordCreateConflict(
                    draftId = styleId,
                    request = request,
                    latestStyle = updateResult.style,
                    appliedFields = updateResult.appliedFields,
                    appliedBlockIds = updateResult.appliedBlockIds,
                    fieldConflicts = plan.preflightFieldConflicts + updateResult.fieldConflicts,
                    blockConflicts = plan.preflightBlockConflicts + updateResult.blockConflicts,
                    sourceConflicts = plan.preflightSourceConflicts + updateResult.sourceConflicts,
                )
                null
            }
            is DistillStyleUpdateResult.NotFound -> null
        }
    }

    private fun buildDeferredDraftUpdate(
        existing: DistillStyleDetail,
        request: DistillCreateStyleRequest,
        defaultConfig: DistillConfig,
        allTemplates: List<DistillTemplate>,
    ): DeferredDraftPlan {
        val existingById = existing.blocks.associateBy { it.id }
        val existingKeyCounts = existing.blocks
            .mapNotNull { it.key?.takeIf(String::isNotBlank) }
            .groupingBy { it }
            .eachCount()
        val requestKeyCounts = request.blocks
            .mapNotNull { it.key?.takeIf(String::isNotBlank) }
            .groupingBy { it }
            .eachCount()
        val existingByUniqueKey = existing.blocks
            .filter { !it.key.isNullOrBlank() && existingKeyCounts[it.key] == 1 }
            .associateBy { it.key!! }

        val requestTemplateBaseline = allTemplates.firstOrNull { it.id == request.templateId }
            ?: existing.templateSnapshot?.takeIf { it.id == request.templateId }
        val reqSnap = request.templateSnapshot
        val exSnap = existing.templateSnapshot

        // Deterministic 1-to-1 template instantiation pairing (same template id + revision + slots)
        // so custom blocks and duplicate-key slots instantiated from the same template bind cleanly
        // without guessing by title or colliding duplicate keys.
        val templateSlotMap = LinkedHashMap<String, String>()
        val baseTplBlockByReqId = HashMap<String, DistillTemplateBlock>()
        if (reqSnap != null && requestTemplateBaseline != null &&
            reqSnap.id == requestTemplateBaseline.id &&
            reqSnap.blocks.size == requestTemplateBaseline.blocks.size &&
            reqSnap.blocks.indices.all { i ->
                val rb = reqSnap.blocks[i]
                val tb = requestTemplateBaseline.blocks[i]
                rb.key == tb.key && rb.mappedKey == tb.mappedKey && rb.prompt == tb.prompt
            }
        ) {
            reqSnap.blocks.indices.forEach { i ->
                baseTplBlockByReqId[reqSnap.blocks[i].id] = requestTemplateBaseline.blocks[i]
            }
        } else if (reqSnap != null) {
            reqSnap.blocks.forEach { rb -> baseTplBlockByReqId[rb.id] = rb }
        } else if (requestTemplateBaseline != null &&
            request.blocks.size == requestTemplateBaseline.blocks.size &&
            request.blocks.indices.all { i -> request.blocks[i].key == requestTemplateBaseline.blocks[i].key }
        ) {
            request.blocks.indices.forEach { i ->
                baseTplBlockByReqId[request.blocks[i].id] = requestTemplateBaseline.blocks[i]
            }
        }

        if (reqSnap != null && exSnap != null &&
            reqSnap.id == exSnap.id &&
            reqSnap.revision == exSnap.revision &&
            reqSnap.blocks.size == exSnap.blocks.size &&
            reqSnap.blocks.indices.all { i ->
                val rb = reqSnap.blocks[i]
                val eb = exSnap.blocks[i]
                rb.key == eb.key && rb.mappedKey == eb.mappedKey && rb.prompt == eb.prompt && eb.id in existingById
            }
        ) {
            reqSnap.blocks.indices.forEach { i ->
                templateSlotMap[reqSnap.blocks[i].id] = exSnap.blocks[i].id
            }
        } else if (reqSnap != null && exSnap == null &&
            existing.templateId == request.templateId &&
            requestTemplateBaseline != null &&
            existing.blocks.size == requestTemplateBaseline.blocks.size &&
            reqSnap.blocks.size == requestTemplateBaseline.blocks.size &&
            requestTemplateBaseline.blocks.indices.all { i ->
                val tb = requestTemplateBaseline.blocks[i]
                val eb = existing.blocks[i]
                eb.key == tb.key && eb.title == tb.title && eb.enabled == tb.enabled
            }
        ) {
            reqSnap.blocks.indices.forEach { i ->
                templateSlotMap[reqSnap.blocks[i].id] = existing.blocks[i].id
            }
        } else if (reqSnap == null && exSnap != null &&
            existing.templateId == request.templateId &&
            request.blocks.size == exSnap.blocks.size &&
            request.blocks.indices.all { i ->
                request.blocks[i].key == exSnap.blocks[i].key && exSnap.blocks[i].id in existingById
            }
        ) {
            request.blocks.indices.forEach { i ->
                templateSlotMap[request.blocks[i].id] = exSnap.blocks[i].id
            }
        }

        val requestedSelectedSet = request.selectedBlockIds?.toSet().orEmpty()
        val idRemap = HashMap<String, String>(request.blocks.size)
        val usedTargetIds = HashSet<String>(request.blocks.size)
        val addedBlockIds = HashSet<String>()
        val blockPatches = ArrayList<DistillBlockPatch>()
        val preflightFieldConflicts = ArrayList<DistillFieldConflict>()
        val preflightBlockConflicts = ArrayList<DistillBlockConflict>()
        val preflightSourceConflicts = ArrayList<DistillSourceConflict>()
        var lastMappedTargetId: String? = null

        for (reqBlock in request.blocks) {
            val baseTplBlock = baseTplBlockByReqId[reqBlock.id]
            val baseTitle = baseTplBlock?.title ?: reqBlock.key?.takeIf(String::isNotBlank)?.let(DistillBlockKey::defaultTitle)
            val baseEnabled = baseTplBlock?.enabled ?: true
            val baseFormatOverride = baseTplBlock?.formatOverride

            val hasTitleEdit = baseTitle != null && reqBlock.title != baseTitle
            val hasContentEdit = reqBlock.content.isNotEmpty()
            val hasEnabledEdit = reqBlock.enabled != baseEnabled
            val hasFormatEdit = reqBlock.formatOverride != baseFormatOverride
            val hasAnyEdit = hasContentEdit || hasTitleEdit || hasEnabledEdit || hasFormatEdit

            val candidateTarget = existingById[reqBlock.id]
                ?: templateSlotMap[reqBlock.id]?.let { existingById[it] }
                ?: reqBlock.key
                    ?.takeIf { it.isNotBlank() && existingKeyCounts[it] == 1 && requestKeyCounts[it] == 1 }
                    ?.let { existingByUniqueKey[it] }
            val target = candidateTarget?.takeIf { usedTargetIds.add(it.id) }

            if (target != null) {
                idRemap[reqBlock.id] = target.id
                lastMappedTargetId = target.id
                val titleChange = if (hasTitleEdit && reqBlock.title != target.title) {
                    DistillFieldChange(base = baseTitle!!, next = reqBlock.title)
                } else null
                val contentChange = if (hasContentEdit && reqBlock.content != target.content) {
                    DistillFieldChange(base = "", next = reqBlock.content)
                } else null
                val enabledChange = if (hasEnabledEdit && reqBlock.enabled != target.enabled) {
                    DistillFieldChange(base = baseEnabled, next = reqBlock.enabled)
                } else null
                val formatChange = if (hasFormatEdit && reqBlock.formatOverride != target.formatOverride) {
                    DistillFieldChange(base = baseFormatOverride, next = reqBlock.formatOverride)
                } else null
                if (titleChange != null || contentChange != null || enabledChange != null || formatChange != null) {
                    blockPatches.add(
                        DistillBlockPatch(
                            blockId = target.id,
                            action = DistillBlockPatchAction.UPDATE,
                            title = titleChange,
                            enabled = enabledChange,
                            content = contentChange,
                            formatOverride = formatChange,
                        )
                    )
                }
            } else {
                val key = reqBlock.key?.takeIf(String::isNotBlank)
                val isDuplicateOrExistingKey = key != null &&
                    ((existingKeyCounts[key] ?: 0) >= 1 || (requestKeyCounts[key] ?: 0) > 1)
                val isTemplateSlot = baseTplBlock != null
                when {
                    isDuplicateOrExistingKey -> {
                        if (hasAnyEdit || reqBlock.id in requestedSelectedSet) {
                            val competing = existing.blocks.firstOrNull { it.key == key }
                            preflightBlockConflicts.add(
                                DistillBlockConflict(
                                    blockId = reqBlock.id,
                                    kind = DistillBlockConflictKind.ALREADY_EXISTS,
                                    conflictedFields = listOfNotNull(
                                        "content".takeIf { hasContentEdit },
                                        "title".takeIf { hasTitleEdit },
                                        "enabled".takeIf { hasEnabledEdit },
                                        "formatOverride".takeIf { hasFormatEdit },
                                    ).ifEmpty { listOf("key") },
                                    baseBlock = baseTplBlock?.let {
                                        DistillBlock(
                                            id = reqBlock.id,
                                            key = it.key,
                                            title = it.title,
                                            content = "",
                                            enabled = it.enabled,
                                            formatOverride = it.formatOverride,
                                        )
                                    },
                                    currentBlock = competing,
                                    proposedBlock = reqBlock,
                                )
                            )
                        }
                    }
                    isTemplateSlot -> {
                        // Unmatched template slot (e.g. different template or custom template slot):
                        // do not silently duplicate or drop edited/selected blocks.
                        if (hasAnyEdit || reqBlock.id in requestedSelectedSet) {
                            preflightBlockConflicts.add(
                                DistillBlockConflict(
                                    blockId = reqBlock.id,
                                    kind = DistillBlockConflictKind.FIELD_CONFLICT,
                                    conflictedFields = listOfNotNull(
                                        "content".takeIf { hasContentEdit },
                                        "title".takeIf { hasTitleEdit },
                                        "enabled".takeIf { hasEnabledEdit },
                                        "formatOverride".takeIf { hasFormatEdit },
                                    ).ifEmpty { listOf("template") },
                                    baseBlock = baseTplBlock?.let {
                                        DistillBlock(
                                            id = reqBlock.id,
                                            key = it.key,
                                            title = it.title,
                                            content = "",
                                            enabled = it.enabled,
                                            formatOverride = it.formatOverride,
                                        )
                                    },
                                    currentBlock = null,
                                    proposedBlock = reqBlock,
                                )
                            )
                        }
                    }
                    else -> {
                        // User-added block outside the template baseline.
                        blockPatches.add(
                            DistillBlockPatch(
                                blockId = reqBlock.id,
                                action = DistillBlockPatchAction.ADD,
                                newBlock = reqBlock,
                                insertAfterBlockId = lastMappedTargetId,
                            )
                        )
                        idRemap[reqBlock.id] = reqBlock.id
                        addedBlockIds.add(reqBlock.id)
                        lastMappedTargetId = reqBlock.id
                    }
                }
            }
        }

        val validTargetBlockIds = existingById.keys + addedBlockIds
        val defaultTemplateId = defaultConfig.defaultTemplateId
        val defaultOutputFormat = defaultConfig.defaultOutputFormat

        var metaSelectedBlockIds: DistillFieldChange<List<String>?>? = null
        if (request.selectedBlockIds != null) {
            val mappedSelected = ArrayList<String>(request.selectedBlockIds.size)
            var hasUnmappedSelected = false
            for (rawId in request.selectedBlockIds) {
                val bound = idRemap[rawId] ?: rawId.takeIf { it in validTargetBlockIds }
                if (bound != null) {
                    mappedSelected.add(bound)
                } else {
                    hasUnmappedSelected = true
                }
            }
            if (hasUnmappedSelected) {
                preflightFieldConflicts.add(
                    DistillFieldConflict(
                        field = "selectedBlockIds",
                        baseJson = JsonInstant.encodeToString<List<String>?>(null),
                        currentJson = JsonInstant.encodeToString(existing.selectedBlockIds),
                        proposedJson = JsonInstant.encodeToString(request.selectedBlockIds),
                    )
                )
            } else {
                val deduped = mappedSelected.distinct()
                if (deduped != existing.selectedBlockIds) {
                    metaSelectedBlockIds = DistillFieldChange(base = null, next = deduped)
                }
            }
        }

        val reboundTemplateSnapshot = reqSnap?.let { rebindTemplateSnapshot(it, idRemap) }
        val snapshotAlignedToTarget = reboundTemplateSnapshot != null &&
            reboundTemplateSnapshot.blocks.all { it.id in validTargetBlockIds }

        val metaTemplateId = if (
            request.templateId.isNotBlank() &&
            request.templateId != existing.templateId &&
            request.templateId != defaultTemplateId
        ) {
            DistillFieldChange(base = defaultTemplateId, next = request.templateId)
        } else null

        var metaTemplateSnapshot: DistillFieldChange<DistillTemplate?>? = null
        if (reboundTemplateSnapshot != null) {
            when {
                existing.templateSnapshot == null -> {
                    if (snapshotAlignedToTarget) {
                        metaTemplateSnapshot = DistillFieldChange(base = null, next = reboundTemplateSnapshot)
                    } else if (request.templateId != defaultTemplateId) {
                        preflightFieldConflicts.add(
                            DistillFieldConflict(
                                field = "templateSnapshot",
                                baseJson = JsonInstant.encodeToString<DistillTemplate?>(null),
                                currentJson = JsonInstant.encodeToString<DistillTemplate?>(null),
                                proposedJson = JsonInstant.encodeToString<DistillTemplate?>(reboundTemplateSnapshot),
                            )
                        )
                    }
                }
                reboundTemplateSnapshot != existing.templateSnapshot -> {
                    val sameBoundTemplate = reboundTemplateSnapshot.id == existing.templateSnapshot.id &&
                        reboundTemplateSnapshot.revision == existing.templateSnapshot.revision &&
                        reboundTemplateSnapshot.generalPrompt == existing.templateSnapshot.generalPrompt &&
                        reboundTemplateSnapshot.blocks.size == existing.templateSnapshot.blocks.size &&
                        reboundTemplateSnapshot.blocks.indices.all { i ->
                            val rb = reboundTemplateSnapshot.blocks[i]
                            val eb = existing.templateSnapshot.blocks[i]
                            rb.id == eb.id && rb.key == eb.key && rb.prompt == eb.prompt
                        }
                    if (!sameBoundTemplate) {
                        val differentTemplateChoice = reboundTemplateSnapshot.id != existing.templateSnapshot.id &&
                            request.templateId != defaultTemplateId
                        val differentRevision = reboundTemplateSnapshot.id == existing.templateSnapshot.id &&
                            reboundTemplateSnapshot.revision != existing.templateSnapshot.revision
                        if (differentTemplateChoice || differentRevision) {
                            metaTemplateSnapshot = DistillFieldChange(base = null, next = reboundTemplateSnapshot)
                        }
                    }
                }
            }
        }

        val metaOutputFormat: DistillFieldChange<DistillOutputFormat?>? = when {
            request.outputFormat == null || request.outputFormat == existing.outputFormat -> null
            existing.outputFormat == null -> DistillFieldChange(base = null, next = request.outputFormat)
            request.outputFormat != defaultOutputFormat ->
                DistillFieldChange(base = defaultOutputFormat, next = request.outputFormat)
            else -> null
        }

        val metaName = if (request.name.isNotBlank() && request.name != existing.name) {
            DistillFieldChange(base = "", next = request.name)
        } else null
        val metaSummary = if (request.summary.isNotBlank() && request.summary != existing.summary) {
            DistillFieldChange(base = "", next = request.summary)
        } else null
        val metaSourceMeta = if (request.sourceMeta.isNotEmpty() && request.sourceMeta != existing.sourceMeta) {
            DistillFieldChange(base = emptyList(), next = request.sourceMeta)
        } else null
        val metaTags = if (request.tags.isNotEmpty() && request.tags != existing.tags) {
            DistillFieldChange(base = emptyList(), next = request.tags)
        } else null
        val metaFavorite = if (request.favorite && !existing.favorite) {
            DistillFieldChange(base = false, next = true)
        } else null
        val metaCover = if (request.coverId != null && request.coverId != existing.coverId) {
            DistillFieldChange(base = null, next = request.coverId)
        } else null
        val metaSupplement = if (request.supplementText.isNotEmpty() && request.supplementText != existing.supplementText) {
            DistillFieldChange(base = "", next = request.supplementText)
        } else null
        val metaModelConfig = if (request.modelConfig != null && request.modelConfig != existing.modelConfig) {
            DistillFieldChange(base = null, next = request.modelConfig)
        } else null
        val metaScopeMode = if (
            request.extractScopeMode != DistillExtractScopeMode.FULL &&
            request.extractScopeMode != existing.extractScopeMode
        ) {
            DistillFieldChange(base = DistillExtractScopeMode.FULL, next = request.extractScopeMode)
        } else null
        val metaTargetMode = if (
            request.extractTargetMode != DistillExtractTargetMode.FULL &&
            request.extractTargetMode != existing.extractTargetMode
        ) {
            DistillFieldChange(base = DistillExtractTargetMode.FULL, next = request.extractTargetMode)
        } else null

        val metadataPatch = if (
            metaName != null || metaSummary != null || metaSourceMeta != null || metaTags != null ||
            metaFavorite != null || metaCover != null || metaTemplateId != null || metaTemplateSnapshot != null ||
            metaOutputFormat != null || metaSupplement != null || metaModelConfig != null ||
            metaSelectedBlockIds != null || metaScopeMode != null || metaTargetMode != null
        ) {
            DistillMetadataPatch(
                name = metaName,
                summary = metaSummary,
                sourceMeta = metaSourceMeta,
                tags = metaTags,
                favorite = metaFavorite,
                coverId = metaCover,
                templateId = metaTemplateId,
                templateSnapshot = metaTemplateSnapshot,
                outputFormat = metaOutputFormat,
                supplementText = metaSupplement,
                modelConfig = metaModelConfig,
                selectedBlockIds = metaSelectedBlockIds,
                extractScopeMode = metaScopeMode,
                extractTargetMode = metaTargetMode,
            )
        } else null

        val curSourceTitle = existing.source?.title.orEmpty()
        val curSourceContent = existing.source?.content.orEmpty()
        val srcTitle = if (request.sourceTitle.isNotEmpty() && request.sourceTitle != curSourceTitle) {
            DistillFieldChange(base = "", next = request.sourceTitle)
        } else null
        val srcContent = if (request.sourceText.isNotEmpty() && request.sourceText != curSourceContent) {
            DistillFieldChange(base = "", next = request.sourceText)
        } else null
        val srcSelection = if (request.selection != null && request.selection != existing.selection) {
            DistillFieldChange(base = null, next = request.selection)
        } else null
        val sourcePatch = if (srcTitle != null || srcContent != null || srcSelection != null) {
            DistillSourcePatch(
                sourceId = existing.source?.id,
                title = srcTitle,
                content = srcContent,
                selection = srcSelection,
            )
        } else null

        val updateRequest = if (metadataPatch == null && blockPatches.isEmpty() && sourcePatch == null) {
            null
        } else {
            DistillStyleUpdateRequest(
                operationId = request.operationId,
                styleId = existing.id,
                baseRevision = existing.revision,
                metadataPatch = metadataPatch,
                blockPatches = blockPatches,
                sourcePatch = sourcePatch,
            )
        }
        return DeferredDraftPlan(
            updateRequest = updateRequest,
            preflightFieldConflicts = preflightFieldConflicts,
            preflightBlockConflicts = preflightBlockConflicts,
            preflightSourceConflicts = preflightSourceConflicts,
        )
    }

    private fun rebindTemplateSnapshot(
        template: DistillTemplate,
        idMap: Map<String, String>,
    ): DistillTemplate {
        if (idMap.isEmpty()) return template
        var changed = false
        val rebound = template.blocks.map { tb ->
            val mapped = idMap[tb.id]
            if (mapped != null && mapped != tb.id) {
                changed = true
                tb.copy(id = mapped)
            } else {
                tb
            }
        }
        return if (changed) template.copy(blocks = rebound) else template
    }

    private fun newDraftWorkspaceRoute(tab: DistillWorkspaceTab): DistillRouteView.Workspace =
        DistillRouteView.Workspace(
            styleId = null,
            tab = tab,
            draftId = Uuid.random().toString(),
        )

    private fun setRoute(route: DistillRouteView) {
        routeEpoch.incrementAndGet()
        persistRouteToSavedState(route)
        _uiState.update { prev ->
            val nextWorkspace = route as? DistillRouteView.Workspace
            val nextDraftId = nextWorkspace?.draftId.orEmpty()
            val nextStyleId = nextWorkspace?.styleId
            val nextDetail = prev.activeStyleDetail?.takeIf {
                nextStyleId != null && it.id == nextStyleId
            }
            val nextCreateConflict = prev.createConflict?.takeIf {
                nextDraftId.isNotBlank() && it.draftId == nextDraftId
            }
            if (prev.route == route &&
                prev.draftId == nextDraftId &&
                prev.activeStyleDetail === nextDetail &&
                prev.createConflict === nextCreateConflict
            ) {
                prev
            } else {
                prev.copy(
                    route = route,
                    draftId = nextDraftId,
                    activeStyleDetail = nextDetail,
                    createConflict = nextCreateConflict,
                )
            }
        }
    }

    private fun persistRouteToSavedState(route: DistillRouteView) {
        when (route) {
            DistillRouteView.Loading -> Unit
            is DistillRouteView.Forge -> {
                savedStateHandle[KEY_ROUTE_MODE] = ROUTE_FORGE
                savedStateHandle[KEY_FORGE_METHOD] = route.method
                savedStateHandle[KEY_FORGE_SESSION_ID] = route.sessionId
                savedStateHandle[KEY_ACTIVE_STYLE_ID] = null
                savedStateHandle[KEY_DRAFT_ID] = null
                savedStateHandle[KEY_ACTIVE_TAB] = null
                savedStateHandle[KEY_ACTIVE_JOB_ID] = null
            }
            DistillRouteView.Library -> {
                savedStateHandle[KEY_ROUTE_MODE] = ROUTE_LIBRARY
                savedStateHandle[KEY_ACTIVE_STYLE_ID] = null
                savedStateHandle[KEY_DRAFT_ID] = null
                savedStateHandle[KEY_ACTIVE_TAB] = null
                savedStateHandle[KEY_ACTIVE_JOB_ID] = null
            }
            is DistillRouteView.Workspace -> {
                savedStateHandle[KEY_ROUTE_MODE] = ROUTE_WORKSPACE
                savedStateHandle[KEY_ACTIVE_STYLE_ID] = route.styleId
                savedStateHandle[KEY_DRAFT_ID] = route.draftId
                savedStateHandle[KEY_ACTIVE_TAB] = route.tab.routeKey
                savedStateHandle[KEY_ACTIVE_JOB_ID] = route.jobId
            }
        }
    }

    private fun restoreRouteFromSavedState(): DistillRouteView? {
        return when (savedStateHandle.get<String>(KEY_ROUTE_MODE)) {
            ROUTE_FORGE -> DistillRouteView.Forge(
                method = normalizeForgeMethod(savedStateHandle.get<String>(KEY_FORGE_METHOD)),
                sessionId = savedStateHandle.get<String>(KEY_FORGE_SESSION_ID)?.takeIf { it.isNotBlank() },
            )
            ROUTE_LIBRARY -> DistillRouteView.Library
            ROUTE_WORKSPACE -> {
                val restoredStyleId = savedStateHandle.get<String>(KEY_ACTIVE_STYLE_ID)?.takeIf { it.isNotBlank() }
                val restoredDraftId = restoredStyleId
                    ?: savedStateHandle.get<String>(KEY_DRAFT_ID)?.takeIf { it.isNotBlank() }
                    ?: Uuid.random().toString().also { savedStateHandle[KEY_DRAFT_ID] = it }
                DistillRouteView.Workspace(
                    styleId = restoredStyleId,
                    tab = DistillWorkspaceTab.fromRoute(savedStateHandle.get<String>(KEY_ACTIVE_TAB))
                        ?: DistillWorkspaceTab.SOURCE,
                    draftId = restoredDraftId,
                    jobId = savedStateHandle.get<String>(KEY_ACTIVE_JOB_ID),
                )
            }
            else -> null
        }
    }

    private fun encodeRouteEntryKey(
        styleId: String?,
        tab: String?,
        targetAssistantId: String?,
        targetEntryId: String?,
        jobId: String?,
        method: String?,
        sessionId: String?,
    ): String = listOf(styleId, tab, targetAssistantId, targetEntryId, jobId, method, sessionId)
        .joinToString("\u001F") { it.orEmpty() }

    private fun computeFilteredStyles(
        state: DistillUiState,
        searchIds: Set<String>?,
    ): List<DistillStyleSummary> {
        val query = state.searchQuery.trim()
        val lowerQuery = query.lowercase()
        val filtered = state.styles.filter { style ->
            val matchesSearch = if (query.isEmpty()) {
                true
            } else if (searchIds != null) {
                style.id in searchIds
            } else {
                // Immediate lightweight fallback while debounced Room chunk search completes.
                style.name.lowercase().contains(lowerQuery) ||
                    style.summary.lowercase().contains(lowerQuery) ||
                    style.effectiveSummary.lowercase().contains(lowerQuery) ||
                    style.tags.any { it.lowercase().contains(lowerQuery) } ||
                    style.sourceMeta.any {
                        it.workTitle.lowercase().contains(lowerQuery) ||
                            it.author.lowercase().contains(lowerQuery)
                    } ||
                    style.blocks.any {
                        it.title.lowercase().contains(lowerQuery) ||
                            it.preview.lowercase().contains(lowerQuery)
                    }
            }
            val matchesFav = !state.favoriteOnly || style.favorite
            val matchesTag = state.selectedTag == null || state.selectedTag in style.tags
            val matchesView = style.matchesBrowseView(state.browseView)
            matchesSearch && matchesFav && matchesTag && matchesView
        }
        return when (state.sort) {
            DistillLibrarySort.MANUAL_ORDER -> filtered.sortedWith(
                compareBy<DistillStyleSummary> { it.manualOrder }.thenByDescending { it.updatedAt }
            )
            DistillLibrarySort.CREATED_DESC -> filtered.sortedByDescending { it.createdAt }
            DistillLibrarySort.NAME_ASC -> filtered.sortedBy { it.name.lowercase() }
            DistillLibrarySort.RECENTLY_UPDATED -> filtered.sortedByDescending { it.updatedAt }
        }
    }

    private fun collectCustomBlocks(styles: List<DistillStyleSummary>): List<DistillBrowseView.CustomBlock> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<DistillBrowseView.CustomBlock>()
        for (style in styles) {
            for (block in style.blocks) {
                if (block.key == null && block.hasContent && block.id !in seen) {
                    seen.add(block.id)
                    result.add(DistillBrowseView.CustomBlock(blockId = block.id, title = block.title))
                }
            }
        }
        return result
    }

    private fun buildNextSourceMeta(draft: DistillMetadataDraft): List<DistillSourceAttribution> {
        val work = draft.sourceWork.trim()
        val author = draft.author.trim()
        if (work == draft.originalSourceWork.trim() && author == draft.originalAuthor.trim()) {
            return draft.originalSourceMeta
        }
        val tail = draft.originalSourceMeta.drop(1)
        return if (work.isEmpty() && author.isEmpty()) {
            tail
        } else {
            listOf(DistillSourceAttribution(workTitle = work, author = author)) + tail
        }
    }

    private companion object {
        const val PREFS_NAME = "distill_ui_prefs"
        const val PREF_LAYOUT_COLUMNS = "library_columns"
        const val PREF_SORT = "library_sort"
        const val PREF_FORGE_LAST_METHOD = "forge_last_method"
        const val PREF_FORGE_LAST_SESSION_ID = "forge_last_session_id"
        const val PREF_EXTRACT_DRAFT_PREFIX = "forge_extract_draft_"
        const val PREF_EXTRACT_STYLE_PREFIX = "forge_extract_style_"
        const val PREF_EXTRACT_JOB_PREFIX = "forge_extract_job_"

        const val KEY_ROUTE_MODE = "distill_route_mode"
        const val KEY_FORGE_METHOD = "distill_forge_method"
        const val KEY_FORGE_SESSION_ID = "distill_forge_session_id"
        const val KEY_FORGE_RETURN_POINT = "distill_forge_return_point"
        const val KEY_RETURN_TO_FORGE_FROM_LIBRARY = "distill_return_forge_library"
        const val KEY_RETURN_TO_FORGE_FROM_WORKSPACE = "distill_return_forge_workspace"
        const val KEY_ACTIVE_STYLE_ID = "distill_active_style_id"
        const val KEY_DRAFT_ID = "distill_draft_id"
        const val KEY_ACTIVE_TAB = "distill_active_tab"
        const val KEY_ACTIVE_JOB_ID = "distill_active_job_id"
        const val KEY_APPLIED_ROUTE_KEY = "distill_applied_route_key"
        const val KEY_TARGET_ASSISTANT_ID = "distill_target_assistant_id"
        const val KEY_TARGET_ENTRY_ID = "distill_target_entry_id"
        const val KEY_PICKING_ASSISTANT_ID = "distill_picking_assistant_id"
        const val KEY_PICKING_ENTRY_ID = "distill_picking_entry_id"
        const val KEY_READER_STYLE_ID = "distill_reader_style_id"
        const val KEY_READER_EXPANDED = "distill_reader_expanded"
        const val KEY_READER_FULL_STYLE = "distill_reader_full_style"

        const val ROUTE_FORGE = "forge"
        const val ROUTE_LIBRARY = "library"
        const val ROUTE_WORKSPACE = "workspace"
        const val DRAFT_LEAVE_FLUSH_TIMEOUT_MS = 2_000L
    }
}

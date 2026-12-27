package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillAdoptCandidateRequest
import me.rerere.rikkihub.data.distill.DistillAdoptResult
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillCandidateConflictException
import me.rerere.rikkihub.data.distill.DistillCandidateStatus
import me.rerere.rikkihub.data.distill.DistillCandidateTextSpanEdit
import me.rerere.rikkihub.data.distill.DistillCreateStyleRequest
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillReadingSample
import me.rerere.rikkihub.data.distill.DistillReadingSampleSwap
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillRestoreResult
import me.rerere.rikkihub.data.distill.DistillRevisionConflictException
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillTrialLibrary
import me.rerere.rikkihub.data.distill.DistillTrialPreview
import me.rerere.rikkihub.data.distill.DistillTrialService
import me.rerere.rikkihub.data.distill.DistillTrialStart
import me.rerere.rikkihub.data.distill.DistillTrialSummary
import me.rerere.rikkihub.data.distill.DistillTrialTask
import me.rerere.rikkihub.data.distill.DistillVersionSummary
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.composerSurface
import org.koin.compose.koinInject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.uuid.Uuid

private sealed interface TrialSubScreen {
    data object Hub : TrialSubScreen
    data class Group(val groupId: String) : TrialSubScreen
    data class TaskEditor(val request: TrialTaskEditorRequest) : TrialSubScreen
    data object AiGenerate : TrialSubScreen
    data class StartPreview(val startRequest: DistillTrialStart, val preview: DistillTrialPreview) : TrialSubScreen
}

/**
 * Full-screen Trial Writing, Task Bank, Tuning & Reading Samples workspace for a single style.
 *
 * Uses flat in-screen navigation (no nested modal bottom sheets) and integrates with the existing
 * [CandidateReviewSheet] for pending-candidate review and round-snapshot adoption.
 */
@Composable
internal fun DistillTrialWorkspace(
    request: DistillTrialLaunchRequest,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    onAdoptCandidate: suspend (DistillAdoptCandidateRequest) -> DistillAdoptResult,
    onUpdateCandidateItem: (suspend (
        styleId: String,
        candidateId: String,
        itemId: String,
        targetBlockId: String?,
        updateTargetBlockId: Boolean,
        content: String?,
        discarded: Boolean?,
        expectedCandidateRevision: Long?,
        spanEdits: List<DistillCandidateTextSpanEdit>?,
        expandToWholeBlock: Boolean,
    ) -> DistillCandidate?)? = null,
    onDiscardCandidate: suspend (styleId: String, candidateId: String) -> Unit,
    onRestoreVersion: suspend (style: DistillStyleDetail, versionId: String, blockIds: List<String>?) -> DistillRestoreResult,
    onCreateStyleCopy: suspend (DistillCreateStyleRequest) -> DistillStyleDetail?,
    onCopyText: (String) -> Unit,
    onNotify: (message: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    onOpenProviders: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    trialService: DistillTrialService = koinInject(),
    repository: DistillRepository = koinInject(),
) {
    val context = LocalContext.current
    val uiScope = rememberCoroutineScope()
    val styleId = request.styleId

    val styleDetailFlow = remember(repository, styleId) {
        repository.observeStyleDetail(styleId, includeSourceText = false)
    }
    val candidatesFlow = remember(repository, styleId) {
        repository.observeCandidates(styleId)
    }
    val versionsFlow = remember(repository, styleId) {
        repository.observeVersions(styleId)
    }
    val styleDetail by styleDetailFlow.collectAsStateWithLifecycle(initialValue = null)
    val observedCandidates by candidatesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val observedVersions by versionsFlow.collectAsStateWithLifecycle(initialValue = emptyList())

    var activeSection by remember(request) { mutableStateOf(request.initialSection) }
    var subScreen by remember(request) {
        mutableStateOf<TrialSubScreen>(
            if (request.initialGroupId != null) TrialSubScreen.Group(request.initialGroupId)
            else TrialSubScreen.Hub,
        )
    }
    var sourceChoice by remember(request) {
        mutableStateOf<DistillTrialSourceChoice>(
            when {
                request.candidateId != null -> DistillTrialSourceChoice.Candidate(request.candidateId)
                request.versionId != null -> DistillTrialSourceChoice.Version(request.versionId)
                else -> DistillTrialSourceChoice.Current
            },
        )
    }

    var library by remember(styleId) { mutableStateOf<DistillTrialLibrary?>(null) }
    var loadingLibrary by remember(styleId) { mutableStateOf(true) }
    var busy by remember(styleId) { mutableStateOf(false) }
    var libraryRefreshTick by remember(styleId) { mutableIntStateOf(0) }

    // Session-retained setup draft (selected tasks, identity, models, mode drafts)
    var setupDraft by remember(styleId) { mutableStateOf(DistillTrialSessionStore.setup(styleId)) }
    fun updateSetup(transform: (TrialSetupDraft) -> TrialSetupDraft) {
        setupDraft = DistillTrialSessionStore.updateSetup(styleId, transform)
    }

    // Operation ID kept stable across preview -> confirm start or failure retry
    var startOpId by remember(styleId) { mutableStateOf(newTrialOperationId()) }

    // Existing CandidateReviewSheet overlay state (flat: opened directly on top of full-screen workspace)
    var candidateSheetTargetId by remember(styleId) { mutableStateOf<String?>(null) }
    var snapshotCandidateExtra by remember(styleId) { mutableStateOf<DistillCandidate?>(null) }
    var candidateConflict by remember(styleId) { mutableStateOf<CandidateAdoptConflictState?>(null) }

    suspend fun reloadLibrary(silent: Boolean = false) {
        if (!silent && library == null) loadingLibrary = true
        try {
            library = trialService.library(styleId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!silent) {
                onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
            }
        } finally {
            loadingLibrary = false
        }
    }

    LaunchedEffect(styleId, libraryRefreshTick) {
        reloadLibrary(silent = false)
    }

    fun buildStartRequest(opId: String, previewHash: String? = null): DistillTrialStart? {
        val detail = styleDetail ?: return null
        val questions = setupDraft.selectedQuestions.map { it.task }
        if (questions.isEmpty()) return null
        val resolvedAssistantId = if (setupDraft.useAssistant) {
            settings.assistants.firstOrNull { it.id.toString() == setupDraft.assistantId }?.id?.toString()
                ?: settings.assistants.firstOrNull()?.id?.toString()
                ?: return null
        } else null
        return DistillTrialStart(
            styleId = styleId,
            operationId = opId,
            styleRevision = detail.revision,
            questions = questions,
            candidateId = (sourceChoice as? DistillTrialSourceChoice.Candidate)?.candidateId,
            versionId = (sourceChoice as? DistillTrialSourceChoice.Version)?.versionId,
            identity = setupDraft.identity.trim().ifEmpty { me.rerere.rikkihub.data.distill.DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY },
            assistantId = resolvedAssistantId,
            model = setupDraft.writingModel,
            previewHash = previewHash,
        )
    }

    fun handleBack() {
        when {
            candidateSheetTargetId != null -> {
                candidateSheetTargetId = null
                snapshotCandidateExtra = null
                candidateConflict = null
            }
            subScreen !is TrialSubScreen.Hub -> subScreen = TrialSubScreen.Hub
            else -> onDismiss()
        }
    }

    BackHandler(onBack = ::handleBack)

    val styleName = styleDetail?.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.distill_untitled)

    Surface(
        modifier = modifier
            .fillMaxSize()
            .testTag("distill_trial_workspace"),
        color = LocalFinishes.current.linen,
    ) {
        Scaffold(
            topBar = {
                if (subScreen is TrialSubScreen.Hub) {
                    AppTopBar(
                        navigationIcon = { BackButton(onClick = ::handleBack) },
                        title = {
                            Column {
                                Text(
                                    text = stringResource(R.string.distill_trial_title),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = styleName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        },
                        actions = {
                            IconButton(
                                onClick = { libraryRefreshTick++ },
                                modifier = Modifier.testTag("distill_trial_refresh"),
                            ) {
                                Icon(
                                    HugeIcons.Refresh01,
                                    stringResource(R.string.distill_trial_refresh),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                    )
                }
            },
            containerColor = LocalFinishes.current.linen,
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .imePadding(),
            ) {
                when (val screen = subScreen) {
                    is TrialSubScreen.Group -> {
                        DistillTrialGroupScreen(
                            groupId = screen.groupId,
                            settings = settings,
                            configDefaultModel = configDefaultModel,
                            tuningModel = setupDraft.tuningModel,
                            trialService = trialService,
                            onTuningModelChange = { next -> updateSetup { it.copy(tuningModel = next) } },
                            onOpenProviders = onOpenProviders,
                            onCopyText = onCopyText,
                            onNotify = onNotify,
                            onOpenCandidateById = { cid ->
                                snapshotCandidateExtra = null
                                candidateSheetTargetId = cid
                            },
                            onAdoptRoundStyle = { gId, rId ->
                                if (busy) return@DistillTrialGroupScreen
                                busy = true
                                uiScope.launch {
                                    try {
                                        val snap = trialService.snapshotCandidate(gId, rId)
                                        snapshotCandidateExtra = snap
                                        candidateSheetTargetId = snap.id
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            onSaveAsReadingSample = { title, text ->
                                if (busy) return@DistillTrialGroupScreen
                                busy = true
                                uiScope.launch {
                                    try {
                                        val nextOrder = (library?.samples?.maxOfOrNull { it.orderIndex } ?: -1) + 1
                                        trialService.saveSample(
                                            DistillReadingSample(
                                                styleId = styleId,
                                                title = title,
                                                text = text,
                                                orderIndex = nextOrder,
                                            ),
                                        )
                                        reloadLibrary(silent = true)
                                        onNotify(context.getString(R.string.distill_trial_sample_saved_toast), false, null, null)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            onNewGroupFromCurrent = { questions, model ->
                                updateSetup { prev ->
                                    prev.copy(
                                        selectedQuestions = questions.map { SelectedTrialQuestion(it, customizedForRun = false) },
                                        writingModel = model,
                                    )
                                }
                                startOpId = newTrialOperationId()
                                activeSection = DistillTrialSection.TRIALS
                                subScreen = TrialSubScreen.Hub
                            },
                            onGroupSummaryChanged = { libraryRefreshTick++ },
                            onBack = {
                                subScreen = TrialSubScreen.Hub
                                libraryRefreshTick++
                            },
                        )
                    }
                    is TrialSubScreen.TaskEditor -> {
                        DistillTrialTaskEditorView(
                            request = screen.request,
                            styleId = styleId,
                            initialModeDrafts = setupDraft.modeDrafts,
                            busy = busy,
                            onModeDraftsChange = { drafts -> updateSetup { it.copy(modeDrafts = drafts) } },
                            onSave = { edited ->
                                when (screen.request.kind) {
                                    TrialTaskEditorKind.NEW_TEMP -> {
                                        val tempTask = edited.copy(id = Uuid.random().toString(), revision = 0, builtIn = false)
                                        updateSetup { prev ->
                                            prev.copy(selectedQuestions = prev.selectedQuestions + SelectedTrialQuestion(tempTask, customizedForRun = true))
                                        }
                                        startOpId = newTrialOperationId()
                                        subScreen = TrialSubScreen.Hub
                                    }
                                    TrialTaskEditorKind.EDIT_TEMP -> {
                                        updateSetup { prev ->
                                            val exists = prev.selectedQuestions.any { it.task.id == edited.id }
                                            val nextList = if (exists) {
                                                prev.selectedQuestions.map {
                                                    if (it.task.id == edited.id) SelectedTrialQuestion(edited, customizedForRun = true) else it
                                                }
                                            } else {
                                                prev.selectedQuestions + SelectedTrialQuestion(edited, customizedForRun = true)
                                            }
                                            prev.copy(selectedQuestions = nextList)
                                        }
                                        startOpId = newTrialOperationId()
                                        subScreen = TrialSubScreen.Hub
                                    }
                                    TrialTaskEditorKind.NEW_LIBRARY, TrialTaskEditorKind.EDIT_ORIGINAL -> {
                                        if (busy) return@DistillTrialTaskEditorView
                                        busy = true
                                        uiScope.launch {
                                            try {
                                                val saved = trialService.saveTask(edited)
                                                reloadLibrary(silent = true)
                                                // Keep non-customized selected entry in sync with edited original
                                                updateSetup { prev ->
                                                    prev.copy(
                                                        selectedQuestions = prev.selectedQuestions.map { entry ->
                                                            if (entry.task.id == saved.id && !entry.customizedForRun) {
                                                                entry.copy(task = saved)
                                                            } else entry
                                                        },
                                                    )
                                                }
                                                onNotify(context.getString(R.string.distill_trial_task_saved_toast), false, null, null)
                                                subScreen = TrialSubScreen.Hub
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                }
                            },
                            onBack = { subScreen = TrialSubScreen.Hub },
                        )
                    }
                    TrialSubScreen.AiGenerate -> {
                        DistillTrialGenerateView(
                            styleId = styleId,
                            settings = settings,
                            configDefaultModel = configDefaultModel,
                            generatorModel = setupDraft.generatorModel,
                            busy = busy,
                            onGeneratorModelChange = { next -> updateSetup { it.copy(generatorModel = next) } },
                            onOpenProviders = onOpenProviders,
                            onGenerate = { genReq ->
                                try {
                                    trialService.generate(genReq)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                    null
                                }
                            },
                            onUseDraftNow = { draft ->
                                updateSetup { prev ->
                                    val withoutDup = prev.selectedQuestions.filterNot { it.task.id == draft.id }
                                    prev.copy(selectedQuestions = withoutDup + SelectedTrialQuestion(draft, customizedForRun = true))
                                }
                                startOpId = newTrialOperationId()
                                activeSection = DistillTrialSection.TRIALS
                                subScreen = TrialSubScreen.Hub
                            },
                            onSaveDraftToLibrary = { draft, targetStyleId ->
                                if (busy) return@DistillTrialGenerateView
                                busy = true
                                uiScope.launch {
                                    try {
                                        trialService.saveTask(draft.copy(id = Uuid.random().toString(), styleId = targetStyleId, revision = 0, builtIn = false))
                                        reloadLibrary(silent = true)
                                        onNotify(context.getString(R.string.distill_trial_task_saved_toast), false, null, null)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            onBack = { subScreen = TrialSubScreen.Hub },
                        )
                    }
                    is TrialSubScreen.StartPreview -> {
                        DistillTrialStartPreviewView(
                            startRequest = screen.startRequest,
                            preview = screen.preview,
                            busy = busy,
                            onConfirmStart = {
                                if (busy) return@DistillTrialStartPreviewView
                                busy = true
                                uiScope.launch {
                                    try {
                                        val started = trialService.start(
                                            screen.startRequest.copy(previewHash = screen.preview.previewHash),
                                        )
                                        startOpId = newTrialOperationId()
                                        reloadLibrary(silent = true)
                                        subScreen = TrialSubScreen.Group(started.id)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            onBack = { subScreen = TrialSubScreen.Hub },
                        )
                    }
                    TrialSubScreen.Hub -> {
                        Column(modifier = Modifier.fillMaxSize()) {
                            TrialSectionTabBar(
                                active = activeSection,
                                groupCount = library?.groups?.size ?: 0,
                                sampleCount = library?.samples?.count { !it.deleted } ?: 0,
                                onSelect = { activeSection = it },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                            if (loadingLibrary && library == null) {
                                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(modifier = Modifier.size(26.dp))
                                }
                            } else {
                                val lib = library ?: DistillTrialLibrary(emptyList(), emptyList(), emptyList())
                                when (activeSection) {
                                    DistillTrialSection.TRIALS -> {
                                        TrialRunsAndSetupSection(
                                            groups = lib.groups,
                                            setupDraft = setupDraft,
                                            sourceChoice = sourceChoice,
                                            openCandidates = observedCandidates.filter {
                                                it.status != DistillCandidateStatus.DISCARDED && it.status != DistillCandidateStatus.ADOPTED
                                            },
                                            versions = observedVersions,
                                            settings = settings,
                                            configDefaultModel = configDefaultModel,
                                            styleReady = styleDetail != null,
                                            busy = busy,
                                            onOpenGroup = { gId -> subScreen = TrialSubScreen.Group(gId) },
                                            onSourceChoiceChange = {
                                                sourceChoice = it
                                                startOpId = newTrialOperationId()
                                            },
                                            onSetupChange = { transform ->
                                                updateSetup(transform)
                                                startOpId = newTrialOperationId()
                                            },
                                            onOpenTaskBank = { activeSection = DistillTrialSection.TASKS },
                                            onAddTempTask = {
                                                subScreen = TrialSubScreen.TaskEditor(
                                                    TrialTaskEditorRequest(
                                                        kind = TrialTaskEditorKind.NEW_TEMP,
                                                        task = DistillTrialTask(prompt = ""),
                                                    ),
                                                )
                                            },
                                            onOpenAiGenerate = { subScreen = TrialSubScreen.AiGenerate },
                                            onEditSelectedForRun = { task ->
                                                subScreen = TrialSubScreen.TaskEditor(
                                                    TrialTaskEditorRequest(kind = TrialTaskEditorKind.EDIT_TEMP, task = task),
                                                )
                                            },
                                            onRemoveSelected = { taskId ->
                                                updateSetup { prev ->
                                                    prev.copy(selectedQuestions = prev.selectedQuestions.filterNot { it.task.id == taskId })
                                                }
                                                startOpId = newTrialOperationId()
                                            },
                                            onOpenProviders = onOpenProviders,
                                            onPreviewStart = {
                                                val req = buildStartRequest(startOpId, previewHash = null) ?: return@TrialRunsAndSetupSection
                                                if (busy) return@TrialRunsAndSetupSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        val prev = trialService.preview(req)
                                                        subScreen = TrialSubScreen.StartPreview(req, prev)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onStartDirect = {
                                                val req = buildStartRequest(startOpId, previewHash = null) ?: return@TrialRunsAndSetupSection
                                                if (busy) return@TrialRunsAndSetupSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        val preview = req.assistantId?.let { trialService.preview(req) }
                                                        if (preview != null) {
                                                            if (preview.temporarilyEnabled.isNotEmpty()) {
                                                                subScreen = TrialSubScreen.StartPreview(req, preview)
                                                                return@launch
                                                            }
                                                        }
                                                        val started = trialService.start(req.copy(previewHash = preview?.previewHash))
                                                        startOpId = newTrialOperationId()
                                                        reloadLibrary(silent = true)
                                                        subScreen = TrialSubScreen.Group(started.id)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    DistillTrialSection.TASKS -> {
                                        DistillTrialTaskBankSection(
                                            styleId = styleId,
                                            tasks = lib.tasks,
                                            selectedQuestions = setupDraft.selectedQuestions,
                                            busy = busy,
                                            onToggleSelect = { task ->
                                                updateSetup { prev ->
                                                    val exists = prev.selectedQuestions.any { it.task.id == task.id }
                                                    val next = if (exists) {
                                                        prev.selectedQuestions.filterNot { it.task.id == task.id }
                                                    } else {
                                                        prev.selectedQuestions + SelectedTrialQuestion(task, customizedForRun = false)
                                                    }
                                                    prev.copy(selectedQuestions = next)
                                                }
                                                startOpId = newTrialOperationId()
                                            },
                                            onRemoveSelected = { taskId ->
                                                updateSetup { prev ->
                                                    prev.copy(selectedQuestions = prev.selectedQuestions.filterNot { it.task.id == taskId })
                                                }
                                                startOpId = newTrialOperationId()
                                            },
                                            onNewTask = { scopeStyleId ->
                                                subScreen = TrialSubScreen.TaskEditor(
                                                    TrialTaskEditorRequest(
                                                        kind = TrialTaskEditorKind.NEW_LIBRARY,
                                                        task = DistillTrialTask(styleId = scopeStyleId, prompt = ""),
                                                    ),
                                                )
                                            },
                                            onNewTempTask = {
                                                subScreen = TrialSubScreen.TaskEditor(
                                                    TrialTaskEditorRequest(
                                                        kind = TrialTaskEditorKind.NEW_TEMP,
                                                        task = DistillTrialTask(prompt = ""),
                                                    ),
                                                )
                                            },
                                            onEditOriginal = { task ->
                                                subScreen = TrialSubScreen.TaskEditor(
                                                    TrialTaskEditorRequest(kind = TrialTaskEditorKind.EDIT_ORIGINAL, task = task),
                                                )
                                            },
                                            onEditForRun = { task ->
                                                subScreen = TrialSubScreen.TaskEditor(
                                                    TrialTaskEditorRequest(kind = TrialTaskEditorKind.EDIT_TEMP, task = task),
                                                )
                                            },
                                            onDuplicateTask = { task ->
                                                if (busy) return@DistillTrialTaskBankSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        val copy = task.copy(
                                                            id = Uuid.random().toString(),
                                                            title = if (task.title.isNotBlank()) "${task.title} (2)" else "",
                                                            revision = 0,
                                                            deleted = false,
                                                            builtIn = false,
                                                        )
                                                        trialService.saveTask(copy)
                                                        reloadLibrary(silent = true)
                                                        onNotify(context.getString(R.string.distill_trial_task_saved_toast), false, null, null)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onMoveTask = { task, targetStyleId ->
                                                if (busy) return@DistillTrialTaskBankSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        trialService.saveTask(task.copy(styleId = targetStyleId))
                                                        reloadLibrary(silent = true)
                                                        onNotify(context.getString(R.string.distill_trial_task_saved_toast), false, null, null)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onResetBuiltIn = { task ->
                                                if (busy) return@DistillTrialTaskBankSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        val reset = trialService.resetTask(task.id, task.revision)
                                                        reloadLibrary(silent = true)
                                                        updateSetup { prev ->
                                                            prev.copy(
                                                                selectedQuestions = prev.selectedQuestions.map {
                                                                    if (it.task.id == reset.id && !it.customizedForRun) it.copy(task = reset) else it
                                                                },
                                                            )
                                                        }
                                                        onNotify(context.getString(R.string.distill_trial_task_reset_toast), false, null, null)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onDeleteTask = { task ->
                                                if (busy) return@DistillTrialTaskBankSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        val deleted = trialService.saveTask(task.copy(deleted = true))
                                                        reloadLibrary(silent = true)
                                                        onNotify(
                                                            context.getString(R.string.distill_trial_task_deleted_toast),
                                                            false,
                                                            context.getString(R.string.distill_undo),
                                                            {
                                                                uiScope.launch {
                                                                    runCatching { trialService.saveTask(deleted.copy(deleted = false)) }
                                                                    reloadLibrary(silent = true)
                                                                }
                                                            },
                                                        )
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onRestoreTask = { task ->
                                                if (busy) return@DistillTrialTaskBankSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        trialService.saveTask(task.copy(deleted = false))
                                                        reloadLibrary(silent = true)
                                                        onNotify(context.getString(R.string.distill_trial_task_restored_toast), false, null, null)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onOpenAiGenerate = { subScreen = TrialSubScreen.AiGenerate },
                                            onGoToTrialSetup = { activeSection = DistillTrialSection.TRIALS },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    DistillTrialSection.SAMPLES -> {
                                        DistillTrialSamplesSection(
                                            styleId = styleId,
                                            samples = lib.samples,
                                            busy = busy,
                                            onCreateSample = { title, text ->
                                                if (busy) return@DistillTrialSamplesSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        val nextOrder = (lib.samples.maxOfOrNull { it.orderIndex } ?: -1) + 1
                                                        trialService.saveSample(
                                                            DistillReadingSample(
                                                                styleId = styleId,
                                                                title = title,
                                                                text = text,
                                                                orderIndex = nextOrder,
                                                            ),
                                                        )
                                                        reloadLibrary(silent = true)
                                                        onNotify(context.getString(R.string.distill_trial_sample_saved_toast), false, null, null)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onUpdateSample = { sample ->
                                                if (busy) return@DistillTrialSamplesSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        trialService.saveSample(sample)
                                                        reloadLibrary(silent = true)
                                                        onNotify(context.getString(R.string.distill_trial_sample_saved_toast), false, null, null)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onSetDefault = { sample ->
                                                if (busy) return@DistillTrialSamplesSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        trialService.saveSample(sample.copy(isDefault = true))
                                                        reloadLibrary(silent = true)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onMoveSample = { sample, delta ->
                                                if (busy) return@DistillTrialSamplesSection
                                                val active = lib.samples.filterNot { it.deleted }.sortedWith(compareBy<DistillReadingSample> { it.orderIndex }.thenBy { it.id })
                                                val idx = active.indexOfFirst { it.id == sample.id }
                                                val swapIdx = idx + delta
                                                if (idx < 0 || swapIdx !in active.indices) return@DistillTrialSamplesSection
                                                val other = active[swapIdx]
                                                val first = if (delta < 0) other else sample
                                                val second = if (delta < 0) sample else other
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        trialService.swapSamples(
                                                            DistillReadingSampleSwap(
                                                                styleId = styleId,
                                                                firstId = first.id,
                                                                firstRevision = first.revision,
                                                                secondId = second.id,
                                                                secondRevision = second.revision,
                                                            ),
                                                        )
                                                        reloadLibrary(silent = true)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onDeleteSample = { sample ->
                                                if (busy) return@DistillTrialSamplesSection
                                                busy = true
                                                uiScope.launch {
                                                    try {
                                                        val deleted = trialService.saveSample(sample.copy(deleted = true, isDefault = false))
                                                        reloadLibrary(silent = true)
                                                        onNotify(
                                                            context.getString(R.string.distill_trial_sample_deleted_toast),
                                                            false,
                                                            context.getString(R.string.distill_undo),
                                                            {
                                                                uiScope.launch {
                                                                    runCatching { trialService.saveSample(deleted.copy(deleted = false)) }
                                                                    reloadLibrary(silent = true)
                                                                }
                                                            },
                                                        )
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            onCopyText = onCopyText,
                                            modifier = Modifier.weight(1f),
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

    // Existing CandidateReviewSheet mounted directly for reviewing pendingCandidateId or adopting round snapshotCandidate
    val targetCandId = candidateSheetTargetId
    if (targetCandId != null) {
        val mergedCandidates = remember(observedCandidates, snapshotCandidateExtra) {
            val extra = snapshotCandidateExtra
            if (extra != null && observedCandidates.none { it.id == extra.id }) {
                listOf(extra) + observedCandidates
            } else observedCandidates
        }
        val currentBlocks = styleDetail?.blocks.orEmpty()
        CandidateReviewSheet(
            candidates = mergedCandidates,
            currentBlocks = currentBlocks,
            busy = busy,
            conflictState = candidateConflict,
            initialCandidateId = targetCandId,
            onAdoptItems = { candId, candRevision, selections, forceIds ->
                if (busy) return@CandidateReviewSheet
                busy = true
                uiScope.launch {
                    try {
                        val req = DistillAdoptCandidateRequest(
                            operationId = Uuid.random().toString(),
                            styleId = styleId,
                            candidateId = candId,
                            selections = selections,
                            forceOverwriteItemIds = forceIds,
                            createBackupVersion = true,
                            expectedCandidateRevision = candRevision,
                        )
                        when (val res = onAdoptCandidate(req)) {
                            is DistillAdoptResult.Adopted -> {
                                candidateConflict = null
                                val count = res.adoptedItemIds.size.coerceAtLeast(selections.size)
                                val backupId = res.backupVersionId
                                onNotify(
                                    context.getString(R.string.distill_candidate_adopted_toast, count),
                                    false,
                                    if (backupId != null) context.getString(R.string.distill_undo) else null,
                                    if (backupId != null) {
                                        {
                                            uiScope.launch {
                                                runCatching { onRestoreVersion(res.style, backupId, null) }
                                            }
                                        }
                                    } else null,
                                )
                                if (res.candidate.status == DistillCandidateStatus.ADOPTED) {
                                    candidateSheetTargetId = null
                                    snapshotCandidateExtra = null
                                }
                            }
                            is DistillAdoptResult.PartialConflict -> {
                                candidateConflict = CandidateAdoptConflictState(
                                    candidateId = candId,
                                    candidateRevision = res.candidate.revision,
                                    originalSelections = selections,
                                    conflicts = res.conflicts,
                                    adoptedCount = res.adoptedItemIds.size,
                                )
                            }
                            is DistillAdoptResult.NotFound -> {
                                candidateConflict = null
                                onNotify(context.getString(R.string.distill_trial_err_candidate_missing), true, null, null)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: DistillCandidateConflictException) {
                        candidateConflict = null
                        onNotify(context.getString(R.string.distill_trial_err_revision_conflict), true, null, null)
                    } catch (_: DistillRevisionConflictException) {
                        onNotify(context.getString(R.string.distill_conflict_title), true, null, null)
                    } catch (e: Exception) {
                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                    } finally {
                        busy = false
                    }
                }
            },
            onSaveCandidateItemEdit = onUpdateCandidateItem?.let { updater ->
                { cand, itemId, st, expand ->
                    if (!busy) {
                        busy = true
                        uiScope.launch {
                            try {
                                val isSpanMode = st.spanEdits.isNotEmpty() && !st.expandedToWholeBlock && !expand
                                val updated = updater(
                                    styleId,
                                    cand.id,
                                    itemId,
                                    if (st.createNewBlock) null else st.targetBlockId,
                                    true,
                                    if (isSpanMode) null else st.content,
                                    null,
                                    cand.revision,
                                    if (isSpanMode) st.spanEdits else null,
                                    expand,
                                )
                                if (updated != null && snapshotCandidateExtra?.id == updated.id) {
                                    snapshotCandidateExtra = updated
                                }
                                onNotify(context.getString(R.string.distill_trial_task_saved_toast), false, null, null)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: DistillCandidateConflictException) {
                                onNotify(context.getString(R.string.distill_trial_err_revision_conflict), true, null, null)
                            } catch (e: Exception) {
                                onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                            } finally {
                                busy = false
                            }
                        }
                    }
                }
            },
            onDiscardCandidate = { candId ->
                if (busy) return@CandidateReviewSheet
                busy = true
                uiScope.launch {
                    try {
                        onDiscardCandidate(styleId, candId)
                        candidateConflict = null
                        candidateSheetTargetId = null
                        snapshotCandidateExtra = null
                        onNotify(context.getString(R.string.distill_candidate_discarded_toast), false, null, null)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                    } finally {
                        busy = false
                    }
                }
            },
            onSaveCandidateAsNewStyle = { _, editedBlocks ->
                if (busy) return@CandidateReviewSheet
                busy = true
                uiScope.launch {
                    try {
                        val copy = onCreateStyleCopy(
                            DistillCreateStyleRequest(
                                name = "$styleName (${observedVersions.size + 1})",
                                blocks = editedBlocks,
                                outputFormat = styleDetail?.outputFormat,
                            ),
                        )
                        if (copy != null) {
                            onNotify(context.getString(R.string.distill_duplicated_toast, copy.name), false, null, null)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                    } finally {
                        busy = false
                    }
                }
            },
            onReExtractMissing = {
                candidateSheetTargetId = null
                snapshotCandidateExtra = null
            },
            onDismissConflict = { candidateConflict = null },
            onCopyText = onCopyText,
            onDismiss = {
                candidateConflict = null
                candidateSheetTargetId = null
                snapshotCandidateExtra = null
            },
        )
    }
}

@Composable
private fun TrialSectionTabBar(
    active: DistillTrialSection,
    groupCount: Int,
    sampleCount: Int,
    onSelect: (DistillTrialSection) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.sm, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DistillTrialSection.entries.forEach { sec ->
            val selected = sec == active
            val label = when (sec) {
                DistillTrialSection.TRIALS -> {
                    val base = stringResource(R.string.distill_trial_tab_runs)
                    if (groupCount > 0) "$base ($groupCount)" else base
                }
                DistillTrialSection.TASKS -> stringResource(R.string.distill_trial_tab_tasks)
                DistillTrialSection.SAMPLES -> {
                    val base = stringResource(R.string.distill_trial_tab_samples)
                    if (sampleCount > 0) "$base ($sampleCount)" else base
                }
            }
            Surface(
                onClick = { onSelect(sec) },
                shape = MaterialTheme.shapes.small,
                color = if (selected) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .weight(1f)
                    .testTag("distill_trial_tab_${sec.key}"),
            ) {
                Box(
                    modifier = Modifier.padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrialRunsAndSetupSection(
    groups: List<DistillTrialSummary>,
    setupDraft: TrialSetupDraft,
    sourceChoice: DistillTrialSourceChoice,
    openCandidates: List<DistillCandidate>,
    versions: List<DistillVersionSummary>,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    styleReady: Boolean,
    busy: Boolean,
    onOpenGroup: (String) -> Unit,
    onSourceChoiceChange: (DistillTrialSourceChoice) -> Unit,
    onSetupChange: ((TrialSetupDraft) -> TrialSetupDraft) -> Unit,
    onOpenTaskBank: () -> Unit,
    onAddTempTask: () -> Unit,
    onOpenAiGenerate: () -> Unit,
    onEditSelectedForRun: (DistillTrialTask) -> Unit,
    onRemoveSelected: (String) -> Unit,
    onOpenProviders: () -> Unit,
    onPreviewStart: () -> Unit,
    onStartDirect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var assistantMenuOpen by remember { mutableStateOf(false) }
    var candidateMenuOpen by remember { mutableStateOf(false) }
    var versionMenuOpen by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Existing trial groups (zero empty-box bloat when none)
            if (groups.isNotEmpty()) {
                item("groups_header") {
                    Text(
                        text = stringResource(R.string.distill_trial_groups_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                items(groups, key = { it.id }) { group ->
                    val shape = MaterialTheme.shapes.medium
                    Surface(
                        onClick = { onOpenGroup(group.id) },
                        shape = shape,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .amoledOutline(shape)
                            .testTag("distill_trial_group_row_${group.id}"),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = group.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    TrialCompactBadge(
                                        text = stringResource(distillTrialGroupStatusLabelRes(group.status)),
                                        highlighted = group.status == "running" || group.status == "review",
                                        isError = group.status == "failed" || group.status == "unconfirmed",
                                    )
                                    Text(
                                        text = formatTrialTime(group.updatedAt),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (group.status == "running") {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            }
                        }
                    }
                }
            }

            // New Trial Group Setup Card
            item("setup_header") {
                Text(
                    text = stringResource(R.string.distill_trial_setup_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            // 1. Style Source (Current / Candidate / Version)
            item("setup_source") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_trial_source_label),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_trial_source_current),
                                    selected = sourceChoice is DistillTrialSourceChoice.Current,
                                    onClick = { onSourceChoiceChange(DistillTrialSourceChoice.Current) },
                                )
                                if (openCandidates.isNotEmpty() || sourceChoice is DistillTrialSourceChoice.Candidate) {
                                    Box {
                                        val selectedCandIdx = (sourceChoice as? DistillTrialSourceChoice.Candidate)?.let { sc ->
                                            openCandidates.indexOfFirst { it.id == sc.candidateId }
                                        } ?: -1
                                        CliChoiceChip(
                                            label = if (selectedCandIdx >= 0) {
                                                stringResource(R.string.distill_trial_source_candidate_named, selectedCandIdx + 1)
                                            } else stringResource(R.string.distill_trial_source_candidate),
                                            selected = sourceChoice is DistillTrialSourceChoice.Candidate,
                                            onClick = {
                                                if (openCandidates.size == 1) {
                                                    onSourceChoiceChange(DistillTrialSourceChoice.Candidate(openCandidates.first().id))
                                                } else if (openCandidates.isNotEmpty()) {
                                                    candidateMenuOpen = true
                                                }
                                            },
                                        )
                                        DropdownMenu(
                                            expanded = candidateMenuOpen,
                                            onDismissRequest = { candidateMenuOpen = false },
                                        ) {
                                            openCandidates.forEachIndexed { idx, cand ->
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(R.string.distill_trial_source_candidate_named, idx + 1)) },
                                                    onClick = {
                                                        candidateMenuOpen = false
                                                        onSourceChoiceChange(DistillTrialSourceChoice.Candidate(cand.id))
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                                if (versions.isNotEmpty() || sourceChoice is DistillTrialSourceChoice.Version) {
                                    Box {
                                        val selectedVer = (sourceChoice as? DistillTrialSourceChoice.Version)?.let { sv ->
                                            versions.firstOrNull { it.id == sv.versionId }
                                        }
                                        CliChoiceChip(
                                            label = selectedVer?.let { v ->
                                                if (v.name.isNotBlank()) "v${v.versionNumber} · ${v.name}" else "v${v.versionNumber}"
                                            } ?: stringResource(R.string.distill_trial_source_version),
                                            selected = sourceChoice is DistillTrialSourceChoice.Version,
                                            onClick = {
                                                if (versions.isNotEmpty()) versionMenuOpen = true
                                            },
                                        )
                                        DropdownMenu(
                                            expanded = versionMenuOpen,
                                            onDismissRequest = { versionMenuOpen = false },
                                        ) {
                                            versions.forEach { ver ->
                                                val vLabel = if (ver.name.isNotBlank()) "v${ver.versionNumber} · ${ver.name}" else "v${ver.versionNumber}"
                                                DropdownMenuItem(
                                                    text = { Text(vLabel) },
                                                    onClick = {
                                                        versionMenuOpen = false
                                                        onSourceChoiceChange(DistillTrialSourceChoice.Version(ver.id))
                                                    },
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

            // 2. Identity & Assistant Snapshot
            item("setup_identity") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_trial_identity_label),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_trial_identity_temp),
                                    selected = !setupDraft.useAssistant,
                                    onClick = { onSetupChange { it.copy(useAssistant = false) } },
                                )
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_trial_identity_assistant),
                                    selected = setupDraft.useAssistant,
                                    onClick = {
                                        val firstId = setupDraft.assistantId ?: settings.assistants.firstOrNull()?.id?.toString()
                                        onSetupChange { it.copy(useAssistant = true, assistantId = firstId) }
                                    },
                                )
                            }
                        }
                        if (!setupDraft.useAssistant) {
                            OutlinedTextField(
                                value = setupDraft.identity,
                                onValueChange = { next -> onSetupChange { it.copy(identity = next) } },
                                placeholder = { Text(stringResource(R.string.distill_trial_identity_hint)) },
                                minLines = 2,
                                maxLines = 5,
                                modifier = Modifier.fillMaxWidth().testTag("distill_trial_identity_input"),
                            )
                        } else {
                            if (settings.assistants.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.distill_trial_no_assistants),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                val selectedAssistant = settings.assistants.firstOrNull {
                                    it.id.toString() == setupDraft.assistantId
                                } ?: settings.assistants.first()
                                val aName = selectedAssistant.name.ifBlank { stringResource(assistantNameFallback(selectedAssistant.id)) }
                                Box {
                                    OutlinedButton(
                                        onClick = { assistantMenuOpen = true },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = "${stringResource(R.string.distill_trial_select_assistant)}: $aName",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = assistantMenuOpen,
                                        onDismissRequest = { assistantMenuOpen = false },
                                    ) {
                                        settings.assistants.forEach { assistant ->
                                            val label = assistant.name.ifBlank { stringResource(assistantNameFallback(assistant.id)) }
                                            DropdownMenuItem(
                                                text = { Text(label) },
                                                trailingIcon = {
                                                    if (assistant.id.toString() == setupDraft.assistantId) {
                                                        Icon(HugeIcons.Tick01, null, modifier = Modifier.size(15.dp))
                                                    }
                                                },
                                                onClick = {
                                                    assistantMenuOpen = false
                                                    onSetupChange { it.copy(assistantId = assistant.id.toString()) }
                                                },
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = stringResource(R.string.distill_trial_identity_assistant_note),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // 3. Writing Model Selector (reuses SourceModelPickerContent!)
            item("setup_model") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_trial_model_label),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        SourceModelPickerContent(
                            settings = settings,
                            selection = setupDraft.writingModel,
                            configDefault = configDefaultModel,
                            isSettingsDefaultMode = false,
                            onSelectionChange = { next -> onSetupChange { it.copy(writingModel = next) } },
                            onOpenProviders = onOpenProviders,
                        )
                    }
                }
            }

            // 4. Selected Questions Checklist
            item("setup_questions") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_trial_selected_questions, setupDraft.selectedQuestions.size),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (setupDraft.selectedQuestions.isEmpty()) {
                            Text(
                                text = stringResource(R.string.distill_trial_selected_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            setupDraft.selectedQuestions.forEachIndexed { idx, entry ->
                                val shape = MaterialTheme.shapes.small
                                Surface(
                                    shape = shape,
                                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                    modifier = Modifier.fillMaxWidth().amoledOutline(shape),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                            ) {
                                                Text(
                                                    text = entry.task.displayTitle("#", idx),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false),
                                                )
                                                TrialCompactBadge(
                                                    text = stringResource(distillTrialModeLabelRes(entry.task.mode)),
                                                    highlighted = false,
                                                )
                                                if (entry.customizedForRun) {
                                                    TrialCompactBadge(
                                                        text = stringResource(R.string.distill_trial_customized_badge),
                                                        highlighted = true,
                                                    )
                                                }
                                            }
                                            Text(
                                                text = entry.task.prompt,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        IconButton(
                                            onClick = { onEditSelectedForRun(entry.task) },
                                            modifier = Modifier.size(28.dp),
                                        ) {
                                            Icon(HugeIcons.PencilEdit01, stringResource(R.string.distill_trial_task_edit_once), modifier = Modifier.size(15.dp))
                                        }
                                        IconButton(
                                            onClick = { onRemoveSelected(entry.task.id) },
                                            modifier = Modifier.size(28.dp),
                                        ) {
                                            Icon(HugeIcons.Cancel01, stringResource(R.string.delete), modifier = Modifier.size(15.dp))
                                        }
                                    }
                                }
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = onOpenTaskBank,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                                modifier = Modifier.testTag("distill_trial_pick_from_bank"),
                            ) {
                                Text(stringResource(R.string.distill_trial_pick_from_bank), style = MaterialTheme.typography.labelMedium)
                            }
                            OutlinedButton(
                                onClick = onAddTempTask,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Icon(HugeIcons.Add01, null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.distill_trial_add_temp_task), style = MaterialTheme.typography.labelMedium)
                            }
                            OutlinedButton(
                                onClick = onOpenAiGenerate,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.distill_trial_ai_generate), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }

        // Sticky thumb-reachable start bar
        val canStart = !busy &&
            styleReady &&
            setupDraft.selectedQuestions.isNotEmpty() &&
            (!setupDraft.useAssistant || settings.assistants.isNotEmpty())

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .composerSurface()
                .navigationBarsPadding(),
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onPreviewStart,
                    enabled = canStart,
                    modifier = Modifier.weight(1f).testTag("distill_trial_preview_btn"),
                ) {
                    Icon(HugeIcons.Eye, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = stringResource(R.string.distill_trial_preview_send),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = onStartDirect,
                    enabled = canStart,
                    modifier = Modifier.weight(1.2f).testTag("distill_trial_start_btn"),
                ) {
                    Icon(HugeIcons.Play, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = stringResource(R.string.distill_trial_start_now),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Frozen prompt preview subpage.
 * Prioritizes `DistillTrialInput.messages` (ordered role/text), falling back to `system`/`user` if empty.
 * Confirming sends the exact same `operationId` and returned `previewHash` to `DistillTrialService.start`.
 */
@Composable
private fun DistillTrialStartPreviewView(
    startRequest: DistillTrialStart,
    preview: DistillTrialPreview,
    busy: Boolean,
    onConfirmStart: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val questionById = remember(startRequest.questions) { startRequest.questions.associateBy { it.id } }

    Column(modifier = modifier.fillMaxSize().testTag("distill_trial_preview_view")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(32.dp)) {
                Icon(HugeIcons.ArrowLeft01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
            }
            Text(
                text = stringResource(R.string.distill_trial_preview_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("preview_meta") {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val modelLabel = listOfNotNull(
                            preview.model.providerName?.takeIf { it.isNotBlank() },
                            preview.model.modelName?.takeIf { it.isNotBlank() },
                            preview.model.thinkingEffort?.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        if (modelLabel.isNotBlank()) {
                            Text(
                                text = stringResource(R.string.distill_trial_preview_model, modelLabel),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        if (preview.temporarilyEnabled.isNotEmpty()) {
                            Text(stringResource(R.string.distill_trial_temporary_entries, preview.temporarilyEnabled.joinToString("、")))
                        }
                        Text(
                            text = stringResource(R.string.distill_trial_preview_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }

            itemsIndexed(preview.inputs, key = { _, inp -> inp.questionId }) { idx, inp ->
                val q = questionById[inp.questionId]
                val shape = MaterialTheme.shapes.medium
                Surface(
                    shape = shape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().amoledOutline(shape),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = q?.displayTitle("#", idx) ?: "#${idx + 1}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val orderedMessages = inp.messages.ifEmpty {
                            buildList {
                                if (inp.system.isNotBlank()) add(me.rerere.rikkihub.data.distill.DistillTrialMessage("system", inp.system))
                                if (inp.user.isNotBlank()) add(me.rerere.rikkihub.data.distill.DistillTrialMessage("user", inp.user))
                            }
                        }
                        orderedMessages.forEach { msg ->
                            val roleLabel = when (msg.role.lowercase()) {
                                "system" -> stringResource(R.string.distill_trial_preview_role_system)
                                "assistant" -> stringResource(R.string.distill_trial_preview_role_assistant)
                                else -> stringResource(R.string.distill_trial_preview_role_user)
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                TrialCompactBadge(text = roleLabel, highlighted = msg.role.equals("system", ignoreCase = true))
                                SelectionContainer {
                                    Text(
                                        text = msg.text,
                                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(MaterialTheme.shapes.small)
                                            .background(MaterialTheme.colorScheme.surface)
                                            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                                            .padding(8.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = onBack, enabled = !busy, modifier = Modifier.weight(0.8f)) {
                Text(stringResource(R.string.distill_cancel))
            }
            Button(
                onClick = onConfirmStart,
                enabled = !busy,
                modifier = Modifier.weight(1.2f).testTag("distill_trial_preview_confirm"),
            ) {
                Icon(HugeIcons.Play, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.distill_trial_preview_confirm_start))
            }
        }
    }
}

private fun formatTrialTime(millis: Long): String {
    if (millis <= 0L) return ""
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}

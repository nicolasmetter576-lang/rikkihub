package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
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
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowUp01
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
    var libraryLoadError by remember(styleId) { mutableStateOf(false) }
    var busy by remember(styleId) { mutableStateOf(false) }
    var libraryRefreshTick by remember(styleId) { mutableIntStateOf(0) }

    // Session-retained setup draft + size-capped rememberSaveable mirror for AI-generated drafts
    var setupDraft by remember(styleId) { mutableStateOf(DistillTrialSessionStore.setup(styleId)) }
    var savedGeneratedDrafts by rememberSaveable(styleId, stateSaver = TrialGeneratedDraftsSaver) {
        mutableStateOf(setupDraft.generatedDrafts)
    }
    fun updateSetup(transform: (TrialSetupDraft) -> TrialSetupDraft) {
        val updated = DistillTrialSessionStore.updateSetup(styleId, transform)
        setupDraft = updated
        if (updated.generatedDrafts != savedGeneratedDrafts) {
            savedGeneratedDrafts = updated.generatedDrafts
        }
    }
    LaunchedEffect(styleId) {
        if (setupDraft.generatedDrafts.isEmpty() && savedGeneratedDrafts.isNotEmpty()) {
            updateSetup { it.copy(generatedDrafts = savedGeneratedDrafts) }
        }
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
            libraryLoadError = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (library == null) libraryLoadError = true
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
                            onNewGroupFromCurrent = { prevGroupId, questions, model ->
                                val prevDraftSnapshot = setupDraft
                                val prevSourceSnapshot = sourceChoice
                                uiScope.launch {
                                    val origin = DistillTrialSessionStore.loadGroupOrigin(context, prevGroupId)
                                    updateSetup { prev ->
                                        prev.copy(
                                            selectedQuestions = questions.map { SelectedTrialQuestion(it, customizedForRun = false) },
                                            writingModel = model,
                                            useAssistant = origin?.useAssistant ?: prev.useAssistant,
                                            assistantId = if (origin != null) origin.assistantId else prev.assistantId,
                                            identity = origin?.identity ?: prev.identity,
                                        )
                                    }
                                    if (origin != null) {
                                        sourceChoice = when {
                                            origin.candidateId != null -> DistillTrialSourceChoice.Candidate(origin.candidateId)
                                            origin.versionId != null -> DistillTrialSourceChoice.Version(origin.versionId)
                                            else -> DistillTrialSourceChoice.Current
                                        }
                                    }
                                    startOpId = newTrialOperationId()
                                    activeSection = DistillTrialSection.TRIALS
                                    subScreen = TrialSubScreen.Hub
                                    onNotify(
                                        context.getString(R.string.distill_trial_new_group_restored),
                                        false,
                                        context.getString(R.string.distill_undo),
                                        {
                                            updateSetup { prevDraftSnapshot }
                                            sourceChoice = prevSourceSnapshot
                                            startOpId = newTrialOperationId()
                                        },
                                    )
                                }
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
                        val selectedQuestionIds = remember(setupDraft.selectedQuestions) {
                            setupDraft.selectedQuestions.mapTo(HashSet()) { it.task.id }
                        }
                        DistillTrialGenerateView(
                            styleId = styleId,
                            settings = settings,
                            configDefaultModel = configDefaultModel,
                            generatorModel = setupDraft.generatorModel,
                            drafts = setupDraft.generatedDrafts,
                            selectedQuestionIds = selectedQuestionIds,
                            selectedCount = setupDraft.selectedQuestions.size,
                            busy = busy,
                            onGeneratorModelChange = { next -> updateSetup { it.copy(generatorModel = next) } },
                            onOpenProviders = onOpenProviders,
                            onGenerate = { genReq ->
                                trialService.generate(genReq)
                            },
                            onAppendDrafts = { fresh ->
                                updateSetup { prev -> prev.copy(generatedDrafts = prev.generatedDrafts + fresh) }
                            },
                            onUpdateDraft = { edited ->
                                updateSetup { prev ->
                                    prev.copy(
                                        generatedDrafts = prev.generatedDrafts.map { if (it.id == edited.id) edited else it },
                                        selectedQuestions = prev.selectedQuestions.map { entry ->
                                            if (entry.task.id == edited.id) entry.copy(task = edited) else entry
                                        },
                                    )
                                }
                                if (edited.id in selectedQuestionIds) startOpId = newTrialOperationId()
                            },
                            onRemoveDraft = { draftId ->
                                updateSetup { prev ->
                                    prev.copy(generatedDrafts = prev.generatedDrafts.filterNot { it.id == draftId })
                                }
                            },
                            onUseDraftNow = { draft ->
                                updateSetup { prev ->
                                    val already = prev.selectedQuestions.any { it.task.id == draft.id }
                                    val nextSelected = if (already) {
                                        prev.selectedQuestions.filterNot { it.task.id == draft.id }
                                    } else {
                                        prev.selectedQuestions + SelectedTrialQuestion(draft, customizedForRun = true)
                                    }
                                    prev.copy(selectedQuestions = nextSelected)
                                }
                                startOpId = newTrialOperationId()
                            },
                            onSaveDraftToLibrary = { draft, targetStyleId ->
                                if (busy) return@DistillTrialGenerateView
                                busy = true
                                uiScope.launch {
                                    try {
                                        trialService.saveTask(
                                            draft.copy(
                                                id = Uuid.random().toString(),
                                                styleId = targetStyleId,
                                                revision = 0,
                                                builtIn = false,
                                            ),
                                        )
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
                            onGoToTrialSetup = {
                                if (setupDraft.selectedQuestions.isEmpty()) {
                                    onNotify(context.getString(R.string.distill_trial_need_questions), false, null, null)
                                } else {
                                    activeSection = DistillTrialSection.TRIALS
                                    subScreen = TrialSubScreen.Hub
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
                                        val reqToRun = screen.startRequest.copy(previewHash = screen.preview.previewHash)
                                        val started = trialService.start(reqToRun)
                                        DistillTrialSessionStore.saveGroupOrigin(
                                            context = context,
                                            config = TrialGroupOriginConfig(
                                                groupId = started.id,
                                                useAssistant = reqToRun.assistantId != null,
                                                assistantId = reqToRun.assistantId,
                                                identity = reqToRun.identity,
                                                candidateId = reqToRun.candidateId,
                                                versionId = reqToRun.versionId,
                                            ),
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
                            HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))

                            if (loadingLibrary && library == null) {
                                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(modifier = Modifier.size(26.dp))
                                }
                            } else if (library == null && libraryLoadError) {
                                Box(modifier = Modifier.weight(1f).fillMaxWidth().padding(AppSpacing.lg), contentAlignment = Alignment.Center) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.distill_trial_library_load_failed),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                        OutlinedButton(onClick = { libraryRefreshTick++ }) {
                                            Text(stringResource(R.string.distill_retry))
                                        }
                                    }
                                }
                            } else {
                                val lib = library ?: DistillTrialLibrary(emptyList(), emptyList(), emptyList())
                                when (activeSection) {
                                    DistillTrialSection.TRIALS -> {
                                        val quickTasks = remember(lib.tasks) {
                                            lib.tasks.filterNot { it.deleted }.take(3)
                                        }
                                        TrialRunsAndSetupSection(
                                            groups = lib.groups,
                                            quickTasks = quickTasks,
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
                                            onQuickToggleTask = { task ->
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
                                            onExplainBlocked = { msg -> onNotify(msg, false, null, null) },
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
                                                        if (preview != null && preview.temporarilyEnabled.isNotEmpty()) {
                                                            subScreen = TrialSubScreen.StartPreview(req, preview)
                                                            return@launch
                                                        }
                                                        val finalReq = req.copy(previewHash = preview?.previewHash)
                                                        val started = trialService.start(finalReq)
                                                        DistillTrialSessionStore.saveGroupOrigin(
                                                            context = context,
                                                            config = TrialGroupOriginConfig(
                                                                groupId = started.id,
                                                                useAssistant = finalReq.assistantId != null,
                                                                assistantId = finalReq.assistantId,
                                                                identity = finalReq.identity,
                                                                candidateId = finalReq.candidateId,
                                                                versionId = finalReq.versionId,
                                                            ),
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
                                            onGoToTrialSetup = {
                                                if (setupDraft.selectedQuestions.isEmpty()) {
                                                    onNotify(context.getString(R.string.distill_trial_need_questions), false, null, null)
                                                } else {
                                                    activeSection = DistillTrialSection.TRIALS
                                                }
                                            },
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
                                val updated = updater.saveItem(styleId, cand.id, cand.revision, itemId, st, expand)
                                if (updated != null && snapshotCandidateExtra?.id == updated.id) {
                                    snapshotCandidateExtra = updated
                                }
                                onNotify(context.getString(R.string.distill_candidate_edit_saved), false, null, null)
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
            onSaveCandidateItemEditSilent = onUpdateCandidateItem?.let { updater ->
                { candId, expectedRev, itemId, st, expand ->
                    updater.saveItem(styleId, candId, expectedRev, itemId, st, expand).also { updated ->
                        if (updated != null && snapshotCandidateExtra?.id == updated.id) snapshotCandidateExtra = updated
                    }
                }
            },
            flushScope = uiScope,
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
                onNotify(context.getString(R.string.distill_trial_reextract_unavailable), false, null, null)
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
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.surfaceContainerLow,
        border = BorderStroke(0.65.dp, colors.outlineVariant.copy(alpha = 0.55f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .height(32.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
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
                    shape = MaterialTheme.shapes.extraSmall,
                    color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
                    contentColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .testTag("distill_trial_tab_${sec.key}"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrialRunsAndSetupSection(
    groups: List<DistillTrialSummary>,
    quickTasks: List<DistillTrialTask>,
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
    onQuickToggleTask: (DistillTrialTask) -> Unit,
    onOpenTaskBank: () -> Unit,
    onAddTempTask: () -> Unit,
    onOpenAiGenerate: () -> Unit,
    onEditSelectedForRun: (DistillTrialTask) -> Unit,
    onRemoveSelected: (String) -> Unit,
    onOpenProviders: () -> Unit,
    onExplainBlocked: (String) -> Unit,
    onPreviewStart: () -> Unit,
    onStartDirect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var assistantMenuOpen by remember { mutableStateOf(false) }
    var candidateMenuOpen by remember { mutableStateOf(false) }
    var versionMenuOpen by remember { mutableStateOf(false) }
    var sourceExpanded by remember { mutableStateOf(sourceChoice !is DistillTrialSourceChoice.Current) }
    var identityExpanded by remember { mutableStateOf(false) }
    var modelExpanded by remember { mutableStateOf(false) }

    val selectedIds = remember(setupDraft.selectedQuestions) {
        setupDraft.selectedQuestions.mapTo(HashSet()) { it.task.id }
    }

    val sourceSummary = when (sourceChoice) {
        DistillTrialSourceChoice.Current -> stringResource(R.string.distill_trial_source_current)
        is DistillTrialSourceChoice.Candidate -> {
            val idx = openCandidates.indexOfFirst { it.id == sourceChoice.candidateId }
            if (idx >= 0) stringResource(R.string.distill_trial_source_candidate_named, idx + 1)
            else stringResource(R.string.distill_trial_source_candidate)
        }
        is DistillTrialSourceChoice.Version -> {
            val ver = versions.firstOrNull { it.id == sourceChoice.versionId }
            if (ver != null) {
                val num = stringResource(R.string.distill_trial_version_number, ver.versionNumber)
                if (ver.name.isNotBlank()) "$num · ${ver.name}" else num
            } else {
                stringResource(R.string.distill_trial_source_version)
            }
        }
    }

    val identitySummary = if (setupDraft.useAssistant) {
        val selectedAssistant = settings.assistants.firstOrNull {
            it.id.toString() == setupDraft.assistantId
        } ?: settings.assistants.firstOrNull()
        selectedAssistant?.let { a -> a.name.ifBlank { stringResource(assistantNameFallback(a.id)) } }
            ?: stringResource(R.string.distill_trial_no_assistants)
    } else if (setupDraft.identity.trim() == me.rerere.rikkihub.data.distill.DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY ||
        setupDraft.identity.isBlank()
    ) {
        stringResource(R.string.distill_trial_identity_default_summary)
    } else {
        stringResource(R.string.distill_trial_identity_custom_summary)
    }

    val modelSummary = setupDraft.writingModel?.modelName?.takeIf { it.isNotBlank() }
        ?: configDefaultModel?.modelName?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.distill_trial_model_default_summary)

    Column(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Existing trial groups (frameless list with hairline dividers)
            if (groups.isNotEmpty()) {
                item("groups_header") {
                    Text(
                        text = stringResource(R.string.distill_trial_groups_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                itemsIndexed(groups, key = { _, g -> g.id }) { idx, group ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (idx > 0) {
                            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.45f))
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .clickable { onOpenGroup(group.id) }
                                .padding(horizontal = 4.dp, vertical = 10.dp)
                                .testTag("distill_trial_group_row_${group.id}"),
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
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                            if (group.status == "running") {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            }
                        }
                    }
                }
                item("groups_divider") {
                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
                }
            }

            // 1. Selected Questions FIRST (highest priority action — visible immediately without scrolling)
            item("setup_questions") {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_trial_selected_questions, setupDraft.selectedQuestions.size),
                        style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (setupDraft.selectedQuestions.isEmpty()) {
                        Text(
                            text = stringResource(R.string.distill_trial_selected_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                        if (quickTasks.isNotEmpty()) {
                            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    quickTasks.forEachIndexed { idx, task ->
                                        CliChoiceChip(
                                            label = task.displayTitle("#", idx),
                                            selected = task.id in selectedIds,
                                            onClick = { onQuickToggleTask(task) },
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            setupDraft.selectedQuestions.forEachIndexed { idx, entry ->
                                if (idx > 0) {
                                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.45f))
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 2.dp, vertical = 6.dp),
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
                                                style = MaterialTheme.typography.bodyMedium,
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
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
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

            // 2. Compact 42dp expandable settings rows (Style Source / Writing Identity / Writing Model)
            item("setup_options") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))

                    // Style Source row
                    TrialExpandableSettingRow(
                        title = stringResource(R.string.distill_trial_source_label),
                        summary = sourceSummary,
                        expanded = sourceExpanded,
                        onToggle = { sourceExpanded = !sourceExpanded },
                    )
                    if (sourceExpanded) {
                        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                            FlowRow(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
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
                                        val selectedVerLabel = selectedVer?.let { v ->
                                            val num = stringResource(R.string.distill_trial_version_number, v.versionNumber)
                                            if (v.name.isNotBlank()) "$num · ${v.name}" else num
                                        } ?: stringResource(R.string.distill_trial_source_version)
                                        CliChoiceChip(
                                            label = selectedVerLabel,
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
                                                val num = stringResource(R.string.distill_trial_version_number, ver.versionNumber)
                                                val vLabel = if (ver.name.isNotBlank()) "$num · ${ver.name}" else num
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
                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.45f))

                    // Writing Identity row
                    TrialExpandableSettingRow(
                        title = stringResource(R.string.distill_trial_identity_label),
                        summary = identitySummary,
                        expanded = identityExpanded,
                        isError = setupDraft.useAssistant && settings.assistants.isEmpty(),
                        onToggle = { identityExpanded = !identityExpanded },
                    )
                    if (identityExpanded) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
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
                            } else if (settings.assistants.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.distill_trial_no_assistants),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.error,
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
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.45f))

                    // Writing Model row
                    TrialExpandableSettingRow(
                        title = stringResource(R.string.distill_trial_model_label),
                        summary = modelSummary,
                        expanded = modelExpanded,
                        onToggle = { modelExpanded = !modelExpanded },
                    )
                    if (modelExpanded) {
                        Column(modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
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
            }
        }

        // Sticky thumb-reachable start bar (dimmed-but-clickable when prerequisites are missing)
        val canStart = !busy &&
            styleReady &&
            setupDraft.selectedQuestions.isNotEmpty() &&
            (!setupDraft.useAssistant || settings.assistants.isNotEmpty())

        val handleBlockedClick: () -> Unit = {
            when {
                !styleReady -> onExplainBlocked(context.getString(R.string.distill_trial_need_style_ready))
                setupDraft.selectedQuestions.isEmpty() -> {
                    onExplainBlocked(context.getString(R.string.distill_trial_need_questions))
                    onOpenTaskBank()
                }
                setupDraft.useAssistant && settings.assistants.isEmpty() -> {
                    identityExpanded = true
                    onExplainBlocked(context.getString(R.string.distill_trial_no_assistants))
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .composerSurface()
                .navigationBarsPadding(),
        ) {
            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { if (canStart) onPreviewStart() else handleBlockedClick() },
                    enabled = !busy,
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .alpha(if (canStart) 1f else 0.45f)
                        .testTag("distill_trial_preview_btn"),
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
                    onClick = { if (canStart) onStartDirect() else handleBlockedClick() },
                    enabled = !busy,
                    modifier = Modifier
                        .weight(1.2f)
                        .height(40.dp)
                        .alpha(if (canStart) 1f else 0.45f)
                        .testTag("distill_trial_start_btn"),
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

@Composable
private fun TrialExpandableSettingRow(
    title: String,
    summary: String,
    expanded: Boolean,
    isError: Boolean = false,
    onToggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(42.dp)
            .clickable(onClick = onToggle)
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
        )
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) colors.error else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
            contentDescription = null,
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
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

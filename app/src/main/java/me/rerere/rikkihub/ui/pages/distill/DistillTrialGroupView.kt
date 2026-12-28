package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.Lock
import me.rerere.hugeicons.stroke.LockOpen
import me.rerere.hugeicons.stroke.MessageEdit01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Translate
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.ai.supportsTextTranslation
import me.rerere.rikkihub.data.ai.translationModel
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillReceiptStatus
import me.rerere.rikkihub.data.distill.DistillTrialFeedback
import me.rerere.rikkihub.data.distill.DistillTrialGroup
import me.rerere.rikkihub.data.distill.DistillTrialNext
import me.rerere.rikkihub.data.distill.DistillTrialNote
import me.rerere.rikkihub.data.distill.DistillTrialNotes
import me.rerere.rikkihub.data.distill.DistillTrialPiece
import me.rerere.rikkihub.data.distill.DistillTrialResult
import me.rerere.rikkihub.data.distill.DistillTrialRound
import me.rerere.rikkihub.data.distill.DistillTrialService
import me.rerere.rikkihub.data.distill.DistillTrialTask
import me.rerere.rikkihub.data.distill.DistillUsageState
import me.rerere.rikkihub.data.model.QuickMessage
import me.rerere.rikkihub.ui.components.ai.ModelListSheet
import me.rerere.rikkihub.ui.components.ai.rememberModelListState
import me.rerere.rikkihub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkihub.ui.components.richtext.withAnchors
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.LoadingTrack
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.pages.translator.TranslationLanguageSelector
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.composerSurface
import org.koin.compose.koinInject
import java.util.Locale
import kotlin.uuid.Uuid

private val TrialDefaultNotePresets = listOf(
    Triple("6e6f7465-0000-4000-8000-000000000001", R.string.note_preset_ok, R.string.note_preset_ok_content),
    Triple("6e6f7465-0000-4000-8000-000000000002", R.string.note_preset_no, R.string.note_preset_no_content),
    Triple("6e6f7465-0000-4000-8000-000000000003", R.string.note_preset_more, R.string.note_preset_more_content),
    Triple("6e6f7465-0000-4000-8000-000000000004", R.string.note_preset_plain, R.string.note_preset_plain_content),
)

private object TrialMenuAnnotateKey
private object TrialMenuKeepKey
private object TrialMenuTranslateKey
private object TrialMenuSampleKey

private data class TrialNoteEditorDraft(
    val pieceId: String,
    val existingId: String?,
    val start: Int,
    val end: Int,
    val quote: String,
    val comment: String,
    val keep: Boolean,
)

private data class TrialSamplePromptDraft(
    val title: String,
    val text: String,
)

private data class TrialTranslateSelection(
    val pieceId: String,
    val text: String,
    val resolvedSpan: ResolvedTrialNoteSpan?,
)

private enum class TrialGroupSubView {
    READ,
    TUNE,
    ROUND_STYLE,
}

@Composable
internal fun DistillTrialGroupScreen(
    groupId: String,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    tuningModel: DistillModelSelection?,
    trialService: DistillTrialService,
    onTuningModelChange: (DistillModelSelection?) -> Unit,
    onOpenProviders: () -> Unit,
    onCopyText: (String) -> Unit,
    onNotify: (message: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    onOpenCandidateById: (candidateId: String) -> Unit,
    onAdoptRoundStyle: (groupId: String, roundId: String) -> Unit,
    onSaveAsReadingSample: (title: String, text: String) -> Unit,
    onNewGroupFromCurrent: (groupId: String, questions: List<DistillTrialTask>, model: DistillModelSelection) -> Unit,
    onGroupSummaryChanged: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uiScope = rememberCoroutineScope()

    var group by remember(groupId) { mutableStateOf<DistillTrialGroup?>(null) }
    var loading by remember(groupId) { mutableStateOf(true) }
    var busy by remember(groupId) { mutableStateOf(false) }
    var refreshTick by remember(groupId) { mutableIntStateOf(0) }

    val session = remember(groupId) { DistillTrialSessionStore.groupSession(groupId) }
    var selectedRoundId by remember(groupId) { mutableStateOf(session.selectedRoundId) }
    var selectedQuestionId by remember(groupId) { mutableStateOf(session.selectedQuestionId) }
    var subView by remember(groupId) { mutableStateOf(TrialGroupSubView.READ) }
    var tuneDefaultAdjust by remember(groupId) { mutableStateOf(true) }

    // Compare mode state
    var compareRoundId by remember(groupId) { mutableStateOf<String?>(null) }
    var compareShowDiff by remember(groupId) { mutableStateOf(false) }

    // Active piece result cache (loaded on demand; never stored in SavedState)
    val pieceCache = remember(groupId) { mutableStateMapOf<String, DistillTrialResult>() }
    var loadingPieceId by remember(groupId) { mutableStateOf<String?>(null) }

    // Inline note editor / translation / save-sample dialog
    var noteDraft by remember(groupId) { mutableStateOf<TrialNoteEditorDraft?>(null) }
    var translateSelection by remember(groupId) { mutableStateOf<TrialTranslateSelection?>(null) }
    var sampleDraft by remember(groupId) { mutableStateOf<TrialSamplePromptDraft?>(null) }
    var overallDraftsLoadedTick by remember(groupId) { mutableIntStateOf(0) }

    // Pending operationId for confirm-review / retry
    var reviewConfirmOpId by remember(groupId) { mutableStateOf(newTrialOperationId()) }
    var reviewConfirmResend by remember(groupId) { mutableStateOf(false) }

    suspend fun reloadGroup(silent: Boolean = false) {
        if (!silent && group == null) loading = true
        try {
            val loaded = trialService.group(groupId)
            val prevStatus = group?.summary?.status
            val prevRoundCount = group?.rounds?.size ?: 0
            group = loaded
            // Keep selected question stable across round switches; default to latest round on first load or when a new round arrives.
            val rounds = loaded.rounds
            if (selectedRoundId == null || rounds.none { it.id == selectedRoundId } || rounds.size > prevRoundCount) {
                selectedRoundId = rounds.lastOrNull()?.id
            }
            if (selectedQuestionId == null || loaded.questions.none { it.id == selectedQuestionId }) {
                selectedQuestionId = loaded.questions.firstOrNull()?.id
            }
            DistillTrialSessionStore.updateGroupSession(groupId) {
                it.copy(selectedRoundId = selectedRoundId, selectedQuestionId = selectedQuestionId)
            }
            if (prevStatus != null && prevStatus != loaded.summary.status) {
                onGroupSummaryChanged()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!silent) {
                val msg = context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e)))
                onNotify(msg, true, null, null)
            }
        } finally {
            loading = false
        }
    }

    LaunchedEffect(groupId, refreshTick) {
        reloadGroup(silent = false)
    }

    val activeGroup = group
    val activeRound = activeGroup?.rounds?.firstOrNull { it.id == selectedRoundId }
        ?: activeGroup?.rounds?.lastOrNull()
    val activeQuestion = activeGroup?.questions?.firstOrNull { it.id == selectedQuestionId }
        ?: activeGroup?.questions?.firstOrNull()
    val activePiece = if (activeRound != null && activeQuestion != null) {
        activeRound.pieceForQuestion(activeQuestion.id)
    } else null

    val isGroupPolling = activeGroup != null && (
        activeGroup.summary.status == "running" ||
            activeGroup.rounds.lastOrNull()?.pieces?.any { it.status == "queued" || it.status == "running" } == true
        )

    // Poll cleanly while running; stops automatically on terminal states or disposal.
    LaunchedEffect(groupId, isGroupPolling) {
        if (!isGroupPolling) return@LaunchedEffect
        while (true) {
            delay(1500L)
            reloadGroup(silent = true)
        }
    }

    // Clear ephemeral selection/note docks when switching to another piece.
    LaunchedEffect(activePiece?.id) {
        noteDraft = null
        translateSelection = null
    }

    // Load active piece full result on demand when piece identity/status/revision changes.
    LaunchedEffect(activePiece?.id, activePiece?.status, activePiece?.reviewRevision, activeGroup?.summary?.revision) {
        val piece = activePiece ?: return@LaunchedEffect
        loadingPieceId = piece.id
        runCatching { trialService.piece(piece.id) }
            .onSuccess { pieceCache[piece.id] = it }
        if (loadingPieceId == piece.id) loadingPieceId = null
    }

    // Load compare piece on demand when Compare mode is active.
    val compareRound = activeGroup?.rounds?.firstOrNull { it.id == compareRoundId }
    val comparePiece = if (compareRound != null && activeQuestion != null) {
        compareRound.pieceForQuestion(activeQuestion.id)
    } else null
    LaunchedEffect(comparePiece?.id, comparePiece?.status, comparePiece?.reviewRevision) {
        val piece = comparePiece ?: return@LaunchedEffect
        if (pieceCache[piece.id]?.piece?.reviewRevision != piece.reviewRevision ||
            pieceCache[piece.id]?.piece?.status != piece.status
        ) {
            runCatching { trialService.piece(piece.id) }.onSuccess { pieceCache[piece.id] = it }
        }
    }

    // Preload review summaries and cold-start local overall drafts for active round pieces when entering Tune view.
    LaunchedEffect(subView, activeRound?.id, activeGroup?.summary?.revision) {
        if (subView != TrialGroupSubView.TUNE || activeRound == null) return@LaunchedEffect
        var loadedAnyDraft = false
        activeRound.pieces.distinctBy { it.id }.forEach { p ->
            val result = if (pieceCache[p.id]?.piece?.reviewRevision != p.reviewRevision) {
                runCatching { trialService.piece(p.id) }.getOrNull()?.also { pieceCache[p.id] = it }
            } else {
                pieceCache[p.id]
            }
            if (result != null) {
                DistillTrialSessionStore.loadOverallDraft(
                    context = context,
                    pieceId = p.id,
                    serverRevision = result.piece.reviewRevision,
                    serverOverall = result.review.overall,
                )
                loadedAnyDraft = true
            }
        }
        if (loadedAnyDraft) overallDraftsLoadedTick++
    }

    // Picking another passage moves a half-written new note there instead of wiping its text.
    fun startNote(next: TrialNoteEditorDraft) {
        val unsaved = noteDraft?.takeIf { it.existingId == null && it.pieceId == next.pieceId }?.comment.orEmpty()
        noteDraft = next.copy(comment = unsaved)
    }

    BackHandler(enabled = sampleDraft != null || translateSelection != null || noteDraft != null || subView != TrialGroupSubView.READ) {
        when {
            sampleDraft != null -> sampleDraft = null
            translateSelection != null -> translateSelection = null
            noteDraft != null -> noteDraft = null
            subView != TrialGroupSubView.READ -> subView = TrialGroupSubView.READ
        }
    }

    suspend fun savePieceNotes(
        pieceId: String,
        reviewRevision: Long,
        notes: List<DistillTrialNote>,
        overall: String,
        clearOverallDraft: Boolean = false,
        toastMsg: String? = null,
        undoLabel: String? = null,
        undoNotes: List<DistillTrialNote>? = null,
        undoOverall: String? = null,
    ): Boolean {
        busy = true
        return try {
            val saved = trialService.saveNotes(
                DistillTrialNotes(
                    pieceId = pieceId,
                    reviewRevision = reviewRevision,
                    notes = notes,
                    overall = overall,
                ),
            )
            if (clearOverallDraft) {
                DistillTrialSessionStore.clearOverallDraft(context, pieceId, saved.reviewRevision)
            } else {
                DistillTrialSessionStore.rebaseOverallDraft(context, pieceId, reviewRevision, saved.reviewRevision, saved.overall)
            }
            val refreshed = runCatching { trialService.piece(pieceId) }.getOrNull()
            if (refreshed != null) {
                pieceCache[pieceId] = refreshed
            } else {
                pieceCache[pieceId]?.let { prev ->
                    pieceCache[pieceId] = prev.copy(
                        piece = prev.piece.copy(reviewRevision = saved.reviewRevision),
                        review = saved,
                    )
                }
            }
            reloadGroup(silent = true)
            if (toastMsg != null) {
                onNotify(
                    toastMsg,
                    false,
                    undoLabel,
                    if (undoNotes != null && undoOverall != null) {
                        {
                            uiScope.launch {
                                val latestRev = pieceCache[pieceId]?.piece?.reviewRevision ?: saved.reviewRevision
                                savePieceNotes(
                                    pieceId = pieceId,
                                    reviewRevision = latestRev,
                                    notes = undoNotes,
                                    overall = undoOverall,
                                )
                            }
                        }
                    } else null,
                )
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
            false
        } finally {
            busy = false
        }
    }

    suspend fun executeNext(request: DistillTrialNext): Boolean {
        busy = true
        return try {
            trialService.next(request)
            onGroupSummaryChanged()
            reloadGroup(silent = true)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
            false
        } finally {
            busy = false
        }
    }

    if (loading && activeGroup == null) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(modifier = Modifier.size(28.dp))
        }
        return
    }
    if (activeGroup == null || activeRound == null) {
        Column(
            modifier = modifier.fillMaxSize().padding(AppSpacing.md),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.distill_trial_err_not_found),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = onBack) {
                Text(stringResource(R.string.distill_close))
            }
        }
        return
    }

    // ---- Sub-views: Tuning & Rewrite / Round Style Inspection ----
    when (subView) {
        TrialGroupSubView.TUNE -> {
            DistillTrialTuneView(
                group = activeGroup,
                baseRound = activeRound,
                pieceCache = pieceCache,
                overallDraftsVersion = overallDraftsLoadedTick,
                initialAdjust = tuneDefaultAdjust,
                settings = settings,
                configDefaultModel = configDefaultModel,
                tuningModel = tuningModel,
                busy = busy,
                onTuningModelChange = onTuningModelChange,
                onOpenProviders = onOpenProviders,
                onSubmit = { nextReq, dirtyOverallsToSave ->
                    uiScope.launch {
                        // Flush any dirty local overall-review drafts on selected feedback pieces first,
                        // updating their reviewRevision before calling service.next().
                        var updatedFeedback = nextReq.feedback
                        for ((pId, draftText) in dirtyOverallsToSave) {
                            val res = pieceCache[pId] ?: continue
                            val ok = savePieceNotes(
                                pieceId = pId,
                                reviewRevision = res.piece.reviewRevision,
                                notes = res.review.notes,
                                overall = draftText,
                                clearOverallDraft = true,
                            )
                            if (!ok) return@launch
                            val newRev = pieceCache[pId]?.piece?.reviewRevision ?: (res.piece.reviewRevision + 1)
                            updatedFeedback = updatedFeedback.map { fb ->
                                if (fb.pieceId == pId) fb.copy(reviewRevision = newRev) else fb
                            }
                        }
                        val latestGroupRev = group?.summary?.revision ?: nextReq.expectedGroupRevision
                        val ok = executeNext(
                            nextReq.copy(
                                expectedGroupRevision = latestGroupRev,
                                feedback = updatedFeedback,
                            ),
                        )
                        if (ok) {
                            reviewConfirmOpId = newTrialOperationId()
                            reviewConfirmResend = false
                            subView = TrialGroupSubView.READ
                        }
                    }
                },
                onBack = { subView = TrialGroupSubView.READ },
                modifier = modifier,
            )
            return
        }
        TrialGroupSubView.ROUND_STYLE -> {
            DistillTrialRoundStyleView(
                round = activeRound,
                onCopyText = onCopyText,
                onAdoptStyle = { onAdoptRoundStyle(activeGroup.summary.id, activeRound.id) },
                onBack = { subView = TrialGroupSubView.READ },
                modifier = modifier,
            )
            return
        }
        TrialGroupSubView.READ -> Unit
    }

    // ---- Main Group Reader View ----
    Column(modifier = modifier.fillMaxSize().testTag("distill_trial_group_screen")) {
        // Group top bar: back + title + status badge + stop/refresh/new group
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IconButton(onClick = onBack, modifier = Modifier.size(32.dp).testTag("distill_trial_group_back")) {
                    Icon(HugeIcons.ArrowLeft01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = activeGroup.summary.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val st = activeGroup.summary.status
                        TrialCompactBadge(
                            text = stringResource(distillTrialGroupStatusLabelRes(st)),
                            highlighted = st == "running" || st == "review",
                            isError = st == "failed" || st == "unconfirmed",
                        )
                        if (activeGroup.summary.errorCode != null) {
                            Text(
                                text = stringResource(distillTrialErrorLabelRes(activeGroup.summary.errorCode)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (activeGroup.summary.status == "running") {
                    TextButton(
                        onClick = {
                            uiScope.launch {
                                busy = true
                                try {
                                    trialService.stop(activeGroup.summary.id)
                                    onGroupSummaryChanged()
                                    reloadGroup(silent = true)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    onNotify(context.getString(distillTrialErrorLabelRes(extractTrialErrorCode(e))), true, null, null)
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp).testTag("distill_trial_stop_btn"),
                    ) {
                        Icon(HugeIcons.Stop, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.distill_trial_stop), style = MaterialTheme.typography.labelMedium)
                    }
                } else {
                    TextButton(
                        onClick = { onNewGroupFromCurrent(activeGroup.summary.id, activeGroup.questions, activeGroup.model) },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(stringResource(R.string.distill_trial_new_group_from), style = MaterialTheme.typography.labelMedium)
                    }
                }
                IconButton(
                    onClick = { refreshTick++ },
                    modifier = Modifier.size(30.dp),
                ) {
                    Icon(HugeIcons.Refresh01, stringResource(R.string.distill_trial_refresh), modifier = Modifier.size(16.dp))
                }
            }
        }

        // Round switcher + Round Style & Adopt quick buttons
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                contentPadding = PaddingValues(horizontal = AppSpacing.sm),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(activeGroup.rounds, key = { it.id }) { round ->
                    CliChoiceChip(
                        label = stringResource(R.string.distill_trial_round_label, round.ordinal),
                        selected = round.id == activeRound.id,
                        onClick = {
                            selectedRoundId = round.id
                            if (compareRoundId == round.id) compareRoundId = null
                            DistillTrialSessionStore.updateGroupSession(groupId) { it.copy(selectedRoundId = round.id) }
                        },
                        modifier = Modifier.testTag("distill_trial_round_chip_${round.ordinal}"),
                    )
                }
                item("round_style") {
                    TextButton(
                        onClick = { subView = TrialGroupSubView.ROUND_STYLE },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp),
                    ) {
                        Icon(HugeIcons.Eye, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.distill_trial_round_style), style = MaterialTheme.typography.labelMedium)
                    }
                }
                item("adopt_style") {
                    TextButton(
                        onClick = { onAdoptRoundStyle(activeGroup.summary.id, activeRound.id) },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp).testTag("distill_trial_adopt_round_style"),
                    ) {
                        Icon(HugeIcons.CheckmarkCircle02, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.distill_trial_adopt_style), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        // Question switcher (only shown when >1 question)
        if (activeGroup.questions.size > 1) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    contentPadding = PaddingValues(horizontal = AppSpacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(activeGroup.questions, key = { _, q -> q.id }) { idx, q ->
                        val p = activeRound.pieceForQuestion(q.id)
                        val inherited = p?.let { inheritedRoundOrdinal(activeGroup, activeRound, it) }
                        val inheritedText = inherited?.let { stringResource(R.string.distill_trial_round_label, it) }
                        val baseLabel = q.displayTitle("#", idx)
                        val label = buildString {
                            append(baseLabel)
                            if (inheritedText != null) {
                                append(" · ")
                                append(inheritedText)
                            }
                            if (p != null && p.status != "completed") {
                                append(" · ")
                                append(stringResource(distillTrialPieceStatusLabelRes(p.status)))
                            }
                        }
                        CliChoiceChip(
                            label = label,
                            selected = q.id == activeQuestion?.id,
                            onClick = {
                                selectedQuestionId = q.id
                                DistillTrialSessionStore.updateGroupSession(groupId) { it.copy(selectedQuestionId = q.id) }
                            },
                            modifier = Modifier.testTag("distill_trial_question_chip_${q.id}"),
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        // Pending Candidate Review Banner (when status == "review" && pendingCandidateId != null)
        val pendingCandId = activeGroup.pendingCandidateId
        if (activeGroup.summary.status == "review" && pendingCandId != null) {
            val reviewPlan = activeGroup.pendingReview
            val baseRound = activeGroup.rounds.firstOrNull { it.id == reviewPlan?.baseRoundId } ?: activeGroup.rounds.last()
            val rewriteIds = reviewPlan?.rewriteQuestionIds.orEmpty()
            val lockedIds = reviewPlan?.lockedBlockIds.orEmpty()
            val hasUnconfirmedInRewrite = rewriteIds.any { qId ->
                baseRound.pieceForQuestion(qId)?.status == "unconfirmed"
            }
            var reviewDetailExpanded by remember(pendingCandId) { mutableStateOf(false) }

            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.fillMaxWidth().testTag("distill_trial_review_banner"),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.sm, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp))
                        Text(
                            text = stringResource(R.string.distill_trial_review_banner_title),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (activeGroup.adjustmentText.isNotBlank()) {
                            IconButton(
                                onClick = { reviewDetailExpanded = !reviewDetailExpanded },
                                modifier = Modifier.size(26.dp),
                            ) {
                                Icon(
                                    if (reviewDetailExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                    null,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.distill_trial_review_banner_desc),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (reviewDetailExpanded && activeGroup.adjustmentText.isNotBlank()) {
                        SelectionContainer {
                            Text(
                                text = activeGroup.adjustmentText,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 160.dp)
                                    .verticalScroll(rememberScrollState())
                                    .clip(MaterialTheme.shapes.small)
                                    .background(MaterialTheme.colorScheme.surface)
                                    .padding(8.dp),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    if (hasUnconfirmedInRewrite) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.clickable { reviewConfirmResend = !reviewConfirmResend },
                        ) {
                            Checkbox(
                                checked = reviewConfirmResend,
                                onCheckedChange = { reviewConfirmResend = it },
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = stringResource(R.string.distill_trial_tune_confirm_unconfirmed),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onOpenCandidateById(pendingCandId) },
                            enabled = !busy,
                            modifier = Modifier.weight(1f).testTag("distill_trial_review_open_cand"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_trial_review_open_candidate),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Button(
                            onClick = {
                                uiScope.launch {
                                    val ok = executeNext(
                                        DistillTrialNext(
                                            groupId = activeGroup.summary.id,
                                            operationId = reviewConfirmOpId,
                                            baseRoundId = baseRound.id,
                                            expectedGroupRevision = activeGroup.summary.revision,
                                            rewriteQuestionIds = rewriteIds,
                                            lockedBlockIds = lockedIds,
                                            adjust = false,
                                            candidateId = pendingCandId,
                                            confirmResend = reviewConfirmResend,
                                        ),
                                    )
                                    if (ok) {
                                        reviewConfirmOpId = newTrialOperationId()
                                        reviewConfirmResend = false
                                    }
                                }
                            },
                            enabled = !busy && (!hasUnconfirmedInRewrite || reviewConfirmResend),
                            modifier = Modifier.weight(1f).testTag("distill_trial_review_confirm_rewrite"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_trial_review_confirm_rewrite),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }

        // ---- Bounded Single Scroll Reading Area ----
        val piece = activePiece
        val pieceResult = piece?.let { pieceCache[it.id] }
        val compareResult = comparePiece?.let { pieceCache[it.id] }

        if (piece == null || activeQuestion == null) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
            }
        } else {
            val inheritedFrom = inheritedRoundOrdinal(activeGroup, activeRound, piece)
            val activeQuestionIndex = activeGroup.questions.indexOfFirst { it.id == activeQuestion.id }.coerceAtLeast(0)
            val scrollState = rememberScrollState(initial = DistillTrialSessionStore.scrollOffset(piece.id))

            LaunchedEffect(piece.id, scrollState) {
                val targetScroll = DistillTrialSessionStore.scrollOffset(piece.id)
                if (scrollState.value != targetScroll) {
                    scrollState.scrollTo(targetScroll)
                }
                snapshotFlow { scrollState.value }
                    .distinctUntilChanged()
                    .collect { DistillTrialSessionStore.saveScrollOffset(piece.id, it) }
            }

            // Local overall-review draft keyed by pieceId + reviewRevision (cold-start persistent in noBackupFilesDir)
            val serverOverall = pieceResult?.review?.overall.orEmpty()
            val serverRev = pieceResult?.piece?.reviewRevision ?: piece.reviewRevision
            val pieceLoaded = pieceResult != null
            var overallEdited by remember(piece.id, serverRev, pieceLoaded) { mutableStateOf(false) }
            var overallText by remember(piece.id, serverRev, pieceLoaded) {
                mutableStateOf(
                    if (pieceLoaded) {
                        DistillTrialSessionStore.peekOverallDraft(piece.id, serverRev, serverOverall).overallDraft
                    } else "",
                )
            }
            LaunchedEffect(piece.id, serverRev, pieceLoaded, serverOverall) {
                if (!pieceLoaded) return@LaunchedEffect
                val restored = DistillTrialSessionStore.loadOverallDraft(context, piece.id, serverRev, serverOverall)
                if (!overallEdited) {
                    overallText = if (restored.dirty) restored.overallDraft else serverOverall
                }
            }
            val overallDirty = pieceLoaded && overallText != serverOverall

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Provenance + Author-only observation focus + Compare controls
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TrialCompactBadge(
                        text = stringResource(distillTrialPieceStatusLabelRes(piece.status)),
                        highlighted = piece.status == "running" || piece.status == "queued",
                        isError = piece.status == "failed" || piece.status == "unconfirmed",
                    )
                    if (inheritedFrom != null) {
                        TrialCompactBadge(
                            text = stringResource(R.string.distill_trial_inherited_round, inheritedFrom),
                            highlighted = false,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (activeGroup.rounds.size >= 2) {
                        val otherRound = compareRound ?: activeGroup.rounds.lastOrNull { it.id != activeRound.id }
                        if (otherRound != null) {
                            TextButton(
                                onClick = {
                                    compareRoundId = if (compareRoundId == null) otherRound.id else null
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp).testTag("distill_trial_compare_toggle"),
                            ) {
                                Text(
                                    text = if (compareRoundId == null) {
                                        stringResource(R.string.distill_trial_compare_with, otherRound.ordinal)
                                    } else {
                                        stringResource(R.string.distill_trial_compare_close)
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }

                // Collapsible 1-line prompt & source material bar so readers can always inspect the task
                TrialQuestionPromptBar(question = activeQuestion)

                // Compare round selector + diff toggle when comparing
                if (compareRound != null) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            activeGroup.rounds.filter { it.id != activeRound.id }.forEach { candidateRound ->
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_trial_round_label, candidateRound.ordinal),
                                    selected = candidateRound.id == compareRound.id,
                                    onClick = { compareRoundId = candidateRound.id },
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            CliChoiceChip(
                                label = stringResource(
                                    if (compareShowDiff) R.string.distill_trial_compare_side
                                    else R.string.distill_trial_compare_diff,
                                ),
                                selected = compareShowDiff,
                                onClick = { compareShowDiff = !compareShowDiff },
                            )
                        }
                    }
                }

                // Honest status banners for queued/running/failed/stopped/unconfirmed
                when (piece.status) {
                    "queued", "running" -> {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Text(
                                    text = stringResource(distillTrialPieceStatusLabelRes(piece.status)),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                    "failed", "stopped" -> {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (piece.errorCode != null) {
                                    FurnaceErrorDetailBanner(
                                        errorCode = piece.errorCode,
                                        isUnconfirmed = false,
                                    )
                                } else {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(HugeIcons.Alert02, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                                        Text(
                                            text = stringResource(distillTrialPieceStatusLabelRes(piece.status)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                                if (activeGroup.summary.status != "running") {
                                    OutlinedButton(
                                        onClick = {
                                            uiScope.launch {
                                                executeNext(
                                                    DistillTrialNext(
                                                        groupId = activeGroup.summary.id,
                                                        operationId = newTrialOperationId(),
                                                        baseRoundId = activeRound.id,
                                                        expectedGroupRevision = activeGroup.summary.revision,
                                                        rewriteQuestionIds = listOf(activeQuestion.id),
                                                        lockedBlockIds = activeRound.lockedBlockIds,
                                                        adjust = false,
                                                    ),
                                                )
                                            }
                                        },
                                        enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        modifier = Modifier.testTag("distill_trial_retry_piece"),
                                    ) {
                                        Text(stringResource(R.string.distill_trial_retry_piece), style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }
                    }
                    "unconfirmed" -> {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                            modifier = Modifier.fillMaxWidth().testTag("distill_trial_unconfirmed_banner"),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FurnaceErrorDetailBanner(
                                    errorCode = piece.errorCode,
                                    isUnconfirmed = true,
                                )
                                Text(
                                    text = stringResource(R.string.distill_trial_unconfirmed_banner),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                                if (activeGroup.summary.status != "running") {
                                    Button(
                                        onClick = {
                                            uiScope.launch {
                                                executeNext(
                                                    DistillTrialNext(
                                                        groupId = activeGroup.summary.id,
                                                        operationId = newTrialOperationId(),
                                                        baseRoundId = activeRound.id,
                                                        expectedGroupRevision = activeGroup.summary.revision,
                                                        rewriteQuestionIds = listOf(activeQuestion.id),
                                                        lockedBlockIds = activeRound.lockedBlockIds,
                                                        adjust = false,
                                                        confirmResend = true,
                                                    ),
                                                )
                                            }
                                        },
                                        enabled = !busy,
                                        modifier = Modifier.testTag("distill_trial_confirm_resend"),
                                    ) {
                                        Text(stringResource(R.string.distill_trial_confirm_resend))
                                    }
                                }
                            }
                        }
                    }
                }

                // ---- Reading Surface (Single or Compare) ----
                val rawText = pieceResult?.text.orEmpty()
                val notes = pieceResult?.review?.notes.orEmpty()

                if (loadingPieceId == piece.id && pieceResult == null) {
                    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp))
                    }
                } else if (rawText.isNotEmpty() || compareRound != null) {
                    if (compareRound != null && compareResult != null) {
                        TrialPieceComparePanel(
                            activeRoundOrdinal = activeRound.ordinal,
                            activeText = rawText,
                            compareRoundOrdinal = compareRound.ordinal,
                            compareText = compareResult.text,
                            showDiff = compareShowDiff,
                        )
                    } else {
                        val canAnnotate = piece.status != "running" && piece.status != "queued"
                        TrialReadableProseBox(
                            rawText = rawText,
                            notes = notes,
                            canAnnotate = canAnnotate,
                            onAnnotateSelection = { start, end, quote, keep ->
                                translateSelection = null
                                sampleDraft = null
                                startNote(TrialNoteEditorDraft(
                                    pieceId = piece.id,
                                    existingId = null,
                                    start = start,
                                    end = end,
                                    quote = quote,
                                    comment = "",
                                    keep = keep,
                                ))
                            },
                            onSelectionMismatch = {
                                onNotify(context.getString(R.string.distill_trial_err_select_again), true, null, null)
                            },
                            onTranslateSelection = { text, resolvedSpan ->
                                sampleDraft = null
                                translateSelection = TrialTranslateSelection(
                                    pieceId = piece.id,
                                    text = text,
                                    resolvedSpan = resolvedSpan,
                                )
                            },
                            onSaveSampleSelection = { quote ->
                                translateSelection = null
                                sampleDraft = TrialSamplePromptDraft(
                                    title = activeQuestion.displayTitle("#", activeQuestionIndex),
                                    text = quote,
                                )
                            },
                        )
                        if (canAnnotate && notes.isEmpty() && rawText.isNotBlank()) {
                            Text(
                                text = stringResource(R.string.distill_trial_annotate_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 2.dp),
                            )
                        }
                    }

                    // Quick piece action row: Copy, Whole-piece note, Save Sample
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            IconButton(
                                onClick = { if (rawText.isNotEmpty()) onCopyText(rawText) },
                                enabled = rawText.isNotEmpty(),
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(16.dp))
                            }
                            if (piece.status != "running" && piece.status != "queued") {
                                TextButton(
                                    onClick = {
                                        translateSelection = null
                                        sampleDraft = null
                                        startNote(TrialNoteEditorDraft(
                                            pieceId = piece.id,
                                            existingId = null,
                                            start = 0,
                                            end = 0,
                                            quote = "",
                                            comment = "",
                                            keep = false,
                                        ))
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp).testTag("distill_trial_add_note_btn"),
                                ) {
                                    Icon(HugeIcons.MessageEdit01, null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.distill_trial_note_general), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            if (rawText.isNotBlank()) {
                                TextButton(
                                    onClick = {
                                        translateSelection = null
                                        sampleDraft = TrialSamplePromptDraft(
                                            title = activeQuestion.displayTitle("#", activeQuestionIndex),
                                            text = rawText,
                                        )
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp).testTag("distill_trial_save_sample_btn"),
                                ) {
                                    Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.distill_trial_save_as_sample), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }

                // Receipt / Usage honest footer (zero footprint when not applicable)
                TrialPieceReceiptAndUsageRow(piece = piece)

                // ---- Saved Annotations List ----
                if (notes.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = stringResource(R.string.distill_trial_notes_title, notes.size),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        notes.sortedBy { it.start }.forEach { note ->
                            TrialNoteItemCard(
                                note = note,
                                enabled = !busy && piece.status != "running" && piece.status != "queued",
                                onEdit = {
                                    noteDraft = TrialNoteEditorDraft(
                                        pieceId = piece.id,
                                        existingId = note.id,
                                        start = note.start,
                                        end = note.end,
                                        quote = note.quote,
                                        comment = note.comment,
                                        keep = note.keep,
                                    )
                                },
                                onDelete = {
                                    val nextNotes = notes.filterNot { it.id == note.id }
                                    uiScope.launch {
                                        savePieceNotes(
                                            pieceId = piece.id,
                                            reviewRevision = serverRev,
                                            notes = nextNotes,
                                            overall = serverOverall,
                                            toastMsg = context.getString(R.string.distill_trial_note_deleted_toast),
                                            undoLabel = context.getString(R.string.distill_undo),
                                            undoNotes = notes,
                                            undoOverall = serverOverall,
                                        )
                                    }
                                },
                            )
                        }
                    }
                }

                // ---- Overall Review Draft Box (saved locally until explicitly saved or submitted) ----
                if (pieceLoaded && piece.status != "running" && piece.status != "queued") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_trial_overall_label),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            if (overallDirty) {
                                TrialCompactBadge(
                                    text = stringResource(R.string.distill_trial_overall_draft_badge),
                                    highlighted = true,
                                )
                                TextButton(
                                    onClick = {
                                        uiScope.launch {
                                            savePieceNotes(
                                                pieceId = piece.id,
                                                reviewRevision = serverRev,
                                                notes = notes,
                                                overall = overallText.trim(),
                                                clearOverallDraft = true,
                                                toastMsg = context.getString(R.string.distill_trial_note_saved_toast),
                                            )
                                        }
                                    },
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp).testTag("distill_trial_overall_save"),
                                ) {
                                    Text(stringResource(R.string.distill_trial_overall_save), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                        OutlinedTextField(
                            value = overallText,
                            onValueChange = { next ->
                                overallEdited = true
                                overallText = next
                                DistillTrialSessionStore.setOverallDraft(context, piece.id, serverRev, next, serverOverall)
                            },
                            placeholder = { Text(stringResource(R.string.distill_trial_overall_hint)) },
                            minLines = 2,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth().testTag("distill_trial_overall_input"),
                        )
                    }
                }
            }
        }

        // ---- Inline Dock: Note Editor OR Selection Translation OR Bottom Action Bar ----
        val activeNote = noteDraft
        val activeTranslate = translateSelection
        when {
            // A half-written note stays put while a translation is open and comes back when it closes.
            activeNote != null && activeTranslate == null -> {
                TrialNoteEditorDock(
                    draft = activeNote,
                    settings = settings,
                    busy = busy,
                    onDraftChange = { noteDraft = it },
                    onSave = { finalDraft ->
                        val targetPieceId = finalDraft.pieceId
                        val res = pieceCache[targetPieceId] ?: return@TrialNoteEditorDock
                        if (finalDraft.quote.isNotEmpty() && !isValidTrialNoteSpan(res.text, finalDraft.start, finalDraft.end, finalDraft.quote)) {
                            onNotify(context.getString(R.string.distill_trial_err_select_again), true, null, null)
                            return@TrialNoteEditorDock
                        }
                        val existingNotes = res.review.notes
                        val updatedNote = DistillTrialNote(
                            id = finalDraft.existingId ?: Uuid.random().toString(),
                            start = finalDraft.start,
                            end = finalDraft.end,
                            quote = finalDraft.quote,
                            comment = finalDraft.comment.trim(),
                            keep = finalDraft.keep,
                        )
                        val nextNotes = if (finalDraft.existingId != null) {
                            existingNotes.map { if (it.id == finalDraft.existingId) updatedNote else it }
                        } else {
                            existingNotes + updatedNote
                        }
                        uiScope.launch {
                            val ok = savePieceNotes(
                                pieceId = targetPieceId,
                                reviewRevision = res.piece.reviewRevision,
                                notes = nextNotes,
                                overall = res.review.overall,
                                toastMsg = context.getString(R.string.distill_trial_note_saved_toast),
                            )
                            if (ok) noteDraft = null
                        }
                    },
                    onCancel = { noteDraft = null },
                )
            }
            activeTranslate != null -> {
                TrialSelectionTranslationDock(
                    selectedText = activeTranslate.text,
                    settings = settings,
                    onCopyText = onCopyText,
                    onAddAsNote = if (
                        activePiece != null &&
                        activeTranslate.pieceId == activePiece.id &&
                        pieceResult != null &&
                        activePiece.status != "running" &&
                        activePiece.status != "queued"
                    ) {
                        {
                            val anchored = activeTranslate.resolvedSpan?.takeIf {
                                isValidTrialNoteSpan(pieceResult.text, it.start, it.end, it.quote)
                            }
                            val fallback = if (anchored == null) {
                                resolveExactNoteSpan(pieceResult.text, activeTranslate.text, hintOffset = null)
                                    ?.let { ResolvedTrialNoteSpan(it.first, it.second, activeTranslate.text) }
                            } else null
                            val resolved = anchored ?: fallback
                            if (resolved != null) {
                                startNote(TrialNoteEditorDraft(
                                    pieceId = activePiece.id,
                                    existingId = null,
                                    start = resolved.start,
                                    end = resolved.end,
                                    quote = resolved.quote,
                                    comment = "",
                                    keep = false,
                                ))
                                translateSelection = null
                            } else {
                                onNotify(context.getString(R.string.distill_trial_err_select_again), true, null, null)
                            }
                        }
                    } else null,
                    onClose = { translateSelection = null },
                )
            }
            else -> {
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
                            onClick = {
                                tuneDefaultAdjust = false
                                subView = TrialGroupSubView.TUNE
                            },
                            enabled = !busy && activeGroup.summary.status != "running",
                            modifier = Modifier.weight(1f).testTag("distill_trial_plain_rewrite_btn"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_trial_plain_rewrite_btn),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Button(
                            onClick = {
                                tuneDefaultAdjust = true
                                subView = TrialGroupSubView.TUNE
                            },
                            enabled = !busy && activeGroup.summary.status != "running",
                            modifier = Modifier.weight(1f).testTag("distill_trial_tune_btn"),
                        ) {
                            Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = stringResource(R.string.distill_trial_tune_btn),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }

    // Compact save-to-reading-sample dialog
    sampleDraft?.let { draft ->
        TrialSaveSampleDialog(
            initialTitle = draft.title,
            initialText = draft.text,
            busy = busy,
            onConfirm = { title, text ->
                sampleDraft = null
                onSaveAsReadingSample(title, text)
            },
            onDismiss = { sampleDraft = null },
        )
    }
}

@Composable
private fun TrialQuestionPromptBar(
    question: DistillTrialTask,
) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember(question.id) { mutableStateOf(false) }
    val firstLine = remember(question.prompt) {
        question.prompt.trim().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
    }

    Column(modifier = Modifier.fillMaxWidth().testTag("distill_trial_prompt_bar")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.extraSmall)
                .clickable { expanded = !expanded }
                .padding(vertical = 6.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (firstLine.isNotEmpty()) {
                    stringResource(R.string.distill_trial_prompt_bar_prefix, firstLine)
                } else {
                    stringResource(R.string.distill_trial_prompt_bar_label)
                },
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TrialCompactBadge(
                text = stringResource(distillTrialModeLabelRes(question.mode)),
                highlighted = false,
            )
            Icon(
                imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(15.dp),
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .background(colors.surfaceContainerLow)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (question.prompt.isNotBlank()) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = stringResource(R.string.distill_trial_task_prompt_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.primary,
                        )
                        SelectionContainer {
                            Text(
                                text = question.prompt,
                                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
                                color = colors.onSurface,
                            )
                        }
                    }
                }
                if (question.material.isNotBlank()) {
                    val materialLabelRes = when (question.mode) {
                        "rewrite" -> R.string.distill_trial_task_material_rewrite
                        "continue" -> R.string.distill_trial_task_material_continue
                        else -> R.string.distill_trial_task_material_free
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = stringResource(materialLabelRes),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.primary,
                        )
                        SelectionContainer {
                            Text(
                                text = question.material,
                                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (question.focus.isNotBlank()) {
                    Text(
                        text = "${stringResource(R.string.distill_trial_task_focus_label)}: ${question.focus}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.primary,
                    )
                }
            }
        } else if (question.focus.isNotBlank()) {
            Text(
                text = "${stringResource(R.string.distill_trial_task_focus_label)}: ${question.focus}",
                style = MaterialTheme.typography.bodySmall,
                color = colors.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp),
            )
        }
        HorizontalDivider(
            thickness = 0.65.dp,
            color = colors.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun TrialReadableProseBox(
    rawText: String,
    notes: List<DistillTrialNote>,
    canAnnotate: Boolean,
    onAnnotateSelection: (start: Int, end: Int, quote: String, keep: Boolean) -> Unit,
    onSelectionMismatch: () -> Unit,
    onTranslateSelection: (text: String, resolvedSpan: ResolvedTrialNoteSpan?) -> Unit,
    onSaveSampleSelection: (quote: String) -> Unit,
) {
    val keepBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
    val noteBg = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f)

    val annotated: AnnotatedString = remember(rawText, notes, keepBg, noteBg) {
        val highlighted = buildAnnotatedString {
            append(rawText)
            notes.forEach { note ->
                if (note.isAnchoredHighlight(rawText)) {
                    addStyle(
                        style = SpanStyle(background = if (note.keep) keepBg else noteBg),
                        start = note.start,
                        end = note.end,
                    )
                }
            }
        }
        highlighted.withAnchors(listOf(0))
    }

    val selectionState = rememberSelectionState()
    val annotateLabel = stringResource(R.string.distill_trial_annotate)
    val keepLabel = stringResource(R.string.distill_trial_mark_keep)
    val translateLabel = stringResource(R.string.translate)
    val sampleLabel = stringResource(R.string.distill_trial_save_as_sample)

    val shape = MaterialTheme.shapes.medium
    ReadingSurface(
        scene = ReadingScene.READ,
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .amoledOutline(shape),
    ) {
        SelectionContainer(
            state = selectionState,
            modifier = Modifier
                .fillMaxWidth()
                .appendTextContextMenuComponents {
                    if (selectionState.selectedTexts.all { it.text.isBlank() }) return@appendTextContextMenuComponents
                    if (canAnnotate) {
                        item(key = TrialMenuAnnotateKey, label = annotateLabel) {
                            val picked = resolveSelectionNoteSpan(rawText, selectionState.selectedTexts)
                            if (picked != null) {
                                selectionState.clear()
                                onAnnotateSelection(picked.start, picked.end, picked.quote, false)
                            } else {
                                onSelectionMismatch()
                            }
                            close()
                        }
                        item(key = TrialMenuKeepKey, label = keepLabel) {
                            val picked = resolveSelectionNoteSpan(rawText, selectionState.selectedTexts)
                            if (picked != null) {
                                selectionState.clear()
                                onAnnotateSelection(picked.start, picked.end, picked.quote, true)
                            } else {
                                onSelectionMismatch()
                            }
                            close()
                        }
                    }
                    item(key = TrialMenuTranslateKey, label = translateLabel) {
                        val picked = resolveSelectionNoteSpan(rawText, selectionState.selectedTexts)
                        val q = picked?.quote ?: selectionState.selectedTexts.joinToString("\n") { it.text }.trim()
                        selectionState.clear()
                        if (q.isNotEmpty()) onTranslateSelection(q, picked)
                        close()
                    }
                    item(key = TrialMenuSampleKey, label = sampleLabel) {
                        val picked = resolveSelectionNoteSpan(rawText, selectionState.selectedTexts)
                        val q = picked?.quote ?: selectionState.selectedTexts.joinToString("\n") { it.text }.trim()
                        selectionState.clear()
                        if (q.isNotEmpty()) onSaveSampleSelection(q)
                        close()
                    }
                },
        ) {
            Text(
                text = annotated,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontFamily = FontFamily.Serif,
                    fontSize = 16.sp,
                    lineHeight = 27.sp,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .testTag("distill_trial_piece_prose"),
            )
        }
    }
}

@Composable
private fun TrialPieceComparePanel(
    activeRoundOrdinal: Int,
    activeText: String,
    compareRoundOrdinal: Int,
    compareText: String,
    showDiff: Boolean,
) {
    if (showDiff) {
        val diff = remember(compareText, activeText) {
            computeLineDiff(compareText, activeText)
        }
        SelectionContainer {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "${stringResource(R.string.distill_trial_round_label, compareRoundOrdinal)} → ${stringResource(R.string.distill_trial_round_label, activeRoundOrdinal)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
                DiffLinesBlock(lines = diff)
            }
        }
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 600.dp
        if (wide) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompareRoundBox(
                    title = stringResource(R.string.distill_trial_round_label, compareRoundOrdinal),
                    text = compareText,
                    modifier = Modifier.weight(1f),
                )
                CompareRoundBox(
                    title = stringResource(R.string.distill_trial_round_label, activeRoundOrdinal),
                    text = activeText,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompareRoundBox(
                    title = stringResource(R.string.distill_trial_round_label, activeRoundOrdinal),
                    text = activeText,
                    modifier = Modifier.fillMaxWidth(),
                )
                CompareRoundBox(
                    title = stringResource(R.string.distill_trial_round_label, compareRoundOrdinal),
                    text = compareText,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun CompareRoundBox(
    title: String,
    text: String,
    modifier: Modifier = Modifier,
) {
    val shape = MaterialTheme.shapes.medium
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.amoledOutline(shape),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
            SelectionContainer {
                Text(
                    text = text.ifEmpty { "—" },
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontFamily = FontFamily.Serif,
                        fontSize = 16.sp,
                        lineHeight = 27.sp,
                    ),
                )
            }
        }
    }
}

@Composable
private fun TrialPieceReceiptAndUsageRow(piece: DistillTrialPiece) {
    val showReceipt = piece.receipt.status == DistillReceiptStatus.UNVERIFIED || piece.receipt.isVerifiedIncomplete
    val showUsage = piece.usage.state != DistillUsageState.UNKNOWN &&
        (piece.usage.promptTokens != null || piece.usage.completionTokens != null)
    if (!showReceipt && !showUsage) return

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showReceipt) {
            TrialCompactBadge(
                text = stringResource(
                    if (piece.receipt.isVerifiedIncomplete) R.string.distill_trial_receipt_partial
                    else R.string.distill_trial_receipt_unverified,
                ),
                highlighted = false,
                isError = piece.receipt.isVerifiedIncomplete,
            )
        }
        if (showUsage) {
            Text(
                text = stringResource(
                    R.string.distill_trial_usage_tokens,
                    piece.usage.promptTokens ?: 0L,
                    piece.usage.completionTokens ?: 0L,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TrialNoteItemCard(
    note: DistillTrialNote,
    enabled: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val shape = MaterialTheme.shapes.small
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().amoledOutline(shape),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (note.keep) {
                        TrialCompactBadge(
                            text = stringResource(R.string.distill_trial_keep_badge),
                            highlighted = true,
                        )
                    }
                    Text(
                        text = if (note.quote.isNotBlank()) "「${note.quote.compactQuotePreview()}」"
                        else stringResource(R.string.distill_trial_note_general),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onEdit, enabled = enabled, modifier = Modifier.size(28.dp)) {
                        Icon(HugeIcons.PencilEdit01, stringResource(R.string.distill_action_edit), modifier = Modifier.size(15.dp))
                    }
                    IconButton(onClick = onDelete, enabled = enabled, modifier = Modifier.size(28.dp)) {
                        Icon(HugeIcons.Delete01, stringResource(R.string.delete), tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(15.dp))
                    }
                }
            }
            if (note.comment.isNotBlank()) {
                Text(
                    text = note.comment,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun TrialNoteEditorDock(
    draft: TrialNoteEditorDraft,
    settings: Settings,
    busy: Boolean,
    onDraftChange: (TrialNoteEditorDraft) -> Unit,
    onSave: (TrialNoteEditorDraft) -> Unit,
    onCancel: () -> Unit,
) {
    val presets: List<QuickMessage> = settings.notePresets ?: TrialDefaultNotePresets.map { (id, titleRes, contentRes) ->
        QuickMessage(Uuid.parse(id), stringResource(titleRes), stringResource(contentRes))
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .composerSurface()
            .navigationBarsPadding(),
    ) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = if (draft.quote.isNotBlank()) "「${draft.quote.compactQuotePreview()}」"
                    else stringResource(R.string.distill_trial_note_general),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onCancel, modifier = Modifier.size(28.dp)) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.cancel), modifier = Modifier.size(16.dp))
                }
            }

            // Custom annotation presets (only expanded while entering a note)
            if (presets.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(presets, key = { it.id.toString() }) { preset ->
                        val label = preset.title.trim().ifEmpty { preset.content.trim() }
                        Surface(
                            onClick = {
                                val typed = draft.comment.trim()
                                val next = if (typed.isEmpty() || presets.any { it.content.trim() == typed }) {
                                    preset.content
                                } else {
                                    "$typed\n${preset.content}"
                                }
                                onDraftChange(draft.copy(comment = next))
                            },
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 150.dp).padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }

            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_trial_keep_toggle),
                        selected = draft.keep,
                        onClick = { onDraftChange(draft.copy(keep = !draft.keep)) },
                        modifier = Modifier.testTag("distill_trial_note_keep_toggle"),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = draft.comment,
                    onValueChange = { onDraftChange(draft.copy(comment = it)) },
                    placeholder = { Text(stringResource(R.string.distill_trial_note_input_hint)) },
                    minLines = 1,
                    maxLines = 4,
                    modifier = Modifier.weight(1f).testTag("distill_trial_note_comment_input"),
                )
                Button(
                    onClick = { onSave(draft) },
                    enabled = !busy && (draft.comment.isNotBlank() || draft.keep),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier.testTag("distill_trial_note_save_btn"),
                ) {
                    Icon(HugeIcons.Tick01, stringResource(R.string.common_save), modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

/**
 * Inline selection translation card (reuses TranslationRunner + TranslationLanguageSelector).
 * Sends ONLY the selected text; translation never enters evaluation unless user taps "Add as Note".
 */
@Composable
private fun TrialSelectionTranslationDock(
    selectedText: String,
    settings: Settings,
    onCopyText: (String) -> Unit,
    onAddAsNote: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = koinInject<SettingsStore>()
    val runner = koinInject<TranslationRunner>()
    val ready = settings.translationModel() != null
    val picker = rememberModelListState(settings.translateModeId, settings.providers, ModelType.CHAT, Model::supportsTextTranslation)
    var language by remember(selectedText) {
        mutableStateOf(Locale.forLanguageTag(settings.translateTargetLanguage))
    }
    var attempt by remember(selectedText) { mutableIntStateOf(0) }
    var translated by remember(selectedText) { mutableStateOf("") }
    var running by remember(selectedText) { mutableStateOf(ready) }
    var failure by remember(selectedText) { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedText, language, attempt, ready, settings.translateModeId) {
        if (!ready) return@LaunchedEffect
        translated = ""
        failure = null
        running = true
        try {
            runner.translate(
                sourceText = selectedText,
                targetLanguage = language,
                onStreamUpdate = { translated = it },
                sentence = null,
            )
            if (translated.isBlank()) failure = context.getString(R.string.floating_translate_empty_result)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure = context.getString(R.string.workspace_translate_failed)
        }
        running = false
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .composerSurface()
            .navigationBarsPadding(),
    ) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(HugeIcons.Translate, null, modifier = Modifier.size(16.dp))
                Box(modifier = Modifier.weight(1f)) {
                    TranslationLanguageSelector(language) { language = it }
                }
                IconButton(
                    onClick = { if (translated.isNotBlank()) onCopyText(translated) },
                    enabled = !running && translated.isNotBlank(),
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(16.dp))
                }
                if (onAddAsNote != null) {
                    TextButton(
                        onClick = onAddAsNote,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp),
                    ) {
                        Text(stringResource(R.string.distill_trial_translate_to_note), style = MaterialTheme.typography.labelMedium)
                    }
                }
                IconButton(onClick = onClose, modifier = Modifier.size(32.dp)) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(16.dp))
                }
            }
            if (running) LoadingTrack(Modifier.fillMaxWidth().height(3.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 36.dp, max = 180.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (translated.isNotBlank()) {
                    SelectionContainer {
                        Text(translated, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (!ready) {
                    TextButton(onClick = picker::open) {
                        Text(stringResource(R.string.model_list_select_model))
                    }
                }
                failure?.let { err ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        TextButton(onClick = { attempt++ }) {
                            Text(stringResource(R.string.distill_retry))
                        }
                    }
                }
            }
        }
    }

    ModelListSheet(
        state = picker,
        currentCliEffort = settings.translateCliEffort,
        onSelectWithEffort = { model, effort ->
            scope.launch { store.tryUpdate { it.copy(translateModeId = model.id, translateCliEffort = effort) } }
        },
    )
}

/**
 * Tuning & Next Round subpage.
 * Separates `feedbackPieceIds` from `rewriteQuestionIds` (omitting both lists when single-question),
 * enforces block locks by ID, supports direct tune-and-rewrite, review-before-rewrite, and plain rewrite.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DistillTrialTuneView(
    group: DistillTrialGroup,
    baseRound: DistillTrialRound,
    pieceCache: Map<String, DistillTrialResult>,
    overallDraftsVersion: Int,
    initialAdjust: Boolean,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    tuningModel: DistillModelSelection?,
    busy: Boolean,
    onTuningModelChange: (DistillModelSelection?) -> Unit,
    onOpenProviders: () -> Unit,
    onSubmit: (request: DistillTrialNext, dirtyOverallsToSave: Map<String, String>) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isSingleQuestion = group.questions.size == 1
    var adjust by remember(baseRound.id, initialAdjust) { mutableStateOf(initialAdjust) }
    var reviewBeforeRewrite by remember(baseRound.id) { mutableStateOf(false) }
    var instruction by remember(baseRound.id) { mutableStateOf("") }
    var showModelPicker by remember(baseRound.id) { mutableStateOf(false) }
    var confirmResend by remember(baseRound.id) { mutableStateOf(false) }
    var pendingOpId by remember(baseRound.id) { mutableStateOf(newTrialOperationId()) }

    val distinctPieces = remember(baseRound.pieces) { baseRound.pieces.distinctBy { it.id } }

    // Default feedback selection: all pieces in this round (with notes/overall or completed).
    val selectedFeedbackIds = remember(baseRound.id) {
        mutableStateListOf<String>().apply {
            addAll(distinctPieces.map { it.id })
        }
    }
    // Default rewrite selection: all questions in this group.
    val selectedRewriteQIds = remember(baseRound.id) {
        mutableStateListOf<String>().apply {
            addAll(group.questions.map { it.id })
        }
    }
    // Lock blocks: inherit previous round's locks by default.
    val lockedBlockIds = remember(baseRound.id) {
        mutableStateListOf<String>().apply {
            addAll(baseRound.lockedBlockIds)
        }
    }

    val activeBlocks = remember(baseRound.blocks) {
        baseRound.blocks.filter { it.enabled && it.content.isNotBlank() }
    }
    val editableBlocksCount = activeBlocks.count { it.id !in lockedBlockIds }
    val allLocked = activeBlocks.isNotEmpty() && editableBlocksCount == 0

    // Gather dirty local overall drafts for selected feedback pieces.
    val dirtyOveralls = remember(overallDraftsVersion, selectedFeedbackIds.toList(), pieceCache.toMap()) {
        buildMap<String, String> {
            selectedFeedbackIds.forEach { pId ->
                val cached = pieceCache[pId] ?: return@forEach
                val local = DistillTrialSessionStore.peekOverallDraft(pId, cached.piece.reviewRevision, cached.review.overall)
                val trimmed = local.overallDraft.trim()
                if (local.dirty && trimmed != cached.review.overall.trim()) {
                    put(pId, trimmed)
                }
            }
        }
    }

    val hasAnyFeedback = instruction.isNotBlank() || selectedFeedbackIds.any { pId ->
        val cached = pieceCache[pId]
        val hasNotes = cached?.review?.notes?.isNotEmpty() == true
        val hasOverall = cached?.review?.overall?.isNotBlank() == true || dirtyOveralls[pId]?.isNotBlank() == true
        val hasRevision = (baseRound.pieces.firstOrNull { it.id == pId }?.reviewRevision ?: 0L) > 0L
        hasNotes || hasOverall || hasRevision
    }

    val effectiveRewriteQIds = if (isSingleQuestion) group.questions.map { it.id } else selectedRewriteQIds.toList()
    val hasUnconfirmedSelected = (adjust && group.unconfirmedAdjustment) || effectiveRewriteQIds.any { qId ->
        baseRound.pieceForQuestion(qId)?.status == "unconfirmed"
    }

    val canSubmit = !busy &&
        effectiveRewriteQIds.isNotEmpty() &&
        (!hasUnconfirmedSelected || confirmResend) &&
        (!adjust || (!allLocked && hasAnyFeedback))

    Column(modifier = modifier.fillMaxSize().testTag("distill_trial_tune_view")) {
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
                text = stringResource(R.string.distill_trial_tune_title),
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
            // Mode selector: Tune then rewrite vs Plain rewrite
            item("tune_mode") {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CliChoiceChip(
                                label = stringResource(R.string.distill_trial_tune_mode_adjust),
                                selected = adjust,
                                onClick = {
                                    adjust = true
                                    pendingOpId = newTrialOperationId()
                                },
                                modifier = Modifier.testTag("distill_trial_tune_mode_adjust"),
                            )
                            CliChoiceChip(
                                label = stringResource(R.string.distill_trial_tune_mode_plain),
                                selected = !adjust,
                                onClick = {
                                    adjust = false
                                    pendingOpId = newTrialOperationId()
                                },
                                modifier = Modifier.testTag("distill_trial_tune_mode_plain"),
                            )
                        }
                        if (adjust) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_trial_tune_direct),
                                    selected = !reviewBeforeRewrite,
                                    onClick = {
                                        reviewBeforeRewrite = false
                                        pendingOpId = newTrialOperationId()
                                    },
                                    modifier = Modifier.testTag("distill_trial_tune_direct"),
                                )
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_trial_tune_review_first),
                                    selected = reviewBeforeRewrite,
                                    onClick = {
                                        reviewBeforeRewrite = true
                                        pendingOpId = newTrialOperationId()
                                    },
                                    modifier = Modifier.testTag("distill_trial_tune_review_first"),
                                )
                            }
                        }
                    }
                }
            }

            // Two independent lists ONLY when multiple questions exist (single-question omits both!)
            if (!isSingleQuestion) {
                if (adjust) {
                    item("feedback_pieces") {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                            Text(
                                text = stringResource(R.string.distill_trial_tune_feedback_label, selectedFeedbackIds.size),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            distinctPieces.forEachIndexed { idx, piece ->
                                val question = group.questions.firstOrNull { it.id == piece.questionId }
                                val inherited = inheritedRoundOrdinal(group, baseRound, piece)
                                val cached = pieceCache[piece.id]
                                val noteCount = cached?.review?.notes?.size ?: 0
                                val hasOverall = cached?.review?.overall?.isNotBlank() == true || dirtyOveralls[piece.id]?.isNotBlank() == true
                                val checked = piece.id in selectedFeedbackIds
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .clickable {
                                            if (checked) selectedFeedbackIds.remove(piece.id) else selectedFeedbackIds.add(piece.id)
                                            pendingOpId = newTrialOperationId()
                                        }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = {
                                            if (it && piece.id !in selectedFeedbackIds) selectedFeedbackIds.add(piece.id)
                                            else if (!it) selectedFeedbackIds.remove(piece.id)
                                            pendingOpId = newTrialOperationId()
                                        },
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = question?.displayTitle("#", idx) ?: "#${idx + 1}",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (inherited != null) {
                                                TrialCompactBadge(
                                                    text = stringResource(R.string.distill_trial_round_label, inherited),
                                                    highlighted = false,
                                                )
                                            }
                                        }
                                        val meta = buildList {
                                            if (noteCount > 0) add(stringResource(R.string.distill_trial_piece_notes_summary, noteCount))
                                            if (hasOverall) add(stringResource(R.string.distill_trial_piece_has_overall))
                                        }.joinToString(" · ").ifEmpty {
                                            stringResource(R.string.distill_trial_piece_no_feedback)
                                        }
                                        Text(
                                            text = meta,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item("rewrite_questions") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                        Text(
                            text = stringResource(R.string.distill_trial_tune_rewrite_label, selectedRewriteQIds.size),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        group.questions.forEachIndexed { idx, q ->
                            val piece = baseRound.pieceForQuestion(q.id)
                            val checked = q.id in selectedRewriteQIds
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable {
                                        if (checked) selectedRewriteQIds.remove(q.id) else selectedRewriteQIds.add(q.id)
                                        pendingOpId = newTrialOperationId()
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        if (it && q.id !in selectedRewriteQIds) selectedRewriteQIds.add(q.id)
                                        else if (!it) selectedRewriteQIds.remove(q.id)
                                        pendingOpId = newTrialOperationId()
                                    },
                                    modifier = Modifier.size(22.dp),
                                )
                                Text(
                                    text = q.displayTitle("#", idx),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (piece != null && piece.status != "completed") {
                                    TrialCompactBadge(
                                        text = stringResource(distillTrialPieceStatusLabelRes(piece.status)),
                                        highlighted = false,
                                        isError = piece.status == "failed" || piece.status == "unconfirmed",
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Lock blocks by ID (shown when adjusting)
            if (adjust && baseRound.blocks.isNotEmpty()) {
                item("lock_blocks") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                        Text(
                            text = stringResource(R.string.distill_trial_tune_locks_label, lockedBlockIds.size),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                baseRound.blocks.filter { it.enabled }.forEach { block ->
                                    val locked = block.id in lockedBlockIds
                                    val fallback = distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }.orEmpty()
                                    Surface(
                                        onClick = {
                                            if (locked) lockedBlockIds.remove(block.id) else lockedBlockIds.add(block.id)
                                            pendingOpId = newTrialOperationId()
                                        },
                                        shape = MaterialTheme.shapes.small,
                                        color = if (locked) MaterialTheme.colorScheme.secondaryContainer
                                        else MaterialTheme.colorScheme.surfaceContainerLow,
                                        border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outlineVariant),
                                        modifier = Modifier.testTag("distill_trial_lock_${block.id}"),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Icon(
                                                if (locked) HugeIcons.Lock else HugeIcons.LockOpen,
                                                null,
                                                modifier = Modifier.size(13.dp),
                                            )
                                            Text(
                                                text = block.toReadableLabel(fallback),
                                                style = MaterialTheme.typography.labelMedium,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (allLocked) {
                            Text(
                                text = stringResource(R.string.distill_trial_tune_all_locked),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }

            // Tuning instruction + independent tuning model picker
            if (adjust) {
                item("tune_instruction") {
                    OutlinedTextField(
                        value = instruction,
                        onValueChange = {
                            instruction = it
                            pendingOpId = newTrialOperationId()
                        },
                        label = { Text(stringResource(R.string.distill_trial_tune_instruction_label)) },
                        placeholder = { Text(stringResource(R.string.distill_trial_tune_instruction_hint)) },
                        minLines = 2,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth().testTag("distill_trial_tune_instruction"),
                    )
                }

                item("tune_model") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .clickable { showModelPicker = !showModelPicker },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.distill_trial_tune_model_label),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = tuningModel?.modelName ?: group.model.modelName.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                if (showModelPicker) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        if (showModelPicker) {
                            SourceModelPickerContent(
                                settings = settings,
                                selection = tuningModel,
                                configDefault = configDefaultModel,
                                isSettingsDefaultMode = false,
                                onSelectionChange = {
                                    pendingOpId = newTrialOperationId()
                                    onTuningModelChange(it)
                                },
                                onOpenProviders = onOpenProviders,
                            )
                        }
                    }
                }
            }

            if (hasUnconfirmedSelected) {
                item("confirm_unconfirmed") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f))
                            .clickable { confirmResend = !confirmResend }
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = confirmResend,
                            onCheckedChange = { confirmResend = it },
                            modifier = Modifier.size(22.dp),
                        )
                        Text(
                            text = stringResource(R.string.distill_trial_tune_confirm_unconfirmed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            if (adjust && !allLocked && !hasAnyFeedback) {
                item("need_feedback_hint") {
                    Text(
                        text = stringResource(R.string.distill_trial_tune_need_feedback),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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
            OutlinedButton(onClick = onBack, enabled = !busy, modifier = Modifier.weight(0.7f)) {
                Text(stringResource(R.string.distill_cancel))
            }
            Button(
                onClick = {
                    val feedbackList = if (adjust) {
                        val ids = if (isSingleQuestion) distinctPieces.map { it.id } else selectedFeedbackIds.toList()
                        ids.mapNotNull { pId ->
                            val piece = baseRound.pieces.firstOrNull { it.id == pId } ?: return@mapNotNull null
                            val rev = pieceCache[pId]?.piece?.reviewRevision ?: piece.reviewRevision
                            DistillTrialFeedback(pieceId = pId, reviewRevision = rev)
                        }
                    } else emptyList()
                    val req = DistillTrialNext(
                        groupId = group.summary.id,
                        operationId = pendingOpId,
                        baseRoundId = baseRound.id,
                        expectedGroupRevision = group.summary.revision,
                        rewriteQuestionIds = effectiveRewriteQIds,
                        lockedBlockIds = if (adjust) lockedBlockIds.toList() else baseRound.lockedBlockIds,
                        feedback = feedbackList,
                        instruction = if (adjust) instruction.trim() else "",
                        adjust = adjust,
                        reviewBeforeRewrite = adjust && reviewBeforeRewrite,
                        model = if (adjust) tuningModel else null,
                        confirmResend = confirmResend,
                    )
                    onSubmit(req, if (adjust) dirtyOveralls else emptyMap())
                },
                enabled = canSubmit,
                modifier = Modifier.weight(1.3f).testTag("distill_trial_tune_submit"),
            ) {
                Text(
                    text = when {
                        !adjust -> stringResource(R.string.distill_trial_tune_submit_plain, effectiveRewriteQIds.size)
                        reviewBeforeRewrite -> stringResource(R.string.distill_trial_tune_submit_review)
                        else -> stringResource(R.string.distill_trial_tune_submit_direct, effectiveRewriteQIds.size)
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DistillTrialRoundStyleView(
    round: DistillTrialRound,
    onCopyText: (String) -> Unit,
    onAdoptStyle: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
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
                text = "${stringResource(R.string.distill_trial_round_label, round.ordinal)} · ${stringResource(R.string.distill_trial_round_style)}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = onAdoptStyle,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(stringResource(R.string.distill_trial_adopt_style), style = MaterialTheme.typography.labelMedium)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            itemsIndexed(round.blocks, key = { _, b -> b.id }) { idx, block ->
                val locked = block.id in round.lockedBlockIds
                val fallback = distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }.orEmpty()
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (idx > 0) {
                        HorizontalDivider(
                            thickness = 0.65.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = block.toReadableLabel(fallback),
                            style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (locked) {
                            Icon(HugeIcons.Lock, null, modifier = Modifier.size(14.dp))
                        }
                        if (!block.enabled) {
                            TrialCompactBadge(
                                text = stringResource(R.string.distill_editor_disabled_badge),
                                highlighted = false,
                            )
                        }
                        if (block.content.isNotBlank()) {
                            IconButton(
                                onClick = { onCopyText(block.content) },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(15.dp))
                            }
                        }
                    }
                    SelectionContainer {
                        if (block.content.isBlank()) {
                            Text(
                                text = "—",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            MarkdownBlock(
                                content = block.content,
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 23.sp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TrialSaveSampleDialog(
    initialTitle: String,
    initialText: String,
    busy: Boolean,
    onConfirm: (title: String, text: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var title by remember(initialTitle) { mutableStateOf(initialTitle) }
    var text by remember(initialText) { mutableStateOf(initialText) }
    ModalBottomSheet(
        onDismissRequest = rememberGuardedSheetDismiss(sheetState, locked = busy, onDismiss = onDismiss),
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_trial_save_as_sample),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text(stringResource(R.string.distill_trial_sample_title_label)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(stringResource(R.string.distill_trial_sample_text_label)) },
                minLines = 3,
                maxLines = 10,
                enabled = !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = onDismiss, enabled = !busy) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = { onConfirm(title.trim().ifBlank { text.trim().take(24) }, text.trim()) },
                    enabled = !busy && text.isNotBlank(),
                ) {
                    Text(stringResource(R.string.distill_save))
                }
            }
        }
    }
}

private fun String.compactQuotePreview(): String =
    replace(Regex("\\s+"), " ").trim()

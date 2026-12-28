package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillAdjustmentControlResult
import me.rerere.rikkihub.data.distill.DistillAdjustmentPreview
import me.rerere.rikkihub.data.distill.DistillAdjustmentStartRequest
import me.rerere.rikkihub.data.distill.DistillAdjustmentStartResult
import me.rerere.rikkihub.data.distill.DistillAdoptCandidateRequest
import me.rerere.rikkihub.data.distill.DistillAdoptResult
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillCandidateConflictException
import me.rerere.rikkihub.data.distill.DistillCandidateScopeMode
import me.rerere.rikkihub.data.distill.DistillCandidateStatus
import me.rerere.rikkihub.data.distill.DistillCandidateTextSpanEdit
import me.rerere.rikkihub.data.distill.DistillCreateStyleRequest
import me.rerere.rikkihub.data.distill.DistillFurnaceAction
import me.rerere.rikkihub.data.distill.DistillFurnaceEngine
import me.rerere.rikkihub.data.distill.DistillFurnaceInput
import me.rerere.rikkihub.data.distill.DistillFurnaceItem
import me.rerere.rikkihub.data.distill.DistillFurnaceItemKind
import me.rerere.rikkihub.data.distill.DistillFurnaceMethod
import me.rerere.rikkihub.data.distill.DistillFurnaceNotice
import me.rerere.rikkihub.data.distill.DistillFurnaceNoticeKind
import me.rerere.rikkihub.data.distill.DistillFurnaceRecipe
import me.rerere.rikkihub.data.distill.DistillFurnaceRequest
import me.rerere.rikkihub.data.distill.DistillFurnaceTarget
import me.rerere.rikkihub.data.distill.DistillFurnaceWeightMode
import me.rerere.rikkihub.data.distill.DistillGeneration
import me.rerere.rikkihub.data.distill.DistillModelResolution
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillRecipeSummary
import me.rerere.rikkihub.data.distill.DistillRestoreResult
import me.rerere.rikkihub.data.distill.DistillSplitTarget
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.files.FileUtils
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.composerSurface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import kotlin.uuid.Uuid

private const val MAX_CUSTOM_TEXT_FILE_BYTES = 2 * 1024 * 1024

internal sealed interface FurnaceOverlay {
    data object LibraryPicker : FurnaceOverlay
    data class CustomText(
        val replaceItemId: String? = null,
        val initialTitle: String = "",
        val initialText: String = "",
        val startInManualSplit: Boolean = false,
    ) : FurnaceOverlay
    data class TextSplit(
        val replaceItemId: String? = null,
        val title: String,
        val text: String,
    ) : FurnaceOverlay
    data object Recipes : FurnaceOverlay
    data object SaveRecipe : FurnaceOverlay
    data class RecipeFile(val recipeId: String?) : FurnaceOverlay
    data object History : FurnaceOverlay
    data object AddTarget : FurnaceOverlay
    data class EditTargetFormat(val target: DistillFurnaceTarget) : FurnaceOverlay
    data object PromptPreview : FurnaceOverlay
    data class RunAdjust(val request: DistillAdjustSheetRequest) : FurnaceOverlay
    data class RunCandidates(val focusedCandidateId: String?) : FurnaceOverlay
    data class RetryConfirm(val request: PendingRetryConfirm) : FurnaceOverlay
    data class ApplyOutputEdit(val request: PendingApplyOutputEdit) : FurnaceOverlay
    data class ManualBlockEdit(val request: PendingManualBlockEdit) : FurnaceOverlay
    data class FileRun(val request: PendingFileDialog) : FurnaceOverlay
}

/**
 * Shared UI coordination state between [FurnaceContent] and [FurnaceBottomBar].
 * Guarantees at most one modal bottom sheet is mounted across the entire Furnace workspace.
 */
@Stable
internal class FurnaceUiHostState {
    internal var activeOverlay by mutableStateOf<FurnaceOverlay?>(null)
    var settingsExpanded by mutableStateOf(false)
    var formatExpanded by mutableStateOf(false)
    internal var focusModelRequestTick by mutableIntStateOf(0)
        private set

    val hasActiveOverlay: Boolean get() = activeOverlay != null

    fun dismissOverlay(): Boolean {
        if (activeOverlay == null) return false
        activeOverlay = null
        return true
    }

    fun openLibraryPicker() {
        activeOverlay = FurnaceOverlay.LibraryPicker
    }

    fun openCustomText(
        replaceItemId: String? = null,
        initialTitle: String = "",
        initialText: String = "",
        startInManualSplit: Boolean = false,
    ) {
        activeOverlay = FurnaceOverlay.CustomText(
            replaceItemId = replaceItemId,
            initialTitle = initialTitle,
            initialText = initialText,
            startInManualSplit = startInManualSplit,
        )
    }

    fun openTextSplit(replaceItemId: String?, title: String, text: String) {
        activeOverlay = FurnaceOverlay.TextSplit(replaceItemId, title, text)
    }

    fun openRecipes() {
        activeOverlay = FurnaceOverlay.Recipes
    }

    fun openSaveRecipe() {
        activeOverlay = FurnaceOverlay.SaveRecipe
    }

    fun openImportRecipe() {
        activeOverlay = FurnaceOverlay.RecipeFile(recipeId = null)
    }

    fun openRecipeFile(recipeId: String?) {
        activeOverlay = FurnaceOverlay.RecipeFile(recipeId = recipeId)
    }

    fun openHistory() {
        activeOverlay = FurnaceOverlay.History
    }

    fun openAddTarget() {
        activeOverlay = FurnaceOverlay.AddTarget
    }

    fun openEditTargetFormat(target: DistillFurnaceTarget) {
        activeOverlay = FurnaceOverlay.EditTargetFormat(target)
    }

    fun openPromptPreview() {
        activeOverlay = FurnaceOverlay.PromptPreview
    }

    fun openRunAdjust(request: DistillAdjustSheetRequest) {
        activeOverlay = FurnaceOverlay.RunAdjust(request)
    }

    fun openRunCandidates(candidateId: String?) {
        activeOverlay = FurnaceOverlay.RunCandidates(candidateId)
    }

    fun openRetryConfirm(request: PendingRetryConfirm) {
        activeOverlay = FurnaceOverlay.RetryConfirm(request)
    }

    fun openApplyOutputEdit(request: PendingApplyOutputEdit) {
        activeOverlay = FurnaceOverlay.ApplyOutputEdit(request)
    }

    fun openManualBlockEdit(request: PendingManualBlockEdit) {
        activeOverlay = FurnaceOverlay.ManualBlockEdit(request)
    }

    fun openFileRun(request: PendingFileDialog) {
        activeOverlay = FurnaceOverlay.FileRun(request)
    }

    fun requestFocusModelPicker() {
        settingsExpanded = true
        focusModelRequestTick += 1
    }
}

@Composable
internal fun rememberFurnaceUiHostState(): FurnaceUiHostState = remember { FurnaceUiHostState() }

/**
 * Full-screen mobile Furnace workspace composed directly from [FurnaceContent] and [FurnaceBottomBar].
 */
@Composable
internal fun DistillFurnaceSheet(
    furnaceVm: DistillFurnaceVM,
    styles: List<DistillStyleSummary>,
    templates: List<DistillTemplate>,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    onOpenProviders: () -> Unit,
    onOpenTrial: (styleId: String, candidateId: String?) -> Unit,
    onOpenMerge: (styleId: String) -> Unit,
    onOpenFiledStyle: (styleId: String) -> Unit,
    onPreviewAdjustment: suspend (DistillAdjustmentStartRequest) -> DistillAdjustmentPreview,
    onStartAdjustment: suspend (DistillAdjustmentStartRequest) -> DistillAdjustmentStartResult,
    onStopAdjustment: suspend (workId: String) -> DistillAdjustmentControlResult,
    onRetryAdjustment: suspend (workId: String, nonStream: Boolean) -> DistillAdjustmentControlResult,
    onAdoptCandidate: suspend (DistillAdoptCandidateRequest) -> DistillAdoptResult,
    onUpdateCandidateItem: suspend (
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
    ) -> DistillCandidate?,
    onDiscardCandidate: suspend (styleId: String, candidateId: String) -> Unit,
    onRestoreVersion: suspend (style: DistillStyleDetail, versionId: String, blockIds: List<String>?) -> DistillRestoreResult,
    onCreateStyleCopy: suspend (DistillCreateStyleRequest) -> DistillStyleDetail?,
    onCopyText: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val state by furnaceVm.uiState.collectAsStateWithLifecycle()
    val hostState = rememberFurnaceUiHostState()
    var overflowMenuOpen by remember { mutableStateOf(false) }

    // The library search field stays composed underneath; drop its focus so the keyboard does not follow.
    val focusManager = LocalFocusManager.current
    LaunchedEffect(Unit) { focusManager.clearFocus() }

    val handleBack: () -> Unit = {
        if (!hostState.dismissOverlay()) {
            onDismiss()
        }
    }
    BackHandler(onBack = handleBack)

    Surface(
        modifier = modifier
            .fillMaxSize()
            .testTag("distill_furnace_sheet"),
        color = LocalFinishes.current.linen,
    ) {
        Scaffold(
            topBar = {
                AppTopBar(
                    navigationIcon = { BackButton(onClick = handleBack) },
                    title = {
                        Column {
                            Text(
                                text = stringResource(R.string.forge_shell_free_blend),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val subtitle = state.furnace?.name?.takeIf { it.isNotBlank() }
                            if (subtitle != null) {
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = hostState::openRecipes,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("furnace_recipes_button"),
                        ) {
                            Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.distill_recipe_title))
                        }
                        Box {
                            IconButton(
                                onClick = { overflowMenuOpen = true },
                                modifier = Modifier.testTag("furnace_more_button"),
                            ) {
                                Icon(
                                    HugeIcons.MoreVertical,
                                    stringResource(R.string.more_options),
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                            FurnaceOverflowMenu(
                                expanded = overflowMenuOpen,
                                hasFurnace = state.furnace != null,
                                anyRunActive = state.anyRunActive,
                                onDismiss = { overflowMenuOpen = false },
                                onImportRecipe = {
                                    overflowMenuOpen = false
                                    hostState.openImportRecipe()
                                },
                                onOpenHistory = {
                                    overflowMenuOpen = false
                                    furnaceVm.refreshRecentFurnaces()
                                    hostState.openHistory()
                                },
                                onCreateNewEmpty = {
                                    overflowMenuOpen = false
                                    furnaceVm.createNewEmptyFurnace()
                                },
                                onDiscardFurnace = {
                                    overflowMenuOpen = false
                                    furnaceVm.discardCurrentFurnace()
                                },
                            )
                        }
                    },
                )
            },
            containerColor = LocalFinishes.current.linen,
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .imePadding(),
            ) {
                FurnaceContent(
                    furnaceVm = furnaceVm,
                    styles = styles,
                    templates = templates,
                    settings = settings,
                    configDefaultModel = configDefaultModel,
                    onOpenProviders = onOpenProviders,
                    onOpenTrial = onOpenTrial,
                    onPreviewAdjustment = onPreviewAdjustment,
                    onStartAdjustment = onStartAdjustment,
                    onStopAdjustment = onStopAdjustment,
                    onRetryAdjustment = onRetryAdjustment,
                    onAdoptCandidate = onAdoptCandidate,
                    onUpdateCandidateItem = onUpdateCandidateItem,
                    onDiscardCandidate = onDiscardCandidate,
                    onRestoreVersion = onRestoreVersion,
                    onCreateStyleCopy = onCreateStyleCopy,
                    onCopyText = onCopyText,
                    hostState = hostState,
                    embedded = false,
                    modifier = Modifier.weight(1f),
                )
                FurnaceBottomBar(
                    furnaceVm = furnaceVm,
                    settings = settings,
                    configDefaultModel = configDefaultModel,
                    onOpenTrial = onOpenTrial,
                    onOpenMerge = onOpenMerge,
                    onOpenFiledStyle = onOpenFiledStyle,
                    hostState = hostState,
                    applyNavigationBarsPadding = true,
                )
            }
        }
    }
}

/**
 * Reusable Furnace body (tab strip + scrollable materials / runs + unified single-layer modal sheet host).
 * Designed to be paired with [FurnaceBottomBar] sharing one [FurnaceUiHostState].
 */
@Composable
internal fun FurnaceContent(
    furnaceVm: DistillFurnaceVM,
    styles: List<DistillStyleSummary>,
    templates: List<DistillTemplate>,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    onOpenProviders: () -> Unit,
    onOpenTrial: (styleId: String, candidateId: String?) -> Unit,
    onPreviewAdjustment: suspend (DistillAdjustmentStartRequest) -> DistillAdjustmentPreview,
    onStartAdjustment: suspend (DistillAdjustmentStartRequest) -> DistillAdjustmentStartResult,
    onStopAdjustment: suspend (workId: String) -> DistillAdjustmentControlResult,
    onRetryAdjustment: suspend (workId: String, nonStream: Boolean) -> DistillAdjustmentControlResult,
    onAdoptCandidate: suspend (DistillAdoptCandidateRequest) -> DistillAdoptResult,
    onUpdateCandidateItem: suspend (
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
    ) -> DistillCandidate?,
    onDiscardCandidate: suspend (styleId: String, candidateId: String) -> Unit,
    onRestoreVersion: suspend (style: DistillStyleDetail, versionId: String, blockIds: List<String>?) -> DistillRestoreResult,
    onCreateStyleCopy: suspend (DistillCreateStyleRequest) -> DistillStyleDetail?,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
    hostState: FurnaceUiHostState = rememberFurnaceUiHostState(),
    embedded: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val state by furnaceVm.uiState.collectAsStateWithLifecycle()
    val recipe = state.effectiveRecipe
    val preview = state.preview

    // Persist pending edits before Android backgrounds or kills the process.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        furnaceVm.flushInBackground()
    }

    // Page-level SAF picker for importing plain-text custom material (never registered inside a modal sheet).
    var importedFileTitle by remember { mutableStateOf<String?>(null) }
    var importedFileText by remember { mutableStateOf<String?>(null) }
    val plainTextPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { readPlainTextFromUri(context, uri) }
            when (outcome) {
                is PlainTextImportOutcome.Success -> {
                    importedFileTitle = outcome.fileName
                    importedFileText = outcome.content
                }
                PlainTextImportOutcome.TooLarge ->
                    furnaceVm.emitMessage(context.getString(R.string.distill_furnace_err_file_too_large), isError = true)
                PlainTextImportOutcome.Empty ->
                    furnaceVm.emitMessage(context.getString(R.string.distill_furnace_err_file_empty), isError = true)
                PlainTextImportOutcome.Binary ->
                    furnaceVm.emitMessage(context.getString(R.string.distill_furnace_err_file_binary), isError = true)
                PlainTextImportOutcome.ReadError ->
                    furnaceVm.emitMessage(context.getString(R.string.distill_furnace_err_file_read), isError = true)
            }
        }
    }

    val inputListState = rememberLazyListState(
        initialFirstVisibleItemIndex = state.inputScrollIndex,
        initialFirstVisibleItemScrollOffset = state.inputScrollOffset,
    )
    val runListState = rememberLazyListState(
        initialFirstVisibleItemIndex = state.runScrollIndex,
        initialFirstVisibleItemScrollOffset = state.runScrollOffset,
    )

    LaunchedEffect(inputListState) {
        snapshotFlow { inputListState.firstVisibleItemIndex to inputListState.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { (idx, off) -> furnaceVm.updateInputScroll(idx, off) }
    }

    LaunchedEffect(hostState.focusModelRequestTick) {
        if (hostState.focusModelRequestTick > 0) {
            hostState.settingsExpanded = true
            val lastIdx = inputListState.layoutInfo.totalItemsCount - 1
            if (lastIdx >= 0) inputListState.animateScrollToItem(lastIdx)
        }
    }

    val localModelResolution = remember(settings, recipe.model, configDefaultModel) {
        DistillGeneration.resolveTarget(
            settings = settings,
            styleSelection = recipe.model,
            configDefaultSelection = configDefaultModel,
        )
    }
    val effectiveModelErrorCode = remember(preview.requestCount, preview.modelErrorCode, localModelResolution) {
        if (preview.requestCount <= 0) null
        else preview.modelErrorCode ?: (localModelResolution as? DistillModelResolution.Unavailable)?.errorCode
    }
    val resolvedModelName = remember(localModelResolution, preview.model, recipe.model) {
        (localModelResolution as? DistillModelResolution.Ready)?.target?.selectionSnapshot?.modelName
            ?: preview.model?.modelName
            ?: recipe.model?.modelName
    }

    val allNotices = remember(state.loadNotices, preview.notices) {
        (state.loadNotices + preview.notices).distinct()
    }
    val noticesByItemId = remember(allNotices) { allNotices.groupBy { it.itemId } }

    Column(modifier = modifier.fillMaxSize()) {
        FurnaceTabBar(
            activeTab = state.tab,
            runsCount = state.furnace?.runs?.size ?: 0,
            embedded = embedded,
            hasFurnace = state.furnace != null,
            anyRunActive = state.anyRunActive,
            onSelectTab = furnaceVm::selectTab,
            onOpenRecipes = hostState::openRecipes,
            onImportRecipe = hostState::openImportRecipe,
            onOpenHistory = {
                furnaceVm.refreshRecentFurnaces()
                hostState.openHistory()
            },
            onCreateNewEmpty = { furnaceVm.createNewEmptyFurnace() },
            onDiscardFurnace = furnaceVm::discardCurrentFurnace,
        )
        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))

        when (state.tab) {
            DistillFurnaceTab.INPUT -> {
                FurnaceInputTabContent(
                    state = state,
                    recipe = recipe,
                    templates = templates,
                    settings = settings,
                    configDefaultModel = configDefaultModel,
                    resolvedModelName = resolvedModelName,
                    effectiveModelErrorCode = effectiveModelErrorCode,
                    noticesByItemId = noticesByItemId,
                    settingsExpanded = hostState.settingsExpanded,
                    formatExpanded = hostState.formatExpanded,
                    listState = inputListState,
                    onToggleSettingsExpanded = { hostState.settingsExpanded = !hostState.settingsExpanded },
                    onToggleFormatExpanded = { hostState.formatExpanded = !hostState.formatExpanded },
                    onRetrySave = furnaceVm::retryPendingSave,
                    onDismissLoadNotices = furnaceVm::dismissLoadNotices,
                    onJumpToLockReselect = { itemId ->
                        val expandKey = if (recipe.weightMode == DistillFurnaceWeightMode.PER_BLOCK) {
                            val item = recipe.items.firstOrNull { it.id == itemId }
                            val firstTargetId = item?.parts?.firstOrNull { it.targetId != null }?.targetId
                            if (firstTargetId != null) "$itemId:$firstTargetId" else "$itemId:unassigned"
                        } else {
                            "$itemId:all"
                        }
                        furnaceVm.setExpandedItem(expandKey)
                    },
                    onWeightModeChange = furnaceVm::setWeightMode,
                    onMethodChange = furnaceVm::setMethod,
                    onToggleExpandKey = { key ->
                        furnaceVm.setExpandedItem(if (state.expandedItemId == key) null else key)
                    },
                    onOverallWeightChange = furnaceVm::setOverallWeight,
                    onBlockWeightChange = furnaceVm::setBlockWeight,
                    onPartTargetChange = furnaceVm::setPartTarget,
                    onPartLockWholeChange = furnaceVm::setPartLockWhole,
                    onAddPartLock = furnaceVm::addPartLock,
                    onRemovePartLock = furnaceVm::removePartLock,
                    onEditCustomText = furnaceVm::updateCustomPartText,
                    onItemRequirementChange = furnaceVm::setItemRequirement,
                    onItemFollowChange = furnaceVm::setItemFollow,
                    onRemoveItem = furnaceVm::removeItem,
                    onRemoveItemFromBlock = furnaceVm::removeItemFromTarget,
                    onResolveTargetConflict = furnaceVm::setTargetLockConflictChoice,
                    onRemoveOutputLock = furnaceVm::removeOutputLock,
                    onRequirementChange = furnaceVm::setRequirement,
                    onTargetEnabledChange = furnaceVm::setTargetEnabled,
                    onResetTargetsAuto = furnaceVm::resetTargetsEnabledAuto,
                    onEditTargetFormat = hostState::openEditTargetFormat,
                    onAddTargetClick = hostState::openAddTarget,
                    onSelectTemplate = furnaceVm::setTemplate,
                    onOutputFormatChange = furnaceVm::setOutputFormat,
                    onModelChange = furnaceVm::setModel,
                    onOpenProviders = onOpenProviders,
                    onOpenLibraryPicker = hostState::openLibraryPicker,
                    onOpenCustomText = { hostState.openCustomText() },
                    onOpenManualSplitForItem = { item ->
                        val raw = item.parts.joinToString("\n\n") { it.text }
                        hostState.openCustomText(
                            replaceItemId = item.id,
                            initialTitle = item.title,
                            initialText = raw,
                            startInManualSplit = true,
                        )
                    },
                    onOpenAiSplitForItem = { item ->
                        val raw = item.parts.joinToString("\n\n") { it.text }
                        hostState.openTextSplit(
                            replaceItemId = item.id,
                            title = item.title,
                            text = raw,
                        )
                    },
                    onOpenRecipes = hostState::openRecipes,
                    modifier = Modifier.weight(1f),
                )
            }
            DistillFurnaceTab.RUNS -> {
                val activeRun = state.activeRun
                val lockedTargetIds = remember(activeRun, recipe, state.lockedRunOutputs) {
                    if (activeRun == null) emptyMap()
                    else resolveLockedOutputIdsForRun(activeRun, recipe, state.lockedRunOutputs)
                }
                DistillFurnaceRunPanel(
                    runs = state.furnace?.runs.orEmpty(),
                    activeRun = activeRun,
                    activeRunStyle = state.activeRunStyle,
                    activeRunCandidates = state.activeRunCandidates,
                    activeRunAdjustmentWorks = state.activeRunAdjustmentWorks,
                    lockedTargetIds = lockedTargetIds,
                    busy = state.busy,
                    listState = runListState,
                    onScrollChanged = furnaceVm::updateRunScroll,
                    onSelectRun = furnaceVm::selectRun,
                    onStopRun = furnaceVm::stopRun,
                    onRetryGroup = furnaceVm::retryRun,
                    onResolveConflict = furnaceVm::resolveRunConflict,
                    onToggleLockOutput = { rId, tId, existingLockId ->
                        if (existingLockId != null) {
                            furnaceVm.unlockRunOutput(rId, tId, existingLockId)
                        } else {
                            furnaceVm.lockRunOutput(rId, tId)
                        }
                    },
                    onRequestRetryConfirm = hostState::openRetryConfirm,
                    onRequestApplyEdit = hostState::openApplyOutputEdit,
                    onRequestManualEdit = hostState::openManualBlockEdit,
                    onOpenAiAdjust = { detail, scopeMode, blockIds ->
                        hostState.openRunAdjust(
                            DistillAdjustSheetRequest(
                                style = detail,
                                scopeMode = scopeMode,
                                initialTargetBlockIds = blockIds,
                            ),
                        )
                    },
                    onOpenCandidates = hostState::openRunCandidates,
                    onStopAdjustment = { wid -> scope.launch { onStopAdjustment(wid) } },
                    onRetryAdjustment = { wid, nonStream -> scope.launch { onRetryAdjustment(wid, nonStream) } },
                    onCopyText = onCopyText,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    // Single-slot modal sheet host (strictly at most one ModalBottomSheet mounted at a time)
    FurnaceOverlayHost(
        hostState = hostState,
        state = state,
        furnaceVm = furnaceVm,
        styles = styles,
        importedFileTitle = importedFileTitle,
        importedFileText = importedFileText,
        onConsumeImportedFile = {
            importedFileTitle = null
            importedFileText = null
        },
        onRequestReadTextFile = {
            runCatching { plainTextPicker.launch(arrayOf("text/*", "application/octet-stream", "*/*")) }
                .onFailure { furnaceVm.emitMessage(context.getString(R.string.distill_file_failure), isError = true) }
        },
        onOpenTrial = onOpenTrial,
        onPreviewAdjustment = onPreviewAdjustment,
        onStartAdjustment = onStartAdjustment,
        onAdoptCandidate = onAdoptCandidate,
        onUpdateCandidateItem = onUpdateCandidateItem,
        onDiscardCandidate = onDiscardCandidate,
        onRestoreVersion = onRestoreVersion,
        onCreateStyleCopy = onCreateStyleCopy,
        onCopyText = onCopyText,
    )
}

/**
 * Reusable Furnace fixed bottom bar (handles both Input and Runs tabs).
 * Share the same [FurnaceUiHostState] with [FurnaceContent] so overlays and focus jumps stay wired.
 */
@Composable
internal fun FurnaceBottomBar(
    furnaceVm: DistillFurnaceVM,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    onOpenTrial: (styleId: String, candidateId: String?) -> Unit,
    onOpenMerge: (styleId: String) -> Unit,
    onOpenFiledStyle: (styleId: String) -> Unit,
    modifier: Modifier = Modifier,
    hostState: FurnaceUiHostState = rememberFurnaceUiHostState(),
    applyNavigationBarsPadding: Boolean = true,
) {
    val context = LocalContext.current
    val state by furnaceVm.uiState.collectAsStateWithLifecycle()
    val recipe = state.effectiveRecipe
    val preview = state.preview

    when (state.tab) {
        DistillFurnaceTab.INPUT -> {
            val localModelResolution = remember(settings, recipe.model, configDefaultModel) {
                DistillGeneration.resolveTarget(
                    settings = settings,
                    styleSelection = recipe.model,
                    configDefaultSelection = configDefaultModel,
                )
            }
            val effectiveModelErrorCode = remember(preview.requestCount, preview.modelErrorCode, localModelResolution) {
                if (preview.requestCount <= 0) null
                else preview.modelErrorCode ?: (localModelResolution as? DistillModelResolution.Unavailable)?.errorCode
            }
            val resolvedModelName = remember(localModelResolution, preview.model, recipe.model) {
                (localModelResolution as? DistillModelResolution.Ready)?.target?.selectionSnapshot?.modelName
                    ?: preview.model?.modelName
                    ?: recipe.model?.modelName
            }

            FurnaceInputBottomBar(
                hasItems = recipe.items.isNotEmpty(),
                requestCount = preview.requestCount,
                blockingCode = preview.blockingCode,
                modelErrorCode = effectiveModelErrorCode,
                resolvedModelName = resolvedModelName,
                anyRunActive = state.anyRunActive,
                busy = state.busy,
                applyNavigationBarsPadding = applyNavigationBarsPadding,
                onSwitchTogether = { furnaceVm.setMethod(DistillFurnaceMethod.TOGETHER) },
                onFocusModelPicker = hostState::requestFocusModelPicker,
                onOpenPreview = {
                    if (recipe.items.isEmpty()) {
                        furnaceVm.emitMessage(context.getString(R.string.distill_furnace_block_empty))
                        hostState.openLibraryPicker()
                    } else if (preview.blockingCode == "unassigned_materials") {
                        furnaceVm.emitMessage(context.getString(R.string.distill_furnace_block_unassigned), isError = true)
                    } else if (preview.blockingCode == "no_target_blocks") {
                        furnaceVm.emitMessage(context.getString(R.string.distill_furnace_block_no_targets), isError = true)
                        hostState.requestFocusModelPicker()
                    } else {
                        hostState.openPromptPreview()
                    }
                },
                onSaveRecipe = {
                    if (recipe.items.isEmpty()) {
                        furnaceVm.emitMessage(context.getString(R.string.distill_furnace_block_empty))
                        hostState.openLibraryPicker()
                    } else {
                        hostState.openSaveRecipe()
                    }
                },
                onStart = {
                    when {
                        state.anyRunActive -> furnaceVm.selectTab(DistillFurnaceTab.RUNS)
                        preview.blockingCode == "furnace_empty" -> {
                            furnaceVm.emitMessage(context.getString(R.string.distill_furnace_block_empty))
                            hostState.openLibraryPicker()
                        }
                        preview.blockingCode == "unassigned_materials" -> {
                            furnaceVm.emitMessage(context.getString(R.string.distill_furnace_block_unassigned), isError = true)
                        }
                        preview.blockingCode == "no_target_blocks" -> {
                            furnaceVm.emitMessage(context.getString(R.string.distill_furnace_block_no_targets), isError = true)
                            hostState.requestFocusModelPicker()
                        }
                        preview.requestCount > 0 && effectiveModelErrorCode != null -> {
                            furnaceVm.emitMessage(
                                context.getString(distillJobErrorLabelRes(effectiveModelErrorCode)),
                                isError = true,
                            )
                            hostState.requestFocusModelPicker()
                        }
                        else -> furnaceVm.startBlend()
                    }
                },
                modifier = modifier,
            )
        }
        DistillFurnaceTab.RUNS -> {
            val run = state.activeRun ?: return
            val lockedMap = remember(run, recipe, state.lockedRunOutputs) {
                resolveLockedOutputIdsForRun(run, recipe, state.lockedRunOutputs)
            }
            FurnaceRunBottomActionBar(
                run = run,
                activeRunStyle = state.activeRunStyle,
                lockedCount = lockedMap.size,
                busy = state.busy,
                applyNavigationBarsPadding = applyNavigationBarsPadding,
                onTryWrite = { onOpenTrial(run.summary.styleId, null) },
                onFileToLibrary = {
                    val suggested = run.summary.name.ifBlank {
                        context.getString(R.string.distill_furnace_default_run_name, run.summary.ordinal)
                    }
                    hostState.openFileRun(PendingFileDialog(run.summary.runId, suggested, forMerge = false))
                },
                onOpenFiledStyle = { onOpenFiledStyle(run.summary.styleId) },
                onMergeAssistant = {
                    if (run.summary.filed && !run.summary.styleDeleted) {
                        onOpenMerge(run.summary.styleId)
                    } else {
                        val suggested = run.summary.name.ifBlank {
                            context.getString(R.string.distill_furnace_default_run_name, run.summary.ordinal)
                        }
                        hostState.openFileRun(PendingFileDialog(run.summary.runId, suggested, forMerge = true))
                    }
                },
                onRebrewSame = {
                    val locks = collectRunOutputLocksForRebrew(
                        run = run,
                        activeRunStyle = state.activeRunStyle,
                        effectiveRecipe = recipe,
                        trackedByRun = state.lockedRunOutputs,
                    )
                    furnaceVm.startBlend(fromRunId = run.summary.runId, outputLocks = locks)
                },
                onLoadToEdit = {
                    furnaceVm.loadRunToEdit(run.summary.runId, lockedMap.keys)
                },
                onAiAdjustFull = {
                    state.activeRunStyle?.let { detail ->
                        hostState.openRunAdjust(
                            DistillAdjustSheetRequest(
                                style = detail,
                                scopeMode = DistillCandidateScopeMode.FULL,
                            ),
                        )
                    }
                },
                onDiscardRun = { furnaceVm.discardRun(run.summary.runId, run.summary.ordinal) },
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun FurnaceOverflowMenu(
    expanded: Boolean,
    hasFurnace: Boolean,
    anyRunActive: Boolean,
    onDismiss: () -> Unit,
    onImportRecipe: () -> Unit,
    onOpenHistory: () -> Unit,
    onCreateNewEmpty: () -> Unit,
    onDiscardFurnace: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
    ) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.distill_recipe_import)) },
            leadingIcon = { Icon(HugeIcons.FileImport, null, modifier = Modifier.size(17.dp)) },
            onClick = onImportRecipe,
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.distill_furnace_switch_history)) },
            leadingIcon = { Icon(HugeIcons.TransactionHistory, null, modifier = Modifier.size(17.dp)) },
            onClick = onOpenHistory,
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.distill_furnace_new_empty)) },
            leadingIcon = { Icon(HugeIcons.Add01, null, modifier = Modifier.size(17.dp)) },
            enabled = !anyRunActive,
            onClick = onCreateNewEmpty,
        )
        if (hasFurnace) {
            HorizontalDivider()
            DropdownMenuItem(
                text = {
                    Text(
                        text = stringResource(R.string.distill_furnace_discard),
                        color = colors.error,
                    )
                },
                leadingIcon = { Icon(HugeIcons.Delete01, null, tint = colors.error, modifier = Modifier.size(17.dp)) },
                enabled = !anyRunActive,
                onClick = onDiscardFurnace,
            )
        }
    }
}

@Composable
private fun FurnaceOverlayHost(
    hostState: FurnaceUiHostState,
    state: DistillFurnaceUiState,
    furnaceVm: DistillFurnaceVM,
    styles: List<DistillStyleSummary>,
    importedFileTitle: String?,
    importedFileText: String?,
    onConsumeImportedFile: () -> Unit,
    onRequestReadTextFile: () -> Unit,
    onOpenTrial: (styleId: String, candidateId: String?) -> Unit,
    onPreviewAdjustment: suspend (DistillAdjustmentStartRequest) -> DistillAdjustmentPreview,
    onStartAdjustment: suspend (DistillAdjustmentStartRequest) -> DistillAdjustmentStartResult,
    onAdoptCandidate: suspend (DistillAdoptCandidateRequest) -> DistillAdoptResult,
    onUpdateCandidateItem: suspend (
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
    ) -> DistillCandidate?,
    onDiscardCandidate: suspend (styleId: String, candidateId: String) -> Unit,
    onRestoreVersion: suspend (style: DistillStyleDetail, versionId: String, blockIds: List<String>?) -> DistillRestoreResult,
    onCreateStyleCopy: suspend (DistillCreateStyleRequest) -> DistillStyleDetail?,
    onCopyText: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val recipe = state.effectiveRecipe
    var runCandidateConflict by remember { mutableStateOf<CandidateAdoptConflictState?>(null) }
    var candidateActionBusy by remember { mutableStateOf(false) }

    when (val overlay = hostState.activeOverlay) {
        null -> Unit

        FurnaceOverlay.LibraryPicker -> {
            FurnaceLibraryPickerSheet(
                styles = styles,
                onAddInputs = { inputs -> furnaceVm.addInputs(inputs, showFloatingNotice = false) },
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        is FurnaceOverlay.CustomText -> {
            FurnaceCustomTextSheet(
                targets = recipe.targets,
                initialTitle = overlay.initialTitle,
                initialText = overlay.initialText,
                startInManualSplit = overlay.startInManualSplit,
                importedFileTitle = importedFileTitle,
                importedFileText = importedFileText,
                onConsumeImportedFile = onConsumeImportedFile,
                onRequestReadTextFile = onRequestReadTextFile,
                onConfirmParts = { title, parts ->
                    if (overlay.replaceItemId != null) {
                        furnaceVm.replaceItemWithParts(overlay.replaceItemId, title, parts)
                    } else {
                        furnaceVm.addInputs(
                            listOf(
                                DistillFurnaceInput(
                                    kind = DistillFurnaceItemKind.TEXT,
                                    title = title,
                                    parts = parts,
                                ),
                            ),
                            showFloatingNotice = false,
                        )
                    }
                },
                onRequestAiSplit = { title, rawText ->
                    hostState.openTextSplit(
                        replaceItemId = overlay.replaceItemId,
                        title = title,
                        text = rawText,
                    )
                },
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        is FurnaceOverlay.TextSplit -> {
            val splitTargets = remember(recipe.targets, context) {
                recipe.targets.map { t -> DistillSplitTarget(key = t.key, title = resolveFurnaceTargetLabel(t, context)) }
            }
            TextSplitSheet(
                text = overlay.text,
                onDone = { parts ->
                    hostState.activeOverlay = null
                    if (parts.isNotEmpty()) {
                        if (overlay.replaceItemId == null) clearFurnaceCustomTextDraft()
                        if (overlay.replaceItemId != null) {
                            furnaceVm.replaceItemWithParts(overlay.replaceItemId, overlay.title, parts)
                        } else {
                            furnaceVm.addInputs(
                                listOf(
                                    DistillFurnaceInput(
                                        kind = DistillFurnaceItemKind.TEXT,
                                        title = overlay.title,
                                        parts = parts,
                                    ),
                                ),
                                showFloatingNotice = false,
                            )
                        }
                    }
                },
                onDismiss = { hostState.activeOverlay = null },
                targets = splitTargets,
                initialModel = recipe.model,
            )
        }

        FurnaceOverlay.Recipes -> {
            DistillRecipeSheet(
                recipes = state.recipes,
                canSaveCurrent = recipe.items.isNotEmpty(),
                busy = state.busy,
                onRequestSaveCurrent = hostState::openSaveRecipe,
                onLoadRecipe = { id ->
                    furnaceVm.loadRecipe(id) { hostState.activeOverlay = null }
                },
                onRenameRecipe = furnaceVm::renameRecipe,
                onDuplicateRecipe = furnaceVm::duplicateRecipe,
                onDeleteRecipe = furnaceVm::deleteRecipe,
                onOpenRecipeFile = hostState::openRecipeFile,
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        FurnaceOverlay.SaveRecipe -> {
            val originRecipe = state.furnace?.recipeId?.let { originId ->
                state.recipes.firstOrNull { it.id == originId }
            }
            val defaultName = stringResource(R.string.distill_recipe_default_name, state.recipes.size + 1)
            DistillRecipeSaveDialog(
                originRecipe = originRecipe,
                defaultNewName = defaultName,
                busy = state.busy,
                onConfirm = { name, updateId, updateRev ->
                    furnaceVm.saveRecipe(name, updateId, updateRev) {
                        hostState.activeOverlay = null
                    }
                },
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        is FurnaceOverlay.RecipeFile -> {
            RecipeFileSheet(
                recipeId = overlay.recipeId,
                onImported = { importedId ->
                    hostState.activeOverlay = null
                    furnaceVm.onRecipeImported(importedId)
                },
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        FurnaceOverlay.History -> {
            FurnaceHistorySheet(
                currentFurnaceId = state.furnace?.id,
                furnaces = state.recentFurnaces,
                loadError = state.historyLoadError,
                busy = state.busy,
                anyRunActive = state.anyRunActive,
                onSelect = { id ->
                    hostState.activeOverlay = null
                    furnaceVm.switchFurnace(id)
                },
                onCreateNewEmpty = {
                    furnaceVm.createNewEmptyFurnace { hostState.activeOverlay = null }
                },
                onRetryLoad = furnaceVm::refreshRecentFurnaces,
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        FurnaceOverlay.AddTarget -> {
            AddFurnaceTargetSheet(
                onConfirm = { title ->
                    furnaceVm.addCustomTarget(title)
                    hostState.activeOverlay = null
                },
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        is FurnaceOverlay.EditTargetFormat -> {
            TemplateBlockFormatOverrideSheet(
                blockTitle = resolveFurnaceTargetLabel(overlay.target, context),
                globalFormat = recipe.outputFormat,
                initialOverride = overlay.target.formatOverride,
                readOnly = false,
                onSave = { override -> furnaceVm.setTargetFormatOverride(overlay.target.id, override) },
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        FurnaceOverlay.PromptPreview -> {
            FurnacePromptPreviewSheet(
                recipe = recipe,
                onCopyText = onCopyText,
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        is FurnaceOverlay.RunAdjust -> {
            DistillAdjustSheet(
                request = overlay.request,
                onPreview = onPreviewAdjustment,
                onStart = onStartAdjustment,
                onOpenSource = {
                    hostState.activeOverlay = null
                    furnaceVm.selectTab(DistillFurnaceTab.INPUT)
                    furnaceVm.emitMessage(context.getString(R.string.distill_furnace_adjust_open_source_hint))
                },
                onStarted = {
                    furnaceVm.emitMessage(context.getString(R.string.distill_adjust_running))
                },
                onError = { err -> furnaceVm.emitMessage(err, isError = true) },
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        is FurnaceOverlay.RunCandidates -> {
            val runStyleForCandidates = state.activeRunStyle
            if (runStyleForCandidates != null) {
                val candidateEditSavedMsg = stringResource(R.string.distill_candidate_edit_saved)
                val candidateRevConflictMsg = stringResource(R.string.distill_candidate_revision_conflict)
                val saveFailedMsg = stringResource(R.string.distill_save_failed)
                val undoLabel = stringResource(R.string.distill_undo)
                val untitledLabel = stringResource(R.string.distill_untitled)
                CandidateReviewSheet(
                    candidates = state.activeRunCandidates,
                    currentBlocks = runStyleForCandidates.blocks,
                    busy = candidateActionBusy,
                    conflictState = runCandidateConflict,
                    initialCandidateId = overlay.focusedCandidateId,
                    onAdoptItems = { candidateId, candidateRevision, selections, forceIds ->
                        if (candidateActionBusy) return@CandidateReviewSheet
                        candidateActionBusy = true
                        scope.launch {
                            try {
                                val req = DistillAdoptCandidateRequest(
                                    operationId = Uuid.random().toString(),
                                    styleId = runStyleForCandidates.id,
                                    candidateId = candidateId,
                                    selections = selections,
                                    forceOverwriteItemIds = forceIds,
                                    createBackupVersion = true,
                                    expectedCandidateRevision = candidateRevision,
                                )
                                when (val res = onAdoptCandidate(req)) {
                                    is DistillAdoptResult.Adopted -> {
                                        runCandidateConflict = null
                                        val count = res.adoptedItemIds.size.coerceAtLeast(selections.size)
                                        val backupId = res.backupVersionId
                                        furnaceVm.emitMessage(
                                            text = context.getString(R.string.distill_candidate_adopted_toast, count),
                                            actionLabel = if (backupId != null) undoLabel else null,
                                            onAction = if (backupId != null) {
                                                {
                                                    scope.launch {
                                                        runCatching { onRestoreVersion(res.style, backupId, null) }
                                                    }
                                                }
                                            } else null,
                                        )
                                        if (res.candidate.status == DistillCandidateStatus.ADOPTED) {
                                            hostState.activeOverlay = null
                                        }
                                    }
                                    is DistillAdoptResult.PartialConflict -> {
                                        runCandidateConflict = CandidateAdoptConflictState(
                                            candidateId = candidateId,
                                            candidateRevision = res.candidate.revision,
                                            originalSelections = selections,
                                            conflicts = res.conflicts,
                                            adoptedCount = res.adoptedItemIds.size,
                                        )
                                    }
                                    is DistillAdoptResult.NotFound -> {
                                        runCandidateConflict = null
                                        furnaceVm.emitMessage(saveFailedMsg, isError = true)
                                    }
                                }
                            } catch (_: DistillCandidateConflictException) {
                                runCandidateConflict = null
                                furnaceVm.emitMessage(candidateRevConflictMsg, isError = true)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (e: Exception) {
                                furnaceVm.emitMessage(furnaceErrorMessage(context, e), isError = true)
                            } finally {
                                candidateActionBusy = false
                            }
                        }
                    },
                    onSaveCandidateItemEdit = { cand, itemId, st, expand ->
                        if (!candidateActionBusy) {
                            candidateActionBusy = true
                            scope.launch {
                                try {
                                    onUpdateCandidateItem.saveItem(
                                        runStyleForCandidates.id, cand.id, cand.revision, itemId, st, expand,
                                    )
                                    furnaceVm.emitMessage(candidateEditSavedMsg)
                                } catch (_: DistillCandidateConflictException) {
                                    furnaceVm.emitMessage(candidateRevConflictMsg, isError = true)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    furnaceVm.emitMessage(furnaceErrorMessage(context, e), isError = true)
                                } finally {
                                    candidateActionBusy = false
                                }
                            }
                        }
                    },
                    onSaveCandidateItemEditSilent = { candId, expectedRev, itemId, st, expand ->
                        onUpdateCandidateItem.saveItem(runStyleForCandidates.id, candId, expectedRev, itemId, st, expand)
                    },
                    flushScope = furnaceVm.viewModelScope,
                    onContinueAdjustCandidate = { cand ->
                        runCandidateConflict = null
                        hostState.openRunAdjust(
                            DistillAdjustSheetRequest(
                                style = runStyleForCandidates,
                                scopeMode = DistillCandidateScopeMode.FULL,
                                sourceCandidate = cand,
                            ),
                        )
                    },
                    onTrialCandidate = { candId ->
                        runCandidateConflict = null
                        hostState.activeOverlay = null
                        onOpenTrial(runStyleForCandidates.id, candId)
                    },
                    onDiscardCandidate = { candId ->
                        if (!candidateActionBusy) {
                            candidateActionBusy = true
                            scope.launch {
                                try {
                                    onDiscardCandidate(runStyleForCandidates.id, candId)
                                    runCandidateConflict = null
                                    furnaceVm.emitMessage(context.getString(R.string.distill_candidate_discarded_toast))
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    furnaceVm.emitMessage(furnaceErrorMessage(context, e), isError = true)
                                } finally {
                                    candidateActionBusy = false
                                }
                            }
                        }
                    },
                    onSaveCandidateAsNewStyle = { _, editedBlocks ->
                        if (!candidateActionBusy) {
                            candidateActionBusy = true
                            scope.launch {
                                try {
                                    val freshBlocks = editedBlocks.mapIndexed { idx, b ->
                                        b.copy(id = Uuid.random().toString(), orderIndex = idx, revision = 1L)
                                    }
                                    val copy = onCreateStyleCopy(
                                        DistillCreateStyleRequest(
                                            operationId = Uuid.random().toString(),
                                            styleId = Uuid.random().toString(),
                                            name = runStyleForCandidates.name.ifBlank { untitledLabel },
                                            blocks = freshBlocks,
                                        ),
                                    )
                                    if (copy != null) {
                                        furnaceVm.emitMessage(
                                            context.getString(
                                                R.string.distill_duplicated_toast,
                                                copy.name.ifBlank { untitledLabel },
                                            ),
                                        )
                                    } else {
                                        furnaceVm.emitMessage(saveFailedMsg, isError = true)
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    furnaceVm.emitMessage(furnaceErrorMessage(context, e), isError = true)
                                } finally {
                                    candidateActionBusy = false
                                }
                            }
                        }
                    },
                    onReExtractMissing = { missingBlockIds ->
                        runCandidateConflict = null
                        hostState.openRunAdjust(
                            DistillAdjustSheetRequest(
                                style = runStyleForCandidates,
                                scopeMode = DistillCandidateScopeMode.BLOCK,
                                initialTargetBlockIds = missingBlockIds.toList(),
                            ),
                        )
                        furnaceVm.emitMessage(context.getString(R.string.distill_furnace_reextract_missing_hint))
                    },
                    onDismissConflict = { runCandidateConflict = null },
                    onCopyText = onCopyText,
                    onDismiss = {
                        runCandidateConflict = null
                        hostState.activeOverlay = null
                    },
                )
            } else {
                hostState.activeOverlay = null
            }
        }

        is FurnaceOverlay.RetryConfirm -> {
            FurnaceRetryConfirmSheet(
                req = overlay.request,
                onConfirm = {
                    val req = overlay.request
                    hostState.activeOverlay = null
                    furnaceVm.retryRun(req.runId, listOf(req.groupId), true, req.streamOverride)
                },
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        is FurnaceOverlay.ApplyOutputEdit -> {
            val req = overlay.request
            FurnaceApplyOutputEditSheet(
                draftKey = "furnace_apply:${req.runId}:${req.output.targetId}",
                output = req.output,
                busy = state.busy,
                onCopyText = onCopyText,
                onConfirm = { editedText ->
                    furnaceVm.applyRunOutput(req.runId, req.output.targetId, editedText, req.expectedCurrent) {
                        hostState.activeOverlay = null
                    }
                },
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        is FurnaceOverlay.ManualBlockEdit -> {
            val req = overlay.request
            FurnaceManualEditBlockSheet(
                draftKey = "furnace_block:${req.styleDetail.id}:${req.blockId}",
                title = req.title,
                initialText = req.initialText,
                busy = state.busy,
                onConfirm = { nextText ->
                    furnaceVm.saveManualBlockEdit(req.styleDetail, req.blockId, req.initialText, nextText) {
                        hostState.activeOverlay = null
                    }
                },
                onDismiss = { hostState.activeOverlay = null },
            )
        }

        is FurnaceOverlay.FileRun -> {
            val req = overlay.request
            FurnaceFileRunSheet(
                req = req,
                busy = state.busy,
                onConfirm = { finalName ->
                    hostState.activeOverlay = null
                    furnaceVm.fileRun(req.runId, finalName, req.forMerge)
                },
                onDismiss = { hostState.activeOverlay = null },
            )
        }
    }
}

@Composable
private fun FurnaceTabBar(
    activeTab: DistillFurnaceTab,
    runsCount: Int,
    embedded: Boolean,
    hasFurnace: Boolean,
    anyRunActive: Boolean,
    onSelectTab: (DistillFurnaceTab) -> Unit,
    onOpenRecipes: () -> Unit,
    onImportRecipe: () -> Unit,
    onOpenHistory: () -> Unit,
    onCreateNewEmpty: () -> Unit,
    onDiscardFurnace: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var embeddedMenuOpen by remember { mutableStateOf(false) }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = colors.surfaceContainerLow,
                border = BorderStroke(0.65.dp, colors.outlineVariant.copy(alpha = 0.55f)),
                modifier = Modifier
                    .weight(1f)
                    .height(32.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    DistillFurnaceTab.entries.forEach { tab ->
                        val selected = tab == activeTab
                        val label = when (tab) {
                            DistillFurnaceTab.INPUT -> stringResource(R.string.distill_furnace_tab_input)
                            DistillFurnaceTab.RUNS -> if (runsCount > 0) {
                                stringResource(R.string.distill_furnace_tab_runs_count, runsCount)
                            } else {
                                stringResource(R.string.distill_furnace_tab_runs)
                            }
                        }
                        Surface(
                            onClick = { onSelectTab(tab) },
                            shape = MaterialTheme.shapes.extraSmall,
                            color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
                            contentColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxSize()
                                .testTag("furnace_tab_${tab.key}"),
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

            if (embedded) {
                TextButton(
                    onClick = onOpenRecipes,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(32.dp).testTag("furnace_recipes_button"),
                ) {
                    Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.distill_recipe_title), style = MaterialTheme.typography.labelMedium)
                }
                Box {
                    IconButton(
                        onClick = { embeddedMenuOpen = true },
                        modifier = Modifier.size(32.dp).testTag("furnace_more_button"),
                    ) {
                        Icon(
                            HugeIcons.MoreVertical,
                            stringResource(R.string.more_options),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    FurnaceOverflowMenu(
                        expanded = embeddedMenuOpen,
                        hasFurnace = hasFurnace,
                        anyRunActive = anyRunActive,
                        onDismiss = { embeddedMenuOpen = false },
                        onImportRecipe = {
                            embeddedMenuOpen = false
                            onImportRecipe()
                        },
                        onOpenHistory = {
                            embeddedMenuOpen = false
                            onOpenHistory()
                        },
                        onCreateNewEmpty = {
                            embeddedMenuOpen = false
                            onCreateNewEmpty()
                        },
                        onDiscardFurnace = {
                            embeddedMenuOpen = false
                            onDiscardFurnace()
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FurnaceInputTabContent(
    state: DistillFurnaceUiState,
    recipe: DistillFurnaceRecipe,
    templates: List<DistillTemplate>,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    resolvedModelName: String?,
    effectiveModelErrorCode: String?,
    noticesByItemId: Map<String, List<DistillFurnaceNotice>>,
    settingsExpanded: Boolean,
    formatExpanded: Boolean,
    listState: LazyListState,
    onToggleSettingsExpanded: () -> Unit,
    onToggleFormatExpanded: () -> Unit,
    onRetrySave: () -> Unit,
    onDismissLoadNotices: () -> Unit,
    onJumpToLockReselect: (String) -> Unit,
    onWeightModeChange: (DistillFurnaceWeightMode) -> Unit,
    onMethodChange: (DistillFurnaceMethod) -> Unit,
    onToggleExpandKey: (String) -> Unit,
    onOverallWeightChange: (String, Int) -> Unit,
    onBlockWeightChange: (String, String, Int) -> Unit,
    onPartTargetChange: (String, String, String?) -> Unit,
    onPartLockWholeChange: (String, String, Boolean) -> Unit,
    onAddPartLock: (String, String, Int, Int) -> Unit,
    onRemovePartLock: (String, String, String) -> Unit,
    onEditCustomText: (String, String, String) -> Unit,
    onItemRequirementChange: (String, String) -> Unit,
    onItemFollowChange: (String, Boolean) -> Unit,
    onRemoveItem: (String) -> Unit,
    onRemoveItemFromBlock: (itemId: String, targetId: String) -> Unit,
    onResolveTargetConflict: (String, String?, Boolean) -> Unit,
    onRemoveOutputLock: (String) -> Unit,
    onRequirementChange: (String) -> Unit,
    onTargetEnabledChange: (String, Boolean?) -> Unit,
    onResetTargetsAuto: () -> Unit,
    onEditTargetFormat: (DistillFurnaceTarget) -> Unit,
    onAddTargetClick: () -> Unit,
    onSelectTemplate: (String) -> Unit,
    onOutputFormatChange: (DistillOutputFormat) -> Unit,
    onModelChange: (DistillModelSelection?) -> Unit,
    onOpenProviders: () -> Unit,
    onOpenLibraryPicker: () -> Unit,
    onOpenCustomText: () -> Unit,
    onOpenManualSplitForItem: (DistillFurnaceItem) -> Unit,
    onOpenAiSplitForItem: (DistillFurnaceItem) -> Unit,
    onOpenRecipes: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val preview = state.preview
    val previewByTarget = remember(preview.targets) { preview.targets.associateBy { it.targetId } }
    val itemById = remember(recipe.items) { recipe.items.associateBy { it.id } }

    Column(modifier = modifier.fillMaxSize()) {
        // Unsaved retry banner (zero height when clean)
        if (state.saveError) {
            Surface(
                onClick = onRetrySave,
                color = colors.errorContainer,
                contentColor = colors.onErrorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(HugeIcons.Alert02, null, modifier = Modifier.size(15.dp))
                    Text(
                        text = stringResource(R.string.distill_furnace_unsaved_retry),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // Scrollable materials & secondary settings
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .testTag("furnace_input_list"),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Recipe load notices banner (updated finalized, deleted source, lock lost)
            if (state.loadNotices.isNotEmpty()) {
                item("load_notices_banner") {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = colors.tertiaryContainer.copy(alpha = 0.65f),
                        modifier = Modifier.fillMaxWidth().testTag("furnace_load_notices"),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_recipe_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onTertiaryContainer,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = onDismissLoadNotices, modifier = Modifier.size(24.dp)) {
                                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(14.dp))
                                }
                            }
                            state.loadNotices.forEach { notice ->
                                val itemTitle = itemById[notice.itemId]?.let { resolveFurnaceItemTitle(it, context) }
                                    ?: stringResource(R.string.distill_untitled)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = furnaceNoticeText(notice, itemTitle),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onTertiaryContainer,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (notice.kind == DistillFurnaceNoticeKind.LOCK_LOST) {
                                        TextButton(
                                            onClick = { onJumpToLockReselect(notice.itemId) },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            modifier = Modifier.height(26.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.distill_furnace_reselect_lock),
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Empty state vs Materials list (hide mode switcher & secondary settings when empty)
            if (recipe.items.isEmpty()) {
                item("empty_furnace") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Fire,
                            contentDescription = null,
                            tint = colors.primary,
                            modifier = Modifier.size(28.dp),
                        )
                        Text(
                            text = stringResource(R.string.distill_furnace_empty_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalButton(
                                onClick = onOpenLibraryPicker,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("furnace_empty_add_library"),
                            ) {
                                Text(
                                    stringResource(R.string.distill_furnace_add_from_library),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                            OutlinedButton(
                                onClick = onOpenCustomText,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("furnace_empty_add_custom"),
                            ) {
                                Text(
                                    stringResource(R.string.distill_furnace_add_custom_text),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                            OutlinedButton(
                                onClick = onOpenRecipes,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("furnace_empty_open_recipes"),
                            ) {
                                Text(
                                    stringResource(R.string.distill_recipe_title),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            } else {
                // Inline WeightMode & Method switchers (never drop weights!)
                item("mode_switchers") {
                    FurnaceModeSwitcherStrip(
                        weightMode = recipe.weightMode,
                        method = recipe.method,
                        onWeightModeChange = onWeightModeChange,
                        onMethodChange = onMethodChange,
                    )
                }

                if (recipe.weightMode == DistillFurnaceWeightMode.PER_BLOCK) {
                    // Grouped by target block
                    recipe.targets.forEach { target ->
                        val members = recipe.items.filter { item -> item.parts.any { it.targetId == target.id } }
                        val targetOutputLocks = recipe.outputLocks.filter { it.targetId == target.id }
                        if (members.isEmpty() && targetOutputLocks.isEmpty()) return@forEach

                        val targetPreview = previewByTarget[target.id]
                        val targetLabel = resolveFurnaceTargetLabel(target, context)
                        val wholeLockCount = DistillFurnaceEngine.wholeLocks(recipe, target.id).size

                        item("group_header_${target.id}") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = targetLabel,
                                    style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.primary,
                                )
                                Text(
                                    text = stringResource(R.string.distill_furnace_items_count, members.size),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                                if (targetPreview != null && targetPreview.action != DistillFurnaceAction.GENERATE) {
                                    CompactInlineTag(
                                        text = stringResource(
                                            when (targetPreview.action) {
                                                DistillFurnaceAction.LOCKED -> R.string.distill_furnace_source_locked
                                                DistillFurnaceAction.REUSE -> R.string.distill_furnace_source_reuse
                                                DistillFurnaceAction.CONFLICT -> R.string.distill_furnace_source_conflict
                                                DistillFurnaceAction.EMPTY -> R.string.distill_furnace_source_empty
                                                DistillFurnaceAction.GENERATE -> R.string.distill_furnace_source_generate
                                            },
                                        ),
                                        containerColor = if (targetPreview.action == DistillFurnaceAction.CONFLICT) {
                                            colors.errorContainer
                                        } else {
                                            colors.secondaryContainer
                                        },
                                        contentColor = if (targetPreview.action == DistillFurnaceAction.CONFLICT) {
                                            colors.onErrorContainer
                                        } else {
                                            colors.onSecondaryContainer
                                        },
                                    )
                                }
                            }
                        }

                        if (wholeLockCount > 1) {
                            item("conflict_${target.id}") {
                                FurnaceWholeLockConflictCard(
                                    target = target,
                                    recipe = recipe,
                                    action = targetPreview?.action ?: DistillFurnaceAction.CONFLICT,
                                    onChoose = { keepId, keepAll -> onResolveTargetConflict(target.id, keepId, keepAll) },
                                )
                            }
                        }

                        items(targetOutputLocks, key = { "outlock_${it.id}" }) { outLock ->
                            FurnaceOutputLockRow(
                                outputLock = outLock,
                                onRemove = { onRemoveOutputLock(outLock.id) },
                            )
                        }

                        items(members, key = { "perblock_${target.id}_${it.id}" }) { item ->
                            val share = targetPreview?.shares?.firstOrNull { it.itemId == item.id }
                            val expandKey = "${item.id}:${target.id}"
                            FurnaceMaterialRow(
                                item = item,
                                targets = recipe.targets,
                                focusedTargetId = target.id,
                                targetBadgeText = null,
                                isUnassignedHighlight = false,
                                weight = item.blockWeights[target.id] ?: DistillFurnaceEngine.MIN_WEIGHT,
                                percent = share?.percent,
                                role = share?.role,
                                expanded = state.expandedItemId == expandKey,
                                notices = noticesByItemId[item.id].orEmpty(),
                                onToggleExpand = { onToggleExpandKey(expandKey) },
                                onWeightChange = { w -> onBlockWeightChange(item.id, target.id, w) },
                                onTargetChange = { pId, tId -> onPartTargetChange(item.id, pId, tId) },
                                onLockWholeChange = { pId, locked -> onPartLockWholeChange(item.id, pId, locked) },
                                onAddLock = { pId, s, e -> onAddPartLock(item.id, pId, s, e) },
                                onRemoveLock = { pId, lId -> onRemovePartLock(item.id, pId, lId) },
                                onEditCustomText = { pId, txt -> onEditCustomText(item.id, pId, txt) },
                                onRequirementChange = { req -> onItemRequirementChange(item.id, req) },
                                onFollowChange = { follow -> onItemFollowChange(item.id, follow) },
                                onOpenManualSplit = null,
                                onOpenAiSplit = null,
                                onRemove = { onRemoveItem(item.id) },
                                onRemoveFromBlock = { onRemoveItemFromBlock(item.id, target.id) },
                            )
                        }
                    }

                    // Unassigned materials section (clearly marked)
                    val unassignedItems = recipe.items.filter { item -> item.parts.any { it.targetId == null } }
                    if (unassignedItems.isNotEmpty()) {
                        item("unassigned_header") {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_furnace_unassigned),
                                        style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.error,
                                    )
                                    Text(
                                        text = stringResource(R.string.distill_furnace_items_count, unassignedItems.size),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.error,
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.distill_furnace_unassigned_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }

                        items(unassignedItems, key = { "unassigned_${it.id}" }) { item ->
                            val share = preview.unassigned.firstOrNull { it.itemId == item.id }
                            val expandKey = "${item.id}:unassigned"
                            FurnaceMaterialRow(
                                item = item,
                                targets = recipe.targets,
                                focusedTargetId = null,
                                targetBadgeText = stringResource(R.string.distill_furnace_unassigned),
                                isUnassignedHighlight = true,
                                weight = item.blockWeights[""] ?: DistillFurnaceEngine.MIN_WEIGHT,
                                percent = share?.percent,
                                role = share?.role,
                                expanded = state.expandedItemId == expandKey,
                                notices = noticesByItemId[item.id].orEmpty(),
                                onToggleExpand = { onToggleExpandKey(expandKey) },
                                onWeightChange = { w -> onBlockWeightChange(item.id, "", w) },
                                onTargetChange = { pId, tId -> onPartTargetChange(item.id, pId, tId) },
                                onLockWholeChange = { pId, locked -> onPartLockWholeChange(item.id, pId, locked) },
                                onAddLock = { pId, s, e -> onAddPartLock(item.id, pId, s, e) },
                                onRemoveLock = { pId, lId -> onRemovePartLock(item.id, pId, lId) },
                                onEditCustomText = { pId, txt -> onEditCustomText(item.id, pId, txt) },
                                onRequirementChange = { req -> onItemRequirementChange(item.id, req) },
                                onFollowChange = { follow -> onItemFollowChange(item.id, follow) },
                                onOpenManualSplit = if (item.kind == DistillFurnaceItemKind.TEXT) {
                                    { onOpenManualSplitForItem(item) }
                                } else null,
                                onOpenAiSplit = if (item.kind == DistillFurnaceItemKind.TEXT) {
                                    { onOpenAiSplitForItem(item) }
                                } else null,
                                onRemove = { onRemoveItem(item.id) },
                            )
                        }
                    }
                } else {
                    // OVERALL weight mode: one row per item + surface any whole-block conflicts / output locks
                    recipe.targets.forEach { target ->
                        val wholeLocks = DistillFurnaceEngine.wholeLocks(recipe, target.id)
                        if (wholeLocks.size > 1) {
                            val tPreview = previewByTarget[target.id]
                            item("overall_conflict_${target.id}") {
                                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        text = resolveFurnaceTargetLabel(target, context),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.error,
                                    )
                                    FurnaceWholeLockConflictCard(
                                        target = target,
                                        recipe = recipe,
                                        action = tPreview?.action ?: DistillFurnaceAction.CONFLICT,
                                        onChoose = { keepId, keepAll -> onResolveTargetConflict(target.id, keepId, keepAll) },
                                    )
                                }
                            }
                        }
                    }
                    if (recipe.outputLocks.isNotEmpty()) {
                        items(recipe.outputLocks, key = { "overall_outlock_${it.id}" }) { outLock ->
                            FurnaceOutputLockRow(
                                outputLock = outLock,
                                onRemove = { onRemoveOutputLock(outLock.id) },
                            )
                        }
                    }

                    items(recipe.items, key = { "overall_${it.id}" }) { item ->
                        val targetIds = item.parts.mapNotNull { it.targetId }.distinct()
                        val hasUnassigned = item.parts.any { it.targetId == null }
                        val targetMap = remember(recipe.targets) { recipe.targets.associateBy { it.id } }
                        val targetBadge = when {
                            targetIds.isEmpty() -> stringResource(R.string.distill_furnace_unassigned)
                            targetIds.size == 1 && !hasUnassigned ->
                                targetMap[targetIds.single()]?.let { resolveFurnaceTargetLabel(it, context) }
                                    ?: stringResource(R.string.distill_furnace_unassigned)
                            else -> stringResource(R.string.distill_furnace_parts_count, targetIds.size)
                        }
                        val share = preview.targets.asSequence()
                            .flatMap { it.shares.asSequence() }
                            .firstOrNull { it.itemId == item.id }
                            ?: preview.unassigned.firstOrNull { it.itemId == item.id }
                        val expandKey = "${item.id}:all"

                        FurnaceMaterialRow(
                            item = item,
                            targets = recipe.targets,
                            focusedTargetId = null,
                            targetBadgeText = targetBadge,
                            isUnassignedHighlight = hasUnassigned,
                            weight = item.overallWeight,
                            percent = share?.percent,
                            role = share?.role,
                            expanded = state.expandedItemId == expandKey,
                            notices = noticesByItemId[item.id].orEmpty(),
                            onToggleExpand = { onToggleExpandKey(expandKey) },
                            onWeightChange = { w -> onOverallWeightChange(item.id, w) },
                            onTargetChange = { pId, tId -> onPartTargetChange(item.id, pId, tId) },
                            onLockWholeChange = { pId, locked -> onPartLockWholeChange(item.id, pId, locked) },
                            onAddLock = { pId, s, e -> onAddPartLock(item.id, pId, s, e) },
                            onRemoveLock = { pId, lId -> onRemovePartLock(item.id, pId, lId) },
                            onEditCustomText = { pId, txt -> onEditCustomText(item.id, pId, txt) },
                            onRequirementChange = { req -> onItemRequirementChange(item.id, req) },
                            onFollowChange = { follow -> onItemFollowChange(item.id, follow) },
                            onOpenManualSplit = if (item.kind == DistillFurnaceItemKind.TEXT && hasUnassigned) {
                                { onOpenManualSplitForItem(item) }
                            } else null,
                            onOpenAiSplit = if (item.kind == DistillFurnaceItemKind.TEXT && hasUnassigned) {
                                { onOpenAiSplitForItem(item) }
                            } else null,
                            onRemove = { onRemoveItem(item.id) },
                        )
                    }
                }

                // Quick add material row
                item("add_material_row") {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = onOpenLibraryPicker,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                            modifier = Modifier.testTag("furnace_add_from_library"),
                        ) {
                            Icon(HugeIcons.Add01, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                stringResource(R.string.distill_furnace_add_from_library),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        OutlinedButton(
                            onClick = onOpenCustomText,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                            modifier = Modifier.testTag("furnace_add_custom_text"),
                        ) {
                            Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                stringResource(R.string.distill_furnace_add_custom_text),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }

                // Secondary collapsible settings section (frameless 42dp row + 0.65dp divider)
                item("secondary_settings") {
                    FurnaceSecondarySettingsSection(
                        recipe = recipe,
                        templates = templates,
                        settings = settings,
                        configDefaultModel = configDefaultModel,
                        resolvedModelName = resolvedModelName,
                        effectiveModelErrorCode = effectiveModelErrorCode,
                        requestCount = preview.requestCount,
                        expanded = settingsExpanded,
                        formatExpanded = formatExpanded,
                        onToggleExpanded = onToggleSettingsExpanded,
                        onToggleFormatExpanded = onToggleFormatExpanded,
                        onRequirementChange = onRequirementChange,
                        onTargetEnabledChange = onTargetEnabledChange,
                        onResetTargetsAuto = onResetTargetsAuto,
                        onEditTargetFormat = onEditTargetFormat,
                        onAddTargetClick = onAddTargetClick,
                        onSelectTemplate = onSelectTemplate,
                        onOutputFormatChange = onOutputFormatChange,
                        onModelChange = onModelChange,
                        onOpenProviders = onOpenProviders,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FurnaceModeSwitcherStrip(
    weightMode: DistillFurnaceWeightMode,
    method: DistillFurnaceMethod,
    onWeightModeChange: (DistillFurnaceWeightMode) -> Unit,
    onMethodChange: (DistillFurnaceMethod) -> Unit,
) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CompactSegmentPair(
                label = stringResource(R.string.distill_furnace_weight_mode),
                firstLabel = stringResource(R.string.distill_furnace_weight_per_block),
                secondLabel = stringResource(R.string.distill_furnace_weight_overall),
                firstSelected = weightMode == DistillFurnaceWeightMode.PER_BLOCK,
                onSelectFirst = { onWeightModeChange(DistillFurnaceWeightMode.PER_BLOCK) },
                onSelectSecond = { onWeightModeChange(DistillFurnaceWeightMode.OVERALL) },
                firstTag = "furnace_weight_per_block",
                secondTag = "furnace_weight_overall",
            )
            CompactSegmentPair(
                label = stringResource(R.string.distill_furnace_method),
                firstLabel = stringResource(R.string.distill_furnace_method_together),
                secondLabel = stringResource(R.string.distill_furnace_method_separate),
                firstSelected = method == DistillFurnaceMethod.TOGETHER,
                onSelectFirst = { onMethodChange(DistillFurnaceMethod.TOGETHER) },
                onSelectSecond = { onMethodChange(DistillFurnaceMethod.SEPARATE) },
                firstTag = "furnace_method_together",
                secondTag = "furnace_method_separate",
            )
        }
    }
}

@Composable
private fun CompactSegmentPair(
    label: String,
    firstLabel: String,
    secondLabel: String,
    firstSelected: Boolean,
    onSelectFirst: () -> Unit,
    onSelectSecond: () -> Unit,
    firstTag: String,
    secondTag: String,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        Surface(
            shape = MaterialTheme.shapes.small,
            color = colors.surfaceContainerLow,
            border = BorderStroke(0.65.dp, colors.outlineVariant.copy(alpha = 0.55f)),
            modifier = Modifier.height(32.dp),
        ) {
            Row(
                modifier = Modifier.padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = onSelectFirst,
                    shape = MaterialTheme.shapes.extraSmall,
                    color = if (firstSelected) colors.primaryContainer else colors.surfaceContainerLow,
                    contentColor = if (firstSelected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    modifier = Modifier.testTag(firstTag),
                ) {
                    Text(
                        text = firstLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (firstSelected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                Surface(
                    onClick = onSelectSecond,
                    shape = MaterialTheme.shapes.extraSmall,
                    color = if (!firstSelected) colors.primaryContainer else colors.surfaceContainerLow,
                    contentColor = if (!firstSelected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    modifier = Modifier.testTag(secondTag),
                ) {
                    Text(
                        text = secondLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (!firstSelected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FurnaceSecondarySettingsSection(
    recipe: DistillFurnaceRecipe,
    templates: List<DistillTemplate>,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    resolvedModelName: String?,
    effectiveModelErrorCode: String?,
    requestCount: Int,
    expanded: Boolean,
    formatExpanded: Boolean,
    onToggleExpanded: () -> Unit,
    onToggleFormatExpanded: () -> Unit,
    onRequirementChange: (String) -> Unit,
    onTargetEnabledChange: (String, Boolean?) -> Unit,
    onResetTargetsAuto: () -> Unit,
    onEditTargetFormat: (DistillFurnaceTarget) -> Unit,
    onAddTargetClick: () -> Unit,
    onSelectTemplate: (String) -> Unit,
    onOutputFormatChange: (DistillOutputFormat) -> Unit,
    onModelChange: (DistillModelSelection?) -> Unit,
    onOpenProviders: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val hasModelError = effectiveModelErrorCode != null && requestCount > 0
    val hasManualTargetOverride = remember(recipe.targets) { recipe.targets.any { it.enabled != null } }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
                .testTag("furnace_secondary_settings"),
        ) {
            HorizontalDivider(
                thickness = 0.65.dp,
                color = if (hasModelError) colors.error.copy(alpha = 0.65f) else colors.outlineVariant.copy(alpha = 0.55f),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
                    .clickable(onClick = onToggleExpanded)
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Settings02,
                    contentDescription = null,
                    tint = if (hasModelError) colors.error else colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = stringResource(R.string.distill_furnace_settings_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val summaryLine = buildString {
                        if (hasModelError) {
                            append(stringResource(distillJobErrorLabelRes(effectiveModelErrorCode)))
                        } else if (!resolvedModelName.isNullOrBlank()) {
                            append(resolvedModelName)
                        } else {
                            append(stringResource(R.string.distill_furnace_settings_summary))
                        }
                        if (recipe.targets.isNotEmpty()) {
                            append(" · ")
                            append(stringResource(R.string.distill_furnace_parts_count, recipe.targets.size))
                        }
                    }
                    Text(
                        text = summaryLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hasModelError) colors.error else colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }

            if (expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // 1. Overall requirement
                    OutlinedTextField(
                        value = recipe.requirement,
                        onValueChange = onRequirementChange,
                        label = { Text(stringResource(R.string.distill_furnace_requirement_label)) },
                        placeholder = { Text(stringResource(R.string.distill_furnace_requirement_hint)) },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth().testTag("furnace_overall_requirement"),
                    )

                    // 2. Output targets (clean 2-state toggle + reset-to-auto)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.distill_furnace_targets_label),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurfaceVariant,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (hasManualTargetOverride) {
                                    TextButton(
                                        onClick = onResetTargetsAuto,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(28.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.distill_furnace_targets_reset_auto),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = onAddTargetClick,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp),
                                ) {
                                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(13.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text(
                                        stringResource(R.string.distill_furnace_add_target),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                        val onlyUnassigned = recipe.items.isNotEmpty() &&
                            recipe.items.all { i -> i.parts.all { it.targetId == null || it.text.isBlank() } }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            recipe.targets.forEach { target ->
                                val label = resolveFurnaceTargetLabel(target, context)
                                val hasMembers = recipe.items.any { i -> i.parts.any { it.targetId == target.id } } ||
                                    recipe.outputLocks.any { it.targetId == target.id }
                                val effectiveOn = target.enabled ?: (hasMembers || onlyUnassigned)
                                CliChoiceChip(
                                    label = label,
                                    selected = effectiveOn,
                                    onClick = { onTargetEnabledChange(target.id, !effectiveOn) },
                                )
                            }
                        }
                    }

                    // 3. Target template selector
                    if (templates.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.distill_furnace_template_label),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                templates.forEach { tpl ->
                                    CliChoiceChip(
                                        label = tpl.name,
                                        selected = recipe.templateId == tpl.id,
                                        onClick = { onSelectTemplate(tpl.id) },
                                    )
                                }
                            }
                        }
                    }

                    // 4. Output format + per-block format overrides (cleanly tucked inside format section)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .clickable(onClick = onToggleFormatExpanded),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_furnace_format_label),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurfaceVariant,
                            )
                            Text(
                                text = distillFormatCompactSummary(recipe.outputFormat),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = if (formatExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                contentDescription = null,
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                        if (formatExpanded) {
                            TemplateFormatEditorSection(
                                format = recipe.outputFormat,
                                onFormatChange = onOutputFormatChange,
                            )
                            if (recipe.targets.isNotEmpty()) {
                                Column(
                                    modifier = Modifier.padding(top = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_furnace_block_format_overrides),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.onSurfaceVariant,
                                    )
                                    recipe.targets.forEach { target ->
                                        val isCustom = target.formatOverride != null
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(38.dp)
                                                .clickable { onEditTargetFormat(target) }
                                                .padding(horizontal = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = resolveFurnaceTargetLabel(target, context),
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Text(
                                                text = stringResource(
                                                    if (isCustom) R.string.distill_furnace_block_format_custom
                                                    else R.string.distill_furnace_block_format_default,
                                                ),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (isCustom) colors.primary else colors.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.5f))

                    // 5. Model picker (reuses SourceModelPickerContent)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = stringResource(R.string.distill_furnace_model_label),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurfaceVariant,
                        )
                        if (requestCount == 0 && recipe.items.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.distill_furnace_no_model_needed),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.primary,
                            )
                        }
                        SourceModelPickerContent(
                            settings = settings,
                            selection = recipe.model,
                            configDefault = configDefaultModel,
                            isSettingsDefaultMode = false,
                            onSelectionChange = onModelChange,
                            onOpenProviders = onOpenProviders,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FurnaceInputBottomBar(
    hasItems: Boolean,
    requestCount: Int,
    blockingCode: String?,
    modelErrorCode: String?,
    resolvedModelName: String?,
    anyRunActive: Boolean,
    busy: Boolean,
    applyNavigationBarsPadding: Boolean,
    onSwitchTogether: () -> Unit,
    onFocusModelPicker: () -> Unit,
    onOpenPreview: () -> Unit,
    onSaveRecipe: () -> Unit,
    onStart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val readyToStart = anyRunActive || (blockingCode == null && (requestCount == 0 || modelErrorCode == null))
    val hasBlockingHint = !anyRunActive && (blockingCode != null || (requestCount > 0 && modelErrorCode != null))

    Column(
        modifier = modifier
            .fillMaxWidth()
            .composerSurface()
            .then(if (applyNavigationBarsPadding) Modifier.navigationBarsPadding() else Modifier),
    ) {
        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))

        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            // Compact status line (blocking fix OR ready status + Send Preview action)
            if (hasBlockingHint) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val hintText = when {
                        blockingCode == "furnace_empty" -> stringResource(R.string.distill_furnace_block_empty)
                        blockingCode == "unassigned_materials" -> stringResource(R.string.distill_furnace_block_unassigned)
                        blockingCode == "no_target_blocks" -> stringResource(R.string.distill_furnace_block_no_targets)
                        modelErrorCode != null -> stringResource(distillJobErrorLabelRes(modelErrorCode))
                        else -> null
                    }
                    if (hintText != null) {
                        Text(
                            text = hintText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (blockingCode == "furnace_empty") colors.onSurfaceVariant else colors.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (blockingCode == "unassigned_materials") {
                        TextButton(
                            onClick = onSwitchTogether,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp),
                        ) {
                            Text(
                                stringResource(R.string.distill_furnace_switch_together),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    } else if (blockingCode == null && modelErrorCode != null) {
                        TextButton(
                            onClick = onFocusModelPicker,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp),
                        ) {
                            Text(
                                stringResource(R.string.distill_furnace_pick_model),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            } else if (hasItems && !anyRunActive) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(30.dp)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val statusSummary = if (requestCount == 0) {
                        stringResource(R.string.distill_furnace_no_model_needed)
                    } else {
                        resolvedModelName.orEmpty()
                    }
                    Text(
                        text = statusSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onOpenPreview,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp).testTag("furnace_preview_send"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_furnace_preview_send),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }

            // 40dp primary action bar (dimmed-but-clickable when prerequisites are missing)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onSaveRecipe,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier
                        .height(40.dp)
                        .alpha(if (hasItems) 1f else 0.45f)
                        .testTag("furnace_bottom_save_recipe"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_recipe_save),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                }

                val startLabel = when {
                    anyRunActive -> stringResource(R.string.distill_furnace_start_running)
                    !hasItems -> stringResource(R.string.distill_furnace_start)
                    requestCount == 0 -> stringResource(R.string.distill_furnace_start_reuse)
                    else -> stringResource(R.string.distill_furnace_start_requests, requestCount)
                }
                Button(
                    onClick = onStart,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .alpha(if (readyToStart) 1f else 0.45f)
                        .testTag("furnace_start_button"),
                ) {
                    Icon(HugeIcons.Fire, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = startLabel,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private data class FurnacePreviewRequestItem(
    val title: String,
    val request: DistillFurnaceRequest,
)

private data class FurnacePreviewComputed(
    val requestCount: Int,
    val generateTargetCount: Int,
    val items: List<FurnacePreviewRequestItem>,
)

@Composable
private fun FurnacePromptPreviewSheet(
    recipe: DistillFurnaceRecipe,
    onCopyText: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var computed by remember(recipe) { mutableStateOf<FurnacePreviewComputed?>(null) }

    LaunchedEffect(recipe) {
        computed = withContext(Dispatchers.Default) {
            val normalized = DistillFurnaceEngine.normalize(recipe)
            val plan = DistillFurnaceEngine.plan(normalized)
            val word = if (plan.requestCount > 0) DistillFurnaceEngine.chooseWord(normalized) else ""
            val genGroups = plan.groups.filter { it.firstOrNull()?.action == DistillFurnaceAction.GENERATE }
            val genTargetCount = genGroups.sumOf { it.size }
            val items = genGroups.map { group ->
                val title = if (normalized.method == DistillFurnaceMethod.TOGETHER && group.size > 1) {
                    context.getString(R.string.distill_furnace_run_together_group)
                } else {
                    group.joinToString(" / ") { resolveFurnaceTargetLabel(it.target, context) }
                }
                FurnacePreviewRequestItem(
                    title = title,
                    request = DistillFurnaceEngine.request(plan, group, word),
                )
            }
            FurnacePreviewComputed(
                requestCount = plan.requestCount,
                generateTargetCount = genTargetCount,
                items = items,
            )
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_furnace_preview_title),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            val data = computed
            if (data == null) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                }
            } else if (data.items.isEmpty()) {
                Text(
                    text = stringResource(R.string.distill_furnace_preview_reuse_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            } else {
                Text(
                    text = stringResource(
                        R.string.distill_furnace_preview_summary,
                        data.requestCount,
                        data.generateTargetCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    data.items.forEachIndexed { idx, entry ->
                        if (idx > 0) {
                            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "${idx + 1}. ${entry.title}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    onClick = {
                                        onCopyText("${entry.request.system}\n\n${entry.request.user}")
                                    },
                                    modifier = Modifier.size(28.dp),
                                ) {
                                    Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(15.dp))
                                }
                            }
                            Text(
                                text = stringResource(R.string.distill_furnace_preview_system),
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.primary,
                            )
                            SelectionContainer {
                                Text(
                                    text = entry.request.system,
                                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .background(colors.surfaceContainerLow)
                                        .padding(8.dp),
                                )
                            }
                            Text(
                                text = stringResource(R.string.distill_furnace_preview_user),
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.primary,
                            )
                            SelectionContainer {
                                Text(
                                    text = entry.request.user,
                                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                                    color = colors.onSurface,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .background(colors.surfaceContainerLow)
                                        .padding(8.dp),
                                )
                            }
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.distill_close))
                }
            }
        }
    }
}

@Composable
private fun FurnaceHistorySheet(
    currentFurnaceId: String?,
    furnaces: List<DistillRecipeSummary>,
    loadError: Boolean,
    busy: Boolean,
    anyRunActive: Boolean,
    onSelect: (String) -> Unit,
    onCreateNewEmpty: () -> Unit,
    onRetryLoad: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.distill_furnace_switch_history),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(
                    onClick = onCreateNewEmpty,
                    enabled = !busy && !anyRunActive,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.testTag("furnace_new_empty_btn"),
                ) {
                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.distill_furnace_new_empty),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            if (loadError) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_furnace_history_load_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.error,
                    )
                    OutlinedButton(onClick = onRetryLoad) {
                        Text(stringResource(R.string.distill_retry))
                    }
                }
            } else if (furnaces.isEmpty()) {
                Text(
                    text = stringResource(R.string.distill_furnace_history_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    furnaces.forEachIndexed { idx, entry ->
                        if (idx > 0) {
                            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.45f))
                        }
                        val isCurrent = entry.id == currentFurnaceId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(
                                    if (isCurrent) colors.primaryContainer.copy(alpha = 0.45f)
                                    else colors.surface.copy(alpha = 0f),
                                )
                                .clickable { onSelect(entry.id) }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = entry.name.ifBlank { stringResource(R.string.distill_furnace_title) },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (entry.itemTitles.isNotEmpty()) {
                                    Text(
                                        text = entry.itemTitles.joinToString("、"),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.distill_close))
                }
            }
        }
    }
}

@Composable
private fun AddFurnaceTargetSheet(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var title by remember { mutableStateOf("") }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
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
                text = stringResource(R.string.distill_editor_add_block),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                placeholder = { Text(stringResource(R.string.distill_editor_block_title_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("distill_add_block_title"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = { onConfirm(title.trim()) },
                    enabled = title.isNotBlank(),
                    modifier = Modifier.testTag("distill_add_block_confirm"),
                ) {
                    Text(stringResource(R.string.add))
                }
            }
        }
    }
}

/**
 * Non-intrusive top overlay notice after adding materials to the furnace:
 * keeps the user right where they are, with explicit Undo and View ("去看看") actions.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FurnaceAddedNoticeBar(
    notice: FurnaceAddedNotice,
    onUndo: () -> Unit,
    onGoLook: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.secondaryContainer,
        contentColor = colors.onSecondaryContainer,
        shadowElevation = 3.dp,
        modifier = modifier
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .fillMaxWidth()
            .testTag("furnace_added_notice"),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Fire,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = if (notice.count <= 1) {
                        stringResource(R.string.distill_furnace_added_one_toast)
                    } else {
                        stringResource(R.string.distill_furnace_added_toast, notice.count)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onUndo,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("furnace_added_undo"),
                ) {
                    Text(stringResource(R.string.distill_undo), style = MaterialTheme.typography.labelMedium)
                }
                FilledTonalButton(
                    onClick = onGoLook,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("furnace_added_go_look"),
                ) {
                    Text(stringResource(R.string.distill_furnace_go_look), style = MaterialTheme.typography.labelMedium)
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(14.dp))
                }
            }
        }
    }
}

// ---- Multi-encoding plain text file reader (UTF-8 / UTF-16 / GB18030 / Big5) ----

private sealed interface PlainTextImportOutcome {
    data class Success(val fileName: String, val content: String) : PlainTextImportOutcome
    data object TooLarge : PlainTextImportOutcome
    data object Empty : PlainTextImportOutcome
    data object Binary : PlainTextImportOutcome
    data object ReadError : PlainTextImportOutcome
}

private val PLAIN_TEXT_COMMON_CJK = (
    "的一是不了在人有我他这个们中来上大为和国地到以说时要就出会可也你对生能而子那得于着下自之年过发后作里" +
        "這個們來為國說時會對於著過發後裡麼没沒道看起她都好去还還"
    ).toHashSet()

private fun readPlainTextFromUri(
    context: android.content.Context,
    uri: android.net.Uri,
): PlainTextImportOutcome {
    val fileName = runCatching { FileUtils.getFileNameFromUri(context, uri) }.getOrNull().orEmpty()
    val bytes = try {
        val stream = context.contentResolver.openInputStream(uri) ?: return PlainTextImportOutcome.ReadError
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_CUSTOM_TEXT_FILE_BYTES) return PlainTextImportOutcome.TooLarge
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    } catch (_: Exception) {
        return PlainTextImportOutcome.ReadError
    }
    if (bytes.isEmpty()) return PlainTextImportOutcome.Empty
    val head = bytes.copyOf(minOf(bytes.size, 8192))
    if (looksLikeBinaryBytes(head)) return PlainTextImportOutcome.Binary
    val text = decodeImportedTextBytes(bytes)
    if (text.isBlank()) return PlainTextImportOutcome.Empty
    return PlainTextImportOutcome.Success(fileName, text)
}

private fun decodeImportedTextBytes(bytes: ByteArray): String {
    val charset = detectImportedCharset(bytes)
    val decoded = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
        .decode(ByteBuffer.wrap(bytes))
    val out = StringBuilder(decoded.length)
    for (i in decoded.indices) {
        when (val c = decoded[i]) {
            '\r' -> if (i + 1 >= decoded.length || decoded[i + 1] != '\n') out.append('\n')
            '\uFEFF', '\u0000' -> Unit
            else -> out.append(c)
        }
    }
    return out.toString()
}

private fun detectImportedCharset(bytes: ByteArray): Charset {
    detectBomCharset(bytes)?.let { return it }
    detectUnmarkedUtf16(bytes)?.let { return it }
    if (isStrictUtf8Bytes(bytes) || isMostlyUtf8Bytes(bytes)) return Charsets.UTF_8
    val sample = bytes.copyOf(minOf(bytes.size, 256 * 1024))
    val candidates = buildList {
        runCatching { Charset.forName("GB18030") }.getOrNull()?.let(::add)
        runCatching { Charset.forName("Big5") }.getOrNull()?.let(::add)
        add(Charsets.UTF_16LE)
        add(Charsets.UTF_16BE)
    }
    return candidates.maxByOrNull { scoreImportedCharset(sample, it) } ?: Charsets.UTF_8
}

private fun looksLikeBinaryBytes(head: ByteArray): Boolean {
    if (detectBomCharset(head) != null || detectUnmarkedUtf16(head) != null) return false
    return head.count { it.toInt() == 0 } > head.size / 50
}

private fun detectBomCharset(bytes: ByteArray): Charset? {
    fun at(i: Int) = bytes.getOrElse(i) { 0 }.toInt() and 0xFF
    return when {
        bytes.size >= 3 && at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF -> Charsets.UTF_8
        bytes.size >= 2 && at(0) == 0xFF && at(1) == 0xFE -> Charsets.UTF_16LE
        bytes.size >= 2 && at(0) == 0xFE && at(1) == 0xFF -> Charsets.UTF_16BE
        else -> null
    }
}

private fun detectUnmarkedUtf16(bytes: ByteArray): Charset? {
    val len = minOf(bytes.size, 256 * 1024) and 1.inv()
    if (len < 4) return null
    val sample = bytes.copyOf(len)
    if (sample.none { it.toInt() == 0 }) return null
    val (charset, share) = listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)
        .map { cs ->
            val text = String(sample, cs)
            val plausible = text.count {
                it in ' '..'~' || it == '\n' || it in PLAIN_TEXT_COMMON_CJK || it in "，。、“”！？："
            }
            cs to (if (text.isEmpty()) 0.0 else plausible.toDouble() / text.length)
        }
        .maxBy { it.second }
    return charset.takeIf { share >= 0.2 }
}

private fun isStrictUtf8Bytes(bytes: ByteArray): Boolean = try {
    Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
    true
} catch (_: CharacterCodingException) {
    false
}

private fun isMostlyUtf8Bytes(bytes: ByteArray): Boolean {
    var valid = 0
    var broken = 0
    var index = 0
    while (index < bytes.size) {
        val lead = bytes[index].toInt() and 0xFF
        val trail = when (lead) {
            in 0xC2..0xDF -> 1
            in 0xE0..0xEF -> 2
            in 0xF0..0xF4 -> 3
            else -> 0
        }
        if (lead < 0x80) {
            index++
        } else if (trail > 0 && index + trail < bytes.size &&
            (1..trail).all { bytes[index + it].toInt() and 0xC0 == 0x80 }
        ) {
            valid++
            index += trail + 1
        } else {
            broken++
            index++
        }
    }
    return valid > 0 && broken * 20 <= valid
}

private fun scoreImportedCharset(sample: ByteArray, charset: Charset): Double {
    val decoded = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
        .decode(ByteBuffer.wrap(sample))
    var common = 0
    var broken = 0
    var wide = 0
    for (i in decoded.indices) {
        val ch = decoded[i]
        if (ch == '\uFFFD') broken++
        if (ch.code >= 0x80) {
            wide++
            if (ch in PLAIN_TEXT_COMMON_CJK) common++
        }
    }
    return if (wide == 0) 0.0 else (common - broken * 2.0) / wide
}

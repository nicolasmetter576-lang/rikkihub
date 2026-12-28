package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.FloppyDisk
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
import kotlin.uuid.Uuid

private const val MAX_CUSTOM_TEXT_FILE_BYTES = 2 * 1024 * 1024

private data class PendingCustomTextSheet(
    val replaceItemId: String? = null,
    val initialTitle: String = "",
    val initialText: String = "",
    val startInManualSplit: Boolean = false,
)

private data class PendingTextSplitRequest(
    val replaceItemId: String? = null,
    val title: String,
    val text: String,
)

private data class PendingRecipeFileRequest(
    val recipeId: String?,
)

/**
 * Full-screen mobile Furnace workspace (Materials + Runs) with compact density, thumb-reachable
 * actions above IME, single-layer Back navigation, and page-scoped file launchers.
 */
@OptIn(ExperimentalLayoutApi::class)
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
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val state by furnaceVm.uiState.collectAsStateWithLifecycle()
    val recipe = state.effectiveRecipe
    val preview = state.preview

    // The library search field stays composed underneath; drop its focus so the keyboard does not follow.
    val focusManager = LocalFocusManager.current
    LaunchedEffect(Unit) { focusManager.clearFocus() }

    // Persist pending edits before Android backgrounds or kills the process.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        furnaceVm.flushInBackground()
    }

    var overflowMenuOpen by remember { mutableStateOf(false) }
    var settingsExpanded by remember { mutableStateOf(false) }
    var formatExpanded by remember { mutableStateOf(false) }
    var showLibraryPicker by remember { mutableStateOf(false) }
    var customTextSheet by remember { mutableStateOf<PendingCustomTextSheet?>(null) }
    var pendingTextSplit by remember { mutableStateOf<PendingTextSplitRequest?>(null) }
    var showRecipesSheet by remember { mutableStateOf(false) }
    var showSaveRecipeDialog by remember { mutableStateOf(false) }
    var pendingRecipeFile by remember { mutableStateOf<PendingRecipeFileRequest?>(null) }
    var showHistorySheet by remember { mutableStateOf(false) }
    var showAddTargetDialog by remember { mutableStateOf(false) }
    var editingTargetFormat by remember { mutableStateOf<DistillFurnaceTarget?>(null) }

    // Run-level AI adjust & candidate review (never opens unfiled style via DistillVM.openStyle).
    var runAdjustRequest by remember { mutableStateOf<DistillAdjustSheetRequest?>(null) }
    var showRunCandidates by remember { mutableStateOf(false) }
    var focusedRunCandidateId by remember { mutableStateOf<String?>(null) }
    var runCandidateConflict by remember { mutableStateOf<CandidateAdoptConflictState?>(null) }
    var candidateActionBusy by remember { mutableStateOf(false) }

    // Page-level SAF picker for importing plain-text custom material (never registered inside a modal sheet).
    var importedFileTitle by remember { mutableStateOf<String?>(null) }
    var importedFileText by remember { mutableStateOf<String?>(null) }
    val plainTextPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val fileName = FileUtils.getFileNameFromUri(context, uri)
                    val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { stream ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            total += n
                            require(total <= MAX_CUSTOM_TEXT_FILE_BYTES)
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                    fileName to bytes.decodeToString(throwOnInvalidSequence = true)
                }
            }
            result.onSuccess { (fileName, content) ->
                importedFileTitle = fileName
                importedFileText = content
            }.onFailure {
                furnaceVm.emitMessage(context.getString(R.string.distill_file_invalid), isError = true)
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

    val handleBack: () -> Unit = {
        when {
            pendingTextSplit != null -> pendingTextSplit = null
            pendingRecipeFile != null -> pendingRecipeFile = null
            editingTargetFormat != null -> editingTargetFormat = null
            runAdjustRequest != null -> runAdjustRequest = null
            showRunCandidates -> {
                showRunCandidates = false
                runCandidateConflict = null
            }
            showSaveRecipeDialog -> showSaveRecipeDialog = false
            showRecipesSheet -> showRecipesSheet = false
            showLibraryPicker -> showLibraryPicker = false
            customTextSheet != null -> customTextSheet = null
            showHistorySheet -> showHistorySheet = false
            showAddTargetDialog -> showAddTargetDialog = false
            state.tab == DistillFurnaceTab.RUNS && recipe.items.isNotEmpty() ->
                furnaceVm.selectTab(DistillFurnaceTab.INPUT)
            else -> onDismiss()
        }
    }
    BackHandler(onBack = handleBack)

    val allNotices = remember(state.loadNotices, preview.notices) {
        (state.loadNotices + preview.notices).distinct()
    }
    val noticesByItemId = remember(allNotices) { allNotices.groupBy { it.itemId } }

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
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = { showRecipesSheet = true },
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
                                Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options), modifier = Modifier.size(19.dp))
                            }
                            DropdownMenu(
                                expanded = overflowMenuOpen,
                                onDismissRequest = { overflowMenuOpen = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_recipe_save)) },
                                    leadingIcon = { Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(17.dp)) },
                                    enabled = recipe.items.isNotEmpty(),
                                    onClick = {
                                        overflowMenuOpen = false
                                        showSaveRecipeDialog = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_recipe_import)) },
                                    leadingIcon = { Icon(HugeIcons.FileImport, null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        overflowMenuOpen = false
                                        pendingRecipeFile = PendingRecipeFileRequest(recipeId = null)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_furnace_switch_history)) },
                                    leadingIcon = { Icon(HugeIcons.TransactionHistory, null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        overflowMenuOpen = false
                                        furnaceVm.refreshRecentFurnaces()
                                        showHistorySheet = true
                                    },
                                )
                                if (state.furnace != null) {
                                    HorizontalDivider()
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = stringResource(R.string.distill_furnace_discard),
                                                color = colors.error,
                                            )
                                        },
                                        leadingIcon = { Icon(HugeIcons.Delete01, null, tint = colors.error, modifier = Modifier.size(17.dp)) },
                                        enabled = !state.anyRunActive,
                                        onClick = {
                                            overflowMenuOpen = false
                                            furnaceVm.discardCurrentFurnace()
                                        },
                                    )
                                }
                            }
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
                // Two flat tabs: Materials / Results
                FurnaceTabBar(
                    activeTab = state.tab,
                    runsCount = state.furnace?.runs?.size ?: 0,
                    onSelectTab = furnaceVm::selectTab,
                )
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))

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
                            settingsExpanded = settingsExpanded,
                            formatExpanded = formatExpanded,
                            listState = inputListState,
                            onToggleSettingsExpanded = { settingsExpanded = !settingsExpanded },
                            onToggleFormatExpanded = { formatExpanded = !formatExpanded },
                            onRetrySave = furnaceVm::retryPendingSave,
                            onDismissLoadNotices = furnaceVm::dismissLoadNotices,
                            onJumpToLockReselect = { itemId ->
                                furnaceVm.setExpandedItem(itemId)
                            },
                            onWeightModeChange = furnaceVm::setWeightMode,
                            onMethodChange = furnaceVm::setMethod,
                            onToggleExpandItem = { id ->
                                furnaceVm.setExpandedItem(if (state.expandedItemId == id) null else id)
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
                            onResolveTargetConflict = furnaceVm::setTargetLockConflictChoice,
                            onRemoveOutputLock = furnaceVm::removeOutputLock,
                            onRequirementChange = furnaceVm::setRequirement,
                            onTargetEnabledChange = furnaceVm::setTargetEnabled,
                            onEditTargetFormat = { target -> editingTargetFormat = target },
                            onAddTargetClick = { showAddTargetDialog = true },
                            onSelectTemplate = furnaceVm::setTemplate,
                            onOutputFormatChange = furnaceVm::setOutputFormat,
                            onModelChange = furnaceVm::setModel,
                            onOpenProviders = onOpenProviders,
                            onOpenLibraryPicker = { showLibraryPicker = true },
                            onOpenCustomText = { customTextSheet = PendingCustomTextSheet() },
                            onOpenManualSplitForItem = { item ->
                                val raw = item.parts.joinToString("\n\n") { it.text }
                                customTextSheet = PendingCustomTextSheet(
                                    replaceItemId = item.id,
                                    initialTitle = item.title,
                                    initialText = raw,
                                    startInManualSplit = true,
                                )
                            },
                            onOpenAiSplitForItem = { item ->
                                val raw = item.parts.joinToString("\n\n") { it.text }
                                pendingTextSplit = PendingTextSplitRequest(
                                    replaceItemId = item.id,
                                    title = item.title,
                                    text = raw,
                                )
                            },
                            onOpenRecipes = { showRecipesSheet = true },
                            onOpenSaveRecipe = { showSaveRecipeDialog = true },
                            onFocusModelPicker = {
                                settingsExpanded = true
                                scope.launch {
                                    val lastIdx = inputListState.layoutInfo.totalItemsCount - 1
                                    if (lastIdx >= 0) inputListState.animateScrollToItem(lastIdx)
                                }
                            },
                            onStart = {
                                if (state.anyRunActive) {
                                    furnaceVm.selectTab(DistillFurnaceTab.RUNS)
                                } else {
                                    furnaceVm.startBlend()
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    DistillFurnaceTab.RUNS -> {
                        DistillFurnaceRunPanel(
                            runs = state.furnace?.runs.orEmpty(),
                            activeRun = state.activeRun,
                            activeRunStyle = state.activeRunStyle,
                            activeRunCandidates = state.activeRunCandidates,
                            activeRunAdjustmentWorks = state.activeRunAdjustmentWorks,
                            busy = state.busy,
                            listState = runListState,
                            onScrollChanged = furnaceVm::updateRunScroll,
                            onSelectRun = furnaceVm::selectRun,
                            onStopRun = furnaceVm::stopRun,
                            onRetryGroup = furnaceVm::retryRun,
                            onResolveConflict = furnaceVm::resolveRunConflict,
                            onApplyOutput = furnaceVm::applyRunOutput,
                            onSaveManualBlockEdit = furnaceVm::saveManualBlockEdit,
                            onOpenAiAdjust = { detail, scopeMode, blockIds ->
                                runAdjustRequest = DistillAdjustSheetRequest(
                                    style = detail,
                                    scopeMode = scopeMode,
                                    initialTargetBlockIds = blockIds,
                                )
                            },
                            onOpenCandidates = { candId ->
                                focusedRunCandidateId = candId
                                showRunCandidates = true
                            },
                            onStopAdjustment = { wid -> scope.launch { onStopAdjustment(wid) } },
                            onRetryAdjustment = { wid, nonStream -> scope.launch { onRetryAdjustment(wid, nonStream) } },
                            onOpenTrial = { sId -> onOpenTrial(sId, null) },
                            onLockOutputAndRebrew = furnaceVm::lockOutputAndRebrew,
                            onRebrewSame = { rId, locks -> furnaceVm.startBlend(fromRunId = rId, outputLocks = locks) },
                            onLoadRunToEdit = furnaceVm::loadRunToEdit,
                            onFileRun = furnaceVm::fileRun,
                            onOpenFiledStyle = onOpenFiledStyle,
                            onOpenMergeDirectly = onOpenMerge,
                            onDiscardRun = furnaceVm::discardRun,
                            onCopyText = onCopyText,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    // ---- Modal sheets & dialogs hosted at page level ----

    if (showLibraryPicker) {
        FurnaceLibraryPickerSheet(
            styles = styles,
            onAddInputs = { inputs -> furnaceVm.addInputs(inputs, showFloatingNotice = false) },
            onDismiss = { showLibraryPicker = false },
        )
    }

    customTextSheet?.let { req ->
        FurnaceCustomTextSheet(
            targets = recipe.targets,
            initialTitle = req.initialTitle,
            initialText = req.initialText,
            startInManualSplit = req.startInManualSplit,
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
            onConfirmParts = { title, parts ->
                if (req.replaceItemId != null) {
                    furnaceVm.replaceItemWithParts(req.replaceItemId, title, parts)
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
                customTextSheet = null
                pendingTextSplit = PendingTextSplitRequest(
                    replaceItemId = req.replaceItemId,
                    title = title,
                    text = rawText,
                )
            },
            onDismiss = { customTextSheet = null },
        )
    }

    pendingTextSplit?.let { splitReq ->
        val splitTargets = remember(recipe.targets, context) {
            recipe.targets.map { t -> DistillSplitTarget(key = t.key, title = resolveFurnaceTargetLabel(t, context)) }
        }
        TextSplitSheet(
            text = splitReq.text,
            onDone = { parts ->
                pendingTextSplit = null
                if (parts.isNotEmpty()) {
                    if (splitReq.replaceItemId != null) {
                        furnaceVm.replaceItemWithParts(splitReq.replaceItemId, splitReq.title, parts)
                    } else {
                        furnaceVm.addInputs(
                            listOf(
                                DistillFurnaceInput(
                                    kind = DistillFurnaceItemKind.TEXT,
                                    title = splitReq.title,
                                    parts = parts,
                                ),
                            ),
                            showFloatingNotice = false,
                        )
                    }
                }
            },
            onDismiss = { pendingTextSplit = null },
            targets = splitTargets,
            initialModel = recipe.model,
        )
    }

    if (showRecipesSheet) {
        DistillRecipeSheet(
            recipes = state.recipes,
            canSaveCurrent = recipe.items.isNotEmpty(),
            busy = state.busy,
            onRequestSaveCurrent = {
                showRecipesSheet = false
                showSaveRecipeDialog = true
            },
            onLoadRecipe = { id ->
                furnaceVm.loadRecipe(id) { showRecipesSheet = false }
            },
            onRenameRecipe = furnaceVm::renameRecipe,
            onDuplicateRecipe = furnaceVm::duplicateRecipe,
            onDeleteRecipe = furnaceVm::deleteRecipe,
            onOpenRecipeFile = { recipeId ->
                pendingRecipeFile = PendingRecipeFileRequest(recipeId = recipeId)
            },
            onDismiss = { showRecipesSheet = false },
        )
    }

    if (showSaveRecipeDialog) {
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
                    showSaveRecipeDialog = false
                }
            },
            onDismiss = { showSaveRecipeDialog = false },
        )
    }

    pendingRecipeFile?.let { fileReq ->
        RecipeFileSheet(
            recipeId = fileReq.recipeId,
            onImported = { importedId ->
                pendingRecipeFile = null
                furnaceVm.onRecipeImported(importedId)
            },
            onDismiss = { pendingRecipeFile = null },
        )
    }

    if (showHistorySheet) {
        FurnaceHistorySheet(
            currentFurnaceId = state.furnace?.id,
            furnaces = state.recentFurnaces,
            onSelect = { id ->
                showHistorySheet = false
                furnaceVm.switchFurnace(id)
            },
            onDismiss = { showHistorySheet = false },
        )
    }

    if (showAddTargetDialog) {
        AddCustomBlockDialog(
            onConfirm = { title ->
                furnaceVm.addCustomTarget(title)
                showAddTargetDialog = false
            },
            onDismiss = { showAddTargetDialog = false },
        )
    }

    editingTargetFormat?.let { target ->
        TemplateBlockFormatOverrideSheet(
            blockTitle = resolveFurnaceTargetLabel(target, context),
            globalFormat = recipe.outputFormat,
            initialOverride = target.formatOverride,
            readOnly = false,
            onSave = { override -> furnaceVm.setTargetFormatOverride(target.id, override) },
            onDismiss = { editingTargetFormat = null },
        )
    }

    runAdjustRequest?.let { req ->
        DistillAdjustSheet(
            request = req,
            onPreview = onPreviewAdjustment,
            onStart = onStartAdjustment,
            onOpenSource = {},
            onStarted = {
                furnaceVm.emitMessage(context.getString(R.string.distill_adjust_running))
            },
            onError = { err -> furnaceVm.emitMessage(err, isError = true) },
            onDismiss = { runAdjustRequest = null },
        )
    }

    val runStyleForCandidates = state.activeRunStyle
    if (showRunCandidates && runStyleForCandidates != null) {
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
            initialCandidateId = focusedRunCandidateId,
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
                                    showRunCandidates = false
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
                        furnaceVm.emitMessage(e.message ?: saveFailedMsg, isError = true)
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
                            val isSpanMode = st.spanEdits.isNotEmpty() && !st.expandedToWholeBlock && !expand
                            onUpdateCandidateItem(
                                runStyleForCandidates.id,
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
                            furnaceVm.emitMessage(candidateEditSavedMsg)
                        } catch (_: DistillCandidateConflictException) {
                            furnaceVm.emitMessage(candidateRevConflictMsg, isError = true)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (e: Exception) {
                            furnaceVm.emitMessage(e.message ?: saveFailedMsg, isError = true)
                        } finally {
                            candidateActionBusy = false
                        }
                    }
                }
            },
            onContinueAdjustCandidate = { cand ->
                showRunCandidates = false
                runAdjustRequest = DistillAdjustSheetRequest(
                    style = runStyleForCandidates,
                    scopeMode = DistillCandidateScopeMode.FULL,
                    sourceCandidate = cand,
                )
            },
            onTrialCandidate = { candId ->
                showRunCandidates = false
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
                                    context.getString(R.string.distill_duplicated_toast, copy.name.ifBlank { untitledLabel }),
                                )
                            } else {
                                furnaceVm.emitMessage(saveFailedMsg, isError = true)
                            }
                        } finally {
                            candidateActionBusy = false
                        }
                    }
                }
            },
            onReExtractMissing = {},
            onDismissConflict = { runCandidateConflict = null },
            onCopyText = onCopyText,
            onDismiss = {
                runCandidateConflict = null
                showRunCandidates = false
            },
        )
    }
}

@Composable
private fun FurnaceTabBar(
    activeTab: DistillFurnaceTab,
    runsCount: Int,
    onSelectTab: (DistillFurnaceTab) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.sm, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                shape = MaterialTheme.shapes.small,
                color = if (selected) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .weight(1f)
                    .testTag("furnace_tab_${tab.key}"),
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
    onToggleExpandItem: (String) -> Unit,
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
    onResolveTargetConflict: (String, String?, Boolean) -> Unit,
    onRemoveOutputLock: (String) -> Unit,
    onRequirementChange: (String) -> Unit,
    onTargetEnabledChange: (String, Boolean?) -> Unit,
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
    onOpenSaveRecipe: () -> Unit,
    onFocusModelPicker: () -> Unit,
    onStart: () -> Unit,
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
                    modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = 5.dp),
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
            contentPadding = PaddingValues(horizontal = AppSpacing.sm, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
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
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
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
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Inline WeightMode & Method switchers (never drop weights!)
            item("mode_switchers") {
                FurnaceModeSwitcherStrip(
                    weightMode = recipe.weightMode,
                    method = recipe.method,
                    onWeightModeChange = onWeightModeChange,
                    onMethodChange = onMethodChange,
                )
            }

            // Empty state vs Materials list
            if (recipe.items.isEmpty()) {
                item("empty_furnace") {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = colors.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Fire,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(26.dp),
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
                                ) {
                                    Text(stringResource(R.string.distill_furnace_add_from_library), style = MaterialTheme.typography.labelMedium)
                                }
                                OutlinedButton(
                                    onClick = onOpenCustomText,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(stringResource(R.string.distill_furnace_add_custom_text), style = MaterialTheme.typography.labelMedium)
                                }
                                OutlinedButton(
                                    onClick = onOpenRecipes,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(stringResource(R.string.distill_recipe_title), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            } else if (recipe.weightMode == DistillFurnaceWeightMode.PER_BLOCK) {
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
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = targetLabel,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.primary,
                            )
                            Text(
                                text = stringResource(R.string.distill_furnace_items_count, members.size),
                                style = MaterialTheme.typography.labelSmall,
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
                        FurnaceMaterialRow(
                            item = item,
                            targets = recipe.targets,
                            focusedTargetId = target.id,
                            targetBadgeText = targetLabel,
                            isUnassignedHighlight = false,
                            weight = item.blockWeights[target.id] ?: DistillFurnaceEngine.MIN_WEIGHT,
                            percent = share?.percent,
                            role = share?.role,
                            expanded = state.expandedItemId == item.id,
                            notices = noticesByItemId[item.id].orEmpty(),
                            onToggleExpand = { onToggleExpandItem(item.id) },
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
                        )
                    }
                }

                // Unassigned materials section (clearly marked)
                val unassignedItems = recipe.items.filter { item -> item.parts.any { it.targetId == null } }
                if (unassignedItems.isNotEmpty()) {
                    item("unassigned_header") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_furnace_unassigned),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.error,
                                )
                                Text(
                                    text = stringResource(R.string.distill_furnace_items_count, unassignedItems.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.error,
                                )
                            }
                            Text(
                                text = stringResource(R.string.distill_furnace_unassigned_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }

                    items(unassignedItems, key = { "unassigned_${it.id}" }) { item ->
                        val share = preview.unassigned.firstOrNull { it.itemId == item.id }
                        FurnaceMaterialRow(
                            item = item,
                            targets = recipe.targets,
                            focusedTargetId = null,
                            targetBadgeText = stringResource(R.string.distill_furnace_unassigned),
                            isUnassignedHighlight = true,
                            weight = item.blockWeights[""] ?: DistillFurnaceEngine.MIN_WEIGHT,
                            percent = share?.percent,
                            role = share?.role,
                            expanded = state.expandedItemId == item.id,
                            notices = noticesByItemId[item.id].orEmpty(),
                            onToggleExpand = { onToggleExpandItem(item.id) },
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

                    FurnaceMaterialRow(
                        item = item,
                        targets = recipe.targets,
                        focusedTargetId = null,
                        targetBadgeText = targetBadge,
                        isUnassignedHighlight = hasUnassigned,
                        weight = item.overallWeight,
                        percent = share?.percent,
                        role = share?.role,
                        expanded = state.expandedItemId == item.id,
                        notices = noticesByItemId[item.id].orEmpty(),
                        onToggleExpand = { onToggleExpandItem(item.id) },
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

            // Quick add material row when items already exist
            if (recipe.items.isNotEmpty()) {
                item("add_material_row") {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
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
                            Text(stringResource(R.string.distill_furnace_add_from_library), style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = onOpenCustomText,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                            modifier = Modifier.testTag("furnace_add_custom_text"),
                        ) {
                            Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.distill_furnace_add_custom_text), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            // Secondary collapsible settings section (requirement, output targets, template/format, model)
            item("secondary_settings") {
                FurnaceSecondarySettingsCard(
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
                    onEditTargetFormat = onEditTargetFormat,
                    onAddTargetClick = onAddTargetClick,
                    onSelectTemplate = onSelectTemplate,
                    onOutputFormatChange = onOutputFormatChange,
                    onModelChange = onModelChange,
                    onOpenProviders = onOpenProviders,
                )
            }
        }

        // Bottom thumb-reachable Start bar with explicit request count & blocking explanation
        FurnaceInputBottomBar(
            hasItems = recipe.items.isNotEmpty(),
            requestCount = preview.requestCount,
            blockingCode = preview.blockingCode,
            modelErrorCode = effectiveModelErrorCode,
            anyRunActive = state.anyRunActive,
            busy = state.busy,
            onSwitchTogether = { onMethodChange(DistillFurnaceMethod.TOGETHER) },
            onFocusModelPicker = onFocusModelPicker,
            onSaveRecipe = onOpenSaveRecipe,
            onStart = onStart,
        )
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
    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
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
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
        )
        Surface(
            shape = MaterialTheme.shapes.small,
            color = colors.surfaceContainerLow,
            border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
        ) {
            Row(
                modifier = Modifier.padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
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
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (firstSelected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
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
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (!firstSelected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FurnaceSecondarySettingsCard(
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

    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.surfaceContainerLow,
        border = BorderStroke(
            width = if (hasModelError) 0.9.dp else 0.5.dp,
            color = if (hasModelError) colors.error.copy(alpha = 0.65f) else colors.outlineVariant.copy(alpha = 0.6f),
        ),
        modifier = Modifier.fillMaxWidth().testTag("furnace_secondary_settings"),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onToggleExpanded)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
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
                            style = MaterialTheme.typography.labelSmall,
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
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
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

                        // 2. Output targets toggle + per-block format override
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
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
                                TextButton(
                                    onClick = onAddTargetClick,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(26.dp),
                                ) {
                                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(13.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text(stringResource(R.string.distill_furnace_add_target), style = MaterialTheme.typography.labelSmall)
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
                                    val chipLabel = when (target.enabled) {
                                        null -> "$label (${stringResource(R.string.distill_furnace_target_auto)})"
                                        true -> label
                                        false -> label
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        CliChoiceChip(
                                            label = chipLabel,
                                            selected = effectiveOn,
                                            onClick = {
                                                // Cycle: Auto -> opposite explicit -> Auto
                                                val next = when (target.enabled) {
                                                    null -> !effectiveOn
                                                    true -> false
                                                    false -> null
                                                }
                                                onTargetEnabledChange(target.id, next)
                                            },
                                        )
                                        IconButton(
                                            onClick = { onEditTargetFormat(target) },
                                            modifier = Modifier.size(24.dp),
                                        ) {
                                            Icon(
                                                imageVector = HugeIcons.Settings02,
                                                contentDescription = stringResource(R.string.distill_furnace_format_label),
                                                tint = if (target.formatOverride != null) colors.primary else colors.onSurfaceVariant,
                                                modifier = Modifier.size(13.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 3. Target template selector
                        if (templates.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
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

                        // 4. Output format (reuses TemplateFormatEditorSection)
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(onClick = onToggleFormatExpanded)
                                    .padding(vertical = 2.dp),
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
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    imageVector = if (formatExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            if (formatExpanded) {
                                TemplateFormatEditorSection(
                                    format = recipe.outputFormat,
                                    onFormatChange = onOutputFormatChange,
                                )
                            }
                        }

                        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))

                        // 5. Model picker (reuses SourceModelPickerContent)
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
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
}

@Composable
private fun FurnaceInputBottomBar(
    hasItems: Boolean,
    requestCount: Int,
    blockingCode: String?,
    modelErrorCode: String?,
    anyRunActive: Boolean,
    busy: Boolean,
    onSwitchTogether: () -> Unit,
    onFocusModelPicker: () -> Unit,
    onSaveRecipe: () -> Unit,
    onStart: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val canStart = !busy && (anyRunActive || (blockingCode == null && (requestCount == 0 || modelErrorCode == null)))

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .composerSurface()
            .navigationBarsPadding(),
    ) {
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))

        // Honest inline explanation when Start is blocked or missing model
        if (!anyRunActive && (blockingCode != null || (requestCount > 0 && modelErrorCode != null))) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 4.dp),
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
                        style = MaterialTheme.typography.labelSmall,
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
                        modifier = Modifier.height(26.dp),
                    ) {
                        Text(stringResource(R.string.distill_furnace_switch_together), style = MaterialTheme.typography.labelSmall)
                    }
                } else if (blockingCode == null && modelErrorCode != null) {
                    TextButton(
                        onClick = onFocusModelPicker,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(26.dp),
                    ) {
                        Text(stringResource(R.string.distill_furnace_pick_model), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onSaveRecipe,
                enabled = hasItems && !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.testTag("furnace_bottom_save_recipe"),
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
                enabled = canStart,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier
                    .weight(1f)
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

@Composable
private fun FurnaceHistorySheet(
    currentFurnaceId: String?,
    furnaces: List<DistillRecipeSummary>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_furnace_switch_history),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            if (furnaces.isEmpty()) {
                Text(
                    text = stringResource(R.string.distill_furnace_history_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    furnaces.forEach { entry ->
                        val isCurrent = entry.id == currentFurnaceId
                        Surface(
                            onClick = { onSelect(entry.id) },
                            shape = MaterialTheme.shapes.small,
                            color = if (isCurrent) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            else MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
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
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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

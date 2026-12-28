package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.Layout2Column
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.distill.DistillFurnaceInput
import me.rerere.rikkihub.data.distill.DistillFurnaceItemKind
import me.rerere.rikkihub.data.distill.DistillHabitService
import me.rerere.rikkihub.data.distill.DistillLibrarySort
import me.rerere.rikkihub.data.distill.DistillPublicationConflict
import me.rerere.rikkihub.data.distill.DistillPublicationPreview
import me.rerere.rikkihub.data.distill.DistillSessionService
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.setting.SettingSearchField
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.Glyph
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.TitleGlyph
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.seconds

internal typealias RegisterDistillDraftFlusher = (draftId: String, flusher: suspend () -> Unit) -> (() -> Unit)

internal val LocalRegisterDistillDraftFlusher = staticCompositionLocalOf<RegisterDistillDraftFlusher?> { null }

private val DistillForgeEntryGlyph = Glyph(
    id = "drawer/distill",
    label = R.string.forge_shell_title,
    physical = R.drawable.rk_object_furnace,
    line = R.drawable.rk_line_furnace,
)

/**
 * Unified mobile Distill page hosting the Style Library, Reader Sheet, Metadata/Cover Sheet,
 * single-style Workspace (`原文` / `文风`), and G4 independent Merge sheet.
 */
@Composable
internal fun DistillPage(
    initialStyleId: String? = null,
    initialTab: String? = null,
    targetAssistantId: String? = null,
    targetEntryId: String? = null,
    initialJobId: String? = null,
    initialMethod: String? = null,
    initialSessionId: String? = null,
    vm: DistillVM = koinViewModel(),
    furnaceVm: DistillFurnaceVM = koinViewModel(),
) {
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val sessionService: DistillSessionService = koinInject()
    val state by vm.uiState.collectAsStateWithLifecycle()
    val furnaceState by furnaceVm.uiState.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val versions by vm.activeStyleVersions.collectAsStateWithLifecycle()
    val candidates by vm.activeStyleCandidates.collectAsStateWithLifecycle()
    val adjustmentWorks by vm.activeStyleAdjustmentWorks.collectAsStateWithLifecycle()
    val forgeController = rememberForgeShellController(
        service = sessionService,
        flushScope = vm.flushScope,
        context = context,
        onOpenStyle = { styleId -> vm.openStyle(styleId, DistillWorkspaceTab.STYLE, fromForge = true) },
        onShowMessage = vm::showMessage,
        onSelectionChanged = vm::updateForgeSelection,
        onUseForAssistant = { styleId -> vm.openMergeForStyle(styleId) },
        onCreatePlainStyle = vm::createStyle,
    )
    val forgeUiState by forgeController.state.collectAsStateWithLifecycle()
    var forgeGridExpanded by rememberSaveable { mutableStateOf(true) }
    var forgeIsWide by remember { mutableStateOf(false) }

    LaunchedEffect(state.activeJobs) {
        forgeController.mergeExternalMethodStatus(state.activeJobs)
    }

    LaunchedEffect(forgeUiState.restoreGeneration, state.styles, state.activeJobs) {
        if (state.loaded) {
            vm.syncExtractResumableTarget(forgeUiState.restoreGeneration.orEmpty())
        }
    }

    DisposableEffect(state.route is DistillRouteView.Forge, forgeController) {
        if (state.route is DistillRouteView.Forge) {
            val unregister = vm.registerDraftFlusher(FORGE_DRAFT_FLUSHER_KEY) {
                forgeController.flushActiveDraftForLeave()
            }
            onDispose { unregister() }
        } else {
            onDispose { }
        }
    }
    val stylePicker = rememberStyleFilePicker(vm, state.styles)
    val recipeFileHost = rememberRecipeFileHost(
        onMessage = { text, isError -> vm.showMessage(text, isError = isError) },
    )
    val listState = rememberLazyListState()
    val staggeredState = rememberLazyStaggeredGridState()
    val publication by vm.publicationPreview.collectAsStateWithLifecycle()
    val publicationConflicts by vm.publicationConflicts.collectAsStateWithLifecycle()
    var reviewingConflict by remember { mutableStateOf<DistillPublicationConflict?>(null) }
    val activeStyleIdForConflicts = (state.route as? DistillRouteView.Workspace)?.styleId
    LaunchedEffect(activeStyleIdForConflicts) {
        vm.refreshPublicationConflicts(activeStyleIdForConflicts)
    }
    publication?.let { preview ->
        DistillPublicationReviewDialog(
            preview = preview,
            onConfirm = { resolutions -> vm.answerPublication(true, resolutions) },
            onDismiss = { vm.answerPublication(false) },
        )
    }
    reviewingConflict?.let { conflict ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        ModalBottomSheet(
            onDismissRequest = { reviewingConflict = null },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_follow_recovery_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(R.string.distill_follow_recovery_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    conflict.items.forEach { item ->
                        Text("${item.assistantName} · ${item.entryName}", fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.distill_merge_compare_current), style = MaterialTheme.typography.labelSmall)
                        Text(item.currentContent ?: stringResource(R.string.distill_prompt_conflict_removed))
                        if (item.plannedAfter != null) {
                            Text(stringResource(R.string.distill_merge_compare_incoming), style = MaterialTheme.typography.labelSmall)
                            Text(item.plannedAfter)
                        } else {
                            Text(stringResource(R.string.distill_follow_detach))
                        }
                        HorizontalDivider()
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { reviewingConflict = null },
                        modifier = Modifier.heightIn(min = 40.dp),
                    ) {
                        Text(stringResource(R.string.distill_close))
                    }
                    Button(
                        onClick = {
                            vm.dismissPublicationConflict(conflict.operationId, activeStyleIdForConflicts)
                            reviewingConflict = null
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                    ) {
                        Text(stringResource(R.string.distill_follow_recovery_keep))
                    }
                }
            }
        }
    }

    LaunchedEffect(initialStyleId, initialTab, targetAssistantId, targetEntryId, initialJobId, initialMethod, initialSessionId) {
        vm.applyRouteEntry(
            styleId = initialStyleId,
            tab = initialTab,
            targetAssistantId = targetAssistantId,
            targetEntryId = targetEntryId,
            jobId = initialJobId,
            method = initialMethod,
            sessionId = initialSessionId,
        )
    }

    // Registered at page level so modal sheet dismissal never cancels a pending cover pick.
    val coverPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) vm.pickCoverFromUri(uri)
    }

    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                is DistillUiEvent.Message -> {
                    toaster.show(
                        message = event.text,
                        type = if (event.isError) ToastType.Error else ToastType.Info,
                        duration = if (event.onUndo != null) 6.seconds else 3.seconds,
                        action = if (event.undoLabel != null && event.onUndo != null) {
                            ToastAction(event.undoLabel, event.onUndo)
                        } else null,
                    )
                }
                is DistillUiEvent.ScrollLibraryTo -> {
                    val index = vm.uiState.value.filteredStyles.indexOfFirst { it.id == event.styleId }
                    if (index >= 0) {
                        when (vm.uiState.value.layout) {
                            DistillLibraryLayout.SINGLE -> listState.scrollToItem(index, event.offsetPx)
                            DistillLibraryLayout.MASONRY -> staggeredState.scrollToItem(index, event.offsetPx)
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(furnaceVm) {
        furnaceVm.events.collect { event ->
            when (event) {
                is DistillFurnaceEvent.Message -> {
                    toaster.show(
                        message = event.text,
                        type = if (event.isError) ToastType.Error else ToastType.Info,
                        duration = if (event.onAction != null) 6.seconds else 3.seconds,
                        action = if (event.actionLabel != null && event.onAction != null) {
                            ToastAction(event.actionLabel, event.onAction)
                        } else null,
                    )
                }
                is DistillFurnaceEvent.OpenMerge -> {
                    vm.openMergeForStyle(event.styleId)
                }
                is DistillFurnaceEvent.OpenFiledStyle -> {
                    furnaceVm.closeFurnace()
                    vm.openStyle(event.styleId, DistillWorkspaceTab.STYLE)
                }
            }
        }
    }

    val pickingTarget by vm.pickingForAssistant.collectAsStateWithLifecycle()
    val targetAssistantName = remember(pickingTarget?.assistantId, settings.assistants) {
        val id = pickingTarget?.assistantId ?: return@remember null
        settings.assistants.firstOrNull { it.id.toString().equals(id, ignoreCase = true) }?.name
    }?.let { raw ->
        val id = pickingTarget?.assistantId
        val matched = settings.assistants.firstOrNull { it.id.toString().equals(id, ignoreCase = true) }
        raw.ifBlank { matched?.let { stringResource(assistantNameFallback(it.id)) } ?: "" }.takeIf { it.isNotBlank() }
    }
    LaunchedEffect(pickingTarget?.assistantId, settings.assistants) {
        val id = pickingTarget?.assistantId ?: return@LaunchedEffect
        if (settings.assistants.isNotEmpty() && settings.assistants.none { it.id.toString().equals(id, ignoreCase = true) }) {
            vm.clearPickingAssistant()
        }
    }

    val captureCurrentAnchor: () -> DistillScrollAnchor? = {
        when (state.layout) {
            DistillLibraryLayout.SINGLE -> captureSingleAnchor(listState, state.filteredStyles)
            DistillLibraryLayout.MASONRY -> captureMasonryAnchor(staggeredState, state.filteredStyles)
        } ?: state.scrollAnchor
    }

    var trialRequest by rememberSaveable(stateSaver = DistillTrialLaunchRequestSaver) {
        mutableStateOf<DistillTrialLaunchRequest?>(null)
    }
    val embeddedFurnaceHost = rememberFurnaceUiHostState()

    val navigateBack: () -> Unit = {
        when {
            trialRequest != null -> trialRequest = null
            state.mergeRequest != null -> vm.dismissMerge()
            furnaceState.isOpen -> furnaceVm.closeFurnace()
            state.route is DistillRouteView.Forge && embeddedFurnaceHost.dismissOverlay() -> Unit
            state.route is DistillRouteView.Forge && forgeController.dismissTopOverlay() -> Unit
            state.createConflict != null -> vm.dismissCreateConflict()
            state.metadataDraft != null -> vm.dismissMetadataDraft()
            state.readerStyleId != null -> vm.closeReader()
            state.route is DistillRouteView.Workspace && state.returnToForgeFromWorkspace -> vm.openForge()
            state.route is DistillRouteView.Workspace && state.styles.isNotEmpty() -> vm.openLibrary()
            state.route is DistillRouteView.Workspace -> vm.leaveWorkspace { navController.popBackStack() }
            state.route is DistillRouteView.Library && state.multiSelectActive -> vm.setMultiSelectActive(false)
            state.route is DistillRouteView.Library && state.searchOpen -> {
                vm.setSearchQuery("")
                vm.setSearchOpen(false)
            }
            state.route is DistillRouteView.Library && state.returnToForgeFromLibrary -> vm.openForge()
            state.route is DistillRouteView.Forge -> {
                forgeController.flushBeforeLeave {
                    val returnPoint = vm.consumeForgeReturn()
                    if (returnPoint != null) {
                        vm.returnFromForge(returnPoint)
                    } else {
                        navController.popBackStack()
                    }
                }
            }
            else -> navController.popBackStack()
        }
    }

    val hasForgeOverlay = state.route is DistillRouteView.Forge &&
        (forgeController.hasOpenOverlay() || embeddedFurnaceHost.hasActiveOverlay)
    val interceptBack = trialRequest != null ||
        state.mergeRequest != null ||
        furnaceState.isOpen ||
        hasForgeOverlay ||
        state.createConflict != null ||
        state.metadataDraft != null ||
        state.readerStyleId != null ||
        state.route is DistillRouteView.Workspace ||
        (state.route is DistillRouteView.Library && (state.multiSelectActive || state.searchOpen || state.returnToForgeFromLibrary)) ||
        (state.route is DistillRouteView.Forge && (state.hasForgeReturn || forgeUiState.buffers.values.any { it.dirty || it.saving }))
    BackHandler(enabled = interceptBack, onBack = navigateBack)

    var overflowMenuExpanded by remember { mutableStateOf(false) }

    CompositionLocalProvider(
        LocalRegisterDistillDraftFlusher provides vm::registerDraftFlusher,
        LocalRecipeFileHost provides recipeFileHost,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                topBar = {
                    when (val route = state.route) {
                        is DistillRouteView.Forge -> {
                            ForgeShellTopBar(
                                controller = forgeController,
                                styleCount = state.styles.size,
                                furnaceItemCount = furnaceState.itemCount,
                                onOpenLibrary = { vm.openLibrary(fromForge = true) },
                                onOpenFreeBlend = { furnaceVm.openFurnace() },
                                onOpenSettings = {
                                    forgeController.flushBeforeLeave { navController.navigate(Screen.SettingDistill) }
                                },
                                onBack = navigateBack,
                                onNewExtractDraft = {
                                    vm.resetExtractDraft(forgeUiState.restoreGeneration.orEmpty())
                                },
                            )
                        }
                        DistillRouteView.Loading, DistillRouteView.Library -> {
                            AppTopBar(
                                navigationIcon = { BackButton(onClick = navigateBack) },
                                title = {
                                    if (state.searchOpen) {
                                        SettingSearchField(
                                            query = state.searchQuery,
                                            onChange = vm::setSearchQuery,
                                            hint = stringResource(R.string.distill_search_hint),
                                        )
                                    } else {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.distill_library_title),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (state.styles.isNotEmpty()) {
                                                Text(
                                                    text = state.styles.size.toString(),
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = LocalContentColor.current.copy(alpha = 0.72f),
                                                )
                                            }
                                        }
                                    }
                                },
                                actions = {
                                    val topBarActionInk = if (LocalDesign.current.id == "classic") {
                                        LocalContentColor.current
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    }
                                    if (!state.searchOpen) {
                                        TextButton(
                                            onClick = { vm.openForge() },
                                            colors = ButtonDefaults.textButtonColors(contentColor = topBarActionInk),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            modifier = Modifier.testTag("distill_library_open_forge"),
                                        ) {
                                            GlyphIcon(
                                                icon = DistillForgeEntryGlyph,
                                                contentDescription = null,
                                                size = 18.dp,
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                text = stringResource(R.string.forge_shell_open_forge),
                                                style = MaterialTheme.typography.labelMedium,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = {
                                            when {
                                                !state.searchOpen -> vm.setSearchOpen(true)
                                                state.searchQuery.isNotEmpty() -> vm.setSearchQuery("")
                                                else -> vm.setSearchOpen(false)
                                            }
                                        },
                                        modifier = Modifier.testTag("distill_search_toggle"),
                                    ) {
                                        if (state.searchOpen) {
                                            Icon(HugeIcons.Cancel01, stringResource(R.string.setting_page_search_clear))
                                        } else {
                                            TitleGlyph(Glyphs.Find, stringResource(R.string.distill_search_hint))
                                        }
                                    }

                                    Box {
                                        IconButton(
                                            onClick = { overflowMenuExpanded = true },
                                            modifier = Modifier.testTag("distill_library_more"),
                                        ) {
                                            Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options), modifier = Modifier.size(19.dp))
                                        }
                                        DropdownMenu(
                                            expanded = overflowMenuExpanded,
                                            onDismissRequest = { overflowMenuExpanded = false },
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.distill_new_blank)) },
                                                leadingIcon = { Icon(HugeIcons.Add01, null, modifier = Modifier.size(17.dp)) },
                                                onClick = {
                                                    overflowMenuExpanded = false
                                                    vm.openNewDraft(DistillWorkspaceTab.STYLE)
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.distill_file_import)) },
                                                onClick = {
                                                    overflowMenuExpanded = false
                                                    stylePicker.launch(arrayOf("*/*"))
                                                },
                                            )
                                            HorizontalDivider()
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.distill_sort_recent)) },
                                                trailingIcon = {
                                                    if (state.sort == DistillLibrarySort.RECENTLY_UPDATED) {
                                                        Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp))
                                                    }
                                                },
                                                onClick = {
                                                    overflowMenuExpanded = false
                                                    vm.setSort(DistillLibrarySort.RECENTLY_UPDATED)
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.distill_sort_manual)) },
                                                trailingIcon = {
                                                    if (state.sort == DistillLibrarySort.MANUAL_ORDER) {
                                                        Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp))
                                                    }
                                                },
                                                onClick = {
                                                    overflowMenuExpanded = false
                                                    vm.setSort(DistillLibrarySort.MANUAL_ORDER)
                                                },
                                            )
                                            val isMasonry = state.layout == DistillLibraryLayout.MASONRY
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        stringResource(
                                                            if (isMasonry) R.string.distill_layout_single else R.string.distill_layout_masonry,
                                                        ),
                                                    )
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        if (isMasonry) HugeIcons.LeftToRightListBullet else HugeIcons.Layout2Column,
                                                        null,
                                                        modifier = Modifier.size(17.dp),
                                                    )
                                                },
                                                modifier = Modifier.testTag("distill_layout_toggle"),
                                                onClick = {
                                                    overflowMenuExpanded = false
                                                    vm.toggleLayout(captureCurrentAnchor())
                                                },
                                            )
                                            HorizontalDivider()
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.distill_settings_title)) },
                                                leadingIcon = { Icon(HugeIcons.Settings02, null, modifier = Modifier.size(17.dp)) },
                                                onClick = {
                                                    overflowMenuExpanded = false
                                                    navController.navigate(Screen.SettingDistill)
                                                },
                                            )
                                        }
                                    }
                                },
                            )
                        }
                        is DistillRouteView.Workspace -> {
                            val activeDetail = state.activeStyleDetail?.takeIf {
                                route.styleId != null && it.id == route.styleId
                            }
                            val activeSummary = state.activeStyleSummary
                            val title = activeDetail?.name?.takeIf { it.isNotBlank() }
                                ?: activeSummary?.name?.takeIf { it.isNotBlank() }
                                ?: stringResource(
                                    if (route.styleId == null) R.string.distill_new else R.string.distill_untitled,
                                )
                            AppTopBar(
                                navigationIcon = { BackButton(onClick = navigateBack) },
                                title = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        modifier = Modifier
                                            .clip(MaterialTheme.shapes.small)
                                            .clickable(enabled = route.styleId != null) {
                                                route.styleId?.let(vm::openMetadataById)
                                            }
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = title,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                },
                                actions = {
                                    // Visible on first-entry empty library (route.styleId == null) and whenever items exist.
                                    if (route.styleId == null || furnaceState.itemCount > 0) {
                                        val furnaceLabel = if (furnaceState.itemCount > 0) {
                                            stringResource(R.string.forge_shell_free_blend_count, furnaceState.itemCount)
                                        } else {
                                            stringResource(R.string.forge_shell_free_blend)
                                        }
                                        val workspaceActionInk = if (LocalDesign.current.id == "classic") {
                                            LocalContentColor.current
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        }
                                        TextButton(
                                            onClick = { furnaceVm.openFurnace() },
                                            colors = ButtonDefaults.textButtonColors(contentColor = workspaceActionInk),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            modifier = Modifier.testTag("distill_workspace_furnace"),
                                        ) {
                                            Icon(HugeIcons.Fire, null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                text = furnaceLabel,
                                                style = MaterialTheme.typography.labelMedium,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = { navController.navigate(Screen.SettingDistill) },
                                        modifier = Modifier.testTag("distill_workspace_settings"),
                                    ) {
                                        Icon(
                                            HugeIcons.Settings02,
                                            stringResource(R.string.distill_settings_title),
                                            modifier = Modifier.size(19.dp),
                                        )
                                    }
                                },
                            )
                        }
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
                    if (!state.loaded || state.route is DistillRouteView.Loading) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        }
                    } else when (val route = state.route) {
                        DistillRouteView.Loading -> Unit
                        is DistillRouteView.Forge -> {
                            val activeForgeSegment = forgeUiState.activeBuffer.record?.segment
                                ?.ifBlank { defaultSegmentForMethod(forgeUiState.method) }
                                ?: defaultSegmentForMethod(forgeUiState.method)
                            val showEmbeddedExtract = forgeUiState.method == "extract" && activeForgeSegment == "source"
                            val showEmbeddedBlendRatio = forgeUiState.method == "blend" && activeForgeSegment == "ratio"

                            val extractEmbeddedPage: ForgeEmbeddedPage? = if (showEmbeddedExtract) {
                                val extractSourceServices = remember(vm) {
                                    SourcePaneServices(
                                        builtIns = vm.builtInTemplates,
                                        jobService = vm.jobService,
                                        materialService = vm.materialService,
                                        flushScope = vm.flushScope,
                                    )
                                }
                                val extractSourceCallbacks = remember(vm, navController, forgeController) {
                                    SourcePaneCallbacks(
                                        onCreateStyle = vm::createStyle,
                                        onUpdateStyle = vm::updateStyle,
                                        onSaveTemplate = vm::saveTemplate,
                                        onDeleteTemplate = vm::deleteTemplate,
                                        onRestoreDeletedTemplate = vm::restoreDeletedTemplate,
                                        onSetDefaultTemplate = vm::setDefaultTemplate,
                                        onCopyText = vm::copyPlainText,
                                        onShowMessage = vm::showMessage,
                                        onOpenSettings = {
                                            forgeController.flushBeforeLeave { navController.navigate(Screen.SettingDistill) }
                                        },
                                        onOpenProviders = {
                                            forgeController.flushBeforeLeave { navController.navigate(Screen.SettingProvider) }
                                        },
                                        onSwitchToStyle = {
                                            val targetId = state.extractStyleId
                                            if (targetId != null) {
                                                vm.openStyle(targetId, DistillWorkspaceTab.STYLE, fromForge = true)
                                            } else {
                                                vm.openNewDraft(DistillWorkspaceTab.STYLE, fromForge = true)
                                            }
                                        },
                                        onOpenStyle = { targetId, targetTab, targetJobId ->
                                            vm.openStyle(targetId, targetTab, jobId = targetJobId, fromForge = true)
                                        },
                                        onDraftCreated = vm::onDraftCreated,
                                        onLoadDraftRecovery = { id ->
                                            vm.loadDraftRecovery(id, DISTILL_MOBILE_SOURCE_CLIENT_KEY)
                                        },
                                        onSaveDraftRecovery = { id, baseRev, opId, payload ->
                                            vm.saveDraftRecovery(id, baseRev, opId, payload, DISTILL_MOBILE_SOURCE_CLIENT_KEY)
                                        },
                                        onClearDraftRecovery = { id ->
                                            vm.clearDraftRecovery(id, DISTILL_MOBILE_SOURCE_CLIENT_KEY)
                                        },
                                    )
                                }
                                val extractState = rememberSourcePaneState(
                                    input = SourcePaneInput(
                                        state = state.copy(draftId = state.extractDraftId),
                                        settings = settings,
                                        styleId = state.extractStyleId,
                                        styleDetail = state.extractStyleDetail,
                                        focusBlockIds = emptySet(),
                                        initialJobId = state.extractJobId,
                                    ),
                                    services = extractSourceServices,
                                    callbacks = extractSourceCallbacks,
                                )
                                ForgeEmbeddedPage(
                                    content = {
                                        SourcePaneContent(
                                            state = extractState,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    },
                                    bottomBar = {
                                        SourcePaneBottomBar(state = extractState)
                                    },
                                )
                            } else null

                            val blendRatioEmbeddedPage: ForgeEmbeddedPage? = if (showEmbeddedBlendRatio) {
                                ForgeEmbeddedPage(
                                    content = {
                                        FurnaceContent(
                                            furnaceVm = furnaceVm,
                                            styles = state.styles,
                                            templates = state.templates,
                                            settings = settings,
                                            configDefaultModel = state.config.defaultModel,
                                            onOpenProviders = {
                                                forgeController.flushBeforeLeave { navController.navigate(Screen.SettingProvider) }
                                            },
                                            onOpenTrial = { styleId, candidateId ->
                                                trialRequest = DistillTrialLaunchRequest(
                                                    styleId = styleId,
                                                    initialSection = DistillTrialSection.TRIALS,
                                                    candidateId = candidateId,
                                                )
                                            },
                                            onPreviewAdjustment = vm::previewAdjustment,
                                            onStartAdjustment = vm::startAdjustment,
                                            onStopAdjustment = vm::stopAdjustment,
                                            onRetryAdjustment = vm::retryAdjustment,
                                            onAdoptCandidate = vm::adoptCandidate,
                                            onUpdateCandidateItem = vm::updateCandidateItem,
                                            onDiscardCandidate = vm::discardCandidate,
                                            onRestoreVersion = vm::restoreVersion,
                                            onCreateStyleCopy = vm::createStyle,
                                            onCopyText = vm::copyPlainText,
                                            hostState = embeddedFurnaceHost,
                                            embedded = true,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    },
                                    bottomBar = {
                                        FurnaceBottomBar(
                                            furnaceVm = furnaceVm,
                                            settings = settings,
                                            configDefaultModel = state.config.defaultModel,
                                            onOpenTrial = { styleId, candidateId ->
                                                trialRequest = DistillTrialLaunchRequest(
                                                    styleId = styleId,
                                                    initialSection = DistillTrialSection.TRIALS,
                                                    candidateId = candidateId,
                                                )
                                            },
                                            onOpenMerge = { styleId -> vm.openMergeForStyle(styleId) },
                                            onOpenFiledStyle = { styleId ->
                                                vm.openStyle(styleId, DistillWorkspaceTab.STYLE, fromForge = true)
                                            },
                                            hostState = embeddedFurnaceHost,
                                            applyNavigationBarsPadding = false,
                                        )
                                    },
                                )
                            } else null

                            ForgeShellBody(
                                controller = forgeController,
                                route = route,
                                styles = state.styles,
                                settings = settings,
                                configDefaultModel = state.config.defaultModel,
                                furnaceItemCount = furnaceState.itemCount,
                                pendingIncoming = state.pendingForgeMaterial,
                                gridExpanded = forgeGridExpanded,
                                onGridExpandedChange = { forgeGridExpanded = it },
                                onWideLayoutChanged = { forgeIsWide = it },
                                onConsumeIncoming = vm::consumePendingForgeMaterial,
                                onCopyText = vm::copyPlainText,
                                onExtract = { forgeController.setSegment("source") },
                                onFreeBlend = { forgeController.setSegment("ratio") },
                                onTrial = { styleId ->
                                    trialRequest = DistillTrialLaunchRequest(
                                        styleId = styleId,
                                        initialSection = DistillTrialSection.TRIALS,
                                    )
                                },
                                onOpenLibrary = { vm.openLibrary(fromForge = true) },
                                onOpenProviders = {
                                    forgeController.flushBeforeLeave { navController.navigate(Screen.SettingProvider) }
                                },
                                extractEmbeddedPage = extractEmbeddedPage,
                                blendRatioEmbeddedPage = blendRatioEmbeddedPage,
                                onOpenSettings = {
                                    forgeController.flushBeforeLeave { navController.navigate(Screen.SettingDistill) }
                                },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        DistillRouteView.Library -> {
                            LibrarySection(
                                state = state,
                                targetAssistantName = targetAssistantName,
                                pickingForAssistantId = pickingTarget?.assistantId.takeIf { targetAssistantName != null },
                                pickingForEntryId = pickingTarget?.entryId.takeIf { targetAssistantName != null },
                                flushScope = vm.flushScope,
                                resolveCoverFile = vm::resolveCoverFile,
                                listState = listState,
                                staggeredState = staggeredState,
                                onSelectTag = vm::setSelectedTag,
                                onToggleFavoriteOnly = vm::setFavoriteOnly,
                                onSelectBrowseView = vm::setBrowseView,
                                onResetFilters = vm::resetFilters,
                                onOpenStyle = { id -> vm.openStyle(id, DistillWorkspaceTab.STYLE) },
                                onNewDistill = { vm.openNewDraft(DistillWorkspaceTab.SOURCE) },
                                onNewBlankStyle = { vm.openNewDraft(DistillWorkspaceTab.STYLE) },
                                onToggleExpand = vm::toggleCardExpanded,
                                onOpenReader = vm::openReader,
                                onOpenMetadata = vm::openMetadata,
                                onToggleFavorite = { style -> vm.toggleFavorite(style.id) },
                                onExport = { style -> vm.fileSession.export(style) },
                                onDuplicate = { style -> vm.duplicateStyle(style.id) },
                                onCopyCardText = { style -> vm.copyStyleText(style, state.browseView) },
                                onMergeStyle = { style -> vm.openMergeForStyle(style.id) },
                                onPickingApplied = { result ->
                                    vm.onMergeApplied(result)
                                    navController.popBackStack()
                                },
                                onSendToForge = { styleId ->
                                    val summary = state.styles.firstOrNull { it.id == styleId }
                                    if (summary != null) {
                                        vm.openForge(
                                            method = null,
                                            incoming = ForgeIncomingMaterial(
                                                source = ForgeSource(
                                                    styleId = summary.id,
                                                    revision = summary.revision,
                                                    versionId = null,
                                                    candidateId = null,
                                                    blockIds = null,
                                                    kind = "style",
                                                    name = summary.name,
                                                ),
                                                label = summary.name,
                                                suggestedMethod = null,
                                            ),
                                        )
                                    } else {
                                        vm.openForge()
                                    }
                                },
                                onOpenTrial = { style ->
                                    trialRequest = DistillTrialLaunchRequest(
                                        styleId = style.id,
                                        initialSection = DistillTrialSection.TRIALS,
                                    )
                                },
                                onOpenSamples = { style ->
                                    trialRequest = DistillTrialLaunchRequest(
                                        styleId = style.id,
                                        initialSection = DistillTrialSection.SAMPLES,
                                    )
                                },
                                onDeleteStyle = { style -> vm.deleteStyle(style.id) },
                                onMoveStyle = vm::moveStyle,
                                onOpenJob = vm::openJob,
                                onClearTargetAssistant = vm::clearTargetAssistant,
                                onToggleMultiSelect = vm::setMultiSelectActive,
                                onToggleWholeStyleSelected = vm::toggleWholeStyleSelected,
                                onToggleSingleBlockSelected = vm::toggleSingleBlockSelected,
                                onSetStyleSelectedBlocks = vm::setStyleSelectedBlocks,
                                onRemoveSelectedItem = vm::removeSelectedBlock,
                                onClearSelectedItems = vm::clearSelectedBlocks,
                                onSaveSelectedCombo = vm::saveSelectedBlocksAsStyle,
                                onMergeSelectedBlocks = vm::openMergeForSelectedBlocks,
                                onScrollAnchorChanged = vm::onScrollAnchorChanged,
                                furnaceItemCount = furnaceState.itemCount,
                                onOpenFurnace = { furnaceVm.openFurnace() },
                                onAddStyleToFurnace = { style, view ->
                                    val matched = style.matchingBlock(view)?.takeIf { it.hasContent }
                                    val input = if (view != DistillBrowseView.Summary && matched != null) {
                                        DistillFurnaceInput(
                                            kind = DistillFurnaceItemKind.BLOCK,
                                            styleId = style.id,
                                            blockId = matched.id,
                                        )
                                    } else {
                                        DistillFurnaceInput(
                                            kind = DistillFurnaceItemKind.STYLE,
                                            styleId = style.id,
                                        )
                                    }
                                    furnaceVm.addInputs(listOf(input), showFloatingNotice = true)
                                },
                                onAddWholeStyleToFurnace = { style ->
                                    furnaceVm.addInputs(
                                        listOf(
                                            DistillFurnaceInput(
                                                kind = DistillFurnaceItemKind.STYLE,
                                                styleId = style.id,
                                            ),
                                        ),
                                        showFloatingNotice = true,
                                    )
                                },
                                onAddSelectedToFurnace = {
                                    val inputs = buildFurnaceInputsFromSelectedBlocks(
                                        selectedBlocks = state.selectedBlocks,
                                        styles = state.styles,
                                    )
                                    if (inputs.isNotEmpty()) {
                                        furnaceVm.addInputs(
                                            inputs = inputs,
                                            showFloatingNotice = true,
                                            onAdded = vm::clearMultiSelectAfterFurnaceAdd,
                                        )
                                    }
                                },
                            )
                        }
                        is DistillRouteView.Workspace -> {
                            val activeDetail = state.activeStyleDetail?.takeIf {
                                route.styleId != null && it.id == route.styleId
                            }
                            Column(modifier = Modifier.fillMaxSize()) {
                                WorkspaceTabBar(
                                    activeTab = route.tab,
                                    onSelectTab = { vm.switchWorkspaceTab(it) },
                                )
                                val firstConflict = publicationConflicts.firstOrNull {
                                    route.styleId == null || it.styleId == route.styleId
                                }
                                if (firstConflict != null) {
                                    Surface(
                                        onClick = { reviewingConflict = firstConflict },
                                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = AppSpacing.md, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.distill_follow_recovery_title),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onErrorContainer,
                                                modifier = Modifier.weight(1f),
                                            )
                                            TextButton(onClick = { reviewingConflict = firstConflict }) {
                                                Text(stringResource(R.string.distill_prompt_conflict_review))
                                            }
                                        }
                                    }
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                when (route.tab) {
                                    DistillWorkspaceTab.SOURCE -> {
                                        val sourceServices = remember(vm) {
                                            SourcePaneServices(
                                                builtIns = vm.builtInTemplates,
                                                jobService = vm.jobService,
                                                materialService = vm.materialService,
                                                flushScope = vm.flushScope,
                                            )
                                        }
                                        val sourceCallbacks = remember(vm, navController) {
                                            SourcePaneCallbacks(
                                                onCreateStyle = vm::createStyle,
                                                onUpdateStyle = vm::updateStyle,
                                                onSaveTemplate = vm::saveTemplate,
                                                onDeleteTemplate = vm::deleteTemplate,
                                                onRestoreDeletedTemplate = vm::restoreDeletedTemplate,
                                                onSetDefaultTemplate = vm::setDefaultTemplate,
                                                onCopyText = vm::copyPlainText,
                                                onShowMessage = vm::showMessage,
                                                onOpenSettings = { navController.navigate(Screen.SettingDistill) },
                                                onOpenProviders = { navController.navigate(Screen.SettingProvider) },
                                                onSwitchToStyle = { vm.switchWorkspaceTab(DistillWorkspaceTab.STYLE) },
                                                onOpenStyle = { targetId, targetTab, targetJobId ->
                                                    vm.openStyle(targetId, targetTab, jobId = targetJobId)
                                                },
                                                onDraftCreated = vm::onDraftCreated,
                                                onLoadDraftRecovery = { id ->
                                                    vm.loadDraftRecovery(id, DISTILL_MOBILE_SOURCE_CLIENT_KEY)
                                                },
                                                onSaveDraftRecovery = { id, baseRev, opId, payload ->
                                                    vm.saveDraftRecovery(id, baseRev, opId, payload, DISTILL_MOBILE_SOURCE_CLIENT_KEY)
                                                },
                                                onClearDraftRecovery = { id ->
                                                    vm.clearDraftRecovery(id, DISTILL_MOBILE_SOURCE_CLIENT_KEY)
                                                },
                                            )
                                        }
                                        SourcePaneContent(
                                            input = SourcePaneInput(
                                                state = state,
                                                settings = settings,
                                                styleId = route.styleId,
                                                styleDetail = activeDetail,
                                                focusBlockIds = route.focusBlockIds,
                                                initialJobId = route.jobId,
                                            ),
                                            services = sourceServices,
                                            callbacks = sourceCallbacks,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                    DistillWorkspaceTab.STYLE -> {
                                        val styleVersions = remember(versions, route.styleId) {
                                            val id = route.styleId
                                            if (id == null) emptyList() else versions.filter { it.styleId == id }
                                        }
                                        val styleCandidates = remember(candidates, route.styleId) {
                                            val id = route.styleId
                                            if (id == null) emptyList() else candidates.filter { it.styleId == id }
                                        }
                                        DistillEditorSection(
                                            styleId = route.styleId,
                                            styleDetail = activeDetail,
                                            uiState = state,
                                            versions = styleVersions,
                                            candidates = styleCandidates,
                                            adjustmentWorks = adjustmentWorks,
                                            flushScope = vm.flushScope,
                                            onCreateStyle = vm::createStyle,
                                            onUpdateStyle = vm::updateStyle,
                                            onLoadDraftRecovery = { id -> vm.loadDraftRecovery(id) },
                                            onSaveDraftRecovery = { id, baseRev, opId, payload ->
                                                vm.saveDraftRecovery(id, baseRev, opId, payload)
                                            },
                                            onClearDraftRecovery = { id -> vm.clearDraftRecovery(id) },
                                            onLoadVersionDetail = vm::loadVersionDetail,
                                            onSaveNamedVersion = vm::saveNamedVersion,
                                            onFinalizeStyle = vm::finalizeStyle,
                                            onUndoFinalize = vm::undoFinalizeStyle,
                                            onUnfinalizeStyle = vm::unfinalizeStyle,
                                            onRestoreVersion = vm::restoreVersion,
                                            onDuplicateFromVersion = vm::duplicateFromVersion,
                                            onAdoptCandidate = vm::adoptCandidate,
                                            onUpdateCandidateItem = vm::updateCandidateItem,
                                            onPreviewAdjustment = vm::previewAdjustment,
                                            onStartAdjustment = vm::startAdjustment,
                                            onStopAdjustment = vm::stopAdjustment,
                                            onRetryAdjustment = vm::retryAdjustment,
                                            onDiscardCandidate = vm::discardCandidate,
                                            onCopyPlainText = vm::copyPlainText,
                                            onNotify = vm::showMessage,
                                            onOpenSource = { focusIds ->
                                                vm.switchWorkspaceTab(DistillWorkspaceTab.SOURCE, focusIds)
                                            },
                                            onOpenMerge = vm::openMerge,
                                            onOpenTrial = { sId, candId, verId, sec ->
                                                trialRequest = DistillTrialLaunchRequest(
                                                    styleId = sId,
                                                    initialSection = sec,
                                                    candidateId = candId,
                                                    versionId = verId,
                                                )
                                            },
                                            onOpenInfo = { route.styleId?.let(vm::openMetadataById) },
                                            onExportStyle = state.activeStyleSummary?.let { summary -> { vm.fileSession.export(summary) } },
                                            onDraftCreated = vm::onDraftCreated,
                                            onAddToFurnace = { inputs ->
                                                furnaceVm.addInputs(inputs, showFloatingNotice = true)
                                            },
                                            onOpenInForge = { incoming ->
                                                vm.openForge(
                                                    method = incoming.suggestedMethod,
                                                    incoming = incoming,
                                                )
                                            },
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Half/full-screen reader sheet overlay (keeps ReadingSurface + selection priority + anchor restore).
            val readerId = state.readerStyleId
            if (readerId != null && state.route is DistillRouteView.Library) {
                LibraryReaderSheet(
                    items = state.filteredStyles,
                    activeStyleId = readerId,
                    browseView = state.browseView,
                    expanded = state.readerExpanded,
                    fullStyle = state.readerFullStyle,
                    loadFullBlocks = vm::loadFullBlocks,
                    onActiveStyleChange = vm::setReaderActiveStyle,
                    onExpandedChange = vm::setReaderExpanded,
                    onFullStyleChange = vm::setReaderFullStyle,
                    onCopyText = vm::copyPlainText,
                    onEditStyle = { id ->
                        vm.closeReader()
                        vm.openStyle(id, DistillWorkspaceTab.STYLE)
                    },
                    onReadSamples = { id ->
                        trialRequest = DistillTrialLaunchRequest(id, DistillTrialSection.SAMPLES)
                    },
                    onMergeStyle = { id ->
                        vm.openMergeForStyle(id)
                    },
                    pickingForAssistantName = targetAssistantName,
                    onAddSelectionToFurnace = { inputs ->
                        furnaceVm.addInputs(inputs, showFloatingNotice = true)
                    },
                    onDismiss = vm::closeReader,
                )
            }

            // Metadata & vertical cover editor modal sheet.
            state.metadataDraft?.let { draft ->
                LibraryMetadataSheet(
                    draft = draft,
                    resolveCoverFile = vm::resolveCoverFile,
                    onDraftChange = vm::updateMetadataDraft,
                    onPickCover = {
                        coverPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onRemoveCover = vm::removeDraftCover,
                    onSave = { vm.saveMetadataDraft() },
                    onKeepMineConflict = vm::resolveMetadataConflictKeepMine,
                    onKeepLatestConflict = vm::resolveMetadataConflictKeepLatest,
                    onDismiss = vm::dismissMetadataDraft,
                )
            }

            // Concurrent first-time draft creation conflict resolution sheet.
            state.createConflict?.takeIf { it.draftId == state.draftId }?.let { conflict ->
                DistillCreateConflictSheet(
                    conflict = conflict,
                    onKeepMine = vm::resolveCreateConflictKeepMine,
                    onKeepLatest = vm::resolveCreateConflictKeepLatest,
                    onSaveAsCopy = vm::resolveCreateConflictSaveAsCopy,
                    onCopyText = vm::copyPlainText,
                    onDismiss = vm::dismissCreateConflict,
                )
            }

            // Phase 4 full-screen Furnace & Recipes overlay (beneath Merge and Trial so both return here).
            if (furnaceState.isOpen) {
                DistillFurnaceSheet(
                    furnaceVm = furnaceVm,
                    styles = state.styles,
                    templates = state.templates,
                    settings = settings,
                    configDefaultModel = state.config.defaultModel,
                    onOpenProviders = { navController.navigate(Screen.SettingProvider) },
                    onOpenTrial = { styleId, candidateId ->
                        trialRequest = DistillTrialLaunchRequest(
                            styleId = styleId,
                            initialSection = DistillTrialSection.TRIALS,
                            candidateId = candidateId,
                        )
                    },
                    onOpenMerge = { styleId -> vm.openMergeForStyle(styleId) },
                    onOpenFiledStyle = { styleId ->
                        furnaceVm.closeFurnace()
                        vm.openStyle(styleId, DistillWorkspaceTab.STYLE)
                    },
                    onPreviewAdjustment = vm::previewAdjustment,
                    onStartAdjustment = vm::startAdjustment,
                    onStopAdjustment = vm::stopAdjustment,
                    onRetryAdjustment = vm::retryAdjustment,
                    onAdoptCandidate = vm::adoptCandidate,
                    onUpdateCandidateItem = vm::updateCandidateItem,
                    onDiscardCandidate = vm::discardCandidate,
                    onRestoreVersion = vm::restoreVersion,
                    onCreateStyleCopy = vm::createStyle,
                    onCopyText = vm::copyPlainText,
                    onDismiss = furnaceVm::closeFurnace,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // G4 independent merge sheet (direct call, no slot registry).
            state.mergeRequest?.let { request ->
                DistillMergeSheet(
                    state = state,
                    request = request,
                    onDismiss = vm::dismissMerge,
                    onMerged = vm::onMergeApplied,
                    onFinalizeFirst = vm::finalizeMergeSources,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Phase 3 full-screen trial writing, task bank, tuning & reading samples overlay.
            trialRequest?.let { req ->
                DistillTrialWorkspace(
                    request = req,
                    settings = settings,
                    configDefaultModel = state.config.defaultModel,
                    onAdoptCandidate = vm::adoptCandidate,
                    onUpdateCandidateItem = vm::updateCandidateItem,
                    onDiscardCandidate = vm::discardCandidate,
                    onRestoreVersion = vm::restoreVersion,
                    onCreateStyleCopy = vm::createStyle,
                    onCopyText = vm::copyPlainText,
                    onNotify = vm::showMessage,
                    onOpenProviders = { navController.navigate(Screen.SettingProvider) },
                    onDismiss = { trialRequest = null },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Non-intrusive add-to-furnace notice with Undo + View ("去看看") above Library, Reader & Editor.
            furnaceState.addedNotice?.let { notice ->
                FurnaceAddedNoticeBar(
                    notice = notice,
                    onUndo = { furnaceVm.undoAdd(notice.furnaceId, notice.itemIds) },
                    onGoLook = { furnaceVm.openFurnace(DistillFurnaceTab.INPUT) },
                    onDismiss = furnaceVm::dismissAddedNotice,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }
        }
    }
}

/**
 * Settings screen mounted at `Screen.SettingDistill` (`设置 → 写作 → 炼丹炉`, also opened in-place
 * from the Source tab without discarding draft input).
 */
@Composable
fun DistillSettingsPage(vm: DistillVM = koinViewModel()) {
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val habitService: DistillHabitService = koinInject()
    val state by vm.uiState.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val templatePicker = rememberTemplateFilePicker(vm)

    LaunchedEffect(vm) {
        vm.events.collect { event ->
            if (event is DistillUiEvent.Message) {
                toaster.show(
                    message = event.text,
                    type = if (event.isError) ToastType.Error else ToastType.Info,
                    duration = if (event.onUndo != null) 6.seconds else 3.seconds,
                    action = if (event.undoLabel != null && event.onUndo != null) {
                        ToastAction(event.undoLabel, event.onUndo)
                    } else null,
                )
            }
        }
    }

    if (!state.loaded) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(modifier = Modifier.size(28.dp))
        }
    } else {
        TemplateSettingsContent(
            state = state,
            settings = settings,
            builtIns = vm.builtInTemplates,
            onSaveConfig = vm::saveConfig,
            onSaveTemplate = vm::saveTemplate,
            onDeleteTemplate = vm::deleteTemplate,
            onRestoreDeletedTemplate = vm::restoreDeletedTemplate,
            onCopyText = vm::copyPlainText,
            onShowMessage = vm::showMessage,
            onOpenProviders = { navController.navigate(Screen.SettingProvider) },
            onOpenLibrary = {
                navController.navigate(Screen.Distill(tab = "library")) { launchSingleTop = true }
            },
            onBack = { navController.popBackStack() },
            habitService = habitService,
            onImportTemplate = { templatePicker.launch(arrayOf("*/*")) },
            onExportTemplate = { template -> vm.templateFileSession.export(template.id) },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun WorkspaceTabBar(
    activeTab: DistillWorkspaceTab,
    onSelectTab: (DistillWorkspaceTab) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.sm, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DistillWorkspaceTab.entries.forEach { tab ->
            val selected = tab == activeTab
            val labelRes = when (tab) {
                DistillWorkspaceTab.SOURCE -> R.string.distill_tab_source
                DistillWorkspaceTab.STYLE -> R.string.distill_tab_style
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
                    .testTag("distill_tab_${tab.routeKey}"),
            ) {
                Box(
                    modifier = Modifier.padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DistillPublicationReviewDialog(
    preview: DistillPublicationPreview,
    onConfirm: (Map<String, DistillPublicationPreview.Resolution>) -> Unit,
    onDismiss: () -> Unit,
) {
    var resolutions by remember(preview.fingerprint) {
        mutableStateOf(
            preview.changes.mapNotNull { change ->
                change.resolution?.let { change.key to it }
            }.toMap()
        )
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_follow_impact),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                preview.changes.forEach { change ->
                    val disabled = if (change.enabled) "" else " · " + stringResource(R.string.distill_editor_disabled_badge)
                    val isConflict = change.kind == DistillPublicationPreview.ChangeKind.CONFLICT_MANUAL_EDIT ||
                        change.kind == DistillPublicationPreview.ChangeKind.CONFLICT_VERSION_DRIFT
                    val selectedResolution = resolutions[change.key]
                        ?: change.resolution
                        ?: DistillPublicationPreview.Resolution.KEEP_LOCAL_UNLINK
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("${change.assistantName} · ${change.entryName}$disabled", fontWeight = FontWeight.SemiBold)
                        if (change.lastWritten != null && change.lastWritten != change.before) {
                            Text(stringResource(R.string.distill_merge_compare_last), style = MaterialTheme.typography.labelSmall)
                            Text(change.lastWritten, style = MaterialTheme.typography.bodySmall)
                        }
                        Text(stringResource(R.string.distill_merge_compare_current), style = MaterialTheme.typography.labelSmall)
                        Text(change.before, style = MaterialTheme.typography.bodySmall)
                        when {
                            isConflict -> {
                                if (change.incoming != null) {
                                    Text(stringResource(R.string.distill_merge_compare_incoming), style = MaterialTheme.typography.labelSmall)
                                    Text(change.incoming, style = MaterialTheme.typography.bodySmall)
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    listOf(
                                        DistillPublicationPreview.Resolution.KEEP_LOCAL_UNLINK to R.string.distill_follow_detach,
                                        DistillPublicationPreview.Resolution.APPLY_INCOMING to R.string.distill_follow_apply_new,
                                        DistillPublicationPreview.Resolution.KEEP_BOTH to R.string.distill_merge_resolution_both,
                                    ).forEach { (resolution, labelRes) ->
                                        FilterChip(
                                            selected = selectedResolution == resolution,
                                            onClick = { resolutions = resolutions + (change.key to resolution) },
                                            label = { Text(stringResource(labelRes)) },
                                        )
                                    }
                                }
                                if (selectedResolution == DistillPublicationPreview.Resolution.APPLY_INCOMING &&
                                    change.before.isNotBlank() && change.incoming.isNullOrBlank()
                                ) {
                                    Text(
                                        stringResource(R.string.distill_follow_clear_warning),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                            change.after == null -> {
                                Text(
                                    stringResource(R.string.distill_follow_detach),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            change.clearsContent -> {
                                Text(
                                    stringResource(R.string.distill_follow_clear_warning),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            else -> {
                                Text(stringResource(R.string.distill_merge_compare_incoming), style = MaterialTheme.typography.labelSmall)
                                Text(change.after, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 40.dp),
                ) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = { onConfirm(resolutions) },
                    modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                ) {
                    Text(stringResource(R.string.distill_confirm))
                }
            }
        }
    }
}

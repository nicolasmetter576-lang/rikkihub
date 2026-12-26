package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Layout2Column
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Sorting01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.distill.DistillLibrarySort
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.setting.SettingSearchField
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.TitleGlyph
import org.koin.androidx.compose.koinViewModel
import kotlin.time.Duration.Companion.seconds

internal typealias RegisterDistillDraftFlusher = (draftId: String, flusher: suspend () -> Unit) -> (() -> Unit)

internal val LocalRegisterDistillDraftFlusher = staticCompositionLocalOf<RegisterDistillDraftFlusher?> { null }

/**
 * Unified mobile Distill page hosting the Style Library, Reader Sheet, Metadata/Cover Sheet,
 * single-style Workspace (`原文` / `文风`), and G4 independent Merge sheet.
 */
@Composable
fun DistillPage(
    initialStyleId: String? = null,
    initialTab: String? = null,
    targetAssistantId: String? = null,
    targetEntryId: String? = null,
    initialJobId: String? = null,
    vm: DistillVM = koinViewModel(),
) {
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val state by vm.uiState.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val versions by vm.activeStyleVersions.collectAsStateWithLifecycle()
    val candidates by vm.activeStyleCandidates.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val staggeredState = rememberLazyStaggeredGridState()

    LaunchedEffect(initialStyleId, initialTab, targetAssistantId, targetEntryId, initialJobId) {
        vm.applyRouteEntry(
            styleId = initialStyleId,
            tab = initialTab,
            targetAssistantId = targetAssistantId,
            targetEntryId = targetEntryId,
            jobId = initialJobId,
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

    val targetAssistantName = remember(state.rememberedTargetAssistantId, settings.assistants) {
        val id = state.rememberedTargetAssistantId ?: return@remember null
        settings.assistants.firstOrNull { it.id.toString().equals(id, ignoreCase = true) }?.name
    }?.let { raw ->
        val id = state.rememberedTargetAssistantId
        val matched = settings.assistants.firstOrNull { it.id.toString().equals(id, ignoreCase = true) }
        raw.ifBlank { matched?.let { stringResource(assistantNameFallback(it.id)) } ?: "" }.takeIf { it.isNotBlank() }
    }

    val captureCurrentAnchor: () -> DistillScrollAnchor? = {
        when (state.layout) {
            DistillLibraryLayout.SINGLE -> captureSingleAnchor(listState, state.filteredStyles)
            DistillLibraryLayout.MASONRY -> captureMasonryAnchor(staggeredState, state.filteredStyles)
        } ?: state.scrollAnchor
    }

    val navigateBack: () -> Unit = {
        when {
            state.mergeRequest != null -> vm.dismissMerge()
            state.createConflict != null -> vm.dismissCreateConflict()
            state.metadataDraft != null -> vm.dismissMetadataDraft()
            state.readerStyleId != null -> vm.closeReader()
            state.route is DistillRouteView.Workspace && state.styles.isNotEmpty() -> vm.openLibrary()
            state.route is DistillRouteView.Workspace -> vm.leaveWorkspace { navController.popBackStack() }
            state.route is DistillRouteView.Library && state.multiSelectActive -> vm.setMultiSelectActive(false)
            state.route is DistillRouteView.Library && state.searchOpen -> {
                vm.setSearchQuery("")
                vm.setSearchOpen(false)
            }
            else -> navController.popBackStack()
        }
    }

    val interceptBack = state.mergeRequest != null ||
        state.createConflict != null ||
        state.metadataDraft != null ||
        state.readerStyleId != null ||
        state.route is DistillRouteView.Workspace ||
        (state.route is DistillRouteView.Library && (state.multiSelectActive || state.searchOpen))
    BackHandler(enabled = interceptBack, onBack = navigateBack)

    var sortMenuExpanded by remember { mutableStateOf(false) }
    var overflowMenuExpanded by remember { mutableStateOf(false) }

    CompositionLocalProvider(LocalRegisterDistillDraftFlusher provides vm::registerDraftFlusher) {
        Box(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                topBar = {
                    when (val route = state.route) {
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
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                },
                                actions = {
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
                                            onClick = { sortMenuExpanded = true },
                                            modifier = Modifier.testTag("distill_sort_button"),
                                        ) {
                                            Icon(
                                                HugeIcons.Sorting01,
                                                stringResource(R.string.distill_sort_recent),
                                                modifier = Modifier.size(19.dp),
                                            )
                                        }
                                        DropdownMenu(
                                            expanded = sortMenuExpanded,
                                            onDismissRequest = { sortMenuExpanded = false },
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.distill_sort_recent)) },
                                                trailingIcon = {
                                                    if (state.sort == DistillLibrarySort.RECENTLY_UPDATED) {
                                                        Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp))
                                                    }
                                                },
                                                onClick = {
                                                    sortMenuExpanded = false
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
                                                    sortMenuExpanded = false
                                                    vm.setSort(DistillLibrarySort.MANUAL_ORDER)
                                                },
                                            )
                                        }
                                    }

                                    IconButton(
                                        onClick = { vm.toggleLayout(captureCurrentAnchor()) },
                                        modifier = Modifier.testTag("distill_layout_toggle"),
                                    ) {
                                        val isMasonry = state.layout == DistillLibraryLayout.MASONRY
                                        Icon(
                                            imageVector = if (isMasonry) HugeIcons.LeftToRightListBullet else HugeIcons.Layout2Column,
                                            contentDescription = stringResource(
                                                if (isMasonry) R.string.distill_layout_single else R.string.distill_layout_masonry,
                                            ),
                                            modifier = Modifier.size(19.dp),
                                        )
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
                                    if (route.styleId != null) {
                                        IconButton(
                                            onClick = { vm.openMetadataById(route.styleId) },
                                            modifier = Modifier.testTag("distill_workspace_info"),
                                        ) {
                                            Icon(
                                                HugeIcons.PencilEdit01,
                                                stringResource(R.string.distill_action_edit_info),
                                                modifier = Modifier.size(19.dp),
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
                        DistillRouteView.Library -> {
                            LibrarySection(
                                state = state,
                                targetAssistantName = targetAssistantName,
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
                                onDuplicate = { style -> vm.duplicateStyle(style.id) },
                                onCopyCardText = { style -> vm.copyStyleText(style, state.browseView) },
                                onMergeStyle = { style -> vm.openMergeForStyle(style.id) },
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
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                when (route.tab) {
                                    DistillWorkspaceTab.SOURCE -> {
                                        SourcePaneContent(
                                            state = state,
                                            settings = settings,
                                            builtIns = vm.builtInTemplates,
                                            jobService = vm.jobService,
                                            materialService = vm.materialService,
                                            flushScope = vm.flushScope,
                                            styleId = route.styleId,
                                            styleDetail = activeDetail,
                                            focusBlockIds = route.focusBlockIds,
                                            initialJobId = route.jobId,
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
                                            onDiscardCandidate = vm::discardCandidate,
                                            onCopyPlainText = vm::copyPlainText,
                                            onNotify = vm::showMessage,
                                            onOpenSource = { focusIds ->
                                                vm.switchWorkspaceTab(DistillWorkspaceTab.SOURCE, focusIds)
                                            },
                                            onOpenMerge = vm::openMerge,
                                            onOpenInfo = { route.styleId?.let(vm::openMetadataById) },
                                            onDraftCreated = vm::onDraftCreated,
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

            // G4 independent merge sheet (direct call, no slot registry).
            state.mergeRequest?.let { request ->
                DistillMergeSheet(
                    state = state,
                    request = request,
                    onDismiss = vm::dismissMerge,
                    onMerged = vm::onMergeApplied,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/**
 * Settings screen mounted at `Screen.SettingDistill` (`设置 → 写作 → 提炼`, also opened in-place
 * from the Source tab without discarding draft input).
 */
@Composable
fun DistillSettingsPage(vm: DistillVM = koinViewModel()) {
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val state by vm.uiState.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()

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

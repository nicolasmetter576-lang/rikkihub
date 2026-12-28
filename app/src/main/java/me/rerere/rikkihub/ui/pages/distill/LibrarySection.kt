package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.itemsIndexed as staggeredItemsIndexed
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckList
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Favourite
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.InLove
import me.rerere.hugeicons.stroke.Layout2Column
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.QuillWrite01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Sorting01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlockKey
import me.rerere.rikkihub.data.distill.DistillJobStatus
import me.rerere.rikkihub.data.distill.DistillLibrarySort
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.composerSurface
import java.io.File

/**
 * Style library body: filters, browse view picker, active jobs strip, single-column and
 * two-column staggered masonry layouts with exact anchor restoration, expandable cards,
 * and cross-filter multi-select with a scroll-collapsing checklist.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibrarySection(
    state: DistillUiState,
    targetAssistantName: String?,
    resolveCoverFile: (String?) -> File?,
    listState: LazyListState,
    staggeredState: LazyStaggeredGridState,
    onSelectTag: (String?) -> Unit,
    onToggleFavoriteOnly: (Boolean) -> Unit,
    onSelectBrowseView: (DistillBrowseView) -> Unit,
    onResetFilters: () -> Unit,
    onOpenStyle: (String) -> Unit,
    onNewDistill: () -> Unit,
    onNewBlankStyle: () -> Unit,
    onToggleExpand: (String) -> Unit,
    onOpenReader: (styleId: String, anchor: DistillScrollAnchor?) -> Unit,
    onOpenMetadata: (DistillStyleSummary) -> Unit,
    onToggleFavorite: (DistillStyleSummary) -> Unit,
    onExport: (DistillStyleSummary) -> Unit,
    onDuplicate: (DistillStyleSummary) -> Unit,
    onCopyCardText: (DistillStyleSummary) -> Unit,
    onMergeStyle: (DistillStyleSummary) -> Unit,
    onOpenTrial: ((DistillStyleSummary) -> Unit)? = null,
    onOpenSamples: ((DistillStyleSummary) -> Unit)? = null,
    onDeleteStyle: (DistillStyleSummary) -> Unit,
    onMoveStyle: (styleId: String, delta: Int) -> Unit,
    onOpenJob: (DistillActiveJobItem) -> Unit,
    onClearTargetAssistant: () -> Unit,
    onToggleMultiSelect: (Boolean) -> Unit,
    onToggleWholeStyleSelected: (DistillStyleSummary) -> Unit,
    onToggleSingleBlockSelected: (DistillStyleSummary, String) -> Unit,
    onSetStyleSelectedBlocks: (DistillStyleSummary, Set<String>) -> Unit,
    onRemoveSelectedItem: (String) -> Unit,
    onClearSelectedItems: () -> Unit,
    onSaveSelectedCombo: (name: String) -> Unit,
    onMergeSelectedBlocks: () -> Unit,
    onScrollAnchorChanged: (DistillScrollAnchor) -> Unit,
    furnaceItemCount: Int = 0,
    onOpenFurnace: () -> Unit = {},
    onAddStyleToFurnace: (DistillStyleSummary, DistillBrowseView) -> Unit = { _, _ -> },
    onAddWholeStyleToFurnace: (DistillStyleSummary) -> Unit = {},
    onAddSelectedToFurnace: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showBrowseSheet by remember { mutableStateOf(false) }
    var pickingBlocksFor by remember { mutableStateOf<DistillStyleSummary?>(null) }
    var showSaveComboDialog by remember { mutableStateOf(false) }

    // Track scroll anchor continuously so layout switches and reader open/close always know where the user is.
    LaunchedEffect(listState, state.layout, state.filteredStyles) {
        if (state.layout != DistillLibraryLayout.SINGLE) return@LaunchedEffect
        snapshotFlow { captureSingleAnchor(listState, state.filteredStyles) }
            .distinctUntilChanged()
            .collect { anchor ->
                if (anchor != null) onScrollAnchorChanged(anchor)
            }
    }
    LaunchedEffect(staggeredState, state.layout, state.filteredStyles) {
        if (state.layout != DistillLibraryLayout.MASONRY) return@LaunchedEffect
        snapshotFlow { captureMasonryAnchor(staggeredState, state.filteredStyles) }
            .distinctUntilChanged()
            .collect { anchor ->
                if (anchor != null) onScrollAnchorChanged(anchor)
            }
    }

    // Selected checklist auto-collapses when swiping up (scrolling down the list) and re-expands on reverse scroll.
    var checklistExpanded by remember { mutableStateOf(true) }
    LaunchedEffect(state.selectedBlocks.size, state.multiSelectActive) {
        if (state.selectedBlocks.isNotEmpty()) checklistExpanded = true
    }
    val checklistScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (consumed.y < -6f) checklistExpanded = false
                else if (consumed.y > 6f) checklistExpanded = true
                return Offset.Zero
            }
        }
    }

    val captureCurrentAnchor: () -> DistillScrollAnchor? = {
        when (state.layout) {
            DistillLibraryLayout.SINGLE -> captureSingleAnchor(listState, state.filteredStyles)
            DistillLibraryLayout.MASONRY -> captureMasonryAnchor(staggeredState, state.filteredStyles)
        } ?: state.scrollAnchor
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (targetAssistantName != null) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.fillMaxWidth().testTag("distill_target_assistant_banner"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_merge_for_assistant, targetAssistantName),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onClearTargetAssistant,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_merge_clear_target),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }

        // Filter row: All / Favorites / tags (only when tags exist) + browse view selector.
        LibraryFilterRow(
            availableTags = state.availableTags,
            selectedTag = state.selectedTag,
            favoriteOnly = state.favoriteOnly,
            browseView = state.browseView,
            onSelectAll = {
                onToggleFavoriteOnly(false)
                onSelectTag(null)
            },
            onSelectFavorites = {
                onSelectTag(null)
                onToggleFavoriteOnly(true)
            },
            onSelectTag = { tag ->
                onToggleFavoriteOnly(false)
                onSelectTag(tag)
            },
            onOpenBrowseView = { showBrowseSheet = true },
        )

        // Active / needs-verification jobs bar.
        if (state.activeJobs.isNotEmpty()) {
            LibraryActiveJobsStrip(
                jobs = state.activeJobs,
                onOpenJob = onOpenJob,
            )
        }

        // Main list or staggered waterfall.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            when {
                state.styles.isEmpty() -> {
                    LibraryEmptyState(
                        isFiltered = false,
                        furnaceItemCount = furnaceItemCount,
                        onNewDistill = onNewDistill,
                        onNewBlankStyle = onNewBlankStyle,
                        onOpenFurnace = onOpenFurnace,
                        onResetFilters = onResetFilters,
                    )
                }
                state.filteredStyles.isEmpty() -> {
                    LibraryEmptyState(
                        isFiltered = true,
                        furnaceItemCount = furnaceItemCount,
                        onNewDistill = onNewDistill,
                        onNewBlankStyle = onNewBlankStyle,
                        onOpenFurnace = onOpenFurnace,
                        onResetFilters = onResetFilters,
                    )
                }
                state.layout == DistillLibraryLayout.SINGLE -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(checklistScrollConnection)
                            .testTag("distill_library_single_list"),
                        contentPadding = PaddingValues(
                            start = AppSpacing.sm,
                            end = AppSpacing.sm,
                            top = AppSpacing.xs,
                            bottom = AppSpacing.md,
                        ),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(
                            items = state.filteredStyles,
                            key = { _, item -> item.id },
                        ) { index, item ->
                            LibraryStyleCard(
                                item = item,
                                masonry = false,
                                browseView = state.browseView,
                                expanded = item.id in state.expandedCardIds,
                                multiSelectActive = state.multiSelectActive,
                                selectedBlockIds = state.selectedBlocks
                                    .filter { it.styleId == item.id }
                                    .mapTo(hashSetOf()) { it.blockId },
                                manualSortActive = state.sort == DistillLibrarySort.MANUAL_ORDER,
                                canMoveUp = index > 0,
                                canMoveDown = index < state.filteredStyles.lastIndex,
                                coverFile = resolveCoverFile(item.coverId),
                                onOpenStyle = {
                                    if (state.multiSelectActive) {
                                        handleMultiSelectPrimaryTap(
                                            item = item,
                                            browseView = state.browseView,
                                            onToggleBlock = onToggleSingleBlockSelected,
                                            onPickBlocks = { pickingBlocksFor = item },
                                        )
                                    } else {
                                        onOpenStyle(item.id)
                                    }
                                },
                                onToggleExpand = { onToggleExpand(item.id) },
                                onOpenReader = { onOpenReader(item.id, captureCurrentAnchor()) },
                                onOpenMetadata = { onOpenMetadata(item) },
                                onToggleFavorite = { onToggleFavorite(item) },
                                onExport = { onExport(item) },
                                onDuplicate = { onDuplicate(item) },
                                onCopyText = { onCopyCardText(item) },
                                onMerge = { onMergeStyle(item) },
                                onAddToFurnace = { onAddStyleToFurnace(item, state.browseView) },
                                onAddWholeToFurnace = if (state.browseView != DistillBrowseView.Summary &&
                                    item.matchingBlock(state.browseView)?.hasContent == true
                                ) {
                                    { onAddWholeStyleToFurnace(item) }
                                } else null,
                                onOpenTrial = onOpenTrial?.let { cb -> { cb(item) } },
                                onOpenSamples = onOpenSamples?.let { cb -> { cb(item) } },
                                onDelete = { onDeleteStyle(item) },
                                onMoveUp = { onMoveStyle(item.id, -1) },
                                onMoveDown = { onMoveStyle(item.id, 1) },
                                onToggleWholeSelected = { onToggleWholeStyleSelected(item) },
                                onOpenBlockPicker = { pickingBlocksFor = item },
                            )
                        }
                    }
                }
                else -> {
                    LazyVerticalStaggeredGrid(
                        columns = StaggeredGridCells.Fixed(2),
                        state = staggeredState,
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(checklistScrollConnection)
                            .testTag("distill_library_masonry_grid"),
                        contentPadding = PaddingValues(
                            start = AppSpacing.sm,
                            end = AppSpacing.sm,
                            top = AppSpacing.xs,
                            bottom = AppSpacing.md,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalItemSpacing = 8.dp,
                    ) {
                        staggeredItemsIndexed(
                            items = state.filteredStyles,
                            key = { _, item -> item.id },
                            span = { _, _ -> StaggeredGridItemSpan.SingleLane },
                        ) { index, item ->
                            LibraryStyleCard(
                                item = item,
                                masonry = true,
                                browseView = state.browseView,
                                expanded = item.id in state.expandedCardIds,
                                multiSelectActive = state.multiSelectActive,
                                selectedBlockIds = state.selectedBlocks
                                    .filter { it.styleId == item.id }
                                    .mapTo(hashSetOf()) { it.blockId },
                                manualSortActive = state.sort == DistillLibrarySort.MANUAL_ORDER,
                                canMoveUp = index > 0,
                                canMoveDown = index < state.filteredStyles.lastIndex,
                                coverFile = resolveCoverFile(item.coverId),
                                onOpenStyle = {
                                    if (state.multiSelectActive) {
                                        handleMultiSelectPrimaryTap(
                                            item = item,
                                            browseView = state.browseView,
                                            onToggleBlock = onToggleSingleBlockSelected,
                                            onPickBlocks = { pickingBlocksFor = item },
                                        )
                                    } else {
                                        onOpenStyle(item.id)
                                    }
                                },
                                onToggleExpand = { onToggleExpand(item.id) },
                                onOpenReader = { onOpenReader(item.id, captureCurrentAnchor()) },
                                onOpenMetadata = { onOpenMetadata(item) },
                                onToggleFavorite = { onToggleFavorite(item) },
                                onExport = { onExport(item) },
                                onDuplicate = { onDuplicate(item) },
                                onCopyText = { onCopyCardText(item) },
                                onMerge = { onMergeStyle(item) },
                                onAddToFurnace = { onAddStyleToFurnace(item, state.browseView) },
                                onAddWholeToFurnace = if (state.browseView != DistillBrowseView.Summary &&
                                    item.matchingBlock(state.browseView)?.hasContent == true
                                ) {
                                    { onAddWholeStyleToFurnace(item) }
                                } else null,
                                onOpenTrial = onOpenTrial?.let { cb -> { cb(item) } },
                                onOpenSamples = onOpenSamples?.let { cb -> { cb(item) } },
                                onDelete = { onDeleteStyle(item) },
                                onMoveUp = { onMoveStyle(item.id, -1) },
                                onMoveDown = { onMoveStyle(item.id, 1) },
                                onToggleWholeSelected = { onToggleWholeStyleSelected(item) },
                                onOpenBlockPicker = { pickingBlocksFor = item },
                            )
                        }
                    }
                }
            }
        }

        // Bottom bar: either normal actions (Multi-select + Furnace + New distill) or persistent multi-select checklist + actions.
        LibraryBottomBar(
            multiSelectActive = state.multiSelectActive,
            selectedBlocks = state.selectedBlocks,
            checklistExpanded = checklistExpanded,
            hasStyles = state.styles.isNotEmpty(),
            furnaceItemCount = furnaceItemCount,
            onToggleChecklistExpanded = { checklistExpanded = !checklistExpanded },
            onEnterMultiSelect = { onToggleMultiSelect(true) },
            onExitMultiSelect = { onToggleMultiSelect(false) },
            onRemoveSelected = onRemoveSelectedItem,
            onClearSelected = onClearSelectedItems,
            onSaveCombo = { showSaveComboDialog = true },
            onMergeSelected = onMergeSelectedBlocks,
            onAddSelectedToFurnace = onAddSelectedToFurnace,
            onOpenFurnace = onOpenFurnace,
            onNewDistill = onNewDistill,
        )
    }

    // Browse view picker sheet (Summary, 7 built-in blocks, plus custom blocks by immutable ID).
    if (showBrowseSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showBrowseSheet = false },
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
                    text = stringResource(R.string.distill_view_content),
                    style = MaterialTheme.typography.compactSheetTitle,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(bottom = AppSpacing.sm),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_view_summary),
                        selected = state.browseView == DistillBrowseView.Summary,
                        onClick = {
                            onSelectBrowseView(DistillBrowseView.Summary)
                            showBrowseSheet = false
                        },
                    )
                    DistillBlockKey.BUILT_IN_KEYS.forEach { key ->
                        val labelRes = distillBuiltInBlockLabelRes(key)
                        val label = labelRes?.let { stringResource(it) } ?: key
                        CliChoiceChip(
                            label = label,
                            selected = state.browseView == DistillBrowseView.BuiltInBlock(key),
                            onClick = {
                                onSelectBrowseView(DistillBrowseView.BuiltInBlock(key))
                                showBrowseSheet = false
                            },
                        )
                    }
                    state.availableCustomBlocks.forEach { custom ->
                        CliChoiceChip(
                            label = custom.title,
                            selected = state.browseView == custom,
                            onClick = {
                                onSelectBrowseView(custom)
                                showBrowseSheet = false
                            },
                        )
                    }
                }
            }
        }
    }

    // Per-style block picker sheet in multi-select mode.
    pickingBlocksFor?.let { target ->
        val initialIds = remember(target.id, state.selectedBlocks) {
            state.selectedBlocks
                .filter { it.styleId == target.id }
                .map { it.blockId }
                .toSet()
        }
        StyleBlockPickerSheet(
            style = target,
            initialSelectedIds = initialIds,
            onConfirm = { picked ->
                onSetStyleSelectedBlocks(target, picked)
                pickingBlocksFor = null
            },
            onDismiss = { pickingBlocksFor = null },
        )
    }

    // Save selected blocks as a combined new style.
    if (showSaveComboDialog) {
        val defaultName = stringResource(R.string.distill_multiselect_combo_default)
        var comboName by remember { mutableStateOf(defaultName) }
        AlertDialog(
            onDismissRequest = { showSaveComboDialog = false },
            title = { Text(stringResource(R.string.distill_multiselect_save_combo)) },
            text = {
                OutlinedTextField(
                    value = comboName,
                    onValueChange = { comboName = it },
                    label = { Text(stringResource(R.string.distill_meta_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("distill_combo_name_input"),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSaveComboDialog = false
                        onSaveSelectedCombo(comboName.trim().ifBlank { defaultName })
                    },
                    enabled = state.selectedBlocks.isNotEmpty(),
                ) {
                    Text(stringResource(R.string.distill_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSaveComboDialog = false }) {
                    Text(stringResource(R.string.distill_cancel))
                }
            },
        )
    }
}

private fun handleMultiSelectPrimaryTap(
    item: DistillStyleSummary,
    browseView: DistillBrowseView,
    onToggleBlock: (DistillStyleSummary, String) -> Unit,
    onPickBlocks: () -> Unit,
) {
    val focused = item.matchingBlock(browseView)
    if (focused != null && focused.hasContent) {
        onToggleBlock(item, focused.id)
    } else {
        onPickBlocks()
    }
}

@Composable
private fun LibraryFilterRow(
    availableTags: List<String>,
    selectedTag: String?,
    favoriteOnly: Boolean,
    browseView: DistillBrowseView,
    onSelectAll: () -> Unit,
    onSelectFavorites: () -> Unit,
    onSelectTag: (String) -> Unit,
    onOpenBrowseView: () -> Unit,
) {
    val browseLabel = when (browseView) {
        DistillBrowseView.Summary -> stringResource(R.string.distill_view_summary)
        is DistillBrowseView.BuiltInBlock -> distillBuiltInBlockLabelRes(browseView.key)
            ?.let { stringResource(it) } ?: browseView.key
        is DistillBrowseView.CustomBlock -> browseView.title
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LazyRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            item("all") {
                CliChoiceChip(
                    label = stringResource(R.string.distill_filter_all),
                    selected = !favoriteOnly && selectedTag == null,
                    onClick = onSelectAll,
                )
            }
            item("favorites") {
                CliChoiceChip(
                    label = stringResource(R.string.distill_filter_favorites),
                    selected = favoriteOnly,
                    onClick = onSelectFavorites,
                )
            }
            items(availableTags, key = { "tag:$it" }) { tag ->
                CliChoiceChip(
                    label = tag,
                    selected = !favoriteOnly && selectedTag == tag,
                    onClick = { onSelectTag(tag) },
                )
            }
        }

        Surface(
            onClick = onOpenBrowseView,
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = if (browseView != DistillBrowseView.Summary) {
                BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f))
            } else null,
            modifier = Modifier.testTag("distill_browse_view_button"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = browseLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (browseView != DistillBrowseView.Summary) {
                        MaterialTheme.colorScheme.primary
                    } else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(HugeIcons.ArrowDown01, null, modifier = Modifier.size(14.dp))
            }
        }
    }
}

@Composable
private fun LibraryActiveJobsStrip(
    jobs: List<DistillActiveJobItem>,
    onOpenJob: (DistillActiveJobItem) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.sm, vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        jobs.forEach { item ->
            val statusText = when (item.brief.status) {
                DistillJobStatus.NEEDS_VERIFICATION -> stringResource(R.string.distill_status_needs_check)
                else -> stringResource(R.string.distill_status_running)
            }
            Surface(
                onClick = { onOpenJob(item) },
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                modifier = Modifier.fillMaxWidth().testTag("distill_active_job_${item.brief.jobId}"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = item.styleName.ifBlank { stringResource(R.string.distill_untitled) },
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun LibraryStyleCard(
    item: DistillStyleSummary,
    masonry: Boolean,
    browseView: DistillBrowseView,
    expanded: Boolean,
    multiSelectActive: Boolean,
    selectedBlockIds: Set<String>,
    manualSortActive: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    coverFile: File?,
    onOpenStyle: () -> Unit,
    onToggleExpand: () -> Unit,
    onOpenReader: () -> Unit,
    onOpenMetadata: () -> Unit,
    onToggleFavorite: () -> Unit,
    onExport: () -> Unit,
    onDuplicate: () -> Unit,
    onCopyText: () -> Unit,
    onMerge: () -> Unit,
    onAddToFurnace: () -> Unit = {},
    onAddWholeToFurnace: (() -> Unit)? = null,
    onOpenTrial: (() -> Unit)? = null,
    onOpenSamples: (() -> Unit)? = null,
    onDelete: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggleWholeSelected: () -> Unit,
    onOpenBlockPicker: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val title = item.name.ifBlank { stringResource(R.string.distill_untitled) }
    val bodyText = item.cardTextFor(browseView)
        ?: stringResource(R.string.distill_pending_summary)
    val selectedBorder = if (multiSelectActive && selectedBlockIds.isNotEmpty()) {
        BorderStroke(1.2.dp, MaterialTheme.colorScheme.primary)
    } else null

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_card_${item.id}"),
        border = selectedBorder,
    ) {
        if (masonry) {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (coverFile != null) {
                    DistillCoverImage(
                        coverFile = coverFile,
                        contentDescription = title,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenStyle),
                        hideWhenMissing = true,
                    )
                }
                LibraryCardTextColumn(
                    item = item,
                    title = title,
                    bodyText = bodyText,
                    masonry = true,
                    expanded = expanded,
                    multiSelectActive = multiSelectActive,
                    selectedBlockIds = selectedBlockIds,
                    manualSortActive = manualSortActive,
                    canMoveUp = canMoveUp,
                    canMoveDown = canMoveDown,
                    menuExpanded = menuExpanded,
                    onMenuExpandedChange = { menuExpanded = it },
                    onOpenStyle = onOpenStyle,
                    onToggleExpand = onToggleExpand,
                    onOpenReader = onOpenReader,
                    onOpenMetadata = onOpenMetadata,
                    onToggleFavorite = onToggleFavorite,
                    onExport = onExport,
                    onDuplicate = onDuplicate,
                    onCopyText = onCopyText,
                    onMerge = onMerge,
                    onAddToFurnace = onAddToFurnace,
                    onAddWholeToFurnace = onAddWholeToFurnace,
                    onOpenTrial = onOpenTrial,
                    onOpenSamples = onOpenSamples,
                    onDelete = onDelete,
                    onMoveUp = onMoveUp,
                    onMoveDown = onMoveDown,
                    onToggleWholeSelected = onToggleWholeSelected,
                    onOpenBlockPicker = onOpenBlockPicker,
                    modifier = Modifier.padding(10.dp),
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                if (coverFile != null) {
                    DistillCoverImage(
                        coverFile = coverFile,
                        contentDescription = title,
                        modifier = Modifier
                            .width(62.dp)
                            .clickable(onClick = onOpenStyle),
                        hideWhenMissing = true,
                    )
                }
                LibraryCardTextColumn(
                    item = item,
                    title = title,
                    bodyText = bodyText,
                    masonry = false,
                    expanded = expanded,
                    multiSelectActive = multiSelectActive,
                    selectedBlockIds = selectedBlockIds,
                    manualSortActive = manualSortActive,
                    canMoveUp = canMoveUp,
                    canMoveDown = canMoveDown,
                    menuExpanded = menuExpanded,
                    onMenuExpandedChange = { menuExpanded = it },
                    onOpenStyle = onOpenStyle,
                    onToggleExpand = onToggleExpand,
                    onOpenReader = onOpenReader,
                    onOpenMetadata = onOpenMetadata,
                    onToggleFavorite = onToggleFavorite,
                    onExport = onExport,
                    onDuplicate = onDuplicate,
                    onCopyText = onCopyText,
                    onMerge = onMerge,
                    onAddToFurnace = onAddToFurnace,
                    onAddWholeToFurnace = onAddWholeToFurnace,
                    onOpenTrial = onOpenTrial,
                    onOpenSamples = onOpenSamples,
                    onDelete = onDelete,
                    onMoveUp = onMoveUp,
                    onMoveDown = onMoveDown,
                    onToggleWholeSelected = onToggleWholeSelected,
                    onOpenBlockPicker = onOpenBlockPicker,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun LibraryCardTextColumn(
    item: DistillStyleSummary,
    title: String,
    bodyText: String,
    masonry: Boolean,
    expanded: Boolean,
    multiSelectActive: Boolean,
    selectedBlockIds: Set<String>,
    manualSortActive: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onOpenStyle: () -> Unit,
    onToggleExpand: () -> Unit,
    onOpenReader: () -> Unit,
    onOpenMetadata: () -> Unit,
    onToggleFavorite: () -> Unit,
    onExport: () -> Unit,
    onDuplicate: () -> Unit,
    onCopyText: () -> Unit,
    onMerge: () -> Unit,
    onAddToFurnace: () -> Unit = {},
    onAddWholeToFurnace: (() -> Unit)? = null,
    onOpenTrial: (() -> Unit)? = null,
    onOpenSamples: (() -> Unit)? = null,
    onDelete: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggleWholeSelected: () -> Unit,
    onOpenBlockPicker: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Title row: clicking title enters editor (or selects in multi-select mode).
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = if (masonry) 14.sp else 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = if (masonry) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clip(MaterialTheme.shapes.extraSmall)
                        .clickable(onClick = onOpenStyle)
                        .padding(vertical = 2.dp)
                        .testTag("distill_card_title_${item.id}"),
                )
                if (!masonry) {
                    IconButton(
                        onClick = onToggleFavorite,
                        modifier = Modifier.size(30.dp).testTag("distill_card_fav_${item.id}"),
                    ) {
                        Icon(
                            imageVector = if (item.favorite) HugeIcons.InLove else HugeIcons.Favourite,
                            contentDescription = stringResource(
                                if (item.favorite) R.string.distill_action_unfavorite else R.string.distill_action_favorite,
                            ),
                            tint = if (item.favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Box {
                    IconButton(
                        onClick = { onMenuExpandedChange(true) },
                        modifier = Modifier.size(30.dp).testTag("distill_card_more_${item.id}"),
                    ) {
                        Icon(
                            imageVector = HugeIcons.MoreVertical,
                            contentDescription = stringResource(R.string.more_options),
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { onMenuExpandedChange(false) },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_action_edit)) },
                            leadingIcon = { Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(17.dp)) },
                            onClick = {
                                onMenuExpandedChange(false)
                                onOpenStyle()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_action_edit_info)) },
                            leadingIcon = { Icon(HugeIcons.Settings02, null, modifier = Modifier.size(17.dp)) },
                            onClick = {
                                onMenuExpandedChange(false)
                                onOpenMetadata()
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(
                                        if (item.favorite) R.string.distill_action_unfavorite else R.string.distill_action_favorite,
                                    )
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    if (item.favorite) HugeIcons.InLove else HugeIcons.Favourite,
                                    null,
                                    modifier = Modifier.size(17.dp),
                                )
                            },
                            onClick = {
                                onMenuExpandedChange(false)
                                onToggleFavorite()
                            },
                        )
                        if (manualSortActive) {
                            if (canMoveUp) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_move_up)) },
                                    leadingIcon = { Icon(HugeIcons.ArrowUp01, null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        onMenuExpandedChange(false)
                                        onMoveUp()
                                    },
                                )
                            }
                            if (canMoveDown) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_move_down)) },
                                    leadingIcon = { Icon(HugeIcons.ArrowDown01, null, modifier = Modifier.size(17.dp)) },
                                    onClick = {
                                        onMenuExpandedChange(false)
                                        onMoveDown()
                                    },
                                )
                            }
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_action_copy_text)) },
                            leadingIcon = { Icon(HugeIcons.Copy01, null, modifier = Modifier.size(17.dp)) },
                            onClick = {
                                onMenuExpandedChange(false)
                                onCopyText()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_file_export)) },
                            leadingIcon = { Icon(HugeIcons.Download01, null, modifier = Modifier.size(17.dp)) },
                            onClick = {
                                onMenuExpandedChange(false)
                                onExport()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_action_duplicate)) },
                            leadingIcon = { Icon(HugeIcons.Copy01, null, modifier = Modifier.size(17.dp)) },
                            onClick = {
                                onMenuExpandedChange(false)
                                onDuplicate()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_furnace_add_action)) },
                            leadingIcon = { Icon(HugeIcons.Fire, null, modifier = Modifier.size(17.dp)) },
                            onClick = {
                                onMenuExpandedChange(false)
                                onAddToFurnace()
                            },
                        )
                        if (onAddWholeToFurnace != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_furnace_add_whole_action)) },
                                leadingIcon = { Icon(HugeIcons.Fire, null, modifier = Modifier.size(17.dp)) },
                                onClick = {
                                    onMenuExpandedChange(false)
                                    onAddWholeToFurnace()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_action_merge)) },
                            leadingIcon = { Icon(HugeIcons.Link01, null, modifier = Modifier.size(17.dp)) },
                            onClick = {
                                onMenuExpandedChange(false)
                                onMerge()
                            },
                        )
                        if (onOpenTrial != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_trial_title)) },
                                leadingIcon = { Icon(HugeIcons.QuillWrite01, null, modifier = Modifier.size(17.dp)) },
                                onClick = {
                                    onMenuExpandedChange(false)
                                    onOpenTrial()
                                },
                            )
                        }
                        if (onOpenSamples != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_trial_tab_samples)) },
                                leadingIcon = { Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(17.dp)) },
                                onClick = {
                                    onMenuExpandedChange(false)
                                    onOpenSamples()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.distill_action_delete),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    HugeIcons.Delete01,
                                    null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(17.dp),
                                )
                            },
                            onClick = {
                                onMenuExpandedChange(false)
                                onDelete()
                            },
                        )
                    }
                }
            }
        }

        // Body snippet: tapping toggles ONLY this card's expanded state.
        val expandActionDesc = stringResource(
            if (expanded) R.string.distill_collapse_card else R.string.distill_expand_card,
        )
        Text(
            text = bodyText,
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = if (masonry) 12.5.sp else 13.sp,
                lineHeight = 19.sp,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (expanded) Int.MAX_VALUE else if (masonry) 4 else 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.extraSmall)
                .clickable(onClick = onToggleExpand)
                .semantics {
                    contentDescription = "$bodyText ($expandActionDesc)"
                    role = Role.Button
                }
                .padding(vertical = 2.dp)
                .testTag("distill_card_body_${item.id}"),
        )

        // Footer: status / tags / multi-select chips + read button + manual reorder buttons.
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (multiSelectActive) {
                    val count = selectedBlockIds.size
                    Surface(
                        onClick = onToggleWholeSelected,
                        shape = MaterialTheme.shapes.extraSmall,
                        color = if (count > 0) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.testTag("distill_card_select_whole_${item.id}"),
                    ) {
                        Text(
                            text = if (count > 0) {
                                stringResource(R.string.distill_multiselect_selected_blocks, count)
                            } else {
                                stringResource(R.string.distill_multiselect_select_whole)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (count > 0) MaterialTheme.colorScheme.onPrimaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }
                    Surface(
                        onClick = onOpenBlockPicker,
                        shape = MaterialTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.testTag("distill_card_pick_blocks_${item.id}"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_multiselect_pick_blocks),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                } else {
                    val statusLabel = when {
                        item.activeJob?.status == DistillJobStatus.NEEDS_VERIFICATION ->
                            stringResource(R.string.distill_status_needs_check)
                        item.activeJob?.status?.isActive == true ->
                            stringResource(R.string.distill_status_running)
                        item.finalizedVersionId != null && item.hasUnfinalizedChanges ->
                            stringResource(R.string.distill_status_modified)
                        item.finalizedVersionId != null ->
                            stringResource(R.string.distill_status_finalized)
                        else -> item.tags.firstOrNull() ?: stringResource(R.string.distill_status_draft)
                    }
                    val statusColor = when {
                        item.activeJob?.status?.isActive == true -> MaterialTheme.colorScheme.primary
                        item.finalizedVersionId != null && !item.hasUnfinalizedChanges -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (manualSortActive) {
                        if (canMoveUp) {
                            IconButton(
                                onClick = onMoveUp,
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    HugeIcons.ArrowUp01,
                                    stringResource(R.string.distill_move_up),
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                        if (canMoveDown) {
                            IconButton(
                                onClick = onMoveDown,
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    HugeIcons.ArrowDown01,
                                    stringResource(R.string.distill_move_down),
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                }

                IconButton(
                    onClick = onOpenReader,
                    modifier = Modifier.size(30.dp).testTag("distill_card_read_${item.id}"),
                ) {
                    Icon(
                        imageVector = HugeIcons.BookOpen01,
                        contentDescription = stringResource(R.string.distill_action_read),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryBottomBar(
    multiSelectActive: Boolean,
    selectedBlocks: List<DistillSelectedBlock>,
    checklistExpanded: Boolean,
    hasStyles: Boolean,
    furnaceItemCount: Int,
    onToggleChecklistExpanded: () -> Unit,
    onEnterMultiSelect: () -> Unit,
    onExitMultiSelect: () -> Unit,
    onRemoveSelected: (String) -> Unit,
    onClearSelected: () -> Unit,
    onSaveCombo: () -> Unit,
    onMergeSelected: () -> Unit,
    onAddSelectedToFurnace: () -> Unit,
    onOpenFurnace: () -> Unit,
    onNewDistill: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .composerSurface()
            .navigationBarsPadding(),
    ) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        if (multiSelectActive) {
            // Persistent cross-filter selected checklist: collapses chips on scroll-up, keeps count & actions.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(MaterialTheme.shapes.extraSmall)
                            .clickable(enabled = selectedBlocks.isNotEmpty(), onClick = onToggleChecklistExpanded)
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_multiselect_count, selectedBlocks.size),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (selectedBlocks.isNotEmpty()) {
                            Icon(
                                imageVector = if (checklistExpanded) HugeIcons.ArrowDown01 else HugeIcons.ArrowUp01,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                    if (selectedBlocks.isNotEmpty()) {
                        TextButton(
                            onClick = onClearSelected,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(30.dp),
                        ) {
                            Text(stringResource(R.string.distill_multiselect_clear), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    TextButton(
                        onClick = onExitMultiSelect,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp).testTag("distill_exit_multiselect"),
                    ) {
                        Text(stringResource(R.string.distill_multiselect_cancel), style = MaterialTheme.typography.labelMedium)
                    }
                }

                AnimatedVisibility(
                    visible = checklistExpanded && selectedBlocks.isNotEmpty(),
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    val chipRowState = rememberLazyListState()
                    LaunchedEffect(selectedBlocks.lastOrNull()?.selectionKey) {
                        if (selectedBlocks.isNotEmpty()) {
                            chipRowState.animateScrollToItem(selectedBlocks.lastIndex)
                        }
                    }
                    LazyRow(
                        state = chipRowState,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth().testTag("distill_selected_checklist"),
                    ) {
                        items(selectedBlocks, key = { it.selectionKey }) { item ->
                            val label = "${item.styleName} · ${item.blockTitle}"
                            val removeDesc = stringResource(R.string.distill_multiselect_remove_item, label)
                            Surface(
                                onClick = { onRemoveSelected(item.selectionKey) },
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.semantics { contentDescription = removeDesc },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Icon(HugeIcons.Cancel01, null, modifier = Modifier.size(12.dp))
                                }
                            }
                        }
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = onSaveCombo,
                        enabled = selectedBlocks.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_multiselect_save_combo"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_multiselect_save_combo),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }
                    FilledTonalButton(
                        onClick = onAddSelectedToFurnace,
                        enabled = selectedBlocks.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_multiselect_furnace"),
                    ) {
                        Icon(HugeIcons.Fire, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.distill_furnace_add_action),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }
                    Button(
                        onClick = onMergeSelected,
                        enabled = selectedBlocks.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_multiselect_merge"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_multiselect_merge),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }
                }
            }
        } else {
            val furnaceLabel = if (furnaceItemCount > 0) {
                stringResource(R.string.forge_shell_free_blend_count, furnaceItemCount)
            } else {
                stringResource(R.string.forge_shell_free_blend)
            }
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
            ) {
                val narrow = maxWidth < 340.dp
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(if (narrow) 5.dp else 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasStyles) {
                        FilledTonalButton(
                            onClick = onEnterMultiSelect,
                            contentPadding = PaddingValues(horizontal = if (narrow) 8.dp else 10.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_enter_multiselect"),
                        ) {
                            if (!narrow) {
                                Icon(HugeIcons.CheckList, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                            }
                            Text(
                                text = stringResource(R.string.distill_multiselect),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onOpenFurnace,
                        contentPadding = PaddingValues(horizontal = if (narrow) 8.dp else 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_open_furnace"),
                    ) {
                        Icon(HugeIcons.Fire, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = furnaceLabel,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }
                    Button(
                        onClick = onNewDistill,
                        contentPadding = PaddingValues(horizontal = if (narrow) 10.dp else 12.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f).testTag("distill_new_button"),
                    ) {
                        Icon(HugeIcons.Add01, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.distill_new),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryEmptyState(
    isFiltered: Boolean,
    furnaceItemCount: Int,
    onNewDistill: () -> Unit,
    onNewBlankStyle: () -> Unit,
    onOpenFurnace: () -> Unit,
    onResetFilters: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AppSpacing.lg),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(
                if (isFiltered) R.string.distill_empty_filtered else R.string.distill_empty_library,
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(14.dp))
        if (isFiltered) {
            OutlinedButton(onClick = onResetFilters) {
                Text(stringResource(R.string.distill_filter_reset))
            }
        } else {
            val furnaceLabel = if (furnaceItemCount > 0) {
                stringResource(R.string.forge_shell_free_blend_count, furnaceItemCount)
            } else {
                stringResource(R.string.forge_shell_free_blend)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onNewBlankStyle) {
                    Text(stringResource(R.string.distill_new_blank))
                }
                OutlinedButton(onClick = onOpenFurnace) {
                    Icon(HugeIcons.Fire, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(furnaceLabel)
                }
                Button(onClick = onNewDistill) {
                    Text(stringResource(R.string.distill_new))
                }
            }
        }
    }
}

@Composable
private fun StyleBlockPickerSheet(
    style: DistillStyleSummary,
    initialSelectedIds: Set<String>,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val picked = remember(style.id, initialSelectedIds) {
        mutableStateListOf<String>().apply { addAll(initialSelectedIds) }
    }
    val selectableBlocks = remember(style.blocks) {
        style.blocks.filter { it.hasContent }.ifEmpty { style.blocks }
    }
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = style.name.ifBlank { stringResource(R.string.distill_untitled) },
                    style = MaterialTheme.typography.compactSheetTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        picked.clear()
                        picked.addAll(selectableBlocks.filter { it.enabled }.ifEmpty { selectableBlocks }.map { it.id })
                    },
                ) {
                    Text(stringResource(R.string.distill_multiselect_pick_all))
                }
                TextButton(onClick = { picked.clear() }) {
                    Text(stringResource(R.string.distill_multiselect_clear))
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                selectableBlocks.forEach { block ->
                    val checked = block.id in picked
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .clickable {
                                if (checked) picked.remove(block.id) else picked.add(block.id)
                            }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { next ->
                                if (next && block.id !in picked) picked.add(block.id)
                                else if (!next) picked.remove(block.id)
                            },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            val title = block.title.ifBlank {
                                distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }.orEmpty()
                            }
                            Text(
                                text = title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (block.preview.isNotBlank()) {
                                Text(
                                    text = block.preview,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = AppSpacing.xs),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = { onConfirm(picked.toSet()) },
                    modifier = Modifier.padding(start = 8.dp),
                ) {
                    Text(stringResource(R.string.distill_confirm))
                }
            }
        }
    }
}

internal fun captureSingleAnchor(
    state: LazyListState,
    items: List<DistillStyleSummary>,
): DistillScrollAnchor? {
    val first = state.layoutInfo.visibleItemsInfo.firstOrNull() ?: return null
    val style = items.getOrNull(first.index) ?: return null
    return DistillScrollAnchor(
        styleId = style.id,
        offsetPx = (-first.offset).coerceAtLeast(0),
    )
}

/**
 * Compares the top-most visible item in each masonry lane and picks the smallest item index,
 * preserving the right-lane item when its index precedes the left lane's first visible item.
 */
internal fun captureMasonryAnchor(
    state: LazyStaggeredGridState,
    items: List<DistillStyleSummary>,
): DistillScrollAnchor? {
    val visible = state.layoutInfo.visibleItemsInfo
    if (visible.isEmpty()) return null
    val firstPerLane = visible
        .groupBy { it.lane }
        .values
        .mapNotNull { laneItems -> laneItems.minByOrNull { it.offset.y } }
    val chosen = firstPerLane.minByOrNull { it.index } ?: visible.minByOrNull { it.index } ?: return null
    val style = items.getOrNull(chosen.index) ?: return null
    return DistillScrollAnchor(
        styleId = style.id,
        offsetPx = (-chosen.offset.y).coerceAtLeast(0),
    )
}

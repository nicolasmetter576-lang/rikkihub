package me.rerere.rikkihub.ui.pages.setting

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.DragDropVertical
import me.rerere.hugeicons.stroke.MinusSign
import me.rerere.hugeicons.stroke.PlusSign
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.DisplaySetting
import me.rerere.rikkihub.data.datastore.EditorTypography
import me.rerere.rikkihub.data.datastore.appEditorTypography
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.CardGroupCorner
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.pages.extensions.workspace.EditorTypographyControls
import me.rerere.rikkihub.ui.pages.extensions.workspace.WORKSPACE_TOOLBAR_PER_ROW
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorToolbarItem
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorToolbarPositionSelector
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorToolbarSize
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorToolbarSizeSelector
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceReaderModeSelector
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceEditorToolbarOrder
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceEditorToolbarShown
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import sh.calvin.reorderable.ReorderableColumn

/** 设置-编辑器：文字与排版、编辑与阅读、快捷栏（按钮顺序与显隐收进底部弹层）。 */
@Composable
fun SettingPreferencesWorkspacePage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }
    var showToolbarOrderSheet by remember { mutableStateOf(false) }

    fun updateDisplaySetting(setting: DisplaySetting) {
        val previous = displaySetting
        displaySetting = setting
        vm.updateDisplaySettings(previous, setting)
    }

    val allToolbarItems = remember(displaySetting.workspaceEditorToolbarOrder) {
        workspaceEditorToolbarOrder(displaySetting.workspaceEditorToolbarOrder)
    }
    val shownToolbarItems = remember(displaySetting.workspaceEditorToolbarOrder, displaySetting.workspaceEditorToolbarHidden) {
        workspaceEditorToolbarShown(displaySetting.workspaceEditorToolbarOrder, displaySetting.workspaceEditorToolbarHidden)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_page_preferences_workspace)) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(),
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("typography") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.editor_typography_title)) },
                ) {
                    formItem(
                        supportingContent = { Text(stringResource(R.string.editor_typography_settings_desc)) },
                        searchKey = R.string.editor_typography_settings_desc,
                    ) {
                        EditorTypographyControls(
                            typography = displaySetting.appEditorTypography,
                            display = displaySetting,
                            default = EditorTypography.APP_DEFAULT,
                            onChange = { updateDisplaySetting(displaySetting.copy(workspaceEditorTypography = it)) },
                        )
                    }
                }
            }

            item("editing_and_reading") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_workspace_editor_and_reader)) },
                ) {
                    switchItem(
                        checked = displaySetting.workspaceMarkdownHeadingSizes,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(workspaceMarkdownHeadingSizes = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_workspace_markdown_sizes_desc)) },
                        searchKey = R.string.setting_display_page_workspace_markdown_sizes_title,
                    ) { Text(stringResource(R.string.setting_display_page_workspace_markdown_sizes_title)) }

                    switchItem(
                        checked = displaySetting.workspaceEditorAutoPair,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(workspaceEditorAutoPair = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_workspace_editor_auto_pair_desc)) },
                        searchKey = R.string.setting_workspace_editor_auto_pair,
                    ) { Text(stringResource(R.string.setting_workspace_editor_auto_pair)) }

                    item(
                        headlineContent = { Text(stringResource(R.string.setting_workspace_reader_mode)) },
                        trailingContent = {
                            WorkspaceReaderModeSelector(
                                verticalScroll = displaySetting.workspaceReaderVerticalScroll,
                                onChange = { updateDisplaySetting(displaySetting.copy(workspaceReaderVerticalScroll = it)) },
                            )
                        },
                        searchKey = R.string.setting_workspace_reader_mode,
                    )

                    switchItem(
                        checked = displaySetting.workspaceReaderVolumeKeys,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(workspaceReaderVolumeKeys = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_workspace_reader_volume_keys_desc)) },
                        searchKey = R.string.setting_workspace_reader_volume_keys,
                    ) { Text(stringResource(R.string.setting_workspace_reader_volume_keys)) }
                }
            }

            item("toolbar") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_workspace_editor_toolbar)) },
                ) {
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_workspace_editor_toolbar_position)) },
                        trailingContent = {
                            WorkspaceEditorToolbarPositionSelector(
                                atBottom = displaySetting.workspaceEditorToolbarAtBottom,
                                onChange = { updateDisplaySetting(displaySetting.copy(workspaceEditorToolbarAtBottom = it)) },
                            )
                        },
                        searchKey = R.string.setting_workspace_editor_toolbar_position,
                    )

                    item(
                        headlineContent = { Text(stringResource(R.string.setting_workspace_editor_toolbar_layout)) },
                        supportingContent = { Text(stringResource(R.string.setting_workspace_editor_toolbar_layout_desc)) },
                        trailingContent = {
                            ToolbarLayoutSelector(
                                doubleRow = displaySetting.workspaceEditorToolbarDoubleRow,
                                onChange = { updateDisplaySetting(displaySetting.copy(workspaceEditorToolbarDoubleRow = it)) },
                            )
                        },
                        searchKey = R.string.setting_workspace_editor_toolbar_layout,
                    )

                    if (displaySetting.workspaceEditorToolbarDoubleRow) {
                        item(
                            headlineContent = { Text(stringResource(R.string.setting_workspace_editor_toolbar_per_row)) },
                            trailingContent = {
                                ToolbarPerRowStepper(
                                    perRow = displaySetting.workspaceEditorToolbarPerRow.coerceIn(WORKSPACE_TOOLBAR_PER_ROW),
                                    onChange = { updateDisplaySetting(displaySetting.copy(workspaceEditorToolbarPerRow = it)) },
                                )
                            },
                        )
                    }

                    item(
                        headlineContent = { Text(stringResource(R.string.setting_workspace_editor_toolbar_size)) },
                        trailingContent = {
                            WorkspaceEditorToolbarSizeSelector(
                                selected = WorkspaceEditorToolbarSize.of(displaySetting.workspaceEditorToolbarSize),
                                onChange = { updateDisplaySetting(displaySetting.copy(workspaceEditorToolbarSize = it.id)) },
                            )
                        },
                        searchKey = R.string.setting_workspace_editor_toolbar_size,
                    )

                    item(
                        onClick = { showToolbarOrderSheet = true },
                        headlineContent = { Text(stringResource(R.string.setting_workspace_editor_toolbar_order)) },
                        trailingContent = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "${shownToolbarItems.size}/${allToolbarItems.size}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                SettingNavArrow()
                            }
                        },
                    )
                }
            }
        }
    }

    if (showToolbarOrderSheet) {
        ToolbarOrderSheet(
            displaySetting = displaySetting,
            onChange = ::updateDisplaySetting,
            onDismiss = { showToolbarOrderSheet = false },
        )
    }
}

@Composable
private fun ToolbarLayoutSelector(doubleRow: Boolean, onChange: (Boolean) -> Unit) {
    val options = listOf(
        false to R.string.setting_workspace_editor_toolbar_single,
        true to R.string.setting_workspace_editor_toolbar_double,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (value, label) ->
            CliChoiceChip(
                label = stringResource(label),
                selected = doubleRow == value,
                onClick = { onChange(value) },
            )
        }
    }
}

/** 多栏时每栏几个按钮（3～15），按钮按顺序每这么多个排一栏。 */
@Composable
private fun ToolbarPerRowStepper(perRow: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        IconButton(
            onClick = { onChange(perRow - 1) },
            enabled = perRow > WORKSPACE_TOOLBAR_PER_ROW.first,
            modifier = Modifier.size(30.dp),
        ) {
            Icon(HugeIcons.MinusSign, contentDescription = null, modifier = Modifier.size(16.dp))
        }
        Text(
            perRow.toString(),
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .width(28.dp)
                .testTag("workspace_toolbar_per_row"),
        )
        IconButton(
            onClick = { onChange(perRow + 1) },
            enabled = perRow < WORKSPACE_TOOLBAR_PER_ROW.last,
            modifier = Modifier.size(30.dp),
        ) {
            Icon(HugeIcons.PlusSign, contentDescription = null, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun ToolbarOrderSheet(
    displaySetting: DisplaySetting,
    onChange: (DisplaySetting) -> Unit,
    onDismiss: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val items = workspaceEditorToolbarOrder(displaySetting.workspaceEditorToolbarOrder)
    val hidden = displaySetting.workspaceEditorToolbarHidden
    val shown = workspaceEditorToolbarShown(displaySetting.workspaceEditorToolbarOrder, hidden)
    val perRow = displaySetting.workspaceEditorToolbarPerRow.coerceIn(WORKSPACE_TOOLBAR_PER_ROW)
    // ReorderableColumn keeps its first onSettle until the order changes, so a drag must read the latest settings,
    // not the ones from before a switch was flipped (that put every hidden button back).
    val latestSetting by rememberUpdatedState(displaySetting)
    val latestOnChange by rememberUpdatedState(onChange)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = stringResource(R.string.setting_workspace_editor_toolbar_order),
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 15.5.sp,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                        Text(
                            text = stringResource(R.string.setting_workspace_editor_toolbar_order_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        onClick = { onChange(displaySetting.copy(workspaceEditorToolbarOrder = emptyList(), workspaceEditorToolbarHidden = emptyList())) },
                        enabled = items != WorkspaceEditorToolbarItem.entries || hidden.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.heightIn(min = 28.dp),
                    ) {
                        Text(stringResource(R.string.setting_workspace_editor_toolbar_order_reset), style = MaterialTheme.typography.labelMedium)
                    }
                }

                val shape = RoundedCornerShape(CardGroupCorner)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState())
                        .clip(shape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .amoledOutline(shape),
                ) {
                    ReorderableColumn(
                        list = items,
                        onSettle = { fromIndex, toIndex ->
                            val reordered = workspaceEditorToolbarOrder(latestSetting.workspaceEditorToolbarOrder).toMutableList()
                                .apply { add(toIndex, removeAt(fromIndex)) }
                            latestOnChange(latestSetting.copy(workspaceEditorToolbarOrder = reordered.map { it.id }))
                        },
                        verticalArrangement = Arrangement.spacedBy(0.dp),
                    ) { index, item, isDragging ->
                        key(item.id) {
                            ReorderableItem {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .scale(if (isDragging) 0.97f else 1f)
                                        .background(
                                            if (isDragging) MaterialTheme.colorScheme.surfaceContainerHighest
                                            else Color.Transparent
                                        ),
                                ) {
                                    if (index > 0) CardGroupDivider()
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 46.dp)
                                            .padding(start = 4.dp, end = 12.dp, top = 3.dp, bottom = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(36.dp)
                                                .draggableHandle(
                                                    onDragStarted = {
                                                        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                                    },
                                                    onDragStopped = {
                                                        haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                                    },
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                HugeIcons.DragDropVertical,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        val visible = item.id !in hidden
                                        Text(
                                            text = stringResource(item.label),
                                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
                                            color = if (visible) Color.Unspecified else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (displaySetting.workspaceEditorToolbarDoubleRow && visible) {
                                            Text(
                                                text = stringResource(R.string.setting_workspace_editor_toolbar_row_n, shown.indexOf(item) / perRow + 1),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Switch(
                                            checked = visible,
                                            onCheckedChange = { on ->
                                                onChange(displaySetting.copy(workspaceEditorToolbarHidden = if (on) hidden - item.id else hidden + item.id))
                                            },
                                            modifier = Modifier
                                                .scale(0.80f)
                                                .testTag("workspace_toolbar_shown_${item.id}"),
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
}

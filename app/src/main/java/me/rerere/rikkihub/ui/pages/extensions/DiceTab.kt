package me.rerere.rikkihub.ui.pages.extensions

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FloatingToolbarDefaults.ScreenOffset
import androidx.compose.material3.FloatingToolbarDefaults.floatingToolbarVerticalNestedScroll
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.DragDropVertical
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Share03
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.export.DiceSerializer
import me.rerere.rikkihub.data.export.rememberExporter
import me.rerere.rikkihub.data.export.rememberImporter
import me.rerere.rikkihub.data.model.Dice
import me.rerere.rikkihub.data.model.DiceRules
import me.rerere.rikkihub.ui.components.message.dicePositionLabel
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.ExportDialog
import me.rerere.rikkihub.ui.components.ui.cardGroupItemShape
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.uuid.Uuid

/**
 * 骰子库：列表顺序就是优先级（拖右侧把手排序），每个骰子一个启用开关，点开进编辑页。
 * 底部工具栏导入、导出（可多选）、新建。
 */
@Composable
internal fun DiceTab(
    dice: List<Dice>,
    onUpdate: ((List<Dice>) -> List<Dice>) -> Unit,
    onOpen: (Dice) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    var showExportSelection by remember { mutableStateOf(false) }
    var showExportDestination by remember { mutableStateOf(false) }
    var exportDice by remember { mutableStateOf(emptyList<Dice>()) }
    // Keep the launcher and selection alive after the destination dialog closes.
    val exporter = rememberExporter(exportDice, DiceSerializer)
    val lazyListState = rememberLazyListState()
    val toaster = LocalToaster.current
    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
        onUpdate { list ->
            if (from.index in list.indices && to.index in list.indices) list.toMutableList().apply { add(to.index, removeAt(from.index)) }
            else list
        }
    }
    val importSuccessMsg = stringResource(R.string.export_import_success)
    val importFailedMsg = stringResource(R.string.export_import_failed)
    val importer = rememberImporter(DiceSerializer) { result ->
        result.onSuccess { imported ->
            onUpdate { DiceRules.appendImported(it, imported) }
            toaster.show(importSuccessMsg)
        }.onFailure { error ->
            toaster.show(importFailedMsg.format(error.message))
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .floatingToolbarVerticalNestedScroll(
                    expanded = expanded,
                    onExpand = { expanded = true },
                    onCollapse = { expanded = false },
                ),
            contentPadding = PaddingValues(AppSpacing.sm) + PaddingValues(bottom = 128.dp),
            state = lazyListState,
        ) {
            if (dice.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = stringResource(R.string.dice_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 48.dp, start = 24.dp, end = 24.dp),
                    )
                }
            } else {
                itemsIndexed(dice, key = { _, die -> die.id }) { index, die ->
                    ReorderableItem(state = reorderableState, key = die.id) {
                        DiceCard(
                            die = die,
                            shape = cardGroupItemShape(index, dice.size),
                            divider = index > 0,
                            dragHandle = { modifier ->
                                Box(modifier = modifier.size(40.dp).draggableHandle(), contentAlignment = Alignment.Center) {
                                    Icon(HugeIcons.DragDropVertical, stringResource(R.string.prompt_layout_drag), Modifier.size(18.dp))
                                }
                            },
                            onOpen = { onOpen(die) },
                            onDelete = { onUpdate { list -> list.filter { it.id != die.id } } },
                            onToggleEnabled = { enabled ->
                                onUpdate { list -> list.map { if (it.id == die.id) it.copy(enabled = enabled) else it } }
                            },
                        )
                    }
                }
            }
        }

        HorizontalFloatingToolbar(
            expanded = expanded,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .offset(y = -ScreenOffset),
            leadingContent = {
                IconButton(onClick = { importer.importFromFile() }) {
                    Icon(HugeIcons.FileImport, stringResource(R.string.dice_import))
                }
                IconButton(onClick = { showExportSelection = true }, enabled = dice.isNotEmpty()) {
                    Icon(HugeIcons.Share03, stringResource(R.string.export_title))
                }
            },
        ) {
            Button(
                onClick = {
                    val die = Dice()
                    onUpdate { it + die }
                    onOpen(die)
                },
                shape = MaterialTheme.shapes.medium,
            ) {
                Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(HugeIcons.Add01, null)
                    AnimatedVisibility(expanded) {
                        Row {
                            Spacer(modifier = Modifier.size(8.dp))
                            Text(stringResource(R.string.dice_add))
                        }
                    }
                }
            }
        }
    }

    if (showExportSelection) {
        DiceExportSelectionDialog(
            dice = dice,
            onDismiss = { showExportSelection = false },
            onConfirm = { selection ->
                exportDice = selection
                showExportSelection = false
                showExportDestination = true
            },
        )
    }
    if (showExportDestination) {
        ExportDialog(exporter = exporter, onDismiss = { showExportDestination = false })
    }
}

@Composable
private fun DiceCard(
    die: Dice,
    shape: Shape,
    divider: Boolean,
    dragHandle: @Composable (Modifier) -> Unit,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
) {
    val swipeState = rememberSwipeToDismissBoxState()
    val scope = rememberCoroutineScope()

    SwipeToDismissBox(
        state = swipeState,
        backgroundContent = {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { scope.launch { swipeState.reset() } }) {
                    Icon(HugeIcons.Cancel01, null)
                }
                FilledIconButton(onClick = {
                    scope.launch {
                        onDelete()
                        swipeState.reset()
                    }
                }) {
                    Icon(HugeIcons.Delete01, stringResource(R.string.prompt_page_delete))
                }
            }
        },
        enableDismissFromStartToEnd = false,
    ) {
        Card(shape = shape, colors = CardDefaults.cardColors(containerColor = CustomColors.listItemColors.containerColor)) {
            if (divider) CardGroupDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpen)
                    .padding(start = AppSpacing.sm, end = 4.dp, top = 6.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = die.name.ifEmpty { stringResource(R.string.dice_unnamed) },
                        style = MaterialTheme.typography.titleSmall,
                        color = if (die.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = listOf(
                            DiceRules.format(die.roll),
                            stringResource(dicePositionLabel(die.position)),
                            stringResource(R.string.dice_outcomes_count, die.outcomes.size),
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(checked = die.enabled, onCheckedChange = onToggleEnabled, modifier = Modifier.scale(0.86f))
                dragHandle(Modifier)
            }
        }
    }
}

@Composable
private fun DiceExportSelectionDialog(dice: List<Dice>, onDismiss: () -> Unit, onConfirm: (List<Dice>) -> Unit) {
    var selected by remember { mutableStateOf(dice.mapTo(HashSet()) { it.id }.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dice_export_title)) },
        text = {
            LazyColumn {
                itemsIndexed(dice, key = { _, die -> die.id }) { _, die ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selected = selected.toggled(die.id) },
                    ) {
                        Checkbox(checked = die.id in selected, onCheckedChange = { selected = selected.toggled(die.id) })
                        Text(die.name.ifEmpty { stringResource(R.string.dice_unnamed) }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(dice.filter { it.id in selected }) }, enabled = selected.isNotEmpty()) {
                Text(stringResource(R.string.export_title))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun Set<Uuid>.toggled(id: Uuid): Set<Uuid> = if (id in this) this - id else this + id

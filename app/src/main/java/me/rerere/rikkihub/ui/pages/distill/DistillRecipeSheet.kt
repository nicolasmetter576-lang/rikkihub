package me.rerere.rikkihub.ui.pages.distill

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillRecipeSummary
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle

/**
 * Dialog to save the current furnace as a new recipe or update the recipe it was loaded from.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillRecipeSaveDialog(
    originRecipe: DistillRecipeSummary?,
    defaultNewName: String,
    busy: Boolean,
    onConfirm: (name: String, updateRecipeId: String?, updateBaseRevision: Long?) -> Unit,
    onDismiss: () -> Unit,
) {
    var updateOrigin by remember(originRecipe?.id) { mutableStateOf(originRecipe != null) }
    var name by remember(originRecipe?.id, defaultNewName) {
        mutableStateOf(originRecipe?.name?.ifBlank { defaultNewName } ?: defaultNewName)
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.distill_recipe_save)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (originRecipe != null) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_recipe_update_origin, originRecipe.name),
                            selected = updateOrigin,
                            onClick = {
                                updateOrigin = true
                                name = originRecipe.name
                            },
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.distill_recipe_save_as_new),
                            selected = !updateOrigin,
                            onClick = {
                                updateOrigin = false
                                if (name == originRecipe.name) name = defaultNewName
                            },
                        )
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.distill_recipe_name_label)) },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("distill_recipe_name_input"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = name.trim().ifBlank { defaultNewName }
                    if (updateOrigin && originRecipe != null) {
                        onConfirm(trimmed, originRecipe.id, originRecipe.revision)
                    } else {
                        onConfirm(trimmed, null, null)
                    }
                },
                enabled = !busy && name.isNotBlank(),
            ) {
                Text(stringResource(R.string.distill_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(stringResource(R.string.distill_cancel))
            }
        },
    )
}

/**
 * Recipes library sheet: save, update, save-as-new, rename, duplicate, delete (undoable),
 * load into a fresh furnace, and hand off import/export to D's [RecipeFileSheet].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillRecipeSheet(
    recipes: List<DistillRecipeSummary>,
    canSaveCurrent: Boolean,
    busy: Boolean,
    onRequestSaveCurrent: () -> Unit,
    onLoadRecipe: (String) -> Unit,
    onRenameRecipe: (id: String, baseRevision: Long, newName: String) -> Unit,
    onDuplicateRecipe: (id: String, copyName: String) -> Unit,
    onDeleteRecipe: (DistillRecipeSummary) -> Unit,
    onOpenRecipeFile: (recipeId: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors = MaterialTheme.colorScheme
    var renamingTarget by remember { mutableStateOf<DistillRecipeSummary?>(null) }
    var duplicatingTarget by remember { mutableStateOf<DistillRecipeSummary?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs)
                    .testTag("distill_recipe_sheet"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_recipe_title),
                        style = MaterialTheme.typography.compactSheetTitle,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onOpenRecipeFile(null)
                        },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("distill_recipe_import_btn"),
                    ) {
                        Icon(HugeIcons.FileImport, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.distill_recipe_import), style = MaterialTheme.typography.labelSmall)
                    }
                    if (canSaveCurrent) {
                        FilledTonalButton(
                            onClick = onRequestSaveCurrent,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("distill_recipe_save_btn"),
                        ) {
                            Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.distill_recipe_save), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }

                if (recipes.isEmpty()) {
                    Text(
                        text = stringResource(R.string.distill_recipe_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        recipes.forEach { recipe ->
                            RecipeSummaryRow(
                                recipe = recipe,
                                busy = busy,
                                onLoad = { onLoadRecipe(recipe.id) },
                                onRename = { renamingTarget = recipe },
                                onDuplicate = { duplicatingTarget = recipe },
                                onExport = {
                                    onDismiss()
                                    onOpenRecipeFile(recipe.id)
                                },
                                onDelete = { onDeleteRecipe(recipe) },
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = AppSpacing.xs),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.distill_close))
                    }
                }
            }
        }
    }

    renamingTarget?.let { target ->
        var nextName by remember(target.id) { mutableStateOf(target.name) }
        AlertDialog(
            onDismissRequest = { renamingTarget = null },
            title = { Text(stringResource(R.string.distill_recipe_rename)) },
            text = {
                OutlinedTextField(
                    value = nextName,
                    onValueChange = { nextName = it },
                    label = { Text(stringResource(R.string.distill_recipe_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = nextName.trim()
                        if (trimmed.isNotEmpty()) {
                            onRenameRecipe(target.id, target.revision, trimmed)
                            renamingTarget = null
                        }
                    },
                    enabled = nextName.isNotBlank(),
                ) {
                    Text(stringResource(R.string.distill_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingTarget = null }) {
                    Text(stringResource(R.string.distill_cancel))
                }
            },
        )
    }

    duplicatingTarget?.let { target ->
        val defaultCopy = stringResource(R.string.distill_template_duplicate_name, target.name)
        var copyName by remember(target.id) { mutableStateOf(defaultCopy) }
        AlertDialog(
            onDismissRequest = { duplicatingTarget = null },
            title = { Text(stringResource(R.string.distill_recipe_duplicate)) },
            text = {
                OutlinedTextField(
                    value = copyName,
                    onValueChange = { copyName = it },
                    label = { Text(stringResource(R.string.distill_recipe_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = copyName.trim().ifBlank { defaultCopy }
                        onDuplicateRecipe(target.id, trimmed)
                        duplicatingTarget = null
                    },
                    enabled = copyName.isNotBlank(),
                ) {
                    Text(stringResource(R.string.distill_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { duplicatingTarget = null }) {
                    Text(stringResource(R.string.distill_cancel))
                }
            },
        )
    }
}

@Composable
private fun RecipeSummaryRow(
    recipe: DistillRecipeSummary,
    busy: Boolean,
    onLoad: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var menuExpanded by remember { mutableStateOf(false) }

    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.surfaceContainerLow,
        border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_recipe_row_${recipe.id}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !busy, onClick = onLoad)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = recipe.name.ifBlank { stringResource(R.string.distill_untitled) },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = buildString {
                    if (recipe.itemTitles.isNotEmpty()) {
                        append(recipe.itemTitles.joinToString("、"))
                    }
                    if (recipe.followCount > 0) {
                        if (isNotEmpty()) append(" · ")
                        append(stringResource(R.string.distill_recipe_follow_count, recipe.followCount))
                    }
                }
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            OutlinedButton(
                onClick = onLoad,
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.testTag("distill_recipe_load_${recipe.id}"),
            ) {
                Text(stringResource(R.string.distill_recipe_load), style = MaterialTheme.typography.labelMedium)
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(30.dp).testTag("distill_recipe_more_${recipe.id}"),
                ) {
                    Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options), modifier = Modifier.size(16.dp))
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.distill_recipe_rename)) },
                        leadingIcon = { Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.distill_recipe_duplicate)) },
                        leadingIcon = { Icon(HugeIcons.Copy01, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onDuplicate()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.distill_recipe_export)) },
                        leadingIcon = { Icon(HugeIcons.Download01, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onExport()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(R.string.distill_recipe_delete),
                                color = colors.error,
                            )
                        },
                        leadingIcon = { Icon(HugeIcons.Delete01, null, tint = colors.error, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlockConflict
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle

/**
 * Side-by-side / three-way draft conflict sheet displayed when another client (e.g. Web UI)
 * edited the same block(s) concurrently while non-conflicting blocks were already merged.
 */
@Composable
internal fun EditorConflictSheet(
    conflictState: EditorConflictState,
    busy: Boolean,
    onKeepMine: () -> Unit,
    onKeepLatest: () -> Unit,
    onSaveAsCopy: () -> Unit,
    onCopyText: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val conflicts = conflictState.result.blockConflicts
    val hasOrderConflict = conflictState.result.fieldConflicts.any { it.field == "blockOrder" }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.84f)
                .navigationBarsPadding()
                .imePadding()
                .testTag("distill_editor_conflict_sheet"),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Alert02,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(19.dp),
                )
                Text(
                    text = stringResource(R.string.distill_conflict_title),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
            }

            Text(
                text = stringResource(R.string.distill_conflict_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = 4.dp),
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(conflicts, key = { it.blockId }) { conflict ->
                    EditorConflictBlockCard(
                        conflict = conflict,
                        onCopyText = onCopyText,
                    )
                }
                if (hasOrderConflict) {
                    item("block_order_conflict") {
                        EditorOrderConflictCard(
                            conflictState = conflictState,
                            onCopyText = onCopyText,
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onSaveAsCopy,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("distill_conflict_save_copy"),
                ) {
                    Text(stringResource(R.string.distill_conflict_save_copy))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onKeepLatest,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).testTag("distill_conflict_keep_latest"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_conflict_keep_latest),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Button(
                        onClick = onKeepMine,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).testTag("distill_conflict_keep_mine"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_conflict_keep_mine),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EditorConflictBlockCard(
    conflict: DistillBlockConflict,
    onCopyText: (String) -> Unit,
) {
    val shape = MaterialTheme.shapes.medium
    val refBlock = conflict.proposedBlock ?: conflict.currentBlock ?: conflict.baseBlock
    val fallback = distillBuiltInBlockLabelRes(refBlock?.key)?.let { stringResource(it) }.orEmpty()
    val unnamed = stringResource(R.string.distill_candidate_unnamed_block)
    val title = refBlock?.title?.ifBlank { fallback }?.ifBlank { unnamed } ?: unnamed

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .border(0.65.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), shape),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            conflict.baseBlock?.let { base ->
                ConflictVersionSnippet(
                    label = stringResource(R.string.distill_editor_conflict_base),
                    text = base.content,
                    accent = false,
                    onCopy = { if (base.content.isNotEmpty()) onCopyText(base.content) },
                )
            }
            conflict.currentBlock?.let { current ->
                ConflictVersionSnippet(
                    label = stringResource(R.string.distill_editor_conflict_current),
                    text = current.content,
                    accent = true,
                    onCopy = { if (current.content.isNotEmpty()) onCopyText(current.content) },
                )
            }
            conflict.proposedBlock?.let { proposed ->
                ConflictVersionSnippet(
                    label = stringResource(R.string.distill_editor_conflict_proposed),
                    text = proposed.content,
                    accent = true,
                    onCopy = { if (proposed.content.isNotEmpty()) onCopyText(proposed.content) },
                )
            }
        }
    }
}

@Composable
private fun EditorOrderConflictCard(
    conflictState: EditorConflictState,
    onCopyText: (String) -> Unit,
) {
    val shape = MaterialTheme.shapes.medium
    val unnamed = stringResource(R.string.distill_candidate_unnamed_block)
    val baseOrderText = conflictState.baseBlocks.joinToString(" · ") { it.title.ifBlank { unnamed } }
    val currentOrderText = conflictState.result.style.blocks.joinToString(" · ") { it.title.ifBlank { unnamed } }
    val proposedOrderText = conflictState.proposedBlocks.joinToString(" · ") { it.title.ifBlank { unnamed } }

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .border(0.65.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), shape),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_sort_manual),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            ConflictVersionSnippet(
                label = stringResource(R.string.distill_editor_conflict_base),
                text = baseOrderText,
                accent = false,
                onCopy = { if (baseOrderText.isNotEmpty()) onCopyText(baseOrderText) },
            )
            ConflictVersionSnippet(
                label = stringResource(R.string.distill_editor_conflict_current),
                text = currentOrderText,
                accent = true,
                onCopy = { if (currentOrderText.isNotEmpty()) onCopyText(currentOrderText) },
            )
            ConflictVersionSnippet(
                label = stringResource(R.string.distill_editor_conflict_proposed),
                text = proposedOrderText,
                accent = true,
                onCopy = { if (proposedOrderText.isNotEmpty()) onCopyText(proposedOrderText) },
            )
        }
    }
}

@Composable
private fun ConflictVersionSnippet(
    label: String,
    text: String,
    accent: Boolean,
    onCopy: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (accent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = if (accent) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier.weight(1f),
            )
            if (text.isNotEmpty()) {
                TextButton(
                    onClick = onCopy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.size(width = 52.dp, height = 32.dp),
                ) {
                    Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(14.dp))
                }
            }
        }
        SelectionContainer {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                    .padding(8.dp),
            ) {
                Text(
                    text = text.ifEmpty { "—" },
                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

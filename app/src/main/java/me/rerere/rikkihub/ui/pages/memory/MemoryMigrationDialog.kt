package me.rerere.rikkihub.ui.pages.memory

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Checkbox
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.repository.MemoryConflictStrategy
import me.rerere.rikkihub.data.repository.MemoryMigrationPreview
import me.rerere.rikkihub.ui.components.ui.AlertDialog

/**
 * 私有记忆 → 全局记忆的安全迁移确认弹窗：
 * 展示新增/相同/冲突预检清单、冲突处理策略（合并/跳过/覆盖）、48KB 超限告警与做梦进度同步勾选项。
 */
@Composable
internal fun MemoryMigrationDialog(
    sourceName: String,
    preview: MemoryMigrationPreview?,
    loading: Boolean,
    migrating: Boolean,
    dreamRunning: Boolean,
    showSyncMarksOption: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (strategy: MemoryConflictStrategy, syncMarks: Boolean) -> Unit,
) {
    // 预览刷新后保留已选的做法，弹窗关闭时一并清掉
    var strategy by remember { mutableStateOf(MemoryConflictStrategy.MERGE) }
    var syncMarks by remember { mutableStateOf(showSyncMarksOption) }
    var showAllConflicts by remember { mutableStateOf(false) }

    val scrollState = rememberScrollState()

    LaunchedEffect(strategy) {
        if (preview != null && strategy == MemoryConflictStrategy.SKIP && preview.newPaths.isEmpty()) {
            syncMarks = false
        }
    }

    LaunchedEffect(preview) {
        scrollState.scrollTo(0)
    }

    val oversizedOnMerge = remember(preview) {
        preview?.conflicts?.filter { it.mergeExceedsLimit }?.map { it.path }.orEmpty()
    }
    val changesConflict = when (strategy) {
        MemoryConflictStrategy.MERGE -> preview?.conflicts.orEmpty().any { it.mergeChanges }
        MemoryConflictStrategy.OVERWRITE -> preview?.conflicts.orEmpty().isNotEmpty()
        MemoryConflictStrategy.SKIP -> false
    }
    val hasWork = preview != null && (
        preview.newPaths.isNotEmpty() ||
            changesConflict ||
            (showSyncMarksOption && syncMarks && preview.sourceCount > 0)
        )

    AlertDialog(
        onDismissRequest = { if (!migrating) onDismiss() },
        title = { Text(stringResource(R.string.memory_migrate_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.memory_migrate_dialog_source, sourceName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (dreamRunning) {
                    Text(
                        text = stringResource(R.string.memory_migrate_dream_running),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                when {
                    loading || preview == null -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ContainedLoadingIndicator(modifier = Modifier.size(24.dp))
                            Text(stringResource(R.string.memory_migrate_preview_loading))
                        }
                    }

                    preview.sourceCount == 0 -> {
                        Text(
                            text = stringResource(R.string.memory_migrate_empty_source),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    else -> {
                        if (preview.changedPaths.isNotEmpty()) {
                            MigrationChangedNotice(preview)
                        }

                        Text(
                            text = stringResource(
                                R.string.memory_migrate_preview_summary,
                                preview.sourceCount,
                                preview.newPaths.size,
                                preview.identicalPaths.size,
                                preview.conflicts.size,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )

                        if (preview.conflicts.isNotEmpty()) {
                            val shown = if (showAllConflicts) preview.conflicts else preview.conflicts.take(6)
                            val shownPaths = shown.joinToString("\n") { "• ${it.path}" }
                            Text(
                                text = stringResource(R.string.memory_migrate_conflicts_header, shownPaths),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (preview.conflicts.size > 6) {
                                TextButton(onClick = { showAllConflicts = !showAllConflicts }) {
                                    Text(
                                        if (showAllConflicts) stringResource(R.string.memory_migrate_show_less)
                                        else stringResource(R.string.memory_migrate_show_all, preview.conflicts.size)
                                    )
                                }
                            }

                            ConflictOptionRow(
                                selected = strategy == MemoryConflictStrategy.MERGE,
                                title = stringResource(R.string.memory_migrate_strategy_merge),
                                description = stringResource(R.string.memory_migrate_strategy_merge_desc),
                                onClick = { strategy = MemoryConflictStrategy.MERGE },
                            )
                            if (strategy == MemoryConflictStrategy.MERGE && oversizedOnMerge.isNotEmpty()) {
                                Text(
                                    text = stringResource(
                                        R.string.memory_migrate_merge_oversized_warn,
                                        oversizedOnMerge.joinToString(", "),
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(start = 36.dp),
                                )
                            }

                            ConflictOptionRow(
                                selected = strategy == MemoryConflictStrategy.SKIP,
                                title = stringResource(R.string.memory_migrate_strategy_skip),
                                description = stringResource(R.string.memory_migrate_strategy_skip_desc),
                                onClick = { strategy = MemoryConflictStrategy.SKIP },
                            )

                            ConflictOptionRow(
                                selected = strategy == MemoryConflictStrategy.OVERWRITE,
                                title = stringResource(R.string.memory_migrate_strategy_overwrite),
                                description = stringResource(R.string.memory_migrate_strategy_overwrite_desc),
                                destructive = true,
                                onClick = { strategy = MemoryConflictStrategy.OVERWRITE },
                            )
                        } else if (!preview.hasActionableChanges) {
                            Text(
                                text = stringResource(R.string.memory_migrate_already_synced),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline,
                            )
                        }

                        if (showSyncMarksOption) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { syncMarks = !syncMarks }
                                    .padding(top = 4.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Checkbox(
                                    checked = syncMarks,
                                    onCheckedChange = { syncMarks = it },
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = stringResource(R.string.memory_migrate_sync_marks),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Text(
                                        text = stringResource(R.string.memory_migrate_sync_marks_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        Text(
                            text = stringResource(R.string.memory_migrate_preserve_source_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !loading && !migrating && !dreamRunning && hasWork,
                onClick = { onConfirm(strategy, showSyncMarksOption && syncMarks) },
            ) {
                Text(stringResource(R.string.memory_migrate_confirm))
            }
        },
        dismissButton = {
            TextButton(enabled = !migrating, onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun MigrationChangedNotice(preview: MemoryMigrationPreview) {
    val (deleted, conflicts) = preview.changedPaths.partition { it in preview.newPaths }
    Column(
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.memory_migrate_changed_notice),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
        listOf(
            R.string.memory_migrate_changed_conflicts to conflicts,
            R.string.memory_migrate_changed_deleted to deleted,
        ).forEach { (label, paths) ->
            if (paths.isNotEmpty()) {
                Text(
                    text = stringResource(label, paths.joinToString("\n") { "• $it" }),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ConflictOptionRow(
    selected: Boolean,
    title: String,
    description: String,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = if (destructive && selected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = if (destructive && selected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

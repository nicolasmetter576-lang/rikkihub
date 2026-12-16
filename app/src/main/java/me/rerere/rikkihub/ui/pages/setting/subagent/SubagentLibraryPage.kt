package me.rerere.rikkihub.ui.pages.setting.subagent

import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.pages.setting.SettingSearchField
import androidx.activity.compose.BackHandler
import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.text.style.TextOverflow
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.MoreVertical
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.ui.draw.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import me.rerere.rikkihub.utils.moveByKey
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyGridState
import me.rerere.rikkihub.ui.pages.extensions.workspace.specialistCapabilitiesText
import androidx.compose.foundation.text.selection.SelectionContainer
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.context.ConfirmDetailExit
import me.rerere.rikkihub.data.ai.tools.SpecialistCategory
import me.rerere.rikkihub.data.ai.tools.SpecialistPresets
import me.rerere.rikkihub.data.ai.tools.SubagentPresetModelSelection
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.extensions.workspace.SpecialistAccessSummary
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceSubagentPresetEditor
import me.rerere.rikkihub.ui.pages.extensions.workspace.specialistCategoryName
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceSubagentPresetKnownModelUnavailable
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceSubagentPresetModelSelectionLabel
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceSubagentPresetReasoningLabel
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import me.rerere.rikkihub.ui.theme.AppSpacing

@Composable
fun SubagentLibraryPage(presetId: String? = null, vm: SubagentLibraryVM = koinViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    var handledInitial by rememberSaveable(presetId) { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<WorkspaceSubagentPreset?>(null) }
    var reset by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf<SpecialistCategory?>(null) }
    val grid = rememberLazyGridState()
    val haptic = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val presets = remember(state.presets) { state.presets.orEmpty().sortedWith(compareBy({ it.sortOrder }, { it.key })) }
    val canCreate = !state.corrupt && !state.loading && !state.busy && state.presets != null &&
        presets.size < SUBAGENT_LIBRARY_UI_LIMIT && state.error != R.string.subagent_library_page_load_failed
    val visible = remember(presets, filter, query) {
        presets.filter { (filter == null || filter == it.category) && it.matchesQuery(query) }.groupBy { it.category }
    }
    var dragOrder by remember(presets, filter, query) { mutableStateOf<List<WorkspaceSubagentPreset>>(emptyList()) }
    val reorder = rememberReorderableLazyGridState(grid) { from, to ->
        dragOrder = dragOrder.moveByKey({ it.id }, from.key, to.key)
    }
    val missing = remember(presets) { SpecialistPresets.missing(presets, upgrading = false) }
    val conflicts = missing.filter { role -> presets.any { it.key == role.key || it.id == role.id } }
    val assignments = remember(state.workspaces, presets) {
        presets.associate { it.id to subagentLibraryWorkspaceIds(it.id, state.workspaces) }
    }
    LaunchedEffect(state.loading, state.presets, presetId) {
        if (!handledInitial && !state.loading && state.presets != null) {
            handledInitial = true
            presetId?.let { id -> state.presets?.firstOrNull { it.id == id }?.let { vm.edit(it) } }
        }
    }
    LaunchedEffect(filter, query) {
        if (grid.firstVisibleItemIndex > 0) grid.scrollToItem(0)
    }
    var searching by rememberSaveable { mutableStateOf(false) }
    val closeSearch = { query = ""; searching = false }
    BackHandler(enabled = searching && state.draft == null, onBack = closeSearch)
    if (state.draft == null) Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    if (searching) SettingSearchField(query, { query = it }, stringResource(R.string.specialist_search))
                    else Text(stringResource(R.string.subagent_library_page_title), style = MaterialTheme.typography.titleMediumEmphasized)
                },
                navigationIcon = { BackButton(onClick = if (searching) closeSearch else null) },
                actions = {
                    if (!searching) Text("${presets.size} / $SUBAGENT_LIBRARY_UI_LIMIT", style = MaterialTheme.typography.labelMedium)
                    IconButton(onClick = { if (searching) closeSearch() else searching = true }) {
                        if (searching) Icon(HugeIcons.Cancel01, stringResource(R.string.setting_page_search_clear))
                        else GlyphIcon(Glyphs.Find, stringResource(R.string.specialist_search))
                    }
                    IconButton(onClick = { vm.edit() }, enabled = canCreate) {
                        Icon(HugeIcons.Add01, stringResource(R.string.specialist_new))
                    }
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { padding ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(2), state = grid, modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(AppSpacing.sm),
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                    if (state.loading || state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    LibraryError(state, vm::dismissError)
                    if (!state.loading && state.error == R.string.subagent_library_page_load_failed) {
                        Button(onClick = vm::reload, shape = MaterialTheme.shapes.medium) { Text(stringResource(R.string.subagent_library_page_retry)) }
                    }
                    if (state.corrupt) {
                        Text(stringResource(R.string.subagent_library_page_corrupt), color = MaterialTheme.colorScheme.error)
                        Button(onClick = { reset = true }, enabled = !state.busy, shape = MaterialTheme.shapes.medium) {
                            Text(stringResource(R.string.workspace_subagent_preset_repair))
                        }
                    } else {
                        if (state.presets != null && missing.isNotEmpty()) {
                            Text(stringResource(R.string.specialist_missing, missing.joinToString { it.key }),
                                style = MaterialTheme.typography.bodySmall)
                            if (conflicts.isNotEmpty()) Text(stringResource(R.string.specialist_conflicts, conflicts.joinToString { it.key }),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { vm.fillMissing(presets) }, enabled = canCreate && missing.size > conflicts.size) {
                                Text(stringResource(R.string.specialist_restore))
                            }
                        }
                        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                            Row(
                                Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                            ) {
                                FilterChip(selected = filter == null, onClick = { filter = null },
                                    label = { Text(stringResource(R.string.specialist_all)) })
                                SpecialistCategory.entries.forEach { category ->
                                    FilterChip(selected = filter == category, onClick = { filter = category },
                                        label = { Text(specialistCategoryName(category)) })
                                }
                            }
                        }
                        if (presets.isNotEmpty() && visible.isEmpty()) {
                            Text(stringResource(R.string.specialist_no_matches))
                        }
                        if (state.presets.orEmpty().size >= SUBAGENT_LIBRARY_UI_LIMIT) {
                            Text(stringResource(R.string.subagent_library_page_limit), style = MaterialTheme.typography.bodySmall)
                        }
                        if (!state.loading && state.presets?.isEmpty() == true) Text(stringResource(R.string.subagent_library_page_empty))
                    }
                }
            }
            if (!state.corrupt) for (category in SpecialistCategory.entries) {
                val group = dragOrder.takeIf { it.firstOrNull()?.category == category } ?: visible[category] ?: continue
                if (filter == null) item(key = "group_$category", span = { GridItemSpan(maxLineSpan) }) {
                    Text(specialistCategoryName(category), Modifier.padding(horizontal = AppSpacing.xxs),
                        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                }
                itemsIndexed(group, key = { _, preset -> preset.id }) { index, preset ->
                    val enabled = !state.busy && state.error != R.string.subagent_library_page_load_failed
                    var showMenu by remember { mutableStateOf(false) }
                    ReorderableItem(
                        state = reorder, key = preset.id,
                        enabled = dragOrder.isEmpty() || dragOrder.first().category == category,
                    ) { dragging ->
                        Card(
                            onClick = { vm.edit(preset) }, enabled = enabled,
                            modifier = Modifier.fillMaxWidth()
                                .scale(if (dragging) 0.95f else 1f)
                                .longPressDraggableHandle(
                                    enabled = enabled && group.size > 1,
                                    onDragStarted = {
                                        dragOrder = group
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                    },
                                    onDragStopped = {
                                        vm.reorder(presets, dragOrder)
                                        dragOrder = emptyList()
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    },
                                ),
                            shape = MaterialTheme.shapes.medium, colors = CustomColors.cardColorsOnSurfaceContainer,
                        ) {
                            Column(Modifier.padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(preset.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Box {
                                        IconButton(onClick = { showMenu = true }, enabled = enabled) {
                                            Icon(HugeIcons.MoreVertical, stringResource(R.string.specialist_more))
                                        }
                                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                            DropdownMenuItem(text = { Text(stringResource(R.string.workspace_subagent_preset_clone)) },
                                                enabled = presets.size < SUBAGENT_LIBRARY_UI_LIMIT, onClick = {
                                                    showMenu = false
                                                    vm.edit(preset, clone = true)
                                                })
                                            for (offset in listOf(-1, 1)) {
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(if (offset < 0) R.string.workspace_subagent_preset_up else R.string.workspace_subagent_preset_down)) },
                                                    enabled = index + offset in group.indices,
                                                    onClick = {
                                                        showMenu = false
                                                        vm.reorder(presets, group.moveByKey({ it.id }, preset.id, group[index + offset].id))
                                                    },
                                                )
                                            }
                                            DropdownMenuItem(text = { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) },
                                                onClick = {
                                                    showMenu = false
                                                    deleting = preset
                                                })
                                        }
                                    }
                                }
                                Text(preset.description, style = MaterialTheme.typography.bodySmall,
                                    minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (preset.builtinKind != null || !assignments[preset.id].isNullOrEmpty()) {
                                    Text(
                                        if (preset.builtinKind != null) stringResource(R.string.specialist_system)
                                        else stringResource(R.string.subagent_library_page_assignment_count, assignments[preset.id].orEmpty().size),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                if (workspaceSubagentPresetKnownModelUnavailable(settings, preset, null)) {
                                    Text(stringResource(R.string.specialist_unavailable), style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error)
                                }
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        specialistCapabilitiesText(preset.capabilities).replace(" · ", "\u00a0· "),
                                        Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    val label = stringResource(R.string.specialist_enabled, preset.name)
                                    Switch(checked = preset.enabled, enabled = enabled,
                                        modifier = Modifier.semantics { contentDescription = label },
                                        onCheckedChange = { vm.setEnabled(preset, it) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    state.draft?.let { draft ->
        val changed = draft.role != draft.originalRole || draft.workspaceIds != draft.originalWorkspaceIds
        ConfirmDetailExit(
            dirty = { changed },
            discard = vm::dismissDraft,
            busy = { vm.state.value.busy },
        )
        val blocked = draft.workspaceIds.any { id -> state.workspaces.firstOrNull { it.id == id }
            ?.let { subagentBindingBlock(draft.role.preset, it) != null } != false }
        WorkspaceSubagentPresetEditor(
            draft = draft.role, conflict = draft.conflict, busy = state.busy,
            corrupt = state.corrupt || state.presets == null, workspace = null, presets = state.presets,
            onChange = vm::updateRole, onSave = vm::save, onDismiss = vm::dismissDraft,
            hasChanges = changed,
            global = true, saveBlocked = blocked || state.loading || state.error == R.string.subagent_library_page_load_failed,
            extraContent = {
                Text(stringResource(R.string.subagent_library_page_notice), style = MaterialTheme.typography.bodySmall)
                LibraryError(state, vm::dismissError)
                if (!state.loading && state.error == R.string.subagent_library_page_load_failed) {
                    TextButton(onClick = vm::reload) { Text(stringResource(R.string.subagent_library_page_retry)) }
                }
                if (draft.conflict) {
                    Text(stringResource(R.string.subagent_library_page_rebase_notice), style = MaterialTheme.typography.bodySmall)
                    val latest = state.presets?.firstOrNull { it.id == draft.role.preset.id }
                    if (latest != null) {
                        Text(stringResource(R.string.subagent_library_page_latest_saved), style = MaterialTheme.typography.titleSmall)
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("${latest.name} (${latest.key}) · v${latest.version}")
                                Text(latest.description)
                                SpecialistAccessSummary(latest)
                                Text(latest.systemPrompt)
                                Text(stringResource(R.string.workspace_subagent_preset_model) + ": " +
                                    workspaceSubagentPresetModelSelectionLabel(latest.modelSelection) + latest.modelId?.let { " ($it)" }.orEmpty())
                                Text(stringResource(R.string.workspace_subagent_preset_temperature) + ": " + latest.generationConfig.temperature?.toString().orEmpty())
                                Text(stringResource(R.string.workspace_subagent_preset_top_p) + ": " + latest.generationConfig.topP?.toString().orEmpty())
                                Text(stringResource(R.string.workspace_subagent_preset_max_tokens) + ": " + latest.generationConfig.maxTokens?.toString().orEmpty())
                                Text(stringResource(R.string.workspace_subagent_preset_reasoning) + ": " + workspaceSubagentPresetReasoningLabel(latest.generationConfig.reasoningLevel))
                                Text(stringResource(R.string.workspace_subagent_preset_accept_context) + ": " +
                                    stringResource(if (latest.acceptContext) R.string.workspace_subagent_preset_enabled else R.string.workspace_subagent_preset_disabled))
                                Text(stringResource(R.string.workspace_subagent_preset_max_steps) + ": ${latest.maxSteps}")
                                Text(stringResource(if (latest.enabled) R.string.subagent_library_page_global_enabled else R.string.subagent_library_page_globally_disabled))
                            }
                        }
                        val assignedNames = state.workspaces.filter {
                            it.id in subagentLibraryWorkspaceIds(latest.id, state.workspaces)
                        }.joinToString { it.name }
                        Text(stringResource(R.string.subagent_library_page_current_assignments, assignedNames), style = MaterialTheme.typography.bodySmall)
                    }
                    val canRebase = draft.role.expectedVersion == null || latest != null
                    TextButton(onClick = vm::keepDraftAgainstLatest, enabled = !state.busy && !state.corrupt && !state.loading &&
                        state.error != R.string.subagent_library_page_load_failed && canRebase) {
                        Text(stringResource(R.string.subagent_library_page_keep_draft))
                    }
                }
                if (draft.role.preset.builtinKind != null) return@WorkspaceSubagentPresetEditor
                var advanced by remember(draft.role.preset.id) { mutableStateOf(false) }
                TextButton(onClick = { advanced = !advanced }) {
                    Text(stringResource(R.string.dispatch_advanced) + " · " +
                        stringResource(R.string.subagent_library_page_assignment_count, draft.workspaceIds.size))
                }
                if (!advanced && !blocked) return@WorkspaceSubagentPresetEditor
                Text(stringResource(R.string.dispatch_advanced_hint), style = MaterialTheme.typography.bodySmall)
                state.workspaces.forEach { workspace ->
                    val selected = workspace.id in draft.workspaceIds
                    val reason = subagentBindingBlock(draft.role.preset, workspace)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = selected, onCheckedChange = { vm.selectWorkspace(workspace.id, it) },
                            modifier = Modifier.semantics { contentDescription = workspace.name },
                            enabled = !state.busy && (selected || reason == null))
                        Column(Modifier.weight(1f)) {
                            Text(workspace.name)
                            if (selected && reason == null) {
                                SpecialistAccessSummary(draft.role.preset, workspace)
                                if (draft.role.preset.modelSelection == SubagentPresetModelSelection.WORKSPACE_DEFAULT &&
                                    workspaceSubagentPresetKnownModelUnavailable(settings, draft.role.preset, workspace)
                                ) Text(stringResource(R.string.workspace_subagent_preset_model_unavailable, workspace.subagentModelId.orEmpty()),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                            if (reason != null) Text(stringResource(subagentBindingBlockResource(reason)),
                                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                draft.workspaceIds.filter { id -> state.workspaces.none { it.id == id } }.forEach { id ->
                    val label = stringResource(R.string.subagent_library_page_missing_workspace, id)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = true, onCheckedChange = { vm.selectWorkspace(id, false) },
                            modifier = Modifier.semantics { contentDescription = label }, enabled = !state.busy)
                        Text(label, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                    }
                }
                if (blocked) Text(stringResource(R.string.subagent_library_page_assignment_blocked), color = MaterialTheme.colorScheme.error)
            },
        )
    }
    deleting?.let { preset ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.common_delete)) },
            text = { Text(stringResource(R.string.subagent_library_page_delete_confirm, preset.name)) },
            confirmButton = { TextButton(onClick = { deleting = null; vm.delete(preset) }, enabled = !state.busy) { Text(stringResource(R.string.common_confirm)) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.common_cancel)) } })
    }
    if (reset) AlertDialog(onDismissRequest = { reset = false },
        title = { Text(stringResource(R.string.workspace_subagent_preset_repair)) },
        text = { Text(stringResource(R.string.subagent_library_page_reset_confirm)) },
        confirmButton = { TextButton(onClick = { reset = false; vm.reset() }, enabled = !state.busy) { Text(stringResource(R.string.common_confirm)) } },
        dismissButton = { TextButton(onClick = { reset = false }) { Text(stringResource(R.string.common_cancel)) } })
}

private fun WorkspaceSubagentPreset.matchesQuery(query: String): Boolean =
    query.isBlank() || listOf(name, key, description).any { it.contains(query.trim(), ignoreCase = true) }

@Composable
private fun LibraryError(state: SubagentLibraryUiState, onDismiss: () -> Unit) {
    state.error?.let { error ->
        Text(stringResource(error) + state.errorDetail?.let { "\n$it" }.orEmpty(), color = MaterialTheme.colorScheme.error)
        if (error != R.string.subagent_library_page_load_failed) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_confirm)) }
        }
    }
}

fun subagentBindingBlockResource(reason: SubagentBindingBlock): Int = when (reason) {
    SubagentBindingBlock.CORRUPT -> R.string.workspace_subagent_preset_corrupt
    SubagentBindingBlock.KEY_CONFLICT -> R.string.subagent_library_page_key_conflict
    SubagentBindingBlock.LIMIT -> R.string.workspace_subagent_preset_limit
}

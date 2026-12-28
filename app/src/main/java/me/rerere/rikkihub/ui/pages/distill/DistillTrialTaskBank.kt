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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.MinusSign
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.PlusSign
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillTrialGenerate
import me.rerere.rikkihub.data.distill.DistillTrialTask
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.composerSurface
import kotlin.uuid.Uuid

internal enum class TrialTaskEditorKind {
    NEW_LIBRARY,
    EDIT_ORIGINAL,
    NEW_TEMP,
    EDIT_TEMP,
}

internal data class TrialTaskEditorRequest(
    val kind: TrialTaskEditorKind,
    val task: DistillTrialTask,
)

private enum class TaskBankScope {
    GLOBAL,
    STYLE,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillTrialTaskBankSection(
    styleId: String,
    tasks: List<DistillTrialTask>,
    selectedQuestions: List<SelectedTrialQuestion>,
    busy: Boolean,
    onToggleSelect: (DistillTrialTask) -> Unit,
    onRemoveSelected: (String) -> Unit,
    onNewTask: (scopeStyleId: String?) -> Unit,
    onNewTempTask: () -> Unit,
    onEditOriginal: (DistillTrialTask) -> Unit,
    onEditForRun: (DistillTrialTask) -> Unit,
    onDuplicateTask: (DistillTrialTask) -> Unit,
    onMoveTask: (DistillTrialTask, targetStyleId: String?) -> Unit,
    onResetBuiltIn: (DistillTrialTask) -> Unit,
    onDeleteTask: (DistillTrialTask) -> Unit,
    onRestoreTask: (DistillTrialTask) -> Unit,
    onOpenAiGenerate: () -> Unit,
    onGoToTrialSetup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var scope by remember { mutableStateOf(TaskBankScope.GLOBAL) }
    var modeFilter by remember { mutableStateOf<String?>(null) }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showHidden by remember { mutableStateOf(false) }
    var checklistExpanded by remember { mutableStateOf(true) }

    val selectedMap = remember(selectedQuestions) {
        selectedQuestions.associateBy { it.task.id }
    }

    val scopeTasks = remember(tasks, scope, styleId) {
        tasks.filter { task ->
            when (scope) {
                TaskBankScope.GLOBAL -> task.styleId == null
                TaskBankScope.STYLE -> task.styleId == styleId
            }
        }
    }
    val hiddenCount = remember(scopeTasks) { scopeTasks.count { it.deleted } }
    val visibleTasks = remember(scopeTasks, modeFilter, searchQuery, showHidden) {
        val q = searchQuery.trim().lowercase()
        scopeTasks.filter { task ->
            if (!showHidden && task.deleted) return@filter false
            if (modeFilter != null && task.mode != modeFilter) return@filter false
            if (q.isNotEmpty()) {
                val hay = "${task.title}\n${task.prompt}\n${task.material}\n${task.focus}".lowercase()
                if (q !in hay) return@filter false
            }
            true
        }
    }

    val scrollCollapse = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (consumed.y < -6f) checklistExpanded = false
                else if (consumed.y > 6f) checklistExpanded = true
                return Offset.Zero
            }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // 32dp segmented scope bar + clearly labeled AI Generate button + search + new
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = colors.surfaceContainerLow,
                        border = BorderStroke(0.65.dp, colors.outlineVariant.copy(alpha = 0.55f)),
                        modifier = Modifier.weight(1f).height(32.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize().padding(2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            listOf(
                                TaskBankScope.GLOBAL to R.string.distill_trial_bank_global,
                                TaskBankScope.STYLE to R.string.distill_trial_bank_style,
                            ).forEach { (itemScope, labelRes) ->
                                val selected = scope == itemScope
                                Surface(
                                    onClick = { scope = itemScope },
                                    shape = MaterialTheme.shapes.extraSmall,
                                    color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
                                    contentColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxSize()
                                        .testTag(
                                            if (itemScope == TaskBankScope.GLOBAL) "distill_trial_bank_global"
                                            else "distill_trial_bank_style",
                                        ),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = stringResource(labelRes),
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    FilledTonalButton(
                        onClick = onOpenAiGenerate,
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp).testTag("distill_trial_task_open_ai_gen"),
                    ) {
                        Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.distill_trial_ai_generate),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }
                    IconButton(
                        onClick = {
                            if (searchOpen) {
                                searchQuery = ""
                                searchOpen = false
                            } else {
                                searchOpen = true
                            }
                        },
                        modifier = Modifier.size(32.dp).testTag("distill_trial_task_search_toggle"),
                    ) {
                        Icon(
                            if (searchOpen) HugeIcons.Cancel01 else HugeIcons.Search01,
                            stringResource(R.string.distill_trial_task_search_hint),
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    IconButton(
                        onClick = { onNewTask(if (scope == TaskBankScope.STYLE) styleId else null) },
                        modifier = Modifier.size(32.dp).testTag("distill_trial_task_new_btn"),
                    ) {
                        Icon(
                            HugeIcons.Add01,
                            stringResource(R.string.distill_trial_task_new),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                if (searchOpen) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(stringResource(R.string.distill_trial_task_search_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("distill_trial_task_search_input"),
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_trial_mode_all),
                        selected = modeFilter == null,
                        onClick = { modeFilter = null },
                    )
                    DistillTrialTaskMode.entries.forEach { mode ->
                        CliChoiceChip(
                            label = stringResource(distillTrialModeLabelRes(mode.wireValue)),
                            selected = modeFilter == mode.wireValue,
                            onClick = { modeFilter = mode.wireValue },
                        )
                    }
                    if (hiddenCount > 0) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_trial_task_show_hidden, hiddenCount),
                            selected = showHidden,
                            onClick = { showHidden = !showHidden },
                        )
                    }
                }
            }
        }

        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))

        // Task list
        if (visibleTasks.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(AppSpacing.lg),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_trial_task_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onOpenAiGenerate) {
                            Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(stringResource(R.string.distill_trial_ai_generate))
                        }
                        FilledTonalButton(onClick = { onNewTask(if (scope == TaskBankScope.STYLE) styleId else null) }) {
                            Icon(HugeIcons.Add01, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(stringResource(R.string.distill_trial_task_new))
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(scrollCollapse),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) {
                itemsIndexed(visibleTasks, key = { _, t -> t.id }) { idx, task ->
                    if (idx > 0) {
                        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.45f))
                    }
                    val selectedEntry = selectedMap[task.id]
                    TaskBankRow(
                        task = task,
                        index = idx,
                        isSelected = selectedEntry != null,
                        isCustomizedForRun = selectedEntry?.customizedForRun == true,
                        styleId = styleId,
                        busy = busy,
                        onToggleSelect = { if (!task.deleted) onToggleSelect(task) },
                        onEditOriginal = { onEditOriginal(task) },
                        onEditForRun = { onEditForRun(selectedEntry?.task ?: task) },
                        onDuplicate = { onDuplicateTask(task) },
                        onMove = { target -> onMoveTask(task, target) },
                        onResetBuiltIn = { onResetBuiltIn(task) },
                        onDelete = { onDeleteTask(task) },
                        onRestore = { onRestoreTask(task) },
                    )
                }
            }
        }

        // Persistent cross-filter selected checklist bar (never cleared by search/filter/tab switches)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .composerSurface()
                .navigationBarsPadding(),
        ) {
            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (selectedQuestions.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.extraSmall)
                            .clickable { checklistExpanded = !checklistExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_trial_selected_bar_count, selectedQuestions.size),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            if (checklistExpanded) HugeIcons.ArrowDown01 else HugeIcons.ArrowUp01,
                            null,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    AnimatedVisibility(
                        visible = checklistExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth().testTag("distill_trial_selected_bar_chips"),
                        ) {
                            itemsIndexed(selectedQuestions, key = { _, item -> item.task.id }) { idx, entry ->
                                val label = entry.task.displayTitle("#", idx)
                                Surface(
                                    onClick = { onRemoveSelected(entry.task.id) },
                                    shape = MaterialTheme.shapes.small,
                                    color = colors.secondaryContainer,
                                    contentColor = colors.onSecondaryContainer,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Icon(HugeIcons.Cancel01, null, modifier = Modifier.size(12.dp))
                                    }
                                }
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onNewTempTask,
                        modifier = Modifier.weight(1f).height(40.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_trial_add_temp_task),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Button(
                        onClick = onGoToTrialSetup,
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .alpha(if (selectedQuestions.isNotEmpty()) 1f else 0.45f)
                            .testTag("distill_trial_selected_bar_use"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_trial_selected_bar_use),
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
private fun TaskBankRow(
    task: DistillTrialTask,
    index: Int,
    isSelected: Boolean,
    isCustomizedForRun: Boolean,
    styleId: String,
    busy: Boolean,
    onToggleSelect: () -> Unit,
    onEditOriginal: () -> Unit,
    onEditForRun: () -> Unit,
    onDuplicate: () -> Unit,
    onMove: (targetStyleId: String?) -> Unit,
    onResetBuiltIn: () -> Unit,
    onDelete: () -> Unit,
    onRestore: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(
                if (isSelected) colors.primaryContainer.copy(alpha = 0.24f)
                else colors.surface.copy(alpha = 0f),
            )
            .clickable(enabled = !task.deleted, onClick = onToggleSelect)
            .padding(horizontal = 6.dp, vertical = 10.dp)
            .testTag("distill_trial_task_card_${task.id}"),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!task.deleted) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = { onToggleSelect() },
                        modifier = Modifier.size(22.dp),
                    )
                }
                Text(
                    text = task.displayTitle("#", index),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TrialCompactBadge(
                    text = stringResource(distillTrialModeLabelRes(task.mode)),
                    highlighted = false,
                )
                if (task.builtIn) {
                    TrialCompactBadge(
                        text = stringResource(R.string.distill_trial_task_builtin_badge),
                        highlighted = false,
                    )
                }
                if (isCustomizedForRun) {
                    TrialCompactBadge(
                        text = stringResource(R.string.distill_trial_customized_badge),
                        highlighted = true,
                    )
                }
                if (task.deleted) {
                    TextButton(
                        onClick = onRestore,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp),
                    ) {
                        Text(stringResource(R.string.distill_trial_task_restore), style = MaterialTheme.typography.labelMedium)
                    }
                } else {
                    Box {
                        IconButton(
                            onClick = { menuOpen = true },
                            modifier = Modifier.size(28.dp).testTag("distill_trial_task_more_${task.id}"),
                        ) {
                            Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options), modifier = Modifier.size(16.dp))
                        }
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_trial_task_edit_once)) },
                                leadingIcon = { Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    menuOpen = false
                                    onEditForRun()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_trial_task_edit)) },
                                leadingIcon = { Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    menuOpen = false
                                    onEditOriginal()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_trial_task_duplicate)) },
                                leadingIcon = { Icon(HugeIcons.Copy01, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    menuOpen = false
                                    onDuplicate()
                                },
                            )
                            if (!task.builtIn) {
                                val movingToStyle = task.styleId == null
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            stringResource(
                                                if (movingToStyle) R.string.distill_trial_task_move_to_style
                                                else R.string.distill_trial_task_move_to_global,
                                            ),
                                        )
                                    },
                                    onClick = {
                                        menuOpen = false
                                        onMove(if (movingToStyle) styleId else null)
                                    },
                                )
                            }
                            if (task.builtIn && task.revision > 0) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_trial_task_reset)) },
                                    leadingIcon = { Icon(HugeIcons.ArrowTurnBackward, null, modifier = Modifier.size(16.dp)) },
                                    onClick = {
                                        menuOpen = false
                                        onResetBuiltIn()
                                    },
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(
                                            if (task.builtIn) R.string.distill_trial_task_hide
                                            else R.string.distill_trial_task_delete,
                                        ),
                                        color = colors.error,
                                    )
                                },
                                leadingIcon = {
                                    Icon(HugeIcons.Delete01, null, tint = colors.error, modifier = Modifier.size(16.dp))
                                },
                                onClick = {
                                    menuOpen = false
                                    onDelete()
                                },
                            )
                        }
                    }
                }
            }
        }

        Text(
            text = task.prompt,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )

        if (task.focus.isNotBlank()) {
            Text(
                text = "${stringResource(R.string.distill_trial_task_focus_label)}: ${task.focus}",
                style = MaterialTheme.typography.bodySmall,
                color = colors.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Full-screen task editor for creating/editing original library tasks OR per-run temporary tasks.
 * Retains separate prompt & material drafts when switching across free / rewrite / continue modes.
 */
@Composable
internal fun DistillTrialTaskEditorView(
    request: TrialTaskEditorRequest,
    styleId: String,
    initialModeDrafts: Map<DistillTrialTaskMode, ModeTaskDraft>,
    busy: Boolean,
    onModeDraftsChange: (Map<DistillTrialTaskMode, ModeTaskDraft>) -> Unit,
    onSave: (DistillTrialTask) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isTemp = request.kind == TrialTaskEditorKind.NEW_TEMP || request.kind == TrialTaskEditorKind.EDIT_TEMP
    val initialMode = DistillTrialTaskMode.fromWire(request.task.mode)
    var mode by remember(request) { mutableStateOf(initialMode) }
    var title by remember(request) { mutableStateOf(request.task.title) }
    var focus by remember(request) { mutableStateOf(request.task.focus) }
    var scopeStyleId by remember(request) { mutableStateOf(request.task.styleId) }
    var draftsByMode by remember(request) {
        val seed = initialModeDrafts.toMutableMap()
        seed[initialMode] = ModeTaskDraft(prompt = request.task.prompt, material = request.task.material)
        mutableStateOf(seed.toMap())
    }

    val currentDraft = draftsByMode[mode] ?: ModeTaskDraft()
    val prompt = currentDraft.prompt
    val material = currentDraft.material
    val needsMaterial = mode != DistillTrialTaskMode.FREE
    val canSave = prompt.isNotBlank() && (!needsMaterial || material.isNotBlank())

    fun updateCurrentDraft(nextPrompt: String = prompt, nextMaterial: String = material) {
        val nextMap = draftsByMode + (mode to ModeTaskDraft(nextPrompt, nextMaterial))
        draftsByMode = nextMap
        onModeDraftsChange(nextMap)
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(34.dp)) {
                Icon(HugeIcons.ArrowLeft01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
            }
            Text(
                text = stringResource(
                    when (request.kind) {
                        TrialTaskEditorKind.NEW_LIBRARY -> R.string.distill_trial_task_new
                        TrialTaskEditorKind.EDIT_ORIGINAL -> R.string.distill_trial_task_edit
                        TrialTaskEditorKind.NEW_TEMP -> R.string.distill_trial_add_temp_task
                        TrialTaskEditorKind.EDIT_TEMP -> R.string.distill_trial_task_edit_once
                    },
                ),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
        }
        HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DistillTrialTaskMode.entries.forEach { m ->
                        CliChoiceChip(
                            label = stringResource(distillTrialModeLabelRes(m.wireValue)),
                            selected = mode == m,
                            onClick = { mode = m },
                            modifier = Modifier.testTag("distill_trial_task_mode_${m.wireValue}"),
                        )
                    }
                }
            }

            if (!isTemp && !request.task.builtIn) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.distill_trial_task_scope_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            CliChoiceChip(
                                label = stringResource(R.string.distill_trial_bank_global),
                                selected = scopeStyleId == null,
                                onClick = { scopeStyleId = null },
                            )
                            CliChoiceChip(
                                label = stringResource(R.string.distill_trial_bank_style),
                                selected = scopeStyleId == styleId,
                                onClick = { scopeStyleId = styleId },
                            )
                        }
                    }
                }
            }

            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text(stringResource(R.string.distill_trial_task_title_label)) },
                placeholder = { Text(stringResource(R.string.distill_trial_task_title_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("distill_trial_task_title_input"),
            )

            OutlinedTextField(
                value = prompt,
                onValueChange = { updateCurrentDraft(nextPrompt = it) },
                label = { Text(stringResource(R.string.distill_trial_task_prompt_label)) },
                placeholder = { Text(stringResource(R.string.distill_trial_task_prompt_hint)) },
                minLines = 3,
                maxLines = 8,
                modifier = Modifier.fillMaxWidth().testTag("distill_trial_task_prompt_input"),
            )

            val materialLabelRes = when (mode) {
                DistillTrialTaskMode.REWRITE -> R.string.distill_trial_task_material_rewrite
                DistillTrialTaskMode.CONTINUE -> R.string.distill_trial_task_material_continue
                DistillTrialTaskMode.FREE -> R.string.distill_trial_task_material_free
            }
            OutlinedTextField(
                value = material,
                onValueChange = { updateCurrentDraft(nextMaterial = it) },
                label = { Text(stringResource(materialLabelRes)) },
                placeholder = { Text(stringResource(R.string.distill_trial_task_material_hint)) },
                minLines = if (needsMaterial) 4 else 2,
                maxLines = 10,
                modifier = Modifier.fillMaxWidth().testTag("distill_trial_task_material_input"),
            )

            OutlinedTextField(
                value = focus,
                onValueChange = { focus = it },
                label = { Text(stringResource(R.string.distill_trial_task_focus_label)) },
                placeholder = { Text(stringResource(R.string.distill_trial_task_focus_hint)) },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth().testTag("distill_trial_task_focus_input"),
            )

            if (!canSave) {
                Text(
                    text = stringResource(
                        if (prompt.isBlank()) R.string.distill_trial_task_need_prompt
                        else R.string.distill_trial_task_need_material,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .composerSurface()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = onBack, enabled = !busy, modifier = Modifier.weight(1f).height(40.dp)) {
                Text(stringResource(R.string.distill_cancel))
            }
            Button(
                onClick = {
                    val saved = request.task.copy(
                        styleId = if (isTemp) request.task.styleId else if (request.task.builtIn) null else scopeStyleId,
                        title = title.trim(),
                        mode = mode.wireValue,
                        prompt = prompt.trim(),
                        material = material,
                        focus = focus.trim(),
                    )
                    onSave(saved)
                },
                enabled = !busy && canSave,
                modifier = Modifier.weight(1f).height(40.dp).testTag("distill_trial_task_save_confirm"),
            ) {
                Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.distill_save))
            }
        }
    }
}

/**
 * AI Question Generation subpage.
 * Generated drafts live in style-level hoisted state so selecting one never discards the rest,
 * regenerating appends new drafts instead of wiping existing ones, and in-flight generation can be stopped.
 */
@Composable
internal fun DistillTrialGenerateView(
    styleId: String,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    generatorModel: DistillModelSelection?,
    drafts: List<DistillTrialTask>,
    selectedQuestionIds: Set<String>,
    selectedCount: Int,
    busy: Boolean,
    onGeneratorModelChange: (DistillModelSelection?) -> Unit,
    onOpenProviders: () -> Unit,
    onGenerate: suspend (DistillTrialGenerate) -> List<DistillTrialTask>?,
    onAppendDrafts: (List<DistillTrialTask>) -> Unit,
    onUpdateDraft: (DistillTrialTask) -> Unit,
    onRemoveDraft: (String) -> Unit,
    onUseDraftNow: (DistillTrialTask) -> Unit,
    onSaveDraftToLibrary: (DistillTrialTask, targetStyleId: String?) -> Unit,
    onGoToTrialSetup: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var mode by remember { mutableStateOf(DistillTrialTaskMode.FREE) }
    var count by remember { mutableIntStateOf(3) }
    val instructionDraftKey = "trial_generate:$styleId"
    var instruction by remember { mutableStateOf(SheetInputDrafts.get(instructionDraftKey)[""].orEmpty()) }
    var pendingOpId by remember { mutableStateOf(newTrialOperationId()) }
    var generating by remember { mutableStateOf(false) }
    var genJob by remember { mutableStateOf<Job?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val uiScope = rememberCoroutineScope()

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(34.dp)) {
                Icon(HugeIcons.ArrowLeft01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
            }
            Text(
                text = stringResource(R.string.distill_trial_gen_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
        }
        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item("gen_form") {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_trial_gen_model_label),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    SourceModelPickerContent(
                        settings = settings,
                        selection = generatorModel,
                        configDefault = configDefaultModel,
                        isSettingsDefaultMode = false,
                        onSelectionChange = {
                            pendingOpId = newTrialOperationId()
                            onGeneratorModelChange(it)
                        },
                        onOpenProviders = onOpenProviders,
                    )

                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DistillTrialTaskMode.entries.forEach { m ->
                                CliChoiceChip(
                                    label = stringResource(distillTrialModeLabelRes(m.wireValue)),
                                    selected = mode == m,
                                    onClick = {
                                        mode = m
                                        pendingOpId = newTrialOperationId()
                                    },
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_trial_gen_count_label),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            IconButton(
                                onClick = {
                                    if (count > 1) {
                                        count--
                                        pendingOpId = newTrialOperationId()
                                    }
                                },
                                enabled = count > 1 && !generating,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(HugeIcons.MinusSign, null, modifier = Modifier.size(16.dp))
                            }
                            Text(
                                text = count.toString(),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            IconButton(
                                onClick = {
                                    if (count < 6) {
                                        count++
                                        pendingOpId = newTrialOperationId()
                                    }
                                },
                                enabled = count < 6 && !generating,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(HugeIcons.PlusSign, null, modifier = Modifier.size(16.dp))
                            }
                        }
                    }

                    OutlinedTextField(
                        value = instruction,
                        onValueChange = {
                            instruction = it
                            SheetInputDrafts.put(instructionDraftKey, mapOf("" to it))
                            pendingOpId = newTrialOperationId()
                        },
                        label = { Text(stringResource(R.string.distill_trial_gen_instruction_label)) },
                        placeholder = { Text(stringResource(R.string.distill_trial_gen_instruction_hint)) },
                        minLines = 2,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth().testTag("distill_trial_gen_instruction"),
                    )

                    if (errorText != null) {
                        Text(
                            text = errorText!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }

                    if (generating) {
                        OutlinedButton(
                            // The job's own cleanup re-enables the run button, so a second request cannot overlap this one.
                            onClick = {
                                genJob?.cancel()
                                pendingOpId = newTrialOperationId()
                            },
                            modifier = Modifier.fillMaxWidth().height(40.dp).testTag("distill_trial_gen_stop"),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Icon(HugeIcons.Stop, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(stringResource(R.string.distill_trial_gen_stop))
                        }
                    } else {
                        val runButtonAction: () -> Unit = {
                            if (!generating && !busy) {
                                generating = true
                                errorText = null
                                val opId = pendingOpId
                                genJob = uiScope.launch {
                                    try {
                                        val generated = onGenerate(
                                            DistillTrialGenerate(
                                                styleId = styleId,
                                                operationId = opId,
                                                instruction = instruction.trim(),
                                                mode = mode.wireValue,
                                                count = count,
                                                model = generatorModel,
                                            ),
                                        )
                                        if (!generated.isNullOrEmpty()) {
                                            val fresh = generated.map {
                                                it.copy(id = Uuid.random().toString(), revision = 0, builtIn = false)
                                            }
                                            onAppendDrafts(fresh)
                                            pendingOpId = newTrialOperationId()
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        val code = extractTrialErrorCode(e)
                                        errorText = context.getString(distillTrialErrorLabelRes(code))
                                        // Once "may already have been sent" is on screen, the next tap is a deliberate resend.
                                        if (code == DistillErrorCodes.UNCONFIRMED_RESULT || code == "trial_invalid_questions") {
                                            pendingOpId = newTrialOperationId()
                                        }
                                    } finally {
                                        generating = false
                                        genJob = null
                                    }
                                }
                            }
                        }
                        if (drafts.isEmpty()) {
                            Button(
                                onClick = runButtonAction,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().height(40.dp).testTag("distill_trial_gen_run"),
                            ) {
                                Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.distill_trial_gen_run))
                            }
                        } else {
                            FilledTonalButton(
                                onClick = runButtonAction,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().height(40.dp).testTag("distill_trial_gen_run"),
                            ) {
                                Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.distill_trial_gen_run))
                            }
                        }
                    }
                }
            }

            if (drafts.isNotEmpty()) {
                item("drafts_header") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
                        Text(
                            text = stringResource(R.string.distill_trial_gen_results, drafts.size),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                itemsIndexed(drafts, key = { _, d -> d.id }) { idx, draft ->
                    if (idx > 0) {
                        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.45f))
                    }
                    GeneratedDraftSection(
                        draft = draft,
                        isSelected = draft.id in selectedQuestionIds,
                        busy = busy,
                        onDraftChange = onUpdateDraft,
                        onRemove = { onRemoveDraft(draft.id) },
                        onUseNow = { onUseDraftNow(draft) },
                        onSaveGlobal = { onSaveDraftToLibrary(draft.copy(styleId = null, revision = 0), null) },
                        onSaveStyle = { onSaveDraftToLibrary(draft.copy(styleId = styleId, revision = 0), styleId) },
                    )
                }
            }
        }

        // Sticky footer bar once drafts or selections exist (single primary CTA: Go to trial setup)
        if (drafts.isNotEmpty() || selectedCount > 0) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .composerSurface()
                    .navigationBarsPadding(),
            ) {
                HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_trial_selected_bar_count, selectedCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = onGoToTrialSetup,
                        modifier = Modifier
                            .height(40.dp)
                            .alpha(if (selectedCount > 0) 1f else 0.45f)
                            .testTag("distill_trial_gen_go_setup"),
                    ) {
                        Text(stringResource(R.string.distill_trial_selected_bar_use))
                    }
                }
            }
        }
    }
}

@Composable
private fun GeneratedDraftSection(
    draft: DistillTrialTask,
    isSelected: Boolean,
    busy: Boolean,
    onDraftChange: (DistillTrialTask) -> Unit,
    onRemove: () -> Unit,
    onUseNow: () -> Unit,
    onSaveGlobal: () -> Unit,
    onSaveStyle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val needsMaterial = draft.mode != "free"
    val valid = draft.prompt.isNotBlank() && (!needsMaterial || draft.material.isNotBlank())

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(
                if (isSelected) colors.primaryContainer.copy(alpha = 0.16f)
                else colors.surface.copy(alpha = 0f),
            )
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TrialCompactBadge(text = stringResource(distillTrialModeLabelRes(draft.mode)), highlighted = false)
            if (isSelected) {
                TrialCompactBadge(
                    text = stringResource(R.string.distill_trial_gen_used_badge),
                    highlighted = true,
                )
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                Icon(HugeIcons.Delete01, stringResource(R.string.distill_trial_task_delete), modifier = Modifier.size(16.dp))
            }
        }
        OutlinedTextField(
            value = draft.title,
            onValueChange = { onDraftChange(draft.copy(title = it)) },
            label = { Text(stringResource(R.string.distill_trial_task_title_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = draft.prompt,
            onValueChange = { onDraftChange(draft.copy(prompt = it)) },
            label = { Text(stringResource(R.string.distill_trial_task_prompt_label)) },
            minLines = 2,
            maxLines = 6,
            modifier = Modifier.fillMaxWidth(),
        )
        if (needsMaterial || draft.material.isNotBlank()) {
            OutlinedTextField(
                value = draft.material,
                onValueChange = { onDraftChange(draft.copy(material = it)) },
                label = {
                    Text(
                        stringResource(
                            when (draft.mode) {
                                "rewrite" -> R.string.distill_trial_task_material_rewrite
                                "continue" -> R.string.distill_trial_task_material_continue
                                else -> R.string.distill_trial_task_material_free
                            },
                        ),
                    )
                },
                minLines = 2,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        OutlinedTextField(
            value = draft.focus,
            onValueChange = { onDraftChange(draft.copy(focus = it)) },
            label = { Text(stringResource(R.string.distill_trial_task_focus_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = onSaveGlobal,
                enabled = !busy && valid,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.distill_trial_gen_save_global), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(
                onClick = onSaveStyle,
                enabled = !busy && valid,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.distill_trial_gen_save_style), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            FilledTonalButton(
                onClick = onUseNow,
                enabled = !busy && valid,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (isSelected) {
                    Icon(HugeIcons.Tick01, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(3.dp))
                }
                Text(
                    text = stringResource(
                        if (isSelected) R.string.distill_trial_gen_used_badge
                        else R.string.distill_trial_gen_use_now,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun TrialCompactBadge(
    text: String,
    highlighted: Boolean,
    isError: Boolean = false,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = when {
            isError -> MaterialTheme.colorScheme.errorContainer
            highlighted -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHighest
        },
        contentColor = when {
            isError -> MaterialTheme.colorScheme.onErrorContainer
            highlighted -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

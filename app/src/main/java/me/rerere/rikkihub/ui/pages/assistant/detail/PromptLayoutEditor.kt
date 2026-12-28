package me.rerere.rikkihub.ui.pages.assistant.detail

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.DragDropVertical
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.DistillEntrySource
import me.rerere.rikkihub.data.model.EntryPlacement
import me.rerere.rikkihub.data.model.contextUnlimited
import me.rerere.rikkihub.data.model.depth
import me.rerere.rikkihub.data.model.distillEntrySource
import me.rerere.rikkihub.data.model.isDistillEntry
import me.rerere.rikkihub.data.model.isDistillLiteralEntry
import me.rerere.rikkihub.data.model.isPlainPromptEntry
import me.rerere.rikkihub.data.model.newPromptTextEntry
import me.rerere.rikkihub.data.model.order
import me.rerere.rikkihub.data.model.placement
import me.rerere.rikkihub.data.model.textEntries
import me.rerere.rikkihub.data.model.withContextSize
import me.rerere.rikkihub.data.model.withDistillEntryLiteral
import me.rerere.rikkihub.data.model.withEntryAdded
import me.rerere.rikkihub.data.model.withEntryEnabled
import me.rerere.rikkihub.data.model.withEntryMovedTo
import me.rerere.rikkihub.data.model.withEntryUpdated
import me.rerere.rikkihub.data.model.withOptions
import me.rerere.rikkihub.data.model.withPromptEntryRemoved
import me.rerere.rikkihub.ui.components.prompt.Hint
import me.rerere.rikkihub.ui.components.prompt.IntField
import me.rerere.rikkihub.ui.components.prompt.PromptEntryFields
import me.rerere.rikkihub.ui.components.prompt.PromptEntryScope
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.directorySelection
import me.rerere.rikkihub.ui.components.ui.CommitOnDoneTextField
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.AssemblyOptions
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.prompt.PromptMarkers
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableColumn

/** 布局里给用户看的条目：酒馆模式开时是全部，关时只有主提示词和用户自己加的（[isPlainPromptEntry]）。 */
internal fun Assistant.visiblePromptEntries(): List<PromptEntry> =
    promptPreset.layout().entries.let { all -> if (tavernMode) all else all.filter { it.isPlainPromptEntry } }

internal fun Assistant.mergedSheetEntries(entries: List<PromptEntry> = visiblePromptEntries()): List<PromptEntry> =
    entries.takeWhile { !tavernMode || it.identifier != PromptMarkers.CHAT_HISTORY }
        .filter { it.enabled && it.isPlainPromptEntry && it.placement == EntryPlacement.RELATIVE }

internal const val DefaultMessageTemplate = "{{ message }}"
internal val PromptMacro = Regex("\\{\\{[^{}\\r\\n]+\\}\\}")

internal fun Assistant.needsPromptPreview(entries: List<PromptEntry> = visiblePromptEntries()): Boolean =
    tavernMode || messageTemplate.trim() != DefaultMessageTemplate || presetMessages.isNotEmpty() ||
        entries.any {
            it.enabled && it.marker != true && ((it.role ?: PromptRole.SYSTEM) != PromptRole.SYSTEM ||
                it.placement == EntryPlacement.IN_CHAT || PromptMacro.containsMatchIn(it.content.orEmpty()))
        }

@Composable
internal fun roleLabel(role: PromptRole?) = stringResource(
    when (role ?: PromptRole.SYSTEM) {
        PromptRole.SYSTEM -> R.string.prompt_layout_role_system
        PromptRole.USER -> R.string.prompt_layout_role_user
        PromptRole.ASSISTANT -> R.string.prompt_layout_role_assistant
    }
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PromptLayoutEditor(
    assistant: Assistant,
    entries: List<PromptEntry>,
    modelContextLength: Int?,
    wide: Boolean,
    selectedId: String?,
    onEdit: (String) -> Unit,
    onAdvanced: (String) -> Unit,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
    onAddFromDistill: (() -> Unit)? = null,
    conflictEntryIds: Set<String> = emptySet(),
) {
    val haptic = LocalHapticFeedback.current
    val newName = stringResource(R.string.prompt_layout_new_entry)
    fun addEntry() {
        val entry = newPromptTextEntry(newName)
        onUpdate { it.copy(promptPreset = it.promptPreset.withEntryAdded(entry)) }
        onEdit(entry.identifier)
    }

    if (wide) {
        Row(
            Modifier.fillMaxWidth().height(42.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.prompt_layout_list), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = ::addEntry) {
                Icon(HugeIcons.Add01, null, Modifier.size(16.dp))
                Text(stringResource(R.string.prompt_layout_add_short))
            }
        }
    }
    // ReorderableColumn 会保留首次 onSettle，拖动结束时按最新助手解析可见条目。
    val latestAssistant by rememberUpdatedState(assistant)
    val latestUpdate by rememberUpdatedState(onUpdate)
    val byId = entries.associateBy { it.identifier }
    Card(Modifier.fillMaxWidth()) {
        ReorderableColumn(
            list = entries.map { it.identifier },
            onSettle = { from, to ->
                val visible = latestAssistant.visiblePromptEntries()
                val source = visible[from].identifier
                val target = visible[to].identifier
                latestUpdate { it.copy(promptPreset = it.promptPreset.withEntryMovedTo(source, target)) }
            },
        ) { index, id, isDragging ->
            val entry = byId.getValue(id)
            key(id) {
                ReorderableItem {
                    Column {
                        PromptEntryRow(
                            entry = entry,
                            selected = selectedId == id,
                            isDistillEntry = assistant.isDistillEntry(id),
                            followFinalized = assistant.distillEntrySource(id)?.followFinalized == true,
                            hasConflict = id in conflictEntryIds,
                            modifier = Modifier.scale(if (isDragging) .97f else 1f),
                            dragHandle = Modifier.width(32.dp).height(50.dp).draggableHandle(
                                onDragStarted = { haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) },
                                onDragStopped = { haptic.performHapticFeedback(HapticFeedbackType.GestureEnd) },
                            ),
                            onEdit = { if (entry.marker == true) onAdvanced(id) else onEdit(id) },
                            onAdvanced = { onAdvanced(id) },
                            onEnabled = { enabled -> onUpdate { it.copy(promptPreset = it.promptPreset.withEntryEnabled(id, enabled)) } },
                        )
                        if (index < entries.lastIndex) CardGroupDivider()
                    }
                }
            }
        }
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        TextButton(onClick = ::addEntry) {
            Icon(HugeIcons.Add01, null, Modifier.size(18.dp))
            Text(stringResource(R.string.prompt_layout_add), modifier = Modifier.padding(start = 4.dp))
        }
        if (onAddFromDistill != null) {
            TextButton(
                onClick = onAddFromDistill,
                modifier = Modifier.testTag("prompt_layout_add_from_distill"),
            ) {
                Icon(HugeIcons.BookOpen01, null, Modifier.size(17.dp))
                Text(stringResource(R.string.distill_add_from_library), modifier = Modifier.padding(start = 4.dp))
            }
        }
    }
    if (assistant.tavernMode) {
        AssemblyOptionsCard(
            options = assistant.promptPreset.options,
            modelContextLength = modelContextLength,
            onChange = { transform -> onUpdate { it.copy(promptPreset = it.promptPreset.withOptions(transform)) } },
        )
    }
}

@Composable
private fun PromptEntryRow(
    entry: PromptEntry,
    selected: Boolean,
    isDistillEntry: Boolean,
    followFinalized: Boolean,
    hasConflict: Boolean = false,
    modifier: Modifier,
    dragHandle: Modifier,
    onEdit: () -> Unit,
    onAdvanced: () -> Unit,
    onEnabled: (Boolean) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val marker = entry.marker == true
    val colors = MaterialTheme.colorScheme
    val content = entry.content.orEmpty()
    val muted = colors.onSurfaceVariant.copy(alpha = if (entry.enabled) .85f else .55f)
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(
            modifier.fillMaxWidth().directorySelection(selected).padding(end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(dragHandle, contentAlignment = Alignment.Center) {
                Icon(HugeIcons.DragDropVertical, contentDescription = stringResource(R.string.prompt_layout_drag),
                    modifier = Modifier.size(18.dp), tint = muted)
            }
            Column(
                modifier = Modifier.weight(1f)
                    .combinedClickable(
                        onClickLabel = stringResource(if (marker) R.string.prompt_layout_advanced else R.string.edit),
                        onLongClickLabel = stringResource(R.string.prompt_layout_advanced),
                        onClick = onEdit,
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onAdvanced()
                        },
                    )
                    .heightIn(min = 50.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        entryTitle(entry), Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall, fontSize = 13.sp, lineHeight = 18.sp,
                        color = when {
                            hasConflict -> colors.error
                            entry.enabled && !marker -> colors.onSurface
                            else -> muted
                        },
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (!marker) Text(content.length.toString(), color = muted, fontSize = 11.sp, lineHeight = 14.sp)
                }
                val summary = if (marker) {
                    stringResource(R.string.prompt_layout_marker)
                } else {
                    val role = roleLabel(entry.role)
                    val placement = if (entry.placement == EntryPlacement.IN_CHAT) {
                        " · " + stringResource(R.string.prompt_layout_chat_depth, entry.depth)
                    } else ""
                    val distillTag = when {
                        followFinalized -> " · " + stringResource(R.string.distill_prompt_badge_follow)
                        isDistillEntry -> " · " + stringResource(R.string.distill_prompt_badge_style)
                        else -> ""
                    }
                    val snippet = content.take(30).replace('\n', ' ').replace('\r', ' ').trim()
                    if (snippet.isEmpty()) "$role$placement$distillTag" else "$role$placement$distillTag · $snippet"
                }
                Text(summary, color = muted, fontSize = 11.sp, lineHeight = 16.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = onAdvanced, modifier = Modifier.size(36.dp)) {
                Icon(HugeIcons.Settings03, stringResource(R.string.prompt_layout_advanced), Modifier.size(17.dp), tint = muted)
            }
            Switch(checked = entry.enabled, onCheckedChange = onEnabled, modifier = Modifier.scale(.86f))
        }
    }
}

@Composable
internal fun PromptEntryDialogs(
    assistant: Assistant,
    entries: List<PromptEntry>,
    advancedId: String?,
    onDismiss: () -> Unit,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
    onRemoveEntry: ((String) -> Unit)? = null,
    onSetEntryLiteral: ((String, Boolean) -> Unit)? = null,
) {
    val navController = LocalNavController.current
    val index = entries.indexOfFirst { it.identifier == advancedId }
    entries.getOrNull(index)?.let { entry ->
        val id = entry.identifier
        val isDistill = assistant.isDistillEntry(id)
        val distillLiteral = assistant.isDistillLiteralEntry(id)
        val distillSource = assistant.distillEntrySource(id)
        key(id) {
            EntryAdvancedSheet(
                entry = entry,
                tavernMode = assistant.tavernMode,
                isDistillEntry = isDistill,
                distillLiteralText = distillLiteral,
                distillSource = distillSource,
                isFirst = index == 0,
                isLast = index == entries.lastIndex,
                onMove = { delta ->
                    val target = entries[index + delta].identifier
                    onUpdate { it.copy(promptPreset = it.promptPreset.withEntryMovedTo(id, target)) }
                },
                onChange = { transform -> onUpdate { it.copy(promptPreset = it.promptPreset.withEntryUpdated(id, transform)) } },
                onDistillLiteralChange = if (isDistill) {
                    { literal ->
                        if (onSetEntryLiteral != null) onSetEntryLiteral(id, literal)
                        else onUpdate { it.withDistillEntryLiteral(id, literal) }
                    }
                } else null,
                onOpenSourceStyle = distillSource?.styleId?.takeIf { it.isNotBlank() }?.let { styleId ->
                    {
                        onDismiss()
                        navController.navigate(Screen.Distill(styleId = styleId, tab = "style"))
                    }
                },
                onUnlinkFollow = if (distillSource?.followFinalized == true) {
                    {
                        onUpdate { latest ->
                            val cur = latest.distillEntrySources[id] ?: return@onUpdate latest
                            latest.copy(
                                distillEntrySources = latest.distillEntrySources + (id to cur.copy(followFinalized = false)),
                            )
                        }
                    }
                } else null,
                onConfirmDelete = {
                    if (onRemoveEntry != null) onRemoveEntry(id)
                    else onUpdate { it.withPromptEntryRemoved(id) }
                    onDismiss()
                },
                onDismiss = onDismiss,
            )
        }
    }
}

/** 只有开关的条目列表（聊天「+」面板的提示词面板）：和布局编辑器同一批条目、同一份开关。 */
@Composable
internal fun PromptEntrySwitches(
    assistant: Assistant,
    onUpdate: (Assistant) -> Unit,
    isCliSession: Boolean = false,
) {
    val entries = if (isCliSession) {
        assistant.promptPreset.textEntries()
    } else {
        assistant.visiblePromptEntries()
    }
    CardGroup {
        entries.forEach { entry ->
            item(
                headlineContent = { Text(entryTitle(entry), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = { Text(entrySummary(entry), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                trailingContent = {
                    Switch(
                        checked = entry.enabled,
                        onCheckedChange = { onUpdate(assistant.copy(promptPreset = assistant.promptPreset.withEntryEnabled(entry.identifier, it))) },
                    )
                },
            )
        }
    }
}

/**
 * 条目的高级设置（长按打开）：名称、角色、位置、发送时机，主提示词与历史之后的指令在酒馆模式下还有「保留原文」；
 * 底部是上移、下移和删除。标记只有上移下移。正文由整篇和单条编辑器共用。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EntryAdvancedSheet(
    entry: PromptEntry,
    tavernMode: Boolean,
    isDistillEntry: Boolean,
    distillLiteralText: Boolean,
    distillSource: DistillEntrySource?,
    isFirst: Boolean,
    isLast: Boolean,
    onMove: (Int) -> Unit,
    onChange: ((PromptEntry) -> PromptEntry) -> Unit,
    onDistillLiteralChange: ((Boolean) -> Unit)?,
    onOpenSourceStyle: (() -> Unit)?,
    onUnlinkFollow: (() -> Unit)?,
    onConfirmDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isMarker = entry.marker == true
    var confirmingDelete by remember(entry.identifier) { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        BackHandler(enabled = confirmingDelete) {
            confirmingDelete = false
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (confirmingDelete) {
                Text(
                    text = stringResource(R.string.prompt_layout_delete_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.prompt_layout_delete_message, entryTitle(entry)),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (isDistillEntry) {
                    Text(
                        text = stringResource(R.string.distill_prompt_delete_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { confirmingDelete = false },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                    Button(
                        onClick = onConfirmDelete,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.delete))
                    }
                }
            } else {
                Text(
                    text = entryTitle(entry),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isMarker) {
                    Hint(R.string.prompt_layout_marker_desc)
                } else {
                    if (distillSource?.hasProvenance == true) {
                        val repository: DistillRepository = koinInject()
                        val sourceStyleId = distillSource.styleId
                        val sourceStyleName by produceState<String?>(null, sourceStyleId) {
                            value = sourceStyleId?.let { id ->
                                runCatching { repository.getStyleDetail(id, includeSourceText = false)?.name }.getOrNull()
                            }
                        }
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.distill_prompt_linked_source_label,
                                        sourceStyleName?.takeIf { it.isNotBlank() }
                                            ?: stringResource(R.string.distill_untitled),
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (onOpenSourceStyle != null) {
                                        OutlinedButton(onClick = onOpenSourceStyle) {
                                            Icon(HugeIcons.BookOpen01, null, Modifier.size(15.dp))
                                            Text(
                                                text = stringResource(R.string.distill_prompt_open_source_style),
                                                modifier = Modifier.padding(start = 5.dp),
                                            )
                                        }
                                    }
                                    if (onUnlinkFollow != null) {
                                        TextButton(onClick = onUnlinkFollow) {
                                            Text(stringResource(R.string.distill_prompt_unlink_follow))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    PromptEntryFields(
                        entry = entry,
                        scope = PromptEntryScope.LAYOUT,
                        onChange = onChange,
                        showContent = false,
                        showForbidOverrides = tavernMode,
                        isDistillEntry = isDistillEntry,
                        distillLiteralText = distillLiteralText,
                        onDistillLiteralChange = onDistillLiteralChange,
                    )
                }
                HorizontalDivider(
                    thickness = 0.65.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onMove(-1) }, enabled = !isFirst) {
                        Icon(HugeIcons.ArrowUp01, null)
                        Text(stringResource(R.string.prompt_layout_move_up), modifier = Modifier.padding(start = 4.dp))
                    }
                    TextButton(onClick = { onMove(1) }, enabled = !isLast) {
                        Icon(HugeIcons.ArrowDown01, null)
                        Text(stringResource(R.string.prompt_layout_move_down), modifier = Modifier.padding(start = 4.dp))
                    }
                    Box(modifier = Modifier.weight(1f))
                    if (!isMarker) {
                        TextButton(onClick = { confirmingDelete = true }) {
                            Icon(HugeIcons.Delete01, null)
                            Text(stringResource(R.string.prompt_layout_delete), modifier = Modifier.padding(start = 4.dp))
                        }
                    }
                }
            }
        }
    }
}

/** 条目显示名：内置条目用本地化名称，其余用条目自己的名字。 */
@Composable
internal fun entryTitle(entry: PromptEntry): String {
    val builtin = when {
        entry.marker == true -> when (entry.identifier) {
            "worldInfoBefore" -> R.string.prompt_layout_marker_world_info_before
            "worldInfoAfter" -> R.string.prompt_layout_marker_world_info_after
            "dialogueExamples" -> R.string.prompt_layout_marker_dialogue_examples
            "chatHistory" -> R.string.prompt_layout_marker_chat_history
            PromptMarkers.RIKKIHUB_CONTEXT -> R.string.prompt_layout_marker_context
            PromptMarkers.PERSONA_DESCRIPTION -> R.string.prompt_layout_marker_persona
            PromptMarkers.CHAR_DESCRIPTION -> R.string.prompt_layout_marker_char_description
            PromptMarkers.CHAR_PERSONALITY -> R.string.prompt_layout_marker_char_personality
            PromptMarkers.SCENARIO -> R.string.prompt_layout_marker_scenario
            else -> null
        }
        entry.identifier == PromptMarkers.MAIN && entry.name == "Main Prompt" -> R.string.prompt_layout_entry_main
        entry.identifier == PromptMarkers.JAILBREAK && entry.name == "Post-History Instructions" -> R.string.prompt_layout_entry_post_history
        else -> null
    }
    return builtin?.let { stringResource(it) } ?: entry.name?.takeIf { it.isNotBlank() } ?: entry.identifier
}

@Composable
private fun entrySummary(entry: PromptEntry): String {
    if (entry.marker == true) return stringResource(R.string.prompt_layout_marker)
    val role = roleLabel(entry.role)
    val where = if (entry.placement == EntryPlacement.IN_CHAT) {
        stringResource(R.string.prompt_layout_summary_in_chat, role, entry.depth, entry.order)
    } else {
        stringResource(R.string.prompt_layout_summary_relative, role)
    }
    val preview = entry.content.orEmpty().trim().replace(Regex("\\s+"), " ").take(60)
    return if (preview.isEmpty()) where else "$where\n$preview"
}

/** 组装选项：只列在 rikkihub 里真有效果的几项；其余选项（示例对话、角色卡格式……）随角色卡一起到来，现有的值原样保留。 */
@Composable
private fun AssemblyOptionsCard(
    options: AssemblyOptions,
    modelContextLength: Int?,
    onChange: ((AssemblyOptions) -> AssemblyOptions) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.animateContentSize()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(start = 16.dp, end = 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.prompt_layout_options_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01, null)
                }
            }
            if (expanded) {
                Column(
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SwitchRow(
                        title = R.string.prompt_layout_context_unlimited,
                        description = R.string.prompt_layout_context_unlimited_desc,
                        checked = options.contextUnlimited,
                        onCheckedChange = { unlimited ->
                            // 关掉「不限制」时先落在模型的上下文长度上（没有就取一个常见值），用户再改
                            onChange { it.withContextSize(if (unlimited) null else limitedStart(modelContextLength)) }
                        },
                    )
                    if (!options.contextUnlimited) {
                        IntField(
                            value = options.contextSize,
                            onCommit = { value -> onChange { it.withContextSize(value) } },
                            label = stringResource(R.string.prompt_layout_context_size),
                            modifier = Modifier.fillMaxWidth(),
                            min = 1,
                            supportingText = modelContextLength?.let { stringResource(R.string.prompt_layout_context_model, java.text.NumberFormat.getIntegerInstance().format(it)) },
                        )
                        IntField(
                            value = options.responseTokens,
                            onCommit = { value -> onChange { it.copy(responseTokens = value) } },
                            label = stringResource(R.string.prompt_layout_response_tokens),
                            modifier = Modifier.fillMaxWidth(),
                            min = 0,
                            supportingText = stringResource(R.string.prompt_layout_response_tokens_desc),
                        )
                    }
                    SwitchRow(
                        title = R.string.prompt_layout_squash,
                        description = R.string.prompt_layout_squash_desc,
                        checked = options.squashSystemMessages,
                        onCheckedChange = { on -> onChange { it.copy(squashSystemMessages = on) } },
                    )
                    CommitOnDoneTextField(
                        value = options.newChatPrompt,
                        onCommit = { value -> onChange { it.copy(newChatPrompt = value) } },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.prompt_layout_new_chat_prompt)) },
                        supportingText = { Text(stringResource(R.string.prompt_layout_new_chat_prompt_desc)) },
                    )
                    CommitOnDoneTextField(
                        value = options.wiFormat,
                        onCommit = { value -> onChange { it.copy(wiFormat = value) } },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.prompt_layout_wi_format)) },
                        supportingText = { Text(stringResource(R.string.prompt_layout_wi_format_desc)) },
                    )
                }
            }
        }
    }
}

private const val DEFAULT_LIMITED_CONTEXT = 32_000

/** 关掉「不限制」时的起点：模型自己的上下文长度；模型长度未知或本身就是「不限」的默认值（100 万）时取一个常见值。 */
private fun limitedStart(modelContextLength: Int?): Int =
    modelContextLength?.takeIf { it in 1 until AssistantPresets.UNLIMITED_CONTEXT } ?: DEFAULT_LIMITED_CONTEXT

@Composable
private fun SwitchRow(title: Int, description: Int, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyMedium)
            Hint(description)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

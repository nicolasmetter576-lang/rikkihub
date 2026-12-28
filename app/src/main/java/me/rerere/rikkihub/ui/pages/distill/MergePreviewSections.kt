package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillMergeAdjacentContext
import me.rerere.rikkihub.data.distill.DistillMergeAppliedItemOutcome
import me.rerere.rikkihub.data.distill.DistillMergeApplyConflictItem
import me.rerere.rikkihub.data.distill.DistillMergeApplyResult
import me.rerere.rikkihub.data.distill.DistillMergeApplyStatus
import me.rerere.rikkihub.data.distill.DistillMergeConflictResolution
import me.rerere.rikkihub.data.distill.DistillMergeEntryDiff
import me.rerere.rikkihub.data.distill.DistillMergeItemAction
import me.rerere.rikkihub.data.distill.DistillMergeLayoutSlot
import me.rerere.rikkihub.data.distill.DistillMergePreview
import me.rerere.rikkihub.data.distill.DistillMergePreviewItem
import me.rerere.rikkihub.data.distill.DistillMergeTargetMode
import me.rerere.rikkihub.data.distill.DistillMergeUndoItemStatus
import me.rerere.rikkihub.data.distill.DistillMergeUndoResult
import me.rerere.rikkihub.data.distill.DistillMergeUndoStatus
import me.rerere.rikkihub.data.distill.DistillMergeVersionMode
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.tavern.prompt.PromptMarkers
import kotlin.uuid.Uuid

@Composable
internal fun assistantDisplayName(assistant: Assistant): String =
    assistant.name.ifBlank { stringResource(assistantNameFallback(assistant.id)) }

@Composable
internal fun mergeSlotLabel(slot: DistillMergeLayoutSlot): String {
    val builtinRes = when {
        slot.isMarker -> when (slot.identifier) {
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
        slot.identifier == PromptMarkers.MAIN && slot.name == "Main Prompt" -> R.string.prompt_layout_entry_main
        slot.identifier == PromptMarkers.JAILBREAK && slot.name == "Post-History Instructions" -> R.string.prompt_layout_entry_post_history
        else -> null
    }
    return builtinRes?.let { stringResource(it) } ?: slot.name.ifBlank { slot.identifier }
}

@Composable
internal fun MergeTargetSection(
    targetMode: DistillMergeTargetMode,
    assistants: List<Assistant>,
    selectedAssistantId: String?,
    newAssistantName: String,
    newAssistantIdentityPrompt: String,
    allowConversationSystemPrompt: Boolean,
    enabled: Boolean,
    onTargetModeChange: (DistillMergeTargetMode) -> Unit,
    onSelectAssistant: (String) -> Unit,
    onNewAssistantNameChange: (String) -> Unit,
    onNewAssistantIdentityChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            ConnectedChoiceButtons(
                options = listOf(DistillMergeTargetMode.EXISTING, DistillMergeTargetMode.CREATE_NEW),
                selected = targetMode,
                onSelect = { if (enabled) onTargetModeChange(it) },
                minHeight = 36.dp,
                modifier = Modifier.testTag("distill_merge_target_mode"),
            ) { mode, _ ->
                Text(
                    text = stringResource(
                        if (mode == DistillMergeTargetMode.EXISTING) R.string.distill_merge_target_existing
                        else R.string.distill_merge_target_new,
                    ),
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (targetMode == DistillMergeTargetMode.EXISTING) {
            if (assistants.isEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_merge_no_assistants),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { onTargetModeChange(DistillMergeTargetMode.CREATE_NEW) },
                            enabled = enabled,
                        ) {
                            Text(stringResource(R.string.distill_merge_target_new))
                        }
                    }
                }
            } else {
                val selected = assistants.firstOrNull {
                    it.id.toString().equals(selectedAssistantId, ignoreCase = true)
                } ?: assistants.first()
                var pickerExpanded by remember { mutableStateOf(false) }
                var searchQuery by remember { mutableStateOf("") }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        onClick = { if (enabled) pickerExpanded = !pickerExpanded },
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("distill_merge_assistant_picker"),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.distill_merge_choose_assistant),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = assistantDisplayName(selected),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (selected.tavernMode) {
                                        MergeBadge(
                                            text = stringResource(R.string.assistant_page_tavern_mode),
                                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        )
                                    }
                                }
                            }
                            Icon(
                                if (pickerExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (pickerExpanded) {
                        val trimmedQuery = searchQuery.trim()
                        val filteredAssistants = if (trimmedQuery.isEmpty()) {
                            assistants
                        } else {
                            assistants.filter { assistant ->
                                assistant.name.contains(trimmedQuery, ignoreCase = true)
                            }
                        }
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                if (assistants.size > 5) {
                                    OutlinedTextField(
                                        value = searchQuery,
                                        onValueChange = { searchQuery = it },
                                        placeholder = { Text(stringResource(R.string.distill_merge_assistant_search_hint)) },
                                        singleLine = true,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                    )
                                    HorizontalDivider(
                                        thickness = 0.65.dp,
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                    )
                                }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 220.dp)
                                        .verticalScroll(rememberScrollState()),
                                ) {
                                    filteredAssistants.forEachIndexed { idx, assistant ->
                                        val isSelected = assistant.id == selected.id
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable(enabled = enabled) {
                                                    pickerExpanded = false
                                                    searchQuery = ""
                                                    onSelectAssistant(assistant.id.toString())
                                                }
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = assistantDisplayName(assistant),
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (assistant.tavernMode) {
                                                MergeBadge(
                                                    text = stringResource(R.string.assistant_page_tavern_mode),
                                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                                )
                                            }
                                            if (isSelected) {
                                                Icon(
                                                    HugeIcons.Tick01,
                                                    null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                        }
                                        if (idx < filteredAssistants.lastIndex) {
                                            HorizontalDivider(
                                                thickness = 0.65.dp,
                                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (allowConversationSystemPrompt) {
                MergeInfoBanner(
                    text = stringResource(R.string.distill_merge_override_warn),
                    isWarning = true,
                )
            }
        } else {
            OutlinedTextField(
                value = newAssistantName,
                onValueChange = onNewAssistantNameChange,
                label = { Text(stringResource(R.string.distill_merge_new_name)) },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("distill_merge_new_name"),
            )
            OutlinedTextField(
                value = newAssistantIdentityPrompt,
                onValueChange = onNewAssistantIdentityChange,
                label = { Text(stringResource(R.string.distill_merge_new_identity)) },
                minLines = 3,
                maxLines = 6,
                enabled = enabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("distill_merge_new_identity"),
            )
        }
    }
}

@Composable
internal fun MergeSourceVersionSection(
    versionMode: DistillMergeVersionMode,
    hasFinalizedOption: Boolean,
    followAllFinalized: Boolean = true,
    onFollowAllChange: ((Boolean) -> Unit)? = null,
    enabled: Boolean,
    onVersionModeChange: (DistillMergeVersionMode) -> Unit,
    canFinalizeFirst: Boolean = false,
    finalizingFirst: Boolean = false,
    onFinalizeFirst: (() -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (hasFinalizedOption || versionMode == DistillMergeVersionMode.FINALIZED) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_merge_version_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    ConnectedChoiceButtons(
                        options = listOf(DistillMergeVersionMode.CURRENT, DistillMergeVersionMode.FINALIZED),
                        selected = if (versionMode == DistillMergeVersionMode.FINALIZED) {
                            DistillMergeVersionMode.FINALIZED
                        } else {
                            DistillMergeVersionMode.CURRENT
                        },
                        onSelect = { if (enabled) onVersionModeChange(it) },
                        minHeight = 32.dp,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("distill_merge_version_mode"),
                    ) { mode, _ ->
                        Text(
                            text = stringResource(
                                if (mode == DistillMergeVersionMode.FINALIZED) R.string.distill_merge_version_finalized
                                else R.string.distill_merge_version_current,
                            ),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (versionMode == DistillMergeVersionMode.FINALIZED && onFollowAllChange != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.distill_follow_finalized),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = stringResource(R.string.distill_merge_follow_all_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = followAllFinalized,
                    onCheckedChange = onFollowAllChange,
                    enabled = enabled,
                    size = SwitchSize.Small,
                    contentDescription = stringResource(R.string.distill_follow_finalized),
                    modifier = Modifier.testTag("distill_merge_follow_all_switch"),
                )
            }
        } else {
            Text(
                text = stringResource(R.string.distill_merge_independent_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!hasFinalizedOption && versionMode != DistillMergeVersionMode.FINALIZED && canFinalizeFirst && onFinalizeFirst != null) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_merge_finalize_first_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = onFinalizeFirst,
                        enabled = enabled && !finalizingFirst,
                        modifier = Modifier.testTag("distill_merge_finalize_first"),
                    ) {
                        if (finalizingFirst) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        } else {
                            Text(
                                text = stringResource(R.string.distill_merge_finalize_first),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MergeInsertPositionSection(
    targetMode: DistillMergeTargetMode,
    adjacent: DistillMergeAdjacentContext,
    selectedInsertBefore: String?,
    enabled: Boolean,
    onSelectInsertBefore: (String?) -> Unit,
) {
    val (prevSlot, nextSlot) = remember(adjacent, selectedInsertBefore) {
        if (selectedInsertBefore == null || selectedInsertBefore == adjacent.insertBeforeIdentifier) {
            adjacent.previousEntry to adjacent.nextEntry
        } else {
            val idx = adjacent.layoutSlots.indexOfFirst { it.identifier == selectedInsertBefore }
            if (idx >= 0) {
                adjacent.layoutSlots.getOrNull(idx - 1) to adjacent.layoutSlots.getOrNull(idx)
            } else {
                adjacent.previousEntry to adjacent.nextEntry
            }
        }
    }
    val prevLabel = prevSlot?.let { mergeSlotLabel(it) }
        ?: stringResource(R.string.distill_merge_neighbor_start)
    val nextLabel = nextSlot?.let { mergeSlotLabel(it) }
        ?: stringResource(R.string.distill_merge_neighbor_end)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (targetMode == DistillMergeTargetMode.EXISTING && adjacent.layoutSlots.isNotEmpty()) {
            var expanded by remember { mutableStateOf(false) }
            val currentSlot = selectedInsertBefore?.let { id ->
                adjacent.layoutSlots.firstOrNull { it.identifier == id }
            }
            val currentLabel = if (currentSlot != null) {
                stringResource(R.string.distill_merge_insert_before, mergeSlotLabel(currentSlot))
            } else {
                stringResource(R.string.distill_merge_insert_default)
            }
            Surface(
                onClick = { if (enabled) expanded = !expanded },
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("distill_merge_insert_position"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.distill_merge_insert_position),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = currentLabel,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (expanded) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 200.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = enabled) {
                                    expanded = false
                                    onSelectInsertBefore(null)
                                }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_merge_insert_default),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (selectedInsertBefore == null) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.weight(1f),
                            )
                            if (selectedInsertBefore == null) {
                                Icon(
                                    HugeIcons.Tick01,
                                    null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                        adjacent.layoutSlots.forEach { slot ->
                            HorizontalDivider(
                                thickness = 0.65.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                            )
                            val slotTitle = mergeSlotLabel(slot)
                            val isSelected = selectedInsertBefore == slot.identifier
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = enabled) {
                                        expanded = false
                                        onSelectInsertBefore(slot.identifier)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_merge_insert_before, slotTitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (slot.isMarker) {
                                    MergeBadge(
                                        text = stringResource(R.string.prompt_layout_marker),
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (isSelected) {
                                    Icon(
                                        HugeIcons.Tick01,
                                        null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        Text(
            text = stringResource(R.string.distill_merge_neighbors, prevLabel, nextLabel),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("distill_merge_neighbors"),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MergePreviewItemCard(
    item: DistillMergePreviewItem,
    index: Int,
    totalCount: Int,
    showStyleName: Boolean,
    targetTavernMode: Boolean = false,
    enabled: Boolean,
    onToggleSelected: (Boolean) -> Unit,
    onMove: (Int) -> Unit,
    onSelectResolution: (DistillMergeConflictResolution) -> Unit,
    onToggleLiteral: (Boolean) -> Unit,
    follow: Boolean,
    onFollow: (Boolean) -> Unit,
    replaceEntryId: String?,
    replacements: List<DistillMergeLayoutSlot>,
    onReplace: (DistillMergeLayoutSlot?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isConflict = item.action == DistillMergeItemAction.CONFLICT_MANUAL_EDIT
    val isDeleted = item.action == DistillMergeItemAction.PREVIOUSLY_DELETED
    val needsResolution = item.selected && isConflict && item.resolution == null
    var expanded by remember(item.itemKey, isConflict) { mutableStateOf(isConflict) }
    var replacePickerExpanded by remember(item.itemKey) { mutableStateOf(false) }

    val (badgeText, badgeBg, badgeFg) = when (item.action) {
        DistillMergeItemAction.ADD_NEW -> Triple(
            stringResource(R.string.distill_merge_action_add),
            colors.primaryContainer,
            colors.onPrimaryContainer,
        )
        DistillMergeItemAction.UPDATE_EXISTING -> Triple(
            stringResource(R.string.distill_merge_action_update),
            colors.secondaryContainer,
            colors.onSecondaryContainer,
        )
        DistillMergeItemAction.UNCHANGED -> Triple(
            stringResource(R.string.distill_merge_action_unchanged),
            colors.surfaceContainerHighest,
            colors.onSurfaceVariant,
        )
        DistillMergeItemAction.CONFLICT_MANUAL_EDIT -> Triple(
            stringResource(R.string.distill_merge_action_conflict),
            colors.errorContainer,
            colors.onErrorContainer,
        )
        DistillMergeItemAction.PREVIOUSLY_DELETED -> Triple(
            stringResource(R.string.distill_merge_action_deleted),
            colors.tertiaryContainer,
            colors.onTertiaryContainer,
        )
    }

    val replacement = replacements.firstOrNull { it.identifier == replaceEntryId }
    val showLiteralOption = targetTavernMode || item.renderedContent.contains("{{") || item.literalText

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = colors.surface,
        border = BorderStroke(0.65.dp, colors.outlineVariant.copy(alpha = 0.7f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_merge_item_${item.itemKey}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Checkbox(
                        checked = item.selected,
                        onCheckedChange = { if (enabled) onToggleSelected(it) },
                        enabled = enabled,
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { expanded = !expanded },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = item.entryName.ifBlank { item.blockTitle },
                                style = MaterialTheme.typography.titleSmall,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            MergeBadge(text = badgeText, containerColor = badgeBg, contentColor = badgeFg)
                        }
                        val meta = buildList {
                            if (showStyleName && item.styleName.isNotBlank()) add(item.styleName)
                            if (item.sourceVersionLabel.isNotBlank()) add(item.sourceVersionLabel)
                            add(stringResource(R.string.prompt_layout_chars, item.renderedContent.length))
                            if (!item.blockEnabled) add(stringResource(R.string.distill_merge_disabled_block))
                            if (replacement != null) add("${stringResource(R.string.distill_follow_replace)} · ${replacement.name}")
                        }.joinToString(" · ")
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (totalCount > 1) {
                        IconButton(
                            onClick = { onMove(-1) },
                            enabled = enabled && index > 0,
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(
                                HugeIcons.ArrowUp01,
                                contentDescription = stringResource(R.string.distill_move_up),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        IconButton(
                            onClick = { onMove(1) },
                            enabled = enabled && index < totalCount - 1,
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(
                                HugeIcons.ArrowDown01,
                                contentDescription = stringResource(R.string.distill_move_down),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }

                    IconButton(
                        onClick = { expanded = !expanded },
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                            contentDescription = stringResource(
                                if (expanded) R.string.prompt_layout_collapse else R.string.prompt_layout_expand,
                            ),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            if (isDeleted) {
                Text(
                    text = stringResource(R.string.distill_merge_deleted_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }

            if (isConflict && item.selected) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(
                        DistillMergeConflictResolution.KEEP_EXISTING to R.string.distill_merge_resolution_keep,
                        DistillMergeConflictResolution.REPLACE_EXISTING to R.string.distill_merge_resolution_replace,
                        DistillMergeConflictResolution.KEEP_BOTH to R.string.distill_merge_resolution_both,
                    ).forEach { (resolution, labelRes) ->
                        FilterChip(
                            selected = item.resolution == resolution,
                            onClick = { if (enabled) onSelectResolution(resolution) },
                            enabled = enabled,
                            label = { Text(stringResource(labelRes), fontSize = 12.sp) },
                            modifier = Modifier.testTag("distill_merge_res_${item.itemKey}_${resolution.name}"),
                        )
                    }
                }
                if (needsResolution) {
                    Text(
                        text = stringResource(R.string.distill_merge_conflict_pick_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                }
            }

            if (!expanded) {
                val snippet = item.renderedContent.trim().replace('\n', ' ').replace('\r', ' ')
                if (snippet.isNotEmpty()) {
                    Text(
                        text = snippet,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expanded = true },
                    )
                }
            } else {
                HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.5f))

                // Advanced per-item options live inside the expanded view to keep collapsed cards scannable.
                if (item.selected && item.resolution != DistillMergeConflictResolution.KEEP_EXISTING) {
                    if (item.sourceVersionMode == DistillMergeVersionMode.FINALIZED) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.distill_follow_finalized),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                            Switch(
                                checked = follow,
                                onCheckedChange = onFollow,
                                enabled = enabled,
                                size = SwitchSize.Small,
                                contentDescription = stringResource(R.string.distill_follow_finalized),
                            )
                        }
                    }

                    if (showLiteralOption) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_literal_entry_title),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = item.literalText,
                                onCheckedChange = { if (enabled) onToggleLiteral(it) },
                                enabled = enabled,
                                size = SwitchSize.Small,
                                contentDescription = stringResource(R.string.distill_literal_entry_title),
                                modifier = Modifier.testTag("distill_merge_literal_${item.itemKey}"),
                            )
                        }
                    }

                    if (item.action == DistillMergeItemAction.ADD_NEW && replacements.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Surface(
                                onClick = { if (enabled) replacePickerExpanded = !replacePickerExpanded },
                                shape = MaterialTheme.shapes.small,
                                color = colors.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_follow_replace) +
                                            replacement?.let { " · ${it.name}" }.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Icon(
                                        if (replacePickerExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = colors.onSurfaceVariant,
                                    )
                                }
                            }
                            if (replacePickerExpanded) {
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = colors.surface,
                                    border = BorderStroke(0.65.dp, colors.outlineVariant),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable(enabled = enabled) {
                                                    replacePickerExpanded = false
                                                    onReplace(null)
                                                }
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = stringResource(R.string.distill_merge_action_add),
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.weight(1f),
                                            )
                                            if (replaceEntryId == null) {
                                                Icon(HugeIcons.Tick01, null, tint = colors.primary, modifier = Modifier.size(14.dp))
                                            }
                                        }
                                        replacements.forEachIndexed { idx, slot ->
                                            HorizontalDivider(
                                                thickness = 0.65.dp,
                                                color = colors.outlineVariant.copy(alpha = 0.4f),
                                            )
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable(enabled = enabled) {
                                                        replacePickerExpanded = false
                                                        onReplace(slot)
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = "${idx + 1}. ${slot.name}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                if (replaceEntryId == slot.identifier) {
                                                    Icon(HugeIcons.Tick01, null, tint = colors.primary, modifier = Modifier.size(14.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (replacement != null) {
                    MergeTextPreviewBlock(
                        label = stringResource(R.string.distill_merge_compare_current),
                        text = replacement.replaceableContent.orEmpty(),
                        muted = false,
                    )
                    MergeTextPreviewBlock(
                        label = stringResource(R.string.distill_merge_compare_incoming),
                        text = item.renderedContent,
                        highlight = true,
                    )
                } else if (isConflict || item.action == DistillMergeItemAction.UPDATE_EXISTING) {
                    if (!item.lastWrittenContent.isNullOrEmpty() && item.lastWrittenContent != item.currentAssistantContent) {
                        MergeTextPreviewBlock(
                            label = stringResource(R.string.distill_merge_compare_last),
                            text = item.lastWrittenContent,
                            muted = true,
                        )
                    }
                    if (item.currentAssistantContent != null) {
                        MergeTextPreviewBlock(
                            label = stringResource(R.string.distill_merge_compare_current),
                            text = item.currentAssistantContent,
                            muted = false,
                        )
                    }
                    MergeTextPreviewBlock(
                        label = stringResource(R.string.distill_merge_compare_incoming),
                        text = item.renderedContent,
                        highlight = true,
                    )
                } else {
                    MergeTextPreviewBlock(
                        label = stringResource(R.string.distill_merge_compare_incoming),
                        text = item.renderedContent,
                        highlight = false,
                    )
                }
            }
        }
    }
}

@Composable
internal fun MergeApplyOutcomeSection(
    result: DistillMergeApplyResult,
    undoResult: DistillMergeUndoResult?,
    undoError: String?,
    retainedDraftItems: List<DistillMergeRetainedItem>,
    undoing: Boolean,
    onUndo: () -> Unit,
    onRefreshPreview: () -> Unit,
    onOpenAssistant: (String) -> Unit,
    onClose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (result.status) {
            DistillMergeApplyStatus.APPLIED,
            DistillMergeApplyStatus.REPLAYED,
            DistillMergeApplyStatus.APPLIED_SUBSEQUENTLY_MODIFIED,
            -> {
                val addedCount = result.appliedItems.count {
                    it.outcome == DistillMergeAppliedItemOutcome.ADDED ||
                        it.outcome == DistillMergeAppliedItemOutcome.RE_ADDED ||
                        it.outcome == DistillMergeAppliedItemOutcome.KEPT_BOTH
                }
                val updatedCount = result.appliedItems.count {
                    it.outcome == DistillMergeAppliedItemOutcome.UPDATED
                }
                val keptOrSkipped = result.appliedItems.count {
                    it.outcome == DistillMergeAppliedItemOutcome.KEPT_EXISTING ||
                        it.outcome == DistillMergeAppliedItemOutcome.UNCHANGED ||
                        it.outcome == DistillMergeAppliedItemOutcome.SKIPPED
                }
                val effectiveCount = addedCount + updatedCount

                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = colors.primaryContainer.copy(alpha = 0.45f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("distill_merge_success_card"),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                HugeIcons.CheckmarkCircle02,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = stringResource(
                                    R.string.distill_merge_done_title,
                                    result.targetAssistantName.ifBlank {
                                        stringResource(assistantNameFallback(result.targetAssistantId?.let(Uuid::parse)))
                                    },
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Text(
                            text = stringResource(
                                R.string.distill_merge_done_summary,
                                effectiveCount,
                                addedCount,
                                updatedCount,
                                keptOrSkipped,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                        if (result.status == DistillMergeApplyStatus.REPLAYED) {
                            Text(
                                text = stringResource(R.string.distill_merge_replayed_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        if (result.allowConversationSystemPrompt) {
                            Text(
                                text = stringResource(R.string.distill_merge_override_warn),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (result.status == DistillMergeApplyStatus.APPLIED_SUBSEQUENTLY_MODIFIED && result.subsequentDiffs.isNotEmpty()) {
                    MergeDiffListCard(
                        title = stringResource(R.string.distill_merge_subsequent_modified_note),
                        diffs = result.subsequentDiffs,
                    )
                }

                if (undoResult != null) {
                    MergeUndoOutcomeCard(undoResult = undoResult)
                } else if (undoError != null) {
                    MergeInfoBanner(text = undoError, isWarning = true)
                }

                if (undoResult != null && !undoResult.isSuccess) {
                    OutlinedButton(
                        onClick = onRefreshPreview,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("distill_merge_refresh_after_undo_error"),
                    ) {
                        Icon(HugeIcons.Refresh03, null, modifier = Modifier.size(16.dp))
                        Text(
                            text = stringResource(R.string.distill_merge_refresh_preview),
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (result.canUndo && undoResult == null) {
                        OutlinedButton(
                            onClick = onUndo,
                            enabled = !undoing,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("distill_merge_undo_button"),
                        ) {
                            Icon(HugeIcons.ArrowTurnBackward, null, modifier = Modifier.size(16.dp))
                            Text(
                                text = stringResource(
                                    if (undoing) R.string.distill_merge_undoing else R.string.distill_merge_undo_action,
                                ),
                                modifier = Modifier.padding(start = 6.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    val targetId = result.targetAssistantId
                    if (targetId != null && undoResult?.assistantDeleted != true) {
                        Button(
                            onClick = { onOpenAssistant(targetId) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("distill_merge_open_assistant"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_merge_open_assistant),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        Button(
                            onClick = onClose,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.distill_close))
                        }
                    }
                }
            }

            DistillMergeApplyStatus.CONFLICT -> {
                MergeLockConflictCard(
                    conflicts = result.conflicts,
                    retainedPreview = result.retainedPreview,
                    retainedDraftItems = retainedDraftItems,
                    onRefreshPreview = onRefreshPreview,
                )
            }

            DistillMergeApplyStatus.STALE_GENERATION,
            DistillMergeApplyStatus.PREVIEW_NOT_FOUND,
            DistillMergeApplyStatus.TARGET_NOT_FOUND,
            DistillMergeApplyStatus.INVALID_STATE,
            -> {
                MergeInfoBanner(
                    text = if (result.status == DistillMergeApplyStatus.STALE_GENERATION) {
                        stringResource(R.string.distill_merge_stale_generation)
                    } else {
                        result.message?.takeIf { it.isNotBlank() && !isMachineErrorCode(it) }
                            ?: stringResource(R.string.distill_merge_preview_error)
                    },
                    isWarning = true,
                )
                val retainedItems = result.retainedPreview?.items?.toRetainedDraftItems()
                    ?.takeIf { it.isNotEmpty() }
                    ?: retainedDraftItems
                if (retainedItems.isNotEmpty()) {
                    MergeRetainedDraftItemsCard(items = retainedItems)
                }
                Button(
                    onClick = onRefreshPreview,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("distill_merge_refresh_after_error"),
                ) {
                    Icon(HugeIcons.Refresh03, null, modifier = Modifier.size(16.dp))
                    Text(
                        text = stringResource(R.string.distill_merge_refresh_preview),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MergeLockConflictCard(
    conflicts: List<DistillMergeApplyConflictItem>,
    retainedPreview: DistillMergePreview?,
    retainedDraftItems: List<DistillMergeRetainedItem>,
    onRefreshPreview: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = colors.errorContainer.copy(alpha = 0.55f),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("distill_merge_lock_conflict_card"),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(HugeIcons.Alert02, null, tint = colors.error, modifier = Modifier.size(18.dp))
                    Text(
                        text = stringResource(R.string.distill_merge_lock_conflict_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.onErrorContainer,
                    )
                }
                Text(
                    text = stringResource(R.string.distill_merge_lock_conflict_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onErrorContainer,
                )
            }
        }
        val unnamedBlock = stringResource(R.string.distill_candidate_unnamed_block)
        conflicts.forEach { conflict ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = conflict.blockTitle.ifBlank { unnamedBlock },
                        style = MaterialTheme.typography.titleSmall,
                        fontSize = 13.sp,
                    )
                    if (!conflict.currentAssistantContent.isNullOrEmpty()) {
                        MergeTextPreviewBlock(
                            label = stringResource(R.string.distill_merge_compare_current),
                            text = conflict.currentAssistantContent,
                            muted = false,
                        )
                    }
                    MergeTextPreviewBlock(
                        label = stringResource(R.string.distill_merge_compare_incoming),
                        text = conflict.incomingContent,
                        highlight = true,
                    )
                }
            }
        }
        if (conflicts.isEmpty()) {
            val retainedItems = retainedPreview?.items?.toRetainedDraftItems()
                ?.takeIf { it.isNotEmpty() }
                ?: retainedDraftItems
            if (retainedItems.isNotEmpty()) {
                MergeRetainedDraftItemsCard(items = retainedItems)
            }
        }
        Button(
            onClick = onRefreshPreview,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("distill_merge_refresh_after_conflict"),
        ) {
            Icon(HugeIcons.Refresh03, null, modifier = Modifier.size(16.dp))
            Text(
                text = stringResource(R.string.distill_merge_refresh_preview),
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

@Composable
private fun MergeUndoOutcomeCard(undoResult: DistillMergeUndoResult) {
    val colors = MaterialTheme.colorScheme
    val revertedCount = undoResult.items.count { it.status == DistillMergeUndoItemStatus.REVERTED }
    val skippedItems = undoResult.items.filter {
        it.status == DistillMergeUndoItemStatus.SKIPPED_MODIFIED ||
            it.status == DistillMergeUndoItemStatus.SKIPPED_MISSING
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (undoResult.isSuccess) colors.secondaryContainer.copy(alpha = 0.55f)
        else colors.errorContainer.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_merge_undo_outcome"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val headline = when (undoResult.status) {
                DistillMergeUndoStatus.UNDONE,
                DistillMergeUndoStatus.REPLAYED,
                -> stringResource(R.string.distill_merge_undo_done)
                DistillMergeUndoStatus.UNDONE_PARTIAL,
                DistillMergeUndoStatus.UNDONE_SUBSEQUENTLY_MODIFIED,
                -> stringResource(R.string.distill_merge_undo_partial, revertedCount, skippedItems.size)
                DistillMergeUndoStatus.STALE_GENERATION -> stringResource(R.string.distill_merge_stale_generation)
                DistillMergeUndoStatus.NOT_FOUND,
                DistillMergeUndoStatus.INCOMPLETE_BASIS,
                DistillMergeUndoStatus.NOT_APPLIED,
                -> stringResource(R.string.distill_merge_undo_failed)
            }
            Text(
                text = headline,
                style = MaterialTheme.typography.titleSmall,
                fontSize = 13.sp,
            )
            if (undoResult.assistantDeleted) {
                Text(
                    text = stringResource(R.string.distill_merge_undo_assistant_deleted),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            } else if (undoResult.assistantKeptBecauseModified) {
                Text(
                    text = stringResource(R.string.distill_merge_undo_assistant_kept),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            val unnamedBlock = stringResource(R.string.distill_candidate_unnamed_block)
            if (undoResult.subsequentDiffs.isNotEmpty()) {
                undoResult.subsequentDiffs.forEach { diff ->
                    Text(
                        text = "• ${diff.entryName.ifBlank { unnamedBlock }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            } else if (skippedItems.isNotEmpty()) {
                skippedItems.forEach { skipped ->
                    val label = skipped.entryName.ifBlank { unnamedBlock }
                    Text(
                        text = "• $label",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            if (!undoResult.isSuccess && undoResult.retainedPreview != null) {
                MergeRetainedDraftItemsCard(items = undoResult.retainedPreview.items.toRetainedDraftItems())
            }
        }
    }
}

@Composable
private fun MergeDiffListCard(
    title: String,
    diffs: List<DistillMergeEntryDiff>,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.labelMedium)
            val unnamedBlock = stringResource(R.string.distill_candidate_unnamed_block)
            diffs.forEach { diff ->
                Text(
                    text = "• ${diff.entryName.ifBlank { unnamedBlock }}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                )
                if (!diff.actualContent.isNullOrEmpty()) {
                    MergeTextPreviewBlock(
                        label = stringResource(R.string.distill_merge_compare_current),
                        text = diff.actualContent,
                        muted = false,
                    )
                }
            }
        }
    }
}

@Composable
internal fun MergeRetainedDraftItemsCard(items: List<DistillMergeRetainedItem>) {
    val visible = remember(items) {
        val selected = items.filter { it.selected }
        selected.ifEmpty { items }
    }
    if (visible.isEmpty()) return
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            visible.forEach { item ->
                MergeTextPreviewBlock(
                    label = item.label,
                    text = item.renderedContent,
                    muted = false,
                )
            }
        }
    }
}

@Composable
internal fun MergeTextPreviewBlock(
    label: String,
    text: String,
    muted: Boolean = false,
    highlight: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val bg = when {
        highlight -> colors.primaryContainer.copy(alpha = 0.25f)
        muted -> colors.surfaceContainerLow
        else -> colors.surfaceContainerLowest
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlight) colors.primary else colors.onSurfaceVariant,
        )
        SelectionContainer {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = if (muted) colors.onSurfaceVariant else colors.onSurface,
            )
        }
    }
}

@Composable
internal fun MergeInfoBanner(
    text: String,
    isWarning: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (isWarning) colors.tertiaryContainer.copy(alpha = 0.55f) else colors.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                if (isWarning) HugeIcons.Alert02 else HugeIcons.InformationCircle,
                contentDescription = null,
                modifier = Modifier.size(16.dp).padding(top = 1.dp),
                tint = if (isWarning) colors.onTertiaryContainer else colors.onSurfaceVariant,
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = if (isWarning) colors.onTertiaryContainer else colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun MergeBadge(
    text: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

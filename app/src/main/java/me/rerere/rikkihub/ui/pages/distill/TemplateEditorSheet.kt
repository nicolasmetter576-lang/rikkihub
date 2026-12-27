package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBuiltInTemplates
import me.rerere.rikkihub.data.distill.DistillFormatBlockInput
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.data.distill.DistillTemplateSaveResult
import me.rerere.rikkihub.data.distill.DistillTier
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle

internal val DistillTier.labelRes: Int
    get() = when (this) {
        DistillTier.BRIEF -> R.string.distill_template_brief
        DistillTier.DETAILED -> R.string.distill_template_detailed
        DistillTier.PROFESSIONAL -> R.string.distill_template_professional
    }

private enum class TemplateEditorSectionTab {
    PROMPTS,
    FORMAT,
}

/**
 * Full-featured modal sheet for viewing read-only built-in templates or editing user templates:
 * - General prompt + per-block prompts (no length caps, no character blacklists).
 * - Add / delete / rename / reorder / enable-disable / per-block tier switch ("局部选档") /
 *   per-block format override ("块内例外"), strictly keyed by immutable `block.id`.
 * - Independent Output Format settings (distinct from the 7th "格式" block).
 * - Duplicate as user template, restore baseline with instant undo, delete with non-retroactive notice.
 * - Live dual preview ("发给提炼模型" / "交给写作助手").
 * - Compare-and-update conflict resolution (keep mine / keep latest / save as copy).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TemplateEditorSheet(
    template: DistillTemplate,
    builtIns: DistillBuiltInTemplates,
    isDefault: Boolean,
    saving: Boolean,
    conflict: DistillTemplateSaveResult.Conflict?,
    sourceTextForPreview: String = "",
    currentStyleBlocksForPreview: List<DistillFormatBlockInput> = emptyList(),
    onSave: (draft: DistillTemplate, baseTemplate: DistillTemplate, forceOverwrite: Boolean) -> Unit,
    onDuplicate: (DistillTemplate) -> Unit,
    onDelete: (DistillTemplate) -> Unit,
    onSetDefault: (templateId: String) -> Unit,
    onClearConflict: () -> Unit,
    onCopyText: (String) -> Unit,
    onDismiss: () -> Unit,
    onExport: ((DistillTemplate) -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val readOnly = template.builtIn
    var baseSnapshot by remember(template.id, template.revision) { mutableStateOf(template) }
    var draft by remember(template.id, template.revision) { mutableStateOf(template) }
    var activeTab by remember(template.id) { mutableStateOf(TemplateEditorSectionTab.PROMPTS) }
    var expandedBlockIds by remember(template.id) {
        mutableStateOf(template.blocks.firstOrNull()?.id?.let(::setOf) ?: emptySet())
    }
    var undoSnapshot by remember(template.id) { mutableStateOf<DistillTemplate?>(null) }
    var editingOverrideBlockId by remember { mutableStateOf<String?>(null) }
    var showAddBlockDialog by remember { mutableStateOf(false) }
    var showRestoreDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showPreviewSheet by remember { mutableStateOf(false) }

    val hasChanges = !readOnly && draft != baseSnapshot

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.9f)
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Header: template title + read-only/custom badge + dual preview button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = draft.name.ifBlank {
                                stringResource(
                                    draft.tier.labelRes,
                                )
                            },
                            style = MaterialTheme.typography.compactSheetTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(
                                if (readOnly) R.string.distill_template_builtin_readonly
                                else R.string.distill_template_unaffected_note,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                        )
                    }
                    OutlinedButton(
                        onClick = { showPreviewSheet = true },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_template_open_preview"),
                    ) {
                        Icon(HugeIcons.Eye, null, modifier = Modifier.size(15.dp))
                        Text(
                            text = stringResource(R.string.distill_preview_title),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }

                // Quick actions strip (duplicate / set default / restore / delete)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val copyName = stringResource(R.string.distill_template_duplicate_name, draft.name)
                    CliChoiceChip(
                        label = stringResource(R.string.distill_template_duplicate),
                        selected = false,
                        enabled = !saving,
                        onClick = { onDuplicate(draft.duplicateAsUserTemplate(newName = copyName)) },
                        modifier = Modifier.testTag("distill_template_duplicate"),
                    )
                    if (!isDefault) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_template_set_default),
                            selected = false,
                            enabled = !saving,
                            onClick = { onSetDefault(template.id) },
                            modifier = Modifier.testTag("distill_template_set_default"),
                        )
                    }
                    if (onExport != null) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_exchange_template_export),
                            selected = false,
                            enabled = !saving && !hasChanges,
                            onClick = { onExport(template) },
                            modifier = Modifier.testTag("distill_template_export"),
                        )
                    }
                    if (!readOnly) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_template_restore_default),
                            selected = false,
                            enabled = !saving,
                            onClick = { showRestoreDialog = true },
                            modifier = Modifier.testTag("distill_template_restore"),
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.delete),
                            selected = false,
                            enabled = !saving,
                            onClick = { showDeleteDialog = true },
                            modifier = Modifier.testTag("distill_template_delete"),
                        )
                    }
                }

                // Undo banner after restore or block deletion
                undoSnapshot?.let { previous ->
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier.fillMaxWidth().testTag("distill_template_undo_banner"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.distill_template_undo_available),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    draft = previous
                                    undoSnapshot = null
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.testTag("distill_template_undo_action"),
                            ) {
                                Text(stringResource(R.string.distill_undo))
                            }
                        }
                    }
                }

                // Compare-and-update conflict bar
                if (conflict != null) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                        modifier = Modifier.fillMaxWidth().testTag("distill_template_conflict_bar"),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_conflict_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error,
                            )
                            Text(
                                text = stringResource(R.string.distill_conflict_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_conflict_keep_mine),
                                    selected = false,
                                    onClick = { onSave(draft, baseSnapshot, true) },
                                )
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_conflict_keep_latest),
                                    selected = false,
                                    onClick = {
                                        baseSnapshot = conflict.currentTemplate
                                        draft = conflict.currentTemplate
                                        onClearConflict()
                                    },
                                )
                                val copyName = stringResource(R.string.distill_template_duplicate_name, draft.name)
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_conflict_save_copy),
                                    selected = false,
                                    onClick = {
                                        onClearConflict()
                                        onDuplicate(draft.duplicateAsUserTemplate(newName = copyName))
                                    },
                                )
                            }
                        }
                    }
                }

                // Prompts vs Output Format tabs
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = activeTab == TemplateEditorSectionTab.PROMPTS,
                        onClick = { activeTab = TemplateEditorSectionTab.PROMPTS },
                        shape = segmentShape(0, 2),
                        modifier = Modifier.testTag("distill_template_tab_prompts"),
                    ) {
                        Text(stringResource(R.string.distill_template_tab_prompts))
                    }
                    SegmentedButton(
                        selected = activeTab == TemplateEditorSectionTab.FORMAT,
                        onClick = { activeTab = TemplateEditorSectionTab.FORMAT },
                        shape = segmentShape(1, 2),
                        modifier = Modifier.testTag("distill_template_tab_format"),
                    ) {
                        Text(stringResource(R.string.distill_template_tab_format))
                    }
                }

                // Scrollable editor body
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    when (activeTab) {
                        TemplateEditorSectionTab.PROMPTS -> {
                            if (!readOnly) {
                                OutlinedTextField(
                                    value = draft.name,
                                    onValueChange = { draft = draft.withRenamed(it) },
                                    label = { Text(stringResource(R.string.distill_meta_name)) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth().testTag("distill_template_name_input"),
                                )
                            }

                            OutlinedTextField(
                                value = draft.generalPrompt,
                                onValueChange = { if (!readOnly) draft = draft.withGeneralPrompt(it) },
                                label = { Text(stringResource(R.string.distill_template_general_prompt)) },
                                readOnly = readOnly,
                                minLines = 3,
                                maxLines = 12,
                                modifier = Modifier.fillMaxWidth().testTag("distill_template_general_input"),
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_template_blocks_title, draft.blocks.size),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (!readOnly) {
                                    TextButton(
                                        onClick = { showAddBlockDialog = true },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.testTag("distill_template_add_block"),
                                    ) {
                                        Icon(HugeIcons.Add01, null, modifier = Modifier.size(15.dp))
                                        Text(
                                            text = stringResource(R.string.distill_template_add_block),
                                            modifier = Modifier.padding(start = 4.dp),
                                        )
                                    }
                                }
                            }

                            draft.blocks.forEachIndexed { index, block ->
                                TemplateBlockEditorCard(
                                    index = index,
                                    totalCount = draft.blocks.size,
                                    block = block,
                                    templateTier = draft.tier,
                                    expanded = block.id in expandedBlockIds,
                                    readOnly = readOnly,
                                    onToggleExpand = {
                                        expandedBlockIds = if (block.id in expandedBlockIds) {
                                            expandedBlockIds - block.id
                                        } else {
                                            expandedBlockIds + block.id
                                        }
                                    },
                                    onToggleEnabled = { enabled ->
                                        draft = draft.withBlockEnabled(block.id, enabled)
                                    },
                                    onRename = { newTitle ->
                                        draft = draft.withBlockRenamed(block.id, newTitle)
                                    },
                                    onPromptChange = { newPrompt ->
                                        draft = draft.withBlockPrompt(block.id, newPrompt)
                                    },
                                    onTierChange = { targetTier ->
                                        draft = draft.withBlockTier(block.id, targetTier, builtIns)
                                    },
                                    onMoveUp = {
                                        draft = draft.withMovedBlock(index, index - 1)
                                    },
                                    onMoveDown = {
                                        draft = draft.withMovedBlock(index, index + 1)
                                    },
                                    onEditFormatOverride = {
                                        editingOverrideBlockId = block.id
                                    },
                                    onDelete = {
                                        undoSnapshot = draft
                                        draft = draft.withRemovedBlock(block.id)
                                    },
                                )
                            }
                        }

                        TemplateEditorSectionTab.FORMAT -> {
                            TemplateFormatEditorSection(
                                format = draft.outputFormat,
                                onFormatChange = { draft = draft.withOutputFormat(it) },
                                readOnly = readOnly,
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = AppSpacing.xs),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        enabled = !saving,
                    ) {
                        Text(stringResource(if (readOnly) R.string.distill_close else R.string.distill_cancel))
                    }
                    if (!readOnly) {
                        Button(
                            onClick = { onSave(draft, baseSnapshot, false) },
                            enabled = !saving && hasChanges && draft.name.isNotBlank() && draft.blocks.isNotEmpty(),
                            modifier = Modifier.padding(start = 8.dp).testTag("distill_template_save"),
                        ) {
                            Text(stringResource(if (saving) R.string.distill_saving else R.string.distill_save))
                        }
                    }
                }
            }
        }
    }

    editingOverrideBlockId?.let { blockId ->
        val block = draft.findBlock(blockId)
        if (block != null) {
            TemplateBlockFormatOverrideSheet(
                blockTitle = block.title,
                globalFormat = draft.outputFormat,
                initialOverride = block.formatOverride,
                readOnly = readOnly,
                onSave = { nextOverride ->
                    draft = draft.withBlockFormatOverride(blockId, nextOverride)
                },
                onDismiss = { editingOverrideBlockId = null },
            )
        } else {
            editingOverrideBlockId = null
        }
    }

    if (showAddBlockDialog && !readOnly) {
        AddTemplateBlockDialog(
            onConfirm = { title, prompt ->
                val updated = draft.withAddedBlock(title = title.trim(), prompt = prompt)
                val addedId = updated.blocks.lastOrNull()?.id
                draft = updated
                if (addedId != null) expandedBlockIds = expandedBlockIds + addedId
                showAddBlockDialog = false
            },
            onDismiss = { showAddBlockDialog = false },
        )
    }

    if (showRestoreDialog && !readOnly) {
        RestoreTemplateBaselineDialog(
            defaultTier = draft.tier,
            onRestore = { targetTier ->
                undoSnapshot = draft
                draft = draft.restoreFrom(builtIns.forTier(targetTier), preserveMetadata = true)
                showRestoreDialog = false
            },
            onDismiss = { showRestoreDialog = false },
        )
    }

    if (showDeleteDialog && !readOnly) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(stringResource(R.string.distill_template_delete_title)) },
            text = {
                Text(stringResource(R.string.distill_template_delete_confirm, draft.name))
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteDialog = false
                        onDelete(template)
                    },
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text(stringResource(R.string.distill_cancel))
                }
            },
        )
    }

    if (showPreviewSheet) {
        TemplateDualPreviewSheet(
            template = draft,
            builtIns = builtIns,
            sourceText = sourceTextForPreview,
            currentStyleBlocks = currentStyleBlocksForPreview,
            onCopyText = onCopyText,
            onDismiss = { showPreviewSheet = false },
            initialTab = if (activeTab == TemplateEditorSectionTab.FORMAT) {
                DistillPreviewTab.TO_ASSISTANT
            } else {
                DistillPreviewTab.TO_MODEL
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TemplateBlockEditorCard(
    index: Int,
    totalCount: Int,
    block: DistillTemplateBlock,
    templateTier: DistillTier,
    expanded: Boolean,
    readOnly: Boolean,
    onToggleExpand: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onRename: (String) -> Unit,
    onPromptChange: (String) -> Unit,
    onTierChange: (DistillTier) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onEditFormatOverride: () -> Unit,
    onDelete: () -> Unit,
) {
    val activeTier = block.effectiveTier(templateTier)
    val hasFormatOverride = block.formatOverride != null && !block.formatOverride.isEmpty
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_template_block_${block.id}"),
        border = if (!block.enabled) {
            BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        } else null,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "${index + 1}. ${block.title}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = if (block.enabled) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (hasFormatOverride) {
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_format_override_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    if (!expanded && block.prompt.isNotBlank()) {
                        Text(
                            text = block.prompt.lineSequence().firstOrNull().orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Switch(
                    checked = block.enabled,
                    onCheckedChange = if (readOnly) null else onToggleEnabled,
                    enabled = !readOnly,
                    size = SwitchSize.Small,
                    contentDescription = block.title,
                    modifier = Modifier.testTag("distill_template_block_enable_${block.id}"),
                )

                TextButton(
                    onClick = onToggleExpand,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (expanded) R.string.distill_collapse_card else R.string.distill_expand_card,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }

            if (expanded) {
                if (!readOnly) {
                    OutlinedTextField(
                        value = block.title,
                        onValueChange = onRename,
                        label = { Text(stringResource(R.string.distill_template_block_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("distill_template_block_title_${block.id}"),
                    )
                }

                // Per-block tier switch ("局部选档"), format override, reorder, delete
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DistillTier.entries.forEach { tier ->
                        CliChoiceChip(
                            label = stringResource(tier.labelRes),
                            selected = activeTier == tier,
                            enabled = !readOnly,
                            onClick = { onTierChange(tier) },
                            modifier = Modifier.testTag("distill_template_block_tier_${tier.name.lowercase()}_${block.id}"),
                        )
                    }
                    CliChoiceChip(
                        label = stringResource(R.string.distill_format_block_override_action),
                        selected = hasFormatOverride,
                        onClick = onEditFormatOverride,
                        modifier = Modifier.testTag("distill_template_block_format_${block.id}"),
                    )
                    if (!readOnly) {
                        if (index > 0) {
                            IconButton(
                                onClick = onMoveUp,
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    HugeIcons.ArrowUp01,
                                    stringResource(R.string.distill_move_up),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        if (index < totalCount - 1) {
                            IconButton(
                                onClick = onMoveDown,
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    HugeIcons.ArrowDown01,
                                    stringResource(R.string.distill_move_down),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        if (totalCount > 1) {
                            IconButton(
                                onClick = onDelete,
                                modifier = Modifier.size(28.dp).testTag("distill_template_block_delete_${block.id}"),
                            ) {
                                Icon(
                                    HugeIcons.Delete01,
                                    stringResource(R.string.delete),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = block.prompt,
                    onValueChange = { if (!readOnly) onPromptChange(it) },
                    label = { Text(stringResource(R.string.distill_template_block_prompt)) },
                    readOnly = readOnly,
                    minLines = 3,
                    maxLines = 14,
                    modifier = Modifier.fillMaxWidth().testTag("distill_template_block_prompt_${block.id}"),
                )
            }
        }
    }
}

@Composable
private fun AddTemplateBlockDialog(
    onConfirm: (title: String, prompt: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.distill_template_add_block)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.distill_template_block_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("distill_add_block_title"),
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text(stringResource(R.string.distill_template_block_prompt)) },
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth().testTag("distill_add_block_prompt"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(title, prompt) },
                enabled = title.isNotBlank(),
                modifier = Modifier.testTag("distill_add_block_confirm"),
            ) {
                Text(stringResource(R.string.add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.distill_cancel))
            }
        },
    )
}

@Composable
private fun RestoreTemplateBaselineDialog(
    defaultTier: DistillTier,
    onRestore: (DistillTier) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedTier by remember { mutableStateOf(defaultTier) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.distill_template_restore_default)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.distill_template_restore_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    DistillTier.entries.forEachIndexed { index, tier ->
                        SegmentedButton(
                            selected = selectedTier == tier,
                            onClick = { selectedTier = tier },
                            shape = segmentShape(index, DistillTier.entries.size),
                        ) {
                            Text(stringResource(tier.labelRes))
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onRestore(selectedTier) }) {
                Text(stringResource(R.string.distill_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.distill_cancel))
            }
        },
    )
}

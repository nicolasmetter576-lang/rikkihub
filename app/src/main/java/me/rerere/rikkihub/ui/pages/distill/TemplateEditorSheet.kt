package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlockFormatOverride
import me.rerere.rikkihub.data.distill.DistillBuiltInTemplates
import me.rerere.rikkihub.data.distill.DistillFormatBlockInput
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.data.distill.DistillTemplateSaveResult
import me.rerere.rikkihub.data.distill.DistillTier
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle

internal val DistillTier.labelRes: Int
    get() = when (this) {
        DistillTier.BRIEF -> R.string.distill_template_brief
        DistillTier.DETAILED -> R.string.distill_template_detailed
        DistillTier.PROFESSIONAL -> R.string.distill_template_professional
    }

internal enum class TemplateEditorSectionTab {
    PROMPTS,
    FORMAT,
}

/**
 * Uncommitted working copy & UI layer state for editing a single [DistillTemplate].
 * Hoisted by [TemplateSettingsContent] so switching to preview, returning a layer, or resolving
 * conflicts never loses draft text, block order, expanded state, or scroll anchor.
 */
internal data class TemplateEditorSessionState(
    val templateId: String,
    val baseSnapshot: DistillTemplate,
    val draft: DistillTemplate,
    val activeTab: TemplateEditorSectionTab = TemplateEditorSectionTab.PROMPTS,
    val expandedBlockIds: Set<String> = baseSnapshot.blocks.firstOrNull()?.id?.let(::setOf) ?: emptySet(),
    val expandedFormatOverrideBlockId: String? = null,
    val undoSnapshot: DistillTemplate? = null,
    val showPreview: Boolean = false,
    val previewInitialTab: DistillPreviewTab = DistillPreviewTab.TO_MODEL,
    val showAddBlockPanel: Boolean = false,
    val showRestorePanel: Boolean = false,
    val showDeleteConfirm: Boolean = false,
) {
    val hasChanges: Boolean
        get() = !baseSnapshot.builtIn && draft != baseSnapshot

    val hasInnerLayer: Boolean
        get() = showPreview || showDeleteConfirm || showRestorePanel || showAddBlockPanel

    fun popInnerLayer(): TemplateEditorSessionState? = when {
        showPreview -> copy(showPreview = false)
        showDeleteConfirm -> copy(showDeleteConfirm = false)
        showRestorePanel -> copy(showRestorePanel = false)
        showAddBlockPanel -> copy(showAddBlockPanel = false)
        else -> null
    }

    companion object {
        fun initial(template: DistillTemplate): TemplateEditorSessionState = TemplateEditorSessionState(
            templateId = template.id,
            baseSnapshot = template,
            draft = template,
        )
    }
}

/**
 * Full-featured template editor content (no modal sheet or centered dialog inside).
 * Mounted in-page inside [TemplateSettingsContent] or hosted inside a single [ModalBottomSheet]
 * by [TemplateEditorSheet] for external callers (e.g. Source tab).
 *
 * - Per-block formatting expands in-place inside the block (no second modal sheet).
 * - Dual preview replaces the editor content in-place and returns to the exact scroll offset.
 * - Add block, restore baseline, and delete confirmation expand in-place (no centered AlertDialog).
 * - Built-in read-only templates render clean selectable prose + a clear "复制一份来改" action.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TemplateEditorContent(
    template: DistillTemplate,
    sessionState: TemplateEditorSessionState,
    onSessionStateChange: (TemplateEditorSessionState) -> Unit,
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
    modifier: Modifier = Modifier,
    editorScrollState: ScrollState = rememberScrollState(),
    showHeader: Boolean = true,
    onExport: ((DistillTemplate) -> Unit)? = null,
    onShowHint: ((String) -> Unit)? = null,
) {
    val readOnly = template.builtIn
    val draft = sessionState.draft
    val baseSnapshot = sessionState.baseSnapshot
    val hasChanges = sessionState.hasChanges
    val nameFocusRequester = remember { FocusRequester() }
    var inlineHint by remember(template.id, draft.name, draft.blocks.size, hasChanges) {
        mutableStateOf<String?>(null)
    }

    val missingNameMsg = stringResource(R.string.distill_settings_save_missing_name)
    val missingBlocksMsg = stringResource(R.string.distill_settings_save_missing_blocks)
    val noChangesMsg = stringResource(R.string.distill_settings_save_no_changes)
    val exportSaveFirstMsg = stringResource(R.string.distill_settings_export_save_first)

    fun notifyHint(message: String) {
        inlineHint = message
        onShowHint?.invoke(message)
    }

    fun openPreview(tab: DistillPreviewTab) {
        onSessionStateChange(
            sessionState.copy(
                showPreview = true,
                previewInitialTab = tab,
            ),
        )
    }

    fun updateDraft(nextDraft: DistillTemplate) {
        inlineHint = null
        onSessionStateChange(sessionState.copy(draft = nextDraft))
    }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (sessionState.showPreview) {
                if (showHeader) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(LocalDesign.current.corner))
                                .clickable { onSessionStateChange(sessionState.copy(showPreview = false)) }
                                .padding(horizontal = 4.dp, vertical = 6.dp),
                        ) {
                            Icon(HugeIcons.ArrowLeft01, null, modifier = Modifier.size(18.dp))
                            Text(
                                text = stringResource(R.string.distill_settings_back_to_edit),
                                fontSize = 14.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = stringResource(R.string.distill_preview_title),
                            style = MaterialTheme.typography.compactSheetTitle,
                        )
                    }
                }

                TemplateDualPreviewContent(
                    template = draft,
                    builtIns = builtIns,
                    sourceText = sourceTextForPreview,
                    currentStyleBlocks = currentStyleBlocksForPreview,
                    onCopyText = onCopyText,
                    initialTab = sessionState.previewInitialTab,
                    modifier = Modifier.weight(1f),
                )
            } else {
                if (showHeader) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = draft.name.ifBlank { stringResource(draft.tier.labelRes) },
                                style = MaterialTheme.typography.compactSheetTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            DistillSettingsTag(
                                text = stringResource(
                                    if (readOnly) R.string.distill_template_builtin_badge
                                    else R.string.distill_template_custom_badge,
                                ),
                                highlighted = !readOnly,
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                openPreview(
                                    if (sessionState.activeTab == TemplateEditorSectionTab.FORMAT) {
                                        DistillPreviewTab.TO_ASSISTANT
                                    } else {
                                        DistillPreviewTab.TO_MODEL
                                    },
                                )
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .testTag("distill_template_open_preview"),
                        ) {
                            Icon(HugeIcons.Eye, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(R.string.distill_preview_title),
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }
                }

                // Quick actions strip
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val copyName = stringResource(R.string.distill_template_duplicate_name, draft.name)
                    if (!readOnly) {
                        DistillSettingsChip(
                            label = stringResource(R.string.distill_template_duplicate),
                            selected = false,
                            enabled = !saving,
                            onClick = { onDuplicate(draft.duplicateAsUserTemplate(newName = copyName)) },
                            modifier = Modifier.testTag("distill_template_duplicate"),
                        )
                    }
                    if (!isDefault) {
                        DistillSettingsChip(
                            label = stringResource(R.string.distill_template_set_default),
                            selected = false,
                            enabled = !saving,
                            onClick = { onSetDefault(template.id) },
                            modifier = Modifier.testTag("distill_template_set_default"),
                        )
                    }
                    if (onExport != null) {
                        DistillSettingsChip(
                            label = stringResource(R.string.distill_exchange_template_export),
                            selected = false,
                            enabled = !saving,
                            onClick = {
                                if (hasChanges) {
                                    notifyHint(exportSaveFirstMsg)
                                } else {
                                    onExport(template)
                                }
                            },
                            modifier = Modifier.testTag("distill_template_export"),
                        )
                    }
                    if (!readOnly) {
                        DistillSettingsChip(
                            label = stringResource(R.string.distill_template_restore_default),
                            selected = sessionState.showRestorePanel,
                            enabled = !saving,
                            onClick = {
                                onSessionStateChange(
                                    sessionState.copy(
                                        showRestorePanel = !sessionState.showRestorePanel,
                                        showDeleteConfirm = false,
                                    ),
                                )
                            },
                            modifier = Modifier.testTag("distill_template_restore"),
                        )
                        if (hasChanges) {
                            DistillSettingsChip(
                                label = stringResource(R.string.distill_settings_discard_unsaved),
                                selected = false,
                                enabled = !saving,
                                onClick = {
                                    inlineHint = null
                                    onClearConflict()
                                    onSessionStateChange(
                                        sessionState.copy(
                                            draft = baseSnapshot,
                                            undoSnapshot = null,
                                            showRestorePanel = false,
                                            showDeleteConfirm = false,
                                            showAddBlockPanel = false,
                                        ),
                                    )
                                },
                                modifier = Modifier.testTag("distill_template_discard"),
                            )
                        }
                        DistillSettingsChip(
                            label = stringResource(R.string.delete),
                            selected = sessionState.showDeleteConfirm,
                            enabled = !saving,
                            onClick = {
                                onSessionStateChange(
                                    sessionState.copy(
                                        showDeleteConfirm = !sessionState.showDeleteConfirm,
                                        showRestorePanel = false,
                                    ),
                                )
                            },
                            modifier = Modifier.testTag("distill_template_delete"),
                        )
                    }
                }

                // Inline Restore Baseline Panel (replaces centered AlertDialog)
                if (sessionState.showRestorePanel && !readOnly) {
                    InlineRestoreBaselinePanel(
                        defaultTier = draft.tier,
                        onRestore = { targetTier ->
                            inlineHint = null
                            onSessionStateChange(
                                sessionState.copy(
                                    undoSnapshot = draft,
                                    draft = draft.restoreFrom(builtIns.forTier(targetTier), preserveMetadata = true),
                                    showRestorePanel = false,
                                ),
                            )
                        },
                        onCancel = { onSessionStateChange(sessionState.copy(showRestorePanel = false)) },
                    )
                }

                // Inline Delete Confirmation Panel (replaces centered AlertDialog)
                if (sessionState.showDeleteConfirm && !readOnly) {
                    val shape = RoundedCornerShape(LocalDesign.current.corner)
                    Surface(
                        shape = shape,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .amoledOutline(shape)
                            .testTag("distill_template_delete_inline"),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_template_delete_title),
                                fontSize = 14.5.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.error,
                            )
                            Text(
                                text = stringResource(R.string.distill_template_delete_confirm, draft.name),
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    onClick = {
                                        onSessionStateChange(sessionState.copy(showDeleteConfirm = false))
                                    },
                                ) {
                                    Text(stringResource(R.string.distill_cancel))
                                }
                                TextButton(
                                    onClick = {
                                        onSessionStateChange(sessionState.copy(showDeleteConfirm = false))
                                        onDelete(template)
                                    },
                                    modifier = Modifier.testTag("distill_template_delete_confirm"),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_settings_confirm_delete),
                                        color = MaterialTheme.colorScheme.error,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    }
                }

                // Undo banner after restore or block deletion
                sessionState.undoSnapshot?.let { previous ->
                    val shape = RoundedCornerShape(LocalDesign.current.corner)
                    Surface(
                        shape = shape,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .amoledOutline(shape)
                            .testTag("distill_template_undo_banner"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.distill_template_undo_available),
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    onSessionStateChange(
                                        sessionState.copy(
                                            draft = previous,
                                            undoSnapshot = null,
                                        ),
                                    )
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
                    val shape = RoundedCornerShape(LocalDesign.current.corner)
                    Surface(
                        shape = shape,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .amoledOutline(shape)
                            .testTag("distill_template_conflict_bar"),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_conflict_title),
                                fontSize = 14.5.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.error,
                            )
                            Text(
                                text = stringResource(R.string.distill_conflict_desc),
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                DistillSettingsChip(
                                    label = stringResource(R.string.distill_conflict_keep_mine),
                                    selected = false,
                                    onClick = { onSave(draft, baseSnapshot, true) },
                                )
                                DistillSettingsChip(
                                    label = stringResource(R.string.distill_conflict_keep_latest),
                                    selected = false,
                                    onClick = {
                                        onSessionStateChange(
                                            sessionState.copy(
                                                baseSnapshot = conflict.currentTemplate,
                                                draft = conflict.currentTemplate,
                                            ),
                                        )
                                        onClearConflict()
                                    },
                                )
                                val copyName = stringResource(R.string.distill_template_duplicate_name, draft.name)
                                DistillSettingsChip(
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

                // Prompts vs Output Format segmented strip
                DistillSegmentedStrip(
                    options = TemplateEditorSectionTab.entries,
                    selected = sessionState.activeTab,
                    label = { tab ->
                        when (tab) {
                            TemplateEditorSectionTab.PROMPTS -> stringResource(R.string.distill_template_tab_prompts)
                            TemplateEditorSectionTab.FORMAT -> stringResource(R.string.distill_template_tab_format)
                        }
                    },
                    onSelect = { tab -> onSessionStateChange(sessionState.copy(activeTab = tab)) },
                    optionTag = { tab ->
                        when (tab) {
                            TemplateEditorSectionTab.PROMPTS -> "distill_template_tab_prompts"
                            TemplateEditorSectionTab.FORMAT -> "distill_template_tab_format"
                        }
                    },
                )

                // Scrollable editor body (hoisted scroll state survives preview round-trips)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(editorScrollState),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (sessionState.activeTab) {
                        TemplateEditorSectionTab.PROMPTS -> {
                            if (readOnly) {
                                ReadOnlyTemplatePromptsBody(
                                    draft = draft,
                                    expandedBlockIds = sessionState.expandedBlockIds,
                                    onToggleExpand = { blockId ->
                                        val next = if (blockId in sessionState.expandedBlockIds) {
                                            sessionState.expandedBlockIds - blockId
                                        } else {
                                            sessionState.expandedBlockIds + blockId
                                        }
                                        onSessionStateChange(sessionState.copy(expandedBlockIds = next))
                                    },
                                )
                            } else {
                                OutlinedTextField(
                                    value = draft.name,
                                    onValueChange = { updateDraft(draft.withRenamed(it)) },
                                    label = { Text(stringResource(R.string.distill_meta_name)) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(nameFocusRequester)
                                        .testTag("distill_template_name_input"),
                                )

                                OutlinedTextField(
                                    value = draft.generalPrompt,
                                    onValueChange = { updateDraft(draft.withGeneralPrompt(it)) },
                                    label = { Text(stringResource(R.string.distill_template_general_prompt)) },
                                    minLines = 3,
                                    maxLines = 12,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("distill_template_general_input"),
                                )

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_template_blocks_title, draft.blocks.size),
                                        fontSize = 14.5.sp,
                                        lineHeight = 19.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    TextButton(
                                        onClick = {
                                            onSessionStateChange(
                                                sessionState.copy(showAddBlockPanel = !sessionState.showAddBlockPanel),
                                            )
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.testTag("distill_template_add_block"),
                                    ) {
                                        Icon(HugeIcons.Add01, null, modifier = Modifier.size(15.dp))
                                        Text(
                                            text = stringResource(R.string.distill_template_add_block),
                                            fontSize = 13.sp,
                                            lineHeight = 18.sp,
                                            modifier = Modifier.padding(start = 4.dp),
                                        )
                                    }
                                }

                                if (sessionState.showAddBlockPanel) {
                                    InlineAddTemplateBlockPanel(
                                        onConfirm = { title, prompt ->
                                            val updated = draft.withAddedBlock(title = title.trim(), prompt = prompt)
                                            val addedId = updated.blocks.lastOrNull()?.id
                                            inlineHint = null
                                            onSessionStateChange(
                                                sessionState.copy(
                                                    draft = updated,
                                                    expandedBlockIds = if (addedId != null) {
                                                        sessionState.expandedBlockIds + addedId
                                                    } else {
                                                        sessionState.expandedBlockIds
                                                    },
                                                    showAddBlockPanel = false,
                                                ),
                                            )
                                        },
                                        onCancel = {
                                            onSessionStateChange(sessionState.copy(showAddBlockPanel = false))
                                        },
                                    )
                                }

                                draft.blocks.forEachIndexed { index, block ->
                                    if (index > 0) DistillSettingsDivider()
                                    TemplateBlockEditorItem(
                                        index = index,
                                        totalCount = draft.blocks.size,
                                        block = block,
                                        templateTier = draft.tier,
                                        globalFormat = draft.outputFormat,
                                        expanded = block.id in sessionState.expandedBlockIds,
                                        formatOverrideExpanded = sessionState.expandedFormatOverrideBlockId == block.id,
                                        onToggleExpand = {
                                            val next = if (block.id in sessionState.expandedBlockIds) {
                                                sessionState.expandedBlockIds - block.id
                                            } else {
                                                sessionState.expandedBlockIds + block.id
                                            }
                                            val nextOverrideId = if (block.id !in next &&
                                                sessionState.expandedFormatOverrideBlockId == block.id
                                            ) {
                                                null
                                            } else {
                                                sessionState.expandedFormatOverrideBlockId
                                            }
                                            onSessionStateChange(
                                                sessionState.copy(
                                                    expandedBlockIds = next,
                                                    expandedFormatOverrideBlockId = nextOverrideId,
                                                ),
                                            )
                                        },
                                        onToggleEnabled = { enabled ->
                                            updateDraft(draft.withBlockEnabled(block.id, enabled))
                                        },
                                        onRename = { newTitle ->
                                            updateDraft(draft.withBlockRenamed(block.id, newTitle))
                                        },
                                        onPromptChange = { newPrompt ->
                                            updateDraft(draft.withBlockPrompt(block.id, newPrompt))
                                        },
                                        onTierChange = { targetTier ->
                                            updateDraft(draft.withBlockTier(block.id, targetTier, builtIns))
                                        },
                                        onMoveUp = {
                                            updateDraft(draft.withMovedBlock(index, index - 1))
                                        },
                                        onMoveDown = {
                                            updateDraft(draft.withMovedBlock(index, index + 1))
                                        },
                                        onToggleFormatOverride = {
                                            val nextId = if (sessionState.expandedFormatOverrideBlockId == block.id) {
                                                null
                                            } else {
                                                block.id
                                            }
                                            onSessionStateChange(
                                                sessionState.copy(expandedFormatOverrideBlockId = nextId),
                                            )
                                        },
                                        onFormatOverrideChange = { nextOverride ->
                                            updateDraft(draft.withBlockFormatOverride(block.id, nextOverride))
                                        },
                                        onDelete = {
                                            inlineHint = null
                                            onSessionStateChange(
                                                sessionState.copy(
                                                    undoSnapshot = draft,
                                                    draft = draft.withRemovedBlock(block.id),
                                                    expandedFormatOverrideBlockId =
                                                        sessionState.expandedFormatOverrideBlockId.takeUnless { it == block.id },
                                                ),
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        TemplateEditorSectionTab.FORMAT -> {
                            TemplateFormatEditorSection(
                                format = draft.outputFormat,
                                onFormatChange = { updateDraft(draft.withOutputFormat(it)) },
                                readOnly = readOnly,
                                onOpenFullPreview = { openPreview(DistillPreviewTab.TO_ASSISTANT) },
                            )
                        }
                    }
                }

                inlineHint?.let { hint ->
                    Text(
                        text = hint,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("distill_template_inline_hint"),
                    )
                }

                DistillSettingsDivider()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = AppSpacing.xs),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (readOnly) {
                        if (showHeader) {
                            TextButton(
                                onClick = onDismiss,
                                enabled = !saving,
                            ) {
                                Text(stringResource(R.string.distill_close))
                            }
                        }
                        val copyName = stringResource(R.string.distill_template_duplicate_name, draft.name)
                        DistillSettingsPrimaryButton(
                            text = stringResource(R.string.distill_settings_duplicate_to_edit),
                            onClick = { onDuplicate(draft.duplicateAsUserTemplate(newName = copyName)) },
                            busy = saving,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("distill_template_duplicate_to_edit"),
                        )
                    } else {
                        if (showHeader) {
                            TextButton(
                                onClick = onDismiss,
                                enabled = !saving,
                            ) {
                                Text(stringResource(R.string.distill_cancel))
                            }
                        }
                        val canSave = !saving && hasChanges && draft.name.isNotBlank() && draft.blocks.isNotEmpty()
                        DistillSettingsPrimaryButton(
                            text = stringResource(if (saving) R.string.distill_saving else R.string.distill_save),
                            ready = canSave,
                            busy = saving,
                            onClick = {
                                when {
                                    draft.name.isBlank() -> {
                                        notifyHint(missingNameMsg)
                                        if (sessionState.activeTab != TemplateEditorSectionTab.PROMPTS) {
                                            onSessionStateChange(
                                                sessionState.copy(activeTab = TemplateEditorSectionTab.PROMPTS),
                                            )
                                        } else {
                                            runCatching { nameFocusRequester.requestFocus() }
                                        }
                                    }
                                    draft.blocks.isEmpty() -> notifyHint(missingBlocksMsg)
                                    !hasChanges -> notifyHint(noChangesMsg)
                                    else -> {
                                        inlineHint = null
                                        onSave(draft, baseSnapshot, false)
                                    }
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("distill_template_save"),
                        )
                    }
                }
            }
        }
    }
}

/** Edits left behind when the sheet is dismissed without cancelling; a saved template gets a new revision and key. */
private val sheetTemplateDrafts = HashMap<String, TemplateEditorSessionState>()

/**
 * Modal bottom sheet host for external callers (e.g. Source tab).
 * Uses a single [ModalBottomSheet] with all sub-views (block format override, dual preview,
 * add block, restore, delete) handled in-place — never stacks a second sheet or AlertDialog.
 */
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
    val draftKey = remember(template.id) { "${template.id}:${template.revision}" }
    var sessionState by remember(template.id) {
        mutableStateOf(sheetTemplateDrafts[draftKey] ?: TemplateEditorSessionState.initial(template))
    }
    DisposableEffect(draftKey) {
        onDispose {
            if (sessionState.hasChanges) sheetTemplateDrafts[draftKey] = sessionState
            else sheetTemplateDrafts.remove(draftKey)
        }
    }
    LaunchedEffect(template) {
        if (!sessionState.hasChanges && template.revision != sessionState.baseSnapshot.revision) {
            sessionState = sessionState.copy(baseSnapshot = template, draft = template)
        }
    }
    val editorScrollState = remember(template.id) { ScrollState(0) }

    val scope = rememberCoroutineScope()
    ModalBottomSheet(
        onDismissRequest = {
            val popped = sessionState.popInnerLayer()
            if (popped != null) {
                sessionState = popped
                scope.launch { sheetState.show() }
            } else {
                onDismiss()
            }
        },
        sheetState = sheetState,
    ) {
        BackHandler(enabled = sessionState.hasInnerLayer) {
            sessionState.popInnerLayer()?.let { sessionState = it }
        }
        TemplateEditorContent(
            template = template,
            sessionState = sessionState,
            onSessionStateChange = { sessionState = it },
            builtIns = builtIns,
            isDefault = isDefault,
            saving = saving,
            conflict = conflict,
            sourceTextForPreview = sourceTextForPreview,
            currentStyleBlocksForPreview = currentStyleBlocksForPreview,
            onSave = onSave,
            onDuplicate = onDuplicate,
            onDelete = onDelete,
            onSetDefault = onSetDefault,
            onClearConflict = onClearConflict,
            onCopyText = onCopyText,
            onDismiss = {
                sessionState = TemplateEditorSessionState.initial(template)
                onDismiss()
            },
            editorScrollState = editorScrollState,
            showHeader = true,
            onExport = onExport,
            modifier = Modifier
                .fillMaxHeight(0.9f)
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
        )
    }
}

@Composable
private fun ReadOnlyTemplatePromptsBody(
    draft: DistillTemplate,
    expandedBlockIds: Set<String>,
    onToggleExpand: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (draft.generalPrompt.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.distill_template_general_prompt),
                    fontSize = 14.5.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                SelectionContainer {
                    Text(
                        text = draft.generalPrompt,
                        fontSize = 14.5.sp,
                        lineHeight = 23.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            DistillSettingsDivider()
        }

        Text(
            text = stringResource(R.string.distill_template_blocks_title, draft.blocks.size),
            fontSize = 14.5.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        draft.blocks.forEachIndexed { index, block ->
            if (index > 0) DistillSettingsDivider()
            val expanded = block.id in expandedBlockIds
            val hasFormatOverride = block.formatOverride != null && !block.formatOverride.isEmpty
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("distill_template_block_${block.id}"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp)
                        .clickable { onToggleExpand(block.id) }
                        .padding(vertical = 4.dp),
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
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (block.enabled) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!block.enabled) {
                                DistillSettingsTag(text = stringResource(R.string.distill_editor_disabled_badge))
                            }
                            if (hasFormatOverride) {
                                DistillSettingsTag(
                                    text = stringResource(R.string.distill_format_override_badge),
                                    highlighted = true,
                                )
                            }
                        }
                        if (!expanded && block.prompt.isNotBlank()) {
                            Text(
                                text = block.prompt.lineSequence().firstOrNull().orEmpty(),
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Icon(
                        imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = stringResource(
                            if (expanded) R.string.distill_collapse_card else R.string.distill_expand_card,
                        ),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }

                if (expanded) {
                    SelectionContainer {
                        Text(
                            text = block.prompt,
                            fontSize = 14.5.sp,
                            lineHeight = 23.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TemplateBlockEditorItem(
    index: Int,
    totalCount: Int,
    block: DistillTemplateBlock,
    templateTier: DistillTier,
    globalFormat: DistillOutputFormat,
    expanded: Boolean,
    formatOverrideExpanded: Boolean,
    onToggleExpand: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onRename: (String) -> Unit,
    onPromptChange: (String) -> Unit,
    onTierChange: (DistillTier) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggleFormatOverride: () -> Unit,
    onFormatOverrideChange: (DistillBlockFormatOverride?) -> Unit,
    onDelete: () -> Unit,
) {
    val activeTier = block.effectiveTier(templateTier)
    val hasFormatOverride = block.formatOverride != null && !block.formatOverride.isEmpty
    val showTierKeepHint = block.tierOverride != null || block.tierPrompts.size > 1

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .testTag("distill_template_block_${block.id}"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .clickable(onClick = onToggleExpand),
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
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (block.enabled) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (hasFormatOverride) {
                        DistillSettingsTag(
                            text = stringResource(R.string.distill_format_override_badge),
                            highlighted = true,
                        )
                    }
                }
                if (!expanded && block.prompt.isNotBlank()) {
                    Text(
                        text = block.prompt.lineSequence().firstOrNull().orEmpty(),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Switch(
                checked = block.enabled,
                onCheckedChange = onToggleEnabled,
                size = SwitchSize.Small,
                contentDescription = block.title,
                modifier = Modifier.testTag("distill_template_block_enable_${block.id}"),
            )

            Icon(
                imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                contentDescription = stringResource(
                    if (expanded) R.string.distill_collapse_card else R.string.distill_expand_card,
                ),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }

        if (expanded) {
            OutlinedTextField(
                value = block.title,
                onValueChange = onRename,
                label = { Text(stringResource(R.string.distill_template_block_name)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("distill_template_block_title_${block.id}"),
            )

            // Per-block detail tier with plain-language label
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_settings_block_detail_level),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DistillTier.entries.forEach { tier ->
                            DistillSettingsChip(
                                label = stringResource(tier.labelRes),
                                selected = activeTier == tier,
                                onClick = { onTierChange(tier) },
                                modifier = Modifier.testTag(
                                    "distill_template_block_tier_${tier.name.lowercase()}_${block.id}",
                                ),
                            )
                        }
                    }
                }
                if (showTierKeepHint) {
                    Text(
                        text = stringResource(R.string.distill_settings_block_detail_keep_note),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Block format override toggle + reorder + delete
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                DistillSettingsChip(
                    label = stringResource(R.string.distill_format_block_override_action),
                    selected = hasFormatOverride || formatOverrideExpanded,
                    onClick = onToggleFormatOverride,
                    modifier = Modifier.testTag("distill_template_block_format_${block.id}"),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (index > 0) {
                        IconButton(
                            onClick = onMoveUp,
                            modifier = Modifier.size(36.dp),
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
                            modifier = Modifier.size(36.dp),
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
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("distill_template_block_delete_${block.id}"),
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

            // In-place per-block format override expansion (zero nested modal sheet)
            if (formatOverrideExpanded) {
                val shape = RoundedCornerShape(LocalDesign.current.corner)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .amoledOutline(shape)
                        .padding(10.dp)
                        .testTag("distill_template_block_format_panel_${block.id}"),
                ) {
                    TemplateBlockFormatOverrideContent(
                        blockTitle = block.title,
                        globalFormat = globalFormat,
                        override = block.formatOverride,
                        readOnly = false,
                        onOverrideChange = onFormatOverrideChange,
                    )
                }
            }

            OutlinedTextField(
                value = block.prompt,
                onValueChange = onPromptChange,
                label = { Text(stringResource(R.string.distill_template_block_prompt)) },
                minLines = 3,
                maxLines = 14,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("distill_template_block_prompt_${block.id}"),
            )
        }
    }
}

@Composable
private fun InlineAddTemplateBlockPanel(
    onConfirm: (title: String, prompt: String) -> Unit,
    onCancel: () -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var missingTitleHint by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(LocalDesign.current.corner)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .amoledOutline(shape)
            .padding(10.dp)
            .testTag("distill_add_block_inline"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.distill_template_add_block),
            fontSize = 14.5.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold,
        )
        OutlinedTextField(
            value = title,
            onValueChange = {
                title = it
                if (it.isNotBlank()) missingTitleHint = false
            },
            label = { Text(stringResource(R.string.distill_template_block_name)) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("distill_add_block_title"),
        )
        OutlinedTextField(
            value = prompt,
            onValueChange = { prompt = it },
            label = { Text(stringResource(R.string.distill_template_block_prompt)) },
            minLines = 2,
            maxLines = 6,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("distill_add_block_prompt"),
        )
        if (missingTitleHint) {
            Text(
                text = stringResource(R.string.distill_settings_add_block_missing_name),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.distill_cancel))
            }
            TextButton(
                onClick = {
                    if (title.isBlank()) {
                        missingTitleHint = true
                    } else {
                        onConfirm(title, prompt)
                    }
                },
                modifier = Modifier.testTag("distill_add_block_confirm"),
            ) {
                Text(
                    text = stringResource(R.string.add),
                    color = if (title.isBlank()) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun InlineRestoreBaselinePanel(
    defaultTier: DistillTier,
    onRestore: (DistillTier) -> Unit,
    onCancel: () -> Unit,
) {
    var selectedTier by remember(defaultTier) { mutableStateOf(defaultTier) }
    val shape = RoundedCornerShape(LocalDesign.current.corner)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .amoledOutline(shape)
            .padding(10.dp)
            .testTag("distill_restore_baseline_inline"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.distill_template_restore_default),
            fontSize = 14.5.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = stringResource(R.string.distill_template_restore_desc),
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DistillSegmentedStrip(
            options = DistillTier.entries,
            selected = selectedTier,
            label = { tier -> stringResource(tier.labelRes) },
            onSelect = { selectedTier = it },
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.distill_cancel))
            }
            TextButton(
                onClick = { onRestore(selectedTier) },
                modifier = Modifier.testTag("distill_restore_baseline_confirm"),
            ) {
                Text(
                    text = stringResource(R.string.distill_confirm),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

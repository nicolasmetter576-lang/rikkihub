package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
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
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillAssistantPreview
import me.rerere.rikkihub.data.distill.DistillBlockFormatOverride
import me.rerere.rikkihub.data.distill.DistillBlockRunOverride
import me.rerere.rikkihub.data.distill.DistillBuiltInTemplates
import me.rerere.rikkihub.data.distill.DistillFormatBlockInput
import me.rerere.rikkihub.data.distill.DistillModelPreview
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillPrompt
import me.rerere.rikkihub.data.distill.DistillPromptRequest
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTextSelection
import me.rerere.rikkihub.data.distill.DistillTier
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle

internal enum class DistillPreviewTab {
    TO_MODEL,
    TO_ASSISTANT,
}

/**
 * Modal bottom sheet presenting the live local dual preview:
 * - "发给提炼模型": exact assembled system requirements + literal source text (or labeled sample).
 * - "交给写作助手": exact assistant prompt entry order, per-entry rendered text, and combined view.
 *
 * Pure local computation via [DistillPrompt]; switching tabs or tweaking presentation formatting
 * never triggers any model call.
 */
@Composable
internal fun TemplateDualPreviewSheet(
    template: DistillTemplate,
    builtIns: DistillBuiltInTemplates?,
    sourceText: String,
    sourceTitle: String? = null,
    selection: DistillTextSelection? = null,
    isSelectionScope: Boolean = false,
    isExcerpt: Boolean = false,
    sourceBeginningOnly: Boolean = false,
    sourceLoading: Boolean = false,
    selectedBlockIds: List<String>? = null,
    outputFormatOverride: DistillOutputFormat? = null,
    blockRunOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
    customInstruction: String = "",
    currentStyleBlocks: List<DistillFormatBlockInput> = emptyList(),
    requiresReExtraction: Boolean = false,
    onTriggerReExtract: (() -> Unit)? = null,
    onCopyText: (String) -> Unit,
    onDismiss: () -> Unit,
    initialTab: DistillPreviewTab = DistillPreviewTab.TO_MODEL,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.distill_preview_title),
                    style = MaterialTheme.typography.compactSheetTitle,
                )
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.distill_close))
                }
            }

            TemplateDualPreviewContent(
                template = template,
                builtIns = builtIns,
                sourceText = sourceText,
                sourceTitle = sourceTitle,
                selection = selection,
                isSelectionScope = isSelectionScope,
                isExcerpt = isExcerpt,
                sourceBeginningOnly = sourceBeginningOnly,
                sourceLoading = sourceLoading,
                selectedBlockIds = selectedBlockIds,
                outputFormatOverride = outputFormatOverride,
                blockRunOverrides = blockRunOverrides,
                customInstruction = customInstruction,
                currentStyleBlocks = currentStyleBlocks,
                requiresReExtraction = requiresReExtraction,
                onTriggerReExtract = onTriggerReExtract,
                onCopyText = onCopyText,
                initialTab = initialTab,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * Reusable dual-preview panel usable inside both the full-height modal sheet and inline template preview.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TemplateDualPreviewContent(
    template: DistillTemplate,
    builtIns: DistillBuiltInTemplates?,
    sourceText: String,
    sourceTitle: String? = null,
    selection: DistillTextSelection? = null,
    isSelectionScope: Boolean = false,
    isExcerpt: Boolean = false,
    sourceBeginningOnly: Boolean = false,
    sourceLoading: Boolean = false,
    selectedBlockIds: List<String>? = null,
    outputFormatOverride: DistillOutputFormat? = null,
    blockRunOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
    customInstruction: String = "",
    currentStyleBlocks: List<DistillFormatBlockInput> = emptyList(),
    requiresReExtraction: Boolean = false,
    onTriggerReExtract: (() -> Unit)? = null,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
    initialTab: DistillPreviewTab = DistillPreviewTab.TO_MODEL,
) {
    var activeTab by remember(initialTab) { mutableStateOf(initialTab) }
    var assistantCombinedView by remember { mutableStateOf(false) }

    val effectiveSource = remember(sourceText, isSelectionScope, selection) {
        if (isSelectionScope && selection != null && !selection.isEmpty) {
            DistillPrompt.sliceSourceText(sourceText, selection)
        } else {
            sourceText
        }
    }
    val effectiveIsSelectionScope = (isSelectionScope && selection != null && !selection.isEmpty) || isExcerpt

    val modelPreview = remember(
        template,
        builtIns,
        effectiveSource,
        sourceTitle,
        effectiveIsSelectionScope,
        selectedBlockIds,
        outputFormatOverride,
        blockRunOverrides,
        customInstruction,
    ) {
        DistillPrompt.previewForModel(
            request = DistillPromptRequest(
                template = template,
                sourceText = effectiveSource,
                sourceTitle = sourceTitle,
                isSelectionScope = effectiveIsSelectionScope,
                selectedBlockIds = selectedBlockIds,
                outputFormatOverride = outputFormatOverride,
                blockOverrides = blockRunOverrides,
                customInstruction = customInstruction,
                allowSampleSource = true,
            ),
            builtIns = builtIns,
        )
    }

    val assistantFormatOverrides = remember(blockRunOverrides) {
        buildMap<String, DistillBlockFormatOverride> {
            blockRunOverrides.forEach { (blockId, run) ->
                run.formatOverride?.let { put(blockId, it) }
            }
        }
    }

    val assistantPreview = remember(
        template,
        currentStyleBlocks,
        outputFormatOverride,
        assistantFormatOverrides,
    ) {
        DistillPrompt.previewForAssistant(
            template = template,
            currentBlocks = currentStyleBlocks,
            outputFormatOverride = outputFormatOverride,
            blockFormatOverrides = assistantFormatOverrides,
        )
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth().testTag("distill_preview_tabs"),
        ) {
            SegmentedButton(
                selected = activeTab == DistillPreviewTab.TO_MODEL,
                onClick = { activeTab = DistillPreviewTab.TO_MODEL },
                shape = segmentShape(0, 2),
                modifier = Modifier.testTag("distill_preview_tab_model"),
            ) {
                Text(
                    text = stringResource(R.string.distill_preview_to_distill_model),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SegmentedButton(
                selected = activeTab == DistillPreviewTab.TO_ASSISTANT,
                onClick = { activeTab = DistillPreviewTab.TO_ASSISTANT },
                shape = segmentShape(1, 2),
                modifier = Modifier.testTag("distill_preview_tab_assistant"),
            ) {
                Text(
                    text = stringResource(R.string.distill_preview_to_assistant),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (activeTab) {
                DistillPreviewTab.TO_MODEL -> {
                    ModelPreviewSection(
                        preview = modelPreview,
                        sourceBeginningOnly = sourceBeginningOnly,
                        sourceLoading = sourceLoading,
                        onCopyText = onCopyText,
                    )
                }
                DistillPreviewTab.TO_ASSISTANT -> {
                    AssistantPreviewSection(
                        preview = assistantPreview,
                        combinedView = assistantCombinedView,
                        onCombinedViewChange = { assistantCombinedView = it },
                        requiresReExtraction = requiresReExtraction,
                        onTriggerReExtract = onTriggerReExtract,
                        onCopyText = onCopyText,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelPreviewSection(
    preview: DistillModelPreview,
    sourceBeginningOnly: Boolean,
    sourceLoading: Boolean,
    onCopyText: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (preview.isSampleSource && !sourceLoading) {
                PreviewBadge(
                    text = stringResource(R.string.distill_preview_sample_badge),
                    emphasized = true,
                    tag = "distill_preview_model_sample_badge",
                )
            }
            if (sourceBeginningOnly) {
                PreviewBadge(
                    text = stringResource(R.string.distill_book_preview_beginning_only),
                    emphasized = true,
                    tag = "distill_preview_beginning_only_badge",
                )
            }
            PreviewBadge(
                text = preview.templateName.ifBlank {
                    stringResource(
                        if (preview.tier == DistillTier.DETAILED) R.string.distill_template_detailed
                        else R.string.distill_template_brief,
                    )
                },
            )
            PreviewBadge(
                text = stringResource(
                    if (preview.isSelectionScope) R.string.distill_source_scope_selection
                    else R.string.distill_source_scope_full,
                ),
            )
            PreviewBadge(
                text = stringResource(R.string.distill_preview_slot_count, preview.slots.size),
            )
        }

        PreviewTextBlock(
            title = stringResource(R.string.distill_preview_system_requirements),
            subtitle = null,
            text = preview.systemPrompt,
            onCopy = { onCopyText(preview.systemPrompt) },
            testTag = "distill_preview_system_prompt",
        )

        if (sourceLoading) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
        } else {
            val charSubtitle = stringResource(R.string.distill_preview_char_count, preview.sourceTextLength)
            val userSubtitle = if (sourceBeginningOnly) {
                "$charSubtitle · ${stringResource(R.string.distill_book_preview_beginning_only)}"
            } else {
                charSubtitle
            }
            PreviewTextBlock(
                title = stringResource(R.string.distill_preview_user_material),
                subtitle = userSubtitle,
                text = preview.userPrompt,
                onCopy = { onCopyText(preview.userPrompt) },
                testTag = "distill_preview_user_prompt",
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssistantPreviewSection(
    preview: DistillAssistantPreview,
    combinedView: Boolean,
    onCombinedViewChange: (Boolean) -> Unit,
    requiresReExtraction: Boolean,
    onTriggerReExtract: (() -> Unit)?,
    onCopyText: (String) -> Unit,
) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (preview.isSample) {
                        PreviewBadge(
                            text = stringResource(R.string.distill_preview_sample_badge),
                            emphasized = true,
                            tag = "distill_preview_assistant_sample_badge",
                        )
                    }
                    PreviewBadge(
                        text = stringResource(R.string.distill_preview_entry_count, preview.entries.size),
                    )
                    if (preview.omittedDisabledCount > 0) {
                        PreviewBadge(
                            text = stringResource(
                                R.string.distill_preview_omitted_disabled,
                                preview.omittedDisabledCount,
                            ),
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_preview_by_entry),
                        selected = !combinedView,
                        onClick = { onCombinedViewChange(false) },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_preview_combined),
                        selected = combinedView,
                        onClick = { onCombinedViewChange(true) },
                    )
                }
            }

            if (requiresReExtraction) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_format_reextract_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                        if (onTriggerReExtract != null) {
                            TextButton(
                                onClick = onTriggerReExtract,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_source_restart),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }

            if (preview.entries.isEmpty()) {
                Text(
                    text = stringResource(R.string.distill_preview_empty_entries),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (combinedView) {
                PreviewTextBlock(
                    title = stringResource(R.string.distill_preview_combined),
                    subtitle = stringResource(R.string.distill_preview_char_count, preview.combinedText.length),
                    text = preview.combinedText,
                    onCopy = { onCopyText(preview.combinedText) },
                    testTag = "distill_preview_assistant_combined",
                )
            } else {
                preview.entries.forEachIndexed { idx, entry ->
                    PreviewTextBlock(
                        title = "${idx + 1}. ${entry.entryName}",
                        subtitle = null,
                        text = entry.renderedContent,
                        onCopy = { onCopyText(entry.renderedContent) },
                        testTag = "distill_preview_assistant_entry_${entry.blockId}",
                    )
                }
            }
        }
    }
}

@Composable
private fun PreviewBadge(
    text: String,
    emphasized: Boolean = false,
    tag: String? = null,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = if (emphasized) {
            MaterialTheme.colorScheme.tertiaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = if (emphasized) {
            MaterialTheme.colorScheme.onTertiaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = if (tag != null) Modifier.testTag(tag) else Modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun PreviewTextBlock(
    title: String,
    subtitle: String?,
    text: String,
    onCopy: () -> Unit,
    testTag: String,
) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag(testTag),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle != null) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                IconButton(
                    onClick = onCopy,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Copy01,
                        contentDescription = stringResource(R.string.copy),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            SelectionContainer {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

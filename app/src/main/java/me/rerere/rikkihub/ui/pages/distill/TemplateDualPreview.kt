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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.unit.sp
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
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle

internal enum class DistillPreviewTab {
    TO_MODEL,
    TO_ASSISTANT,
}

/**
 * Modal bottom sheet presenting the live local dual preview for standalone callers (e.g. Source tab).
 * In-page callers (Settings & Template Editor) mount [TemplateDualPreviewContent] directly without
 * stacking another modal sheet.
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
                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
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
 * Reusable dual-preview panel usable inside both the full-height modal sheet and in-page views.
 */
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
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DistillSegmentedStrip(
            options = DistillPreviewTab.entries,
            selected = activeTab,
            label = { tab ->
                when (tab) {
                    DistillPreviewTab.TO_MODEL -> stringResource(R.string.distill_preview_to_distill_model)
                    DistillPreviewTab.TO_ASSISTANT -> stringResource(R.string.distill_preview_to_assistant)
                }
            },
            onSelect = { activeTab = it },
            optionTag = { tab ->
                when (tab) {
                    DistillPreviewTab.TO_MODEL -> "distill_preview_tab_model"
                    DistillPreviewTab.TO_ASSISTANT -> "distill_preview_tab_assistant"
                }
            },
            modifier = Modifier.testTag("distill_preview_tabs"),
        )

        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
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
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (preview.isSampleSource && !sourceLoading) {
                DistillSettingsTag(
                    text = stringResource(R.string.distill_preview_sample_badge),
                    highlighted = true,
                    modifier = Modifier.testTag("distill_preview_model_sample_badge"),
                )
            }
            if (sourceBeginningOnly) {
                DistillSettingsTag(
                    text = stringResource(R.string.distill_book_preview_beginning_only),
                    highlighted = true,
                    modifier = Modifier.testTag("distill_preview_beginning_only_badge"),
                )
            }
            DistillSettingsTag(
                text = preview.templateName.ifBlank { stringResource(preview.tier.labelRes) },
            )
            DistillSettingsTag(
                text = stringResource(
                    if (preview.isSelectionScope) R.string.distill_source_scope_selection
                    else R.string.distill_source_scope_full,
                ),
            )
            DistillSettingsTag(
                text = stringResource(R.string.distill_preview_slot_count, preview.slots.size),
            )
        }

        PreviewTextSection(
            title = stringResource(R.string.distill_preview_system_requirements),
            subtitle = null,
            text = preview.systemPrompt,
            onCopy = { onCopyText(preview.systemPrompt) },
            testTag = "distill_preview_system_prompt",
        )

        DistillSettingsDivider()

        if (sourceLoading) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            }
        } else {
            val charSubtitle = stringResource(R.string.distill_preview_char_count, preview.sourceTextLength)
            val userSubtitle = if (sourceBeginningOnly) {
                "$charSubtitle · ${stringResource(R.string.distill_book_preview_beginning_only)}"
            } else {
                charSubtitle
            }
            PreviewTextSection(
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
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                        DistillSettingsTag(
                            text = stringResource(R.string.distill_preview_sample_badge),
                            highlighted = true,
                            modifier = Modifier.testTag("distill_preview_assistant_sample_badge"),
                        )
                    }
                    DistillSettingsTag(
                        text = stringResource(R.string.distill_preview_entry_count, preview.entries.size),
                    )
                    if (preview.omittedDisabledCount > 0) {
                        DistillSettingsTag(
                            text = stringResource(
                                R.string.distill_preview_omitted_disabled,
                                preview.omittedDisabledCount,
                            ),
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(start = 6.dp),
                ) {
                    DistillSettingsChip(
                        label = stringResource(R.string.distill_preview_by_entry),
                        selected = !combinedView,
                        onClick = { onCombinedViewChange(false) },
                    )
                    DistillSettingsChip(
                        label = stringResource(R.string.distill_preview_combined),
                        selected = combinedView,
                        onClick = { onCombinedViewChange(true) },
                    )
                }
            }

            if (requiresReExtraction) {
                val shape = RoundedCornerShape(LocalDesign.current.corner)
                Surface(
                    shape = shape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().amoledOutline(shape),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_format_reextract_hint),
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        if (onTriggerReExtract != null) {
                            TextButton(
                                onClick = onTriggerReExtract,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_source_restart),
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }

            if (preview.entries.isEmpty()) {
                Text(
                    text = stringResource(R.string.distill_preview_empty_entries),
                    fontSize = 14.5.sp,
                    lineHeight = 23.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (combinedView) {
                PreviewTextSection(
                    title = stringResource(R.string.distill_preview_combined),
                    subtitle = stringResource(R.string.distill_preview_char_count, preview.combinedText.length),
                    text = preview.combinedText,
                    onCopy = { onCopyText(preview.combinedText) },
                    testTag = "distill_preview_assistant_combined",
                )
            } else {
                preview.entries.forEachIndexed { idx, entry ->
                    if (idx > 0) DistillSettingsDivider()
                    PreviewTextSection(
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
private fun PreviewTextSection(
    title: String,
    subtitle: String?,
    text: String,
    onCopy: () -> Unit,
    testTag: String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag),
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
                    fontSize = 15.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(
                onClick = onCopy,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Copy01,
                    contentDescription = stringResource(R.string.copy),
                    modifier = Modifier.size(17.dp),
                )
            }
        }
        SelectionContainer {
            Text(
                text = text,
                fontSize = 14.5.sp,
                lineHeight = 23.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

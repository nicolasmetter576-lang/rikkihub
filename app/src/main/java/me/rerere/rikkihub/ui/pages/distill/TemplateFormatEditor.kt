package me.rerere.rikkihub.ui.pages.distill

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlockFormatOverride
import me.rerere.rikkihub.data.distill.DistillBlockSeparator
import me.rerere.rikkihub.data.distill.DistillHeadingBodySpacing
import me.rerere.rikkihub.data.distill.DistillHeadingStyle
import me.rerere.rikkihub.data.distill.DistillListStyle
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillParagraphSpacing
import me.rerere.rikkihub.data.distill.DistillWritingStyle
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle

@StringRes
internal fun distillWritingStyleLabelRes(style: DistillWritingStyle): Int = when (style) {
    DistillWritingStyle.FOLLOW_TEMPLATE -> R.string.distill_format_writing_follow
    DistillWritingStyle.COHESIVE_GUIDE -> R.string.distill_format_writing_cohesive
    DistillWritingStyle.ITEMIZED_RULES -> R.string.distill_format_writing_itemized
}

@StringRes
internal fun distillHeadingStyleLabelRes(style: DistillHeadingStyle): Int = when (style) {
    DistillHeadingStyle.NONE -> R.string.distill_format_heading_none
    DistillHeadingStyle.H2 -> R.string.distill_format_heading_h2
    DistillHeadingStyle.H3 -> R.string.distill_format_heading_h3
    DistillHeadingStyle.BOLD -> R.string.distill_format_heading_bold
    DistillHeadingStyle.BRACKET -> R.string.distill_format_heading_bracket
    DistillHeadingStyle.PLAIN -> R.string.distill_format_heading_plain
    DistillHeadingStyle.CUSTOM -> R.string.distill_format_heading_custom
}

@StringRes
internal fun distillHeadingBodySpacingLabelRes(spacing: DistillHeadingBodySpacing): Int = when (spacing) {
    DistillHeadingBodySpacing.SINGLE_NEWLINE -> R.string.distill_format_spacing_single
    DistillHeadingBodySpacing.BLANK_LINE -> R.string.distill_format_spacing_blank
    DistillHeadingBodySpacing.INLINE_COLON -> R.string.distill_format_spacing_colon
}

@StringRes
internal fun distillParagraphSpacingLabelRes(spacing: DistillParagraphSpacing): Int = when (spacing) {
    DistillParagraphSpacing.PRESERVE -> R.string.distill_format_preserve
    DistillParagraphSpacing.SINGLE_NEWLINE -> R.string.distill_format_spacing_single
    DistillParagraphSpacing.BLANK_LINE -> R.string.distill_format_spacing_blank
}

@StringRes
internal fun distillListStyleLabelRes(style: DistillListStyle): Int = when (style) {
    DistillListStyle.PRESERVE -> R.string.distill_format_preserve
    DistillListStyle.BULLET_DASH -> R.string.distill_format_list_dash
    DistillListStyle.BULLET_DOT -> R.string.distill_format_list_dot
    DistillListStyle.NUMBERED -> R.string.distill_format_list_numbered
    DistillListStyle.PLAIN_LINES -> R.string.distill_format_list_plain
}

@StringRes
internal fun distillBlockSeparatorLabelRes(separator: DistillBlockSeparator): Int = when (separator) {
    DistillBlockSeparator.BLANK_LINE -> R.string.distill_format_spacing_blank
    DistillBlockSeparator.SINGLE_NEWLINE -> R.string.distill_format_spacing_single
    DistillBlockSeparator.HORIZONTAL_RULE -> R.string.distill_format_sep_hr
    DistillBlockSeparator.CUSTOM -> R.string.distill_format_sep_custom
}

@Composable
internal fun distillFormatCompactSummary(format: DistillOutputFormat): String = buildString {
    append(stringResource(distillWritingStyleLabelRes(format.writingStyle)))
    append(" · ")
    append(stringResource(distillHeadingStyleLabelRes(format.headingStyle)))
    append(" · ")
    append(stringResource(distillListStyleLabelRes(format.listStyle)))
}

/**
 * Editable global [DistillOutputFormat] panel shared by Settings, Template Editor, and Source tab.
 * Presentation fields update local assistant previews immediately without issuing model requests;
 * writing style changes surface a non-blocking re-extraction note when [showReExtractionHint] is true.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TemplateFormatEditorSection(
    format: DistillOutputFormat,
    onFormatChange: (DistillOutputFormat) -> Unit,
    modifier: Modifier = Modifier,
    readOnly: Boolean = false,
    showReExtractionHint: Boolean = false,
    onRequestReExtract: (() -> Unit)? = null,
) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        imageVector = HugeIcons.InformationCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 1.dp).size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.distill_format_distinction_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            FormatOptionGroup(label = stringResource(R.string.distill_format_writing_style)) {
                DistillWritingStyle.entries.forEach { style ->
                    CliChoiceChip(
                        label = stringResource(distillWritingStyleLabelRes(style)),
                        selected = format.writingStyle == style,
                        enabled = !readOnly,
                        onClick = { onFormatChange(format.copy(writingStyle = style)) },
                        modifier = Modifier.testTag("distill_format_writing_${style.name}"),
                    )
                }
            }

            if (showReExtractionHint) {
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
                        if (onRequestReExtract != null) {
                            TextButton(
                                onClick = onRequestReExtract,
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

            FormatOptionGroup(label = stringResource(R.string.distill_format_heading_style)) {
                DistillHeadingStyle.entries.forEach { style ->
                    CliChoiceChip(
                        label = stringResource(distillHeadingStyleLabelRes(style)),
                        selected = format.headingStyle == style,
                        enabled = !readOnly,
                        onClick = { onFormatChange(format.copy(headingStyle = style)) },
                        modifier = Modifier.testTag("distill_format_heading_${style.name}"),
                    )
                }
            }

            if (format.headingStyle == DistillHeadingStyle.CUSTOM) {
                OutlinedTextField(
                    value = format.customHeadingTemplate,
                    onValueChange = { if (!readOnly) onFormatChange(format.copy(customHeadingTemplate = it)) },
                    label = { Text(stringResource(R.string.distill_format_custom_heading_label)) },
                    supportingText = { Text(stringResource(R.string.distill_format_custom_heading_hint)) },
                    readOnly = readOnly,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("distill_format_custom_heading"),
                )
            } else if (format.headingStyle != DistillHeadingStyle.NONE) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.distill_format_show_heading_number),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Switch(
                        checked = format.showHeadingNumber,
                        onCheckedChange = { if (!readOnly) onFormatChange(format.copy(showHeadingNumber = it)) },
                        enabled = !readOnly,
                        size = SwitchSize.Small,
                        contentDescription = stringResource(R.string.distill_format_show_heading_number),
                        modifier = Modifier.testTag("distill_format_heading_number"),
                    )
                }
            }

            if (format.headingStyle != DistillHeadingStyle.NONE) {
                FormatOptionGroup(label = stringResource(R.string.distill_format_heading_spacing)) {
                    DistillHeadingBodySpacing.entries.forEach { spacing ->
                        CliChoiceChip(
                            label = stringResource(distillHeadingBodySpacingLabelRes(spacing)),
                            selected = format.headingBodySpacing == spacing,
                            enabled = !readOnly,
                            onClick = { onFormatChange(format.copy(headingBodySpacing = spacing)) },
                        )
                    }
                }
            }

            FormatOptionGroup(label = stringResource(R.string.distill_format_paragraph_spacing)) {
                DistillParagraphSpacing.entries.forEach { spacing ->
                    CliChoiceChip(
                        label = stringResource(distillParagraphSpacingLabelRes(spacing)),
                        selected = format.paragraphSpacing == spacing,
                        enabled = !readOnly,
                        onClick = { onFormatChange(format.copy(paragraphSpacing = spacing)) },
                    )
                }
            }

            FormatOptionGroup(label = stringResource(R.string.distill_format_list_style)) {
                DistillListStyle.entries.forEach { style ->
                    CliChoiceChip(
                        label = stringResource(distillListStyleLabelRes(style)),
                        selected = format.listStyle == style,
                        enabled = !readOnly,
                        onClick = { onFormatChange(format.copy(listStyle = style)) },
                    )
                }
            }

            FormatOptionGroup(label = stringResource(R.string.distill_format_block_separator)) {
                DistillBlockSeparator.entries.forEach { separator ->
                    CliChoiceChip(
                        label = stringResource(distillBlockSeparatorLabelRes(separator)),
                        selected = format.blockSeparator == separator,
                        enabled = !readOnly,
                        onClick = { onFormatChange(format.copy(blockSeparator = separator)) },
                    )
                }
            }

            if (format.blockSeparator == DistillBlockSeparator.CUSTOM) {
                OutlinedTextField(
                    value = format.customBlockSeparator,
                    onValueChange = { if (!readOnly) onFormatChange(format.copy(customBlockSeparator = it)) },
                    label = { Text(stringResource(R.string.distill_format_custom_separator_label)) },
                    readOnly = readOnly,
                    minLines = 1,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth().testTag("distill_format_custom_separator"),
                )
            }
        }
    }
}

/**
 * Per-block formatting exception sheet. Any non-null override takes precedence over [globalFormat].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TemplateBlockFormatOverrideSheet(
    blockTitle: String,
    globalFormat: DistillOutputFormat,
    initialOverride: DistillBlockFormatOverride?,
    readOnly: Boolean,
    onSave: (DistillBlockFormatOverride?) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var draft by remember(initialOverride) {
        mutableStateOf(initialOverride ?: DistillBlockFormatOverride())
    }
    val effectiveHeadingStyle = draft.headingStyle ?: globalFormat.headingStyle
    val followLabel = stringResource(R.string.distill_format_follow_global)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.distill_format_block_override_title, blockTitle),
                        style = MaterialTheme.typography.compactSheetTitle,
                    )
                    Text(
                        text = stringResource(R.string.distill_format_block_override_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_format_include_in_output),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Switch(
                            checked = draft.includeInOutput ?: true,
                            onCheckedChange = { checked ->
                                if (!readOnly) {
                                    draft = draft.copy(includeInOutput = if (checked) null else false)
                                }
                            },
                            enabled = !readOnly,
                            size = SwitchSize.Small,
                            contentDescription = stringResource(R.string.distill_format_include_in_output),
                        )
                    }

                    FormatOptionGroup(label = stringResource(R.string.distill_format_writing_style)) {
                        CliChoiceChip(
                            label = followLabel,
                            selected = draft.writingStyle == null,
                            enabled = !readOnly,
                            onClick = { draft = draft.copy(writingStyle = null) },
                        )
                        DistillWritingStyle.entries.forEach { style ->
                            CliChoiceChip(
                                label = stringResource(distillWritingStyleLabelRes(style)),
                                selected = draft.writingStyle == style,
                                enabled = !readOnly,
                                onClick = { draft = draft.copy(writingStyle = style) },
                            )
                        }
                    }

                    FormatOptionGroup(label = stringResource(R.string.distill_format_heading_style)) {
                        CliChoiceChip(
                            label = followLabel,
                            selected = draft.headingStyle == null,
                            enabled = !readOnly,
                            onClick = { draft = draft.copy(headingStyle = null) },
                        )
                        DistillHeadingStyle.entries.forEach { style ->
                            CliChoiceChip(
                                label = stringResource(distillHeadingStyleLabelRes(style)),
                                selected = draft.headingStyle == style,
                                enabled = !readOnly,
                                onClick = { draft = draft.copy(headingStyle = style) },
                            )
                        }
                    }

                    if (effectiveHeadingStyle == DistillHeadingStyle.CUSTOM) {
                        OutlinedTextField(
                            value = draft.customHeadingTemplate ?: globalFormat.customHeadingTemplate,
                            onValueChange = { value ->
                                if (!readOnly) {
                                    draft = draft.copy(
                                        customHeadingTemplate = value.takeIf { it != globalFormat.customHeadingTemplate },
                                    )
                                }
                            },
                            label = { Text(stringResource(R.string.distill_format_custom_heading_label)) },
                            supportingText = { Text(stringResource(R.string.distill_format_custom_heading_hint)) },
                            readOnly = readOnly,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else if (effectiveHeadingStyle != DistillHeadingStyle.NONE) {
                        FormatOptionGroup(label = stringResource(R.string.distill_format_show_heading_number)) {
                            CliChoiceChip(
                                label = followLabel,
                                selected = draft.showHeadingNumber == null,
                                enabled = !readOnly,
                                onClick = { draft = draft.copy(showHeadingNumber = null) },
                            )
                            CliChoiceChip(
                                label = stringResource(R.string.distill_format_option_on),
                                selected = draft.showHeadingNumber == true,
                                enabled = !readOnly,
                                onClick = { draft = draft.copy(showHeadingNumber = true) },
                            )
                            CliChoiceChip(
                                label = stringResource(R.string.distill_format_option_off),
                                selected = draft.showHeadingNumber == false,
                                enabled = !readOnly,
                                onClick = { draft = draft.copy(showHeadingNumber = false) },
                            )
                        }
                    }

                    if (effectiveHeadingStyle != DistillHeadingStyle.NONE) {
                        FormatOptionGroup(label = stringResource(R.string.distill_format_heading_spacing)) {
                            CliChoiceChip(
                                label = followLabel,
                                selected = draft.headingBodySpacing == null,
                                enabled = !readOnly,
                                onClick = { draft = draft.copy(headingBodySpacing = null) },
                            )
                            DistillHeadingBodySpacing.entries.forEach { spacing ->
                                CliChoiceChip(
                                    label = stringResource(distillHeadingBodySpacingLabelRes(spacing)),
                                    selected = draft.headingBodySpacing == spacing,
                                    enabled = !readOnly,
                                    onClick = { draft = draft.copy(headingBodySpacing = spacing) },
                                )
                            }
                        }
                    }

                    FormatOptionGroup(label = stringResource(R.string.distill_format_paragraph_spacing)) {
                        CliChoiceChip(
                            label = followLabel,
                            selected = draft.paragraphSpacing == null,
                            enabled = !readOnly,
                            onClick = { draft = draft.copy(paragraphSpacing = null) },
                        )
                        DistillParagraphSpacing.entries.forEach { spacing ->
                            CliChoiceChip(
                                label = stringResource(distillParagraphSpacingLabelRes(spacing)),
                                selected = draft.paragraphSpacing == spacing,
                                enabled = !readOnly,
                                onClick = { draft = draft.copy(paragraphSpacing = spacing) },
                            )
                        }
                    }

                    FormatOptionGroup(label = stringResource(R.string.distill_format_list_style)) {
                        CliChoiceChip(
                            label = followLabel,
                            selected = draft.listStyle == null,
                            enabled = !readOnly,
                            onClick = { draft = draft.copy(listStyle = null) },
                        )
                        DistillListStyle.entries.forEach { style ->
                            CliChoiceChip(
                                label = stringResource(distillListStyleLabelRes(style)),
                                selected = draft.listStyle == style,
                                enabled = !readOnly,
                                onClick = { draft = draft.copy(listStyle = style) },
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = AppSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    if (!readOnly && !draft.isEmpty) {
                        TextButton(onClick = { draft = DistillBlockFormatOverride() }) {
                            Text(stringResource(R.string.distill_format_clear_override))
                        }
                    } else {
                        Text("")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onDismiss) {
                            Text(stringResource(if (readOnly) R.string.distill_close else R.string.distill_cancel))
                        }
                        if (!readOnly) {
                            Button(
                                onClick = {
                                    onSave(draft.takeUnless { it.isEmpty })
                                    onDismiss()
                                },
                                modifier = Modifier.testTag("distill_block_override_save"),
                            ) {
                                Text(stringResource(R.string.distill_save))
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FormatOptionGroup(
    label: String,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            content()
        }
    }
}

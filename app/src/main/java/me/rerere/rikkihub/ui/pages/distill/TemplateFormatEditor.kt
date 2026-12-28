package me.rerere.rikkihub.ui.pages.distill

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlockFormatOverride
import me.rerere.rikkihub.data.distill.DistillBlockSeparator
import me.rerere.rikkihub.data.distill.DistillFormatBlockInput
import me.rerere.rikkihub.data.distill.DistillFormatRenderer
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
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle

@Composable
internal fun distillSettingsSelectionColors(): Pair<Color, Color> {
    val colors = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    val background = if (dark) {
        lerp(colors.surfaceContainerLow, colors.primaryContainer, 0.65f)
    } else {
        lerp(colors.primaryContainer, colors.primary, 0.08f)
    }
    val ink = if (dark) {
        colors.onSurface
    } else {
        lerp(colors.primary, colors.onSurface, 0.35f)
    }
    return background to ink
}

@Composable
internal fun DistillSettingsChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val face = LocalFinishes.current
    val shape = RoundedCornerShape(LocalDesign.current.corner)
    val (selectedBg, selectedInk) = distillSettingsSelectionColors()
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val containerColor = if (selected) selectedBg else colors.surfaceContainerHigh
    val contentColor = if (selected) selectedInk else colors.onSurface

    Box(
        modifier = modifier
            .heightIn(min = 30.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .keySurface(
                color = containerColor,
                shape = shape,
                pressed = pressed,
                surface = face.control.takeIf { !selected },
            )
            .then(if (LocalAmoledStrong.current && !selected) Modifier.amoledOutline(shape) else Modifier)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                interactionSource = source,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = contentColor,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun <T> DistillSegmentedStrip(
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    optionTag: ((T) -> String)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val outerShape = RoundedCornerShape(corner)
    val innerShape = RoundedCornerShape((corner - 2.dp).coerceAtLeast(4.dp))
    val (selectedBg, selectedInk) = distillSettingsSelectionColors()

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 32.dp)
            .clip(outerShape)
            .background(colors.surfaceContainerHigh)
            .amoledOutline(outerShape)
            .padding(2.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 28.dp)
                    .clip(innerShape)
                    .background(if (isSelected) selectedBg else Color.Transparent)
                    .selectable(
                        selected = isSelected,
                        role = Role.Tab,
                        onClick = { onSelect(option) },
                    )
                    .then(optionTag?.invoke(option)?.let { Modifier.testTag(it) } ?: Modifier)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label(option),
                    color = if (isSelected) selectedInk else colors.onSurfaceVariant,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun DistillSettingsDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 0.65.dp,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

@Composable
internal fun DistillSettingsTag(
    text: String,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val (selectedBg, selectedInk) = distillSettingsSelectionColors()
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = if (highlighted) selectedBg else colors.surfaceContainerHigh,
        modifier = modifier,
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.Medium,
            color = if (highlighted) selectedInk else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}

@Composable
internal fun DistillSettingsPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    ready: Boolean = true,
    busy: Boolean = false,
    leadingIcon: ImageVector? = null,
) {
    val face = LocalFinishes.current
    val activeColors = ButtonDefaults.buttonColors(
        containerColor = if (ready) face.action else face.action.copy(alpha = 0.45f),
        contentColor = face.actionInk,
    )
    Button(
        onClick = onClick,
        enabled = !busy,
        shape = RoundedCornerShape(LocalDesign.current.corner),
        colors = activeColors,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        modifier = modifier.heightIn(min = 40.dp),
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, null, modifier = Modifier.size(16.dp))
        }
        Text(
            text = text,
            fontSize = 14.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (leadingIcon != null) Modifier.padding(start = 6.dp) else Modifier,
        )
    }
}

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

@Composable
private fun FormatLivePreviewBox(
    previewText: String,
    modifier: Modifier = Modifier,
    onOpenFullPreview: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(LocalDesign.current.corner)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceContainerLow)
            .amoledOutline(shape)
            .padding(10.dp)
            .testTag("distill_format_live_preview"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.distill_settings_format_live_preview),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.Medium,
                color = colors.onSurfaceVariant,
            )
            if (onOpenFullPreview != null) {
                Text(
                    text = stringResource(R.string.distill_settings_format_full_preview),
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.primary,
                    modifier = Modifier
                        .clickable(onClick = onOpenFullPreview)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
        }
        SelectionContainer {
            Text(
                text = previewText,
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
                color = colors.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 160.dp)
                    .verticalScroll(rememberScrollState()),
            )
        }
    }
}

@Composable
private fun CustomHeadingTemplateInput(
    value: String,
    readOnly: Boolean,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = { if (!readOnly) onValueChange(it) },
            label = { Text(stringResource(R.string.distill_format_custom_heading_label)) },
            supportingText = {
                Text(
                    text = stringResource(R.string.distill_format_custom_heading_hint),
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            },
            readOnly = readOnly,
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("distill_format_custom_heading"),
        )
        if (!readOnly) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DistillSettingsChip(
                    label = stringResource(R.string.distill_settings_format_insert_title),
                    selected = false,
                    onClick = { onValueChange("${value}{{title}}") },
                    modifier = Modifier.testTag("distill_format_insert_title"),
                )
                DistillSettingsChip(
                    label = stringResource(R.string.distill_settings_format_insert_index),
                    selected = false,
                    onClick = { onValueChange("${value}{{index}}") },
                    modifier = Modifier.testTag("distill_format_insert_index"),
                )
            }
        }
    }
}

/**
 * Editable global [DistillOutputFormat] panel shared by Settings, Template Editor, and Source tab.
 * Presentation fields update the live preview immediately without issuing model requests;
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
    showLivePreview: Boolean = true,
    onOpenFullPreview: (() -> Unit)? = null,
) {
    val sampleBlock1Title = stringResource(R.string.distill_settings_format_sample_block_1_title)
    val sampleBlock1Content = stringResource(
        if (format.writingStyle == DistillWritingStyle.COHESIVE_GUIDE) {
            R.string.distill_settings_format_sample_block_1_prose
        } else {
            R.string.distill_settings_format_sample_block_1_bullet
        },
    )
    val sampleBlock2Title = stringResource(R.string.distill_settings_format_sample_block_2_title)
    val sampleBlock2Content = stringResource(
        if (format.writingStyle == DistillWritingStyle.COHESIVE_GUIDE) {
            R.string.distill_settings_format_sample_block_2_prose
        } else {
            R.string.distill_settings_format_sample_block_2_bullet
        },
    )
    val livePreviewText = remember(
        format,
        sampleBlock1Title,
        sampleBlock1Content,
        sampleBlock2Title,
        sampleBlock2Content,
    ) {
        DistillFormatRenderer.renderAssistantPreview(
            blocks = listOf(
                DistillFormatBlockInput(
                    blockId = "preview_1",
                    title = sampleBlock1Title,
                    content = sampleBlock1Content,
                ),
                DistillFormatBlockInput(
                    blockId = "preview_2",
                    title = sampleBlock2Title,
                    content = sampleBlock2Content,
                ),
            ),
            outputFormat = format,
            isSample = true,
        ).combinedText
    }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (showLivePreview) {
                FormatLivePreviewBox(
                    previewText = livePreviewText,
                    onOpenFullPreview = onOpenFullPreview,
                )
            }

            if (readOnly) {
                ReadOnlyFormatSummaryList(format = format)
            } else {
                FormatOptionGroup(label = stringResource(R.string.distill_format_writing_style)) {
                    DistillWritingStyle.entries.forEach { style ->
                        DistillSettingsChip(
                            label = stringResource(distillWritingStyleLabelRes(style)),
                            selected = format.writingStyle == style,
                            onClick = { onFormatChange(format.copy(writingStyle = style)) },
                            modifier = Modifier.testTag("distill_format_writing_${style.name}"),
                        )
                    }
                }

                if (showReExtractionHint) {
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
                            if (onRequestReExtract != null) {
                                TextButton(
                                    onClick = onRequestReExtract,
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

                FormatOptionGroup(label = stringResource(R.string.distill_format_heading_style)) {
                    DistillHeadingStyle.entries.forEach { style ->
                        DistillSettingsChip(
                            label = stringResource(distillHeadingStyleLabelRes(style)),
                            selected = format.headingStyle == style,
                            onClick = { onFormatChange(format.copy(headingStyle = style)) },
                            modifier = Modifier.testTag("distill_format_heading_${style.name}"),
                        )
                    }
                }

                if (format.headingStyle == DistillHeadingStyle.CUSTOM) {
                    CustomHeadingTemplateInput(
                        value = format.customHeadingTemplate,
                        readOnly = false,
                        onValueChange = { onFormatChange(format.copy(customHeadingTemplate = it)) },
                    )
                } else if (format.headingStyle != DistillHeadingStyle.NONE) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 42.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_format_show_heading_number),
                            fontSize = 14.5.sp,
                            lineHeight = 20.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Switch(
                            checked = format.showHeadingNumber,
                            onCheckedChange = { onFormatChange(format.copy(showHeadingNumber = it)) },
                            size = SwitchSize.Small,
                            contentDescription = stringResource(R.string.distill_format_show_heading_number),
                            modifier = Modifier.testTag("distill_format_heading_number"),
                        )
                    }
                }

                if (format.headingStyle != DistillHeadingStyle.NONE) {
                    FormatOptionGroup(label = stringResource(R.string.distill_format_heading_spacing)) {
                        DistillHeadingBodySpacing.entries.forEach { spacing ->
                            DistillSettingsChip(
                                label = stringResource(distillHeadingBodySpacingLabelRes(spacing)),
                                selected = format.headingBodySpacing == spacing,
                                onClick = { onFormatChange(format.copy(headingBodySpacing = spacing)) },
                            )
                        }
                    }
                }

                FormatOptionGroup(label = stringResource(R.string.distill_format_paragraph_spacing)) {
                    DistillParagraphSpacing.entries.forEach { spacing ->
                        DistillSettingsChip(
                            label = stringResource(distillParagraphSpacingLabelRes(spacing)),
                            selected = format.paragraphSpacing == spacing,
                            onClick = { onFormatChange(format.copy(paragraphSpacing = spacing)) },
                        )
                    }
                }

                FormatOptionGroup(label = stringResource(R.string.distill_format_list_style)) {
                    DistillListStyle.entries.forEach { style ->
                        DistillSettingsChip(
                            label = stringResource(distillListStyleLabelRes(style)),
                            selected = format.listStyle == style,
                            onClick = { onFormatChange(format.copy(listStyle = style)) },
                        )
                    }
                }

                FormatOptionGroup(label = stringResource(R.string.distill_format_block_separator)) {
                    DistillBlockSeparator.entries.forEach { separator ->
                        DistillSettingsChip(
                            label = stringResource(distillBlockSeparatorLabelRes(separator)),
                            selected = format.blockSeparator == separator,
                            onClick = { onFormatChange(format.copy(blockSeparator = separator)) },
                        )
                    }
                }

                if (format.blockSeparator == DistillBlockSeparator.CUSTOM) {
                    OutlinedTextField(
                        value = format.customBlockSeparator,
                        onValueChange = { onFormatChange(format.copy(customBlockSeparator = it)) },
                        label = { Text(stringResource(R.string.distill_format_custom_separator_label)) },
                        minLines = 1,
                        maxLines = 3,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("distill_format_custom_separator"),
                    )
                }
            }
        }
    }
}

@Composable
private fun ReadOnlyFormatSummaryList(format: DistillOutputFormat) {
    val rows = buildList {
        add(
            stringResource(R.string.distill_format_writing_style) to
                stringResource(distillWritingStyleLabelRes(format.writingStyle)),
        )
        val headingValue = if (format.headingStyle == DistillHeadingStyle.CUSTOM) {
            format.customHeadingTemplate
        } else {
            stringResource(distillHeadingStyleLabelRes(format.headingStyle))
        }
        add(stringResource(R.string.distill_format_heading_style) to headingValue)
        if (format.headingStyle != DistillHeadingStyle.NONE) {
            if (format.headingStyle != DistillHeadingStyle.CUSTOM) {
                add(
                    stringResource(R.string.distill_format_show_heading_number) to
                        stringResource(
                            if (format.showHeadingNumber) R.string.distill_format_option_on
                            else R.string.distill_format_option_off,
                        ),
                )
            }
            add(
                stringResource(R.string.distill_format_heading_spacing) to
                    stringResource(distillHeadingBodySpacingLabelRes(format.headingBodySpacing)),
            )
        }
        add(
            stringResource(R.string.distill_format_paragraph_spacing) to
                stringResource(distillParagraphSpacingLabelRes(format.paragraphSpacing)),
        )
        add(
            stringResource(R.string.distill_format_list_style) to
                stringResource(distillListStyleLabelRes(format.listStyle)),
        )
        val separatorValue = if (format.blockSeparator == DistillBlockSeparator.CUSTOM) {
            format.customBlockSeparator.replace("\n", "↵")
        } else {
            stringResource(distillBlockSeparatorLabelRes(format.blockSeparator))
        }
        add(stringResource(R.string.distill_format_block_separator) to separatorValue)
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        rows.forEachIndexed { idx, (label, value) ->
            if (idx > 0) DistillSettingsDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 42.dp)
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = label,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = value,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
    }
}

/**
 * Pure inline per-block format override editor (no nested sheet wrapper).
 * Used directly in-place inside [TemplateEditorContent] and hosted by [TemplateBlockFormatOverrideSheet].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TemplateBlockFormatOverrideContent(
    blockTitle: String,
    globalFormat: DistillOutputFormat,
    override: DistillBlockFormatOverride?,
    readOnly: Boolean,
    onOverrideChange: (DistillBlockFormatOverride?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val draft = override ?: DistillBlockFormatOverride()
    val effectiveFormat = remember(globalFormat, draft) { globalFormat.resolveForBlock(draft) }
    val effectiveHeadingStyle = effectiveFormat.headingStyle
    val followLabel = stringResource(R.string.distill_format_follow_global)
    val sampleBody = stringResource(
        if (effectiveFormat.writingStyle == DistillWritingStyle.COHESIVE_GUIDE) {
            R.string.distill_settings_format_sample_block_1_prose
        } else {
            R.string.distill_settings_format_sample_block_1_bullet
        },
    )
    val excludedPreviewLabel = stringResource(R.string.distill_settings_format_block_excluded_preview)
    val blockPreviewText = remember(blockTitle, sampleBody, effectiveFormat, excludedPreviewLabel) {
        if (!effectiveFormat.includeInOutput) {
            excludedPreviewLabel
        } else {
            DistillFormatRenderer.renderBlock(
                title = blockTitle,
                rawContent = sampleBody,
                format = effectiveFormat,
                displayIndex = 1,
            )
        }
    }

    fun emit(next: DistillBlockFormatOverride) {
        onOverrideChange(next.takeUnless { it.isEmpty })
    }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FormatLivePreviewBox(previewText = blockPreviewText)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 42.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.distill_format_include_in_output),
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Switch(
                    checked = draft.includeInOutput ?: true,
                    onCheckedChange = if (readOnly) null else { checked ->
                        emit(draft.copy(includeInOutput = if (checked) null else false))
                    },
                    enabled = !readOnly,
                    size = SwitchSize.Small,
                    contentDescription = stringResource(R.string.distill_format_include_in_output),
                )
            }

            FormatOptionGroup(label = stringResource(R.string.distill_format_writing_style)) {
                DistillSettingsChip(
                    label = followLabel,
                    selected = draft.writingStyle == null,
                    enabled = !readOnly,
                    onClick = { emit(draft.copy(writingStyle = null)) },
                )
                DistillWritingStyle.entries.forEach { style ->
                    DistillSettingsChip(
                        label = stringResource(distillWritingStyleLabelRes(style)),
                        selected = draft.writingStyle == style,
                        enabled = !readOnly,
                        onClick = { emit(draft.copy(writingStyle = style)) },
                    )
                }
            }

            FormatOptionGroup(label = stringResource(R.string.distill_format_heading_style)) {
                DistillSettingsChip(
                    label = followLabel,
                    selected = draft.headingStyle == null,
                    enabled = !readOnly,
                    onClick = { emit(draft.copy(headingStyle = null)) },
                )
                DistillHeadingStyle.entries.forEach { style ->
                    DistillSettingsChip(
                        label = stringResource(distillHeadingStyleLabelRes(style)),
                        selected = draft.headingStyle == style,
                        enabled = !readOnly,
                        onClick = { emit(draft.copy(headingStyle = style)) },
                    )
                }
            }

            if (effectiveHeadingStyle == DistillHeadingStyle.CUSTOM) {
                CustomHeadingTemplateInput(
                    value = draft.customHeadingTemplate ?: globalFormat.customHeadingTemplate,
                    readOnly = readOnly,
                    onValueChange = { value ->
                        emit(
                            draft.copy(
                                customHeadingTemplate = value.takeIf { it != globalFormat.customHeadingTemplate },
                            ),
                        )
                    },
                )
            } else if (effectiveHeadingStyle != DistillHeadingStyle.NONE) {
                FormatOptionGroup(label = stringResource(R.string.distill_format_show_heading_number)) {
                    DistillSettingsChip(
                        label = followLabel,
                        selected = draft.showHeadingNumber == null,
                        enabled = !readOnly,
                        onClick = { emit(draft.copy(showHeadingNumber = null)) },
                    )
                    DistillSettingsChip(
                        label = stringResource(R.string.distill_format_option_on),
                        selected = draft.showHeadingNumber == true,
                        enabled = !readOnly,
                        onClick = { emit(draft.copy(showHeadingNumber = true)) },
                    )
                    DistillSettingsChip(
                        label = stringResource(R.string.distill_format_option_off),
                        selected = draft.showHeadingNumber == false,
                        enabled = !readOnly,
                        onClick = { emit(draft.copy(showHeadingNumber = false)) },
                    )
                }
            }

            if (effectiveHeadingStyle != DistillHeadingStyle.NONE) {
                FormatOptionGroup(label = stringResource(R.string.distill_format_heading_spacing)) {
                    DistillSettingsChip(
                        label = followLabel,
                        selected = draft.headingBodySpacing == null,
                        enabled = !readOnly,
                        onClick = { emit(draft.copy(headingBodySpacing = null)) },
                    )
                    DistillHeadingBodySpacing.entries.forEach { spacing ->
                        DistillSettingsChip(
                            label = stringResource(distillHeadingBodySpacingLabelRes(spacing)),
                            selected = draft.headingBodySpacing == spacing,
                            enabled = !readOnly,
                            onClick = { emit(draft.copy(headingBodySpacing = spacing)) },
                        )
                    }
                }
            }

            FormatOptionGroup(label = stringResource(R.string.distill_format_paragraph_spacing)) {
                DistillSettingsChip(
                    label = followLabel,
                    selected = draft.paragraphSpacing == null,
                    enabled = !readOnly,
                    onClick = { emit(draft.copy(paragraphSpacing = null)) },
                )
                DistillParagraphSpacing.entries.forEach { spacing ->
                    DistillSettingsChip(
                        label = stringResource(distillParagraphSpacingLabelRes(spacing)),
                        selected = draft.paragraphSpacing == spacing,
                        enabled = !readOnly,
                        onClick = { emit(draft.copy(paragraphSpacing = spacing)) },
                    )
                }
            }

            FormatOptionGroup(label = stringResource(R.string.distill_format_list_style)) {
                DistillSettingsChip(
                    label = followLabel,
                    selected = draft.listStyle == null,
                    enabled = !readOnly,
                    onClick = { emit(draft.copy(listStyle = null)) },
                )
                DistillListStyle.entries.forEach { style ->
                    DistillSettingsChip(
                        label = stringResource(distillListStyleLabelRes(style)),
                        selected = draft.listStyle == style,
                        enabled = !readOnly,
                        onClick = { emit(draft.copy(listStyle = style)) },
                    )
                }
            }

            if (!readOnly && !draft.isEmpty) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = { onOverrideChange(null) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_format_clear_override),
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Per-block formatting exception sheet for standalone callers (e.g. free-blend furnace targets).
 * Delegates body to [TemplateBlockFormatOverrideContent] inside a single [ModalBottomSheet].
 */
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
        mutableStateOf(initialOverride?.takeUnless { it.isEmpty })
    }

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
                    .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_format_block_override_title, blockTitle),
                    style = MaterialTheme.typography.compactSheetTitle,
                )

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                ) {
                    TemplateBlockFormatOverrideContent(
                        blockTitle = blockTitle,
                        globalFormat = globalFormat,
                        override = draft,
                        readOnly = readOnly,
                        onOverrideChange = { draft = it },
                    )
                }

                DistillSettingsDivider()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = AppSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(if (readOnly) R.string.distill_close else R.string.distill_cancel))
                    }
                    if (!readOnly) {
                        DistillSettingsPrimaryButton(
                            text = stringResource(R.string.distill_save),
                            onClick = {
                                onSave(draft?.takeUnless { it.isEmpty })
                                onDismiss()
                            },
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .testTag("distill_block_override_save"),
                        )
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
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            lineHeight = 18.sp,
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

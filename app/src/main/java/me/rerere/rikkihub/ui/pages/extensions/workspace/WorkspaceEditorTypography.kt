package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.Slider
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.MinusSign
import me.rerere.hugeicons.stroke.PlusSign
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.DisplaySetting
import me.rerere.rikkihub.data.datastore.EditorColorPair
import me.rerere.rikkihub.data.datastore.EditorFontIds
import me.rerere.rikkihub.data.datastore.EditorTypography
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.appEditorTypography
import me.rerere.rikkihub.data.fonts.DownloadableFont
import me.rerere.rikkihub.data.fonts.DownloadableFonts
import me.rerere.rikkihub.data.fonts.FontDownloadAlreadyRunningException
import me.rerere.rikkihub.data.fonts.FontDownloadService
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.Select
import me.rerere.rikkihub.ui.components.ui.addLongLineParagraphs
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.pages.setting.ColorPickerRow
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.rememberEditorFontFamily
import org.koin.compose.koinInject
import androidx.compose.foundation.text.input.TextFieldState
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.ReadingPanel
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.theme.readableOn
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.round
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import me.rerere.rikkihub.ui.theme.ReadingColors
import me.rerere.rikkihub.ui.theme.readingPreset
import me.rerere.rikkihub.ui.theme.rememberReadingPaper
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors

/** Base text style of the workspace editor and preview, from the App typography. */
@Composable
internal fun rememberWorkspaceEditorTextStyle(base: TextStyle): TextStyle {
    val display = LocalSettings.current.displaySetting
    val typography = display.appEditorTypography
    val family = rememberEditorFontFamily(typography.font, display)
    val color = LocalReadingColors.current?.ink ?: editorTextColor(base.color, typography)
    return remember(base, typography, family, color) {
        base.copy(
            fontFamily = family,
            fontSize = typography.fontSize.sp,
            letterSpacing = typography.letterSpacing.em,
            lineHeight = (typography.fontSize * typography.lineHeight).sp,
            color = color,
        )
    }
}

/**
 * The chosen text color of [typography] for the current theme, else [base] (else the current content
 * color), blended toward the surface by its text brightness. The content color is black outside a
 * Surface/Scaffold, so callers sit in one (or pass a color) for dark themes.
 */
@Composable
internal fun editorTextColor(base: Color, typography: EditorTypography): Color {
    val text = typography.textColor.current() ?: base.takeOrElse { LocalContentColor.current }
    val brightness = typography.textBrightness
    val adjusted = if (brightness >= 1f) text else lerp(MaterialTheme.colorScheme.surface, text, brightness)
    return if (LocalAmoledStrong.current) adjusted.readableOn(Color.Black) else adjusted
}

/** The color of this pair for the current theme (light or dark); null follows the theme. */
@Composable
internal fun EditorColorPair.current(): Color? = of(LocalDarkMode.current)?.let { Color(it.toInt()) }

/** Color of quoted text in workspace prose, or unspecified while that highlight is off. */
@Composable
internal fun workspaceQuotedTextColor(): Color {
    val typography = LocalSettings.current.displaySetting.appEditorTypography
    if (!typography.quoteHighlight) return Color.Unspecified
    LocalReadingColors.current?.let { return it.quote }
    val quote = typography.quoteColor.current() ?: MaterialTheme.colorScheme.tertiary
    return if (LocalAmoledStrong.current) quote.readableOn(Color.Black) else quote
}

/**
 * One color per theme for [pair]: light / dark tabs (the current theme selected first), each following
 * the theme or picked with HSL sliders, starting from [fallback] of that theme.
 */
@Composable
private fun EditorColorPairPicker(pair: EditorColorPair, fallback: (dark: Boolean) -> Color, onChange: (EditorColorPair) -> Unit) {
    val currentDark = LocalDarkMode.current
    var dark by remember { mutableStateOf(currentDark) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CliChoiceChip(
                label = stringResource(R.string.editor_typography_color_light),
                selected = !dark,
                onClick = { dark = false },
            )
            CliChoiceChip(
                label = stringResource(R.string.editor_typography_color_dark),
                selected = dark,
                onClick = { dark = true },
            )
            Box(Modifier.weight(1f))
            val argb = pair.of(dark)
            Text(
                stringResource(R.string.editor_typography_color_follow),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Switch(
                checked = argb == null,
                onCheckedChange = { follow ->
                    onChange(pair.with(dark, if (follow) null else fallback(dark).toArgb().toLong() and 0xFFFFFFFFL))
                },
            )
        }
        val argb = pair.of(dark)
        if (argb != null) ColorPickerRow(Color(argb.toInt())) { onChange(pair.with(dark, it.toArgb().toLong() and 0xFFFFFFFFL)) }
    }
}

@Composable
private fun ColorPairSummaryDots(pair: EditorColorPair, fallback: (dark: Boolean) -> Color) {
    val hasCustom = pair.light != null || pair.dark != null
    if (!hasCustom) {
        Text(
            text = stringResource(R.string.editor_typography_color_follow),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(false, true).forEach { isDark ->
                val color = pair.of(isDark)?.let { Color(it.toInt()) } ?: fallback(isDark)
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(color)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                )
            }
        }
    }
}

/** Font choices offered by the editor; custom appears only once a font has been imported. */
fun editorFontChoices(display: DisplaySetting): List<String> =
    EditorFontIds.ALL.filter { it != EditorFontIds.CUSTOM || display.chatCustomFontPath.isNotBlank() }

@Composable
internal fun editorFontLabel(id: String, display: DisplaySetting): String = when (id) {
    EditorFontIds.SYSTEM -> stringResource(R.string.editor_font_system)
    EditorFontIds.SERIF -> stringResource(R.string.editor_font_serif)
    EditorFontIds.JETBRAINS_MONO -> "JetBrains Mono"
    EditorFontIds.CUSTOM -> stringResource(R.string.editor_font_custom, display.chatCustomFontName.ifBlank { "…" })
    else -> DownloadableFonts.byId(id)?.displayName ?: id
}

private fun formatMegabytes(bytes: Long): String = "%.1f MB".format(bytes / 1_000_000.0)

/** Download state and actions of one downloadable font; shared by the editor sheet and the chat font setting. */
@Composable
fun DownloadableFontStatus(font: DownloadableFont, modifier: Modifier = Modifier) {
    val downloads = koinInject<FontDownloadService>()
    val states by downloads.states.collectAsState()
    val installed by downloads.installed.collectAsState()
    val state = states[font.id]
    val start = {
        try { downloads.start(font.id) } catch (_: FontDownloadAlreadyRunningException) { }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val text = when {
                state?.downloading == true -> stringResource(R.string.editor_font_downloading,
                    (state.bytesRead * 100 / state.totalBytes.coerceAtLeast(1)).toInt())
                state != null -> stringResource(R.string.editor_font_failed, state.error.orEmpty())
                font.id in installed -> stringResource(R.string.editor_font_downloaded, formatMegabytes(font.sizeBytes))
                else -> stringResource(R.string.editor_font_not_downloaded, formatMegabytes(font.sizeBytes))
            }
            Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                color = if (state != null && !state.downloading) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            when {
                state?.downloading == true -> TextButton(onClick = { downloads.cancel(font.id) }) { Text(stringResource(R.string.editor_font_cancel)) }
                state != null -> TextButton(onClick = { start() }) { Text(stringResource(R.string.editor_font_retry)) }
                font.id in installed -> TextButton(onClick = {
                    try { downloads.delete(font.id) } catch (_: FontDownloadAlreadyRunningException) { }
                }) { Text(stringResource(R.string.editor_font_delete)) }
                else -> TextButton(onClick = { start() }) { Text(stringResource(R.string.editor_font_download)) }
            }
        }
        if (state?.downloading == true) {
            LinearProgressIndicator(
                progress = { state.bytesRead.toFloat() / state.totalBytes.coerceAtLeast(1) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun TypographyStepper(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    step: Float,
    format: (Float) -> String,
    onChange: (Float) -> Unit,
) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val shown = dragging ?: value
    fun snap(v: Float) = ((v - range.start) / step).roundToInt() * step + range.start
    Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 16.sp),
                modifier = Modifier.weight(1f),
            )
            Text(
                format(shown),
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.height(28.dp),
        ) {
            IconButton(
                onClick = { onChange(snap(value - step).coerceIn(range)) },
                enabled = value > range.start,
                modifier = Modifier.size(26.dp),
            ) {
                Icon(HugeIcons.MinusSign, contentDescription = null, modifier = Modifier.size(15.dp))
            }
            Slider(
                value = shown,
                onValueChange = { dragging = it },
                onValueChangeFinished = { dragging?.let { onChange(snap(it).coerceIn(range)) }; dragging = null },
                // Continuous track (30–40 tick marks would crowd it); the value snaps to [step] on release.
                valueRange = range,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = { onChange(snap(value + step).coerceIn(range)) },
                enabled = value < range.endInclusive,
                modifier = Modifier.size(26.dp),
            ) {
                Icon(HugeIcons.PlusSign, contentDescription = null, modifier = Modifier.size(15.dp))
            }
        }
    }
}

/**
 * Font, size, letter spacing and line spacing controls with a live preview. [sizeUnit] is the
 * label of [EditorTypography.fontSize] (sp in the App).
 */
@Composable
fun EditorTypographyControls(
    typography: EditorTypography,
    display: DisplaySetting,
    default: EditorTypography,
    onChange: (EditorTypography) -> Unit,
    sizeUnit: String = "sp",
) {
    var expandTextColor by remember { mutableStateOf(false) }
    var expandQuoteColor by remember { mutableStateOf(false) }
    val family = rememberEditorFontFamily(typography.font, display)
    val tertiary = MaterialTheme.colorScheme.tertiary
    val quoted = typography.quoteColor.current() ?: tertiary
    val sample = stringResource(R.string.editor_typography_preview) + "\n" + stringResource(R.string.editor_typography_preview_quote)

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                remember(sample, typography.quoteHighlight, quoted) {
                    AnnotatedString.Builder(sample).apply {
                        if (typography.quoteHighlight) workspaceQuotedSpans(sample).forEach { addStyle(SpanStyle(color = quoted), it.start, it.end) }
                    }.toAnnotatedString()
                },
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = family,
                    fontSize = typography.fontSize.sp,
                    letterSpacing = typography.letterSpacing.em,
                    lineHeight = (typography.fontSize * typography.lineHeight).sp,
                    color = editorTextColor(Color.Unspecified, typography),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    stringResource(R.string.editor_typography_font),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 16.sp),
                )
                TextButton(
                    onClick = { onChange(default) },
                    enabled = typography != default,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.heightIn(min = 24.dp),
                ) {
                    Text(stringResource(R.string.editor_typography_reset), style = MaterialTheme.typography.labelMedium)
                }
            }
            Select(
                options = editorFontChoices(display).let { if (typography.font in it) it else it + typography.font },
                selectedOption = typography.font,
                onOptionSelected = { id -> onChange(typography.copy(font = id)) },
                modifier = Modifier.fillMaxWidth(),
                optionToString = { editorFontLabel(it, display) },
                optionLeading = { id -> Text("Aa", fontFamily = rememberEditorFontFamily(id, display)) },
            )
            DownloadableFonts.byId(typography.font)?.let { font ->
                DownloadableFontStatus(font)
                Text(
                    stringResource(R.string.editor_font_license, font.license),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            TypographyStepper(
                label = stringResource(R.string.editor_typography_font_size),
                value = typography.fontSize,
                range = EditorTypography.MIN_FONT_SIZE..EditorTypography.MAX_FONT_SIZE,
                step = 1f,
                format = { "${it.roundToInt()} $sizeUnit" },
                onChange = { onChange(typography.copy(fontSize = it)) },
            )
            TypographyStepper(
                label = stringResource(R.string.editor_typography_letter_spacing),
                value = typography.letterSpacing,
                range = EditorTypography.MIN_LETTER_SPACING..EditorTypography.MAX_LETTER_SPACING,
                step = 0.01f,
                format = { "%.2f em".format(it) },
                onChange = { onChange(typography.copy(letterSpacing = it)) },
            )
            TypographyStepper(
                label = stringResource(R.string.editor_typography_line_height),
                value = typography.lineHeight,
                range = EditorTypography.MIN_LINE_HEIGHT..EditorTypography.MAX_LINE_HEIGHT,
                step = 0.05f,
                format = { "%.2f×".format(it) },
                onChange = { onChange(typography.copy(lineHeight = it)) },
            )
            TypographyStepper(
                label = stringResource(R.string.editor_typography_text_brightness),
                value = typography.textBrightness,
                range = EditorTypography.MIN_TEXT_BRIGHTNESS..1f,
                step = 0.05f,
                format = { "${(it * 100).roundToInt()}%" },
                onChange = { onChange(typography.copy(textBrightness = it)) },
            )

            // 文字颜色：平时单行色点摘要，点开再展开调色板
            val textFallback = { isDark: Boolean -> if (isDark) Color(0xFFE3E2E9) else Color(0xFF1A1B20) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { expandTextColor = !expandTextColor }
                    .heightIn(min = 36.dp)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.editor_typography_text_color),
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
                    modifier = Modifier.weight(1f),
                )
                ColorPairSummaryDots(pair = typography.textColor, fallback = textFallback)
                Icon(
                    imageVector = if (expandTextColor) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expandTextColor) {
                EditorColorPairPicker(
                    pair = typography.textColor,
                    fallback = textFallback,
                    onChange = { onChange(typography.copy(textColor = it)) },
                )
            }

            // 引号高亮：开关同行放色点，开启后点行展开调色板
            val quoteFallback = { _: Boolean -> tertiary }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .then(if (typography.quoteHighlight) Modifier.clickable { expandQuoteColor = !expandQuoteColor } else Modifier)
                    .heightIn(min = 36.dp)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        stringResource(R.string.editor_typography_quote_color),
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
                    )
                    Text(
                        stringResource(R.string.editor_typography_quote_color_desc),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (typography.quoteHighlight) {
                    ColorPairSummaryDots(pair = typography.quoteColor, fallback = quoteFallback)
                    Icon(
                        imageVector = if (expandQuoteColor) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = typography.quoteHighlight,
                    onCheckedChange = { on ->
                        if (!on) expandQuoteColor = false
                        onChange(typography.copy(quoteHighlight = on))
                    },
                )
            }
            if (typography.quoteHighlight && expandQuoteColor) {
                EditorColorPairPicker(
                    pair = typography.quoteColor,
                    fallback = quoteFallback,
                    onChange = { onChange(typography.copy(quoteColor = it)) },
                )
            }
        }
    }
}

/** Writes only the App editor typography, on top of the latest settings (field-level). */
@Composable
internal fun rememberAppEditorTypographyWriter(): (EditorTypography) -> Unit {
    val settingsStore = koinInject<SettingsStore>()
    val appScope = koinInject<AppScope>()
    return remember(settingsStore, appScope) {
        { next ->
            appScope.launch {
                settingsStore.tryUpdate { settings ->
                    settings.copy(displaySetting = settings.displaySetting.copy(workspaceEditorTypography = next))
                }
            }
        }
    }
}

private data class DraftPaper(val colors: ReadingColors, val origin: IntOffset, val size: IntSize)
private val LocalDraftPaper = compositionLocalOf<DraftPaper?> { null }

// A sheet has many independently clickable draft cards. Share one viewport-sized paper and
// show it only through each text area, leaving the surrounding card controls in their own theme.
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceDraftColumn(
    modifier: Modifier,
    scroll: ScrollState,
    padding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val preset = readingPreset(ReadingScene.EDIT)
    val ime = preset != null && WindowInsets.isImeVisible
    var size by remember { mutableStateOf(IntSize.Zero) }
    var origin by remember { mutableStateOf(IntOffset.Zero) }
    val paper = rememberReadingPaper(preset, size, LocalAmoledStrong.current)
    val measured = if (paper == null) modifier else modifier.onGloballyPositioned { coords ->
        origin = coords.positionInWindow().round()
        if (!ime || size.width != coords.size.width || size.height < coords.size.height) size = coords.size
    }
    CompositionLocalProvider(LocalDraftPaper provides paper?.let { DraftPaper(it, origin, size) }) {
        Column(
            measured.verticalScroll(scroll).padding(padding),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
internal fun WorkspaceDraftText(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    val paper = LocalDraftPaper.current
    val style = MaterialTheme.typography.bodyMedium
    if (paper == null) {
        Text(text, modifier = modifier, style = style, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        return
    }
    val colors = paper.colors
    val quote = if (LocalSettings.current.displaySetting.appEditorTypography.quoteHighlight) colors.quote else Color.Unspecified
    val shown = remember(text, quote) {
        AnnotatedString.Builder(text).apply {
            if (quote.isSpecified) workspaceQuotedSpans(text).forEach {
                addStyle(SpanStyle(color = quote), it.start, it.end)
            }
        }.toAnnotatedString()
    }
    var position by remember { mutableStateOf(IntOffset.Zero) }
    val area = modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
    val anchored = if (colors.bitmap == null) area else area.onGloballyPositioned { position = it.positionInWindow().round() }
    Text(
        shown, style = style, color = colors.ink, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
        modifier = anchored.drawBehind {
            drawRect(colors.bg)
            colors.bitmap?.let { image ->
                clipRect {
                    drawImage(image, dstOffset = paper.origin - position, dstSize = paper.size, filterQuality = FilterQuality.None)
                }
            }
        }.padding(8.dp),
    )
}

// These fields supply their own selected foreground. Match the native highlight to the span
// through spaces and line breaks, where a glyph background alone cannot cover the selection.
@Composable
internal fun readingFieldSelectionColors(): TextSelectionColors {
    val paper = LocalReadingColors.current ?: return LocalTextSelectionColors.current
    return remember(paper.caret, paper.select) { TextSelectionColors(paper.caret, paper.select) }
}

@Composable
internal fun rememberReadingSelection(): OutputTransformation {
    val paper = LocalReadingColors.current
    val selectionStyle by rememberUpdatedState(paper?.let { SpanStyle(background = it.select, color = it.selectedInk) })
    return remember {
        OutputTransformation {
            addLongLineParagraphs()
            selectionStyle?.let { style ->
                val range = selection
                if (!range.collapsed) addStyle(style, range.min, range.max)
            }
        }
    }
}

internal fun TextFieldState.readingSample(firstVisible: Int = selection.min - 100): String {
    val source = text
    val start = firstVisible.coerceIn(0, (source.length - 600).coerceAtLeast(0))
    val end = (start + 600).coerceAtMost(source.length)
    return source.subSequence(
        if (start > 0 && source[start].isLowSurrogate()) start - 1 else start,
        if (end < source.length && source[end].isLowSurrogate()) end - 1 else end,
    ).toString()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceEditorTypographySheet(
    scene: ReadingScene,
    sample: String,
    viewport: IntSize,
    onDismiss: () -> Unit,
    topRows: (@Composable () -> Unit)? = null,
    extraRows: @Composable () -> Unit = {},
) {
    val display = LocalSettings.current.displaySetting
    var readingOpen by remember { mutableStateOf(false) }
    if (readingOpen) {
        ReadingPanel(scene, sample, viewport = viewport, onDismiss = onDismiss)
        return
    }
    val write = rememberAppEditorTypographyWriter()
    var typography by remember { mutableStateOf(display.appEditorTypography) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp)
                    .navigationBarsPadding()
                    .widthIn(max = 640.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                topRows?.let { rows ->
                    rows()
                    HorizontalDivider()
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.editor_typography_title),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 15.5.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                    TextButton(onClick = { readingOpen = true }) { Text(stringResource(R.string.reading_appearance)) }
                }
                EditorTypographyControls(
                    typography = typography,
                    display = display,
                    default = EditorTypography.APP_DEFAULT,
                    onChange = { next ->
                        typography = next
                        write(next)
                    },
                )
                extraRows()
                HorizontalDivider()
                WorkspaceEditorAutoPairRow()
                HorizontalDivider()
                WorkspaceEditorToolbarSettingRows()
            }
        }
    }
}

/** The App editor's 快捷栏位置 and 快捷栏尺寸, also on 设置-偏好设置-工作区; written on top of the latest settings. */
@Composable
private fun WorkspaceEditorToolbarSettingRows() {
    val settingsStore = koinInject<SettingsStore>()
    val appScope = koinInject<AppScope>()
    val display = LocalSettings.current.displaySetting
    Column(Modifier.padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.setting_workspace_editor_toolbar_position),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            WorkspaceEditorToolbarPositionSelector(display.workspaceEditorToolbarAtBottom) { atBottom ->
                appScope.launch {
                    settingsStore.tryUpdate { it.copy(displaySetting = it.displaySetting.copy(workspaceEditorToolbarAtBottom = atBottom)) }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.setting_workspace_editor_toolbar_size),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            WorkspaceEditorToolbarSizeSelector(WorkspaceEditorToolbarSize.of(display.workspaceEditorToolbarSize)) { size ->
                appScope.launch {
                    settingsStore.tryUpdate { it.copy(displaySetting = it.displaySetting.copy(workspaceEditorToolbarSize = size.id)) }
                }
            }
        }
    }
}

/** The App editor's 自动补全成对符号 switch, also on 设置-偏好设置-工作区; written on top of the latest settings. */
@Composable
private fun WorkspaceEditorAutoPairRow() = DisplaySwitchRow(
    title = stringResource(R.string.setting_workspace_editor_auto_pair),
    description = stringResource(R.string.setting_workspace_editor_auto_pair_desc),
    checked = LocalSettings.current.displaySetting.workspaceEditorAutoPair,
) { display, value -> display.copy(workspaceEditorAutoPair = value) }

/** Reading mode's 翻页方式 selector, also on 设置-偏好设置-工作区; written on top of the latest settings. */
@Composable
internal fun WorkspaceReaderModeRow() {
    val settingsStore = koinInject<SettingsStore>()
    val appScope = koinInject<AppScope>()
    val verticalScroll = LocalSettings.current.displaySetting.workspaceReaderVerticalScroll
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.setting_workspace_reader_mode),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        WorkspaceReaderModeSelector(verticalScroll) { next ->
            appScope.launch {
                settingsStore.tryUpdate { it.copy(displaySetting = it.displaySetting.copy(workspaceReaderVerticalScroll = next)) }
            }
        }
    }
}

/** Horizontal pages / Vertical scroll for reading mode, shared between Aa sheet and Workspace preferences. */
@Composable
internal fun WorkspaceReaderModeSelector(verticalScroll: Boolean, onChange: (Boolean) -> Unit) {
    val options = listOf(
        false to R.string.setting_workspace_reader_mode_horizontal,
        true to R.string.setting_workspace_reader_mode_vertical,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (value, label) ->
            CliChoiceChip(
                label = stringResource(label),
                selected = verticalScroll == value,
                onClick = { onChange(value) },
            )
        }
    }
}

/** Reading mode's 音量键翻页 switch, also on 设置-偏好设置-工作区; written on top of the latest settings. */
@Composable
internal fun WorkspaceReaderVolumeKeysRow() = DisplaySwitchRow(
    title = stringResource(R.string.setting_workspace_reader_volume_keys),
    description = stringResource(R.string.setting_workspace_reader_volume_keys_desc),
    checked = LocalSettings.current.displaySetting.workspaceReaderVolumeKeys,
) { display, value -> display.copy(workspaceReaderVolumeKeys = value) }

@Composable
private fun DisplaySwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    update: (DisplaySetting, Boolean) -> DisplaySetting,
) {
    val settingsStore = koinInject<SettingsStore>()
    val appScope = koinInject<AppScope>()
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = { value ->
            appScope.launch {
                settingsStore.tryUpdate { it.copy(displaySetting = update(it.displaySetting, value)) }
            }
        }, modifier = Modifier.padding(start = 12.dp))
    }
}

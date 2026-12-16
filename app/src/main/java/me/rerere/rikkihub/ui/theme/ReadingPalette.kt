package me.rerere.rikkihub.ui.theme

import androidx.annotation.StringRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import kotlin.math.roundToInt
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.appEditorTypography
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.setting.formatHslCode

internal fun Color.readingHex() = "#" + (toArgb() and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()

private enum class InkRole(@StringRes val title: Int) {
    PAPER(R.string.reading_bg),
    BODY(R.string.reading_ink),
    QUOTE(R.string.reading_quote),
    LINK(R.string.reading_link),
    SELECTION(R.string.reading_select),
    CARET(R.string.reading_caret);

    fun color(style: ReadingStyle) = when (this) {
        PAPER -> style.bg
        BODY -> style.ink
        QUOTE -> style.quote
        LINK -> style.link
        SELECTION -> style.select
        CARET -> style.caret
    }

    fun withColor(style: ReadingStyle, value: String?) = when (this) {
        PAPER -> style.copy(bg = value ?: style.bg)
        BODY -> style.copy(ink = value ?: style.ink)
        QUOTE -> style.copy(quote = value)
        LINK -> style.copy(link = value)
        SELECTION -> style.copy(select = value)
        CARET -> style.copy(caret = value)
    }

    fun effective(paper: ReadingPaper) = when (this) {
        PAPER -> paper.bg
        BODY -> paper.ink
        QUOTE -> paper.quote
        LINK -> paper.link
        SELECTION -> paper.select
        CARET -> paper.caret
    }
}

@Composable
internal fun ReadingPalette(
    preset: ReadingPreset,
    editor: ReadingEditor,
    dark: Boolean,
    fallback: ReadingPreset,
    onInvalid: (Boolean) -> Unit,
    onChange: ((ReadingPreset) -> ReadingPreset) -> Unit,
) {
    var advanced by remember { mutableStateOf(false) }
    var role by remember { mutableStateOf(InkRole.PAPER) }
    val style = preset.style
    val paper = remember(style) { plainReadingPaper(preset) }
    val typography = LocalSettings.current.displaySetting.appEditorTypography
    val id = editor.resolved.id(dark)
    fun record(value: String) {
        editor.recents = (listOf(value) + editor.recents).distinct().take(8)
    }
    fun setColor(value: String?) {
        onInvalid(false)
        onChange { it.copy(style = role.withColor(it.style, value)) }
    }
    val swatches: @Composable (List<InkRole>) -> Unit = { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (entry in row) {
                val selected = entry == role
                val shape = MaterialTheme.shapes.small
                val value = entry.color(style)
                val swatch = value?.let { Color(android.graphics.Color.parseColor(it)) } ?: entry.effective(paper)
                Row(
                    modifier = Modifier.weight(1f).heightIn(min = 39.dp).clip(shape)
                        .border(if (selected) 1.5.dp else .7.dp,
                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)
                        .selectable(selected, role = Role.RadioButton) { role = entry; onInvalid(false) }
                        .padding(horizontal = 6.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(Modifier.size(20.dp).background(swatch, shape).border(.5.dp, MaterialTheme.colorScheme.outline, shape))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(entry.title), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(value ?: stringResource(R.string.reading_derive), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    swatches(InkRole.entries.take(2))
    Column(
        Modifier.fillMaxWidth().animateContentSize(tween(185)),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 34.dp).clickable {
                advanced = !advanced
                if (!advanced && role != InkRole.PAPER && role != InkRole.BODY) role = InkRole.PAPER
                onInvalid(false)
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.reading_advanced), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            Crossfade(advanced, animationSpec = tween(140), label = "Advanced colors") { expanded ->
                GlyphIcon(if (expanded) Glyphs.Collapse else Glyphs.Expand, null, size = 17.dp)
            }
        }
        if (advanced) {
            for (pair in InkRole.entries.drop(2).chunked(2)) swatches(pair)
            val example = stringResource(R.string.editor_typography_preview_quote)
            val state = remember(example) { TextFieldState(example) }
            ReadingTheme(paper) {
                BasicTextField(
                    state = state,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = paper.ink),
                    cursorBrush = SolidColor(paper.caret),
                    modifier = Modifier.fillMaxWidth().background(paper.bg, MaterialTheme.shapes.small).padding(9.dp),
                )
            }
        }
    }
    val initial = editor.preset(editor.origin(id)) ?: fallback
    val required = role == InkRole.PAPER || role == InkRole.BODY
    val current = role.color(style) ?: role.effective(paper).readingHex()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(role.title), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        TextButton(onClick = { setColor(if (required) role.color(initial.style) else null) },
            enabled = if (required) editor.editing(id) else role.color(style) != null) {
            Text(stringResource(if (required) R.string.editor_typography_reset else R.string.reading_derive))
        }
    }
    key(role, dark) {
        ColorPad(current, onChange = { setColor(it) }, onFinished = ::record, onInvalid = onInvalid)
    }
    if (editor.recents.isNotEmpty()) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.Start),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.reading_recent), modifier = Modifier.padding(top = 5.dp),
                style = MaterialTheme.typography.labelMedium)
            for (color in editor.recents) {
                Box(
                    Modifier.size(31.dp).clip(MaterialTheme.shapes.small)
                        .background(Color(android.graphics.Color.parseColor(color)))
                        .border(.6.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small)
                        .semantics { contentDescription = color }
                        .clickable { setColor(color); record(color) },
                )
            }
        }
    }
    ReadingSlider(R.string.editor_typography_text_brightness, style.level.toFloat(), 40f..100f) { v ->
        onChange { it.copy(style = it.style.copy(level = v.roundToInt())) }
    }
    OutlinedButton(onClick = {
        onInvalid(false)
        onChange { original ->
            original.copy(style = original.style.copy(
                ink = typography.textColor.of(dark)?.let { Color(it.toInt()).readingHex() } ?: fallback.style.ink,
                quote = typography.quoteColor.of(dark)?.let { Color(it.toInt()).readingHex() },
                level = (typography.textBrightness * 100).roundToInt(),
            ))
        }
    }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.reading_carry)) }
}

private val hexPattern = Regex("#?[0-9a-fA-F]{6}")
private val hslPattern = Regex("""hsl\(\s*([\d.]+)(?:\s*,\s*|\s+)([\d.]+)%(?:\s*,\s*|\s+)([\d.]+)%\s*\)""", RegexOption.IGNORE_CASE)

private fun parseReadingColor(raw: String): String? {
    if (raw.matches(hexPattern)) return "#" + raw.removePrefix("#").uppercase()
    val match = hslPattern.matchEntire(raw) ?: return null
    val (h, s, l) = match.groupValues.drop(1).map { it.toFloatOrNull() ?: return null }
    if (h !in 0f..360f || s !in 0f..100f || l !in 0f..100f) return null
    return Color.hsl(h, s / 100f, l / 100f).readingHex()
}

@Composable
private fun ColorPad(
    value: String,
    onChange: (String) -> Unit,
    onFinished: (String) -> Unit,
    onInvalid: (Boolean) -> Unit,
) {
    var hue by remember { mutableFloatStateOf(0f) }
    var sat by remember { mutableFloatStateOf(0f) }
    var light by remember { mutableFloatStateOf(0f) }
    var hsl by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    fun code(rgb: String): String {
        if (!hsl) return rgb
        val components = FloatArray(3)
        ColorUtils.colorToHSL(android.graphics.Color.parseColor(rgb), components)
        return formatHslCode(components[0], components[1], components[2])
    }
    fun load(rgb: String) {
        val values = FloatArray(3)
        android.graphics.Color.colorToHSV(android.graphics.Color.parseColor(rgb), values)
        if (values[1] > 0) hue = values[0]
        sat = values[1]
        light = values[2]
        shown = rgb
    }
    if (shown != value) {
        load(value)
        text = code(value)
        invalid = false
    }
    fun pick(h: Float = hue, s: Float = sat, v: Float = light) {
        hue = h
        sat = s
        light = v
        shown = Color.hsv(hue, sat, light).readingHex()
        text = code(shown)
        invalid = false
        onChange(shown)
    }
    val point by rememberUpdatedState<(Float, Float) -> Unit> { x, y -> pick(s = x, v = y) }
    val finish by rememberUpdatedState { onFinished(shown) }
    Canvas(
        Modifier.fillMaxWidth().height(125.dp).clip(MaterialTheme.shapes.small)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    fun select(position: Offset) {
                        point((position.x / size.width).coerceIn(0f, 1f), (1 - position.y / size.height).coerceIn(0f, 1f))
                    }
                    down.consume()
                    select(down.position)
                    drag(down.id) { select(it.position); it.consume() }
                    finish()
                }
            },
    ) {
        drawRect(Brush.horizontalGradient(listOf(Color.White, Color.hsv(hue, 1f, 1f))))
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
        val center = Offset(size.width * sat, size.height * (1 - light))
        drawCircle(Color.Black, 8.dp.toPx(), center, style = Stroke(3.dp.toPx()))
        drawCircle(Color.White, 8.dp.toPx(), center, style = Stroke(1.6.dp.toPx()))
    }
    ReadingSlider(R.string.reading_hue, hue, 0f..360f, unit = "°", onFinish = finish) { pick(h = it) }
    ReadingSlider(R.string.reading_saturation, sat * 100, onFinish = finish) { pick(s = it / 100) }
    ReadingSlider(R.string.reading_value, light * 100, onFinish = finish) { pick(v = it / 100) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = {
            hsl = !hsl
            text = code(shown)
            invalid = false
            onInvalid(false)
        }) { Text(if (hsl) "HSL" else "HEX") }
        OutlinedTextField(
            value = text,
            onValueChange = { next ->
                text = next.take(48)
                val parsed = parseReadingColor(text.trim())
                invalid = parsed == null
                onInvalid(invalid)
                if (parsed != null) {
                    load(parsed)
                    onChange(parsed)
                    onFinished(parsed)
                }
            },
            modifier = Modifier.weight(1f).testTag("reading_color_code"), singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
            isError = invalid,
        )
    }
    if (invalid) ReadingHint(stringResource(R.string.reading_color_error))
}

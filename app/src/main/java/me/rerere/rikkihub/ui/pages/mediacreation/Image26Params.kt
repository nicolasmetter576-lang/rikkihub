package me.rerere.rikkihub.ui.pages.mediacreation

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import me.rerere.rikkihub.ui.components.ui.inputSurface
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.MinusSign
import me.rerere.hugeicons.stroke.PlusSign
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.model.MediaCreationParams
import me.rerere.rikkihub.data.model.MediaCreationParams.Image26
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.Select

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.Image26Params(
    modelId: String,
    params: MediaCreationParams,
    hasMask: Boolean,
    update: (MediaCreationParams) -> Unit,
) {
    val options = params.image26 ?: Image26()
    val labels = image26Labels()
    val auto = stringResource(R.string.reasoning_auto)
    val focus = LocalFocusManager.current
    val error = params.image26Error()
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    var measured by remember { mutableStateOf(IntSize.Zero) }
    var countHeight by remember(
        options.format, density, measured.width, configuration.screenHeightDp, WindowInsets.isImeVisible,
    ) {
        mutableStateOf(Dp.Unspecified)
    }
    val canPreview = options.format != "gif" && options.format != "svg"
    val single = (params.count ?: 1) == 1
    fun change(value: Image26, count: Int? = params.count) {
        update(params.copy(count = count, image26 = value.takeUnless { it == Image26() }))
    }

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.media_creation_page_params) + " · " +
                modelId.substringAfterLast('-').replaceFirstChar { it.uppercase() },
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            enabled = params != MediaCreationParams(),
            onClick = {
                focus.clearFocus()
                countHeight = Dp.Unspecified
                update(MediaCreationParams())
            },
        ) { Text(stringResource(R.string.media_creation_page_params_reset)) }
    }

    Column(
        modifier = Modifier.weight(1f, fill = false)
            .height(countHeight)
            .onSizeChanged { measured = it }
            .verticalScroll(rememberScrollState()),
        verticalArrangement = if (!single && countHeight != Dp.Unspecified) {
            Arrangement.SpaceBetween
        } else Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1.18f)) {
                val label = stringResource(R.string.media_creation_page_param_resolution)
                FieldLabel(label)
                var expanded by remember { mutableStateOf(false) }
                InputRow {
                    InlineInput(
                        label = label,
                        value = params.resolution.orEmpty(),
                        hint = auto,
                        keyboard = KeyboardType.Ascii,
                        onChange = { text ->
                            val size = text.trim().lowercase().replace('×', 'x').ifEmpty { null }
                            update(params.copy(resolution = size))
                        },
                    )
                    Box {
                        ParameterKey(onClick = {
                            focus.clearFocus()
                            expanded = true
                        }) { GlyphIcon(Glyphs.Expand, label, size = 16.dp) }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            for (size in sizes) {
                                DropdownMenuItem(
                                    text = { Text(size ?: auto) },
                                    onClick = {
                                        expanded = false
                                        update(params.copy(resolution = size))
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (options.format != "svg") {
                NumberField(
                    stringResource(R.string.media_creation_page_param_count),
                    params.count, 1, 1..10, Modifier.weight(1f),
                ) { count ->
                    // 数量切换时固定本次面板高度，预览选项在下面滚动，不挪动手指下的按键。
                    if (canPreview && single != ((count ?: 1) == 1) && countHeight == Dp.Unspecified) {
                        countHeight = with(density) { measured.height.toDp() }
                    }
                    change(options.copy(partialImages = options.partialImages.takeIf { (count ?: 1) == 1 }), count)
                }
            }
        }
        if (error != null) Text(
            text = stringResource(error),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
        val levels = listOf(null, "low", "medium", "high")
        val strengths = levels + listOf("xhigh", "max")
        val levelLabel: (String?) -> String = { labels[it] ?: auto }
        Choices(R.string.media_image26_quality, strengths, options.quality, levelLabel) {
            change(options.copy(quality = it))
        }
        Choices(R.string.media_image26_complexity, levels, options.complexity, levelLabel) {
            change(options.copy(complexity = it))
        }
        Choices(
            R.string.media_image26_format,
            if (hasMask) listOf("png", "jpeg", "webp", "svg") else listOf("png", "jpeg", "webp", "gif", "svg"),
            options.format ?: "png",
            { it.uppercase() },
        ) { format ->
            change(options.withFormat(format), if (format == "svg") 1 else params.count)
        }
        when (options.format) {
            "jpeg", "webp" -> Row(verticalAlignment = Alignment.CenterVertically) {
                val label = stringResource(R.string.media_image26_compression)
                FieldLabel(label, Modifier.weight(1f))
                NumericInput(label, options.compression, 100, 0..100, step = 5, modifier = Modifier.weight(1f)) {
                    change(options.copy(compression = it))
                }
            }
            "gif" -> Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                NumberField(
                    stringResource(R.string.media_image26_frames),
                    options.frames, 9, 2..16, Modifier.weight(1f),
                ) { change(options.copy(frames = it)) }
                NumberField(
                    stringResource(R.string.media_image26_duration),
                    options.frameDurationMs, 200, 20..2000, Modifier.weight(1f), step = 10,
                ) { change(options.copy(frameDurationMs = it)) }
            }
            "svg" -> {
                val author = stringResource(R.string.media_image26_author)
                FieldLabel(author)
                InputRow {
                    InlineInput(
                        label = author,
                        value = options.svgModel.orEmpty(),
                        hint = stringResource(R.string.media_image26_author_hint),
                        keyboard = KeyboardType.Ascii,
                    ) { text ->
                        val model = text.trim().ifEmpty { null }
                        change(options.copy(svgModel = model, svgEffort = options.svgEffort.takeIf { model != null }))
                    }
                }
                if (options.svgModel != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FieldLabel(stringResource(R.string.media_image26_effort), Modifier.weight(1f))
                        Select(
                            options = listOf(null, "none", "minimal") + strengths.drop(1),
                            selectedOption = options.svgEffort,
                            onOptionSelected = { change(options.copy(svgEffort = it)) },
                            optionToString = { levelLabel(it) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
        val backgrounds = when (options.format) {
            null, "png", "webp" -> listOf(null, "opaque", "transparent")
            else -> listOf(null, "opaque")
        }
        Choices(R.string.media_image26_background, backgrounds, options.background, levelLabel) {
            change(options.copy(background = it))
        }
        Choices(R.string.media_image26_moderation, listOf(null, "low"), options.moderation, levelLabel) {
            change(options.copy(moderation = it))
        }
        if (single && canPreview) {
            val off = stringResource(R.string.reasoning_off)
            Choices(R.string.media_image26_preview, listOf(null, 1, 2, 3), options.partialImages, { it?.toString() ?: off }) {
                change(options.copy(partialImages = it))
            }
            if (options.partialImages != null) {
                FieldLabel(stringResource(R.string.media_image26_preview_hint))
            }
        }
    }
}

private val sizes = listOf(null, "1024x1024", "1536x1024", "1024x1536", "2048x2048", "3840x2160", "2160x3840")

@Composable
private fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun <T> Choices(label: Int, values: List<T>, value: T, display: (T) -> String, onChange: (T) -> Unit) {
    val title = stringResource(label)
    val focus = LocalFocusManager.current
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge.copy(fontSize = 11.sp)
    val longest = values.maxOf { measurer.measure(display(it), style, softWrap = false).size.width }
    @Composable
    fun Buttons(row: List<T>) {
        ConnectedChoiceButtons(
            options = row,
            selected = value,
            minHeight = 40.dp,
            onSelect = {
                focus.clearFocus()
                onChange(it)
            },
        ) { option, selected -> ConnectedChoiceLabel(display(option), selected) }
    }
    // 连接按钮左右各留 8dp，选中项比邻项宽 30%。按最长译文排版，点选时不换行。
    val required = with(LocalDensity.current) {
        (longest.toDp() + 16.dp) * (values.size + 0.3f) + 2.dp * (values.size - 1)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fits = required <= maxWidth
        val inline = values.size <= 4 && required + 84.dp <= maxWidth
        if (inline) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FieldLabel(title, Modifier.width(84.dp))
                Buttons(values)
            }
        } else {
            Column {
                FieldLabel(title)
                if (fits) Buttons(values)
                else values.chunked((values.size + 1) / 2).forEach { Buttons(it) }
            }
        }
    }
}

@Composable
private fun NumberField(
    label: String,
    value: Int?,
    default: Int,
    range: IntRange,
    modifier: Modifier,
    step: Int = 1,
    onChange: (Int?) -> Unit,
) {
    Column(modifier) {
        FieldLabel(label)
        NumericInput(label, value, default, range, step, Modifier, onChange)
    }
}

@Composable
private fun NumericInput(
    label: String,
    value: Int?,
    default: Int,
    range: IntRange,
    step: Int,
    modifier: Modifier,
    onChange: (Int?) -> Unit,
) {
    val number = value ?: default
    InputRow(modifier) {
        ParameterKey(
            onClick = { onChange((number - step).coerceIn(range)) },
            enabled = number > range.first,
        ) { Icon(HugeIcons.MinusSign, "− $label", Modifier.size(16.dp)) }
        InlineInput(label, value?.toString().orEmpty(), default.toString(), KeyboardType.Number) { text ->
            if (text.length <= range.last.toString().length && text.all(Char::isDigit)) {
                onChange(text.toIntOrNull())
            }
        }
        ParameterKey(
            onClick = { onChange((number + step).coerceIn(range)) },
            enabled = number < range.last,
        ) { Icon(HugeIcons.PlusSign, "+ $label", Modifier.size(16.dp)) }
    }
}

@Composable
private fun ParameterKey(
    onClick: () -> Unit,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val face = LocalFinishes.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val colors = MaterialTheme.colorScheme
    val ink = colors.onSurface.copy(alpha = if (enabled) 1f else .38f)
    Box(
        Modifier.size(40.dp)
            .clickable(enabled = enabled, role = Role.Button, interactionSource = source, onClick = onClick)
            .padding(3.dp)
            .keySurface(colors.surfaceContainerHigh, MaterialTheme.shapes.small, pressed, face.control),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides ink, content = content)
    }
}

@Composable
private fun InputRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = modifier.fillMaxWidth().inputSurface(),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun RowScope.InlineInput(
    label: String,
    value: String,
    hint: String,
    keyboard: KeyboardType,
    onChange: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface, textAlign = TextAlign.Center)
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.weight(1f).semantics { contentDescription = label },
        textStyle = style,
        cursorBrush = SolidColor(colors.primary),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done),
        decorationBox = { inner ->
            Box(
                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (value.isEmpty()) Text(hint, style = style, color = colors.onSurfaceVariant)
                inner()
            }
        },
    )
}

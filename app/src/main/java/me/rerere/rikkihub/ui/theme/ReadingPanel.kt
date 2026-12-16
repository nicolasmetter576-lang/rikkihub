package me.rerere.rikkihub.ui.theme

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Pen01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.appEditorTypography
import me.rerere.rikkihub.data.files.ReadingShareImage
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.ui.components.richtext.withQuotedTextHighlight
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkihub.ui.components.ui.FormSwitch
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Select
import me.rerere.rikkihub.ui.components.ui.Slider
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.chat.AssistantBackground
import org.koin.compose.koinInject

private enum class ReadingTab(@StringRes val title: Int) {
    PAPER(R.string.reading_paper),
    COLOR(R.string.reading_palette),
    PICTURE(R.string.reading_picture),
    SCOPE(R.string.reading_scope),
}

@Composable
internal fun ReadingOverview(onDismiss: () -> Unit) {
    val reading = LocalAppearance.current.reading
    var active by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<ReadingScene?>(null) }
    if (active) {
        ReadingPanel(target, sample = "", onDismiss = { active = false })
        return
    }
    val names = mapOf(
        "warm" to stringResource(R.string.reading_warm),
        "jade" to stringResource(R.string.reading_jade),
        "rice" to stringResource(R.string.reading_rice),
    )
    fun name(id: String) = names[id] ?: reading.presets[id]?.style?.name.orEmpty()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(stringResource(R.string.reading_appearance), style = MaterialTheme.typography.titleMediumEmphasized)
            Text(stringResource(R.string.reading_overview_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 6.dp))
            for (scene in listOf(null) + ReadingScene.entries) {
                val binding = reading.choice(scene)
                val description = when (binding) {
                    ReadingChoice.Original -> stringResource(R.string.reading_original)
                    ReadingChoice.Inherit -> stringResource(R.string.reading_follow)
                    is ReadingChoice.Fixed -> name(binding.id)
                    is ReadingChoice.Auto -> name(binding.light) + " / " + name(binding.dark)
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 46.dp)
                        .clickable { target = scene; active = true }.padding(vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(scene?.title ?: R.string.reading_default), style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f))
                    Text(description, modifier = Modifier.weight(1.35f, fill = false), maxLines = 2,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    GlyphIcon(Glyphs.Forward, null, size = 16.dp)
                }
                if (scene == null) HorizontalDivider()
            }
        }
    }
}

@Composable
internal fun ReadingPanel(
    scene: ReadingScene?,
    sample: String,
    assistant: Assistant? = null,
    viewport: IntSize? = null,
    onDismiss: () -> Unit,
) = key(scene, assistant?.id) {
    val context = LocalContext.current
    val settings = LocalSettings.current
    val store = koinInject<SettingsStore>()
    val scope = rememberCoroutineScope()
    val currentAssistant = rememberUpdatedState(assistant)
    val editor = remember { ReadingEditor(context, store, scope, settings, scene, currentAssistant) }
    DisposableEffect(editor) { onDispose { editor.files.close() } }
    val dark = LocalDarkMode.current
    val strong = LocalAmoledStrong.current
    val type = settings.displaySetting.appEditorTypography
    var reverseSlot by remember(dark) { mutableStateOf(false) }
    val editDark = if (editor.resolved is ReadingChoice.Auto && reverseSlot) !dark else dark
    val colors = if (editDark == dark) MaterialTheme.colorScheme else {
        val amoled by me.rerere.rikkihub.ui.hooks.rememberAmoledDarkMode()
        val black by me.rerere.rikkihub.ui.hooks.rememberAmoledStrongMode()
        rememberInterfaceColors(settings, LocalDesign.current, editDark, amoled, editDark && amoled && black)
    }
    val original = stringResource(R.string.reading_original)
    val fallback = remember(type, colors, editDark, original, scene) {
        val usesAa = scene == ReadingScene.EDIT || scene == ReadingScene.READ || scene == ReadingScene.NOTE
        val text = if (usesAa) type.textColor.of(editDark)?.let { Color(it.toInt()) } ?: colors.onSurface else colors.onSurface
        val bg = if (scene == ReadingScene.EDIT || scene == ReadingScene.NOTE) colors.surfaceContainerHighest else colors.surface
        ReadingPreset(ReadingStyle(original, bg.readingHex(), text.readingHex(),
            quote = if (usesAa) type.quoteColor.of(editDark)?.let { Color(it.toInt()).readingHex() } else null,
            level = if (usesAa) (type.textBrightness * 100).roundToInt() else 100))
    }
    var tab by remember { mutableStateOf(ReadingTab.PAPER) }
    var library by remember { mutableStateOf(false) }
    var composing by remember { mutableStateOf(false) }
    var full by remember { mutableStateOf(false) }
    var spot by remember { mutableStateOf(false) }
    val id = editor.resolved.id(editDark)
    var invalidColor by remember(tab, library, full, editDark, id) { mutableStateOf(false) }
    val value = editor.preset(id) ?: fallback
    val pic = value.composition
    val layout = composing && pic?.asset != null && !strong && !editor.usesAssistant
    val preview = when {
        editor.usesAssistant || id == null -> fallback.copy(style = fallback.style.copy(guard = false))
        layout -> value.copy(
            style = value.style.copy(paper = false, guard = false),
            composition = pic.copy(visible = true, opacity = 100, lightness = 0, blur = 0),
        )
        else -> value
    }
    val placeholder = stringResource(R.string.reading_sample)
    val excerpt = remember(scene, sample, placeholder) { sample.take(1200).ifBlank { placeholder } }
    var sampleSize by remember { mutableStateOf(IntSize.Zero) }
    val sourceSize = viewport?.takeIf { it.width > 0 && it.height > 0 }
    val targetSize = sourceSize ?: sampleSize
    val paper = rememberReadingPaper(preview, targetSize, strong, framing = layout)!!
    fun change(transform: (ReadingPreset) -> ReadingPreset) = editor.edit(editDark, fallback, transform)
    fun back() {
        when {
            editor.busy -> Unit
            composing -> composing = false
            full -> full = false
            library -> library = false
            else -> onDismiss()
        }
    }

    Dialog(
        onDismissRequest = ::back,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val light = LocalFinishes.current.paper.luminance() > .5f
        SideEffect {
            if (window != null) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = light
                    isAppearanceLightNavigationBars = light
                }
            }
        }
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Surface(modifier = Modifier.fillMaxSize(), color = LocalFinishes.current.paper) {
                BoxWithConstraints(
                    Modifier.fillMaxSize().safeDrawingPadding().testTag("reading_panel"),
                    contentAlignment = Alignment.Center,
                ) {
                    val wide = maxWidth >= 660.dp
                    val compact = maxHeight < 460.dp
                    val panelWidth = (maxWidth * .46f).coerceIn(335.dp, 460.dp)
                    val sampleHeight = (maxHeight * .29f).coerceIn(65.dp, 245.dp)
                    val sampleUi: @Composable (Modifier) -> Unit = { modifier ->
                        ReadingSample(
                            modifier, excerpt, paper, sourceSize, layout, spot, full, scene,
                            assistant?.takeIf { !strong && editor.usesAssistant },
                            onSize = { sampleSize = it },
                            onTransform = { pan, zoom ->
                                change { originalPreset ->
                                    originalPreset.copy(composition = originalPreset.composition?.transformed(
                                        paper.sourceSize, sampleSize, pan, zoom,
                                    ))
                                }
                            },
                            onExpand = { if (layout) composing = false else full = !full },
                        )
                    }
                    val controls: @Composable (Modifier) -> Unit = { modifier ->
                        Column(modifier.padding(horizontal = 12.dp)) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 41.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    stringResource(scene?.title ?: R.string.reading_default),
                                    modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.titleMediumEmphasized,
                                )
                                TextButton(onClick = { editor.bind(ReadingChoice.Original); library = false; composing = false }) {
                                    Text(original)
                                }
                                OutlinedButton(onClick = { library = !library; composing = false },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                                    Text(stringResource(if (library) R.string.reading_controls else R.string.reading_library))
                                }
                                IconButton(onClick = { composing = false; full = true }) {
                                    GlyphIcon(Glyphs.Fullscreen, stringResource(R.string.reading_full), size = 21.dp)
                                }
                            }
                            if (!compact || !wide) {
                                BuiltinRow(editor, id, editDark) { composing = false; library = false; invalidColor = false }
                            }
                            if (!library) {
                                ConnectedChoiceButtons(
                                    ReadingTab.entries, tab, onSelect = {
                                        tab = it
                                        composing = false
                                        invalidColor = false
                                        editor.feedback = null
                                    }, minHeight = 36.dp, modifier = Modifier.padding(vertical = 5.dp),
                                ) { option, selected -> ConnectedChoiceLabel(stringResource(option.title), selected) }
                            }
                            key(tab, library) {
                                Column(
                                    Modifier.weight(1f).fillMaxWidth().clipToBounds().panelEntrance().verticalScroll(rememberScrollState())
                                        .padding(vertical = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (compact && wide) BuiltinRow(editor, id, editDark) { composing = false; library = false }
                                    if (strong) ReadingHint(stringResource(R.string.reading_black))
                                    if (editor.assistantId != null) {
                                        FormSwitch(stringResource(R.string.reading_override), editor.assistantOverride, enabled = !strong) {
                                            editor.assistantOverride = it
                                            composing = false
                                        }
                                        if (editor.usesAssistant && !strong) ReadingHint(stringResource(R.string.reading_assistant_hint))
                                    }
                                    if (library) {
                                        val exportPaper = if (viewport != null && sourceSize == null) paper.copy(sharePreset = null) else paper
                                        ReadingLibrary(editor, value, exportPaper, id, editDark) { library = false }
                                    } else when (tab) {
                                        ReadingTab.PAPER -> PaperOptions(value, id, ::change)
                                        ReadingTab.COLOR -> ReadingPalette(value, editor, editDark, fallback,
                                            onInvalid = { invalidColor = it }, onChange = ::change)
                                        ReadingTab.PICTURE -> PictureOptions(value, editor, paper, editDark, layout, strong, { composing = it }, ::change)
                                        ReadingTab.SCOPE -> ReadingScopeOptions(editor, dark, editDark) { reverseSlot = it != dark }
                                    }
                                    if (!library && id != null && editor.editing(id)) {
                                        EditingOptions(editor, id, editDark, value)
                                    }
                                    if (!library && !layout && !editor.usesAssistant && id != null) {
                                        HorizontalDivider()
                                        FormSwitch(
                                            stringResource(R.string.reading_guard), checked = strong || value.style.guard,
                                            enabled = !strong && !editor.usesAssistant,
                                        ) { checked ->
                                            change { it.copy(style = it.style.copy(guard = checked)) }
                                            editor.feedback = if (checked) null else R.string.reading_guard_off
                                        }
                                        ReadingReport(value, paper, spot) { spot = !spot }
                                    }
                                }
                            }
                            HorizontalDivider()
                            val affected = editor.alsoAffected
                            if (affected.isNotEmpty()) {
                                val names = affected.map { stringResource(it) }
                                Text(
                                    stringResource(R.string.reading_affected, names.joinToString(" · ")),
                                    modifier = Modifier.padding(top = 4.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            editor.feedback?.let { ReadingHint(stringResource(it)) }
                            Row(Modifier.fillMaxWidth().heightIn(min = 47.dp), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = onDismiss, enabled = !editor.busy) { Text(stringResource(R.string.cancel)) }
                                val summary = if (editor.resolved is ReadingChoice.Auto)
                                    stringResource(if (editDark) R.string.setting_page_color_mode_dark else R.string.setting_page_color_mode_light) +
                                        " · " + value.style.name else value.style.name
                                Text(summary, modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                                    style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Button(
                                    modifier = Modifier.testTag("reading_apply"),
                                    enabled = !editor.busy && !invalidColor && value.style.name.isNotBlank(),
                                    onClick = {
                                        editor.perform(R.string.settings_write_unavailable) {
                                            if (editor.apply()) onDismiss()
                                        }
                                    },
                                ) { Text(stringResource(R.string.board_apply)) }
                            }
                        }
                    }
                    when {
                        full -> sampleUi(Modifier.fillMaxSize())
                        wide -> Row(Modifier.widthIn(max = 1200.dp).fillMaxSize()) {
                            sampleUi(Modifier.weight(1f).fillMaxHeight())
                            controls(Modifier.width(panelWidth).fillMaxHeight())
                        }
                        else -> Column(Modifier.fillMaxSize()) {
                            sampleUi(Modifier.fillMaxWidth().height(sampleHeight))
                            controls(Modifier.fillMaxWidth().weight(1f))
                        }
                    }
                    if (editor.busy) {
                        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .16f)).pointerInput(Unit) {
                            awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
                        }, contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(26.dp)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadingSample(
    modifier: Modifier,
    excerpt: String,
    paper: ReadingPaper,
    viewport: IntSize?,
    composing: Boolean,
    spot: Boolean,
    full: Boolean,
    scene: ReadingScene?,
    backdrop: Assistant?,
    onSize: (IntSize) -> Unit,
    onTransform: (Offset, Float) -> Unit,
    onExpand: () -> Unit,
) {
    val move by rememberUpdatedState(onTransform)
    val display = LocalSettings.current.displaySetting
    val type = display.appEditorTypography
    val style = when (scene) {
        ReadingScene.CHAT -> MaterialTheme.typography.bodyLarge.copy(
            fontFamily = rememberChatFontFamily(display),
            fontWeight = FontWeight(display.chatFontWeight),
            fontSize = 16.sp * display.fontSizeRatio,
            lineHeight = 24.sp * display.fontSizeRatio * display.chatLineHeightRatio,
            letterSpacing = display.chatLetterSpacingSp.sp,
        )
        ReadingScene.WRITE -> MaterialTheme.typography.bodyLarge
        ReadingScene.PREVIEW -> MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
        else -> MaterialTheme.typography.bodyMedium.copy(
            fontFamily = rememberEditorFontFamily(type.font, display),
            fontSize = type.fontSize.sp,
            lineHeight = (type.fontSize * type.lineHeight).sp,
            letterSpacing = type.letterSpacing.em,
        )
    }
    val quotes = when (scene) {
        ReadingScene.CHAT -> display.enableQuoteHighlight
        ReadingScene.WRITE, ReadingScene.PREVIEW -> false
        else -> type.quoteHighlight
    }
    Box(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        val frame = if ((composing || spot || full) && viewport != null && paper.bitmap != null) {
            Modifier.aspectRatio(viewport.width.toFloat() / viewport.height)
        } else Modifier.fillMaxSize()
        Box(
            frame.onSizeChanged(onSize).clip(MaterialTheme.shapes.small).drawBehind {
                drawRect(paper.bg)
                paper.bitmap?.let { image ->
                    // The compact sample looks through a smaller window into the page. Export and
                    // positioning use the original page's crop, regardless of the height of this panel.
                    val factor = maxOf(size.width / image.width, size.height / image.height)
                    val width = (image.width * factor).roundToInt()
                    val height = (image.height * factor).roundToInt()
                    drawImage(image, dstOffset = IntOffset(((size.width - width) / 2).roundToInt(),
                        ((size.height - height) / 2).roundToInt()), dstSize = IntSize(width, height),
                        filterQuality = FilterQuality.None)
                }
            }.testTag("reading_sample"),
        ) {
            if (backdrop != null) AssistantBackground(backdrop, Modifier.matchParentSize())
            if (composing) {
                Box(
                    Modifier.matchParentSize().pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ -> move(pan, zoom) }
                    }.drawBehind {
                        for (third in 1..2) {
                            val x = size.width * third / 3
                            val y = size.height * third / 3
                            drawLine(Color.White.copy(alpha = .5f), Offset(x, 0f), Offset(x, size.height))
                            drawLine(Color.White.copy(alpha = .5f), Offset(0f, y), Offset(size.width, y))
                        }
                    },
                )
                Text(stringResource(R.string.reading_gesture), color = Color.White, style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.align(Alignment.BottomStart).background(Color.Black.copy(.6f)).padding(6.dp))
            } else {
                ReadingTheme(paper) {
                    val preview = remember(excerpt, quotes, paper.quote) {
                        AnnotatedString(excerpt).withQuotedTextHighlight(if (quotes) SpanStyle(color = paper.quote) else null)
                    }
                    SelectionContainer {
                        Text(
                            preview,
                            modifier = Modifier.fillMaxSize().then(if (full) Modifier.panelEntrance() else Modifier)
                                .verticalScroll(rememberScrollState())
                                .padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = if (full) 46.dp else 12.dp),
                            color = paper.ink,
                            style = style,
                        )
                    }
                }
                val weak = paper.weakest
                if (weak != null && spot) {
                    Spacer(Modifier.matchParentSize().drawBehind {
                        val center = Offset(size.width * weak.x, size.height * weak.y)
                        drawCircle(Color.Black, 11.dp.toPx(), center, style = Stroke(3.dp.toPx()))
                        drawCircle(Color.White, 11.dp.toPx(), center, style = Stroke(1.5.dp.toPx()))
                    })
                }
            }
            if (full) OutlinedButton(
                onClick = onExpand,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).background(LocalFinishes.current.paper, MaterialTheme.shapes.small),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text("Aa", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun BuiltinRow(editor: ReadingEditor, active: String?, dark: Boolean, onChoose: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        for ((id, preset) in ReadingSettings.builtins) {
            val paper = remember(preset) { plainReadingPaper(preset) }
            val selected = active == id
            val stroke by animateColorAsState(
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                tween(160), label = "Paper outline",
            )
            val thickness by animateDpAsState(if (selected) 2.dp else .7.dp, tween(160), label = "Paper selection")
            val shape = MaterialTheme.shapes.small
            Row(
                Modifier.weight(1f).heightIn(min = 43.dp)
                    .border(thickness, stroke, shape).padding(2.dp)
                    .clip(shape).background(paper.bg)
                    .selectable(selected, role = Role.RadioButton) { editor.choose(id, dark); onChoose() }
                    .testTag("reading_" + id)
                    .padding(horizontal = 5.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Crossfade(selected, Modifier.width(23.dp), animationSpec = tween(145), label = "Selected paper") { checked ->
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(if (checked) "✓" else "Aa", color = paper.ink, fontFamily = FontFamily.Serif, fontSize = 15.sp,
                            maxLines = 1, softWrap = false)
                    }
                }
                Text(editor.name(id), color = paper.ink, fontSize = 12.sp, lineHeight = 15.sp,
                    fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun ReadingHint(message: String) {
    Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ReadingSlider(
    @StringRes label: Int,
    value: Float,
    range: ClosedFloatingPointRange<Float> = 0f..100f,
    unit: String = "%",
    enabled: Boolean = true,
    onFinish: (() -> Unit)? = null,
    onChange: (Float) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(label), modifier = Modifier.widthIn(max = 94.dp),
            style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Slider(value, onChange, Modifier.weight(1f).heightIn(min = 35.dp), enabled = enabled, valueRange = range,
            onValueChangeFinished = onFinish)
        Text(value.roundToInt().toString() + unit, modifier = Modifier.widthIn(min = 38.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun ReadingReport(value: ReadingPreset, paper: ReadingPaper, spot: Boolean, onSpot: () -> Unit) {
    if (paper.rendering) {
        ReadingHint(stringResource(R.string.reading_loading))
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.reading_contrast, (floor(paper.minContrast * 100) / 100).toString()),
            modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
        )
        if (paper.weakest != null) {
            TextButton(onClick = onSpot) {
                Text(stringResource(if (spot) R.string.reading_hide_marker else R.string.reading_weakest))
            }
        }
    }
    if (paper.missingImage) ReadingHint(stringResource(R.string.reading_missing))
    if (!paper.guard && paper.minContrast < 4.5) ReadingHint(stringResource(R.string.reading_low_contrast))
    val pic = value.composition
    val actual = mutableListOf<String>()
    if (!LocalAmoledStrong.current) {
        if (pic?.visible == true && !paper.missingImage && paper.opacity < pic.opacity) {
            actual += stringResource(R.string.reading_opacity) + " " + floor(paper.opacity * 10) / 10 + "%"
        }
        if (value.style.paper && paper.strength < value.style.strength) {
            actual += stringResource(R.string.reading_strength) + " " + floor(paper.strength).toInt() + "%"
        }
    }
    if (paper.ink.readingHex() != value.style.ink) {
        actual += stringResource(R.string.reading_ink) + " " + paper.ink.readingHex()
    }
    if (actual.isNotEmpty()) ReadingHint(stringResource(R.string.reading_shown, actual.joinToString(" · ")))
}

@Composable
private fun PaperOptions(
    value: ReadingPreset,
    id: String?,
    change: ((ReadingPreset) -> ReadingPreset) -> Unit,
) {
    val style = value.style
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(style.bg, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyMedium)
        Text(style.ink, color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
    }
    FormSwitch(stringResource(R.string.reading_texture), style.paper) { checked ->
        change { it.copy(style = it.style.copy(paper = checked)) }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((grain, label) in listOf("book" to R.string.reading_book, "cotton" to R.string.reading_cotton)) {
            val selected = style.paper && style.grain == grain
            val sheet = remember(grain) {
                ReadingPreset(ReadingSettings.builtins.getValue("rice").style.copy(paper = true, grain = grain, strength = 100))
            }
            val size = IntSize(80, 46)
            val texture = rememberReadingPaper(sheet, size, false)
            Row(
                Modifier.weight(1f).clip(MaterialTheme.shapes.small)
                    .border(if (selected) 1.5.dp else .7.dp,
                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                    .selectable(selected, role = Role.RadioButton) {
                        change { it.copy(style = it.style.copy(paper = true, grain = grain)) }
                    }.padding(4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier.size(48.dp, 34.dp).clip(MaterialTheme.shapes.small).background(Color(0xFFEBE4D4)),
                    contentAlignment = Alignment.Center,
                ) {
                    texture?.bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop) }
                    if (selected) Text("✓", color = Color(0xFF4D493F), fontWeight = FontWeight.Bold)
                }
                Text(stringResource(label), maxLines = 2, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    if (style.paper) {
        ReadingSlider(R.string.reading_strength, style.strength.toFloat()) { strength ->
            change { it.copy(style = it.style.copy(strength = strength.roundToInt())) }
        }
    }
    if (id == null) ReadingHint(stringResource(R.string.reading_overview_hint))
}

@Composable
private fun EditingOptions(editor: ReadingEditor, id: String, dark: Boolean, value: ReadingPreset) {
    val original = editor.origin(id)
    val update = editor.updating(id)
    if (original != null && original in editor.saved.presets) {
        val references = editor.references(original)
        FormSwitch(
            if (references.size > 1) stringResource(R.string.reading_sync, references.joinToString("、"))
            else stringResource(R.string.reading_update, editor.name(original)), update,
            enabled = editor.canSync(id),
        ) { editor.sync(id, it) }
    }
    OutlinedTextField(
        value = value.style.name,
        onValueChange = { text -> editor.edit(dark, value) { it.copy(style = it.style.copy(name = text.take(32))) } },
        label = { Text(stringResource(R.string.reading_name)) },
        isError = value.style.name.isBlank(),
        modifier = Modifier.fillMaxWidth().testTag("reading_name"),
        singleLine = true,
    )
}


@Composable
private fun PictureOptions(
    preset: ReadingPreset,
    editor: ReadingEditor,
    paper: ReadingPaper,
    dark: Boolean,
    composing: Boolean,
    strong: Boolean,
    onCompose: (Boolean) -> Unit,
    change: ((ReadingPreset) -> ReadingPreset) -> Unit,
) {
    val image = preset.composition
    val slot by rememberUpdatedState(dark to editor.resolved.id(dark))
    var requested by remember { mutableStateOf<Pair<Boolean, String?>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val target = requested
        requested = null
        if (uri != null) {
            onCompose(false)
            editor.perform(R.string.reading_image_error) {
                if (slot != target) return@perform
                val asset = editor.files.pick(uri)
                if (slot != target) return@perform
                change { item ->
                    item.copy(composition = (item.composition ?: ReadingPicture()).copy(asset = asset, visible = true))
                }
            }
        }
    }
    fun pick() {
        requested = slot
        picker.launch("image/*")
    }
    if (image?.asset == null) {
        OutlinedButton(onClick = ::pick, modifier = Modifier.fillMaxWidth().testTag("reading_pick")) {
            Text(stringResource(R.string.reading_pick))
        }
        ReadingHint(stringResource(if (image == null) R.string.reading_image_hint else R.string.reading_missing))
        return
    }
    fun update(adjust: (ReadingPicture) -> ReadingPicture) {
        change { it.copy(composition = it.composition?.let(adjust)) }
    }
    FormSwitch(stringResource(R.string.reading_visible), image.visible) { visible ->
        onCompose(false)
        update { it.copy(visible = visible) }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = ::pick, modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.reading_change))
        }
        OutlinedButton(onClick = { onCompose(false); change { it.copy(composition = null) } }, modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.assistant_page_remove))
        }
    }
    if (!image.visible) return
    val fits = mapOf("cover" to R.string.reading_cover, "contain" to R.string.reading_contain, "tile" to R.string.reading_tile)
    ConnectedChoiceButtons(fits.keys.toList(), image.fit, { fit ->
        update { it.copy(fit = fit, x = .5f, y = .5f, scale = 1f) }
    }, minHeight = 36.dp) { fit, selected -> ConnectedChoiceLabel(stringResource(fits.getValue(fit)), selected) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = { onCompose(!composing) }, enabled = !strong && !paper.missingImage && !editor.usesAssistant,
            modifier = Modifier.weight(1f).testTag("reading_position")) {
            Text(stringResource(if (composing) R.string.book_done else R.string.reading_position))
        }
        TextButton(onClick = { update { it.copy(scale = 1f, x = .5f, y = .5f) } }) { Text(stringResource(R.string.reading_center)) }
    }
    if (composing) {
        val min = if (image.fit == "cover") 100f else 40f
        val max = if (image.fit == "contain") 100f else 300f
        ReadingSlider(R.string.reading_scale, image.scale * 100, min..max) { v -> update { it.copy(scale = v / 100) } }
        ReadingSlider(R.string.reading_focus_x, image.x * 100) { v -> update { it.copy(x = v / 100) } }
        ReadingSlider(R.string.reading_focus_y, image.y * 100) { v -> update { it.copy(y = v / 100) } }
    } else {
        ReadingSlider(R.string.reading_lightness, image.lightness.toFloat(), -100f..100f) { v ->
            update { it.copy(lightness = v.roundToInt()) }
        }
        ReadingSlider(R.string.reading_opacity, image.opacity.toFloat()) { v -> update { it.copy(opacity = v.roundToInt()) } }
        ReadingSlider(R.string.reading_blur, image.blur.toFloat(), 0f..20f, unit = "") { v ->
            update { it.copy(blur = v.roundToInt()) }
        }
    }
}

@Composable
private fun ReadingScopeOptions(editor: ReadingEditor, dark: Boolean, editDark: Boolean, onSlot: (Boolean) -> Unit) {
    val choice = editor.choice
    val current = editor.resolved
    val modes = buildList {
        if (editor.scene != null) add(R.string.reading_follow)
        add(R.string.reading_original)
        add(R.string.reading_fixed)
        add(R.string.reading_auto)
    }
    val selected = when (choice) {
        ReadingChoice.Original -> R.string.reading_original
        ReadingChoice.Inherit -> R.string.reading_follow
        is ReadingChoice.Fixed -> R.string.reading_fixed
        is ReadingChoice.Auto -> R.string.reading_auto
    }
    ConnectedChoiceButtons(modes, selected, { mode ->
        val id = current.id(editDark)
        editor.bind(when (mode) {
            R.string.reading_original -> ReadingChoice.Original
            R.string.reading_follow -> ReadingChoice.Inherit
            R.string.reading_fixed -> ReadingChoice.Fixed(id ?: if (dark) "warm" else "rice")
            else -> when (current) {
                is ReadingChoice.Auto -> current
                is ReadingChoice.Fixed -> ReadingChoice.Auto().select(current.id, dark)
                else -> ReadingChoice.Auto()
            }
        })
        onSlot(dark)
    }, minHeight = 38.dp) { item, active -> ConnectedChoiceLabel(stringResource(item), active) }
    if (choice is ReadingChoice.Auto) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.reading_edit_side), style = MaterialTheme.typography.bodyMedium)
            ConnectedChoiceButtons(listOf(false, true), editDark, onSlot, Modifier.weight(1f), minHeight = 35.dp) { item, active ->
                ConnectedChoiceLabel(stringResource(if (item) R.string.setting_page_color_mode_dark else R.string.setting_page_color_mode_light), active)
            }
        }
        ReadingHint(stringResource(R.string.reading_auto_hint))
    }
    val slots = when (choice) {
        is ReadingChoice.Auto -> listOf(false to choice.light, true to choice.dark)
        is ReadingChoice.Fixed -> listOf(dark to choice.id)
        ReadingChoice.Original, ReadingChoice.Inherit -> emptyList()
    }
    for ((side, id) in slots) {
        key(side) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(when {
                    choice is ReadingChoice.Fixed -> R.string.reading_fixed
                    side -> R.string.setting_page_color_mode_dark
                    else -> R.string.setting_page_color_mode_light
                }), style = MaterialTheme.typography.bodyMedium)
                Select((editor.ids + id).toList(), id, onOptionSelected = {
                    editor.choose(it, side)
                    onSlot(side)
                }, modifier = Modifier.weight(1f), optionToString = { editor.name(it) })
            }
        }
    }
    HorizontalDivider()
    Text(stringResource(if (editor.scene == null) R.string.reading_use_default else R.string.reading_also),
        style = MaterialTheme.typography.titleSmall)
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        for (scene in ReadingScene.entries) {
            if (scene == editor.scene) continue
            val enabled = !(editor.scene == null && editor.saved.choice(scene) == ReadingChoice.Inherit)
            val checked = scene in editor.targets || !enabled
            Row(
                Modifier.heightIn(min = 37.dp).toggleable(checked, enabled, Role.Checkbox) {
                    editor.targets = if (it) editor.targets + scene else editor.targets - scene
                }.padding(horizontal = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked, null, enabled = enabled)
                Text(stringResource(scene.title), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    if (editor.scene == null) ReadingHint(stringResource(R.string.reading_overview_hint))
}

@Composable
private fun ReadingLibrary(
    editor: ReadingEditor,
    value: ReadingPreset,
    paper: ReadingPaper,
    id: String?,
    dark: Boolean,
    onChoose: () -> Unit,
) {
    var deleting by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var sharing by remember { mutableStateOf(false) }
    var copyName by remember(id) { mutableStateOf("") }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) editor.perform(R.string.reading_file_error) {
            val preset = editor.files.importPreset(uri)
            val imported = editor.add(preset)
            if (imported != null) editor.feedback = R.string.reading_saved
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.reading_custom), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        TextButton(onClick = { importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }) {
            Text(stringResource(R.string.setting_theme_page_import_theme))
        }
    }
    if (editor.saved.presets.isEmpty()) ReadingHint(stringResource(R.string.reading_empty))
    for ((key, item) in editor.saved.presets) {
        val ink = remember(item) { plainReadingPaper(item) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.weight(1f).selectable(id == key, role = Role.RadioButton) {
                    editor.choose(key, dark)
                    onChoose()
                }.heightIn(min = 42.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Aa", color = ink.ink, modifier = Modifier.background(ink.bg, MaterialTheme.shapes.small)
                    .padding(horizontal = 8.dp, vertical = 6.dp))
                Text(item.style.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { renaming = key }) {
                AppIcon(HugeIcons.Pen01, stringResource(R.string.board_rename))
            }
            TextButton(onClick = { deleting = key }) { Text(stringResource(R.string.delete)) }
        }
    }
    HorizontalDivider()
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = copyName, onValueChange = { copyName = it.take(32) }, modifier = Modifier.weight(1f),
            placeholder = { Text(stringResource(R.string.reading_name)) }, singleLine = true,
        )
        OutlinedButton(onClick = {
            val title = copyName.trim().ifBlank { value.style.name }
            editor.perform(R.string.settings_write_unavailable) {
                val newId = editor.add(value.copy(style = value.style.copy(name = title)))
                if (newId != null) {
                    editor.choose(newId, dark)
                    editor.feedback = R.string.reading_saved
                    copyName = ""
                }
            }
        }, enabled = copyName.isNotBlank() || value.style.name.isNotBlank()) { Text(stringResource(R.string.reading_save_as)) }
    }
    OutlinedButton(onClick = { sharing = true }, enabled = id != null && !paper.rendering && value.style.name.isNotBlank(),
        modifier = Modifier.fillMaxWidth().testTag("reading_share")) {
        Text(stringResource(R.string.export_share))
    }
    if (sharing) {
        ReadingExport(editor, value, paper) { sharing = false }
    }
    renaming?.let { target ->
        var title by remember(target) { mutableStateOf(editor.name(target)) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.board_rename)) },
            text = {
                OutlinedTextField(title, { title = it.take(32) }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.reading_name)) }, singleLine = true)
            },
            confirmButton = {
                Button(enabled = title.isNotBlank(), onClick = {
                    renaming = null
                    editor.perform(R.string.settings_write_unavailable) { editor.rename(target, title) }
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deleting?.let { target ->
        val refs = editor.references(target)
        var replacement by remember(target) { mutableStateOf("warm") }
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.reading_delete, editor.name(target))) },
            text = {
                if (refs.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.reading_affected, refs.joinToString("、")))
                    Text(stringResource(R.string.reading_replace))
                    Select((editor.ids - target).toList(), replacement, { replacement = it }, optionToString = { editor.name(it) })
                }
            },
            confirmButton = {
                Button(onClick = {
                    deleting = null
                    editor.perform(R.string.settings_write_unavailable) { editor.delete(target, replacement) }
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private data class PendingExport(val preset: ReadingPreset, val paper: ReadingPaper, val image: ReadingShareImage?)

@Composable
private fun ReadingExport(editor: ReadingEditor, value: ReadingPreset, paper: ReadingPaper, close: () -> Unit) {
    var include by remember { mutableStateOf(true) }
    var thumbnail by remember(paper) { mutableStateOf<ReadingShareImage?>(null) }
    var preparing by remember(paper) { mutableStateOf(paper.canShareImage) }
    var request by remember { mutableStateOf<PendingExport?>(null) }
    val latestPaper by rememberUpdatedState(paper)
    val latestValue by rememberUpdatedState(value)
    LaunchedEffect(paper) {
        if (paper.canShareImage) {
            try {
                thumbnail = editor.files.shareImage(paper)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                editor.feedback = R.string.reading_file_error
            } finally {
                preparing = false
            }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val selected = request
        request = null
        if (uri != null && selected != null) {
            if (selected.paper !== latestPaper || selected.preset != latestValue || editor.usesAssistant && selected.image != null) {
                editor.feedback = R.string.reading_share_changed
                close()
            } else {
                editor.perform(R.string.reading_file_error) {
                    editor.files.exportPreset(uri, selected.preset, selected.paper, selected.image)
                    editor.feedback = R.string.reading_exported
                }
                close()
            }
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.export_share)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(value.style.name, style = MaterialTheme.typography.titleSmall)
                val image = thumbnail
                when {
                    preparing || paper.rendering -> CircularProgressIndicator(Modifier.size(22.dp))
                    image != null -> {
                        Image(image.thumbnail, null, modifier = Modifier.fillMaxWidth().heightIn(max = 145.dp))
                        FormSwitch(stringResource(R.string.reading_include), include) { include = it }
                        ReadingHint(stringResource(if (include) R.string.reading_share_hint else R.string.reading_no_picture))
                    }
                    else -> ReadingHint(stringResource(R.string.reading_no_picture))
                }
            }
        },
        confirmButton = {
            Button(enabled = !preparing && !paper.rendering && request == null, onClick = {
                request = PendingExport(value, paper, thumbnail.takeIf { include })
                val name = value.style.name.trim().map { if (it in "/\\:*?\"<>|") '_' else it }.joinToString("")
                export.launch(name + ".reading.json")
            }) { Text(stringResource(R.string.export_to_file)) }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
}

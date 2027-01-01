package me.rerere.rikkihub.ui.theme

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.model.Assistant

private data class RenderedPaper(val preset: ReadingPreset, val viewport: IntSize, val paper: ReadingPaper)
private val notifiedMissingPictures = mutableSetOf<String>()

internal typealias ReadingColors = ReadingPaper
internal val LocalReadingColors = compositionLocalOf<ReadingColors?> { null }

internal val Assistant.hasReadingBackdrop: Boolean
    get() = useGradientBackground || background != null

@Composable
internal fun readingPreset(scene: ReadingScene, assistant: Assistant? = null): ReadingPreset? {
    val reading = LocalAppearance.current.reading
    if (scene == ReadingScene.CHAT && assistant != null && assistant.hasReadingBackdrop &&
        assistant.id.toString() !in reading.assistantOverrides
    ) return null
    return reading.preset(reading.resolve(reading.choice(scene)).id(LocalDarkMode.current))
}

@Composable
internal fun rememberReadingPaper(
    preset: ReadingPreset?,
    viewport: IntSize,
    strongBlack: Boolean,
    framing: Boolean = false,
    allowTiled: Boolean = false,
): ReadingPaper? {
    val app = LocalContext.current.applicationContext
    val density = LocalDensity.current.density
    val style = preset?.style
    val background = preset?.composition
    val showPicture = background?.visible == true && background.asset != null && background.opacity > 0
    val layered = !strongBlack && style != null &&
        ((style.paper && style.strength > 0) || showPicture)
    val plain = remember(preset, strongBlack) { preset?.let { plainReadingPaper(it, strongBlack) } }
    var rendered by remember(background?.asset, showPicture, strongBlack, density, layered, framing, allowTiled) {
        mutableStateOf<RenderedPaper?>(null)
    }
    if (layered && viewport.width > 0 && viewport.height > 0) {
        LaunchedEffect(preset, viewport, density, framing, allowTiled) {
            val paper = withContext(Dispatchers.Default) {
                if (framing) frameReadingPicture(app, preset, viewport)
                else renderReadingPaper(app, preset, viewport, density, strongBlack, allowTiled)
            }
            rendered = RenderedPaper(preset, viewport, paper)
        }
    }
    val frame = rendered
    return when {
        !layered -> plain
        frame != null && frame.preset == preset && frame.viewport == viewport -> frame.paper
        else -> (frame?.paper ?: plain)?.copy(rendering = true, sharePreset = null)
    }
}

internal fun shouldSkipReadingPaperBgFill(
    paper: ReadingPaper,
    canvasSize: Size,
    viewport: IntSize,
): Boolean {
    if (paper.bitmap == null || !paper.opaqueBitmap) return false
    if (paper.tiled) return true
    return viewport.width >= canvasSize.width && viewport.height >= canvasSize.height
}

internal fun DrawScope.drawReadingPaper(
    paper: ReadingPaper,
    viewport: IntSize,
    tiledBrush: ShaderBrush? = null,
    dstOffset: IntOffset = IntOffset.Zero,
) {
    val bitmap = paper.bitmap
    if (bitmap == null) {
        drawRect(paper.bg)
        return
    }
    if (paper.tiled) {
        if (!paper.opaqueBitmap) drawRect(paper.bg)
        val brush = tiledBrush ?: ShaderBrush(ImageShader(bitmap, TileMode.Repeated, TileMode.Repeated))
        drawRect(brush = brush)
        return
    }
    val skipBg = dstOffset == IntOffset.Zero && shouldSkipReadingPaperBgFill(paper, size, viewport)
    if (!skipBg) drawRect(paper.bg)
    clipRect {
        drawImage(bitmap, dstOffset = dstOffset, dstSize = viewport, filterQuality = FilterQuality.None)
    }
}

internal fun Modifier.readingPaper(paper: ReadingPaper?, viewport: IntSize): Modifier {
    if (paper == null) return this
    return drawWithCache {
        val bitmap = paper.bitmap
        val tiledBrush = if (bitmap != null && paper.tiled) {
            ShaderBrush(ImageShader(bitmap, TileMode.Repeated, TileMode.Repeated))
        } else {
            null
        }
        onDrawBehind {
            drawReadingPaper(paper = paper, viewport = viewport, tiledBrush = tiledBrush)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReadingSurface(
    scene: ReadingScene,
    modifier: Modifier = Modifier,
    assistant: Assistant? = null,
    provideTheme: Boolean = true,
    backgroundModifier: Modifier = Modifier,
    onViewport: ((IntSize) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val preset = readingPreset(scene, assistant)
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val ime = (preset != null || onViewport != null) && WindowInsets.isImeVisible
    val paper = rememberReadingPaper(preset, viewport, LocalAmoledStrong.current, allowTiled = true)
    val picture = preset?.composition?.asset
    if (picture != null && paper?.missingImage == true && !paper.rendering) {
        val context = LocalContext.current
        LaunchedEffect(picture) {
            if (notifiedMissingPictures.add(picture)) {
                Toast.makeText(context, R.string.reading_missing, Toast.LENGTH_SHORT).show()
            }
        }
    }
    if (onViewport != null) SideEffect { onViewport(viewport) }
    Box(modifier, propagateMinConstraints = true) {
        if (paper != null || onViewport != null) {
            Box(Modifier.matchParentSize().then(backgroundModifier).onSizeChanged { size ->
                // The keyboard masks the bottom of the existing page. Keep its focal point while typing.
                if (!ime || viewport.width != size.width || viewport.height < size.height) viewport = size
            }.readingPaper(paper, viewport))
        }
        CompositionLocalProvider(LocalReadingColors provides paper) {
            ReadingTheme(if (provideTheme) paper else null, content)
        }
    }
}

// Native selection can change the highlight but cannot replace the selected text's foreground.
private fun ReadingColors.readableBackground(requested: Color): Color {
    if (!guard) return requested
    val foreground = listOf(ink, quote, link).map { it.readingLuminance() }
    fun passes(color: Color): Boolean {
        val y = color.readingLuminance()
        return foreground.all { (it >= y) == dark && readingContrast(it, y) >= 4.5 }
    }
    if (passes(requested)) return requested
    var low = 0f
    var high = 1f
    repeat(10) {
        val weight = (low + high) / 2
        if (passes(lerp(bg, requested, weight))) low = weight else high = weight
    }
    return lerp(bg, requested, low)
}

private fun ReadingColors.nativeHighlight(): Color {
    val closest = readableBackground(select)
    if (!guard) return closest
    fun edge(value: Color): Double {
        val y = value.readingLuminance()
        return when {
            y <= minLuminance -> readingContrast(y, minLuminance)
            y >= maxLuminance -> readingContrast(y, maxLuminance)
            else -> 1.0
        }
    }
    if (edge(closest) >= 3) return closest
    // A native selection keeps the original glyph colors. Prefer the other side of the
    // paper's luminance range if the requested highlight would disappear into the paper.
    val opposite = if (dark) Color.Black else Color.White
    return if (edge(opposite) > edge(closest)) opposite else closest
}

@Composable
internal fun ReadingTheme(colors: ReadingColors?, content: @Composable () -> Unit) {
    val outer = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    val scheme = remember(outer, dark, colors) {
        if (colors == null) return@remember outer
        val palette = when {
            colors.dark == dark -> outer
            colors.dark -> darkColorScheme()
            else -> lightColorScheme()
        }
        val bg = colors.bg
        val ink = colors.ink
        val secondary = colors.readableBackground(lerp(bg, ink, .12f))
        palette.copy(
            background = bg, onBackground = ink,
            surface = bg, onSurface = ink,
            surfaceContainerLowest = bg,
            surfaceContainerLow = lerp(bg, secondary, .28f),
            surfaceContainer = lerp(bg, secondary, .5f),
            surfaceContainerHigh = lerp(bg, secondary, .8f),
            surfaceContainerHighest = secondary,
            surfaceVariant = lerp(bg, secondary, .7f),
            secondaryContainer = secondary, onSecondaryContainer = ink,
            onSurfaceVariant = if (colors.guard) lerp(bg, ink, .85f).adjustInk(
                if (colors.dark) maxOf(secondary.readingLuminance(), colors.maxLuminance)
                else minOf(secondary.readingLuminance(), colors.minLuminance),
                colors.dark, 4.5,
            ) else lerp(bg, ink, .85f),
            outlineVariant = lerp(bg, ink, .32f),
            primary = colors.link, onPrimary = bg,
            tertiary = colors.quote, onTertiary = bg,
            tertiaryContainer = colors.select, onTertiaryContainer = colors.selectedInk,
        )
    }
    val ink = colors?.ink ?: LocalContentColor.current
    val outerText = LocalTextStyle.current
    val reading = colors ?: LocalReadingColors.current
    val selection = if (colors == null) LocalTextSelectionColors.current else remember(colors) {
        TextSelectionColors(colors.caret, colors.nativeHighlight())
    }
    // Keep the editor at the same composition position across all theme changes.
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(
            LocalContentColor provides ink,
            LocalTextStyle provides outerText,
            LocalReadingColors provides reading,
            LocalTextSelectionColors provides selection,
            content = content,
        )
    }
}

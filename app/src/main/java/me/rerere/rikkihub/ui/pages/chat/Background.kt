package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import me.rerere.rikkihub.data.model.Assistant
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import me.rerere.rikkihub.ui.theme.ReadingColors
import me.rerere.rikkihub.ui.theme.readingContrast
import me.rerere.rikkihub.ui.theme.readingLuminance

// Bound each encoded sRGB channel before the next overlay, including 8-bit rounding.
internal fun Color.compositeBound(background: Color, upper: Boolean): Color {
    val src = toArgb()
    val dst = background.toArgb()
    val alpha = src ushr 24
    fun channel(shift: Int): Int {
        val a = (src ushr shift) and 255
        val b = (dst ushr shift) and 255
        return (a * alpha + b * (255 - alpha) + if (upper) 254 else 0) / 255
    }
    return Color(channel(16), channel(8), channel(0))
}

internal fun ReadingColors.canReadOn(background: Color): Boolean {
    val y = background.readingLuminance()
    val weakest = if (dark) minOf(ink.readingLuminance(), quote.readingLuminance(), link.readingLuminance())
        else maxOf(ink.readingLuminance(), quote.readingLuminance(), link.readingLuminance())
    return (weakest > y) == dark && readingContrast(weakest, y) >= 4.5
}

@Composable
fun AssistantBackground(assistant: Assistant, modifier: Modifier) {
    if (assistant.useGradientBackground) {
        MeshGradientBackground(modifier = modifier)
        return
    }
    if (assistant.background != null) {
        val backgroundColor = MaterialTheme.colorScheme.background
        val backgroundOpacity = assistant.backgroundOpacity.coerceIn(0f, 1f)
        Box(modifier = modifier) {
            AsyncImage(
                model = assistant.background,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(backgroundOpacity)
            )

            // 全屏渐变遮罩
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                backgroundColor.copy(alpha = 0.2f),
                                backgroundColor.copy(alpha = 0.5f)
                            )
                        )
                    )
            )
        }
    }
}

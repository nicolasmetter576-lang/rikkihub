package me.rerere.rikkihub.ui.components.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import me.rerere.rikkihub.ui.theme.LocalFinishes

@Composable
private fun loadingPhase() = rememberInfiniteTransition(label = "loading").animateFloat(
    initialValue = 0f,
    targetValue = 1f,
    animationSpec = infiniteRepeatable(tween(1050, easing = LinearEasing)),
    label = "phase",
)

@Composable
internal fun LoadingRing(modifier: Modifier = Modifier) {
    val phase by loadingPhase()
    val face = LocalFinishes.current
    val ink = LocalContentColor.current.copy(alpha = 1f)
    val arc = face.key(ink)
    Canvas(modifier.progressSemantics().size(32.dp)) {
        val stroke = (size.minDimension * .105f).coerceIn(1.7.dp.toPx(), 3.dp.toPx())
        val radius = (size.minDimension - stroke) * .5f - 1.dp.toPx()
        val style = Stroke(stroke, cap = StrokeCap.Round)
        if (face.control != null) {
            drawCircle(face.light, radius, center + Offset(0f, .8.dp.toPx()), style = style)
            drawCircle(face.rim, radius, style = style)
        }
        drawCircle(ink.copy(alpha = .15f), radius, style = style)
        drawArc(
            arc, phase * 360f - 90f, 104f, false,
            topLeft = center - Offset(radius, radius),
            size = Size(radius * 2, radius * 2),
            style = style,
        )
    }
}

@Composable
internal fun LoadingTrack(modifier: Modifier = Modifier) {
    val phase by loadingPhase()
    val face = LocalFinishes.current
    val accent = MaterialTheme.colorScheme.primary
    val indicator = face.key(accent)
    Canvas(modifier.progressSemantics().width(180.dp).height(4.dp)) {
        val corner = CornerRadius(1.5.dp.toPx())
        drawRoundRect(accent.copy(alpha = .18f), cornerRadius = corner)
        if (face.control != null) {
            drawLine(face.rim, Offset.Zero, Offset(size.width, 0f), 1.dp.toPx())
            drawLine(face.light, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
        }
        val lane = size.width * .34f
        val progress = if (layoutDirection == LayoutDirection.Rtl) 1f - phase else phase
        val start = progress * size.width
        clipRect {
            drawRoundRect(indicator, Offset(start, 0f), Size(lane, size.height), corner)
            if (start + lane > size.width) {
                drawRoundRect(indicator, Offset(start - size.width, 0f), Size(lane, size.height), corner)
            }
        }
    }
}

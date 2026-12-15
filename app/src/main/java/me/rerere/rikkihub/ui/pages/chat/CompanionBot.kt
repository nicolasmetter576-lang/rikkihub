package me.rerere.rikkihub.ui.pages.chat

import me.rerere.rikkihub.ui.components.ai.ComposerHeaderIconSize
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.components.ui.selectionEdge
import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.material3.LocalContentColor
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Alignment
import me.rerere.rikkihub.ui.theme.LocalIconPack
import me.rerere.rikkihub.ui.theme.LocalAppearance
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.GlyphIcon
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseInOutSine
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.size
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Bot
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private const val MotionMillis = 3280

// Keep the timing above the two input bars so switching views doesn't restart a gesture.
@Composable
internal fun rememberCompanionBotClock(conversationId: Uuid, running: Boolean): State<Float> {
    val clock = remember(conversationId) { Animatable(0f) }
    LaunchedEffect(clock, running) {
        if (!running) return@LaunchedEffect
        while (isActive) {
            clock.snapTo(0f)
            clock.animateTo(MotionMillis.toFloat(), tween(MotionMillis, easing = LinearEasing))
            delay(900)
        }
    }
    return clock.asState()
}

@Composable
internal fun CompanionBotIcon(
    active: Boolean,
    running: Boolean,
    elapsedMillis: State<Float>,
    contentDescription: String,
) {
    val expression = animateFloatAsState(if (running) 1f else 0f, tween(180), label = "botExpression")
    val face = LocalFinishes.current
    val shape = MaterialTheme.shapes.small
    val plate = if (active) {
        Modifier.keySurface(face.action, shape, pressed = true).selectionEdge(active, shape)
    } else Modifier
    val tint = when {
        active -> face.actionInk
        running -> MaterialTheme.colorScheme.primary
        else -> LocalContentColor.current
    }
    val sparkle = if (active) face.actionInk else MaterialTheme.colorScheme.tertiary
    val replaced = Glyphs.Companion.id in LocalAppearance.current.replacements
    Box(Modifier.size(32.dp, 30.dp).then(plate), contentAlignment = Alignment.Center) {
        if (running && LocalIconPack.current.id == "line" && !replaced) {
            AnimatedBotFace(expression, elapsedMillis, contentDescription, tint, sparkle)
        } else {
            GlyphIcon(
                Glyphs.Companion, contentDescription, size = ComposerHeaderIconSize, tint = tint,
                modifier = Modifier.drawWithCache {
                    onDrawWithContent {
                        drawContent()
                        if (running) {
                            drawArc(sparkle, elapsedMillis.value * .2f, 110f, false, style = Stroke(1.5.dp.toPx()))
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun AnimatedBotFace(
    expression: State<Float>,
    elapsedMillis: State<Float>,
    contentDescription: String,
    tint: Color,
    sparkle: Color,
) {
    Icon(
        imageVector = HugeIcons.Bot,
        contentDescription = contentDescription,
        tint = tint,
        modifier = Modifier.size(20.dp).drawWithCache {
            // Keep the original 24-unit shell and ears, replacing only the face and antenna.
            val unit = size.width / 24f
            val features = Path().apply {
                addRect(Rect(6f * unit, 9f * unit, 18f * unit, 19f * unit))
                addRect(Rect(6f * unit, 0f, 15f * unit, 6.25f * unit))
            }
            // Rasterize the tiny moving strokes with the same antialiasing as the vector icon.
            val face = ImageBitmap(size.width.roundToInt(), size.height.roundToInt())
            val canvas = Canvas(face)
            val renderer = CanvasDrawScope()
            val lines = Path()
            val stroke = Stroke(width = 1.5f, cap = StrokeCap.Round)
            val star = Path().apply {
                moveTo(0f, -1f)
                quadraticTo(0.16f, -0.16f, 0.85f, 0f)
                quadraticTo(0.16f, 0.16f, 0f, 1f)
                quadraticTo(-0.16f, 0.16f, -0.85f, 0f)
                quadraticTo(-0.16f, -0.16f, 0f, -1f)
            }
            onDrawWithContent {
                val strength = expression.value
                val time = elapsedMillis.value
                if (strength == 0f || time == 0f || time >= MotionMillis) {
                    drawContent()
                    return@onDrawWithContent
                }

                fun beat(start: Int, peak: Int, release: Int, end: Int): Float {
                    val progress = when {
                        time < start || time >= end -> return 0f
                        time < peak -> (time - start) / (peak - start)
                        time < release -> 1f
                        else -> (end - time) / (end - release)
                    }
                    return strength * EaseInOutSine.transform(progress)
                }

                // Eyes lead the head. A blink, a little dip, then a spring up with a smile.
                val gaze = beat(780, 1030, 1440, 1710) - beat(0, 180, 690, 920)
                val tilt = 9f * beat(970, 1330, 1460, 1860) - 11f * beat(150, 490, 740, 1060)
                val blink = beat(710, 795, 830, 930) + beat(1880, 1990, 2060, 2160)
                val dip = beat(1750, 2010, 2040, 2220)
                val hop = beat(2050, 2310, 2320, 2600)
                val bounce = beat(2600, 2720, 2730, 2910)
                val smile = beat(2140, 2330, 2860, MotionMillis)
                val spring = beat(2090, 2350, 2370, 2670) - 0.35f * beat(2670, 2790, 2800, 3000)
                val glint = beat(2260, 2460, 2520, 3010)
                val squash = 0.1f * dip - 0.055f * hop + 0.04f * bounce
                renderer.draw(this, layoutDirection, canvas, size) {
                    drawRect(Color.Transparent, blendMode = BlendMode.Clear)
                    scale(unit, unit, Offset.Zero) {
                        lines.rewind()
                        lines.moveTo(12f, 7f)
                        lines.cubicTo(12f, 3.6f, 11.4f, 3f, 8f + 2.6f * spring, 3f - 1.55f * spring + dip)

                        val eyeY = 12f - 0.55f * abs(gaze) + dip
                        val closed = blink + smile
                        val halfWidth = 1.25f * closed * closed
                        val halfHeight = (1f - closed) * (1f - closed)
                        for (side in -1..1 step 2) {
                            val x = 12f + side * 3f + 1.65f * gaze
                            lines.moveTo(x - halfWidth, eyeY - halfHeight + smile)
                            lines.quadraticTo(x, eyeY - 2.4f * smile, x + halfWidth, eyeY + halfHeight + smile)
                        }
                        val mouthX = 12f + 0.7f * gaze
                        lines.moveTo(mouthX - 2f, 17f - smile)
                        lines.quadraticTo(mouthX, 17f + 2.6f * smile, mouthX + 2f, 17f - smile)
                        drawPath(lines, tint, style = stroke)
                    }
                    if (glint > 0f) {
                        withTransform({
                            translate(20f * unit, (4.5f - glint) * unit)
                            rotate(24f * (1f - glint), Offset.Zero)
                            scale(3.4f * glint * unit, 3.4f * glint * unit, Offset.Zero)
                        }) {
                            drawPath(star, sparkle)
                        }
                    }
                }
                withTransform({
                    translate(0f, (1.1f * dip - 1.65f * hop + 0.45f * bounce) * unit)
                    rotate(tilt, Offset(12f, 19f) * unit)
                    scale(1f + squash * 0.6f, 1f - squash, Offset(12f, 14f) * unit)
                }) {
                    clipPath(features, ClipOp.Difference) { this@onDrawWithContent.drawContent() }
                    drawImage(face)
                }
            }
        },
    )
}

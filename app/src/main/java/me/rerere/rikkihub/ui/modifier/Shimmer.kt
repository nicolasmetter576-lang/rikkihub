package me.rerere.rikkihub.ui.modifier

import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 为 Composable 添加 Shimmer 加载效果的 Modifier.
 *
 * @param isLoading 是否显示 Shimmer 效果。
 * @param shimmerColor 闪光的亮色部分。
 * @param backgroundColor Shimmer 渐变的背景色（通常是半透明的，以混合原始内容）。
 * @param durationMillis 动画完成一次扫描的时长（毫秒）。
 * @param angle 闪光效果的角度（度）。0 度是从左到右，90 度是从上到下。
 * @param gradientWidthRatio 闪光渐变宽度相对于组件尺寸的比例。例如，0.5f 表示闪光宽度为组件宽度的一半。
 */
@Composable
fun Modifier.shimmer(
    isLoading: Boolean,
    shimmerColor: Color = LocalContentColor.current.copy(alpha = 0.3f), // 较亮的闪光颜色
    backgroundColor: Color = LocalContentColor.current.copy(alpha = 0.9f), // 较暗的背景/基础颜色
    durationMillis: Int = 1200,
    angle: Float = 20f, // 稍微倾斜的角度
    gradientWidthRatio: Float = 0.5f // 闪光宽度为组件宽度的一半
): Modifier {
    if (!isLoading) return this

    val transition = rememberInfiniteTransition(label = "ShimmerTransition")
    val translateAnimation = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = durationMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "ShimmerTranslate"
    )
    val angleRad = Math.toRadians(angle.toDouble()).toFloat()
    val cosAngle = cos(angleRad)
    val sinAngle = sin(angleRad)
    val bgArgb = backgroundColor.toArgb()
    val shimmerArgb = shimmerColor.toArgb()

    return this
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithCache {
            val width = size.width
            val height = size.height
            val diagonal = sqrt(width * width + height * height)
            val gradientWidth = diagonal * gradientWidthRatio
            if (width <= 0f || height <= 0f || gradientWidth <= 0f) {
                return@drawWithCache onDrawWithContent { drawContent() }
            }

            val totalDistance = diagonal + gradientWidth
            val shader = LinearGradient(
                0f,
                0f,
                gradientWidth * cosAngle,
                gradientWidth * sinAngle,
                intArrayOf(bgArgb, shimmerArgb, bgArgb),
                null,
                Shader.TileMode.CLAMP,
            )
            val matrix = Matrix()
            val paint = Paint().apply {
                this.shader = shader
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            }

            onDrawWithContent {
                drawContent()
                val currentOffset = translateAnimation.value * totalDistance - gradientWidth
                matrix.setTranslate(currentOffset * cosAngle, currentOffset * sinAngle)
                shader.setLocalMatrix(matrix)
                drawContext.canvas.nativeCanvas.drawRect(0f, 0f, width, height, paint)
            }
        }
}

package me.rerere.rikkihub.ui.pages.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.PowerManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val AURORA_FRAME_STEP_MS = 50L
private const val AURORA_MAX_STEP_NANOS = 250_000_000L
private const val TWO_PI = 2.0 * PI

private class AuroraShaderSet(
    val baseStops: Array<Pair<Float, Color>>,
    val blueShader: RadialGradient,
    val tealShader: RadialGradient,
    val lightBlueShader: RadialGradient,
    val warmShader: RadialGradient,
    val matrix: Matrix = Matrix(),
    val paint: Paint = Paint(Paint.ANTI_ALIAS_FLAG),
)

private fun unitBlobShader(color: Color, centerAlpha: Float): RadialGradient = RadialGradient(
    0f,
    0f,
    1f,
    intArrayOf(color.copy(alpha = centerAlpha).toArgb(), AndroidColor.TRANSPARENT),
    null,
    Shader.TileMode.CLAMP,
)

private fun AndroidCanvas.drawCachedBlob(
    shader: RadialGradient,
    matrix: Matrix,
    paint: Paint,
    cx: Float,
    cy: Float,
    radius: Float,
) {
    if (radius <= 0f) return
    matrix.setScale(radius, radius)
    matrix.postTranslate(cx, cy)
    shader.setLocalMatrix(matrix)
    paint.shader = shader
    drawCircle(cx, cy, radius, paint)
}

@Composable
private fun rememberPowerSaveMode(): Boolean {
    val context = LocalContext.current
    val powerManager = remember(context) {
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }
    var powerSave by remember(powerManager) {
        mutableStateOf(powerManager?.isPowerSaveMode == true)
    }
    DisposableEffect(context, powerManager) {
        if (powerManager == null) return@DisposableEffect onDispose {}
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                powerSave = powerManager.isPowerSaveMode
            }
        }
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        powerSave = powerManager.isPowerSaveMode
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    return powerSave
}

/**
 * Gemini 风格动态渐变背景。
 *
 * 原理:
 *  1. 底层一个线性渐变(顶部偏蓝、底部偏白)。
 *  2. 上面叠几个 radialGradient 光斑(中心有色 → 边缘透明),天生就是柔的。
 *  3. 每个光斑沿不同周期的正弦/余弦轨迹缓慢漂移，按 ~20fps 步进驱动并在后台/省电模式暂停。
 *
 * 不依赖 Modifier.blur,全 API 级别可用,性能也更好。
 */
@Composable
fun MeshGradientBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { owner, _ ->
            isResumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val isPowerSaveMode = rememberPowerSaveMode()
    val animating = isResumed && !isPowerSaveMode

    // 保留 MutableLongState 引用，不在组合期读取 .longValue，使动画期间组合次数为 0；
    // 暂停时保留当前相位，恢复时从当前相位续播，避免画面跳变。
    val elapsedMillisState = remember { mutableLongStateOf(0L) }
    LaunchedEffect(animating) {
        if (!animating) return@LaunchedEffect
        var lastFrameNanos = withFrameNanos { it }
        var remainderNanos = 0L
        while (isActive) {
            delay(AURORA_FRAME_STEP_MS)
            val nowNanos = withFrameNanos { it }
            val deltaNanos = (nowNanos - lastFrameNanos).coerceIn(0L, AURORA_MAX_STEP_NANOS)
            lastFrameNanos = nowNanos
            remainderNanos += deltaNanos
            val stepMs = remainderNanos / 1_000_000L
            if (stepMs > 0L) {
                remainderNanos %= 1_000_000L
                elapsedMillisState.longValue += stepMs
            }
        }
    }

    val dark = LocalDarkMode.current
    val resources = remember(dark) {
        val baseStops = if (dark) {
            arrayOf(
                0.0f to Color(0xFF1B2A45),
                0.22f to Color(0xFF15223A),
                0.45f to Color(0xFF0D1626),
                0.65f to Color(0xFF0A0F18),
                1.0f to Color(0xFF080B12),
            )
        } else {
            arrayOf(
                0.0f to Color(0xFFAFD0F2),
                0.22f to Color(0xFFCBE0F6),
                0.45f to Color(0xFFF1F7FD),
                0.65f to Color(0xFFFFFFFF),
                1.0f to Color(0xFFFFFFFF),
            )
        }
        val blobBlue = if (dark) Color(0xFF3E6FB0) else Color(0xFF9EC5F0)
        val blobTeal = if (dark) Color(0xFF2E7D74) else Color(0xFFA8E6E0)
        val blobLightBlue = if (dark) Color(0xFF4A6E96) else Color(0xFFB6D7F2)
        val blobWarm = if (dark) Color(0xFF7C5F9E) else Color(0xFFFFC8D2)
        val alphaBlue = if (dark) 0.56f else 0.72f
        val alphaTeal = if (dark) 0.44f else 0.56f
        val alphaLightBlue = if (dark) 0.48f else 0.62f
        val alphaWarm = if (dark) 0.32f else 0.42f

        AuroraShaderSet(
            baseStops = baseStops,
            blueShader = unitBlobShader(blobBlue, alphaBlue),
            tealShader = unitBlobShader(blobTeal, alphaTeal),
            lightBlueShader = unitBlobShader(blobLightBlue, alphaLightBlue),
            warmShader = unitBlobShader(blobWarm, alphaWarm),
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
        Spacer(
            Modifier
                .fillMaxSize()
                .drawWithCache {
                    val baseBrush = Brush.verticalGradient(colorStops = resources.baseStops)
                    onDrawBehind {
                        if (size.width <= 0f || size.height <= 0f) return@onDrawBehind
                        drawRect(brush = baseBrush)

                        val w = size.width
                        val h = size.height
                        val r = maxOf(w, h)
                        val elapsedMs = elapsedMillisState.longValue.toDouble()
                        // 每个光斑按独立周期循环，确保非整数倍频(1.15 / 0.9 / 1.1)回绕无跳变
                        val p1 = ((elapsedMs % 110_000.0) / 5_500.0 * TWO_PI).toFloat()
                        val p2 = ((elapsedMs % 7_000.0) / 7_000.0 * TWO_PI).toFloat()
                        val p3 = ((elapsedMs % 85_000.0) / 8_500.0 * TWO_PI).toFloat()
                        val p4 = ((elapsedMs % 62_000.0) / 6_200.0 * TWO_PI).toFloat()
                        val nativeCanvas = drawContext.canvas.nativeCanvas

                        // 顶部蓝(主色,横向缓慢漂移)
                        nativeCanvas.drawCachedBlob(
                            shader = resources.blueShader,
                            matrix = resources.matrix,
                            paint = resources.paint,
                            cx = w * 0.48f + sin(p1) * w * 0.38f,
                            cy = h * 0.08f + cos(p1 * 1.15f) * h * 0.18f,
                            radius = r * 0.36f,
                        )
                        // 左上青绿点缀
                        nativeCanvas.drawCachedBlob(
                            shader = resources.tealShader,
                            matrix = resources.matrix,
                            paint = resources.paint,
                            cx = w * 0.18f + sin(p2 + PI.toFloat() * 0.55f) * w * 0.30f,
                            cy = h * 0.24f + cos(p2) * h * 0.20f,
                            radius = r * 0.28f,
                        )
                        // 右上淡蓝
                        nativeCanvas.drawCachedBlob(
                            shader = resources.lightBlueShader,
                            matrix = resources.matrix,
                            paint = resources.paint,
                            cx = w * 0.82f + sin(p3 + PI.toFloat() * 0.9f) * w * -0.34f,
                            cy = h * 0.12f + cos(p3 * 0.9f) * h * 0.18f,
                            radius = r * 0.30f,
                        )
                        // 暖色光斑给运动提供更明显的色彩参照
                        nativeCanvas.drawCachedBlob(
                            shader = resources.warmShader,
                            matrix = resources.matrix,
                            paint = resources.paint,
                            cx = w * 0.58f + sin(p4 + PI.toFloat() * 1.25f) * w * 0.28f,
                            cy = h * 0.34f + cos(p4 * 1.1f) * h * 0.16f,
                            radius = r * 0.26f,
                        )
                    }
                }
        )

        content()
    }
}

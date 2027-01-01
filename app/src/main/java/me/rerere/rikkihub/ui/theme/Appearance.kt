package me.rerere.rikkihub.ui.theme

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.R
import me.rerere.rikkihub.utils.getActivity

@Serializable
data class Appearance(
    val design: String = "square",
    val icons: String? = null,
    val replacements: Map<String, String> = emptyMap(),
    val reading: ReadingSettings = ReadingSettings(),
)

internal class InterfaceDesign(
    val id: String,
    @StringRes val title: Int,
    val corner: Dp,
    val composerInset: Dp,
    val defaultIcons: String,
    val palette: (ColorScheme, Boolean) -> ColorScheme = { colors, _ -> colors },
    val surfaces: (ColorScheme, Boolean, Boolean) -> Finishes,
)

internal class Finishes(
    val paper: Color,
    val linen: Color,
    val bar: Brush,
    val barInk: Color,
    val action: Color,
    val actionInk: Color,
    val group: Brush,
    val composer: Brush,
    val key: (Color) -> Brush,
    val rim: Color = Color.Transparent,
    val light: Color = Color.Transparent,
    val grain: Float = 0f,
    val control: Brush? = null,
)

private val square = InterfaceDesign("square", R.string.appearance_square, 8.dp, 0.dp, "line") { colors, dark, black ->
    val paper = colors.background
    Finishes(
        paper = paper,
        linen = paper,
        bar = SolidColor(paper),
        barInk = colors.onBackground,
        action = colors.primary,
        actionInk = colors.onPrimary,
        group = SolidColor(Color.Transparent),
        composer = SolidColor(if (black) paper else lerp(paper, colors.secondary, if (dark) .18f else .075f)),
        key = ::SolidColor,
    )
}

private val classic = InterfaceDesign(
    "classic", R.string.appearance_classic, 7.dp, 0.dp, "physical",
    palette = { colors, dark ->
        val neutral = if (dark) Color(0xFF1B2121) else Color(0xFFF3F2ED)
        val paper = lerp(neutral, colors.background, .18f)
        val ink = if (dark) Color(0xFFC9CFCA) else Color(0xFF262B2D)
        colors.copy(
            background = paper,
            surface = paper,
            surfaceBright = if (dark) Color(0xFF303A3A) else Color(0xFFFAF9F6),
            surfaceDim = if (dark) Color(0xFF151B1B) else Color(0xFFD6D6D1),
            surfaceVariant = if (dark) Color(0xFF343D3D) else Color(0xFFE5E4DF),
            surfaceContainerLowest = if (dark) Color(0xFF171C1D) else Color(0xFFFCFBF8),
            surfaceContainerLow = if (dark) Color(0xFF202727) else Color(0xFFF8F7F3),
            surfaceContainer = if (dark) Color(0xFF252D2E) else Color(0xFFECEBE7),
            surfaceContainerHigh = if (dark) Color(0xFF303939) else Color(0xFFE5E4DF),
            surfaceContainerHighest = if (dark) Color(0xFF3B4445) else Color(0xFFD6D6D1),
            onSurface = ink,
            onBackground = ink,
            onSurfaceVariant = if (dark) Color(0xFFAFBAB6) else Color(0xFF525E5D),
            outlineVariant = if (dark) Color(0xFF46514F) else Color(0xFFC7CBC7),
        )
    },
) { colors, dark, black ->
    val roof = lerp(colors.primary, Color(0xFF132323), if (dark) .77f else .32f)
    val paper = colors.background
    Finishes(
        paper = paper,
        linen = when {
            paper == Color.Black -> paper
            dark -> Color(0xFF1F2626)
            else -> Color(0xFFE5E4DF)
        },
        bar = if (black) SolidColor(Color.Black) else Brush.verticalGradient(
            0f to roof, .06f to lerp(roof, Color.White, .08f), .56f to roof, 1f to lerp(roof, Color.Black, .18f)
        ),
        barInk = if (dark) Color(0xFFD5DFDA) else Color(0xFFFFFDF9),
        action = roof,
        actionInk = if (dark) Color(0xFFD5DFDA) else Color(0xFFFFFDF9),
        group = when {
            black -> SolidColor(Color.Black)
            dark -> Brush.verticalGradient(listOf(Color(0xFF2C3435), Color(0xFF232B2B)))
            else -> Brush.verticalGradient(listOf(Color(0xFFF9F8F5), Color(0xFFF0EFEB)))
        },
        control = when {
            black -> SolidColor(Color.Black)
            dark -> Brush.verticalGradient(
                0f to Color(0xFF495050), .78f to Color(0xFF363D3F), 1f to Color(0xFF313839)
            )
            else -> Brush.verticalGradient(
                0f to Color(0xFFFAF9F6), .75f to Color(0xFFE7E6E2), 1f to Color(0xFFDDDCD9)
            )
        },
        composer = when {
            black -> SolidColor(Color.Black)
            dark -> Brush.verticalGradient(listOf(Color(0xFF363E3E), Color(0xFF2A3030)))
            else -> Brush.verticalGradient(listOf(Color(0xFFECEBE7), Color(0xFFD6D6D1)))
        },
        key = { color ->
            Brush.verticalGradient(
                0f to lerp(color, Color.White, if (dark) .18f else .27f),
                .56f to color, 1f to lerp(color, Color.Black, .26f)
            )
        },
        rim = if (black) colors.outlineVariant else if (dark) Color(0x55000000) else Color(0x2F514E42),
        light = Color.White.copy(alpha = if (dark) .14f else .68f),
        grain = if (paper == Color.Black) 0f else .035f,
    )
}

internal val interfaceDesigns = listOf(square, classic)
internal val LocalDesign = compositionLocalOf { square }
internal val LocalFinishes = compositionLocalOf { square.surfaces(androidx.compose.material3.lightColorScheme(), false, false) }
internal val LocalAppearance = compositionLocalOf { Appearance() }

private object ClothTextureCache {
    @Volatile
    private var ready: ShaderBrush? = null
    private val started = AtomicBoolean(false)
    private val readyState = mutableStateOf<ShaderBrush?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun currentOrRequest(): ShaderBrush? {
        ready?.let { return it }
        if (started.compareAndSet(false, true)) {
            scope.launch {
                val built = runCatching { buildClothBrush() }.getOrNull()
                if (built != null) {
                    ready = built
                    runCatching {
                        withContext(Dispatchers.Main.immediate) {
                            readyState.value = built
                        }
                    }
                } else {
                    started.set(false)
                }
            }
        }
        return readyState.value
    }

    private fun buildClothBrush(): ShaderBrush {
        val random = Random(43)
        val tile = android.graphics.Bitmap.createBitmap(192, 192, android.graphics.Bitmap.Config.ARGB_8888)
        val pixels = IntArray(192 * 192) { index ->
            val cross = (if (index % 8 == 0) 38 else 0) + (if (index / 192 % 8 == 0) 32 else 0)
            val tone = random.nextInt(75, 230) - cross
            android.graphics.Color.rgb(tone, tone, tone)
        }
        tile.setPixels(pixels, 0, 192, 0, 0, 192, 192)
        return ShaderBrush(ImageShader(tile.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
    }
}

internal fun Modifier.finish(
    brush: Brush,
    shape: Shape = RectangleShape,
    grain: Float = 0f,
    rim: Color = Color.Transparent,
    light: Color = Color.Transparent,
): Modifier {
    var result = clip(shape).background(brush)
    if (rim.alpha > 0f) result = result.border(.65.dp, rim, shape)
    if (grain <= 0f && light.alpha <= 0f) return result
    return result.drawWithCache {
        val highlight = .8.dp.toPx()
        onDrawBehind {
            if (grain > 0f) {
                ClothTextureCache.currentOrRequest()?.let { clothBrush ->
                    drawRect(clothBrush, alpha = grain)
                }
            }
            if (light.alpha > 0f) drawLine(light, Offset(0f, highlight), Offset(size.width, highlight), highlight)
        }
    }
}

@Composable
internal fun Modifier.panelEntrance(page: Any? = Unit): Modifier {
    val enter = remember(page) { Animatable(0f) }
    LaunchedEffect(enter) { enter.animateTo(1f, tween(180)) }
    return graphicsLayer {
        alpha = .35f + .65f * enter.value
        translationY = (1f - enter.value) * 8.dp.toPx()
    }
}

@Composable
internal fun Modifier.composerSurface(shape: Shape = RectangleShape, blur: Boolean = false): Modifier {
    val face = LocalFinishes.current
    val plate = when {
        !blur -> finish(face.composer, shape, face.grain)
        face.control == null -> this
        else -> clip(shape).drawWithCache { onDrawBehind { drawRect(face.composer, alpha = .76f) } }
    }
    if (face.control == null) return plate
    return plate.drawWithCache {
        val edge = 1.dp.toPx()
        val bevel = Brush.verticalGradient(
            0f to face.rim, .16f to face.light, .28f to face.light, 1f to Color.Transparent,
            endY = 5.dp.toPx(),
        )
        onDrawBehind {
            drawRect(bevel)
            drawRect(face.rim, topLeft = Offset(0f, size.height - edge), size = Size(size.width, edge))
        }
    }
}

@Composable
internal fun Modifier.dockedComposerTopSeam(): Modifier {
    val face = LocalFinishes.current
    val amoledStrong = LocalAmoledStrong.current
    val color = when {
        amoledStrong -> MaterialTheme.colorScheme.outlineVariant
        face.control == null -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
        else -> return this
    }
    val width = if (amoledStrong) 1.dp else 0.65.dp
    return drawWithCache {
        val stroke = width.toPx()
        onDrawWithContent {
            drawContent()
            drawRect(color, topLeft = Offset.Zero, size = Size(size.width, stroke))
        }
    }
}

@Composable
internal fun Modifier.titleSurface(): Modifier {
    val face = LocalFinishes.current
    val view = LocalView.current
    val activity = view.context.getActivity()
    val darkIcons = face.barInk.luminance() < .45f
    val defaultDarkIcons by rememberUpdatedState(!LocalDarkMode.current)
    if (darkIcons != defaultDarkIcons && activity != null && !view.isInEditMode) {
        LifecycleResumeEffect(view, darkIcons) {
            val controller = WindowCompat.getInsetsController(activity.window, view)
            controller.isAppearanceLightStatusBars = darkIcons
            onPauseOrDispose { controller.isAppearanceLightStatusBars = defaultDarkIcons }
        }
    }
    return finish(face.bar, grain = face.grain, light = face.light)
}

@Composable
internal fun titleColors() = with(LocalFinishes.current) {
    TopAppBarDefaults.topAppBarColors(
        containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent,
        navigationIconContentColor = barInk, titleContentColor = barInk, actionIconContentColor = barInk,
    )
}

@Composable
internal fun AccentMark() {
    Box(Modifier.size(4.dp, 13.dp).background(MaterialTheme.colorScheme.tertiary, RoundedCornerShape(2.dp)))
}


@Composable
internal fun TitleGlyph(icon: Glyph, description: String = androidx.compose.ui.res.stringResource(icon.label)) {
    val face = LocalFinishes.current
    val frame = if (face.light.alpha > 0f) {
        Modifier.finish(
            Brush.verticalGradient(listOf(Color(0x13FFFFFF), Color(0x24000000))),
            RoundedCornerShape(5.dp), rim = Color(0x38000000), light = face.light.copy(alpha = .2f),
        )
    } else Modifier
    Box(Modifier.size(33.dp, 31.dp).then(frame), contentAlignment = Alignment.Center) {
        GlyphIcon(icon, description)
    }
}

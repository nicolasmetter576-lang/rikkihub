package me.rerere.rikkihub.ui.pages.distill

import android.animation.ValueAnimator
import androidx.annotation.StringRes
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.finish

private enum class ForgeFill {
    NONE,
    BODY,
    NEUTRAL,
    FIRE,
    STROKE,
}

private enum class ForgeStroke {
    CURRENT,
    LIGHT,
    RING,
    NONE,
}

private sealed interface ForgePrimitive {
    data class VectorPath(
        val d: String,
        val fill: ForgeFill = ForgeFill.NONE,
        val stroke: ForgeStroke = ForgeStroke.CURRENT,
    ) : ForgePrimitive {
        val path: Path by lazy { PathParser().parsePathString(d).toPath() }
        val bounds: Rect by lazy { path.getBounds() }
    }

    data class VectorCircle(
        val cx: Float,
        val cy: Float,
        val r: Float,
        val fill: ForgeFill = ForgeFill.NONE,
        val stroke: ForgeStroke = ForgeStroke.CURRENT,
    ) : ForgePrimitive {
        val bounds: Rect = Rect(cx - r, cy - r, cx + r, cy + r)
    }
}

private enum class ForgeGridMethod(
    val id: String,
    @StringRes val nameRes: Int,
    @StringRes val shortDescRes: Int,
    @StringRes val descRes: Int,
    val primitives: List<ForgePrimitive>,
) {
    EXTRACT(
        id = "extract",
        nameRes = R.string.distill_forge_grid_method_extract,
        shortDescRes = R.string.distill_forge_grid_short_extract,
        descRes = R.string.distill_forge_grid_desc_extract,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M8 25Q23 25 36 34Q51 25 64 25V55Q48 54 36 62Q24 55 8 55Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M13 20Q25 21 36 31Q47 21 59 20V49Q49 48 36 57Q23 48 13 49Z",
                fill = ForgeFill.NEUTRAL,
            ),
            ForgePrimitive.VectorPath(
                d = "M36 46V57M18 33l9 3m-9 4l12 4m24-11l-9 3m9 4l-12 4",
            ),
            ForgePrimitive.VectorPath(
                d = "M36 5C33 15 25 19 27 28C30 38 44 37 45 27C46 21 39 15 36 5Z",
                fill = ForgeFill.FIRE,
            ),
            ForgePrimitive.VectorPath(
                d = "M31 26q1 5 5 5",
                stroke = ForgeStroke.LIGHT,
            ),
        ),
    ),
    BLEND(
        id = "blend",
        nameRes = R.string.distill_forge_grid_method_blend,
        shortDescRes = R.string.distill_forge_grid_short_blend,
        descRes = R.string.distill_forge_grid_desc_blend,
        primitives = listOf(
            ForgePrimitive.VectorCircle(
                cx = 36f,
                cy = 36f,
                r = 26f,
                stroke = ForgeStroke.RING,
            ),
            ForgePrimitive.VectorPath(
                d = "M58 19C72 42 54 67 30 61C15 57 18 38 34 38C54 39 61 31 58 19Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M14 53C0 30 18 5 42 11C57 15 54 34 38 34C18 33 11 41 14 53Z",
                fill = ForgeFill.FIRE,
            ),
            ForgePrimitive.VectorCircle(
                cx = 36f,
                cy = 22f,
                r = 4f,
                fill = ForgeFill.STROKE,
            ),
            ForgePrimitive.VectorCircle(
                cx = 36f,
                cy = 50f,
                r = 4f,
                fill = ForgeFill.STROKE,
            ),
            ForgePrimitive.VectorPath(
                d = "M16 33q1-7 7-11m33 17q-1 7-7 11",
                stroke = ForgeStroke.LIGHT,
            ),
        ),
    ),
    CONDENSE(
        id = "condense",
        nameRes = R.string.distill_forge_grid_method_condense,
        shortDescRes = R.string.distill_forge_grid_short_condense,
        descRes = R.string.distill_forge_grid_desc_condense,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M9 29L21 15H51L63 29L36 61Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M9 29h54L36 61Z",
                fill = ForgeFill.NEUTRAL,
            ),
            ForgePrimitive.VectorPath(
                d = "M24 29l12-14 12 14-12 32Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M21 15l3 14h24l3-14M12 11l4 5M60 10l-4 5",
            ),
            ForgePrimitive.VectorPath(
                d = "M36 31v15M16 33l7 9",
                stroke = ForgeStroke.LIGHT,
            ),
        ),
    ),
    GENERALIZE(
        id = "generalize",
        nameRes = R.string.distill_forge_grid_method_generalize,
        shortDescRes = R.string.distill_forge_grid_short_generalize,
        descRes = R.string.distill_forge_grid_desc_generalize,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M34 36C26 17 7 9 6 17C7 31 10 42 25 40C9 50 15 66 27 56Q33 50 34 36Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M38 36C46 17 65 9 66 17C65 31 62 42 47 40C63 50 57 66 45 56Q39 50 38 36Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M12 22Q17 31 32 37L21 49M60 22Q55 31 40 37L51 49M36 29Q35 17 27 13M36 29Q37 17 45 13",
            ),
            ForgePrimitive.VectorPath(
                d = "M36 24Q43 33 36 53Q29 33 36 24Z",
                fill = ForgeFill.FIRE,
            ),
        ),
    ),
    HEART(
        id = "heart",
        nameRes = R.string.distill_forge_grid_method_heart,
        shortDescRes = R.string.distill_forge_grid_short_heart,
        descRes = R.string.distill_forge_grid_desc_heart,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M35 3C39 14 23 15 27 25Q21 23 21 18C13 36 34 40 36 41Q59 32 50 14Q49 20 44 21Q47 12 35 3Z",
                fill = ForgeFill.FIRE,
            ),
            ForgePrimitive.VectorPath(
                d = "M37 18Q38 22 31 28Q28 36 36 38Q47 35 37 18Z",
                fill = ForgeFill.FIRE,
                stroke = ForgeStroke.NONE,
            ),
            ForgePrimitive.VectorPath(
                d = "M19 34Q6 21 6 35Q6 42 17 45L17 40Q11 37 12 34L19 39ZM53 34Q66 21 66 35Q66 42 55 45L55 40Q61 37 60 34L53 39ZM23 53l-3 11 8-2 2-7m19-2l3 11-8-2-2-7",
                fill = ForgeFill.NEUTRAL,
            ),
            ForgePrimitive.VectorPath(
                d = "M17 35C14 55 23 59 36 59C49 59 58 55 55 35Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M14 31H58V37H14Z",
                fill = ForgeFill.NEUTRAL,
            ),
            ForgePrimitive.VectorPath(
                d = "M17 41Q36 45 55 41M19 50Q36 55 53 50",
            ),
            ForgePrimitive.VectorPath(
                d = "M36 39L42 47L36 55L30 47Z",
                fill = ForgeFill.FIRE,
            ),
        ),
    ),
    BRANCH(
        id = "branch",
        nameRes = R.string.distill_forge_grid_method_branch,
        shortDescRes = R.string.distill_forge_grid_short_branch,
        descRes = R.string.distill_forge_grid_desc_branch,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M29 63Q37 52 32 38Q22 28 23 23Q30 32 35 32L43 15Q40 32 38 38Q43 40 54 31Q50 40 39 44L42 63Z",
                fill = ForgeFill.NEUTRAL,
            ),
            ForgePrimitive.VectorPath(
                d = "M27 31Q8 33 7 14Q25 13 27 31ZM39 23Q40 6 57 6Q56 21 39 23ZM41 41Q46 25 64 28Q57 46 41 41ZM32 48Q21 35 9 44Q20 57 32 48Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M20 62h33M27 30L17 22m30-8l-7 8M31 48l-9-2m20-5l12-7",
            ),
        ),
    ),
    FEEDBACK(
        id = "feedback",
        nameRes = R.string.distill_forge_grid_method_feedback,
        shortDescRes = R.string.distill_forge_grid_short_feedback,
        descRes = R.string.distill_forge_grid_desc_feedback,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M14 33C17 11 49 7 56 29C45 12 23 22 22 33l7-3-13 14L7 27Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M30 47l28-34q6-5 6 2Q50 37 37 52Z",
                fill = ForgeFill.NEUTRAL,
            ),
            ForgePrimitive.VectorPath(
                d = "M31 45C19 44 24 54 11 59Q37 63 37 50Z",
                fill = ForgeFill.FIRE,
            ),
            ForgePrimitive.VectorPath(
                d = "M34 41l7 6M23 64Q52 67 60 37m-34 19l5-4",
            ),
        ),
    ),
    COMPARE(
        id = "compare",
        nameRes = R.string.distill_forge_grid_method_compare,
        shortDescRes = R.string.distill_forge_grid_short_compare,
        descRes = R.string.distill_forge_grid_desc_compare,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M32 55L36 10L40 55L50 60H22Z",
                fill = ForgeFill.NEUTRAL,
            ),
            ForgePrimitive.VectorPath(
                d = "M10 19Q23 15 36 19Q49 15 62 19M18 21L7 42m11-21l10 21m26-21L44 42m10-21l11 21",
            ),
            ForgePrimitive.VectorPath(
                d = "M6 42H29Q18 58 6 42Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M43 42H66Q54 58 43 42Z",
                fill = ForgeFill.FIRE,
            ),
            ForgePrimitive.VectorCircle(
                cx = 36f,
                cy = 17f,
                r = 4f,
                fill = ForgeFill.FIRE,
            ),
        ),
    ),
    TEMPER(
        id = "temper",
        nameRes = R.string.distill_forge_grid_method_temper,
        shortDescRes = R.string.distill_forge_grid_short_temper,
        descRes = R.string.distill_forge_grid_desc_temper,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M18 48l4-13L46 17l7 7-20 22Z",
                fill = ForgeFill.NEUTRAL,
            ),
            ForgePrimitive.VectorPath(
                d = "M18 48l31-27M39 15l8-1 11 11-1 8M50 17L60 6l6 6-11 10M57 8l7 7",
            ),
            ForgePrimitive.VectorPath(
                d = "M6 48Q15 43 24 48Q33 53 42 48Q51 43 62 48Q51 64 35 59Q17 56 6 48Z",
                fill = ForgeFill.BODY,
            ),
            ForgePrimitive.VectorPath(
                d = "M16 63q6-4 12-1m16 1q6-4 12-1M11 37C3 26 19 29 13 18M22 29C17 22 30 21 25 12",
            ),
        ),
    ),
    ;

    companion object {
        val byId: Map<String, ForgeGridMethod> = entries.associateBy { it.id }
    }
}

private data class ForgeIconColors(
    val stroke: Color,
    val body: Color,
    val neutral: Color,
    val fire: Color,
)

private data class ForgeGridPalette(
    val panel: Color,
    val gridLine: Color,
    val text: Color,
    val subText: Color,
    val sel: Color,
    val selCorner: Color,
    val defaultIcon: ForgeIconColors,
    val selectedIcon: ForgeIconColors,
    val runningDot: Color,
    val attentionBg: Color,
    val attentionFg: Color,
    val rivetFill: Color,
    val valleySkyTop: Color,
    val valleySkyBottom: Color,
    val valleyFar: Color,
    val valleyMid: Color,
    val valleyNear: Color,
    val valleyFront: Color,
    val valleyMoon: Color,
    val valleyLine: Color,
    val isClassic: Boolean,
)

private fun buildForgeGridPalette(
    colors: ColorScheme,
    dark: Boolean,
    amoledStrong: Boolean,
    isClassic: Boolean,
): ForgeGridPalette {
    val panel = when {
        amoledStrong -> colors.surface
        dark -> lerp(colors.surfaceContainerLow, colors.primary, 0.05f)
        else -> lerp(colors.surfaceContainerLow, colors.primary, 0.03f)
    }
    val sel = if (dark) {
        lerp(panel, colors.primaryContainer, 0.65f)
    } else {
        lerp(colors.primaryContainer, colors.primary, 0.08f)
    }
    val defaultStroke = lerp(colors.onSurfaceVariant, colors.primary, 0.65f)
    val selectedStroke = if (dark) {
        colors.primary
    } else {
        lerp(colors.primary, colors.onSurface, 0.20f)
    }
    return ForgeGridPalette(
        panel = panel,
        gridLine = colors.outlineVariant.copy(alpha = if (amoledStrong) 1f else 0.80f),
        text = colors.onSurface,
        subText = colors.onSurfaceVariant,
        sel = sel,
        selCorner = selectedStroke,
        defaultIcon = ForgeIconColors(
            stroke = defaultStroke,
            body = lerp(panel, colors.primary, if (dark) 0.26f else 0.18f),
            neutral = lerp(panel, colors.onSurfaceVariant, if (dark) 0.20f else 0.14f),
            fire = lerp(panel, colors.tertiary, 0.72f),
        ),
        selectedIcon = ForgeIconColors(
            stroke = selectedStroke,
            body = lerp(sel, colors.primary, 0.22f),
            neutral = lerp(sel, colors.onPrimaryContainer, 0.12f),
            fire = lerp(sel, colors.tertiary, 0.80f),
        ),
        runningDot = colors.primary,
        attentionBg = colors.errorContainer,
        attentionFg = colors.onErrorContainer,
        rivetFill = colors.outlineVariant,
        valleySkyTop = panel,
        valleySkyBottom = lerp(panel, colors.primary, 0.10f),
        valleyFar = lerp(panel, colors.primary, 0.14f),
        valleyMid = lerp(panel, colors.primary, 0.22f),
        valleyNear = lerp(panel, colors.primary, 0.32f),
        valleyFront = lerp(panel, colors.primary, 0.44f),
        valleyMoon = lerp(panel, colors.tertiary, 0.45f),
        valleyLine = colors.outlineVariant,
        isClassic = isClassic,
    )
}

@Composable
private fun rememberForgeGridPalette(): ForgeGridPalette {
    val colors = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    val amoledStrong = LocalAmoledStrong.current
    val design = LocalDesign.current
    val isClassic = design.id == "classic" && !amoledStrong
    return remember(colors, dark, amoledStrong, isClassic) {
        buildForgeGridPalette(colors, dark, amoledStrong, isClassic)
    }
}

@Composable
private fun rememberRunningPulseAlpha(active: Boolean): Float {
    if (!active || !ValueAnimator.areAnimatorsEnabled()) return 1f
    val transition = rememberInfiniteTransition(label = "forge_running_dot")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0.4f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "forge_running_alpha",
    )
    return alpha
}

private object ForgeValleyVectors {
    val starSparkle: Path by lazy {
        PathParser().parsePathString("M134 32l1 4 4 1-4 1-1 4-1-4-4-1 4-1Z").toPath()
    }
    val clouds: Path by lazy {
        PathParser().parsePathString(
            "M10 39h65q12-2 9-7t-8 1q1 4 6 0m-18 10h54m-13 3h-9m145 7h51q7 0 6-5t-6 0q0 3 3 2m-48 7h27m-55-11h-35m-12 3h22",
        ).toPath()
    }
    val farMountain: Path by lazy {
        PathParser().parsePathString(
            "M0 73L35 58 51 65 99 43 128 64 156 54 181 69 198 64 217 72 235 64 255 69 297 45 320 64 360 46V124H0Z",
        ).toPath()
    }
    val midMountain: Path by lazy {
        PathParser().parsePathString(
            "M0 49L16 60 45 38 62 55 79 53 116 76 131 72 149 83 198 76 214 84 253 71 287 73 339 34 360 49V124H0Z",
        ).toPath()
    }
    val nearMountain: Path by lazy {
        PathParser().parsePathString(
            "M0 44L30 68 56 65 87 78 128 87 161 95 226 97 253 77 268 77 303 68 326 51 335 54 360 25V124H0Z",
        ).toPath()
    }
    val goldRidges: Path by lazy {
        PathParser().parsePathString(
            "M360 37l-20 21-13 1-20 15-38 8-22 10m113-49l-16 17-16 4-19 15-38 7m-233-25l8-16 14 13 19-2 20 14m76 14h58m-68 4h46m14 0h19m-34 4h17",
        ).toPath()
    }
    val frontMountain: Path by lazy {
        PathParser().parsePathString(
            "M0 62l23 9 31 8 26-3 17-5 33 12 22 20 37 13 30-4 31-6 12-7 33-5 16-9 28-13 21-4v56H0Z",
        ).toPath()
    }
    val eavesFill: Path by lazy {
        PathParser().parsePathString(
            "M-10 0H10V12H-10ZM-20 0Q-7 0 0-10Q7 0 20 0L13 3H-13Z",
        ).toPath()
    }
    val eavesStroke: Path by lazy {
        PathParser().parsePathString(
            "M-20-1Q-7 0 0-10Q7 0 20-1M-6 5v4m3-4v4m6-4v4m3-4v4",
        ).toPath()
    }
    val fir: Path by lazy {
        PathParser().parsePathString(
            "M0 0l-4 8h2l-5 5h4l-5 5h7v5h2v-5h7l-5-5h4L2 8h2Z",
        ).toPath()
    }
    val foregroundContours: Path by lazy {
        PathParser().parsePathString(
            "M0 85q41 17 69 4t59 7 45 21M0 90q41 17 69 4t59 7 36 18M0 95q41 17 69 4t59 7 26 17m80-5l30-9 28-4 36-17 32-6m-106 38l11-6 33-4 33-17 29-6",
        ).toPath()
    }
}

@Composable
internal fun forgeMethodName(method: String): String {
    val item = ForgeGridMethod.byId[method] ?: return method
    return stringResource(item.nameRes)
}

@Composable
internal fun forgeMethodSummary(method: String): String {
    val item = ForgeGridMethod.byId[method] ?: return ""
    return stringResource(item.descRes)
}

@Composable
internal fun DistillForgeGrid(
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
    runningMethods: Set<String> = emptySet(),
    attentionMethods: Set<String> = emptySet(),
) {
    val navLabel = stringResource(R.string.distill_forge_grid_nav_label)
    val runningLabel = stringResource(R.string.distill_forge_grid_status_running)
    val attentionLabel = stringResource(R.string.distill_forge_grid_status_attention)
    val names = ForgeGridMethod.entries.map { stringResource(it.nameRes) }
    val shortDescs = ForgeGridMethod.entries.map { stringResource(it.shortDescRes) }
    val descs = ForgeGridMethod.entries.map { stringResource(it.descRes) }
    val maxLabelChars = names.maxOf { it.length }
    val maxShortChars = shortDescs.maxOf { it.length }
    val isShortCjkLabels = maxLabelChars <= 3
    val fontScale = LocalDensity.current.fontScale
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val showValley = wide && screenHeightDp >= 720

    val palette = rememberForgeGridPalette()
    val design = LocalDesign.current
    val finishes = LocalFinishes.current
    val panelRadius = design.corner
    val outerShape = RoundedCornerShape(panelRadius)
    val gridShape = if (showValley) {
        RoundedCornerShape(topStart = panelRadius, topEnd = panelRadius)
    } else {
        outerShape
    }

    val hasVisibleRunning = runningMethods.isNotEmpty()
    val runningPulseAlpha = rememberRunningPulseAlpha(hasVisibleRunning)

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val availableWidth = if (maxWidth.value.isFinite()) maxWidth else 336.dp
        val pad = 4.dp
        val cellWidth = ((availableWidth - pad * 2) / 3f).coerceAtLeast(64.dp)

        // Wide left rail always stacks; narrow phone uses horizontal icon + 2-line text
        // unless large font scaling, narrow cells, or longer non-CJK strings need stacked layout.
        val stackVertically = wide ||
            cellWidth < 96.dp ||
            (!isShortCjkLabels && cellWidth < 150.dp) ||
            (maxShortChars > 6 && cellWidth < 128.dp) ||
            (fontScale >= 1.12f && cellWidth < 126.dp)

        val iconSize = when {
            wide -> (cellWidth * 0.44f).coerceIn(34.dp, 40.dp)
            stackVertically -> 26.dp
            else -> 28.dp
        }
        val horizontalStartPad = ((cellWidth - 92.dp) / 2f).coerceIn(8.dp, 18.dp)

        val panelModifier = if (palette.isClassic) {
            Modifier.finish(
                brush = finishes.group,
                shape = gridShape,
                grain = finishes.grain,
                rim = finishes.rim,
                light = finishes.light,
            )
        } else {
            Modifier
                .clip(gridShape)
                .background(palette.panel)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(outerShape)
                .amoledOutline(outerShape),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(panelModifier)
                    .semantics {
                        contentDescription = navLabel
                        collectionInfo = CollectionInfo(rowCount = 3, columnCount = 3)
                    }
                    .drawBehind {
                        drawForgeGridDividers(
                            lineColor = palette.gridLine,
                            padPx = pad.toPx(),
                        )
                    }
                    .drawWithContent {
                        drawContent()
                        if (palette.isClassic) {
                            drawForgeGridRivets(
                                fill = palette.rivetFill,
                                light = finishes.light,
                                rim = finishes.rim,
                                padPx = pad.toPx(),
                            )
                        }
                    }
                    .padding(pad),
                verticalArrangement = Arrangement.spacedBy(0.5.dp),
            ) {
                for (rowIndex in 0 until 3) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                    ) {
                        for (colIndex in 0 until 3) {
                            val idx = rowIndex * 3 + colIndex
                            val item = ForgeGridMethod.entries[idx]
                            val name = names[idx]
                            val shortDesc = shortDescs[idx]
                            val desc = descs[idx]
                            val isSelected = item.id == selected
                            // A run in progress may still recover, so errors show once it has finished.
                            val isRunning = item.id in runningMethods
                            val isAttention = !isRunning && item.id in attentionMethods
                            val statusText = when {
                                isAttention -> attentionLabel
                                isRunning -> runningLabel
                                else -> null
                            }
                            val a11yLabel = if (statusText != null) {
                                stringResource(
                                    R.string.distill_forge_grid_cell_a11y_status,
                                    name,
                                    desc,
                                    statusText,
                                )
                            } else {
                                stringResource(
                                    R.string.distill_forge_grid_cell_a11y,
                                    name,
                                    desc,
                                )
                            }

                            ForgeGridCell(
                                item = item,
                                name = name,
                                shortDesc = shortDesc,
                                a11yLabel = a11yLabel,
                                isSelected = isSelected,
                                isRunning = isRunning,
                                isAttention = isAttention,
                                runningPulseAlpha = runningPulseAlpha,
                                palette = palette,
                                wide = wide,
                                stackVertically = stackVertically,
                                isShortCjk = isShortCjkLabels,
                                iconSize = iconSize,
                                horizontalStartPad = horizontalStartPad,
                                rowIndex = rowIndex,
                                colIndex = colIndex,
                                onSelect = { onSelect(item.id) },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            )
                        }
                    }
                }
            }

            if (showValley) {
                ForgeValleyScene(
                    palette = palette,
                    bottomRadius = panelRadius,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
internal fun DistillForgeMethodRow(
    method: String,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
    running: Boolean = false,
    attention: Boolean = false,
) {
    val item = ForgeGridMethod.byId[method]
    val name = if (item != null) stringResource(item.nameRes) else method
    val summary = if (item != null) stringResource(item.descRes) else ""
    val switchLabel = stringResource(R.string.distill_forge_grid_switch_method)
    val runningLabel = stringResource(R.string.distill_forge_grid_status_running)
    val attentionLabel = stringResource(R.string.distill_forge_grid_status_attention)
    val isShortCjk = name.length <= 3

    val showAttention = attention && !running
    val statusText = when {
        running -> runningLabel
        showAttention -> attentionLabel
        else -> null
    }
    val a11yLabel = if (statusText != null) {
        stringResource(R.string.distill_forge_grid_row_a11y_status, name, summary, statusText, switchLabel)
    } else {
        stringResource(R.string.distill_forge_grid_row_a11y, name, summary, switchLabel)
    }

    val palette = rememberForgeGridPalette()
    val colors = MaterialTheme.colorScheme
    val design = LocalDesign.current
    val finishes = LocalFinishes.current
    val rowShape = RoundedCornerShape(design.corner)
    val pulseAlpha = rememberRunningPulseAlpha(running)

    val surfaceModifier = if (palette.isClassic) {
        Modifier.finish(
            brush = finishes.group,
            shape = rowShape,
            grain = finishes.grain,
            rim = finishes.rim,
            light = finishes.light,
        )
    } else {
        Modifier
            .clip(rowShape)
            .background(palette.panel)
            .amoledOutline(rowShape)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(surfaceModifier)
            .clickable(role = Role.Button, onClick = onExpand)
            .semantics(mergeDescendants = true) {
                contentDescription = a11yLabel
            }
            .defaultMinSize(minHeight = 40.dp)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (item != null) {
            ForgeRelicIcon(
                item = item,
                iconColors = palette.defaultIcon,
                isClassic = palette.isClassic,
                size = 24.dp,
                strokeWidth = 3.4f,
            )
            if (running) {
                Spacer(Modifier.width(6.dp))
                ForgeRunningDot(
                    color = palette.runningDot,
                    alpha = pulseAlpha,
                )
            } else if (showAttention) {
                Spacer(Modifier.width(6.dp))
                ForgeAttentionBadge(
                    bgColor = palette.attentionBg,
                    fgColor = palette.attentionFg,
                )
            }
            Spacer(Modifier.width(8.dp))
        }

        Text(
            text = name,
            color = palette.text,
            fontSize = 15.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Serif,
            letterSpacing = if (isShortCjk) 0.06.em else TextUnit.Unspecified,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clearAndSetSemantics {},
        )

        Spacer(Modifier.width(8.dp))

        val middleText = statusText ?: summary
        val middleColor = if (attention) palette.text else palette.subText
        Text(
            text = middleText,
            color = middleColor,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .clearAndSetSemantics {},
        )

        Spacer(Modifier.width(8.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.clearAndSetSemantics {},
        ) {
            Text(
                text = switchLabel,
                color = colors.primary,
                fontSize = 12.5.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            ForgeChevronDown(
                color = colors.primary,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

@Composable
private fun ForgeGridCell(
    item: ForgeGridMethod,
    name: String,
    shortDesc: String,
    a11yLabel: String,
    isSelected: Boolean,
    isRunning: Boolean,
    isAttention: Boolean,
    runningPulseAlpha: Float,
    palette: ForgeGridPalette,
    wide: Boolean,
    stackVertically: Boolean,
    isShortCjk: Boolean,
    iconSize: Dp,
    horizontalStartPad: Dp,
    rowIndex: Int,
    colIndex: Int,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cellShape = RoundedCornerShape(6.dp)
    val bracketPath = remember { Path() }
    val iconColors = if (isSelected) palette.selectedIcon else palette.defaultIcon

    val nameFontSize = when {
        wide && isShortCjk -> 17.sp
        wide -> 15.sp
        stackVertically -> 13.sp
        else -> 15.sp
    }
    val nameLineHeight = when {
        wide && isShortCjk -> 21.sp
        wide -> 19.sp
        stackVertically -> 16.sp
        else -> 19.sp
    }
    val letterSpacing = if (isShortCjk) 0.06.em else TextUnit.Unspecified

    val minHeight = when {
        wide -> 88.dp
        stackVertically -> 60.dp
        else -> 51.dp
    }

    val selectedBgModifier = when {
        !isSelected -> Modifier
        palette.isClassic -> Modifier.keySurface(palette.sel, cellShape, pressed = true)
        else -> Modifier.background(palette.sel, cellShape)
    }

    Box(
        modifier = modifier
            .padding(1.dp)
            .clip(cellShape)
            .then(selectedBgModifier)
            .drawWithContent {
                drawContent()
                if (isSelected) {
                    drawSelectedCornerBrackets(bracketPath, palette.selCorner)
                }
            }
            .selectable(
                selected = isSelected,
                onClick = onSelect,
                role = Role.Button,
            )
            .semantics(mergeDescendants = true) {
                contentDescription = a11yLabel
                collectionItemInfo = CollectionItemInfo(
                    rowIndex = rowIndex,
                    rowSpan = 1,
                    columnIndex = colIndex,
                    columnSpan = 1,
                )
            }
            .defaultMinSize(minHeight = minHeight),
    ) {
        if (stackVertically) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 4.dp, vertical = if (wide) 8.dp else 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                ForgeRelicIcon(
                    item = item,
                    iconColors = iconColors,
                    isClassic = palette.isClassic,
                    size = iconSize,
                )
                Spacer(Modifier.height(if (wide) 4.dp else 2.dp))
                Text(
                    text = name,
                    color = palette.text,
                    fontSize = nameFontSize,
                    lineHeight = nameLineHeight,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Serif,
                    letterSpacing = letterSpacing,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clearAndSetSemantics {},
                )
                Text(
                    text = shortDesc,
                    color = palette.subText,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.CenterStart)
                    .padding(start = horizontalStartPad, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ForgeRelicIcon(
                    item = item,
                    iconColors = iconColors,
                    isClassic = palette.isClassic,
                    size = iconSize,
                )
                Spacer(Modifier.width(6.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = name,
                        color = palette.text,
                        fontSize = nameFontSize,
                        lineHeight = nameLineHeight,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Serif,
                        letterSpacing = letterSpacing,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                    Text(
                        text = shortDesc,
                        color = palette.subText,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
        }

        if (isAttention) {
            ForgeAttentionBadge(
                bgColor = palette.attentionBg,
                fgColor = palette.attentionFg,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 6.dp, end = 6.dp),
            )
        } else if (isRunning) {
            ForgeRunningDot(
                color = palette.runningDot,
                alpha = runningPulseAlpha,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 6.dp, end = 6.dp),
            )
        }
    }
}

@Composable
private fun ForgeRunningDot(
    color: Color,
    alpha: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(6.dp)) {
        drawCircle(color = color.copy(alpha = alpha))
    }
}

@Composable
private fun ForgeAttentionBadge(
    bgColor: Color,
    fgColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(12.dp)) {
        val cx = size.width / 2f
        drawCircle(color = bgColor)
        drawLine(
            color = fgColor,
            start = Offset(cx, size.height * 0.24f),
            end = Offset(cx, size.height * 0.56f),
            strokeWidth = 1.5.dp.toPx(),
            cap = StrokeCap.Round,
        )
        drawCircle(
            color = fgColor,
            radius = 0.85.dp.toPx(),
            center = Offset(cx, size.height * 0.75f),
        )
    }
}

@Composable
private fun ForgeChevronDown(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val stroke = Stroke(
            width = 1.35.dp.toPx(),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val path = Path().apply {
            moveTo(size.width * 0.20f, size.height * 0.35f)
            lineTo(size.width * 0.50f, size.height * 0.65f)
            lineTo(size.width * 0.80f, size.height * 0.35f)
        }
        drawPath(path = path, color = color, style = stroke)
    }
}

@Composable
private fun ForgeRelicIcon(
    item: ForgeGridMethod,
    iconColors: ForgeIconColors,
    isClassic: Boolean,
    size: Dp,
    strokeWidth: Float = 3.1f,
) {
    Canvas(modifier = Modifier.size(size)) {
        val uniformScale = minOf(this.size.width, this.size.height) / 72f
        if (uniformScale <= 0f) return@Canvas
        val strokeStyle = Stroke(
            width = strokeWidth,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        scale(scaleX = uniformScale, scaleY = uniformScale, pivot = Offset.Zero) {
            for (primitive in item.primitives) {
                when (primitive) {
                    is ForgePrimitive.VectorPath -> {
                        drawForgeFillPath(
                            path = primitive.path,
                            bounds = primitive.bounds,
                            fill = primitive.fill,
                            iconColors = iconColors,
                            isClassic = isClassic,
                        )
                        val color = resolveStrokeColor(primitive.stroke, iconColors.stroke)
                        if (color != null) {
                            drawPath(path = primitive.path, color = color, style = strokeStyle)
                        }
                    }
                    is ForgePrimitive.VectorCircle -> {
                        drawForgeFillCircle(
                            center = Offset(primitive.cx, primitive.cy),
                            radius = primitive.r,
                            bounds = primitive.bounds,
                            fill = primitive.fill,
                            iconColors = iconColors,
                            isClassic = isClassic,
                        )
                        val color = resolveStrokeColor(primitive.stroke, iconColors.stroke)
                        if (color != null) {
                            drawCircle(
                                color = color,
                                radius = primitive.r,
                                center = Offset(primitive.cx, primitive.cy),
                                style = strokeStyle,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun resolveStrokeColor(stroke: ForgeStroke, current: Color): Color? = when (stroke) {
    ForgeStroke.CURRENT -> current
    ForgeStroke.LIGHT, ForgeStroke.RING -> current.copy(alpha = 0.60f)
    ForgeStroke.NONE -> null
}

private fun resolveFillColor(fill: ForgeFill, iconColors: ForgeIconColors): Color? = when (fill) {
    ForgeFill.NONE -> null
    ForgeFill.BODY -> iconColors.body
    ForgeFill.NEUTRAL -> iconColors.neutral
    ForgeFill.FIRE -> iconColors.fire
    ForgeFill.STROKE -> iconColors.stroke
}

private fun classicFillBrush(color: Color, bounds: Rect): Brush {
    val top = if (bounds.height > 0f) bounds.top else 0f
    val bottom = if (bounds.height > 0f) bounds.bottom else 72f
    return Brush.verticalGradient(
        0f to lerp(color, Color.Black, 0.08f),
        1f to lerp(color, Color.White, 0.08f),
        startY = top,
        endY = bottom,
    )
}

private fun DrawScope.drawForgeFillPath(
    path: Path,
    bounds: Rect,
    fill: ForgeFill,
    iconColors: ForgeIconColors,
    isClassic: Boolean,
) {
    val color = resolveFillColor(fill, iconColors) ?: return
    if (isClassic && fill != ForgeFill.STROKE) {
        drawPath(path = path, brush = classicFillBrush(color, bounds))
    } else {
        drawPath(path = path, color = color)
    }
}

private fun DrawScope.drawForgeFillCircle(
    center: Offset,
    radius: Float,
    bounds: Rect,
    fill: ForgeFill,
    iconColors: ForgeIconColors,
    isClassic: Boolean,
) {
    val color = resolveFillColor(fill, iconColors) ?: return
    if (isClassic && fill != ForgeFill.STROKE) {
        drawCircle(brush = classicFillBrush(color, bounds), radius = radius, center = center)
    } else {
        drawCircle(color = color, radius = radius, center = center)
    }
}

private fun DrawScope.drawForgeGridDividers(
    lineColor: Color,
    padPx: Float,
) {
    val strokePx = 0.65.dp.toPx()
    val insetPx = 10.dp.toPx()
    val gridW = (size.width - padPx * 2f).coerceAtLeast(0f)
    val gridH = (size.height - padPx * 2f).coerceAtLeast(0f)
    val col1X = padPx + gridW / 3f
    val col2X = padPx + gridW * 2f / 3f
    val row1Y = padPx + gridH / 3f
    val row2Y = padPx + gridH * 2f / 3f

    if (size.height > insetPx * 2f) {
        drawLine(
            color = lineColor,
            start = Offset(col1X, insetPx),
            end = Offset(col1X, size.height - insetPx),
            strokeWidth = strokePx,
        )
        drawLine(
            color = lineColor,
            start = Offset(col2X, insetPx),
            end = Offset(col2X, size.height - insetPx),
            strokeWidth = strokePx,
        )
    }
    if (size.width > insetPx * 2f) {
        drawLine(
            color = lineColor,
            start = Offset(insetPx, row1Y),
            end = Offset(size.width - insetPx, row1Y),
            strokeWidth = strokePx,
        )
        drawLine(
            color = lineColor,
            start = Offset(insetPx, row2Y),
            end = Offset(size.width - insetPx, row2Y),
            strokeWidth = strokePx,
        )
    }
}

private fun DrawScope.drawForgeGridRivets(
    fill: Color,
    light: Color,
    rim: Color,
    padPx: Float,
) {
    val gridW = (size.width - padPx * 2f).coerceAtLeast(0f)
    val gridH = (size.height - padPx * 2f).coerceAtLeast(0f)
    val xs = floatArrayOf(padPx + gridW / 3f, padPx + gridW * 2f / 3f)
    val ys = floatArrayOf(padPx + gridH / 3f, padPx + gridH * 2f / 3f)

    val rivetSize = 5.dp.toPx()
    val half = rivetSize / 2f
    val corner = CornerRadius(1.5.dp.toPx())
    val rimStroke = Stroke(width = 0.6.dp.toPx())
    val hiStroke = 0.7.dp.toPx()

    for (cy in ys) {
        for (cx in xs) {
            val topLeft = Offset(cx - half, cy - half)
            drawRoundRect(
                color = fill,
                topLeft = topLeft,
                size = Size(rivetSize, rivetSize),
                cornerRadius = corner,
            )
            if (light.alpha > 0f) {
                drawLine(
                    color = light,
                    start = Offset(cx - half + 1.dp.toPx(), cy - half + hiStroke),
                    end = Offset(cx + half - 1.dp.toPx(), cy - half + hiStroke),
                    strokeWidth = hiStroke,
                    cap = StrokeCap.Round,
                )
            }
            if (rim.alpha > 0f) {
                drawRoundRect(
                    color = rim,
                    topLeft = topLeft,
                    size = Size(rivetSize, rivetSize),
                    cornerRadius = corner,
                    style = rimStroke,
                )
            }
        }
    }
}

private fun DrawScope.drawSelectedCornerBrackets(
    bracketPath: Path,
    color: Color,
) {
    val inset = 5.dp.toPx()
    val arm = 6.dp.toPx()
    val strokeW = 1.5.dp.toPx()
    val half = strokeW / 2f
    val r = 1.5.dp.toPx()
    val bracketStyle = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)

    bracketPath.reset()
    bracketPath.moveTo(inset + half, inset + arm)
    bracketPath.lineTo(inset + half, inset + half + r)
    bracketPath.quadraticTo(inset + half, inset + half, inset + half + r, inset + half)
    bracketPath.lineTo(inset + arm, inset + half)
    drawPath(path = bracketPath, color = color, style = bracketStyle)

    val right = size.width - inset - half
    val bottom = size.height - inset - half
    bracketPath.reset()
    bracketPath.moveTo(right, size.height - inset - arm)
    bracketPath.lineTo(right, bottom - r)
    bracketPath.quadraticTo(right, bottom, right - r, bottom)
    bracketPath.lineTo(size.width - inset - arm, bottom)
    drawPath(path = bracketPath, color = color, style = bracketStyle)
}

@Composable
private fun ForgeValleyScene(
    palette: ForgeGridPalette,
    bottomRadius: Dp,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier
            .height(64.dp)
            .clip(RoundedCornerShape(bottomStart = bottomRadius, bottomEnd = bottomRadius)),
    ) {
        val sx = size.width / 360f
        val sy = size.height / 110f
        if (sx <= 0f || sy <= 0f) return@Canvas
        val circleFixX = sy / sx
        clipRect {
            withTransform({
                scale(scaleX = sx, scaleY = sy, pivot = Offset.Zero)
                translate(left = 0f, top = -14f)
            }) {
                drawRect(
                    brush = Brush.linearGradient(
                        0f to palette.valleySkyTop,
                        1f to palette.valleySkyBottom,
                        start = Offset.Zero,
                        end = Offset(0f, 124f),
                    ),
                    size = Size(360f, 124f),
                )

                withTransform({
                    scale(scaleX = circleFixX, scaleY = 1f, pivot = Offset(226f, 58f))
                }) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            0f to palette.valleyMoon.copy(alpha = 0.24f),
                            1f to Color.Transparent,
                            center = Offset(226f, 58f),
                            radius = 84f,
                        ),
                        radius = 84f,
                        center = Offset(226f, 58f),
                    )
                    drawCircle(
                        color = palette.valleyMoon,
                        radius = 24f,
                        center = Offset(226f, 58f),
                    )
                }

                val starColor = palette.valleyLine
                drawCircle(color = starColor, radius = 1.1f, center = Offset(162f, 22f))
                drawCircle(color = starColor, radius = 0.6f, center = Offset(173f, 30f))
                drawCircle(color = starColor, radius = 0.9f, center = Offset(266f, 16f))
                drawCircle(color = starColor, radius = 1.2f, center = Offset(310f, 25f))
                drawCircle(color = starColor, radius = 0.9f, center = Offset(86f, 19f))
                drawPath(path = ForgeValleyVectors.starSparkle, color = starColor)

                drawPath(
                    path = ForgeValleyVectors.clouds,
                    color = palette.valleyLine.copy(alpha = 0.65f),
                    style = Stroke(width = 1f),
                )

                drawPath(path = ForgeValleyVectors.farMountain, color = palette.valleyFar)
                drawPath(path = ForgeValleyVectors.midMountain, color = palette.valleyMid)
                drawPath(path = ForgeValleyVectors.nearMountain, color = palette.valleyNear)

                drawPath(
                    path = ForgeValleyVectors.goldRidges,
                    color = palette.valleyLine.copy(alpha = 0.50f),
                    style = Stroke(width = 1f),
                )

                drawPath(path = ForgeValleyVectors.frontMountain, color = palette.valleyFront)

                withTransform({ translate(left = 94f, top = 67f) }) {
                    drawLine(
                        color = palette.valleyLine,
                        start = Offset(0f, -43f),
                        end = Offset(0f, -29f),
                        strokeWidth = 1f,
                    )
                    drawPavilionTier(offsetY = -25f, tierScale = 0.68f, fill = palette.valleyFront, stroke = palette.valleyLine)
                    drawPavilionTier(offsetY = -13f, tierScale = 0.84f, fill = palette.valleyFront, stroke = palette.valleyLine)
                    drawPavilionTier(offsetY = 0f, tierScale = 1f, fill = palette.valleyFront, stroke = palette.valleyLine)
                }

                val firColor = palette.valleyFront
                drawFir(29f, 49f, 1.6f, firColor)
                drawFir(45f, 61f, 1f, firColor)
                drawFir(65f, 51f, 1.4f, firColor)
                drawFir(118f, 58f, 1f, firColor)
                drawFir(131f, 70f, 1f, firColor)
                drawFir(311f, 53f, 1.8f, firColor)
                drawFir(333f, 58f, 1.1f, firColor)
                drawFir(347f, 37f, 1.7f, firColor)

                drawPath(
                    path = ForgeValleyVectors.foregroundContours,
                    color = palette.valleyLine.copy(alpha = 0.65f),
                    style = Stroke(width = 0.8f),
                )
            }
        }
    }
}

private fun DrawScope.drawPavilionTier(
    offsetY: Float,
    tierScale: Float,
    fill: Color,
    stroke: Color,
) {
    withTransform({
        translate(left = 0f, top = offsetY)
        scale(scaleX = tierScale, scaleY = tierScale, pivot = Offset.Zero)
    }) {
        drawPath(path = ForgeValleyVectors.eavesFill, color = fill)
        drawPath(
            path = ForgeValleyVectors.eavesStroke,
            color = stroke,
            style = Stroke(width = 1f),
        )
    }
}

private fun DrawScope.drawFir(tx: Float, ty: Float, firScale: Float, color: Color) {
    withTransform({
        translate(left = tx, top = ty)
        scale(scaleX = firScale, scaleY = firScale, pivot = Offset.Zero)
    }) {
        drawPath(path = ForgeValleyVectors.fir, color = color)
    }
}

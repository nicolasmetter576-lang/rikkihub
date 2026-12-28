package me.rerere.rikkihub.ui.pages.distill

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlin.math.hypot
import me.rerere.rikkihub.R

private val ForgeBgCenter = Color(0xFF1C3333)
private val ForgeBgMid = Color(0xFF132629)
private val ForgeBgEdge = Color(0xFF101E22)
private val ForgeOuterBorder = Color(0xFF484739)
private val ForgeInnerFrameBorder = Color(0x50AA9464)
private val ForgeGridLine = Color(0x5C928367)

private val ForgeStudFill = Color(0xFF927854)
private val ForgeStudBorder = Color(0xFF57452E)
private val ForgeStudOutline = Color(0xFF17262A)

private val ForgeTextDefault = Color(0xFFC9BFAB)
private val ForgeTextSelected = Color(0xFFE2C99F)
private val ForgeIconStrokeDefault = Color(0xFFB49B70)
private val ForgeIconStrokeSelected = Color(0xFFC5A271)
private val ForgeIconStrokeLight = Color(0xFFBEAA87)
private val ForgeIconStrokeRing = Color(0xFF8E7357)

private val ForgeSelectedStart = Color(0xFF50372A)
private val ForgeSelectedEnd = Color(0xFF352522)
private val ForgeSelectedBorder = Color(0xFF9E774E)
private val ForgeSelectedCorner = Color(0xFFC19B67)

private val ForgeJadeStops = arrayOf(
    0f to Color(0xFF81AC9D),
    0.46f to Color(0xFF42766F),
    1f to Color(0xFF1A3A40),
)
private val ForgeBronzeStops = arrayOf(
    0f to Color(0xFFC6AB79),
    0.5f to Color(0xFF8A663F),
    1f to Color(0xFF50392A),
)
private val ForgeFireStops = arrayOf(
    0f to Color(0xFFD9B97E),
    0.42f to Color(0xFFC38246),
    1f to Color(0xFF9D492F),
)

private enum class ForgeFill {
    NONE,
    JADE,
    BRONZE,
    FIRE,
    SOLID,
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
        val solidFill: Color = Color.Unspecified,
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
        val solidFill: Color = Color.Unspecified,
        val stroke: ForgeStroke = ForgeStroke.CURRENT,
    ) : ForgePrimitive {
        val bounds: Rect = Rect(cx - r, cy - r, cx + r, cy + r)
    }
}

private enum class ForgeGridMethod(
    val id: String,
    @StringRes val nameRes: Int,
    @StringRes val descRes: Int,
    val primitives: List<ForgePrimitive>,
) {
    EXTRACT(
        id = "extract",
        nameRes = R.string.distill_forge_grid_method_extract,
        descRes = R.string.distill_forge_grid_desc_extract,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M8 25Q23 25 36 34Q51 25 64 25V55Q48 54 36 62Q24 55 8 55Z",
                fill = ForgeFill.JADE,
            ),
            ForgePrimitive.VectorPath(
                d = "M13 20Q25 21 36 31Q47 21 59 20V49Q49 48 36 57Q23 48 13 49Z",
                fill = ForgeFill.BRONZE,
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
                fill = ForgeFill.JADE,
            ),
            ForgePrimitive.VectorPath(
                d = "M14 53C0 30 18 5 42 11C57 15 54 34 38 34C18 33 11 41 14 53Z",
                fill = ForgeFill.FIRE,
            ),
            ForgePrimitive.VectorCircle(
                cx = 36f,
                cy = 22f,
                r = 4f,
                fill = ForgeFill.SOLID,
                solidFill = Color(0xFF713B2C),
            ),
            ForgePrimitive.VectorCircle(
                cx = 36f,
                cy = 50f,
                r = 4f,
                fill = ForgeFill.SOLID,
                solidFill = Color(0xFF142928),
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
        descRes = R.string.distill_forge_grid_desc_condense,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M9 29L21 15H51L63 29L36 61Z",
                fill = ForgeFill.JADE,
            ),
            ForgePrimitive.VectorPath(
                d = "M9 29h54L36 61Z",
                fill = ForgeFill.BRONZE,
            ),
            ForgePrimitive.VectorPath(
                d = "M24 29l12-14 12 14-12 32Z",
                fill = ForgeFill.JADE,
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
        descRes = R.string.distill_forge_grid_desc_generalize,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M34 36C26 17 7 9 6 17C7 31 10 42 25 40C9 50 15 66 27 56Q33 50 34 36Z",
                fill = ForgeFill.JADE,
            ),
            ForgePrimitive.VectorPath(
                d = "M38 36C46 17 65 9 66 17C65 31 62 42 47 40C63 50 57 66 45 56Q39 50 38 36Z",
                fill = ForgeFill.JADE,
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
        descRes = R.string.distill_forge_grid_desc_heart,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M35 3C39 14 23 15 27 25Q21 23 21 18C13 36 34 40 36 41Q59 32 50 14Q49 20 44 21Q47 12 35 3Z",
                fill = ForgeFill.FIRE,
            ),
            ForgePrimitive.VectorPath(
                d = "M37 18Q38 22 31 28Q28 36 36 38Q47 35 37 18Z",
                fill = ForgeFill.SOLID,
                solidFill = Color(0xFFE2B56D),
                stroke = ForgeStroke.NONE,
            ),
            ForgePrimitive.VectorPath(
                d = "M19 34Q6 21 6 35Q6 42 17 45L17 40Q11 37 12 34L19 39ZM53 34Q66 21 66 35Q66 42 55 45L55 40Q61 37 60 34L53 39ZM23 53l-3 11 8-2 2-7m19-2l3 11-8-2-2-7",
                fill = ForgeFill.BRONZE,
            ),
            ForgePrimitive.VectorPath(
                d = "M17 35C14 55 23 59 36 59C49 59 58 55 55 35Z",
                fill = ForgeFill.JADE,
            ),
            ForgePrimitive.VectorPath(
                d = "M14 31H58V37H14Z",
                fill = ForgeFill.BRONZE,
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
        descRes = R.string.distill_forge_grid_desc_branch,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M29 63Q37 52 32 38Q22 28 23 23Q30 32 35 32L43 15Q40 32 38 38Q43 40 54 31Q50 40 39 44L42 63Z",
                fill = ForgeFill.BRONZE,
            ),
            ForgePrimitive.VectorPath(
                d = "M27 31Q8 33 7 14Q25 13 27 31ZM39 23Q40 6 57 6Q56 21 39 23ZM41 41Q46 25 64 28Q57 46 41 41ZM32 48Q21 35 9 44Q20 57 32 48Z",
                fill = ForgeFill.JADE,
            ),
            ForgePrimitive.VectorPath(
                d = "M20 62h33M27 30L17 22m30-8l-7 8M31 48l-9-2m20-5l12-7",
            ),
        ),
    ),
    FEEDBACK(
        id = "feedback",
        nameRes = R.string.distill_forge_grid_method_feedback,
        descRes = R.string.distill_forge_grid_desc_feedback,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M14 33C17 11 49 7 56 29C45 12 23 22 22 33l7-3-13 14L7 27Z",
                fill = ForgeFill.JADE,
            ),
            ForgePrimitive.VectorPath(
                d = "M30 47l28-34q6-5 6 2Q50 37 37 52Z",
                fill = ForgeFill.BRONZE,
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
        descRes = R.string.distill_forge_grid_desc_compare,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M32 55L36 10L40 55L50 60H22Z",
                fill = ForgeFill.BRONZE,
            ),
            ForgePrimitive.VectorPath(
                d = "M10 19Q23 15 36 19Q49 15 62 19M18 21L7 42m11-21l10 21m26-21L44 42m10-21l11 21",
            ),
            ForgePrimitive.VectorPath(
                d = "M6 42H29Q18 58 6 42Z",
                fill = ForgeFill.JADE,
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
        descRes = R.string.distill_forge_grid_desc_temper,
        primitives = listOf(
            ForgePrimitive.VectorPath(
                d = "M18 48l4-13L46 17l7 7-20 22Z",
                fill = ForgeFill.BRONZE,
            ),
            ForgePrimitive.VectorPath(
                d = "M18 48l31-27M39 15l8-1 11 11-1 8M50 17L60 6l6 6-11 10M57 8l7 7",
            ),
            ForgePrimitive.VectorPath(
                d = "M6 48Q15 43 24 48Q33 53 42 48Q51 43 62 48Q51 64 35 59Q17 56 6 48Z",
                fill = ForgeFill.JADE,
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
internal fun DistillForgeGrid(
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
) {
    val navLabel = stringResource(R.string.distill_forge_grid_nav_label)
    val names = ForgeGridMethod.entries.map { stringResource(it.nameRes) }
    val descs = ForgeGridMethod.entries.map { stringResource(it.descRes) }
    val maxLabelChars = names.maxOf { it.length }
    val isShortCjkLabels = maxLabelChars <= 3
    val fontScale = LocalDensity.current.fontScale

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val availableWidth = if (maxWidth.value.isFinite()) maxWidth else 360.dp
        val outerPadH = if (wide) 6.dp else 5.dp
        val cellWidth = ((availableWidth - outerPadH * 2 - 2.dp) / 3f).coerceAtLeast(64.dp)

        // Wide layout always stacks icon above label; narrow layout uses horizontal icon+label
        // unless labels or accessibility font scaling need full cell width to wrap cleanly.
        val stackVertically = wide ||
            cellWidth < 96.dp ||
            (!isShortCjkLabels && cellWidth < 140.dp) ||
            (fontScale >= 1.45f && cellWidth < 126.dp)

        val iconSize = when {
            wide -> (cellWidth * 0.56f).coerceIn(50.dp, 68.dp)
            stackVertically -> (cellWidth * 0.36f).coerceIn(32.dp, 44.dp)
            else -> (cellWidth * 0.34f).coerceIn(36.dp, 46.dp)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp)),
        ) {
            val gridPadTop = if (wide) 6.dp else 5.dp
            val gridPadBottom = if (wide) 8.dp else 5.dp
            val gridShape = if (wide) {
                RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)
            } else {
                RoundedCornerShape(14.dp)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(gridShape)
                    .semantics {
                        contentDescription = navLabel
                        collectionInfo = CollectionInfo(rowCount = 3, columnCount = 3)
                    }
                    .drawBehind {
                        drawForgeGridBackground(
                            wide = wide,
                            padStart = outerPadH.toPx(),
                            padTop = gridPadTop.toPx(),
                            padEnd = outerPadH.toPx(),
                            padBottom = gridPadBottom.toPx(),
                        )
                    }
                    .drawWithContent {
                        drawContent()
                        drawForgeGridStuds(
                            padStart = outerPadH.toPx(),
                            padTop = gridPadTop.toPx(),
                            padEnd = outerPadH.toPx(),
                            padBottom = gridPadBottom.toPx(),
                        )
                    }
                    .padding(
                        start = outerPadH,
                        top = gridPadTop,
                        end = outerPadH,
                        bottom = gridPadBottom,
                    ),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                for (rowIndex in 0 until 3) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        for (colIndex in 0 until 3) {
                            val idx = rowIndex * 3 + colIndex
                            val item = ForgeGridMethod.entries[idx]
                            val name = names[idx]
                            val desc = descs[idx]
                            val isSelected = item.id == selected
                            val a11yLabel = stringResource(
                                R.string.distill_forge_grid_cell_a11y,
                                name,
                                desc,
                            )

                            ForgeGridCell(
                                item = item,
                                name = name,
                                a11yLabel = a11yLabel,
                                isSelected = isSelected,
                                wide = wide,
                                stackVertically = stackVertically,
                                isShortCjk = isShortCjkLabels,
                                iconSize = iconSize,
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

            if (wide) {
                ForgeValleyScene(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ForgeGridCell(
    item: ForgeGridMethod,
    name: String,
    a11yLabel: String,
    isSelected: Boolean,
    wide: Boolean,
    stackVertically: Boolean,
    isShortCjk: Boolean,
    iconSize: Dp,
    rowIndex: Int,
    colIndex: Int,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cellShape = RoundedCornerShape(8.dp)
    val bracketPath = remember { Path() }
    val textColor = if (isSelected) ForgeTextSelected else ForgeTextDefault
    val strokeColor = if (isSelected) ForgeIconStrokeSelected else ForgeIconStrokeDefault

    val fontSize = when {
        wide && isShortCjk -> 18.sp
        wide -> 16.sp
        isShortCjk -> 16.sp
        else -> 14.5.sp
    }
    val lineHeight = when {
        wide && isShortCjk -> 24.sp
        wide -> 21.sp
        isShortCjk -> 20.sp
        else -> 18.sp
    }
    val letterSpacing = if (isShortCjk) 0.12.em else TextUnit.Unspecified

    val minHeight = when {
        wide -> 96.dp
        stackVertically -> 64.dp
        else -> 52.dp
    }

    Box(
        modifier = modifier
            .padding(1.dp)
            .clip(cellShape)
            .drawBehind {
                if (isSelected) {
                    drawSelectedCellChrome(bracketPath)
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
            .defaultMinSize(minHeight = minHeight)
            .padding(
                horizontal = 4.dp,
                vertical = when {
                    wide -> 14.dp
                    stackVertically -> 6.dp
                    else -> 4.dp
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (stackVertically) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                ForgeRelicIcon(
                    item = item,
                    strokeColor = strokeColor,
                    size = iconSize,
                )
                Spacer(Modifier.height(if (wide) 5.dp else 3.dp))
                Text(
                    text = name,
                    color = textColor,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Serif,
                    letterSpacing = letterSpacing,
                    textAlign = TextAlign.Center,
                    softWrap = true,
                    maxLines = 2,
                    modifier = Modifier
                        .then(if (isShortCjk) Modifier.padding(start = 2.dp) else Modifier)
                        .clearAndSetSemantics {},
                )
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                ForgeRelicIcon(
                    item = item,
                    strokeColor = strokeColor,
                    size = iconSize,
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = name,
                    color = textColor,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Serif,
                    letterSpacing = letterSpacing,
                    textAlign = TextAlign.Center,
                    softWrap = true,
                    maxLines = 2,
                    modifier = Modifier
                        .then(if (isShortCjk) Modifier.padding(start = 1.dp) else Modifier)
                        .clearAndSetSemantics {},
                )
            }
        }
    }
}

@Composable
private fun ForgeRelicIcon(
    item: ForgeGridMethod,
    strokeColor: Color,
    size: Dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val uniformScale = minOf(this.size.width, this.size.height) / 72f
        if (uniformScale <= 0f) return@Canvas
        val strokeStyle = Stroke(
            width = 2.05f,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        scale(scaleX = uniformScale, scaleY = uniformScale, pivot = Offset.Zero) {
            for (primitive in item.primitives) {
                when (primitive) {
                    is ForgePrimitive.VectorPath -> {
                        drawForgeFillPath(primitive.path, primitive.bounds, primitive.fill, primitive.solidFill)
                        val color = resolveStrokeColor(primitive.stroke, strokeColor)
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
                            solidFill = primitive.solidFill,
                        )
                        val color = resolveStrokeColor(primitive.stroke, strokeColor)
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
    ForgeStroke.LIGHT -> ForgeIconStrokeLight
    ForgeStroke.RING -> ForgeIconStrokeRing
    ForgeStroke.NONE -> null
}

private fun makeObjectBoxBrush(bounds: Rect, fill: ForgeFill): Brush? {
    val rect = if (bounds.width > 0f && bounds.height > 0f) bounds else Rect(0f, 0f, 72f, 72f)
    return when (fill) {
        ForgeFill.JADE -> Brush.linearGradient(
            *ForgeJadeStops,
            start = Offset(rect.left, rect.top),
            end = Offset(rect.left + rect.width * 0.75f, rect.bottom),
        )
        ForgeFill.BRONZE -> Brush.linearGradient(
            *ForgeBronzeStops,
            start = Offset(rect.left, rect.top),
            end = Offset(rect.left + rect.width * 0.2f, rect.bottom),
        )
        ForgeFill.FIRE -> Brush.linearGradient(
            *ForgeFireStops,
            start = Offset(rect.left, rect.top),
            end = Offset(rect.left + rect.width * 0.1f, rect.bottom),
        )
        ForgeFill.NONE, ForgeFill.SOLID -> null
    }
}

private fun DrawScope.drawForgeFillPath(
    path: Path,
    bounds: Rect,
    fill: ForgeFill,
    solidFill: Color,
) {
    when (fill) {
        ForgeFill.NONE -> Unit
        ForgeFill.SOLID -> drawPath(path = path, color = solidFill)
        ForgeFill.JADE, ForgeFill.BRONZE, ForgeFill.FIRE -> {
            val brush = makeObjectBoxBrush(bounds, fill) ?: return
            drawPath(path = path, brush = brush)
        }
    }
}

private fun DrawScope.drawForgeFillCircle(
    center: Offset,
    radius: Float,
    bounds: Rect,
    fill: ForgeFill,
    solidFill: Color,
) {
    when (fill) {
        ForgeFill.NONE -> Unit
        ForgeFill.SOLID -> drawCircle(color = solidFill, radius = radius, center = center)
        ForgeFill.JADE, ForgeFill.BRONZE, ForgeFill.FIRE -> {
            val brush = makeObjectBoxBrush(bounds, fill) ?: return
            drawCircle(brush = brush, radius = radius, center = center)
        }
    }
}

private fun DrawScope.drawForgeGridBackground(
    wide: Boolean,
    padStart: Float,
    padTop: Float,
    padEnd: Float,
    padBottom: Float,
) {
    val bgRadius = maxOf(hypot(size.width * 0.5f, size.height * 0.6f), 1f)
    drawRect(
        brush = Brush.radialGradient(
            0f to ForgeBgCenter,
            0.6f to ForgeBgMid,
            1f to ForgeBgEdge,
            center = Offset(size.width * 0.5f, size.height * 0.4f),
            radius = bgRadius,
        ),
    )

    val strokePx = 1.dp.toPx()
    if (!wide) {
        val half = strokePx / 2f
        val r = 14.dp.toPx()
        drawRoundRect(
            color = ForgeOuterBorder,
            topLeft = Offset(half, half),
            size = Size(
                width = (size.width - strokePx).coerceAtLeast(0f),
                height = (size.height - strokePx).coerceAtLeast(0f),
            ),
            cornerRadius = CornerRadius(r, r),
            style = Stroke(width = strokePx),
        )
    }

    // Inner bronze frame & 3x3 hairline dividers
    val frameInset = 5.dp.toPx()
    val frameBottomInset = if (wide) 7.dp.toPx() else 5.dp.toPx()
    val frameLeft = frameInset
    val frameTop = frameInset
    val frameW = (size.width - frameInset * 2f).coerceAtLeast(0f)
    val frameH = (size.height - frameInset - frameBottomInset).coerceAtLeast(0f)
    val frameCorner = 10.dp.toPx()

    val gridW = (size.width - padStart - padEnd).coerceAtLeast(0f)
    val gridH = (size.height - padTop - padBottom).coerceAtLeast(0f)
    val col1X = padStart + gridW / 3f
    val col2X = padStart + gridW * 2f / 3f
    val row1Y = padTop + gridH / 3f
    val row2Y = padTop + gridH * 2f / 3f

    drawLine(
        color = ForgeGridLine,
        start = Offset(col1X, frameTop),
        end = Offset(col1X, frameTop + frameH),
        strokeWidth = strokePx,
    )
    drawLine(
        color = ForgeGridLine,
        start = Offset(col2X, frameTop),
        end = Offset(col2X, frameTop + frameH),
        strokeWidth = strokePx,
    )
    drawLine(
        color = ForgeGridLine,
        start = Offset(frameLeft, row1Y),
        end = Offset(frameLeft + frameW, row1Y),
        strokeWidth = strokePx,
    )
    drawLine(
        color = ForgeGridLine,
        start = Offset(frameLeft, row2Y),
        end = Offset(frameLeft + frameW, row2Y),
        strokeWidth = strokePx,
    )
    drawRoundRect(
        color = ForgeInnerFrameBorder,
        topLeft = Offset(frameLeft + strokePx / 2f, frameTop + strokePx / 2f),
        size = Size(
            width = (frameW - strokePx).coerceAtLeast(0f),
            height = (frameH - strokePx).coerceAtLeast(0f),
        ),
        cornerRadius = CornerRadius(frameCorner, frameCorner),
        style = Stroke(width = strokePx),
    )
}

private fun DrawScope.drawForgeGridStuds(
    padStart: Float,
    padTop: Float,
    padEnd: Float,
    padBottom: Float,
) {
    val gridW = (size.width - padStart - padEnd).coerceAtLeast(0f)
    val gridH = (size.height - padTop - padBottom).coerceAtLeast(0f)
    val xs = floatArrayOf(padStart + gridW / 3f, padStart + gridW * 2f / 3f)
    val ys = floatArrayOf(padTop + gridH / 3f, padTop + gridH * 2f / 3f)

    val outlineSize = 9.dp.toPx()
    val borderSize = 7.dp.toPx()
    val innerSize = 5.dp.toPx()

    for (cy in ys) {
        for (cx in xs) {
            val pivot = Offset(cx, cy)
            rotate(degrees = 45f, pivot = pivot) {
                drawRect(
                    color = ForgeStudOutline,
                    topLeft = Offset(cx - outlineSize / 2f, cy - outlineSize / 2f),
                    size = Size(outlineSize, outlineSize),
                )
                drawRect(
                    color = ForgeStudBorder,
                    topLeft = Offset(cx - borderSize / 2f, cy - borderSize / 2f),
                    size = Size(borderSize, borderSize),
                )
                drawRect(
                    color = ForgeStudFill,
                    topLeft = Offset(cx - innerSize / 2f, cy - innerSize / 2f),
                    size = Size(innerSize, innerSize),
                )
            }
        }
    }
}

private fun DrawScope.drawSelectedCellChrome(bracketPath: Path) {
    // 155deg linear gradient: #50372a -> #352522
    drawRect(
        brush = Brush.linearGradient(
            0f to ForgeSelectedStart,
            1f to ForgeSelectedEnd,
            start = Offset(size.width * 0.29f, 0f),
            end = Offset(size.width * 0.71f, size.height),
        ),
    )

    val borderPx = 1.dp.toPx()
    val halfBorder = borderPx / 2f
    val cornerR = 8.dp.toPx()
    drawRoundRect(
        color = ForgeSelectedBorder,
        topLeft = Offset(halfBorder, halfBorder),
        size = Size(
            width = (size.width - borderPx).coerceAtLeast(0f),
            height = (size.height - borderPx).coerceAtLeast(0f),
        ),
        cornerRadius = CornerRadius(cornerR, cornerR),
        style = Stroke(width = borderPx),
    )

    // Top-left & bottom-right bronze corner brackets
    val inset = 5.dp.toPx()
    val arm = 6.dp.toPx()
    val strokeW = 2.dp.toPx()
    val half = strokeW / 2f
    val r = 2.dp.toPx()
    val bracketStyle = Stroke(width = strokeW, cap = StrokeCap.Butt, join = StrokeJoin.Round)

    bracketPath.reset()
    bracketPath.moveTo(inset + half, inset + arm)
    bracketPath.lineTo(inset + half, inset + half + r)
    bracketPath.quadraticTo(inset + half, inset + half, inset + half + r, inset + half)
    bracketPath.lineTo(inset + arm, inset + half)
    drawPath(path = bracketPath, color = ForgeSelectedCorner, style = bracketStyle)

    val right = size.width - inset - half
    val bottom = size.height - inset - half
    bracketPath.reset()
    bracketPath.moveTo(right, size.height - inset - arm)
    bracketPath.lineTo(right, bottom - r)
    bracketPath.quadraticTo(right, bottom, right - r, bottom)
    bracketPath.lineTo(size.width - inset - arm, bottom)
    drawPath(path = bracketPath, color = ForgeSelectedCorner, style = bracketStyle)
}

@Composable
private fun ForgeValleyScene(modifier: Modifier = Modifier) {
    // Matches the 360x124 valley SVG tucked 13px underneath #nav (visible height 111 units)
    Canvas(
        modifier = modifier
            .aspectRatio(360f / 111f)
            .clip(RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp)),
    ) {
        val s = size.width / 360f
        if (s <= 0f) return@Canvas
        clipRect {
            withTransform({
                scale(scaleX = s, scaleY = s, pivot = Offset.Zero)
                translate(left = 0f, top = -13f)
            }) {
                // Sky gradient (#heaven)
                drawRect(
                    brush = Brush.linearGradient(
                        0f to Color(0xFF122528),
                        0.6f to Color(0xFF274644),
                        1f to Color(0xFFA1A87D),
                        start = Offset.Zero,
                        end = Offset(0f, 124f),
                    ),
                    size = Size(360f, 124f),
                )

                // Moonlight halo & moon disc
                drawCircle(
                    brush = Brush.radialGradient(
                        0f to Color(0xFFBD8C58).copy(alpha = 0.23f),
                        1f to Color(0xFFFFC873).copy(alpha = 0f),
                        center = Offset(226f, 58f),
                        radius = 84f,
                    ),
                    radius = 84f,
                    center = Offset(226f, 58f),
                )
                drawCircle(
                    color = Color(0xFFC79762),
                    radius = 24f,
                    center = Offset(226f, 58f),
                )

                // Stars
                val starColor = Color(0xFFB6986D)
                drawCircle(color = starColor, radius = 1.1f, center = Offset(162f, 22f))
                drawCircle(color = starColor, radius = 0.6f, center = Offset(173f, 30f))
                drawCircle(color = starColor, radius = 0.9f, center = Offset(266f, 16f))
                drawCircle(color = starColor, radius = 1.2f, center = Offset(310f, 25f))
                drawCircle(color = starColor, radius = 0.9f, center = Offset(86f, 19f))
                drawPath(path = ForgeValleyVectors.starSparkle, color = starColor)

                // Clouds
                drawPath(
                    path = ForgeValleyVectors.clouds,
                    color = Color(0xFFB69567).copy(alpha = 0.65f),
                    style = Stroke(width = 1f),
                )

                // Mountain layers
                drawPath(path = ForgeValleyVectors.farMountain, color = Color(0xFF46716B))
                drawPath(path = ForgeValleyVectors.midMountain, color = Color(0xFF295955))
                drawPath(path = ForgeValleyVectors.nearMountain, color = Color(0xFF183E41))

                // Gold ridge highlights & mist lines
                drawPath(
                    path = ForgeValleyVectors.goldRidges,
                    color = Color(0xFFAF915C).copy(alpha = 0.5f),
                    style = Stroke(width = 1f),
                )

                // Foreground ridge
                drawPath(path = ForgeValleyVectors.frontMountain, color = Color(0xFF10292D))

                // Three-tier mountain gate pavilion
                withTransform({ translate(left = 94f, top = 67f) }) {
                    drawLine(
                        color = Color(0xFFDCAB62),
                        start = Offset(0f, -43f),
                        end = Offset(0f, -29f),
                        strokeWidth = 1f,
                    )
                    drawPavilionTier(offsetY = -25f, tierScale = 0.68f)
                    drawPavilionTier(offsetY = -13f, tierScale = 0.84f)
                    drawPavilionTier(offsetY = 0f, tierScale = 1f)
                }

                // Fir trees
                val firColor = Color(0xFF0D2427)
                drawFir(29f, 49f, 1.6f, firColor)
                drawFir(45f, 61f, 1f, firColor)
                drawFir(65f, 51f, 1.4f, firColor)
                drawFir(118f, 58f, 1f, firColor)
                drawFir(131f, 70f, 1f, firColor)
                drawFir(311f, 53f, 1.8f, firColor)
                drawFir(333f, 58f, 1.1f, firColor)
                drawFir(347f, 37f, 1.7f, firColor)

                // Foreground contour lines
                drawPath(
                    path = ForgeValleyVectors.foregroundContours,
                    color = Color(0xFFA38860).copy(alpha = 0.7f),
                    style = Stroke(width = 0.8f),
                )
            }
        }
    }
}

private fun DrawScope.drawPavilionTier(offsetY: Float, tierScale: Float) {
    withTransform({
        translate(left = 0f, top = offsetY)
        scale(scaleX = tierScale, scaleY = tierScale, pivot = Offset.Zero)
    }) {
        drawPath(path = ForgeValleyVectors.eavesFill, color = Color(0xFF0F2629))
        drawPath(
            path = ForgeValleyVectors.eavesStroke,
            color = Color(0xFFDCA156),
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

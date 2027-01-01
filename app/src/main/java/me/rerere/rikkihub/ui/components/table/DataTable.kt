@file:Suppress("unused")

package me.rerere.rikkihub.ui.components.table

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkihub.ui.context.LocalSettings
import kotlin.math.max

/**
 * Computes column widths in pixels using Long intermediates to avoid overflow.
 * - Clamps each column's natural width into `[min[c], max[c]]` BEFORE stretching.
 * - When [stretch] is true and [viewport] is finite and larger than natural sum (> 0),
 *   distributes `(viewport - naturalSum)` proportionally, giving any rounding remainder to the last column.
 * - Never compresses columns when `viewport < naturalSum` (preserves horizontal scroll).
 */
internal fun allocateColumns(
    natural: IntArray,
    min: IntArray,
    max: IntArray,
    viewport: Int,
    stretch: Boolean,
): IntArray {
    val count = natural.size
    if (count == 0) return IntArray(0)
    val widths = IntArray(count) { c ->
        val lo = min.getOrElse(c) { 0 }.coerceAtLeast(0)
        val hi = max.getOrElse(c) { Int.MAX_VALUE }.coerceAtLeast(lo)
        natural[c].coerceIn(lo, hi)
    }
    var naturalSum = 0L
    for (c in 0 until count) {
        naturalSum += widths[c].toLong()
    }
    if (stretch &&
        viewport != Constraints.Infinity &&
        viewport > 0 &&
        naturalSum > 0L &&
        viewport.toLong() > naturalSum
    ) {
        val extra = viewport.toLong() - naturalSum
        var distributed = 0L
        for (c in 0 until count) {
            val add = if (c == count - 1) {
                extra - distributed
            } else {
                (extra * widths[c].toLong()) / naturalSum
            }
            widths[c] = (widths[c].toLong() + add).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            distributed += add
        }
    }
    return widths
}

/**
 * Returns physical X ranges `[left, right)` for each logical column index `0 until colWidths.size`,
 * mirroring from right-to-left when [isRtl] is true so `drawBehind` matches `placeRelative`.
 */
internal fun columnPhysicalRanges(
    colWidths: IntArray,
    totalWidth: Int,
    isRtl: Boolean,
): Array<IntRange> {
    val ranges = Array(colWidths.size) { IntRange.EMPTY }
    if (!isRtl) {
        var x = 0
        for (c in colWidths.indices) {
            val w = colWidths[c]
            ranges[c] = x until (x + w)
            x += w
        }
    } else {
        var right = totalWidth
        for (c in colWidths.indices) {
            val w = colWidths[c]
            val left = right - w
            ranges[c] = left until right
            right = left
        }
    }
    return ranges
}

/**
 * Returns physical X grid line coordinates for vertical borders in LTR or RTL.
 */
internal fun columnPhysicalBoundaries(
    colWidths: IntArray,
    totalWidth: Int,
    isRtl: Boolean,
): IntArray {
    if (colWidths.isEmpty()) return IntArray(0)
    val boundaries = IntArray(colWidths.size + 1)
    if (!isRtl) {
        var x = 0
        boundaries[0] = 0
        for (c in colWidths.indices) {
            x += colWidths[c]
            boundaries[c + 1] = x
        }
    } else {
        var right = totalWidth
        boundaries[0] = right
        for (c in colWidths.indices) {
            right -= colWidths[c]
            boundaries[c + 1] = right
        }
    }
    return boundaries
}

private class TableLayoutMetrics {
    var colWidths: IntArray = IntArray(0)
    var headerHeight: Int = 0
    var rowHeights: IntArray = IntArray(0)
    var tableWidth: Int = 0
    var layoutWidth: Int = 0
    var totalHeight: Int = 0
}

/**
 * DataTable（单次组合 + 单次测量 + 横向滚动 + 行内等高）
 * - 每个单元格只组合一次、测量一次（`minHeight = 0, maxHeight = Infinity`），兼容 Lookahead
 * - 高度自适应内容（不提供纵向滚动）
 * - 宽度可超出视口，外层内置 horizontalScroll
 * - 父级 `drawBehind` 绘制表头/斑马纹与网格线，严格按 LTR/RTL 物理列边界镜像
 */
@Composable
fun DataTable(
    headers: List<@Composable () -> Unit>,
    rows: List<List<@Composable () -> Unit>>,
    modifier: Modifier = Modifier,
    cellPadding: Dp = 4.dp,
    cellBorder: BorderStroke? = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
    headerBackground: Color = MaterialTheme.colorScheme.surfaceVariant,
    zebraStriping: Boolean = false,
    columnMinWidths: List<Dp> = emptyList(),
    columnMaxWidths: List<Dp> = emptyList(),
    cellAlignment: Alignment = Alignment.CenterStart,
    /** 按列覆盖 [cellAlignment]（如 Markdown 表格的 `:-:` / `--:`）；缺省项用 [cellAlignment]。 */
    columnAlignments: List<Alignment> = emptyList(),
    outerBorder: BorderStroke? = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    shape: Shape = MaterialTheme.shapes.small,
    stretchToFillWidth: Boolean = true,
    /** 可选自然宽度提示（表头 `row = -1`，数据行 `row = 0..rows.lastIndex`）；含 `SubcomposeLayout` 的复杂单元格必须传非空值以跳过 `maxIntrinsicWidth`。 */
    cellWidthHint: ((row: Int, col: Int) -> Dp?)? = null,
) {
    val hScroll = rememberScrollState()
    val surfaceContainer = MaterialTheme.colorScheme.surfaceContainer
    val metrics = remember { TableLayoutMetrics() }

    BoxWithConstraints(
        modifier = modifier
            .clip(shape)
            .then(
                if (outerBorder != null) Modifier.border(outerBorder, shape) else Modifier
            )
    ) {
        val viewportMaxWidth = constraints.maxWidth
        val columnCount = max(headers.size, rows.maxOfOrNull { it.size } ?: 0)
        val rowCount = rows.size
        val hasHeader = headers.isNotEmpty()

        Box(modifier = Modifier.horizontalScroll(hScroll)) {
            Layout(
                modifier = Modifier.drawBehind {
                    val colWidths = metrics.colWidths
                    val totalW = metrics.tableWidth
                    val layoutW = metrics.layoutWidth
                    val totalH = metrics.totalHeight
                    if (colWidths.isEmpty() || totalW <= 0 || totalH <= 0) return@drawBehind
                    val isRtl = layoutDirection == LayoutDirection.Rtl
                    val bgLeft = if (isRtl) (layoutW - totalW).toFloat() else 0f
                    val bgWidth = totalW.toFloat()

                    val headerH = metrics.headerHeight
                    if (headerH > 0 && headerBackground != Color.Transparent) {
                        drawRect(
                            color = headerBackground,
                            topLeft = Offset(bgLeft, 0f),
                            size = Size(bgWidth, headerH.toFloat()),
                        )
                    }

                    val rowHeights = metrics.rowHeights
                    if (zebraStriping) {
                        var y = headerH
                        for (r in rowHeights.indices) {
                            val h = rowHeights[r]
                            if (r % 2 == 1 && h > 0) {
                                drawRect(
                                    color = surfaceContainer,
                                    topLeft = Offset(bgLeft, y.toFloat()),
                                    size = Size(bgWidth, h.toFloat()),
                                )
                            }
                            y += h
                        }
                    }

                    if (cellBorder != null) {
                        val strokePx = cellBorder.width.toPx().coerceAtLeast(1f)
                        val half = strokePx / 2f
                        val xStart = bgLeft
                        val xEnd = bgLeft + bgWidth
                        val maxY = totalH.toFloat()
                        fun drawHLine(yPx: Int) {
                            val yPos = yPx.toFloat().coerceIn(half, (maxY - half).coerceAtLeast(half))
                            drawLine(
                                brush = cellBorder.brush,
                                start = Offset(xStart, yPos),
                                end = Offset(xEnd, yPos),
                                strokeWidth = strokePx,
                            )
                        }
                        drawHLine(0)
                        var hy = headerH
                        if (headerH > 0) drawHLine(hy)
                        for (r in rowHeights.indices) {
                            hy += rowHeights[r]
                            drawHLine(hy)
                        }
                        val boundaries = columnPhysicalBoundaries(colWidths, layoutW, isRtl)
                        val minX = xStart + half
                        val maxX = (xEnd - half).coerceAtLeast(minX)
                        for (b in boundaries) {
                            val xPos = b.toFloat().coerceIn(minX, maxX)
                            drawLine(
                                brush = cellBorder.brush,
                                start = Offset(xPos, 0f),
                                end = Offset(xPos, maxY),
                                strokeWidth = strokePx,
                            )
                        }
                    }
                },
                content = {
                    if (columnCount > 0) {
                        if (hasHeader) {
                            for (c in 0 until columnCount) {
                                key(-1, c) {
                                    Box(modifier = Modifier.padding(cellPadding)) {
                                        headers.getOrNull(c)?.invoke()
                                    }
                                }
                            }
                        }
                        for (r in 0 until rowCount) {
                            val row = rows[r]
                            for (c in 0 until columnCount) {
                                key(r, c) {
                                    Box(modifier = Modifier.padding(cellPadding)) {
                                        row.getOrNull(c)?.invoke()
                                    }
                                }
                            }
                        }
                    }
                },
            ) { measurables, constraints ->
                if (columnCount == 0) {
                    metrics.colWidths = IntArray(0)
                    metrics.headerHeight = 0
                    metrics.rowHeights = IntArray(0)
                    metrics.tableWidth = 0
                    metrics.layoutWidth = constraints.minWidth
                    metrics.totalHeight = constraints.minHeight
                    return@Layout layout(constraints.minWidth, constraints.minHeight) {}
                }

                val headerSlots = if (hasHeader) columnCount else 0
                val minWidthsPx = IntArray(columnCount) { c -> columnMinWidths.getOrNull(c)?.roundToPx() ?: 0 }
                val maxWidthsPx = IntArray(columnCount) { c -> columnMaxWidths.getOrNull(c)?.roundToPx() ?: Int.MAX_VALUE }
                val naturalWidths = IntArray(columnCount)

                // Estimate natural width per column without measuring children twice.
                if (hasHeader) {
                    for (c in 0 until columnCount) {
                        val hint = cellWidthHint?.invoke(-1, c)
                        val w = if (hint != null) {
                            hint.roundToPx().coerceAtLeast(0)
                        } else {
                            measurables[c].maxIntrinsicWidth(Constraints.Infinity).coerceAtLeast(0)
                        }
                        if (w > naturalWidths[c]) naturalWidths[c] = w
                    }
                }
                for (r in 0 until rowCount) {
                    val base = headerSlots + r * columnCount
                    for (c in 0 until columnCount) {
                        val hint = cellWidthHint?.invoke(r, c)
                        val w = if (hint != null) {
                            hint.roundToPx().coerceAtLeast(0)
                        } else {
                            measurables[base + c].maxIntrinsicWidth(Constraints.Infinity).coerceAtLeast(0)
                        }
                        if (w > naturalWidths[c]) naturalWidths[c] = w
                    }
                }

                val colWidths = allocateColumns(
                    natural = naturalWidths,
                    min = minWidthsPx,
                    max = maxWidthsPx,
                    viewport = viewportMaxWidth,
                    stretch = stretchToFillWidth,
                )

                // Single measure pass per cell: fixed column max width, minHeight = 0, maxHeight = Infinity.
                val headerPlaceables = if (hasHeader) {
                    Array(columnCount) { c ->
                        val w = colWidths[c].coerceAtLeast(0)
                        measurables[c].measure(
                            Constraints(
                                minWidth = 0,
                                maxWidth = w,
                                minHeight = 0,
                                maxHeight = Constraints.Infinity,
                            )
                        )
                    }
                } else {
                    emptyArray()
                }
                var headerHeight = 0
                for (c in headerPlaceables.indices) {
                    headerHeight = max(headerHeight, headerPlaceables[c].height)
                }

                val bodyPlaceables = Array(rowCount * columnCount) { idx ->
                    val c = idx % columnCount
                    val w = colWidths[c].coerceAtLeast(0)
                    measurables[headerSlots + idx].measure(
                        Constraints(
                            minWidth = 0,
                            maxWidth = w,
                            minHeight = 0,
                            maxHeight = Constraints.Infinity,
                        )
                    )
                }

                val rowHeights = IntArray(rowCount) { r ->
                    var h = 0
                    val base = r * columnCount
                    for (c in 0 until columnCount) {
                        h = max(h, bodyPlaceables[base + c].height)
                    }
                    h
                }

                var tableWidthLong = 0L
                for (w in colWidths) tableWidthLong += w.toLong()
                val tableWidth = tableWidthLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

                var tableHeightLong = headerHeight.toLong()
                for (h in rowHeights) tableHeightLong += h.toLong()
                val tableHeight = tableHeightLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

                val finalWidth = tableWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
                val finalHeight = tableHeight.coerceIn(constraints.minHeight, constraints.maxHeight)

                metrics.colWidths = colWidths
                metrics.headerHeight = headerHeight
                metrics.rowHeights = rowHeights
                metrics.tableWidth = tableWidth
                metrics.layoutWidth = finalWidth
                metrics.totalHeight = tableHeight

                layout(finalWidth, finalHeight) {
                    if (hasHeader) {
                        var x = 0
                        for (c in 0 until columnCount) {
                            val p = headerPlaceables[c]
                            val align = columnAlignments.getOrElse(c) { cellAlignment }
                            val offset = align.align(
                                size = IntSize(p.width, p.height),
                                space = IntSize(colWidths[c], headerHeight),
                                layoutDirection = LayoutDirection.Ltr,
                            )
                            p.placeRelative(x + offset.x, offset.y)
                            x += colWidths[c]
                        }
                    }
                    var y = headerHeight
                    for (r in 0 until rowCount) {
                        var x = 0
                        val rowH = rowHeights[r]
                        val base = r * columnCount
                        for (c in 0 until columnCount) {
                            val p = bodyPlaceables[base + c]
                            val align = columnAlignments.getOrElse(c) { cellAlignment }
                            val offset = align.align(
                                size = IntSize(p.width, p.height),
                                space = IntSize(colWidths[c], rowH),
                                layoutDirection = LayoutDirection.Ltr,
                            )
                            p.placeRelative(x + offset.x, y + offset.y)
                            x += colWidths[c]
                        }
                        y += rowH
                    }
                }
            }
        }
    }
}

// -------------------- 示例 --------------------
@Preview(showBackground = true)
@Composable
private fun DataTablePreview() {
    CompositionLocalProvider(LocalSettings provides Settings()) {
        Surface {
            val headers = listOf<@Composable () -> Unit>(
                { Text("Semester", style = MaterialTheme.typography.labelLarge) },
                { Text("Attendance", style = MaterialTheme.typography.labelLarge) },
                { Text("Notes / Example", style = MaterialTheme.typography.labelLarge) },
            )

            val rows = listOf<List<@Composable () -> Unit>>(
                listOf<@Composable () -> Unit>(
                    { Text("Fall 2024") },
                    { Text("Excellent", style = MaterialTheme.typography.bodyMedium) },
                    { Text("x² + y² = 1") },
                ),
                listOf(
                    { Text("Fall 2024") },
                    { Text("Good", style = MaterialTheme.typography.bodyMedium) },
                    { Text("∑ k = n(n+1)/2", maxLines = 2, overflow = TextOverflow.Ellipsis) },
                ),
                listOf(
                    { Text("Fall 2024") },
                    { Text("Fair", style = MaterialTheme.typography.bodyMedium) },
                    { MarkdownBlock("这行更高会把整行拉齐! 这是一个很长的文本用来测试换行功能!  \n>haha") },
                ),
            )

            DataTable(
                headers = headers,
                rows = rows,
                columnMinWidths = listOf(60.dp, 100.dp, 80.dp),
                columnMaxWidths = listOf(120.dp, 100.dp, 200.dp),
                zebraStriping = false,
                cellWidthHint = { r, c -> if (r == 2 && c == 2) 200.dp else null },
            )
        }
    }
}

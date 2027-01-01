package me.rerere.rikkihub.ui.components.richtext

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import kotlin.uuid.Uuid

private const val ANCHOR_TAG = "rikkihub.text-anchor"
private const val SOURCE_TAG = "rikkihub.text-source"

/** 正文里的一段文字。[block] 是所在文字块在消息里的路径，[start] 是块内显示文字的偏移。 */
@Serializable
internal data class TextSpan(val block: List<Int>, val start: Int, val text: String) : Comparable<TextSpan> {
    val end get() = start + text.length

    override fun compareTo(other: TextSpan): Int {
        block.zip(other.block).forEach { (a, b) -> if (a != b) return a.compareTo(b) }
        return compareValuesBy(this, other, { it.block.size }, { it.start }, { it.end })
    }
}

/** 一条消息里要标出来的文字。[active] 是正在批注或翻译的那一处，会滚到看得见的位置。 */
@Stable
internal class BodyMarks(
    val message: Uuid,
    val notes: Map<Uuid, List<TextSpan>>,
    val active: List<TextSpan>,
    val viewport: () -> Int,
    val onOpen: (Uuid) -> Unit,
)

internal val LocalBodyMarks = compositionLocalOf<BodyMarks?> { null }

/** 当前文字块的路径前缀，为 null 时正文不带位置标记。 */
internal val LocalTextPath = compositionLocalOf<List<Int>?> { null }

@Composable
internal fun TextPath(vararg position: Int, content: @Composable () -> Unit) {
    val parent = LocalTextPath.current
    if (parent == null) content()
    else CompositionLocalProvider(LocalTextPath provides parent + position.toList(), content = content)
}

/**
 * 官方的 SelectionState 只给选中的文字，不给位置，但会保留文字上的标记。
 * 每个标记覆盖一段互不重复的字，选区从其中哪个字开始都能算出准确偏移。
 */
internal fun AnnotatedString.withAnchors(block: List<Int>): AnnotatedString {
    if (text.isEmpty()) return this
    val path = block.joinToString(".")
    return AnnotatedString.Builder(this).apply {
        val seen = HashSet<Char>()
        var start = 0
        for (index in 0..text.length) {
            if (index < text.length && seen.add(text[index])) continue
            addStringAnnotation(ANCHOR_TAG, "$path@$start@${text.substring(start, index)}", start, index)
            if (index == text.length) break
            start = index
            seen.clear()
            seen.add(text[index])
        }
    }.toAnnotatedString()
}

/** 选中的片段在正文里的位置，没有标记时为 null。 */
internal fun AnnotatedString.anchoredSpan(): TextSpan? {
    if (text.isEmpty()) return null
    val (path, start, run) = getStringAnnotations(ANCHOR_TAG, 0, 1).firstOrNull()?.item?.split('@', limit = 3) ?: return null
    return TextSpan(path.split('.').map(String::toInt), start.toInt() + run.indexOf(text[0]), text)
}

/** 给公式这类画出来的内容记下原文，选中后引用和翻译用原文。 */
internal fun AnnotatedString.Builder.withSource(source: String, content: AnnotatedString.Builder.() -> Unit) {
    pushStringAnnotation(SOURCE_TAG, source)
    content()
    pop()
}

internal fun AnnotatedString.sourceText(): String {
    val drawn = getStringAnnotations(SOURCE_TAG, 0, length)
    if (drawn.isEmpty()) return text
    return buildString {
        var at = 0
        drawn.sortedBy { it.start }.forEach {
            append(this@sourceText.text, at, it.start)
            append(it.item)
            at = it.end
        }
        append(this@sourceText.text, at, this@sourceText.length)
    }
}

internal val NoOpTextLayout: (TextLayoutResult) -> Unit = {}

internal class TextBlock(
    val text: AnnotatedString,
    val modifier: Modifier,
    val onTextLayoutCallback: ((TextLayoutResult) -> Unit)? = null,
) {
    /**
     * Material3 `Text(AnnotatedString, ...)` requires a non-nullable `(TextLayoutResult) -> Unit`.
     * When no marks target this block, [onTextLayoutCallback] is `null` and [onTextLayout] returns
     * the shared stateless [NoOpTextLayout] singleton without allocating state or retaining any
     * [TextLayoutResult]. When a mark appears, switching from [NoOpTextLayout] to a real lambda
     * triggers `TextAnnotatedStringNode.updateCallbacks` -> `invalidateMeasurement()` automatically.
     */
    val onTextLayout: (TextLayoutResult) -> Unit
        get() = onTextLayoutCallback ?: NoOpTextLayout
}

private class PlacedMark(val start: Int, val end: Int, val note: Uuid?)

/** 给一块正文加上位置标记和批注底色。底色画在文字后面，改批注不会重排文字。 */
@Composable
internal fun rememberTextBlock(text: AnnotatedString, vararg position: Int): TextBlock {
    val parent = LocalTextPath.current
    val positionList = position.toList()
    val block = remember(parent, positionList) { parent?.plus(positionList) }
    val anchored = remember(text, block) { if (block == null) text else text.withAnchors(block) }
    val marks = LocalBodyMarks.current
    if (marks == null || block == null) {
        return remember(anchored) { TextBlock(anchored, Modifier, null) }
    }
    val placed = remember(marks, block, text) {
        fun place(spans: List<TextSpan>, note: Uuid?) = spans
            .filter { it.block == block && text.text.startsWith(it.text, it.start) }
            .map { PlacedMark(it.start, it.end, note) }
        marks.notes.flatMap { (id, spans) -> place(spans, id) } + place(marks.active, null)
    }
    if (placed.isEmpty()) {
        return remember(anchored) { TextBlock(anchored, Modifier, null) }
    }
    var layout by remember(block, anchored) { mutableStateOf<TextLayoutResult?>(null) }
    val color = LocalReadingColors.current?.link ?: MaterialTheme.colorScheme.primary
    val highlight = Modifier
        .drawBehind { layout?.let { result -> placed.forEach { drawMark(result, it, color) } } }
        .pointerInput(marks, placed) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() }
                    ?: return@awaitEachGesture
                val result = layout ?: return@awaitEachGesture
                val hit = placed.filter { it.note != null && result.covers(it, up.position) }.minByOrNull { it.end - it.start }
                hit?.note?.let {
                    up.consume()
                    marks.onOpen(it)
                }
            }
        }
        .then(revealActive(marks, placed.firstOrNull { it.note == null }, layout))
    val onLayout = remember(block, anchored) { { result: TextLayoutResult -> layout = result } }
    return TextBlock(anchored, highlight, onLayout)
}

@Composable
private fun revealActive(marks: BodyMarks, active: PlacedMark?, layout: TextLayoutResult?): Modifier {
    if (active == null || layout == null || marks.active.first().start != active.start) return Modifier
    val requester = remember { BringIntoViewRequester() }
    val room = with(LocalDensity.current) { 160.dp.toPx() }
    LaunchedEffect(active, layout) {
        // 底部的卡片和键盘会改变可视高度，等它稳定后再滚
        snapshotFlow { marks.viewport() }.collectLatest {
            delay(60)
            val bounds = layout.markBounds(active) ?: return@collectLatest
            requester.bringIntoView(bounds.copy(bottom = minOf(bounds.bottom, bounds.top + room)))
        }
    }
    return Modifier.bringIntoViewRequester(requester)
}

private fun TextLayoutResult.markBounds(mark: PlacedMark): Rect? =
    if (mark.end > layoutInput.text.length) null else getPathForRange(mark.start, mark.end).getBounds()

private fun TextLayoutResult.covers(mark: PlacedMark, position: Offset): Boolean {
    if (mark.end > layoutInput.text.length) return false
    val line = getLineForVerticalPosition(position.y)
    if (line !in getLineForOffset(mark.start)..getLineForOffset(mark.end)) return false
    return getOffsetForPosition(position) in mark.start..mark.end && position.x <= getLineRight(line)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMark(layout: TextLayoutResult, mark: PlacedMark, color: Color) {
    if (mark.end > layout.layoutInput.text.length) return
    for (line in layout.getLineForOffset(mark.start)..layout.getLineForOffset(mark.end)) {
        val from = maxOf(mark.start, layout.getLineStart(line))
        val to = minOf(mark.end, layout.getLineEnd(line, visibleEnd = true))
        if (from >= to) continue
        val first = layout.getBoundingBox(from)
        val last = layout.getBoundingBox(to - 1)
        val left = minOf(first.left, last.left)
        val width = maxOf(first.right, last.right) - left
        val top = layout.getLineTop(line)
        val bottom = layout.getLineBottom(line)
        drawRect(color, Offset(left, top), Size(width, bottom - top), alpha = if (mark.note == null) .28f else .13f)
        drawRect(color, Offset(left, bottom - 1.5.dp.toPx()), Size(width, 1.5.dp.toPx()))
    }
}

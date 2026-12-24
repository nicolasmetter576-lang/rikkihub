package me.rerere.rikkihub.ui.components.ui

import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.TextRange
import java.text.BreakIterator

/** 单条物理行超过这个长度，原生排版的内存会随长度急剧上涨。 */
internal const val LONG_LINE_CHARS = 16_384
private const val SEGMENT_CHARS = 4_096
private const val CUT_LOOKBACK = 128
private const val CUT_LOOKAHEAD = 32

/**
 * 把超长物理行切成多个 Compose 排版段，返回首尾相接、覆盖全文的范围；没有超长行时返回空。
 * 只在超长行内部下刀，不在换行处分段：段尾的换行会让 StaticLayout 多排一个空行。
 */
internal fun longLineParagraphs(text: CharSequence): List<TextRange> {
    if (text.length <= LONG_LINE_CHARS) return emptyList()
    val bounds = mutableListOf(0)
    var graphemes: BreakIterator? = null
    var lineStart = 0
    for (index in 0..text.length) {
        if (index < text.length && text[index] != '\n') continue
        if (index - lineStart > LONG_LINE_CHARS) {
            val iterator = graphemes ?: BreakIterator.getCharacterInstance().also { graphemes = it }
            var cut = lineStart
            // 末段最长 1.5 段，切点因此总离行尾很远，不会落进 CRLF
            while (index - cut > SEGMENT_CHARS * 3 / 2) {
                cut = cutNear(text, cut + SEGMENT_CHARS, iterator)
                bounds += cut
            }
        }
        lineStart = index + 1
    }
    if (bounds.size == 1) return emptyList()
    bounds += text.length
    return bounds.zipWithNext(::TextRange)
}

private fun cutNear(text: CharSequence, target: Int, graphemes: BreakIterator): Int {
    val from = target - CUT_LOOKBACK
    val window = text.subSequence(from, target + CUT_LOOKAHEAD).toString()
    graphemes.setText(window)
    for (offset in CUT_LOOKBACK downTo 1) {
        if (window[offset - 1].isWhitespace() && graphemes.isBoundary(offset)) return from + offset
    }
    if (graphemes.isBoundary(CUT_LOOKBACK)) return target
    val previous = graphemes.preceding(CUT_LOOKBACK)
    if (previous > 0) return from + previous
    // 单个字素比回看窗口还长，只保证不拆代理对
    return if (Character.isSurrogatePair(text[target - 1], text[target])) target - 1 else target
}

internal fun AnnotatedString.withLongLineParagraphs(): AnnotatedString {
    val paragraphs = longLineParagraphs(text)
    if (paragraphs.isEmpty()) return this
    return AnnotatedString.Builder(this).apply {
        paragraphs.forEach { addStyle(ParagraphStyle(), it.start, it.end) }
    }.toAnnotatedString()
}

@Composable
internal fun rememberLongLineText(text: String): AnnotatedString =
    remember(text) { AnnotatedString(text).withLongLineParagraphs() }

internal fun TextFieldBuffer.addLongLineParagraphs() {
    longLineParagraphs(asCharSequence()).forEach { addStyle(ParagraphStyle(), it.start, it.end) }
}

/** 只加排版段，不改文字和选区坐标；固定一个实例，免得输入法会话重启。 */
internal val LongLineOutput = OutputTransformation { addLongLineParagraphs() }

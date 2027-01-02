package me.rerere.rikkihub.ui.components.richtext

import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import me.rerere.rikkihub.R
import kotlin.uuid.Uuid

private const val MAX_SENTENCE = 600
private const val MAX_NEIGHBORS = 200
private val LIST_MARKER = Regex("""([•◦▪]|\d+[.)])\s*""")

/** 从消息正文里选中的文字。 */
internal class SelectedText(
    /** 批注要归到哪条消息，正文不能批注时为 null。 */
    val message: Uuid?,
    /** 没有位置标记的地方为空，照样能引用和翻译，只是标不出来。 */
    val spans: List<TextSpan>,
    val text: String,
    /** 只选了一个词或半句时，所在的整句。 */
    val sentence: String?,
    /** 同样的字在正文里不止一处时，所在的整句或表格里的整行，选中的字加粗。 */
    val context: String?,
)

/** 选字菜单里多出来的操作。 */
@Stable
internal class SelectionActions(
    val marks: @Composable (Uuid) -> BodyMarks,
    val translate: (SelectedText) -> Unit,
    /** 正在编辑旧消息时为 null。 */
    val annotate: ((SelectedText) -> Unit)?,
    val onSelectingChange: (Any, Boolean) -> Unit = { _, _ -> },
    val hasMarks: ((Uuid) -> Boolean)? = null,
)

internal val LocalSelectionActions = compositionLocalOf<SelectionActions?> { null }

private object TranslateMenuKey
private object AnnotateMenuKey

/** 消息正文的选字容器，在系统菜单后面加上翻译和批注。 */
@Composable
internal fun MessageSelectionContainer(content: @Composable () -> Unit) {
    val actions = LocalSelectionActions.current
    if (actions == null) {
        SelectionContainer(content = content)
        return
    }
    val message = LocalBodyMarks.current?.message
    val state = rememberSelectionState()
    val hasSelection by remember(state) { derivedStateOf { state.selectedTexts.isNotEmpty() } }
    DisposableEffect(actions, state, hasSelection) {
        if (hasSelection) {
            actions.onSelectingChange(state, true)
            onDispose { actions.onSelectingChange(state, false) }
        } else {
            onDispose {}
        }
    }
    val translate = stringResource(R.string.translate)
    val annotate = stringResource(R.string.reply_note)
    SelectionContainer(
        state = state,
        modifier = Modifier.appendTextContextMenuComponents {
            if (state.selectedTexts.all { it.text.isBlank() }) return@appendTextContextMenuComponents
            fun choose(action: (SelectedText) -> Unit) {
                val selected = state.capture(message)
                state.clear()
                if (selected != null) action(selected)
            }
            item(key = TranslateMenuKey, label = translate) {
                choose(actions.translate)
                close()
            }
            val add = actions.annotate
            if (add != null && message != null) item(key = AnnotateMenuKey, label = annotate) {
                choose(add)
                close()
            }
        },
        content = content,
    )
}

private fun SelectionState.capture(message: Uuid?): SelectedText? {
    val fragments = selectedTexts.filter { it.text.isNotEmpty() }
    val text = fragments.joinedText()
    if (text.isEmpty()) return null
    val spans = fragments.mapNotNull { it.anchoredSpan()?.trimmed() }
    val whole = getSelectableTexts()
    val span = spans.singleOrNull().takeIf { fragments.size == 1 }
    val matches = if (fragments.size == 1) whole.sumOf { findMatches(it, text).size } else 0
    val home = when {
        fragments.size != 1 -> null
        span != null -> whole.find { it.anchoredSpan()?.block == span.block }
        matches == 1 -> whole.find { text in it }
        else -> null
    }?.text
    val at = if (home == null) -1 else span?.start ?: home.indexOf(text)
    val sentence = if (home == null || at < 0) null else sentenceAround(home, at, at + text.length)
    return SelectedText(
        message = message,
        spans = spans,
        text = text,
        sentence = sentence?.let { home!!.substring(it.first, it.last + 1) },
        context = when {
            matches <= 1 || home == null -> null
            sentence != null ->
                home.substring(sentence.first, at) + "**" + text + "**" + home.substring(at + text.length, sentence.last + 1)
            span != null && home.trim() == text -> whole.neighborsOf(span.block)
            else -> null
        },
    )
}

/** 选的就是一整格时，用同一行的其他格子说明是哪一处。 */
private fun List<AnnotatedString>.neighborsOf(block: List<Int>): String? {
    val blocks = mapNotNull { text -> text.anchoredSpan()?.let { it.block to text.text.trim() } }
    val near = (block.size - 1 downTo 1).firstNotNullOfOrNull { depth ->
        blocks.filter { it.first.take(depth) == block.take(depth) }.takeIf { it.size > 1 }
    }
    return near?.joinToString(" | ") { (path, text) -> if (path == block) "**$text**" else text }
        ?.takeIf { it.length <= MAX_NEIGHBORS }
}

private fun findMatches(text: AnnotatedString, query: String) = findMatches(text.text, query)

private fun TextSpan.trimmed(): TextSpan? {
    val kept = text.trim()
    return if (kept.isEmpty()) null else copy(start = start + text.indexOf(kept), text = kept)
}

/** 段落之间换行，列表的圆点和序号跟在自己那一条前面。 */
private fun List<AnnotatedString>.joinedText(): String = buildString {
    var marker = false
    for (fragment in this@joinedText) {
        if (isNotEmpty() && !marker) append('\n')
        append(fragment.sourceText().replace("\u200B", ""))
        marker = LIST_MARKER.matches(fragment.text)
    }
}.trim()

/** 选区所在的整句。选的就是整句、跨句，或者句子太长时返回 null。 */
private fun sentenceAround(text: String, start: Int, end: Int): IntRange? {
    fun ends(at: Int) = text[at] in "。！？；!?\n" || text[at] == '.' && (at + 1 == text.length || text[at + 1].isWhitespace())
    if ((start until end - 1).any(::ends)) return null
    var from = start
    while (from > 0 && !ends(from - 1)) from--
    var to = end
    while (to < text.length && !ends(to - 1)) to++
    while (from < start && text[from].isWhitespace()) from++
    while (to > end && text[to - 1].isWhitespace()) to--
    return (from until to).takeIf { to - from in end - start + 2..MAX_SENTENCE }
}

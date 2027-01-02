package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.flow.first
import me.rerere.rikkihub.data.model.QuickMessage
import me.rerere.rikkihub.ui.components.richtext.BodyMarks
import me.rerere.rikkihub.ui.components.richtext.SelectedText
import me.rerere.rikkihub.ui.components.richtext.TextSpan
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.hooks.ReplyNote
import kotlin.uuid.Uuid

/** 选字之后在底部打开的卡片，打开时代替输入栏。 */
internal sealed interface ReplyCard {
    val message: Uuid?
    val spans: List<TextSpan>

    /** [original] 是改之前的批注，新写的批注为 null。 */
    class Note(val draft: ReplyNote, val original: ReplyNote?) : ReplyCard {
        val field = TextFieldState(draft.note, TextRange(draft.note.length))
        override val message get() = draft.message
        override val spans get() = draft.spans
    }

    class Translation(val selected: SelectedText) : ReplyCard {
        override val message get() = selected.message
        override val spans get() = selected.spans
    }
}

/** 读回复时的批注和就地翻译。批注存在 [input] 里，跟着草稿一起保存。 */
@Stable
internal class ReplySelection(
    val input: ChatInputState,
    private val list: LazyListState,
    private val scrollTo: (index: Int, offset: Int) -> Unit,
) {
    var card by mutableStateOf<ReplyCard?>(null)
        private set
    /** 从批注列表跳回原文时短暂标出来的那一条。 */
    var located by mutableStateOf<ReplyNote?>(null)
    private var returnTo: Pair<Int, Int>? = null
    /** 批注卡弹出的键盘还没收完。这期间由卡片自己决定正文滚到哪里。 */
    var ownsKeyboard by mutableStateOf(false)
        private set

    fun translate(selected: SelectedText) = open(ReplyCard.Translation(selected))

    fun annotate(selected: SelectedText, row: Int) {
        val message = selected.message ?: return
        open(ReplyCard.Note(ReplyNote(message, row, selected.spans, selected.text, selected.context, note = ""), original = null))
    }

    fun edit(id: Uuid) {
        sync()
        val note = input.notes.find { it.id == id } ?: return
        open(ReplyCard.Note(note, original = note))
    }

    private fun open(next: ReplyCard) {
        sync()
        if (card == null) returnTo = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
        card = next
        if (next is ReplyCard.Note) ownsKeyboard = true
    }

    /** 边写边存，切走或退出应用时不会丢。一个字没写就当没有这条，改空了则保留原来的。 */
    fun sync() {
        val note = card as? ReplyCard.Note ?: return
        val text = note.field.text.toString().trim()
        put(note, if (text.isEmpty()) note.original else note.draft.copy(note = text))
    }

    private fun put(card: ReplyCard.Note, value: ReplyNote?) {
        val others = input.notes.filterNot { it.id == card.draft.id }
        val next = if (value == null) others else others + value
        if (next.toSet() != input.notes.toSet()) input.notes = next
    }

    fun cancel() {
        (card as? ReplyCard.Note)?.let { put(it, it.original) }
        leave()
    }

    fun close() {
        sync()
        leave()
    }

    private fun leave() {
        card = null
        returnTo?.let { (index, offset) -> scrollTo(index, offset) }
        returnTo = null
    }

    /** 上次点的选项直接换掉，自己写的字留着，选项内容接在后面。 */
    fun usePreset(preset: QuickMessage, presets: List<QuickMessage>) {
        val field = (card as? ReplyCard.Note)?.field ?: return
        val typed = field.text.toString().trim()
        val text = if (typed.isEmpty() || presets.any { it.content.trim() == typed }) preset.content else typed + "\n" + preset.content
        field.edit { replace(0, length, text) }
        close()
    }

    /** 返回被移除的批注，用于撤销。 */
    fun remove(ids: Set<Uuid>): List<ReplyNote> {
        if ((card as? ReplyCard.Note)?.draft?.id in ids) cancel()
        val removed = input.notes.filter { it.id in ids }
        input.notes = input.notes - removed.toSet()
        return removed
    }

    fun restore(notes: List<ReplyNote>) {
        input.notes = input.notes + notes.filter { note -> input.notes.none { it.id == note.id } }
    }

    private val markedMessageIds: Set<Uuid> by derivedStateOf {
        val hasNotes = input.notes.isNotEmpty()
        val cardMsg = card?.message
        val locatedMsg = located?.message
        if (!hasNotes && cardMsg == null && locatedMsg == null) {
            emptySet()
        } else {
            buildSet {
                input.notes.forEach { add(it.message) }
                cardMsg?.let(::add)
                locatedMsg?.let(::add)
            }
        }
    }

    fun hasMarks(message: Uuid): Boolean = message in markedMessageIds

    @Composable
    fun marks(message: Uuid): BodyMarks {
        val notes by remember(message) {
            derivedStateOf {
                val writing = (card as? ReplyCard.Note)?.draft?.id
                input.notes.filter { it.message == message && it.id != writing }.associate { it.id to it.spans }
            }
        }
        val active by remember(message) {
            derivedStateOf {
                card?.takeIf { it.message == message }?.spans
                    ?: located?.takeIf { it.message == message && card == null }?.spans.orEmpty()
            }
        }
        return remember(message, notes, active) {
            BodyMarks(message, notes, active, viewport = { list.layoutInfo.viewportSize.height }, onOpen = ::edit)
        }
    }

    /** 卡片打开时点正文别处就收起，写了的批注自动记下。 */
    fun dismissOnTap(): Modifier = if (card == null) Modifier else Modifier.pointerInput(this) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() }
            if (up != null) close()
        }
    }

    @Composable
    fun Effects() {
        val note = card as? ReplyCard.Note
        if (note != null) LaunchedEffect(note) {
            snapshotFlow { note.field.text.toString() }.collect { sync() }
        }
        if (ownsKeyboard && note == null) {
            val ime = WindowInsets.ime
            val density = LocalDensity.current
            LaunchedEffect(this) {
                snapshotFlow { ime.getBottom(density) }.first { it == 0 }
                ownsKeyboard = false
            }
        }
        if (card != null) LaunchedEffect(this) {
            // 自己滚过以后就停在新位置，不再拉回去
            list.interactionSource.interactions.collect { if (it is DragInteraction.Start) returnTo = null }
        }
        DisposableEffect(this) {
            onDispose {
                returnTo = null
                close()
            }
        }
    }
}

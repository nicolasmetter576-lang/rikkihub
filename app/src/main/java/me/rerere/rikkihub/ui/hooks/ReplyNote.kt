package me.rerere.rikkihub.ui.hooks

import kotlinx.serialization.Serializable
import me.rerere.rikkihub.ui.components.richtext.TextSpan
import kotlin.uuid.Uuid

/**
 * 读回复时对一段原话写下的批注。发送时合成普通引用文字，所以不进消息结构。
 * 原回复改动后 [spans] 可能对不上，只影响标色，[quote] 始终是当时选中的原话。
 */
@Serializable
internal data class ReplyNote(
    val message: Uuid,
    /** 所在消息在对话里的位置，只用来排先后。 */
    val row: Int,
    val spans: List<TextSpan>,
    val quote: String,
    /** 同样的字在回复里不止一处时，所在的整句或表格里的整行，选中的字加粗。 */
    val context: String? = null,
    val note: String,
    val id: Uuid = Uuid.random(),
)

internal fun List<ReplyNote>.inReadingOrder(): List<ReplyNote> = sortedWith(
    compareBy<ReplyNote> { it.row }.thenComparing { a, b ->
        val first = a.spans.firstOrNull()
        val second = b.spans.firstOrNull()
        if (first == null || second == null) 0 else first.compareTo(second)
    },
)

/** 发给模型的文字：每条先引原话，再写意见。 */
internal fun List<ReplyNote>.asMessageText(): String = inReadingOrder().joinToString("\n\n") { note ->
    val quoted = listOfNotNull(note.quote, note.context?.let { "($it)" }).joinToString("\n")
    quoted.lines().joinToString("\n") { "> $it" } + "\n\n" + note.note
}

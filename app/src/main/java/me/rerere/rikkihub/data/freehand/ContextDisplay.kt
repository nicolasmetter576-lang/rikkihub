package me.rerere.rikkihub.data.freehand

import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/** A sparse overlay on the selected messages. A changed message keeps one slot per original part. */
@Serializable
data class ContextDisplay(
    val collapsed: Set<String> = emptySet(),
    val parts: Map<String, List<Part>> = emptyMap(),
    val notes: List<Note> = emptyList(),
) {
    @Serializable
    data class Part(val kind: Kind, val text: String? = null)

    @Serializable
    enum class Kind { KEEP, COLLAPSE, TEXT, TOOL_OUTPUT }

    @Serializable
    data class Note(val id: String, val after: String?, val text: String)

    val isEmpty get() = collapsed.isEmpty() && parts.isEmpty() && notes.isEmpty()
}

internal fun UIMessage.isContextTask() =
    role == MessageRole.USER && !isSynthetic && !isContextCheckpoint && !isNoticeOnly() &&
        parts.none { it.isFreehandDelivery }

// Work from exact matches first. A removed block before an unchanged one must not shift its index.
// Old transcripts have no stored positions, so match a rewritten result by the original call.
internal fun matchContextParts(
    original: List<UIMessagePart>,
    edited: List<UIMessagePart>,
    calls: List<Int>? = null,
): List<Int?> {
    val remaining = original.indices.toMutableSet()
    val slots = MutableList<Int?>(edited.size) { null }
    var tool = 0
    for ((index, part) in edited.withIndex()) {
        val at = if (part is UIMessagePart.Tool && calls != null) calls[tool++]
        else remaining.firstOrNull { original[it] == part }
        if (at != null && remaining.remove(at)) slots[index] = at
    }
    for ((index, part) in edited.withIndex()) {
        if (slots[index] != null) continue
        val at = remaining.firstOrNull {
            val old = original[it]
            when {
                part is UIMessagePart.Text -> old is UIMessagePart.Text
                part is UIMessagePart.Tool && old is UIMessagePart.Tool -> old.toolCallId == part.toolCallId &&
                    old.toolName == part.toolName && old.input == part.input
                else -> false
            }
        } ?: continue
        slots[index] = at
        remaining.remove(at)
    }
    return slots
}

/** [history] is only the accepted prefix, after policy and message limits. [originals] is the full chat. */
internal fun contextDisplay(
    originals: List<UIMessage>,
    history: List<UIMessage>,
    working: List<UIMessage>,
    origins: List<List<Int?>> = emptyList(),
): ContextDisplay {
    val task = originals.indexOfLast { it.isContextTask() }.takeIf { it >= 0 } ?: originals.lastIndex
    val raw = originals.associateBy { it.id }
    val protected = originals.drop(task.coerceAtLeast(0)).mapTo(hashSetOf()) { it.id }
    val retained = mutableMapOf<Uuid, MutableList<Int>>()
    val notes = mutableListOf<ContextDisplay.Note>()
    // With a message limit the working copy starts in the middle of the chat.
    var after = originals.getOrNull(originals.indexOfFirst { it.id == history.firstOrNull()?.id } - 1)?.id?.toString()
    for ((index, item) in working.withIndex()) {
        if (item.id in raw) {
            retained.getOrPut(item.id) { mutableListOf() }.add(index)
            after = item.id.toString()
        } else if (!item.isSynthetic && !item.isContextCheckpoint) {
            val text = item.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            if (text.isNotEmpty()) notes += ContextDisplay.Note(item.id.toString(), after, text)
        }
    }

    val collapsed = linkedSetOf<String>()
    val changes = linkedMapOf<String, List<ContextDisplay.Part>>()
    for (message in history) {
        val original = raw[message.id] ?: continue
        if (message.id in protected || message.isContextCheckpoint || message.isSynthetic ||
            message.role == MessageRole.SYSTEM || message.isNoticeOnly()) continue
        val id = message.id.toString()
        val entries = retained[message.id].orEmpty()
        val parts = MutableList(original.parts.size) { ContextDisplay.Part(ContextDisplay.Kind.KEEP) }
        val source = message.sourceSlots
        fun rawIndex(index: Int) = if (source == null) index else source[index]
        for ((index, part) in message.parts.withIndex()) {
            if (part is UIMessagePart.Tool && !part.isExecuted) continue
            val slot = rawIndex(index) ?: continue
            parts[slot] = ContextDisplay.Part(ContextDisplay.Kind.COLLAPSE)
        }
        val edited = entries.flatMap { working[it].parts }
        val slots = if (origins.isEmpty()) matchContextParts(message.parts, edited)
            else entries.flatMap { origins[it] }
        val extra = mutableListOf<String>()
        for ((index, part) in edited.withIndex()) {
            val position = slots[index]
            if (position == null) {
                if (part is UIMessagePart.Text) extra += part.text
                continue
            }
            val slot = rawIndex(position) ?: continue
            val old = message.parts[position]
            parts[slot] = when {
                part == old -> ContextDisplay.Part(ContextDisplay.Kind.KEEP)
                part is UIMessagePart.Tool && old is UIMessagePart.Tool ->
                    ContextDisplay.Part(ContextDisplay.Kind.TOOL_OUTPUT,
                        part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text })
                part is UIMessagePart.Text -> ContextDisplay.Part(ContextDisplay.Kind.TEXT, part.text)
                else -> ContextDisplay.Part(ContextDisplay.Kind.KEEP)
            }
        }
        if (extra.isNotEmpty()) {
            val slot = parts.indexOfLast { it.kind == ContextDisplay.Kind.TEXT }
            if (slot >= 0) parts[slot] = parts[slot].copy(text = (listOf(parts[slot].text) + extra).joinToString("\n"))
            else notes += ContextDisplay.Note("added-$id", id, extra.joinToString("\n"))
        }
        when {
            parts.all { it.kind == ContextDisplay.Kind.KEEP } -> Unit
            parts.all { it.kind == ContextDisplay.Kind.COLLAPSE } -> collapsed += id
            else -> changes[id] = parts
        }
    }
    return ContextDisplay(collapsed, changes, notes)
}

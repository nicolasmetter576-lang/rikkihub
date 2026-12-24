package me.rerere.rikkihub.data.cli

import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import kotlin.uuid.Uuid

/** Only host-delivered history outside the user's own text is a derived copy. */
internal object AgyEarlierHistory {
    private const val OPEN = CliHistory.INLINE_OPEN
    private const val CLOSE = CliHistory.INLINE_CLOSE
    private val header = Regex("""(?m)^## #([0-9]+) · (User|Assistant|Earlier conversation summary|Edited history) · [^\n]*\n""")
    private val omission = Regex("""\n\[… UTF-8 bytes (\d+)\.\.(\d+) omitted …]\n""")

    private data class Block(val from: Int, val start: Int, val until: Int)

    private fun find(saved: String, entry: Entry, conversationId: Uuid?): Block? {
        val own = entry.originalTextParts.ifEmpty { listOf(entry.before) }.filter(String::isNotEmpty)
        var start = saved.indexOf(OPEN)
        while (start >= 0) {
            val preceding = saved.substring(0, start)
            val resource = preceding.substringAfterLast("\nContent of rikkihub://history/", "")
                .removeSuffix(":\n").let(Uuid::parseOrNull)
            val embedded = resource != null && (resource == conversationId || entry.historyCopy != null) &&
                preceding.endsWith("\nContent of rikkihub://history/$resource:\n")
            val from = if (embedded) preceding.lastIndexOf("\nContent of rikkihub://history/") else start
            var end = saved.indexOf(CLOSE, start + OPEN.length)
            while (end >= 0) {
                val until = end + CLOSE.length
                val candidate = saved.substring(start, until)
                val digest = entry.historyCopy
                val exact = digest != null && (CliPrompts.hash(candidate) == digest ||
                    CliPrompts.hash(saved.substring(0, until)) == digest)
                val outside = if (embedded) saved.substring(0, from) else saved.substring(until)
                var offset = 0
                val intact = own.all { span ->
                    val at = outside.indexOf(span, offset)
                    offset = at + span.length
                    at >= 0
                }
                if (intact && (exact || digest == null && own.isNotEmpty() &&
                        (embedded || header.containsMatchIn(candidate)))) {
                    return Block(from, start, until)
                }
                end = saved.indexOf(CLOSE, until)
            }
            start = saved.indexOf(OPEN, start + OPEN.length)
        }
        if (entry.historyCopy != null && OPEN in saved && own.none { OPEN in it }) {
            throw IllegalArgumentException("The saved history block changed")
        }
        return null
    }

    fun revise(message: AgyProto, entry: Entry): ByteArray {
        val carry = requireNotNull(entry.earlier).trimEnd()
        val saved = message.text(2).orEmpty()
        val block = find(saved, entry, null)
        if (block != null) {
            val from = if (carry.isEmpty()) block.from else block.start
            val end = if (carry.isEmpty() && saved.startsWith("\n\n", block.until)) block.until + 2 else block.until
            return requireNotNull(replace(message, saved, from, end, carry))
        }
        if (carry.isEmpty()) return message.rewrite()
        val prefix = carry + "\n\n"
        return AgyProto.lengthDelimited(3, AgyProto.textField(1, prefix)) +
            message.setBytes(2, (prefix + saved).encodeToByteArray())
    }

    fun carriesStopped(message: AgyProto, question: Entry, conversationId: Uuid, number: Int, text: String): Boolean {
        if (question.historyCopy == null) return false
        val saved = message.text(2) ?: return false
        val region = find(saved, question, conversationId) ?: return false
        val block = saved.substring(region.start, region.until)
        val headings = header.findAll(block).toList()
        return headings.withIndex().any { (index, item) ->
            val until = headings.getOrNull(index + 1)?.range?.first ?: block.length - CLOSE.length
            item.groupValues[1].toIntOrNull() == number && item.groupValues[2] == "Assistant" &&
                item.value.endsWith(" (unfinished reply)\n") && block.substring(item.range.last + 1, until) == "$text\n\n"
        }
    }

    private fun clippedBody(body: String, original: String): Boolean {
        val cut = omission.find(body) ?: return false
        val head = body.substring(0, cut.range.first)
        val tail = body.substring(cut.range.last + 1).removeSuffix("\n\n")
        return head.length + tail.length < original.length && original.startsWith(head) && original.endsWith(tail) &&
            head.encodeToByteArray().size == cut.groupValues[1].toIntOrNull() &&
            original.encodeToByteArray().size - tail.encodeToByteArray().size - 1 == cut.groupValues[2].toIntOrNull()
    }

    fun withoutReminder(
        message: AgyProto,
        entry: Entry,
        conversationId: Uuid,
        stopped: Map<Int, Entry>,
    ): ByteArray? {
        val saved = message.text(2) ?: return null
        val block = find(saved, entry, conversationId) ?: return null
        // A verified, unfinished reply may only exist in this host question. Retain that
        // exact entry when removing the transient reminder, never a user-authored lookalike.
        if (entry.historyCopy != null && stopped.isNotEmpty()) {
            val text = saved.substring(block.start, block.until)
            val headings = header.findAll(text).toList()
            val kept = buildString {
                for ((index, item) in headings.withIndex()) {
                    if (item.groupValues[2] != "Assistant" || !item.value.endsWith(" (unfinished reply)\n")) continue
                    val number = item.groupValues[1].toIntOrNull() ?: continue
                    val source = stopped[number] ?: continue
                    val until = headings.getOrNull(index + 1)?.range?.first ?: text.length - CLOSE.length
                    val body = text.substring(item.range.last + 1, until)
                    if (body == source.before + "\n\n") append(item.value).append(source.after).append("\n\n")
                    else if (source.before == source.after && clippedBody(body, source.before)) append(item.value).append(body)
                }
            }
            if (kept.isNotEmpty()) {
                val next = OPEN + kept + CLOSE
                if (text == next) return null
                return requireNotNull(replace(message, saved, block.start, block.until, next))
            }
        }
        val end = if (saved.startsWith("\n\n", block.until)) block.until + 2 else block.until
        return requireNotNull(replace(message, saved, block.from, end, ""))
    }

    /** Material, the double newline and the question can be separate ACP blocks on the same
     * side of an attachment. Change the whole gap in place, even if the joined text is unchanged. */
    fun reviseTextSpans(message: AgyProto, entry: Entry): AgyProto? {
        val original = entry.originalTextParts
        val next = entry.textParts
        if (entry.restoreMedia != null && entry.before.isNotEmpty()) {
            // A removal can merge several caption slots. Recreate the selected gaps without
            // replacing any of the host's current context with an older copy of the request.
            val parts = message.messages(3)
            val texts = parts.map { requireNotNull(it.text(1)) }
            val slots = requireNotNull(AgyHistoryText.textSlots(texts, original)).flatten()
            val range = slots.first()..slots.last()
            val previous = AgyHistoryText.referenceSlots(parts, original)
            require(previous.keys.all { entry.media[it].reference != null } &&
                slots.joinToString("") { texts[it] } == entry.before && next.joinToString("") == entry.after)
            val saved = requireNotNull(message.text(2))
            require(texts.joinToString("") == saved)
            val offset = texts.take(range.first).sumOf { it.length }
            val restored = requireNotNull(entry.restoredMedia)
            val replacement = buildList {
                for ((i, text) in next.withIndex()) {
                    add(AgyProto.textField(1, text))
                    addAll(restored.references[i].orEmpty())
                }
            }
            val body = replacement.joinToString("") { requireNotNull(AgyProto(it).text(1)) }
            val rendered = saved.replaceRange(offset, offset + range.sumOf { texts[it].length }, body)
            val updated = java.io.ByteArrayOutputStream()
            updated.write(message.rewrite(2 to listOf(rendered.encodeToByteArray()), 3 to emptyList()))
            for (i in parts.indices) {
                if (i !in range) updated.write(AgyProto.lengthDelimited(3, parts[i].rewrite()))
                else if (i == range.first) {
                    for (part in replacement) updated.write(AgyProto.lengthDelimited(3, part))
                }
            }
            return AgyProto(updated.toByteArray())
        }
        if (original.size < 2 || next.isEmpty() || original == next || entry.before.isEmpty()) return null
        val boundaries = entry.retainedMedia?.plus(original.lastIndex) ?: original.indices.toList()
        if (next.size < boundaries.size) return null
        val desired = MutableList(original.size) { "" }
        var first = 0
        for ((index, last) in boundaries.withIndex()) {
            val value = if (index == boundaries.lastIndex) next.drop(index).joinToString("") else next[index]
            val slot = (first..last).firstOrNull { original[it].isNotEmpty() } ?: first
            desired[slot] = value
            first = last + 1
        }
        require(original.joinToString("") == entry.before && desired.joinToString("") == entry.after)
        val parts = message.messages(3)
        val text = parts.map { it.text(1) }
        val slots = AgyHistoryText.textSlots(text, original) ?: return null
        val changes = mutableMapOf<Int, String>()
        for ((slot, range) in slots.withIndex()) {
            if (original[slot] == desired[slot]) continue
            if (range.isEmpty()) return null
            for (i in range) changes[i] = if (i == range.first) desired[slot] else ""
        }
        val saved = requireNotNull(message.text(2))
        val rendered = StringBuilder()
        var offset = 0
        val updated = parts.mapIndexed { i, part ->
            val value = text[i] ?: return@mapIndexed part.rewrite()
            val at = saved.indexOf(value, offset)
            require(at >= offset)
            rendered.append(saved, offset, at)
            offset = at + value.length
            val replacement = changes[i]
            rendered.append(replacement ?: value)
            if (replacement == null) part.rewrite() else part.setBytes(1, replacement.encodeToByteArray(throwOnInvalidSequence = true))
        }
        rendered.append(saved, offset, saved.length)
        return AgyProto(message.rewrite(2 to listOf(rendered.toString().encodeToByteArray()), 3 to updated))
    }

    fun protectedCopy(
        message: AgyProto,
        question: Entry,
        conversationId: Uuid,
        changed: Map<Int, Entry>,
        deleted: Set<Int> = emptySet(),
    ): ByteArray? {
        val saved = message.text(2) ?: return null
        val region = find(saved, question, conversationId) ?: return null
        val block = saved.substring(region.start, region.until)
        val matches = header.findAll(block).toList()
        var result = block
        for ((index, item) in matches.withIndex().reversed()) {
            val number = item.groupValues[1].toIntOrNull() ?: continue
            val from = item.range.last + 1
            val until = matches.getOrNull(index + 1)?.range?.first ?: block.length - CLOSE.length
            if (number in deleted) {
                result = result.removeRange(item.range.first, until)
                continue
            }
            val entry = changed[number] ?: continue
            if (entry.assistant != (item.groupValues[2] == "Assistant")) continue
            val body = block.substring(from, until)
            if (clippedBody(body, entry.before)) {
                // The full selected text already exists in its native step. Don't expand a bounded reminder.
                result = result.removeRange(item.range.first, until)
                continue
            }
            if (entry.before.isEmpty() && entry.after.isNotEmpty()) {
                val trimmed = body.trimEnd('\n')
                val suffix = body.substring(trimmed.length)
                val next = if (trimmed.isEmpty()) "${entry.after}\n\n" else "$trimmed\n${entry.after}$suffix"
                result = result.replaceRange(from, until, next)
                continue
            }
            val at = body.lastIndexOf(entry.before)
            if (at < 0 || at > 0 && body[at - 1] != '\n') continue
            val tail = at + entry.before.length
            if (tail < body.length && body[tail] != '\n') continue
            result = result.replaceRange(from + at, from + tail, entry.after)
        }
        if (result == block) return null
        return requireNotNull(replace(message, saved, region.start, region.until, result))
    }

    // AGY can split one text block at slash words. Preserve unrelated parts and extension tags.
    private fun replace(message: AgyProto, saved: String, start: Int, end: Int, value: String): ByteArray? {
        val parts = message.messages(3)
        val updated = mutableListOf<ByteArray?>()
        var offset = 0
        var replaced = false
        for (part in parts) {
            val text = part.text(1)
            if (text == null || offset >= end) {
                updated.add(part.rewrite())
                continue
            }
            val from = saved.indexOf(text, offset)
            if (from < 0 || from > offset && offset > start) return null
            offset = from + text.length
            if (offset <= start || from >= end) {
                updated.add(part.rewrite())
                continue
            }
            val replacement = text.take((start - from).coerceAtLeast(0)) + (if (replaced) "" else value) +
                text.drop((end - from).coerceAtMost(text.length))
            replaced = true
            updated.add(part.rewrite(1 to listOf(replacement.encodeToByteArray())))
        }
        if (!replaced || offset < end) return null
        return message.rewrite(2 to listOf(saved.replaceRange(start, end, value).encodeToByteArray()), 3 to updated)
    }
}

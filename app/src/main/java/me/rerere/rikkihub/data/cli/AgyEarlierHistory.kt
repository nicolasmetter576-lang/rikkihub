package me.rerere.rikkihub.data.cli

import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import kotlin.uuid.Uuid

/** Only host-delivered history outside the user's own text is a derived copy. */
internal object AgyEarlierHistory {
    private const val OPEN = "<earlier_conversation>\nEarlier messages are background only. The current request takes precedence.\n\n"
    private const val CLOSE = "</earlier_conversation>"
    private val header = Regex("""(?m)^## #([0-9]+) · (User|Assistant) · [^\n]*\n""")
    private val omission = Regex("""\n\[… UTF-8 bytes (\d+)\.\.(\d+) omitted …]\n""")

    fun revise(message: AgyProto, entry: Entry): ByteArray {
        val carry = requireNotNull(entry.earlier).trimEnd()
        val saved = message.text(2).orEmpty()
        val start = saved.indexOf(OPEN)
        val body = if (entry.before.isEmpty()) saved.length else saved.lastIndexOf(entry.before)
        if (start >= 0 && start < body) {
            val end = saved.lastIndexOf(CLOSE, body - CLOSE.length)
            if (end < start) return message.rewrite()
            return replace(message, saved, start, end + CLOSE.length, carry) ?: message.rewrite()
        }
        if (carry.isEmpty()) return message.rewrite()
        val prefix = carry + "\n\n"
        fun field(key: Int, bytes: ByteArray) = byteArrayOf(key.toByte()) + AgyProto.varint(bytes.size) + bytes
        val part = field(26, field(10, prefix.encodeToByteArray()))
        val text = (prefix + saved).encodeToByteArray()
        return if (message.text(2) == null) field(18, text) + part + message.rewrite()
            else part + message.rewrite(2 to listOf(text))
    }

    fun withoutReminder(message: AgyProto, entry: Entry, conversationId: Uuid): ByteArray? {
        val saved = message.text(2) ?: return null
        val resource = "\nContent of rikkihub://history/$conversationId:\n"
        val ownText = entry.originalTextParts.ifEmpty { listOf(entry.before) }
        val own = ownText.firstOrNull { it.isNotEmpty() }
        var start = saved.indexOf(OPEN)
        while (start >= 0) {
            val embedded = saved.substring(0, start).endsWith(resource)
            val from = if (embedded) start - resource.length else start
            var end = saved.indexOf(CLOSE, start + OPEN.length)
            while (end >= 0) {
                val until = end + CLOSE.length
                val copy = saved.substring(start, until)
                val matches = entry.historyCopy?.let { CliPrompts.hash(copy) == it }
                val outside = if (embedded) saved.substring(0, from) else saved.substring(until)
                // The saved user spans must survive even if a literal quotation contains the same tags.
                if (matches != false && (own != null && own in outside || own == null && matches == true) &&
                    (matches == true || embedded || header.containsMatchIn(copy))
                ) {
                    val to = if (saved.startsWith("\n\n", until)) until + 2 else until
                    return requireNotNull(replace(message, saved, from, to, ""))
                }
                end = saved.indexOf(CLOSE, until)
            }
            start = saved.indexOf(OPEN, start + OPEN.length)
        }
        if (entry.historyCopy != null && OPEN in saved && ownText.none { OPEN in it }) {
            throw IllegalArgumentException("The saved history block changed")
        }
        return null
    }

    fun protectedCopy(
        message: AgyProto,
        question: Entry,
        conversationId: Uuid,
        changed: Map<Int, Entry>,
        deleted: Set<Int> = emptySet(),
    ): ByteArray? {
        val saved = message.text(2) ?: return null
        val start = saved.indexOf(OPEN)
        if (start < 0) return null
        val end = saved.indexOf(CLOSE, start + OPEN.length)
        if (end < 0) return null
        val resource = "\nContent of rikkihub://history/$conversationId:\n"
        val embedded = saved.substring(0, start).endsWith(resource)
        val outside = if (embedded) saved.substringBeforeLast(resource) else saved.substring(end + CLOSE.length)
        if (question.before.isNotEmpty() && question.before !in outside) return null
        if (question.before.isEmpty() && !question.mixed) return null
        val block = saved.substring(start, end + CLOSE.length)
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
            val cut = omission.find(body)
            if (cut != null) {
                val head = body.substring(0, cut.range.first)
                val tail = body.substring(cut.range.last + 1).removeSuffix("\n\n")
                if (entry.before.startsWith(head) && entry.before.endsWith(tail) &&
                    head.encodeToByteArray().size == cut.groupValues[1].toIntOrNull() &&
                    entry.before.encodeToByteArray().size - tail.encodeToByteArray().size - 1 == cut.groupValues[2].toIntOrNull()
                ) {
                    // The full selected text already exists in its native step. Don't expand a bounded reminder.
                    result = result.removeRange(item.range.first, until)
                    continue
                }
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
        return replace(message, saved, start, end + CLOSE.length, result)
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

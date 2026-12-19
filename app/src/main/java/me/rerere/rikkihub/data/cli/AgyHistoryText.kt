package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonObject

/** The native input contains both rendered text and an ordered list of text and opaque parts. */
internal object AgyHistoryText {
    class Revision(val data: ByteArray, val logged: String)

    fun replay(payload: AgyProto, assistant: Boolean, previousUser: AgyHistoryRewriter.Entry? = null): String {
        if (assistant) return payload.message(20)?.text(1).orEmpty()
        val message = requireNotNull(payload.message(19))
        if (previousUser == null) return message.text(2).orEmpty()
        val text = bodyParts(message.messages(3), previousUser)
        locate(text.filterNotNull(), previousUser.before)
        return previousUser.before
    }

    // A file reference can also be a plain text block in ACP. Identify the user's
    // actual spans by their saved order instead of trying to parse the file label.
    private fun bodyParts(parts: List<AgyProto>, entry: AgyHistoryRewriter.Entry): List<String?> {
        val text = parts.map { it.text(1) }
        if (entry.originalTextParts.size < 2) return text
        val result = MutableList<String?>(parts.size) { null }
        var index = parts.lastIndex
        for (span in entry.originalTextParts.asReversed()) {
            while (index >= 0 && text[index] != span) index--
            if (index < 0) return text
            result[index--] = span
        }
        return result
    }

    private fun locate(parts: List<String>, body: String): Int {
        require(body.isNotEmpty())
        val text = parts.joinToString("")
        if (text == body) return 0
        val offsets = parts.runningFold(0) { offset, part -> offset + part.length }
        // Context is prepended. Match the user's own block after any quotes in that context.
        val block = parts.indexOfLast { it == body }
        if (block >= 0) return offsets[block]
        val boundaries = offsets.toSet()
        var from = text.lastIndexOf(body)
        while (from >= 0) {
            val end = from + body.length
            if ((from in boundaries || text.regionMatches(from - 2, "\n\n", 0, 2)) &&
                (end in boundaries || text.startsWith("\n\n", end))) return from
            from = text.lastIndexOf(body, from - 1)
        }
        throw IllegalArgumentException("The selected message has changed")
    }

    fun revise(payload: AgyProto, row: JsonObject, entry: AgyHistoryRewriter.Entry): Revision {
        if (entry.assistant) {
            val answer = requireNotNull(payload.message(20))
            require(answer.text(1) == entry.before)
            val value = entry.after.encodeToByteArray(throwOnInvalidSequence = true)
            val fields = mutableListOf(1 to listOf(value))
            if (answer.text(8) == entry.before) fields.add(8 to listOf(value))
            if (entry.before != entry.after) {
                for (field in listOf(3, 11, 14)) fields.add(field to emptyList())
            }
            return Revision(answer.rewrite(*fields.toTypedArray()), entry.after)
        }
        val message = requireNotNull(payload.message(19))
        val saved = message.text(2).orEmpty()
        val seeded = entry.earlier?.let { AgyProto(AgyEarlierHistory.revise(message, entry)) } ?: message
        val revised = if (entry.before == entry.after) seeded.rewrite() else replaceBody(seeded, entry)
        val replacement = AgyProto(revised).text(2).orEmpty()
        return Revision(revised, logBody(row.str("content").orEmpty(), saved, replacement))
    }

    fun logBody(logged: String, before: String, after: String): String {
        fun displayed(value: String) = value.replace("\u200B", "").replace("\u2060", "")
        val open = "<USER_REQUEST>\n"
        val close = "\n</USER_REQUEST>"
        val start = logged.indexOf(open)
        val end = logged.lastIndexOf(close)
        if (start >= 0 && end >= start + open.length) {
            val from = start + open.length
            val replacement = if (logged.substring(from, end) == displayed(before) && before != displayed(before)) {
                displayed(after)
            } else after
            return logged.replaceRange(from, end, replacement)
        }
        // For an unfamiliar envelope, only replace a complete text region outside its tags.
        if (before.isNotEmpty() && logged == before) return after
        if (before.isNotEmpty() && ">$before<" in logged) return logged.replaceFirst(">$before<", ">$after<")
        return open + after + close
    }

    private fun replaceBody(message: AgyProto, entry: AgyHistoryRewriter.Entry): ByteArray {
        val saved = requireNotNull(message.text(2))
        val parts = message.messages(3)
        val text = bodyParts(parts, entry)
        if (text.all { it == null }) {
            require(saved == entry.before)
            return message.rewrite(2 to listOf(entry.after.encodeToByteArray(throwOnInvalidSequence = true)))
        }
        val start = locate(text.filterNotNull(), entry.before)
        val end = start + entry.before.length
        // Switching back to a version with text on both sides of a file restores
        // those spans in the original part slots, including any emptied by an edit.
        var position = 0
        val first = if (entry.textParts.size < 2) null else text.indices.firstOrNull { index ->
            val part = text[index] ?: return@firstOrNull false
            val match = position == start
            position += part.length
            match
        }
        val slots = if (first != null) {
            (first..text.lastIndex).filter { it == first || text[it] == "" }.take(entry.textParts.size)
        } else emptyList()
        val restore = if (slots.size == entry.textParts.size &&
            slots.joinToString("") { text[it].orEmpty() } == entry.before
        ) slots.zip(entry.textParts).toMap() else emptyMap()
        var offset = 0
        var cursor = 0
        val last = text.indexOfLast { it != null }
        val rendered = StringBuilder()
        val updated = parts.mapIndexed { index, part ->
            val value = text[index] ?: return@mapIndexed part.rewrite()
            val from = offset
            offset += value.length
            // Copy everything between text spans verbatim, including future attachment renderings.
            val at = if (index == last && saved.endsWith(value)) {
                saved.length - value.length
            } else saved.indexOf(value, cursor)
            require(at >= cursor)
            rendered.append(saved, cursor, at)
            cursor = at + value.length
            restore[index]?.let { replacement ->
                rendered.append(replacement)
                return@mapIndexed part.rewrite(1 to listOf(replacement.encodeToByteArray(throwOnInvalidSequence = true)))
            }
            if (offset <= start || from >= end) {
                rendered.append(value)
                return@mapIndexed part.rewrite()
            }
            val changed = value.take((start - from).coerceAtLeast(0)) +
                (if (from <= start) entry.after else "") + value.drop((end - from).coerceAtMost(value.length))
            rendered.append(changed)
            part.rewrite(1 to listOf(changed.encodeToByteArray(throwOnInvalidSequence = true)))
        }
        rendered.append(saved, cursor, saved.length)
        return message.rewrite(2 to listOf(rendered.toString().encodeToByteArray()), 3 to updated)
    }
}

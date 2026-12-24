package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonObject

/** The native input contains both rendered text and an ordered list of text and opaque parts. */
internal object AgyHistoryText {
    class Revision(val data: ByteArray, val logged: String, val retainedMedia: List<Int>? = null)

    fun replay(payload: AgyProto, assistant: Boolean, previousUser: AgyHistoryRewriter.Entry? = null): String {
        if (assistant) return payload.message(20)?.text(1).orEmpty()
        val message = requireNotNull(payload.message(19))
        if (previousUser == null) return message.text(2).orEmpty()
        val parts = message.messages(3)
        val text = bodyParts(parts, previousUser)
        locate(text.filterNotNull(), previousUser.before)
        return previousUser.before
    }

    // A file reference can also be a plain text block in ACP. Identify the user's
    // actual spans by their saved order instead of trying to parse the file label.
    internal fun textSlots(text: List<String?>, spans: List<String>): List<IntRange>? {
        val slots = MutableList(spans.size) { IntRange.EMPTY }
        var cursor = text.lastIndex
        for (i in spans.indices.reversed()) {
            val span = spans[i]
            if (span.isEmpty()) {
                if (text.getOrNull(cursor) == "") {
                    slots[i] = cursor..cursor
                    cursor--
                }
                continue
            }
            // A slash or a group of material + separator + question can occupy several ACP blocks.
            while (cursor >= 0) {
                var from = cursor
                var end = span.length
                while (from >= 0 && end > 0) {
                    val part = text[from] ?: break
                    if (part.length > end || !span.regionMatches(end - part.length, part, 0, part.length)) break
                    end -= part.length
                    from--
                }
                if (end == 0) {
                    slots[i] = from + 1..cursor
                    cursor = from
                    break
                }
                cursor--
            }
            if (slots[i].isEmpty()) return null
        }
        return slots
    }

    // Only blocks between two verified text spans can be attributed to a saved reference.
    fun referenceSlots(parts: List<AgyProto>, gaps: List<String>): Map<Int, IntRange> {
        val slots = requireNotNull(textSlots(parts.map { it.text(1) }, gaps))
        return (0 until gaps.lastIndex).mapNotNull { i ->
            val left = slots[i]
            val right = slots[i + 1]
            if (left.isEmpty() || right.isEmpty() || left.last + 1 >= right.first) null
            else i to (left.last + 1 until right.first)
        }.toMap()
    }

    private fun bodyParts(parts: List<AgyProto>, entry: AgyHistoryRewriter.Entry): List<String?> {
        val text = parts.map { it.text(1) }
        if (entry.originalTextParts.size < 2) return text
        val slots = textSlots(text, entry.originalTextParts) ?: return text
        val result = MutableList<String?>(parts.size) { null }
        for (range in slots) for (index in range) result[index] = text[index]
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
        var seeded = entry.earlier?.let { AgyProto(AgyEarlierHistory.revise(message, entry)) } ?: message
        val retained = entry.retainedMedia?.let { selected ->
            val gaps = entry.originalTextParts
            val fixed = 0 until gaps.lastIndex
            require(selected == selected.distinct().sorted() && selected.all { it in fixed })
            val parts = seeded.messages(3)
            val references = referenceSlots(parts, gaps)
            val media = seeded.messages(9)
            val binary = if (media.size == fixed.count()) fixed.toList() else fixed.filterNot { it in references }
            require(binary.size == media.size)
            val removed = references.filterKeys { it !in selected }.values.flatten().toSet()
            if (removed.isNotEmpty()) {
                val rendered = requireNotNull(seeded.text(2))
                require(parts.all { it.text(1) != null } && parts.joinToString("") { it.text(1).orEmpty() } == rendered)
                val kept = parts.filterIndexed { index, _ -> index !in removed }
                seeded = AgyProto(seeded.rewrite(
                    2 to listOf(kept.joinToString("") { it.text(1).orEmpty() }.encodeToByteArray()),
                    3 to parts.mapIndexed { i, part -> if (i in removed) null else part.rewrite() },
                ))
            }
            binary.indices.filter { binary[it] in selected }
        }
        val spans = AgyEarlierHistory.reviseTextSpans(seeded, entry)
        val revised = when {
            spans != null -> spans.rewrite()
            entry.before == entry.after -> seeded.rewrite()
            else -> replaceBody(seeded, entry)
        }
        val replacement = AgyProto(revised).text(2).orEmpty()
        val logged = row.str("content").orEmpty()
        return Revision(revised, if (saved == replacement) logged else logBody(logged, saved, replacement), retained)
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
        val parts = message.messages(3)
        val text = bodyParts(parts, entry)
        if (entry.before.isEmpty()) {
            return insertCaption(message, parts, text, entry)
        }
        val saved = requireNotNull(message.text(2))
        if (text.all { it == null }) {
            require(saved == entry.before)
            return message.rewrite(2 to listOf(entry.after.encodeToByteArray(throwOnInvalidSequence = true)))
        }
        val start = locate(text.filterNotNull(), entry.before)
        val end = start + entry.before.length
        // Direct multi-fragment edits and switching back to a version with text on both sides
        // of an attachment both map fragments onto the user's text slots in order.
        var position = 0
        val first = if (entry.textParts.size < 2) null else text.indices.firstOrNull { index ->
            val part = text[index] ?: return@firstOrNull false
            val match = position == start
            position += part.length
            match
        }
        val slots = if (first != null) {
            buildList {
                var pos = start
                for (index in first..text.lastIndex) {
                    val part = text[index] ?: continue
                    if (pos < end) {
                        add(index)
                        pos += part.length
                    } else if (part.isEmpty()) {
                        add(index)
                    }
                    if (size == entry.textParts.size) break
                }
            }
        } else emptyList()
        val restore = if (slots.size == entry.textParts.size &&
            slots.joinToString("") { text[it].orEmpty() } == entry.before
        ) slots.zip(entry.textParts).toMap() else emptyMap()
        var offset = 0
        var cursor = 0
        val last = text.indexOfLast { it != null }
        val rendered = StringBuilder()
        val updated = parts.mapIndexed { index, part ->
            val value = part.text(1) ?: return@mapIndexed part.rewrite()
            if (text[index] == null) {
                // Skip the complete host block in both representations. A quote inside
                // it can contain exactly the same words as the user's later caption.
                val at = saved.indexOf(value, cursor)
                require(at >= cursor)
                rendered.append(saved, cursor, at + value.length)
                cursor = at + value.length
                return@mapIndexed part.rewrite()
            }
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

    /** Insert caption text into a 0-text attachment-only USER_INPUT while keeping media and unknown fields intact. */
    private fun insertCaption(
        message: AgyProto,
        parts: List<AgyProto>,
        text: List<String?>,
        entry: AgyHistoryRewriter.Entry,
    ): ByteArray {
        val saved = message.text(2).orEmpty()
        val fragments = entry.textParts.takeIf { it.isNotEmpty() } ?: listOf(entry.after)
        if (text.all { it == null }) {
            if (parts.isEmpty()) {
                val rendered = if (saved.isEmpty()) entry.after else entry.after + saved
                var out = message.setBytes(2, rendered.encodeToByteArray(throwOnInvalidSequence = true))
                for (fragment in fragments) {
                    out = AgyProto(out).append(3, AgyProto.textField(1, fragment))
                }
                return out
            }
            val head = fragments.first()
            val tail = fragments.drop(1)
            val rendered = head + saved + tail.joinToString("")
            var out = AgyProto.lengthDelimited(3, AgyProto.textField(1, head)) +
                message.setBytes(2, rendered.encodeToByteArray(throwOnInvalidSequence = true))
            for (fragment in tail) {
                out += AgyProto.lengthDelimited(3, AgyProto.textField(1, fragment))
            }
            return out
        }
        val emptySlots = text.indices.filter { text[it] == "" }
        if (emptySlots.isNotEmpty() && text.filterNotNull().all { it.isEmpty() }) {
            val fill = if (fragments.size >= 2 && emptySlots.size >= fragments.size) {
                emptySlots.take(fragments.size).zip(fragments).toMap()
            } else mapOf(emptySlots.first() to entry.after)
            var cursor = 0
            val rendered = StringBuilder()
            val updated = parts.mapIndexed { index, part ->
                val value = text[index] ?: return@mapIndexed part.rewrite()
                val at = if (index == parts.lastIndex) saved.length else saved.indexOf(value, cursor)
                require(at >= cursor)
                rendered.append(saved, cursor, at)
                cursor = at
                val next = fill[index]
                if (next == null) part.rewrite() else {
                    rendered.append(next)
                    part.rewrite(1 to listOf(next.encodeToByteArray(throwOnInvalidSequence = true)))
                }
            }
            rendered.append(saved, cursor, saved.length)
            return message.rewrite(2 to listOf(rendered.toString().encodeToByteArray()), 3 to updated)
        }
        // Existing non-empty parts are host-prepended context (e.g. <earlier_conversation>). Append user text after them.
        var out = message.setBytes(2, (saved + entry.after).encodeToByteArray(throwOnInvalidSequence = true))
        for (fragment in fragments) {
            out = AgyProto(out).append(3, AgyProto.textField(1, fragment))
        }
        return out
    }
}

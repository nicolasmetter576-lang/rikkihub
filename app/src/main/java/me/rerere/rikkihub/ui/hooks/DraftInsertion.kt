package me.rerere.rikkihub.ui.hooks

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import me.rerere.ai.ui.UIMessage

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class DraftInsertUndo(
    val oldText: String,
    val oldStart: Int,
    val oldEnd: Int,
    val spans: List<Pair<Int, Int>>,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val stoppedQuotes: List<UIMessage.StoppedQuote> = emptyList(),
)

internal data class DraftInsertResult(
    val text: String,
    val caret: Int,
    val undos: List<DraftInsertUndo>,
)

internal data class DraftUndoResult(
    val text: String,
    val start: Int,
    val end: Int,
    val undos: List<DraftInsertUndo>,
)

internal object DraftInsertion {
    fun safeBoundary(text: String, index: Int): Int {
        val clamped = index.coerceIn(0, text.length)
        return if (clamped in 1 until text.length &&
            text[clamped - 1].isHighSurrogate() && text[clamped].isLowSurrogate()
        ) clamped + 1 else clamped
    }

    fun shiftRanges(
        undos: List<DraftInsertUndo>,
        from: Int,
        to: Int,
        newLength: Int,
    ): List<DraftInsertUndo> {
        if (undos.isEmpty()) return undos
        val delta = newLength - (to - from)
        return undos.mapNotNull { op ->
            val nextSpans = buildList {
                for ((a, b) in op.spans) {
                    if (a < from) {
                        val end = minOf(from, b)
                        if (a < end) add(a to end)
                    }
                    if (b > to) {
                        val start = maxOf(to, a) + delta
                        val end = b + delta
                        if (start < end) add(start to end)
                    }
                }
            }
            if (nextSpans.isEmpty()) return@mapNotNull null
            val quotes = op.stoppedQuotes.mapNotNull { quote ->
                when {
                    quote.end <= from -> quote
                    quote.start >= to -> quote.copy(start = quote.start + delta, end = quote.end + delta)
                    else -> null
                }
            }
            op.copy(spans = nextSpans, stoppedQuotes = quotes)
        }
    }

    /**
     * Inserts [entry] at the active cursor edge without overwriting any selected text,
     * allowing repeated identical inserts and per-insertion undo that preserves later manual edits.
     */
    fun insertAtCursor(
        text: String,
        selectionStart: Int,
        selectionEnd: Int,
        entry: String,
        undos: List<DraftInsertUndo>,
        stoppedQuotes: List<UIMessage.StoppedQuote> = emptyList(),
    ): DraftInsertResult {
        val clampedStart = selectionStart.coerceIn(0, text.length)
        val clampedEnd = selectionEnd.coerceIn(0, text.length)
        if (entry.isEmpty()) {
            return DraftInsertResult(text, clampedEnd, undos)
        }
        val at = safeBoundary(text, clampedEnd)
        val before = text.substring(0, at)
        val after = text.substring(at)
        val prefix = if (before.isNotEmpty() && !before.endsWith('\n')) "\n" else ""
        val suffix = if (after.isNotEmpty() && !after.startsWith('\n')) "\n" else ""
        val added = prefix + entry + suffix
        val shifted = shiftRanges(undos, at, at, added.length)
        val offset = at + prefix.length
        val op = DraftInsertUndo(
            oldText = text,
            oldStart = clampedStart,
            oldEnd = clampedEnd,
            spans = listOf(at to (at + added.length)),
            stoppedQuotes = stoppedQuotes.map { it.copy(start = it.start + offset, end = it.end + offset) },
        )
        return DraftInsertResult(
            text = before + added + after,
            caret = at + added.length,
            undos = shifted + op,
        )
    }

    /**
     * Updates tracked insertion spans after a manual edit from [oldText] to [newText]
     * so undoing a previous insert never deletes text the user typed later.
     */
    fun trackManualEdit(
        oldText: String,
        newText: String,
        undos: List<DraftInsertUndo>,
    ): List<DraftInsertUndo> {
        if (undos.isEmpty() || oldText == newText) return undos
        var left = 0
        val minLen = minOf(oldText.length, newText.length)
        while (left < minLen && oldText[left] == newText[left]) left++
        var right = 0
        val maxRight = minLen - left
        while (right < maxRight &&
            oldText[oldText.length - 1 - right] == newText[newText.length - 1 - right]
        ) right++
        val from = left
        val to = oldText.length - right
        val newLength = newText.length - left - right
        return shiftRanges(undos, from, to, newLength)
    }

    /**
     * Undoes only the most recent insertion while preserving any manual text written before,
     * inside, or after the inserted span.
     */
    fun undoLastInsert(
        text: String,
        caret: Int,
        undos: List<DraftInsertUndo>,
    ): DraftUndoResult? {
        if (undos.isEmpty()) return null
        val op = undos.last()
        var remaining = undos.dropLast(1)
        var current = text
        var nextCaret = caret.coerceIn(0, current.length)
        for ((rawA, rawB) in op.spans.asReversed()) {
            val a = rawA.coerceIn(0, current.length)
            val b = rawB.coerceIn(a, current.length)
            if (a >= b) continue
            current = current.removeRange(a, b)
            remaining = shiftRanges(remaining, a, b, 0)
            if (nextCaret > a) {
                nextCaret -= minOf(b, nextCaret) - a
            }
        }
        return if (current == op.oldText) {
            DraftUndoResult(
                text = current,
                start = op.oldStart.coerceIn(0, current.length),
                end = op.oldEnd.coerceIn(0, current.length),
                undos = remaining,
            )
        } else {
            val safe = safeBoundary(current, nextCaret)
            DraftUndoResult(
                text = current,
                start = safe,
                end = safe,
                undos = remaining,
            )
        }
    }

    /**
     * Returns the UTF-16 character offset in [text] matching the longest valid Unicode prefix
     * whose UTF-8 byte length is at most [retainedBytes].
     */
    fun utf8PrefixCharOffset(text: String, retainedBytes: Long): Int {
        if (retainedBytes <= 0L || text.isEmpty()) return 0
        var bytes = 0L
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            val isPair = ch.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()
            val charBytes = when {
                isPair -> 4L
                ch.code <= 0x7F -> 1L
                ch.code <= 0x7FF -> 2L
                else -> 3L
            }
            if (bytes + charBytes > retainedBytes) break
            bytes += charBytes
            index += if (isPair) 2 else 1
        }
        return index
    }

    fun utf8EndCharOffset(text: String, endBytes: Long): Int {
        if (endBytes <= 0L || text.isEmpty()) return 0
        var bytes = 0L
        var index = 0
        while (index < text.length && bytes < endBytes) {
            val ch = text[index]
            val isPair = ch.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()
            val charBytes = when {
                isPair -> 4L
                ch.code <= 0x7F -> 1L
                ch.code <= 0x7FF -> 2L
                else -> 3L
            }
            bytes += charBytes
            index += if (isPair) 2 else 1
        }
        return index
    }

    fun extractMissingSuffix(fullText: String, retainedBytes: Long?): String {
        if (retainedBytes == null || retainedBytes <= 0L) return fullText
        val offset = utf8PrefixCharOffset(fullText, retainedBytes)
        return if (offset >= fullText.length) "" else fullText.substring(offset)
    }

    /**
     * Extracts the union of unread UTF-8 byte ranges [start, end), aligned outward to valid
     * Unicode boundaries so split multi-byte characters are never dropped or duplicated.
     */
    fun extractMissingRanges(fullText: String, ranges: List<Pair<Long, Long>>): String {
        if (fullText.isEmpty() || ranges.isEmpty()) return ""
        val spans = ranges.mapNotNull { (startByte, endByte) ->
            if (endByte <= startByte) return@mapNotNull null
            val start = utf8PrefixCharOffset(fullText, startByte)
            val end = utf8EndCharOffset(fullText, endByte).coerceIn(start, fullText.length)
            if (start < end) start to end else null
        }.sortedBy { it.first }
        if (spans.isEmpty()) return ""
        val merged = mutableListOf<Pair<Int, Int>>()
        for ((start, end) in spans) {
            val prev = merged.lastOrNull()
            if (prev == null || start > prev.second) {
                merged += start to end
            } else if (end > prev.second) {
                merged[merged.lastIndex] = prev.first to end
            }
        }
        return merged.mapNotNull { (start, end) ->
            fullText.substring(start, end).takeIf { it.isNotEmpty() }
        }.joinToString("\n\n")
    }
}

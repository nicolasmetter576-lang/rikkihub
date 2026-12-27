package me.rerere.document

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet

internal enum class DocErrorKind { ENCRYPTED, UNSUPPORTED, TOO_LARGE, DAMAGED, EMPTY }

internal class DocParseException(
    val kind: DocErrorKind,
    val detail: String = "",
    cause: Throwable? = null,
) : Exception(if (detail.isNotEmpty()) "$kind: $detail" else kind.name, cause)

internal object DocParser {
    private const val MAX_CHAT_TEXT = 250_000
    private const val MAX_CLX_BYTES = 32 * 1024 * 1024
    private const val PIECE_CHUNK_BYTES = 16 * 1024
    private const val FC_LCB = 154
    private const val CHPX = FC_LCB + 12 * 8
    private const val CLX = FC_LCB + 33 * 8
    private val SUPPORTED_VERSIONS = setOf(0x00C1, 0x00D9, 0x0101, 0x010C, 0x0112)

    /** Chat attachment entry point: keeps the 250,000-char limit and `IllegalArgumentException` contract. */
    fun parse(doc: CfbStream, table: CfbStream): String = try {
        parse(doc, table, MAX_CHAT_TEXT)
    } catch (error: DocParseException) {
        throw IllegalArgumentException(error.message, error)
    }

    /** Shared Word 97-2003 parser preserving main story, hidden text, deleted revision, and field rules. */
    fun parse(doc: CfbStream, table: CfbStream, maxText: Int): String {
        if (doc.length < FC_LCB) damaged()
        if (doc.u16(0) != 0xA5EC || doc.u16(32) != 14 || doc.u16(62) != 22) damaged()
        val pairs = doc.u16(152)
        if (pairs !in 93..183) damaged()
        val extra = FC_LCB + pairs * 8
        if (extra + 2 > doc.length) damaged()
        val words = doc.u16(extra)
        val fibEnd = extra + 2 + words * 2
        if (fibEnd > doc.length) damaged()
        val version = doc.u16(if (words == 0) 2 else extra + 2)
        if (version !in SUPPORTED_VERSIONS) {
            throw DocParseException(DocErrorKind.UNSUPPORTED, "unsupported_doc_version_0x${version.toString(16)}")
        }
        val cbMac = doc.i32(64)
        if (cbMac !in fibEnd..doc.length) damaged()

        val main = doc.i32(76)
        if (main < 0) damaged()
        if (main == 0) throw DocParseException(DocErrorKind.EMPTY)
        if (main > maxText + 1) throw DocParseException(DocErrorKind.TOO_LARGE, "doc_text_too_large")
        val other = intArrayOf(80, 84, 92, 96, 100, 104).sumOf { offset ->
            val count = doc.i32(offset)
            if (count < 0) damaged()
            count.toLong()
        }
        val finalCp = if (other == 0L) main.toLong() else main + other + 1L
        val invisible = hiddenRuns(doc, cbMac, table)

        // CLX contains optional property groups followed by the one current piece table.
        val clxStart = doc.i32(CLX)
        val clxSize = doc.i32(CLX + 4)
        if (clxStart < 0 || clxSize < 21 || clxSize > table.length - clxStart) damaged()
        if (clxSize > MAX_CLX_BYTES) throw DocParseException(DocErrorKind.TOO_LARGE, "doc_clx_too_large")
        val tbl = ByteBuffer.wrap(table.readBytes(clxStart, clxSize)).order(ByteOrder.LITTLE_ENDIAN)
        var at = 0
        val end = clxSize
        val groups = BitSet()
        var groupCount = 0
        while (at < end && tbl.u8(at) == 1) {
            if (at + 3 > end) damaged()
            val length = tbl.u16(at + 1)
            at += 3
            if (groupCount >= 32768 || length > 0x3FA2 || length > end - at) damaged()
            if (hiddenProperties(tbl, at, at + length)) groups.set(groupCount)
            groupCount++
            at += length
        }
        if (end - at < 21 || tbl.u8(at) != 2) damaged()
        val length = tbl.getInt(at + 1)
        at += 5
        if (length != end - at || (length - 4) % 12 != 0) damaged()
        val pieces = (length - 4) / 12
        val records = at + (pieces + 1) * 4
        if (tbl.getInt(at) != 0 || tbl.getInt(records - 4).toLong() != finalCp) damaged()

        val text = StringBuilder(minOf(main, maxOf(cbMac, 1024)))
        val chunkBuf = ByteArray(PIECE_CHUNK_BYTES)
        val fields = ArrayDeque<Boolean>()
        var instructions = 0
        var cp = 0
        for (index in 0 until pieces) {
            val next = tbl.getInt(at + (index + 1) * 4)
            if (next <= cp) damaged()
            val pcd = records + index * 8
            val fc = tbl.getInt(pcd + 2)
            val compressed = fc and 0x40000000 != 0
            val location = fc and 0x3FFFFFFF
            if (compressed && location % 2 != 0) damaged()
            val start = if (compressed) location / 2 else location
            val width = if (compressed) 1 else 2
            if (start < fibEnd || next - cp > (cbMac - start) / width) damaged()
            val prm = tbl.u16(pcd + 6)
            val hidden = if (prm and 1 != 0) {
                if (prm ushr 1 >= groupCount) damaged()
                groups[prm ushr 1]
            } else {
                val property = (prm ushr 1) and 0x7F
                (property == 0x41 || property == 0x43 || property == 0x51 || property == 0x5C || property == 0x7B) &&
                    prm ushr 8 != 0
            }
            // A single piece may straddle the end of the main story and the start of a subdocument.
            val pieceEnd = minOf(next, main)
            if (cp < pieceEnd) {
                val maxCharsPerChunk = chunkBuf.size / width
                var hiddenIndex = invisible.firstAtOrAfter(start)
                val hiddenCount = invisible.count()
                var pos = cp
                while (pos < pieceEnd) {
                    val count = minOf(maxCharsPerChunk, pieceEnd - pos)
                    val baseOffset = start + (pos - cp) * width
                    doc.readInto(baseOffset, chunkBuf, 0, count * width)
                    for (i in 0 until count) {
                        val offset = baseOffset + i * width
                        while (hiddenIndex < hiddenCount && offset >= invisible.endAt(hiddenIndex)) hiddenIndex++
                        val isInvisible = hiddenIndex < hiddenCount && offset >= invisible.startAt(hiddenIndex)
                        val ch = if (compressed) {
                            expand(chunkBuf[i].toInt() and 0xFF)
                        } else {
                            ((chunkBuf[i * 2].toInt() and 0xFF) or ((chunkBuf[i * 2 + 1].toInt() and 0xFF) shl 8)).toChar()
                        }
                        when (ch) {
                            '\u0013' -> {
                                fields.addLast(true)
                                instructions++
                            }
                            '\u0014' -> {
                                if (fields.isEmpty() || !fields.removeLast()) damaged()
                                fields.addLast(false)
                                instructions--
                            }
                            '\u0015' -> {
                                if (fields.isEmpty()) damaged()
                                if (fields.removeLast()) instructions--
                            }
                            else -> {
                                if (instructions != 0 || hidden || isInvisible) continue
                                when (ch) {
                                    in '\u0001'..'\u0005', '\u0008', '\u001F' -> Unit
                                    '\u0007', '\n', '\u000B', '\u000C', '\r', '\u000E' -> text.append('\n')
                                    '\t' -> text.append('\t')
                                    '\u001E' -> text.append('\u2011')
                                    else -> {
                                        if (ch.isISOControl() || ch == '\uFFFE' || ch == '\uFFFF') damaged()
                                        text.append(ch)
                                    }
                                }
                            }
                        }
                    }
                    pos += count
                }
            }
            cp = next
        }
        if (!fields.isEmpty()) damaged()
        if (text.isBlank()) throw DocParseException(DocErrorKind.EMPTY)
        if (!hasValidSurrogates(text)) damaged()
        val result = text.toString().trimEnd('\n')
        if (result.length > maxText) throw DocParseException(DocErrorKind.TOO_LARGE, "doc_text_too_large")
        return result
    }

    // Direct deletion and hidden-text properties are indexed by file offset, not logical character order.
    private fun hiddenRuns(doc: CfbStream, cbMac: Int, table: CfbStream): HiddenRanges {
        val size = doc.i32(CHPX + 4)
        if (size == 0) return HiddenRanges.EMPTY
        val start = doc.i32(CHPX)
        if (start < 0 || size < 12 || size > table.length - start || (size - 4) % 8 != 0) damaged()
        val pages = (size - 4) / 8
        if (pages > cbMac / 512) damaged()
        val chpxTable = ByteBuffer.wrap(table.readBytes(start, size)).order(ByteOrder.LITTLE_ENDIAN)
        val numbers = 4 * (pages + 1)
        val fkpBytes = ByteArray(512)
        val fkp = ByteBuffer.wrap(fkpBytes).order(ByteOrder.LITTLE_ENDIAN)
        val spans = ArrayList<Long>()
        for (page in 0 until pages) {
            val lower = chpxTable.getInt(page * 4)
            val upper = chpxTable.getInt(page * 4 + 4)
            if (lower < 0 || upper <= lower || upper > cbMac) damaged()
            val base = (chpxTable.getInt(numbers + page * 4) and 0x3FFFFF).toLong() * 512L
            if (base + 512L > cbMac.toLong()) damaged()
            doc.readInto(base.toInt(), fkpBytes, 0, 512)
            val runs = fkp.u8(511)
            if (runs !in 1..101) damaged()
            val offsets = 4 * (runs + 1)
            for (run in 0 until runs) {
                val first = fkp.getInt(run * 4)
                val last = fkp.getInt(run * 4 + 4)
                if (first < 0 || last <= first) damaged()
                val delta = fkp.u8(offsets + run) * 2
                if (delta == 0 || first >= upper || last <= lower) continue
                val chpx = delta
                val end = chpx + 1 + fkp.u8(chpx)
                if (chpx < offsets + runs || end > 511) damaged()
                if (hiddenProperties(fkp, chpx + 1, end)) {
                    val s = maxOf(first, lower)
                    val e = minOf(last, upper)
                    if (s < e) spans.add((s.toLong() shl 32) or (e.toLong() and 0xFFFFFFFFL))
                }
            }
        }
        if (spans.isEmpty()) return HiddenRanges.EMPTY
        spans.sort()
        val merged = IntArray(spans.size * 2)
        var outCount = 0
        var curStart = (spans[0] ushr 32).toInt()
        var curEnd = spans[0].toInt()
        for (i in 1 until spans.size) {
            val s = (spans[i] ushr 32).toInt()
            val e = spans[i].toInt()
            if (s <= curEnd) {
                if (e > curEnd) curEnd = e
            } else {
                merged[outCount * 2] = curStart
                merged[outCount * 2 + 1] = curEnd
                outCount++
                curStart = s
                curEnd = e
            }
        }
        merged[outCount * 2] = curStart
        merged[outCount * 2 + 1] = curEnd
        outCount++
        return HiddenRanges(merged.copyOf(outCount * 2))
    }

    private fun hiddenProperties(data: ByteBuffer, start: Int, end: Int): Boolean {
        var at = start
        while (at < end) {
            if (end - at < 3) damaged()
            val sprm = data.u16(at)
            at += 2
            val value = data.u8(at)
            when (sprm) {
                0x0800, 0x0802, 0x0818, 0x083C, 0x2A90 -> if (value != 0) return true
            }
            at += when (sprm ushr 13) {
                0, 1 -> 1
                2, 4, 5 -> 2
                3 -> 4
                6 -> when (sprm) {
                    0xD608 -> {
                        if (at + 2 > end) damaged()
                        1 + data.u16(at)
                    }
                    0xC615 -> {
                        if (value == 255) damaged()
                        1 + value
                    }
                    else -> 1 + value
                }
                else -> 3
            }
            if (at > end) damaged()
        }
        return false
    }

    private fun hasValidSurrogates(text: CharSequence): Boolean {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return false
                i += 2
            } else if (ch.isLowSurrogate()) {
                return false
            } else {
                i++
            }
        }
        return true
    }

    private fun expand(value: Int) = when (value) {
        in 0x82..0x8C -> "‚ƒ„…†‡ˆ‰Š‹Œ"[value - 0x82]
        in 0x91..0x9C -> "‘’“”•–—˜™š›œ"[value - 0x91]
        0x9F -> 'Ÿ'
        else -> value.toChar()
    }

    private fun damaged(): Nothing = throw DocParseException(DocErrorKind.DAMAGED)

    private fun ByteBuffer.u8(offset: Int) = get(offset).toInt() and 0xFF
    private fun ByteBuffer.u16(offset: Int) = getShort(offset).toInt() and 0xFFFF

    private class HiddenRanges(private val bounds: IntArray) {
        fun count(): Int = bounds.size / 2
        fun startAt(index: Int): Int = bounds[index * 2]
        fun endAt(index: Int): Int = bounds[index * 2 + 1]

        fun firstAtOrAfter(offset: Int): Int {
            var lo = 0
            var hi = bounds.size / 2
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (bounds[mid * 2 + 1] <= offset) lo = mid + 1 else hi = mid
            }
            return lo
        }

        companion object {
            val EMPTY = HiddenRanges(IntArray(0))
        }
    }
}

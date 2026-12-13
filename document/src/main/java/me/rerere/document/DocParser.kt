package me.rerere.document

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet

internal object DocParser {
    private const val MAX_TEXT = 250_000
    private const val FC_LCB = 154
    private const val CHPX = FC_LCB + 12 * 8
    private const val CLX = FC_LCB + 33 * 8

    fun parse(word: ByteArray, table: ByteArray): String {
        val doc = ByteBuffer.wrap(word).order(ByteOrder.LITTLE_ENDIAN)
        val tbl = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN)
        require(doc.u16(0) == 0xA5EC && doc.u16(32) == 14 && doc.u16(62) == 22)
        val pairs = doc.u16(152)
        require(pairs in 93..183)
        val extra = FC_LCB + pairs * 8
        val words = doc.u16(extra)
        val version = doc.u16(if (words == 0) 2 else extra + 2)
        require(version in setOf(0x00C1, 0x00D9, 0x0101, 0x010C, 0x0112))
        val fibEnd = extra + 2 + words * 2
        val cbMac = doc.getInt(64)
        require(cbMac in fibEnd..word.size)
        doc.limit(cbMac)

        val main = doc.getInt(76)
        require(main in 1..MAX_TEXT + 1)
        val other = intArrayOf(80, 84, 92, 96, 100, 104).sumOf {
            val count = doc.getInt(it)
            require(count >= 0)
            count.toLong()
        }
        val finalCp = if (other == 0L) main.toLong() else main + other + 1L
        val invisible = hiddenRuns(doc, tbl)

        // CLX contains optional property groups followed by the one current piece table.
        var at = doc.getInt(CLX)
        val size = doc.getInt(CLX + 4)
        require(at >= 0 && size in 21..table.size - at)
        val end = at + size
        val groups = BitSet()
        var groupCount = 0
        while (at < end && tbl.u8(at) == 1) {
            val length = tbl.u16(at + 1)
            at += 3
            require(groupCount < 32768 && length <= 0x3FA2 && length <= end - at)
            if (hiddenProperties(tbl, at, at + length)) groups.set(groupCount)
            groupCount++
            at += length
        }
        require(end - at >= 21 && tbl.u8(at) == 2)
        val length = tbl.getInt(at + 1)
        at += 5
        require(length == end - at && (length - 4) % 12 == 0)
        val pieces = (length - 4) / 12
        val records = at + (pieces + 1) * 4
        require(tbl.getInt(at) == 0 && tbl.getInt(records - 4).toLong() == finalCp)

        val text = StringBuilder(main)
        val fields = ArrayDeque<Boolean>()
        var instructions = 0
        var cp = 0
        for (index in 0 until pieces) {
            val next = tbl.getInt(at + (index + 1) * 4)
            require(next > cp)
            val pcd = records + index * 8
            val fc = tbl.getInt(pcd + 2)
            val compressed = fc and 0x40000000 != 0
            val location = fc and 0x3FFFFFFF
            if (compressed) require(location % 2 == 0)
            val start = if (compressed) location / 2 else location
            val width = if (compressed) 1 else 2
            require(start >= fibEnd && next - cp <= (cbMac - start) / width)
            val prm = tbl.u16(pcd + 6)
            val hidden = if (prm and 1 != 0) {
                require(prm ushr 1 < groupCount)
                groups[prm ushr 1]
            } else {
                val property = (prm ushr 1) and 0x7F
                (property == 0x41 || property == 0x43 || property == 0x51 || property == 0x5C || property == 0x7B) &&
                    prm ushr 8 != 0
            }
            // A single piece may straddle the end of the main story and the start of a subdocument.
            for (position in cp until minOf(next, main)) {
                val offset = start + (position - cp) * width
                val ch = if (compressed) expand(doc.u8(offset)) else doc.getChar(offset)
                when (ch) {
                    '\u0013' -> {
                        fields.addLast(true)
                        instructions++
                    }
                    '\u0014' -> {
                        require(fields.removeLast())
                        fields.addLast(false)
                        instructions--
                    }
                    '\u0015' -> if (fields.removeLast()) instructions--
                    else -> {
                        if (instructions != 0 || hidden || invisible[offset]) continue
                        when (ch) {
                            in '\u0001'..'\u0005', '\u0008', '\u001F' -> Unit
                            '\u0007', '\n', '\u000B', '\u000C', '\r', '\u000E' -> text.append('\n')
                            '\t' -> text.append('\t')
                            '\u001E' -> text.append('\u2011')
                            else -> {
                                require(!ch.isISOControl() && ch != '\uFFFE' && ch != '\uFFFF')
                                text.append(ch)
                            }
                        }
                    }
                }
            }
            cp = next
        }
        require(fields.isEmpty() && text.isNotBlank() && Charsets.UTF_16LE.newEncoder().canEncode(text))
        return text.toString().trimEnd('\n').also { require(it.length <= MAX_TEXT) }
    }

    // Direct deletion and hidden-text properties are indexed by file offset, not logical character order.
    private fun hiddenRuns(doc: ByteBuffer, table: ByteBuffer): BitSet {
        val hidden = BitSet()
        val size = doc.getInt(CHPX + 4)
        if (size == 0) return hidden
        val start = doc.getInt(CHPX)
        require(start >= 0 && size in 12..table.limit() - start && (size - 4) % 8 == 0)
        val pages = (size - 4) / 8
        require(pages <= doc.limit() / 512)
        val numbers = start + 4 * (pages + 1)
        for (page in 0 until pages) {
            val lower = table.getInt(start + page * 4)
            val upper = table.getInt(start + page * 4 + 4)
            require(lower >= 0 && upper > lower && upper <= doc.limit())
            val base = (table.getInt(numbers + page * 4) and 0x3FFFFF) * 512
            val runs = doc.u8(base + 511)
            require(runs in 1..101)
            val offsets = base + 4 * (runs + 1)
            for (run in 0 until runs) {
                val first = doc.getInt(base + run * 4)
                val last = doc.getInt(base + run * 4 + 4)
                require(first >= 0 && last > first)
                val delta = doc.u8(offsets + run) * 2
                if (delta == 0 || first >= upper || last <= lower) continue
                val chpx = base + delta
                val end = chpx + 1 + doc.u8(chpx)
                require(chpx >= offsets + runs && end <= base + 511)
                if (hiddenProperties(doc, chpx + 1, end)) hidden.set(maxOf(first, lower), minOf(last, upper))
            }
        }
        return hidden
    }

    private fun hiddenProperties(data: ByteBuffer, start: Int, end: Int): Boolean {
        var at = start
        while (at < end) {
            require(end - at >= 3)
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
                    0xD608 -> 1 + data.u16(at)
                    0xC615 -> 1 + value.also { require(it != 255) }
                    else -> 1 + value
                }
                else -> 3
            }
            require(at <= end)
        }
        return false
    }

    private fun expand(value: Int) = when (value) {
        in 0x82..0x8C -> "‚ƒ„…†‡ˆ‰Š‹Œ"[value - 0x82]
        in 0x91..0x9C -> "‘’“”•–—˜™š›œ"[value - 0x91]
        0x9F -> 'Ÿ'
        else -> value.toChar()
    }

    private fun ByteBuffer.u8(offset: Int) = get(offset).toInt() and 0xFF
    private fun ByteBuffer.u16(offset: Int) = getShort(offset).toInt() and 0xFFFF
}

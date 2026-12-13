package me.rerere.document

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet

internal object XlsParser {
    private const val MAX_TEXT = 250_000
    private const val MAX_STRINGS = 100_000
    private const val MAX_WORKBOOK_BYTES = 32 * 1024 * 1024
    private const val BOF = 0x0809
    private const val EOF = 0x000A
    private const val CONTINUE = 0x003C
    private const val BOUNDSHEET = 0x0085
    private const val SST = 0x00FC
    private const val LABELSST = 0x00FD
    private const val LABEL = 0x0204
    private const val RSTRING = 0x00D6
    private const val NUMBER = 0x0203
    private const val RK = 0x027E
    private const val MULRK = 0x00BD
    private const val BOOLERR = 0x0205
    private const val FORMULA = 0x0006
    private const val STRING = 0x0207

    private data class Sheet(val offset: Int, val name: String, val visible: Boolean, val worksheet: Boolean)

    fun parse(workbook: ByteArray): String {
        require(workbook.size in 1..MAX_WORKBOOK_BYTES)
        val globals = Records(workbook, 0, workbook.size)
        globals.begin(0x0005)
        val sheets = mutableListOf<Sheet>()
        val strings = mutableListOf<String>()
        val data = globals.data
        while (true) {
            when (globals.next()) {
                BOF -> error("Unexpected workbook substream")
                EOF -> break
                BOUNDSHEET -> {
                    val offset = data.int
                    val visible = data.u8() and 3 == 0
                    val worksheet = data.u8() == 0
                    val length = data.u8()
                    require(length in 1..31 && sheets.size < 4096)
                    val name = globals.text(length)
                    require(name.none { it.isISOControl() || it == '[' || it == ']' })
                    sheets += Sheet(offset, name, visible, worksheet)
                }
                SST -> {
                    val total = data.int
                    val count = data.int
                    require(strings.isEmpty() && count in 0..MAX_STRINGS && count <= total)
                    var chars = 0
                    repeat(count) {
                        if (!data.hasRemaining()) require(globals.next() == CONTINUE)
                        val value = globals.text(data.u16(), rich = true)
                        chars += value.length
                        require(chars <= 4 * 1024 * 1024)
                        strings += value
                    }
                }
            }
        }

        // Tab order can differ from stream order. Bound every sheet by its physical successor.
        val offsets = sheets.map { it.offset }.sorted()
        val ends = mutableMapOf<Int, Int>()
        offsets.forEachIndexed { index, start ->
            val end = offsets.getOrNull(index + 1) ?: workbook.size
            require(start >= data.limit() && start < end && end <= workbook.size)
            ends[start] = end
        }
        val output = StringBuilder()
        var omittedHidden = false
        var hasCells = false
        for (sheet in sheets) {
            if (!sheet.visible) {
                omittedHidden = true
                continue
            }
            if (!sheet.worksheet) continue
            val records = Records(workbook, sheet.offset, ends.getValue(sheet.offset))
            val hiddenRows = BitSet()
            val hiddenColumns = BitSet()
            var dialog = false
            records.sheet { type, record ->
                val start = record.position()
                when (type) {
                    0x0081 -> dialog = record.u16() and 0x10 != 0 // WsBool
                    0x0208 -> { // Row
                        val row = record.u16()
                        val flags = record.getShort(start + 12).toInt()
                        if (flags and 0x20 != 0 || (flags and 0x40 != 0 && record.getShort(start + 6).toInt() == 0)) {
                            hiddenRows.set(row)
                        }
                    }
                    0x007D -> { // ColInfo
                        val first = record.u16()
                        val last = record.u16()
                        require(first <= last && last <= 256)
                        val width = record.u16()
                        if (record.getShort(start + 8).toInt() and 1 != 0 || width == 0) {
                            hiddenColumns.set(first, last + 1)
                        }
                    }
                }
            }
            if (dialog) continue
            if (!hiddenRows.isEmpty || !hiddenColumns.isEmpty) omittedHidden = true
            output.append("[Sheet: ").append(sheet.name).appendLine("]")
            require(output.length <= MAX_TEXT)
            var lastRow = -1
            fun emit(row: Int, column: Int, value: String) {
                if (value.isEmpty()) return
                if (lastRow >= 0) output.append(if (row == lastRow) '\t' else '\n')
                if (column >= 26) output.append('A' + (column / 26 - 1))
                output.append('A' + (column % 26)).append(row + 1).append('=')
                require(value.length <= MAX_TEXT - output.length)
                output.append(value.replace("\\", "\\\\").replace("\t", "\\t")
                    .replace("\n", "\\n").replace("\r", "\\r"))
                require(output.length <= MAX_TEXT)
                lastRow = row
                hasCells = true
            }

            records.sheet { type, record ->
                when (type) {
                    MULRK -> {
                        val row = record.u16()
                        val first = record.u16()
                        val last = record.getShort(record.limit() - 2).toInt()
                        require(first <= last && last <= 255 && record.remaining() == (last - first + 1) * 6 + 2)
                        if (hiddenRows[row]) return@sheet
                        for (column in first..last) {
                            record.short // XF
                            val raw = record.int
                            if (!hiddenColumns[column]) emit(row, column, rk(raw))
                        }
                    }
                    NUMBER, RK, LABELSST, LABEL, RSTRING, BOOLERR, FORMULA -> {
                        val row = record.u16()
                        val column = record.u16()
                        require(column <= 255)
                        if (hiddenRows[row] || hiddenColumns[column]) return@sheet
                        record.short // XF
                        val value = when (type) {
                            NUMBER -> number(record.double)
                            RK -> rk(record.int)
                            LABELSST -> strings[record.int]
                            LABEL, RSTRING -> records.text(record.u16())
                            BOOLERR -> booleanOrError(record.u8(), record.u8())
                            else -> records.cachedFormula()
                        }
                        emit(row, column, value)
                    }
                }
            }
            if (lastRow >= 0) output.appendLine()
        }
        require(hasCells)
        if (omittedHidden) output.appendLine("[Hidden sheets, rows or columns omitted]")
        require(output.length <= MAX_TEXT)
        return output.toString()
    }

    private fun ByteBuffer.u8() = get().toInt() and 0xFF
    private fun ByteBuffer.u16() = short.toInt() and 0xFFFF

    private fun number(value: Double, hundredths: Boolean = false): String {
        require(value.isFinite())
        val decimal = BigDecimal.valueOf(value)
        return (if (hundredths) decimal.movePointLeft(2) else decimal).stripTrailingZeros().toPlainString()
    }

    private fun rk(raw: Int): String {
        val value = if (raw and 2 != 0) (raw shr 2).toDouble() else Double.fromBits((raw and -4).toLong() shl 32)
        return number(value, hundredths = raw and 1 != 0)
    }

    private fun booleanOrError(value: Int, kind: Int): String = when (kind) {
        0 -> when (value) {
            0 -> "FALSE"
            1 -> "TRUE"
            else -> error("Invalid Boolean")
        }
        1 -> when (value) {
            0x00 -> "#NULL!"
            0x07 -> "#DIV/0!"
            0x0F -> "#VALUE!"
            0x17 -> "#REF!"
            0x1D -> "#NAME?"
            0x24 -> "#NUM!"
            0x2A -> "#N/A"
            0x2B -> "#GETTING_DATA"
            else -> error("Invalid Excel error")
        }
        else -> error("Invalid BoolErr")
    }

    private class Records(bytes: ByteArray, private val start: Int, private val end: Int) {
        val data: ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        fun begin(type: Int) {
            data.limit(start)
            require(next() == BOF && data.remaining() >= 16 && data.u16() == 0x0600 && data.u16() == type)
        }

        fun next(): Int {
            val offset = data.limit()
            data.limit(end)
            data.position(offset)
            val type = data.u16()
            val size = data.u16()
            require(type != 0x002F && size <= 8224 && size <= data.remaining()) // FilePass
            data.limit(data.position() + size)
            return type
        }

        fun sheet(visit: (Int, ByteBuffer) -> Unit) {
            begin(0x0010)
            var depth = 0
            while (true) {
                when (val type = next()) {
                    BOF -> depth++ // Embedded charts have their own cells.
                    EOF -> if (depth == 0) return else depth--
                    else -> if (depth == 0) visit(type, data)
                }
            }
        }

        fun text(length: Int, rich: Boolean = false): String {
            require(length <= 32767)
            val flags = data.u8()
            var wide = flags and 1 != 0
            val runs = if (rich && flags and 8 != 0) data.u16() else 0
            val phonetics = if (rich && flags and 4 != 0) data.int else 0
            require(phonetics in 0..MAX_WORKBOOK_BYTES)
            val chars = CharArray(length)
            for (i in chars.indices) {
                // A Continue that splits characters starts with a new compression flag.
                if (!data.hasRemaining()) {
                    require(next() == CONTINUE)
                    wide = data.u8() and 1 != 0
                }
                chars[i] = if (wide) data.char else data.u8().toChar()
            }
            var skip = runs * 4 + phonetics
            while (skip > 0) {
                if (!data.hasRemaining()) require(next() == CONTINUE)
                val chunk = minOf(skip, data.remaining())
                data.position(data.position() + chunk)
                skip -= chunk
            }
            return chars.concatToString()
        }

        fun cachedFormula(): String {
            val bits = data.long
            val value = if (bits ushr 48 != 0xFFFFL) {
                number(Double.fromBits(bits))
            } else {
                when (val kind = bits.toInt() and 0xFF) {
                    0 -> formulaString()
                    1, 2 -> booleanOrError((bits ushr 16).toInt() and 0xFF, kind - 1)
                    3 -> ""
                    else -> error("Invalid cached formula")
                }
            }
            return if (value.isEmpty()) "[formula without cached result]" else "$value [cached]"
        }

        private fun formulaString(): String {
            val offset = data.limit()
            // Array, Table or ShrFmla can occur between the formula and its cached string.
            val type = when (val following = next()) {
                0x0221, 0x0236, 0x04BC -> next()
                else -> following
            }
            if (type == STRING) return text(data.u16())
            data.limit(offset)
            return ""
        }
    }
}

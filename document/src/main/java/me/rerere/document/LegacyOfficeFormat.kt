package me.rerere.document

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.BitSet

enum class LegacyOfficeFormat {
    DOC, XLS, ENCRYPTED, INVALID, UNSUPPORTED;

    companion object {
        private const val MAX_CHAT_FILE_BYTES = 20L * 1024 * 1024

        fun parse(file: File): String {
            require(file.length() in 1L..MAX_CHAT_FILE_BYTES)
            return FileSource(file).use { source -> CompoundFile(source).text() }
        }

        fun identify(bytes: ByteArray): LegacyOfficeFormat = try {
            ArraySource(bytes).use { source -> CompoundFile(source).identify() }
        } catch (_: IllegalArgumentException) {
            INVALID
        } catch (_: IndexOutOfBoundsException) {
            INVALID
        }

        /**
         * Checks whether [head] carries the fixed MS-CFB v3/v4 header structure (bytes 0..75
         * before the DIFAT array) rather than just a bare OLE magic prefix.
         */
        internal fun hasCfbHeader(head: ByteArray): Boolean {
            if (head.size < CFB_FIXED_HEADER_BYTES) return false
            if (head.i64Le(0) != CFB_SIGNATURE) return false
            val major = head.u16Le(26)
            val sectorShift = when (major) {
                3 -> 9
                4 -> 12
                else -> return false
            }
            if (head.u16Le(28) != 0xFFFE) return false
            if (head.u16Le(30) != sectorShift || head.u16Le(32) != 6) return false
            if (head.i32Le(44) < 1 || head.i32Le(48) < 0) return false
            if (head.i32Le(56) != MINI_CUTOFF) return false
            return head.i32Le(64) >= 0 && head.i32Le(72) >= 0
        }

        /**
         * Reads a legacy `.doc` for whole-book import with separate file/character budgets and
         * structured failure reporting (encrypted, unsupported older Word version, too large,
         * empty, or damaged) without loading the full file into heap memory.
         */
        internal fun readDocForBook(file: File, maxFileBytes: Long, maxChars: Int): String {
            val size = file.length()
            if (size <= 0L) throw DocParseException(DocErrorKind.EMPTY)
            if (size > maxFileBytes) throw DocParseException(DocErrorKind.TOO_LARGE, "doc_file_too_large")
            return try {
                FileSource(file).use { source -> CompoundFile(source).readDocForBook(maxChars) }
            } catch (error: DocParseException) {
                throw error
            } catch (error: IllegalArgumentException) {
                throw DocParseException(DocErrorKind.DAMAGED, cause = error)
            } catch (error: IndexOutOfBoundsException) {
                throw DocParseException(DocErrorKind.DAMAGED, cause = error)
            } catch (error: IOException) {
                throw DocParseException(DocErrorKind.DAMAGED, cause = error)
            }
        }
    }
}

private const val END_OF_CHAIN = -2
private const val NO_STREAM = -1
private const val MINI_SECTOR = 64
private const val MINI_CUTOFF = 4096
private const val CFB_FIXED_HEADER_BYTES = 76
private val CFB_SIGNATURE = 0xE11AB1A1E011CFD0uL.toLong()

private fun ByteArray.u16Le(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

private fun ByteArray.i32Le(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or
        ((this[offset + 1].toInt() and 0xFF) shl 8) or
        ((this[offset + 2].toInt() and 0xFF) shl 16) or
        ((this[offset + 3].toInt() and 0xFF) shl 24)

private fun ByteArray.i64Le(offset: Int): Long {
    val lo = i32Le(offset).toLong() and 0xFFFFFFFFL
    val hi = i32Le(offset + 4).toLong()
    return lo or (hi shl 32)
}

private const val WORD97_IDENT = 0xA5EC
private const val WORD6_95_IDENT = 0xA5DC
private val OLD_WORD_IDENTS = setOf(0xA5DB, 0xA59B, 0xFE37, 0xFE34)

internal interface BinarySource : AutoCloseable {
    val size: Long
    fun readFully(position: Long, dst: ByteArray, dstOffset: Int, count: Int)
    fun u8(position: Long): Int
    fun u16(position: Long): Int
    fun i32(position: Long): Int
    fun i64(position: Long): Long
    override fun close() {}
}

private class ArraySource(private val bytes: ByteArray) : BinarySource {
    override val size: Long = bytes.size.toLong()

    private fun checkRange(position: Long, count: Int): Int {
        require(position >= 0L && count >= 0 && position + count <= size)
        return position.toInt()
    }

    override fun readFully(position: Long, dst: ByteArray, dstOffset: Int, count: Int) {
        val start = checkRange(position, count)
        if (count > 0) bytes.copyInto(dst, dstOffset, start, start + count)
    }

    override fun u8(position: Long): Int = bytes[checkRange(position, 1)].toInt() and 0xFF

    override fun u16(position: Long): Int {
        val p = checkRange(position, 2)
        return (bytes[p].toInt() and 0xFF) or ((bytes[p + 1].toInt() and 0xFF) shl 8)
    }

    override fun i32(position: Long): Int {
        val p = checkRange(position, 4)
        return (bytes[p].toInt() and 0xFF) or
            ((bytes[p + 1].toInt() and 0xFF) shl 8) or
            ((bytes[p + 2].toInt() and 0xFF) shl 16) or
            ((bytes[p + 3].toInt() and 0xFF) shl 24)
    }

    override fun i64(position: Long): Long {
        val lo = i32(position).toLong() and 0xFFFFFFFFL
        val hi = i32(position + 4).toLong()
        return lo or (hi shl 32)
    }
}

/** Random-access file source with a 32 KiB sliding read buffer to avoid whole-file heap copies. */
private class FileSource(file: File) : BinarySource {
    private val raf = RandomAccessFile(file, "r")
    override val size: Long = raf.length()
    private val buf = ByteArray(32 * 1024)
    private var bufStart = -1L
    private var bufEnd = -1L

    private fun fill(position: Long, minCount: Int): Int {
        require(position >= 0L && minCount >= 0 && position + minCount <= size)
        if (bufStart >= 0L && position >= bufStart && position + minCount <= bufEnd) {
            return (position - bufStart).toInt()
        }
        val toRead = minOf(buf.size.toLong(), size - position).toInt()
        raf.seek(position)
        var filled = 0
        while (filled < toRead) {
            val n = raf.read(buf, filled, toRead - filled)
            if (n < 0) throw IllegalArgumentException("Unexpected EOF")
            filled += n
        }
        bufStart = position
        bufEnd = position + filled
        return 0
    }

    override fun readFully(position: Long, dst: ByteArray, dstOffset: Int, count: Int) {
        require(position >= 0L && count >= 0 && position + count <= size)
        if (count == 0) return
        if (bufStart >= 0L && position >= bufStart && position + count <= bufEnd) {
            val start = (position - bufStart).toInt()
            buf.copyInto(dst, dstOffset, start, start + count)
            return
        }
        if (count <= buf.size) {
            val start = fill(position, count)
            buf.copyInto(dst, dstOffset, start, start + count)
            return
        }
        raf.seek(position)
        raf.readFully(dst, dstOffset, count)
    }

    override fun u8(position: Long): Int = buf[fill(position, 1)].toInt() and 0xFF

    override fun u16(position: Long): Int {
        val p = fill(position, 2)
        return (buf[p].toInt() and 0xFF) or ((buf[p + 1].toInt() and 0xFF) shl 8)
    }

    override fun i32(position: Long): Int {
        val p = fill(position, 4)
        return (buf[p].toInt() and 0xFF) or
            ((buf[p + 1].toInt() and 0xFF) shl 8) or
            ((buf[p + 2].toInt() and 0xFF) shl 16) or
            ((buf[p + 3].toInt() and 0xFF) shl 24)
    }

    override fun i64(position: Long): Long {
        val lo = i32(position).toLong() and 0xFFFFFFFFL
        val hi = i32(position + 4).toLong()
        return lo or (hi shl 32)
    }

    override fun close() {
        raf.close()
    }
}

/** Stream view over a CFB sector or mini-sector chain, reading slices on demand. */
internal class CfbStream(
    private val source: BinarySource,
    val length: Int,
    private val block: Int,
    private val locations: LongArray,
) {
    fun u8(position: Int): Int {
        require(position in 0 until length)
        return source.u8(locations[position / block] + position % block)
    }

    fun u16(position: Int): Int {
        require(position >= 0 && position + 2 <= length)
        val inBlock = position % block
        if (inBlock + 2 <= block) {
            return source.u16(locations[position / block] + inBlock)
        }
        val low = source.u8(locations[position / block] + inBlock)
        val high = source.u8(locations[(position + 1) / block] + (position + 1) % block)
        return low or (high shl 8)
    }

    fun i32(position: Int): Int {
        require(position >= 0 && position + 4 <= length)
        val inBlock = position % block
        if (inBlock + 4 <= block) {
            return source.i32(locations[position / block] + inBlock)
        }
        return u8(position) or
            (u8(position + 1) shl 8) or
            (u8(position + 2) shl 16) or
            (u8(position + 3) shl 24)
    }

    fun readInto(position: Int, dst: ByteArray, dstOffset: Int, count: Int) {
        require(position >= 0 && count >= 0 && position + count <= length)
        var pos = position
        var out = dstOffset
        var remaining = count
        while (remaining > 0) {
            val blockIndex = pos / block
            val inBlock = pos % block
            val chunk = minOf(remaining, block - inBlock)
            source.readFully(locations[blockIndex] + inBlock, dst, out, chunk)
            pos += chunk
            out += chunk
            remaining -= chunk
        }
    }

    fun readBytes(position: Int, count: Int): ByteArray {
        val result = ByteArray(count)
        readInto(position, result, 0, count)
        return result
    }

    fun bytes(): ByteArray = readBytes(0, length)
}

/** Only direct children of the CFB root identify the outer document. */
private class CompoundFile(private val source: BinarySource) {
    private val major = source.u16(26)
    private val sectorSize = when (major) {
        3 -> 512
        4 -> 4096
        else -> throw IllegalArgumentException()
    }
    private val sectors = run {
        require(source.size >= sectorSize * 3L && source.size % sectorSize == 0L)
        val count = source.size / sectorSize - 1L
        require(count in 2L..Int.MAX_VALUE.toLong())
        count.toInt()
    }
    private val used = BitSet()
    private val usedMini = BitSet()

    init {
        require(source.i64(0) == CFB_SIGNATURE && source.u16(28) == 0xfffe)
        require(source.u16(30) == sectorSize.countTrailingZeroBits() && source.u16(32) == 6 && source.i32(56) == MINI_CUTOFF)
    }

    private fun claim(sector: Int): Long {
        require(sector in 0 until sectors && !used[sector])
        used.set(sector)
        return (sector + 1L) * sectorSize
    }

    private val fat = run {
        val count = source.i32(44)
        val entries = sectorSize / 4
        require(count in 1..sectors && count.toLong() * entries >= sectors)
        val locations = LongArray(count)
        var filled = 0
        for (i in 0 until minOf(109, count)) locations[filled++] = claim(source.i32(76L + 4L * i))
        var next = source.i32(68)
        val extensions = source.i32(72)
        require(extensions in 0..sectors)
        repeat(extensions) {
            val start = claim(next)
            for (i in 0 until minOf(entries - 1, count - filled)) {
                locations[filled++] = claim(source.i32(start + i * 4L))
            }
            next = source.i32(start + sectorSize - 4L)
        }
        require(filled == count && (extensions == 0 || next == END_OF_CHAIN))
        val table = IntArray(sectors)
        val sectorBuf = ByteArray(sectorSize)
        var sectorIndex = 0
        for (fatIndex in 0 until count) {
            source.readFully(locations[fatIndex], sectorBuf, 0, sectorSize)
            val limit = minOf(entries, sectors - sectorIndex)
            for (i in 0 until limit) {
                val base = i * 4
                table[sectorIndex++] = (sectorBuf[base].toInt() and 0xFF) or
                    ((sectorBuf[base + 1].toInt() and 0xFF) shl 8) or
                    ((sectorBuf[base + 2].toInt() and 0xFF) shl 16) or
                    ((sectorBuf[base + 3].toInt() and 0xFF) shl 24)
            }
        }
        table
    }

    private fun sectorsOf(first: Int): LongArray {
        val result = ArrayList<Long>()
        var id = first
        while (id != END_OF_CHAIN) {
            result.add(claim(id))
            id = fat[id]
        }
        return LongArray(result.size) { result[it] }
    }

    private val directory = sectorsOf(source.i32(48))
    private fun entry(id: Int): Long {
        val perSector = sectorSize / 128
        require(id in 0 until directory.size * perSector)
        return directory[id / perSector] + (id % perSector) * 128L
    }

    private fun streamSize(offset: Long): Int {
        val length = if (major == 3) source.i32(offset + 120).toLong() else source.i64(offset + 120)
        require(length in 0L..source.size && length <= Int.MAX_VALUE.toLong())
        return length.toInt()
    }

    private val miniFat by lazy {
        sectorsOf(source.i32(60)).also { require(it.size == source.i32(64)) }
    }
    private val miniStream by lazy {
        sectorsOf(source.i32(entry(0) + 116)).also {
            require(it.size == (streamSize(entry(0)) + sectorSize - 1) / sectorSize)
        }
    }

    private fun openStream(offset: Long): CfbStream {
        val length = streamSize(offset)
        val block = if (length < MINI_CUTOFF) MINI_SECTOR else sectorSize
        val first = source.i32(offset + 116)
        val locations = if (block == sectorSize) {
            sectorsOf(first)
        } else {
            val result = ArrayList<Long>()
            val miniLimit = streamSize(entry(0)) / MINI_SECTOR
            var id = first
            while (id != END_OF_CHAIN) {
                require(id in 0 until miniLimit && !usedMini[id])
                usedMini.set(id)
                val position = id * MINI_SECTOR
                result.add(miniStream[position / sectorSize] + position % sectorSize)
                id = source.i32(miniFat[id * 4 / sectorSize] + id * 4 % sectorSize)
            }
            LongArray(result.size) { result[it] }
        }
        require(locations.size == (length + block - 1) / block)
        return CfbStream(source, length, block, locations)
    }

    private fun rootStreams(): Map<String, Long>? {
        val root = entry(0)
        require(source.u8(root + 66) == 5)
        val pending = ArrayDeque<Int>()
        val seen = BitSet()
        val streams = HashMap<String, Long>()
        val nameBuf = ByteArray(64)
        pending.add(source.i32(root + 76))
        while (pending.isNotEmpty()) {
            val id = pending.removeLast()
            if (id == NO_STREAM) continue
            val offset = entry(id)
            require(!seen[id])
            seen.set(id)
            pending.add(source.i32(offset + 68))
            pending.add(source.i32(offset + 72))
            when (source.u8(offset + 66)) {
                1 -> continue
                2 -> {
                    val length = source.u16(offset + 64)
                    require(length in 4..64 && length % 2 == 0 && source.u16(offset + length - 2) == 0)
                    source.readFully(offset, nameBuf, 0, length - 2)
                    val name = String(nameBuf, 0, length - 2, Charsets.UTF_16LE).lowercase()
                    require(streams.put(name, offset) == null)
                }
                else -> return null
            }
        }
        return streams
    }

    private lateinit var primary: CfbStream
    private lateinit var tableStream: CfbStream

    fun text(): String = when (identify()) {
        LegacyOfficeFormat.DOC -> DocParser.parse(primary, tableStream)
        LegacyOfficeFormat.XLS -> XlsParser.parse(primary.bytes())
        else -> throw IllegalArgumentException("Unreadable office document")
    }

    fun identify(): LegacyOfficeFormat {
        val streams = rootStreams() ?: return LegacyOfficeFormat.INVALID
        if ("encryptedpackage" in streams || "encryptioninfo" in streams) return LegacyOfficeFormat.ENCRYPTED
        val word = streams["worddocument"]
        val workbook = streams["workbook"]
        if (word != null && workbook != null) return LegacyOfficeFormat.UNSUPPORTED
        if (word != null) {
            val doc = openStream(word)
            require(doc.length >= 32 && doc.u16(0) == WORD97_IDENT)
            val flags = doc.u16(10)
            if (flags and 0x100 != 0) return LegacyOfficeFormat.ENCRYPTED
            val table = if (flags and 0x200 != 0) "1table" else "0table"
            primary = doc
            tableStream = openStream(requireNotNull(streams[table]))
            require(tableStream.length > 0)
            return LegacyOfficeFormat.DOC
        }
        if (workbook != null) {
            val file = openStream(workbook)
            require(file.length >= 20 && file.u16(0) == 0x0809 && file.u16(2) == 16)
            if (file.u16(4) != 0x0600 || file.u16(6) != 0x0005) return LegacyOfficeFormat.UNSUPPORTED
            // FILEPASS in the BIFF8 workbook globals marks an encrypted workbook.
            var offset = 20
            while (offset + 4 <= file.length) {
                val code = file.u16(offset)
                val length = file.u16(offset + 2)
                offset += 4 + length
                require(offset <= file.length)
                when (code) {
                    0x002f -> return LegacyOfficeFormat.ENCRYPTED
                    0x000a -> {
                        require(length == 0)
                        primary = file
                        return LegacyOfficeFormat.XLS
                    }
                }
            }
            return LegacyOfficeFormat.INVALID
        }
        return LegacyOfficeFormat.UNSUPPORTED
    }

    fun readDocForBook(maxChars: Int): String {
        val streams = rootStreams() ?: throw DocParseException(DocErrorKind.DAMAGED, "invalid_cfb_directory")
        if ("encryptedpackage" in streams || "encryptioninfo" in streams) {
            throw DocParseException(DocErrorKind.ENCRYPTED, "encrypted_office_package")
        }
        val word = streams["worddocument"]
            ?: throw DocParseException(DocErrorKind.UNSUPPORTED, "non_word_cfb")
        if ("workbook" in streams) {
            throw DocParseException(DocErrorKind.UNSUPPORTED, "ambiguous_cfb")
        }
        val doc = openStream(word)
        if (doc.length < 32) throw DocParseException(DocErrorKind.DAMAGED, "truncated_word_stream")
        val ident = doc.u16(0)
        val flags = doc.u16(10)
        return when {
            ident == WORD97_IDENT -> {
                if (flags and 0x100 != 0) throw DocParseException(DocErrorKind.ENCRYPTED, "encrypted_doc")
                val tableName = if (flags and 0x200 != 0) "1table" else "0table"
                val tableOffset = streams[tableName]
                    ?: throw DocParseException(DocErrorKind.DAMAGED, "missing_$tableName")
                val table = openStream(tableOffset)
                if (table.length <= 0) throw DocParseException(DocErrorKind.DAMAGED, "empty_$tableName")
                DocParser.parse(doc, table, maxChars)
            }
            ident == WORD6_95_IDENT -> {
                if (flags and 0x100 != 0) throw DocParseException(DocErrorKind.ENCRYPTED, "encrypted_word6_95")
                throw DocParseException(DocErrorKind.UNSUPPORTED, "legacy_word_6_95")
            }
            ident in OLD_WORD_IDENTS -> {
                throw DocParseException(DocErrorKind.UNSUPPORTED, "legacy_word_pre_97")
            }
            else -> throw DocParseException(DocErrorKind.DAMAGED, "unknown_word_ident")
        }
    }
}

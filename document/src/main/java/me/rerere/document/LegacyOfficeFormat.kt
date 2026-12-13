package me.rerere.document

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet

enum class LegacyOfficeFormat {
    DOC, XLS, ENCRYPTED, INVALID, UNSUPPORTED;

    companion object {
        fun parse(file: File): String {
            require(file.length() in 1L..(20L * 1024 * 1024))
            return CompoundFile(file.readBytes()).text()
        }

        fun identify(bytes: ByteArray): LegacyOfficeFormat = try {
            CompoundFile(bytes).identify()
        } catch (_: IllegalArgumentException) {
            INVALID
        } catch (_: IndexOutOfBoundsException) {
            INVALID
        }
    }
}

private const val END_OF_CHAIN = -2
private const val NO_STREAM = -1
private const val MINI_SECTOR = 64
private const val MINI_CUTOFF = 4096

/** Only direct children of the CFB root identify the outer document. */
private class CompoundFile(private val bytes: ByteArray) {
    private val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    private val major = u16(26)
    private val sectorSize = when (major) {
        3 -> 512
        4 -> 4096
        else -> throw IllegalArgumentException()
    }
    private val sectors = bytes.size / sectorSize - 1
    private val used = BitSet()
    private val usedMini = BitSet()

    init {
        require(data.getLong(0) == 0xE11AB1A1E011CFD0uL.toLong() && u16(28) == 0xfffe)
        require(u16(30) == sectorSize.countTrailingZeroBits() && u16(32) == 6 && data.getInt(56) == MINI_CUTOFF)
        require(sectors >= 2 && bytes.size % sectorSize == 0)
    }

    private fun u16(offset: Int) = data.getShort(offset).toInt() and 0xffff

    private fun claim(sector: Int): Int {
        require(sector in 0 until sectors && !used[sector])
        used.set(sector)
        return (sector + 1) * sectorSize
    }

    private val fat = run {
        val count = data.getInt(44)
        val entries = sectorSize / 4
        require(count in 1..sectors && count * entries >= sectors)
        val locations = ArrayList<Int>(count)
        for (i in 0 until minOf(109, count)) locations.add(claim(data.getInt(76 + 4 * i)))
        var next = data.getInt(68)
        val extensions = data.getInt(72)
        require(extensions in 0..sectors)
        repeat(extensions) {
            val start = claim(next)
            for (i in 0 until minOf(entries - 1, count - locations.size)) {
                locations.add(claim(data.getInt(start + i * 4)))
            }
            next = data.getInt(start + sectorSize - 4)
        }
        require(locations.size == count && (extensions == 0 || next == END_OF_CHAIN))
        IntArray(sectors) { data.getInt(locations[it / entries] + (it % entries) * 4) }
    }

    private fun sectorsOf(first: Int): List<Int> {
        val result = mutableListOf<Int>()
        var id = first
        while (id != END_OF_CHAIN) {
            result.add(claim(id))
            id = fat[id]
        }
        return result
    }

    private val directory = sectorsOf(data.getInt(48))
    private fun entry(id: Int): Int {
        val perSector = sectorSize / 128
        require(id in 0 until directory.size * perSector)
        return directory[id / perSector] + id % perSector * 128
    }

    private fun size(offset: Int): Int {
        val length = if (major == 3) data.getInt(offset + 120).toLong() else data.getLong(offset + 120)
        require(length in 0L..bytes.size.toLong())
        return length.toInt()
    }

    private val miniFat by lazy {
        sectorsOf(data.getInt(60)).also { require(it.size == data.getInt(64)) }
    }
    private val miniStream by lazy {
        sectorsOf(data.getInt(entry(0) + 116)).also {
            require(it.size == (size(entry(0)) + sectorSize - 1) / sectorSize)
        }
    }

    private inner class Stream(offset: Int) {
        val length = size(offset)
        private val block = if (length < MINI_CUTOFF) MINI_SECTOR else sectorSize
        private val locations = buildList<Int> {
            val first = data.getInt(offset + 116)
            if (block == sectorSize) {
                addAll(sectorsOf(first))
            } else {
                var id = first
                while (id != END_OF_CHAIN) {
                    require(id in 0 until size(entry(0)) / MINI_SECTOR && !usedMini[id])
                    usedMini.set(id)
                    val position = id * MINI_SECTOR
                    add(miniStream[position / sectorSize] + position % sectorSize)
                    id = data.getInt(miniFat[id * 4 / sectorSize] + id * 4 % sectorSize)
                }
            }
            require(size == (length + block - 1) / block)
        }

        fun bytes(): ByteArray {
            val result = ByteArray(length)
            locations.forEachIndexed { index, offset ->
                val start = index * block
                bytes.copyInto(result, start, offset, offset + minOf(block, length - start))
            }
            return result
        }

        fun word(position: Int): Int {
            require(position >= 0 && position + 2 <= length)
            val low = data.get(locations[position / block] + position % block).toInt() and 0xff
            val high = data.get(locations[(position + 1) / block] + (position + 1) % block).toInt() and 0xff
            return low or (high shl 8)
        }
    }

    private lateinit var primary: Stream
    private lateinit var tableStream: Stream

    fun text(): String = when (identify()) {
        LegacyOfficeFormat.DOC -> DocParser.parse(primary.bytes(), tableStream.bytes())
        LegacyOfficeFormat.XLS -> XlsParser.parse(primary.bytes())
        else -> throw IllegalArgumentException("Unreadable office document")
    }

    fun identify(): LegacyOfficeFormat {
        val root = entry(0)
        require(data.get(root + 66).toInt() == 5)
        val pending = ArrayDeque<Int>()
        val seen = BitSet()
        val streams = mutableMapOf<String, Int>()
        pending.add(data.getInt(root + 76))
        while (pending.isNotEmpty()) {
            val id = pending.removeLast()
            if (id == NO_STREAM) continue
            val offset = entry(id)
            require(!seen[id])
            seen.set(id)
            pending.add(data.getInt(offset + 68))
            pending.add(data.getInt(offset + 72))
            when (data.get(offset + 66).toInt()) {
                1 -> continue
                2 -> {
                    val length = u16(offset + 64)
                    require(length in 4..64 && length % 2 == 0 && u16(offset + length - 2) == 0)
                    val name = String(bytes, offset, length - 2, Charsets.UTF_16LE).lowercase()
                    require(streams.put(name, offset) == null)
                }
                else -> return LegacyOfficeFormat.INVALID
            }
        }
        if ("encryptedpackage" in streams || "encryptioninfo" in streams) return LegacyOfficeFormat.ENCRYPTED
        val word = streams["worddocument"]
        val workbook = streams["workbook"]
        if (word != null && workbook != null) return LegacyOfficeFormat.UNSUPPORTED
        if (word != null) {
            val doc = Stream(word)
            require(doc.length >= 32 && doc.word(0) == 0xa5ec)
            val flags = doc.word(10)
            if (flags and 0x100 != 0) return LegacyOfficeFormat.ENCRYPTED
            val table = if (flags and 0x200 != 0) "1table" else "0table"
            primary = doc
            tableStream = Stream(requireNotNull(streams[table]))
            require(tableStream.length > 0)
            return LegacyOfficeFormat.DOC
        }
        if (workbook != null) {
            val file = Stream(workbook)
            require(file.length >= 20 && file.word(0) == 0x0809 && file.word(2) == 16)
            if (file.word(4) != 0x0600 || file.word(6) != 0x0005) return LegacyOfficeFormat.UNSUPPORTED
            // FILEPASS in the BIFF8 workbook globals marks an encrypted workbook.
            var offset = 20
            while (offset + 4 <= file.length) {
                val code = file.word(offset)
                val length = file.word(offset + 2)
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
}

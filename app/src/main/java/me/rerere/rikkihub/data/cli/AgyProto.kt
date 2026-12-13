package me.rerere.rikkihub.data.cli

/** A bounded view of a local agy message. Only explicitly selected fields are decoded. */
internal class AgyProto private constructor(
    private val source: ByteArray,
    private val start: Int,
    private val end: Int,
) {
    constructor(bytes: ByteArray) : this(bytes, 0, bytes.size)

    private class Reader(val bytes: ByteArray, var pos: Int, val end: Int) {
        fun varint(): Long {
            var result = 0L
            for (shift in 0..63 step 7) {
                require(pos < end)
                val value = bytes[pos++].toInt() and 0xff
                require(shift != 63 || value <= 1)
                result = result or ((value and 0x7f).toLong() shl shift)
                if (value < 0x80) return result
            }
            throw IllegalArgumentException()
        }

        fun skip(length: Long) {
            require(length in 0L..(end - pos).toLong())
            pos += length.toInt()
        }
    }

    private inline fun scanFields(field: Int, fields: MutableSet<Int>? = null, consume: (Reader, Int) -> Unit) {
        val reader = Reader(source, start, end)
        var count = 0
        while (reader.pos < end) {
            require(++count <= 32768)
            val key = reader.varint()
            require(key in 8L..0xffffffffL)
            val wire = key.toInt() and 7
            fields?.add((key ushr 3).toInt())
            if (key ushr 3 == field.toLong()) {
                consume(reader, wire)
            } else when (wire) {
                0 -> reader.varint()
                1 -> reader.skip(8)
                2 -> reader.skip(reader.varint())
                5 -> reader.skip(4)
                else -> throw IllegalArgumentException()
            }
        }
    }

    fun fields(): Set<Int> = buildSet { scanFields(0, this) { _, _ -> } }

    fun messages(field: Int): List<AgyProto> = buildList {
        scanFields(field) { reader, wire ->
            require(wire == 2 && size < 8192)
            val length = reader.varint()
            val from = reader.pos
            reader.skip(length)
            add(AgyProto(source, from, reader.pos))
        }
    }

    fun message(field: Int): AgyProto? = messages(field).singleOrNull()

    fun bytes(field: Int): ByteArray? = message(field)?.let { source.copyOfRange(it.start, it.end) }

    fun text(field: Int): String? = message(field)?.let {
        source.decodeToString(it.start, it.end, throwOnInvalidSequence = true)
    }

    fun number(field: Int): Long? {
        var value: Long? = null
        scanFields(field) { reader, wire ->
            require(wire == 0 && value == null)
            value = reader.varint()
        }
        return value
    }

    fun numbers(field: Int): List<Long> = buildList {
        scanFields(field) { reader, wire ->
            if (wire == 0) {
                require(size < 32768)
                add(reader.varint())
            } else {
                require(wire == 2)
                val length = reader.varint()
                val from = reader.pos
                reader.skip(length)
                val packed = Reader(source, from, reader.pos)
                while (packed.pos < packed.end) {
                    require(size < 32768)
                    add(packed.varint())
                }
            }
        }
    }
}

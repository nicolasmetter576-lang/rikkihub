package me.rerere.rikkihub.data.cli

import java.io.ByteArrayOutputStream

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

        fun skipField(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> skip(8)
                2 -> skip(varint())
                5 -> skip(4)
                else -> throw IllegalArgumentException()
            }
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
            } else reader.skipField(wire)
        }
    }

    fun fields(): Set<Int> = buildSet { scanFields(0, this) { _, _ -> } }

    fun rawText(): String = source.decodeToString(start, end)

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

    fun hasSingleNonEmptyField(field: Int): Boolean = message(field)?.let { it.start < it.end } == true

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

    /** Replace occurrences of existing fields in their original order. Empty lists remove fields, null removes one occurrence. */
    fun rewrite(vararg edits: Pair<Int, List<ByteArray?>>): ByteArray {
        val pending = edits.toMap()
        val written = mutableMapOf<Int, Int>()
        require(pending.size == edits.size)
        val reader = Reader(source, start, end)
        val out = ByteArrayOutputStream(end - start)
        var count = 0
        while (reader.pos < end) {
            require(++count <= 32768)
            val from = reader.pos
            val key = reader.varint()
            require(key in 8L..0xffffffffL)
            val field = (key ushr 3).toInt()
            val wire = key.toInt() and 7
            val header = reader.pos - from
            reader.skipField(wire)
            val values = pending[field]
            when {
                values == null -> out.write(source, from, reader.pos - from)
                values.isNotEmpty() -> {
                    val index = written[field] ?: 0
                    require(index < values.size)
                    val value = values[index]
                    require(wire == 2 || wire == 0)
                    if (value != null) {
                        out.write(source, from, header)
                        if (wire == 2) out.write(varint(value.size))
                        out.write(value)
                    }
                    written[field] = index + 1
                }
            }
        }
        require(pending.all { (field, values) -> (written[field] ?: 0) == values.size })
        return out.toByteArray()
    }

    /** Append a length-delimited field after validating and copying all existing fields byte-for-byte. */
    fun append(field: Int, value: ByteArray): ByteArray = rewrite() + lengthDelimited(field, value)

    /** Replace a singular length-delimited field in place, or append it when absent. */
    fun setBytes(field: Int, value: ByteArray): ByteArray =
        if (messages(field).isEmpty()) append(field, value) else rewrite(field to listOf(value))

    companion object {
        fun lengthDelimited(field: Int, value: ByteArray): ByteArray =
            varint((field shl 3) or 2) + varint(value.size) + value

        fun textField(field: Int, value: String): ByteArray =
            lengthDelimited(field, value.encodeToByteArray(throwOnInvalidSequence = true))

        fun varint(number: Int): ByteArray {
            require(number >= 0)
            val bytes = ByteArrayOutputStream(5)
            var rest = number
            while (rest >= 128) {
                bytes.write((rest and 127) or 128)
                rest = rest ushr 7
            }
            bytes.write(rest)
            return bytes.toByteArray()
        }
    }
}

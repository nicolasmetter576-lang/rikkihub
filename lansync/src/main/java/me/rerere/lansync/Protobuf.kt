package me.rerere.lansync

import java.io.ByteArrayOutputStream

/**
 * Just enough protobuf (proto3) for BEP. Fields are written in field-number order and zero values are left out, as
 * protobuf-go does, so our bytes match Syncthing's for the same message.
 */
internal class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun long(field: Int, value: Long) {
        if (value == 0L) return
        tag(field, VARINT)
        rawVarint(value)
    }

    /** int32 is sign-extended to 64 bits on the wire, so a negative value takes ten bytes, as in protobuf-go. */
    fun int(field: Int, value: Int) = long(field, value.toLong())

    fun bool(field: Int, value: Boolean) = long(field, if (value) 1 else 0)

    fun bytes(field: Int, value: ByteArray) {
        if (value.isEmpty()) return
        tag(field, LENGTH_DELIMITED)
        rawVarint(value.size.toLong())
        out.write(value)
    }

    fun string(field: Int, value: String) = bytes(field, value.encodeToByteArray())

    /** Elements of a repeated string are written even when empty, unlike a singular field. */
    fun strings(field: Int, values: List<String>) = values.forEach {
        val bytes = it.encodeToByteArray()
        tag(field, LENGTH_DELIMITED)
        rawVarint(bytes.size.toLong())
        out.write(bytes)
    }

    /** A nested message. It is written even when empty: protobuf-go writes every non-nil message field. */
    fun message(field: Int, body: ProtoWriter.() -> Unit) {
        val nested = ProtoWriter().apply(body).toByteArray()
        tag(field, LENGTH_DELIMITED)
        rawVarint(nested.size.toLong())
        out.write(nested)
    }

    /** A nested message given as its encoded bytes; written even when empty, like [message]. */
    fun raw(field: Int, encoded: ByteArray) {
        tag(field, LENGTH_DELIMITED)
        rawVarint(encoded.size.toLong())
        out.write(encoded)
    }

    /** proto3 packs repeated scalars by default. */
    fun packedInts(field: Int, values: List<Int>) {
        if (values.isEmpty()) return
        val packed = ProtoWriter().apply { values.forEach { rawVarint(it.toLong()) } }.toByteArray()
        tag(field, LENGTH_DELIMITED)
        rawVarint(packed.size.toLong())
        out.write(packed)
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun tag(field: Int, wireType: Int) = rawVarint((field.toLong() shl 3) or wireType.toLong())

    private fun rawVarint(value: Long) {
        var v = value
        while (v and 0x7fL.inv() != 0L) {
            out.write(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }
}

/**
 * Reads one message. Call [next] for each field, then one of the value readers, or [skip] for fields we don't model.
 */
internal class ProtoReader(private val buf: ByteArray, private var pos: Int = 0, private val end: Int = buf.size) {
    private var wireType = 0

    /** The next field number, or [END]. */
    fun next(): Int {
        if (pos >= end) return END
        val key = rawVarint()
        wireType = (key and 7).toInt()
        val field = (key ushr 3).toInt()
        if (field <= 0) throw BepProtocolException("invalid field number $field")
        return field
    }

    fun long(): Long {
        expect(VARINT)
        return rawVarint()
    }

    fun int(): Int = long().toInt()

    fun bool(): Boolean = long() != 0L

    fun bytes(): ByteArray {
        val length = length()
        return buf.copyOfRange(pos, pos + length).also { pos += length }
    }

    fun string(): String = bytes().decodeToString()

    fun message(): ProtoReader {
        val length = length()
        return ProtoReader(buf, pos, pos + length).also { pos += length }
    }

    /** One element of a repeated int32 field, or all of them when the sender packed it. */
    fun ints(): List<Int> {
        if (wireType == VARINT) return listOf(int())
        val nested = message()
        return buildList { while (nested.pos < nested.end) add(nested.rawVarint().toInt()) }
    }

    fun skip() {
        when (wireType) {
            VARINT -> rawVarint()
            FIXED64 -> advance(8)
            LENGTH_DELIMITED -> advance(length())
            FIXED32 -> advance(4)
            else -> throw BepProtocolException("unsupported wire type $wireType")
        }
    }

    private fun length(): Int {
        expect(LENGTH_DELIMITED)
        val length = rawVarint()
        if (length < 0 || length > end - pos) throw BepProtocolException("field length $length overruns the message")
        return length.toInt()
    }

    private fun advance(count: Int) {
        if (count > end - pos) throw BepProtocolException("field overruns the message")
        pos += count
    }

    private fun expect(type: Int) {
        if (wireType != type) throw BepProtocolException("wire type $wireType where $type was expected")
    }

    private fun rawVarint(): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            if (pos >= end) throw BepProtocolException("truncated varint")
            val b = buf[pos++].toInt() and 0xff
            result = result or ((b and 0x7f).toLong() shl shift)
            if (b < 0x80) return result
            shift += 7
        }
        throw BepProtocolException("varint longer than ten bytes")
    }

    companion object {
        const val END = -1
    }
}

private const val VARINT = 0
private const val FIXED64 = 1
private const val LENGTH_DELIMITED = 2
private const val FIXED32 = 5

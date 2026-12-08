package me.rerere.lansync

/**
 * LZ4 block decompression for BEP message bodies: a 4-byte big-endian uncompressed size, then one raw LZ4 block
 * (`lz4Decompress` in Syncthing's `lib/protocol/protocol.go`). We only read compressed messages; ours go out plain,
 * which every peer accepts.
 */
internal object Lz4 {
    fun decompressMessage(src: ByteArray, maxSize: Int): ByteArray {
        if (src.size < 4) throw BepProtocolException("compressed message of ${src.size} bytes is too short")
        val size = ((src[0].toInt() and 0xff) shl 24) or ((src[1].toInt() and 0xff) shl 16) or
            ((src[2].toInt() and 0xff) shl 8) or (src[3].toInt() and 0xff)
        if (size < 0 || size > maxSize) throw BepProtocolException("decompressed message of $size bytes is too large")
        return decompressBlock(src, 4, ByteArray(size))
    }

    private fun decompressBlock(src: ByteArray, start: Int, dst: ByteArray): ByteArray {
        var s = start
        var d = 0
        fun byte(): Int {
            if (s >= src.size) throw BepProtocolException("truncated LZ4 block")
            return src[s++].toInt() and 0xff
        }
        fun length(nibble: Int): Int {
            var length = nibble
            if (nibble == 15) {
                do {
                    val b = byte()
                    length += b
                } while (b == 255)
            }
            return length
        }
        while (true) {
            val token = byte()
            val literals = length(token ushr 4)
            if (literals > src.size - s || literals > dst.size - d) throw BepProtocolException("LZ4 literals overrun")
            System.arraycopy(src, s, dst, d, literals)
            s += literals
            d += literals
            if (s == src.size) break
            val offset = byte() or (byte() shl 8)
            if (offset == 0 || offset > d) throw BepProtocolException("LZ4 match offset $offset out of range")
            val match = length(token and 15) + 4
            if (match > dst.size - d) throw BepProtocolException("LZ4 match overrun")
            // Byte by byte: a match may overlap the bytes it is producing.
            repeat(match) { dst[d] = dst[d - offset]; d++ }
        }
        if (d != dst.size) throw BepProtocolException("LZ4 block gave $d bytes, header said ${dst.size}")
        return dst
    }
}

package me.rerere.rikkihub.data.cli

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class AcpFrameReaderTest {

    /** Stream wrapper that caps each `read` call to [stepSizes] (cycling) to force arbitrary chunk splits. */
    private class ChunkedByteStream(
        private val data: ByteArray,
        private val stepSizes: IntArray,
    ) : InputStream() {
        private var offset = 0
        private var callCount = 0

        override fun read(): Int = if (offset < data.size) data[offset++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (offset >= data.size) return -1
            if (len == 0) return 0
            val step = stepSizes[callCount++ % stepSizes.size]
            val n = minOf(len, step, data.size - offset)
            System.arraycopy(data, offset, b, off, n)
            offset += n
            return n
        }
    }

    @Test
    fun coalescedFramesEmptyLinesBareCarriageReturnAndTrailingEofFrame() {
        val raw = "first\nsecond\rwith_cr\n\nlast_without_newline".encodeToByteArray()
        val reader = AcpFrameReader(ByteArrayInputStream(raw))
        assertEquals("first", reader.readFrame())
        assertEquals("second\rwith_cr", reader.readFrame())
        assertEquals("", reader.readFrame())
        assertEquals("last_without_newline", reader.readFrame())
        assertNull(reader.readFrame())
        assertNull(reader.readFrame())
    }

    @Test
    fun multiBlockFramesAndSplitMultibyteUtf8AcrossChunkBoundaries() {
        val largePayload = "中🚀文abc".repeat(12_000) // > 96 KiB, exercises >8 KiB carry and >64 KiB shrink
        val secondPayload = "{\"jsonrpc\":\"2.0\",\"method\":\"ping\",\"text\":\"你好🌍\"}"
        val wire = "$largePayload\n$secondPayload\n".encodeToByteArray()

        for (steps in listOf(intArrayOf(8192), intArrayOf(1, 7, 13, 8191, 5), intArrayOf(3))) {
            val reader = AcpFrameReader(ChunkedByteStream(wire, steps))
            assertEquals(largePayload, reader.readFrame())
            assertEquals(secondPayload, reader.readFrame())
            assertNull(reader.readFrame())
        }
    }

    @Test
    fun exactMaxFrameBytesPassesAndPlusOneThrows() {
        val limit = 10_000
        val exact = "x".repeat(limit)

        // Exact limit + '\n' followed by another frame
        val withNewline = "$exact\nok\n".encodeToByteArray()
        val r1 = AcpFrameReader(ChunkedByteStream(withNewline, intArrayOf(4096, 4096, 4096)), maxFrameBytes = limit)
        assertEquals(exact, r1.readFrame())
        assertEquals("ok", r1.readFrame())
        assertNull(r1.readFrame())

        // Exact limit at EOF without trailing '\n'
        val atEof = exact.encodeToByteArray()
        val r2 = AcpFrameReader(ByteArrayInputStream(atEof), maxFrameBytes = limit)
        assertEquals(exact, r2.readFrame())
        assertNull(r2.readFrame())

        // Limit + 1 within a single read or across multiple reads before '\n'
        val oneOverNewline = ("x".repeat(limit + 1) + "\n").encodeToByteArray()
        assertThrows(AcpFrameTooLargeException::class.java) {
            AcpFrameReader(ByteArrayInputStream(oneOverNewline), maxFrameBytes = limit).readFrame()
        }
        assertThrows(AcpFrameTooLargeException::class.java) {
            AcpFrameReader(ChunkedByteStream(oneOverNewline, intArrayOf(8192, 1808, 1)), maxFrameBytes = limit).readFrame()
        }

        // Limit + 1 without '\n' before EOF
        val oneOverEof = "x".repeat(limit + 1).encodeToByteArray()
        assertThrows(AcpFrameTooLargeException::class.java) {
            AcpFrameReader(ByteArrayInputStream(oneOverEof), maxFrameBytes = limit).readFrame()
        }
    }
}

package me.rerere.rikkihub.data.privilege

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PrivilegeScreencapPngValidationTest {

    private fun buildMinimalPng(width: Int, height: Int, includeIend: Boolean = true, trailingGarbage: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(width)
            putInt(height)
            put(8) // bit depth
            put(6) // RGBA
            put(0)
            put(0)
            put(0)
        }.array()
        writeChunk(out, "IHDR", ihdr)
        writeChunk(out, "IDAT", byteArrayOf(1, 2, 3, 4))
        if (includeIend) {
            writeChunk(out, "IEND", ByteArray(0))
        }
        if (trailingGarbage) {
            out.write(byteArrayOf(0, 1, 2, 3))
        }
        return out.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val lenBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array()
        out.write(lenBuf)
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(data)
        out.write(ByteArray(4)) // dummy CRC
    }

    @Test
    fun validPngPassesValidation() {
        val png = buildMinimalPng(1080, 2400)
        assertTrue(PrivilegeService.validateCompletePng(png))
    }

    @Test
    fun truncatedPngWithoutIendFailsValidation() {
        val png = buildMinimalPng(1080, 2400, includeIend = false)
        assertFalse(PrivilegeService.validateCompletePng(png))
    }

    @Test
    fun pngExceedingPixelBudgetFailsValidation() {
        val png = buildMinimalPng(20_000, 20_000)
        assertFalse(PrivilegeService.validateCompletePng(png, maxPixels = 64_000_000L))
    }

    @Test
    fun pngWithZeroDimensionFailsValidation() {
        assertFalse(PrivilegeService.validateCompletePng(buildMinimalPng(0, 100)))
        assertFalse(PrivilegeService.validateCompletePng(buildMinimalPng(100, 0)))
    }

    @Test
    fun pngWithTrailingBytesAfterIendFailsValidation() {
        val png = buildMinimalPng(1080, 2400, includeIend = true, trailingGarbage = true)
        assertFalse(PrivilegeService.validateCompletePng(png))
    }

    @Test
    fun nonPngBytesFailValidation() {
        assertFalse(PrivilegeService.validateCompletePng("not a png".toByteArray()))
        assertFalse(PrivilegeService.validateCompletePng(ByteArray(0)))
    }
}

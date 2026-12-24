package me.rerere.ai.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

class ImageSendTest {
    private val balanced = ImageCompression()

    @Test
    fun `size just over a limit shrinks proportionally instead of halving`() {
        assertEquals(1069 to 10_000, fitImageSize(1080, 10_100, 10_000, 16_000_000L))
        val (width, height) = fitImageSize(5712, 4284, 10_000, 16_000_000L)
        assertTrue(width * height in 15_900_000..16_000_000)
        assertEquals(1272 to 2800, fitImageSize(1272, 2800, 10_000, 16_000_000L))
    }

    @Test
    fun `photo is limited by its long edge`() {
        assertEquals(2560 to 1920, balanced.fit(4080, 3060))
        assertEquals(800 to 600, balanced.fit(800, 600))
        assertEquals(4080 to 3060, balanced.copy(maxEdge = 0).fit(4080, 3060))
    }

    @Test
    fun `long screenshot keeps its width while the pixel budget allows`() {
        assertEquals(1080 to 6000, balanced.fit(1080, 6000))
        assertEquals(1440 to 3200, balanced.fit(1440, 3200))
        assertEquals(720 to 8000, balanced.fit(1080, 12_000))
        assertEquals(864 to 2560, balanced.copy(keepLongImageWidth = false).fit(1080, 3200))
    }

    private fun image(format: String): ByteArray {
        val image = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 64) for (y in 0 until 48) image.setRGB(x, y, x * 4 shl 16 or (y * 5 shl 8) or x * y % 255)
        return ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()
    }

    private fun pixels(bytes: ByteArray): IntArray =
        ImageIO.read(ByteArrayInputStream(bytes)).let { it.getRGB(0, 0, it.width, it.height, null, 0, it.width) }

    private fun segment(marker: Int, payload: String): ByteArray {
        val length = payload.length + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (length shr 8).toByte(), length.toByte()) + payload.toByteArray()
    }

    @Test
    fun `jpeg loses location and trailing data but no pixel`() {
        val clean = image("jpg")
        val tagged = clean.copyOf(2) + segment(0xE1, "Exif GPS 31.2N") + segment(0xED, "IPTC GPS") + segment(0xFE, "GPS note") +
            segment(0xE2, "MPF GPS") + clean.copyOfRange(2, clean.size) + "motion video GPS".toByteArray()

        val stripped = stripJpegMetadata(tagged)!!

        assertArrayEquals(clean, stripped)
        assertArrayEquals(pixels(clean), pixels(stripped))
    }

    @Test
    fun `jpeg keeps the segments that decide its colors`() {
        val clean = image("jpg")
        val profile = segment(0xE2, "ICC_PROFILE data")
        val adobe = segment(0xEE, "Adobe")
        val tagged = clean.copyOf(2) + profile + adobe + clean.copyOfRange(2, clean.size)
        assertArrayEquals(tagged, stripJpegMetadata(tagged))
    }

    @Test
    fun `truncated images are left to the decoder`() {
        val jpeg = image("jpg")
        assertNull(stripJpegMetadata(jpeg.copyOf(jpeg.size - 20)))
        val png = image("png")
        assertNull(stripPngMetadata(png.copyOf(png.size - 20)))
    }

    @Test
    fun `png loses text chunks but no pixel`() {
        val clean = image("png")
        val payload = "Comment GPS".toByteArray()
        val crc = java.util.zip.CRC32().apply { update("tEXt".toByteArray() + payload) }.value.toInt()
        fun int(value: Int) = java.nio.ByteBuffer.allocate(4).putInt(value).array()
        val header = 8 + 25 // 签名和 IHDR
        val tagged = clean.copyOf(header) + int(payload.size) + "tEXt".toByteArray() + payload + int(crc) +
            clean.copyOfRange(header, clean.size)

        assertArrayEquals(clean, stripPngMetadata(tagged))
    }
}

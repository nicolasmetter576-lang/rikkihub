package me.rerere.ai.util

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

class FileEncoderDataUriTest {

    @Test
    fun `jpeg data uri respects withPrefix true and false`() {
        val rawBase64 = "/9j/4AAQSkZJRgABAQAAAQABAAD/"
        val dataUri = "data:image/jpeg;base64,$rawBase64"
        val part = UIMessagePart.Image(dataUri)

        val withPrefix = part.encodeBase64(withPrefix = true).getOrThrow()
        assertEquals("image/jpeg", withPrefix.mimeType)
        assertEquals(dataUri, withPrefix.base64)

        val withoutPrefix = part.encodeBase64(withPrefix = false).getOrThrow()
        assertEquals("image/jpeg", withoutPrefix.mimeType)
        assertEquals(rawBase64, withoutPrefix.base64)
    }

    @Test
    fun `png data uri respects withPrefix true and false`() {
        val rawBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB"
        val dataUri = "data:image/png;base64,$rawBase64"
        val part = UIMessagePart.Image(dataUri)

        val withPrefix = part.encodeBase64(withPrefix = true).getOrThrow()
        assertEquals("image/png", withPrefix.mimeType)
        assertEquals(dataUri, withPrefix.base64)

        val withoutPrefix = part.encodeBase64(withPrefix = false).getOrThrow()
        assertEquals("image/png", withoutPrefix.mimeType)
        assertEquals(rawBase64, withoutPrefix.base64)
    }

    @Test
    fun `blank mime type in data uri falls back to image png`() {
        val rawBase64 = "AAAA"
        val dataUri = "data:;base64,$rawBase64"
        val part = UIMessagePart.Image(dataUri)

        val withoutPrefix = part.encodeBase64(withPrefix = false).getOrThrow()
        assertEquals("image/png", withoutPrefix.mimeType)
        assertEquals(rawBase64, withoutPrefix.base64)
    }

    @Test
    fun `http url branch remains unchanged`() {
        val url = "https://example.invalid/pic.jpg"
        val part = UIMessagePart.Image(url)

        val encoded = part.encodeBase64(withPrefix = false).getOrThrow()
        assertEquals("image/png", encoded.mimeType)
        assertEquals(url, encoded.base64)
    }
}

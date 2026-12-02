package me.rerere.ai.util

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.StreamChunk
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingJsonRequestBodyTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `large payload computes exact UTF-8 contentLength, stays repeatable on failover, and releases on first chunk`() = runBlocking<Unit> {
        val largeBlob = "A".repeat(72 * 1024) + "你好 RikkiHub 🚀"
        val payload = buildJsonObject {
            put("blob", largeBlob)
            put("count", 42)
        }
        val expected = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        val body = json.streamingJsonObjectBody(payload)

        assertEquals(expected.size.toLong(), body.contentLength())

        // Simulate RequestLoggingInterceptor + CredentialPool retry before any StreamChunk emits
        repeat(3) {
            val sink = Buffer()
            body.writeTo(sink)
            assertEquals(expected.decodeToString(), sink.readUtf8())
        }
        assertFalse(body.isReleasedForTest())

        var attempts = 0
        val chunks = flow<StreamChunk> {
            attempts++
            val sink = Buffer()
            body.writeTo(sink)
            assertEquals(expected.size.toLong(), sink.size)
            emit(StreamChunk.TextDelta("1", "hello"))
            emit(StreamChunk.TextDelta("1", " world"))
        }.releaseOnFirstChunk(body).toList()

        assertEquals(1, attempts)
        assertEquals(2, chunks.size)
        assertTrue(body.isReleasedForTest())
        assertEquals(expected.size.toLong(), body.contentLength())
        assertThrows(IllegalStateException::class.java) {
            body.writeTo(Buffer())
        }
    }

    @Test
    fun `small or unwritten payloads remain repeatable after stream chunks for post-call inspection`() = runBlocking<Unit> {
        val smallPayload = buildJsonObject {
            put("model", "gemini-4-pro")
            put("stream", true)
        }
        val expectedSmall = json.encodeToString(smallPayload)
        val smallBody = json.streamingJsonObjectBody(smallPayload)
        smallBody.writeTo(Buffer())

        flow<StreamChunk> {
            emit(StreamChunk.TextDelta("1", "ok"))
        }.releaseOnFirstChunk(smallBody).toList()

        assertFalse(smallBody.isReleasedForTest())
        val afterSmall = Buffer().also { smallBody.writeTo(it) }.readUtf8()
        assertEquals(expectedSmall, afterSmall)

        // Unwritten large payload (short-circuited canned interceptor) also stays readable
        val unwrittenLarge = json.streamingJsonObjectBody(
            buildJsonObject { put("blob", "B".repeat(72 * 1024)) }
        )
        flow<StreamChunk> {
            emit(StreamChunk.TextDelta("1", "ok"))
        }.releaseOnFirstChunk(unwrittenLarge).toList()
        assertFalse(unwrittenLarge.isReleasedForTest())
        assertTrue(Buffer().also { unwrittenLarge.writeTo(it) }.size > DEFAULT_EARLY_RELEASE_MIN_BYTES)
    }
}

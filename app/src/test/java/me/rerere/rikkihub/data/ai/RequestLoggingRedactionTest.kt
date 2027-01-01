package me.rerere.rikkihub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.TextRequestCapture
import me.rerere.ai.provider.TextRequestCapture.Companion.captureTextRequest
import me.rerere.ai.util.CredentialLogTag
import me.rerere.ai.util.streamingJsonObjectBody
import me.rerere.ai.util.tagSensitiveIf
import okhttp3.Headers.Companion.headersOf
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * auth material must never reach the request log surface.
 */
class RequestLoggingRedactionTest {
    @Test
    fun `token form is skipped before capture but still sent once`() {
        val enabled = me.rerere.common.android.Logging.isRequestLoggingEnabled()
        me.rerere.common.android.Logging.setRequestLoggingEnabled(true)
        var writes = 0
        val secret = "synthetic-jwt-" + "x".repeat(5000)
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = null
            override fun writeTo(sink: okio.BufferedSink) { writes++; sink.writeUtf8(secret) }
        }
        val client = okhttp3.OkHttpClient.Builder()
            .addInterceptor(RequestLoggingInterceptor())
            .addInterceptor { chain ->
                assertEquals(0, writes)
                val sent = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
                assertEquals(secret, sent)
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .header("Set-Cookie", "synthetic-cookie")
                    .body("{}".toResponseBody()).build()
            }.build()
        try {
            client.newCall(okhttp3.Request.Builder()
                .url("https://oauth2.googleapis.com/token?key=synthetic-key")
                .header("Authorization", "Bearer synthetic-token").post(body).build()).execute().close()
            assertEquals(1, writes)
            val log = me.rerere.common.android.Logging.getRequestLogs().first()
            assertEquals("[token exchange body not captured]", log.requestBody)
            assertEquals("██", log.requestHeaders["Authorization"])
            assertEquals("██", log.responseHeaders["Set-Cookie"])
            assertFalse(log.toString().contains("synthetic-"))
        } finally {
            me.rerere.common.android.Logging.setRequestLoggingEnabled(enabled)
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `HTTP header logger masks both header directions and URL credentials`() {
        val lines = mutableListOf<String>()
        val logger = okhttp3.logging.HttpLoggingInterceptor { lines += it }.apply {
            SENSITIVE_HEADER_NAMES.forEach(::redactHeader)
            redactQueryParams(*SENSITIVE_QUERY_PARAMS.toTypedArray())
            level = okhttp3.logging.HttpLoggingInterceptor.Level.HEADERS
        }
        val client = okhttp3.OkHttpClient.Builder().addInterceptor(logger).addInterceptor { chain ->
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").header("Set-Cookie", "synthetic-response-cookie")
                .body("{}".toResponseBody()).build()
        }.build()
        try {
            val request = okhttp3.Request.Builder().url("https://example.invalid/token?key=synthetic-key&access_token=synthetic-access&api_key=synthetic-api&visible=yes")
            for (name in SENSITIVE_HEADER_NAMES) request.header(name, "synthetic-header-$name")
            client.newCall(request.build()).execute().close()
            val output = lines.joinToString("\n")
            assertFalse(output, output.contains("synthetic-"))
            assertTrue(output.contains("visible=yes"))
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `credential headers are masked case insensitively`() {
        val headers = headersOf(
            "Authorization", "Bearer hunter2-token",
            "X-Api-Key", "sk-live",
            "Cookie", "session=abc",
            "Content-Type", "application/json",
            "X-Custom", "visible",
        )
        val map = headers.toRedactedMap()
        assertEquals("██", map["Authorization"])
        assertEquals("██", map["X-Api-Key"])
        assertEquals("██", map["Cookie"])
        assertEquals("application/json", map["Content-Type"])
        assertEquals("visible", map["X-Custom"])
    }

    @Test
    fun `response auth headers are masked too`() {
        val headers = headersOf("Set-Cookie", "sid=xyz", "ETag", "\"1\"")
        val map = headers.toRedactedMap()
        assertEquals("██", map["Set-Cookie"])
        assertEquals("\"1\"", map["ETag"])
    }

    @Test
    fun `url query credentials are masked`() {
        assertEquals(
            "https://a/b?access_token=██&x=1",
            redactLoggedUrl("https://a/b?access_token=hunter2&x=1"),
        )
        assertEquals(
            "https://a/b?x=1&key=██#frag",
            redactLoggedUrl("https://a/b?x=1&key=secret#frag"),
        )
        assertEquals("https://a/b?x=1", redactLoggedUrl("https://a/b?x=1"))
        assertEquals("no-query", redactLoggedUrl("no-query"))
    }

    @Test
    fun `logged body keeps only the head of large bodies`() {
        val big = "a".repeat(10_000).toRequestBody()
        val logged = loggedRequestBody(big, 4096)
        assertTrue(logged.endsWith("…[truncated]"))
        assertEquals(4096, logged.removeSuffix("…[truncated]").length)
        assertEquals("{\"x\":1}", loggedRequestBody("{\"x\":1}".toRequestBody(), 4096))
    }

    @Test
    fun `one shot bodies are never consumed by logging`() {
        var reads = 0
        val oneShot = object : okhttp3.RequestBody() {
            override fun contentType() = null
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) { reads++ }
        }
        assertEquals("[streaming body not captured]", loggedRequestBody(oneShot, 4096))
        assertEquals(0, reads)
    }

    @Test
    fun `sensitive tagged request skips body capture on success path`() {
        val enabled = me.rerere.common.android.Logging.isRequestLoggingEnabled()
        me.rerere.common.android.Logging.setRequestLoggingEnabled(true)
        var writes = 0
        val secretPayload = "{\"image\":\"data:image/jpeg;base64,SENSITIVE_SCREENSHOT_PAYLOAD\"}"
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = null
            override fun writeTo(sink: okio.BufferedSink) {
                writes++
                sink.writeUtf8(secretPayload)
            }
        }
        val client = okhttp3.OkHttpClient.Builder()
            .addInterceptor(RequestLoggingInterceptor())
            .addInterceptor { chain ->
                assertEquals(0, writes)
                val sent = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
                assertEquals(secretPayload, sent)
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody())
                    .build()
            }
            .build()
        try {
            val request = okhttp3.Request.Builder()
                .url("https://api.example.invalid/v1/chat/completions")
                .tag(CredentialLogTag::class.java, CredentialLogTag("primary-key"))
                .tagSensitiveIf(true)
                .post(body)
                .build()
            client.newCall(request).execute().close()

            assertEquals(1, writes)
            val log = me.rerere.common.android.Logging.getRequestLogs().first()
            assertEquals("[sensitive content not captured]", log.requestBody)
            assertEquals(200, log.responseCode)
            assertEquals("primary-key", log.credentialLabel)
            assertFalse(log.toString().contains("SENSITIVE_SCREENSHOT_PAYLOAD"))
        } finally {
            me.rerere.common.android.Logging.setRequestLoggingEnabled(enabled)
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `sensitive tagged request suppresses body and exception message on IOException`() {
        val enabled = me.rerere.common.android.Logging.isRequestLoggingEnabled()
        me.rerere.common.android.Logging.setRequestLoggingEnabled(true)
        var writes = 0
        val secretPayload = "PRIVATE_OCR_TEXT_998877"
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = null
            override fun writeTo(sink: okio.BufferedSink) {
                writes++
                sink.writeUtf8(secretPayload)
            }
        }
        val client = okhttp3.OkHttpClient.Builder()
            .addInterceptor(RequestLoggingInterceptor())
            .addInterceptor {
                throw IOException("upstream reset while sending $secretPayload")
            }
            .build()
        try {
            val request = okhttp3.Request.Builder()
                .url("https://api.example.invalid/v1/responses")
                .tagSensitiveIf(true)
                .post(body)
                .build()
            val thrown = runCatching { client.newCall(request).execute() }.exceptionOrNull()
            assertTrue(thrown is IOException)
            assertEquals(0, writes)

            val log = me.rerere.common.android.Logging.getRequestLogs().first()
            assertEquals("[sensitive content not captured]", log.requestBody)
            assertEquals("IOException", log.error)
            assertFalse(log.toString().contains(secretPayload))
        } finally {
            me.rerere.common.android.Logging.setRequestLoggingEnabled(enabled)
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `normal non-sensitive request still captures request body`() {
        val enabled = me.rerere.common.android.Logging.isRequestLoggingEnabled()
        me.rerere.common.android.Logging.setRequestLoggingEnabled(true)
        val payload = "{\"message\":\"normal-request-body\"}"
        val client = okhttp3.OkHttpClient.Builder()
            .addInterceptor(RequestLoggingInterceptor())
            .addInterceptor { chain ->
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody())
                    .build()
            }
            .build()
        try {
            val request = okhttp3.Request.Builder()
                .url("https://api.example.invalid/v1/chat/completions")
                .tagSensitiveIf(false)
                .post(payload.toRequestBody())
                .build()
            client.newCall(request).execute().close()

            val log = me.rerere.common.android.Logging.getRequestLogs().first()
            assertEquals(payload, log.requestBody)
        } finally {
            me.rerere.common.android.Logging.setRequestLoggingEnabled(enabled)
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `large request body is serialized once during proceed while log taps only 4KB head`() {
        val enabled = me.rerere.common.android.Logging.isRequestLoggingEnabled()
        me.rerere.common.android.Logging.setRequestLoggingEnabled(true)
        var writes = 0
        val payload = "{\"blob\":\"" + "X".repeat(100_000) + "\"}"
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = null
            override fun writeTo(sink: okio.BufferedSink) {
                writes++
                sink.writeUtf8(payload)
            }
        }
        val client = okhttp3.OkHttpClient.Builder()
            .addInterceptor(RequestLoggingInterceptor())
            .addInterceptor { chain ->
                assertEquals("body must not be pre-serialized before proceed", 0, writes)
                val wire = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
                assertEquals(payload, wire)
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody())
                    .build()
            }
            .build()
        try {
            val response = client.newCall(
                okhttp3.Request.Builder()
                    .url("https://api.example.invalid/v1/messages")
                    .post(body)
                    .build()
            ).execute()
            response.use {
                assertSame("response request must restore original body", body, it.request.body)
            }
            assertEquals("body must be serialized exactly once", 1, writes)
            val log = me.rerere.common.android.Logging.getRequestLogs().first()
            assertEquals(payload.take(4096) + "…[truncated]", log.requestBody)
            assertEquals(200, log.responseCode)
        } finally {
            me.rerere.common.android.Logging.setRequestLoggingEnabled(enabled)
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `loggedRequestBody aborts early on large StreamingJsonRequestBody without polluting writtenOnce`() {
        var chunksWritten = 0
        val chunkedBody = object : okhttp3.RequestBody() {
            override fun contentType() = null
            override fun writeTo(sink: okio.BufferedSink) {
                repeat(100) {
                    chunksWritten++
                    sink.writeUtf8("A".repeat(1024))
                }
            }
        }
        val truncated = loggedRequestBody(chunkedBody, 4096)
        assertEquals("A".repeat(4096) + "…[truncated]", truncated)
        assertTrue("expected early abort well before 100 chunks, got $chunksWritten", chunksWritten < 20)

        val largePayload = buildJsonObject {
            put("blob", "Z".repeat(100 * 1024))
        }
        val expected = Json.encodeToString(largePayload)
        val streamingBody = Json.streamingJsonObjectBody(largePayload)

        val logged = loggedRequestBody(streamingBody, 4096)
        assertEquals(expected.take(4096) + "…[truncated]", logged)

        // writtenOnce must remain false after aborted capture, so releasePayload() does not drop the payload.
        streamingBody.releasePayload()
        val realWire = okio.Buffer().also { streamingBody.writeTo(it) }.readUtf8()
        assertEquals(expected, realWire)

        // After the real writeTo completes, releasePayload() releases the large payload as expected.
        streamingBody.releasePayload()
        assertThrows(IllegalStateException::class.java) {
            streamingBody.writeTo(okio.Buffer())
        }
    }

    @Test
    fun `failed request before write still logs truncated head without polluting StreamingJsonRequestBody`() {
        val enabled = me.rerere.common.android.Logging.isRequestLoggingEnabled()
        me.rerere.common.android.Logging.setRequestLoggingEnabled(true)
        val largePayload = buildJsonObject {
            put("blob", "Q".repeat(100 * 1024))
        }
        val expected = Json.encodeToString(largePayload)
        val streamingBody = Json.streamingJsonObjectBody(largePayload)
        val client = okhttp3.OkHttpClient.Builder()
            .addInterceptor(RequestLoggingInterceptor())
            .addInterceptor {
                throw IOException("connect refused")
            }
            .build()
        try {
            val thrown = runCatching {
                client.newCall(
                    okhttp3.Request.Builder()
                        .url("https://api.example.invalid/v1/messages")
                        .post(streamingBody)
                        .build()
                ).execute()
            }.exceptionOrNull()
            assertTrue(thrown is IOException)
            val log = me.rerere.common.android.Logging.getRequestLogs().first()
            assertEquals("connect refused", log.error)
            assertEquals(expected.take(4096) + "…[truncated]", log.requestBody)

            // Failed before network write: payload must still be repeatable on retry.
            streamingBody.releasePayload()
            assertEquals(expected, okio.Buffer().also { streamingBody.writeTo(it) }.readUtf8())
        } finally {
            me.rerere.common.android.Logging.setRequestLoggingEnabled(enabled)
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `TextRequestCapture before RequestLoggingInterceptor streams StreamingJsonRequestBody once for both`() {
        val enabled = me.rerere.common.android.Logging.isRequestLoggingEnabled()
        me.rerere.common.android.Logging.setRequestLoggingEnabled(true)
        val largePayload = buildJsonObject {
            put("model", "claude-opus-5-6")
            put("blob", "M".repeat(90 * 1024))
        }
        val expected = Json.encodeToString(largePayload)
        val streamingBody = Json.streamingJsonObjectBody(largePayload)
        val capturedEvents = mutableListOf<Pair<String, String>>()
        val capture = TextRequestCapture(
            model = "claude-opus-5-6",
            attempt = 1,
            customBody = emptyList(),
            record = { kind, _, text, _, _ -> capturedEvents += kind to text },
        )
        val client = okhttp3.OkHttpClient.Builder()
            .addInterceptor(TextRequestCapture)
            .addInterceptor(RequestLoggingInterceptor())
            .addInterceptor { chain ->
                val wire = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
                assertEquals(expected, wire)
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody())
                    .build()
            }
            .build()
        try {
            val response = client.newCall(
                okhttp3.Request.Builder()
                    .url("https://api.example.invalid/v1/messages")
                    .post(streamingBody)
                    .captureTextRequest(capture, "Claude Messages")
                    .build()
            ).execute()
            response.use {
                assertSame(streamingBody, it.request.body)
            }
            assertEquals(expected, capturedEvents.first { it.first == "request" }.second)
            assertTrue(capturedEvents.none { it.first == "error" })
            val log = me.rerere.common.android.Logging.getRequestLogs().first()
            assertEquals(expected.take(4096) + "…[truncated]", log.requestBody)
        } finally {
            me.rerere.common.android.Logging.setRequestLoggingEnabled(enabled)
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}

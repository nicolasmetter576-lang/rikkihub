package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleNonStreamFinishReasonTest {
    @Test
    fun `prompt safety block without candidates is returned as a finish reason`() = runBlocking {
        val result = response("""{"promptFeedback":{"blockReason":"SAFETY"}}""")
        assertEquals("SAFETY", result.finishReason)
        assertEquals(MessageRole.ASSISTANT, result.message.role)
        assertEquals("", result.message.toText())
    }

    @Test
    fun `an empty candidate list can report a prompt block`() = runBlocking {
        val result = response("""{"candidates":[],"promptFeedback":{"blockReason":"BLOCKLIST"}}""")
        assertEquals("BLOCKLIST", result.finishReason)
        assertTrue(result.message.parts.isEmpty())
    }

    @Test
    fun `an empty candidate list with no prompt block still fails`() {
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { response("""{"candidates":[]}""") }
        }
        assertEquals("No candidates in response", error.message)
    }

    @Test
    fun `explicit null candidates only allow a known prompt block`() = runBlocking {
        val blocked = response("""{"candidates":null,"promptFeedback":{"blockReason":"SAFETY"},"usageMetadata":{"promptTokenCount":2}}""")
        assertEquals("SAFETY", blocked.finishReason)
        assertTrue(blocked.message.parts.isEmpty())
        assertTrue(blocked.usage != null)
        for (extra in listOf("", ""","promptFeedback":{"blockReason":"SENTINEL"}""",
            ""","promptFeedback":{"blockReason":"SAFETY"},"error":{"message":"SENTINEL"}""")) {
            val failure = runCatching { response("""{"candidates":null$extra}""") }.exceptionOrNull()!!
            assertTrue(failure.message!!.contains("candidates"))
            assertTrue(!failure.stackTraceToString().contains("SENTINEL"))
        }
    }

    @Test
    fun `null grounding keeps only a safe result`() = runBlocking {
        suspend fun answer(parts: String, reason: String = "STOP", extra: String = "") = response(
            """{"candidates":[{"content":{"parts":$parts},"finishReason":"$reason","groundingMetadata":{"groundingChunks":null}}]$extra}"""
        )
        assertEquals("null", answer("""[{"text":"null"}]""").message.toText())
        assertEquals("MAX_TOKENS", answer("""[{"text":"ok"}]""", "MAX_TOKENS").finishReason)
        assertEquals("SAFETY", answer("null", "SAFETY").finishReason)
        for (invalid in listOf("{}", "false", "\"UNKNOWN\"")) {
            val extra = ""","promptFeedback":{"blockReason":$invalid}"""
            val failure = runCatching { answer("""[{"text":"ok"}]""", extra = extra) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("blockReason"))
        }
        val block = ""","promptFeedback":{"blockReason":"SAFETY"}"""
        val result = answer("""[{"text":"hidden"}]""", extra = block)
        assertEquals("SAFETY", result.finishReason)
        assertTrue(result.message.parts.isEmpty())
        for (value in listOf("null", """[{"text":null}]""", """[{"text":"ok"},{"text":null}]""", """[{"inlineData":{"data":""}}]""",
            """[{"text":"ok"},{"functionCall":{"name":"write","args":{}}}]""")) {
            val e = runCatching { answer(value) }.exceptionOrNull()!!
            val field = when {
                value == "null" -> "parts"
                value.startsWith("""[{"text":"ok"},{"text":null}""") -> "parts[1]"
                else -> "groundingChunks"
            }
            assertTrue("$value: $e", e.message!!.contains(field))
        }
        for (reason in listOf("MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL", "UNKNOWN")) {
            assertTrue(runCatching { answer("""[{"text":"ok"}]""", reason) }.isFailure)
        }
    }

    private suspend fun response(body: String): TextGenerationResult {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        return try {
            GoogleProvider(client).generateText(
                ProviderSetting.Google(apiKey = "test"),
                listOf(UIMessage.user("hello")),
                TextGenerationParams(model = Model(modelId = "gemini-2.5-flash")),
            )

        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}

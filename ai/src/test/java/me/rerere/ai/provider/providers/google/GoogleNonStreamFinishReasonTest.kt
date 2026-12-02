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

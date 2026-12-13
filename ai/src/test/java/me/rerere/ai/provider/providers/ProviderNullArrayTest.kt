package me.rerere.ai.provider.providers

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.UIMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderNullArrayTest {
    private val params = TextGenerationParams(Model("test"))
    private val messages = listOf(UIMessage.user("hello"))

    private suspend fun assertRejected(body: String, field: String, request: suspend (OkHttpClient) -> Unit) {
        var hits = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            hits++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        try {
            val failure = runCatching { request(client) }.exceptionOrNull()
            assertTrue("$field: $failure", failure is IllegalStateException && failure.message!!.contains(field))
            assertEquals(1, hits)
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `null lists cannot be returned as successful credential probes`() = runBlocking {
        assertRejected("""{"data":null}""", "data") {
            OpenAIProvider(it).listModels(ProviderSetting.OpenAI(apiKey = "test"))
        }
        assertRejected("""{"data":null}""", "data") {
            ClaudeProvider(it).listModels(ProviderSetting.Claude(apiKey = "test"))
        }
        assertRejected("""{"models":null}""", "models") {
            GoogleProvider(it).listModels(ProviderSetting.Google(apiKey = "test"))
        }
    }

    @Test
    fun `one broken capability list rejects the entire model page with the original index`() = runBlocking {
        val body = """{"models":[{"supportedGenerationMethods":[]},{"name":"models/m","displayName":"ok","supportedGenerationMethods":["generateContent"]},{"supportedGenerationMethods":null}]}"""
        assertRejected(body, "models[2].supportedGenerationMethods") {
            GoogleProvider(it).listModels(ProviderSetting.Google(apiKey = "test"))
        }
    }

    @Test
    fun `invalid first choice never promotes a later answer`() = runBlocking {
        val good = """{"message":{"role":"assistant","content":"ok"}}"""
        for (body in listOf("{}", """{"choices":null}""", """{"choices":[]}""", """{"choices":[null,$good]}""",
            """{"choices":[{"message":null},$good]}""")) {
            assertRejected(body, "choices") {
                OpenAIProvider(it).generateText(ProviderSetting.OpenAI(apiKey = "test"), messages, params)
            }
        }
    }

    @Test
    fun `null claude content cannot cause a pause turn continuation`() = runBlocking {
        assertRejected("""{"content":null,"stop_reason":"pause_turn"}""", "content") {
            ClaudeProvider(it).generateText(ProviderSetting.Claude(apiKey = "test"), messages, params)
        }
    }
}

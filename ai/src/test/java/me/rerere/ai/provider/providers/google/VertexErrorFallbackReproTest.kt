package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.isContextLengthError
import me.rerere.ai.util.json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class VertexErrorFallbackReproTest {
    private val writeFile = Tool(
        name = "workspace_write_file",
        description = "write",
        parameters = { InputSchema.Obj(properties = JsonObject(emptyMap()), required = null) },
        execute = { emptyList() },
    )

    private val okStop = """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""
    private val okInteraction = """{"id":"int-1","status":"completed","model":"gemini-4-argon","steps":[{"type":"model_output","content":[{"type":"text","text":"ok"}]}]}"""

    private fun vertexModel(id: String = "gemini-4-argon") = Model(
        modelId = id,
        abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
    )

    private fun JsonObject.thinkingLevel(): String? =
        (this["generationConfig"] as? JsonObject)
            ?.get("thinkingConfig")?.let { it as? JsonObject }
            ?.get("thinkingLevel")?.jsonPrimitive?.content

    private fun JsonObject.interactionsThinkingLevel(): String? =
        (this["generation_config"] as? JsonObject)
            ?.get("thinking_level")?.jsonPrimitive?.content

    private fun JsonObject.streamsToolArgs(): Boolean =
        (this["toolConfig"] as? JsonObject)
            ?.get("functionCallingConfig")?.let { it as? JsonObject }
            ?.get("streamFunctionCallArguments") == JsonPrimitive(true)

    private class ScriptedTransport(
        private val responses: List<Pair<Int, String>>,
        private val sseOn200: Boolean = true,
        private val interactionsStream: Boolean = false,
    ) : AutoCloseable {
        val bodies = CopyOnWriteArrayList<JsonObject>()
        val keys = CopyOnWriteArrayList<String?>()
        private var index = 0

        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val raw = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            bodies += json.parseToJsonElement(raw).jsonObject
            keys += request.url.queryParameter("key") ?: request.header("x-goog-api-key")
            val (code, payload) = responses[minOf(index++, responses.lastIndex)]
            val mediaType = when {
                code != 200 -> "application/json"
                sseOn200 -> "text/event-stream"
                else -> "application/json"
            }
            val bodyText = when {
                code != 200 -> payload
                !sseOn200 -> payload
                interactionsStream -> "event: interaction.completed\ndata: {\"interaction\":$payload}\n\n"
                else -> "data: $payload\n\n"
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Bad Request")
                .body(bodyText.toResponseBody(mediaType.toMediaType()))
                .build()
        }.build()

        override fun close() {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `Vertex thinkingLevel xhigh 400 downgrades to high in place, keeps streamed tool args, and remembers`() = runBlocking {
        val xhighError = """{"error":{"code":400,"message":"Invalid value at 'generation_config.thinking_config.thinking_level' (TYPE_ENUM), \"xhigh\"","status":"INVALID_ARGUMENT"}}"""
        ScriptedTransport(listOf(400 to xhighError, 200 to okStop, 200 to okStop)).use { t ->
            val provider = GoogleProvider(t.client)
            val setting = ProviderSetting.Google(vertexAI = true, apiKey = "k1,k2")
            val params = TextGenerationParams(
                model = vertexModel("gemini-4-argon"),
                tools = listOf(writeFile),
                reasoningLevel = ReasoningLevel.XHIGH,
            )

            val first = withTimeout(5_000) {
                provider.streamText(setting, listOf(UIMessage.user("hi")), params).toList()
            }
            assertTrue(first.any { it is StreamChunk.Finish })

            val second = withTimeout(5_000) {
                provider.streamText(setting, listOf(UIMessage.user("hi again")), params).toList()
            }
            assertTrue(second.any { it is StreamChunk.Finish })

            assertEquals(listOf("xhigh", "high", "high"), t.bodies.map { it.thinkingLevel() })
            assertEquals(listOf(true, true, true), t.bodies.map { it.streamsToolArgs() })
            // In-place fallback reuses the same credential for the retry.
            assertEquals(t.keys[0], t.keys[1])
        }
    }

    @Test
    fun `Vertex thinkingLevel xhigh opaque 400 downgrades to high and does not pollute sticky on double 400`() = runBlocking {
        val opaque = """{"error":{"code":400,"message":"Request contains an invalid argument. synthetic-secret"}}"""
        ScriptedTransport(listOf(400 to opaque, 200 to okStop, 200 to okStop)).use { t ->
            val provider = GoogleProvider(t.client)
            val setting = ProviderSetting.Google(vertexAI = true, apiKey = "k")
            val params = TextGenerationParams(
                model = vertexModel("gemini-4-argon"),
                tools = listOf(writeFile),
                reasoningLevel = ReasoningLevel.XHIGH,
            )
            withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi")), params).toList() }
            withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi2")), params).toList() }
            assertEquals(listOf("xhigh", "high", "high"), t.bodies.map { it.thinkingLevel() })
            assertEquals(listOf(true, true, true), t.bodies.map { it.streamsToolArgs() })
        }

        // If all retries still fail with opaque 400, neither sticky map is polluted and secret is never leaked.
        ScriptedTransport(listOf(400 to opaque, 400 to opaque, 400 to opaque, 200 to okStop)).use { t ->
            val provider = GoogleProvider(t.client)
            val setting = ProviderSetting.Google(vertexAI = true, apiKey = "k")
            val params = TextGenerationParams(
                model = vertexModel("gemini-4-argon"),
                tools = listOf(writeFile),
                reasoningLevel = ReasoningLevel.XHIGH,
            )
            val err = runCatching {
                withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi")), params).toList() }
            }.exceptionOrNull()
            assertTrue("expected HttpException, got $err", err is HttpException)
            assertEquals(400, (err as HttpException).statusCode)
            assertFalse(err.stackTraceToString().contains("synthetic-"))

            withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("ok now")), params).toList() }
            assertEquals("xhigh", t.bodies.last().thinkingLevel())
            assertTrue(t.bodies.last().streamsToolArgs())
        }
    }

    @Test
    fun `Vertex array-wrapped thinkingLevel minimal 400 downgrades to low in streamText and generateText`() = runBlocking {
        val minimalErr = """[{"error":{"code":400,"message":"Model does not support thinking_level minimal","status":"INVALID_ARGUMENT"}}]"""
        ScriptedTransport(listOf(400 to minimalErr, 200 to okStop, 200 to okStop), sseOn200 = false).use { t ->
            val provider = GoogleProvider(t.client)
            val setting = ProviderSetting.Google(vertexAI = true, apiKey = "k")
            val params = TextGenerationParams(
                model = vertexModel("gemini-3.1-pro-preview"),
                reasoningLevel = ReasoningLevel.OFF,
            )
            provider.generateText(setting, listOf(UIMessage.user("hi")), params)
            provider.generateText(setting, listOf(UIMessage.user("hi2")), params)
            assertEquals(listOf("minimal", "low", "low"), t.bodies.map { it.thinkingLevel() })
        }
    }

    @Test
    fun `Interactions API thinking_level xhigh 400 downgrades to high and remembers`() = runBlocking {
        val err = """{"error":{"code":400,"message":"Unsupported thinking_level value: xhigh"}}"""
        ScriptedTransport(listOf(400 to err, 200 to okInteraction, 200 to okInteraction), sseOn200 = true, interactionsStream = true).use { t ->
            val provider = GoogleProvider(t.client)
            val setting = ProviderSetting.Google(
                useInteractionsApi = true,
                apiKey = "k",
                baseUrl = "https://offline.invalid/v1beta",
            )
            val params = TextGenerationParams(
                model = vertexModel("gemini-4-argon"),
                reasoningLevel = ReasoningLevel.XHIGH,
            )
            val first = withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi")), params).toList() }
            assertTrue(first.any { it is StreamChunk.Finish })
            val second = withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi2")), params).toList() }
            assertTrue(second.any { it is StreamChunk.Finish })
            assertEquals(listOf("xhigh", "high", "high"), t.bodies.map { it.interactionsThinkingLevel() })
        }
    }

    @Test
    fun `Vertex pre-first-event streamed args 400 retries in place without throwing and remembers only on success`() = runBlocking {
        val unsupported = """{"error":{"code":400,"message":"Streaming function call arguments is not supported with Built-in tools.","status":"INVALID_ARGUMENT"}}"""
        ScriptedTransport(listOf(400 to unsupported, 200 to okStop, 200 to okStop)).use { t ->
            val provider = GoogleProvider(t.client)
            val setting = ProviderSetting.Google(vertexAI = true, apiKey = "k1,k2")
            val params = TextGenerationParams(
                model = vertexModel("gemini-4-argon"),
                tools = listOf(writeFile),
                reasoningLevel = ReasoningLevel.HIGH,
            )
            val first = withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi")), params).toList() }
            assertTrue(first.any { it is StreamChunk.Finish })
            val second = withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi2")), params).toList() }
            assertTrue(second.any { it is StreamChunk.Finish })
            assertEquals(listOf(true, false, false), t.bodies.map { it.streamsToolArgs() })
            assertEquals(t.keys[0], t.keys[1])
        }
    }

    @Test
    fun `bounded safe 4xx classification avoids wasted retry and exposes controlled summaries without leaking secrets`() = runBlocking {
        data class Case(
            val name: String,
            val body: String,
            val check: (HttpException) -> Unit,
        )
        val cases = listOf(
            Case(
                "api key invalid",
                """{"error":{"code":400,"message":"API key not valid. synthetic-secret synthetic-jwt","status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}""",
            ) { e -> assertTrue(e.message.orEmpty().contains("API key", ignoreCase = true)) },
            Case(
                "context length",
                """{"error":{"code":400,"message":"The input token count (1500000) exceeds the maximum number of tokens allowed (1048576). synthetic-jwt","status":"INVALID_ARGUMENT"}}""",
            ) { e -> assertTrue("expected isContextLengthError: ${e.message}", e.isContextLengthError()) },
            Case(
                "thought signature history",
                """{"error":{"code":400,"message":"Function call is missing a thought_signature in functionCall parts. synthetic-jwt","status":"INVALID_ARGUMENT"}}""",
            ) { e -> assertTrue(e.message.orEmpty().contains("thought_signature")) },
            Case(
                "function response turn",
                """{"error":{"code":400,"message":"Please ensure that function response turn comes immediately after a function call turn. synthetic-jwt","status":"INVALID_ARGUMENT"}}""",
            ) { e -> assertTrue(e.message.orEmpty().contains("function response")) },
            Case(
                "tool schema invalid",
                """{"error":{"code":400,"message":"Invalid function_declarations[0].parameters.properties: should be non-empty for OBJECT type synthetic-jwt","status":"INVALID_ARGUMENT"}}""",
            ) { e -> assertTrue(e.message.orEmpty().contains("tool schema", ignoreCase = true)) },
        )

        for (case in cases) {
            ScriptedTransport(listOf(400 to case.body, 200 to okStop)).use { t ->
                val provider = GoogleProvider(t.client)
                val setting = ProviderSetting.Google(vertexAI = true, apiKey = "k")
                val params = TextGenerationParams(
                    model = vertexModel("gemini-4-argon"),
                    tools = listOf(writeFile),
                    reasoningLevel = ReasoningLevel.XHIGH,
                )
                val err = runCatching {
                    withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi")), params).toList() }
                }.exceptionOrNull()
                assertTrue("${case.name}: expected HttpException, got $err", err is HttpException)
                val http = err as HttpException
                assertEquals(case.name, 400, http.statusCode)
                assertTrue(case.name, http.message.orEmpty().contains("400"))
                assertFalse("${case.name}: leaked secret in ${http.stackTraceToString()}", http.stackTraceToString().contains("synthetic-"))
                assertNull(case.name, http.cause)
                assertEquals("${case.name}: must not waste a retry on non-flag 400", 1, t.bodies.size)
                case.check(http)
            }
        }
    }

    @Test
    fun `oversized 400 error body is bounded to 4 KiB, still classifies prefix, and leaks no secret`() = runBlocking {
        val hugePayload = """{"error":{"code":400,"message":"The input token count exceeds the maximum number of tokens allowed. synthetic-jwt """ +
            "x".repeat(128 * 1024) + """","status":"INVALID_ARGUMENT"}}"""
        ScriptedTransport(listOf(400 to hugePayload)).use { t ->
            val provider = GoogleProvider(t.client)
            val setting = ProviderSetting.Google(vertexAI = true, apiKey = "k")
            val params = TextGenerationParams(
                model = vertexModel("gemini-4-argon"),
                tools = listOf(writeFile),
                reasoningLevel = ReasoningLevel.XHIGH,
            )
            val err = runCatching {
                withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi")), params).toList() }
            }.exceptionOrNull()
            assertTrue("expected HttpException, got $err", err is HttpException)
            val http = err as HttpException
            assertEquals(400, http.statusCode)
            assertTrue("expected context length match: ${http.message}", http.isContextLengthError())
            assertFalse(http.stackTraceToString().contains("synthetic-"))
            assertEquals(1, t.bodies.size)
        }
    }

    @Test
    fun `two-step thinkingLevel downgrade medium to high to omitted succeeds and caches omission`() = runBlocking {
        val unsupported = """{"error":{"code":400,"message":"Invalid value at 'generation_config.thinking_config.thinking_level'","status":"INVALID_ARGUMENT"}}"""
        ScriptedTransport(listOf(400 to unsupported, 400 to unsupported, 200 to okStop, 200 to okStop)).use { t ->
            val provider = GoogleProvider(t.client)
            val setting = ProviderSetting.Google(vertexAI = true, apiKey = "k")
            val params = TextGenerationParams(
                model = vertexModel("gemini-4-argon"),
                reasoningLevel = ReasoningLevel.MEDIUM,
            )
            withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi")), params).toList() }
            withTimeout(5_000) { provider.streamText(setting, listOf(UIMessage.user("hi2")), params).toList() }
            assertEquals(listOf("medium", "high", null, null), t.bodies.map { it.thinkingLevel() })
        }
    }

    @Test
    fun `Interactions API generateText downgrades xhigh to high and remembers`() = runBlocking {
        val err = """{"error":{"code":400,"message":"Invalid thinking_level: xhigh"}}"""
        ScriptedTransport(listOf(400 to err, 200 to okInteraction, 200 to okInteraction), sseOn200 = false).use { t ->
            val provider = GoogleProvider(t.client)
            val setting = ProviderSetting.Google(
                useInteractionsApi = true,
                apiKey = "k",
                baseUrl = "https://offline.invalid/v1beta",
            )
            val params = TextGenerationParams(
                model = vertexModel("gemini-4-argon"),
                reasoningLevel = ReasoningLevel.XHIGH,
            )
            provider.generateText(setting, listOf(UIMessage.user("hi")), params)
            provider.generateText(setting, listOf(UIMessage.user("hi2")), params)
            assertEquals(listOf("xhigh", "high", "high"), t.bodies.map { it.interactionsThinkingLevel() })
        }
    }
}

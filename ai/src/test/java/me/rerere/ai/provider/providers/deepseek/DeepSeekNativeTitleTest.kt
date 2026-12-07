package me.rerere.ai.provider.providers.deepseek

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.ApiKeyEntry
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.claude.ClaudeStreamDecoder
import me.rerere.ai.provider.providers.claude.generateClaudeWithPauseTurn
import me.rerere.ai.provider.providers.claude.streamClaudeWithPauseTurn
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ChatCompletionsStreamDecoder
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.openai.ResponseApiStreamDecoder
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.CredentialPool
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.SensitiveBodyLogTag
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekNativeTitleTest {

    private fun readRequestBodyJson(request: Request): JsonObject {
        val buf = Buffer()
        request.body!!.writeTo(buf)
        return Json.parseToJsonElement(buf.readUtf8()).jsonObject
    }

    private fun mockJsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    // ---------- 1. 端点与模型注入守卫 ----------

    @Test
    fun `willInjectDeepSeekNativeTitle enforces official host, exact model allowlist, and customBody precedence`() {
        val officialOpenAi = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1", apiKey = "sk-test")
        val officialResponses = officialOpenAi.copy(useResponseApi = true)
        val officialClaude = ProviderSetting.Claude(baseUrl = "https://api.deepseek.com/anthropic/v1", apiKey = "sk-test")

        for (allowed in listOf("deepseek-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp")) {
            val params = TextGenerationParams(model = Model(modelId = allowed), requestConversationTitle = true)
            assertTrue("ChatCompletions should inject for $allowed", willInjectDeepSeekNativeTitle(officialOpenAi, params))
            assertTrue("Responses should inject for $allowed", willInjectDeepSeekNativeTitle(officialResponses, params))
            assertTrue("Claude should inject for $allowed", willInjectDeepSeekNativeTitle(officialClaude, params))
        }

        // Pro、大小写差异、空白、关闭开关、非官方域名/非 HTTPS/非默认路径均不得注入
        assertFalse(
            willInjectDeepSeekNativeTitle(
                officialOpenAi,
                TextGenerationParams(model = Model(modelId = "deepseek-v4-pro"), requestConversationTitle = true),
            )
        )
        assertFalse(
            willInjectDeepSeekNativeTitle(
                officialOpenAi,
                TextGenerationParams(model = Model(modelId = "DeepSeek-Flash"), requestConversationTitle = true),
            )
        )
        assertFalse(
            willInjectDeepSeekNativeTitle(
                officialOpenAi,
                TextGenerationParams(model = Model(modelId = " deepseek-flash"), requestConversationTitle = true),
            )
        )
        assertFalse(
            willInjectDeepSeekNativeTitle(
                officialOpenAi,
                TextGenerationParams(model = Model(modelId = "deepseek-flash"), requestConversationTitle = false),
            )
        )
        assertFalse(
            willInjectDeepSeekNativeTitle(
                ProviderSetting.OpenAI(baseUrl = "https://proxy.example.com/v1", apiKey = "sk-test"),
                TextGenerationParams(model = Model(modelId = "deepseek-flash"), requestConversationTitle = true),
            )
        )
        assertFalse(
            willInjectDeepSeekNativeTitle(
                ProviderSetting.OpenAI(baseUrl = "http://api.deepseek.com/v1", apiKey = "sk-test"),
                TextGenerationParams(model = Model(modelId = "deepseek-flash"), requestConversationTitle = true),
            )
        )
        assertFalse(
            willInjectDeepSeekNativeTitle(
                officialOpenAi.copy(chatCompletionsPath = "/custom/chat"),
                TextGenerationParams(model = Model(modelId = "deepseek-flash"), requestConversationTitle = true),
            )
        )

        // customBody 覆盖 model 为 Pro 或显式提供 title（false/null/对象）时，必须尊重用户值
        assertFalse(
            willInjectDeepSeekNativeTitle(
                officialOpenAi,
                TextGenerationParams(
                    model = Model(modelId = "deepseek-flash"),
                    customBody = listOf(CustomBody("model", JsonPrimitive("deepseek-v4-pro"))),
                    requestConversationTitle = true,
                ),
            )
        )
        assertFalse(
            willInjectDeepSeekNativeTitle(
                officialOpenAi,
                TextGenerationParams(
                    model = Model(modelId = "deepseek-flash"),
                    customBody = listOf(CustomBody("title", JsonPrimitive(false))),
                    requestConversationTitle = true,
                ),
            )
        )
        assertFalse(
            willInjectDeepSeekNativeTitle(
                officialOpenAi,
                TextGenerationParams(
                    model = Model(modelId = "deepseek-flash"),
                    customBody = listOf(CustomBody("title", JsonNull)),
                    requestConversationTitle = true,
                ),
            )
        )
    }

    @Test
    fun `ChatCompletionsAPI injects title for deepseek-flash, preserves user customBody, and extracts non-stream title`() = runBlocking {
        val capturedBodies = mutableListOf<JsonObject>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                capturedBodies += readRequestBodyJson(req)
                mockJsonResponse(
                    req,
                    200,
                    """{"id":"r1","model":"deepseek-flash","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"晴天","title":"北京天气"}}],"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}""",
                )
            }
            .build()

        val api = ChatCompletionsAPI(client)
        val provider = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1", apiKey = "sk-test")

        val result = api.generateText(
            providerSetting = provider,
            messages = listOf(UIMessage.user("北京天气")),
            params = TextGenerationParams(
                model = Model(modelId = "deepseek-flash"),
                requestConversationTitle = true,
            ),
        )
        assertEquals("北京天气", result.conversationTitle)
        assertEquals(true, capturedBodies.last()["title"]?.jsonObject?.get("enabled")?.jsonPrimitive?.booleanOrNull)

        // Pro 模型即使 requestConversationTitle=true 也绝不注入
        api.generateText(
            providerSetting = provider,
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(
                model = Model(modelId = "deepseek-v4-pro"),
                requestConversationTitle = true,
            ),
        )
        assertNull(capturedBodies.last()["title"])

        // customBody 覆盖为 false 时原样透传
        api.generateText(
            providerSetting = provider,
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(
                model = Model(modelId = "deepseek-flash"),
                customBody = listOf(CustomBody("title", JsonPrimitive(false))),
                requestConversationTitle = true,
            ),
        )
        assertEquals(JsonPrimitive(false), capturedBodies.last()["title"])
    }

    @Test
    fun `ChatCompletionsAPI retries once without title when server rejects auto-injected title with HTTP 400`() = runBlocking {
        val capturedBodies = mutableListOf<JsonObject>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val body = readRequestBodyJson(req)
                capturedBodies += body
                if ("title" in body) {
                    mockJsonResponse(
                        req,
                        400,
                        """{"error":{"message":"The title generation feature is unavailable for this model"}}""",
                    )
                } else {
                    mockJsonResponse(
                        req,
                        200,
                        """{"id":"r2","model":"deepseek-v4-flash","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}]}""",
                    )
                }
            }
            .build()

        val api = ChatCompletionsAPI(client)
        val result = api.generateText(
            providerSetting = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1", apiKey = "sk-test"),
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(
                model = Model(modelId = "deepseek-v4-flash"),
                requestConversationTitle = true,
            ),
        )
        assertEquals(2, capturedBodies.size)
        assertTrue("title" in capturedBodies[0])
        assertFalse("title" in capturedBodies[1])
        assertEquals("ok", result.message.toText())
        assertNull(result.conversationTitle)
    }

    @Test
    fun `ResponseAPI injects title and extracts top-level non-stream title`() = runBlocking {
        val capturedBodies = mutableListOf<JsonObject>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                capturedBodies += readRequestBodyJson(req)
                mockJsonResponse(
                    req,
                    200,
                    """{"id":"resp_1","model":"deepseek-flash","status":"completed","title":"Git回滚方法","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"git reset"}]}]}""",
                )
            }
            .build()

        val api = ResponseAPI(client)
        val result = api.generateText(
            providerSetting = ProviderSetting.OpenAI(
                baseUrl = "https://api.deepseek.com/v1",
                apiKey = "sk-test",
                useResponseApi = true,
            ),
            messages = listOf(UIMessage.user("git reset")),
            params = TextGenerationParams(
                model = Model(modelId = "deepseek-flash"),
                requestConversationTitle = true,
            ),
        )
        assertEquals("Git回滚方法", result.conversationTitle)
        assertEquals(true, capturedBodies.single()["title"]?.jsonObject?.get("enabled")?.jsonPrimitive?.booleanOrNull)
    }

    // ---------- 2. 三大流式解码器 + pause_turn 守卫 ----------

    @Test
    fun `ChatCompletionsStreamDecoder extracts delta title and ignores non-string title values`() {
        val decoder = ChatCompletionsStreamDecoder()
        decoder.accept(SseEvent(data = """{"id":"c1","model":"deepseek-flash","choices":[{"delta":{"role":"assistant","content":"hi"},"finish_reason":null}]}"""))
        // 非字符串 title 必须被忽略，不能抛异常
        decoder.accept(SseEvent(data = """{"id":"c1","model":"deepseek-flash","choices":[{"delta":{"title":{"nested":true}},"finish_reason":null}]}"""))
        decoder.accept(SseEvent(data = """{"id":"c1","model":"deepseek-flash","choices":[{"delta":{"content":"","title":"测试会话标题"},"finish_reason":"stop"}]}"""))
        val done = decoder.accept(SseEvent(data = "[DONE]"))
        val finish = done.chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals("测试会话标题", finish.conversationTitle)
    }

    @Test
    fun `ResponseApiStreamDecoder extracts response title on completed and incomplete terminal events`() {
        val decoder = ResponseApiStreamDecoder()
        val res = decoder.accept(
            SseEvent(
                data = """{"type":"response.incomplete","response":{"id":"r1","model":"deepseek-flash","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"title":"不完整响应标题"}}"""
            )
        )
        val finish = res.chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals("incomplete:max_output_tokens", finish.finishReason)
        assertEquals("不完整响应标题", finish.conversationTitle)
    }

    @Test
    fun `ClaudeStreamDecoder reads title only on message_delta and pause_turn drops intermediate titles`() = runBlocking {
        val decoder = ClaudeStreamDecoder()
        decoder.accept(SseEvent(event = "message_start", data = """{"type":"message_start","message":{"id":"m1","model":"deepseek-flash"}}"""))
        decoder.accept(SseEvent(event = "message_delta", data = """{"type":"message_delta","delta":{"stop_reason":"end_turn","title":"Claude流式标题"}}"""))
        val stop = decoder.accept(SseEvent(event = "message_stop", data = """{"type":"message_stop"}"""))
        assertEquals("Claude流式标题", stop.chunks.filterIsInstance<StreamChunk.Finish>().single().conversationTitle)

        // pause_turn 续写场景：中间 pause_turn 标题不得泄露；若达上限仍为 pause_turn 则清空标题
        val model = Model(modelId = "deepseek-flash")
        var step = 0
        val finalResult = generateClaudeWithPauseTurn(listOf(UIMessage.user("q")), model, maxContinuations = 1) {
            step++
            if (step == 1) {
                TextGenerationResult("1", "deepseek-flash", UIMessage.assistant("a"), finishReason = "pause_turn", conversationTitle = "中间标题")
            } else {
                TextGenerationResult("2", "deepseek-flash", UIMessage.assistant("b"), finishReason = "pause_turn", conversationTitle = "仍未完成标题")
            }
        }
        assertNull(finalResult.conversationTitle)

        var streamStep = 0
        val streamChunks = streamClaudeWithPauseTurn(listOf(UIMessage.user("q")), model, maxContinuations = 1) {
            streamStep++
            kotlinx.coroutines.flow.flowOf(
                StreamChunk.Finish(
                    finishReason = if (streamStep == 1) "pause_turn" else "end_turn",
                    conversationTitle = if (streamStep == 1) "中间标题" else "最终标题",
                )
            )
        }.toList()
        val finishes = streamChunks.filterIsInstance<StreamChunk.Finish>()
        assertEquals(1, finishes.size)
        assertEquals("最终标题", finishes.single().conversationTitle)
    }

    // ---------- 3. 方案一 DeepSeekTitleClient 行为与降级 ----------

    @Test
    fun `DeepSeekTitleClient uses beta prefix when ending with assistant, tags sensitive, and records zero-completion usage`() = runBlocking {
        val seenRequests = mutableListOf<Pair<String, JsonObject>>()
        var sensitiveTagged = false
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                sensitiveTagged = req.tag(SensitiveBodyLogTag::class.java) != null
                seenRequests += req.url.toString() to readRequestBodyJson(req)
                mockJsonResponse(
                    req,
                    200,
                    """{"choices":[{"finish_reason":"length","message":{"role":"assistant","content":"","title":"联合索引排查"}}],"usage":{"prompt_tokens":42,"completion_tokens":0,"total_tokens":42,"prompt_cache_hit_tokens":10}}""",
                )
            }
            .build()

        val titleClient = DeepSeekTitleClient(client, CredentialPool())
        val outcome = titleClient.generateTitle(
            messages = listOf(
                DeepSeekTitleMessage(MessageRole.ASSISTANT, "开场白应被丢弃"),
                DeepSeekTitleMessage(MessageRole.USER, "帮我看看这个"),
                DeepSeekTitleMessage(MessageRole.ASSISTANT, "PostgreSQL 联合索引失效排查步骤"),
            ),
            credentialSource = DeepSeekTitleCredentialSource.DedicatedKey("sk-dedicated-1"),
        )

        assertEquals("联合索引排查", outcome.title)
        assertTrue(sensitiveTagged)
        assertEquals(1, seenRequests.size)
        assertEquals(DEEPSEEK_BETA_CHAT_COMPLETIONS_URL, seenRequests[0].first)
        val reqBody = seenRequests[0].second
        assertEquals("deepseek-flash", reqBody["model"]!!.jsonPrimitive.content)
        assertEquals("disabled", reqBody["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(1, reqBody["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(true, reqBody["title"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        val msgs = reqBody["messages"]!!.jsonArray
        assertEquals(2, msgs.size)
        assertEquals("user", msgs[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertNull(msgs[0].jsonObject["prefix"])
        assertEquals("assistant", msgs[1].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(true, msgs[1].jsonObject["prefix"]!!.jsonPrimitive.boolean)

        assertEquals(1, outcome.usages.size)
        assertEquals(TokenUsage(promptTokens = 42, completionTokens = 0, totalTokens = 42, cachedTokens = 10), outcome.usages.single().usage)
    }

    @Test
    fun `DeepSeekTitleClient falls back from beta to official user-only and reports both usages`() = runBlocking {
        val urls = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                urls += url
                if (url == DEEPSEEK_BETA_CHAT_COMPLETIONS_URL) {
                    // beta 返回 200 但未带 title
                    mockJsonResponse(
                        req,
                        200,
                        """{"choices":[{"finish_reason":"length","message":{"role":"assistant","content":""}}],"usage":{"prompt_tokens":30,"completion_tokens":1,"total_tokens":31}}""",
                    )
                } else {
                    mockJsonResponse(
                        req,
                        200,
                        """{"choices":[{"finish_reason":"length","message":{"role":"assistant","content":"#","title":"官方降级标题"}}],"usage":{"prompt_tokens":15,"completion_tokens":1,"total_tokens":16}}""",
                    )
                }
            }
            .build()

        val titleClient = DeepSeekTitleClient(client, CredentialPool())
        val outcome = titleClient.generateTitle(
            messages = listOf(
                DeepSeekTitleMessage(MessageRole.USER, "Kotlin 协程取消传播"),
                DeepSeekTitleMessage(MessageRole.ASSISTANT, "需要保留 CancellationException"),
            ),
            credentialSource = DeepSeekTitleCredentialSource.DedicatedKey("sk-dedicated-2"),
        )

        assertEquals(listOf(DEEPSEEK_BETA_CHAT_COMPLETIONS_URL, DEEPSEEK_OFFICIAL_CHAT_COMPLETIONS_URL), urls)
        assertEquals("官方降级标题", outcome.title)
        assertEquals(2, outcome.usages.size)
        assertEquals(30, outcome.usages[0].usage.promptTokens)
        assertEquals(15, outcome.usages[1].usage.promptTokens)
    }

    @Test
    fun `DeepSeekTitleClient stops immediately on 402 billing error or spend guard without hitting fallback`() = runBlocking {
        var calls = 0
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                calls++
                mockJsonResponse(chain.request(), 402, """{"error":{"message":"Insufficient Balance"}}""")
            }
            .build()

        val titleClient = DeepSeekTitleClient(client, CredentialPool())
        val outcome402 = titleClient.generateTitle(
            messages = listOf(
                DeepSeekTitleMessage(MessageRole.USER, "hello"),
                DeepSeekTitleMessage(MessageRole.ASSISTANT, "world"),
            ),
            credentialSource = DeepSeekTitleCredentialSource.DedicatedKey("sk-broke"),
        )
        assertEquals(1, calls)
        assertNull(outcome402.title)
        assertTrue(outcome402.isCredentialOrBillingFailure)
        assertTrue(outcome402.failure is HttpException)

        // Spend guard 拦截时一次 HTTP 都不发
        var guardCalls = 0
        val blockedClient = DeepSeekTitleClient(
            OkHttpClient.Builder().addInterceptor { error("should not invoke network") }.build(),
            CredentialPool(),
        )
        val borrowed = ProviderSetting.OpenAI(
            baseUrl = "https://api.deepseek.com/v1",
            apiKeys = listOf(
                ApiKeyEntry(id = "k1", key = "sk-disabled", enabled = false),
                ApiKeyEntry(id = "k2", key = "sk-enabled", enabled = true),
            ),
        )
        val outcomeBlocked = blockedClient.generateTitle(
            messages = listOf(DeepSeekTitleMessage(MessageRole.USER, "hi")),
            credentialSource = DeepSeekTitleCredentialSource.BorrowedProvider(borrowed),
            beforeBillableCall = {
                guardCalls++
                throw IllegalStateException("spend limit blocked")
            },
        )
        assertEquals(1, guardCalls)
        assertNull(outcomeBlocked.title)
        assertTrue(outcomeBlocked.isCredentialOrBillingFailure)
        assertNotNull(outcomeBlocked.failure)
    }

    @Test
    fun `normalizeConversationMessages merges consecutive same roles and drops leading assistant`() {
        val normalized = DeepSeekTitleClient.normalizeConversationMessages(
            listOf(
                DeepSeekTitleMessage(MessageRole.ASSISTANT, "greeting"),
                DeepSeekTitleMessage(MessageRole.SYSTEM, "sys"),
                DeepSeekTitleMessage(MessageRole.USER, "u1"),
                DeepSeekTitleMessage(MessageRole.USER, "u2"),
                DeepSeekTitleMessage(MessageRole.ASSISTANT, "a1"),
                DeepSeekTitleMessage(MessageRole.ASSISTANT, "a2"),
            )
        )
        assertEquals(2, normalized.size)
        assertEquals(MessageRole.USER, normalized[0].role)
        assertEquals("u1\n\nu2", normalized[0].text)
        assertEquals(MessageRole.ASSISTANT, normalized[1].role)
        assertEquals("a1\n\na2", normalized[1].text)
    }
}

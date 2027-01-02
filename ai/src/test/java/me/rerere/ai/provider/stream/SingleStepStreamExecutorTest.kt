package me.rerere.ai.provider.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.devin.DevinApiException
import me.rerere.ai.provider.providers.google.StreamedArgumentsFallbackException
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ThinkTagClosedCache
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.transformThinkTags
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class SingleStepStreamExecutorTest {

    private val model = Model(modelId = "test-chat", displayName = "Test Chat")

    private fun UIMessage.textBody(): String =
        parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
    private val providerSetting = ProviderSetting.OpenAI(
        baseUrl = "http://127.0.0.1:18080/v1",
        apiKey = "test-key",
        models = listOf(model),
    )

    private fun stubProvider(
        onStream: suspend (ProviderSetting, List<UIMessage>, TextGenerationParams) -> Flow<StreamChunk> = { _, _, _ ->
            error("unexpected streamText")
        },
        onGenerate: suspend (ProviderSetting, List<UIMessage>, TextGenerationParams) -> TextGenerationResult = { _, _, _ ->
            error("unexpected generateText")
        },
    ): Provider<ProviderSetting> = object : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult = onGenerate(providerSetting, messages, params)

        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> = onStream(providerSetting, messages, params)
    }

    @Test
    fun `20ms preview coalescing bypasses first delta and barriers and fires settled preview after stall`() = runBlocking {
        val clock = TestTimeSource()
        val executor = SingleStepStreamExecutor(timeSource = clock)
        val previews = mutableListOf<Pair<String, Boolean>>()
        val settledReceived = CompletableDeferred<Unit>()

        val provider = stubProvider(
            onStream = { _, _, _ ->
                flow {
                    // First delta flushes immediately even at t=0.
                    emit(StreamChunk.TextDelta("t1", "A"))
                    // Rapid deltas inside the 20ms coalesce window are batched together.
                    clock += 5.milliseconds
                    emit(StreamChunk.TextDelta("t1", "B"))
                    clock += 5.milliseconds
                    emit(StreamChunk.TextDelta("t1", "C"))
                    // Structural barrier bypasses the coalesce window immediately.
                    emit(StreamChunk.ReasoningStart("r1"))
                    emit(StreamChunk.ReasoningDelta("r1", "thought"))
                    emit(StreamChunk.ReasoningEnd("r1"))
                    // Stall past previewSettleMs so settled preview fires.
                    withTimeout(2_000) { settledReceived.await() }
                    clock += 100.milliseconds
                    emit(StreamChunk.Usage(UsageUpdate(promptTokens = 12, completionTokens = 8, totalTokens = 20)))
                    emit(StreamChunk.Finish("stop", conversationTitle = "Coalesce Title"))
                }
            },
        )

        val result = executor.execute(
            provider = provider,
            providerSetting = providerSetting,
            model = model,
            history = listOf(UIMessage.user("hi")),
            initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
            params = TextGenerationParams(model = model),
            config = SingleStepConfig(
                previewCoalesceMs = 20L,
                previewSettleMs = 40L,
            ),
            onPreview = { messages, settled ->
                previews += messages.last().textBody() to settled
                if (settled) settledReceived.complete(Unit)
            },
        )

        // First visible delta flushed immediately ("A"), then B+C were coalesced until the ReasoningEnd barrier ("ABC").
        assertEquals("A" to false, previews.first())
        assertTrue(
            "rapid deltas B and C must be coalesced rather than flushing B alone: $previews",
            previews.none { it.first == "AB" },
        )
        assertTrue("barrier must flush coalesced ABC immediately: $previews", ("ABC" to false) in previews)
        assertTrue("settled preview must fire after idle window: $previews", ("ABC" to true) in previews)

        assertEquals("ABC", result.assistantMessage.textBody())
        assertEquals("thought", result.assistantMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals(TokenUsage(promptTokens = 12, completionTokens = 8, totalTokens = 20), result.usage)
        assertTrue(result.hasCompleteUsage)
        assertEquals("stop", result.finishReason)
        assertNull(result.stopReason)
        assertEquals("Coalesce Title", result.conversationTitle)
        assertEquals(110L, result.generationTimeMs)
        assertEquals(model.modelId, result.assistantMessage.modelSnapshot?.modelId)
        assertNotNull(result.assistantMessage.finishedAt)
    }

    @Test
    fun `think tags transform live with closed cache reuse, zero-alloc fast-path, and finalize unclosed tags`() = runBlocking {
        // Zero-allocation fast-path for messages without <think>.
        val plain = listOf(UIMessage.user("hello"), UIMessage.assistant("normal answer"))
        assertSame(plain, plain.transformThinkTags(now = Instant.parse("2026-12-25T00:00:00Z"), generationFinished = true))

        // Closed cache reuses exact Reasoning instance across subsequent frames.
        val cache = ThinkTagClosedCache()
        val base = UIMessage.assistant("")
        val t0 = Instant.parse("2026-12-25T00:00:01Z")
        val t1 = Instant.parse("2026-12-25T00:00:02Z")
        val closed1 = listOf(base.copy(parts = listOf(UIMessagePart.Text("  <think>plan</think>Hi"))))
            .transformThinkTags(now = t0, generationFinished = false, closedCache = cache)
            .single()
        val closed2 = listOf(base.copy(parts = listOf(UIMessagePart.Text("  <think>plan</think>Hi there"))))
            .transformThinkTags(now = t1, generationFinished = false, closedCache = cache)
            .single()
        val r1 = closed1.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        val r2 = closed2.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertSame(r1, r2)
        assertEquals(t0, r2.finishedAt)
        assertEquals("Hi there", closed2.parts.filterIsInstance<UIMessagePart.Text>().single().text)

        // End-to-end streaming: unclosed <think> stays open in preview and closes on finish.
        val executor = SingleStepStreamExecutor()
        val previewReasoningStates = mutableListOf<Pair<String, Instant?>>()
        val unclosedProvider = stubProvider(
            onStream = { _, _, _ ->
                flow {
                    emit(StreamChunk.TextDelta("t1", "<think>working"))
                    delay(30L)
                    emit(StreamChunk.TextDelta("t1", " hard"))
                    emit(StreamChunk.Finish("length"))
                }
            },
        )
        val result = executor.execute(
            provider = unclosedProvider,
            providerSetting = providerSetting,
            model = model,
            history = listOf(UIMessage.user("think")),
            initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
            params = TextGenerationParams(model = model),
            onPreview = { messages, _ ->
                messages.last().parts.filterIsInstance<UIMessagePart.Reasoning>().firstOrNull()?.let {
                    previewReasoningStates += it.reasoning to it.finishedAt
                }
            },
        )

        assertTrue("live preview must show unclosed <think> as unfinished reasoning", previewReasoningStates.any { it.second == null })
        val finalReasoning = result.assistantMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("working hard", finalReasoning.reasoning)
        assertNotNull("finalization must stamp finishedAt on unclosed <think>", finalReasoning.finishedAt)
        assertEquals(MessageStopReason.MAX_TOKENS, result.stopReason)
    }

    @Test
    fun `rate limit policy computes Retry-After, exponential backoff, clamps max, and respects non-retryable filter`() = runBlocking {
        val policy = RateLimitRetryPolicy(maxRetries = 5, baseDelayMillis = 2_000L, maxDelayMillis = 30_000L)
        assertEquals(1_000L, computeRateLimitDelayMs(policy, RateLimitedStatus(429, 1_000L), retries = 0))
        assertEquals(30_000L, computeRateLimitDelayMs(policy, RateLimitedStatus(429, 90_000L), retries = 0))
        assertEquals(0L, computeRateLimitDelayMs(policy, RateLimitedStatus(429, -100L), retries = 0))
        assertEquals(2_000L, computeRateLimitDelayMs(policy, RateLimitedStatus(429, null), retries = 0))
        assertEquals(4_000L, computeRateLimitDelayMs(policy, RateLimitedStatus(429, null), retries = 1))
        assertEquals(30_000L, computeRateLimitDelayMs(policy, RateLimitedStatus(429, null), retries = 4))
        assertEquals(30_000L, computeRateLimitDelayMs(policy, RateLimitedStatus(429, null), retries = 100))

        assertNull(rateLimitedStatus(HttpException("bad", statusCode = 400)))
        assertEquals(503, rateLimitedStatus(DevinApiException(503, "busy"))?.statusCode)
        val wrapped429 = IllegalStateException("stop", HttpException("limit", statusCode = 429, retryAfterMillis = 500L))
        assertEquals(429, rateLimitedStatus(wrapped429)?.statusCode)
        assertNull(rateLimitedStatus(wrapped429) { it is IllegalStateException })

        // End-to-end 429 Retry-After then exponential backoff then success, with retry status cleared on first chunk.
        val attempts = AtomicInteger(0)
        val statuses = Collections.synchronizedList(mutableListOf<String?>())
        val provider = stubProvider(
            onStream = { _, _, _ ->
                flow {
                    when (attempts.incrementAndGet()) {
                        1 -> throw HttpException("rate limited", statusCode = 429, retryAfterMillis = 5L)
                        2 -> throw HttpException("rate limited", statusCode = 429, retryAfterMillis = null)
                        else -> {
                            emit(StreamChunk.TextDelta("t1", "recovered"))
                            emit(StreamChunk.Finish("stop"))
                        }
                    }
                }
            },
        )

        val result = SingleStepStreamExecutor().execute(
            provider = provider,
            providerSetting = providerSetting,
            model = model,
            history = listOf(UIMessage.user("hi")),
            initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
            params = TextGenerationParams(model = model),
            config = SingleStepConfig(
                rateLimitRetryPolicy = RateLimitRetryPolicy(maxRetries = 3, baseDelayMillis = 10L, maxDelayMillis = 50L),
            ),
            onRetryStatus = { statuses += it },
        )

        assertEquals(3, attempts.get())
        assertEquals("recovered", result.assistantMessage.textBody())
        assertTrue("expected two retry status updates: $statuses", statuses.count { it != null } == 2)
        assertNull("retry status must clear once stream succeeds", statuses.last())
    }

    @Test
    fun `IOException retries with backoff, protocol errors never retry, and cancelled coroutine never retries IOException`() = runBlocking {
        // 1. Streaming IOException retries and succeeds.
        val attempts = AtomicInteger(0)
        val provider = stubProvider(
            onStream = { _, _, _ ->
                flow {
                    if (attempts.incrementAndGet() <= 2) {
                        throw IOException("connection reset")
                    }
                    emit(StreamChunk.TextDelta("t1", "back online"))
                    emit(StreamChunk.Finish("stop"))
                }
            },
        )
        val result = SingleStepStreamExecutor().execute(
            provider = provider,
            providerSetting = providerSetting,
            model = model,
            history = listOf(UIMessage.user("hi")),
            initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
            params = TextGenerationParams(model = model),
            config = SingleStepConfig(
                networkRetryPolicy = NetworkRetryPolicy(maxRetries = 3, initialDelayMs = 5L),
            ),
        )
        assertEquals(3, attempts.get())
        assertEquals("back online", result.assistantMessage.textBody())

        // 2. ToolStreamProtocolException is never retried.
        val protocolAttempts = AtomicInteger(0)
        val protocolProvider = stubProvider(
            onStream = { _, _, _ ->
                flow {
                    protocolAttempts.incrementAndGet()
                    throw ToolStreamProtocolException("bad_wire", "protocol broken")
                }
            },
        )
        try {
            SingleStepStreamExecutor().execute(
                provider = protocolProvider,
                providerSetting = providerSetting,
                model = model,
                history = listOf(UIMessage.user("hi")),
                initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
                params = TextGenerationParams(model = model),
            )
            fail("expected ToolStreamProtocolException")
        } catch (expected: ToolStreamProtocolException) {
            assertEquals("bad_wire", expected.code)
        }
        assertEquals(1, protocolAttempts.get())

        // 3. Cancellation causing socket IOException("canceled") must NOT retry because ensureActive() throws CancellationException.
        val cancelledAttempts = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val cancellingJob = launch(start = CoroutineStart.UNDISPATCHED) {
            SingleStepStreamExecutor().execute(
                provider = stubProvider(
                    onStream = { _, _, _ ->
                        flow {
                            cancelledAttempts.incrementAndGet()
                            entered.complete(Unit)
                            try {
                                awaitCancellation()
                            } catch (_: CancellationException) {
                                // Simulate OkHttp closing the socket and throwing IOException("Canceled") during coroutine cancel.
                                throw IOException("Canceled")
                            }
                        }
                    },
                ),
                providerSetting = providerSetting,
                model = model,
                history = listOf(UIMessage.user("hi")),
                initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
                params = TextGenerationParams(model = model),
                config = SingleStepConfig(
                    networkRetryPolicy = NetworkRetryPolicy(maxRetries = 3, initialDelayMs = 5L),
                ),
            )
        }
        entered.await()
        cancellingJob.cancelAndJoin()
        assertEquals("cancelled IOException must never trigger a retry", 1, cancelledAttempts.get())
    }

    @Test
    fun `cancel retains native reasoning, unclosed think tag reasoning, and partial body with finishReasoning under desktop policy`() = runBlocking {
        // Case A: Cancelled during pure native ReasoningDelta (no text yet).
        val nativeReasoningStarted = CompletableDeferred<Unit>()
        val retainedNative = AtomicReference<List<UIMessage>?>(null)
        val nativeJob = launch(start = CoroutineStart.UNDISPATCHED) {
            SingleStepStreamExecutor().execute(
                provider = stubProvider(
                    onStream = { _, _, _ ->
                        flow {
                            emit(StreamChunk.ReasoningStart("r1"))
                            emit(StreamChunk.ReasoningDelta("r1", "deep reasoning in progress"))
                            nativeReasoningStarted.complete(Unit)
                            awaitCancellation()
                        }
                    },
                ),
                providerSetting = providerSetting,
                model = model,
                history = listOf(UIMessage.user("solve")),
                initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
                params = TextGenerationParams(model = model),
                config = SingleStepConfig(cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING),
                onCancelledRetained = { retainedNative.set(it) },
            )
        }
        nativeReasoningStarted.await()
        nativeJob.cancelAndJoin()
        val nativeAssistant = retainedNative.get()?.last()
        assertNotNull("pure native reasoning must be retained on cancel", nativeAssistant)
        val nativeReasoning = nativeAssistant!!.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("deep reasoning in progress", nativeReasoning.reasoning)
        assertNotNull("finishReasoning() must stamp finishedAt on cancel", nativeReasoning.finishedAt)

        // Case B: Cancelled during unclosed <think> tag (still in thinking phase).
        val thinkTagStarted = CompletableDeferred<Unit>()
        val retainedThinkTag = AtomicReference<List<UIMessage>?>(null)
        val thinkTagJob = launch(start = CoroutineStart.UNDISPATCHED) {
            SingleStepStreamExecutor().execute(
                provider = stubProvider(
                    onStream = { _, _, _ ->
                        flow {
                            emit(StreamChunk.TextDelta("t1", "<think>tag thought still streaming"))
                            thinkTagStarted.complete(Unit)
                            awaitCancellation()
                        }
                    },
                ),
                providerSetting = providerSetting,
                model = model,
                history = listOf(UIMessage.user("solve")),
                initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
                params = TextGenerationParams(model = model),
                config = SingleStepConfig(cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING),
                onCancelledRetained = { retainedThinkTag.set(it) },
            )
        }
        thinkTagStarted.await()
        thinkTagJob.cancelAndJoin()
        val thinkTagAssistant = retainedThinkTag.get()?.last()
        assertNotNull("unclosed <think> phase must be retained on cancel", thinkTagAssistant)
        val thinkReasoning = thinkTagAssistant!!.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("tag thought still streaming", thinkReasoning.reasoning)
        assertNotNull("unclosed <think> reasoning must close finishedAt on cancel", thinkReasoning.finishedAt)

        // Case C: Cancelled during body phase after live previews were already emitted.
        val bodyStarted = CompletableDeferred<Unit>()
        val retainedBody = AtomicReference<List<UIMessage>?>(null)
        val previews = Collections.synchronizedList(mutableListOf<String>())
        val bodyJob = launch(start = CoroutineStart.UNDISPATCHED) {
            SingleStepStreamExecutor().execute(
                provider = stubProvider(
                    onStream = { _, _, _ ->
                        flow {
                            emit(StreamChunk.TextDelta("t1", "<think>done</think>Half of the answer"))
                            bodyStarted.complete(Unit)
                            awaitCancellation()
                        }
                    },
                ),
                providerSetting = providerSetting,
                model = model,
                history = listOf(UIMessage.user("write")),
                initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
                params = TextGenerationParams(model = model),
                config = SingleStepConfig(cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING),
                onPreview = { msgs, _ -> previews += msgs.last().textBody() },
                onCancelledRetained = { retainedBody.set(it) },
            )
        }
        bodyStarted.await()
        bodyJob.cancelAndJoin()
        assertTrue("live preview should have fired before cancel", previews.isNotEmpty())
        val bodyAssistant = retainedBody.get()?.last()
        assertNotNull("body phase must still retain on cancel even after live preview", bodyAssistant)
        assertEquals("done", bodyAssistant!!.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertNotNull(bodyAssistant.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
        assertEquals("Half of the answer", bodyAssistant.textBody())
    }

    @Test
    fun `StreamAttemptCollector respects WHEN_NO_LIVE_PREVIEW Android cancel retention policy`() = runBlocking {
        val collector = StreamAttemptCollector()

        // publishPreview = true -> WHEN_NO_LIVE_PREVIEW must NOT invoke onCancelledRetained.
        val startedPreview = CompletableDeferred<Unit>()
        val previewRetained = AtomicReference<List<UIMessage>?>(null)
        val previewJob = launch(start = CoroutineStart.UNDISPATCHED) {
            collector.collectAttempt(
                stream = flow {
                    emit(StreamChunk.TextDelta("t1", "live"))
                    startedPreview.complete(Unit)
                    awaitCancellation()
                },
                model = model,
                responseBase = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
                publishPreview = true,
                cancelRetention = CancelledRetentionPolicy.WHEN_NO_LIVE_PREVIEW,
                hasRetainableContent = ::hasVisibleOrReasoningContent,
                onPreview = { _, _ -> },
                onCancelledRetained = { previewRetained.set(it) },
            )
        }
        startedPreview.await()
        previewJob.cancelAndJoin()
        assertNull(previewRetained.get())

        // publishPreview = false -> WHEN_NO_LIVE_PREVIEW MUST invoke onCancelledRetained with finishReasoning().
        val startedSilent = CompletableDeferred<Unit>()
        val silentRetained = AtomicReference<List<UIMessage>?>(null)
        val silentJob = launch(start = CoroutineStart.UNDISPATCHED) {
            collector.collectAttempt(
                stream = flow {
                    emit(StreamChunk.ReasoningDelta("r1", "hidden"))
                    emit(StreamChunk.TextDelta("t1", "saved"))
                    startedSilent.complete(Unit)
                    awaitCancellation()
                },
                model = model,
                responseBase = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
                publishPreview = false,
                cancelRetention = CancelledRetentionPolicy.WHEN_NO_LIVE_PREVIEW,
                hasRetainableContent = ::hasVisibleOrReasoningContent,
                onPreview = { _, _ -> fail("no preview allowed when publishPreview=false") },
                onCancelledRetained = { silentRetained.set(it) },
            )
        }
        startedSilent.await()
        silentJob.cancelAndJoin()
        val retained = silentRetained.get()?.last()
        assertNotNull(retained)
        assertEquals("saved", retained!!.textBody())
        assertNotNull(retained.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `non-streaming generateText path retries 429 and IOException, strips think tags, and settles stats`() = runBlocking {
        val attempts = AtomicInteger(0)
        val provider = stubProvider(
            onGenerate = { _, _, _ ->
                when (attempts.incrementAndGet()) {
                    1 -> throw HttpException("too many requests", statusCode = 429, retryAfterMillis = 5L)
                    2 -> throw IOException("transient reset")
                    else -> TextGenerationResult(
                        id = "resp-1",
                        model = model.modelId,
                        message = UIMessage.assistant("<think>quiet check</think>Final non-stream answer"),
                        finishReason = "stop",
                        usage = TokenUsage(promptTokens = 15, completionTokens = 25, totalTokens = 40),
                        hasCompleteUsage = true,
                        conversationTitle = "Non-Stream Title",
                    )
                }
            },
        )
        val assistantBase = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id)
        val result = SingleStepStreamExecutor().execute(
            provider = provider,
            providerSetting = providerSetting,
            model = model,
            history = listOf(UIMessage.user("question")),
            initialAssistant = assistantBase,
            params = TextGenerationParams(model = model),
            config = SingleStepConfig(
                stream = false,
                rateLimitRetryPolicy = RateLimitRetryPolicy(maxRetries = 2, baseDelayMillis = 5L, maxDelayMillis = 20L),
                networkRetryPolicy = NetworkRetryPolicy(maxRetries = 2, initialDelayMs = 5L),
            ),
        )

        assertEquals(3, attempts.get())
        assertEquals(assistantBase.id, result.assistantMessage.id)
        assertEquals("quiet check", result.assistantMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertNotNull(result.assistantMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
        assertEquals("Final non-stream answer", result.assistantMessage.textBody())
        assertEquals(TokenUsage(promptTokens = 15, completionTokens = 25, totalTokens = 40), result.usage)
        assertTrue(result.hasCompleteUsage)
        assertEquals("stop", result.finishReason)
        assertEquals("Non-Stream Title", result.conversationTitle)
        assertEquals(model.displayName, result.assistantMessage.modelSnapshot?.displayName)
        assertTrue(result.generationTimeMs >= 0L)
    }

    @Test
    fun `custom OpenAI-compatible gateway without TextStart, with think tags, 429 retry, and custom headers and body`() = runBlocking {
        val capturedRequests = CopyOnWriteArrayList<Request>()
        val capturedBodies = CopyOnWriteArrayList<String>()
        val requestCount = AtomicInteger(0)

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            capturedRequests += req
            val bodyBuffer = Buffer()
            req.body?.writeTo(bodyBuffer)
            capturedBodies += bodyBuffer.readUtf8()

            if (requestCount.incrementAndGet() == 1) {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(429)
                    .message("Too Many Requests")
                    .header("Retry-After", "0")
                    .body("""{"error":{"message":"slow down"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                // Gateway emits raw content deltas directly (no explicit role/start frame before content),
                // embeds <think>...</think> inline, and closes with usage + finish_reason.
                val sse = listOf(
                    """{"id":"gw-1","model":"gw-model","choices":[{"index":0,"delta":{"content":"<think>gateway step</think>"}}]}""",
                    """{"id":"gw-1","model":"gw-model","choices":[{"index":0,"delta":{"content":"Hello from custom gateway"}}]}""",
                    """{"id":"gw-1","model":"gw-model","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":9,"completion_tokens":11,"total_tokens":20}}""",
                    "[DONE]",
                ).joinToString("") { "data: $it\n\n" }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(sse.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
        }.build()

        try {
            val gwModel = Model(modelId = "gw-model", displayName = "Gateway Model")
            val gwSetting = ProviderSetting.OpenAI(
                baseUrl = "http://127.0.0.1:19999/custom/v1",
                apiKey = "gw-secret",
                models = listOf(gwModel),
                customHeaders = listOf(CustomHeader("X-Provider-Header", "from-provider")),
            )
            val provider = ProviderManager(client).getProviderByType(gwSetting)
            val params = TextGenerationParams(
                model = gwModel,
                customHeaders = listOf(CustomHeader("X-Custom-Gateway", "ok")),
                customBody = listOf(CustomBody("custom_flag", JsonPrimitive(true))),
            )

            val result = withTimeout(10_000) {
                SingleStepStreamExecutor().execute(
                    provider = provider,
                    providerSetting = gwSetting,
                    model = gwModel,
                    history = listOf(UIMessage.user("ping")),
                    initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = gwModel.id),
                    params = params,
                    config = SingleStepConfig(
                        rateLimitRetryPolicy = RateLimitRetryPolicy(maxRetries = 2, baseDelayMillis = 10L, maxDelayMillis = 50L),
                    ),
                )
            }

            assertEquals(2, requestCount.get())
            assertEquals("gateway step", result.assistantMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
            assertNotNull(result.assistantMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
            assertEquals("Hello from custom gateway", result.assistantMessage.textBody())
            assertEquals(TokenUsage(promptTokens = 9, completionTokens = 11, totalTokens = 20), result.usage)
            assertEquals("stop", result.finishReason)

            // Verify custom URL, custom headers, and custom body were passed through on both attempts.
            for (i in capturedRequests.indices) {
                val req = capturedRequests[i]
                assertEquals("http://127.0.0.1:19999/custom/v1/chat/completions", req.url.toString())
                assertEquals("ok", req.header("X-Custom-Gateway"))
                assertEquals("from-provider", req.header("X-Provider-Header"))
                val bodyJson = json.parseToJsonElement(capturedBodies[i]).jsonObject
                assertEquals("true", bodyJson["custom_flag"]!!.jsonPrimitive.content)
            }
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `streamed arguments fallback disables allowStreamedToolArguments on retry`() = runBlocking {
        val observedAllow = CopyOnWriteArrayList<Boolean>()
        val attempts = AtomicInteger()
        val provider = stubProvider(
            onStream = { _, _, params ->
                observedAllow += params.allowStreamedToolArguments
                flow {
                    if (attempts.incrementAndGet() == 1) {
                        throw StreamedArgumentsFallbackException("malformed", code = "google_incomplete_tool_call")
                    }
                    emit(StreamChunk.TextDelta("t1", "recovered"))
                    emit(StreamChunk.Finish("STOP"))
                }
            },
        )
        val result = SingleStepStreamExecutor().execute(
            provider = provider,
            providerSetting = providerSetting,
            model = model,
            history = listOf(UIMessage.user("hi")),
            initialAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id),
            params = TextGenerationParams(model = model, allowStreamedToolArguments = true),
            config = SingleStepConfig(
                networkRetryPolicy = NetworkRetryPolicy(maxRetries = 2, initialDelayMs = 1L),
            ),
        )
        assertEquals("recovered", result.assistantMessage.textBody())
        assertEquals(listOf(true, false), observedAllow.toList())
    }
}

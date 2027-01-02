package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AgyProviderAttempt
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.utils.JsonInstant
import okhttp3.OkHttpClient
import me.rerere.rikkihub.data.ai.tavern.TavernRegexOutputTransformer
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.datastore.NetworkSetting
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.withRegexScripts
import me.rerere.tavern.regex.QuickJsRegexRuntime
import me.rerere.tavern.regex.RegexPlacement
import me.rerere.tavern.regex.RegexScript
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * 流式收尾：20 ms 合并缓冲与酒馆正则预览节流在终态（出错、停顿、多步）下不能把旧快照留成最终内容。
 * 正则节流用冻结的 [TestTimeSource]：所有重复求值都落在节流窗口内，等价于真机上的快速连发。
 */
class GenerationLoopStreamTailTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val runtime = TavernRuntime(regexFactory = QuickJsRegexRuntime())
    private val clock = TestTimeSource()
    private val regexTransformer = TavernRegexOutputTransformer(runtime).apply { timeSource = clock }
    private val model: Model = testChatModel()
    private val noRetry = testSettings(model).copy(networkSetting = NetworkSetting(enableAutoRetry = false))

    /** x → y：输出与输入不同，节流命中时会返回上一次的输出。 */
    private val regexAssistant = Assistant(
        promptPreset = AssistantPresets.withSystemPrompt("P").withRegexScripts(
            listOf(
                RegexScript(
                    id = "xy",
                    scriptName = "xy",
                    findRegex = "/x/g",
                    replaceString = "y",
                    placement = listOf(RegexPlacement.AI_OUTPUT),
                )
            )
        ),
    )

    @After
    fun tearDown() {
        runtime.close()
    }

    private fun providerOf(body: suspend kotlinx.coroutines.flow.FlowCollector<StreamChunk>.() -> Unit) =
        object : Provider<ProviderSetting> by ScriptedProvider(ArrayDeque()) {
            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = flow { body() }
        }

    private fun UIMessage.lastText() = (parts.last() as UIMessagePart.Text).text

    @Test
    fun `non retryable error while the trailing flush waits on a busy consumer still publishes the buffered tail`() =
        runBlocking {
            val loop = testGenerationLoop(
                providerOf {
                    emit(StreamChunk.TextStart("t"))
                    emit(StreamChunk.TextDelta("t", "a"))
                    emit(StreamChunk.TextDelta("t", "b"))
                    // 合并窗口到期后 trailing flush 发 "ab"，但消费者还在处理 "a"，flush 挂在 send 上
                    delay(STREAM_PREVIEW_COALESCE_MS + 60L)
                    throw IOException("socket dropped")
                },
                FakeContext(tempFolder.newFolder()),
            )
            val emitted = mutableListOf<String>()
            val failure = runCatching {
                // 与 ChatService 一致：buffer(0) 让 send 等消费者真正接收
                loop.generateText(noRetry, model, listOf(UIMessage.user("hi")), assistant = testAssistant())
                    .buffer(0)
                    .collect { chunk ->
                        if (chunk is GenerationChunk.Messages) {
                            val text = chunk.messages.last().toText()
                            emitted += text
                            if (text == "a") delay(STREAM_PREVIEW_COALESCE_MS + 200L)
                        }
                    }
            }.exceptionOrNull()

            assertTrue("expected IOException, got $failure", failure is IOException)
            assertEquals("ab", emitted.last())
        }

    @Test
    fun `non retryable error publishes the fully regexed text instead of a throttled preview`() = runBlocking {
        val loop = testGenerationLoop(
            providerOf {
                emit(StreamChunk.TextStart("t"))
                emit(StreamChunk.TextDelta("t", "x1 "))
                delay(STREAM_PREVIEW_COALESCE_MS + 15L)
                emit(StreamChunk.TextDelta("t", "x2 "))
                throw IOException("socket dropped")
            },
            FakeContext(tempFolder.newFolder()),
        )
        val emitted = mutableListOf<String>()
        val failure = runCatching {
            loop.generateText(
                noRetry, model, listOf(UIMessage.user("hi")),
                outputTransformers = listOf(regexTransformer),
                assistant = regexAssistant,
            ).buffer(0).collect { chunk ->
                // buffer(0) 同 ChatService：rendezvous 交出尾帧后生产侧紧接着抛错，最容易丢这一帧
                if (chunk is GenerationChunk.Messages) emitted += chunk.messages.last().lastText()
            }
        }.exceptionOrNull()

        assertTrue("expected IOException, got $failure", failure is IOException)
        assertEquals("y1 y2 ", emitted.last())
    }

    @Test
    fun `second step preview never shows the first step regex output`() = runBlocking {
        val provider = ScriptedProvider(
            ArrayDeque(
                listOf(
                    ScriptedAttempt(
                        listOf(
                            StreamChunk.TextStart("t1"),
                            StreamChunk.TextDelta("t1", "x1 "),
                            StreamChunk.TextEnd("t1"),
                            StreamChunk.ToolCallStart(id = "c1", toolName = "echo_tool"),
                            StreamChunk.ToolCallDelta(id = "c1", inputDelta = "{}"),
                            StreamChunk.ToolCallEnd(id = "c1"),
                            StreamChunk.Finish("tool_calls"),
                        )
                    ),
                    textStepScript("x2", id = "t2"),
                )
            )
        )
        val loop = testGenerationLoop(provider, FakeContext(tempFolder.newFolder()))
        val stepTwoTexts = mutableListOf<String>()
        loop.generateText(
            testSettings(model), model, listOf(UIMessage.user("hi")),
            outputTransformers = listOf(regexTransformer),
            assistant = regexAssistant,
            tools = listOf(echoTool()),
        ).collect { chunk ->
            val reply = (chunk as? GenerationChunk.Messages)?.messages?.last() ?: return@collect
            if (reply.parts.size == 3) stepTwoTexts += reply.lastText().ifEmpty { return@collect }
        }

        assertTrue("step two produced no preview", stepTwoTexts.isNotEmpty())
        assertEquals(listOf("y2"), stepTwoTexts.distinct())
    }

    @Test
    fun `preview catches up with the regexed text once the stream stalls past the throttle window`() = runBlocking {
        val emitted = mutableListOf<String>()
        var shownDuringStall: String? = null
        val loop = testGenerationLoop(
            providerOf {
                emit(StreamChunk.TextStart("t"))
                emit(StreamChunk.TextDelta("t", "x1 "))
                delay(STREAM_PREVIEW_COALESCE_MS + 15L)
                emit(StreamChunk.TextDelta("t", "x2 "))
                // 上游停顿（比如服务端卡住）：节流窗口早已过去，之后再没有新分片
                clock += 1.seconds
                delay(500L)
                shownDuringStall = emitted.last()
                throw IOException("socket dropped")
            },
            FakeContext(tempFolder.newFolder()),
        )
        runCatching {
            loop.generateText(
                noRetry, model, listOf(UIMessage.user("hi")),
                outputTransformers = listOf(regexTransformer),
                assistant = regexAssistant,
            ).collect { chunk ->
                if (chunk is GenerationChunk.Messages) emitted += chunk.messages.last().lastText()
            }
        }

        assertEquals("y1 y2 ", shownDuringStall)
    }

    @Test
    fun `stopping while waiting to retry leaves the whole failed attempt on screen`() = runBlocking {
        val loop = testGenerationLoop(
            providerOf {
                emit(StreamChunk.TextStart("t"))
                emit(StreamChunk.TextDelta("t", "x1 "))
                delay(STREAM_PREVIEW_COALESCE_MS + 15L)
                emit(StreamChunk.TextDelta("t", "x2 "))
                throw IOException("socket dropped")
            },
            FakeContext(tempFolder.newFolder()),
        )
        val emitted = mutableListOf<String>()
        val generation = launch {
            loop.generateText(
                testSettings(model), model, listOf(UIMessage.user("hi")),
                outputTransformers = listOf(regexTransformer),
                assistant = regexAssistant,
            ).buffer(0).collect { chunk ->
                if (chunk is GenerationChunk.Messages) emitted += chunk.messages.last().lastText()
            }
        }
        // 第一次重试前要等 1 s；用户在这期间按停止
        delay(400L)
        generation.cancelAndJoin()

        assertEquals("y1 y2 ", emitted.last())
    }

    @Test
    fun `onAgyReply delivers tail and Reset before upstream failure across buffer capacities 0 default and 64`() =
        runBlocking {
            val agyModel = testChatModel()
            val agyProviderSetting = ProviderSetting.AntigravityCli(
                id = ProviderSetting.AntigravityCli.ID,
                models = listOf(agyModel),
                hostId = "local",
                sourceRevision = "rev-1",
            )
            val agySettings = Settings(
                providers = listOf(agyProviderSetting),
                networkSetting = NetworkSetting(enableAutoRetry = false),
            )
            for (capacity in listOf(0, Channel.BUFFERED, 64)) {
                val firstPreviewSeen = CompletableDeferred<Unit>()
                val producerEnqueuedAll = CompletableDeferred<Unit>()
                val releaseConsumer = CompletableDeferred<Unit>()
                val provider = object : Provider<ProviderSetting> by ScriptedProvider(ArrayDeque()) {
                    override suspend fun streamText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ): Flow<StreamChunk> = channelFlowDeliveringFailure<StreamChunk> {
                        val attempt = currentCoroutineContext()[AgyProviderAttempt]
                        attempt?.beginRequest()
                        attempt?.writing()
                        trySend(StreamChunk.TextStart("1"))
                        trySend(StreamChunk.TextDelta("1", "first "))
                        firstPreviewSeen.await()
                        trySend(StreamChunk.TextDelta("1", "tail"))
                        trySend(StreamChunk.TextEnd("1"))
                        trySend(StreamChunk.Reset)
                        producerEnqueuedAll.complete(Unit)
                        throw IOException("upstream failure after reset ($capacity)")
                    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
                }
                val context = FakeContext(tempFolder.newFolder())
                val loop = GenerationLoop(
                    context = context,
                    providerManager = ProviderManager(OkHttpClient(), context.cacheDir, context.filesDir).apply {
                        registerProvider("antigravity_cli", provider)
                    },
                    json = JsonInstant,
                ).apply {
                    statusStrings = StatusStringResolver { resId, args -> "status:$resId:" + args.joinToString(",") }
                }

                val events = mutableListOf<AgyReplyFrame>()
                val controller = launch(Dispatchers.Default) {
                    producerEnqueuedAll.await()
                    releaseConsumer.complete(Unit)
                }
                val failure = runCatching {
                    val flow = loop.generateTextObserved(
                        settings = agySettings,
                        model = agyModel,
                        messages = listOf(UIMessage.user("hi")),
                        assistant = testAssistant(),
                        onAgyReply = { frame ->
                            events += frame
                            if (frame is AgyReplyFrame.Update &&
                                frame.phase == AgyReplyFrame.Phase.PREVIEW &&
                                firstPreviewSeen.complete(Unit)
                            ) {
                                releaseConsumer.await()
                            }
                        },
                    )
                    val buffered = if (capacity == Channel.BUFFERED) flow else flow.buffer(capacity)
                    buffered.collect {}
                }.exceptionOrNull()
                controller.join()

                assertTrue("buffer=$capacity expected IOException, got $failure", failure is IOException)
                val interrupted = events.filterIsInstance<AgyReplyFrame.Interrupted>()
                assertEquals("buffer=$capacity must deliver Reset once", 1, interrupted.size)
                assertEquals(
                    "buffer=$capacity must retain full tail before Reset",
                    "first tail",
                    interrupted.single().attempt.frame.messages.last().toText(),
                )
                assertEquals(
                    MessageStopReason.INCOMPLETE,
                    interrupted.single().attempt.frame.messages.last().stopReason,
                )
                assertTrue(
                    "buffer=$capacity must not emit FAILED for empty B",
                    events.none { it is AgyReplyFrame.Update && it.phase == AgyReplyFrame.Phase.FAILED },
                )
                val closed = events.filterIsInstance<AgyReplyFrame.Closed>().single()
                assertTrue(closed.failure is IOException)
            }
        }

    @Test
    fun `onAgyReply non-stream cancel drains Pending tail and publishes CANCELLED with finalUsage`() = runBlocking {
        val agyModel = testChatModel()
        val agyProviderSetting = ProviderSetting.AntigravityCli(
            id = ProviderSetting.AntigravityCli.ID,
            models = listOf(agyModel),
            hostId = "local",
            sourceRevision = "rev-1",
        )
        val agySettings = Settings(
            providers = listOf(agyProviderSetting),
            networkSetting = NetworkSetting(enableAutoRetry = false),
        )
        val offeredTail = CompletableDeferred<Unit>()
        val provider = object : Provider<ProviderSetting> by ScriptedProvider(ArrayDeque()) {
            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = channelFlowDeliveringFailure<StreamChunk> {
                val attempt = currentCoroutineContext()[AgyProviderAttempt]
                attempt?.beginRequest()
                attempt?.writing()
                fun sendTracked(chunk: StreamChunk) {
                    attempt?.pending?.offered(chunk)
                    trySend(chunk)
                }
                try {
                    sendTracked(StreamChunk.TextStart("1"))
                    sendTracked(StreamChunk.TextDelta("1", "non-stream "))
                    sendTracked(StreamChunk.TextDelta("1", "pending tail"))
                    sendTracked(StreamChunk.Usage(UsageUpdate(promptTokens = 50, completionTokens = 9)))
                    offeredTail.complete(Unit)
                    delay(10_000L)
                } finally {
                    attempt?.finalUsage = TokenUsage(promptTokens = 50, completionTokens = 9, totalTokens = 59)
                }
            }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
        }
        val context = FakeContext(tempFolder.newFolder())
        val loop = GenerationLoop(
            context = context,
            providerManager = ProviderManager(OkHttpClient(), context.cacheDir, context.filesDir).apply {
                registerProvider("antigravity_cli", provider)
            },
            json = JsonInstant,
        ).apply {
            statusStrings = StatusStringResolver { resId, args -> "status:$resId:" + args.joinToString(",") }
        }

        val events = mutableListOf<AgyReplyFrame>()
        val job = launch {
            loop.generateTextObserved(
                settings = agySettings,
                model = agyModel,
                messages = listOf(UIMessage.user("hi")),
                assistant = testAssistant().copy(streamOutput = false),
                onAgyReply = { events += it },
            ).buffer(0).collect {}
        }
        offeredTail.await()
        delay(30L)
        job.cancelAndJoin()

        assertTrue("non-stream must emit zero previews", events.none { it is AgyReplyFrame.Update && it.phase == AgyReplyFrame.Phase.PREVIEW })
        val cancelled = events.filterIsInstance<AgyReplyFrame.Update>().single { it.phase == AgyReplyFrame.Phase.CANCELLED }
        assertEquals("non-stream pending tail", cancelled.frame.messages.last().toText())
        val closed = events.filterIsInstance<AgyReplyFrame.Closed>().single()
        assertEquals(TokenUsage(promptTokens = 50, completionTokens = 9, totalTokens = 59), closed.facts.finalUsage)
    }
}

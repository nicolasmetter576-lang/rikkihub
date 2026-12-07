package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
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
}

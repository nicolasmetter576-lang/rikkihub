package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.model.CollaborationConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextContinuationTest {
    @get:Rule val temp = TemporaryFolder()
    private val model = testChatModel()
    private val usage = TokenUsage(20, 64, totalTokens = 84)
    private val draft = "第一行🌙\n  第二行，未完"

    private suspend fun generate(
        provider: ScriptedProvider,
        enabled: Boolean,
        stream: Boolean = true,
        tools: List<Tool> = emptyList(),
        window: Int = model.contextLength,
        budget: Int? = 64,
    ): List<GenerationChunk> {
        val target = model.copy(contextLength = window)
        return testGenerationLoop(provider, FakeContext(temp.newFolder())).generateText(
            settings = testSettings(target), model = target,
            messages = listOf(UIMessage.user("write")),
            assistant = testAssistant(stream).copy(maxTokens = budget, collaboration = CollaborationConfig(autoContinue = enabled)),
            tools = tools,
        ).toList()
    }

    private fun List<GenerationChunk>.reply() = filterIsInstance<GenerationChunk.Messages>().last().messages.last()

    @Test
    fun continuesOnlyAfterTheOutputLimitAndMergesOneExactBoundary() = runBlocking {
        val provider = ScriptedProvider(ArrayDeque(listOf(
            textStepScript(draft, usage = usage, finishReason = "length"),
            textStepScript(draft + "的章节\n", usage = TokenUsage(90, 11, totalTokens = 101)),
        )))
        val chunks = generate(provider, true, tools = listOf(echoTool()))
        assertEquals(2, provider.streamMessages.size)
        assertEquals(listOf("write"), provider.streamMessages.last().filter { it.role == MessageRole.USER }.map { it.toText() })
        assertTrue(provider.streamParams.last().tools.isEmpty())
        assertEquals(draft + "的章节\n", chunks.reply().toRawText())
        assertEquals(185, chunks.reply().usage?.totalTokens)
        assertEquals(listOf("length", "stop"), chunks.filterIsInstance<GenerationChunk.StepFinished>().map { it.finishReason })
    }

    @Test
    fun rejectsAFalseBoundaryAndDoesNotPublishTheUnverifiedSuffix() = runBlocking {
        val provider = ScriptedProvider(ArrayDeque(listOf(
            textStepScript(draft, usage = usage, finishReason = "max_tokens"),
            textStepScript("未完的错误接续"),
        )))
        val chunks = generate(provider, true)
        assertEquals(2, provider.streamAttempts.size)
        assertEquals(draft, chunks.reply().toRawText())
        assertFalse(chunks.filterIsInstance<GenerationChunk.Messages>().any { it.messages.last().toRawText().contains("错误接续") })
    }

    @Test
    fun disabledUnknownBudgetContextExhaustionAndRefusalNeverStartAnExtraRequest() = runBlocking {
        suspend fun count(reason: String, enabled: Boolean = true, budget: Int? = 64, window: Int = 32_768): Int {
            val provider = ScriptedProvider(ArrayDeque(listOf(textStepScript(draft, usage = usage, finishReason = reason))))
            val chunks = generate(provider, enabled, window = window, budget = budget)
            assertEquals(draft, chunks.reply().toRawText())
            return provider.streamMessages.size
        }
        assertEquals(1, count("length", false))
        assertEquals(1, count("length", budget = null))
        assertEquals(1, count("length", budget = 512))
        assertEquals(1, count("model_context_window_exceeded"))
        assertEquals(1, count("MAX_TOKENS", window = 84))
        assertEquals(1, count("refusal"))
        assertEquals(1, count("unknown"))
    }

    @Test
    fun continuationCannotAttemptAToolEvenIfTheServerReturnsOne() = runBlocking {
        var executed = false
        val tool = echoTool().copy(execute = { executed = true; emptyList() })
        val provider = ScriptedProvider(ArrayDeque(listOf(
            textStepScript(draft, usage = usage, finishReason = "length"),
            toolStepScript("unsafe", tool.name),
        )))
        val chunks = generate(provider, true, tools = listOf(tool))
        assertEquals(2, provider.streamMessages.size)
        assertFalse(executed)
        assertTrue(chunks.reply().getTools().isEmpty())
        assertEquals(draft, chunks.reply().toRawText())
    }

    @Test
    fun nonStreamingMaintainsOriginalWhitespaceAndRejectsAnotherCopyOfTheAnchor() = runBlocking {
        fun result(text: String, reason: String) = TextGenerationResult(
            id = "text", model = model.modelId,
            message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text))),
            finishReason = reason, usage = usage, hasCompleteUsage = true,
        )
        for (suffix in listOf("  续篇\n", draft + "多余的段落")) {
            val provider = ScriptedProvider(ArrayDeque(), ArrayDeque(listOf(
                result(draft, "incomplete:max_output_tokens"), result(draft + suffix, "stop"),
            )))
            val chunks = generate(provider, true, stream = false)
            assertEquals(2, provider.generateCalls)
            assertEquals(if (suffix.startsWith(draft)) draft else draft + suffix, chunks.reply().toRawText())
        }
    }

    @Test
    fun partialToolArgumentsOnAnOutputLimitAreKeptAsADraft() = runBlocking {
        var executed = false
        val tool = echoTool().copy(execute = { executed = true; emptyList() })
        val fragment = "{\"content\":\"part"
        val interrupted = TextGenerationResult(
            id = "tool", model = model.modelId, finishReason = "length", usage = usage,
            message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                UIMessagePart.Tool(toolCallId = "draft", toolName = tool.name, input = fragment),
            )),
        )
        val provider = ScriptedProvider(ArrayDeque(), ArrayDeque(listOf(interrupted)))
        val result = generate(provider, true, stream = false, tools = listOf(tool))
        assertFalse(executed)
        assertEquals(1, provider.generateCalls)
        val call = result.reply().getTools().single()
        assertEquals(fragment, call.input)
        assertTrue(call.output.isNotEmpty())
        assertFalse(call.canResumeExecution)
    }

    @Test
    fun aSecondOutputLimitRequiresANewBoundaryEachTime() = runBlocking {
        val continued = draft + "正文"
        val provider = ScriptedProvider(ArrayDeque(listOf(
            textStepScript(draft, usage = usage, finishReason = "length"),
            textStepScript(continued, usage = usage, finishReason = "length"),
            textStepScript(continued + "  完。"),
        )))
        val result = generate(provider, true)
        assertEquals(3, provider.streamAttempts.size)
        assertEquals(continued + "  完。", result.reply().toRawText())
        assertFalse(provider.streamMessages.first().any { "Unicode code points" in it.toRawText() })
    }

    @Test
    fun cancellationDuringContinuationLeavesOnlyThePreviouslyVerifiedDraft() = runBlocking {
        val provider = ScriptedProvider(ArrayDeque(listOf(
            textStepScript(draft, usage = usage, finishReason = "length"),
            textStepScript(draft + "临时").copy(errorAfter = kotlinx.coroutines.CancellationException("stop")),
        )))
        val chunks = mutableListOf<GenerationChunk>()
        val failure = runCatching {
            testGenerationLoop(provider, FakeContext(temp.newFolder())).generateText(
                settings = testSettings(model), model = model, messages = listOf(UIMessage.user("write")),
                assistant = testAssistant().copy(maxTokens = 64, collaboration = CollaborationConfig(autoContinue = true)),
            ).toList(chunks)
        }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertEquals(2, provider.streamAttempts.size)
        assertEquals(draft, chunks.reply().toRawText())
    }
}

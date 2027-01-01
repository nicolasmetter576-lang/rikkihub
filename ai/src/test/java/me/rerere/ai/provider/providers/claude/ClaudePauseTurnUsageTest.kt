package me.rerere.ai.provider.providers.claude

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import org.junit.Assert.*
import org.junit.Test

class ClaudePauseTurnUsageTest {
    private val model = Model(modelId = "claude-test")
    private val input = listOf(UIMessage.user("test"))

    @Test fun `stream folds each pass once and completeness can recover from current pass preview`() = runBlocking {
        val passes = listOf(
            flowOf(
                StreamChunk.Usage(UsageUpdate(10, 1)),
                StreamChunk.Usage(UsageUpdate(completionTokens = 2)),
                StreamChunk.Usage(UsageUpdate(completionTokens = 2)),
                StreamChunk.Finish("pause_turn"),
            ),
            flowOf(
                StreamChunk.Usage(UsageUpdate(promptTokens = 5)),
                StreamChunk.Usage(UsageUpdate(completionTokens = 3)),
                StreamChunk.Finish("end_turn"),
            ),
        )
        var pass = 0
        val chunks = streamClaudeWithPauseTurn(input, model) { passes[pass++] }.toList()
        val handler = StreamChunkHandler()
        var messages = input
        val completeness = mutableListOf<Boolean>()
        chunks.forEach {
            messages = handler.handle(messages, it)
            if (it is StreamChunk.Usage) {
                assertNull("Claude total must remain derived", it.update.totalTokens)
                completeness += handler.hasCompleteUsage
            }
        }
        assertTrue(completeness.contains(false))
        assertTrue(handler.hasCompleteUsage)
        assertEquals(TokenUsage(15, 5, 0, 20), handler.usage)
        assertEquals(handler.usage, messages.last().usage)
        assertEquals(listOf("end_turn"), chunks.filterIsInstance<StreamChunk.Finish>().map { it.finishReason })
    }

    @Test fun `missing first or last stream pass cannot inherit previous completeness`() = runBlocking {
        for (missing in 0..1) {
            var pass = 0
            val chunks = streamClaudeWithPauseTurn(input, model) {
                val index = pass++
                val finish = StreamChunk.Finish(if (index == 0) "pause_turn" else "end_turn")
                if (index == missing) flowOf(finish)
                else flowOf(StreamChunk.Usage(UsageUpdate(5, 3)), finish)
            }.toList()
            val handler = StreamChunkHandler()
            chunks.fold(input) { messages, chunk -> handler.handle(messages, chunk) }
            assertEquals(TokenUsage(5, 3, 0, 8), handler.usage)
            assertFalse(handler.hasCompleteUsage)
        }
    }

    @Test fun `entirely missing stream usage remains null instead of fake all-zero`() = runBlocking {
        var pass = 0
        val handler = StreamChunkHandler()
        streamClaudeWithPauseTurn(input, model) {
            flowOf(StreamChunk.Finish(if (pass++ == 0) "pause_turn" else "end_turn"))
        }.toList().fold(input) { messages, chunk -> handler.handle(messages, chunk) }
        assertNull(handler.usage)
        assertFalse(handler.hasCompleteUsage)
    }

    @Test fun `non-stream sum carries missing and partial pass completeness`() = runBlocking {
        for (firstComplete in listOf(true, false, null)) {
            for (missing in listOf(false, true)) {
                var pass = 0
                val result = generateClaudeWithPauseTurn(input, model) {
                    if (pass++ == 0) result(
                        usage = if (missing) null else TokenUsage(10, 2, 0, 12),
                        complete = if (missing) false else firstComplete,
                        finish = "pause_turn",
                    ) else result(TokenUsage(5, 3, 0, 8), true, "end_turn")
                }
                assertEquals(if (missing) TokenUsage(5, 3, 0, 8) else TokenUsage(15, 5, 0, 20), result.usage)
                assertEquals(!missing && firstComplete == true, result.hasCompleteUsage)
                assertEquals(result.usage, result.message.usage)
            }
        }
    }

    @Test fun `stream pause_turn snapshots ingested deltas for next pass and rebases server tools`() = runBlocking {
        val capturedRequests = mutableListOf<List<UIMessage>>()
        val passes = listOf(
            flowOf(
                StreamChunk.TextStart("t0"),
                StreamChunk.TextDelta("t0", "part1-"),
                StreamChunk.TextDelta("t0", "part2-"),
                StreamChunk.TextDelta("t0", "part3"),
                StreamChunk.TextEnd("t0"),
                StreamChunk.ServerToolStart(
                    id = "srv_1",
                    toolName = "web_search",
                    input = buildJsonObject { put("query", "kotlin") },
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                        callIndex = 0,
                    ).toMetadata(),
                ),
                StreamChunk.Usage(UsageUpdate(promptTokens = 10, completionTokens = 4)),
                StreamChunk.Finish("pause_turn", "msg_1", model.modelId),
            ),
            flowOf(
                StreamChunk.ServerToolEnd(
                    id = "srv_1",
                    status = ServerToolStatus.COMPLETED,
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                        resultIndex = 0,
                    ).toMetadata(),
                ),
                StreamChunk.TextStart("t1"),
                StreamChunk.TextDelta("t1", "tail1-"),
                StreamChunk.TextDelta("t1", "tail2"),
                StreamChunk.TextEnd("t1"),
                StreamChunk.Usage(UsageUpdate(promptTokens = 6, completionTokens = 3)),
                StreamChunk.Finish("end_turn", "msg_2", model.modelId),
            ),
        )
        val chunks = streamClaudeWithPauseTurn(input, model) { req ->
            capturedRequests += req
            passes[capturedRequests.lastIndex]
        }.toList()

        assertEquals(2, capturedRequests.size)
        val pass1Assistant = capturedRequests[1].last()
        assertEquals(MessageRole.ASSISTANT, pass1Assistant.role)
        assertEquals("part1-part2-part3", pass1Assistant.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        assertEquals(ServerToolStatus.IN_PROGRESS, pass1Assistant.parts.filterIsInstance<UIMessagePart.ServerTool>().single().status)

        val consumer = StreamChunkHandler(model)
        chunks.forEach { consumer.ingest(input, it) }
        val finalAssistant = consumer.snapshot().last()
        assertEquals(listOf("part1-part2-part3", "tail1-tail2"), finalAssistant.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        val toolMeta = finalAssistant.parts.filterIsInstance<UIMessagePart.ServerTool>().single().metadataAs<ServerToolMetadata>()
        assertEquals(0, toolMeta?.callIndex)
        assertEquals(1, toolMeta?.resultIndex)
        assertEquals(TokenUsage(16, 7, 0, 23), consumer.usage)
        assertTrue(consumer.hasCompleteUsage)
    }

    @Test fun `single pass stream emits all deltas and tracks live usage via ingest without continuation`() = runBlocking {
        var calls = 0
        val chunks = streamClaudeWithPauseTurn(input, model) {
            calls++
            flowOf(
                StreamChunk.TextStart("t0"),
                StreamChunk.TextDelta("t0", "a"),
                StreamChunk.Usage(UsageUpdate(promptTokens = 8, completionTokens = 1)),
                StreamChunk.TextDelta("t0", "b"),
                StreamChunk.TextDelta("t0", "c"),
                StreamChunk.Usage(UsageUpdate(completionTokens = 4)),
                StreamChunk.TextEnd("t0"),
                StreamChunk.Finish("end_turn", "msg_single", model.modelId),
            )
        }.toList()

        assertEquals(1, calls)
        assertEquals("abc", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        val handler = StreamChunkHandler(model)
        chunks.forEach { handler.ingest(input, it) }
        assertEquals(TokenUsage(8, 4, 0, 12), handler.usage)
        assertTrue(handler.hasCompleteUsage)
    }

    private fun result(usage: TokenUsage?, complete: Boolean?, finish: String) = TextGenerationResult(
        id = "r", model = model.modelId,
        message = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()),
        usage = usage, hasCompleteUsage = complete, finishReason = finish,
    )
}

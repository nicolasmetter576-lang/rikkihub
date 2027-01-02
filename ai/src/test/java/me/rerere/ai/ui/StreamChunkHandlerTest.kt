package me.rerere.ai.ui

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.stream.ToolStreamProtocolException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamChunkHandlerTest {
    private val model = Model(modelId = "test-model")

    @Test
    fun `text lifecycle should create and update assistant message`() {
        var messages = listOf(UIMessage.user("hello"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.TextStart("text-1"))
        messages = handler.handle(messages, StreamChunk.TextDelta("text-1", "hel"))
        messages = handler.handle(messages, StreamChunk.TextDelta("text-1", "lo"))
        messages = handler.handle(messages, StreamChunk.TextEnd("text-1"))
        messages = handler.handle(messages, StreamChunk.Finish(finishReason = "stop"))

        assertEquals(2, messages.size)
        assertEquals(MessageRole.ASSISTANT, messages.last().role)
        assertEquals("hello", messages.last().toText())
        assertEquals(model.id, messages.last().modelId)
        assertNotNull(messages.last().finishedAt)
    }

    @Test
    fun `reset discards failed attempt output while preserving earlier step parts`() {
        val priorTool = UIMessagePart.Tool(
            toolCallId = "call-0",
            toolName = "read_file",
            input = "{}",
            output = listOf(UIMessagePart.Text("ok")),
        )
        val priorAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(priorTool),
            annotations = listOf(UIMessageAnnotation.UrlCitation(title = "prior", url = "https://example.com")),
        )
        var messages = listOf(UIMessage.user("go"), priorAssistant)
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.ReasoningStart("r1"))
        messages = handler.handle(messages, StreamChunk.ReasoningDelta("r1", "discarded thought"))
        messages = handler.handle(messages, StreamChunk.TextStart("t1"))
        messages = handler.handle(messages, StreamChunk.TextDelta("t1", "HALF_DROP_1"))
        messages = handler.handle(messages, StreamChunk.Annotations(listOf(UIMessageAnnotation.UrlCitation(title = "drop", url = "https://drop.test"))))
        messages = handler.handle(messages, StreamChunk.Reset)

        assertEquals(listOf(priorTool), messages.last().parts)
        assertEquals(1, messages.last().annotations.size)

        messages = handler.handle(messages, StreamChunk.TextStart("t2"))
        messages = handler.handle(messages, StreamChunk.TextDelta("t2", "FINAL_OK"))
        messages = handler.handle(messages, StreamChunk.TextEnd("t2"))
        messages = handler.handle(messages, StreamChunk.Finish(finishReason = "end_turn"))

        assertEquals(2, messages.last().parts.size)
        assertEquals(priorTool, messages.last().parts[0])
        assertEquals("FINAL_OK", (messages.last().parts[1] as UIMessagePart.Text).text)
    }

    @Test
    fun `reasoning tool and usage events should preserve semantic order`() {
        var messages = listOf(UIMessage.user("use a tool"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.ReasoningStart("reasoning-1"))
        messages = handler.handle(messages, StreamChunk.ReasoningDelta("reasoning-1", "think"))
        messages = handler.handle(messages, StreamChunk.ReasoningEnd("reasoning-1"))
        messages = handler.handle(messages, StreamChunk.ToolCallStart("call-1"))
        messages = handler.handle(messages,
            StreamChunk.ToolCallDelta(
                id = "call-1",
                toolNameDelta = "search",
                inputDelta = "{\"q\":\"test\"}",
            ),
        )
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call-1"))
        messages = handler.handle(messages,
            StreamChunk.Usage(UsageUpdate(promptTokens = 10, completionTokens = 5)),
        )

        val assistant = messages.last()
        val reasoning = assistant.parts[0] as UIMessagePart.Reasoning
        val tool = assistant.parts[1] as UIMessagePart.Tool
        assertEquals("think", reasoning.reasoning)
        assertNotNull(reasoning.finishedAt)
        assertEquals("search", tool.toolName)
        assertEquals("{\"q\":\"test\"}", tool.input)
        assertEquals(15, assistant.usage?.totalTokens)
    }

    @Test
    fun `attempt usage never inherits previous step and empty reports remain absent`() {
        val previous = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), usage = TokenUsage(100, 30, 20, 180))
        val handler = StreamChunkHandler(model)
        var messages = handler.handle(listOf(previous), StreamChunk.TextStart("next"))
        assertNull(handler.usage)
        assertFalse(handler.hasCompleteUsage)
        messages = handler.handle(messages, StreamChunk.Usage(UsageUpdate()))
        assertNull(messages.last().usage)
        messages = handler.handle(messages, StreamChunk.Usage(UsageUpdate(totalTokens = 0)))
        assertEquals(TokenUsage(), messages.last().usage)
        assertFalse(handler.hasCompleteUsage)
        messages = handler.handle(messages, StreamChunk.Usage(UsageUpdate(0, 0)))
        assertEquals(TokenUsage(), handler.usage)
        assertEquals(handler.usage, messages.last().usage)
        assertTrue(handler.hasCompleteUsage)
    }

    @Test
    fun `interleaved text chunks should be merged by id`() {
        var messages = listOf(UIMessage.user("hello"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.TextStart("text-1"))
        messages = handler.handle(messages, StreamChunk.TextDelta("text-1", "A"))
        messages = handler.handle(messages, StreamChunk.TextStart("text-2"))
        messages = handler.handle(messages, StreamChunk.TextDelta("text-2", "B"))
        messages = handler.handle(messages, StreamChunk.TextDelta("text-1", "C"))
        messages = handler.handle(messages, StreamChunk.TextEnd("text-2"))
        messages = handler.handle(messages, StreamChunk.TextEnd("text-1"))

        val textParts = messages.last().parts.filterIsInstance<UIMessagePart.Text>()
        assertEquals(listOf("AC", "B"), textParts.map { it.text })
    }

    @Test
    fun `image snapshots should replace previous image data`() {
        var messages = listOf(UIMessage.user("draw an image"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.ImageStart("image-1"))
        messages = handler.handle(messages, StreamChunk.ImageSnapshot("image-1", "partial-1"))
        messages = handler.handle(messages, StreamChunk.ImageSnapshot("image-1", "partial-2"))
        messages = handler.handle(messages, StreamChunk.ImageSnapshot("image-1", "final"))
        messages = handler.handle(messages, StreamChunk.ImageEnd("image-1"))

        val image = messages.last().parts.single() as UIMessagePart.Image
        assertEquals("data:image/png;base64,final", image.url)
    }

    @Test
    fun `non streaming result should keep image data url intact`() {
        val messages = listOf(UIMessage.user("draw an image"))
        val result = TextGenerationResult(
            id = "resp-1",
            model = model.modelId,
            message = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Image("data:image/png;base64,first"),
                    UIMessagePart.Image("data:image/jpeg;base64,second"),
                ),
            ),
        )

        val images = messages.handleTextGenerationResult(result, model)
            .last().parts.filterIsInstance<UIMessagePart.Image>()

        assertEquals(
            listOf("data:image/png;base64,first", "data:image/jpeg;base64,second"),
            images.map { it.url },
        )
    }

    @Test
    fun `non streaming result appended to assistant turn should not merge images`() {
        val messages = listOf(
            UIMessage.user("draw an image"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("sure"))),
        )
        val result = TextGenerationResult(
            id = "resp-1",
            model = model.modelId,
            message = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Image("data:image/png;base64,first"),
                    UIMessagePart.Image("data:image/png;base64,second"),
                ),
            ),
        )

        val images = messages.handleTextGenerationResult(result, model)
            .last().parts.filterIsInstance<UIMessagePart.Image>()

        assertEquals(
            listOf("data:image/png;base64,first", "data:image/png;base64,second"),
            images.map { it.url },
        )
    }

    @Test
    fun `tool call start reusing id of executed part appends new part`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)

        // 第一轮：call_1 完成并已被执行（带 output）
        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "echo_tool"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "{\"a\":1}"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))
        val executedParts = messages.last().parts.map { part ->
            if (part is UIMessagePart.Tool) {
                part.copy(output = listOf(UIMessagePart.Text("done-1")))
            } else part
        }
        messages = messages.dropLast(1) + messages.last().copy(parts = executedParts)
        messages = handler.handle(messages, StreamChunk.Finish(finishReason = "tool_calls"))

        // 跨 response 复用同一 toolCallId：绝不能把新 delta 拼进已执行 part
        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "echo_tool"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "{\"a\":2}"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))

        val tools = messages.last().parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(2, tools.size)
        assertEquals("echo_tool", tools[0].toolName)
        assertEquals("{\"a\":1}", tools[0].input)
        assertEquals(listOf(UIMessagePart.Text("done-1")), tools[0].output)
        assertEquals("{\"a\":2}", tools[1].input)
        assertTrue(tools[1].output.isEmpty())
    }

    @Test
    fun `tool call delta for id of executed part is dropped not merged`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        val executed = UIMessagePart.Tool(
            toolCallId = "call_1",
            toolName = "echo_tool",
            input = "{\"a\":1}",
            output = listOf(UIMessagePart.Text("done-1")),
        )
        messages = messages.dropLast(1) + UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(executed),
        )

        // 裸 Delta 命中已执行 part：delta 无法构成完整调用，丢弃但绝不污染旧 call
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "x", "{\"a\":2}"))

        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("echo_tool", tool.toolName)
        assertEquals("{\"a\":1}", tool.input)
        assertEquals(listOf(UIMessagePart.Text("done-1")), tool.output)
    }

    @Test
    fun `tool call start reusing id of unfinished part reuses it`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "sea"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "rch", "{\"a\":"))
        // 未结束就再来一次 Start（同一 call 的重复开始）：复用 part。
        // Start 自身不携带 input，已累积的输入不能丢——input 逐字完整
        // 由所有 delta 拼接而成；名字采用 Start 的更长快照。
        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "search"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "_web", "\"b\":2}"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))

        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("search_web", tool.toolName)
        assertEquals("{\"a\":\"b\":2}", tool.input)
    }

    @Test
    fun `repeated start restating shorter name keeps accumulated input and name`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "search_web"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "{\"q\":"))
        // Start 重发旧名的前缀：是同一 call 的重述，名字不退化、input 不重置
        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "search"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "\"x\"}"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))

        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("search_web", tool.toolName)
        assertEquals("{\"q\":\"x\"}", tool.input)
    }

    @Test
    fun `start after end on same unfinished call keeps accumulated input`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)

        // 真实解码器形态：tool 流中被插入一段文本，closeTools 发出 ToolCallEnd，
        // 下一 chunk 同一 toolCallId 重新 open → Start(同 id) + 续 input delta。
        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "echo"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "{\"a\":"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))
        messages = handler.handle(messages, StreamChunk.TextStart("text-1"))
        messages = handler.handle(messages, StreamChunk.TextDelta("text-1", "thinking"))
        messages = handler.handle(messages, StreamChunk.TextEnd("text-1"))
        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "1}"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))

        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("echo", tool.toolName)
        // End 只清易变缓冲，未执行 part 的已确认 input 逐字保留并继续拼接
        assertEquals("{\"a\":1}", tool.input)
    }

    @Test
    fun `blank name repeated start on same id does not duplicate part or name`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "search"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "{"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))
        // 名字重发解析为空 delta 后，重开 Start 带空名：不拼重、不另起 part
        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", ""))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "}"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))

        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("search", tool.toolName)
        assertEquals("{}", tool.input)
    }

    @Test
    fun `tool call start with incompatible name on unfinished same id appends new part`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "read_file"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "{\"p\":1}"))
        // 同 id 但名字互不兼容（非前缀关系）：复用 id 的全新调用，另起 part
        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "write_file"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "{\"p\":2}"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))

        val tools = messages.last().parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(2, tools.size)
        assertEquals("read_file", tools[0].toolName)
        assertEquals("{\"p\":1}", tools[0].input)
        assertEquals("write_file", tools[1].toolName)
        assertEquals("{\"p\":2}", tools[1].input)
    }

    @Test
    fun `reopened call seeds name buffer from accepted snapshot name`() {
        // A1 回归：End 清空名称缓冲后，同 id 重开 Start 携带更长的累计快照，
        // 下一条 Delta 必须建立在刚接受的 nextName 上——旧实现补种
        // existing.toolName（旧名），Delta 之后名称回退到 "work"。
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.ToolCallStart("call_1", "work"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart("call_1", "workspace_write_file"))
        messages = handler.handle(messages, StreamChunk.ToolCallDelta("call_1", "", "{}"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("call_1"))

        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("workspace_write_file", tool.toolName)
        assertEquals("{}", tool.input)
    }

    @Test
    fun `tool call id assignment rewrites unfinished part in place`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)

        // 双 ID 路径：streamKey 路由 + synthetic 显示 id，真实 id 迟到就地补绑
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "search", toolCallId = "synthetic-1"))
        messages = handler.handle(messages,
            StreamChunk.ToolCallDelta(id = "chat-tool-1", toolNameDelta = "_web", inputDelta = "{\"q\":"))
        messages = handler.handle(messages,
            StreamChunk.ToolCallIdAssigned(id = "chat-tool-1", toolCallId = "real-1"))
        messages = handler.handle(messages,
            StreamChunk.ToolCallDelta(id = "chat-tool-1", inputDelta = "1}"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("chat-tool-1"))

        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("real-1", tool.toolCallId)
        assertEquals("search_web", tool.toolName)
        assertEquals("{\"q\":1}", tool.input)
    }

    @Test
    fun `tool call id assignment on unknown key fails closed`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "c1"))
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.handle(messages,
                StreamChunk.ToolCallIdAssigned(id = "chat-tool-9", toolCallId = "x"))
        }
    }

    @Test
    fun `tool call id assignment after end fails closed`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "synthetic-1"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("chat-tool-1"))
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.handle(messages,
                StreamChunk.ToolCallIdAssigned(id = "chat-tool-1", toolCallId = "real-1"))
        }
    }

    @Test
    fun `tool call id assignment on executed part fails closed`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "synthetic-1"))
        val executedParts = messages.last().parts.map { part ->
            if (part is UIMessagePart.Tool) {
                part.copy(output = listOf(UIMessagePart.Text("done")))
            } else part
        }
        messages = messages.dropLast(1) + messages.last().copy(parts = executedParts)
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.handle(messages,
                StreamChunk.ToolCallIdAssigned(id = "chat-tool-1", toolCallId = "real-1"))
        }
    }

    @Test
    fun `tool call id assignment with blank external id fails closed`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "synthetic-1"))
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.handle(messages,
                StreamChunk.ToolCallIdAssigned(id = "chat-tool-1", toolCallId = "  "))
        }
    }

    @Test
    fun `strict start restating different external id fails closed`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "c1"))
        // 同 streamKey 重述 Start 但外部 id 不同：身份冲突，不默默新开 part
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.handle(messages,
                StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "c2"))
        }
        // 原 part 未被污染
        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("c1", tool.toolCallId)
    }

    @Test
    fun `strict start with incompatible name fails closed`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "read_file", toolCallId = "c1"))
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.handle(messages,
                StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "write_file", toolCallId = "c1"))
        }
    }

    @Test
    fun `strict start after end on same stream key fails closed`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "c1"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("chat-tool-1"))
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.handle(messages,
                StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "c1"))
        }
    }

    @Test
    fun `strict start on stream key of executed part fails closed`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "c1"))
        val executedParts = messages.last().parts.map { part ->
            if (part is UIMessagePart.Tool) {
                part.copy(output = listOf(UIMessagePart.Text("done")))
            } else part
        }
        messages = messages.dropLast(1) + messages.last().copy(parts = executedParts)
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.handle(messages,
                StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "c1"))
        }
    }

    @Test
    fun `strict start with blank external id fails closed`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.handle(messages,
                StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = ""))
        }
    }

    @Test
    fun `strict delta after end fails closed`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "echo", toolCallId = "c1"))
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("chat-tool-1"))
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.handle(messages,
                StreamChunk.ToolCallDelta(id = "chat-tool-1", inputDelta = "{}"))
        }
        // 已结束 part 原样保留
        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("echo", tool.toolName)
    }

    @Test
    fun `strict path does not rescan external id history`() {
        var messages = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)
        // 先有一个 legacy part 的 toolCallId 恰好等于后来的 streamKey
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-9", toolName = "echo")) // legacy part
        messages = handler.handle(messages, StreamChunk.ToolCallEnd("chat-tool-9"))
        // strict part 占用另一个 streamKey；其 Delta 绝不误路由到 legacy part
        messages = handler.handle(messages,
            StreamChunk.ToolCallStart(id = "chat-tool-1", toolName = "write_file", toolCallId = "real-1"))
        messages = handler.handle(messages,
            StreamChunk.ToolCallDelta(id = "chat-tool-1", inputDelta = "{}"))
        val tools = messages.last().parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(2, tools.size)
        assertEquals("echo", tools[0].toolName)
        assertEquals("write_file", tools[1].toolName)
        assertEquals("{}", tools[1].input)
    }

    @Test
    fun `server tool lifecycle should merge streamed input result and metadata`() {
        var messages = listOf(UIMessage.user("search"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(messages, StreamChunk.ServerToolStart(
            id = "srv-1",
            toolName = "web_search",
            metadata = buildJsonObject { put("call", "raw") },
        ))
        messages = handler.handle(messages, StreamChunk.ServerToolInputDelta("srv-1", "{\"query\":"))
        messages = handler.handle(messages, StreamChunk.ServerToolInputDelta("srv-1", "\"Kotlin\"}"))
        messages = handler.handle(messages, StreamChunk.ServerToolInputEnd("srv-1"))
        messages = handler.handle(messages, StreamChunk.ServerToolEnd(
            id = "srv-1",
            output = buildJsonObject { put("result", "docs") },
            status = ServerToolStatus.COMPLETED,
            metadata = buildJsonObject { put("result", "raw") },
        ))

        val tool = messages.last().parts.single() as UIMessagePart.ServerTool
        assertEquals("web_search", tool.toolName)
        assertEquals("Kotlin", tool.input?.jsonObject?.get("query")?.jsonPrimitive?.content)
        assertEquals("docs", tool.output?.jsonObject?.get("result")?.jsonPrimitive?.content)
        assertEquals(ServerToolStatus.COMPLETED, tool.status)
        assertEquals("raw", tool.metadata?.get("call")?.jsonPrimitive?.content)
        assertEquals("raw", tool.metadata?.get("result")?.jsonPrimitive?.content)
    }

    @Test
    fun `non streaming next step keeps its text separate from the previous step`() {
        val messages = listOf(
            UIMessage.user("search then answer"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(toolCallId = "call-1", toolName = "search", input = "{}",
                        output = listOf(UIMessagePart.Text("result"))),
                    UIMessagePart.Text("before"),
                ),
            ),
        )
        val result = TextGenerationResult(
            id = "resp-2",
            model = model.modelId,
            message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("after"))),
        )

        val nextStep = messages.handleTextGenerationResult(result, model, newStep = true)
        assertEquals(
            listOf("before", "after"),
            nextStep.last().parts.filterIsInstance<UIMessagePart.Text>().map { it.text },
        )

        // Provider-internal continuation of the same reply (Claude pause_turn) still joins the text.
        val continuation = messages.handleTextGenerationResult(result, model)
        assertEquals(
            listOf("beforeafter"),
            continuation.last().parts.filterIsInstance<UIMessagePart.Text>().map { it.text },
        )
    }

    @Test
    fun `batched ingest and single snapshot matches step by step handle across all chunk kinds`() {
        val initial = listOf(UIMessage.user("batched"))
        val sequence = listOf(
            StreamChunk.ReasoningStart("r1"),
            StreamChunk.ReasoningDelta("r1", "step "),
            StreamChunk.ReasoningDelta("r1", "one", metadata = buildJsonObject { put("sig", "s1") }),
            StreamChunk.ReasoningEnd("r1"),
            StreamChunk.TextStart("t1"),
            StreamChunk.TextDelta("t1", "Hello "),
            StreamChunk.TextDelta("t1", "world!"),
            StreamChunk.ToolCallStart(id = "s-tool", toolName = "sea", toolCallId = "tmp-1"),
            StreamChunk.ToolCallDelta(id = "s-tool", toolNameDelta = "rch", inputDelta = "{\"q\":"),
            StreamChunk.ToolCallIdAssigned(id = "s-tool", toolCallId = "real-call-1"),
            StreamChunk.ToolCallDelta(id = "s-tool", inputDelta = "\"kotlin\"}"),
            StreamChunk.ToolCallOutput(toolCallId = "real-call-1", output = "found"),
            StreamChunk.ToolCallEnd("s-tool"),
            StreamChunk.ImageDelta("img-1", "data:image/jpeg;base64,partA"),
            StreamChunk.ImageSnapshot("img-1", "fullJpeg"),
            StreamChunk.ImageEnd("img-1"),
            StreamChunk.Annotations(listOf(UIMessageAnnotation.UrlCitation("Doc", "https://example.com"))),
            StreamChunk.Usage(UsageUpdate(promptTokens = 12, completionTokens = 8)),
            StreamChunk.TextEnd("t1"),
            StreamChunk.Finish("stop"),
        )

        val stepHandler = StreamChunkHandler(model)
        var stepped = initial
        sequence.forEach { chunk ->
            stepped = stepHandler.handle(stepped, chunk)
        }

        val batchHandler = StreamChunkHandler(model)
        sequence.forEach { chunk ->
            batchHandler.ingest(initial, chunk)
        }
        val batched = batchHandler.snapshot()

        val expected = stepped.last()
        val actual = batched.last()
        assertEquals(expected.parts.size, actual.parts.size)
        assertEquals("step one", (actual.parts[0] as UIMessagePart.Reasoning).reasoning)
        assertEquals("s1", (actual.parts[0] as UIMessagePart.Reasoning).metadata?.get("sig")?.jsonPrimitive?.content)
        assertNotNull((actual.parts[0] as UIMessagePart.Reasoning).finishedAt)
        assertEquals("Hello world!", (actual.parts[1] as UIMessagePart.Text).text)
        val tool = actual.parts[2] as UIMessagePart.Tool
        assertEquals("real-call-1", tool.toolCallId)
        assertEquals("search", tool.toolName)
        assertEquals("{\"q\":\"kotlin\"}", tool.input)
        assertEquals(listOf(UIMessagePart.Text("found")), tool.output)
        val image = actual.parts[3] as UIMessagePart.Image
        assertEquals("data:image/jpeg;base64,fullJpeg", image.url)
        assertEquals(expected.annotations, actual.annotations)
        assertEquals(expected.usage, actual.usage)
        assertNotNull(actual.finishedAt)
    }

    @Test
    fun `snapshot defensively copies parts and annotations and resyncs on external mutation`() {
        val base = listOf(UIMessage.user("go"))
        val handler = StreamChunkHandler(model)

        handler.ingest(base, StreamChunk.TextStart("t1"))
        handler.ingest(base, StreamChunk.TextDelta("t1", "alpha"))
        handler.ingest(base, StreamChunk.Annotations(listOf(UIMessageAnnotation.UrlCitation("A", "https://a.example"))))
        val snap1 = handler.snapshot()

        handler.ingest(snap1, StreamChunk.TextDelta("t1", "-beta"))
        handler.ingest(snap1, StreamChunk.Annotations(listOf(UIMessageAnnotation.UrlCitation("B", "https://b.example"))))
        handler.ingest(snap1, StreamChunk.ToolCallStart(id = "k1", toolName = "echo", toolCallId = "c1"))
        handler.ingest(snap1, StreamChunk.ToolCallDelta(id = "k1", inputDelta = "{}"))
        val snap2 = handler.snapshot()

        assertEquals("alpha", (snap1.last().parts.first() as UIMessagePart.Text).text)
        assertEquals(1, snap1.last().annotations.size)
        assertEquals("alpha-beta", (snap2.last().parts.first() as UIMessagePart.Text).text)
        assertEquals(2, snap2.last().annotations.size)

        // Dual-ID conflict fails synchronously inside ingest before snapshot.
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.ingest(snap2, StreamChunk.ToolCallStart(id = "k1", toolName = "echo", toolCallId = "c2"))
        }

        // External caller mutates tool output -> next ingest resyncs from mutated list.
        val externallyExecuted = snap2.dropLast(1) + snap2.last().copy(
            parts = snap2.last().parts.map { part ->
                if (part is UIMessagePart.Tool) part.copy(output = listOf(UIMessagePart.Text("ok"))) else part
            }
        )
        assertThrows(ToolStreamProtocolException::class.java) {
            handler.ingest(externallyExecuted, StreamChunk.ToolCallIdAssigned(id = "k1", toolCallId = "c-late"))
        }
    }

    @Test
    fun `finishReasoning preserves message identity when no open reasoning part exists`() {
        val settled = UIMessage.assistant("plain text")
        assertSame(settled, settled.finishReasoning())

        val alreadyClosed = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(
                    reasoning = "done",
                    finishedAt = kotlin.time.Instant.fromEpochMilliseconds(1_000L),
                ),
                UIMessagePart.Text("answer"),
            ),
        )
        assertSame(alreadyClosed, alreadyClosed.finishReasoning())

        val open = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning(reasoning = "thinking", finishedAt = null)),
        )
        val closed = open.finishReasoning()
        assertNotNull((closed.parts.single() as UIMessagePart.Reasoning).finishedAt)
    }

    @Test
    fun `final image snapshot with null metadata clears temporary image_stage while keeping unrelated metadata`() {
        var messages = listOf(UIMessage.user("draw"))
        val handler = StreamChunkHandler(model)

        messages = handler.handle(
            messages,
            StreamChunk.ImageStart(
                id = "im-1",
                metadata = buildJsonObject {
                    put("image_stage", "pending")
                    put("custom_tag", "keep-me")
                },
            ),
        )
        messages = handler.handle(
            messages,
            StreamChunk.ImageSnapshot(
                id = "im-1",
                data = "cHJldmlldw==",
                metadata = buildJsonObject {
                    put("image_stage", "preview")
                    put("custom_tag", "keep-me")
                },
            ),
        )
        messages = handler.handle(
            messages,
            StreamChunk.ImageSnapshot(
                id = "im-1",
                data = "UklGRg==",
                metadata = null,
                mimeType = "image/webp",
            ),
        )
        messages = handler.handle(messages, StreamChunk.ImageEnd("im-1"))

        val image = messages.last().parts.single() as UIMessagePart.Image
        assertEquals("data:image/webp;base64,UklGRg==", image.url)
        assertNull(image.metadata?.get("image_stage"))
        assertEquals("keep-me", image.metadata?.get("custom_tag")?.jsonPrimitive?.content)
        assertFalse(image.isTemporaryImagePreview())
    }

    @Test
    fun `replaceImagePart and removeImagePart keep all mixed part indexes aligned`() {
        val base = listOf(UIMessage.user("mixed"))
        val handler = StreamChunkHandler(model)

        // Build [Text("t1"), ImageA("imA"), Tool1("call1"), ImageB("imB"), ServerTool("srv1"), Reasoning("r1")]
        handler.ingest(base, StreamChunk.TextStart("t1"))
        handler.ingest(base, StreamChunk.TextDelta("t1", "Hello"))
        handler.ingest(base, StreamChunk.ImageStart("imA", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)))
        handler.ingest(base, StreamChunk.ImageSnapshot("imA", "cHJldmlld0E=", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)))
        handler.ingest(base, StreamChunk.ToolCallStart(id = "s-call1", toolName = "search", toolCallId = "call1"))
        handler.ingest(base, StreamChunk.ToolCallDelta(id = "s-call1", inputDelta = "{\"q\":"))
        handler.ingest(base, StreamChunk.ImageStart("imB", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)))
        handler.ingest(base, StreamChunk.ImageSnapshot("imB", "cHJldmlld0I=", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)))
        handler.ingest(base, StreamChunk.ServerToolStart(id = "srv1", toolName = "web_search"))
        handler.ingest(base, StreamChunk.ReasoningStart("r1"))
        handler.ingest(base, StreamChunk.ReasoningDelta("r1", "step 1"))
        // Leave pending dirty slots on Text, Tool and Reasoning right before removing ImageA
        handler.ingest(base, StreamChunk.TextDelta("t1", ", "))
        handler.ingest(base, StreamChunk.ToolCallDelta(id = "s-call1", inputDelta = "\"kot"))
        handler.ingest(base, StreamChunk.ReasoningDelta("r1", " -> "))

        // Remove ImageA in place (simulating failed persist/validation)
        assertTrue(handler.removeImagePart("imA"))
        assertFalse(handler.removeImagePart("imA"))
        assertFalse(handler.removeImagePart("unknown-img"))

        // Continue receiving deltas on Text, Tool, ImageB, ServerTool, Reasoning
        val afterRemove = handler.snapshot()
        handler.ingest(afterRemove, StreamChunk.TextDelta("t1", "world"))
        handler.ingest(afterRemove, StreamChunk.ToolCallDelta(id = "s-call1", inputDelta = "lin\"}"))
        handler.ingest(afterRemove, StreamChunk.ToolCallEnd("s-call1"))
        handler.ingest(afterRemove, StreamChunk.ImageSnapshot("imB", "UklGRg==", metadata = null, mimeType = "image/webp"))
        handler.ingest(afterRemove, StreamChunk.ImageEnd("imB"))
        handler.ingest(afterRemove, StreamChunk.ServerToolEnd(id = "srv1", status = ServerToolStatus.COMPLETED))
        handler.ingest(afterRemove, StreamChunk.ReasoningDelta("r1", "step 2"))
        handler.ingest(afterRemove, StreamChunk.ReasoningEnd("r1"))

        // Replace ImageB AFTER ImageEnd has already been ingested, stripping any temporary stage metadata
        val persisted = UIMessagePart.Image(
            url = "file:///data/user/0/app/files/upload/final.webp",
            metadata = buildJsonObject {
                put(IMAGE_STAGE_METADATA_KEY, IMAGE_STAGE_PREVIEW)
                put("kept", "yes")
            },
        )
        assertTrue(handler.replaceImagePart("imB", persisted))

        val finalMessages = handler.snapshot()
        val parts = finalMessages.last().parts
        assertEquals(5, parts.size)

        val text = parts[0] as UIMessagePart.Text
        assertEquals("Hello, world", text.text)

        val tool = parts[1] as UIMessagePart.Tool
        assertEquals("call1", tool.toolCallId)
        assertEquals("search", tool.toolName)
        assertEquals("{\"q\":\"kotlin\"}", tool.input)

        val imageB = parts[2] as UIMessagePart.Image
        assertEquals("file:///data/user/0/app/files/upload/final.webp", imageB.url)
        assertNull(imageB.imageStage())
        assertFalse(imageB.isTemporaryImagePreview())
        assertEquals("yes", imageB.metadata?.get("kept")?.jsonPrimitive?.content)

        val serverTool = parts[3] as UIMessagePart.ServerTool
        assertEquals("srv1", serverTool.toolCallId)
        assertEquals(ServerToolStatus.COMPLETED, serverTool.status)

        val reasoning = parts[4] as UIMessagePart.Reasoning
        assertEquals("step 1 -> step 2", reasoning.reasoning)
        assertNotNull(reasoning.finishedAt)

        // Finish clears ended image mapping
        handler.ingest(finalMessages, StreamChunk.Finish(finishReason = "completed"))
        assertFalse(handler.replaceImagePart("imB", persisted))
        assertFalse(handler.removeImagePart("imB"))
    }

    @Test
    fun `withoutTemporaryImagePreviews strips only pending and preview images and preserves unmarked data images`() {
        val pending = UIMessagePart.Image(
            url = "data:image/png;base64,",
            metadata = imageStageMetadata(IMAGE_STAGE_PENDING),
        )
        val preview = UIMessagePart.Image(
            url = "data:image/png;base64,cHJldmlldw==",
            metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW),
        )
        val persistedFile = UIMessagePart.Image(url = "file:///tmp/final.png")
        val legacyUnmarkedData = UIMessagePart.Image(url = "data:image/png;base64,QQ==")

        assertTrue(pending.isTemporaryImagePreview())
        assertTrue(preview.isTemporaryImagePreview())
        assertFalse(persistedFile.isTemporaryImagePreview())
        assertFalse(legacyUnmarkedData.isTemporaryImagePreview())
        assertSame(persistedFile, persistedFile.withoutImageStageMetadata())
        assertNull(preview.withoutImageStageMetadata().metadata)

        val mixed = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("hi"), pending, persistedFile, preview, legacyUnmarkedData),
        )
        val cleaned = mixed.withoutTemporaryImagePreviews()
        assertEquals(
            listOf(UIMessagePart.Text("hi"), persistedFile, legacyUnmarkedData),
            cleaned.parts,
        )

        val cleanMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("hi"), persistedFile, legacyUnmarkedData),
        )
        assertSame(cleanMessage, cleanMessage.withoutTemporaryImagePreviews())
    }

    @Test
    fun `restartVersion switches id clears all indexes buffers and protocol keys and resets base counts`() {
        val priorTool = UIMessagePart.Tool(
            toolCallId = "prior-call",
            toolName = "list_files",
            input = "{}",
            output = listOf(UIMessagePart.Text("files")),
        )
        val baseA = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = model.id,
            parts = listOf(priorTool),
            annotations = listOf(UIMessageAnnotation.UrlCitation("Prior", "https://prior.example")),
        )
        val handler = StreamChunkHandler(model)

        val baseListA = listOf(baseA)
        handler.ingest(baseListA, StreamChunk.TextStart("t1"))
        handler.ingest(baseListA, StreamChunk.TextDelta("t1", "old-text"))
        handler.ingest(baseListA, StreamChunk.ReasoningStart("r1"))
        handler.ingest(baseListA, StreamChunk.ReasoningDelta("r1", "old-reasoning"))
        handler.ingest(baseListA, StreamChunk.ImageStart("im1"))
        handler.ingest(baseListA, StreamChunk.ImageSnapshot("im1", "UklGRg=="))
        handler.ingest(baseListA, StreamChunk.ImageEnd("im1"))
        handler.ingest(baseListA, StreamChunk.ToolCallStart(id = "strict-1", toolName = "read_file", toolCallId = "call-1"))
        handler.ingest(baseListA, StreamChunk.ToolCallDelta(id = "strict-1", inputDelta = "{\"a\":1}"))
        handler.ingest(baseListA, StreamChunk.ToolCallEnd("strict-1"))
        handler.ingest(baseListA, StreamChunk.ServerToolStart(id = "srv-1", toolName = "web_search"))
        handler.ingest(baseListA, StreamChunk.ServerToolInputDelta(id = "srv-1", inputDelta = "{\"old\":true}"))
        handler.ingest(baseListA, StreamChunk.Annotations(listOf(UIMessageAnnotation.UrlCitation("Old", "https://old.example"))))

        val baseB = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = model.id,
            parts = emptyList(),
            annotations = emptyList(),
        )
        val restarted = handler.restartVersion(baseB)
        assertEquals(1, restarted.size)
        assertEquals(baseB.id, restarted.single().id)
        assertTrue(restarted.single().parts.isEmpty())
        assertTrue(restarted.single().annotations.isEmpty())
        assertNull(restarted.single().finishedAt)

        // Ended image index from previous version must be cleared.
        assertFalse(handler.replaceImagePart("im1", UIMessagePart.Image("file:///tmp/replaced.png")))
        assertFalse(handler.removeImagePart("im1"))

        // Reusing previous strict streamKey, text/reasoning/server-tool IDs must start completely clean.
        var msgs = restarted
        msgs = handler.handle(msgs, StreamChunk.TextStart("t1"))
        msgs = handler.handle(msgs, StreamChunk.TextDelta("t1", "new-text"))
        msgs = handler.handle(msgs, StreamChunk.ReasoningStart("r1"))
        msgs = handler.handle(msgs, StreamChunk.ReasoningDelta("r1", "new-reasoning"))
        msgs = handler.handle(msgs, StreamChunk.ToolCallStart(id = "strict-1", toolName = "write_file", toolCallId = "call-2"))
        msgs = handler.handle(msgs, StreamChunk.ToolCallDelta(id = "strict-1", inputDelta = "{\"b\":2}"))
        msgs = handler.handle(msgs, StreamChunk.ToolCallEnd("strict-1"))
        msgs = handler.handle(msgs, StreamChunk.ServerToolStart(id = "srv-1", toolName = "web_search"))
        msgs = handler.handle(msgs, StreamChunk.ServerToolInputDelta(id = "srv-1", inputDelta = "{\"fresh\":true}"))
        msgs = handler.handle(msgs, StreamChunk.ServerToolInputEnd("srv-1"))

        val assistant = msgs.single()
        assertEquals(baseB.id, assistant.id)
        assertEquals("new-text", (assistant.parts[0] as UIMessagePart.Text).text)
        assertEquals("new-reasoning", (assistant.parts[1] as UIMessagePart.Reasoning).reasoning)
        val tool = assistant.parts[2] as UIMessagePart.Tool
        assertEquals("call-2", tool.toolCallId)
        assertEquals("write_file", tool.toolName)
        assertEquals("{\"b\":2}", tool.input)
        val serverTool = assistant.parts[3] as UIMessagePart.ServerTool
        assertEquals("true", serverTool.input?.jsonObject?.get("fresh")?.jsonPrimitive?.content)
        assertNull(serverTool.input?.jsonObject?.get("old"))

        // Subsequent Reset truncates back to baseB's counts (0 parts, 0 annotations), not baseA's.
        msgs = handler.handle(msgs, StreamChunk.Reset)
        assertTrue(msgs.single().parts.isEmpty())
        assertTrue(msgs.single().annotations.isEmpty())
    }

    @Test
    fun `restartVersion preserves request-level usage accumulator with explicit zero and unreported fields`() {
        val baseA = UIMessage(role = MessageRole.ASSISTANT, modelId = model.id, parts = emptyList())
        val baseB = UIMessage(role = MessageRole.ASSISTANT, modelId = model.id, parts = emptyList())

        // Case 1: promptTokens + cachedTokens arrive before restartVersion, completionTokens after.
        val handler1 = StreamChunkHandler(model)
        handler1.ingest(listOf(baseA), StreamChunk.Usage(UsageUpdate(promptTokens = 100, cachedTokens = 20)))
        handler1.ingest(listOf(baseA), StreamChunk.TextDelta("t1", "attempt-1"))
        val restarted1 = handler1.restartVersion(baseB)

        val midUsage = restarted1.single().usage
        assertEquals(TokenUsage(promptTokens = 100, completionTokens = 0, cachedTokens = 20, totalTokens = 100), midUsage)
        assertEquals(true, midUsage?.cacheReadReported)
        assertEquals(20, midUsage?.reportedCacheRead)
        assertFalse(handler1.hasCompleteUsage)

        val after1 = handler1.handle(restarted1, StreamChunk.Usage(UsageUpdate(completionTokens = 7)))
        val finalUsage1 = after1.single().usage
        assertEquals(TokenUsage(promptTokens = 100, completionTokens = 7, cachedTokens = 20, totalTokens = 107), finalUsage1)
        assertEquals(true, finalUsage1?.cacheReadReported)
        assertEquals(20, finalUsage1?.reportedCacheRead)
        assertTrue(handler1.hasCompleteUsage)

        // Case 2: unreported cachedTokens stays unreported across restartVersion, then explicit 0 sets reported.
        val handler2 = StreamChunkHandler(model)
        handler2.ingest(listOf(baseA), StreamChunk.Usage(UsageUpdate(promptTokens = 50)))
        val restarted2 = handler2.restartVersion(baseB)
        assertEquals(false, restarted2.single().usage?.cacheReadReported)
        assertNull(restarted2.single().usage?.reportedCacheRead)

        val after2 = handler2.handle(
            restarted2,
            StreamChunk.Usage(UsageUpdate(completionTokens = 12, cachedTokens = 0)),
        )
        assertEquals(TokenUsage(promptTokens = 50, completionTokens = 12, cachedTokens = 0, totalTokens = 62), after2.single().usage)
        assertEquals(true, after2.single().usage?.cacheReadReported)
        assertEquals(0, after2.single().usage?.reportedCacheRead)
        assertTrue(handler2.hasCompleteUsage)

        // Case 3: empty UsageUpdate leaves usage null across restartVersion.
        val handler3 = StreamChunkHandler(model)
        handler3.ingest(listOf(baseA), StreamChunk.Usage(UsageUpdate()))
        val restarted3 = handler3.restartVersion(baseB)
        assertNull(restarted3.single().usage)
        assertNull(handler3.usage)
    }
}

package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Some OpenAI-compatible relays send `data: null` lines or null elements inside
 * reasoning_details / annotations / tool_calls; they must be skipped instead of
 * aborting the whole reply with "JsonNull is not a JsonObject".
 */
class ChatCompletionsStreamDecoderNullTest {
    @Test
    fun `explicit null fields from compatible relays do not break decoding`() {
        val decoder = ChatCompletionsStreamDecoder()
        val lines = listOf(
            """{"id":"r1","choices":[{"index":0,"delta":{"content":null,"reasoning_content":"We"},"finish_reason":null}],"usage":null}""",
            "null",
            """{"id":"r1","choices":[{"index":0,"delta":{"content":null,"reasoning_content":" need","reasoning_details":[null]},"finish_reason":null}],"usage":null}""",
            """{"id":"r1","choices":[{"index":0,"delta":{"content":"Hi","annotations":[null,{"type":"url_citation","url_citation":null},{"type":"url_citation","url_citation":{"title":"t","url":"https://a.example"}}]},"finish_reason":null}],"usage":null}""",
        )
        val chunks = lines.flatMap { decoder.accept(SseEvent(data = it)).chunks }

        assertEquals(
            "We need",
            chunks.filterIsInstance<StreamChunk.ReasoningDelta>().joinToString("") { it.text },
        )
        assertEquals("Hi", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertEquals(1, chunks.filterIsInstance<StreamChunk.Annotations>().single().annotations.size)
    }

    @Test
    fun `reasoning_details holding only nulls does not open an empty reasoning block`() {
        val decoder = ChatCompletionsStreamDecoder()
        val chunks = listOf(
            """{"id":"r1","choices":[{"index":0,"delta":{"content":null,"reasoning_details":[null]},"finish_reason":null}]}""",
            """{"id":"r1","choices":[{"index":0,"delta":{"content":"Hi"},"finish_reason":null}]}""",
        ).flatMap { decoder.accept(SseEvent(data = it)).chunks }

        assertEquals(emptyList<StreamChunk>(), chunks.filter { it is StreamChunk.ReasoningStart || it is StreamChunk.ReasoningDelta })
        assertEquals("Hi", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
    }

    @Test
    fun `non-streaming message skips null annotations and tool calls`() {
        val api = ChatCompletionsAPI(OkHttpClient())
        val parseMessage = ChatCompletionsAPI::class.java.getDeclaredMethod("parseMessage", JsonObject::class.java)
            .apply { isAccessible = true }
        val message = Json.parseToJsonElement(
            """
            {"role":"assistant","content":"Hi",
             "tool_calls":[null,{"id":"call_1","type":"function","function":{"name":"search","arguments":"{}"}}],
             "annotations":[null,{"type":"url_citation","url_citation":null},{"type":"url_citation","url_citation":{"title":"t","url":"https://a.example"}}]}
            """.trimIndent()
        ).jsonObject

        val parsed = parseMessage.invoke(api, message) as UIMessage

        assertEquals(listOf("call_1"), parsed.parts.filterIsInstance<UIMessagePart.Tool>().map { it.toolCallId })
        assertEquals("Hi", parsed.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        assertEquals(1, parsed.annotations.size)
    }

    @Test
    fun `reasoning_details materialize once on ReasoningEnd instead of every delta`() {
        val decoder = ChatCompletionsStreamDecoder()
        val lines = listOf(
            """{"id":"r1","choices":[{"index":0,"delta":{"reasoning":"Step ","reasoning_details":[{"type":"reasoning.text","text":"Step ","format":"anthropic-claude-v1","index":0}]},"finish_reason":null}]}""",
            """{"id":"r1","choices":[{"index":0,"delta":{"reasoning":"one.","reasoning_details":[{"type":"reasoning.text","text":"one.","format":"anthropic-claude-v1","index":0}]},"finish_reason":null}]}""",
            """{"id":"r1","choices":[{"index":0,"delta":{"reasoning_details":[{"type":"reasoning.text","signature":"sig-1","format":"anthropic-claude-v1","index":0}]},"finish_reason":null}]}""",
            """{"id":"r1","choices":[{"index":0,"delta":{"content":"Done"},"finish_reason":"stop"}]}""",
            "[DONE]",
        )
        val chunks = lines.flatMap { decoder.accept(SseEvent(data = it)).chunks }

        assertEquals(0, chunks.filterIsInstance<StreamChunk.ReasoningStart>().count { it.metadata != null })
        assertEquals(0, chunks.filterIsInstance<StreamChunk.ReasoningDelta>().count { it.metadata != null })
        val endMeta = chunks.filterIsInstance<StreamChunk.ReasoningEnd>().single().metadata
        assertNotNull(endMeta)

        val handler = StreamChunkHandler()
        val base = listOf(UIMessage.user("q"))
        chunks.forEach { handler.ingest(base, it) }
        val assistant = handler.snapshot().last()
        val reasoning = assistant.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("Step one.", reasoning.reasoning)
        val detail = reasoning.metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails?.single()?.jsonObject
        assertEquals("Step one.", detail?.get("text")?.jsonPrimitive?.content)
        assertEquals("sig-1", detail?.get("signature")?.jsonPrimitive?.content)
        assertEquals("Done", assistant.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test
    fun `encrypted-only reasoning_details open a reasoning part and materialize on close without leaking to later block`() {
        val decoder = ChatCompletionsStreamDecoder()
        val lines = listOf(
            """{"id":"r2","choices":[{"index":0,"delta":{"reasoning_details":[{"type":"reasoning.encrypted","data":"AAA","index":0}]},"finish_reason":null}]}""",
            """{"id":"r2","choices":[{"index":0,"delta":{"reasoning_details":[{"type":"reasoning.encrypted","data":"BBB","index":0}]},"finish_reason":null}]}""",
            """{"id":"r2","choices":[{"index":0,"delta":{"content":"Mid"},"finish_reason":null}]}""",
            """{"id":"r2","choices":[{"index":0,"delta":{"reasoning_content":"Plain"},"finish_reason":"stop"}]}""",
            "[DONE]",
        )
        val chunks = lines.flatMap { decoder.accept(SseEvent(data = it)).chunks }
        val ends = chunks.filterIsInstance<StreamChunk.ReasoningEnd>()
        assertEquals(2, ends.size)
        assertNotNull(ends[0].metadata)
        assertNull(ends[1].metadata)

        val handler = StreamChunkHandler()
        val base = listOf(UIMessage.user("q"))
        chunks.forEach { handler.ingest(base, it) }
        val reasonings = handler.snapshot().last().parts.filterIsInstance<UIMessagePart.Reasoning>()
        assertEquals(2, reasonings.size)
        assertEquals("", reasonings[0].reasoning)
        assertEquals(
            "AAABBB",
            reasonings[0].metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails?.single()?.jsonObject?.get("data")?.jsonPrimitive?.content,
        )
        assertEquals("Plain", reasonings[1].reasoning)
        assertNull(reasonings[1].metadata)
    }
}

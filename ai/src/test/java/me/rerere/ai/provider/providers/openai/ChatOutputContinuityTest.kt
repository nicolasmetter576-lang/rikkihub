package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class ChatOutputContinuityTest {
    private val reasoning = """{"type":"reasoning","id":"r","summary":[{"type":"summary_text","text":"检查完成"}],"encrypted_content":"opaque"}"""
    private val message = """{"type":"message","id":"m","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"你好"}]}"""
    private val image = """{"type":"image_generation_call","id":"im","status":"completed","output_format":"webp","result":"UklGRg=="}"""
    private class Reply(val decoder: StreamChunkDecoder) {
        private var current = listOf(UIMessage.user("test"))
        val handler = StreamChunkHandler()
        val parts get() = current.last().parts
        val text get() = parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        val thought get() = parts.filterIsInstance<UIMessagePart.Reasoning>().joinToString("") { it.reasoning }
        val images get() = parts.filterIsInstance<UIMessagePart.Image>().map { it.url }
        fun accept(value: String) {
            decoder.accept(SseEvent(data = value)).chunks.forEach { current = handler.handle(current, it) }
        }
    }

    @Test fun chatCompletionsStreamsReasoningBeforeContentAndKeepsUsage() {
        val output = Reply(ChatCompletionsStreamDecoder())
        output.accept("""{"choices":[{"delta":{"reasoning_content":"思考"}}]}""")
        assertEquals("思考", output.thought)
        assertEquals("", output.text)
        output.accept("""{"choices":[{"delta":{"reasoning_content":"结束","content":"你"}}]}""")
        assertEquals("你", output.text)
        output.accept("""{"choices":[{"delta":{"content":"好"},"finish_reason":"stop"}]}""")
        output.accept("""{"choices":[],"usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}""")
        output.accept("[DONE]")
        assertEquals("思考结束", output.thought)
        assertEquals("你好", output.text)
        assertEquals(5, output.handler.usage?.totalTokens)
    }

    @Test fun genericContentPartDoneCannotLeakSummaryIntoVisibleAnswer() {
        val output = Reply(ResponseApiStreamDecoder())
        output.accept("""{"type":"response.reasoning_text.delta","item_id":"r","delta":"思考"}""")
        output.accept("""{"type":"response.content_part.done","item_id":"r","part":{"type":"reasoning_text","text":"思考"}}""")
        output.accept("""{"type":"response.output_item.done","item":$message}""")
        output.accept("""{"type":"response.completed","response":{"status":"completed"}}""")
        assertEquals("思考", output.thought)
        assertEquals("你好", output.text)
    }

    @Test fun responseDeltasStaySeparateAndDoNotDoubleOnSnapshot() {
        val output = Reply(ResponseApiStreamDecoder())
        output.accept("""{"type":"response.reasoning_summary_text.delta","item_id":"r","delta":"检查完成"}""")
        assertEquals("检查完成", output.thought)
        output.accept("""{"type":"response.output_item.done","item":$reasoning}""")
        output.accept("""{"type":"response.output_text.delta","item_id":"m","delta":"你"}""")
        assertEquals("你", output.text)
        output.accept("""{"type":"response.output_text.delta","item_id":"m","delta":"好"}""")
        output.accept("""{"type":"response.output_item.done","item":$message}""")
        output.accept("""{"type":"response.completed","response":{"output":[$reasoning,$message]}}""")
        assertEquals("检查完成", output.thought)
        assertEquals("你好", output.text)
    }

    @Test fun partialReasoningAndTextGetMissingSuffixFromDone() {
        val output = Reply(ResponseApiStreamDecoder())
        output.accept("""{"type":"response.reasoning_summary_text.delta","item_id":"r","delta":"检查"}""")
        output.accept("""{"type":"response.output_item.done","item":$reasoning}""")
        output.accept("""{"type":"response.output_text.delta","item_id":"m","delta":"你"}""")
        output.accept("""{"type":"response.output_text.done","item_id":"m","text":"你好"}""")
        output.accept("""{"type":"response.completed","response":{"output":[$reasoning,$message]}}""")
        assertEquals("检查完成", output.thought)
        assertEquals("你好", output.text)
    }

    @Test fun codexFinalOnlyReasoningSummaryRemainsVisible() {
        val output = Reply(CodexEvents("local") { it })
        output.accept("""{"type":"response.completed","response":{"output":[$reasoning,$message]}}""")
        assertEquals("检查完成", output.thought)
        assertEquals("你好", output.text)
    }

    @Test fun completedSnapshotWithoutDeltasRestoresTextAndImage() {
        val output = Reply(ResponseApiStreamDecoder())
        output.accept("""{"type":"response.completed","response":{"output":[$message,$image]}}""")
        assertEquals("你好", output.text)
        assertEquals(listOf("data:image/webp;base64,UklGRg=="), output.images)
    }

    @Test fun imagePreviewIsReplacedEvenIfFinalOnlyAppearsInCompleted() {
        val output = Reply(ResponseApiStreamDecoder())
        output.accept("""{"type":"response.output_item.added","item":{"id":"im","type":"image_generation_call"}}""")
        output.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im","partial_image_b64":"cHJldmlldw=="}""")
        assertEquals(1, output.images.size)
        output.accept("""{"type":"response.completed","response":{"output":[$image]}}""")
        assertEquals(listOf("data:image/webp;base64,UklGRg=="), output.images)
    }

    @Test fun nonStreamingChatIncludesGeneratedImage() {
        val response = ResponseAPI(OkHttpClient()).parseResponseOutput(
            Json.parseToJsonElement("""{"status":"completed","output":[$image,$message]}""").jsonObject)
        assertEquals(listOf("data:image/webp;base64,UklGRg=="),
            response.message.parts.filterIsInstance<UIMessagePart.Image>().map { it.url })
    }

    @Test fun multipleChatCompletionImagesKeepBoundariesAndMime() {
        val output = Reply(ChatCompletionsStreamDecoder())
        output.accept("""{"choices":[{"delta":{"images":[{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,QQ=="}},{"type":"image_url","image_url":{"url":"data:image/png;base64,Qg=="}}]},"finish_reason":"stop"}]}""")
        output.accept("[DONE]")
        assertEquals(listOf("data:image/jpeg;base64,QQ==", "data:image/png;base64,Qg=="), output.images)
    }
}

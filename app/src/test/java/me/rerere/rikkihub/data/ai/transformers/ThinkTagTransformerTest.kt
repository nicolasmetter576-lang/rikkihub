package me.rerere.rikkihub.data.ai.transformers

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Instant

class ThinkTagTransformerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val now = Instant.parse("2026-08-20T00:00:00Z")

    @Test
    fun `think tag at start should be converted to reasoning`() {
        val result = transform("<think>reason</think>answer")

        assertEquals("reason", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("answer", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        assertEquals(now, result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `think tag in visible answer should be preserved`() {
        val text = "The literal `<think>` tag should stay visible."

        assertEquals(listOf(UIMessagePart.Text(text)), transform(text).parts)
    }

    @Test
    fun `native reasoning should prevent fallback tag parsing`() {
        val nativeReasoning = UIMessagePart.Reasoning("native reasoning")
        val text = UIMessagePart.Text("answer mentions <think> without a closing tag")
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(nativeReasoning, text),
        )

        val result = listOf(message).transformThinkTags(now, generationFinished = true).single()

        assertEquals(listOf(nativeReasoning, text), result.parts)
    }

    @Test
    fun `later think tags should remain visible`() {
        val result = transform("<think>reason</think>answer <think>literal")

        assertEquals("reason", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("answer <think>literal", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test
    fun `think tag in a later text part should be preserved`() {
        val parts = listOf(
            UIMessagePart.Text("visible answer"),
            UIMessagePart.Text("<think>literal"),
        )
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = parts)

        val result = listOf(message).transformThinkTags(now, generationFinished = true).single()

        assertEquals(parts, result.parts)
    }

    @Test
    fun `unclosed prefix tag should remain unfinished while streaming`() {
        val message = UIMessage.assistant("<think>reason in progress")

        val result = listOf(message).transformThinkTags(now, generationFinished = false).single()

        assertEquals("reason in progress", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertNull(result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `generation finish should close reasoning created by visual transform`() {
        val message = UIMessage.assistant("<think>reason in progress")
        val visualResult = listOf(message).transformThinkTags(now, generationFinished = false)

        val finishedResult = visualResult.transformThinkTags(now, generationFinished = true).single()

        assertEquals(now, finishedResult.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `streaming frames reuse closed reasoning instance and detect prefix changes on multi step`() = runBlocking {
        ThinkTagTransformer.clearCache()
        val ctx = TransformerContext(
            context = FakeContext(tempFolder.newFolder()),
            model = Model(modelId = "test"),
            assistant = Assistant(),
            settings = Settings(),
            visualPass = VisualPass.PREVIEW,
        )
        val baseMsg = UIMessage.assistant("")

        // Unclosed <think> frames stay unfinished.
        for (partial in listOf("  <think>step 1", "  <think>step 1, step 2")) {
            val preview = ThinkTagTransformer.visualTransform(
                ctx,
                listOf(baseMsg.copy(parts = listOf(UIMessagePart.Text(partial)))),
            ).single()
            assertNull(preview.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
            assertEquals("", preview.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        }

        // First closed </think> frame creates and caches the Reasoning part.
        val closedFrame0 = ThinkTagTransformer.visualTransform(
            ctx,
            listOf(baseMsg.copy(parts = listOf(UIMessagePart.Text("  <think>deep thought</think>Hello")))),
        ).single()
        val firstReasoning = closedFrame0.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("deep thought", firstReasoning.reasoning)
        assertNotNull(firstReasoning.finishedAt)
        assertEquals("Hello", closedFrame0.parts.filterIsInstance<UIMessagePart.Text>().single().text)

        // 20 subsequent body frames reuse the exact same Reasoning instance and finishedAt timestamp.
        var body = "Hello"
        repeat(20) { idx ->
            body += " token$idx"
            val frame = ThinkTagTransformer.visualTransform(
                ctx,
                listOf(baseMsg.copy(parts = listOf(UIMessagePart.Text("  <think>deep thought</think>$body")))),
            ).single()
            val frameReasoning = frame.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
            assertSame(firstReasoning, frameReasoning)
            assertEquals(firstReasoning.finishedAt, frameReasoning.finishedAt)
            assertEquals(body, frame.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        }

        // Step finalization preserves the closed Reasoning and body text.
        val settledVisual = ThinkTagTransformer.visualTransform(
            ctx,
            listOf(baseMsg.copy(parts = listOf(UIMessagePart.Text("  <think>deep thought</think>$body")))),
        )
        val finished = ThinkTagTransformer.onGenerationFinish(ctx, settledVisual).single()
        assertSame(firstReasoning, finished.parts.filterIsInstance<UIMessagePart.Reasoning>().single())
        assertEquals(body, finished.parts.filterIsInstance<UIMessagePart.Text>().single().text)

        // Multi-step tool turn sharing the same message.id and same prefix length does NOT collide.
        val step2Frame = ThinkTagTransformer.visualTransform(
            ctx,
            listOf(baseMsg.copy(parts = listOf(UIMessagePart.Text("  <think>next thought</think>Step2")))),
        ).single()
        assertEquals("next thought", step2Frame.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("Step2", step2Frame.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    private fun transform(text: String): UIMessage {
        val message = UIMessage.assistant(text)
        return listOf(message).transformThinkTags(now, generationFinished = true).single()
    }
}

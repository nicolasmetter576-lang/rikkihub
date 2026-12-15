package me.rerere.rikkihub.ui.components.message

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.data.codex.CodexSockets
import me.rerere.rikkihub.ui.pages.chat.buildConversationMarkdown
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class ReasoningGroupingTest {
    private val base = Instant.fromEpochMilliseconds(1_700_000_000_000L)

    private fun codexReasoning(
        text: String,
        id: String,
        encrypted: String,
        startOffsetMs: Long,
        endOffsetMs: Long?,
        type: ReasoningType = ReasoningType.SUMMARY_TEXT,
    ): UIMessagePart.Reasoning {
        val meta = OpenAIReasoningMetadata(reasoningId = id, encryptedContent = encrypted).toMetadata()
        return UIMessagePart.Reasoning(
            reasoning = text,
            createdAt = base + startOffsetMs.milliseconds,
            finishedAt = endOffsetMs?.let { base + it.milliseconds },
            metadata = JsonObject(meta + ("codex_account" to JsonPrimitive("acct-1"))),
            reasoningType = type,
        )
    }

    @Test
    fun `consecutive Codex reasoning parts merge into one compact bullet list without mutating stored wire parts`() {
        val parts = listOf(
            codexReasoning("Exploring a time-themed premise", "rs_1", "enc_1", 0, 1_300),
            codexReasoning("我构思守候人设定", "rs_2", "enc_2", 1_350, 1_350),
            codexReasoning("", "rs_3", "enc_3", 1_400, 1_400, ReasoningType.REASONING_TEXT),
            codexReasoning("Refining the whale story", "rs_4", "enc_4", 1_450, 1_450),
            codexReasoning("构思鲸鱼故事结尾", "rs_5", "enc_5", 1_500, 1_500),
            codexReasoning("Weighing whale-call ending", "rs_6", "enc_6", 1_600, 3_500),
            codexReasoning("Refining the whale-call ending", "rs_7", "enc_7", 3_550, 3_750),
            UIMessagePart.Text("好，这一轮我认真构思一篇完整的短篇小说。"),
        )

        val blocks = parts.groupMessageParts()
        assertEquals(2, blocks.size)

        val thinking = blocks[0] as MessagePartBlock.ThinkingBlock
        assertEquals(1, thinking.steps.size)

        val step = thinking.steps.single() as ThinkingStep.ReasoningStep
        assertEquals(0, step.partIndex)
        assertTrue(step.hasVisibleContent)
        assertTrue(step.isCompactSummaryList)
        assertEquals(
            listOf(
                "Exploring a time-themed premise",
                "我构思守候人设定",
                "Refining the whale story",
                "构思鲸鱼故事结尾",
                "Weighing whale-call ending",
                "Refining the whale-call ending",
            ),
            step.segments,
        )
        assertEquals(base, step.reasoning.createdAt)
        assertEquals(base + 3_750.milliseconds, step.reasoning.finishedAt)
        assertEquals(
            3_750.milliseconds,
            resolveReasoningDuration(step.reasoning, loading = false, now = base + 10.seconds),
        )

        // Wire compatibility: original stored parts remain completely untouched and replay identically.
        assertEquals(8, parts.size)
        val api = ResponseAPI(OkHttpClient(), codexAccount = "acct-1")
        val assistant = UIMessage(role = MessageRole.ASSISTANT, parts = parts)
        val replayed = api.buildRequestBody(
            providerSetting = ProviderSetting.OpenAI(),
            messages = listOf(UIMessage.user("写个故事"), assistant),
            params = TextGenerationParams(model = Model(modelId = "gpt-6.3-astra")),
            stream = true,
        ).getValue("input").jsonArray
        val replayedReasonings = replayed.filter { it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning" }
        assertEquals(7, replayedReasonings.size)
        assertEquals(
            listOf("rs_1", "rs_2", "rs_3", "rs_4", "rs_5", "rs_6", "rs_7"),
            replayedReasonings.map { it.jsonObject["id"]?.jsonPrimitive?.content },
        )
        assertEquals(
            listOf("enc_1", "enc_2", "enc_3", "enc_4", "enc_5", "enc_6", "enc_7"),
            replayedReasonings.map { it.jsonObject["encrypted_content"]?.jsonPrimitive?.content },
        )
        // Codex WebSocket Continuation prefix still matches exact replayed reasoning output.
        val firstBody = Json.parseToJsonElement("""{"model":"gpt-6.3-astra","input":[{"role":"user","content":"写个故事"}]}""").jsonObject
        val serverOutput = replayedReasonings.map { it.jsonObject }
        val continuation = CodexSockets.Continuation(firstBody, serverOutput, "resp_1")
        val nextBody = Json.parseToJsonElement(
            """{"model":"gpt-6.3-astra","input":[${
                (listOf("""{"role":"user","content":"写个故事"}""") + serverOutput.map { it.toString() } + listOf("""{"role":"user","content":"继续"}"""))
                    .joinToString(",")
            }]}""",
        ).jsonObject
        val frame = CodexSockets.frame(nextBody, continuation)
        assertEquals(JsonPrimitive("resp_1"), frame["previous_response_id"])
        assertEquals(1, frame.getValue("input").jsonArray.size)
    }

    @Test
    fun `interleaved tools and server tools preserve exact chronology around merged reasoning runs`() {
        val r1 = codexReasoning("Step 1", "rs_1", "enc_1", 0, 500)
        val r2 = codexReasoning("Step 2", "rs_2", "enc_2", 500, 900)
        val tool = UIMessagePart.Tool("call_1", "search_web", """{"q":"kotlin"}""")
        val r3 = codexReasoning("Check result", "rs_3", "enc_3", 1_000, 1_400)
        val r4 = codexReasoning("", "rs_4", "enc_4", 1_400, 1_500, ReasoningType.REASONING_TEXT)
        val serverTool = UIMessagePart.ServerTool("ws_1", "web_search", status = ServerToolStatus.COMPLETED)
        val r5 = codexReasoning("Final check", "rs_5", "enc_5", 1_600, 2_000)
        val text = UIMessagePart.Text("done")

        val blocks = listOf(r1, r2, tool, r3, r4, serverTool, r5, text).groupMessageParts()
        assertEquals(2, blocks.size)
        val steps = (blocks[0] as MessagePartBlock.ThinkingBlock).steps
        assertEquals(5, steps.size)

        val first = steps[0] as ThinkingStep.ReasoningStep
        assertEquals(0, first.partIndex)
        assertEquals(listOf("Step 1", "Step 2"), first.segments)
        assertTrue(first.isCompactSummaryList)

        assertEquals(ThinkingStep.ToolStep(tool, partIndex = 2), steps[1])

        val second = steps[2] as ThinkingStep.ReasoningStep
        assertEquals(3, second.partIndex)
        assertEquals(listOf("Check result"), second.segments)
        assertFalse(second.isCompactSummaryList)
        assertEquals(base + 1_500.milliseconds, second.reasoning.finishedAt)

        assertEquals(ThinkingStep.ServerToolStep(serverTool), steps[3])

        val third = steps[4] as ThinkingStep.ReasoningStep
        assertEquals(6, third.partIndex)
        assertEquals(listOf("Final check"), third.segments)
    }

    @Test
    fun `all-empty encrypted and redacted reasoning merges into a single no-summary step`() {
        val parts = listOf(
            codexReasoning("", "rs_1", "enc_1", 0, 1_200, ReasoningType.REASONING_TEXT),
            codexReasoning("<!-- -->", "rs_2", "enc_2", 1_200, 2_500),
            UIMessagePart.Reasoning(
                reasoning = "   ",
                createdAt = base + 2_500.milliseconds,
                finishedAt = base + 3_200.milliseconds,
                metadata = ClaudeReasoningMetadata(redactedData = "opaque").toMetadata(),
            ),
            UIMessagePart.Text("answer"),
        )

        val blocks = parts.groupMessageParts()
        val step = (blocks[0] as MessagePartBlock.ThinkingBlock).steps.single() as ThinkingStep.ReasoningStep
        assertFalse(step.hasVisibleContent)
        assertFalse(step.isCompactSummaryList)
        assertTrue(step.segments.isEmpty())
        assertEquals(base, step.reasoning.createdAt)
        assertEquals(base + 3_200.milliseconds, step.reasoning.finishedAt)
    }

    @Test
    fun `placeholder HTML comments are scrubbed without touching code literals`() {
        assertNull(normalizeReasoningSegment(""))
        assertNull(normalizeReasoningSegment("  \n  "))
        assertNull(normalizeReasoningSegment("<!-- -->"))
        assertEquals("**Checking tests**", normalizeReasoningSegment("**Checking tests**\n\n<!-- -->"))
        assertEquals(
            "**Plan**\n\nUse `<!-- -->` in JSX.",
            normalizeReasoningSegment("**Plan**\n\nUse `<!-- -->` in JSX."),
        )
        assertEquals(
            "```html\n<!-- -->\n```",
            normalizeReasoningSegment("```html\n<!-- -->\n```"),
        )
    }

    @Test
    fun `multi-paragraph prose summaries stay markdown paragraphs and mirrored summary+raw deduplicates`() {
        val sameIdMeta = OpenAIReasoningMetadata(reasoningId = "rs_same", encryptedContent = "enc").toMetadata()
        val prose = listOf(
            UIMessagePart.Reasoning(
                reasoning = "**Searching for stable versions**\n\nI need to check official docs.",
                createdAt = base,
                finishedAt = base + 1.seconds,
                metadata = sameIdMeta,
                reasoningType = ReasoningType.SUMMARY_TEXT,
            ),
            UIMessagePart.Reasoning(
                reasoning = "**Searching for stable versions**\n\nI need to check official docs.",
                createdAt = base,
                finishedAt = base + 1.seconds,
                metadata = sameIdMeta,
                reasoningType = ReasoningType.REASONING_TEXT,
            ),
            UIMessagePart.Reasoning(
                reasoning = "**Comparing release dates**\n\nKotlin 2.3 was released recently.",
                createdAt = base + 1.seconds,
                finishedAt = base + 2.seconds,
                metadata = sameIdMeta,
                reasoningType = ReasoningType.SUMMARY_TEXT,
            ),
        )

        val step = (prose.groupMessageParts().single() as MessagePartBlock.ThinkingBlock)
            .steps.single() as ThinkingStep.ReasoningStep
        assertFalse(step.isCompactSummaryList)
        assertEquals(2, step.segments.size)
        assertEquals(
            "**Searching for stable versions**\n\nI need to check official docs.\n\n**Comparing release dates**\n\nKotlin 2.3 was released recently.",
            step.reasoning.reasoning,
        )
    }

    @Test
    fun `streaming live title supports bold headings and falls back to compact Codex progress lines`() {
        assertEquals(
            "Checking tests",
            extractStreamingThinkingTitle(
                listOf("**Checking tests**\n\nRunning unit suite."),
                "**Checking tests**\n\nRunning unit suite.",
            ),
        )
        assertEquals(
            "我构思守候人设定",
            extractStreamingThinkingTitle(
                listOf("Exploring a time-themed premise", "我构思守候人设定"),
                "Exploring a time-themed premise\n\n我构思守候人设定",
            ),
        )
        val longParagraph = "a".repeat(120)
        assertNull(extractStreamingThinkingTitle(listOf(longParagraph), longParagraph))
    }

    @Test
    fun `merged reasoning stays loading while trailing part is still open and clamps negative skew`() {
        val parts = listOf(
            codexReasoning("First", "rs_1", "enc_1", 0, 1_000),
            codexReasoning("Second", "rs_2", "enc_2", 1_000, null),
        )
        val step = (parts.groupMessageParts().single() as MessagePartBlock.ThinkingBlock)
            .steps.single() as ThinkingStep.ReasoningStep
        assertNull(step.reasoning.finishedAt)
        assertTrue(isReasoningStepLoading(step.reasoning, parentLoading = true))
        assertFalse(isReasoningStepLoading(step.reasoning, parentLoading = false))

        val skewed = UIMessagePart.Reasoning(
            reasoning = "skewed",
            createdAt = base + 5.seconds,
            finishedAt = base,
        )
        assertEquals(Duration.ZERO, resolveReasoningDuration(skewed, loading = false, now = base + 10.seconds))
    }

    @Test
    fun `markdown export drops placeholder comments without disturbing normal reasoning`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                codexReasoning("Exploring a premise", "rs_1", "enc_1", 0, 500),
                codexReasoning("<!-- -->", "rs_2", "enc_2", 500, 600),
                codexReasoning("", "rs_3", "enc_3", 600, 700, ReasoningType.REASONING_TEXT),
                UIMessagePart.Text("final story"),
            ),
        )
        val md = buildConversationMarkdown("Title", "2026-12-15", listOf(message))
        assertTrue(md.contains("> Exploring a premise\n\nfinal story"))
        assertFalse(md.contains("<!-- -->"))
    }
}

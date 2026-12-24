package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class AntigravityCliInputTest {
    private fun input(messages: List<UIMessage>, recent: Boolean = false) =
        AntigravityCliInput.prepare(messages, "s", emptyMap(), recent)

    private fun AntigravityCliInput.material() = Json.parseToJsonElement(
        blocks.single { it.str("type") == "resource" }.obj("resource")!!.str("text")!!
    ).jsonArray.map { it.jsonObject }

    @Test fun mixedHistoryDoesNotBlockTextFollowUp() {
        val history = UIMessage(role = MessageRole.USER, parts = listOf(
            UIMessagePart.Document("file:///missing.bin", "data.bin", "application/octet-stream"),
            UIMessagePart.Audio("file:///private/audio.wav"),
            UIMessagePart.Video("https://example.org/v.mp4?private=123"),
        ))
        val records = input(listOf(history, UIMessage.assistant("ok"), UIMessage.user("继续"))).material()
        val parts = records.first().arr("parts").map { it.jsonObject }
        assertEquals("data.bin", parts[0].str("document"))
        assertEquals("application/octet-stream", parts[0].str("mime"))
        assertEquals("audio.wav", parts[1].str("audio"))
        assertEquals("v.mp4", parts[2].str("video"))
        assertEquals("继续", records.last().arr("parts").single().jsonObject.str("text"))
    }

    @Test fun commandLikeHistoryAndInterleavedSystemAndImagesStayLiteralAndInPlace() {
        val original = "/compact\n!echo 你好 👒\n/plan\n\t\\\"尾"
        val messages = listOf(UIMessage.system("first"), UIMessage.system("second"),
            UIMessage.user(original), UIMessage.assistant("⚠ agent executor error: old"),
            UIMessage.system("/learn in place"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                UIMessagePart.Tool("c", "draw", """{"name":"!"}""", output = listOf(
                    UIMessagePart.Image("data:image/png;base64,AQID"), UIMessagePart.Text("done")),
                    approvalState = ToolApprovalState.Approved))),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("!again"),
                UIMessagePart.Image("data:image/jpeg;base64,BAUG"))))
        val encoded = input(messages)
        assertEquals("first\n\nsecond", encoded.system)
        val records = encoded.material()
        assertEquals(listOf("user", "assistant", "user", "assistant", "user"), records.map { it.str("role") })
        assertEquals(original, records.first().arr("parts").first().jsonObject.str("text"))
        assertEquals("true", records.last()["current"].toString())
        val tool = records[3].arr("parts").single().jsonObject
        assertEquals("c", tool.str("call"))
        assertEquals("1", tool.arr("results").first().jsonObject["image"].toString())
        assertFalse(tool.toString().contains("Approved"))
        assertEquals(listOf("AQID","BAUG"), encoded.blocks.mapNotNull { it.str("data") })
    }

    @Test fun responseKeepsDuplicateTextAndReasoningOrderButRejectsSilentAndIncompleteEnds() {
        val chunks = mutableListOf<StreamChunk>()
        val events = CliResponse(chunks::add)
        fun update(kind: String, text: String) = events.update(Json.parseToJsonElement(
            """{"sessionUpdate":"agent_${kind}_chunk","content":{"type":"text","text":"$text"}}"""
        ).jsonObject)
        update("thought", "think")
        update("message", "x")
        update("message", "x")
        update("thought", "more")
        update("message", "y")
        val end = AcpPromptResult("end_turn", null)
        events.checkEnd(end, false)
        assertEquals(listOf("x","x","y"), chunks.filterIsInstance<StreamChunk.TextDelta>().map { it.text })
        assertEquals(listOf("think","more"), chunks.filterIsInstance<StreamChunk.ReasoningDelta>().map { it.text })
        assertEquals(2, chunks.count { it is StreamChunk.TextEnd })
        assertTrue(runCatching { CliResponse {}.checkEnd(end, false) }.isFailure)
        assertTrue(runCatching { events.checkEnd(end.copy(hasExplicitStopReason = false), false) }.isFailure)
        update("message", "⚠ agent exec")
        update("message", "utor error: detail")
        events.checkEnd(end, false)
        val bare = CliResponse {}
        bare.update(Json.parseToJsonElement("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"⚠ agent exec"}}""").jsonObject)
        bare.update(Json.parseToJsonElement("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"utor error: detail"}}""").jsonObject)
        assertTrue(runCatching { bare.checkEnd(end, false) }.isFailure)
    }

    @Test fun responseResetsAcrossRetryStepsAndRejectsOutputLimitExecutorError() {
        val end = AcpPromptResult("end_turn", null)
        fun chunk(messageId: String, text: String, kind: String = "message") = Json.parseToJsonElement(
            """{"sessionUpdate":"agent_${kind}_chunk","messageId":"$messageId","content":{"type":"text","text":${Json.encodeToString(text)}}}"""
        ).jsonObject

        // 1. Midstream drop or MAX_TOKENS retry followed by clean recovery drops earlier attempt & leading retry newlines.
        val recoveredChunks = mutableListOf<StreamChunk>()
        val recovered = CliResponse(recoveredChunks::add)
        recovered.update(chunk("step-1", "HALF_DROP_1"))
        recovered.update(chunk("step-3", "\n\nFINAL_OK_AFTER_DROP"))
        recovered.checkEnd(end, false)
        assertTrue(recoveredChunks.any { it === StreamChunk.Reset })
        val afterReset = recoveredChunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
            .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("FINAL_OK_AFTER_DROP", afterReset)

        // 2. Exhausted MAX_TOKENS retries ending in multi-line executor error step throws CliOutputTruncatedException without emitting raw error.
        val truncatedChunks = mutableListOf<StreamChunk>()
        val truncated = CliResponse(truncatedChunks::add)
        truncated.update(chunk("step-1", "HALF_MAXTOK"))
        truncated.update(chunk("step-3", "\n\nHALF_MAXTOK"))
        truncated.update(
            chunk(
                "step-10",
                "\n⚠ agent executor error: generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit\nOutput retries exhausted after 4 attempts\n",
            ),
        )
        val failure = runCatching { truncated.checkEnd(end, false) }.exceptionOrNull()
        assertTrue("Expected CliOutputTruncatedException, got $failure", failure is CliOutputTruncatedException)
        assertTrue(truncatedChunks.filterIsInstance<StreamChunk.TextDelta>().none { "agent executor error" in it.text })

        // 3. Short warning symbol that is not an executor error flushes cleanly on end_turn.
        val shortChunks = mutableListOf<StreamChunk>()
        val shortReply = CliResponse(shortChunks::add)
        shortReply.update(chunk("step-1", "⚠"))
        shortReply.checkEnd(end, false)
        assertEquals("⚠", shortChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })

        // 4. Legitimate model quote verified by answerHash flushes and succeeds.
        val quotedText = "⚠ agent executor error: quoted literally"
        val quoteChunks = mutableListOf<StreamChunk>()
        val quoteReply = CliResponse(quoteChunks::add)
        quoteReply.update(chunk("step-1", quotedText))
        quoteReply.checkEnd(end, false, answerHash = CliPrompts.hash(quotedText))
        assertEquals(quotedText, quoteChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
    }

    @Test fun singleInvalidImageNeverProducesAPartialPrompt() {
        val message = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("keep"),
            UIMessagePart.Image("data:image/png;base64,AQID"), UIMessagePart.Image("data:image/png;base64,!!")))
        assertTrue(runCatching { input(listOf(message)) }.exceptionOrNull() is CliImageException)
        assertEquals(3, message.parts.size)
    }

    @Test fun byteLimitIncludesEscapingAndOnlyExplicitRetrySlidesWholeTurns() {
        val messages = listOf(UIMessage.system("keep"), UIMessage.user("旧".repeat(64_000)), UIMessage.assistant("答"),
            UIMessage.user("near"), UIMessage.assistant("near reply"), UIMessage.user("new"))
        val expectedTexts = listOf("旧".repeat(64_000), "答", "near", "near reply", "new")
        val prepared = input(messages)
        assertTrue(prepared.bytes > 192000)
        assertEquals("keep", prepared.system)
        assertEquals(expectedTexts, prepared.material().map { it.arr("parts").single().jsonObject.str("text") })
        val retry = input(messages, true)
        assertEquals("keep", retry.system)
        assertEquals(expectedTexts, retry.material().map { it.arr("parts").single().jsonObject.str("text") })
        assertEquals(6, messages.size)
        val escaped = input(listOf(UIMessage.user("\"".repeat(60_000))), true)
        assertTrue(escaped.bytes > 120000)
        assertEquals("\"".repeat(60_000), escaped.material().single().arr("parts").single().jsonObject.str("text"))
    }
}

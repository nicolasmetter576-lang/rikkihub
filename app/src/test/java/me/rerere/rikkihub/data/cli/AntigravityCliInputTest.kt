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

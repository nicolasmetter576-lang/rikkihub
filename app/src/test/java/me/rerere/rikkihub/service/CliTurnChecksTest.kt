package me.rerere.rikkihub.service

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CliTurnChecksTest {
    private val agy = CliAgent.BUILT_IN.single { it.id == CliAgent.AGY }
    private val capped = agy.copy(maxMessageBytes = 190_000, maxTurnBytes = 720_000)
    private val custom = CliAgent(id = "custom", name = "Mine", executable = "mine", args = emptyList(), envVars = emptyList(), loginCommand = "", installCommand = "")

    private fun chinese(chars: Int) = "旅".repeat(chars)

    @Test
    fun embeddedResultsShareTheActualMessageLimit() {
        val result = buildJsonObject {
            put("type", "resource")
            put("resource", buildJsonObject {
                put("uri", "rikkihub://results/chapter")
                put("text", chinese(63_300) + "\n".repeat(100))
            })
        }
        assertNull(cliPromptOverCap(agy, "", listOf(result, cliTextBlock("开始"))))
        assertTrue(cliPromptOverCap(capped, "", listOf(result, cliTextBlock("开始"))) is CliPromptOverCap.Message)
        assertNull(cliPromptOverCap(custom, "", listOf(result)))
    }

    @Test
    fun agyRefusesAMessageItWouldCutAndCountsEveryTextBlock() {
        // Built-in AGY no longer pre-rejects by predictive byte estimates; explicit caps still enforce exact byte counting.
        assertNull(cliPromptOverCap(agy, "", listOf(cliTextBlock(chinese(63_300)))))
        assertNull(cliPromptOverCap(capped, "", listOf(cliTextBlock(chinese(63_000)))))
        val guide = cliContextBlock(CliHistory.GUIDE)
        val over = cliPromptOverCap(capped, "", listOf(guide, cliTextBlock(chinese(63_300))))
        assertEquals(
            CliPromptOverCap.Message(guide.getValue("text").jsonPrimitive.content.toByteArray().size + 63_300 * 3, 190_000),
            over,
        )
        // English counts a third as much per character: 189,000 letters still fit
        assertNull(cliPromptOverCap(capped, "", listOf(cliTextBlock("a".repeat(189_000)))))
        // Images are not text
        assertNull(cliPromptOverCap(capped, "", listOf(buildJsonObject { put("type", "image"); put("data", "x".repeat(500_000)) })))
    }

    @Test
    fun agyRefusesATurnWhoseSystemPromptAndMessageTogetherWouldFail() {
        val system = chinese(220_000)
        assertNull(cliPromptOverCap(agy, system, listOf(cliTextBlock(chinese(70_000)))))
        assertNull(cliPromptOverCap(capped, system, listOf(cliTextBlock(chinese(19_000)))))
        assertNull(cliPromptOverCap(capped, system, listOf(cliTextBlock(chinese(20_000))))) // exactly the cap
        assertEquals(CliPromptOverCap.Turn(241_000 * 3, 720_000), cliPromptOverCap(capped, system, listOf(cliTextBlock(chinese(21_000)))))
        // The turn failing is what happens even when the message alone is also over its cap
        assertTrue(cliPromptOverCap(capped, system, listOf(cliTextBlock(chinese(70_000)))) is CliPromptOverCap.Turn)
        // A 150,000-character system prompt still leaves the full message cap
        assertTrue(cliPromptOverCap(capped, chinese(150_000), listOf(cliTextBlock(chinese(64_000)))) is CliPromptOverCap.Message)
    }

    @Test
    fun agentsWithoutAKnownCapAreNotChecked() {
        assertNull(custom.maxMessageBytes)
        assertNull(cliPromptOverCap(custom, chinese(500_000), listOf(cliTextBlock(chinese(500_000)))))
    }

    @Test
    fun onlyAReplyWithNothingInItIsSilent() {
        fun reply(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())
        assertTrue(isSilentCliReply(reply()))
        assertTrue(isSilentCliReply(reply(UIMessagePart.Text("  \n"), UIMessagePart.Reasoning(""))))
        assertFalse(isSilentCliReply(reply(UIMessagePart.Text("hi"))))
        assertFalse(isSilentCliReply(reply(UIMessagePart.Reasoning("thinking"))))
        assertFalse(isSilentCliReply(reply(UIMessagePart.Tool(toolCallId = "1", toolName = "acp_read_file", input = "{}"))))
    }

    @Test
    fun agyFailuresAreRecognisedByTheLineItWritesAndPointAtItsLog() {
        assertEquals("~/.gemini/antigravity-cli/log/", agy.logDir)
        // agy 1.5.24 with a system prompt over its budget: one reply chunk, then end_turn
        val reply = "\n⚠ agent executor error: generating and executing: serializing trajectory: maxMessageTokens must be positive, got 0"
        assertTrue(checkNotNull(agy.internalErrorMarker) in reply)
        assertNull(custom.logDir)
        assertNull(custom.internalErrorMarker)
    }
}

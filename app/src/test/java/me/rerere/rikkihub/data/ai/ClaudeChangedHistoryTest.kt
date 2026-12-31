package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 普通聊天里会改变前文的操作之后，Claude 仍能继续回答。 */
class ClaudeChangedHistoryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val base = testAssistant().copy(promptPreset = AssistantPresets.withSystemPrompt("A"))

    private suspend fun turn(
        server: PrefixCheckingClaude, history: List<UIMessage>, assistant: Assistant = base, tools: List<Tool> = listOf(echoTool()),
    ): List<UIMessage> {
        var last = history
        server.loop(FakeContext(tmp.newFolder())).generateTextObserved(
            server.settings, server.model, history, assistant = assistant, tools = tools,
        ).collect { if (it is GenerationChunk.Messages) last = it.messages }
        return last
    }

    @Test fun everyKindOfChangeContinuesAfterOneResend() = runBlocking {
        val q3 = UIMessage.user("q3")
        val cases = linkedMapOf<String, suspend (PrefixCheckingClaude, List<UIMessage>) -> List<UIMessage>>(
            "unchanged" to { s, h -> turn(s, h + q3) },
            "system prompt changed" to { s, h -> turn(s, h + q3, base.copy(promptPreset = AssistantPresets.withSystemPrompt("B"))) },
            "tool added" to { s, h -> turn(s, h + q3, tools = listOf(echoTool(), echoTool("echo_two"))) },
            "message removed" to { s, h -> turn(s, h.drop(2) + q3) },
            "compressed, recent kept" to { s, h ->
                turn(s, h.take(2) + UIMessage.user("summary").copy(isContextCheckpoint = true) + h.drop(2) + q3)
            },
            "context message limit" to { s, h -> turn(s, h + q3, base.copy(contextMessageLimit = 4)) },
        )
        val outcomes = cases.mapValues { (_, next) ->
            PrefixCheckingClaude(
                PrefixCheckingClaude.call("t1", "echo_tool", JsonObject(emptyMap())), PrefixCheckingClaude.text("first"),
                PrefixCheckingClaude.text("second"), PrefixCheckingClaude.text("third"),
            ).use { server ->
                val history = turn(server, turn(server, listOf(UIMessage.user("q1"))) + UIMessage.user("q2"))
                val reply = runCatching { next(server, history).last().toText().trim() }.getOrElse { it.message }
                server.statuses.drop(3) to reply
            }
        }
        assertEquals(cases.mapValues { (name, _) -> (if (name == "unchanged") listOf(200) else listOf(400, 200)) to "third" }, outcomes)
    }
}

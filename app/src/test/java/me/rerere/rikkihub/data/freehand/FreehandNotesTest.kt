package me.rerere.rikkihub.data.freehand

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_IDENTITY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreehandNotesTest {
    private fun texts(id: String) = PromptTexts.of(PromptRegistry.data.builtins.getValue(id), PromptRegistry.data, "user")

    private fun bash(id: String) = UIMessagePart.Tool(id, "bash", "{}", listOf(UIMessagePart.Text("receipt")), metadata = JsonObject(mapOf(
        WORKSPACE_TOOL_IDENTITY to Json.encodeToJsonElement(WorkspaceToolIdentity("w", "bash", "freehand_bash", WorkspaceToolMode.FREEHAND)),
    )))

    private fun reply(vararg parts: UIMessagePart, tokens: Int? = 40) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList(),
        lastUsage = tokens?.let { TokenUsage(promptTokens = it, completionTokens = 2, totalTokens = it + 2) }, usageComplete = tokens != null)

    private fun List<UIMessage>.notes(id: String, usage: Boolean = true, window: Int? = 1000) =
        withFreehandNotes(this, texts(id), usage, window)

    @Test fun everyReasonIsWrittenInEveryTemplate() {
        for (id in PromptRegistry.BUILTIN_IDS) for (drop in FreehandEditDrop.entries) {
            val history = listOf(UIMessage.user("go"), reply(bash("a"), bash("b"))).withFreehandEdit(drop, "bad {{user}}")
            val (first, last) = history.notes(id, usage = false).last().getTools()
            val label = "$id/$drop"
            assertEquals(label, 1, first.output.size)
            val text = (last.output.last() as UIMessagePart.Text).text
            assertFalse(label, "freehand." in text)
            assertEquals(label, drop != FreehandEditDrop.CONTEXT_REJECTED, "transcript.json" in text)
            assertEquals(label, drop == FreehandEditDrop.REJECTED || drop == FreehandEditDrop.CONTEXT_REJECTED, "bad {{user}}" in text)
        }
        val roleplay = listOf(reply(bash("a"))).withFreehandEdit(FreehandEditDrop.TIMEOUT).notes(PromptRegistry.ROLEPLAY_ZH, usage = false)
        assertEquals("我对 transcript.json 的修改没有生效，因为同一次回复里有命令超时。上下文沿用了修改前的版本。",
            (roleplay.single().getTools().single().output.last() as UIMessagePart.Text).text)
    }

    @Test fun usageNeverInventsAWindowOrASize() {
        val history = listOf(reply(bash("a"))).withFreehandContextTokens() + UIMessage.user("next")
        val known = history.notes(PromptRegistry.ORIGINAL_ZH)
        val sentence = "[上下文用量] 截至你上一次回复，上下文共 42 token，模型窗口上限 1000 token。"
        assertEquals(sentence, (known.first().getTools().single().output.last() as UIMessagePart.Text).text)
        assertEquals("next\n\n$sentence", known.last().toText())
        assertEquals("next\n\n[上下文用量] 截至你上一次回复，上下文共 42 token。", history.notes(PromptRegistry.ORIGINAL_ZH, window = null).last().toText())
        assertEquals(history, history.notes(PromptRegistry.ORIGINAL_ZH, usage = false))

        val unreported = listOf(reply(bash("a"), tokens = null)).withFreehandContextTokens() + UIMessage.user("next")
        assertEquals(unreported, unreported.notes(PromptRegistry.ORIGINAL_ZH))
    }

    @Test fun onlyTheUsersOwnMessagesCarryUsage() {
        val picture = UIMessagePart.Image("file:///picture.png")
        val synthetic = UIMessage.user("inserted").copy(isSynthetic = true)
        val history = listOf(UIMessage.user("first"), reply(UIMessagePart.Text("a")), UIMessage(role = MessageRole.USER, parts = listOf(picture)),
            UIMessage.user("follow-up"), reply(UIMessagePart.Text("b")), synthetic)
        val sent = history.notes(PromptRegistry.ORIGINAL_EN)
        assertEquals(listOf(0, 1, 3, 4, 5), sent.indices.filter { sent[it] == history[it] })
        assertEquals(picture, sent[2].parts.first())
        assertFalse(sent[2].toText().isBlank())
    }
}

package me.rerere.rikkihub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.withProviderWireToolRenames
import me.rerere.rikkihub.data.ai.tools.unavailableWorkspaceToolSlice
import me.rerere.rikkihub.data.ai.tools.buildToolBindings
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.Model
import me.rerere.ai.core.Tool
import me.rerere.ai.core.MessageRole
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 默认模板下生成循环写的文字必须与旧字面量逐字节相同；非默认模板下内置工具的英文报错被换成模板文字。 */
class GenerationTextsTest {
    private val json = Json
    private val default = PromptTexts.ORIGINAL_EN
    private val data = PromptRegistry.data
    private fun texts(id: String, user: String = "Mika") = PromptTexts.of(data.builtins.getValue(id), data, user)

    private fun error(parts: List<UIMessagePart>) =
        json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject.getValue("error").jsonPrimitive.content

    @Test
    fun `default texts equal the legacy literals`() {
        assertEquals(
            "Tool 'x' not found; it was not executed. Call one of the available tools by its exact name, one call per operation.",
            error(toolNotFoundParts(json, "x", listOf("a"))),
        )
        assertEquals("Tool 'x' is unavailable (why); it was not executed.", error(unavailableToolParts(json, "why", "x")))
        assertEquals(
            "Tool 'x' was cancelled while in flight; the call may have partially executed (IllegalStateException: boom)",
            error(scopeCancelledToolParts(json, "x", IllegalStateException("boom"))),
        )
        assertEquals(
            "Tool 'x' was cancelled while in flight; the call may have partially executed (IllegalStateException: null)",
            error(scopeCancelledToolParts(json, "x", IllegalStateException())),
        )
        val invalid = json.parseToJsonElement((invalidToolArgumentsParts(json, "x", IllegalArgumentException("bad")).single() as UIMessagePart.Text).text).jsonObject
        assertEquals(
            "Arguments for tool 'x' are not a single valid JSON object (bad). The tool was not executed. Arguments must be exactly one " +
                "JSON object matching the tool's parameter schema; to perform several operations, make a separate tool call for each.",
            invalid.getValue("message").jsonPrimitive.content,
        )
        assertEquals(EMPTY_TOOL_OUTPUT, default.text("result.f09"))
        assertEquals(PARALLEL_TOOL_CALLS_PROMPT, default.text("prompt.f10"))
        assertEquals(PARALLEL_SUBAGENTS_PROMPT, default.text("prompt.f27"))
        assertEquals("Tool execution denied by user. Reason: no", default.text("result.f01", "reason" to "no"))
        assertEquals("No reason provided", default.text("fragment.f28.no_reason"))
    }

    @Test
    fun `the unexpected failure shell keeps the class and the stack by default`() {
        val failure = IllegalStateException("boom")
        val text = toolFailureText(default, failure, emptyMap(), builtinTool = true, maxStackChars = 1536)
        assertEquals("[java.lang.IllegalStateException] boom\n" + failure.stackTraceToString().take(1536), text)
        val withoutMessage = toolFailureText(default, IllegalStateException(), emptyMap(), builtinTool = false, maxStackChars = 10)
        assertTrue(withoutMessage, withoutMessage.startsWith("[java.lang.IllegalStateException] null\n"))
    }

    @Test
    fun `other templates translate known messages and wrap the rest without a stack`() {
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        assertEquals("我漏写 path 了，补上再来。", toolFailureText(roleplay, IllegalArgumentException("path is required"), emptyMap(), true, 1536))
        val wrapped = toolFailureText(roleplay, IllegalStateException("weird"), emptyMap(), true, 1536)
        assertEquals("工具执行失败：weird", wrapped)
        assertEquals("工具执行失败：IllegalStateException", toolFailureText(roleplay, IllegalStateException(), emptyMap(), true, 1536))
        // 不是内置工具（MCP 等）：不翻译，只套外壳
        assertEquals("工具执行失败：path is required", toolFailureText(roleplay, IllegalArgumentException("path is required"), emptyMap(), false, 1536))
    }

    @Test
    fun `the tool call's own arguments can fill the translation`() {
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        val message = "old_text was not found, even with whitespace-tolerant matching; read the file again and copy old_text exactly from its current content"
        val vars = toolArgumentsAsVars(json, """{"path":"/workspace/a.md","old_text":"x","count":3}""")
        assertEquals("/workspace/a.md", vars["path"])
        assertEquals("3", vars["count"])
        val out = roleplay.translate(message, vars)
        assertTrue(out, out!!.contains("/workspace/a.md"))
    }

    private fun localize(texts: PromptTexts, toolId: String, vararg outputs: String) =
        localizeToolOutput(json, texts, emptyMap(), outputs.map { UIMessagePart.Text(it) }, toolId)
            .map { (it as UIMessagePart.Text).text }

    private fun field(text: String, name: String) = json.parseToJsonElement(text).jsonObject.getValue(name).jsonPrimitive.content

    @Test
    fun `only the error field of a returned object is the app's own sentence`() {
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        val out = localize(
            roleplay, BuiltinToolIds.MEMORY_WRITE,
            """{"error":"path is required","message":"path is required","content":"path is required","count":2}""",
        ).single()
        assertEquals("我漏写 path 了，补上再来。", field(out, "error"))
        // 其它字段是数据，即使恰好等于某条报错也不动
        assertEquals("path is required", field(out, "message"))
        assertEquals("path is required", field(out, "content"))
        assertEquals("2", field(out, "count"))
        // 图表工具的 message 是应用写的
        val chart = localize(roleplay, BuiltinToolIds.CHART_DISPLAY, """{"success":true,"message":"Chart displayed to the user."}""").single()
        assertFalse(chart, "Chart displayed" in chart)
        val untouched = """{"hello":"world"}"""
        assertEquals(untouched, localize(roleplay, BuiltinToolIds.MEMORY_WRITE, untouched).single())
    }

    @Test
    fun `tools that hand back raw data are never rewritten`() {
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        val data = """{"error":"path is required","message":"Consent is required"}"""
        for (toolId in listOf(BuiltinToolIds.USE_SKILL, BuiltinToolIds.EVAL_JAVASCRIPT, BuiltinToolIds.BASH, BuiltinToolIds.PSEUDO_READ)) {
            assertEquals(toolId, listOf(data, "path is required"), localize(roleplay, toolId, data, "path is required"))
        }
        // 纯文本只有编辑器的结果会翻译
        assertEquals("path is required", localize(roleplay, BuiltinToolIds.MEMORY_WRITE, "path is required").single())
        val edited = localize(roleplay, BuiltinToolIds.STR_REPLACE_EDITOR, "The file /a.md has been edited successfully.").single()
        assertTrue(edited, "/a.md" in edited && "edited successfully" !in edited)
    }

    @Test
    fun `the scrape tool's own binary receipt is translated and page text is not`() {
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        val receipt = "Binary or unsupported content type: application/zip (12 bytes skipped)"
        val output = """{"urls":[{"url":"a","content":"$receipt"},{"url":"b","content":"path is required"},{"url":"c","content":"see: $receipt"}]}"""
        val urls = json.parseToJsonElement(localize(roleplay, BuiltinToolIds.SCRAPE_WEB, output).single())
            .jsonObject.getValue("urls").jsonArray.map { it.jsonObject }
        assertEquals("二进制或不支持的内容类型：application/zip（已跳过 12 字节）", urls[0].getValue("content").jsonPrimitive.content)
        assertEquals("a", urls[0].getValue("url").jsonPrimitive.content)
        // 网页正文是数据：像别的报错、或只是包含这句话，都不动
        assertEquals("path is required", urls[1].getValue("content").jsonPrimitive.content)
        assertEquals("see: $receipt", urls[2].getValue("content").jsonPrimitive.content)
        assertEquals(listOf(output), localize(default, BuiltinToolIds.SCRAPE_WEB, output))
        assertEquals(listOf(output), localize(roleplay, BuiltinToolIds.SEARCH_WEB, output))
    }

    @Test
    fun `an ordinary sentence is not mistaken for a missing parameter`() {
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        assertNull(roleplay.translate("Consent is required"))
        assertNull(roleplay.translate("An API key is required"))
        assertTrue(roleplay.translate("old_text is required")!!.contains("old_text"))
    }

    @Test
    fun `the shipped default never touches tool output`() {
        val parts = listOf(UIMessagePart.Text("path is required"), UIMessagePart.Text("""{"error":"path is required"}"""))
        assertEquals(parts, localizeToolOutput(json, default, emptyMap(), parts, BuiltinToolIds.STR_REPLACE_EDITOR))
        assertNull(default.translate("path is required"))
    }

    @Test
    fun `roleplay texts for the generic results fill their data`() {
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        val denied = roleplay.text("result.f01", "reason" to "不想")
        assertTrue(denied, denied.startsWith("Mika"))
        assertFalse(denied, "{{" in denied)
        assertTrue(error(toolNotFoundParts(json, "foo", listOf("a"), roleplay)).contains("foo"))
        assertTrue(error(unavailableToolParts(json, "NOPE", "foo", roleplay)).contains("NOPE"))
    }

    @Test
    fun `a subagent child slice carries the template into its generation loop`() {
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        val child = unavailableWorkspaceToolSlice("ws", emptyMap(), toolRunner = null, texts = roleplay).toChatToolSnapshot()
        assertEquals(roleplay, child.texts)
        assertEquals(roleplay, child.globalTexts)
    }

    @Test
    fun `renaming a reserved tool also renames the references the template wrote`() {
        fun snapshot(texts: PromptTexts): ChatToolSnapshot {
            val tools = listOf(
                Tool(name = BuiltinToolIds.BASH, description = "run", execute = { emptyList() }),
                Tool(name = "other", description = "Use `bash` first.", systemPrompt = { _, _ -> "`bash` runs commands" }, execute = { emptyList() }),
            )
            return ChatToolSnapshot(tools = tools, bindings = buildToolBindings(tools), texts = texts)
        }
        fun other(texts: PromptTexts) = snapshot(texts).withProviderWireToolRenames(ProviderSetting.Devin(), emptyMap()).tools[1]

        val renamed = other(texts(PromptRegistry.ROLEPLAY_ZH))
        assertEquals("Use `rikki_bash` first.", renamed.description)
        assertEquals("`rikki_bash` runs commands", renamed.systemPrompt(Model(), emptyList()))
        // 出厂默认保持原有行为
        assertEquals("Use `bash` first.", other(default).description)
    }

    @Test
    fun `an interrupted tool call is closed in the run's template`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("on it"), UIMessagePart.Tool(toolCallId = "c1", toolName = "memory_write", input = "{}")),
        )
        val settled = message.settleInterruptedAttempt(0, null, json, texts(PromptRegistry.ROLEPLAY_ZH))!!
        val output = (settled.parts.filterIsInstance<UIMessagePart.Tool>().single().output.single() as UIMessagePart.Text).text
        val plain = message.settleInterruptedAttempt(0, null, json)!!
        val plainOutput = (plain.parts.filterIsInstance<UIMessagePart.Tool>().single().output.single() as UIMessagePart.Text).text
        assertTrue(output, output != plainOutput)
    }
}

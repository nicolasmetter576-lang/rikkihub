package me.rerere.rikkihub.data.ai.prompts

import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTemplate
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BookPromptLanguage
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.applyBuiltinOverride
import me.rerere.rikkihub.data.ai.tools.interpolateToolText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolTemplateTextsTest {
    private val data = PromptRegistry.data
    private val original = data.builtins.getValue(PromptRegistry.ORIGINAL_EN).entries

    private fun texts(id: String, user: String = "Mika", names: (String) -> String? = { it }) =
        PromptTexts.of(data.builtins.getValue(id), data, user, names)

    private fun tool(name: String, system: String = "") = Tool(
        name = name, description = "ignored", parameters = { null }, systemPrompt = { _, _ -> system }, execute = { emptyList() },
    )

    // ---- the shipped default must equal the code defaults, byte for byte ----

    @Test
    fun `original-en reproduces every catalog default exactly`() {
        val problems = ArrayList<String>()
        for (spec in BuiltinToolCatalog.all) {
            val id = if (spec.id in setOf("book_contents", "book_read", "book_search", "book_update")) "book_en.${spec.id}" else spec.id
            original["tool.$id.description"]?.let { if (it != spec.defaultDescription) problems += "${spec.id} description differs" }
            original["tool.${spec.id}.system_prompt"]?.let { if (it != spec.defaultSystemPrompt) problems += "${spec.id} system prompt differs" }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `every spec text that reaches the model has a key`() {
        val missing = ArrayList<String>()
        for (spec in BuiltinToolCatalog.all) {
            // A system prompt that is not a tool (the reminders, the board's sessions) only shows its description in settings.
            val helpOnly = (spec.variantOf ?: spec.id).endsWith("reminder") || (!spec.isTool && spec.variantOf == null)
            val id = if (spec.id in setOf("book_contents", "book_read", "book_search", "book_update")) "book_en.${spec.id}" else spec.id
            if (!helpOnly && "tool.$id.description" !in original) missing += "${spec.id}.description"
            if (!spec.defaultSystemPrompt.isNullOrEmpty() && "tool.${spec.id}.system_prompt" !in original) missing += "${spec.id}.system_prompt"
        }
        assertTrue(missing.joinToString("\n"), missing.isEmpty())
    }

    @Test
    fun `keys and tool references name real catalog entries`() {
        val problems = ArrayList<String>()
        val toolRef = Regex("""\{\{tool:([^}]+)}}""")
        for (id in PromptRegistry.BUILTIN_IDS) {
            for ((key, text) in data.builtins.getValue(id).entries) {
                if (key.startsWith("tool.")) {
                    val spec = key.removePrefix("tool.").substringBeforeLast('.')
                    // 英文作品工具用基础规格，没有 book_en 变体规格，但有 book_en 键
                    val known = BuiltinToolCatalog[spec] ?: BuiltinToolCatalog[spec.removePrefix("book_en.")]
                    if (known == null) problems += "$id/$key has no spec"
                }
                toolRef.findAll(text).forEach { m ->
                    if (BuiltinToolCatalog[m.groupValues[1]]?.isTool != true) problems += "$id/$key references unknown tool ${m.groupValues[1]}"
                }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    // ---- the override funnel ----

    @Test
    fun `the default template gives the same text as the legacy interpolation`() {
        val placeholders = mapOf("cwd_clause" to " Defaults to 'src'.", "today" to "2026-12-04")
        for (spec in BuiltinToolCatalog.all.filter { it.isTool }) {
            val out = tool(spec.id).copy(description = spec.defaultDescription).applyBuiltinOverride(emptyMap(), placeholders)
            assertEquals(spec.id, interpolateToolText(spec.defaultDescription, placeholders), out.description)
        }
    }

    @Test
    fun `a user override still wins over the template`() {
        val overrides = mapOf(
            BuiltinToolIds.WORKSPACE_SHELL to ToolOverride(description = "mine {{cwd_clause}}", systemPrompt = "my prompt"),
        )
        val out = tool(BuiltinToolIds.WORKSPACE_SHELL).applyBuiltinOverride(
            overrides, mapOf("cwd_clause" to "X"), texts = texts(PromptRegistry.ROLEPLAY_ZH),
        )
        assertEquals("mine X", out.description)
        assertEquals("my prompt", out.systemPrompt(Model(), emptyList()))
    }

    @Test
    fun `the roleplay template changes the description and fills the data`() {
        val placeholders = mapOf("cwd_clause" to " Defaults to 'src'.")
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        val out = tool(BuiltinToolIds.WORKSPACE_SHELL).applyBuiltinOverride(emptyMap(), placeholders, texts = roleplay)
        assertEquals(roleplay.text("tool.workspace_shell.description", placeholders), out.description)
        assertTrue(out.description.startsWith("我可以"))
        assertTrue(out.description, " Defaults to 'src'." in out.description)
        assertFalse(out.description, "{{" in out.description)
    }

    @Test
    fun `tool references follow a renamed tool`() {
        val renamed = texts(PromptRegistry.ROLEPLAY_ZH) { id -> if (id == BuiltinToolIds.USE_SKILL) "load_skill" else null }
        val out = tool(BuiltinToolIds.USE_SKILL, system = "own").applyBuiltinOverride(
            mapOf(BuiltinToolIds.USE_SKILL to ToolOverride(name = "load_skill")),
            mapOf("skills" to "<skills/>"),
            texts = renamed,
        )
        val system = out.systemPrompt(Model(), emptyList())
        assertTrue(system, "load_skill" in system)
        assertTrue(system, "<skills/>" in system)
        assertFalse(system, "{{" in system)
    }

    @Test
    fun `a system prompt appears only when the tool itself provides one`() {
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        val provides = tool(BuiltinToolIds.PSEUDO_READ, system = "own").applyBuiltinOverride(
            emptyMap(), mapOf("read_tool" to "read", "write_tool" to "write"), texts = roleplay,
        )
        assertEquals(
            roleplay.text("tool.read.system_prompt", mapOf("read_tool" to "read", "write_tool" to "write")),
            provides.systemPrompt(Model(), emptyList()),
        )
        // subagent 的默认系统提示从来不发：工具自己不给，模板里有也不发
        val silent = tool(BuiltinToolIds.SUBAGENT).applyBuiltinOverride(emptyMap(), texts = roleplay)
        assertEquals("", silent.systemPrompt(Model(), emptyList()))
    }

    @Test
    fun `book variants read their own keys`() {
        val roleplay = texts(PromptRegistry.ROLEPLAY_ZH)
        val out = tool(BuiltinToolIds.BOOK_READ).applyBuiltinOverride(emptyMap(), promptLanguage = BookPromptLanguage.ZH, texts = roleplay)
        assertEquals(roleplay.text("tool.book_zh.book_read.description"), out.description)
        val english = tool(BuiltinToolIds.BOOK_READ).applyBuiltinOverride(emptyMap(), promptLanguage = BookPromptLanguage.EN, texts = roleplay)
        assertEquals(roleplay.text("tool.book_en.book_read.description"), english.description)
        assertTrue(english.description, english.description.startsWith("I can"))
    }

    @Test
    fun `a custom template overrides single entries and falls back for the rest`() {
        val custom = PromptTemplate("mine", "mine", base = PromptRegistry.ROLEPLAY_ZH, entries = mapOf("tool.get_time_info.description" to "my time tool"))
        val texts = PromptTexts.of(custom, data, "Mika")
        assertEquals("my time tool", tool(BuiltinToolIds.GET_TIME_INFO).applyBuiltinOverride(emptyMap(), texts = texts).description)
        assertEquals(
            texts.text("tool.clipboard_tool.description"),
            tool(BuiltinToolIds.CLIPBOARD).applyBuiltinOverride(emptyMap(), texts = texts).description,
        )
        assertTrue("Mika" in texts.text("tool.clipboard_tool.description"))
    }
}

package me.rerere.rikkihub.web.routes

import me.rerere.common.prompt.ImportReport
import me.rerere.common.prompt.PromptParseResult
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTemplate
import me.rerere.common.prompt.PromptTemplateCodec
import me.rerere.rikkihub.data.ai.prompts.promptImportState
import me.rerere.rikkihub.data.ai.prompts.promptKnownToolNames
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.NotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** `/api/prompt-templates` 的投影与提交纯函数。 */
class PromptTemplateRoutesTest {
    private val mine = PromptTemplate("mine", "Mine", base = PromptRegistry.ROLEPLAY_ZH, entries = mapOf("a.b" to "x"))
    private val assistant = Assistant(promptTemplateId = "mine")
    private val settings = Settings(promptTemplates = listOf(mine), promptTemplateId = "mine", assistants = listOf(assistant))

    private inline fun <reified T : Exception> assertThrows(block: () -> Unit) {
        try {
            block()
            fail("expected ${T::class.simpleName}")
        } catch (expected: Exception) {
            assertTrue(expected.toString(), expected is T)
        }
    }

    @Test
    fun `the projection lists built-ins first and counts where each template is used`() {
        val dto = projectPromptTemplates(settings)
        assertEquals(PromptRegistry.BUILTIN_IDS + "mine", dto.templates.map { it.id })
        assertEquals("mine", dto.selected)
        val custom = dto.templates.last()
        assertFalse(custom.builtin)
        assertEquals(PromptRegistry.ROLEPLAY_ZH, custom.base)
        assertEquals(2, custom.usedBy) // 全局选择加一个助手
        assertEquals(listOf("mine"), dto.assistants.map { it.promptTemplateId })
        assertTrue(dto.templates.take(4).all { it.builtin && it.usedBy == 0 })
    }

    @Test
    fun `a full assistant save sets and clears the template only when the key is sent`() {
        val latest = Assistant(promptTemplateId = "mine")
        fun apply(incoming: String?, keys: Set<String>) =
            withPromptTemplateChoice(latest.copy(name = "merged"), Assistant(promptTemplateId = incoming), latest, keys).promptTemplateId
        assertEquals(PromptRegistry.ROLEPLAY_EN, apply(PromptRegistry.ROLEPLAY_EN, setOf("promptTemplateId")))
        assertEquals(null, apply(null, setOf("promptTemplateId")))
        assertEquals("mine", apply(null, setOf("name")))
    }

    @Test
    fun `selecting needs a known template`() {
        assertEquals(PromptRegistry.ORIGINAL_ZH, selectPromptTemplate(settings, PromptRegistry.ORIGINAL_ZH).promptTemplateId)
        assertEquals("mine", selectPromptTemplate(Settings(promptTemplates = listOf(mine)), "mine").promptTemplateId)
        assertThrows<BadRequestException> { selectPromptTemplate(settings, "nope") }
    }

    @Test
    fun `deleting only removes custom templates and leaves the references to fall back`() {
        val after = deletePromptTemplate(settings, "mine")
        assertTrue(after.promptTemplates.isEmpty())
        assertEquals("mine", after.promptTemplateId)
        assertEquals("mine", after.assistants.single().promptTemplateId)
        assertThrows<BadRequestException> { deletePromptTemplate(settings, PromptRegistry.ORIGINAL_EN) }
        assertThrows<NotFoundException> { deletePromptTemplate(settings, "nope") }
    }

    private fun import(settings: Settings, template: PromptTemplate, mode: String) =
        importPromptTemplate(settings, template, mode, settings.promptImportState(template.id))

    @Test
    fun `the selected assistant can use a coordination description imported from the web`() {
        val data = PromptRegistry.data
        val key = "tool.coordinate.description"
        val edited = mine.copy(entries = mapOf(key to "Check the other tasks."))
        val exported = PromptTemplateCodec.export(edited, data, full = false)
        val parsed = PromptTemplateCodec.parse(exported, data, promptKnownToolNames) as PromptParseResult.Ok
        assertTrue(parsed.report.dropped.isEmpty())
        val updated = import(settings, parsed.template, "overwrite").copy(promptTemplateId = PromptRegistry.ORIGINAL_EN)
        assertEquals("Check the other tasks.", updated.promptTexts(assistant).text(key))
        assertEquals(data.builtins.getValue(PromptRegistry.ORIGINAL_EN).entries.getValue(key), updated.promptTexts().text(key))
    }

    @Test
    fun `import modes follow the id conflict`() {
        val incoming = PromptTemplate("mine", "Newer", entries = mapOf("a.b" to "y"))
        val fresh = PromptTemplate("other", "Other")

        assertEquals(listOf("mine", "other"), import(settings, fresh, "add").promptTemplates.map { it.id })
        assertThrows<ConflictException> { import(settings, incoming, "add") }

        val overwritten = import(settings, incoming, "overwrite").promptTemplates
        assertEquals(listOf("Newer"), overwritten.map { it.name })
        assertThrows<ConflictException> { import(settings, fresh, "overwrite") }

        val saved = import(settings, incoming, "save_new").promptTemplates
        assertEquals(listOf("mine", "mine-2"), saved.map { it.id })
        assertEquals(listOf("Mine", "Newer"), saved.map { it.name })
        assertThrows<BadRequestException> { import(settings, incoming, "merge") }
    }

    @Test
    fun `a commit is refused when the state moved since the preview`() {
        val incoming = PromptTemplate("mine", "Newer")
        val previewed = settings.promptImportState("mine")
        // 预览之后又有一个助手选了它
        val moved = settings.copy(assistants = settings.assistants + Assistant(promptTemplateId = "mine"))
        assertThrows<ConflictException> { importPromptTemplate(moved, incoming, "overwrite", previewed) }
        assertThrows<ConflictException> { importPromptTemplate(settings, incoming, "overwrite", null) }
    }

    @Test
    fun `saving as new never lands on an id something still points to`() {
        // 全局选择悬空指向 mine-2：另存不能分到它，否则新内容立刻全局生效
        val dangling = settings.copy(promptTemplateId = "mine-2")
        val saved = import(dangling, PromptTemplate("mine", "Newer"), "save_new")
        assertEquals(listOf("mine", "mine-3"), saved.promptTemplates.map { it.id })
    }

    @Test
    fun `the preview reports a conflict and the places that would change`() {
        val preview = previewPromptTemplateImport(settings, mine, ImportReport(emptyList(), emptyList()))
        assertTrue(preview.exists)
        assertEquals(2, preview.affected)
        assertEquals(1, preview.entries)
        val unused = previewPromptTemplateImport(settings, PromptTemplate("free", "Free"), ImportReport(emptyList(), emptyList()))
        assertFalse(unused.exists)
        assertEquals(0, unused.affected)
    }
}

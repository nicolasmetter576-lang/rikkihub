package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.CompressionTemplate
import me.rerere.rikkihub.data.ai.CompressionTemplates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CompressionTemplateUndoTest {
    private val templates = listOf("a", "b", "c").map { CompressionTemplate(it, it.uppercase(), "## $it") }
    private val config = CompressionConfig(customTemplates = templates, templateId = "b")
    private val removed = templates[1]

    @Test
    fun `undo puts the default template back where it was`() {
        val deleted = config.removeTemplate(removed)
        assertEquals(listOf(templates[0], templates[2]), deleted.customTemplates)
        assertEquals(CompressionTemplates.GENERAL, deleted.templateId)
        assertEquals(config, deleted.restoreTemplate(removed, 1, wasDefault = true))
    }

    @Test
    fun `undo keeps a default chosen after the deletion`() {
        val chosen = config.removeTemplate(removed).copy(templateId = "c")
        val restored = chosen.restoreTemplate(removed, 1, wasDefault = true)
        assertEquals(templates, restored.customTemplates)
        assertEquals("c", restored.templateId)
    }

    @Test
    fun `undo of an unused template never makes it the default`() {
        val general = config.copy(templateId = CompressionTemplates.GENERAL)
        assertEquals(general, general.removeTemplate(removed).restoreTemplate(removed, 1, wasDefault = false))
    }

    @Test
    fun `undo still works after other templates changed`() {
        val shorter = config.removeTemplate(removed).copy(customTemplates = emptyList())
        assertEquals(listOf(removed), shorter.restoreTemplate(removed, 1, wasDefault = false).customTemplates)
        val once = config.removeTemplate(removed).restoreTemplate(removed, 1, wasDefault = true)
        assertEquals(once, once.restoreTemplate(removed, 1, wasDefault = true))
    }

    @Test
    fun `undo refuses to exceed the limit and deletion refuses a changed template`() {
        val full = CompressionConfig(
            customTemplates = List(CompressionConfig.MAX_CUSTOM_TEMPLATES) { CompressionTemplate("t$it", "T", "p") },
        )
        assertThrows(SettingItemEdit.Full::class.java) { full.restoreTemplate(removed, 0, wasDefault = true) }
        assertThrows(SettingItemEdit.Changed::class.java) { config.removeTemplate(removed.copy(prompt = "edited elsewhere")) }
    }
}

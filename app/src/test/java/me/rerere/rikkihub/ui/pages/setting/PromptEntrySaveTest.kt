package me.rerere.rikkihub.ui.pages.setting

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTemplate
import me.rerere.common.prompt.PromptTemplateCodec
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.mutation.MutationRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class PromptEntrySaveTest {
    private val key = "tool.calendar_create.description"
    private val stock = PromptRegistry.data.builtins.getValue(PromptRegistry.ORIGINAL_ZH).entries.getValue(key)
    private val root: File = Files.createTempDirectory("prompt-entry-").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before fun main() = Dispatchers.setMain(Dispatchers.Default)

    @After fun cleanup() {
        Dispatchers.resetMain()
        scope.cancel()
        root.deleteRecursively()
    }

    private fun template(vararg entries: Pair<String, String>) =
        PromptTemplate(id = "t-one", name = "One", base = PromptRegistry.ORIGINAL_ZH, entries = mapOf(*entries))

    private fun settings(template: PromptTemplate) = Settings(promptTemplates = listOf(template, template.copy(id = "t-two")))

    private fun Settings.entry(id: String = "t-one") = promptTemplates.first { it.id == id }.entries[key]

    @Test fun `saving writes only the edited template`() {
        val saved = settings(template()).withPromptEntry("t-one", key, opened = null, text = "mine\n")
        assertEquals("mine\n", saved.entry())
        assertNull(saved.entry("t-two"))
    }

    @Test fun `saving the stock text goes back to following the base template`() {
        val saved = settings(template(key to "mine")).withPromptEntry("t-one", key, opened = "mine", text = stock)
        assertFalse(key in saved.promptTemplates.first().entries)
    }

    @Test fun `an entry changed elsewhere is not overwritten`() {
        for ((opened, now) in listOf(null to "theirs", "old" to "theirs")) {
            assertThrows(SettingItemEdit.Changed::class.java) {
                settings(template(key to now)).withPromptEntry("t-one", key, opened, "mine")
            }
        }
        assertThrows("removed override", SettingItemEdit.Changed::class.java) {
            settings(template()).withPromptEntry("t-one", key, "old", "mine")
        }
    }

    @Test fun `the same edit made elsewhere is not a conflict`() {
        assertEquals("mine", settings(template(key to "mine")).withPromptEntry("t-one", key, "old", "mine").entry())
    }

    @Test fun `a change to another entry is kept`() {
        val other = "tool.calendar_query.description"
        val saved = settings(template(other to "theirs")).withPromptEntry("t-one", key, null, "mine")
        assertEquals(mapOf(other to "theirs", key to "mine"), saved.promptTemplates.first().entries)
    }

    @Test fun `a deleted template is reported instead of silently dropping the text`() {
        assertThrows(SettingItemEdit.Changed::class.java) {
            settings(template()).withPromptEntry("t-gone", key, null, "mine")
        }
    }

    @Test fun `size limits agree with the storage check at every boundary`() {
        fun size(template: PromptTemplate, text: String, others: List<PromptTemplate>) {
            val next = template.copy(entries = template.entries + (key to text))
            val rejected = PromptTemplateCodec.check(listOf(next) + others, PromptRegistry.data) != null
            val shown = promptEntryOversize(template, key, text, others.sumOf(PromptTemplateCodec::sizeOf))
            assertEquals("${text.length} chars", rejected, shown != null)
        }
        // 三字节的汉字：按字节算，不按字数算
        val entryLimit = PromptTemplateCodec.MAX_ENTRY_BYTES / 3
        size(template(), "字".repeat(entryLimit), emptyList())
        size(template(), "字".repeat(entryLimit + 1), emptyList())

        val filled = template(*(1..4).map { "filler$it" to "a".repeat(if (it == 4) 60_000 else 65_000) }.toTypedArray())
        val room = PromptTemplateCodec.MAX_TEMPLATE_BYTES - PromptTemplateCodec.sizeOf(filled) - key.length
        size(filled, "a".repeat(room), emptyList())
        size(filled, "a".repeat(room + 1), emptyList())
        assertEquals(
            R.string.prompt_tpl_entry_template_too_large,
            promptEntryOversize(filled, key, "a".repeat(room + 1), 0)?.message,
        )

        val used = PromptTemplateCodec.MAX_TOTAL_BYTES - PromptTemplateCodec.sizeOf(template()) - key.length
        assertNull(promptEntryOversize(template(), key, "a".repeat(100), used - 100))
        assertEquals(
            R.string.prompt_tpl_entry_total_too_large,
            promptEntryOversize(template(), key, "a".repeat(101), used - 100)?.message,
        )
    }

    @Test fun `going back to the stock text is never blocked by its own size`() {
        val full = template(key to "a".repeat(60_000))
        assertNull(promptEntryOversize(full, key, null, PromptTemplateCodec.MAX_TOTAL_BYTES - 2_000))
    }

    @Test fun `a storage failure keeps the editor open with its reason, then a retry saves`() = runBlocking {
        val real = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(root, "settings.preferences_pb") })
        var full = false
        val store = SettingsStore.forTesting(
            object : DataStore<Preferences> {
                override val data = real.data
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                    if (full) throw IOException("ENOSPC")
                    return real.updateData(transform)
                }
            },
            MutationRuntime(File(root, "mutation"), File(root, "restore.marker")),
            scope,
        )
        store.update { it.copy(promptTemplates = listOf(template())) }
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val mcp = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, McpManager::class.java) as McpManager
        val vm = SettingVM(store, mcp, AppScope())
        val edit = SettingItemEdit(key, isNew = false, epoch = store.settingsEpoch())
        var closed = false
        suspend fun save() {
            vm.commitItem(edit, { closed = true }) { it.withPromptEntry("t-one", key, null, "mine") }
            withTimeout(10_000) { while (edit.saving) delay(10) }
        }

        full = true
        save()
        assertEquals(R.string.settings_write_storage_failed, edit.error)
        assertFalse(closed)

        full = false
        save()
        withTimeout(10_000) { while (!closed) delay(10) }
        assertNull(edit.error)
        assertEquals("mine", store.settingsSnapshot().entry())
    }
}

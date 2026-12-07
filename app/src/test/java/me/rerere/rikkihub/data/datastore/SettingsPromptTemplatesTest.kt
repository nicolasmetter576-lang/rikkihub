package me.rerere.rikkihub.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTemplate
import me.rerere.rikkihub.data.ai.prompts.promptTemplateFor
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.projectSettingsForWeb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SettingsPromptTemplatesTest {
    private val key = stringPreferencesKey("prompt_templates")

    private class Fixture(val root: File, val scope: CoroutineScope) {
        val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(root, "settings.preferences_pb") })
        fun store() = SettingsStore.forTesting(dataStore, MutationRuntime(File(root, "runtime"), File(root, "restore.marker")), scope)
    }

    private suspend fun fixture(block: suspend (Fixture) -> Unit) {
        val root = Files.createTempDirectory("settings-prompt-templates-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try { block(Fixture(root, scope)) } finally { scope.cancel(); root.deleteRecursively() }
    }

    private val mine = PromptTemplate("mine", "Mine", base = PromptRegistry.ROLEPLAY_ZH, entries = mapOf("some.key" to "x"))

    @Test fun customTemplatesPersistAndUnrelatedEditsReuseThem() = runBlocking<Unit> {
        fixture { f ->
            val store = f.store()
            store.update { it.copy(promptTemplates = listOf(mine), promptTemplateId = "mine") }
            val first = store.settingsSnapshot()
            assertEquals(listOf(mine), first.promptTemplates)
            assertEquals("mine", first.promptTemplateId)

            store.update { it.copy(titlePrompt = "changed") }
            val second = store.settingsSnapshot()
            assertSame("模板没变，应复用解码过的实例", first.promptTemplates[0], second.promptTemplates[0])

            // 重新打开同一个文件，数据还在
            val reopened = f.store().settingsSnapshot()
            assertEquals(listOf(mine), reopened.promptTemplates)
        }
    }

    @Test fun wholeSnapshotSavesKeepTemplatesTheyDidNotChange() = runBlocking<Unit> {
        fixture { f ->
            val store = f.store()
            store.update { it.copy(promptTemplates = listOf(mine), promptTemplateId = "mine") }

            // 整份快照保存（字段 CAS 合并）只改无关字段：模板必须原样保留
            val stale = store.settingsSnapshot()
            store.update { it.copy(titlePrompt = "someone else") }
            store.update(stale.copy(developerMode = true))
            val after = store.settingsSnapshot()
            assertEquals(listOf(mine), after.promptTemplates)
            assertEquals("mine", after.promptTemplateId)
            assertEquals("someone else", after.titlePrompt)
            assertTrue(after.developerMode)

            // 快照里改了模板时，按改动合并
            val base = store.settingsSnapshot()
            store.update(base.copy(promptTemplates = base.promptTemplates + PromptTemplate("second", "Second")))
            assertEquals(listOf("mine", "second"), store.settingsSnapshot().promptTemplates.map { it.id })
        }
    }

    @Test fun invalidWritesAreRejectedAndLeaveTheStoreUntouched() = runBlocking<Unit> {
        fixture { f ->
            val store = f.store()
            store.update { it.copy(promptTemplates = listOf(mine)) }
            val bad = listOf(
                listOf(mine, mine.copy(name = "dup")),
                listOf(PromptTemplate(PromptRegistry.ORIGINAL_EN, "reserved")),
                listOf(mine.copy(id = "Bad Id")),
                listOf(mine.copy(base = "custom")),
            )
            for (templates in bad) {
                val result = runCatching { store.update { it.copy(promptTemplates = templates) } }
                assertTrue("should reject $templates", result.isFailure)
            }
            assertEquals(listOf(mine), store.settingsSnapshot().promptTemplates)
        }
    }

    @Test fun startupDropsBrokenTemplatesAndWritesTheCleanListBack() = runBlocking<Unit> {
        fixture { f ->
            val raw = JsonArray(
                listOf(
                    JsonObject(mapOf("id" to JsonPrimitive("good"), "name" to JsonPrimitive("Good"))),
                    JsonPrimitive("garbage"),
                    JsonObject(mapOf("id" to JsonPrimitive("Bad Id"), "name" to JsonPrimitive("x"))),
                    JsonObject(mapOf("id" to JsonPrimitive("good"), "name" to JsonPrimitive("dup"))),
                ),
            ).toString()
            f.dataStore.edit { it[key] = raw }

            val store = f.store()
            assertEquals(listOf("good"), store.settingsSnapshot().promptTemplates.map { it.id })
            val persisted = f.dataStore.data.first()[key]!!
            assertEquals(1, JsonInstant.parseToJsonElement(persisted).jsonArray.size)
        }
    }

    @Test fun anUnreadableTemplateStringDoesNotBlockTheSettings() = runBlocking<Unit> {
        fixture { f ->
            f.dataStore.edit { it[key] = "{ not json" }
            val settings = f.store().settingsSnapshot()
            assertEquals(emptyList<PromptTemplate>(), settings.promptTemplates)
        }
    }

    @Test fun settingsWrittenByOlderVersionsStillDecode() {
        val old = JsonInstant.encodeToJsonElement(Settings.serializer(), Settings()).jsonObject
            .let { JsonObject(it - "promptTemplates" - "promptTemplateId") }
        val decoded = JsonInstant.decodeFromJsonElement(Settings.serializer(), old)
        assertEquals(emptyList<PromptTemplate>(), decoded.promptTemplates)
        assertEquals(PromptRegistry.ORIGINAL_EN, decoded.promptTemplateId)

        val assistantJson = JsonInstant.encodeToJsonElement(Assistant.serializer(), Assistant()).jsonObject
        assertEquals(null, JsonInstant.decodeFromJsonElement(Assistant.serializer(), JsonObject(assistantJson - "promptTemplateId")).promptTemplateId)
    }

    @Test fun templateResolutionFollowsAssistantThenGlobalThenOriginal() {
        val settings = Settings(promptTemplates = listOf(mine), promptTemplateId = "mine")
        assertEquals("mine", settings.promptTemplateFor(null).id)
        assertEquals("mine", settings.promptTemplateFor(Assistant()).id)
        assertEquals(PromptRegistry.ROLEPLAY_EN, settings.promptTemplateFor(Assistant(promptTemplateId = PromptRegistry.ROLEPLAY_EN)).id)
        // 助手引用的模板已被删除：跟随全局；全局的也找不到：原版·英
        assertEquals("mine", settings.promptTemplateFor(Assistant(promptTemplateId = "deleted")).id)
        assertEquals(PromptRegistry.ORIGINAL_EN, Settings(promptTemplateId = "deleted").promptTemplateFor(null).id)
    }

    @Test fun ledgerTracksTemplatesAndTheSelection() {
        val objects = settingsObjects(Settings(promptTemplates = listOf(mine), promptTemplateId = "mine"))
        assertTrue("promptTemplate:mine" in objects)
        assertEquals("mine", objects["setting:promptTemplateId"])
        assertTrue("promptTemplates" in settingsCollections(Settings()))
    }

    @Test fun webSnapshotsDoNotCarryTemplateBodies() {
        val projected = projectSettingsForWeb(Settings(promptTemplates = listOf(mine), promptTemplateId = "mine"))
        assertEquals(0, projected["promptTemplates"]?.jsonArray?.size ?: 0)
        assertEquals("mine", (projected["promptTemplateId"] as JsonPrimitive).content)
    }
}

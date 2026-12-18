package me.rerere.rikkihub.data.freehand

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tavern.TurnPreparation
import me.rerere.rikkihub.data.ai.tavern.TurnRequest
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.createWorkspaceToolSnapshot
import me.rerere.rikkihub.data.ai.tools.forSubagent
import me.rerere.rikkihub.data.ai.tools.withProviderWireToolRenames
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.*
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.prompt.PromptMarkers
import me.rerere.tavern.worldinfo.WorldInfoEntry
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class FreehandTurnTest {
    private val runtime = TavernRuntime()
    private val messages = listOf(UIMessage.user("bash\n\u0060\u0060\u0060sh\necho test\n\u0060\u0060\u0060"))
    private val assistant = Assistant(name = "A", promptPreset = AssistantPresets.withSystemPrompt("Hello {{user}}"), tavernMode = true)
    private val own = FreehandPrompts.render("/.freehand/transcript.json", "bash")

    @After fun close() = runtime.close()

    private suspend fun prepare(actor: Assistant, settings: Settings = Settings(), override: String? = null) =
        TurnPreparation(runtime).prepare(TurnRequest(
            assistant = actor, settings = settings, model = Model(), conversationId = null, metadata = JsonObject(emptyMap()),
            conversationLibraryEntryIds = emptySet(), conversationLorebookIds = emptySet(),
            customSystemPrompt = override, messages = messages, userName = "U", charName = "A", freehandMode = true,
        ))

    @Test fun assistantOrderOverrideAndPromptPurity() = runBlocking {
        val preset = assistant.promptPreset.withEntryAdded(
            PromptEntry(identifier = "extra", name = "entry", role = PromptRole.SYSTEM,
                content = "second", systemPrompt = false, marker = false),
            PromptMarkers.RIKKIHUB_CONTEXT,
        )
        val actor = assistant.copy(promptPreset = preset, allowConversationSystemPrompt = true)
        val prepared = prepare(actor, override = "  ")
        val first = prepared.build(messages, own)
        assertEquals("Hello U\nsecond\n$own", first.first().toText())
        assertEquals(first.first().toText(), prepared.build(messages, own).first().toText())
        assertSame(messages.single(), first.last())
        assertEquals("override U\n$own", prepare(actor, override = "override {{user}}").build(messages, own).first().toText())
        assertEquals(own, prepare(assistant.copy(promptPreset = AssistantPresets.withSystemPrompt(""), tavernMode = false))
            .build(messages, own).first().toText())
    }

    @Test fun pausedSourcesDoNotEvaluateMacros() = runBlocking {
        val poison = "{{setglobalvar::leak::yes}}LEAK"
        val book = Lorebook(name = "book", entries = listOf(WorldInfoEntry(uid = 9, constant = true, content = poison)))
        val id = Uuid.random()
        val library = PromptEntry(identifier = id.toString(), content = poison, name = "lib")
        val settings = Settings(tavern = TavernSettings(personaDescription = poison),
            lorebooks = listOf(book), promptLibrary = listOf(library))
        val turn = prepare(assistant.copy(lorebookIds = setOf(book.id), libraryEntryIds = setOf(id)), settings)
        assertTrue(turn.activations.isEmpty())
        assertFalse(turn.globalVariablesChanged)
        assertEquals("Hello U\n$own", turn.build(messages, own).first().toText())
    }

    @Test fun disabledMarkerFailsBeforeSending() {
        val bad = assistant.copy(promptPreset = assistant.promptPreset.withEntryEnabled(PromptMarkers.RIKKIHUB_CONTEXT, false))
        val error = assertThrows(IllegalStateException::class.java) { runBlocking { prepare(bad) } }
        assertTrue(error.message!!.contains("RikkiHub Context"))
    }

    @Test fun schemaAndRenamesUseTheSameWireName() {
        val workspace = WorkspaceEntity(id = "w", name = "local", root = "ws", createdAt = 1, updatedAt = 2,
            freehand = true, shellStatus = WorkspaceShellStatus.READY.name)
        for ((override, expected) in listOf(null to "rikki_bash", "run" to "run")) {
            val overrides = override?.let { mapOf("bash" to ToolOverride(name = it)) }.orEmpty()
            val slice = createWorkspaceToolSnapshot(workspace, null, loadWorkspace = { workspace }, overrides = overrides)
            val child = slice.forSubagent(preset = null, allowWrites = false)
            assertTrue(child.tools.isEmpty())
            assertNull(child.wirePolicy.allowedSingleClientTool)
            child.wirePolicy.enforceChatCompletionsBody(JsonObject(emptyMap()))
            val snapshot = ChatToolSnapshot(slice.tools, slice.tools.associateBy { it.name }, wirePolicy = slice.wirePolicy)
                .withProviderWireToolRenames(ProviderSetting.Devin(), overrides)
            val tool = snapshot.tools.single()
            assertEquals(expected, tool.name)
            assertEquals(expected, snapshot.wirePolicy?.allowedSingleClientTool)
            assertEquals(false, (tool.parameters() as InputSchema.Obj).additionalProperties)
            val rendered = FreehandPrompts.render("/.freehand/transcript.json", tool.name)
            assertEquals(13, rendered.lines().size)
            assertTrue(rendered.contains("你可以使用的工具是 $expected。"))
            assertTrue(rendered.contains("""{"type": "image", "path": "图片路径"}"""))
            assertFalse(rendered.contains("统计"))
        }
    }
}

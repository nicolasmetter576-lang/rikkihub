package me.rerere.rikkihub.ui.pages.assistant.detail

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tavern.TurnPreparation
import me.rerere.rikkihub.data.ai.tavern.TurnRequest
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.EntryPlacement
import me.rerere.rikkihub.data.model.withEntryAdded
import me.rerere.rikkihub.data.model.withEntryEnabled
import me.rerere.rikkihub.data.model.withEntryMovedTo
import me.rerere.rikkihub.data.model.withEntryRemoved
import me.rerere.rikkihub.data.model.withEntryUpdated
import me.rerere.rikkihub.data.model.withOptions
import me.rerere.rikkihub.data.model.withPlacement
import me.rerere.tavern.core.FixedTavernClock
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.macro.MacroEngine
import me.rerere.tavern.macro.MacroEnv
import me.rerere.tavern.macro.MacroEnvNames
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.prompt.PromptMarkers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantPromptWorkbenchTest {
    private fun entry(id: String, role: PromptRole? = PromptRole.SYSTEM, content: String = id) =
        PromptEntry(identifier = id, name = "Title $id", role = role, content = content, marker = false, systemPrompt = false)

    private val base = AssistantPresets.withSystemPrompt("First")
    private val mixed = base.withEntryAdded(entry("disabled")).withEntryEnabled("disabled", false)
        .withEntryAdded(entry("user", PromptRole.USER))
        .withEntryAdded(entry("depth").withPlacement(EntryPlacement.IN_CHAT, depth = 2))
        .withEntryAdded(entry("after"), beforeIdentifier = PromptMarkers.JAILBREAK)
        .withEntryUpdated(PromptMarkers.JAILBREAK) { it.copy(content = "{{user}}") }

    @Test fun plainLayoutHidesAuxiliaryEntriesAndKeepsRelativeEntriesInSendOrder() {
        val assistant = Assistant(promptPreset = mixed.withEntryMovedTo("user", "main"))
        assertEquals(listOf("user", "main", "disabled", "depth", "after"), assistant.visiblePromptEntries().map { it.identifier })
        assertEquals(listOf("user", "main", "after"), assistant.mergedSheetEntries().map { it.identifier })
    }

    @Test fun tavernSheetEndsAtHistoryEvenWhenHistoryIsDisabledOrMoved() {
        val assistant = Assistant(tavernMode = true, promptPreset = mixed)
        assertEquals(mixed.layout().entries, assistant.visiblePromptEntries())
        assertEquals(listOf("main", "user"), assistant.mergedSheetEntries().map { it.identifier })
        val early = mixed.withEntryMovedTo("chatHistory", "user").withEntryEnabled("chatHistory", false)
        assertEquals(listOf("main"), assistant.copy(promptPreset = early).mergedSheetEntries().map { it.identifier })
        val late = early.withEntryMovedTo("chatHistory", "jailbreak")
        assertEquals(listOf("main", "user", "after"), assistant.copy(promptPreset = late).mergedSheetEntries().map { it.identifier })
    }

    @Test fun missingHistoryIncludesAllPlainRelativeEntriesButNoAuxiliaryPrompts() {
        val preset = mixed.withEntryAdded(entry("nsfw")).withEntryAdded(entry("enhanceDefinitions"))
        val noHistory = preset.copy(prompts = preset.prompts.filterNot { it.identifier == PromptMarkers.CHAT_HISTORY })
        val assistant = Assistant(promptPreset = noHistory, tavernMode = true)
        assertEquals(listOf("main", "user", "after"), assistant.mergedSheetEntries().map { it.identifier })
    }

    @Test fun disabledAndDepthOnlyLayoutsHaveNoSheetSegments() {
        val preset = base.withEntryEnabled("main", false).withEntryAdded(entry("deep").withPlacement(EntryPlacement.IN_CHAT))
        assertTrue(Assistant(promptPreset = preset).mergedSheetEntries().isEmpty())
        assertTrue(Assistant(promptPreset = preset, tavernMode = true).mergedSheetEntries().isEmpty())
    }

    @Test fun plainSystemTextHasNoPreviewEvenWithMultipleEntriesAndMissingRole() {
        assertFalse(Assistant(promptPreset = base).needsPromptPreview())
        val preset = base.withEntryAdded(entry("second")).withEntryAdded(entry("default", role = null))
            .withEntryUpdated("jailbreak") { it.copy(content = "{{date}}") }
        assertFalse(Assistant(promptPreset = preset, messageTemplate = "  {{ message }}\n").needsPromptPreview())
    }

    @Test fun tavernModeAlwaysOffersPreview() {
        assertTrue(Assistant(tavernMode = true, promptPreset = base.withEntryEnabled("main", false)).needsPromptPreview())
    }

    @Test fun nonSystemRolesAndDepthOnlyTriggerPreviewWhenEnabled() {
        val cases = listOf(
            entry("user", PromptRole.USER),
            entry("bot", PromptRole.ASSISTANT),
            entry("deep").withPlacement(EntryPlacement.IN_CHAT),
        )
        cases.forEach { entry ->
            val preset = base.withEntryAdded(entry)
            assertTrue(entry.identifier, Assistant(promptPreset = preset).needsPromptPreview())
            assertFalse(entry.identifier, Assistant(promptPreset = preset.withEntryEnabled(entry.identifier, false)).needsPromptPreview())
        }
    }

    @Test fun onlyEnabledSingleLineMacroSyntaxTriggersPreview() {
        for (value in listOf("{{date}}", "Hello {{ user }}", "{{unknown::x}}")) {
            val preset = AssistantPresets.withSystemPrompt(value)
            assertTrue(value, Assistant(promptPreset = preset).needsPromptPreview())
            assertFalse(value, Assistant(promptPreset = preset.withEntryEnabled("main", false)).needsPromptPreview())
        }
        for (value in listOf("{{}}", "{{a\nb}}", "{{a\rb}}", "{{user}", "{user}", "{{bad{nest}}")) {
            assertFalse(value, Assistant(promptPreset = AssistantPresets.withSystemPrompt(value)).needsPromptPreview())
        }
    }

    @Test fun customTemplateOrPresetMessagesIndependentlyEnablePreview() {
        assertTrue(Assistant(messageTemplate = "[{{ role }}] {{ message }}").needsPromptPreview())
        assertTrue(Assistant(presetMessages = listOf(UIMessage.assistant("Hello"))).needsPromptPreview())
    }

    @Test fun draftsReflectTypingImmediatelyAndCommitOnlyTheLastEditOnTheLatestPreset() {
        var saved = Assistant(promptPreset = base.withEntryAdded(entry("extra")))
        var writes = 0
        val drafts = PromptDrafts { change ->
            writes++
            saved = change(saved)
        }
        drafts.edit(saved.visiblePromptEntries().first(), "intermediate")
        drafts.edit(saved.visiblePromptEntries().first(), "{{date}}")
        val visible = drafts.overlay(saved.visiblePromptEntries())
        assertEquals("{{date}}", visible.first().content)
        assertTrue(saved.needsPromptPreview(visible))
        assertEquals(0, writes)
        saved = saved.copy(allowConversationSystemPrompt = true, promptPreset = saved.promptPreset.withEntryMovedTo("extra", "main"))
        drafts.sync(saved.promptPreset)
        drafts.commit("main")
        drafts.commit("main")
        assertEquals(1, writes)
        assertTrue(saved.allowConversationSystemPrompt)
        assertEquals(listOf("extra", "{{date}}"), saved.visiblePromptEntries().map { it.content })
        drafts.sync(saved.promptPreset)
        saved = saved.copy(promptPreset = saved.promptPreset.withEntryUpdated("main") { it.copy(content = "external") })
        assertEquals("external", drafts.overlay(saved.visiblePromptEntries()).last().content)
    }

    @Test fun revertingBeforeDebounceDoesNotMaskExternalEditsOrWriteThePreset() {
        val assistant = Assistant(promptPreset = base)
        val drafts = PromptDrafts { error("Unchanged text must not be written") }
        drafts.edit(assistant.visiblePromptEntries().single(), "First!")
        drafts.edit(drafts.overlay(assistant.visiblePromptEntries()).single(), "First")
        drafts.commit("main")
        val external = base.withEntryUpdated("main") { it.copy(content = "external") }
        drafts.sync(external)
        assertEquals("external", drafts.overlay(assistant.copy(promptPreset = external).visiblePromptEntries()).single().content)
    }

    @Test fun draftCanRevertToOriginalWhileAnEarlierWriteIsInFlight() {
        var saved = Assistant(promptPreset = base)
        val drafts = PromptDrafts { saved = it(saved) }
        drafts.edit(saved.visiblePromptEntries().single(), "First!")
        drafts.commit("main")
        drafts.edit(saved.visiblePromptEntries().single(), "First")
        drafts.sync(saved.promptPreset)
        drafts.commit("main")
        assertEquals("First", saved.visiblePromptEntries().single().content)
    }

    @Test fun earlierAcknowledgementCannotDiscardNewerDraftAndDeletionCannotResurrectIt() {
        var saved = Assistant(promptPreset = base.withEntryAdded(entry("extra")))
        val drafts = PromptDrafts { saved = it(saved) }
        drafts.edit(saved.visiblePromptEntries().first(), "A")
        drafts.commit("main")
        drafts.edit(saved.visiblePromptEntries().first(), "AB")
        drafts.sync(saved.promptPreset)
        drafts.edit(saved.visiblePromptEntries().last(), "new")
        drafts.commit("extra")
        assertEquals(listOf("AB", "new"), drafts.overlay(saved.visiblePromptEntries()).map { it.content })
        drafts.commit("main")
        assertEquals(listOf("AB", "new"), saved.visiblePromptEntries().map { it.content })
        drafts.edit(saved.visiblePromptEntries().last(), "removed")
        saved = saved.copy(promptPreset = saved.promptPreset.withEntryRemoved("extra"))
        drafts.sync(saved.promptPreset)
        drafts.commit("extra")
        assertEquals(listOf("main"), saved.visiblePromptEntries().map { it.identifier })
    }

    @Test fun sheetEditPreservesAllMetadataAndTurnPreparationSendsOnlyRawBodies() = runBlocking {
        val original = base.withEntryAdded(entry("second", content = "old"))
            .withEntryAdded(entry("disabled", content = "omit")).withEntryEnabled("disabled", false)
            .withEntryAdded(entry("last", content = "Last"))
            .withEntryUpdated("jailbreak") { it.copy(content = "hidden") }
            .withEntryEnabled("jailbreak", false)
            .withOptions { it.copy(squashSystemMessages = true) }
        val raw = "  Second\n\nline two  "
        var edited = Assistant(promptPreset = original)
        val drafts = PromptDrafts { edited = it(edited) }
        drafts.edit(edited.mergedSheetEntries()[1], raw)
        drafts.commit("second")
        val expected = original.copy(prompts = original.prompts.map { if (it.identifier == "second") it.copy(content = raw) else it })
        assertEquals(expected, edited.promptPreset)
        assertEquals(expected.toJson(), edited.promptPreset.toJson())

        val messages = listOf(UIMessage.user("Question"))
        TavernRuntime().use { runtime ->
            for (tavernMode in listOf(false, true)) {
                val request = TurnRequest(
                    assistant = edited.copy(tavernMode = tavernMode),
                    settings = Settings(), model = Model(modelId = "model"), conversationId = null,
                    metadata = JsonObject(emptyMap()), conversationLibraryEntryIds = emptySet(),
                    conversationLorebookIds = emptySet(), customSystemPrompt = null,
                    messages = messages, userName = "Alice", charName = "Bot",
                )
                val sent = TurnPreparation(runtime).prepare(request).build(messages, "")
                assertEquals("tavernMode=$tavernMode", listOf(MessageRole.SYSTEM, MessageRole.USER), sent.map { it.role })
                assertEquals("tavernMode=$tavernMode", "First\n$raw\nLast", sent.first().toText())
                assertEquals("Question", sent.last().toText())
            }
        }
    }

    @Test fun previewSquashesAdjacentSystemBodiesWithoutChangingThePreset() {
        val preset = base.withEntryAdded(entry("second")).withEntryAdded(entry("user", PromptRole.USER))
            .withEntryAdded(entry("last")).withOptions { it.copy(squashSystemMessages = false) }
        val plain = Assistant(promptPreset = preset)
        assertEquals(listOf("First\nsecond", "user", "last"), plain.promptPreviewEntries().map { it.content })
        val full = plain.copy(tavernMode = true)
        assertEquals(listOf("First", "second", "user", "last"), full.promptPreviewEntries().filter { it.marker != true }.take(4).map { it.content })
        val squash = full.copy(promptPreset = preset.withOptions { it.copy(squashSystemMessages = true) })
        assertEquals("First\nsecond", squash.promptPreviewEntries().first { it.identifier == "main" }.content)
        assertEquals("First", squash.mergedSheetEntries().first().content)
    }

    @Test fun previewShowsOnlyEnabledSlotsAndPlacesDepthEntriesByHistoryAndOrder() {
        val preset = mixed.withEntryAdded(entry("zero").withPlacement(EntryPlacement.IN_CHAT, depth = 0))
            .withEntryAdded(entry("earlier").withPlacement(EntryPlacement.IN_CHAT, depth = 2, order = 5))
            .withEntryEnabled("worldInfoBefore", false)
        val blocks = Assistant(tavernMode = true, promptPreset = preset).promptPreviewEntries()
        assertFalse(blocks.any { it.identifier == "disabled" || it.identifier == "worldInfoBefore" })
        assertEquals(listOf("earlier", "depth", "chatHistory", "zero", "after", "jailbreak"), blocks.takeLast(6).map { it.identifier })
        assertTrue(blocks.first { it.identifier == "chatHistory" }.marker == true)
    }

    @Test fun previewEvaluatesOnlyReadOnlyMacrosAtOneInstant() {
        val env = MacroEnv(
            content = "", names = MacroEnvNames.solo("Alice", "Bot"), model = "model-id",
            clock = FixedTavernClock(0),
        )
        val raw = "{{date}}|{{time}}|{{datetime}}|{{weekday}}|{{isodate}}|{{isotime}}|{{model}}|{{ USER }}|{{char}}|{{setvar::x::1}}|{{other}}"
        assertEquals(
            "January 1, 1970|12:00 AM|January 1, 1970 12:00 AM|Thursday|1970-01-01|00:00|model-id|Alice|Bot|{{setvar::x::1}}|{{other}}",
            previewMacros(raw, MacroEngine(), env),
        )
    }
}

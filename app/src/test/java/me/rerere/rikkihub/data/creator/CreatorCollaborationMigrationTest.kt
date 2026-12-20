package me.rerere.rikkihub.data.creator

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.creator.runtime.CreatorCommandDecoder
import me.rerere.rikkihub.data.creator.session.CreatorOperation
import me.rerere.rikkihub.data.management.adapters.SettingsAction
import me.rerere.rikkihub.data.management.adapters.SettingsDomainCommand
import me.rerere.rikkihub.data.management.adapters.conversation.ConversationManagementCommand
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.data.mutation.ConversationCommandApplier
import me.rerere.rikkihub.data.mutation.ConversationCommandContext
import me.rerere.rikkihub.data.mutation.ConversationHostIds
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CreatorCollaborationMigrationTest {
    private val owner = Assistant(collaboration = CollaborationConfig(
        mode = CollaborationMode.TRINE, enabledSpecialistIds = emptySet(), companionSubagents = false,
    ))
    private val conversation = Conversation(assistantId = owner.id, messageNodes = emptyList())

    private fun apply(current: Conversation, patch: String): Conversation {
        val operation = CreatorOperation("CONVERSATION", current.id.toString(), "SetCollaboration",
            JsonObject(mapOf("config" to JsonInstant.parseToJsonElement(patch))))
        val decoded = CreatorCommandDecoder.decode(operation) as ConversationManagementCommand
        return ConversationCommandApplier.apply(current, decoded.command, ConversationHostIds(),
            ConversationCommandContext(setOf(owner.id), emptySet(), emptySet(), emptySet())).conversation
    }

    @Test
    fun editsOnlyTheChosenPreferenceAndUndoKeepsLaterOverrides() {
        val after = apply(conversation, """{"autoFollow":false}""")
        val actual = after.resolveCollaboration(owner, null)
        assertEquals(CollaborationMode.TRINE, actual.mode)
        assertEquals(emptySet<String>(), actual.enabledSpecialistIds)
        assertFalse(actual.companionSubagents)
        assertFalse(actual.autoFollow)
        assertEquals(setOf("autoFollow"), after.collaborationOverride?.overrideFields)
        val later = apply(after, """{"autoContinue":true}""")
        val delta = ConfigurationDelta.between(
            JsonInstant.encodeToJsonElement(conversation), JsonInstant.encodeToJsonElement(after),
        )
        val restored = delta.restore(JsonInstant.encodeToJsonElement(later), confirmed = false)
        val change = JsonInstant.decodeFromJsonElement(Conversation.serializer(), restored)
        val live = change.resolveCollaboration(owner, null)
        assertTrue(live.autoContinue)
        assertTrue(live.autoFollow)
        assertEquals(setOf("autoContinue"), change.collaborationOverride?.overrideFields)
        assertNull(apply(later, "null").collaborationOverride)
    }

    @Test
    fun previousFullSettingsKeepExplicitSelectionsAndOldRequestStillDecodes() {
        val complete = CollaborationConfig(mode = CollaborationMode.FUSION, enabledSpecialistIds = emptySet())
        val current = conversation.copy(collaborationOverride = complete)
        val updated = apply(current, """{"instructions":"short"}""")
        assertEquals(complete.copy(instructions = "short"), updated.collaborationOverride)
        val previous = JsonInstant.encodeToJsonElement(complete).jsonObject - "overrideFields"
        val old = apply(conversation, JsonObject(previous).toString()).resolveCollaboration(owner, null)
        assertEquals(CollaborationMode.FUSION, old.mode)
        assertEquals(emptySet<String>(), old.enabledSpecialistIds)
        val restore = ConfigurationDelta.between(JsonNull, JsonInstant.encodeToJsonElement(updated.collaborationOverride), "collaboration")
        assertEquals(JsonNull, restore.restore(JsonInstant.encodeToJsonElement(updated.collaborationOverride), confirmed = false))
    }

    @Test
    fun assistantPatchPreservesPinnedEmptySelection() {
        val decoded = CreatorCommandDecoder.decode(CreatorOperation(
            "ASSISTANT", owner.id.toString(), "SetCollaboration",
            JsonInstant.parseToJsonElement("""{"config":{"autoContinue":true}}""").jsonObject,
        )) as SettingsDomainCommand
        val action = decoded.action as SettingsAction.SetCollaboration
        val edited = requireNotNull(action.config).patch(owner.collaboration, action.editFields)
        assertEquals(owner.collaboration!!.copy(autoContinue = true), edited)
    }
}

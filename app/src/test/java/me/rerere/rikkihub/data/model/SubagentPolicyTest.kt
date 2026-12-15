package me.rerere.rikkihub.data.model

import me.rerere.rikkihub.data.ai.tools.SpecialistCapability
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentPolicyTest {
    private val owner = Assistant()
    private val chat = Conversation(assistantId = owner.id, messageNodes = emptyList())

    @Test
    fun trineNeverGivesTheChatADirectDelegationTool() {
        val permissive = owner.copy(subagents = SubagentPolicy(genericToolEnabled = true, enabled = true))
        for (aware in listOf(true, false)) {
            val scoped = chat.copy(collaborationOverride = CollaborationConfig(CollaborationMode.TRINE, mainAware = aware))
            assertFalse(scoped.canDispatchSubagents(permissive))
            assertFalse(scoped.allowsGenericSubagent(permissive))
            assertTrue(scoped.specialistDispatch(permissive))
        }
    }

    @Test
    fun genericToolIsIndependentOfModeAndExpertOverrides() {
        for (mode in CollaborationMode.entries) {
            val scoped = chat.copy(
                collaborationOverride = CollaborationConfig(mode),
                subagents = SubagentPolicy(specialistOverrides = mapOf(mode to false)),
            )
            assertFalse(scoped.specialistDispatch(owner))
            assertEquals(mode != CollaborationMode.TRINE, scoped.allowsGenericSubagent(owner))
            val disabled = owner.copy(subagents = SubagentPolicy(genericToolEnabled = false))
            assertFalse(scoped.allowsGenericSubagent(disabled))
            assertTrue(chat.copy(collaborationOverride = CollaborationConfig(mode)).specialistDispatch(disabled))
        }
    }

    @Test
    fun oldModeAndConversationDenialsSurviveUntilAnExplicitToolChoice() {
        val legacy = JsonInstant.decodeFromString<SubagentPolicy>(
            """{"modes":{"FUSION":{"enabled":false},"TRINE":{"generic":true}}}"""
        )
        val role = owner.copy(subagents = legacy)
        for (mode in CollaborationMode.entries) {
            val scoped = chat.copy(collaborationOverride = CollaborationConfig(mode))
            assertFalse(scoped.allowsGenericSubagent(role))
            val restricted = scoped.copy(subagents = legacy)
            assertFalse(restricted.allowsGenericSubagent(owner))
            assertEquals(mode != CollaborationMode.TRINE, restricted.allowsGenericSubagent(role.copy(subagents = legacy.copy(genericToolEnabled = true))))
        }
        assertFalse(chat.allowsGenericSubagent(owner.copy(subagents = SubagentPolicy(generic = false))))
    }

    @Test
    fun oldDefaultsOnlyInheritWebAndExternalTools() {
        val defaults = JsonInstant.decodeFromString<GenericSubagentDefaults>("""{"allowContext":true}""")
        assertEquals(setOf(SpecialistCapability.WEB_AND_EXTERNAL), defaults.capabilities)
        val offline = defaults.copy(webSearch = false, webRead = false, externalRead = false)
        assertTrue(offline.capabilities.isEmpty())
        assertEquals(setOf(SpecialistCapability.MEMORY_WRITE), offline.copy(memoryWrite = true).capabilities)
        assertEquals(setOf(SpecialistCapability.MEMORY_READ), offline.copy(memoryRead = true).capabilities)
    }
}

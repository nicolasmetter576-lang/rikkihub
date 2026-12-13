package me.rerere.rikkihub.ui.hooks

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import kotlin.uuid.Uuid

class AssistantSwitchTest {
    @Test
    fun switchResumesEvenWhenStartupCreatesNewChat() = runBlocking {
        val recent = Uuid.random()
        val preferences = mapOf(
            "create_new_conversation_on_start" to true,
            "create_new_conversation_on_assistant_switch" to false,
        )
        assertEquals(recent, assistantSwitchTarget({ key, default -> preferences[key] ?: default }) { recent })
    }

    @Test
    fun switchDefaultsToNewChatRegardlessOfStartup() = runBlocking {
        val first = assistantSwitchTarget({ key, default ->
            if (key == "create_new_conversation_on_start") false else default
        }) { error("Should not read history") }
        assertNotEquals(first, assistantSwitchTarget({ _, _ -> false }) { null })
    }
}

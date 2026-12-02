package me.rerere.rikkihub.ui.floating.assistive

import me.rerere.rikkihub.service.AssistiveChatActivity
import me.rerere.rikkihub.ui.floating.assistive.AssistiveChatTargetTracker.TrackingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AssistiveChatTargetTrackerTest {
    private val a = Uuid.random()
    private val b = Uuid.random()

    @Test fun coldStartHasNoForegroundOrChatTarget() {
        val state = TrackingState()
        assertFalse(state.foreground)
        assertNull(state.withActivity(AssistiveChatActivity()).target)
    }

    @Test fun foregroundChatWinsAndAnAlreadyRunningBackgroundChatCanTakeOver() {
        val active = AssistiveChatActivity(generating = setOf(b))
        val state = TrackingState(foreground = true, currentChat = a).withActivity(active)
        assertEquals(a, state.target)
        assertEquals(b, state.copy(foreground = false).withActivity(active).target)
    }

    @Test fun completedTargetStaysAndNewGenerationCanTakeOver() {
        val state = TrackingState().withActivity(AssistiveChatActivity(generating = setOf(a)))
            .withActivity(AssistiveChatActivity())
        assertEquals(a, state.target)
        assertEquals(b, state.withActivity(AssistiveChatActivity(generating = setOf(b))).target)
    }

    @Test fun approvalAndOpenPanelKeepTheirTargetsWhenAnotherChatStarts() {
        val first = TrackingState().withActivity(AssistiveChatActivity(generating = setOf(a)))
        val both = AssistiveChatActivity(generating = setOf(b), awaitingApproval = setOf(a))
        assertEquals(a, first.withActivity(both).target)
        assertEquals(a, first.copy(panelOpen = true).withActivity(AssistiveChatActivity(generating = setOf(b))).target)
    }

    @Test fun stripCanBeVisibleWithTheBallOnlyWhileBackgroundTargetIsGenerating() {
        assertTrue(shouldShowAssistiveStrip(foreground = false, expanded = false, enabled = true, generating = true))
        assertFalse(shouldShowAssistiveStrip(foreground = true, expanded = false, enabled = true, generating = true))
        assertFalse(shouldShowAssistiveStrip(foreground = false, expanded = true, enabled = true, generating = true))
        assertFalse(shouldShowAssistiveStrip(foreground = false, expanded = false, enabled = true, generating = false))
        assertFalse(shouldShowAssistiveStrip(foreground = false, expanded = false, enabled = false, generating = true))
    }
}

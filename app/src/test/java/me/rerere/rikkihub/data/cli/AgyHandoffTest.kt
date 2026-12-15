package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyHandoffTest {
    private val end = AcpPromptResult("end_turn", null)
    private val stop = """{"terminationReason":"TERMINAL_CUSTOM_HOOK","fullyIdle":true,"continuationActive":false}"""
    private fun AgyHandoff.event(type: String, position: Long, body: String, idle: Boolean = true) =
        hook(type, Json.parseToJsonElement(body).jsonObject, position, idle)

    private fun ready() = AgyHandoff().apply {
        event("PreInvocation", 1, """{"invocationNum":0}""")
        event("PreToolUse", 2, """{"toolCall":{"id":"a"}}""")
        event("PreToolUse", 3, """{"toolCall":{"id":"b"}}""")
        waitCommitted()
        event("PostToolUse", 4, """{"toolCall":{"id":"a"}}""")
    }

    @Test
    fun beforeNextInferenceDrainsTheBatchAndRequiresBothAcknowledgements() = runTest {
        val handoff = ready()
        handoff.event("PostToolUse", 5, """{"toolCall":{"id":"b"}}""")
        assertTrue(handoff.event("PreInvocation", 6, """{"invocationNum":1}"""))
        val early = async(start = CoroutineStart.UNDISPATCHED) { handoff.finish(end, true) }
        assertFalse(early.isCompleted)
        handoff.event("Stop", 7, stop)
        assertTrue(early.await().parked)
        assertFalse(handoff.event("PreInvocation", 8, """{"invocationNum":2}"""))
    }

    @Test
    fun unaccountedApprovalOrMissingHookLeavesWorkUncertain() = runTest {
        val busy = ready()
        assertFalse(busy.event("PreInvocation", 6, """{"invocationNum":1}"""))
        busy.event("Stop", 7, stop)
        assertTrue(busy.finish(end, true).handoffUncertain)
        assertFalse(AgyHandoff().finish(end, true).parked)
    }

    @Test
    fun staleOrContinuingStopsDoNotSettleAnotherAttempt() = runTest {
        for ((position, body) in listOf(2L to stop, 7L to stop.replace("false", "true"), 7L to "{}")) {
            val handoff = ready()
            handoff.event("PostToolUse", 5, """{"toolCall":{"id":"b"}}""")
            assertTrue(handoff.event("PreInvocation", 6, """{"invocationNum":1}"""))
            handoff.event("Stop", position, body)
            assertTrue(body, handoff.finish(end, true).handoffUncertain)
            assertFalse(handoff.finish(end.copy(stopReason = "cancelled"), true).parked)
        }
    }

    @Test
    fun explicitEndIsRequiredEvenAfterIdleStop() = runTest {
        val handoff = ready()
        handoff.event("PostToolUse", 5, """{"toolCall":{"id":"b"}}""")
        handoff.event("PreInvocation", 6, """{"invocationNum":1}""")
        handoff.event("Stop", 7, stop)
        assertTrue(handoff.finish(end.copy(hasExplicitStopReason = false), true).handoffUncertain)
    }
}

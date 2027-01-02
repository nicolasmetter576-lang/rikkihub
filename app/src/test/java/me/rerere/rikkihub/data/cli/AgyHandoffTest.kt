package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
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

    @Test
    fun objectErrorsInPostToolUseAndStopInvalidateHandoffWhileNullAndEmptyPass() = runTest {
        // Object error in PostToolUse must fail handoff
        val postErr = ready()
        postErr.event("PostToolUse", 5, """{"toolCall":{"id":"b"},"error":{"code":1}}""")
        assertFalse(postErr.event("PreInvocation", 6, """{"invocationNum":1}"""))
        postErr.event("Stop", 7, stop)
        val postRes = postErr.finish(end, true)
        assertFalse(postRes.parked)
        assertTrue(postRes.handoffUncertain)

        // Object error in Stop must fail handoff
        val stopErr = ready()
        stopErr.event("PostToolUse", 5, """{"toolCall":{"id":"b"},"error":""}""")
        assertTrue(stopErr.event("PreInvocation", 6, """{"invocationNum":1}"""))
        stopErr.event(
            "Stop",
            7,
            """{"terminationReason":"TERMINAL_CUSTOM_HOOK","fullyIdle":true,"continuationActive":false,"error":{"code":1}}""",
        )
        val stopRes = stopErr.finish(end, true)
        assertFalse(stopRes.parked)
        assertTrue(stopRes.handoffUncertain)

        // JsonNull error in PostToolUse & Stop still succeeds
        val nullErr = ready()
        nullErr.event("PostToolUse", 5, """{"toolCall":{"id":"b"},"error":null}""")
        assertTrue(nullErr.event("PreInvocation", 6, """{"invocationNum":1}"""))
        nullErr.event(
            "Stop",
            7,
            """{"terminationReason":"TERMINAL_CUSTOM_HOOK","fullyIdle":true,"continuationActive":false,"error":null}""",
        )
        assertTrue(nullErr.finish(end, true).parked)
    }

    @Test
    fun nonCompleteAgyEndPreventsParkingAndRevokesFreehandPromptInBridge() = runTest {
        for (kind in listOf(
            AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER,
            AcpPromptResult.AgyEnd.Kind.OUTPUT_LIMIT,
            AcpPromptResult.AgyEnd.Kind.INTERNAL_ERROR,
            AcpPromptResult.AgyEnd.Kind.INCOMPLETE,
        )) {
            val handoff = ready()
            handoff.event("PostToolUse", 5, """{"toolCall":{"id":"b"}}""")
            assertTrue(handoff.event("PreInvocation", 6, """{"invocationNum":1}"""))
            handoff.event("Stop", 7, stop)
            val failedEnd = end.copy(agyEnd = AcpPromptResult.AgyEnd(kind))
            val finished = handoff.finish(failedEnd, true)
            assertFalse(kind.name, finished.parked)
            assertTrue(kind.name, finished.handoffUncertain)
            assertEquals(kind, finished.agyEnd?.kind)
        }

        // AcpLocalBridge.finishPrompt revokes FreehandPrompt on non-COMPLETE AgyEnd even with stopReason=="end_turn"
        val owner = Job()
        var persisted = 0
        val ctx = ActiveTurnContext(
            guardContext = AgyGuardEvalContext("w", java.io.File("/tmp"), freehand = true, turnKey = "turn"),
            owner = owner,
            allowExecution = false,
            sessionId = { "sid" },
        )
        val bridge = AcpLocalBridge(ctx)
        try {
            val prompt = bridge.prepareFreehand("sid", restored = false, current = { true }, persistOrigin = { persisted++ })
            bridge.activateTurn(ctx.copy(allowExecution = true), prompt)
            prompt.write("sid") {}
            prompt.sessionStart("sid")
            assertTrue(prompt.preInvocation("sid"))
            assertTrue(prompt.canExecute("sid"))

            val failed = end.copy(agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER))
            val out = bridge.finishPrompt(failed)
            assertEquals(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER, out.agyEnd?.kind)
            assertFalse("Permit must be revoked on non-COMPLETE AgyEnd", prompt.canExecute("sid"))
            assertEquals("persistOrigin must not run on non-COMPLETE AgyEnd", 0, persisted)
        } finally {
            owner.cancel()
            bridge.close()
        }
    }
}

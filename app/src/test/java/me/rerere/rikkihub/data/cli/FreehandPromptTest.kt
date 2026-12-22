package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class FreehandPromptTest {
    private class Fixture(restored: Boolean = false) {
        val owner = Job()
        var current = true
        var bound = true
        var receipts = 0
        var bytes = 0
        val permit = FreehandPrompt("sid", owner, "turn", "challenge", restored, { current }, { receipts++ })

        fun prepare() {
            assertTrue(permit.receiveProbe("sid", "challenge"))
            permit.activate { bound }
        }

        suspend fun send() {
            permit.write("sid") { bytes++ }
        }
    }

    @Test fun deliveryRecordsEachSendAndRenewsOnlyAfterThePreviousInvocation() = runBlocking {
        val f = Fixture(restored = true)
        f.prepare()
        val order = mutableListOf<String>()
        f.permit.write("sid", { order += "claim" }) { order += "part" }
        assertTrue(runCatching { f.permit.nextPart("sid") }.isFailure)
        assertTrue(f.permit.preInvocation("sid"))
        assertTrue(runCatching { f.permit.nextPart("different") }.isFailure)
        f.permit.nextPart("sid")
        assertFalse(f.permit.canExecute("sid"))
        f.permit.write("sid", { order += "check" }) { order += "last" }
        assertEquals(listOf("claim", "part", "check", "last"), order)
        assertTrue(f.permit.preInvocation("sid"))
        f.permit.confirm()
        assertTrue(runCatching { f.permit.nextPart("sid") }.isFailure)
    }

    @Test fun probeCannotSubstituteForNativeSessionStart() = runBlocking {
        val f = Fixture()
        assertFalse(f.permit.receiveProbe("other", "challenge"))
        assertFalse(f.permit.receiveProbe("sid", "wrong"))
        assertTrue(runCatching { f.permit.activate { true } }.isFailure)
        f.prepare()
        assertFalse(f.permit.receiveProbe("sid", "challenge"))
        f.permit.sessionStart("sid")
        f.send()
        f.permit.sessionStart("other")
        assertFalse(f.permit.preInvocation("sid"))
        assertFalse(f.permit.canExecute("sid"))
        assertTrue(runCatching { f.permit.confirm() }.isFailure)
        assertEquals(0, f.receipts)
    }

    @Test fun newAndRestoredRequireAnInvocationOnThisTurn() = runBlocking {
        for (restored in listOf(false, true)) {
            val f = Fixture(restored)
            f.prepare()
            f.send()
            if (!restored) f.permit.sessionStart("sid")
            assertFalse(f.permit.canExecute("sid"))
            assertTrue(f.permit.preInvocation("sid"))
            assertTrue(f.permit.canExecute("sid"))
            assertFalse(f.permit.canExecute("other"))
            assertTrue(f.permit.preInvocation("sid"))
            f.permit.confirm()
            assertFalse(f.permit.canExecute("sid"))
            assertTrue(runCatching { f.permit.confirm() }.isFailure)
            assertEquals(if (restored) 0 else 1, f.receipts)
            f.current = false
            assertFalse(f.permit.preInvocation("sid"))
            assertFalse(f.permit.canExecute("sid"))
        }
    }

    @Test fun missingReceiptIsAlwaysAFailureAndNeverCreatesExecutionRights() = runBlocking {
        val result = AcpPromptResult("end_turn", null)
        for (case in listOf("new", "not-written", "other-session", "cancelled", "parked", "uncertain",
            "implicit", "changed", "revoked", "activity", "denied", "owner", "restored")) {
            val f = Fixture(restored = case != "new")
            f.prepare()
            if (case != "not-written") f.send()
            when (case) {
                "other-session" -> f.bound = false
                "changed" -> f.current = false
                "revoked" -> f.permit.revoke()
                "owner" -> f.owner.cancel()
                "activity" -> f.permit.noteAction()
                "denied" -> assertFalse(f.permit.preInvocation("wrong"))
            }
            val end = when (case) {
                "cancelled" -> result.copy(stopReason = "cancelled")
                "parked" -> result.copy(parked = true)
                "uncertain" -> result.copy(handoffUncertain = true)
                "implicit" -> result.copy(hasExplicitStopReason = false)
                else -> result
            }
            val pureText = case == "restored" || case == "new"
            val error = runCatching { f.permit.confirm(end) }.exceptionOrNull()
            if (pureText) {
                assertTrue(case, error == null)
            } else {
                assertTrue(case, error is IllegalStateException && error !is FreehandPrompt.MissingReceipt)
            }
            assertFalse(case, f.permit.canExecute("sid"))
            assertFalse(case, f.permit.preInvocation("sid"))
            assertTrue(case, runCatching { f.send() }.isFailure)
            assertEquals(case, if (case == "new") 1 else 0, f.receipts)
        }
    }

    @Test fun anInvocationRacingTheEndCannotTurnIntoARecoverableReceiptFailure() = runBlocking {
        val pending = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var checks = 0
        val token = FreehandPrompt("sid", Job(), "turn", "challenge", true, {
            if (++checks == 2) {
                pending.complete(Unit)
                release.await()
            }
            true
        }, { error("must not persist") })
        assertTrue(token.receiveProbe("sid", "challenge"))
        token.activate { true }
        token.write("sid") {}
        val invocation = async { token.preInvocation("sid") }
        withTimeout(5_000L) { pending.await() }
        val error = runCatching { token.confirm(AcpPromptResult("end_turn", null)) }.exceptionOrNull()
        release.complete(Unit)
        assertFalse(invocation.await())
        assertTrue(error is IllegalStateException && error !is FreehandPrompt.MissingReceipt)
        assertFalse(token.canExecute("sid"))
    }

    @Test fun anActionDuringTheFinalBindingCheckBlocksTranscriptRecovery() = runBlocking {
        val pending = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var checks = 0
        val token = FreehandPrompt("sid", Job(), "turn", "challenge", true, {
            if (++checks == 2) {
                pending.complete(Unit)
                release.await()
            }
            true
        }, { error("must not persist") })
        assertTrue(token.receiveProbe("sid", "challenge"))
        token.activate { true }
        token.write("sid") {}
        val finish = async { runCatching { token.confirm(AcpPromptResult("end_turn", null)) }.exceptionOrNull() }
        withTimeout(5_000L) { pending.await() }
        assertFalse(token.canExecute("sid"))
        token.noteAction()
        release.complete(Unit)
        val error = finish.await()
        assertTrue(error is IllegalStateException && error !is FreehandPrompt.MissingReceipt)
        assertFalse(token.canExecute("sid"))
    }

    @Test fun wrongOwnerOrChangesAfterProbePreventAnyWrite() = runBlocking {
        for (change in listOf("owner", "session", "revision", "cancel")) {
            val f = Fixture()
            f.prepare()
            when (change) {
                "owner" -> f.owner.cancel()
                "session" -> f.bound = false
                "revision" -> f.current = false
                "cancel" -> f.permit.revoke()
            }
            assertTrue(change, runCatching { f.send() }.isFailure)
            assertEquals(change, 0, f.bytes)
        }
    }

    @Test fun aRevokedPermitCannotBeRevivedByRestoringTheSameProfile() = runBlocking {
        val f = Fixture()
        f.prepare()
        f.current = false
        assertTrue(runCatching { f.send() }.isFailure)
        f.current = true
        assertTrue(runCatching { f.send() }.isFailure)
        assertEquals(0, f.bytes)
    }

    @Test fun concurrentWritesConsumeOnePermitOnly() = runBlocking {
        val f = Fixture()
        f.prepare()
        val accepted = List(12) { async(Dispatchers.Default) { runCatching { f.send() }.isSuccess } }.awaitAll()
        assertEquals(1, accepted.count { it })
        assertEquals(1, f.bytes)
    }

    @Test fun acpRechecksThePermitInsideNonCancellableWrite() = runBlocking {
        val sink = ByteArrayOutputStream()
        val client = AcpClient("".byteInputStream(), sink, "".byteInputStream(), this,
            onRequest = { _, _ -> JsonNull }, onNotification = { _, _ -> })
        val params = buildJsonObject { put("sessionId", "sid") }
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val token = FreehandPrompt("sid", Job(), "turn", "challenge", false, {
            waiting.complete(Unit)
            release.await()
            true
        }, {})
        assertTrue(token.receiveProbe("sid", "challenge"))
        token.activate { true }
        val sending = async(token) {
            runCatching { withContext(NonCancellable) { client.call("session/prompt", params) } }.isFailure
        }
        withTimeout(5_000L) { waiting.await() }
        token.revoke()
        release.complete(Unit)
        assertTrue(sending.await())
        assertEquals(0, sink.size())
        val f = Fixture()
        f.prepare()
        withContext(f.permit) {
            client.call("session/prompt", params).cancel()
            assertTrue(runCatching { client.call("session/prompt", params) }.isFailure)
        }
        client.call("session/prompt", params).cancel()
        assertEquals(2, sink.toString("UTF-8").lineSequence().count { it.isNotBlank() })
    }
}

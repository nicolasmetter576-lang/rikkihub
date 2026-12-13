package me.rerere.rikkihub.service.capture

import kotlinx.coroutines.test.runTest
import me.rerere.rikkihub.service.autotranslate.RegionRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaProjectionHubTest {

    @Test
    fun stopInAwaitingConsentClosesLocallyAndRejectsLateConsent() = runTest {
        val reqId = "test-await-${System.nanoTime()}"
        val session = MediaProjectionHub.tryRegister(reqId, ProjectionMode.CONTINUOUS)
        assertNotNull(session)
        assertTrue(MediaProjectionHub.isAwaitingConsent())

        // Wrong requestId or wrong mode does NOT touch active session (B4)
        assertFalse(MediaProjectionHub.stopSessionAndAwaitClosed("other-id", ProjectionMode.CONTINUOUS))
        assertFalse(MediaProjectionHub.stopSessionAndAwaitClosed(reqId, ProjectionMode.SINGLE_SHOT))
        assertTrue(MediaProjectionHub.isAwaitingConsent())

        // Matching requestId + mode closes locally and wakes consentOutcome
        assertTrue(MediaProjectionHub.stopSessionAndAwaitClosed(reqId, ProjectionMode.CONTINUOUS))
        assertTrue(session!!.closed.isCompleted)
        assertEquals(MediaProjectionHub.ConsentOutcome.Cancelled, session.consentOutcome.await())
        assertNull(MediaProjectionHub.activeSessionState())

        // Late activity creation or consent for old reqId is rejected
        assertFalse(MediaProjectionHub.onActivityCreated(reqId))
        assertNull(MediaProjectionHub.claimConsentData(reqId))
    }

    @Test
    fun scopedStopAwaitsContinuousHandleClosedBeforeAllowingNextRegistration() = runTest {
        val req1 = "test-cont-1-${System.nanoTime()}"
        val session1 = MediaProjectionHub.tryRegister(req1, ProjectionMode.CONTINUOUS)!!
        var stoppedCount = 0
        val fakeHandle = object : ContinuousProjectionHandle {
            override val requestId: String = req1
            override suspend fun captureCroppedFrame(cropRegion: RegionRect, timeoutMs: Long) = ScreenCaptureResult.NoNewFrame
            override fun updateNotificationPaused(paused: Boolean) = Unit
            override fun stop() {
                stoppedCount++
                MediaProjectionHub.markClosed(req1)
            }
        }
        assertTrue(MediaProjectionHub.onContinuousReady(req1, fakeHandle))

        // Concurrent single-shot registration refused while continuous is active
        assertNull(MediaProjectionHub.tryRegister("manual-blocked", ProjectionMode.SINGLE_SHOT))

        // Scoped stop awaits closure cleanly
        assertTrue(MediaProjectionHub.stopSessionAndAwaitClosed(req1, ProjectionMode.CONTINUOUS))
        assertEquals(1, stoppedCount)
        assertTrue(session1.closed.isCompleted)

        // Now manual single-shot can register cleanly
        val req2 = "manual-ok-${System.nanoTime()}"
        val session2 = MediaProjectionHub.tryRegister(req2, ProjectionMode.SINGLE_SHOT)
        assertNotNull(session2)
        MediaProjectionHub.release(req2)
    }

    @Test
    fun cancelledManualCaptureWaitsForRealTeardownEvenAfterTimeout() = runTest {
        val id = "cancel-manual"
        val session = MediaProjectionHub.tryRegister(id)!!
        var aborts = 0
        val handle = object : ProjectionServiceHandle {
            override val requestId = id
            override suspend fun captureOneFrame(timeoutMs: Long) = ScreenCaptureResult.NoNewFrame
            override fun abort() { aborts++ }
        }
        try {
            assertTrue(MediaProjectionHub.onServiceReady(id, handle))
            MediaProjectionHub.release(id)
            assertFalse(MediaProjectionHub.stopSessionAndAwaitClosed(id, ProjectionMode.SINGLE_SHOT, 100L))
            assertEquals(1, aborts)
            assertFalse(session.closed.isCompleted)
            assertEquals(id to ProjectionSessionState.STOPPING, MediaProjectionHub.activeSessionState())
            assertNull(MediaProjectionHub.tryRegister("too-early"))
        } finally {
            MediaProjectionHub.markClosed(id)
        }
        assertTrue(session.closed.isCompleted)
        assertNull(MediaProjectionHub.activeSessionState())
    }

    @Test
    fun lateRunnerAfterCancellationStopsWithoutAffectingNewRequest() = runTest {
        val id = "old-watch"
        val session = MediaProjectionHub.tryRegister(id, ProjectionMode.CONTINUOUS)!!
        MediaProjectionHub.release(id)
        assertNull(session.continuousReady.await())
        val next = MediaProjectionHub.tryRegister("new-owner")!!
        var stopped = false
        try {
            val late = object : ContinuousProjectionHandle {
                override val requestId = id
                override suspend fun captureCroppedFrame(cropRegion: RegionRect, timeoutMs: Long) =
                    ScreenCaptureResult.NoNewFrame
                override fun updateNotificationPaused(paused: Boolean) = Unit
                override fun stop() {
                    stopped = true
                    MediaProjectionHub.markClosed(id)
                }
            }
            assertFalse(MediaProjectionHub.onContinuousReady(id, late))
            assertTrue(stopped)
            assertFalse(next.stopRequested)
            assertEquals(next.requestId, MediaProjectionHub.activeSessionState()?.first)
        } finally {
            MediaProjectionHub.release(next.requestId)
        }
    }
}

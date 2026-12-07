package me.rerere.rikkihub.data.ocr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrLeaseTrackerTest {

    @Test
    fun midInferenceStopTriggersImmediateCloseOnExitWithoutClosingNewerManualSession() {
        val tracker = OcrLeaseTracker()
        val watch1 = tracker.beginWatch()

        // Watch starts recognition inside lock
        tracker.recordUsageStartLocked(watch1)
        // User stops AutoWatch while OrtSession.run() is still executing
        tracker.markWatchEnded(watch1)
        // When recognize() exits finally inside lock, it must close immediately
        assertTrue(tracker.shouldCloseImmediatelyOnExitLocked(watch1))
        tracker.onSessionsClosedLocked()

        // Subsequent stop coroutine sees sessions already closed / no longer owned by watch1
        assertFalse(tracker.consumeImmediateReleaseOnStopLocked(watch1))

        // Scenario 2: Watch idle, then manual takes ownership BEFORE stale watch stop grabs lock
        val watch2 = tracker.beginWatch()
        tracker.recordUsageStartLocked(watch2)
        // Idle exit (watch2 still active) -> keep warm for 30s idle timer
        assertFalse(tracker.shouldCloseImmediatelyOnExitLocked(watch2))

        // Watch stops, then manual enters lock first
        tracker.markWatchEnded(watch2)
        tracker.recordUsageStartLocked(OcrLeaseTracker.MANUAL_OWNER_TOKEN)
        // Stale watch2 stop MUST NOT close manual's session!
        assertFalse(tracker.consumeImmediateReleaseOnStopLocked(watch2))
        assertFalse(tracker.shouldCloseImmediatelyOnExitLocked(OcrLeaseTracker.MANUAL_OWNER_TOKEN))
    }
}

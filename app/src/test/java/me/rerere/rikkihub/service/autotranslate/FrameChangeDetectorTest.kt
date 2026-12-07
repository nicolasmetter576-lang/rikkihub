package me.rerere.rikkihub.service.autotranslate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameChangeDetectorTest {

    private fun solidPixels(w: Int, h: Int, color: Int): IntArray = IntArray(w * h) { color }

    private fun stripedPixels(w: Int, h: Int, phase: Int): IntArray = IntArray(w * h) { idx ->
        val x = idx % w
        val y = idx / w
        val band = ((x / 12) + (y / 8) + phase) % 2
        if (band == 0) 0xFF101010.toInt() else 0xFFF0F0F0.toInt()
    }

    private val hashA = FrameHash(hi = 0x0F0F0F0F0F0F0F0FL, lo = 0x0F0F0F0F0F0F0F0FL, meanLuma = 120, quadLuma = 0x78787878)
    private val hashAAlt = FrameHash(hi = 0x0F0F0F0F0F0F0F0EL, lo = 0x0F0F0F0F0F0F0F0FL, meanLuma = 122, quadLuma = 0x7A787878) // 1 bit jitter
    private val hashB = FrameHash(hi = 0x70F0F0F00000FFFFL, lo = 0x2AAA55551111EEEEL, meanLuma = 160, quadLuma = 0xA0A0A0A0.toInt())
    private val hashC = FrameHash(hi = 0x123456789ABCDEF0L, lo = 0x0FEDCBA987654321L, meanLuma = 60, quadLuma = 0x3C3C3C3C)

    @Test
    fun initialDoubleSampleStabilizesAndProcessesOnce() {
        val d = FrameChangeDetector()
        assertEquals(FrameDecision.WaitStabilize, d.evaluate(hashA, 1_000L, hasCommittedSnapshot = false))
        val p = d.evaluate(hashA, 1_400L, hasCommittedSnapshot = false)
        assertTrue(p is FrameDecision.Process)
        val epoch = (p as FrameDecision.Process).frameEpoch
        // While in flight, same screen keeps in flight without spawning second job
        assertEquals(FrameDecision.KeepInFlight, d.evaluate(hashA, 2_400L, hasCommittedSnapshot = false))
        assertTrue(d.markCommitted(hashA, epoch))
        // Subsequent identical frames skip
        assertEquals(FrameDecision.SkipUnchanged, d.evaluate(hashA, 3_400L, hasCommittedSnapshot = true))
    }

    @Test
    fun transitionABBProcessesBAfterSettling() {
        val d = FrameChangeDetector()
        d.evaluate(hashA, 0L, false)
        val pA = d.evaluate(hashA, 400L, false) as FrameDecision.Process
        assertTrue(d.markCommitted(hashA, pA.frameEpoch))

        // First B frame clears stale A overlay and waits for stability
        assertEquals(FrameDecision.ClearStaleAndWait, d.evaluate(hashB, 1_400L, true))
        // Second B frame matches lastSampled=B and differs from lastCommitted=A -> Process B!
        val pB = d.evaluate(hashB, 2_400L, true)
        assertTrue("Expected Process on A -> B -> B, got $pB", pB is FrameDecision.Process)
        assertTrue(d.markCommitted(hashB, (pB as FrameDecision.Process).frameEpoch))
        assertEquals(FrameDecision.SkipUnchanged, d.evaluate(hashB, 3_400L, true))
    }

    @Test
    fun transitionABARestoresCommittedOverlayInsteadOfStayingBlank() {
        val d = FrameChangeDetector()
        d.evaluate(hashA, 0L, false)
        val pA = d.evaluate(hashA, 400L, false) as FrameDecision.Process
        assertTrue(d.markCommitted(hashA, pA.frameEpoch))

        // Transient B clears A
        assertEquals(FrameDecision.ClearStaleAndWait, d.evaluate(hashB, 1_400L, true))
        // Screen returns to A before B stabilizes -> must restore A immediately!
        assertEquals(FrameDecision.RestoreCommitted, d.evaluate(hashA, 2_400L, true))
        // Once restored, next A skips normally
        assertEquals(FrameDecision.SkipUnchanged, d.evaluate(hashA, 3_400L, true))
    }

    @Test
    fun scrollingABCCWaitsUntilCSettles() {
        val d = FrameChangeDetector()
        d.evaluate(hashA, 0L, false)
        val pA = d.evaluate(hashA, 400L, false) as FrameDecision.Process
        assertTrue(d.markCommitted(hashA, pA.frameEpoch))

        assertEquals(FrameDecision.ClearStaleAndWait, d.evaluate(hashB, 1_000L, true))
        assertEquals(FrameDecision.WaitStabilize, d.evaluate(hashC, 2_000L, true))
        val pC = d.evaluate(hashC, 3_000L, true)
        assertTrue(pC is FrameDecision.Process)
    }

    @Test
    fun screenChangeDuringInFlightCancelsAndRejectsStaleCommit() {
        val d = FrameChangeDetector()
        d.evaluate(hashA, 0L, false)
        val pA = d.evaluate(hashA, 400L, false) as FrameDecision.Process

        // Screen changes to B while A is still in flight
        val cancel = d.evaluate(hashB, 900L, false)
        assertTrue(cancel is FrameDecision.CancelInFlightAndWait)
        // Late commit for A must be rejected because frameEpoch advanced
        assertFalse(d.markCommitted(hashA, pA.frameEpoch))
        assertFalse(d.markFailed(hashA, pA.frameEpoch, 1_000L))
    }

    @Test
    fun failureBackoffIgnoresMicroJitterAndResetsOnNewScene() {
        val d = FrameChangeDetector(initialBackoffMs = 3_000L, maxBackoffMs = 15_000L)
        d.evaluate(hashA, 0L, false)
        val p1 = d.evaluate(hashA, 400L, false) as FrameDecision.Process
        assertTrue(d.markFailed(hashA, p1.frameEpoch, nowMs = 1_000L))

        // Within 3s backoff, slight micro-jitter stays in Backoff (does not reset timer)
        assertEquals(FrameDecision.Backoff, d.evaluate(hashAAlt, 2_000L, false))
        assertEquals(FrameDecision.Backoff, d.evaluate(hashA, 3_500L, false))

        // Past 3s backoff -> retries
        val p2 = d.evaluate(hashA, 4_100L, false)
        assertTrue(p2 is FrameDecision.Process)
        assertTrue(d.markFailed(hashA, (p2 as FrameDecision.Process).frameEpoch, nowMs = 4_200L))

        // Second failure backs off 6s (until 10_200L)
        assertEquals(FrameDecision.Backoff, d.evaluate(hashA, 8_000L, false))

        // Moving to a genuinely new scene B clears backoff immediately
        assertEquals(FrameDecision.WaitStabilize, d.evaluate(hashB, 8_500L, false))
        assertTrue(d.evaluate(hashB, 9_000L, false) is FrameDecision.Process)
    }

    @Test
    fun computeHashDetectsSolidColorAndQuadrantChanges() {
        val black = FrameHash.compute(solidPixels(90, 160, 0xFF000000.toInt()), 90, 160)
        val white = FrameHash.compute(solidPixels(90, 160, 0xFFFFFFFF.toInt()), 90, 160)
        assertTrue("Solid black vs white must be detected as different", black.isDifferent(white))

        val s1 = FrameHash.compute(stripedPixels(180, 160, 0), 180, 160)
        val s2 = FrameHash.compute(stripedPixels(180, 160, 1), 180, 160)
        assertTrue("Phase-inverted stripes must be detected as different", s1.isDifferent(s2))
    }

    @Test
    fun resetInvalidatesInFlightEpochAndClearsState() {
        val d = FrameChangeDetector()
        d.evaluate(hashA, 0L, false)
        val p1 = d.evaluate(hashA, 400L, false) as FrameDecision.Process
        val newEpoch = d.reset()
        assertTrue(newEpoch > p1.frameEpoch)
        assertFalse(d.markCommitted(hashA, p1.frameEpoch))
        assertFalse(d.hasSeenSample())
    }
}

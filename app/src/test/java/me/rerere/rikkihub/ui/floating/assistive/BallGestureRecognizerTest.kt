package me.rerere.rikkihub.ui.floating.assistive

import me.rerere.rikkihub.data.assistive.AssistiveActionRef.BuiltIn
import me.rerere.rikkihub.data.assistive.AssistiveBuiltInAction
import me.rerere.rikkihub.data.assistive.AssistiveGestureBindings
import me.rerere.rikkihub.ui.floating.assistive.BallGestureRecognizer.Effect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BallGestureRecognizerTest {
    private val ball = BallGestureRecognizer(touchSlop = 8f)
    private val start = BallPoint.Zero
    private val panel = BuiltIn(AssistiveBuiltInAction.CHAT_PANEL)
    private val bound = AssistiveGestureBindings(longPress = panel)

    @Test fun tapOpensMenuImmediatelyOnUp() {
        assertTrue(ball.down(1, start, 0, bound).isEmpty())
        assertTrue(ball.move(1, BallPoint(4f, 4f)).isEmpty())
        assertEquals(listOf(Effect.OpenMenu), ball.up(1, BallPoint(4f, 4f), 20))
        assertFalse(ball.isActive)
        assertNull(ball.nextDeadlineUptimeMs)
        assertTrue(ball.tick(400).isEmpty())
    }

    @Test fun movementBeyondTouchSlopDragsImmediatelyAndKeepsDraggingInsideSlop() {
        ball.down(1, start, 0, bound)
        assertEquals(400L, ball.nextDeadlineUptimeMs)
        val out = BallPoint(10f, 0f)
        assertEquals(listOf(Effect.Drag(out, out)), ball.move(1, out))
        assertNull(ball.nextDeadlineUptimeMs)
        val backNearOrigin = BallPoint(2f, 0f)
        assertEquals(listOf(Effect.Drag(backNearOrigin, backNearOrigin)), ball.move(1, backNearOrigin))
        assertTrue(ball.tick(450).isEmpty())
        assertEquals(listOf(Effect.Drag(backNearOrigin, backNearOrigin), Effect.Snap), ball.up(1, backNearOrigin, 460))
        assertFalse(ball.isActive)
    }

    @Test fun longPressConsumesSubsequentMovesAndUpAndRejectsOtherPointers() {
        ball.down(1, start, 0, bound)
        ball.down(2, start, 50, bound)
        assertTrue(ball.move(2, BallPoint(60f, 0f)).isEmpty())
        assertTrue(ball.up(2, start, 120).isEmpty())
        assertTrue(ball.tick(399).isEmpty())
        assertEquals(listOf(Effect.Invoke(panel, haptic = true)), ball.tick(400))
        assertNull(ball.nextDeadlineUptimeMs)
        assertTrue(ball.move(1, BallPoint(40f, 0f)).isEmpty())
        assertTrue(ball.up(1, BallPoint(40f, 0f), 420).isEmpty())
        assertFalse(ball.isActive)
    }

    @Test fun unboundLongPressSchedulesNoTimerAndStillSupportsTapAndDrag() {
        val unbound = AssistiveGestureBindings(longPress = null)
        ball.down(1, start, 100, unbound)
        assertTrue(ball.isActive)
        assertNull(ball.nextDeadlineUptimeMs)
        assertTrue(ball.tick(600).isEmpty())
        assertEquals(listOf(Effect.OpenMenu), ball.up(1, start, 650))
        assertFalse(ball.isActive)

        ball.down(2, start, 700, unbound)
        val dragPoint = BallPoint(0f, 20f)
        assertEquals(listOf(Effect.Drag(dragPoint, dragPoint)), ball.move(2, dragPoint))
        assertEquals(Effect.Snap, ball.up(2, dragPoint, 750).last())
    }

    @Test fun cancelAbortsActivePressAndDragWithoutSnap() {
        ball.down(1, start, 0, bound)
        ball.cancel()
        assertFalse(ball.isActive)
        assertNull(ball.nextDeadlineUptimeMs)
        assertTrue(ball.tick(400).isEmpty())
        assertTrue(ball.up(1, start, 50).isEmpty())

        ball.down(2, start, 500, bound)
        ball.move(2, BallPoint(65f, 10f))
        ball.cancel()
        assertTrue(ball.up(2, start, 520).isEmpty())
    }

    @Test fun doubleTapMatchesAtTheTimeoutAndIgnoresTheNextMillisecond() {
        val onTime = doubleTapTracker()
        assertTrue(onTime.onDown(1, start, 1_300))
        assertTrue(onTime.onUp(1, start, 1_310, allReleased = true))

        val late = doubleTapTracker()
        assertFalse(late.onDown(1, start, 1_301))
        assertFalse(late.isTracking)
    }

    @Test fun doubleTapMatchesAtTheDistanceLimitAndExpiresOnAnOutOfRangeDown() {
        val onEdge = doubleTapTracker()
        val point = BallPoint(24f, 32f)
        assertTrue(onEdge.onDown(1, point, 1_050))
        assertTrue(onEdge.onUp(1, point, 1_070, allReleased = true))

        val outside = doubleTapTracker()
        assertFalse(outside.onDown(1, BallPoint(24f, 33f), 1_050))
        assertFalse(outside.isTracking)
        assertFalse(outside.onDown(2, start, 1_120))
    }

    @Test fun doubleTapDragAbortsEvenIfTheFingerReturnsBeforeUp() {
        val tracker = doubleTapTracker()
        assertTrue(tracker.onDown(1, start, 1_050))
        tracker.onMove(1, BallPoint(9f, 0f), 1_070)
        assertTrue(tracker.isTracking)
        tracker.onMove(1, start, 1_080)
        assertFalse(tracker.onUp(1, start, 1_090, allReleased = true))
        assertFalse(tracker.isTracking)
    }

    @Test fun doubleTapAbortsWhenTheFinalPositionIsBeyondTouchSlop() {
        val tracker = doubleTapTracker()
        assertTrue(tracker.onDown(1, start, 1_050))
        assertFalse(tracker.onUp(1, BallPoint(0f, 9f), 1_090, allReleased = true))
        assertFalse(tracker.isTracking)
    }

    @Test fun doubleTapMultiTouchAbortsAndTracksUntilAllPointersLift() {
        val tracker = doubleTapTracker()
        assertTrue(tracker.onDown(1, start, 1_050))
        tracker.onMultiTouch()
        assertFalse(tracker.onUp(1, start, 1_080, allReleased = false))
        assertTrue(tracker.isTracking)
        assertFalse(tracker.onUp(2, start, 1_090, allReleased = true))
        assertFalse(tracker.isTracking)
    }

    @Test fun doubleTapLongHoldAbortsAtTheLongPressTimeout() {
        val tracker = doubleTapTracker()
        assertTrue(tracker.onDown(1, start, 1_050))
        assertFalse(tracker.onUp(1, start, 1_550, allReleased = true))
        assertFalse(tracker.isTracking)
    }

    @Test fun doubleTapCancelClearsOwnershipAndPreventsReuse() {
        val tracker = doubleTapTracker()
        assertTrue(tracker.onDown(1, start, 1_050))
        tracker.onCancel()
        assertFalse(tracker.isTracking)
        assertFalse(tracker.onUp(1, start, 1_060, allReleased = true))
        assertFalse(tracker.onDown(2, start, 1_070))
    }

    @Test fun cleanDoubleTapFiresExactlyOnceOnUp() {
        val tracker = doubleTapTracker()
        assertTrue(tracker.onDown(1, start, 1_050))
        assertTrue(tracker.isTracking)
        assertFalse(tracker.onDown(2, start, 1_060))
        assertTrue(tracker.onUp(1, BallPoint(8f, 0f), 1_549, allReleased = true))
        assertFalse(tracker.isTracking)
        assertFalse(tracker.onUp(1, start, 1_550, allReleased = true))
        assertFalse(tracker.onDown(2, start, 1_560))
    }

    @Test fun outsideDoubleTapNeedsTwoDownsWithinTimeoutAndStartsOverAfterwards() {
        val taps = OutsideDoubleTap(timeoutMs = 300)
        assertFalse(taps.down(1_000))
        assertTrue(taps.down(1_300))
        // 算完一次双击后重新计数：第三下只是新的第一下
        assertFalse(taps.down(1_400))
        assertTrue(taps.down(1_450))
    }

    @Test fun outsideDoubleTapTooSlowBecomesTheNewFirstTap() {
        val taps = OutsideDoubleTap(timeoutMs = 300)
        assertFalse(taps.down(0))
        assertFalse(taps.down(301))
        assertTrue(taps.down(600))
    }

    @Test fun outsideDoubleTapResetForgetsTheFirstTap() {
        val taps = OutsideDoubleTap(timeoutMs = 300)
        assertFalse(taps.down(0))
        taps.reset()
        assertFalse(taps.down(100))
        assertTrue(taps.down(200))
    }

    @Test fun outsideDoubleTapIgnoresOutOfOrderTimes() {
        val taps = OutsideDoubleTap(timeoutMs = 300)
        assertFalse(taps.down(1_000))
        assertFalse(taps.down(900))
    }

    private fun doubleTapTracker() = BallDoubleTapTracker(
        firstUp = start,
        firstUpTimeMs = 1_000,
        timeoutMs = 300,
        doubleTapSlopPx = 40f,
        touchSlopPx = 8f,
        longPressTimeoutMs = 500,
    )
}

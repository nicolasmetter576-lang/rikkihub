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
}

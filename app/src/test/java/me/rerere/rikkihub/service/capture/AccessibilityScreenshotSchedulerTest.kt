package me.rerere.rikkihub.service.capture

import android.graphics.Bitmap
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityScreenshotSchedulerTest {

    @Test
    fun api30Enforces1050msMinimumIntervalAndSerializesConcurrentCallers() = runTest {
        var nowMs = 10_000L
        val attemptTimes = mutableListOf<Long>()
        val scheduler = AccessibilityScreenshotScheduler(
            clockMs = { nowMs },
            apiLevel = Build.VERSION_CODES.R,
            timeoutMs = 5_000L,
            attemptCapture = {
                attemptTimes += testScheduler.currentTime
                AccessibilityScreenshotScheduler.AttemptOutcome.SecureWindow
            },
        )

        val d1 = async { scheduler.capture() }
        val d2 = async { scheduler.capture() }
        advanceUntilIdle()

        assertEquals(ScreenCaptureResult.SecureWindow, d1.await())
        assertEquals(ScreenCaptureResult.SecureWindow, d2.await())
        assertEquals(2, attemptTimes.size)
        assertTrue(
            "Second attempt must wait >= 1050 ms on API 30, got ${attemptTimes[1] - attemptTimes[0]}",
            attemptTimes[1] - attemptTimes[0] >= AccessibilityScreenshotScheduler.API30_MIN_INTERVAL_MS,
        )
    }

    @Test
    fun api31Enforces350msMinimumInterval() = runTest {
        var nowMs = 20_000L
        val attemptTimes = mutableListOf<Long>()
        val scheduler = AccessibilityScreenshotScheduler(
            clockMs = { nowMs },
            apiLevel = Build.VERSION_CODES.S,
            timeoutMs = 5_000L,
            attemptCapture = {
                attemptTimes += testScheduler.currentTime
                AccessibilityScreenshotScheduler.AttemptOutcome.SecureWindow
            },
        )

        val d1 = async { scheduler.capture() }
        val d2 = async { scheduler.capture() }
        advanceUntilIdle()

        d1.await()
        d2.await()
        assertEquals(2, attemptTimes.size)
        val delta = attemptTimes[1] - attemptTimes[0]
        assertTrue(
            "Second attempt on API 31+ should wait >= 350 ms, got $delta",
            delta >= AccessibilityScreenshotScheduler.API31_MIN_INTERVAL_MS,
        )
        assertTrue(
            "Second attempt on API 31+ should not wait API 30 duration, got $delta",
            delta < AccessibilityScreenshotScheduler.API30_MIN_INTERVAL_MS,
        )
    }

    @Test
    fun intervalTooShortBacksOffOnceThenReturnsResult() = runTest {
        var calls = 0
        val callTimes = mutableListOf<Long>()
        val scheduler = AccessibilityScreenshotScheduler(
            clockMs = { testScheduler.currentTime },
            apiLevel = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            timeoutMs = 5_000L,
            attemptCapture = {
                calls++
                callTimes += testScheduler.currentTime
                if (calls == 1) AccessibilityScreenshotScheduler.AttemptOutcome.IntervalTooShort
                else AccessibilityScreenshotScheduler.AttemptOutcome.SecureWindow
            },
        )

        val result = scheduler.capture()
        assertEquals(ScreenCaptureResult.SecureWindow, result)
        assertEquals(2, calls)
        assertTrue(callTimes[1] - callTimes[0] >= AccessibilityScreenshotScheduler.API31_RETRY_BACKOFF_MS)
    }

    @Test
    fun intervalTooShortExhaustsSingleRetryAndFails() = runTest {
        var calls = 0
        val scheduler = AccessibilityScreenshotScheduler(
            clockMs = { testScheduler.currentTime },
            apiLevel = Build.VERSION_CODES.S,
            timeoutMs = 5_000L,
            attemptCapture = {
                calls++
                AccessibilityScreenshotScheduler.AttemptOutcome.IntervalTooShort
            },
        )

        val result = scheduler.capture()
        assertEquals(2, calls)
        assertTrue(result is ScreenCaptureResult.Failed)
    }

    @Test
    fun belowApi30ReturnsUnavailableImmediately() = runTest {
        var calls = 0
        val scheduler = AccessibilityScreenshotScheduler(
            clockMs = { 0L },
            apiLevel = Build.VERSION_CODES.Q,
            timeoutMs = 5_000L,
            attemptCapture = {
                calls++
                AccessibilityScreenshotScheduler.AttemptOutcome.SecureWindow
            },
        )

        val result = scheduler.capture()
        assertEquals(0, calls)
        assertTrue(result is ScreenCaptureResult.Unavailable)
    }

    @Test
    fun captureWindowSharesMutexAndMapsInvalidWindowAndAccessLost() = runTest {
        val times = mutableListOf<Long>()
        val scheduler = AccessibilityScreenshotScheduler(
            clockMs = { testScheduler.currentTime },
            apiLevel = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            timeoutMs = 5_000L,
            attemptCapture = {
                times += testScheduler.currentTime
                AccessibilityScreenshotScheduler.AttemptOutcome.SecureWindow
            },
            attemptWindowCapture = { winId ->
                times += testScheduler.currentTime
                if (winId == 42) AccessibilityScreenshotScheduler.AttemptOutcome.InvalidWindow
                else AccessibilityScreenshotScheduler.AttemptOutcome.AccessLost
            },
        )

        assertEquals(ScreenCaptureResult.SecureWindow, scheduler.capture())
        assertEquals(ScreenCaptureResult.InvalidWindow, scheduler.captureWindow(42))
        assertEquals(ScreenCaptureResult.AccessLost, scheduler.captureWindow(99))
        assertEquals(3, times.size)
        assertTrue(times[1] - times[0] >= AccessibilityScreenshotScheduler.API31_MIN_INTERVAL_MS)
        assertTrue(times[2] - times[1] >= AccessibilityScreenshotScheduler.API31_MIN_INTERVAL_MS)
    }

    @Test
    fun captureWindowReturnsUnavailableBelowApi34() = runTest {
        val scheduler = AccessibilityScreenshotScheduler(
            clockMs = { 0L },
            apiLevel = Build.VERSION_CODES.TIRAMISU,
            attemptCapture = { AccessibilityScreenshotScheduler.AttemptOutcome.SecureWindow },
            attemptWindowCapture = { AccessibilityScreenshotScheduler.AttemptOutcome.InvalidWindow },
        )
        assertTrue(scheduler.captureWindow(10) is ScreenCaptureResult.Unavailable)
    }

    @Test
    fun autoWatchFullscreenHidesStrictlyAfterRateLimitWait() = runTest {
        val events = mutableListOf<String>()
        val scheduler = AccessibilityScreenshotScheduler(
            clockMs = { testScheduler.currentTime },
            apiLevel = Build.VERSION_CODES.S,
            attemptCapture = {
                events += "capture@${testScheduler.currentTime}"
                AccessibilityScreenshotScheduler.AttemptOutcome.SecureWindow
            },
        )
        assertEquals(ScreenCaptureResult.SecureWindow, scheduler.capture())
        val firstTime = testScheduler.currentTime
        val res = scheduler.captureAutoWatchFullscreen(
            beforeAttempt = { events += "hide@${testScheduler.currentTime}" },
            afterAttempt = { events += "restore@${testScheduler.currentTime}" },
        )
        assertEquals(ScreenCaptureResult.SecureWindow, res)
        val hideEvent = events.first { it.startsWith("hide@") }
        val hideTime = hideEvent.substringAfter("@").toLong()
        assertTrue(
            "Overlay hide must happen AFTER >=350ms rate limit wait, got ${hideTime - firstTime}",
            hideTime - firstTime >= AccessibilityScreenshotScheduler.API31_MIN_INTERVAL_MS,
        )
        assertTrue(events.last().startsWith("restore@"))
    }

    @Test
    fun cancellingDuringOverlayHideRestoresUiAndAllowsNextManualCapture() = runTest {
        val hidden = CompletableDeferred<Unit>()
        var restores = 0
        var captures = 0
        val scheduler = AccessibilityScreenshotScheduler(
            clockMs = { testScheduler.currentTime },
            apiLevel = Build.VERSION_CODES.S,
            attemptCapture = {
                captures++
                AccessibilityScreenshotScheduler.AttemptOutcome.SecureWindow
            },
        )
        val watch = launch {
            scheduler.captureAutoWatchFullscreen(
                beforeAttempt = {
                    hidden.complete(Unit)
                    awaitCancellation()
                },
                afterAttempt = { restores++ },
            )
        }
        hidden.await()
        watch.cancelAndJoin()
        assertEquals(1, restores)
        assertEquals(0, captures)
        assertEquals(ScreenCaptureResult.SecureWindow, scheduler.capture())
        assertEquals(1, captures)
    }
}

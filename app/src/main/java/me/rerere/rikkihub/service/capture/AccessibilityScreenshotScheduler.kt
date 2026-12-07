package me.rerere.rikkihub.service.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.Display
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.service.accessibility.RikkihubAccessibilityService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Serializes `AccessibilityService.takeScreenshot()` and API 34+ `takeScreenshotOfWindow()`
 * across manual screenshot translation and auto-watch frames, honoring Android 11 (1000 ms) and
 * Android 12+ (333 ms) minimum intervals, giving manual requests priority, single retry backoff on
 * `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`, bounded timeout/disconnect abort, and atomic
 * single-winner HardwareBuffer / undelivered Bitmap cleanup.
 */
internal class AccessibilityScreenshotScheduler internal constructor(
    private val clockMs: () -> Long,
    private val apiLevel: Int,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val attemptCapture: suspend () -> AttemptOutcome,
    private val attemptWindowCapture: suspend (Int) -> AttemptOutcome = { AttemptOutcome.Unavailable },
) {
    internal sealed interface AttemptOutcome {
        data class Success(val bitmap: Bitmap) : AttemptOutcome
        data object IntervalTooShort : AttemptOutcome
        data object SecureWindow : AttemptOutcome
        data object InvalidWindow : AttemptOutcome
        data object AccessLost : AttemptOutcome
        data object Unavailable : AttemptOutcome
        data class Failed(val errorCode: Int = -1) : AttemptOutcome
    }

    private val mutex = Mutex()
    private val manualWaitingCount = AtomicInteger(0)
    private var lastAttemptAtMs: Long = Long.MIN_VALUE

    internal val minIntervalMs: Long
        get() = if (apiLevel == Build.VERSION_CODES.R) API30_MIN_INTERVAL_MS else API31_MIN_INTERVAL_MS

    internal val retryBackoffMs: Long
        get() = if (apiLevel == Build.VERSION_CODES.R) API30_MIN_INTERVAL_MS else API31_RETRY_BACKOFF_MS

    suspend fun capture(): ScreenCaptureResult {
        if (apiLevel < Build.VERSION_CODES.R) {
            return ScreenCaptureResult.Unavailable("API < 30")
        }
        manualWaitingCount.incrementAndGet()
        return try {
            mutex.withLock {
                executeSerialized(isAutoWatch = false, beforeAttempt = null, afterAttempt = null) {
                    attemptCapture()
                }
            }
        } finally {
            manualWaitingCount.decrementAndGet()
        }
    }

    /**
     * Captures a single full-screen frame for API 30-33 auto-watch, running [beforeAttempt] /
     * [afterAttempt] strictly AFTER acquiring the mutex and completing interval backoff so overlays
     * never stay hidden while waiting for rate limiting. Yields immediately if a manual capture is waiting.
     */
    suspend fun captureAutoWatchFullscreen(
        beforeAttempt: suspend () -> Unit,
        afterAttempt: () -> Unit,
    ): ScreenCaptureResult {
        if (apiLevel < Build.VERSION_CODES.R) {
            return ScreenCaptureResult.Unavailable("API < 30")
        }
        if (manualWaitingCount.get() > 0) return ScreenCaptureResult.Busy
        return mutex.withLock {
            if (manualWaitingCount.get() > 0) return@withLock ScreenCaptureResult.Busy
            executeSerialized(
                isAutoWatch = true,
                beforeAttempt = beforeAttempt,
                afterAttempt = afterAttempt,
            ) {
                attemptCapture()
            }
        }
    }

    /**
     * Captures a single target window via API 34+ `takeScreenshotOfWindow(windowId)`, sharing the
     * same serialization mutex and interval throttling as [capture]. Yields if a manual request is waiting.
     */
    suspend fun captureWindow(windowId: Int): ScreenCaptureResult {
        if (apiLevel < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return ScreenCaptureResult.Unavailable("API < 34")
        }
        if (manualWaitingCount.get() > 0) return ScreenCaptureResult.Busy
        return mutex.withLock {
            if (manualWaitingCount.get() > 0) return@withLock ScreenCaptureResult.Busy
            executeSerialized(isAutoWatch = true, beforeAttempt = null, afterAttempt = null) {
                attemptWindowCapture(windowId)
            }
        }
    }

    private suspend fun executeSerialized(
        isAutoWatch: Boolean,
        beforeAttempt: (suspend () -> Unit)?,
        afterAttempt: (() -> Unit)?,
        runAttempt: suspend () -> AttemptOutcome,
    ): ScreenCaptureResult {
        var retried = false
        while (true) {
            waitForInterval()
            if (isAutoWatch && manualWaitingCount.get() > 0) {
                return ScreenCaptureResult.Busy
            }
            var hidden = false
            val outcome = try {
                if (beforeAttempt != null) {
                    beforeAttempt()
                    hidden = true
                }
                lastAttemptAtMs = clockMs()
                withTimeoutOrNull(timeoutMs) {
                    runAttempt()
                }
            } finally {
                if (hidden) {
                    afterAttempt?.invoke()
                }
            }
            when (outcome) {
                null -> return ScreenCaptureResult.Failed("accessibility_timeout")
                is AttemptOutcome.Success -> {
                    return ScreenCaptureResult.Success(outcome.bitmap, CaptureChannel.ACCESSIBILITY)
                }
                AttemptOutcome.IntervalTooShort -> {
                    if (!retried) {
                        retried = true
                        delay(retryBackoffMs)
                        continue
                    }
                    return ScreenCaptureResult.Failed("interval_short")
                }
                AttemptOutcome.SecureWindow -> return ScreenCaptureResult.SecureWindow
                AttemptOutcome.InvalidWindow -> return ScreenCaptureResult.InvalidWindow
                AttemptOutcome.AccessLost -> return ScreenCaptureResult.AccessLost
                AttemptOutcome.Unavailable -> return ScreenCaptureResult.Unavailable("accessibility_unavailable")
                is AttemptOutcome.Failed -> return ScreenCaptureResult.Failed("accessibility_error_${outcome.errorCode}")
            }
        }
    }

    private suspend fun waitForInterval() {
        val prev = lastAttemptAtMs
        if (prev == Long.MIN_VALUE) return
        val elapsed = (clockMs() - prev).coerceAtLeast(0L)
        val remaining = minIntervalMs - elapsed
        if (remaining > 0L) {
            delay(remaining)
        }
    }

    companion object {
        internal const val API30_MIN_INTERVAL_MS = 1_050L
        internal const val API31_MIN_INTERVAL_MS = 350L
        internal const val API31_RETRY_BACKOFF_MS = 400L
        internal const val DEFAULT_TIMEOUT_MS = 5_000L

        private const val ERROR_NO_ACCESSIBILITY_ACCESS = 2
        private const val ERROR_INTERVAL_SHORT = 3
        private const val ERROR_INVALID_WINDOW = 5
        private const val ERROR_SECURE_WINDOW = 6

        private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "RikkiHub-A11yScreenshot").apply { isDaemon = true }
        }

        fun createDefault(): AccessibilityScreenshotScheduler = AccessibilityScreenshotScheduler(
            clockMs = { SystemClock.elapsedRealtime() },
            apiLevel = Build.VERSION.SDK_INT,
            timeoutMs = DEFAULT_TIMEOUT_MS,
            attemptCapture = {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    AttemptOutcome.Unavailable
                } else {
                    captureFromActiveService(windowId = null)
                }
            },
            attemptWindowCapture = { windowId ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    AttemptOutcome.Unavailable
                } else {
                    captureFromActiveService(windowId = windowId)
                }
            },
        )

        @RequiresApi(Build.VERSION_CODES.R)
        private suspend fun captureFromActiveService(windowId: Int?): AttemptOutcome {
            val service = RikkihubAccessibilityService.activeInstance
                ?: return AttemptOutcome.Unavailable
            if (!RikkihubAccessibilityService.status.value.canTakeScreenshot) {
                return AttemptOutcome.Unavailable
            }
            return suspendCancellableCoroutine { cont ->
                val completed = AtomicBoolean(false)
                lateinit var disconnectListener: (RikkihubAccessibilityService) -> Unit

                fun clearListener() {
                    RikkihubAccessibilityService.removeDisconnectListener(disconnectListener)
                }

                fun completeOnce(outcome: AttemptOutcome) {
                    if (!completed.compareAndSet(false, true)) {
                        (outcome as? AttemptOutcome.Success)?.bitmap?.recycle()
                        return
                    }
                    clearListener()
                    if (!cont.isActive) {
                        (outcome as? AttemptOutcome.Success)?.bitmap?.recycle()
                        return
                    }
                    cont.resume(outcome) { _, value, _ ->
                        (value as? AttemptOutcome.Success)?.bitmap?.recycle()
                    }
                }

                disconnectListener = { disconnected ->
                    if (disconnected === service) {
                        completeOnce(AttemptOutcome.Unavailable)
                    }
                }
                RikkihubAccessibilityService.addDisconnectListener(disconnectListener)
                // Re-check after registering to eliminate disconnect-vs-registration race (S2)
                if (RikkihubAccessibilityService.activeInstance !== service) {
                    completeOnce(AttemptOutcome.Unavailable)
                    return@suspendCancellableCoroutine
                }

                cont.invokeOnCancellation {
                    completed.set(true)
                    clearListener()
                }

                val callback = object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val softwareBitmap: Bitmap? = try {
                            val buffer = screenshot.hardwareBuffer
                            try {
                                if (completed.get() || !cont.isActive) {
                                    null
                                } else {
                                    val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                    if (hw == null) {
                                        null
                                    } else {
                                        try {
                                            if (hw.width > 0 && hw.height > 0) {
                                                hw.copy(Bitmap.Config.ARGB_8888, false)
                                            } else null
                                        } finally {
                                            hw.recycle()
                                        }
                                    }
                                }
                            } finally {
                                buffer.close()
                            }
                        } catch (_: Throwable) {
                            null
                        }

                        if (softwareBitmap == null) {
                            completeOnce(AttemptOutcome.Failed(-2))
                            return
                        }
                        completeOnce(AttemptOutcome.Success(softwareBitmap))
                    }

                    override fun onFailure(errorCode: Int) {
                        val mapped = when (errorCode) {
                            ERROR_NO_ACCESSIBILITY_ACCESS -> AttemptOutcome.AccessLost
                            ERROR_INTERVAL_SHORT -> AttemptOutcome.IntervalTooShort
                            ERROR_INVALID_WINDOW -> AttemptOutcome.InvalidWindow
                            ERROR_SECURE_WINDOW -> AttemptOutcome.SecureWindow
                            else -> AttemptOutcome.Failed(errorCode)
                        }
                        completeOnce(mapped)
                    }
                }

                try {
                    if (windowId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        service.takeScreenshotOfWindow(windowId, callbackExecutor, callback)
                    } else {
                        service.takeScreenshot(Display.DEFAULT_DISPLAY, callbackExecutor, callback)
                    }
                } catch (e: CancellationException) {
                    completed.set(true)
                    clearListener()
                    throw e
                } catch (_: Throwable) {
                    completeOnce(AttemptOutcome.Unavailable)
                }
            }
        }
    }
}

package me.rerere.rikkihub.service.capture

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.data.privilege.PrivilegeService
import me.rerere.rikkihub.service.accessibility.RikkihubAccessibilityService
import kotlin.uuid.Uuid

/**
 * Coordinates the three screenshot capture channels strictly in v4 priority order:
 * 1. Accessibility `takeScreenshot()` (API 30+, zero consent popup)
 * 2. `MediaProjection` (API 26-29 or when Accessibility is unavailable)
 * 3. Root `su -c screencap -p` (only when channels 1 & 2 are technically unavailable and Root is enabled)
 *
 * Terminal states (`UserCancelled`, `SecureWindow`, `ScreenLocked`, `Busy`, and any failure AFTER
 * `MediaProjection` consent was granted) NEVER fall back to Root or widen scope.
 */
internal class ScreenCaptureManager(
    private val context: Context,
    private val accessibilityScheduler: AccessibilityScreenshotScheduler,
    private val privilegeLocalStore: PrivilegeLocalStore,
    private val privilegeService: PrivilegeService,
) {
    fun isAwaitingProjectionConsent(): Boolean = MediaProjectionHub.isAwaitingConsent()

    fun isScreenLockedOrOff(): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        return (keyguard?.isKeyguardLocked == true) || (power?.isInteractive == false)
    }

    /**
     * Captures the screen using [withOverlaysHidden] to hide floating UI strictly right before
     * taking pixels (and AFTER any MediaProjection consent UI has already exited).
     */
    suspend fun captureScreen(
        withOverlaysHidden: suspend (captureAction: suspend () -> ScreenCaptureResult) -> ScreenCaptureResult,
    ): ScreenCaptureResult {
        if (isScreenLockedOrOff()) return ScreenCaptureResult.ScreenLocked

        // 1. Accessibility takeScreenshot (API 30+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            RikkihubAccessibilityService.status.value.canTakeScreenshot
        ) {
            val a11yResult = withOverlaysHidden {
                if (isScreenLockedOrOff()) ScreenCaptureResult.ScreenLocked
                else accessibilityScheduler.capture()
            }
            if (a11yResult !is ScreenCaptureResult.Unavailable) {
                return verifyNotLockedOrRecycle(a11yResult)
            }
        }

        // 2. MediaProjection (consent first while overlays stay untouched, then hide overlays, then create VirtualDisplay)
        val projectionResult = captureViaMediaProjection(withOverlaysHidden)
        if (projectionResult !is ScreenCaptureResult.Unavailable) {
            return verifyNotLockedOrRecycle(projectionResult)
        }

        // 3. Root fallback (strictly when channels 1 & 2 were technically unavailable before consent)
        if (!privilegeLocalStore.state.value.rootEnabled) {
            return ScreenCaptureResult.Failed(projectionResult.reason ?: "no_capture_channel")
        }
        val rootResult = withOverlaysHidden {
            if (isScreenLockedOrOff()) ScreenCaptureResult.ScreenLocked
            else captureViaRoot()
        }
        return verifyNotLockedOrRecycle(rootResult)
    }

    private suspend fun captureViaMediaProjection(
        withOverlaysHidden: suspend (captureAction: suspend () -> ScreenCaptureResult) -> ScreenCaptureResult,
    ): ScreenCaptureResult {
        val requestId = Uuid.random().toString()
        val session = MediaProjectionHub.tryRegister(requestId, ProjectionMode.SINGLE_SHOT)
            ?: return ScreenCaptureResult.Busy
        var handle: ProjectionServiceHandle? = null
        try {
            val launchIntent = MediaProjectionConsentActivity.createLaunchIntent(context, requestId)
            val started = runCatching { context.startActivity(launchIntent) }.isSuccess
            if (!started) {
                return ScreenCaptureResult.Unavailable("consent_launch_exception")
            }
            val launched = withTimeoutOrNull(CONSENT_LAUNCH_TIMEOUT_MS) {
                session.launchReceipt.await()
            }
            if (launched == null) {
                return ScreenCaptureResult.Unavailable("consent_launch_blocked")
            }

            when (session.consentOutcome.await()) {
                MediaProjectionHub.ConsentOutcome.Cancelled -> return ScreenCaptureResult.UserCancelled
                MediaProjectionHub.ConsentOutcome.Unavailable -> return ScreenCaptureResult.Unavailable("projection_manager_unavailable")
                MediaProjectionHub.ConsentOutcome.ServiceStartFailed -> {
                    // User already granted consent (possibly single-app); NEVER fall back to full-screen Root!
                    return ScreenCaptureResult.Failed("projection_fgs_start_failed")
                }
                MediaProjectionHub.ConsentOutcome.Granted -> Unit
            }

            // Past this point user consent was granted: every error is terminal Failed (never Unavailable).
            handle = withTimeoutOrNull(SERVICE_READY_TIMEOUT_MS) {
                session.serviceReady.await()
            } ?: return ScreenCaptureResult.Failed("projection_service_timeout")

            val exited = withTimeoutOrNull(ACTIVITY_EXIT_TIMEOUT_MS) {
                session.activityExited.await()
            }
            if (exited == null) {
                handle.abort()
                return ScreenCaptureResult.Failed("consent_activity_exit_timeout")
            }

            if (isScreenLockedOrOff()) {
                handle.abort()
                return ScreenCaptureResult.ScreenLocked
            }

            return withOverlaysHidden {
                if (isScreenLockedOrOff()) {
                    handle.abort()
                    ScreenCaptureResult.ScreenLocked
                } else {
                    handle.captureOneFrame(FRAME_CAPTURE_TIMEOUT_MS)
                }
            }
        } catch (e: CancellationException) {
            handle?.abort()
            throw e
        } finally {
            if (handle == null && session.serviceReady.isCompleted && !session.serviceReady.isCancelled) {
                runCatching { session.serviceReady.getCompleted()?.abort() }
            }
            MediaProjectionHub.release(requestId)
        }
    }

    internal sealed interface ContinuousOpenResult {
        data class Opened(val handle: ContinuousProjectionHandle) : ContinuousOpenResult
        data object UserCancelled : ContinuousOpenResult
        data object Busy : ContinuousOpenResult
        data class Failed(val reason: String) : ContinuousOpenResult
    }

    /**
     * Opens a continuous MediaProjection watch session (API 26-33 fallback when Accessibility
     * screenshot is unavailable). Returns [ContinuousOpenResult.Opened] ONLY after consent Activity
     * has exited and `ScreenshotProjectionService` has promoted to foreground & prepared the projection.
     */
    suspend fun openContinuousProjection(
        onSystemStop: () -> Unit,
        onNotificationStop: () -> Unit,
    ): ContinuousOpenResult {
        if (isScreenLockedOrOff()) return ContinuousOpenResult.Failed("screen_locked")
        val requestId = Uuid.random().toString()
        val session = MediaProjectionHub.tryRegister(
            requestId = requestId,
            mode = ProjectionMode.CONTINUOUS,
            onSystemStop = onSystemStop,
            onNotificationStop = onNotificationStop,
        ) ?: return ContinuousOpenResult.Busy
        var handle: ContinuousProjectionHandle? = null
        var transferred = false
        try {
            val launchIntent = MediaProjectionConsentActivity.createLaunchIntent(context, requestId)
            val started = runCatching { context.startActivity(launchIntent) }.isSuccess
            if (!started) {
                return ContinuousOpenResult.Failed("consent_launch_exception")
            }
            val launched = withTimeoutOrNull(CONSENT_LAUNCH_TIMEOUT_MS) {
                session.launchReceipt.await()
            } ?: return ContinuousOpenResult.Failed("consent_launch_blocked")

            when (session.consentOutcome.await()) {
                MediaProjectionHub.ConsentOutcome.Cancelled -> return ContinuousOpenResult.UserCancelled
                MediaProjectionHub.ConsentOutcome.Unavailable -> return ContinuousOpenResult.Failed("projection_unavailable")
                MediaProjectionHub.ConsentOutcome.ServiceStartFailed -> return ContinuousOpenResult.Failed("projection_fgs_start_failed")
                MediaProjectionHub.ConsentOutcome.Granted -> Unit
            }

            handle = withTimeoutOrNull(SERVICE_READY_TIMEOUT_MS) {
                session.continuousReady.await()
            } ?: return ContinuousOpenResult.Failed("projection_service_timeout")

            val exited = withTimeoutOrNull(ACTIVITY_EXIT_TIMEOUT_MS) {
                session.activityExited.await()
            }
            if (exited == null) {
                handle.stop()
                return ContinuousOpenResult.Failed("consent_activity_exit_timeout")
            }

            if (isScreenLockedOrOff() || session.stopRequested) {
                handle.stop()
                return ContinuousOpenResult.Failed("screen_locked_or_stopped")
            }
            transferred = true
            return ContinuousOpenResult.Opened(handle)
        } catch (e: CancellationException) {
            handle?.stop()
            throw e
        } finally {
            if (!transferred) {
                if (handle == null && session.continuousReady.isCompleted && !session.continuousReady.isCancelled) {
                    runCatching { session.continuousReady.getCompleted()?.stop() }
                }
                MediaProjectionHub.release(requestId)
            }
        }
    }

    private suspend fun captureViaRoot(): ScreenCaptureResult = withContext(Dispatchers.IO) {
        val pngBytes = privilegeService.captureScreenPngBytes()
            ?: return@withContext ScreenCaptureResult.Failed("root_screencap_failed")
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = runCatching {
            BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, opts)
        }.getOrNull() ?: return@withContext ScreenCaptureResult.Failed("root_decode_failed")
        if (bitmap.width <= 0 || bitmap.height <= 0) {
            bitmap.recycle()
            return@withContext ScreenCaptureResult.Failed("root_empty_bitmap")
        }
        ScreenCaptureResult.Success(bitmap, CaptureChannel.ROOT)
    }

    private fun verifyNotLockedOrRecycle(result: ScreenCaptureResult): ScreenCaptureResult {
        if (result is ScreenCaptureResult.Success && isScreenLockedOrOff()) {
            result.bitmap.recycle()
            return ScreenCaptureResult.ScreenLocked
        }
        return result
    }

    companion object {
        private const val CONSENT_LAUNCH_TIMEOUT_MS = 2_000L
        private const val SERVICE_READY_TIMEOUT_MS = 3_000L
        private const val ACTIVITY_EXIT_TIMEOUT_MS = 1_500L
        private const val FRAME_CAPTURE_TIMEOUT_MS = 3_000L
    }
}

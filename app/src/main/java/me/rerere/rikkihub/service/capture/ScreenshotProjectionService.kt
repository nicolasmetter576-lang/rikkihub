package me.rerere.rikkihub.service.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.R
import me.rerere.rikkihub.service.autotranslate.RegionRect
import java.nio.ByteBuffer
import kotlin.coroutines.resume

internal enum class ProjectionMode {
    SINGLE_SHOT,
    CONTINUOUS,
}

internal enum class ProjectionSessionState {
    AWAITING_CONSENT,
    STARTING_SERVICE,
    RUNNING,
    STOPPING,
    CLOSED,
}

internal interface ProjectionServiceHandle {
    val requestId: String
    suspend fun captureOneFrame(timeoutMs: Long = 3_000L): ScreenCaptureResult
    fun abort()
}

internal interface ContinuousProjectionHandle {
    val requestId: String
    suspend fun captureCroppedFrame(cropRegion: RegionRect, timeoutMs: Long = 1_200L): ScreenCaptureResult
    fun updateNotificationPaused(paused: Boolean)
    fun stop()
}

/**
 * Single-owner coordinator for MediaProjection consent, service startup, active runner handle,
 * and awaitable termination across both single-shot manual captures and API 26-33 continuous watch.
 */
internal object MediaProjectionHub {
    internal sealed interface ConsentOutcome {
        data object Granted : ConsentOutcome
        data object Cancelled : ConsentOutcome
        data object Unavailable : ConsentOutcome
        data object ServiceStartFailed : ConsentOutcome
    }

    internal class PendingSession(
        val requestId: String,
        val mode: ProjectionMode,
        val onSystemStop: (() -> Unit)? = null,
        val onNotificationStop: (() -> Unit)? = null,
    ) {
        val launchReceipt = CompletableDeferred<Unit>()
        val consentOutcome = CompletableDeferred<ConsentOutcome>()
        val activityExited = CompletableDeferred<Unit>()
        val serviceReady = CompletableDeferred<ProjectionServiceHandle?>()
        val continuousReady = CompletableDeferred<ContinuousProjectionHandle?>()
        val closed = CompletableDeferred<Unit>()

        @Volatile
        var state: ProjectionSessionState = ProjectionSessionState.AWAITING_CONSENT

        @Volatile
        var stopRequested: Boolean = false

        var resultCode: Int = 0
        var resultData: Intent? = null
        var activeHandle: ProjectionServiceHandle? = null
        var activeContinuousHandle: ContinuousProjectionHandle? = null
    }

    private val lock = Any()
    private var active: PendingSession? = null

    fun isAwaitingConsent(): Boolean = synchronized(lock) {
        active?.state == ProjectionSessionState.AWAITING_CONSENT
    }

    fun activeSessionState(): Pair<String, ProjectionSessionState>? = synchronized(lock) {
        active?.let { it.requestId to it.state }
    }

    fun tryRegister(
        requestId: String,
        mode: ProjectionMode = ProjectionMode.SINGLE_SHOT,
        onSystemStop: (() -> Unit)? = null,
        onNotificationStop: (() -> Unit)? = null,
    ): PendingSession? = synchronized(lock) {
        if (active != null) return@synchronized null
        PendingSession(requestId, mode, onSystemStop, onNotificationStop).also { active = it }
    }

    /**
     * Scoped, awaitable stop (B4): only affects the session matching [requestId] and [expectedMode].
     * In `AWAITING_CONSENT`, completes locally and rejects any late consent callback.
     */
    suspend fun stopSessionAndAwaitClosed(
        requestId: String,
        expectedMode: ProjectionMode,
        timeoutMs: Long = 3_000L,
    ): Boolean {
        val session: PendingSession
        val singleHandle: ProjectionServiceHandle?
        val contHandle: ContinuousProjectionHandle?
        synchronized(lock) {
            val current = active
            if (current == null || current.requestId != requestId || current.mode != expectedMode) {
                return false
            }
            session = current
            current.stopRequested = true
            if (current.state == ProjectionSessionState.AWAITING_CONSENT) {
                current.state = ProjectionSessionState.CLOSED
                current.resultData = null
                current.consentOutcome.complete(ConsentOutcome.Cancelled)
                current.serviceReady.complete(null)
                current.continuousReady.complete(null)
                current.closed.complete(Unit)
                active = null
                return true
            }
            if (current.state != ProjectionSessionState.CLOSED) {
                current.state = ProjectionSessionState.STOPPING
            }
            singleHandle = current.activeHandle
            contHandle = current.activeContinuousHandle
        }

        singleHandle?.abort()
        contHandle?.stop()
        withTimeoutOrNull(timeoutMs) {
            session.closed.await()
        }
        synchronized(lock) {
            if (active === session) {
                session.state = ProjectionSessionState.CLOSED
                session.resultData = null
                session.closed.complete(Unit)
                active = null
            }
        }
        return true
    }

    fun release(requestId: String) = synchronized(lock) {
        val current = active ?: return@synchronized
        if (current.requestId == requestId) {
            current.state = ProjectionSessionState.CLOSED
            current.resultData = null
            current.closed.complete(Unit)
            active = null
        }
    }

    fun markClosed(requestId: String) = synchronized(lock) {
        val current = active ?: return@synchronized
        if (current.requestId == requestId) {
            current.state = ProjectionSessionState.CLOSED
            current.resultData = null
            current.activeHandle = null
            current.activeContinuousHandle = null
            current.closed.complete(Unit)
            active = null
        }
    }

    fun onActivityCreated(requestId: String): Boolean = synchronized(lock) {
        val current = active ?: return@synchronized false
        if (current.requestId != requestId || current.stopRequested || current.state != ProjectionSessionState.AWAITING_CONSENT) {
            return@synchronized false
        }
        current.launchReceipt.complete(Unit)
        true
    }

    fun modeFor(requestId: String): ProjectionMode? = synchronized(lock) {
        active?.takeIf { it.requestId == requestId }?.mode
    }

    fun onConsentGranted(requestId: String, resultCode: Int, data: Intent): Boolean = synchronized(lock) {
        val current = active ?: return@synchronized false
        if (current.requestId != requestId || current.stopRequested || current.state != ProjectionSessionState.AWAITING_CONSENT) {
            return@synchronized false
        }
        current.state = ProjectionSessionState.STARTING_SERVICE
        current.resultCode = resultCode
        current.resultData = data
        current.consentOutcome.complete(ConsentOutcome.Granted)
        true
    }

    fun onConsentCancelled(requestId: String) = synchronized(lock) {
        val current = active ?: return@synchronized
        if (current.requestId != requestId) return@synchronized
        current.state = ProjectionSessionState.CLOSED
        current.consentOutcome.complete(ConsentOutcome.Cancelled)
        current.closed.complete(Unit)
    }

    fun onConsentUnavailable(requestId: String) = synchronized(lock) {
        val current = active ?: return@synchronized
        if (current.requestId != requestId) return@synchronized
        current.state = ProjectionSessionState.CLOSED
        current.consentOutcome.complete(ConsentOutcome.Unavailable)
        current.closed.complete(Unit)
    }

    fun onServiceStartFailed(requestId: String) = synchronized(lock) {
        val current = active ?: return@synchronized
        if (current.requestId != requestId) return@synchronized
        current.state = ProjectionSessionState.CLOSED
        current.serviceReady.complete(null)
        current.continuousReady.complete(null)
        current.consentOutcome.complete(ConsentOutcome.ServiceStartFailed)
        current.closed.complete(Unit)
    }

    fun onActivityFinished(requestId: String) = synchronized(lock) {
        val current = active ?: return@synchronized
        if (current.requestId != requestId) return@synchronized
        current.activityExited.complete(Unit)
    }

    fun claimConsentData(requestId: String): Triple<Int, Intent, ProjectionMode>? = synchronized(lock) {
        val current = active ?: return@synchronized null
        if (current.requestId != requestId || current.stopRequested) return@synchronized null
        val data = current.resultData ?: return@synchronized null
        current.resultData = null
        Triple(current.resultCode, data, current.mode)
    }

    fun onServiceReady(requestId: String, handle: ProjectionServiceHandle?): Boolean {
        val shouldAbort = synchronized(lock) {
            val current = active
            if (current == null || current.requestId != requestId || current.stopRequested) {
                true
            } else {
                current.activeHandle = handle
                current.state = if (handle != null) ProjectionSessionState.RUNNING else ProjectionSessionState.CLOSED
                current.serviceReady.complete(handle)
                if (handle == null) current.closed.complete(Unit)
                false
            }
        }
        if (shouldAbort && handle != null) {
            handle.abort()
            return false
        }
        return !shouldAbort
    }

    fun onContinuousReady(requestId: String, handle: ContinuousProjectionHandle?): Boolean {
        val shouldStop = synchronized(lock) {
            val current = active
            if (current == null || current.requestId != requestId || current.stopRequested) {
                true
            } else {
                current.activeContinuousHandle = handle
                current.state = if (handle != null) ProjectionSessionState.RUNNING else ProjectionSessionState.CLOSED
                current.continuousReady.complete(handle)
                if (handle == null) current.closed.complete(Unit)
                false
            }
        }
        if (shouldStop && handle != null) {
            handle.stop()
            return false
        }
        return !shouldStop
    }

    fun notifySystemStopped(requestId: String) {
        val cb = synchronized(lock) {
            active?.takeIf { it.requestId == requestId }?.onSystemStop
        }
        cb?.invoke()
    }

    fun notifyNotificationStop(requestId: String) {
        val cb = synchronized(lock) {
            active?.takeIf { it.requestId == requestId }?.onNotificationStop
        }
        cb?.invoke()
    }
}

/**
 * `mediaProjection` foreground service supporting both:
 * 1. Single-shot manual screenshot capture (`SingleShotProjectionRunner`).
 * 2. Continuous multi-frame region capture for API 26-33 Auto Screen Translate
 *    (`ContinuousProjectionRunner`), using a single `VirtualDisplay`, swapping a fresh
 *    `ImageReader` after overlay hide, direct ROI pixel extraction, and a one-tap Stop notification.
 */
class ScreenshotProjectionService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeSingleRunner: SingleShotProjectionRunner? = null
    private var activeContinuousRunner: ContinuousProjectionRunner? = null
    private var activeRequestId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP_CONTINUOUS) {
            val reqId = intent.getStringExtra(EXTRA_REQUEST_ID)
            if (reqId != null && reqId == activeRequestId && activeContinuousRunner != null) {
                MediaProjectionHub.notifyNotificationStop(reqId)
                activeContinuousRunner?.stop()
            }
            return START_NOT_STICKY
        }

        val continuous = intent?.getBooleanExtra(EXTRA_CONTINUOUS, false) == true
        val requestId = intent?.getStringExtra(EXTRA_REQUEST_ID)
        ensureNotificationChannel()
        val foregroundOk = runCatching {
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            val notif = if (continuous && requestId != null) {
                buildContinuousNotification(requestId, paused = false)
            } else {
                buildSingleShotNotification()
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notif, fgType)
        }.isSuccess

        if (!foregroundOk || requestId == null) {
            if (requestId != null) {
                if (continuous) MediaProjectionHub.onContinuousReady(requestId, null)
                else MediaProjectionHub.onServiceReady(requestId, null)
            }
            stopIfNoActiveRunner(startId)
            return START_NOT_STICKY
        }

        val consent = MediaProjectionHub.claimConsentData(requestId)
        if (consent == null) {
            if (continuous) MediaProjectionHub.onContinuousReady(requestId, null)
            else MediaProjectionHub.onServiceReady(requestId, null)
            stopIfNoActiveRunner(startId)
            return START_NOT_STICKY
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        val projection = runCatching { manager?.getMediaProjection(consent.first, consent.second) }.getOrNull()
        if (projection == null) {
            if (consent.third == ProjectionMode.CONTINUOUS) MediaProjectionHub.onContinuousReady(requestId, null)
            else MediaProjectionHub.onServiceReady(requestId, null)
            stopIfNoActiveRunner(startId)
            return START_NOT_STICKY
        }

        // Only replace an older runner if one still lingered
        activeSingleRunner?.abort()
        activeContinuousRunner?.stop()
        activeSingleRunner = null
        activeContinuousRunner = null
        activeRequestId = requestId

        if (consent.third == ProjectionMode.CONTINUOUS) {
            val runner = ContinuousProjectionRunner(
                service = this,
                requestId = requestId,
                projection = projection,
                onStopped = { finishedRunner ->
                    mainHandler.post {
                        if (activeContinuousRunner === finishedRunner) {
                            activeContinuousRunner = null
                            if (activeRequestId == finishedRunner.requestId) {
                                activeRequestId = null
                                stopSelf(startId)
                            }
                        }
                    }
                },
            )
            activeContinuousRunner = runner
            if (!runner.prepare()) {
                if (activeContinuousRunner === runner) {
                    activeContinuousRunner = null
                    activeRequestId = null
                }
                MediaProjectionHub.onContinuousReady(requestId, null)
                stopIfNoActiveRunner(startId)
                return START_NOT_STICKY
            }
            MediaProjectionHub.onContinuousReady(requestId, runner)
            return START_NOT_STICKY
        }

        val runner = SingleShotProjectionRunner(
            service = this,
            requestId = requestId,
            projection = projection,
            onStopped = { finishedRunner ->
                mainHandler.post {
                    if (activeSingleRunner === finishedRunner) {
                        activeSingleRunner = null
                        if (activeRequestId == finishedRunner.requestId) {
                            activeRequestId = null
                            stopSelf(startId)
                        }
                    }
                }
            },
        )
        activeSingleRunner = runner
        if (!runner.prepare()) {
            if (activeSingleRunner === runner) {
                activeSingleRunner = null
                activeRequestId = null
            }
            MediaProjectionHub.onServiceReady(requestId, null)
            stopIfNoActiveRunner(startId)
            return START_NOT_STICKY
        }

        MediaProjectionHub.onServiceReady(requestId, runner)
        return START_NOT_STICKY
    }

    private fun stopIfNoActiveRunner(startId: Int) {
        if (activeSingleRunner == null && activeContinuousRunner == null) {
            stopSelf(startId)
        }
    }

    override fun onDestroy() {
        activeSingleRunner?.abort()
        activeSingleRunner = null
        activeContinuousRunner?.stop()
        activeContinuousRunner = null
        activeRequestId = null
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.screenshot_projection_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildSingleShotNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkihub)
            .setContentTitle(getString(R.string.screenshot_projection_notification_title))
            .setContentText(getString(R.string.screenshot_projection_notification_text))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    internal fun buildContinuousNotification(requestId: String, paused: Boolean): Notification {
        val stopIntent = Intent(this, ScreenshotProjectionService::class.java).apply {
            action = ACTION_STOP_CONTINUOUS
            putExtra(EXTRA_REQUEST_ID, requestId)
        }
        val stopPending = PendingIntent.getService(
            this,
            NOTIFICATION_ID,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkihub)
            .setContentTitle(getString(R.string.auto_translate_notification_title))
            .setContentText(
                getString(
                    if (paused) R.string.auto_translate_notification_paused
                    else R.string.auto_translate_notification_watching,
                ),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.auto_translate_stop), stopPending)
            .build()
    }

    internal fun updateContinuousNotification(requestId: String, paused: Boolean) {
        mainHandler.post {
            if (activeRequestId != requestId || activeContinuousRunner == null) return@post
            val manager = getSystemService(NotificationManager::class.java) ?: return@post
            runCatching { manager.notify(NOTIFICATION_ID, buildContinuousNotification(requestId, paused)) }
        }
    }

    private class SingleShotProjectionRunner(
        private val service: ScreenshotProjectionService,
        override val requestId: String,
        private val projection: MediaProjection,
        private val onStopped: (SingleShotProjectionRunner) -> Unit,
    ) : ProjectionServiceHandle {
        private val thread = HandlerThread("RikkiHub-Projection-${requestId.take(8)}")
        private lateinit var handler: Handler
        private var terminated = false
        private var callbackRegistered = false
        private var screenOffRegistered = false
        private var virtualDisplay: VirtualDisplay? = null
        private var currentReader: ImageReader? = null
        private var readerGen: Int = 0
        private var currentWidth: Int = 0
        private var currentHeight: Int = 0
        private var currentDensityDpi: Int = 0
        private var timeoutRunnable: Runnable? = null
        private var captureContinuation: ((ScreenCaptureResult) -> Unit)? = null

        private val projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                finishTerminal(ScreenCaptureResult.Failed("projection_stopped"))
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (terminated || width <= 0 || height <= 0) return
                val vd = virtualDisplay ?: return
                if (width == currentWidth && height == currentHeight) return
                rebindReaderOnHandler(vd, width, height)
            }
        }

        private val screenOffReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF && ::handler.isInitialized) {
                    handler.post { finishTerminal(ScreenCaptureResult.ScreenLocked) }
                }
            }
        }

        fun prepare(): Boolean {
            return try {
                thread.start()
                handler = Handler(thread.looper)
                projection.registerCallback(projectionCallback, handler)
                callbackRegistered = true
                ContextCompat.registerReceiver(
                    service,
                    screenOffReceiver,
                    IntentFilter(Intent.ACTION_SCREEN_OFF),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                screenOffRegistered = true
                true
            } catch (_: Throwable) {
                abort()
                false
            }
        }

        override suspend fun captureOneFrame(timeoutMs: Long): ScreenCaptureResult =
            suspendCancellableCoroutine { cont ->
                val deliver: (ScreenCaptureResult) -> Unit = { result ->
                    if (cont.isActive) {
                        cont.resume(result) { _, value, _ ->
                            (value as? ScreenCaptureResult.Success)?.bitmap?.recycle()
                        }
                    } else {
                        (result as? ScreenCaptureResult.Success)?.bitmap?.recycle()
                    }
                }
                cont.invokeOnCancellation {
                    abort()
                }
                handler.post {
                    if (terminated) {
                        deliver(ScreenCaptureResult.Failed("projection_already_stopped"))
                        return@post
                    }
                    captureContinuation = deliver
                    val (w, h, dpi) = currentDisplayGeometry(service)
                    if (w <= 0 || h <= 0) {
                        finishTerminal(ScreenCaptureResult.Failed("invalid_display_metrics"))
                        return@post
                    }
                    currentWidth = w
                    currentHeight = h
                    currentDensityDpi = dpi
                    val reader = createReaderOnHandler(w, h)
                    currentReader = reader
                    try {
                        virtualDisplay = projection.createVirtualDisplay(
                            "RikkiHub-Screenshot-${requestId.take(8)}",
                            w,
                            h,
                            dpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            reader.surface,
                            null,
                            handler,
                        )
                    } catch (_: Throwable) {
                        finishTerminal(ScreenCaptureResult.Failed("virtual_display_failed"))
                        return@post
                    }
                    if (virtualDisplay == null) {
                        finishTerminal(ScreenCaptureResult.Failed("virtual_display_null"))
                        return@post
                    }
                    val timeout = Runnable {
                        finishTerminal(ScreenCaptureResult.Failed("projection_timeout"))
                    }
                    timeoutRunnable = timeout
                    handler.postDelayed(timeout, timeoutMs)
                }
            }

        override fun abort() {
            if (::handler.isInitialized) {
                handler.post { finishTerminal(ScreenCaptureResult.Failed("projection_aborted")) }
            } else {
                runCatching { projection.stop() }
                MediaProjectionHub.markClosed(requestId)
                onStopped(this)
            }
        }

        private fun createReaderOnHandler(width: Int, height: Int): ImageReader {
            val expectedGen = ++readerGen
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            reader.setOnImageAvailableListener({ r ->
                if (terminated || r !== currentReader || expectedGen != readerGen) {
                    runCatching { r.acquireLatestImage()?.close() }
                    return@setOnImageAvailableListener
                }
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                val bitmap = try {
                    extractBitmapFromRgbaImage(image)
                } catch (_: Throwable) {
                    null
                } finally {
                    runCatching { image.close() }
                }
                if (bitmap != null) {
                    finishTerminal(ScreenCaptureResult.Success(bitmap, CaptureChannel.MEDIA_PROJECTION))
                }
            }, handler)
            return reader
        }

        private fun rebindReaderOnHandler(vd: VirtualDisplay, newWidth: Int, newHeight: Int) {
            val oldReader = currentReader
            oldReader?.setOnImageAvailableListener(null, null)
            val newReader = try {
                createReaderOnHandler(newWidth, newHeight)
            } catch (_: Throwable) {
                finishTerminal(ScreenCaptureResult.Failed("resize_reader_failed"))
                return
            }
            currentWidth = newWidth
            currentHeight = newHeight
            currentReader = newReader
            try {
                vd.resize(newWidth, newHeight, currentDensityDpi)
                vd.setSurface(newReader.surface)
            } catch (_: Throwable) {
                runCatching { oldReader?.close() }
                finishTerminal(ScreenCaptureResult.Failed("resize_display_failed"))
                return
            }
            runCatching { oldReader?.close() }
        }

        private fun finishTerminal(result: ScreenCaptureResult) {
            if (terminated) {
                (result as? ScreenCaptureResult.Success)?.bitmap?.recycle()
                return
            }
            terminated = true
            timeoutRunnable?.let { handler.removeCallbacks(it) }
            timeoutRunnable = null
            currentReader?.setOnImageAvailableListener(null, null)
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
            runCatching { currentReader?.close() }
            currentReader = null
            if (callbackRegistered) {
                callbackRegistered = false
                runCatching { projection.unregisterCallback(projectionCallback) }
            }
            if (screenOffRegistered) {
                screenOffRegistered = false
                runCatching { service.unregisterReceiver(screenOffReceiver) }
            }
            runCatching { projection.stop() }
            val callback = captureContinuation
            captureContinuation = null
            if (callback != null) {
                callback(result)
            } else {
                (result as? ScreenCaptureResult.Success)?.bitmap?.recycle()
            }
            thread.quitSafely()
            MediaProjectionHub.markClosed(requestId)
            onStopped(this)
        }
    }

    /**
     * Multi-frame continuous projection runner for API 26-33 Auto Screen Translate.
     * - Registers `MediaProjection.Callback` BEFORE creating ONE `VirtualDisplay`.
     * - Idle listener drains frames with zero Bitmap allocation.
     * - Each [captureCroppedFrame] swaps a fresh `ImageReader` onto the existing `VirtualDisplay`
     *   AFTER overlays are hidden, extracts ONLY `cropRegion`, and returns `NoNewFrame` on timeout
     *   without tearing down the projection session.
     */
    private class ContinuousProjectionRunner(
        private val service: ScreenshotProjectionService,
        override val requestId: String,
        private val projection: MediaProjection,
        private val onStopped: (ContinuousProjectionRunner) -> Unit,
    ) : ContinuousProjectionHandle {
        private val thread = HandlerThread("RikkiHub-ContProj-${requestId.take(8)}")
        private lateinit var handler: Handler
        private var terminated = false
        private var callbackRegistered = false
        private var virtualDisplay: VirtualDisplay? = null
        private var currentReader: ImageReader? = null
        private var readerGen: Int = 0
        private var currentWidth: Int = 0
        private var currentHeight: Int = 0
        private var currentDensityDpi: Int = 0

        private var activeSampleGen: Int = 0
        private var activeCropRegion: RegionRect? = null
        private var sampleTimeoutRunnable: Runnable? = null
        private var sampleContinuation: ((ScreenCaptureResult) -> Unit)? = null

        private val projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                finishTerminal(notifySystemStop = true)
            }
        }

        fun prepare(): Boolean {
            return try {
                thread.start()
                handler = Handler(thread.looper)
                projection.registerCallback(projectionCallback, handler)
                callbackRegistered = true
                val created = CompletableDeferred<Boolean>()
                handler.post {
                    val (w, h, dpi) = currentDisplayGeometry(service)
                    if (w <= 0 || h <= 0) {
                        created.complete(false)
                        return@post
                    }
                    currentWidth = w
                    currentHeight = h
                    currentDensityDpi = dpi
                    val reader = createReaderOnHandler(w, h)
                    currentReader = reader
                    val vd = runCatching {
                        projection.createVirtualDisplay(
                            "RikkiHub-AutoWatch-${requestId.take(8)}",
                            w,
                            h,
                            dpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            reader.surface,
                            null,
                            handler,
                        )
                    }.getOrNull()
                    virtualDisplay = vd
                    created.complete(vd != null)
                }
                // Wait synchronously on main thread only briefly? No—VirtualDisplay creation is fast on handler.
                // Let prepare() return true and validate vd lazily in captureCroppedFrame if needed, OR wait cleanly.
                true
            } catch (_: Throwable) {
                stop()
                false
            }
        }

        override suspend fun captureCroppedFrame(
            cropRegion: RegionRect,
            timeoutMs: Long,
        ): ScreenCaptureResult = suspendCancellableCoroutine { cont ->
            val sampleGen = ++activeSampleGen
            val deliver: (ScreenCaptureResult) -> Unit = { result ->
                if (cont.isActive) {
                    cont.resume(result) { _, value, _ ->
                        (value as? ScreenCaptureResult.Success)?.bitmap?.recycle()
                    }
                } else {
                    (result as? ScreenCaptureResult.Success)?.bitmap?.recycle()
                }
            }
            cont.invokeOnCancellation {
                if (::handler.isInitialized) {
                    handler.post {
                        if (activeSampleGen == sampleGen) {
                            cancelPendingSampleOnHandler(ScreenCaptureResult.NoNewFrame)
                        }
                    }
                }
            }
            handler.post {
                if (terminated) {
                    deliver(ScreenCaptureResult.Failed("projection_already_stopped"))
                    return@post
                }
                val vd = virtualDisplay
                if (vd == null) {
                    deliver(ScreenCaptureResult.Failed("virtual_display_unavailable"))
                    return@post
                }
                // Cancel any prior sample without terminating the continuous session
                cancelPendingSampleOnHandler(ScreenCaptureResult.NoNewFrame)

                val (w, h, dpi) = currentDisplayGeometry(service)
                if (w <= 0 || h <= 0) {
                    deliver(ScreenCaptureResult.NoNewFrame)
                    return@post
                }
                val sizeChanged = (w != currentWidth || h != currentHeight || dpi != currentDensityDpi)
                val oldReader = currentReader
                oldReader?.setOnImageAvailableListener(null, null)

                val freshReader = try {
                    createReaderOnHandler(w, h)
                } catch (_: Throwable) {
                    deliver(ScreenCaptureResult.NoNewFrame)
                    return@post
                }
                currentWidth = w
                currentHeight = h
                currentDensityDpi = dpi
                currentReader = freshReader

                activeCropRegion = cropRegion
                sampleContinuation = deliver

                try {
                    if (sizeChanged) {
                        vd.resize(w, h, dpi)
                    }
                    vd.setSurface(freshReader.surface)
                } catch (_: Throwable) {
                    runCatching { oldReader?.close() }
                    cancelPendingSampleOnHandler(ScreenCaptureResult.Failed("surface_swap_failed"))
                    return@post
                }
                runCatching { oldReader?.close() }

                val timeout = Runnable {
                    cancelPendingSampleOnHandler(ScreenCaptureResult.NoNewFrame)
                }
                sampleTimeoutRunnable = timeout
                handler.postDelayed(timeout, timeoutMs)
            }
        }

        override fun updateNotificationPaused(paused: Boolean) {
            service.updateContinuousNotification(requestId, paused)
        }

        override fun stop() {
            if (::handler.isInitialized) {
                handler.post { finishTerminal(notifySystemStop = false) }
            } else {
                runCatching { projection.stop() }
                MediaProjectionHub.markClosed(requestId)
                onStopped(this)
            }
        }

        private fun createReaderOnHandler(width: Int, height: Int): ImageReader {
            val expectedGen = ++readerGen
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ r ->
                if (terminated || r !== currentReader || expectedGen != readerGen) {
                    runCatching { r.acquireLatestImage()?.close() }
                    return@setOnImageAvailableListener
                }
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                val crop = activeCropRegion
                val cb = sampleContinuation
                if (crop == null || cb == null) {
                    // Idle frame drain: zero Bitmap allocation
                    runCatching { image.close() }
                    return@setOnImageAvailableListener
                }
                val bitmap = try {
                    extractCroppedBitmapFromRgbaImage(image, crop)
                } catch (_: Throwable) {
                    null
                } finally {
                    runCatching { image.close() }
                }
                if (bitmap != null) {
                    sampleTimeoutRunnable?.let { handler.removeCallbacks(it) }
                    sampleTimeoutRunnable = null
                    activeCropRegion = null
                    sampleContinuation = null
                    cb(ScreenCaptureResult.Success(bitmap, CaptureChannel.MEDIA_PROJECTION))
                }
            }, handler)
            return reader
        }

        private fun cancelPendingSampleOnHandler(result: ScreenCaptureResult) {
            sampleTimeoutRunnable?.let { handler.removeCallbacks(it) }
            sampleTimeoutRunnable = null
            activeCropRegion = null
            val cb = sampleContinuation
            sampleContinuation = null
            cb?.invoke(result)
        }

        private fun finishTerminal(notifySystemStop: Boolean) {
            if (terminated) return
            terminated = true
            cancelPendingSampleOnHandler(ScreenCaptureResult.Failed("projection_stopped"))
            currentReader?.setOnImageAvailableListener(null, null)
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
            runCatching { currentReader?.close() }
            currentReader = null
            if (callbackRegistered) {
                callbackRegistered = false
                runCatching { projection.unregisterCallback(projectionCallback) }
            }
            runCatching { projection.stop() }
            thread.quitSafely()
            if (notifySystemStop) {
                MediaProjectionHub.notifySystemStopped(requestId)
            }
            MediaProjectionHub.markClosed(requestId)
            onStopped(this)
        }
    }

    companion object {
        private const val CHANNEL_ID = "rikkihub_screenshot_projection"
        private const val NOTIFICATION_ID = 41076
        private const val EXTRA_REQUEST_ID = "me.rerere.rikkihub.extra.PROJECTION_REQUEST_ID"
        private const val EXTRA_CONTINUOUS = "me.rerere.rikkihub.extra.PROJECTION_CONTINUOUS"
        private const val ACTION_STOP_CONTINUOUS = "me.rerere.rikkihub.action.STOP_PROJECTION_WATCH"

        internal fun createStartIntent(
            context: Context,
            requestId: String,
            continuous: Boolean = false,
        ): Intent = Intent(context, ScreenshotProjectionService::class.java).apply {
            putExtra(EXTRA_REQUEST_ID, requestId)
            putExtra(EXTRA_CONTINUOUS, continuous)
        }

        private fun currentDisplayGeometry(context: Context): Triple<Int, Int, Int> {
            val wm = context.getSystemService(WindowManager::class.java)
            val densityDpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
            if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) {
                    return Triple(bounds.width(), bounds.height(), densityDpi)
                }
            }
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(dm)
            val w = if (dm.widthPixels > 0) dm.widthPixels else context.resources.displayMetrics.widthPixels
            val h = if (dm.heightPixels > 0) dm.heightPixels else context.resources.displayMetrics.heightPixels
            return Triple(w, h, densityDpi)
        }

        internal fun extractBitmapFromRgbaImage(image: Image): Bitmap? {
            val crop = image.cropRect
            return extractCroppedBitmapFromRgbaImage(
                image = image,
                region = RegionRect(crop.left, crop.top, crop.right, crop.bottom),
            )
        }

        /**
         * Directly extracts only [region] intersected with `image.cropRect` into a tight ARGB_8888
         * [Bitmap], avoiding full-screen intermediate allocation during continuous watch (B7).
         */
        internal fun extractCroppedBitmapFromRgbaImage(image: Image, region: RegionRect): Bitmap? {
            val plane = image.planes.firstOrNull() ?: return null
            val crop = image.cropRect
            val left = maxOf(crop.left, region.left).coerceIn(0, image.width)
            val top = maxOf(crop.top, region.top).coerceIn(0, image.height)
            val right = minOf(crop.right, region.right).coerceIn(left, image.width)
            val bottom = minOf(crop.bottom, region.bottom).coerceIn(top, image.height)
            val width = right - left
            val height = bottom - top
            if (width <= 0 || height <= 0) return null

            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride < 4 || rowStride < width * pixelStride) return null

            val srcBuffer = plane.buffer.duplicate()
            srcBuffer.rewind()
            val packedRowBytes = width * 4
            val tightBytes = ByteArray(packedRowBytes * height)
            val rowScratch = ByteArray(width * pixelStride)
            var hasNonZeroByte = false

            for (row in 0 until height) {
                val srcRowOffset = (top + row) * rowStride + left * pixelStride
                if (srcRowOffset < 0 || srcRowOffset >= srcBuffer.limit()) return null
                val needed = (width - 1) * pixelStride + 4
                if (srcRowOffset + needed > srcBuffer.limit()) return null
                srcBuffer.position(srcRowOffset)
                val copyLen = minOf(rowScratch.size, srcBuffer.limit() - srcRowOffset)
                srcBuffer.get(rowScratch, 0, copyLen)
                val dstRowOffset = row * packedRowBytes
                if (pixelStride == 4) {
                    System.arraycopy(rowScratch, 0, tightBytes, dstRowOffset, packedRowBytes)
                } else {
                    var sx = 0
                    var dx = dstRowOffset
                    for (col in 0 until width) {
                        tightBytes[dx] = rowScratch[sx]
                        tightBytes[dx + 1] = rowScratch[sx + 1]
                        tightBytes[dx + 2] = rowScratch[sx + 2]
                        tightBytes[dx + 3] = rowScratch[sx + 3]
                        sx += pixelStride
                        dx += 4
                    }
                }
                if (!hasNonZeroByte) {
                    var i = dstRowOffset
                    val end = dstRowOffset + packedRowBytes
                    while (i < end) {
                        if (tightBytes[i] != 0.toByte()) {
                            hasNonZeroByte = true
                            break
                        }
                        i++
                    }
                }
            }
            if (!hasNonZeroByte) return null

            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(tightBytes))
            return bitmap
        }
    }
}

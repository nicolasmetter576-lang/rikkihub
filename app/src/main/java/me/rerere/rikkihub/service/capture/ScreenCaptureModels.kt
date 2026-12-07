package me.rerere.rikkihub.service.capture

import android.graphics.Bitmap

internal enum class CaptureChannel {
    ACCESSIBILITY,
    MEDIA_PROJECTION,
    ROOT,
}

/**
 * Single-owner screen capture outcome:
 * - On [Success], ownership of [bitmap] transfers to the caller, who MUST recycle it in `finally`.
 * - [Unavailable] indicates technical channel unavailability (caller may fall back to the next channel).
 * - [SecureWindow], [UserCancelled], [ScreenLocked], [Busy], and [Failed] are terminal and MUST NOT widen scope.
 */
internal sealed interface ScreenCaptureResult {
    data class Success(val bitmap: Bitmap, val channel: CaptureChannel) : ScreenCaptureResult
    data object SecureWindow : ScreenCaptureResult
    data object InvalidWindow : ScreenCaptureResult
    data object AccessLost : ScreenCaptureResult
    data object NoNewFrame : ScreenCaptureResult
    data object UserCancelled : ScreenCaptureResult
    data object ScreenLocked : ScreenCaptureResult
    data object Busy : ScreenCaptureResult
    data class Unavailable(val reason: String? = null) : ScreenCaptureResult
    data class Failed(val reason: String? = null) : ScreenCaptureResult
}

/**
 * Safely crops [source] into `[left, top, left+width, top+height]` and transfers single ownership
 * to the returned [Bitmap], recycling [source] ONLY when a distinct Bitmap instance is allocated
 * (avoiding Android's full-bounds immutable-Bitmap identity reuse trap, B7). Also caps the longest
 * side at [maxSide] so full-screen 2K/4K ROIs stay within memory bounds.
 */
internal fun cropRegionTransferOwnership(
    source: Bitmap,
    left: Int,
    top: Int,
    width: Int,
    height: Int,
    maxSide: Int = 1920,
): Bitmap {
    val safeL = left.coerceIn(0, (source.width - 1).coerceAtLeast(0))
    val safeT = top.coerceIn(0, (source.height - 1).coerceAtLeast(0))
    val safeW = width.coerceIn(1, (source.width - safeL).coerceAtLeast(1))
    val safeH = height.coerceIn(1, (source.height - safeT).coerceAtLeast(1))

    val cropped = try {
        Bitmap.createBitmap(source, safeL, safeT, safeW, safeH)
    } catch (t: Throwable) {
        source.recycle()
        throw t
    }
    if (cropped !== source) {
        source.recycle()
    }

    val longest = maxOf(cropped.width, cropped.height)
    if (maxSide <= 0 || longest <= maxSide) {
        return cropped
    }
    val scale = maxSide.toFloat() / longest.toFloat()
    val dstW = (cropped.width * scale).toInt().coerceAtLeast(1)
    val dstH = (cropped.height * scale).toInt().coerceAtLeast(1)
    val scaled = try {
        Bitmap.createScaledBitmap(cropped, dstW, dstH, true)
    } catch (t: Throwable) {
        cropped.recycle()
        throw t
    }
    if (scaled !== cropped) {
        cropped.recycle()
    }
    return scaled
}

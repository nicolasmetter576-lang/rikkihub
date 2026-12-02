package me.rerere.rikkihub.ui.floating.assistive

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.files.FileUtils
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.uuid.Uuid

internal suspend fun captureAssistiveScreen(
    activity: RouteActivity,
    hideAppBall: (Boolean) -> Unit,
): Pair<Uri, Boolean>? {
    val window = activity.window
    if (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
        activity.showAssistiveMessage(R.string.assistive_capture_secure)
        return null
    }
    val decor = window.decorView
    if (decor.width <= 0 || decor.height <= 0) {
        activity.showAssistiveMessage(R.string.assistive_capture_failed)
        return null
    }
    val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
    try {
        hideAppBall(true)
        try {
            // Let the visibility change draw before requesting the latest window buffer.
            withTimeout(1_000) {
                suspendCancellableCoroutine { continuation ->
                    decor.postOnAnimation { decor.postOnAnimation { continuation.resume(Unit) } }
                    decor.invalidate()
                }
            }
            // PixelCopy owns the bitmap until it calls back.
            withContext(NonCancellable) {
                suspendCancellableCoroutine { continuation ->
                    PixelCopy.request(window, bitmap, { result ->
                        if (result == PixelCopy.SUCCESS) continuation.resume(Unit)
                        else continuation.resumeWithException(IllegalStateException("PixelCopy: $result"))
                    }, Handler(Looper.getMainLooper()))
                }
            }
        } finally {
            hideAppBall(false)
        }
        return withContext(Dispatchers.IO) {
            val name = "RikkiHub_${Uuid.random()}.webp"
            val compressFormat = FileUtils.lossyWebpFormat()
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = activity.contentResolver
                val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/webp")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RikkiHub/")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }))
                try {
                    checkNotNull(resolver.openOutputStream(uri)).use { check(bitmap.compress(compressFormat, 90, it)) }
                    check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
                    uri to true
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
            } else {
                val album = ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                    PackageManager.PERMISSION_GRANTED
                val directory = if (album) {
                    @Suppress("DEPRECATION")
                    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "RikkiHub")
                } else File(activity.cacheDir, "assistive-captures")
                directory.mkdirs()
                val file = File(directory, name)
                try {
                    file.outputStream().use { check(bitmap.compress(compressFormat, 90, it)) }
                    val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
                    if (album) MediaScannerConnection.scanFile(activity, arrayOf(file.absolutePath), arrayOf("image/webp"), null)
                    uri to album
                } catch (e: Exception) {
                    file.delete()
                    throw e
                }
            }
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        activity.showAssistiveMessage(R.string.assistive_capture_failed)
        return null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        activity.showAssistiveMessage(R.string.assistive_capture_failed)
        return null
    } finally {
        bitmap.recycle()
    }
}

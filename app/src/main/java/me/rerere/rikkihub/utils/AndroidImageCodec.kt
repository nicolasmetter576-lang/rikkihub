package me.rerere.rikkihub.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import me.rerere.ai.util.ImageCompression
import me.rerere.ai.util.ImageSendFormat
import me.rerere.ai.util.PlatformImageCodec
import me.rerere.ai.util.fit
import me.rerere.ai.util.fitImageSize
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.sqrt

private const val ANDROID_MIN_SHRINK_EDGE = 512
private const val ANDROID_MIN_SHRINK_QUALITY = 60

object AndroidImageCodec : PlatformImageCodec {

    override fun probeDimensions(file: File): Pair<Int, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        return if (bounds.outWidth > 0 && bounds.outHeight > 0) bounds.outWidth to bounds.outHeight else null
    }

    override fun probeDimensions(bytes: ByteArray): Pair<Int, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return if (bounds.outWidth > 0 && bounds.outHeight > 0) bounds.outWidth to bounds.outHeight else null
    }

    override fun readExifOrientation(file: File): Int = runCatching {
        ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    override fun supportsDecode(mimeType: String): Boolean = mimeType in SUPPORTED_DECODE_TYPES

    override fun renderImage(file: File, compression: ImageCompression, maxPixels: Long): ByteArray {
        val (srcWidth, srcHeight) = checkNotNull(probeDimensions(file)) {
            "Failed to decode image: ${file.absolutePath}"
        }
        val (fitWidth, fitHeight) = compression.fit(srcWidth, srcHeight)
        val (width, height) = fitImageSize(fitWidth, fitHeight, maxOf(fitWidth, fitHeight), maxPixels)
        val options = BitmapFactory.Options().apply {
            // 先按整数倍粗缩省内存，再精确缩到目标尺寸
            while (srcWidth / (inSampleSize.coerceAtLeast(1) * 2) >= width &&
                srcHeight / (inSampleSize.coerceAtLeast(1) * 2) >= height
            ) inSampleSize = inSampleSize.coerceAtLeast(1) * 2
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, options)
            ?: throw IllegalArgumentException("Failed to decode image: ${file.absolutePath}")
        val scaled = if (decoded.width > width || decoded.height > height) {
            Bitmap.createScaledBitmap(decoded, width, height, true).also { decoded.recycle() }
        } else {
            decoded
        }
        val upright = applyExifOrientation(scaled, readExifOrientation(file))
        if (upright !== scaled) scaled.recycle()
        return upright.encode(compression)
    }

    /** 编码后回收位图。超过体积上限时先降质量，再逐步缩小尺寸。 */
    private fun Bitmap.encode(compression: ImageCompression): ByteArray {
        val transparent = hasTransparentPixels()
        val format = when (compression.format) {
            ImageSendFormat.AUTO -> if (transparent) ImageSendFormat.PNG else ImageSendFormat.JPEG
            else -> compression.format
        }
        // JPEG 没有透明通道，不垫底色会变成黑底
        var bitmap = if (transparent && format == ImageSendFormat.JPEG) {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { flat ->
                Canvas(flat).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(this@encode, 0f, 0f, null)
                }
                recycle()
            }
        } else {
            this
        }
        val limit = compression.maxKilobytes * 1024L
        var quality = compression.quality
        try {
            while (true) {
                val output = ByteArrayOutputStream()
                check(bitmap.compress(format.toCompressFormat(), quality, output)) { "Failed to compress image" }
                if (limit <= 0 || output.size() <= limit || maxOf(bitmap.width, bitmap.height) <= ANDROID_MIN_SHRINK_EDGE) {
                    return output.toByteArray()
                }
                if (format != ImageSendFormat.PNG && quality > ANDROID_MIN_SHRINK_QUALITY) {
                    quality = (quality - 10).coerceAtLeast(ANDROID_MIN_SHRINK_QUALITY)
                    continue
                }
                val scale = sqrt(limit.toDouble() / output.size()).coerceIn(0.5, 0.9)
                val smaller = Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
                bitmap.recycle()
                bitmap = smaller
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun ImageSendFormat.toCompressFormat(): Bitmap.CompressFormat = when (this) {
        ImageSendFormat.AUTO, ImageSendFormat.JPEG -> Bitmap.CompressFormat.JPEG
        ImageSendFormat.PNG -> Bitmap.CompressFormat.PNG
        ImageSendFormat.WEBP ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
            else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
    }

    /** 截图常带透明通道却没有透明像素，只看通道会把它们全当成透明图。 */
    private fun Bitmap.hasTransparentPixels(): Boolean {
        if (!hasAlpha()) return false
        val row = IntArray(width)
        for (y in 0 until height) {
            getPixels(row, 0, width, 0, y, width, 1)
            if (row.any { it ushr 24 != 0xFF }) return true
        }
        return false
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrElse { bitmap }
    }

    private val SUPPORTED_DECODE_TYPES = setOf(
        "image/jpeg",
        "image/png",
        "image/gif",
        "image/webp",
        "image/heic",
        "image/heif",
        "image/avif",
        "image/bmp",
    )
}

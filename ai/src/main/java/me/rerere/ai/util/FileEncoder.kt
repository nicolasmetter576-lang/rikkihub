package me.rerere.ai.util

import android.media.ExifInterface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.core.net.toUri
import me.rerere.ai.ui.UIMessagePart
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.Base64

private val supportedTypes = setOf(
    "image/jpeg",
    "image/png",
    "image/gif",
    "image/webp",
)

data class EncodedImage(
    val base64: String,
    val mimeType: String
)

internal enum class ExifTransformType {
    NONE,
    FLIP_HORIZONTAL,
    ROTATE_180,
    FLIP_VERTICAL,
    TRANSPOSE,
    ROTATE_90,
    TRANSVERSE,
    ROTATE_270,
}

internal fun mapExifOrientationToTransform(orientation: Int): ExifTransformType = when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTransformType.FLIP_HORIZONTAL
    ExifInterface.ORIENTATION_ROTATE_180 -> ExifTransformType.ROTATE_180
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifTransformType.FLIP_VERTICAL
    ExifInterface.ORIENTATION_TRANSPOSE -> ExifTransformType.TRANSPOSE
    ExifInterface.ORIENTATION_ROTATE_90 -> ExifTransformType.ROTATE_90
    ExifInterface.ORIENTATION_TRANSVERSE -> ExifTransformType.TRANSVERSE
    ExifInterface.ORIENTATION_ROTATE_270 -> ExifTransformType.ROTATE_270
    ExifInterface.ORIENTATION_NORMAL,
    ExifInterface.ORIENTATION_UNDEFINED
    -> ExifTransformType.NONE

    else -> ExifTransformType.NONE
}

fun File.encodeLocalImageBase64(): Result<EncodedImage> = runCatching {
    require(isFile) { "Image file does not exist: $absolutePath" }
    val mimeType = guessMimeType().getOrThrow()
    val (encoded, outputMimeType) = compressAndEncode(mimeType)
    EncodedImage(base64 = encoded, mimeType = outputMimeType)
}

fun UIMessagePart.Image.encodeBase64(withPrefix: Boolean = true, preserve: Boolean = false): Result<EncodedImage> = runCatching {
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val mimeType = file.guessMimeType().getOrThrow()
            if (preserve && mimeType in supportedTypes) {
                return@runCatching EncodedImage(file.encodeToBase64Streaming(if (withPrefix) "data:$mimeType;base64," else ""), mimeType)
            }
            // 统一进行压缩处理
            val (encoded, outputMimeType) = file.compressAndEncode(mimeType, withPrefix = withPrefix)
            EncodedImage(base64 = encoded, mimeType = outputMimeType)
        }

        this.url.startsWith("data:") -> {
            val start = "data:".length
            val end = url.indexOf(';', start)
            val mimeType = url.substring(start, if (end < 0) url.length else end).ifBlank { "image/png" }
            EncodedImage(
                base64 = if (withPrefix) url else url.substringAfter("base64,", url),
                mimeType = mimeType,
            )
        }
        this.url.startsWith("http") -> {
            // HTTP URL 无法确定 mime type，默认使用 image/png
            EncodedImage(base64 = url, mimeType = "image/png")
        }
        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

fun UIMessagePart.Video.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            file.encodeToBase64Streaming(if (withPrefix) "data:video/mp4;base64," else "")
        }

        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

fun UIMessagePart.Audio.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            file.encodeToBase64Streaming(if (withPrefix) "data:audio/mp3;base64," else "")
        }

        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

internal fun UIMessagePart.Audio.codexDataUrl(): String {
    if (url.startsWith("data:audio/") && ";base64," in url) return url
    require(url.startsWith("file://")) { "Codex requires a local audio file" }
    val file = File(checkNotNull(url.toUri().path))
    val mime = when (file.extension.lowercase()) {
        "mp3" -> "mpeg"
        "mp4", "m4a" -> "mp4"
        "opus", "ogg" -> "ogg"
        "aac", "flac", "wav", "webm" -> file.extension.lowercase()
        else -> error("Unsupported Codex audio format")
    }
    return file.encodeToBase64Streaming("data:audio/$mime;base64,")
}

internal fun File.compressAndEncode(
    mimeType: String,
    maxDimension: Int = 10_000,
    maxPixels: Long = 16_000_000L,
    quality: Int = 85,
    withPrefix: Boolean = false,
    compressJpeg: File.(Int, Long, Int) -> ByteArray = { d, p, q -> compressToJpeg(d, p, q) },
): Pair<String, String> {
    val outputType = if (mimeType == "image/gif") mimeType else "image/jpeg"
    val prefix = if (withPrefix) "data:$outputType;base64," else ""
    // GIF 保持原样（可能是动图）
    if (mimeType == "image/gif") {
        return encodeToBase64Streaming(prefix) to outputType
    }

    val cacheKey = "$absolutePath|${lastModified()}|${length()}|$maxDimension|$maxPixels|$quality"
    ImageEncodeCache.get(cacheKey)
        ?.let { cached -> runCatching { cached.encodeToBase64Streaming(prefix) }.getOrNull() }
        ?.let { encoded -> return encoded to outputType }

    val jpegBytes = compressJpeg(maxDimension, maxPixels, quality)
    ImageEncodeCache.put(cacheKey, jpegBytes)
    val encoded = if (withPrefix) {
        encodeBase64Streaming(prefix, jpegBytes.size.toLong()) { it.write(jpegBytes) }
    } else {
        Base64.getEncoder().encodeToString(jpegBytes)
    }
    return encoded to outputType
}

private fun File.compressToJpeg(maxDimension: Int, maxPixels: Long, quality: Int): ByteArray {
    // 读取图片尺寸
    val options = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeFile(absolutePath, options)

    options.inSampleSize = calculateImageInSampleSize(
        width = options.outWidth,
        height = options.outHeight,
        maxDimension = maxDimension,
        maxPixels = maxPixels
    )
    options.inJustDecodeBounds = false

    val bitmap = BitmapFactory.decodeFile(absolutePath, options)
        ?: throw IllegalArgumentException("Failed to decode image: $absolutePath")
    val normalizedBitmap = normalizeByExif(bitmap)

    return try {
        val outputStream = ByteArrayOutputStream()
        // 强制使用 JPEG 格式，因为很多提供商不支持 webp
        check(normalizedBitmap.compress(Bitmap.CompressFormat.JPEG, quality, outputStream)) {
            "Failed to compress image: $absolutePath"
        }
        outputStream.toByteArray()
    } finally {
        if (normalizedBitmap !== bitmap) {
            normalizedBitmap.recycle()
        }
        bitmap.recycle()
    }
}

private fun File.normalizeByExif(bitmap: Bitmap): Bitmap {
    val orientation = runCatching {
        ExifInterface(absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val transform = mapExifOrientationToTransform(orientation)
    return applyExifTransform(bitmap, transform)
}

private fun applyExifTransform(bitmap: Bitmap, transform: ExifTransformType): Bitmap {
    if (transform == ExifTransformType.NONE) return bitmap

    val matrix = Matrix()
    when (transform) {
        ExifTransformType.NONE -> return bitmap
        ExifTransformType.FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifTransformType.ROTATE_180 -> matrix.setRotate(180f)
        ExifTransformType.FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifTransformType.TRANSPOSE -> {
            matrix.setRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_90 -> matrix.setRotate(90f)
        ExifTransformType.TRANSVERSE -> {
            matrix.setRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_270 -> matrix.setRotate(270f)
    }

    return runCatching {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrElse { bitmap }
}

internal fun File.encodeToBase64Streaming(prefix: String): String = inputStream().use { input ->
    encodeBase64Streaming(prefix, length()) { input.copyTo(it) }
}

internal inline fun encodeBase64Streaming(prefix: String, sourceBytes: Long, write: (OutputStream) -> Unit): String {
    // 编码后超过 8 MiB 或长度未知时按段增长，避免按不可信的长度预留大数组。
    if (sourceBytes !in 0L..(6L * 1024 * 1024)) {
        val chunks = Buffer().writeUtf8(prefix)
        Base64.getEncoder().wrap(chunks.outputStream()).use { write(it) }
        return chunks.readString(Charsets.ISO_8859_1)
    }
    val capacity = ((sourceBytes + 2) / 3 * 4).toInt()
    val output = ByteArrayOutputStream(capacity + prefix.length)
    if (prefix.isNotEmpty()) output.write(prefix.toByteArray(Charsets.US_ASCII))
    Base64.getEncoder().wrap(output).use { stream ->
        write(stream)
    }
    return output.toString(Charsets.ISO_8859_1.name())
}

internal fun calculateImageInSampleSize(
    width: Int,
    height: Int,
    maxDimension: Int,
    maxPixels: Long
): Int {
    if (width <= 0 || height <= 0) return 1

    var inSampleSize = 1
    while (
        (height / inSampleSize) > maxDimension ||
        (width / inSampleSize) > maxDimension ||
        (width.toLong() / inSampleSize) * (height.toLong() / inSampleSize) > maxPixels
    ) {
        inSampleSize *= 2
    }
    return inSampleSize
}

private fun File.guessMimeType(): Result<String> = runCatching {
    inputStream().use { input ->
        val bytes = ByteArray(16)
        val read = input.read(bytes)
        if (read < 12) error("File too short to determine MIME type")

        // 判断 HEIF/HEIC/AVIF 格式：ISO-BMFF 容器，"ftyp" box 位于字节 4..8，主品牌码位于 8..12
        // 新手机的 HDR HEIF 照片常用 heix/hevc/mif1/msf1 等品牌码，而非仅 heic，需全部识别
        if (bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp") {
            when (bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII)) {
                "heic", "heix", "heim", "heis",
                "hevc", "hevx", "hevm", "hevs",
                "mif1", "msf1", "heif",
                    -> return@runCatching "image/heic"

                "avif", "avis" -> return@runCatching "image/avif"
            }
        }

        // 判断 JPEG 格式：开头为 0xFF 0xD8
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            return@runCatching "image/jpeg"
        }

        // 判断 PNG 格式：开头为 89 50 4E 47 0D 0A 1A 0A
        if (bytes.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            )
        ) {
            return@runCatching "image/png"
        }

        // 判断WebP格式：开头为 "RIFF" + 4字节长度 + "WEBP"
        if (bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" && bytes.copyOfRange(8, 12)
                .toString(Charsets.US_ASCII) == "WEBP"
        ) {
            return@runCatching "image/webp"
        }

        // 判断 GIF 格式：开头为 "GIF89a" 或 "GIF87a"
        val header = bytes.copyOfRange(0, 6).toString(Charsets.US_ASCII)
        if (header == "GIF89a" || header == "GIF87a") {
            return@runCatching "image/gif"
        }

        error(
            "Failed to guess MIME type: $header, ${
                bytes.joinToString(",") {
                    it.toUByte().toString()
                }
            }"
        )
    }
}

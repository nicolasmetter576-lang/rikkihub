package me.rerere.ai.util

import android.media.ExifInterface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.os.Build
import androidx.core.net.toUri
import me.rerere.ai.ui.UIMessagePart
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.Base64
import kotlin.math.sqrt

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
            if (preserve && send == null && mimeType in supportedTypes) {
                return@runCatching EncodedImage(file.encodeToBase64Streaming(if (withPrefix) "data:$mimeType;base64," else ""), mimeType)
            }
            file.sendableImage(if (originalDetail) send?.copy(compression = null) else send, mimeType).encode(withPrefix)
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

/** 处理好、可以直接发出的图片：要么是磁盘上的文件，要么是内存里的字节。 */
internal sealed interface SendableImage {
    val mimeType: String
    val size: Long

    class Stored(val file: File, override val mimeType: String) : SendableImage {
        override val size get() = file.length()
    }

    class Encoded(val bytes: ByteArray, override val mimeType: String) : SendableImage {
        override val size get() = bytes.size.toLong()
    }
}

private fun SendableImage.encode(withPrefix: Boolean): EncodedImage {
    val prefix = if (withPrefix) "data:$mimeType;base64," else ""
    val encoded = when (this) {
        is SendableImage.Stored -> file.encodeToBase64Streaming(prefix)
        is SendableImage.Encoded -> encodeBase64Streaming(prefix, size) { it.write(bytes) }
    }
    return EncodedImage(encoded, mimeType)
}

// 没有记录处理方式的图片（旧消息）沿用原来的上限和质量
private val LEGACY = ImageCompression(maxEdge = 10_000, quality = 85, keepLongImageWidth = false)
private const val LEGACY_PIXELS = 16_000_000L

// 原图必须转码时只求看不出损失；像素上限防止超大照片解码占满内存
private val TRANSCODE = ImageCompression(maxEdge = 0, quality = 95)
private const val DECODE_PIXELS = 32_000_000L

internal fun File.sendableImage(
    send: ImageSend?,
    mimeType: String = guessMimeType().getOrThrow(),
    render: File.(ImageCompression, Long) -> ByteArray = { compression, maxPixels -> renderImage(compression, maxPixels) },
): SendableImage {
    // GIF 保持原样（可能是动图）
    if (mimeType == "image/gif") return SendableImage.Stored(this, mimeType)

    if (send != null && send.compression == null) {
        originalImage(mimeType, send.stripMetadata)?.let { return it }
    }

    val compression = if (send == null) LEGACY else send.compression ?: TRANSCODE
    val maxPixels = if (send == null) LEGACY_PIXELS else DECODE_PIXELS
    val key = "$absolutePath|${lastModified()}|${length()}|$compression|$maxPixels"
    val rendered = ImageEncodeCache.get(key)?.let { file ->
        runCatching { SendableImage.Stored(file, file.inputStream().use { encodedMimeType(it.read()) }) }.getOrNull()
    } ?: render(compression, maxPixels).let { bytes ->
        ImageEncodeCache.put(key, bytes)
        SendableImage.Encoded(bytes, encodedMimeType(bytes[0].toInt() and 0xFF))
    }
    // 已经够小的图重新编码可能反而变大，这时原图更清晰也更省
    if (send != null && compression.format == ImageSendFormat.AUTO && length() <= rendered.size &&
        imageFacts()?.let { compression.fit(it.width, it.height) == it.width to it.height } == true
    ) originalImage(mimeType, send.stripMetadata)?.let { return it }
    return rendered
}

private fun encodedMimeType(firstByte: Int): String = when (firstByte) {
    0x89 -> "image/png"
    'R'.code -> "image/webp"
    else -> "image/jpeg"
}

/** 各家接口都认 JPEG 和 PNG；其他格式和方向没摆正的图要转码。不抹照片信息时，方向标记也一并保留。 */
private fun File.canSendOriginal(mimeType: String, stripMetadata: Boolean): Boolean =
    (mimeType == "image/jpeg" || mimeType == "image/png") &&
        (!stripMetadata || exifTransform() == ExifTransformType.NONE)

internal fun File.sendsOriginal(send: ImageSend): Boolean =
    send.compression == null && canSendOriginal(guessMimeType().getOrThrow(), send.stripMetadata)

private fun File.originalImage(mimeType: String, stripMetadata: Boolean): SendableImage? {
    if (!canSendOriginal(mimeType, stripMetadata)) return null
    if (!stripMetadata) return SendableImage.Stored(this, mimeType)
    val bytes = readBytes()
    return (if (mimeType == "image/jpeg") stripJpegMetadata(bytes) else stripPngMetadata(bytes))
        ?.let { SendableImage.Encoded(it, mimeType) }
}

private fun File.renderImage(compression: ImageCompression, maxPixels: Long): ByteArray {
    val source = checkNotNull(imageFacts()) { "Failed to decode image: $absolutePath" }
    val (fitWidth, fitHeight) = compression.fit(source.width, source.height)
    val (width, height) = fitImageSize(fitWidth, fitHeight, maxOf(fitWidth, fitHeight), maxPixels)
    val options = BitmapFactory.Options().apply {
        // 先按整数倍粗缩省内存，再精确缩到目标尺寸
        while (source.width / (inSampleSize.coerceAtLeast(1) * 2) >= width &&
            source.height / (inSampleSize.coerceAtLeast(1) * 2) >= height
        ) inSampleSize = inSampleSize.coerceAtLeast(1) * 2
    }
    val decoded = BitmapFactory.decodeFile(absolutePath, options)
        ?: throw IllegalArgumentException("Failed to decode image: $absolutePath")
    val scaled = if (decoded.width > width || decoded.height > height) {
        Bitmap.createScaledBitmap(decoded, width, height, true).also { decoded.recycle() }
    } else decoded
    val upright = applyExifTransform(scaled, exifTransform())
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
    } else this
    val limit = compression.maxKilobytes * 1024L
    var quality = compression.quality
    try {
        while (true) {
            val output = ByteArrayOutputStream()
            check(bitmap.compress(format.toCompressFormat(), quality, output)) { "Failed to compress image" }
            if (limit <= 0 || output.size() <= limit || maxOf(bitmap.width, bitmap.height) <= MIN_SHRINK_EDGE) {
                return output.toByteArray()
            }
            if (format != ImageSendFormat.PNG && quality > MIN_SHRINK_QUALITY) {
                quality = (quality - 10).coerceAtLeast(MIN_SHRINK_QUALITY)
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

private const val MIN_SHRINK_EDGE = 512
private const val MIN_SHRINK_QUALITY = 60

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

private fun File.exifTransform(): ExifTransformType = mapExifOrientationToTransform(
    runCatching {
        ExifInterface(absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
)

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

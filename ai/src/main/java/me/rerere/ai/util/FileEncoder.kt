package me.rerere.ai.util

import me.rerere.ai.ui.UIMessagePart
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.URI
import java.net.URLDecoder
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
    ExifOrientation.FLIP_HORIZONTAL -> ExifTransformType.FLIP_HORIZONTAL
    ExifOrientation.ROTATE_180 -> ExifTransformType.ROTATE_180
    ExifOrientation.FLIP_VERTICAL -> ExifTransformType.FLIP_VERTICAL
    ExifOrientation.TRANSPOSE -> ExifTransformType.TRANSPOSE
    ExifOrientation.ROTATE_90 -> ExifTransformType.ROTATE_90
    ExifOrientation.TRANSVERSE -> ExifTransformType.TRANSVERSE
    ExifOrientation.ROTATE_270 -> ExifTransformType.ROTATE_270
    ExifOrientation.NORMAL,
    ExifOrientation.UNDEFINED
    -> ExifTransformType.NONE

    else -> ExifTransformType.NONE
}

internal fun fileUriToFile(url: String): File? {
    if (!url.startsWith("file://")) return null
    val parsed = runCatching {
        val uri = URI(url)
        if (uri.scheme.equals("file", ignoreCase = true) && !uri.isOpaque) {
            val path = uri.path
            if (!path.isNullOrEmpty()) File(path) else null
        } else {
            null
        }
    }.getOrNull()
    if (parsed != null) return parsed
    val rawPath = url.removePrefix("file://").substringBefore('?').substringBefore('#')
    if (rawPath.isEmpty()) return null
    val decoded = runCatching {
        URLDecoder.decode(rawPath.replace("+", "%2B"), Charsets.UTF_8.name())
    }.getOrDefault(rawPath)
    return File(decoded)
}

fun UIMessagePart.Image.encodeBase64(withPrefix: Boolean = true, preserve: Boolean = false): Result<EncodedImage> = runCatching {
    when {
        this.url.startsWith("file://") -> {
            val file = fileUriToFile(this.url) ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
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
            val file = fileUriToFile(this.url) ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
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
            val file = fileUriToFile(this.url) ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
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
    val file = checkNotNull(fileUriToFile(url))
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
    render: File.(ImageCompression, Long) -> ByteArray = { compression, maxPixels ->
        PlatformImageCodecs.current.renderImage(this, compression, maxPixels)
    },
): SendableImage {
    // GIF 保持原样（可能是动图）
    if (mimeType == "image/gif") return SendableImage.Stored(this, mimeType)

    if (send != null && send.compression == null) {
        originalImage(mimeType, send.stripMetadata)?.let { return it }
    } else if (send == null && mimeType == "image/webp" &&
        !PlatformImageCodecs.current.supportsDecode("image/webp") && imageFacts() != null
    ) {
        return SendableImage.Stored(this, mimeType)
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

/**
 * 各家接口都认 JPEG 和 PNG；其他格式和方向没摆正的图要转码。不抹照片信息时，方向标记也一并保留。
 * 在无 WebP 解码器的纯 JVM 环境里，合法 WebP 原图允许直接透传。
 */
private fun File.canSendOriginal(mimeType: String, stripMetadata: Boolean): Boolean = when (mimeType) {
    "image/jpeg", "image/png" -> !stripMetadata || exifTransform() == ExifTransformType.NONE
    "image/webp" -> !PlatformImageCodecs.current.supportsDecode("image/webp") && imageFacts() != null
    else -> false
}

internal fun File.sendsOriginal(send: ImageSend): Boolean =
    send.compression == null && canSendOriginal(guessMimeType().getOrThrow(), send.stripMetadata)

private fun File.originalImage(mimeType: String, stripMetadata: Boolean): SendableImage? {
    if (!canSendOriginal(mimeType, stripMetadata)) return null
    if (mimeType == "image/webp" || !stripMetadata) return SendableImage.Stored(this, mimeType)
    val bytes = readBytes()
    return (if (mimeType == "image/jpeg") stripJpegMetadata(bytes) else stripPngMetadata(bytes))
        ?.let { SendableImage.Encoded(it, mimeType) }
}

private fun File.exifTransform(): ExifTransformType = mapExifOrientationToTransform(
    PlatformImageCodecs.current.readExifOrientation(this)
)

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

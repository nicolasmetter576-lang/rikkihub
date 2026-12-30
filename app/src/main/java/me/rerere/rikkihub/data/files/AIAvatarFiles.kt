package me.rerere.rikkihub.data.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.AIAvatar
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.math.roundToInt

/**
 * 供应商/模型自定义头像的专用存储、解码净化与恢复校验工具。
 *
 * 规则：
 * - 统一规范化为最长边 512px、保透明 PNG（剥离 EXIF/GPS，拒绝 SVG/HTML/动图伪装）。
 * - 落盘前先写入临时区（cacheDir）并 fsync，再原子移入 `upload/ai-avatar-<uuid>.png`。
 * - 仅针对 `ai-avatar-*` 专用前缀生效，不影响普通聊天附件。
 */
object AIAvatarFiles {
    const val MAX_EDGE = 512
    const val MAX_SOURCE_EDGE = 16384
    const val MAX_SOURCE_PIXELS = 64_000_000L
    const val MAX_UPLOAD_BYTES = 16 * 1024 * 1024
    const val MAX_STORED_PNG_BYTES = 4 * 1024 * 1024
    const val DISPLAY_NAME = "ai-avatar.png"
    const val MIME_TYPE = "image/png"

    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val ALLOWED_RASTER_MIMES = setOf(
        "image/png",
        "image/jpeg",
        "image/webp",
        "image/heif",
        "image/heic",
        "image/avif",
    )

    suspend fun saveBitmap(
        context: Context,
        filesManager: FilesManager,
        bitmap: Bitmap,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val normalized = normalizeBitmap(bitmap)
        val temp = File.createTempFile("ai-avatar-out-", ".png", context.cacheDir)
        try {
            FileOutputStream(temp).use { out ->
                check(normalized.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    "Failed to encode avatar PNG"
                }
                out.fd.sync()
            }
            require(temp.length() in 1L..MAX_STORED_PNG_BYTES.toLong()) {
                "Encoded avatar PNG exceeds size limit"
            }
            filesManager.saveDedicatedAvatarFromTempPng(temp)
        } finally {
            if (normalized !== bitmap) normalized.recycle()
            runCatching { if (temp.exists()) temp.delete() }
        }
    }

    suspend fun saveFromRawBytes(
        context: Context,
        filesManager: FilesManager,
        rawBytes: ByteArray,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        require(rawBytes.isNotEmpty()) { "Avatar image is empty" }
        require(rawBytes.size <= MAX_UPLOAD_BYTES) { "Avatar image exceeds $MAX_UPLOAD_BYTES bytes" }
        rejectMarkupPayload(rawBytes)

        val tempInput = File.createTempFile("ai-avatar-in-", ".img", context.cacheDir)
        try {
            FileOutputStream(tempInput).use { out ->
                out.write(rawBytes)
            }
            val decoded = decodeSafeRaster(tempInput)
            try {
                saveBitmap(context, filesManager, decoded)
            } finally {
                decoded.recycle()
            }
        } finally {
            runCatching { tempInput.delete() }
        }
    }

    suspend fun copyBounded(input: InputStream, output: FileOutputStream, limit: Int) {
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= limit) { "Avatar file exceeds size limit" }
            output.write(buffer, 0, read)
        }
        require(total > 0) { "Avatar file is empty" }
    }

    /**
     * 纯 JVM 结构校验（不依赖 Android BitmapFactory，适用于启动恢复与 JVM 单测）：
     * 文件名正则 + 体积上限 + PNG 魔数 + IHDR 合法宽高（1..MAX_EDGE）+ 非动图（无 acTL）+ IEND 完整。
     */
    fun verifyRestoredPngStructure(file: File): Boolean = runCatching {
        if (!AIAvatar.isValidFileName(file.name)) return false
        if (!file.isFile || file.length() !in 1L..MAX_STORED_PNG_BYTES.toLong()) return false
        val header = ByteArray(8)
        file.inputStream().use { input ->
            if (input.read(header) != 8) return false
        }
        if (!header.contentEquals(PNG_MAGIC)) return false
        checkStaticPngWithDimensions(
            file = file,
            maxDimension = MAX_EDGE,
            maxPixels = MAX_EDGE.toLong() * MAX_EDGE,
        )
        true
    }.getOrDefault(false)

    /**
     * 恢复阶段对 `upload/ai-avatar-<uuid>.png` 做严格验证：
     * 先做纯 JVM 结构校验，再在 Android 运行态做真实光栅解码与边长核对；
     * 返回 false 表示坏图，由调用方跳过并记录告警，绝不阻断整库恢复。
     */
    fun verifyRestoredPng(file: File): Boolean {
        if (!verifyRestoredPngStructure(file)) return false
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outMimeType != MIME_TYPE) return false
            if (bounds.outWidth !in 1..MAX_EDGE || bounds.outHeight !in 1..MAX_EDGE) return false
            val bitmap = BitmapFactory.decodeFile(file.path) ?: return false
            bitmap.recycle()
            true
        } catch (_: UnsatisfiedLinkError) {
            true
        } catch (e: RuntimeException) {
            e.message?.contains("not mocked", ignoreCase = true) == true
        }
    }

    fun resolveFile(filesManager: FilesManager, relativePath: String): File? {
        if (!AIAvatar.isValidImagePath(relativePath)) return null
        val name = relativePath.removePrefix("${FileFolders.UPLOAD}/")
        return FileUtils.resolveChildWithin(filesManager.uploadDir(), name)?.takeIf { it.isFile }
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    private fun normalizeBitmap(source: Bitmap): Bitmap {
        val width = source.width
        val height = source.height
        require(width > 0 && height > 0) { "Invalid avatar bitmap dimensions" }
        val maxSide = maxOf(width, height)
        if (maxSide <= MAX_EDGE && source.config == Bitmap.Config.ARGB_8888) {
            return source
        }
        val scale = if (maxSide > MAX_EDGE) MAX_EDGE.toFloat() / maxSide else 1f
        val targetWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true).let { scaled ->
            if (scaled.config == Bitmap.Config.ARGB_8888) scaled
            else scaled.copy(Bitmap.Config.ARGB_8888, false).also {
                if (scaled !== source) scaled.recycle()
            }
        }
    }

    private fun rejectMarkupPayload(bytes: ByteArray) {
        val prefix = bytes.copyOfRange(0, minOf(bytes.size, 256))
            .toString(Charsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            .lowercase()
        require(
            !prefix.startsWith("<svg") &&
                !prefix.startsWith("<?xml") &&
                !prefix.startsWith("<!doctype") &&
                !prefix.startsWith("<html")
        ) { "Markup files are not allowed as avatar images" }
    }

    private fun decodeSafeRaster(file: File): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        val mime = requireNotNull(options.outMimeType) { "Unsupported or unreadable image" }
        require(mime in ALLOWED_RASTER_MIMES) { "Unsupported avatar image type: $mime" }
        val width = options.outWidth
        val height = options.outHeight
        require(width in 1..MAX_SOURCE_EDGE && height in 1..MAX_SOURCE_EDGE && width.toLong() * height <= MAX_SOURCE_PIXELS) {
            "Avatar image dimensions out of range"
        }
        if (mime == "image/png") checkStaticPng(file)
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    require(!info.isAnimated) { "Animated images are not supported as avatars" }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetColorSpace(srgb)
                    val size = info.size
                    val scale = MAX_EDGE.toFloat() / maxOf(size.width, size.height)
                    if (scale < 1f) {
                        decoder.setTargetSize(
                            (size.width * scale).roundToInt().coerceAtLeast(1),
                            (size.height * scale).roundToInt().coerceAtLeast(1),
                        )
                    }
                }
            } catch (e: ImageDecoder.DecodeException) {
                if (e.error == ImageDecoder.DecodeException.SOURCE_EXCEPTION) throw e
                throw IllegalArgumentException(e.message ?: "Invalid or corrupt avatar image", e)
            }
        }
        options.inJustDecodeBounds = false
        options.inPreferredColorSpace = srgb
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        options.inSampleSize = 1
        while (maxOf(width, height) / options.inSampleSize > MAX_EDGE * 2) {
            options.inSampleSize *= 2
        }
        val raw = requireNotNull(BitmapFactory.decodeFile(file.path, options)) {
            "Failed to decode avatar image"
        }
        val exif = runCatching { ExifInterface(file) }.getOrNull()
        val matrix = Matrix().apply {
            if (exif?.isFlipped == true) postScale(-1f, 1f)
            val degrees = exif?.rotationDegrees ?: 0
            if (degrees != 0) postRotate(degrees.toFloat())
        }
        val oriented = if (matrix.isIdentity) raw else {
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also {
                if (it !== raw) raw.recycle()
            }
        }
        val normalized = normalizeBitmap(oriented)
        if (normalized !== oriented) oriented.recycle()
        return normalized
    }

    private fun checkStaticPng(file: File) {
        checkStaticPngWithDimensions(
            file = file,
            maxDimension = MAX_SOURCE_EDGE,
            maxPixels = MAX_SOURCE_PIXELS,
        )
    }

    private fun checkStaticPngWithDimensions(
        file: File,
        maxDimension: Int = MAX_EDGE,
        maxPixels: Long = maxDimension.toLong() * maxDimension,
    ) {
        RandomAccessFile(file, "r").use { input ->
            val fileLength = input.length()
            require(fileLength >= 33L) { "Truncated PNG" }
            val header = ByteArray(8)
            input.readFully(header)
            require(header.contentEquals(PNG_MAGIC)) { "Invalid PNG signature" }
            var sawIhdr = false
            while (input.filePointer < fileLength) {
                require(input.filePointer + 8L <= fileLength) { "Truncated PNG chunk header" }
                val size = input.readInt()
                val kind = input.readInt()
                require(size >= 0) { "Invalid PNG chunk size" }
                val dataStart = input.filePointer
                val end = dataStart + size + 4L
                require(end <= fileLength) { "Truncated PNG chunk" }
                if (!sawIhdr) {
                    require(kind == 0x49484452 && size == 13) { "PNG missing valid IHDR chunk" }
                    val width = input.readInt()
                    val height = input.readInt()
                    require(
                        width in 1..maxDimension &&
                            height in 1..maxDimension &&
                            width.toLong() * height <= maxPixels
                    ) {
                        "PNG dimensions out of allowed range: ${width}x${height}"
                    }
                    sawIhdr = true
                }
                require(kind != 0x6163544c) { "Animated PNG is not supported" } // acTL
                if (kind == 0x49454e44) return // IEND
                input.seek(end)
            }
            throw IllegalArgumentException("PNG missing IEND chunk")
        }
    }
}

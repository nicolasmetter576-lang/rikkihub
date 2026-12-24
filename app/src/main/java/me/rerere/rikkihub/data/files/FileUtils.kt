package me.rerere.rikkihub.data.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.zip.CRC32
import kotlin.uuid.Uuid

object FileUtils {
    private const val TAG = "FileUtils"
    private val SAFE_EXT_REGEX = Regex("[a-z0-9]{1,16}")

    private val COMMON_MIME_EXTENSIONS = mapOf(
        "image/jpeg" to "jpg",
        "image/jpg" to "jpg",
        "image/png" to "png",
        "image/webp" to "webp",
        "image/gif" to "gif",
        "image/heic" to "heic",
        "image/heif" to "heif",
        "image/avif" to "avif",
        "text/plain" to "txt",
        "text/markdown" to "md",
        "application/json" to "json",
        "application/pdf" to "pdf",
        "application/zip" to "zip",
        "video/mp4" to "mp4",
        "video/webm" to "webm",
        "video/quicktime" to "mov",
        "audio/mpeg" to "mp3",
        "audio/mp4" to "m4a",
        "audio/ogg" to "ogg",
        "audio/wav" to "wav",
    )

    private val COMMON_EXTENSION_MIMES = mapOf(
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "avif" to "image/avif",
        "txt" to "text/plain",
        "md" to "text/markdown",
        "json" to "application/json",
        "pdf" to "application/pdf",
        "zip" to "application/zip",
        "mp4" to "video/mp4",
        "webm" to "video/webm",
        "mov" to "video/quicktime",
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "ogg" to "audio/ogg",
        "wav" to "audio/wav",
    )

    fun buildUuidFileName(displayName: String?, mimeType: String?): String {
        val extFromName = displayName
            ?.substringAfterLast('.', "")
            ?.takeIf { it != displayName }
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.matches(SAFE_EXT_REGEX) }
        val normalizedMime = mimeType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
        val extFromMime = normalizedMime?.let { mime ->
            runCatching { MimeTypeMap.getSingleton()?.getExtensionFromMimeType(mime) }.getOrNull()
                ?.lowercase(Locale.ROOT)
                ?.takeIf { it.matches(SAFE_EXT_REGEX) }
                ?: COMMON_MIME_EXTENSIONS[mime]
        }
        val ext = extFromName ?: extFromMime ?: "bin"
        return "${Uuid.random()}.$ext"
    }

    fun buildRelativePath(folder: String, file: File): String =
        "$folder/${file.name}"

    /**
     * canonical 校验：child 必须是 dir 的直接子文件，且不能是 symlink 别名
     * （canonicalFile 与 absoluteFile 不一致说明路径中有链接/软链指向）。
     * 返回 canonical File；校验失败返回 null。不访问 Android API，可 JVM 单测。
     */
    fun resolveChildWithin(dir: File, childName: String): File? {
        if (childName.isBlank() || childName.contains('/') || childName.contains("..") ||
            childName.contains(File.separatorChar)
        ) {
            return null
        }
        val dirCanonical = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        val child = File(dirCanonical, childName)
        val childCanonical = runCatching { child.canonicalFile }.getOrNull() ?: return null
        // 直接子文件
        if (childCanonical.parentFile != dirCanonical) return null
        // 拒绝 symlink 别名：盘上 canonical 必须等于自身规范化绝对路径
        if (child.exists() && childCanonical != child.absoluteFile) return null
        return childCanonical
    }

    /**
     * Multi-segment canonical ownership check used by managed-file deletes
     * (I1 fix): `relativePath` must resolve to a regular file strictly inside
     * `<filesDir>/<folder>` — rejects `..`, absolute paths, nested escapes and
     * symlink aliases. JVM-only (no Android APIs), unit-testable.
     */
    fun resolveManagedWithin(filesDir: File, folder: String, relativePath: String): File? {
        val expectedPrefix = "$folder/"
        if (!relativePath.startsWith(expectedPrefix)) return null
        val folderCanonical = runCatching {
            File(filesDir, folder).canonicalFile
        }.getOrNull() ?: return null
        val leaf = File(filesDir, relativePath)
        val canonicalLeaf = runCatching { leaf.canonicalFile }.getOrNull() ?: return null
        // Symlink/alias: a canonicalized leaf that differs from its own
        // absolute path resolves through a link — refuse to touch it.
        if (leaf.exists() && canonicalLeaf != leaf.absoluteFile) return null
        val folderPath = folderCanonical.path
        if (!canonicalLeaf.path.startsWith("$folderPath${File.separator}")) return null
        return canonicalLeaf.takeIf { it.isFile }
    }

    fun getRelativePathInFilesDir(filesDir: File, file: File): String? {
        val canonicalFile = runCatching { file.canonicalFile }.getOrNull() ?: return null
        val canonicalFilesDir = runCatching { filesDir.canonicalFile }.getOrNull() ?: return null
        val basePath = canonicalFilesDir.path
        val filePath = canonicalFile.path
        if (!filePath.startsWith("$basePath${File.separator}")) {
            return null
        }
        return canonicalFile.relativeTo(canonicalFilesDir).path.replace(File.separatorChar, '/')
    }

    fun getFileNameFromUri(context: Context, uri: Uri): String? {
        return runCatching {
            var fileName: String? = null
            val projection = arrayOf(
                OpenableColumns.DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME
            )
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val documentDisplayNameIndex =
                        cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (documentDisplayNameIndex != -1) {
                        fileName = cursor.getString(documentDisplayNameIndex)
                    } else {
                        val openableDisplayNameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (openableDisplayNameIndex != -1) {
                            fileName = cursor.getString(openableDisplayNameIndex)
                        }
                    }
                }
            }
            fileName
        }.onFailure {
            Log.w(TAG, "getFileNameFromUri: Failed to query display name for $uri", it)
        }.getOrNull()
    }

    fun getFileMimeType(context: Context, uri: Uri): String? {
        return when (uri.scheme) {
            "content" -> runCatching {
                context.contentResolver.getType(uri)
            }.onFailure {
                Log.w(TAG, "getFileMimeType: Failed to resolve MIME for $uri", it)
            }.getOrNull()
            else -> null
        }
    }

    fun guessMimeType(file: File, fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isNotEmpty()) {
            return runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }.getOrNull()
                ?: COMMON_EXTENSION_MIMES[ext]
                ?: "application/octet-stream"
        }
        return sniffMimeType(file)
    }

    /**
     * 按文件头魔数嗅探主流标准图片格式，返回 `(mimeType, extension)`。
     * 不依赖声明的 MIME 或后缀，防止第三方网关将 JPEG/WebP 伪标为 `data:image/png;base64`。
     */
    fun sniffImageFormat(bytes: ByteArray): Pair<String, String>? {
        if (bytes.startsWithBytes(0xFF, 0xD8, 0xFF)) return "image/jpeg" to "jpg"
        if (bytes.startsWithBytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) return "image/png" to "png"
        if (bytes.size >= 12 && bytes.startsWithBytes(0x52, 0x49, 0x46, 0x46) && bytes.hasAsciiAt(8, "WEBP")) {
            return "image/webp" to "webp"
        }
        if (bytes.size >= 6 && (bytes.hasAsciiAt(0, "GIF87a") || bytes.hasAsciiAt(0, "GIF89a"))) {
            return "image/gif" to "gif"
        }
        return null
    }

    fun sniffImageFormat(file: File): Pair<String, String>? {
        val header = ByteArray(16)
        val read = runCatching {
            FileInputStream(file).use { it.read(header) }
        }.getOrDefault(-1)
        if (read <= 0) return null
        return sniffImageFormat(if (read == header.size) header else header.copyOf(read))
    }

    internal fun isJvmTestEnvironment(fingerprint: String? = Build.FINGERPRINT): Boolean =
        fingerprint == null || fingerprint.equals("robolectric", ignoreCase = true)

    internal fun isJvmAndroidStubError(
        error: Throwable,
        fingerprint: String? = Build.FINGERPRINT,
    ): Boolean = when (error) {
        is UnsatisfiedLinkError -> isJvmTestEnvironment(fingerprint) ||
            error.message?.contains("not mocked", ignoreCase = true) == true
        is RuntimeException -> error.message?.contains("not mocked", ignoreCase = true) == true
        else -> false
    }

    /**
     * 校验字节数组是否为结构完整且可解码的主流标准图片格式，返回 `(mimeType, extension)`。
     * 魔数正确但截断或结构损坏的假 PNG/JPEG/WebP/GIF 会返回 null。
     *
     * Android 上先做容器结构完整性检查，再结合 `BitmapFactory.decodeByteArray` 做完整解码校验；
     * JVM 单测可经 [platformDecoder] 注入校验实现，仅明确 JVM 测试环境（`Build.FINGERPRINT == null` 或
     * `"robolectric"`）或消息含 `"not mocked"` 的 Android stub 异常允许回退容器校验，
     * Android 真机/模拟器上的任何解码异常一律返回 null（fail-closed）。
     */
    fun validateImageBytes(
        bytes: ByteArray,
        platformDecoder: ((ByteArray) -> Boolean)? = null,
    ): Pair<String, String>? = validateImageBytes(
        bytes = bytes,
        buildFingerprint = Build.FINGERPRINT,
        platformDecoder = platformDecoder,
    )

    internal fun validateImageBytes(
        bytes: ByteArray,
        buildFingerprint: String?,
        platformDecoder: ((ByteArray) -> Boolean)? = null,
    ): Pair<String, String>? {
        val format = sniffImageFormat(bytes) ?: return null
        if (!hasValidImageStructure(bytes, format.first)) return null
        val decoded = if (platformDecoder != null) {
            try {
                platformDecoder(bytes)
            } catch (error: UnsatisfiedLinkError) {
                isJvmAndroidStubError(error, buildFingerprint)
            } catch (error: RuntimeException) {
                isJvmAndroidStubError(error, buildFingerprint)
            } catch (_: OutOfMemoryError) {
                false
            }
        } else {
            decodeImageWithBitmapFactory(bytes, buildFingerprint) ?: true
        }
        return if (decoded) format else null
    }

    internal fun hasValidImageStructure(bytes: ByteArray, mimeType: String): Boolean = when (mimeType) {
        "image/png" -> isValidPngStructure(bytes)
        "image/jpeg" -> isValidJpegStructure(bytes)
        "image/webp" -> isValidWebpStructure(bytes)
        "image/gif" -> isValidGifStructure(bytes)
        else -> false
    }

    private fun decodeImageWithBitmapFactory(
        bytes: ByteArray,
        buildFingerprint: String?,
    ): Boolean? {
        val bounds = try {
            BitmapFactory.Options().apply { inJustDecodeBounds = true }
        } catch (error: UnsatisfiedLinkError) {
            return if (isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (error: RuntimeException) {
            return if (isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (_: OutOfMemoryError) {
            return false
        }
        try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        } catch (error: UnsatisfiedLinkError) {
            return if (isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (error: RuntimeException) {
            return if (isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (_: OutOfMemoryError) {
            return false
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        var sampleSize = 1
        while (bounds.outWidth / sampleSize > 1024 || bounds.outHeight / sampleSize > 1024) {
            sampleSize *= 2
        }
        val decodeOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = false
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
        } catch (error: UnsatisfiedLinkError) {
            return if (isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (error: RuntimeException) {
            return if (isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (_: OutOfMemoryError) {
            return false
        } ?: return false
        val valid = bitmap.width > 0 && bitmap.height > 0
        bitmap.recycle()
        return valid
    }

    private fun isValidPngStructure(bytes: ByteArray): Boolean {
        if (bytes.size < 33 || !bytes.startsWithBytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) {
            return false
        }
        var offset = 8
        var hasIhdr = false
        var hasIdat = false
        val crc = CRC32()
        while (offset + 12L <= bytes.size) {
            val chunkLen = readBe32(bytes, offset)
            if (chunkLen < 0) return false
            val nextOffset = offset.toLong() + 12L + chunkLen.toLong()
            if (nextOffset > bytes.size) return false
            for (i in 4 until 8) {
                val c = bytes[offset + i].toInt() and 0xFF
                if (c !in 'A'.code..'Z'.code && c !in 'a'.code..'z'.code) return false
            }
            crc.reset()
            crc.update(bytes, offset + 4, 4 + chunkLen)
            val expectedCrc = readBe32Unsigned(bytes, offset + 8 + chunkLen)
            if (crc.value != expectedCrc) return false
            val chunkType = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            if (!hasIhdr) {
                if (chunkType != "IHDR" || chunkLen != 13) return false
                val width = readBe32(bytes, offset + 8)
                val height = readBe32(bytes, offset + 12)
                if (width <= 0 || height <= 0) return false
                hasIhdr = true
            } else when (chunkType) {
                "IDAT" -> if (chunkLen > 0) hasIdat = true
                "IEND" -> return chunkLen == 0 && hasIdat
            }
            offset = nextOffset.toInt()
        }
        return false
    }

    private fun isValidJpegStructure(bytes: ByteArray): Boolean {
        if (bytes.size < 16 || !bytes.startsWithBytes(0xFF, 0xD8, 0xFF)) return false
        var pos = 2
        var hasSof = false
        var hasSos = false
        var foundEoi = false
        while (pos < bytes.size) {
            if ((bytes[pos].toInt() and 0xFF) != 0xFF) return false
            while (pos < bytes.size && (bytes[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= bytes.size) return false
            val marker = bytes[pos++].toInt() and 0xFF
            if (marker == 0xD9) {
                foundEoi = true
                break
            }
            if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD8) continue
            if (pos + 2 > bytes.size) return false
            val segLen = readBe16(bytes, pos)
            if (segLen < 2 || pos + segLen > bytes.size) return false
            if (marker in JPEG_SOF_MARKERS) {
                if (segLen < 8) return false
                val height = readBe16(bytes, pos + 3)
                val width = readBe16(bytes, pos + 5)
                if (width <= 0 || height <= 0) return false
                hasSof = true
            }
            pos += segLen
            if (marker == 0xDA) {
                hasSos = true
                while (pos < bytes.size) {
                    if ((bytes[pos].toInt() and 0xFF) != 0xFF) {
                        pos++
                        continue
                    }
                    while (pos < bytes.size && (bytes[pos].toInt() and 0xFF) == 0xFF) pos++
                    if (pos >= bytes.size) return false
                    val next = bytes[pos].toInt() and 0xFF
                    if (next == 0x00 || next in 0xD0..0xD7) {
                        pos++
                        continue
                    }
                    pos--
                    break
                }
            }
        }
        return hasSof && hasSos && foundEoi
    }

    private fun isValidWebpStructure(bytes: ByteArray): Boolean {
        if (bytes.size < 20 || !bytes.startsWithBytes(0x52, 0x49, 0x46, 0x46) || !bytes.hasAsciiAt(8, "WEBP")) {
            return false
        }
        val riffSize = readLe32Unsigned(bytes, 4)
        val riffEnd = 8L + riffSize
        if (riffSize < 12L || riffEnd > bytes.size) return false
        var pos = 12L
        var hasImageFrame = false
        while (pos < riffEnd) {
            if (pos + 8L > riffEnd) return false
            val start = pos.toInt()
            val fourCc = String(bytes, start, 4, Charsets.US_ASCII)
            val chunkSize = readLe32Unsigned(bytes, start + 4)
            val dataStart = pos + 8L
            val dataEnd = dataStart + chunkSize
            if (dataEnd > riffEnd) return false
            val ds = dataStart.toInt()
            when (fourCc) {
                "VP8 " -> {
                    if (chunkSize < 10L) return false
                    val isKeyFrame = (bytes[ds].toInt() and 0x01) == 0
                    val hasSyncCode = (bytes[ds + 3].toInt() and 0xFF) == 0x9D &&
                        (bytes[ds + 4].toInt() and 0xFF) == 0x01 &&
                        (bytes[ds + 5].toInt() and 0xFF) == 0x2A
                    val width = readLe16(bytes, ds + 6) and 0x3FFF
                    val height = readLe16(bytes, ds + 8) and 0x3FFF
                    if (!isKeyFrame || !hasSyncCode || width <= 0 || height <= 0) return false
                    hasImageFrame = true
                }
                "VP8L" -> {
                    if (chunkSize < 5L) return false
                    if ((bytes[ds].toInt() and 0xFF) != 0x2F) return false
                    val bits = readLe32Unsigned(bytes, ds + 1)
                    val width = (bits and 0x3FFFL) + 1L
                    val height = ((bits ushr 14) and 0x3FFFL) + 1L
                    if (width <= 0L || height <= 0L) return false
                    hasImageFrame = true
                }
                "VP8X" -> {
                    if (chunkSize != 10L) return false
                    val width = readLe24(bytes, ds + 4) + 1
                    val height = readLe24(bytes, ds + 7) + 1
                    if (width <= 0 || height <= 0) return false
                }
                "ANMF" -> {
                    if (chunkSize < 24L) return false
                    val width = readLe24(bytes, ds + 6) + 1
                    val height = readLe24(bytes, ds + 9) + 1
                    if (width <= 0 || height <= 0) return false
                    hasImageFrame = true
                }
            }
            pos = dataEnd + (chunkSize and 1L)
        }
        return hasImageFrame
    }

    private fun isValidGifStructure(bytes: ByteArray): Boolean {
        if (bytes.size < 14 || (!bytes.hasAsciiAt(0, "GIF87a") && !bytes.hasAsciiAt(0, "GIF89a"))) {
            return false
        }
        val width = readLe16(bytes, 6)
        val height = readLe16(bytes, 8)
        if (width <= 0 || height <= 0) return false
        val packed = bytes[10].toInt() and 0xFF
        val gctSize = if ((packed and 0x80) != 0) 3 * (1 shl ((packed and 0x07) + 1)) else 0
        var pos = 13 + gctSize
        if (pos >= bytes.size) return false
        var hasImageDescriptor = false
        while (pos < bytes.size) {
            when (bytes[pos++].toInt() and 0xFF) {
                0x2C -> {
                    if (pos + 9 > bytes.size) return false
                    val localPacked = bytes[pos + 8].toInt() and 0xFF
                    val lctSize = if ((localPacked and 0x80) != 0) 3 * (1 shl ((localPacked and 0x07) + 1)) else 0
                    pos += 9 + lctSize
                    if (pos >= bytes.size) return false
                    pos++ // LZW minimum code size
                    pos = skipGifSubBlocks(bytes, pos) ?: return false
                    hasImageDescriptor = true
                }
                0x21 -> {
                    if (pos >= bytes.size) return false
                    pos++ // extension label
                    pos = skipGifSubBlocks(bytes, pos) ?: return false
                }
                0x3B -> return hasImageDescriptor
                else -> return false
            }
        }
        return false
    }

    private fun skipGifSubBlocks(bytes: ByteArray, start: Int): Int? {
        var pos = start
        while (pos < bytes.size) {
            val blockSize = bytes[pos++].toInt() and 0xFF
            if (blockSize == 0) return pos
            if (pos + blockSize > bytes.size) return null
            pos += blockSize
        }
        return null
    }

    private val JPEG_SOF_MARKERS = setOf(
        0xC0, 0xC1, 0xC2, 0xC3,
        0xC5, 0xC6, 0xC7,
        0xC9, 0xCA, 0xCB,
        0xCD, 0xCE, 0xCF,
    )

    private fun readBe16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun readBe32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readBe32Unsigned(bytes: ByteArray, offset: Int): Long =
        readBe32(bytes, offset).toLong() and 0xFFFFFFFFL

    private fun readLe16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readLe24(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)

    private fun readLe32Unsigned(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    fun lossyWebpFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Api30CompressFormat.webpLossy()
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }

    fun compressBitmapLossyWebp(bitmap: Bitmap, quality: Int = 90): ByteArray = ByteArrayOutputStream().use {
        check(bitmap.compress(lossyWebpFormat(), quality, it)) { "WebP encoding failed" }
        it.toByteArray()
    }

    fun compressBitmapToJpeg(bitmap: Bitmap, quality: Int = 90): ByteArray = ByteArrayOutputStream().use {
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it)) { "JPEG encoding failed" }
        it.toByteArray()
    }

    fun compressBitmapToPng(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use {
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        it.toByteArray()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private object Api30CompressFormat {
        fun webpLossy(): Bitmap.CompressFormat = Bitmap.CompressFormat.WEBP_LOSSY
    }

    private fun sniffMimeType(file: File): String {
        val header = ByteArray(16)
        val read = runCatching {
            FileInputStream(file).use { input ->
                input.read(header)
            }
        }.getOrDefault(-1)

        if (read <= 0) return "application/octet-stream"

        sniffImageFormat(if (read == header.size) header else header.copyOf(read))?.let { (mime, _) ->
            return mime
        }
        if (header.startsWithBytes(0x89, 0x50, 0x4E, 0x47)) return "image/png"
        if (header.startsWithBytes(0x47, 0x49, 0x46, 0x38)) return "image/gif"
        if (header.startsWithBytes(0x25, 0x50, 0x44, 0x46)) return "application/pdf"
        if (header.startsWithBytes(0x50, 0x4B, 0x03, 0x04)) return "application/zip"
        if (header.startsWithBytes(0x50, 0x4B, 0x05, 0x06)) return "application/zip"
        if (header.startsWithBytes(0x50, 0x4B, 0x07, 0x08)) return "application/zip"
        // HEIF/HEIC/AVIF: ISO-BMFF 容器，"ftyp" box 位于字节 4..8，主品牌码位于 8..12
        if (read >= 12 && header.sliceArray(4..7).toString(Charsets.US_ASCII) == "ftyp") {
            when (header.sliceArray(8..11).toString(Charsets.US_ASCII)) {
                "heic", "heix", "heim", "heis",
                "hevc", "hevx", "hevm", "hevs",
                "mif1", "msf1", "heif",
                    -> return "image/heic"

                "avif", "avis" -> return "image/avif"
            }
        }

        val textSample = runCatching {
            val sample = ByteArray(512)
            FileInputStream(file).use { input ->
                val len = input.read(sample)
                if (len <= 0) return@runCatching null
                sample.copyOf(len)
            }
        }.getOrNull()
        if (textSample != null && isLikelyText(textSample)) {
            return "text/plain"
        }

        return "application/octet-stream"
    }

    private fun isLikelyText(bytes: ByteArray): Boolean {
        var printable = 0
        var total = 0
        bytes.forEach { b ->
            val c = b.toInt() and 0xFF
            total += 1
            if (c == 0x09 || c == 0x0A || c == 0x0D) {
                printable += 1
            } else if (c in 0x20..0x7E) {
                printable += 1
            }
        }
        return total > 0 && printable.toDouble() / total >= 0.8
    }

    private fun ByteArray.startsWithBytes(vararg values: Int): Boolean {
        if (this.size < values.size) return false
        for (i in values.indices) {
            if ((this[i].toInt() and 0xFF) != values[i]) return false
        }
        return true
    }

    private fun ByteArray.hasAsciiAt(offset: Int, ascii: String): Boolean {
        if (offset < 0 || this.size < offset + ascii.length) return false
        for (i in ascii.indices) {
            if ((this[offset + i].toInt() and 0xFF) != ascii[i].code) return false
        }
        return true
    }
}

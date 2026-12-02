package me.rerere.rikkihub.data.files

import android.content.Context
import android.graphics.Bitmap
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

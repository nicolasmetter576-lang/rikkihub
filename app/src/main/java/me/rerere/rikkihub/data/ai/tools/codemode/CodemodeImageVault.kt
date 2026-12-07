package me.rerere.rikkihub.data.ai.tools.codemode

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.files.FilesManager
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64

/**
 * Propagated into nested tool calls inside a Codemode run so `workspace_read_file` image reads
 * stage into [CodemodeImageVault] instead of eagerly writing permanent attachments into [FilesManager].
 */
internal class CodemodeImageVaultElement(
    val vault: CodemodeImageVault,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CodemodeImageVaultElement>
}

/**
 * Per-run temporary image staging vault (`<cacheDir>/codemode_tmp/<runId>/`).
 *
 * - Nested tools (`workspace_read_file`, MCP `ImageContent`) stage images here and receive opaque
 *   handles (`codemode://img/<runId>/N`) — never leaking host paths or huge base64 strings into QuickJS.
 * - Only images explicitly passed by the script to `image(refOrDataUrl)` are committed into
 *   [FilesManager] as `file://` chat attachments when the script finishes.
 * - Every temp file is unconditionally wiped in `commitAndCleanup()` / `discardAll()`.
 */
class CodemodeImageVault(
    runId: String,
    cacheDir: File,
    private val commitToFilesManager: suspend (List<ByteArray>) -> List<String>,
) {
    constructor(
        runId: String,
        cacheDir: File,
        filesManager: FilesManager,
    ) : this(
        runId = runId,
        cacheDir = cacheDir,
        commitToFilesManager = { byteList ->
            filesManager.createChatFilesByByteArrays(byteList).map { it.toString() }
        },
    )

    companion object {
        const val MAX_STAGED_IMAGES = 8
        const val MAX_TOTAL_BYTES = 16L * 1024 * 1024
        const val MAX_SINGLE_IMAGE_BYTES = 8L * 1024 * 1024
        const val MAX_DATA_URL_BYTES = 2L * 1024 * 1024
        private val DATA_URL_REGEX = Regex("""^data:(image/[a-zA-Z0-9.+-]+);base64,(.+)$""", RegexOption.DOT_MATCHES_ALL)
    }

    private data class StagedEntry(
        val handle: String,
        val file: File,
        val mimeType: String,
        val sizeBytes: Long,
    )

    private val safeRunId = runId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(64).ifEmpty { "run" }
    private val stagingDir = File(File(cacheDir, "codemode_tmp"), safeRunId)
    private val entries = ConcurrentHashMap<String, StagedEntry>()
    private val committedOrder = ArrayList<String>()
    private val commitLock = Any()
    private val nextIndex = AtomicInteger(0)
    private val totalBytes = AtomicLong(0L)

    fun stageBytes(bytes: ByteArray, mimeType: String = "image/png"): String {
        val size = bytes.size.toLong()
        require(size > 0L) { "Cannot stage empty image." }
        require(size <= MAX_SINGLE_IMAGE_BYTES) {
            "Image exceeds single-image limit (${MAX_SINGLE_IMAGE_BYTES / (1024 * 1024)} MiB)."
        }
        val idx = nextIndex.incrementAndGet()
        if (idx > MAX_STAGED_IMAGES) {
            error("Codemode staged image quota exceeded (max $MAX_STAGED_IMAGES images per run).")
        }
        val newTotal = totalBytes.addAndGet(size)
        if (newTotal > MAX_TOTAL_BYTES) {
            totalBytes.addAndGet(-size)
            error("Codemode staged image total size exceeded (max ${MAX_TOTAL_BYTES / (1024 * 1024)} MiB per run).")
        }
        stagingDir.mkdirs()
        val ext = extensionForMime(mimeType)
        val file = File(stagingDir, "img_$idx.$ext")
        file.writeBytes(bytes)
        val handle = "codemode://img/$safeRunId/$idx"
        entries[handle] = StagedEntry(handle = handle, file = file, mimeType = mimeType, sizeBytes = size)
        return handle
    }

    fun acceptRequest(request: CodemodeImageRequest): Boolean {
        val ref = request.ref?.trim()?.takeIf { it.isNotEmpty() }
        if (ref != null) {
            if (entries.containsKey(ref)) {
                synchronized(commitLock) {
                    if (ref !in committedOrder) committedOrder += ref
                }
                return true
            }
            return false
        }
        val dataUrl = request.dataUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val match = DATA_URL_REGEX.matchEntire(dataUrl) ?: return false
        val mimeType = match.groupValues[1].lowercase()
        val base64Body = match.groupValues[2].trim()
        val estimatedBytes = (base64Body.length.toLong() * 3L) / 4L
        if (estimatedBytes > MAX_DATA_URL_BYTES) return false
        val decoded = runCatching { Base64.decode(base64Body) }.getOrNull() ?: return false
        if (decoded.isEmpty() || decoded.size.toLong() > MAX_DATA_URL_BYTES) return false
        if (!hasValidImageMagic(decoded)) return false
        val handle = runCatching { stageBytes(decoded, mimeType) }.getOrNull() ?: return false
        synchronized(commitLock) {
            if (handle !in committedOrder) committedOrder += handle
        }
        return true
    }

    suspend fun commitAndCleanup(): List<UIMessagePart.Image> {
        val toCommit = synchronized(commitLock) { committedOrder.toList() }
        return try {
            if (toCommit.isEmpty()) {
                emptyList()
            } else {
                val payloads = toCommit.mapNotNull { handle ->
                    entries[handle]?.file?.takeIf { it.isFile }?.readBytes()
                }
                if (payloads.isEmpty()) {
                    emptyList()
                } else {
                    commitToFilesManager(payloads).map { uri -> UIMessagePart.Image(url = uri) }
                }
            }
        } finally {
            discardAll()
        }
    }

    fun discardAll() {
        entries.clear()
        synchronized(commitLock) { committedOrder.clear() }
        if (stagingDir.exists()) {
            runCatching {
                if (!Files.isSymbolicLink(stagingDir.toPath())) {
                    stagingDir.deleteRecursively()
                }
            }
        }
    }

    private fun extensionForMime(mime: String): String = when (mime.lowercase()) {
        "image/png" -> "png"
        "image/jpeg", "image/jpg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "bin"
    }

    private fun hasValidImageMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        // PNG: 89 50 4E 47
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) return true
        // JPEG: FF D8 FF
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) return true
        // GIF: 47 49 46 38
        if (bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x38.toByte()) return true
        // WEBP: RIFF....WEBP
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() && bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) return true
        return false
    }
}

package me.rerere.rikkihub.data.distill

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FileUtils
import me.rerere.rikkihub.data.sync.restoreGeneration
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

class InvalidDistillCoverException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

data class PublishedDistillCover(
    val coverId: String,
    val file: File,
    val mimeType: String,
    val sizeBytes: Long,
)

data class DistillCoverHandle(
    val coverId: String,
    val file: File,
    val mimeType: String,
    val sizeBytes: Long,
)

class DistillCoverBytes(
    val coverId: String,
    val bytes: ByteArray,
    val mimeType: String,
)

class DistillCoverPin internal constructor(
    val coverIds: Set<String>,
    private val onClose: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            onClose()
        }
    }
}

fun distillStorageRestoreGeneration(noBackupFilesDir: File): String =
    restoreGeneration(noBackupFilesDir)

fun distillStorageRestoreGeneration(context: Context): String =
    restoreGeneration(context.noBackupFilesDir)

object DistillCoverFiles {
    const val DIRECTORY = FileFolders.DISTILL_COVERS

    private val COVER_ID_REGEX = Regex(
        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(webp|png|jpg|jpeg|gif|heic|heif|avif)"
    )

    fun isValidCoverId(coverId: String): Boolean = COVER_ID_REGEX.matches(coverId)

    fun relativePath(coverId: String): String {
        require(isValidCoverId(coverId)) { "Invalid distill cover id" }
        return "$DIRECTORY/$coverId"
    }

    fun mimeTypeForCoverId(coverId: String): String =
        when (coverId.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "webp" -> "image/webp"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "avif" -> "image/avif"
            else -> "application/octet-stream"
        }
}

/**
 * 提炼文风封面存储：
 * - 所有封面存放在受管目录 `files/distill_covers/`，使用应用生成的唯一文件名；
 * - 写入先落同目录私有临时文件、校验并 fsync，登记交接引用后再原子发布，任何失败保留原图；
 * - 备份拍库与孤儿清理通过 [withBackupSnapshotBarrier] 互斥，备份固定清单后在锁外压缩并在 finally 释放引用；
 * - 缺图或单张损坏读取返回 null，不影响正文或其它封面。
 */
class DistillCoverStore internal constructor(
    private val coverDir: File,
    private val contentResolverProvider: (() -> ContentResolver)? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val handoffTtlMillis: Long = DEFAULT_HANDOFF_TTL_MILLIS,
    private val imageValidator: ((ByteArray) -> Boolean)? = null,
) {
    constructor(context: Context) : this(
        coverDir = File(context.filesDir, FileFolders.DISTILL_COVERS),
        contentResolverProvider = { context.applicationContext.contentResolver },
    )

    private sealed interface CoverFileCacheEntry {
        data class Present(val file: File) : CoverFileCacheEntry
        data object Missing : CoverFileCacheEntry
    }

    private val maintenanceMutex = Mutex()
    private val pinLock = Any()
    private val handoffPins = mutableMapOf<String, Long>()
    private val retainedPins = mutableMapOf<String, MutableSet<String>>()
    private val backupPins = mutableMapOf<String, Set<String>>()
    private val activeTempFiles = mutableSetOf<String>()
    private val coverFileCacheLock = Any()
    private var coverFileCacheEpoch = 0L
    private val coverFileCache = object : LinkedHashMap<String, CoverFileCacheEntry>(
        MAX_COVER_FILE_CACHE_ENTRIES,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, CoverFileCacheEntry>?,
        ): Boolean = size > MAX_COVER_FILE_CACHE_ENTRIES
    }

    fun directory(): File = coverDir

    fun resolveCoverFile(coverId: String?): File? {
        if (coverId.isNullOrBlank() || !DistillCoverFiles.isValidCoverId(coverId)) return null
        val epoch = synchronized(coverFileCacheLock) {
            when (val cached = coverFileCache[coverId]) {
                is CoverFileCacheEntry.Present -> return cached.file
                CoverFileCacheEntry.Missing -> return null
                null -> coverFileCacheEpoch
            }
        }
        val resolved = resolveCoverFileUncached(coverId)
        synchronized(coverFileCacheLock) {
            if (coverFileCacheEpoch == epoch) {
                coverFileCache[coverId] = if (resolved != null) {
                    CoverFileCacheEntry.Present(resolved)
                } else {
                    CoverFileCacheEntry.Missing
                }
            }
        }
        return resolved
    }

    fun invalidateCoverCache(coverId: String? = null) {
        synchronized(coverFileCacheLock) {
            coverFileCacheEpoch++
            if (coverId == null) {
                coverFileCache.clear()
            } else {
                coverFileCache.remove(coverId)
            }
        }
    }

    private fun resolveCoverFileUncached(coverId: String): File? {
        val file = FileUtils.resolveChildWithin(coverDir, coverId) ?: return null
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    suspend fun resolveReadableCover(coverId: String?): DistillCoverHandle? = withContext(Dispatchers.IO) {
        val file = resolveCoverFile(coverId) ?: return@withContext null
        if (!file.isFile || file.length() <= 0L) {
            invalidateCoverCache(coverId)
            return@withContext null
        }
        val valid = runCatching { validateExistingCoverFile(file) }.getOrNull() ?: return@withContext null
        val size = file.length()
        if (size <= 0L) {
            invalidateCoverCache(coverId)
            return@withContext null
        }
        DistillCoverHandle(
            coverId = file.name,
            file = file,
            mimeType = valid.first,
            sizeBytes = size,
        )
    }

    suspend fun readCoverBytes(coverId: String?): DistillCoverBytes? = withContext(Dispatchers.IO) {
        val file = resolveCoverFile(coverId) ?: return@withContext null
        val length = file.length()
        if (!file.isFile || length <= 0L) {
            invalidateCoverCache(coverId)
            return@withContext null
        }
        if (length <= MAX_IN_MEMORY_VALIDATION_BYTES) {
            val bytes = runCatching { file.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
                ?: return@withContext null
            val valid = runCatching { validateExistingCoverBytes(file, bytes) }.getOrNull()
                ?: return@withContext null
            return@withContext DistillCoverBytes(
                coverId = file.name,
                bytes = bytes,
                mimeType = valid.first,
            )
        }
        val handle = resolveReadableCover(coverId) ?: return@withContext null
        val bytes = runCatching { handle.file.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: return@withContext null
        DistillCoverBytes(
            coverId = handle.coverId,
            bytes = bytes,
            mimeType = handle.mimeType,
        )
    }

    suspend fun saveCoverFromBytes(
        bytes: ByteArray,
        ownerPin: String? = null,
    ): PublishedDistillCover {
        if (bytes.isEmpty()) throw InvalidDistillCoverException("Empty cover image")
        return saveCoverFromStream(ByteArrayInputStream(bytes), ownerPin = ownerPin)
    }

    suspend fun saveCoverFromUri(
        uri: Uri,
        ownerPin: String? = null,
    ): PublishedDistillCover = withContext(Dispatchers.IO) {
        val resolver = contentResolverProvider?.invoke()
            ?: throw InvalidDistillCoverException("ContentResolver unavailable")
        val input = try {
            resolver.openInputStream(uri)
        } catch (error: SecurityException) {
            throw InvalidDistillCoverException("Cannot read cover uri", error)
        } catch (error: IOException) {
            throw InvalidDistillCoverException("Cannot open cover uri", error)
        } ?: throw InvalidDistillCoverException("Cannot open cover uri")
        input.use { stream ->
            saveCoverFromStream(stream, ownerPin = ownerPin)
        }
    }

    suspend fun saveCoverFromStream(
        input: InputStream,
        ownerPin: String? = null,
    ): PublishedDistillCover = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        check(coverDir.isDirectory || coverDir.mkdirs()) {
            "Cannot create distill cover directory"
        }
        val rawTemp = createTrackedTempFile()
        var transcodedTemp: File? = null
        try {
            FileOutputStream(rawTemp).use { output ->
                val buffer = ByteArray(IO_BUFFER_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
            if (rawTemp.length() <= 0L) {
                throw InvalidDistillCoverException("Empty cover image")
            }
            currentCoroutineContext().ensureActive()
            val prepared = prepareValidatedCoverFile(rawTemp)
            val publishSource = if (prepared.transcodedFile != null) {
                transcodedTemp = prepared.transcodedFile
                rawTemp.delete()
                prepared.transcodedFile
            } else {
                rawTemp
            }
            val coverId = "${Uuid.random()}.${prepared.extension}"
            val target = FileUtils.resolveChildWithin(coverDir, coverId)
                ?: throw InvalidDistillCoverException("Invalid distill cover target")
            currentCoroutineContext().ensureActive()
            registerPublishPins(coverId, ownerPin)
            try {
                moveAtomically(publishSource, target)
            } catch (error: Throwable) {
                rollbackPublishPins(coverId, ownerPin)
                throw error
            }
            val sizeBytes = target.length()
            synchronized(coverFileCacheLock) {
                coverFileCacheEpoch++
                if (sizeBytes > 0L) {
                    coverFileCache[coverId] = CoverFileCacheEntry.Present(target)
                } else {
                    coverFileCache.remove(coverId)
                }
            }
            PublishedDistillCover(
                coverId = coverId,
                file = target,
                mimeType = prepared.mimeType,
                sizeBytes = sizeBytes,
            )
        } finally {
            cleanupTrackedTempFile(rawTemp)
            transcodedTemp?.let(::cleanupTrackedTempFile)
        }
    }

    fun pinForBackup(coverIds: Set<String>): DistillCoverPin {
        val validIds = coverIds.filterTo(linkedSetOf()) { DistillCoverFiles.isValidCoverId(it) }
        val token = Uuid.random().toString()
        synchronized(pinLock) {
            backupPins[token] = validIds
        }
        return DistillCoverPin(validIds) {
            synchronized(pinLock) {
                backupPins.remove(token)
            }
        }
    }

    fun retainCovers(owner: String, coverIds: Set<String>) {
        require(owner.isNotBlank()) { "Pin owner must not be blank" }
        val validIds = coverIds.filterTo(mutableSetOf()) { DistillCoverFiles.isValidCoverId(it) }
        synchronized(pinLock) {
            if (validIds.isEmpty()) {
                retainedPins.remove(owner)
            } else {
                retainedPins[owner] = validIds
            }
        }
    }

    fun releaseRetained(owner: String) {
        synchronized(pinLock) {
            retainedPins.remove(owner)
        }
    }

    fun activePinnedCoverIds(): Set<String> = synchronized(pinLock) {
        val now = nowMillis()
        pruneExpiredHandoffsLocked(now)
        buildSet {
            addAll(handoffPins.keys)
            retainedPins.values.forEach(::addAll)
            backupPins.values.forEach(::addAll)
        }
    }

    suspend fun <T> withBackupSnapshotBarrier(block: suspend () -> T): T =
        maintenanceMutex.withLock { block() }

    /**
     * 清理孤儿封面与崩溃遗留临时文件。
     * 调用方通过 [collectReferencedCoverIds] 提供当前稿、全部历史/定稿版本及撤销保留的封面 ID。
     */
    suspend fun sweepOrphans(
        collectReferencedCoverIds: suspend () -> Set<String>,
        canSweepNow: () -> Boolean = { true },
    ): Int = maintenanceMutex.withLock {
        withContext(Dispatchers.IO) {
            if (!canSweepNow() || !coverDir.isDirectory) return@withContext 0
            val referenced = collectReferencedCoverIds()
                .filterTo(hashSetOf()) { DistillCoverFiles.isValidCoverId(it) }
            val activeTempSnapshot = synchronized(pinLock) { activeTempFiles.toSet() }
            var deleted = 0
            for (file in coverDir.listFiles().orEmpty()) {
                currentCoroutineContext().ensureActive()
                if (!file.isFile) continue
                val name = file.name
                if (name.startsWith(TEMP_PREFIX) && name.endsWith(TEMP_SUFFIX)) {
                    val safeToDelete = synchronized(pinLock) {
                        name !in activeTempSnapshot && name !in activeTempFiles
                    }
                    if (safeToDelete) file.delete()
                    continue
                }
                if (!DistillCoverFiles.isValidCoverId(name) || name in referenced) continue
                val resolved = FileUtils.resolveChildWithin(coverDir, name) ?: continue
                val removed = synchronized(pinLock) {
                    val now = nowMillis()
                    pruneExpiredHandoffsLocked(now)
                    if (isPinnedLocked(name)) false else resolved.delete()
                }
                if (removed) {
                    invalidateCoverCache(name)
                    deleted++
                }
            }
            deleted
        }
    }

    private data class PreparedCover(
        val mimeType: String,
        val extension: String,
        val transcodedFile: File? = null,
    )

    private fun prepareValidatedCoverFile(source: File): PreparedCover {
        validateExistingCoverFile(source)?.let { (mime, ext) ->
            return PreparedCover(mimeType = mime, extension = ext)
        }
        // 魔数命中主流标准格式但结构或解码校验失败说明图片截断/损坏，直接拒绝，避免落盘坏图
        if (FileUtils.sniffImageFormat(source) != null || sniffIsoBmffImageFormat(source) != null) {
            throw InvalidDistillCoverException("Corrupted or invalid cover image")
        }
        // 其余 Android 可解码光栅图（如 BMP）转码为标准 WebP/PNG 后落盘
        val transcoded = transcodeOtherRasterImage(source)
            ?: throw InvalidDistillCoverException("Unsupported cover image format")
        val (bytes, mime, ext) = transcoded
        val temp = createTrackedTempFile()
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            return PreparedCover(mimeType = mime, extension = ext, transcodedFile = temp)
        } catch (error: Throwable) {
            cleanupTrackedTempFile(temp)
            throw error
        }
    }

    private fun validateExistingCoverFile(file: File): Pair<String, String>? {
        val length = file.length()
        if (!file.isFile || length <= 0L) return null
        if (length <= MAX_IN_MEMORY_VALIDATION_BYTES) {
            val bytes = file.readBytes()
            return validateExistingCoverBytes(file, bytes)
        }
        val standardFormat = FileUtils.sniffImageFormat(file)
        if (standardFormat != null) {
            val decoded = decodeFileWithBitmapFactory(file)
            return if (decoded == false) null else standardFormat
        }
        val isoFormat = sniffIsoBmffImageFormat(file) ?: return null
        val decoded = decodeFileWithBitmapFactory(file)
        return if (decoded == false) null else isoFormat
    }

    private fun validateExistingCoverBytes(file: File, bytes: ByteArray): Pair<String, String>? {
        if (bytes.isEmpty()) return null
        val standardFormat = FileUtils.sniffImageFormat(bytes)
        if (standardFormat != null) {
            return FileUtils.validateImageBytes(bytes, platformDecoder = imageValidator)
        }
        val isoFormat = sniffIsoBmffImageFormat(file) ?: return null
        if (imageValidator != null) {
            val ok = try {
                imageValidator.invoke(bytes)
            } catch (error: UnsatisfiedLinkError) {
                FileUtils.isJvmAndroidStubError(error)
            } catch (error: RuntimeException) {
                FileUtils.isJvmAndroidStubError(error)
            } catch (_: OutOfMemoryError) {
                false
            }
            return if (ok) isoFormat else null
        }
        val decoded = decodeFileWithBitmapFactory(file)
        return if (decoded == false) null else isoFormat
    }

    private fun sniffIsoBmffImageFormat(file: File): Pair<String, String>? {
        val header = ByteArray(16)
        val read = runCatching {
            FileInputStream(file).use { it.read(header) }
        }.getOrDefault(-1)
        if (read < 12) return null
        if (String(header, 4, 4, Charsets.US_ASCII) != "ftyp") return null
        val boxSize = ((header[0].toLong() and 0xFFL) shl 24) or
            ((header[1].toLong() and 0xFFL) shl 16) or
            ((header[2].toLong() and 0xFFL) shl 8) or
            (header[3].toLong() and 0xFFL)
        val fileLen = file.length()
        if (boxSize != 1L && (boxSize < 12L || boxSize > fileLen)) return null
        return when (String(header, 8, 4, Charsets.US_ASCII)) {
            "heic", "heix", "heim", "heis",
            "hevc", "hevx", "hevm", "hevs",
            "mif1", "msf1", "heif",
                -> "image/heic" to "heic"
            "avif", "avis" -> "image/avif" to "avif"
            else -> null
        }
    }

    private fun decodeFileWithBitmapFactory(
        file: File,
        buildFingerprint: String? = Build.FINGERPRINT,
    ): Boolean? {
        val bounds = try {
            BitmapFactory.Options().apply { inJustDecodeBounds = true }
        } catch (error: UnsatisfiedLinkError) {
            return if (FileUtils.isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (error: RuntimeException) {
            return if (FileUtils.isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (_: OutOfMemoryError) {
            return false
        }
        try {
            BitmapFactory.decodeFile(file.path, bounds)
        } catch (error: UnsatisfiedLinkError) {
            return if (FileUtils.isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (error: RuntimeException) {
            return if (FileUtils.isJvmAndroidStubError(error, buildFingerprint)) null else false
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
            BitmapFactory.decodeFile(file.path, decodeOptions)
        } catch (error: UnsatisfiedLinkError) {
            return if (FileUtils.isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (error: RuntimeException) {
            return if (FileUtils.isJvmAndroidStubError(error, buildFingerprint)) null else false
        } catch (_: OutOfMemoryError) {
            return false
        } ?: return false
        val valid = bitmap.width > 0 && bitmap.height > 0
        bitmap.recycle()
        return valid
    }

    private fun transcodeOtherRasterImage(file: File): Triple<ByteArray, String, String>? {
        val bounds = try {
            BitmapFactory.Options().apply { inJustDecodeBounds = true }
        } catch (_: Throwable) {
            return null
        }
        try {
            BitmapFactory.decodeFile(file.path, bounds)
        } catch (_: Throwable) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sampleSize > MAX_TRANSCODE_EDGE) {
            sampleSize *= 2
        }
        val decodeOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = false
            inSampleSize = sampleSize
        }
        val bitmap = try {
            BitmapFactory.decodeFile(file.path, decodeOptions)
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            if (!bitmap.hasAlpha()) {
                Triple(FileUtils.compressBitmapLossyWebp(bitmap, quality = 90), "image/webp", "webp")
            } else {
                Triple(FileUtils.compressBitmapToPng(bitmap), "image/png", "png")
            }
        } catch (_: Throwable) {
            null
        } finally {
            bitmap.recycle()
        }
    }

    private fun createTrackedTempFile(): File {
        val name = "$TEMP_PREFIX${Uuid.random()}$TEMP_SUFFIX"
        synchronized(pinLock) {
            activeTempFiles.add(name)
        }
        return File(coverDir, name)
    }

    private fun cleanupTrackedTempFile(file: File) {
        try {
            if (file.exists()) file.delete()
        } finally {
            synchronized(pinLock) {
                activeTempFiles.remove(file.name)
            }
        }
    }

    private fun registerPublishPins(coverId: String, ownerPin: String?) {
        synchronized(pinLock) {
            handoffPins[coverId] = nowMillis() + handoffTtlMillis
            if (!ownerPin.isNullOrBlank()) {
                retainedPins.getOrPut(ownerPin) { mutableSetOf() }.add(coverId)
            }
        }
    }

    private fun rollbackPublishPins(coverId: String, ownerPin: String?) {
        synchronized(pinLock) {
            handoffPins.remove(coverId)
            if (!ownerPin.isNullOrBlank()) {
                val owned = retainedPins[ownerPin]
                if (owned != null) {
                    owned.remove(coverId)
                    if (owned.isEmpty()) retainedPins.remove(ownerPin)
                }
            }
        }
    }

    private fun pruneExpiredHandoffsLocked(now: Long) {
        handoffPins.entries.removeAll { it.value <= now }
    }

    private fun isPinnedLocked(coverId: String): Boolean =
        coverId in handoffPins ||
            retainedPins.values.any { coverId in it } ||
            backupPins.values.any { coverId in it }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    companion object {
        const val DEFAULT_HANDOFF_TTL_MILLIS: Long = 5L * 60L * 1000L
        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val MAX_COVER_FILE_CACHE_ENTRIES = 256
        private const val MAX_IN_MEMORY_VALIDATION_BYTES = 16L * 1024L * 1024L
        private const val MAX_TRANSCODE_EDGE = 2048
        private const val TEMP_PREFIX = ".tmp-cover-"
        private const val TEMP_SUFFIX = ".part"
    }
}

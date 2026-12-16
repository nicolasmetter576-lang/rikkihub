package me.rerere.rikkihub.data.files

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.common.android.appTempFolder
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.sync.BackupManager
import me.rerere.rikkihub.ui.theme.ReadingPaper
import me.rerere.rikkihub.ui.theme.ReadingPicture
import me.rerere.rikkihub.ui.theme.ReadingPreset
import me.rerere.rikkihub.ui.theme.shareCrop
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

private const val MAX_PICK_BYTES = 24 * 1024 * 1024
private const val MAX_EDGE = 2048
private const val QUALITY = 94
private val imageIO = Dispatchers.IO.limitedParallelism(1)
private val lock = Mutex()
private val drafts = Collections.synchronizedMap(WeakHashMap<ReadingDrafts, Unit>())

internal object ReadingFiles {
    const val MAX_ASSET_BYTES = 12 * 1024 * 1024
    val assetName = Regex("[0-9a-f]{64}\\.webp")
    private val cache by lazy {
        object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
        }
    }

    fun references(settings: Settings): Set<String> = settings.appearance.reading.presets.values
        .mapNotNullTo(mutableSetOf()) { it.composition?.asset }

    fun asset(context: Context, name: String): File? {
        if (!assetName.matches(name)) return null
        // Android may expose the same filesDir as /data/user/0 or /data/data. Canonicalize the
        // trusted root before checking the two children for symlinks, just as on import.
        val directory = FileUtils.resolveChildWithin(context.filesDir, FileFolders.READING_BACKGROUNDS) ?: return null
        return FileUtils.resolveChildWithin(directory, name)?.takeIf { it.isFile }
    }

    fun matches(file: File): Boolean =
        file.length() in 1..MAX_ASSET_BYTES.toLong() && assetName.matches(file.name) && file.name == digest(file) + ".webp"

    private fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val count = stream.read(bytes)
                if (count < 0) break
                hash.update(bytes, 0, count)
            }
        }
        return hash.digest().toHexString()
    }

    private fun decodeAsset(file: File): Bitmap {
        require(matches(file))
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outMimeType == "image/webp" && bounds.outWidth in 1..MAX_EDGE && bounds.outHeight in 1..MAX_EDGE)
        checkStatic(file, "image/webp")
        return requireNotNull(BitmapFactory.decodeFile(file.path))
    }

    fun verifyRestore(file: File) {
        decodeAsset(file).recycle()
    }

    fun image(context: Context, name: String): Bitmap? {
        val file = asset(context, name) ?: return null
        cache.get(name)?.let { return it }
        return try {
            decodeAsset(file).also { cache.put(name, it) }
        } catch (_: Exception) {
            null
        }
    }

    fun trimMemory() {
        cache.evictAll()
    }

    suspend fun publish(context: Context, draft: ReadingDrafts, source: File, mime: String?): String {
        val encoded = File.createTempFile("reading-", ".webp", context.appTempFolder)
        try {
            val decoded = decodePhoto(source, mime)
            try {
                currentCoroutineContext().ensureActive()
                encoded.outputStream().use {
                    check(decoded.compress(FileUtils.lossyWebpFormat(), QUALITY, it))
                    it.fd.sync()
                }
            } finally {
                decoded.recycle()
            }
            require(encoded.length() in 1..MAX_ASSET_BYTES.toLong())
            val name = digest(encoded) + ".webp"
            return lock.withLock {
                currentCoroutineContext().ensureActive()
                if (!drafts.containsKey(draft)) throw CancellationException()
                val dir = requireNotNull(FileUtils.resolveChildWithin(context.filesDir, FileFolders.READING_BACKGROUNDS))
                check(dir.isDirectory || dir.mkdirs())
                val target = File(dir, name)
                if (!matches(target)) {
                    Files.move(encoded.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }
                checkNotNull(image(context, name))
                name
            }
        } finally {
            encoded.delete()
        }
    }

    suspend fun sweep(context: Context) = lock.withLock {
        val directory = FileUtils.resolveChildWithin(context.filesDir, FileFolders.READING_BACKGROUNDS) ?: return@withLock
        if (!directory.isDirectory || drafts.isNotEmpty()) return@withLock
        val koin = GlobalContext.get()
        val backup = koin.get<BackupManager>()
        if (backup.isBusy || backup.hasPendingRestore()) return@withLock
        val keep = references(koin.get<SettingsStore>().settingsSnapshot())
        directory.listFiles()?.forEach { file ->
            if (file.name !in keep && assetName.matches(file.name)) {
                cache.remove(file.name)
                file.delete()
            }
        }
    }

    suspend fun copyBounded(input: InputStream, output: OutputStream, limit: Int) {
        val buffer = ByteArray(64 * 1024)
        var size = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            require(size <= limit)
            output.write(buffer, 0, count)
        }
        require(size > 0)
    }

    private fun decodePhoto(file: File, declaredMime: String?): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        val mime = requireNotNull(options.outMimeType)
        require(mime in setOf("image/jpeg", "image/png", "image/webp", "image/heif", "image/avif", "image/heic"))
        require(declaredMime == null || declaredMime == mime)
        val width = options.outWidth
        val height = options.outHeight
        require(width in 1..65535 && height in 1..65535 && width.toLong() * height <= 144_000_000L)
        checkStatic(file, mime)
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                require(!info.isAnimated)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(srgb)
                val size = info.size
                val scale = MAX_EDGE.toFloat() / maxOf(size.width, size.height)
                if (scale < 1f) {
                    decoder.setTargetSize((size.width * scale).roundToInt().coerceAtLeast(1), (size.height * scale).roundToInt().coerceAtLeast(1))
                }
            }
        }
        options.inJustDecodeBounds = false
        options.inPreferredColorSpace = srgb
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        options.inSampleSize = 1
        while (maxOf(width, height) / options.inSampleSize > MAX_EDGE) options.inSampleSize *= 2
        val orientation = ExifInterface(file)
        val raw = requireNotNull(BitmapFactory.decodeFile(file.path, options))
        val matrix = Matrix().apply {
            if (orientation.isFlipped) postScale(-1f, 1f)
            postRotate(orientation.rotationDegrees.toFloat())
        }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also { if (it !== raw) raw.recycle() }
    }

    // Some platform decoders accept an animated PNG or WebP as its first frame.
    private fun checkStatic(file: File, mime: String) {
        if (mime != "image/png" && mime != "image/webp") return
        val png = mime == "image/png"
        RandomAccessFile(file, "r").use { input ->
            if (png) {
                input.seek(8)
            } else {
                input.seek(4)
                require(Integer.reverseBytes(input.readInt()) + 8L == file.length())
                input.seek(12)
            }
            while (input.filePointer < file.length()) {
                val first = input.readInt()
                val second = input.readInt()
                val kind = if (png) second else first
                val size = if (png) first else Integer.reverseBytes(second)
                require(size >= 0)
                val end = input.filePointer + size + if (png) 4 else size % 2
                require(end <= file.length())
                require(kind != 0x6163544c && kind != 0x414e494d && kind != 0x414e4d46) // acTL, ANIM, ANMF
                if (png && kind == 0x49454e44) return // IEND
                input.seek(end)
            }
            require(!png)
        }
    }
}

internal class ReadingShareImage(
    val thumbnail: ImageBitmap,
    internal val encoded: ByteArray,
    internal val picture: ReadingPicture,
    internal val paper: ReadingPaper,
)

internal class ReadingDrafts(context: Context) : AutoCloseable {
    private val app = context.applicationContext

    init {
        drafts[this] = Unit
    }

    private suspend fun <T> readFile(uri: Uri, limit: Int, read: suspend (File) -> T): T = withContext(imageIO) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val file = File.createTempFile("reading-", ".part", app.appTempFolder)
        try {
            requireNotNull(app.contentResolver.openInputStream(uri)).use { input ->
                file.outputStream().use { output -> ReadingFiles.copyBounded(input, output, limit) }
            }
            read(file)
        } finally {
            file.delete()
        }
    }

    suspend fun pick(uri: Uri): String = readFile(uri, MAX_PICK_BYTES) { file ->
        ReadingFiles.publish(app, this, file, null)
    }

    suspend fun importPreset(uri: Uri): ReadingPreset = readFile(uri, ReadingPresetFile.MAX_BYTES) { file ->
        ReadingPresetFile.read(file) { mime ->
            ReadingFiles.publish(app, this, file, mime)
        }
    }

    suspend fun shareImage(paper: ReadingPaper): ReadingShareImage? = withContext(imageIO) {
        if (!paper.canShareImage) return@withContext null
        val name = paper.sharePreset?.composition?.asset ?: return@withContext null
        val source = ReadingFiles.image(app, name) ?: return@withContext null
        val (crop, picture) = paper.shareCrop(source)
        try {
            ensureActive()
            val bytes = FileUtils.compressBitmapLossyWebp(crop, QUALITY)
            val options = BitmapFactory.Options().apply {
                inSampleSize = Integer.highestOneBit(maxOf(1, maxOf(crop.width, crop.height) / 256))
            }
            val thumbnail = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
            ReadingShareImage(thumbnail.asImageBitmap(), bytes, picture, paper)
        } finally {
            if (crop !== source) crop.recycle()
        }
    }

    suspend fun exportPreset(
        uri: Uri,
        preset: ReadingPreset,
        paper: ReadingPaper,
        image: ReadingShareImage?,
    ) = withContext(imageIO) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        if (image != null) {
            require(paper.canShareImage && paper === image.paper)
            val shown = requireNotNull(paper.sharePreset)
            require(preset == shown.copy(style = shown.style.copy(name = preset.style.name)))
            require(ReadingFiles.asset(app, requireNotNull(preset.composition?.asset))?.let(ReadingFiles::matches) == true)
        }
        ReadingPresetFile.write(preset, image) {
            ensureActive()
            requireNotNull(app.contentResolver.openOutputStream(uri, "wt"))
        }
    }

    suspend fun commit(block: suspend () -> Boolean): Boolean = lock.withLock {
        currentCoroutineContext().ensureActive()
        if (!drafts.containsKey(this)) throw CancellationException()
        withContext(NonCancellable) { block() }
    }

    override fun close() {
        drafts.remove(this)
        GlobalContext.get().get<AppScope>().launch(Dispatchers.IO) {
            runCatching { ReadingFiles.sweep(app) }
                .onFailure { Log.w("ReadingFiles", "Unable to reclaim unused backgrounds", it) }
        }
    }
}

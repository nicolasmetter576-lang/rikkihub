package me.rerere.rikkihub.data.distill

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FileUtils
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

object DistillMaterialFiles {
    const val DIRECTORY = FileFolders.DISTILL_MATERIALS

    private val NAME = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(text|orig)")

    fun isValidName(name: String): Boolean = NAME.matches(name)

    /** Finds all valid material filenames embedded inside a serialized checkpoint payload. */
    fun extractValidNames(text: String): Sequence<String> = NAME.findAll(text).map { it.value }
}

/**
 * Private files behind imported materials. A published file never changes, so copies of a style can
 * share it. Text is stored as UTF-16LE: a UTF-16 offset is a byte position, and any range of a whole
 * book can be read without loading the rest.
 *
 * Publishing a file together with its database row, sweeping, and taking a backup snapshot all run
 * inside [exclusive], so none of them can see a file that is not referenced yet.
 */
class DistillMaterialStore internal constructor(private val directory: File) {
    constructor(context: Context) : this(File(context.filesDir, DistillMaterialFiles.DIRECTORY))

    private val mutex = Mutex()
    private val sweepListeners = CopyOnWriteArrayList<() -> Unit>()

    fun addOnSweepListener(listener: () -> Unit): AutoCloseable {
        sweepListeners.add(listener)
        return AutoCloseable { sweepListeners.remove(listener) }
    }
    private val backupPins = HashMap<String, Set<String>>()
    private val writeEpoch = AtomicLong(0L)

    /** Monotonic epoch incremented on every published material file or sweep deletion. */
    val textWriteEpoch: Long
        get() = writeEpoch.get()

    fun directory(): File = directory

    suspend fun <T> exclusive(block: suspend () -> T): T = mutex.withLock { block() }

    fun resolve(name: String?): File? {
        if (name == null || !DistillMaterialFiles.isValidName(name)) return null
        return FileUtils.resolveChildWithin(directory, name)?.takeIf { it.isFile }
    }

    /** Call inside [exclusive] together with the row that references the returned name. */
    fun publishText(text: String): String = publish("text") { target ->
        val buffer = ByteBuffer.allocate(IO_CHARS * Char.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 0
        while (offset < text.length) {
            val end = minOf(offset + IO_CHARS, text.length)
            buffer.clear()
            buffer.asCharBuffer().put(text, offset, end)
            target.write(buffer.array(), 0, (end - offset) * Char.SIZE_BYTES)
            offset = end
        }
    }

    /** Call inside [exclusive] together with the row that references the returned name. */
    fun publishOriginal(source: File): String = publish("orig") { target ->
        source.inputStream().use { it.copyTo(target) }
    }

    /** Reads half-open UTF-16 ranges in order, or null when the file is gone. */
    fun readText(name: String, ranges: List<DistillTextRange>): List<String>? {
        val file = resolve(name) ?: return null
        return RandomAccessFile(file, "r").use { input ->
            val length = (input.length() / Char.SIZE_BYTES).toInt()
            ranges.map { range ->
                val start = range.start.coerceIn(0, length)
                val bytes = ByteArray((range.end.coerceIn(start, length) - start) * Char.SIZE_BYTES)
                input.seek(start.toLong() * Char.SIZE_BYTES)
                input.readFully(bytes)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer().toString()
            }
        }
    }

    /**
     * Adjusts [offset] so it never falls between a UTF-16 surrogate pair in [name], without loading
     * the whole file into memory.
     */
    fun snapSurrogateOffset(name: String, offset: Int, biasForward: Boolean = false): Int {
        val file = resolve(name) ?: return offset.coerceAtLeast(0)
        return RandomAccessFile(file, "r").use { input ->
            val length = (input.length() / Char.SIZE_BYTES).toInt()
            snapSurrogateOffsetInFile(input, length, offset, biasForward)
        }
    }

    /** Runs [block] against a single open handle so snapping many range boundaries avoids repeated opens. */
    internal fun <T> withSurrogateSnapper(
        name: String,
        block: (snap: (offset: Int, biasForward: Boolean) -> Int) -> T,
    ): T {
        val file = resolve(name) ?: return block { offset, _ -> offset.coerceAtLeast(0) }
        return RandomAccessFile(file, "r").use { input ->
            val length = (input.length() / Char.SIZE_BYTES).toInt()
            block { offset, biasForward -> snapSurrogateOffsetInFile(input, length, offset, biasForward) }
        }
    }

    private fun snapSurrogateOffsetInFile(
        input: RandomAccessFile,
        length: Int,
        offset: Int,
        biasForward: Boolean,
    ): Int {
        val clamped = offset.coerceIn(0, length)
        if (clamped <= 0 || clamped >= length) return clamped
        val bytes = ByteArray(2 * Char.SIZE_BYTES)
        input.seek((clamped - 1).toLong() * Char.SIZE_BYTES)
        input.readFully(bytes)
        val chars = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer()
        return if (chars.get(0).isHighSurrogate() && chars.get(1).isLowSurrogate()) {
            if (biasForward) clamped + 1 else clamped - 1
        } else {
            clamped
        }
    }

    /** Runs [block] against a single open UTF-16LE handle for sequential sliding-window reads. */
    internal fun <T> withOpenTextFile(
        name: String,
        block: (
            fileCharLength: Int,
            snap: (offset: Int, biasForward: Boolean) -> Int,
            readSlice: (start: Int, end: Int) -> String,
        ) -> T,
    ): T? {
        val file = resolve(name) ?: return null
        return RandomAccessFile(file, "r").use { input ->
            val fileChars = (input.length() / Char.SIZE_BYTES).toInt()
            block(
                fileChars,
                { offset, biasForward -> snapSurrogateOffsetInFile(input, fileChars, offset, biasForward) },
                { rawStart, rawEnd ->
                    val start = rawStart.coerceIn(0, fileChars)
                    val end = rawEnd.coerceIn(start, fileChars)
                    if (start >= end) {
                        ""
                    } else {
                        val bytes = ByteArray((end - start) * Char.SIZE_BYTES)
                        input.seek(start.toLong() * Char.SIZE_BYTES)
                        input.readFully(bytes)
                        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer().toString()
                    }
                },
            )
        }
    }

    /** Deletes a freshly published file inside [exclusive] when its database transaction did not commit it. */
    internal fun deleteUncommitted(name: String?) {
        resolve(name)?.delete()
    }

    /** Keeps [names] on disk until closed, while an archive is being written outside [exclusive]. */
    fun pinForBackup(names: Set<String>): AutoCloseable {
        val token = Uuid.random().toString()
        synchronized(backupPins) { backupPins[token] = names }
        return AutoCloseable { synchronized(backupPins) { backupPins.remove(token) } }
    }

    suspend fun sweep(referenced: suspend () -> Set<String>, canSweepNow: () -> Boolean) = exclusive {
        withContext(Dispatchers.IO) {
            if (!canSweepNow()) return@withContext
            val keep = referenced() + synchronized(backupPins) { backupPins.values.flatten() }
            var deletedAny = false
            directory.listFiles().orEmpty().filter { it.isFile && it.name !in keep }.forEach {
                if (it.delete()) deletedAny = true
            }
            if (deletedAny) {
                writeEpoch.incrementAndGet()
                for (listener in sweepListeners) {
                    runCatching { listener() }
                }
            }
        }
    }

    private fun publish(extension: String, write: (FileOutputStream) -> Unit): String {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create distill material directory" }
        val name = "${Uuid.random()}.$extension"
        val temporary = File(directory, "$name.part")
        try {
            FileOutputStream(temporary).use { output ->
                write(output)
                output.fd.sync()
            }
            check(temporary.renameTo(File(directory, name))) { "Cannot publish distill material" }
            writeEpoch.incrementAndGet()
        } finally {
            temporary.delete()
        }
        return name
    }

    private companion object {
        const val IO_CHARS = 64 * 1024
    }
}

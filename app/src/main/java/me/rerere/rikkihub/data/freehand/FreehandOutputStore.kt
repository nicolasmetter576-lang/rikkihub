package me.rerere.rikkihub.data.freehand

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

internal class FreehandOutputStore(
    private val root: File,
    private val commandLimit: Long = 32L shl 20,
    private val conversationLimit: Long = 128L shl 20,
    private val appLimit: Long = 512L shl 20,
) {
    internal data class Stream(
        val file: File,
        val bytes: Long,
        val saved: Long,
        val partial: Boolean,
        val binary: Boolean,
        val head: String,
        val tail: String,
        val chars: Long,
    ) {
        private val demand get() = if (binary) 0 else chars.coerceAtMost(PREVIEW.toLong()).toInt()
        fun budget(other: Stream) = minOf(demand, PREVIEW - minOf(PREVIEW / 2, other.demand))

        fun preview(limit: Int): String {
            if (binary) return "[二进制输出 · $bytes 字节]"
            if (chars <= limit) return head
            val first = head.take(limit / 2).dropLastWhile { it.isHighSurrogate() }
            val last = tail.takeLast(limit - limit / 2).dropWhile { it.isLowSurrogate() }
            return "$first\n[… 共 $bytes 字节 …]\n$last"
        }
    }

    private val outputs = File(root, "freehand-outputs")
    private val exchange = File(root, "freehand-exchange")

    private fun usage(dir: File, conversation: String): Pair<Long, Long> {
        var total = 0L
        var chat = 0L
        val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        for (workspace in dir.listFiles().orEmpty()) {
            for (folder in workspace.listFiles().orEmpty()) {
                if (Files.isSymbolicLink(folder.toPath())) continue
                val files = if (dir == exchange) File(folder, "outputs") else folder
                if (Files.isSymbolicLink(files.toPath())) continue
                for (file in files.listFiles().orEmpty()) {
                    if (Files.isSymbolicLink(file.toPath()) || !file.isFile) continue
                    if (dir == outputs && file.lastModified() < cutoff && file !in active &&
                        !File(exchange, "${workspace.name}/${folder.name}/outputs/${file.name}").exists()
                    ) file.delete()
                    val length = file.length()
                    total += length
                    if (folder.name.substringBefore(".task-") == conversation) chat += length
                }
            }
        }
        return total to chat
    }

    private fun remaining(owner: String): Long {
        val conversation = owner.substringBefore(".task-")
        val (total, chat) = usage(outputs, conversation)
        val (copies, local) = usage(exchange, conversation)
        return minOf(appLimit - total - copies - reservations.values.sum(),
            conversationLimit - chat - local - (reservations[conversation] ?: 0)).coerceAtLeast(0)
    }

    fun copyReadback(stream: Stream, exchangeDir: File): File = synchronized(active) {
        check(!stream.partial && stream.file.length() == stream.bytes && remaining(exchangeDir.name) >= stream.bytes)
        val dir = File(exchangeDir, "outputs")
        check(!Files.isSymbolicLink(dir.toPath()) && (dir.isDirectory || dir.mkdir()))
        val target = File(dir, stream.file.name)
        Files.copy(stream.file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        check(target.length() == stream.bytes)
        target
    }

    fun ensureReadback(
        workspace: String,
        conversation: String,
        fileName: String,
        exchangeDir: File,
        materialize: Boolean,
    ): Boolean = synchronized(active) {
        val target = File(exchangeDir, "outputs/$fileName")
        if (!Files.isSymbolicLink(target.toPath()) && target.isFile) return@synchronized true
        val source = File(outputs, "$workspace/$conversation/$fileName")
        if (Files.isSymbolicLink(source.toPath()) || !source.isFile) return@synchronized false
        val size = source.length()
        if (remaining(conversation) < size) return@synchronized false
        if (!materialize) return@synchronized true
        val dir = File(exchangeDir, "outputs")
        if (Files.isSymbolicLink(dir.toPath()) || (!dir.isDirectory && !dir.mkdirs())) return@synchronized false
        runCatching {
            Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            target.length() == size
        }.getOrDefault(false)
    }

    suspend fun capture(
        workspace: String, conversation: String, execution: String, stdout: InputStream, stderr: InputStream,
    ): Pair<Stream, Stream> = coroutineScope {
        val dir = File(outputs, "$workspace/$conversation")
        val chat = conversation.substringBefore(".task-")
        val out = File(dir, "$execution.stdout")
        val err = File(dir, "$execution.stderr")
        val quota = synchronized(active) {
            val reserve = minOf(commandLimit, remaining(conversation))
            active.addAll(listOf(out, err))
            reservations[chat] = (reservations[chat] ?: 0) + reserve
            reserve
        }
        val left = java.util.concurrent.atomic.AtomicLong(quota)
        try {
            val first = async(Dispatchers.IO) { drain(stdout, out, left) }
            val second = async(Dispatchers.IO) { drain(stderr, err, left) }
            first.await() to second.await()
        } finally {
            synchronized(active) {
                active.removeAll(listOf(out, err))
                val rest = reservations.getValue(chat) - quota
                if (rest == 0L) reservations.remove(chat) else reservations[chat] = rest
            }
        }
    }

    private fun drain(input: InputStream, file: File, left: java.util.concurrent.atomic.AtomicLong): Stream {
        var sink = runCatching {
            file.parentFile!!.mkdirs()
            Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW).buffered()
        }.getOrNull()
        var partial = sink == null
        var bytes = 0L
        val tee = object : FilterInputStream(input) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val n = super.read(buffer, offset, length)
                if (n <= 0) return n
                bytes += n
                if (!partial) {
                    val count = left.getAndAdd(-n.toLong()).coerceIn(0, n.toLong()).toInt()
                    if (runCatching { sink!!.write(buffer, offset, count) }.isFailure || count < n) partial = true
                }
                return n
            }
        }
        val head = StringBuilder(PREVIEW)
        val tail = CharArray(PREVIEW / 2)
        var chars = 0L
        var invalid = 0L
        var binary = false
        try {
            tee.reader(Charsets.UTF_8).use { reader ->
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    head.append(buf, 0, minOf(PREVIEW - head.length, n))
                    for (index in 0 until n) {
                        val c = buf[index]
                        if (c == '\u0000') binary = true
                        if (c == '\uFFFD') invalid++
                        tail[(chars++ % tail.size).toInt()] = c
                    }
                }
            }
        } catch (_: java.io.IOException) {
            partial = true
        } finally {
            if (runCatching { sink?.close() }.isFailure) partial = true
        }
        val offset = (chars % tail.size).toInt()
        val end = if (chars < tail.size) tail.concatToString(0, offset)
            else tail.concatToString(offset) + tail.concatToString(0, offset)
        val saved = file.length()
        return Stream(file, bytes, saved, partial || bytes != saved, binary || invalid * 20 > chars,
            head.toString(), end, chars)
    }

    private companion object {
        const val PREVIEW = 16_000
        val active = mutableSetOf<File>()
        val reservations = mutableMapOf<String, Long>()
    }
}

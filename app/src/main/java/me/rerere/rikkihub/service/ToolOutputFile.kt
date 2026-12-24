package me.rerere.rikkihub.service

import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** An output reference belongs to the app. Neither a card nor a client can supply a filesystem path. */
internal class ToolOutputFile(private val root: File, private val file: File) {
    @Serializable
    data class Proof(val identity: String, val size: Long, val sha256: String, val readable: Long = size)

    class Preview private constructor(val start: ByteArray, val end: ByteArray, val size: Long, val code: Int) {
        companion object {
            private const val header = "The tool's output was truncated due to being too long. You can find the full output in a file at file://"
            private const val separator = ".\n\nHere is a preview with the middle of the output truncated:\n"
            private val marker = Regex("""\n<truncated (\d+) of (\d+) bytes from the middle of the output>\n""")
            private val location = Regex(
                """(?:/\.rikkihub-agy/antigravity-cli|/root/\.gemini/antigravity-cli)/brain/([\w-]+)/\.system_generated/steps/(\d+)/output\.txt""",
            )

            fun parse(result: String, sid: String?, step: Int?): Preview? {
                if (!result.startsWith(header)) return null
                val path = result.substringBefore(separator).removePrefix(header)
                val fields = location.matchEntire(path)?.groupValues ?: return null
                if (Uuid.parseOrNull(fields[1])?.toString() != fields[1] || sid != null && sid != fields[1] ||
                    step != null && step.toString() != fields[2]
                ) return null
                val body = result.substringAfter(separator, "")
                val code = exit.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: return null
                val omitted = marker.findAll(body).singleOrNull() ?: return null
                val missing = omitted.groupValues[1].toLongOrNull() ?: return null
                val size = omitted.groupValues[2].toLongOrNull() ?: return null
                val start = body.substring(0, omitted.range.first).toByteArray()
                val end = body.substring(omitted.range.last + 1).toByteArray()
                if (start.isEmpty() || end.isEmpty() || missing <= 0 || size - missing != (start.size + end.size).toLong()) return null
                return Preview(start, end, size, code)
            }
        }
    }

    private fun stamp(stat: StructStat): String {
        require(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L)
        return CliPrompts.hash(listOf(
            file.path, stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime, stat.st_ctime,
            if (Build.VERSION.SDK_INT >= 27) stat.st_mtim.tv_nsec else null,
            if (Build.VERSION.SDK_INT >= 27) stat.st_ctim.tv_nsec else null,
        ).joinToString("\u0000"))
    }

    private fun identity(): String {
        require(file.startsWith(root) && file.canonicalFile == file)
        var dir = file.parentFile
        while (dir != null && dir != root) {
            require(OsConstants.S_ISDIR(Os.lstat(dir.path).st_mode))
            dir = dir.parentFile
        }
        require(dir == root)
        return stamp(Os.lstat(file.path))
    }

    fun current(proof: Proof) = identity() == proof.identity

    /** Authenticate the opened inode and the original bytes, including the part omitted from the tool response. */
    suspend fun read(
        preview: Preview? = null, partial: Boolean = false, copy: ((ByteArray, Int) -> Unit)? = null,
    ): Proof {
        val before = identity()
        val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
            OsConstants.O_CLOEXEC or OsConstants.O_NONBLOCK, 0)
        try {
            val stat = Os.fstat(fd)
            require(before == stamp(stat))
            val size = stat.st_size
            if (preview != null) require(size == preview.size)
            val buffer = ByteArray(64 * 1024)
            val hash = MessageDigest.getInstance("SHA-256")
            val decoder = Charsets.UTF_8.newDecoder()
            val input = ByteBuffer.allocate(buffer.size + 4)
            val output = CharBuffer.allocate(input.capacity())
            var offset = 0L
            while (offset < size) {
                currentCoroutineContext().ensureActive()
                val n = Os.pread(fd, buffer, 0, minOf(size - offset, buffer.size.toLong()).toInt(), offset)
                require(n > 0)
                if (preview != null) {
                    for (i in 0 until minOf(n.toLong(), preview.start.size - offset).coerceAtLeast(0L).toInt()) {
                        require(buffer[i] == preview.start[offset.toInt() + i])
                    }
                    val tail = size - preview.end.size
                    if (offset + n > tail) {
                        for (i in maxOf(0L, tail - offset).toInt() until n) require(buffer[i] == preview.end[(offset + i - tail).toInt()])
                    }
                }
                input.put(buffer, 0, n)
                input.flip()
                output.clear()
                val result = decoder.decode(input, output, !partial && offset + n == size)
                require(result.isUnderflow)
                input.compact()
                for (i in 0 until output.position()) require(output[i] != '\u0000')
                hash.update(buffer, 0, n)
                copy?.invoke(buffer, n)
                offset += n
            }
            require(before == stamp(Os.fstat(fd)) && before == identity())
            return Proof(before, size, hash.digest().toHexString(), size - input.position())
        } finally {
            Os.close(fd)
        }
    }

    /** The private copy has no directory entry even on process death. A mounted guest copy is never used for browsing. */
    suspend fun snapshot(privateDir: File, proof: Proof): RandomAccessFile {
        val temp = File.createTempFile("view-", ".tmp", privateDir)
        val handle = RandomAccessFile(temp, "rw")
        try {
            check(temp.delete())
            check(read(partial = proof.readable != proof.size) { bytes, count -> handle.write(bytes, 0, count) } == proof)
            if (proof.readable != proof.size) handle.setLength(proof.readable)
            return handle
        } catch (e: Throwable) {
            handle.close()
            throw e
        } finally {
            temp.delete()
        }
    }

    companion object {
        private val exit = Regex("""(?i)^\s*command exited with code[ \t]+(-?\d+)\b""")

        fun commandText(output: JsonElement?, fallback: String = ""): String = when (output) {
            is JsonObject -> output.str("output") ?: output.str("result")
                ?: if ("stdout" in output || "stderr" in output) "" else fallback
            is JsonPrimitive -> output.content
            else -> fallback
        }

        private fun reportedExit(envelope: JsonObject, output: JsonElement?, text: String): Int? {
            for (part in listOfNotNull(envelope, output as? JsonObject)) {
                val code = (part["exitCode"] as? JsonPrimitive)?.intOrNull ?: (part["exit_code"] as? JsonPrimitive)?.intOrNull
                if (code != null) return code
            }
            return exit.find(text)?.groupValues?.get(1)?.toIntOrNull()
        }

        // A completed tool response can merely announce a background task. Require the terminal
        // envelope and its separate numeric exit, never a match inside stdout or content.
        private val backgroundExit = Regex("""^Duration: [^\r\n]+\r?\nCommand exited with code (-?\d+)\.(?:\r?\n|$)""")

        fun backgroundResult(update: JsonObject): String? {
            val output = update.obj("rawOutput") ?: return null
            val code = (output["exit_code"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
            val status = update.str("status")
            if (status != "completed" && !(status == "failed" && code != 0)) return null
            val text = output.str("output") ?: return null
            val header = backgroundExit.find(text) ?: return null
            return text.takeIf { header.groupValues[1].toIntOrNull() == code }
        }

        fun exitCode(envelope: JsonObject, output: JsonElement?, text: String, sid: String?): Int? =
            reportedExit(envelope, output, text) ?: Preview.parse(text, sid, step = null)?.code

        fun postExit(payload: JsonObject): Int? {
            val output = payload["toolResponse"] ?: payload["toolOutput"] ?: payload["result"]
            val text = commandText(output)
            reportedExit(payload, output, text)?.let { return it }
            // Only a paired hook with the actual step can settle a lease for truncated output.
            val sid = payload.str("conversationId") ?: return null
            val step = (payload["stepIdx"] as? JsonPrimitive)?.intOrNull ?: return null
            return Preview.parse(text, sid, step)?.code
        }

        // Positional reads permit simultaneous Android and Web searches without sharing a cursor.
        private fun RandomAccessFile.bytes(offset: Long, count: Int): ByteArray {
            val bytes = ByteArray(count)
            val body = ByteBuffer.wrap(bytes)
            while (body.hasRemaining()) check(channel.read(body, offset + body.position()) > 0)
            return bytes
        }

        private suspend fun find(file: RandomAccessFile, offset: Long, needle: ByteArray): Long? {
            val prefix = IntArray(needle.size)
            var matched = 0
            for (i in 1 until needle.size) {
                while (matched > 0 && needle[matched] != needle[i]) matched = prefix[matched - 1]
                if (needle[matched] == needle[i]) matched++
                prefix[i] = matched
            }
            matched = 0
            var pos = offset
            val total = file.length()
            while (pos < total) {
                currentCoroutineContext().ensureActive()
                val bytes = file.bytes(pos, minOf(64 * 1024L, total - pos).toInt())
                for (b in bytes) {
                    while (matched > 0 && needle[matched] != b) matched = prefix[matched - 1]
                    if (needle[matched] == b) matched++
                    pos++
                    if (matched == needle.size) return pos - matched
                }
            }
            return null
        }

        suspend fun page(file: RandomAccessFile, request: ResultRequest, partial: Boolean): ResultPage {
            val total = file.length()
            val base = ResultPage(if (partial) "partial" else "ready", available = true, total = total)
            if (total == 0L) return base.copy(start = 0, endExclusive = 0, text = "", reason = "empty")
            val offset = request.offset.coerceIn(0, total)
            val limit = request.limit.coerceIn(4, 64 * 1024)
            val query = if (request.action == "find") request.needle?.takeIf { it.length in 1..4096 }?.toByteArray()
                ?: return base.copy(reason = "invalid_query") else null
            val match = if (query != null) find(file, offset, query) ?: return base.copy(reason = "not_found") else null
            val position = if (match == null) offset else maxOf(0, match - maxOf(0, limit - checkNotNull(query).size) / 3)
            val origin = maxOf(0L, position - 3)
            val buffer = file.bytes(origin, minOf(total - origin, maxOf(limit, query?.size ?: 0) + 4L).toInt())
            fun boundary(index: Int): Int {
                var i = index
                while (i in buffer.indices && i > 0 && buffer[i].toInt() and 0xc0 == 0x80) i--
                return i
            }
            val start = boundary((position - origin).toInt())
            val desired = maxOf(start + limit, if (match != null) (match - origin).toInt() + checkNotNull(query).size else 0)
            val end = boundary(minOf(buffer.size, desired))
            return base.copy(
                start = origin + start, endExclusive = origin + end, nextOffset = (origin + end).takeIf { it < total },
                text = buffer.decodeToString(start, end, throwOnInvalidSequence = true), match = match,
            )
        }
    }
}

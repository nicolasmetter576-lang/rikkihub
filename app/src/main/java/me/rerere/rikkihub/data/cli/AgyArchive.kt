package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** Never open the live CLI database in SQLite. Recovery, side files and corruption handling
 * must be confined to a disposable private copy, including when the CLI is still running. */
internal object AgyArchive {
    private const val MAX_FILE_BYTES = 64L * 1024 * 1024
    private const val MAX_PAYLOAD_BYTES = 12 * 1024 * 1024
    private const val MAX_GEN_METADATA_ROWS = 512
    private const val CHUNK = 256 * 1024

    data class Prior(val sequence: Long, val boundary: String, val digest: String)
    data class Result(
        val trajectory: String,
        val previous: Prior?,
        val digest: String?,
        val steps: Map<Int, JsonObject>,
        val generation: JsonObject?,
        val generationIndex: Int?,
        val gap: String?,
    )
    class Limit : Exception()

    private class Source(private val dir: File, private val name: String) {
        private val file = File(dir, name)
        private val stat = try {
            Os.lstat(file.path)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) throw e
            null
        }
        val size = stat?.st_size ?: 0L

        private fun verify() {
            val current = try {
                Os.lstat(file.path)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.ENOENT) throw e
                null
            }
            require(current?.st_ino == stat?.st_ino && current?.st_dev == stat?.st_dev && current?.st_size == stat?.st_size)
            if (current != null) {
                require(OsConstants.S_ISREG(current.st_mode) && current.st_nlink == 1L && file.canonicalFile == file)
            }
        }

        fun copyOrVerify(target: File?, buffer: ByteArray, active: () -> Boolean): ByteArray {
            require(active())
            verify()
            if (stat == null || size == 0L) return byteArrayOf()
            val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
                OsConstants.O_CLOEXEC or OsConstants.O_NONBLOCK, 0)
            try {
                val opened = Os.fstat(fd)
                require(opened.st_dev == stat.st_dev && opened.st_ino == stat.st_ino && opened.st_size == size)
                val hash = MessageDigest.getInstance("SHA-256")
                target?.let(::FileOutputStream).use { output ->
                    var offset = 0L
                    while (offset < size) {
                        require(active())
                        val n = Os.pread(fd, buffer, 0, minOf(size - offset, buffer.size.toLong()).toInt(), offset)
                        require(n > 0)
                        output?.write(buffer, 0, n)
                        hash.update(buffer, 0, n)
                        offset += n
                    }
                }
                verify()
                return hash.digest()
            } finally {
                Os.close(fd)
            }
        }
    }

    fun read(
        scratch: File,
        filesDir: File,
        dataDir: File,
        sessionId: String,
        after: Int,
        steps: List<JsonObject>,
        fork: Boolean,
        prior: (session: String, trajectory: String, fork: Boolean) -> Prior?,
    ): Result = withSnapshot(scratch, filesDir, dataDir, sessionId) { db ->
        db.extract(sessionId, after, steps, fork, prior)
    }

    private fun <T> withSnapshot(
        scratch: File, filesDir: File, dataDir: File, sessionId: String,
        active: () -> Boolean = { true },
        block: (SQLiteDatabase) -> T,
    ): T {
        require(Uuid.parse(sessionId).toString() == sessionId)
        require(dataDir.name == "antigravity-cli")
        // Android can alias the application data directory. Resolve only that trusted prefix,
        // never a user-controlled descendant in the workspace or board profile.
        val app = filesDir.canonicalFile
        val path = dataDir.absoluteFile
        val local = if (path.startsWith(filesDir)) app.resolve(path.relativeTo(filesDir)) else path
        require(local.startsWith(app))
        val dir = File(local, "conversations")
        require(dir.isDirectory)
        require(dir.canonicalFile == dir)
        val main = Source(dir, "$sessionId.db")
        val wal = Source(dir, "$sessionId.db-wal")
        require(main.size > 0 && !File(dir, "$sessionId.db-journal").exists())
        if (main.size > MAX_FILE_BYTES || wal.size > MAX_FILE_BYTES - main.size) throw Limit()
        val copy = File(scratch, "archive.db")
        require(scratch.mkdir())
        try {
            val buffer = ByteArray(CHUNK)
            val dbHash = main.copyOrVerify(copy, buffer, active)
            val walHash = wal.copyOrVerify(File(scratch, "archive.db-wal"), buffer, active)
            require(dbHash.contentEquals(main.copyOrVerify(null, buffer, active)))
            require(walHash.contentEquals(wal.copyOrVerify(null, buffer, active)))
            require(active() && !File(dir, "$sessionId.db-journal").exists())
            return SQLiteDatabase.openDatabase(copy.path, null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS, { }).use(block)
        } finally {
            scratch.deleteRecursively()
        }
    }

    fun inspectDelivery(
        scratch: File,
        root: File,
        dataDir: File,
        sessionId: String,
        after: Int,
        expected: String,
        trace: List<JsonObject>?,
        allowMissingConversationId: Boolean = false,
        media: List<String> = emptyList(),
        active: () -> Boolean,
    ): AgyGenerationEvidence.Scan? = withSnapshot(scratch, root, dataDir, sessionId, active) { db ->
        val trajectory = db.rawQuery("SELECT trajectory_id,cascade_id FROM trajectory_meta LIMIT 2", null).use {
            if (!it.moveToFirst() || it.count != 1 || it.getString(1) != sessionId) return@withSnapshot null
            Uuid.parse(it.getString(0)).toString()
        }
        var remaining = MAX_PAYLOAD_BYTES
        fun payload(index: Int, kind: Int, format: Int, size: Long): AgyProto {
            if (!active() || format != 0 || size !in 1L..remaining.toLong()) throw Limit()
            remaining -= size.toInt()
            val body = AgyProto(db.readPayload("steps", "step_payload", index, size.toInt()))
            val ref = requireNotNull(body.message(5)?.message(20))
            require(body.number(1) == kind.toLong() && ref.text(1) == trajectory && ref.text(4) == sessionId &&
                (ref.number(2) ?: 0L) == index.toLong())
            return body
        }

        val steps = mutableListOf<AgyHistoryRewriter.Step>()
        var nextGeneration = Long.MAX_VALUE
        db.rawQuery(
            """SELECT idx,step_type,step_format,length(step_payload) FROM steps
               WHERE idx > ? ORDER BY idx LIMIT 4097""", arrayOf(after.toString()),
        ).use { rows ->
            while (rows.moveToNext()) {
                val index = rows.getInt(0)
                val kind = rows.getInt(1)
                if (rows.position >= 4096 || index != after + 1 + rows.position) return@withSnapshot null
                val row = trace?.getOrNull(rows.position)
                if (row != null && ((row["step_index"] ?: row["stepIndex"]) as? JsonPrimitive)?.intOrNull != index) {
                    return@withSnapshot null
                }
                val body = payload(index, kind, rows.getInt(2), rows.getLong(3))
                val meta = requireNotNull(body.message(5))
                val explicit = kind == 14 && meta.number(3) == 4L
                if (row != null && explicit != (row.str("type") == "USER_INPUT" && row.str("source") == "USER_EXPLICIT")) {
                    return@withSnapshot null
                }
                if (row?.str("type") == "PLANNER_RESPONSE" && kind != 15) return@withSnapshot null
                if (explicit) {
                    if (steps.isNotEmpty()) {
                        nextGeneration = meta.message(20)?.number(3) ?: 0L
                        break
                    }
                    val input = body.message(19) ?: return@withSnapshot null
                    if (meta.text(12).isNullOrBlank() || body.number(4) != 3L || input.text(2).orEmpty() != expected ||
                        row != null && (row.str("status") != "DONE" || !AgyGenerationEvidence.matchesUserLog(row, expected))
                    ) return@withSnapshot null
                    val attachments = input.messages(9)
                    if (attachments.size != media.size) return@withSnapshot null
                    if (attachments.isNotEmpty()) {
                        val dir = File(dataDir.canonicalFile, "brain/$sessionId/.user_uploaded")
                        if (!dir.startsWith(root.canonicalFile) || dir.canonicalFile != dir) return@withSnapshot null
                        val buffer = ByteArray(CHUNK)
                        for ((position, part) in attachments.withIndex()) {
                            val name = part.text(5)?.substringAfterLast('/') ?: return@withSnapshot null
                            if (!name.startsWith("uploaded_media_") || !active()) return@withSnapshot null
                            val source = Source(dir, name)
                            if (source.size !in 1..MAX_FILE_BYTES ||
                                source.copyOrVerify(null, buffer, active).toHexString() != media[position]
                            ) return@withSnapshot null
                        }
                    }
                } else if (steps.isEmpty()) continue
                if (kind == 15 && meta.text(12).isNullOrBlank()) return@withSnapshot null
                steps += AgyHistoryRewriter.Step(index, kind, row ?: JsonObject(emptyMap()), body)
            }
        }
        val user = steps.firstOrNull() ?: return@withSnapshot null
        val start = user.payload.message(5)?.message(20)?.number(3) ?: 0L
        val answers = steps.filter { it.kind == 15 }.associateBy { it.index }
        val records = mutableMapOf<Int, AgyProto?>()
        // The step reference is the generation cursor before this user input. Index all calls
        // once, including ambiguous ones, while the transient generation bodies still exist.
        val latest = runCatching {
            var latest = -1
            db.rawQuery(
                """SELECT idx,length(data) FROM gen_metadata WHERE idx >= ? AND idx < ? ORDER BY idx
                   LIMIT ${MAX_GEN_METADATA_ROWS + 1}""", arrayOf(start.toString(), nextGeneration.toString()),
            ).use { rows ->
                if (rows.count > MAX_GEN_METADATA_ROWS) throw Limit()
                while (rows.moveToNext()) {
                    val size = rows.getLong(1)
                    if (!active() || size !in 1L..remaining.toLong()) throw Limit()
                    remaining -= size.toInt()
                    latest = rows.getInt(0)
                    val row = AgyProto(db.readPayload("gen_metadata", "data", latest, size.toInt()))
                    for (number in row.numbers(2)) {
                        if (number !in 0L..Int.MAX_VALUE.toLong()) throw Limit()
                        val index = number.toInt()
                        val answer = answers[index] ?: continue
                        val generation = answer.payload.message(5)?.message(20)?.number(3) ?: 0L
                        records[index] = row.takeIf { index !in records && generation == latest.toLong() }
                    }
                }
            }
            latest
        }.getOrNull()
        if (latest == null) records.clear()
        if (!active()) return@withSnapshot null
        AgyGenerationEvidence.scan(sessionId, expected, steps, records, latest, allowMissingConversationId) { requests ->
            // Bind numbered entries to the ordered suffix of actual explicit steps, including
            // repeated requests. A label or a string match in the prose summary proves nothing.
            runCatching {
                var position = requests.lastIndex
                db.rawQuery(
                    """SELECT idx,step_format,length(step_payload) FROM steps
                       WHERE step_type=14 AND idx<=? ORDER BY idx DESC LIMIT 4096""",
                    arrayOf(user.index.toString()),
                ).use { rows ->
                    while (position >= 0 && rows.moveToNext()) {
                        val index = rows.getInt(0)
                        val body = if (index == user.index) user.payload else payload(index, 14, rows.getInt(1), rows.getLong(2))
                        if (body.message(5)?.number(3) != 4L) continue
                        val text = requests[position].text(1) ?: break
                        if (body.number(4) != 3L || text != body.message(19)?.text(2)) break
                        position--
                    }
                }
                position < 0
            }.getOrDefault(false)
        }
    }

    private fun SQLiteDatabase.extract(
        sessionId: String,
        after: Int,
        steps: List<JsonObject>,
        fork: Boolean,
        prior: (String, String, Boolean) -> Prior?,
    ): Result {
        rawQuery("""SELECT name,sql FROM sqlite_master WHERE type='table' AND
            name IN ('trajectory_meta','steps','parent_references','gen_metadata')""", null).use {
            require(it.count == 4)
            while (it.moveToNext()) require(it.getString(1).startsWith("CREATE TABLE ", ignoreCase = true))
        }
        val trajectory = rawQuery("SELECT trajectory_id,cascade_id FROM trajectory_meta LIMIT 2", null).use {
            require(it.moveToFirst() && it.count == 1 && it.getString(1) == sessionId)
            Uuid.parse(it.getString(0)).toString()
        }
        val previous = when {
            after < 0 -> null
            fork -> rawQuery("SELECT data FROM parent_references WHERE length(data) BETWEEN 1 AND 512 LIMIT 2", null).use {
                require(it.moveToFirst() && it.count == 1)
                val ref = AgyProto(it.getBlob(0))
                require((ref.number(2) ?: 0L) == after.toLong() && ref.number(3) == after + 1L)
                val parent = Uuid.parse(requireNotNull(ref.text(6))).toString()
                require(parent != sessionId)
                prior(parent, Uuid.parse(requireNotNull(ref.text(1))).toString(), true)
            }
            else -> prior(sessionId, trajectory, false)
        }
        val through = after + steps.size
        val newest = compileStatement("SELECT max(idx) FROM steps").use { it.simpleQueryForLong() }
        require(through in 0 until Int.MAX_VALUE && newest >= through)
        val trusted = after < 0 || previous != null
        var digest = if (fork) "" else previous?.digest.orEmpty()
        val first = if (fork && trusted) 0 else after + 1
        if (through - first >= 4096) throw Limit()
        var remaining = MAX_PAYLOAD_BYTES
        var planner: Int? = null
        var complete = trusted
        var gap = if (!trusted) "ARCHIVE_HISTORY" else null
        val evidence = mutableMapOf<Int, JsonObject>()
        rawQuery("""SELECT idx,step_type,step_format,length(step_payload) FROM steps
            WHERE idx BETWEEN ? AND ? ORDER BY idx""", arrayOf(first.toString(), through.toString())).use { rows ->
            require(rows.count == through - first + 1)
            while (rows.moveToNext()) {
                val index = rows.getInt(0)
                val type = rows.getInt(1)
                require(index == first + rows.position && rows.getInt(2) == 0)
                val size = rows.getLong(3)
                if (size !in 1L..remaining.toLong()) throw Limit()
                remaining -= size.toInt()
                val bytes = readPayload("steps", "step_payload", index, size.toInt())
                if (trusted) {
                    digest = MessageDigest.getInstance("SHA-256").run {
                        update(digest.encodeToByteArray())
                        digest(bytes).toHexString()
                    }
                }
                if (index <= after) {
                    if (index == after) require(digest == previous?.digest)
                    continue
                }
                val step = steps[index - after - 1]
                require(((step["step_index"] ?: step["stepIndex"]) as? JsonPrimitive)?.intOrNull == index)
                val logClipped = verifyStep(step, index, type, bytes, sessionId, trajectory)
                if (logClipped) gap = gap ?: "TRANSCRIPT_TRUNCATED"
                if (type == 15) planner = index
                if (type != 15 && type != 23 || !complete && type == 23) continue
                val item = runCatching { AgyStepEvidence.extract(step, type, bytes, sessionId) }.getOrNull()
                if (item != null) evidence[index] = item
                else {
                    complete = false
                    gap = gap ?: "ARCHIVE_PARTIAL"
                }
            }
        }
        // A queued observation may run after the following prompt started. Its earlier steps
        // still belong to this turn, but the latest generation may no longer do so.
        val generation = planner?.takeIf { complete && newest == through.toLong() && it in evidence }?.let { index ->
            rawQuery("SELECT idx,length(data) FROM gen_metadata ORDER BY idx DESC LIMIT 1", null).use { row ->
                if (!row.moveToFirst()) return@let null
                val size = row.getLong(1)
                if (size !in 1L..remaining.toLong()) {
                    gap = "ARCHIVE_LIMIT"
                    return@let null
                }
                val bytes = readPayload("gen_metadata", "data", row.getInt(0), size.toInt())
                val item = runCatching { AgyGenerationEvidence.extract(sessionId, index, bytes) }.getOrNull()
                    ?: return@let null
                val step = steps[index - after - 1]
                val id = evidence[index]?.str("modelSessionId")
                if (step.str("model") != item.str("model") || id != null && id != item.str("sessionId")) {
                    gap = "ARCHIVE_CONFLICT"
                    return@let null
                }
                item
            }
        }
        if (planner != null && generation == null && gap == null) gap = "ARCHIVE_PARTIAL"
        return Result(trajectory, previous, digest.takeIf { complete }, evidence, generation, planner, gap)
    }

    /** Verifies a step against its SQLite payload. Returns true when transcript_full.jsonl clipped a valid USER_INPUT. */
    private fun verifyStep(
        step: JsonObject, index: Int, type: Int, bytes: ByteArray, sessionId: String, trajectory: String,
    ): Boolean {
        val payload = AgyProto(bytes)
        require(payload.number(1) == type.toLong())
        val metadata = requireNotNull(payload.message(5))
        val ref = requireNotNull(metadata.message(20))
        require(ref.text(1) == trajectory && ref.text(4) == sessionId && (ref.number(2) ?: 0L) == index.toLong())
        val logged = step.str("type")
        val expected = when (type) {
            14 -> "USER_INPUT"
            15 -> "PLANNER_RESPONSE"
            17 -> "ERROR_MESSAGE"
            23 -> "CHECKPOINT"
            101 -> "SYSTEM_MESSAGE"
            132 -> "GENERIC"
            else -> throw IllegalArgumentException()
        }
        require(logged == expected)
        if (type == 14) {
            val text = requireNotNull(step.str("content"))
            val actual = text.substringBeforeLast("\n</USER_REQUEST>\n<ADDITIONAL_METADATA>").removePrefix("<USER_REQUEST>\n")
            val saved = requireNotNull(payload.message(19)).text(2).orEmpty()
            // agy omits these command-escaping characters in its transcript.
            if (saved == actual || saved.replace("\u200B", "").replace("\u2060", "") == actual) return false
            // Preserve valid step_payload and subsequent gen_metadata when agy clipped the transcript log.
            require(AgyGenerationEvidence.matchesClippedUserPrefix(text, saved))
            return true
        }
        return false
    }

    // CursorWindow may be smaller than a single tool reply or prompt. Read each BLOB in bounded slices.
    private fun SQLiteDatabase.readPayload(table: String, column: String, index: Int, length: Int): ByteArray {
        val result = ByteArray(length)
        var pos = 0
        while (pos < length) {
            rawQuery("SELECT substr($column,?,?) FROM $table WHERE idx=?",
                arrayOf((pos + 1).toString(), CHUNK.toString(), index.toString())).use {
                require(it.moveToFirst())
                val part = it.getBlob(0)
                require(part.isNotEmpty())
                part.copyInto(result, pos)
                pos += part.size
            }
        }
        return result
    }
}

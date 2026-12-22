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

        fun copyOrVerify(target: File?, buffer: ByteArray): ByteArray {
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
    ): Result {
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
            val dbHash = main.copyOrVerify(copy, buffer)
            val walHash = wal.copyOrVerify(File(scratch, "archive.db-wal"), buffer)
            require(dbHash.contentEquals(main.copyOrVerify(null, buffer)))
            require(walHash.contentEquals(wal.copyOrVerify(null, buffer)))
            require(!File(dir, "$sessionId.db-journal").exists())
            return SQLiteDatabase.openDatabase(copy.path, null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS, { }).use { db ->
                db.extract(sessionId, after, steps, fork, prior)
            }
        } finally {
            scratch.deleteRecursively()
        }
    }

    /** Read-only local check of the latest turn's gen_metadata vs full step_payload in a disposable copy. */
    fun inspectLatestUserDelivery(
        scratch: File,
        filesDir: File,
        dataDir: File,
        sessionId: String,
        afterStep: Int,
    ): AgyGenerationEvidence.PartialUserDelivery? {
        if (runCatching { Uuid.parse(sessionId).toString() == sessionId }.getOrDefault(false).not()) return null
        if (dataDir.name != "antigravity-cli") return null
        val app = filesDir.canonicalFile
        val path = dataDir.absoluteFile
        val local = if (path.startsWith(filesDir)) app.resolve(path.relativeTo(filesDir)) else path
        if (!local.startsWith(app)) return null
        val dir = File(local, "conversations")
        if (!dir.isDirectory || dir.canonicalFile != dir) return null
        val main = Source(dir, "$sessionId.db")
        val wal = Source(dir, "$sessionId.db-wal")
        if (main.size <= 0L || File(dir, "$sessionId.db-journal").exists()) return null
        if (main.size > MAX_FILE_BYTES || wal.size > MAX_FILE_BYTES - main.size) return null
        val copy = File(scratch, "archive.db")
        if (!scratch.mkdir()) return null
        return try {
            val buffer = ByteArray(CHUNK)
            val dbHash = main.copyOrVerify(copy, buffer)
            val walHash = wal.copyOrVerify(File(scratch, "archive.db-wal"), buffer)
            if (!dbHash.contentEquals(main.copyOrVerify(null, buffer)) ||
                !walHash.contentEquals(wal.copyOrVerify(null, buffer)) ||
                File(dir, "$sessionId.db-journal").exists()
            ) return null
            SQLiteDatabase.openDatabase(
                copy.path, null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS, { },
            ).use { db ->
                val okSession = db.rawQuery("SELECT cascade_id FROM trajectory_meta LIMIT 2", null).use {
                    it.moveToFirst() && it.count == 1 && it.getString(0) == sessionId
                }
                if (!okSession) return@use null
                var userIndex: Int? = null
                var userSize = 0L
                var plannerIndex: Int? = null
                db.rawQuery(
                    """SELECT idx,step_type,step_format,length(step_payload) FROM steps
                       WHERE idx > ? AND step_type IN (14,15) ORDER BY idx""",
                    arrayOf(afterStep.toString()),
                ).use { rows ->
                    while (rows.moveToNext()) {
                        if (rows.getInt(2) != 0) continue
                        val idx = rows.getInt(0)
                        val type = rows.getInt(1)
                        if (type == 14) {
                            userIndex = idx
                            userSize = rows.getLong(3)
                        } else if (type == 15 && userIndex != null) {
                            plannerIndex = idx
                        }
                    }
                }
                val uIdx = userIndex ?: return@use null
                val pIdx = plannerIndex ?: return@use null
                if (userSize !in 1L..MAX_PAYLOAD_BYTES.toLong()) return@use null
                val stepBytes = db.readPayload("steps", "step_payload", uIdx, userSize.toInt())
                val savedUserText = AgyProto(stepBytes).message(19)?.text(2).orEmpty()
                if (savedUserText.isEmpty()) return@use null
                db.rawQuery("SELECT idx,length(data) FROM gen_metadata ORDER BY idx DESC LIMIT 4", null).use { rows ->
                    while (rows.moveToNext()) {
                        val genIdx = rows.getInt(0)
                        val genSize = rows.getLong(1)
                        if (genSize !in 1L..MAX_PAYLOAD_BYTES.toLong()) continue
                        val genBytes = db.readPayload("gen_metadata", "data", genIdx, genSize.toInt())
                        val genUserText = AgyGenerationEvidence.extractUserInputText(sessionId, pIdx, uIdx, genBytes)
                            ?: continue
                        return@use AgyGenerationEvidence.detectTruncatedUserInput(genUserText, uIdx, savedUserText)
                    }
                    null
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            scratch.deleteRecursively()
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

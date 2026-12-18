package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.system.OsConstants
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Operates exclusively on an unpublished, session-local copy. Discard the entire copy on any error. */
internal object AgyHistoryRewriter {
    data class Entry(
        val assistant: Boolean,
        val before: String,
        val after: String = before,
        val selectionChanged: Boolean = false,
    )

    private const val USER = 14
    private const val RESPONSE = 15
    private const val RETRY = 17
    private const val CHECKPOINT = 23
    private const val MAX_DB_BYTES = 64L * 1024 * 1024

    private val retryFields = setOf("step_index", "source", "type", "status", "error", "error_code", "created_at")
    private val reset = Regex("""read tcp [0-9a-fA-F.:\[\]%]+->[0-9a-fA-F.:\[\]%]+: read: connection reset by peer$""")

    // Only a numbered connection reset in an otherwise complete text turn is removable.
    // Do not print the diagnostic, which can contain a request URL.
    internal fun verifyRetry(payload: AgyProto, row: JsonObject, nextAttempt: Int) {
        require(nextAttempt > 0 && row.keys == retryFields && row.str("source") == "SYSTEM" &&
            row.str("type") == "ERROR_MESSAGE" && row.str("status") == "DONE" && row["error_code"] == JsonPrimitive(2))
        require(payload.fields() == setOf(1, 4, 5, 24))
        val metadata = requireNotNull(payload.message(5))
        require(metadata.fields() == setOf(1, 3, 8, 12, 20, 26, 35) && metadata.number(3) == 5L)
        val reason = requireNotNull(payload.message(24))
        require(reason.fields() == setOf(3, 6) && reason.number(6) == 4L)
        val detail = requireNotNull(reason.message(3))
        require(detail.fields() == setOf(2, 6, 7) && detail.hasSingleNonEmptyField(6) && detail.number(7) == 2L)
        val error = requireNotNull(row.str("error"))
        require(error == detail.text(2) && error.startsWith("API error (attempt $nextAttempt): ") &&
            '\n' !in error && '\r' !in error && reset.containsMatchIn(error))
    }

    private val failedFields = setOf(
        "step_index", "source", "type", "status", "error", "error_code", "created_at",
        "model", "input_tokens", "cache_read_tokens", "output_tokens", "thinking",
    )

    /** A failed partial generation is not a blank answer. No public text, tool or signature is permitted. */
    internal fun interruptedText(payload: AgyProto, row: JsonObject, details: ByteArray): String {
        require(row.keys == failedFields && row.str("source") == "MODEL" &&
            row.str("type") == "PLANNER_RESPONSE" && row.str("status") == "ERROR" &&
            row["error_code"] == JsonPrimitive(2) && row.str("model") == "gemini-4-neon-high")
        require(payload.fields() == setOf(1, 4, 5, 31, 20) && payload.number(1) == 15L && payload.number(4) == 7L)
        val metadata = requireNotNull(payload.message(5))
        require(metadata.fields() == setOf(1, 3, 6, 7, 8, 9, 11, 12, 20, 26, 32, 35))
        require(metadata.number(3) == 2L && metadata.number(11) == 1532L)
        for (field in listOf(1, 6, 7, 8, 12, 20, 26, 32, 35)) require(metadata.message(field) != null)
        val usage = requireNotNull(metadata.message(9))
        require(usage.number(1) == 1532L && row["input_tokens"] == JsonPrimitive(usage.number(2) ?: 0L))
        val output = requireNotNull(usage.number(3))
        require(output > 0 && row["output_tokens"] == JsonPrimitive(output))
        val message = requireNotNull(payload.message(20))
        require(message.fields() == setOf(3, 6, 11, 12, 15) && message.number(12) == 18L)
        require(message.hasSingleNonEmptyField(3) && message.hasSingleNonEmptyField(11))
        require(message.message(6) != null && message.message(15) != null)
        require(details.contentEquals(payload.bytes(31)))
        val error = AgyProto(details)
        require(error.fields() == setOf(2, 7) && error.number(7) == 2L)
        val text = requireNotNull(row.str("error"))
        require(text == error.text(2) && "stream" in text && reset.containsMatchIn(text))
        return text
    }

    fun rewrite(root: File, sessionId: String, history: List<Entry>, start: Int = 0): Int =
        rewrite(root, sessionId, history, start, previousSelection = false)

    internal fun rewrite(
        root: File,
        sessionId: String,
        history: List<Entry>,
        start: Int,
        previousSelection: Boolean,
    ): Int {
        require(history.isNotEmpty() && history.size % 2 == 0 && start in 0..history.size)
        history.forEachIndexed { i, entry ->
            require(entry.assistant == (i % 2 == 1) && entry.before.isNotBlank() && entry.after.isNotBlank())
        }
        return withCopy(root, sessionId, SQLiteDatabase.OPEN_READWRITE) { copy ->
            val db = copy.db
            db.beginTransaction()
            val removed = try {
                val selected = previousSelection || history.any { it.selectionChanged || it.before != it.after }
                val result = copy.rewrite(history, start, selected)
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
            // A regular UPDATE may leave prior text on freed pages and in the WAL.
            db.execSQL("VACUUM")
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use {
                require(it.moveToFirst() && it.getInt(0) == 0)
            }
            require(db.isDatabaseIntegrityOk)
            removed
        }
    }

    /** Public ACP text blocks, in order. Read the sealed candidate before handing it to the CLI. */
    fun replay(root: File, sessionId: String): List<Pair<Boolean, String>> =
        withCopy(root, sessionId, SQLiteDatabase.OPEN_READONLY) { it.replay() }

    fun replayPrefix(root: File, sessionId: String, size: Int): List<Pair<Boolean, String>> {
        require(size >= 0)
        val physical = maxOf(1, size)
        return open(root, sessionId, SQLiteDatabase.OPEN_READONLY, physical) { copy ->
            copy.replay(physical).also { require(it.size == size) }
        }
    }

    internal fun <T> withCopy(root: File, sessionId: String, mode: Int, block: (WorkingCopy) -> T): T =
        open(root, sessionId, mode, null, block)

    private fun <T> open(
        root: File,
        sessionId: String,
        mode: Int,
        prefix: Int?,
        block: (WorkingCopy) -> T,
    ): T {
        require(Uuid.parse(sessionId).toString() == sessionId)
        val conversations = File(root, "conversations")
        val dbFile = File(conversations, "$sessionId.db")
        val generated = File(root, "brain/$sessionId/.system_generated")
        val directory = File(generated, "logs")
        require(root.isDirectory && root.canonicalFile == root.absoluteFile)
        require(conversations.isDirectory && conversations.canonicalFile == conversations.absoluteFile)
        require(generated.isDirectory && generated.canonicalFile == generated.absoluteFile)
        require(dbFile.isFile && directory.isDirectory)
        val extras = requireNotNull(generated.listFiles()).filterNot { it == directory }
        val outputs = extras.singleOrNull { it.name == "steps" }
        require(extras.all {
            it.canonicalFile == it && when (it.name) {
                "messages" -> it.list()?.isEmpty() == true
                "steps" -> prefix != null && mode == SQLiteDatabase.OPEN_READONLY && it.isDirectory
                else -> false
            }
        })
        val files = requireNotNull(conversations.listFiles())
        val allowed = setOf(dbFile.name, "${dbFile.name}-wal", "${dbFile.name}-shm")
        // Android SQLite may leave a truncated rollback journal after a clean close.
        require(files.all { file ->
            if (file.name == "${dbFile.name}-journal") emptyJournal(file)
            else file.name in allowed && file.isFile
        })
        checkTree(conversations, 0)
        checkTree(directory, 2)
        require(files.sumOf { it.length() } in 1..MAX_DB_BYTES)
        fun read(data: File): T {
            val database = File(data, "conversations/$sessionId.db")
            val logs = AgyHistoryLogs(File(data, "brain/$sessionId/.system_generated/logs"))
            // AGY opens its backend in WAL mode. Leave the unpublished copy in that mode so
            // concurrent AGY readers do not have to switch the journal under an exclusive lock.
            val flags = if (mode == SQLiteDatabase.OPEN_READWRITE) mode or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING else mode
            return SQLiteDatabase.openDatabase(database.path, null, flags or SQLiteDatabase.NO_LOCALIZED_COLLATORS, { }).use {
                val copy = WorkingCopy(it, sessionId, logs)
                // Tool output payloads are never copied. Check the original directory's
                // ownership against the committed step metadata, as on clean shutdown.
                if (outputs != null) copy.verifyAppendedOutputs(outputs, requireNotNull(prefix))
                block(copy)
            }
        }
        // A read-only SQLite handle can still take locks or recreate the WAL index.
        return if (mode == SQLiteDatabase.OPEN_READONLY) {
            AgyRevisionStore.withCommittedSnapshot(root, sessionId, prefix != null, ::read)
        } else read(root)
    }

    internal fun emptyJournal(file: File): Boolean {
        val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        return attributes.isRegularFile && attributes.size() == 0L
    }

    private fun checkTree(folder: File, depth: Int) {
        require(depth >= 0)
        val stat = Os.lstat(folder.path)
        require(OsConstants.S_ISDIR(stat.st_mode))
        for (file in requireNotNull(folder.listFiles())) {
            val item = Os.lstat(file.path)
            when {
                OsConstants.S_ISDIR(item.st_mode) -> checkTree(file, depth - 1)
                else -> require(OsConstants.S_ISREG(item.st_mode) && item.st_nlink == 1L)
            }
        }
    }

    internal class WorkingCopy(
        val db: SQLiteDatabase,
        private val sessionId: String,
        val logs: AgyHistoryLogs,
    ) {
        val trajectory = verifySchema()

        /** A single executor may span a failed generation followed by a successful one. */
        inner class StepSequence {
            private val generations = rowCount("gen_metadata")
            private var failure: String? = null
            private var awaitingAnswer = false
            var extra = 0
                private set

            fun next(
                index: Int, row: JsonObject, turn: Int, nextAttempt: Int, pending: String?,
            ): Pair<Int, AgyProto>? {
                val generation = turn + extra
                if (row.str("status") == "ERROR") {
                    require(nextAttempt == 1 && failure == null && !awaitingAnswer && pending != null)
                    val (_, payload) = sourceStep(index, row, generation, failed = true)
                    require(payload.message(5)?.text(12) == pending)
                    val failed = generationAt(generation, pending, listOf(index.toLong(), index + 1L))
                    require(failed.fields() == setOf(1, 2, 4, 5, 8))
                    for (field in listOf(2, 5, 8)) require(failed.message(field) != null)
                    val source = requireNotNull(failed.message(1))
                    require(source.number(3) == 1532L && setOf(3, 4, 9, 11, 12, 17, 19, 20, 21).containsAll(source.fields()))
                    failure = interruptedText(payload, row, blob("steps", "error_details", index))
                    return null
                }
                val step = checkedStep(index, row, generation, nextAttempt)
                val diagnostic = failure
                if (diagnostic != null) {
                    // The adjacent retry must identify precisely this failed generation.
                    require(step.first == RETRY && nextAttempt == 1 && row.str("error") == "API error (attempt 1): $diagnostic")
                    require(step.second.message(5)?.text(12) == pending)
                    failure = null
                    awaitingAnswer = true
                    extra++
                } else if (awaitingAnswer && step.first != RETRY) {
                    require(step.first == RESPONSE && step.second.message(5)?.number(11) == 1532L &&
                        step.second.message(158) != null && row.str("model") == "gemini-4-neon-high")
                    val completed = generationAt(generation, requireNotNull(pending), listOf(index.toLong()))
                    require(completed.message(1)?.number(3) == 1532L)
                    awaitingAnswer = false
                }
                return step
            }

            fun finish(turns: Int) {
                require(failure == null && !awaitingAnswer && generations == turns + extra)
            }
        }

        private fun sourceStep(index: Int, row: JsonObject, turn: Int, failed: Boolean): Pair<Int, AgyProto> {
            val (kind, bytes) = readStep(index, failed)
            val payload = AgyProto(bytes)
            val metadata = requireNotNull(payload.message(5))
            val ref = requireNotNull(metadata.message(20))
            require(ref.text(1) == trajectory && ref.text(4) == sessionId)
            require((ref.number(2) ?: 0L) == index.toLong() && (ref.number(3) ?: 0L) == turn.toLong())
            require(payload.number(1) == kind.toLong() && payload.number(4) == if (failed) 7L else 3L)
            val created = Instant.parse(requireNotNull(row.str("created_at")))
            require(metadata.message(1)?.number(1) == created.epochSeconds)
            return kind to payload
        }

        fun checkedStep(index: Int, row: JsonObject, turn: Int, nextAttempt: Int = 0): Pair<Int, AgyProto> {
            require(row.str("status") == "DONE")
            val (kind, payload) = sourceStep(index, row, turn, failed = false)
            if (kind == RETRY) {
                verifyRetry(payload, row, nextAttempt)
            } else if (kind != CHECKPOINT) {
                if (nextAttempt > 1) {
                    require(kind == RESPONSE && payload.message(20)?.number(12) == 2L)
                    val text = requireNotNull(row.str("content"))
                    require(text.hasVisibleAgyText() && !text.hasAgyExecutorError())
                }
                require(row.str("type") == if (kind == RESPONSE) "PLANNER_RESPONSE" else "USER_INPUT")
                require(row.str("source") == if (kind == RESPONSE) "MODEL" else "USER_EXPLICIT")
            }
            return kind to payload
        }

        /** Only inspect directory ownership. Never open or replay an appended tool result. */
        fun verifyAppendedOutputs(folder: File, prefix: Int) {
            checkTree(folder, 1)
            val total = rowCount("steps")
            require(total > prefix)
            for (step in requireNotNull(folder.listFiles())) {
                val index = requireNotNull(step.name.toIntOrNull())
                require(index in prefix until total && step.name == index.toString() && step.isDirectory)
                db.rawQuery("SELECT step_type FROM steps WHERE idx=?", arrayOf(step.name)).use {
                    require(it.moveToFirst() && it.getInt(0) == 132)
                }
            }
        }

        fun replay(
            prefix: Int? = null,
            sealedSize: Int? = null,
            previous: List<Pair<Boolean, String>> = emptyList(),
        ): List<Pair<Boolean, String>> {
            val total = rowCount("steps")
            val physical = prefix ?: total
            val count = if (sealedSize == null) physical else previous.size + 2 + if (sealedSize == 0) 1 else 0
            require(physical in 1..total && count in 1..physical)
            val turns = (count + 1) / 2
            if (physical == total) require(rowCount("executor_metadata") == turns)
            val sequence = StepSequence()
            val messages = mutableListOf<Pair<Boolean, String>>()
            var seen = 0
            var pending: String? = null
            val executions = mutableSetOf<String>()
            var nextAttempt = 0
            var skipped = 0
            logs.forEach(physical.takeIf { it < total }) { index, row ->
                require(seen < count)
                val turn = (seen + count % 2) / 2
                val assistant = (count - seen) % 2 == 1
                val step = sequence.next(index, row, turn, nextAttempt, pending)
                if (step == null || step.first == RETRY) {
                    require(sealedSize != null && seen > sealedSize && assistant && pending != null)
                    if (step != null) {
                        require(step.second.message(5)?.text(12) == pending)
                        nextAttempt++
                    }
                    skipped++
                    return@forEach
                }
                val (kind, payload) = step
                val execution = requireNotNull(payload.message(5)?.text(12))
                require(kind == if (assistant) RESPONSE else USER)
                if (assistant) {
                    require(index == 0 || pending == execution)
                    if (sealedSize != null) require(execution.isNotBlank() && executions.add(execution))
                    verifyTurn(turn, execution, index, turn + sequence.extra)
                    pending = null
                } else pending = execution
                nextAttempt = if (assistant) 0 else 1
                val appended = sealedSize != null && seen >= maxOf(1, sealedSize)
                val prior = if (appended && !assistant) previous.getOrNull(messages.size)?.second else null
                val text = AgyHistoryText.replay(payload, row, assistant, appended, prior)
                if (text.isNotEmpty()) messages.add(assistant to text)
                else require(assistant && index == 0 && (count == 1 || sealedSize == 0))
                seen++
            }
            require(seen == count && seen + skipped == physical && pending == null)
            if (physical == total) sequence.finish(turns)
            return messages
        }

        fun rewrite(history: List<Entry>, start: Int, publicVersion: Boolean): Int {
            // Keep an existing terminal step without out-of-window text when the API window is empty.
            // An empty trajectory would cause another title generation on the next explicit prompt.
            val first = minOf(start, history.lastIndex)
            val firstTurn = first / 2
            val executions = mutableSetOf<String>()
            var current: String? = null
            var ordinal = 0
            var nextAttempt = 0
            var removed = 0
            val stepCount = rowCount("steps")
            require(rowCount("executor_metadata") == history.size / 2)
            val sequence = StepSequence()
            logs.rewrite { index, row ->
                val generation = ordinal / 2 + sequence.extra
                val step = sequence.next(index, row, ordinal / 2, nextAttempt, current)
                if (step == null) {
                    require(ordinal % 2 == 1)
                    db.execSQL("DELETE FROM gen_metadata WHERE idx=?", arrayOf(generation))
                    db.execSQL("DELETE FROM steps WHERE idx=?", arrayOf(index))
                    removed++
                    return@rewrite null
                }
                val (kind, payload) = step
                val metadata = requireNotNull(payload.message(5))
                val ref = requireNotNull(metadata.message(20))
                val execution = requireNotNull(metadata.text(12))
                if (kind == USER) {
                    require(current == null && execution.isNotBlank() && executions.add(execution))
                    current = execution
                    nextAttempt = 1
                }
                require(current == execution)
                if (kind == CHECKPOINT || kind == RETRY) {
                    require(ordinal % 2 == 1)
                    if (kind == CHECKPOINT) {
                        require(nextAttempt <= 1 && row.str("type") == "CHECKPOINT")
                        require(payload.message(30)?.number(12) == index.toLong())
                        nextAttempt = 0
                    } else nextAttempt++
                    db.execSQL("DELETE FROM steps WHERE idx=?", arrayOf(index))
                    removed++
                    return@rewrite null
                }
                require(ordinal < history.size)
                val entry = history[ordinal]
                require(kind == if (entry.assistant) RESPONSE else USER)
                val visible = ordinal >= first
                val newIndex = ordinal - first
                val newTurn = ordinal / 2 - firstTurn
                val updated = AgyHistoryText.revise(payload, row, entry, ordinal < start, publicVersion)
                if (entry.assistant) {
                    reviseTurn(ordinal / 2, generation, newTurn, execution, index, newIndex)
                    current = null
                    nextAttempt = 0
                }
                ordinal++
                if (!visible) {
                    db.execSQL("DELETE FROM steps WHERE idx=?", arrayOf(index))
                    return@rewrite null
                }
                val links = ref.rewrite(
                    2 to position(index, newIndex),
                    3 to position(generation, newTurn),
                )
                val meta = metadata.rewrite(20 to listOf(links))
                val revised = updated.step(meta)
                db.execSQL(
                    "UPDATE steps SET idx=?, metadata=?, step_payload=? WHERE idx=?",
                    arrayOf(newIndex, meta, revised, index),
                )
                JsonObject(row - "thinking" + mapOf("step_index" to JsonPrimitive(newIndex), "content" to JsonPrimitive(updated.logged)))
            }
            sequence.finish(history.size / 2)
            require(current == null && ordinal == history.size && ordinal + removed == stepCount)
            require(rowCount("steps") == history.size - first)
            require(rowCount("executor_metadata") == history.size / 2 - firstTurn)
            require(rowCount("gen_metadata") == history.size / 2 - firstTurn)
            return removed
        }

        private fun position(old: Int, next: Int): List<ByteArray> =
            if (old == 0) emptyList() else listOf(AgyProto.varint(next))

        private fun verifySchema(): String {
            val tables = mutableSetOf<String>()
            db.rawQuery("SELECT type,name,sql FROM sqlite_master WHERE type != 'index'", null).use {
                while (it.moveToNext()) {
                    require(it.getString(0) == "table" && it.getString(2).startsWith("CREATE TABLE ", ignoreCase = true))
                    tables.add(it.getString(1))
                }
            }
            require(tables == setOf(
                "steps", "trajectory_meta", "trajectory_metadata_blob", "parent_references", "battle_mode_infos",
                "gen_metadata", "executor_metadata",
            ))
            require(rowCount("parent_references") == 0 && rowCount("battle_mode_infos") == 0)
            require(rowCount("trajectory_metadata_blob") == 1)
            db.rawQuery("SELECT data FROM trajectory_metadata_blob WHERE id='main' AND length(data) BETWEEN 1 AND 524288", null).use {
                require(it.moveToFirst() && AgyProto(it.getBlob(0)).text(6) == sessionId)
            }
            return db.rawQuery("SELECT trajectory_id, cascade_id FROM trajectory_meta LIMIT 2", null).use {
                require(it.moveToFirst() && it.count == 1 && it.getString(1) == sessionId)
                Uuid.parse(it.getString(0)).toString()
            }
        }

        fun rowCount(table: String): Int =
            db.compileStatement("SELECT count(*) FROM $table").use { it.simpleQueryForLong().toInt() }

        private fun readStep(index: Int, failed: Boolean): Pair<Int, ByteArray> {
            val state = if (failed) "step_type=15 AND status=7 AND error_details IS NOT NULL"
                else "status=3 AND error_details IS NULL"
            val data = db.rawQuery(
                """SELECT step_type,length(step_payload),length(metadata) FROM steps
                    WHERE idx=? AND $state AND step_format=0 AND has_subtrajectory=0
                    AND permissions IS NULL AND task_details IS NULL AND render_info IS NULL""",
                arrayOf(index.toString()),
            ).use {
                require(it.moveToFirst())
                Triple(it.getInt(0), it.getInt(1), it.getInt(2))
            }
            require(data.first == USER || data.first == RESPONSE || data.first == CHECKPOINT || data.first == RETRY)
            val bytes = blob("steps", "step_payload", index, data.second)
            require(blob("steps", "metadata", index, data.third).contentEquals(AgyProto(bytes).bytes(5)))
            return data.first to bytes
        }

        fun verifyTurn(old: Int, execution: String, index: Int, generation: Int = old): Pair<AgyProto, AgyProto> {
            val executor = AgyProto(blob("executor_metadata", "data", old))
            require(executor.text(9) == execution && executor.number(3) == index.toLong())
            return executor to generationAt(generation, execution, listOf(index.toLong()))
        }

        private fun generationAt(old: Int, execution: String, indices: List<Long>): AgyProto {
            val generationSize = db.rawQuery("SELECT length(data),size FROM gen_metadata WHERE idx=?", arrayOf(old.toString())).use {
                require(it.moveToFirst() && (it.getLong(1) == 0L || it.getLong(1) == it.getLong(0)))
                it.getInt(0)
            }
            val generation = AgyProto(blob("gen_metadata", "data", old, generationSize))
            require(generation.text(4) == execution && generation.numbers(2) == indices)
            return generation
        }

        private fun reviseTurn(old: Int, sourceIndex: Int, turn: Int, execution: String, index: Int, next: Int) {
            val (executor, generation) = verifyTurn(old, execution, index, sourceIndex)
            if (turn < 0) {
                db.execSQL("DELETE FROM executor_metadata WHERE idx=?", arrayOf(old))
                db.execSQL("DELETE FROM gen_metadata WHERE idx=?", arrayOf(sourceIndex))
                return
            }
            val target = listOf(AgyProto.varint(next))
            val run = executor.rewrite(3 to target)
            // These request snapshots, compaction inputs and source positions are evidence for
            // the unmodified archive. They cannot be presented as inputs of the edited working copy.
            val source = requireNotNull(generation.message(1))
            val attributes = source.messages(20).map { attribute ->
                when (attribute.text(1)) {
                    "last_step_index" -> if (next > 0) {
                        attribute.rewrite(2 to listOf((next - 1).toString().encodeToByteArray()))
                    } else null
                    "last_execution_id" -> if (turn == 0) null else attribute.rewrite()
                    else -> attribute.rewrite()
                }
            }
            val details = source.rewrite(2 to emptyList(), 9 to emptyList(), 10 to emptyList(), 20 to attributes)
            val body = generation.rewrite(1 to listOf(details), 2 to target)
            db.execSQL("UPDATE executor_metadata SET idx=?, data=? WHERE idx=?", arrayOf(turn, run, old))
            db.execSQL(
                "UPDATE gen_metadata SET idx=?, data=?, size=CASE WHEN size=0 THEN 0 ELSE ? END WHERE idx=?",
                arrayOf(turn, body, body.size, sourceIndex),
            )
        }

        private fun blob(table: String, column: String, index: Int, bytes: Int? = null): ByteArray {
            val length = bytes ?: db.compileStatement("SELECT length($column) FROM $table WHERE idx=?").use {
                it.bindLong(1, index.toLong())
                it.simpleQueryForLong().toInt()
            }
            require(length in 1..12 * 1024 * 1024)
            val result = ByteArray(length)
            var offset = 0
            // Android's CursorWindow can be smaller than one generation record.
            while (offset < length) {
                db.rawQuery(
                    "SELECT substr($column,?,262144) FROM $table WHERE idx=?",
                    arrayOf((offset + 1).toString(), index.toString()),
                ).use {
                    require(it.moveToFirst())
                    val part = it.getBlob(0)
                    require(part.isNotEmpty())
                    part.copyInto(result, offset)
                    offset += part.size
                }
            }
            return result
        }
    }
}

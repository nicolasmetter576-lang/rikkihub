package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.uuid.Uuid

/** Operates exclusively on an unpublished, session-local copy. Discard the entire copy on any error. */
internal object AgyHistoryRewriter {
    data class Entry(
        val assistant: Boolean,
        val before: String,
        val after: String = before,
        val selectionChanged: Boolean = false,
        val mixed: Boolean = false,
        val interrupted: Boolean = false,
        val stoppedAfter: Boolean = interrupted,
        val earlier: String? = null,
        val transcriptNumber: Int? = null,
        val textParts: List<String> = emptyList(),
        val originalTextParts: List<String> = emptyList(),
        val earlierChange: Entry? = null,
        val historyCopy: String? = null,
        val deleted: Boolean = false,
        val turnIndex: Int? = null,
    ) {
        val changed get() = before != after || earlier != null || interrupted != stoppedAfter
    }

    data class Step(val index: Int, val kind: Int, val row: JsonObject, val payload: AgyProto) {
        // The same native type is also used for background input. Step metadata
        // identifies the author even if the optional transcript was truncated.
        val explicitUser: Boolean get() {
            if (kind != 14) return false
            val source = payload.message(5)?.number(3)
            return if (source != null) source == 4L else row.str("source")?.let { it == "USER_EXPLICIT" }
                ?: (payload.message(19) != null)
        }
    }

    class CoveredBySummary : IllegalStateException()

    fun rewrite(
        root: File,
        sessionId: String,
        history: List<Entry>,
        start: Int = 0,
        revoke: Boolean = false,
        conversationId: Uuid? = null,
        keepTurns: Int? = null,
    ): Int {
        require((history.isNotEmpty() || keepTurns == 0) && start in 0..history.size)
        return withCopy(root, sessionId, SQLiteDatabase.OPEN_READWRITE) { copy ->
            val db = copy.db
            db.beginTransaction()
            val removed = try {
                val result = if (keepTurns == null) {
                    AgyMixedHistory.rewrite(copy, history, start, revoke, conversationId)
                } else AgyMixedHistory.truncate(copy, history, keepTurns)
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

    fun mixedReplay(
        root: File,
        sessionId: String,
        physical: Int? = null,
        allowTrailingAppends: Boolean = false,
    ): List<Step> =
        withCopy(root, sessionId, SQLiteDatabase.OPEN_READONLY, allowTrailingAppends) { it.steps(physical) }

    internal fun <T> withCopy(
        root: File,
        sessionId: String,
        mode: Int,
        allowTrailingAppends: Boolean = false,
        block: (WorkingCopy) -> T,
    ): T {
        require(Uuid.parse(sessionId).toString() == sessionId)
        fun read(data: File): T {
            val database = File(data, "conversations/$sessionId.db")
            val folder = File(data, "brain/$sessionId/.system_generated/logs")
            require(database.isFile && database.canonicalFile == database && folder.canonicalFile == folder)
            val flags = if (mode == SQLiteDatabase.OPEN_READWRITE) mode or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING else mode
            return SQLiteDatabase.openDatabase(database.path, null, flags or SQLiteDatabase.NO_LOCALIZED_COLLATORS, { }).use {
                block(WorkingCopy(it, sessionId, AgyHistoryLogs(folder), data))
            }
        }
        // Even a read-only SQLite handle can take locks or recreate the WAL index.
        return if (mode == SQLiteDatabase.OPEN_READONLY) {
            AgyRevisionStore.withCommittedSnapshot(root, sessionId, allowTrailingAppends, ::read)
        } else read(root)
    }

    internal fun emptyJournal(file: File): Boolean {
        val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        return attributes.isRegularFile && attributes.size() == 0L
    }

    internal class WorkingCopy(
        val db: SQLiteDatabase,
        val sessionId: String,
        val logs: AgyHistoryLogs,
        val root: File,
    ) {
        val trajectory = db.rawQuery("SELECT trajectory_id, cascade_id FROM trajectory_meta LIMIT 2", null).use {
            require(it.moveToFirst() && it.count == 1 && it.getString(1) == sessionId)
            it.getString(0)
        }

        fun steps(physical: Int? = null): List<Step> {
            val total = rowCount("steps")
            val size = physical ?: total
            require(size in 0..total)
            val rows = logs.rows(size)
            return db.rawQuery(
                "SELECT idx,step_type,length(step_payload) FROM steps ORDER BY idx LIMIT ?",
                arrayOf(size.toString()),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val index = cursor.getInt(0)
                        val payload = blob("steps", "step_payload", index, cursor.getInt(2))
                        add(Step(index, cursor.getInt(1), rows[index] ?: JsonObject(emptyMap()), AgyProto(payload)))
                    }
                }
            }
        }

        fun rowCount(table: String): Int =
            db.compileStatement("SELECT count(*) FROM $table").use { it.simpleQueryForLong().toInt() }

        fun blob(table: String, column: String, index: Int, bytes: Int? = null): ByteArray {
            val length = bytes ?: db.compileStatement("SELECT length($column) FROM $table WHERE idx=?").use {
                it.bindLong(1, index.toLong())
                it.simpleQueryForLong().toInt()
            }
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

package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.uuid.Uuid

/** Operates exclusively on an unpublished, session-local copy. Discard the entire copy on any error. */
internal object AgyHistoryRewriter {
    @kotlinx.serialization.Serializable
    data class MediaSlot(val node: Uuid, val kind: String, val digest: String, val reference: String? = null)

    class RestoredMedia(val items: List<ByteArray>, val log: JsonObject, val references: Map<Int, List<ByteArray>>)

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
        val removedToolIds: Set<String> = emptySet(),
        val originalToolIds: List<String> = emptyList(),
        val retainedMedia: List<Int>? = null,
        val toolOutputChanges: Map<String, Pair<String, String>> = emptyMap(),
        val stoppedByUser: Boolean = false,
        val forkOriginal: Entry? = null,
        val media: List<MediaSlot> = emptyList(),
        val restoreMedia: List<MediaSlot>? = null,
        val restoredMedia: RestoredMedia? = null,
        val detachedDocuments: Map<Int, String> = emptyMap(),
        val historyAccess: CliPrompts.HistoryAccess? = null,
    ) {
        val bodyChanged get() = before != after || earlier != null || interrupted != stoppedAfter ||
            textParts.isNotEmpty() && originalTextParts.isNotEmpty() && textParts != originalTextParts
        val mediaChanged get() = retainedMedia != null || restoreMedia != null
        val changed get() = bodyChanged || removedToolIds.isNotEmpty() || mediaChanged || toolOutputChanges.isNotEmpty()

        fun original() = Entry(
            assistant, before, mixed = mixed, interrupted = interrupted, transcriptNumber = transcriptNumber,
            originalTextParts = originalTextParts, historyCopy = historyCopy, turnIndex = turnIndex,
            originalToolIds = originalToolIds, stoppedByUser = stoppedByUser, media = media,
        )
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

        val terminalResult: String? get() = if (kind != 132) null else when (payload.number(4)) {
            3L -> "DONE"
            4L -> "INVALID"
            7L -> "ERROR"
            else -> null
        }

        fun receiptOf(call: AgyProto, execution: String): Boolean {
            val status = terminalResult ?: return false
            if (row.str("status")?.let { it != status } == true || status == "DONE" && payload.bytes(31) != null) return false
            val meta = payload.message(5) ?: return false
            val owner = meta.message(4) ?: return false
            if (meta.text(12) != execution || owner.text(1) != call.text(1) || owner.text(2) != call.text(2)) return false
            val args = owner.text(3)
            val request = call.text(3)
            return args == request || args != null && request != null &&
                Json.parseToJsonElement(args) == Json.parseToJsonElement(request)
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
        return editCopy(root, sessionId) { copy ->
            if (keepTurns == null) AgyMixedHistory.rewrite(copy, history, start, revoke, conversationId)
            else AgyMixedHistory.truncate(copy, history, keepTurns, conversationId, start)
        }
    }

    internal fun <T> editCopy(root: File, sessionId: String, edit: (WorkingCopy) -> T): T =
        withCopy(root, sessionId, SQLiteDatabase.OPEN_READWRITE) { copy ->
            val db = copy.db
            db.beginTransaction()
            val result = try {
                edit(copy).also { db.setTransactionSuccessful() }
            } finally {
                db.endTransaction()
            }
            // A regular UPDATE may leave prior text on freed pages and in the WAL.
            db.execSQL("VACUUM")
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use {
                require(it.moveToFirst() && it.getInt(0) == 0)
            }
            require(db.isDatabaseIntegrityOk)
            result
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
                        require(index == this.size) { "Incomplete native trajectory at step ${this.size}" }
                        val payload = blob("steps", "step_payload", index, cursor.getInt(2))
                        add(Step(index, cursor.getInt(1), rows[index] ?: JsonObject(emptyMap()), AgyProto(payload)))
                    }
                }
            }
        }

        fun rowCount(table: String): Int =
            db.compileStatement("SELECT count(*) FROM $table").use { it.simpleQueryForLong().toInt() }

        fun blob(table: String, column: String, index: Int, bytes: Int? = null): ByteArray {
            // A killed CLI leaves rows missing; that is incomplete data, not a storage failure worth retrying.
            val length = bytes ?: db.rawQuery("SELECT length($column) FROM $table WHERE idx=?", arrayOf(index.toString())).use {
                require(it.moveToFirst())
                it.getInt(0)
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

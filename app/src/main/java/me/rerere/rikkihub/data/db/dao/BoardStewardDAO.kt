package me.rerere.rikkihub.data.db.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import me.rerere.rikkihub.data.board.CompanionReport.ReferenceResult
import me.rerere.rikkihub.data.db.entity.BoardStewardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMailEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity

@Dao
interface BoardStewardDAO {
    @Query("SELECT * FROM board_steward WHERE conversation_id = :conversationId")
    suspend fun getSteward(conversationId: String): BoardStewardEntity?

    @Query("SELECT * FROM board_steward WHERE conversation_id = :conversationId")
    fun observeSteward(conversationId: String): Flow<BoardStewardEntity?>

    @Query("SELECT * FROM board_steward")
    suspend fun getStewards(): List<BoardStewardEntity>

    @Upsert
    suspend fun upsertSteward(steward: BoardStewardEntity)

    @Query("SELECT * FROM board_steward_message WHERE conversation_id = :conversationId ORDER BY seq")
    suspend fun getMessages(conversationId: String): List<BoardStewardMessageEntity>

    @Query("SELECT * FROM board_steward_message WHERE conversation_id = :conversationId ORDER BY seq")
    fun observeMessages(conversationId: String): Flow<List<BoardStewardMessageEntity>>

    @Query("SELECT report FROM board_steward_message WHERE conversation_id = :conversationId AND status = 'DONE' AND report IS NOT NULL ORDER BY seq")
    fun observeReports(conversationId: String): Flow<List<String>>

    @Query("SELECT * FROM board_steward_message WHERE conversation_id = :conversationId AND seq < :before ORDER BY seq DESC LIMIT :limit")
    suspend fun messagesBefore(conversationId: String, before: Long, limit: Int): List<BoardStewardMessageEntity>

    @Query("""
        SELECT part.* FROM board_steward_message requested
        JOIN board_steward_message part ON part.conversation_id = requested.conversation_id
            AND (part.seq = requested.seq OR part.turn_seq = requested.turn_seq)
        WHERE requested.conversation_id = :conversationId AND requested.seq = :seq
            AND requested.kind = 'USER' AND part.kind = 'USER' ORDER BY part.seq
    """)
    suspend fun requestsInTurn(conversationId: String, seq: Long): List<BoardStewardMessageEntity>

    @Query("SELECT seq FROM board_steward_message WHERE conversation_id = :conversationId AND kind = 'CHECKPOINT' ORDER BY seq")
    suspend fun checkpointSequences(conversationId: String): List<Long>

    @Transaction
    suspend fun historyPage(
        conversationId: String,
        before: Long,
        limit: Int,
    ): Pair<List<BoardStewardMessageEntity>, List<Long>> =
        messagesBefore(conversationId, before, limit + 1).asReversed() to checkpointSequences(conversationId)

    @Query("SELECT COALESCE(MAX(seq), 0) FROM board_steward_message WHERE conversation_id = :conversationId")
    suspend fun maxSeq(conversationId: String): Long

    /** Rows of [status] in every conversation, e.g. turns left `RUNNING` when the app was killed. */
    @Query("SELECT * FROM board_steward_message WHERE status = :status")
    suspend fun getMessagesWithStatus(status: String): List<BoardStewardMessageEntity>

    @Insert
    suspend fun insertMessages(messages: List<BoardStewardMessageEntity>)

    /** Commit a history change and invalidate the remote history cursor in the same transaction. */
    @Transaction
    suspend fun applyCheckpointChange(
        conversationId: String,
        previous: BoardStewardEntity?,
        expectedRows: List<BoardStewardMessageEntity>,
        append: BoardStewardMessageEntity?,
        revoke: List<Long>,
    ): Boolean {
        if (getSteward(conversationId) != previous || getMessages(conversationId) != expectedRows) return false
        if (append != null) insertMessages(listOf(append))
        if (revoke.isNotEmpty()) deleteCheckpointsBySeq(conversationId, revoke)
        if (previous != null && previous.cliSession.isNotBlank()) {
            upsertSteward(previous.copy(cliSession = "", updatedAt = System.currentTimeMillis()))
        }
        return true
    }

    @Upsert
    suspend fun upsertMessage(message: BoardStewardMessageEntity)

    /** Updates an in-flight reply row only while it is still `RUNNING`, so late partial saves never clobber a terminal status. */
    @Query("UPDATE board_steward_message SET message = :message WHERE conversation_id = :conversationId AND seq = :seq AND status = 'RUNNING'")
    suspend fun updateRunningMessage(conversationId: String, seq: Long, message: String): Int

    /** Deletes revoked checkpoint rows only; regular history rows are never touched. */
    @Query("DELETE FROM board_steward_message WHERE conversation_id = :conversationId AND kind = 'CHECKPOINT' AND seq IN (:seqs)")
    suspend fun deleteCheckpointsBySeq(conversationId: String, seqs: List<Long>): Int

    @Insert
    suspend fun insertInbox(item: BoardStewardInboxEntity)

    @Query("""SELECT EXISTS (SELECT 1 FROM board_steward_inbox WHERE conversation_id = :conversationId AND id = :id)
        OR EXISTS (SELECT 1 FROM work_task WHERE conversation_id = :conversationId AND id = :id AND role = 'companion')""")
    suspend fun receivedMaterial(conversationId: String, id: String): Boolean

    data class InboxRow(@Embedded val item: BoardStewardInboxEntity, val textBytes: Int)

    // A single large TEXT value can exceed CursorWindow even when querying just one row.
    @Query("""
        SELECT id, conversation_id, source, created_at, target, images,
            length(CAST(text AS BLOB)) AS textBytes,
            CASE WHEN length(CAST(text AS BLOB)) <= :chunkSize THEN text ELSE '' END AS text
        FROM board_steward_inbox WHERE conversation_id = :conversationId AND (:itemId IS NULL OR id = :itemId)
        ORDER BY created_at, id
    """)
    suspend fun inboxRows(conversationId: String, chunkSize: Int, itemId: String?): List<InboxRow>

    @Query("SELECT substr(CAST(text AS BLOB), :offset + 1, :chunkSize) FROM board_steward_inbox WHERE id = :id")
    suspend fun inboxChunk(id: String, offset: Int, chunkSize: Int): ByteArray

    @Transaction
    suspend fun getInbox(conversationId: String, itemId: String? = null): List<BoardStewardInboxEntity> {
        val chunkSize = 256 * 1024
        return inboxRows(conversationId, chunkSize, itemId).map { (item, length) ->
            if (length <= chunkSize) return@map item
            val bytes = ByteArray(length)
            for (offset in bytes.indices step chunkSize) {
                inboxChunk(item.id, offset, chunkSize).copyInto(bytes, offset)
            }
            item.copy(text = bytes.decodeToString(throwOnInvalidSequence = true))
        }
    }

    @Query("SELECT id FROM board_steward_inbox WHERE conversation_id = :conversationId")
    fun observeInboxIds(conversationId: String): Flow<List<String>>

    fun observeInbox(conversationId: String): Flow<List<BoardStewardInboxEntity>> =
        observeInboxIds(conversationId).map { getInbox(conversationId) }

    @Query("""
        SELECT id, conversation_id, source, created_at, target, images, substr(text, 1, :characters) AS text
        FROM board_steward_inbox WHERE conversation_id = :conversationId ORDER BY created_at, id
    """)
    fun observeInboxPreviews(conversationId: String, characters: Int): Flow<List<BoardStewardInboxEntity>>

    @Query("DELETE FROM board_steward_inbox WHERE id IN (:ids)")
    suspend fun deleteInbox(ids: List<String>)

    @Transaction
    suspend fun updateInboxIfCurrent(row: BoardStewardInboxEntity, target: String?): Boolean {
        if (row !in getInbox(row.conversationId, row.id)) return false
        deleteInbox(listOf(row.id))
        if (target != null) insertInbox(row.copy(target = target))
        return true
    }

    @Transaction
    suspend fun claimCurrent(
        conversationId: String,
        inbox: List<BoardStewardInboxEntity>,
        messages: List<BoardStewardMessageEntity>,
        steward: BoardStewardEntity?,
    ): Boolean {
        if (inbox.any { it !in getInbox(conversationId, it.id) }) return false
        if (steward == null) {
            deleteInbox(inbox.map { it.id })
        } else {
            claim(inbox.map { it.id }, messages, steward)
        }
        return true
    }

    /**
     * Claims a turn's work at once: the claimed inbox rows go, the turn's user rows are written, and the feed cursor
     * moves. If anything fails nothing changes, so the inbox and the cursor still hold the turn.
     */
    @Transaction
    suspend fun claim(inboxIds: List<String>, messages: List<BoardStewardMessageEntity>, steward: BoardStewardEntity) {
        if (inboxIds.isNotEmpty()) deleteInbox(inboxIds)
        insertMessages(messages)
        upsertSteward(steward)
    }

    @Transaction
    suspend fun settleReply(
        row: BoardStewardMessageEntity,
        completeTurn: Boolean = false,
        mail: List<BoardStewardMailEntity> = emptyList(),
        cliSession: String? = null,
    ) {
        // A cancellation can arrive while a previous terminal save is committing in NonCancellable.
        val previous = messagesBefore(row.conversationId, row.seq + 1, 1).singleOrNull() ?: return
        if (previous.seq != row.seq || previous.turnSeq != row.turnSeq || previous.status != "RUNNING") return
        upsertMessage(row)
        if (completeTurn || cliSession != null) {
            if (completeTurn) mail.forEach { upsertMail(it) }
            getSteward(row.conversationId)?.let {
                upsertSteward(it.copy(turnComplete = completeTurn, cliSession = cliSession ?: it.cliSession))
            }
        } else if (row.status != "DONE" && row.status != "WAITING") {
            getSteward(row.conversationId)?.takeIf { it.cliSession.isNotBlank() }?.let {
                upsertSteward(it.copy(cliSession = ""))
            }
        }
    }

    @Transaction
    suspend fun dismissReport(conversationId: String, reportId: String, replySeq: Long) {
        val row = messagesBefore(conversationId, replySeq + 1, 1).singleOrNull()?.takeIf { it.seq == replySeq && it.report != null } ?: return
        upsertMessage(row.copy(report = null))
        val pending = getUndeliveredMail(conversationId).filter { it.refersToReport(reportId) }
        if (pending.isNotEmpty()) markMailDelivered(pending.map { it.id }, BoardStewardMailEntity.DISCARDED)
    }

    /** A selection replaces the pending one. A message that carried a previous selection keeps its delivery ID. */
    @Transaction
    suspend fun queueReport(
        reportId: String,
        replySeq: Long,
        mail: List<BoardStewardMailEntity>,
        maxChars: Int,
    ): ReferenceResult {
        val conversationId = mail.first().conversationId
        val reply = messagesBefore(conversationId, replySeq + 1, 1).singleOrNull()
        if (reply?.seq != replySeq || reply.report == null) return ReferenceResult.UNAVAILABLE
        val (replaced, others) = getUndeliveredMail(conversationId).partition { it.refersToReport(reportId) }
        if (others.sumOf { it.text.length } + mail.sumOf { it.text.length } > maxChars) return ReferenceResult.FULL
        if (replaced.isNotEmpty()) markMailDelivered(replaced.map { it.id }, BoardStewardMailEntity.DISCARDED)
        mail.forEach { upsertMail(it) }
        return ReferenceResult.QUEUED
    }

    /** Writes a letter; the same id (one call of one turn) written again replaces it. */
    @Upsert
    suspend fun upsertMail(mail: BoardStewardMailEntity)

    @Query(
        "SELECT * FROM board_steward_mail WHERE conversation_id = :conversationId AND delivered_message_id IS NULL " +
            "ORDER BY created_at, id"
    )
    suspend fun getUndeliveredMail(conversationId: String): List<BoardStewardMailEntity>

    /** Marks only the letters [ids] that are still undelivered, so letters written meanwhile stay as they are. */
    @Query("UPDATE board_steward_mail SET delivered_message_id = :messageId WHERE id IN (:ids) AND delivered_message_id IS NULL")
    suspend fun markMailDelivered(ids: List<String>, messageId: String)
}

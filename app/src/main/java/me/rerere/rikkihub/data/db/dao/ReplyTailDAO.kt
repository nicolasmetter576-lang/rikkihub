package me.rerere.rikkihub.data.db.dao

import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import me.rerere.rikkihub.data.db.entity.ReplyChoiceEntity
import me.rerere.rikkihub.data.db.entity.ReplyContextPartEntity
import me.rerere.rikkihub.data.db.entity.ReplyTailEntity
import me.rerere.rikkihub.data.db.entity.ReplyTailNodeEntity
import me.rerere.rikkihub.data.db.entity.ReplyTurnEntity
import java.security.MessageDigest

private const val CONTEXT_PART_BYTES = 256 * 1024
private const val CONTEXT_KEY =
    "conversation_id=:conversationId AND tail_id=:tailId AND kind=:kind AND subject_id=:subjectId"

interface ReplyTailDAO {
    @Query("SELECT * FROM reply_tail WHERE conversation_id=:conversationId")
    suspend fun tails(conversationId: String): List<ReplyTailEntity>

    @Query("SELECT * FROM reply_tail WHERE conversation_id=:conversationId AND tail_id=:tailId")
    suspend fun tail(conversationId: String, tailId: String): ReplyTailEntity?

    @Query("SELECT * FROM reply_tail WHERE undo_token IS NOT NULL AND expires_at <= :now")
    suspend fun expiredTails(now: Long): List<ReplyTailEntity>

    @Upsert
    suspend fun upsertTail(tail: ReplyTailEntity)

    // Removing membership without handling the original rows would put them back in the active chat.
    @Query(
        "DELETE FROM reply_tail WHERE conversation_id=:conversationId AND tail_id=:tailId AND NOT EXISTS (" +
            "SELECT 1 FROM reply_tail_node WHERE conversation_id=:conversationId AND tail_id=:tailId)"
    )
    suspend fun deleteTail(conversationId: String, tailId: String): Int

    @Query("SELECT * FROM reply_choice WHERE conversation_id=:conversationId")
    suspend fun choices(conversationId: String): List<ReplyChoiceEntity>

    @Query(
        "SELECT * FROM reply_choice WHERE conversation_id=:conversationId " +
            "AND anchor_node_id=:anchorNodeId AND answer_id=:answerId"
    )
    suspend fun choice(conversationId: String, anchorNodeId: String, answerId: String): ReplyChoiceEntity?

    @Upsert
    suspend fun upsertChoices(choices: List<ReplyChoiceEntity>)

    @Query(
        "DELETE FROM reply_choice WHERE conversation_id=:conversationId " +
            "AND anchor_node_id=:anchorNodeId AND answer_id=:answerId"
    )
    suspend fun deleteChoice(conversationId: String, anchorNodeId: String, answerId: String): Int

    @Query("SELECT * FROM reply_tail_node WHERE conversation_id=:conversationId ORDER BY tail_id, ordinal")
    suspend fun members(conversationId: String): List<ReplyTailNodeEntity>

    @Query("SELECT * FROM reply_tail_node WHERE conversation_id=:conversationId AND tail_id=:tailId ORDER BY ordinal")
    suspend fun tailMembers(conversationId: String, tailId: String): List<ReplyTailNodeEntity>

    @Query("SELECT * FROM reply_tail_node WHERE conversation_id=:conversationId AND node_id=:nodeId")
    suspend fun membership(conversationId: String, nodeId: String): ReplyTailNodeEntity?

    @Insert
    suspend fun insertMembers(members: List<ReplyTailNodeEntity>)

    @Query("DELETE FROM reply_tail_node WHERE conversation_id=:conversationId AND tail_id=:tailId")
    suspend fun deleteMembers(conversationId: String, tailId: String): Int

    @Insert
    suspend fun insertTurn(turn: ReplyTurnEntity)

    @Update
    suspend fun updateTurn(turn: ReplyTurnEntity): Int

    @Query("SELECT * FROM reply_turn WHERE conversation_id=:conversationId AND operation_id=:operationId")
    suspend fun turn(conversationId: String, operationId: String): ReplyTurnEntity?

    @Query("SELECT * FROM reply_turn WHERE conversation_id=:conversationId AND reply_id=:replyId")
    suspend fun turnsForReply(conversationId: String, replyId: String): List<ReplyTurnEntity>

    @Query("DELETE FROM reply_turn WHERE conversation_id=:conversationId")
    suspend fun clearTurns(conversationId: String): Int

    data class ContextKey(val tailId: String, val kind: String, val subjectId: String)

    @Query(
        "SELECT DISTINCT tail_id AS tailId, kind, subject_id AS subjectId FROM reply_context_part " +
            "WHERE conversation_id=:conversationId"
    )
    suspend fun contextKeys(conversationId: String): List<ContextKey>

    @Query("DELETE FROM reply_context_part WHERE $CONTEXT_KEY")
    suspend fun deleteContext(conversationId: String, tailId: String, kind: String, subjectId: String): Int

    @Insert
    suspend fun insertContextPart(part: ReplyContextPartEntity)

    @Query("SELECT * FROM reply_context_part WHERE $CONTEXT_KEY ORDER BY part_no")
    suspend fun contextParts(
        conversationId: String,
        tailId: String,
        kind: String,
        subjectId: String,
    ): List<ReplyContextPartEntity>

    @Transaction
    suspend fun putContext(conversationId: String, tailId: String, kind: String, subjectId: String, value: String) {
        val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        deleteContext(conversationId, tailId, kind, subjectId)
        // Even an empty value has a header, distinct from a missing entry.
        for (offset in 0 until bytes.size.coerceAtLeast(1) step CONTEXT_PART_BYTES) {
            val length = minOf(CONTEXT_PART_BYTES, bytes.size - offset)
            insertContextPart(ReplyContextPartEntity(
                conversationId, tailId, kind, subjectId, offset / CONTEXT_PART_BYTES,
                data = if (length == bytes.size) bytes else bytes.copyOfRange(offset, offset + length),
                totalBytes = bytes.size.takeIf { offset == 0 },
                sha256 = digest.takeIf { offset == 0 },
            ))
        }
    }

    @Transaction
    suspend fun readContext(conversationId: String, tailId: String, kind: String, subjectId: String): String? {
        val parts = contextParts(conversationId, tailId, kind, subjectId)
        val first = parts.firstOrNull() ?: return null
        val size = checkNotNull(first.totalBytes)
        check(parts.sumOf { it.data.size.toLong() } == size.toLong()) { "Incomplete reply context" }
        val bytes = ByteArray(size)
        var offset = 0
        for ((index, part) in parts.withIndex()) {
            check(part.partNo == index && part.data.size <= CONTEXT_PART_BYTES &&
                (part.data.isNotEmpty() || parts.size == 1) &&
                (index == 0 || part.totalBytes == null && part.sha256 == null)
            ) { "Invalid reply context part" }
            part.data.copyInto(bytes, offset)
            offset += part.data.size
        }
        check(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == first.sha256) {
            "Reply context checksum mismatch"
        }
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }
}

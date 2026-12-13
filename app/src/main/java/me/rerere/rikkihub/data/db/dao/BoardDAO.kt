package me.rerere.rikkihub.data.db.dao

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.data.db.entity.BoardAssistantBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardBlobEntity
import me.rerere.rikkihub.data.db.entity.BoardConversationBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.data.db.entity.BoardSessionEntity

@Dao
interface BoardDAO {
    @Query("SELECT * FROM board WHERE id = :id")
    suspend fun getBoard(id: String): BoardEntity?

    @Query("SELECT * FROM board WHERE id = :id")
    fun observeBoard(id: String): Flow<BoardEntity?>

    @Query("SELECT * FROM board WHERE kind = 'PERSISTENT' ORDER BY updated_at DESC")
    fun observePersistentBoards(): Flow<List<BoardEntity>>

    @Query("SELECT * FROM board WHERE owner_conversation_id = :conversationId")
    suspend fun getConversationBoards(conversationId: String): List<BoardEntity>

    @Insert
    suspend fun insertBoard(board: BoardEntity)

    @Upsert
    suspend fun upsertBoard(board: BoardEntity)

    @Query("UPDATE board SET head_revision_id = :revisionId, updated_at = :now WHERE id = :boardId")
    suspend fun setHead(boardId: String, revisionId: String, now: Long)

    @Query("DELETE FROM board WHERE id = :id")
    suspend fun deleteBoard(id: String)

    @Query("SELECT id FROM board")
    suspend fun getBoardIds(): List<String>

    @Query("SELECT * FROM board_assistant_binding WHERE assistant_id = :assistantId")
    suspend fun getAssistantBinding(assistantId: String): BoardAssistantBindingEntity?

    @Query("SELECT * FROM board_assistant_binding WHERE assistant_id = :assistantId")
    fun observeAssistantBinding(assistantId: String): Flow<BoardAssistantBindingEntity?>

    @Query("SELECT * FROM board_assistant_binding WHERE board_id = :boardId")
    fun observeAssistantBindingsOf(boardId: String): Flow<List<BoardAssistantBindingEntity>>

    @Upsert
    suspend fun upsertAssistantBinding(binding: BoardAssistantBindingEntity)

    @Query("DELETE FROM board_assistant_binding WHERE assistant_id = :assistantId")
    suspend fun deleteAssistantBinding(assistantId: String)

    @Query("SELECT * FROM board_conversation_binding WHERE conversation_id = :conversationId")
    suspend fun getConversationBinding(conversationId: String): BoardConversationBindingEntity?

    @Query("SELECT * FROM board_conversation_binding WHERE conversation_id = :conversationId")
    fun observeConversationBinding(conversationId: String): Flow<BoardConversationBindingEntity?>

    @Query("SELECT COUNT(*) FROM board_conversation_binding WHERE board_id = :boardId")
    fun observeConversationBindingCount(boardId: String): Flow<Int>

    @Upsert
    suspend fun upsertConversationBinding(binding: BoardConversationBindingEntity)

    @Query("DELETE FROM board_conversation_binding WHERE conversation_id = :conversationId")
    suspend fun deleteConversationBinding(conversationId: String)

    @Query("SELECT * FROM board_session WHERE board_id = :boardId AND conversation_id = :conversationId")
    suspend fun getSession(boardId: String, conversationId: String): BoardSessionEntity?

    @Query("SELECT * FROM board_session WHERE board_id = :boardId AND conversation_id = :conversationId")
    fun observeSession(boardId: String, conversationId: String): Flow<BoardSessionEntity?>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSessionIfAbsent(session: BoardSessionEntity)

    @Query(
        "UPDATE board_session SET seen_head_revision_id = :revisionId " +
            "WHERE board_id = :boardId AND conversation_id = :conversationId"
    )
    suspend fun setSeenHead(boardId: String, conversationId: String, revisionId: String?)

    @Query(
        "UPDATE board_session SET base_revision_id = :revisionId " +
            "WHERE board_id = :boardId AND conversation_id = :conversationId"
    )
    suspend fun setBase(boardId: String, conversationId: String, revisionId: String)

    @Query("SELECT * FROM board_revision WHERE id = :id")
    suspend fun getRevision(id: String): BoardRevisionEntity?

    /** Lightweight refs for branch resolution; the snapshot columns are left out. */
    @Query(
        "SELECT id, conversation_id, anchor_message_id, created_at FROM board_revision " +
            "WHERE board_id = :boardId AND conversation_id = :conversationId"
    )
    fun observeRevisionRefs(boardId: String, conversationId: String): Flow<List<BoardRevisionRefRow>>

    @Query(
        "SELECT id, conversation_id, anchor_message_id, created_at FROM board_revision " +
            "WHERE board_id = :boardId AND conversation_id = :conversationId"
    )
    suspend fun getRevisionRefs(boardId: String, conversationId: String): List<BoardRevisionRefRow>

    @Query(
        "SELECT id, conversation_id, created_at, source, note FROM board_revision " +
            "WHERE board_id = :boardId ORDER BY created_at DESC LIMIT :limit"
    )
    fun observeHistory(boardId: String, limit: Int): Flow<List<BoardHistoryRow>>

    @Query("SELECT * FROM board_revision WHERE board_id = :boardId ORDER BY created_at")
    suspend fun getAllRevisions(boardId: String): List<BoardRevisionEntity>

    @Insert
    suspend fun insertRevision(revision: BoardRevisionEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBlobs(blobs: List<BoardBlobEntity>)

    @Query("SELECT * FROM board_blob WHERE board_id = :boardId AND hash IN (:hashes)")
    suspend fun getBlobs(boardId: String, hashes: List<String>): List<BoardBlobEntity>

    @Query("SELECT * FROM board_blob WHERE board_id = :boardId")
    suspend fun getAllBlobs(boardId: String): List<BoardBlobEntity>

    @Transaction
    suspend fun saveAndUnbind(board: BoardEntity, conversationId: String) {
        upsertBoard(board)
        deleteConversationBinding(conversationId)
    }

    @Transaction
    suspend fun commitRevision(revision: BoardRevisionEntity, blobs: List<BoardBlobEntity>, now: Long) {
        insertBlobs(blobs)
        insertRevision(revision)
        setHead(revision.boardId, revision.id, now)
    }

    @Transaction
    suspend fun publishConversationBoard(
        board: BoardEntity,
        revision: BoardRevisionEntity?,
        blobs: List<BoardBlobEntity>,
        binding: BoardConversationBindingEntity,
        session: BoardSessionEntity,
        now: Long,
    ) {
        insertBoard(board)
        if (revision != null) {
            insertBlobs(blobs)
            insertRevision(revision)
            setHead(board.id, revision.id, now)
        }
        upsertConversationBinding(binding)
        insertSessionIfAbsent(session)
    }
}

data class BoardRevisionRefRow(
    @ColumnInfo("id") val id: String,
    @ColumnInfo("conversation_id") val conversationId: String?,
    @ColumnInfo("anchor_message_id") val anchorMessageId: String?,
    @ColumnInfo("created_at") val createdAt: Long,
)

data class BoardHistoryRow(
    val id: String,
    @ColumnInfo("conversation_id") val conversationId: String?,
    @ColumnInfo("created_at") val createdAt: Long,
    val source: String,
    val note: String,
)

package me.rerere.rikkihub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.data.board.WorkAttempt
import me.rerere.rikkihub.data.board.WorkBlock
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkOperation
import me.rerere.rikkihub.data.board.WorkReference
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkVersion

private const val CONVERSATION_TASKS =
    "SELECT * FROM work_task WHERE conversation_id = :conversationId ORDER BY created_at, rowid"
private const val VISIBLE_TASKS =
    "SELECT t.* FROM work_task t LEFT JOIN ConversationEntity c ON c.id = t.conversation_id WHERE c.deleted_at IS NULL"
private const val ACTIVE_TASKS =
    "$VISIBLE_TASKS AND t.status NOT IN ('COMPLETED','FAILED','STOPPED') ORDER BY t.created_at, t.rowid"
private const val RECOVERY_TASKS =
    "$VISIBLE_TASKS AND t.status IN ('INTERRUPTED','UNKNOWN') ORDER BY t.updated_at, t.rowid"
private const val DOCUMENTS = """
    SELECT * FROM work_version v WHERE v.kind = 'DOCUMENT' AND (
        :conversationId IS NULL OR v.conversation_id = :conversationId OR
        EXISTS (SELECT 1 FROM work_reference r WHERE r.conversation_id = :conversationId AND r.version_id = v.id)
    ) ORDER BY v.created_at DESC, v.rowid DESC"""

@Dao
interface WorkDAO {
    @Query(CONVERSATION_TASKS)
    fun observe(conversationId: String): Flow<List<WorkTask>>

    @Query(CONVERSATION_TASKS)
    suspend fun list(conversationId: String): List<WorkTask>

    @Query("$VISIBLE_TASKS AND t.status = 'QUEUED' ORDER BY t.updated_at, t.rowid")
    fun observeReady(): Flow<List<WorkTask>>

    @Query("$VISIBLE_TASKS ORDER BY t.created_at, t.rowid")
    fun observeOverview(): Flow<List<WorkTask>>

    @Query(RECOVERY_TASKS)
    fun observeRecovery(): Flow<List<WorkTask>>

    @Query(RECOVERY_TASKS)
    suspend fun recovery(): List<WorkTask>

    @Query(ACTIVE_TASKS)
    suspend fun active(): List<WorkTask>

    @Query(ACTIVE_TASKS)
    fun observeActive(): Flow<List<WorkTask>>

    @Query("SELECT EXISTS(SELECT 1 FROM work_version WHERE kind = 'DOCUMENT') OR " +
        "EXISTS($VISIBLE_TASKS AND (t.draft_id IS NOT NULL OR t.status NOT IN ('COMPLETED','STOPPED')))")
    fun hasWork(): Flow<Boolean>

    @Query("SELECT * FROM work_task WHERE conversation_id = :conversationId AND status NOT IN ('COMPLETED','FAILED','STOPPED')")
    suspend fun unfinished(conversationId: String): List<WorkTask>

    @Query("SELECT * FROM work_task WHERE status = 'SLEEPING' AND instr(wait_ids, :memberId) > 0")
    suspend fun waitingFor(memberId: String): List<WorkTask>

    @Query("SELECT * FROM work_task WHERE id = :id")
    suspend fun get(id: String): WorkTask?

    @Query("SELECT * FROM work_task WHERE conversation_id = :conversationId AND operation_key = :key")
    suspend fun find(conversationId: String, key: String): WorkTask?

    @Insert
    suspend fun insert(task: WorkTask)

    @Update
    suspend fun update(task: WorkTask)

    @Query("DELETE FROM work_task WHERE conversation_id = :conversationId")
    suspend fun deleteTasks(conversationId: String)

    @Query("DELETE FROM work_task WHERE id = :id")
    suspend fun deleteTask(id: String)

    @Insert
    suspend fun insert(attempt: WorkAttempt)

    @Update
    suspend fun update(attempt: WorkAttempt)

    @Query("SELECT * FROM work_attempt WHERE task_id = :id AND attempt = :attempt")
    suspend fun attempt(id: String, attempt: Int): WorkAttempt?

    @Query("SELECT * FROM work_attempt WHERE task_id = :id AND attempt <= :attempt AND history_id IS NOT NULL ORDER BY attempt DESC LIMIT 1")
    suspend fun history(id: String, attempt: Int): WorkAttempt?

    @Query("SELECT * FROM work_attempt WHERE task_id = :id ORDER BY attempt")
    suspend fun attempts(id: String): List<WorkAttempt>

    @Query("SELECT * FROM work_delivery WHERE id = :id")
    suspend fun delivery(id: String): WorkDelivery?

    @Query("SELECT * FROM work_delivery WHERE target_id = :id OR sender_id = :id ORDER BY created_at, rowid")
    suspend fun deliveries(id: String): List<WorkDelivery>

    @Query("SELECT d.* FROM work_delivery d JOIN work_task t ON t.question_id = d.id " +
        "WHERE d.target_id = :id AND d.kind = 'QUESTION' AND d.stage NOT IN ('FAILED','DISCARDED') " +
        "ORDER BY d.created_at, d.rowid")
    suspend fun openQuestions(id: String): List<WorkDelivery>

    @Query("SELECT * FROM work_operation WHERE operation_id = 'defer' AND name = 'DEFER' AND task_id IN " +
        "(SELECT id FROM work_task WHERE status IN ('UNKNOWN','INTERRUPTED'))")
    suspend fun deferrals(): List<WorkOperation>

    @Query("SELECT * FROM work_operation WHERE stage IN ('SENT','UNKNOWN','PENDING') AND name IN " +
        "('coordinate','rk__coordinate','coordinate.ask','coordinate.reply','coordinate.wait'," +
        "'coordinate.message','coordinate.wake','coordinate.status') AND task_id IN " +
        "(SELECT id FROM work_task WHERE status NOT IN ('COMPLETED','STOPPED'))")
    suspend fun unsettledContacts(): List<WorkOperation>

    @Query("SELECT * FROM work_delivery WHERE target_id = :id AND stage = 'PENDING' ORDER BY created_at, rowid")
    suspend fun pending(id: String): List<WorkDelivery>

    @Query("SELECT * FROM work_delivery WHERE target_id = :id AND attempt = :attempt ORDER BY created_at, rowid")
    suspend fun inbox(id: String, attempt: Int): List<WorkDelivery>

    @Insert
    suspend fun insert(delivery: WorkDelivery)

    @Update
    suspend fun update(delivery: WorkDelivery)

    @Query("SELECT * FROM work_operation WHERE task_id = :taskId AND operation_id = :operationId")
    suspend fun operation(taskId: String, operationId: String): WorkOperation?

    @Query("SELECT * FROM work_operation WHERE task_id = :id AND stage = 'PROCESSED' " +
        "AND operation_id = CAST(attempt AS TEXT) || ':' || :position ORDER BY attempt DESC LIMIT 1")
    suspend fun receipt(id: String, position: String): WorkOperation?

    @Query(
        "SELECT o.* FROM work_operation o JOIN work_task t ON o.task_id = t.id " +
            "WHERE t.conversation_id = :conversationId AND o.name = 'APPROVAL' AND o.scope = :messageId"
    )
    suspend fun approvals(conversationId: String, messageId: String): List<WorkOperation>

    @Query("SELECT * FROM work_operation WHERE task_id = :id ORDER BY created_at, rowid")
    suspend fun operations(id: String): List<WorkOperation>

    @Insert
    suspend fun insert(operation: WorkOperation)

    @Update
    suspend fun update(operation: WorkOperation)

    @Query("DELETE FROM work_operation WHERE task_id = :taskId AND operation_id = :operationId")
    suspend fun deleteOperation(taskId: String, operationId: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(block: WorkBlock)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBlocks(blocks: List<WorkBlock>): List<Long>

    @Query("SELECT body FROM work_block WHERE sha256 = :hash AND position = :position")
    suspend fun block(hash: String, position: Int): ByteArray?

    @Query("SELECT * FROM work_block WHERE sha256 = :sha256 AND position >= :from AND position < :to ORDER BY position ASC")
    suspend fun blocksRange(sha256: String, from: Int, to: Int): List<WorkBlock>

    @Insert
    suspend fun insert(version: WorkVersion)

    @Update
    suspend fun update(version: WorkVersion): Int

    @Query("SELECT * FROM work_version WHERE kind != 'STAGING' GROUP BY sha256, bytes")
    suspend fun storedContents(): List<WorkVersion>

    @Query("SELECT * FROM work_version WHERE kind = 'STAGING' AND created_at < :before")
    suspend fun unpublishedBefore(before: Long): List<WorkVersion>

    @Query("SELECT * FROM work_version WHERE id = :id AND kind != 'STAGING'")
    suspend fun version(id: String): WorkVersion?

    @Query("SELECT * FROM work_version WHERE id = :id AND kind IN ('DOCUMENT', 'VAULT')")
    fun observeDocument(id: String): Flow<List<WorkVersion>>

    @Query("SELECT MAX(version) FROM work_version WHERE document_id = :documentId")
    suspend fun latest(documentId: String): Int?

    @Query(
        "SELECT v.* FROM work_version v JOIN work_task t ON v.task_id = t.id WHERE v.task_id = :taskId " +
            "AND v.kind = 'DOCUMENT' AND v.id IS NOT t.result_id ORDER BY v.created_at, v.rowid"
    )
    suspend fun files(taskId: String): List<WorkVersion>

    @Query(DOCUMENTS)
    suspend fun documents(conversationId: String?): List<WorkVersion>

    @Query(DOCUMENTS)
    fun observeDocuments(conversationId: String?): Flow<List<WorkVersion>>

    @Query("SELECT EXISTS(SELECT 1 FROM work_version WHERE kind = 'DOCUMENT')")
    suspend fun hasDocuments(): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(reference: WorkReference)

    @Query("DELETE FROM work_reference WHERE conversation_id = :conversationId")
    suspend fun clearReferences(conversationId: String)

    @Query("SELECT * FROM work_version WHERE conversation_id = :conversationId")
    suspend fun ownedVersions(conversationId: String): List<WorkVersion>

    @Query("SELECT EXISTS(SELECT 1 FROM work_reference WHERE conversation_id = :conversationId AND version_id = :id)")
    suspend fun accessible(conversationId: String, id: String): Boolean

    @Query("SELECT DISTINCT version_id FROM work_reference")
    suspend fun referencedVersions(): List<String>

    @Query("SELECT * FROM work_version v WHERE kind = 'VAULT' AND conversation_id = '' " +
        "AND NOT EXISTS(SELECT 1 FROM work_reference r WHERE r.version_id = v.id)")
    suspend fun librarySnapshots(): List<WorkVersion>

    @Query("SELECT conversation_id FROM work_reference WHERE version_id = :id ORDER BY rowid LIMIT 1")
    suspend fun firstRecipient(id: String): String?

    @Query("DELETE FROM work_version WHERE id = :id")
    suspend fun removeVersion(id: String)

    @Query("DELETE FROM work_block WHERE sha256 = :hash AND NOT EXISTS(SELECT 1 FROM work_version WHERE sha256 = :hash)")
    suspend fun release(hash: String)
}

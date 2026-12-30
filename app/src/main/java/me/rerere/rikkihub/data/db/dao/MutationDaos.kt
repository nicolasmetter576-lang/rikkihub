package me.rerere.rikkihub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.data.db.entity.AttachmentRetentionEntity
import me.rerere.rikkihub.data.db.entity.ChatSendInputEntity
import me.rerere.rikkihub.data.db.entity.OperationReceiptEntity

private const val RECEIPT_SQLITE_IN_LIMIT = 900

// After a long offline period the generic pruner can run before undo expiry has released the originals.
private const val PRUNABLE_RECEIPT =
    "created_at < :olderThan AND phase IN ('APPLIED','FAILED','ROLLED_BACK','CANCELLED') " +
        "AND NOT (phase='APPLIED' AND domain IN ('MESSAGE_DELETE','MESSAGE_DELETE_REFERENCES'))"

/**
 * 操作 receipt DAO。receipt 与业务写同事务（Repository 的 withTransaction 内调用）；
 * phase 单调推进由业务层保证（同一 operationId 的 INTENTS/APPLIED 多次写是合法的
 * 相位更新，不是独立事务）。
 */
@Dao
interface OperationReceiptDAO {
    @Insert
    suspend fun insert(receipt: OperationReceiptEntity)

    @Query(
        "UPDATE operation_receipts SET phase=:phase, after_token=:afterToken, updated_at=:now " +
            "WHERE operation_id=:operationId AND phase=:expectedPhase AND after_token=:expectedAfterToken"
    )
    suspend fun advanceReceipt(
        operationId: String,
        expectedPhase: String,
        expectedAfterToken: String,
        phase: String,
        afterToken: String,
        now: Long,
    ): Int

    @Query(
        "SELECT * FROM operation_receipts WHERE domain='MESSAGE_DELETE' AND phase='APPLIED' " +
            "AND CAST(substr(after_token, instr(after_token, ':') + 1) AS INTEGER) <= :now"
    )
    suspend fun expiredMessageDeletions(now: Long): List<OperationReceiptEntity>

    /** UPSERT 相位：同 operationId 多次写覆盖（INTENT→APPLIED/FAILED/NEEDS_RECOVERY）。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(receipt: OperationReceiptEntity)

    @Query("SELECT * FROM operation_receipts WHERE operation_id = :operationId LIMIT 1")
    suspend fun get(operationId: String): OperationReceiptEntity?

    @Insert
    suspend fun enqueue(input: ChatSendInputEntity)

    @Query("SELECT target FROM chat_send_input WHERE operation_id=:key")
    suspend fun inputTarget(key: String): String?

    @Query("UPDATE chat_send_input SET target=:target WHERE operation_id=:key")
    suspend fun updateInputTarget(key: String, target: String): Int

    @Query("UPDATE chat_send_input SET target=:target, parts=:parts, uploads=:uploads WHERE operation_id=:key AND parts!=''")
    suspend fun replaceInput(key: String, target: String, parts: String, uploads: String): Int

    @Query("UPDATE chat_send_input SET target=:target, parts='', uploads='' WHERE operation_id=:key")
    suspend fun attachInput(key: String, target: String): Int

    @Query("UPDATE chat_send_input SET target=:target WHERE operation_id=:key AND parts=''")
    suspend fun updateAttachedInputTarget(key: String, target: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM chat_send_input WHERE operation_id=:key AND parts='')")
    suspend fun hasAttachedInput(key: String): Boolean

    @Query("DELETE FROM chat_send_input WHERE operation_id=:key")
    suspend fun removeInput(key: String)

    @Query("DELETE FROM chat_send_input WHERE conversation_id=:id")
    suspend fun clearInputs(id: String)

    @Query("SELECT DISTINCT conversation_id FROM chat_send_input ORDER BY position")
    suspend fun pendingChats(): List<String>

    data class Input(
        val operationId: String,
        val target: String,
        val phase: String,
        val bytes: Int,
    )

    @Query("SELECT i.operation_id AS operationId, i.target, r.phase, length(CAST(i.parts AS BLOB)) AS bytes " +
        "FROM chat_send_input i JOIN operation_receipts r ON i.operation_id = r.operation_id " +
        "WHERE i.conversation_id=:id ORDER BY i.position")
    suspend fun inputs(id: String): List<Input>

    @Query("SELECT i.operation_id AS operationId, i.target, r.phase, 0 AS bytes " +
        "FROM chat_send_input i JOIN operation_receipts r ON i.operation_id = r.operation_id " +
        "WHERE i.conversation_id=:id AND i.parts='' ORDER BY i.position")
    suspend fun attachedInputs(id: String): List<Input>

    @Query("SELECT substr(CAST(parts AS BLOB), :offset+1, :length) FROM chat_send_input WHERE operation_id=:key")
    suspend fun readInput(key: String, offset: Int, length: Int): ByteArray

    @Query("SELECT EXISTS(SELECT 1 FROM chat_send_input WHERE instr(parts, :needle)>0)")
    suspend fun inputReferences(needle: String): Boolean

    @Query("SELECT uploads FROM chat_send_input WHERE uploads != ''")
    suspend fun inputUploads(): List<String>

    @Query("SELECT uploads FROM chat_send_input WHERE conversation_id=:id AND uploads != ''")
    suspend fun inputUploadsForChat(id: String): List<String>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM conversationentity WHERE id=:chat AND generation=:generation " +
            "AND assistant_id=:assistant AND reply_epoch=:epoch AND deleted_at IS NULL)"
    )
    suspend fun matchesSendPath(chat: String, generation: Long, assistant: String, epoch: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM chat_send_input WHERE conversation_id=:id)")
    suspend fun hasInputs(id: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM chat_send_input i JOIN operation_receipts r ON i.operation_id = r.operation_id " +
        "WHERE i.conversation_id=:id AND (i.parts != '' OR r.phase IN ('ATTACHED', 'WRITING')))")
    suspend fun hasPendingBusyInputs(id: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM chat_send_input WHERE conversation_id=:id AND parts != '')")
    suspend fun hasQueuedInputs(id: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM operation_receipts WHERE object_key=:owner AND domain='CHAT_SEND' AND phase='UNCONFIRMED')")
    suspend fun hasUnconfirmedSend(owner: String): Boolean

    @Query("UPDATE operation_receipts SET phase=:phase, updated_at=:now WHERE operation_id=:key AND phase IN (:from)")
    suspend fun advanceInput(key: String, from: List<String>, phase: String, now: Long): Int

    @Query("UPDATE operation_receipts SET phase=:newPhase, before_token=:newBeforeToken, after_token='', updated_at=:now " +
        "WHERE operation_id=:key AND phase=:fromPhase AND before_token=:expectedBeforeToken")
    suspend fun advanceInputWithToken(
        key: String,
        fromPhase: String,
        expectedBeforeToken: String,
        newPhase: String,
        newBeforeToken: String,
        now: Long,
    ): Int

    @Query("UPDATE operation_receipts SET phase='HELD', updated_at=:now WHERE object_key=:owner " +
        "AND operation_id LIKE 'chat-send:%' AND phase IN ('QUEUED','HELD','EDITING','PREPARING')")
    suspend fun holdInputs(owner: String, now: Long)

    @Query("UPDATE operation_receipts SET phase=:phase, updated_at=:now WHERE object_key=:owner " +
        "AND operation_id LIKE 'chat-send:%' AND phase IN ('QUEUED','HELD','EDITING','PREPARING','ATTACHED')")
    suspend fun suspendInputs(owner: String, phase: String, now: Long)

    @Query("SELECT object_key FROM operation_receipts WHERE domain='AGY_SEARCH' AND phase='PENDING'")
    suspend fun pendingSearchIndexes(): List<String>

    @Query("""SELECT * FROM operation_receipts WHERE operation_id LIKE 'agy:%' AND phase='QUEUED'
        AND created_at < :before ORDER BY created_at""")
    suspend fun queuedAgyRequests(before: Long): List<OperationReceiptEntity>

    @Query("""UPDATE operation_receipts SET phase=:phase, after_token=:result, updated_at=:now
        WHERE object_key=:chat AND phase='JOINED' AND after_token=:owner""")
    suspend fun finishJoinedRequests(chat: String, owner: String, phase: String, result: String, now: Long)

    @Query("SELECT * FROM operation_receipts WHERE object_key = :objectKey ORDER BY created_at DESC")
    suspend fun listByObject(objectKey: String): List<OperationReceiptEntity>

    @Query("SELECT * FROM operation_receipts WHERE domain = :domain ORDER BY created_at DESC")
    suspend fun listByDomain(domain: String): List<OperationReceiptEntity>

    @Query("SELECT * FROM operation_receipts WHERE domain = :domain AND object_key = :objectKey ORDER BY created_at DESC")
    suspend fun listByDomainAndObject(domain: String, objectKey: String): List<OperationReceiptEntity>

    @Query("SELECT * FROM operation_receipts WHERE domain = :domain AND phase IN (:phases) ORDER BY created_at ASC")
    suspend fun listByDomainAndPhases(domain: String, phases: List<String>): List<OperationReceiptEntity>

    @Query(
        "UPDATE operation_receipts SET phase=:phase, after_token=:afterToken, error_code=:errorCode, updated_at=:now " +
            "WHERE operation_id=:operationId AND phase=:expectedPhase"
    )
    suspend fun advanceDomainPhase(
        operationId: String,
        expectedPhase: String,
        phase: String,
        afterToken: String,
        errorCode: String,
        now: Long,
    ): Int

    @Query(
        "UPDATE operation_receipts SET after_token=:afterToken, updated_at=:now " +
            "WHERE operation_id=:operationId AND phase=:expectedPhase AND after_token=:expectedAfterToken"
    )
    suspend fun updateAfterTokenCas(
        operationId: String,
        expectedPhase: String,
        expectedAfterToken: String,
        afterToken: String,
        now: Long,
    ): Int

    @Query("DELETE FROM operation_receipts WHERE domain = :domain AND object_key = :objectKey")
    suspend fun deleteByDomainAndObject(domain: String, objectKey: String): Int

    @Query("DELETE FROM operation_receipts WHERE domain = :domain AND object_key IN (:objectKeys)")
    suspend fun deleteByDomainAndObjects(domain: String, objectKeys: List<String>): Int

    /** 启动扫描：仍停在 INTENT/APPLYING 相位的 operationId（Vault 缺失时的参与记录重建）。 */
    @Query("SELECT operation_id FROM operation_receipts WHERE phase IN ('INTENT', 'APPLYING')")
    suspend fun openOperationIds(): List<String>

    @Query("SELECT * FROM operation_receipts ORDER BY created_at DESC LIMIT :limit")
    fun recentFlow(limit: Int): Flow<List<OperationReceiptEntity>>

    @Query("DELETE FROM operation_receipts WHERE $PRUNABLE_RECEIPT")
    suspend fun pruneAllFinishedBefore(olderThan: Long): Int

    @Query("SELECT operation_id FROM operation_receipts WHERE $PRUNABLE_RECEIPT")
    suspend fun listFinishedIdsBefore(olderThan: Long): List<String>

    @Query("DELETE FROM operation_receipts WHERE operation_id IN (:operationIds)")
    suspend fun deleteByIds(operationIds: List<String>): Int

    @Transaction
    suspend fun pruneFinishedBefore(olderThan: Long, protectedProposalIds: Set<String> = emptySet()): Int {
        if (protectedProposalIds.isEmpty()) return pruneAllFinishedBefore(olderThan)
        val idsToDelete = listFinishedIdsBefore(olderThan).filterNot { opId ->
            opId in protectedProposalIds || opId.substringBefore('/') in protectedProposalIds
        }
        var deleted = 0
        for (chunk in idsToDelete.chunked(RECEIPT_SQLITE_IN_LIMIT)) {
            deleted += deleteByIds(chunk)
        }
        return deleted
    }

    // 一次移除多段对话的引用还会为每段写入 <operationId>#<index>。
    @Query("DELETE FROM operation_receipts WHERE substr(operation_id, 1, instr(operation_id || '#', '#') - 1) IN (:ids)")
    suspend fun deleteManagementReceipts(ids: List<String>)

    @Query("DELETE FROM operation_receipts WHERE operation_id = :operationId")
    suspend fun delete(operationId: String): Int
}

/**
 * 持久回收租约 DAO（重启后仍生效；纯内存 AttachmentLeaseRegistry 不能代替它）。
 * 删除路径：保留期内任何引用复查阻止删盘；到期经 sweeper 复查后逐条移除。
 */
@Dao
interface AttachmentRetentionDAO {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: AttachmentRetentionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<AttachmentRetentionEntity>)

    @Query("SELECT * FROM attachment_retention WHERE relative_path = :relativePath LIMIT 1")
    suspend fun get(relativePath: String): AttachmentRetentionEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM attachment_retention WHERE relative_path = :relativePath AND expires_at > :now)")
    suspend fun isRetained(relativePath: String, now: Long): Boolean

    @Query("SELECT relative_path FROM attachment_retention WHERE expires_at > :nowMillis")
    suspend fun getActiveRetainedPaths(nowMillis: Long): List<String>

    @Query("SELECT * FROM attachment_retention WHERE expires_at <= :now ORDER BY expires_at ASC")
    suspend fun expired(now: Long): List<AttachmentRetentionEntity>

    @Query("SELECT * FROM attachment_retention WHERE conversation_id = :conversationId")
    suspend fun listByConversation(conversationId: String): List<AttachmentRetentionEntity>

    @Query("SELECT * FROM attachment_retention ORDER BY created_at ASC")
    suspend fun listAll(): List<AttachmentRetentionEntity>

    @Query("DELETE FROM attachment_retention WHERE relative_path = :relativePath")
    suspend fun delete(relativePath: String): Int

    @Query("DELETE FROM attachment_retention WHERE relative_path IN (:paths)")
    suspend fun deleteAll(paths: List<String>): Int

    @Query("DELETE FROM attachment_retention WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String): Int
}

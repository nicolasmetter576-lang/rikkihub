package me.rerere.rikkihub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import me.rerere.rikkihub.data.db.entity.MessageNodeEntity

@Dao
interface MessageNodeDAO {
    // 使用与 messages 相同的 JSON 编码，保守保留所有分支中出现的 URL。
    // deleted_at IS NULL：软删除会话的附件由 attachment_retention 承担，
    // 引用检查只覆盖活跃会话（否则墓碑里的旧 URL 会永远阻止文件回收）。
    @Query(
        "SELECT EXISTS(SELECT 1 FROM message_node mn " +
            "JOIN conversationentity c ON c.id = mn.conversation_id " +
            "WHERE c.deleted_at IS NULL AND instr(mn.messages, :encodedFileUrl) > 0)"
    )
    suspend fun hasFileReference(encodedFileUrl: String): Boolean

    /**
     * 裸片段 instr 查询（调用方负责构造 needle，不要加引号/转义）。
     * 用于存储清理的多形态引用检查：能覆盖 JSON 串内 `\"file://…\"`
     * 转义嵌套等带引号 needle 命不中的场景。同样只覆盖活跃会话。
     */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM message_node mn " +
            "JOIN conversationentity c ON c.id = mn.conversation_id " +
            "WHERE c.deleted_at IS NULL AND instr(mn.messages, :needle) > 0)"
    )
    suspend fun hasRawFileReference(needle: String): Boolean

    /** 含 [needle]（一条消息的 id）的节点：逐处审阅判断一条回复还在不在，只解码命中的节点。 */
    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId AND instr(messages, :needle) > 0")
    suspend fun findNodesContaining(conversationId: String, needle: String): List<MessageNodeEntity>

    @Query("SELECT id FROM message_node WHERE conversation_id = :conversationId AND id IN (:nodeIds)")
    suspend fun getExistingNodeIds(conversationId: String, nodeIds: List<String>): List<String>

    // 注意：不加 deleted_at 过滤——tombstone 恢复需要能读回已删会话的节点；
    // 父行是否活跃由 ConversationDAO 侧控制，节点查询保持按 conversation_id 中立。
    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId " +
            "ORDER BY node_index ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity>

    @Query(
        "SELECT id FROM message_node WHERE conversation_id = :conversationId " +
            "ORDER BY node_index ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getNodeIdsOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int,
    ): List<String>

    @Query("SELECT * FROM message_node WHERE id = :id AND conversation_id = :conversationId")
    suspend fun getNodeById(conversationId: String, id: String): MessageNodeEntity?

    @Query("SELECT * FROM message_node WHERE id IN (:nodeIds)")
    suspend fun getNodesByIds(nodeIds: List<String>): List<MessageNodeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(nodes: List<MessageNodeEntity>)

    /**
     * dirty（跳页加载）会话的增量节点写回：只插/改调用方给出的节点，
     * 绝不删除调用方未给出的行——不完整内存态不能把未读到的节点抹掉。
     */
    suspend fun upsertChangedNodes(nodes: List<MessageNodeEntity>) = insertAll(nodes)

    @Query("DELETE FROM message_node WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    @Query("DELETE FROM message_node WHERE conversation_id = :conversationId AND id IN (:nodeIds)")
    suspend fun deleteByIds(conversationId: String, nodeIds: List<String>)

    @Query("UPDATE message_node SET select_index = :selectIndex WHERE id = :nodeId AND conversation_id = :conversationId")
    suspend fun updateSelectIndex(conversationId: String, nodeId: String, selectIndex: Int)

    @Query("UPDATE message_node SET node_index = :nodeIndex, select_index = :selectIndex WHERE id = :id AND conversation_id = :conversationId")
    suspend fun updatePositionAndSelection(
        conversationId: String,
        id: String,
        nodeIndex: Int,
        selectIndex: Int,
    )

    @Query(
        "SELECT messages FROM message_node " +
            "WHERE conversation_id IN (:conversationIds) AND instr(messages, '/subagent_runs/') > 0"
    )
    suspend fun getSubagentReferencingMessages(conversationIds: List<String>): List<String>

    @Query(
        "SELECT messages FROM message_node " +
            "WHERE conversation_id IN (:conversationIds) AND instr(messages, '/codemode_runs/') > 0"
    )
    suspend fun getCodemodeReferencingMessages(conversationIds: List<String>): List<String>

    // 只取首个引用附近的原文，避免为冷启动预筛加载整个大节点。片段外的引用由逐文件查询兜底。
    @Query(
        "SELECT mn.rowid AS rowId, substr(mn.messages, instr(mn.messages, '/codemode_runs/'), 4096) AS messages " +
            "FROM message_node mn JOIN conversationentity c ON c.id = mn.conversation_id " +
            "WHERE c.deleted_at IS NULL AND mn.rowid > :afterRowId AND instr(mn.messages, '/codemode_runs/') > 0 " +
            "ORDER BY mn.rowid ASC LIMIT :limit"
    )
    suspend fun getActiveCodemodeReferenceSnippets(afterRowId: Long, limit: Int): List<ActiveMessageNodeRow>

    // 消息节点数（重新生成的分支不另算）
    @Query("SELECT COUNT(*) FROM message_node")
    suspend fun countAll(): Int

    /**
     * 单遍流式扫描活跃会话中可能包含 `upload/` 引用的消息节点（keyset 分页，候选预筛）。
     * SQL 层覆盖普通斜杠 `upload/` 以及任意层反斜杠转义前缀 `upload\`（含 `upload\/`、`upload\\/`、`upload\\\/` 及更深层），
     * 过滤掉绝大多数无关行，具体路径由 Kotlin 提取器精确解析。
     */
    @Query(
        "SELECT mn.rowid AS rowId, mn.messages AS messages FROM message_node mn " +
            "JOIN conversationentity c ON c.id = mn.conversation_id " +
            "WHERE c.deleted_at IS NULL AND mn.rowid > :afterRowId " +
            "AND (instr(mn.messages, 'upload/') > 0 " +
            "OR instr(mn.messages, 'upload\\') > 0) " +
            "ORDER BY mn.rowid ASC LIMIT :limit"
    )
    suspend fun getActiveUploadMessageRowsAfter(
        afterRowId: Long,
        limit: Int,
    ): List<ActiveMessageNodeRow>

    /**
     * 活跃会话世代/修订戳：用于检测批处理清理期间是否并发发生了软删会话恢复、导入或变更。
     */
    @Query(
        "SELECT COUNT(*) AS activeCount, " +
            "COALESCE(SUM(generation), 0) AS generationSum, " +
            "COALESCE(SUM(revision), 0) AS revisionSum " +
            "FROM conversationentity WHERE deleted_at IS NULL"
    )
    suspend fun getActiveConversationStamp(): ActiveConversationStampRow
}

data class ActiveMessageNodeRow(
    val rowId: Long,
    val messages: String,
)

data class ActiveConversationStampRow(
    val activeCount: Long,
    val generationSum: Long,
    val revisionSum: Long,
)

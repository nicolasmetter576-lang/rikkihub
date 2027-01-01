package me.rerere.rikkihub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.ui.INLINE_NODE_BYTES
import me.rerere.rikkihub.data.db.entity.MessageNodeEntity
import java.nio.charset.CharacterCodingException

private const val NODE_COLUMNS =
    "mn.rowid AS rowId, mn.id, mn.conversation_id AS conversationId, mn.node_index AS nodeIndex, " +
        "mn.select_index AS selectIndex, length(CAST(mn.messages AS BLOB)) AS messageBytes, " +
        "CASE WHEN length(CAST(mn.messages AS BLOB)) <= $INLINE_NODE_BYTES THEN mn.messages END AS messages"

private const val KEYED_NODE_COLUMNS =
    "$NODE_COLUMNS, mn.node_index AS sortNodeIndex"

internal const val ACTIVE_NODE =
    "NOT EXISTS (SELECT 1 FROM reply_tail_node t WHERE t.conversation_id = mn.conversation_id AND t.node_id = mn.id)"

private const val ACTIVE_WRITE =
    "conversation_id = :conversationId AND NOT EXISTS (SELECT 1 FROM reply_tail_node t " +
        "WHERE t.conversation_id = :conversationId AND t.node_id = message_node.id)"

private const val NODE_PAGE = "ORDER BY mn.node_index, mn.rowid LIMIT :limit OFFSET :offset"

@Dao
interface MessageNodeDAO : ReplyTailDAO {
    data class NodeRow(
        val rowId: Long,
        val id: String,
        val conversationId: String,
        val nodeIndex: Int,
        val selectIndex: Int,
        val messageBytes: Int,
        val messages: String?,
    )

    data class KeyedNodeRow(
        val rowId: Long,
        val id: String,
        val conversationId: String,
        val nodeIndex: Int,
        val sortNodeIndex: Long,
        val selectIndex: Int,
        val messageBytes: Int,
        val messages: String?,
    )

    data class NodeCursorKey(
        val nodeIndex: Long,
        val rowId: Long,
    )

    data class KeyedMessageNode(
        val key: NodeCursorKey,
        val entity: MessageNodeEntity,
    )

    @Query(
        "SELECT substr(CAST(messages AS BLOB), :offset + 1, :size) FROM message_node " +
            "WHERE rowid = :rowId AND id = :id AND conversation_id = :conversationId"
    )
    suspend fun messageChunk(rowId: Long, id: String, conversationId: String, offset: Int, size: Int): ByteArray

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

    @Query(
        "SELECT $NODE_COLUMNS FROM message_node mn WHERE mn.conversation_id=:conversationId " +
            "AND $ACTIVE_NODE AND instr(mn.messages, :needle) > 0"
    )
    suspend fun activeReferencingRows(conversationId: String, needle: String): List<NodeRow>

    @Transaction
    suspend fun findNodesContaining(conversationId: String, needle: String): List<MessageNodeEntity> =
        activeReferencingRows(conversationId, needle).map { readNode(it) }

    @Transaction
    suspend fun findOriginalNodesContaining(conversationId: String, needle: String): List<MessageNodeEntity> =
        referencingRows(listOf(conversationId), needle).map { readNode(it) }

    @Query("SELECT id FROM message_node WHERE conversation_id = :conversationId AND id IN (:nodeIds)")
    suspend fun getExistingNodeIds(conversationId: String, nodeIds: List<String>): List<String>

    // 注意：不加 deleted_at 过滤——tombstone 恢复需要能读回已删会话的节点；
    // 父行是否活跃由 ConversationDAO 侧控制，节点查询保持按 conversation_id 中立。
    @Query(
        "SELECT $NODE_COLUMNS FROM message_node mn WHERE mn.conversation_id = :conversationId AND $ACTIVE_NODE $NODE_PAGE"
    )
    suspend fun nodeRowsPaged(conversationId: String, limit: Int, offset: Int): List<NodeRow>

    @Transaction
    suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity> = nodeRowsPaged(conversationId, limit, offset).map { readNode(it) }

    @Query(
        "SELECT mn.id FROM message_node mn WHERE mn.conversation_id = :conversationId AND $ACTIVE_NODE $NODE_PAGE"
    )
    suspend fun getNodeIdsOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int,
    ): List<String>

    @Query("SELECT $NODE_COLUMNS FROM message_node mn WHERE mn.id = :id AND mn.conversation_id = :conversationId AND $ACTIVE_NODE")
    suspend fun nodeRow(conversationId: String, id: String): NodeRow?

    @Transaction
    suspend fun getNodeById(conversationId: String, id: String): MessageNodeEntity? =
        nodeRow(conversationId, id)?.let { readNode(it) }

    @Query("SELECT $NODE_COLUMNS FROM message_node mn WHERE mn.conversation_id=:conversationId $NODE_PAGE")
    suspend fun originalRowsPaged(conversationId: String, limit: Int, offset: Int): List<NodeRow>

    @Transaction
    suspend fun getOriginalNodesPaged(conversationId: String, limit: Int, offset: Int): List<MessageNodeEntity> =
        originalRowsPaged(conversationId, limit, offset).map { readNode(it) }

    @Query("SELECT mn.id FROM message_node mn WHERE mn.conversation_id=:conversationId $NODE_PAGE")
    suspend fun getOriginalNodeIdsPaged(conversationId: String, limit: Int, offset: Int): List<String>

    @Query("SELECT $NODE_COLUMNS FROM message_node mn WHERE mn.id = :id AND mn.conversation_id = :conversationId")
    suspend fun originalNodeRow(conversationId: String, id: String): NodeRow?

    @Transaction
    suspend fun getOriginalNodeById(conversationId: String, id: String): MessageNodeEntity? =
        originalNodeRow(conversationId, id)?.let { readNode(it) }

    // ---- Keyset (node_index, rowid) pagination for active (with reply tails) & original (without tails) ----

    @Query(
        "SELECT $KEYED_NODE_COLUMNS FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND $ACTIVE_NODE " +
            "ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun activeKeyedRowsFirstPage(conversationId: String, limit: Int): List<KeyedNodeRow>

    @Query(
        "SELECT $KEYED_NODE_COLUMNS FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND mn.node_index = :lastNodeIndex AND mn.rowid > :lastRowId " +
            "AND $ACTIVE_NODE ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun activeKeyedRowsSameIndexAfter(
        conversationId: String,
        lastNodeIndex: Long,
        lastRowId: Long,
        limit: Int,
    ): List<KeyedNodeRow>

    @Query(
        "SELECT $KEYED_NODE_COLUMNS FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND mn.node_index > :lastNodeIndex " +
            "AND $ACTIVE_NODE ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun activeKeyedRowsNextIndexAfter(
        conversationId: String,
        lastNodeIndex: Long,
        limit: Int,
    ): List<KeyedNodeRow>

    @Transaction
    suspend fun getActiveNodesFirstPage(conversationId: String, limit: Int): List<KeyedMessageNode> =
        if (limit <= 0) emptyList() else activeKeyedRowsFirstPage(conversationId, limit).map { readKeyedNode(it) }

    @Transaction
    suspend fun getActiveNodesAfter(
        conversationId: String,
        lastNodeIndex: Long,
        lastRowId: Long,
        limit: Int,
    ): List<KeyedMessageNode> {
        if (limit <= 0) return emptyList()
        val sameIndexRows = activeKeyedRowsSameIndexAfter(conversationId, lastNodeIndex, lastRowId, limit)
        val remaining = limit - sameIndexRows.size
        val nextIndexRows = if (remaining > 0) {
            activeKeyedRowsNextIndexAfter(conversationId, lastNodeIndex, remaining)
        } else {
            emptyList()
        }
        val result = ArrayList<KeyedMessageNode>(sameIndexRows.size + nextIndexRows.size)
        for (row in sameIndexRows) result.add(readKeyedNode(row))
        for (row in nextIndexRows) result.add(readKeyedNode(row))
        return result
    }

    @Query(
        "SELECT mn.node_index AS nodeIndex, mn.rowid AS rowId FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND $ACTIVE_NODE " +
            "ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun getActiveNodeKeysFirstPage(conversationId: String, limit: Int): List<NodeCursorKey>

    @Query(
        "SELECT mn.node_index AS nodeIndex, mn.rowid AS rowId FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND mn.node_index = :lastNodeIndex AND mn.rowid > :lastRowId " +
            "AND $ACTIVE_NODE ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun activeNodeKeysSameIndexAfter(
        conversationId: String,
        lastNodeIndex: Long,
        lastRowId: Long,
        limit: Int,
    ): List<NodeCursorKey>

    @Query(
        "SELECT mn.node_index AS nodeIndex, mn.rowid AS rowId FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND mn.node_index > :lastNodeIndex " +
            "AND $ACTIVE_NODE ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun activeNodeKeysNextIndexAfter(
        conversationId: String,
        lastNodeIndex: Long,
        limit: Int,
    ): List<NodeCursorKey>

    @Transaction
    suspend fun getActiveNodeKeysAfter(
        conversationId: String,
        lastNodeIndex: Long,
        lastRowId: Long,
        limit: Int,
    ): List<NodeCursorKey> {
        if (limit <= 0) return emptyList()
        val sameIndex = activeNodeKeysSameIndexAfter(conversationId, lastNodeIndex, lastRowId, limit)
        val remaining = limit - sameIndex.size
        if (remaining <= 0) return sameIndex
        val nextIndex = activeNodeKeysNextIndexAfter(conversationId, lastNodeIndex, remaining)
        return if (nextIndex.isEmpty()) sameIndex else sameIndex + nextIndex
    }

    @Query(
        "SELECT $KEYED_NODE_COLUMNS FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND mn.node_index = :nodeIndex AND mn.rowid = :rowId " +
            "AND $ACTIVE_NODE"
    )
    suspend fun activeKeyedRowByKey(conversationId: String, nodeIndex: Long, rowId: Long): KeyedNodeRow?

    @Transaction
    suspend fun getActiveNodeByKey(conversationId: String, nodeIndex: Long, rowId: Long): KeyedMessageNode? =
        activeKeyedRowByKey(conversationId, nodeIndex, rowId)?.let { readKeyedNode(it) }

    @Query("SELECT COUNT(*) FROM message_node mn WHERE mn.conversation_id = :conversationId AND $ACTIVE_NODE")
    suspend fun countActiveNodes(conversationId: String): Int

    @Query(
        "SELECT mn.node_index AS nodeIndex, mn.rowid AS rowId FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND $ACTIVE_NODE " +
            "ORDER BY mn.node_index, mn.rowid LIMIT 1 OFFSET :offset"
    )
    suspend fun getActiveNodeKeyAtOffset(conversationId: String, offset: Int): NodeCursorKey?

    @Query(
        "SELECT $KEYED_NODE_COLUMNS FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId " +
            "ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun originalKeyedRowsFirstPage(conversationId: String, limit: Int): List<KeyedNodeRow>

    @Query(
        "SELECT $KEYED_NODE_COLUMNS FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND mn.node_index = :lastNodeIndex AND mn.rowid > :lastRowId " +
            "ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun originalKeyedRowsSameIndexAfter(
        conversationId: String,
        lastNodeIndex: Long,
        lastRowId: Long,
        limit: Int,
    ): List<KeyedNodeRow>

    @Query(
        "SELECT $KEYED_NODE_COLUMNS FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND mn.node_index > :lastNodeIndex " +
            "ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun originalKeyedRowsNextIndexAfter(
        conversationId: String,
        lastNodeIndex: Long,
        limit: Int,
    ): List<KeyedNodeRow>

    @Transaction
    suspend fun getOriginalNodesFirstPage(conversationId: String, limit: Int): List<KeyedMessageNode> =
        if (limit <= 0) emptyList() else originalKeyedRowsFirstPage(conversationId, limit).map { readKeyedNode(it) }

    @Transaction
    suspend fun getOriginalNodesAfter(
        conversationId: String,
        lastNodeIndex: Long,
        lastRowId: Long,
        limit: Int,
    ): List<KeyedMessageNode> {
        if (limit <= 0) return emptyList()
        val sameIndexRows = originalKeyedRowsSameIndexAfter(conversationId, lastNodeIndex, lastRowId, limit)
        val remaining = limit - sameIndexRows.size
        val nextIndexRows = if (remaining > 0) {
            originalKeyedRowsNextIndexAfter(conversationId, lastNodeIndex, remaining)
        } else {
            emptyList()
        }
        val result = ArrayList<KeyedMessageNode>(sameIndexRows.size + nextIndexRows.size)
        for (row in sameIndexRows) result.add(readKeyedNode(row))
        for (row in nextIndexRows) result.add(readKeyedNode(row))
        return result
    }

    @Query(
        "SELECT mn.node_index AS nodeIndex, mn.rowid AS rowId FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId " +
            "ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun getOriginalNodeKeysFirstPage(conversationId: String, limit: Int): List<NodeCursorKey>

    @Query(
        "SELECT mn.node_index AS nodeIndex, mn.rowid AS rowId FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND mn.node_index = :lastNodeIndex AND mn.rowid > :lastRowId " +
            "ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun originalNodeKeysSameIndexAfter(
        conversationId: String,
        lastNodeIndex: Long,
        lastRowId: Long,
        limit: Int,
    ): List<NodeCursorKey>

    @Query(
        "SELECT mn.node_index AS nodeIndex, mn.rowid AS rowId FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND mn.node_index > :lastNodeIndex " +
            "ORDER BY mn.node_index, mn.rowid LIMIT :limit"
    )
    suspend fun originalNodeKeysNextIndexAfter(
        conversationId: String,
        lastNodeIndex: Long,
        limit: Int,
    ): List<NodeCursorKey>

    @Transaction
    suspend fun getOriginalNodeKeysAfter(
        conversationId: String,
        lastNodeIndex: Long,
        lastRowId: Long,
        limit: Int,
    ): List<NodeCursorKey> {
        if (limit <= 0) return emptyList()
        val sameIndex = originalNodeKeysSameIndexAfter(conversationId, lastNodeIndex, lastRowId, limit)
        val remaining = limit - sameIndex.size
        if (remaining <= 0) return sameIndex
        val nextIndex = originalNodeKeysNextIndexAfter(conversationId, lastNodeIndex, remaining)
        return if (nextIndex.isEmpty()) sameIndex else sameIndex + nextIndex
    }

    @Query(
        "SELECT $KEYED_NODE_COLUMNS FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND mn.node_index = :nodeIndex AND mn.rowid = :rowId"
    )
    suspend fun originalKeyedRowByKey(conversationId: String, nodeIndex: Long, rowId: Long): KeyedNodeRow?

    @Transaction
    suspend fun getOriginalNodeByKey(conversationId: String, nodeIndex: Long, rowId: Long): KeyedMessageNode? =
        originalKeyedRowByKey(conversationId, nodeIndex, rowId)?.let { readKeyedNode(it) }

    @Query("SELECT COUNT(*) FROM message_node mn WHERE mn.conversation_id = :conversationId")
    suspend fun countOriginalNodes(conversationId: String): Int

    @Query(
        "SELECT mn.node_index AS nodeIndex, mn.rowid AS rowId FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId " +
            "ORDER BY mn.node_index, mn.rowid LIMIT 1 OFFSET :offset"
    )
    suspend fun getOriginalNodeKeyAtOffset(conversationId: String, offset: Int): NodeCursorKey?

    @Query(
        "SELECT $NODE_COLUMNS FROM reply_tail_node t " +
            "JOIN message_node mn ON mn.conversation_id=t.conversation_id AND mn.id=t.node_id " +
            "WHERE t.conversation_id=:conversationId AND t.tail_id=:tailId ORDER BY t.ordinal LIMIT :limit OFFSET :offset"
    )
    suspend fun tailRowsPaged(conversationId: String, tailId: String, limit: Int, offset: Int): List<NodeRow>

    @Transaction
    suspend fun getTailNodesPaged(conversationId: String, tailId: String, limit: Int, offset: Int): List<MessageNodeEntity> =
        tailRowsPaged(conversationId, tailId, limit, offset).map { readNode(it) }

    @Query(
        "SELECT $NODE_COLUMNS FROM message_node mn JOIN conversationentity c ON c.id=mn.conversation_id " +
            "WHERE c.deleted_at IS NULL AND mn.id IN (:nodeIds) AND $ACTIVE_NODE"
    )
    suspend fun activeRowsByIds(nodeIds: List<String>): List<NodeRow>

    @Transaction
    suspend fun getActiveNodesByIds(nodeIds: List<String>): List<MessageNodeEntity> =
        activeRowsByIds(nodeIds).map { readNode(it) }

    // Favorites can reach parked nodes, except while their branch is pending deletion.
    @Query(
        "SELECT $NODE_COLUMNS FROM message_node mn JOIN conversationentity c ON c.id=mn.conversation_id " +
            "WHERE c.deleted_at IS NULL AND mn.id IN (:nodeIds) AND NOT EXISTS (" +
            "SELECT 1 FROM reply_tail_node t JOIN reply_tail p ON p.conversation_id=t.conversation_id AND p.tail_id=t.tail_id " +
            "WHERE t.conversation_id=mn.conversation_id AND t.node_id=mn.id AND p.undo_token IS NOT NULL)"
    )
    suspend fun nodeRowsByIds(nodeIds: List<String>): List<NodeRow>

    @Transaction
    suspend fun getNodesByIds(nodeIds: List<String>): List<MessageNodeEntity> =
        nodeRowsByIds(nodeIds).map { readNode(it) }

    @Query(
        "SELECT $NODE_COLUMNS FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId AND $ACTIVE_NODE " +
            "ORDER BY mn.node_index DESC, mn.rowid DESC LIMIT :limit"
    )
    suspend fun latestActiveNodeRows(conversationId: String, limit: Int): List<NodeRow>

    @Query(
        "SELECT $NODE_COLUMNS FROM message_node mn " +
            "WHERE mn.conversation_id = :conversationId " +
            "ORDER BY mn.node_index DESC, mn.rowid DESC LIMIT :limit"
    )
    suspend fun latestOriginalNodeRows(conversationId: String, limit: Int): List<NodeRow>

    @Query(
        "SELECT conversation_id FROM reply_tail WHERE conversation_id IN (:conversationIds) " +
            "UNION " +
            "SELECT conversation_id FROM reply_tail_node WHERE conversation_id IN (:conversationIds)"
    )
    suspend fun conversationIdsWithReplyTails(conversationIds: List<String>): List<String>

    @Transaction
    suspend fun latestActiveNodeRowsByConversations(
        conversationIds: List<String>,
        limitPerConversation: Int,
    ): Map<String, List<NodeRow>> {
        if (conversationIds.isEmpty()) return emptyMap()
        val withTails = HashSet<String>()
        for (chunk in conversationIds.distinct().chunked(500)) {
            withTails.addAll(conversationIdsWithReplyTails(chunk))
        }
        return buildMap(conversationIds.size) {
            for (id in conversationIds) {
                val rows = if (id in withTails) {
                    latestActiveNodeRows(id, limitPerConversation)
                } else {
                    latestOriginalNodeRows(id, limitPerConversation)
                }
                put(id, rows)
            }
        }
    }

    @Insert
    suspend fun insertNodes(nodes: List<MessageNodeEntity>)

    @Query(
        "UPDATE message_node SET node_index=:nodeIndex, messages=:messages, select_index=:selectIndex " +
            "WHERE id=:id AND $ACTIVE_WRITE"
    )
    suspend fun updateActiveNode(conversationId: String, id: String, nodeIndex: Int, messages: String, selectIndex: Int): Int

    @Transaction
    suspend fun insertAll(nodes: List<MessageNodeEntity>) {
        // A parked node or an ID belonging to another chat must conflict, never replace the original.
        val added = mutableListOf<MessageNodeEntity>()
        for (node in nodes) {
            val updated = updateActiveNode(node.conversationId, node.id, node.nodeIndex, node.messages, node.selectIndex)
            if (updated == 0) added.add(node)
        }
        if (added.isNotEmpty()) insertNodes(added)
    }

    @Query("UPDATE message_node SET messages=:messages WHERE conversation_id=:conversationId AND id=:id")
    suspend fun updateOriginalMessages(conversationId: String, id: String, messages: String): Int

    /**
     * dirty（跳页加载）会话的增量节点写回：只插/改调用方给出的节点，
     * 绝不删除调用方未给出的行——不完整内存态不能把未读到的节点抹掉。
     */
    suspend fun upsertChangedNodes(nodes: List<MessageNodeEntity>) = insertAll(nodes)

    @Query("DELETE FROM message_node WHERE $ACTIVE_WRITE")
    suspend fun deleteByConversation(conversationId: String)

    @Query("DELETE FROM message_node WHERE $ACTIVE_WRITE AND id IN (:nodeIds)")
    suspend fun deleteByIds(conversationId: String, nodeIds: List<String>)

    @Query(
        "DELETE FROM message_node WHERE conversation_id=:conversationId AND id IN (" +
            "SELECT node_id FROM reply_tail_node WHERE conversation_id=:conversationId AND tail_id=:tailId)"
    )
    suspend fun deleteTailNodes(conversationId: String, tailId: String): Int

    @Query("UPDATE message_node SET select_index = :selectIndex WHERE id = :nodeId AND $ACTIVE_WRITE")
    suspend fun updateSelectIndex(conversationId: String, nodeId: String, selectIndex: Int)

    @Query("UPDATE message_node SET node_index = :nodeIndex, select_index = :selectIndex WHERE id = :id AND $ACTIVE_WRITE")
    suspend fun updatePositionAndSelection(
        conversationId: String,
        id: String,
        nodeIndex: Int,
        selectIndex: Int,
    )

    @Query(
        "SELECT $NODE_COLUMNS FROM message_node mn " +
            "WHERE conversation_id IN (:conversationIds) AND instr(messages, :needle) > 0"
    )
    suspend fun referencingRows(conversationIds: List<String>, needle: String): List<NodeRow>

    @Transaction
    suspend fun getSubagentReferencingMessages(conversationIds: List<String>): List<String> =
        referencingRows(conversationIds, "/subagent_runs/").map { readMessages(it) }

    @Transaction
    suspend fun getCodemodeReferencingMessages(conversationIds: List<String>): List<String> =
        referencingRows(conversationIds, "/codemode_runs/").map { readMessages(it) }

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
        "SELECT $NODE_COLUMNS FROM message_node mn " +
            "JOIN conversationentity c ON c.id = mn.conversation_id " +
            "WHERE c.deleted_at IS NULL AND mn.rowid > :afterRowId " +
            "AND (instr(mn.messages, 'upload/') > 0 " +
            "OR instr(mn.messages, 'upload\\') > 0) " +
            "ORDER BY mn.rowid ASC LIMIT :limit"
    )
    suspend fun activeUploadRows(afterRowId: Long, limit: Int): List<NodeRow>

    @Transaction
    suspend fun getActiveUploadMessageRowsAfter(
        afterRowId: Long,
        limit: Int,
    ): List<ActiveMessageNodeRow> = activeUploadRows(afterRowId, limit).map {
        ActiveMessageNodeRow(it.rowId, readMessages(it))
    }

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

private suspend fun MessageNodeDAO.readNode(row: MessageNodeDAO.NodeRow) =
    MessageNodeEntity(row.id, row.conversationId, row.nodeIndex, readMessages(row), row.selectIndex)

// Keep the page and all byte slices in one snapshot. A UTF-8 sequence can cross a slice boundary.
private suspend fun MessageNodeDAO.readMessages(row: MessageNodeDAO.NodeRow): String =
    row.messages ?: readStoredText(row.messageBytes, "message node ${row.id}") { offset, size ->
        messageChunk(row.rowId, row.id, row.conversationId, offset, size)
    }

private suspend fun MessageNodeDAO.readKeyedNode(row: MessageNodeDAO.KeyedNodeRow): MessageNodeDAO.KeyedMessageNode =
    MessageNodeDAO.KeyedMessageNode(
        key = MessageNodeDAO.NodeCursorKey(nodeIndex = row.sortNodeIndex, rowId = row.rowId),
        entity = MessageNodeEntity(row.id, row.conversationId, row.nodeIndex, readKeyedMessages(row), row.selectIndex),
    )

private suspend fun MessageNodeDAO.readKeyedMessages(row: MessageNodeDAO.KeyedNodeRow): String =
    row.messages ?: readStoredText(row.messageBytes, "message node ${row.id}") { offset, size ->
        messageChunk(row.rowId, row.id, row.conversationId, offset, size)
    }

internal suspend fun readStoredText(length: Int, label: String, read: suspend (Int, Int) -> ByteArray): String {
    val bytes = ByteArray(length)
    val chunkSize = 256 * 1024
    for (offset in bytes.indices step chunkSize) {
        currentCoroutineContext().ensureActive()
        val size = minOf(chunkSize, bytes.size - offset)
        val chunk = read(offset, size)
        check(chunk.size == size) { "Incomplete $label" }
        chunk.copyInto(bytes, offset)
    }
    return try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (e: CharacterCodingException) {
        throw IllegalStateException("Invalid UTF-8 in $label", e)
    }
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

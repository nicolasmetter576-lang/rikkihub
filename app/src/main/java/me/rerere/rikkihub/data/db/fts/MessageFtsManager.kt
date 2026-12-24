package me.rerere.rikkihub.data.db.fts

import android.util.Log
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.displayTextOf
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.entity.decodeStoredMessages
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.utils.JsonInstant
import java.security.MessageDigest
import java.time.Instant

data class MessageSearchResult(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Instant,
    val snippet: String,
)

enum class MessageSearchSort(val orderBy: String) {
    RELEVANCE("message_fts.rank, conversation.update_at DESC"),
    NEWEST_FIRST("conversation.update_at DESC, message_fts.rank"),
    OLDEST_FIRST("conversation.update_at ASC, message_fts.rank"),
}

private const val TAG = "MessageFtsManager"

/**
 * 建立消息索引用到的表，每次打开数据库时调用。
 *
 * message_fts 是 FTS5 虚表，除 rowid 外的列都无法用索引定位，按 conversation_id 删除会扫描全部消息；
 * 所以另用普通表 message_fts_rowid 记录每行索引属于哪个会话，按会话增删都先经它查出 rowid。
 * title、update_at 两列已不再写入，搜索时从 conversationentity 读取，保留只是为了已有索引不用重建。
 */
internal fun createMessageFtsTables(db: SupportSQLiteDatabase) {
    db.execSQL(
        """
        CREATE VIRTUAL TABLE IF NOT EXISTS message_fts USING fts5(
            text,
            node_id UNINDEXED,
            message_id UNINDEXED,
            conversation_id UNINDEXED,
            title UNINDEXED,
            update_at UNINDEXED,
            tokenize = 'simple'
        )
        """.trimIndent()
    )
    val hasRowidTable = db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'message_fts_rowid'")
        .use { it.moveToFirst() }
    if (hasRowidTable) return
    db.beginTransaction()
    try {
        db.execSQL("CREATE TABLE message_fts_rowid(fts_rowid INTEGER PRIMARY KEY, conversation_id TEXT NOT NULL)")
        db.execSQL("CREATE INDEX index_message_fts_rowid_conversation_id ON message_fts_rowid(conversation_id)")
        // 旧版本建好的索引只需补上对应关系，读一遍 message_fts 的内容表，不用重新分词
        db.execSQL(
            "INSERT INTO message_fts_rowid(fts_rowid, conversation_id) SELECT rowid, conversation_id FROM message_fts"
        )
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}

internal class PersistedFtsEntry(
    val rowid: Long,
    val textSha256: ByteArray,
)

internal fun sha256FtsText(text: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

class MessageFtsManager(private val database: AppDatabase) {

    private val db get() = database.openHelper.writableDatabase

    suspend fun indexConversation(conversation: Conversation) = database.withTransaction {
        indexConversationSync(conversation)
        Unit
    }

    /**
     * 全量对账更新会话索引：只重写新增或内容变了的消息，删掉已不存在的消息，并返回当前 FTS 摘要基线。
     *
     * 在已持有的 Room withTransaction 内调用：必须跑在事务线程上，
     * 才能并入外层事务，避免每行自动提交。
     */
    internal suspend fun indexConversationSync(conversation: Conversation): Map<String, Map<String, PersistedFtsEntry>> {
        val conversationId = conversation.id.toString()
        val stale = mutableListOf<Long>()
        val indexed = loadFtsBaselineFromDb(conversationId, null, stale)
        val unseen = indexed.keys.toMutableSet()
        val pending = mutableListOf<PendingFtsInsert>()

        fun index(nodeId: String, messages: List<UIMessage>) {
            unseen.remove(nodeId)
            indexNode(nodeId, messages, indexed, pending, stale)
            if (pending.size >= 64) {
                executeBatchInserts(conversationId, pending, indexed, stale)
                pending.clear()
            }
        }

        for (node in conversation.messageNodes) index(node.id.toString(), node.messages)
        // Recovery and rebuild may supply only the visible list, without transient anchor IDs.
        val parked = db.query(
            "SELECT tail_id, parked_count FROM reply_tail " +
                "WHERE conversation_id=? AND undo_token IS NULL AND parked_count > 0",
            arrayOf(conversationId),
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getInt(1)) }
        }
        for ((tailId, count) in parked) {
            var offset = 0
            while (offset < count) {
                val page = database.messageNodeDao().getTailNodesPaged(conversationId, tailId, 16, offset)
                check(page.isNotEmpty() && offset + page.size <= count) { "Incomplete reply tail" }
                for (row in page) index(row.id, decodeStoredMessages(row.messages))
                offset += page.size
            }
        }
        for (nodeId in unseen) indexed.remove(nodeId)?.values?.forEach { stale.add(it.rowid) }
        if (pending.isNotEmpty()) executeBatchInserts(conversationId, pending, indexed, stale)
        deleteStaleRowIds(stale)
        return indexed
    }

    /**
     * 全新会话首次插入索引：无需 SELECT 对账，直接批量写入非空文本并返回 FTS 摘要基线。
     */
    internal fun insertNewConversationSync(conversation: Conversation): Map<String, Map<String, PersistedFtsEntry>> {
        val conversationId = conversation.id.toString()
        val nextFtsByNode = HashMap<String, Map<String, PersistedFtsEntry>>(conversation.messageNodes.size * 2)
        val pendingInserts = mutableListOf<PendingFtsInsert>()
        val stale = mutableListOf<Long>()

        conversation.messageNodes.forEach { node ->
            val nodeId = node.id.toString()
            val nodeEntries = HashMap<String, PersistedFtsEntry>(node.messages.size * 2)
            node.messages.forEach { message ->
                val text = message.extractFtsText()
                if (text.isNotBlank()) {
                    pendingInserts.add(
                        PendingFtsInsert(
                            nodeId = nodeId,
                            messageId = message.id.toString(),
                            text = text,
                            textSha256 = sha256FtsText(text),
                            targetNodeMap = nodeEntries,
                        )
                    )
                }
            }
        }

        if (pendingInserts.isNotEmpty()) {
            executeBatchInserts(conversationId, pendingInserts, nextFtsByNode, stale)
        }
        deleteStaleRowIds(stale)
        return nextFtsByNode
    }

    /**
     * 定向增量更新会话索引：仅处理内容变化的节点与被删除的节点。
     * - 当无节点增删或内容变化时，O(1) 原样返回，零 SQL 执行；
     * - 若 [currentFtsByNode] 为 null（冷启动仅加载节点、尚未建 FTS 基线），先单次查询构建摘要映射，随后仅对变化集增量写回；
     * - 若 [currentFtsByNode] 非空，零 SELECT 查询，仅按 SHA-256 比对变化节点并按 rowid 精准增删。
     */
    internal fun indexConversationDeltaSync(
        conversationId: String,
        changedNodes: List<MessageNode>,
        removedNodeIds: Collection<String>,
        currentFtsByNode: Map<String, Map<String, PersistedFtsEntry>>?,
        validNodeIds: Set<String>? = null,
    ): Map<String, Map<String, PersistedFtsEntry>>? {
        if (changedNodes.isEmpty() && removedNodeIds.isEmpty()) {
            return currentFtsByNode
        }

        val stale = mutableListOf<Long>()
        val workingByNode: HashMap<String, Map<String, PersistedFtsEntry>> = if (currentFtsByNode != null) {
            HashMap(currentFtsByNode)
        } else {
            loadFtsBaselineFromDb(conversationId, validNodeIds, stale)
        }

        for (removedNodeId in removedNodeIds) {
            workingByNode.remove(removedNodeId)?.values?.forEach { stale.add(it.rowid) }
        }

        val pendingInserts = mutableListOf<PendingFtsInsert>()
        for (node in changedNodes) {
            indexNode(node.id.toString(), node.messages, workingByNode, pendingInserts, stale)
        }

        if (pendingInserts.isNotEmpty()) {
            executeBatchInserts(conversationId, pendingInserts, workingByNode, stale)
        }
        deleteStaleRowIds(stale)
        return workingByNode
    }

    private fun indexNode(
        nodeId: String,
        messages: List<UIMessage>,
        workingByNode: MutableMap<String, Map<String, PersistedFtsEntry>>,
        pendingInserts: MutableList<PendingFtsInsert>,
        stale: MutableList<Long>,
    ) {
        val prevNodeEntries = workingByNode[nodeId]?.let { HashMap(it) } ?: HashMap()
        val nextNodeEntries = HashMap<String, PersistedFtsEntry>(messages.size * 2)

        for (message in messages) {
            val messageId = message.id.toString()
            val prevEntry = prevNodeEntries.remove(messageId)
            val text = message.extractFtsText()
            if (text.isBlank()) {
                prevEntry?.let { stale.add(it.rowid) }
                continue
            }
            val hash = sha256FtsText(text)
            if (prevEntry != null && prevEntry.textSha256.contentEquals(hash)) {
                nextNodeEntries.put(messageId, prevEntry)?.let { stale.add(it.rowid) }
            } else {
                prevEntry?.let { stale.add(it.rowid) }
                pendingInserts.add(PendingFtsInsert(nodeId, messageId, text, hash, nextNodeEntries))
            }
        }

        prevNodeEntries.values.forEach { stale.add(it.rowid) }
        if (nextNodeEntries.isEmpty()) {
            workingByNode.remove(nodeId)
        } else {
            workingByNode[nodeId] = nextNodeEntries
        }
    }

    private fun loadFtsBaselineFromDb(
        conversationId: String,
        validNodeIds: Set<String>?,
        stale: MutableList<Long>,
    ): HashMap<String, Map<String, PersistedFtsEntry>> {
        val mutableByNode = HashMap<String, HashMap<String, PersistedFtsEntry>>()
        // validNodeIds describes the active list. Only a full pass reconciles parked rows.
        val scope = if (validNodeIds == null) "" else
            "AND NOT EXISTS (SELECT 1 FROM reply_tail_node t WHERE t.conversation_id=r.conversation_id AND t.node_id=f.node_id)"
        db.query(
            """
            SELECT f.rowid, f.node_id, f.message_id, f.text
            FROM message_fts_rowid AS r JOIN message_fts AS f ON f.rowid = r.fts_rowid
            WHERE r.conversation_id = ? $scope
            """.trimIndent(),
            arrayOf(conversationId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val rowid = cursor.getLong(0)
                val nodeId = cursor.getString(1)
                val messageId = cursor.getString(2)
                val text = cursor.getString(3)
                if (validNodeIds != null && nodeId !in validNodeIds) {
                    stale.add(rowid)
                    continue
                }
                if (text.isBlank()) {
                    stale.add(rowid)
                    continue
                }
                val nodeMap = mutableByNode.getOrPut(nodeId) { HashMap() }
                if (nodeMap.putIfAbsent(messageId, PersistedFtsEntry(rowid, sha256FtsText(text))) != null) {
                    stale.add(rowid)
                }
            }
        }
        val result = HashMap<String, Map<String, PersistedFtsEntry>>(mutableByNode.size * 2)
        result.putAll(mutableByNode)
        return result
    }

    private class PendingFtsInsert(
        val nodeId: String,
        val messageId: String,
        val text: String,
        val textSha256: ByteArray,
        val targetNodeMap: HashMap<String, PersistedFtsEntry>,
    )

    private fun executeBatchInserts(
        conversationId: String,
        pendingInserts: List<PendingFtsInsert>,
        targetByNode: MutableMap<String, Map<String, PersistedFtsEntry>>,
        stale: MutableList<Long>,
    ) {
        db.compileStatement(
            "INSERT INTO message_fts(text, node_id, message_id, conversation_id) VALUES (?, ?, ?, ?)"
        ).use { insertFts ->
            db.compileStatement(
                "INSERT OR REPLACE INTO message_fts_rowid(fts_rowid, conversation_id) VALUES (?, ?)"
            ).use { insertRowId ->
                for (item in pendingInserts) {
                    insertFts.bindString(1, item.text)
                    insertFts.bindString(2, item.nodeId)
                    insertFts.bindString(3, item.messageId)
                    insertFts.bindString(4, conversationId)
                    val rowId = insertFts.executeInsert()
                    insertRowId.bindLong(1, rowId)
                    insertRowId.bindString(2, conversationId)
                    insertRowId.executeInsert()
                    item.targetNodeMap.put(item.messageId, PersistedFtsEntry(rowId, item.textSha256))
                        ?.let { stale.add(it.rowid) }
                    targetByNode[item.nodeId] = item.targetNodeMap
                }
            }
        }
    }

    private fun deleteStaleRowIds(stale: List<Long>) {
        if (stale.isEmpty()) return
        db.compileStatement("DELETE FROM message_fts WHERE rowid = ?").use { deleteFts ->
            db.compileStatement("DELETE FROM message_fts_rowid WHERE fts_rowid = ?").use { deleteRowId ->
                for (rowid in stale) {
                    deleteFts.bindLong(1, rowid)
                    deleteFts.executeUpdateDelete()
                    deleteRowId.bindLong(1, rowid)
                    deleteRowId.executeUpdateDelete()
                }
            }
        }
    }

    suspend fun deleteConversation(conversationId: String) = database.withTransaction {
        deleteConversationSync(conversationId)
    }

    internal fun deleteConversationSync(conversationId: String) {
        db.execSQL(
            "DELETE FROM message_fts WHERE rowid IN (SELECT fts_rowid FROM message_fts_rowid WHERE conversation_id = ?)",
            arrayOf(conversationId)
        )
        db.execSQL("DELETE FROM message_fts_rowid WHERE conversation_id = ?", arrayOf(conversationId))
    }

    suspend fun deleteAll() = database.withTransaction {
        db.execSQL("DELETE FROM message_fts")
        db.execSQL("DELETE FROM message_fts_rowid")
    }

    suspend fun search(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        // 只搜这些助手的对话，null 表示不限
        assistantIds: Collection<String>? = null,
        offset: Int = 0,
    ): List<MessageSearchResult> = withContext(Dispatchers.IO) {
        val results = mutableListOf<MessageSearchResult>()
        // simple 扩展的 jieba_query 遇到首尾空白会生成以 AND 开头的查询，fts5 直接报语法错误（App 搜索页输入「 ty」即崩溃）
        val query = keyword.trim()
        if (query.isEmpty() || assistantIds != null && assistantIds.isEmpty()) return@withContext results
        SimpleDictManager.ensureExtractedForDatabase(database)
        val assistantFilter = if (assistantIds != null) {
            "AND conversation.assistant_id IN (${assistantIds.joinToString { "?" }})"
        } else {
            ""
        }
        // 标题和更新时间以会话表为准，改标题、发消息都不用改写索引
        val cursor = db.query(
            """
            SELECT message_fts.node_id, message_fts.message_id, message_fts.conversation_id,
                   conversation.title, conversation.update_at,
                   simple_snippet(message_fts, 0, '[', ']', '...', 30) AS snippet
            FROM message_fts
            JOIN conversationentity AS conversation ON conversation.id = message_fts.conversation_id
            JOIN message_node mn ON mn.id=message_fts.node_id AND mn.conversation_id=conversation.id
            LEFT JOIN reply_tail_node t ON t.conversation_id=mn.conversation_id AND t.node_id=mn.id
            LEFT JOIN reply_tail p ON p.conversation_id=t.conversation_id AND p.tail_id=t.tail_id
            WHERE message_fts.text MATCH jieba_query(?)
            AND conversation.deleted_at IS NULL AND p.undo_token IS NULL
            AND NOT EXISTS (SELECT 1 FROM operation_receipts r
                WHERE r.operation_id='agy-search:' || conversation.id AND r.phase='PENDING')
            $assistantFilter
            ORDER BY ${sort.orderBy}, message_fts.rowid
            LIMIT 50 OFFSET ?
            """.trimIndent(),
            arrayOf(query, *assistantIds.orEmpty().toTypedArray(), offset.toString())
        )
        Log.i(TAG, "search: $query")
        cursor.use {
            while (it.moveToNext()) {
                results.add(
                    MessageSearchResult(
                        nodeId = it.getString(0),
                        messageId = it.getString(1),
                        conversationId = it.getString(2),
                        title = it.getString(3),
                        updateAt = Instant.ofEpochMilli(it.getLong(4)),
                        snippet = it.getString(5),
                    )
                )
            }
        }
        results
    }
}

private const val MAX_FTS_TEXT_CHARS = 10_000
private const val MAX_ACP_OUTPUT_CHARS = 500
private val ACP_STATUS_PLACEHOLDERS = setOf(
    "[completed]",
    "[failed]",
    "[pending]",
    "[in_progress]",
    "[cancelled]",
    "[denied]",
    "[not run]",
)
private val RAW_INPUT_PATH_KEYS = setOf(
    "path",
    "file_path",
    "filepath",
    "target_file",
    "targetfile",
    "absolute_path",
    "absolutepath",
    "cwd",
    "dir",
    "directory",
    "file",
    "uri",
)

internal fun UIMessage.extractFtsText(): String {
    // 每轮标题放最前面：标签从正文里去掉，标题本身要能搜到
    val textContent = (listOfNotNull(title) + parts.filterIsInstance<UIMessagePart.Text>().map { displayTextOf(it) })
        .joinToString("\n")
    if (textContent.length >= MAX_FTS_TEXT_CHARS) {
        return textContent.take(MAX_FTS_TEXT_CHARS)
    }

    val sb = StringBuilder(textContent)
    for (part in parts) {
        if (part !is UIMessagePart.Tool) continue
        if (!part.toolName.startsWith(AcpParts.TOOL_PREFIX) && !AcpParts.isAcpTool(part)) continue
        val separatorLen = if (sb.isNotEmpty()) 1 else 0
        val remaining = MAX_FTS_TEXT_CHARS - sb.length - separatorLen
        if (remaining <= 0) break
        val snippet = extractAcpFtsSnippet(part, remaining)
        if (snippet.isBlank()) continue
        if (sb.isNotEmpty()) sb.append('\n')
        sb.append(snippet.take(remaining))
    }
    return sb.toString().take(MAX_FTS_TEXT_CHARS)
}

private fun extractAcpFtsSnippet(part: UIMessagePart.Tool, maxChars: Int): String {
    val acp = part.metadata?.get(AcpParts.META_KEY) as? JsonObject
    val title = acp?.stringField("title")
        ?.replace('\n', ' ')
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: part.toolName.removePrefix(AcpParts.TOOL_PREFIX).replace('_', ' ').trim()

    val paths = buildList {
        (acp?.get("locations") as? JsonArray)?.forEach { item ->
            (item as? JsonObject)?.stringField("path")?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
        (acp?.get("content") as? JsonArray)?.forEach { item ->
            val obj = item as? JsonObject ?: return@forEach
            if (obj.stringField("type") == "diff") {
                obj.stringField("path")?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
        if (part.input.isNotBlank() && part.input != "{}") {
            val inputObj = runCatching { JsonInstant.parseToJsonElement(part.input) }.getOrNull() as? JsonObject
            inputObj?.forEach { (key, value) ->
                if (key.lowercase() in RAW_INPUT_PATH_KEYS) {
                    (value as? JsonPrimitive)
                        ?.takeIf { it.isString }
                        ?.contentOrNull
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let(::add)
                }
            }
        }
    }.distinct()

    val outputBudget = minOf(MAX_ACP_OUTPUT_CHARS, maxChars)
    val output = part.output.filterIsInstance<UIMessagePart.Text>()
        .mapNotNull { out ->
            val trimmed = out.text.trim()
            if (trimmed.isEmpty() || trimmed in ACP_STATUS_PLACEHOLDERS) return@mapNotNull null
            if (isLargeDiff(trimmed) || isRawJsonBlob(trimmed)) return@mapNotNull null
            trimmed
        }
        .joinToString("\n")
        .take(outputBudget)

    return listOfNotNull(
        title.takeIf { it.isNotBlank() },
        paths.joinToString(" ").takeIf { it.isNotBlank() },
        output.takeIf { it.isNotBlank() },
    ).joinToString("\n").take(maxChars)
}

private fun JsonObject.stringField(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun isLargeDiff(text: String): Boolean =
    text.startsWith("diff --git ") ||
        (text.contains("\n@@ ") && (text.contains("--- ") || text.contains("+++ "))) ||
        (text.startsWith("--- ") && text.contains("\n+++ "))

private fun isRawJsonBlob(text: String): Boolean =
    ((text.startsWith('{') && text.endsWith('}')) || (text.startsWith('[') && text.endsWith(']'))) &&
        runCatching { JsonInstant.parseToJsonElement(text) }.isSuccess

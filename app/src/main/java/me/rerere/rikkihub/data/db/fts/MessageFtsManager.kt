package me.rerere.rikkihub.data.db.fts

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteStatement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.ai.ui.decodeStoredMessages
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.utils.JsonInstant
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

data class IndexRebuildState(
    val running: Boolean = false,
    val current: Int = 0,
    val total: Int = 0,
    val skipped: Int = 0,
    val incomplete: Boolean = false,
)

data class MessageSearchResult(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Instant,
    val snippet: String,
    val matchText: String = "",
    val matchOffset: Int = 0,
)

enum class MessageSearchSort {
    RELEVANCE,
    NEWEST_FIRST,
    OLDEST_FIRST;

    internal fun orderBySql(qualifier: String = ""): String {
        val prefix = if (qualifier.isEmpty()) "" else "$qualifier."
        return when (this) {
            RELEVANCE -> "${prefix}match_rank, ${prefix}update_at DESC, ${prefix}fts_rowid"
            NEWEST_FIRST -> "${prefix}update_at DESC, ${prefix}match_rank, ${prefix}fts_rowid"
            OLDEST_FIRST -> "${prefix}update_at ASC, ${prefix}match_rank, ${prefix}fts_rowid"
        }
    }
}

internal const val DEFAULT_SEARCH_LIMIT = 50
internal const val FTS_REBUILD_RECEIPT_ID = "fts-index-rebuild:state"
internal const val FTS_REBUILD_RECEIPT_DOMAIN = "FTS_INDEX_REBUILD"
internal const val FTS_REBUILD_OBJECT_KEY = "message_fts"
internal const val FTS_REBUILD_PHASE_INCOMPLETE = "INCOMPLETE"

internal const val LEGACY_MAX_FTS_TEXT_CHARS = 10_000
private const val MAX_FTS_TEXT_CHARS = 256_000
private const val FTS_CHUNK_CHARS = 10_000
private const val FTS_CHUNK_OVERLAP_CHARS = 256
private const val FTS_SQL_IN_CHUNK = 500
private const val CHUNK_OFFSET_PREFIX = "fts_chunk:v1:"
private const val MAX_CHUNK_TAG_LENGTH = CHUNK_OFFSET_PREFIX.length + 9
internal const val SNIPPET_OPEN_MARK = "\uFDD0\uFDD1"
internal const val SNIPPET_CLOSE_MARK = "\uFDD0\uFDD2"
internal const val SNIPPET_ELLIPSIS_MARK = "\uFDD0\uFDD3"
private const val INSERT_FTS_SQL =
    "INSERT INTO message_fts(text, node_id, message_id, conversation_id, update_at) VALUES (?, ?, ?, ?, ?)"
private const val INSERT_ROWID_SQL =
    "INSERT OR REPLACE INTO message_fts_rowid(fts_rowid, conversation_id) VALUES (?, ?)"
private val WHITESPACE_REGEX = Regex("""\s+""")

internal class FtsRebuildRuntime {
    val lock = Any()
    val state = MutableStateFlow(IndexRebuildState())
    var activeRun: CompletableDeferred<Unit>? = null
    var stateEpoch: Long = 0L
    private val baselineEpoch = AtomicLong(0L)

    fun baselineEpoch(): Long = baselineEpoch.get()

    fun bumpBaselineEpoch(): Long = baselineEpoch.incrementAndGet()

    fun isRunning(): Boolean = synchronized(lock) { activeRun != null }
}

/**
 * 建立消息索引用到的表，每次打开数据库时调用。
 *
 * message_fts 是 FTS5 虚表，除 rowid 外的列都无法用索引定位，按 conversation_id 删除会扫描全部消息；
 * 所以另用普通表 message_fts_rowid 记录每行索引属于哪个会话，按会话增删都先经它查出 rowid。
 * title、update_at 两列不再存会话元信息，搜索时从 conversationentity 读取；
 * update_at 现以显式前缀 `fts_chunk:v1:<offset>` 记录长文分段起点，旧行无该前缀一律视为 0。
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
            "INSERT INTO message_fts_rowid(fts_rowid, conversation_id) " +
                "SELECT rowid, conversation_id FROM message_fts WHERE conversation_id IS NOT NULL"
        )
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}

internal class PersistedFtsChunk(
    val rowid: Long,
    val startOffset: Int,
    val textSha256: ByteArray,
    val hasChunkTag: Boolean = true,
)

internal class PersistedFtsEntry(
    val chunks: Map<Int, PersistedFtsChunk>,
)

internal data class FtsChunk(
    val startOffset: Int,
    val text: String,
)

internal fun sha256FtsText(text: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

internal fun formatChunkStartOffset(startOffset: Int): String = "$CHUNK_OFFSET_PREFIX$startOffset"

internal fun parseChunkStartOffset(raw: String?): Int {
    if (raw == null || !raw.startsWith(CHUNK_OFFSET_PREFIX)) return 0
    return raw.substring(CHUNK_OFFSET_PREFIX.length).toIntOrNull()?.coerceAtLeast(0) ?: 0
}

private fun hasExplicitChunkTag(raw: String?): Boolean =
    raw != null && raw.startsWith(CHUNK_OFFSET_PREFIX) &&
        raw.substring(CHUNK_OFFSET_PREFIX.length).toIntOrNull()?.let { it >= 0 } == true

class MessageFtsManager(private val database: AppDatabase) {

    private val db get() = database.openHelper.writableDatabase

    @Volatile
    private var pendingBackfillBarrier: (suspend () -> Unit)? = null

    internal fun registerPendingBackfillBarrier(barrier: suspend () -> Unit) {
        pendingBackfillBarrier = barrier
    }

    internal suspend fun awaitPendingBackfills() {
        pendingBackfillBarrier?.invoke()
    }

    suspend fun indexConversation(conversation: Conversation) = database.withTransaction {
        indexConversationSync(conversation)
        Unit
    }

    /**
     * 全量对账更新会话索引：按段只重写新增或内容变了的分段，删掉已不存在的分段，并返回当前 FTS 摘要基线。
     *
     * 在已持有的 Room withTransaction 内调用：必须跑在事务线程上，
     * 才能并入外层事务，避免每行自动提交。
     */
    internal suspend fun indexConversationSync(conversation: Conversation): Map<String, Map<String, PersistedFtsEntry>> {
        val conversationId = conversation.id.toString()
        val stale = mutableListOf<Long>()
        val danglingMappings = mutableListOf<Long>()
        val mismatchedMappings = mutableListOf<Pair<Long, String>>()
        val indexed = loadFtsBaselineFromDb(
            conversationId = conversationId,
            validNodeIds = null,
            stale = stale,
            danglingMappings = danglingMappings,
            mismatchedMappings = mismatchedMappings,
        )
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
        forEachParkedTailNode(conversationId, ::index)
        for (nodeId in unseen) {
            indexed.remove(nodeId)?.values?.forEach { entry ->
                entry.chunks.values.forEach { stale.add(it.rowid) }
            }
        }
        if (pending.isNotEmpty()) executeBatchInserts(conversationId, pending, indexed, stale)
        applyMappingFixes(conversationId, danglingMappings, mismatchedMappings)
        deleteStaleRowIds(conversationId, stale)
        return indexed
    }

    /**
     * 单会话原子重建：在当前事务内读齐全部活跃节点及非撤销保留尾段后再整体换新（强制重新分词）。
     * 若读取或解码任一保留尾段失败，直接抛出异常并回滚本事务，不删旧索引。
     */
    internal suspend fun rebuildConversationSync(conversation: Conversation) {
        val conversationId = conversation.id.toString()
        val nodesById = LinkedHashMap<String, List<UIMessage>>(conversation.messageNodes.size * 2)
        for (node in conversation.messageNodes) {
            nodesById[node.id.toString()] = node.messages
        }
        forEachParkedTailNode(conversationId) { nodeId, messages ->
            nodesById[nodeId] = messages
        }

        val oldRowIds = mutableListOf<Long>()
        val danglingMappings = mutableListOf<Long>()
        val mismatchedMappings = mutableListOf<Pair<Long, String>>()
        db.query(
            """
            SELECT r.fts_rowid, f.rowid, f.conversation_id
            FROM message_fts_rowid AS r
            LEFT JOIN message_fts AS f ON f.rowid = r.fts_rowid
            WHERE r.conversation_id = ?
            """.trimIndent(),
            arrayOf(conversationId),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val mapRowId = cursor.getLong(0)
                if (cursor.isNull(1)) {
                    danglingMappings.add(mapRowId)
                    continue
                }
                val actualConversationId = if (cursor.isNull(2)) null else cursor.getString(2)
                when {
                    actualConversationId == conversationId -> oldRowIds.add(cursor.getLong(1))
                    actualConversationId != null -> mismatchedMappings.add(mapRowId to actualConversationId)
                    else -> danglingMappings.add(mapRowId)
                }
            }
        }

        applyMappingFixes(conversationId, danglingMappings, mismatchedMappings)
        deleteStaleRowIds(conversationId, oldRowIds)
        insertNodesDirect(conversationId, nodesById.entries.map { it.key to it.value }, buildBaseline = false)
    }

    private suspend fun forEachParkedTailNode(
        conversationId: String,
        onNode: (nodeId: String, messages: List<UIMessage>) -> Unit,
    ) {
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
                for (row in page) onNode(row.id, decodeStoredMessages(row.messages))
                offset += page.size
            }
        }
    }

    /**
     * 按真实 `message_fts` 内容一次性修复悬空、缺失与错配的 `message_fts_rowid` 映射。
     */
    internal fun repairRowIdMappingsSync() {
        db.execSQL(
            """
            DELETE FROM message_fts_rowid
            WHERE NOT EXISTS (SELECT 1 FROM message_fts f WHERE f.rowid = message_fts_rowid.fts_rowid)
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT OR REPLACE INTO message_fts_rowid(fts_rowid, conversation_id)
            SELECT f.rowid, f.conversation_id
            FROM message_fts f
            LEFT JOIN message_fts_rowid r ON r.fts_rowid = f.rowid
            WHERE f.conversation_id IS NOT NULL
              AND (r.fts_rowid IS NULL OR r.conversation_id != f.conversation_id)
            """.trimIndent()
        )
    }

    /**
     * 按实时 `conversationentity` 与 `message_node` 清理已删、无主索引行及无效映射。
     * 保留执行期间新建/改写以及失败跳过的活跃会话旧索引。
     */
    internal fun cleanupOrphanRowsSync() {
        db.execSQL(
            """
            DELETE FROM message_fts
            WHERE rowid IN (
                SELECT f.rowid FROM message_fts f
                WHERE f.conversation_id IS NULL
                   OR f.node_id IS NULL
                   OR f.message_id IS NULL
                   OR f.text IS NULL
                   OR NOT EXISTS (
                       SELECT 1 FROM conversationentity c
                       WHERE c.id = f.conversation_id AND c.deleted_at IS NULL
                   )
                   OR NOT EXISTS (
                       SELECT 1 FROM message_node mn
                       WHERE mn.id = f.node_id AND mn.conversation_id = f.conversation_id
                   )
            )
            """.trimIndent()
        )
        repairRowIdMappingsSync()
    }

    internal fun hasAnyRowsForConversationSync(conversationId: String): Boolean =
        db.query(
            "SELECT 1 FROM message_fts_rowid WHERE conversation_id = ? LIMIT 1",
            arrayOf(conversationId),
        ).use { it.moveToFirst() }

    /**
     * 找出在当前会话已有索引中，仍停留在旧版 10,000 UTF-16 截断边界（无新版分段标记）的长消息所在节点 ID。
     * 仅走 `message_fts_rowid` 过滤候选节点并按 SQL 变量限额分批，已带新版标记的行跳过正文读取。
     */
    internal fun findLegacyBoundaryNodeIds(
        conversationId: String,
        candidateLongMessages: Map<String, Set<String>>,
    ): Set<String> {
        if (candidateLongMessages.isEmpty()) return emptySet()
        val hasTaggedRow = HashSet<Pair<String, String>>()
        val hasBoundaryUntaggedRow = HashSet<Pair<String, String>>()
        for (nodeBatch in candidateLongMessages.keys.chunked(FTS_SQL_IN_CHUNK)) {
            val placeholders = nodeBatch.joinToString(",") { "?" }
            val bindArgs = Array<Any>(nodeBatch.size + 2) { index ->
                when (index) {
                    0, 1 -> conversationId
                    else -> nodeBatch[index - 2]
                }
            }
            db.query(
                """
                SELECT f.node_id, f.message_id, f.update_at,
                       CASE WHEN f.update_at GLOB '${CHUNK_OFFSET_PREFIX}[0-9]*'
                             AND f.update_at NOT GLOB '${CHUNK_OFFSET_PREFIX}*[^0-9]*'
                             AND length(f.update_at) <= $MAX_CHUNK_TAG_LENGTH
                            THEN NULL ELSE f.text END
                FROM message_fts_rowid AS r
                JOIN message_fts AS f ON f.rowid = r.fts_rowid
                WHERE r.conversation_id = ? AND f.conversation_id = ?
                  AND f.node_id IN ($placeholders)
                  AND f.message_id IS NOT NULL
                  AND f.text IS NOT NULL
                """.trimIndent(),
                bindArgs,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.isNull(0) || cursor.isNull(1)) continue
                    val nodeId = cursor.getString(0)
                    val targetMessages = candidateLongMessages[nodeId] ?: continue
                    val messageId = cursor.getString(1)
                    if (messageId !in targetMessages) continue
                    val chunkMeta = if (cursor.isNull(2)) null else cursor.getString(2)
                    val key = nodeId to messageId
                    if (hasExplicitChunkTag(chunkMeta)) {
                        hasTaggedRow.add(key)
                    } else if (!cursor.isNull(3)) {
                        val text = cursor.getString(3)
                        if (text.length >= LEGACY_MAX_FTS_TEXT_CHARS - 1) {
                            hasBoundaryUntaggedRow.add(key)
                        }
                    }
                }
            }
        }
        val result = HashSet<String>()
        for (key in hasBoundaryUntaggedRow) {
            if (key !in hasTaggedRow) {
                result.add(key.first)
            }
        }
        return result
    }

    /**
     * 全新会话首次插入索引：无需 SELECT 对账，直接批量写入非空分段并返回 FTS 摘要基线。
     */
    internal fun insertNewConversationSync(conversation: Conversation): Map<String, Map<String, PersistedFtsEntry>> =
        insertNodesDirect(
            conversationId = conversation.id.toString(),
            nodes = conversation.messageNodes.map { it.id.toString() to it.messages },
            buildBaseline = true,
        ) ?: emptyMap()

    /**
     * 定向增量更新会话索引：仅处理内容变化的节点与被删除的节点。
     * - 当无节点增删或内容变化时，O(1) 原样返回，零 SQL 执行；
     * - 若 [currentFtsByNode] 为 null（冷启动仅加载节点、尚未建 FTS 基线或基线代次已失效），
     *   先单次按会话索引查询构建摘要映射，随后仅对变化集增量写回；
     * - 若 [currentFtsByNode] 非空，零 SELECT 查询，仅按段 SHA-256 比对变化节点并按核实归属的 rowid 精准增删。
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
        val danglingMappings = mutableListOf<Long>()
        val mismatchedMappings = mutableListOf<Pair<Long, String>>()
        val workingByNode: HashMap<String, Map<String, PersistedFtsEntry>> = if (currentFtsByNode != null) {
            HashMap(currentFtsByNode)
        } else {
            loadFtsBaselineFromDb(
                conversationId = conversationId,
                validNodeIds = validNodeIds,
                stale = stale,
                danglingMappings = danglingMappings,
                mismatchedMappings = mismatchedMappings,
            )
        }

        for (removedNodeId in removedNodeIds) {
            workingByNode.remove(removedNodeId)?.values?.forEach { entry ->
                entry.chunks.values.forEach { stale.add(it.rowid) }
            }
        }

        val pendingInserts = mutableListOf<PendingFtsInsert>()
        for (node in changedNodes) {
            indexNode(node.id.toString(), node.messages, workingByNode, pendingInserts, stale)
        }

        if (pendingInserts.isNotEmpty()) {
            executeBatchInserts(conversationId, pendingInserts, workingByNode, stale)
        }
        applyMappingFixes(conversationId, danglingMappings, mismatchedMappings)
        deleteStaleRowIds(conversationId, stale)
        return workingByNode
    }

    private fun indexNode(
        nodeId: String,
        messages: List<UIMessage>,
        workingByNode: MutableMap<String, Map<String, PersistedFtsEntry>>,
        pendingInserts: MutableList<PendingFtsInsert>,
        stale: MutableList<Long>,
    ) {
        val dedupedMessages = dedupeMessagesById(messages)
        val prevNodeEntries = workingByNode[nodeId]?.let { HashMap(it) } ?: HashMap()
        val nextNodeEntries = HashMap<String, PersistedFtsEntry>(dedupedMessages.size * 2)

        for (message in dedupedMessages) {
            val messageId = message.id.toString()
            val prevEntry = prevNodeEntries.remove(messageId)
            val chunks = message.extractFtsChunks()
            if (chunks.isEmpty()) {
                prevEntry?.chunks?.values?.forEach { stale.add(it.rowid) }
                continue
            }
            val prevChunks = prevEntry?.chunks?.let { HashMap(it) } ?: HashMap()
            val nextChunks = HashMap<Int, PersistedFtsChunk>(chunks.size * 2)
            val requireChunkTag = chunks.size > 1

            for (chunk in chunks) {
                val prevChunk = prevChunks.remove(chunk.startOffset)
                val hash = sha256FtsText(chunk.text)
                if (prevChunk != null &&
                    prevChunk.textSha256.contentEquals(hash) &&
                    (!requireChunkTag || prevChunk.hasChunkTag)
                ) {
                    nextChunks.put(chunk.startOffset, prevChunk)?.let { stale.add(it.rowid) }
                } else {
                    prevChunk?.let { stale.add(it.rowid) }
                    pendingInserts.add(
                        PendingFtsInsert(
                            nodeId = nodeId,
                            messageId = messageId,
                            startOffset = chunk.startOffset,
                            text = chunk.text,
                            textSha256 = hash,
                            targetChunkMap = nextChunks,
                            targetNodeMap = nextNodeEntries,
                        )
                    )
                }
            }
            prevChunks.values.forEach { stale.add(it.rowid) }
            nextNodeEntries[messageId] = PersistedFtsEntry(nextChunks)
        }

        prevNodeEntries.values.forEach { entry ->
            entry.chunks.values.forEach { stale.add(it.rowid) }
        }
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
        danglingMappings: MutableList<Long>,
        mismatchedMappings: MutableList<Pair<Long, String>>,
    ): HashMap<String, Map<String, PersistedFtsEntry>> {
        val mutableByNode = HashMap<String, HashMap<String, HashMap<Int, PersistedFtsChunk>>>()
        // validNodeIds describes the active list. Only a full pass reconciles parked rows.
        val scope = if (validNodeIds == null) "" else
            "AND NOT EXISTS (SELECT 1 FROM reply_tail_node t WHERE t.conversation_id=r.conversation_id AND t.node_id=f.node_id)"
        db.query(
            """
            SELECT r.fts_rowid, f.rowid, f.node_id, f.message_id, f.text, f.update_at, f.conversation_id
            FROM message_fts_rowid AS r
            LEFT JOIN message_fts AS f ON f.rowid = r.fts_rowid
            WHERE r.conversation_id = ? $scope
            """.trimIndent(),
            arrayOf(conversationId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val mapRowId = cursor.getLong(0)
                if (cursor.isNull(1)) {
                    danglingMappings.add(mapRowId)
                    continue
                }
                val rowid = cursor.getLong(1)
                val actualConversationId = if (cursor.isNull(6)) null else cursor.getString(6)
                if (actualConversationId != conversationId) {
                    if (actualConversationId != null) {
                        mismatchedMappings.add(mapRowId to actualConversationId)
                    } else {
                        danglingMappings.add(mapRowId)
                    }
                    continue
                }
                if (cursor.isNull(2) || cursor.isNull(3) || cursor.isNull(4)) {
                    stale.add(rowid)
                    continue
                }
                val nodeId = cursor.getString(2)
                val messageId = cursor.getString(3)
                val text = cursor.getString(4)
                val chunkMeta = if (cursor.isNull(5)) null else cursor.getString(5)
                if (validNodeIds != null && nodeId !in validNodeIds) {
                    stale.add(rowid)
                    continue
                }
                if (text.isBlank()) {
                    stale.add(rowid)
                    continue
                }
                val startOffset = parseChunkStartOffset(chunkMeta)
                val tagged = hasExplicitChunkTag(chunkMeta)
                val nodeMap = mutableByNode.getOrPut(nodeId) { HashMap() }
                val chunkMap = nodeMap.getOrPut(messageId) { HashMap() }
                val existing = chunkMap[startOffset]
                if (existing != null) {
                    // 重复起点优先保留带现代分段标记的新行；标记状态相同时保留较大 rowid 的较新行。
                    val preferCandidate = (tagged && !existing.hasChunkTag) ||
                        (tagged == existing.hasChunkTag && rowid > existing.rowid)
                    if (!preferCandidate) {
                        stale.add(rowid)
                        continue
                    }
                    stale.add(existing.rowid)
                }
                chunkMap[startOffset] = PersistedFtsChunk(rowid, startOffset, sha256FtsText(text), hasChunkTag = tagged)
            }
        }
        val result = HashMap<String, Map<String, PersistedFtsEntry>>(mutableByNode.size * 2)
        for ((nodeId, msgMap) in mutableByNode) {
            val entries = HashMap<String, PersistedFtsEntry>(msgMap.size * 2)
            for ((messageId, chunkMap) in msgMap) {
                entries[messageId] = PersistedFtsEntry(chunkMap)
            }
            result[nodeId] = entries
        }
        return result
    }

    private class PendingFtsInsert(
        val nodeId: String,
        val messageId: String,
        val startOffset: Int,
        val text: String,
        val textSha256: ByteArray,
        val targetChunkMap: HashMap<Int, PersistedFtsChunk>,
        val targetNodeMap: HashMap<String, PersistedFtsEntry>,
    )

    private fun insertNodesDirect(
        conversationId: String,
        nodes: Iterable<Pair<String, List<UIMessage>>>,
        buildBaseline: Boolean,
    ): HashMap<String, Map<String, PersistedFtsEntry>>? {
        val resultByNode = if (buildBaseline) HashMap<String, Map<String, PersistedFtsEntry>>() else null
        var insertFts: SupportSQLiteStatement? = null
        var insertRowId: SupportSQLiteStatement? = null
        try {
            for ((nodeId, messages) in nodes) {
                val deduped = dedupeMessagesById(messages)
                val nodeEntries = if (buildBaseline) HashMap<String, PersistedFtsEntry>(deduped.size * 2) else null
                for (message in deduped) {
                    val chunks = message.extractFtsChunks()
                    if (chunks.isEmpty()) continue
                    val messageId = message.id.toString()
                    val chunkMap = if (buildBaseline) HashMap<Int, PersistedFtsChunk>(chunks.size * 2) else null
                    val ftsStmt = insertFts ?: db.compileStatement(INSERT_FTS_SQL).also { insertFts = it }
                    val rowIdStmt = insertRowId ?: db.compileStatement(INSERT_ROWID_SQL).also { insertRowId = it }
                    for (chunk in chunks) {
                        val rowId = executeSingleInsert(
                            ftsStmt, rowIdStmt, conversationId, nodeId, messageId, chunk.startOffset, chunk.text,
                        )
                        if (chunkMap != null) {
                            chunkMap[chunk.startOffset] = PersistedFtsChunk(
                                rowid = rowId,
                                startOffset = chunk.startOffset,
                                textSha256 = sha256FtsText(chunk.text),
                                hasChunkTag = true,
                            )
                        }
                    }
                    if (nodeEntries != null && chunkMap != null) {
                        nodeEntries[messageId] = PersistedFtsEntry(chunkMap)
                    }
                }
                if (resultByNode != null && nodeEntries != null && nodeEntries.isNotEmpty()) {
                    resultByNode[nodeId] = nodeEntries
                }
            }
        } finally {
            insertRowId?.close()
            insertFts?.close()
        }
        return resultByNode
    }

    private fun executeBatchInserts(
        conversationId: String,
        pendingInserts: List<PendingFtsInsert>,
        targetByNode: MutableMap<String, Map<String, PersistedFtsEntry>>,
        stale: MutableList<Long>,
    ) {
        db.compileStatement(INSERT_FTS_SQL).use { insertFts ->
            db.compileStatement(INSERT_ROWID_SQL).use { insertRowId ->
                for (item in pendingInserts) {
                    val rowId = executeSingleInsert(
                        insertFts = insertFts,
                        insertRowId = insertRowId,
                        conversationId = conversationId,
                        nodeId = item.nodeId,
                        messageId = item.messageId,
                        startOffset = item.startOffset,
                        text = item.text,
                    )
                    item.targetChunkMap.put(
                        item.startOffset,
                        PersistedFtsChunk(rowId, item.startOffset, item.textSha256, hasChunkTag = true),
                    )?.let { stale.add(it.rowid) }
                    item.targetNodeMap[item.messageId] = PersistedFtsEntry(item.targetChunkMap)
                    targetByNode[item.nodeId] = item.targetNodeMap
                }
            }
        }
    }

    private fun executeSingleInsert(
        insertFts: SupportSQLiteStatement,
        insertRowId: SupportSQLiteStatement,
        conversationId: String,
        nodeId: String,
        messageId: String,
        startOffset: Int,
        text: String,
    ): Long {
        insertFts.bindString(1, text)
        insertFts.bindString(2, nodeId)
        insertFts.bindString(3, messageId)
        insertFts.bindString(4, conversationId)
        insertFts.bindString(5, formatChunkStartOffset(startOffset))
        val rowId = insertFts.executeInsert()
        insertRowId.bindLong(1, rowId)
        insertRowId.bindString(2, conversationId)
        insertRowId.executeInsert()
        return rowId
    }

    private fun applyMappingFixes(
        conversationId: String,
        danglingMappings: List<Long>,
        mismatchedMappings: List<Pair<Long, String>>,
    ) {
        if (danglingMappings.isNotEmpty()) {
            db.compileStatement(
                "DELETE FROM message_fts_rowid WHERE fts_rowid = ? AND conversation_id = ?"
            ).use { deleteMap ->
                for (rowid in danglingMappings) {
                    deleteMap.bindLong(1, rowid)
                    deleteMap.bindString(2, conversationId)
                    deleteMap.executeUpdateDelete()
                }
            }
        }
        if (mismatchedMappings.isNotEmpty()) {
            db.compileStatement(
                "UPDATE message_fts_rowid SET conversation_id = ? WHERE fts_rowid = ? AND conversation_id = ?"
            ).use { fixMap ->
                for ((rowid, actualConversationId) in mismatchedMappings) {
                    fixMap.bindString(1, actualConversationId)
                    fixMap.bindLong(2, rowid)
                    fixMap.bindString(3, conversationId)
                    fixMap.executeUpdateDelete()
                }
            }
        }
    }

    private fun deleteStaleRowIds(conversationId: String, stale: List<Long>) {
        if (stale.isEmpty()) return
        db.compileStatement("DELETE FROM message_fts WHERE rowid = ? AND conversation_id = ?").use { deleteFts ->
            db.compileStatement("DELETE FROM message_fts_rowid WHERE fts_rowid = ? AND conversation_id = ?").use { deleteRowId ->
                for (rowid in stale) {
                    deleteFts.bindLong(1, rowid)
                    deleteFts.bindString(2, conversationId)
                    deleteFts.executeUpdateDelete()
                    deleteRowId.bindLong(1, rowid)
                    deleteRowId.bindString(2, conversationId)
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
            "DELETE FROM message_fts WHERE rowid IN (SELECT fts_rowid FROM message_fts_rowid WHERE conversation_id = ?) AND conversation_id = ?",
            arrayOf(conversationId, conversationId)
        )
        db.execSQL(
            """
            UPDATE message_fts_rowid
            SET conversation_id = (SELECT f.conversation_id FROM message_fts f WHERE f.rowid = message_fts_rowid.fts_rowid)
            WHERE conversation_id = ?
              AND EXISTS (
                  SELECT 1 FROM message_fts f
                  WHERE f.rowid = message_fts_rowid.fts_rowid
                    AND f.conversation_id IS NOT NULL
                    AND f.conversation_id != ?
              )
            """.trimIndent(),
            arrayOf(conversationId, conversationId)
        )
        db.execSQL("DELETE FROM message_fts_rowid WHERE conversation_id = ?", arrayOf(conversationId))
    }

    suspend fun search(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        // 只搜这些助手的对话，null 表示不限
        assistantIds: Collection<String>? = null,
        offset: Int = 0,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): List<MessageSearchResult> = withContext(Dispatchers.IO) {
        val results = mutableListOf<MessageSearchResult>()
        // simple 扩展的 jieba_query 遇到首尾空白会生成以 AND 开头的查询，fts5 直接报语法错误（App 搜索页输入「 ty」即崩溃）
        val query = keyword.trim()
        if (query.isEmpty() || limit <= 0 || (assistantIds != null && assistantIds.isEmpty())) {
            return@withContext results
        }
        awaitPendingBackfills()
        val safeOffset = offset.coerceAtLeast(0)
        SimpleDictManager.ensureExtractedForDatabase(database)
        val assistantList = assistantIds?.toList().orEmpty()
        val assistantFilter = if (assistantIds != null) {
            "AND conversation.assistant_id IN (${assistantList.joinToString { "?" }})"
        } else {
            ""
        }
        val bindArgs = buildList<Any>(assistantList.size + 7) {
            add(query)
            addAll(assistantList)
            add(limit)
            add(safeOffset)
            add(SNIPPET_OPEN_MARK)
            add(SNIPPET_CLOSE_MARK)
            add(SNIPPET_ELLIPSIS_MARK)
            add(query)
        }.toTypedArray()
        // 先过滤已删、撤销尾段与待补写，再按 (conversation_id, node_id, message_id) 选出本页代表行号，
        // 最后回连 MATCH 游标求 simple_snippet（内部专用标记与正文方括号/省略号隔离），再换回旧外部方括号协议。
        val cursor = db.query(
            """
            WITH ranked AS (
                SELECT message_fts.rowid AS fts_rowid,
                       message_fts.node_id AS node_id,
                       message_fts.message_id AS message_id,
                       message_fts.conversation_id AS conversation_id,
                       conversation.title AS title,
                       conversation.update_at AS update_at,
                       message_fts.rank AS match_rank,
                       ROW_NUMBER() OVER (
                           PARTITION BY message_fts.conversation_id, message_fts.node_id, message_fts.message_id
                           ORDER BY message_fts.rank, message_fts.rowid
                       ) AS rn
                FROM message_fts
                JOIN conversationentity AS conversation ON conversation.id = message_fts.conversation_id
                JOIN message_node mn ON mn.id = message_fts.node_id AND mn.conversation_id = conversation.id
                LEFT JOIN reply_tail_node t ON t.conversation_id = mn.conversation_id AND t.node_id = mn.id
                LEFT JOIN reply_tail p ON p.conversation_id = t.conversation_id AND p.tail_id = t.tail_id
                WHERE message_fts.text MATCH jieba_query(?)
                AND message_fts.message_id IS NOT NULL
                AND conversation.deleted_at IS NULL AND p.undo_token IS NULL
                AND NOT EXISTS (SELECT 1 FROM operation_receipts r
                    WHERE r.operation_id = 'agy-search:' || conversation.id AND r.phase = 'PENDING')
                $assistantFilter
            ),
            page AS (
                SELECT fts_rowid, node_id, message_id, conversation_id, title, update_at, match_rank
                FROM ranked
                WHERE rn = 1
                ORDER BY ${sort.orderBySql()}
                LIMIT ? OFFSET ?
            )
            SELECT page.node_id, page.message_id, page.conversation_id,
                   page.title, page.update_at,
                   simple_snippet(message_fts, 0, ?, ?, ?, 30) AS snippet,
                   message_fts.text, message_fts.update_at
            FROM page
            CROSS JOIN message_fts
            WHERE message_fts.rowid = page.fts_rowid
              AND message_fts.text MATCH jieba_query(?)
            ORDER BY ${sort.orderBySql("page")}
            """.trimIndent(),
            bindArgs,
        )
        cursor.use {
            while (it.moveToNext()) {
                if (it.isNull(0) || it.isNull(1) || it.isNull(2)) continue
                val nodeId = it.getString(0)
                val messageId = it.getString(1)
                val conversationId = it.getString(2)
                val title = if (it.isNull(3)) "" else it.getString(3)
                val updateAtMillis = if (it.isNull(4)) 0L else it.getLong(4)
                val rawSnippet = if (it.isNull(5)) "" else it.getString(5)
                val chunkText = if (it.isNull(6)) "" else it.getString(6)
                val chunkStartOffset = parseChunkStartOffset(if (it.isNull(7)) null else it.getString(7))
                val (matchText, matchOffset) = resolveSearchMatch(
                    chunkText = chunkText,
                    chunkStartOffset = chunkStartOffset,
                    query = query,
                    snippet = rawSnippet,
                )
                results.add(
                    MessageSearchResult(
                        nodeId = nodeId,
                        messageId = messageId,
                        conversationId = conversationId,
                        title = title,
                        updateAt = Instant.ofEpochMilli(updateAtMillis),
                        snippet = formatDisplaySnippet(rawSnippet),
                        matchText = matchText,
                        matchOffset = matchOffset,
                    )
                )
            }
        }
        results
    }
}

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

private fun truncateUtf16Safe(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    var end = maxChars
    if (end > 0 && Character.isHighSurrogate(text[end - 1])) {
        end--
    }
    return text.substring(0, end)
}

private fun dedupeMessagesById(messages: List<UIMessage>): List<UIMessage> {
    if (messages.size <= 1) return messages
    if (messages.size == 2) {
        return if (messages[0].id == messages[1].id) listOf(messages[1]) else messages
    }
    val byId = LinkedHashMap<Any, UIMessage>(messages.size * 2)
    for (message in messages) byId[message.id] = message
    return if (byId.size == messages.size) messages else byId.values.toList()
}

internal fun UIMessage.exceedsLegacyFtsLimit(): Boolean {
    var rough = title?.length ?: 0
    var hasAny = title != null
    if (rough > LEGACY_MAX_FTS_TEXT_CHARS) return true
    var couldExceed = false
    for (part in parts) {
        if (part !is UIMessagePart.Text) continue
        rough += (if (hasAny) 1 else 0) + part.text.length
        hasAny = true
        if (rough > LEGACY_MAX_FTS_TEXT_CHARS) {
            couldExceed = true
            break
        }
    }
    if (!couldExceed) return false
    var exact = title?.length ?: 0
    hasAny = title != null
    for (part in parts) {
        if (part !is UIMessagePart.Text) continue
        exact += (if (hasAny) 1 else 0) + displayTextOf(part).length
        hasAny = true
        if (exact > LEGACY_MAX_FTS_TEXT_CHARS) return true
    }
    return false
}

internal fun UIMessage.extractFtsText(): String {
    if (isNoticeOnly()) return ""
    // 每轮标题放最前面：标签从正文里去掉，标题本身要能搜到
    val sb = StringBuilder()
    var hasAny = false
    var truncated = false

    fun appendPiece(piece: String) {
        if (truncated) return
        val sep = if (hasAny) 1 else 0
        val remaining = MAX_FTS_TEXT_CHARS - sb.length - sep
        if (remaining <= 0) {
            truncated = true
            return
        }
        if (hasAny) sb.append('\n')
        hasAny = true
        if (piece.length <= remaining) {
            sb.append(piece)
        } else {
            sb.append(truncateUtf16Safe(piece, remaining))
            truncated = true
        }
    }

    title?.let(::appendPiece)
    for (part in parts) {
        if (part is UIMessagePart.Text) {
            appendPiece(displayTextOf(part))
            if (truncated) break
        }
    }
    if (sb.length >= LEGACY_MAX_FTS_TEXT_CHARS) {
        return sb.toString()
    }

    for (part in parts) {
        if (part !is UIMessagePart.Tool) continue
        if (!part.toolName.startsWith(AcpParts.TOOL_PREFIX) && !AcpParts.isAcpTool(part)) continue
        val separatorLen = if (sb.isNotEmpty()) 1 else 0
        val remaining = LEGACY_MAX_FTS_TEXT_CHARS - sb.length - separatorLen
        if (remaining <= 0) break
        val snippet = extractAcpFtsSnippet(part, remaining)
        if (snippet.isBlank()) continue
        if (sb.isNotEmpty()) sb.append('\n')
        sb.append(truncateUtf16Safe(snippet, remaining))
    }
    return truncateUtf16Safe(sb.toString(), LEGACY_MAX_FTS_TEXT_CHARS)
}

internal fun UIMessage.extractFtsChunks(): List<FtsChunk> = splitFtsChunks(extractFtsText())

internal fun splitFtsChunks(fullText: String): List<FtsChunk> {
    if (fullText.isBlank()) return emptyList()
    if (fullText.length <= FTS_CHUNK_CHARS) {
        return listOf(FtsChunk(startOffset = 0, text = fullText))
    }
    val stride = (FTS_CHUNK_CHARS - FTS_CHUNK_OVERLAP_CHARS).coerceAtLeast(1)
    val chunks = ArrayList<FtsChunk>((fullText.length / stride) + 2)
    var start = 0
    while (start < fullText.length) {
        var end = minOf(fullText.length, start + FTS_CHUNK_CHARS)
        if (end < fullText.length && end > start + 1 && Character.isHighSurrogate(fullText[end - 1])) {
            end--
        }
        val piece = fullText.substring(start, end)
        if (piece.isNotBlank()) {
            chunks.add(FtsChunk(startOffset = start, text = piece))
        }
        if (end >= fullText.length) break
        var nextStart = (end - FTS_CHUNK_OVERLAP_CHARS).coerceAtLeast(start + 1)
        if (nextStart > start &&
            nextStart < fullText.length &&
            Character.isLowSurrogate(fullText[nextStart]) &&
            Character.isHighSurrogate(fullText[nextStart - 1])
        ) {
            nextStart--
            if (nextStart <= start) nextStart = start + 1
        }
        start = nextStart
    }
    return chunks
}

internal fun formatDisplaySnippet(rawSnippet: String): String =
    rawSnippet
        .replace(SNIPPET_OPEN_MARK, "[")
        .replace(SNIPPET_CLOSE_MARK, "]")
        .replace(SNIPPET_ELLIPSIS_MARK, "...")

internal fun resolveSearchMatch(
    chunkText: String,
    chunkStartOffset: Int,
    query: String,
    snippet: String,
): Pair<String, Int> {
    val trimmedQuery = query.trim()
    if (trimmedQuery.isEmpty() || chunkText.isEmpty()) {
        return "" to chunkStartOffset
    }
    if (snippet.isNotEmpty()) {
        val fromSnippet = locateMarkedSnippetMatch(chunkText, snippet, trimmedQuery)
        if (fromSnippet != null) {
            return fromSnippet.first to (chunkStartOffset + fromSnippet.second)
        }
    }
    val directIdx = chunkText.indexOf(trimmedQuery, ignoreCase = true)
    if (directIdx >= 0) {
        return chunkText.substring(directIdx, directIdx + trimmedQuery.length) to (chunkStartOffset + directIdx)
    }
    val terms = trimmedQuery.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
    if (terms.size > 1) {
        var bestIdx = Int.MAX_VALUE
        var bestLen = 0
        for (term in terms) {
            val idx = chunkText.indexOf(term, ignoreCase = true)
            if (idx >= 0 && (idx < bestIdx || (idx == bestIdx && term.length > bestLen))) {
                bestIdx = idx
                bestLen = term.length
            }
        }
        if (bestIdx != Int.MAX_VALUE) {
            return chunkText.substring(bestIdx, bestIdx + bestLen) to (chunkStartOffset + bestIdx)
        }
    }
    return "" to chunkStartOffset
}

private data class HighlightSpan(val start: Int, val end: Int)

private fun locateMarkedSnippetMatch(
    chunkText: String,
    rawSnippet: String,
    trimmedQuery: String,
): Pair<String, Int>? {
    val hasLeadingEllipsis = rawSnippet.startsWith(SNIPPET_ELLIPSIS_MARK)
    val hasTrailingEllipsis = rawSnippet.endsWith(SNIPPET_ELLIPSIS_MARK)
    var body = rawSnippet
    if (hasLeadingEllipsis) body = body.removePrefix(SNIPPET_ELLIPSIS_MARK)
    if (hasTrailingEllipsis) body = body.removeSuffix(SNIPPET_ELLIPSIS_MARK)

    val plainBuilder = StringBuilder(body.length)
    val spans = mutableListOf<HighlightSpan>()
    var pos = 0
    while (pos < body.length) {
        val openIdx = body.indexOf(SNIPPET_OPEN_MARK, pos)
        if (openIdx < 0) {
            plainBuilder.append(body, pos, body.length)
            break
        }
        if (openIdx > pos) {
            plainBuilder.append(body, pos, openIdx)
        }
        val contentStart = openIdx + SNIPPET_OPEN_MARK.length
        val closeIdx = body.indexOf(SNIPPET_CLOSE_MARK, contentStart)
        if (closeIdx < 0) {
            plainBuilder.append(body, contentStart, body.length)
            break
        }
        val spanStart = plainBuilder.length
        plainBuilder.append(body, contentStart, closeIdx)
        val spanEnd = plainBuilder.length
        if (spanEnd > spanStart) {
            val prev = spans.lastOrNull()
            if (prev != null && prev.end == spanStart) {
                spans[spans.lastIndex] = HighlightSpan(prev.start, spanEnd)
            } else {
                spans.add(HighlightSpan(spanStart, spanEnd))
            }
        }
        pos = closeIdx + SNIPPET_CLOSE_MARK.length
    }

    val plain = plainBuilder.toString()
    val validSpans = spans.filter { plain.substring(it.start, it.end).isNotBlank() }
    if (validSpans.isEmpty()) return null

    val windowIdx = locateWindowInChunk(chunkText, plain, hasLeadingEllipsis, hasTrailingEllipsis)
    if (windowIdx >= 0) {
        for (span in validSpans) {
            if (plain.regionMatches(span.start, trimmedQuery, 0, trimmedQuery.length, ignoreCase = true)) {
                val matchIdx = windowIdx + span.start
                return chunkText.substring(matchIdx, matchIdx + trimmedQuery.length) to matchIdx
            }
        }
        val first = validSpans.first()
        val matchIdx = windowIdx + first.start
        return chunkText.substring(matchIdx, windowIdx + first.end) to matchIdx
    }

    val first = validSpans.first()
    val spanText = plain.substring(first.start, first.end)
    val fallbackIdx = chunkText.indexOf(spanText)
    return if (fallbackIdx >= 0) chunkText.substring(fallbackIdx, fallbackIdx + spanText.length) to fallbackIdx else null
}

private fun locateWindowInChunk(
    chunkText: String,
    plain: String,
    hasLeadingEllipsis: Boolean,
    hasTrailingEllipsis: Boolean,
): Int {
    if (plain.isEmpty()) return -1
    if (!hasLeadingEllipsis) {
        return chunkText.indexOf(plain)
    }
    if (!hasTrailingEllipsis) {
        return chunkText.lastIndexOf(plain)
    }
    val interior = chunkText.indexOf(plain, startIndex = 1)
    if (interior > 0 && interior + plain.length < chunkText.length) {
        return interior
    }
    return if (interior >= 0) interior else chunkText.indexOf(plain)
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
        .let { truncateUtf16Safe(it, outputBudget) }

    return listOfNotNull(
        title.takeIf { it.isNotBlank() },
        paths.joinToString(" ").takeIf { it.isNotBlank() },
        output.takeIf { it.isNotBlank() },
    ).joinToString("\n").let { truncateUtf16Safe(it, maxChars) }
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

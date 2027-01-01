package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.decodeStoredMessages
import me.rerere.ai.ui.displayTextOf
import java.sql.Connection
import kotlin.uuid.Uuid

@Serializable
enum class SearchSort {
    RELEVANCE,
    NEWEST_FIRST,
    OLDEST_FIRST,
}

@Serializable
data class DesktopSearchResult(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Long,
    val snippet: String,
    val matchText: String? = null,
    val matchOffset: Int? = null,
)

internal data class FtsSegment(
    val text: String,
    val segOffset: Int,
)

/**
 * Dual-engine FTS5 full-text search index (`simple` or `trigram` fallback) for `:desktop`.
 *
 * Implements 256,000 UTF-16 char cap, 10,000-unit segmentation with 256-unit overlap
 * (never splitting UTF-16 surrogate pairs), triple deduplication by
 * `(conversation_id, node_id, message_id)`, node-level incremental maintenance via
 * `message_fts_rowid(fts_rowid, conversation_id, node_id)`, single-flight snapshot-safe
 * per-conversation rebuilds, multi-term `instr()` fallback for short (< 3 code point)
 * terms under `trigram` (rate-limited via `slowRead`), safe double-quote FTS5 escaping
 * for >= 3 code point terms, and `RELEVANCE` / `NEWEST_FIRST` / `OLDEST_FIRST` sorting.
 */
class DesktopFtsIndex(
    private val database: DesktopDatabase,
) {
    companion object {
        const val MAX_FTS_TEXT_CHARS: Int = 256_000
        const val SEGMENT_SIZE: Int = 10_000
        const val SEGMENT_OVERLAP: Int = 256
        private const val MAX_DELETE_BATCH_SIZE: Int = 400
        private const val MAX_SEARCH_REBUILD_RETRIES: Int = 4
        private const val SNIPPET_LEADING_CONTEXT: Int = 30
        private const val SNIPPET_TRAILING_CONTEXT: Int = 70

        fun extractIndexableText(message: UIMessage): String {
            val partsText = buildList {
                message.title?.takeIf { it.isNotBlank() }?.let(::add)
                for (part in message.parts) {
                    if (part is UIMessagePart.Text) {
                        val display = message.displayTextOf(part)
                        if (display.isNotEmpty()) add(display)
                    }
                }
            }
            if (partsText.isEmpty()) return ""
            return truncateSafely(partsText.joinToString("\n"), MAX_FTS_TEXT_CHARS)
        }

        internal fun truncateSafely(text: String, maxUnits: Int): String {
            if (text.length <= maxUnits) return text
            var cut = maxUnits
            if (cut > 0 && text[cut - 1].isHighSurrogate() && cut < text.length && text[cut].isLowSurrogate()) {
                cut--
            }
            return text.substring(0, cut)
        }

        internal fun segmentText(rawText: String): List<FtsSegment> {
            val text = truncateSafely(rawText, MAX_FTS_TEXT_CHARS)
            if (text.isBlank()) return emptyList()
            if (text.length <= SEGMENT_SIZE) {
                return listOf(FtsSegment(text = text, segOffset = 0))
            }
            val segments = mutableListOf<FtsSegment>()
            var start = 0
            while (start < text.length) {
                var end = minOf(start + SEGMENT_SIZE, text.length)
                if (end < text.length && end > start + 1 && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) {
                    end--
                }
                segments.add(FtsSegment(text = text.substring(start, end), segOffset = start))
                if (end >= text.length) break
                var nextStart = (end - SEGMENT_OVERLAP).coerceAtLeast(start + 1)
                if (nextStart < text.length && nextStart > 0 && text[nextStart].isLowSurrogate() && text[nextStart - 1].isHighSurrogate()) {
                    nextStart = if (nextStart - 1 > start) nextStart - 1 else nextStart + 1
                }
                start = nextStart
            }
            return segments
        }

        internal fun escapeFts5Term(term: String): String =
            "\"" + term.replace("\"", "\"\"") + "\""

        internal fun buildFts5MatchQuery(terms: List<String>): String =
            terms.joinToString(" ") { escapeFts5Term(it) }

        internal data class MatchInfo(
            val snippet: String,
            val matchText: String?,
            val matchOffset: Int?,
        )

        internal fun buildKotlinSnippetAndMatch(
            segText: String,
            segOffset: Int,
            terms: List<String>,
        ): MatchInfo {
            val lowerText = segText.lowercase()
            val spans = mutableListOf<IntRange>()
            var earliestStart = Int.MAX_VALUE
            var earliestEnd = -1

            for (term in terms) {
                if (term.isEmpty()) continue
                val lowerTerm = term.lowercase()
                var from = 0
                while (from < lowerText.length) {
                    val idx = lowerText.indexOf(lowerTerm, from)
                    if (idx < 0) break
                    val end = (idx + term.length).coerceAtMost(segText.length)
                    spans.add(idx until end)
                    if (idx < earliestStart || (idx == earliestStart && end > earliestEnd)) {
                        earliestStart = idx
                        earliestEnd = end
                    }
                    from = idx + maxOf(1, lowerTerm.length)
                }
            }

            if (earliestStart == Int.MAX_VALUE || earliestEnd <= earliestStart) {
                val previewEnd = adjustEndForSurrogate(segText, minOf(segText.length, 100))
                val fallback = if (previewEnd < segText.length) segText.substring(0, previewEnd) + "..." else segText
                return MatchInfo(snippet = fallback, matchText = null, matchOffset = null)
            }

            val matchText = segText.substring(earliestStart, earliestEnd)
            val matchOffset = segOffset + earliestStart

            val windowStart = adjustStartForSurrogate(segText, (earliestStart - SNIPPET_LEADING_CONTEXT).coerceAtLeast(0))
            val windowEnd = adjustEndForSurrogate(segText, (earliestEnd + SNIPPET_TRAILING_CONTEXT).coerceAtMost(segText.length))

            val merged = mergeOverlappingSpans(
                spans.filter { it.first < windowEnd && it.last >= windowStart }
                    .map { maxOf(it.first, windowStart)..minOf(it.last, windowEnd - 1) },
            )

            val snippet = buildString {
                if (windowStart > 0) append("...")
                var cursor = windowStart
                for (span in merged) {
                    if (span.first > cursor) {
                        append(segText, cursor, span.first)
                    }
                    append('[')
                    append(segText, span.first, span.last + 1)
                    append(']')
                    cursor = span.last + 1
                }
                if (cursor < windowEnd) {
                    append(segText, cursor, windowEnd)
                }
                if (windowEnd < segText.length) append("...")
            }

            return MatchInfo(snippet = snippet, matchText = matchText, matchOffset = matchOffset)
        }

        private fun mergeOverlappingSpans(spans: List<IntRange>): List<IntRange> {
            if (spans.isEmpty()) return emptyList()
            val sorted = spans.sortedWith(compareBy<IntRange> { it.first }.thenBy { it.last })
            val merged = mutableListOf(sorted.first())
            for (i in 1 until sorted.size) {
                val next = sorted[i]
                val prev = merged.last()
                if (next.first <= prev.last + 1) {
                    merged[merged.lastIndex] = prev.first..maxOf(prev.last, next.last)
                } else {
                    merged.add(next)
                }
            }
            return merged
        }

        private fun adjustStartForSurrogate(text: String, pos: Int): Int {
            if (pos in 1 until text.length && text[pos].isLowSurrogate() && text[pos - 1].isHighSurrogate()) {
                return pos - 1
            }
            return pos
        }

        private fun adjustEndForSurrogate(text: String, pos: Int): Int {
            if (pos in 1 until text.length && text[pos - 1].isHighSurrogate() && text[pos].isLowSurrogate()) {
                return pos - 1
            }
            return pos
        }
    }

    private sealed interface SearchAttempt {
        data object NeedsRebuild : SearchAttempt
        data class Results(val items: List<DesktopSearchResult>) : SearchAttempt
    }

    @Volatile
    private var verifiedClean = false

    private val rebuildStateLock = Any()
    private var inFlightRebuild: CompletableDeferred<Unit>? = null
    private val rebuildMutex = Mutex()

    /**
     * Incrementally replaces FTS segments for the specified [changedNodes] and removes all
     * segments for [removedNodeIds] within the caller's active writer transaction.
     *
     * Deletes are chunked in batches of <= 400 node IDs (`message_fts` first, then
     * `message_fts_rowid`). `title` and `update_at` are bound as `NULL` because search queries
     * read authoritative metadata via `JOIN conversations`.
     */
    internal fun replaceNodesInTx(
        conn: Connection,
        conversationId: String,
        changedNodes: List<DesktopMessageNode> = emptyList(),
        removedNodeIds: Collection<Uuid> = emptyList(),
        assumeAbsent: Boolean = false,
    ) {
        val changedById = LinkedHashMap<String, DesktopMessageNode>(changedNodes.size)
        for (node in changedNodes) {
            changedById[node.id.toString()] = node
        }
        val deleteIds = LinkedHashSet<String>(changedById.size + removedNodeIds.size)
        for (id in removedNodeIds) {
            val str = id.toString()
            if (str !in changedById) {
                deleteIds.add(str)
            }
        }
        if (!assumeAbsent) {
            deleteIds.addAll(changedById.keys)
        }

        if (deleteIds.isNotEmpty()) {
            deleteNodeIdsInTx(conn, conversationId, deleteIds)
        }
        if (changedById.isNotEmpty()) {
            insertNodesInTx(conn, conversationId, changedById.values)
        }
    }

    internal fun indexConversationInTx(
        conn: Connection,
        conversationId: String,
        nodes: List<DesktopMessageNode>,
    ) {
        deleteConversationInTx(conn, conversationId)
        if (nodes.isEmpty()) return
        insertNodesInTx(conn, conversationId, nodes)
    }

    internal fun indexConversationInTx(
        conn: Connection,
        conversationId: String,
        @Suppress("UNUSED_PARAMETER") title: String,
        @Suppress("UNUSED_PARAMETER") updateAt: Long,
        nodes: List<DesktopMessageNode>,
    ) {
        indexConversationInTx(conn, conversationId, nodes)
    }

    internal fun deleteConversationInTx(conn: Connection, conversationId: String) {
        conn.prepareStatement(
            "DELETE FROM message_fts WHERE rowid IN (SELECT fts_rowid FROM message_fts_rowid WHERE conversation_id = ?)",
        ).use { ps ->
            ps.setString(1, conversationId)
            ps.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM message_fts_rowid WHERE conversation_id = ?").use { ps ->
            ps.setString(1, conversationId)
            ps.executeUpdate()
        }
    }

    private fun deleteNodeIdsInTx(
        conn: Connection,
        conversationId: String,
        nodeIds: Collection<String>,
    ) {
        if (nodeIds.isEmpty()) return
        for (batch in nodeIds.chunked(MAX_DELETE_BATCH_SIZE)) {
            val placeholders = batch.joinToString(",") { "?" }
            conn.prepareStatement(
                """
                DELETE FROM message_fts WHERE rowid IN (
                    SELECT fts_rowid FROM message_fts_rowid
                    WHERE conversation_id = ? AND node_id IN ($placeholders)
                )
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, conversationId)
                batch.forEachIndexed { idx, nodeId -> ps.setString(idx + 2, nodeId) }
                ps.executeUpdate()
            }
            conn.prepareStatement(
                "DELETE FROM message_fts_rowid WHERE conversation_id = ? AND node_id IN ($placeholders)",
            ).use { ps ->
                ps.setString(1, conversationId)
                batch.forEachIndexed { idx, nodeId -> ps.setString(idx + 2, nodeId) }
                ps.executeUpdate()
            }
        }
    }

    private fun insertNodesInTx(
        conn: Connection,
        conversationId: String,
        nodes: Collection<DesktopMessageNode>,
    ) {
        if (nodes.isEmpty()) return
        conn.prepareStatement(
            """
            INSERT INTO message_fts(text, conversation_id, node_id, message_id, title, update_at, seg_offset)
            VALUES (?, ?, ?, ?, NULL, NULL, ?)
            """.trimIndent(),
        ).use { insertFts ->
            conn.prepareStatement("SELECT last_insert_rowid()").use { lastIdStmt ->
                conn.prepareStatement(
                    "INSERT INTO message_fts_rowid(fts_rowid, conversation_id, node_id) VALUES (?, ?, ?)",
                ).use { insertRowId ->
                    for (node in nodes) {
                        val nodeId = node.id.toString()
                        for (message in node.messages) {
                            val rawText = extractIndexableText(message)
                            if (rawText.isBlank()) continue
                            val messageId = message.id.toString()
                            for (segment in segmentText(rawText)) {
                                insertFts.setString(1, segment.text)
                                insertFts.setString(2, conversationId)
                                insertFts.setString(3, nodeId)
                                insertFts.setString(4, messageId)
                                insertFts.setInt(5, segment.segOffset)
                                insertFts.executeUpdate()

                                val rowId = lastIdStmt.executeQuery().use { rs ->
                                    check(rs.next()) { "Missing last_insert_rowid after FTS insert" }
                                    rs.getLong(1)
                                }
                                insertRowId.setLong(1, rowId)
                                insertRowId.setString(2, conversationId)
                                insertRowId.setString(3, nodeId)
                                insertRowId.executeUpdate()
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Rebuilds the FTS index one conversation per short write transaction when `fts_meta.needs_rebuild == '1'`
     * (e.g. after switching tokenizers or upgrading `message_fts_rowid` schema).
     */
    suspend fun rebuildIfNeeded() {
        val ongoing = synchronized(rebuildStateLock) { inFlightRebuild }
        if (ongoing != null && !ongoing.isCompleted) {
            ongoing.await()
            return
        }
        if (verifiedClean) return
        val needsRebuild = database.read { conn ->
            database.readFtsMeta(conn, DesktopDatabase.META_KEY_NEEDS_REBUILD) == "1"
        }
        if (!needsRebuild) {
            verifiedClean = true
            return
        }
        rebuildAll()
    }

    /**
     * Single-flight full FTS rebuild: atomically marks `needs_rebuild = '1'`, clears both FTS
     * tables, and captures the live conversation ID snapshot in one write transaction; then
     * authoritatively re-reads and indexes each conversation in its own short write transaction;
     * finally clears `needs_rebuild = '0'` only after all conversations succeed.
     */
    suspend fun rebuildAll() {
        val existing: CompletableDeferred<Unit>?
        val owned: CompletableDeferred<Unit>?
        synchronized(rebuildStateLock) {
            val current = inFlightRebuild
            if (current != null && !current.isCompleted) {
                existing = current
                owned = null
            } else {
                existing = null
                owned = CompletableDeferred<Unit>().also { inFlightRebuild = it }
            }
        }
        if (existing != null) {
            existing.await()
            return
        }
        val signal = checkNotNull(owned)
        try {
            rebuildMutex.withLock {
                executeRebuildAll()
            }
            signal.complete(Unit)
        } catch (t: Throwable) {
            signal.completeExceptionally(t)
            throw t
        } finally {
            synchronized(rebuildStateLock) {
                if (inFlightRebuild === signal) {
                    inFlightRebuild = null
                }
            }
        }
    }

    private suspend fun executeRebuildAll() {
        verifiedClean = false
        val conversationIds = database.writeTransaction { conn ->
            database.writeFtsMeta(conn, DesktopDatabase.META_KEY_NEEDS_REBUILD, "1")
            conn.createStatement().use { stmt ->
                stmt.execute("DELETE FROM message_fts")
                stmt.execute("DELETE FROM message_fts_rowid")
            }
            buildList {
                conn.prepareStatement(
                    "SELECT id FROM conversations WHERE deleted_at IS NULL ORDER BY update_at DESC",
                ).use { ps ->
                    ps.executeQuery().use { rs ->
                        while (rs.next()) add(rs.getString(1))
                    }
                }
            }
        }

        for (convId in conversationIds) {
            database.writeTransaction { conn ->
                val isAlive = conn.prepareStatement(
                    "SELECT 1 FROM conversations WHERE id = ? AND deleted_at IS NULL",
                ).use { ps ->
                    ps.setString(1, convId)
                    ps.executeQuery().use { it.next() }
                }
                if (!isAlive) return@writeTransaction

                val nodes = buildList {
                    conn.prepareStatement(
                        "SELECT id, messages, select_index FROM message_node WHERE conversation_id = ? ORDER BY node_index ASC",
                    ).use { ps ->
                        ps.setString(1, convId)
                        ps.executeQuery().use { rs ->
                            while (rs.next()) {
                                val nodeId = Uuid.parse(rs.getString(1))
                                val messages = decodeStoredMessages(rs.getString(2))
                                val selectIndex = rs.getInt(3).coerceIn(0, (messages.size - 1).coerceAtLeast(0))
                                add(DesktopMessageNode(id = nodeId, messages = messages, selectIndex = selectIndex))
                            }
                        }
                    }
                }
                indexConversationInTx(conn, convId, nodes)
            }
        }

        database.writeTransaction { conn ->
            database.writeFtsMeta(conn, DesktopDatabase.META_KEY_NEEDS_REBUILD, "0")
        }
        verifiedClean = true
    }

    suspend fun search(
        query: String,
        sort: SearchSort = SearchSort.RELEVANCE,
        assistantId: String? = null,
        offset: Int = 0,
        limit: Int = 50,
    ): List<DesktopSearchResult> {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || limit <= 0) return emptyList()
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, 200)
        val terms = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return emptyList()

        val isShortTermTrigram = !database.simpleEnabled && terms.any { it.codePointCount(0, it.length) < 3 }

        repeat(MAX_SEARCH_REBUILD_RETRIES) {
            rebuildIfNeeded()
            val attempt = if (isShortTermTrigram) {
                database.slowRead { conn ->
                    executeSearchAttempt(conn, trimmed, terms, sort, assistantId, safeOffset, safeLimit, isShortTermTrigram = true)
                }
            } else {
                database.read { conn ->
                    executeSearchAttempt(conn, trimmed, terms, sort, assistantId, safeOffset, safeLimit, isShortTermTrigram = false)
                }
            }
            when (attempt) {
                is SearchAttempt.Results -> return attempt.items
                SearchAttempt.NeedsRebuild -> {
                    // Both the reader lease and slowReadSemaphore are ALREADY released here,
                    // preventing concurrent slow searches from holding permits while waiting on rebuildAll().
                    rebuildAll()
                }
            }
        }

        // Final fallback attempt after retries
        rebuildIfNeeded()
        return if (isShortTermTrigram) {
            database.slowRead { conn ->
                searchTrigramShortTerms(conn, terms, sort, assistantId, safeOffset, safeLimit)
            }
        } else {
            database.read { conn ->
                if (database.simpleEnabled) {
                    searchSimple(conn, trimmed, terms, sort, assistantId, safeOffset, safeLimit)
                } else {
                    searchTrigramFts(conn, terms, sort, assistantId, safeOffset, safeLimit)
                }
            }
        }
    }

    private fun executeSearchAttempt(
        conn: Connection,
        trimmed: String,
        terms: List<String>,
        sort: SearchSort,
        assistantId: String?,
        offset: Int,
        limit: Int,
        isShortTermTrigram: Boolean,
    ): SearchAttempt {
        if (database.readFtsMeta(conn, DesktopDatabase.META_KEY_NEEDS_REBUILD) == "1") {
            verifiedClean = false
            return SearchAttempt.NeedsRebuild
        }
        val items = when {
            database.simpleEnabled -> searchSimple(conn, trimmed, terms, sort, assistantId, offset, limit)
            isShortTermTrigram -> searchTrigramShortTerms(conn, terms, sort, assistantId, offset, limit)
            else -> searchTrigramFts(conn, terms, sort, assistantId, offset, limit)
        }
        return SearchAttempt.Results(items)
    }

    private fun searchSimple(
        conn: Connection,
        query: String,
        terms: List<String>,
        sort: SearchSort,
        assistantId: String?,
        offset: Int,
        limit: Int,
    ): List<DesktopSearchResult> {
        val assistantClause = if (assistantId != null) "AND c.assistant_id = ?" else ""
        val orderBy = ftsRankOrderBy(sort)
        val sql = """
            WITH matched AS (
                SELECT
                    message_fts.rowid AS fts_rowid,
                    message_fts.conversation_id,
                    message_fts.node_id,
                    message_fts.message_id,
                    c.title AS conv_title,
                    c.update_at AS conv_update_at,
                    message_fts.seg_offset,
                    message_fts.text AS seg_text,
                    simple_snippet(message_fts, 0, '[', ']', '...', 30) AS snippet,
                    message_fts.rank AS fts_rank
                FROM message_fts
                JOIN conversations c ON c.id = message_fts.conversation_id
                JOIN message_node mn ON mn.id = message_fts.node_id AND mn.conversation_id = c.id
                WHERE message_fts.text MATCH jieba_query(?)
                  AND c.deleted_at IS NULL
                  $assistantClause
            ),
            ranked AS (
                SELECT *,
                    ROW_NUMBER() OVER (
                        PARTITION BY conversation_id, node_id, message_id
                        ORDER BY fts_rank ASC, seg_offset ASC, fts_rowid ASC
                    ) AS rn
                FROM matched
            )
            SELECT conversation_id, node_id, message_id, conv_title, conv_update_at, seg_offset, seg_text, snippet
            FROM ranked
            WHERE rn = 1
            ORDER BY $orderBy
            LIMIT ? OFFSET ?
        """.trimIndent()

        return conn.prepareStatement(sql).use { ps ->
            var idx = 1
            ps.setString(idx++, query)
            if (assistantId != null) ps.setString(idx++, assistantId)
            ps.setInt(idx++, limit)
            ps.setInt(idx, offset)
            readFtsResults(ps, terms, useKotlinSnippetOnly = false)
        }
    }

    private fun searchTrigramFts(
        conn: Connection,
        terms: List<String>,
        sort: SearchSort,
        assistantId: String?,
        offset: Int,
        limit: Int,
    ): List<DesktopSearchResult> {
        val ftsMatch = buildFts5MatchQuery(terms)
        val assistantClause = if (assistantId != null) "AND c.assistant_id = ?" else ""
        val orderBy = ftsRankOrderBy(sort)
        val sql = """
            WITH matched AS (
                SELECT
                    message_fts.rowid AS fts_rowid,
                    message_fts.conversation_id,
                    message_fts.node_id,
                    message_fts.message_id,
                    c.title AS conv_title,
                    c.update_at AS conv_update_at,
                    message_fts.seg_offset,
                    message_fts.text AS seg_text,
                    snippet(message_fts, 0, '[', ']', '...', 30) AS snippet,
                    message_fts.rank AS fts_rank
                FROM message_fts
                JOIN conversations c ON c.id = message_fts.conversation_id
                JOIN message_node mn ON mn.id = message_fts.node_id AND mn.conversation_id = c.id
                WHERE message_fts.text MATCH ?
                  AND c.deleted_at IS NULL
                  $assistantClause
            ),
            ranked AS (
                SELECT *,
                    ROW_NUMBER() OVER (
                        PARTITION BY conversation_id, node_id, message_id
                        ORDER BY fts_rank ASC, seg_offset ASC, fts_rowid ASC
                    ) AS rn
                FROM matched
            )
            SELECT conversation_id, node_id, message_id, conv_title, conv_update_at, seg_offset, seg_text, snippet
            FROM ranked
            WHERE rn = 1
            ORDER BY $orderBy
            LIMIT ? OFFSET ?
        """.trimIndent()

        return conn.prepareStatement(sql).use { ps ->
            var idx = 1
            ps.setString(idx++, ftsMatch)
            if (assistantId != null) ps.setString(idx++, assistantId)
            ps.setInt(idx++, limit)
            ps.setInt(idx, offset)
            readFtsResults(ps, terms, useKotlinSnippetOnly = false)
        }
    }

    private fun searchTrigramShortTerms(
        conn: Connection,
        terms: List<String>,
        sort: SearchSort,
        assistantId: String?,
        offset: Int,
        limit: Int,
    ): List<DesktopSearchResult> {
        val assistantClause = if (assistantId != null) "AND c.assistant_id = ?" else ""
        val scoreExpr = terms.joinToString(" + ") {
            "(CASE WHEN instr(lower(c.title), lower(?)) > 0 THEN 100 ELSE 0 END) + " +
                "((length(lower(message_fts.text)) - length(replace(lower(message_fts.text), lower(?), ''))) / MAX(length(lower(?)), 1))"
        }
        val whereTerms = terms.joinToString(" AND ") { "instr(lower(message_fts.text), lower(?)) > 0" }
        val orderBy = when (sort) {
            SearchSort.RELEVANCE -> "score DESC, conv_update_at DESC, conversation_id ASC, node_id ASC, message_id ASC"
            SearchSort.NEWEST_FIRST -> "conv_update_at DESC, score DESC, conversation_id ASC, node_id ASC, message_id ASC"
            SearchSort.OLDEST_FIRST -> "conv_update_at ASC, score DESC, conversation_id ASC, node_id ASC, message_id ASC"
        }

        val sql = """
            WITH matched AS (
                SELECT
                    message_fts.rowid AS fts_rowid,
                    message_fts.conversation_id,
                    message_fts.node_id,
                    message_fts.message_id,
                    c.title AS conv_title,
                    c.update_at AS conv_update_at,
                    message_fts.seg_offset,
                    message_fts.text AS seg_text,
                    ($scoreExpr) AS score
                FROM message_fts
                JOIN conversations c ON c.id = message_fts.conversation_id
                JOIN message_node mn ON mn.id = message_fts.node_id AND mn.conversation_id = c.id
                WHERE c.deleted_at IS NULL
                  $assistantClause
                  AND $whereTerms
            ),
            ranked AS (
                SELECT *,
                    ROW_NUMBER() OVER (
                        PARTITION BY conversation_id, node_id, message_id
                        ORDER BY score DESC, seg_offset ASC, fts_rowid ASC
                    ) AS rn
                FROM matched
            )
            SELECT conversation_id, node_id, message_id, conv_title, conv_update_at, seg_offset, seg_text, '' AS snippet
            FROM ranked
            WHERE rn = 1
            ORDER BY $orderBy
            LIMIT ? OFFSET ?
        """.trimIndent()

        return conn.prepareStatement(sql).use { ps ->
            var idx = 1
            for (term in terms) {
                ps.setString(idx++, term)
                ps.setString(idx++, term)
                ps.setString(idx++, term)
            }
            if (assistantId != null) ps.setString(idx++, assistantId)
            for (term in terms) {
                ps.setString(idx++, term)
            }
            ps.setInt(idx++, limit)
            ps.setInt(idx, offset)
            readFtsResults(ps, terms, useKotlinSnippetOnly = true)
        }
    }

    private fun ftsRankOrderBy(sort: SearchSort): String = when (sort) {
        SearchSort.RELEVANCE -> "fts_rank ASC, conv_update_at DESC, conversation_id ASC, node_id ASC, message_id ASC"
        SearchSort.NEWEST_FIRST -> "conv_update_at DESC, fts_rank ASC, conversation_id ASC, node_id ASC, message_id ASC"
        SearchSort.OLDEST_FIRST -> "conv_update_at ASC, fts_rank ASC, conversation_id ASC, node_id ASC, message_id ASC"
    }

    private fun readFtsResults(
        ps: java.sql.PreparedStatement,
        terms: List<String>,
        useKotlinSnippetOnly: Boolean,
    ): List<DesktopSearchResult> {
        val out = mutableListOf<DesktopSearchResult>()
        ps.executeQuery().use { rs ->
            while (rs.next()) {
                val conversationId = rs.getString(1)
                val nodeId = rs.getString(2)
                val messageId = rs.getString(3)
                val title = rs.getString(4)
                val updateAt = rs.getLong(5)
                val segOffset = rs.getInt(6)
                val segText = rs.getString(7)
                val sqlSnippet = rs.getString(8).orEmpty()

                val matchInfo = buildKotlinSnippetAndMatch(segText, segOffset, terms)
                val finalSnippet = if (useKotlinSnippetOnly || sqlSnippet.isBlank()) {
                    matchInfo.snippet
                } else {
                    sqlSnippet
                }
                out.add(
                    DesktopSearchResult(
                        nodeId = nodeId,
                        messageId = messageId,
                        conversationId = conversationId,
                        title = title,
                        updateAt = updateAt,
                        snippet = finalSnippet,
                        matchText = matchInfo.matchText,
                        matchOffset = matchInfo.matchOffset,
                    ),
                )
            }
        }
        return out
    }
}

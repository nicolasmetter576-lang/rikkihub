package me.rerere.rikkihub.data.board

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import me.rerere.rikkihub.data.db.dao.BoardBindingRow
import me.rerere.rikkihub.data.db.dao.BoardDAO
import me.rerere.rikkihub.data.db.dao.BoardHistoryRow
import me.rerere.rikkihub.data.db.dao.BoardRevisionRefRow
import me.rerere.rikkihub.data.db.dao.BoardStewardDAO
import me.rerere.rikkihub.data.db.entity.BoardAssistantBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardBlobEntity
import me.rerere.rikkihub.data.db.entity.BoardConversationBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.data.db.entity.BoardSessionEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMailEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import java.util.concurrent.ConcurrentSkipListMap

/** Minimal in-memory [BoardDAO] for repository tests. */
internal class InMemoryBoardDAO : BoardDAO {
    private val boards = linkedMapOf<String, BoardEntity>()
    private val revisions = linkedMapOf<String, BoardRevisionEntity>()
    private val blobs = linkedMapOf<Pair<String, String>, BoardBlobEntity>()
    private val sessions = linkedMapOf<Pair<String, String>, BoardSessionEntity>()
    private val convBindings = linkedMapOf<String, BoardConversationBindingEntity>()
    private val asstBindings = linkedMapOf<String, BoardAssistantBindingEntity>()
    private var lastTs = 0L

    override suspend fun getBoard(id: String) = boards[id]
    override fun observeBoard(id: String): Flow<BoardEntity?> = MutableStateFlow(boards[id])
    override fun observePersistentBoards(): Flow<List<BoardEntity>> = MutableStateFlow(boards.values.filter { it.kind == BoardKind.PERSISTENT.name })
    override suspend fun getConversationBoards(conversationId: String) = boards.values.filter { it.ownerConversationId == conversationId }
    override suspend fun insertBoard(board: BoardEntity) { boards[board.id] = board }
    override suspend fun upsertBoard(board: BoardEntity) { boards[board.id] = board }
    override suspend fun setHead(boardId: String, revisionId: String, now: Long) {
        boards[boardId]?.let { boards[boardId] = it.copy(headRevisionId = revisionId, updatedAt = now) }
    }
    override suspend fun deleteBoard(id: String) { boards.remove(id) }
    override suspend fun getBoardIds() = boards.keys.toList()
    override suspend fun getAssistantBinding(assistantId: String) = asstBindings[assistantId]
    override fun observeAssistantBinding(assistantId: String): Flow<BoardAssistantBindingEntity?> = MutableStateFlow(asstBindings[assistantId])
    override fun observeAssistantBindingsOf(boardId: String): Flow<List<BoardAssistantBindingEntity>> = MutableStateFlow(asstBindings.values.filter { it.boardId == boardId })
    override suspend fun upsertAssistantBinding(binding: BoardAssistantBindingEntity) { asstBindings[binding.assistantId] = binding }
    override suspend fun deleteAssistantBinding(assistantId: String) { asstBindings.remove(assistantId) }
    override suspend fun getConversationBinding(conversationId: String) = convBindings[conversationId]
    override fun observeConversationBinding(conversationId: String): Flow<BoardConversationBindingEntity?> = MutableStateFlow(convBindings[conversationId])
    override fun observeConversationBindingCount(boardId: String): Flow<Int> = MutableStateFlow(convBindings.values.count { it.boardId == boardId })
    override suspend fun boardBindings(boardId: String) =
        asstBindings.values.filter { it.boardId == boardId }.map { BoardBindingRow(it.assistantId, null) } +
            convBindings.values.filter { it.boardId == boardId }.map { BoardBindingRow(it.conversationId, it.conversationId) }
    override suspend fun referencesAsset(boardId: String, name: String) =
        getAllRevisions(boardId).any { name in it.state || name in it.theme } || getAllBlobs(boardId).any { name in it.content }
    override suspend fun upsertConversationBinding(binding: BoardConversationBindingEntity) { convBindings[binding.conversationId] = binding }
    override suspend fun deleteConversationBinding(conversationId: String) { convBindings.remove(conversationId) }
    override suspend fun getSession(boardId: String, conversationId: String) = sessions[boardId to conversationId]
    override fun observeSession(boardId: String, conversationId: String): Flow<BoardSessionEntity?> = MutableStateFlow(sessions[boardId to conversationId])
    override suspend fun insertSessionIfAbsent(session: BoardSessionEntity) { sessions.putIfAbsent(session.boardId to session.conversationId, session) }
    override suspend fun setSeenHead(boardId: String, conversationId: String, revisionId: String?) {
        sessions[boardId to conversationId]?.let { sessions[boardId to conversationId] = it.copy(seenHeadRevisionId = revisionId) }
    }
    override suspend fun setBase(boardId: String, conversationId: String, revisionId: String) {
        sessions[boardId to conversationId]?.let { sessions[boardId to conversationId] = it.copy(baseRevisionId = revisionId) }
    }
    override suspend fun getRevision(id: String) = revisions[id]
    override fun observeRevisionRefs(boardId: String, conversationId: String): Flow<List<BoardRevisionRefRow>> =
        MutableStateFlow(revisions.values.filter { it.boardId == boardId && it.conversationId == conversationId }
            .map { BoardRevisionRefRow(it.id, it.conversationId, it.anchorMessageId, it.createdAt) })
    override suspend fun getRevisionRefs(boardId: String, conversationId: String) =
        revisions.values.filter { it.boardId == boardId && it.conversationId == conversationId }
            .map { BoardRevisionRefRow(it.id, it.conversationId, it.anchorMessageId, it.createdAt) }
    override fun observeHistory(boardId: String, limit: Int): Flow<List<BoardHistoryRow>> =
        MutableStateFlow(revisions.values.filter { it.boardId == boardId }.sortedByDescending { it.createdAt }.take(limit)
            .map { BoardHistoryRow(it.id, it.conversationId, it.createdAt, it.source, it.note) })
    override suspend fun getAllRevisions(boardId: String) = revisions.values.filter { it.boardId == boardId }.sortedBy { it.createdAt }
    override suspend fun insertRevision(revision: BoardRevisionEntity) {
        // Ensure strictly increasing createdAt in fast tests so resolveBoardRevision picks the latest revision deterministically
        lastTs = maxOf(revision.createdAt, lastTs + 1L)
        val stamped = revision.copy(createdAt = lastTs)
        revisions[stamped.id] = stamped
    }
    override suspend fun insertBlobs(blobs: List<BoardBlobEntity>) {
        blobs.forEach { this.blobs.putIfAbsent(it.boardId to it.hash, it) }
    }
    override suspend fun getBlobs(boardId: String, hashes: List<String>) =
        hashes.mapNotNull { blobs[boardId to it] }
    override suspend fun getAllBlobs(boardId: String) =
        blobs.values.filter { it.boardId == boardId }
}

/** In-memory [BoardStewardDAO]; [failClaim] makes the next claim fail before it changes anything, as a rolled-back transaction. */
internal class InMemoryBoardStewardDAO : BoardStewardDAO {
    val stewards = linkedMapOf<String, BoardStewardEntity>()
    // The engine recovers interrupted turns in the background while tests insert rows.
    val messages = ConcurrentSkipListMap<Pair<String, Long>, BoardStewardMessageEntity>(
        compareBy<Pair<String, Long>>({ it.first }, { it.second }),
    )
    val inbox = linkedMapOf<String, BoardStewardInboxEntity>()
    val mail = linkedMapOf<String, BoardStewardMailEntity>()
    var failClaim = false
    var failInbox = false
    private val changes = MutableStateFlow(0L)
    private fun notifyChanged() { changes.update { it + 1 } }

    override suspend fun getSteward(conversationId: String) = stewards[conversationId]
    override fun observeSteward(conversationId: String): Flow<BoardStewardEntity?> =
        changes.map { stewards[conversationId] }
    override suspend fun getStewards() = stewards.values.toList()
    override suspend fun upsertSteward(steward: BoardStewardEntity) {
        stewards[steward.conversationId] = steward
        notifyChanged()
    }
    override suspend fun getMessages(conversationId: String) = messages.values.filter { it.conversationId == conversationId }
    override fun observeMessages(conversationId: String): Flow<List<BoardStewardMessageEntity>> =
        changes.map { messages.values.filter { it.conversationId == conversationId } }
    override fun observeReports(conversationId: String) =
        observeMessages(conversationId).map { rows -> rows.filter { it.status == "DONE" }.mapNotNull { it.report } }
    override suspend fun checkpointSequences(conversationId: String) =
        getMessages(conversationId).filter { it.kind == "CHECKPOINT" }.map { it.seq }
    override suspend fun messagesBefore(conversationId: String, before: Long, limit: Int) =
        getMessages(conversationId).filter { it.seq < before }.asReversed().take(limit)
    override suspend fun requestsInTurn(conversationId: String, seq: Long): List<BoardStewardMessageEntity> {
        val target = messages[conversationId to seq]?.takeIf { it.kind == "USER" } ?: return emptyList()
        return getMessages(conversationId).filter {
            it.kind == "USER" && (it.seq == seq || target.turnSeq != null && it.turnSeq == target.turnSeq)
        }
    }
    override suspend fun maxSeq(conversationId: String) = messages.keys.filter { it.first == conversationId }.maxOfOrNull { it.second } ?: 0L
    override suspend fun getMessagesWithStatus(status: String) = messages.values.filter { it.status == status }
    override suspend fun insertMessages(messages: List<BoardStewardMessageEntity>) {
        messages.forEach { check(this.messages.put(it.conversationId to it.seq, it) == null) { "duplicate seq" } }
        notifyChanged()
    }
    override suspend fun upsertMessage(message: BoardStewardMessageEntity) {
        messages[message.conversationId to message.seq] = message
        notifyChanged()
    }
    override suspend fun updateRunningMessage(conversationId: String, seq: Long, message: String): Int {
        val current = messages.computeIfPresent(conversationId to seq) { _, row ->
            if (row.status == CompanionEngine.STATUS_RUNNING) row.copy(message = message) else row
        }
        if (current?.status != CompanionEngine.STATUS_RUNNING) return 0
        notifyChanged()
        return 1
    }
    override suspend fun deleteCheckpointsBySeq(conversationId: String, seqs: List<Long>): Int {
        var removed = 0
        seqs.forEach { seq ->
            val existing = messages[conversationId to seq]
            if (existing?.kind == CompanionEngine.KIND_CHECKPOINT && messages.remove(conversationId to seq, existing)) {
                removed++
            }
        }
        if (removed > 0) notifyChanged()
        return removed
    }
    override suspend fun insertInbox(item: BoardStewardInboxEntity) {
        if (failInbox) throw android.database.sqlite.SQLiteConstraintException("FOREIGN KEY constraint failed")
        inbox[item.id] = item
        notifyChanged()
    }
    override suspend fun receivedMaterial(conversationId: String, id: String) = inbox[id]?.conversationId == conversationId
    override suspend fun inboxRows(conversationId: String, chunkSize: Int, itemId: String?) =
        inbox.values.filter { it.conversationId == conversationId && (itemId == null || it.id == itemId) }.map {
            BoardStewardDAO.InboxRow(it, it.text.encodeToByteArray().size)
        }
    override suspend fun inboxChunk(id: String, offset: Int, chunkSize: Int): ByteArray =
        inbox.getValue(id).text.encodeToByteArray().let { it.copyOfRange(offset, minOf(it.size, offset + chunkSize)) }
    override fun observeInboxIds(conversationId: String) =
        changes.map { inbox.values.filter { it.conversationId == conversationId }.map { it.id } }
    override fun observeInboxPreviews(conversationId: String, characters: Int) =
        observeInbox(conversationId).map { rows -> rows.map { it.copy(text = it.text.take(characters)) } }
    override suspend fun deleteInbox(ids: List<String>) {
        ids.forEach { inbox.remove(it) }
        notifyChanged()
    }
    override suspend fun claim(inboxIds: List<String>, messages: List<BoardStewardMessageEntity>, steward: BoardStewardEntity) {
        if (failClaim) {
            failClaim = false
            throw IllegalStateException("disk full")
        }
        super.claim(inboxIds, messages, steward)
    }
    override suspend fun upsertMail(mail: BoardStewardMailEntity) { this.mail[mail.id] = mail }
    override suspend fun getUndeliveredMail(conversationId: String) =
        mail.values.filter { it.conversationId == conversationId && it.deliveredMessageId == null }
    override suspend fun markMailDelivered(ids: List<String>, messageId: String) {
        ids.forEach { id -> mail[id]?.takeIf { it.deliveredMessageId == null }?.let { mail[id] = it.copy(deliveredMessageId = messageId) } }
    }
}

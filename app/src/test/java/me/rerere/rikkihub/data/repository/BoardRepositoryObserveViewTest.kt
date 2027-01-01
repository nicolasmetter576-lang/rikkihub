package me.rerere.rikkihub.data.repository

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.db.dao.BoardBindingRow
import me.rerere.rikkihub.data.db.dao.BoardDAO
import me.rerere.rikkihub.data.db.dao.BoardHistoryRow
import me.rerere.rikkihub.data.db.dao.BoardRevisionRefRow
import me.rerere.rikkihub.data.db.entity.BoardAssistantBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardBlobEntity
import me.rerere.rikkihub.data.db.entity.BoardConversationBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.data.db.entity.BoardSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BoardRepositoryObserveViewTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class ReactiveCountingBoardDAO : BoardDAO {
        private val boards = linkedMapOf<String, BoardEntity>()
        private val revisions = linkedMapOf<String, BoardRevisionEntity>()
        private val blobs = linkedMapOf<Pair<String, String>, BoardBlobEntity>()
        private val sessions = linkedMapOf<Pair<String, String>, BoardSessionEntity>()
        private val convBindings = linkedMapOf<String, BoardConversationBindingEntity>()
        private val asstBindings = linkedMapOf<String, BoardAssistantBindingEntity>()
        private val changes = MutableStateFlow(0L)
        private var lastTs = 0L

        var getRevisionCalls = 0
            private set
        var getBlobsCalls = 0
            private set

        private fun bump() {
            changes.update { it + 1L }
        }

        override suspend fun getBoard(id: String) = boards[id]
        override fun observeBoard(id: String): Flow<BoardEntity?> = changes.map { boards[id] }
        override fun observePersistentBoards(): Flow<List<BoardEntity>> =
            changes.map { boards.values.filter { it.kind == BoardKind.PERSISTENT.name } }
        override suspend fun getConversationBoards(conversationId: String) =
            boards.values.filter { it.ownerConversationId == conversationId }
        override suspend fun insertBoard(board: BoardEntity) {
            boards[board.id] = board
            bump()
        }
        override suspend fun upsertBoard(board: BoardEntity) {
            boards[board.id] = board
            bump()
        }
        override suspend fun setHead(boardId: String, revisionId: String, now: Long) {
            boards[boardId]?.let {
                boards[boardId] = it.copy(headRevisionId = revisionId, updatedAt = now)
                bump()
            }
        }
        override suspend fun deleteBoard(id: String) {
            boards.remove(id)
            bump()
        }
        override suspend fun getBoardIds() = boards.keys.toList()
        override suspend fun getAssistantBinding(assistantId: String) = asstBindings[assistantId]
        override fun observeAssistantBinding(assistantId: String): Flow<BoardAssistantBindingEntity?> =
            changes.map { asstBindings[assistantId] }
        override fun observeAssistantBindingsOf(boardId: String): Flow<List<BoardAssistantBindingEntity>> =
            changes.map { asstBindings.values.filter { it.boardId == boardId } }
        override suspend fun upsertAssistantBinding(binding: BoardAssistantBindingEntity) {
            asstBindings[binding.assistantId] = binding
            bump()
        }
        override suspend fun deleteAssistantBinding(assistantId: String) {
            asstBindings.remove(assistantId)
            bump()
        }
        override suspend fun getConversationBinding(conversationId: String) = convBindings[conversationId]
        override fun observeConversationBinding(conversationId: String): Flow<BoardConversationBindingEntity?> =
            changes.map { convBindings[conversationId] }
        override fun observeConversationBindingCount(boardId: String): Flow<Int> =
            changes.map { convBindings.values.count { it.boardId == boardId } }
        override suspend fun boardBindings(boardId: String) =
            asstBindings.values.filter { it.boardId == boardId }.map { BoardBindingRow(it.assistantId, null) } +
                convBindings.values.filter { it.boardId == boardId }.map { BoardBindingRow(it.conversationId, it.conversationId) }
        override suspend fun upsertConversationBinding(binding: BoardConversationBindingEntity) {
            convBindings[binding.conversationId] = binding
            bump()
        }
        override suspend fun deleteConversationBinding(conversationId: String) {
            convBindings.remove(conversationId)
            bump()
        }
        override suspend fun getSession(boardId: String, conversationId: String) = sessions[boardId to conversationId]
        override fun observeSession(boardId: String, conversationId: String): Flow<BoardSessionEntity?> =
            changes.map { sessions[boardId to conversationId] }
        override suspend fun insertSessionIfAbsent(session: BoardSessionEntity) {
            if (sessions.putIfAbsent(session.boardId to session.conversationId, session) == null) bump()
        }
        override suspend fun setSeenHead(boardId: String, conversationId: String, revisionId: String?) {
            sessions[boardId to conversationId]?.let {
                sessions[boardId to conversationId] = it.copy(seenHeadRevisionId = revisionId)
                bump()
            }
        }
        override suspend fun setBase(boardId: String, conversationId: String, revisionId: String) {
            sessions[boardId to conversationId]?.let {
                sessions[boardId to conversationId] = it.copy(baseRevisionId = revisionId)
                bump()
            }
        }
        override suspend fun getRevision(id: String): BoardRevisionEntity? {
            getRevisionCalls++
            return revisions[id]
        }
        override fun observeRevisionRefs(boardId: String, conversationId: String): Flow<List<BoardRevisionRefRow>> =
            changes.map {
                revisions.values.filter { it.boardId == boardId && it.conversationId == conversationId }
                    .map { BoardRevisionRefRow(it.id, it.conversationId, it.anchorMessageId, it.createdAt) }
            }
        override suspend fun getRevisionRefs(boardId: String, conversationId: String) =
            revisions.values.filter { it.boardId == boardId && it.conversationId == conversationId }
                .map { BoardRevisionRefRow(it.id, it.conversationId, it.anchorMessageId, it.createdAt) }
        override fun observeHistory(boardId: String, limit: Int): Flow<List<BoardHistoryRow>> =
            changes.map {
                revisions.values.filter { it.boardId == boardId }.sortedByDescending { it.createdAt }.take(limit)
                    .map { BoardHistoryRow(it.id, it.conversationId, it.createdAt, it.source, it.note) }
            }
        override suspend fun getAllRevisions(boardId: String) =
            revisions.values.filter { it.boardId == boardId }.sortedBy { it.createdAt }
        override suspend fun insertRevision(revision: BoardRevisionEntity) {
            lastTs = maxOf(revision.createdAt, lastTs + 1L)
            val stamped = revision.copy(createdAt = lastTs)
            revisions[stamped.id] = stamped
            bump()
        }
        override suspend fun insertBlobs(blobs: List<BoardBlobEntity>) {
            blobs.forEach { this.blobs.putIfAbsent(it.boardId to it.hash, it) }
        }
        override suspend fun getBlobs(boardId: String, hashes: List<String>): List<BoardBlobEntity> {
            getBlobsCalls++
            return hashes.mapNotNull { blobs[boardId to it] }
        }
        override suspend fun getAllBlobs(boardId: String) = blobs.values.filter { it.boardId == boardId }
        override suspend fun referencesAsset(boardId: String, name: String) =
            getAllRevisions(boardId).any { name in it.state || name in it.theme } ||
                getAllBlobs(boardId).any { name in it.content }
    }

    @Test
    fun `observeView does not reload revision or blobs when chat messages append without board changes`(): Unit = runBlocking {
        val dao = ReactiveCountingBoardDAO()
        val repo = BoardRepository(dao, temp.newFolder())
        val board = repo.createBoard("Camp", BoardKind.CONVERSATION, ownerConversationId = "c1")
        val r1 = repo.commit(
            boardId = board.id,
            base = null,
            conversationId = "c1",
            anchorMessageId = "m1",
            source = BoardRevisionSource.AGENT,
            ops = listOf(
                BoardOp.PanelAdd("p1", "Status", BoardPanelType.COMPONENT, """{"type":"text","text":"ok"}""", null, null, false, false, false, false),
                BoardOp.StateSet(JsonObject(mapOf("hp" to JsonPrimitive(10)))),
            ),
        )

        val pathFlow = MutableStateFlow(listOf("m1"))
        val emissions = mutableListOf<BoardView?>()
        suspend fun awaitSize(expected: Int) = withTimeout(5_000) {
            while (emissions.size < expected) delay(10)
        }
        val job = launch {
            repo.observeView("c1", "a1", pathFlow).collect { emissions += it }
        }
        awaitSize(1)
        assertEquals(1, emissions.size)
        val first = emissions[0]
        assertNotNull(first)
        assertEquals(r1.id, first!!.revision?.id)
        assertEquals(1, dao.getRevisionCalls)
        assertEquals(1, dao.getBlobsCalls)

        // Appending normal chat messages must update resolvedPath without re-querying revision or blobs.
        pathFlow.value = listOf("m1", "m2")
        awaitSize(2)
        pathFlow.value = listOf("m1", "m2", "m3")
        awaitSize(3)
        pathFlow.value = listOf("m1", "m2", "m3", "m4")
        awaitSize(4)

        assertEquals(4, emissions.size)
        assertEquals(1, dao.getRevisionCalls)
        assertEquals(1, dao.getBlobsCalls)
        val last = emissions.last()!!
        assertEquals(listOf("m1", "m2", "m3", "m4"), last.resolvedPath)
        assertSame("snapshot instance should be reused when revisionId is unchanged", first.snapshot, last.snapshot)
        assertSame("blobs map instance should be reused when revisionId is unchanged", first.blobs, last.blobs)
        assertSame("settings should be reused when board.settings is unchanged", first.settings, last.settings)

        // Updating board settings without a new revision still avoids reloading revision/blobs.
        repo.updateSettings(board.id) { it.copy(revealHidden = true) }
        awaitSize(5)
        assertEquals(1, dao.getRevisionCalls)
        assertEquals(1, dao.getBlobsCalls)
        assertTrue(emissions.last()!!.settings.revealHidden)
        assertSame(first.snapshot, emissions.last()!!.snapshot)

        job.cancel()
    }

    @Test
    fun `observeView reloads revision and blobs when branch switches to a different anchored revision`(): Unit = runBlocking {
        val dao = ReactiveCountingBoardDAO()
        val repo = BoardRepository(dao, temp.newFolder())
        val board = repo.createBoard("BranchBoard", BoardKind.CONVERSATION, ownerConversationId = "c1")
        val r1 = repo.commit(
            boardId = board.id,
            base = null,
            conversationId = "c1",
            anchorMessageId = "m1",
            source = BoardRevisionSource.AGENT,
            ops = listOf(
                BoardOp.PanelAdd("p1", "P1", BoardPanelType.COMPONENT, """{"type":"text","text":"v1"}""", null, null, false, false, false, false),
                BoardOp.StateSet(JsonObject(mapOf("turn" to JsonPrimitive(1)))),
            ),
        )
        val r2 = repo.commit(
            boardId = board.id,
            base = r1,
            conversationId = "c1",
            anchorMessageId = "m2b",
            source = BoardRevisionSource.AGENT,
            ops = listOf(
                BoardOp.PanelSet("p1", content = """{"type":"text","text":"v2"}"""),
                BoardOp.StateMerge(JsonObject(mapOf("turn" to JsonPrimitive(2)))),
            ),
        )

        val pathFlow = MutableStateFlow(listOf("m1", "m2a"))
        val emissions = mutableListOf<BoardView?>()
        suspend fun awaitSize(expected: Int) = withTimeout(5_000) {
            while (emissions.size < expected) delay(10)
        }
        val job = launch {
            repo.observeView("c1", "a1", pathFlow).collect { emissions += it }
        }
        awaitSize(1)
        assertEquals(r1.id, emissions.last()!!.revision?.id)
        assertEquals(JsonPrimitive(1), emissions.last()!!.snapshot.state["turn"])
        val revCallsBeforeSwitch = dao.getRevisionCalls
        val blobCallsBeforeSwitch = dao.getBlobsCalls

        // Switch to branch m2b -> must reload r2 and its blobs.
        pathFlow.value = listOf("m1", "m2b")
        awaitSize(2)
        assertEquals(r2.id, emissions.last()!!.revision?.id)
        assertEquals(JsonPrimitive(2), emissions.last()!!.snapshot.state["turn"])
        assertEquals(revCallsBeforeSwitch + 1, dao.getRevisionCalls)
        assertEquals(blobCallsBeforeSwitch + 1, dao.getBlobsCalls)

        // Appending on branch m2b does not reload again.
        pathFlow.value = listOf("m1", "m2b", "m3b")
        awaitSize(3)
        assertEquals(revCallsBeforeSwitch + 1, dao.getRevisionCalls)
        assertEquals(blobCallsBeforeSwitch + 1, dao.getBlobsCalls)

        job.cancel()
    }
}

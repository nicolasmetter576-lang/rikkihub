package me.rerere.rikkihub.data.repository

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BoardRepositoryInstrumentedTest {
    private lateinit var database: AppDatabase
    private lateinit var repository: BoardRepository
    private lateinit var assetRoot: java.io.File

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(RequerySQLiteOpenHelperFactory())
            .build()
        assetRoot = java.io.File(context.cacheDir, "board-assets-test").apply { deleteRecursively() }
        repository = BoardRepository(database.boardDao(), assetRoot)
        listOf("src", "fork", "other").forEach { id ->
            database.openHelper.writableDatabase.execSQL(
                "INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at, assistant_id) VALUES (?, 't', '[]', 1, 1, 'a')",
                arrayOf(id),
            )
        }
    }

    @After
    fun tearDown() {
        database.close()
        assetRoot.deleteRecursively()
    }

    @Test
    fun forkGetsItsOwnCopyOfAConversationBoardAsOfTheForkPoint() = runBlocking {
        val board = repository.createBoard("b", BoardKind.CONVERSATION, "src")
        val image = repository.addAsset(board.id, "webp", byteArrayOf(1, 2, 3))
        repository.commit(board.id, null, "src", "m1", BoardRevisionSource.USER, ops(addPanel() + "," + setHp(1)))
        val atM1 = repository.resolve(board.id, "src", listOf("m1"))
        repository.commit(board.id, atM1, "src", "m2", BoardRevisionSource.USER, ops(setHp(2)))

        repository.copyForFork("src", "fork", "a", listOf("m1"))

        val forkBoardId = repository.effectiveBoardId("fork", "a")!!
        assertNotEquals(board.id, forkBoardId)
        assertEquals(BoardKind.CONVERSATION, repository.getBoard(forkBoardId)!!.boardKind)
        val forkView = view("fork", listOf("m1"))
        assertEquals(1, hp(forkView))
        assertEquals("panel bodies are copied", "{\"type\":\"text\",\"text\":\"hi\"}", forkView.blobs.values.single())
        assertEquals("images are copied", listOf(1, 2, 3), repository.assetFile(forkBoardId, image)!!.readBytes().map { it.toInt() })

        // The two boards are independent from here on.
        repository.commit(forkBoardId, forkView.revision, "fork", "m1", BoardRevisionSource.USER, ops(setHp(9)))
        assertEquals(2, hp(view("src", listOf("m1", "m2"))))
        assertEquals(9, hp(view("fork", listOf("m1"))))

        // Unbinding a conversation board deletes it, images included.
        repository.unbindConversation("fork")
        assertNull(repository.getBoard(forkBoardId))
        assertEquals(false, repository.assetDir(forkBoardId).exists())
    }

    @Test
    fun forkSharesAPersistentBoardButStartsItsStorylineAtTheForkPoint() = runBlocking {
        val board = repository.createBoard("b", BoardKind.PERSISTENT)
        repository.bindConversation("src", board.id)
        repository.commit(board.id, null, "src", "m1", BoardRevisionSource.USER, ops(setHp(1)))
        val atM1 = repository.resolve(board.id, "src", listOf("m1"))
        repository.commit(board.id, atM1, "src", "m2", BoardRevisionSource.USER, ops(setHp(2)))

        repository.copyForFork("src", "fork", "a", listOf("m1"))

        assertEquals(board.id, repository.effectiveBoardId("fork", "a"))
        val forkView = view("fork", listOf("m1"))
        assertEquals(1, hp(forkView))
        assertEquals("the head it started from is not news", false, forkView.updatedElsewhere)

        // A later write in the source moves the shared head; the fork keeps its line but is told.
        repository.commit(board.id, view("src", listOf("m1", "m2")).revision, "src", "m3", BoardRevisionSource.USER, ops(setHp(3)))
        val after = view("fork", listOf("m1"))
        assertEquals(1, hp(after))
        assertEquals(true, after.updatedElsewhere)
    }

    @Test
    fun forkOfAnAssistantBoardOnlyStartsASession() = runBlocking {
        val board = repository.createBoard("b", BoardKind.PERSISTENT)
        repository.bindAssistant("a", board.id)
        repository.commit(board.id, null, "src", "m1", BoardRevisionSource.USER, ops(setHp(1)))

        repository.copyForFork("src", "fork", "a", listOf("m1"))

        assertNull("the fork inherits through the assistant, not its own binding", repository.observeConversationBinding("fork").first())
        assertEquals(1, hp(view("fork", listOf("m1"))))
    }

    @Test
    fun aBranchSeesOnlyRevisionsAnchoredOnItsPath() = runBlocking {
        val board = repository.createBoard("b", BoardKind.CONVERSATION, "src")
        repository.commit(board.id, null, "src", null, BoardRevisionSource.USER, ops(setHp(0)))
        val base = repository.resolve(board.id, "src", emptyList())
        repository.commit(board.id, base, "src", "m1", BoardRevisionSource.USER, ops(setHp(1)))
        repository.commit(board.id, base, "src", "m1b", BoardRevisionSource.USER, ops(setHp(5)))

        assertEquals(1, hp(view("src", listOf("m1"))))
        assertEquals(5, hp(view("src", listOf("m1b"))))
        assertEquals("before any anchored write, the empty-chat base", 0, hp(view("src", listOf("m0"))))
    }

    @Test
    fun assetNamesCannotLeaveTheBoardFolderAndOrphansAreSwept() = runBlocking {
        val board = repository.createBoard("b", BoardKind.PERSISTENT)
        val name = repository.addAsset(board.id, "webp", byteArrayOf(7))
        java.io.File(assetRoot, "secret.txt").writeText("x")
        for (bad in listOf("../secret.txt", "..", ".", "a/b", "")) {
            assertNull(bad, repository.assetFile(board.id, bad))
        }
        assertEquals(listOf(name), repository.listAssets(board.id).map { it.name })

        java.io.File(assetRoot, "gone-board").mkdirs()
        repository.sweepOrphanAssets()
        assertEquals(false, java.io.File(assetRoot, "gone-board").exists())
        assertEquals(true, repository.assetFile(board.id, name) != null)
    }

    private suspend fun view(conversationId: String, path: List<String>): BoardView =
        repository.observeView(conversationId, "a", flowOf(path)).first()!!

    private fun hp(view: BoardView): Int = view.snapshot.state.getValue("hp").jsonPrimitive.content.toInt()

    private fun ops(body: String): List<BoardOp> = BoardOp.parseList(Json.parseToJsonElement("[$body]"))

    private fun setHp(value: Int) = """{"op":"state.merge","value":{"hp":$value}}"""

    private fun addPanel() = """{"op":"panel.add","id":"p","title":"P","type":"component","content":{"type":"text","text":"hi"}}"""
}

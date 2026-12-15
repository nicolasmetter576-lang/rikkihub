package me.rerere.rikkihub.data.repository

import android.content.ContextWrapper
import android.database.sqlite.SQLiteBlobTooBigException
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.FavoriteDAO
import me.rerere.rikkihub.data.db.dao.ManagedFileDAO
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.entity.ConversationEntity
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import me.rerere.rikkihub.data.db.entity.MessageNodeEntity
import me.rerere.rikkihub.data.db.fts.MessageFtsManager
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.Executor
import kotlin.uuid.Uuid

class MessageNodePageReadTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `cancellation is rethrown instead of being skipped as a broken page`() = runBlocking {
        val cancellation = CancellationException("left the conversation")
        val skipped = mutableListOf<Throwable>()
        try {
            readNodePageOrSkip<String>(read = { throw cancellation }, onSkip = { skipped += it })
            fail("cancellation must propagate")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }
        assertEquals(emptyList<Throwable>(), skipped)
    }

    @Test
    fun `a broken page is skipped`() = runBlocking {
        val broken = IllegalStateException("Couldn't read row 3, col 2 from CursorWindow")
        val skipped = mutableListOf<Throwable>()

        assertNull(readNodePageOrSkip<String>(read = { throw broken }, onSkip = { skipped += it }))
        assertEquals(listOf<Throwable>(broken), skipped)
    }

    @Test
    fun `a readable page is returned`() = runBlocking {
        assertEquals(listOf("a", "b"), readNodePageOrSkip(read = { listOf("a", "b") }, onSkip = { fail() }))
    }

    @Test
    fun `decodeNodeOrSkip skips corrupt json and invalid uuid while rethrowing cancellation`() {
        val skipped = mutableListOf<Throwable>()
        val corruptJsonEntity = MessageNodeEntity(
            id = Uuid.random().toString(),
            conversationId = Uuid.random().toString(),
            nodeIndex = 0,
            messages = "{not-valid-json",
            selectIndex = 0,
        )
        assertNull(decodeNodeOrSkip(corruptJsonEntity, emptySet()) { skipped += it })
        assertEquals(1, skipped.size)

        val badUuidEntity = MessageNodeEntity(
            id = "not-a-uuid",
            conversationId = Uuid.random().toString(),
            nodeIndex = 1,
            messages = JsonInstant.encodeToString(listOf(UIMessage.user("hello"))),
            selectIndex = 0,
        )
        assertNull(decodeNodeOrSkip(badUuidEntity, emptySet()) { skipped += it })
        assertEquals(2, skipped.size)

        val validId = Uuid.random()
        val validEntity = MessageNodeEntity(
            id = validId.toString(),
            conversationId = Uuid.random().toString(),
            nodeIndex = 2,
            messages = JsonInstant.encodeToString(listOf(UIMessage.user("clean"))),
            selectIndex = 9,
        )
        val decoded = decodeNodeOrSkip(validEntity, setOf(validId)) { fail("unexpected skip") }
        assertNotNull(decoded)
        assertEquals(validId, decoded!!.id)
        assertEquals(0, decoded.selectIndex)
        assertTrue(decoded.isFavorite)
    }

    @Test
    fun `primary fast path isolates a single corrupt json row without dropping sibling rows`() = runBlocking {
        val harness = createLoadHarness(nodeCount = 64)
        val brokenEntity = harness.rows[17]
        harness.rows[17] = brokenEntity.copy(messages = "[{\"broken\":")

        val loaded = harness.repository.getConversationById(harness.conversationId)
        assertNotNull(loaded)
        assertEquals(63, loaded!!.messageNodes.size)
        assertFalse(loaded.messageNodes.any { it.id.toString() == brokenEntity.id })
        assertTrue(harness.repository.isDirtyConversation(harness.conversationId))
        assertFalse(harness.repository.hasCachedBaselineForTest(harness.conversationId))
    }

    @Test
    fun `per-row fallback recovers all 64 rows cleanly without marking dirty when batch window overflows`() = runBlocking {
        val harness = createLoadHarness(
            nodeCount = 64,
            failBatchAtOffsets = setOf(0),
        )

        val loaded = harness.repository.getConversationById(harness.conversationId)
        assertNotNull(loaded)
        assertEquals(64, loaded!!.messageNodes.size)
        assertEquals(harness.rows.map { it.id }, loaded.messageNodes.map { it.id.toString() })
        assertFalse(harness.repository.isDirtyConversation(harness.conversationId))
        assertTrue(harness.repository.hasCachedBaselineForTest(harness.conversationId))
    }

    @Test
    fun `per-row fallback skips only the single oversized row and protects it during dirty persist`() = runBlocking {
        val harness = createLoadHarness(
            nodeCount = 64,
            failBatchAtOffsets = setOf(0),
            oversizedRowIndices = setOf(17),
        )
        val oversizedId = harness.rows[17].id

        val loaded = harness.repository.getConversationById(harness.conversationId)
        assertNotNull(loaded)
        assertEquals(63, loaded!!.messageNodes.size)
        assertFalse(loaded.messageNodes.any { it.id.toString() == oversizedId })
        assertTrue(harness.repository.isDirtyConversation(harness.conversationId))
        assertFalse(harness.repository.hasCachedBaselineForTest(harness.conversationId))

        // Saving an edit on the dirty conversation must upsert only the edited node and preserve row #17 in DB
        val editedFirst = loaded.messageNodes[0].copy(messages = listOf(UIMessage.user("edited-0")))
        val updatedNodes = loaded.messageNodes.toMutableList().apply { this[0] = editedFirst }
        harness.repository.persistConversationCas(loaded.copy(messageNodes = updatedNodes))

        assertTrue(
            "Unread oversized row must remain untouched in persistent storage",
            harness.rows.any { it.id == oversizedId },
        )
        assertEquals(64, harness.rows.size)
    }

    @Test
    fun `per-row fallback rethrows cancellation immediately`() = runBlocking {
        val cancel = CancellationException("cancelled mid-fallback")
        val harness = createLoadHarness(
            nodeCount = 10,
            failBatchAtOffsets = setOf(0),
            throwOnRowIndex = 4 to cancel,
        )

        try {
            harness.repository.getConversationById(harness.conversationId)
            fail("Expected CancellationException to propagate")
        } catch (e: CancellationException) {
            assertEquals("cancelled mid-fallback", e.message)
            assertTrue(e === cancel || e.cause === cancel)
        }
    }

    private class LoadHarness(
        val conversationId: Uuid,
        val rows: MutableList<MessageNodeEntity>,
        val repository: ConversationRepository,
    )

    private fun createLoadHarness(
        nodeCount: Int,
        failBatchAtOffsets: Set<Int> = emptySet(),
        oversizedRowIndices: Set<Int> = emptySet(),
        throwOnRowIndex: Pair<Int, Throwable>? = null,
    ): LoadHarness {
        val conversationId = Uuid.random()
        val assistantId = Uuid.random()
        var convEntity = ConversationEntity(
            id = conversationId.toString(),
            assistantId = assistantId.toString(),
            title = "Window test",
            nodes = "[]",
            createAt = Instant.now().toEpochMilli(),
            updateAt = Instant.now().toEpochMilli(),
            chatSuggestions = "[]",
            isPinned = false,
            revision = 1,
            generation = 0,
        )
        val rows = MutableList(nodeCount) { idx ->
            MessageNodeEntity(
                id = Uuid.random().toString(),
                conversationId = conversationId.toString(),
                nodeIndex = idx,
                messages = JsonInstant.encodeToString(listOf(UIMessage.user("msg-$idx"))),
                selectIndex = 0,
            )
        }
        val oversizedIds = oversizedRowIndices.mapTo(HashSet()) { rows[it].id }
        val customThrowId = throwOnRowIndex?.let { rows[it.first].id to it.second }

        val conversationDao = Proxy.newProxyInstance(
            ConversationDAO::class.java.classLoader,
            arrayOf(ConversationDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getConversationById", "getConversationByIdIncludingDeleted" -> {
                    val id = args!![0] as String
                    convEntity.takeIf { it.id == id }
                }
                "updateCas" -> {
                    val expectedRev = args!![1] as Long
                    val expectedGen = args[2] as Long
                    if (convEntity.revision == expectedRev && convEntity.generation == expectedGen) {
                        convEntity = convEntity.copy(revision = convEntity.revision + 1)
                        1
                    } else {
                        0
                    }
                }
                else -> error("Unexpected ConversationDAO.${method.name}")
            }
        } as ConversationDAO

        val messageNodeDao = Proxy.newProxyInstance(
            MessageNodeDAO::class.java.classLoader,
            arrayOf(MessageNodeDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getNodesOfConversationPaged" -> {
                    val limit = args!![1] as Int
                    val offset = args[2] as Int
                    if (offset in failBatchAtOffsets) {
                        throw newBlobTooBigException()
                    }
                    rows.sortedBy { it.nodeIndex }.drop(offset).take(limit)
                }
                "getNodeIdsOfConversationPaged" -> {
                    val limit = args!![1] as Int
                    val offset = args[2] as Int
                    rows.sortedBy { it.nodeIndex }.drop(offset).take(limit).map { it.id }
                }
                "getNodeById" -> {
                    val nodeId = args!![1] as String
                    if (customThrowId != null && customThrowId.first == nodeId) {
                        throw customThrowId.second
                    }
                    if (nodeId in oversizedIds) {
                        throw newBlobTooBigException()
                    }
                    rows.firstOrNull { it.id == nodeId }
                }
                "upsertChangedNodes", "insertAll" -> {
                    @Suppress("UNCHECKED_CAST")
                    val incoming = args!![0] as List<MessageNodeEntity>
                    for (entity in incoming) {
                        val idx = rows.indexOfFirst { it.id == entity.id }
                        if (idx >= 0) rows[idx] = entity else rows.add(entity)
                    }
                    Unit
                }
                "deleteByConversation" -> fail("dirty conversation must never call deleteByConversation")
                else -> error("Unexpected MessageNodeDAO.${method.name}")
            }
        } as MessageNodeDAO

        val favoriteDao = Proxy.newProxyInstance(
            FavoriteDAO::class.java.classLoader,
            arrayOf(FavoriteDAO::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getFavoriteNodeIdsOfConversation" -> emptyList<String>()
                else -> error("Unexpected FavoriteDAO.${method.name}")
            }
        } as FavoriteDAO

        val filesDir = temp.newFolder()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
        }
        val noopManagedFileDao = Proxy.newProxyInstance(
            ManagedFileDAO::class.java.classLoader,
            arrayOf(ManagedFileDAO::class.java),
        ) { _, _, _ -> emptyList<ManagedFileEntity>() } as ManagedFileDAO
        val filesManager = FilesManager(context, FilesRepository(noopManagedFileDao), AppScope())
        val db = MinimalFakeDatabase(conversationDao, messageNodeDao, favoriteDao)
        val repo = ConversationRepository(
            conversationDAO = conversationDao,
            messageNodeDAO = messageNodeDao,
            favoriteDAO = favoriteDao,
            database = db,
            filesManager = filesManager,
            messageFtsManager = MessageFtsManager(db),
        )
        return LoadHarness(conversationId, rows, repo)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocateWithoutConstructor(cls: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, cls) as T
    }

    private inline fun <reified T> allocateWithoutConstructor(): T = allocateWithoutConstructor(T::class.java)

    private fun newBlobTooBigException(): SQLiteBlobTooBigException =
        allocateWithoutConstructor<SQLiteBlobTooBigException>()

    private class MinimalFakeDatabase(
        private val conversationDao: ConversationDAO,
        private val messageNodeDao: MessageNodeDAO,
        private val favoriteDao: FavoriteDAO,
    ) : AppDatabase() {
        private val executor = Executor { it.run() }
        private var txDepth = 0

        override val transactionExecutor: Executor get() = executor
        @Suppress("OVERRIDE_DEPRECATION")
        override fun beginTransaction() { txDepth++ }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun setTransactionSuccessful() = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun endTransaction() { txDepth-- }
        override fun inTransaction(): Boolean = txDepth > 0
        override fun clearAllTables() = Unit
        override fun createInvalidationTracker(): InvalidationTracker =
            InvalidationTracker(this, emptyMap(), emptyMap(), "conversationentity")
        override val openHelper: SupportSQLiteOpenHelper = InMemoryNoopSqliteHelper()
        override fun conversationDao(): ConversationDAO = conversationDao
        override fun messageNodeDao(): MessageNodeDAO = messageNodeDao
        override fun favoriteDao(): FavoriteDAO = favoriteDao
        override fun memoryDao() = error("unused")
        override fun memoryConsolidationDao() = error("unused")
        override fun genMediaDao() = error("unused")
        override fun managedFileDao() = error("unused")
        override fun noteDao() = error("unused")
        override fun workspaceDao() = error("unused")
        override fun workspaceDeviceMountDao() = error("unused")
        override fun workspaceRemoteConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO = error("unused")
        override fun subagentPresetLibraryDao() = error("unused")
        override fun folderDao() = error("unused")
        override fun operationReceiptDao() = Proxy.newProxyInstance(
            me.rerere.rikkihub.data.db.dao.OperationReceiptDAO::class.java.classLoader,
            arrayOf(me.rerere.rikkihub.data.db.dao.OperationReceiptDAO::class.java),
        ) { _, _, _ -> Unit } as me.rerere.rikkihub.data.db.dao.OperationReceiptDAO
        override fun attachmentRetentionDao() = Proxy.newProxyInstance(
            me.rerere.rikkihub.data.db.dao.AttachmentRetentionDAO::class.java.classLoader,
            arrayOf(me.rerere.rikkihub.data.db.dao.AttachmentRetentionDAO::class.java),
        ) { _, _, _ -> emptyList<Any>() } as me.rerere.rikkihub.data.db.dao.AttachmentRetentionDAO
        override fun translationHistoryDao() = error("unused")
        override fun mediaCreationDao() = error("unused")
        override fun characterDao() = error("unused")
        override fun usageRecordDao() = error("unused")
        override fun lanSyncDao() = error("unused")
        override fun boardDao() = error("unused")
        override fun codexDialogDao(): me.rerere.rikkihub.data.codex.CodexDialogDao = error("unused")
        override fun boardStewardDao() = error("unused")
        override fun workDao() = error("unused")
    }

    private class InMemoryNoopSqliteHelper : SupportSQLiteOpenHelper {
        private val sqliteDb: androidx.sqlite.db.SupportSQLiteDatabase = Proxy.newProxyInstance(
            androidx.sqlite.db.SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(androidx.sqlite.db.SupportSQLiteDatabase::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "query" -> Proxy.newProxyInstance(
                    android.database.Cursor::class.java.classLoader,
                    arrayOf(android.database.Cursor::class.java),
                ) { _, cMethod, _ ->
                    when (cMethod.name) {
                        "moveToNext", "moveToFirst" -> false
                        "close" -> Unit
                        else -> null
                    }
                }
                "compileStatement" -> Proxy.newProxyInstance(
                    androidx.sqlite.db.SupportSQLiteStatement::class.java.classLoader,
                    arrayOf(androidx.sqlite.db.SupportSQLiteStatement::class.java),
                ) { _, sMethod, _ ->
                    when (sMethod.name) {
                        "executeInsert" -> 1L
                        "executeUpdateDelete" -> 1
                        else -> Unit
                    }
                }
                "execSQL" -> Unit
                "inTransaction" -> false
                else -> null
            }
        } as androidx.sqlite.db.SupportSQLiteDatabase

        override val databaseName: String = "test"
        override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
        override val writableDatabase: androidx.sqlite.db.SupportSQLiteDatabase = sqliteDb
        override val readableDatabase: androidx.sqlite.db.SupportSQLiteDatabase = sqliteDb
        override fun close() = Unit
    }
}

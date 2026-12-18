package me.rerere.rikkihub.data.repository

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.AppDatabaseFactory
import me.rerere.rikkihub.data.db.fts.MessageFtsManager
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.FavoriteType
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.NodeFavoriteTarget
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.uuid.Uuid

/** Delete → undo, re-import over a deleted id, and expiry purge on the real Room schema. */
@RunWith(AndroidJUnit4::class)
class ConversationDeleteLifecycleInstrumentedTest {
    private lateinit var directory: File
    private lateinit var database: AppDatabase
    private lateinit var repository: ConversationRepository

    @Before fun setUp() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        directory = Files.createTempDirectory(app.cacheDir.toPath(), "conversation-delete-test-").toFile()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getDatabasePath(name: String): File =
                File(directory, "databases/$name").also { it.parentFile!!.mkdirs() }
        }
        database = AppDatabaseFactory.create(context)
        val files = FilesManager(context, FilesRepository(database.managedFileDao()), AppScope(),
            database.attachmentRetentionDao())
        repository = ConversationRepository(database.conversationDao(), database.messageNodeDao(),
            database.favoriteDao(), database, files, MessageFtsManager(database),
            noBackupDir = directory.resolve("private-area").apply { mkdir() },
            agyProfiles = AgyProfileStore(directory.resolve("profiles")))
    }

    @After fun tearDown() {
        database.close()
        directory.deleteRecursively()
    }

    private fun localCli() = ConversationCliSession(
        agentId = CliAgent.AGY,
        acpSessionId = Uuid.random().toString(),
        localBinding = "first-owner",
        agyVersion = "1.6.0",
        agyRevision = Uuid.random().toString(),
        agyRevisionProof = "local-record",
    )

    @Test fun undoReclaimsOnlyTheExactDeletedLocalVersion() = runBlocking {
        val original = conversation("owned").copy(cliSession = localCli())
        repository.insertConversation(original)
        val id = original.id.toString()
        val dao = database.conversationDao()
        val raw = dao.getConversationByIdIncludingDeleted(id)!!.cliSession
        val withExtra = raw.dropLast(1) + ""","unrecognized":[42]}"""
        database.openHelper.writableDatabase.execSQL(
            "UPDATE conversationentity SET cli_session = ? WHERE id = ?", arrayOf(withExtra, id),
        )
        val deleted = repository.softDeleteConversation(original.id)
        val restored = repository.restoreConversation(original.id, deleted.generation) { before, next ->
            assertEquals(original.generation, before.generation)
            assertEquals(original.generation + 2, next)
            assertEquals(original.cliSession, before.cliSession)
            "verified-next-owner"
        }
        assertEquals(original.cliSession!!.copy(localBinding = "verified-next-owner"), restored.cliSession)
        assertEquals(original.generation + 2, restored.generation)
        assertEquals(deleted.revision + 1, restored.revision)
        assertEquals(restored.cliSession, repository.getConversationById(original.id)!!.cliSession)
        assertEquals(withExtra.replace("first-owner", "verified-next-owner"), dao.getConversationByIdIncludingDeleted(id)!!.cliSession)

        val again = repository.softDeleteConversation(original.id)
        database.openHelper.writableDatabase.execSQL(
            "UPDATE conversationentity SET deleted_at = deleted_at + 1 WHERE id=?",
            arrayOf(original.id.toString()),
        )
        var called = false
        val unclaimed = repository.restoreConversation(original.id, again.generation) { _, _ ->
            called = true
            "wrong-owner"
        }
        assertFalse(called)
        assertEquals(restored.cliSession, unclaimed.cliSession)
    }

    @Test fun aMissingLocalReceiptNeverPreventsTextRecoveryOrAuthorizesRebinding() = runBlocking {
        val original = conversation("detached").copy(cliSession = localCli())
        repository.insertConversation(original)
        val deleted = repository.softDeleteConversation(original.id)
        assertTrue(directory.resolve("private-area/agy-revisions/${original.id}/deleted").delete())
        var called = false
        val restored = repository.restoreConversation(original.id, deleted.generation) { _, _ ->
            called = true
            "unexpected"
        }
        assertFalse(called)
        assertEquals(original.cliSession, restored.cliSession)
        assertEquals(original.messageNodes.map { it.id }, restored.messageNodes.map { it.id })
    }

    @Test fun importingOverDeletedIdCannotReclaimLocalAgyData() = runBlocking {
        val original = conversation("original").copy(cliSession = localCli())
        repository.insertConversation(original)
        val dir = directory.resolve("private-area/agy-revisions/${original.id}")
        val profile = directory.resolve("profiles/${original.id}").apply { mkdirs() }
        repository.deleteConversation(original)
        assertTrue(dir.resolve("deleted").isFile)
        assertTrue(profile.isDirectory)
        repository.importConversation(original.copy(title = "import"))
        val imported = repository.getConversationById(original.id)!!
        assertEquals(original.cliSession!!.reset(), imported.cliSession)
        assertFalse(dir.exists())
        assertFalse(profile.exists())
    }

    @Test fun localAgyFilesAreRetainedUntilPhysicalPurge() = runBlocking {
        val original = conversation("retained").copy(cliSession = localCli())
        repository.insertConversation(original)
        val profile = directory.resolve("profiles/${original.id}").apply { mkdirs() }
        val dir = directory.resolve("private-area/agy-revisions/${original.id}")
        repository.deleteConversation(original)
        assertEquals(0, repository.purgeExpiredDeletedConversations())
        assertTrue(dir.resolve("deleted").isFile)
        assertTrue(profile.exists())
        assertEquals(1, repository.purgeExpiredDeletedConversations(
            System.currentTimeMillis() + ConversationRepository.RETENTION_TTL_MILLIS + 1_000
        ))
        assertFalse(profile.exists())
        assertFalse(dir.exists())
    }

    @Test fun undoDeleteRestoresTheConversationUnchangedInItsOldPlace() = runBlocking {
        val updatedAt = Instant.ofEpochMilli(1_700_000_000_000)
        val original = conversation("zebra", updatedAt)
        repository.insertConversation(original)

        repository.deleteConversation(original)
        assertNull(repository.getConversationById(original.id))
        assertTrue(repository.searchMessages("zebra").isEmpty())

        repository.restoreConversation(original.id)
        val restored = repository.getConversationById(original.id)!!
        assertEquals(original.title, restored.title)
        assertEquals(updatedAt, restored.updateAt)
        assertEquals(original.messageNodes.map { it.id }, restored.messageNodes.map { it.id })
        assertFalse(repository.searchMessages("zebra").isEmpty())
    }

    @Test fun importReplacesADeletedConversationWithTheSameId() = runBlocking {
        val original = conversation("first")
        repository.insertConversation(original)
        repository.deleteConversation(original)

        repository.importConversation(original.copy(title = "imported again"))

        assertEquals("imported again", repository.getConversationById(original.id)?.title)
    }

    @Test fun reimportCannotReviveFormerTasksOrBindTheirPreservedDocuments() = runBlocking {
        val original = conversation("first")
        repository.insertConversation(original)
        val id = original.id.toString()
        val ledger = WorkLedger(database)
        val task = ledger.enqueue(WorkLedger.Spec(id, "anchor", "main", "private"), "old")
        val document = ledger.save(id, "report", "keep")
        repository.deleteConversation(original)
        assertTrue(ledger.pendingRecovery().isEmpty())
        assertTrue(ledger.observeOverview().first().isEmpty())
        assertTrue(ledger.observeReady().first().isEmpty())
        repository.restoreConversation(original.id)
        assertEquals(task.id, ledger.pendingRecovery().single().id)
        assertTrue(ledger.observeReady().first().isEmpty())
        assertEquals("keep", ledger.text(ledger.versions(id).single().id))
        repository.deleteConversation(original)
        repository.importConversation(original.copy(title = "new"))
        assertNull(ledger.get(task.id))
        assertNull(ledger.version(task.inputId))
        assertTrue(ledger.versions(id).isEmpty())
        assertEquals("keep", ledger.text(document.id))
        assertEquals(document.id, ledger.versions().single().id)
    }

    @Test fun explicitPurgeOfTombstoneReleasesOnlyThatChatsTechnicalRecords() = runBlocking {
        val original = conversation("removed")
        repository.insertConversation(original)
        val id = original.id.toString()
        val ledger = WorkLedger(database)
        val task = ledger.enqueue(WorkLedger.Spec(id, "anchor", "main", "input"), "old")
        val doc = ledger.save(id, "doc", "input")
        repository.purgeDeletedConversation(original.id)
        assertNotNull(ledger.get(task.id))
        repository.deleteConversation(original)
        repository.purgeDeletedConversation(original.id)
        assertNull(ledger.get(task.id))
        assertEquals("input", ledger.text(doc.id))
        assertTrue(ledger.versions(id).isEmpty())
    }

    @Test fun discardAndTombstoneAreAtomicAndStaleSelectionCannotDiscardAReplacement() = runBlocking {
        val original = conversation("old")
        repository.insertConversation(original)
        val selected = repository.getConversationById(original.id)!!
        val id = selected.id.toString()
        val ledger = WorkLedger(database)
        val before = ledger.save(id, "report", "original")
        val db = database.openHelper.writableDatabase
        db.execSQL(
            """CREATE TRIGGER reject_discard BEFORE DELETE ON work_version
               BEGIN SELECT RAISE(ABORT, 'simulated delete failure'); END"""
        )
        assertTrue(runCatching { repository.deleteConversation(selected, discardDocuments = true) }.isFailure)
        assertNotNull(repository.getConversationById(selected.id))
        assertEquals(before.id, ledger.versions(id).single().id)
        db.execSQL("DROP TRIGGER reject_discard")
        repository.deleteConversation(selected, discardDocuments = true)
        assertNull(repository.getConversationById(selected.id))
        assertNull(ledger.version(before.id))
        repository.importConversation(original.copy(title = "new"))
        val replacement = ledger.save(id, "report", "new")
        val conflict = runCatching { repository.deleteConversation(selected, discardDocuments = true) }.exceptionOrNull()
        assertTrue(conflict is MutationConflictException)
        assertEquals("new", repository.getConversationById(original.id)?.title)
        assertEquals("new", ledger.text(replacement.id))
    }

    @Test fun deletedConversationsArePurgedOnlyAfterTheUndoWindow() = runBlocking {
        val deleted = conversation("old")
        val live = conversation("live")
        repository.insertConversation(deleted)
        repository.insertConversation(live)
        repository.deleteConversation(deleted)

        assertEquals(0, repository.purgeExpiredDeletedConversations())
        assertEquals(1, nodeCount(deleted.id))

        val afterWindow = System.currentTimeMillis() + ConversationRepository.RETENTION_TTL_MILLIS + 1_000
        assertEquals(1, repository.purgeExpiredDeletedConversations(now = afterWindow))
        assertNull(repository.currentVersion(deleted.id))
        assertEquals(0, nodeCount(deleted.id))
        assertNotNull(repository.getConversationById(live.id))
    }

    @Test fun favoritesAreHiddenWhileDeletedBackOnUndoAndGoneAfterPurge() = runBlocking {
        val kept = conversation("kept")
        val deleted = conversation("gone")
        repository.insertConversation(kept)
        repository.insertConversation(deleted)
        val keptKey = favorite(kept, kept.messageNodes[0])
        val deletedKey = favorite(deleted, deleted.messageNodes[0])
        assertEquals(setOf(keptKey, deletedKey), listedFavorites())

        repository.deleteConversation(deleted)
        assertEquals("hidden while deleted", setOf(keptKey), listedFavorites())

        repository.restoreConversation(deleted.id)
        assertEquals("back after undo", setOf(keptKey, deletedKey), listedFavorites())

        repository.deleteConversation(deleted)
        val afterWindow = System.currentTimeMillis() + ConversationRepository.RETENTION_TTL_MILLIS + 1_000
        repository.purgeExpiredDeletedConversations(now = afterWindow)
        assertNull("purged with the conversation", database.favoriteDao().getByRefKey(deletedKey))
        assertNotNull(database.favoriteDao().getByRefKey(keptKey))
    }

    @Test fun removingANodeDeletesOnlyItsFavorite() = runBlocking {
        val first = MessageNode.of(UIMessage.user("first"))
        val second = MessageNode.of(UIMessage.user("second"))
        val original = conversation("nodes").copy(messageNodes = listOf(first, second))
        repository.insertConversation(original)
        val firstKey = favorite(original, first)
        val secondKey = favorite(original, second)

        repository.updateConversation(original.copy(revision = 1, messageNodes = listOf(first)))

        assertNotNull(database.favoriteDao().getByRefKey(firstKey))
        assertNull(database.favoriteDao().getByRefKey(secondKey))
    }

    @Test fun deletingAMessageAndItsDelegatedCopiesIsAtomicAndKeepsPublishedVersions() = runBlocking {
        val first = UIMessage.user("private request")
        val retained = UIMessage.user("other branch")
        val original = conversation("branch").copy(messageNodes = listOf(MessageNode(messages = listOf(first, retained))))
        repository.insertConversation(original)
        val id = original.id.toString()
        val ledger = WorkLedger(database)
        val spec = WorkLedger.Spec(id, first.id.toString(), "main", "private request")
        val main = ledger.enqueueStarted(spec, "first")!!
        val child = ledger.enqueue(spec.copy(id = Uuid.random().toString(), role = "expert"), "child", parent = main)
        val running = ledger.claim(child.id)!!
        assertTrue(ledger.checkpoint(running, "early draft"))
        val draft = ledger.get(child.id)!!.draftId!!
        val file = ledger.save(id, "/workspace/retained.md", "private request", owner = running)
        val reader = conversation("reader")
        repository.insertConversation(reader)
        val recipient = WorkLedger.Recipient(repository.getConversationById(reader.id)!!)
        assertTrue(ledger.reference(reader.id.toString(), file.id, recipient))
        val next = original.copy(revision = 1, messageNodes = listOf(original.messageNodes.single().copy(messages = listOf(retained))))
        val db = database.openHelper.writableDatabase
        db.execSQL(
            """CREATE TRIGGER reject_cleanup BEFORE DELETE ON work_version
               BEGIN SELECT RAISE(ABORT, 'simulated archive cleanup failure'); END"""
        )
        assertTrue(runCatching { repository.updateConversation(next, setOf(first.id)) }.isFailure)
        assertEquals(first.id, repository.getConversationById(original.id)!!.currentMessages.single().id)
        assertEquals("private request", ledger.input(ledger.get(main.id)!!))
        assertEquals("early draft", ledger.text(draft))
        db.execSQL("DROP TRIGGER reject_cleanup")
        repository.updateConversation(next, setOf(first.id))
        assertEquals(retained.id, repository.getConversationById(original.id)!!.currentMessages.single().id)
        assertNull(ledger.get(main.id))
        assertNull(ledger.get(child.id))
        assertNull(ledger.version(main.inputId))
        assertNull(ledger.version(child.inputId))
        assertNull(ledger.version(draft))
        assertFalse(ledger.finish(running, "late reply"))
        assertEquals(file.id, ledger.versions(id).single().id)
        assertEquals(file.id, ledger.versions(reader.id.toString()).single().id)
        assertEquals("private request", ledger.text(file.id))
    }

    @Test fun deletingAnEarlierMessageInvalidatesOnlyHistoriesThatActuallyIncludeIt() = runBlocking {
        val first = UIMessage.user("erase this")
        val later = UIMessage.user("keep this")
        val other = UIMessage.user(first.id.toString())
        val original = conversation("history").copy(messageNodes = listOf(first, later, other).map { MessageNode.of(it) })
        repository.insertConversation(original)
        val ledger = WorkLedger(database)
        val id = original.id.toString()
        val active = ledger.enqueueStarted(WorkLedger.Spec(id, later.id.toString(), "main", "keep this"), "later")!!
        val failed = ledger.enqueueStarted(WorkLedger.Spec(id, later.id.toString(), "main", "prior failure"), "failed")!!
        val unrelated = ledger.enqueueStarted(WorkLedger.Spec(id, other.id.toString(), "main", "unrelated"), "other")!!
        val marker = "PAD_HERE"
        val serialized = JsonInstant.encodeToString(listOf(UIMessage.user(marker), first, later))
        val padding = 32764 - serialized.indexOf(first.id.toString()) + marker.length
        val history = serialized.replace(marker, " ".repeat(padding))
        assertEquals(32764, history.indexOf(first.id.toString()))
        assertTrue(ledger.storeHistory(active, history))
        assertTrue(ledger.storeHistory(failed, history))
        assertTrue(ledger.fail(failed, "failed"))
        val clean = JsonInstant.encodeToString(listOf(other))
        assertTrue(ledger.storeHistory(unrelated, clean))
        val stale = ledger.attempts(active.id).single().historyId!!
        repository.updateConversation(original.copy(revision = 1, messageNodes = original.messageNodes.drop(1)), setOf(first.id))
        for (task in listOf(active, failed)) {
            assertEquals(WorkStatus.UNKNOWN, ledger.get(task.id)!!.status)
            assertNull(ledger.history(task))
            assertNull(ledger.attempts(task.id).single().historyId)
        }
        assertNull(ledger.version(stale))
        assertFalse(ledger.storeHistory(active, history))
        assertEquals("keep this", ledger.input(active))
        assertEquals(WorkStatus.RUNNING, ledger.get(unrelated.id)!!.status)
        assertEquals(clean, ledger.history(unrelated))
    }

    @Test fun purgeSweepsFavoritesOfMissingNodesButKeepsDeletedConversations() = runBlocking {
        val deleted = conversation("tombstone")
        repository.insertConversation(deleted)
        val deletedKey = favorite(deleted, deleted.messageNodes[0])
        repository.deleteConversation(deleted)
        // 更早版本删会话/节点时留下的收藏
        val orphan = conversation("orphan")
        val orphanKey = favorite(orphan, orphan.messageNodes[0])

        repository.purgeExpiredDeletedConversations()

        assertNull(database.favoriteDao().getByRefKey(orphanKey))
        assertNotNull("restorable conversation keeps its favorite", database.favoriteDao().getByRefKey(deletedKey))
    }

    private suspend fun favorite(conversation: Conversation, node: MessageNode): String =
        FavoriteRepository(database.favoriteDao()).addNodeFavorite(
            NodeFavoriteTarget(conversation.id, conversation.title, node.id, node)
        ).refKey

    private suspend fun listedFavorites(): Set<String> =
        database.favoriteDao().listByType(FavoriteType.NODE.value).first().mapTo(HashSet()) { it.refKey }

    private fun conversation(word: String, updatedAt: Instant = Instant.now()) = Conversation(
        id = Uuid.random(),
        assistantId = Uuid.random(),
        title = "Conversation $word",
        messageNodes = listOf(MessageNode.of(UIMessage.user("message about $word"))),
        updateAt = updatedAt,
    )

    private fun nodeCount(id: Uuid): Int = database.openHelper.readableDatabase
        .query("SELECT COUNT(*) FROM message_node WHERE conversation_id = ?", arrayOf(id.toString()))
        .use { it.moveToFirst(); it.getInt(0) }
}

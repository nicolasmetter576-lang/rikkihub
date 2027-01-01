package me.rerere.rikkihub.data.repository

import android.content.ContextWrapper
import android.database.Cursor
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.SubagentMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.AttachmentRetentionDAO
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.ConversationInvalidationRow
import me.rerere.rikkihub.data.db.dao.FavoriteDAO
import me.rerere.rikkihub.data.db.dao.ManagedFileDAO
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.dao.OperationReceiptDAO
import me.rerere.rikkihub.data.db.dao.WorkDAO
import me.rerere.rikkihub.data.db.entity.ConversationEntity
import me.rerere.rikkihub.data.db.entity.FavoriteEntity
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import me.rerere.rikkihub.data.db.entity.MessageNodeEntity
import me.rerere.rikkihub.data.db.entity.OperationReceiptEntity
import me.rerere.rikkihub.data.db.fts.MessageFtsManager
import me.rerere.rikkihub.data.favorite.NodeFavoriteAdapter
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.FavoriteType
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

class ConversationIncrementalPersistTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val environments = mutableListOf<TestEnvironment>()

    private fun newEnv(): TestEnvironment = TestEnvironment(temp.newFolder()).also { environments += it }

    @After
    fun tearDown() {
        environments.forEach { it.close() }
        environments.clear()
    }

    @Test
    fun `new conversation insert uses direct FTS insert without full delete or favorite scan and seeds baseline`() = runBlocking {
        val env = newEnv()
        val assistantId = Uuid.random()
        val n1 = MessageNode.of(UIMessage.user("hello alpha"))
        val n2 = MessageNode.of(UIMessage.assistant("reply beta"))
        val conv = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "Fresh chat",
            messageNodes = listOf(n1, n2),
        )

        val version = env.repo.insertConversation(conv)
        assertEquals(1L, version.revision)
        assertEquals(0, env.deleteByConversationCalls)
        assertEquals(0, env.favoriteGetCalls)
        assertEquals(0, env.ftsDb.selectQueryCount)
        assertEquals(listOf(n1.id.toString(), n2.id.toString()), env.insertAllNodeIds)
        assertEquals(setOf("hello alpha", "reply beta"), env.ftsDb.textsForConversation(conv.id.toString()))
        assertTrue(env.repo.hasCachedBaselineForTest(conv.id))
    }

    @Test
    fun `empty conversation and full saves preserve explicit Solo and distinguish no specialists from inheritance`() = runBlocking {
        val env = newEnv()
        val solo = CollaborationConfig(enabledSpecialistIds = emptySet())
        val blank = Conversation.ofId(Uuid.random()).copy(collaborationOverride = solo)
        env.repo.insertConversation(blank)
        val loaded = requireNotNull(env.repo.getConversationById(blank.id))
        assertEquals(solo, loaded.collaborationOverride)
        val config = CollaborationConfig(mode = CollaborationMode.TRINE, mainAware = false, instructions = "keep this")
        env.repo.updateConversation(loaded.copy(collaborationOverride = config))
        val saved = requireNotNull(env.repo.getConversationById(blank.id))
        assertEquals(config, saved.collaborationOverride)
        env.repo.updateConversation(saved.copy(collaborationOverride = null))
        assertEquals(null, requireNotNull(env.repo.getConversationById(blank.id)).collaborationOverride)
    }

    @Test
    fun `incremental mid-turn updates write only changed node and FTS delta with zero FTS select queries`() = runBlocking {
        val env = newEnv()
        val historyNodes = List(25) { idx ->
            MessageNode.of(UIMessage.user("history turn $idx"))
        }
        val activeAssistantMsg = UIMessage.assistant("step 1 partial")
        val activeNode = MessageNode.of(activeAssistantMsg)
        var conv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "Long streaming session",
            messageNodes = historyNodes + activeNode,
        )

        val initialVer = env.repo.insertConversation(conv)
        conv = conv.copy(revision = initialVer.revision)

        // Multi-step mid-turn saves touching ONLY the last node while sharing history node references
        for (step in 2..5) {
            env.resetCounters()
            val updatedMsg = activeAssistantMsg.copy(parts = listOf(UIMessagePart.Text("step $step output")))
            val updatedNode = activeNode.copy(messages = listOf(updatedMsg))
            // Keep exact same MessageNode & List<UIMessage> references for all 25 history nodes
            val nextConv = conv.copy(messageNodes = historyNodes + updatedNode)
            val ver = env.repo.updateConversation(nextConv)
            conv = nextConv.copy(revision = ver.revision)

            assertEquals(0, env.deleteByConversationCalls)
            assertEquals(emptyList<String>(), env.deletedNodeIds)
            assertEquals(0, env.favoriteGetCalls)
            assertEquals(emptyList<String>(), env.favoriteDeletedRefKeys)
            assertEquals(0, env.ftsDb.selectQueryCount)
            assertEquals("Only the single active node may be serialized/upserted", listOf(activeNode.id.toString()), env.insertAllNodeIds)
            assertEquals(emptyList<Triple<String, Int, Int>>(), env.positionAndSelectionUpdates)
        }

        // Verify FTS and cold reload exactly match full state
        val expectedTexts = historyNodes.map { "history turn ${historyNodes.indexOf(it)}" }.toSet() + "step 5 output"
        assertEquals(expectedTexts, env.ftsDb.textsForConversation(conv.id.toString()))
        assertEquals(26, env.ftsDb.ftsRows.size)

        env.repo.clearBaselines()
        val reloaded = env.repo.getConversationById(conv.id)
        assertNotNull(reloaded)
        assertEquals(26, reloaded!!.messageNodes.size)
        assertEquals("step 5 output", (reloaded.messageNodes.last().currentMessage.parts.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `deleting middle node removes only dropped node and favorite and shifts tail positions without reserializing`() = runBlocking {
        val env = newEnv()
        val n0 = MessageNode.of(UIMessage.user("turn 0"))
        val n1 = MessageNode.of(UIMessage.assistant("turn 1 dropped"))
        val n2 = MessageNode.of(UIMessage.user("turn 2 shifted"))
        val n3 = MessageNode.of(UIMessage.assistant("turn 3 shifted"))
        var conv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "Trim middle",
            messageNodes = listOf(n0, n1, n2, n3),
        )
        conv = conv.copy(revision = env.repo.insertConversation(conv).revision)

        val fav0Key = NodeFavoriteAdapter.buildRefKey(conv.id.toString(), n0.id.toString())
        val fav1Key = NodeFavoriteAdapter.buildRefKey(conv.id.toString(), n1.id.toString())
        env.putFavorite(fav0Key)
        env.putFavorite(fav1Key)

        env.resetCounters()
        val afterDelete = conv.copy(messageNodes = listOf(n0, n2, n3))
        val ver = env.repo.updateConversation(afterDelete)
        assertEquals(2L, ver.revision)

        assertEquals(0, env.deleteByConversationCalls)
        assertEquals(listOf(n1.id.toString()), env.deletedNodeIds)
        assertEquals(listOf(fav1Key), env.favoriteDeletedRefKeys)
        assertTrue("Kept node favorite must remain", env.hasFavorite(fav0Key))
        assertFalse("Removed node favorite must be deleted", env.hasFavorite(fav1Key))
        assertEquals("No node content changed, so zero JSON insertAll allowed", emptyList<String>(), env.insertAllNodeIds)
        assertEquals(
            listOf(
                Triple(n2.id.toString(), 1, 0),
                Triple(n3.id.toString(), 2, 0),
            ),
            env.positionAndSelectionUpdates,
        )
        assertEquals(0, env.ftsDb.selectQueryCount)
        assertEquals(setOf("turn 0", "turn 2 shifted", "turn 3 shifted"), env.ftsDb.textsForConversation(conv.id.toString()))

        env.repo.clearBaselines()
        val reloaded = env.repo.getConversationById(conv.id)!!
        assertEquals(listOf(n0.id, n2.id, n3.id), reloaded.messageNodes.map { it.id })
    }

    @Test
    fun `switching branch via updateNodeSelectIndex updates baseline without reverting or triggering FTS queries`() = runBlocking {
        val env = newEnv()
        val b0 = UIMessage.assistant("branch zero")
        val b1 = UIMessage.assistant("branch one")
        val multiBranchNode = MessageNode(id = Uuid.random(), messages = listOf(b0, b1), selectIndex = 0)
        var conv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "Branch test",
            messageNodes = listOf(multiBranchNode),
        )
        conv = conv.copy(revision = env.repo.insertConversation(conv).revision)

        // Direct single-column selectIndex switch (does not bump revision)
        env.repo.updateNodeSelectIndex(conv.id, multiBranchNode.id, 1)

        // Subsequent persist with matching selectIndex=1 should do 0 node writes and 0 FTS queries
        env.resetCounters()
        val renamed = conv.copy(
            title = "Renamed",
            messageNodes = listOf(multiBranchNode.copy(selectIndex = 1)),
        )
        val ver = env.repo.updateConversation(renamed)
        conv = renamed.copy(revision = ver.revision)
        assertEquals(emptyList<String>(), env.insertAllNodeIds)
        assertEquals(emptyList<Triple<String, Int, Int>>(), env.positionAndSelectionUpdates)
        assertEquals(0, env.ftsDb.selectQueryCount)
        assertEquals(0, env.ftsDb.insertCount)

        // Reverting selectIndex back to 0 via persistConversation must emit updatePositionAndSelection (not skip!)
        env.resetCounters()
        val reverted = conv.copy(messageNodes = listOf(multiBranchNode.copy(selectIndex = 0)))
        env.repo.updateConversation(reverted)
        assertEquals(listOf(Triple(multiBranchNode.id.toString(), 0, 0)), env.positionAndSelectionUpdates)

        env.repo.clearBaselines()
        assertEquals(0, env.repo.getConversationById(conv.id)!!.messageNodes.single().selectIndex)
    }

    @Test
    fun `cold loaded baseline records raw DB nodeIndex and out-of-bounds selectIndex so next persist normalizes rows`() = runBlocking {
        val env = newEnv()
        val convId = Uuid.random()
        val assistantId = Uuid.random()
        env.seedRawConversation(
            ConversationEntity(
                id = convId.toString(),
                assistantId = assistantId.toString(),
                title = "Legacy row layout",
                nodes = "[]",
                createAt = 1_000L,
                updateAt = 2_000L,
                chatSuggestions = "[]",
                isPinned = false,
                revision = 3L,
                generation = 0L,
            ),
            listOf(
                // Out-of-bounds selectIndex = 99
                MessageNodeEntity(
                    id = Uuid.random().toString(),
                    conversationId = convId.toString(),
                    nodeIndex = 0,
                    messages = JsonInstant.encodeToString(listOf(UIMessage.user("first"))),
                    selectIndex = 99,
                ),
                // Empty messages row that conversationEntityToConversation filters out
                MessageNodeEntity(
                    id = Uuid.random().toString(),
                    conversationId = convId.toString(),
                    nodeIndex = 1,
                    messages = "[]",
                    selectIndex = 0,
                ),
                // Gap at nodeIndex = 5
                MessageNodeEntity(
                    id = Uuid.random().toString(),
                    conversationId = convId.toString(),
                    nodeIndex = 5,
                    messages = JsonInstant.encodeToString(listOf(UIMessage.assistant("second"))),
                    selectIndex = 0,
                ),
            ),
        )

        val loaded = env.repo.getConversationById(convId)!!
        assertEquals(2, loaded.messageNodes.size)
        assertEquals(0, loaded.messageNodes[0].selectIndex)
        assertTrue(env.repo.hasCachedBaselineForTest(convId))

        env.resetCounters()
        env.repo.updateConversation(loaded.copy(title = "Normalized"))

        // Empty-message legacy row deleted, out-of-bounds selectIndex=99 -> 0 fixed, and gap nodeIndex=5 -> 1 closed!
        assertEquals(1, env.deletedNodeIds.size)
        assertEquals(emptyList<String>(), env.insertAllNodeIds)
        assertEquals(
            listOf(
                Triple(loaded.messageNodes[0].id.toString(), 0, 0),
                Triple(loaded.messageNodes[1].id.toString(), 1, 0),
            ),
            env.positionAndSelectionUpdates,
        )
    }

    @Test
    fun `CAS conflict rollback evicts baseline cleanly and retry resyncs without losing data`() = runBlocking {
        val env = newEnv()
        val n1 = MessageNode.of(UIMessage.user("original"))
        val conv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "CAS test",
            messageNodes = listOf(n1),
        )
        val ver = env.repo.insertConversation(conv)
        assertEquals(1L, ver.revision)

        // Simulate concurrent metadata writer bumping revision to 2
        env.repo.updateTitle(conv.id, "Concurrent title")

        // Stale revision=1 write must fail CAS and evict baseline rather than installing uncommitted state
        val n2 = MessageNode.of(UIMessage.assistant("new reply"))
        try {
            env.repo.persistConversationCas(conv.copy(revision = 1L, messageNodes = listOf(n1, n2)))
            fail("Expected MutationConflictException on stale revision")
        } catch (_: MutationConflictException) {
            // Expected
        }
        assertFalse("Rolled-back write must leave baseline evicted", env.repo.hasCachedBaselineForTest(conv.id))
        assertEquals(setOf("original"), env.ftsDb.textsForConversation(conv.id.toString()))

        // Retry with fresh revision=2 falls back safely and re-seeds baseline
        val retriedRev = env.repo.persistConversationCas(conv.copy(revision = 2L, messageNodes = listOf(n1, n2)))
        assertEquals(3L, retriedRev)
        assertTrue(env.repo.hasCachedBaselineForTest(conv.id))
        assertEquals(setOf("original", "new reply"), env.ftsDb.textsForConversation(conv.id.toString()))
    }

    @Test
    fun `slow loadMessageNodes never clobbers newer baseline or corrupts reused FTS rowids across conversations`() = runBlocking {
        val env = newEnv()
        val m1 = UIMessage.user("convA initial")
        val m2 = UIMessage.assistant("convA tail to drop")
        val n1 = MessageNode.of(m1)
        val n2 = MessageNode.of(m2)
        var convA = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "Conv A",
            messageNodes = listOf(n1, n2),
        )
        convA = convA.copy(revision = env.repo.insertConversation(convA).revision)

        // Evict baseline so loadMessageNodes wants to seed a baseline
        env.repo.clearBaselines()

        val readerEnteredPaged = CountDownLatch(1)
        val allowReaderFinish = CountDownLatch(1)
        env.onGetNodesPaged = { targetId ->
            if (targetId == convA.id.toString() && readerEnteredPaged.count > 0L) {
                readerEnteredPaged.countDown()
                check(allowReaderFinish.await(5, TimeUnit.SECONDS)) { "Timed out waiting to resume slow reader" }
            }
        }

        // Start slow reader on Conv A (reads old 2-node snapshot)
        val slowLoadDeferred = async(Dispatchers.IO) {
            env.repo.getConversationById(convA.id)
        }
        withContext(Dispatchers.IO) {
            check(readerEnteredPaged.await(5, TimeUnit.SECONDS)) { "Timed out waiting for slow reader to enter page query" }
        }

        // Concurrent writer trims n2 on Conv A (freeing max FTS rowid = 2)
        val trimmedA = convA.copy(messageNodes = listOf(n1))
        val verA2 = env.repo.updateConversation(trimmedA)
        convA = trimmedA.copy(revision = verA2.revision)

        // Conv B inserts a message -> SQLite FTS5 reuses freed rowid = 2!
        val convB = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "Conv B",
            messageNodes = listOf(MessageNode.of(UIMessage.user("convB precious index"))),
        )
        env.repo.insertConversation(convB)
        assertEquals(setOf("convB precious index"), env.ftsDb.textsForConversation(convB.id.toString()))

        // Let slow reader finish AFTER Conv A & Conv B writes committed
        env.onGetNodesPaged = null
        allowReaderFinish.countDown()
        val staleReadResult = slowLoadDeferred.await()
        assertEquals(2, staleReadResult?.messageNodes?.size)

        // Now Conv A performs another incremental save: if slow reader had clobbered Conv A's baseline,
        // Conv A would think n2 was still present or delete reused rowid=2 belonging to Conv B!
        val n3 = MessageNode.of(UIMessage.assistant("convA fresh reply"))
        env.repo.updateConversation(convA.copy(messageNodes = listOf(n1, n3)))

        assertEquals(
            "Conv B's reused FTS rowid must remain intact",
            setOf("convB precious index"),
            env.ftsDb.textsForConversation(convB.id.toString()),
        )
        assertEquals(
            setOf("convA initial", "convA fresh reply"),
            env.ftsDb.textsForConversation(convA.id.toString()),
        )
    }

    @Test
    fun `persisted baselines enforce 8-conversation LRU cap and rebuildAllIndexes leaves cache clean`() = runBlocking {
        val env = newEnv()
        val conversations = (1..12).map { idx ->
            Conversation(
                id = Uuid.random(),
                assistantId = Uuid.random(),
                title = "Chat $idx",
                messageNodes = listOf(MessageNode.of(UIMessage.user("body $idx"))),
            )
        }
        conversations.forEach { env.repo.insertConversation(it) }

        assertEquals(8, env.repo.cachedBaselineCountForTest())
        conversations.take(4).forEach { old ->
            assertFalse("Oldest baseline should be evicted beyond cap 8", env.repo.hasCachedBaselineForTest(old.id))
        }
        conversations.takeLast(8).forEach { recent ->
            assertTrue("Most recent 8 baselines should stay resident", env.repo.hasCachedBaselineForTest(recent.id))
        }

        env.repo.rebuildAllIndexes()
        assertEquals(
            "rebuildAllIndexes must pass seedBaseline=false and clearBaselines()",
            0,
            env.repo.cachedBaselineCountForTest(),
        )
    }

    @Test
    fun `purgeExpiredDeletedConversations skips write transaction when empty and cleans orphan subagent logs while preserving shared fork logs`() = runBlocking {
        val env = newEnv()
        val subagentDir = File(env.filesDir, FileFolders.SUBAGENT_RUNS).apply { mkdirs() }
        val orphanLog = File(subagentDir, "run_orphan_01.json").apply { writeText("""{"status":"ok"}""") }
        val sharedForkLog = File(subagentDir, "run_shared_02.json").apply { writeText("""{"status":"ok"}""") }

        // Cold start with zero expired deleted conversations and zero orphan favorites -> 0 write transactions!
        env.resetCounters()
        assertEquals(0, env.repo.purgeExpiredDeletedConversations(now = 100_000L))
        assertEquals("Must not open a write transaction when nothing is expired", 0, env.txBeginCount)

        fun toolMessageWithLog(logName: String): UIMessage = UIMessage.assistant("subagent").copy(
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call-$logName",
                    toolName = "workspace_subagent",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("done")),
                    metadata = buildJsonObject {
                        put("subagent", JsonInstant.encodeToJsonElement(
                            SubagentMetadata.serializer(),
                            SubagentMetadata(status = "ok", logPath = "/subagent_runs/$logName"),
                        ))
                    },
                )
            )
        )

        val deletedConv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "To expire",
            messageNodes = listOf(
                MessageNode.of(toolMessageWithLog(orphanLog.name)),
                MessageNode.of(toolMessageWithLog(sharedForkLog.name)),
            ),
        )
        val forkedLiveConv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "Active fork sharing log",
            messageNodes = listOf(
                MessageNode.of(toolMessageWithLog(sharedForkLog.name)),
            ),
        )

        env.repo.insertConversation(deletedConv)
        env.repo.insertConversation(forkedLiveConv)
        env.repo.softDeleteConversation(deletedConv.id)

        // Before retention TTL expires -> neither log deleted, 0 write transactions
        env.resetCounters()
        assertEquals(0, env.repo.purgeExpiredDeletedConversations(now = System.currentTimeMillis()))
        assertEquals(0, env.txBeginCount)
        assertTrue(orphanLog.exists())
        assertTrue(sharedForkLog.exists())

        // After retention TTL expires -> orphanLog deleted, sharedForkLog preserved!
        val afterExpiry = System.currentTimeMillis() + ConversationRepository.RETENTION_TTL_MILLIS + 5_000L
        assertEquals(1, env.repo.purgeExpiredDeletedConversations(now = afterExpiry))
        assertEquals(listOf(deletedConv.id.toString()), env.purgedWork)
        assertFalse("Unreferenced subagent log must be deleted after physical purge", orphanLog.exists())
        assertTrue("Subagent log still referenced by forked conversation must be preserved", sharedForkLog.exists())
    }

    @Test
    fun `lightweight projections preserve characterId and support first conversation id and invalidation rows`() = runBlocking {
        val env = newEnv()
        val assistantId = Uuid.random()
        val characterId = Uuid.random()
        val folderId = Uuid.random()

        val older = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "Older",
            messageNodes = listOf(MessageNode.of(UIMessage.user("hi"))),
            updateAt = Instant.ofEpochMilli(1_000L),
            characterId = characterId,
            folderId = folderId,
        )
        val newerPinned = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "Pinned newer",
            isPinned = true,
            messageNodes = listOf(MessageNode.of(UIMessage.user("pinned"))),
            updateAt = Instant.ofEpochMilli(2_000L),
            characterId = characterId,
        )
        env.repo.insertConversation(older)
        env.repo.insertConversation(newerPinned)

        assertEquals(newerPinned.id, env.repo.getFirstConversationIdOfAssistant(assistantId))

        val listed = env.repo.getConversationsOfAssistant(assistantId).first()
        assertEquals(listOf(newerPinned.id, older.id), listed.map { it.id })
        assertEquals(listOf(characterId, characterId), listed.map { it.characterId })
        assertEquals(folderId, listed[1].folderId)

        val pinned = env.repo.getPinnedConversations().first()
        assertEquals(listOf(newerPinned.id), pinned.map { it.id })
        assertEquals(characterId, pinned.single().characterId)

        val invalidationRows = env.repo.observeConversationInvalidationRows(assistantId).first()
        assertEquals(
            listOf(
                ConversationInvalidationRow(newerPinned.id.toString(), 2_000L, ""),
                ConversationInvalidationRow(older.id.toString(), 1_000L, folderId.toString()),
            ),
            invalidationRows,
        )
    }

    @Test
    fun `async FTS legacy boundary backfill returns load immediately and search barrier awaits completion`() = runBlocking {
        val env = newEnv()
        val convId = Uuid.random()
        val assistantId = Uuid.random()
        val tailMarker = "TAIL_KEYWORD_ALPHA_999"
        val longBody = "prefix_content_".repeat(700) + tailMarker // > 10,000 chars
        val longMsg = UIMessage.assistant(longBody)
        val longNodeId = Uuid.random()

        env.seedRawConversation(
            ConversationEntity(
                id = convId.toString(),
                assistantId = assistantId.toString(),
                title = "Long Legacy Chat",
                nodes = "[]",
                createAt = 1_000L,
                updateAt = 2_000L,
                chatSuggestions = "[]",
                isPinned = false,
                revision = 1L,
                generation = 0L,
            ),
            listOf(
                MessageNodeEntity(
                    id = longNodeId.toString(),
                    conversationId = convId.toString(),
                    nodeIndex = 0,
                    messages = JsonInstant.encodeToString(listOf(longMsg)),
                    selectIndex = 0,
                ),
            ),
        )
        // Legacy untagged FTS row truncated at 10,000 chars (missing tailMarker)
        env.ftsDb.seedLegacyUntaggedRow(
            conversationId = convId.toString(),
            nodeId = longNodeId.toString(),
            messageId = longMsg.id.toString(),
            text = longBody.substring(0, 10_000),
        )

        val backfillStarted = CountDownLatch(1)
        val allowBackfillProceed = CountDownLatch(1)
        env.ftsDb.onLegacyBoundaryQuery = {
            backfillStarted.countDown()
            check(allowBackfillProceed.await(5, TimeUnit.SECONDS)) { "Timed out releasing backfill latch" }
        }

        // Load must return IMMEDIATELY without blocking on legacy boundary query
        val loaded = env.repo.getConversationById(convId)
        assertNotNull(loaded)
        assertEquals(1, loaded!!.messageNodes.size)
        withContext(Dispatchers.IO) {
            assertTrue("Async backfill worker must have started", backfillStarted.await(5, TimeUnit.SECONDS))
        }

        // Immediately trigger search while backfill is still blocked -> search barrier must wait for backfill!
        val searchDeferred = async(Dispatchers.IO) {
            env.repo.searchMessages(tailMarker)
        }
        allowBackfillProceed.countDown()
        val hits = searchDeferred.await()

        assertEquals(1, hits.size)
        assertEquals(convId.toString(), hits.single().conversationId)
        assertEquals(longNodeId.toString(), hits.single().nodeId)
        assertTrue(
            "Backfilled FTS chunks must include tail marker",
            env.ftsDb.textsForConversation(convId.toString()).any { tailMarker in it },
        )
    }

    @Test
    fun `clearBaselines cancels pending async FTS backfill and prevents stale writes`() = runBlocking {
        val env = newEnv()
        val convId = Uuid.random()
        val tailMarker = "CANCELLED_TAIL_777"
        val longBody = "history_".repeat(1_400) + tailMarker
        val longMsg = UIMessage.assistant(longBody)
        val longNodeId = Uuid.random()

        env.seedRawConversation(
            ConversationEntity(
                id = convId.toString(),
                assistantId = Uuid.random().toString(),
                title = "Cancel Backfill Chat",
                nodes = "[]",
                createAt = 1_000L,
                updateAt = 2_000L,
                chatSuggestions = "[]",
                isPinned = false,
                revision = 1L,
                generation = 0L,
            ),
            listOf(
                MessageNodeEntity(
                    id = longNodeId.toString(),
                    conversationId = convId.toString(),
                    nodeIndex = 0,
                    messages = JsonInstant.encodeToString(listOf(longMsg)),
                    selectIndex = 0,
                ),
            ),
        )
        env.ftsDb.seedLegacyUntaggedRow(
            conversationId = convId.toString(),
            nodeId = longNodeId.toString(),
            messageId = longMsg.id.toString(),
            text = longBody.substring(0, 10_000),
        )

        val backfillEntered = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        env.ftsDb.onLegacyBoundaryQuery = {
            backfillEntered.countDown()
            releaseWorker.await(5, TimeUnit.SECONDS)
        }

        assertNotNull(env.repo.getConversationById(convId))
        withContext(Dispatchers.IO) {
            assertTrue(backfillEntered.await(5, TimeUnit.SECONDS))
        }

        // Clearing baselines increments backfill epoch & cancels active worker
        env.repo.clearBaselines()
        releaseWorker.countDown()
        env.repo.awaitPendingBackfills()

        assertFalse(
            "Cancelled stale backfill must not write tail chunks",
            env.ftsDb.textsForConversation(convId.toString()).any { tailMarker in it },
        )
    }

    @Test
    fun `async FTS backfill exits silently when database is closed`() = runBlocking {
        val env = newEnv()
        val convId = Uuid.random()
        val tailMarker = "CLOSED_DB_TAIL_555"
        val longBody = "segment_".repeat(1_400) + tailMarker
        val longMsg = UIMessage.assistant(longBody)
        val longNodeId = Uuid.random()

        env.seedRawConversation(
            ConversationEntity(
                id = convId.toString(),
                assistantId = Uuid.random().toString(),
                title = "Closed DB Chat",
                nodes = "[]",
                createAt = 1_000L,
                updateAt = 2_000L,
                chatSuggestions = "[]",
                isPinned = false,
                revision = 1L,
                generation = 0L,
            ),
            listOf(
                MessageNodeEntity(
                    id = longNodeId.toString(),
                    conversationId = convId.toString(),
                    nodeIndex = 0,
                    messages = JsonInstant.encodeToString(listOf(longMsg)),
                    selectIndex = 0,
                ),
            ),
        )
        env.ftsDb.seedLegacyUntaggedRow(
            conversationId = convId.toString(),
            nodeId = longNodeId.toString(),
            messageId = longMsg.id.toString(),
            text = longBody.substring(0, 10_000),
        )

        val backfillEntered = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        env.ftsDb.onLegacyBoundaryQuery = {
            backfillEntered.countDown()
            releaseWorker.await(5, TimeUnit.SECONDS)
        }

        assertNotNull(env.repo.getConversationById(convId))
        withContext(Dispatchers.IO) {
            assertTrue(backfillEntered.await(5, TimeUnit.SECONDS))
        }

        // Simulate Room close before backfill enters write transaction -> must exit silently with zero writes
        env.dbOpen = false
        releaseWorker.countDown()
        env.repo.awaitPendingBackfills()

        assertFalse(
            "Backfill must abort silently once database.isOpen is false",
            env.ftsDb.textsForConversation(convId.toString()).any { tailMarker in it },
        )
    }

    private class TestEnvironment(val filesDir: File) {
        private val txPool = Executors.newCachedThreadPool()

        private val conversationsFlow = MutableStateFlow<Map<String, ConversationEntity>>(emptyMap())
        private val nodeRows = LinkedHashMap<String, MutableList<MessageNodeEntity>>()
        private val nodeRowIds = LinkedHashMap<String, Long>()
        private var nextNodeRowId = 0L
        private val favorites = LinkedHashMap<String, FavoriteEntity>()
        private val receipts = LinkedHashMap<String, OperationReceiptEntity>()
        @Volatile
        var dbOpen: Boolean = true
        val ftsDb = InMemoryFtsDatabase(
            isActiveConversation = { id ->
                synchronized(this) { conversationsFlow.value[id]?.let { it.deletedAt == null } == true }
            },
            hasNode = { convId, nodeId ->
                synchronized(this) { nodeRows[convId].orEmpty().any { it.id == nodeId } }
            },
            conversationMeta = { id ->
                synchronized(this) { conversationsFlow.value[id]?.let { it.title to it.updateAt } }
            },
        )

        var deleteByConversationCalls = 0
        val deletedNodeIds = mutableListOf<String>()
        val insertAllNodeIds = mutableListOf<String>()
        val positionAndSelectionUpdates = mutableListOf<Triple<String, Int, Int>>()
        var favoriteGetCalls = 0
        val favoriteDeletedRefKeys = mutableListOf<String>()
        var txBeginCount = 0
        @Volatile
        var onGetNodesPaged: ((String) -> Unit)? = null

        fun close() {
            txPool.shutdownNow()
        }

        private data class DbSnapshot(
            val conversations: Map<String, ConversationEntity>,
            val nodes: Map<String, List<MessageNodeEntity>>,
            val favorites: Map<String, FavoriteEntity>,
            val receipts: Map<String, OperationReceiptEntity>,
            val fts: InMemoryFtsDatabase.Snapshot,
        )

        fun resetCounters() {
            deleteByConversationCalls = 0
            deletedNodeIds.clear()
            insertAllNodeIds.clear()
            positionAndSelectionUpdates.clear()
            favoriteGetCalls = 0
            favoriteDeletedRefKeys.clear()
            txBeginCount = 0
            ftsDb.resetCounters()
        }

        fun seedRawConversation(entity: ConversationEntity, rows: List<MessageNodeEntity>) {
            synchronized(this) {
                conversationsFlow.value = conversationsFlow.value + (entity.id to entity)
                nodeRows[entity.id] = rows.toMutableList()
                for (row in rows) {
                    nodeRowIds.getOrPut(row.id) { ++nextNodeRowId }
                }
            }
        }

        fun putFavorite(refKey: String) {
            synchronized(this) {
                favorites[refKey] = FavoriteEntity(
                    id = Uuid.random().toString(),
                    type = FavoriteType.NODE.value,
                    refKey = refKey,
                    refJson = "{}",
                    snapshotJson = "{}",
                    createdAt = 1L,
                    updatedAt = 1L,
                )
            }
        }

        fun hasFavorite(refKey: String): Boolean = synchronized(this) { refKey in favorites }

        private fun takeSnapshot(): DbSnapshot = synchronized(this) {
            DbSnapshot(
                conversations = LinkedHashMap(conversationsFlow.value),
                nodes = nodeRows.mapValues { (_, list) -> list.toList() },
                favorites = LinkedHashMap(favorites),
                receipts = LinkedHashMap(receipts),
                fts = ftsDb.takeSnapshot(),
            )
        }

        private fun restoreSnapshot(snap: DbSnapshot) = synchronized(this) {
            conversationsFlow.value = snap.conversations
            nodeRows.clear()
            snap.nodes.forEach { (k, v) -> nodeRows[k] = v.toMutableList() }
            favorites.clear()
            favorites.putAll(snap.favorites)
            receipts.clear()
            receipts.putAll(snap.receipts)
            ftsDb.restoreSnapshot(snap.fts)
        }

        private val conversationComparator =
            compareByDescending<ConversationEntity> { it.isPinned }.thenByDescending { it.updateAt }

        private fun ConversationEntity.toLight(): LightConversationEntity = LightConversationEntity(
            id = id,
            assistantId = assistantId,
            title = title,
            isPinned = isPinned,
            createAt = createAt,
            updateAt = updateAt,
            folderId = folderId,
            characterId = characterId,
        )

        val conversationDao: ConversationDAO = Proxy.newProxyInstance(
            ConversationDAO::class.java.classLoader,
            arrayOf(ConversationDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getConversationById" -> synchronized(this) {
                    val id = args!![0] as String
                    conversationsFlow.value[id]?.takeIf { it.deletedAt == null }
                }
                "getConversationByIdIncludingDeleted" -> synchronized(this) {
                    val id = args!![0] as String
                    conversationsFlow.value[id]
                }
                "insert" -> synchronized(this) {
                    val entity = args!![0] as ConversationEntity
                    conversationsFlow.value = conversationsFlow.value + (entity.id to entity)
                    Unit
                }
                "updateCas" -> synchronized(this) {
                    val id = args!![0] as String
                    val expectedRev = args[1] as Long
                    val expectedGen = args[2] as Long
                    val current = conversationsFlow.value[id]
                    if (current == null || current.deletedAt != null ||
                        current.revision != expectedRev || current.generation != expectedGen
                    ) {
                        0
                    } else {
                        val updated = current.copy(
                            assistantId = args[3] as String,
                            title = args[4] as String,
                            nodes = args[5] as String,
                            createAt = args[6] as Long,
                            updateAt = args[7] as Long,
                            chatSuggestions = args[8] as String,
                            isPinned = args[9] as Boolean,
                            customSystemPrompt = args[10] as String,
                            modeInjectionIds = args[11] as String,
                            lorebookIds = args[12] as String,
                            diceIds = args[13] as String,
                            workspaceCwd = args[14] as String,
                            workspaceCwdScoped = args[15] as Boolean,
                            folderId = args[16] as String,
                            tavernMetadata = args[17] as String,
                            characterId = args[18] as String,
                            cliSession = args[19] as String,
                            compression = args[20] as String,
                            collaborationOverride = args[21] as String?,
                            revision = current.revision + 1,
                        )
                        conversationsFlow.value = conversationsFlow.value + (id to updated)
                        1
                    }
                }
                "updateTitle" -> synchronized(this) {
                    val id = args!![0] as String
                    val title = args[1] as String
                    val cur = conversationsFlow.value[id]
                    if (cur != null && cur.deletedAt == null) {
                        conversationsFlow.value = conversationsFlow.value + (id to cur.copy(title = title, revision = cur.revision + 1))
                    }
                    Unit
                }
                "markDeletedCas" -> synchronized(this) {
                    val id = args!![0] as String
                    val expectedRev = args[1] as Long
                    val expectedGen = args[2] as Long
                    val deletedAt = args[3] as Long
                    val cur = conversationsFlow.value[id]
                    if (cur != null && cur.deletedAt == null && cur.revision == expectedRev && cur.generation == expectedGen) {
                        conversationsFlow.value = conversationsFlow.value + (
                            id to cur.copy(
                                deletedAt = deletedAt,
                                generation = cur.generation + 1,
                                revision = cur.revision + 1,
                            )
                        )
                        1
                    } else {
                        0
                    }
                }
                "restoreDeletedCas" -> synchronized(this) {
                    val id = args!![0] as String
                    val expectedGen = args[1] as Long
                    val cur = conversationsFlow.value[id]
                    if (cur != null && cur.deletedAt != null && cur.generation == expectedGen) {
                        conversationsFlow.value = conversationsFlow.value + (
                            id to cur.copy(
                                deletedAt = null,
                                generation = cur.generation + 1,
                                revision = cur.revision + 1,
                            )
                        )
                        1
                    } else {
                        0
                    }
                }
                "delete" -> synchronized(this) {
                    val entity = args!![0] as ConversationEntity
                    conversationsFlow.value = conversationsFlow.value - entity.id
                    nodeRows.remove(entity.id)
                    Unit
                }
                "hasExpiredDeletedConversations" -> synchronized(this) {
                    val cutoff = args!![0] as Long
                    conversationsFlow.value.values.any { it.deletedAt != null && it.deletedAt < cutoff }
                }
                "getExpiredDeletedConversationIds" -> synchronized(this) {
                    val cutoff = args!![0] as Long
                    conversationsFlow.value.values
                        .filter { it.deletedAt != null && it.deletedAt < cutoff }
                        .map { it.id }
                }
                "hasOrphanNodeFavorites" -> synchronized(this) {
                    favorites.values.any { fav ->
                        fav.type == FavoriteType.NODE.value && !nodeExistsForRefKey(fav.refKey)
                    }
                }
                "purgeDeletedBefore" -> synchronized(this) {
                    val cutoff = args!![0] as Long
                    val toPurge = conversationsFlow.value.values
                        .filter { it.deletedAt != null && it.deletedAt < cutoff }
                        .map { it.id }
                    conversationsFlow.value = conversationsFlow.value - toPurge.toSet()
                    toPurge.forEach { nodeRows.remove(it) }
                    toPurge.size
                }
                "getAllIds" -> synchronized(this) {
                    conversationsFlow.value.values.filter { it.deletedAt == null }.map { it.id }
                }
                "getFirstConversationIdOfAssistant" -> synchronized(this) {
                    val assistantId = args!![0] as String
                    conversationsFlow.value.values
                        .filter { it.assistantId == assistantId && it.deletedAt == null }
                        .sortedWith(conversationComparator)
                        .firstOrNull()
                        ?.id
                }
                "getConversationsOfAssistant" -> {
                    val assistantId = args!![0] as String
                    conversationsFlow.map { map ->
                        map.values
                            .filter { it.assistantId == assistantId && it.deletedAt == null }
                            .sortedWith(conversationComparator)
                            .map { it.toLight() }
                    }
                }
                "getPinnedConversations" -> {
                    conversationsFlow.map { map ->
                        map.values
                            .filter { it.isPinned && it.deletedAt == null }
                            .sortedByDescending { it.updateAt }
                            .map { it.toLight() }
                    }
                }
                "observeConversationInvalidationRows" -> {
                    val assistantId = args!![0] as String
                    conversationsFlow.map { map ->
                        map.values
                            .filter { it.assistantId == assistantId && it.deletedAt == null }
                            .sortedWith(conversationComparator)
                            .map { ConversationInvalidationRow(it.id, it.updateAt, it.folderId) }
                    }
                }
                "getLightConversationsByIds" -> synchronized(this) {
                    @Suppress("UNCHECKED_CAST")
                    val ids = (args!![0] as List<String>).toSet()
                    conversationsFlow.value.values
                        .filter { it.id in ids && it.deletedAt == null }
                        .map { it.toLight() }
                }
                else -> error("Unexpected ConversationDAO.${method.name}")
            }
        } as ConversationDAO

        private fun keyedNodesLocked(convId: String): List<MessageNodeDAO.KeyedMessageNode> =
            nodeRows[convId].orEmpty()
                .map { entity ->
                    MessageNodeDAO.KeyedMessageNode(
                        key = MessageNodeDAO.NodeCursorKey(
                            nodeIndex = entity.nodeIndex.toLong(),
                            rowId = nodeRowIds.getOrPut(entity.id) { ++nextNodeRowId },
                        ),
                        entity = entity,
                    )
                }
                .sortedWith(compareBy<MessageNodeDAO.KeyedMessageNode>({ it.key.nodeIndex }, { it.key.rowId }))

        val messageNodeDao: MessageNodeDAO = Proxy.newProxyInstance(
            MessageNodeDAO::class.java.classLoader,
            arrayOf(MessageNodeDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "insertAll", "upsertChangedNodes" -> synchronized(this) {
                    @Suppress("UNCHECKED_CAST")
                    val incoming = args!![0] as List<MessageNodeEntity>
                    for (entity in incoming) {
                        insertAllNodeIds += entity.id
                        nodeRowIds.getOrPut(entity.id) { ++nextNodeRowId }
                        val list = nodeRows.getOrPut(entity.conversationId) { mutableListOf() }
                        val idx = list.indexOfFirst { it.id == entity.id }
                        if (idx >= 0) list[idx] = entity else list.add(entity)
                    }
                    Unit
                }
                "deleteByConversation" -> synchronized(this) {
                    deleteByConversationCalls++
                    val convId = args!![0] as String
                    nodeRows.remove(convId)
                    Unit
                }
                "deleteByIds" -> synchronized(this) {
                    val convId = args!![0] as String
                    @Suppress("UNCHECKED_CAST")
                    val ids = args[1] as List<String>
                    deletedNodeIds += ids
                    val idSet = ids.toSet()
                    nodeRows[convId]?.removeAll { it.id in idSet }
                    Unit
                }
                "updateSelectIndex" -> synchronized(this) {
                    val convId = args!![0] as String
                    val nodeId = args[1] as String
                    val selectIdx = args[2] as Int
                    val list = nodeRows[convId]
                    if (list != null) {
                        val idx = list.indexOfFirst { it.id == nodeId }
                        if (idx >= 0) list[idx] = list[idx].copy(selectIndex = selectIdx)
                    }
                    Unit
                }
                "updatePositionAndSelection" -> synchronized(this) {
                    val convId = args!![0] as String
                    val nodeId = args[1] as String
                    val nodeIdx = args[2] as Int
                    val selectIdx = args[3] as Int
                    positionAndSelectionUpdates += Triple(nodeId, nodeIdx, selectIdx)
                    val list = nodeRows[convId]
                    if (list != null) {
                        val idx = list.indexOfFirst { it.id == nodeId }
                        if (idx >= 0) {
                            list[idx] = list[idx].copy(nodeIndex = nodeIdx, selectIndex = selectIdx)
                        }
                    }
                    Unit
                }
                "getNodesOfConversationPaged" -> {
                    val convId = args!![0] as String
                    val limit = args[1] as Int
                    val offset = args[2] as Int
                    val snapshot = synchronized(this) {
                        keyedNodesLocked(convId).map { it.entity }.drop(offset).take(limit)
                    }
                    onGetNodesPaged?.invoke(convId)
                    snapshot
                }
                "getOriginalNodesFirstPage", "getActiveNodesFirstPage" -> {
                    val convId = args!![0] as String
                    val limit = args[1] as Int
                    val snapshot = synchronized(this) {
                        keyedNodesLocked(convId).take(limit)
                    }
                    onGetNodesPaged?.invoke(convId)
                    snapshot
                }
                "getOriginalNodesAfter", "getActiveNodesAfter" -> synchronized(this) {
                    val convId = args!![0] as String
                    val lastIdx = args[1] as Long
                    val lastRowId = args[2] as Long
                    val limit = args[3] as Int
                    keyedNodesLocked(convId)
                        .filter { it.key.nodeIndex > lastIdx || (it.key.nodeIndex == lastIdx && it.key.rowId > lastRowId) }
                        .take(limit)
                }
                "getOriginalNodeKeysFirstPage", "getActiveNodeKeysFirstPage" -> synchronized(this) {
                    val convId = args!![0] as String
                    val limit = args[1] as Int
                    keyedNodesLocked(convId).take(limit).map { it.key }
                }
                "getOriginalNodeKeysAfter", "getActiveNodeKeysAfter" -> synchronized(this) {
                    val convId = args!![0] as String
                    val lastIdx = args[1] as Long
                    val lastRowId = args[2] as Long
                    val limit = args[3] as Int
                    keyedNodesLocked(convId)
                        .filter { it.key.nodeIndex > lastIdx || (it.key.nodeIndex == lastIdx && it.key.rowId > lastRowId) }
                        .take(limit)
                        .map { it.key }
                }
                "getOriginalNodeByKey", "getActiveNodeByKey" -> synchronized(this) {
                    val convId = args!![0] as String
                    val nodeIndex = args[1] as Long
                    val rowId = args[2] as Long
                    keyedNodesLocked(convId).firstOrNull { it.key.nodeIndex == nodeIndex && it.key.rowId == rowId }
                }
                "countOriginalNodes", "countActiveNodes" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String).size
                }
                "getOriginalNodeKeyAtOffset", "getActiveNodeKeyAtOffset" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String).getOrNull(args[1] as Int)?.key
                }
                "getNodeIdsOfConversationPaged" -> synchronized(this) {
                    val convId = args!![0] as String
                    val limit = args[1] as Int
                    val offset = args[2] as Int
                    nodeRows[convId].orEmpty().sortedBy { it.nodeIndex }.drop(offset).take(limit).map { it.id }
                }
                "getNodeById" -> synchronized(this) {
                    val convId = args!![0] as String
                    val nodeId = args[1] as String
                    nodeRows[convId]?.firstOrNull { it.id == nodeId }
                }
                "getSubagentReferencingMessages" -> synchronized(this) {
                    @Suppress("UNCHECKED_CAST")
                    val convIds = (args!![0] as List<String>).toSet()
                    convIds.flatMap { cid ->
                        nodeRows[cid].orEmpty()
                            .filter { it.messages.contains("/subagent_runs/") }
                            .map { it.messages }
                    }
                }
                "hasRawFileReference" -> synchronized(this) {
                    val needle = args!![0] as String
                    val activeConvIds = conversationsFlow.value.values
                        .filter { it.deletedAt == null }
                        .mapTo(HashSet()) { it.id }
                    activeConvIds.any { cid ->
                        nodeRows[cid].orEmpty().any { it.messages.contains(needle) }
                    }
                }
                else -> error("Unexpected MessageNodeDAO.${method.name}")
            }
        } as MessageNodeDAO

        private fun nodeExistsForRefKey(refKey: String): Boolean {
            if (!refKey.startsWith("node:") || refKey.length < 43) return false
            val convId = refKey.substring(5, 41)
            val nodeId = refKey.substring(42)
            return nodeRows[convId].orEmpty().any { it.id == nodeId }
        }

        val favoriteDao: FavoriteDAO = Proxy.newProxyInstance(
            FavoriteDAO::class.java.classLoader,
            arrayOf(FavoriteDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getFavoriteNodeIdsOfConversation" -> synchronized(this) {
                    favoriteGetCalls++
                    val convId = args!![0] as String
                    val prefix = "node:$convId:"
                    favorites.keys
                        .filter { it.startsWith(prefix) }
                        .map { it.removePrefix(prefix) }
                }
                "deleteByRefKeys" -> synchronized(this) {
                    @Suppress("UNCHECKED_CAST")
                    val keys = args!![0] as List<String>
                    favoriteDeletedRefKeys += keys
                    var count = 0
                    keys.forEach { if (favorites.remove(it) != null) count++ }
                    count
                }
                "deleteOrphanNodeFavorites" -> synchronized(this) {
                    val orphans = favorites.values
                        .filter { it.type == FavoriteType.NODE.value && !nodeExistsForRefKey(it.refKey) }
                        .map { it.refKey }
                    orphans.forEach { favorites.remove(it) }
                    orphans.size
                }
                else -> error("Unexpected FavoriteDAO.${method.name}")
            }
        } as FavoriteDAO

        private class TxFrame {
            var depth = 0
            var succeeded = false
            var snapshot: DbSnapshot? = null
        }

        private val txFrame = ThreadLocal.withInitial { TxFrame() }

        val purgedWork = mutableListOf<String>()
        val database: AppDatabase = object : AppDatabase() {
            override val transactionExecutor: Executor get() = txPool

            @Suppress("OVERRIDE_DEPRECATION")
            override fun beginTransaction() {
                val frame = txFrame.get()
                if (frame.depth == 0) {
                    synchronized(this@TestEnvironment) { txBeginCount++ }
                    frame.succeeded = false
                    frame.snapshot = takeSnapshot()
                }
                frame.depth++
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun setTransactionSuccessful() {
                val frame = txFrame.get()
                if (frame.depth == 1) {
                    frame.succeeded = true
                }
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun endTransaction() {
                val frame = txFrame.get()
                frame.depth--
                if (frame.depth == 0) {
                    val snap = frame.snapshot
                    frame.snapshot = null
                    if (!frame.succeeded && snap != null) {
                        restoreSnapshot(snap)
                    }
                }
            }

            override fun inTransaction(): Boolean = txFrame.get().depth > 0
            override val isOpen: Boolean get() = dbOpen
            override fun clearAllTables() = Unit
            override fun createInvalidationTracker(): InvalidationTracker =
                InvalidationTracker(this, emptyMap(), emptyMap(), "conversationentity")
            override val openHelper: SupportSQLiteOpenHelper = ftsDb.openHelper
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
            override fun workspaceSandboxConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceSandboxConfigDAO = error("unused")
            override fun subagentPresetLibraryDao() = error("unused")
            override fun folderDao() = error("unused")
            override fun operationReceiptDao(): OperationReceiptDAO = Proxy.newProxyInstance(
                OperationReceiptDAO::class.java.classLoader,
                arrayOf(OperationReceiptDAO::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "upsert", "insert" -> synchronized(this@TestEnvironment) {
                        val receipt = args!![0] as OperationReceiptEntity
                        receipts[receipt.operationId] = receipt
                        Unit
                    }
                    "get" -> synchronized(this@TestEnvironment) {
                        receipts[args!![0] as String]
                    }
                    "delete" -> synchronized(this@TestEnvironment) {
                        if (receipts.remove(args!![0] as String) != null) 1 else 0
                    }
                    "deleteByIds" -> synchronized(this@TestEnvironment) {
                        @Suppress("UNCHECKED_CAST")
                        val ids = args!![0] as List<String>
                        var removed = 0
                        ids.forEach { if (receipts.remove(it) != null) removed++ }
                        removed
                    }
                    "pendingSearchIndexes" -> synchronized(this@TestEnvironment) {
                        receipts.values
                            .filter { it.domain == "AGY_SEARCH" && it.phase == "PENDING" }
                            .map { it.objectKey }
                    }
                    "listByObject" -> synchronized(this@TestEnvironment) {
                        val key = args!![0] as String
                        receipts.values.filter { it.objectKey == key }
                    }
                    else -> Unit
                }
            } as OperationReceiptDAO
            override fun attachmentRetentionDao(): AttachmentRetentionDAO = Proxy.newProxyInstance(
                AttachmentRetentionDAO::class.java.classLoader,
                arrayOf(AttachmentRetentionDAO::class.java),
            ) { _, _, _ -> emptyList<Any>() } as AttachmentRetentionDAO
            override fun translationHistoryDao() = error("unused")
            override fun mediaCreationDao() = error("unused")
            override fun characterDao() = error("unused")
            override fun usageRecordDao() = error("unused")
            override fun lanSyncDao() = error("unused")
            override fun boardDao() = error("unused")
            override fun codexDialogDao(): me.rerere.rikkihub.data.codex.CodexDialogDao = error("unused")
            override fun boardStewardDao() = error("unused")
            override fun workDao(): WorkDAO = Proxy.newProxyInstance(
                WorkDAO::class.java.classLoader, arrayOf(WorkDAO::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "deleteTasks" -> { purgedWork += args!![0] as String; Unit }
                    "clearReferences" -> Unit
                    "ownedVersions", "unfinished" -> emptyList<Any>()
                    else -> error("Unexpected WorkDAO.${method.name}")
                }
            } as WorkDAO
            override fun distillDao() = error("unused")
        }

        val repo: ConversationRepository by lazy {
            val context = object : ContextWrapper(null) {
                override fun getFilesDir(): File = this@TestEnvironment.filesDir
            }
            val noopManagedDao = Proxy.newProxyInstance(
                ManagedFileDAO::class.java.classLoader,
                arrayOf(ManagedFileDAO::class.java),
            ) { _, _, _ -> emptyList<ManagedFileEntity>() } as ManagedFileDAO
            val filesManager = FilesManager(context, FilesRepository(noopManagedDao), AppScope())
            ConversationRepository(
                conversationDAO = conversationDao,
                messageNodeDAO = messageNodeDao,
                favoriteDAO = favoriteDao,
                database = database,
                filesManager = filesManager,
                messageFtsManager = MessageFtsManager(database),
            )
        }
    }

    private class InMemoryFtsDatabase(
        private val isActiveConversation: (String) -> Boolean = { true },
        private val hasNode: (String, String) -> Boolean = { _, _ -> true },
        private val conversationMeta: (String) -> Pair<String, Long>? = { "" to 0L },
    ) {
        data class FtsRow(
            val rowid: Long,
            val text: String,
            val nodeId: String,
            val messageId: String,
            val conversationId: String,
            val updateAt: String? = null,
        )

        data class Snapshot(
            val ftsRows: Map<Long, FtsRow>,
            val rowIdOwners: Map<Long, String>,
        )

        val ftsRows = LinkedHashMap<Long, FtsRow>()
        val rowIdOwners = LinkedHashMap<Long, String>()

        @Volatile
        var onLegacyBoundaryQuery: (() -> Unit)? = null

        var selectQueryCount = 0
            private set
        var insertCount = 0
            private set
        var deleteCount = 0
            private set

        @Synchronized
        fun seedLegacyUntaggedRow(
            conversationId: String,
            nodeId: String,
            messageId: String,
            text: String,
        ) {
            val nextRowId = (ftsRows.keys.maxOrNull() ?: 0L) + 1L
            ftsRows[nextRowId] = FtsRow(
                rowid = nextRowId,
                text = text,
                nodeId = nodeId,
                messageId = messageId,
                conversationId = conversationId,
                updateAt = "1700000000000",
            )
            rowIdOwners[nextRowId] = conversationId
        }

        fun resetCounters() {
            selectQueryCount = 0
            insertCount = 0
            deleteCount = 0
        }

        @Synchronized
        fun takeSnapshot(): Snapshot = Snapshot(
            ftsRows = LinkedHashMap(ftsRows),
            rowIdOwners = LinkedHashMap(rowIdOwners),
        )

        @Synchronized
        fun restoreSnapshot(snap: Snapshot) {
            ftsRows.clear()
            ftsRows.putAll(snap.ftsRows)
            rowIdOwners.clear()
            rowIdOwners.putAll(snap.rowIdOwners)
        }

        @Synchronized
        fun textsForConversation(conversationId: String): Set<String> =
            rowIdOwners.entries
                .filter { it.value == conversationId }
                .mapNotNullTo(LinkedHashSet()) { ftsRows[it.key]?.text }

        private val sqliteDb: SupportSQLiteDatabase = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            when (method.name) {
                "query" -> {
                    val sql = args!![0] as String
                    val bindArgs = if (args.size > 1 && args[1] is Array<*>) args[1] as Array<*> else emptyArray<Any?>()
                    if (sql.contains("SELECT f.node_id, f.message_id, f.update_at,")) {
                        onLegacyBoundaryQuery?.invoke()
                    }
                    synchronized(this) {
                        selectQueryCount++
                        when {
                            sql.startsWith("SELECT 1 FROM message_fts_rowid WHERE conversation_id = ?") -> {
                                val convId = bindArgs[0] as String
                                val exists = rowIdOwners.values.any { it == convId }
                                buildExistsCursor(exists)
                            }
                            sql.contains("SELECT r.fts_rowid, f.rowid, f.node_id, f.message_id, f.text, f.update_at, f.conversation_id") -> {
                                val convId = bindArgs[0] as String
                                val joined = rowIdOwners.entries
                                    .filter { it.value == convId }
                                    .map { it.key to ftsRows[it.key] }
                                buildJoinedBaselineCursor(joined)
                            }
                            sql.contains("SELECT r.fts_rowid, f.rowid, f.conversation_id") -> {
                                val convId = bindArgs[0] as String
                                val joined = rowIdOwners.entries
                                    .filter { it.value == convId }
                                    .map { it.key to ftsRows[it.key] }
                                buildJoinedOwnerCursor(joined)
                            }
                            sql.contains("SELECT f.node_id, f.message_id, f.update_at,") -> {
                                val convId = bindArgs[0] as String
                                val candidateNodes = bindArgs.drop(2).mapTo(HashSet()) { it as String }
                                val matched = rowIdOwners.entries
                                    .filter { it.value == convId }
                                    .mapNotNull { ftsRows[it.key] }
                                    .filter { it.conversationId == convId && it.nodeId in candidateNodes }
                                buildLegacyBoundaryCursor(matched)
                            }
                            sql.contains("WITH ranked AS") -> {
                                val queryText = (bindArgs[0] as String).trim()
                                val matched = ftsRows.values.filter { row ->
                                    isActiveConversation(row.conversationId) &&
                                        hasNode(row.conversationId, row.nodeId) &&
                                        row.text.contains(queryText, ignoreCase = true)
                                }
                                buildSearchCursor(matched)
                            }
                            sql.contains("FROM message_fts_rowid") -> {
                                val convId = bindArgs[0] as String
                                val resultRows = rowIdOwners.entries
                                    .filter { it.value == convId }
                                    .mapNotNull { ftsRows[it.key] }
                                buildCursor(resultRows)
                            }
                            else -> buildCursor(emptyList())
                        }
                    }
                }
                "compileStatement" -> {
                    val sql = args!![0] as String
                    buildStatement(sql)
                }
                "execSQL" -> synchronized(this) {
                    val sql = args!![0] as String
                    val bindArgs = if (args.size > 1 && args[1] is Array<*>) args[1] as Array<*> else emptyArray<Any?>()
                    when {
                        sql.startsWith("DELETE FROM message_fts WHERE rowid IN (SELECT fts_rowid FROM message_fts_rowid") -> {
                            val convId = bindArgs[0] as String
                            val ownerCheck = if (bindArgs.size >= 2) bindArgs[1] as String else null
                            rowIdOwners.entries
                                .filter { it.value == convId }
                                .forEach { entry ->
                                    val row = ftsRows[entry.key]
                                    if (row != null && (ownerCheck == null || row.conversationId == ownerCheck)) {
                                        ftsRows.remove(entry.key)
                                    }
                                }
                        }
                        sql.startsWith("UPDATE message_fts_rowid") &&
                            sql.contains("SET conversation_id = (SELECT f.conversation_id FROM message_fts") -> {
                            val convId = bindArgs[0] as String
                            val toFix = rowIdOwners.entries
                                .filter { it.value == convId }
                                .mapNotNull { entry ->
                                    val actual = ftsRows[entry.key]?.conversationId
                                    if (actual != null && actual != convId) entry.key to actual else null
                                }
                            for ((rowid, actual) in toFix) {
                                rowIdOwners[rowid] = actual
                            }
                        }
                        sql.startsWith("DELETE FROM message_fts_rowid WHERE conversation_id =") -> {
                            val convId = bindArgs[0] as String
                            val toRemove = rowIdOwners.filterValues { it == convId }.keys.toList()
                            toRemove.forEach { rowIdOwners.remove(it) }
                        }
                        sql.startsWith("DELETE FROM message_fts_rowid") &&
                            sql.contains("NOT EXISTS (SELECT 1 FROM message_fts") -> {
                            val dangling = rowIdOwners.keys.filter { it !in ftsRows }
                            dangling.forEach { rowIdOwners.remove(it) }
                        }
                        sql.startsWith("INSERT OR REPLACE INTO message_fts_rowid(fts_rowid, conversation_id)") &&
                            sql.contains("FROM message_fts f") -> {
                            for ((rowid, row) in ftsRows) {
                                if (rowIdOwners[rowid] != row.conversationId) {
                                    rowIdOwners[rowid] = row.conversationId
                                }
                            }
                        }
                        sql.startsWith("DELETE FROM message_fts") &&
                            sql.contains("FROM message_fts f") -> {
                            val orphans = ftsRows.entries
                                .filter { (_, row) ->
                                    !isActiveConversation(row.conversationId) || !hasNode(row.conversationId, row.nodeId)
                                }
                                .map { it.key }
                            orphans.forEach { ftsRows.remove(it) }
                        }
                        sql == "DELETE FROM message_fts" -> ftsRows.clear()
                        sql == "DELETE FROM message_fts_rowid" -> rowIdOwners.clear()
                        else -> error("Unexpected execSQL: $sql")
                    }
                    Unit
                }
                else -> null
            }
        } as SupportSQLiteDatabase

        val openHelper: SupportSQLiteOpenHelper = object : SupportSQLiteOpenHelper {
            override val databaseName: String = "in-memory-fts"
            override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
            override val writableDatabase: SupportSQLiteDatabase = sqliteDb
            override val readableDatabase: SupportSQLiteDatabase = sqliteDb
            override fun close() = Unit
        }

        private fun buildStatement(sql: String): SupportSQLiteStatement {
            val strings = HashMap<Int, String>()
            val longs = HashMap<Int, Long>()
            return Proxy.newProxyInstance(
                SupportSQLiteStatement::class.java.classLoader,
                arrayOf(SupportSQLiteStatement::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "bindString" -> {
                        strings[args!![0] as Int] = args[1] as String
                        Unit
                    }
                    "bindLong" -> {
                        longs[args!![0] as Int] = args[1] as Long
                        Unit
                    }
                    "clearBindings", "close" -> Unit
                    "executeInsert" -> synchronized(this) {
                        when {
                            sql.startsWith("INSERT INTO message_fts(") -> {
                                insertCount++
                                // Reproduce real FTS5 non-AUTOINCREMENT rowid allocation & reuse
                                val nextRowId = (ftsRows.keys.maxOrNull() ?: 0L) + 1L
                                ftsRows[nextRowId] = FtsRow(
                                    rowid = nextRowId,
                                    text = strings[1]!!,
                                    nodeId = strings[2]!!,
                                    messageId = strings[3]!!,
                                    conversationId = strings[4]!!,
                                    updateAt = strings[5],
                                )
                                nextRowId
                            }
                            sql.startsWith("INSERT OR REPLACE INTO message_fts_rowid(") -> {
                                val rowId = longs[1]!!
                                rowIdOwners[rowId] = strings[2]!!
                                rowId
                            }
                            else -> error("Unexpected executeInsert SQL: $sql")
                        }
                    }
                    "executeUpdateDelete" -> synchronized(this) {
                        when (sql) {
                            "DELETE FROM message_fts WHERE rowid = ? AND conversation_id = ?" -> {
                                deleteCount++
                                val rowid = longs[1]!!
                                val owner = strings[2]!!
                                val existing = ftsRows[rowid]
                                if (existing != null && existing.conversationId == owner) {
                                    ftsRows.remove(rowid)
                                    1
                                } else {
                                    0
                                }
                            }
                            "DELETE FROM message_fts WHERE rowid = ?" -> {
                                deleteCount++
                                if (ftsRows.remove(longs[1]!!) != null) 1 else 0
                            }
                            "DELETE FROM message_fts_rowid WHERE fts_rowid = ? AND conversation_id = ?" -> {
                                val rowid = longs[1]!!
                                val owner = strings[2]!!
                                if (rowIdOwners[rowid] == owner) {
                                    rowIdOwners.remove(rowid)
                                    1
                                } else {
                                    0
                                }
                            }
                            "DELETE FROM message_fts_rowid WHERE fts_rowid = ?" -> {
                                if (rowIdOwners.remove(longs[1]!!) != null) 1 else 0
                            }
                            "UPDATE message_fts_rowid SET conversation_id = ? WHERE fts_rowid = ? AND conversation_id = ?" -> {
                                val actualOwner = strings[1]!!
                                val rowid = longs[2]!!
                                val oldOwner = strings[3]!!
                                if (rowIdOwners[rowid] == oldOwner) {
                                    rowIdOwners[rowid] = actualOwner
                                    1
                                } else {
                                    0
                                }
                            }
                            else -> error("Unexpected executeUpdateDelete SQL: $sql")
                        }
                    }
                    else -> null
                }
            } as SupportSQLiteStatement
        }

        private fun buildExistsCursor(exists: Boolean): Cursor {
            var pos = -1
            return Proxy.newProxyInstance(
                Cursor::class.java.classLoader,
                arrayOf(Cursor::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "moveToFirst" -> {
                        pos = 0
                        exists
                    }
                    "moveToNext" -> {
                        pos++
                        exists && pos == 0
                    }
                    "getInt" -> 1
                    "close" -> Unit
                    else -> null
                }
            } as Cursor
        }

        private fun buildJoinedBaselineCursor(rows: List<Pair<Long, FtsRow?>>): Cursor {
            var pos = -1
            return Proxy.newProxyInstance(
                Cursor::class.java.classLoader,
                arrayOf(Cursor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "moveToNext" -> {
                        pos++
                        pos < rows.size
                    }
                    "moveToFirst" -> {
                        pos = 0
                        rows.isNotEmpty()
                    }
                    "isNull" -> {
                        val row = rows[pos].second
                        when (args!![0] as Int) {
                            1, 6 -> row == null
                            5 -> row?.updateAt == null
                            else -> false
                        }
                    }
                    "getLong" -> when (args!![0] as Int) {
                        0 -> rows[pos].first
                        1 -> rows[pos].second!!.rowid
                        else -> error("Unexpected column index")
                    }
                    "getString" -> {
                        val row = rows[pos].second!!
                        when (args!![0] as Int) {
                            2 -> row.nodeId
                            3 -> row.messageId
                            4 -> row.text
                            5 -> row.updateAt
                            6 -> row.conversationId
                            else -> error("Unexpected column index")
                        }
                    }
                    "close" -> Unit
                    else -> null
                }
            } as Cursor
        }

        private fun buildJoinedOwnerCursor(rows: List<Pair<Long, FtsRow?>>): Cursor {
            var pos = -1
            return Proxy.newProxyInstance(
                Cursor::class.java.classLoader,
                arrayOf(Cursor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "moveToNext" -> {
                        pos++
                        pos < rows.size
                    }
                    "moveToFirst" -> {
                        pos = 0
                        rows.isNotEmpty()
                    }
                    "isNull" -> {
                        val row = rows[pos].second
                        when (args!![0] as Int) {
                            1, 2 -> row == null
                            else -> false
                        }
                    }
                    "getLong" -> when (args!![0] as Int) {
                        0 -> rows[pos].first
                        1 -> rows[pos].second!!.rowid
                        else -> error("Unexpected column index")
                    }
                    "getString" -> {
                        check(args!![0] as Int == 2)
                        rows[pos].second!!.conversationId
                    }
                    "close" -> Unit
                    else -> null
                }
            } as Cursor
        }

        private fun isTaggedChunkMeta(raw: String?): Boolean {
            if (raw == null || !raw.startsWith("fts_chunk:v1:") || raw.length > 22) return false
            val suffix = raw.substring("fts_chunk:v1:".length)
            return suffix.isNotEmpty() && suffix.all { it in '0'..'9' }
        }

        private fun buildLegacyBoundaryCursor(rows: List<FtsRow>): Cursor {
            var pos = -1
            return Proxy.newProxyInstance(
                Cursor::class.java.classLoader,
                arrayOf(Cursor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "moveToNext" -> {
                        pos++
                        pos < rows.size
                    }
                    "moveToFirst" -> {
                        pos = 0
                        rows.isNotEmpty()
                    }
                    "isNull" -> when (args!![0] as Int) {
                        2 -> rows[pos].updateAt == null
                        3 -> isTaggedChunkMeta(rows[pos].updateAt)
                        else -> false
                    }
                    "getString" -> when (args!![0] as Int) {
                        0 -> rows[pos].nodeId
                        1 -> rows[pos].messageId
                        2 -> rows[pos].updateAt
                        3 -> if (isTaggedChunkMeta(rows[pos].updateAt)) null else rows[pos].text
                        else -> error("Unexpected column index")
                    }
                    "close" -> Unit
                    else -> null
                }
            } as Cursor
        }

        private fun buildSearchCursor(rows: List<FtsRow>): Cursor {
            var pos = -1
            return Proxy.newProxyInstance(
                Cursor::class.java.classLoader,
                arrayOf(Cursor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "moveToNext" -> {
                        pos++
                        pos < rows.size
                    }
                    "moveToFirst" -> {
                        pos = 0
                        rows.isNotEmpty()
                    }
                    "isNull" -> when (args!![0] as Int) {
                        7 -> rows[pos].updateAt == null
                        else -> false
                    }
                    "getLong" -> {
                        check(args!![0] as Int == 4)
                        conversationMeta(rows[pos].conversationId)?.second ?: 0L
                    }
                    "getString" -> {
                        val row = rows[pos]
                        when (args!![0] as Int) {
                            0 -> row.nodeId
                            1 -> row.messageId
                            2 -> row.conversationId
                            3 -> conversationMeta(row.conversationId)?.first ?: ""
                            5 -> row.text.take(60)
                            6 -> row.text
                            7 -> row.updateAt
                            else -> error("Unexpected search cursor column index")
                        }
                    }
                    "close" -> Unit
                    else -> null
                }
            } as Cursor
        }

        private fun buildCursor(rows: List<FtsRow>): Cursor {
            var pos = -1
            return Proxy.newProxyInstance(
                Cursor::class.java.classLoader,
                arrayOf(Cursor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "moveToNext" -> {
                        pos++
                        pos < rows.size
                    }
                    "moveToFirst" -> {
                        pos = 0
                        rows.isNotEmpty()
                    }
                    "getLong" -> {
                        val col = args!![0] as Int
                        check(col == 0)
                        rows[pos].rowid
                    }
                    "getString" -> {
                        when (args!![0] as Int) {
                            1 -> rows[pos].nodeId
                            2 -> rows[pos].messageId
                            3 -> rows[pos].text
                            else -> error("Unexpected column index")
                        }
                    }
                    "close" -> Unit
                    else -> null
                }
            } as Cursor
        }
    }
}

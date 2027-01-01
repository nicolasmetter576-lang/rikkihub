package me.rerere.rikkihub.data.repository

import android.content.ContextWrapper
import android.database.sqlite.SQLiteBlobTooBigException
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.FavoriteDAO
import me.rerere.rikkihub.data.db.dao.ManagedFileDAO
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.entity.ConversationEntity
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import me.rerere.rikkihub.data.db.entity.MessageNodeEntity
import me.rerere.ai.ui.MessageNodeJson
import me.rerere.ai.ui.decodeStoredMessages
import me.rerere.ai.ui.encodeStoredMessages
import me.rerere.rikkihub.data.db.fts.MessageFtsManager
import me.rerere.rikkihub.data.db.fts.extractFtsText
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.Executor
import kotlin.random.Random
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
    fun `fifteen full chapter writes and edits fit one node and reload without losing any receipt`() {
        val upload = "file:///data/user/0/test/files/upload/story-cover.png"
        val parts = buildList {
            add(UIMessagePart.Text("全稿已修改。"))
            add(UIMessagePart.Image(upload))
            for (chapter in 1..15) {
                add(chapterTool(chapter, edit = false))
                add(chapterTool(chapter, edit = true))
            }
        }
        val reply = UIMessage.assistant("").copy(parts = parts, cliToolScope = "chapter-scope")
        val messages = listOf(UIMessage.assistant("早先的版本"), reply)
        val original = MessageNodeJson.encodeToString(messages)
        val size = original.toByteArray().size
        assertTrue("Uncompressed chapter node was $size bytes", size in 1_440_000..1_550_000)
        val (stored, raw) = CodemodeRunLogStore.enforceNodeUtf8Budget(temp.root, messages)
        val bytes = raw.toByteArray().size
        assertTrue("Stored chapter node was $bytes bytes", bytes <= 1_200_000)
        assertTrue("The live cards must keep the uncompressed changes", original == MessageNodeJson.encodeToString(stored))
        assertTrue(JsonInstant.encodeToString(upload) in raw)
        assertTrue(reply.id.toString() in raw)
        val id = Uuid.random()
        val row = MessageNodeEntity(id.toString(), Uuid.random().toString(), 0, raw, 1)
        val node = decodeNodeOrSkip(row, setOf(id)) { throw it }!!
        assertTrue(node.isFavorite)
        assertEquals(1, node.selectIndex)
        assertEquals(messages.first(), node.messages.first())
        val restored = node.currentMessage
        assertEquals(reply.extractFtsText(), restored.extractFtsText())
        assertEquals(CliPrompts.historyFingerprint(messages), CliPrompts.historyFingerprint(node.messages))
        assertEquals(30, restored.getTools().size)
        for ((expected, actual) in reply.getTools().zip(restored.getTools())) {
            assertTrue("Tool changed: ${expected.toolCallId}", expected == actual)
            val diff = AcpParts.unifiedDiffOf(expected)
            assertNotNull(expected.toolCallId, diff)
            assertEquals(expected.toolCallId, diff, AcpParts.unifiedDiffOf(actual))
        }
        assertTrue("The complete reply and its attachments must survive", reply == restored)
    }

    @Test
    fun `ordinary ACP nodes keep their original encoding and both old formats remain readable`() {
        val messages = listOf(UIMessage.assistant("").copy(parts = listOf(chapterTool(1, edit = true))))
        val original = MessageNodeJson.encodeToString(messages)
        assertEquals(original, encodeStoredMessages(messages, original.toByteArray().size))
        assertEquals(messages, decodeStoredMessages(original))
        assertEquals(messages, decodeStoredMessages(JsonInstant.encodeToString(messages)))
    }

    @Test
    fun `a damaged packed diff preserves the assistant text and the other chapter change`() {
        val text = UIMessagePart.Text("已处理前两章。")
        val first = chapterTool(1, edit = true)
        val second = chapterTool(2, edit = true)
        val reply = UIMessage.assistant("").copy(parts = listOf(text, first, second))
        val raw = encodeStoredMessages(listOf(reply), 80_000)
        val marker = "\"rikkihub.file_diff.v1\":["
        val start = raw.indexOf(marker)
        assertTrue("Both chapter diffs should be packed", start >= 0 && start != raw.lastIndexOf(marker))
        val data = raw.indexOf('"', start + marker.length) + 1
        val broken = raw.replaceRange(data, data + 1, "!")
        val row = MessageNodeEntity(Uuid.random().toString(), Uuid.random().toString(), 0, broken, 0)
        val restored = decodeNodeOrSkip(row, emptySet()) { throw it }!!.currentMessage
        assertEquals(text, restored.parts.first())
        val tools = restored.getTools()
        assertEquals(2, tools.size)
        assertEquals(first.input, tools.first().input)
        assertEquals(first.output, tools.first().output)
        assertNull(AcpParts.unifiedDiffOf(tools.first()))
        assertEquals(second, tools.last())
    }

    @Test
    fun `oversized content that is not a completed ACP change still fails the storage budget`() {
        val tool = chapterTool(1, edit = true)
        val limit = 40_000
        val valid = listOf(UIMessage.assistant("").copy(parts = listOf(tool)))
        assertTrue(encodeStoredMessages(valid, limit).toByteArray().size <= limit)
        val rejected = tool.copy(approvalState = ToolApprovalState.Denied("no"))
        val pending = tool.copy(approvalState = ToolApprovalState.Pending, output = emptyList())
        val failed = chapterTool(1, edit = true, status = "failed")
        for (part in listOf(rejected, pending, failed, UIMessagePart.Text("保留正文".repeat(4_000)))) {
            val messages = listOf(UIMessage.assistant("").copy(parts = listOf(part)))
            val label = if (part is UIMessagePart.Tool) "${part.approvalState} ${AcpParts.status(part)}" else "text"
            assertThrows(label, IllegalStateException::class.java) {
                CodemodeRunLogStore.enforceNodeUtf8Budget(temp.root, messages, maxBytes = limit)
            }
        }
    }

    private fun chapterTool(chapter: Int, edit: Boolean, status: String = "completed"): UIMessagePart.Tool {
        val path = "/workspace/小说/第${chapter}章.md"
        val name = if (edit) "edit_file" else "write_file"
        val random = Random(chapter)
        val original = buildString {
            append("第${chapter}章\r\n")
            repeat(8_000) { append('一' + random.nextInt(3_500)) }
            append("\n结尾🌙")
        }
        val updated = if (edit) original.replace("结尾🌙", "归航🍀") else original
        val message = AcpParts.fold(UIMessage.assistant(""), buildJsonObject {
            put("sessionUpdate", "tool_call")
            put("toolCallId", "$chapter-$name")
            put("name", name)
            put("title", "修改第${chapter}章")
            put("status", status)
            putJsonObject("rawInput") {
                put("Path", path)
                if (edit) {
                    put("Target", "结尾🌙")
                    put("Replacement", "归航🍀")
                } else put("Content", original)
            }
            putJsonArray("locations") { add(buildJsonObject { put("path", path) }) }
            putJsonArray("content") {
                add(buildJsonObject {
                    put("type", "diff")
                    put("path", path)
                    if (edit) put("oldText", original)
                    put("newText", updated)
                })
            }
            putJsonObject("rawOutput") { put("output", "已保存第${chapter}章") }
        })
        val part = message.getTools().single()
        return part.copy(metadata = JsonObject(part.metadata.orEmpty() + ("vendor" to JsonPrimitive(chapter))))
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

    @Test
    fun `keyset pagination loads exact sequence across boundary counts 0 63 64 65 128 129 with and without reply tails`() = runBlocking {
        for (hasTails in listOf(false, true)) {
            for (count in listOf(0, 63, 64, 65, 128, 129)) {
                val parkedIndices = if (hasTails && count >= 10) setOf(0, count / 2, count - 1) else emptySet()
                val harness = createLoadHarness(
                    nodeCount = count,
                    hasReplyTails = hasTails,
                    parkedRowIndices = parkedIndices,
                )
                val loaded = harness.repository.getConversationById(harness.conversationId)
                assertNotNull("count=$count hasTails=$hasTails", loaded)
                val expectedIds = harness.rows
                    .filterIndexed { idx, _ -> idx !in parkedIndices }
                    .map { it.id }
                assertEquals(
                    "Mismatch for count=$count hasTails=$hasTails",
                    expectedIds,
                    loaded!!.messageNodes.map { it.id.toString() },
                )
                assertFalse("Clean keyset load must not mark dirty", harness.repository.isDirtyConversation(harness.conversationId))
                if (hasTails) {
                    assertTrue("Tailed conversation must call active keyset path", harness.activePathCalls > 0)
                    assertEquals(0, harness.originalPathCalls)
                } else {
                    assertTrue("Tail-less conversation must call original keyset path", harness.originalPathCalls > 0)
                    assertEquals(0, harness.activePathCalls)
                }
            }
        }
    }

    @Test
    fun `keyset pagination traverses 200 nodes sharing identical nodeIndex in strict rowid order`() = runBlocking {
        val harness = createLoadHarness(
            nodeCount = 200,
            customNodeIndices = List(200) { 42 },
        )

        val loaded = harness.repository.getConversationById(harness.conversationId)
        assertNotNull(loaded)
        assertEquals(200, loaded!!.messageNodes.size)
        assertEquals(harness.rows.map { it.id }, loaded.messageNodes.map { it.id.toString() })
        assertFalse(harness.repository.isDirtyConversation(harness.conversationId))
        assertTrue(harness.repository.hasCachedBaselineForTest(harness.conversationId))
    }

    @Test
    fun `first page pure numeric key fallback handles Int MIN_VALUE nodeIndex without sentinel drop or dirty flag`() = runBlocking {
        val indices = listOf(Int.MIN_VALUE, Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)
        val harness = createLoadHarness(
            nodeCount = indices.size,
            customNodeIndices = indices,
            failBatchAtOffsets = setOf(0),
        )

        val loaded = harness.repository.getConversationById(harness.conversationId)
        assertNotNull(loaded)
        assertEquals(harness.rows.map { it.id }, loaded!!.messageNodes.map { it.id.toString() })
        assertTrue("First-page numeric key query must be invoked without sentinel", harness.firstPageKeyFallbackCalls > 0)
        assertFalse("Full per-key recovery must not mark dirty", harness.repository.isDirtyConversation(harness.conversationId))
        assertTrue(harness.repository.hasCachedBaselineForTest(harness.conversationId))
    }

    @Test
    fun `key page halving and bounded offset rescue skip corrupt rank and resume keyset seek without looping`() = runBlocking {
        val harness = createLoadHarness(
            nodeCount = 70,
            failBatchAtOffsets = setOf(0),
            // Force key page at offset 0 to fail for every halved limit 64..1 so bounded OFFSET rescue triggers
            failKeyPageAtOffsetsAndLimits = setOf(
                0 to 64, 0 to 32, 0 to 16, 0 to 8, 0 to 4, 0 to 2, 0 to 1,
            ),
            // Rank 0 unreadable even by offset-1 key lookup; rank 1 recovers and resumes Keyset seek for rows 2..69
            failOffsetKeyAt = setOf(0),
        )
        val skippedId = harness.rows[0].id

        val loaded = harness.repository.getConversationById(harness.conversationId)
        assertNotNull(loaded)
        assertEquals(69, loaded!!.messageNodes.size)
        assertFalse(loaded.messageNodes.any { it.id.toString() == skippedId })
        assertEquals(harness.rows.drop(1).map { it.id }, loaded.messageNodes.map { it.id.toString() })
        assertTrue(harness.repository.isDirtyConversation(harness.conversationId))
        assertFalse(harness.repository.hasCachedBaselineForTest(harness.conversationId))
    }

    @Test
    fun `concurrent clean read after partial read does not allow stale partial copy to delete hidden row on persist`() = runBlocking {
        val harness = createLoadHarness(
            nodeCount = 64,
            failBatchAtOffsets = setOf(0),
            oversizedRowIndices = setOf(17),
        )
        val hiddenId = harness.rows[17].id

        // Reader A loads at rev=1 and skips oversized row #17
        val partialCopyA = harness.repository.getConversationById(harness.conversationId)!!
        assertEquals(63, partialCopyA.messageNodes.size)
        assertTrue(harness.repository.isDirtyConversation(harness.conversationId))

        // Transient failure clears -> Reader B loads all 64 rows cleanly at the SAME version (rev=1),
        // clearing the global dirty flag and seeding a 64-node baseline
        harness.failBatchAtOffsets.clear()
        harness.oversizedIds.clear()
        val completeCopyB = harness.repository.getConversationById(harness.conversationId)!!
        assertEquals(64, completeCopyB.messageNodes.size)
        assertFalse("Complete read B cleared global dirty state", harness.repository.isDirtyConversation(harness.conversationId))
        assertTrue(harness.repository.hasCachedBaselineForTest(harness.conversationId))

        // Reader A now edits node #0 on its stale 63-row copy and persists -> MUST NOT delete hidden row #17!
        val editedA0 = partialCopyA.messageNodes[0].copy(messages = listOf(UIMessage.user("edited-by-A-v1")))
        val updatedNodesA1 = partialCopyA.messageNodes.toMutableList().apply { this[0] = editedA0 }
        val revAfterA1 = harness.repository.persistConversationCas(partialCopyA.copy(messageNodes = updatedNodesA1))
        assertEquals(2L, revAfterA1)
        assertTrue("Hidden row #17 must survive stale partial persist", harness.rows.any { it.id == hiddenId })
        assertEquals(64, harness.rows.size)
        assertTrue("Must not invoke deleteByIds for hidden row", harness.deletedNodeIds.isEmpty())

        // Chained edit on A's rev=2 copy must also continue protecting hidden row #17
        val editedA1 = updatedNodesA1[1].copy(messages = listOf(UIMessage.user("edited-by-A-v2")))
        val updatedNodesA2 = updatedNodesA1.toMutableList().apply { this[1] = editedA1 }
        val revAfterA2 = harness.repository.persistConversationCas(
            partialCopyA.copy(revision = revAfterA1, messageNodes = updatedNodesA2),
        )
        assertEquals(3L, revAfterA2)
        assertTrue("Hidden row #17 must survive chained partial persist", harness.rows.any { it.id == hiddenId })
        assertEquals(64, harness.rows.size)
        assertTrue(harness.deletedNodeIds.isEmpty())
    }

    @Test
    fun `rolled back write transaction does not pollute or clear dirty conversation state`() = runBlocking {
        val harness = createLoadHarness(
            nodeCount = 10,
            failBatchAtOffsets = setOf(0),
            oversizedRowIndices = setOf(3),
        )

        val partial = harness.repository.getConversationById(harness.conversationId)!!
        assertTrue(harness.repository.isDirtyConversation(harness.conversationId))

        // Attempt a write with stale revision -> CAS fails and transaction rolls back
        try {
            harness.repository.persistConversationCas(partial.copy(revision = 999L, title = "stale"))
            fail("Expected MutationConflictException")
        } catch (_: MutationConflictException) {
            // Expected
        }
        assertTrue("Rolled-back write must keep conversation dirty", harness.repository.isDirtyConversation(harness.conversationId))
    }

    private class LoadHarness(
        val conversationId: Uuid,
        val rows: MutableList<MessageNodeEntity>,
        val repository: ConversationRepository,
        val failBatchAtOffsets: MutableSet<Int>,
        val oversizedIds: MutableSet<String>,
        val deletedNodeIds: MutableList<String>,
    ) {
        var activePathCalls: Int = 0
        var originalPathCalls: Int = 0
        var firstPageKeyFallbackCalls: Int = 0
    }

    private fun createLoadHarness(
        nodeCount: Int,
        failBatchAtOffsets: Set<Int> = emptySet(),
        oversizedRowIndices: Set<Int> = emptySet(),
        throwOnRowIndex: Pair<Int, Throwable>? = null,
        customNodeIndices: List<Int>? = null,
        hasReplyTails: Boolean = false,
        parkedRowIndices: Set<Int> = emptySet(),
        failKeyPageAtOffsetsAndLimits: Set<Pair<Int, Int>> = emptySet(),
        failOffsetKeyAt: Set<Int> = emptySet(),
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
                nodeIndex = customNodeIndices?.get(idx) ?: idx,
                messages = JsonInstant.encodeToString(listOf(UIMessage.user("msg-$idx"))),
                selectIndex = 0,
            )
        }
        var nextRowId = 0L
        val rowIdById = LinkedHashMap<String, Long>(nodeCount * 2)
        for (entity in rows) {
            rowIdById[entity.id] = ++nextRowId
        }
        val mutableFailBatchOffsets = failBatchAtOffsets.toMutableSet()
        val oversizedIds = oversizedRowIndices.mapTo(HashSet()) { rows[it].id }
        val parkedIds = parkedRowIndices.mapTo(HashSet()) { rows[it].id }
        val customThrowId = throwOnRowIndex?.let { rows[it.first].id to it.second }
        val deletedNodeIds = mutableListOf<String>()
        lateinit var harness: LoadHarness

        fun orderedKeyed(activeOnly: Boolean): List<MessageNodeDAO.KeyedMessageNode> =
            rows
                .filter { !activeOnly || it.id !in parkedIds }
                .map { entity ->
                    MessageNodeDAO.KeyedMessageNode(
                        key = MessageNodeDAO.NodeCursorKey(
                            nodeIndex = entity.nodeIndex.toLong(),
                            rowId = rowIdById.getOrPut(entity.id) { ++nextRowId },
                        ),
                        entity = entity,
                    )
                }
                .sortedWith(compareBy<MessageNodeDAO.KeyedMessageNode>({ it.key.nodeIndex }, { it.key.rowId }))

        fun startIndexAfter(ordered: List<MessageNodeDAO.KeyedMessageNode>, lastIdx: Long, lastRowId: Long): Int {
            val pos = ordered.indexOfFirst {
                it.key.nodeIndex > lastIdx || (it.key.nodeIndex == lastIdx && it.key.rowId > lastRowId)
            }
            return if (pos < 0) ordered.size else pos
        }

        val conversationDao = Proxy.newProxyInstance(
            ConversationDAO::class.java.classLoader,
            arrayOf(ConversationDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getConversationById", "getConversationByIdIncludingDeleted" -> {
                    val id = args!![0] as String
                    convEntity.takeIf { it.id == id }?.copy()?.also { it.hasReplyTails = hasReplyTails }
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
                "getActiveNodesFirstPage", "getOriginalNodesFirstPage" -> {
                    val activeOnly = method.name == "getActiveNodesFirstPage"
                    if (activeOnly) harness.activePathCalls++ else harness.originalPathCalls++
                    val limit = args!![1] as Int
                    if (0 in mutableFailBatchOffsets) throw newBlobTooBigException()
                    orderedKeyed(activeOnly).take(limit)
                }
                "getActiveNodesAfter", "getOriginalNodesAfter" -> {
                    val activeOnly = method.name == "getActiveNodesAfter"
                    if (activeOnly) harness.activePathCalls++ else harness.originalPathCalls++
                    val lastIdx = args!![1] as Long
                    val lastRowId = args[2] as Long
                    val limit = args[3] as Int
                    val ordered = orderedKeyed(activeOnly)
                    val start = startIndexAfter(ordered, lastIdx, lastRowId)
                    if (start in mutableFailBatchOffsets) throw newBlobTooBigException()
                    ordered.drop(start).take(limit)
                }
                "getActiveNodeKeysFirstPage", "getOriginalNodeKeysFirstPage" -> {
                    val activeOnly = method.name == "getActiveNodeKeysFirstPage"
                    harness.firstPageKeyFallbackCalls++
                    val limit = args!![1] as Int
                    if ((0 to limit) in failKeyPageAtOffsetsAndLimits) throw newBlobTooBigException()
                    orderedKeyed(activeOnly).take(limit).map { it.key }
                }
                "getActiveNodeKeysAfter", "getOriginalNodeKeysAfter" -> {
                    val activeOnly = method.name == "getActiveNodeKeysAfter"
                    val lastIdx = args!![1] as Long
                    val lastRowId = args[2] as Long
                    val limit = args[3] as Int
                    val ordered = orderedKeyed(activeOnly)
                    val start = startIndexAfter(ordered, lastIdx, lastRowId)
                    if ((start to limit) in failKeyPageAtOffsetsAndLimits) throw newBlobTooBigException()
                    ordered.drop(start).take(limit).map { it.key }
                }
                "getActiveNodeByKey", "getOriginalNodeByKey" -> {
                    val activeOnly = method.name == "getActiveNodeByKey"
                    val nodeIndex = args!![1] as Long
                    val rowId = args[2] as Long
                    val found = orderedKeyed(activeOnly).firstOrNull {
                        it.key.nodeIndex == nodeIndex && it.key.rowId == rowId
                    } ?: return@newProxyInstance null
                    if (customThrowId != null && customThrowId.first == found.entity.id) throw customThrowId.second
                    if (found.entity.id in oversizedIds) throw newBlobTooBigException()
                    found
                }
                "countActiveNodes", "countOriginalNodes" -> {
                    orderedKeyed(method.name == "countActiveNodes").size
                }
                "getActiveNodeKeyAtOffset", "getOriginalNodeKeyAtOffset" -> {
                    val offset = args!![1] as Int
                    if (offset in failOffsetKeyAt) throw IllegalStateException("corrupt key at offset=$offset")
                    orderedKeyed(method.name == "getActiveNodeKeyAtOffset").getOrNull(offset)?.key
                }
                "tails" -> emptyList<Any>()
                "getNodesOfConversationPaged" -> {
                    val limit = args!![1] as Int
                    val offset = args[2] as Int
                    if (offset in mutableFailBatchOffsets) throw newBlobTooBigException()
                    orderedKeyed(activeOnly = true).map { it.entity }.drop(offset).take(limit)
                }
                "getNodeIdsOfConversationPaged" -> {
                    val limit = args!![1] as Int
                    val offset = args[2] as Int
                    orderedKeyed(activeOnly = true).map { it.entity.id }.drop(offset).take(limit)
                }
                "getNodeById" -> {
                    val nodeId = args!![1] as String
                    if (customThrowId != null && customThrowId.first == nodeId) throw customThrowId.second
                    if (nodeId in oversizedIds) throw newBlobTooBigException()
                    rows.firstOrNull { it.id == nodeId && it.id !in parkedIds }
                }
                "upsertChangedNodes", "insertAll" -> {
                    @Suppress("UNCHECKED_CAST")
                    val incoming = args!![0] as List<MessageNodeEntity>
                    for (entity in incoming) {
                        val idx = rows.indexOfFirst { it.id == entity.id }
                        if (idx >= 0) rows[idx] = entity else {
                            rows.add(entity)
                            rowIdById.getOrPut(entity.id) { ++nextRowId }
                        }
                    }
                    Unit
                }
                "deleteByIds" -> {
                    @Suppress("UNCHECKED_CAST")
                    val ids = args!![1] as List<String>
                    deletedNodeIds += ids
                    val idSet = ids.toSet()
                    rows.removeAll { it.id in idSet }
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
        harness = LoadHarness(
            conversationId = conversationId,
            rows = rows,
            repository = repo,
            failBatchAtOffsets = mutableFailBatchOffsets,
            oversizedIds = oversizedIds,
            deletedNodeIds = deletedNodeIds,
        )
        return harness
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
        override val isOpen: Boolean get() = true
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
        override fun workspaceSandboxConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceSandboxConfigDAO = error("unused")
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
        override fun distillDao() = error("unused")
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

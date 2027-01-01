package me.rerere.rikkihub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.mutation.MutationConflictException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant
import kotlin.uuid.Uuid

class StreamedRepliesTailTest {

    private class CountingList<T>(private val delegate: List<T>) : AbstractList<T>(), RandomAccess {
        val getCalls = AtomicInteger(0)
        override val size: Int get() = delegate.size
        override fun get(index: Int): T {
            getCalls.incrementAndGet()
            return delegate[index]
        }
    }

    private fun userMsg(text: String, id: Uuid = Uuid.random()) =
        UIMessage(id = id, role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    private fun assistantMsg(
        text: String,
        id: Uuid = Uuid.random(),
        translation: String? = null,
        parts: List<UIMessagePart> = listOf(UIMessagePart.Text(text)),
    ) = UIMessage(
        id = id,
        role = MessageRole.ASSISTANT,
        parts = parts,
        translation = translation,
    )

    private fun buildHistoryNodes(count: Int): List<MessageNode> = List(count) { i ->
        if (i % 2 == 0) userMsg("u$i").toMessageNode() else assistantMsg("a$i").toMessageNode()
    }

    @Test
    fun `first frame shares tail and 1500 frames stay O(1) across replaceConversation`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            for (historySize in listOf(20, 200, 2_000)) {
                val historyNodes = buildHistoryNodes(historySize)
                val originals = historyNodes.map { it.currentMessage }
                val originalIds = originals.mapTo(HashSet()) { it.id }
                val convId = Uuid.random()
                val initial = Conversation(
                    id = convId,
                    assistantId = Uuid.random(),
                    messageNodes = historyNodes,
                )
                val session = ConversationSession(convId, initial, scope, onIdle = {})
                val replies = StreamedReplies(originals, originalIds, insertBefore = null)
                val replyId = Uuid.random()

                // First frame creates the reply node and wraps via shareSingleReplyTail.
                val firstMsg = assistantMsg("frame-0", id = replyId)
                val (rawFirst, _) = replies.update(session.state.value, originals + firstMsg)
                val tailNodeId = rawFirst.messageNodes.last().id
                val wrappedFirst = rawFirst.shareSingleReplyTail(tailNodeId, replyId)
                assertNotNull("first frame must share tail in ReplyNodes", wrappedFirst.replyHistory)
                val sharedHistoryRef = wrappedFirst.replyHistory!!
                session.replaceConversation(wrappedFirst)
                assertSame(sharedHistoryRef, session.state.value.replyHistory)

                val initialStamp = session.state.value.replyPathStamp
                val initialKey = session.state.value.replyPathKey

                // 1,499 subsequent frames must keep the exact same history reference and path stamp.
                for (frame in 1..1_499) {
                    val live = session.state.value
                    val nextMsg = assistantMsg("frame-$frame", id = replyId)
                    val (updated, picked) = replies.update(
                        current = live,
                        incoming = listOf(nextMsg),
                        existingReplyNodeId = tailNodeId,
                        expectedSelectedId = replyId,
                        isReplacement = false,
                    )
                    assertNotNull(picked)
                    assertSame(sharedHistoryRef, updated.replyHistory)
                    session.replaceConversation(updated)
                    assertSame(sharedHistoryRef, session.state.value.replyHistory)
                    assertEquals(initialStamp, session.state.value.replyPathStamp)
                    assertEquals(initialKey, session.state.value.replyPathKey)
                }

                assertEquals(historySize + 1, session.state.value.messageNodes.size)
                assertEquals("frame-1499", session.state.value.messageNodes.last().currentMessage.toText())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `same content frame short circuits before shareSingleReplyTail without StateFlow O(H) equals`() {
        val historySize = 500
        val historyNodes = buildHistoryNodes(historySize)
        val replyId = Uuid.random()
        val tailMsg = assistantMsg("steady-body", id = replyId)
        val tailNode = MessageNode(id = Uuid.random(), messages = listOf(tailMsg), selectIndex = 0)
        val countingFlat = CountingList(historyNodes + tailNode)
        val flatConv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            messageNodes = countingFlat,
        )
        val stateFlow = MutableStateFlow(flatConv)
        val originals = historyNodes.map { it.currentMessage }
        val replies = StreamedReplies(originals, originals.mapTo(HashSet()) { it.id }, insertBefore = null)

        // Reset counter after fixture construction.
        countingFlat.getCalls.set(0)

        // Value-equal freshly allocated UIMessage on a flat list must NOT wrap into ReplyNodes
        // (which would trigger StateFlow's O(H) AbstractList.equals).
        val duplicateFrame = assistantMsg("steady-body", id = replyId).copy(createdAt = tailMsg.createdAt)
        val (sameConv, picked) = replies.update(
            current = flatConv,
            incoming = listOf(duplicateFrame),
            existingReplyNodeId = tailNode.id,
            expectedSelectedId = replyId,
            isReplacement = false,
        )
        assertSame("same-content frame must short-circuit and return original Conversation", flatConv, sameConv)
        assertSame(tailMsg, picked)
        assertNull("flat list must remain unwrapped on no-op frame", sameConv.replyHistory)
        stateFlow.value = sameConv

        // Now wrap on an actual content change, then emit another identical frame on ReplyNodes.
        val changedMsg = assistantMsg("changed-body", id = replyId).copy(createdAt = tailMsg.createdAt)
        val (wrappedConv, _) = replies.update(
            current = flatConv,
            incoming = listOf(changedMsg),
            existingReplyNodeId = tailNode.id,
            expectedSelectedId = replyId,
            isReplacement = false,
        )
        assertNotNull(wrappedConv.replyHistory)
        stateFlow.value = wrappedConv

        val sameAgain = assistantMsg("changed-body", id = replyId).copy(createdAt = tailMsg.createdAt)
        val (noopOnReplyNodes, pickedAgain) = replies.update(
            current = wrappedConv,
            incoming = listOf(sameAgain),
            existingReplyNodeId = tailNode.id,
            expectedSelectedId = replyId,
            isReplacement = false,
        )
        assertSame(wrappedConv, noopOnReplyNodes)
        assertSame(changedMsg, pickedAgain)
    }

    @Test
    fun `cli updateStreamReply rewraps ReplyNodes after favorite flattens prefix`() {
        val historyNodes = buildHistoryNodes(200)
        val replyId = Uuid.random()
        var conv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            messageNodes = historyNodes,
        )
        // First CLI frame wraps into ReplyNodes.
        conv = conv.updateStreamReply(historyNodes, assistantMsg("cli-1", id = replyId))
        assertNotNull(conv.replyHistory)
        assertSame(historyNodes, conv.replyHistory)

        // Simulate syncLoadedNodeFavorite flattening messageNodes via .map { ... }.
        val favoritedNodeId = historyNodes[0].id
        val flattened = conv.copy(
            messageNodes = conv.messageNodes.map { node ->
                if (node.id == favoritedNodeId) node.copy(isFavorite = true) else node
            },
        )
        assertNull("favorite map flattens ReplyNodes", flattened.replyHistory)

        // Next CLI frame must re-wrap into ReplyNodes while preserving isFavorite.
        val rewrapped = flattened.updateStreamReply(historyNodes, assistantMsg("cli-2", id = replyId))
        assertNotNull("CLI frame after favorite must re-wrap ReplyNodes", rewrapped.replyHistory)
        assertTrue(rewrapped.messageNodes[0].isFavorite)
        val newHistoryRef = rewrapped.replyHistory!!

        // Subsequent 500 frames must stay O(1) sharing the exact same rewrapped history reference.
        var cur = rewrapped
        for (i in 3..502) {
            cur = cur.updateStreamReply(historyNodes, assistantMsg("cli-$i", id = replyId))
            assertSame(newHistoryRef, cur.replyHistory)
            assertTrue(cur.messageNodes[0].isFavorite)
        }
        assertEquals("cli-502", cur.messageNodes.last().currentMessage.toText())
    }

    @Test
    fun `concurrent replyPathKey reads across distinct anchor sets never tear`() = runBlocking {
        val historyNodes = buildHistoryNodes(80)
        val replyId = Uuid.random()
        val tailNode = MessageNode(id = Uuid.random(), messages = listOf(assistantMsg("body", id = replyId)))
        val base = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            messageNodes = historyNodes + tailNode,
        ).shareSingleReplyTail(tailNode.id, replyId)
        assertNotNull(base.replyHistory)

        val anchorSets = List(8) { idx ->
            setOf(historyNodes[idx * 5].id, historyNodes[idx * 5 + 1].id, tailNode.id)
        }
        val expectedKeys = anchorSets.map { anchors ->
            buildString {
                for (node in base.messageNodes) {
                    if (node.selectIndex != 0 || node.id in anchors) {
                        append(node.id).append('/').append(node.currentMessage.id).append(';')
                    }
                }
            }
        }
        val variants = anchorSets.map { anchors -> base.copy(replyAnchorIds = anchors) }

        val jobs = variants.mapIndexed { idx, variant ->
            launch(Dispatchers.Default) {
                val expected = expectedKeys[idx]
                repeat(2_000) {
                    assertEquals("anchor set $idx tore under concurrency", expected, variant.replyPathKey)
                }
            }
        }
        jobs.joinAll()
    }

    @Test
    fun `pending approval cache is never copied across tail updates or replaceConversation`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val historyNodes = buildHistoryNodes(20)
            val replyId = Uuid.random()
            val pendingTool = UIMessagePart.Tool(
                toolCallId = "call-1",
                toolName = "workspace_write_file",
                input = "{}",
                approvalState = ToolApprovalState.Pending,
            )
            val executedTool = pendingTool.copy(
                approvalState = ToolApprovalState.Approved,
                output = listOf(UIMessagePart.Text("done")),
            )
            val tailNode = MessageNode(
                id = Uuid.random(),
                messages = listOf(assistantMsg("", id = replyId, parts = listOf(pendingTool))),
            )
            val initial = Conversation(
                id = Uuid.random(),
                assistantId = Uuid.random(),
                messageNodes = historyNodes + tailNode,
            ).shareSingleReplyTail(tailNode.id, replyId)
            assertTrue("initial tail has pending approval", initial.hasPendingApproval)

            val session = ConversationSession(initial.id, initial, scope, onIdle = {})
            assertTrue(session.state.value.hasPendingApproval)

            val originals = historyNodes.map { it.currentMessage }
            val replies = StreamedReplies(originals, originals.mapTo(HashSet()) { it.id }, insertBefore = null)
            val updatedMsg = assistantMsg("", id = replyId, parts = listOf(executedTool))
            val (updated, _) = replies.update(
                current = session.state.value,
                incoming = listOf(updatedMsg),
                existingReplyNodeId = tailNode.id,
                expectedSelectedId = replyId,
                isReplacement = false,
            )
            assertFalse("pending approval must immediately clear when tail transitions to executed", updated.hasPendingApproval)
            session.replaceConversation(updated)
            assertFalse("replaceConversation must never inherit stale pendingApprovalCache", session.state.value.hasPendingApproval)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `duplicate node id falls back safely and slow path parity matches replacement cut and checkpoints`() {
        // 1. Corrupt duplicate nodeId: shareSingleReplyTail must refuse to wrap.
        val dupId = Uuid.random()
        val replyId = Uuid.random()
        val dupConv = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(
                MessageNode(id = dupId, messages = listOf(userMsg("first"))),
                MessageNode(id = dupId, messages = listOf(assistantMsg("tail", id = replyId))),
            ),
        )
        assertNull(dupConv.shareSingleReplyTail(dupId, replyId).replyHistory)

        // 2. Replacement chain a1 -> a2 -> a3 appends candidates and rejects duplicate a1.
        val u1 = userMsg("q1")
        val a1 = assistantMsg("attempt-1")
        val a2 = assistantMsg("attempt-2")
        val a3 = assistantMsg("attempt-3")
        val slotNode = MessageNode(id = Uuid.random(), messages = listOf(a1), selectIndex = 0)
        val start = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(u1.toMessageNode(), slotNode),
        )
        val replies = StreamedReplies(listOf(u1), setOf(u1.id), insertBefore = null)

        val (afterA2, pickedA2) = replies.update(start, listOf(a2), slotNode.id, a1.id, isReplacement = true)
        assertEquals(a2.id, pickedA2?.id)
        assertEquals(1, afterA2.messageNodes.last().selectIndex)
        val (afterA3, pickedA3) = replies.update(afterA2, listOf(a3), slotNode.id, a2.id, isReplacement = true)
        assertEquals(a3.id, pickedA3?.id)
        assertEquals(2, afterA3.messageNodes.last().selectIndex)
        assertEquals(listOf(a1.id, a2.id, a3.id), afterA3.messageNodes.last().messages.map { it.id })
        // Late a1 replacement against a3 must be rejected (no duplicate candidate appended).
        val (afterLateA1, pickedLateA1) = replies.update(afterA3, listOf(a1), slotNode.id, a3.id, isReplacement = true)
        assertSame(afterA3, afterLateA1)
        assertNull(pickedLateA1)

        // 3. Tool checkpoint + translation inheritance on fast path matches slow path.
        val checkpointTime = Instant.fromEpochSeconds(1_700_000_000L)
        val liveTool = UIMessagePart.Tool(
            toolCallId = "tc-1",
            toolName = "bash",
            input = """{"command":"ls"}""",
            startedAt = checkpointTime,
            metadata = JsonObject(mapOf("freehand_execution_id" to JsonPrimitive("exec-1"))),
            output = listOf(UIMessagePart.Text("file.txt")),
        )
        val stalePreviewTool = UIMessagePart.Tool(
            toolCallId = "tc-1",
            toolName = "bash",
            input = """{"command":"ls"}""",
        )
        val withCheckpoint = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(
                u1.toMessageNode(),
                MessageNode(
                    id = slotNode.id,
                    messages = listOf(
                        assistantMsg("body", id = a1.id, translation = "译文", parts = listOf(UIMessagePart.Text("body"), liveTool)),
                    ),
                ),
            ),
        ).shareSingleReplyTail(slotNode.id, a1.id)
        val incomingLate = assistantMsg(
            "body-more",
            id = a1.id,
            translation = null,
            parts = listOf(UIMessagePart.Text("body-more"), stalePreviewTool),
        )
        val (mergedConv, mergedMsg) = replies.update(withCheckpoint, listOf(incomingLate), slotNode.id, a1.id, isReplacement = false)
        assertNotSame(withCheckpoint, mergedConv)
        assertEquals("译文", mergedMsg?.translation)
        val mergedTool = mergedMsg?.parts?.get(1) as UIMessagePart.Tool
        assertEquals(checkpointTime, mergedTool.startedAt)
        assertTrue(mergedTool.isExecuted)
        assertEquals(listOf(UIMessagePart.Text("file.txt")), mergedTool.output)

        // 4. insertBefore cut violation throws MutationConflictException.
        val cutNode = MessageNode(id = Uuid.random(), messages = listOf(userMsg("next")))
        val cutReplies = StreamedReplies(listOf(u1), setOf(u1.id), insertBefore = cutNode.id)
        val brokenCut = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(cutNode, slotNode),
        )
        try {
            cutReplies.update(brokenCut, listOf(a1.copy(parts = listOf(UIMessagePart.Text("x")))), slotNode.id, a1.id)
            fail("expected MutationConflictException when insertBefore precedes target slot")
        } catch (_: MutationConflictException) {
            // Expected.
        }
    }
}

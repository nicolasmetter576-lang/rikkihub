package me.rerere.rikkihub.ui.pages.chat

import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.components.message.DeliverySourceSnapshot
import me.rerere.rikkihub.ui.components.message.MutableTurnSource
import me.rerere.rikkihub.ui.components.message.projectDeliverySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeliverySourceTest {

    private fun docCliInput(messageId: Uuid, part: Int = 1): UIMessage.CliInput = UIMessage.CliInput(
        attempt = "att-1",
        messageId = messageId,
        part = part,
        kind = "document",
        sha256 = "abc123",
        totalBytes = 100L,
        retainedBytes = 50L,
        role = "user",
        scope = "current",
    )

    @Test
    fun unrelatedTailStreamingProducesStableDeliveryKeyAndZeroExtraEmissions() = runTest {
        val convId = Uuid.random()
        val userMsg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("Check this file"),
                UIMessagePart.Document(url = "file:///doc1.txt", fileName = "doc1.txt", mime = "text/plain"),
            ),
        )
        val anchorReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("Delivered summary")),
        )
        val tailNodeId = Uuid.random()
        val tailMsgId = Uuid.random()

        val historyNodes = listOf(
            MessageNode(messages = listOf(userMsg)),
            MessageNode(messages = listOf(anchorReply)),
        )
        val inputs = listOf(docCliInput(userMsg.id, part = 1))
        val initialTail = MessageNode(
            id = tailNodeId,
            messages = listOf(UIMessage(id = tailMsgId, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("chunk-0")))),
        )
        val turnSource = MutableTurnSource(
            conversationId = convId,
            generation = 1L,
            initialNodes = historyNodes + initialTail,
        )

        val emissions = mutableListOf<DeliverySourceSnapshot>()
        val collectJob = launch {
            turnSource.delivery(anchorReply.id, inputs).collect { emissions.add(it) }
        }
        runCurrent()
        assertEquals("Initial emission expected", 1, emissions.size)
        val initialKey = emissions.first().key

        // Simulate 50 streaming frames on an unrelated tail node.
        for (tick in 1..50) {
            val updatedTail = MessageNode(
                id = tailNodeId,
                messages = listOf(
                    UIMessage(
                        id = tailMsgId,
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text("chunk-$tick " + "x".repeat(tick))),
                    )
                ),
            )
            turnSource.update(convId, 1L, historyNodes + updatedTail)
            runCurrent()
        }

        assertEquals("50 unrelated tail streaming frames must produce 0 extra delivery emissions", 1, emissions.size)
        val afterProjection = projectDeliverySource(turnSource.current(), convId, 1L, anchorReply.id, inputs)
        assertEquals(initialKey, afterProjection.key)

        collectJob.cancel()
    }

    @Test
    fun referencedDocumentReplacementCandidateSwitchStoppedSlotsAndAdjacentUserTriggerUpdate() = runTest {
        val convId = Uuid.random()
        val userMsgId = Uuid.random()
        val userNodeId = Uuid.random()
        val anchorId = Uuid.random()

        val userV1 = UIMessage(
            id = userMsgId,
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("Read doc"),
                UIMessagePart.Document(url = "file:///a.txt", fileName = "a.txt", mime = "text/plain"),
            ),
        )
        val anchor = UIMessage(id = anchorId, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("ok")))
        val inputs = listOf(docCliInput(userMsgId, part = 1))

        val baseNodes = listOf(
            MessageNode(id = userNodeId, messages = listOf(userV1)),
            MessageNode(messages = listOf(anchor)),
        )
        val baseKey = projectDeliverySource(baseNodes, convId, 1L, anchorId, inputs).key

        // Same-length document URL/fileName replacement MUST change DeliveryKey.
        val userV1ReplacedDoc = userV1.copy(
            parts = listOf(
                UIMessagePart.Text("Read doc"),
                UIMessagePart.Document(url = "file:///b.txt", fileName = "b.txt", mime = "text/plain"),
            ),
        )
        val replacedDocKey = projectDeliverySource(
            listOf(MessageNode(id = userNodeId, messages = listOf(userV1ReplacedDoc)), MessageNode(messages = listOf(anchor))),
            convId,
            1L,
            anchorId,
            inputs,
        ).key
        assertNotEquals("Document replacement must change DeliveryKey", baseKey, replacedDocKey)

        // Candidate switch (selectIndex 0 -> 1) MUST change DeliveryKey.
        val userAlt = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Different candidate")))
        val switchedCandidateKey = projectDeliverySource(
            listOf(MessageNode(id = userNodeId, messages = listOf(userV1, userAlt), selectIndex = 1), MessageNode(messages = listOf(anchor))),
            convId,
            1L,
            anchorId,
            inputs,
        ).key
        assertNotEquals("Candidate switch must change DeliveryKey", baseKey, switchedCandidateKey)

        // stopped.bodySlots change MUST change DeliveryKey.
        val userStopped = userV1.copy(stopped = UIMessage.Stopped(origin = Uuid.random(), bodySlots = listOf(0)))
        val stoppedKey = projectDeliverySource(
            listOf(MessageNode(id = userNodeId, messages = listOf(userStopped)), MessageNode(messages = listOf(anchor))),
            convId,
            1L,
            anchorId,
            inputs,
        ).key
        assertNotEquals("stopped.bodySlots change must change DeliveryKey", baseKey, stoppedKey)

        // Adjacent user message lookup across checkpoints succeeds, but intervening assistant blocks it.
        val checkpoint = UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text("ckpt")), isContextCheckpoint = true)
        val withCheckpoint = projectDeliverySource(
            listOf(
                MessageNode(id = userNodeId, messages = listOf(userV1)),
                MessageNode(messages = listOf(checkpoint)),
                MessageNode(messages = listOf(anchor)),
            ),
            convId,
            1L,
            anchorId,
            inputs = emptyList(),
        )
        assertEquals(userMsgId, withCheckpoint.primaryUserMessage?.id)

        val interveningAssistant = UIMessage.assistant("intervening")
        val blockedByAssistant = projectDeliverySource(
            listOf(
                MessageNode(id = userNodeId, messages = listOf(userV1)),
                MessageNode(messages = listOf(interveningAssistant)),
                MessageNode(messages = listOf(anchor)),
            ),
            convId,
            1L,
            anchorId,
            inputs = emptyList(),
        )
        assertNull("Intervening assistant must block adjacent user message lookup", blockedByAssistant.primaryUserMessage)
    }

    @Test
    fun generationBumpUpdatesTurnSourceAndDeliveryKey() = runTest {
        val convId = Uuid.random()
        val reply = UIMessage.assistant("reply")
        val nodes = listOf(MessageNode(messages = listOf(reply)))
        val source = MutableTurnSource(convId, generation = 1L, initialNodes = nodes)

        val collected = mutableListOf<DeliverySourceSnapshot>()
        val job = launch { source.delivery(reply.id, emptyList()).take(2).toList(collected) }
        runCurrent()
        assertEquals(1, collected.size)
        assertEquals(1L, collected[0].key.generation)

        source.update(convId, generation = 2L, nodes = nodes)
        advanceUntilIdle()
        assertEquals(2, collected.size)
        assertEquals(2L, collected[1].key.generation)
        assertNotEquals(collected[0].key, collected[1].key)
        job.cancel()
    }

    @Test
    fun isSameStructuralPathPrefixGuardsAcceptBoardTextAgainstBranchSwitchAndTruncation() {
        val u1 = UIMessage.user("u1")
        val a1 = UIMessage.assistant("a1")
        val a1Alt = UIMessage.assistant("a1-alt")
        val u2 = UIMessage.user("u2")

        val node1 = MessageNode(messages = listOf(u1))
        val node2 = MessageNode(messages = listOf(a1, a1Alt), selectIndex = 0)
        val node3 = MessageNode(messages = listOf(u2))

        val seenPath = listOf(node1.id to u1.id, node2.id to a1.id)

        // Exact same path passes.
        assertTrue(isSameStructuralPathPrefix(seenPath, listOf(node1, node2)))
        // Appending a new tail on the same branch passes.
        assertTrue(isSameStructuralPathPrefix(seenPath, listOf(node1, node2, node3)))
        // Switching branch on node2 MUST fail.
        assertFalse(isSameStructuralPathPrefix(seenPath, listOf(node1, node2.copy(selectIndex = 1))))
        // Truncating history MUST fail.
        assertFalse(isSameStructuralPathPrefix(seenPath, listOf(node1)))
        // Replacing nodeId at index 1 MUST fail.
        assertFalse(isSameStructuralPathPrefix(seenPath, listOf(node1, MessageNode(messages = listOf(a1)))))
    }

    @Test
    fun verifyForkPrefixUnchangedRejectsSwitchedBranchAndAcceptsIntactPrefix() {
        val u1 = UIMessage.user("u1")
        val u1Alt = UIMessage.user("u1-alt")
        val a1 = UIMessage.assistant("a1")
        val a1Alt = UIMessage.assistant("a1-alt")
        val u2 = UIMessage.user("u2")

        val n1 = MessageNode(messages = listOf(u1, u1Alt), selectIndex = 0)
        val n2 = MessageNode(messages = listOf(a1, a1Alt), selectIndex = 0)
        val n3 = MessageNode(messages = listOf(u2))
        val seenPrefix = listOf(n1.id to u1.id, n2.id to a1.id)

        assertTrue(verifyForkPrefixUnchanged(seenPrefix, n2.id, a1.id, listOf(n1, n2, n3)))
        // Ancestor branch switched.
        assertFalse(verifyForkPrefixUnchanged(seenPrefix, n2.id, a1.id, listOf(n1.copy(selectIndex = 1), n2, n3)))
        // Target version switched.
        assertFalse(verifyForkPrefixUnchanged(seenPrefix, n2.id, a1.id, listOf(n1, n2.copy(selectIndex = 1), n3)))
        // Mismatched targetMessageId.
        assertFalse(verifyForkPrefixUnchanged(seenPrefix, n2.id, a1Alt.id, listOf(n1, n2, n3)))
    }

    @Test
    fun chatRowsIsolatesLiveTailStreamingFromHistoryAndCommitsDiscreteTransitionsAtomically() {
        val assistantId = Uuid.random()
        val u1 = UIMessage.user("Hi")
        val userNode = MessageNode(messages = listOf(u1))
        val replyNodeId = Uuid.random()
        val replyMsgId = Uuid.random()
        val initialReplyNode = MessageNode(
            id = replyNodeId,
            messages = listOf(UIMessage(id = replyMsgId, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("H")))),
        )
        val job = Job()
        val initialConv = Conversation(
            assistantId = assistantId,
            title = "Demo",
            messageNodes = listOf(userNode, initialReplyNode),
        )

        val rows = ChatRows(initialConv, initialLoadingJob = job, initialReplyMessageId = replyMsgId)
        assertEquals(1, rows.visibleHistory.size)
        assertNotNull(rows.liveRow)
        assertEquals(replyNodeId, rows.liveRow!!.nodeId)
        assertFalse(rows.hasPendingApproval)
        assertFalse(rows.tailHasPendingTool)

        val historyBefore = rows.visibleHistory
        val liveRowBefore = rows.liveRow
        val headerBefore = rows.header
        val pathIdsBefore = rows.structuralPathIds

        // 50 streaming tail text updates must hit the fast path: history, header, liveRow instance, and structuralPathIds stay identical.
        for (i in 1..50) {
            val nextTail = MessageNode(
                id = replyNodeId,
                messages = listOf(
                    UIMessage(
                        id = replyMsgId,
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text("Hello $i")),
                    )
                ),
            )
            rows.accept(initialConv.copy(messageNodes = listOf(userNode, nextTail)), job, replyMsgId)
        }
        assertSame("visibleHistory reference must not change during tail streaming", historyBefore, rows.visibleHistory)
        assertSame("liveRow instance must be reused during tail streaming", liveRowBefore, rows.liveRow)
        assertEquals(headerBefore, rows.header)
        assertEquals(pathIdsBefore, rows.structuralPathIds)
        assertEquals("Hello 50", rows.liveRow!!.state.value.currentMessage.toText())

        // Pending tool appears on the live tail -> discrete flags flip while still isolating history.
        val pendingToolTail = MessageNode(
            id = replyNodeId,
            messages = listOf(
                UIMessage(
                    id = replyMsgId,
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Text("Hello 50"),
                        UIMessagePart.Tool(
                            toolCallId = "tc-1",
                            toolName = "shell",
                            input = "{}",
                            approvalState = ToolApprovalState.Pending,
                        ),
                    ),
                )
            ),
        )
        rows.accept(initialConv.copy(messageNodes = listOf(userNode, pendingToolTail)), job, replyMsgId)
        assertSame(historyBefore, rows.visibleHistory)
        assertTrue(rows.hasPendingApproval)
        assertTrue(rows.tailHasPendingTool)

        // Generation settles (job == null) -> liveRow moves into visibleHistory atomically.
        val finalTail = MessageNode(
            id = replyNodeId,
            messages = listOf(
                UIMessage(id = replyMsgId, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Done")))
            ),
        )
        rows.accept(initialConv.copy(messageNodes = listOf(userNode, finalTail)), null, null)
        assertNull(rows.liveRow)
        assertEquals(2, rows.visibleHistory.size)
        assertEquals("Done", rows.visibleHistory.last().currentMessage.toText())
        assertFalse(rows.hasPendingApproval)
        assertFalse(rows.tailHasPendingTool)
    }
}

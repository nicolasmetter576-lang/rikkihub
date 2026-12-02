package me.rerere.rikkihub.service

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.CarryOriginalsMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.insertContextCheckpoint
import me.rerere.rikkihub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationCompressionTest {
    @Test
    fun `a tail checkpoint cannot be committed after append or in-place content edits`() {
        val cut = checkpoint("Summary")
        val snapshot = conversation(listOf(node("task"), cut))
        val edited = cut.copy(messages = listOf(cut.currentMessage.copy(
            parts = listOf(UIMessagePart.Text("edited in place")),
        )))
        val appended = snapshot.copy(messageNodes = snapshot.messageNodes + node("later"))
        val changed = snapshot.copy(messageNodes = snapshot.messageNodes.dropLast(1) + edited)
        val translated = cut.copy(messages = listOf(cut.currentMessage.copy(translation = "translation")))
        assertNull(compressionCommitError(snapshot, snapshot, null, requireTailAnchor = true))
        assertEquals(CompressErrorCodes.CONVERSATION_CHANGED, compressionCommitError(snapshot, appended, null, requireTailAnchor = true))
        assertEquals(CompressErrorCodes.CONVERSATION_CHANGED, compressionCommitError(snapshot, changed, null, requireTailAnchor = true))
        assertNull(compressionCommitError(snapshot, snapshot.copy(messageNodes = snapshot.messageNodes.dropLast(1) + translated),
            null, requireTailAnchor = true))
        assertNull(compressionCommitError(snapshot, appended, null))
    }

    private fun node(text: String, alternatives: Int = 1, favorite: Boolean = false) = MessageNode(
        messages = (0 until alternatives).map { UIMessage.user("$text#$it") },
        selectIndex = alternatives - 1,
        isFavorite = favorite,
    )

    private fun checkpoint(text: String = "summary") =
        UIMessage.user(text).copy(isContextCheckpoint = true).toMessageNode()

    private val nodes = (1..5).map { node("m$it") }

    @Test
    fun `range is everything after the last checkpoint and nothing when it is the last node`() {
        assertEquals(nodes, compressionRange(nodes))
        val withCheckpoint = nodes.take(2) + checkpoint() + nodes.drop(2)
        assertEquals(nodes.drop(2), compressionRange(withCheckpoint))
        assertNull(compressionRange(nodes + checkpoint()))
        assertNull(compressionRange(emptyList()))
    }

    @Test
    fun `keeping recent nodes leaves them out of the range and after the checkpoint`() {
        assertEquals(nodes.take(3), compressionRange(nodes, keepRecent = 2))
        assertEquals(nodes, compressionRange(nodes, keepRecent = 0))
        // 只算上一个检查点之后的节点
        val withCheckpoint = nodes.take(2) + checkpoint() + nodes.drop(2)
        assertEquals(nodes.drop(2).take(2), compressionRange(withCheckpoint, keepRecent = 1))
        // 保留的比新消息还多或一样多：没有可压缩的
        assertNull(compressionRange(nodes, keepRecent = nodes.size))
        assertNull(compressionRange(nodes, keepRecent = nodes.size + 10))
        assertNull(compressionRange(withCheckpoint, keepRecent = 3))
        assertNull(compressionRange(withCheckpoint, keepRecent = 4))
    }

    @Test
    fun `fromOriginal skips earlier checkpoints while keeping cut after the last checkpoint`() {
        val cp1 = checkpoint("s1")
        val cp2 = checkpoint("s2")
        val history = nodes.take(2) + cp1 + nodes.subList(2, 4) + cp2 + listOf(nodes[4])
        assertTrue(hasContextCheckpoint(history))
        assertTrue(!hasContextCheckpoint(nodes))

        // fromOriginal = true takes non-checkpoint originals up to cut, skipping cp1 & cp2
        assertEquals(nodes, compressionRange(history, keepRecent = 0, fromOriginal = true))
        // Keeping only the tail node after cp2 puts cut right after cp2 -> valid
        assertEquals(nodes.take(4), compressionRange(history, keepRecent = 1, fromOriginal = true))
        // Keeping >= 2 nodes would put cut at or before cp2 -> rejected (new checkpoint would be shadowed)
        assertNull(compressionRange(history, keepRecent = 2, fromOriginal = true))
        assertNull(compressionRange(history, keepRecent = 3, fromOriginal = true))
        // Checkpoint at the very end can still be re-summarized from originals when keepRecent = 0
        val trailingCp = nodes + checkpoint("end")
        assertEquals(nodes, compressionRange(trailingCp, keepRecent = 0, fromOriginal = true))
        assertNull(compressionRange(trailingCp, keepRecent = 1, fromOriginal = true))
    }

    @Test
    fun `the checkpoint goes between the summarized part and the kept recent nodes`() {
        val keep = 2
        val cut = nodes.take(nodes.size - keep)
        val updated = conversation(nodes).insertContextCheckpoint(afterNodeId = cut.last().id, summary = "S")!!
        assertEquals(
            nodes.take(3).map { it.id } + updated.messageNodes[3].id + nodes.drop(3).map { it.id },
            updated.messageNodes.map { it.id },
        )
        assertTrue(updated.messageNodes[3].currentMessage.isContextCheckpoint)
        // 提交校验只看切点之前的节点：保留的节点之后怎么变都不影响
        val snapshot = conversation(cut)
        assertNull(compressionCommitError(snapshot, conversation(nodes), busyReason = null))
        assertNull(compressionCommitError(snapshot, conversation(nodes + node("later")), busyReason = null))
    }

    @Test
    fun `cache warm notices a checkpoint inserted before the end of the baseline`() {
        val baseline = nodes.map { it.currentMessage }
        val cut = nodes.take(3)
        val compressed = conversation(nodes).insertContextCheckpoint(afterNodeId = cut.last().id, summary = "S")!!
        assertTrue(compressedAfterBaseline(baseline, compressed.currentMessages))
        // 基线里已有的检查点（更早的压缩）仍然不算
        val earlier = conversation(listOf(checkpoint()) + nodes).currentMessages
        val again = conversation(listOf(checkpoint()) + nodes)
            .insertContextCheckpoint(afterNodeId = nodes[2].id, summary = "S2")!!
        assertTrue(compressedAfterBaseline(earlier, again.currentMessages))
        assertTrue(!compressedAfterBaseline(earlier, earlier + UIMessage.user("next")))
    }

    @Test
    fun `unfinished tool calls in the range block compression`() {
        val pending = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("c1", "write", "{}", approvalState = ToolApprovalState.Pending)),
        ).toMessageNode()
        val done = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("c1", "write", "{}", output = listOf(UIMessagePart.Text("ok")))),
        ).toMessageNode()
        val approved = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("c1", "write", "{}", approvalState = ToolApprovalState.Approved)),
        ).toMessageNode()
        // 免审批但没有输出（中断残留、旧版本的空输出）：不挡压缩
        val staleAuto = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("c1", "silent", "{}")),
        ).toMessageNode()
        assertTrue(listOf(pending).hasUnfinishedToolCalls())
        assertTrue(listOf(approved).hasUnfinishedToolCalls())
        assertTrue(!listOf(done).hasUnfinishedToolCalls())
        assertTrue(!listOf(staleAuto).hasUnfinishedToolCalls())
        assertTrue(!nodes.hasUnfinishedToolCalls())
    }

    @Test
    fun `cache warm stops when a checkpoint is inserted after the baseline`() {
        val baseline = nodes.map { it.currentMessage }
        assertTrue(!compressedAfterBaseline(baseline, baseline))
        assertTrue(!compressedAfterBaseline(baseline, baseline + UIMessage.user("next")))
        assertTrue(compressedAfterBaseline(baseline, baseline + checkpoint().currentMessage))
        // 基线里已有的检查点（更早的压缩）不算
        val earlier = listOf(checkpoint().currentMessage) + baseline
        assertTrue(!compressedAfterBaseline(earlier, earlier + UIMessage.user("next")))
    }

    private fun conversation(nodes: List<MessageNode>, revision: Long = 7, generation: Long = 1) =
        Conversation(assistantId = Uuid.random(), messageNodes = nodes, revision = revision, generation = generation)

    @Test
    fun `commit needs an idle conversation whose summarized range is unchanged`() {
        val snapshot = conversation(nodes)
        assertNull(compressionCommitError(snapshot, snapshot, busyReason = null))
        assertEquals(CompressErrorCodes.CONVERSATION_BUSY, compressionCommitError(snapshot, snapshot, "GENERATING"))
        // 标题、翻译这类写入只升版本，不影响被总结的内容
        assertNull(compressionCommitError(snapshot, snapshot.copy(revision = 8, title = "t"), null))
        // 之后追加的节点（压缩期间被扣住的消息）也不影响
        assertNull(compressionCommitError(snapshot, snapshot.copy(messageNodes = nodes + node("later")), null))
        // 切点没了、范围里删了节点、或切到了别的分支都算变化
        assertEquals(
            CompressErrorCodes.CONVERSATION_CHANGED,
            compressionCommitError(snapshot, snapshot.copy(messageNodes = nodes.dropLast(1)), null),
        )
        assertEquals(
            CompressErrorCodes.CONVERSATION_CHANGED,
            compressionCommitError(snapshot, snapshot.copy(messageNodes = nodes.drop(1)), null),
        )
        val branched = nodes.toMutableList().apply {
            this[1] = this[1].copy(messages = this[1].messages + UIMessage.user("edited"), selectIndex = 1)
        }
        assertEquals(
            CompressErrorCodes.CONVERSATION_CHANGED,
            compressionCommitError(snapshot, snapshot.copy(messageNodes = branched), null),
        )
    }

    @Test
    fun `checkpoint is inserted after the cut and nothing is removed`() {
        val conversation = conversation(nodes + node("later"))
        val updated = conversation.insertContextCheckpoint(afterNodeId = nodes.last().id, summary = "S")!!
        assertEquals(conversation.messageNodes.size + 1, updated.messageNodes.size)
        val inserted = updated.messageNodes[nodes.size]
        assertTrue(inserted.currentMessage.isContextCheckpoint)
        assertEquals("S", inserted.currentMessage.toText())
        assertEquals(conversation.messageNodes, updated.messageNodes.filterNot { it.currentMessage.isContextCheckpoint })
        assertNull(conversation.insertContextCheckpoint(afterNodeId = Uuid.random(), summary = "S"))
    }

    @Test
    fun `request keeps the additional prompt and the kept message count in bounds`() {
        CompressRequest(additionalPrompt = "x".repeat(CompressRequest.MAX_ADDITIONAL_PROMPT))
        assertThrows(IllegalArgumentException::class.java) {
            CompressRequest(additionalPrompt = "x".repeat(CompressRequest.MAX_ADDITIONAL_PROMPT + 1))
        }
        assertEquals(0, CompressRequest().keepRecent)
        assertEquals(CompressRequest.MAX_KEEP_RECENT, CompressRequest(keepRecent = CompressRequest.MAX_KEEP_RECENT).keepRecent)
        assertThrows(IllegalArgumentException::class.java) { CompressRequest(keepRecent = -1) }
        assertThrows(IllegalArgumentException::class.java) {
            CompressRequest(keepRecent = CompressRequest.MAX_KEEP_RECENT + 1)
        }
        assertEquals(50, CompressRequest(carryCount = 50).carryCount)
        assertThrows(IllegalArgumentException::class.java) { CompressRequest(carryCount = 0) }
        assertThrows(IllegalArgumentException::class.java) { CompressRequest(carryCount = 51) }
        assertThrows(IllegalArgumentException::class.java) {
            CompressRequest(carryExcludedNodeIds = (0..CompressRequest.MAX_CARRY_EXCLUDED).map { Uuid.random() }.toSet())
        }
        assertThrows(IllegalArgumentException::class.java) {
            CompressRequest(carryEdits = (0..CompressRequest.MAX_CARRY_EDITS).associate { Uuid.random() to CarriedOriginalEdit("ok") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            CarriedOriginalEdit(userText = "a".repeat(CarriedOriginalEdit.MAX_EDIT_LENGTH + 1))
        }
    }

    @Test
    fun `token cache tracks content mutations isolates streaming ring and packs dual slots safely`() {
        clearMessageTokenCacheForTest()
        val settledTime = LocalDateTime(2026, 12, 1, 12, 0, 0)
        val base = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Initial settled response body."),
                UIMessagePart.Tool("tc1", "read", "{\"path\":\"a.kt\"}"),
                UIMessagePart.ServerTool(
                    toolCallId = "st1",
                    toolName = "web_search",
                    input = JsonObject(mapOf("q" to JsonPrimitive("kotlin coroutines"))),
                    output = JsonObject(mapOf("hits" to JsonPrimitive(3))),
                    status = ServerToolStatus.COMPLETED,
                ),
            ),
            finishedAt = settledTime,
        )

        val est1 = base.estimatedTokens()
        val body1 = base.historyBodyEstimatedTokens()
        assertTrue(est1 > 0 && body1 > est1) // ServerTool counts in historyBodyEstimatedTokens only
        assertTrue(isSettledTokenCachedForTest(base))
        assertFalse(isUnsettledTokenCachedForTest(base))

        // Outer metadata copy hits the same cache key and returns identical dual-slot values.
        val outerCopy = base.copy(stopReason = MessageStopReason.MAX_TOKENS, translation = "译文")
        assertEquals(est1, outerCopy.estimatedTokens())
        assertEquals(body1, outerCopy.historyBodyEstimatedTokens())

        // Editing text or appending tool output invalidates key and reflects new tokens immediately.
        val editedText = base.copy(
            parts = listOf(UIMessagePart.Text("Initial settled response body with extra words appended to grow token count.")) +
                base.parts.drop(1),
        )
        assertTrue(editedText.estimatedTokens() > est1)
        assertTrue(editedText.historyBodyEstimatedTokens() > body1)

        val withToolOutput = base.copy(
            parts = listOf(
                base.parts[0],
                (base.parts[1] as UIMessagePart.Tool).copy(output = listOf(UIMessagePart.Text("file content line 1\nline 2"))),
                base.parts[2],
            ),
        )
        assertTrue(withToolOutput.estimatedTokens() > est1)

        // Empty Text vs Image with same id & partCount == 1 & totalChars == 0 must not collide.
        val sharedId = Uuid.random()
        val emptyTextMsg = UIMessage(id = sharedId, role = MessageRole.USER, parts = listOf(UIMessagePart.Text("")))
        val imageMsg = UIMessage(id = sharedId, role = MessageRole.USER, parts = listOf(UIMessagePart.Image("https://example.com/a.png")))
        assertNotEquals(emptyTextMsg.estimatedTokens(), imageMsg.estimatedTokens())

        // 2,500 streaming frames (finishedAt == null) stay in unsettledCache and never evict settledCache.
        val streamingId = Uuid.random()
        val builder = StringBuilder("chunk")
        repeat(2_500) { step ->
            builder.append(' ').append(step)
            val frame = UIMessage(
                id = streamingId,
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(builder.toString())),
                finishedAt = null,
            )
            assertTrue(frame.estimatedTokens() > 0)
        }
        assertTrue(isSettledTokenCachedForTest(base))

        // Legacy/static assistant message with finishedAt == null is still cached in unsettledCache.
        val legacyAssistant = UIMessage.assistant("Static greeting without finishedAt timestamp")
        assertEquals(legacyAssistant.estimatedTokens(), legacyAssistant.estimatedTokens())
        assertTrue(isUnsettledTokenCachedForTest(legacyAssistant))
    }

    @Test
    fun `estimateCompression single-pass reuse matches standalone planCarriedOriginals across all combinations`() {
        val t1 = LocalDateTime(2026, 12, 1, 10, 0, 0)
        val t2 = LocalDateTime(2026, 12, 1, 10, 5, 0)
        val t3 = LocalDateTime(2026, 12, 1, 10, 10, 0)

        val u1 = UIMessage.user("First user question about architecture").copy(createdAt = t1).toMessageNode()
        val a1 = UIMessage.assistant("First assistant detailed answer").copy(createdAt = t1, finishedAt = t1).toMessageNode()
        val summaryCp = UIMessage.user("Checkpoint summary of turn 1").copy(createdAt = t2, isContextCheckpoint = true).toMessageNode()
        val clearCp = UIMessage(
            role = MessageRole.USER,
            parts = emptyList(),
            createdAt = t2,
            isContextCheckpoint = true,
            checkpointMeta = ContextCheckpointMetadata(kind = ContextCheckpointKind.CLEAR),
        ).toMessageNode()
        val u2 = UIMessage.user("Second user follow-up after checkpoint").copy(createdAt = t3).toMessageNode()
        val a2Plain = UIMessage.assistant("Second assistant reply without usage").copy(createdAt = t3, finishedAt = t3).toMessageNode()
        val a2Reported = UIMessage.assistant("Second assistant reply with server usage").copy(
            createdAt = t3,
            finishedAt = t3,
            lastUsage = TokenUsage(promptTokens = 620, completionTokens = 80, totalTokens = 700),
        ).toMessageNode()
        val u3 = UIMessage.user("Third user message near tail").copy(createdAt = t3).toMessageNode()
        val a3Reported = UIMessage.assistant("Third assistant reply at tail").copy(
            createdAt = t3,
            finishedAt = t3,
            lastUsage = TokenUsage(promptTokens = 800, completionTokens = 110, totalTokens = 910),
        ).toMessageNode()

        val conversations = listOf(
            conversation(listOf(u1, a1, u2, a2Plain, u3)),
            conversation(listOf(u1, a1, u2, a2Reported, u3, a3Reported)),
            conversation(listOf(u1, a1, summaryCp, u2, a2Plain, u3)),
            conversation(listOf(u1, a1, summaryCp, u2, a2Reported, u3, a3Reported)),
            conversation(listOf(u1, a1, clearCp, u2, a2Reported, u3, a3Reported)),
        )

        for (conv in conversations) {
            for (fromOriginal in listOf(false, true)) {
                for (keepRecent in listOf(0, 1, 2)) {
                    for (carryMode in CarryOriginalsMode.entries) {
                        for (budget in listOf(null, 4_000)) {
                            val est = conv.estimateCompression(
                                keepRecent = keepRecent,
                                summaryTokens = 512,
                                budget = budget,
                                fromOriginal = fromOriginal,
                                carryMode = carryMode,
                                carryCount = 2,
                                carryIncludeReplies = true,
                                targetPercent = 60,
                            ) ?: continue

                            val expectedUsage = conv.contextUsage()
                            assertEquals(expectedUsage.tokens, est.beforeTokens)
                            assertEquals(expectedUsage.exact, est.beforeExact)

                            val standalonePlan = planCarriedOriginals(
                                conversation = conv,
                                keepRecent = keepRecent,
                                fromOriginal = fromOriginal,
                                mode = carryMode,
                                count = 2,
                                includeReplies = true,
                                summaryTokens = 512,
                                targetPercent = 60,
                                chatBudget = budget,
                            )
                            assertEquals(standalonePlan, CarriedOriginalsPlan(
                                items = est.carriedItems,
                                totalTokens = est.carriedTokens,
                                excludedCount = est.carriedExcludedCount,
                                skippedForBudget = est.carriedSkippedForBudget,
                                overBudget = est.carriedOverBudget,
                                budgetTokens = standalonePlan.budgetTokens,
                            ))
                        }
                    }
                }
            }
        }
    }
}

class ConversationSessionCompressionTest {
    @Test
    fun `a running compression keeps the session in use and is reported as compressing`() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, {})
        try {
            assertNull(session.compressState.value)
            assertTrue(!session.isCompressing && !session.isInUse)
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { kotlinx.coroutines.awaitCancellation() }
            session.compressJob = job
            assertTrue(session.isCompressing)
            assertTrue(session.isInUse)
            job.start()
            assertTrue(session.isCompressing)
            assertTrue(session.isInUse)
            job.cancel()
            job.join()
            session.compressJob = null
            assertTrue(!session.isCompressing && !session.isInUse)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }
}

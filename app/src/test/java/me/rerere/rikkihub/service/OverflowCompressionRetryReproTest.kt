package me.rerere.rikkihub.service

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.prompts.IN_TURN_CONTINUATION_INSTRUCTION
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.tavern.token.TokenCounter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OverflowCompressionRetryReproTest {
    private val task = UIMessage.user("Continue editing the draft").toMessageNode()
    private val tool = UIMessagePart.Tool(
        toolName = "edit_draft", toolCallId = "call", input = "{}", output = listOf(UIMessagePart.Text("saved")),
    )
    private val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool)).toMessageNode()
    private val oldUser = UIMessage.user("Earlier task").toMessageNode()
    private val oldReply = UIMessage.assistant("Earlier answer").toMessageNode()

    private fun conversation(vararg nodes: MessageNode) =
        Conversation.ofId(Uuid.random()).copy(messageNodes = nodes.toList())

    private fun failure(
        end: MessageNode = reply,
        executed: Boolean = true,
        historical: Boolean = false,
        historicalTail: MessageNode? = null,
    ) = OverflowFailureContext(
        anchorUserMessageId = task.currentMessage.id,
        requestEndNodeId = end.id,
        requestEndMessageId = end.currentMessage.id,
        isHistoricalRegenerate = historical,
        midTurnAfterToolExecution = executed,
        frozenTurn = null,
        historicalTail = historicalTail?.let { it.id to it.currentMessage.id },
    )

    private fun checkpoint(kind: ContextCheckpointKind, inTurn: Boolean = false) =
        UIMessage.user("Existing checkpoint").copy(
            isContextCheckpoint = true,
            checkpointMeta = ContextCheckpointMetadata(
                kind = kind, inTurnContinuation = inTurn, anchorUserMessageId = task.currentMessage.id.toString(),
            ),
        ).toMessageNode()

    @Test
    fun `old history is compressed first if the current turn fits`() {
        val current = conversation(oldUser, oldReply, task, reply)
        val expected = OverflowRetryPlan.Ready(OverflowRetryStage.HISTORY_BEFORE_TURN, 2, task.currentMessage.id)
        val exactBudget = listOf(task, reply).sumOf { it.currentMessage.estimatedTokens() }
        assertEquals(expected, planOverflowRetry(current, failure(), null, forceInTurn = false))
        assertEquals(expected, planOverflowRetry(current, failure(), exactBudget, forceInTurn = false))
    }

    @Test
    fun `an oversized tool turn skips old history and can be compressed on the first turn`() {
        val expected = OverflowRetryPlan.Ready(
            OverflowRetryStage.IN_TURN_CONTINUATION, 0, task.currentMessage.id, task.id, task.currentMessage.toText(),
        )
        assertEquals(expected, planOverflowRetry(conversation(oldUser, oldReply, task, reply), failure(), 1, false))
        assertEquals(expected, planOverflowRetry(conversation(oldUser, oldReply, task, reply), failure(), null, true))
        assertEquals(expected, planOverflowRetry(conversation(task, reply), null, null, false))
    }

    @Test
    fun `the first turn needs executed tools and live failure data takes precedence over old results`() {
        val rejected = OverflowRetryPlan.Rejected(CompressErrorCodes.TURN_NOT_COMPRESSIBLE)
        assertEquals(rejected, planOverflowRetry(conversation(task), failure(task, executed = false), 1, false))
        assertEquals(rejected, planOverflowRetry(conversation(task, reply), failure(executed = false), 1, false))
        assertEquals(
            OverflowRetryPlan.Rejected(CompressErrorCodes.NOTHING_TO_COMPRESS),
            planOverflowRetry(conversation(), null, null, false),
        )
    }

    @Test
    fun `pending denied and unavailable tools cannot qualify a persisted reply for continuation`() {
        val tools = listOf(
            listOf(tool, tool.copy(toolCallId = "pending", output = emptyList(), approvalState = ToolApprovalState.Pending)),
            listOf(tool.copy(approvalState = ToolApprovalState.Denied())),
            listOf(tool.copy(output = listOf(UIMessagePart.Text("""{"status":"unavailable"}""")))),
        )
        for (parts in tools) {
            assertFalse(reply.currentMessage.copy(parts = parts).isMidTurnAfterToolExecution())
        }
    }

    @Test
    fun `overflow after a continuation inherits the original task only within active context`() {
        val cp = checkpoint(ContextCheckpointKind.OVERFLOW_RETRY, inTurn = true)
        val expected = OverflowRetryPlan.Ready(
            OverflowRetryStage.IN_TURN_CONTINUATION, 0, task.currentMessage.id, task.id, task.currentMessage.toText(),
        )
        assertEquals(expected, planOverflowRetry(conversation(task, cp, reply), failure(), null, false))
        assertEquals(
            expected.copy(continuationTaskNodeId = null, continuationTaskText = null),
            planOverflowRetry(conversation(task, checkpoint(ContextCheckpointKind.CLEAR), cp, reply), failure(), null, false),
        )
        assertEquals(
            OverflowRetryPlan.Rejected(CompressErrorCodes.TURN_NOT_COMPRESSIBLE),
            planOverflowRetry(conversation(task, cp), failure(cp), null, false),
        )
        assertEquals(
            OverflowRetryPlan.Rejected(CompressErrorCodes.TURN_NOT_COMPRESSIBLE),
            planOverflowRetry(conversation(task, cp, reply), failure(executed = false), null, false),
        )
    }

    @Test
    fun `ordinary and clear checkpoints never revive an old user task`() {
        val rejected = OverflowRetryPlan.Rejected(CompressErrorCodes.TURN_NOT_COMPRESSIBLE)
        assertEquals(rejected, planOverflowRetry(conversation(task, checkpoint(ContextCheckpointKind.MANUAL), reply), null, null, false))
        assertEquals(rejected, planOverflowRetry(conversation(task, checkpoint(ContextCheckpointKind.CLEAR), reply), null, null, false))
        assertEquals(rejected, planOverflowRetry(conversation(task, checkpoint(ContextCheckpointKind.OVERFLOW_RETRY), reply), null, null, false))
    }

    @Test
    fun `historical regeneration only compresses history before the failed request`() {
        val laterUser = UIMessage.user("A later request").toMessageNode()
        val laterReply = UIMessage.assistant("A later answer").toMessageNode()
        val failed = failure(end = task, historical = true, historicalTail = laterReply)
        assertEquals(
            OverflowRetryPlan.Ready(OverflowRetryStage.HISTORY_BEFORE_TURN, 4, task.currentMessage.id),
            planOverflowRetry(conversation(oldUser, oldReply, task, reply, laterUser, laterReply), failed, 1, false),
        )
        assertEquals(
            OverflowRetryPlan.Rejected(CompressErrorCodes.TURN_NOT_COMPRESSIBLE),
            planOverflowRetry(conversation(task, reply, laterUser, laterReply), failed, null, false),
        )
        assertEquals(
            OverflowRetryPlan.Rejected(CompressErrorCodes.TURN_NOT_COMPRESSIBLE),
            planOverflowRetry(conversation(oldUser, oldReply, task, reply, laterUser, laterReply), failed, null, true),
        )
    }

    @Test
    fun `a changed tail node or selected message rejects the stale failure`() {
        val alternate = reply.copy(messages = reply.messages + UIMessage.assistant("alternate"), selectIndex = 1)
        val rejected = OverflowRetryPlan.Rejected(CompressErrorCodes.CONVERSATION_CHANGED)
        assertEquals(rejected, planOverflowRetry(conversation(task, reply, oldUser), failure(), null, false))
        assertEquals(rejected, planOverflowRetry(conversation(task, alternate), failure(), null, false))
        assertEquals(
            rejected,
            planOverflowRetry(conversation(task, alternate), failure(task, historical = true, historicalTail = reply), null, false),
        )
    }

    @Test
    fun `continuation carries one bounded copy of the original task even in recent mode`() {
        val text = "Continue editing the draft. " + "🐈 alpha beta ".repeat(500)
        val request = CompressRequest(inTurnContinuation = true, continuationTaskNodeId = task.id, continuationTaskText = text)
        val duplicate = CarriedOriginalItem(task.id, "DUPLICATE", "DUPLICATE REPLY", 4, false)
        val oversized = CarriedOriginalItem(oldUser.id, "oversized ".repeat(500), null, 500, false)
        val (checkpoint, count) = buildInTurnCheckpoint("Summary", listOf(duplicate, oversized), request, 160)
        assertEquals(1, count)
        assertTrue(checkpoint.contains("Continue editing the draft."))
        assertTrue(checkpoint.contains("…"))
        assertTrue(checkpoint.endsWith(IN_TURN_CONTINUATION_INSTRUCTION))
        assertTrue(TokenCounter.count(checkpoint) + 4 <= 160)
        assertFalse(checkpoint.contains("DUPLICATE"))
        assertFalse(checkpoint.contains("oversized"))
    }

    @Test
    fun `automatic overflow recovery allows one history attempt and one continuation for the same task`() = runBlocking {
        val current = conversation(oldUser, oldReply, task, reply)
        val session = ConversationSession(current.id, current, this, {})
        try {
            synchronized(session) {
                val failed = failure()
                session.lastOverflowFailure = failed
                val history = checkNotNull(session.automaticOverflowRetryPlan(failed, null))
                assertEquals(OverflowRetryStage.HISTORY_BEFORE_TURN, history.stage)
                session.recordAutomaticOverflowRetry(history)

                session.lastOverflowFailure = null
                assertTrue(session.autoOverflowHistoryUsed)
                val continuation = checkNotNull(session.automaticOverflowRetryPlan(failed, null))
                assertEquals(OverflowRetryStage.IN_TURN_CONTINUATION, continuation.stage)
                session.recordAutomaticOverflowRetry(continuation)
                assertNull(session.automaticOverflowRetryPlan(failed, null))

                session.resetOverflowRetry()
                assertEquals(OverflowRetryStage.HISTORY_BEFORE_TURN, session.automaticOverflowRetryPlan(failed, null)?.stage)
            }
        } finally {
            session.cleanup()
        }
    }

    @Test
    fun `automatic continuation used first ends automatic recovery for that task`() = runBlocking {
        val current = conversation(oldUser, oldReply, task, reply)
        val session = ConversationSession(current.id, current, this, {})
        try {
            synchronized(session) {
                val failed = failure()
                val continuation = checkNotNull(session.automaticOverflowRetryPlan(failed, 1))
                assertEquals(OverflowRetryStage.IN_TURN_CONTINUATION, continuation.stage)
                session.recordAutomaticOverflowRetry(continuation)
                assertFalse(session.autoOverflowHistoryUsed)
                assertNull(session.automaticOverflowRetryPlan(failed, null))
            }
        } finally {
            session.cleanup()
        }
    }

    @Test
    fun `switching the selected task branch does not replenish automatic retry quota`() = runBlocking {
        val current = conversation(oldUser, oldReply, task, reply)
        val session = ConversationSession(current.id, current, this, {})
        try {
            synchronized(session) {
                val history = checkNotNull(session.automaticOverflowRetryPlan(failure(), null))
                session.recordAutomaticOverflowRetry(history)
                val alternate = UIMessage.user("Continue with this version")
                val alternateTask = task.copy(messages = task.messages + alternate, selectIndex = 1)
                session.updateState { it.copy(messageNodes = listOf(oldUser, oldReply, alternateTask, reply)) }
                session.lastOverflowFailure = null
                val alternateFailure = failure().copy(anchorUserMessageId = alternate.id)
                assertEquals(OverflowRetryStage.IN_TURN_CONTINUATION,
                    session.automaticOverflowRetryPlan(alternateFailure, null)?.stage)
                assertEquals(task.currentMessage.id, session.autoOverflowAnchorId)
            }
        } finally {
            session.cleanup()
        }
    }

    @Test
    fun `standalone continuation represents non-text tool results with placeholders`() {
        val withImage = reply.copy(messages = listOf(reply.currentMessage.copy(parts = listOf(
            tool.copy(output = listOf(UIMessagePart.Image(url = "https://example.invalid/tool-image"))),
        ))))
        val range = listOf(task, withImage)
        assertTrue(range.hasNonTextMediaInRange())
        val serialized = serializeForChunkedCompression(range, includeToolMedia = true).last()
        assertTrue(serialized.contains("Output: [Image]"))
        assertFalse(serialized.contains("example.invalid"))
    }

    @Test
    fun `temporary compression failures and cancellation keep the retry action on the original branch`() {
        val request = CompressRequest(retryMessageId = task.currentMessage.id)
        val nodes = listOf(task, reply)
        val failed = CompressState(CompressStatus.FAILED, CompressOrigin.WEB, startedAt = 0, errorCode = CompressErrorCodes.REQUEST_TIMEOUT)
        val cancelled = failed.copy(status = CompressStatus.CANCELLED, errorCode = null)
        assertEquals(ChatErrorSolution.CompressAndRetry, overflowCompressionRetrySolution(request, failed, failure(), nodes))
        assertEquals(ChatErrorSolution.CompressAndRetry, overflowCompressionRetrySolution(request, cancelled, failure(), nodes))
        assertNull(overflowCompressionRetrySolution(request, failed, null, nodes))
        assertNull(overflowCompressionRetrySolution(request, failed, failure(), nodes + oldUser))
        assertNull(overflowCompressionRetrySolution(request, failed.copy(errorCode = CompressErrorCodes.TURN_NOT_COMPRESSIBLE), failure(), nodes))
        assertNull(overflowCompressionRetrySolution(request, failed.copy(errorCode = CompressErrorCodes.NOTHING_TO_COMPRESS), failure(), nodes))
        assertNull(overflowCompressionRetrySolution(CompressRequest(), failed, failure(), nodes))
    }

    @Test
    fun `registering a lazy compression job immediately marks the session as compressing`() = runBlocking {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), this, {})
        val job = launch(start = CoroutineStart.LAZY) { error("The compression job must stay unstarted") }
        try {
            synchronized(session) { session.compressJob = job }

            assertTrue("A registered compression job already owns the slot", session.isCompressing)
            assertTrue(session.isInUse)
        } finally {
            job.cancelAndJoin()
            session.cleanup()
        }
    }
}

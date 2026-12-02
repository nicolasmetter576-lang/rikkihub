package me.rerere.rikkihub.ui.floating

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.GenerationPhase
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.service.AssistiveChatActivity
import me.rerere.rikkihub.ui.floating.assistive.AssistiveBallStatus
import me.rerere.rikkihub.ui.floating.assistive.assistiveBallStatus
import me.rerere.rikkihub.service.MessageQueueState
import me.rerere.rikkihub.service.QueuedMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class FloatingChatUiStateTest {
    private fun state(
        conversation: Conversation,
        replyMessageId: Uuid?,
        generating: Boolean = false,
        queue: MessageQueueState = MessageQueueState(),
        error: ChatError? = null,
    ) = buildFloatingChatUiState(
        conversation = conversation,
        replyMessageId = replyMessageId,
        generating = generating,
        compressing = false,
        processingStatus = null,
        queue = queue,
        error = error,
    )

    private fun pendingToolReply() = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Tool(
                toolCallId = "1",
                toolName = "shell",
                input = "{}",
                approvalState = ToolApprovalState.Pending
            )
        ),
    )

    // 重新生成较早的助手消息：回复写回那个节点的新分支，后面的节点保留
    private fun regenerated(newBranch: UIMessage, selectIndex: Int = 1): Conversation {
        val node =
            MessageNode(messages = listOf(UIMessage.assistant("old answer"), newBranch), selectIndex = selectIndex)
        return Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(
                UIMessage.user("first").toMessageNode(),
                node,
                UIMessage.user("second").toMessageNode(),
                UIMessage.assistant("tail answer").toMessageNode(),
            )
        )
    }

    @Test
    fun `regenerating an earlier reply previews that reply instead of the tail`() {
        val reply = UIMessage.assistant("new answer")
        val state = state(regenerated(reply), reply.id, generating = true)
        assertEquals("new answer", state.preview)
        assertEquals(GenerationPhase.Writing("new answer"), state.phase)
    }

    @Test
    fun `switching the node back to the old branch keeps previewing the generating reply`() {
        val reply = UIMessage.assistant("new answer")
        val state = state(regenerated(reply, selectIndex = 0), reply.id, generating = true)
        assertEquals("new answer", state.preview)
    }

    @Test
    fun `pending approval in an earlier node is reported`() {
        val reply = pendingToolReply()
        val conversation = regenerated(reply)
        assertEquals(listOf("1"), state(conversation, reply.id).pendingTools.map { it.toolCallId })
        // 即使不知道本轮写的是哪条消息，审批也不能漏
        assertEquals(1, state(conversation, replyMessageId = null).pendingTools.size)
    }

    @Test
    fun `new turn without output yet does not show the previous reply`() {
        val state = state(regenerated(UIMessage.assistant("new answer")), replyMessageId = null, generating = true)
        assertFalse(state.hasReply)
        assertEquals("", state.preview)
    }

    @Test
    fun `cli approval asked in the middle of a running turn is shown while generating`() {
        val reply = pendingToolReply()
        val state = state(regenerated(reply), reply.id, generating = true)
        assertTrue(state.generating)
        assertEquals(listOf("1"), state.pendingTools.map { it.toolCallId })
        assertFalse(state.failed)
    }

    @Test
    fun `reasoning is previewed until the reply text starts`() {
        val thinking = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning(reasoning = "  pondering  ", finishedAt = null)),
        )
        val state = state(regenerated(thinking), thinking.id, generating = true)
        assertEquals("pondering", state.preview)
        assertTrue(state.previewIsReasoning)

        val writing = thinking.copy(parts = thinking.parts + UIMessagePart.Text("answer"))
        val written = state(regenerated(writing), writing.id, generating = true)
        assertEquals("answer", written.preview)
        assertFalse(written.previewIsReasoning)
    }

    @Test
    fun `error only counts as failed once the turn stopped`() {
        val reply = UIMessage.assistant("partial")
        val error = ChatError(error = IllegalStateException("boom"))
        assertFalse(state(regenerated(reply), reply.id, generating = true, error = error).failed)
        assertTrue(state(regenerated(reply), reply.id, generating = false, error = error).failed)
    }

    @Test
    fun `queue size and pause come from the message queue`() {
        val queue = MessageQueueState(
            messages = listOf(
                QueuedMessage(parts = listOf(UIMessagePart.Text("a"))),
                QueuedMessage(parts = listOf(UIMessagePart.Text("b"))),
            ),
            paused = true,
        )
        val state = state(regenerated(UIMessage.assistant("x")), null, queue = queue)
        assertEquals(2, state.queuedCount)
        assertTrue(state.queuePaused)
    }

    @Test
    fun `long reply preview keeps only the tail starting at a line break`() {
        val head = "head line\n".repeat(400)
        val tail = "last line"
        val preview = previewTail(head + tail)
        assertTrue(preview.length <= 3000)
        assertTrue(preview.endsWith(tail))
        assertTrue(preview.startsWith("head line") || preview.startsWith(tail))
        assertEquals("short", previewTail("short"))
    }

    @Test
    fun `turn error ignores earlier turns, other conversations and errors that leave the reply intact`() {
        val id = Uuid.random()
        val other = Uuid.random()
        val old = ChatError(error = IllegalStateException("old"), conversationId = id, timestamp = 100)
        val elsewhere = ChatError(error = IllegalStateException("x"), conversationId = other, timestamp = 300)
        val title = ChatError(error = IllegalStateException("title"), conversationId = id, timestamp = 400, affectsReply = false)
        assertEquals(null, turnError(listOf(old, elsewhere, title), id, since = 200))
        assertEquals(null, turnError(listOf(old), id, since = null))

        val failed = ChatError(error = IllegalStateException("boom"), conversationId = id, timestamp = 250)
        assertEquals(failed, turnError(listOf(old, failed, elsewhere, title), id, since = 200))
    }

    @Test
    fun `ball status prioritizes failed turn over approval over generation`() {
        val id = Uuid.random()
        val active = AssistiveChatActivity(generating = setOf(id), awaitingApproval = setOf(id))
        assertEquals(AssistiveBallStatus.ERROR, assistiveBallStatus(failed = true, active))
        assertEquals(AssistiveBallStatus.APPROVAL, assistiveBallStatus(failed = false, active))
        assertEquals(AssistiveBallStatus.GENERATING, assistiveBallStatus(failed = false, active.copy(awaitingApproval = emptySet())))
        assertEquals(AssistiveBallStatus.IDLE, assistiveBallStatus(failed = false, AssistiveChatActivity()))
    }

    @Test
    fun `multi-turn messages include full conversation, strip rk-title, handle checkpoints and attachments`() {
        val longBody = "Section line\n".repeat(400) + "Final paragraph"
        val user1 = UIMessage.user("Hi there")
        val reply1 = UIMessage.assistant("First reply\n<rk-title>Greeting</rk-title>")
        val checkpoint = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("Compressed summary")),
            isContextCheckpoint = true,
            checkpointMeta = ContextCheckpointMetadata(kind = ContextCheckpointKind.MANUAL),
        )
        val userDoc = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Document(url = "file:///tmp/notes.md", fileName = "notes.md")),
        )
        val synthetic = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("internal")),
            isSynthetic = true,
        )
        val streamingReply = UIMessage.assistant("$longBody\n<rk-ti")
        val conversation = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(
                user1.toMessageNode(),
                reply1.toMessageNode(),
                checkpoint.toMessageNode(),
                userDoc.toMessageNode(),
                synthetic.toMessageNode(),
                streamingReply.toMessageNode(),
            )
        )

        val state = state(conversation, streamingReply.id, generating = true)
        assertEquals(5, state.messages.size)
        assertEquals("Hi there", state.messages[0].text)
        assertEquals("First reply", state.messages[1].text)
        assertEquals(ContextCheckpointKind.MANUAL, state.messages[2].checkpointKind)
        assertEquals("Compressed summary", state.messages[2].text)
        assertEquals(listOf("notes.md"), state.messages[3].attachments)
        assertTrue(state.messages[4].isStreaming)
        assertEquals(longBody, state.messages[4].text)
        assertTrue(state.messages[4].text.length > 3000)
    }

    @Test
    fun `regenerating earlier branch uses replyMessageId and truncates stale trailing turns`() {
        val reply = UIMessage.assistant("branched reply")
        val state = state(regenerated(reply, selectIndex = 0), reply.id, generating = true)
        assertEquals(2, state.messages.size)
        assertEquals("first", state.messages[0].text)
        assertEquals("branched reply", state.messages[1].text)
        assertTrue(state.messages[1].isStreaming)
    }

    @Test
    fun `floating markdown ast parser handles gfm headings, tables, code fences and partial markdown`() {
        val sample = """
            # Title
            **Bold** and `code` and [link](https://example.com)

            | Col1 | Col2 |
            | --- | --- |
            | A | B |

            ```kotlin
            val x = 1
        """.trimIndent()
        val ast = parseFloatingMarkdownAst(sample)
        assertNotNull(ast)
        assertTrue(ast.children.isNotEmpty())
    }

    @Test
    fun `strip mode omits message list construction while keeping preview and phase intact`() {
        val reply = UIMessage.assistant("streaming chunk")
        val conversation = regenerated(reply)
        val stripState = buildFloatingChatUiState(
            conversation = conversation,
            replyMessageId = reply.id,
            generating = true,
            compressing = false,
            processingStatus = "Thinking",
            queue = MessageQueueState(),
            error = null,
            includeMessages = false,
        )
        assertTrue(stripState.messages.isEmpty())
        assertEquals("streaming chunk", stripState.preview)
        assertEquals(GenerationPhase.Writing("streaming chunk"), stripState.phase)
    }

    @Test
    fun `message item cache reuses unchanged historical turns across streaming chunks`() {
        val cache = FloatingMessageItemCache()
        val user1 = UIMessage.user("Question 1").toMessageNode()
        val reply1 = UIMessage.assistant("Answer 1").toMessageNode()
        val user2 = UIMessage.user("Question 2").toMessageNode()
        val chunk1 = UIMessage.assistant("Part 1")
        val conv1 = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(user1, reply1, user2, chunk1.toMessageNode()),
        )

        val firstPass = buildFloatingChatUiState(
            conversation = conv1,
            replyMessageId = chunk1.id,
            generating = true,
            compressing = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = null,
            includeMessages = true,
            messageCache = cache,
        ).messages

        val chunk2 = chunk1.copy(parts = listOf(UIMessagePart.Text("Part 1 + Part 2")))
        val conv2 = conv1.copy(
            messageNodes = listOf(user1, reply1, user2, chunk2.toMessageNode()),
        )
        val secondPass = buildFloatingChatUiState(
            conversation = conv2,
            replyMessageId = chunk2.id,
            generating = true,
            compressing = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = null,
            includeMessages = true,
            messageCache = cache,
        ).messages

        assertEquals(4, secondPass.size)
        assertSame(firstPass[0], secondPass[0])
        assertSame(firstPass[1], secondPass[1])
        assertSame(firstPass[2], secondPass[2])
        assertNotSame(firstPass[3], secondPass[3])
        assertEquals("Part 1 + Part 2", secondPass[3].text)
        assertTrue(secondPass[3].isStreaming)

        val settledPass = buildFloatingChatUiState(
            conversation = conv2,
            replyMessageId = null,
            generating = false,
            compressing = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = null,
            includeMessages = true,
            messageCache = cache,
        ).messages
        assertSame(firstPass[0], settledPass[0])
        assertFalse(settledPass[3].isStreaming)
    }

    @Test
    fun `streaming floating markdown parse does not pollute settled ast cache`() {
        clearFloatingMarkdownCache()
        try {
            val settled = "Settled **reply**"
            parseFloatingMarkdownAst(settled, cacheable = true)
            assertTrue(isFloatingMarkdownCached(settled))

            val streamingPrefix = "Streaming **pref"
            val ast = parseFloatingMarkdownAst(streamingPrefix, cacheable = false)
            assertNotNull(ast)
            assertFalse(isFloatingMarkdownCached(streamingPrefix))
            assertTrue(isFloatingMarkdownCached(settled))
        } finally {
            clearFloatingMarkdownCache()
        }
    }
}

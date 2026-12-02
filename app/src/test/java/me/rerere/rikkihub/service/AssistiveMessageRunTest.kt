package me.rerere.rikkihub.service

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.assistive.AssistivePostAction
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AssistiveMessageRunTest {
    private val defaultModel = Model(modelId = "default", contextLength = 80_000)
    private val boundModel = Model(modelId = "specific", contextLength = 16_000)
    private val provider = ProviderSetting.OpenAI(models = listOf(boundModel))
    private val defaultProvider = ProviderSetting.OpenAI(models = listOf(defaultModel))
    private val assistant = Assistant(chatModelId = defaultModel.id, maxTokens = 1_000)
    private val settings = Settings(providers = listOf(provider, defaultProvider))
    private val conversation = Conversation.ofId(Uuid.random(), assistantId = assistant.id)
    private val pendingTool = UIMessagePart.Tool("tool-1", "test", "{}", approvalState = ToolApprovalState.Pending)

    @Test fun queueAndApprovalContinuationUseTheDispatchedModelAndBudget() = runBlocking {
        val session = ConversationSession(conversation.id, conversation, this, onIdle = {})
        val first = QueuedMessage(parts = listOf(UIMessagePart.Text("instruction")), modelOverrideId = boundModel.id, literalInput = true)
        val second = QueuedMessage(parts = listOf(UIMessagePart.Text("follow-up")), modelOverrideId = defaultModel.id)
        session.messageQueue.enqueue(first)
        session.messageQueue.enqueue(second)
        session.messageQueue.beginEdit(first.id)
        assertNull(session.messageQueue.peekNext())
        session.messageQueue.finishEdit(first.id, listOf(UIMessagePart.Text("edited")))
        val pending = requireNotNull(session.messageQueue.peekNext())
        assertTrue(pending.literalInput)
        assertEquals(first.runId, pending.runId)
        assertNotEquals(first.runId, second.runId)
        assertEquals(14_200, chatInputBudget(settings, assistant, pending.modelOverrideId) { "missing" })
        assertEquals(75_000, chatInputBudget(settings, assistant, null) { "missing" })

        session.bindModel(defaultModel.id)
        session.beginMessageRun(requireNotNull(session.messageQueue.takeNext()))
        val awaiting = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pendingTool))
        session.updateState { it.copy(messageNodes = listOf(awaiting.toMessageNode())) }
        assertNull(session.finishMessageRun(first.runId, session.state.value, awaiting))
        assertEquals(first.runId, session.activeMessageRun?.runId)
        assertEquals(second.runId, session.messageQueue.peekNext()?.runId)
        val continuation = requireNotNull(session.generationModelOverrideId())
        assertEquals(boundModel, requireAssistiveChatModel(settings, continuation) { "missing" })
        assertEquals(14_200, chatInputBudget(settings, assistant, continuation) { "missing" })

        session.discardMessageRun(first.runId)
        session.beginMessageRun(requireNotNull(session.messageQueue.takeNext()))
        assertEquals(defaultModel.id, session.generationModelOverrideId())
    }

    @Test fun missingDisabledOrNonChatBindingsFailInsteadOfUsingTheDefault() {
        val invalidSettings = listOf(
            settings.copy(providers = listOf(defaultProvider)),
            settings.copy(providers = listOf(provider.copy(enabled = false), defaultProvider)),
            settings.copy(providers = listOf(provider.copy(models = listOf(boundModel.copy(type = ModelType.IMAGE))), defaultProvider)),
        )
        for (current in invalidSettings) {
            val modelError = runCatching { requireAssistiveChatModel(current, boundModel.id) { "Rebind the chat model" } }.exceptionOrNull()
            val budgetError = runCatching { chatInputBudget(current, assistant, boundModel.id) { "Rebind the chat model" } }.exceptionOrNull()
            assertTrue(modelError is AssistiveBindingException)
            assertTrue(budgetError is AssistiveBindingException)
            assertEquals("Rebind the chat model", modelError?.message)
            assertEquals("Rebind the chat model", budgetError?.message)
        }
    }

    @Test fun aModelRemovedAfterDispatchLeavesTheOriginalItemAtTheFrontWhenPaused() {
        val queue = MessageQueue()
        val first = QueuedMessage(parts = listOf(UIMessagePart.Text("instruction")), modelOverrideId = boundModel.id)
        val later = QueuedMessage(parts = listOf(UIMessagePart.Text("follow-up")))
        queue.enqueue(first)
        queue.enqueue(later)
        val dispatched = requireNotNull(queue.takeNext())
        val latest = settings.copy(providers = listOf(defaultProvider))
        val failure = runCatching {
            requireAssistiveChatModel(latest, requireNotNull(dispatched.modelOverrideId)) { "Rebind the chat model" }
        }.exceptionOrNull()
        assertTrue(failure is AssistiveBindingException)
        queue.returnToFront(dispatched)
        queue.pause()
        assertNull(queue.takeNext())
        assertEquals(listOf(first.runId, later.runId), queue.state.value.messages.map { it.runId })
        queue.resume()
        assertEquals(first.runId, queue.takeNext()?.runId)
    }

    @Test fun thePersistedBindingSurvivesSessionReload() = runBlocking {
        val session = ConversationSession(conversation.id, conversation, this, onIdle = {})
        val sent = UIMessage.user("literal").copy(literalInput = true, chatModelOverrideId = boundModel.id)
        val stored = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(sent))
        session.initialize { conversation.copy(messageNodes = listOf(stored.toMessageNode())) }
        assertTrue(stored.literalInput)
        assertEquals(boundModel.id, session.modelOverrideId)
        assertEquals(boundModel.id, session.generationModelOverrideId())
    }

    @Test fun postActionWaitsForApprovalAndSuccessfulPersistenceAndClaimsTheRunOnce() = runBlocking {
        val session = ConversationSession(conversation.id, conversation, this, onIdle = {})
        val queued = QueuedMessage(parts = listOf(UIMessagePart.Text("question")), postAction = AssistivePostAction.COPY_RESULT)
        session.beginMessageRun(queued)
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Reasoning("private reasoning"),
            UIMessagePart.Text("first"),
            pendingTool,
            UIMessagePart.Text("second"),
        ))
        session.updateState { it.copy(messageNodes = listOf(reply.toMessageNode())) }
        assertNull(session.finishMessageRun(queued.runId, session.state.value, reply))

        val finished = reply.copy(parts = reply.parts.map {
            if (it == pendingTool) pendingTool.copy(output = listOf(UIMessagePart.Text("tool output"))) else it
        })
        session.updateState { it.copy(messageNodes = listOf(finished.toMessageNode())) }
        var saved = false
        val stored = session.finishGenerationAfterStream(null, save = { saved = true }, onSaveFailure = { throw it })
        assertTrue(saved)
        val storedReply = stored.currentMessages.single()
        assertNull(session.finishMessageRun(Uuid.random(), stored, storedReply))
        assertEquals(AssistivePostAction.COPY_RESULT to "first\nsecond", session.finishMessageRun(queued.runId, stored, storedReply))
        assertNull(session.finishMessageRun(queued.runId, stored, storedReply))
        assertNull(session.activeMessageRun)
    }

    @Test fun cancelledAndBlankRunsProduceNoAction() = runBlocking {
        val session = ConversationSession(conversation.id, conversation, this, onIdle = {})
        val queued = QueuedMessage(parts = listOf(UIMessagePart.Text("question")), postAction = AssistivePostAction.SAVE_AS_NOTE)
        session.beginMessageRun(queued)
        val reply = UIMessage.assistant("finished")
        session.discardMessageRun(queued.runId)
        assertNull(session.finishMessageRun(queued.runId, conversation, reply))

        val blankRun = queued.copy(runId = Uuid.random())
        session.beginMessageRun(blankRun)
        val blank = reply.copy(parts = listOf(UIMessagePart.Reasoning("thoughts"), UIMessagePart.Text("  ")))
        assertNull(session.finishMessageRun(blankRun.runId, conversation, blank))
        assertFalse(session.isInUse)
    }
}

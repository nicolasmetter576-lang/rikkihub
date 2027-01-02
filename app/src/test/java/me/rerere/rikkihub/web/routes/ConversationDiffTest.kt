package me.rerere.rikkihub.web.routes

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkihub.data.freehand.ContextDisplay
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.service.ConversationSession
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.dto.ErrorEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.TestTimeSource
import kotlin.uuid.Uuid

@OptIn(ExperimentalTime::class)
class ConversationDiffTest {
    @Test
    fun displayChangesAndRestoreEmitSnapshotsWithoutMutatingMessages() = runTest {
        val original = UIMessage.user("original")
        val chat = Conversation(assistantId = DEFAULT_ASSISTANT_ID, messageNodes = listOf(original.toMessageNode()))
        val payload = ConversationStreamPayload.Conversation(chat, false)
        val display = ContextDisplay(collapsed = setOf(original.id.toString()))
        val snapshots = mutableListOf<String>()
        emitConversationStream(chat.id, null, { null }, { 0L },
            flowOf(payload, payload.copy(contextDisplay = display), payload)) { event, data ->
            assertEquals("snapshot", event)
            snapshots += data
        }
        assertEquals(3, snapshots.size)
        val views = snapshots.map { JsonInstant.parseToJsonElement(it).jsonObject.getValue("conversation").jsonObject }
        assertEquals(listOf(false, true, false), views.map { "contextDisplay" in it })
        assertEquals(1, views.map { it.getValue("messages") }.distinct().size)
    }


    @Test
    fun `finishGeneration preserves unchanged historical nodes and sameMetadataAs ignores updateAt`() = runBlocking {
        val convId = Uuid.random()
        val settledHistory = (1..50).map { idx ->
            if (idx % 2 == 1) UIMessage.user("u$idx").toMessageNode()
            else UIMessage.assistant("a$idx").toMessageNode()
        }
        val initial = Conversation(
            id = convId,
            assistantId = DEFAULT_ASSISTANT_ID,
            messageNodes = settledHistory,
            createAt = Instant.ofEpochMilli(1_000L),
            updateAt = Instant.ofEpochMilli(1_000L),
        )
        val session = ConversationSession(
            id = convId,
            initial = initial,
            scope = CoroutineScope(Job()),
            onIdle = {},
        )
        try {
            // Case 1: No open Reasoning parts anywhere -> identical messageNodes list reference!
            val finishedClean = session.finishGeneration(save = {})
            assertSame(initial.messageNodes, finishedClean.messageNodes)
            assertTrue(initial.sameMetadataAs(finishedClean))
            assertEquals(emptyList<Int>(), initial.changedNodeIndices(finishedClean))

            // Case 2: Last node has an open Reasoning part -> only last node is copied; all 50 earlier nodes keep === identity.
            val openReasoningNode = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Reasoning(reasoning = "unfinished thought", finishedAt = null),
                    UIMessagePart.Text("partial answer"),
                ),
            ).toMessageNode()
            val beforeStop = session.updateState {
                it.copy(messageNodes = settledHistory + openReasoningNode)
            }
            val finishedStopped = session.finishGeneration(save = {})
            assertTrue(beforeStop.sameMetadataAs(finishedStopped))
            for (i in settledHistory.indices) {
                assertSame(beforeStop.messageNodes[i], finishedStopped.messageNodes[i])
            }
            assertEquals(listOf(50), beforeStop.changedNodeIndices(finishedStopped))
            val closedReasoning = finishedStopped.messageNodes.last().currentMessage.parts
                .filterIsInstance<UIMessagePart.Reasoning>().single()
            assertNotNull(closedReasoning.finishedAt)
        } finally {
            session.cleanup()
        }
    }

    @Test
    fun `emitConversationStream coalesces rapid streaming frames within 30ms and emits single node update on finish`() = runTest {
        val convId = Uuid.random()
        val clock = TestTimeSource()
        val upstream = Channel<ConversationStreamPayload>(Channel.UNLIMITED)
        val emitted = mutableListOf<Pair<String, String>>()

        val userNode = UIMessage.user("hello").toMessageNode()
        val replyBase = UIMessage.assistant("")
        val initialConv = Conversation(
            id = convId,
            assistantId = DEFAULT_ASSISTANT_ID,
            messageNodes = listOf(userNode, replyBase.toMessageNode()),
            createAt = Instant.ofEpochMilli(10_000L),
            updateAt = Instant.ofEpochMilli(10_000L),
        )

        val job = launch {
            emitConversationStream(
                uuid = convId,
                displayProjector = null,
                queueStateProvider = { null },
                cacheWarmNowMs = { 0L },
                upstreamEvents = upstream.consumeAsFlow(),
                timeSource = clock,
                coalesceMs = 30L,
                emitEvent = { event, data -> emitted += event to data },
            )
        }

        // 1. Initial connection snapshot (seq = 1).
        upstream.send(ConversationStreamPayload.Conversation(initialConv, isGenerating = false))
        runCurrent()
        assertEquals(1, emitted.size)
        assertEquals("snapshot", emitted[0].first)

        // 2. Generation starts (isGenerating flips false -> true): immediate barrier (seq = 2).
        var currentConv = initialConv.updateCurrentMessages(
            listOf(userNode.currentMessage, replyBase.copy(parts = listOf(UIMessagePart.Text("tok0"))))
        )
        upstream.send(ConversationStreamPayload.Conversation(currentConv, isGenerating = true))
        runCurrent()
        assertEquals(2, emitted.size)
        assertEquals("node_update", emitted[1].first)

        // 3. 10 rapid streaming frames arrive within 5ms (< 30ms): all buffered without emitting!
        clock += 5.milliseconds
        for (i in 1..10) {
            currentConv = currentConv.updateCurrentMessages(
                listOf(userNode.currentMessage, replyBase.copy(parts = listOf(UIMessagePart.Text("tok$i"))))
            )
            upstream.send(ConversationStreamPayload.Conversation(currentConv, isGenerating = true))
        }
        runCurrent()
        assertEquals(2, emitted.size)

        // Advance past remaining 25ms window -> single coalesced trailing node_update (seq = 3) with "tok10"!
        clock += 25.milliseconds
        advanceTimeBy(30L)
        runCurrent()
        assertEquals(3, emitted.size)
        assertEquals("node_update", emitted[2].first)
        assertTrue(emitted[2].second.contains("tok10"))

        // 4. Buffer another frame, then send a control error event -> pending frame flushes BEFORE error!
        clock += 5.milliseconds
        currentConv = currentConv.updateCurrentMessages(
            listOf(userNode.currentMessage, replyBase.copy(parts = listOf(UIMessagePart.Text("before-err"))))
        )
        upstream.send(ConversationStreamPayload.Conversation(currentConv, isGenerating = true))
        runCurrent()
        assertEquals(3, emitted.size)

        upstream.send(ConversationStreamPayload.BatchErrors(listOf(ErrorEvent(message = "warn"))))
        runCurrent()
        assertEquals(5, emitted.size)
        assertEquals("node_update", emitted[3].first)
        assertTrue(emitted[3].second.contains("before-err"))
        assertEquals("error", emitted[4].first)

        // Stale timer firing later must be a safe no-op.
        clock += 30.milliseconds
        advanceTimeBy(35L)
        runCurrent()
        assertEquals(5, emitted.size)

        // 5. Turn finishes: updateAt advances + isGenerating flips true -> false -> single node_update, ZERO snapshot!
        val finishedConv = currentConv.copy(updateAt = Instant.ofEpochMilli(20_000L))
        upstream.send(ConversationStreamPayload.Conversation(finishedConv, isGenerating = false))
        runCurrent()
        assertEquals(6, emitted.size)
        assertEquals("node_update", emitted[5].first)
        val finalJson = JsonInstant.parseToJsonElement(emitted[5].second).jsonObject
        assertEquals(false, finalJson["isGenerating"]!!.jsonPrimitive.boolean)
        assertEquals(20_000L, finalJson["updateAt"]!!.jsonPrimitive.long)

        // Strictly sequential seq across all snapshot / node_update events: 1, 2, 3, 4, 5.
        val seqs = emitted
            .filter { it.first == "snapshot" || it.first == "node_update" }
            .map { JsonInstant.parseToJsonElement(it.second).jsonObject["seq"]!!.jsonPrimitive.int }
        assertEquals(listOf(1, 2, 3, 4, 5), seqs)

        upstream.close()
        job.join()
    }

    @Test
    fun `empty conversation emits lightweight snapshot when generation flag flips`() = runTest {
        val convId = Uuid.random()
        val emptyConv = Conversation(
            id = convId,
            assistantId = DEFAULT_ASSISTANT_ID,
            messageNodes = emptyList(),
            createAt = Instant.ofEpochMilli(1_000L),
            updateAt = Instant.ofEpochMilli(1_000L),
        )
        val upstream = Channel<ConversationStreamPayload>(Channel.UNLIMITED)
        val emitted = mutableListOf<Pair<String, String>>()

        val job = launch {
            emitConversationStream(
                uuid = convId,
                displayProjector = null,
                queueStateProvider = { null },
                cacheWarmNowMs = { 0L },
                upstreamEvents = upstream.consumeAsFlow(),
                emitEvent = { event, data -> emitted += event to data },
            )
        }

        upstream.send(ConversationStreamPayload.Conversation(emptyConv, isGenerating = false))
        upstream.send(ConversationStreamPayload.Conversation(emptyConv, isGenerating = true))
        upstream.close()
        job.join()

        assertEquals(listOf("snapshot", "snapshot"), emitted.map { it.first })
        val second = JsonInstant.parseToJsonElement(emitted[1].second).jsonObject
        assertEquals(2, second["seq"]!!.jsonPrimitive.int)
        assertEquals(true, second["conversation"]!!.jsonObject["isGenerating"]!!.jsonPrimitive.boolean)
    }
}

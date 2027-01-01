package me.rerere.rikkihub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.time.Instant
import kotlin.uuid.Uuid

class CliFramePumpTest {

    private class VirtualClock {
        val nowMs = AtomicLong(0L)
        private val waiters = mutableListOf<Pair<Long, CompletableDeferred<Unit>>>()

        fun monoNanos(): Long = nowMs.get() * 1_000_000L

        suspend fun awaitMs(ms: Long) {
            val target = nowMs.get() + ms
            if (target <= nowMs.get()) return
            val deferred = CompletableDeferred<Unit>()
            synchronized(waiters) { waiters += target to deferred }
            try {
                deferred.await()
            } finally {
                synchronized(waiters) { waiters.removeAll { it.second === deferred } }
            }
        }

        suspend fun advanceBy(deltaMs: Long) {
            val next = nowMs.addAndGet(deltaMs)
            val ready = synchronized(waiters) {
                val due = waiters.filter { it.first <= next }
                waiters.removeAll(due.toSet())
                due
            }
            ready.forEach { it.second.complete(Unit) }
            // Let resumed coroutines run on the test dispatcher.
            repeat(4) { yield() }
        }

        fun activeWaiterCount(): Int = synchronized(waiters) { waiters.size }
    }

    private fun textChunk(text: String, kind: String = "agent_message_chunk"): JsonObject = buildJsonObject {
        put("sessionUpdate", kind)
        putJsonObject("content") {
            put("type", "text")
            put("text", text)
        }
    }

    private fun toolCall(id: String, name: String): JsonObject = buildJsonObject {
        put("sessionUpdate", "tool_call")
        put("toolCallId", id)
        put("name", name)
        put("status", "in_progress")
        putJsonObject("rawInput") { put("path", "a.txt") }
    }

    private class CliHarness(
        val clock: VirtualClock = VirtualClock(),
        val replyId: Uuid = Uuid.random(),
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val convId = Uuid.random()
        val history = listOf(UIMessage.user("prompt").toMessageNode())
        val session = ConversationSession(
            id = convId,
            initial = Conversation(id = convId, assistantId = Uuid.random(), messageNodes = history),
            scope = scope,
            onIdle = {},
        )
        val lock = Any()
        var reply = UIMessage(id = replyId, role = MessageRole.ASSISTANT, parts = emptyList())
        val publishCount = AtomicInteger(0)
        val ownerJob = Job()
        lateinit var buffer: CliFrameBuffer

        init {
            session.setJob(ownerJob)
            buffer = CliFrameBuffer(
                session = session,
                owner = ownerJob,
                lock = lock,
                publishDrainedLocked = { applyText ->
                    publishLocked(update = null, finished = false, textOnly = true, transform = applyText)
                },
                windowMs = CLI_FRAME_WINDOW_MS,
                monoNanos = clock::monoNanos,
                wallNow = { Instant.fromEpochMilliseconds(clock.nowMs.get()) },
                awaitMs = clock::awaitMs,
            )
        }

        fun publishLocked(
            update: JsonObject? = null,
            finished: Boolean = false,
            textOnly: Boolean = false,
            transform: (UIMessage) -> UIMessage,
        ) {
            val base = if (textOnly || finished || session.stopped(ownerJob)) {
                reply
            } else {
                buffer.drainIntoLocked(reply)
            }
            val next = transform(base)
            reply = when {
                finished -> next
                session.stopped(ownerJob) -> {
                    val frozen = session.frozenReply(ownerJob) ?: return
                    val merged = if (update == null) AcpParts.mergeStoppedTools(frozen, next)
                    else AcpParts.foldStopped(frozen, update)
                    session.updateStoppedReply(ownerJob, merged)
                    merged
                }
                else -> next
            }
            session.updateState { it.updateStreamReply(history, reply) }
            session.noteReply(ownerJob, reply)
            publishCount.incrementAndGet()
        }

        fun publish(update: JsonObject? = null, finished: Boolean = false, transform: (UIMessage) -> UIMessage) {
            synchronized(session) {
                synchronized(lock) {
                    publishLocked(update = update, finished = finished, textOnly = false, transform = transform)
                }
            }
        }

        fun close() {
            ownerJob.complete()
            scope.cancel()
        }
    }

    @Test
    fun `virtual clock 4000x1ms text stream coalesces within 24ms budget and leaves zero active jobs`() = runBlocking<Unit> {
        val h = CliHarness()
        try {
            h.buffer.runWithPump {
                repeat(4_000) { i ->
                    assertEquals(CliFrameBuffer.OfferOutcome.ACCEPTED, h.buffer.offerText(textChunk("x")))
                    if (i < 3_999) h.clock.advanceBy(1L)
                }
            }
            val maxExpected = ceil(4_000.0 / CLI_FRAME_WINDOW_MS.toDouble()).toInt() + 2
            assertTrue(
                "expected coalesced publishes <= $maxExpected but was ${h.publishCount.get()}",
                h.publishCount.get() <= maxExpected,
            )
            assertEquals(4_000, h.session.state.value.messageNodes.last().currentMessage.toText().length)
            assertEquals("no active timer waiters may leak after completion", 0, h.clock.activeWaiterCount())
        } finally {
            h.close()
        }
    }

    @Test
    fun `isolated revision flushes first character immediately and markStopped linearizes buffered 23ms text`() = runBlocking<Unit> {
        val h = CliHarness()
        try {
            // Note: NO pre-publish placeholder before runWithPump (mirrors runIsolatedRevision).
            h.buffer.runWithPump {
                // First character MUST flush immediately so replyMessageId / publishedBy are set.
                assertEquals(CliFrameBuffer.OfferOutcome.ACCEPTED, h.buffer.offerText(textChunk("A")))
                assertEquals(h.replyId, h.session.replyMessageId.value)
                assertEquals("A", h.session.state.value.messageNodes.last().currentMessage.toText())
                assertEquals(1, h.publishCount.get())

                // Next 23ms of characters stay buffered (deadline = 24ms).
                h.clock.advanceBy(1L)
                assertEquals(CliFrameBuffer.OfferOutcome.ACCEPTED, h.buffer.offerText(textChunk("BC")))
                h.clock.advanceBy(22L)
                assertEquals(CliFrameBuffer.OfferOutcome.ACCEPTED, h.buffer.offerText(textChunk("DE")))
                assertEquals("still buffered before 24ms", 1, h.publishCount.get())

                // User stop arrives at t=23ms with expectedReply == replyId BEFORE 24ms deadline.
                assertTrue(h.session.markStopped(expectedReply = h.replyId))
                val frozen = h.session.frozenReply(h.ownerJob)
                assertNotNull(frozen)
                assertEquals("ABCDE", frozen!!.toText())

                // Late text arriving after freeze MUST be rejected and never alter frozen body.
                assertEquals(CliFrameBuffer.OfferOutcome.REJECTED, h.buffer.offerText(textChunk("LATE")))
                assertEquals("ABCDE", h.session.frozenReply(h.ownerJob)!!.toText())
                assertEquals("ABCDE", h.session.state.value.messageNodes.last().currentMessage.toText())
            }
            assertEquals(0, h.clock.activeWaiterCount())
        } finally {
            h.close()
        }
    }

    @Test
    fun `stop linearization handles timer first stop first and stale owner races without losing characters`() = runBlocking<Unit> {
        // 1. Timer fires first, then stop freezes cleanly.
        val h1 = CliHarness()
        try {
            h1.buffer.runWithPump {
                h1.buffer.offerText(textChunk("1"))
                h1.clock.advanceBy(1L)
                h1.buffer.offerText(textChunk("23"))
                h1.clock.advanceBy(24L)
                assertEquals("123", h1.session.state.value.messageNodes.last().currentMessage.toText())
                assertTrue(h1.session.markStopped(h1.replyId))
                assertEquals("123", h1.session.frozenReply(h1.ownerJob)?.toText())
            }
        } finally {
            h1.close()
        }

        // 2. Stale expectedReply fails markStopped validation without freezing the buffer.
        val h2 = CliHarness()
        try {
            h2.buffer.runWithPump {
                h2.buffer.offerText(textChunk("A"))
                h2.clock.advanceBy(1L)
                h2.buffer.offerText(textChunk("B"))
                assertFalse(h2.session.markStopped(expectedReply = Uuid.random()))
                assertEquals(CliFrameBuffer.OfferOutcome.ACCEPTED, h2.buffer.offerText(textChunk("C")))
            }
            assertEquals("ABC", h2.session.state.value.messageNodes.last().currentMessage.toText())
        } finally {
            h2.close()
        }

        // 3. Replaced owner job must not accept new text.
        val h3 = CliHarness()
        try {
            val replacementJob = Job()
            h3.session.setJob(replacementJob)
            h3.buffer.runWithPump {
                assertEquals(CliFrameBuffer.OfferOutcome.REJECTED, h3.buffer.offerText(textChunk("stale")))
            }
            assertEquals(0, h3.publishCount.get())
            replacementJob.complete()
        } finally {
            h3.close()
        }
    }

    @Test
    fun `sealed buffer rejects late text while post prompt metadata and recovery publish still succeed`() = runBlocking<Unit> {
        val h = CliHarness()
        try {
            h.buffer.runWithPump {
                h.buffer.offerText(textChunk("hello"))
                h.clock.advanceBy(5L)
                h.buffer.offerText(textChunk(" world"))
            }
            // Buffer is now SEALED.
            assertEquals(CliFrameBuffer.OfferOutcome.REJECTED, h.buffer.offerText(textChunk("ignored")))
            assertEquals("hello world", h.session.state.value.messageNodes.last().currentMessage.toText())

            // Post-prompt metadata / recovery publish { ... } MUST still succeed after SEALED.
            h.publish { it.copy(cliHistoryStatus = "restored", generationTimeMs = 123L) }
            val afterMeta = h.session.state.value.messageNodes.last().currentMessage
            assertEquals("hello world", afterMeta.toText())
            assertEquals("restored", afterMeta.cliHistoryStatus)
            assertEquals(123L, afterMeta.generationTimeMs)

            // Recovery replacing the whole verified reply MUST also succeed.
            val recovered = afterMeta.copy(parts = listOf(UIMessagePart.Text("recovered-verified-text")))
            h.publish { recovered }
            assertEquals("recovered-verified-text", h.session.state.value.messageNodes.last().currentMessage.toText())
        } finally {
            h.close()
        }
    }

    @Test
    fun `unstarted or failed exit always removes drain registration and isolates sequential segments`() = runBlocking<Unit> {
        val h = CliHarness()
        try {
            // Segment 1 throws before emitting any text: drain must be removed and pump stopped.
            var caught: Throwable? = null
            try {
                h.buffer.runWithPump {
                    throw IllegalStateException("boom before first chunk")
                }
            } catch (e: IllegalStateException) {
                caught = e
            }
            assertNotNull(caught)
            assertEquals(0, h.clock.activeWaiterCount())

            // Segment 2 on the same session/job with a fresh CliFrameBuffer works cleanly and
            // removing segment 1's token later cannot remove segment 2's drain.
            val secondLock = Any()
            var secondReply = UIMessage(id = Uuid.random(), role = MessageRole.ASSISTANT, parts = emptyList())
            var secondBuffer: CliFrameBuffer? = null
            secondBuffer = CliFrameBuffer(
                session = h.session,
                owner = h.ownerJob,
                lock = secondLock,
                publishDrainedLocked = { applyText ->
                    secondReply = applyText(secondReply)
                    h.session.updateState { it.updateStreamReply(h.history, secondReply) }
                    h.session.noteReply(h.ownerJob, secondReply)
                },
                windowMs = CLI_FRAME_WINDOW_MS,
                monoNanos = h.clock::monoNanos,
                wallNow = { Instant.fromEpochMilliseconds(h.clock.nowMs.get()) },
                awaitMs = h.clock::awaitMs,
            )
            secondBuffer.runWithPump {
                secondBuffer.offerText(textChunk("seg2-A"))
                h.clock.advanceBy(1L)
                secondBuffer.offerText(textChunk("B"))
                // Removing segment 1's stale token must NOT remove segment 2's active drain.
                h.session.removeCliDrain(h.buffer.drainToken)
                assertTrue(h.session.markStopped(secondReply.id))
                assertEquals("seg2-AB", h.session.frozenReply(h.ownerJob)?.toText())
            }

            // Explicit !started cleanup path: installing drain and exiting via removeCliDrain never leaks.
            val orphanToken = Any()
            val freshJob = Job()
            h.session.setJob(freshJob)
            assertTrue(h.session.installCliDrain(freshJob, orphanToken) { error("must not fire after removal") })
            h.session.removeCliDrain(orphanToken)
            assertTrue(h.session.markStopped(null))
            freshJob.complete()
        } finally {
            h.close()
        }
    }

    @Test
    fun `structural tool and permission barriers flush preceding text synchronously`() = runBlocking<Unit> {
        val h = CliHarness()
        try {
            h.buffer.runWithPump {
                // First chunk flushes immediately, second chunk stays buffered.
                h.buffer.offerText(textChunk("prefix-"))
                h.clock.advanceBy(2L)
                h.buffer.offerText(textChunk("buffered-before-tool"))
                assertEquals("prefix-", h.session.state.value.messageNodes.last().currentMessage.toText())

                // Structural tool_call arrives: NON_TEXT -> publish drains buffered text + folds tool in ONE commit.
                val tc = toolCall("t-1", "read_file")
                assertEquals(CliFrameBuffer.OfferOutcome.NON_TEXT, h.buffer.offerText(tc))
                val beforeToolPublishes = h.publishCount.get()
                h.publish(tc) { AcpParts.fold(it, tc) }
                assertEquals(beforeToolPublishes + 1, h.publishCount.get())
                val msgAfterTool = h.session.state.value.messageNodes.last().currentMessage
                val textAfterTool = msgAfterTool.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("") { it.text }
                assertEquals("prefix-buffered-before-tool", textAfterTool)
                assertEquals(1, msgAfterTool.getTools().size)

                // Buffer more text, then hit permission barrier (flushFromOutside).
                h.clock.advanceBy(2L)
                h.buffer.offerText(textChunk("before-permission"))
                h.buffer.flushFromOutside()
                val msgBeforePermission = h.session.state.value.messageNodes.last().currentMessage
                val textBeforePermission = msgBeforePermission.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("") { it.text }
                assertTrue(textBeforePermission.endsWith("before-permission"))
            }
        } finally {
            h.close()
        }
    }

    @Test
    fun `cancellation inside prompt still drains open text and cleans up pump`() = runBlocking<Unit> {
        val h = CliHarness()
        try {
            val started = CompletableDeferred<Unit>()
            val job = launch {
                h.buffer.runWithPump {
                    h.buffer.offerText(textChunk("head"))
                    h.clock.advanceBy(1L)
                    h.buffer.offerText(textChunk("-tail"))
                    started.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
            }
            started.await()
            job.cancel(CancellationException("cancelled"))
            job.join()
            assertEquals("head-tail", h.session.state.value.messageNodes.last().currentMessage.toText())
            assertEquals(0, h.clock.activeWaiterCount())
        } finally {
            h.close()
        }
    }
}

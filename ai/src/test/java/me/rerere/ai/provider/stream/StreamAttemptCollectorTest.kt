package me.rerere.ai.provider.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.IMAGE_STAGE_PREVIEW
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.imageStageMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

class StreamAttemptCollectorTest {
    private val model = Model(modelId = "test-model")

    private fun UIMessage.textBody(): String =
        parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    private fun assistantBase(parts: List<UIMessagePart> = emptyList()): UIMessage =
        UIMessage(role = MessageRole.ASSISTANT, modelId = model.id, parts = parts)

    @Test
    fun `branch A onReset hands exact unflushed snapshot, cancels preview timers, switches base, and keeps usage and firstChunk`() =
        runBlocking {
            val clock = TestTimeSource()
            val collector = StreamAttemptCollector(timeSource = clock)
            val baseA = assistantBase()
            val baseB = assistantBase()

            val previews = Collections.synchronizedList(mutableListOf<Triple<String, String, Boolean>>())
            val resetSnapshots = mutableListOf<Triple<UIMessage, Long, StreamSnapshotMode>>()

            val outcome = collector.collectAttempt(
                stream = flow {
                    emit(StreamChunk.Usage(UsageUpdate(promptTokens = 100, cachedTokens = 25)))
                    clock += 10.milliseconds
                    emit(StreamChunk.TextDelta("t1", "first "))
                    // Coalesced inside 500ms preview window (not flushed yet)
                    clock += 5.milliseconds
                    emit(StreamChunk.TextDelta("t1", "draft"))
                    // Temporary preview image should be stripped before onReset
                    emit(
                        StreamChunk.ImageSnapshot(
                            id = "tmp-img",
                            data = "cHJldmlldw==",
                            metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW),
                        )
                    )
                    clock += 15.milliseconds
                    emit(StreamChunk.Reset)
                    // Wait longer than previewSettleMs to confirm cancelled timers do not fire version A previews.
                    delay(80L)
                    clock += 20.milliseconds
                    emit(StreamChunk.Usage(UsageUpdate(completionTokens = 7)))
                    emit(StreamChunk.TextDelta("t2", "second draft"))
                    emit(StreamChunk.Finish("stop", conversationTitle = "Final Title"))
                },
                model = model,
                responseBase = baseA,
                publishPreview = true,
                previewCoalesceMs = 500L,
                previewSettleMs = 40L,
                cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                hasRetainableContent = ::hasVisibleOrReasoningContent,
                onPreview = { msgs, settled ->
                    previews += Triple(msgs.last().id.toString(), msgs.last().textBody(), settled)
                },
                formatSnapshot = { snap, elapsedMs, _, mode ->
                    if (mode == StreamSnapshotMode.INTERRUPTED_FAILURE) {
                        resetSnapshots += Triple(snap.last(), elapsedMs, mode)
                    }
                    snap
                },
                ignoreLeadingNonVisibleChunks = true,
                onReset = { partial ->
                    assertEquals(baseA.id, partial.last().id)
                    assertEquals("first draft", partial.last().textBody())
                    assertTrue(
                        "temporary preview image must be stripped before onReset",
                        partial.last().parts.none { it is UIMessagePart.Image },
                    )
                    baseB
                },
            )

            // onReset received exact snapshot with unflushed coalesced delta and request-level firstChunk elapsed time.
            assertEquals(1, resetSnapshots.size)
            assertEquals(30L, resetSnapshots.single().second)
            assertEquals(StreamSnapshotMode.INTERRUPTED_FAILURE, resetSnapshots.single().third)
            assertEquals(
                TokenUsage(promptTokens = 100, completionTokens = 0, cachedTokens = 25, totalTokens = 100),
                resetSnapshots.single().first.usage,
            )

            // No blank preview on Reset, and no stale version A settled/trailing preview after Reset.
            assertTrue("blank preview must never be emitted: $previews", previews.none { it.second.isEmpty() })
            assertTrue(
                "version A settled preview must be cancelled by Reset: $previews",
                previews.none { it.first == baseA.id.toString() && it.third },
            )
            assertTrue(
                "version B first visible delta must flush immediately: $previews",
                previews.any { it.first == baseB.id.toString() && it.second == "second draft" && !it.third },
            )

            // Final outcome carries baseB id, merged request usage, and request-level firstChunkElapsedMs.
            assertEquals(baseB.id, outcome.messages.last().id)
            assertEquals("second draft", outcome.messages.last().textBody())
            assertEquals(
                TokenUsage(promptTokens = 100, completionTokens = 7, cachedTokens = 25, totalTokens = 107),
                outcome.usage,
            )
            assertEquals(outcome.usage, outcome.messages.last().usage)
            assertEquals(true, outcome.usage?.cacheReadReported)
            assertTrue(outcome.hasCompleteUsage)
            assertEquals("stop", outcome.finishReason)
            assertEquals("Final Title", outcome.conversationTitle)
            assertEquals(50L, outcome.firstChunkElapsedMs)
            assertTrue(outcome.hasIngested)
        }

    @Test
    fun `branch B onReset returning null restores clean base without residual reasoning and keeps late usage`() =
        runBlocking {
            val collector = StreamAttemptCollector()
            val priorTool = UIMessagePart.Tool(
                toolCallId = "call-0",
                toolName = "search",
                input = "{}",
                output = listOf(UIMessagePart.Text("done")),
            )
            val base = assistantBase(parts = listOf(priorTool))
            val previews = mutableListOf<List<UIMessage>>()
            var resetCalls = 0

            // Subcase 1: pure reasoning -> Reset -> returns null -> late Usage only -> stream ends cleanly.
            val outcomeEmpty = collector.collectAttempt(
                stream = flow {
                    emit(StreamChunk.ReasoningStart("r1"))
                    emit(StreamChunk.ReasoningDelta("r1", "discarded thought"))
                    emit(StreamChunk.Reset)
                    emit(StreamChunk.TextStart("t-empty"))
                    emit(StreamChunk.Usage(UsageUpdate(promptTokens = 40)))
                },
                model = model,
                responseBase = base,
                publishPreview = true,
                cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                hasRetainableContent = ::hasVisibleOrReasoningContent,
                onPreview = { msgs, _ -> previews += msgs },
                ignoreLeadingNonVisibleChunks = true,
                onReset = { partial ->
                    resetCalls++
                    val newParts = partial.last().parts.drop(1)
                    assertTrue(newParts.single() is UIMessagePart.Reasoning)
                    null
                },
            )

            assertEquals(1, resetCalls)
            assertEquals(base.id, outcomeEmpty.messages.last().id)
            assertEquals(listOf(priorTool), outcomeEmpty.messages.last().parts)
            assertFalse(outcomeEmpty.hasIngested)
            assertEquals(TokenUsage(promptTokens = 40, totalTokens = 40), outcomeEmpty.usage)
            assertEquals(outcomeEmpty.usage, outcomeEmpty.messages.last().usage)
            // No blank preview flash after Reset (only the initial reasoning preview before Reset).
            assertEquals(1, previews.size)

            // Subcase 2: pure reasoning -> Reset -> returns null -> new text answer uses same base id cleanly.
            val outcomeText = collector.collectAttempt(
                stream = flow {
                    emit(StreamChunk.ReasoningDelta("r1", "old thought"))
                    emit(StreamChunk.Reset)
                    emit(StreamChunk.TextDelta("t2", "clean answer"))
                    emit(StreamChunk.Finish("stop"))
                },
                model = model,
                responseBase = base,
                publishPreview = false,
                cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                hasRetainableContent = ::hasVisibleOrReasoningContent,
                onPreview = { _, _ -> fail("no preview when publishPreview=false") },
                ignoreLeadingNonVisibleChunks = true,
                onReset = { null },
            )

            assertEquals(base.id, outcomeText.messages.last().id)
            assertEquals(2, outcomeText.messages.last().parts.size)
            assertEquals(priorTool, outcomeText.messages.last().parts[0])
            assertEquals("clean answer", (outcomeText.messages.last().parts[1] as UIMessagePart.Text).text)
            assertTrue(outcomeText.hasIngested)
        }

    @Test
    fun `upstream error after onReset with zero new deltas yields null partialMessages, while new deltas yield only version B`() =
        runBlocking {
            val collector = StreamAttemptCollector()
            val baseA = assistantBase()
            val baseB = assistantBase()
            val savedVersions = mutableListOf<UIMessage>()
            var failureA: StreamAttemptFailure? = null

            // Case 1: Zero new deltas after Reset -> partialMessages must be null.
            try {
                collector.collectAttempt(
                    stream = flow {
                        emit(StreamChunk.Usage(UsageUpdate(promptTokens = 80)))
                        emit(StreamChunk.TextDelta("t1", "preserved A"))
                        emit(StreamChunk.Reset)
                        throw IllegalStateException("blocked after reset")
                    },
                    model = model,
                    responseBase = baseA,
                    publishPreview = true,
                    cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                    hasRetainableContent = ::hasVisibleOrReasoningContent,
                    onPreview = { _, _ -> },
                    ignoreLeadingNonVisibleChunks = true,
                    onReset = { partial ->
                        savedVersions += partial.last()
                        baseB
                    },
                    onFailure = { failureA = it },
                )
                fail("expected IllegalStateException")
            } catch (e: IllegalStateException) {
                assertEquals("blocked after reset", e.message)
            }

            assertEquals(1, savedVersions.size)
            assertEquals("preserved A", savedVersions.single().textBody())
            val recordedA = requireNotNull(failureA)
            assertFalse(recordedA.isCallbackError)
            assertFalse(recordedA.hasIngested)
            assertNull(recordedA.partialMessages)
            assertEquals(TokenUsage(promptTokens = 80, totalTokens = 80), recordedA.usage)

            // Case 2: New delta on B before error -> partialMessages contains only B.
            var failureB: StreamAttemptFailure? = null
            try {
                collector.collectAttempt(
                    stream = flow {
                        emit(StreamChunk.TextDelta("t1", "preserved A"))
                        emit(StreamChunk.Reset)
                        emit(StreamChunk.TextDelta("t2", "partial B"))
                        throw IllegalStateException("blocked mid-B")
                    },
                    model = model,
                    responseBase = baseA,
                    publishPreview = false,
                    cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                    hasRetainableContent = ::hasVisibleOrReasoningContent,
                    onPreview = { _, _ -> },
                    ignoreLeadingNonVisibleChunks = true,
                    onReset = { baseB },
                    onFailure = { failureB = it },
                )
                fail("expected IllegalStateException")
            } catch (e: IllegalStateException) {
                assertEquals("blocked mid-B", e.message)
            }

            val recordedB = requireNotNull(failureB)
            assertFalse(recordedB.isCallbackError)
            assertTrue(recordedB.hasIngested)
            assertEquals(baseB.id, recordedB.partialMessages?.last()?.id)
            assertEquals("partial B", recordedB.partialMessages?.last()?.textBody())
        }

    @Test
    fun `onReset exception is reported as callback error and never falls back to branch B or replays pending`() =
        runBlocking {
            val collector = StreamAttemptCollector()
            val baseA = assistantBase()
            val pending = StreamAttemptCollector.Pending()
            val boom = IllegalStateException("checkpoint write failed")
            var failure: StreamAttemptFailure? = null
            var resetInvocations = 0
            var cancelledRetainedCalled = false

            val frames = listOf(
                StreamChunk.TextDelta("t1", "version A"),
                StreamChunk.Reset,
                StreamChunk.TextDelta("t2", "must not replay"),
            )
            frames.forEach(pending::offered)

            var thrown: IllegalStateException? = null
            try {
                collector.collectAttempt(
                    stream = flow {
                        frames.forEach { emit(it) }
                    },
                    model = model,
                    responseBase = baseA,
                    publishPreview = true,
                    cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                    hasRetainableContent = ::hasVisibleOrReasoningContent,
                    onPreview = { _, _ -> },
                    onCancelledRetained = { cancelledRetainedCalled = true },
                    ignoreLeadingNonVisibleChunks = true,
                    onReset = {
                        resetInvocations++
                        throw boom
                    },
                    pending = pending,
                    onFailure = { failure = it },
                )
                fail("expected callback error")
            } catch (e: IllegalStateException) {
                thrown = e
                assertEquals("checkpoint write failed", e.message)
            }

            assertEquals(1, resetInvocations)
            assertFalse(cancelledRetainedCalled)
            val recorded = requireNotNull(failure)
            assertTrue(recorded.isCallbackError)
            assertSame(thrown, recorded.error)
            assertNull(recorded.partialMessages)
        }

    @Test
    fun `repeated and zero-delta resets invoke onReset only when version has ingested content`() = runBlocking {
        val collector = StreamAttemptCollector()
        val baseA = assistantBase()
        val baseB = assistantBase()
        val previews = mutableListOf<String>()
        val resetBodies = mutableListOf<String>()

        val outcome = collector.collectAttempt(
            stream = flow {
                // Leading zero-delta Reset and invisible TextStart + Reset
                emit(StreamChunk.Reset)
                emit(StreamChunk.TextStart("t0"))
                emit(StreamChunk.Reset)
                // Version A with real content
                emit(StreamChunk.TextDelta("t1", "alpha"))
                // Two consecutive Resets: only the first should trigger onReset
                emit(StreamChunk.Reset)
                emit(StreamChunk.Reset)
                // Version B
                emit(StreamChunk.TextDelta("t2", "beta"))
                emit(StreamChunk.Finish("stop"))
            },
            model = model,
            responseBase = baseA,
            publishPreview = true,
            cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
            hasRetainableContent = ::hasVisibleOrReasoningContent,
            onPreview = { msgs, _ -> previews += msgs.last().textBody() },
            ignoreLeadingNonVisibleChunks = true,
            onReset = { partial ->
                resetBodies += partial.last().textBody()
                baseB
            },
        )

        assertEquals(listOf("alpha"), resetBodies)
        assertEquals(baseB.id, outcome.messages.last().id)
        assertEquals("beta", outcome.messages.last().textBody())
        assertTrue("no blank preview expected: $previews", previews.none { it.isEmpty() })
    }

    @Test
    fun `pending FIFO drains in-flight text, reset, and next text on cancel without duplication and keeps firstChunk`() =
        runBlocking {
            val clock = TestTimeSource()
            val collector = StreamAttemptCollector(timeSource = clock)
            val baseA = assistantBase()
            val baseB = assistantBase()
            val pending = StreamAttemptCollector.Pending()

            val inPreview = CompletableDeferred<Unit>()
            val resetEvents = mutableListOf<Pair<UIMessage, Long>>()
            val retainedRef = AtomicReference<Pair<UIMessage, Long>?>(null)
            val previewCount = AtomicInteger(0)
            val chunkReceivedCount = AtomicInteger(0)

            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                collector.collectAttempt(
                    stream = flow {
                        val first = StreamChunk.TextDelta("t1", "A-head-")
                        pending.offered(first)
                        emit(first)
                        awaitCancellation()
                    },
                    model = model,
                    responseBase = baseA,
                    publishPreview = true,
                    cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                    hasRetainableContent = ::hasVisibleOrReasoningContent,
                    onPreview = { _, _ ->
                        previewCount.incrementAndGet()
                        inPreview.complete(Unit)
                        awaitCancellation()
                    },
                    onCancelledRetained = { retained ->
                        // Capture via formatSnapshot below; verify single delivery here.
                        assertEquals(baseB.id, retained.last().id)
                    },
                    onChunkReceived = { chunkReceivedCount.incrementAndGet() },
                    formatSnapshot = { snap, elapsedMs, _, mode ->
                        when (mode) {
                            StreamSnapshotMode.INTERRUPTED_FAILURE -> resetEvents += snap.last() to elapsedMs
                            StreamSnapshotMode.CANCELLED_RETAINED -> retainedRef.set(snap.last() to elapsedMs)
                            StreamSnapshotMode.PREVIEW -> Unit
                        }
                        snap
                    },
                    ignoreLeadingNonVisibleChunks = true,
                    onReset = { baseB },
                    pending = pending,
                )
            }

            inPreview.await()
            val previewsBeforeCancel = previewCount.get()
            val chunksBeforeCancel = chunkReceivedCount.get()

            // Enqueue in-flight frames into Pending after "A-head-" was already ingested & acked.
            clock += 35.milliseconds
            pending.offered(StreamChunk.TextDelta("t1", "A-tail"))
            pending.offered(StreamChunk.ToolCallStart("tool-ignored", "read_file")) // untracked
            pending.offered(StreamChunk.Reset)
            pending.offered(StreamChunk.TextDelta("t2", "B-head-"))
            pending.offered(StreamChunk.TextDelta("t2", "B-tail"))
            pending.offered(StreamChunk.Finish("stop")) // untracked

            job.cancelAndJoin()

            // Every frame consumed exactly once: A-head- was not duplicated; A-tail merged before Reset; B frames drained after Reset.
            assertEquals(1, resetEvents.size)
            assertEquals(baseA.id, resetEvents.single().first.id)
            assertEquals("A-head-A-tail", resetEvents.single().first.textBody())
            assertEquals(35L, resetEvents.single().second)

            val retained = retainedRef.get()
            assertNotNull(retained)
            assertEquals(baseB.id, retained!!.first.id)
            assertEquals("B-head-B-tail", retained.first.textBody())
            assertEquals(35L, retained.second)
            assertTrue(retained.first.parts.none { it is UIMessagePart.Tool })

            // Cancel drain must not trigger onPreview or onChunkReceived.
            assertEquals(previewsBeforeCancel, previewCount.get())
            assertEquals(chunksBeforeCancel, chunkReceivedCount.get())
            assertTrue(pending.takeTail().isEmpty())
        }

    @Test
    fun `cancel during in-flight onReset completes switch and ack atomically then drains only post-reset frames`() =
        runBlocking {
            val collector = StreamAttemptCollector()
            val baseA = assistantBase()
            val baseB = assistantBase()
            val pending = StreamAttemptCollector.Pending()

            val enteredReset = CompletableDeferred<Unit>()
            val releaseReset = CompletableDeferred<Unit>()
            val resetCount = AtomicInteger(0)
            val retainedRef = AtomicReference<UIMessage?>(null)

            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                collector.collectAttempt(
                    stream = flow {
                        val c1 = StreamChunk.TextDelta("t1", "A-body")
                        pending.offered(c1)
                        emit(c1)
                        val c2 = StreamChunk.Reset
                        pending.offered(c2)
                        emit(c2)
                        awaitCancellation()
                    },
                    model = model,
                    responseBase = baseA,
                    publishPreview = false,
                    cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                    hasRetainableContent = ::hasVisibleOrReasoningContent,
                    onPreview = { _, _ -> },
                    onCancelledRetained = { retainedRef.set(it.last()) },
                    ignoreLeadingNonVisibleChunks = true,
                    onReset = { partial ->
                        resetCount.incrementAndGet()
                        assertEquals("A-body", partial.last().textBody())
                        enteredReset.complete(Unit)
                        releaseReset.await()
                        baseB
                    },
                    pending = pending,
                )
            }

            enteredReset.await()
            // Producer enqueues a post-reset frame while consumer is persisting A inside NonCancellable onReset.
            pending.offered(StreamChunk.TextDelta("t2", "B-after-cancel"))
            // Cancel while onReset is still running, then release onReset.
            job.cancel()
            releaseReset.complete(Unit)
            job.join()

            assertEquals("onReset must run exactly once and not be replayed on cancel", 1, resetCount.get())
            val retained = retainedRef.get()
            assertNotNull(retained)
            assertEquals(baseB.id, retained!!.id)
            assertEquals("B-after-cancel", retained.textBody())
            assertTrue(pending.takeTail().isEmpty())
        }

    @Test
    fun `onReset failure during cancel drain aborts drain without invoking onCancelledRetained`() = runBlocking {
        val collector = StreamAttemptCollector()
        val baseA = assistantBase()
        val pending = StreamAttemptCollector.Pending()
        val started = CompletableDeferred<Unit>()
        var cancelledRetainedCalled = false

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            collector.collectAttempt(
                stream = flow {
                    val c1 = StreamChunk.TextDelta("t1", "A")
                    pending.offered(c1)
                    emit(c1)
                    started.complete(Unit)
                    awaitCancellation()
                },
                model = model,
                responseBase = baseA,
                publishPreview = false,
                cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                hasRetainableContent = ::hasVisibleOrReasoningContent,
                onPreview = { _, _ -> },
                onCancelledRetained = { cancelledRetainedCalled = true },
                ignoreLeadingNonVisibleChunks = true,
                onReset = { throw IllegalStateException("disk full") },
                pending = pending,
            )
        }

        started.await()
        pending.offered(StreamChunk.Reset)
        pending.offered(StreamChunk.TextDelta("t2", "B"))
        job.cancelAndJoin()

        assertFalse(cancelledRetainedCalled)
    }

    @Test
    fun `onReset null preserves legacy Reset truncation, preview barrier, and usage accumulation`() = runBlocking {
        val collector = StreamAttemptCollector()
        val priorTool = UIMessagePart.Tool(
            toolCallId = "call-0",
            toolName = "read_file",
            input = "{}",
            output = listOf(UIMessagePart.Text("ok")),
        )
        val base = assistantBase(parts = listOf(priorTool))
        val previews = mutableListOf<List<UIMessagePart>>()

        val outcome = collector.collectAttempt(
            stream = flow {
                emit(StreamChunk.Usage(UsageUpdate(promptTokens = 60)))
                emit(StreamChunk.TextDelta("t1", "discarded"))
                emit(StreamChunk.Reset)
                emit(StreamChunk.TextDelta("t2", "kept"))
                emit(StreamChunk.Usage(UsageUpdate(completionTokens = 15)))
                emit(StreamChunk.Finish("stop"))
            },
            model = model,
            responseBase = base,
            publishPreview = true,
            previewCoalesceMs = 500L,
            cancelRetention = CancelledRetentionPolicy.WHEN_NO_LIVE_PREVIEW,
            hasRetainableContent = ::hasVisibleOrReasoningContent,
            onPreview = { msgs, _ -> previews += msgs.last().parts },
        )

        // Legacy Reset acts as immediate preview barrier showing truncated parts (just priorTool).
        assertTrue(
            "legacy Reset must still flush barrier preview: $previews",
            previews.any { it == listOf(priorTool) },
        )
        assertEquals(base.id, outcome.messages.last().id)
        assertEquals(2, outcome.messages.last().parts.size)
        assertEquals(priorTool, outcome.messages.last().parts[0])
        assertEquals("kept", (outcome.messages.last().parts[1] as UIMessagePart.Text).text)
        assertEquals(TokenUsage(promptTokens = 60, completionTokens = 15, totalTokens = 75), outcome.usage)
        assertTrue(outcome.hasCompleteUsage)
    }

    @Test
    fun `cancel overlapping upstream failure during preview join retains ingested version B via onCancelledRetained`() =
        runBlocking {
            val collector = StreamAttemptCollector()
            val baseA = assistantBase()
            val baseB = assistantBase()
            val pending = StreamAttemptCollector.Pending()

            val settleEntered = CompletableDeferred<Unit>()
            val previewCancelling = CompletableDeferred<Unit>()
            val releasePreviewCleanup = CompletableDeferred<Unit>()
            val resetSnapshots = mutableListOf<UIMessage>()
            val retainedRef = AtomicReference<UIMessage?>(null)
            val failureCalls = AtomicInteger(0)
            val thrownRef = AtomicReference<Throwable?>(null)

            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    collector.collectAttempt(
                        stream = flow {
                            val cA = StreamChunk.TextDelta("t1", "version-A")
                            pending.offered(cA)
                            emit(cA)
                            val cReset = StreamChunk.Reset
                            pending.offered(cReset)
                            emit(cReset)
                            val cB = StreamChunk.TextDelta("t2", "ingested-B")
                            pending.offered(cB)
                            emit(cB)
                            // B is now ingested AND removed from Pending; wait until settle preview task is active.
                            settleEntered.await()
                            throw IllegalStateException("CliContentSafetyException")
                        },
                        model = model,
                        responseBase = baseA,
                        publishPreview = true,
                        previewCoalesceMs = 500L,
                        previewSettleMs = 1L,
                        cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                        hasRetainableContent = ::hasVisibleOrReasoningContent,
                        onPreview = { _, settled ->
                            if (settled) {
                                try {
                                    settleEntered.complete(Unit)
                                    awaitCancellation()
                                } finally {
                                    withContext(NonCancellable) {
                                        previewCancelling.complete(Unit)
                                        releasePreviewCleanup.await()
                                    }
                                }
                            }
                        },
                        onCancelledRetained = { retained ->
                            retainedRef.set(retained.last())
                        },
                        ignoreLeadingNonVisibleChunks = true,
                        onReset = { partial ->
                            resetSnapshots += partial.last()
                            baseB
                        },
                        pending = pending,
                        onFailure = { failureCalls.incrementAndGet() },
                    )
                } catch (t: Throwable) {
                    thrownRef.set(t)
                    throw t
                }
            }

            // Upstream has thrown and catch(Throwable) is now inside previewScopeJob.join().
            previewCancelling.await()
            assertTrue("B must already have been removed from Pending before upstream error", pending.takeTail().isEmpty())

            // Cancel outer coroutine while catch(Throwable) is waiting on previewScopeJob.join(),
            // and offer one late tail frame to prove drain + retain both complete cleanly.
            pending.offered(StreamChunk.TextDelta("t2", "-tail"))
            job.cancel()
            releasePreviewCleanup.complete(Unit)
            job.join()

            assertTrue("Outer cancellation must win as CancellationException, got ${thrownRef.get()}", thrownRef.get() is CancellationException)
            assertEquals("onFailure must not run when outer coroutine is cancelled", 0, failureCalls.get())
            assertEquals(1, resetSnapshots.size)
            assertEquals("version-A", resetSnapshots.single().textBody())
            val retained = retainedRef.get()
            assertNotNull("Ingested version B must never be lost when cancel overlaps upstream error", retained)
            assertEquals(baseB.id, retained!!.id)
            assertEquals("ingested-B-tail", retained.textBody())
            assertTrue(pending.takeTail().isEmpty())
        }
}

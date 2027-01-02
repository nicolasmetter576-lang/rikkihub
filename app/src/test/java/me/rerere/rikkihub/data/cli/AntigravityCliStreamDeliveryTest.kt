package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.UsageAccumulator
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.stream.CancelledRetentionPolicy
import me.rerere.ai.provider.stream.StreamAttemptCollector
import me.rerere.ai.provider.stream.StreamAttemptFailure
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageAccountSlot
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageTag
import me.rerere.rikkihub.data.ai.UsageTestDAO
import me.rerere.rikkihub.data.ai.channelFlowDeliveringFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AntigravityCliStreamDeliveryTest {
    private val model = Model(modelId = "agy-test-model")
    private val endTurn = AcpPromptResult("end_turn", null)

    private fun acpText(messageId: String, text: String) = Json.parseToJsonElement(
        """{"sessionUpdate":"agent_message_chunk","messageId":"$messageId","content":{"type":"text","text":${Json.encodeToString(text)}}}"""
    ).jsonObject

    private fun acpThought(messageId: String, text: String) = Json.parseToJsonElement(
        """{"sessionUpdate":"agent_thought_chunk","messageId":"$messageId","content":{"type":"text","text":${Json.encodeToString(text)}}}"""
    ).jsonObject

    @Test
    fun channelFlowDeliveringFailurePreservesQueuedTailResetAndFailureOrderAcrossCapacities() = runBlocking {
        for (includeB in listOf(false, true)) {
            for (outerCapacity in listOf(0, Channel.BUFFERED, 64)) {
                val firstConsumed = CompletableDeferred<Unit>()
                val releaseConsumer = CompletableDeferred<Unit>()
                val producerEnqueuedAll = CompletableDeferred<Unit>()
                val offered = mutableListOf<StreamChunk>()
                val received = mutableListOf<StreamChunk>()
                val events = mutableListOf<String>()

                val upstream: Flow<StreamChunk> = channelFlowDeliveringFailure<StreamChunk> {
                    val response = CliResponse { chunk ->
                        offered += chunk
                        check(trySend(chunk).isSuccess)
                    }
                    try {
                        response.update(acpText("step-1", "A-head"))
                        firstConsumed.await()
                        response.update(acpText("step-1", "-tail"))
                        if (includeB) {
                            response.update(acpText("step-2", "\n\nB-partial"))
                            response.emitUsage(UsageUpdate(promptTokens = 100, completionTokens = 12))
                            response.update(
                                acpText(
                                    "step-3",
                                    "\n\n$AGY_EXECUTOR_ERROR generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit\nOutput retries exhausted after 4 attempts\n",
                                ),
                            )
                            response.checkEnd(endTurn, tools = false)
                        } else {
                            // Force Reset with no B content (tool handoff boundary followed by failure)
                            response.update(acpText("step-2", ""))
                            response.checkEnd(endTurn, tools = true)
                            response.emitUsage(UsageUpdate(promptTokens = 100, completionTokens = 7))
                            throw CliSourceException("回复受到内容安全限制")
                        }
                    } finally {
                        producerEnqueuedAll.complete(Unit)
                    }
                }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

                val controller = launch(Dispatchers.Default) {
                    producerEnqueuedAll.await()
                    releaseConsumer.complete(Unit)
                }

                val stream = when (outerCapacity) {
                    Channel.BUFFERED -> upstream
                    else -> upstream.buffer(outerCapacity)
                }

                val resetSnapshots = mutableListOf<String>()
                var capturedFailure: StreamAttemptFailure? = null
                val collector = StreamAttemptCollector()
                val failure = withContext(Dispatchers.Default) {
                    runCatching {
                        collector.collectAttempt(
                            stream = kotlinx.coroutines.flow.flow {
                                stream.collect { chunk ->
                                    received += chunk
                                    if (received.size == 1) {
                                        firstConsumed.complete(Unit)
                                        releaseConsumer.await()
                                    }
                                    emit(chunk)
                                }
                            },
                            model = model,
                            responseBase = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()),
                            publishPreview = false,
                            cancelRetention = CancelledRetentionPolicy.WHEN_NO_LIVE_PREVIEW,
                            hasRetainableContent = { it.toText().isNotBlank() },
                            ignoreLeadingNonVisibleChunks = true,
                            onPreview = { _, _ -> },
                            onReset = { partial ->
                                resetSnapshots += partial.last().toText()
                                events += "reset:${partial.last().toText()}"
                                UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
                            },
                            onFailure = { fail ->
                                capturedFailure = fail
                                events += "failure:${fail.partialMessages?.last()?.toText()}"
                            },
                        )
                    }.exceptionOrNull()
                }
                controller.join()

                val label = "includeB=$includeB capacity=$outerCapacity"
                assertEquals(label, offered, received)
                assertEquals(label, 1, received.count { it === StreamChunk.Reset })
                assertTrue(label, received.none { it is StreamChunk.Finish })
                assertEquals(label, listOf("A-head-tail"), resetSnapshots)
                val failSummary = requireNotNull(capturedFailure) { label }
                if (includeB) {
                    assertTrue(label, failure is CliOutputTruncatedException)
                    assertEquals(label, "B-partial", failSummary.partialMessages?.last()?.toText())
                    assertEquals(label, listOf("reset:A-head-tail", "failure:B-partial"), events)
                    assertEquals(label, 100, failSummary.usage?.promptTokens)
                    assertEquals(label, 12, failSummary.usage?.completionTokens)
                } else {
                    assertTrue(label, failure is CliSourceException)
                    assertEquals(label, "回复受到内容安全限制", failure?.message)
                    assertNull(label, failSummary.partialMessages)
                    assertEquals(label, listOf("reset:A-head-tail", "failure:null"), events)
                    assertEquals(label, 100, failSummary.usage?.promptTokens)
                    assertEquals(label, 7, failSummary.usage?.completionTokens)
                }
            }
        }
    }

    @Test
    fun usageRecorderWrapDeliversFullTailBeforeFailureAndBillsExactlyOnce() = runBlocking {
        val recorderScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dao = UsageTestDAO()
            val cli = ProviderSetting.AntigravityCli(models = listOf(model))
            val firstConsumed = CompletableDeferred<Unit>()
            val releaseConsumer = CompletableDeferred<Unit>()
            val producerDone = CompletableDeferred<Unit>()
            val offered = mutableListOf<StreamChunk>()
            val attempt = AgyProviderAttempt()
            val presetId = Uuid.random().toHexString()
            attempt.prepareRequest(presetId, pending = null)

            val fakeProvider = object : Provider<ProviderSetting.AntigravityCli> {
                override suspend fun listModels(providerSetting: ProviderSetting.AntigravityCli) = listOf(model)
                override suspend fun generateText(
                    providerSetting: ProviderSetting.AntigravityCli,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): TextGenerationResult = error("unused")

                override suspend fun streamText(
                    providerSetting: ProviderSetting.AntigravityCli,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<StreamChunk> = channelFlowDeliveringFailure<StreamChunk> {
                    val receivedUsage = UsageAccumulator()
                    val activeAttempt = currentCoroutineContext()[AgyProviderAttempt] ?: AgyProviderAttempt()
                    assertEquals(presetId, activeAttempt.beginRequest())
                    currentCoroutineContext()[UsageAccountSlot]?.cliUsage = receivedUsage
                    val response = CliResponse { chunk ->
                        activeAttempt.pending?.offered(chunk)
                        offered += chunk
                        check(trySend(chunk).isSuccess)
                    }
                    try {
                        activeAttempt.writing()
                        response.update(acpText("step-1", "Alpha"))
                        firstConsumed.await()
                        response.update(acpText("step-1", "-end"))
                        response.update(acpText("step-2", "\n\nBeta"))
                        val usage = UsageUpdate(promptTokens = 42, completionTokens = 9, cachedTokens = 5)
                        receivedUsage.update(usage)
                        response.emitUsage(usage)
                        response.update(acpText("step-3", "\n\n$AGY_CONTENT_SAFETY_ERROR.\n"))
                        response.checkEnd(endTurn, tools = false)
                    } finally {
                        response.abortAndFlushPending()
                        if (activeAttempt.attempted) activeAttempt.finalUsage = receivedUsage.snapshot
                        producerDone.complete(Unit)
                    }
                }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
            }

            val wrapped = UsageRecorder(dao, recorderScope).wrap(fakeProvider, UsageTag(UsageSource.CHAT))
            val controller = launch(Dispatchers.Default) {
                producerDone.await()
                releaseConsumer.complete(Unit)
            }

            val received = mutableListOf<StreamChunk>()
            val failure = withContext(Dispatchers.Default + attempt) {
                runCatching {
                    wrapped.streamText(cli, emptyList(), TextGenerationParams(model))
                        .buffer(0)
                        .collect { chunk ->
                            received += chunk
                            if (received.size == 1) {
                                firstConsumed.complete(Unit)
                                releaseConsumer.await()
                            }
                        }
                }.exceptionOrNull()
            }
            controller.join()

            assertTrue("Expected CliSourceException, got $failure", failure is CliSourceException)
            assertEquals("回复受到内容安全限制", failure?.message)
            assertEquals(offered, received)
            assertEquals(1, received.count { it === StreamChunk.Reset })
            assertTrue(received.none { it is StreamChunk.Finish })
            assertEquals(1, dao.records.size)
            assertEquals(42L, dao.records.single().promptTokens)
            assertEquals(9L, dao.records.single().completionTokens)
            assertEquals(5L, dao.records.single().cachedTokens)
            assertEquals(42, attempt.finalUsage?.promptTokens)
            assertEquals(9, attempt.finalUsage?.completionTokens)
        } finally {
            recorderScope.cancel()
        }
    }

    @Test
    fun plainChannelFlowCancelsPausedConsumerAndDropsQueuedTailUnlikeDeliveringFailure() = runBlocking {
        // Red-line contrast: plain channelFlow throwing cancels the paused collector before queued tail frames are read.
        val plainFirstConsumed = CompletableDeferred<Unit>()
        val plainNeverReleased = CompletableDeferred<Unit>()
        val plainReceived = mutableListOf<StreamChunk>()
        val plainError = withContext(Dispatchers.Default) {
            runCatching {
                channelFlow<StreamChunk> {
                    trySend(StreamChunk.TextStart("1"))
                    trySend(StreamChunk.TextDelta("1", "A"))
                    plainFirstConsumed.await()
                    trySend(StreamChunk.TextDelta("1", "-tail"))
                    trySend(StreamChunk.TextEnd("1"))
                    trySend(StreamChunk.Reset)
                    throw CliSourceException("回复受到内容安全限制")
                }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO).collect { chunk ->
                    plainReceived += chunk
                    if (plainReceived.size == 1) {
                        plainFirstConsumed.complete(Unit)
                        plainNeverReleased.await()
                    }
                }
            }.exceptionOrNull()
        }
        assertTrue(plainError is CliSourceException)
        assertTrue("Plain channelFlow dropped queued tail & Reset", plainReceived.none { it === StreamChunk.Reset })
        assertEquals(1, plainReceived.size)

        // Contrast with channelFlowDeliveringFailure: paused consumer is NOT cancelled; upon release it gets all tail frames.
        val safeFirstConsumed = CompletableDeferred<Unit>()
        val safeProducerDone = CompletableDeferred<Unit>()
        val safeRelease = CompletableDeferred<Unit>()
        val safeReceived = mutableListOf<StreamChunk>()
        val safeController = launch(Dispatchers.Default) {
            safeProducerDone.await()
            safeRelease.complete(Unit)
        }
        val safeError = withContext(Dispatchers.Default) {
            runCatching {
                channelFlowDeliveringFailure<StreamChunk> {
                    try {
                        trySend(StreamChunk.TextStart("1"))
                        trySend(StreamChunk.TextDelta("1", "A"))
                        safeFirstConsumed.await()
                        trySend(StreamChunk.TextDelta("1", "-tail"))
                        trySend(StreamChunk.TextEnd("1"))
                        trySend(StreamChunk.Reset)
                        throw CliSourceException("回复受到内容安全限制")
                    } finally {
                        safeProducerDone.complete(Unit)
                    }
                }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO).collect { chunk ->
                    safeReceived += chunk
                    if (safeReceived.size == 1) {
                        safeFirstConsumed.complete(Unit)
                        safeRelease.await()
                    }
                }
            }.exceptionOrNull()
        }
        safeController.join()
        assertTrue(safeError is CliSourceException)
        assertEquals(1, safeReceived.count { it === StreamChunk.Reset })
        assertEquals(listOf("A", "-tail"), safeReceived.filterIsInstance<StreamChunk.TextDelta>().map { it.text })
    }

    @Test
    fun cancellationDrainsPendingShortWarningAndInFlightResetFramesWithoutDuplication() = runBlocking {
        // 1. Short "⚠" prefix buffered in CliResponse is flushed by abortAndFlushPending() into Pending on cancel.
        val prefixReady = CompletableDeferred<Unit>()
        val waitCancel = CompletableDeferred<Unit>()
        val pendingA = StreamAttemptCollector.Pending()
        val attemptA = AgyProviderAttempt()
        attemptA.prepareRequest(Uuid.random().toHexString(), pendingA)
        val retainedA = mutableListOf<String>()
        val offeredA = mutableListOf<StreamChunk>()
        var cancelErrorA: Throwable? = null
        lateinit var responseA: CliResponse

        val streamA = channelFlowDeliveringFailure<StreamChunk> {
            val active = currentCoroutineContext()[AgyProviderAttempt] ?: error("missing attempt")
            active.beginRequest()
            responseA = CliResponse { chunk ->
                offeredA += chunk
                active.pending?.offered(chunk)
                trySend(chunk)
            }
            try {
                responseA.update(acpText("step-1", "⚠"))
                prefixReady.complete(Unit)
                waitCancel.await()
            } finally {
                responseA.abortAndFlushPending()
            }
        }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

        val jobA = launch(Dispatchers.Default + attemptA) {
            try {
                StreamAttemptCollector().collectAttempt(
                    stream = streamA,
                    model = model,
                    responseBase = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()),
                    publishPreview = true,
                    cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                    hasRetainableContent = { it.toText().isNotBlank() },
                    onPreview = { _, _ -> },
                    onCancelledRetained = { retainedA += it.last().toText() },
                    pending = pendingA,
                )
            } catch (error: CancellationException) {
                cancelErrorA = error
                throw error
            }
        }
        prefixReady.await()
        jobA.cancelAndJoin()
        assertTrue("Cancellation must rethrow CancellationException", cancelErrorA is CancellationException)
        assertEquals(listOf("⚠"), retainedA)

        // Late updates after abortAndFlushPending() are rejected and never emit or pollute Pending.
        val countAfterAbort = offeredA.size
        responseA.update(acpText("step-1", "LATE_IGNORED"))
        responseA.emitUsage(UsageUpdate(promptTokens = 999))
        assertEquals(countAfterAbort, offeredA.size)

        // 2. In-flight tail + Reset + B frames offered before cancel are drained exactly once (A via onReset, B via onCancelledRetained).
        val firstChunkSeen = CompletableDeferred<Unit>()
        val tailOffered = CompletableDeferred<Unit>()
        val blockConsumer = CompletableDeferred<Unit>()
        val pendingB = StreamAttemptCollector.Pending()
        val attemptB = AgyProviderAttempt()
        attemptB.prepareRequest(Uuid.random().toHexString(), pendingB)
        val resetRetained = mutableListOf<String>()
        val cancelRetained = mutableListOf<String>()

        val streamB = channelFlowDeliveringFailure<StreamChunk> {
            val active = currentCoroutineContext()[AgyProviderAttempt] ?: error("missing attempt")
            active.beginRequest()
            val response = CliResponse { chunk ->
                active.pending?.offered(chunk)
                trySend(chunk)
            }
            try {
                response.update(acpText("step-1", "PartA"))
                firstChunkSeen.await()
                response.update(acpText("step-1", "-Tail"))
                response.update(acpText("step-2", "\n\nPartB"))
                tailOffered.complete(Unit)
                CompletableDeferred<Unit>().await()
            } finally {
                response.abortAndFlushPending()
            }
        }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

        val jobB = launch(Dispatchers.Default + attemptB) {
            StreamAttemptCollector().collectAttempt(
                stream = kotlinx.coroutines.flow.flow {
                    var seen = 0
                    streamB.collect { chunk ->
                        seen++
                        emit(chunk)
                        if (seen == 2) { // TextStart + TextDelta("PartA") ingested
                            firstChunkSeen.complete(Unit)
                            blockConsumer.await()
                        }
                    }
                },
                model = model,
                responseBase = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()),
                publishPreview = true,
                cancelRetention = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
                hasRetainableContent = { it.toText().isNotBlank() },
                onPreview = { _, _ -> },
                onReset = { partial ->
                    resetRetained += partial.last().toText()
                    UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
                },
                onCancelledRetained = { cancelRetained += it.last().toText() },
                pending = pendingB,
            )
        }
        tailOffered.await()
        jobB.cancelAndJoin()
        assertEquals(listOf("PartA-Tail"), resetRetained)
        assertEquals(listOf("PartB"), cancelRetained)
    }

    @Test
    fun providerAttemptPrepareAndBeginRequestIsolateStateAndPreserveOrigins() {
        val attempt = AgyProviderAttempt()
        val origins = AntigravityCliInput.Origins(emptyList(), null)
        attempt.origins = origins
        attempt.proof = AgyProof(modelHash = "stale-hash", terminal = AgyCause.FILTER)
        attempt.tailProvider = { AgyTail("stale") }
        attempt.finalUsage = me.rerere.ai.core.TokenUsage(promptTokens = 1, completionTokens = 2, totalTokens = 3)
        attempt.finalUsageComplete = true

        val pending = StreamAttemptCollector.Pending()
        val id = Uuid.random().toHexString()
        attempt.prepareRequest(id, pending)
        assertEquals(id, attempt.requestId)
        assertEquals(pending, attempt.pending)
        assertEquals(origins, attempt.origins)
        assertEquals(AgyProof(), attempt.proof)
        assertNull(attempt.tailProvider)
        assertNull(attempt.finalUsage)
        assertEquals(false, attempt.finalUsageComplete)

        // First beginRequest consumes the prepared key without wiping pending or origins.
        assertEquals(id, attempt.beginRequest())
        assertEquals(pending, attempt.pending)
        assertEquals(origins, attempt.origins)

        // Second beginRequest without prepareRequest generates a fresh key and clears pending, still preserving origins.
        val secondId = attempt.beginRequest()
        assertNotEquals(id, secondId)
        assertEquals(secondId, attempt.requestId)
        assertNull(attempt.pending)
        assertEquals(origins, attempt.origins)

        // Once writing() marks attempted=true, both prepareRequest and beginRequest fail fast.
        attempt.writing()
        assertTrue(runCatching { attempt.prepareRequest(Uuid.random().toHexString(), null) }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { attempt.beginRequest() }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun cliResponseReleasesCommittedCandidateAfterTrailingThoughtWithoutSpuriousReset() {
        val quote = "$AGY_CONTENT_SAFETY_ERROR."
        val quoteHash = CliPrompts.hash(quote)

        // 1. m1(leading thought t1 + verified candidate) -> m2(trailing thought t2) -> checkEnd:
        //    releases verified quote text without emitting a spurious StreamChunk.Reset (preserving t1).
        val checkEndChunks = mutableListOf<StreamChunk>()
        val checkEndResp = CliResponse(checkEndChunks::add)
        checkEndResp.update(acpThought("m1", "t1-leading"))
        checkEndResp.update(acpText("m1", quote))
        checkEndResp.update(acpThought("m2", "t2-trailing"))
        val checkEndResult = checkEndResp.checkEnd(endTurn, tools = false, answerHash = quoteHash)
        assertEquals(
            AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE, verifiedQuote = true),
            checkEndResult,
        )
        assertTrue("Leading t1 on m1 must NOT be wiped by spurious Reset", checkEndChunks.none { it === StreamChunk.Reset })
        assertEquals(
            listOf("t1-leading"),
            checkEndChunks.filterIsInstance<StreamChunk.ReasoningDelta>().map { it.text },
        )
        assertEquals(
            quote,
            checkEndChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )

        // 2. Same sequence terminated via abortAndFlushPending(answerHash):
        //    releases verified quote text cleanly without spurious Reset.
        val abortChunks = mutableListOf<StreamChunk>()
        val abortResp = CliResponse(abortChunks::add)
        abortResp.update(acpThought("m1", "t1-abort"))
        abortResp.update(acpText("m1", quote))
        abortResp.update(acpThought("m2", "t2-trailing"))
        abortResp.abortAndFlushPending(answerHash = quoteHash)
        assertTrue("abortAndFlushPending must NOT emit spurious Reset when m1 needed no reset", abortChunks.none { it === StreamChunk.Reset })
        assertEquals(
            listOf("t1-abort"),
            abortChunks.filterIsInstance<StreamChunk.ReasoningDelta>().map { it.text },
        )
        assertEquals(
            quote,
            abortChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )

        // 3. Prior prose m0 -> m1(\n\n + candidate, needsResetBeforeCandidate = true) -> m2(thought) ->
        //    both checkEnd and abortAndFlushPending emit exactly one Reset before releasing verified quote
        //    (covering both payload hash and stripped+payload hash).
        for ((useAbort, useStrippedHash) in listOf(false to false, true to false, false to true, true to true)) {
            val chunks = mutableListOf<StreamChunk>()
            val resp = CliResponse(chunks::add)
            resp.update(acpText("m0", "Prior draft"))
            resp.update(acpText("m1", "\n\n$quote"))
            resp.update(acpThought("m2", "t2-drop"))
            val expectedHash = if (useStrippedHash) CliPrompts.hash("\n\n$quote") else quoteHash
            if (useAbort) {
                resp.abortAndFlushPending(answerHash = expectedHash)
            } else {
                val end = resp.checkEnd(endTurn, tools = false, answerHash = expectedHash)
                assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE, verifiedQuote = true), end)
            }
            assertEquals("Expected exactly one Reset between m0 and m1", 1, chunks.count { it === StreamChunk.Reset })
            val resetIdx = chunks.indexOfFirst { it === StreamChunk.Reset }
            val beforeReset = chunks.subList(0, resetIdx).filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
            val afterReset = chunks.subList(resetIdx + 1, chunks.size).filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
            assertEquals("Prior draft", beforeReset)
            assertEquals(if (useStrippedHash) "\n\n$quote" else quote, afterReset)
            assertTrue("Trailing m2 thought must be dropped", chunks.filterIsInstance<StreamChunk.ReasoningDelta>().isEmpty())
        }
    }

    @Test
    fun cliResponseNormalVisibleBodyFollowedByTrailingThoughtSucceedsForCompleteMaxTokensAndStepLimit() {
        val cases = listOf(
            "end_turn" to AcpPromptResult.AgyEnd.Kind.COMPLETE,
            "max_tokens" to AcpPromptResult.AgyEnd.Kind.MAX_TOKENS,
            "max_turn_requests" to AcpPromptResult.AgyEnd.Kind.STEP_LIMIT,
        )
        for ((stopReason, expectedKind) in cases) {
            val chunks = mutableListOf<StreamChunk>()
            val resp = CliResponse(chunks::add)
            resp.update(acpText("m1", "Normal visible body"))
            resp.update(acpThought("m2", "trailing-thought-on-new-id"))
            val end = resp.checkEnd(AcpPromptResult(stopReason, null), tools = false)
            assertEquals("stopReason=$stopReason must succeed as $expectedKind", AcpPromptResult.AgyEnd(expectedKind), end)
            assertTrue("Trailing thought must not trigger Reset", chunks.none { it === StreamChunk.Reset })
            assertEquals(
                "Normal visible body",
                chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
            )
            assertTrue("Trailing thought on m2 must not leak", chunks.filterIsInstance<StreamChunk.ReasoningDelta>().isEmpty())
        }
    }
}

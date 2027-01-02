package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.cli.AgyProviderAttempt
import me.rerere.rikkihub.data.cli.CliContentSafetyException
import me.rerere.rikkihub.data.cli.CliOutputTruncatedException
import me.rerere.rikkihub.data.cli.CliSourceException
import me.rerere.rikkihub.data.cli.CliStepLimitException
import me.rerere.rikkihub.data.datastore.NetworkSetting
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.service.RealChatServiceTestHarness
import me.rerere.rikkihub.service.resolveAgyClosedStopReason
import me.rerere.rikkihub.utils.JsonInstant
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class AgyResetAttemptLoopTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val model = Model(
        modelId = "agy-test-model",
        abilities = listOf(ModelAbility.TOOL),
    )

    private val agyProviderSetting = ProviderSetting.AntigravityCli(
        id = ProviderSetting.AntigravityCli.ID,
        models = listOf(model),
        hostId = "local",
        sourceRevision = "rev-1",
    )

    private val settings = Settings(
        providers = listOf(agyProviderSetting),
        networkSetting = NetworkSetting(enableAutoRetry = false),
    )

    private data class ScriptedAgyStep(
        val emit: suspend (
            attempt: AgyProviderAttempt?,
            requestId: String,
            send: (StreamChunk) -> Unit,
        ) -> Unit,
    )

    private fun cliInput(attempt: String, call: String = "initial", bytes: Long = 100L) = UIMessage.CliInput(
        attempt = attempt,
        messageId = null,
        part = 0,
        kind = "text",
        sha256 = "sha-$attempt-$call",
        totalBytes = bytes,
        retainedBytes = bytes,
        call = call,
    )

    private fun agyLoop(steps: List<ScriptedAgyStep>, invocations: AtomicInteger = AtomicInteger(0)): GenerationLoop {
        val queue = ArrayDeque(steps)
        val provider = object : Provider<ProviderSetting> by ScriptedProvider(ArrayDeque()) {
            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = channelFlowDeliveringFailure<StreamChunk> {
                invocations.incrementAndGet()
                val attempt = currentCoroutineContext()[AgyProviderAttempt]
                val reqId = attempt?.beginRequest() ?: Uuid.random().toHexString()
                val step = queue.removeFirstOrNull() ?: error("No scripted AGY step left")
                step.emit(attempt, reqId) { chunk ->
                    attempt?.pending?.offered(chunk)
                    trySend(chunk)
                }
            }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
        }
        val context = FakeContext(tempFolder.newFolder())
        return GenerationLoop(
            context = context,
            providerManager = ProviderManager(OkHttpClient(), context.cacheDir, context.filesDir).apply {
                registerProvider("antigravity_cli", provider)
            },
            json = JsonInstant,
        ).apply {
            statusStrings = StatusStringResolver { resId, args -> "status:$resId:" + args.joinToString(",") }
        }
    }

    @Test
    fun `streaming A to B reset delivers Interrupted A with INCOMPLETE then settles B with cumulative usage`() =
        runBlocking {
            val loop = agyLoop(
                listOf(
                    ScriptedAgyStep { attempt, reqId, send ->
                        attempt?.writing()
                        attempt?.input = listOf(cliInput(reqId, call = "initial", bytes = 100))
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Version A body"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Usage(UsageUpdate(promptTokens = 100)))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", "Version B body"))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Usage(UsageUpdate(completionTokens = 7)))
                        send(StreamChunk.Finish("end_turn", reqId, model.modelId))
                    }
                )
            )
            val frames = mutableListOf<AgyReplyFrame>()
            val chunks = mutableListOf<GenerationChunk>()
            loop.generateTextObserved(
                settings = settings,
                model = model,
                messages = listOf(UIMessage.user("write")),
                assistant = testAssistant().copy(streamOutput = true),
                onAgyReply = { frames += it },
            ).collect { chunks += it }

            val started = frames.filterIsInstance<AgyReplyFrame.Started>().single()
            assertNull(started.stepBase)
            val interrupted = frames.filterIsInstance<AgyReplyFrame.Interrupted>().single()
            assertEquals(started.request, interrupted.request)
            assertFalse(interrupted.attempt.hasStepBase)
            val msgA = interrupted.attempt.frame.messages.last()
            assertEquals(started.baseId, msgA.id)
            assertEquals("Version A body", msgA.toText())
            assertEquals(MessageStopReason.INCOMPLETE, msgA.stopReason)
            assertNotNull(msgA.finishedAt)
            assertNotEquals(msgA.id, interrupted.attempt.nextId)

            val settled = frames.filterIsInstance<AgyReplyFrame.Update>()
                .single { it.phase == AgyReplyFrame.Phase.SETTLED }
            val msgB = settled.frame.messages.last()
            assertEquals(interrupted.attempt.nextId, msgB.id)
            assertEquals("Version B body", msgB.toText())
            assertNull(msgB.stopReason)
            assertEquals(TokenUsage(promptTokens = 100, completionTokens = 7, totalTokens = 107), msgB.usage)

            val closed = frames.filterIsInstance<AgyReplyFrame.Closed>().single()
            assertEquals(started.request, closed.request)
            assertNull(closed.failure)
            assertEquals(listOf(started.request), closed.facts.input.map { it.attempt })

            assertEquals(1, chunks.filterIsInstance<GenerationChunk.StepFinished>().size)
            assertEquals(1, chunks.filterIsInstance<GenerationChunk.GenerationEnd>().size)
            assertTrue("ordinary AGY text frames must go through onAgyReply, not Flow Messages", chunks.none { it is GenerationChunk.Messages })
        }

    @Test
    fun `non-stream A to B reset emits zero previews and delivers Interrupted A then SETTLED B`() = runBlocking {
        val loop = agyLoop(
            listOf(
                ScriptedAgyStep { attempt, reqId, send ->
                    attempt?.writing()
                    send(StreamChunk.TextStart("1"))
                    send(StreamChunk.TextDelta("1", "Non-stream A"))
                    send(StreamChunk.TextEnd("1"))
                    send(StreamChunk.Reset)
                    send(StreamChunk.TextStart("2"))
                    send(StreamChunk.TextDelta("2", "Non-stream B"))
                    send(StreamChunk.TextEnd("2"))
                    send(StreamChunk.Finish("end_turn", reqId, model.modelId))
                }
            )
        )
        val frames = mutableListOf<AgyReplyFrame>()
        loop.generateTextObserved(
            settings = settings,
            model = model,
            messages = listOf(UIMessage.user("write")),
            assistant = testAssistant().copy(streamOutput = false),
            onAgyReply = { frames += it },
        ).collect {}

        assertTrue(frames.none { it is AgyReplyFrame.Update && it.phase == AgyReplyFrame.Phase.PREVIEW })
        val interrupted = frames.filterIsInstance<AgyReplyFrame.Interrupted>().single()
        assertEquals("Non-stream A", interrupted.attempt.frame.messages.last().toText())
        val settled = frames.filterIsInstance<AgyReplyFrame.Update>().single { it.phase == AgyReplyFrame.Phase.SETTLED }
        assertEquals(interrupted.attempt.nextId, settled.frame.messages.last().id)
        assertEquals("Non-stream B", settled.frame.messages.last().toText())
    }

    @Test
    fun `pure reasoning before Reset or before failure never creates an interrupted version or FAILED update`() =
        runBlocking {
            // Case 1: Pure reasoning -> Reset -> visible text
            val loop1 = agyLoop(
                listOf(
                    ScriptedAgyStep { attempt, reqId, send ->
                        attempt?.writing()
                        send(StreamChunk.ReasoningStart("1"))
                        send(StreamChunk.ReasoningDelta("1", "silent thought"))
                        send(StreamChunk.ReasoningEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", "visible answer"))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, model.modelId))
                    }
                )
            )
            val frames1 = mutableListOf<AgyReplyFrame>()
            loop1.generateTextObserved(
                settings = settings,
                model = model,
                messages = listOf(UIMessage.user("think")),
                assistant = testAssistant().copy(streamOutput = true),
                onAgyReply = { frames1 += it },
            ).collect {}

            val started1 = frames1.filterIsInstance<AgyReplyFrame.Started>().single()
            assertTrue("pure reasoning must not emit Interrupted", frames1.none { it is AgyReplyFrame.Interrupted })
            val settled1 = frames1.filterIsInstance<AgyReplyFrame.Update>().single { it.phase == AgyReplyFrame.Phase.SETTLED }
            assertEquals("ID must stay on baseId after pure reasoning Reset", started1.baseId, settled1.frame.messages.last().id)
            assertEquals("visible answer", settled1.frame.messages.last().toText())

            // Case 2: Pure reasoning -> error
            val loop2 = agyLoop(
                listOf(
                    ScriptedAgyStep { attempt, _, send ->
                        attempt?.writing()
                        send(StreamChunk.ReasoningStart("1"))
                        send(StreamChunk.ReasoningDelta("1", "only thinking"))
                        throw CliSourceException("blocked")
                    }
                )
            )
            val frames2 = mutableListOf<AgyReplyFrame>()
            val err = runCatching {
                loop2.generateTextObserved(
                    settings = settings,
                    model = model,
                    messages = listOf(UIMessage.user("think")),
                    assistant = testAssistant().copy(streamOutput = true),
                    onAgyReply = { frames2 += it },
                ).collect {}
            }.exceptionOrNull()
            assertTrue(err is CliSourceException)
            assertTrue(
                "pure reasoning failure must not emit Update(FAILED)",
                frames2.none { it is AgyReplyFrame.Update && it.phase == AgyReplyFrame.Phase.FAILED },
            )
            val closed2 = frames2.filterIsInstance<AgyReplyFrame.Closed>().single()
            assertTrue(closed2.failure is CliSourceException)
        }

    @Test
    fun `multi-step tool run isolates receipts per request and preserves executed tool slot across step 2 reset`() =
        runBlocking {
            val executions = AtomicInteger(0)
            val echoTool = Tool(
                name = "echo_tool",
                description = "echo",
                parameters = { InputSchema.Obj(properties = JsonObject(emptyMap()), required = null) },
                execute = { _: JsonElement ->
                    executions.incrementAndGet()
                    listOf(UIMessagePart.Text("""{"ok":true}"""))
                },
            )
            val loop = agyLoop(
                listOf(
                    // Step 1: A0 -> Reset -> A1 with tool call; F1 bound to r1.
                    ScriptedAgyStep { attempt, reqId, send ->
                        attempt?.writing()
                        attempt?.input = listOf(cliInput(reqId, call = "initial", bytes = 10))
                        attempt?.cliNotices = listOf(UIMessage.CliNotice(attempt = reqId, prompt = 0, kind = "compacted"))
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "A0 draft"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", "A1 calling tool"))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.ToolCallStart("c1", "echo_tool", toolCallId = "c1"))
                        send(StreamChunk.ToolCallDelta("c1", inputDelta = "{}"))
                        send(StreamChunk.ToolCallEnd("c1"))
                        send(StreamChunk.Finish("tool_calls", reqId, model.modelId))
                    },
                    // Step 2: stepBase = A1(T) -> alpha -> Reset -> A2(T, beta); F2 bound to r2.
                    ScriptedAgyStep { attempt, reqId, send ->
                        attempt?.writing()
                        attempt?.input = listOf(cliInput(reqId, call = "tool", bytes = 20))
                        send(StreamChunk.TextStart("3"))
                        send(StreamChunk.TextDelta("3", "alpha"))
                        send(StreamChunk.TextEnd("3"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("4"))
                        send(StreamChunk.TextDelta("4", "beta"))
                        send(StreamChunk.TextEnd("4"))
                        send(StreamChunk.Finish("end_turn", reqId, model.modelId))
                    },
                )
            )
            val frames = mutableListOf<AgyReplyFrame>()
            val flowMessages = mutableListOf<GenerationChunk.Messages>()
            loop.generateTextObserved(
                settings = settings,
                model = model,
                messages = listOf(UIMessage.user("run tool")),
                assistant = testAssistant().copy(streamOutput = true),
                tools = listOf(echoTool),
                onAgyReply = { frames += it },
            ).collect { chunk ->
                if (chunk is GenerationChunk.Messages) flowMessages += chunk
            }

            assertEquals("tool must execute strictly once", 1, executions.get())
            val starts = frames.filterIsInstance<AgyReplyFrame.Started>()
            val closedList = frames.filterIsInstance<AgyReplyFrame.Closed>()
            val interrupts = frames.filterIsInstance<AgyReplyFrame.Interrupted>()
            assertEquals(2, starts.size)
            assertEquals(2, closedList.size)
            assertEquals(2, interrupts.size)

            val r1 = starts[0].request
            val r2 = starts[1].request
            assertNotEquals(r1, r2)
            assertEquals(listOf(r1), closedList[0].facts.input.map { it.attempt })
            assertEquals(listOf(r1), closedList[0].facts.notices.map { it.attempt })
            assertEquals(listOf(r2), closedList[1].facts.input.map { it.attempt })
            assertTrue(closedList[1].facts.notices.isEmpty())

            // Tool frames from Step 1 freeze agyRequest == r1.
            assertTrue(flowMessages.isNotEmpty())
            assertTrue(flowMessages.all { it.agyRequest == r1 })

            // Step 2 starts from A1 (the replacement from Step 1), interrupts A1 -> A2 with hasStepBase=true.
            val a1Id = interrupts[0].attempt.nextId
            assertEquals(a1Id, starts[1].baseId)
            assertEquals(a1Id, starts[1].stepBase)
            assertTrue(interrupts[1].attempt.hasStepBase)
            val a1Interrupted = interrupts[1].attempt.frame.messages.last()
            assertEquals(a1Id, a1Interrupted.id)
            assertTrue(a1Interrupted.toText().contains("alpha"))
            assertEquals(1, a1Interrupted.getTools().size)
            assertTrue(a1Interrupted.getTools().single().isExecuted)

            // Final settled A2 keeps executed tool T and "beta", without "alpha", and stepMap links root A1 -> A2.
            val settled2 = frames.filterIsInstance<AgyReplyFrame.Update>()
                .last { it.phase == AgyReplyFrame.Phase.SETTLED }
            val a2Id = interrupts[1].attempt.nextId
            val a2Final = settled2.frame.messages.last()
            assertEquals(a2Id, a2Final.id)
            assertEquals(a1Id, settled2.frame.stepMap?.rootMessageId)
            assertEquals(a2Id, settled2.frame.stepMap?.messageId)
            assertEquals(1, a2Final.getTools().size)
            assertTrue(a2Final.getTools().single().isExecuted)
            assertTrue(a2Final.toText().contains("beta"))
            assertFalse("A2 must not retain alpha from interrupted A1", a2Final.toText().contains("alpha"))
        }

    @Test
    fun `checkpoint failure on Interrupted aborts without switching to B or retrying`() = runBlocking {
        val invocations = AtomicInteger(0)
        val loop = agyLoop(
            listOf(
                ScriptedAgyStep { attempt, reqId, send ->
                    attempt?.writing()
                    send(StreamChunk.TextStart("1"))
                    send(StreamChunk.TextDelta("1", "A body"))
                    send(StreamChunk.TextEnd("1"))
                    send(StreamChunk.Reset)
                    send(StreamChunk.TextStart("2"))
                    send(StreamChunk.TextDelta("2", "B body"))
                    send(StreamChunk.TextEnd("2"))
                    send(StreamChunk.Finish("end_turn", reqId, model.modelId))
                }
            ),
            invocations = invocations,
        )
        val frames = mutableListOf<AgyReplyFrame>()
        val saveError = IOException("disk full on Interrupted")
        val failure = runCatching {
            loop.generateTextObserved(
                settings = settings.copy(networkSetting = NetworkSetting(enableAutoRetry = true)),
                model = model,
                messages = listOf(UIMessage.user("hi")),
                assistant = testAssistant(),
                onAgyReply = { frame ->
                    frames += frame
                    if (frame is AgyReplyFrame.Interrupted) throw saveError
                },
            ).collect {}
        }.exceptionOrNull()

        assertTrue("expected IOException, got $failure", failure is IOException)
        assertEquals("must not retry after callback failure", 1, invocations.get())
        assertTrue(
            "must never emit B updates after Interrupted failed",
            frames.filterIsInstance<AgyReplyFrame.Update>().none { it.phase == AgyReplyFrame.Phase.SETTLED },
        )
        val closed = frames.filterIsInstance<AgyReplyFrame.Closed>().single()
        assertTrue(closed.failure is IOException)
    }

    @Test
    fun `save failures on FAILED and CANCELLED are preserved as suppressed and never swallowed`() = runBlocking {
        // 1. FAILED save error is preserved on original provider failure without retrying.
        val failInvocations = AtomicInteger(0)
        val failLoop = agyLoop(
            listOf(
                ScriptedAgyStep { attempt, _, send ->
                    attempt?.writing()
                    send(StreamChunk.TextStart("1"))
                    send(StreamChunk.TextDelta("1", "partial before error"))
                    throw CliSourceException("content safety")
                }
            ),
            invocations = failInvocations,
        )
        val failedSaveError = IOException("checkpoint save failed on FAILED")
        val failFrames = mutableListOf<AgyReplyFrame>()
        val providerErr = runCatching {
            failLoop.generateTextObserved(
                settings = settings.copy(networkSetting = NetworkSetting(enableAutoRetry = true)),
                model = model,
                messages = listOf(UIMessage.user("hi")),
                assistant = testAssistant(),
                onAgyReply = { frame ->
                    failFrames += frame
                    if (frame is AgyReplyFrame.Update && frame.phase == AgyReplyFrame.Phase.FAILED) {
                        throw failedSaveError
                    }
                },
            ).collect {}
        }.exceptionOrNull()

        assertTrue("original CliSourceException must be preserved", providerErr is CliSourceException)
        assertTrue(
            "FAILED update frame must have been emitted",
            failFrames.any { it is AgyReplyFrame.Update && it.phase == AgyReplyFrame.Phase.FAILED },
        )
        val closedFailed = failFrames.filterIsInstance<AgyReplyFrame.Closed>().single().failure
        assertTrue("Closed failure must be CliSourceException", closedFailed is CliSourceException)
        assertTrue(
            "FAILED save error must be attached to Closed failure",
            closedFailed!!.suppressed.any { it === failedSaveError },
        )
        assertTrue(
            "FAILED save error must survive coroutine stack trace recovery",
            generateSequence(providerErr) { it.cause }.flatMap { it.suppressed.asSequence() }.any { it === failedSaveError },
        )
        assertEquals(1, failInvocations.get())

        // 2. CANCELLED save error escapes StreamAttemptCollector catch and attaches to CancellationException.
        val cancelSaveError = IOException("checkpoint save failed on CANCELLED")
        val cancelLoop = agyLoop(
            listOf(
                ScriptedAgyStep { attempt, _, send ->
                    attempt?.writing()
                    send(StreamChunk.TextStart("1"))
                    send(StreamChunk.TextDelta("1", "partial before cancel"))
                    throw CancellationException("user stopped")
                }
            ),
        )
        val cancelFrames = mutableListOf<AgyReplyFrame>()
        val cancelErr = runCatching {
            cancelLoop.generateTextObserved(
                settings = settings,
                model = model,
                messages = listOf(UIMessage.user("hi")),
                assistant = testAssistant().copy(streamOutput = false),
                onAgyReply = { frame ->
                    cancelFrames += frame
                    if (frame is AgyReplyFrame.Update && frame.phase == AgyReplyFrame.Phase.CANCELLED) {
                        throw cancelSaveError
                    }
                },
            ).collect {}
        }.exceptionOrNull()

        assertTrue("expected CancellationException, got $cancelErr", cancelErr is CancellationException)
        assertTrue(
            "CANCELLED update frame must have been emitted",
            cancelFrames.any { it is AgyReplyFrame.Update && it.phase == AgyReplyFrame.Phase.CANCELLED },
        )
        val closedCancel = cancelFrames.filterIsInstance<AgyReplyFrame.Closed>().single().failure
        assertTrue("Closed failure must be CancellationException", closedCancel is CancellationException)
        assertTrue(
            "CANCELLED save error must be attached to Closed failure",
            closedCancel!!.suppressed.any { it === cancelSaveError },
        )
        assertTrue(
            "CANCELLED save error must survive coroutine stack trace recovery",
            generateSequence(cancelErr) { it.cause }.flatMap { it.suppressed.asSequence() }.any { it === cancelSaveError },
        )
    }

    @Test
    fun `cancellation after collectAttempt succeeds before SETTLED performs tool-free safe settlement in finally`() =
        runBlocking {
            val loop = agyLoop(
                listOf(
                    ScriptedAgyStep { attempt, reqId, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "finished text before transform cancel"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.ToolCallStart("t1", "echo_tool", toolCallId = "t1"))
                        send(StreamChunk.ToolCallDelta("t1", inputDelta = "{}"))
                        send(StreamChunk.ToolCallEnd("t1"))
                        send(StreamChunk.Finish("tool_calls", reqId, model.modelId))
                    }
                )
            )
            var cancelOnce = true
            val cancellingTransformer = object : OutputMessageTransformer {
                override suspend fun transform(
                    ctx: TransformerContext,
                    messages: List<UIMessage>,
                ): List<UIMessage> {
                    if (cancelOnce) {
                        cancelOnce = false
                        throw CancellationException("cancelled during output transform")
                    }
                    return messages
                }
            }
            val frames = mutableListOf<AgyReplyFrame>()
            val err = runCatching {
                loop.generateTextObserved(
                    settings = settings,
                    model = model,
                    messages = listOf(UIMessage.user("hi")),
                    outputTransformers = listOf(cancellingTransformer),
                    assistant = testAssistant().copy(streamOutput = false),
                    onAgyReply = { frames += it },
                ).collect {}
            }.exceptionOrNull()

            assertTrue(err is CancellationException)
            val fallback = frames.filterIsInstance<AgyReplyFrame.Update>()
                .single { it.phase == AgyReplyFrame.Phase.CANCELLED }
            val fallbackMsg = fallback.frame.messages.last()
            assertEquals("finished text before transform cancel", fallbackMsg.toText())
            assertTrue("finally fallback must strip unexecuted new tools", fallbackMsg.getTools().isEmpty())
            assertEquals(MessageStopReason.INCOMPLETE, fallbackMsg.stopReason)
            assertEquals(1, frames.filterIsInstance<AgyReplyFrame.Closed>().size)
        }

    @Test
    fun `onAgyRevisionFacts binds facts to candidateId without installing onAgyReply`() = runBlocking {
        val loop = agyLoop(
            listOf(
                ScriptedAgyStep { attempt, reqId, send ->
                    attempt?.writing()
                    attempt?.input = listOf(cliInput(reqId, call = "initial", bytes = 42))
                    send(StreamChunk.TextStart("1"))
                    send(StreamChunk.TextDelta("1", "revised draft"))
                    send(StreamChunk.TextEnd("1"))
                    send(StreamChunk.Finish("end_turn", reqId, model.modelId))
                }
            )
        )
        val revisionFacts = mutableListOf<Pair<Uuid, AgyFacts>>()
        val emittedMessages = mutableListOf<UIMessage>()
        loop.generateTextObserved(
            settings = settings,
            model = model,
            messages = listOf(UIMessage.user("revise")),
            assistant = testAssistant().copy(streamOutput = true),
            onAgyRevisionFacts = { id, facts -> revisionFacts += id to facts },
        ).collect { chunk ->
            if (chunk is GenerationChunk.Messages) emittedMessages += chunk.messages.last()
        }

        assertTrue(emittedMessages.isNotEmpty())
        val (candidateId, facts) = revisionFacts.single()
        assertEquals(emittedMessages.last().id, candidateId)
        assertEquals(listOf(facts.request), facts.input.map { it.attempt })
    }

    @Test
    fun `Closed upgrades null or INCOMPLETE stopReason to specific AGY failure without downgrading or touching user stop`() =
        runBlocking {
            // Exercise REAL Closed delivery end-to-end through GenerationLoop + ChatService + ConversationRepository:
            // Attempt A -> Reset -> Attempt B fails with CliContentSafetyException.
            // Verify non-selected old attempt A stays INCOMPLETE with Closed facts, selected B upgrades to CONTENT_FILTER,
            // and both live state and persisted repo match.
            val reqIds = mutableListOf<String>()
            val queue = ArrayDeque<suspend (AgyProviderAttempt?, String, (StreamChunk) -> Unit) -> Unit>(
                listOf(
                    { attempt, reqId, send ->
                        reqIds += reqId
                        attempt?.writing()
                        attempt?.input = listOf(cliInput(reqId, call = "initial", bytes = 88))
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Old attempt A body"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", "Current attempt B body"))
                        send(StreamChunk.TextEnd("2"))
                        throw CliContentSafetyException()
                    },
                    { attempt, reqId, send ->
                        reqIds += reqId
                        attempt?.writing()
                        attempt?.input = listOf(cliInput(reqId, call = "initial", bytes = 64))
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "User stopped body"))
                        kotlinx.coroutines.awaitCancellation()
                    },
                )
            )
            val provider = object : Provider<ProviderSetting.AntigravityCli> {
                override suspend fun listModels(providerSetting: ProviderSetting.AntigravityCli) = providerSetting.models
                override suspend fun generateText(
                    providerSetting: ProviderSetting.AntigravityCli,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ) = error("unused")

                override suspend fun streamText(
                    providerSetting: ProviderSetting.AntigravityCli,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<StreamChunk> = channelFlowDeliveringFailure<StreamChunk> {
                    val attempt = currentCoroutineContext()[AgyProviderAttempt]
                    val reqId = attempt?.beginRequest() ?: Uuid.random().toHexString()
                    val step = synchronized(queue) { queue.removeFirst() }
                    step(attempt, reqId) { chunk ->
                        attempt?.pending?.offered(chunk)
                        trySend(chunk)
                    }
                }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
            }

            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("closed-real-delivery"),
                streamOutput = true,
                customAgyProvider = provider,
            )
            try {
                harness.start()
                // 1. Real Closed delivery on A -> Reset -> B (CONTENT_FILTER)
                val conv1 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv1.id, listOf(UIMessagePart.Text("write")))
                harness.awaitCondition("conv1 finished") {
                    harness.chatService.getGenerationJobStateFlow(conv1.id).first() == null &&
                        (harness.repo.getConversationById(conv1.id)?.messageNodes?.size ?: 0) >= 2
                }
                val live1 = harness.chatService.getConversationFlow(conv1.id).value
                val persisted1 = checkNotNull(harness.repo.getConversationById(conv1.id))
                for ((label, state) in listOf("live" to live1, "persisted" to persisted1)) {
                    val node = state.messageNodes[1]
                    assertEquals("$label: both A and B present", 2, node.messages.size)
                    assertEquals("$label: B selected", 1, node.selectIndex)
                    val oldA = node.messages[0]
                    val curB = node.messages[1]
                    assertEquals("$label: non-selected old A stays INCOMPLETE", MessageStopReason.INCOMPLETE, oldA.stopReason)
                    assertEquals("$label: old A received Closed cliInput", listOf(reqIds[0]), oldA.cliInput.map { it.attempt })
                    assertEquals("$label: selected B upgraded to CONTENT_FILTER", MessageStopReason.CONTENT_FILTER, curB.stopReason)
                    assertEquals("$label: selected B marked uncertain", "uncertain", curB.cliHistoryStatus)
                    assertEquals("$label: selected B received Closed cliInput", listOf(reqIds[0]), curB.cliInput.map { it.attempt })
                }

                // 2. User-stopped attempt receives Closed facts without overwriting user-stop freeze.
                val conv2 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv2.id, listOf(UIMessagePart.Text("stop me")))
                harness.awaitCondition("conv2 preview persisted") {
                    harness.repo.getConversationById(conv2.id)?.messageNodes?.getOrNull(1)
                        ?.currentMessage?.toText() == "User stopped body"
                }
                harness.chatService.stopGeneration(conv2.id)
                harness.awaitIdle(conv2.id)
                val persisted2 = checkNotNull(harness.repo.getConversationById(conv2.id))
                val stoppedMsg = persisted2.messageNodes[1].currentMessage
                assertNotNull("User-stopped message remains frozen", stoppedMsg.stopped)
                assertEquals(MessageStopReason.INCOMPLETE, stoppedMsg.stopReason)
                assertEquals(listOf(reqIds[1]), stoppedMsg.cliInput.map { it.attempt })
            } finally {
                harness.close()
            }

            // Also verify direct helper invariants for non-downgrade.
            assertEquals(
                MessageStopReason.CONTENT_FILTER,
                resolveAgyClosedStopReason(MessageStopReason.CONTENT_FILTER, stopped = false, failure = CliSourceException("generic")),
            )
            assertEquals(
                MessageStopReason.MAX_TOKENS,
                resolveAgyClosedStopReason(MessageStopReason.MAX_TOKENS, stopped = false, failure = CliStepLimitException()),
            )
            assertEquals(
                MessageStopReason.INCOMPLETE,
                resolveAgyClosedStopReason(MessageStopReason.INCOMPLETE, stopped = true, failure = CliContentSafetyException()),
            )
        }

    @Test
    fun `P2-3 attachSuppressedPreservingRoot terminates safely on cyclic and deep cause chains`() {
        // Cyclic cause chain: A -> B -> A (no reflective access to JDK internals required)
        class CyclicException(message: String) : RuntimeException(message) {
            var nextCause: Throwable? = null
            override val cause: Throwable? get() = nextCause
        }
        val a = CyclicException("cycle-A")
        val b = CyclicException("cycle-B")
        a.nextCause = b
        b.nextCause = a

        val extra = IllegalStateException("suppressed-cleanup")
        a.attachSuppressedPreservingRoot(extra)
        assertTrue("Suppressed error attached to outer cycle node", a.suppressed.any { it === extra })
        assertTrue("Suppressed error attached to deepest visited cause node", b.suppressed.any { it === extra })

        // Deep chain (> 8 levels) stops at depth 8 without walking unboundedly.
        var deep: Throwable = IllegalArgumentException("level-12")
        val chain = mutableListOf(deep)
        for (i in 11 downTo 0) {
            deep = RuntimeException("level-$i", deep)
            chain.add(0, deep)
        }
        val extraDeep = IllegalStateException("suppressed-deep")
        chain[0].attachSuppressedPreservingRoot(extraDeep)
        assertTrue(chain[0].suppressed.any { it === extraDeep })
        assertTrue("Depth-8 node receives suppressed error", chain[8].suppressed.any { it === extraDeep })
        assertFalse("Beyond depth-8 node is not traversed", chain[12].suppressed.any { it === extraDeep })
    }
}

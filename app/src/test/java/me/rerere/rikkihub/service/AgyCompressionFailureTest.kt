package me.rerere.rikkihub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.isContextLengthError
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.CompressionSummaryTruncatedException
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.ScriptedProvider
import me.rerere.rikkihub.data.ai.prompts.buildChunkFinalPrompt
import me.rerere.rikkihub.data.ai.prompts.buildChunkStagePrompt
import me.rerere.rikkihub.data.ai.testAssistant
import me.rerere.rikkihub.data.ai.testChatModel
import me.rerere.rikkihub.data.ai.testGenerationLoop
import me.rerere.rikkihub.data.ai.testSettings
import me.rerere.rikkihub.data.board.AgySummary
import me.rerere.rikkihub.data.board.BoardAgyHost
import me.rerere.rikkihub.data.board.CollaborationStatus
import me.rerere.rikkihub.data.board.InMemoryBoardStewardDAO
import me.rerere.rikkihub.data.cli.AGY_CONTENT_SAFETY_ERROR
import me.rerere.rikkihub.data.cli.AGY_EXECUTOR_ERROR
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpPromptResult
import me.rerere.rikkihub.data.cli.AcpSessionChannelTest.FakeAgent
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliContentSafetyException
import me.rerere.rikkihub.data.cli.CliContextBudgetException
import me.rerere.rikkihub.data.cli.CliInputTooLargeException
import me.rerere.rikkihub.data.cli.CliOutputTruncatedException
import me.rerere.rikkihub.data.cli.CliStepLimitException
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.NetworkSetting
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.ui.pages.chat.recoverableCause
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class AgyCompressionFailureTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resLabel(id: Int): String = when (id) {
        R.string.chat_page_compress_summary_blocked -> "res:blocked"
        R.string.chat_page_compress_summary_truncated -> "res:truncated"
        R.string.chat_page_compress_summary_incomplete -> "res:incomplete"
        else -> "res:$id"
    }

    private fun agySettings(model: me.rerere.ai.provider.Model) = Settings(
        providers = listOf(
            ProviderSetting.AntigravityCli(
                id = ProviderSetting.AntigravityCli.ID,
                models = listOf(model),
                hostId = "local",
            ),
        ),
        networkSetting = NetworkSetting(enableAutoRetry = false),
    )

    private fun loopWithGenerator(
        calls: AtomicInteger,
        onGenerate: suspend (Int, List<UIMessage>, TextGenerationParams) -> TextGenerationResult,
    ): me.rerere.rikkihub.data.ai.GenerationLoop {
        val provider = object : Provider<ProviderSetting> by ScriptedProvider(ArrayDeque()) {
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult = onGenerate(calls.incrementAndGet(), messages, params)
        }
        val context = FakeContext(tempFolder.newFolder())
        return me.rerere.rikkihub.data.ai.GenerationLoop(
            context = context,
            providerManager = ProviderManager(OkHttpClient(), context.cacheDir, context.filesDir).apply {
                registerProvider("antigravity_cli", provider)
                registerProvider("openai", provider)
            },
            json = me.rerere.rikkihub.utils.JsonInstant,
        )
    }

    @Test
    fun generationLoopSingleAndStandaloneCompressionMapSpecificAgyExceptionsWithoutResplitting() = runBlocking {
        val cases = listOf(
            Triple(CliContentSafetyException(), MessageStopReason.CONTENT_FILTER, "content_filter"),
            Triple(
                IllegalStateException("maximum context length exceeded", CliContentSafetyException()),
                MessageStopReason.CONTENT_FILTER,
                "content_filter",
            ),
            Triple(CliOutputTruncatedException(), MessageStopReason.MAX_TOKENS, "max_tokens"),
            Triple(CliStepLimitException(), MessageStopReason.STEP_LIMIT, "max_turn_requests"),
        )
        for ((failure, expectedReason, expectedRaw) in cases) {
            val model = testChatModel()
            val singleCalls = AtomicInteger(0)
            val singleErr = assertThrows(
                "single-pass must classify ${failure.javaClass.simpleName}",
                CompressionSummaryTruncatedException::class.java,
            ) {
                runBlocking {
                    loopWithGenerator(singleCalls) { _, _, _ -> throw failure }.generateCompressionSummary(
                        settings = agySettings(model),
                        model = model,
                        messages = listOf(UIMessage.user("hello"), UIMessage.assistant("world")),
                        inputTransformers = emptyList(),
                        assistant = testAssistant(),
                        memories = emptyList(),
                        toolSnapshotProvider = { me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot(emptyList(), emptyMap()) },
                        compressPrompt = "SUMMARIZE",
                        conversationSystemPrompt = null,
                        turn = null,
                        conversationId = Uuid.random(),
                    )
                }
            }
            assertEquals(expectedReason, singleErr.stopReason)
            assertEquals(expectedRaw, singleErr.rawFinishReason)
            assertEquals("single-pass must not retry on $expectedRaw", 1, singleCalls.get())
            assertFalse("classified failure must never trigger context-length split", singleErr.isContextLengthError())

            val chunkCalls = AtomicInteger(0)
            val chunkErr = assertThrows(
                "standalone must classify ${failure.javaClass.simpleName} without shrinking",
                CompressionSummaryTruncatedException::class.java,
            ) {
                runBlocking {
                    loopWithGenerator(chunkCalls) { _, _, _ -> throw failure }.generateStandaloneCompressionSummary(
                        settings = agySettings(model),
                        model = model,
                        assistant = testAssistant(),
                        conversationId = Uuid.random(),
                        materials = (1..4).map { "Block $it " + "text ".repeat(20) },
                        initialPreviousSummary = "",
                        inputBudgetTokens = 600,
                        summaryTokens = 80,
                        maxRequests = 6,
                        timeoutSeconds = null,
                        renderStage = { prev, seg, t -> buildChunkStagePrompt(prev, seg, "", t, "English") },
                        renderFinal = { prev, seg, t -> buildChunkFinalPrompt("## Summary", prev, seg, "", t, "English") },
                    )
                }
            }
            assertEquals(expectedReason, chunkErr.stopReason)
            assertEquals(expectedRaw, chunkErr.rawFinishReason)
            assertEquals("standalone must not shrink/retry on $expectedRaw", 1, chunkCalls.get())
        }
    }

    @Test
    fun generationLoopPreservesContextBudgetExceptionCancellationAndLegitimateChunkSplit() = runBlocking {
        val model = testChatModel()

        // CliContextBudgetException passes through untouched (not converted into CompressionSummaryTruncatedException).
        val budgetCalls = AtomicInteger(0)
        val budgetErr = runCatching {
            loopWithGenerator(budgetCalls) { _, _, _ -> throw CliContextBudgetException() }.generateCompressionSummary(
                settings = agySettings(model),
                model = model,
                messages = listOf(UIMessage.user("hello")),
                inputTransformers = emptyList(),
                assistant = testAssistant(),
                memories = emptyList(),
                toolSnapshotProvider = { me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot(emptyList(), emptyMap()) },
                compressPrompt = "SUMMARIZE",
                conversationSystemPrompt = null,
                turn = null,
                conversationId = Uuid.random(),
            )
        }.exceptionOrNull()
        assertTrue("Expected CliContextBudgetException, got $budgetErr", budgetErr is CliContextBudgetException)

        // CancellationException passes through untouched.
        val cancelCalls = AtomicInteger(0)
        val cancelErr = runCatching {
            loopWithGenerator(cancelCalls) { _, _, _ -> throw CancellationException("cancelled") }.generateCompressionSummary(
                settings = testSettings(model),
                model = model,
                messages = listOf(UIMessage.user("hello")),
                inputTransformers = emptyList(),
                assistant = testAssistant(),
                memories = emptyList(),
                toolSnapshotProvider = { me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot(emptyList(), emptyMap()) },
                compressPrompt = "SUMMARIZE",
                conversationSystemPrompt = null,
                turn = null,
                conversationId = Uuid.random(),
            )
        }.exceptionOrNull()
        assertTrue("Expected CancellationException, got $cancelErr", cancelErr is CancellationException)

        // Legitimate CliInputTooLargeException before agy.writing() still splits and succeeds.
        val splitCalls = AtomicInteger(0)
        val splitResult = loopWithGenerator(splitCalls) { call, _, _ ->
            if (call == 1) throw CliInputTooLargeException(actualBytes = 80_000, limitBytes = 40_000)
            TextGenerationResult("r$call", model.modelId, UIMessage.assistant("STAGE_$call"), "end_turn")
        }.generateStandaloneCompressionSummary(
            settings = agySettings(model),
            model = model,
            assistant = testAssistant(),
            conversationId = Uuid.random(),
            materials = (1..4).map { "Material $it " + "alpha beta gamma ".repeat(25) },
            initialPreviousSummary = "",
            inputBudgetTokens = 1_500,
            summaryTokens = 80,
            maxRequests = 8,
            timeoutSeconds = null,
            renderStage = { prev, seg, t -> buildChunkStagePrompt(prev, seg, "", t, "English") },
            renderFinal = { prev, seg, t -> buildChunkFinalPrompt("## Summary", prev, seg, "", t, "English") },
        )
        assertTrue("Legitimate pre-write input overflow must shrink and retry", splitCalls.get() > 1)
        assertTrue(splitResult.summary.startsWith("STAGE_"))
    }

    @Test
    fun compressionRejectionMapsEveryStopReasonToExistingCodesAndResources() {
        val blocked = buildCompressionRejection(
            CompressionSummaryTruncatedException(MessageStopReason.CONTENT_FILTER, "content_filter"),
            ::resLabel,
        )
        assertEquals(CompressErrorCodes.SUMMARY_BLOCKED, blocked.code)
        assertEquals("res:blocked", blocked.message)

        val truncated = buildCompressionRejection(
            CompressionSummaryTruncatedException(MessageStopReason.MAX_TOKENS, "max_tokens"),
            ::resLabel,
        )
        assertEquals(CompressErrorCodes.SUMMARY_TRUNCATED, truncated.code)
        assertEquals("res:truncated", truncated.message)

        for (reason in listOf(MessageStopReason.STEP_LIMIT, MessageStopReason.INCOMPLETE)) {
            val incomplete = buildCompressionRejection(
                CompressionSummaryTruncatedException(reason, reason.name.lowercase()),
                ::resLabel,
            )
            assertEquals(CompressErrorCodes.SUMMARY_INCOMPLETE, incomplete.code)
            assertEquals("res:incomplete", incomplete.message)
        }
    }

    @Test
    fun nativeCompactRejectsExplicitFailuresEvenWhenCompactionUpdateReportedCompleted() {
        val mapper: (CompressionSummaryTruncatedException) -> CompressRejectedException = {
            buildCompressionRejection(it, ::resLabel)
        }

        val blocked = assertThrows(CompressRejectedException::class.java) {
            validateNativeCompactResult(
                result = AcpPromptResult("end_turn", null, agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER)),
                eventStatus = "completed",
                incompleteMessage = "compact-incomplete",
                mapTruncated = mapper,
            )
        }
        assertEquals(CompressErrorCodes.SUMMARY_BLOCKED, blocked.code)
        assertEquals("res:blocked", blocked.message)

        for (kind in listOf(AcpPromptResult.AgyEnd.Kind.OUTPUT_LIMIT, AcpPromptResult.AgyEnd.Kind.MAX_TOKENS)) {
            val truncated = assertThrows(CompressRejectedException::class.java) {
                validateNativeCompactResult(
                    result = AcpPromptResult("end_turn", null, agyEnd = AcpPromptResult.AgyEnd(kind)),
                    eventStatus = "completed",
                    incompleteMessage = "compact-incomplete",
                    mapTruncated = mapper,
                )
            }
            assertEquals(kind.name, CompressErrorCodes.SUMMARY_TRUNCATED, truncated.code)
            assertEquals("res:truncated", truncated.message)
        }

        val stepLimit = assertThrows(CompressRejectedException::class.java) {
            validateNativeCompactResult(
                result = AcpPromptResult("max_turn_requests", null, agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.STEP_LIMIT)),
                eventStatus = "completed",
                incompleteMessage = "compact-incomplete",
                mapTruncated = mapper,
            )
        }
        assertEquals(CompressErrorCodes.SUMMARY_INCOMPLETE, stepLimit.code)
        assertEquals("res:incomplete", stepLimit.message)

        for (kind in listOf(
            AcpPromptResult.AgyEnd.Kind.INTERNAL_ERROR,
            AcpPromptResult.AgyEnd.Kind.INPUT_BUDGET,
            AcpPromptResult.AgyEnd.Kind.INCOMPLETE,
            AcpPromptResult.AgyEnd.Kind.CANCELLED,
        )) {
            val err = assertThrows(CompressRejectedException::class.java) {
                validateNativeCompactResult(
                    result = AcpPromptResult("end_turn", null, agyEnd = AcpPromptResult.AgyEnd(kind)),
                    eventStatus = "completed",
                    incompleteMessage = "compact-incomplete",
                    mapTruncated = mapper,
                )
            }
            assertEquals(kind.name, CompressErrorCodes.SUMMARY_INCOMPLETE, err.code)
            assertEquals("compact-incomplete", err.message)
        }

        for (badStatus in listOf("failed", "cancelled")) {
            val err = assertThrows(CompressRejectedException::class.java) {
                validateNativeCompactResult(
                    result = AcpPromptResult("end_turn", null, agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE)),
                    eventStatus = badStatus,
                    incompleteMessage = "compact-incomplete",
                    mapTruncated = mapper,
                )
            }
            assertEquals(CompressErrorCodes.SUMMARY_INCOMPLETE, err.code)
        }

        // Complete AGY end + completed event passes validation cleanly.
        validateNativeCompactResult(
            result = AcpPromptResult("end_turn", null, agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE)),
            eventStatus = "completed",
            incompleteMessage = "compact-incomplete",
            mapTruncated = mapper,
        )
    }

    @Test
    fun midTurnCompressionErrorMapsClassifiedFailureByTailReliabilityWithoutPollutingReply() = runBlocking {
        val mapper: (CompressionSummaryTruncatedException) -> CompressRejectedException = {
            buildCompressionRejection(it, ::resLabel)
        }
        val model = testChatModel()
        val assistant = testAssistant()
        val convId = Uuid.random()
        val liveBubble = UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(
                me.rerere.ai.ui.UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "read_file",
                    input = """{"path":"a.txt"}""",
                    output = listOf(me.rerere.ai.ui.UIMessagePart.Text("ok")),
                ),
                me.rerere.ai.ui.UIMessagePart.Text("已有工具输出和正文"),
            ),
        )
        val initialConv = Conversation.ofId(
            id = convId,
            messages = listOf(UIMessage.user("请处理").toMessageNode(), liveBubble.toMessageNode()),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val session = ConversationSession(convId, initialConv, scope, {})
        try {
            // Exercise the real production compression path on the live conversation messages.
            val calls = AtomicInteger(0)
            val loop = loopWithGenerator(calls) { _, _, _ -> throw CliContentSafetyException() }
            val compressionFailure = runCatching {
                loop.generateCompressionSummary(
                    settings = agySettings(model),
                    model = model,
                    messages = session.state.value.currentMessages,
                    inputTransformers = emptyList(),
                    assistant = assistant,
                    memories = emptyList(),
                    toolSnapshotProvider = { me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot(emptyList(), emptyMap()) },
                    compressPrompt = "请总结",
                    conversationSystemPrompt = null,
                    turn = null,
                    conversationId = convId,
                    timeoutSeconds = null,
                )
            }.exceptionOrNull()
            assertTrue(
                "Expected CompressionSummaryTruncatedException from real compression path, got $compressionFailure",
                compressionFailure is CompressionSummaryTruncatedException,
            )

            // tailReliable = true: records non-fatal error (affectsReply = false) and leaves live session bubble untouched.
            val reported = mutableListOf<ChatError>()
            handleMidTurnCompressionError(
                error = compressionFailure as Exception,
                tailReliable = true,
                mapTruncated = mapper,
            ) { mapped ->
                session.midTurnCompression.suppressedForTurn = true
                reported += ChatError(
                    error = mapped,
                    conversationId = convId,
                    title = "Conversation compression failed",
                    affectsReply = false,
                )
            }
            val err = reported.single()
            val rejected = err.error as CompressRejectedException
            assertEquals(CompressErrorCodes.SUMMARY_BLOCKED, rejected.code)
            assertEquals("res:blocked", rejected.message)
            assertFalse("mid-turn failure must not trigger overflow retry", rejected.isContextLengthError())
            assertNull("affectsReply=false must not activate CliRecoveryBar", err.recoverableCause())
            assertTrue(session.midTurnCompression.suppressedForTurn)
            val sessionBubbleAfter = session.state.value.messageNodes.last().currentMessage
            assertEquals(liveBubble.id, sessionBubbleAfter.id)
            assertEquals(liveBubble.parts, sessionBubbleAfter.parts)
            assertNull("Live session chat bubble stopReason must stay untouched", sessionBubbleAfter.stopReason)

            // tailReliable = false: rethrows classified CompressRejectedException from real output-limit compression error.
            val truncLoop = loopWithGenerator(AtomicInteger(0)) { _, _, _ -> throw CliOutputTruncatedException() }
            val truncErr = runCatching {
                truncLoop.generateCompressionSummary(
                    settings = agySettings(model),
                    model = model,
                    messages = session.state.value.currentMessages,
                    inputTransformers = emptyList(),
                    assistant = assistant,
                    memories = emptyList(),
                    toolSnapshotProvider = { me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot(emptyList(), emptyMap()) },
                    compressPrompt = "请总结",
                    conversationSystemPrompt = null,
                    turn = null,
                    conversationId = convId,
                    timeoutSeconds = null,
                )
            }.exceptionOrNull() as Exception
            val thrown = assertThrows(CompressRejectedException::class.java) {
                handleMidTurnCompressionError(
                    error = truncErr,
                    tailReliable = false,
                    mapTruncated = mapper,
                ) { error("must not report non-fatal when tail is unreliable") }
            }
            assertEquals(CompressErrorCodes.SUMMARY_TRUNCATED, thrown.code)
            assertEquals("res:truncated", thrown.message)
            assertFalse(thrown.isContextLengthError())
            assertNull(session.state.value.messageNodes.last().currentMessage.stopReason)

            // Non-truncation errors pass through as-is.
            val io = IllegalStateException("transient")
            var observed: Exception? = null
            handleMidTurnCompressionError(io, tailReliable = true, mapTruncated = mapper) { observed = it }
            assertSame(io, observed)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun agySummaryClassifiesSafetyOutputLimitAndStepLimitIntoCompressionSummaryTruncatedException() = runBlocking {
        val cli = ConversationCliSession(agentId = CliAgent.AGY)
        val target = BoardAgyHost.Target(
            "host",
            null,
            CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }.copy(maxMessageBytes = 36_000),
            cli,
        )
        val conversation = Conversation(
            assistantId = Uuid.random(),
            cliSession = cli,
            messageNodes = listOf(UIMessage.user("请总结这段较长的对话内容以便后续继续讨论").toMessageNode()),
        )
        val config = CompressionConfig(summaryTokens = 256)
        val summaryPlan = AgySummary(target, conversation.messageNodes, null, config, config.templateId, "", CollaborationStatus(null))

        suspend fun runOnce(reply: (FakeAgent, String) -> JsonObject): Throwable? = withTimeout(30_000L) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val agent = FakeAgent()
            val acp = agent.session(scope)
            val local = AcpLocalBridge().start()
            val host = BoardAgyHost(tempFolder.newFolder(), InMemoryBoardStewardDAO(), scope) { _, _ ->
                object : BoardAgyHost.Process {
                    override val session = acp
                    override val bridge = local
                    override val isAlive = true
                    override suspend fun <T> operation(block: suspend () -> T): T = block()
                    override suspend fun close() { session.close() }
                }
            }
            try {
                acp.initialize(isBuiltInAgy = true)
                val deferred = async(Dispatchers.Default) {
                    runCatching { summaryPlan.generate(conversation, host, null, true, { target }) { _, _, _, _ -> } }
                }
                val call = agent.next { it["method"] == JsonPrimitive("session/prompt") }
                val id = call.getValue("params").jsonObject.getValue("sessionId").jsonPrimitive.content
                val end = reply(agent, id)
                agent.reply(call.getValue("id"), end)
                val close = agent.next { it["method"] == JsonPrimitive("session/close") }
                agent.reply(close.getValue("id"))
                deferred.await().exceptionOrNull()
            } finally {
                acp.close()
                local.close()
                scope.cancel()
            }
        }

        val blocked = runOnce { agent, id ->
            agent.update(id, "$AGY_CONTENT_SAFETY_ERROR.")
            buildJsonObject { put("stopReason", "end_turn") }
        } as CompressionSummaryTruncatedException
        assertEquals(MessageStopReason.CONTENT_FILTER, blocked.stopReason)
        assertEquals("content_filter", blocked.rawFinishReason)
        assertEquals(CompressErrorCodes.SUMMARY_BLOCKED, buildCompressionRejection(blocked, ::resLabel).code)

        val outputLimit = runOnce { agent, id ->
            agent.update(id, "$AGY_EXECUTOR_ERROR exceeded the output token limit")
            buildJsonObject { put("stopReason", "end_turn") }
        } as CompressionSummaryTruncatedException
        assertEquals(MessageStopReason.MAX_TOKENS, outputLimit.stopReason)
        assertEquals("max_tokens", outputLimit.rawFinishReason)
        assertEquals(CompressErrorCodes.SUMMARY_TRUNCATED, buildCompressionRejection(outputLimit, ::resLabel).code)

        val stepLimit = runOnce { agent, id ->
            agent.update(id, "半截摘要")
            buildJsonObject { put("stopReason", "max_turn_requests") }
        } as CompressionSummaryTruncatedException
        assertEquals(MessageStopReason.STEP_LIMIT, stepLimit.stopReason)
        assertEquals("max_turn_requests", stepLimit.rawFinishReason)
        assertEquals(CompressErrorCodes.SUMMARY_INCOMPLETE, buildCompressionRejection(stepLimit, ::resLabel).code)
    }
}
